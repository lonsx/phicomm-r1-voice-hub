package com.r1.hub.ws;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;
import java.util.Random;

/**
 * RFC6455 最小实现。
 *
 * 只做本项目需要的部分：
 *   - 握手（Sec-WebSocket-Accept）
 *   - 文本帧 / 二进制帧 / 分片拼接
 *   - ping → pong / close
 *   - 客户端帧必带掩码（服务端→客户端不加）
 *
 * 刻意不做的：
 *   - permessage-deflate 扩展（老内核支持不一，反而增加故障面）
 *   - 服务端主动发 ping（由 Session 层用空闲计时器决定，见 HubServer）
 *   - 超过 8MB 的帧（屏幕帧是 3fps 的 JPEG，远小于此）
 */
public final class WsCodec {

    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_PAYLOAD = 8 * 1024 * 1024;

    public static final int OP_CONT = 0x0;
    public static final int OP_TEXT = 0x1;
    public static final int OP_BIN = 0x2;
    public static final int OP_CLOSE = 0x8;
    public static final int OP_PING = 0x9;
    public static final int OP_PONG = 0xA;

    private WsCodec() { }

    // ---------------- 握手 ----------------

    /** 从客户端 key 算出 Sec-WebSocket-Accept */
    public static String accept(String clientKey) {
        try {
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            byte[] d = sha1.digest((clientKey.trim() + GUID).getBytes("ASCII"));
            return Base64.encode(d);
        } catch (Throwable t) {
            return "";
        }
    }

    public static String handshakeResponse(String clientKey) {
        return "HTTP/1.1 101 Switching Protocols\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept(clientKey) + "\r\n"
                + "\r\n";
    }

    // ---------------- 读帧 ----------------

    /** 一帧的解析结果 */
    public static final class Frame {
        public int opcode;
        public boolean fin;
        public byte[] payload;
    }

    /**
     * 读一帧。返回 null 表示对端正常关闭（读到 EOF）。
     * 调用方负责把 CONT 分片拼接起来（见 handle 里的拼装逻辑）。
     */
    public static Frame read(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 < 0) return null;
        int b1 = in.read();
        if (b1 < 0) throw new EOFException("帧头不完整");

        Frame f = new Frame();
        f.fin = (b0 & 0x80) != 0;
        f.opcode = b0 & 0x0F;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7F;

        if (len == 126) {
            len = ((long) readByte(in) << 8) | readByte(in);
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) len = (len << 8) | readByte(in);
        }
        if (len < 0 || len > MAX_PAYLOAD) throw new IOException("帧过大: " + len);

        byte[] mask = null;
        if (masked) {
            mask = new byte[4];
            readFully(in, mask);
        }

        int n = (int) len;
        byte[] data = new byte[n];
        readFully(in, data);

        if (masked && n > 0) {
            for (int i = 0; i < n; i++) data[i] ^= mask[i & 3];
        }
        f.payload = data;
        return f;
    }

    private static int readByte(InputStream in) throws IOException {
        int b = in.read();
        if (b < 0) throw new EOFException();
        return b;
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int r = in.read(buf, off, buf.length - off);
            if (r < 0) throw new EOFException("payload 提前结束");
            off += r;
        }
    }

    // ---------------- 写帧 ----------------

    public static void writeText(OutputStream out, String text) throws IOException {
        write(out, OP_TEXT, text.getBytes("UTF-8"));
    }

    public static void writeBinary(OutputStream out, byte[] data) throws IOException {
        write(out, OP_BIN, data);
    }

    public static void writePing(OutputStream out, byte[] data) throws IOException {
        write(out, OP_PING, data == null ? new byte[0] : data);
    }

    public static void writePong(OutputStream out, byte[] data) throws IOException {
        write(out, OP_PONG, data == null ? new byte[0] : data);
    }

    public static void writeClose(OutputStream out, int code, String reason)
            throws IOException {
        byte[] r = reason == null ? new byte[0] : reason.getBytes("UTF-8");
        byte[] p = new byte[2 + r.length];
        p[0] = (byte) ((code >> 8) & 0xFF);
        p[1] = (byte) (code & 0xFF);
        System.arraycopy(r, 0, p, 2, r.length);
        write(out, OP_CLOSE, p);
    }

    /** 服务端发帧：不加掩码（单会话写入由 WsSession.writeLock 串行化，不加全局锁） */
    public static void write(OutputStream out, int opcode, byte[] payload)
            throws IOException {
        if (payload == null) payload = new byte[0];
        int n = payload.length;

        byte[] head;
        if (n < 126) {
            head = new byte[2];
            head[1] = (byte) n;
        } else if (n <= 0xFFFF) {
            head = new byte[4];
            head[1] = 126;
            head[2] = (byte) ((n >> 8) & 0xFF);
            head[3] = (byte) (n & 0xFF);
        } else {
            head = new byte[10];
            head[1] = 127;
            long l = n;
            for (int i = 9; i >= 2; i--) {
                head[i] = (byte) (l & 0xFF);
                l >>= 8;
            }
        }
        head[0] = (byte) (0x80 | (opcode & 0x0F));

        out.write(head);
        out.write(payload);
        out.flush();
    }

    /** 生成随机 masking key（仅测试用；服务端不掩码） */
    public static byte[] randomMask(Random r) {
        byte[] m = new byte[4];
        r.nextBytes(m);
        return m;
    }
}
