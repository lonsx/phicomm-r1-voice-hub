// ★ 本文件是 echohub/src/main/java/com/r1/hub/http/ 的同源副本。
//   为什么不抽成公共模块：两个 dex 属于两个独立 APK、两个独立进程，
//   复制一份可以保证任何一侧改动都不会影响另一侧的已上线产物。
//   改这里时请同步改 echohub 的同名文件（两者只有 package 行不同）。
package com.r1.devcfg.http;

import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * HTTP 响应写出工具。只支持最基本的几种形态：
 * 200 文本 / 200 二进制 / 304 / 404 / 500。
 */
public final class HttpResp {

    private static final String SERVER = "R1Hub/1.0";
    private static final ThreadLocal<String> REQ_ORIGIN = new ThreadLocal<String>();
    private static final ThreadLocal<Boolean> REQ_KEEP_ALIVE = new ThreadLocal<Boolean>();
    private static final Object DATE_LOCK = new Object();
    private static final SimpleDateFormat HTTP_DATE_FMT;
    private static long lastDateSec = -1L;
    private static String lastDateStr = "";

    static {
        HTTP_DATE_FMT = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        HTTP_DATE_FMT.setTimeZone(java.util.TimeZone.getTimeZone("GMT"));
    }

    private HttpResp() { }

    public static void setContext(String origin, Boolean keepAlive) {
        REQ_ORIGIN.set(corsAllowOrigin(origin));
        REQ_KEEP_ALIVE.set(keepAlive);
    }

    public static void clearContext() {
        REQ_ORIGIN.remove();
        REQ_KEEP_ALIVE.remove();
    }

    public static boolean isAllowedOrigin(String origin) {
        if (origin == null) return true;
        String o = origin.trim();
        if (o.isEmpty() || "null".equalsIgnoreCase(o)) return true;
        try {
            java.net.URI u = java.net.URI.create(o);
            String scheme = u.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                return false;
            }
            String h = u.getHost();
            if (h == null || h.isEmpty()) return false;
            h = h.toLowerCase(Locale.US);
            if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
            if ("localhost".equals(h) || "::1".equals(h) || h.endsWith(".local")) return true;
            if (h.startsWith("::ffff:")) h = h.substring(7);
            String[] p = h.split("\\.");
            if (p.length == 4) {
                int a = Integer.parseInt(p[0]);
                int b = Integer.parseInt(p[1]);
                int c = Integer.parseInt(p[2]);
                int d = Integer.parseInt(p[3]);
                if (a < 0 || a > 255 || b < 0 || b > 255 || c < 0 || c > 255 || d < 0 || d > 255) return false;
                return a == 127 || a == 10 || (a == 172 && b >= 16 && b <= 31)
                        || (a == 192 && b == 168) || (a == 169 && b == 254);
            }
            return (h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe8")
                    || h.startsWith("fe9") || h.startsWith("fea") || h.startsWith("feb")) && h.indexOf(':') >= 0;
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static String corsAllowOrigin(String origin) {
        if (origin == null) return null;
        String o = origin.trim();
        if (o.isEmpty() || "null".equalsIgnoreCase(o)) return null;
        return isAllowedOrigin(o) ? o : null;
    }

    public static void preflight(OutputStream out, String origin, boolean keepAlive) throws IOException {
        String allow = corsAllowOrigin(origin);
        StringBuilder sb = new StringBuilder(256);
        sb.append("HTTP/1.1 204 No Content\r\n");
        sb.append("Server: ").append(SERVER).append("\r\n");
        sb.append("Date: ").append(httpDate()).append("\r\n");
        if (allow != null) {
            sb.append("Access-Control-Allow-Origin: ").append(allow).append("\r\n");
            sb.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n");
            sb.append("Access-Control-Allow-Headers: Content-Type\r\n");
        }
        sb.append("Vary: Origin\r\n");
        sb.append("Connection: ").append(keepAlive ? "keep-alive" : "close").append("\r\n\r\n");
        out.write(sb.toString().getBytes("UTF-8"));
        out.flush();
    }

    public static void text(OutputStream out, int code, String body, boolean keepAlive)
            throws IOException {
        byte[] b = body == null ? new byte[0] : body.getBytes("UTF-8");
        head(out, code, "text/html; charset=utf-8", b.length, keepAlive, null);
        out.write(b);
        out.flush();
    }

    public static void json(OutputStream out, int code, String body, boolean keepAlive)
            throws IOException {
        byte[] b = body == null ? new byte[0] : body.getBytes("UTF-8");
        head(out, code, "application/json; charset=utf-8", b.length, keepAlive, null);
        out.write(b);
        out.flush();
    }

    public static void bytes(OutputStream out, String contentType, byte[] body,
                             String etag, boolean keepAlive) throws IOException {
        head(out, 200, contentType, body.length, keepAlive, etag);
        out.write(body);
        out.flush();
    }

    public static void notModified(OutputStream out, String etag, boolean keepAlive)
            throws IOException {
        head(out, 304, null, -1, keepAlive, etag);
        out.flush();
    }

    public static void notFound(OutputStream out, boolean keepAlive) throws IOException {
        // ★ 这里回 JSON 不回 HTML：调用方全是 player 或桌面测试脚本，
        //   拿到 HTML 只能当解析失败（踩过：测试里 404 直接把 JSON 解析器炸了）。
        json(out, 404, "{\"ok\":false,\"err\":\"E_NOT_FOUND\",\"msg\":\"no such endpoint\"}",
                keepAlive);
    }

    public static void error(OutputStream out, int code, String msg, boolean keepAlive)
            throws IOException {
        String body = "<!doctype html><meta charset=utf-8><title>" + code + "</title>"
                + "<body style=\"font:14px system-ui;padding:40px;color:#888\">"
                + "<h1>" + code + "</h1><p>" + escape(msg) + "</p>";
        text(out, code, body, keepAlive);
    }

    private static void head(OutputStream out, int code, String contentType,
                             long len, boolean keepAlive, String etag) throws IOException {
        Boolean kaOverride = REQ_KEEP_ALIVE.get();
        boolean ka = kaOverride != null ? (kaOverride.booleanValue() && (len >= 0 || code == 304)) : keepAlive;
        String allowOrigin = REQ_ORIGIN.get();
        StringBuilder sb = new StringBuilder(256);
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n");
        sb.append("Server: ").append(SERVER).append("\r\n");
        sb.append("Date: ").append(httpDate()).append("\r\n");
        if (contentType != null) {
            sb.append("Content-Type: ").append(contentType).append("\r\n");
        }
        if (len >= 0) sb.append("Content-Length: ").append(len).append("\r\n");
        if (etag != null) sb.append("ETag: \"").append(etag).append("\"\r\n");
        // 控制台页面不缓存；静态资源靠 ETag 走 304
        sb.append("Cache-Control: ").append(etag == null ? "no-store" : "max-age=0, must-revalidate")
                .append("\r\n");
        if (allowOrigin != null) {
            sb.append("Access-Control-Allow-Origin: ").append(allowOrigin).append("\r\n");
        }
        sb.append("Vary: Origin\r\n");
        sb.append("Connection: ").append(ka ? "keep-alive" : "close").append("\r\n");
        sb.append("\r\n");
        out.write(sb.toString().getBytes("UTF-8"));
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 204: return "No Content";
            case 304: return "Not Modified";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 413: return "Payload Too Large";
            case 500: return "Internal Server Error";
            case 503: return "Service Unavailable";
            default: return "Status";
        }
    }

    private static String httpDate() {
        long sec = System.currentTimeMillis() / 1000L;
        synchronized (DATE_LOCK) {
            if (sec != lastDateSec) {
                lastDateStr = HTTP_DATE_FMT.format(new Date(sec * 1000L));
                lastDateSec = sec;
            }
            return lastDateStr;
        }
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
