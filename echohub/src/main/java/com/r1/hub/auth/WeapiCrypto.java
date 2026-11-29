package com.r1.hub.auth;

import com.r1.hub.net.B64;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.SecureRandom;

/**
 * 网易云音乐 weapi 请求加密器（AES-128-CBC + 无填充 RSA-1024）。
 * 纯 JDK javax.crypto / java.math 实现，无需任何三方库。
 */
public final class WeapiCrypto {

    private static final String MODULUS =
            "00e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b725"
            + "152b3ab17a876aea8a5aa76d2e417629ec4ee341f56135fccf695280104e0312"
            + "ecbda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424"
            + "d813cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7";
    private static final String PUB_EXP = "010001";
    private static final String NONCE = "0CoJUm6Qyw8W8jud";
    private static final String IV = "0102030405060708";
    private static final char[] CHARS =
            "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789".toCharArray();
    private static final SecureRandom RNG = new SecureRandom();

    private WeapiCrypto() { }

    public static final class Encrypted {
        public final String params;
        public final String encSecKey;

        Encrypted(String params, String encSecKey) {
            this.params = params;
            this.encSecKey = encSecKey;
        }
    }

    public static Encrypted encrypt(String jsonPayload) throws Exception {
        String secKey = randomKey(16);
        String first = aesCbcBase64(jsonPayload, NONCE);
        String params = aesCbcBase64(first, secKey);
        String encSecKey = rsaNoPadHex(reverse(secKey));
        return new Encrypted(params, encSecKey);
    }

    public static String md5Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < d.length; i++) {
                int v = d[i] & 0xff;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String aesCbcBase64(String plain, String key) throws Exception {
        IvParameterSpec iv = new IvParameterSpec(IV.getBytes("UTF-8"));
        SecretKeySpec skey = new SecretKeySpec(key.getBytes("UTF-8"), "AES");
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.ENCRYPT_MODE, skey, iv);
        byte[] enc = cipher.doFinal(plain.getBytes("UTF-8"));
        return B64.encode(enc);
    }

    private static String rsaNoPadHex(String text) throws Exception {
        BigInteger m = new BigInteger(1, text.getBytes("UTF-8"));
        BigInteger e = new BigInteger(PUB_EXP, 16);
        BigInteger n = new BigInteger(MODULUS, 16);
        BigInteger res = m.modPow(e, n);
        String hex = res.toString(16);
        StringBuilder sb = new StringBuilder(256);
        for (int i = hex.length(); i < 256; i++) sb.append('0');
        sb.append(hex);
        return sb.toString();
    }

    private static String randomKey(int len) {
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(CHARS[RNG.nextInt(CHARS.length)]);
        }
        return sb.toString();
    }

    private static String reverse(String s) {
        return new StringBuilder(s).reverse().toString();
    }
}
