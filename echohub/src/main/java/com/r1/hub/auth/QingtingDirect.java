package com.r1.hub.auth;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.net.B64;
import com.r1.hub.net.TlsHttp;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 蜻蜓 FM 扫码直登与用户态接口（纯 Java 实现，对齐 {@link XimalayaDirect}）。
 *
 * <p>协议来源：{@code www.qingting.fm} 生产前端链路：
 *   1. 取码：{@code GET https://user.qingting.fm/u2/api/v4/users/qrcode/generate}（保存 {@code qr_skey} Cookie 并拉取二维码 PNG）
 *   2. 轮询：{@code GET https://user.qingting.fm/u2/api/v4/users/qrcode/status_query?code_id=<id>}（携带 {@code qr_skey}）
 *   3. 资料：{@code GET https://user.qingting.fm/u2/api/v4/user/<qingting_id>}
 *   4. 收藏：{@code GET https://webbff.qingting.fm/www/favchannel?qingting_id=<id>&access_token=<tok>}</p>
 */
public final class QingtingDirect {

    private static final int TIMEOUT_MS = 10000;
    private static final long QR_TTL_MS = 10 * 60 * 1000L;
    private static final String USER_HOST = "https://user.qingting.fm";
    private static final String BFF_HOST = "https://webbff.qingting.fm/www";

    private static final Map<String, QrSession> QR_SESSIONS = new LinkedHashMap<String, QrSession>();

    private static final class QrSession {
        final long createdAt;
        final Map<String, String> cookies = new LinkedHashMap<String, String>();

        QrSession(long createdAt, Map<String, String> initial) {
            this.createdAt = createdAt;
            if (initial != null) this.cookies.putAll(initial);
        }
    }

    private QingtingDirect() { }

    private static Map<String, String> baseHeaders() {
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36");
        h.put("Referer", "https://www.qingting.fm/");
        h.put("Origin", "https://www.qingting.fm");
        return h;
    }

    /** 蜻蜓 FM 扫码第一步：生成二维码并保存 qr_skey 会话 */
    public static JSONObject qrGet() {
        JSONObject d = J.obj();
        J.put(d, "app", "qingting");
        J.put(d, "appName", "蜻蜓 FM");
        try {
            TlsHttp.Resp r = TlsHttp.request("GET",
                    USER_HOST + "/u2/api/v4/users/qrcode/generate",
                    null, null, baseHeaders(), "", true, TIMEOUT_MS);
            if (r.code < 200 || r.code >= 400) {
                J.put(d, "available", Boolean.FALSE);
                return J.err("", "E_UPSTREAM", "获取蜻蜓 FM 二维码失败 HTTP " + r.code, d);
            }
            JSONObject jo = new JSONObject(r.text().trim());
            if (jo.optInt("errorno", -1) != 0) {
                J.put(d, "available", Boolean.FALSE);
                return J.err("", "E_UPSTREAM",
                        jo.optString("errormsg", "获取蜻蜓 FM 二维码失败"), d);
            }
            JSONObject data = jo.optJSONObject("data");
            String codeId = data == null ? "" : data.optString("code_id", "").trim();
            String qrUrl = data == null ? "" : data.optString("qrcode_url", "").trim();
            if (codeId.length() == 0 || qrUrl.length() == 0) {
                J.put(d, "available", Boolean.FALSE);
                return J.err("", "E_UPSTREAM", "蜻蜓 FM 未返回有效二维码参数", d);
            }
            TlsHttp.Resp imgResp = TlsHttp.request("GET", qrUrl, null, null, baseHeaders(), "", true, TIMEOUT_MS);
            if (imgResp.code < 200 || imgResp.code >= 400 || imgResp.body == null || imgResp.body.length == 0) {
                J.put(d, "available", Boolean.FALSE);
                return J.err("", "E_UPSTREAM", "下载蜻蜓 FM 二维码图片失败", d);
            }
            String dataUri = "data:image/png;base64," + B64.encode(imgResp.body);

            long now = System.currentTimeMillis();
            synchronized (QR_SESSIONS) {
                Iterator<Map.Entry<String, QrSession>> it = QR_SESSIONS.entrySet().iterator();
                while (it.hasNext()) {
                    if (now - it.next().getValue().createdAt > QR_TTL_MS) it.remove();
                }
                QR_SESSIONS.put(codeId, new QrSession(now, r.cookies));
            }
            J.put(d, "available", Boolean.TRUE);
            J.put(d, "image", dataUri);
            J.put(d, "qrurl", qrUrl);
            J.put(d, "qrsig", codeId);
            J.put(d, "key", codeId);
            J.put(d, "note", "请打开手机蜻蜓 FM App 扫一扫确认登录");
            return J.ok("", d);
        } catch (Throwable t) {
            L.w("QingtingDirect qrGet 失败: " + t.getMessage());
            J.put(d, "available", Boolean.FALSE);
            return J.err("", "E_UPSTREAM", "直连蜻蜓 FM 取码失败: " + t.getMessage(), d);
        }
    }

    /** 蜻蜓 FM 扫码第二步：携带 qr_skey 轮询扫码状态 */
    public static JSONObject qrState(String codeId) {
        JSONObject d = J.obj();
        J.put(d, "app", "qingting");
        String qid = codeId == null ? "" : codeId.trim();
        if (qid.length() == 0) {
            J.put(d, "state", "error");
            return J.err("", "E_BAD_ARG", "缺少二维码 code_id/key", d);
        }
        Map<String, String> jar = new LinkedHashMap<String, String>();
        synchronized (QR_SESSIONS) {
            QrSession sess = QR_SESSIONS.get(qid);
            if (sess != null) jar.putAll(sess.cookies);
        }
        try {
            TlsHttp.Resp r = TlsHttp.request("GET",
                    USER_HOST + "/u2/api/v4/users/qrcode/status_query?code_id=" + TlsHttp.urlEnc(qid),
                    null, null, baseHeaders(), TlsHttp.joinCookies(jar), true, TIMEOUT_MS);
            jar.putAll(r.cookies);
            synchronized (QR_SESSIONS) {
                QrSession sess = QR_SESSIONS.get(qid);
                if (sess != null) {
                    sess.cookies.clear();
                    sess.cookies.putAll(jar);
                }
            }
            JSONObject parsed = parseStatusResponse(r.text());
            String st = parsed.optString("state", "pending");
            if ("ok".equals(st)) {
                String uid = parsed.optString("uid", "");
                String nick = "";
                if (uid.length() > 0) {
                    JSONObject acct = fetchUserInfo(uid);
                    if (acct != null && acct.optString("nick", "").length() > 0) {
                        nick = acct.optString("nick", "");
                    }
                }
                synchronized (QR_SESSIONS) { QR_SESSIONS.remove(qid); }
                J.put(d, "state", "ok");
                J.put(d, "cookie", parsed.optString("cookie", ""));
                J.put(d, "uid", uid);
                J.put(d, "userid", uid);
                J.put(d, "nick", nick);
                return J.ok("", d);
            }
            J.put(d, "state", st);
            J.put(d, "msg", parsed.optString("msg", ""));
            return J.ok("", d);
        } catch (Throwable t) {
            J.put(d, "state", "pending");
            J.put(d, "msg", "轮询异常，将继续重试: " + t.getMessage());
            return J.ok("", d);
        }
    }

    /** 解析蜻蜓 status_query JSON 响应，便于单测 */
    public static JSONObject parseStatusResponse(String rawJson) {
        JSONObject out = J.obj();
        if (rawJson == null || rawJson.trim().length() == 0) {
            J.put(out, "state", "pending");
            return out;
        }
        try {
            JSONObject jo = new JSONObject(rawJson.trim());
            int err = jo.optInt("errorno", -1);
            if (err != 0) {
                J.put(out, "state", "expired");
                J.put(out, "msg", jo.optString("errormsg", "二维码已失效"));
                return out;
            }
            JSONObject data = jo.optJSONObject("data");
            String qst = data == null ? "" : data.optString("qrcode_status", "").trim().toLowerCase();
            if ("authorize".equals(qst)) {
                String qtId = data.optString("qingting_id", "").trim();
                String accTok = data.optString("access_token", "").trim();
                String refTok = data.optString("refresh_token", "").trim();
                long expSec = data.optLong("expires_in", 0L);
                JSONObject cred = J.obj();
                J.put(cred, "qingting_id", qtId);
                J.put(cred, "access_token", accTok);
                if (refTok.length() > 0) J.put(cred, "refresh_token", refTok);
                if (expSec > 0L) {
                    J.put(cred, "expires_at", Long.valueOf(System.currentTimeMillis() + expSec * 1000L));
                }
                J.put(out, "state", "ok");
                J.put(out, "uid", qtId);
                J.put(out, "cookie", cred.toString());
                return out;
            }
            if ("scanning".equals(qst)) {
                J.put(out, "state", "scanned");
                J.put(out, "msg", "已扫码，请在手机蜻蜓 FM 确认");
                return out;
            }
            if ("expire".equals(qst)) {
                J.put(out, "state", "expired");
                J.put(out, "msg", "二维码已失效");
                return out;
            }
            J.put(out, "state", "pending");
            J.put(out, "msg", "等待扫码");
            return out;
        } catch (Throwable t) {
            J.put(out, "state", "pending");
            return out;
        }
    }

    public static JSONObject fetchUserInfo(String qtId) {
        JSONObject out = J.obj();
        if (qtId == null || qtId.trim().length() == 0) return out;
        try {
            TlsHttp.Resp r = TlsHttp.request("GET",
                    USER_HOST + "/u2/api/v4/user/" + TlsHttp.urlEnc(qtId.trim()),
                    null, null, baseHeaders(), "", true, TIMEOUT_MS);
            if (r.code >= 200 && r.code < 400) {
                JSONObject jo = new JSONObject(r.text().trim());
                JSONObject data = jo.optJSONObject("data");
                if (data != null) {
                    String nick = data.optString("username", data.optString("nick_name", "")).trim();
                    J.put(out, "valid", Boolean.TRUE);
                    J.put(out, "uid", qtId.trim());
                    J.put(out, "nick", nick);
                }
            }
        } catch (Throwable ignore) { }
        return out;
    }

    /** 解析已保存的蜻蜓凭证（JSON 或 Cookie KV 格式），返回 {qingting_id, access_token} */
    public static JSONObject parseCreds(String raw) {
        JSONObject out = J.obj();
        if (raw == null || raw.trim().length() == 0) return out;
        String s = raw.trim();
        if (s.startsWith("{")) {
            try {
                JSONObject jo = new JSONObject(s);
                J.put(out, "qingting_id", jo.optString("qingting_id", jo.optString("uid", "")).trim());
                J.put(out, "access_token", jo.optString("access_token", "").trim());
                return out;
            } catch (Throwable ignore) { }
        }
        Map<String, String> kv = new LinkedHashMap<String, String>();
        TlsHttp.parseCookieHeader(s, kv);
        String qtId = kv.containsKey("qingting_id") ? kv.get("qingting_id") : kv.get("uat");
        String tok = kv.containsKey("access_token") ? kv.get("access_token") : kv.get("accessToken");
        J.put(out, "qingting_id", qtId == null ? "" : qtId.trim());
        J.put(out, "access_token", tok == null ? "" : tok.trim());
        return out;
    }

    public static JSONObject fetchAccount(String cookie) {
        JSONObject creds = parseCreds(cookie);
        String qtId = creds.optString("qingting_id", "");
        String tok = creds.optString("access_token", "");
        if (qtId.length() == 0 || tok.length() == 0) {
            return J.obj();
        }
        return fetchUserInfo(qtId);
    }

    /** 拉取用户蜻蜓账号收藏电台/专辑（user.fav -> favchannel） */
    public static JSONArray fetchFavChannels(String cookie) {
        JSONObject creds = parseCreds(cookie);
        String qtId = creds.optString("qingting_id", "");
        String tok = creds.optString("access_token", "");
        if (qtId.length() == 0 || tok.length() == 0) return new JSONArray();
        try {
            String u = BFF_HOST + "/favchannel?qingting_id=" + TlsHttp.urlEnc(qtId)
                    + "&access_token=" + TlsHttp.urlEnc(tok);
            TlsHttp.Resp r = TlsHttp.request("GET", u, null, null, baseHeaders(), "", true, TIMEOUT_MS);
            if (r.code >= 200 && r.code < 400) {
                return parseFavChannels(r.text());
            }
        } catch (Throwable t) {
            L.w("QingtingDirect fetchFavChannels 失败: " + t.getMessage());
        }
        return new JSONArray();
    }

    public static JSONArray parseFavChannels(String rawJson) {
        JSONArray out = new JSONArray();
        if (rawJson == null || rawJson.trim().length() == 0) return out;
        try {
            JSONObject jo = new JSONObject(rawJson.trim());
            JSONArray radios = jo.optJSONArray("favRadio");
            if (radios == null) {
                JSONObject d = jo.optJSONObject("data");
                if (d != null) radios = d.optJSONArray("favRadio");
            }
            if (radios != null) {
                for (int i = 0; i < radios.length(); i++) {
                    JSONObject it = radios.optJSONObject(i);
                    if (it == null) continue;
                    String id = String.valueOf(it.has("channel_id") ? it.opt("channel_id") : it.opt("id")).trim();
                    String title = it.optString("channel_name", it.optString("title", "")).trim();
                    if (id.length() == 0 || "null".equals(id) || title.length() == 0) continue;
                    JSONObject row = J.obj();
                    J.put(row, "id", id);
                    J.put(row, "title", title);
                    J.put(row, "category", "我的蜻蜓收藏");
                    J.put(row, "description", it.optString("program_name", ""));
                    J.put(row, "url", "http://lhttp.qingting.fm/live/" + id + "/64k.mp3");
                    J.put(row, "fallbackUrl", "http://lhttp.qtfm.cn/live/" + id + "/64k.mp3");
                    J.put(row, "source", "qingting_fav");
                    J.put(row, "sourceName", "蜻蜓收藏");
                    out.put(row);
                }
            }
        } catch (Throwable ignore) { }
        return out;
    }
}
