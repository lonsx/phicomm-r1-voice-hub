package com.r1.hub.net;

import com.r1.hub.L;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 面向路径 A（直连官方平台）的轻量 HTTP/HTTPS 客户端。
 *
 * <p>为什么需要单独封装：
 * 1. R1 系统是 Android 5.1.1（API 22），默认 HttpsURLConnection 可能未启用 TLSv1.2，
 *    连 music.163.com / ssl.ptlogin2.qq.com / graph.qq.com 时需要显式开启 TLSv1.2。
 * 2. EchoService 原生环境没有 okhttp3，纯标准库零依赖可直接在 player 进程与桌面单测运行。
 * 3. 登录与 OAuth 链路需要精细收集 Set-Cookie 并支持禁止自动 302 跳转读取 Location。</p>
 */
public final class TlsHttp {

    public static final int DEFAULT_TIMEOUT_MS = 10000;
    public static final String UA =
            "Mozilla/5.0 (Linux; Android 5.1.1; R1) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";

    private static volatile SSLSocketFactory tls12Factory;

    private TlsHttp() { }

    public static final class Resp {
        public int code;
        public byte[] body = new byte[0];
        public final Map<String, String> cookies = new LinkedHashMap<String, String>();
        public String location = "";

        public String text() {
            try {
                return new String(body, "UTF-8");
            } catch (Throwable t) {
                return new String(body);
            }
        }
    }

    public static Resp get(String url, Map<String, String> headers,
                           String cookieHeader, boolean followRedirects) throws IOException {
        return request("GET", url, null, null, headers, cookieHeader,
                followRedirects, DEFAULT_TIMEOUT_MS);
    }

    public static Resp get(String url, Map<String, String> headers,
                           String cookieHeader, boolean followRedirects, int timeoutMs) throws IOException {
        return request("GET", url, null, null, headers, cookieHeader,
                followRedirects, timeoutMs);
    }

    public static Resp postForm(String url, String formBody, Map<String, String> headers,
                                String cookieHeader, boolean followRedirects) throws IOException {
        byte[] payload = formBody == null ? new byte[0] : formBody.getBytes("UTF-8");
        return request("POST", url, payload, "application/x-www-form-urlencoded; charset=UTF-8",
                headers, cookieHeader, followRedirects, DEFAULT_TIMEOUT_MS);
    }

    public static Resp postJson(String url, String jsonBody, Map<String, String> headers,
                                String cookieHeader) throws IOException {
        byte[] payload = jsonBody == null ? new byte[0] : jsonBody.getBytes("UTF-8");
        return request("POST", url, payload, "application/json; charset=UTF-8",
                headers, cookieHeader, true, DEFAULT_TIMEOUT_MS);
    }

    /**
     * 透传音频流与 Range 分片响应到客户端输出流（解决 Android 5.1 播放器 TLSv1.2 与防盗链 Referer 问题）。
     */
    public static void streamProxy(String method, String urlStr, Map<String, String> headers,
                                   String cookieHeader, String rangeHeader,
                                   OutputStream clientOut) throws IOException {
        String curUrl = urlStr;
        HttpURLConnection conn = null;
        try {
            for (int hop = 0; hop < 4; hop++) {
                URL u = new URL(curUrl);
                conn = (HttpURLConnection) u.openConnection();
                if (conn instanceof HttpsURLConnection) {
                    SSLSocketFactory sf = getTls12Factory();
                    if (sf != null) ((HttpsURLConnection) conn).setSSLSocketFactory(sf);
                }
                conn.setInstanceFollowRedirects(false);
                conn.setRequestMethod("HEAD".equalsIgnoreCase(method) ? "HEAD" : "GET");
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(30000);
                conn.setRequestProperty("User-Agent", UA);
                if (cookieHeader != null && cookieHeader.length() > 0) {
                    conn.setRequestProperty("Cookie", cookieHeader);
                }
                if (rangeHeader != null && rangeHeader.length() > 0) {
                    conn.setRequestProperty("Range", rangeHeader);
                }
                if (headers != null) {
                    for (Map.Entry<String, String> e : headers.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null) {
                            conn.setRequestProperty(e.getKey(), e.getValue());
                        }
                    }
                }
                int code = conn.getResponseCode();
                if ((code == 301 || code == 302 || code == 303 || code == 307 || code == 308)) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    conn = null;
                    if (loc != null && loc.length() > 0) {
                        URL nextU = new URL(u, loc);
                        if (!u.getHost().equalsIgnoreCase(nextU.getHost())) {
                            cookieHeader = null;
                            if (headers != null) {
                                Map<String, String> stripped = new LinkedHashMap<String, String>();
                                for (Map.Entry<String, String> e : headers.entrySet()) {
                                    String ek = e.getKey() == null ? "" : e.getKey().toLowerCase(java.util.Locale.ROOT);
                                    if (!"authorization".equals(ek) && !"cookie".equals(ek) && !"x-user-token".equals(ek)) {
                                        stripped.put(e.getKey(), e.getValue());
                                    }
                                }
                                headers = stripped;
                            }
                        }
                        curUrl = nextU.toString();
                        continue;
                    }
                }
                String reason = code == 206 ? "Partial Content" : (code == 200 ? "OK" : "Upstream");
                StringBuilder sb = new StringBuilder();
                sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
                String ct = conn.getHeaderField("Content-Type");
                if (ct == null || ct.length() == 0) ct = "audio/mp4";
                sb.append("Content-Type: ").append(ct).append("\r\n");
                String cl = conn.getHeaderField("Content-Length");
                if (cl != null && cl.length() > 0) sb.append("Content-Length: ").append(cl).append("\r\n");
                String cr = conn.getHeaderField("Content-Range");
                if (cr != null && cr.length() > 0) sb.append("Content-Range: ").append(cr).append("\r\n");
                String ar = conn.getHeaderField("Accept-Ranges");
                sb.append("Accept-Ranges: ").append(ar != null && ar.length() > 0 ? ar : "bytes").append("\r\n");
                sb.append("Connection: close\r\n\r\n");
                clientOut.write(sb.toString().getBytes("UTF-8"));
                clientOut.flush();

                if (!"HEAD".equalsIgnoreCase(method)) {
                    InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
                    if (in != null) {
                        try {
                            byte[] buf = new byte[16384];
                            int n;
                            while ((n = in.read(buf)) > 0) {
                                clientOut.write(buf, 0, n);
                            }
                            clientOut.flush();
                        } finally {
                            try { in.close(); } catch (Throwable ignore) { }
                        }
                    }
                }
                return;
            }
            throw new IOException("重定向次数过多");
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignore) { }
        }
    }

    public static Resp request(String method, String urlStr, byte[] body, String contentType,
                               Map<String, String> headers, String cookieHeader,
                               boolean followRedirects, int timeoutMs) throws IOException {
        String curUrl = urlStr;
        String curMethod = method;
        byte[] curBody = body;
        String curContentType = contentType;
        Map<String, String> extraCookies = new LinkedHashMap<String, String>();
        for (int hop = 0; hop < 5; hop++) {
            String hopCookie = cookieHeader;
            if (!extraCookies.isEmpty()) {
                Map<String, String> merged = new LinkedHashMap<String, String>();
                parseCookieHeader(cookieHeader, merged);
                merged.putAll(extraCookies);
                hopCookie = joinCookies(merged);
            }
            // 手动跟进 301/302/303/307/308，解决 HttpURLConnection 遇到 http->https 跨协议不自动跳转的问题
            Resp resp = requestOnce(curMethod, curUrl, curBody, curContentType, headers,
                    hopCookie, false, timeoutMs);
            if (!resp.cookies.isEmpty()) {
                extraCookies.putAll(resp.cookies);
            }
            if (followRedirects
                    && (resp.code == 301 || resp.code == 302 || resp.code == 303
                        || resp.code == 307 || resp.code == 308)
                    && resp.location != null && resp.location.length() > 0) {
                URL curU = new URL(curUrl);
                URL nextU = new URL(curU, resp.location);
                if (!curU.getHost().equalsIgnoreCase(nextU.getHost())) {
                    cookieHeader = null;
                    extraCookies.clear();
                    if (headers != null) {
                        Map<String, String> stripped = new LinkedHashMap<String, String>();
                        for (Map.Entry<String, String> e : headers.entrySet()) {
                            String ek = e.getKey() == null ? "" : e.getKey().toLowerCase(java.util.Locale.ROOT);
                            if (!"authorization".equals(ek) && !"cookie".equals(ek) && !"x-user-token".equals(ek)) {
                                stripped.put(e.getKey(), e.getValue());
                            }
                        }
                        headers = stripped;
                    }
                }
                curUrl = nextU.toString();
                if (resp.code != 307 && resp.code != 308 && !"HEAD".equalsIgnoreCase(curMethod)) {
                    curMethod = "GET";
                    curBody = null;
                    curContentType = null;
                }
                continue;
            }
            if (hop > 0 && !extraCookies.isEmpty()) {
                resp.cookies.putAll(extraCookies);
            }
            return resp;
        }
        throw new IOException("重定向次数过多");
    }

    private static Resp requestOnce(String method, String urlStr, byte[] body, String contentType,
                                    Map<String, String> headers, String cookieHeader,
                                    boolean followRedirects, int timeoutMs) throws IOException {
        URL u = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        Resp resp = new Resp();
        try {
            if (conn instanceof HttpsURLConnection) {
                SSLSocketFactory sf = getTls12Factory();
                if (sf != null) ((HttpsURLConnection) conn).setSSLSocketFactory(sf);
            }
            conn.setInstanceFollowRedirects(followRedirects);
            conn.setRequestMethod(method);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("User-Agent", UA);
            if (cookieHeader != null && cookieHeader.length() > 0) {
                conn.setRequestProperty("Cookie", cookieHeader);
            }
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        conn.setRequestProperty(e.getKey(), e.getValue());
                    }
                }
            }
            if (body != null) {
                conn.setDoOutput(true);
                if (contentType != null) conn.setRequestProperty("Content-Type", contentType);
                conn.setRequestProperty("Content-Length", String.valueOf(body.length));
                OutputStream os = conn.getOutputStream();
                try {
                    os.write(body);
                    os.flush();
                } finally {
                    os.close();
                }
            }

            resp.code = conn.getResponseCode();
            String loc = conn.getHeaderField("Location");
            if (loc != null) resp.location = loc;

            Map<String, List<String>> hdrs = conn.getHeaderFields();
            if (hdrs != null) {
                for (Map.Entry<String, List<String>> e : hdrs.entrySet()) {
                    if (e.getKey() != null && "set-cookie".equalsIgnoreCase(e.getKey())
                            && e.getValue() != null) {
                        for (int i = 0; i < e.getValue().size(); i++) {
                            parseSetCookie(e.getValue().get(i), resp.cookies);
                        }
                    }
                }
            }

            InputStream in = resp.code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (in != null) {
                resp.body = readAll(in);
            }
        } finally {
            conn.disconnect();
        }
        return resp;
    }

    public static void parseSetCookie(String line, Map<String, String> out) {
        if (line == null) return;
        int semi = line.indexOf(';');
        String nv = semi >= 0 ? line.substring(0, semi).trim() : line.trim();
        int eq = nv.indexOf('=');
        if (eq <= 0) return;
        String k = nv.substring(0, eq).trim();
        String v = nv.substring(eq + 1).trim();
        if (k.length() > 0) out.put(k, v);
    }

    public static void parseCookieHeader(String cookieStr, Map<String, String> out) {
        if (cookieStr == null || cookieStr.length() == 0) return;
        String[] parts = cookieStr.split(";");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i].trim();
            int eq = p.indexOf('=');
            if (eq > 0) {
                out.put(p.substring(0, eq).trim(), p.substring(eq + 1).trim());
            }
        }
    }

    public static String joinCookies(Map<String, String> cookies) {
        if (cookies == null || cookies.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        Iterator<Map.Entry<String, String>> it = cookies.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, String> e = it.next();
            if (e.getValue() == null || e.getValue().length() == 0) continue;
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    public static String urlEnc(String s) {
        if (s == null) return "";
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 8 * 1024 * 1024) break;
            }
            return bos.toByteArray();
        } finally {
            try { in.close(); } catch (Throwable ignore) { }
        }
    }

    private static SSLSocketFactory getTls12Factory() {
        if (tls12Factory != null) return tls12Factory;
        try {
            SSLContext sc = SSLContext.getInstance("TLSv1.2");
            sc.init(null, null, null);
            final SSLSocketFactory base = sc.getSocketFactory();
            tls12Factory = new SSLSocketFactory() {
                @Override public String[] getDefaultCipherSuites() { return base.getDefaultCipherSuites(); }
                @Override public String[] getSupportedCipherSuites() { return base.getSupportedCipherSuites(); }
                @Override public Socket createSocket(Socket s, String h, int p, boolean a) throws IOException {
                    return enableTls(base.createSocket(s, h, p, a));
                }
                @Override public Socket createSocket(String h, int p) throws IOException {
                    return enableTls(base.createSocket(h, p));
                }
                @Override public Socket createSocket(String h, int p, InetAddress lh, int lp) throws IOException {
                    return enableTls(base.createSocket(h, p, lh, lp));
                }
                @Override public Socket createSocket(InetAddress h, int p) throws IOException {
                    return enableTls(base.createSocket(h, p));
                }
                @Override public Socket createSocket(InetAddress a, int p, InetAddress la, int lp) throws IOException {
                    return enableTls(base.createSocket(a, p, la, lp));
                }
            };
        } catch (Throwable t) {
            L.w("TLSv1.2 工厂初始化失败，将退回系统默认: " + t.getMessage());
        }
        return tls12Factory;
    }

    private static Socket enableTls(Socket s) {
        if (s instanceof SSLSocket) {
            try {
                ((SSLSocket) s).setEnabledProtocols(new String[]{"TLSv1.2", "TLSv1.1", "TLSv1"});
            } catch (Throwable ignore) { }
        }
        return s;
    }
}
