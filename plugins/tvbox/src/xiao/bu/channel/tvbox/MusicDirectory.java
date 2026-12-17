package xiao.bu.channel.tvbox;

import java.io.InterruptedIOException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** MusicGuard can return just the local "sou" shortcut when its home request fails. */
final class MusicDirectory {
    private static final String[][] SECTIONS = {
        {"/list/new", "New新歌榜"},
        {"/list/top", "TOP榜单"},
        {"/singerlist/huayu/girl/index", "原创歌手"},
        {"/playlists/index", "音乐歌单"},
        {"/radiolists/qinggan", "主播电台"},
        {"/albumlist/index", "新碟上架"},
        {"/mvlist/index/index/new", "高清MV"},
        {"sou", "🔍搜索"}
    };

    static boolean search(String api, String id) {
        return "sou".equals(id) && MusicSearch.supports(api);
    }

    static boolean missing(String api, JSONObject home) {
        if (!MusicSearch.supports(api)) return false;
        JSONArray categories = home.optJSONArray("class");
        for (int i = 0; categories != null && i < categories.length(); i++) {
            JSONObject row = categories.optJSONObject(i);
            String id = row == null ? "" : row.optString("type_id").trim();
            if (!id.isEmpty() && !search(api, id)) return false;
        }
        return !hasMusic(home.optJSONArray("list"));
    }

    private static boolean hasMusic(JSONArray items) {
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || item.optString("vod_name").trim().isEmpty()) continue;
            String id = item.optString("vod_id").trim();
            if (!id.isEmpty() && !"sou".equals(id) && !id.startsWith("sou9*")) return true;
        }
        return false;
    }

    static RecoveredHome recover(RecoveredHome.Fetch fetch) throws Exception {
        // Try two different endpoints at most, on the already initialized spider.
        for (int index : new int[]{0, 2}) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("音乐分类加载已取消");
            String id = SECTIONS[index][0];
            JSONObject filters = new JSONObject();
            JSONObject page;
            try {
                page = fetch.firstPage(id, filters);
            } catch (JSONException invalid) {
                continue;
            }
            JSONArray items = page == null ? null : page.optJSONArray("list");
            if (!hasMusic(items)) continue;
            JSONArray categories = new JSONArray();
            for (String[] section : SECTIONS) {
                categories.put(new JSONObject().put("type_id", section[0]).put("type_name", section[1]));
            }
            JSONObject home = new JSONObject().put("class", categories).put("list", items);
            return new RecoveredHome(home, id, filters, page);
        }
        return null;
    }
}
