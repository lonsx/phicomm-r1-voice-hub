package com.r1.hub.ref;

import com.r1.hub.L;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 轻量反射工具。
 *
 * 为什么不用 MethodHandle / 直接引用：
 *   我们要碰的原厂类（EasyPlayer / IPlayer / MessageDispatchManager）在不同的
 *   底包里字段名、方法签名可能略有差异，而且编译期根本不在 classpath 上。
 *   反射 + 缓存 + 明确的失败码，是唯一可控的做法。
 *
 * 设计上刻意「宽进严出」：
 *   - 查找失败不抛异常，返回 null，调用方用 {@link #lastError()} 取原因
 *   - 方法查找会遍历父类与接口（原厂大量用继承 + 接口）
 */
public final class Ref {

    /** 方法缓存：class#name(argc) → Method */
    private static final Map<String, Method> METHOD_CACHE = new ConcurrentHashMap<String, Method>();
    /** 字段缓存：class#name → Field */
    private static final Map<String, Field> FIELD_CACHE = new ConcurrentHashMap<String, Field>();

    private static final ThreadLocal<String> LAST_ERROR = new ThreadLocal<String>() {
        @Override
        protected String initialValue() { return ""; }
    };

    private Ref() { }

    public static String lastError() { return LAST_ERROR.get(); }

    /**
     * 清空错误串。反射失败信息是线程局部的，连续调用时上一条的异常会
     * 被下一条误报出来 —— 每次「有明确返回值语义」的调用前先清一次。
     */
    public static void clearError() { LAST_ERROR.set(""); }

    private static void setError(String err) { LAST_ERROR.set(err == null ? "" : err); }

    // ---------------- 类 ----------------

    /** 按名字加载类，失败返回 null 并记录原因 */
    /**
     * 按名字加载类。
     *
     * ★ 不能只用 Class.forName(String)：那是用**调用方**的类加载器，
     *   在 Janus 前置 dex 这种多 dex 结构里，前置 dex 的类挂在
     *   PathClassLoader 上，默认加载器不一定能看见（实测加载
     *   com.phicomm.speaker.player.model.MiPlayPlayer 失败）。
     *   依次尝试：上下文类加载器 → 本类加载器 → 系统加载器。
     */
    public static Class<?> cls(String name) {
        ClassLoader[] lds = {
                Thread.currentThread().getContextClassLoader(),
                Ref.class.getClassLoader(),
                ClassLoader.getSystemClassLoader(),
        };
        for (int i = 0; i < lds.length; i++) {
            if (lds[i] == null) continue;
            try {
                return Class.forName(name, true, lds[i]);
            } catch (Throwable ignore) { }
        }
        setError("ClassNotFound: " + name);
        return null;
    }

    /** 类是否存在（不记录错误，供能力探测用；走 cls() 兼容 Janus 多 dex） */
    public static boolean has(String name) {
        String prev = LAST_ERROR.get();
        try {
            return cls(name) != null;
        } finally {
            LAST_ERROR.set(prev);
        }
    }

    // ---------------- 方法 ----------------

    /**
     * 找方法；argc 为参数个数（用个数而非类型，避免基本类型/包装类型匹配失败）。
     * 同名同参个数的重载极少见，真遇到时用 {@link #methodExact}。
     */
    public static Method method(Class<?> c, String name, int argc) {
        if (c == null) return null;
        String key = c.getName() + "#" + name + "/" + argc;
        Method cached = METHOD_CACHE.get(key);
        if (cached != null) return cached;

        Class<?> cur = c;
        while (cur != null) {
            Method[] ms = cur.getDeclaredMethods();
            for (int i = 0; i < ms.length; i++) {
                if (ms[i].getName().equals(name) && ms[i].getParameterTypes().length == argc) {
                    ms[i].setAccessible(true);
                    METHOD_CACHE.put(key, ms[i]);
                    return ms[i];
                }
            }
            cur = cur.getSuperclass();
        }
        // 接口（原厂大量用接口）
        Method m = fromInterfaces(c, name, argc);
        if (m != null) {
            m.setAccessible(true);
            METHOD_CACHE.put(key, m);
            return m;
        }
        setError("NoMethod: " + c.getSimpleName() + "." + name + "/" + argc);
        return null;
    }

    private static Method fromInterfaces(Class<?> c, String name, int argc) {
        if (c == null) return null;
        Class<?>[] ifs = c.getInterfaces();
        for (int i = 0; i < ifs.length; i++) {
            Method[] ms = ifs[i].getDeclaredMethods();
            for (int k = 0; k < ms.length; k++) {
                if (ms[k].getName().equals(name) && ms[k].getParameterTypes().length == argc) {
                    return ms[k];
                }
            }
            Method deep = fromInterfaces(ifs[i], name, argc);
            if (deep != null) return deep;
        }
        return fromInterfaces(c.getSuperclass(), name, argc);
    }

    /** 静态方法调用 */
    public static Object callStatic(Class<?> c, String name, Object... args) {
        Method m = method(c, name, args == null ? 0 : args.length);
        if (m == null) return null;
        try {
            return m.invoke(null, args);
        } catch (Throwable t) {
            setError("InvokeStatic: " + c.getSimpleName() + "." + name + " " + t);
            return null;
        }
    }

    /** 实例方法调用 */
    public static Object call(Object target, String name, Object... args) {
        if (target == null) {
            setError("TargetIsNull: " + name);
            return null;
        }
        Method m = method(target.getClass(), name, args == null ? 0 : args.length);
        if (m == null) return null;
        // ★ invoke 成功必须清掉「上一次」的异常串，否则调用方会把历史错误
        //   当成这次失败。踩过一次：order() 里先探测 handleOrder(String) 失败，
        //   再调 handleOrder(String,Object) 成功，结果报了个不存在的错。
        setError("");
        try {
            return m.invoke(target, args);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            setError("Invoke: " + name + " " + cause.getClass().getSimpleName()
                    + ": " + cause.getMessage());
            return null;
        }
    }

    /** 调实例方法并转成 boolean（失败按 false） */
    public static boolean callBool(Object target, String name, Object... args) {
        Object r = call(target, name, args);
        return r instanceof Boolean && ((Boolean) r).booleanValue();
    }

    /** 调实例方法并转成 int（失败按 def） */
    public static int callInt(Object target, String name, int def, Object... args) {
        Object r = call(target, name, args);
        return r instanceof Number ? ((Number) r).intValue() : def;
    }

    // ---------------- 字段 ----------------

    public static Field field(Class<?> c, String name) {
        if (c == null) return null;
        String key = c.getName() + "#" + name;
        Field cached = FIELD_CACHE.get(key);
        if (cached != null) return cached;

        Class<?> cur = c;
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                FIELD_CACHE.put(key, f);
                return f;
            } catch (Throwable ignore) {
                cur = cur.getSuperclass();
            }
        }
        setError("NoField: " + c.getSimpleName() + "." + name);
        return null;
    }

    /** 读静态字段 */
    public static Object getStatic(Class<?> c, String name) {
        Field f = field(c, name);
        if (f == null) return null;
        try {
            return f.get(null);
        } catch (Throwable t) {
            setError("GetStatic: " + name + " " + t);
            return null;
        }
    }

    /** 读实例字段 */
    public static Object get(Object target, String name) {
        if (target == null) return null;
        Field f = field(target.getClass(), name);
        if (f == null) return null;
        try {
            return f.get(target);
        } catch (Throwable t) {
            setError("GetField: " + name + " " + t);
            return null;
        }
    }

    /** 写实例字段（含私有）。成功返回 true。 */
    public static boolean set(Object target, String name, Object value) {
        if (target == null) return false;
        Field f = field(target.getClass(), name);
        if (f == null) {
            setError("NoField: " + target.getClass().getSimpleName() + "." + name);
            return false;
        }
        try {
            f.set(target, value);
            return true;
        } catch (Throwable t) {
            setError("SetField: " + name + " " + t);
            return false;
        }
    }

    /** 按名字链式取：getPath(root, "a", "b") == root.a.b，任一环为 null 就返回 null */
    public static Object getPath(Object root, String... names) {
        Object cur = root;
        for (int i = 0; i < names.length && cur != null; i++) {
            cur = get(cur, names[i]);
        }
        return cur;
    }

    /** 探活：能取到非 null 静态单例才算可用 */
    public static boolean probeSingleton(String className, String fieldName) {
        Class<?> c = cls(className);
        if (c == null) return false;
        Object o = getStatic(c, fieldName);
        return o != null;
    }

    /** 打印某个类的方法清单，用于真机排障（log.tail 里看得到） */
    public static void dumpMethods(Class<?> c) {
        if (c == null) return;
        Method[] ms = c.getDeclaredMethods();
        StringBuilder sb = new StringBuilder(c.getSimpleName() + " 共 " + ms.length + " 个方法:");
        for (int i = 0; i < ms.length && i < 40; i++) {
            sb.append(' ').append(ms[i].getName()).append('/')
                    .append(ms[i].getParameterTypes().length);
        }
        L.i(sb.toString());
    }
}
