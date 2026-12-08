package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.ref.Ref;
import org.json.JSONObject;

/**
 * 语音相关 op —— 对齐《三方图谱与新架构定稿》§4.3 的 P4 配置表。
 *
 * <pre>
 *   voice.wakeup.get/set    唤醒词（读真实生效值 + 合法性校验）
 *   voice.tone.set          音色（Edge / 讯飞双引擎）
 *   voice.tts.set           语音引擎与参数
 *   voice.tts.preview       试听（Edge / 讯飞）
 *   voice.asr.opt           自定义 ASR 选项
 *   gateway.get/set         自建语音网关（地址 + 密钥 + 引擎选择，无激活码）
 * </pre>
 *
 * ── 为什么单独建一个 Agent，而不是塞进 ConfigAgent ─────────────────
 *   ConfigAgent 是「通用键值存储」，它对每个 key 一视同仁。
 *   但语音这几项有**真正的业务语义**：
 *     · 唤醒词要校验（原厂有 isWakeupWordValid，长度/词性都有讲究）
 *     · 唤醒词要**读真实生效值**（原厂固件里跑着云知声四麦引擎，见 WakeupBridge）
 *     · 音色是**闭集枚举**（写错了网关那边直接 4xx）
 *   把这些做成专用 op，前端就不用知道"该写哪个 key、该不该校验"。
 *
 * ── 参考来源（都是验证过可用的实现）─────────────────────────────
 *   老汪面板 1.3.12 `/xf_config`：gw_url / sf_key / app_id / api_key /
 *     api_secret / edge_voice / xf_voice / tts_engine / chat_rounds
 *   老汪面板 `/gateway_toggle?on=1|0` → {on:true}
 *   老汪面板 `/preview_tts?engine=edge|xf&voice=&text=`（POST）→ 音频
 *   小智 WakeupBridge：原厂引擎唤醒时总线投 type=33554432，
 *     载荷 {"wakeupWord":"小讯小讯","wakeupType":1} → 这就是"真实生效值"
 *
 * ── 明确不做 ────────────────────────────────────────────────
 *   老汪的激活码体系（/do_activate、6h 心跳续期、activationOk 字节码校验）
 *   按定稿要求**全部不复刻**，本项目网关是纯配置下发。
 */
public final class VoiceAgent {

    /* ============================================================
     * 原厂发音人（不是网关音色！）
     * ------------------------------------------------------------
     * ★ 这一块之前放错了位置：把 Edge/讯飞音色当成「播报音色」摆在
     *   语音设置一级，其实那两个是**自建语音网关**里的 TTS 子项，
     *   网关开关关掉就毫无意义。
     *
     *   真正属于「原厂固件自己提供的能力」的发音人只有这 6 个，
     *   照抄小飞 r1_control.full.js 的实现（已线上验证可用）：
     *
     *     var o=[["萱萱","SWEET"],["小雯","FEMALE"],["糖糖","CHILDREN"],
     *            ["玲玲","LZL"],["小峰","MALE"],["天天","TIANTIAN"]]
     *     （按 e.ttsModelType 选中当前项）
     *     切换：sendAction(65536, 0, 2, value)
     *       → {type:"send_message",what:65536,arg1:0,arg2:2,obj:value}
     *
     *   what=65536 即 ACT_PHICOMM_CONFIG，arg1=0 / arg2=2 是「修改发音人」
     *   的子命令（音乐源是 arg2=4，同一套编码）。
     *
     *   老汪面板 1.3.12 的「声音与休眠」卡片里也是同一个下拉
     *   （`<select id='voice-select'><option value='FEMALE'>…`，
     *     `/set_voice?speaker=`），并且**和唤醒词放在同一组**——
     *   两者都是原厂固件能力，与网关无关。用户指出的正是这一点。
     * ============================================================ */
    public static final String[][] FACTORY_SPEAKERS = {
            {"SWEET",    "萱萱 · 甜美女声（出厂默认）"},
            {"FEMALE",   "小雯 · 标准女声"},
            {"CHILDREN", "糖糖 · 活泼童声"},
            {"LZL",      "玲玲 · 知性女声 (LZL)"},
            {"MALE",     "小峰 · 浑厚男声"},
            {"TIANTIAN", "天天 · 清亮男声（小飞独有）"},
    };

    /** 总线子命令：ACT_PHICOMM_CONFIG(65536) / arg1=0 / arg2=2 = 修改发音人 */
    public static final int BUS_CONFIG = 65536;
    public static final int BUS_CFG_SPEAKER = 2;
    public static final int BUS_CFG_MUSIC_SOURCE = 4;

    /** Edge TTS 中文音色白名单（与老汪面板下拉逐项一致）
     *  注：第一项空串在 UI 上表示「默认（晓晓）」，但设备侧存的是显式的
     *  zh-CN-XiaoxiaoNeural，所以校验时两者都算合法。 */
    private static final String[][] EDGE_VOICES = {
            {"", "默认（晓晓·女声）"},
            {"zh-CN-XiaoxiaoNeural", "晓晓·女声（显式）"},
            {"zh-CN-YunxiNeural", "云希·男声（年轻）"},
            {"zh-CN-YunjianNeural", "云健·男声（浑厚）"},
            {"zh-CN-XiaoyiNeural", "晓伊·女声（活泼）"},
            {"zh-CN-YunyangNeural", "云扬·男声（新闻）"},
            {"zh-CN-liaoning-XiaobeiNeural", "晓北·女声（东北）"},
            {"zh-CN-shaanxi-XiaoniNeural", "晓妮·女声（陕西）"},
    };

    /** 讯飞发音人白名单（老汪面板用的三个） */
    private static final String[][] XF_VOICES = {
            {"", "小燕·女声（默认）"},
            {"xiaoyu", "小宇·男声"},
            {"vixy", "小研·女声"},
            {"vinn", "小楠·男声"},
    };

    /** 最近一次从总线抓到的唤醒词（原厂引擎上报的真实值） */
    private static volatile String lastWakeWord = "";
    private static volatile long lastWakeAt = 0L;

    /**
     * 原厂出厂默认唤醒词。
     * 证据：原厂 DEX 内置的 ASR 测试用例就是
     *   {"recognition_result":"  小讯小讯  ","engine_mode":"wakeup",...}
     * 老汪面板 wakeup-word 输入框的默认 value 同样是「小讯小讯」。
     */
    public static final String FACTORY_DEFAULT_WAKEUP = "小讯小讯";

    /**
     * 原厂出厂默认发音人。
     * 依据：UserPerferenceUtil.getUserTTSModelType 内部是
     *       SP.get("ttsModelType", "SWEET")，默认值就是 SWEET；
     * 老汪面板 voice-select 的 selected 项也是 value='SWEET'。
     */
    public static final String FACTORY_DEFAULT_SPEAKER = "SWEET";

    /**
     * 总线抓到唤醒事件时由 {@code WakeupListener} 回调写入。
     * 这是「当前实际生效值」最权威的来源 —— 引擎自己报的。
     */
    public static void noteWakeWord(String word) {
        if (word == null || word.length() == 0) return;
        lastWakeWord = word;
        lastWakeAt = System.currentTimeMillis();
        L.i("VoiceAgent: 记录到实际唤醒词 = " + word);
    }

    /** 供其它模块查询（如事件推送） */
    public static String lastWakeWord() { return lastWakeWord; }

    private VoiceAgent() { }

    // ==================== 唤醒词 ====================

    /**
     * 校验唤醒词。先问原厂，原厂没有就退回本地规则。
     *
     * 原厂：com.phicomm.speaker.device.custom.api.CustomApiManager
     *       .isWakeupWordValid(String) —— 小飞/小智都复用过这个，
     *       比"长度 2~8"准得多（它会拦掉纯数字、纯符号、和已有词太像的）。
     */
    public static JSONObject checkWakeup(String word) {
        JSONObject d = J.obj();
        J.put(d, "word", word);

        if (word == null || word.length() == 0) {
            J.put(d, "ok", false);
            return J.err("", "E_BAD_ARG", "唤醒词不能为空", d);
        }

        // ① 原厂校验（device 进程里，走 18080 /api 反射）
        JSONObject q = J.obj();
        J.put(q, "m", "isWakeupWordValid");
        J.put(q, "args", J.put(J.obj(), "word", word));
        JSONObject r = DevProxy.forward("api.call", q);
        if (r != null && r.optBoolean("ok", false)) {
            JSONObject data = r.optJSONObject("data");
            Object ret = data == null ? null : data.opt("ret");
            if (ret instanceof Boolean) {
                boolean ok = ((Boolean) ret).booleanValue();
                J.put(d, "ok", ok);
                J.put(d, "source", "factory");
                if (!ok) return J.err("", "E_BAD_WORD", "原厂校验不通过（可能是纯数字/符号，或与已有词过近）", d);
                return J.ok("", d);
            }
        }

        // ② 退回本地规则：2~8 个字，且至少含中文或字母
        J.put(d, "source", "local");
        boolean ok = word.length() >= 2 && word.length() <= 8
                && word.matches(".*[\\u4e00-\\u9fa5A-Za-z].*");
        J.put(d, "ok", ok);
        if (!ok) return J.err("", "E_BAD_ARG", "唤醒词需 2~8 个字，且至少含一个汉字或字母", d);
        return J.ok("", d);
    }

    // ==================== 频道工具 ====================

    /** 内部读取休眠状态（dormant.toggle 翻转时要用，不走 WS 也不再解析 JSON） */
    static boolean isDormant() {
        return readDormant();
    }

    private static boolean readDormant() {
        JSONObject q = J.obj();
        J.put(q, "m", "getDormantStatus");
        JSONObject r1 = DevProxy.forward("api.call", q);
        if (r1 == null || !r1.optBoolean("ok", false)) return false;
        JSONObject data = r1.optJSONObject("data");
        Object ret = data == null ? null : data.opt("ret");
        if (ret == null || ret == JSONObject.NULL) return false;
        String s = String.valueOf(ret).trim();
        return "1".equals(s) || "true".equalsIgnoreCase(s);
    }

    private static int clamp(int v, int lo, int hi) {
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }

    private static JSONObject cfgGet(String key) {
        JSONObject out = J.obj();
        J.put(out, "key", key);
        J.put(out, "value", ConfigAgent.get(key));
        return out;
    }

    private static String cfgStr(String key, String def) {
        Object v = ConfigAgent.get(key);
        return v == null ? def : String.valueOf(v);
    }

    private static Object cfgRaw(String key) {
        return ConfigAgent.get(key);
    }

    private static void cfgPut(JSONObject vals) {
        ConfigAgent.setAll(vals);
    }

    // ==================== 注册 ====================

    public static void install(OpRouter r) {

        /* ---------- 唤醒词：读 ----------
         * 返回两组值，前端并排显示：
         *   saved  = 我们在本机配置里存的（用户的意图）
         *   actual = 原厂引擎真正在用的（总线上抓到的 / 原厂 SP 里的）
         * 定稿要求"显示当前实际生效值"，关键就是 actual 这一项。 */
        r.register("voice.wakeup.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                J.put(d, "saved", cfgStr("voice.wakeupWord", ""));

                // ① 优先用总线抓到的（最可靠：那是引擎自己报的）
                String actual = lastWakeWord;
                String src = "bus";
                // ② 总线还没有 → 问原厂（getEffectWakeupword 读 effectiveWakeupword）
                if (actual.length() == 0) {
                    String w = readFactoryWakeWord();
                    if (w.length() > 0) { actual = w; src = "device"; }
                }
                /* ③ 还是读不到 → 回退到**原厂默认唤醒词**。
                 *
                 *   用户点出的关键事实：设备从来没改过唤醒词，那它用的就一定是
                 *   原厂出厂值「小讯小讯」，不是"读不到/未知"。
                 *   依据（两处独立证据）：
                 *     · 原厂 DEX 内置 ASR 用例：
                 *       {"recognition_result":"  小讯小讯  ","engine_mode":"wakeup"}
                 *     · 老汪面板 wakeup-word 输入框的默认 value 也是「小讯小讯」
                 *   之前 UI 写"读取不到（原厂引擎未上报过唤醒）"属于如实但没用，
                 *   用户要的是"它现在到底在用什么词"。 */
                if (actual.length() == 0) {
                    actual = FACTORY_DEFAULT_WAKEUP;
                    src = "factoryDefault";
                }
                J.put(d, "actual", actual);
                J.put(d, "source", src);
                J.put(d, "readable", Boolean.valueOf(!"factoryDefault".equals(src)));
                J.put(d, "isDefault", Boolean.valueOf("factoryDefault".equals(src)));
                J.put(d, "lastWakeAt", lastWakeAt);
                return J.ok("", d);
            }
        });

        /* ---------- 唤醒词：只校验不保存（前端"校验是否可用"按钮）---------- */
        r.register("voice.wakeup.check", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return checkWakeup(args.optString("word", "").trim());
            }
        });

        /* ---------- 唤醒词：写 ---------- */
        r.register("voice.wakeup.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String w = args.optString("word", "").trim();
                JSONObject chk = checkWakeup(w);
                if (!chk.optBoolean("ok", false)) return chk;

                JSONObject vals = J.obj();
                J.put(vals, "voice.wakeupWord", w);
                String err = ConfigAgent.setAll(vals);
                if (err != null) return J.err("", err, "保存唤醒词失败");

                // 尝试让原厂重建拾音状态（不成功也不算失败：配置已存下）
                JSONObject q = J.obj();
                J.put(q, "m", "handleModifyWakeUpWord");
                J.put(q, "args", J.put(J.obj(), "word", w));
                JSONObject ap = DevProxy.forward("api.call", q);
                boolean applied = ap != null && ap.optBoolean("ok", false);

                JSONObject d = J.obj();
                J.put(d, "word", w);
                J.put(d, "applied", applied);
                J.put(d, "note", applied
                        ? "已下发到原厂语音引擎"
                        : "已保存到本机配置；原厂引擎未接受（设备侧语音引擎可能未就绪）");
                return J.ok("", d);
            }
        });

        /* ---------- 总线唤醒上报：让 WakeupBridge 之外的东西也能写进来 ---------- */
        r.register("voice.wakeup.note", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String w = args.optString("word", "").trim();
                if (w.length() == 0) return J.err("", "E_BAD_ARG", "缺少 word");
                lastWakeWord = w;
                lastWakeAt = System.currentTimeMillis();
                JSONObject d = J.obj();
                J.put(d, "actual", w);
                return J.ok("", d);
            }
        });

        /* ============================================================
         * 原厂发音人（voice.speaker.*）
         * ------------------------------------------------------------
         * 与小飞 r1_control 的 tts_speaker 下拉是同一件事，但这里走
         * 原厂 CustomApiManager 的**原生方法**，而不是自己拼总线消息：
         *
         *   切换：processSwitchTTSSpeaker(String)  → int 结果码
         *   试听：handleAuditionTtsSpeaker(Map)    → 播 "我是萱萱，很高兴认识你"
         *   读取：UserPerferenceUtil.getUserTTSModelType(ctx) → "SWEET"
         *         （默认值 SWEET，存在 SP 文件 unicar_user_settings
         *           的 ttsModelType 键；原厂代码里兜底返回 "SWEET"）
         *
         * ★ 为什么优先走 /api 反射而不是直接发总线：
         *   processSwitchTTSSpeaker 是原厂自己封装的入口（内部就是
         *   sendAction(65536,0,2,speaker)），它能正确处理引擎状态、
         *   落盘、并回结果码；自己拼总线是"绕过原厂封装"，容易漏掉
         *   落盘那一步。总线作为兜底保留（设备侧 18080 不可用时）。
         * ============================================================ */

        /* ---------- 原厂发音人：选项表（含当前生效值）---------- */
        r.register("voice.speaker.options", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                J.put(d, "speakers", kvToArray(FACTORY_SPEAKERS));
                J.put(d, "current", currentSpeaker());
                return J.ok("", d);
            }
        });

        /* ---------- 原厂发音人：读当前生效值 ---------- */
        r.register("voice.speaker.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                String cur = currentSpeaker();
                J.put(d, "speaker", cur);
                J.put(d, "label", speakerLabel(cur));
                /* 三路来源按可靠性排序，和唤醒词那套一致的思路：
                 *   ① 原厂 SP（unicar_user_settings/ttsModelType）—— 引擎真在用的
                 *   ② 我们本机缓存（voice.factorySpeaker）—— 上次下发成功的
                 *   ③ 都没有 → 原厂默认 SWEET（并且在 spEmpty 里标明
                 *      "设备从没设置过"，UI 就能说清这是出厂值而不是猜的） */
                String cached = cfgStr("voice.factorySpeaker", "");
                JSONObject spGet = J.obj();
                J.put(spGet, "name", "unicar_user_settings");
                J.put(spGet, "key", "ttsModelType");
                JSONObject spR = DevProxy.forward("cfg.get", spGet);
                String raw = "";
                if (spR != null && spR.optBoolean("ok", false)) {
                    JSONObject data = spR.optJSONObject("data");
                    raw = data == null ? "" : data.optString("value", "").trim();
                }
                boolean hasSaved = inSet(FACTORY_SPEAKERS, raw) || inSet(FACTORY_SPEAKERS, cached);
                J.put(d, "source", hasSaved ? "device" : "factoryDefault");
                J.put(d, "readable", Boolean.valueOf(hasSaved));
                J.put(d, "isDefault", Boolean.valueOf(!hasSaved));
                J.put(d, "saved", cached);
                return J.ok("", d);
            }
        });

        /* ---------- 原厂发音人：切换 ---------- */
        r.register("voice.speaker.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String sp = args.optString("speaker", args.optString("value", "")).trim();
                if (sp.length() == 0) return J.err("", "E_BAD_ARG", "缺少 speaker");
                if (!inSet(FACTORY_SPEAKERS, sp)) {
                    return J.err("", "E_BAD_ARG", "未知的原厂发音人: " + sp
                            + "（可用：" + speakerCodes() + "）");
                }

                JSONObject d = J.obj();
                J.put(d, "speaker", sp);
                J.put(d, "label", speakerLabel(sp));

                // ① 原厂入口（首选）
                JSONObject q = J.obj();
                J.put(q, "m", "processSwitchTTSSpeaker");
                J.put(q, "args", J.put(J.obj(), "speaker", sp));
                JSONObject r1 = DevProxy.forward("api.call", q);
                boolean applied = r1 != null && r1.optBoolean("ok", false);
                int code = 0;
                if (applied) {
                    JSONObject data = r1.optJSONObject("data");
                    Object ret = data == null ? null : data.opt("ret");
                    if (ret instanceof Number) code = ((Number) ret).intValue();
                    /* 原厂结果码 0 = 成功；非 0 视为"没切成"（例如引擎忙）。
                     * 不确定码表时不要硬判失败 —— 只用它做提示，不阻断。 */
                    J.put(d, "retCode", Integer.valueOf(code));
                }

                // ② 兜底：直接发总线（老汪/小飞面板用的就是这条）
                boolean bus = false;
                if (!applied) {
                    bus = com.r1.hub.bus.BusAgent.send(BUS_CONFIG, 0, BUS_CFG_SPEAKER, sp);
                    J.put(d, "viaBus", Boolean.valueOf(bus));
                }

                boolean okAny = applied || bus;
                if (okAny) {
                    JSONObject vals = J.obj();
                    J.put(vals, "voice.factorySpeaker", sp);
                    ConfigAgent.setAll(vals);
                }
                String note = okAny
                        ? "已切换到「" + speakerLabel(sp) + "」"
                        : "本机配置未变：原厂接口不可用、总线也未送达（设备侧语音引擎可能未就绪）";
                J.put(d, "applied", Boolean.valueOf(okAny));
                J.put(d, "note", note);
                if (!okAny) return J.err("", "E_NOT_APPLIED", note, d);
                return J.ok("", d);
            }
        });

        /* ---------- 原厂发音人：试听（原厂自带，不依赖网关）---------- */
        r.register("voice.speaker.preview", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String sp = args.optString("speaker", currentSpeaker()).trim();
                if (!inSet(FACTORY_SPEAKERS, sp)) sp = currentSpeaker();
                JSONObject q = J.obj();
                J.put(q, "m", "handleAuditionTtsSpeaker");
                JSONObject a = J.obj();
                J.put(a, "ttsSpeaker", sp);
                J.put(q, "args", a);
                JSONObject r1 = DevProxy.forward("api.call", q);
                boolean ok = r1 != null && r1.optBoolean("ok", false);
                JSONObject d = J.obj();
                J.put(d, "speaker", sp);
                J.put(d, "label", speakerLabel(sp));
                if (!ok) {
                    return J.err("", "E_PREVIEW_FAIL", "原厂试听接口未响应（"
                            + (r1 == null ? "无回包" : r1.optString("msg", r1.optString("err", ""))) + "）", d);
                }
                return J.ok("", d);
            }
        });

        /* ---------- 音色下拉：选项表 ---------- */
        r.register("voice.tone.options", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                J.put(d, "edge", kvToArray(EDGE_VOICES));
                J.put(d, "xf", kvToArray(XF_VOICES));
                return J.ok("", d);
            }
        });

        /* ---------- 音色：写 ---------- *
         * 同时更新 voice.* 与 gw.* 两处（老汪面板里 edge_voice/xf_voice 是
         * 塞进 /xf_config 的那一组；我们两个入口都有，保持一致）。 */
        r.register("voice.tone.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject vals = J.obj();
                String edge = args.optString("edgeVoice", null);
                String xf = args.optString("xfVoice", null);
                String engine = args.optString("engine", "");

                if (edge != null && edge.length() > 0 && !inSet(EDGE_VOICES, edge)) {
                    return J.err("", "E_BAD_ARG", "未知的 Edge 音色: " + edge);
                }
                if (xf != null && xf.length() > 0 && !inSet(XF_VOICES, xf)) {
                    return J.err("", "E_BAD_ARG", "未知的讯飞发音人: " + xf);
                }
                if (engine.length() > 0 && !"edge".equals(engine) && !"xf".equals(engine)) {
                    return J.err("", "E_BAD_ARG", "engine 只能是 edge 或 xf");
                }

                if (edge != null) {
                    J.put(vals, "voice.ttsVoice", edge);
                    J.put(vals, "gw.edgeVoice", edge);
                }
                if (xf != null) {
                    J.put(vals, "voice.xfVoice", xf);
                    J.put(vals, "gw.xfVoice", xf);
                }
                if (engine.length() > 0) {
                    J.put(vals, "voice.ttsEngine", engine);
                    J.put(vals, "gw.ttsEngine", engine);
                }
                String err = ConfigAgent.setAll(vals);
                if (err != null) return J.err("", err, "保存音色失败");

                JSONObject d = J.obj();
                J.put(d, "edgeVoice", cfgStr("voice.ttsVoice", ""));
                J.put(d, "xfVoice", cfgStr("voice.xfVoice", ""));
                J.put(d, "engine", cfgStr("voice.ttsEngine", "edge"));
                return J.ok("", d);
            }
        });

        /* ---------- TTS：引擎与参数 ---------- */
        /* ---------- TTS 语速/音调（原厂）----------
         * 老汪 `/set_tts?speed=0..100&pitch=0..100` → handleModifyTtsPlayer。
         * 注意这两项属于**原厂固件的播报参数**，与自建网关无关：
         * 老汪把它们和发音人、唤醒词放在同一张「声音与休眠」卡里。
         * 这里先下发原厂（失败不阻断），再把值存进本机配置做缓存。 */
        r.register("voice.tts.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int speed = clamp(args.optInt("speed", 70), 0, 100);
                int pitch = clamp(args.optInt("pitch", 50), 0, 100);

                JSONObject a = J.obj();
                J.put(a, "speed", Integer.valueOf(speed));
                J.put(a, "pitch", Integer.valueOf(pitch));
                JSONObject q = J.obj();
                J.put(q, "m", "handleModifyTtsPlayer");
                J.put(q, "args", a);
                JSONObject r1 = DevProxy.forward("api.call", q);
                boolean applied = r1 != null && r1.optBoolean("ok", false);

                JSONObject vals = J.obj();
                if (args.has("speed")) J.put(vals, "voice.ttsSpeed", String.valueOf(speed));
                if (args.has("pitch")) J.put(vals, "voice.ttsPitch", Integer.valueOf(pitch));
                if (args.has("engine")) J.put(vals, "voice.ttsEngine", args.optString("engine", "edge"));
                if (args.has("chatRounds")) {
                    int n = args.optInt("chatRounds", 5);
                    J.put(vals, "voice.chatRounds", Integer.valueOf(clamp(n, 1, 20)));
                    J.put(vals, "gw.chatRounds", Integer.valueOf(clamp(n, 1, 20)));
                }
                if (vals.length() > 0) {
                    String err = ConfigAgent.setAll(vals);
                    if (err != null) return J.err("", err, "保存失败");
                }

                JSONObject d = J.obj();
                J.put(d, "speed", Integer.valueOf(speed));
                J.put(d, "pitch", Integer.valueOf(pitch));
                J.put(d, "applied", Boolean.valueOf(applied));
                if (!applied) {
                    /* 存下来也算部分成功（下次引擎就绪可重放），但必须告知用户 */
                    J.put(d, "note", "已保存；原厂引擎未回执（设备侧语音引擎可能未就绪）");
                }
                return J.ok("", d);
            }
        });

        /* ---------- 休眠 ----------
         * 老汪 `/toggle_dormant`；小飞总线编码 sendAction(256, 1, -1, true) 退出、
         * (256, 2, -1, true) 进入。读取走原厂 getDormantStatus()。 */
        r.register("voice.dormant.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject q = J.obj();
                J.put(q, "m", "getDormantStatus");
                JSONObject r1 = DevProxy.forward("api.call", q);
                boolean readable = r1 != null && r1.optBoolean("ok", false);
                JSONObject d = J.obj();
                J.put(d, "dormant", Boolean.valueOf(readable && readDormant()));
                J.put(d, "readable", Boolean.valueOf(readable));
                return J.ok("", d);
            }
        });

        r.register("voice.dormant.toggle", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                boolean want;
                if (args.has("on")) {
                    want = args.optBoolean("on", false);
                } else {
                    /* 没传 on 就按原厂当前状态翻转 */
                    want = !readDormant();
                }
                /* ① 通过 dev.engine 调原厂 openSleepMode/closeSleepMode */
                JSONObject eq = J.obj();
                J.put(eq, "action", want ? "sleep_on" : "sleep_off");
                JSONObject er = DevProxy.forward("dev.engine", eq);
                boolean viaEngine = er != null && er.optBoolean("ok", false);
                /* ② 兼容回退：总线 256 (1=唤醒/退出休眠, 2=双击进入休眠), 4 参 Parcelable 传 null */
                boolean viaBus = com.r1.hub.bus.BusAgent.send(256, want ? 2 : 1, -1, null);
                JSONObject d = J.obj();
                J.put(d, "dormant", Boolean.valueOf(want));
                J.put(d, "viaEngine", Boolean.valueOf(viaEngine));
                J.put(d, "viaBus", Boolean.valueOf(viaBus));
                if (!viaEngine && !viaBus) {
                    return J.err("", "E_BUS_UNAVAILABLE", "语音引擎与总线均不可用，休眠指令没发出去", d);
                }
                return J.ok("", d);
            }
        });

        /* ---------- 语音助手综合状态 / 麦克风开关 / 最长识别时长 / 语音报时 ---------- */
        r.register("voice.assistant.state", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return readAssistantState();
            }
        });

        r.register("voice.mic.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return readAssistantState();
            }
        });

        r.register("voice.mic.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                boolean wantEnabled;
                if (args.has("enabled")) wantEnabled = args.optBoolean("enabled", true);
                else if (args.has("on")) wantEnabled = args.optBoolean("on", true);
                else if (args.has("idle")) wantEnabled = !args.optBoolean("idle", false);
                else return J.err("", "E_BAD_ARG", "缺少 enabled 参数");

                JSONObject eq = J.obj();
                J.put(eq, "action", wantEnabled ? "mic_on" : "mic_off");
                JSONObject er = DevProxy.forward("dev.engine", eq);
                if (er == null || !er.optBoolean("ok", false)) {
                    return er != null ? er : J.err("", "E_DEV_ERR", "麦克风开关失败");
                }
                return er;
            }
        });

        r.register("voice.asrMax.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                int cfgSec = ConfigAgent.getInt("voice.asrMaxDuration", 25);
                JSONObject er = DevProxy.forward("dev.engine", new JSONObject());
                int liveSec = (er != null && er.optBoolean("ok", false) && er.optJSONObject("data") != null)
                        ? er.optJSONObject("data").optInt("asrMaxDuration", cfgSec) : cfgSec;
                J.put(d, "duration", Integer.valueOf(liveSec));
                J.put(d, "saved", Integer.valueOf(cfgSec));
                return J.ok("", d);
            }
        });

        r.register("voice.asrMax.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int sec = clamp(args.optInt("duration", args.optInt("sec", 25)), 1, 30);
                JSONObject vals = J.obj();
                J.put(vals, "voice.asrMaxDuration", Integer.valueOf(sec));
                String err = ConfigAgent.setAll(vals);
                if (err != null) return J.err("", err, "保存失败");
                JSONObject eq = J.obj();
                J.put(eq, "action", "asr_max");
                J.put(eq, "duration", Integer.valueOf(sec));
                JSONObject er = DevProxy.forward("dev.engine", eq);
                JSONObject d = J.obj();
                J.put(d, "duration", Integer.valueOf(sec));
                J.put(d, "applied", Boolean.valueOf(er != null && er.optBoolean("ok", false)));
                return J.ok("", d);
            }
        });

        r.register("voice.timeReport.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return J.ok("", readTimeReportSnapshot());
            }
        });

        r.register("voice.timeReport.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                boolean enabled = args.has("enabled") ? args.optBoolean("enabled", false)
                        : args.optBoolean("enable", false);
                boolean hour = args.optBoolean("hour", ConfigAgent.getBool("voice.timeReport.hour"));
                boolean halfHour = args.has("halfHour") ? args.optBoolean("halfHour", false)
                        : (args.has("half_hour") ? args.optBoolean("half_hour", false)
                                : ConfigAgent.getBool("voice.timeReport.halfHour"));
                boolean time12h = args.has("time12h") ? args.optBoolean("time12h", false)
                        : (args.has("time_12h") ? args.optBoolean("time_12h", false)
                                : ConfigAgent.getBool("voice.timeReport.time12h"));
                String sRaw = args.optString("startTime", args.optString("start_time",
                        ConfigAgent.str("voice.timeReport.startTime", "08:00")));
                String eRaw = args.optString("endTime", args.optString("end_time",
                        ConfigAgent.str("voice.timeReport.endTime", "22:00")));
                String startNorm = SchedulerAgent.normalizeHHmm(sRaw);
                String endNorm = SchedulerAgent.normalizeHHmm(eRaw);
                if (startNorm == null || endNorm == null) {
                    return J.err("", "E_BAD_ARG", "开始/结束时间格式需为 HH:mm");
                }
                JSONObject vals = J.obj();
                J.put(vals, "voice.timeReport.enabled", Boolean.valueOf(enabled));
                J.put(vals, "voice.timeReport.hour", Boolean.valueOf(hour));
                J.put(vals, "voice.timeReport.halfHour", Boolean.valueOf(halfHour));
                J.put(vals, "voice.timeReport.time12h", Boolean.valueOf(time12h));
                J.put(vals, "voice.timeReport.startTime", startNorm);
                J.put(vals, "voice.timeReport.endTime", endNorm);
                String err = ConfigAgent.setAll(vals);
                if (err != null) return J.err("", err, "保存失败");
                return J.ok("", readTimeReportSnapshot());
            }
        });

        r.register("voice.timeReport.test", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                java.util.Calendar cal = java.util.Calendar.getInstance();
                boolean h12 = args.has("time12h") ? args.optBoolean("time12h", false)
                        : ConfigAgent.getBool("voice.timeReport.time12h");
                String msg = SchedulerAgent.formatAnnouncement(
                        cal.get(java.util.Calendar.HOUR_OF_DAY),
                        cal.get(java.util.Calendar.MINUTE),
                        h12);
                JSONObject res = speakText(msg);
                JSONObject d = res.optJSONObject("data");
                if (d == null) d = J.obj();
                J.put(d, "text", msg);
                if (!res.optBoolean("ok", false)) return res;
                return J.ok("", d);
            }
        });

        /* ---------- TTS 试听 ----------
         * 定稿：老汪 handlePreviewTts，Edge / 讯飞双引擎。
         * 本机没有直接合成能力，交给设备侧网关（如果配了），
         * 没配就如实报"需要先配网关"，不假装成功。 */
        r.register("voice.tts.preview", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String engine = args.optString("engine", cfgStr("voice.ttsEngine", "edge")).trim();
                if (engine.isEmpty()) engine = cfgStr("voice.ttsEngine", "edge");
                String voice = args.optString("voice",
                        "edge".equals(engine) ? cfgStr("voice.ttsVoice", "zh-CN-XiaoxiaoNeural")
                                : cfgStr("voice.xfVoice", "")).trim();
                String text = args.optString("text", "你好，我是斐讯音箱，这是音色试听");

                String gw = args.optString("url", args.optString("gw_url", cfgStr("gw.url", ""))).trim();
                JSONObject d = J.obj();
                J.put(d, "engine", engine);
                J.put(d, "voice", voice);
                J.put(d, "text", text);
                if (gw.length() == 0) {
                    J.put(d, "ready", false);
                    return J.err("", "E_NO_GATEWAY",
                            "还没配置语音网关地址，试听需要网关合成", d);
                }
                ConfigAgent.syncToDeviceNow();
                JSONObject q = J.obj();
                J.put(q, "action", "ttsPreview");
                J.put(q, "engine", engine);
                J.put(q, "voice", voice);
                J.put(q, "text", text);
                J.put(q, "url", gw);
                String[] optKeys = {"sf_key", "app_id", "api_key", "api_secret", "edge_voice", "xf_voice"};
                for (String k : optKeys) {
                    if (args.has(k)) J.put(q, k, args.optString(k, ""));
                }
                JSONObject r2 = DevProxy.forward("dev.gateway.ttsPreview", q);
                boolean ok = r2 != null && r2.optBoolean("ok", false);
                J.put(d, "ready", ok);
                if (!ok) {
                    return J.err("", "E_PREVIEW_FAIL",
                            "网关试听未成功（" + (r2 == null ? "无回包" : r2.optString("msg", r2.optString("err", ""))) + "）", d);
                }
                J.put(d, "result", r2.opt("data"));
                return J.ok("", d);
            }
        });

        r.register("gateway.ping", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String u = args.optString("url", cfgStr("gw.url", "")).trim();
                JSONObject q = J.obj();
                J.put(q, "action", "ping");
                J.put(q, "url", u);
                return DevProxy.forward("dev.gateway.ping", q);
            }
        });

        /* ---------- 自定义 ASR 选项（小飞 getCustomASROption）---------- */
        r.register("voice.asr.opt", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                String model = args.optString("model", "").trim();
                if (model.length() == 0) {
                    model = cfgStr("gw.asrModel", "FunAudioLLM/SenseVoiceSmall");
                }
                J.put(d, "asrModel", model);
                J.put(d, "language", "zh-CN");
                return J.ok("", d);
            }
        });

        /* ---------- 网关配置与模式（gateway / direct_ai / xiaoai）---------- */
        r.register("voice.xiaoai.state", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject q = J.obj();
                J.put(q, "action", "xiaoai_state");
                return DevProxy.forward("dev.engine", q);
            }
        });

        r.register("voice.xiaoai.wake", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject q = J.obj();
                J.put(q, "action", "xiaoai_wake");
                return DevProxy.forward("dev.engine", q);
            }
        });

        r.register("voice.xiaoai.restart", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject q = J.obj();
                J.put(q, "action", "xiaoai_restart");
                return DevProxy.forward("dev.engine", q);
            }
        });

        r.register("gateway.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return J.ok("", gatewaySnapshot());
            }
        });

        /* ---------- 语音网关：写 ----------
         * 入参用老汪的字段名（gw_url / edge_voice …），也接受驼峰，
         * 这样前端可以照抄老汪面板的表单直接提交。 */
        r.register("gateway.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject vals = J.obj();
                if (args.has("gw_mode") || args.has("mode")) {
                    String m = args.optString("gw_mode", args.optString("mode", "gateway")).trim();
                    if (!"gateway".equals(m) && !"direct_ai".equals(m) && !"xiaoai".equals(m)) {
                        return J.err("", "E_BAD_ARG", "gw_mode 只能是 gateway、direct_ai 或 xiaoai");
                    }
                    J.put(vals, "gw.mode", m);
                }
                mapStr(vals, args, "gw.url", "gw_url", "url");
                mapStr(vals, args, "gw.sfKey", "sf_key", "sfKey");
                mapStr(vals, args, "gw.xfAppId", "app_id", "appId");
                mapStr(vals, args, "gw.xfApiKey", "api_key", "apiKey");
                mapStr(vals, args, "gw.xfApiSecret", "api_secret", "apiSecret");
                mapStr(vals, args, "gw.edgeVoice", "edge_voice", "edgeVoice");
                mapStr(vals, args, "gw.xfVoice", "xf_voice", "xfVoice");
                mapStr(vals, args, "gw.asrModel", "asr_model", "asrModel");
                if (args.has("tts_engine") || args.has("ttsEngine")) {
                    String e = args.optString("tts_engine", args.optString("ttsEngine", "edge"));
                    if (!"edge".equals(e) && !"xf".equals(e)) {
                        return J.err("", "E_BAD_ARG", "tts_engine 只能是 edge 或 xf");
                    }
                    J.put(vals, "gw.ttsEngine", e);
                }
                if (args.has("chat_rounds") || args.has("chatRounds")) {
                    int n = args.optInt("chat_rounds", args.optInt("chatRounds", 5));
                    if (n < 1) n = 1;
                    if (n > 20) n = 20;
                    J.put(vals, "gw.chatRounds", Integer.valueOf(n));
                }

                String err = ConfigAgent.setAll(vals);
                if (err != null) return J.err("", err, "保存网关配置失败");
                return J.ok("", gatewaySnapshot());
            }
        });

        /* ---------- 网关总开关（对齐老汪 /gateway_toggle）----------
         * 老汪用按钮而不是 checkbox，但语义一样：切一次翻一个状态。
         * 这里同时支持显式 on=true/false，不传就翻转。 */
        r.register("gateway.toggle", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                boolean cur = Boolean.TRUE.equals(cfgRaw("gw.enabled"));
                boolean next = args.has("on") ? args.optBoolean("on", false) : !cur;
                String mode = args.optString("gw_mode", args.optString("mode", cfgStr("gw.mode", "gateway")));
                // 仅当选择「r1-gateway 容器网关」模式时要求填 gw.url；
                // 选择 direct_ai（免网关直连 AI）或 xiaoai（小爱 Lite 桥接）无需网关容器地址
                if (next && "gateway".equals(mode) && cfgStr("gw.url", "").length() == 0) {
                    JSONObject d = J.obj();
                    J.put(d, "on", false);
                    J.put(d, "needUrl", true);
                    return J.err("", "E_NO_URL", "请先填写网关地址再开启", d);
                }
                JSONObject vals = J.obj();
                J.put(vals, "gw.enabled", Boolean.valueOf(next));
                if (args.has("gw_mode") || args.has("mode")) J.put(vals, "gw.mode", mode);
                String err = ConfigAgent.setAll(vals);
                if (err != null) return J.err("", err, "切换失败");
                JSONObject d = J.obj();
                J.put(d, "on", next);
                J.put(d, "gw_mode", mode);
                return J.ok("", d);
            }
        });

        /* ---------- 快捷喊话 / 文本朗读（voice.speak）---------- */
        r.register("voice.speak", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return speakText(args.optString("text", ""));
            }
        });
    }

    public static JSONObject speakText(String rawText) {
        String text = rawText == null ? "" : rawText.trim();
        if (text.length() == 0) return J.err("", "E_BAD_ARG", "请输入要播报的文字");
        if (text.length() > 300) text = text.substring(0, 300);

        String gw = cfgStr("gw.url", "").trim();
        boolean gwOn = Boolean.TRUE.equals(cfgRaw("gw.enabled"));
        if (gwOn && gw.length() > 0) {
            String eng = cfgStr("gw.ttsEngine", "edge");
            JSONObject q = J.obj();
            J.put(q, "action", "ttsPreview");
            J.put(q, "engine", eng);
            J.put(q, "voice", "xf".equals(eng) ? cfgStr("gw.xfVoice", "") : cfgStr("gw.edgeVoice", ""));
            J.put(q, "text", text);
            J.put(q, "url", gw);
            JSONObject r2 = DevProxy.forward("dev.gateway.ttsPreview", q);
            if (r2 != null && r2.optBoolean("ok", false)) {
                JSONObject d = J.obj();
                J.put(d, "text", text);
                J.put(d, "via", "gateway:" + eng);
                return J.ok("", d);
            }
        }
        JSONObject eq = J.obj();
        J.put(eq, "action", "speak");
        J.put(eq, "text", text);
        JSONObject er = DevProxy.forward("dev.engine", eq);
        if (er != null && er.optBoolean("ok", false)) {
            JSONObject d = J.obj();
            J.put(d, "text", text);
            J.put(d, "via", "local_tts");
            return J.ok("", d);
        }
        return J.err("", "E_NO_TTS", "语音播报通道未就绪（请确认语音服务运行正常或开启语音网关）");
    }

    private static JSONObject readAssistantState() {
        JSONObject er = DevProxy.forward("dev.engine", new JSONObject());
        if (er != null && er.optBoolean("ok", false)) {
            JSONObject data = er.optJSONObject("data");
            if (data != null) {
                J.put(data, "readable", Boolean.TRUE);
                return J.ok("", data);
            }
        }
        boolean dormant = readDormant();
        JSONObject d = J.obj();
        J.put(d, "engine", Boolean.FALSE);
        J.put(d, "dormant", Boolean.valueOf(dormant));
        J.put(d, "isIdle", Boolean.FALSE);
        J.put(d, "micEnabled", Boolean.TRUE);
        J.put(d, "readable", Boolean.FALSE);
        J.put(d, "asrMaxDuration", Integer.valueOf(ConfigAgent.getInt("voice.asrMaxDuration", 25)));
        return J.ok("", d);
    }

    private static JSONObject readTimeReportSnapshot() {
        JSONObject d = J.obj();
        J.put(d, "enabled", Boolean.valueOf(ConfigAgent.getBool("voice.timeReport.enabled")));
        J.put(d, "hour", Boolean.valueOf(ConfigAgent.getBool("voice.timeReport.hour")));
        J.put(d, "halfHour", Boolean.valueOf(ConfigAgent.getBool("voice.timeReport.halfHour")));
        J.put(d, "time12h", Boolean.valueOf(ConfigAgent.getBool("voice.timeReport.time12h")));
        J.put(d, "startTime", ConfigAgent.str("voice.timeReport.startTime", "08:00"));
        J.put(d, "endTime", ConfigAgent.str("voice.timeReport.endTime", "22:00"));
        return d;
    }

    // ==================== 小工具 ====================

    /**
     * 读原厂当前发音人。
     * 权威来源：UserPerferenceUtil.getUserTTSModelType(Context)，
     * 它读 SP 文件 unicar_user_settings 的 ttsModelType 键，默认 SWEET。
     * 本机拿不到 Context 时退到 cfg.get 读同名 SP。
     */
    private static String currentSpeaker() {
        JSONObject q = J.obj();
        J.put(q, "m", "getUserTTSModelType");
        JSONObject r = DevProxy.forward("dev.prefs", q);
        if (r != null && r.optBoolean("ok", false)) {
            JSONObject data = r.optJSONObject("data");
            Object ret = data == null ? null : data.opt("ret");
            if (ret != null && ret != JSONObject.NULL) {
                String s = String.valueOf(ret).trim();
                if (inSet(FACTORY_SPEAKERS, s)) return s;
            }
        }
        // 退路：直接读 SP
        JSONObject cq = J.obj();
        J.put(cq, "name", "unicar_user_settings");
        J.put(cq, "key", "ttsModelType");
        JSONObject cr = DevProxy.forward("cfg.get", cq);
        if (cr != null && cr.optBoolean("ok", false)) {
            JSONObject data = cr.optJSONObject("data");
            String v = data == null ? "" : data.optString("value", "").trim();
            if (inSet(FACTORY_SPEAKERS, v)) return v;
        }
        // 再退：本机缓存（上次下发成功的值）
        String cached = cfgStr("voice.factorySpeaker", "");
        if (inSet(FACTORY_SPEAKERS, cached)) return cached;
        /* 最后回退到**原厂出厂默认值 SWEET（萱萱/甜美女声）**。
         *
         * 依据：UserPerferenceUtil.getUserTTSModelType(Context) 的字节码里，
         *   SP.get("ttsModelType", "SWEET") —— 第二个参数就是默认值。
         * 老汪面板 voice-select 的 <option value='SWEET' selected> 也印证了这点。
         *
         * 与唤醒词同理：这台设备的 unicar_user_settings 实测是空表
         * （fans 都没设过），那它用的就一定是出厂默认，不是"读不到"。
         * 之前返回空串让 UI 显示"读取不到"，对用户毫无意义。 */
        return FACTORY_DEFAULT_SPEAKER;
    }

    private static String speakerLabel(String code) {
        for (int i = 0; i < FACTORY_SPEAKERS.length; i++) {
            if (FACTORY_SPEAKERS[i][0].equals(code)) return FACTORY_SPEAKERS[i][1];
        }
        return code;
    }

    private static String speakerCodes() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < FACTORY_SPEAKERS.length; i++) {
            if (i > 0) sb.append('/');
            sb.append(FACTORY_SPEAKERS[i][0]);
        }
        return sb.toString();
    }

    /** 网关配置快照，字段名对齐老汪 /xf_config（snake_case） */
    private static JSONObject gatewaySnapshot() {
        JSONObject d = J.obj();
        J.put(d, "enabled", cfgRaw("gw.enabled"));
        J.put(d, "gw_mode", cfgStr("gw.mode", "gateway"));
        J.put(d, "gw_url", cfgStr("gw.url", ""));
        J.put(d, "sf_key", cfgStr("gw.sfKey", ""));
        J.put(d, "app_id", cfgStr("gw.xfAppId", ""));
        J.put(d, "api_key", cfgStr("gw.xfApiKey", ""));
        J.put(d, "api_secret", cfgStr("gw.xfApiSecret", ""));
        J.put(d, "edge_voice", cfgStr("gw.edgeVoice", "zh-CN-XiaoxiaoNeural"));
        J.put(d, "xf_voice", cfgStr("gw.xfVoice", ""));
        J.put(d, "tts_engine", cfgStr("gw.ttsEngine", "edge"));
        J.put(d, "chat_rounds", cfgRaw("gw.chatRounds"));
        J.put(d, "asr_model", cfgStr("gw.asrModel", "FunAudioLLM/SenseVoiceSmall"));
        J.put(d, "note", "网关是纯配置下发；激活码体系按定稿已砍掉");
        return d;
    }

    /**
     * 读原厂当前生效的唤醒词。
     *
     * 按可靠性从高到低问三个原厂接口（都在 UserPerferenceUtil 里，
     * 是引擎启动时真正 load 的那份，比我们之前读的 wakeupkeys SP 准）：
     *   ① getEffectWakeupword(ctx)          → SP 键 effectiveWakeupword
     *   ② getActuallyMainWakeupWord(ctx)    → 当前主唤醒词
     *   ③ getWakeupWord(ctx)                → 全部唤醒词列表
     * 都拿不到再退到 wakeupkeys SP，最后返回空串（前端显示"读不到"）。
     */
    private static String readFactoryWakeWord() {
        String[] ms = {"getEffectWakeupword", "getActuallyMainWakeupWord", "getWakeupWord"};
        for (int i = 0; i < ms.length; i++) {
            JSONObject q = J.obj();
            J.put(q, "m", ms[i]);
            JSONObject r = DevProxy.forward("dev.prefs", q);
            if (r == null || !r.optBoolean("ok", false)) continue;
            JSONObject data = r.optJSONObject("data");
            if (data == null) continue;
            Object ret = data.opt("ret");
            String w = pickWord(ret);
            if (w.length() > 0) return w;
        }
        return readWakeupSp();
    }

    /** 原厂返回可能是 String / List / JSONArray，统一挖出第一个像唤醒词的 */
    private static String pickWord(Object ret) {
        if (ret == null || ret == JSONObject.NULL) return "";
        if (ret instanceof String) return clean((String) ret);
        if (ret instanceof org.json.JSONArray) {
            org.json.JSONArray a = (org.json.JSONArray) ret;
            for (int i = 0; i < a.length(); i++) {
                String w = clean(a.optString(i, ""));
                if (w.length() > 0) return w;
            }
            return "";
        }
        if (ret instanceof java.util.List) {
            java.util.List<?> l = (java.util.List<?>) ret;
            for (int i = 0; i < l.size(); i++) {
                Object o = l.get(i);
                String w = clean(o == null ? "" : String.valueOf(o));
                if (w.length() > 0) return w;
            }
            return "";
        }
        return clean(String.valueOf(ret));
    }

    /** 退路：直接读原厂 wakeupkeys SP（挖不到返回空串） */
    private static String readWakeupSp() {
        JSONObject q = J.obj();
        J.put(q, "name", "wakeupkeys");
        JSONObject r = DevProxy.forward("cfg.get", q);
        if (r == null || !r.optBoolean("ok", false)) return "";
        JSONObject data = r.optJSONObject("data");
        if (data == null) return "";
        JSONObject v = data.optJSONObject("all");
        if (v == null) v = data.optJSONObject("values");
        if (v == null) return "";
        String[] cand = {"wakeup_word", "wakeupWord", "word", "wake", "wa", "key"};
        for (int i = 0; i < cand.length; i++) {
            String s = clean(v.optString(cand[i], ""));
            if (s.length() > 0) return s;
        }
        java.util.Iterator<String> it = v.keys();
        while (it.hasNext()) {
            String s = clean(v.optString(it.next(), ""));
            if (s.length() >= 2 && s.length() <= 8
                    && s.matches("[\\u4e00-\\u9fa5A-Za-z]{2,8}")) return s;
        }
        return "";
    }

    private static String clean(String s) {
        if (s == null) return "";
        s = s.trim();
        if ("{}".equals(s) || "[]".equals(s) || "null".equalsIgnoreCase(s)) return "";
        if (!s.matches(".*[\\u4e00-\\u9fa5A-Za-z].*")) return "";
        return s;
    }

    private static void mapStr(JSONObject vals, JSONObject args, String key, String n1, String n2) {
        if (args.has(n1)) { J.put(vals, key, args.optString(n1, "")); return; }
        if (args.has(n2)) { J.put(vals, key, args.optString(n2, "")); }
    }

    private static boolean inSet(String[][] table, String v) {
        for (int i = 0; i < table.length; i++) {
            if (table[i][0].equals(v)) return true;
        }
        return false;
    }

    private static org.json.JSONArray kvToArray(String[][] table) {
        org.json.JSONArray a = new org.json.JSONArray();
        for (int i = 0; i < table.length; i++) {
            JSONObject o = J.obj();
            J.put(o, "v", table[i][0]);
            J.put(o, "t", table[i][1]);
            a.put(o);
        }
        return a;
    }
}
