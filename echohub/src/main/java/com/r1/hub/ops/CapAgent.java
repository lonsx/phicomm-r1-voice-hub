package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.http.HubServer;
import com.r1.hub.ref.Ref;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * 屏幕与运维：截屏、触控、shell、日志。
 *
 * 设计要点：
 *   1. **全走 Runtime.exec**，不用原厂的 handleScreencap —— 那条路绑在
 *      小飞的 HttpdServer 上，我们的 Hub 是另一个进程入口，复用不了。
 *   2. 截屏用 {@code screencap -p} 输出 PNG，再用 {@code -j} 不可用时的
 *      降级方案：直接推 PNG 字节（浏览器 img 标签原生支持，不需要转 JPEG）。
 *      这样省掉一次解码/编码，老设备上快得多。
 *   3. 帧头加 4 字节 seq，前端据此丢弃过期帧。
 *
 * 实测约束（Android 5.1）：
 *   - screencap 单次约 120~250ms，所以上限 ~5fps；默认 3fps
 *   - 连续抓不释放会 OOM，所以用固定缓冲 + 单线程循环
 */
public final class CapAgent {

    private static final String SH = "/system/bin/sh";
    private static final int MAX_FRAME = 4 * 1024 * 1024;
    private static final int DEFAULT_FPS = 15;
    private static final int MAX_FPS = 15;

    private static volatile boolean streaming = false;
    private static volatile int fps = DEFAULT_FPS;
    private static volatile boolean surfaceShotFailed = false;
    private static volatile int[] cachedSize = null;
    private static Thread streamThread;
    private static HubServer server;
    private static int seq = 0;

    private CapAgent() { }

    public static void setServer(HubServer s) { server = s; }

    // ---------------- 截屏（优先内存截图/RAW直传JPEG，支撑15fps） ----------------

    /** 路径 1（最快）：player 以 system(1000) 身份直接调 SurfaceControl.screenshot */
    private static volatile java.lang.reflect.Method cachedShotMethod = null;
    private static volatile java.lang.reflect.Method cachedCompressMethod = null;
    private static volatile java.lang.reflect.Method cachedRecycleMethod = null;
    private static volatile Object cachedJpegFormat = null;

    private static byte[] grabViaSurfaceControl(int w, int h, int quality, int seqHeader) {
        if (surfaceShotFailed) return null;
        try {
            java.lang.reflect.Method m = cachedShotMethod;
            if (m == null) {
                Class<?> sc = Class.forName("android.view.SurfaceControl");
                m = sc.getMethod("screenshot", int.class, int.class);
                cachedShotMethod = m;
            }
            Object bmp = m.invoke(null, Integer.valueOf(w), Integer.valueOf(h));
            if (bmp == null) {
                surfaceShotFailed = true;
                return null;
            }
            return compressBitmapJpeg(bmp, quality, seqHeader);
        } catch (Throwable t) {
            surfaceShotFailed = true;
            L.w("SurfaceControl.screenshot 不可用，降级 raw screencap: " + t.getMessage());
            return null;
        }
    }

    /** 抓一帧（单帧截图默认原分辨率），返回 JPEG/PNG 字节；失败返回 null */
    public static byte[] grab() {
        return grabSized(720, 480, 68, -1);
    }

    /** 推流专用紧凑帧（480x320 Q55，直接带 4 字节 seq 头，零二次拷贝） */
    private static byte[] grabStreamFrame(int s) {
        byte[] fast = grabViaSurfaceControl(480, 320, 55, s);
        if (fast != null) return fast;
        byte[] raw = grabViaRawScreencap(55, s);
        if (raw != null) return raw;
        byte[] png = grabViaPngTmp();
        return png == null ? null : withSeq(s, png);
    }

    private static byte[] grabSized(int targetW, int targetH, int quality, int seqHeader) {
        byte[] fast = grabViaSurfaceControl(targetW, targetH, quality, seqHeader);
        if (fast != null) return fast;
        byte[] raw = grabViaRawScreencap(quality, seqHeader);
        if (raw != null) return raw;
        byte[] png = grabViaPngTmp();
        return (png != null && seqHeader >= 0) ? withSeq(seqHeader, png) : png;
    }

    /** 路径 2（较快，省掉 -p PNG 编码与写临时文件）：/system/bin/screencap 输出 raw RGBA → Bitmap → JPEG */
    private static byte[] grabViaRawScreencap(int quality, int seqHeader) {
        Process p = null;
        Thread killer = null;
        InputStream in = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"/system/bin/screencap"});
            final Process fp = p;
            killer = new Thread(new Runnable() {
                @Override
                public void run() {
                    sleep(5000L);
                    try { fp.destroy(); } catch (Throwable ignore) { }
                }
            }, "cap-raw-killer");
            killer.setDaemon(true);
            killer.start();
            in = p.getInputStream();
            byte[] hdr = readExact(in, 12);
            if (hdr == null) return null;
            int w = leInt(hdr, 0);
            int h = leInt(hdr, 4);
            if (w <= 0 || h <= 0 || w > 2560 || h > 2560) return null;
            byte[] rgba = readExact(in, w * h * 4);
            drain(p.getErrorStream());
            p.waitFor();
            if (rgba == null) return null;

            Class<?> bmpCls = Class.forName("android.graphics.Bitmap");
            Class<?> cfgCls = Class.forName("android.graphics.Bitmap$Config");
            Object argb = cfgCls.getField("ARGB_8888").get(null);
            Object bmp = bmpCls.getMethod("createBitmap", int.class, int.class, cfgCls)
                    .invoke(null, Integer.valueOf(w), Integer.valueOf(h), argb);
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(rgba);
            bmpCls.getMethod("copyPixelsFromBuffer", java.nio.Buffer.class).invoke(bmp, buf);
            return compressBitmapJpeg(bmp, quality, seqHeader);
        } catch (Throwable t) {
            return null;
        } finally {
            if (killer != null) killer.interrupt();
            if (in != null) try { in.close(); } catch (Throwable ignore) { }
            if (p != null) {
                try { p.getErrorStream().close(); } catch (Throwable ignore) { }
                try { p.getOutputStream().close(); } catch (Throwable ignore) { }
                try { p.destroy(); } catch (Throwable ignore) { }
            }
        }
    }

    private static byte[] compressBitmapJpeg(Object bmp, int quality, int seqHeader) throws Exception {
        try {
            java.lang.reflect.Method cm = cachedCompressMethod;
            Object jpeg = cachedJpegFormat;
            if (cm == null || jpeg == null) {
                Class<?> bmpCls = bmp.getClass();
                Class<?> fmtCls = Class.forName("android.graphics.Bitmap$CompressFormat");
                jpeg = fmtCls.getField("JPEG").get(null);
                cm = bmpCls.getMethod("compress", fmtCls, int.class, OutputStream.class);
                cachedJpegFormat = jpeg;
                cachedCompressMethod = cm;
                cachedRecycleMethod = bmpCls.getMethod("recycle");
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream(32768);
            if (seqHeader >= 0) {
                bos.write((seqHeader >> 24) & 0xFF);
                bos.write((seqHeader >> 16) & 0xFF);
                bos.write((seqHeader >> 8) & 0xFF);
                bos.write(seqHeader & 0xFF);
            }
            cm.invoke(bmp, jpeg, Integer.valueOf(quality), bos);
            return bos.toByteArray();
        } finally {
            try {
                java.lang.reflect.Method rm = cachedRecycleMethod;
                if (rm != null) rm.invoke(bmp);
                else bmp.getClass().getMethod("recycle").invoke(bmp);
            } catch (Throwable ignore) { }
        }
    }

    private static byte[] readExact(InputStream in, int len) throws java.io.IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) return null;
            off += n;
        }
        return buf;
    }

    private static int leInt(byte[] b, int off) {
        return (b[off] & 0xFF)
                | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16)
                | ((b[off + 3] & 0xFF) << 24);
    }

    /** 路径 3（兜底）：screencap -p 临时文件 */
    private static byte[] grabViaPngTmp() {
        File tmp = null;
        try {
            tmp = File.createTempFile("cap", ".png", tmpDir());
            String cmd = "/system/bin/screencap -p " + tmp.getAbsolutePath();
            int code = exec(cmd, null, 4000);
            if (code != 0 || !tmp.exists() || tmp.length() == 0) {
                L.w("screencap 失败 code=" + code);
                return null;
            }
            long len = tmp.length();
            if (len > MAX_FRAME) {
                L.w("帧过大: " + len);
                return null;
            }
            byte[] data = new byte[(int) len];
            InputStream in = null;
            try {
                in = new FileInputStream(tmp);
                int off = 0;
                while (off < data.length) {
                    int r = in.read(data, off, data.length - off);
                    if (r < 0) break;
                    off += r;
                }
            } finally {
                if (in != null) try { in.close(); } catch (Throwable ignore) { }
            }
            return data;
        } catch (Throwable t) {
            L.w("抓帧异常: " + t.getMessage());
            return null;
        } finally {
            if (tmp != null) try { tmp.delete(); } catch (Throwable ignore) { }
        }
    }

    /** 帧 = 4 字节 seq + PNG */
    private static byte[] withSeq(int s, byte[] png) {
        byte[] out = new byte[png.length + 4];
        out[0] = (byte) ((s >> 24) & 0xFF);
        out[1] = (byte) ((s >> 16) & 0xFF);
        out[2] = (byte) ((s >> 8) & 0xFF);
        out[3] = (byte) (s & 0xFF);
        System.arraycopy(png, 0, out, 4, png.length);
        return out;
    }

    public static synchronized boolean startStream(int requestedFps) {
        if (streaming) {
            fps = clampFps(requestedFps);
            return true;
        }
        if (server == null) {
            L.w("未绑定 HubServer，无法推流");
            return false;
        }
        fps = clampFps(requestedFps);
        streaming = true;

        streamThread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "hub-screen");
        streamThread.setDaemon(true);
        streamThread.start();
        L.i("屏幕推流开始 " + fps + "fps");
        return true;
    }

    public static synchronized void stopStream() {
        if (!streaming) return;
        streaming = false;
        L.i("屏幕推流停止");
        if (server != null) {
            JSONObject ev = J.obj();
            J.put(ev, "event", "screen");
            JSONObject d = J.obj();
            J.put(d, "playing", false);
            J.put(ev, "data", d);
            server.broadcast(ev);
        }
    }

    public static boolean isStreaming() { return streaming; }

    private static void loop() {
        int idleTicks = 0;
        while (streaming) {
            long t0 = System.currentTimeMillis();
            // 没客户端订阅屏幕流就不抓；连续 15 秒无屏幕订阅者则自动停流回收线程
            if (server == null || server.screenSubscriberCount() == 0) {
                idleTicks++;
                if (idleTicks >= 30) {
                    L.i("屏幕推流连续 15s 无客户端，自动停止");
                    stopStream();
                    break;
                }
                sleep(500);
                continue;
            }
            idleTicks = 0;
            int nextSeq = ++seq;
            byte[] frame = grabStreamFrame(nextSeq);
            if (frame != null && streaming) {
                server.broadcastBinary(frame);
            }
            long cost = System.currentTimeMillis() - t0;
            long interval = 1000 / Math.max(1, fps);
            long wait = interval - cost;
            if (wait > 0) sleep(wait);
        }
    }

    private static int clampFps(int v) {
        if (v <= 0) return DEFAULT_FPS;
        if (v > MAX_FPS) return MAX_FPS;
        return v;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignore) {
        }
    }

    // ---------------- 触控 ----------------

    /** 屏幕尺寸，用于归一化坐标换算（缓存结果，避免每次点击 fork wm size） */
    private static int[] screenSize() {
        int[] c = cachedSize;
        if (c != null) return c;
        int w = 0;
        int h = 0;
        try {
            String out = execCapture("/system/bin/wm size", 3000);
            int p = out.indexOf(':');
            if (p >= 0) {
                String s = out.substring(p + 1).trim();
                int x = s.indexOf('x');
                if (x > 0) {
                    w = Integer.parseInt(s.substring(0, x).trim());
                    h = Integer.parseInt(s.substring(x + 1).trim().split("\\s")[0]);
                }
            }
        } catch (Throwable t) {
            L.w("wm size 解析失败: " + t.getMessage());
        }
        if (w <= 0 || h <= 0) {
            w = 720;
            h = 480;
        }
        int[] res = new int[]{w, h};
        cachedSize = res;
        return res;
    }

    /** 进程内 InputManager 直接注入触摸事件（system 进程 < 2ms，不阻塞 fork JVM） */
    private static volatile boolean directInputDisabled = false;

    private static boolean injectEvent(Object ev) {
        if (directInputDisabled || ev == null) return false;
        try {
            Class<?> imCls = Class.forName("android.hardware.input.InputManager");
            Object im = imCls.getMethod("getInstance").invoke(null);
            Class<?> ieCls = Class.forName("android.view.InputEvent");
            Object ok = imCls.getMethod("injectInputEvent", ieCls, int.class)
                    .invoke(im, ev, Integer.valueOf(0));
            return !(ok instanceof Boolean) || ((Boolean) ok).booleanValue();
        } catch (Throwable t) {
            directInputDisabled = true;
            L.w("InputManager 注入不可用，回退 input 命令: " + t.getMessage());
            return false;
        }
    }

    private static long uptimeMs() {
        try {
            Class<?> sc = Class.forName("android.os.SystemClock");
            Object r = sc.getMethod("uptimeMillis").invoke(null);
            if (r instanceof Number) return ((Number) r).longValue();
        } catch (Throwable ignore) { }
        return System.currentTimeMillis();
    }

    private static boolean injectMotion(long downTime, long eventTime, int action, float x, float y) {
        if (directInputDisabled) return false;
        Object ev = null;
        try {
            Class<?> meCls = Class.forName("android.view.MotionEvent");
            ev = meCls.getMethod("obtain", long.class, long.class, int.class, float.class, float.class, int.class)
                    .invoke(null, Long.valueOf(downTime), Long.valueOf(eventTime),
                            Integer.valueOf(action), Float.valueOf(x), Float.valueOf(y), Integer.valueOf(0));
            if (ev != null) {
                meCls.getMethod("setSource", int.class).invoke(ev, Integer.valueOf(4098)); // SOURCE_TOUCHSCREEN
                return injectEvent(ev);
            }
            return false;
        } catch (Throwable t) {
            directInputDisabled = true;
            return false;
        } finally {
            if (ev != null) {
                try { ev.getClass().getMethod("recycle").invoke(ev); } catch (Throwable ignore) { }
            }
        }
    }

    private static boolean injectKeyDirect(int code) {
        if (directInputDisabled) return false;
        try {
            Class<?> keCls = Class.forName("android.view.KeyEvent");
            long now = uptimeMs();
            java.lang.reflect.Constructor<?> ctor = keCls.getConstructor(
                    long.class, long.class, int.class, int.class, int.class,
                    int.class, int.class, int.class, int.class, int.class);
            Object down = ctor.newInstance(Long.valueOf(now), Long.valueOf(now), Integer.valueOf(0),
                    Integer.valueOf(code), Integer.valueOf(0), Integer.valueOf(0),
                    Integer.valueOf(-1), Integer.valueOf(0), Integer.valueOf(0), Integer.valueOf(257));
            Object up = ctor.newInstance(Long.valueOf(now), Long.valueOf(now + 12), Integer.valueOf(1),
                    Integer.valueOf(code), Integer.valueOf(0), Integer.valueOf(0),
                    Integer.valueOf(-1), Integer.valueOf(0), Integer.valueOf(0), Integer.valueOf(257));
            return injectEvent(down) && injectEvent(up);
        } catch (Throwable t) {
            directInputDisabled = true;
            return false;
        }
    }

    /** tap：接受归一化坐标 0~1（>1.5 时兼容像素坐标） */
    public static boolean tap(float nx, float ny) {
        int[] s = screenSize();
        int x = Math.round(nx > 1.5f ? nx : nx * s[0]);
        int y = Math.round(ny > 1.5f ? ny : ny * s[1]);
        if (x < 0) x = 0;
        if (y < 0) y = 0;
        if (x >= s[0]) x = s[0] - 1;
        if (y >= s[1]) y = s[1] - 1;
        if (!directInputDisabled) {
            long t = uptimeMs();
            if (injectMotion(t, t, 0, x, y) && injectMotion(t, t + 12, 1, x, y)) {
                return true;
            }
        }
        return exec("/system/bin/input tap " + x + " " + y, null, 3000) == 0;
    }

    /** swipe：同样接受归一化坐标 0~1（>1.5 时兼容像素坐标） */
    public static boolean swipe(float x1, float y1, float x2, float y2, int ms) {
        int[] s = screenSize();
        int ax = Math.round(x1 > 1.5f ? x1 : x1 * s[0]);
        int ay = Math.round(y1 > 1.5f ? y1 : y1 * s[1]);
        int bx = Math.round(x2 > 1.5f ? x2 : x2 * s[0]);
        int by = Math.round(y2 > 1.5f ? y2 : y2 * s[1]);
        if (ms <= 0) ms = 200;
        if (!directInputDisabled) {
            long t0 = uptimeMs();
            if (injectMotion(t0, t0, 0, ax, ay)) {
                int steps = Math.max(4, Math.min(16, ms / 18));
                for (int i = 1; i <= steps; i++) {
                    sleep(Math.max(10, ms / steps));
                    float f = (float) i / steps;
                    injectMotion(t0, uptimeMs(), 2,
                            ax + (bx - ax) * f, ay + (by - ay) * f);
                }
                if (injectMotion(t0, uptimeMs(), 1, bx, by)) {
                    return true;
                }
            }
        }
        return exec("/system/bin/input swipe " + ax + " " + ay + " " + bx + " " + by + " " + ms,
                null, 5000) == 0;
    }

    public static boolean key(int code) {
        if (injectKeyDirect(code)) return true;
        return exec("/system/bin/input keyevent " + code, null, 3000) == 0;
    }

    public static boolean text(String s) {
        if (s == null || s.isEmpty()) return false;
        // input text 不支持空格与中文，空格用 %s
        String safe = s.replace(" ", "%s").replaceAll("['\"`$\\\\]", "");
        return exec("/system/bin/input text '" + safe + "'", null, 3000) == 0;
    }

    // ---------------- shell ----------------

    /** 执行 shell 命令，返回输出（合并 stdout+stderr） */
    public static String shell(String cmd, int timeoutMs) {
        return execCapture(cmd, timeoutMs);
    }

    // ---------------- 执行器 ----------------

    private static int exec(String cmd, File workdir, int timeoutMs) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(SH, "-c", cmd);
            pb.directory(workdir != null ? workdir : tmpDir());
            pb.redirectErrorStream(true);
            p = pb.start();
            final Process fp = p;
            final long waitMs = timeoutMs > 0 ? timeoutMs : 4000L;
            Thread killer = new Thread(new Runnable() {
                @Override
                public void run() {
                    sleep(waitMs);
                    try { fp.destroy(); } catch (Throwable ignore) { }
                }
            }, "cap-exec-killer");
            killer.setDaemon(true);
            killer.start();
            drain(p.getInputStream());
            int rc = p.waitFor();
            killer.interrupt();
            return rc;
        } catch (Throwable t) {
            L.w("exec 失败: " + cmd + " → " + t.getMessage());
            return -1;
        } finally {
            if (p != null) try { p.destroy(); } catch (Throwable ignore) { }
        }
    }

    private static String execCapture(String cmd) {
        return execCapture(cmd, 5000);
    }

    private static String execCapture(String cmd, int timeoutMs) {
        Process p = null;
        Thread killer = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(SH, "-c", cmd);
            pb.redirectErrorStream(true);
            p = pb.start();
            final Process fp = p;
            final long waitMs = timeoutMs > 0 ? timeoutMs : 5000L;
            killer = new Thread(new Runnable() {
                @Override
                public void run() {
                    sleep(waitMs);
                    try { fp.destroy(); } catch (Throwable ignore) { }
                }
            }, "cap-capture-killer");
            killer.setDaemon(true);
            killer.start();
            ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
            drainTo(p.getInputStream(), bos);
            p.waitFor();
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return "";
        } finally {
            if (killer != null) killer.interrupt();
            if (p != null) try { p.destroy(); } catch (Throwable ignore) { }
        }
    }

    private static void drain(InputStream in) {
        drainTo(in, null);
    }

    private static final int MAX_CAPTURE_BYTES = 256 * 1024;

    private static void drainTo(InputStream in, ByteArrayOutputStream sink) {
        if (in == null) return;
        byte[] buf = new byte[2048];
        int n;
        try {
            while ((n = in.read(buf)) > 0) {
                if (sink != null && sink.size() < MAX_CAPTURE_BYTES) {
                    int keep = Math.min(n, MAX_CAPTURE_BYTES - sink.size());
                    sink.write(buf, 0, keep);
                }
            }
        } catch (Throwable ignore) {
        } finally {
            try { in.close(); } catch (Throwable ignore) { }
        }
    }

    private static File tmpDir() {
        File f = new File("/data/local/tmp");
        if (f.exists() && f.canWrite()) return f;
        return new File("/sdcard");
    }

    // ---------------- op 注册 ----------------

    public static void install(OpRouter r) {
        r.register("screen.stream.start", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int f = args.optInt("fps", 0);
                if (f <= 0 && args.optInt("interval", 0) > 0) {
                    f = Math.round(1000f / Math.max(33, args.optInt("interval", 66)));
                }
                int clamped = clampFps(f);
                if (!startStream(clamped)) return J.err("", "E_NO_SERVER", "推流未启动");
                JSONObject d = J.obj();
                J.put(d, "fps", clamped);
                J.put(d, "streaming", true);
                return J.ok("", d);
            }
        });

        r.register("screen.stream.stop", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                stopStream();
                return J.ok("");
            }
        });

        r.register("screen.frame", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                byte[] img = grab();
                if (img == null) return J.err("", "E_CAPTURE", "截屏失败");
                boolean isJpeg = img.length > 2 && (img[0] & 0xFF) == 0xFF && (img[1] & 0xFF) == 0xD8;
                JSONObject d = J.obj();
                J.put(d, "size", img.length);
                J.put(d, "format", isJpeg ? "jpeg" : "png");
                J.put(d, "data", com.r1.hub.ws.Base64.encode(img));
                return J.ok("", d);
            }
        });

        r.register("screen.input.tap", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                float x = (float) args.optDouble("x", -1);
                float y = (float) args.optDouble("y", -1);
                if (x < 0 || y < 0) return J.err("", "E_BAD_ARG", "需要归一化 x/y");
                return tap(x, y) ? J.ok("") : J.err("", "E_INPUT", "tap 失败");
            }
        });

        r.register("screen.input.swipe", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return swipe((float) args.optDouble("x1", 0),
                        (float) args.optDouble("y1", 0),
                        (float) args.optDouble("x2", 0),
                        (float) args.optDouble("y2", 0),
                        args.optInt("ms", 200))
                        ? J.ok("") : J.err("", "E_INPUT", "swipe 失败");
            }
        });

        r.register("screen.input.key", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int code = args.optInt("code", -1);
                if (code < 0) return J.err("", "E_BAD_ARG", "缺少 code");
                return key(code) ? J.ok("") : J.err("", "E_INPUT", "keyevent 失败");
            }
        });

        r.register("screen.input.text", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String s = args.optString("text", "");
                return text(s) ? J.ok("") : J.err("", "E_INPUT", "input text 失败");
            }
        });

        r.register("screen.size", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int[] s = screenSize();
                JSONObject d = J.obj();
                J.put(d, "w", s[0]);
                J.put(d, "h", s[1]);
                return J.ok("", d);
            }
        });

        // shell 只对 App 开放（安全边界见 docs/WebUI规范.md §7）
        r.register("device.shell", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String cmd = args.optString("cmd", "");
                if (cmd.isEmpty()) return J.err("", "E_BAD_ARG", "缺少 cmd");
                if (cmd.length() > 2000) return J.err("", "E_BAD_ARG", "命令过长");
                String out = shell(cmd, args.optInt("timeout", 8000));
                JSONObject d = J.obj();
                J.put(d, "out", out);
                return J.ok("", d);
            }
        });
    }
}
