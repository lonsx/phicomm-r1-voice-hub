package com.r1.devcfg;

import com.r1.devcfg.http.HttpRequest;
import com.r1.devcfg.http.HttpResp;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DeviceCfg 的 HTTP 服务，只绑 127.0.0.1:18080。
 *
 * 路由：
 *   GET  /health          探活：server 就绪 / engine 就绪 / 指令表
 *   GET  /caps            可用能力（engine 未就绪时 commands=false）
 *   POST /order           {"type":"ACT_PHICOMM_...","arg":"..."} → handleOrder
 *   POST /api             {"m":"handleModifyWakeUpWord","args":{...}} → 反射 CustomApiManager
 *   POST /prefs           {"m":"getDeviceNick","args":{...}} → 反射 UserPerferenceUtil
 *   GET  /webcfg          读老汪 WebConfig（music_config.ini）
 *   POST /webcfg          写老汪 WebConfig 并同步保存 music_config.ini
 *   POST /voice           {"m":"get_qrcode","args":{...}} → 反射 xiaofei_Handler（扫码/登录）
 *   GET  /cfg?name=sp&key=xxx   读
 *   POST /cfg             {"name":sp,"key":k,"value":v}  写 / {"...","remove":true} 删
 *
 * ★ 只绑 127.0.0.1：这是本设计的核心约束。对外只有一个 8080，
 *   由 player 侧的 Hub 转发。device 进程不做鉴权，靠"外部根本连不进来"保证安全。
 *   注意必须用 InetAddress.getByName("127.0.0.1") 显式绑定：
 *   new ServerSocket(port) 会绑 0.0.0.0，在 R1 上等于把配置接口摊开到局域网。
 */
final class DevCfgServer {

    private final int port;
    /** ★ 非 final：engine 每次进程启动都是新对象，bridge 必须能跟着换（见 rebind） */
    private volatile EngineBridge bridge;
    private final Sp sp;
    /** /voice 路由的业务桥（懒创建，第一次调用时 init xiaofei_Handler） */
    private volatile VoiceBridge voice;

    private ServerSocket server;
    private Thread acceptThread;
    private volatile boolean running = false;
    private final AtomicInteger seq = new AtomicInteger(0);

    DevCfgServer(int port, EngineBridge bridge) {
        this.port = port;
        this.bridge = bridge;
        this.sp = new Sp(DevCfg.appContextRef());
    }

    /**
     * 换一根新的反射桥 —— 端口与 accept 线程一律不动。
     *
     * 为什么需要：DevCfg.start 与 onEngine 可能各自触发一次装配，
     * 第二次若重新 bind 就会 EADDRINUSE（见 DevCfgBootstrap.boot 的注释）。
     * 但 bridge 又必须换成绑定到当前 engine 的新实例，否则 handler 注册
     * 会挂在上一轮的僵尸对象上。所以拆成「只换桥、不换端口」这一个动作。
     */
    synchronized void rebind(EngineBridge b) {
        if (b != null) this.bridge = b;
    }

    synchronized void start() throws IOException {
        if (running) return;
        server = new ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"));
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() { acceptLoop(); }
        }, "devcfg-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Throwable ignore) { }
    }

    boolean running() { return running; }

    private void acceptLoop() {
        while (running) {
            Socket s = null;
            try {
                s = server.accept();
                s.setTcpNoDelay(true);
                s.setSoTimeout(30000);
                final Socket sock = s;
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() { serve(sock); }
                }, "devcfg-" + seq.incrementAndGet());
                t.setDaemon(true);
                t.start();
            } catch (Throwable t) {
                if (running) L.w("accept 异常: " + t.getMessage());
                try { if (s != null) s.close(); } catch (Throwable ignore) { }
            }
        }
    }

    private void serve(Socket sock) {
        try {
            if (sock.getInetAddress() != null && !sock.getInetAddress().isLoopbackAddress()) {
                try {
                    OutputStream errOut = sock.getOutputStream();
                    HttpResp.setContext(null, Boolean.FALSE);
                    HttpResp.error(errOut, 403, "仅允许本机回环访问", false);
                } finally {
                    HttpResp.clearContext();
                    try { sock.close(); } catch (Throwable ignore) { }
                }
                return;
            }

            InputStream in = new java.io.BufferedInputStream(sock.getInputStream(), 8192);
            OutputStream out = new BufferedOutputStream(sock.getOutputStream(), 8192);

            for (int reqIdx = 0; reqIdx < 64; reqIdx++) {
                HttpRequest req = HttpRequest.parse(in);
                if (req == null) break;

                String origin = req.header("origin");
                if (!HttpResp.isAllowedOrigin(origin)) {
                    HttpResp.setContext(null, Boolean.FALSE);
                    HttpResp.error(out, 403, "仅允许本机/局域网来源访问", false);
                    break;
                }
                boolean ka = req.keepAlive();
                if ("OPTIONS".equals(req.method)) {
                    HttpResp.preflight(out, origin, ka);
                    if (!ka) break;
                    continue;
                }

                int clen = req.contentLength();
                if (clen < 0) {
                    HttpResp.setContext(origin, Boolean.FALSE);
                    HttpResp.json(out, 413, J.err("", "E_TOO_LARGE", "请求体超过 64KB 上限").toString(), false);
                    break;
                }
                String body = "";
                if (clen > 0) {
                    body = req.readBody(in);
                }

                HttpResp.setContext(origin, Boolean.valueOf(ka));
                String path = stripSlash(req.path);
                try {
                    if ("health".equals(path)) { health(out); }
                    else if ("caps".equals(path)) { caps(out); }
                    else if ("order".equals(path)) { order(out, body); }
                    else if ("api".equals(path)) { api(out, body); }
                    else if ("prefs".equals(path)) { prefs(out, body); }
                    else if ("webcfg".equals(path)) {
                        if ("GET".equals(req.method)) webcfgGet(out);
                        else webcfgSet(out, body);
                    }
                    else if ("gateway".equals(path)) { gateway(out, req, body); }
                    else if ("alarm".equals(path)) { alarm(out, req, body); }
                    else if ("engine".equals(path)) { engineOp(out, req, body); }
                    else if ("voice".equals(path)) { voice(out, body); }
                    else if ("cfg".equals(path)) {
                        if ("GET".equals(req.method)) cfgGet(out, req);
                        else cfgSet(out, body);
                    }
                    else { HttpResp.notFound(out, ka); }
                } catch (Throwable t) {
                    L.e("请求处理失败 path=" + path, t);
                    HttpResp.json(out, 200,
                            J.err("", "E_DEV_INTERNAL", String.valueOf(t)).toString(), ka);
                }
                if (!ka) break;
            }
            sock.close();
        } catch (Throwable t) {
            try { sock.close(); } catch (Throwable ignore) { }
        } finally {
            HttpResp.clearContext();
        }
    }

    // ---------------- 各端点 ----------------

    private void health(OutputStream out) throws IOException {
        JSONObject o = J.obj();
        J.put(o, "ok", true);
        J.put(o, "ver", DevCfg.VERSION);
        J.put(o, "engine", DevCfg.engineReady());
        J.put(o, "handler", bridge.settingHandler() != null);
        J.put(o, "api", bridge.apiManager() != null);
        J.put(o, "webcfg", WebConfigBridge.hasWebConfigClass());
        J.put(o, "orders", AppClasses.orders().length);
        J.put(o, "trace", new org.json.JSONArray(bridge.traceCopy()));
        HttpResp.json(out, 200, o.toString(), false);
    }

    private void caps(OutputStream out) throws IOException {
        JSONObject o = J.obj();
        J.put(o, "ver", AppClasses.describe());
        J.put(o, "verStr", DevCfg.VERSION);
        J.put(o, "engine", DevCfg.engineReady());
        J.put(o, "order", bridge.settingHandler() != null);
        J.put(o, "api", bridge.apiManager() != null);
        J.put(o, "sp", AppClasses.orders().length > 0);
        HttpResp.json(out, 200, o.toString(), false);
    }

    private void order(OutputStream out, String body) throws IOException {
        JSONObject req = safeObj(body);
        String type = req.optString("type", req.optString("order", "")).trim();
        if (type.length() == 0) {
            HttpResp.json(out, 200, J.err("", "E_BAD_ARG", "缺少 type").toString(), false);
            return;
        }
        Object arg = req.opt("arg");
        if (arg == JSONObject.NULL) arg = null;
        // handleOrder 的第二个形参是 Object，实际原厂只按 String 用
        if (arg != null && !(arg instanceof String)) arg = String.valueOf(arg);

        if (!DevCfg.engineReady() || bridge.settingHandler() == null) {
            HttpResp.json(out, 503,
                    J.err("", "E_NOT_READY", "语音引擎尚未就绪，指令类能力不可用").toString(), false);
            return;
        }
        JSONObject d = bridge.order(type, arg);
        if (d == null) {
            HttpResp.json(out, 503,
                    J.err("", "E_NOT_READY", "找不到 PhicommSettingHandler").toString(), false);
            return;
        }
        String err = d.optString("error", "");
        DevCfg.noteResult(type, err.length() > 0 ? err : "ok");
        if (err.length() > 0) {
            HttpResp.json(out, 200, J.err("", "E_DEV_ERR", err, d).toString(), false);
            return;
        }
        HttpResp.json(out, 200, J.ok("", d).toString(), false);
    }

    /** 破坏性方法黑名单：这些一旦被误调，设备要重配甚至恢复出厂 */
    private static final String[] API_BLACKLIST = {
            "handleResetDevice", "handleReboot", "handleFactoryReset",
            "handleModifyDeviceId", "handleUpgrade",
    };

    private void api(OutputStream out, String body) throws IOException {
        JSONObject req = safeObj(body);
        String m = req.optString("m", req.optString("method", "")).trim();
        if (m.length() == 0) {
            HttpResp.json(out, 200, J.err("", "E_BAD_ARG", "缺少 m").toString(), false);
            return;
        }
        for (int i = 0; i < API_BLACKLIST.length; i++) {
            if (API_BLACKLIST[i].equals(m)) {
                HttpResp.json(out, 200,
                        J.err("", "E_FORBIDDEN", "该方法列入黑名单，不通过 HTTP 暴露").toString(),
                        false);
                return;
            }
        }
        if (!DevCfg.engineReady() || bridge.apiManager() == null) {
            HttpResp.json(out, 503,
                    J.err("", "E_NOT_READY", "语音引擎尚未就绪").toString(), false);
            return;
        }
        JSONObject args = req.optJSONObject("args");
        try {
            Object ret = bridge.callApi(m, args);
            JSONObject d = J.obj();
            J.put(d, "ret", DevCfg.norm(ret));
            HttpResp.json(out, 200, J.ok("", d).toString(), false);
        } catch (NoSuchMethodException e) {
            HttpResp.json(out, 200, J.err("", "E_NO_METHOD", e.getMessage()).toString(), false);
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            HttpResp.json(out, 200,
                    J.err("", "E_DEV_ERR", c.getClass().getSimpleName() + ": " + c.getMessage())
                            .toString(), false);
        }
    }

    private void prefs(OutputStream out, String body) throws IOException {
        JSONObject req = safeObj(body);
        String m = req.optString("m", req.optString("method", "")).trim();
        if (m.length() == 0) {
            HttpResp.json(out, 200, J.err("", "E_BAD_ARG", "缺少 m").toString(), false);
            return;
        }
        JSONObject r = PrefsBridge.call(DevCfg.appContextRef(), m, req.optJSONObject("args"));
        HttpResp.json(out, 200, r.toString(), false);
    }

    private void webcfgGet(OutputStream out) throws IOException {
        JSONObject d = WebConfigBridge.read(DevCfg.appContextRef());
        HttpResp.json(out, 200, J.ok("", d).toString(), false);
    }

    private void webcfgSet(OutputStream out, String body) throws IOException {
        JSONObject req = safeObj(body);
        JSONObject vals = req.optJSONObject("values");
        if (vals == null) vals = req;
        JSONObject d = WebConfigBridge.write(DevCfg.appContextRef(), vals);
        HttpResp.json(out, 200, J.ok("", d).toString(), false);
    }

    private void gateway(OutputStream out, HttpRequest req, String body) throws IOException {
        Object ctx = DevCfg.appContextRef();
        if ("GET".equals(req.method)) {
            HttpResp.json(out, 200, J.ok("", VoiceGateway.readConfig(ctx)).toString(), false);
            return;
        }
        JSONObject r = safeObj(body);
        String act = r.optString("action", "status").trim();
        if ("ping".equals(act)) {
            HttpResp.json(out, 200, VoiceGateway.testGateway(ctx, r).toString(), false);
            return;
        }
        if ("ttsPreview".equals(act)) {
            HttpResp.json(out, 200, VoiceGateway.previewTts(ctx, r).toString(), false);
            return;
        }
        if ("sfTest".equals(act)) {
            HttpResp.json(out, 200, VoiceGateway.testSiliconFlow(ctx, r).toString(), false);
            return;
        }
        if ("xfTest".equals(act)) {
            HttpResp.json(out, 200, VoiceGateway.testXunfei(ctx, r).toString(), false);
            return;
        }
        if ("doubaoTest".equals(act)) {
            HttpResp.json(out, 200, VoiceGateway.testDoubao(ctx, r).toString(), false);
            return;
        }
        if ("dialogList".equals(act)) {
            int limit = r.optInt("limit", 20);
            HttpResp.json(out, 200, J.ok("", DialogLog.listJson(limit)).toString(), false);
            return;
        }
        if ("dialogClear".equals(act)) {
            DialogLog.clearAll();
            HttpResp.json(out, 200, J.ok("", DialogLog.listJson(20)).toString(), false);
            return;
        }
        if ("route".equals(act)) {
            IntentRouter.Decision dec = IntentRouter.decide(
                    r.optString("text", ""),
                    r.optBoolean("hasHa", false),
                    r.optBoolean("hasWeather", false));
            JSONObject res = J.obj();
            J.put(res, "route", dec.route.name());
            J.put(res, "action", dec.action);
            J.put(res, "query", dec.query);
            J.put(res, "reply", dec.reply);
            J.put(res, "args", dec.args);
            HttpResp.json(out, 200, J.ok("", res).toString(), false);
            return;
        }
        HttpResp.json(out, 200, J.ok("", VoiceGateway.readConfig(ctx)).toString(), false);
    }

    private void alarm(OutputStream out, HttpRequest req, String body) throws IOException {
        AlarmBridge.init(DevCfg.appContextRef());
        if ("GET".equals(req.method)) {
            HttpResp.json(out, 200, AlarmBridge.handle("list", null).toString(), false);
            return;
        }
        JSONObject r = safeObj(body);
        String act = r.optString("action", "list").trim();
        JSONObject args = r.optJSONObject("args");
        if (args == null) args = r;
        HttpResp.json(out, 200, AlarmBridge.handle(act, args).toString(), false);
    }

    private void engineOp(OutputStream out, HttpRequest req, String body) throws IOException {
        JSONObject r = safeObj(body);
        String act = "GET".equals(req.method) ? "state" : r.optString("action", "state").trim();
        if (act.length() == 0) act = "state";

        if ("xiaoai_state".equals(act)) {
            HttpResp.json(out, 200, J.ok("", VoiceGateway.xiaoaiState(DevCfg.appContextRef())).toString(), false);
            return;
        }
        if ("xiaoai_wake".equals(act)) {
            HttpResp.json(out, 200, VoiceGateway.wakeXiaoai(DevCfg.appContextRef()).toString(), false);
            return;
        }
        if ("xiaoai_restart".equals(act)) {
            HttpResp.json(out, 200, VoiceGateway.restartXiaoai(DevCfg.appContextRef()).toString(), false);
            return;
        }

        if (!DevCfg.engineReady() || bridge == null || !bridge.ready()) {
            JSONObject d = J.obj();
            J.put(d, "engine", false);
            J.put(d, "asrMaxDuration", Integer.valueOf(VoiceGateway.getAsrMaxDurationSec()));
            J.put(d, "asrBackSilMs", Integer.valueOf(VoiceGateway.getAsrBackSilMs()));
            if ("state".equals(act)) {
                HttpResp.json(out, 200, J.ok("", d).toString(), false);
            } else {
                HttpResp.json(out, 503,
                        J.err("", "E_NOT_READY", "语音引擎尚未就绪", d).toString(), false);
            }
            return;
        }

        boolean okAction = true;
        String detail = "";
        if ("mic_off".equals(act) || "stop_wakeup".equals(act)) {
            okAction = bridge.stopWakeup();
        } else if ("mic_on".equals(act) || "enter_wakeup".equals(act)) {
            okAction = bridge.enterWakeup();
        } else if ("wake".equals(act) || "enter_asr".equals(act)) {
            try {
                if ("1".equals(String.valueOf(bridge.callApi("getDormantStatus", null)))) {
                    bridge.callApi("closeSleepMode", null);
                }
            } catch (Throwable ignore) { }
            okAction = "enter_asr".equals(act) ? bridge.enterASR() : bridge.triggerWakeup();
            detail = "enter_asr".equals(act) ? "enterASR" : "triggerWakeup";
        } else if ("sleep_on".equals(act) || "sleep_off".equals(act)) {
            try {
                boolean sleepOn = "sleep_on".equals(act);
                Object ret = bridge.callApi(sleepOn ? "openSleepMode" : "closeSleepMode", null);
                VoiceGateway.setDormantLed(DevCfg.appContextRef(), sleepOn);
                if (!sleepOn) VoiceGateway.resumeWakeupAfterDormant(DevCfg.appContextRef());
                detail = String.valueOf(ret);
            } catch (Throwable t) {
                okAction = false;
                detail = t.getMessage();
            }
        } else if ("speak".equals(act)) {
            String text = r.optString("text", "").trim();
            if (text.length() == 0) {
                HttpResp.json(out, 200, J.err("", "E_BAD_ARG", "缺少 text").toString(), false);
                return;
            }
            okAction = bridge.speakLocalTts(text);
            detail = "playTTS";
        } else if ("asr_max".equals(act)) {
            int sec = r.optInt("duration", VoiceGateway.getAsrMaxDurationSec());
            VoiceGateway.setAsrMaxDurationSec(DevCfg.appContextRef(), sec);
            bridge.applyAsrMaxDuration(sec);
            if (r.has("backSilMs")) {
                int backMs = r.optInt("backSilMs", VoiceGateway.getAsrBackSilMs());
                VoiceGateway.setAsrBackSilMs(DevCfg.appContextRef(), backMs);
                bridge.applyAsrBackSilMs(backMs);
            }
            detail = VoiceGateway.getAsrMaxDurationSec() + "s/" + VoiceGateway.getAsrBackSilMs() + "ms";
        } else if ("asr_back_sil".equals(act)) {
            int backMs = r.optInt("backSilMs", r.optInt("durationMs", VoiceGateway.getAsrBackSilMs()));
            VoiceGateway.setAsrBackSilMs(DevCfg.appContextRef(), backMs);
            bridge.applyAsrBackSilMs(backMs);
            detail = String.valueOf(VoiceGateway.getAsrBackSilMs());
        } else if (!"state".equals(act)) {
            HttpResp.json(out, 200, J.err("", "E_BAD_ARG", "未知 engine action: " + act).toString(), false);
            return;
        }

        boolean isIdle = bridge.isIdle();
        boolean dormant = false;
        try {
            Object ds = bridge.callApi("getDormantStatus", null);
            dormant = "1".equals(String.valueOf(ds).trim());
        } catch (Throwable ignore) { }

        JSONObject d = J.obj();
        J.put(d, "engine", true);
        J.put(d, "applied", Boolean.valueOf(okAction));
        if (detail != null && detail.length() > 0) J.put(d, "detail", detail);
        J.put(d, "isIdle", Boolean.valueOf(isIdle));
        J.put(d, "micEnabled", Boolean.valueOf(!isIdle));
        J.put(d, "isWakeup", Boolean.valueOf(bridge.isWakeup()));
        J.put(d, "isASR", Boolean.valueOf(bridge.isASR()));
        J.put(d, "dormant", Boolean.valueOf(dormant));
        J.put(d, "asrMaxDuration", Integer.valueOf(VoiceGateway.getAsrMaxDurationSec()));
        J.put(d, "asrBackSilMs", Integer.valueOf(VoiceGateway.getAsrBackSilMs()));
        HttpResp.json(out, 200, okAction ? J.ok("", d).toString()
                : J.err("", "E_DEV_ERR", "操作未能生效: " + act, d).toString(), false);
    }

    /**
     * 扫码 / 登录通道。
     *
     * <pre>
     *   POST /voice {"m":"get_qrcode",  "args":{"app":"netease"}}
     *   POST /voice {"m":"qrcode_state","args":{"app":"netease","qrsig":"..."}}
     *   POST /voice {"m":"exit_login",  "args":{"app":"netease"}}
     *   GET  /voice/state                      → 通道健康（是否已 init、trace）
     * </pre>
     *
     * 语义映射由 VoiceBridge 负责；这里只做「懒初始化 + 错误翻译」。
     * 首次调用会走 xiaofei_Handler.init（5 个形参），失败时把失败原因
     * 逐项写进 msg —— 扫码不通时最需要知道的就是卡在哪一步，
     * 而不是笼统的 E_CHANNEL。
     */
    private void voice(OutputStream out, String body) throws IOException {
        JSONObject req = safeObj(body);

        /* GET /voice 或 {"m":"state"} → 只报健康，不触发 init */
        String m = req.optString("m", req.optString("method", "")).trim();
        if (m.length() == 0 || "state".equals(m) || "health".equals(m)) {
            JSONObject d = J.obj();
            VoiceBridge vb = voice;
            J.put(d, "engine", DevCfg.engineReady());
            J.put(d, "init", vb != null && vb.ready());
            J.put(d, "trace", vb == null ? "" : vb.initTrace());
            J.put(d, "lastError", vb == null ? "" : vb.lastError());
            J.put(d, "allowed", new org.json.JSONArray(
                    java.util.Arrays.asList(VoiceBridge.allowedList())));
            HttpResp.json(out, 200, J.ok("", d).toString(), false);
            return;
        }

        // 参数与白名单先判，别让「方法名写错」表现成「设备离线」
        if (!VoiceBridge.allowed(m)) {
            JSONObject d = J.obj();
            J.put(d, "allowed", new org.json.JSONArray(
                    java.util.Arrays.asList(VoiceBridge.allowedList())));
            HttpResp.json(out, 200, J.err("", "E_FORBIDDEN",
                    "方法不在白名单: " + m, d).toString(), false);
            return;
        }

        if (!DevCfg.engineReady()) {
            HttpResp.json(out, 503,
                    J.err("", "E_NOT_READY", "语音引擎尚未就绪").toString(), false);
            return;
        }

        /* ★ 这里不开超时、不分线程：init 可能耗时（内部起 4 个线程、建
         *   OkHttpClient），但扫码是低频人工操作，等 1~2 秒可以接受。
         *   不能超时后让前端重试 —— 重试会再叠一套心跳线程。 */
        JSONObject r = voiceCall(m, req.optJSONObject("args"));
        if (r == null) {
            HttpResp.json(out, 200, J.err("", "E_VOICE",
                    voice == null ? "voice 通道未初始化" : voice.lastError()).toString(), false);
        } else {
            HttpResp.json(out, 200, r.toString(), false);
        }
    }

    /**
     * 真正调 handler。把 VoiceBridge 创建/初始化/调用三件事串起来。
     * 返回 null 表示失败（原因在 voice.lastError()）。
     */
    private JSONObject voiceCall(String m, JSONObject args) {
        /* ★ 必须用 DevCfg.voiceBridge() 的共享实例：
         *   onEngine0 在主线程调 precreate() 把它建好，
         *   这里若自己 new 一个，预创建就白做了 —— HTTP 线程建单例会抛
         *   "Can't create handler inside thread that has not called Looper.prepare()"。
         *   真机踩过这一条，表现为 /voice 永远 E_VOICE「拿不到实例」。 */
        VoiceBridge vb = voice;
        if (vb == null) {
            synchronized (this) {
                if (voice == null) voice = DevCfg.voiceBridge();
                vb = voice;
            }
        }
        if (vb == null) {
            JSONObject e = J.obj();
            J.put(e, "channel", "voice");
            J.put(e, "m", m);
            return J.err("", "E_NOT_READY", "VoiceBridge 未就绪（engine 未到）", e);
        }
        String why = vb.ensure();
        if (why != null) {
            L.w("voice 通道不可用: " + why);
            /* ★ 一定要把 trace 带出去。排查时唯一有用的就是它：
             *   getInstance=null / 无参构造失败:xxx 这种能直接定位。
             *   早期这里 return null，回包里只有一句"拿不到实例"，
             *   等于把人扔回原点（真机踩过）。 */
            JSONObject e = J.obj();
            J.put(e, "channel", "voice");
            J.put(e, "m", m);
            J.put(e, "trace", vb.initTrace());
            J.put(e, "lastError", vb.lastError());
            return J.err("", "E_VOICE", why, e);
        }

        JSONObject d;
        if ("get_qrcode".equals(m)) {
            d = vb.getQr(aidOf(args));
        } else if ("qrcode_state".equals(m)) {
            d = vb.qrState(aidOf(args),
                    args == null ? "" : args.optString("qrsig", "").trim());
        } else if ("exit_login".equals(m)) {
            d = vb.exitLogin(args == null ? "" : args.optString("app", ""));
        } else if ("pipe".equals(m)) {
            /* 探测：走 xiaofei_Handler 的**原生消息入口** message_handler。
             *
             * args: {t: <p3 数值>, json: "<内层 JSON 字符串>"}
             *
             * 为什么要这个入口：直接反射 get_qrcode 会永久卡在 Thread.sleep
             * （150 秒不醒，真机实测）。smali 证据是 get_qrcode 只被
             * message_handler → ۟ۦۧۧ۟ 分发器调用，也就是小飞的真实入口是
             * **消息**而不是方法。p3 的取值被混淆，静态读不出来，只能实测。 */
            int t = args == null ? 0 : args.optInt("t", 0);
            String json = args == null ? "{}" : args.optString("json", "{}");
            d = vb.viaMessageHandler(t, json);
        } else if ("login_state".equals(m)) {
            /* 读/写 xiaofei_Handler.login_state（伪造登录态用）。
             * args: {value: <int>}  省略 value = 只读
             * 见 VoiceBridge.loginState 的注释说明为什么 verify 恒真还不够。 */
            Integer v = null;
            if (args != null && args.has("value")) {
                v = Integer.valueOf(args.optInt("value", 0));
            }
            d = vb.loginState(v);
        } else {
            d = vb.call(m, args);
        }
        if (d == null) {
            JSONObject e = J.obj();
            J.put(e, "channel", "voice");
            J.put(e, "m", m);
            J.put(e, "trace", vb.initTrace());
            return J.err("", "E_VOICE", vb.lastError(), e);
        }
        /* 二维码那条要额外给前端一个统一的 state 字段 */
        if ("qrcode_state".equals(m)) {
            J.put(d, "state", VoiceBridge.stateOf(d));
        }
        return J.ok("", d);
    }

    /** 平台 → pt_3rd_aid。数值不可改，Unisound 侧按它认平台（出自小飞前端） */
    private static int aidOf(JSONObject args) {
        String app = args == null ? "" : args.optString("app", "netease").trim();
        if ("qq".equals(app) || "qqmusic".equals(app) || "wx".equals(app)) return 100497308;
        if ("kuwo".equals(app) || "kuwo_qq".equals(app)) return 100243533;
        return 100495085;   // netease
    }

    private void cfgGet(OutputStream out, HttpRequest req) throws IOException {
        String name = req.param("name");
        if (name == null) name = req.param("sp");
        if (name == null || name.length() == 0) {
            HttpResp.json(out, 200, J.err("", "E_BAD_ARG", "缺少 name").toString(), false);
            return;
        }
        if (!AppClasses.spAllowed(name)) {
            HttpResp.json(out, 200,
                    J.err("", "E_FORBIDDEN", "sp 不在白名单: " + name).toString(), false);
            return;
        }
        String key = req.param("key");
        JSONObject d = J.obj();
        J.put(d, "name", name);
        if (key == null || key.length() == 0) {
            J.put(d, "all", sp.readAll(name));
        } else {
            J.put(d, "key", key);
            J.put(d, "value", sp.get(name, key));
        }
        HttpResp.json(out, 200, J.ok("", d).toString(), false);
    }

    private void cfgSet(OutputStream out, String body) throws IOException {
        JSONObject req = safeObj(body);
        String name = req.optString("name", "").trim();
        String key = req.optString("key", "").trim();
        if (name.length() == 0 || key.length() == 0) {
            HttpResp.json(out, 200, J.err("", "E_BAD_ARG", "缺少 name 或 key").toString(), false);
            return;
        }
        if (!AppClasses.spAllowed(name)) {
            HttpResp.json(out, 200,
                    J.err("", "E_FORBIDDEN", "sp 不在白名单: " + name).toString(), false);
            return;
        }
        boolean ok;
        if (req.optBoolean("remove", false)) {
            ok = sp.remove(name, key);
        } else {
            String v = req.optString("value", "");
            ok = sp.put(name, key, v);
            // 唤醒词这类改动要让原厂重建引擎状态，交给 CustomApiManager 处理，
            // 直接写 sp 只是改数据、不重建 —— 前端必须走 /api 才有效
            if (ok && "wakeupkeys".equals(name) && DevCfg.engineReady()) {
                L.w("直接写了 wakeupkeys，原厂引擎不会重建拾音状态；建议走 /api handleModifyWakeUpWord");
            }
        }
        JSONObject d = J.obj();
        J.put(d, "name", name);
        J.put(d, "key", key);
        J.put(d, "written", ok);
        HttpResp.json(out, 200, ok ? J.ok("", d).toString()
                : J.err("", "E_WRITE_FAIL", "写入失败", d).toString(), false);
    }

    // ---------------- 工具 ----------------

    private static JSONObject safeObj(String body) {
        if (body == null || body.trim().length() == 0) return J.obj();
        try {
            return new JSONObject(body.trim());
        } catch (Throwable t) {
            return J.obj();
        }
    }

    private static String stripSlash(String p) {
        if (p == null) return "";
        while (p.startsWith("/")) p = p.substring(1);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }
}
