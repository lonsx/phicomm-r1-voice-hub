package com.r1.hub.net;

import org.json.JSONObject;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * 纯 Java RFC 8032 Ed25519 签名与和风天气 JWT（EdDSA）生成工具。
 * 零第三方依赖，兼容 Java 8 与 Android 5.1（API 21/22，无 java.security.Ed25519 与 java.util.Base64）。
 */
public final class Ed25519 {

    private static final BigInteger P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger L = BigInteger.ONE.shiftLeft(252)
            .add(new BigInteger("27742317777372353535851937790883648493"));
    private static final BigInteger TWO = BigInteger.valueOf(2);
    private static final BigInteger THREE = BigInteger.valueOf(3);
    private static final BigInteger D = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    private static final BigInteger D2 = D.multiply(TWO).mod(P);
    private static final BigInteger I = TWO.modPow(P.subtract(BigInteger.ONE).divide(BigInteger.valueOf(4)), P);

    private static final BigInteger[] BASE_POINT;
    private static final BigInteger[] NEUTRAL = { BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO };

    // RFC 8410 Ed25519 OID: 1.3.101.112 -> 06 03 2B 65 70
    private static final byte[] PKCS8_OID = { 0x06, 0x03, 0x2B, 0x65, 0x70 };

    static {
        BigInteger by = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P);
        BigInteger bx = recoverX(by, false);
        BASE_POINT = new BigInteger[] { bx, by, BigInteger.ONE, bx.multiply(by).mod(P) };
    }

    private Ed25519() { }

    private static BigInteger recoverX(BigInteger y, boolean sign) {
        BigInteger y2 = y.multiply(y).mod(P);
        BigInteger u = y2.subtract(BigInteger.ONE).mod(P);
        BigInteger v = D.multiply(y2).add(BigInteger.ONE).mod(P);
        BigInteger x2 = u.multiply(v.modInverse(P)).mod(P);
        BigInteger x = x2.modPow(P.add(THREE).divide(BigInteger.valueOf(8)), P);
        if (!x.multiply(x).mod(P).equals(x2)) {
            x = x.multiply(I).mod(P);
        }
        if (x.testBit(0) != sign) {
            x = P.subtract(x).mod(P);
        }
        return x;
    }

    private static BigInteger[] pointAdd(BigInteger[] p1, BigInteger[] p2) {
        BigInteger a = p1[1].subtract(p1[0]).multiply(p2[1].subtract(p2[0])).mod(P);
        BigInteger b = p1[1].add(p1[0]).multiply(p2[1].add(p2[0])).mod(P);
        BigInteger c = p1[3].multiply(D2).multiply(p2[3]).mod(P);
        BigInteger d = p1[2].multiply(TWO).multiply(p2[2]).mod(P);
        BigInteger e = b.subtract(a).mod(P);
        BigInteger f = d.subtract(c).mod(P);
        BigInteger g = d.add(c).mod(P);
        BigInteger h = b.add(a).mod(P);
        return new BigInteger[] {
                e.multiply(f).mod(P),
                g.multiply(h).mod(P),
                f.multiply(g).mod(P),
                e.multiply(h).mod(P)
        };
    }

    private static BigInteger[] scalarMul(BigInteger k, BigInteger[] pt) {
        BigInteger[] acc = NEUTRAL;
        BigInteger[] cur = pt;
        int bits = k.bitLength();
        for (int i = 0; i < bits; i++) {
            if (k.testBit(i)) acc = pointAdd(acc, cur);
            cur = pointAdd(cur, cur);
        }
        return acc;
    }

    private static byte[] encodePoint(BigInteger[] pt) {
        BigInteger zInv = pt[2].modInverse(P);
        BigInteger x = pt[0].multiply(zInv).mod(P);
        BigInteger y = pt[1].multiply(zInv).mod(P);
        byte[] out = toLeBytes32(y);
        if (x.testBit(0)) out[31] |= (byte) 0x80;
        return out;
    }

    private static byte[] toLeBytes32(BigInteger v) {
        byte[] out = new byte[32];
        byte[] be = v.toByteArray();
        int idx = 0;
        for (int i = be.length - 1; i >= 0 && idx < 32; i--) {
            out[idx++] = be[i];
        }
        return out;
    }

    private static BigInteger fromLeBytes(byte[] src) {
        byte[] be = new byte[src.length + 1];
        for (int i = 0; i < src.length; i++) {
            be[be.length - 1 - i] = src[i];
        }
        return new BigInteger(be);
    }

    private static byte[] sha512(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-512");
            for (int i = 0; i < parts.length; i++) {
                if (parts[i] != null && parts[i].length > 0) md.update(parts[i]);
            }
            return md.digest();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-512 unavailable", e);
        }
    }

    private static BigInteger clampScalar(byte[] h) {
        byte[] a = Arrays.copyOfRange(h, 0, 32);
        a[0] &= (byte) 248;
        a[31] &= (byte) 127;
        a[31] |= (byte) 64;
        return fromLeBytes(a);
    }

    /** 由 32 字节种子推导公钥 */
    public static byte[] publicKey(byte[] seed32) {
        if (seed32 == null || seed32.length != 32) {
            throw new IllegalArgumentException("Ed25519 seed must be 32 bytes");
        }
        BigInteger a = clampScalar(sha512(seed32));
        return encodePoint(scalarMul(a, BASE_POINT));
    }

    /** RFC 8032 Ed25519 签名，返回 64 字节签名 */
    public static byte[] sign(byte[] seed32, byte[] message) {
        if (seed32 == null || seed32.length != 32) {
            throw new IllegalArgumentException("Ed25519 seed must be 32 bytes");
        }
        byte[] msg = message == null ? new byte[0] : message;
        byte[] h = sha512(seed32);
        BigInteger a = clampScalar(h);
        byte[] prefix = Arrays.copyOfRange(h, 32, 64);
        byte[] pub = encodePoint(scalarMul(a, BASE_POINT));
        BigInteger r = fromLeBytes(sha512(prefix, msg)).mod(L);
        byte[] encR = encodePoint(scalarMul(r, BASE_POINT));
        BigInteger k = fromLeBytes(sha512(encR, pub, msg)).mod(L);
        BigInteger s = r.add(k.multiply(a)).mod(L);
        byte[] sig = new byte[64];
        System.arraycopy(encR, 0, sig, 0, 32);
        System.arraycopy(toLeBytes32(s), 0, sig, 32, 32);
        return sig;
    }

    /**
     * 解析私钥字符串为 32 字节 Ed25519 种子。
     * 支持：PKCS#8 PEM（BEGIN PRIVATE KEY）、64 位十六进制种子、Base64/Base64URL 编码的 32B 种子或 PKCS#8 DER。
     */
    public static byte[] parseSeed(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        // 兼容在单行配置中转义的 \n
        if (s.indexOf("\\n") >= 0 && s.indexOf('\n') < 0) {
            s = s.replace("\\n", "\n").replace("\\r", "\r");
        }
        if (s.contains("BEGIN") && s.contains("PRIVATE KEY")) {
            s = s.replaceAll("-----BEGIN [^-]+-----", "")
                    .replaceAll("-----END [^-]+-----", "")
                    .replaceAll("\\s+", "");
            return extractSeedFromDer(decodeBase64Any(s));
        }
        String compact = s.replaceAll("\\s+", "");
        if (compact.length() == 64 && compact.matches("[0-9a-fA-F]+")) {
            byte[] out = new byte[32];
            for (int i = 0; i < 32; i++) {
                out[i] = (byte) Integer.parseInt(compact.substring(i * 2, i * 2 + 2), 16);
            }
            return out;
        }
        byte[] dec = decodeBase64Any(compact);
        if (dec == null) return null;
        if (dec.length == 32) return dec;
        return extractSeedFromDer(dec);
    }

    private static byte[] extractSeedFromDer(byte[] der) {
        if (der == null || der.length < 34) return null;
        if (der.length == 32) return der;
        int oidPos = indexOf(der, PKCS8_OID);
        if (oidPos < 0) return null;
        for (int i = oidPos + PKCS8_OID.length; i <= der.length - 34; i++) {
            if (der[i] == 0x04 && der[i + 1] == 0x20) {
                return Arrays.copyOfRange(der, i + 2, i + 34);
            }
        }
        return null;
    }

    private static int indexOf(byte[] hay, byte[] needle) {
        outer:
        for (int i = 0; i <= hay.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (hay[i + j] != needle[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    /** 构造和风天气 JWT（EdDSA），有效期 15 分钟 */
    public static String buildQWeatherJwt(String kid, String sub, byte[] seed32, long nowSec) {
        if (kid == null || kid.trim().isEmpty() || sub == null || sub.trim().isEmpty()) {
            throw new IllegalArgumentException("kid and sub are required");
        }
        try {
            JSONObject hdr = new JSONObject();
            hdr.put("alg", "EdDSA");
            hdr.put("kid", kid.trim());
            JSONObject pl = new JSONObject();
            pl.put("sub", sub.trim());
            pl.put("iat", nowSec - 30L);
            pl.put("exp", nowSec + 900L);
            String input = base64UrlNoPad(hdr.toString().getBytes("UTF-8"))
                    + "." + base64UrlNoPad(pl.toString().getBytes("UTF-8"));
            byte[] sig = sign(seed32, input.getBytes("ASCII"));
            return input + "." + base64UrlNoPad(sig);
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new IllegalStateException("JWT build failed", e);
        }
    }

    public static String base64UrlNoPad(byte[] data) {
        String std = B64.encode(data);
        int end = std.length();
        while (end > 0 && std.charAt(end - 1) == '=') end--;
        return std.substring(0, end).replace('+', '-').replace('/', '_');
    }

    private static byte[] decodeBase64Any(String s) {
        if (s == null || s.isEmpty()) return null;
        String norm = s.replace('-', '+').replace('_', '/');
        while ((norm.length() & 3) != 0) norm += "=";
        try {
            return B64.decode(norm);
        } catch (Throwable ignore) {
            return null;
        }
    }
}
