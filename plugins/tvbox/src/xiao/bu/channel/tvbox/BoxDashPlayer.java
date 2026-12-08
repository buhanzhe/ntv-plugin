package xiao.bu.channel.tvbox;

import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.DefaultLoadControl;
import com.google.android.exoplayer2.DefaultRenderersFactory;
import com.google.android.exoplayer2.ExoPlaybackException;
import com.google.android.exoplayer2.ExoPlayerFactory;
import com.google.android.exoplayer2.Format;
import com.google.android.exoplayer2.Player;
import com.google.android.exoplayer2.PlaybackParameters;
import com.google.android.exoplayer2.SimpleExoPlayer;
import com.google.android.exoplayer2.source.dash.DashMediaSource;
import com.google.android.exoplayer2.trackselection.DefaultTrackSelector;
import com.google.android.exoplayer2.upstream.BaseDataSource;
import com.google.android.exoplayer2.upstream.DataSource;
import com.google.android.exoplayer2.upstream.DataSpec;
import com.google.android.exoplayer2.video.VideoListener;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.Call;
import okhttp3.Response;
import org.json.JSONObject;
import xiao.bu.channel.bl.BlFrameStats;
import xiao.bu.channel.bl.BlUi;
import xiao.bu.tv.jar.ChannelPlugin;

/** Standard MPD playback using BL's ExoPlayer core and the shared nTv HTTP transport. */
final class BoxDashPlayer extends FrameLayout {
    interface Failure { void failed(String reason); }
    interface Completion { boolean advance(); }
    private final SimpleExoPlayer player;
    private final DefaultTrackSelector selector;
    private View surface;
    private final ChannelPlugin.PlayerUi controls;
    private final Runnable surfaceTimeout;
    private final ChannelPlugin.PlaybackHost diagnostics;
    private final String mediaUrl;
    private final AtomicLong downloadedBytes = new AtomicLong();
    private final Set<Call> calls = Collections.newSetFromMap(new ConcurrentHashMap<Call, Boolean>());
    private final BlFrameStats frames = new BlFrameStats();
    private boolean closed, wantPlaying = true;
    private boolean prepareStarted, rendered;
    private boolean revealControls, touchMoved;
    private float touchX, touchY;
    private String failure = "";
    private int width, height;

    BoxDashPlayer(BlUi ui, ChannelPlugin.PlayerUiHost host, BoxHttp http, BoxSource source,
                  String url, JSONObject headers, String title, boolean showControlsOnStart, Runnable episodes,
                  Runnable routes, ChannelPlugin.NativePage page, Runnable playbackStarted, Completion playbackEnded,
                  Failure onFailure) {
        super(ui.context);
        mediaUrl = url;
        diagnostics = playbackHost(host);
        setBackgroundColor(0xff000000);
        setContentDescription("TVBox 播放器");
        setClickable(true);
        setFocusableInTouchMode(true);
        TextureView texture = new TextureView(ui.context);
        surface = texture;
        addView(surface, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        DefaultLoadControl load = new DefaultLoadControl(new com.google.android.exoplayer2.upstream.DefaultAllocator(true, 64 * 1024),
                2000, 10000, 500, 1000, 8 * 1024 * 1024, false);
        selector = new DefaultTrackSelector();
        player = ExoPlayerFactory.newSimpleInstance(ui.context, new DefaultRenderersFactory(ui.context).setEnableDecoderFallback(true),
                selector, load);
        player.setAudioAttributes(new com.google.android.exoplayer2.audio.AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA).setContentType(C.CONTENT_TYPE_MOVIE).build(), true);
        player.setVideoTextureView(texture);
        android.widget.TextView subtitles = ui.text("",22,0xffffffff);
        subtitles.setGravity(Gravity.CENTER);subtitles.setShadowLayer(ui.px(2),ui.px(1),ui.px(1),0xff000000);
        subtitles.setVisibility(GONE);
        FrameLayout.LayoutParams textBounds = new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM);
        textBounds.leftMargin=ui.px(40);textBounds.rightMargin=ui.px(40);textBounds.bottomMargin=ui.px(230);
        addView(subtitles,textBounds);
        player.addTextOutput(cues->{android.text.SpannableStringBuilder text=new android.text.SpannableStringBuilder();
            for(com.google.android.exoplayer2.text.Cue cue:cues)if(cue.text!=null){if(text.length()>0)text.append("\n");text.append(cue.text);}
            subtitles.setText(text);subtitles.setVisibility(text.length()==0?GONE:VISIBLE);});
        controls = host.createPlayerUi(new ChannelPlugin.PlayerControls() {
            public boolean playing() { return player.getPlayWhenReady() && player.getPlaybackState() == Player.STATE_READY; }
            public boolean completed() { return player.getPlaybackState() == Player.STATE_ENDED; }
            public boolean loading() { return failure.isEmpty() && (!rendered || player.getPlaybackState() == Player.STATE_BUFFERING); }
            public String status() { return !failure.isEmpty() ? failure : loading() ? "正在加载…" : ""; }
            public String title() { return title; }
            public boolean hasEpisodes() { return true; }
            public void episodes() { episodes.run(); }
            public boolean hasRoutes() { return routes != null; }
            public void routes() { if (routes != null) routes.run(); }
            public Boolean favoriteState() { return !closed && rendered && width > 0 ? page.playbackFavoriteState() : null; }
            public void toggleFavorite() { if (favoriteState() != null) page.togglePlaybackFavorite(); }
            public String quality() { return height>0?width+"×"+height:""; }
            public org.json.JSONArray trackOptions() { return BoxDashPlayer.this.trackOptions(); }
            public void selectTrack(String id) { BoxDashPlayer.this.selectTrack(id); }
            public long duration() { return Math.max(0, player.getDuration()); }
            public long position() { return Math.max(0, player.getCurrentPosition()); }
            public void toggle() { BoxDashPlayer.this.toggle(); }
            public void seek(long position) {
                boolean replay = completed();
                player.seekTo(Math.max(0, position));
                if (replay) { wantPlaying = true; player.setPlayWhenReady(true); }
            }
            public float speed() { return player.getPlaybackParameters().speed; }
            public void speed(float value) { player.setPlaybackParameters(new PlaybackParameters(value)); }
        });
        addView(controls.view(), new FrameLayout.LayoutParams(-1, -1));
        DataSource.Factory transport = () -> new SharedSource(http, source, headers, calls, downloadedBytes);
        DashMediaSource media = new DashMediaSource.Factory(transport).createMediaSource(Uri.parse(url));
        surfaceTimeout = () -> checkSurface(onFailure);
        player.addVideoListener(new VideoListener() {
            @Override public void onSurfaceSizeChanged(int w, int h) {
                if (closed || prepareStarted || w <= 0 || h <= 0) return;
                // Attach the TextureView output before the decoder starts. Some
                // Android 7 decoders keep advancing audio after losing the first video surface.
                prepareStarted = true;
                removeCallbacks(surfaceTimeout);
                player.prepare(media);
            }

            @Override public void onVideoSizeChanged(int w, int h, int rotation, float ratio) {
                width = Math.round(w * ratio);
                height = h;
                fitVideo();
                describeVideo();
            }
            @Override public void onRenderedFirstFrame() {
                rendered = true;
                describeVideo();
            }
        });
        player.addListener(new Player.DefaultEventListener() {
            @Override public void onPlayerStateChanged(boolean ready, int state) {
                if (closed) return;
                if (!ready || state != Player.STATE_READY) frames.reset();
                describeVideo();
                if (ready && state == Player.STATE_READY) playbackStarted.run();
                if (state == Player.STATE_ENDED && wantPlaying) {
                    wantPlaying = false;
                    if (ready && player.getDuration() > 0 && playbackEnded.advance()) controls.hide();
                    else controls.show();
                }
            }
            @Override public void onPlayerError(ExoPlaybackException error) {
                if (closed) return;
                android.util.Log.w("TvBoxDash", "Playback failed, type=" + error.type);
                failure = error.type == ExoPlaybackException.TYPE_SOURCE
                        ? "播放线路读取失败，请返回选集重试" : "设备无法解码当前音视频轨，请切换线路";
                if (onFailure != null) {
                    post(() -> { if (!closed) onFailure.failed(failure); });
                    return;
                }
                controls.show();
            }
        });
        player.setPlayWhenReady(true);
        postDelayed(surfaceTimeout, 600L);
        if (showControlsOnStart) controls.show();
        requestFocus();
    }

    private void toggle() {
        if (player.getPlaybackState() == Player.STATE_ENDED) player.seekTo(0);
        wantPlaying = !wantPlaying;
        player.setPlayWhenReady(wantPlaying);
    }

    boolean hideControls() {
        if (!controls.visible()) return false;
        controls.hide();
        return true;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            revealControls = !controls.visible();
            touchMoved = false;
            touchX = event.getX();
            touchY = event.getY();
            controls.show();
        } else if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
            int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
            touchMoved |= Math.abs(event.getX() - touchX) > slop || Math.abs(event.getY() - touchY) > slop;
        }
        boolean handled = controls.surfaceGesture(event);
        if (event.getActionMasked() == MotionEvent.ACTION_UP && revealControls && !touchMoved) controls.show();
        return handled;
    }

    private org.json.JSONArray trackOptions() {
        org.json.JSONArray rows=new org.json.JSONArray();
        com.google.android.exoplayer2.trackselection.MappingTrackSelector.MappedTrackInfo info=selector.getCurrentMappedTrackInfo();
        if(info==null)return rows;
        try {
            for(int r=0;r<info.getRendererCount();r++) {
                int type=info.getRendererType(r);if(type!=C.TRACK_TYPE_AUDIO&&type!=C.TRACK_TYPE_TEXT)continue;
                com.google.android.exoplayer2.source.TrackGroupArray groups=info.getTrackGroups(r);
                com.google.android.exoplayer2.trackselection.TrackSelection selected=player.getCurrentTrackSelections().get(r);
                for(int g=0;g<groups.length;g++)for(int t=0;t<groups.get(g).length;t++) {
                    if(info.getTrackSupport(r,g,t)<com.google.android.exoplayer2.RendererCapabilities.FORMAT_EXCEEDS_CAPABILITIES)continue;
                    com.google.android.exoplayer2.Format format=groups.get(g).getFormat(t);
                    String language=format.language==null?"未标注语言":format.language;
                    rows.put(new JSONObject().put("id",r+":"+g+":"+t)
                            .put("label",(type==C.TRACK_TYPE_AUDIO?"音轨 · ":"字幕 · ")+language+" · "+(format.sampleMimeType==null?"":format.sampleMimeType))
                            .put("selected",selected!=null&&selected.getSelectedFormat()==format));
                }
                if(type==C.TRACK_TYPE_TEXT&&groups.length>0)rows.put(new JSONObject().put("id",r+":-1:0").put("label","关闭字幕").put("selected",selected==null));
            }
        }catch(org.json.JSONException ignored){}
        return rows;
    }
    private void selectTrack(String id) {
        if(!id.matches("[0-9]+:-?[0-9]+:[0-9]+"))return;
        String[] parts=id.split(":");int renderer=Integer.parseInt(parts[0]),group=Integer.parseInt(parts[1]),track=Integer.parseInt(parts[2]);
        com.google.android.exoplayer2.trackselection.MappingTrackSelector.MappedTrackInfo info=selector.getCurrentMappedTrackInfo();
        if(info==null||renderer>=info.getRendererCount())return;
        DefaultTrackSelector.ParametersBuilder parameters=selector.buildUponParameters().clearSelectionOverrides(renderer).setRendererDisabled(renderer,group<0);
        if(group>=0){com.google.android.exoplayer2.source.TrackGroupArray groups=info.getTrackGroups(renderer);
            if(group>=groups.length||track>=groups.get(group).length)return;
            parameters.setSelectionOverride(renderer,groups,new DefaultTrackSelector.SelectionOverride(group,track));}
        selector.setParameters(parameters);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        try { if (controls.remoteKey(event)) return true; }
        catch (LinkageError olderHost) { /* The optional remote HUD API is absent on older hosts. */ }
        if (key != KeyEvent.KEYCODE_DPAD_CENTER && key != KeyEvent.KEYCODE_ENTER
                && key != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && key != KeyEvent.KEYCODE_DPAD_LEFT
                && key != KeyEvent.KEYCODE_DPAD_RIGHT && key != KeyEvent.KEYCODE_MEDIA_REWIND
                && key != KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) return super.dispatchKeyEvent(event);
        if (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT
                || key == KeyEvent.KEYCODE_MEDIA_REWIND || key == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD) {
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                long duration = player.getDuration();
                boolean backward = key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_MEDIA_REWIND;
                if (duration > 0) player.seekTo(Math.max(0, Math.min(duration - 1,
                        player.getCurrentPosition() + (backward ? -5000 : 5000))));
                controls.show();
            }
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            if (controls.visible() || key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) toggle();
            controls.show();
        }
        return true;
    }

    void concealForSwitch() {
        if (closed) return;
        surface.setVisibility(INVISIBLE);
        wantPlaying = false;
        player.setPlayWhenReady(false);
    }

    private void describeVideo() {
        if (rendered) surface.setContentDescription("视频画面");
    }

    private void checkSurface(Failure onFailure) {
        if (closed || prepareStarted) return;
        if ((getWidth() == 0 || getHeight() == 0) && layoutInContainer()) {
            postDelayed(surfaceTimeout, 300L);
            return;
        }
        if (surface instanceof TextureView) {
            player.clearVideoTextureView((TextureView) surface);
            removeView(surface);
            SurfaceView output = new SurfaceView(getContext());
            output.setZOrderMediaOverlay(true);
            surface = output;
            addView(output, 0, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
            player.setVideoSurfaceView(output);
            if (output.getWidth() == 0 || output.getHeight() == 0) layoutInContainer();
            postDelayed(surfaceTimeout, 5000L);
            return;
        }
        failure = "视频画面初始化超时，请返回选集重试";
        if (onFailure != null) onFailure.failed(failure);
        else controls.show();
    }

    private boolean layoutInContainer() {
        if (!(getParent() instanceof View)) return false;
        View parent = (View) getParent();
        int w = parent.getWidth(), h = parent.getHeight();
        if (w <= 0 || h <= 0) return false;
        forceLayout();
        measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        layout(0, 0, w, h);
        invalidate();
        return true;
    }

    private static ChannelPlugin.PlaybackHost playbackHost(ChannelPlugin.PlayerUiHost host) {
        try {
            return host instanceof ChannelPlugin.PlaybackHost ? (ChannelPlugin.PlaybackHost) host : null;
        } catch (LinkageError olderHost) {
            return null;
        }
    }

    void reportPlayback() {
        if (closed || diagnostics == null) return;
        int state = player.getPlaybackState();
        boolean playing = state == Player.STATE_READY && player.getPlayWhenReady();
        Bundle report = new Bundle();
        report.putString("plugin", "TVBox");
        report.putString("engine", "DASH · ExoPlayer");
        report.putString("mediaUrl", mediaUrl);
        report.putString("state", !failure.isEmpty() ? "error"
                : state == Player.STATE_ENDED ? "completed"
                : state == Player.STATE_BUFFERING ? "buffering"
                : state == Player.STATE_READY ? (playing ? "playing" : "paused") : "preparing");
        Format video = player.getVideoFormat();
        report.putInt("width", video != null && video.width > 0 ? video.width : width);
        report.putInt("height", video != null && video.height > 0 ? video.height : height);
        frames.sample(playing && rendered ? player.getVideoDecoderCounters() : null, SystemClock.elapsedRealtime());
        report.putFloat("outputFps", frames.outputFps());
        report.putInt("droppedFrames", frames.droppedFrames());
        if (video != null) {
            report.putFloat("sourceFps", video.frameRate);
            report.putString("videoCodec", video.sampleMimeType);
            report.putLong("videoBitrate", video.bitrate);
        }
        Format audio = player.getAudioFormat();
        if (audio != null) {
            report.putString("audioCodec", audio.sampleMimeType);
            report.putLong("audioBitrate", audio.bitrate);
            report.putInt("audioChannels", audio.channelCount);
            report.putInt("audioSampleRate", audio.sampleRate);
        }
        report.putFloat("speed", player.getPlaybackParameters().speed);
        report.putLong("downloadedBytes", downloadedBytes.get());
        diagnostics.reportPlaybackDiagnostics(this, report);
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) { fitVideo(); }

    private void fitVideo() {
        if (surface == null || width <= 0 || height <= 0 || getWidth() <= 0 || getHeight() <= 0) return;
        float videoAspect = width / (float) height;
        float viewAspect = getWidth() / (float) getHeight();
        float scaleX = Math.min(1f, videoAspect / viewAspect);
        float scaleY = Math.min(1f, viewAspect / videoAspect);
        if (surface instanceof TextureView) {
            android.graphics.Matrix transform = new android.graphics.Matrix();
            transform.setScale(scaleX, scaleY, getWidth() / 2f, getHeight() / 2f);
            ((TextureView) surface).setTransform(transform);
        } else {
            int fittedWidth = Math.max(1, Math.round(getWidth() * scaleX));
            int fittedHeight = Math.max(1, Math.round(getHeight() * scaleY));
            FrameLayout.LayoutParams layout = (FrameLayout.LayoutParams) surface.getLayoutParams();
            if (layout.width != fittedWidth || layout.height != fittedHeight) {
                surface.setLayoutParams(new FrameLayout.LayoutParams(fittedWidth, fittedHeight, Gravity.CENTER));
            }
        }
    }

    void setActive(boolean active) { if (!closed) player.setPlayWhenReady(active && wantPlaying); }

    void close() {
        if (closed) return;
        closed = true;
        removeCallbacks(surfaceTimeout);
        if (diagnostics != null) diagnostics.reportPlaybackDiagnostics(null, null);
        controls.dispose();
        for (Call call : calls) call.cancel();
        player.release();
        calls.clear();
    }

    private static final class SharedSource extends BaseDataSource {
        private final BoxHttp http;
        private final BoxSource source;
        private final JSONObject headers;
        private final Set<Call> calls;
        private final AtomicLong downloadedBytes;
        private Call call;
        private Response response;
        private InputStream input;
        private Uri uri;
        private long remaining;
        private boolean opened;

        SharedSource(BoxHttp http, BoxSource source, JSONObject headers, Set<Call> calls,
                     AtomicLong downloadedBytes) {
            super(true);
            this.http = http;
            this.source = source;
            this.headers = headers;
            this.calls = calls;
            this.downloadedBytes = downloadedBytes;
        }

        @Override public long open(DataSpec spec) throws IOException {
            transferInitializing(spec);
            try {
                String address = source.playbackUrl(spec.uri.toString());
                HashMap<String, String> options = new HashMap<>();
                if (spec.position > 0 || spec.length != C.LENGTH_UNSET)
                    options.put("range", "bytes=" + spec.position + "-"
                            + (spec.length == C.LENGTH_UNSET ? "" : spec.position + spec.length - 1));
                call = http.mediaCall(BoxHttp.url(address), headers, options);
                calls.add(call);
                response = call.execute();
                if (!response.isSuccessful() || response.body() == null) throw new IOException("DASH HTTP " + response.code());
                uri = Uri.parse(response.request().url().toString());
                input = response.body().byteStream();
                long skipped = 0;
                if (response.code() == 200 && spec.position > 0) {
                    if (spec.position > 1024 * 1024) throw new IOException("播放线路未支持 Range");
                    while (skipped < spec.position) {
                        long count = input.skip(spec.position - skipped);
                        if (count == 0) {
                            if (input.read() == -1) throw new IOException("DASH Range 超出内容");
                            count = 1;
                        }
                        skipped += count;
                        downloadedBytes.addAndGet(count);
                    }
                }
                remaining = spec.length;
                if (remaining == C.LENGTH_UNSET && response.body().contentLength() >= 0)
                    remaining = response.body().contentLength() - skipped;
                opened = true;
                transferStarted(spec);
                return remaining;
            } catch (Exception error) {
                close();
                throw error instanceof IOException ? (IOException) error : new IOException("DASH 请求失败", error);
            }
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (remaining == 0) return C.RESULT_END_OF_INPUT;
            int count = input.read(buffer, offset, remaining < 0 ? length : (int) Math.min(length, remaining));
            if (count == -1) return C.RESULT_END_OF_INPUT;
            if (remaining > 0) remaining -= count;
            downloadedBytes.addAndGet(count);
            bytesTransferred(count);
            return count;
        }

        @Override public Uri getUri() { return uri; }

        @Override public void close() {
            if (call != null) { call.cancel(); calls.remove(call); call = null; }
            if (response != null) { response.close(); response = null; }
            input = null;
            if (opened) { opened = false; transferEnded(); }
        }
    }
}
