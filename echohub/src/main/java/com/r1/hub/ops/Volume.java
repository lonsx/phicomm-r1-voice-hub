package com.r1.hub.ops;

import com.r1.hub.L;
import com.r1.hub.ref.Ref;

/**
 * 音量控制：直接走 android.media.AudioManager，不经原厂播放器。
 *
 * 为什么不用原厂接口：EasyPlayer 的音量方法在底包间差异大，
 * 而 AudioManager.setStreamVolume 是标准 API，行为稳定、立即生效。
 * 小智源码里也是这么做的（实测有效）。
 *
 * Context 通过 Hub 的反射桥获取 —— 本类不直接依赖 Context 类型。
 */
public final class Volume {

    private static Object audioManager = null;
    private static String lastError = "";

    private Volume() { }

    public static String lastError() { return lastError; }

    /** 取 AudioManager；只取一次，之后复用 */
    private static Object am() {
        if (audioManager != null) return audioManager;
        Object ctx = ContextHolder.get();
        if (ctx == null) {
            lastError = "缺少 Context";
            return null;
        }
        try {
            Object svc = ctx.getClass().getMethod("getSystemService", String.class)
                    .invoke(ctx, "audio");
            if (svc != null) {
                audioManager = svc;
                return svc;
            }
            lastError = "getSystemService(audio) 返回 null";
        } catch (Throwable t) {
            lastError = "取 AudioManager 失败: " + t.getMessage();
        }
        return null;
    }

    /** 设音量 0-100，内部换算到系统的 0..max */
    public static boolean set(int vol0100) {
        Object am = am();
        if (am == null) return false;
        int max = max();
        if (max <= 0) max = 15;
        int target = Math.round(vol0100 / 100f * max);
        if (target < 0) target = 0;
        if (target > max) target = max;

        Class<?> c = am.getClass();
        try {
            // setStreamVolume(int streamType, int index, int flags)
            // STREAM_MUSIC = 3，flags = 0
            c.getMethod("setStreamVolume", int.class, int.class, int.class)
                    .invoke(am, Integer.valueOf(3), Integer.valueOf(target), Integer.valueOf(0));
            return true;
        } catch (Throwable t) {
            lastError = "setStreamVolume 失败: " + t.getMessage();
            L.w(lastError);
            return false;
        }
    }

    /** 读音量，返回 0-100 */
    public static int get() {
        Object am = am();
        if (am == null) return -1;
        try {
            Object v = am.getClass().getMethod("getStreamVolume", int.class)
                    .invoke(am, Integer.valueOf(3));
            int cur = v instanceof Number ? ((Number) v).intValue() : -1;
            if (cur < 0) return -1;
            int max = max();
            return max > 0 ? Math.round(cur * 100f / max) : cur;
        } catch (Throwable t) {
            lastError = "getStreamVolume 失败: " + t.getMessage();
            return -1;
        }
    }

    public static int max() {
        Object am = am();
        if (am == null) return -1;
        try {
            Object v = am.getClass().getMethod("getStreamMaxVolume", int.class)
                    .invoke(am, Integer.valueOf(3));
            return v instanceof Number ? ((Number) v).intValue() : -1;
        } catch (Throwable t) {
            lastError = "getStreamMaxVolume 失败: " + t.getMessage();
            return -1;
        }
    }

    /** 供 Hub 启动时注入 Context（用 Object 避免编译期依赖 android.content） */
    public static final class ContextHolder {
        private static Object ctx;
        private ContextHolder() { }
        public static void set(Object c) { ctx = c; }
        public static Object get() { return ctx; }
    }
}
