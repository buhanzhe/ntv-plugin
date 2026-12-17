package xiao.bu.channel.tvbox;

import java.io.IOException;
import java.util.Locale;
import java.util.Iterator;
import org.json.JSONArray;
import org.json.JSONObject;

/** A spider can return an error object instead of throwing a Python exception. */
final class PythonResult {
    private PythonResult() {}

    // Some drama spiders enumerate actual values without a neutral choice.
    // Selecting the first genre AND country AND language AND year can hide all
    // results. Supply an explicit reset option for this filter schema only.
    static void normalizeFilters(JSONObject home) throws org.json.JSONException {
        JSONObject filters = home == null ? null : home.optJSONObject("filters");
        if (filters == null) return;
        for (Iterator<String> keys = filters.keys(); keys.hasNext();) {
            JSONArray fields = filters.optJSONArray(keys.next());
            if (fields == null) continue;
            boolean genre = false, metadata = false;
            for (int i = 0; i < Math.min(20, fields.length()); i++) {
                JSONObject field = fields.optJSONObject(i);
                if (field == null) continue;
                String key = field.optString("key");
                genre |= "class".equals(key);
                metadata |= "year".equals(key) || "area".equals(key) || "lang".equals(key);
            }
            if (!genre || !metadata) continue;
            for (int i = 0; i < Math.min(20, fields.length()); i++) {
                JSONObject field = fields.optJSONObject(i);
                if (field == null || !field.isNull("init")) continue;
                String key = field.optString("key");
                if (!"class".equals(key) && !"area".equals(key)
                        && !"lang".equals(key) && !"year".equals(key)) continue;
                JSONArray values = field.optJSONArray("value");
                JSONObject first = values == null ? null : values.optJSONObject(0);
                if (first == null || first.optString("v").isEmpty()
                        || "全部".equals(first.optString("n")) && !"全部".equals(first.optString("v"))) continue;
                JSONArray options = new JSONArray().put(new JSONObject().put("n", "全部").put("v", ""));
                for (int j = 0; j < values.length(); j++) {
                    JSONObject item = values.optJSONObject(j);
                    if (item != null && !item.optString("v").isEmpty()
                            && !"全部".equals(item.optString("v"))) options.put(item);
                }
                field.put("value", options);
            }
        }
    }

    static void check(String method, JSONObject data) throws IOException {
        if (data == null || data.isNull("error")) return;
        String detail = data.optString("error").trim().toLowerCase(Locale.US);
        if (detail.isEmpty() || "0".equals(detail) || "false".equals(detail)) return;
        JSONArray categories = data.optJSONArray("class"), items = data.optJSONArray("list");
        if ((categories != null && categories.length() > 0) || (items != null && items.length() > 0)) return;
        if ("playerContent".equals(method)) {
            String url = data.optString("url").trim();
            if (!url.isEmpty() && (data.optInt("parse", 0) == 0
                    || url.startsWith("https://") || url.startsWith("http://"))) return;
        }
        // Never expose request headers, query strings or tracebacks from remote code.
        if (detail.contains("pycryptodome") || detail.contains("crypto."))
            throw new IOException("Python 加密组件不可用，请更新 Python 运行时并重启应用");
        if (detail.contains("timeout") || detail.contains("timed out"))
            throw new IOException("Python 站点连接超时，请稍后重试");
        if (detail.contains("connection") || detail.contains("network is unreachable"))
            throw new IOException("Python 站点连接失败，请检查网络或切换分站");
        throw new IOException("Python 站点接口返回错误，请重试或切换分站");
    }
}
