package org.json;

import java.util.ArrayList;
import java.util.List;

/** 测试用最小 JSONArray 实现（不参与 dex 打包） */
public class JSONArray {

    private final List<Object> list = new ArrayList<Object>();

    public JSONArray() { }

    public JSONArray(String src) throws JSONException {
        Object v = new JSONObject("{\"_a\":" + src + "}").opt("_a");
        if (v instanceof JSONArray) {
            list.addAll(((JSONArray) v).list);
        } else if (v instanceof java.util.Collection<?>) {
            addAllWrapped((java.util.Collection<?>) v);
        } else {
            throw new JSONException("不是数组");
        }
    }

    public JSONArray(java.util.Collection<?> c) {
        addAllWrapped(c);
    }

    private void addAllWrapped(java.util.Collection<?> c) {
        if (c != null) {
            for (Object v : c) {
                if (v instanceof java.util.Map) {
                    list.add(new JSONObject((java.util.Map<?, ?>) v));
                } else if (v instanceof java.util.List) {
                    list.add(new JSONArray((java.util.List<?>) v));
                } else {
                    list.add(v);
                }
            }
        }
    }

    public JSONArray put(Object v) {
        list.add(v == null ? JSONObject.NULL : v);
        return this;
    }

    public JSONArray put(int v) { return put(Integer.valueOf(v)); }
    public JSONArray put(long v) { return put(Long.valueOf(v)); }
    public JSONArray put(boolean v) { return put(Boolean.valueOf(v)); }
    public JSONArray put(double v) { return put(Double.valueOf(v)); }

    public int length() { return list.size(); }
    public Object opt(int i) { return (i >= 0 && i < list.size()) ? list.get(i) : null; }

    public String optString(int i) { return optString(i, ""); }

    public String optString(int i, String def) {
        Object v = opt(i);
        if (v == null || v == JSONObject.NULL) return def;
        return JSONObject.valueToString(v);
    }

    public int optInt(int i, int def) {
        Object v = opt(i);
        return v instanceof Number ? ((Number) v).intValue() : def;
    }

    public JSONObject optJSONObject(int i) {
        Object v = opt(i);
        return v instanceof JSONObject ? (JSONObject) v : null;
    }

    public JSONObject getJSONObject(int i) throws JSONException {
        Object v = get(i);
        if (!(v instanceof JSONObject)) throw new JSONException("不是对象");
        return (JSONObject) v;
    }

    public Object remove(int i) {
        return (i >= 0 && i < list.size()) ? list.remove(i) : null;
    }

    public Object get(int i) throws JSONException {
        if (i < 0 || i >= list.size()) throw new JSONException("下标越界");
        return list.get(i);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        write(sb);
        return sb.toString();
    }

    void write(StringBuilder sb) {
        sb.append('[');
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            JSONObject.value(sb, list.get(i));
        }
        sb.append(']');
    }
}
