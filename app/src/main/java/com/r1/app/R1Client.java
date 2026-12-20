package com.r1.app;

import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 与音箱端 R1 Hub (ws://<ip>:8080) 通信的客户端。
 * 注：EchoService 不开端口，只提供 AIDL；8080 由 Hub / 老汪 device 独占。
 *
 * 协议依据 R1 控制台实际实现还原：
 *   请求：{"type":"get_info"} / {"type":"set_vol","vol":50} / {"type":"play","index":3}
 *   响应：{"type":"get_info","code":200,"data":"{...json字符串...}"}
 *
 * 注意：回包里的 data 是**字符串**，需二次 JSON.parse，这一点是实测得到的。
 */
public class R1Client {

    private static final String TAG = "R1Client";

    /** 异步应答回调：resp 为完整响应 JSON（含 ok / data / err） */
    public interface Resp { void onResult(JSONObject resp); }

    private final java.util.concurrent.ConcurrentHashMap<String, Resp> pending = new java.util.concurrent.ConcurrentHashMap<>();
    private int callSeq = 0;

    /**
     * 通用调用：优先按 Hub 信封发 {id,op,args}；音箱若是老版 EchoService，
     * 则自动退化为原生 {type,...} 格式（由 Legacy 转换）。
     * 响应按 id 匹配回调；10 秒无响应返回 ok=false, err=E_TIMEOUT。
     */
    public void call(String op, JSONObject args, Resp r) {
        final String id = "s-" + (++callSeq);
        if (r != null) pending.put(id, r);

        JSONObject req = new JSONObject();
        try {
            req.put("id", id);
            req.put("op", op);
            if (args != null) req.put("args", args);
        } catch (Exception ignore) { }
        send(req);
        // 同时按旧格式发一份，保证未刷新 Hub 的音箱也能响应
        String legacy = HubClient.Legacy.toEcho(op, args);
        if (legacy != null) send(legacy);

        if (r == null) return;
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

    public void call(String op, Resp r) { call(op, null, r); }

    /** 内部：把响应派发给等待者；返回 true 表示已消费 */
    private boolean dispatchPending(JSONObject msg) {
        String id = msg.optString("id", "");
        if (id.isEmpty()) return false;
        Resp p = pending.remove(id);
        if (p == null) return false;
        p.onResult(msg);
        return true;
    }

    public interface Listener {
        /** 连接建立 */
        void onOpen();
        /** 收到 get_info 回包，已解析为 JSONObject（即 info 对象） */
        void onInfo(JSONObject info);
        /** 收到任意消息 */
        void onMessage(JSONObject msg);
        /** 二进制帧（屏幕流） */
        void onBinary(byte[] data);
        /** 断开 */
        void onClose(int code, String reason);
    }

    private final String host;
    private final int port;
    private final Listener listener;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService tx = Executors.newSingleThreadExecutor();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final SecureRandom random = new SecureRandom();

    private volatile Socket socket;
    private volatile InputStream in;
    private volatile OutputStream out;

    /** 最近一次的播放/设备信息，供 UI 直接读取 */
    public volatile JSONObject lastInfo;

    public R1Client(String host, int port, Listener l) {
        this.host = host;
        this.port = port;
        this.listener = l;
    }

    public String host() { return host; }
    public int port() { return port; }

    public void connect() {
        io.execute(this::doConnect);
    }

    private void doConnect() {
        try {
            socket = new Socket();
            socket.connect(new java.net.InetSocketAddress(host, port), 4000);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(0);
            in = socket.getInputStream();
            out = socket.getOutputStream();

            if (!handshake()) {
                closeQuietly();
                notifyClose(1002, "握手失败");
                return;
            }
            Log.i(TAG, "WebSocket 已连接 " + host + ":" + port);
            listener.onOpen();
            // 连上后同时请求 Hub device.info 与老版 get_info（兼容两代服务端）
            send("{\"id\":\"r1-init-info\",\"op\":\"device.info\"}");
            send("{\"type\":\"get_info\"}");
            readLoop();
        } catch (Exception e) {
            Log.w(TAG, "连接失败: " + e.getMessage());
            closeQuietly();
            notifyClose(1006, e.getMessage() == null ? "连接失败" : e.getMessage());
        }
    }

    private boolean handshake() throws Exception {
        String key = genKey();
        StringBuilder sb = new StringBuilder();
        sb.append("GET /ws?c=app HTTP/1.1\r\n");
        sb.append("Host: ").append(host).append(':').append(port).append("\r\n");
        sb.append("Upgrade: websocket\r\n");
        sb.append("Connection: Upgrade\r\n");
        sb.append("Sec-WebSocket-Key: ").append(key).append("\r\n");
        sb.append("Sec-WebSocket-Version: 13\r\n");
        sb.append("Origin: http://").append(host).append(':').append(port).append("\r\n");
        sb.append("\r\n");
        out.write(sb.toString().getBytes("UTF-8"));
        out.flush();

        String resp = readHttpHeader();
        if (resp == null) return false;
        String lower = resp.toLowerCase(Locale.US);
        if (!lower.contains("101")) {
            Log.w(TAG, "握手响应异常: " + resp.split("\r\n")[0]);
            return false;
        }
        // 校验 Sec-WebSocket-Accept
        String expect = acceptOf(key);
        int i = lower.indexOf("sec-websocket-accept:");
        if (i >= 0) {
            int end = resp.indexOf("\r\n", i);
            String got = resp.substring(i + 21, end < 0 ? resp.length() : end).trim();
            if (!got.equals(expect)) {
                Log.w(TAG, "Accept 不匹配 got=" + got + " expect=" + expect);
                return false;
            }
        }
        return true;
    }

    private String readHttpHeader() throws Exception {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b0 = -1, b1 = -1, b2 = -1;
        while (true) {
            int b = in.read();
            if (b < 0) return null;
            buf.write(b);
            // 检测 \r\n\r\n 或 \n\n
            if ((b == '\n' && b2 == '\r' && b1 == '\n' && b0 == '\r') || (b == '\n' && b2 == '\n')) {
                break;
            }
            b0 = b1;
            b1 = b2;
            b2 = b;
            if (buf.size() > 16384) return null;
        }
        return buf.toString("UTF-8");
    }

    private static String genKey() {
        byte[] b = new byte[16];
        new SecureRandom().nextBytes(b);
        return android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP);
    }

    private static String acceptOf(String key) throws Exception {
        String magic = key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] d = sha1.digest(magic.getBytes("UTF-8"));
        return android.util.Base64.encodeToString(d, android.util.Base64.NO_WRAP);
    }

    private void readLoop() {
        try {
            while (!closed.get()) {
                Frame f = readFrame();
                if (f == null) break;
                if (f.opcode == 0x8) {          // close
                    sendFrame(0x8, new byte[0]);
                    break;
                }
                if (f.opcode == 0x9) {          // ping
                    sendFrame(0xA, f.payload);
                    continue;
                }
                if (f.opcode == 0xA) continue;  // pong
                if (f.opcode == 0x1 || f.opcode == 0x0) {
                    String text = new String(f.payload, "UTF-8");
                    handleText(text);
                } else if (f.opcode == 0x2) {
                    listener.onBinary(f.payload);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "读取中断: " + e.getMessage());
        } finally {
            closeQuietly();
            notifyClose(1006, "连接已断开");
        }
    }

    private void handleText(String text) {
        try {
            JSONObject m = new JSONObject(text);
            // 带 id 的响应优先派发给 call() 的等待者，避免误当广播处理
            boolean consumed = dispatchPending(m);
            listener.onMessage(m);
            if (consumed) return;
            String id = m.optString("id", "");
            if ("r1-init-info".equals(id) && m.optBoolean("ok", false)) {
                JSONObject info = m.optJSONObject("data");
                if (info != null) {
                    lastInfo = info;
                    listener.onInfo(info);
                    return;
                }
            }
            if ("welcome".equals(m.optString("event", "")) && lastInfo == null) {
                JSONObject info = m.optJSONObject("data");
                if (info != null) {
                    lastInfo = info;
                    listener.onInfo(info);
                    return;
                }
            }
            String type = m.optString("type");
            if ("get_info".equals(type) && m.optInt("code", 0) == 200) {
                String data = m.optString("data", "");
                if (data.length() > 1) {
                    try {
                        JSONObject info = new JSONObject(data);
                        lastInfo = info;
                        listener.onInfo(info);
                    } catch (Exception ignore) {
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "解析失败: " + text.substring(0, Math.min(120, text.length())));
        }
    }

    /** 发送一条 JSON 消息（字符串帧，客户端需掩码；切到写线程避免 NetworkOnMainThreadException） */
    public boolean send(final String json) {
        if (closed.get() || json == null) return false;
        tx.execute(() -> {
            if (closed.get()) return;
            try {
                sendFrame(0x1, json.getBytes("UTF-8"));
            } catch (Exception e) {
                Log.w(TAG, "发送失败: " + e);
            }
        });
        return true;
    }

    public boolean send(JSONObject o) {
        return send(o.toString());
    }

    private synchronized void sendFrame(int opcode, byte[] payload) throws Exception {
        if (out == null) return;
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(0x80 | opcode);                 // FIN + opcode
        int len = payload.length;
        if (len < 126) {
            f.write(0x80 | len);                // MASK
        } else if (len <= 0xFFFF) {
            f.write(0x80 | 126);
            f.write((len >> 8) & 0xFF);
            f.write(len & 0xFF);
        } else {
            f.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) f.write((int) ((((long) len) >> (8 * i)) & 0xFF));
        }
        byte[] mask = new byte[4];
        random.nextBytes(mask);
        f.write(mask);
        byte[] masked = new byte[len];
        for (int i = 0; i < len; i++) masked[i] = (byte) (payload[i] ^ mask[i & 3]);
        f.write(masked);
        out.write(f.toByteArray());
        out.flush();
    }

    private static class Frame {
        int opcode;
        byte[] payload;
    }

    private Frame readFrame() throws Exception {
        int b0 = in.read();
        if (b0 < 0) return null;
        int b1 = in.read();
        if (b1 < 0) return null;

        Frame f = new Frame();
        f.opcode = b0 & 0x0F;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7F;

        if (len == 126) {
            int hi = in.read();
            int lo = in.read();
            if (hi < 0 || lo < 0) throw new Exception("帧长度截断");
            len = ((long) (hi & 0xFF) << 8) | (lo & 0xFF);
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) {
                int bi = in.read();
                if (bi < 0) throw new Exception("帧长度截断");
                len = (len << 8) | (bi & 0xFF);
            }
        }
        byte[] mask = null;
        if (masked) {
            mask = new byte[4];
            readFully(mask, 4);
        }
        if (len > 32 * 1024 * 1024) throw new Exception("帧过大 " + len);
        byte[] p = new byte[(int) len];
        readFully(p, (int) len);
        if (mask != null) {
            for (int i = 0; i < p.length; i++) p[i] = (byte) (p[i] ^ mask[i & 3]);
        }
        f.payload = p;
        return f;
    }

    private void readFully(byte[] buf, int len) throws Exception {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) throw new Exception("连接已关闭");
            off += n;
        }
    }

    private void notifyClose(int code, String reason) {
        if (closed.compareAndSet(false, true)) {
            try { listener.onClose(code, reason); } catch (Exception ignore) { }
        }
    }

    public void close() {
        boolean first = closed.compareAndSet(false, true);
        closeQuietly();
        io.shutdownNow();
        tx.shutdownNow();
        java.util.List<Resp> orphan = new java.util.ArrayList<>(pending.values());
        pending.clear();
        for (Resp p : orphan) {
            try {
                JSONObject err = new JSONObject();
                err.put("ok", false);
                err.put("err", "E_CLOSED");
                p.onResult(err);
            } catch (Exception ignore) { }
        }
        if (first) {
            try { listener.onClose(1000, "连接已断开"); } catch (Exception ignore) { }
        }
    }

    private void closeQuietly() {
        try { if (socket != null) socket.close(); } catch (Exception ignore) { }
        socket = null;
        in = null;
        out = null;
    }

    public boolean isClosed() {
        return closed.get();
    }

    // ==================== 便捷命令（对齐控制台实际消息格式） ====================

    public void getInfo() { send("{\"type\":\"get_info\"}"); }

    public void setVolume(int vol) {
        send("{\"type\":\"set_vol\",\"vol\":" + Math.max(0, Math.min(100, vol)) + "}");
    }

    public void playIndex(int index) {
        send("{\"type\":\"play\",\"index\":" + index + "}");
    }

    public void next() { send("{\"type\":\"next\"}"); }
    public void prev() { send("{\"type\":\"prev\"}"); }

    /** 播放/暂停：控制台用 play，暂停走 play_state 切换由音箱侧处理 */
    public void togglePlay() { send("{\"type\":\"play\"}"); }

    public void seek(long positionMs) {
        send("{\"type\":\"set_position\",\"position\":" + positionMs + "}");
    }

    public void setPlayMode(int mode) {
        send("{\"type\":\"set_play_mode\",\"mode\":" + mode + "}");
    }

    // ---- 屏幕 ----
    public void startScreencap(int interval) {
        send("{\"type\":\"start_screencap\",\"interval\":" + interval + "}");
    }

    public void stopScreencap() {
        send("{\"type\":\"stop_screencap\"}");
    }

    /** 屏幕触控：input 消息，值为 "tap x y" / "swipe ..." / "text xxx" / "keyevent N" */
    public void input(String cmd) {
        send("{\"type\":\"input\",\"input\":" + JSONObject.quote(cmd) + "}");
    }

    public void keyEvent(int keyCode) {
        input("keyevent " + keyCode);
    }

    // ---- 音效 ----
    public void getEqConfig() { send("{\"type\":\"get_eq_config\"}"); }

    public void setEqEnable(boolean on) {
        send("{\"type\":\"set_eq_enable\",\"enable\":" + on + "}");
    }

    public void setEqPreset(String preset) {
        send("{\"type\":\"set_eq_preset\",\"preset\":" + JSONObject.quote(preset) + "}");
    }

    public void setEqBand(int band, int level) {
        send("{\"type\":\"set_eq_bandlevel\",\"band\":" + band + ",\"level\":" + level + "}");
    }

    public void setBassEnable(boolean on) {
        send("{\"type\":\"set_bass_enable\",\"enable\":" + on + "}");
    }

    public void setBassStrength(int strength) {
        send("{\"type\":\"set_bass_strength\",\"strength\":" + strength + "}");
    }

    public void setLoudnessEnable(boolean on) {
        send("{\"type\":\"set_loudness_enable\",\"enable\":" + on + "}");
    }

    public void setLoudnessGain(int gain) {
        send("{\"type\":\"set_loudness_gain\",\"gain\":" + gain + "}");
    }

    public void getSqConfig() { send("{\"type\":\"get_sq_config\"}"); }

    /** 混音器音量，controlName 例如 "DAC Digital Volume L" */
    public void setMixerValue(String controlName, int value) {
        send("{\"type\":\"sends\",\"list\":[{\"type\":\"setMixerValue\",\"controlName\":"
                + JSONObject.quote(controlName) + ",\"value\":" + value + "}]}");
    }

    // ---- 蓝牙 ----
    public void btDeviceList() { send("{\"type\":\"BT_Device\"}"); }
    public void btStartScan() {
        send("{\"type\":\"BT_StartScan\"}");
        send("{\"type\":\"BT_Device\"}");
    }
    public void btEnable(boolean on) {
        send("{\"type\":" + (on ? "\"BT_enable\"" : "\"BT_disable\"") + "}");
    }
    public void btConnect(String mac) {
        send("{\"type\":\"BT_Connect_A2dp_Device\",\"mac\":" + JSONObject.quote(mac) + "}");
    }
    public void btDisconnect(String mac) {
        send("{\"type\":\"BT_Disconnect_A2dp_Device\",\"mac\":" + JSONObject.quote(mac) + "}");
    }
    public void btRemoveBond(String mac) {
        send("{\"type\":\"BT_removeBond\",\"mac\":" + JSONObject.quote(mac) + "}");
    }

    // ---- 设备 ----
    public void setDeviceName(String name) {
        send("{\"type\":\"set_dev_name\",\"name\":" + JSONObject.quote(name) + "}");
    }

    public void rebootEcho() { send("{\"type\":\"reboot_echo\"}"); }

    public void shell(String cmd) {
        send("{\"type\":\"shell\",\"shell\":" + JSONObject.quote(cmd) + "}");
    }

    public void setDlnaOpen(boolean on) {
        send("{\"type\":\"Set_DLNA_Open\",\"enable\":" + on + "}");
    }
    public void setAirPlayOpen(boolean on) {
        send("{\"type\":\"Set_AirPlay_Open\",\"enable\":" + on + "}");
    }
    public void setMiPlayOpen(boolean on) {
        send("{\"type\":\"Set_MiPlay_Open\",\"enable\":" + on + "}");
    }
    public void setBtServiceOpen(boolean on) {
        send("{\"type\":\"Set_Bluetooth_Open\",\"enable\":" + on + "}");
    }
    public void setServiceNormallyOpen(boolean on) {
        send("{\"type\":\"Set_Service_Normally_Open\",\"enable\":" + on + "}");
    }

    public void switchPlayer(int type) {
        send("{\"type\":\"switch_player\",\"player_type\":" + type + "}");
    }

    public void setWakeupXiaoai(boolean on) {
        send("{\"type\":\"set_wakeup_xiaoai\",\"enable\":" + on + "}");
    }
}
