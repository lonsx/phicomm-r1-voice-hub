package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.auth.NetEaseDirect;
import com.r1.hub.auth.QqDirect;
import com.r1.hub.auth.WeapiCrypto;
import com.r1.hub.auth.XimalayaDirect;
import com.r1.hub.http.HttpRequest;
import com.r1.hub.http.HttpResp;
import com.r1.hub.net.TlsHttp;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.security.SecureRandom;

/**
 * EchoHub 本机回环音乐适配器（{@code /direct/netease/*}、{@code /direct/qq/*}、{@code /play}）。
 *
 * <p>职责：
 *   1. 当音源模式为「设备直登」(device) 时，把 {@code device} 进程发出的老汪兼容 GET 请求
 *      （{@code /cloudsearch}、{@code /song/url/v1}、{@code /search/general_search} 等）直接转译为
 *      {@code music.163.com/weapi} 与 {@code u.y.qq.com/cgi-bin/musicu.fcg} 调用，无需外部 Docker 服务；
 *   2. 统一承接 {@code PhicommMusicSearchHandler} 下发的 {@code http://127.0.0.1:8080/play?id=...&type=...}
 *      并回 {@code 302 Found} 重定向到真实音频流地址（兼容直连与 Docker 两种模式及 Navidrome）。</p>
 */
public final class DirectMusicProxy {

    private static final SecureRandom RNG = new SecureRandom();

    private DirectMusicProxy() { }

    public static boolean handle(HttpRequest req, OutputStream out, boolean isLoopback)
            throws IOException {
        String p = req.path == null ? "/" : req.path;
        if ("/play".equals(p)) {
            handlePlay(req, out);
            return true;
        }
        if (p.startsWith("/direct/")) {
            if (!isLoopback) {
                HttpResp.error(out, 403, "只允许本机回环访问 /direct/*", false);
                return true;
            }
            if (p.startsWith("/direct/netease/")) {
                handleNetease(req, p.substring("/direct/netease".length()), out);
                return true;
            }
            if (p.startsWith("/direct/qq/")) {
                handleQq(req, p.substring("/direct/qq".length()), out);
                return true;
            }
        }
        return false;
    }

    // ---------------- /play?id=...&type=netease|qq|nd ----------------

    private static void handlePlay(HttpRequest req, OutputStream out) throws IOException {
        String id = nz(req.param("id"));
        String type = nz(req.param("type"));
        if (id.length() == 0) {
            HttpResp.json(out, 400, "{\"code\":400,\"msg\":\"missing id\"}", false);
            return;
        }
        String url = "";
        try {
            if ("ximalaya".equals(type) || "xmly".equals(type)) {
                String cookie = ConfigAgent.str("book.cookie", "");
                url = XimalayaDirect.resolveTrackUrl(id, cookie);
                if (url.length() == 0) {
                    HttpResp.json(out, 404, "{\"code\":404,\"msg\":\"ximalaya track unavailable\"}", false);
                    return;
                }
                java.util.Map<String, String> hdr = new java.util.LinkedHashMap<String, String>();
                hdr.put("User-Agent", XimalayaDirect.DESKTOP_UA);
                TlsHttp.streamProxy(req.method, url, hdr, "", nz(req.header("range")), out);
                return;
            }
            if ("qq".equals(type)) {
                url = resolveQqPlayUrl(id, nz(req.param("mmid")));
            } else if ("kuwo".equals(type) || "kw".equals(type)) {
                url = MusicAgent.resolveKuwoUrl(id);
            } else if ("nd".equals(type) || "navidrome".equals(type)) {
                url = resolveNavidromePlayUrl(id, nz(req.param("suffix")));
            } else {
                url = resolveNeteasePlayUrl(id);
            }
        } catch (Throwable t) {
            L.w("/play 解析失败 id=" + id + " type=" + type + ": " + t.getMessage());
        }
        if (url.length() == 0) {
            HttpResp.json(out, 404, "{\"code\":404,\"msg\":\"url not found\"}", false);
            return;
        }
        StringBuilder h = new StringBuilder();
        h.append("HTTP/1.1 302 Found\r\n");
        h.append("Location: ").append(url).append("\r\n");
        h.append("Cache-Control: no-store\r\n");
        h.append("Connection: close\r\n\r\n");
        out.write(h.toString().getBytes("UTF-8"));
        out.flush();
    }

    private static String resolveNeteasePlayUrl(String id) throws Exception {
        String cookie = ConfigAgent.str("music.netease.cookie", "");
        String mode = ConfigAgent.str("music.netease.mode", "device");
        JSONObject res;
        if ("docker".equals(mode)) {
            String base = normBase(ConfigAgent.str("music.netease.api", ""));
            if (base.length() == 0) return "";
            String path = "/song/url/v1?id=" + TlsHttp.urlEnc(id) + "&level=exhigh";
            if (cookie.length() > 0) path += "&cookie=" + TlsHttp.urlEnc(cookie);
            res = DockerAuthAgent.get(base, path);
        } else {
            res = NetEaseDirect.songUrl(id, "exhigh", cookie);
        }
        if (res == null) return "";
        JSONArray data = res.optJSONArray("data");
        if (data != null && data.length() > 0) {
            JSONObject first = data.optJSONObject(0);
            if (first != null) return nz(first.optString("url", ""));
        }
        return "";
    }

    private static String resolveQqPlayUrl(String id, String mmid) throws Exception {
        String cookie = ConfigAgent.str("music.qq.cookie", "");
        String mode = ConfigAgent.str("music.qq.mode", "device");
        if ("docker".equals(mode)) {
            String base = normBase(ConfigAgent.str("music.qq.api", ""));
            if (base.length() == 0) return "";
            String httpCk = QqDirect.toHttpCookie(cookie);
            String[] fts = {"12", "13", "14"};
            for (int i = 0; i < fts.length; i++) {
                JSONObject r = DockerAuthAgent.get(base, "/song/" + TlsHttp.urlEnc(id)
                        + "/url?file_type=" + fts[i] + "&media_mid=" + TlsHttp.urlEnc(mmid), httpCk);
                String purl = extractQqPurl(r);
                if (purl.length() > 0) return "http://ws.stream.qqmusic.qq.com/" + purl;
            }
            return "";
        }
        String[] fts = {"14", "12", "13"};
        for (int i = 0; i < fts.length; i++) {
            JSONObject r = QqDirect.songUrl(id, mmid, fts[i], cookie);
            String purl = extractQqPurl(r);
            if (purl.length() > 0) return "http://ws.stream.qqmusic.qq.com/" + purl;
        }
        return "";
    }

    private static String resolveNavidromePlayUrl(String id, String suffix) {
        String base = normBase(ConfigAgent.str("music.local.url", ""));
        String user = ConfigAgent.str("music.local.user", "");
        String pass = ConfigAgent.str("music.local.pass", "");
        String br = ConfigAgent.str("music.local.bitrate", "192");
        if (base.length() == 0 || user.length() == 0) return "";
        String salt = Integer.toHexString(RNG.nextInt(0x100000) + 0x10000);
        String token = WeapiCrypto.md5Hex(pass + salt);
        StringBuilder sb = new StringBuilder(base);
        sb.append("/rest/stream.view?u=").append(TlsHttp.urlEnc(user));
        sb.append("&t=").append(token).append("&s=").append(salt);
        sb.append("&v=1.16.1&c=r1&id=").append(TlsHttp.urlEnc(id));
        if (!"mp3".equalsIgnoreCase(suffix)) {
            sb.append("&format=mp3&maxBitRate=").append(TlsHttp.urlEnc(br));
        }
        return sb.toString();
    }

    // ---------------- /direct/netease/* ----------------

    private static void handleNetease(HttpRequest req, String subPath, OutputStream out)
            throws IOException {
        String cookie = paramOrCfg(req, "cookie", "music.netease.cookie");
        try {
            JSONObject res;
            if ("/cloudsearch".equals(subPath) || "/search".equals(subPath)) {
                res = NetEaseDirect.search(nz(req.param("keywords")),
                        parseInt(req.param("type"), 1),
                        parseInt(req.param("limit"), 30),
                        parseInt(req.param("offset"), 0), cookie);
            } else if ("/song/url/v1".equals(subPath) || "/song/url".equals(subPath)) {
                res = NetEaseDirect.songUrl(nz(req.param("id")), nz(req.param("level")), cookie);
            } else if ("/song/detail".equals(subPath)) {
                res = NetEaseDirect.songDetail(nz(req.param("ids")), cookie);
            } else if ("/recommend/songs".equals(subPath)) {
                res = NetEaseDirect.recommendSongs(cookie);
            } else if ("/personalized/newsong".equals(subPath)) {
                res = NetEaseDirect.personalNewSongs(parseInt(req.param("limit"), 50), cookie);
            } else if ("/user/account".equals(subPath)) {
                res = NetEaseDirect.userAccount(cookie);
            } else if ("/user/playlist".equals(subPath)) {
                res = NetEaseDirect.userPlaylists(nz(req.param("uid")),
                        parseInt(req.param("limit"), 50),
                        parseInt(req.param("offset"), 0), cookie);
            } else if ("/playlist/detail".equals(subPath) || "/playlist/track/all".equals(subPath)) {
                res = NetEaseDirect.playlistDetail(nz(req.param("id")), cookie);
                if ("/playlist/track/all".equals(subPath) && res != null && !res.has("songs")) {
                    JSONObject pl = res.optJSONObject("playlist");
                    if (pl != null && pl.has("tracks")) {
                        J.put(res, "songs", pl.optJSONArray("tracks"));
                    }
                }
            } else if ("/top/playlist".equals(subPath)) {
                res = NetEaseDirect.topPlaylists(nz(req.param("cat")),
                        parseInt(req.param("limit"), 20), cookie);
            } else if ("/song/like".equals(subPath)) {
                boolean like = !"false".equalsIgnoreCase(nz(req.param("like")));
                res = NetEaseDirect.likeSong(nz(req.param("id")), like, cookie);
            } else {
                HttpResp.json(out, 404, "{\"code\":404,\"msg\":\"unsupported direct netease route\"}", false);
                return;
            }
            HttpResp.json(out, 200, res == null ? "{}" : res.toString(), false);
        } catch (Throwable t) {
            L.w("DirectMusicProxy netease 错误 " + subPath + ": " + t.getMessage());
            HttpResp.json(out, 500, "{\"code\":500,\"msg\":\"direct proxy error\"}", false);
        }
    }

    // ---------------- /direct/qq/* ----------------

    private static void handleQq(HttpRequest req, String subPath, OutputStream out)
            throws IOException {
        String cookie = ConfigAgent.str("music.qq.cookie", "");
        String hdrCookie = req.header("cookie");
        if (hdrCookie != null && hdrCookie.length() > 0 && cookie.length() == 0) cookie = hdrCookie;
        try {
            JSONObject res;
            if ("/search/general_search".equals(subPath)
                    || "/search/search_by_type".equals(subPath)
                    || "/search/quick_search".equals(subPath)) {
                res = QqDirect.search(nz(req.param("keyword")),
                        parseInt(req.param("num"), 30), cookie);
            } else if ("/song/get_cdn_dispatch".equals(subPath)) {
                res = QqDirect.getCdnDispatch();
            } else if (subPath.startsWith("/song/") && subPath.endsWith("/url")) {
                String mid = subPath.substring("/song/".length(), subPath.length() - "/url".length());
                res = QqDirect.songUrl(mid, nz(req.param("media_mid")),
                        nz(req.param("file_type")), cookie);
            } else if (subPath.startsWith("/song/") && subPath.endsWith("/detail")) {
                String mid = subPath.substring("/song/".length(), subPath.length() - "/detail".length());
                res = QqDirect.songDetail(mid, cookie);
            } else if ("/login/check_expired".equals(subPath)) {
                res = QqDirect.checkExpired(cookie);
            } else {
                res = J.obj();
                J.put(res, "code", Integer.valueOf(0));
                J.put(res, "data", J.obj());
            }
            HttpResp.json(out, 200, res.toString(), false);
        } catch (Throwable t) {
            L.w("DirectMusicProxy qq 错误 " + subPath + ": " + t.getMessage());
            HttpResp.json(out, 500, "{\"code\":500,\"msg\":\"direct qq proxy error\"}", false);
        }
    }

    private static String extractQqPurl(JSONObject r) {
        if (r == null) return "";
        JSONObject d = r.optJSONObject("data");
        JSONArray arr = d == null ? null : d.optJSONArray("data");
        if (arr != null && arr.length() > 0) {
            JSONObject first = arr.optJSONObject(0);
            if (first != null) return nz(first.optString("purl", ""));
        }
        return "";
    }

    private static String paramOrCfg(HttpRequest req, String param, String cfgKey) {
        String v = nz(req.param(param));
        if (v.length() > 0) return v;
        return ConfigAgent.str(cfgKey, "");
    }

    private static int parseInt(String s, int defVal) {
        if (s == null || s.length() == 0) return defVal;
        try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return defVal; }
    }

    private static String nz(String s) { return s == null ? "" : s.trim(); }

    private static String normBase(String u) {
        if (u == null) return "";
        String s = u.trim();
        if (s.length() == 0) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://" + s;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }
}
