package com.r1.devcfg;

import org.json.JSONObject;

/**
 * 原厂类名/指令名/sp 文件的**运行时**清单。
 *
 * 数据来源：devcfg/tools/gen_app_classes.py 扫原厂 APK 的字符串池，
 * 同一份数据出两个副本：assets/app_classes.json（人看/备查）和
 * AppClassesData.JSON（Java 常量，编进 dex）。运行时只读后者。
 *
 * 为什么不用 assets：D8 只吃 .class，resources 目录里的 json 不会进 dex
 * （踩过：dex 里搜不到 ACT_PHICOMM_*）。Java 字符串常量零 IO、零 AssetManager，
 * 桌面测试也能直接读到。
 *
 * JSON 解析失败时回落到 DEFAULT_* —— 那是当前 V[IP] 实测过的值。
 */
public final class AppClasses {

    // ---- 当前实测（原厂 V[IP]，2026-11-21）----
    public static final String APP            = "com.phicomm.speaker.device.ExampleApp";
    public static final String SETTING_HANDLER =
            "com.phicomm.speaker.device.custom.setting.PhicommSettingHandler";
    public static final String API_MANAGER    =
            "com.phicomm.speaker.device.custom.api.CustomApiManager";
    public static final String ENGINE_INIT    =
            "com.phicomm.speaker.device.ui.ExampleANTEngineInitializer";
    public static final String WINDOWS_SERVICE =
            "com.phicomm.speaker.device.ui.service.WindowsService";
    public static final String ENGINE         = "com.unisound.vui.engine.ANTEngine";

    private static JSONObject data;
    private static boolean loaded;

    private AppClasses() { }

    private static synchronized JSONObject data() {
        if (loaded) return data;
        loaded = true;
        try {
            data = new JSONObject(AppClassesData.JSON);
            L.i("类名映射已载入");
        } catch (Throwable t) {
            L.w("类名映射解析失败，用内置名字: " + t.getMessage());
            data = null;
        }
        return data;
    }

    /** 取映射后的类名；JSON 里没有就用 fallback */
    public static String cls(String jsonKey, String fallback) {
        JSONObject d = data();
        if (d == null) return fallback;
        try {
            JSONObject cs = d.optJSONObject("classes");
            if (cs == null) return fallback;
            // 值是布尔（类是否存在）；我们真正要的是"类名"，所以直接回 jsonKey。
            // ★ 别改成 optString 取名字 —— 曾经把 "true" 当类名返回过（踩过）。
            if (cs.optBoolean(jsonKey, false)) return jsonKey;
            return fallback;
        } catch (Throwable t) {
            return fallback;
        }
    }

    public static String settingHandler() {
        return cls("com.phicomm.speaker.device.custom.setting.PhicommSettingHandler",
                SETTING_HANDLER);
    }

    public static String apiManager() {
        return cls("com.phicomm.speaker.device.custom.api.CustomApiManager", API_MANAGER);
    }

    /** 原厂支持的 ACT_PHICOMM_* 指令全集（只读展示用，实际由原厂决定认不认） */
    public static String[] orders() {
        JSONObject d = data();
        if (d == null) return new String[0];
        try {
            org.json.JSONArray a = d.optJSONArray("orders");
            if (a == null) return new String[0];
            String[] r = new String[a.length()];
            for (int i = 0; i < a.length(); i++) r[i] = String.valueOf(a.opt(i));
            return r;
        } catch (Throwable t) {
            return new String[0];
        }
    }

    /** 允许读写的 sp 白名单：防止 /cfg 接口变成任意文件读取 */
    public static boolean spAllowed(String name) {
        if (name == null || name.length() == 0) return false;
        JSONObject d = data();
        if (d == null) {
            // 没有清单时只放行当前已知的 7 个
            /* unicar_user_settings 是原厂用户设置的总入口：
             * 发音人 ttsModelType、设备名 nickName、唤醒词 main_wakeup_word /
             * effectiveWakeupword 全在这里。之前不在白名单里，
             * 导致「读不到实际生效值」—— 不是设备没有值，是被我们挡了。 */
            return "wakeupkeys".equals(name) || "onlinewakeup".equals(name)
                    || "music_schedule".equals(name) || "memo_ringtone_type".equals(name)
                    || "failed_msg".equals(name) || "systemResponese".equals(name)
                    || "processStatus".equals(name) || "unicar_user_settings".equals(name);
        }
        try {
            org.json.JSONArray a = d.optJSONArray("sp");
            if (a == null) return false;
            for (int i = 0; i < a.length(); i++) {
                if (name.equals(String.valueOf(a.opt(i)))) return true;
            }
        } catch (Throwable ignore) { }
        return false;
    }

    /** /caps 用的自述信息 */
    public static JSONObject describe() {
        JSONObject o = J.obj();
        J.put(o, "app", APP);
        // ★ 这里放的是「类名字符串」，不是「类是否存在」的布尔；
        //   别和 /caps 里的 order/api 布尔位搞混（踩过：桩里 optString 把它变成了 "true"）。
        J.put(o, "settingHandlerClass", settingHandler());
        J.put(o, "apiManagerClass", apiManager());
        J.put(o, "engineInit", ENGINE_INIT);
        J.put(o, "fromJson", data() != null);
        J.put(o, "orders", new org.json.JSONArray(java.util.Arrays.asList(orders())));
        return o;
    }
}
