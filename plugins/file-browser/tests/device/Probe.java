package xiao.bu.filebrowserprobe;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import android.media.MediaPlayer;
import dalvik.system.DexClassLoader;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;
import org.json.JSONObject;
import xiao.bu.tv.jar.ChannelPlugin;

/** Runs the delivered DEX, not a recompiled copy of the plugin sources. */
public class Probe extends Instrumentation {
    Bundle args; Activity activity; ChannelPlugin plugin; View root; ClassLoader loader;
    StringBuilder report = new StringBuilder();
    boolean cpuOverlayPaused;
    volatile boolean rendered;volatile MediaPlayer observedPlayer;
    void watchVideoCreation(){watchVideoChildren((ViewGroup)root);}
    private void watchVideoChildren(ViewGroup group) {
        group.setOnHierarchyChangeListener(new ViewGroup.OnHierarchyChangeListener(){
            public void onChildViewAdded(View parent, View child){observeVideo(child);}
            public void onChildViewRemoved(View parent, View child){}
        });
        for (int i=0;i<group.getChildCount();i++) observeVideo(group.getChildAt(i));
    }
    void observeVideo(View view) {
        if (view instanceof FrameLayout) watchVideoChildren((ViewGroup)view);
        if (view instanceof VideoView && Build.VERSION.SDK_INT>=17) {
            rendered=false;
            observedPlayer=null;
            ((VideoView)view).setOnInfoListener((player,what,extra)->{
                observedPlayer=player;
                if (what==3) rendered=true;
                return false;
            });
        }
    }
    InputStream pluginInput()throws IOException{return Boolean.parseBoolean(args.getString("externalJar"))?new FileInputStream(new File(activity.getFilesDir(),"plugin-under-test.jar")):activity.getAssets().open("file-browser.jar");}
    void verifyJar(File jar)throws Exception{String expected=args.getString("expectedHash");if(expected==null)return;java.security.MessageDigest digest=java.security.MessageDigest.getInstance("SHA-256");try(InputStream in=new FileInputStream(jar)){byte[] buffer=new byte[32768];int n;while((n=in.read(buffer))!=-1)digest.update(buffer,0,n);}StringBuilder hex=new StringBuilder();for(byte b:digest.digest())hex.append(String.format(java.util.Locale.US,"%02x",b&255));check(expected.equals(hex.toString()),"delivered JAR SHA-256 "+hex);}
    final ComponentName cpuOverlay=new ComponentName("com.android.systemui","com.android.systemui.LoadAverageService");
    interface Read { boolean ready() throws Exception; }
    public void onCreate(Bundle arguments) { args=arguments; super.onCreate(arguments); start(); }
    void check(boolean ok,String text) { if(!ok)throw new AssertionError(text); log("PASS "+text); }
    void log(String text) { report.append(text).append('\n'); Bundle b=new Bundle();b.putString("stream",text+"\n");sendStatus(0,b); }
    Object field(Object object,String name)throws Exception { Field f=object.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(object); }
    void ui(Runnable action) { final Throwable[] error={null};runOnMainSync(()->{try{action.run();}catch(Throwable failure){error[0]=failure;}});if(error[0]!=null)throw new AssertionError("UI probe failed: "+error[0]); }
    void waitFor(String label,Read read)throws Exception { long end=SystemClock.elapsedRealtime()+25000;while(SystemClock.elapsedRealtime()<end){if(read.ready())return;Thread.sleep(150);}throw new AssertionError("Timeout: "+label); }
    Button button(View view,String text) {
        if(view instanceof Button && ((Button)view).getText().toString().equals(text))return (Button)view;
        if(view instanceof ViewGroup){ViewGroup g=(ViewGroup)view;for(int i=0;i<g.getChildCount();i++){Button b=button(g.getChildAt(i),text);if(b!=null)return b;}}
        return null;
    }
    ViewGroup smbForm(String address, String user, String password, String domain) throws Exception {
        Method open = plugin.getClass().getDeclaredMethod("connectForm");
        open.setAccessible(true);
        open.invoke(plugin);
        ViewGroup form = (ViewGroup) field(plugin,"form");
        ((EditText)form.findViewWithTag("smb-address")).setText(address);
        View secret = form.findViewWithTag("smb-password");
        if (user.isEmpty()) {
            check(!secret.isShown(),"guest access does not prompt for credentials");
        } else {
            Button toggle = button(form,"账号设置");
            if (toggle != null) toggle.performClick();
            ((EditText)form.findViewWithTag("smb-user")).setText(user);
            ((EditText)secret).setText(password);
            ((EditText)form.findViewWithTag("smb-domain")).setText(domain);
        }
        return form;
    }
    void click(String title) { ui(()->{Button b=button(root,title);if(b==null)throw new AssertionError("Missing button "+title);b.performClick();}); }
    GridView list()throws Exception{return (GridView)field(plugin,"list");}
    String message()throws Exception{return ((TextView)field(plugin,"status")).getText().toString();}
    void loaded()throws Exception {final String[] state={"",""};waitFor("directory loaded",()->{ui(()->{try{state[0]=message();state[1]=((TextView)field(plugin,"path")).getText().toString();}catch(Exception e){throw new RuntimeException(e);}});return !state[0].contains("正在读取");});check(!state[0].contains("失败"),"directory loads: "+state[1]+" / "+state[0]);}
    void row(String title)throws Exception {
        loaded(); final GridView list=list(); final int[] index={-1};
        ui(()->{for(int i=0;i<list.getCount();i++)if(list.getAdapter().getItem(i).toString().toLowerCase(java.util.Locale.US).endsWith(title.toLowerCase(java.util.Locale.US))){index[0]=i;break;}
            if(index[0]<0)throw new AssertionError("Missing row "+title);list.requestFocusFromTouch();list.setSelection(index[0]);});
        waitForIdleSync();Thread.sleep(200);
        sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER);waitForIdleSync();
    }
    boolean showsThumbnail(String name) {
        boolean[] visible={false};
        ui(()->{
            try {
                GridView grid=list();
                int first=grid.getFirstVisiblePosition();
                for(int i=0;i<grid.getChildCount();i++){
                    if (!grid.getAdapter().getItem(first+i).toString().endsWith(name)) continue;
                    android.graphics.Bitmap image=(android.graphics.Bitmap)field(grid.getChildAt(i),"thumbnail");
                    visible[0]=image!=null&&image.getWidth()>0&&image.getHeight()>0;
                }
            } catch(Exception error) { throw new RuntimeException(error); }
        });
        return visible[0];
    }
    private void openFixtureDirectory(String fixture)throws Exception {
        File directory=new File(activity.getExternalFilesDir(null),fixture);
        check(directory.isDirectory(),"isolated fixture is available: " + fixture);
        Class<?> entry=loader.loadClass("xiao.bu.channel.files.BrowserEntry");
        Constructor<?> constructor=entry.getDeclaredConstructor(String.class,String.class,boolean.class,int.class);
        constructor.setAccessible(true);
        Object folder=constructor.newInstance(fixture,directory.getAbsolutePath(),true,0);
        Method navigate=plugin.getClass().getDeclaredMethod("navigate",entry,boolean.class);
        navigate.setAccessible(true);
        ui(()->{try{navigate.invoke(plugin,folder,false);}catch(Exception error){throw new RuntimeException(error);}});
        loaded();
    }
    private void checkLocalMusic()throws Exception {
        openFixtureDirectory("audio-test");
        row("music-test.mp3");
        waitFor("MP3 playback", () -> Boolean.TRUE.equals(field(plugin, "mediaReady")));
        MediaPlayer music = (MediaPlayer) field(plugin, "media");
        int before = music.getCurrentPosition();
        waitFor("MP3 advances", () -> music.isPlaying() && music.getCurrentPosition() > before + 2000);
        check(video() == null && music.getVideoWidth() == 0, "MP3 plays without allocating a video output");
        remoteKey(KeyEvent.KEYCODE_DPAD_CENTER);
        waitFor("remote pauses MP3", () -> !music.isPlaying());
        remoteKey(KeyEvent.KEYCODE_DPAD_CENTER);
        waitFor("remote resumes MP3", music::isPlaying);
        back();
        check(field(plugin, "media") == null, "Back releases the music player");
    }

    private void playbackReturn() throws Exception {
        File fixture = new File(activity.getExternalFilesDir(null), "playback-return");
        final int target = 64;
        check(new File(fixture, "064.mp4").isFile(), "short video fixture is available");
        for (int i = 0; i < 96; i++) {
            if (i != target) new File(fixture, String.format(Locale.US, "%03d.mp3", i)).createNewFile();
        }
        openFixtureDirectory("playback-return");
        check(list().getCount() == 96, "directory contains several screens of media");
        checkPlaybackReturn(target, false);
        checkPlaybackReturn(target, true);
    }

    private void checkPlaybackReturn(int target, boolean touch) throws Exception {
        GridView grid = list();
        ui(() -> {
            grid.requestFocusFromTouch();
            grid.setSelection(touch ? target - grid.getNumColumns() : target);
        });
        waitForIdleSync();
        if (touch) tap((View) field(plugin, "path"));
        int[] viewport = new int[2];
        View[] cards = new View[1];
        ui(() -> {
            viewport[0] = grid.getFirstVisiblePosition();
            cards[0] = grid.getChildAt(target - viewport[0]);
            if (viewport[0] <= 0 || cards[0] == null || grid.isInTouchMode() != touch)
                throw new AssertionError("Expected a visible test clip in the middle of the grid, first="
                        + viewport[0] + " touch=" + grid.isInTouchMode());
            if (touch && target < viewport[0] + grid.getNumColumns())
                throw new AssertionError("Expected to tap a card below the first visible row");
            viewport[1] = grid.getChildAt(0).getTop();
        });
        String input = touch ? "Touch" : "DPAD";
        if (touch) {
            tap(cards[0]);
        } else {
            sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER);
        }
        waitFor(input + " video starts", () -> Boolean.TRUE.equals(field(plugin, "mediaReady")));
        check("064.mp4".equals(field(plugin, "playbackTitle")), input + " opens the selected video");
        waitFor(input + " natural playback completion", () -> field(plugin, "playback") == null);
        waitForIdleSync();
        check(!message().contains("播放失败"), input + " video completes without playback error");
        ui(() -> {
            int first = grid.getFirstVisiblePosition();
            check(first == viewport[0] && grid.getChildAt(0).getTop() == viewport[1],
                    input + " completion restores the grid viewport (first item " + viewport[0] + " -> " + first + ")");
            check(touch ? grid.isInTouchMode() : grid.hasFocus() && grid.getSelectedItemPosition() == target,
                    input + " completion preserves touch mode or the selected video focus");
        });
    }

    private void tap(View view) {
        int[] point = new int[2];
        ui(() -> {
            view.getLocationOnScreen(point);
            point[0] += view.getWidth() / 2;
            point[1] += view.getHeight() / 2;
        });
        long down = SystemClock.uptimeMillis();
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, point[0], point[1], 0);
            try { sendPointerSync(event); } finally { event.recycle(); }
        }
        waitForIdleSync();
    }
    void previews()throws Exception {
        openFixtureDirectory("previews");
        waitFor("picture thumbnail",()->showsThumbnail("photo-landscape.jpg"));
        waitFor("video thumbnail",()->showsThumbnail("video.mp4"));
        check(true,"local image and video thumbnails display decoded bitmaps");
        row("photo-landscape.jpg");
        waitFor("opened picture",()->{
            final boolean[] ready={false};
            ui(()->{try{ImageView photo=(ImageView)field(plugin,"picture");ready[0]=photo!=null&&photo.getDrawable()!=null;}
                catch(Exception error){throw new RuntimeException(error);}});
            return ready[0];
        });
        ui(()->root.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_DPAD_RIGHT)));
        waitFor("next picture",()->((TextView)field(plugin,"pictureTitle")).getText().toString().contains("photo-portrait.jpg"));
        back();
        check(field(plugin,"picture")==null,"remote gallery navigation and return");
    }
    VideoView video()throws Exception{return (VideoView)field(plugin,"video");}
    int position()throws Exception{final int[] p={0};ui(()->{try{p[0]=video().getCurrentPosition();}catch(Exception e){throw new RuntimeException(e);}});return p[0];}
    void playback(String name)throws Exception {
        waitFor(name+" prepare",()->{final boolean[] ready={false};ui(()->{try{VideoView v=video();ready[0]=v!=null&&v.isPlaying()&&v.getDuration()>0;}catch(Exception e){throw new RuntimeException(e);}});return ready[0];});
        VideoView v=video();MediaPlayer player;if(Build.VERSION.SDK_INT>=17){waitFor("renderer callback",()->observedPlayer!=null);player=observedPlayer;}else{Field media=VideoView.class.getDeclaredField("mMediaPlayer");media.setAccessible(true);player=(MediaPlayer)media.get(v);}
        Object controls=field(plugin,"controller");check(controls.getClass().getSimpleName().equals("VideoControlsOverlay"),name+" reuses web-TV playback controls");
        check(player.getVideoWidth()>0&&player.getVideoHeight()>0,name+" decoded dimensions "+player.getVideoWidth()+"x"+player.getVideoHeight());
        int before=position();Thread.sleep(2200);int after=position();check(after>before+1000,name+" clock advances "+before+" -> "+after);
        if(Build.VERSION.SDK_INT>=17){waitFor("native first frame",()->rendered);check(true,name+" native renderer reported first frame");}
        log("CAPTURE "+name);Thread.sleep(1500);
        // Exercise the plugin's actual remote dispatch, including its popup-controller state.
        ui(()->root.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_DPAD_CENTER)));
        check(!v.isPlaying(),name+" remote pause");
        ui(()->root.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_DPAD_CENTER)));
        check(v.isPlaying(),name+" remote resume");
        int previous=position();ui(()->root.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_DPAD_RIGHT)));
        waitFor(name+" seek",()->position()>previous+7000);check(true,name+" remote seek +10s");
        ui(()->((ChannelPlugin.NativePage)plugin).setActive(false));check(!v.isPlaying(),name+" background pause");
        ui(()->((ChannelPlugin.NativePage)plugin).setActive(true));waitFor(name+" resume",()->v.isPlaying());
        check(true,name+" foreground resume");
    }
    void back(){ui(()->{if(!((ChannelPlugin.NativePage)plugin).onBack())throw new AssertionError("Back unhandled");});}
    void remoteKey(int code) {
        ui(() -> {
            long down = SystemClock.uptimeMillis();
            root.dispatchKeyEvent(new KeyEvent(down, down, KeyEvent.ACTION_DOWN, code, 0));
            root.dispatchKeyEvent(new KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0));
        });
        waitForIdleSync();
    }
    boolean buttonFocused(String name) {
        View focused = root.findFocus();
        return focused instanceof Button && name.contentEquals(((Button) focused).getText());
    }
    void browseNavigation(String mode) throws Exception {
        setInTouchMode(false);
        GridView grid = list();
        waitFor("library grid ready", () -> grid.getChildCount() > 0 && root.hasWindowFocus());
        if ("stale-click".equals(mode)) {
            ui(() -> {
                View oldCard = grid.getChildAt(0);
                button(root, "外接存储").performClick();
                grid.performItemClick(oldCard, 0, 0);
            });
            loaded();
            check(field(plugin, "current") == null, "A late click from local storage cannot open a folder after switching tabs");
            return;
        }

        ui(() -> { grid.requestFocus(); grid.setSelection(0); });
        remoteKey(KeyEvent.KEYCODE_DPAD_LEFT);
        check(buttonFocused("本机"), "Left moves from the library grid to the active tab");
        remoteKey(KeyEvent.KEYCODE_DPAD_DOWN);
        check(buttonFocused("外接存储"), "Down moves to the external storage tab");
        remoteKey(KeyEvent.KEYCODE_DPAD_CENTER);
        loaded();
        check(Integer.valueOf(1).equals(field(plugin, "storageTab")), "OK switches to external storage");
        if (Environment.isExternalStorageEmulated()) {
            for (int i = 0; i < grid.getCount(); i++) {
                String path = String.valueOf(field(grid.getAdapter().getItem(i), "location"));
                check(!"/storage/sdcard0".equals(path) && !"/mnt/sdcard".equals(path),
                        "External storage excludes the built-in storage alias");
            }
        }
        if (grid.hasFocus()) remoteKey(KeyEvent.KEYCODE_DPAD_LEFT);
        check(buttonFocused("外接存储"), "External storage keeps its tab reachable");
        remoteKey(KeyEvent.KEYCODE_DPAD_DOWN);
        check(buttonFocused("SMB"), "Down moves to the SMB tab");
        remoteKey(KeyEvent.KEYCODE_DPAD_CENTER);
        waitFor("SMB discovery", () -> field(plugin, "discovery") != null);
        check(buttonFocused("手动连接"), "SMB starts with a usable focus target before scan results arrive");
        remoteKey(KeyEvent.KEYCODE_BACK);
        check(field(plugin, "discovery") == null, "Back closes SMB discovery");
        if (grid.hasFocus()) remoteKey(KeyEvent.KEYCODE_DPAD_LEFT);
        remoteKey(KeyEvent.KEYCODE_DPAD_UP);
        check(buttonFocused("本机"), "Can return from SMB to local storage by remote");
        remoteKey(KeyEvent.KEYCODE_DPAD_CENTER);
        loaded();
        check(Integer.valueOf(0).equals(field(plugin, "storageTab")), "OK returns to local storage");

        File parent = new File(activity.getExternalFilesDir(null), "navigation-fixture-" + SystemClock.elapsedRealtime());
        File child = new File(parent, "child");
        if (!child.mkdirs() && !child.isDirectory()) throw new IOException("Cannot create navigation fixture");
        Class<?> type = loader.loadClass("xiao.bu.channel.files.BrowserEntry");
        Constructor<?> constructor = type.getDeclaredConstructor(String.class, String.class, boolean.class, int.class);
        constructor.setAccessible(true);
        Object folder = constructor.newInstance("navigation-fixture", parent.getAbsolutePath(), true, 0);
        Method navigate = plugin.getClass().getDeclaredMethod("navigate", type, boolean.class);
        navigate.setAccessible(true);
        ui(() -> {
            try { navigate.invoke(plugin, folder, true); }
            catch (Exception error) { throw new AssertionError(error); }
        });
        loaded();
        waitFor("folder card ready", () -> grid.hasFocus() && grid.getChildCount() == 1);
        remoteKey(KeyEvent.KEYCODE_DPAD_CENTER);
        waitFor("entered the child folder", () -> String.valueOf(field(plugin, "current")).endsWith("child"));
        loaded();
        if (!new File(parent, "a-new-folder").mkdir()) throw new IOException("Cannot add a sibling to the test directory");
        remoteKey(KeyEvent.KEYCODE_BACK);
        loaded();
        waitFor("parent restores the selected child", () -> grid.hasFocus()
                && String.valueOf(grid.getSelectedItem()).endsWith("  child"));
        check(true, "OK enters a folder and Back restores the original card after the directory order changes");
    }

    private void rememberPassword(String phase) throws Exception {
        String smbUrl = args.getString("smb");
        java.net.URI uri = java.net.URI.create(smbUrl);
        String prefKey = "smb-login-v1:" + uri.getHost().toLowerCase(Locale.US) + ":" + uri.getPort();
        SharedPreferences prefs = activity.getSharedPreferences("file-browser", Context.MODE_PRIVATE);
        click("SMB");
        click("手动连接");
        LinearLayout form = (LinearLayout) field(plugin, "form");
        click("账号设置");
        EditText address = (EditText) form.findViewWithTag("smb-address"), user = (EditText) form.findViewWithTag("smb-user");
        EditText password = (EditText) form.findViewWithTag("smb-password"), domain = (EditText) form.findViewWithTag("smb-domain");
        CheckBox remember = (CheckBox) button(form, "记住密码");
        check(remember != null, "remember password control is available");

        if ("save".equals(phase)) {
            ui(() -> { address.setText(smbUrl); user.setText("viewer"); domain.setText(""); });
            check(!remember.isChecked() && !prefs.contains(prefKey), "remember is off by default for a new server");
            setInTouchMode(false);
            waitFor("connection form ready for remote input", () -> remember.getWidth() > 0 && root.hasWindowFocus());
            ui(() -> { if (!domain.requestFocus()) throw new AssertionError("Domain field could not receive focus"); });
            remoteKey(KeyEvent.KEYCODE_DPAD_RIGHT);
            check(root.findFocus() == remember, "remote reaches Remember password from the domain field");
            remoteKey(KeyEvent.KEYCODE_DPAD_CENTER);
            check(remember.isChecked(), "remote toggles Remember password");
            ui(() -> password.setText("wrong-password"));
            click("连接");
            waitFor("wrong SMB password rejected", () -> message().contains("SMB 连接失败"));
            check(!prefs.contains(prefKey), "failed SMB authentication never stores the password");
            ui(() -> password.setText("test-password"));
            click("连接");
            waitFor("authenticated SMB directory", () -> field(plugin, "form") == null);
            loaded();
            String saved = prefs.getString(prefKey, "");
            check(!saved.isEmpty() && !saved.contains("test-password"), "successful authentication stores a sealed password");
            check(new JSONObject(saved).has("wrapped") == (Build.VERSION.SDK_INT >= 18),
                    "saved password uses the device's supported key storage");
            return;
        }

        check(password.length() == 0, "the form does not display a saved password");
        if ("forgotten".equals(phase)) {
            check(!remember.isChecked() && !prefs.contains(prefKey), "forgotten password stays removed across a restart");
            return;
        }
        check("restore".equals(phase), "recognized password test phase");
        check(remember.isChecked() && "viewer".contentEquals(user.getText()), "saved account loads in a fresh process");
        String otherPort = smbUrl.replace(":" + uri.getPort() + "/", ":" + (uri.getPort() + 1) + "/");
        ui(() -> address.setText(otherPort));
        check(!remember.isChecked(), "saved credentials are scoped to the SMB port");
        ui(() -> address.setText(smbUrl.replace(uri.getHost(), "other.invalid")));
        check(!remember.isChecked(), "saved credentials are scoped to the SMB server");
        ui(() -> { address.setText(smbUrl); user.setText("another-user"); });
        check(!remember.isChecked(), "saved credentials are scoped to the account");
        ui(() -> { user.setText("viewer"); domain.setText("OTHER"); });
        check(!remember.isChecked(), "saved credentials are scoped to the domain");
        ui(() -> domain.setText(""));
        check(remember.isChecked() && password.length() == 0, "matching account can reuse its saved password");
        click("连接");
        waitFor("SMB reconnect using saved password", () -> field(plugin, "form") == null);
        loaded();
        check(list().getCount() > 0, "remembered password opens the authenticated share without typing");
        click("SMB");
        click("手动连接");
        click("账号设置");
        CheckBox savedRemember = (CheckBox) button((View) field(plugin, "form"), "记住密码");
        ui(() -> savedRemember.requestFocus());
        remoteKey(KeyEvent.KEYCODE_DPAD_CENTER);
        check(!savedRemember.isChecked() && !prefs.contains(prefKey), "remote uncheck clears the saved credentials");
    }
    void performance()throws Exception {
        File directory=new File(activity.getExternalFilesDir(null),"subfolder");directory.mkdirs();
        for(int i=0;i<600;i++)new File(directory,String.format(java.util.Locale.US,"clip-%03d.mp4",i)).createNewFile();
        row("subfolder");loaded();check(list().getCount()==600,"performance directory contains 600 entries");
        final ArrayList<Long> heartbeat=new ArrayList<>();final boolean[] running={true};
        final Handler handler=new Handler(Looper.getMainLooper());
        final Runnable pulse=new Runnable(){long last=SystemClock.uptimeMillis();public void run(){long now=SystemClock.uptimeMillis();if(running[0]){heartbeat.add(now-last);last=now;handler.postDelayed(this,16);}}};
        ui(()->handler.post(pulse));
        for(int i=0;i<20;i++){final int index=i*30;ui(()->{try{list().setSelection(index);}catch(Exception e){throw new RuntimeException(e);}});waitForIdleSync();Thread.sleep(32);}
        ui(()->{running[0]=false;handler.removeCallbacks(pulse);});
        Collections.sort(heartbeat);if(!heartbeat.isEmpty())log("PERF main_queue_p95_ms="+heartbeat.get(Math.min(heartbeat.size()-1,(int)(heartbeat.size()*.95)))+" samples="+heartbeat.size());
        final long[] draw=new long[24];final int[] children={0};
        ui(()->{try{
            children[0]=list().getChildCount();android.graphics.Bitmap bitmap=android.graphics.Bitmap.createBitmap(root.getWidth(),root.getHeight(),android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas=new android.graphics.Canvas(bitmap);for(int i=0;i<28;i++){long start=System.nanoTime();root.draw(canvas);if(i>=4)draw[i-4]=System.nanoTime()-start;}bitmap.recycle();
        }catch(Exception e){throw new RuntimeException(e);}});
        Arrays.sort(draw);android.os.Debug.MemoryInfo memory=new android.os.Debug.MemoryInfo();android.os.Debug.getMemoryInfo(memory);
        check(children[0]<24,"grid only instantiates visible cards: "+children[0]);
        log("PERF software_draw_p95_ms="+(draw[22]/1000000.0)+" process_pss_kib="+memory.getTotalPss()+" java_heap_kib="+((Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory())/1024));
        back();loaded();
    }
    public void onStart(){int result=Activity.RESULT_CANCELED;
        try {
            activity=startActivitySync(new Intent(getTargetContext(),ProbeActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TASK));log("ACTIVITY_READY");if(Build.VERSION.SDK_INT>=29){if(!activity.hasWindowFocus())log("WAIT_FOREGROUND");waitFor("probe activity foreground",()->activity.hasWindowFocus());}
            try{cpuOverlayPaused=activity.stopService(new Intent().setComponent(cpuOverlay));}catch(SecurityException ignored){}
            File jar=new File(activity.getFilesDir(),"file-browser.jar");
            if(jar.exists()&&!jar.delete())throw new IOException("Cannot replace probe-owned JAR");
            try(InputStream in=pluginInput();OutputStream out=new FileOutputStream(jar)){byte[] b=new byte[32768];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}
            jar.setReadOnly();verifyJar(jar);File dex=activity.getDir("dex",0);loader=new DexClassLoader(jar.getPath(),dex.getPath(),null,getClass().getClassLoader());
            plugin=(ChannelPlugin)loader.loadClass("xiao.bu.channel.files.FileBrowserPlugin").newInstance();
            ui(()->{try{root=plugin.create(activity,loader,new JSONObject(),new ChannelPlugin.DirectoryHost(){
                public void play(String url){}public void status(String text){}public void configureBrowser(android.webkit.WebView web){}
                public void chooseFiles(android.webkit.ValueCallback<Uri[]> callback,String type,boolean multiple){callback.onReceiveValue(new Uri[]{Uri.fromFile(new File(activity.getExternalFilesDir(null),"sample.mp4"))});}
                public void chooseDirectory(android.webkit.ValueCallback<Uri[]> callback){callback.onReceiveValue(null);}
            });activity.setContentView(root);watchVideoCreation();}catch(Exception e){throw new RuntimeException(e);}});
            check(Build.VERSION.SDK_INT>=14,"Android "+Build.VERSION.RELEASE+" / API "+Build.VERSION.SDK_INT);loaded();
            if (Boolean.parseBoolean(args.getString("playbackReturn"))) { playbackReturn(); result = Activity.RESULT_OK; return; }
            if (args.containsKey("rememberPassword")) { rememberPassword(args.getString("rememberPassword")); result = Activity.RESULT_OK; return; }
            if (args.containsKey("navigation")) { browseNavigation(args.getString("navigation")); result = Activity.RESULT_OK; return; }
            if (Boolean.parseBoolean(args.getString("music"))) {
                checkLocalMusic();
                result = Activity.RESULT_OK;
                return;
            }
            if(Boolean.parseBoolean(args.getString("previews"))){previews();result=Activity.RESULT_OK;return;}
            if(Boolean.parseBoolean(args.getString("screenshots"))){
                log("CAPTURE browser");Thread.sleep(2000);
                row("本机存储");row("Android");row("data");row("xiao.bu.filebrowserprobe");row("files");loaded();log("CAPTURE media");Thread.sleep(2000);
                click("外接存储");loaded();log("CAPTURE external");Thread.sleep(2000);click("SMB");
                waitFor("scan screenshots",()->{LinearLayout scan=(LinearLayout)field(plugin,"discovery");String text=((TextView)scan.findViewWithTag("scan-status")).getText().toString();return text.contains("扫描完成")||text.contains("未发现");});
                log("CAPTURE discovery");Thread.sleep(2000);click("手动连接");
                ui(()->((android.view.inputmethod.InputMethodManager)activity.getSystemService(Context.INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(root.getWindowToken(),0));
                log("CAPTURE connection");Thread.sleep(2000);result=Activity.RESULT_OK;return;
            }
            check(button(root,"添加文件夹")==null,"modern directory picker hidden on old Android");
            row("本机存储");row("Android");row("data");row("xiao.bu.filebrowserprobe");row("files");loaded();
            Set<String> local = new HashSet<>();
            for (int i=0;i<list().getCount();i++) local.add(String.valueOf(field(list().getAdapter().getItem(i),"name")));
            check(local.contains("sample.mp4") && local.contains("subfolder") && !local.contains("hidden.txt"),
                    "local video and subdirectory are shown, text file is filtered");
            row("sample.mp4");playback("local");back();check(video()==null,"local return releases player");
            if(Boolean.parseBoolean(args.getString("localOnly"))){result=Activity.RESULT_OK;return;}
            if(Boolean.parseBoolean(args.getString("perf")))performance();
            boolean skipScan=Boolean.parseBoolean(args.getString("skipScan"));
            if (!skipScan) {
                click("SMB");
                waitFor("LAN scan",()->{LinearLayout scan=(LinearLayout)field(plugin,"discovery");return scan!=null&&((TextView)scan.findViewWithTag("scan-status")).getText().toString().contains("扫描完成");});
                ui(()->{try{
                    LinearLayout scan=(LinearLayout)field(plugin,"discovery");
                    GridView devices=(GridView)scan.findViewWithTag("scan-devices");
                    int found=-1;
                    for(int i=0;i<devices.getCount();i++) {
                        java.net.URI uri=java.net.URI.create(String.valueOf(devices.getAdapter().getItem(i)));
                        if(args.getString("scanHost").equals(uri.getHost())) found=i;
                    }
                    check(found>=0,"automatic LAN discovery found fixture host");
                    devices.performItemClick(null,found,found);
                    check(field(plugin,"form")==null,"choosing a host never opens the account form");
                    ((ChannelPlugin.NativePage)plugin).onBack();
                }catch(Exception e){throw new RuntimeException(e);}});
            }
            ui(()->{try{
                boolean guest=Boolean.parseBoolean(args.getString("guest"));
                smbForm(args.getString("smb"),guest?"":"viewer",guest?"":"test-password","");
            }catch(Exception e){throw new RuntimeException(e);}});
            click("连接");waitFor("SMB connection",()->{java.util.concurrent.Future<?> job=(java.util.concurrent.Future<?>)field(plugin,"pending");if(job.isDone())job.get();if(message().contains("失败"))throw new AssertionError(message());return field(plugin,"form")==null;});check(true,"SMB connection form accepted");loaded();row("电影 sample.mp4");playback("smb");
            Object proxy=field(plugin,"proxy");String proxyUrl=(String)proxy.getClass().getMethod("url").invoke(proxy);
            back();check(video()==null&&field(plugin,"proxy")==null,"SMB return releases player and proxy");
            try{new java.net.Socket("127.0.0.1",new java.net.URL(proxyUrl).getPort()).close();throw new AssertionError("proxy port still open");}catch(java.net.ConnectException expected){check(true,"SMB proxy port closed");}
            loaded();check(!activity.getSharedPreferences("file-browser",0).getAll().containsValue("test-password"),"SMB password not persisted");
            check(true,"delivered JAR loaded through DexClassLoader");result=Activity.RESULT_OK;
        }catch(Throwable error){log("FAIL "+android.util.Log.getStackTraceString(error));
            try{if(loader!=null&&plugin!=null&&field(plugin,"form")!=null){
                Object session=loader.loadClass("xiao.bu.channel.files.SmbSession").getConstructor(String.class,String.class,String.class,String.class).newInstance(args.getString("smb"),"","viewer","test-password");
                try{session.getClass().getMethod("list",String.class).invoke(session,args.getString("smb"));}finally{session.getClass().getMethod("close").invoke(session);}
            }}catch(Throwable detail){log("SMB_DIAGNOSTIC "+android.util.Log.getStackTraceString(detail));}
        }
        finally{ui(()->{if(plugin!=null)plugin.dispose();if(activity!=null){if(cpuOverlayPaused)try{activity.startService(new Intent().setComponent(cpuOverlay));}catch(SecurityException ignored){}activity.finish();}});Bundle end=new Bundle();end.putString("stream",report.toString()+"FILE_BROWSER_RESULT="+(result==Activity.RESULT_OK?"PASS":"FAIL")+"\n");finish(result,end);}
    }
}
