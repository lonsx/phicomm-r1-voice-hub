package com.r1.hub.ops;

import com.r1.hub.Hub;
import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.auth.NetEaseDirect;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Locale;

/**
 * 收藏歌单（fav.list / fav.add / fav.remove / fav.has / fav.play）。
 * 持久化到 {@code files/r1_fav.json}，归一化去重键为 {@code norm(title)+"|"+norm(artist)}。
 */
public final class FavAgent {

    private static final String FILE_NAME = "r1_fav.json";
    private static final int MAX_FAVS = 2000;
    private static final Object LOCK = new Object();
    private static JSONArray cache;

    private FavAgent() { }

    public static void install(OpRouter r) {
        r.register("fav.list", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONArray items = load();
                JSONObject d = J.obj();
                J.put(d, "items", items);
                J.put(d, "count", Integer.valueOf(items.length()));
                return J.ok("", d);
            }
        });

        r.register("fav.has", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String k = key(args.optString("title", ""), args.optString("artist", ""));
                JSONArray items = load();
                boolean hit = false;
                for (int i = 0; i < items.length(); i++) {
                    JSONObject it = items.optJSONObject(i);
                    if (it != null && k.equals(it.optString("k"))) {
                        hit = true;
                        break;
                    }
                }
                JSONObject d = J.obj();
                J.put(d, "has", Boolean.valueOf(hit));
                J.put(d, "key", k);
                return J.ok("", d);
            }
        });

        r.register("fav.add", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String title = args.optString("title", "").trim();
                String artist = args.optString("artist", "").trim();
                String url = args.optString("url", "").trim();
                if ((url.isEmpty() || title.isEmpty()) && PCtl.available()) {
                    JSONObject st = PCtl.state(true);
                    String stTitle = st.optString("songName", "").trim();
                    String stUrl = st.optString("url", "").trim();
                    if (title.isEmpty() && !stTitle.isEmpty()) title = stTitle;
                    if (artist.isEmpty()) artist = st.optString("singer", "").trim();
                    if (url.isEmpty() && !stUrl.isEmpty() && (stTitle.isEmpty() || stTitle.equalsIgnoreCase(title))) {
                        url = stUrl;
                    }
                }
                if (title.isEmpty() && url.isEmpty()) {
                    return J.err("", "E_BAD_ARG", "缺少歌曲标题或链接");
                }
                if (title.isEmpty()) title = "未命名曲目";
                String k = key(title, artist);
                synchronized (LOCK) {
                    JSONArray items = load();
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it != null && k.equals(it.optString("k"))) {
                            if (!url.isEmpty()) J.put(it, "url", url);
                            save(items);
                            JSONObject d = J.obj();
                            J.put(d, "added", Boolean.FALSE);
                            J.put(d, "count", Integer.valueOf(items.length()));
                            J.put(d, "items", items);
                            return J.ok("", d);
                        }
                    }
                    if (items.length() >= MAX_FAVS) {
                        return J.err("", "E_LIMIT", "收藏数已达上限");
                    }
                    JSONObject entry = new JSONObject();
                    J.put(entry, "k", k);
                    J.put(entry, "title", title);
                    J.put(entry, "artist", artist);
                    J.put(entry, "url", url);
                    String src = args.optString("source", "");
                    String id = args.optString("id", "");
                    J.put(entry, "source", src);
                    J.put(entry, "id", id);
                    J.put(entry, "ts", Long.valueOf(System.currentTimeMillis()));
                    items.put(entry);
                    save(items);
                    syncCloudLikeAsync(src, id, url, true);
                    JSONObject d = J.obj();
                    J.put(d, "added", Boolean.TRUE);
                    J.put(d, "count", Integer.valueOf(items.length()));
                    J.put(d, "items", items);
                    return J.ok("", d);
                }
            }
        });

        r.register("fav.remove", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String k = args.optString("k", "").trim();
                if (k.isEmpty()) {
                    k = key(args.optString("title", ""), args.optString("artist", ""));
                }
                synchronized (LOCK) {
                    JSONArray items = load();
                    JSONArray next = new JSONArray();
                    boolean removed = false;
                    String remSrc = args.optString("source", "");
                    String remId = args.optString("id", "");
                    String remUrl = args.optString("url", "");
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it != null && k.equals(it.optString("k"))) {
                            removed = true;
                            if (remSrc.isEmpty()) remSrc = it.optString("source", "");
                            if (remId.isEmpty()) remId = it.optString("id", "");
                            if (remUrl.isEmpty()) remUrl = it.optString("url", "");
                            continue;
                        }
                        if (it != null) next.put(it);
                    }
                    if (removed) {
                        save(next);
                        syncCloudLikeAsync(remSrc, remId, remUrl, false);
                    }
                    JSONObject d = J.obj();
                    J.put(d, "removed", Boolean.valueOf(removed));
                    J.put(d, "count", Integer.valueOf(next.length()));
                    J.put(d, "items", next);
                    return J.ok("", d);
                }
            }
        });

        r.register("fav.play", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONArray items = load();
                if (items.length() == 0) {
                    return J.err("", "E_EMPTY", "收藏歌单还是空的");
                }
                boolean reverse = args.optBoolean("reverse", true);
                int idx = args.optInt("index", 0);
                if (idx < 0 || idx >= items.length()) idx = 0;
                JSONArray q = new JSONArray();
                if (reverse) {
                    for (int i = items.length() - 1; i >= 0; i--) {
                        putFavTrack(q, items.optJSONObject(i));
                    }
                } else {
                    for (int i = 0; i < items.length(); i++) {
                        putFavTrack(q, items.optJSONObject(i));
                    }
                }
                if (q.length() == 0) {
                    return J.err("", "E_NO_URL", "收藏歌曲暂无可播链接");
                }
                if (idx >= q.length()) idx = 0;
                if (!PCtl.playQueue(q, idx)) {
                    return J.err("", "E_NO_PLAYER", "播放器不可用，收藏歌单起播失败");
                }
                JSONObject d = J.obj();
                J.put(d, "playing", Boolean.TRUE);
                J.put(d, "count", Integer.valueOf(q.length()));
                J.put(d, "index", Integer.valueOf(idx));
                return J.ok("", d);
            }
        });
    }

    static JSONArray loadItems() {
        return load();
    }

    private static void putFavTrack(JSONArray q, JSONObject it) {
        if (it == null) return;
        String u = it.optString("url", "");
        if (u.isEmpty()) return;
        JSONObject track = new JSONObject();
        J.put(track, "title", it.optString("title", ""));
        J.put(track, "artist", it.optString("artist", ""));
        J.put(track, "url", u);
        q.put(track);
    }

    private static void syncCloudLikeAsync(String rawSrc, String rawId, String rawUrl, final boolean like) {
        String src = rawSrc == null ? "" : rawSrc.trim().toLowerCase(Locale.US);
        String id = rawId == null ? "" : rawId.trim();
        if ((src.isEmpty() || id.isEmpty()) && rawUrl != null && rawUrl.contains("id=")) {
            int iPos = rawUrl.indexOf("id=");
            if (iPos >= 0) {
                String rest = rawUrl.substring(iPos + 3);
                int amp = rest.indexOf('&');
                if (id.isEmpty()) id = (amp >= 0 ? rest.substring(0, amp) : rest).trim();
            }
            int tPos = rawUrl.indexOf("type=");
            if (tPos >= 0 && src.isEmpty()) {
                String rest = rawUrl.substring(tPos + 5);
                int amp = rest.indexOf('&');
                src = (amp >= 0 ? rest.substring(0, amp) : rest).trim().toLowerCase(Locale.US);
            }
        }
        if (!"netease".equals(src) || id.isEmpty()) return;
        for (int i = 0; i < id.length(); i++) {
            if (!Character.isDigit(id.charAt(i))) return;
        }
        final String ck = ConfigAgent.getStr("music.netease.cookie");
        if (ck.isEmpty()) return;
        final String trackId = id;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    NetEaseDirect.likeSong(trackId, like, ck);
                } catch (Throwable e) {
                    L.w("云端收藏同步失败 id=" + trackId + ": " + e.getMessage());
                }
            }
        }, "fav-cloud-sync");
        t.setDaemon(true);
        t.start();
    }

    public static String key(String title, String artist) {
        return norm(title) + "|" + norm(artist);
    }

    private static String norm(String s) {
        if (s == null) return "";
        String low = s.toLowerCase(Locale.US);
        StringBuilder sb = new StringBuilder(low.length());
        for (int i = 0; i < low.length(); i++) {
            char c = low.charAt(i);
            if (Character.isLetterOrDigit(c)) sb.append(c);
        }
        return sb.toString();
    }

    private static File file() {
        File dir = Hub.filesDir();
        if (dir == null) dir = new File(System.getProperty("java.io.tmpdir", "/tmp"));
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, FILE_NAME);
    }

    private static JSONArray load() {
        synchronized (LOCK) {
            if (cache != null) return cloneArr(cache);
            File f = file();
            if (!f.exists()) {
                cache = new JSONArray();
                return new JSONArray();
            }
            try {
                FileInputStream in = new FileInputStream(f);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[2048];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                in.close();
                cache = new JSONArray(new String(bos.toByteArray(), "UTF-8"));
            } catch (Throwable t) {
                L.w("读取收藏失败: " + t.getMessage());
                cache = new JSONArray();
            }
            return cloneArr(cache);
        }
    }

    private static void save(JSONArray arr) {
        cache = cloneArr(arr);
        File f = file();
        try {
            FileOutputStream fos = new FileOutputStream(f);
            try {
                fos.write(cache.toString().getBytes("UTF-8"));
            } finally {
                fos.close();
            }
        } catch (Throwable t) {
            L.w("保存收藏失败: " + t.getMessage());
        }
    }

    private static JSONArray cloneArr(JSONArray src) {
        JSONArray out = new JSONArray();
        if (src == null) return out;
        for (int i = 0; i < src.length(); i++) {
            JSONObject it = src.optJSONObject(i);
            if (it != null) {
                try { out.put(new JSONObject(it.toString())); }
                catch (Throwable t) { out.put(it); }
            } else {
                Object raw = src.opt(i);
                if (raw != null) out.put(raw);
            }
        }
        return out;
    }
}
