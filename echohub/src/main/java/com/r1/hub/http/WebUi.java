package com.r1.hub.http;

import com.r1.hub.Hub;
import com.r1.hub.J;
import com.r1.hub.ui.WebAssets;
import com.r1.hub.L;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;

/**
 * WebUI 静态资源。
 *
 * 资源在 APK 的 assets/webui/ 下，启动时一次性读进内存。
 * 为什么不每次读 assets：assets 是压缩的 zip 条目，每次 open 都要解压，
 * 老设备上单次 20~40ms，首屏会明显卡。
 *
 * 设计约束（见 docs/WebUI规范.md）：
 *   - 总体积 ≤ 120KB
 *   - 只有 4 个文件：index.html / app.js / app.css / ui.json
 */
public final class WebUi {

    public static final class Asset {
        public final String path;
        public final String contentType;
        public final byte[] data;
        public final String etag;

        Asset(String path, String contentType, byte[] data) {
            this.path = path;
            this.contentType = contentType;
            this.data = data;
            this.etag = shortHash(data);
        }
    }

    private final Map<String, Asset> assets = new HashMap<String, Asset>();
    private JSONObject uiJson = J.obj();
    /** ui.json 原文，直接回吐可保证字节级一致 */
    private String uiJsonText = null;
    private boolean loaded = false;

    /**
     * 从 dex 里的字符串常量加载（**这是默认路径**）。
     *
     * 为什么不用 APK 的 assets：Janus 只让 dex 绕过 v1 签名校验，
     * assets 仍受签名保护，改 assets 会导致签名不符。
     * 4 个文件约 42KB，编进 dex 只增加常量池，不影响方法数。
     */
    public synchronized void loadFromDex() {
        String[] paths = WebAssets.paths();
        for (int i = 0; i < paths.length; i++) {
            String path = paths[i];
            String text = WebAssets.content(path);
            if (text == null) {
                L.w("WebAssets 缺少: " + path);
                continue;
            }
            try {
                byte[] data = text.getBytes("UTF-8");
                String ct = WebAssets.mime(path);
                assets.put(path, new Asset(path, ct, data));
                if ("/ui.json".equals(path)) {
                    uiJsonText = text;
                    uiJson = new JSONObject(text);
                }
            } catch (Throwable t) {
                L.w("载入 " + path + " 失败: " + t.getMessage());
            }
        }
        loaded = true;
        L.i("WebUI 从 dex 载入完成，共 " + assets.size() + " 个文件");
    }

    /**
     * 从 assets 目录加载（备用路径，仅当 APK 的 assets 是我方重签的才可用）。
     * @param opener 一个能拿到 assets 输入流的回调（由启动类注入，避免本类依赖 Context）
     */
    public synchronized void load(AssetOpener opener) {
        put(opener, "/index.html", "text/html; charset=utf-8");
        put(opener, "/app.js", "application/javascript; charset=utf-8");
        put(opener, "/app.css", "text/css; charset=utf-8");
        put(opener, "/ui.json", "application/json; charset=utf-8");
        loaded = true;
        L.i("WebUI 资源加载完成，共 " + assets.size() + " 个文件");
    }

    public interface AssetOpener {
        /** 打开 assets/webui/<name>（name 不含前导斜杠）；不存在返回 null */
        InputStream open(String name) throws Exception;
    }

    private void put(AssetOpener opener, String path, String ct) {
        String name = path.startsWith("/") ? path.substring(1) : path;
        InputStream in = null;
        try {
            in = opener.open(name);
            if (in == null) {
                L.w("WebUI 资源缺失: " + name);
                return;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16 * 1024);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            byte[] data = bos.toByteArray();
            assets.put(path, new Asset(path, ct, data));

            if ("/ui.json".equals(path)) {
                // 直接把原文当作 uiJson 的权威来源。不逐 key 搬运：
                // opt() 返回的是嵌套 JSONObject/JSONArray，某些实现下再 put 回去
                // 会退化成 Map.toString()，吐出的就不是合法 JSON 了（踩过）。
                try {
                    uiJsonText = new String(data, "UTF-8");
                    uiJson = new JSONObject(uiJsonText);
                } catch (Throwable t) {
                    L.w("ui.json 解析失败: " + t.getMessage());
                }
            }
        } catch (Throwable t) {
            L.w("读取 " + name + " 失败: " + t.getMessage());
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignore) { }
        }
    }

    public Asset asset(String path) {
        return assets.get(path);
    }

    public boolean loaded() { return loaded; }

    /**
     * 返回 /ui.json 的最终文本。
     *
     * 实现方式是**在原文尾部注入一个 host 字段**，而不是解析-重组再序列化。
     * 原因：不同 org.json 实现（含优化器替换过的）对嵌套结构的序列化行为不一致，
     * 重新序列化有把对象降级成 Map.toString() 的风险。
     * 原文直出在字节层面可控，且少一次解析开销。
     */
    public String uiJsonBody() {
        String host = HubServer.localIp();
        if (uiJsonText == null || uiJsonText.trim().isEmpty()) {
            return "{\"ver\":\"" + Hub.VERSION + "\",\"host\":\"" + host + "\"}";
        }
        int close = uiJsonText.lastIndexOf('}');
        if (close < 0) return uiJsonText;
        String head = uiJsonText.substring(0, close).trim();
        StringBuilder sb = new StringBuilder(head.length() + 40);
        sb.append(head);
        if (!head.endsWith("{")) sb.append(',');
        sb.append("\"host\":\"").append(host).append("\"");
        sb.append('}');
        return sb.toString();
    }

    /** 原文（供调试/日志） */
    public String uiJsonText() { return uiJsonText; }

    private static String shortHash(byte[] d) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] h = md.digest(d);
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", h[i]));
            return sb.toString();
        } catch (Throwable t) {
            return "0";
        }
    }
}
