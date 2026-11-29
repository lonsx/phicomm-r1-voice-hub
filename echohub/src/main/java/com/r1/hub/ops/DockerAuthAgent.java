package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.auth.QrGen;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;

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

                if (isQqApp(app)) {
                    String loginType = "wx".equalsIgnoreCase(app) ? "wx" : "qq";
                    JSONObject q = get(base, "/login/qrcode/" + loginType
                            + "/status?identifier=" + enc(key));
                    if (q != null) {
                        JSONObject data = q.optJSONObject("data");
                        String ev = data == null ? q.optString("event", "") : data.optString("event", "");
                        if (ev.length() > 0) {
                            String state;
                            if ("done".equalsIgnoreCase(ev)) state = "ok";
                            else if ("scan".equalsIgnoreCase(ev) || "scanned".equalsIgnoreCase(ev)) state = "scanned";
                            else if ("wait".equalsIgnoreCase(ev) || "pending".equalsIgnoreCase(ev)) state = "pending";
                            else state = "expired";
                            J.put(d, "state", state);
                            J.put(d, "msg", ev);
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
                if (isQqApp(app)) {
                    JSONObject q = get(base, "/recommend/get_recommend_newsong");
                    if (q != null) {
                        J.put(d, "reachable", Boolean.TRUE);
                        J.put(d, "qr_supported", Boolean.TRUE);
                        return J.ok("", d);
                    }
                }
                JSONObject k = get(base, "/login/qr/key?t=" + System.currentTimeMillis());
                boolean ok = k != null;
                J.put(d, "reachable", Boolean.valueOf(ok));
                J.put(d, "qr_supported", Boolean.valueOf(ok && pick(k, "unikey", "key").length() > 0));
                if (!ok) return J.err("", "E_UPSTREAM", "连不上 " + base, d);
                return J.ok("", d);
            }
        });
    }

    private static boolean isQqApp(String app) {
        return "qq".equalsIgnoreCase(app) || "qqmusic".equalsIgnoreCase(app) || "wx".equalsIgnoreCase(app);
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
        try {
            URI u = new URI(base + path);
            String scheme = u.getScheme() == null ? "http" : u.getScheme();
            if (!"http".equalsIgnoreCase(scheme)) {
                L.w("DockerAuthAgent GET 只支持内网 http: " + base);
                return null;
            }
            String host = u.getHost();
            if (host == null) return null;
            int port = u.getPort() > 0 ? u.getPort() : 80;
            String reqPath = u.getRawPath() + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());

            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(host, port), TIMEOUT_MS);
                s.setSoTimeout(TIMEOUT_MS);
                String req = "GET " + reqPath + " HTTP/1.1\r\n"
                        + "Host: " + host + (port == 80 ? "" : ":" + port) + "\r\n"
                        + "Connection: close\r\n"
                        + "Accept: application/json\r\n"
                        + "Cookie: os=android; appver=1.0.0\r\n\r\n";
                OutputStream os = s.getOutputStream();
                os.write(req.getBytes("UTF-8"));
                os.flush();

                InputStream is = s.getInputStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 2 * 1024 * 1024) break;
                }
                String raw = new String(bos.toByteArray(), "UTF-8");
                int sp = raw.indexOf("\r\n\r\n");
                String head = sp >= 0 ? raw.substring(0, sp) : "";
                String body = sp >= 0 ? raw.substring(sp + 4) : raw;
                if (head.toLowerCase().indexOf("transfer-encoding: chunked") >= 0) {
                    body = dechunk(body);
                }
                body = body.trim();
                if (body.length() == 0) return null;
                return new JSONObject(body);
            } finally {
                try { s.close(); } catch (Throwable ignore) { }
            }
        } catch (Throwable t) {
            L.w("DockerAuthAgent GET 失败 " + base + path + " " + t);
            return null;
        }
    }

    private static String dechunk(String s) {
        try {
            StringBuilder sb = new StringBuilder();
            int i = 0;
            while (i < s.length()) {
                int eol = s.indexOf("\r\n", i);
                if (eol < 0) break;
                String lenHex = s.substring(i, eol).trim();
                if (lenHex.length() == 0) { i = eol + 2; continue; }
                int len = Integer.parseInt(lenHex, 16);
                if (len == 0) break;
                int start = eol + 2;
                if (start + len > s.length()) break;
                sb.append(s, start, start + len);
                i = start + len + 2;
            }
            return sb.toString();
        } catch (Throwable t) {
            return s;
        }
    }
}
