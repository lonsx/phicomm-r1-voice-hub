package com.r1.app;

import android.util.Log;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 局域网音箱扫描。
 * 判据：8080 端口可连（R1 Hub / 老汪 device 的 WebServer 端口，
 *   注意 EchoService 本身不开任何端口，只暴露 AIDL）；
 * 同时探测 5555（ADB），二者任一开放即视为候选设备。
 */
public class DeviceScanner {

    private static final String TAG = "DeviceScanner";
    public static final int PORT_ECHO = 8080;
    public static final int PORT_ADB = 5555;

    public static class Found {
        public final String ip;
        public final boolean echo;
        public final boolean adb;
        public Found(String ip, boolean echo, boolean adb) {
            this.ip = ip; this.echo = echo; this.adb = adb;
        }
        public boolean usable() { return echo; }
    }

    public interface Callback {
        void onFound(Found f);
        void onProgress(int done, int total);
        void onDone(List<Found> all);
    }

    private final ExecutorService pool = Executors.newFixedThreadPool(48);
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    public void cancel() { cancelled.set(true); }

    public void shutdown() {
        cancelled.set(true);
        pool.shutdownNow();
    }

    /** 取本机在局域网中的站点本地 IPv4 */
    public static String localIpv4() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            String fallback = null;
            for (NetworkInterface ni : Collections.list(nis)) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName() == null ? "" : ni.getName().toLowerCase();
                for (java.net.InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    InetAddress a = ia.getAddress();
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) {
                        if (name.startsWith("wlan") || name.startsWith("eth")) {
                            return a.getHostAddress();
                        }
                        if (fallback == null && !name.startsWith("tun") && !name.startsWith("ppp")) {
                            fallback = a.getHostAddress();
                        }
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            Log.w(TAG, "取本机 IP 失败: " + e.getMessage());
        }
        return null;
    }

    /** 扫描本机所在 /24 网段的 1..254 */
    public void scan(Callback cb) {
        cancelled.set(false);
        String local = localIpv4();
        String base = "192.168.1";
        if (local != null) {
            int i = local.lastIndexOf('.');
            if (i > 0) base = local.substring(0, i);
        }
        Log.i(TAG, "开始扫描 " + base + ".0/24");

        final List<Found> results = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger done = new AtomicInteger(0);
        final int total = 254;

        for (int i = 1; i <= 254; i++) {
            final String ip = base + "." + i;
            pool.execute(() -> {
                if (cancelled.get()) return;
                boolean echo = probe(ip, PORT_ECHO, 400);
                boolean adb = probe(ip, PORT_ADB, 400);
                if (echo || adb) {
                    Found f = new Found(ip, echo, adb);
                    results.add(f);
                    cb.onFound(f);
                }
                int d = done.incrementAndGet();
                cb.onProgress(d, total);
                if (d >= total) {
                    List<Found> sorted = new ArrayList<>(results);
                    Collections.sort(sorted, (x, y) -> {
                        if (x.echo != y.echo) return x.echo ? -1 : 1;
                        return x.ip.compareTo(y.ip);
                    });
                    cb.onDone(sorted);
                }
            });
        }
    }

    private static boolean probe(String ip, int port, int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(ip, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            try { s.close(); } catch (Exception ignore) { }
        }
    }

    /** 单点探测，用于快速验证手填 IP */
    public static boolean quickCheck(String ip, int port) {
        return probe(ip, port, 1500);
    }
}
