package com.r1.hub.http;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;

/**
 * 局域网/本机访问边界判断。
 * 允许：回环（127/8、::1）、RFC1918 私网（10/8、172.16/12、192.168/16）、
 * 链路本地（169.254/16、fe80::/10）、IPv6 ULA（fc00::/7）以及 IPv4 映射地址。
 */
public final class NetAcl {

    private NetAcl() { }

    public static boolean isLanOrLoopback(InetAddress addr) {
        if (addr == null) return false;
        if (addr.isLoopbackAddress() || addr.isLinkLocalAddress() || addr.isSiteLocalAddress()) {
            return true;
        }
        byte[] raw = addr.getAddress();
        if (raw == null) return false;
        if (addr instanceof Inet4Address && raw.length == 4) {
            return isPrivateOrLoopbackV4(raw[0] & 0xFF, raw[1] & 0xFF);
        }
        if (addr instanceof Inet6Address && raw.length == 16) {
            // IPv4-mapped IPv6: ::ffff:a.b.c.d
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) { mapped = false; break; }
            }
            if (mapped && (raw[10] & 0xFF) == 0xFF && (raw[11] & 0xFF) == 0xFF) {
                return isPrivateOrLoopbackV4(raw[12] & 0xFF, raw[13] & 0xFF);
            }
            // IPv6 ULA: fc00::/7
            int b0 = raw[0] & 0xFF;
            if ((b0 & 0xFE) == 0xFC) return true;
        }
        return false;
    }

    private static boolean isPrivateOrLoopbackV4(int a, int b) {
        if (a == 127) return true;                       // 127.0.0.0/8
        if (a == 10) return true;                        // 10.0.0.0/8
        if (a == 172 && b >= 16 && b <= 31) return true; // 172.16.0.0/12
        if (a == 192 && b == 168) return true;           // 192.168.0.0/16
        if (a == 169 && b == 254) return true;           // 169.254.0.0/16
        return false;
    }

    /** 检查 HTTP Origin 是否来自本机或局域网；空 Origin 视为非浏览器/同源直连放行 */
    public static boolean isAllowedOrigin(String origin) {
        if (origin == null) return true;
        String o = origin.trim();
        if (o.isEmpty() || "null".equalsIgnoreCase(o)) return true;
        String host;
        try {
            URI u = URI.create(o);
            String scheme = u.getScheme();
            if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
                return false;
            }
            host = u.getHost();
        } catch (Throwable t) {
            return false;
        }
        return isLanHostLiteral(host);
    }

    /** 纯字符串判断主机名是否为本机/RFC1918/IPv6私网/.local（不做 DNS 解析以免阻塞或重绑定） */
    public static boolean isLanHostLiteral(String host) {
        if (host == null || host.isEmpty()) return false;
        String h = host.toLowerCase(java.util.Locale.US);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        if ("localhost".equals(h) || h.endsWith(".local")) return true;
        if ("::1".equals(h)) return true;
        if (h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe8")
                || h.startsWith("fe9") || h.startsWith("fea") || h.startsWith("feb")) {
            return h.indexOf(':') >= 0;
        }
        if (h.startsWith("::ffff:")) {
            h = h.substring(7);
        }
        String[] parts = h.split("\\.");
        if (parts.length == 4) {
            try {
                int[] oct = new int[4];
                for (int i = 0; i < 4; i++) {
                    oct[i] = Integer.parseInt(parts[i]);
                    if (oct[i] < 0 || oct[i] > 255) return false;
                }
                return isPrivateOrLoopbackV4(oct[0], oct[1]);
            } catch (Throwable ignore) {
                return false;
            }
        }
        return false;
    }

    /** 是否应允许该 Origin 写入 CORS 响应头（需非空且为合法局域网/本机 Origin） */
    public static String corsAllowOrigin(String origin) {
        if (origin == null) return null;
        String o = origin.trim();
        if (o.isEmpty() || "null".equalsIgnoreCase(o)) return null;
        return isAllowedOrigin(o) ? o : null;
    }
}
