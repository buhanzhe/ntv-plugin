package xiao.bu.channel.tvbox;

import java.io.IOException;
import java.util.HashSet;
import org.json.JSONArray;
import org.json.JSONObject;

/** Public Douyu catalogue for Alllive versions that return an empty directory. */
final class DouyuDirectory {
    static final String FOLDER = "ntv-douyu:";

    static boolean supports(String api) {
        return "csp_AllliveGuard".equals(api) || "csp_Alllive".equals(api);
    }

    // The old drpy rule lists the retired "paidui" first even though its own
    // filter_def selects "yiqiwan". Keep the visible selection and request in sync.
    static void fixVoiceFilter(String script, JSONObject home) throws Exception {
        String path = script.split("[?#]", 2)[0];
        if (!path.endsWith("/斗鱼直播.js") && !path.endsWith("/%E6%96%97%E9%B1%BC%E7%9B%B4%E6%92%AD.js")) return;
        JSONObject filters = home.optJSONObject("filters");
        JSONArray fields = filters == null ? null : filters.optJSONArray("yp");
        for (int i = 0; fields != null && i < fields.length(); i++) {
            JSONObject field = fields.optJSONObject(i);
            if (field == null || !"cateId".equals(field.optString("key"))) continue;
            JSONArray options = field.optJSONArray("value"), kept = new JSONArray();
            boolean hasDefault = false;
            for (int j = 0; options != null && j < options.length(); j++) {
                JSONObject option = options.optJSONObject(j);
                if (option == null || "paidui".equals(option.optString("v"))) continue;
                kept.put(option);
                if ("yiqiwan".equals(option.optString("v"))) hasDefault = true;
            }
            if (!hasDefault || kept.length() == options.length()) continue;
            field.put("value", kept);
            if (field.optString("init").isEmpty() || "paidui".equals(field.optString("init")))
                field.put("init", "yiqiwan");
        }
    }

    static JSONObject load(BoxHttp http, String category, int page, JSONObject filters) throws Exception {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if ("douyu".equals(category)) {
            String type = filters == null ? "PCgame" : filters.optString("type", "PCgame");
            return folders(get(http, "https://m.douyu.com/api/cate/list"), type);
        }
        String id = category.substring(FOLDER.length());
        if (!id.matches("[1-9][0-9]{0,8}") || page < 1) throw new IOException("斗鱼分区无效");
        return rooms(get(http, "https://www.douyu.com/gapi/rknc/directory/mixListV1/2_" + id + "/" + page), page);
    }

    private static JSONObject get(BoxHttp http, String url) throws Exception {
        JSONObject reply = new JSONObject(http.text(url, 1024 * 1024));
        if (reply.optInt("code", -1) != 0 || reply.optJSONObject("data") == null)
            throw new IOException("斗鱼暂未返回直播目录");
        return reply.getJSONObject("data");
    }

    static JSONObject folders(JSONObject data, String type) throws Exception {
        JSONArray groups = data.getJSONArray("cate1Info");
        int id = -1;
        for (int i = 0; i < groups.length(); i++) {
            JSONObject group = groups.optJSONObject(i);
            if (group != null && type.equalsIgnoreCase(group.optString("shortName"))) {
                id = group.optInt("cate1Id", -1);
                break;
            }
        }
        if (id < 1) throw new IOException("斗鱼分类已变化，请切换筛选条件");
        JSONArray entries = data.getJSONArray("cate2Info"), list = new JSONArray();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null || item.optInt("cate1Id") != id || item.optInt("cate2Id") < 1
                    || item.optString("cate2Name").isEmpty()) continue;
            list.put(new JSONObject().put("vod_id", FOLDER + item.getInt("cate2Id"))
                    .put("vod_tag", "folder").put("vod_name", item.getString("cate2Name"))
                    .put("vod_pic", item.optString("pic")));
        }
        if (list.length() == 0) throw new IOException("斗鱼当前分类暂无分区");
        return new JSONObject().put("list", list).put("page", 1).put("pagecount", 1);
    }

    static JSONObject rooms(JSONObject data, int page) throws Exception {
        JSONArray entries = data.getJSONArray("rl"), list = new JSONArray();
        HashSet<String> seen = new HashSet<>();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null || item.optInt("type") != 1) continue;
            String id = item.optString("rid");
            if (!id.matches("[1-9][0-9]{0,15}") || !seen.add(id)) continue;
            list.put(new JSONObject().put("vod_id", "douyu_" + id)
                    .put("vod_name", item.optString("rn", id)).put("vod_pic", item.optString("rs16"))
                    .put("vod_remarks", item.optString("nn")));
        }
        return new JSONObject().put("list", list).put("page", page)
                .put("pagecount", list.length() == 0 ? page : page + 1);
    }
}
