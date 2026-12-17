package xiao.bu.tv;

import java.net.*;
import javax.net.ssl.*;

public final class TestSocketFactory extends SSLSocketFactory {
    public final X509TrustManager manager;
    public TestSocketFactory(X509TrustManager manager) { this.manager = manager; }
    public String[] getDefaultCipherSuites() { return new String[0]; }
    public String[] getSupportedCipherSuites() { return new String[0]; }
    public Socket createSocket(Socket s, String h, int p, boolean close) { throw new AssertionError(); }
    public Socket createSocket(String h, int p) { throw new AssertionError(); }
    public Socket createSocket(InetAddress h, int p) { throw new AssertionError(); }
    public Socket createSocket(InetAddress h, int p, InetAddress l, int n) { throw new AssertionError(); }
    public Socket createSocket(String h, int p, InetAddress l, int n) { throw new AssertionError(); }
}
