package com.r1.hub.ws;

/**
 * Base64 编码（标准表 + padding）。
 *
 * 不用 android.util.Base64：那是 API 8+ 的，虽然 R1 是 5.1 一定有，
 * 但 compileOnly 只借类型不打包，运行时一旦被别的类加载器抢先就麻烦。
 * 自己实现 40 行，零不确定性。
 */
public final class Base64 {

    private static final char[] TABLE =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    private Base64() { }

    public static String encode(byte[] d) {
        if (d == null || d.length == 0) return "";
        StringBuilder sb = new StringBuilder((d.length + 2) / 3 * 4);
        int i = 0;
        while (i + 2 < d.length) {
            int n = ((d[i] & 0xFF) << 16) | ((d[i + 1] & 0xFF) << 8) | (d[i + 2] & 0xFF);
            sb.append(TABLE[(n >> 18) & 63]);
            sb.append(TABLE[(n >> 12) & 63]);
            sb.append(TABLE[(n >> 6) & 63]);
            sb.append(TABLE[n & 63]);
            i += 3;
        }
        int rem = d.length - i;
        if (rem == 1) {
            int n = (d[i] & 0xFF) << 16;
            sb.append(TABLE[(n >> 18) & 63]);
            sb.append(TABLE[(n >> 12) & 63]);
            sb.append("==");
        } else if (rem == 2) {
            int n = ((d[i] & 0xFF) << 16) | ((d[i + 1] & 0xFF) << 8);
            sb.append(TABLE[(n >> 18) & 63]);
            sb.append(TABLE[(n >> 12) & 63]);
            sb.append(TABLE[(n >> 6) & 63]);
            sb.append('=');
        }
        return sb.toString();
    }
}
