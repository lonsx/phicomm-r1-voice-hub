package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.auth.KuwoDirect;
import com.r1.hub.auth.NetEaseDirect;
import com.r1.hub.auth.QingtingDirect;
import com.r1.hub.auth.QqDirect;
import com.r1.hub.auth.XimalayaDirect;
import org.json.JSONObject;

/**
 * 路径 A：设备直登与凭证管理（完全脱离小飞收费底座 / {@code xiaofei_Handler}）。
 *
 * <p>支持的 op：
 *   auth.qrcode.get    取直登二维码（网易云 weapi + QrGen、QQ 音乐 ptlogin2、酷我 QQ OAuth）
 *   auth.qrcode.state  轮询扫码状态；成功后自动保存 cookie/nick/uid 并同步到 device {@code WebConfig}
 *   auth.status        读取/校验各平台登录态与 cookie 状态
 *   auth.logout        退出登录（清空对应平台 cookie/账号信息并同步到 {@code WebConfig}）
 *   auth.cookie.set    手动写入/校验凭证（高阶调试或风控兜底）</p>
 */
public final class AuthAgent {

    private AuthAgent() { }

    static String canonicalSrc(String app) {
        if (app == null) return "netease";
        String a = app.trim().toLowerCase();
        if (a.startsWith("agg:")) a = a.substring(4);
        if ("qqmusic".equals(a) || "qq".equals(a) || "wx".equals(a) || "qq_wx".equals(a)) return "qq";
        if ("kuwo_qq".equals(a) || "kuwo_wx".equals(a) || "kuwo".equals(a) || "kw".equals(a)) return "kuwo";
        if ("kugou".equals(a)) return "kugou";
        if ("soda".equals(a)) return "soda";
        if ("bilibili".equals(a)) return "bilibili";
        if ("ximalaya".equals(a) || "xmly".equals(a) || "book".equals(a)) return "ximalaya";
        if ("qingting".equals(a) || "qtfm".equals(a) || "fm".equals(a)) return "qingting";
        return "netease";
    }

    static String appName(String app) {
        String s = canonicalSrc(app);
        if ("qq".equals(s)) return "QQ 音乐";
        if ("kuwo".equals(s)) return "酷我音乐";
        if ("ximalaya".equals(s)) return "喜马拉雅";
        if ("qingting".equals(s)) return "蜻蜓 FM";
        return "网易云音乐";
    }

    public static void install(OpRouter r) {

        r.register("auth.qrcode.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String rawApp = args.optString("app", "netease").trim();
                String src = canonicalSrc(rawApp);
                if ("wx".equalsIgnoreCase(rawApp)) {
                    JSONObject d = J.obj();
                    J.put(d, "app", rawApp);
                    J.put(d, "available", Boolean.FALSE);
                    J.put(d, "note", "设备直登暂不支持微信扫码换票；请改用 QQ 扫码或切换为「在线音源服务 (docker)」模式使用微信扫码。");
                    return J.err("", "E_UNSUPPORTED", d.optString("note", ""), d);
                }
                if ("qq".equals(src)) return QqDirect.qrGet("qqmusic", QqDirect.AID_QQ_MUSIC);
                if ("kuwo".equals(src)) return KuwoDirect.qrGet();
                if ("netease".equals(src)) return NetEaseDirect.qrGet();
                if ("ximalaya".equals(src)) return XimalayaDirect.qrGet();
                if ("qingting".equals(src)) return QingtingDirect.qrGet();
                return J.err("", "E_UNSUPPORTED", "直连扫码暂不支持平台: " + rawApp);
            }
        });

        r.register("auth.qrcode.state", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String rawApp = args.optString("app", "netease").trim();
                String src = canonicalSrc(rawApp);
                String qrsig = args.optString("qrsig", args.optString("key", "")).trim();
                if (qrsig.length() == 0) {
                    JSONObject d = J.obj();
                    J.put(d, "app", rawApp);
                    J.put(d, "state", "error");
                    return J.err("", "E_BAD_ARG", "缺少 qrsig/key，请重新获取二维码", d);
                }
                JSONObject res;
                if ("qq".equals(src)) {
                    res = QqDirect.qrState("qqmusic", QqDirect.AID_QQ_MUSIC, qrsig);
                } else if ("kuwo".equals(src)) {
                    res = KuwoDirect.qrState(qrsig);
                } else if ("netease".equals(src)) {
                    res = NetEaseDirect.qrState(qrsig);
                } else if ("ximalaya".equals(src)) {
                    res = XimalayaDirect.qrState(qrsig);
                } else if ("qingting".equals(src)) {
                    res = QingtingDirect.qrState(qrsig);
                } else {
                    return J.err("", "E_UNSUPPORTED", "直连扫码暂不支持平台: " + rawApp);
                }
                if (res != null && res.optBoolean("ok", false)) {
                    JSONObject data = res.optJSONObject("data");
                    if (data != null && "ok".equals(data.optString("state", ""))) {
                        persistLogin(src,
                                data.optString("cookie", ""),
                                data.optString("nick", ""),
                                data.optString("uid", data.optString("userid", "")),
                                "device");
                    }
                }
                return res;
            }
        });

        r.register("auth.status", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, final JSONObject args) {
                final boolean verify = args.optBoolean("verify", false);
                final String kwApi = DockerAuthAgent.normBase(args.optString("kuwoUrl", ConfigAgent.getStr("music.kuwo.api")));
                final boolean checkKwDocker = kwApi.length() > 0 && ("docker".equals(ConfigAgent.str("music.kuwo.mode", "device"))
                        || args.optBoolean("kuwo", false));
                String rawAgg = args.optString("aggUrl", "").trim();
                if (rawAgg.length() == 0) rawAgg = ConfigAgent.getStr("music.agg.api");
                final String aggApi = DockerAuthAgent.normBase(rawAgg);
                final boolean isLxAgg = "lxserver".equalsIgnoreCase(ConfigAgent.str("music.agg.provider", "gomusic"));
                final boolean checkAgg = !isLxAgg && aggApi.length() > 0 && ("docker_agg".equals(ConfigAgent.str("music.online.mode", "device"))
                        || args.optBoolean("agg", false));
                final String bookUrl = DockerAuthAgent.normBase(args.optString("bookUrl", ""));

                java.util.concurrent.Future<JSONObject> fNetease = MusicAgent.submitSharedIo(new java.util.concurrent.Callable<JSONObject>() {
                    @Override public JSONObject call() { return platformStatus("netease", verify); }
                });
                java.util.concurrent.Future<JSONObject> fQq = MusicAgent.submitSharedIo(new java.util.concurrent.Callable<JSONObject>() {
                    @Override public JSONObject call() { return platformStatus("qq", verify); }
                });
                java.util.concurrent.Future<JSONObject> fKuwo = MusicAgent.submitSharedIo(new java.util.concurrent.Callable<JSONObject>() {
                    @Override public JSONObject call() {
                        JSONObject kwSt = platformStatus("kuwo", false);
                        if (checkKwDocker) {
                            JSONObject remoteKw = DockerAuthAgent.fetchKuwoStatus(kwApi);
                            if (remoteKw.optBoolean("logged", false) && !kwSt.optBoolean("logged", false)) {
                                J.put(kwSt, "logged", Boolean.TRUE);
                                J.put(kwSt, "hasCookie", Boolean.TRUE);
                                J.put(kwSt, "uid", remoteKw.optString("uid", ""));
                                J.put(kwSt, "nick", remoteKw.optString("nick", ""));
                            }
                            J.put(kwSt, "dockerReachable", Boolean.valueOf(remoteKw.optBoolean("reachable", false)));
                        }
                        return kwSt;
                    }
                });
                java.util.concurrent.Future<JSONObject> fAgg = checkAgg ? MusicAgent.submitSharedIo(new java.util.concurrent.Callable<JSONObject>() {
                    @Override public JSONObject call() { return DockerAuthAgent.fetchAggCookieStatus(aggApi); }
                }) : null;
                java.util.concurrent.Future<JSONObject> fXmly = MusicAgent.submitSharedIo(new java.util.concurrent.Callable<JSONObject>() {
                    @Override public JSONObject call() {
                        return bookUrl.length() > 0
                                ? DockerAuthAgent.fetchXimalayaStatus(bookUrl)
                                : platformStatus("ximalaya", verify);
                    }
                });
                java.util.concurrent.Future<JSONObject> fQt = MusicAgent.submitSharedIo(new java.util.concurrent.Callable<JSONObject>() {
                    @Override public JSONObject call() { return platformStatus("qingting", verify); }
                });

                long deadline = System.currentTimeMillis() + 10000L;
                JSONObject d = J.obj();
                J.put(d, "netease", awaitStatusFuture(fNetease, deadline, "netease"));
                J.put(d, "qq", awaitStatusFuture(fQq, deadline, "qq"));
                J.put(d, "kuwo", awaitStatusFuture(fKuwo, deadline, "kuwo"));
                if (fAgg != null) {
                    JSONObject agg = awaitStatusFuture(fAgg, deadline, "agg");
                    if (agg != null) J.put(d, "agg", agg);
                }
                J.put(d, "ximalaya", awaitStatusFuture(fXmly, deadline, "ximalaya"));
                J.put(d, "qingting", awaitStatusFuture(fQt, deadline, "qingting"));
                return J.ok("", d);
            }
        });

        r.register("auth.logout", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String app = args.optString("app", "").trim();
                String aggApi = DockerAuthAgent.normBase(args.optString("url", ConfigAgent.getStr("music.agg.api")));
                boolean clearAgg = "gomusic".equalsIgnoreCase(args.optString("protocol", ""))
                        || app.startsWith("agg:")
                        || "docker_agg".equals(ConfigAgent.str("music.online.mode", "device"));
                JSONObject vals = J.obj();
                if (app.length() == 0) {
                    clearKeys(vals, "netease");
                    clearKeys(vals, "qq");
                    clearKeys(vals, "kuwo");
                    clearExtraAuthKeys(vals);
                    if (clearAgg && aggApi.length() > 0) {
                        DockerAuthAgent.clearAggCookies(aggApi, "");
                    }
                    String kwBaseAll = DockerAuthAgent.normBase(ConfigAgent.getStr("music.kuwo.api"));
                    if (kwBaseAll.length() > 0) DockerAuthAgent.post(kwBaseAll, "/auth/logout", "");
                } else {
                    String canon = canonicalSrc(app);
                    if ("ximalaya".equals(canon)) {
                        clearKeys(vals, "ximalaya");
                        XimalayaDirect.clearTrackCache();
                        String bookBase = DockerAuthAgent.normBase(args.optString("url", ""));
                        if (bookBase.length() > 0) {
                            DockerAuthAgent.post(bookBase, "/api/ab/auth/logout", "");
                        }
                    } else if ("qingting".equals(canon)) {
                        clearKeys(vals, "qingting");
                    } else if ("netease".equals(canon) || "qq".equals(canon) || "kuwo".equals(canon)) {
                        clearKeys(vals, canon);
                        if ("kuwo".equals(canon)) {
                            String kwBase = DockerAuthAgent.normBase(args.optString("url", ConfigAgent.getStr("music.kuwo.api")));
                            if (kwBase.length() > 0) DockerAuthAgent.post(kwBase, "/auth/logout", "");
                        }
                    } else {
                        J.put(vals, "auth." + canon + ".nick", "");
                        J.put(vals, "auth." + canon + ".uid", "");
                    }
                    if (clearAgg && aggApi.length() > 0 && !"ximalaya".equals(canon)) {
                        DockerAuthAgent.clearAggCookies(aggApi, canon);
                    }
                }
                if (vals.length() > 0) {
                    String err = ConfigAgent.setAll(vals);
                    if (err != null) return J.err("", err, "退出登录保存失败");
                }
                JSONObject d = J.obj();
                J.put(d, "done", Boolean.TRUE);
                J.put(d, "app", app.length() == 0 ? "all" : canonicalSrc(app));
                J.put(d, "note", "已清除登录凭证并同步到音箱配置");
                return J.ok("", d);
            }
        });

        r.register("auth.cookie.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String src = canonicalSrc(args.optString("app", "netease"));
                String cookie = args.optString("cookie", "").trim();
                String nick = args.optString("nick", "").trim();
                String uid = args.optString("uid", "").trim();
                if (cookie.length() == 0) {
                    return J.err("", "E_BAD_ARG", "cookie 不能为空");
                }
                if ("netease".equals(src) && (nick.length() == 0 || uid.length() == 0)) {
                    JSONObject acct = NetEaseDirect.fetchAccount(cookie);
                    if (acct != null && acct.optBoolean("valid", false)) {
                        if (nick.length() == 0) nick = acct.optString("nick", "");
                        if (uid.length() == 0) uid = acct.optString("uid", "");
                    }
                } else if ("ximalaya".equals(src) && (nick.length() == 0 || uid.length() == 0)) {
                    JSONObject acct = XimalayaDirect.fetchAccount(cookie);
                    if (acct != null && acct.optBoolean("valid", false)) {
                        if (nick.length() == 0) nick = acct.optString("nick", "");
                        if (uid.length() == 0) uid = acct.optString("uid", "");
                    }
                } else if ("qingting".equals(src) && (nick.length() == 0 || uid.length() == 0)) {
                    JSONObject acct = QingtingDirect.fetchAccount(cookie);
                    if (acct != null && acct.optBoolean("valid", false)) {
                        if (nick.length() == 0) nick = acct.optString("nick", "");
                        if (uid.length() == 0) uid = acct.optString("uid", "");
                    }
                }
                String err = persistLogin(src, cookie, nick, uid, null);
                if (err != null) return J.err("", err, "登录态保存失败：" + err);
                JSONObject d = platformStatus(src, false);
                J.put(d, "saved", Boolean.TRUE);
                return J.ok("", d);
            }
        });
    }

    private static String cookieKeyFor(String src) {
        if ("ximalaya".equals(src)) return "book.cookie";
        if ("qingting".equals(src)) return "fm.cookie";
        return "music." + src + ".cookie";
    }

    static String persistLogin(String src, String cookie, String nick, String uid, String forceMode) {
        JSONObject vals = J.obj();
        if (cookie != null && cookie.length() > 0) {
            J.put(vals, cookieKeyFor(src), cookie);
        }
        if (nick != null) J.put(vals, "auth." + src + ".nick", nick);
        if (uid != null) J.put(vals, "auth." + src + ".uid", uid);
        if ("device".equals(forceMode) && ("netease".equals(src) || "qq".equals(src) || "kuwo".equals(src))) {
            J.put(vals, "music." + src + ".mode", "device");
            J.put(vals, "music." + src + ".enabled", Boolean.TRUE);
        } else if ("docker".equals(forceMode) && ("netease".equals(src) || "qq".equals(src) || "kuwo".equals(src))) {
            J.put(vals, "music." + src + ".mode", "docker");
            J.put(vals, "music." + src + ".enabled", Boolean.TRUE);
        }
        String err = ConfigAgent.setAll(vals);
        if (err != null) L.w("persistLogin 落盘失败: " + err);
        return err;
    }

    private static void clearKeys(JSONObject vals, String src) {
        J.put(vals, cookieKeyFor(src), "");
        J.put(vals, "auth." + src + ".nick", "");
        J.put(vals, "auth." + src + ".uid", "");
    }

    private static void clearExtraAuthKeys(JSONObject vals) {
        String[] extra = {"kugou", "soda", "bilibili"};
        for (int i = 0; i < extra.length; i++) {
            J.put(vals, "auth." + extra[i] + ".nick", "");
            J.put(vals, "auth." + extra[i] + ".uid", "");
        }
    }

    private static JSONObject awaitStatusFuture(java.util.concurrent.Future<JSONObject> f, long deadlineMs, String label) {
        long rem = Math.max(200L, deadlineMs - System.currentTimeMillis());
        try {
            JSONObject r = f.get(rem, java.util.concurrent.TimeUnit.MILLISECONDS);
            return r != null ? r : J.obj();
        } catch (Throwable t) {
            f.cancel(true);
            JSONObject fallback = J.obj();
            J.put(fallback, "logged", Boolean.FALSE);
            if ("agg".equals(label)) J.put(fallback, "reachable", Boolean.FALSE);
            return fallback;
        }
    }

    private static JSONObject platformStatus(String src, boolean verify) {
        String cookieKey = cookieKeyFor(src);
        String cookie = ConfigAgent.str(cookieKey, "");
        String nick = ConfigAgent.str("auth." + src + ".nick", "");
        String uid = ConfigAgent.str("auth." + src + ".uid", "");
        boolean logged = cookie.length() > 0;
        if (verify && logged && ("netease".equals(src) || "ximalaya".equals(src) || "qingting".equals(src))) {
            JSONObject acct = "ximalaya".equals(src)
                    ? XimalayaDirect.fetchAccount(cookie)
                    : ("qingting".equals(src) ? QingtingDirect.fetchAccount(cookie) : NetEaseDirect.fetchAccount(cookie));
            if (acct != null && acct.optBoolean("valid", false)) {
                nick = acct.optString("nick", nick);
                uid = acct.optString("uid", uid);
                JSONObject upd = J.obj();
                J.put(upd, "auth." + src + ".nick", nick);
                J.put(upd, "auth." + src + ".uid", uid);
                ConfigAgent.setAll(upd);
            } else if (acct != null && acct.has("valid")) {
                logged = false;
            }
        }
        JSONObject o = J.obj();
        J.put(o, "logged", Boolean.valueOf(logged));
        J.put(o, "hasCookie", Boolean.valueOf(cookie.length() > 0));
        J.put(o, "nick", nick);
        J.put(o, "uid", uid);
        if ("netease".equals(src) || "qq".equals(src)) {
            J.put(o, "mode", ConfigAgent.str("music." + src + ".mode", "device"));
            J.put(o, "api", ConfigAgent.str("music." + src + ".api", ""));
        }
        return o;
    }
}
