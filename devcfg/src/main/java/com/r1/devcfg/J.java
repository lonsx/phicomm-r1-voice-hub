package com.r1.devcfg;

import org.json.JSONObject;

/**
 * 统一的 JS 端 JSON 构造/解析。
 *
 * 前置 DEX 里能用的只有 org.json（原厂壳已带），fastjson 虽然小飞包里有，
 * 但不能假设每个底包都有 → 一律用 org.json，零依赖。
 */
public final class J {

    private J() { }

    public static JSONObject obj() {
        return new JSONObject();
    }

    /**
     * 链式 put，异常吞掉（org.json 的 put 只在 key 为 null 时抛）。
     *
     * ★ 包装类型必须先摊平，否则 o.put(k, Object) 会走
     *   `if (value instanceof Boolean) return put(k, ((Boolean)value).booleanValue())`
     *   这类降级分支 —— 我们的桌面测试桩里这些分支不存在，值会原样留下 TRUE/FALSE，
     *   序列化出来就是字符串 "true"（踩过：/caps 里所有字符串字段变成了 "true"）。
     *   显式转基本类型后两边行为一致，真机也少一层装箱。
     */
    public static JSONObject put(JSONObject o, String k, Object v) {
        try {
            if (v == null) {
                o.put(k, JSONObject.NULL);
            } else if (v instanceof String) {
                o.put(k, (String) v);
            } else if (v instanceof Boolean) {
                o.put(k, ((Boolean) v).booleanValue());
            } else if (v instanceof Integer) {
                o.put(k, ((Integer) v).intValue());
            } else if (v instanceof Long) {
                o.put(k, ((Long) v).longValue());
            } else if (v instanceof Double) {
                o.put(k, ((Double) v).doubleValue());
            } else {
                o.put(k, v);
            }
        } catch (Throwable ignore) { }
        return o;
    }

    public static JSONObject ok(String id, JSONObject data) {
        JSONObject o = obj();
        put(o, "id", id);
        put(o, "ok", true);
        if (data != null) put(o, "data", data);
        return o;
    }

    public static JSONObject ok(String id) {
        return ok(id, null);
    }

    public static JSONObject err(String id, String code) {
        return err(id, code, code);
    }

    public static JSONObject err(String id, String code, String msg) {
        return err(id, code, msg, null);
    }

    /** 带附加信息的错误：data 会被原样带回，方便前端展示「需要 confirm」这类提示 */
    public static JSONObject err(String id, String code, String msg, JSONObject data) {
        JSONObject o = obj();
        put(o, "id", id);
        put(o, "ok", false);
        put(o, "err", code);
        if (msg != null && !msg.equals(code)) put(o, "msg", msg);
        if (data != null) put(o, "data", data);
        return o;
    }

    public static JSONObject event(String name, JSONObject data) {
        JSONObject o = obj();
        put(o, "event", name);
        if (data != null) put(o, "data", data);
        return o;
    }

    /** 安全取 JSONObject，args 可能整个缺失 */
    public static JSONObject args(JSONObject req) {
        JSONObject a = req.optJSONObject("args");
        return a == null ? obj() : a;
    }

    /** 生成的 JSON 里不允许出现裸换行，WS 文本帧会因此断掉 */
    public static String flat(JSONObject o) {
        return o == null ? "{}" : o.toString();
    }
}
