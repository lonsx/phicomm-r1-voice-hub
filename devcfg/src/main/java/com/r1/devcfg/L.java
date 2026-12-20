package com.r1.devcfg;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 极简日志（缓存 Log 反射句柄 + 异步队列批量落盘）。
 * 落盘位置：{@code /data/data/<pkg>/files/devcfg.log}，超过 512KB 自动轮转。
 */
public final class L {

    // ★ 日志文件名必须与 player 侧区分，否则两进程写同一个文件会互相截断
    private static final String TAG = "DeviceCfg";
    private static final String FILE = "devcfg.log";
    private static final long MAX_BYTES = 512 * 1024;
    private static final SimpleDateFormat TS =
            new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private static volatile File logFile;
    private static volatile File logDir;
    private static final Deque<String> ring = new ArrayDeque<String>(400);
    private static final int RING_MAX = 400;

    private static final LinkedBlockingQueue<String> WRITE_Q = new LinkedBlockingQueue<String>(512);
    private static volatile boolean writerStarted = false;

    private static final Method LOG_E;
    private static final Method LOG_W;
    private static final Method LOG_D;
    private static final Method LOG_I;

    static {
        Method e = null, w = null, d = null, i = null;
        try {
            Class<?> lc = Class.forName("android.util.Log");
            e = lc.getMethod("e", String.class, String.class);
            w = lc.getMethod("w", String.class, String.class);
            d = lc.getMethod("d", String.class, String.class);
            i = lc.getMethod("i", String.class, String.class);
        } catch (Throwable ignore) { }
        LOG_E = e;
        LOG_W = w;
        LOG_D = d;
        LOG_I = i;
    }

    private L() { }

    /** 必须在进程启动时调用一次；失败也不影响功能，只是没有文件日志 */
    public static synchronized void init(File filesDir) {
        try {
            if (filesDir == null) { logFile = null; logDir = null; return; }
            logDir = filesDir;
            logFile = new File(filesDir, FILE);
            rotateIfNeeded(logFile, filesDir);
            ensureWriterStarted();
        } catch (Throwable t) {
            logFile = null;
        }
    }

    private static void rotateIfNeeded(File f, File dir) {
        if (f == null || dir == null) return;
        if (f.length() > MAX_BYTES) {
            File old = new File(dir, FILE + ".1");
            if (old.exists()) old.delete();
            f.renameTo(old);
        }
    }

    private static void ensureWriterStarted() {
        if (writerStarted) return;
        writerStarted = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                List<String> batch = new ArrayList<String>(32);
                while (true) {
                    try {
                        String first = WRITE_Q.take();
                        batch.clear();
                        batch.add(first);
                        WRITE_Q.drainTo(batch, 31);
                        File f = logFile;
                        if (f == null) continue;
                        rotateIfNeeded(f, logDir);
                        Writer w = null;
                        try {
                            w = new OutputStreamWriter(new FileOutputStream(f, true), "UTF-8");
                            for (int i = 0; i < batch.size(); i++) {
                                w.write(batch.get(i));
                                w.write('\n');
                            }
                            w.flush();
                        } catch (Throwable ignore) {
                        } finally {
                            if (w != null) try { w.close(); } catch (Throwable ignore) { }
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Throwable ignore) { }
                }
            }
        }, "devcfg-log-writer");
        t.setDaemon(true);
        t.start();
    }

    public static void i(String msg) { write("I", msg, null); }
    public static void w(String msg) { write("W", msg, null); }
    public static void e(String msg) { write("E", msg, null); }
    public static void e(String msg, Throwable t) { write("E", msg, t); }

    private static void write(String level, String msg, Throwable t) {
        String suffix = t != null ? " | " + t.getClass().getSimpleName() + ": " + t.getMessage() : "";
        String line;
        synchronized (ring) {
            line = TS.format(new Date()) + " " + level + "/" + TAG + " " + msg + suffix;
            ring.addLast(line);
            if (ring.size() > RING_MAX) ring.pollFirst();
        }

        // 反射方法已在 static 块缓存，避免每行日志触发 Class.forName / getMethod
        Method m = "E".equals(level) ? LOG_E
                : ("W".equals(level) ? LOG_W : ("D".equals(level) ? LOG_D : LOG_I));
        if (m != null) {
            try { m.invoke(null, "R1DevCfg", msg + suffix); } catch (Throwable ignore) { }
        }

        if (logFile != null) {
            WRITE_Q.offer(line);
        }
    }

    /** 供 log.tail 使用：返回最近 n 行 */
    public static List<String> tail(int n) {
        synchronized (ring) {
            List<String> all = new ArrayList<String>(ring);
            int from = Math.max(0, all.size() - n);
            return new ArrayList<String>(all.subList(from, all.size()));
        }
    }
}
