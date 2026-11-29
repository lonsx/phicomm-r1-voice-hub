package com.r1.app;

import android.content.Context;
import android.content.SharedPreferences;

/** 本地配置存储：音箱 IP 记忆、端口、上次连接时间等 */
public class Prefs {

    private static final String FILE = "r1_prefs";
    private static final String K_IP = "last_ip";
    private static final String K_PORT = "last_port";
    private static final String K_AUTO = "auto_reconnect";
    private static final String K_KNOWN = "known_hosts";

    private final SharedPreferences sp;

    public Prefs(Context c) {
        sp = c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** 上次成功连接的 IP，空表示从未连接 */
    public String lastIp() {
        return sp.getString(K_IP, "");
    }

    public int lastPort() {
        return sp.getInt(K_PORT, 8080);
    }

    public boolean autoReconnect() {
        return sp.getBoolean(K_AUTO, true);
    }

    public void setAutoReconnect(boolean on) {
        sp.edit().putBoolean(K_AUTO, on).apply();
    }

    /** 记住一次成功连接 */
    public void remember(String ip, int port) {
        sp.edit()
                .putString(K_IP, ip)
                .putInt(K_PORT, port)
                .putLong("last_ok_at", System.currentTimeMillis())
                .apply();
        addKnown(ip);
    }

    public long lastOkAt() {
        return sp.getLong("last_ok_at", 0);
    }

    /** 历史连接过的地址，用逗号分隔，最多 8 个 */
    public void addKnown(String ip) {
        String cur = sp.getString(K_KNOWN, "");
        StringBuilder sb = new StringBuilder(ip);
        int n = 1;
        if (!cur.isEmpty()) {
            for (String s : cur.split(",")) {
                if (s.isEmpty() || s.equals(ip)) continue;
                if (n >= 8) break;
                sb.append(',').append(s);
                n++;
            }
        }
        sp.edit().putString(K_KNOWN, sb.toString()).apply();
    }

    public String[] knownHosts() {
        String cur = sp.getString(K_KNOWN, "");
        if (cur.isEmpty()) return new String[0];
        return cur.split(",");
    }

    public void forget() {
        sp.edit().remove(K_IP).apply();
    }
}
