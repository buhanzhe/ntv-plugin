package xiao.bu.channel.tvbox;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;

public final class LocalSpiderProxyTest {
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static String get(String url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setReadTimeout(2000);
        try (InputStream in = connection.getInputStream()) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            for (int count; (count = in.read(buffer)) != -1;) body.write(buffer, 0, count);
            return body.toString("UTF-8");
        } finally {
            connection.disconnect();
        }
    }

    public static void main(String[] args) throws Exception {
        String signed = "do=segment&url=https%3A%2F%2Fcdn.example%2Fp.ts%3Fa%3D%252B%26b%3D1";
        String direct = "https://cdn.example/untouched.ts?signature=a%2Bb";
        String playlist = "#EXTM3U\r\n"
                + "#EXT-X-KEY:METHOD=AES-128,URI=\"proxy://do=key&token=x%2By\"\r\n"
                + "#EXTINF:6,\r\nhttp://127.0.0.1:-1/proxy?" + signed + "\r\n"
                + "#EXTINF:6,\r\n" + direct + "\r\n#EXT-X-ENDLIST\r\n";
        byte[] manifest = playlist.getBytes("UTF-8");

        try (LocalSpiderProxy server = new LocalSpiderProxy()) {
            LocalSpiderProxy.Source source = query -> {
                if ("segment".equals(query.get("do")))
                    return new Object[]{200, "text/plain", query.get("url")};
                return new Object[]{200, "application/vnd.apple.mpegurl", manifest,
                        Collections.singletonMap("Content-Length", manifest.length)};
            };
            server.set(source);
            String session = server.attach("fixture", source);
            for (String address : new String[]{server.url(), session}) {
                String result = get(address + ".m3u8?do=m3u8");
                check(result.contains("\n" + address + "?" + signed + "\n"), "Segment uses the active route");
                check(result.contains("URI=\"" + address + "?do=key&token=x%2By\""), "Key uses the active route");
                check(result.contains("\n" + direct + "\n"), "Direct media signatures are preserved");
                check(result.endsWith("#EXT-X-ENDLIST\n"), "Rewritten response is complete");
                check(get(address + "?" + signed).equals("https://cdn.example/p.ts?a=%2B&b=1"),
                        "Segment callback receives the original query values");
            }
        }
        try (LocalSpiderProxy server = new LocalSpiderProxy()) {
            AtomicInteger calls = new AtomicInteger();
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch proceed = new CountDownLatch(1);
            LocalSpiderProxy.Source slow = arguments -> {
                calls.incrementAndGet();
                entered.countDown();
                check(proceed.await(2, TimeUnit.SECONDS), "test release");
                return new Object[] {200, "application/vnd.apple.mpegurl", new ByteArrayInputStream(manifest)};
            };
            server.set(slow);
            String url = server.url() + ".m3u8?do=m3u8&id=one";
            ExecutorService pair = Executors.newFixedThreadPool(2);
            try {
                Future<String> first = pair.submit(() -> get(url));
                check(entered.await(2, TimeUnit.SECONDS), "first request received");
                Future<String> retry = pair.submit(() -> get(url));
                proceed.countDown();
                check(first.get().equals(retry.get()) && calls.get() == 1, "retry shares a buffered manifest");
                get(url + "2");
                check(calls.get() == 2, "different signed query never shares data");
                server.set(arguments -> new Object[] {200, "text/plain", "error"});
                check("error".equals(get(url + "2")), "switching site invalidates the handoff");
                calls.set(0);
                server.set(arguments -> {
                    calls.incrementAndGet();
                    return new Object[] {200, "text/plain", new ByteArrayInputStream("error".getBytes("UTF-8"))};
                });
                check("error".equals(get(url)) && "error".equals(get(url)) && calls.get() == 2,
                        "invalid manifest is streamed without replay");
            } finally {
                proceed.countDown();
                pair.shutdownNow();
            }
        }
        System.out.println("PASS legacy HLS rewriting, session routing and manifest retries");
    }
}
