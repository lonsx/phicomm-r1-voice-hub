package com.r1.hub.http;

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

    /** 绑定当前请求线程的 Origin 与 Keep-Alive 上下文，请在 finally 中调用 clearContext() */
    public static void setContext(String origin, Boolean keepAlive) {
        REQ_ORIGIN.set(NetAcl.corsAllowOrigin(origin));
        REQ_KEEP_ALIVE.set(keepAlive);
    }

    public static void clearContext() {
        REQ_ORIGIN.remove();
        REQ_KEEP_ALIVE.remove();
    }

    public static void preflight(OutputStream out, String origin, boolean keepAlive) throws IOException {
        String allow = NetAcl.corsAllowOrigin(origin);
        StringBuilder sb = new StringBuilder(256);
        sb.append("HTTP/1.1 204 No Content\r\n");
        sb.append("Server: ").append(SERVER).append("\r\n");
        sb.append("Date: ").append(httpDate()).append("\r\n");
        if (allow != null) {
            sb.append("Access-Control-Allow-Origin: ").append(allow).append("\r\n");
            sb.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n");
            sb.append("Access-Control-Allow-Headers: Content-Type, Authorization\r\n");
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
        String body = "<!doctype html><meta charset=utf-8><title>404</title>"
                + "<body style=\"font:14px system-ui;padding:40px;color:#888\">"
                + "<h1>404</h1><p>没有这个资源。控制台入口是 <a href=\"/\">/</a></p>";
        text(out, 404, body, keepAlive);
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
        boolean ka = kaOverride != null ? (kaOverride.booleanValue() && keepAlive) : keepAlive;
        // 若显式由 setContext 指定了 true，则允许 keep-alive 覆写字面量 false（仅限已声明 Content-Length 或 304）
        if (kaOverride != null && kaOverride.booleanValue() && (len >= 0 || code == 304)) {
            ka = true;
        }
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
