package xiao.bu.channel.tvbox;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.FocusFinder;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import okhttp3.OkHttpClient;
import org.json.JSONArray;
import org.json.JSONObject;
import xiao.bu.channel.bl.BlUi;
import xiao.bu.tv.jar.ChannelPlugin;

public final class TvBoxPlugin implements ChannelPlugin, ChannelPlugin.NativePage {
    private static final int VIDEO_COLUMNS = 4;
    private static final int MAX_HISTORY = 16;
    private static final int SEARCH_RESULTS_PER_SITE = 12;
    private static final int MAX_SEARCH_RESULTS = 160;
    private static final int HEADER_ITEM_HEIGHT = 48;
    private static final int CHOICE_ROW_GAP = 10;
    private static final boolean KITKAT = android.os.Build.VERSION.SDK_INT <= 19;
    private static final boolean ICE_CREAM_SANDWICH = android.os.Build.VERSION.SDK_INT <= 15;

    private enum Tab { SITES, HOME, CATEGORIES, SEARCH, FAVORITES, PLAYBACK_HISTORY }

    private interface Load { Runnable run() throws Exception; }
    private interface Submit { void accept(String text); }
    private interface OpenEpisode { void open(int index); }

    private static final class Screen {
        final Tab tab;
        final String title;
        final boolean landing;
        final Runnable render;
        int selection;
        long selectedSearchHit = AdapterView.INVALID_ROW_ID;
        boolean headerCategory;
        SearchRun search;
        List<Choice> stationChoices = Collections.emptyList();
        List<BoxSource.Site> stationSites;
        String stationUrl;
        Screen stationParent;
        Screen homeStations;
        BoxSource.Site homeSite;

        Screen(Tab tab, String title, boolean landing, Runnable render) {
            this.tab = tab;
            this.title = title;
            this.landing = landing;
            this.render = render;
        }

        boolean isHome() {
            return tab == Tab.HOME && landing;
        }
    }

    private static final class Choice {
        final String title;
        final Runnable action;

        Choice(String title, Runnable action) {
            this.title = title;
            this.action = action;
        }
    }

    private static final class StationPage {
        final String url;
        final List<BoxSource.Site> sites;
        final List<BoxSource.Repository> repositories;

        StationPage(String url, List<BoxSource.Site> sites, List<BoxSource.Repository> repositories) {
            this.url = url;
            this.sites = sites;
            this.repositories = repositories;
        }
    }

    private enum HomeFailure { NONE, RETRYABLE, UNSUPPORTED }

    private static final class SiteHome {
        final BoxSource.Site site;
        final JSONArray categories, videos;
        final JSONObject filters;
        final String notice;
        final HomeFailure failure;
        final long created = android.os.SystemClock.elapsedRealtime();

        SiteHome(BoxSource.Site site, JSONArray categories, JSONArray videos, JSONObject filters, String notice) {
            this(site, categories, videos, filters, notice, HomeFailure.NONE);
        }

        SiteHome(BoxSource.Site site, JSONArray categories, JSONArray videos, JSONObject filters, String notice,
                HomeFailure failure) {
            this.site = site;
            this.categories = categories;
            this.videos = videos;
            this.filters = filters;
            this.notice = notice;
            this.failure = failure;
        }
    }

    private static final class SearchHit {
        final BoxSource.Site site;
        final JSONObject item;
        final String key;
        final int rank;
        long stableId;

        SearchHit(BoxSource.Site site, JSONObject item, String key, int rank) {
            this.site = site;
            this.item = item;
            this.key = key;
            this.rank = rank;
        }
    }

    private static final class CardPresentation {
        final String title, facts, remark, description, artwork;
        CardPresentation(String title, String facts, String remark, String description, String artwork) {
            this.title = title;
            this.facts = facts;
            this.remark = remark;
            this.description = description;
            this.artwork = artwork;
        }
    }
    private static final class SearchRun {
        final String query;
        final List<BoxSource.Site> sites, failures = new ArrayList<>();
        final List<SearchHit> hits = new ArrayList<>();
        final Set<String> ids = new HashSet<>();
        final Set<BoxSource> sessions = Collections.synchronizedSet(new HashSet<BoxSource>());
        SearchFanout<BoxSource.Site, JSONArray> fanout;
        BaseAdapter adapter;
        Button stop, retry;
        int completed;
        long nextHitId;
        volatile boolean stopped;
        boolean finished, timedOut;
        SearchRun(String query, List<BoxSource.Site> sites) { this.query = query; this.sites = sites; }

        boolean add(SearchHit hit) {
            if (hits.size() == MAX_SEARCH_RESULTS && hit.rank >= hits.get(hits.size() - 1).rank) return false;
            if (!ids.add(hit.key)) return false;
            int position = hits.size();
            while (position > 0 && hits.get(position - 1).rank > hit.rank) position--;
            hit.stableId = ++nextHitId;
            hits.add(position, hit);
            if (hits.size() > MAX_SEARCH_RESULTS) ids.remove(hits.remove(MAX_SEARCH_RESULTS).key);
            return true;
        }

        int positionOf(long id) {
            for (int index = 0; index < hits.size(); index++) {
                if (hits.get(index).stableId == id) return index;
            }
            return -1;
        }
    }

    private static final class PlayLine {
        final String name, vodId;
        final boolean music;
        final List<Episode> episodes = new ArrayList<>();

        PlayLine(String name, String vodId, boolean music) {
            this.name = name;
            this.vodId = vodId;
            this.music = music;
        }
    }

    private static final class Episode {
        final BoxSource.Site site;
        final String title, flag, id;

        Episode(BoxSource.Site site, String title, String flag, String id) {
            this.site = site;
            this.title = title;
            this.flag = flag;
            this.id = id;
        }
    }

    private static final class RoutePlayback {
        final Screen owner;
        final String title;
        final List<PlayLine> lines;
        final Set<Integer> failed;
        final int selected, episode;
        boolean recorded;

        RoutePlayback(Screen owner, String title, List<PlayLine> lines, int selected, int episode) {
            this(owner, title, lines, selected, episode, new HashSet<>());
        }

        private RoutePlayback(Screen owner, String title, List<PlayLine> lines, int selected, int episode,
                Set<Integer> failed) {
            this.owner = owner;
            this.title = title;
            this.lines = lines;
            this.selected = selected;
            this.episode = episode;
            this.failed = failed;
        }

        RoutePlayback at(int line, int item) {
            return new RoutePlayback(owner, title, lines, line, item, failed);
        }

        int matchingEpisode(int route) {
            String name = lines.get(selected).episodes.get(episode).title;
            List<Episode> alternatives = lines.get(route).episodes;
            for (int i = 0; i < alternatives.size(); i++) {
                if (name.equals(alternatives.get(i).title)) return i;
            }
            return episode < alternatives.size() ? episode : -1;
        }
    }

    private RoutePlayback playback;
    private Dialog episodeDialog;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ThreadPoolExecutor homeLoads = new ThreadPoolExecutor(2, 2, 15, TimeUnit.SECONDS,
            new ArrayBlockingQueue<Runnable>(1));
    private final Handler homeResults = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor recommendations=new ThreadPoolExecutor(2,2,10,TimeUnit.SECONDS,new ArrayBlockingQueue<Runnable>(2));
    private final List<Future<?>> recommendationJobs=new ArrayList<>();
    private final Set<BoxSource> recommendationSessions=Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<BoxSource,Boolean>());
    private Runnable previewRequest;
    private Runnable artworkPreview;
    private Future<?> previewJob;
    private BoxSource previewSession;
    private final BoxDataCache pages=new BoxDataCache();
    private final ExecutorService categoryWorker = Executors.newSingleThreadExecutor(task -> new Thread(() -> {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        task.run();
    }, "tvbox-categories"));
    private final Runnable categoryWarmup = this::prefetchCategories;
    private Future<?> categoryJob;
    private BoxSource categorySession;
    private static final class CategoryBatch {
        volatile BoxDataCache.WarmPage page;
        volatile boolean claimed;
    }
    private CategoryBatch warming;
    private int recommendationEpoch;
    private final int searchConcurrency = android.os.Build.VERSION.SDK_INT < 21 ? 2 : 3;
    private final ThreadPoolExecutor searches = new ThreadPoolExecutor(searchConcurrency, searchConcurrency,
            20, TimeUnit.SECONDS, new ArrayBlockingQueue<Runnable>(6));
    private final Map<String, SiteHome> homes = new LinkedHashMap<String, SiteHome>(8, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, SiteHome> entry) { return size() > 8; }
    };
    private final ArrayDeque<Screen> history = new ArrayDeque<>();
    private final Map<String, JSONObject> selectedFilters = new HashMap<>();
    private BoxUi ui;
    private BoxArt art;
    private Context context;
    private VodHost host;
    private BoxSource source;
    private BoxHttp http;
    private BoxHttp browseHttp;
    private FrameLayout container;
    private ImageView backdropArt;
    private ImageView ambientArt;
    private Bitmap ambientBlur, browsingScene, shownAmbient;
    private boolean cinemaScene;
    private final Drawable browsingShade = BoxBackdrop.scrim(false);
    private final Drawable cinemaShade = BoxBackdrop.scrim(true);
    private View backdropShade;
    private BoxGlass controlGlass;
    private String backdropKey="";
    private int backdropGeneration;
    private BoxDashPlayer dashPlayer;
    private BoxSniffer sniffer;
    private LinearLayout root, body, actions;
    private TextView heading, status;
    private HorizontalScrollView categoryTabs;
    private LinearLayout categoryButtons;
    private BoxSource.Site headerSite;
    private JSONArray headerCategories;
    private boolean headerHome;
    private GridView grid;
    private BoxHomePage homePage;
    private Dialog homeMenu;
    private FrameLayout stationPicker;
    private Button homeSite, homeCategories, homeSearch, homeFavorites, homeHistory;
    private final Map<String, BoxSource.Site> knownSites = new HashMap<>();
    private BoxFavorites favorites;
    private BoxPlaybackHistory playbackHistory;
    private JSONObject featuredItem;
    private View primary;
    private Screen screen, stations;
    private SiteHome currentSite;
    private String configUrl;
    private SharedPreferences lastSites;
    private Future<?> pending;
    private boolean pendingAutoAdvance;
    private BoxSource pendingHome;
    private Runnable homeTimeout;
    private Dialog loadingDialog;
    private String statusBeforeInlineLoading;
    private volatile boolean disposed;
    private int generation;
    private android.content.SharedPreferences authorizationPreferences;
    private android.content.SharedPreferences.OnSharedPreferenceChangeListener authorizationListener;
    private long authorizationFeedbackUntil;
    private CloudLoginAction cloudLoginAction;

    private static final class CloudLoginAction {
        final BoxSource.Site site;
        final String command;
        final Screen screen;

        CloudLoginAction(BoxSource.Site site, String command, Screen screen) {
            this.site = site;
            this.command = command;
            this.screen = screen;
        }
    }

    @Override public View create(Context context, ClassLoader assets, JSONObject config, Host base) throws Exception {
        if (!(base instanceof VodHost)) throw new IOException("请更新 nTv 以运行 TVBox");
        xiao.bu.channel.bl.DashCodecWarmup.start();
        host = (VodHost) base;
        this.context = context;
        ui = new BoxUi(context);
        http = new BoxHttp((OkHttpClient) host.httpClient());
        browseHttp = http.isolated();
        source = new BoxSource(context, host, assets, browseHttp);
        favorites = new BoxFavorites(context);
        playbackHistory = new BoxPlaybackHistory(context);
        homeLoads.allowCoreThreadTimeOut(true);
        int screenWidth = Math.max(context.getResources().getDisplayMetrics().widthPixels,
                context.getResources().getDisplayMetrics().heightPixels);
        int thumbnailEdge = KITKAT
                ? Math.min(640, Math.max(320, screenWidth / 3)) : 640;
        art = new BoxArt(context, assets, http, thumbnailEdge);
        container = new FrameLayout(context) {
            @Override protected void onVisibilityChanged(View changedView, int visibility) {
                super.onVisibilityChanged(changedView, visibility);
                if (changedView == this && visibility == View.VISIBLE && pendingAutoAdvance) cancelPending();
            }

            @Override public boolean dispatchKeyEvent(KeyEvent event) {
                boolean hadFocus=hasFocus();
                if(super.dispatchKeyEvent(event))return true;
                if(!hadFocus){
                    if(dashPlayer!=null&&dashPlayer.isShown())return dashPlayer.dispatchKeyEvent(event);
                    if(root!=null&&root.isShown())return root.dispatchKeyEvent(event);
                }
                return false;
            }
        };container.setBackgroundColor(0xff000000);
        container.setBackgroundDrawable(ui.backdrop());
        ambientArt=new ImageView(context);ambientArt.setScaleType(ImageView.ScaleType.CENTER_CROP);
        container.addView(ambientArt,new FrameLayout.LayoutParams(-1,-1));
        backdropArt = new BoxBackdrop(context,0);backdropArt.setVisibility(View.GONE);
        container.addView(backdropArt,new FrameLayout.LayoutParams(-1,-1));
        backdropShade = new View(context);
        backdropShade.setBackgroundDrawable(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,new int[]{0xee061019,0xaa061019,0x19061019}));
        backdropShade.setVisibility(View.GONE);container.addView(backdropShade,new FrameLayout.LayoutParams(-1,-1));
        root = new LinearLayout(context) {
            @Override public boolean dispatchKeyEvent(KeyEvent event) {
                int direction = focusDirection(event.getKeyCode());
                if (event.getAction() == KeyEvent.ACTION_DOWN && event.getKeyCode() != KeyEvent.KEYCODE_BACK) {
                    if (homePage != null && event.getRepeatCount() == 0) homePage.restartRotation();
                }
                if(event.getAction()==KeyEvent.ACTION_DOWN&&findFocus()==null
                        &&(direction!=0||event.getKeyCode()==KeyEvent.KEYCODE_DPAD_CENTER
                            ||event.getKeyCode()==KeyEvent.KEYCODE_ENTER)){
                    focusContent();
                    boolean carouselMove = homePage != null && homePage.isFocused()
                            && (direction == View.FOCUS_LEFT || direction == View.FOCUS_RIGHT);
                    if (!carouselMove && direction != 0 && findFocus() != null) return true;
                }
                if (homePage != null && homePage.handleKey(event)) return true;
                if (homePage != null && homePage.isFocused() && direction == View.FOCUS_UP
                        && event.getAction() == KeyEvent.ACTION_DOWN && categoryButtons.getChildCount() > 0
                        && categoryButtons.getChildAt(0).requestFocus()) return true;
                if (super.dispatchKeyEvent(event)) return true;
                if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
                if (direction == 0) return false;
                View next = FocusFinder.getInstance().findNextFocus(this, findFocus(), direction);
                return next != null && next.requestFocus(direction);
            }
            @Override public boolean dispatchTouchEvent(android.view.MotionEvent event) {
                int action = event.getActionMasked();
                if (homePage != null && (action == android.view.MotionEvent.ACTION_DOWN
                        || action == android.view.MotionEvent.ACTION_UP)) {
                    homePage.restartRotation();
                }
                return super.dispatchTouchEvent(event);
            }
        };
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBaselineAligned(false);
        root.setBackgroundColor(0x00000000);
        root.setPadding(ui.px(24), ui.px(32), ui.px(32), ui.px(24));
        LinearLayout page = ui.vertical();
        controlGlass = new BoxGlass(page, container, ui.px(28), Math.max(1, ui.px(1)));
        ui.material(controlGlass);
        root.addView(page, new LinearLayout.LayoutParams(0, -1, 1));
        LinearLayout header = ui.horizontal();
        header.setBaselineAligned(false);
        homeSite = ui.homeButton("站点", true);
        Drawable siteChevron = ui.navigationIcon(BoxIcon.CHEVRON_DOWN);
        int chevronSize = ui.px(22);
        siteChevron.setBounds(0, 0, chevronSize, chevronSize);
        homeSite.setCompoundDrawables(null, null, siteChevron, null);
        homeSite.setCompoundDrawablePadding(ui.px(9));
        homeSite.setContentDescription("切换站点");
        homeSite.setMaxWidth(ui.px(215));
        homeSite.setOnClickListener(view -> openHomeStations());
        LinearLayout.LayoutParams stationSize = new LinearLayout.LayoutParams(-2, ui.px(HEADER_ITEM_HEIGHT));
        stationSize.rightMargin = ui.px(20);
        header.addView(homeSite, stationSize);
        homeCategories = homeHeaderAction(header, "分类", -1, () -> switchTab(Tab.CATEGORIES));
        homeCategories.setVisibility(View.GONE);
        heading = ui.title("");
        heading.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.px(30));
        heading.setSingleLine(true);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(heading, new LinearLayout.LayoutParams(0, ui.px(56), 1));
        categoryTabs = new HorizontalScrollView(context);
        categoryTabs.setHorizontalScrollBarEnabled(false);
        categoryTabs.setOverScrollMode(View.OVER_SCROLL_NEVER);
        categoryButtons = ui.horizontal();
        categoryButtons.setBaselineAligned(false);
        categoryTabs.addView(categoryButtons);
        categoryTabs.setVisibility(View.GONE);
        LinearLayout.LayoutParams tabsSize = new LinearLayout.LayoutParams(0, ui.px(HEADER_ITEM_HEIGHT), 1);
        tabsSize.rightMargin = ui.px(12);
        header.addView(categoryTabs, tabsSize);
        actions = ui.horizontal();
        header.addView(actions, new LinearLayout.LayoutParams(-2, -2));
        homeSearch = homeHeaderAction(header, "搜索", 3, () -> switchTab(Tab.SEARCH));
        homeFavorites = homeHeaderAction(header, "收藏", 9, this::openFavorites);
        homeHistory = homeHeaderAction(header, "历史", -1, this::openPlaybackHistory);
        linkHomeHeader(homeSite);
        linkHomeHeader(homeCategories);
        linkHomeHeader(homeSearch);
        linkHomeHeader(homeFavorites);
        linkHomeHeader(homeHistory);
        TextView clock = ui.text("", 24, BoxUi.TEXT);
        clock.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        clock.setPadding(ui.px(12), 0, 0, 0);
        header.addView(clock, new LinearLayout.LayoutParams(-2, ui.px(HEADER_ITEM_HEIGHT)));
        Runnable updateClock = new Runnable() {
            public void run() {
                if (disposed) return;
                clock.setText(android.text.format.DateFormat.format("HH:mm", new java.util.Date()));
                main.postDelayed(this, 30000);
            }
        };
        updateClock.run();
        page.addView(header,new LinearLayout.LayoutParams(-1,ui.px(64)));
        status = ui.text("", 16, BlUi.SUB);
        status.setMaxLines(2);
        status.setPadding(0, ui.px(6), 0, ui.px(6));
        page.addView(status);
        body = ui.vertical();
        body.setPadding(0,ui.px(16),ui.px(4),0);
        page.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));

        configUrl = config.optString("url").trim();
        lastSites = context.getSharedPreferences("tvbox-last-sites", Context.MODE_PRIVATE);
        show(unconfiguredScreen(), false);
        if (!configUrl.isEmpty()) openDefaultSite();
        container.addView(root, new FrameLayout.LayoutParams(-1, -1));
        sniffer = new BoxSniffer(context, container, http);
        source.setSniffer(sniffer);
        authorizationPreferences = context.getSharedPreferences("spUtils", Context.MODE_PRIVATE);
        authorizationListener = (preferences, key) -> {
            if (key == null || !key.matches("(?i)(?:quark|uc|baidu|bd|ali|aliyun).*?(?:cookie|token|_ck|_st)$")) return;
            boolean quark = key.regionMatches(true, 0, "quark", 0, 5);
            main.post(() -> {
                if (disposed) return;
                cancelCategoryPrefetch();
                source.invalidateLoaders();
                homes.clear();pages.clear();cancelRecommendations();
                if (pending != null) cancelPending();
                boolean feedback = android.os.SystemClock.uptimeMillis() <= authorizationFeedbackUntil;
                authorizationFeedbackUntil = 0;
                if (!feedback) return;
                CloudLoginAction login = cloudLoginAction;
                if (quark && login != null && login.screen == screen && storedAuthorization(preferences, key)) {
                    BoxCloudLoginPanel.refresh(root, main, () -> runSiteAction(login.site, login.command, false),
                            () -> !disposed && root.isShown() && screen == login.screen
                                    && cloudLoginAction == login && pending == null);
                }
                String text = quark ? "夸克授权信息已更新" : "网盘授权信息已更新";
                message(text);
                android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_LONG).show();
            });
        };
        authorizationPreferences.registerOnSharedPreferenceChangeListener(authorizationListener);
        return container;
    }

    private static boolean storedAuthorization(android.content.SharedPreferences preferences, String key) {
        try { return !preferences.getString(key, "").trim().isEmpty(); }
        catch (ClassCastException unexpectedType) { return false; }
    }

    private void switchTab(Tab tab) {
        if (pending != null || screen.tab == tab && screen.landing) return;
        if (currentSite == null && tab != Tab.SITES && tab != Tab.SEARCH) return;
        switch (tab) {
            case SITES:
                show(stations == null ? unconfiguredScreen() : stations, true);
                break;
            case HOME:
                show(homeScreen(currentSite), true);
                break;
            case CATEGORIES:
                show(categoryScreen(currentSite), true);
                break;
            case SEARCH:
                show(searchScreen(currentSite, false), true);
                break;
        }
    }

    private Screen unconfiguredScreen() {
        return new Screen(Tab.SITES, "TVBox", true, () -> {
            if (!configUrl.isEmpty()) {
                primary = action(body, "重新加载", this::openDefaultSite);
                return;
            }
            TextView hint=ui.text("请在插件地址的 url 参数中指定配置源",24,BoxUi.SUB);
            hint.setPadding(0,ui.px(24),0,ui.px(16));body.addView(hint);
            body.addView(ui.text("tvbox.jar?url=配置地址",22,BoxUi.TEXT));
        });
    }

    private void openDefaultSite() {
        String url = configUrl;
        JSONArray saved = lastSitePath(url);
        load("正在加载配置…", () -> {
            List<StationPage> pages = startupPages(url, saved);
            BoxSource.Site initial = startupSite(pages, saved);
            return () -> {
                clearHistory();
                resetStationContent();
                Screen parent = null;
                for (StationPage page : pages) parent = stationScreen(page, parent);
                stations = parent;
                if (initial == null) {
                    show(stations, false);
                    if (!stations.stationChoices.isEmpty()) message("自动加载分站失败，请选择分站");
                    return;
                }
                show(new Screen(Tab.HOME, initial.name, false, () ->
                        primary = action(body, "选择站点", () -> show(stations, false))), false);
                openSite(initial);
            };
        });
    }

    private JSONArray lastSitePath(String url) {
        try { return new JSONArray(lastSites.getString(url, "[]")); }
        catch (org.json.JSONException | ClassCastException invalid) { return new JSONArray(); }
    }

    private List<StationPage> startupPages(String url, JSONArray saved) throws Exception {
        List<StationPage> pages = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        while (pages.size() < MAX_HISTORY && visited.add(url)) {
            StationPage page;
            try { page = readStationPage(url); }
            catch (Exception failure) {
                if (pages.isEmpty() || Thread.currentThread().isInterrupted()) throw failure;
                break;
            }
            pages.add(page);
            String next = pages.size() < saved.length() ? saved.optString(pages.size() - 1) : "";
            String child = null;
            for (BoxSource.Repository repo : page.repositories) {
                if (repo.url.equals(next)) {
                    child = repo.url;
                    break;
                }
            }
            if (child == null) {
                if (firstSite(page.sites) != null || page.repositories.isEmpty()) break;
                child = page.repositories.get(0).url;
            }
            url = child;
        }
        return pages;
    }

    private static BoxSource.Site startupSite(List<StationPage> pages, JSONArray saved) {
        StationPage page = pages.get(pages.size() - 1);
        if (saved.length() == pages.size()) {
            boolean sameRepository = true;
            for (int i = 1; i < pages.size(); i++) {
                if (!pages.get(i).url.equals(saved.optString(i - 1))) {
                    sameRepository = false;
                    break;
                }
            }
            if (sameRepository) {
                String id = saved.optString(saved.length() - 1);
                for (BoxSource.Site site : page.sites) {
                    if (!stationNotice(site) && rememberedSiteKey(site).equals(id)) return site;
                }
            }
        }
        return firstSite(page.sites);
    }

    private static BoxSource.Site firstSite(List<BoxSource.Site> sites) {
        for (BoxSource.Site site : sites) if (!stationNotice(site)) return site;
        return null;
    }

    private static boolean stationNotice(BoxSource.Site site) {
        return site.ext.isEmpty() && site.name.contains("请勿") && site.name.contains("广告");
    }

    private static String rememberedSiteKey(BoxSource.Site site) {
        return site.key.isEmpty() ? "api:" + site.api : "key:" + site.key;
    }

    private void rememberSite(BoxSource.Site site) {
        if (stations == null || stations.stationSites == null || !stations.stationSites.contains(site)) return;
        ArrayDeque<String> path = new ArrayDeque<>();
        for (Screen page = stations; page.stationParent != null; page = page.stationParent) {
            path.addFirst(page.stationUrl);
        }
        path.addLast(rememberedSiteKey(site));
        lastSites.edit().putString(configUrl, new JSONArray(path).toString()).apply();
    }

    private StationPage readStationPage(String url) throws Exception {
        source.load(url);
        return new StationPage(url, source.sites(), source.repositories());
    }

    private void openRepository(String url, Screen parent) {
        load("正在加载配置…", () -> {
            StationPage page = readStationPage(url);
            return () -> {
                resetStationContent();
                show(stationScreen(page, parent), true);
            };
        });
    }

    private void resetStationContent() {
        homes.clear();
        pages.clear();
        cancelRecommendations();
        currentSite = null;
    }

    private Screen stationScreen(StationPage page, Screen parent) {
        List<Choice> choices = new ArrayList<>();
        Screen next = new Screen(Tab.SITES, "站点", true, () -> {
            choices(body, choices, 4, 64);
            if (choices.isEmpty()) message("配置里没有可用站点");
        });
        next.stationChoices = choices;
        next.stationSites = page.sites;
        next.stationUrl = page.url;
        next.stationParent = parent;
        for (BoxSource.Repository repo : page.repositories) {
            choices.add(new Choice(repo.name, () -> openRepository(repo.url, next)));
        }
        for (BoxSource.Site site : page.sites) {
            knownSites.put(siteKey(site), site);
            choices.add(new Choice(site.name, () -> openSite(site)));
        }
        if (parent != null) {
            choices.add(new Choice("上一级配置", () -> {
                if (history.peek() == parent) history.pop();
                show(parent, false);
            }));
        }
        return next;
    }

    private void openSite(BoxSource.Site site) {
        if (pending != null) return;
        cancelCategoryPrefetch();
        cancelRecommendations();
        if (stationNotice(site)) {
            SiteHome notice = new SiteHome(site, null, null, null, site.name);
            Screen home = new Screen(Tab.HOME, site.name, true, () -> {
                currentSite = notice;
                categoryHeader(notice, "");
                message(site.name);
            });
            home.homeSite = site;
            show(home, false);
            return;
        }
        SiteHome cached = homes.get(siteKey(site));
        if (cached != null && android.os.SystemClock.elapsedRealtime() - cached.created < 120000) {
            rememberSite(site);
            currentSite=cached;show(homeScreen(cached),false);if(!hasVideos(cached.videos)&&cached.notice.isEmpty())startRecommendations(cached);
            return;
        }
        BoxSource session = source.homeSession();
        pendingHome = session;
        int request = ++generation;
        try {
            pending = homeLoads.submit(() -> {
                JSONObject data;
                String notice = "";
                HomeFailure failure = HomeFailure.NONE;
                boolean selected = false;
                try {
                    session.select(site);
                    selected = true;
                    data = session.home();
                } catch (Exception | LinkageError | AssertionError error) {
                    String compatibility = JavaSpider.incompatibleNativeAbi(error)
                            ? "当前设备架构与此站点的爬虫不兼容" : unsupportedAndroid(error);
                    data = new JSONObject();
                    if (compatibility != null) {
                        notice = compatibility;
                        failure = HomeFailure.UNSUPPORTED;
                    } else {
                        notice = failureDetail(error, selected ? "站点首页加载失败" : "站点爬虫初始化失败");
                        failure = HomeFailure.RETRYABLE;
                    }
                }
                if (Thread.currentThread().isInterrupted() || disposed) {
                    session.close();
                    return;
                }
                SiteHome model = new SiteHome(site, data.optJSONArray("class"), data.optJSONArray("list"),
                        data.optJSONObject("filters"), notice, failure);
                homeResults.post(() -> finishHome(request, session, model));
            });
            showLoading("正在加载站点…");
            // Some third-party clients ignore cancellation or never deliver a
            // home result. Leave the station picker usable even in that case.
            homeTimeout = () -> {
                if (disposed || generation != request || pendingHome != session || pending == null) return;
                cancelPending();
                SiteHome timeout = new SiteHome(site, null, null, null,
                        "站点首页加载超时，可重试或切换分站", HomeFailure.RETRYABLE);
                show(homeScreen(timeout), false);
            };
            // A cold Python run can include a verified runtime update, extraction,
            // spider initialization and multiple category requests on old TVs.
            main.postDelayed(homeTimeout, site.python() ? 90000L : 25000L);
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            pendingHome = null;
            session.close();
            message("站点请求仍在结束，请稍后从站点列表重试，或使用搜索");
        }
    }

    private void finishHome(int request, BoxSource session, SiteHome model) {
        if (disposed) {
            new Thread(session::close, "tvbox-home-cleanup").start();
            return;
        }
        if (generation != request) {
            worker.execute(session::close);
            return;
        }
        pendingHome = null;
        finishLoading();
        RecoveredHome recovered = session.recoveredPage();
        if (recovered != null) {
            pages.putEncoded(categoryCacheKey(model.site, recovered.category, 1, recovered.filters), recovered.encodedPage);
        }
        worker.execute(() -> {
            try {
                source.adoptHome(session);
            } finally {
                session.close();
            }
        });
        currentSite = model;
        if (model.notice.isEmpty() || model.categories != null || hasVideos(model.videos)) {
            homes.put(siteKey(model.site), model);
            rememberSite(model.site);
        }
        show(homeScreen(model), false);
        if (!hasVideos(model.videos) && model.notice.isEmpty()) startRecommendations(model);
    }
    private static String siteKey(BoxSource.Site site) { return site.origin + "\n" + site.key + "\n" + site.api; }

    private void cancelRecommendations(){
        recommendationEpoch++;for(Future<?> job:recommendationJobs)job.cancel(true);recommendationJobs.clear();
        for(BoxSource session:recommendationSessions)session.cancelRequests();recommendationSessions.clear();recommendations.purge();
    }
    private void startRecommendations(SiteHome base){
        final int epoch=recommendationEpoch;Screen owner=screen;
        int tasks=(base.site.java()||!base.site.executable())&&base.categories!=null&&base.categories.length()>0?2:1;int[] remaining={tasks};
        message("正在获取推荐，可先浏览分类或搜索");
        for(int kind=0;kind<tasks;kind++){
            // Python calls are serialized by the runtime. Queue behind adoptHome
            // on the browsing worker instead of downloading and initializing twice.
            boolean adopted = base.site.python();
            int operation=kind;BoxSource session=adopted ? source : source.fork();
            if (!adopted) recommendationSessions.add(session);
            try{recommendationJobs.add((adopted ? worker : recommendations).submit(()->{
                JSONArray result=null;String notice="",cacheKey="";JSONObject cachedPage=null;
                try{
                    boolean ready = adopted && session.selected(base.site);
                    session.select(base.site);boolean[] prepared={base.site.javascript()||adopted};
                    if(prepared[0] && !ready)result=session.home().optJSONArray("list");
                    if(!hasVideos(result)&&operation==0)result=probeHome(session,false,"",new JSONObject(),prepared).optJSONArray("list");
                    if(!hasVideos(result)&&(operation==1||tasks==1&&base.categories!=null))for(int i=0;i<Math.min(2,base.categories.length());i++){
                        if(Thread.currentThread().isInterrupted())break;JSONObject category=base.categories.optJSONObject(i);if(category==null||category.optString("type_id").isEmpty())continue;
                        String id=category.optString("type_id");
                        if (MusicDirectory.search(base.site.api, id)) continue;
                        JSONObject values=initialFilters(id,base.filters);JSONObject data=probeHome(session,true,id,values,prepared);result=data.optJSONArray("list");
                        if(hasVideos(result)){cachedPage=data;cacheKey=siteKey(base.site)+"\n"+id+"\n1\n"+values;notice="分类 · "+category.optString("type_name",id);break;}
                    }
                }catch(Exception|LinkageError ignored){}
                finally{if(!adopted){recommendationSessions.remove(session);session.close();}}
                JSONArray items=result;String info=notice,key=cacheKey;
                String copy = cachedPage == null ? null : BoxDataCache.encode(cachedPage);
                main.post(()->{
                    if(disposed||epoch!=recommendationEpoch||screen!=owner)return;
                    if(hasVideos(items)){if(copy!=null)pages.putEncoded(key,copy);SiteHome complete=new SiteHome(base.site,base.categories,items,base.filters,info);homes.put(siteKey(base.site),complete);currentSite=complete;cancelRecommendations();show(homeScreen(complete),false);}
                    else if(--remaining[0]==0)message("站点未返回推荐，可选择分类或搜索");
                });
            }));}catch(java.util.concurrent.RejectedExecutionException busy){if(!adopted){recommendationSessions.remove(session);session.close();}if(--remaining[0]==0)message("可先选择分类或搜索");}
        }
    }
    private static JSONObject initialFilters(String category,JSONObject definitions)throws Exception{
        JSONObject values=new JSONObject();JSONArray fields=definitions==null?null:definitions.optJSONArray(category);
        for(int i=0;fields!=null&&i<Math.min(20,fields.length());i++){JSONObject field=fields.optJSONObject(i);if(field==null||field.optString("key").isEmpty())continue;JSONArray options=field.optJSONArray("value");JSONObject first=options==null?null:options.optJSONObject(0);values.put(field.optString("key"),field.has("init")?field.optString("init"):first==null?"":first.optString("v"));}
        return values;
    }

    private static JSONObject probeHome(BoxSource session,boolean category,String id,JSONObject filters,boolean[] prepared)throws Exception{
        try{JSONObject data=category?session.category(id,1,filters):session.recommendations();if(prepared[0]||hasVideos(data.optJSONArray("list")))return data;}
        catch(Exception|LinkageError failure){
            if(failure instanceof InterruptedException||failure instanceof java.io.InterruptedIOException||Thread.currentThread().isInterrupted()){Thread.currentThread().interrupt();throw new java.io.InterruptedIOException("推荐加载已取消");}
            boolean initialization=failure instanceof NullPointerException||failure instanceof IllegalStateException||"站点接口返回空内容".equals(failure.getMessage());
            if(prepared[0]||!initialization)throw failure;
        }
        if(Thread.currentThread().isInterrupted())throw new java.io.InterruptedIOException("推荐加载已取消");
        JSONObject home=session.home();prepared[0]=true;
        if(!category&&hasVideos(home.optJSONArray("list")))return home;
        return category?session.category(id,1,filters):session.recommendations();
    }
    private Screen homeScreen(SiteHome model) {
        Screen home = new Screen(Tab.HOME, model.site.name, true, () -> {
            currentSite = model;
            categoryHeader(model, "");
            message(model.notice);
            if (!homeVideos(model)) {
                if ("push_agent".equals(model.site.key) || model.site.api.contains("PushGuard")) {
                    form("粘贴视频或网盘分享地址", "", "打开推送", address -> {
                        if (address.isEmpty()) return;
                        try { detail(model.site, new JSONObject().put("vod_id", address).put("vod_name", "手机推送")); }
                        catch (org.json.JSONException error) { message("推送地址无效"); }
                    });
                    return;
                }
                if (model.notice.isEmpty()) message("站点暂无推荐影片");
                if (categoryButtons.getChildCount() == 1) {
                    LinearLayout options = container.getResources().getDisplayMetrics().widthPixels < ui.px(460)
                            ? ui.vertical() : ui.horizontal();
                    body.addView(options, new LinearLayout.LayoutParams(-1, -2));
                    if (model.failure == HomeFailure.RETRYABLE)
                        primary = action(options, "重试首页", () -> openSite(model.site));
                    if (model.failure != HomeFailure.NONE) {
                        Button switchSite = action(options, "切换分站", this::openHomeStations);
                        if (primary == null) primary = switchSite;
                    }
                    Button search = action(options, "搜索影片", () -> switchTab(Tab.SEARCH));
                    if (primary == null) primary = search;
                }
            }
        });
        home.homeSite = model.site;
        return home;
    }

    private void openRecommendations(BoxSource.Site site) {
        if (pending != null) return;
        for (Screen previous : history) {
            if (previous.homeSite == site) {
                show(previous, false);
                return;
            }
        }
        openSite(site);
    }

    private boolean homeVideos(SiteHome model) {
        List<JSONObject> videos = new ArrayList<>();
        List<BoxHomePage.Item> items = new ArrayList<>();
        boolean hasFeature = false;
        for (int i = 0; model.videos != null && i < Math.min(160, model.videos.length()); i++) {
            JSONObject item = model.videos.optJSONObject(i);
            if (item == null || videoName(item).isEmpty()) continue;
            videos.add(item);
            hasFeature |= isMediaEntry(item);
            items.add(new BoxHomePage.Item(videoName(item),
                    metadata(item, "vod_year", "vod_class", "vod_remarks"),
                    synopsis(item),
                    canPlayDirectly(item)));
        }
        if (items.isEmpty()) return false;
        // Configuration, directories and login cards still open their normal actions with OK.
        if (!hasFeature) return videos(model.site, model.videos, false);
        Screen owner = screen;
        int selected = Math.min(owner.selection, items.size() - 1);
        homePage = new BoxHomePage(ui, items, selected, new BoxHomePage.Actions() {
            @Override public void select(int position) {
                owner.selection = position;
                JSONObject item = videos.get(position);
                featuredItem = item;
                showHomePreview(owner, model.site, item, position);
            }

            @Override public void play(int position) {
                cancelHomePreview();
                openVideo(model.site, videos.get(position), true);
            }

            @Override public void open(int position) {
                cancelHomePreview();
                openVideo(model.site, videos.get(position));
            }
        });
        body.addView(homePage, new LinearLayout.LayoutParams(-1, 0, 1));
        return true;
    }

    private static String synopsis(JSONObject item) {
        String summary = metadata(item, "vod_content");
        return summary.isEmpty() ? metadata(item, "vod_blurb") : summary;
    }

    private void showHomePreview(Screen owner, BoxSource.Site site, JSONObject item, int position) {
        cancelHomePreview();
        String key = siteKey(site) + "\ndetail\n" + item.optString("vod_id");
        boolean needsDetails = canPlayDirectly(item) && !music(site, item);
        JSONObject cached = needsDetails ? pages.get(key) : null;
        List<String> pictures = homeArtwork(site, item);
        JSONObject cachedDetails = homeDetails(cached);
        if (cachedDetails != null) {
            Set<String> candidates = new LinkedHashSet<>(pictures);
            candidates.addAll(homeArtwork(site, cachedDetails));
            pictures.clear();
            pictures.addAll(candidates);
        }
        if (KITKAT) {
            artworkPreview = () -> {
                artworkPreview = null;
                if (!disposed && screen == owner && featuredItem == item && root.isShown()) backdrop(pictures, true);
            };
            main.postDelayed(artworkPreview, 130L);
        } else backdrop(pictures, true);
        if (!needsDetails) return;
        if (cached != null) {
            main.post(() -> applyHomeSynopsis(owner, item, position, cachedDetails));
            return;
        }
        if (!synopsis(item).isEmpty() && pictures.size() > 1) return;
        previewRequest = () -> {
            previewRequest = null;
            if (disposed || screen != owner || featuredItem != item || pending != null || !root.isShown()) return;
            BoxSource session = source.fork();
            previewSession = session;
            try {
                previewJob = recommendations.submit(() -> {
                    JSONObject data = null;
                    try {
                        session.select(site);
                        data = session.detail(item.optString("vod_id"));
                    } catch (Exception | LinkageError unavailable) {
                        // The recommendation remains usable when its details are unavailable.
                    } finally {
                        session.close();
                    }
                    JSONObject result = data;
                    String copy = result == null ? null : BoxDataCache.encode(result);
                    main.post(() -> {
                        if (previewSession != session) return;
                        previewSession = null;
                        previewJob = null;
                        if (copy != null) pages.putEncoded(key, copy);
                        JSONObject details = homeDetails(result);
                        if (pictures.isEmpty() && details != null && isCurrentHomePreview(owner, item)) {
                            List<String> fallback = homeArtwork(site, details);
                            if (!fallback.isEmpty()) backdrop(fallback, true);
                        }
                        applyHomeSynopsis(owner, item, position, details);
                    });
                });
            } catch (java.util.concurrent.RejectedExecutionException busy) {
                session.close();
                previewSession = null;
                applyHomeSynopsis(owner, item, position, null);
            }
        };
        main.postDelayed(previewRequest, 450);
    }

    private boolean isCurrentHomePreview(Screen owner, JSONObject item) {
        return !disposed && screen == owner && featuredItem == item && homePage != null;
    }

    private static JSONObject homeDetails(JSONObject data) {
        JSONArray list = data == null ? null : data.optJSONArray("list");
        return list == null ? null : list.optJSONObject(0);
    }

    private void applyHomeSynopsis(Screen owner, JSONObject item, int position, JSONObject details) {
        if (!isCurrentHomePreview(owner, item)) return;
        String summary = synopsis(item);
        if (summary.isEmpty() && details != null) summary = synopsis(details);
        if (summary.isEmpty() && isTaisui(item)) {
            summary = "青年霍哲为给爷爷治病进入一家神秘公司，接连发生的失踪事件将他卷入一桩跨越数十年的阴谋。";
        }
        homePage.updateDescription(position, summary);
    }

    private void cancelHomePreview() {
        if (artworkPreview != null) main.removeCallbacks(artworkPreview);
        artworkPreview = null;
        if (previewRequest != null) main.removeCallbacks(previewRequest);
        previewRequest = null;
        if (previewSession != null) previewSession.cancelRequests();
        previewSession = null;
        if (previewJob != null) {
            previewJob.cancel(true);
            recommendations.purge();
        }
        previewJob = null;
    }

    private static boolean canPlayDirectly(JSONObject item) {
        String id = item.optString("vod_id");
        return !id.isEmpty() && !id.startsWith("msearch:") && isMediaEntry(item);
    }

    private static boolean isMediaEntry(JSONObject item) {
        String tag = item.optString("vod_tag");
        return item.optString("action").isEmpty() && !"action".equals(tag)
                && !"folder".equals(tag) && !"cate".equals(tag);
    }

    private static String shortSiteName(String site) {
        return BlUi.plain(site).replaceFirst("^[^\\p{L}\\p{N}]+", "").split("[|｜丨┃│¦]", 2)[0].trim();
    }

    private Button categoryHeader(SiteHome model, String selected) {
        heading.setVisibility(View.GONE);
        categoryTabs.setVisibility(View.VISIBLE);
        boolean home = screen.isHome();
        BoxSource.Site site = model.site;
        String stationName = shortSiteName(site.name);
        homeSite.setText(stationName.isEmpty() ? "站点" : stationName);
        homeSite.setVisibility(View.VISIBLE);
        boolean musicCategories = MusicSearch.supports(site.api) && model.categories != null
                && model.categories.length() > 0;
        homeCategories.setVisibility(musicCategories ? View.VISIBLE : View.GONE);
        if (headerSite != site || headerCategories != model.categories || headerHome != home) {
            categoryButtons.removeAllViews();
            headerSite = site;
            headerCategories = model.categories;
            headerHome = home;
            addHeaderCategory("", "推荐", home, () -> openRecommendations(site));
            for (int i = 0; model.categories != null && i < Math.min(20, model.categories.length()); i++) {
                JSONObject item = model.categories.optJSONObject(i);
                if (item == null || item.optString("type_id").isEmpty()) continue;
                String id = item.optString("type_id"), name = item.optString("type_name", id);
                addHeaderCategory(id, name, home, () -> listing(site, name, id, "", 1, true, true));
            }
            for (int i = 20; !musicCategories && model.categories != null && i < Math.min(120, model.categories.length()); i++) {
                JSONObject item = model.categories.optJSONObject(i);
                if (item == null || item.optString("type_id").isEmpty()) continue;
                addHeaderCategory(null, "更多分类", home, () -> switchTab(Tab.CATEGORIES));
                break;
            }
        }
        Button active = (Button) categoryButtons.getChildAt(0);
        for (int i = 0; i < categoryButtons.getChildCount(); i++) {
            Button category = (Button) categoryButtons.getChildAt(i);
            if (category.isLongClickable()) {
                category.setOnLongClickListener(null);
                category.setLongClickable(false);
            }
            category.setSelected(selected.equals(category.getTag()));
            if (category.isSelected()) active = category;
        }
        Button selectedButton = active;
        categoryTabs.post(() -> {
            if (selectedButton.getParent() == categoryButtons && !categoryTabs.hasFocus()) {
                categoryTabs.scrollTo(Math.max(0, selectedButton.getRight() - categoryTabs.getWidth()), 0);
            }
        });
        return active;
    }

    private void addHeaderCategory(String id, String name, boolean home, Runnable activate) {
        Button category = ui.categoryButton(name, home);
        category.setTag(id);
        category.setOnClickListener(view -> {
            if (!view.isSelected()) activate.run();
        });
        if (home) linkHomeHeader(category);
        categoryButtons.addView(category, new LinearLayout.LayoutParams(-2, ui.px(HEADER_ITEM_HEIGHT)));
    }

    private LinearLayout featurePanel(BoxSource.Site site, JSONObject video, String image) {
        LinearLayout info = ui.vertical();
        LinearLayout buttons = ui.horizontal();

        String facts = metadata(video, "vod_class", "vod_year", "vod_remarks");
        String station = shortSiteName(site.name);
        TextView eyebrow = ui.text(station + (facts.isEmpty() ? "" : "  ·  " + facts), 20, BoxUi.SUB);
        eyebrow.setSingleLine(true);
        eyebrow.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(eyebrow, new LinearLayout.LayoutParams(-1, -2));

        String name = videoName(video);
        TextView title = ui.displayTitle(name);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleSize = new LinearLayout.LayoutParams(-1, -2);
        titleSize.topMargin = ui.px(6);
        info.addView(title, titleSize);

        String description = synopsis(video).replaceFirst("^免费分享[\\s\\u00a0\\u3000]+", "").trim();
        if (description.isEmpty()) description = metadata(video, "vod_area", "vod_class", "vod_actor");
        TextView summary = ui.text(description, 22, BoxUi.TEXT);
        summary.setEllipsize(TextUtils.TruncateAt.END);
        summary.setLineSpacing(ui.px(4), 1);
        LinearLayout.LayoutParams summarySize = new LinearLayout.LayoutParams(-1, -2);
        summarySize.topMargin = ui.px(10);
        if (!description.isEmpty()) info.addView(summary, summarySize);

        boolean needsCategory = video.optString("vod_id").isEmpty() && currentSite != null;
        Button search = needsCategory ? action(buttons, "浏览分类", () -> switchTab(Tab.CATEGORIES))
                : action(buttons, "搜索同名", () -> chooseSearchSite(name));
        LinearLayout.LayoutParams buttonSize = new LinearLayout.LayoutParams(-1, -2);
        info.addView(buttons, buttonSize);

        ImageView poster = ui.imageView();
        poster.setScaleType(ImageView.ScaleType.FIT_CENTER);
        poster.setBackgroundDrawable(ui.fill(0, 0));
        poster.setVisibility(View.GONE);
        LinearLayout.LayoutParams artworkSize = new LinearLayout.LayoutParams(0, 0);
        artworkSize.leftMargin = ui.px(24);

        boolean longTitle = name.codePointCount(0, name.length()) > 16;
        LinearLayout hero = new LinearLayout(context) {
            private int density = -1;

            @Override protected void onMeasure(int width, int height) {
                // BoxPageLayout first measures the panel with the height available above the list.
                if (MeasureSpec.getMode(height) == MeasureSpec.AT_MOST) {
                    int available = MeasureSpec.getSize(height);
                    boolean split = ((LinearLayout) getParent()).getOrientation() == HORIZONTAL;
                    int mode = available < ui.px(204) ? 0 : available < ui.px(256) ? 1 : split ? 3 : 2;
                    if (density != mode) {
                        density = mode;
                        int inset = ui.px(mode >= 2 ? 24 : mode == 1 ? 18 : 12);
                        setPadding(ui.px(24), inset, ui.px(22), inset);
                        int titleHeight = mode == 3 ? 50 : mode == 2 ? 60 : mode == 1 ? 48 : 38;
                        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.px(titleHeight - (longTitle ? 6 : 0)));
                        title.setMaxLines(mode == 3 ? 2 : 1);
                        summary.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.px(mode >= 2 ? 22 : 19));
                        summary.setMaxLines(mode == 3 ? 5 : mode + 1);
                        buttonSize.topMargin = ui.px(mode >= 2 ? 18 : 10);
                    }
                    Drawable picture = poster.getDrawable();
                    if (poster.getVisibility() == View.VISIBLE && picture != null) {
                        float ratio = (float) picture.getIntrinsicWidth() / picture.getIntrinsicHeight();
                        int maxWidth = Math.min(ui.px(254), MeasureSpec.getSize(width) / 4);
                        int maxHeight = Math.max(1, Math.min(ui.px(split ? 182 : 242),
                                available - getPaddingTop() - getPaddingBottom()));
                        artworkSize.width = Math.max(1, Math.min(maxWidth, Math.round(maxHeight * ratio)));
                        artworkSize.height = Math.max(1, Math.round(artworkSize.width / ratio));
                    }
                }
                super.onMeasure(width, height);
            }
        };
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setBaselineAligned(false);
        hero.setBackgroundDrawable(ui.glass(0x79303b47, 24));
        hero.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        hero.addView(poster, artworkSize);
        if (!image.isEmpty()) {
            art.load(poster, image, art.thumbnailEdge(), bitmap -> {
                if (Math.min(bitmap.getWidth(), bitmap.getHeight()) >= 96) poster.setVisibility(View.VISIBLE);
            });
        }
        primary = search;
        return hero;
    }

    private void openVideo(BoxSource.Site site, JSONObject item) {
        openVideo(site, item, false);
    }

    private void openVideo(BoxSource.Site site, JSONObject item, boolean direct) {
        String itemId = item.optString("vod_id");
        if (itemId.isEmpty() || itemId.startsWith("msearch:")) {
            String query = BoxSearchTitle.cardQuery(itemId, BlUi.plain(item.optString("vod_name")));
            if (query.isEmpty()) message("片单未提供可搜索的片名");
            else chooseSearchSite(query);
            return;
        }
        String command = item.optString("action");
        if (command.isEmpty() && "action".equals(item.optString("vod_tag"))) command = itemId;
        if (!command.isEmpty()) {
            String label = videoName(item).trim();
            runSiteAction(site, command, "登入自己网盘".equals(label) || "登录自己网盘".equals(label));
        }
        else if ("folder".equals(item.optString("vod_tag")) || "cate".equals(item.optString("vod_tag")))
            listing(site, videoName(item), itemId, "", 1, true);
        else detail(site, item, direct);
    }

    private static boolean hasVideos(JSONArray items) {
        for (int i = 0; items != null && i < Math.min(160, items.length()); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && (!item.optString("vod_id").isEmpty() || !item.optString("vod_name").isEmpty())) return true;
        }
        return false;
    }

    private Screen categoryScreen(SiteHome model) {
        String title = MusicSearch.supports(model.site.api) ? "音乐分类" : "影片分类";
        return new Screen(Tab.CATEGORIES, title, true, () -> {
            List<Choice> values = new ArrayList<>();
            JSONArray categories = model.categories;
            for (int i = 0; categories != null && i < Math.min(120, categories.length()); i++) {
                JSONObject row = categories.optJSONObject(i);
                if (row == null || row.optString("type_id").isEmpty()) continue;
                String id = row.optString("type_id"), name = row.optString("type_name", id);
                values.add(new Choice(name, () -> listing(model.site, name, id, "", 1, true)));
            }
            choices(body, values, 4, 58);
            if (values.isEmpty()) message("站点没有提供分类");
        });
    }

    private Screen searchScreen(SiteHome model, boolean currentOnly) {
        String[] query = {""};
        boolean[] all = {!currentOnly};
        return new Screen(Tab.SEARCH, "搜索", true, () -> {
            LinearLayout scope = ui.horizontal();
            Button many = action(scope, "多站搜索", () -> { all[0] = true; scope.getChildAt(0).setSelected(true); scope.getChildAt(1).setSelected(false); });
            Button single = action(scope, "当前站点", () -> { all[0] = false; scope.getChildAt(0).setSelected(false); scope.getChildAt(1).setSelected(true); });
            many.setSelected(all[0]); single.setSelected(!all[0]); single.setEnabled(model != null); body.addView(scope);
            EditText input = form("输入片名、歌手或歌曲", query[0], "开始搜索", text -> {
                if (text.isEmpty()) return;
                query[0] = text;
                if (all[0] || model == null) chooseSearchSite(text);
                else listing(model.site, "搜索 · " + text, "", text, 1, true);
            });
            BoxNineKeyboard keyboard=new BoxNineKeyboard(ui,input);body.addView(keyboard,new LinearLayout.LayoutParams(Math.min(ui.px(620),context.getResources().getDisplayMetrics().widthPixels-ui.px(230)),-2));
            primary=keyboard.entry();
        });
    }

    private void chooseSearchSite(String query) {
        if (pending != null) return;
        List<BoxSource.Site> sites = new ArrayList<>();
        List<BoxSource.Site> available = stations == null ? null : stations.stationSites;
        for (BoxSource.Site site : available == null ? source.sites() : available) {
            if (site.searchable) sites.add(site);
        }
        startSearch(query, sites);
    }

    private void startSearch(String query, List<BoxSource.Site> sites) {
        if (disposed) return;
        if (sites.isEmpty()) { message("配置里没有可搜索站点"); return; }
        SearchRun run = new SearchRun(query, sites);
        String titleQuery = BoxSearchTitle.normalize(query);
        Screen results = new Screen(Tab.SEARCH, "多站搜索 · " + query, false, () -> renderSearch(run));
        results.search = run;
        show(results, true);
        BoxSource seed = source.fork();
        searches.purge();
        try { run.fanout = new SearchFanout<>(searches, searchConcurrency, sites, site -> {
            BoxSource session = seed.fork();
            run.sessions.add(session);
            try {
                if (run.stopped) return null;
                session.select(site);
                return session.search(query, 1).optJSONArray("list");
            } finally { run.sessions.remove(session); session.close(); }
        }, new SearchFanout.Observer<BoxSource.Site, JSONArray>() {
            public void result(BoxSource.Site site, JSONArray rows, Throwable error) {
                List<SearchHit> matches = rankedSearchHits(site, rows, titleQuery);
                main.post(() -> {
                    if (disposed || run.stopped) return;
                    run.completed++;
                    if (error != null) run.failures.add(site);
                    boolean first = run.hits.isEmpty(), changed = false;
                    for (SearchHit hit : matches) changed |= run.add(hit);
                    if (screen == results) {
                        if (changed) run.adapter.notifyDataSetChanged();
                        searchStatus(run);
                        if (first && changed) focusContent();
                    }
                });
            }
            public void finished(boolean cancelled) {
                seed.close();
                main.post(() -> {
                    run.finished = true;
                    if (disposed || screen != results) return;
                    searchStatus(run);
                    if (ICE_CREAM_SANDWICH && !cancelled && !run.stopped && run.hits.isEmpty()
                            && !run.failures.isEmpty()) toast("站点搜索失败，请重试失败站点");
                });
            }
        });
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            run.stopped = true;
            message("上次搜索正在结束，请稍后重试");
            run.stop.setEnabled(false);
            return;
        }
        main.postDelayed(() -> {
            if (run.finished || run.stopped) return;
            run.timedOut = true;
            cancelSearch(run);
            if (screen == results) {
                searchStatus(run);
                if (ICE_CREAM_SANDWICH && run.hits.isEmpty()) toast("搜索超时，请稍后重试");
            }
        }, 60000);
    }

    private List<SearchHit> rankedSearchHits(BoxSource.Site site, JSONArray rows, String query) {
        if (rows == null || rows.length() == 0) return Collections.emptyList();
        List<SearchHit> hits = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        String prefix = siteKey(site) + "\n";
        for (int i = 0; i < Math.min(rows.length(), MAX_SEARCH_RESULTS); i++) {
            JSONObject item = rows.optJSONObject(i);
            if (item == null) continue;
            String id = item.optString("vod_id");
            if (id.isEmpty() || !ids.add(id)) continue;
            int rank = BoxSearchTitle.rank(query, videoName(item));
            hits.add(new SearchHit(site, item, prefix + id, rank));
        }
        Collections.sort(hits, (first, second) -> first.rank - second.rank);
        if (hits.size() > SEARCH_RESULTS_PER_SITE) hits.subList(SEARCH_RESULTS_PER_SITE, hits.size()).clear();
        return hits;
    }

    private void renderSearch(SearchRun run) {
        run.stop = action(actions, "停止", () -> { cancelSearch(run); searchStatus(run); });
        run.retry = action(actions, "重试失败站点", () -> {
            if (run.failures.isEmpty()) return;
            cancelSearch(run);
            startSearch(run.query, new ArrayList<>(run.failures));
        });
        GridView cards = ui.grid(VIDEO_COLUMNS);cards.setSelector(ui.fill(0,0));
        run.adapter = new BaseAdapter() {
            public int getCount() { return run.hits.size(); }
            public SearchHit getItem(int position) { return run.hits.get(position); }
            public long getItemId(int position) { return getItem(position).stableId; }
            public boolean hasStableIds() { return true; }
            public View getView(int position, View reusable, ViewGroup parent) {
                SearchHit hit = getItem(position);
                BoxTile tile = reusable instanceof BoxTile ? (BoxTile) reusable : new BoxTile(ui);
                String name = videoName(hit.item);
                tile.bind(name, hit.site.name,
                        BlUi.plain(hit.item.optString("vod_remarks")), true);
                tile.setContentDescription(hit.site.name + " · " + name);
                tile.bindCover(art, artwork(hit.site, hit.item), tileEdge(cards, VIDEO_COLUMNS, true), KITKAT);
                return tile;
            }
        };
        cards.setAdapter(run.adapter);
        if (KITKAT) loadVisibleCovers(cards, false);
        cards.setOnItemClickListener((parent, view, index, id) -> {
            int position = run.positionOf(id);
            if (position < 0) return;
            screen.selection = position;
            screen.selectedSearchHit = id;
            SearchHit hit = run.hits.get(position);
            detail(hit.site, hit.item);
        });
        int selected = run.positionOf(screen.selectedSearchHit);
        if (selected >= 0) screen.selection = selected;
        addGrid(body, cards);
        searchStatus(run);
    }
    private void searchStatus(SearchRun run) {
        run.stop.setEnabled(!run.finished && !run.stopped);
        run.retry.setEnabled(!run.failures.isEmpty());
        message((run.timedOut ? "搜索超时，已保留结果" : run.stopped ? "已停止" : run.finished ? "搜索完成" : "搜索中") + " · " + run.completed + "/" + run.sites.size()
                + " 站 · " + run.hits.size() + " 条结果" + (run.failures.isEmpty() ? "" : " · " + run.failures.size() + " 站失败"));
    }
    private void cancelSearch(SearchRun run) {
        if (run == null || run.finished || run.stopped) return;
        run.stopped = true;
        if (run.fanout != null) run.fanout.cancel();
        synchronized (run.sessions) { for (BoxSource session : run.sessions) session.cancelRequests(); }
        searches.purge();
    }

    private EditText form(String hint, String value, String label, Submit submit) {
        LinearLayout row = ui.horizontal();
        row.setPadding(0, ui.px(16), 0, ui.px(12));
        EditText input = ui.editor(hint, value);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        row.addView(input, new LinearLayout.LayoutParams(0, ui.px(52), 1));
        ui.gap(row, 10);
        Runnable enter = () -> {
            InputMethodManager keyboard = (InputMethodManager) context.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(input.getWindowToken(), 0);
            submit.accept(input.getText().toString().trim());
        };
        action(row, label, enter);
        body.addView(row);
        input.setOnEditorActionListener((view, id, event) -> {
            if (id != EditorInfo.IME_ACTION_SEARCH) return false;
            enter.run();
            return true;
        });
        primary = input;
        return input;
    }

    private void listing(BoxSource.Site site, String label, String type, String search, int page, boolean push) {
        listing(site, label, type, search, page, push, false);
    }

    private void listing(BoxSource.Site site, String label, String type, String search, int page,
            boolean push, boolean headerCategory) {
        cancelRecommendations();
        boolean pushPrevious = push && !(headerCategory && screen.headerCategory);
        SiteHome cached=currentSite!=null&&currentSite.site==site?currentSite:homes.get(siteKey(site));
        SiteHome model=cached==null?new SiteHome(site,null,null,null,""):cached;
        if (search.isEmpty() && MusicDirectory.search(site.api, type)) {
            show(searchScreen(model, true), pushPrevious);
            return;
        }
        JSONObject values;
        try{values=search.isEmpty()?filterValues(site,type,model.filters):new JSONObject();}
        catch(Exception invalid){message("筛选条件无效");return;}
        String cacheKey=categoryCacheKey(site,type,page,values);
        boolean category = search.isEmpty();
        boolean cachedPage = category && pages.contains(cacheKey);
        BoxDataCache.WarmPage offered = warming == null ? null : warming.page;
        boolean join = category && !cachedPage && offered != null && offered.key.equals(cacheKey);
        if (join) warming.claimed = true;
        load(cachedPage ? "" : "正在加载列表…", () -> {
            JSONObject data = category ? pages.get(cacheKey) : null;
            if (data == null && join) data = offered.await(900);
            String encoded = null;
            if (data == null) {
                source.select(site);
                data = category ? source.category(type, page, values) : source.search(search, page);
                if (category) encoded = BoxDataCache.encode(data);
            }
            JSONObject result = data;
            String copy = encoded;
            return () -> {
                if (copy != null) pages.putEncoded(cacheKey, copy);
                showListing(model, label, type, search, values, page, result, pushPrevious, headerCategory);
            };
        }, null, join);
    }

    private static String categoryCacheKey(BoxSource.Site site, String id, int page, JSONObject filters) {
        return siteKey(site) + "\n" + id + "\n" + page + "\n" + filters;
    }

    private void scheduleCategoryPrefetch() {
        main.removeCallbacks(categoryWarmup);
        if (!disposed && pending == null && currentSite != null && screen != null
                && (screen.landing && screen.tab == Tab.HOME || screen.tab == Tab.CATEGORIES)) {
            // A fresh Music spider may bootstrap a full web session; let the already
            // prepared foreground spider handle quick clicks instead of racing it.
            boolean music = MusicSearch.supports(currentSite.site.api);
            main.postDelayed(categoryWarmup, KITKAT ? (music ? 900L : 350L) : 650L);
        }
    }

    private void prefetchCategories() {
        SiteHome model = currentSite;
        if (disposed || pending != null || !root.isShown() || model == null || model.categories == null
                || categoryJob != null || KITKAT && !recommendationSessions.isEmpty()) return;
        Map<String, JSONObject> uncached = new LinkedHashMap<>();
        int maxWarm = KITKAT ? 3 : 20;
        for (int i = 0; i < Math.min(20, model.categories.length()) && uncached.size() < maxWarm; i++) {
            JSONObject item = model.categories.optJSONObject(i);
            String id = item == null ? "" : item.optString("type_id");
            if (id.isEmpty() || MusicDirectory.search(model.site.api, id)) continue;
            try {
                JSONObject filters = filterValues(model.site, id, model.filters);
                if (!pages.contains(categoryCacheKey(model.site, id, 1, filters))) uncached.put(id, filters);
            } catch (Exception invalidFilter) {
                // Opening a category explicitly will report invalid filters.
            }
        }
        if (uncached.isEmpty()) return;
        BoxSource session = source.fork();
        CategoryBatch batch = new CategoryBatch();
        warming = batch;
        categorySession = session;
        categoryJob = categoryWorker.submit(() -> {
            try {
                boolean[] prepared = {false};
                boolean selected = false;
                for (Map.Entry<String, JSONObject> category : uncached.entrySet()) {
                    if (batch.claimed || Thread.currentThread().isInterrupted()) break;
                    String id = category.getKey();
                    JSONObject values = category.getValue();
                    String key = categoryCacheKey(model.site, id, 1, values);
                    if (pages.contains(key)) continue;
                    BoxDataCache.WarmPage offered = new BoxDataCache.WarmPage(key);
                    batch.page = offered;
                    String encoded = null;
                    try {
                        if (!selected) {
                            session.select(model.site);
                            selected = true;
                        }
                        JSONObject result = probeHome(session, true, id, values, prepared);
                        encoded = BoxDataCache.encode(result);
                        String copy = encoded;
                        if (copy != null) main.post(() -> {
                            if (categorySession == session) pages.putEncoded(key, copy);
                        });
                    } catch (Exception | LinkageError unavailable) {
                        if (!selected || Thread.currentThread().isInterrupted()) break;
                    } finally {
                        offered.finish(encoded);
                    }
                }
            } finally {
                session.close();
                main.post(() -> {
                    if (categorySession == session) {
                        warming = null;
                        categorySession = null;
                        categoryJob = null;
                    }
                });
            }
        });
    }

    private void cancelCategoryPrefetch() {
        main.removeCallbacks(categoryWarmup);
        if (categoryJob != null) categoryJob.cancel(true);
        if (categorySession != null) categorySession.cancelRequests();
        categoryJob = null;
        warming = null;
        categorySession = null;
    }
    private void showListing(SiteHome model, String label, String type, String search,
            JSONObject filters, int page, JSONObject result, boolean push, boolean headerCategory) {
        BoxSource.Site site = model.site;
        boolean category = search.isEmpty();
        List<JSONObject> rows = videoItems(result.optJSONArray("list"));
        Set<String> seen = new HashSet<>();
        for (JSONObject row : rows) seen.add(videoKey(row));
        int[] nextPage = {page + 1};
        int[] lastPage = {result.optInt("pagecount", page + 1)};
        currentSite = model;
        Screen next = new Screen(category ? Tab.CATEGORIES : Tab.SEARCH, label, false, () -> {
            if (category) {
                Button active = categoryHeader(model, type);
                View filter = filterBar(site, label, type, model.filters);
                if (filter != null) {
                    filter.setVisibility(View.GONE);
                    active.setOnLongClickListener(view -> {
                        filter.setVisibility(filter.isShown() ? View.GONE : View.VISIBLE);
                        return true;
                    });
                }
            }
            if (rows.isEmpty()) {
                message("没有匹配内容");
                return;
            }
            GridView cards = videoGrid(site, rows, true);
            Runnable more = () -> {
                if (pending != null || cards != grid || nextPage[0] > lastPage[0]) return;
                int requested = nextPage[0];
                boolean remote = cards.hasFocus() && !cards.isInTouchMode();
                String key = siteKey(site) + "\n" + type + "\n" + requested + "\n" + filters;
                load("正在加载列表…", () -> {
                    JSONObject data = category ? pages.get(key) : null;
                    boolean fetched = data == null;
                    if (data == null) {
                        source.select(site);
                        data = category ? source.category(type, requested, filters) : source.search(search, requested);
                    }
                    JSONObject response = data;
                    String copy = fetched && category ? BoxDataCache.encode(data) : null;
                    List<JSONObject> incoming = videoItems(data.optJSONArray("list"));
                    return () -> {
                        if (copy != null) pages.putEncoded(key, copy);
                        int before = rows.size();
                        for (JSONObject row : incoming) {
                            if (seen.add(videoKey(row))) rows.add(row);
                        }
                        nextPage[0] = requested + 1;
                        lastPage[0] = before == rows.size() ? requested : response.optInt("pagecount", requested + 1);
                        if (rows.size() == before) return;
                        ((BaseAdapter) cards.getAdapter()).notifyDataSetChanged();
                        if (remote) cards.setSelection(before);
                    };
                });
            };
            cards.setOnKeyListener((view, code, event) -> {
                int selected = cards.getSelectedItemPosition();
                int columns = Math.max(1, cards.getNumColumns());
                if (code != KeyEvent.KEYCODE_DPAD_DOWN || event.getAction() != KeyEvent.ACTION_DOWN
                        || event.getRepeatCount() != 0 || selected < 0
                        || selected / columns < (rows.size() - 1) / columns
                        || nextPage[0] > lastPage[0]) return false;
                more.run();
                return true;
            });
            cards.setOnTouchListener(new View.OnTouchListener() {
                private float down;

                @Override public boolean onTouch(View view, android.view.MotionEvent event) {
                    if (event.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) down = event.getY();
                    else if (event.getActionMasked() == android.view.MotionEvent.ACTION_UP
                            && down - event.getY() > ui.px(32) && !cards.canScrollVertically(1)) more.run();
                    return false;
                }
            });
        });
        next.headerCategory = headerCategory;
        show(next, push);
    }

    private static String videoKey(JSONObject item) {
        String id = item.optString("vod_id");
        return id.isEmpty() ? videoName(item) : id;
    }

    private boolean videos(BoxSource.Site site, JSONArray items) { return videos(site, items, true); }
    private static List<JSONObject> videoItems(JSONArray items) {
        List<JSONObject> videos = new ArrayList<>();
        for (int i = 0; items != null && i < Math.min(160, items.length()); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && (!item.optString("vod_id").isEmpty() || !item.optString("vod_name").isEmpty())) videos.add(item);
        }
        return videos;
    }

    private boolean videos(BoxSource.Site site, JSONArray items, boolean poster) {
        List<JSONObject> videos = videoItems(items);
        if (videos.isEmpty()) return false;
        videoGrid(site, videos, poster);
        return true;
    }

    private GridView videoGrid(BoxSource.Site site, List<JSONObject> videos, boolean poster) {
        boolean deferred = KITKAT;
        if (poster && !deferred) {
            String firstCover = artwork(site, videos.get(0));
            if (!firstCover.isEmpty()) {
                Screen owner = screen;
                main.post(() -> {
                    if (!disposed && screen == owner && root.isShown()) backdrop(Collections.singletonList(firstCover), false);
                });
            }
        }
        int columns = poster ? 5 : VIDEO_COLUMNS;
        boolean portrait = poster && !MusicSearch.supports(site.api);
        GridView cards = ui.grid(columns);cards.setSelector(ui.fill(0,0));
        cards.setAdapter(new BaseAdapter() {
            private final android.util.LruCache<Integer, CardPresentation> presentations = new android.util.LruCache<>(64);
            @Override public int getCount() { return videos.size(); }
            @Override public JSONObject getItem(int position) { return videos.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View reusable, ViewGroup parent) {
                BoxTile tile = reusable instanceof BoxTile ? (BoxTile) reusable : new BoxTile(ui);
                CardPresentation presentation = presentations.get(position);
                if (presentation == null) {
                    JSONObject item = getItem(position);
                    String tag = item.optString("vod_tag");
                    String kind = "音乐".equals(item.optString("vod_type")) ? "音乐"
                            : "action".equals(tag) || !item.optString("action").isEmpty() ? "操作"
                            : "folder".equals(tag) || "cate".equals(tag) ? "目录" : "影片";
                    String name = videoName(item);
                    presentation = new CardPresentation(name, metadata(item, "vod_year", "vod_area", "vod_class"),
                            BlUi.plain(item.optString("vod_remarks")), kind + " · " + name, artwork(site, item));
                    presentations.put(position, presentation);
                }
                tile.bind(presentation.title, presentation.facts, presentation.remark, portrait);
                tile.setContentDescription(presentation.description);
                tile.bindCover(art, presentation.artwork, tileEdge(cards, columns, portrait), deferred);
                return tile;
            }
        });
        if (deferred) loadVisibleCovers(cards, poster);
        cards.setOnItemClickListener((parent, view, index, id) -> {
            screen.selection = index;
            JSONObject item = videos.get(index);
            openVideo(site, item);
        });
        addGrid(body, cards);
        return cards;
    }

    private int tileEdge(GridView cards, int columns, boolean portrait) {
        int width = Math.max(cards.getWidth(), body.getWidth());
        int count = ui.gridColumns(columns, width);
        int column = (width - Math.max(0, count - 1) * ui.px(18)) / count;
        return art.tileEdge(column, portrait);
    }

    private void loadVisibleCovers(GridView cards, boolean useArtworkTint) {
        final int generation = backdropGeneration;
        Runnable load = new Runnable() {
            private boolean tintPending = useArtworkTint;

            @Override public void run() {
                if (disposed || cards != grid || !cards.isShown()) return;
                boolean offeredTint = false;
                for (int i = 0; i < cards.getChildCount(); i++) {
                    BoxTile tile = (BoxTile) cards.getChildAt(i);
                    String url = tile.coverUrl();
                    if (!tintPending || offeredTint || url.isEmpty()) {
                        tile.loadCover(art);
                        continue;
                    }
                    offeredTint = true;
                    tile.loadCover(art, bitmap -> {
                        if (!tintPending || cards != grid || generation != backdropGeneration) return;
                        tintPending = false;
                        updateAmbient("grid\n" + url, generation, bitmap);
                    });
                }
            }
        };
        cards.setRecyclerListener(view -> ((BoxTile) view).releaseCover(art));
        cards.setOnScrollListener(new android.widget.AbsListView.OnScrollListener() {
            private int state, first = -1, count;
            private void schedule(boolean moved) {
                cards.removeCallbacks(load);
                if (state == SCROLL_STATE_IDLE) cards.postDelayed(load, moved ? 220L : 150L);
            }
            @Override public void onScrollStateChanged(android.widget.AbsListView list, int next) {
                state = next;
                if (cards == grid && next != SCROLL_STATE_IDLE) cancelCategoryPrefetch();
                schedule(true);
                if (cards == grid && next == SCROLL_STATE_IDLE) scheduleCategoryPrefetch();
            }
            @Override public void onScroll(android.widget.AbsListView list, int firstVisible, int visible, int total) {
                if (first == firstVisible && count == visible) return;
                boolean moved = first >= 0 && first != firstVisible;
                if (moved && cards == grid) {
                    cancelCategoryPrefetch();
                    if (state == SCROLL_STATE_IDLE) scheduleCategoryPrefetch();
                }
                first = firstVisible;
                count = visible;
                schedule(moved);
            }
        });
    }

    private JSONObject filterValues(BoxSource.Site site, String category, JSONObject filters) throws Exception {
        String id = site.key + "\n" + category;
        JSONObject selected = selectedFilters.get(id);
        if (selected == null) {
            selected = new JSONObject();
            JSONArray fields = filters == null ? null : filters.optJSONArray(category);
            for (int i = 0; fields != null && i < Math.min(20, fields.length()); i++) {
                JSONObject field = fields.optJSONObject(i);
                if (field == null || field.optString("key").isEmpty()) continue;
                JSONArray values = field.optJSONArray("value");
                JSONObject first = values == null ? null : values.optJSONObject(0);
                selected.put(field.optString("key"), field.has("init") && !field.isNull("init") ? field.optString("init")
                        : first == null ? "" : first.optString("v"));
            }
            selectedFilters.put(id, selected);
        }
        return new JSONObject(selected.toString());
    }

    private View filterBar(BoxSource.Site site, String label, String category, JSONObject filters) {
        JSONArray fields = filters == null ? null : filters.optJSONArray(category);
        if (fields == null || fields.length() == 0) return null;
        HorizontalScrollView scroll = new HorizontalScrollView(context);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = ui.horizontal();
        scroll.addView(row);
        JSONObject selected = selectedFilters.get(site.key + "\n" + category);
        Screen listingScreen = screen;
        for (int i = 0; i < Math.min(20, fields.length()); i++) {
            JSONObject field = fields.optJSONObject(i);
            if (field == null || field.optString("key").isEmpty()) continue;
            JSONArray values = field.optJSONArray("value");
            if (values == null || values.length() == 0) continue;
            String key = field.optString("key"), name = field.optString("name", key);
            String active = "";
            for (int j = 0; j < values.length(); j++) {
                JSONObject value = values.optJSONObject(j);
                if (value != null && selected != null && value.optString("v").equals(selected.optString(key))) active = value.optString("n");
            }
            action(row, name + (active.isEmpty() ? "" : " · " + active), () -> {
                List<Choice> choices = new ArrayList<>();
                for (int j = 0; j < Math.min(200, values.length()); j++) {
                    JSONObject value = values.optJSONObject(j);
                    if (value == null) continue;
                    choices.add(new Choice(value.optString("n", value.optString("v")), () -> {
                        try {
                            selected.put(key, value.optString("v"));
                            if (history.peek() == listingScreen) show(history.pop(), false);
                            listing(site, label, category, "", 1, false, listingScreen.headerCategory);
                        } catch (org.json.JSONException error) { message("筛选条件无效"); }
                    }));
                }
                show(new Screen(Tab.CATEGORIES, "选择" + name, false, () -> choices(body, choices, 6, 48)), true);
            });
        }
        if (row.getChildCount() == 0) return null;
        body.addView(scroll, new LinearLayout.LayoutParams(-1, -2));
        return scroll;
    }

    private void runSiteAction(BoxSource.Site site, String command, boolean cloudLogin) {
        source.invalidateLoaders();
        homes.remove(siteKey(site));pages.clear();cancelRecommendations();
        cloudLoginAction = cloudLogin ? new CloudLoginAction(site, command, screen) : null;
        authorizationFeedbackUntil = android.os.SystemClock.uptimeMillis() + 5 * 60 * 1000L;
        load("正在处理站点操作…", () -> {
            source.select(site);
            JSONObject result = source.action(command);
            String text = result.optString("toast");
            return () -> message(text);
        });
    }

    private void detail(BoxSource.Site site, JSONObject item) {
        detail(site, item, false);
    }

    private void detail(BoxSource.Site site, JSONObject item, boolean direct) {
        if (direct) {
            playFromCard(site, item);
            return;
        }
        Tab from = screen.tab;
        load("正在加载详情…", () -> {
            String cacheKey=siteKey(site)+"\ndetail\n"+item.optString("vod_id");JSONObject data=pages.get(cacheKey);
            if(data==null){source.select(site);data=source.detail(item.optString("vod_id"));}
            JSONArray list = data.optJSONArray("list");
            JSONObject video = list == null ? null : list.optJSONObject(0);
            if (video == null) {
                source.select(site);
                String id = item.optString("vod_id");
                JSONObject filters = new JSONObject();
                JSONObject folder = source.category(id, 1, filters);
                if (hasVideos(folder.optJSONArray("list"))) return () -> {
                    SiteHome model = currentSite != null && currentSite.site == site ? currentSite : homes.get(siteKey(site));
                    if (model == null) model = new SiteHome(site, null, null, null, "");
                    showListing(model, videoName(item), id, "", filters, 1, folder, true, false);
                };
                throw new IOException("站点没有返回影片详情");
            }
            if (list.length() > 1 && video.optString("vod_play_url").isEmpty())
                return () -> show(new Screen(from, videoName(item), false, () -> videos(site, list)), true);
            String title = BlUi.plain(video.optString("vod_name", videoName(item)));
            String cover = artwork(site, video);
            String image = cover.isEmpty() ? artwork(site, item) : cover;
            List<PlayLine> lines = playLines(site, video, item.optString("vod_id"));
            int[] selected = {initialRoute(lines)};
            String copy = BoxDataCache.encode(data);
            return () -> {
                pages.putEncoded(cacheKey, copy);
                show(new Screen(from, title, false, () ->
                        detailPage(site, video, image, lines, selected, music(site, video))), true);
                if (ICE_CREAM_SANDWICH && lines.isEmpty()) toast("站点没有提供播放线路");
            };
        });
    }

    private void playFromCard(BoxSource.Site site, JSONObject item) {
        playFromCard(site, item, null);
    }

    private void playFromCard(BoxSource.Site site, JSONObject item, BoxPlaybackHistory.Entry resume) {
        Screen owner = screen;
        String id = item.optString("vod_id");
        String title = videoName(item);
        List<PlayLine> supplied = playLines(site, item);
        load("正在获取播放线路…", () -> {
            String key = siteKey(site) + "\ndetail\n" + id;
            JSONObject data = pages.get(key);
            if (data == null) {
                source.select(site);
                data = source.detail(id);
            }
            List<PlayLine> routes = supplied;
            JSONArray list = data.optJSONArray("list");
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject video = list.optJSONObject(i);
                if (video == null || !(list.length() == 1 || id.equals(video.optString("vod_id"))
                        || title.equals(videoName(video)))) continue;
                List<PlayLine> details = playLines(site, video, id);
                if (!details.isEmpty()) routes = details;
                if (id.equals(video.optString("vod_id")) || !details.isEmpty()) break;
            }
            RoutePlayback attempt = selectPlayback(owner, title, routes, resume);
            String copy = BoxDataCache.encode(data);
            return () -> {
                if (screen != owner) return;
                pages.putEncoded(key, copy);
                if (attempt.lines.isEmpty()) showRouteFailure(attempt, "站点没有返回可播放线路");
                else startPlayback(attempt, false);
            };
        }, reason -> {
            RoutePlayback attempt = selectPlayback(owner, title, supplied, resume);
            if (supplied.isEmpty()) showRouteFailure(attempt, reason);
            else startPlayback(attempt, false);
        });
    }

    // Alllive often lists a 2K60 stream first. Use the same default for card and detail playback.
    private static int initialRoute(List<PlayLine> lines) {
        if (android.os.Build.VERSION.SDK_INT >= 21 || lines.isEmpty()) return 0;
        PlayLine first = lines.get(0);
        if (first.episodes.isEmpty() || !DouyuDirectory.supports(first.episodes.get(0).site.api)) return 0;
        boolean huya = ICE_CREAM_SANDWICH && first.vodId.startsWith("huya_");
        if (!huya && !first.vodId.startsWith("douyu_")) return 0;
        int alternate = 0;
        for (int i = 0; i < lines.size(); i++) {
            String quality = lines.get(i).name.trim();
            if ((huya ? "流畅" : "高清").equals(quality)) return i;
            if (huya && "高清".equals(quality)) alternate = i;
        }
        return alternate;
    }

    private static RoutePlayback selectPlayback(Screen owner, String title, List<PlayLine> lines,
            BoxPlaybackHistory.Entry resume) {
        if (resume == null || lines.isEmpty()) return new RoutePlayback(owner, title, lines, initialRoute(lines), 0);
        int route = Math.max(0, Math.min(resume.lineIndex, lines.size() - 1));
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).name.equals(resume.line)) { route = i; break; }
        }
        List<Episode> items = lines.get(route).episodes;
        int episode = Math.max(0, Math.min(resume.episodeIndex, items.size() - 1));
        if (!items.get(episode).title.equals(resume.episode)) {
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).title.equals(resume.episode)) { episode = i; break; }
            }
        }
        return new RoutePlayback(owner, title, lines, route, episode);
    }

    private static boolean music(BoxSource.Site site, JSONObject video) {
        return MusicSearch.supports(site.api) || site.name.contains("音乐")
                || video.optString("vod_type").contains("音乐");
    }

    private void detailPage(BoxSource.Site site, JSONObject video, String image, List<PlayLine> lines, int[] selected, boolean music) {
        String title = videoName(video);
        if (!music) {
            ((View) heading.getParent()).setVisibility(View.GONE);
            LinearLayout episodes = ui.vertical();
            if (lines.isEmpty()) episodes.setVisibility(View.GONE);
            body.addView(new BoxPageLayout(ui, featurePanel(site, video, image), episodes),
                    new LinearLayout.LayoutParams(-1, 0, 1));
            if (lines.isEmpty()) message("站点没有提供播放线路");
            else episodePanel(episodes, title, lines, selected, false);
            return;
        }
        LinearLayout about = ui.horizontal(), info = ui.vertical(), playback = ui.vertical();
        ImageView cover = ui.imageView();
        cover.setScaleType(ImageView.ScaleType.FIT_CENTER);
        cover.setBackgroundDrawable(ui.glass(0x55304452, 16));
        cover.setVisibility(image.isEmpty() ? View.GONE : View.VISIBLE);
        art.load(cover, image);
        about.addView(cover, new LinearLayout.LayoutParams(ui.px(music ? 96 : 64), ui.px(96)));
        about.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
        String artist = music && !lines.isEmpty() ? sharedArtist(lines.get(selected[0]).episodes) : "";
        if (!artist.isEmpty()) info.addView(detailText(artist, 22, BlUi.TEXT, 2));
        String facts = metadata(video, "vod_year", "vod_area", "vod_class", "vod_remarks");
        if (!facts.isEmpty()) info.addView(detailText(facts, 17, BlUi.TEXT, 2));
        String cast = metadata(video, "vod_director", "vod_actor");
        if (!cast.isEmpty()) info.addView(detailText(cast, 16, BlUi.SUB, 2));
        String synopsis = BlUi.plain(video.optString("vod_content")).trim();
        TextView description = detailText(synopsis, 16, BlUi.SUB, 6);
        if (!synopsis.isEmpty()) info.addView(description);
        LinearLayout details = new LinearLayout(context) {
            private int mode;
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                boolean wide = !image.isEmpty() && View.MeasureSpec.getSize(widthSpec) >= ui.px(840);
                if (mode == (wide ? 1 : 2)) { super.onMeasure(widthSpec, heightSpec); return; }
                mode = wide ? 1 : 2;
                setOrientation(wide ? HORIZONTAL : VERTICAL);
                about.setOrientation(wide ? VERTICAL : HORIZONTAL);
                about.setGravity(Gravity.TOP);
                about.setLayoutParams(new LinearLayout.LayoutParams(wide ? ui.px(220) : -1, wide ? -1 : -2));
                cover.setLayoutParams(new LinearLayout.LayoutParams(ui.px(wide ? 220 : music ? 96 : 64),
                        ui.px(wide ? music ? 220 : 300 : 96)));
                LinearLayout.LayoutParams text = new LinearLayout.LayoutParams(wide ? -1 : 0, -2, wide ? 0 : 1);
                text.topMargin = wide ? ui.px(16) : 0;
                text.leftMargin = !wide && !image.isEmpty() ? ui.px(16) : 0;
                info.setLayoutParams(text);
                description.setMaxLines(wide ? 6 : 2);
                LinearLayout.LayoutParams list = new LinearLayout.LayoutParams(wide ? 0 : -1, wide ? -1 : 0, 1);
                list.leftMargin = wide ? ui.px(24) : 0;
                list.topMargin = wide ? 0 : ui.px(12);
                playback.setLayoutParams(list);
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        details.setOrientation(LinearLayout.VERTICAL);
        details.setBaselineAligned(false);
        details.setGravity(Gravity.TOP);
        details.setPadding(0, ui.px(12), 0, 0);
        details.addView(about, new LinearLayout.LayoutParams(-1, -2));
        details.addView(playback, new LinearLayout.LayoutParams(-1, 0, 1));
        body.addView(details, new LinearLayout.LayoutParams(-1, 0, 1));
        if (lines.isEmpty()) message("站点没有提供播放线路");
        else episodePanel(playback, title, lines, selected, music);
    }

    private static String sharedArtist(List<Episode> items) {
        if (items.size() < 3) return "";
        String first = items.get(0).title;
        int separator = first.indexOf(" - ");
        if (separator < 1 || separator > 40) return "";
        String prefix = first.substring(0, separator + 3);
        for (Episode item : items) if (!item.title.startsWith(prefix)) return "";
        return first.substring(0, separator).trim();
    }

    private TextView detailText(String text, int size, int color, int lines) {
        TextView view = ui.text(text, size, color);
        view.setMaxLines(lines);
        view.setEllipsize(TextUtils.TruncateAt.END);
        view.setPadding(0, 0, 0, ui.px(8));
        return view;
    }

    private List<PlayLine> playLines(BoxSource.Site site, JSONObject video) {
        return playLines(site, video, video.optString("vod_id"));
    }

    private List<PlayLine> playLines(BoxSource.Site site, JSONObject video, String vodId) {
        String[] flags = video.optString("vod_play_from").split("\\$\\$\\$", -1);
        String[] routes = video.optString("vod_play_url").split("\\$\\$\\$", -1);
        List<PlayLine> lines = new ArrayList<>();
        boolean music = music(site, video);
        int episodeCount = 0;
        for (int i = 0; i < Math.min(24, routes.length) && episodeCount < 500; i++) {
            String flag = i < flags.length ? flags[i] : "";
            PlayLine line = new PlayLine(flag.isEmpty() ? "线路 " + (i + 1) : flag, vodId, music);
            for (String entry : routes[i].split("#")) {
                if (entry.isEmpty()) continue;
                int delimiter = entry.indexOf('$');
                String name = delimiter < 0 ? "播放" : entry.substring(0, delimiter);
                String id = delimiter < 0 ? entry : entry.substring(delimiter + 1);
                if (id.trim().isEmpty()) continue;
                line.episodes.add(new Episode(site, name, flag, id));
                if (++episodeCount >= 500) break;
            }
            if (!line.episodes.isEmpty()) lines.add(line);
        }
        return lines;
    }

    private void episodePanel(LinearLayout parent, String title, List<PlayLine> lines, int[] selected, boolean music) {
        LinearLayout header = ui.horizontal(), channels = ui.horizontal(), panel = ui.vertical();
        TextView section=ui.title(music?"歌曲":"选集");
        section.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,ui.px(26));
        header.addView(section,new LinearLayout.LayoutParams(-2,-2));
        TextView count = ui.text("", 16, BlUi.SUB);
        count.setPadding(ui.px(12), 0, ui.px(4), 0);
        header.addView(count, new LinearLayout.LayoutParams(-2, -2));
        header.addView(new View(context),new LinearLayout.LayoutParams(0,1,1));
        channels.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);header.addView(channels,new LinearLayout.LayoutParams(-2,-2));
        if (!music) header.setPadding(ui.px(4), 0, ui.px(4), 0);
        LinearLayout.LayoutParams headerSize = new LinearLayout.LayoutParams(-1, ui.px(music ? 56 : 48));
        headerSize.bottomMargin = ui.px(music ? 12 : 8);
        parent.addView(header, headerSize);
        TextView fullTitle = ui.text("", 17, BlUi.SUB);
        fullTitle.setSingleLine(true); fullTitle.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        fullTitle.setMarqueeRepeatLimit(-1); fullTitle.setSelected(true);
        fullTitle.setVisibility(music?View.VISIBLE:View.GONE);
        parent.addView(fullTitle, new LinearLayout.LayoutParams(-1, ui.px(40)));
        parent.addView(panel, new LinearLayout.LayoutParams(-1, 0, 1));
        boolean multiple = lines.size() > 1;
        TextView route;
        if (multiple) {
            Button choose = ui.button("");
            Drawable chevron = ui.navigationIcon(BoxIcon.CHEVRON_DOWN);
            chevron.setBounds(0, 0, ui.px(18), ui.px(18));
            choose.setCompoundDrawables(null, null, chevron, null);
            choose.setCompoundDrawablePadding(ui.px(9));
            choose.setContentDescription("切换播放线路");
            route = choose;
        } else {
            route = ui.text("", 20, BoxUi.SUB);
        }
        route.setSingleLine(true);
        route.setEllipsize(TextUtils.TruncateAt.END);
        route.setMaxWidth(ui.px(300));
        channels.addView(route, new LinearLayout.LayoutParams(-2, -2));

        Runnable bind = () -> {
            PlayLine line = lines.get(selected[0]);
            route.setText("线路 · " + line.name);
            boolean files = false;
            if (!music) for (Episode item : line.episodes) if (BoxEpisodeLabel.file(item.title)) files = true;
            section.setText(music ? "歌曲" : files ? "播放文件" : "选集");
            count.setText((music ? "" : "共 ") + line.episodes.size()
                    + (music ? " 首" : files ? " 个" : " 集"));
            panel.removeAllViews();
            GridView options = episodeChoices(panel, line.episodes, music, fullTitle, index ->
                    startPlayback(new RoutePlayback(screen, title, lines, selected[0], index), false));
            if (multiple) {
                options.setOnKeyListener((view, code, event) -> {
                    if (code != KeyEvent.KEYCODE_DPAD_UP || event.getAction() != KeyEvent.ACTION_DOWN
                            || options.getSelectedItemPosition() >= options.getNumColumns()) return false;
                    return route.requestFocus();
                });
                route.setOnKeyListener((view, code, event) -> {
                    if (code != KeyEvent.KEYCODE_DPAD_DOWN || event.getAction() != KeyEvent.ACTION_DOWN) return false;
                    options.requestFocusFromTouch();
                    options.setSelection(Math.min(screen.selection, options.getCount() - 1));
                    return true;
                });
            }
        };
        if (multiple) route.setOnClickListener(view -> {
            Screen owner = screen;
            List<Choice> routes = new ArrayList<>();
            for (int index = 0; index < lines.size(); index++) {
                int position = index;
                routes.add(new Choice((position == selected[0] ? "✓  " : "") + lines.get(position).name, () -> {
                    if (screen != owner || position == selected[0]) return;
                    selected[0] = position;
                    owner.selection = 0;
                    bind.run();
                    focusContent();
                }));
            }
            openHomeMenu("选择播放线路", routes, selected[0]);
        });
        bind.run();
    }

    private GridView episodeChoices(LinearLayout parent, List<Episode> items, boolean music, TextView fullTitle,
            OpenEpisode open) {
        boolean longNames = music;
        boolean fileNames=false;
        for (Episode item : items) if (item.title.codePointCount(0, item.title.length()) > 14) longNames = true;
        if(!music)for(Episode item:items)if(BoxEpisodeLabel.file(item.title))fileNames=true;
        final boolean files=fileNames;
        final int columns = files?1:longNames ? 3 : 6, minWidth = files?1:longNames ? 230 : 110;
        String artist = music ? sharedArtist(items) : "";
        String prefix = artist.isEmpty() ? "" : artist + " - ";
        GridView options = new GridView(context) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int count = Math.max(1, Math.min(columns, View.MeasureSpec.getSize(widthSpec) / ui.px(minWidth)));
                if (View.MeasureSpec.getSize(widthSpec) > 0 && getNumColumns() != count) setNumColumns(count);
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        options.setNumColumns(columns); options.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        options.setHorizontalSpacing(ui.px(10)); options.setVerticalSpacing(ui.px(10));
        options.setPadding(ui.px(4), ui.px(4), ui.px(4), ui.px(files ? 8 : 16));
        options.setClipToPadding(false);
        options.setSelector(files ? ui.selector() : ui.capsuleSelector());
        options.setDrawSelectorOnTop(true);
        options.setAdapter(new BaseAdapter() {
            public int getCount() { return items.size(); }
            public Episode getItem(int position) { return items.get(position); }
            public long getItemId(int position) { return position; }
            public View getView(int position, View reuse, ViewGroup container) {
                LinearLayout item = reuse instanceof LinearLayout ? (LinearLayout) reuse : ui.horizontal();
                if (reuse == null) {
                    item.setPadding(ui.px(files ? 18 : 12), ui.px(9), ui.px(files ? 18 : 12), ui.px(9));
                    item.setMinimumHeight(ui.px(files ? 72 : columns == 3 ? 76 : 60));
                    item.setBackgroundDrawable(files ? ui.glass(0x65313e47, 16) : ui.rowGlass(item));
                    TextView number = ui.text("", 15, BoxUi.SUB);
                    number.setTextColor(ui.episodeText());number.setDuplicateParentStateEnabled(true);
                    number.setVisibility(columns == 6 || files && items.size() == 1 ? View.GONE : View.VISIBLE);
                    item.addView(number, new LinearLayout.LayoutParams(ui.px(files ? 36 : 34), -1));
                    LinearLayout labels=ui.vertical();
                    TextView name = ui.text("", 22, BlUi.TEXT);
                    name.setTextColor(ui.episodeText());
                    name.setDuplicateParentStateEnabled(true);
                    name.setGravity((columns==6?Gravity.CENTER:Gravity.LEFT)|Gravity.CENTER_VERTICAL);
                    name.setMaxLines(2); name.setEllipsize(TextUtils.TruncateAt.END);
                    labels.addView(name,new LinearLayout.LayoutParams(-1,-2));
                    TextView facts=ui.text("",files ? 16 : 17,BoxUi.SUB);facts.setPadding(0,ui.px(4),0,0);facts.setSingleLine(true);facts.setEllipsize(TextUtils.TruncateAt.END);labels.addView(facts,new LinearLayout.LayoutParams(-1,-2));
                    item.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
                    if (files) {
                        ImageView play = new ImageView(context);
                        play.setImageDrawable(ui.navigationIcon(7));
                        LinearLayout.LayoutParams icon = new LinearLayout.LayoutParams(ui.px(22), ui.px(22));
                        icon.leftMargin = ui.px(16);
                        item.addView(play, icon);
                    }
                }
                Episode choice = getItem(position);
                ((TextView) item.getChildAt(0)).setText(BoxEpisodeLabel.ordinal(position));
                LinearLayout labels=(LinearLayout)item.getChildAt(1);BoxEpisodeLabel label=BoxEpisodeLabel.of(choice.title);
                ((TextView)labels.getChildAt(0)).setText(files?label.title:prefix.isEmpty() ? choice.title : choice.title.substring(prefix.length()));
                TextView facts=(TextView)labels.getChildAt(1);facts.setText(label.facts);facts.setVisibility(files&&!label.facts.isEmpty()?View.VISIBLE:View.GONE);
                item.setContentDescription((position + 1) + " · " + choice.title);
                return item;
            }
        });
        options.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> owner, View view, int position, long id) {
                fullTitle.setText((position + 1) + " · " + items.get(position).title);
            }
            public void onNothingSelected(AdapterView<?> owner) { }
        });
        options.setOnItemClickListener((owner, view, position, id) -> {
            screen.selection = position;
            open.open(position);
        });
        if(files)options.setOnItemLongClickListener((owner,view,position,id)->{new android.app.AlertDialog.Builder(context).setTitle("完整文件名").setMessage(items.get(position).title).setPositiveButton("关闭",null).show();return true;});
        fullTitle.setText(items.get(Math.min(screen.selection, items.size() - 1)).title);
        addGrid(parent, options);
        return options;
    }

    private void startPlayback(RoutePlayback attempt, boolean fromPlayer) {
        startPlayback(attempt, fromPlayer, false);
    }

    private void startPlayback(RoutePlayback attempt, boolean fromPlayer, boolean autoAdvance) {
        if (disposed || pending != null || screen != attempt.owner) return;
        PlayLine line = attempt.lines.get(attempt.selected);
        Episode episode = line.episodes.get(attempt.episode);
        String playerTitle;
        if (line.music) {
            playerTitle = BlUi.plain(episode.title);
        } else {
            int fallback = line.episodes.size() > 1 ? attempt.episode + 1 : 0;
            String number = BoxEpisodeLabel.episodeNumber(episode.title, fallback);
            playerTitle = attempt.title + " · " + (number.isEmpty() ? episode.title : number);
        }
        boolean firstRoute = !fromPlayer && !autoAdvance && attempt.failed.isEmpty();
        boolean hostTransition = fromPlayer && !line.music && concealOutgoingVideo();
        cloudLoginAction = null;
        authorizationFeedbackUntil = 0;
        load(autoAdvance ? null : "正在解析播放地址…", () -> {
            source.select(episode.site);
            JSONObject result = source.play(episode.flag, episode.id);
            JSONObject headers = result.optJSONObject("header");
            if (headers == null && result.opt("header") instanceof String && !result.optString("header").trim().isEmpty()) {
                headers = new JSONObject(result.optString("header"));
            }
            JSONObject mediaHeaders = headers;
            String url = result.optString("url");
            okhttp3.HttpUrl address = BoxHttp.url(url);
            boolean dash = result.optString("format").toLowerCase(java.util.Locale.US).contains("dash")
                    || address.encodedPath().endsWith(".mpd") || "mpd".equals(address.queryParameter("type"));
            boolean pluginDash = dash && android.os.Build.VERSION.SDK_INT >= 16;
            String playbackUrl = dash && !pluginDash ? address.newBuilder().fragment("ntv-dash").build().toString() : url;
            if (pluginDash && !(host instanceof ChannelPlugin.PlayerUiHost)) {
                return () -> toast("播放 DASH 需要更新 nTv");
            }
            // Check the initial local manifest while the loading UI is still cancellable.
            // LocalSpiderProxy hands the same result to the player, including late retries.
            boolean spiderPlaylist = source.isJavaPlaylist(address);
            boolean reportsFailures = hostReportsVodFailures();
            if (!dash && (!reportsFailures || firstRoute && spiderPlaylist)) {
                try {
                    browseHttp.checkPlayback(address, mediaHeaders, spiderPlaylist, KITKAT && spiderPlaylist && firstRoute);
                } catch (java.io.InterruptedIOException timeout) {
                    if (!reportsFailures || Thread.currentThread().isInterrupted()) throw timeout;
                }
            }
            return () -> {
                if (screen != attempt.owner) return;
                if (pluginDash && fromPlayer && dashPlayer == null && !container.isShown() && !stopHostVod()) {
                    toast("切换到 DASH 线路需要更新 nTv");
                    return;
                }
                if (dashPlayer != null) closeDashPlayer();
                playback = attempt;
                attempt.failed.remove(attempt.selected);
                if (pluginDash) {
                    try {
                        dashPlayer = new BoxDashPlayer(ui, (ChannelPlugin.PlayerUiHost) host, http,
                                source, url, mediaHeaders, playerTitle, !autoAdvance, () -> {
                                    if (!showEpisodes()) closeDashPlayer();
                                }, attempt.lines.size() > 1 ? this::showPlaybackRoutes : null, this,
                                () -> recordPlayback(attempt), () -> playNextEpisode(attempt), reason -> {
                                    closeDashPlayer();
                                    showRouteFailure(attempt, reason);
                                });
                        root.setVisibility(View.GONE);
                        container.addView(dashPlayer, new FrameLayout.LayoutParams(-1, -1));
                    } catch (RuntimeException | LinkageError error) {
                        closeDashPlayer();
                        playback = null;
                        showRouteFailure(attempt, "DASH 播放初始化失败");
                    }
                } else {
                    playHostVod(playbackUrl, mediaHeaders, playerTitle, autoAdvance);
                }
            };
        }, reason -> {
            if (hostTransition) host.status(reason);
            showRouteFailure(attempt, reason);
        });
    }

    private boolean concealOutgoingVideo() {
        if (dashPlayer != null) {
            dashPlayer.concealForSwitch();
            return false;
        }
        if (container.isShown()) return false;
        try { if (host.prepareVod()) return true; }
        catch (LinkageError olderHost) { }
        stopHostVod();
        return false;
    }

    private boolean hostReportsVodFailures() {
        try { return host.reportsVodPlaybackFailures(); }
        catch (LinkageError olderHost) { return false; }
    }

    private void playHostVod(String url, JSONObject headers, String title, boolean autoAdvance) {
        if (autoAdvance) {
            try {
                host.playVod(url, headers, title, false);
                return;
            } catch (LinkageError olderHost) { }
        }
        try { host.playVod(url, headers, title); }
        catch (LinkageError olderHost) { host.playVod(url, headers); }
    }

    private boolean stopHostVod() {
        try { return host.stopVod(); }
        catch (LinkageError olderHost) { return false; }
    }

    @Override public void onVodPlaybackCompleted() {
        playNextEpisode(playback);
    }

    @Override public boolean continueVodPlayback() {
        return playNextEpisode(playback);
    }

    private boolean playNextEpisode(RoutePlayback current) {
        if (disposed || current == null || current != playback || current.owner != screen
                || pending != null || episodeDialog != null || homeMenu != null) return false;
        PlayLine line = current.lines.get(current.selected);
        int next = current.episode + 1;
        if (line.music || next >= line.episodes.size()) return false;
        startPlayback(new RoutePlayback(current.owner, current.title, current.lines, current.selected, next), true, true);
        return true;
    }

    @Override public boolean onVodPlaybackFailed(String reason) {
        RoutePlayback attempt = playback;
        if (disposed || attempt == null || screen != attempt.owner) return false;
        playback = null;
        main.post(() -> {
            if (pending == null) showRouteFailure(attempt, reason);
        });
        return true;
    }

    private RoutePlayback favoritePlayback() {
        RoutePlayback current = playback;
        if (disposed || current == null || current.owner != screen || pending != null
                || root.isShown() || current.lines.get(current.selected).vodId.isEmpty()) return null;
        return current;
    }

    @Override public Boolean playbackFavoriteState() {
        RoutePlayback current = favoritePlayback();
        if (current == null) return null;
        PlayLine line = current.lines.get(current.selected);
        BoxSource.Site site = line.episodes.get(current.episode).site;
        return favorites.find(siteKey(site), line.vodId) != null;
    }

    @Override public void togglePlaybackFavorite() {
        RoutePlayback current = favoritePlayback();
        if (current == null) return;
        PlayLine line = current.lines.get(current.selected);
        BoxSource.Site site = line.episodes.get(current.episode).site;
        boolean saved = favorites.toggle(siteKey(site), shortSiteName(site.name), line.vodId, current.title);
        if (screen.tab == Tab.FAVORITES) renderFavorites();
        toast(saved ? "已收藏" : "已取消收藏");
    }

    @Override public boolean hasPlaybackRoutes() {
        return !disposed && playback != null && screen == playback.owner && playback.lines.size() > 1;
    }

    @Override public void showPlaybackRoutes() {
        if (pendingAutoAdvance) cancelPending();
        if (hasPlaybackRoutes() && pending == null) openPlaybackRoutes(playback, null);
    }

    @Override public boolean showEpisodes() {
        if (disposed || !(context instanceof Activity) || playback == null) return false;
        if (episodeDialog != null) return true;
        if (pendingAutoAdvance) cancelPending();
        RoutePlayback current = playback;
        PlayLine line = current.lines.get(current.selected);
        int playing = current.episode;
        Dialog dialog = new Dialog(context);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout panel = ui.vertical();
        panel.setPadding(ui.px(20), ui.px(16), ui.px(20), ui.px(16));
        GradientDrawable glass = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xf4384956, 0xfa101e29});
        glass.setCornerRadius(ui.px(24));
        glass.setStroke(Math.max(1, ui.px(1)), 0x779db5c7);
        panel.setBackgroundDrawable(glass);
        TextView heading = ui.text("选集", 24, BlUi.TEXT);
        heading.setPadding(ui.px(14), 0, ui.px(14), 0);
        panel.addView(heading, new LinearLayout.LayoutParams(-1, ui.px(42)));
        LinearLayout summary = ui.horizontal();
        TextView route = ui.text(line.name + "  ·  " + line.episodes.size() + " 项", 16, BoxUi.SUB);
        route.setSingleLine(true);
        route.setEllipsize(TextUtils.TruncateAt.END);
        route.setPadding(ui.px(14), 0, ui.px(14), 0);
        summary.addView(route, new LinearLayout.LayoutParams(0, -1, 1));
        if (hasPlaybackRoutes()) action(summary, "切换线路", () -> {
            dialog.dismiss();
            showPlaybackRoutes();
        });
        panel.addView(summary, new LinearLayout.LayoutParams(-1, ui.px(42)));

        int rowHeight = ui.px(46);
        ListView options = new ListView(context);
        options.setDivider(null);
        options.setSelector(ui.capsuleSelector());
        options.setDrawSelectorOnTop(true);
        options.setContentDescription("剧集列表");
        options.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return line.episodes.size(); }
            @Override public Episode getItem(int position) { return line.episodes.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View reuse, ViewGroup parent) {
                LinearLayout row = reuse instanceof LinearLayout ? (LinearLayout) reuse : ui.horizontal();
                if (reuse == null) {
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(ui.px(14), 0, ui.px(14), 0);
                    row.setLayoutParams(new android.widget.AbsListView.LayoutParams(-1, rowHeight));
                    TextView number = ui.text("", 16, BoxUi.SUB);
                    row.addView(number, new LinearLayout.LayoutParams(ui.px(38), -1));
                    TextView title = ui.text("", 20, BlUi.TEXT);
                    title.setSingleLine(true);
                    title.setEllipsize(TextUtils.TruncateAt.END);
                    row.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
                    TextView marker = ui.text("在播", 16, 0xffb9e6ff);
                    marker.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
                    row.addView(marker, new LinearLayout.LayoutParams(ui.px(54), -1));
                }
                ((TextView) row.getChildAt(0)).setText(BoxEpisodeLabel.ordinal(position));
                ((TextView) row.getChildAt(1)).setText(getItem(position).title);
                row.getChildAt(2).setVisibility(position == playing ? View.VISIBLE : View.INVISIBLE);
                return row;
            }
        });
        options.setOnItemClickListener((parent, row, position, id) -> {
            dialog.dismiss();
            if (position != playing) startPlayback(current.at(current.selected, position), true);
        });
        int listHeight = Math.min(line.episodes.size() * rowHeight,
                Math.min(ui.px(360), Math.max(rowHeight, container.getHeight() - ui.px(144))));
        panel.addView(options, new LinearLayout.LayoutParams(-1, listHeight));
        dialog.setContentView(panel);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(0));
            window.setDimAmount(0.4f);
        }
        dialog.setOnKeyListener((owner, key, event) -> {
            if (key != KeyEvent.KEYCODE_BUTTON_A && key != KeyEvent.KEYCODE_BUTTON_SELECT
                    && key != KeyEvent.KEYCODE_NUMPAD_ENTER) return false;
            int selected = options.getSelectedItemPosition();
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled() && selected >= 0) {
                options.performItemClick(options.getSelectedView(), selected, selected);
            }
            return true;
        });
        dialog.setOnDismissListener(owner -> episodeDialog = null);
        dialog.show();
        episodeDialog = dialog;
        if (window != null) window.setLayout(Math.min(container.getWidth() - ui.px(48), ui.px(560)), -2);
        options.requestFocusFromTouch();
        options.setSelection(playing);
        return true;
    }

    private void closeDashPlayer() {
        if (dashPlayer == null) return;
        dashPlayer.close();
        container.removeView(dashPlayer);
        dashPlayer = null;
        playback = null;
        root.setVisibility(View.VISIBLE);
        focusContent();
    }

    private void choices(LinearLayout parent, List<Choice> items, int columns, int height) {
        if (items.isEmpty()) return;
        GridView options = choiceGrid(items, columns, height, false);
        options.setOnItemClickListener((container, view, index, id) -> {
            screen.selection = index;
            items.get(index).action.run();
        });
        addGrid(parent, options);
    }

    private GridView choiceGrid(List<Choice> items, int columns, int height, boolean inPopup) {
        GridView options = ui.grid(columns);
        options.setHorizontalSpacing(ui.px(12));
        options.setVerticalSpacing(ui.px(CHOICE_ROW_GAP));
        options.setSelector(ui.capsuleSelector());
        options.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return items.size(); }
            @Override public Choice getItem(int position) { return items.get(position); }
            @Override public long getItemId(int position) { return position; }
            @Override public View getView(int position, View reuse, ViewGroup container) {
                TextView item = reuse instanceof TextView ? (TextView) reuse : ui.text("", 22, BlUi.TEXT);
                if (reuse == null) {
                    item.setGravity(Gravity.CENTER);
                    int verticalPadding = ui.px(inPopup ? 4 : 8);
                    item.setPadding(ui.px(12), verticalPadding, ui.px(12), verticalPadding);
                    if (inPopup) item.setHeight(ui.px(height));
                    else item.setMinHeight(ui.px(height));
                    item.setCompoundDrawables(null,null,null,null);
                    item.setMaxLines(2);
                    item.setEllipsize(TextUtils.TruncateAt.END);
                    item.setBackgroundDrawable(inPopup ? ui.capsuleGlass(0x353d4a56) : ui.rowGlass(item));
                }
                item.setText(getItem(position).title);
                return item;
            }
        });
        return options;
    }

    private void addGrid(LinearLayout parent, GridView content) {
        grid = content;
        primary = grid;
        parent.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
    }

    private Button homeHeaderAction(LinearLayout header, String label, int icon, Runnable action) {
        Button button = ui.homeButton(label, false);
        if (icon >= 0) {
            Drawable glyph = ui.navigationIcon(icon);
            glyph.setBounds(0, 0, ui.px(26), ui.px(26));
            button.setCompoundDrawables(glyph, null, null, null);
            button.setCompoundDrawablePadding(ui.px(7));
        }
        button.setOnClickListener(view -> action.run());
        header.addView(button, new LinearLayout.LayoutParams(-2, ui.px(HEADER_ITEM_HEIGHT)));
        return button;
    }

    private void linkHomeHeader(Button button) {
        button.setOnKeyListener((view, code, event) -> {
            if (code != KeyEvent.KEYCODE_DPAD_DOWN || homePage == null) return false;
            if (event.getAction() == KeyEvent.ACTION_DOWN) homePage.focusFeature();
            return true;
        });
    }

    private void openHomeStations() {
        if (stations == null || stations.stationChoices.isEmpty()) {
            switchTab(Tab.SITES);
            return;
        }
        if (stationPicker != null || pending != null) return;
        Screen stationScreen = stations;
        List<Choice> items = stationScreen.stationChoices;
        int horizontalMargin = ui.px(34);
        int top = ui.px(76);
        int inset = ui.px(18);
        int headerHeight = ui.px(48);
        int panelWidth = container.getWidth() - 2 * horizontalMargin;
        int maxGridHeight = container.getHeight() - top - horizontalMargin - 2 * inset - headerHeight;
        if (maxGridHeight < ui.px(64) || panelWidth < ui.px(210)) {
            switchTab(Tab.SITES);
            return;
        }

        FrameLayout overlay = new FrameLayout(context);
        overlay.setBackgroundColor(0xbf03070b);
        overlay.setOnClickListener(view -> closeStationPicker());
        overlay.setFocusable(false);
        LinearLayout panel = ui.vertical();
        panel.setClickable(true);
        panel.setFocusable(false);
        panel.setPadding(inset, inset, inset, inset);
        panel.setBackgroundDrawable(ui.glass(0xff101820, 24));
        TextView title = ui.title("切换站点");
        title.setPadding(ui.px(5), 0, 0, 0);
        panel.addView(title, new LinearLayout.LayoutParams(-1, headerHeight));

        int rowHeight = ui.px(64);
        int rowGap = ui.px(CHOICE_ROW_GAP);
        GridView options = choiceGrid(items, 4, 64, true);
        int verticalInset = ui.px(8);
        options.setPadding(options.getPaddingLeft(), verticalInset, options.getPaddingRight(), verticalInset);
        options.setClipToPadding(true);
        options.setScrollBarStyle(View.SCROLLBARS_INSIDE_INSET);
        int columns = ui.gridColumns(4, panelWidth - 2 * inset);
        int rows = (items.size() + columns - 1) / columns;
        int gridPadding = options.getPaddingTop() + options.getPaddingBottom();
        int visibleRows = Math.min(rows, Math.max(1, (maxGridHeight - gridPadding + rowGap) / (rowHeight + rowGap)));
        int gridHeight = visibleRows * (rowHeight + rowGap) - rowGap + gridPadding;
        panel.addView(options, new LinearLayout.LayoutParams(-1, Math.min(maxGridHeight, gridHeight)));
        options.setOnItemClickListener((parent, view, index, id) -> {
            stationScreen.selection = index;
            closeStationPicker();
            items.get(index).action.run();
        });

        FrameLayout.LayoutParams position = new FrameLayout.LayoutParams(panelWidth, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        position.topMargin = top;
        overlay.addView(panel, position);
        stationPicker = overlay;
        if (homePage != null) homePage.setRotationPaused(true);
        root.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        container.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        options.requestFocusFromTouch();
        options.setSelection(Math.min(stationScreen.selection, items.size() - 1));
    }

    private boolean closeStationPicker() {
        if (stationPicker == null) return false;
        container.removeView(stationPicker);
        stationPicker = null;
        root.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        homeSite.requestFocus();
        if (homePage != null) homePage.setRotationPaused(false);
        return true;
    }

    private void openFavorites() {
        if (pending != null) return;
        show(new Screen(Tab.FAVORITES, "收藏", false, this::renderFavorites), true);
    }

    private void renderFavorites() {
        body.removeAllViews();
        grid = null;
        primary = null;
        List<Choice> rows = new ArrayList<>();
        for (BoxFavorites.Entry entry : favorites.list()) {
            String title = videoName(entry.item);
            String label = entry.siteName.isEmpty() ? title : title + "\n" + entry.siteName;
            rows.add(new Choice(label, () -> {
                BoxSource.Site site = knownSites.get(entry.siteKey);
                if (site == null) toast("请先打开该收藏所属的站点配置");
                else openVideo(site, entry.item, true);
            }));
        }
        message(rows.isEmpty() ? "暂无收藏" : "");
        if (!rows.isEmpty()) choices(body, rows, 3, 76);
    }

    private void openPlaybackHistory() {
        if (pending != null) return;
        show(new Screen(Tab.PLAYBACK_HISTORY, "播放历史", false, this::renderPlaybackHistory), true);
    }

    private void renderPlaybackHistory() {
        body.removeAllViews();
        actions.removeAllViews();
        grid = null;
        boolean recording = playbackHistory.enabled();
        Button toggle = action(actions, recording ? "关闭记录" : "开启记录", () -> {
            playbackHistory.setEnabled(!recording);
            renderPlaybackHistory();
            actions.getChildAt(0).requestFocus();
        });
        List<Choice> rows = new ArrayList<>();
        for (BoxPlaybackHistory.Entry entry : playbackHistory.list()) {
            rows.add(new Choice(entry.title + "\n" + entry.episode, () -> {
                BoxSource.Site site = knownSites.get(entry.siteKey);
                if (site == null) { toast("请先打开此记录所属的站点配置"); return; }
                JSONObject video = new JSONObject();
                try { video.put("vod_id", entry.vodId).put("vod_name", entry.title); }
                catch (org.json.JSONException invalid) { throw new IllegalStateException(invalid); }
                playFromCard(site, video, entry);
            }));
        }
        Button clear = action(actions, "清除历史", () -> {
            playbackHistory.clear();
            renderPlaybackHistory();
            focusContent();
        });
        clear.setEnabled(!rows.isEmpty());
        primary = toggle;
        message(rows.isEmpty() ? "暂无播放历史" : "");
        if (!rows.isEmpty()) choices(body, rows, 3, 76);
    }

    private void openHomeMenu(String label, List<Choice> items, int selection) {
        if (homeMenu != null) homeMenu.dismiss();
        Dialog menu = new Dialog(context);
        menu.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout panel = ui.vertical();
        panel.setPadding(ui.px(14), ui.px(12), ui.px(14), ui.px(14));
        panel.setBackgroundDrawable(ui.glass(0xf52d3d46, 21));
        TextView labelView = ui.title(label);
        labelView.setTextColor(BoxUi.TEXT);
        labelView.setPadding(ui.px(12), 0, 0, 0);
        panel.addView(labelView, new LinearLayout.LayoutParams(-1, ui.px(48)));
        ListView list = new ListView(context);
        list.setDivider(null);
        list.setSelector(ui.capsuleSelector());
        list.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return items.size(); }
            @Override public Choice getItem(int index) { return items.get(index); }
            @Override public long getItemId(int index) { return index; }
            @Override public View getView(int index, View old, ViewGroup parent) {
                TextView row = old instanceof TextView ? (TextView) old : ui.text("", 23, BoxUi.TEXT);
                row.setPadding(ui.px(12), 0, ui.px(12), 0);
                row.setSingleLine(true);
                row.setEllipsize(TextUtils.TruncateAt.END);
                row.setMinHeight(ui.px(48));
                row.setText(getItem(index).title);
                return row;
            }
        });
        list.setOnItemClickListener((parent, view, index, id) -> {
            menu.dismiss();
            items.get(index).action.run();
        });
        int height = Math.min(ui.px(48) * items.size(), Math.max(ui.px(48), container.getHeight() - ui.px(180)));
        panel.addView(list, new LinearLayout.LayoutParams(-1, height));
        menu.setContentView(panel);
        menu.setOnDismissListener(dialog -> { if (homeMenu == menu) homeMenu = null; });
        Window window = menu.getWindow();
        if (window != null) window.setBackgroundDrawable(new ColorDrawable(0));
        homeMenu = menu;
        menu.show();
        if (window != null) window.setLayout(Math.min(container.getWidth() - ui.px(70), ui.px(570)), -2);
        list.requestFocusFromTouch();
        list.setSelection(selection);
    }

    private void showRouteFailure(RoutePlayback attempt, String reason) {
        if (disposed || screen != attempt.owner) return;
        String detail = reason == null || reason.trim().isEmpty() ? "当前线路无法播放" : reason;
        attempt.failed.add(attempt.selected);
        if (ICE_CREAM_SANDWICH) {
            toast(safeFailureDetail(detail));
            if (attempt.failed.size() >= attempt.lines.size()) return;
        }
        if (!openPlaybackRoutes(attempt, detail) && !ICE_CREAM_SANDWICH) toast(safeFailureDetail(detail));
    }

    private boolean openPlaybackRoutes(RoutePlayback attempt, String reason) {
        if (disposed || screen != attempt.owner || !(context instanceof Activity)) return false;
        RoutePlayback active = playback;
        boolean fromPlayer = active != null && active.lines == attempt.lines
                && (dashPlayer != null || !container.isShown());
        boolean choosingWhilePlaying = fromPlayer && reason == null;
        if (!fromPlayer && !root.isShown()) return false;
        if (homeMenu != null) homeMenu.dismiss();

        Dialog menu = new Dialog(context);
        menu.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout panel = ui.vertical();
        panel.setPadding(ui.px(24), ui.px(22), ui.px(24), ui.px(20));
        GradientDrawable surface = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xfc2e2923, 0xff171719});
        surface.setCornerRadius(ui.px(22));
        surface.setStroke(Math.max(1, ui.px(1)), 0x887c6549);
        panel.setBackgroundDrawable(surface);
        TextView name = ui.text(attempt.title, 20, BoxUi.SUB);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        panel.addView(name);
        boolean noAlternative = reason != null && !fromPlayer
                && (attempt.lines.isEmpty() || attempt.failed.size() >= attempt.lines.size());
        TextView title = ui.title(noAlternative || attempt.lines.isEmpty() ? "暂时无法播放" : "选择线路");
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, ui.px(35));
        title.setTextColor(0xfffff0d9);
        panel.addView(title, new LinearLayout.LayoutParams(-1, ui.px(58)));
        if (reason != null) {
            String detail = reason.replaceAll("(?i)https?://\\S+", "播放地址");
            TextView status = ui.text(detail, 18, 0xffdfc0a1);
            status.setMaxLines(2);
            status.setEllipsize(TextUtils.TruncateAt.END);
            panel.addView(status);
        }

        ListView routes = new ListView(context);
        routes.setContentDescription("播放线路");
        routes.setDivider(null);
        GradientDrawable focus = ui.fill(0x33f4dfbd, 12);
        focus.setStroke(Math.max(1, ui.px(2)), 0xfff4dfbd);
        routes.setSelector(focus);
        routes.setDrawSelectorOnTop(true);
        routes.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return attempt.lines.size(); }
            @Override public PlayLine getItem(int index) { return attempt.lines.get(index); }
            @Override public long getItemId(int index) { return index; }
            @Override public View getView(int index, View previous, ViewGroup parent) {
                LinearLayout row = previous instanceof LinearLayout ? (LinearLayout) previous : ui.horizontal();
                if (previous == null) {
                    row.setPadding(ui.px(16), 0, ui.px(14), 0);
                    row.setLayoutParams(new android.widget.AbsListView.LayoutParams(-1, ui.px(58)));
                    TextView label = ui.text("", 23, BoxUi.TEXT);
                    label.setSingleLine(true);
                    label.setEllipsize(TextUtils.TruncateAt.END);
                    row.addView(label, new LinearLayout.LayoutParams(0, -1, 1));
                    row.addView(ui.text("", 17, 0xffddaa81), new LinearLayout.LayoutParams(-2, -1));
                }
                TextView label = (TextView) row.getChildAt(0);
                label.setText(getItem(index).name);
                TextView marker = (TextView) row.getChildAt(1);
                boolean playing = choosingWhilePlaying && index == active.selected;
                marker.setText(playing ? "正在播放" : attempt.failed.contains(index) ? "播放失败" : "");
                marker.setTextColor(playing ? 0xffbad8b2 : 0xffddaa81);
                return row;
            }
        });
        routes.setOnItemClickListener((parent, row, index, id) -> {
            if (screen != attempt.owner || pending != null) return;
            if (choosingWhilePlaying && index == active.selected) {
                menu.dismiss();
                return;
            }
            int episode = attempt.matchingEpisode(index);
            if (episode < 0) {
                toast("该线路没有当前剧集");
                return;
            }
            menu.dismiss();
            startPlayback(attempt.at(index, episode), fromPlayer);
        });
        if (!attempt.lines.isEmpty()) {
            LinearLayout.LayoutParams listSize = new LinearLayout.LayoutParams(-1, 0, 1);
            listSize.topMargin = ui.px(16);
            panel.addView(routes, listSize);
        }
        LinearLayout buttons = ui.horizontal();
        buttons.setGravity(Gravity.RIGHT);
        Button search = noAlternative && !attempt.title.isEmpty() ? action(buttons, "搜索同名", () -> {
            menu.dismiss();
            chooseSearchSite(attempt.title);
        }) : null;
        Button back = action(buttons, "返回", menu::dismiss);
        panel.addView(buttons, new LinearLayout.LayoutParams(-1, ui.px(56)));
        menu.setContentView(panel);
        menu.setOnDismissListener(dialog -> {
            if (homeMenu == menu) homeMenu = null;
        });
        homeMenu = menu;
        menu.show();
        Window window = menu.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(0));
            window.setDimAmount(.58f);
            window.setGravity(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
            WindowManager.LayoutParams params = window.getAttributes();
            params.x = ui.px(18);
            window.setAttributes(params);
            window.setLayout(Math.min(ui.px(470), Math.max(1, container.getWidth() - ui.px(36))),
                    attempt.lines.isEmpty() ? -2 : Math.min(ui.px(640), Math.max(1, container.getHeight() - ui.px(44))));
        }
        if (search != null) search.requestFocusFromTouch();
        else if (attempt.lines.isEmpty()) back.requestFocus();
        else {
            int next = attempt.selected;
            if (reason != null) {
                for (int i = 0; i < attempt.lines.size(); i++) {
                    next = (next + 1) % attempt.lines.size();
                    if (!attempt.failed.contains(next)) break;
                }
            }
            routes.requestFocusFromTouch();
            routes.setSelection(next);
        }
        return true;
    }

    private void toast(String text) {
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show();
    }

    private Button action(LinearLayout parent, String label, Runnable run) {
        Button button = ui.button(label);
        int icon=label.startsWith("▶")?7:label.equals("搜索同名")?3:-1;
        if(icon>=0){
            button.setText(label.startsWith("▶")?label.substring(1).trim():label);
            Drawable glyph=ui.actionIcon(icon);glyph.setBounds(0,0,ui.px(24),ui.px(24));
            button.setCompoundDrawables(glyph,null,null,null);button.setCompoundDrawablePadding(ui.px(8));
            button.setContentDescription(button.getText());
        }
        button.setAllCaps(false);
        button.setOnClickListener(view -> run.run());
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(-2, -2);
        size.rightMargin = ui.px(12);
        parent.addView(button, size);
        return button;
    }

    private void show(Screen next, boolean push) {
        boolean home = next.isHome();
        boolean keepCurrent = push && !home && screen != null && screen != next;
        cancelCategoryPrefetch();
        if (grid != null) {
            for (int i = 0; i < grid.getChildCount(); i++) {
                View card = grid.getChildAt(i);
                if (card instanceof BoxTile) ((BoxTile) card).releaseCover(art);
            }
        }
        art.clear(backdropArt);
        art.cancelFrost();
        backdropKey = "";
        backdropGeneration++;
        if (!home) closeStationPicker();
        playback = null;
        cancelHomePreview();
        if (screen != null && screen != next) {
            cancelRecommendations();
            if (!keepCurrent) cancelSearch(screen.search);
        }
        if (home) {
            clearHistory();
            if (next.homeStations == null) next.homeStations = stations;
            else stations = next.homeStations;
        } else if (keepCurrent) {
            saveSelection();
            history.push(screen);
            if (history.size() > MAX_HISTORY) {
                Screen root = history.removeLast();
                cancelSearch(history.removeLast().search);
                history.addLast(root);
            }
        }
        screen = next;
        homeSite.setVisibility(View.GONE);
        homeCategories.setVisibility(View.GONE);
        homeSearch.setVisibility(home || next.tab == Tab.SITES ? View.VISIBLE : View.GONE);
        homeFavorites.setVisibility(home ? View.VISIBLE : View.GONE);
        homeHistory.setVisibility(home ? View.VISIBLE : View.GONE);
        root.setPadding(ui.px(34), ui.px(15), ui.px(34), ui.px(24));
        ambientBackdrop();
        if (next.tab == Tab.SITES) stations = next;
        ((View) heading.getParent()).setVisibility(View.VISIBLE);
        heading.setText(next.title);
        heading.setVisibility(View.VISIBLE);
        categoryTabs.setVisibility(View.GONE);
        if (next.tab == Tab.SITES) {
            categoryButtons.removeAllViews();
            headerSite = null;
            headerCategories = null;
        }
        message("");
        actions.removeAllViews();
        body.removeAllViews();
        homePage = null;
        featuredItem = null;
        grid = null;
        primary = null;
        next.render.run();
        scheduleCategoryPrefetch();
        if (stationPicker != null && homePage != null) homePage.setRotationPaused(true);
        focusContent();
        root.post(()->{if(!disposed&&screen==next&&root.isShown()&&dashPlayer==null)focusContent();});
    }

    private void clearHistory() {
        for (Screen previous : history) cancelSearch(previous.search);
        history.clear();
    }

    private void ambientBackdrop() {
        backdropArt.setVisibility(View.GONE);
        displayAmbient(false);
    }

    private void backdrop(List<String> urls,boolean cinema) {
        if(cinema){
            backdropArt.setVisibility(View.VISIBLE);
            displayAmbient(true);
        }else ambientBackdrop();
        android.util.DisplayMetrics display = context.getResources().getDisplayMetrics();
        int viewport = Math.max(display.widthPixels, display.heightPixels);
        int edge = cinema ? KITKAT ? Math.min(800, viewport) : Math.min(1440, Math.round(viewport * 1.25f))
                : art.thumbnailEdge();
        String key = cinema + "\n" + edge + "\n" + TextUtils.join("\n", urls);
        if (key.equals(backdropKey) && backdropArt.getDrawable() != null) return;
        backdropKey = key;
        int request = ++backdropGeneration;
        if (cinema && urls.isEmpty()) {
            ambientArt.setTag(null);
            ambientBlur = null;
            browsingScene = null;
            controlGlass.image(null);
            displayAmbient(true);
        }
        BoxArt.Ready ready = bitmap -> updateAmbient(key, request, bitmap);
        if (cinema) art.loadBackdrop(backdropArt, urls, edge, ready);
        else art.load(backdropArt, urls.isEmpty() ? "" : urls.get(0), edge, ready);
    }

    private void displayAmbient(boolean cinema) {
        cinemaScene = cinema;
        boolean combined = KITKAT && !cinema && browsingScene != null;
        Bitmap bitmap = combined ? browsingScene : ambientBlur;
        if (shownAmbient != bitmap) {
            shownAmbient = bitmap;
            ambientArt.setImageBitmap(bitmap);
        }
        if (!combined) {
            Drawable shade = cinema ? cinemaShade : browsingShade;
            if (backdropShade.getBackground() != shade) backdropShade.setBackgroundDrawable(shade);
        }
        backdropShade.setVisibility(combined ? View.GONE : View.VISIBLE);
    }

    private void updateAmbient(String key, int request, Bitmap bitmap) {
        if (request != backdropGeneration || key.equals(ambientArt.getTag())) return;
        art.frost(bitmap, blurred -> {
            if (disposed || request != backdropGeneration) return;
            ambientArt.setTag(key);
            ambientBlur = blurred;
            if (KITKAT) browsingScene = BoxBackdrop.browsingScene(blurred,
                    Math.max(1, container.getWidth()), Math.max(1, container.getHeight()));
            controlGlass.image(blurred);
            displayAmbient(cinemaScene);
        });
    }

    private void saveSelection() {
        if (grid != null && grid.getSelectedItemPosition() >= 0) {
            screen.selection = grid.getSelectedItemPosition();
        }
    }

    private void focusContent() {
        if (stationPicker != null) return;
        if (homePage != null && homePage.focusFeature()) {
            return;
        } else if (primary != null && primary != grid && primary.isShown() && primary.requestFocusFromTouch()) {
            return;
        } else if (grid != null && grid.isShown() && grid.getCount() > 0) {
            if (!grid.hasFocus()) grid.requestFocusFromTouch();
            int position = Math.min(screen.selection, grid.getCount() - 1);
            if (grid.getSelectedItemPosition() != position) grid.setSelection(position);
        } else {
            if (homeSite.isShown()) homeSite.requestFocus();
            else if (categoryTabs.isShown() && categoryButtons.getChildCount() > 0)
                categoryButtons.getChildAt(0).requestFocus();
            else if (homeSearch.isShown()) homeSearch.requestFocus();
        }
    }

    private void load(String title, Load operation) {
        load(title, operation, null);
    }

    private void load(String title, Load operation, Submit onFailure) {
        load(title, operation, onFailure, false);
    }

    private void load(String title, Load operation, Submit onFailure, boolean joinCategory) {
        if (disposed || pending != null) return;
        if (joinCategory) main.removeCallbacks(categoryWarmup);
        else cancelCategoryPrefetch();
        int request = ++generation;
        pending = worker.submit(() -> {
            try {
                Runnable result = operation.run();
                main.post(() -> {
                    if (disposed || generation != request) return;
                    finishLoading();
                    result.run();
                });
            } catch (Exception | LinkageError error) {
                main.post(() -> {
                    if (disposed || generation != request) return;
                    finishLoading();
                    String compatibility = unsupportedAndroid(error);
                    String detail = error instanceof IOException ? error.getMessage() : error.getClass().getSimpleName();
                    if (onFailure != null && !(ICE_CREAM_SANDWICH && compatibility != null)) {
                        String reason = compatibility != null ? compatibility : failureDetail(error, "播放地址加载失败");
                        onFailure.accept(reason);
                        return;
                    }
                    if (compatibility != null) {
                        toast(compatibility);
                        return;
                    }
                    message("加载失败 · " + (detail == null ? "请检查站点" : detail));
                    if (ICE_CREAM_SANDWICH) toast(failureDetail(error, "加载失败，请稍后重试"));
                    if (!root.isShown() && playback != null) host.status(status.getText().toString());
                });
            }
        });
        pendingAutoAdvance = title == null;
        if (!pendingAutoAdvance && !title.isEmpty()) showLoading(title);
    }

    private static String unsupportedAndroid(Throwable error) {
        if (android.os.Build.VERSION.SDK_INT >= 19) return null;
        boolean invalidComponent = false;
        for (int depth = 0; error != null && depth < 8; depth++, error = error.getCause()) {
            if (error instanceof NoClassDefFoundError || error instanceof ClassNotFoundException) {
                String symbol = error.getMessage();
                if (symbol != null) {
                    symbol = symbol.trim().replace('/', '.');
                    if (symbol.startsWith("L") && symbol.endsWith(";"))
                        symbol = symbol.substring(1, symbol.length() - 1);
                    if ("java.util.Objects".equals(symbol) || "java.nio.charset.StandardCharsets".equals(symbol))
                        return "此站点需要 Android 4.4 或更新系统";
                }
            }
            invalidComponent |= error instanceof LinkageError || error instanceof ClassNotFoundException;
        }
        return ICE_CREAM_SANDWICH && invalidComponent ? "当前设备无法运行此站点的组件" : null;
    }

    private static String failureDetail(Throwable error, String fallback) {
        for (int depth = 0; error != null && depth < 8; depth++, error = error.getCause()) {
            if (error instanceof java.net.SocketTimeoutException
                    || error instanceof java.io.InterruptedIOException && "timeout".equalsIgnoreCase(error.getMessage()))
                return "连接超时，请稍后重试";
            if (error instanceof java.net.UnknownHostException || error instanceof java.net.ConnectException)
                return "无法连接站点，请检查网络";
            if (error instanceof javax.net.ssl.SSLException) return "无法与站点建立安全连接";
            if (error instanceof IOException && error.getMessage() != null && !error.getMessage().trim().isEmpty())
                return safeFailureDetail(error.getMessage());
        }
        return fallback;
    }

    private static String safeFailureDetail(String detail) {
        return detail.replaceAll("(?i)https?://\\S+", "地址");
    }

    private void showLoading(String title) {
        if (context instanceof Activity && !((Activity) context).isFinishing()) {
            Dialog dialog = new Dialog(context) {
                @Override public void onBackPressed() {
                    if (loadingDialog == this && pending != null) cancelPending();
                }
            };
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            dialog.setCanceledOnTouchOutside(false);

            LinearLayout panel = ui.vertical();
            panel.setPadding(ui.px(24), ui.px(18), ui.px(24), ui.px(12));
            panel.setBackgroundDrawable(ui.glass(0xf52c3d49, 24));
            panel.setFocusableInTouchMode(true);
            LinearLayout heading = ui.horizontal();
            heading.setGravity(Gravity.CENTER_VERTICAL);
            ProgressBar spinner = new ProgressBar(context, null, android.R.attr.progressBarStyleSmall);
            spinner.setIndeterminate(true);
            if (android.os.Build.VERSION.SDK_INT >= 16) {
                spinner.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            }
            int size = ui.px(26);
            heading.addView(spinner, new LinearLayout.LayoutParams(size, size));
            TextView caption = ui.text(title, 24, BoxUi.TEXT);
            caption.setPadding(ui.px(14), 0, 0, 0);
            heading.addView(caption, new LinearLayout.LayoutParams(0, -2, 1));
            panel.addView(heading, new LinearLayout.LayoutParams(-1, ui.px(52)));

            TextView cancel = ui.text("取消加载 · 返回键", 18, BoxUi.SUB);
            cancel.setGravity(Gravity.CENTER);
            cancel.setPadding(ui.px(14), 0, ui.px(14), 0);
            cancel.setBackgroundDrawable(ui.capsuleGlass(0x555d7586));
            cancel.setContentDescription("取消加载，遥控器可按返回键");
            // Focus stays on the panel so a repeated OK cannot cancel or restart the request.
            cancel.setFocusable(false);
            cancel.setOnClickListener(view -> {
                if (loadingDialog == dialog && pending != null) cancelPending();
            });
            LinearLayout.LayoutParams cancelBounds = new LinearLayout.LayoutParams(-2, ui.px(42));
            cancelBounds.gravity = Gravity.RIGHT;
            panel.addView(cancel, cancelBounds);
            dialog.setContentView(panel);
            Window window = dialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawable(new ColorDrawable(0));
                window.setDimAmount(0.4f);
                window.setWindowAnimations(0);
            }
            try {
                dialog.show();
                loadingDialog = dialog;
                if (window != null) {
                    int availableWidth = context.getResources().getDisplayMetrics().widthPixels - ui.px(32);
                    window.setLayout(Math.min(ui.px(396), availableWidth), -2);
                }
                panel.requestFocus();
                return;
            } catch (WindowManager.BadTokenException detached) {
                // The host may be finishing while a configuration request is starting.
            }
        }
        statusBeforeInlineLoading = status.getText().toString();
        message(title);
    }

    private void finishLoading() {
        if (homeTimeout != null) {
            main.removeCallbacks(homeTimeout);
            homeTimeout = null;
        }
        pending = null;
        pendingAutoAdvance = false;
        scheduleCategoryPrefetch();
        Dialog dialog = loadingDialog;
        loadingDialog = null;
        if (dialog != null) dialog.dismiss();
        if (statusBeforeInlineLoading != null) {
            message(statusBeforeInlineLoading);
            statusBeforeInlineLoading = null;
        }
    }

    private void message(String text) {
        status.setText(text);
        status.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private static String videoName(JSONObject video) {
        return BlUi.plain(video.optString("vod_name", video.optString("vod_id")));
    }

    private static String metadata(JSONObject item, String... keys) {
        Set<String> values = new LinkedHashSet<>();
        for (String key : keys) {
            String value = BlUi.plain(item.optString(key)).trim();
            if (!value.isEmpty()&&!value.equals("0")&&!value.equalsIgnoreCase("null")&&!value.equalsIgnoreCase("undefined")) values.add(value);
        }
        return TextUtils.join("  ·  ", values);
    }

    private String artwork(BoxSource.Site site, JSONObject item) {
        return artwork(site, item, "vod_pic");
    }

    private List<String> homeArtwork(BoxSource.Site site, JSONObject item) {
        Set<String> pictures = new LinkedHashSet<>();
        for (String key : new String[]{"vod_backdrop", "vod_pic_slide", "vod_fanart",
                "backdrop", "vod_banner", "vod_pic_bg", "vod_pic_thumb", "vod_thumb"}) {
            String picture = artwork(site, item, key);
            if (!picture.isEmpty()) pictures.add(picture);
            if (pictures.size() == 3) break;
        }
        // Verified WeTV artwork for the 2026 film, whose feed only exposes a portrait.
        if (isTaisui(item)) {
            pictures.add("https://newpic.wetvinfo.com/vpic_cover/z41029wg748/z41029wg748_hz.jpg/1280");
        }
        String poster = artwork(site, item);
        if (!poster.isEmpty()) pictures.add(poster);
        return new ArrayList<>(pictures);
    }

    private static boolean isTaisui(JSONObject item) {
        return "太岁".equals(videoName(item)) && "2026".equals(item.optString("vod_year").trim());
    }

    private String artwork(BoxSource.Site site, JSONObject item, String... keys) {
        for (String key : keys) {
            String picture = item.optString(key).trim();
            if (picture.isEmpty() || picture.equalsIgnoreCase("null")) continue;
            try {
                int offset = BoxArt.headerOffset(picture);
                String suffix = offset < 0 ? "" : picture.substring(offset);
                if (offset >= 0) picture = picture.substring(0, offset);
                picture = source.playbackUrl(picture);
                String origin = site.type == 3 ? site.origin : BoxHttp.resolve(site.origin, site.api);
                return BoxHttp.resolve(origin, picture) + suffix;
            } catch (Exception invalid) {
                // Other artwork fields can still contain a usable image.
            }
        }
        return "";
    }

    private static int focusDirection(int key) {
        switch (key) {
            case KeyEvent.KEYCODE_DPAD_UP: return View.FOCUS_UP;
            case KeyEvent.KEYCODE_DPAD_DOWN: return View.FOCUS_DOWN;
            case KeyEvent.KEYCODE_DPAD_LEFT: return View.FOCUS_LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return View.FOCUS_RIGHT;
            default: return 0;
        }
    }

    @Override public boolean onBack() {
        if (disposed || screen == null) return false;
        if (pending != null) {
            cancelPending();
            return true;
        }
        Dialog dialog = episodeDialog != null && episodeDialog.isShowing() ? episodeDialog : homeMenu;
        if (dialog != null && dialog.isShowing()) {
            dialog.dismiss();
            return true;
        }
        if (closeStationPicker()) return true;
        if (dashPlayer != null) {
            if (!dashPlayer.hideControls()) closeDashPlayer();
            return true;
        }
        if (!history.isEmpty()) {
            show(history.pop(), false);
            return true;
        }
        // The host owns the confirmation and restoration of its channel list.
        return false;
    }

    private void cancelPending() {
        cancelCategoryPrefetch();
        generation++;
        pending.cancel(true);
        if (pendingHome != null) {
            pendingHome.cancelRequests();
            pendingHome = null;
            homeLoads.purge();
        } else {
            browseHttp.cancelRequests();
        }
        finishLoading();
    }

    @Override public void setActive(boolean active) {
        if (!active) {
            cancelHomePreview();
            cancelCategoryPrefetch();
        }
        if (dashPlayer != null) dashPlayer.setActive(active);
        else if(active)main.post(()->{
            if (!disposed && root.isShown()) {
                if (homePage != null) homePage.restartRotation();
                if (root.findFocus() == null) focusContent();
                scheduleCategoryPrefetch();
            }
        });
    }
    private void recordPlayback(RoutePlayback current) {
        if (disposed || current == null || current != playback || current.owner != screen
                || current.recorded || root.isShown()) return;
        current.recorded = true;
        if (!playbackHistory.enabled()) return;
        PlayLine line = current.lines.get(current.selected);
        if (line.vodId.isEmpty()) return;
        Episode episode = line.episodes.get(current.episode);
        playbackHistory.record(new BoxPlaybackHistory.Entry(siteKey(episode.site), line.vodId, current.title,
                line.name, episode.title, current.selected, current.episode));
        if (screen.tab == Tab.PLAYBACK_HISTORY) renderPlaybackHistory();
    }

    @Override public void update(long positionMs, boolean playing) {
        if (dashPlayer != null) dashPlayer.reportPlayback();
        else if (playing) recordPlayback(playback);
    }

    @Override public void dispose() {
        if (disposed) return;
        disposed = true;
        cancelCategoryPrefetch();
        categoryWorker.shutdownNow();
        closeStationPicker();
        if (homeMenu != null) homeMenu.dismiss();
        if (episodeDialog != null) episodeDialog.dismiss();
        if (screen != null) cancelSearch(screen.search);
        clearHistory();
        searches.shutdownNow();
        if (authorizationPreferences != null && authorizationListener != null)
            authorizationPreferences.unregisterOnSharedPreferenceChangeListener(authorizationListener);
        closeDashPlayer();
        if (sniffer != null) sniffer.close();
        cancelHomePreview();
        cancelRecommendations();recommendations.shutdownNow();homes.clear();pages.clear();
        if (pending != null) cancelPending();
        homeLoads.shutdownNow();
        if (art != null) art.close();
        main.removeCallbacksAndMessages(null);
        worker.execute(() -> { if (source != null) source.close(); });
        worker.shutdown();
    }
}
