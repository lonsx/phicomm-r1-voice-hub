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

    private HttpResp() { }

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
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Connection: ").append(keepAlive ? "keep-alive" : "close").append("\r\n");
        sb.append("\r\n");
        out.write(sb.toString().getBytes("UTF-8"));
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 304: return "Not Modified";
            case 400: return "Bad Request";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 500: return "Internal Server Error";
            default: return "Status";
        }
    }

    private static String httpDate() {
        SimpleDateFormat f = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        f.setTimeZone(java.util.TimeZone.getTimeZone("GMT"));
        return f.format(new Date());
    }

    private static String escape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
