package com.r1.devcfg;

import org.json.JSONObject;

import java.lang.reflect.Method;

/**
 * 原厂 {@code com.unisound.vui.util.UserPerferenceUtil} 静态方法桥。
 *
 * ── 为什么单开这一层 ────────────────────────────────────────
 * VoiceAgent / SysAgent 之前把 {@code getUserTTSModelType}、
 * {@code getDeviceNick}、{@code setDeviceNick}、{@code getEffectWakeupword}
 * 误发到了 {@code /voice}（xiaofei_Handler 路由），全部被白名单拦截。
 * 这些方法其实是原厂 {@code UserPerferenceUtil} 上的 public static 方法
 * （第一个形参是 Context），跟小飞毫无关系。
 */
final class PrefsBridge {

    static final String CLS_PREFS = "com.unisound.vui.util.UserPerferenceUtil";

    private static final String[] ALLOWED = {
            "getUserTTSModelType",
            "setUserTTSModelType",
            "getDeviceNick",
            "setDeviceNick",
            "getEffectWakeupword",
            "getActuallyMainWakeupWord",
            "getWakeupWord",
            "getDeviceId",
    };

    private PrefsBridge() { }

    static boolean allowed(String m) {
        if (m == null) return false;
        for (int i = 0; i < ALLOWED.length; i++) {
            if (ALLOWED[i].equals(m)) return true;
        }
        return false;
    }

    static JSONObject call(Object ctx, String m, JSONObject args) {
        if (!allowed(m)) {
            return J.err("", "E_FORBIDDEN", "prefs 方法不在白名单: " + m);
        }
        if (ctx == null) {
            return J.err("", "E_NOT_READY", "Context 尚未就绪");
        }
        Class<?> cls = Ref.cls(CLS_PREFS);
        if (cls == null) {
            return J.err("", "E_NO_CLASS", "找不到 " + CLS_PREFS);
        }
        try {
            Method target = findMethod(cls, m, args);
            if (target == null) {
                return J.err("", "E_NO_METHOD", "UserPerferenceUtil 上找不到 " + m);
            }
            target.setAccessible(true);
            Class<?>[] ps = target.getParameterTypes();
            Object ret;
            if (ps.length == 1) {
                ret = target.invoke(null, ctx);
            } else if (ps.length == 2 && ps[1] == String.class) {
                String val = firstStringArg(args);
                ret = target.invoke(null, ctx, val);
            } else {
                return J.err("", "E_BAD_ARG", "不支持的参数签名: " + m);
            }
            JSONObject d = J.obj();
            J.put(d, "ret", DevCfg.norm(ret));
            return J.ok("", d);
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            return J.err("", "E_DEV_ERR", c.getClass().getSimpleName() + ": " + c.getMessage());
        }
    }

    private static Method findMethod(Class<?> cls, String name, JSONObject args) {
        String sArg = firstStringArg(args);
        boolean hasStr = sArg.length() > 0 || (args != null && (args.has("nickName") || args.has("value") || args.has("type")));
        Method best = null;
        for (Method m : cls.getDeclaredMethods()) {
            if (!name.equals(m.getName())) continue;
            Class<?>[] ps = m.getParameterTypes();
            if (ps.length == 0) continue;
            if (!ps[0].getName().equals("android.content.Context")) continue;
            if (ps.length == 2 && ps[1] == String.class && hasStr) return m;
            if (ps.length == 1 && best == null) best = m;
        }
        if (best == null) {
            for (Method m : cls.getDeclaredMethods()) {
                if (!name.equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 2 && ps[0].getName().equals("android.content.Context")
                        && ps[1] == String.class) {
                    return m;
                }
            }
        }
        return best;
    }

    private static String firstStringArg(JSONObject args) {
        if (args == null) return "";
        String[] keys = { "nickName", "value", "type", "speaker", "word", "s", "0" };
        for (int i = 0; i < keys.length; i++) {
            if (args.has(keys[i])) {
                Object v = args.opt(keys[i]);
                if (v != null && v != JSONObject.NULL) return String.valueOf(v);
            }
        }
        return "";
    }
}
