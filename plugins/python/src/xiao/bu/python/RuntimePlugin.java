package xiao.bu.python;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.json.JSONObject;
import xiao.bu.tv.jar.PythonPlugin;

public final class RuntimePlugin implements PythonPlugin {
    private static final long MAX_RUNTIME_BYTES = 96L * 1024 * 1024;

    public void initialize(Context context, File archive) throws Exception {
        File directory = new File(context.getFilesDir(), "python-runtime/" + archive.getName());
        File stamp = new File(directory, ".extracted");
        File lib = new File(directory, "lib");
        boolean immutable = archive.getName().matches("[a-f0-9]{64}\\.jar") && !archive.canWrite();
        if (!immutable || !stamp.isFile() || !new File(lib, "libntvpython.so").isFile()
                || !new File(directory, "ntv_spiders.py").isFile()) extract(archive, directory, stamp);
        String[] libraries = new File(lib, "libpython3.11.so").isFile()
                ? new String[]{"python3.11", "ntvpython"}
                : new String[]{"crypto_python", "ssl_python", "sqlite3_python", "python3.14", "ntvpython"};
        for (String name : libraries) System.load(new File(lib, "lib" + name + ".so").getAbsolutePath());
        start(directory.getCanonicalPath());
        if (immutable) {
            try { stamp.createNewFile(); } catch (IOException ignored) { }
        }
    }

    private static void extract(File archive, File directory, File stamp) throws IOException {
        if (stamp.exists() && !stamp.delete()) throw new IOException("无法刷新 Python 缓存");
        String root = directory.getCanonicalPath();
        long expanded = 0;
        byte[] buffer = new byte[16384];
        try (ZipFile zip = new ZipFile(archive)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory() || !entry.getName().startsWith("runtime/")) continue;
                File target = new File(directory, entry.getName().substring("runtime/".length()));
                String path = target.getCanonicalPath();
                if (!path.startsWith(root + File.separator) || path.equals(root + File.separator + stamp.getName()))
                    throw new IOException("Python 插件条目路径无效");
                long size = entry.getSize();
                if (size < 0L || size > MAX_RUNTIME_BYTES - expanded)
                    throw new IOException("Python 插件解压内容过大");
                expanded += size;
                File parent = target.getParentFile();
                if (!parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory())
                    throw new IOException("无法准备 Python 文件");
                File temp = File.createTempFile("python-", ".tmp", parent);
                try {
                    try (InputStream input = zip.getInputStream(entry); FileOutputStream out = new FileOutputStream(temp)) {
                        long remaining = size;
                        int count;
                        while ((count = input.read(buffer)) != -1) {
                            if (count > remaining) throw new IOException("Python 插件条目长度不符");
                            out.write(buffer, 0, count);
                            remaining -= count;
                        }
                        if (remaining != 0L) throw new IOException("Python 插件条目长度不符");
                    }
                    if (!temp.setReadOnly() || !temp.renameTo(target)) throw new IOException("无法保存 Python 文件");
                } finally {
                    temp.delete();
                }
            }
        }
    }

    public JSONObject invoke(JSONObject request) throws Exception {
        byte[] response = run(request.toString().getBytes("UTF-8"));
        if (response == null || response.length > 8 * 1024 * 1024) throw new IOException("Python 响应无效或过大");
        JSONObject envelope = new JSONObject(new String(response, "UTF-8"));
        if (envelope.has("error")) throw new IOException(envelope.getString("error"));
        return envelope.getJSONObject("result");
    }

    private static native void start(String directory) throws IOException;
    private static native byte[] run(byte[] input) throws IOException;
}
