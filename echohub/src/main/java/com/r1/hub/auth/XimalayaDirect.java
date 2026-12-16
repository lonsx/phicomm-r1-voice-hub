package com.r1.hub.auth;

import com.r1.hub.Hub;
import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.net.TlsHttp;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 喜马拉雅纯 Java 直连实现（对齐蜻蜓 FM，零外部 Docker 依赖）。
 *
 * <p>涵盖：
 *   1. 专辑检索：{@code searchwsa.ximalaya.com/front/v1}
 *   2. 分集列表：已登录走 {@code revision/album/v1/getTracksList}，
 *      未登录/兜底走 {@code mobile/v1/album/track} 与 {@code revision/play/v1/show}
 *   3. 曲目取链：{@code m.ximalaya.com/tracks/{id}.json} 与 {@code revision/play/v1/audio}（带 30 分钟缓存）
 *   4. 网页扫码登录：{@code passport.ximalaya.com/web/qrCode/gen|check} + {@code getCurrentUserInfo}</p>
 */
public final class XimalayaDirect {

    public static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    private static final int TIMEOUT_MS = 12000;
    private static final long QR_TTL_MS = 10 * 60 * 1000L;
    private static final long TRACK_TTL_MS = 30 * 60 * 1000L;
    private static final int TRACK_CACHE_MAX = 200;
    private static final Pattern HTML_TAG = Pattern.compile("<[^>]+>");

    private static final Map<String, QrSession> QR_SESSIONS = new LinkedHashMap<String, QrSession>();
    private static final Map<String, TrackCacheEntry> TRACK_CACHE = new LinkedHashMap<String, TrackCacheEntry>();

    private static final class QrSession {
        final long createdAt;
        final Map<String, String> cookies = new LinkedHashMap<String, String>();

        QrSession(long createdAt, Map<String, String> initial) {
            this.createdAt = createdAt;
            if (initial != null) this.cookies.putAll(initial);
        }
    }

    private static final class TrackCacheEntry {
        final long expiresAt;
        final String cookieHash;
        final String url;

        TrackCacheEntry(long expiresAt, String cookieHash, String url) {
            this.expiresAt = expiresAt;
            this.cookieHash = cookieHash;
            this.url = url;
        }
    }

    private XimalayaDirect() { }

    private static Map<String, String> baseHeaders(String referer) {
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put("User-Agent", DESKTOP_UA);
        h.put("Referer", (referer == null || referer.length() == 0) ? "https://www.ximalaya.com/" : referer);
        return h;
    }

    public static String cleanText(String s) {
        if (s == null) return "";
        String t = HTML_TAG.matcher(s).replaceAll("");
        return t.replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&nbsp;", " ")
                .trim();
    }

    public static String localPlayUrl(String trackId) {
        return "http://127.0.0.1:" + Hub.PORT + "/play?id=" + TlsHttp.urlEnc(trackId) + "&type=ximalaya";
    }

    /** 搜索专辑：直连 searchwsa.ximalaya.com/front/v1 */
    public static JSONArray search(String kw, int limit, String cookie) {
        if (kw == null || kw.trim().length() == 0) return null;
        int n = Math.max(1, Math.min(50, limit));
        String url = "https://searchwsa.ximalaya.com/front/v1?appid=0&core=album&device=android"
                + "&kw=" + TlsHttp.urlEnc(kw.trim()) + "&live=true&page=1&rows=" + n;
        try {
            TlsHttp.Resp r = TlsHttp.request("GET", url, null, null,
                    baseHeaders("https://www.ximalaya.com/"), cookie, true, TIMEOUT_MS);
            if (r.code < 200 || r.code >= 400) {
                L.w("XimalayaDirect search HTTP " + r.code);
                return null;
            }
            return parseSearchDocs(r.text(), n);
        } catch (Throwable t) {
            L.w("XimalayaDirect search 失败: " + t.getMessage());
            return null;
        }
    }

    public static JSONArray parseSearchDocs(String rawJson, int limit) {
        JSONArray out = new JSONArray();
        if (rawJson == null || rawJson.trim().length() == 0) return out;
        try {
            JSONObject root = new JSONObject(rawJson.trim());
            JSONObject resp = root.optJSONObject("response");
            JSONArray docs = resp == null ? null : resp.optJSONArray("docs");
            if (docs == null) return out;
            int max = Math.min(docs.length(), Math.max(1, limit));
            for (int i = 0; i < max; i++) {
                JSONObject d = docs.optJSONObject(i);
                if (d == null) continue;
                String aid = String.valueOf(d.has("id") ? d.opt("id") : d.opt("albumId")).trim();
                if (aid.length() == 0 || "null".equals(aid)) continue;
                String title = cleanText(d.optString("title", ""));
                String author = cleanText(d.optString("nickname", d.optString("anchorName", "喜马拉雅")));
                if (author.length() == 0) author = "喜马拉雅";
                String cover = d.optString("cover_path", d.optString("coverPath", "")).trim();
                if (cover.startsWith("//")) cover = "https:" + cover;
                JSONObject bk = J.obj();
                J.put(bk, "id", aid);
                J.put(bk, "albumId", aid);
                J.put(bk, "title", title);
                J.put(bk, "name", title);
                J.put(bk, "author", author);
                J.put(bk, "narrator", author);
                J.put(bk, "cover", cover);
                J.put(bk, "tracks", Integer.valueOf(d.optInt("tracks", 0)));
                J.put(bk, "isPaid", Boolean.valueOf(d.optBoolean("is_paid", d.optBoolean("isPaid", false))));
                out.put(bk);
            }
        } catch (Throwable t) {
            L.w("XimalayaDirect 解析搜索结果失败: " + t.getMessage());
        }
        return out;
    }

    /** 获取专辑分集列表（支持正序/倒序与分页） */
    public static JSONArray episodes(String albumId, int page, int size, int sort, String cookie) {
        if (albumId == null || albumId.trim().length() == 0) return null;
        String aid = albumId.trim();
        int p = Math.max(1, page);
        int sz = Math.max(1, Math.min(200, size));
        int s = sort == 1 ? 1 : 0;
        String ck = cookie == null ? "" : cookie.trim();
        boolean hadNetworkSuccess = false;

        // 1) 已登录优先走 getTracksList（支持完整分页与 VIP 曲目）
        if (ck.length() > 0) {
            try {
                String u1 = "https://www.ximalaya.com/revision/album/v1/getTracksList?albumId="
                        + TlsHttp.urlEnc(aid) + "&pageNum=" + p + "&pageSize=" + sz + "&sort=" + s;
                TlsHttp.Resp r = TlsHttp.request("GET", u1, null, null,
                        baseHeaders("https://www.ximalaya.com/album/" + aid), ck, true, TIMEOUT_MS);
                if (r.code >= 200 && r.code < 400) {
                    hadNetworkSuccess = true;
                    JSONArray parsed = parseTracksList(r.text(), p, sz);
                    if (parsed.length() > 0) return parsed;
                }
            } catch (Throwable t) {
                L.w("XimalayaDirect getTracksList 失败: " + t.getMessage());
            }
        }

        // 2) mobile/v1/album/track 兼容分页
        try {
            long ts = System.currentTimeMillis();
            String u2 = "https://mobile.ximalaya.com/mobile/v1/album/track/ts-" + ts
                    + "?albumId=" + TlsHttp.urlEnc(aid)
                    + "&device=android&pageId=" + p + "&pageSize=" + sz
                    + "&isAsc=" + (s == 1 ? "false" : "true");
            TlsHttp.Resp r = TlsHttp.request("GET", u2, null, null,
                    baseHeaders("https://m.ximalaya.com/"), ck, true, TIMEOUT_MS);
            if (r.code >= 200 && r.code < 400) {
                hadNetworkSuccess = true;
                JSONArray parsed = parseMobileTracks(r.text(), p, sz);
                if (parsed.length() > 0) return parsed;
            }
        } catch (Throwable t) {
            L.w("XimalayaDirect mobile track 失败: " + t.getMessage());
        }

        // 3) 免登录稳定接口 revision/play/v1/show（正倒序各取前 50 集）
        if (p <= 1) {
            try {
                int showSize = Math.max(1, Math.min(sz, 50));
                String u3 = "https://www.ximalaya.com/revision/play/v1/show?id=" + TlsHttp.urlEnc(aid)
                        + "&sort=" + s + "&size=" + showSize + "&ptype=0";
                TlsHttp.Resp r = TlsHttp.request("GET", u3, null, null,
                        baseHeaders("https://www.ximalaya.com/album/" + aid), ck, true, TIMEOUT_MS);
                if (r.code >= 200 && r.code < 400) {
                    hadNetworkSuccess = true;
                    return parseRevisionShow(r.text());
                }
            } catch (Throwable t) {
                L.w("XimalayaDirect revision/show 失败: " + t.getMessage());
            }
        }

        return hadNetworkSuccess ? new JSONArray() : null;
    }

    public static JSONArray parseTracksList(String rawJson, int page, int size) {
        JSONArray out = new JSONArray();
        if (rawJson == null || rawJson.trim().length() == 0) return out;
        try {
            JSONObject root = new JSONObject(rawJson.trim());
            if (root.optInt("ret", -1) != 200) return out;
            JSONObject data = root.optJSONObject("data");
            JSONArray list = data == null ? null : data.optJSONArray("tracks");
            return normalizeEpisodeArray(list, (page - 1) * size);
        } catch (Throwable t) {
            return out;
        }
    }

    public static JSONArray parseMobileTracks(String rawJson, int page, int size) {
        JSONArray out = new JSONArray();
        if (rawJson == null || rawJson.trim().length() == 0) return out;
        try {
            JSONObject root = new JSONObject(rawJson.trim());
            if (root.optInt("ret", -1) != 0) return out;
            JSONObject data = root.optJSONObject("data");
            JSONArray list = data == null ? null : data.optJSONArray("list");
            return normalizeEpisodeArray(list, (page - 1) * size);
        } catch (Throwable t) {
            return out;
        }
    }

    public static JSONArray parseRevisionShow(String rawJson) {
        JSONArray out = new JSONArray();
        if (rawJson == null || rawJson.trim().length() == 0) return out;
        try {
            JSONObject root = new JSONObject(rawJson.trim());
            if (root.optInt("ret", -1) != 200) return out;
            JSONObject data = root.optJSONObject("data");
            JSONArray list = data == null ? null : data.optJSONArray("tracksAudioPlay");
            return normalizeEpisodeArray(list, 0);
        } catch (Throwable t) {
            return out;
        }
    }

    private static JSONArray normalizeEpisodeArray(JSONArray list, int indexOffset) {
        JSONArray out = new JSONArray();
        if (list == null) return out;
        for (int i = 0; i < list.length(); i++) {
            JSONObject it = list.optJSONObject(i);
            if (it == null) continue;
            String tid = String.valueOf(it.has("trackId") ? it.opt("trackId") : it.opt("id")).trim();
            if (tid.length() == 0 || "null".equals(tid)) continue;
            String title = cleanText(it.optString("title", it.optString("trackName", "第 " + (indexOffset + i + 1) + " 集")));
            String playUrl = localPlayUrl(tid);
            int dur = it.optInt("duration", 0);
            int idx = it.has("index") ? Math.max(0, it.optInt("index", i + 1) - 1) : (indexOffset + i);
            JSONObject ep = J.obj();
            J.put(ep, "id", tid);
            J.put(ep, "trackId", tid);
            J.put(ep, "title", title);
            J.put(ep, "url", playUrl);
            J.put(ep, "playUrl", playUrl);
            J.put(ep, "duration", Integer.valueOf(dur));
            J.put(ep, "dur", Integer.valueOf(dur));
            J.put(ep, "index", Integer.valueOf(idx));
            J.put(ep, "isPaid", Boolean.valueOf(it.optBoolean("isPaid", false)));
            out.put(ep);
        }
        return out;
    }

    /** 解析单集真实音频直链（m.ximalaya.com + 登录态 revision/play/v1/audio 兜底） */
    public static String resolveTrackUrl(String trackId, String cookie) {
        if (trackId == null || trackId.trim().length() == 0) return "";
        String tid = trackId.trim();
        String ck = cookie == null ? "" : cookie.trim();
        String ckHash = String.valueOf(ck.hashCode());
        long now = System.currentTimeMillis();
        synchronized (TRACK_CACHE) {
            TrackCacheEntry ce = TRACK_CACHE.get(tid);
            if (ce != null && now < ce.expiresAt && ckHash.equals(ce.cookieHash)) {
                return ce.url;
            }
        }

        String resolved = "";
        try {
            TlsHttp.Resp r = TlsHttp.request("GET",
                    "https://m.ximalaya.com/tracks/" + TlsHttp.urlEnc(tid) + ".json",
                    null, null, baseHeaders("https://m.ximalaya.com/"), ck, true, TIMEOUT_MS);
            if (r.code >= 200 && r.code < 400) {
                JSONObject jo = new JSONObject(r.text().trim());
                String[] keys = {"play_path_64", "play_path", "play_path_aacv224", "play_path_aacv164", "play_path_32"};
                for (int i = 0; i < keys.length; i++) {
                    String u = jo.optString(keys[i], "").trim();
                    if (u.length() > 0 && !"null".equals(u)) {
                        resolved = u;
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            L.w("XimalayaDirect m.ximalaya track 失败 tid=" + tid + ": " + t.getMessage());
        }

        if (resolved.length() == 0 && ck.length() > 0) {
            try {
                TlsHttp.Resp r2 = TlsHttp.request("GET",
                        "https://www.ximalaya.com/revision/play/v1/audio?id=" + TlsHttp.urlEnc(tid) + "&ptype=1",
                        null, null, baseHeaders("https://www.ximalaya.com/"), ck, true, TIMEOUT_MS);
                if (r2.code >= 200 && r2.code < 400) {
                    JSONObject jo = new JSONObject(r2.text().trim());
                    JSONObject data = jo.optJSONObject("data");
                    String src = data == null ? "" : data.optString("src", "").trim();
                    if (src.length() > 0 && !"null".equals(src)) resolved = src;
                }
            } catch (Throwable t) {
                L.w("XimalayaDirect revision/audio 失败 tid=" + tid + ": " + t.getMessage());
            }
        }

        if (resolved.length() > 0) {
            synchronized (TRACK_CACHE) {
                if (TRACK_CACHE.size() >= TRACK_CACHE_MAX) {
                    Iterator<String> it = TRACK_CACHE.keySet().iterator();
                    if (it.hasNext()) { it.next(); it.remove(); }
                }
                TRACK_CACHE.put(tid, new TrackCacheEntry(now + TRACK_TTL_MS, ckHash, resolved));
            }
        }
        return resolved;
    }

    public static void clearTrackCache() {
        synchronized (TRACK_CACHE) {
            TRACK_CACHE.clear();
        }
    }

    /** 喜马拉雅扫码第一步：生成二维码 */
    public static JSONObject qrGet() {
        JSONObject d = J.obj();
        J.put(d, "app", "ximalaya");
        J.put(d, "appName", "喜马拉雅");
        try {
            TlsHttp.Resp r = TlsHttp.request("GET",
                    "https://passport.ximalaya.com/web/qrCode/gen?level=L",
                    null, null, baseHeaders("https://www.ximalaya.com/"), "", true, TIMEOUT_MS);
            if (r.code < 200 || r.code >= 400) {
                J.put(d, "available", Boolean.FALSE);
                return J.err("", "E_UPSTREAM", "获取喜马拉雅二维码失败 HTTP " + r.code, d);
            }
            JSONObject jo = new JSONObject(r.text().trim());
            int ret = jo.optInt("ret", -1);
            String qrId = jo.optString("qrId", "").trim();
            String img = jo.optString("img", "").trim();
            if (ret != 0 || qrId.length() == 0 || img.length() == 0) {
                J.put(d, "available", Boolean.FALSE);
                return J.err("", "E_UPSTREAM",
                        jo.optString("msg", "获取喜马拉雅二维码失败 ret=" + ret), d);
            }
            if (!img.startsWith("data:")) img = "data:image/png;base64," + img;
            long now = System.currentTimeMillis();
            synchronized (QR_SESSIONS) {
                Iterator<Map.Entry<String, QrSession>> it = QR_SESSIONS.entrySet().iterator();
                while (it.hasNext()) {
                    if (now - it.next().getValue().createdAt > QR_TTL_MS) it.remove();
                }
                QR_SESSIONS.put(qrId, new QrSession(now, r.cookies));
            }
            J.put(d, "available", Boolean.TRUE);
            J.put(d, "image", img);
            J.put(d, "qrsig", qrId);
            J.put(d, "key", qrId);
            J.put(d, "note", "请打开手机喜马拉雅 App 扫一扫确认登录");
            return J.ok("", d);
        } catch (Throwable t) {
            L.w("XimalayaDirect qrGet 失败: " + t.getMessage());
            J.put(d, "available", Boolean.FALSE);
            return J.err("", "E_UPSTREAM", "直连喜马拉雅取码失败: " + t.getMessage(), d);
        }
    }

    /** 喜马拉雅扫码第二步：轮询扫码状态并在确认后换取 Cookie */
    public static JSONObject qrState(String qrId) {
        JSONObject d = J.obj();
        J.put(d, "app", "ximalaya");
        String qid = qrId == null ? "" : qrId.trim();
        if (qid.length() == 0) {
            J.put(d, "state", "error");
            return J.err("", "E_BAD_ARG", "缺少二维码 qrId/key", d);
        }
        Map<String, String> jar = new LinkedHashMap<String, String>();
        synchronized (QR_SESSIONS) {
            QrSession sess = QR_SESSIONS.get(qid);
            if (sess != null) jar.putAll(sess.cookies);
        }
        try {
            long ts = System.currentTimeMillis();
            TlsHttp.Resp r = TlsHttp.request("GET",
                    "https://passport.ximalaya.com/web/qrCode/check/" + TlsHttp.urlEnc(qid) + "/" + ts,
                    null, null, baseHeaders("https://www.ximalaya.com/"),
                    TlsHttp.joinCookies(jar), true, TIMEOUT_MS);
            jar.putAll(r.cookies);
            synchronized (QR_SESSIONS) {
                QrSession sess = QR_SESSIONS.get(qid);
                if (sess != null) {
                    sess.cookies.clear();
                    sess.cookies.putAll(jar);
                }
            }
            JSONObject jo = new JSONObject(r.text().trim());
            int ret = jo.optInt("ret", -1);
            String msg = jo.optString("msg", "").trim();
            boolean hasToken = false;
            for (String k : jar.keySet()) {
                if (k != null && k.toLowerCase().contains("token")) {
                    hasToken = true;
                    break;
                }
            }
            if (ret == 0 && hasToken) {
                String cookieStr = TlsHttp.joinCookies(jar);
                String uid = "";
                String tok = jar.get("1&_token");
                if (tok != null && tok.contains("&")) uid = tok.split("&", 2)[0];
                String nick = "";
                JSONObject acct = fetchAccount(cookieStr);
                if (acct != null) {
                    if (acct.optString("uid", "").length() > 0) uid = acct.optString("uid", "");
                    nick = acct.optString("nick", "");
                }
                synchronized (QR_SESSIONS) { QR_SESSIONS.remove(qid); }
                clearTrackCache();
                J.put(d, "state", "ok");
                J.put(d, "cookie", cookieStr);
                J.put(d, "uid", uid);
                J.put(d, "userid", uid);
                J.put(d, "nick", nick);
                return J.ok("", d);
            }
            if (ret == 32000) {
                J.put(d, "state", "pending");
                J.put(d, "msg", msg.length() > 0 ? msg : "等待扫码");
            } else if (ret == 32002 || (ret == 0 && jo.optInt("status", 0) == 1)) {
                J.put(d, "state", "scanned");
                J.put(d, "msg", msg.length() > 0 ? msg : "已扫码，请在手机确认");
            } else {
                J.put(d, "state", "expired");
                J.put(d, "msg", msg.length() > 0 ? msg : "二维码已失效");
            }
            return J.ok("", d);
        } catch (Throwable t) {
            J.put(d, "state", "pending");
            J.put(d, "msg", "轮询异常，将继续重试: " + t.getMessage());
            return J.ok("", d);
        }
    }

    /** 校验喜马拉雅 Cookie 并获取昵称与 UID */
    public static JSONObject fetchAccount(String cookie) {
        JSONObject out = J.obj();
        if (cookie == null || cookie.trim().length() == 0) return out;
        try {
            TlsHttp.Resp r = TlsHttp.request("GET",
                    "https://www.ximalaya.com/revision/my/getCurrentUserInfo",
                    null, null, baseHeaders("https://www.ximalaya.com/"), cookie.trim(), true, TIMEOUT_MS);
            if (r.code >= 200 && r.code < 400) {
                JSONObject jo = new JSONObject(r.text().trim());
                JSONObject data = jo.optJSONObject("data");
                if (data != null) {
                    String uid = String.valueOf(data.opt("uid")).trim();
                    if ("null".equals(uid)) uid = "";
                    String nick = data.optString("nickName", data.optString("nickname", "")).trim();
                    J.put(out, "valid", Boolean.valueOf(uid.length() > 0 && !"0".equals(uid)));
                    J.put(out, "uid", uid);
                    J.put(out, "nick", nick);
                }
            }
        } catch (Throwable ignore) { }
        return out;
    }
}
