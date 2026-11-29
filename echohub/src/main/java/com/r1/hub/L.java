package com.r1.hub;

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
 * 落盘位置：{@code /data/data/<pkg>/files/hub.log}，超过 512KB 自动截半。
 */
public final class L {

    private static final String TAG = "EchoHub";
    private static final long MAX_BYTES = 512 * 1024;
    private static final SimpleDateFormat TS =
            new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private static File logFile;
    private static final List<String> ring = new ArrayList<>();
    private static final int RING_MAX = 400;
    private static int writeSeq = 0;

    private L() { }

    /** 必须在进程启动时调用一次；失败也不影响功能，只是没有文件日志 */
    public static void init(File filesDir) {
        try {
            logFile = new File(filesDir, "hub.log");
            rotateIfNeeded();
        } catch (Throwable t) {
            logFile = null;
        }
    }

    private static void rotateIfNeeded() {
        try {
            if (logFile == null || !logFile.exists() || logFile.length() <= MAX_BYTES) return;
            File old = new File(logFile.getParentFile(), "hub.log.1");
            if (old.exists()) old.delete();
            logFile.renameTo(old);
        } catch (Throwable ignore) { }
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

        if (logFile == null) return;
        if ((++writeSeq & 0xFF) == 0) rotateIfNeeded();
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
