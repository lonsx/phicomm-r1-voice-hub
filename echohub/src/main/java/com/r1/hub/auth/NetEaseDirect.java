package com.r1.hub.auth;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.net.TlsHttp;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 路径 A：网易云音乐直登与直接音乐接口（直连 music.163.com weapi）。
 *
 * <p>脱离小飞付费授权服务端：不依赖 xiaofei_Handler 与外部 Docker 服务，
 * 由 EchoHub 直接向网易云官方接口取码、轮询换取 {@code MUSIC_U} cookie，
 * 并同时对设备侧 {@code NetEaseMusicClient} 暴露本地 {@code /direct/netease/*} 适配层。</p>
 */
public final class NetEaseDirect {

    private static final String BASE = "https://music.163.com";

    private NetEaseDirect() { }

    public static JSONObject qrGet() {
        JSONObject d = J.obj();
        J.put(d, "app", "netease");
        J.put(d, "appName", "网易云音乐");
        try {
            JSONObject res = weapiPost("/weapi/login/qrcode/unikey", "{\"type\":1}", "");
            int code = res.optInt("code", 0);
            String unikey = res.optString("unikey", "");
            if (code != 200 || unikey.length() == 0) {
                J.put(d, "available", Boolean.FALSE);
                J.put(d, "note", "网易云返回异常 code=" + code);
                return J.err("", "E_UPSTREAM", "获取网易云二维码 unikey 失败 (code=" + code + ")", d);
            }
            String qrUrl = BASE + "/login?codekey=" + TlsHttp.urlEnc(unikey);
            String dataUri = QrGen.toPngDataUri(qrUrl, 6, 4);
            J.put(d, "available", Boolean.TRUE);
            J.put(d, "image", dataUri);
            J.put(d, "qrurl", qrUrl);
            J.put(d, "qrsig", unikey);
            J.put(d, "key", unikey);
            J.put(d, "note", "请打开网易云音乐 App 扫一扫确认登录");
            return J.ok("", d);
        } catch (Throwable t) {
            L.w("NetEaseDirect qrGet 失败: " + t);
            J.put(d, "available", Boolean.FALSE);
            J.put(d, "note", "直连网易云失败: " + t.getMessage());
            return J.err("", "E_UPSTREAM", "直连网易云取码失败: " + t.getMessage(), d);
        }
    }

    public static JSONObject qrState(String unikey) {
        JSONObject d = J.obj();
        J.put(d, "app", "netease");
        if (unikey == null || unikey.trim().length() == 0) {
            J.put(d, "state", "error");
            return J.err("", "E_BAD_ARG", "缺少二维码 key/qrsig", d);
        }
        try {
            JSONObject payload = J.obj();
            J.put(payload, "type", Integer.valueOf(1));
            J.put(payload, "key", unikey.trim());
            Map<String, String> outCookies = new LinkedHashMap<String, String>();
            JSONObject res = weapiPost("/weapi/login/qrcode/client/login", payload.toString(), "", outCookies);
            int code = res.optInt("code", 0);
            String state;
            if (code == 803) state = "ok";
            else if (code == 802) state = "scanned";
            else if (code == 801) state = "pending";
            else state = "expired";

            J.put(d, "state", state);
            J.put(d, "upstream_code", Integer.valueOf(code));
            J.put(d, "msg", res.optString("message", res.optString("msg", "")));
            String nick = res.optString("nickname", "");

            if ("ok".equals(state)) {
                if (outCookies.isEmpty() && res.optString("cookie", "").length() > 0) {
                    TlsHttp.parseCookieHeader(res.optString("cookie", ""), outCookies);
                }
                String cookieStr = TlsHttp.joinCookies(outCookies);
                JSONObject acct = fetchAccount(cookieStr);
                String uid = "";
                if (acct != null) {
                    uid = acct.optString("uid", "");
                    if (acct.optString("nick", "").length() > 0) nick = acct.optString("nick", "");
                }
                J.put(d, "cookie", cookieStr);
                J.put(d, "nick", nick);
                J.put(d, "uid", uid);
                J.put(d, "userid", uid);
            } else if (nick.length() > 0) {
                J.put(d, "nick", nick);
            }
            return J.ok("", d);
        } catch (Throwable t) {
            J.put(d, "state", "pending");
            J.put(d, "note", "轮询网易云状态异常，将重试: " + t.getMessage());
            return J.ok("", d);
        }
    }

    public static JSONObject fetchAccount(String cookie) {
        JSONObject out = J.obj();
        if (cookie == null || cookie.trim().length() == 0) return out;
        try {
            JSONObject res = weapiPost("/weapi/nuser/account/get", "{}", cookie);
            JSONObject profile = res.optJSONObject("profile");
            if (profile != null) {
                String uid = profile.optString("userId", "");
                String nick = profile.optString("nickname", "");
                J.put(out, "valid", Boolean.valueOf(uid.length() > 0 && !"0".equals(uid)));
                J.put(out, "uid", uid);
                J.put(out, "nick", nick);
                return out;
            }
        } catch (Throwable t) {
            L.w("NetEaseDirect fetchAccount 失败: " + t.getMessage());
        }
        J.put(out, "valid", Boolean.FALSE);
        return out;
    }

    // ---------------- 给 /direct/netease/* 与 /play 用的直连代理方法 ----------------

    public static JSONObject search(String keywords, int type, int limit, int offset, String cookie)
            throws Exception {
        int t = type <= 0 ? 1 : type;
        int lim = limit <= 0 ? 30 : limit;
        int off = Math.max(0, offset);
        JSONObject p = J.obj();
        J.put(p, "s", keywords == null ? "" : keywords);
        J.put(p, "type", Integer.valueOf(t));
        J.put(p, "limit", Integer.valueOf(lim));
        J.put(p, "offset", Integer.valueOf(off));
        J.put(p, "total", Boolean.TRUE);
        if (cookie != null && cookie.contains("MUSIC_U=")) {
            JSONObject w = weapiPost("/weapi/cloudsearch/get/web", p.toString(), cookie);
            if (w != null && w.optInt("code", 0) == 200) return w;
        }
        String form = "s=" + TlsHttp.urlEnc(keywords == null ? "" : keywords)
                + "&type=" + t + "&offset=" + off + "&limit=" + lim + "&total=true";
        Map<String, String> hdrs = new LinkedHashMap<String, String>();
        hdrs.put("Referer", BASE + "/");
        String ck = "os=pc; appver=2.0.2" + (cookie != null && cookie.length() > 0 ? "; " + cookie : "");
        TlsHttp.Resp r = TlsHttp.postForm(BASE + "/api/cloudsearch/pc", form, hdrs, ck, true);
        String txt = r.text().trim();
        return txt.length() == 0 ? J.obj() : new JSONObject(txt);
    }

    public static JSONObject songUrl(String id, String level, String cookie) throws Exception {
        String lv = (level == null || level.length() == 0) ? "exhigh" : level;
        JSONObject p = J.obj();
        J.put(p, "ids", "[" + id + "]");
        J.put(p, "level", lv);
        J.put(p, "encodeType", "aac");
        return weapiPost("/weapi/song/enhance/player/url/v1", p.toString(), cookie);
    }

    public static JSONObject songDetail(String idsCsv, String cookie) throws Exception {
        String[] parts = idsCsv == null ? new String[0] : idsCsv.split(",");
        JSONArray arr = new JSONArray();
        for (int i = 0; i < parts.length; i++) {
            String s = parts[i].trim();
            if (s.length() > 0) {
                JSONObject o = J.obj();
                J.put(o, "id", s);
                arr.put(o);
            }
        }
        JSONObject p = J.obj();
        J.put(p, "c", arr.toString());
        return weapiPost("/weapi/v3/song/detail", p.toString(), cookie);
    }

    public static JSONObject recommendSongs(String cookie) throws Exception {
        return weapiPost("/weapi/v3/discovery/recommend/songs", "{}", cookie);
    }

    public static JSONObject personalNewSongs(int limit, String cookie) throws Exception {
        JSONObject p = J.obj();
        J.put(p, "type", "recommend");
        J.put(p, "limit", Integer.valueOf(limit <= 0 ? 50 : limit));
        J.put(p, "areaId", Integer.valueOf(0));
        return weapiPost("/weapi/personalized/newsong", p.toString(), cookie);
    }

    public static JSONObject userAccount(String cookie) throws Exception {
        return weapiPost("/weapi/nuser/account/get", "{}", cookie);
    }

    public static JSONObject userPlaylists(String uid, int limit, int offset, String cookie) throws Exception {
        JSONObject p = J.obj();
        J.put(p, "uid", uid);
        J.put(p, "limit", Integer.valueOf(limit <= 0 ? 50 : limit));
        J.put(p, "offset", Integer.valueOf(Math.max(0, offset)));
        J.put(p, "includeVideo", Boolean.TRUE);
        return weapiPost("/weapi/user/playlist", p.toString(), cookie);
    }

    public static JSONObject playlistDetail(String id, String cookie) throws Exception {
        JSONObject p = J.obj();
        J.put(p, "id", id);
        J.put(p, "n", Integer.valueOf(100000));
        J.put(p, "s", Integer.valueOf(8));
        return weapiPost("/weapi/v6/playlist/detail", p.toString(), cookie);
    }

    public static JSONObject topPlaylists(String cat, int limit, String cookie) throws Exception {
        JSONObject p = J.obj();
        J.put(p, "cat", cat == null || cat.length() == 0 ? "全部" : cat);
        J.put(p, "order", "hot");
        J.put(p, "limit", Integer.valueOf(limit <= 0 ? 20 : limit));
        J.put(p, "offset", Integer.valueOf(0));
        J.put(p, "total", Boolean.TRUE);
        return weapiPost("/weapi/playlist/list", p.toString(), cookie);
    }

    public static JSONObject likeSong(String id, boolean like, String cookie) throws Exception {
        JSONObject p = J.obj();
        J.put(p, "trackId", id);
        J.put(p, "like", Boolean.valueOf(like));
        return weapiPost("/weapi/radio/like", p.toString(), cookie);
    }

    public static JSONObject personalFm(String cookie) throws Exception {
        return weapiPost("/weapi/v1/radio/get", "{}", cookie);
    }

    public static JSONObject playlistSearch(String keywords, int limit, String cookie) throws Exception {
        return search(keywords, 1000, limit, 0, cookie);
    }

    public static JSONObject djRadioSearch(String keywords, int limit, String cookie) throws Exception {
        return search(keywords, 1009, limit, 0, cookie);
    }

    public static JSONObject djRadioPrograms(String radioId, int limit, String cookie) throws Exception {
        JSONObject p = J.obj();
        J.put(p, "radioId", radioId);
        J.put(p, "limit", Integer.valueOf(limit <= 0 ? 20 : limit));
        J.put(p, "offset", Integer.valueOf(0));
        J.put(p, "asc", Boolean.FALSE);
        return weapiPost("/weapi/dj/program/byradio", p.toString(), cookie);
    }

    // ---------------- weapi 传输层 ----------------

    private static JSONObject weapiPost(String path, String plainJson, String cookie) throws Exception {
        return weapiPost(path, plainJson, cookie, null);
    }

    private static JSONObject weapiPost(String path, String plainJson, String cookie,
                                        Map<String, String> collectedCookies) throws Exception {
        Map<String, String> merged = new LinkedHashMap<String, String>();
        merged.put("os", "pc");
        merged.put("appver", "3.0.18.203152");
        TlsHttp.parseCookieHeader(cookie, merged);

        String csrf = merged.containsKey("__csrf") ? merged.get("__csrf") : "";
        String url = BASE + path + (path.indexOf('?') >= 0 ? "&" : "?")
                + "csrf_token=" + TlsHttp.urlEnc(csrf);

        JSONObject obj;
        try {
            obj = new JSONObject(plainJson);
        } catch (Throwable t) {
            obj = J.obj();
        }
        if (csrf.length() > 0 && !obj.has("csrf_token")) {
            J.put(obj, "csrf_token", csrf);
        }

        WeapiCrypto.Encrypted enc = WeapiCrypto.encrypt(obj.toString());
        String body = "params=" + TlsHttp.urlEnc(enc.params)
                + "&encSecKey=" + TlsHttp.urlEnc(enc.encSecKey);

        Map<String, String> hdrs = new LinkedHashMap<String, String>();
        hdrs.put("Referer", BASE + "/");
        hdrs.put("Origin", BASE);
        hdrs.put("Accept", "application/json, text/plain, */*");

        TlsHttp.Resp resp = TlsHttp.postForm(url, body, hdrs, TlsHttp.joinCookies(merged), true);
        if (collectedCookies != null) {
            collectedCookies.putAll(resp.cookies);
        }
        String text = resp.text().trim();
        if (text.length() == 0) return J.obj();
        return new JSONObject(text);
    }
}
