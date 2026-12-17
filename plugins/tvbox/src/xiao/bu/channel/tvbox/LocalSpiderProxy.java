package xiao.bu.channel.tvbox;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import okhttp3.HttpUrl;

final class LocalSpiderProxy implements Closeable {
    interface Source { Object[] proxy(Map<String, String> arguments) throws Exception; }

    private static final Pattern LEGACY_PROXY = Pattern.compile(
            "(?i)http://(?:127\\.0\\.0\\.1|localhost)(?::(?:-1|[0-9]+))?/proxy(?:\\?([^#]*))?(?:#.*)?");
    private static final Pattern PLAYLIST_URI = Pattern.compile("([:,]\\s*URI=\")([^\"]*)(\")");
    private static final String HLS_HEADER = "#EXTM3U";

    private final ServerSocket listener = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
    private final String route = "/proxy/" + UUID.randomUUID();
    private final Set<Socket> clients = Collections.synchronizedSet(new HashSet<>());
    private final Map<String, Source> sessions = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(2, 4, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(2));
    private volatile Source spider;
    private PlaylistRequest playlistRequest;

    // The host can time out before a Java spider has finished assembling its first
    // HLS manifest. Share that work with a retry, never with another site or URL.
    private static final class PlaylistRequest {
        final Source owner;
        final HttpUrl url;
        final CountDownLatch done = new CountDownLatch(1);
        final long started = System.nanoTime();
        volatile long completed;
        Object[] replay;

        PlaylistRequest(Source owner, HttpUrl url) {
            this.owner = owner;
            this.url = url;
        }

        boolean matches(Source source, HttpUrl address) {
            long end = completed;
            long age = System.nanoTime() - (end == 0 ? started : end);
            return owner == source && url.equals(address)
                    && age < TimeUnit.MILLISECONDS.toNanos(end == 0 ? 24000 : 1500);
        }
    }

    LocalSpiderProxy() throws IOException {
        new Thread(this::listen, "tvbox-proxy").start();
    }

    String url() { return address(route); }
    private String address(String path) { return "http://127.0.0.1:" + listener.getLocalPort() + path; }

    boolean isJavaPlaylist(HttpUrl url) {
        return "127.0.0.1".equals(url.host()) && url.port() == listener.getLocalPort()
                && route.equals(routePath(url.encodedPath())) && requestsPlaylist(url);
    }

    static String legacyQuery(String url) {
        if (url.startsWith("proxy://")) return url.substring("proxy://".length());
        Matcher address = LEGACY_PROXY.matcher(url);
        if (!address.matches()) return null;
        String query = address.group(1);
        return query == null ? "" : query;
    }

    static String withQuery(String address, String query) {
        return query.isEmpty() ? address : address + "?" + query;
    }

    static boolean requestsPlaylist(HttpUrl url) {
        return url.encodedPath().toLowerCase(Locale.US).endsWith(".m3u8")
                || "m3u8".equalsIgnoreCase(url.queryParameter("do"))
                || "m3u8".equalsIgnoreCase(url.queryParameter("type"));
    }

    synchronized void set(Source source) {
        playlistRequest = null;
        spider = source;
    }

    synchronized void clear(Source source) {
        if (spider == source) set(null);
    }

    synchronized String attach(String session, Source source) throws IOException {
        if (listener.isClosed()) throw new IOException("播放代理已关闭");
        sessions.put(route + "/" + session, source);
        return url() + "/" + session;
    }

    void detach(String session) { sessions.remove(route + "/" + session); }

    private void listen() {
        while (!listener.isClosed()) {
            try {
                Socket socket = listener.accept();
                clients.add(socket);
                try { worker.execute(() -> handle(socket)); }
                catch (RejectedExecutionException busy) { remove(socket); }
            } catch (IOException closed) { break; }
        }
    }

    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(8000);
            InputStream input = new BufferedInputStream(socket.getInputStream());
            String[] line = line(input).split(" ", 3);
            if (line.length < 2 || !line[1].startsWith("/") || !("GET".equals(line[0]) || "HEAD".equals(line[0]))) return;
            OutputStream output = socket.getOutputStream();
            HttpUrl url = HttpUrl.parse("http://127.0.0.1" + line[1]);
            String path = url == null ? "" : routePath(url.encodedPath());
            Source source = route.equals(path) ? spider : sessions.get(path);
            if (source == null) {
                response(output, 404, "text/plain", null, null, false);
                return;
            }
            Map<String, String> arguments = new HashMap<>();
            for (String name : url.queryParameterNames()) arguments.put(name, url.queryParameter(name));
            for (int i = 0; i < 64; i++) {
                String header = line(input);
                if (header.isEmpty()) break;
                int colon = header.indexOf(':');
                if (colon <= 0) continue;
                String key = header.substring(0, colon).toLowerCase(Locale.US);
                if ("range".equals(key) || "if-range".equals(key))
                    arguments.put(key, header.substring(colon + 1).trim());
            }
            Object[] result;
            try {
                boolean manifest = route.equals(path) && "GET".equals(line[0]) && requestsPlaylist(url)
                        && !arguments.containsKey("range") && !arguments.containsKey("if-range");
                result = manifest ? playlist(source, url, arguments) : source.proxy(arguments);
            }
            catch (Exception | LinkageError error) {
                response(output, 502, "text/plain", null, null, false);
                return;
            }
            if (result == null || result.length < 3 || !(result[0] instanceof Number)) {
                response(output, 404, "text/plain", null, null, false);
                return;
            }
            Object content = result[2];
            int code = ((Number) result[0]).intValue();
            InputStream stream = content instanceof InputStream ? (InputStream) content
                    : content instanceof byte[] ? new ByteArrayInputStream((byte[]) content)
                    : content instanceof String ? new ByteArrayInputStream(((String) content).getBytes("UTF-8")) : null;
            String mime = String.valueOf(result[1]);
            Object headers = result.length > 3 ? result[3] : null;
            String playlistProxy = code == 200 && (mime.toLowerCase(Locale.US).contains("mpegurl")
                    || requestsPlaylist(url)) ? address(path) : null;
            response(output, code, mime, stream, headers, "GET".equals(line[0]), playlistProxy);
        } catch (IOException | RuntimeException ignored) {
        } finally { remove(socket); }
    }

    private Object[] playlist(Source source, HttpUrl url, Map<String, String> arguments) throws Exception {
        PlaylistRequest request;
        boolean first;
        synchronized (this) {
            first = playlistRequest == null || !playlistRequest.matches(source, url);
            if (first) playlistRequest = new PlaylistRequest(source, url);
            request = playlistRequest;
        }
        if (!first) {
            if (!request.done.await(8, TimeUnit.SECONDS)) throw new IOException("播放清单仍在加载");
            if (request.replay != null) return request.replay;
            // An arbitrary stream belongs to the original client, so do not read it twice.
            return source.proxy(arguments);
        }
        try {
            Object[] response = source.proxy(arguments);
            request.replay = bufferedPlaylist(response);
            return request.replay == null ? response : request.replay;
        } finally {
            request.completed = System.nanoTime();
            request.done.countDown();
            synchronized (this) {
                if (playlistRequest == request && request.replay == null) playlistRequest = null;
            }
        }
    }

    private static Object[] bufferedPlaylist(Object[] response) throws IOException {
        if (response == null || response.length < 3 || !Integer.valueOf(200).equals(response[0])) return null;
        // Only replay already buffered, small manifests. Segments and arbitrary streams
        // remain on the normal streaming path, without reading them into memory.
        Object body = response[2];
        int limit = 256 * 1024;
        byte[] bytes;
        if (body instanceof byte[]) {
            bytes = (byte[]) body;
            if (bytes.length > limit) return null;
        } else if (body instanceof ByteArrayInputStream) {
            ByteArrayInputStream stream = (ByteArrayInputStream) body;
            int length = stream.available();
            if (length <= 0 || length > limit) return null;
            bytes = new byte[length];
            stream.mark(length);
            int count = stream.read(bytes, 0, length);
            stream.reset();
            if (count != length) return null;
        } else return null;
        if (!isPlaylist(new BufferedInputStream(new ByteArrayInputStream(bytes), 32))) return null;
        if (body instanceof ByteArrayInputStream) ((ByteArrayInputStream) body).close();
        Object[] copy = response.clone();
        copy[2] = bytes;
        return copy;
    }

    private static String routePath(String path) {
        int dot = path.lastIndexOf('.');
        if (dot >= 0 && path.substring(dot + 1).matches("[a-z0-9]{1,6}")) {
            path = path.substring(0, dot);
        }
        return path;
    }

    private static void response(OutputStream out, int code, String mime, InputStream stream, Object headers,
                                 boolean sendBody) throws IOException {
        response(out, code, mime, stream, headers, sendBody, null);
    }

    private static void response(OutputStream out, int code, String mime, InputStream stream, Object headers,
                                 boolean sendBody, String playlistProxy) throws IOException {
        try (InputStream body = stream) {
            BufferedInputStream playlist = sendBody && body != null && playlistProxy != null
                    ? new BufferedInputStream(body) : null;
            boolean rewrite = playlist != null && isPlaylist(playlist);
            if (code < 200 || code > 599) code = 502;
            StringBuilder response = new StringBuilder("HTTP/1.1 ").append(code).append(" Response\r\nConnection: close\r\n");
            if (safe(mime)) response.append("Content-Type: ").append(mime).append("\r\n");
            if (headers instanceof Map) for (Map.Entry<?, ?> header : ((Map<?, ?>) headers).entrySet()) {
                String key = String.valueOf(header.getKey()), value = String.valueOf(header.getValue());
                if (rewrite && key.matches("(?i)content-length|content-range|accept-ranges|content-encoding")) continue;
                if (key.matches("(?i)content-length|content-range|accept-ranges|content-encoding|location|cache-control") && safe(value))
                    response.append(key).append(": ").append(value).append("\r\n");
            }
            out.write(response.append("\r\n").toString().getBytes("UTF-8"));
            if (rewrite) {
                writePlaylist(playlist, out, playlistProxy);
            } else if (sendBody && body != null) {
                InputStream input = playlist == null ? body : playlist;
                byte[] buffer = new byte[32768];
                for (int n; (n = input.read(buffer)) != -1;) out.write(buffer, 0, n);
            }
            out.flush();
        }
    }

    private static boolean isPlaylist(BufferedInputStream input) throws IOException {
        input.mark(3 + HLS_HEADER.length());
        try {
            int first = input.read();
            if (first == 0xef && input.read() == 0xbb && input.read() == 0xbf) first = input.read();
            if (first != HLS_HEADER.charAt(0)) return false;
            for (int i = 1; i < HLS_HEADER.length(); i++) {
                if (input.read() != HLS_HEADER.charAt(i)) return false;
            }
            return true;
        } finally {
            input.reset();
        }
    }

    private static void writePlaylist(InputStream input, OutputStream output, String proxy) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(input, "UTF-8"));
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(output, "UTF-8"));
        for (String line; (line = reader.readLine()) != null;) {
            String address = line.trim();
            if (!address.startsWith("#")) {
                String query = legacyQuery(address);
                if (query != null) line = withQuery(proxy, query);
            } else if (line.startsWith("#EXT-X-") && line.contains("URI=")) {
                Matcher attributes = PLAYLIST_URI.matcher(line);
                StringBuffer rewritten = new StringBuffer();
                while (attributes.find()) {
                    String query = legacyQuery(attributes.group(2));
                    if (query == null) continue;
                    String value = attributes.group(1) + withQuery(proxy, query) + attributes.group(3);
                    attributes.appendReplacement(rewritten, Matcher.quoteReplacement(value));
                }
                line = attributes.appendTail(rewritten).toString();
            }
            writer.write(line);
            writer.write('\n');
        }
        writer.flush();
    }

    private static boolean safe(String value) { return value.indexOf('\r') < 0 && value.indexOf('\n') < 0; }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        for (int next; (next = in.read()) != -1 && next != '\n';) {
            if (result.size() >= 16384) throw new IOException("HTTP line too long");
            if (next != '\r') result.write(next);
        }
        return result.toString("UTF-8");
    }

    private void remove(Socket socket) {
        clients.remove(socket);
        try { socket.close(); } catch (IOException ignored) { }
    }

    boolean idle() { return worker.getActiveCount() == 0; }

    public synchronized void close() {
        playlistRequest = null;
        spider = null;
        sessions.clear();
        try { listener.close(); } catch (IOException ignored) { }
        worker.shutdownNow();
        synchronized (clients) {
            for (Socket socket : clients) try { socket.close(); } catch (IOException ignored) { }
            clients.clear();
        }
    }
}
