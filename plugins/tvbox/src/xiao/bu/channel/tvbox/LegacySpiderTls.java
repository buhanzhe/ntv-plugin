package xiao.bu.channel.tvbox;

import java.lang.reflect.Constructor;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.SecureRandom;
import java.security.Security;
import javax.net.ssl.*;

/**
 * Some CatVod spiders create a private OkHttpClient rather than using the host
 * transport. On Dalvik only, give those client contexts the host's TLS 1.2
 * implementation. Preserve their own trust managers and hostname checks.
 */
final class LegacySpiderTls {
    private static final ThreadLocal<LegacySpiderTls> ACTIVE = new ThreadLocal<>();
    private static Bridge installed;
    private static int sessions;
    private boolean registered;
    private boolean closed;
    private int calls;
    private final Constructor<? extends SSLSocketFactory> factory;
    private final int sdk;

    private LegacySpiderTls(Constructor<? extends SSLSocketFactory> factory, int sdk) {
        this.factory = factory;
        this.sdk = sdk;
    }

    // Do not replace the transport for a working source. In particular other
    // CatVod clients may rely on platform-specific socket capabilities.
    boolean supports(String api) {
        if ("csp_AllliveGuard".equals(api) || "csp_Alllive".equals(api)
                || "csp_AppgzGuard".equals(api) || "csp_DouDouGuard".equals(api)) return true;
        if (sdk >= 19) return false;
        switch (api) {
            case "csp_HanquanGuard":
            case "csp_HuashuGuard":
            case "csp_NmyswvGuard":
            case "csp_FyGuard":
            case "csp_AiDjGuard":
            case "csp_SixVGuard":
            case "csp_KanqiuGuard":
                return true;
            default:
                return false;
        }
    }

    static LegacySpiderTls forHost(SSLSocketFactory sockets, int sdk) {
        if (sdk >= 21 || sockets == null || !sockets.getClass().getName().startsWith("xiao.bu.tv.")) return null;
        try {
            // Host implementations are obfuscated. Only accept the legacy factory contract.
            Constructor<? extends SSLSocketFactory> ctor = sockets.getClass().getDeclaredConstructor(X509TrustManager.class);
            ctor.setAccessible(true);
            return new LegacySpiderTls(ctor, sdk);
        } catch (Exception | LinkageError unsupported) {
            return null;
        }
    }

    boolean enter() {
        if (ACTIVE.get() != null) return false;
        synchronized (LegacySpiderTls.class) {
            if (closed) return false;
            if (installed == null) {
                try {
                    Bridge provider = new Bridge();
                    if (Security.insertProviderAt(provider, 1) < 0) return false;
                    installed = provider;
                } catch (RuntimeException | LinkageError unsupported) {
                    return false;
                }
            }
            // Android 4.0's Harmony registry iterates the provider list during
            // digest lookups. Do not mutate that list between spider calls.
            if (!registered) {
                sessions++;
                registered = true;
            }
            calls++;
            ACTIVE.set(this);
            return true;
        }
    }

    void leave() {
        if (ACTIVE.get() != this) return;
        ACTIVE.remove();
        synchronized (LegacySpiderTls.class) {
            calls--;
            releaseIfIdle();
        }
    }

    void close() {
        synchronized (LegacySpiderTls.class) {
            closed = true;
            releaseIfIdle();
        }
    }

    private void releaseIfIdle() {
        if (!closed || !registered || calls != 0) return;
        registered = false;
        if (--sessions == 0) {
            if (Security.getProvider(installed.getName()) == installed)
                Security.removeProvider(installed.getName());
            installed = null;
        }
    }

    // Provider order is process-wide. Forward unrelated threads to the exact
    // original service; early Android does not reliably try a second provider.
    private static final class Bridge extends Provider {
        Bridge() {
            super("NtvSpiderTLS", 1.0, "Legacy TVBox client sockets");
            register("TLS");
            register("TLSv1.2");
        }

        private void register(final String algorithm) {
            final Provider platform;
            try { platform = SSLContext.getInstance(algorithm).getProvider(); }
            catch (NoSuchAlgorithmException unsupported) { return; }
            final Service original = platform.getService("SSLContext", algorithm);
            if (original == null) return;
            putService(new Service(this, "SSLContext", algorithm, Context.class.getName(), null, null) {
                @Override public Object newInstance(Object arg) throws NoSuchAlgorithmException {
                    LegacySpiderTls active = ACTIVE.get();
                    if (active == null) return original.newInstance(arg);
                    return new Context(SSLContext.getInstance(algorithm, platform), active);
                }
            });
        }
    }

    private static final class Context extends SSLContextSpi {
        private final SSLContext platform;
        private final LegacySpiderTls transport;
        private SSLSocketFactory sockets;

        Context(SSLContext platform, LegacySpiderTls transport) {
            this.platform = platform;
            this.transport = transport;
        }

        @Override protected void engineInit(KeyManager[] keys, TrustManager[] trust, SecureRandom random)
                throws KeyManagementException {
            platform.init(keys, trust, random);
            sockets = platform.getSocketFactory();
            // Keep default trust, mutual TLS and unusual configurations on the platform.
            if ((keys != null && keys.length > 0) || trust == null || trust.length != 1
                    || !(trust[0] instanceof X509TrustManager)) return;
            try { sockets = transport.factory.newInstance(trust[0]); }
            catch (Exception | LinkageError unsupported) { /* Use the original transport. */ }
        }

        @Override protected SSLSocketFactory engineGetSocketFactory() {
            return sockets == null ? platform.getSocketFactory() : sockets;
        }
        @Override protected SSLServerSocketFactory engineGetServerSocketFactory() { return platform.getServerSocketFactory(); }
        @Override protected SSLEngine engineCreateSSLEngine() { return platform.createSSLEngine(); }
        @Override protected SSLEngine engineCreateSSLEngine(String host, int port) { return platform.createSSLEngine(host, port); }
        @Override protected SSLSessionContext engineGetClientSessionContext() { return platform.getClientSessionContext(); }
        @Override protected SSLSessionContext engineGetServerSessionContext() { return platform.getServerSessionContext(); }
    }
}
