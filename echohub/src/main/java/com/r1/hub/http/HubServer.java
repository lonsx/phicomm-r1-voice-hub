package com.r1.hub.http;

import com.r1.hub.Hub;
import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.ops.OpRouter;
import com.r1.hub.ws.WsCodec;
import com.r1.hub.ws.WsSession;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * EchoHub 的服务端。
 *
 * 一个进程一个端口：8080，同时提供
 *   - GET /  /app.js /app.css /ui.json  → WebUI
 *   - GET /health                       → 探活
 *   - GET /ws (Upgrade: websocket)      → 控制通道（App 与 WebUI 共用）
 *
 * 线程模型：
 *   accept 线程 1 个 → 每个连接 1 个线程（R1 上同时连 2~3 个客户端，够用）
 *   不引入线程池：线程池在低内存设备上更容易出怪问题，且这里连接数极少。
 */
public final class HubServer implements WsSession.OpDispatcher {

    public static final int PORT_DEFAULT = 8080;

    private final int port;
    private final OpRouter router;
    private final WebUi ui;

    private ServerSocket server;
    private Thread acceptThread;
    private volatile boolean running = false;

    private final List<WsSession> sessions = new ArrayList<WsSession>();
    private final AtomicInteger sessionSeq = new AtomicInteger(0);
    private java.util.concurrent.ExecutorService rpcPool;

    public HubServer(int port, OpRouter router, WebUi ui) {
        this.port = port;
        this.router = router;
        this.ui = ui;
    }

    // ---------------- 生命周期 ----------------

    public synchronized void start() throws IOException {
        if (running) return;
        String bindHost = System.getProperty("r1.bind.host", "").trim();
        InetAddress bindAddr = bindHost.isEmpty() ? null : InetAddress.getByName(bindHost);
        server = new ServerSocket(port, 64, bindAddr);
        java.util.concurrent.ThreadPoolExecutor exec = new java.util.concurrent.ThreadPoolExecutor(
                6, 6, 45L, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<Runnable>(64),
                new java.util.concurrent.ThreadFactory() {
                    private final AtomicInteger n = new AtomicInteger(0);
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "hub-rpc-" + n.incrementAndGet());
                        t.setDaemon(true);
                        return t;
                    }
                });
        exec.allowCoreThreadTimeOut(true);
        rpcPool = exec;
        // 关掉 Nagle：播放控制是小包，延迟比吞吐重要
        running = true;
        L.i("Hub 监听 " + (bindAddr == null ? "0.0.0.0" : bindHost) + ":" + port
                + " (仅允许局域网/本机访问)  ops=" + router.ops().size());

        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() { acceptLoop(); }
        }, "hub-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public synchronized void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Throwable ignore) { }
        if (rpcPool != null) {
            try { rpcPool.shutdownNow(); } catch (Throwable ignore) { }
            rpcPool = null;
        }
        List<WsSession> copy;
        synchronized (sessions) { copy = new ArrayList<WsSession>(sessions); }
        for (WsSession s : copy) s.close(1001, "服务重启");
        synchronized (sessions) { sessions.clear(); }
        L.i("Hub 已停止");
    }

    public boolean running() { return running; }
    public int port() { return port; }

    private void acceptLoop() {
        while (running) {
            Socket s = null;
            try {
                s = server.accept();
                s.setTcpNoDelay(true);
                // 防止半连接/僵尸 HTTP 连接永久阻塞解析线程；升级为 WS 后再放开超时
                s.setSoTimeout(15000);
                dispatch(s);
            } catch (Throwable t) {
                if (running) {
                    L.w("accept 异常: " + t.getMessage());
                }
                try { if (s != null) s.close(); } catch (Throwable ignore) { }
            }
        }
    }

    /** 每个连接一个线程 */
    private void dispatch(final Socket sock) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() { serve(sock); }
        }, "hub-conn-" + sessionSeq.incrementAndGet());
        t.setDaemon(true);
        t.start();
    }

    /** 处理一条 TCP 连接：仅允许局域网/本机访问，支持 HTTP Keep-Alive 与 WS 升级 */
    private void serve(Socket sock) {
        String peer = String.valueOf(sock.getRemoteSocketAddress());
        try {
            if (!NetAcl.isLanOrLoopback(sock.getInetAddress())) {
                L.w("拒绝非局域网访问 peer=" + peer);
                try {
                    OutputStream errOut = sock.getOutputStream();
                    HttpResp.setContext(null, Boolean.FALSE);
                    HttpResp.error(errOut, 403, "仅允许局域网或本机访问", false);
                } finally {
                    HttpResp.clearContext();
                    try { sock.close(); } catch (Throwable ignore) { }
                }
                return;
            }

            InputStream in = new java.io.BufferedInputStream(sock.getInputStream(), 8192);
            OutputStream out = new BufferedOutputStream(sock.getOutputStream(), 8192);
            boolean isLoopback = sock.getInetAddress() != null
                    && sock.getInetAddress().isLoopbackAddress();

            for (int reqIdx = 0; reqIdx < 64; reqIdx++) {
                HttpRequest req = HttpRequest.parse(in);
                if (req == null) break;

                String origin = req.header("origin");
                if (!NetAcl.isAllowedOrigin(origin)) {
                    L.w("拒绝非局域网 Origin peer=" + peer + " origin=" + origin);
                    HttpResp.setContext(null, Boolean.FALSE);
                    HttpResp.error(out, 403, "仅允许局域网来源访问", false);
                    break;
                }

                // --- CORS 预检 ---
                if ("OPTIONS".equals(req.method)) {
                    boolean ka = req.keepAlive();
                    HttpResp.preflight(out, origin, ka);
                    if (!ka) break;
                    continue;
                }

                // --- WS 升级 ---
                // 注意：stripSlash 已去掉首尾斜杠，同时兼容旧客户端连 "/" 与新客户端连 "/ws"
                String wsPath = stripSlash(req.path);
                if (req.isWebSocketUpgrade() && ("ws".equals(wsPath) || wsPath.isEmpty())) {
                    String key = req.header("sec-websocket-key");
                    if (key == null) {
                        HttpResp.setContext(origin, Boolean.FALSE);
                        HttpResp.error(out, 400, "缺少 Sec-WebSocket-Key", false);
                        break;
                    }
                    out.write(WsCodec.handshakeResponse(key).getBytes("ASCII"));
                    out.flush();

                    HttpResp.clearContext();
                    try { sock.setSoTimeout(0); } catch (Throwable ignore) { }
                    WsSession s = new WsSession(peer, in, out, this);
                    // 从 query 判断客户端类型：App 会带 ?c=app
                    String kind = req.param("c");
                    s.setClientKind(kind == null ? "web" : kind);
                    s.run();  // onOpen 发出 welcome 后再入 sessions，直到连接结束
                    return;
                }

                String spath = stripSlash(req.path);
                boolean ka = req.keepAlive();

                // --- 本地回环内部 RPC：POST /op（供 device 侧网关/闹钟调 player op）---
                if ("POST".equals(req.method) && "op".equals(spath)) {
                    if (!isLoopback) {
                        HttpResp.setContext(origin, Boolean.FALSE);
                        HttpResp.error(out, 403, "只允许本机回环访问", false);
                        break;
                    }
                    HttpResp.setContext(origin, Boolean.valueOf(ka));
                    String reqBody = req.readBody(in, 512 * 1024);
                    JSONObject resp = router.dispatch(reqBody);
                    HttpResp.json(out, 200, (resp == null ? J.err("", "E_NULL", "无响应") : resp).toString(), ka);
                    if (!ka) break;
                    continue;
                }

                // --- 文件上传：POST /upload?name=xxx.apk（写到 /data/local/tmp/）---
                if ("POST".equals(req.method) && "upload".equals(spath)) {
                    HttpResp.setContext(origin, Boolean.FALSE);
                    handleUpload(req, in, out);
                    break;
                }

                // --- 普通 HTTP（只支持 GET，/play 兼容 HEAD）---
                if (!"GET".equals(req.method) && !("HEAD".equals(req.method) && "/play".equals(req.path))) {
                    HttpResp.setContext(origin, Boolean.FALSE);
                    HttpResp.error(out, 405, "只支持 GET", false);
                    break;
                }

                HttpResp.setContext(origin, Boolean.valueOf(ka));
                if (com.r1.hub.ops.DirectMusicProxy.handle(req, out, isLoopback)) {
                    break; // 代理流直接接管并结束连接
                }
                serveHttp(req, out, isLoopback, ka);
                if (!ka || "favicon.ico".equals(spath)) break;
            }
            sock.close();
        } catch (Throwable t) {
            if (!(t instanceof java.net.SocketTimeoutException)) {
                L.w("连接处理异常 peer=" + peer + " " + t.getMessage());
            }
            try { sock.close(); } catch (Throwable ignore) { }
        } finally {
            HttpResp.clearContext();
        }
    }

    private void serveHttp(HttpRequest req, OutputStream out, boolean isLoopback, boolean ka) throws IOException {
        String path = stripSlash(req.path);

        if (path.isEmpty()) {
            WebUi.Asset a = ui.asset("/index.html");
            if (a == null) {
                HttpResp.error(out, 500, "WebUI 资源缺失，请检查 APK assets/webui", false);
                return;
            }
            HttpResp.bytes(out, a.contentType, a.data, a.etag, false);
            return;
        }
        if ("health".equals(path)) {
            JSONObject o = J.obj();
            J.put(o, "ok", true);
            J.put(o, "ver", Hub.VERSION);
            J.put(o, "sessions", sessionCount());
            HttpResp.json(out, 200, o.toString(), false);
            return;
        }
        if ("ui.json".equals(path)) {
            HttpResp.json(out, 200, ui.uiJsonBody(), false);
            return;
        }

        // ---- 配置接口（给 App 端 panel 页面用，因为它是 fetch 相对路径）----
        // 为什么走 GET：HttpRequest.parse 目前不读 body，
        // 为了不动底层解析器，写操作统一用 query 传值。
        //   GET /api/cfg                  → 全量配置
        //   GET /api/cfg?prefix=gw.       → 前缀子集
        //   GET /api/cfg/set?key=x&value=y→ 写单项
        //   GET /api/cfg/set?values={json}→ 批量写
        if ("api/cfg".equals(path)) {
            String prefix = req.param("prefix");
            JSONObject o = J.obj();
            J.put(o, "ok", true);
            J.put(o, "values", prefix == null
                    ? com.r1.hub.ops.ConfigAgent.snapshot()
                    : com.r1.hub.ops.ConfigAgent.snapshotPrefix(prefix));
            HttpResp.json(out, 200, o.toString(), false);
            return;
        }
        if ("api/cfg/set".equals(path)) {
            String batch = req.param("values");
            String err;
            if (batch != null && batch.length() > 0) {
                JSONObject vals;
                try {
                    vals = new JSONObject(batch);
                } catch (Throwable t) {
                    HttpResp.json(out, 200,
                            "{\"ok\":false,\"err\":\"E_BAD_JSON\"}", false);
                    return;
                }
                err = com.r1.hub.ops.ConfigAgent.setAll(vals);
            } else {
                String key = req.param("key");
                String value = req.param("value");
                err = com.r1.hub.ops.ConfigAgent.set(key, value);
            }
            JSONObject o = J.obj();
            J.put(o, "ok", err == null);
            if (err != null) J.put(o, "err", err);
            J.put(o, "values", com.r1.hub.ops.ConfigAgent.snapshot());
            HttpResp.json(out, 200, o.toString(), false);
            return;
        }

        if ("favicon.ico".equals(path)) {
            // 老浏览器会要，给个 204 省流量
            out.write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n"
                    .getBytes("ASCII"));
            out.flush();
            return;
        }

        WebUi.Asset a = ui.asset("/" + path);
        if (a == null) {
            HttpResp.notFound(out, false);
            return;
        }
        // ETag 命中直接 304
        String inm = req.header("if-none-match");
        if (inm != null && inm.indexOf(a.etag) >= 0) {
            HttpResp.notModified(out, a.etag, false);
            return;
        }
        HttpResp.bytes(out, a.contentType, a.data, a.etag, false);
    }

    private void handleUpload(HttpRequest req, InputStream in, OutputStream out) throws IOException {
        int len = req.contentLength();
        if (len <= 0 || len > 64 * 1024 * 1024) {
            HttpResp.json(out, 200, J.err("", "E_BAD_ARG", "文件大小需在 1B ~ 64MB 之间").toString(), false);
            return;
        }
        String rawName = req.param("name");
        if (rawName == null || rawName.trim().isEmpty()) rawName = "upload_" + System.currentTimeMillis() + ".bin";
        String safeName = rawName.replaceAll("[^A-Za-z0-9._-]", "_");
        java.io.File dir = new java.io.File("/data/local/tmp");
        if (!dir.exists() || !dir.canWrite()) dir = new java.io.File(System.getProperty("java.io.tmpdir", "/tmp"));
        java.io.File dst = new java.io.File(dir, safeName);
        boolean completed = false;
        java.io.FileOutputStream fos = new java.io.FileOutputStream(dst);
        try {
            byte[] buf = new byte[8192];
            int rem = len;
            while (rem > 0) {
                int r = in.read(buf, 0, Math.min(buf.length, rem));
                if (r < 0) break;
                fos.write(buf, 0, r);
                rem -= r;
            }
            fos.flush();
            completed = (rem == 0);
        } finally {
            fos.close();
        }
        if (!completed) {
            try { dst.delete(); } catch (Throwable ignore) { }
            HttpResp.json(out, 200, J.err("", "E_INCOMPLETE", "文件上传未完整接收").toString(), false);
            return;
        }
        JSONObject d = J.obj();
        J.put(d, "path", dst.getAbsolutePath());
        J.put(d, "size", Long.valueOf(dst.length()));
        HttpResp.json(out, 200, J.ok("", d).toString(), false);
    }

    private static String stripSlash(String p) {
        if (p == null) return "";
        while (p.startsWith("/")) p = p.substring(1);
        while (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    // ---------------- WsSession.OpDispatcher ----------------

    @Override
    public void onOpen(WsSession s) {
        L.i("客户端接入 peer=" + s.peer() + " kind=" + s.clientKind());
        JSONObject w = J.obj();
        J.put(w, "event", "welcome");
        JSONObject d = J.obj();
        J.put(d, "ver", Hub.VERSION);
        J.put(d, "port", port);
        J.put(d, "proto", 1);
        J.put(w, "data", d);
        s.send(w);
        s.sendRaw(J.flat(J.event("status", null)));
        synchronized (sessions) {
            if (!s.isClosed() && !sessions.contains(s)) sessions.add(s);
        }
    }

    @Override
    public void onText(WsSession s, String text) {
        // 会话级 op：必须知道是哪个 session，所以不进 OpRouter（Handler 拿不到 session）
        JSONObject peek = null;
        try {
            peek = new JSONObject(text);
        } catch (Throwable ignore) { }
        String peekOp = peek == null ? "" : peek.optString("op", "");
        if ("hub.subscribe".equals(peekOp)) {
            s.send(handleSubscribe(s, peek));
            return;
        }
        if ("screen.stream.start".equals(peekOp)) {
            s.setScreenStreaming(true);
        } else if ("screen.stream.stop".equals(peekOp)) {
            s.setScreenStreaming(false);
            if (screenSubscriberCount() > 0) {
                // 仍有其他客户端在订阅屏幕流，只停当前会话、不杀全局抓屏线程
                String id = peek != null ? peek.optString("id", "") : "";
                JSONObject okResp = J.ok(id, J.obj());
                s.send(okResp);
                return;
            }
        }
        final WsSession targetSession = s;
        final String rawMsg = text;
        final String opName = peekOp;
        final String reqId = peek != null ? peek.optString("id", "") : "";
        java.util.concurrent.ExecutorService pool = this.rpcPool;
        if (pool == null) {
            dispatchRpcAndSend(targetSession, rawMsg, opName);
            return;
        }
        try {
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    dispatchRpcAndSend(targetSession, rawMsg, opName);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException re) {
            L.w("RPC 队列已满，拒绝 op=" + opName);
            if ("screen.stream.start".equals(opName)) targetSession.setScreenStreaming(false);
            targetSession.send(J.err(reqId, "E_BUSY", "服务繁忙，请稍后重试"));
        }
    }

    private void dispatchRpcAndSend(WsSession s, String text, String peekOp) {
        if (s.isClosed()) return;
        JSONObject resp = router.dispatch(text);
        if (resp != null && !s.isClosed()) s.send(resp);
        if ("screen.stream.start".equals(peekOp) && (resp == null || !resp.optBoolean("ok", false))) {
            s.setScreenStreaming(false);
        }
    }

    /**
     * hub.subscribe 的参数：
     *   args.events  : 字符串数组，要订阅的事件名；null 或缺失 = 全收
     *   args.replace : 是否替换已有订阅（默认 true）
     * 返回当前生效的订阅列表。
     */
    private JSONObject handleSubscribe(WsSession s, JSONObject req) {
        String id = req.optString("id", "");
        JSONObject args = J.args(req);
        org.json.JSONArray arr = args.optJSONArray("events");
        java.util.List<String> names = null;
        if (arr != null) {
            names = new java.util.ArrayList<String>();
            for (int i = 0; i < arr.length(); i++) {
                // ★ 不用 optString(int, String)：本地 org.json 桩只实现了 optString(int)，
                //   Android 真机上两个重载都有，但为了桌面测试也能过，统一走单参 + 判空。
                Object raw = arr.opt(i);
                String n = raw == null ? "" : String.valueOf(raw);
                if (n.length() > 0) names.add(n);
            }
        }
        if (names != null && args.optBoolean("replace", true)) {
            s.setSubscriptions(names);
        } else if (names != null) {
            java.util.Set<String> cur = s.subscriptions();
            java.util.List<String> merged = new java.util.ArrayList<String>();
            if (cur != null) merged.addAll(cur);
            for (String n : names) if (!merged.contains(n)) merged.add(n);
            s.setSubscriptions(merged);
        } else {
            s.setSubscriptions(null);   // 全收
        }

        JSONObject d = J.obj();
        java.util.Set<String> now = s.subscriptions();
        J.put(d, "events", now == null ? org.json.JSONObject.NULL
                : new org.json.JSONArray(now));
        J.put(d, "all", now == null);
        L.i("订阅更新 peer=" + s.peer() + " -> " + (now == null ? "全部" : now.toString()));
        return J.ok(id, d);
    }

    @Override
    public void onClose(WsSession s, String reason) {
        synchronized (sessions) { sessions.remove(s); }
        L.i("客户端断开 peer=" + s.peer() + " " + reason);
    }

    // ---------------- 广播 ----------------

    /**
     * 广播事件。按会话订阅过滤：
     *   - 会话没订阅过（subs == null）→ 全收，兼容老客户端
     *   - 订阅了 → 只推它要的事件名
     * 事件名取 event.optString("event")，取不到就当成 status。
     */
    public void broadcast(JSONObject event) {
        String name = event == null ? null : event.optString("event", "status");
        List<WsSession> copy;
        synchronized (sessions) { copy = new ArrayList<WsSession>(sessions); }
        for (WsSession s : copy) {
            if (s.isClosed()) continue;
            if (name != null && !s.wants(name)) continue;
            s.send(event);
        }
    }

    public void broadcastBinary(byte[] frame) {
        List<WsSession> copy;
        synchronized (sessions) { copy = new ArrayList<WsSession>(sessions); }
        for (WsSession s : copy) {
            if (s.isClosed() || !s.isScreenStreaming()) continue;
            s.sendBinary(frame);
        }
    }

    public int screenSubscriberCount() {
        int n = 0;
        synchronized (sessions) {
            for (WsSession s : sessions) {
                if (!s.isClosed() && s.isScreenStreaming()) n++;
            }
        }
        return n;
    }

    /** 当前所有会话（订阅管理用） */
    public List<WsSession> allSessions() {
        synchronized (sessions) { return new ArrayList<WsSession>(sessions); }
    }

    public int sessionCount() {
        synchronized (sessions) { return sessions.size(); }
    }

    /** 供 ui.info 上报的本机地址（取第一个非回环 IP） */
    public static String localIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> en =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignore) { }
        return "127.0.0.1";
    }
}
