package com.r1.app;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ADB 客户端（适配斐讯 R1 实机 adbd）。
 *
 * 实测 R1 固件 adbd 关键行为：
 *   1. `OPEN("shell:\0")`（交互式 PTY）会被对端立即 `CLSE` 关闭；
 *      必须走单条命令流 `OPEN("shell:<cmd>\0")`！
 *   2. 对端在 CNXN 协商的 maxdata = 4096 字节；
 *      每个 `A_WRTE` payload 不可超过 peerMaxData（本机取 min(peerMaxData, 4096)），
 *      且每写一帧需等对端回 `A_OKAY`。
 *   3. `sync:` `SEND` 协议包格式：
 *      `"SEND" + int32_le(pathAndMode.length) + utf8(path + ",0644")`
 *      分片 `<= 3800B` 发 `"DATA" + int32_le(n) + bytes`，
 *      结尾 `"DONE" + int32_le(mtime_sec)`，等待对端 `"OKAY"` / `"FAIL"`。
 *   4. 所有底层命令都走纯 ADB 通道，完全不依赖音箱 8080 服务（新机未装 MOD 包也能用）。
 */
public class AdbShell {

    private static final String TAG = "AdbShell";

    private static final int A_CNXN = 0x4E584E43;
    private static final int A_AUTH = 0x48545541;
    private static final int A_OPEN = 0x4E45504F;
    private static final int A_OKAY = 0x59414B4F;
    private static final int A_WRTE = 0x45545257;
    private static final int A_CLSE = 0x45534C43;
    private static final int DEFAULT_MAXDATA = 4096;

    /** 一条命令的执行结果 */
    public static final class Result {
        public final String cmd;
        public final String out;
        public final int code;
        public final long ms;
        public final boolean timeout;

        Result(String cmd, String out, int code, long ms, boolean timeout) {
            this.cmd = cmd;
            this.out = out;
            this.code = code;
            this.ms = ms;
            this.timeout = timeout;
        }

        public boolean ok() { return !timeout && code == 0; }
    }

    public interface Listener {
        void onLog(String line);
        void onShellReady(boolean ok, String banner);
        void onClosed(String reason);
    }

    public interface ProgressListener {
        void onProgress(long sent, long total);
    }

    /** 单条 ADB 流状态 */
    private static final class Channel {
        final int localId;
        volatile int remoteId = -1;
        volatile boolean openOkay = false;
        volatile boolean closed = false;
        volatile int okayCount = 0;
        final ByteArrayOutputStream rawOut = new ByteArrayOutputStream();
        final List<byte[]> packets = new ArrayList<>();
        final Object lock = new Object();

        Channel(int localId) {
            this.localId = localId;
        }
    }

    private final String host;
    private final int port;
    private final Listener listener;

    private volatile Socket socket;
    private volatile DataInputStream in;
    private volatile OutputStream out;

    private volatile boolean connected = false;
    private volatile boolean closing = false;
    private volatile int peerMaxData = DEFAULT_MAXDATA;
    private volatile String banner = "";

    private int nextLocalId = 1;
    private final ConcurrentHashMap<Integer, Channel> channels = new ConcurrentHashMap<>();
    private final Object idLock = new Object();
    private final Object writeLock = new Object();
    private int authTries = 0;

    public AdbShell(String host, int port, Listener l) {
        this.host = host;
        this.port = port;
        this.listener = l;
    }

    public boolean connected() { return connected; }
    public String banner() { return banner; }

    // ==================== 连接 ====================

    public void connect() {
        new Thread(() -> {
            try {
                log("连接 " + host + ":" + port + " …");
                socket = new Socket();
                socket.connect(new java.net.InetSocketAddress(host, port), 5000);
                if (closing) {
                    try { socket.close(); } catch (Exception ignore) { }
                    return;
                }
                socket.setSoTimeout(0);
                socket.setTcpNoDelay(true);
                in = new DataInputStream(socket.getInputStream());
                out = socket.getOutputStream();

                send(A_CNXN, 0x01000000, DEFAULT_MAXDATA,
                        "host::r1console\u0000".getBytes(StandardCharsets.UTF_8));
                readLoop();
            } catch (Exception e) {
                log("连接失败：" + e.getMessage());
                connected = false;
                if (!closing && listener != null) {
                    listener.onShellReady(false, "");
                }
            }
        }, "adb-connect").start();
    }

    public void close() {
        boolean wasConnected = connected;
        closing = true;
        connected = false;
        for (Channel ch : channels.values()) {
            synchronized (ch.lock) {
                ch.closed = true;
                ch.lock.notifyAll();
            }
        }
        channels.clear();
        try { if (socket != null) socket.close(); } catch (Exception ignore) { }
        if (wasConnected && listener != null) listener.onClosed("主动断开");
    }

    private void send(int command, int arg0, int arg1, byte[] payload) throws IOException {
        synchronized (writeLock) {
            if (out == null) throw new IOException("socket closed");
            int len = payload == null ? 0 : payload.length;
            int sum = 0;
            if (payload != null) {
                for (byte b : payload) sum += (b & 0xFF);
            }
            ByteBuffer bb = ByteBuffer.allocate(24 + len).order(ByteOrder.LITTLE_ENDIAN);
            bb.putInt(command);
            bb.putInt(arg0);
            bb.putInt(arg1);
            bb.putInt(len);
            bb.putInt(sum);
            bb.putInt(command ^ 0xFFFFFFFF);
            if (len > 0) bb.put(payload);
            out.write(bb.array());
            out.flush();
        }
    }

    private void readLoop() {
        byte[] hdr = new byte[24];
        try {
            while (!closing) {
                in.readFully(hdr);
                ByteBuffer bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
                int command = bb.getInt();
                int arg0 = bb.getInt();
                int arg1 = bb.getInt();
                int len = bb.getInt();
                bb.getInt();
                int magic = bb.getInt();
                if (magic != (command ^ 0xFFFFFFFF) || len < 0 || len > (1 << 20)) {
                    log("ADB 帧校验失败，断开连接");
                    break;
                }
                byte[] payload = new byte[len];
                if (len > 0) in.readFully(payload);

                if (command == A_AUTH) {
                    authTries++;
                    if (authTries == 1) {
                        log("收到 AUTH，尝试免授权握手");
                        send(A_AUTH, 2, 0, new byte[0]);
                    } else {
                        log("对端要求 ADB RSA 密钥认证");
                        connected = false;
                        if (listener != null) listener.onShellReady(false, "AUTH_REQUIRED");
                        break;
                    }
                } else if (command == A_CNXN) {
                    peerMaxData = arg1 > 0 ? Math.min(arg1, 65536) : DEFAULT_MAXDATA;
                    banner = new String(payload, StandardCharsets.UTF_8).replace("\u0000", "");
                    connected = true;
                    log("握手成功：" + banner);
                    if (listener != null) listener.onShellReady(true, banner);
                } else if (command == A_OKAY) {
                    Channel ch = channels.get(arg1);
                    if (ch != null) {
                        synchronized (ch.lock) {
                            if (arg0 != 0) ch.remoteId = arg0;
                            ch.openOkay = true;
                            ch.okayCount++;
                            ch.lock.notifyAll();
                        }
                    }
                } else if (command == A_WRTE) {
                    Channel ch = channels.get(arg1);
                    if (ch != null) {
                        if (arg0 != 0) ch.remoteId = arg0;
                        synchronized (ch.lock) {
                            if (payload.length > 0) {
                                ch.rawOut.write(payload, 0, payload.length);
                            }
                            ch.lock.notifyAll();
                        }
                        try {
                            send(A_OKAY, ch.localId, arg0 != 0 ? arg0 : ch.remoteId, new byte[0]);
                        } catch (IOException ignore) { }
                    }
                } else if (command == A_CLSE) {
                    Channel ch = channels.get(arg1);
                    if (ch != null) {
                        try {
                            if (ch.remoteId > 0 || arg0 > 0) {
                                send(A_CLSE, ch.localId, arg0 != 0 ? arg0 : ch.remoteId, new byte[0]);
                            }
                        } catch (IOException ignore) { }
                        synchronized (ch.lock) {
                            ch.closed = true;
                            ch.lock.notifyAll();
                        }
                    }
                }
            }
        } catch (Exception e) {
            boolean wasConnected = connected;
            connected = false;
            for (Channel ch : channels.values()) {
                synchronized (ch.lock) {
                    ch.closed = true;
                    ch.lock.notifyAll();
                }
            }
            if (!closing && listener != null) {
                if (wasConnected) listener.onClosed(String.valueOf(e.getMessage()));
                else listener.onShellReady(false, "");
            }
        }
    }

    private Channel allocChannel() {
        int lid;
        synchronized (idLock) {
            lid = nextLocalId++;
        }
        Channel ch = new Channel(lid);
        channels.put(lid, ch);
        return ch;
    }

    // ==================== 命令执行（shell:<cmd>） ====================

    public Result exec(String cmd, long timeoutMs) {
        if (!connected || out == null) {
            return new Result(cmd, "ADB 未连接", -1, 0, false);
        }
        long t0 = System.currentTimeMillis();
        long limit = timeoutMs > 0 ? timeoutMs : 15000L;
        String mark = "__R1RC" + Long.toHexString(System.nanoTime() & 0xFFFFF) + "__";
        String wrapped = "(\n" + cmd + "\n) 2>&1; echo " + mark + "$?";

        Channel ch = allocChannel();
        try {
            byte[] openBytes = ("shell:" + wrapped + "\u0000").getBytes(StandardCharsets.UTF_8);
            send(A_OPEN, ch.localId, 0, openBytes);

            long deadline = t0 + limit;
            synchronized (ch.lock) {
                while (!ch.closed && System.currentTimeMillis() < deadline) {
                    long rem = deadline - System.currentTimeMillis();
                    if (rem <= 0) break;
                    ch.lock.wait(rem);
                }
            }

            boolean timedOut = !ch.closed;
            if (timedOut && ch.remoteId > 0) {
                try { send(A_CLSE, ch.localId, ch.remoteId, new byte[0]); } catch (IOException ignore) { }
            }

            String text = new String(ch.rawOut.toByteArray(), StandardCharsets.UTF_8)
                    .replace("\r\n", "\n");
            int exitCode = -1;
            int idx = text.lastIndexOf(mark);
            if (idx >= 0) {
                String tail = text.substring(idx + mark.length()).trim();
                int nl = tail.indexOf('\n');
                String num = (nl >= 0 ? tail.substring(0, nl) : tail).trim();
                try { exitCode = Integer.parseInt(num); } catch (Exception ignore) { }
                text = text.substring(0, idx);
            } else if (!ch.openOkay && ch.rawOut.size() == 0) {
                text = "对端拒绝打开 shell 通道";
                exitCode = -1;
            }
            return new Result(cmd, text, exitCode, System.currentTimeMillis() - t0, timedOut);
        } catch (Exception e) {
            return new Result(cmd, "执行失败：" + e.getMessage(), -1, System.currentTimeMillis() - t0, false);
        } finally {
            channels.remove(ch.localId);
        }
    }

    public Result exec(String cmd) { return exec(cmd, 15000L); }

    // ==================== 设备快照 ====================

    public static final String[][] SNAPSHOT_PROPS = {
            {"型号", "ro.product.model"},
            {"品牌", "ro.product.brand"},
            {"Android", "ro.build.version.release"},
            {"SDK", "ro.build.version.sdk"},
            {"固件", "ro.build.display.id"},
            {"构建时间", "ro.build.date"},
            {"序列号", "ro.serialno"},
            {"CPU ABI", "ro.product.cpu.abi"},
    };

    /** 合并为一次 shell 采集设备快照，避免逐条握手开销 */
    public List<String[]> snapshot() {
        List<String[]> outList = new ArrayList<>();
        StringBuilder sc = new StringBuilder();
        for (String[] kv : SNAPSHOT_PROPS) {
            sc.append("echo '__K_").append(kv[0]).append("='\"$(getprop ").append(kv[1]).append(")\"; ");
        }
        sc.append("echo '__K_uptime='\"$(cat /proc/uptime)\"; ");
        sc.append("echo '__K_ip='\"$(ip addr show wlan0 | grep 'inet ' | grep -v inet6)\"; ");
        sc.append("echo '__K_gw='\"$(ip route | grep '^default')\"; ");
        sc.append("echo '__K_wifi='\"$(dumpsys wifi | grep -m1 'mWifiInfo')\"");

        Result r = exec(sc.toString(), 8000L);
        java.util.HashMap<String, String> kvMap = new java.util.HashMap<>();
        for (String ln : r.out.split("\n")) {
            if (!ln.startsWith("__K_")) continue;
            int eq = ln.indexOf('=');
            if (eq <= 4) continue;
            kvMap.put(ln.substring(4, eq), ln.substring(eq + 1).trim());
        }
        for (String[] kv : SNAPSHOT_PROPS) {
            String v = kvMap.get(kv[0]);
            outList.add(new String[]{kv[0], (v == null || v.isEmpty()) ? "-" : v});
        }
        String up = kvMap.get("uptime");
        outList.add(new String[]{"运行时长", (up == null || up.isEmpty()) ? "-" : up});
        String ipRaw = kvMap.get("ip");
        String ipLine = "-";
        if (ipRaw != null && ipRaw.contains("inet ")) {
            ipLine = ipRaw.trim().replace("inet ", "").split("\\s+")[0];
        }
        outList.add(new String[]{"Wi-Fi IP", ipLine});
        String gw = kvMap.get("gw");
        outList.add(new String[]{"默认路由", (gw == null || gw.isEmpty()) ? "-" : gw});
        String wf = kvMap.get("wifi");
        outList.add(new String[]{"当前 Wi-Fi", (wf == null || wf.isEmpty()) ? "-" : wf});
        return outList;
    }

    // ==================== 纯 ADB SYNC 上传（不依赖 8080 服务） ====================

    public String pushStream(InputStream stream, long totalBytes, String remotePath, ProgressListener cb) {
        if (!connected || out == null) return "ADB 未连接";
        Channel ch = allocChannel();
        try {
            send(A_OPEN, ch.localId, 0, "sync:\u0000".getBytes(StandardCharsets.UTF_8));
            if (!waitOpenOkay(ch, 5000L)) {
                return "无法打开 ADB sync 通道";
            }

            byte[] pathBytes = (remotePath + ",0644").getBytes(StandardCharsets.UTF_8);
            ByteBuffer sendPkt = ByteBuffer.allocate(8 + pathBytes.length).order(ByteOrder.LITTLE_ENDIAN);
            sendPkt.put("SEND".getBytes(StandardCharsets.US_ASCII));
            sendPkt.putInt(pathBytes.length);
            sendPkt.put(pathBytes);
            int expectedOkay = ch.okayCount + 1;
            send(A_WRTE, ch.localId, ch.remoteId, sendPkt.array());
            if (!waitOkay(ch, expectedOkay, 5000L)) {
                return "SEND 头响应超时";
            }

            // R1 peerMaxData 通常为 4096，扣除 DATA(4B)+len(4B) 保留充足余量
            int chunkMax = Math.max(512, Math.min(peerMaxData - 16, 3800));
            byte[] readBuf = new byte[chunkMax];
            long sent = 0L;
            int n;
            while ((n = stream.read(readBuf)) > 0) {
                ByteBuffer dataPkt = ByteBuffer.allocate(8 + n).order(ByteOrder.LITTLE_ENDIAN);
                dataPkt.put("DATA".getBytes(StandardCharsets.US_ASCII));
                dataPkt.putInt(n);
                dataPkt.put(readBuf, 0, n);
                expectedOkay = ch.okayCount + 1;
                send(A_WRTE, ch.localId, ch.remoteId, dataPkt.array());
                if (!waitOkay(ch, expectedOkay, 10000L)) {
                    return "传输分片超时（" + sent + "/" + totalBytes + "）";
                }
                sent += n;
                if (cb != null) cb.onProgress(sent, totalBytes);
            }

            ByteBuffer donePkt = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            donePkt.put("DONE".getBytes(StandardCharsets.US_ASCII));
            donePkt.putInt((int) (System.currentTimeMillis() / 1000L));
            send(A_WRTE, ch.localId, ch.remoteId, donePkt.array());

            byte[] resp = waitFirstPacket(ch, 10000L);
            if (resp == null || resp.length < 4) {
                return "等待对端校验结果超时";
            }
            String tag = new String(resp, 0, 4, StandardCharsets.US_ASCII);
            try {
                ByteBuffer quitPkt = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
                quitPkt.put("QUIT".getBytes(StandardCharsets.US_ASCII));
                quitPkt.putInt(0);
                send(A_WRTE, ch.localId, ch.remoteId, quitPkt.array());
                send(A_CLSE, ch.localId, ch.remoteId, new byte[0]);
            } catch (IOException ignore) { }

            if ("OKAY".equals(tag)) return null;
            if ("FAIL".equals(tag) && resp.length > 8) {
                return new String(resp, 8, resp.length - 8, StandardCharsets.UTF_8);
            }
            return "sync 返回异常：" + tag;
        } catch (Exception e) {
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        } finally {
            channels.remove(ch.localId);
        }
    }

    public boolean push(byte[] data, String remotePath) {
        return pushStream(new java.io.ByteArrayInputStream(data), data.length, remotePath, null) == null;
    }

    private boolean waitOpenOkay(Channel ch, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (ch.lock) {
            while (!ch.openOkay && !ch.closed && System.currentTimeMillis() < deadline) {
                long rem = deadline - System.currentTimeMillis();
                if (rem > 0) ch.lock.wait(rem);
            }
            return ch.openOkay && ch.remoteId >= 0 && !ch.closed;
        }
    }

    private boolean waitOkay(Channel ch, int expectedCount, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (ch.lock) {
            while (ch.okayCount < expectedCount && !ch.closed && System.currentTimeMillis() < deadline) {
                long rem = deadline - System.currentTimeMillis();
                if (rem > 0) ch.lock.wait(rem);
            }
            return ch.okayCount >= expectedCount && !ch.closed;
        }
    }

    private byte[] waitFirstPacket(Channel ch, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (ch.lock) {
            while (!ch.closed && System.currentTimeMillis() < deadline) {
                byte[] cur = ch.rawOut.toByteArray();
                if (cur.length >= 4) {
                    if (cur[0] == 'F' && cur[1] == 'A' && cur[2] == 'I' && cur[3] == 'L') {
                        if (cur.length >= 8) {
                            int msgLen = ByteBuffer.wrap(cur, 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                            if (msgLen < 0 || cur.length >= 8 + msgLen) return cur;
                        }
                    } else {
                        return cur;
                    }
                }
                long rem = deadline - System.currentTimeMillis();
                if (rem > 0) ch.lock.wait(rem);
            }
            byte[] cur = ch.rawOut.toByteArray();
            return cur.length == 0 ? null : cur;
        }
    }

    private void log(String s) {
        Log.i(TAG, s);
        if (listener != null) listener.onLog(s);
    }
}
