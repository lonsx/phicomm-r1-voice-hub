package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * device 侧能力转发（→ 127.0.0.1:18080）。
 *
 * === 为什么要有这一层 ===
 * player（8080）与 device（18080）是两个进程、两个 APK。
 * 对外的口只有一个 8080 —— WebUI 和手机 App 只认这一个地址。
 * 所以 device 的能力必须由 Hub 反向转发过去，而不是让浏览器直连 18080
 * （18080 只绑回环，浏览器根本连不上，这是故意的）。
 *
 * === 哪些 op 归这里 ===
 *   cfg.*    配置项读写（唤醒词、发音人、氛围灯、休眠…）
 *   ai.*     AI 相关（原厂 CustomApiManager 里的能力）
 *   voice.*  语音/播报与扫码登录（device 侧 /voice 路由 → xiaofei_Handler）
 *   alarm.*  闹钟与提醒
 *   ha.*     智能家居
 *   device.order.* 直接下发原厂 ACT_PHICOMM_* 指令
 *
 * === 失败语义（关键）===
 * device 没装 / 没起来 / 引擎没就绪，都不能让前端看到"卡住"或空白。
 * 三种情况分别回独立的错误码，前端可以据此给出可操作的提示：
 *   E_DEV_OFFLINE   连不上 18080（device 包没装，或进程被杀了）
 *   E_DEV_TIMEOUT   连上了但 5 秒没回
 *   E_NOT_READY     device 回了 503（engine 还没初始化完）
 *
 * 超时统一 5 秒：device 侧最慢的是 TTS 试听（要等引擎起播），实测 < 2s，
 * 留一倍余量。再长就该是流式 op，不该走同步 HTTP。
 */
public final class DevProxy {

    /** 18080 只绑回环，所以这里永远连 127.0.0.1，不做任何地址配置 */
    static final String HOST = "127.0.0.1";
    static final int PORT = 18080;
    static final int TIMEOUT_MS = 5000;

    /**
     * /voice 专用读超时。
     *
     * device 侧 VoiceBridge 里给 get_qrcode 设了 25 秒异步超时，
     * 超时后会回 {"pending":true}。这里留到 60 秒，
     * 保证「device 的回包」先到达，而不是我们这边先断。
     */
    static final int VOICE_TIMEOUT_MS = 60000;
    /** /gateway (ttsPreview/ping) 需给网关合成留足超时，避免 5 秒断连掩盖真实原因 */
    static final int GATEWAY_TIMEOUT_MS = 25000;

    /** 归 device 管的 op 前缀（长的在前，匹配时取最长命中） */
    private static final String[] OWN_PREFIXES = {
            "cfg.", "ai.", "voice.", "alarm.", "ha.", "device.order.", "dev.", "api.",
    };

    private DevProxy() { }

    public static void install(OpRouter r) {
        OpRouter.Handler h = new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                if (!owns(op)) return null;      // 交回给下一级
                return forward(op, args);
            }
        };
        // 用前缀注册：这些 op 的具体名字由 device 侧决定，Hub 不需要逐个列举
        for (String p : OWN_PREFIXES) r.registerPrefix(p, h);
    }

    static boolean owns(String op) {
        if (op == null) return false;
        for (String p : OWN_PREFIXES) {
            if (op.startsWith(p)) return true;
        }
        return false;
    }

    /**
     * 把 op 翻译成 device 的 HTTP 请求。
     *
     * 映射规则（唯一一处翻译表，改这里就够）：
     *   device.order.xxx  → POST /order   {"type":"ACT_PHICOMM_xxx"|args.type, "arg":...}
     *   cfg.get/list      → GET  /cfg?name=...&key=...
     *   cfg.set/remove    → POST /cfg
     *   其它              → POST /api     {"m":args.m 或从 op 推导, "args":args}
     */
    static JSONObject forward(String op, JSONObject args) {
        try {
            // ★ 参数校验必须放在连通性之前：
            //   否则客户端拼错 op 时看到的是"device 离线"，会去重装包，白折腾。
            //   踩过：ai.xxx 不带 m 时报 E_DEV_OFFLINE，实际是客户端的锅。
            if (op.startsWith("device.order.")) return doOrder(op, args);
            /* ★ voice.* 必须在这里拦下来走 /voice，不能落到 doApi：
             *   doApi 打的是 /api（反射 CustomApiManager），
             *   而扫码能力在 xiaofei_Handler 上、由 /voice 路由暴露。
             *   踩过：AuthAgent 发 voice.call → /api → E_NO_METHOD，
             *   现象是「设备支持但界面总提示通道不可用」。 */
            if (op.startsWith("voice.")) return doVoice(op, args);
            if (op.startsWith("cfg.")) return doCfg(op, args);
            /* dev.health / dev.caps：直读 device 侧 /health 与 /caps。
             *
             * 为什么需要：devcfg 只绑 127.0.0.1，从 PC 无法直连 probe，
             * 而 logcat 里 DevCfg 的日志常常被原厂噪音淹没。
             * /health 的 trace 字段记录了「engine 是否就位、bridge 挂上没有」，
             * 是判断 handler 注册这一步有没有走通的唯一便捷入口。 */
            if ("dev.health".equals(op)) {
                JSONObject r = unwrap(http("GET", "/health", null));
                return r.optBoolean("ok", false) && !r.has("data") ? J.ok("", r) : r;
            }
            if ("dev.caps".equals(op)) {
                JSONObject r = unwrap(http("GET", "/caps", null));
                return !r.has("err") && !r.has("data") ? J.ok("", r) : r;
            }
            if ("dev.webcfg.get".equals(op)) return unwrap(http("GET", "/webcfg", null));
            if ("dev.webcfg.set".equals(op)) {
                return unwrap(http("POST", "/webcfg", args == null ? "{}" : args.toString()));
            }
            if ("dev.engine".equals(op)) {
                if (args == null || args.length() == 0 || "state".equals(args.optString("action", "state"))) {
                    return unwrap(http("GET", "/engine", null));
                }
                return unwrap(http("POST", "/engine", args.toString()));
            }
            if (op.startsWith("dev.gateway.")) {
                return unwrap(http("POST", "/gateway", args == null ? "{}" : args.toString(), GATEWAY_TIMEOUT_MS));
            }
            if (op.startsWith("alarm.")) {
                String act = op.substring("alarm.".length());
                JSONObject b = J.obj();
                J.put(b, "action", act);
                if (args != null) J.put(b, "args", args);
                return unwrap(http("POST", "/alarm", b.toString()));
            }
            if ("dev.prefs".equals(op) || "dev.prefs.call".equals(op)) return doPrefs(args);
            return doApi(op, args);
        } catch (Offline e) {
            return J.err("", "E_DEV_OFFLINE",
                    "device 侧 18080 未就绪（Unisound_MOD 包是否已安装并在运行？）");
        } catch (java.net.SocketTimeoutException e) {
            return J.err("", "E_DEV_TIMEOUT", "device 侧 5 秒未响应");
        } catch (Throwable t) {
            L.w("DevProxy 失败 op=" + op + " " + t);
            return J.err("", "E_DEV_ERR", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static JSONObject doOrder(String op, JSONObject args) throws IOException {
        String type = args.optString("type", "");
        // 参数校验前置，理由同 doApi
        if (type.length() == 0) {
            // device.order.ACT_PHICOMM_OPEN_SOUNDEFFECT → 取 op 后缀
            type = op.substring("device.order.".length());
        }
        JSONObject body = J.obj();
        J.put(body, "type", type);
        Object arg = args.opt("arg");
        if (arg != null) J.put(body, "arg", arg);
        return unwrap(http("POST", "/order", body.toString()));
    }

    private static JSONObject doCfg(String op, JSONObject args) throws IOException {
        String name = args.optString("name", args.optString("sp", ""));
        String key = args.optString("key", "");
        if (name.length() == 0) {
            return J.err("", "E_BAD_ARG", "cfg.* 需要 args.name（sp 文件名）");
        }
        if ("cfg.get".equals(op) || "cfg.list".equals(op) || "cfg.read".equals(op)) {
            String q = "/cfg?name=" + enc(name);
            if (key.length() > 0) q += "&key=" + enc(key);
            return unwrap(http("GET", q, null));
        }
        // cfg.set / cfg.remove / cfg.write
        JSONObject body = J.obj();
        J.put(body, "name", name);
        J.put(body, "key", key);
        if ("cfg.remove".equals(op) || args.optBoolean("remove", false)) {
            J.put(body, "remove", true);
        } else {
            J.put(body, "value", args.optString("value", ""));
        }
        return unwrap(http("POST", "/cfg", body.toString()));
    }

    /**
     * voice.* → POST /voice
     *
     * op 与方法名的对应关系（只有这一个约定，改这里就够）：
     *   voice.call       显式指定方法：args.m，其余字段作为参数体
     *   voice.qr.get     → get_qrcode
     *   voice.qr.state   → qrcode_state
     *   voice.logout     → exit_login
     *   voice.state      → 通道健康（GET /voice，不触发 init）
     */
    private static JSONObject doVoice(String op, JSONObject args) throws IOException {
        if ("voice.state".equals(op) || "voice.health".equals(op)) {
            return unwrap(http("GET", "/voice", null));
        }
        String m;
        if ("voice.call".equals(op)) {
            m = args.optString("m", args.optString("method", ""));
            if (m.length() == 0) {
                return J.err("", "E_BAD_ARG", "voice.call 需要 args.m（如 get_qrcode）");
            }
        } else if ("voice.qr.get".equals(op)) {
            m = "get_qrcode";
        } else if ("voice.qr.state".equals(op)) {
            m = "qrcode_state";
        } else if ("voice.logout".equals(op)) {
            m = "exit_login";
        } else if ("voice.pipe".equals(op)) {
            /* 原生消息入口：args.t 是 p3，args.json 是内层 JSON 字符串。
             * 参数体直接透传，device 侧 VoiceBridge.viaMessageHandler 接。 */
            m = "pipe";
        } else {
            // 非扫码/通道指令（如 voice.tts.probe）交回 doApi（/api）处理，缺 args.m 时报 E_BAD_ARG
            return doApi(op, args);
        }

        // 参数体：voice.call 时把 args 里的 m 摘掉，其余原样传；
        // 其它情况整包传（device 侧按 app/qrsig 之类取字段）
        JSONObject body = J.obj();
        J.put(body, "m", m);
        JSONObject payload = J.obj();
        if (args != null) {
            java.util.Iterator<?> it = args.keys();
            while (it.hasNext()) {
                String k = String.valueOf(it.next());
                if ("m".equals(k) || "method".equals(k)) continue;
                J.put(payload, k, args.opt(k));
            }
        }
        J.put(body, "args", payload);
        // ★ 60 秒：device 侧 get_qrcode 自带 25 秒异步超时，留足余量
        return unwrap(http("POST", "/voice", body.toString(), VOICE_TIMEOUT_MS));
    }

    private static JSONObject doPrefs(JSONObject args) throws IOException {
        String m = args == null ? "" : args.optString("m", args.optString("method", ""));
        if (m.length() == 0) {
            return J.err("", "E_BAD_ARG", "dev.prefs 需要 args.m（如 getDeviceNick）");
        }
        JSONObject body = J.obj();
        J.put(body, "m", m);
        Object a = args.opt("args");
        if (a != null) J.put(body, "args", a);
        return unwrap(http("POST", "/prefs", body.toString()));
    }

    private static JSONObject doApi(String op, JSONObject args) throws IOException {
        // 客户端可以直接指定方法名（args.m），否则由 op 推导：
        //   cfg.wakeword.set → setup 由调用方传 m=handleModifyWakeUpWord
        String m = args == null ? "" : args.optString("m", args.optString("method", ""));
        if (m.length() == 0) {
            // 先判参数再连 socket：参数问题不该表现成"设备离线"
            return J.err("", "E_BAD_ARG",
                    "该 op 需要指明原厂方法名：args.m（如 handleModifyWakeUpWord）");
        }
        JSONObject payload;
        if (args.has("args") && args.optJSONObject("args") != null) {
            payload = args.optJSONObject("args");
        } else {
            payload = J.obj();
            java.util.Iterator<?> it = args.keys();
            while (it.hasNext()) {
                String k = String.valueOf(it.next());
                if ("m".equals(k) || "method".equals(k)) continue;
                J.put(payload, k, args.opt(k));
            }
        }
        JSONObject body = J.obj();
        J.put(body, "m", m);
        J.put(body, "args", payload);
        return unwrap(http("POST", "/api", body.toString()));
    }

    /** device 的回包已经是 {ok,err,...} 形态，直接透出；但要补上 op 的 id */
    private static JSONObject unwrap(JSONObject r) {
        return r == null ? J.err("", "E_DEV_ERR", "device 回包为空") : r;
    }

    // ---------------- 极简 HTTP 客户端 ----------------

    /**
     * 为什么手写不用 HttpURLConnection：
     *   - R1 上 HttpURLConnection 会隐式走代理设置与 DNS，回环地址也可能被劫持到
     *     PcapDNSProxy 之类的工具（PC 上踩过）；裸 Socket 连 IP 最稳。
     *   - 只支持 Content-Length 响应，够用且行为可预测。
     */
    static JSONObject http(String method, String path, String body) throws IOException {
        return http(method, path, body, TIMEOUT_MS);
    }

    /**
     * 带自定义读超时的版本。
     *
     * ★ /voice 必须用长超时：device 侧的 get_qrcode 内部要跑 25 秒以上
     *   （它自己带 25 秒异步超时，超时后回 {pending:true}）。
     *   用默认 5 秒会在 device 还没回包时就断连，前端只会看到
     *   "device 侧 5 秒未响应"——明明通道是通的（真机踩过）。
     */
    private static final Object POOL_LOCK = new Object();
    private static Socket idleSock;
    private static InputStream idleIn;
    private static OutputStream idleOut;
    private static long idleAtMs;
    private static final long IDLE_TTL_MS = 15000L;

    static JSONObject http(String method, String path, String body, int timeoutMs)
            throws IOException {
        byte[] payload = body == null ? new byte[0] : body.getBytes("UTF-8");
        StringBuilder h = new StringBuilder(256);
        h.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        h.append("Host: ").append(HOST).append(':').append(PORT).append("\r\n");
        h.append("Connection: keep-alive\r\n");
        if (payload.length > 0) {
            h.append("Content-Type: application/json\r\n");
            h.append("Content-Length: ").append(payload.length).append("\r\n");
        }
        h.append("\r\n");
        byte[] headBytes = h.toString().getBytes("UTF-8");

        // 优先尝试复用空闲长连接；若远端已断开则透明重建一次
        for (int attempt = 0; attempt < 2; attempt++) {
            Socket s = null;
            InputStream in = null;
            OutputStream out = null;
            boolean reused = false;
            if (attempt == 0) {
                synchronized (POOL_LOCK) {
                    if (idleSock != null && (System.currentTimeMillis() - idleAtMs) < IDLE_TTL_MS
                            && !idleSock.isClosed()) {
                        s = idleSock;
                        in = idleIn;
                        out = idleOut;
                        idleSock = null;
                        idleIn = null;
                        idleOut = null;
                        reused = true;
                    } else if (idleSock != null) {
                        closeQuiet(idleSock);
                        idleSock = null;
                        idleIn = null;
                        idleOut = null;
                    }
                }
            }
            if (s == null) {
                s = new Socket();
                try {
                    s.setTcpNoDelay(true);
                    s.connect(new InetSocketAddress(HOST, PORT), Math.min(timeoutMs, 5000));
                    in = new java.io.BufferedInputStream(s.getInputStream(), 8192);
                    out = s.getOutputStream();
                } catch (java.net.ConnectException e) {
                    closeQuiet(s);
                    throw new Offline();
                } catch (IOException e) {
                    closeQuiet(s);
                    throw e;
                }
            }
            boolean returnToPool = false;
            try {
                s.setSoTimeout(timeoutMs);
                out.write(headBytes);
                if (payload.length > 0) out.write(payload);
                out.flush();

                boolean[] canKeepAlive = new boolean[1];
                JSONObject resp = readResponse(in, canKeepAlive);
                returnToPool = canKeepAlive[0];
                return resp;
            } catch (IOException e) {
                closeQuiet(s);
                if (reused && attempt == 0) continue;
                if (e instanceof java.net.ConnectException) throw new Offline();
                throw e;
            } finally {
                if (returnToPool) {
                    Socket stale = null;
                    synchronized (POOL_LOCK) {
                        if (idleSock == null) {
                            idleSock = s;
                            idleIn = in;
                            idleOut = out;
                            idleAtMs = System.currentTimeMillis();
                        } else {
                            stale = s;
                        }
                    }
                    if (stale != null) closeQuiet(stale);
                } else {
                    closeQuiet(s);
                }
            }
        }
        throw new Offline();
    }

    private static void closeQuiet(Socket s) {
        try { if (s != null) s.close(); } catch (Throwable ignore) { }
    }

    private static JSONObject readResponse(InputStream in, boolean[] canKeepAlive) throws IOException {
        String status = line(in);
        if (status == null) throw new IOException("空响应");
        int code = 0;
        String[] parts = status.split(" ");
        if (parts.length >= 2) {
            try { code = Integer.parseInt(parts[1]); } catch (Throwable ignore) { }
        }
        int len = -1;
        boolean connClose = false;
        String hl;
        while ((hl = line(in)) != null && hl.length() > 0) {
            int c = hl.indexOf(':');
            if (c > 0) {
                String k = hl.substring(0, c).trim();
                String v = hl.substring(c + 1).trim();
                if ("content-length".equalsIgnoreCase(k)) {
                    try { len = Integer.parseInt(v); } catch (Throwable ignore) { }
                } else if ("connection".equalsIgnoreCase(k) && v.toLowerCase(java.util.Locale.US).indexOf("close") >= 0) {
                    connClose = true;
                }
            }
        }
        byte[] body;
        if (len >= 0) {
            body = new byte[len];
            int off = 0;
            while (off < len) {
                int r = in.read(body, off, len - off);
                if (r < 0) break;
                off += r;
            }
            if (canKeepAlive != null && off == len && !connClose) canKeepAlive[0] = true;
        } else {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            body = bos.toByteArray();
        }
        String text = new String(body, "UTF-8").trim();
        JSONObject o;
        try {
            o = text.length() == 0 ? J.obj() : new JSONObject(text);
        } catch (Throwable t) {
            L.w("device 回包不是 JSON（code=" + code + "）: " + text);
            return J.err("", "E_DEV_BAD_RESP", "device 回包不是 JSON，HTTP " + code);
        }
        // 503 语义化：engine 未就绪，前端据此提示"等语音引擎起来再试"
        if (code == 503) {
            J.put(o, "ok", false);
            if (o.optString("err", "").length() == 0) J.put(o, "err", "E_NOT_READY");
        }
        return o;
    }

    /** 逐字节读一行（不用 BufferedReader：它预读会吞掉 body） */
    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
            if (buf.size() > 8192) throw new IOException("行过长");
        }
        if (!any) return null;
        return new String(buf.toByteArray(), "UTF-8");
    }

    private static String enc(String s) {
        if (s == null) return "";
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    /** 连不上 18080 */
    private static final class Offline extends IOException {
        Offline() { super("device offline"); }
    }

    /** 探活：给 hub.info / 前端展示 device 侧是否可用 */
    public static boolean deviceOnline() {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(HOST, PORT), 600);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { s.close(); } catch (Throwable ignore) { }
        }
    }
}
