package xiao.bu.channel.tvbox;

import java.io.IOException;
import java.util.concurrent.FutureTask;
import java.security.Provider;
import java.security.Security;
import javax.net.ssl.*;
import org.json.JSONArray;
import org.json.JSONObject;
import xiao.bu.tv.TestSocketFactory;

public final class TvBoxCompatibilityTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) throws Exception {
        checkDouDou();
        checkMusic();
        check(compat.java.util.Objects.deepEquals(new int[]{1, 2}, new int[]{1, 2}));
        check(!compat.java.util.Objects.deepEquals(new int[]{1}, new long[]{1}));
        try { compat.java.util.Objects.requireNonNull(null, "missing"); throw new AssertionError(); }
        catch (NullPointerException expected) { check("missing".equals(expected.getMessage())); }
        check(compat.java.nio.charset.StandardCharsets.UTF_8.equals(java.nio.charset.StandardCharsets.UTF_8));
        Exception cause = new Exception();
        check(new compat.java.lang.ReflectiveOperationException(cause).getCause() == cause);
        JSONObject data = new JSONObject("{cate1Info:[{shortName:'PCgame',cate1Id:1}],"
                + "cate2Info:[{cate1Id:1,cate2Id:2,cate2Name:'LOL'},{cate1Id:3,cate2Id:4,cate2Name:'other'}]}");
        JSONArray list = DouyuDirectory.folders(data, "pcgame").getJSONArray("list");
        check(list.length() == 1 && list.getJSONObject(0).getString("vod_id").equals("ntv-douyu:2"));
        try { DouyuDirectory.folders(data, "unknown"); throw new AssertionError(); }
        catch (IOException expected) { }
        data = new JSONObject("{rl:[{rid:123,type:1},{rid:123,type:1},{rid:9,type:2},{rid:'bad',type:1}]}");
        JSONObject page = DouyuDirectory.rooms(data, 3);
        check(page.getInt("pagecount") == 4 && page.getJSONArray("list").length() == 1);
        check("douyu_123".equals(page.getJSONArray("list").getJSONObject(0).getString("vod_id")));
        check(DouyuDirectory.rooms(new JSONObject("{rl:[]}"), 3).getInt("pagecount") == 3);
        JSONObject home = new JSONObject("{filters:{yp:[{key:'cateId',value:[{v:'paidui'},{v:'yiqiwan'}]}]}}");
        JSONObject field = home.getJSONObject("filters").getJSONArray("yp").getJSONObject(0);
        DouyuDirectory.fixVoiceFilter("https://test.invalid/other.js", home);
        check(field.getJSONArray("value").length() == 2 && !field.has("init"));
        DouyuDirectory.fixVoiceFilter("https://test.invalid/斗鱼直播.js?version=2", home);
        check(field.getJSONArray("value").length() == 1 && field.getString("init").equals("yiqiwan"));

        Provider[] before = Security.getProviders();
        TestSocketFactory host = new TestSocketFactory(null);
        check(LegacySpiderTls.forHost(host, 21) == null);
        LegacySpiderTls tls = LegacySpiderTls.forHost(host, 19);
        check(tls.supports("csp_DouDouGuard"));
        check(LegacySpiderTls.forHost(host, 15).supports("csp_DouDouGuard"));
        check(!tls.supports("csp_DouDouGuardOther"));
        check(tls.supports("csp_AllliveGuard") && !tls.supports("csp_HanquanGuard"));
        check(LegacySpiderTls.forHost(host, 15).supports("csp_HanquanGuard"));
        check(!LegacySpiderTls.forHost(host, 15).supports("csp_SsspGuard"));
        check(tls != null && tls.enter());
        try {
            check(!tls.enter());
            X509TrustManager trust = (X509TrustManager) defaultTrust();
            check(((TestSocketFactory) factory(trust)).manager == trust);
            check(!(factory(null) instanceof TestSocketFactory));
            FutureTask<Boolean> worker = new FutureTask<>(() -> {
                if (factory(trust) instanceof TestSocketFactory || !tls.enter()) return false;
                try { return factory(trust) instanceof TestSocketFactory; }
                finally { tls.leave(); }
            });
            new Thread(worker).start();
            check(worker.get() && factory(trust) instanceof TestSocketFactory);
        } finally { tls.leave(); }
        Provider bridge = Security.getProvider("NtvSpiderTLS");
        check(bridge != null && !(factory(defaultTrust()) instanceof TestSocketFactory));
        LegacySpiderTls other = LegacySpiderTls.forHost(host, 15);
        check(other.enter());
        other.leave();
        for (int i = 0; i < 50; i++) {
            check(tls.enter());
            tls.leave();
            check(Security.getProvider("NtvSpiderTLS") == bridge);
        }
        tls.close();
        tls.close();
        check(!tls.enter() && other.enter());
        other.close();
        check(Security.getProvider("NtvSpiderTLS") == bridge);
        other.leave();
        check(java.util.Arrays.equals(before, Security.getProviders()));
        System.out.println("TVBox directory, voice filters, trust and thread isolation passed");
    }

    private static void checkMusic() throws Exception {
        String api = "csp_MusicGuard";
        JSONObject shortcut = new JSONObject("{class:[{type_id:'sou',type_name:'🔍搜索'}],"
                + "list:[{vod_id:'sou9*9',vod_name:'可搜索 歌星/歌名'}]}");
        check(MusicDirectory.missing(api, shortcut));
        check(MusicDirectory.missing("csp_Music", new JSONObject()));
        check(!MusicDirectory.missing("csp_Other", shortcut));
        check(!MusicDirectory.search("csp_Other", "sou"));
        check(!MusicDirectory.missing(api, new JSONObject("{class:[{type_id:'/custom'}]}")));
        JSONObject page = new JSONObject("{page:1,pagecount:2,list:[{vod_id:'/singer/a.html',vod_name:'歌手'}]}");
        check(!MusicDirectory.missing(api, page));
        RecoveredHome first = MusicDirectory.recover((id, filters) -> {
            check("/list/new".equals(id) && filters.length() == 0);
            return page;
        });
        JSONArray categories = first.home.getJSONArray("class");
        check(categories.length() == 8 && "高清MV".equals(categories.getJSONObject(6).getString("type_name")));
        check(MusicDirectory.search(api, categories.getJSONObject(7).getString("type_id")));
        check(new JSONObject(first.encodedPage).getInt("pagecount") == 2);
        RecoveredHome second = MusicDirectory.recover((id, filters) ->
                "/list/new".equals(id) ? shortcut : page);
        check("/singerlist/huayu/girl/index".equals(second.category));
        check(MusicDirectory.recover((id, filters) -> shortcut) == null);
        check(MusicDirectory.recover((id, filters) -> null) == null);
        try {
            MusicDirectory.recover((id, filters) -> { throw new java.io.InterruptedIOException(); });
            throw new AssertionError();
        } catch (java.io.InterruptedIOException expected) { }
    }

    private static void checkDouDou() throws Exception {
        check(DouDouDirectory.supports("csp_DouDouGuard", 15));
        check(DouDouDirectory.supports("csp_DouDouGuard", 19));
        check(!DouDouDirectory.supports("csp_DouDouGuard", 21));
        check(!DouDouDirectory.supports("csp_Douban", 19));
        JSONObject films = new JSONObject("{page:1,pagecount:3,list:[{vod_id:'msearch:电影',vod_name:'电影'}]}");
        RecoveredHome first = DouDouDirectory.recover((id, filters) -> {
            check("hot_gaia".equals(id) && "全部".equals(filters.getString("area"))
                    && "recommend".equals(filters.getString("sort")));
            return films;
        });
        check(first.home.getJSONArray("class").length() == 7);
        check(first.home.getJSONArray("list").getJSONObject(0).getString("vod_id").equals("msearch:电影"));
        check(new JSONObject(first.encodedPage).getInt("pagecount") == 3);
        JSONObject fields = first.home.getJSONObject("filters");
        check(fields.getJSONArray("movie").getJSONObject(2).getString("init").equals("T"));
        check(fields.getJSONArray("tv").getJSONObject(0).getJSONArray("value").length() > 1);
        check(fields.getJSONArray("rank_list_tv").getJSONObject(0).getString("init").equals("tv_real_time_hotest"));
        RecoveredHome second = DouDouDirectory.recover((id, filters) -> {
            if ("hot_gaia".equals(id)) return new JSONObject("{list:[{}]}");
            check("tv_hot".equals(id) && id.equals(filters.optString("type")));
            return films;
        });
        check(second.category.equals("tv_hot") && second.filters.length() == 1);
        check(DouDouDirectory.recover((id, filters) -> null) == null);
        check(DouDouDirectory.recover((id, filters) -> new JSONObject("{list:[]}")) == null);
        check(DouDouDirectory.recover((id, filters) -> { throw new org.json.JSONException("empty"); }) == null);
        try {
            DouDouDirectory.recover((id, filters) -> { throw new java.io.InterruptedIOException(); });
            throw new AssertionError();
        } catch (java.io.InterruptedIOException expected) { }
    }

    private static TrustManager defaultTrust() throws Exception {
        TrustManagerFactory tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tm.init((java.security.KeyStore)null);
        return tm.getTrustManagers()[0];
    }

    private static SSLSocketFactory factory(TrustManager trust) throws Exception {
        SSLContext c = SSLContext.getInstance("TLS");
        c.init(null, trust == null ? null : new TrustManager[]{trust}, null);
        return c.getSocketFactory();
    }
}
