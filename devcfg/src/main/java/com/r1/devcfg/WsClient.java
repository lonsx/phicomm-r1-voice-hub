package com.r1.devcfg;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 轻量纯 Java RFC-6455 WSS 客户端与共用加密/证书工具：
 * - 供 XunfeiClient / EdgeTtsClient 共用；
 * - 兼容 Android 5.1.1 (API 22) 与桌面 JDK 17，不依赖 java.util.Base64；
 * - 在系统根证书之外额外补充 GlobalSign Root R46，解决 Android 5.1.1 直连讯飞缺根证书问题。
 */
final class WsClient {

    private static final SecureRandom RNG = new SecureRandom();
    private static final char[] B64_ENC =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
    private static final char[] HEX_UPPER = "0123456789ABCDEF".toCharArray();

    /**
     * GlobalSign Root R46 (2019-03-20 ~ 2046-03-20, SHA256=4fa3126d8d3a11d1...).
     * Android 5.1.1 出厂系统证书库（2015 年）未收录该根证书，导致直连讯飞 IAT/TTS 握手失败。
     */
    private static final String GLOBALSIGN_ROOT_R46_B64 =
            "MIIFWjCCA0KgAwIBAgISEdK7udcjGJ5AXwqdLdDfJWfRMA0GCSqGSIb3DQEBDAUA"
            + "MEYxCzAJBgNVBAYTAkJFMRkwFwYDVQQKExBHbG9iYWxTaWduIG52LXNhMRwwGgYD"
            + "VQQDExNHbG9iYWxTaWduIFJvb3QgUjQ2MB4XDTE5MDMyMDAwMDAwMFoXDTQ2MDMy"
            + "MDAwMDAwMFowRjELMAkGA1UEBhMCQkUxGTAXBgNVBAoTEEdsb2JhbFNpZ24gbnYt"
            + "c2ExHDAaBgNVBAMTE0dsb2JhbFNpZ24gUm9vdCBSNDYwggIiMA0GCSqGSIb3DQEB"
            + "AQUAA4ICDwAwggIKAoICAQCsrHQy6LNl5brtQyYdpokNRbopiLKkHWPd08EsCVeJ"
            + "OaFV6Wc0dwxu5FUdUiXSE2te4R2pt32JMl8Nnp8semNgQB+msLZ4j5lUlghYruQG"
            + "vGIFAha/r6gjA7aUD7xubMLL1aa7DOn2wQL7Id5m3RerdELv8HQvJfTqa1VbkNud"
            + "316HCkD7rRlr+/fKYIje2sGP1q7Vf9Q8g+7XFkyDRTNrJ9CG0Bwta/OrffGFqfUo"
            + "0q3v84RLHIf8E6M6cqJaESvWJ3En7YEtbWaBkoe0G1h6zD8K+kZPTXhc+CtI4wSE"
            + "y132tGqzZfxCnlEmIyDLPRT5ge1lFgBPGmSXZgjPjHvjK8Cd+RTyG/FWaha/LIWF"
            + "zXg4mutCagI0GIMXTpRW+LaCtfOW3T3zvn8gdz57GSNrLNRyc0NXfeD412lPFzYE"
            + "+cCQYDdF3uYM2HSNrpyibXRdQr4G9dlkbgIQrImwTDsHTUB+JMWKmIJ5jqSngiCN"
            + "I/onccnfxkF0oE32kRbcRoxfKWMxWXEM2G/CtjJ9++ZdU6Z+Ffy7dXxd7Pj2Fxz"
            + "sx2sZy/N78CsHpdlseVR2bJ0cpm4O6XkMqCNqo98bMDGfsVR7/mrLZqrcZdCinkq"
            + "aByFrgY/bxFn63iLABJzjqls2k+g9vXqhnQt2sQvHnf3PmKgGwvgqo6GDoLclcqU"
            + "C4wIDAQABo0IwQDAOBgNVHQ8BAf8EBAMCAYYwDwYDVR0TAQH/BAUwAwEB/zAdBgNV"
            + "HQ4EFgQUA1yrc4GHqMywptWU4jaWSf8FmSwwDQYJKoZIhvcNAQEMBQADggIBAHx4"
            + "7PYCLLtbfpIrXTncvtgdokIzTfnvpCo7RGkerNlFo048p9gkUbJUHJNOxO97k4Vg"
            + "JuoJSOD1u8fpaNK7ajFxzHmuEajwmf3lH7wvqMxX63bEIaZHU1VNaL8FpO7XJqt"
            + "i2kM3S+LGteWygxk6x9PbTZ4IevPuzz5i+6zoYMzRx6Fcg0XERczzF2sUyQQCPtI"
            + "kpnnpHs6i58FZFZ8d4kuaPp92CC1r2LpXFNqD6v6MVenQTqnMdzGxRBF6XLE+0xR"
            + "FFRhiJBPSy03OXIPBNvIQtQ6IbbjhVp+J3pZmOUdkLG5NrmJ7v2B0GbhWrJKsFjL"
            + "trWhV/pi60zTe9Mlhww6G9kuEYO4Ne7UyWHmRVSyBQ7N0H3qqJZ4d16GLuc1CLgS"
            + "kZoNNiTW2bKg2SnkheCLQQrzRQDGQob4Ez8pn7fXwgNNgyYMqIgXQBztSvwyeqiv"
            + "5u+YfjyW6hY0XHgL+XVAEV8/+LbzvXMAaq7afJMbfc2hIkCwU9D9SGuTSyxTDYWn"
            + "P4vkYxboznxSjBF25cfe1lNj2M8FawTSLfJvdkzrnE6JwYZ+vj+vYxXX4M2bUdGc"
            + "6N3ec592kD3ZDZopD8p/7DEJ4Y9HiD2971KE9dJeFt0g5QdYg/NA6s/rob8SKunE"
            + "3vouXsXgxT7PntgMTzlSdriVZzH81Xwj3QEUxeCp6";

    private static volatile SSLSocketFactory cachedFactory;

    private final Socket sock;
    private final InputStream in;
    private final OutputStream out;
    private final Object writeLock = new Object();

    static final class Frame {
        final int opcode;
        final byte[] data;

        Frame(int opcode, byte[] data) {
            this.opcode = opcode;
            this.data = data;
        }

        String text() throws IOException {
            return new String(data, "UTF-8");
        }
    }

    static final class HttpErrorException extends IOException {
        final int statusCode;
        final Map<String, String> headers;

        HttpErrorException(int statusCode, String statusLine, Map<String, String> headers) {
            super("WS 握手失败: " + statusLine);
            this.statusCode = statusCode;
            this.headers = headers;
        }
    }

    private WsClient(Socket sock, InputStream in, OutputStream out) {
        this.sock = sock;
        this.in = in;
        this.out = out;
    }

    static WsClient connect(String host, int port, String pathAndQuery,
                            Map<String, String> extraHeaders, int timeoutMs) throws Exception {
        return connect(host, port, pathAndQuery, extraHeaders, timeoutMs, true);
    }

    static WsClient connectPlain(String host, int port, String pathAndQuery,
                                 Map<String, String> extraHeaders, int timeoutMs) throws Exception {
        return connect(host, port, pathAndQuery, extraHeaders, timeoutMs, false);
    }

    static WsClient connect(String host, int port, String pathAndQuery,
                            Map<String, String> extraHeaders, int timeoutMs, boolean useTls) throws Exception {
        int safeTimeout = Math.max(1000, timeoutMs);
        Socket raw = new Socket();
        Socket sock = null;
        try {
            raw.connect(new java.net.InetSocketAddress(host, port), safeTimeout);
            raw.setSoTimeout(safeTimeout);
            if (useTls) {
                SSLSocketFactory sf = tls12Factory();
                SSLSocket ssl = (SSLSocket) sf.createSocket(raw, host, port, true);
                ssl.setSoTimeout(safeTimeout);
                try { ssl.setEnabledProtocols(new String[]{"TLSv1.2", "TLSv1.1", "TLSv1"}); } catch (Throwable ignore) { }
                enableSni(ssl, host);
                ssl.startHandshake();
                HostnameVerifier hv = HttpsURLConnection.getDefaultHostnameVerifier();
                if (hv != null) {
                    SSLSession session = ssl.getSession();
                    if (!hv.verify(host, session)) {
                        throw new SSLException("HTTPS 主机名校验失败: " + host);
                    }
                }
                sock = ssl;
            } else {
                sock = raw;
            }

            byte[] nonce = new byte[16];
            RNG.nextBytes(nonce);
            String wsKey = base64Encode(nonce);
            String hostHdr = ((useTls && port != 443) || (!useTls && port != 80)) ? (host + ":" + port) : host;
            StringBuilder req = new StringBuilder();
            req.append("GET ").append(pathAndQuery).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(hostHdr).append("\r\n");
            req.append("Upgrade: websocket\r\n");
            req.append("Connection: Upgrade\r\n");
            req.append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n");
            req.append("Sec-WebSocket-Version: 13\r\n");
            if (extraHeaders != null) {
                for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        req.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
                    }
                }
            }
            req.append("\r\n");

            OutputStream os = sock.getOutputStream();
            os.write(req.toString().getBytes("UTF-8"));
            os.flush();

            InputStream is = new java.io.BufferedInputStream(sock.getInputStream(), 8192);
            ByteArrayOutputStream hdr = new ByteArrayOutputStream();
            int state = 0;
            while (state < 4) {
                int b = is.read();
                if (b < 0) throw new EOFException("WS 握手连接被关闭");
                hdr.write(b);
                if (b == '\r' && (state == 0 || state == 2)) state++;
                else if (b == '\n' && (state == 1 || state == 3)) state++;
                else state = 0;
                if (hdr.size() > 16384) throw new IOException("WS 响应头过长");
            }

            String hdrStr = new String(hdr.toByteArray(), "UTF-8");
            String[] lines = hdrStr.split("\r\n");
            String firstLine = lines.length > 0 ? lines[0] : "";
            Map<String, String> respHeaders = new LinkedHashMap<String, String>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    String k = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String v = lines[i].substring(colon + 1).trim();
                    respHeaders.put(k, v);
                }
            }

            int status = parseHttpStatus(firstLine);
            if (status != 101) {
                throw new HttpErrorException(status, firstLine, respHeaders);
            }
            return new WsClient(sock, is, os);
        } catch (Throwable t) {
            try { if (sock != null) sock.close(); else raw.close(); } catch (Throwable ignore) { }
            if (t instanceof Exception) throw (Exception) t;
            throw new IOException(t);
        }
    }

    private static int parseHttpStatus(String statusLine) {
        if (statusLine == null) return 0;
        String[] parts = statusLine.trim().split("\\s+");
        if (parts.length < 2) return 0;
        try {
            return Integer.parseInt(parts[1]);
        } catch (NumberFormatException ignore) {
            return 0;
        }
    }

    void sendText(String s) throws IOException {
        sendFrame(0x81, s.getBytes("UTF-8"));
    }

    void sendBinary(byte[] payload) throws IOException {
        sendFrame(0x82, payload == null ? new byte[0] : payload);
    }

    private final byte[] txMask = new byte[4];

    private void sendFrame(int firstByte, byte[] payload) throws IOException {
        int len = payload.length;
        int hdrLen = 2 + (len < 126 ? 0 : (len < 65536 ? 2 : 8)) + 4;
        byte[] buf = new byte[hdrLen + len];
        synchronized (writeLock) {
            RNG.nextBytes(txMask);
            int p = 0;
            buf[p++] = (byte) firstByte;
            if (len < 126) {
                buf[p++] = (byte) (0x80 | len);
            } else if (len < 65536) {
                buf[p++] = (byte) (0x80 | 126);
                buf[p++] = (byte) ((len >> 8) & 0xFF);
                buf[p++] = (byte) (len & 0xFF);
            } else {
                buf[p++] = (byte) (0x80 | 127);
                long l = len;
                for (int i = 7; i >= 0; i--) buf[p++] = (byte) ((l >> (i * 8)) & 0xFF);
            }
            buf[p++] = txMask[0];
            buf[p++] = txMask[1];
            buf[p++] = txMask[2];
            buf[p++] = txMask[3];
            for (int i = 0; i < len; i++) {
                buf[p + i] = (byte) (payload[i] ^ txMask[i & 3]);
            }
            out.write(buf);
            out.flush();
        }
    }

    Frame readFrame() throws IOException {
        ByteArrayOutputStream frag = null;
        int fragOpcode = 0;
        while (true) {
            int b0 = in.read();
            if (b0 < 0) return null;
            int b1 = in.read();
            if (b1 < 0) throw new EOFException("WS 帧截断");
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) {
                int hi = in.read();
                int lo = in.read();
                if (hi < 0 || lo < 0) throw new EOFException("WS 帧长度截断");
                len = ((hi & 0xFF) << 8) | (lo & 0xFF);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    int bi = in.read();
                    if (bi < 0) throw new EOFException("WS 帧长度截断");
                    len = (len << 8) | (bi & 0xFF);
                }
            }
            byte[] mask = null;
            if (masked) {
                mask = new byte[4];
                readFully(in, mask);
            }
            if (len < 0 || len > 8L * 1024L * 1024L) throw new IOException("WS 帧过大: " + len);
            byte[] data = new byte[(int) len];
            readFully(in, data);
            if (mask != null) {
                for (int i = 0; i < data.length; i++) data[i] ^= mask[i & 3];
            }
            if (opcode == 0x8) return null;
            if (opcode == 0x9) {
                sendPong(data);
                continue;
            }
            if (opcode == 0xA) continue;
            if (!fin || frag != null) {
                if (frag == null) {
                    frag = new ByteArrayOutputStream();
                    fragOpcode = opcode;
                }
                frag.write(data);
                if (fin) return new Frame(fragOpcode, frag.toByteArray());
            } else {
                return new Frame(opcode, data);
            }
        }
    }

    String readTextFrame() throws IOException {
        while (true) {
            Frame f = readFrame();
            if (f == null) return null;
            if (f.opcode == 0x1) return f.text();
        }
    }

    private void sendPong(byte[] payload) throws IOException {
        int n = Math.min(payload.length, 125);
        byte[] buf = new byte[6 + n];
        synchronized (writeLock) {
            RNG.nextBytes(txMask);
            buf[0] = (byte) 0x8A;
            buf[1] = (byte) (0x80 | n);
            buf[2] = txMask[0];
            buf[3] = txMask[1];
            buf[4] = txMask[2];
            buf[5] = txMask[3];
            for (int i = 0; i < n; i++) buf[6 + i] = (byte) (payload[i] ^ txMask[i & 3]);
            out.write(buf);
            out.flush();
        }
    }

    void setSoTimeout(int timeoutMs) {
        try { sock.setSoTimeout(Math.max(1000, timeoutMs)); } catch (Throwable ignore) { }
    }

    void close() {
        try { sock.close(); } catch (Throwable ignore) { }
    }

    private static void enableSni(SSLSocket sock, String host) {
        if (sock == null || host == null || host.isEmpty()) return;
        try {
            sock.getClass().getMethod("setHostname", String.class).invoke(sock, host);
        } catch (Throwable ignore) { }
    }

    static SSLSocketFactory tls12Factory() {
        if (cachedFactory != null) return cachedFactory;
        synchronized (WsClient.class) {
            if (cachedFactory != null) return cachedFactory;
            try {
                X509TrustManager systemTm = defaultX509TrustManager(null);
                X509TrustManager extraTm = extraRootsTrustManager();
                TrustManager[] tms;
                if (systemTm != null && extraTm != null) {
                    tms = new TrustManager[]{new CompositeTrustManager(systemTm, extraTm)};
                } else if (systemTm != null) {
                    tms = new TrustManager[]{systemTm};
                } else {
                    tms = null;
                }
                SSLContext sc = SSLContext.getInstance("TLSv1.2");
                sc.init(null, tms, null);
                try {
                    sc.getClientSessionContext().setSessionCacheSize(32);
                    sc.getClientSessionContext().setSessionTimeout(3600);
                } catch (Throwable ignore) { }
                cachedFactory = sc.getSocketFactory();
                return cachedFactory;
            } catch (Throwable ignore) {
                return (SSLSocketFactory) SSLSocketFactory.getDefault();
            }
        }
    }

    private static X509TrustManager extraRootsTrustManager() {
        try {
            byte[] der = base64Decode(GLOBALSIGN_ROOT_R46_B64);
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Certificate cert = cf.generateCertificate(new ByteArrayInputStream(der));
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            ks.setCertificateEntry("globalsign_r46", cert);
            return defaultX509TrustManager(ks);
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static X509TrustManager defaultX509TrustManager(KeyStore ks) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        TrustManager[] list = tmf.getTrustManagers();
        for (int i = 0; i < list.length; i++) {
            if (list[i] instanceof X509TrustManager) {
                return (X509TrustManager) list[i];
            }
        }
        return null;
    }

    private static final class CompositeTrustManager implements X509TrustManager {
        private final X509TrustManager primary;
        private final X509TrustManager secondary;

        CompositeTrustManager(X509TrustManager primary, X509TrustManager secondary) {
            this.primary = primary;
            this.secondary = secondary;
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            primary.checkClientTrusted(chain, authType);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            try {
                primary.checkServerTrusted(chain, authType);
            } catch (CertificateException primaryErr) {
                try {
                    secondary.checkServerTrusted(chain, authType);
                } catch (CertificateException ignore) {
                    throw primaryErr;
                }
            }
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            X509Certificate[] a = primary.getAcceptedIssuers();
            X509Certificate[] b = secondary.getAcceptedIssuers();
            X509Certificate[] merged = new X509Certificate[a.length + b.length];
            System.arraycopy(a, 0, merged, 0, a.length);
            System.arraycopy(b, 0, merged, a.length, b.length);
            return merged;
        }
    }

    private static void readFully(InputStream is, byte[] dst) throws IOException {
        int off = 0;
        while (off < dst.length) {
            int r = is.read(dst, off, dst.length - off);
            if (r < 0) throw new EOFException("WS 载荷提前结束");
            off += r;
        }
    }

    static String randomHexUpper(int byteLen) {
        byte[] b = new byte[byteLen];
        RNG.nextBytes(b);
        return toHexUpper(b);
    }

    static String randomHexLower(int byteLen) {
        return randomHexUpper(byteLen).toLowerCase(Locale.ROOT);
    }

    static String toHexUpper(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = HEX_UPPER[(v >>> 4) & 0xF];
            out[i * 2 + 1] = HEX_UPPER[v & 0xF];
        }
        return new String(out);
    }

    static String base64Encode(byte[] data) {
        if (data == null || data.length == 0) return "";
        StringBuilder sb = new StringBuilder(((data.length + 2) / 3) * 4);
        int i = 0;
        while (i < data.length) {
            int b0 = data[i++] & 0xFF;
            int has1 = i < data.length ? 1 : 0;
            int b1 = has1 != 0 ? (data[i++] & 0xFF) : 0;
            int has2 = i < data.length ? 1 : 0;
            int b2 = has2 != 0 ? (data[i++] & 0xFF) : 0;
            int n = (b0 << 16) | (b1 << 8) | b2;
            sb.append(B64_ENC[(n >> 18) & 0x3F]);
            sb.append(B64_ENC[(n >> 12) & 0x3F]);
            sb.append(has1 != 0 ? B64_ENC[(n >> 6) & 0x3F] : '=');
            sb.append(has2 != 0 ? B64_ENC[n & 0x3F] : '=');
        }
        return sb.toString();
    }

    static byte[] base64Decode(String s) {
        if (s == null || s.isEmpty()) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream((s.length() * 3) / 4);
        int val = 0;
        int valb = -8;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '=' || c <= ' ') continue;
            int d = -1;
            if (c >= 'A' && c <= 'Z') d = c - 'A';
            else if (c >= 'a' && c <= 'z') d = c - 'a' + 26;
            else if (c >= '0' && c <= '9') d = c - '0' + 52;
            else if (c == '+' || c == '-') d = 62;
            else if (c == '/' || c == '_') d = 63;
            if (d < 0) continue;
            val = (val << 6) + d;
            valb += 6;
            if (valb >= 0) {
                out.write((val >> valb) & 0xFF);
                valb -= 8;
            }
        }
        return out.toByteArray();
    }
}
