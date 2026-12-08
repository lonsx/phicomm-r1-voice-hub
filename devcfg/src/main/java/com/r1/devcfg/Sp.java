package com.r1.devcfg;

import java.util.Iterator;

/**
 * SharedPreferences 的薄封装。
 *
 * === 为什么 player 不能直接改这些 sp ===
 * device 进程用 MODE_PRIVATE 打开 sp，进程内有一份内存缓存。
 * 外部改文件后缓存不会刷新，读到旧值直到进程重启 —— 这就是必须有 18080 的根因。
 * 本类跑在 device 进程里，写入对原厂代码立即可见。
 *
 * === 白名单 ===
 * /cfg 接口只允许访问 AppClasses.sp() 里列出的文件名。
 * 不做白名单，这个接口就是个任意文件读取 —— 详见 docs/DeviceCfg设计.md。
 */
final class Sp {

    private final Object context;

    Sp(Object context) {
        this.context = context;
    }

    private Object prefs(String name) {
        if (!AppClasses.spAllowed(name)) return null;
        Object r = Ref.call(context, "getSharedPreferences", name, 0 /* MODE_PRIVATE */);
        if (r == null) L.w("打开 sp 失败 name=" + name + " " + Ref.lastError());
        return r;
    }

    /** 读出全部键值（值统一转 String，够前端展示与编辑） */
    org.json.JSONObject readAll(String name) {
        Object p = prefs(name);
        org.json.JSONObject o = J.obj();
        if (p == null) return o;
        Object all = Ref.call(p, "getAll");
        if (!(all instanceof java.util.Map)) return o;
        java.util.Map<?, ?> m = (java.util.Map<?, ?>) all;
        for (java.util.Map.Entry<?, ?> e : m.entrySet()) {
            Object v = e.getValue();
            J.put(o, String.valueOf(e.getKey()), v == null ? null : String.valueOf(v));
        }
        return o;
    }

    Object get(String name, String key) {
        Object p = prefs(name);
        if (p == null) return null;
        Object all = Ref.call(p, "getAll");
        if (all instanceof java.util.Map) {
            return ((java.util.Map<?, ?>) all).get(key);
        }
        return Ref.call(p, "getString", key, null);
    }

    /**
     * 写。value 一律按 String 写 —— 原厂自己读的时候大多用 getString，
     * 涉及 int/boolean 的键（如 onlinewakeup）已单独列在 BOOL_KEYS 里。
     */
    boolean put(String name, String key, String value) {
        Object p = prefs(name);
        if (p == null) return false;
        Object ed = Ref.call(p, "edit");
        if (ed == null) return false;
        boolean ok;
        if (BOOL_KEYS.contains(key)) {
            boolean b = "true".equalsIgnoreCase(value) || "1".equals(value);
            Ref.call(ed, "putBoolean", key, b);
            ok = true;
        } else if (INT_KEYS.contains(key)) {
            try {
                Ref.call(ed, "putInt", key, Integer.valueOf(Integer.parseInt(value.trim())));
                ok = true;
            } catch (Throwable t) {
                ok = false;
            }
        } else {
            Ref.call(ed, "putString", key, value);
            ok = true;
        }
        if (!ok) return false;
        Object r = Ref.call(ed, "commit");
        return Boolean.TRUE.equals(r);
    }

    boolean remove(String name, String key) {
        Object p = prefs(name);
        if (p == null) return false;
        Object ed = Ref.call(p, "edit");
        if (ed == null) return false;
        Ref.call(ed, "remove", key);
        return Boolean.TRUE.equals(Ref.call(ed, "commit"));
    }

    private static final java.util.Set<String> BOOL_KEYS =
            new java.util.HashSet<String>(java.util.Arrays.asList(
                    "onlinewakeup", "enabled", "switch"));

    private static final java.util.Set<String> INT_KEYS =
            new java.util.HashSet<String>(java.util.Arrays.asList(
                    "memo_ringtone_type", "type", "index"));

    static Iterator<?> keys(org.json.JSONObject o) {
        return o.keys();
    }
}
