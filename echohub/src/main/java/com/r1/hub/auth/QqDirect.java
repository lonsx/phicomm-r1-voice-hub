package com.r1.hub.auth;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.net.B64;
import com.r1.hub.net.TlsHttp;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 路径 A：QQ 音乐（{@code pt_3rd_aid=100497308}）直登与直连音乐接口。
 *
 * <p>复刻 {@code r1_control.full.js} / 官方 QQ 网页授权链路：
 *   1) {@code ssl.ptlogin2.qq.com/ptqrshow} 取二维码 PNG 与 {@code qrsig}；
 *   2) {@code hash33(qrsig)} 轮询 {@code ptqrlogin} 解析 {@code ptuiCB(...)}；
 *   3) 跳转 {@code check_sig} + {@code graph.qq.com/oauth2.0/authorize} 换 {@code code}，
 *      再调 {@code u.y.qq.com/cgi-bin/musicu.fcg} {@code QQConnectLogin.LoginServer} 换取
 *      {@code {musicid, musickey}}，格式与老汪 {@code QQMusicClient} 的 {@code qq_cookie} 完全一致。</p>
 */
public final class QqDirect {

    public static final String AID_QQ_MUSIC = "100497308";
    public static final String AID_KUWO_QQ = "100243533";
    private static final String PT_AID = "716027609";
    private static final String PT_DAID = "383";
    private static final String U1_JUMP = "https://graph.qq.com/oauth2.0/login_jump";
    private static final String MUSICU_URL = "https://u.y.qq.com/cgi-bin/musicu.fcg";
    private static final Pattern PTUI_CB = Pattern.compile(
            "ptuiCB\\('([^']*)',\\s*'([^']*)',\\s*'([^']*)',\\s*'([^']*)',\\s*'([^']*)',\\s*'([^']*)'\\)");

    private static final Map<String, QrSession> SESSIONS = new ConcurrentHashMap<String, QrSession>();

    private static final class QrSession {
        final String app;
        final String pt3rdAid;
        final String qrsig;
        final Map<String, String> cookies = new LinkedHashMap<String, String>();

        QrSession(String app, String pt3rdAid, String qrsig, Map<String, String> init) {
            this.app = app;
            this.pt3rdAid = pt3rdAid;
            this.qrsig = qrsig;
            if (init != null) this.cookies.putAll(init);
        }
    }

    private QqDirect() { }

    public static JSONObject qrGet(String app, String pt3rdAid) {
        JSONObject d = J.obj();
        J.put(d, "app", app);
        J.put(d, "pt_3rd_aid", pt3rdAid);
        try {
            String url = "https://ssl.ptlogin2.qq.com/ptqrshow?appid=" + PT_AID
                    + "&e=2&l=M&s=3&d=72&v=4&t=0." + System.currentTimeMillis()
                    + "&daid=" + PT_DAID + "&pt_3rd_aid=" + pt3rdAid;
            Map<String, String> hdrs = new LinkedHashMap<String, String>();
            hdrs.put("Referer", "https://xui.ptlogin2.qq.com/");
            TlsHttp.Resp resp = TlsHttp.get(url, hdrs, "", true);
            String qrsig = resp.cookies.get("qrsig");
            if (resp.code != 200 || resp.body.length < 64 || qrsig == null || qrsig.length() == 0) {
                J.put(d, "available", Boolean.FALSE);
                return J.err("", "E_UPSTREAM", "获取 QQ 登录二维码失败 (HTTP " + resp.code + ")", d);
            }
            SESSIONS.put(qrsig, new QrSession(app, pt3rdAid, qrsig, resp.cookies));
            J.put(d, "available", Boolean.TRUE);
            J.put(d, "image", "data:image/png;base64," + B64.encode(resp.body));
            J.put(d, "qrsig", qrsig);
            J.put(d, "key", qrsig);
            J.put(d, "note", "请使用手机 QQ 扫码并确认授权");
            return J.ok("", d);
        } catch (Throwable t) {
            L.w("QqDirect qrGet 失败 app=" + app + ": " + t);
            J.put(d, "available", Boolean.FALSE);
            return J.err("", "E_UPSTREAM", "直连 QQ 登录失败: " + t.getMessage(), d);
        }
    }

    public static JSONObject qrState(String app, String pt3rdAid, String qrsig) {
        JSONObject d = J.obj();
        J.put(d, "app", app);
        if (qrsig == null || qrsig.trim().length() == 0) {
            J.put(d, "state", "error");
            return J.err("", "E_BAD_ARG", "缺少 qrsig", d);
        }
        qrsig = qrsig.trim();
        QrSession sess = SESSIONS.get(qrsig);
        if (sess == null) {
            Map<String, String> init = new LinkedHashMap<String, String>();
            init.put("qrsig", qrsig);
            sess = new QrSession(app, pt3rdAid, qrsig, init);
            SESSIONS.put(qrsig, sess);
        }
        try {
            long token = hash33(qrsig);
            String url = "https://ssl.ptlogin2.qq.com/ptqrlogin?u1=" + TlsHttp.urlEnc(U1_JUMP)
                    + "&ptqrtoken=" + token
                    + "&ptredirect=0&h=1&t=1&g=1&from_ui=1&ptlang=2052"
                    + "&action=0-0-" + System.currentTimeMillis()
                    + "&js_ver=23111510&js_type=1&login_sig=&pt_uistyle=40"
                    + "&aid=" + PT_AID + "&daid=" + PT_DAID + "&pt_3rd_aid=" + sess.pt3rdAid
                    + "&o1vId=&pt_js_version=v1.48.1";
            Map<String, String> hdrs = new LinkedHashMap<String, String>();
            hdrs.put("Referer", "https://xui.ptlogin2.qq.com/");
            TlsHttp.Resp resp = TlsHttp.get(url, hdrs, TlsHttp.joinCookies(sess.cookies), false);
            sess.cookies.putAll(resp.cookies);

            String body = resp.text();
            Matcher m = PTUI_CB.matcher(body);
            if (!m.find()) {
                J.put(d, "state", "pending");
                J.put(d, "note", "ptqrlogin 返回格式未识别");
                return J.ok("", d);
            }
            String code = m.group(1);
            String jumpUrl = m.group(3);
            String msg = m.group(5);
            String nick = m.group(6);

            String state;
            if ("0".equals(code)) state = "ok";
            else if ("67".equals(code)) state = "scanned";
            else if ("66".equals(code)) state = "pending";
            else state = "expired";

            J.put(d, "state", state);
            J.put(d, "upstream_code", code);
            J.put(d, "msg", msg);
            if (nick.length() > 0) J.put(d, "nick", nick);

            if ("ok".equals(state)) {
                SESSIONS.remove(qrsig);
                finishOAuthLogin(sess, jumpUrl, nick, d);
            }
            return J.ok("", d);
        } catch (Throwable t) {
            J.put(d, "state", "pending");
            J.put(d, "note", "轮询 QQ 状态异常: " + t.getMessage());
            return J.ok("", d);
        }
    }

    private static void finishOAuthLogin(QrSession sess, String checkSigUrl, String nick, JSONObject d) {
        try {
            Map<String, String> hdrs = new LinkedHashMap<String, String>();
            hdrs.put("Referer", "https://xui.ptlogin2.qq.com/");
            if (checkSigUrl != null && checkSigUrl.startsWith("http")) {
                TlsHttp.Resp sigResp = TlsHttp.get(checkSigUrl, hdrs,
                        TlsHttp.joinCookies(sess.cookies), false);
                sess.cookies.putAll(sigResp.cookies);
            }

            String uin = cleanUin(sess.cookies.get("uin"), sess.cookies.get("p_uin"));
            J.put(d, "uid", uin);
            J.put(d, "userid", uin);
            if (nick != null && nick.length() > 0) J.put(d, "nick", nick);

            if (AID_QQ_MUSIC.equals(sess.pt3rdAid)) {
                String pSkey = sess.cookies.get("p_skey");
                if (pSkey == null || pSkey.length() == 0) pSkey = sess.cookies.get("skey");
                long gtk = hash33(pSkey == null ? "" : pSkey, 5381L);
                String redirUri = "https://y.qq.com/portal/wx_redirect.html?login_type=1&surl="
                        + TlsHttp.urlEnc("https://y.qq.com/");
                String form = "response_type=code&client_id=" + AID_QQ_MUSIC
                        + "&redirect_uri=" + TlsHttp.urlEnc(redirUri)
                        + "&scope=get_user_info%2Cget_app_friends&state=state"
                        + "&switch=&from_ptlogin=1&src=1&update_auth=1&openapi=80901010"
                        + "&g_tk=" + gtk + "&auth_time=" + System.currentTimeMillis()
                        + "&ui=" + java.util.UUID.randomUUID().toString().toUpperCase();
                Map<String, String> ah = new LinkedHashMap<String, String>();
                ah.put("Referer", "https://graph.qq.com/oauth2.0/authorize");
                ah.put("Origin", "https://graph.qq.com");
                TlsHttp.Resp authResp = TlsHttp.postForm(
                        "https://graph.qq.com/oauth2.0/authorize", form, ah,
                        TlsHttp.joinCookies(sess.cookies), false);
                sess.cookies.putAll(authResp.cookies);
                String authCode = extractQueryParam(authResp.location, "code");
                if (authCode.length() > 0) {
                    JSONObject cred = exchangeQqMusicCredential(authCode, uin, nick);
                    if (cred != null) {
                        J.put(d, "cookie", cred.toString());
                        String muid = cred.optString("musicid", uin);
                        if (muid.length() > 0) {
                            J.put(d, "uid", muid);
                            J.put(d, "userid", muid);
                        }
                        return;
                    }
                }
                // 退路：即使 musicu 换票被风控拦截，也把网页会话写入供诊断/手动补充 musickey
                JSONObject fallback = J.obj();
                J.put(fallback, "musicid", uin);
                J.put(fallback, "musickey", pSkey == null ? "" : pSkey);
                J.put(fallback, "str_musicid", uin);
                J.put(fallback, "login_type", Integer.valueOf(2));
                J.put(d, "cookie", fallback.toString());
                J.put(d, "note", "已通过 QQ 授权，如歌单需 musickey 可在凭证框补充完整");
            } else {
                // Kuwo QQ OAuth：换取 authCode 并跟随 i.kuwo.cn 回调拿 .kuwo.cn 会话 Cookie（userid/websig）
                try {
                    String pSkey = sess.cookies.get("p_skey");
                    if (pSkey == null || pSkey.length() == 0) pSkey = sess.cookies.get("skey");
                    long gtk = hash33(pSkey == null ? "" : pSkey, 5381L);
                    String kwCallback = "http://i.kuwo.cn/US/platform/qq.jsp?f=web&callbackUrl="
                            + TlsHttp.urlEnc("https://www.kuwo.cn/callback");
                    String form = "response_type=code&client_id=" + AID_KUWO_QQ
                            + "&redirect_uri=" + TlsHttp.urlEnc(kwCallback)
                            + "&scope=get_user_info%2Cadd_share&state=state"
                            + "&switch=&from_ptlogin=1&src=1&update_auth=1&openapi=80901010"
                            + "&g_tk=" + gtk + "&auth_time=" + System.currentTimeMillis()
                            + "&ui=" + java.util.UUID.randomUUID().toString().toUpperCase();
                    Map<String, String> ah = new LinkedHashMap<String, String>();
                    ah.put("Referer", "https://graph.qq.com/oauth2.0/authorize");
                    ah.put("Origin", "https://graph.qq.com");
                    TlsHttp.Resp authResp = TlsHttp.postForm(
                            "https://graph.qq.com/oauth2.0/authorize", form, ah,
                            TlsHttp.joinCookies(sess.cookies), false);
                    sess.cookies.putAll(authResp.cookies);
                    String authCode = extractQueryParam(authResp.location, "code");
                    if (authCode.length() > 0) {
                        String cbUrl = kwCallback + "&code=" + TlsHttp.urlEnc(authCode) + "&state=state";
                        for (int step = 0; step < 6 && cbUrl.length() > 0; step++) {
                            TlsHttp.Resp cb = TlsHttp.get(cbUrl, ah, TlsHttp.joinCookies(sess.cookies), false);
                            sess.cookies.putAll(cb.cookies);
                            if (cb.code >= 300 && cb.code < 400 && cb.location.length() > 0) {
                                cbUrl = new java.net.URL(new java.net.URL(cbUrl), cb.location).toString();
                            } else {
                                break;
                            }
                        }
                    }
                } catch (Throwable ignored) { }

                JSONObject ko = J.obj();
                String kwUid = sess.cookies.get("userid");
                if (kwUid == null || kwUid.length() == 0) kwUid = sess.cookies.get("uid");
                if (kwUid != null && kwUid.length() > 0) {
                    J.put(ko, "userid", kwUid);
                    J.put(d, "uid", kwUid);
                    J.put(d, "userid", kwUid);
                }
                if (sess.cookies.get("websig") != null) J.put(ko, "websig", sess.cookies.get("websig"));
                J.put(ko, "uin", uin);
                J.put(ko, "nick", nick == null ? "" : nick);
                J.put(ko, "p_skey", sess.cookies.get("p_skey") == null ? "" : sess.cookies.get("p_skey"));
                J.put(ko, "skey", sess.cookies.get("skey") == null ? "" : sess.cookies.get("skey"));
                J.put(ko, "raw_cookie", TlsHttp.joinCookies(sess.cookies));
                J.put(d, "cookie", ko.toString());
            }
        } catch (Throwable t) {
            L.w("QqDirect finishOAuthLogin 异常: " + t);
            J.put(d, "note", "QQ 扫码已确认，换取音乐凭证时遇到限制: " + t.getMessage());
        }
    }

    private static JSONObject exchangeQqMusicCredential(String code, String uin, String nick) {
        try {
            JSONObject comm = J.obj();
            J.put(comm, "g_tk", Integer.valueOf(5381));
            J.put(comm, "platform", "yqq");
            J.put(comm, "ct", Integer.valueOf(24));
            J.put(comm, "cv", Integer.valueOf(0));
            JSONObject param = J.obj();
            J.put(param, "code", code);
            JSONObject req = J.obj();
            J.put(req, "module", "QQConnectLogin.LoginServer");
            J.put(req, "method", "QQLogin");
            J.put(req, "param", param);
            JSONObject body = J.obj();
            J.put(body, "comm", comm);
            J.put(body, "req", req);

            Map<String, String> hdrs = new LinkedHashMap<String, String>();
            hdrs.put("Referer", "https://y.qq.com/");
            TlsHttp.Resp r = TlsHttp.postJson(MUSICU_URL, body.toString(), hdrs, "");
            JSONObject jr = new JSONObject(r.text());
            JSONObject rObj = jr.optJSONObject("req");
            JSONObject data = rObj == null ? null : rObj.optJSONObject("data");
            if (data != null && data.optString("musickey", "").length() > 0) {
                if (!data.has("str_musicid") && data.has("musicid")) {
                    J.put(data, "str_musicid", data.optString("musicid", uin));
                }
                if (!data.has("nick") && nick != null && nick.length() > 0) {
                    J.put(data, "nick", nick);
                }
                return data;
            }
        } catch (Throwable t) {
            L.w("exchangeQqMusicCredential 失败: " + t.getMessage());
        }
        return null;
    }

    // ---------------- 给 /direct/qq/* 与 /play 用的直连代理方法 ----------------

    public static JSONObject search(String keyword, int num, String cookieJson) throws Exception {
        int lim = num <= 0 ? 30 : num;
        String url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?w="
                + TlsHttp.urlEnc(keyword == null ? "" : keyword)
                + "&format=json&p=1&n=" + lim + "&cr=1&new_json=1";
        Map<String, String> hdrs = new LinkedHashMap<String, String>();
        hdrs.put("Referer", "https://y.qq.com/");
        TlsHttp.Resp r = TlsHttp.get(url, hdrs, toHttpCookie(cookieJson), true);
        String txt = r.text().trim();
        JSONObject raw = txt.length() == 0 ? J.obj() : new JSONObject(txt);
        JSONObject rData = raw.optJSONObject("data");
        JSONObject rSong = rData == null ? null : rData.optJSONObject("song");
        JSONArray list = rSong == null ? null : rSong.optJSONArray("list");

        JSONArray items = new JSONArray();
        if (list != null) {
            for (int i = 0; i < list.length(); i++) {
                JSONObject s = list.optJSONObject(i);
                if (s != null) items.put(s);
            }
        }
        JSONObject songOut = J.obj();
        J.put(songOut, "items", items);
        JSONObject dataOut = J.obj();
        J.put(dataOut, "song", songOut);
        JSONObject out = J.obj();
        J.put(out, "code", Integer.valueOf(0));
        J.put(out, "data", dataOut);
        return out;
    }

    public static JSONObject getCdnDispatch() {
        JSONArray sip = new JSONArray();
        sip.put("http://ws.stream.qqmusic.qq.com/");
        sip.put("http://aqqmusic.tc.qq.com/");
        JSONObject data = J.obj();
        J.put(data, "sip", sip);
        JSONObject out = J.obj();
        J.put(out, "code", Integer.valueOf(0));
        J.put(out, "data", data);
        return out;
    }

    public static JSONObject songUrl(String mid, String mediaMid, String fileType, String cookieJson)
            throws Exception {
        String uin = cookieField(cookieJson, "musicid", "0");
        String prefix = prefixForFileType(fileType);
        String mmid = (mediaMid == null || mediaMid.length() == 0) ? mid : mediaMid;
        JSONArray songmid = new JSONArray();
        songmid.put(mid);
        JSONArray songtype = new JSONArray();
        songtype.put(0);
        JSONArray filename = new JSONArray();
        filename.put(prefix + mmid + suffixForFileType(fileType));

        JSONObject param = J.obj();
        J.put(param, "guid", "10000");
        J.put(param, "songmid", songmid);
        J.put(param, "songtype", songtype);
        J.put(param, "filename", filename);
        J.put(param, "uin", uin);
        J.put(param, "loginflag", Integer.valueOf(1));
        J.put(param, "platform", "20");

        JSONObject res = musicuCall("vkey.GetVkeyServer", "CgiGetVkey", param, cookieJson);
        JSONObject req = res.optJSONObject("req");
        JSONObject data = req == null ? null : req.optJSONObject("data");
        JSONArray midurlinfo = data == null ? null : data.optJSONArray("midurlinfo");
        String purl = "";
        if (midurlinfo != null && midurlinfo.length() > 0) {
            JSONObject first = midurlinfo.optJSONObject(0);
            if (first != null) purl = first.optString("purl", "");
        }
        JSONArray list = new JSONArray();
        if (purl.length() > 0) {
            JSONObject item = J.obj();
            J.put(item, "purl", purl);
            list.put(item);
        }
        JSONObject inner = J.obj();
        J.put(inner, "data", list);
        JSONObject out = J.obj();
        J.put(out, "code", Integer.valueOf(0));
        J.put(out, "data", inner);
        return out;
    }

    public static JSONObject songDetail(String mid, String cookieJson) throws Exception {
        JSONObject param = J.obj();
        J.put(param, "song_mid", mid);
        return musicuCall("music.pf_song_detail_svr", "get_song_detail_yqq", param, cookieJson);
    }

    public static JSONObject checkExpired(String cookieJson) {
        String key = cookieField(cookieJson, "musickey", "");
        JSONObject data = J.obj();
        J.put(data, "expired", Boolean.valueOf(key.length() == 0));
        JSONObject out = J.obj();
        J.put(out, "code", Integer.valueOf(0));
        J.put(out, "data", data);
        return out;
    }

    private static JSONObject musicuCall(String module, String method, JSONObject param, String cookieJson)
            throws Exception {
        String uid = cookieField(cookieJson, "musicid", "0");
        String mkey = cookieField(cookieJson, "musickey", "");
        long gtk = hash33(mkey, 5381L);
        JSONObject comm = J.obj();
        J.put(comm, "uin", uid);
        J.put(comm, "format", "json");
        J.put(comm, "ct", Integer.valueOf(24));
        J.put(comm, "cv", Integer.valueOf(4747474));
        J.put(comm, "g_tk", Long.valueOf(gtk));
        J.put(comm, "platform", "yqq");
        JSONObject req = J.obj();
        J.put(req, "module", module);
        J.put(req, "method", method);
        J.put(req, "param", param);
        JSONObject body = J.obj();
        J.put(body, "comm", comm);
        J.put(body, "req", req);

        Map<String, String> hdrs = new LinkedHashMap<String, String>();
        hdrs.put("Referer", "https://y.qq.com/");
        String ck = toHttpCookie(cookieJson);
        TlsHttp.Resp r = TlsHttp.postJson(MUSICU_URL, body.toString(), hdrs, ck);
        String txt = r.text().trim();
        return txt.length() == 0 ? J.obj() : new JSONObject(txt);
    }

    public static long hash33(String s) {
        return hash33(s, 0L);
    }

    public static long hash33(String s, long init) {
        if (s == null) return init & 0x7fffffffL;
        long h = init;
        for (int i = 0; i < s.length(); i++) {
            h += (h << 5) + s.charAt(i);
        }
        return h & 0x7fffffffL;
    }

    static String cookieField(String cookieJson, String field, String defVal) {
        if (cookieJson == null || cookieJson.trim().length() == 0) return defVal;
        String s = cookieJson.trim();
        if (s.startsWith("{")) {
            try {
                String v = new JSONObject(s).optString(field, defVal);
                return v.length() == 0 ? defVal : v;
            } catch (Throwable ignore) { }
        }
        Map<String, String> map = new LinkedHashMap<String, String>();
        TlsHttp.parseCookieHeader(s, map);
        String v = map.get(field);
        return (v == null || v.length() == 0) ? defVal : v;
    }

    public static String toHttpCookie(String cookieJson) {
        if (cookieJson == null || cookieJson.trim().length() == 0) return "";
        String s = cookieJson.trim();
        if (!s.startsWith("{")) return s;
        try {
            JSONObject o = new JSONObject(s);
            Map<String, String> map = new LinkedHashMap<String, String>();
            String rawCk = o.optString("raw_cookie", "");
            if (rawCk.length() > 0 && !"null".equals(rawCk)) {
                TlsHttp.parseCookieHeader(rawCk, map);
            }
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                if ("raw_cookie".equals(k) || "cookie".equals(k)) continue;
                String v = o.optString(k, "");
                if (v.length() > 0 && !"null".equals(v)) map.put(k, v);
            }
            if (o.has("musicid")) map.put("uin", o.optString("musicid", ""));
            if (o.has("musickey")) map.put("qqmusic_key", o.optString("musickey", ""));
            return TlsHttp.joinCookies(map);
        } catch (Throwable t) {
            return s;
        }
    }

    private static String cleanUin(String a, String b) {
        String u = (a != null && a.length() > 0) ? a : (b == null ? "" : b);
        if (u.startsWith("o") || u.startsWith("0")) {
            u = u.replaceFirst("^[o0]+", "");
        }
        return u;
    }

    private static String extractQueryParam(String url, String key) {
        if (url == null) return "";
        int q = url.indexOf('?');
        if (q < 0) return "";
        String[] pairs = url.substring(q + 1).split("&");
        for (int i = 0; i < pairs.length; i++) {
            int eq = pairs[i].indexOf('=');
            if (eq > 0 && key.equals(pairs[i].substring(0, eq))) {
                return pairs[i].substring(eq + 1);
            }
        }
        return "";
    }

    private static String prefixForFileType(String ft) {
        if ("7".equals(ft)) return "F000";
        if ("14".equals(ft)) return "M800";
        if ("12".equals(ft)) return "M500";
        return "C400";
    }

    private static String suffixForFileType(String ft) {
        if ("7".equals(ft)) return ".flac";
        if ("14".equals(ft) || "12".equals(ft)) return ".mp3";
        return ".m4a";
    }
}
