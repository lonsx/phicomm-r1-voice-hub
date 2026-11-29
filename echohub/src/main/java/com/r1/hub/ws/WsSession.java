package com.r1.hub.ws;

import com.r1.hub.L;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 一个 WS 连接的会话。负责：
 *   - 维护输出流（多线程写要串行化）
 *   - 收文本帧 → 交给 OpDispatcher
 *   - 收二进制帧 → 忽略（客户端不发二进制；屏幕帧是服务端→客户端单向）
 *   - 处理 ping/pong/close
 *   - 提供 send 给其它线程主动推事件
 */
public final class WsSession implements Runnable {

    public interface OpDispatcher {
        /** 收到一条文本消息，返回要回给客户端的文本（可为 null 表示自己已发） */
        void onText(WsSession session, String text);
        /** 连接握手完成（Hub 可以在这里推 welcome） */
        void onOpen(WsSession session);
        void onClose(WsSession session, String reason);
    }

    private final String peer;
    private final InputStream in;
    private final OutputStream out;
    private final OpDispatcher dispatcher;
    private final Object writeLock = new Object();

    private volatile boolean closed = false;
    private volatile boolean screenStreaming = false;
    /** 客户端类型：app / web / unknown，由握手 URL 或 hello 消息决定 */
    private volatile String clientKind = "unknown";

    /**
     * 订阅的事件名集合。
     * null        = 还没订阅过，按「全收」处理（向后兼容老客户端）
     * 空集合      = 明确订阅了 0 个事件，什么事件都不推
     * 非空        = 只推这些
     */
    private volatile java.util.Set<String> subs = null;

    private byte[] fragBuf = null;
    private int fragOpcode = -1;

    public WsSession(String peer, InputStream in, OutputStream out, OpDispatcher d) {
        this.peer = peer;
        this.in = in;
        this.out = out;
        this.dispatcher = d;
    }

    public String peer() { return peer; }
    public String clientKind() { return clientKind; }
    public void setClientKind(String k) { this.clientKind = k; }
    public boolean isClosed() { return closed; }
    public boolean isScreenStreaming() { return screenStreaming; }
    public void setScreenStreaming(boolean on) { this.screenStreaming = on; }

    /** 设置订阅白名单；传 null 表示「全收」 */
    public void setSubscriptions(java.util.Collection<String> names) {
        if (names == null) {
            subs = null;
            return;
        }
        java.util.Set<String> s = new java.util.HashSet<String>();
        for (String n : names) {
            if (n != null && n.length() > 0) s.add(n);
        }
        subs = s;
    }

    public java.util.Set<String> subscriptions() { return subs; }

    /** 这个会话是否需要某事件 */
    public boolean wants(String event) {
        java.util.Set<String> s = subs;
        return s == null || s.contains(event);
    }

    @Override
    public void run() {
        String closeReason = "正常关闭";
        try {
            dispatcher.onOpen(this);
            while (!closed) {
                WsCodec.Frame f = WsCodec.read(in);
                if (f == null) {
                    closeReason = "对端断开";
                    break;
                }
                switch (f.opcode) {
                    case WsCodec.OP_TEXT:
                    case WsCodec.OP_BIN:
                        if (f.fin) {
                            deliver(f.opcode, f.payload);
                        } else {
                            fragBuf = f.payload;
                            fragOpcode = f.opcode;
                        }
                        break;
                    case WsCodec.OP_CONT:
                        if (fragBuf != null) {
                            fragBuf = concat(fragBuf, f.payload);
                            if (fragBuf.length > 2 * 1024 * 1024) {
                                close(1009, "消息过大");
                                closeReason = "消息过大";
                                return;
                            }
                            if (f.fin) {
                                deliver(fragOpcode, fragBuf);
                                fragBuf = null;
                                fragOpcode = -1;
                            }
                        }
                        break;
                    case WsCodec.OP_PING:
                        try {
                            synchronized (writeLock) {
                                WsCodec.writePong(out, f.payload);
                            }
                        } catch (IOException ignore) { }
                        break;
                    case WsCodec.OP_PONG:
                        // 心跳应答，不需要处理
                        break;
                    case WsCodec.OP_CLOSE:
                        closeReason = "客户端关闭";
                        try {
                            synchronized (writeLock) {
                                WsCodec.writeClose(out, 1000, "");
                            }
                        } catch (IOException ignore) { }
                        closed = true;
                        break;
                    default:
                        L.w("未知帧 opcode=" + f.opcode);
                        break;
                }
            }
        } catch (Throwable t) {
            closeReason = "异常: " + t.getClass().getSimpleName() + " " + t.getMessage();
            L.w("会话结束 peer=" + peer + " " + closeReason);
        } finally {
            closed = true;
            try { dispatcher.onClose(this, closeReason); } catch (Throwable ignore) { }
            try { in.close(); } catch (Throwable ignore) { }
            try { out.close(); } catch (Throwable ignore) { }
        }
    }

    private void deliver(int opcode, byte[] payload) {
        if (opcode != WsCodec.OP_TEXT) {
            L.w("忽略客户端二进制帧 " + payload.length + " 字节");
            return;
        }
        try {
            String text = new String(payload, "UTF-8");
            dispatcher.onText(this, text);
        } catch (Throwable t) {
            L.e("分发失败", t);
        }
    }

    // ---------------- 发送 ----------------

    public boolean send(org.json.JSONObject o) {
        if (o == null || closed) return false;
        try {
            synchronized (writeLock) {
                WsCodec.writeText(out, o.toString());
            }
            return true;
        } catch (Throwable t) {
            closed = true;
            return false;
        }
    }

    public boolean sendRaw(String text) {
        if (text == null || closed) return false;
        try {
            synchronized (writeLock) {
                WsCodec.writeText(out, text);
            }
            return true;
        } catch (Throwable t) {
            closed = true;
            return false;
        }
    }

    /** 二进制推流（屏幕帧），多线程安全 */
    public boolean sendBinary(byte[] data) {
        if (data == null || closed) return false;
        try {
            synchronized (writeLock) {
                WsCodec.writeBinary(out, data);
            }
            return true;
        } catch (Throwable t) {
            closed = true;
            return false;
        }
    }

    public void close(int code, String reason) {
        if (closed) return;
        closed = true;
        try {
            synchronized (writeLock) {
                WsCodec.writeClose(out, code, reason);
            }
        } catch (Throwable ignore) { }
        try { out.close(); } catch (Throwable ignore) { }
        try { in.close(); } catch (Throwable ignore) { }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
