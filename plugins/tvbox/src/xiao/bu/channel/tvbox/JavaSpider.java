package xiao.bu.channel.tvbox;

import android.app.Application;
import android.content.Context;
import android.util.LruCache;
import com.github.catvod.Proxy;
import com.github.catvod.crawler.Spider;
import dalvik.system.DexClassLoader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.Response;
import org.json.JSONArray;
import org.json.JSONObject;

final class JavaSpider implements BoxSource.Spider, LocalSpiderProxy.Source {
    static final class EmptyResponse extends IOException {
        EmptyResponse() { super("站点接口返回空内容"); }
    }

    static boolean incompatibleNativeAbi(Throwable error) {
        for (int depth = 0; error != null && depth < 8; depth++, error = error.getCause()) {
            if (error instanceof NativeAbiMismatch) return true;
            if (!(error instanceof UnsatisfiedLinkError) || error.getMessage() == null) continue;
            String detail = error.getMessage().toLowerCase(java.util.Locale.US);
            if (detail.contains("unexpected e_machine") || detail.contains("wrong elf class")
                    || detail.contains("32-bit instead of 64-bit") || detail.contains("64-bit instead of 32-bit")
                    || detail.contains("is for em_") && detail.contains("instead of em_")) return true;
        }
        return false;
    }

    static final class NativeAbiMismatch extends IOException {
        NativeAbiMismatch(Throwable cause) { super("当前设备架构与此站点的爬虫不兼容", cause); }
    }

    static final class Jars {
        private final Context context;
        private final BoxHttp http;
        private LocalSpiderProxy proxy;
        private boolean closed;
        private static final class Loaded {
            final DexClassLoader loader; final long created = System.currentTimeMillis();
            final String verifiedPath;
            Loaded(DexClassLoader loader, File file) {
                this.loader = loader;
                this.verifiedPath = file.getAbsolutePath();
            }
        }
        // On Dalvik, running CatVod Init again can rebuild a second DEX for
        // several seconds. Only transfer idle loaders, never a site or its proxy.
        // Keep both TLS modes separate and revalidate the JAR on every entry.
        private static final boolean DALVIK = android.os.Build.VERSION.SDK_INT <= 19;
        private static final LruCache<String, Loaded> idle = new LruCache<>(2);
        private static final Runnable expireIdle = idle::evictAll;
        private static final android.os.Handler expiry = DALVIK
                ? new android.os.Handler(android.os.Looper.getMainLooper()) : null;
        private final LruCache<String, Loaded> loaders = new LruCache<>(6);
        private final AtomicInteger activeSpiders = new AtomicInteger();
        private volatile boolean reusable = true;

        void invalidate() {
            synchronized (idle) {
                reusable = false;
                idle.evictAll();
            }
        }

        private final LruCache<String, Long> incompatibleJars = new LruCache<>(6);

        private final LegacySpiderTls tls;
        Jars(Context context, BoxHttp http) {
            this.context = context;
            this.http = http;
            tls = LegacySpiderTls.forHost(http.sockets(), android.os.Build.VERSION.SDK_INT);
        }

        synchronized LocalSpiderProxy proxy() throws IOException {
            if (closed || Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("爬虫加载已取消");
            if (proxy == null) proxy = new LocalSpiderProxy();
            return proxy;
        }

        synchronized boolean isJavaPlaylist(okhttp3.HttpUrl address) {
            return proxy != null && proxy.isJavaPlaylist(address);
        }

        synchronized JavaSpider open(BoxSource.Site site, String specification, String extend, boolean activate, BoxHttp transport) throws Exception {
            LegacySpiderTls transportTls = tls != null && tls.supports(site.api) ? tls : null;
            boolean entered = transportTls != null && transportTls.enter();
            try {
                return create(site, specification, extend, activate, transport, transportTls);
            } finally {
                if (entered) transportTls.leave();
            }
        }

        private JavaSpider create(BoxSource.Site site, String specification, String extend, boolean activate,
                                  BoxHttp transport, LegacySpiderTls transportTls) throws Exception {
            Long incompatibleAt = incompatibleJars.get(specification);
            if (incompatibleAt != null && android.os.SystemClock.elapsedRealtime() - incompatibleAt < 120000L)
                throw new NativeAbiMismatch(null);
            LocalSpiderProxy proxy = proxy();
            Proxy.configure(proxy.url());
            // CatVod keeps static clients in the spider loader. Keep the two
            // transports isolated regardless of which site is opened first.
            String loaderKey = transportTls == null ? specification : "legacy-tls\n" + specification;
            Loaded cached = loaders.get(loaderKey);
            long age = cached == null ? Long.MAX_VALUE : System.currentTimeMillis() - cached.created;
            DexClassLoader loader = cached != null && age >= 0 && (age < 600000
                    || specification.matches("(?is).*;md5;[0-9a-f]{32}")) ? cached.loader : null;
            if (loader == null) {
                File file = fetch(specification, transport);
                if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException("爬虫加载已取消");
                // The filename is the verified SHA-256. A refreshed URL with the same
                // content must not consume another slot in Dalvik's LinearAlloc arena.
                Loaded ready = DALVIK && reusable ? (cached != null ? cached : idle.remove(loaderKey)) : null;
                if (ready != null && ready.verifiedPath.equals(file.getAbsolutePath())) {
                    loader = ready.loader;
                    loaders.put(loaderKey, new Loaded(loader, file));
                } else {
                    loader = new DexClassLoader(file.getPath(), file.getParent(), null, JavaSpider.class.getClassLoader());
                    try {
                        initializeJar(loader, new SpiderApplication(context.getApplicationContext(), JavaSpider.class.getClassLoader()));
                    } catch (Exception | LinkageError error) {
                        if (!incompatibleNativeAbi(error)) throw error;
                        incompatibleJars.put(specification, android.os.SystemClock.elapsedRealtime());
                        throw new NativeAbiMismatch(error);
                    }
                    loaders.put(loaderKey, new Loaded(loader, file));
                }
            }
            String name = site.api.substring(4);
            if (!name.matches("[A-Za-z_$][A-Za-z0-9_$]*")) throw new IOException("CatVod 入口名无效");
            Class<?> type;
            try { type = loader.loadClass("com.github.catvod.spider." + name); }
            catch (ClassNotFoundException absent) { type = loader.loadClass("com.github.catvod.crawler." + name); }
            Object target = type.getConstructor().newInstance();
            if (target instanceof Spider) {
                ((Spider) target).attach(context);
                ((Spider) target).siteKey = site.key;
            }
            JavaSpider spider = new JavaSpider(target, loader, proxy, transportTls);
            try {
                Method init = optional(type, "init", Context.class, String.class);
                if (init != null) call(init, target, context, extend);
                else call(type.getMethod("init", Context.class), target, context);
                activeSpiders.incrementAndGet();
                spider.owner = this;
                if (activate) proxy.set(spider);
                return spider;
            } catch (Exception | LinkageError ex) {
                spider.close();
                throw ex;
            }
        }

        private File fetch(String specification, BoxHttp transport) throws Exception {
            String[] parts = specification.split(";md5;", 2);
            String md5 = parts.length == 2 ? parts[1] : "";
            if (md5.startsWith("http")) md5 = transport.text(md5, 1024).trim();
            if (!md5.isEmpty() && !md5.matches("(?i)[0-9a-f]{32}")) throw new IOException("CatVod JAR 的 MD5 无效");
            File dir = new File(context.getCacheDir(), "tvbox-spiders");
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("无法创建 CatVod 缓存");
            File cached = SpiderJarCache.find(dir, specification, md5, System.currentTimeMillis());
            if (cached != null) return cached;
            File temp = File.createTempFile("jar-", ".tmp", dir);
            try {
                MessageDigest hash = MessageDigest.getInstance("SHA-256");
                MessageDigest legacyHash = MessageDigest.getInstance("MD5");
                try (Response response = transport.get(parts[0])) {
                    if (!response.isSuccessful() || response.body() == null) throw new IOException("CatVod JAR HTTP " + response.code());
                    try (InputStream in = response.body().byteStream(); FileOutputStream out = new FileOutputStream(temp)) {
                        byte[] buffer = new byte[16384];
                        int size = 0;
                        for (int n; (n = in.read(buffer)) != -1;) {
                            size += n;
                            if (size > 32 * 1024 * 1024) throw new IOException("CatVod JAR 超过 32 MB");
                            hash.update(buffer, 0, n);
                            legacyHash.update(buffer, 0, n);
                            out.write(buffer, 0, n);
                        }
                    }
                }
                if (!md5.isEmpty() && !md5.equalsIgnoreCase(hex(legacyHash.digest())))
                    throw new IOException("CatVod JAR 的 MD5 不匹配");
                File target = new File(dir, hex(hash.digest()) + ".jar");
                if (target.isFile() && !target.getName().equals(SpiderJarCache.hash(target, "SHA-256") + ".jar")
                        && !target.delete()) throw new IOException("无法替换损坏的 CatVod 缓存");
                if (!target.isFile() && (!temp.setReadOnly() || !temp.renameTo(target)))
                    throw new IOException("无法保存站点爬虫缓存，请检查设备可用空间");
                SpiderJarCache.remember(dir, specification, target.getName().replace(".jar", ""), md5,
                        System.currentTimeMillis());
                return target;
            } finally {
                temp.delete();
            }
        }

        private static void initializeJar(ClassLoader loader, Context context) throws Exception {
            Class<?> init;
            try { init = loader.loadClass("com.github.catvod.spider.Init"); }
            catch (ClassNotFoundException absent) { return; }
            call(init.getMethod("init", Context.class), null, context);
        }

        synchronized void close() {
            if (closed) return;
            closed = true;
            if (tls != null) tls.close();
            if (proxy != null) proxy.close();
            if (DALVIK && activeSpiders.get() == 0 && loaders.size() != 0 && (proxy == null || proxy.idle())) {
                synchronized (idle) {
                    if (reusable) {
                        for (Map.Entry<String, Loaded> entry : loaders.snapshot().entrySet())
                            idle.put(entry.getKey(), entry.getValue());
                        expiry.removeCallbacks(expireIdle);
                        expiry.postDelayed(expireIdle, 120000);
                    }
                }
            }
            loaders.evictAll();
            incompatibleJars.evictAll();
        }
    }

    private static final class SpiderApplication extends Application {
        private final ClassLoader loader;

        SpiderApplication(Context application, ClassLoader loader) {
            this.loader = loader;
            attachBaseContext(application);
        }

        @Override public ClassLoader getClassLoader() { return loader; }
        @Override public Context getApplicationContext() { return this; }
    }

    private final Object target;
    private final Class<?> type;
    private final ClassLoader loader;
    private final LocalSpiderProxy server;
    private final LegacySpiderTls tls;
    private boolean musicPrepared;
    private Jars owner;

    private JavaSpider(Object target, ClassLoader loader, LocalSpiderProxy server, LegacySpiderTls tls) {
        this.target = target;
        this.type = target.getClass();
        this.loader = loader;
        this.server = server;
        this.tls = tls;
    }
    boolean prepareMusic() throws Exception {
        if (!musicPrepared) {
            if (!MusicSearch.prepare(target)) return false;
            musicPrepared = true;
        }
        return true;
    }
    JSONObject musicSearch(BoxHttp http, String query, int page) throws Exception {
        if (!prepareMusic()) return null;
        return MusicSearch.search(target, http, query, page);
    }
    JSONObject musicPlay(BoxHttp http, String id) throws Exception { return MusicSearch.play(target, http, id); }

    public JSONObject invoke(String method, Object... args) throws Exception {
        boolean entered = tls != null && tls.enter();
        try {
            return invokeSpider(method, args);
        } finally {
            if (entered) tls.leave();
        }
    }

    private JSONObject invokeSpider(String method, Object[] args) throws Exception {
        Object result;
        switch (method) {
            case "homeContent":
                result = call(type.getMethod(method, boolean.class), target, args); break;
            case "homeVideoContent":
                Method recommendations = optional(type, method);
                result = recommendations == null ? "{}" : call(recommendations, target); break;
            case "detailContent":
                result = call(type.getMethod(method, List.class), target, strings((JSONArray) args[0])); break;
            case "categoryContent":
                JSONObject filters = (JSONObject) args[3];
                HashMap<String, String> extend = new HashMap<>();
                for (Iterator<String> keys = filters.keys(); keys.hasNext();) {
                    String key = keys.next();
                    extend.put(key, filters.optString(key));
                }
                result = call(type.getMethod(method, String.class, String.class, boolean.class, HashMap.class),
                        target, args[0], args[1], args[2], extend); break;
            case "searchContent":
                Method paged = optional(type, method, String.class, boolean.class, String.class);
                result = paged == null ? call(type.getMethod(method, String.class, boolean.class), target, args[0], args[1])
                        : call(paged, target, args); break;
            case "playerContent":
                result = call(type.getMethod(method, String.class, String.class, List.class),
                        target, args[0], args[1], strings((JSONArray) args[2])); break;
            case "action":
                result = call(type.getMethod(method, String.class), target, args); break;
            default: throw new IllegalArgumentException("未知爬虫操作");
        }
        if (("action".equals(method) || "homeVideoContent".equals(method))
                && (result == null || result.toString().trim().isEmpty())) return new JSONObject();
        if ("action".equals(method) && !String.valueOf(result).trim().startsWith("{"))
            return new JSONObject().put("toast", String.valueOf(result));
        if (result == null || result.toString().trim().isEmpty())
            throw new EmptyResponse();
        JSONObject value = new JSONObject(String.valueOf(result));
        if ("homeContent".equals(method)) musicPrepared = true;
        return value;
    }

    @Override public Object[] proxy(Map<String, String> query) throws Exception {
        // Proxy requests run on separate threads from playerContent.
        boolean entered = tls != null && tls.enter();
        try {
            return proxyContent(query);
        } finally {
            if (entered) tls.leave();
        }
    }

    private Object[] proxyContent(Map<String, String> query) throws Exception {
        Method method = optional(type, "localProxy", Map.class);
        Object[] response = method == null ? null : (Object[]) call(method, target, query);
        if (response != null) return response;
        method = optional(type, "proxy", Map.class);
        if (method != null && !(target instanceof Spider)) {
            response = (Object[]) call(method, target, query);
            if (response != null) return response;
        }
        Class<?> gateway;
        try { gateway = loader.loadClass("com.github.catvod.spider.Proxy"); }
        catch (ClassNotFoundException absent) { return null; }
        return (Object[]) call(gateway.getMethod("proxy", Map.class), null, query);
    }

    void activate() { server.set(this); }

    public void close() {
        server.clear(this);
        for (String method : new String[]{"close", "destroy"}) {
            try {
                Method cleanup = optional(type, method);
                if (cleanup != null) call(cleanup, target);
            } catch (Exception | LinkageError ignored) { }
        }
        Jars active = owner;
        owner = null;
        if (active != null) active.activeSpiders.decrementAndGet();
    }

    private static Method optional(Class<?> type, String name, Class<?>... args) {
        try { return type.getMethod(name, args); }
        catch (NoSuchMethodException missing) { return null; }
    }

    private static Object call(Method method, Object target, Object... args) throws Exception {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException error) {
            Throwable cause = error.getCause();
            if (cause instanceof LinkageError) throw (LinkageError) cause;
            if (cause instanceof Exception) throw (Exception) cause;
            throw error;
        }
    }

    private static List<String> strings(JSONArray array) {
        List<String> result = new ArrayList<>();
        for (int i = 0; i < array.length(); i++) result.add(array.optString(i));
        return result;
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder();
        for (byte b : bytes) result.append(String.format(java.util.Locale.US, "%02x", b & 255));
        return result.toString();
    }
}
