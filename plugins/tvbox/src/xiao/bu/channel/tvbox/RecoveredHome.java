package xiao.bu.channel.tvbox;

import org.json.JSONObject;

/** Reuse the verified first category page when the user opens its tab. */
final class RecoveredHome {
    interface Fetch {
        JSONObject firstPage(String category, JSONObject filters) throws Exception;
    }

    final JSONObject home, filters;
    final String category, encodedPage;

    RecoveredHome(JSONObject home, String category, JSONObject filters, JSONObject page) {
        this.home = home;
        this.category = category;
        this.filters = filters;
        this.encodedPage = BoxDataCache.encode(page);
    }
}
