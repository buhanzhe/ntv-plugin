package xiao.bu.channel.tvbox;

import java.io.InterruptedIOException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The legacy DouDou home request can fail independently of its category API. */
final class DouDouDirectory {
    interface Fetch {
        JSONObject firstPage(String category, JSONObject filters) throws Exception;
    }

    static boolean supports(String api, int sdk) {
        return sdk < 21 && "csp_DouDouGuard".equals(api);
    }

    private static final String[][] SECTIONS = {
        {"hot_gaia", "热播电影", "sort", "recommend", "area", "全部"},
        {"tv_hot", "热播剧集", "type", "tv_hot"},
        {"show_hot", "热播综艺", "type", "show_hot"},
        {"movie", "电影筛选", "类型", "", "地区", "", "sort", "T", "年代", ""},
        {"tv", "电视筛选", "类型", "", "电视剧形式", "", "综艺形式", "", "地区", "", "sort", "T", "年代", "", "平台", ""},
        {"rank_list_movie", "电影榜单", "榜单", "movie_real_time_hotest"},
        {"rank_list_tv", "电视剧榜单", "榜单", "tv_real_time_hotest"}
    };

    static final class Result {
        final JSONObject home, filters;
        final String category, encodedPage;

        Result(JSONObject home, String category, JSONObject filters, JSONObject page) {
            this.home = home;
            this.category = category;
            this.filters = filters;
            this.encodedPage = BoxDataCache.encode(page);
        }
    }

    static Result recover(Fetch fetch) throws Exception {
        // Never manufacture a successful home when the spider itself is offline.
        for (int i = 0; i < 2; i++) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("片单加载已取消");
            String[] section = SECTIONS[i];
            JSONObject params = new JSONObject();
            for (int j = 2; j < section.length; j += 2) params.put(section[j], section[j + 1]);
            JSONObject page;
            try {
                page = fetch.firstPage(section[0], params);
            } catch (JSONException invalid) {
                continue;
            }
            JSONArray items = page == null ? null : page.optJSONArray("list");
            if (!hasItems(items)) continue;
            JSONArray categories = new JSONArray();
            JSONObject filters = new JSONObject();
            for (String[] row : SECTIONS) {
                categories.put(new JSONObject().put("type_id", row[0]).put("type_name", row[1]));
                JSONArray fields = new JSONArray();
                for (int j = 2; j < row.length; j += 2) {
                    fields.put(field(row[0], row[j], row[j + 1]));
                }
                filters.put(row[0], fields);
            }
            JSONObject home = new JSONObject().put("class", categories).put("filters", filters).put("list", items);
            return new Result(home, section[0], params, page);
        }
        return null;
    }

    private static JSONObject field(String section, String key, String initial) throws JSONException {
        JSONObject field = new JSONObject().put("key", key).put("init", initial);
        switch (key) {
            case "sort":
                field.put("name", "排序");
                JSONArray sort = new JSONArray();
                if ("hot_gaia".equals(section)) {
                    sort.put(option("推荐", "recommend")).put(option("最新", "time"));
                } else {
                    sort.put(option("热度", "T")).put(option("评分", "S"));
                }
                return field.put("value", sort);
            case "area":
                return field.put("name", "地区").put("value", choices(initial, "华语", "欧美", "韩国", "日本"));
            case "类型":
                return field.put("value", choices(initial, "剧情", "喜剧", "爱情", "动作", "悬疑", "科幻", "动画", "纪录片"));
            case "地区":
                return field.put("value", choices(initial, "中国大陆", "中国香港", "中国台湾", "美国", "日本", "韩国", "英国", "法国"));
            default:
                return field;
        }
    }

    private static JSONArray choices(String initial, String... options) throws JSONException {
        JSONArray values = new JSONArray().put(option("全部", initial));
        for (String value : options) values.put(option(value, value));
        return values;
    }

    private static JSONObject option(String name, String value) throws JSONException {
        return new JSONObject().put("n", name).put("v", value);
    }

    static boolean hasItems(JSONArray items) {
        for (int i = 0; items != null && i < Math.min(160, items.length()); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null && !item.optString("vod_name").trim().isEmpty()) return true;
        }
        return false;
    }
}
