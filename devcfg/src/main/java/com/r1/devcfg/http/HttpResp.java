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
