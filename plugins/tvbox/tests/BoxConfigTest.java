package xiao.bu.channel.tvbox;

import java.io.IOException;
import java.util.Base64;
import org.json.JSONArray;
import org.json.JSONObject;

public final class BoxConfigTest {
    // OpenSSL AES-128-CBC vectors with the public fixture IV 1234567890123000.
    // The key ab2AZ includes the delimiter's hex digits at an odd offset.
    private static final String ENCRYPTED_SITES =
            "2423616232415a2324722a5add41a0ea09db2e33ccfa101be4f7ec2d85668d5f6b410c0fb895d99a33208fbfde1585f745554a045febb60e3e59db47097cb20d5ad14ba71c23a847e506da2eae70fe28983c96172f041fc05531323334353637383930313233";
    private static final String ENCRYPTED_REPOSITORIES =
            "242373616d706c652324264ca5ad22a671aab85e0b88b1b600176670e8f5617666271b3559d45a16bd80f96a6219bf00536773ae546748ca9d2931323334353637383930313233";

    private static JSONObject decode(String text) throws Exception {
        return BoxConfig.decode(text.getBytes("UTF-8"));
    }

    private static String wrap(String text) throws Exception {
        return "binary\u0000AA11BB22**" + Base64.getMimeEncoder().encodeToString(text.getBytes("UTF-8"));
    }

    private static void reject(String text) throws Exception {
        try {
            decode(text);
            throw new AssertionError("Invalid format was accepted");
        } catch (IOException expected) {
            // The decoder should reject malformed envelopes before attempting AES.
        }
    }

    public static void main(String[] args) throws Exception {
        JSONObject missing = new JSONObject().put("class", new JSONArray())
                .put("error", "缺少 pycryptodome https://invalid.example/?token=secret");
        try {
            PythonResult.check("homeContent", missing);
            throw new AssertionError("Missing Python dependency reported as an empty home");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("加密组件") || expected.getMessage().contains("secret"))
                throw new AssertionError("Expected a safe dependency hint");
        }
        PythonResult.check("homeContent", missing.put("class", new JSONArray().put("电影")));
        PythonResult.check("categoryContent", new JSONObject().put("error", false));
        PythonResult.check("playerContent", new JSONObject().put("error", "warning")
                .put("url", "https://example.test/m3u8/123?auth_key=test").put("parse", 0));
        JSONArray fields = new JSONArray();
        for (String k : new String[]{"class", "year", "lang", "area", "order"}) {
            fields.put(new JSONObject().put("key", k).put("value",
                    new JSONArray().put(new JSONObject().put("v", "first"))));
        }
        fields.getJSONObject(3).put("init", "first");
        JSONObject home = new JSONObject().put("filters", new JSONObject().put("20", fields));
        PythonResult.normalizeFilters(home);
        PythonResult.normalizeFilters(home);
        for (int i = 0; i < fields.length(); i++) {
            JSONArray options = fields.getJSONObject(i).getJSONArray("value");
            if (options.length() != (i < 3 ? 2 : 1)
                    || !options.getJSONObject(0).getString("v").equals(i < 3 ? "" : "first"))
                throw new AssertionError("Unexpected default for filter " + i);
        }
        if (decode("\ufeff { \"sites\": [] }").getJSONArray("sites").length() != 0)
            throw new AssertionError("Plain JSON with UTF-8 BOM");
        if (!decode(wrap("{\"sites\":[{\"key\":\"cms\"}]}"))
                .getJSONArray("sites").getJSONObject(0).getString("key").equals("cms"))
            throw new AssertionError("Base64 envelope");
        String sites = ENCRYPTED_SITES.substring(0, 50) + "\n " + ENCRYPTED_SITES.substring(50);
        if (!decode(sites).getJSONArray("sites").getJSONObject(0).getString("name").equals("配置样本"))
            throw new AssertionError("Encrypted site configuration");
        if (!decode(wrap(ENCRYPTED_REPOSITORIES)).getJSONArray("urls").getJSONObject(0)
                .getString("url").equals("./child.json"))
            throw new AssertionError("Encrypted repository envelope");
        org.json.JSONArray python = decode("\ufeff# 编目\r\n"
                + "py_hongguo|红果[py]|type: 3|api: https://example.test/hongguo.py\r\n"
                + "片库|粤语 | 电影|type: 3|api: ./含 空格.PY?version=2#source\n"
                + "invalid|示例|type: 3|api: ./crawler.js\n").getJSONArray("sites");
        if (python.length() != 2 || python.getJSONObject(0).getInt("type") != 3
                || !python.getJSONObject(1).getString("name").equals("粤语 | 电影")
                || !python.getJSONObject(1).getString("api").equals("./含 空格.PY?version=2#source"))
            throw new AssertionError("Python text source list");
        reject("<html>not a config</html>");
        reject("242");
        reject("2423zz");
        reject("242361622324");
        System.out.println("PASS plain JSON, Base64, AES sites and repositories, and malformed headers");
    }
}
