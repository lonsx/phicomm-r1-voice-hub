package com.r1.hub.ui;

import java.util.HashMap;
import java.util.Map;

/**
 * WebUI \u9759\u6001\u8d44\u6e90\u5165\u53e3\uff08\u81ea\u52a8\u751f\u6210\uff0c\u52ff\u624b\u6539\uff09\u3002
 *
 * <p>\u751f\u6210\u5668\uff1aechohub/tools/gen_webassets.py
 * <p>\u6e90\u76ee\u5f55\uff1aechohub/src/main/assets/webui/
 *
 * <p>\u4e3a\u4ec0\u4e48\u4e0d\u653e APK \u7684 assets\uff1aJanus \u53ea\u8ba9 dex \u7ed5\u8fc7 v1 \u7b7e\u540d\u6821\u9a8c\uff0c
 * assets \u4ecd\u53d7\u4fdd\u62a4\uff0c\u6539\u52a8\u4f1a\u5bfc\u81f4\u7b7e\u540d\u4e0d\u7b26\u3002\u7f16\u8fdb dex \u662f\u552f\u4e00\u7a33\u59a5\u505a\u6cd5\u3002
 *
 * <p>\u4e3a\u4ec0\u4e48\u5185\u5bb9\u5206\u6563\u5728 WebResXxx \u91cc\uff1a\u5355\u4e2a\u7c7b\u7684\u5e38\u91cf\u6c60\u88c5\u4e0d\u4e0b\u6574\u4efd app.js\u3002
 */
public final class WebAssets {

    private WebAssets() { }

    private static final Map<String, String> MIME = new HashMap<String, String>();

    static {
        MIME.put("/index.html", "text/html; charset=utf-8");
        MIME.put("/app.js", "application/javascript; charset=utf-8");
        MIME.put("/app.css", "text/css; charset=utf-8");
        MIME.put("/ui.json", "application/json; charset=utf-8");
    }

    /** path -> content; null if absent */
    public static String content(String path) {
        if (path == null) return null;
        if (!path.startsWith("/")) path = "/" + path;
        if ("/index.html".equals(path)) return WebResIndex.TEXT;
        if ("/app.js".equals(path)) return WebResJs.text();
        if ("/app.css".equals(path)) return WebResCss.text();
        if ("/ui.json".equals(path)) return WebResUijson.TEXT;
        return null;
    }

    /** path -> MIME (with charset) */
    public static String mime(String path) {
        if (path == null) return "application/octet-stream";
        if (!path.startsWith("/")) path = "/" + path;
        String m = MIME.get(path);
        return m == null ? "application/octet-stream" : m;
    }

    /** all paths, for StaticUi registration */
    public static String[] paths() {
        return new String[] { "/index.html", "/app.js", "/app.css", "/ui.json" };
    }
}
