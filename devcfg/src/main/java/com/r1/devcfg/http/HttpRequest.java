// ★ 本文件是 echohub/src/main/java/com/r1/hub/http/ 的同源副本。
//   为什么不抽成公共模块：两个 dex 属于两个独立 APK、两个独立进程，
//   复制一份可以保证任何一侧改动都不会影响另一侧的已上线产物。
//   改这里时请同步改 echohub 的同名文件（两者只有 package 行不同）。
package com.r1.devcfg.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * 单条 HTTP 请求的解析结果。
 *
 * 内嵌服务器只处理 GET（外加 WS 升级），所以解析器刻意做窄：
 * 不处理 chunked 请求体、不处理 multipart、不处理 HTTP/2 前言。
 * 窄的好处是代码量小、行为可预测 —— 目标设备是 Android 5.1，出问题最难查。
 */
public final class HttpRequest {

    public String method = "";
    public String path = "/";
    public String query = "";
    public String version = "HTTP/1.1";
    public final Map<String, String> headers = new HashMap<String, String>();

    public static HttpRequest parse(InputStream in) throws IOException {
        String line = readLine(in);
        if (line == null || line.isEmpty()) return null;

        HttpRequest r = new HttpRequest();
        int sp1 = line.indexOf(' ');
        int sp2 = line.lastIndexOf(' ');
        if (sp1 <= 0 || sp2 <= sp1) throw new IOException("请求行非法: " + line);

        r.method = line.substring(0, sp1);
        String target = line.substring(sp1 + 1, sp2);
        r.version = line.substring(sp2 + 1).trim();

        int q = target.indexOf('?');
        if (q >= 0) {
            r.path = urlDecode(target.substring(0, q));
            r.query = target.substring(q + 1);
        } else {
            r.path = urlDecode(target);
        }

        // 头部：逐行读到空行为止
        while (true) {
            String h = readLine(in);
            if (h == null) throw new IOException("头部不完整");
            if (h.isEmpty()) break;
            int c = h.indexOf(':');
            if (c > 0) {
                String k = h.substring(0, c).trim().toLowerCase();
                String v = h.substring(c + 1).trim();
                r.headers.put(k, v);
            }
        }
        return r;
    }

    public String header(String name) {
        return headers.get(name.toLowerCase());
    }

    /** Content-Length；没有或非法时返回 0 */
    public int contentLength() {
        String v = header("content-length");
        if (v == null) return 0;
        try {
            int n = Integer.parseInt(v.trim());
            // 上限 64KB：device 侧只收小 JSON，超大 body 返回 -1 供服务端回 413
            return (n < 0 || n > 65536) ? -1 : n;
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 读请求体。必须在 parse() 之后、且只调一次。
     * 只处理 Content-Length；chunked 不支持（客户端是自家 player，可控）。
     */
    public String readBody(InputStream in) throws IOException {
        int n = contentLength();
        if (n <= 0) return "";
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) break;
            off += r;
        }
        return new String(buf, 0, off, "UTF-8");
    }

    public boolean isWebSocketUpgrade() {
        String up = header("upgrade");
        return "websocket".equalsIgnoreCase(up);
    }

    public boolean keepAlive() {
        String c = header("connection");
        if (c == null) return "HTTP/1.1".equals(version);
        c = c.toLowerCase();
        if (c.indexOf("close") >= 0) return false;
        return true;
    }

    /** 取 query 里的某个参数，未编码处理以便读中文 */
    public String param(String key) {
        if (query == null || query.isEmpty()) return null;
        String[] parts = query.split("&");
        for (String p : parts) {
            int e = p.indexOf('=');
            if (e < 0) {
                if (urlDecode(p).equals(key)) return "";
            } else if (urlDecode(p.substring(0, e)).equals(key)) {
                return urlDecode(p.substring(e + 1));
            }
        }
        return null;
    }

    // ---------------- 内部工具 ----------------

    /**
     * 逐字节读到 \n，去掉尾部 \r。
     * 不用 BufferedReader：它会预读缓冲，把后续的 WS 帧数据一起吞掉。
     * 这是手写 WS 服务器最常见的坑，必须自己控制读取粒度。
     */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
            if (buf.size() > 8192) throw new IOException("请求行过长");
        }
        if (!any) return null;
        return new String(buf.toByteArray(), "UTF-8");
    }

    public static String urlDecode(String s) {
        if (s == null) return null;
        if (s.indexOf('%') < 0 && s.indexOf('+') < 0) return s;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '+') {
                    out.write(' ');
                } else if (c == '%' && i + 2 < s.length()) {
                    out.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                    i += 2;
                } else {
                    // 非 ASCII 字符直接按 UTF-8 写回
                    byte[] bs = String.valueOf(c).getBytes("UTF-8");
                    out.write(bs, 0, bs.length);
                }
            }
            return new String(out.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }
}
