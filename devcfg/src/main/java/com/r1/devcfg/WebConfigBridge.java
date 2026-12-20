package com.r1.devcfg;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 读写老汪配置消费层（WebConfig / music_config.ini）。
 *
 * ── 为什么必须有这一层 ──────────────────────────────────────
 * EchoHub 侧 ConfigAgent 把配置存在 player 进程的 config.json，
 * 但 device 进程挂进 pipeline 的 10 个 Phicomm*Handler（AI / 天气 /
 * HA / 音乐源）全部从 device 进程自己的 {@code WebConfig.load(ctx)} 读取。
 * 缺少这一桥时，UI 上保存的所有配置对语音引擎完全不可见。
 *
 * 这里同时支持两条路径：
 *   1. 包内有 {@code WebConfig} 类（真机 MOD 包）：直接调 {@code load/setter/save}，
 *      保证内存单例与 {@code music_config.ini} 同步生效；
 *   2. 包内没有 {@code WebConfig}（桌面单测 / 纯原厂底包）：直接读写
 *      {@code filesDir/music_config.ini}，不报错、不丢配置。
 */
final class WebConfigBridge {

    static final String CLS_WEB_CONFIG = "com.phicomm.speaker.device.custom.config.WebConfig";
    private static final String FILE_NAME = "music_config.ini";

    private WebConfigBridge() { }

    static boolean hasWebConfigClass() {
        return Ref.cls(CLS_WEB_CONFIG) != null;
    }

    static JSONObject read(Object ctx) {
        JSONObject out = J.obj();
        Class<?> cls = Ref.cls(CLS_WEB_CONFIG);
        if (cls != null && ctx != null) {
            try {
                Object wc = Ref.callStatic(cls, "load", ctx);
                if (wc != null) {
                    J.put(out, "source", "WebConfig");
                    J.put(out, "values", readViaReflection(wc));
                    return out;
                }
            } catch (Throwable t) {
                L.w("[webcfg] WebConfig.load 失败: " + t.getMessage());
            }
        }
        J.put(out, "source", "ini");
        J.put(out, "values", readIni(ctx));
        return out;
    }

    static JSONObject write(Object ctx, JSONObject values) {
        JSONObject out = J.obj();
        if (values == null || values.length() == 0) {
            J.put(out, "applied", Integer.valueOf(0));
            J.put(out, "saved", Boolean.TRUE);
            return out;
        }

        // 同步语音网关配置 (gateway_prefs + saveRecognizerRecording)
        VoiceGateway.writeConfig(ctx, values);

        Class<?> cls = Ref.cls(CLS_WEB_CONFIG);
        if (cls != null && ctx != null) {
            try {
                Method loadM = findStaticCtxMethod(cls, "load");
                if (loadM != null) {
                    Object wc = loadM.invoke(null, ctx);
                    if (wc != null) {
                        int n = applyToWebConfig(wc, values);
                        Method saveM = findCtxMethod(cls, "save");
                        if (saveM != null) saveM.invoke(wc, ctx);
                        J.put(out, "source", "WebConfig");
                        J.put(out, "applied", Integer.valueOf(n));
                        J.put(out, "saved", Boolean.TRUE);
                        L.i("[webcfg] WebConfig 已同步 " + n + " 项并落盘");
                        return out;
                    }
                }
            } catch (Throwable t) {
                Throwable c = t.getCause() != null ? t.getCause() : t;
                L.w("[webcfg] WebConfig 写入失败，退回 ini: " + c.getMessage());
            }
        }

        int n = writeIni(ctx, values);
        J.put(out, "source", "ini");
        J.put(out, "applied", Integer.valueOf(n));
        J.put(out, "saved", Boolean.valueOf(n >= 0));
        return out;
    }

    // ---------------- WebConfig 反射读写 ----------------

    private static JSONObject readViaReflection(Object wc) {
        JSONObject v = J.obj();
        putStr(v, "ai_enabled", String.valueOf(Ref.callBool(wc, "isAiEnabled")));
        putStr(v, "ai_provider", str(Ref.call(wc, "getAiProvider")));
        putStr(v, "ai_base_url", str(Ref.call(wc, "getAiBaseUrl")));
        putStr(v, "ai_api_key", str(Ref.call(wc, "getAiApiKey")));
        putStr(v, "ai_model", str(Ref.call(wc, "getAiModel")));
        putStr(v, "ai_temperature", str(Ref.call(wc, "getAiTemperature")));
        putStr(v, "ai_max_tokens", str(Ref.call(wc, "getAiMaxTokens")));
        putStr(v, "ai_prompt", str(Ref.call(wc, "getAiPrompt")));
        putStr(v, "ai_backup_base_url", str(Ref.call(wc, "getAiBackupBaseUrl")));
        putStr(v, "ai_backup_api_key", str(Ref.call(wc, "getAiBackupApiKey")));
        putStr(v, "ai_backup_model", str(Ref.call(wc, "getAiBackupModel")));
        putStr(v, "ha_url", str(Ref.call(wc, "getHaUrl")));
        putStr(v, "ha_token", str(Ref.call(wc, "getHaToken")));
        putStr(v, "ha_agent", str(Ref.call(wc, "getHaAgent")));
        putStr(v, "qweather_url", str(Ref.call(wc, "getQweatherUrl")));
        putStr(v, "qweather_token", str(Ref.call(wc, "getQweatherToken")));
        putStr(v, "qw_city", str(Ref.call(wc, "getQwCity")));
        putStr(v, "qw_kid", str(Ref.call(wc, "getQwKid")));
        putStr(v, "qw_project_id", str(Ref.call(wc, "getQwProjectId")));
        putStr(v, "qw_iss", str(Ref.call(wc, "getQwIss")));
        putStr(v, "qw_private_key_path", str(Ref.call(wc, "getQwPrivateKeyPath")));
        putStr(v, "api_url", str(Ref.call(wc, "getApiUrl")));
        putStr(v, "cookie", str(Ref.call(wc, "getCookie")));
        putStr(v, "qq_api_url", str(Ref.call(wc, "getQqApiUrl")));
        putStr(v, "qq_cookie", str(Ref.call(wc, "getQqCookie")));
        putStr(v, "nd_url", str(Ref.call(wc, "getNdUrl")));
        putStr(v, "nd_user", str(Ref.call(wc, "getNdUser")));
        putStr(v, "nd_pass", str(Ref.call(wc, "getNdPass")));
        putStr(v, "nd_bitrate", str(Ref.call(wc, "getNdBitrate")));
        putStr(v, "music_order", str(Ref.call(wc, "getMusicOrder")));
        putStr(v, "wakeup_sens_offset", str(Ref.call(wc, "getWakeupSensOffset")));
        return v;
    }

    private static int applyToWebConfig(Object wc, JSONObject vals) {
        int n = 0;
        if (vals.has("ai_enabled")) { n += setBool(wc, "setAiEnabled", vals.opt("ai_enabled")); }
        if (vals.has("ai_provider")) { n += setStr(wc, "setAiProvider", vals.optString("ai_provider", "")); }
        if (vals.has("ai_base_url")) { n += setStr(wc, "setAiBaseUrl", vals.optString("ai_base_url", "")); }
        if (vals.has("ai_api_key")) { n += setStr(wc, "setAiApiKey", vals.optString("ai_api_key", "")); }
        if (vals.has("ai_model")) { n += setStr(wc, "setAiModel", vals.optString("ai_model", "")); }
        if (vals.has("ai_temperature")) { n += setFloat(wc, "setAiTemperature", vals.opt("ai_temperature"), 0.7f); }
        if (vals.has("ai_max_tokens")) { n += setInt(wc, "setAiMaxTokens", vals.opt("ai_max_tokens"), 1024); }
        if (vals.has("ai_prompt")) { n += setStr(wc, "setAiPrompt", vals.optString("ai_prompt", "")); }
        if (vals.has("ai_backup_base_url")) { n += setStr(wc, "setAiBackupBaseUrl", vals.optString("ai_backup_base_url", "")); }
        if (vals.has("ai_backup_api_key")) { n += setStr(wc, "setAiBackupApiKey", vals.optString("ai_backup_api_key", "")); }
        if (vals.has("ai_backup_model")) { n += setStr(wc, "setAiBackupModel", vals.optString("ai_backup_model", "")); }
        if (vals.has("ha_url")) { n += setStr(wc, "setHaUrl", vals.optString("ha_url", "")); }
        if (vals.has("ha_token")) { n += setStr(wc, "setHaToken", vals.optString("ha_token", "")); }
        if (vals.has("ha_agent")) { n += setStr(wc, "setHaAgent", vals.optString("ha_agent", "")); }
        if (vals.has("qweather_url")) { n += setStr(wc, "setQweatherUrl", vals.optString("qweather_url", "")); }
        if (vals.has("qweather_token")) { n += setStr(wc, "setQweatherToken", vals.optString("qweather_token", "")); }
        if (vals.has("qw_city")) { n += setStr(wc, "setQwCity", vals.optString("qw_city", "")); }
        if (vals.has("qw_kid")) { n += setStr(wc, "setQwKid", vals.optString("qw_kid", "")); }
        if (vals.has("qw_project_id")) { n += setStr(wc, "setQwProjectId", vals.optString("qw_project_id", "")); }
        if (vals.has("qw_iss")) { n += setStr(wc, "setQwIss", vals.optString("qw_iss", "")); }
        if (vals.has("qw_private_key_path")) { n += setStr(wc, "setQwPrivateKeyPath", vals.optString("qw_private_key_path", "")); }
        if (vals.has("api_url")) { n += setStr(wc, "setApiUrl", vals.optString("api_url", "")); }
        if (vals.has("cookie")) { n += setStr(wc, "setCookie", vals.optString("cookie", "")); }
        if (vals.has("qq_api_url")) { n += setStr(wc, "setQqApiUrl", vals.optString("qq_api_url", "")); }
        if (vals.has("qq_cookie")) { n += setStr(wc, "setQqCookie", vals.optString("qq_cookie", "")); }
        if (vals.has("nd_url")) { n += setStr(wc, "setNdUrl", vals.optString("nd_url", "")); }
        if (vals.has("nd_user")) { n += setStr(wc, "setNdUser", vals.optString("nd_user", "")); }
        if (vals.has("nd_pass")) { n += setStr(wc, "setNdPass", vals.optString("nd_pass", "")); }
        if (vals.has("nd_bitrate")) { n += setInt(wc, "setNdBitrate", vals.opt("nd_bitrate"), 192); }
        if (vals.has("music_order")) { n += setStr(wc, "setMusicOrder", vals.optString("music_order", "")); }
        if (vals.has("wakeup_sens_offset")) { n += setFloat(wc, "setWakeupSensOffset", vals.opt("wakeup_sens_offset"), 0f); }
        if (vals.has("bass_boost")) { n += setBool(wc, "setBassBoost", vals.opt("bass_boost")); }
        if (vals.has("ambient_light")) { n += setBool(wc, "setAmbientLight", vals.opt("ambient_light")); }
        if (vals.has("bluetooth")) { n += setBool(wc, "setBluetooth", vals.opt("bluetooth")); }
        return n;
    }

    private static int setStr(Object wc, String method, String val) {
        try {
            Method m = wc.getClass().getMethod(method, String.class);
            m.setAccessible(true);
            m.invoke(wc, val == null ? "" : val);
            return 1;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int setBool(Object wc, String method, Object val) {
        boolean b = val instanceof Boolean
                ? ((Boolean) val).booleanValue()
                : ("true".equalsIgnoreCase(String.valueOf(val)) || "1".equals(String.valueOf(val)));
        try {
            Method m = wc.getClass().getMethod(method, boolean.class);
            m.setAccessible(true);
            m.invoke(wc, Boolean.valueOf(b));
            return 1;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int setInt(Object wc, String method, Object val, int def) {
        int v = def;
        if (val instanceof Number) v = ((Number) val).intValue();
        else if (val != null) {
            try { v = Integer.parseInt(String.valueOf(val).trim()); } catch (Throwable ignore) { }
        }
        try {
            Method m = wc.getClass().getMethod(method, int.class);
            m.setAccessible(true);
            m.invoke(wc, Integer.valueOf(v));
            return 1;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int setFloat(Object wc, String method, Object val, float def) {
        float v = def;
        if (val instanceof Number) v = ((Number) val).floatValue();
        else if (val != null) {
            try { v = Float.parseFloat(String.valueOf(val).trim()); } catch (Throwable ignore) { }
        }
        try {
            Method m = wc.getClass().getMethod(method, float.class);
            m.setAccessible(true);
            m.invoke(wc, Float.valueOf(v));
            return 1;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static Method findStaticCtxMethod(Class<?> cls, String name) {
        for (Method m : cls.getMethods()) {
            if (!name.equals(m.getName())) continue;
            if (m.getParameterTypes().length == 1) return m;
        }
        return null;
    }

    private static Method findCtxMethod(Class<?> cls, String name) {
        for (Method m : cls.getMethods()) {
            if (!name.equals(m.getName())) continue;
            if (m.getParameterTypes().length == 1) return m;
        }
        return null;
    }

    // ---------------- INI 兜底（无 WebConfig 类 / 桌面单测） ----------------

    private static File iniFile(Object ctx) {
        File dir = null;
        if (ctx != null) {
            try {
                Object f = ctx.getClass().getMethod("getFilesDir").invoke(ctx);
                if (f instanceof File) dir = (File) f;
            } catch (Throwable ignore) { }
        }
        if (dir == null) dir = new File(System.getProperty("java.io.tmpdir", "/tmp"));
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, FILE_NAME);
    }

    private static JSONObject readIni(Object ctx) {
        JSONObject v = J.obj();
        File f = iniFile(ctx);
        if (!f.exists()) return v;
        try {
            String raw = readFile(f);
            String[] lines = raw.split("\\r?\\n");
            for (int i = 0; i < lines.length; i++) {
                String ln = lines[i].trim();
                if (ln.isEmpty() || ln.startsWith("#") || ln.startsWith("[")) continue;
                int eq = ln.indexOf('=');
                if (eq <= 0) continue;
                String k = ln.substring(0, eq).trim();
                String val = ln.substring(eq + 1).trim();
                J.put(v, k, val);
            }
        } catch (Throwable ignore) { }
        return v;
    }

    private static synchronized int writeIni(Object ctx, JSONObject vals) {
        File f = iniFile(ctx);
        Map<String, String> map = new LinkedHashMap<String, String>();
        JSONObject old = readIni(ctx);
        Iterator<?> oit = old.keys();
        while (oit.hasNext()) {
            String k = String.valueOf(oit.next());
            map.put(k, old.optString(k, ""));
        }
        int n = 0;
        Iterator<?> it = vals.keys();
        while (it.hasNext()) {
            String k = String.valueOf(it.next());
            Object raw = vals.opt(k);
            map.put(k, raw == null || raw == JSONObject.NULL ? "" : String.valueOf(raw));
            n++;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("[Music]\n");
        for (Map.Entry<String, String> e : map.entrySet()) {
            String cleanVal = e.getValue() == null ? "" : e.getValue().replace('\r', ' ').replace('\n', ' ');
            sb.append(e.getKey()).append(" = ").append(cleanVal).append('\n');
        }
        File tmp = new File(f.getPath() + ".tmp");
        try {
            FileOutputStream fos = new FileOutputStream(tmp);
            try {
                fos.write(sb.toString().getBytes("UTF-8"));
                fos.flush();
            } finally {
                fos.close();
            }
            if (!tmp.renameTo(f)) {
                if (f.exists()) f.delete();
                if (!tmp.renameTo(f)) return -1;
            }
            return n;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String readFile(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            in.close();
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static void putStr(JSONObject o, String k, String v) {
        J.put(o, k, v == null ? "" : v);
    }
}
