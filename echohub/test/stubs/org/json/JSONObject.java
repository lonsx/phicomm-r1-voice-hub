package org.json;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 测试用最小 JSONObject 实现。
 *
 * 只实现 Hub 全部代码实际用到的 API，用来在桌面 JVM 上跑协议测试
 * （android.jar 里的 org.json 是抛 Stub! 的桩，不能用）。
 * 这不是给产品用的，不参与 dex 打包。
 */
public class JSONObject {

    public static final Object NULL = new Object() {
        @Override public String toString() { return "null"; }
        @Override public boolean equals(Object o) { return o == this || o == null; }
        @Override public int hashCode() { return 0; }
    };

    private final LinkedHashMap<String, Object> map = new LinkedHashMap<String, Object>();

    public JSONObject() { }

    /** 从 Map 构造 */
    @SuppressWarnings("unchecked")
    public JSONObject(Map<?, ?> m) {
        if (m != null) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                Object ev = e.getValue();
                if (ev instanceof Map) ev = wrap((Map<?, ?>) ev);
                else if (ev instanceof List) ev = new JSONArray((List<?>) ev);
                map.put(String.valueOf(e.getKey()), ev == null ? NULL : ev);
            }
        }
    }

    public JSONObject(String src) throws JSONException {
        Object v = new Parser(src).parseValue();
        if (!(v instanceof Map)) throw new JSONException("不是 JSON 对象");
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) v;
        map.putAll(m);
    }

    // ---------------- 写 ----------------

    public JSONObject put(String key, Object value) throws JSONException {
        if (key == null) throw new JSONException("key 为 null");
        map.put(key, value == null ? NULL : value);
        return this;
    }

    public JSONObject put(String key, boolean v) throws JSONException { return put(key, Boolean.valueOf(v)); }
    public JSONObject put(String key, int v) throws JSONException { return put(key, Integer.valueOf(v)); }
    public JSONObject put(String key, long v) throws JSONException { return put(key, Long.valueOf(v)); }
    public JSONObject put(String key, double v) throws JSONException { return put(key, Double.valueOf(v)); }

    public JSONObject putOpt(String key, Object value) throws JSONException {
        if (key == null || value == null) return this;
        return put(key, value);
    }

    public Object remove(String key) { return map.remove(key); }
    public boolean has(String key) { return map.containsKey(key); }
    public int length() { return map.size(); }
    public Iterator<String> keys() { return map.keySet().iterator(); }
    public JSONArray names() {
        JSONArray a = new JSONArray();
        for (String k : map.keySet()) a.put(k);
        return a;
    }

    // ---------------- 读 ----------------

    public Object opt(String key) { return map.containsKey(key) ? map.get(key) : null; }

    public Object get(String key) throws JSONException {
        if (!map.containsKey(key)) throw new JSONException("没有 key: " + key);
        return map.get(key);
    }

    public String optString(String key) { return optString(key, ""); }

    public String optString(String key, String def) {
        Object v = opt(key);
        if (v == null || v == NULL) return def;
        return String.valueOf(v);
    }

    public static String valueToString(Object v) {
        if (v == null || v == NULL) return "";
        if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (d == Math.rint(d) && !Double.isInfinite(d)) {
                return String.valueOf((long) d);
            }
        }
        return String.valueOf(v);
    }

    public boolean optBoolean(String key) { return optBoolean(key, false); }

    public boolean optBoolean(String key, boolean def) {
        Object v = opt(key);
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof String) {
            String s = ((String) v).trim().toLowerCase();
            if ("true".equals(s)) return true;
            if ("false".equals(s)) return false;
        }
        return def;
    }

    public int optInt(String key) { return optInt(key, 0); }

    public int optInt(String key, int def) {
        Object v = opt(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return Integer.parseInt((String) v); } catch (Exception ignore) { }
        }
        return def;
    }

    public long optLong(String key, long def) {
        Object v = opt(key);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try { return Long.parseLong((String) v); } catch (Exception ignore) { }
        }
        return def;
    }

    public double optDouble(String key, double def) {
        Object v = opt(key);
        if (v instanceof Number) return ((Number) v).doubleValue();
        if (v instanceof String) {
            try { return Double.parseDouble((String) v); } catch (Exception ignore) { }
        }
        return def;
    }

    public JSONObject optJSONObject(String key) {
        Object v = opt(key);
        if (v instanceof JSONObject) return (JSONObject) v;
        if (v instanceof Map) {
            try { return getJSONObject(key); } catch (JSONException e) { return null; }
        }
        return null;
    }

    public JSONArray optJSONArray(String key) {
        Object v = opt(key);
        if (v instanceof JSONArray) return (JSONArray) v;
        if (v instanceof List) {
            JSONArray a = new JSONArray((List<?>) v);
            map.put(key, a);
            return a;
        }
        return null;
    }

    public JSONObject getJSONObject(String key) throws JSONException {
        Object v = opt(key);
        if (v instanceof JSONObject) return (JSONObject) v;
        if (v instanceof Map) {
            // 解析器返回的是 Map，这里转换一次
            JSONObject o = new JSONObject();
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) v;
            for (Map.Entry<String, Object> e : m.entrySet()) {
                Object ev = e.getValue();
                if (ev instanceof Map) ev = wrap((Map<?, ?>) ev);
                else if (ev instanceof List) ev = new JSONArray((List<?>) ev);
                o.put(e.getKey(), ev);
            }
            map.put(key, o);
            return o;
        }
        if (v instanceof String) return new JSONObject((String) v);
        throw new JSONException("不是对象: " + key);
    }

    @SuppressWarnings("unchecked")
    private static JSONObject wrap(Map<?, ?> m) {
        JSONObject o = new JSONObject();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            Object ev = e.getValue();
            if (ev instanceof Map) ev = wrap((Map<?, ?>) ev);
            else if (ev instanceof List) ev = new JSONArray((List<?>) ev);
            try { o.put(String.valueOf(e.getKey()), ev); } catch (JSONException ignore) { }
        }
        return o;
    }

    public JSONArray getJSONArray(String key) throws JSONException {
        Object v = opt(key);
        if (v instanceof JSONArray) return (JSONArray) v;
        throw new JSONException("不是数组: " + key);
    }

    public String getString(String key) throws JSONException {
        return valueToString(get(key));
    }

    public int getInt(String key) throws JSONException {
        Object v = get(key);
        return v instanceof Number ? ((Number) v).intValue() : Integer.parseInt(String.valueOf(v));
    }

    public boolean getBoolean(String key) throws JSONException {
        Object v = get(key);
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        throw new JSONException("不是布尔: " + key);
    }

    // ---------------- 序列化 ----------------

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        write(sb);
        return sb.toString();
    }

    void write(StringBuilder sb) {
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            quote(sb, e.getKey());
            sb.append(':');
            value(sb, e.getValue());
        }
        sb.append('}');
    }

    static void value(StringBuilder sb, Object v) {
        if (v == null || v == NULL) {
            sb.append("null");
        } else if (v instanceof String) {
            quote(sb, (String) v);
        } else if (v instanceof Boolean) {
            sb.append(v.toString());
        } else if (v instanceof Number) {
            sb.append(v.toString());
        } else if (v instanceof JSONObject) {
            ((JSONObject) v).write(sb);
        } else if (v instanceof JSONArray) {
            ((JSONArray) v).write(sb);
        } else if (v instanceof Map) {
            wrap((Map<?, ?>) v).write(sb);
        } else if (v instanceof List) {
            new JSONArray((List<?>) v).write(sb);
        } else {
            quote(sb, String.valueOf(v));
        }
    }

    static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }

    // ---------------- 解析 ----------------

    private static final class Parser {
        private final String s;
        private int i = 0;

        Parser(String s) { this.s = s; }

        Object parseValue() throws JSONException {
            skipWs();
            if (i >= s.length()) throw new JSONException("空 JSON");
            char c = s.charAt(i);
            switch (c) {
                case '{': return parseObject();
                case '[': return parseArray();
                case '"': return parseString();
                case 't': expect("true"); return Boolean.TRUE;
                case 'f': expect("false"); return Boolean.FALSE;
                case 'n': expect("null"); return NULL;
                default: return parseNumber();
            }
        }

        private Map<String, Object> parseObject() throws JSONException {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            i++; // {
            skipWs();
            if (i < s.length() && s.charAt(i) == '}') { i++; return m; }
            while (true) {
                skipWs();
                String k = parseString();
                skipWs();
                if (i >= s.length() || s.charAt(i) != ':') throw new JSONException("缺少冒号");
                i++;
                Object v = parseValue();
                m.put(k, v);
                skipWs();
                if (i >= s.length()) throw new JSONException("对象未闭合");
                char c = s.charAt(i++);
                if (c == '}') break;
                if (c != ',') throw new JSONException("对象分隔符错误");
            }
            return m;
        }

        private List<Object> parseArray() throws JSONException {
            List<Object> l = new ArrayList<Object>();
            i++;
            skipWs();
            if (i < s.length() && s.charAt(i) == ']') { i++; return l; }
            while (true) {
                l.add(parseValue());
                skipWs();
                if (i >= s.length()) throw new JSONException("数组未闭合");
                char c = s.charAt(i++);
                if (c == ']') break;
                if (c != ',') throw new JSONException("数组分隔符错误");
            }
            return l;
        }

        private String parseString() throws JSONException {
            if (i >= s.length() || s.charAt(i) != '"') throw new JSONException("不是字符串");
            i++;
            StringBuilder sb = new StringBuilder();
            while (i < s.length()) {
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c != '\\') { sb.append(c); continue; }
                if (i >= s.length()) break;
                char e = s.charAt(i++);
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        i += 4;
                        break;
                    default: throw new JSONException("非法转义: \\" + e);
                }
            }
            throw new JSONException("字符串未闭合");
        }

        private Object parseNumber() throws JSONException {
            int start = i;
            if (i < s.length() && (s.charAt(i) == '-' || s.charAt(i) == '+')) i++;
            boolean dot = false;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c >= '0' && c <= '9') { i++; continue; }
                if (c == '.' || c == 'e' || c == 'E' || c == '-' || c == '+') { dot = true; i++; continue; }
                break;
            }
            String num = s.substring(start, i);
            if (num.isEmpty()) throw new JSONException("数字非法");
            try {
                if (!dot) {
                    long l = Long.parseLong(num);
                    if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) return Integer.valueOf((int) l);
                    return Long.valueOf(l);
                }
                return Double.valueOf(Double.parseDouble(num));
            } catch (NumberFormatException e) {
                throw new JSONException("数字非法: " + num);
            }
        }

        private void expect(String lit) throws JSONException {
            if (!s.startsWith(lit, i)) throw new JSONException("期望 " + lit);
            i += lit.length();
        }

        private void skipWs() {
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') i++;
                else break;
            }
        }
    }
}
