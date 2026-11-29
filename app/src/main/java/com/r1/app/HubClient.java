package com.r1.app;

import org.json.JSONObject;

/**
 * Hub 协议 v1 —— 手机端与音箱唯一入口的通信封装。
 *
 * 信封格式（与 docs/架构设计.md 一致）：
 *   请求  {"id":"c-1","op":"player.volume.set","args":{"vol":42}}
 *   响应  {"id":"c-1","ok":true,"data":{...}}
 *   事件  {"event":"state","data":{...}}
 *
 * 传输层复用 R1Client 的 WebSocket 实现（同一端口 8080）。
 * 若音箱尚未刷入 Hub，则退化到直连 EchoService 的旧消息格式（compat 模式）。
 */
public class HubClient {

    public interface Callback {
        void onResult(String id, boolean ok, JSONObject data, String err);
        void onEvent(String event, JSONObject data);
        void onReady(boolean hubAvailable);
        void onClosed(String reason);
    }

    private final R1Client ws;
    private final Callback cb;
    private int seq = 0;
    /** Hub 是否可用。连接后收到 welcome 事件即为 true */
    private volatile boolean hubMode = false;

    public HubClient(String host, int port, Callback cb) {
        this.cb = cb;
        this.ws = new R1Client(host, port, new R1Client.Listener() {
            @Override
            public void onOpen() {
                // Hub 会主动推 welcome；拿不到就认为是老版本 EchoService
                ws.send("{\"op\":\"hub.hello\",\"id\":\"hello-1\"}");
            }

            @Override
            public void onInfo(JSONObject info) {
                // 直连 EchoService 时的回包（compat 模式）
                if (hubMode) return;
                if (cb != null) cb.onEvent("state", info);
            }

            @Override
            public void onMessage(JSONObject msg) {
                handle(msg);
            }

            @Override
            public void onBinary(byte[] data) {
                if (cb != null) cb.onEvent("screen.frame", null);
                frameCb.onFrame(data);
            }

            @Override
            public void onClose(int code, String reason) {
                if (cb != null) cb.onClosed(reason);
            }
        });
    }

    // 屏幕帧回调（二进制）
    public interface FrameCb { void onFrame(byte[] data); }
    private FrameCb frameCb = d -> { };
    public void setFrameCb(FrameCb f) { if (f != null) frameCb = f; }

    /** 异步应答回调：resp 为完整响应 JSON（含 ok / data / err） */
    public interface Resp { void onResult(JSONObject resp); }

    /** 待应答表：id → 回调。只在 UI 线程存取，无需同步 */
    private final java.util.HashMap<String, Resp> pending = new java.util.HashMap<>();

    /** 异步发一条请求，收到同 id 响应时回调；10 秒无响应返回 ok=false, err=timeout */
    public void callAsync(String op, JSONObject args, Resp r) {
        final String id = "a-" + (++seq);
        long seqNum = seq;
        if (r != null) pending.put(id, r);
        JSONObject req = new JSONObject();
        try {
            req.put("id", id);
            req.put("op", op);
            if (args != null) req.put("args", args);
        } catch (Exception ignore) { }
        if (hubMode) {
            ws.send(req);
        } else {
            String legacy = Legacy.toEcho(op, args);
            if (legacy != null) ws.send(legacy);
        }
        if (r == null) return;
        // 超时兜底
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            Resp p = pending.remove(id);
            if (p == null) return;
            JSONObject err = new JSONObject();
            try {
                err.put("ok", false);
                err.put("err", "E_TIMEOUT");
            } catch (Exception ignore) { }
            p.onResult(err);
        }, 10000);
    }

    public void callAsync(String op, Resp r) { callAsync(op, null, r); }

    public void connect() { ws.connect(); }

    public void close() { ws.close(); }

    public boolean connected() { return !ws.isClosed(); }

    public String host() { return ws.host(); }
    public int port() { return ws.port(); }

    private void handle(JSONObject m) {
        // 响应
        String id = m.optString("id", "");
        if (!id.isEmpty() && (m.has("ok") || m.has("err"))) {
            // 优先派发给异步等待者
            Resp p = pending.remove(id);
            if (p != null) {
                p.onResult(m);
                return;
            }
            if (cb != null) {
                cb.onResult(id, m.optBoolean("ok", false),
                        m.optJSONObject("data"), m.optString("err", ""));
            }
            return;
        }
        // 事件
        String ev = m.optString("event", "");
        if (!ev.isEmpty()) {
            if ("welcome".equals(ev)) {
                hubMode = true;
                if (cb != null) cb.onReady(true);
                return;
            }
            JSONObject d = m.optJSONObject("data");
            if (cb != null) cb.onEvent(ev, d);
            return;
        }
        // 老格式 type 回包
        String type = m.optString("type", "");
        if (!type.isEmpty()) {
            JSONObject d = null;
            String ds = m.optString("data", "");
            if (ds.startsWith("{")) {
                try { d = new JSONObject(ds); } catch (Exception ignore) { }
            } else if (m.optJSONObject("data") != null) {
                d = m.optJSONObject("data");
            }
            if (cb != null && d != null) cb.onEvent("echo." + type, d);
            if (cb != null) cb.onEvent("echo", m);
        }
    }

    /** 发一条 Hub 请求 */
    public String call(String op, JSONObject args) {
        final String id = "c-" + (++seq);
        JSONObject req = new JSONObject();
        try {
            req.put("id", id);
            req.put("op", op);
            if (args != null) req.put("args", args);
        } catch (Exception ignore) { }
        // Hub 模式发信封；兼容模式发 Echo 原生格式
        if (hubMode) {
            ws.send(req);
        } else {
            String legacy = Legacy.toEcho(op, args);
            if (legacy != null) ws.send(legacy);
        }
        return id;
    }

    public String call(String op) { return call(op, null); }

    /** 直接发原始 JSON，供过渡期使用 */
    public void raw(String json) { ws.send(json); }

    public boolean isHub() { return hubMode; }

    // ================= 语义化门面（供 UI 卡片调用） =================

    public String getState() { return call("player.state.get"); }
    public String setVolume(int vol) { return call("player.volume.set", arg("vol", vol)); }
    public String play() { return call("player.play"); }
    public String pause() { return call("player.pause"); }
    public String playIndex(int i) { return call("player.play", arg("index", i)); }
    public String next() { return call("player.next"); }
    public String prev() { return call("player.prev"); }
    public String seek(long ms) { return call("player.seek", arg("position_ms", ms)); }
    public String setPlayMode(int m) { return call("player.mode.set", arg("mode", m)); }

    public String eqGet() { return call("sound.eq.get"); }
    public String sqGet() { return call("sound.sq.get"); }
    public String eqEnable(boolean on) { return call("sound.eq.enable", arg("on", on)); }
    public String eqPreset(String p) { return call("sound.eq.preset", arg("preset", p)); }
    public String eqBand(int band, int level) {
        JSONObject a = arg("band", band);
        try { a.put("level", level); } catch (Exception ignore) { }
        return call("sound.eq.band", a);
    }
    public String bassEnable(boolean on) { return call("sound.bass.enable", arg("on", on)); }
    public String bassStrength(int s) { return call("sound.bass.strength", arg("strength", s)); }
    public String loudEnable(boolean on) { return call("sound.loudness.enable", arg("on", on)); }
    public String loudGain(int g) { return call("sound.loudness.gain", arg("gain", g)); }

    public String screenStart(int interval) {
        JSONObject a = arg("interval", interval);
        int fps = interval > 0 ? Math.max(1, Math.round(1000f / interval)) : 15;
        try { a.put("fps", fps); } catch (Exception ignore) { }
        return call("screen.stream.start", a);
    }
    public String screenStop() { return call("screen.stream.stop"); }
    public String tap(int x, int y) {
        JSONObject a = arg("x", x);
        try { a.put("y", y); } catch (Exception ignore) { }
        return call("screen.input.tap", a);
    }
    public String swipe(int x1, int y1, int x2, int y2, int ms) {
        JSONObject a = arg("x1", x1);
        try {
            a.put("y1", y1); a.put("x2", x2); a.put("y2", y2); a.put("ms", ms);
        } catch (Exception ignore) { }
        return call("screen.input.swipe", a);
    }
    public String key(int code) { return call("screen.input.key", arg("code", code)); }

    public String btEnable(boolean on) { return call("bt.enable", arg("on", on)); }
    public String btList() { return call("bt.list"); }
    public String btScan() { return call("bt.scan.start"); }
    public String btConnect(String mac) { return call("bt.connect", arg("mac", mac)); }
    public String btDisconnect(String mac) { return call("bt.disconnect", arg("mac", mac)); }

    public String setDeviceName(String n) { return call("device.name", arg("name", n)); }
    public String rebootEcho() { return call("device.reboot.echo"); }

    public String dlna(boolean on) { return call("cast.dlna", arg("on", on)); }
    public String airplay(boolean on) { return call("cast.airplay", arg("on", on)); }
    public String miplay(boolean on) { return call("cast.miplay", arg("on", on)); }
    public String btService(boolean on) { return call("bt.enable", arg("on", on)); }
    public String serviceNormally(boolean on) { return call("cast.normally", arg("on", on)); }

    public String shell(String cmd) { return call("device.shell", arg("cmd", cmd)); }

    private static JSONObject arg(String k, Object v) {
        JSONObject o = new JSONObject();
        try { o.put(k, v); } catch (Exception ignore) { }
        return o;
    }

    /**
     * 过渡期兼容：把 Hub op 翻译成 EchoService 原生消息。
     * 音箱刷入 Hub 后这段不会被执行。
     */
    static final class Legacy {
        static String toEcho(String op, JSONObject a) {
            try {
                int vol;
                switch (op) {
                    case "player.state.get": return "{\"type\":\"get_info\"}";
                    case "player.volume.set":
                        vol = a == null ? 0 : a.optInt("vol", 0);
                        return "{\"type\":\"set_vol\",\"vol\":" + vol + "}";
                    case "player.play":
                        if (a != null && a.has("index"))
                            return "{\"type\":\"play\",\"index\":" + a.optInt("index") + "}";
                        return "{\"type\":\"play\"}";
                    case "player.next": return "{\"type\":\"next\"}";
                    case "player.prev": return "{\"type\":\"prev\"}";
                    case "player.seek":
                        return "{\"type\":\"set_position\",\"position\":"
                                + (a == null ? 0 : a.optLong("position_ms")) + "}";
                    case "player.mode.set":
                        return "{\"type\":\"set_play_mode\",\"mode\":"
                                + (a == null ? 1 : a.optInt("mode", 1)) + "}";
                    case "sound.eq.get": return "{\"type\":\"get_eq_config\"}";
                    case "sound.eq.enable":
                        return "{\"type\":\"set_eq_enable\",\"enable\":"
                                + (a != null && a.optBoolean("on")) + "}";
                    case "sound.eq.preset":
                        return "{\"type\":\"set_eq_preset\",\"preset\":"
                                + JSONObject.quote(a == null ? "" : a.optString("preset")) + "}";
                    case "sound.eq.band":
                        return "{\"type\":\"set_eq_bandlevel\",\"band\":"
                                + (a == null ? 0 : a.optInt("band"))
                                + ",\"level\":" + (a == null ? 0 : a.optInt("level")) + "}";
                    case "sound.bass.enable":
                        return "{\"type\":\"set_bass_enable\",\"enable\":"
                                + (a != null && a.optBoolean("on")) + "}";
                    case "sound.bass.strength":
                        return "{\"type\":\"set_bass_strength\",\"strength\":"
                                + (a == null ? 0 : a.optInt("strength")) + "}";
                    case "sound.loudness.enable":
                        return "{\"type\":\"set_loudness_enable\",\"enable\":"
                                + (a != null && a.optBoolean("on")) + "}";
                    case "sound.loudness.gain":
                        return "{\"type\":\"set_loudness_gain\",\"gain\":"
                                + (a == null ? 0 : a.optInt("gain")) + "}";
                    case "sound.sq.get": return "{\"type\":\"get_sq_config\"}";
                    case "screen.stream.start":
                        return "{\"type\":\"start_screencap\",\"interval\":"
                                + (a == null ? 100 : a.optInt("interval", 100)) + "}";
                    case "screen.stream.stop": return "{\"type\":\"stop_screencap\"}";
                    case "screen.input.tap":
                        return "{\"type\":\"input\",\"input\":"
                                + JSONObject.quote("tap " + a.optInt("x") + " " + a.optInt("y")) + "}";
                    case "screen.input.swipe":
                        return "{\"type\":\"input\",\"input\":" + JSONObject.quote(
                                "swipe " + a.optInt("x1") + " " + a.optInt("y1") + " "
                                        + a.optInt("x2") + " " + a.optInt("y2") + " "
                                        + a.optInt("ms", 200)) + "}";
                    case "screen.input.key":
                        return "{\"type\":\"input\",\"input\":"
                                + JSONObject.quote("keyevent " + a.optInt("code")) + "}";
                    case "bt.enable":
                        return "{\"type\":\"" + (a != null && a.optBoolean("on")
                                ? "BT_enable" : "BT_disable") + "\"}";
                    case "bt.list": return "{\"type\":\"BT_Device\"}";
                    case "bt.scan.start": return "{\"type\":\"BT_StartScan\"}";
                    case "bt.connect":
                        return "{\"type\":\"BT_Connect_A2dp_Device\",\"mac\":"
                                + JSONObject.quote(a == null ? "" : a.optString("mac")) + "}";
                    case "bt.disconnect":
                        return "{\"type\":\"BT_Disconnect_A2dp_Device\",\"mac\":"
                                + JSONObject.quote(a == null ? "" : a.optString("mac")) + "}";
                    case "device.name":
                        return "{\"type\":\"set_dev_name\",\"name\":"
                                + JSONObject.quote(a == null ? "" : a.optString("name")) + "}";
                    case "device.reboot.echo": return "{\"type\":\"reboot_echo\"}";
                    case "cast.dlna":
                        return "{\"type\":\"Set_DLNA_Open\",\"enable\":"
                                + (a != null && a.optBoolean("on")) + "}";
                    case "cast.airplay":
                        return "{\"type\":\"Set_AirPlay_Open\",\"enable\":"
                                + (a != null && a.optBoolean("on")) + "}";
                    case "cast.miplay":
                        return "{\"type\":\"Set_MiPlay_Open\",\"enable\":"
                                + (a != null && a.optBoolean("on")) + "}";
                    case "cast.bt.service":
                        return "{\"type\":\"Set_Bluetooth_Open\",\"enable\":"
                                + (a != null && a.optBoolean("on")) + "}";
                    case "cast.normally":
                        return "{\"type\":\"Set_Service_Normally_Open\",\"enable\":"
                                + (a != null && a.optBoolean("on")) + "}";
                    default:
                        // 配置类在兼容模式下无对应 Echo 消息
                        return "{\"type\":\"get_info\"}";
                }
            } catch (Exception e) {
                return null;
            }
        }
    }
}
