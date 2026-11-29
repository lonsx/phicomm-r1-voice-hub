package com.r1.devcfg;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 极简日志。
 *
 * 为什么不用 android.util.Log：R1 上 logcat 缓冲很小，而且我们这套东西
 * 需要在没 adb 的情况下也能排障，所以自己落文件，走 {@code log.tail} op 取回。
 *
 * 落盘位置：{@code /data/data/<pkg>/files/devcfg.log}，超过 512KB 自动截半。
 */
public final class L {

    // ★ 日志文件名必须与 player 侧区分，否则两进程写同一个文件会互相截断
    private static final String TAG = "DeviceCfg";
    private static final String FILE = "devcfg.log";
    private static final long MAX_BYTES = 512 * 1024;
    private static final SimpleDateFormat TS =
            new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private static File logFile;
    private static final List<String> ring = new ArrayList<>();
    private static final int RING_MAX = 400;

    private L() { }

    /** 必须在进程启动时调用一次；失败也不影响功能，只是没有文件日志 */
    public static void init(File filesDir) {
        try {
            if (filesDir == null) { logFile = null; return; }
            logFile = new File(filesDir, FILE);
            if (logFile.length() > MAX_BYTES) {
                File old = new File(filesDir, FILE + ".1");
                if (old.exists()) old.delete();
                logFile.renameTo(old);
            }
        } catch (Throwable t) {
            logFile = null;
        }
    }

    public static void i(String msg) { write("I", msg, null); }
    public static void w(String msg) { write("W", msg, null); }
    public static void e(String msg) { write("E", msg, null); }
    public static void e(String msg, Throwable t) { write("E", msg, t); }

    private static synchronized void write(String level, String msg, Throwable t) {
        String line = TS.format(new Date()) + " " + level + "/" + TAG + " " + msg;
        if (t != null) {
            line += " | " + t.getClass().getSimpleName() + ": " + t.getMessage();
        }
        ring.add(line);
        if (ring.size() > RING_MAX) ring.remove(0);

        /* ★ 同时写 logcat。
         *   原先只落文件（设计初衷是"没 adb 也能排障"），但实测调试时
         *   用 logcat 过滤最快 —— 没有它就只能靠 log.tail 一次次拉，
         *   而且看不到"某线程还没返回"这种时间线信息。
         *   反射调用 android.util.Log 而不是直接 import：devcfg 桌面测试
         *   跑在纯 JVM 上，没有 android.jar 的实现在 classpath 里。 */
        try {
            Class<?> lc = Class.forName("android.util.Log");
            java.lang.reflect.Method m;
            if ("E".equals(level)) m = lc.getMethod("e", String.class, String.class);
            else if ("W".equals(level)) m = lc.getMethod("w", String.class, String.class);
            else if ("D".equals(level)) m = lc.getMethod("d", String.class, String.class);
            else m = lc.getMethod("i", String.class, String.class);
            m.invoke(null, "R1DevCfg", msg + (t != null
                    ? " | " + t.getClass().getSimpleName() + ": " + t.getMessage() : ""));
        } catch (Throwable ignore) { }

        if (logFile == null) return;
        Writer w = null;
        try {
            w = new OutputStreamWriter(new FileOutputStream(logFile, true), "UTF-8");
            w.write(line);
            w.write('\n');
        } catch (Throwable ignore) {
        } finally {
            if (w != null) try { w.close(); } catch (Throwable ignore) { }
        }
    }

    /** 供 log.tail 使用：返回最近 n 行 */
    public static synchronized List<String> tail(int n) {
        int from = Math.max(0, ring.size() - n);
        return new ArrayList<>(ring.subList(from, ring.size()));
    }
}
