package com.r1.hub.net;

import java.io.ByteArrayOutputStream;

/**
 * 纯 Java Base64 编解码器。
 *
 * <p>为什么不用 {@code java.util.Base64}：R1 运行 Android 5.1.1（API 22），
 * 而 {@code java.util.Base64} 是 API 26 才加入的；同时也希望代码能在桌面 JDK
 * 的单测里无 Android SDK 依赖地直接运行。</p>
 */
public final class B64 {

    private static final char[] ENC =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final int[] DEC = new int[128];

    static {
        for (int i = 0; i < DEC.length; i++) DEC[i] = -1;
        for (int i = 0; i < ENC.length; i++) DEC[ENC[i]] = i;
    }

    private B64() { }

    public static String encode(byte[] data) {
        if (data == null || data.length == 0) return "";
        StringBuilder sb = new StringBuilder((data.length + 2) / 3 * 4);
        int i = 0;
        while (i < data.length) {
            int b0 = data[i++] & 0xff;
            int b1 = i < data.length ? (data[i++] & 0xff) : -1;
            int b2 = i < data.length ? (data[i++] & 0xff) : -1;
            sb.append(ENC[b0 >> 2]);
            sb.append(ENC[((b0 & 0x03) << 4) | (b1 >= 0 ? (b1 >> 4) : 0)]);
            sb.append(b1 >= 0 ? ENC[((b1 & 0x0f) << 2) | (b2 >= 0 ? (b2 >> 6) : 0)] : '=');
            sb.append(b2 >= 0 ? ENC[b2 & 0x3f] : '=');
        }
        return sb.toString();
    }

    public static byte[] decode(String s) {
        if (s == null || s.length() == 0) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length() * 3 / 4);
        int buf = 0;
        int bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=') break;
            if (c >= 128) continue;
            int v = DEC[c];
            if (v < 0) continue;
            buf = (buf << 6) | v;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                out.write((buf >> bits) & 0xff);
            }
        }
        return out.toByteArray();
    }
}
