package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.ref.Ref;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.List;

/**
 * 音效：包装原厂 {@code com.xiaofei.sound_effects}。
 *
 * 该类由 EchoService 持有（EchoService.access$200 返回它），
 * 内部真实使用 {@code android.media.audiofx} 的 Equalizer / BassBoost /
 * LoudnessEnhancer。实测方法签名（见 tools/sig.py 输出）：
 *
 *   boolean Get_Eq_Enable()          void Set_Eq_Enable(boolean)
 *   HashMap Get_Eq_Bands()           void Set_Eq_BandLevel(short, short)
 *   List    Get_Eq_Preset_List()     void Set_Eq_Preset(String)
 *   boolean Get_Bass_Enable()        void Set_Bass_Enable(boolean)
 *   short   Get_Bass_Strength()      void Set_Bass_Strength(short)
 *   boolean Get_Loudness_Enable()    void Set_Loudness_Enable(boolean)
 *   float   Get_Loudness_Gain()      void Set_Loudness_Gain(int)
 *   HashMap Get_Config()             void init()
 *
 * 获取实例：EchoService 的字段，或 new sound_effects(Context)。
 * 优先从 EasyPlayer/服务里挖，挖不到就自己 new（需要 Context）。
 */
public final class SoundAgent {

    private static final String CLS = "com.xiaofei.sound_effects";
    private static Object inst = null;
    private static boolean probed = false;

    private SoundAgent() { }

    /** 取 sound_effects 实例 */
    public static synchronized Object fx() {
        if (inst != null) return inst;
        Class<?> c = Ref.cls(CLS);
        if (c == null) return null;

        // 路线 1：EchoService 可能是静态持有者，先找静态字段
        Object o = Ref.getStatic(c, "mInstance");
        if (o != null) {
            inst = o;
            return o;
        }
        // 路线 2：自己 new 一个（构造器收 Context）
        Object ctx = Volume.ContextHolder.get();
        if (ctx != null) {
            try {
                java.lang.reflect.Constructor<?> ctor =
                        c.getDeclaredConstructor(Class.forName("android.content.Context"));
                ctor.setAccessible(true);
                Object created = ctor.newInstance(ctx);
                Ref.call(created, "init");
                inst = created;
                L.i("sound_effects 自行实例化成功");
                return created;
            } catch (Throwable t) {
                L.w("实例化 sound_effects 失败: " + t.getMessage());
            }
        }
        return null;
    }

    public static boolean available() {
        if (!probed) {
            probed = true;
            boolean ok = fx() != null;
            L.i("音效可用=" + ok);
        }
        return inst != null;
    }

    private static String extractPresetName(String raw) {
        if (raw == null) return "";
        int nm = raw.indexOf("Name=");
        if (nm >= 0) {
            int end = raw.indexOf(',', nm + 5);
            if (end < 0) end = raw.indexOf('}', nm + 5);
            return (end > nm + 5 ? raw.substring(nm + 5, end) : raw.substring(nm + 5)).trim();
        }
        return raw.trim();
    }

    private static String mapCnPresetToEn(String p) {
        if ("正常".equals(p) || "标准".equals(p) || "默认".equals(p)) return "Normal";
        if ("流行".equals(p)) return "Pop";
        if ("摇滚".equals(p)) return "Rock";
        if ("爵士".equals(p)) return "Jazz";
        if ("古典".equals(p)) return "Classical";
        if ("民谣".equals(p)) return "Folk";
        if ("舞曲".equals(p)) return "Dance";
        if ("重金属".equals(p) || "重低音".equals(p) || "低音".equals(p)) return "Heavy Metal";
        if ("平直".equals(p) || "原声".equals(p)) return "Flat";
        if ("嘻哈".equals(p)) return "Hip Hop";
        return p;
    }

    /** 将名称或下标解析为 Set_Eq_Preset(short) 所需的预设下标 */
    private static short resolvePresetIndex(Object fx, String p) {
        try {
            return (short) Integer.parseInt(p);
        } catch (NumberFormatException ignore) { }
        String mapped = mapCnPresetToEn(p);
        Object presets = Ref.call(fx, "Get_Eq_Preset_List");
        if (presets instanceof List) {
            List<?> list = (List<?>) presets;
            for (int i = 0; i < list.size(); i++) {
                String s = String.valueOf(list.get(i));
                String name = s;
                int nm = s.indexOf("Name=");
                if (nm >= 0) {
                    int end = s.indexOf(',', nm + 5);
                    if (end < 0) end = s.indexOf('}', nm + 5);
                    name = (end > nm + 5 ? s.substring(nm + 5, end) : s.substring(nm + 5)).trim();
                }
                if (name.equalsIgnoreCase(p) || s.equalsIgnoreCase(p)
                        || name.equalsIgnoreCase(mapped) || s.equalsIgnoreCase(mapped)) {
                    int pm = s.indexOf("Preset=");
                    if (pm >= 0) {
                        int pend = s.indexOf(',', pm + 7);
                        if (pend < 0) pend = s.indexOf('}', pm + 7);
                        try {
                            String num = (pend > pm + 7 ? s.substring(pm + 7, pend) : s.substring(pm + 7)).trim();
                            return (short) Integer.parseInt(num);
                        } catch (NumberFormatException ignore) { }
                    }
                    return (short) i;
                }
            }
        }
        return 0;
    }

    /** 判断 Get_Eq_Bands() 是否返回毫贝刻度（±1500，对应 UI ±150 * 0.1dB） */
    private static boolean isMillibelScale(Object bands) {
        if (!(bands instanceof java.util.Map)) return false;
        for (Object val : ((java.util.Map<?, ?>) bands).values()) {
            if (val instanceof Number && Math.abs(((Number) val).intValue()) >= 500) {
                return true;
            }
            if (val instanceof List) {
                List<?> list = (List<?>) val;
                for (int i = 0; i < list.size(); i++) {
                    Object item = list.get(i);
                    if (item instanceof Number && Math.abs(((Number) item).intValue()) >= 500) {
                        return true;
                    }
                    if (item instanceof java.util.Map) {
                        for (java.util.Map.Entry<?, ?> be : ((java.util.Map<?, ?>) item).entrySet()) {
                            String bk = String.valueOf(be.getKey()).toLowerCase(java.util.Locale.US);
                            if (be.getValue() instanceof Number
                                    && (bk.contains("level") || bk.contains("gain"))
                                    && Math.abs(((Number) be.getValue()).intValue()) >= 500) {
                                return true;
                            }
                        }
                    }
                }
            }
        }
        return false;
    }

    /** 汇总当前音效配置 */
    public static JSONObject config() {
        JSONObject d = J.obj();
        Object fx = fx();
        if (fx == null) {
            J.put(d, "available", false);
            return d;
        }
        J.put(d, "available", true);

        Object eqOn = Ref.call(fx, "Get_Eq_Enable");
        J.put(d, "eqEnabled", eqOn instanceof Boolean && ((Boolean) eqOn).booleanValue());

        Object bands = Ref.call(fx, "Get_Eq_Bands");
        JSONArray arr = new JSONArray();
        if (bands instanceof java.util.Map) {
            java.util.Map<?, ?> m = (java.util.Map<?, ?>) bands;
            // 识别最大绝对刻度，判断原厂返回的是毫贝 (-1500..1500) 还是 0.1dB (-100..100)
            int maxAbs = 0;
            java.util.List<?> bandList = null;
            for (java.util.Map.Entry<?, ?> e : m.entrySet()) {
                Object val = e.getValue();
                if (val instanceof java.util.List) {
                    bandList = (java.util.List<?>) val;
                } else if (val instanceof Number) {
                    int av = Math.abs(((Number) val).intValue());
                    if (av > maxAbs) maxAbs = av;
                }
            }
            if (bandList != null) {
                for (int i = 0; i < bandList.size(); i++) {
                    Object item = bandList.get(i);
                    int lv = 0;
                    if (item instanceof java.util.Map) {
                        java.util.Map<?, ?> bm = (java.util.Map<?, ?>) item;
                        Number picked = null;
                        for (java.util.Map.Entry<?, ?> be : bm.entrySet()) {
                            String bk = String.valueOf(be.getKey()).toLowerCase(java.util.Locale.US);
                            if (be.getValue() instanceof Number && (bk.contains("level") || bk.contains("gain"))) {
                                picked = (Number) be.getValue();
                                break;
                            }
                        }
                        if (picked == null) {
                            for (java.util.Map.Entry<?, ?> be : bm.entrySet()) {
                                String bk = String.valueOf(be.getKey()).toLowerCase(java.util.Locale.US);
                                if (be.getValue() instanceof Short && !bk.contains("band") && !bk.contains("idx") && !bk.contains("index")) {
                                    picked = (Number) be.getValue();
                                    break;
                                }
                            }
                        }
                        if (picked != null) lv = picked.intValue();
                    } else if (item instanceof Number) {
                        lv = ((Number) item).intValue();
                    }
                    if (maxAbs >= 500) lv = Math.round(lv / 10f);
                    arr.put(lv);
                }
            } else {
                // 兼容平铺 integer-key Map
                java.util.TreeMap<Integer, Integer> sorted = new java.util.TreeMap<Integer, Integer>();
                for (java.util.Map.Entry<?, ?> e : m.entrySet()) {
                    try {
                        int k = Integer.parseInt(String.valueOf(e.getKey()));
                        int v = e.getValue() instanceof Number
                                ? ((Number) e.getValue()).intValue() : 0;
                        sorted.put(Integer.valueOf(k), Integer.valueOf(v));
                    } catch (Throwable ignore) { }
                }
                for (java.util.Map.Entry<Integer, Integer> e : sorted.entrySet()) {
                    arr.put(e.getValue().intValue());
                }
            }
        }
        J.put(d, "bands", arr);

        Object presets = Ref.call(fx, "Get_Eq_Preset_List");
        String curPreset = "";
        Object savedPreset = ConfigAgent.get("sound.eq.preset");
        if (savedPreset != null) curPreset = String.valueOf(savedPreset).trim();
        // 优先尝试从底层 Equalizer.getCurrentPreset() 读取实时预设名
        try {
            java.lang.reflect.Field fEq = fx.getClass().getDeclaredField("mEqualizer");
            fEq.setAccessible(true);
            Object eq = fEq.get(fx);
            if (eq != null) {
                Object piObj = eq.getClass().getMethod("getCurrentPreset").invoke(eq);
                if (piObj instanceof Number && presets instanceof List) {
                    int pi = ((Number) piObj).intValue();
                    List<?> plist = (List<?>) presets;
                    if (pi >= 0 && pi < plist.size()) {
                        String pn = extractPresetName(String.valueOf(plist.get(pi)));
                        if (!pn.isEmpty()) curPreset = pn;
                    }
                }
            }
        } catch (Throwable ignore) { }
        J.put(d, "preset", curPreset);
        if (presets instanceof List) {
            JSONArray pa = new JSONArray();
            for (Object p : (List<?>) presets) pa.put(String.valueOf(p));
            J.put(d, "presets", pa);
        }

        Object bassOn = Ref.call(fx, "Get_Bass_Enable");
        J.put(d, "bassEnabled", bassOn instanceof Boolean && ((Boolean) bassOn).booleanValue());
        Object bassStr = Ref.call(fx, "Get_Bass_Strength");
        J.put(d, "bassStrength", bassStr instanceof Number ? ((Number) bassStr).intValue() : -1);

        Object loudOn = Ref.call(fx, "Get_Loudness_Enable");
        J.put(d, "loudnessEnabled", loudOn instanceof Boolean && ((Boolean) loudOn).booleanValue());
        Object loudGain = Ref.call(fx, "Get_Loudness_Gain");
        J.put(d, "loudnessGain", loudGain instanceof Number ? ((Number) loudGain).intValue() : -1);

        return d;
    }

    // ---------------- op 注册 ----------------

    public static void install(OpRouter r) {
        r.register("sound.eq.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return J.ok("", config());
            }
        });
        r.register("sound.sq.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return J.ok("", config());
            }
        });

        r.register("sound.eq.enable", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                Object fx = fx();
                if (fx == null) return J.err("", "E_NO_SOUND", "音效模块不可用");
                boolean on = args.optBoolean("on", true);
                Ref.call(fx, "Set_Eq_Enable", Boolean.valueOf(on));
                ConfigAgent.set("sound.eq.enabled", Boolean.valueOf(on));
                return J.ok("");
            }
        });

        r.register("sound.eq.preset", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                Object fx = fx();
                if (fx == null) return J.err("", "E_NO_SOUND", "音效模块不可用");
                String p = args.optString("preset", "").trim();
                if (p.isEmpty()) return J.err("", "E_BAD_ARG", "缺少 preset");
                short presetIdx = resolvePresetIndex(fx, p);
                try {
                    Object eqOn = Ref.call(fx, "Get_Eq_Enable");
                    if (!(eqOn instanceof Boolean) || !((Boolean) eqOn).booleanValue()) {
                        Ref.call(fx, "Set_Eq_Enable", Boolean.TRUE);
                    }
                    try {
                        fx.getClass().getMethod("Set_Eq_Preset", short.class)
                                .invoke(fx, Short.valueOf(presetIdx));
                    } catch (NoSuchMethodException nsme) {
                        fx.getClass().getMethod("Set_Eq_Preset", String.class).invoke(fx, p);
                    }
                    String savedName = p;
                    Object plistObj = Ref.call(fx, "Get_Eq_Preset_List");
                    if (plistObj instanceof List) {
                        List<?> plist = (List<?>) plistObj;
                        if (presetIdx >= 0 && presetIdx < plist.size()) {
                            String pn = extractPresetName(String.valueOf(plist.get(presetIdx)));
                            if (!pn.isEmpty()) savedName = pn;
                        }
                    }
                    ConfigAgent.set("sound.eq.preset", savedName);
                    return J.ok("", config());
                } catch (Throwable t) {
                    Throwable c = t.getCause() != null ? t.getCause() : t;
                    return J.err("", "E_NO_API", c.getMessage() != null ? c.getMessage() : String.valueOf(c));
                }
            }
        });

        r.register("sound.eq.band", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                Object fx = fx();
                if (fx == null) return J.err("", "E_NO_SOUND", "音效模块不可用");
                int band = args.optInt("band", -1);
                int level = args.optInt("level", 0);
                if (band < 0 || band > 9) return J.err("", "E_BAD_ARG", "band 需 0-9");
                if (level < -1500) level = -1500;
                if (level > 1500) level = 1500;
                // 若前端传入 -100..100 (0.1dB) 而设备 EQ 量程为毫贝 (±1500)，自动换算 ×10
                Object bands = Ref.call(fx, "Get_Eq_Bands");
                if (isMillibelScale(bands) && Math.abs(level) <= 150) {
                    level *= 10;
                }
                // Set_Eq_BandLevel(short, short)
                try {
                    fx.getClass().getMethod("Set_Eq_BandLevel", short.class, short.class)
                            .invoke(fx, Short.valueOf((short) band), Short.valueOf((short) level));
                    ConfigAgent.set("sound.eq.preset", "");
                    return J.ok("");
                } catch (Throwable t) {
                    return J.err("", "E_NO_API", t.getMessage());
                }
            }
        });

        r.register("sound.bass.enable", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                Object fx = fx();
                if (fx == null) return J.err("", "E_NO_SOUND", "音效模块不可用");
                boolean on = args.optBoolean("on", true);
                Ref.call(fx, "Set_Bass_Enable", Boolean.valueOf(on));
                ConfigAgent.set("sound.bass.enabled", Boolean.valueOf(on));
                return J.ok("");
            }
        });

        r.register("sound.bass.strength", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                Object fx = fx();
                if (fx == null) return J.err("", "E_NO_SOUND", "音效模块不可用");
                int s = args.optInt("strength", -1);
                if (s < 0) return J.err("", "E_BAD_ARG", "缺少 strength");
                if (s > 1000) s = 1000;
                try {
                    Object bassOn = Ref.call(fx, "Get_Bass_Enable");
                    if (!(bassOn instanceof Boolean) || !((Boolean) bassOn).booleanValue()) {
                        Ref.call(fx, "Set_Bass_Enable", Boolean.TRUE);
                    }
                    fx.getClass().getMethod("Set_Bass_Strength", short.class)
                            .invoke(fx, Short.valueOf((short) s));
                    ConfigAgent.set("sound.bass.enabled", Boolean.TRUE);
                    ConfigAgent.set("sound.bass.strength", Integer.valueOf(s));
                    return J.ok("", config());
                } catch (Throwable t) {
                    return J.err("", "E_NO_API", t.getMessage());
                }
            }
        });

        r.register("sound.loudness.enable", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                Object fx = fx();
                if (fx == null) return J.err("", "E_NO_SOUND", "音效模块不可用");
                boolean on = args.optBoolean("on", true);
                Ref.call(fx, "Set_Loudness_Enable", Boolean.valueOf(on));
                ConfigAgent.set("sound.loudness.enabled", Boolean.valueOf(on));
                return J.ok("");
            }
        });

        r.register("sound.loudness.gain", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                Object fx = fx();
                if (fx == null) return J.err("", "E_NO_SOUND", "音效模块不可用");
                int g = args.optInt("gain", -1);
                if (g < 0) return J.err("", "E_BAD_ARG", "缺少 gain");
                if (g > 2000) g = 2000;
                try {
                    Object loudOn = Ref.call(fx, "Get_Loudness_Enable");
                    if (!(loudOn instanceof Boolean) || !((Boolean) loudOn).booleanValue()) {
                        Ref.call(fx, "Set_Loudness_Enable", Boolean.TRUE);
                    }
                    fx.getClass().getMethod("Set_Loudness_Gain", int.class)
                            .invoke(fx, Integer.valueOf(g));
                    ConfigAgent.set("sound.loudness.enabled", Boolean.TRUE);
                    ConfigAgent.set("sound.loudness.gain", Integer.valueOf(g));
                    return J.ok("", config());
                } catch (Throwable t) {
                    return J.err("", "E_NO_API", t.getMessage());
                }
            }
        });
    }
}
