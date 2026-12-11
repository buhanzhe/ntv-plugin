package com.github.catvod.spider;

import android.content.Context;
import com.github.catvod.crawler.Spider;
import java.util.concurrent.atomic.AtomicInteger;

/** Local responses for checking homepage recovery with the real Android plugin. */
public final class HomeFallbackFixture extends Spider {
    private static final AtomicInteger retries = new AtomicInteger();
    private String mode;

    @Override public void init(Context context, String extend) { mode = extend; }

    @Override public String homeContent(boolean filter) {
        if ("retry".equals(mode) && retries.incrementAndGet() > 1) {
            return "{\"list\":[{\"vod_id\":\"2\",\"vod_name\":\"重试成功样本\"}]}";
        }
        if ("malformed".equals(mode)) return "<html>Unavailable</html>";
        return "";
    }

    @Override public String homeVideoContent() {
        if ("recover".equals(mode) || "malformed".equals(mode)) {
            return "{\"list\":[{\"vod_id\":\"1\",\"vod_name\":\"推荐恢复样本\"}]}";
        }
        return "{\"list\":[]}";
    }
}
