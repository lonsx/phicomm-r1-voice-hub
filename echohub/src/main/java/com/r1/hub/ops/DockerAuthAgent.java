package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.auth.QrGen;
import com.r1.hub.net.B64;
import com.r1.hub.net.TlsHttp;
import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 路径 B：Docker 在线音源服务（NeteaseCloudMusicApi / QQMusicApi）的扫码与连通性探测。
 *
 * <p>协议对齐老汪 {@code NetEaseMusicClient} 与 {@code QQMusicClient}：
 * 1) 网易云 Docker：{@code /login/qr/key} → {@code /login/qr/create?key=...&qrimg=true} →
 *    {@code /login/qr/check?key=...}（800 过期 / 801 待扫 / 802 已扫待确认 / 803 登录成功带 cookie）。
 * 2) QQ 音乐 Docker：{@code /login/qrcode/<qq|wx>} → {@code /login/qrcode/<type>/status?identifier=...}
 *    （{@code data.event=="done"} 带 {@code data.credential} 完整 JSON）。
 * 3) 扫码成功后自动把 {@code cookie} / {@code credential} 持久化到 {@code ConfigAgent} 并同步到
 *    device 侧 {@code WebConfig}，因为老汪的 {@code NetEaseMusicClient} / {@code QQMusicClient}
 *    会随每次请求发送 cookie。</p>
 */
public final class DockerAuthAgent {

    private static final int TIMEOUT_MS = 8000;

    private DockerAuthAgent() { }

    public static void install(OpRouter r) {

        r.register("auth.docker.qr.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String app = args.optString("app", "netease").trim();
                String base = normBase(args.optString("url", ""));
                JSONObject d = J.obj();
                J.put(d, "app", app);
                J.put(d, "url", base);

                if (base.length() == 0) {
                    J.put(d, "note", "未填写在线音源服务地址");
                    return J.err("", "E_NO_SERVICE", "未填写在线音源服务地址", d);
                }

                if (isGoMusic(app, args)) {
                    String gmSrc = goMusicQrSrc(app);
                    JSONObject res = post(base, "/api/v1/system/qr_login/" + enc(gmSrc), "");
                    JSONObject data = res == null ? null : res.optJSONObject("data");
                    String key = pick(res, "key");
                    String imgUrl = pick(res, "image_url", "img", "qrimg");
                    String qrUrl = pick(res, "url", "qrurl");
                    if (data != null && res.optInt("code", 0) == 200 && key.length() > 0) {
                        J.put(d, "key", key);
                        J.put(d, "qrsig", key);
                        J.put(d, "protocol", "gomusic");
                        String img = resolveGoMusicQrImage(imgUrl, qrUrl);
                        if (img.length() > 0) {
                            attachQrImage(d, img);
                            J.put(d, "note", "聚合音源二维码已就绪，请用手机 App 扫码确认");
                            return J.ok("", d);
                        }
                    }
                    J.put(d, "note", res == null ? ("无法连接聚合服务 " + base) : res.optString("msg", "获取聚合扫码失败"));
                    return J.err("", "E_UPSTREAM", d.optString("note", "取二维码失败"), d);
                }

                if (isXimalayaApp(app)) {
                    JSONObject q = get(base, "/api/ab/qr/get");
                    String key = pick(q, "key", "qrId");
                    String img = pick(q, "qr_base64", "img", "image");
                    if (q != null && q.optBoolean("ok", false) && key.length() > 0 && img.length() > 0) {
                        J.put(d, "key", key);
                        J.put(d, "qrsig", key);
                        J.put(d, "protocol", "ximalaya");
                        attachQrImage(d, img);
                        J.put(d, "note", "喜马拉雅二维码已就绪，请用手机 App 扫码确认");
                        return J.ok("", d);
                    }
                    J.put(d, "note", q == null
                            ? ("无法连接喜马拉雅服务 " + base)
                            : q.optString("msg", q.optString("error", "获取喜马拉雅二维码失败，请检查 r1-ximalaya 版本")));
                    return J.err("", "E_UPSTREAM", d.optString("note", "取二维码失败"), d);
                }

                if (isKuwoApp(app)) {
                    boolean wx = "kuwo_wx".equalsIgnoreCase(app);
                    JSONObject q = get(base, wx ? "/login/qr/wx" : "/login/qr/qq");
                    String key = pick(q, "key", "qrsig", "identifier");
                    String img = pick(q, "qr_base64", "img", "image");
                    if (q != null && q.optBoolean("ok", false) && key.length() > 0 && img.length() > 0) {
                        J.put(d, "key", key);
                        J.put(d, "qrsig", key);
                        J.put(d, "protocol", "kuwo");
                        attachQrImage(d, img);
                        J.put(d, "note", wx ? "酷我微信二维码已就绪，请用手机微信扫码确认" : "酷我 QQ 二维码已就绪，请用手机 QQ 扫码确认");
                        return J.ok("", d);
                    }
                    J.put(d, "note", q == null
                            ? ("无法连接酷我服务 " + base)
                            : q.optString("msg", "获取酷我二维码失败，请升级 r1-kuwo-api 容器"));
                    return J.err("", "E_UPSTREAM", d.optString("note", "取酷我二维码失败"), d);
                }

                if (isQqApp(app)) {
                    String loginType = "wx".equalsIgnoreCase(app) ? "wx" : "qq";
                    JSONObject q = get(base, "/login/qrcode/" + loginType);
                    String ident = pick(q, "identifier", "key", "unikey");
                    String img = pick(q, "img", "qrimg", "qrurl", "image");
                    if (ident.length() > 0 && img.length() > 0) {
                        J.put(d, "key", ident);
                        J.put(d, "qrsig", ident);
                        attachQrImage(d, img);
                        J.put(d, "note", "QQ 音乐服务二维码已就绪，请扫码确认");
                        return J.ok("", d);
                    }
                    J.put(d, "note", "QQ 音乐服务未返回有效二维码，请检查 r1-qq-api 服务状态");
                    return J.err("", "E_UPSTREAM", d.optString("note", "取 QQ 二维码失败"), d);
                }

                long ts = System.currentTimeMillis();
                JSONObject k = get(base, "/login/qr/key?t=" + ts);
                String key = pick(k, "unikey", "key", "identifier");
                if (key.length() == 0) {
                    J.put(d, "note", "服务可达但未返回二维码 key，请检查服务类型与地址");
                    return J.err("", "E_UPSTREAM", "取二维码 key 失败", d);
                }
                J.put(d, "key", key);
                J.put(d, "qrsig", key);

                JSONObject q = get(base, "/login/qr/create?key=" + enc(key) + "&qrimg=true&t=" + ts);
                String qrimg = pick(q, "qrimg", "img", "image");
                String qrurl = pick(q, "qrurl", "url");
                if (qrimg.length() == 0 && qrurl.length() == 0) {
                    J.put(d, "note", "取到 key 但生成二维码失败");
                    return J.err("", "E_UPSTREAM", "生成二维码失败", d);
                }
                if (qrimg.length() > 0) {
                    attachQrImage(d, qrimg);
                } else {
                    J.put(d, "qrurl", qrurl);
                    J.put(d, "image", QrGen.toPngDataUri(qrurl, 6, 4));
                }
                J.put(d, "note", "二维码已获取，请用手机 App 扫描确认");
                L.i("docker 扫码二维码已取到 app=" + app + " base=" + base);
                return J.ok("", d);
            }
        });

        r.register("auth.docker.qr.state", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String app = args.optString("app", "netease").trim();
                String base = normBase(args.optString("url", ""));
                String key = args.optString("key", args.optString("qrsig", "")).trim();
                JSONObject d = J.obj();
                J.put(d, "app", app);

                if (base.length() == 0 || key.length() == 0) {
                    J.put(d, "state", "error");
                    J.put(d, "msg", base.length() == 0 ? "未填写在线音源服务地址" : "缺少 key");
                    return J.err("", "E_BAD_ARG", d.optString("msg", ""), d);
                }

                if (isGoMusic(app, args)) {
                    String gmSrc = goMusicQrSrc(app);
                    JSONObject res = get(base, "/api/v1/system/qr_login/" + enc(gmSrc) + "?key=" + enc(key));
                    if (res == null) {
                        J.put(d, "state", "pending");
                        J.put(d, "note", "服务暂时未应答，稍后重试");
                        return J.ok("", d);
                    }
                    JSONObject data = res.optJSONObject("data");
                    String st = data == null ? "" : data.optString("status", "").toLowerCase();
                    String msg = data == null ? res.optString("msg", "") : data.optString("message", "");
                    String state;
                    if ("success".equals(st)) state = "ok";
                    else if ("scanned".equals(st)) state = "scanned";
                    else if ("waiting".equals(st) || "pending".equals(st) || st.length() == 0) state = "pending";
                    else state = "expired";
                    J.put(d, "state", state);
                    if (msg.length() > 0) J.put(d, "msg", msg);
                    if ("ok".equals(state) && data != null) {
                        String cookie = data.optString("cookie", "");
                        JSONObject extra = data.optJSONObject("extra");
                        String nick = extra != null ? extra.optString("nick", extra.optString("nickname", "")) : "";
                        String uid = extra != null ? extra.optString("uid", extra.optString("musicid", "")) : "";
                        if (uid.length() == 0) uid = "已授权";
                        String canon = AuthAgent.canonicalSrc(gmSrc);
                        AuthAgent.persistLogin(canon, cookie, nick, uid, null);
                        if (cookie.length() > 0) J.put(d, "cookie", cookie);
                        if (nick.length() > 0) J.put(d, "nick", nick);
                        J.put(d, "uid", uid);
                    }
                    return J.ok("", d);
                }

                if (isXimalayaApp(app)) {
                    JSONObject q = get(base, "/api/ab/qr/state?key=" + enc(key));
                    if (q == null) {
                        J.put(d, "state", "pending");
                        J.put(d, "note", "喜马拉雅服务暂时未应答，稍后重试");
                        return J.ok("", d);
                    }
                    String st = q.optString("state", "pending");
                    J.put(d, "state", st);
                    String msg = q.optString("msg", "");
                    if (msg.length() > 0) J.put(d, "msg", msg);
                    String nick = q.optString("nick", "");
                    String uid = q.optString("uid", "");
                    if (nick.length() > 0) J.put(d, "nick", nick);
                    if (uid.length() > 0) J.put(d, "uid", uid);
                    if ("ok".equals(st)) {
                        String cookie = q.optString("cookie", "");
                        if (cookie.length() > 0) {
                            AuthAgent.persistLogin("ximalaya", cookie, nick, uid, null);
                            J.put(d, "cookie", cookie);
                        }
                    }
                    return J.ok("", d);
                }

                if (isKuwoApp(app)) {
                    JSONObject q = get(base, "/login/qr/state?key=" + enc(key));
                    if (q == null) {
                        J.put(d, "state", "pending");
                        J.put(d, "note", "酷我服务暂时未应答，稍后重试");
                        return J.ok("", d);
                    }
                    String st = q.optString("state", "pending");
                    J.put(d, "state", st);
                    String msg = q.optString("msg", "");
                    if (msg.length() > 0) J.put(d, "msg", msg);
                    String nick = q.optString("nick", "");
                    String uid = q.optString("uid", "");
                    if (nick.length() > 0) J.put(d, "nick", nick);
                    if (uid.length() > 0) J.put(d, "uid", uid);
                    if ("ok".equals(st)) {
                        String cookie = q.optString("cookie", "");
                        AuthAgent.persistLogin("kuwo", cookie, nick, uid, "docker");
                        if (cookie.length() > 0) J.put(d, "cookie", cookie);
                    }
                    return J.ok("", d);
                }

                if (isQqApp(app)) {
                    String loginType = "wx".equalsIgnoreCase(app) ? "wx" : "qq";
                    JSONObject q = get(base, "/login/qrcode/" + loginType
                            + "/status?identifier=" + enc(key));
                    if (q != null) {
                        JSONObject data = q.optJSONObject("data");
                        String ev = data == null ? q.optString("event", "") : data.optString("event", "");
                        boolean hasEvent = data != null ? data.has("event") : q.has("event");
                        int evInt = data != null ? data.optInt("event", Integer.MIN_VALUE) : q.optInt("event", Integer.MIN_VALUE);
                        boolean isDone = data != null && data.optBoolean("done", false);
                        if (ev.length() > 0 || hasEvent || isDone) {
                            String state;
                            if ("done".equalsIgnoreCase(ev) || isDone || (hasEvent && evInt == 0)) state = "ok";
                            else if ("scan".equalsIgnoreCase(ev) || "scanned".equalsIgnoreCase(ev) || (hasEvent && evInt == 2)) state = "scanned";
                            else if ("wait".equalsIgnoreCase(ev) || "pending".equalsIgnoreCase(ev) || (hasEvent && evInt == 1)) state = "pending";
                            else state = "expired";
                            J.put(d, "state", state);
                            J.put(d, "msg", ev.length() > 0 ? ev : state);
                            if ("ok".equals(state) && data != null) {
                                JSONObject cred = data.optJSONObject("credential");
                                String credStr = cred != null ? cred.toString() : data.optString("cookie", "");
                                String uid = cred != null ? cred.optString("musicid", cred.optString("str_musicid", "")) : "";
                                String nick = cred != null ? cred.optString("nick", "") : "";
                                if (credStr.length() > 0) {
                                    AuthAgent.persistLogin("qq", credStr, nick, uid, "docker");
                                    J.put(d, "cookie", credStr);
                                }
                                if (nick.length() > 0) J.put(d, "nick", nick);
                                if (uid.length() > 0) J.put(d, "uid", uid);
                            }
                            return J.ok("", d);
                        }
                    }
                }

                JSONObject resp = get(base, "/login/qr/check?key=" + enc(key) + "&t=" + System.currentTimeMillis());
                if (resp == null) {
                    J.put(d, "state", "pending");
                    J.put(d, "note", "服务暂时未应答，稍后重试");
                    return J.ok("", d);
                }
                int code = resp.optInt("code", 0);
                String state;
                if (code == 803) state = "ok";
                else if (code == 802) state = "scanned";
                else if (code == 801) state = "pending";
                else state = "expired";

                J.put(d, "state", state);
                J.put(d, "upstream_code", Integer.valueOf(code));
                J.put(d, "msg", resp.optString("message", resp.optString("msg", "")));
                String nick = pick(resp, "nickname", "nick", "name");
                if (nick.length() > 0) J.put(d, "nick", nick);
                if ("ok".equals(state)) {
                    String cookie = pick(resp, "cookie");
                    String uid = pick(resp, "userId", "uid");
                    if (cookie.length() > 0) {
                        String src = isQqApp(app) ? "qq" : "netease";
                        AuthAgent.persistLogin(src, cookie, nick, uid, "docker");
                        J.put(d, "cookie", cookie);
                    }
                }
                return J.ok("", d);
            }
        });

        r.register("auth.docker.ping", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String app = args.optString("app", "netease").trim();
                String base = normBase(args.optString("url", ""));
                JSONObject d = J.obj();
                J.put(d, "url", base);
                if (base.length() == 0) {
                    return J.err("", "E_NO_SERVICE", "未填写在线音源服务地址", d);
                }
                if (isLxServer(app, args)) {
                    String user = args.optString("user", ConfigAgent.getStr("music.agg.user")).trim();
                    String token = args.optString("token", ConfigAgent.getStr("music.agg.token")).trim();
                    return lxSelfTest(base, user, token);
                }
                if ("agg".equalsIgnoreCase(app) || "gomusic".equalsIgnoreCase(app) || isGoMusic(app, args)) {
                    JSONObject q = get(base, "/api/v1/system/qr_login/sources");
                    JSONArray srcArr = q == null ? null : q.optJSONArray("data");
                    boolean ok = q != null && q.optInt("code", 0) == 200 && srcArr != null;
                    J.put(d, "reachable", Boolean.valueOf(ok));
                    J.put(d, "qr_supported", Boolean.valueOf(ok && srcArr.length() > 0));
                    J.put(d, "protocol", "gomusic");
                    if (srcArr != null) J.put(d, "qr_sources", srcArr);
                    if (!ok) {
                        J.put(d, "note", "连不上聚合音乐 API：" + base);
                        return J.err("", "E_UPSTREAM", "连不上 " + base, d);
                    }
                    return J.ok("", d);
                }
                if (isKuwoApp(app) || isXimalayaApp(app)) {
                    JSONObject h = get(base, "/health");
                    boolean ok = h != null && h.optBoolean("ok", false);
                    boolean isXm = isXimalayaApp(app);
                    J.put(d, "reachable", Boolean.valueOf(ok));
                    J.put(d, "qr_supported", Boolean.valueOf(ok && (isXm || h.optBoolean("qr_supported", false))));
                    if (!ok) {
                        J.put(d, "note", (isXm ? "连不上喜马拉雅服务 " : "连不上酷我服务 ") + base);
                        return J.err("", "E_UPSTREAM", "连不上 " + base, d);
                    }
                    return J.ok("", d);
                }
                if (isQqApp(app)) {
                    JSONObject q = get(base, "/recommend/get_recommend_newsong");
                    boolean ok = q != null;
                    J.put(d, "reachable", Boolean.valueOf(ok));
                    J.put(d, "qr_supported", Boolean.valueOf(ok));
                    if (!ok) return J.err("", "E_UPSTREAM", "连不上 QQ 音乐服务 " + base, d);
                    return J.ok("", d);
                }
                JSONObject k = get(base, "/login/qr/key?t=" + System.currentTimeMillis());
                boolean ok = k != null;
                J.put(d, "reachable", Boolean.valueOf(ok));
                J.put(d, "qr_supported", Boolean.valueOf(ok && pick(k, "unikey", "key").length() > 0));
                if (!ok) return J.err("", "E_UPSTREAM", "连不上 " + base, d);
                return J.ok("", d);
            }
        });

        r.register("music.lx.test", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String base = normBase(args.optString("url", ConfigAgent.getStr("music.agg.api")));
                JSONObject d = J.obj();
                J.put(d, "url", base);
                if (base.length() == 0) {
                    return J.err("", "E_NO_SERVICE", "未填写落雪服务地址（如 http://192.168.1.12:9527）", d);
                }
                String user = args.optString("user", ConfigAgent.getStr("music.agg.user")).trim();
                String token = args.optString("token", ConfigAgent.getStr("music.agg.token")).trim();
                return lxSelfTest(base, user, token);
            }
        });
    }

    private static boolean isQqApp(String app) {
        return "qq".equalsIgnoreCase(app) || "qqmusic".equalsIgnoreCase(app) || "wx".equalsIgnoreCase(app);
    }

    private static boolean isKuwoApp(String app) {
        return "kuwo".equalsIgnoreCase(app) || "kuwo_qq".equalsIgnoreCase(app)
                || "kuwo_wx".equalsIgnoreCase(app) || "kw".equalsIgnoreCase(app);
    }

    private static boolean isXimalayaApp(String app) {
        return "ximalaya".equalsIgnoreCase(app) || "xmly".equalsIgnoreCase(app) || "book".equalsIgnoreCase(app);
    }

    static JSONObject fetchKuwoStatus(String base) {
        return fetchRemoteAuthStatus(base, "/auth/status");
    }

    static JSONObject fetchXimalayaStatus(String base) {
        return fetchRemoteAuthStatus(base, "/api/ab/auth/status");
    }

    private static JSONObject fetchRemoteAuthStatus(String base, String path) {
        JSONObject row = J.obj();
        JSONObject st = get(base, path);
        if (st == null) {
            J.put(row, "reachable", Boolean.FALSE);
            J.put(row, "logged", Boolean.FALSE);
            return row;
        }
        J.put(row, "reachable", Boolean.TRUE);
        J.put(row, "logged", Boolean.valueOf(st.optBoolean("logged", false)));
        J.put(row, "hasCookie", Boolean.valueOf(st.optBoolean("hasCookie", false)));
        J.put(row, "uid", st.optString("uid", ""));
        J.put(row, "nick", st.optString("nick", ""));
        return row;
    }

    private static boolean isGoMusic(String app, JSONObject args) {
        if (args != null && "gomusic".equalsIgnoreCase(args.optString("protocol", ""))) return true;
        if (app != null && app.toLowerCase().startsWith("agg:")) return true;
        return "docker_agg".equals(ConfigAgent.str("music.online.mode", "device"))
                && !"lxserver".equalsIgnoreCase(ConfigAgent.str("music.agg.provider", "gomusic"))
                && "agg".equalsIgnoreCase(app);
    }

    private static boolean isLxServer(String app, JSONObject args) {
        if (args != null && "lxserver".equalsIgnoreCase(args.optString("provider", ""))) return true;
        if ("lxserver".equalsIgnoreCase(app) || "lx".equalsIgnoreCase(app)) return true;
        return "docker_agg".equals(ConfigAgent.str("music.online.mode", "device"))
                && "lxserver".equalsIgnoreCase(ConfigAgent.str("music.agg.provider", "gomusic"))
                && "agg".equalsIgnoreCase(app);
    }

    private static JSONObject lxSelfTest(String base, String user, String token) {
        JSONObject d = J.obj();
        J.put(d, "url", base);
        J.put(d, "protocol", "lxserver");
        J.put(d, "qr_supported", Boolean.FALSE);
        JSONArray steps = new JSONArray();
        Map<String, String> hdrs = new LinkedHashMap<String, String>();
        hdrs.put("User-Agent", "Mozilla/5.0");
        hdrs.put("Accept", "application/json");
        if (user != null && user.length() > 0 && token != null && token.length() > 0) {
            hdrs.put("x-user-name", user);
            hdrs.put("x-user-token", token);
        }

        // 1. 首页连通
        boolean homeOk = false;
        long t0 = System.currentTimeMillis();
        try {
            TlsHttp.Resp hr = TlsHttp.request("GET", base + "/", null, null, hdrs, "", true, 6000);
            homeOk = hr.code >= 200 && hr.code < 500;
            steps.put(lxStep("1. 落雪首页", homeOk, System.currentTimeMillis() - t0, "HTTP " + hr.code));
        } catch (Throwable t) {
            steps.put(lxStep("1. 落雪首页", false, System.currentTimeMillis() - t0, String.valueOf(t.getMessage())));
        }

        // 2. 搜索测试
        JSONObject hit = null;
        boolean searchOk = false;
        t0 = System.currentTimeMillis();
        try {
            String su = base + "/api/music/search?source=kw&name=" + enc("晴天") + "&limit=1";
            TlsHttp.Resp sr = TlsHttp.request("GET", su, null, null, hdrs, "", true, 7000);
            if (sr.code >= 200 && sr.code < 300) {
                JSONObject sj = new JSONObject(sr.text().trim());
                JSONArray arr = sj.optJSONArray("list");
                if (arr != null && arr.length() > 0) {
                    hit = arr.optJSONObject(0);
                    searchOk = hit != null;
                }
            }
            String msg = searchOk
                    ? ("kw · " + hit.optString("name", "晴天"))
                    : ("HTTP " + sr.code + " 未返回歌曲列表");
            steps.put(lxStep("2. 落雪搜歌", searchOk, System.currentTimeMillis() - t0, msg));
        } catch (Throwable t) {
            steps.put(lxStep("2. 落雪搜歌", false, System.currentTimeMillis() - t0, String.valueOf(t.getMessage())));
        }

        // 3. 取链测试（传入完整 songInfo）
        String resolvedUrl = "";
        boolean urlOk = false;
        t0 = System.currentTimeMillis();
        try {
            JSONObject info = hit != null ? new JSONObject(hit.toString()) : new JSONObject();
            if (hit == null) {
                J.put(info, "source", "kw");
                J.put(info, "songmid", "659200234");
                J.put(info, "id", "659200234");
                J.put(info, "name", "晴天");
                J.put(info, "singer", "周杰伦");
            }
            JSONObject reqBody = new JSONObject();
            J.put(reqBody, "songInfo", info);
            J.put(reqBody, "quality", "128k");
            J.put(reqBody, "enableAutoSwitchApiSource", Boolean.TRUE);
            byte[] payload = reqBody.toString().getBytes("UTF-8");
            TlsHttp.Resp ur = TlsHttp.request("POST", base + "/api/music/url", payload,
                    "application/json; charset=UTF-8", hdrs, "", true, 12000);
            String txt = ur.text().trim();
            JSONObject uj = txt.startsWith("{") ? new JSONObject(txt) : null;
            if (ur.code >= 200 && ur.code < 300 && uj != null) {
                resolvedUrl = uj.optString("url", "").trim();
                urlOk = resolvedUrl.startsWith("http://") || resolvedUrl.startsWith("https://");
            }
            String msg = urlOk ? resolvedUrl.substring(0, Math.min(70, resolvedUrl.length()))
                    : ("HTTP " + ur.code + " " + (uj != null ? uj.optString("message", uj.optString("error", txt)) : txt));
            steps.put(lxStep("3. 落雪取链", urlOk, System.currentTimeMillis() - t0, msg));
        } catch (Throwable t) {
            steps.put(lxStep("3. 落雪取链", false, System.currentTimeMillis() - t0, String.valueOf(t.getMessage())));
        }

        // 4. 直链验真
        boolean audioOk = false;
        if (urlOk) {
            t0 = System.currentTimeMillis();
            try {
                Map<String, String> ah = new LinkedHashMap<String, String>();
                ah.put("Range", "bytes=0-1023");
                ah.put("User-Agent", "Mozilla/5.0");
                TlsHttp.Resp ar = TlsHttp.request("GET", resolvedUrl, null, null, ah, "", true, 7000);
                audioOk = ar.code >= 200 && ar.code < 400;
                steps.put(lxStep("4. 直链验真", audioOk, System.currentTimeMillis() - t0, "HTTP " + ar.code));
            } catch (Throwable t) {
                steps.put(lxStep("4. 直链验真", false, System.currentTimeMillis() - t0, String.valueOf(t.getMessage())));
            }
        }

        boolean allOk = homeOk && urlOk && audioOk;
        J.put(d, "reachable", Boolean.valueOf(homeOk));
        J.put(d, "searchOk", Boolean.valueOf(searchOk));
        J.put(d, "urlOk", Boolean.valueOf(urlOk));
        J.put(d, "audioOk", Boolean.valueOf(audioOk));
        J.put(d, "steps", steps);
        if (allOk) {
            J.put(d, "note", "落雪链路全通（首页→搜歌→取链→音频直链全部正常）");
            return J.ok("", d);
        }
        String failMsg = "连不上落雪服务 " + base;
        if (homeOk && !urlOk) {
            failMsg = "落雪服务可达，但取链失败（请检查 /admin 订阅源或用户名/API Token）";
        } else if (homeOk && urlOk && !audioOk) {
            failMsg = "落雪返回了音频地址，但音箱无法直连该音频 CDN";
        }
        J.put(d, "note", failMsg);
        return J.err("", "E_UPSTREAM", failMsg, d);
    }

    private static JSONObject lxStep(String name, boolean ok, long ms, String detail) {
        JSONObject o = J.obj();
        J.put(o, "name", name);
        J.put(o, "ok", Boolean.valueOf(ok));
        J.put(o, "ms", Long.valueOf(ms));
        if (detail != null && detail.length() > 0) {
            J.put(o, "detail", detail.length() > 90 ? detail.substring(0, 90) : detail);
        }
        return o;
    }

    private static String goMusicQrSrc(String app) {
        String a = app == null ? "" : app.trim().toLowerCase();
        if (a.startsWith("agg:")) a = a.substring(4);
        if ("wx".equals(a) || "qq_wx".equals(a)) return "qq_wx";
        if ("qqmusic".equals(a) || "qq".equals(a)) return "qq";
        if (a.length() == 0 || "agg".equals(a)) return "netease";
        return a;
    }

    private static String resolveGoMusicQrImage(String imgUrl, String qrUrl) {
        if (imgUrl != null && imgUrl.startsWith("data:image")) return imgUrl;
        if (imgUrl != null && (imgUrl.startsWith("http://") || imgUrl.startsWith("https://"))) {
            try {
                TlsHttp.Resp r = TlsHttp.get(imgUrl, null, "", true);
                if (r.code >= 200 && r.code < 300 && r.body != null && r.body.length > 32) {
                    return "data:image/png;base64," + B64.encode(r.body);
                }
            } catch (Throwable t) {
                L.w("拉取聚合扫码图失败，降级使用原 URL: " + t.getMessage());
            }
            if (qrUrl == null || qrUrl.length() == 0) return imgUrl;
        }
        if (qrUrl != null && qrUrl.length() > 0) {
            return QrGen.toPngDataUri(qrUrl, 6, 4);
        }
        return imgUrl == null ? "" : imgUrl;
    }

    static JSONObject fetchAggCookieStatus(final String base) {
        JSONObject res = J.obj();
        JSONObject platforms = J.obj();
        java.util.concurrent.Future<JSONObject> fCookies = MusicAgent.submitSharedIo(new java.util.concurrent.Callable<JSONObject>() {
            @Override public JSONObject call() { return get(base, "/api/v1/system/cookies"); }
        });
        java.util.concurrent.Future<JSONObject> fQrs = MusicAgent.submitSharedIo(new java.util.concurrent.Callable<JSONObject>() {
            @Override public JSONObject call() { return get(base, "/api/v1/system/qr_login/sources"); }
        });
        JSONObject cookies = null;
        JSONObject qrs = null;
        try { cookies = fCookies.get(TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch (Throwable ignore) { fCookies.cancel(true); }
        try { qrs = fQrs.get(TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch (Throwable ignore) { fQrs.cancel(true); }
        boolean reachable = cookies != null;
        String[] keys = {"netease", "qq", "kugou", "kuwo", "soda", "bilibili", "migu"};
        for (int i = 0; i < keys.length; i++) {
            String k = keys[i];
            boolean has = cookies != null && cookies.optString(k, "").trim().length() > 0;
            JSONObject row = J.obj();
            J.put(row, "logged", Boolean.valueOf(has));
            J.put(row, "hasCookie", Boolean.valueOf(has));
            J.put(platforms, k, row);
        }
        if (qrs != null && qrs.optJSONArray("data") != null) {
            J.put(res, "qrSources", qrs.optJSONArray("data"));
            reachable = true;
        }
        J.put(res, "reachable", Boolean.valueOf(reachable));
        J.put(res, "platforms", platforms);
        return res;
    }

    static void clearAggCookies(String base, String onlySource) {
        JSONObject payload = J.obj();
        if (onlySource != null && onlySource.length() > 0) {
            J.put(payload, onlySource, "");
        } else {
            String[] keys = {"netease", "qq", "kugou", "kuwo", "soda", "bilibili", "migu"};
            for (int i = 0; i < keys.length; i++) J.put(payload, keys[i], "");
        }
        post(base, "/api/v1/system/cookies", payload.toString());
    }

    private static void attachQrImage(JSONObject d, String img) {
        if (img.startsWith("data:image") || img.startsWith("http")) {
            J.put(d, "image", img);
        } else {
            J.put(d, "image", "data:image/png;base64," + img);
            J.put(d, "qr_base64", img);
        }
    }

    static String normBase(String u) {
        if (u == null) return "";
        String s = u.trim();
        if (s.length() == 0) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://" + s;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    static String pick(JSONObject o, String... names) {
        if (o == null) return "";
        JSONObject data = o.optJSONObject("data");
        for (int i = 0; i < names.length; i++) {
            String v = o.optString(names[i], "");
            if (v.length() > 0 && !"null".equals(v)) return v;
            if (data != null) {
                v = data.optString(names[i], "");
                if (v.length() > 0 && !"null".equals(v)) return v;
            }
        }
        return "";
    }

    private static String enc(String s) {
        try { return java.net.URLEncoder.encode(s, "UTF-8"); } catch (Throwable t) { return s; }
    }

    public static JSONObject get(String base, String path) {
        return request("GET", base, path, null, "os=android; appver=1.0.0");
    }

    public static JSONObject get(String base, String path, String cookie) {
        String ck = (cookie != null && cookie.trim().length() > 0) ? cookie : "os=android; appver=1.0.0";
        return request("GET", base, path, null, ck);
    }

    public static JSONObject post(String base, String path, String jsonBody) {
        return request("POST", base, path, jsonBody == null ? "" : jsonBody, "os=android; appver=1.0.0");
    }

    private static JSONObject request(String method, String base, String path, String jsonBody, String cookie) {
        try {
            URI u = new URI(base + path);
            String scheme = u.getScheme() == null ? "http" : u.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                L.w("DockerAuthAgent " + method + " 不支持的协议: " + base);
                return null;
            }
            if (u.getHost() == null) return null;
            byte[] payload = null;
            if (jsonBody != null) {
                payload = jsonBody.getBytes("UTF-8");
            }
            Map<String, String> hdrs = new LinkedHashMap<String, String>();
            hdrs.put("Accept", "application/json");
            TlsHttp.Resp r = TlsHttp.request(method, base + path, payload,
                    payload != null && payload.length > 0 ? "application/json; charset=UTF-8" : null,
                    hdrs, cookie, true, TIMEOUT_MS);
            if (r.code < 200 || r.code >= 300) {
                L.w("DockerAuthAgent " + method + " HTTP " + r.code + " " + base + path);
                return null;
            }
            String body = r.text().trim();
            if (body.length() == 0) return null;
            return new JSONObject(body);
        } catch (Throwable t) {
            L.w("DockerAuthAgent " + method + " 失败 " + base + path + " " + t);
            return null;
        }
    }
}
