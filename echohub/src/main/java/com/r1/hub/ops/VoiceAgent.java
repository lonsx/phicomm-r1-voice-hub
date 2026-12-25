package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.net.TlsHttp;
import com.r1.hub.ref.Ref;
import org.json.JSONArray;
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

    /** 讯飞发音人白名单（兼容默认及常见在线发音人） */
    private static final String[][] XF_VOICES = {
            {"", "小燕·女声（默认）"},
            {"xiaoyan", "小燕·女声（显式）"},
            {"xiaoyu", "小宇·男声"},
            {"vixy", "小研·女声"},
            {"vinn", "小楠·男声"},
            {"xiaofeng", "小峰·男声"},
            {"aisxping", "小萍·女声"},
            {"aisjiuxu", "许久·男声"},
    };

    private static final String[][] DOUBAO_VOICES = {
            {"zh_female_vv_uranus_bigtts", "Vivi·多语甜美（2.0 默认）"},
            {"zh_female_xiaohe_uranus_bigtts", "小何·温柔清晰（2.0）"},
            {"zh_male_m191_uranus_bigtts", "云舟·温暖男声（2.0）"},
            {"zh_male_taocheng_uranus_bigtts", "小天·阳光男声（2.0）"},
            {"zh_female_tianmeixiaoyuan_moon_bigtts", "甜美小源（1.0）"},
            {"zh_female_shuangkuaisisi_moon_bigtts", "爽快思思（1.0）"},
            {"zh_female_wanwanxiaohe_moon_bigtts", "湾湾小何（1.0）"},
            {"zh_male_yangguangqingnian_moon_bigtts", "阳光青年（1.0）"},
            {"zh_female_cancan_mars_bigtts", "灿灿·亲和女声（1.0）"},
    };

    private static boolean isValidVoiceId(String[][] preset, String val) {
        if (inSet(preset, val)) return true;
        if (val == null || val.length() < 2 || val.length() > 64) return false;
        for (int i = 0; i < val.length(); i++) {
            char c = val.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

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

    private static final java.util.Set<String> PLAYBACK_WAKEFREE_WORDS = new java.util.HashSet<String>(
            java.util.Arrays.asList(
                    "上一首", "下一首", "上一首歌", "下一首歌",
                    "上一条新闻", "下一条新闻", "随便来首歌",
                    "音量增大", "音量减小", "继续播放", "暂停播放", "停止播放",
                    "暂停", "停止", "继续"
            )
    );

    public static boolean isPlaybackWakeFreeWord(String word) {
        return word != null && PLAYBACK_WAKEFREE_WORDS.contains(word.trim());
    }

    /**
     * 总线抓到唤醒事件时由 {@code WakeupListener} 回调写入。
     * 这是「当前实际生效值」最权威的来源 —— 引擎自己报的。
     */
    public static void noteWakeWord(String word) {
        if (word == null || word.length() == 0) return;
        String w = word.trim();
        if (w.length() == 0 || isPlaybackWakeFreeWord(w)) return;
        lastWakeWord = w;
        lastWakeAt = System.currentTimeMillis();
        L.i("VoiceAgent: 记录到实际唤醒词 = " + w);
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
                String saved = cfgStr("voice.wakeupWord", "").trim();
                java.util.List<String> allWords = readFactoryWakeWords();
                String actual = lastWakeWord;
                String src = "bus";
                // ② 总线还没有 → 问原厂（优先 getActuallyMainWakeupWord，避免免唤醒词混入）
                if (actual.length() == 0) {
                    if (!allWords.isEmpty()) {
                        actual = pickWordPreferred(allWords, saved);
                        src = "device";
                    } else {
                        String w = readWakeupSp();
                        if (w.length() > 0) { actual = w; src = "device"; }
                    }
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
                if (!allWords.isEmpty()) {
                    J.put(d, "allWords", new org.json.JSONArray(allWords));
                }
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

                // 尝试让原厂更新唤醒词并重建拾音状态（CustomApiManager.handleModifyWakeUpWord 读 "wakeUpWord" 键）
                JSONObject q = J.obj();
                J.put(q, "m", "handleModifyWakeUpWord");
                J.put(q, "args", buildModifyWakeUpArgs(w));
                JSONObject ap = DevProxy.forward("api.call", q);
                boolean dispatched = ap != null && ap.optBoolean("ok", false);
                boolean confirmed = false;
                java.util.List<String> mainWords = java.util.Collections.emptyList();
                if (dispatched) {
                    for (int attempt = 0; attempt < 10; attempt++) {
                        try { Thread.sleep(300L); } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        mainWords = readFactoryWakeWordsByMethod("getActuallyMainWakeupWord");
                        if (mainWords.isEmpty()) mainWords = readFactoryWakeWordsByMethod("getWakeupWord");
                        java.util.List<String> effWords = readFactoryWakeWordsByMethod("getEffectWakeupword");
                        if (mainWords.contains(w) && (effWords.isEmpty() || effWords.contains(w))) {
                            confirmed = true;
                            break;
                        }
                    }
                }
                if (confirmed && !w.equals(lastWakeWord)) {
                    lastWakeWord = "";
                    lastWakeAt = 0L;
                }

                String note;
                if (confirmed) {
                    if (mainWords.size() > 1 && mainWords.contains(FACTORY_DEFAULT_WAKEUP)
                            && !FACTORY_DEFAULT_WAKEUP.equals(w)) {
                        note = "已下发并经原厂引擎确认生效（原厂默认词「" + FACTORY_DEFAULT_WAKEUP + "」仍会保留）";
                    } else {
                        note = "已下发并经原厂引擎确认生效";
                    }
                } else if (dispatched) {
                    note = "已保存到本机并下发指令，但原厂引擎暂未确认新唤醒词生效（请稍后刷新查看或重试）";
                } else {
                    note = "已保存到本机配置；原厂引擎未接受（设备侧语音引擎可能未就绪）";
                }

                JSONObject d = J.obj();
                J.put(d, "word", w);
                J.put(d, "applied", Boolean.valueOf(confirmed));
                J.put(d, "dispatched", Boolean.valueOf(dispatched));
                if (!mainWords.isEmpty()) {
                    J.put(d, "actual", pickWordPreferred(mainWords, w));
                    J.put(d, "allWords", new org.json.JSONArray(mainWords));
                }
                J.put(d, "note", note);
                return J.ok("", d);
            }
        });

        /* ---------- 总线唤醒上报：让 WakeupBridge 之外的东西也能写进来 ---------- */
        r.register("voice.wakeup.note", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String w = args.optString("word", "").trim();
                if (w.length() == 0) return J.err("", "E_BAD_ARG", "缺少 word");
                if (isPlaybackWakeFreeWord(w)) {
                    return J.ok("", J.put(J.obj(), "actual", lastWakeWord.length() > 0 ? lastWakeWord : FACTORY_DEFAULT_WAKEUP));
                }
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
                J.put(d, "overridden", Boolean.valueOf(isFactorySpeakerOverridden()));
                J.put(d, "tts_chain", joinList(effectiveTtsChain()));
                return J.ok("", d);
            }
        });

        /* ---------- 原厂发音人：切换 ---------- */
        r.register("voice.speaker.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                if (isFactorySpeakerOverridden()) {
                    return J.err("", "E_OVERRIDDEN",
                            "当前自建语音模式使用在线 TTS（" + joinList(effectiveTtsChain())
                                    + "），原厂离线音色切换不生效；请将「原厂离线音色」设为主用或关闭自建语音模式");
                }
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
                String doubao = args.optString("doubaoVoice", null);
                String engine = args.optString("engine", "");

                if (edge != null && edge.length() > 0) {
                    java.util.List<String> edges = splitMulti(edge);
                    if (edges.isEmpty()) return J.err("", "E_BAD_ARG", "Edge 音色为空");
                    for (int ei = 0; ei < edges.size(); ei++) {
                        if (!isValidVoiceId(EDGE_VOICES, edges.get(ei))) {
                            return J.err("", "E_BAD_ARG", "未知的 Edge 音色: " + edges.get(ei));
                        }
                    }
                    edge = joinList(edges);
                }
                if (xf != null && xf.length() > 0) {
                    java.util.List<String> xfs = splitMulti(xf);
                    if (xfs.isEmpty()) return J.err("", "E_BAD_ARG", "讯飞发音人为空");
                    for (int xi = 0; xi < xfs.size(); xi++) {
                        if (!isValidVoiceId(XF_VOICES, xfs.get(xi))) {
                            return J.err("", "E_BAD_ARG", "未知的讯飞发音人: " + xfs.get(xi));
                        }
                    }
                    xf = joinList(xfs);
                }
                if (doubao != null && doubao.length() > 0) {
                    java.util.List<String> dbs = splitMulti(doubao);
                    if (dbs.isEmpty()) return J.err("", "E_BAD_ARG", "豆包音色为空");
                    for (int di = 0; di < dbs.size(); di++) {
                        if (!isValidVoiceId(DOUBAO_VOICES, dbs.get(di))) {
                            return J.err("", "E_BAD_ARG", "非法的豆包音色 ID: " + dbs.get(di));
                        }
                    }
                    doubao = joinList(dbs);
                }
                if (engine.length() > 0 && !"doubao".equals(engine)
                        && !"edge".equals(engine) && !"xf".equals(engine) && !"local".equals(engine)) {
                    return J.err("", "E_BAD_ARG", "engine 只能是 local、doubao、edge 或 xf");
                }

                if (edge != null) {
                    J.put(vals, "voice.ttsVoice", edge);
                    J.put(vals, "gw.edgeVoice", edge);
                }
                if (xf != null) {
                    J.put(vals, "voice.xfVoice", xf);
                    J.put(vals, "gw.xfVoice", xf);
                }
                if (doubao != null) {
                    J.put(vals, "gw.doubaoVoice", doubao);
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
                J.put(d, "doubaoVoice", cfgStr("gw.doubaoVoice", ""));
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
                if (isFactorySpeakerOverridden() && (args.has("speed") || args.has("pitch")) && !args.has("chatRounds")) {
                    return J.err("", "E_OVERRIDDEN",
                            "当前自建语音模式使用在线 TTS（" + joinList(effectiveTtsChain())
                                    + "），原厂语速/音调设置不生效");
                }
                int speed = clamp(args.optInt("speed", 70), 0, 100);
                int pitch = clamp(args.optInt("pitch", 50), 0, 100);
                boolean applied = false;
                if (args.has("speed") || args.has("pitch")) {
                    JSONObject a = J.obj();
                    J.put(a, "speed", Integer.valueOf(speed));
                    J.put(a, "pitch", Integer.valueOf(pitch));
                    JSONObject q = J.obj();
                    J.put(q, "m", "handleModifyTtsPlayer");
                    J.put(q, "args", a);
                    JSONObject r1 = DevProxy.forward("api.call", q);
                    applied = r1 != null && r1.optBoolean("ok", false);
                }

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
                int cfgBackMs = ConfigAgent.getInt("voice.asrBackSilMs", 800);
                JSONObject er = DevProxy.forward("dev.engine", new JSONObject());
                JSONObject ed = (er != null && er.optBoolean("ok", false)) ? er.optJSONObject("data") : null;
                int liveSec = ed != null ? ed.optInt("asrMaxDuration", cfgSec) : cfgSec;
                int liveBackMs = ed != null ? ed.optInt("asrBackSilMs", cfgBackMs) : cfgBackMs;
                J.put(d, "duration", Integer.valueOf(liveSec));
                J.put(d, "saved", Integer.valueOf(cfgSec));
                J.put(d, "backSilMs", Integer.valueOf(liveBackMs));
                J.put(d, "savedBackSilMs", Integer.valueOf(cfgBackMs));
                return J.ok("", d);
            }
        });

        r.register("voice.asrMax.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int sec = clamp(args.optInt("duration", args.optInt("sec", 25)), 1, 30);
                JSONObject vals = J.obj();
                J.put(vals, "voice.asrMaxDuration", Integer.valueOf(sec));
                boolean hasBack = args.has("backSilMs");
                int backMs = hasBack ? clamp(args.optInt("backSilMs", 800), 400, 5000) : ConfigAgent.getInt("voice.asrBackSilMs", 800);
                if (hasBack) {
                    J.put(vals, "voice.asrBackSilMs", Integer.valueOf(backMs));
                }
                String err = ConfigAgent.setAll(vals);
                if (err != null) return J.err("", err, "保存失败");
                JSONObject eq = J.obj();
                J.put(eq, "action", "asr_max");
                J.put(eq, "duration", Integer.valueOf(sec));
                if (hasBack) J.put(eq, "backSilMs", Integer.valueOf(backMs));
                JSONObject er = DevProxy.forward("dev.engine", eq);
                JSONObject d = J.obj();
                J.put(d, "duration", Integer.valueOf(sec));
                if (hasBack) J.put(d, "backSilMs", Integer.valueOf(backMs));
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
                        "doubao".equals(engine) ? cfgStr("gw.doubaoVoice", "zh_female_vv_uranus_bigtts")
                                : ("gw".equals(engine) ? cfgStr("gw.gatewayTtsVoice", "alloy")
                                        : ("edge".equals(engine) ? cfgStr("voice.ttsVoice", "zh-CN-XiaoxiaoNeural")
                                                : ("xf".equals(engine) ? cfgStr("voice.xfVoice", "") : "")))).trim();
                String text = args.optString("text", "你好，我是斐讯音箱，这是音色试听");

                JSONObject d = J.obj();
                J.put(d, "engine", engine);
                J.put(d, "voice", voice);
                J.put(d, "text", text);
                ConfigAgent.syncToDeviceNow();
                JSONObject q = J.obj();
                J.put(q, "action", "ttsPreview");
                J.put(q, "engine", engine);
                J.put(q, "voice", voice);
                J.put(q, "text", text);
                String[] optKeys = {"sf_key", "app_id", "api_key", "api_secret", "edge_voice", "xf_voice",
                        "doubao_app_id", "doubao_token", "doubao_voice", "doubao_tts_resource",
                        "gw_url", "gw_protocol", "gw_api_key", "gw_tts_model", "gw_tts_voice"};
                for (String k : optKeys) {
                    if (args.has(k)) J.put(q, k, args.optString(k, ""));
                }
                JSONObject r2 = DevProxy.forward("dev.gateway.ttsPreview", q);
                boolean ok = r2 != null && r2.optBoolean("ok", false);
                J.put(d, "ready", ok);
                if (!ok) {
                    return J.err("", "E_PREVIEW_FAIL",
                            "试听未成功（" + (r2 == null ? "无回包" : r2.optString("msg", r2.optString("err", ""))) + "）", d);
                }
                J.put(d, "result", r2.opt("data"));
                return J.ok("", d);
            }
        });

        r.register("gateway.ping", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject q = J.obj();
                J.put(q, "action", "ping");
                if (args != null) {
                    if (args.has("url") || args.has("gw_url")) {
                        J.put(q, "url", args.optString("url", args.optString("gw_url", "")));
                    }
                    if (args.has("gw_protocol") || args.has("protocol")) {
                        J.put(q, "gw_protocol", args.optString("gw_protocol", args.optString("protocol", "")));
                    }
                    if (args.has("gw_api_key") || args.has("api_key")) {
                        J.put(q, "gw_api_key", args.optString("gw_api_key", args.optString("api_key", "")));
                    }
                }
                return DevProxy.forward("dev.gateway.ping", q);
            }
        });

        r.register("voice.sf.test", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String sf = args.has("sf_key") ? args.optString("sf_key", "") : cfgStr("gw.sfKey", "");
                if (splitMulti(sf).isEmpty()) {
                    return J.err("", "E_BAD_ARG", "请先填写硅基流动 API Key");
                }
                JSONObject q = J.obj();
                J.put(q, "action", "sfTest");
                J.put(q, "sf_key", sf);
                if (args.has("asr_model")) J.put(q, "asr_model", args.optString("asr_model", ""));
                return DevProxy.forward("dev.gateway.sfTest", q);
            }
        });

        r.register("voice.xf.test", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String id = args.has("app_id") ? args.optString("app_id", "") : cfgStr("gw.xfAppId", "");
                String key = args.has("api_key") ? args.optString("api_key", "") : cfgStr("gw.xfApiKey", "");
                String sec = args.has("api_secret") ? args.optString("api_secret", "") : cfgStr("gw.xfApiSecret", "");
                if (splitMulti(id).isEmpty() || splitMulti(key).isEmpty() || splitMulti(sec).isEmpty()) {
                    return J.err("", "E_BAD_ARG", "请填写完整的讯飞 AppID / APIKey / APISecret");
                }
                JSONObject q = J.obj();
                J.put(q, "action", "xfTest");
                J.put(q, "app_id", id);
                J.put(q, "api_key", key);
                J.put(q, "api_secret", sec);
                if (args.has("xf_voice")) J.put(q, "xf_voice", args.optString("xf_voice", ""));
                if (args.has("check_asr")) J.put(q, "check_asr", Boolean.valueOf(args.optBoolean("check_asr", true)));
                if (args.has("check_tts")) J.put(q, "check_tts", Boolean.valueOf(args.optBoolean("check_tts", true)));
                return DevProxy.forward("dev.gateway.xfTest", q);
            }
        });

        r.register("voice.doubao.test", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String id = args.has("doubao_app_id")
                        ? args.optString("doubao_app_id", "") : cfgStr("gw.doubaoAppId", "");
                String tok = args.has("doubao_token")
                        ? args.optString("doubao_token", "") : cfgStr("gw.doubaoToken", "");
                if (splitMulti(tok).isEmpty()) {
                    return J.err("", "E_BAD_ARG", "请先填写豆包 Access Token（或 API Key）");
                }
                JSONObject q = J.obj();
                J.put(q, "action", "doubaoTest");
                J.put(q, "doubao_app_id", id);
                J.put(q, "doubao_token", tok);
                if (args.has("doubao_voice")) J.put(q, "doubao_voice", args.optString("doubao_voice", ""));
                if (args.has("doubao_asr_resource")) {
                    J.put(q, "doubao_asr_resource", args.optString("doubao_asr_resource", ""));
                }
                if (args.has("doubao_tts_resource")) {
                    J.put(q, "doubao_tts_resource", args.optString("doubao_tts_resource", ""));
                }
                if (args.has("check_asr")) J.put(q, "check_asr", Boolean.valueOf(args.optBoolean("check_asr", true)));
                if (args.has("check_tts")) J.put(q, "check_tts", Boolean.valueOf(args.optBoolean("check_tts", true)));
                return DevProxy.forward("dev.gateway.doubaoTest", q);
            }
        });

        r.register("ai.test", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String baseUrl = ConfigAgent.normBaseUrl(
                        args.has("baseUrl") ? args.optString("baseUrl", "") : cfgStr("ai.baseUrl", ""));
                String apiKey = (args.has("apiKey") ? args.optString("apiKey", "") : cfgStr("ai.apiKey", "")).trim();
                String model = (args.has("model") ? args.optString("model", "") : cfgStr("ai.model", "")).trim();
                if (baseUrl.isEmpty()) return J.err("", "E_BAD_ARG", "请先填写大模型接口地址 Base URL");
                if (model.isEmpty()) return J.err("", "E_BAD_ARG", "请先填写模型名（Model）");

                String endpoint = baseUrl.endsWith("/chat/completions")
                        ? baseUrl
                        : (baseUrl + "/chat/completions");
                JSONObject d = J.obj();
                J.put(d, "baseUrl", baseUrl);
                J.put(d, "model", model);
                long t0 = System.currentTimeMillis();
                try {
                    JSONArray msgs = new JSONArray();
                    JSONObject u = new JSONObject();
                    u.put("role", "user");
                    u.put("content", "Reply OK");
                    msgs.put(u);
                    JSONObject req = new JSONObject();
                    req.put("model", model);
                    req.put("messages", msgs);
                    req.put("max_tokens", 16);
                    req.put("temperature", 0.1);
                    req.put("stream", false);

                    java.util.Map<String, String> hdr = new java.util.LinkedHashMap<String, String>();
                    if (!apiKey.isEmpty()) hdr.put("Authorization", "Bearer " + apiKey);
                    TlsHttp.Resp resp = TlsHttp.request("POST", endpoint,
                            req.toString().getBytes("UTF-8"),
                            "application/json; charset=UTF-8", hdr, null, true, 12000);
                    J.put(d, "httpCode", Integer.valueOf(resp.code));
                    J.put(d, "latencyMs", Long.valueOf(Math.max(1L, System.currentTimeMillis() - t0)));
                    String txt = resp.text();
                    if (resp.code < 200 || resp.code >= 300) {
                        String em = extractHttpErrorMessage(txt);
                        String code = (resp.code == 401 || resp.code == 403) ? "E_AUTH" : "E_UPSTREAM";
                        return J.err("", code, "接口返回 HTTP " + resp.code + (em.isEmpty() ? "" : ": " + em), d);
                    }
                    String reply = extractLlmReply(txt);
                    J.put(d, "reply", reply);
                    return J.ok("", d);
                } catch (Throwable t) {
                    J.put(d, "latencyMs", Long.valueOf(Math.max(1L, System.currentTimeMillis() - t0)));
                    String em = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                    return J.err("", "E_UPSTREAM", "连接大模型失败：" + em, d);
                }
            }
        });

        r.register("ha.test", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String haUrl = ConfigAgent.normBaseUrl(
                        args.has("url") ? args.optString("url", "") : cfgStr("ha.url", ""));
                String token = (args.has("token") ? args.optString("token", "") : cfgStr("ha.token", "")).trim();
                String agent = (args.has("agent") ? args.optString("agent", "") : cfgStr("ha.agent", "")).trim();
                if (haUrl.isEmpty()) return J.err("", "E_BAD_ARG", "请先填写 Home Assistant 服务地址");
                if (token.isEmpty()) return J.err("", "E_BAD_ARG", "请先填写长期访问令牌（Token）");

                JSONObject d = J.obj();
                J.put(d, "url", haUrl);
                long t0 = System.currentTimeMillis();
                try {
                    java.util.Map<String, String> hdr = new java.util.LinkedHashMap<String, String>();
                    hdr.put("Authorization", "Bearer " + token);
                    TlsHttp.Resp resp = TlsHttp.get(haUrl + "/api/", hdr, null, true);
                    J.put(d, "httpCode", Integer.valueOf(resp.code));
                    J.put(d, "latencyMs", Long.valueOf(Math.max(1L, System.currentTimeMillis() - t0)));
                    String txt = resp.text();
                    if (resp.code == 401 || resp.code == 403) {
                        return J.err("", "E_AUTH", "令牌认证失败（HTTP " + resp.code + "），请检查长期访问令牌", d);
                    }
                    if (resp.code < 200 || resp.code >= 300) {
                        String em = extractHttpErrorMessage(txt);
                        return J.err("", "E_UPSTREAM", "连接 HA 失败（HTTP " + resp.code + "）"
                                + (em.isEmpty() ? "" : ": " + em), d);
                    }
                    String apiMsg = "";
                    try { apiMsg = new JSONObject(txt).optString("message", "").trim(); } catch (Throwable ignore) { }
                    J.put(d, "message", apiMsg.isEmpty() ? "API running." : apiMsg);
                    if (!agent.isEmpty()) {
                        boolean found = false;
                        try {
                            TlsHttp.Resp ag = TlsHttp.get(haUrl + "/api/conversation/agents", hdr, null, true);
                            if (ag.code >= 200 && ag.code < 300) {
                                JSONArray arr = new JSONObject(ag.text()).optJSONArray("agents");
                                if (arr != null) {
                                    for (int i = 0; i < arr.length(); i++) {
                                        JSONObject it = arr.optJSONObject(i);
                                        if (it != null && agent.equals(it.optString("id", ""))) {
                                            found = true;
                                            break;
                                        }
                                    }
                                }
                            }
                        } catch (Throwable ignore) { }
                        J.put(d, "agent", agent);
                        J.put(d, "agentFound", Boolean.valueOf(found));
                    }
                    return J.ok("", d);
                } catch (Throwable t) {
                    J.put(d, "latencyMs", Long.valueOf(Math.max(1L, System.currentTimeMillis() - t0)));
                    String em = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                    return J.err("", "E_UPSTREAM", "连接 Home Assistant 失败：" + em, d);
                }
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
                String nextAsr = null;
                if (args.has("asr_chain") || args.has("gw_asr_chain") || args.has("asrChain")) {
                    String raw = args.optString("asr_chain",
                            args.optString("gw_asr_chain", args.optString("asrChain", "")));
                    java.util.List<String> parsed = parseChain(raw, ASR_PROVIDERS);
                    if (parsed.isEmpty()) {
                        return J.err("", "E_BAD_ARG", "asr_chain 至少需包含 1 个有效识别引擎");
                    }
                    nextAsr = joinList(parsed);
                    J.put(vals, "gw.asrChain", nextAsr);
                }
                String nextTts = null;
                if (args.has("tts_chain") || args.has("gw_tts_chain") || args.has("ttsChain")) {
                    String raw = args.optString("tts_chain",
                            args.optString("gw_tts_chain", args.optString("ttsChain", "")));
                    java.util.List<String> parsed = parseChain(raw, TTS_PROVIDERS);
                    if (parsed.isEmpty()) {
                        return J.err("", "E_BAD_ARG", "tts_chain 至少需包含 1 个有效合成引擎");
                    }
                    nextTts = joinList(parsed);
                    J.put(vals, "gw.ttsChain", nextTts);
                    // 同步兼容字段 gw.ttsEngine（首个在线引擎，全为 local 时保持原样或设为 edge）
                    String compatTts = "";
                    for (int i = 0; i < parsed.size(); i++) {
                        String p = parsed.get(i);
                        if ("doubao".equals(p) || "edge".equals(p) || "xf".equals(p)) {
                            compatTts = p;
                            break;
                        }
                    }
                    if (!compatTts.isEmpty()) J.put(vals, "gw.ttsEngine", compatTts);
                }
                if (nextAsr != null || nextTts != null) {
                    if (!args.has("gw_mode") && !args.has("mode")) {
                        J.put(vals, "gw.mode", "direct_ai");
                    }
                }
                mapStr(vals, args, "gw.url", "gw_url", "url");
                if (args.has("gw_protocol") || args.has("gw_gateway_format") || args.has("protocol")) {
                    String proto = args.optString("gw_protocol",
                            args.optString("gw_gateway_format", args.optString("protocol", "auto"))).trim();
                    if (!"r1_gateway".equals(proto) && !"openai".equals(proto)) proto = "auto";
                    J.put(vals, "gw.gatewayFormat", proto);
                }
                mapStr(vals, args, "gw.gatewayApiKey", "gw_api_key", "gatewayApiKey");
                mapStr(vals, args, "gw.gatewayAsrModel", "gw_openai_asr_model", "gatewayAsrModel");
                mapStr(vals, args, "gw.gatewayTtsModel", "gw_tts_model", "gatewayTtsModel");
                mapStr(vals, args, "gw.gatewayTtsVoice", "gw_tts_voice", "gatewayTtsVoice");
                if (args.has("gw_llm_route") || args.has("llmRoute")) {
                    String lr = args.optString("gw_llm_route", args.optString("llmRoute", "device")).trim();
                    if (!"gateway".equals(lr)) lr = "device";
                    J.put(vals, "gw.llmRoute", lr);
                }
                mapStr(vals, args, "gw.sfKey", "sf_key", "sfKey");
                mapStr(vals, args, "gw.doubaoAppId", "doubao_app_id", "doubaoAppId");
                mapStr(vals, args, "gw.doubaoToken", "doubao_token", "doubaoToken");
                mapStr(vals, args, "gw.doubaoVoice", "doubao_voice", "doubaoVoice");
                mapStr(vals, args, "gw.doubaoAsrResource", "doubao_asr_resource", "doubaoAsrResource");
                mapStr(vals, args, "gw.doubaoTtsResource", "doubao_tts_resource", "doubaoTtsResource");
                if (args.has("doubao_asr_stream") || args.has("doubaoAsrStream")) {
                    J.put(vals, "gw.doubaoAsrStream", Boolean.valueOf(
                            args.optBoolean("doubao_asr_stream", args.optBoolean("doubaoAsrStream", true))));
                }
                if (args.has("xf_asr_stream") || args.has("xfAsrStream")) {
                    J.put(vals, "gw.xfAsrStream", Boolean.valueOf(
                            args.optBoolean("xf_asr_stream", args.optBoolean("xfAsrStream", true))));
                }
                if (args.has("gw_asr_stream") || args.has("gwAsrStream")) {
                    J.put(vals, "gw.asrStream", Boolean.valueOf(
                            args.optBoolean("gw_asr_stream", args.optBoolean("gwAsrStream", true))));
                }
                if (args.has("gw_tts_stream") || args.has("gwTtsStream")) {
                    J.put(vals, "gw.ttsStream", Boolean.valueOf(
                            args.optBoolean("gw_tts_stream", args.optBoolean("gwTtsStream", true))));
                }
                mapStr(vals, args, "gw.xfAppId", "app_id", "appId");
                mapStr(vals, args, "gw.xfApiKey", "api_key", "apiKey");
                mapStr(vals, args, "gw.xfApiSecret", "api_secret", "apiSecret");
                mapStr(vals, args, "gw.edgeVoice", "edge_voice", "edgeVoice");
                if (vals.has("gw.edgeVoice")) J.put(vals, "voice.ttsVoice", vals.optString("gw.edgeVoice", ""));
                mapStr(vals, args, "gw.xfVoice", "xf_voice", "xfVoice");
                if (vals.has("gw.xfVoice")) J.put(vals, "voice.xfVoice", vals.optString("gw.xfVoice", ""));
                mapStr(vals, args, "gw.asrModel", "asr_model", "asrModel");
                if (args.has("tts_engine") || args.has("ttsEngine")) {
                    String e = args.optString("tts_engine", args.optString("ttsEngine", "edge"));
                    if (!"gw".equals(e) && !"doubao".equals(e) && !"edge".equals(e)
                            && !"xf".equals(e) && !"local".equals(e)) {
                        return J.err("", "E_BAD_ARG", "tts_engine 只能是 local、gw、doubao、edge 或 xf");
                    }
                    if (!"local".equals(e)) {
                        J.put(vals, "gw.ttsEngine", e);
                        J.put(vals, "voice.ttsEngine", e);
                    }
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

        /* ---------- 网关总开关（对齐老汪 /gateway_toggle）---------- */
        r.register("gateway.toggle", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                boolean cur = ConfigAgent.getBool("gw.enabled");
                boolean next = args.has("on") ? args.optBoolean("on", false)
                        : (args.has("enabled") ? args.optBoolean("enabled", false) : !cur);
                String mode = args.optString("gw_mode", args.optString("mode", cfgStr("gw.mode", "direct_ai")));
                if (!"direct_ai".equals(mode) && !"gateway".equals(mode) && !"xiaoai".equals(mode)) {
                    mode = "direct_ai";
                }
                java.util.List<String> asr = args.has("asr_chain")
                        ? parseChain(args.optString("asr_chain", ""), ASR_PROVIDERS)
                        : parseChain(cfgStr("gw.asrChain", ""), ASR_PROVIDERS);
                java.util.List<String> tts = args.has("tts_chain")
                        ? parseChain(args.optString("tts_chain", ""), TTS_PROVIDERS)
                        : parseChain(cfgStr("gw.ttsChain", ""), TTS_PROVIDERS);
                JSONObject vals = J.obj();
                J.put(vals, "gw.enabled", Boolean.valueOf(next));
                if (args.has("gw_mode") || args.has("mode")) J.put(vals, "gw.mode", mode);
                if (args.has("asr_chain")) J.put(vals, "gw.asrChain", joinList(asr));
                if (args.has("tts_chain")) J.put(vals, "gw.ttsChain", joinList(tts));
                String err = ConfigAgent.setAll(vals);
                if (err != null) return J.err("", err, "切换失败");
                JSONObject d = J.obj();
                J.put(d, "on", next);
                J.put(d, "gw_mode", mode);
                J.put(d, "asr_chain", joinList(configuredAsrChain()));
                J.put(d, "tts_chain", joinList(configuredTtsChain()));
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

        boolean gwOn = ConfigAgent.getBool("gw.enabled");
        if (gwOn) {
            java.util.List<String> tts = effectiveTtsChain();
            for (int i = 0; i < tts.size(); i++) {
                String eng = tts.get(i);
                if ("local".equals(eng)) break;
                JSONObject q = J.obj();
                J.put(q, "action", "ttsPreview");
                J.put(q, "engine", eng);
                J.put(q, "voice", "gw".equals(eng) ? cfgStr("gw.gatewayTtsVoice", "alloy")
                        : ("doubao".equals(eng) ? cfgStr("gw.doubaoVoice", "zh_female_vv_uranus_bigtts")
                                : ("xf".equals(eng) ? cfgStr("gw.xfVoice", "") : cfgStr("gw.edgeVoice", ""))));
                J.put(q, "text", text);
                JSONObject r2 = DevProxy.forward("dev.gateway.ttsPreview", q);
                if (r2 != null && r2.optBoolean("ok", false)) {
                    JSONObject d = J.obj();
                    J.put(d, "text", text);
                    J.put(d, "via", "tts:" + eng);
                    return J.ok("", d);
                }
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
        J.put(d, "asrBackSilMs", Integer.valueOf(ConfigAgent.getInt("voice.asrBackSilMs", 800)));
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

    private static final String[] ASR_PROVIDERS = {"unisound", "gw", "doubao", "sf_direct", "xf"};
    private static final String[] TTS_PROVIDERS = {"local", "gw", "doubao", "edge", "xf"};

    private static String extractHttpErrorMessage(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.isEmpty()) return "";
        try {
            JSONObject jo = new JSONObject(t);
            JSONObject err = jo.optJSONObject("error");
            if (err != null) {
                String m = err.optString("message", "").trim();
                if (!m.isEmpty()) return m;
            }
            String m = jo.optString("message", jo.optString("detail", "")).trim();
            if (!m.isEmpty()) return m;
        } catch (Throwable ignore) { }
        return t.length() > 140 ? t.substring(0, 140) : t;
    }

    private static String extractLlmReply(String raw) {
        if (raw == null) return "";
        try {
            JSONObject jo = new JSONObject(raw.trim());
            JSONArray choices = jo.optJSONArray("choices");
            if (choices != null && choices.length() > 0) {
                JSONObject c0 = choices.optJSONObject(0);
                if (c0 != null) {
                    JSONObject msg = c0.optJSONObject("message");
                    if (msg != null) {
                        String c = msg.optString("content", "").trim();
                        if (!c.isEmpty()) return c;
                    }
                    String txt = c0.optString("text", "").trim();
                    if (!txt.isEmpty()) return txt;
                }
            }
            JSONObject msg = jo.optJSONObject("message");
            if (msg != null) return msg.optString("content", "").trim();
        } catch (Throwable ignore) { }
        return "";
    }

    private static java.util.List<String> splitMulti(String raw) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        if (raw == null) return out;
        String[] parts = raw.split("[,;，；\\r\\n]+");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i].trim();
            if (p.length() > 0 && !out.contains(p)) out.add(p);
        }
        return out;
    }

    private static String joinList(java.util.List<String> ls) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ls.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(ls.get(i));
        }
        return sb.toString();
    }

    private static java.util.List<String> parseChain(String raw, String[] allowed) {
        java.util.List<String> items = splitMulti(raw);
        java.util.List<String> out = new java.util.ArrayList<String>();
        for (int i = 0; i < items.size(); i++) {
            String t = items.get(i).toLowerCase(java.util.Locale.ROOT);
            if ("gateway_sf".equals(t)) t = "sf_direct";
            for (int j = 0; j < allowed.length; j++) {
                if (allowed[j].equals(t) && !out.contains(t)) {
                    out.add(t);
                    break;
                }
            }
        }
        return out;
    }

    private static java.util.List<String> configuredAsrChain() {
        java.util.List<String> parsed = parseChain(cfgStr("gw.asrChain", ""), ASR_PROVIDERS);
        if (!parsed.isEmpty()) return parsed;
        if ("xfyun".equalsIgnoreCase(cfgStr("gw.asrModel", ""))) {
            return java.util.Arrays.asList("xf", "sf_direct");
        }
        return java.util.Arrays.asList("sf_direct", "xf");
    }

    private static java.util.List<String> effectiveAsrChain() {
        if (!Boolean.TRUE.equals(cfgRaw("gw.enabled"))) {
            return java.util.Collections.singletonList("unisound");
        }
        return configuredAsrChain();
    }

    private static java.util.List<String> configuredTtsChain() {
        java.util.List<String> parsed = parseChain(cfgStr("gw.ttsChain", ""), TTS_PROVIDERS);
        if (!parsed.isEmpty()) return parsed;
        String eng = cfgStr("gw.ttsEngine", "edge");
        if ("gw".equalsIgnoreCase(eng)) {
            return java.util.Arrays.asList("gw", "edge", "xf", "local");
        }
        if ("doubao".equalsIgnoreCase(eng)) {
            return java.util.Arrays.asList("doubao", "edge", "xf", "local");
        }
        if ("xf".equalsIgnoreCase(eng)) {
            return java.util.Arrays.asList("xf", "edge", "local");
        }
        return java.util.Arrays.asList("edge", "xf", "local");
    }

    private static java.util.List<String> effectiveTtsChain() {
        if (!Boolean.TRUE.equals(cfgRaw("gw.enabled"))) {
            return java.util.Collections.singletonList("local");
        }
        return configuredTtsChain();
    }

    private static boolean isFactorySpeakerOverridden() {
        if (!Boolean.TRUE.equals(cfgRaw("gw.enabled"))) return false;
        java.util.List<String> tts = effectiveTtsChain();
        return !tts.isEmpty() && !"local".equals(tts.get(0));
    }

    /** 网关配置快照，字段名对齐老汪 /xf_config（snake_case） */
    private static JSONObject gatewaySnapshot() {
        JSONObject d = J.obj();
        J.put(d, "enabled", cfgRaw("gw.enabled"));
        J.put(d, "gw_mode", cfgStr("gw.mode", "direct_ai"));
        J.put(d, "gw_url", cfgStr("gw.url", ""));
        J.put(d, "gw_protocol", cfgStr("gw.gatewayFormat", "auto"));
        J.put(d, "gw_api_key", cfgStr("gw.gatewayApiKey", ""));
        J.put(d, "gw_openai_asr_model", cfgStr("gw.gatewayAsrModel", "whisper-1"));
        J.put(d, "gw_tts_model", cfgStr("gw.gatewayTtsModel", "tts-1"));
        J.put(d, "gw_tts_voice", cfgStr("gw.gatewayTtsVoice", "alloy"));
        J.put(d, "gw_llm_route", cfgStr("gw.llmRoute", "device"));
        J.put(d, "asr_chain", joinList(configuredAsrChain()));
        J.put(d, "tts_chain", joinList(configuredTtsChain()));
        J.put(d, "sf_key", cfgStr("gw.sfKey", ""));
        J.put(d, "doubao_app_id", cfgStr("gw.doubaoAppId", ""));
        J.put(d, "doubao_token", cfgStr("gw.doubaoToken", ""));
        J.put(d, "doubao_voice", cfgStr("gw.doubaoVoice", "zh_female_vv_uranus_bigtts"));
        J.put(d, "doubao_asr_resource", cfgStr("gw.doubaoAsrResource", "volc.seedasr.sauc.duration"));
        J.put(d, "doubao_tts_resource", cfgStr("gw.doubaoTtsResource", "seed-tts-2.0"));
        J.put(d, "doubao_asr_stream", Boolean.valueOf(ConfigAgent.getBool("gw.doubaoAsrStream")));
        J.put(d, "xf_asr_stream", Boolean.valueOf(ConfigAgent.getBool("gw.xfAsrStream")));
        J.put(d, "gw_asr_stream", Boolean.valueOf(ConfigAgent.getBool("gw.asrStream")));
        J.put(d, "gw_tts_stream", Boolean.valueOf(ConfigAgent.getBool("gw.ttsStream")));
        J.put(d, "app_id", cfgStr("gw.xfAppId", ""));
        J.put(d, "api_key", cfgStr("gw.xfApiKey", ""));
        J.put(d, "api_secret", cfgStr("gw.xfApiSecret", ""));
        J.put(d, "edge_voice", cfgStr("gw.edgeVoice", "zh-CN-XiaoxiaoNeural"));
        J.put(d, "xf_voice", cfgStr("gw.xfVoice", ""));
        J.put(d, "tts_engine", cfgStr("gw.ttsEngine", "edge"));
        J.put(d, "chat_rounds", cfgRaw("gw.chatRounds"));
        J.put(d, "asr_model", cfgStr("gw.asrModel", "FunAudioLLM/SenseVoiceSmall"));
        J.put(d, "factory_speaker_overridden", Boolean.valueOf(isFactorySpeakerOverridden()));
        J.put(d, "note", "全功能已原生直连，支持 ASR/TTS 独立组合与多主备");
        return d;
    }

    /** 构造原厂 CustomApiManager.handleModifyWakeUpWord(Map) 所需参数（键名严格为 wakeUpWord） */
    public static JSONObject buildModifyWakeUpArgs(String word) {
        return J.put(J.obj(), "wakeUpWord", word == null ? "" : word.trim());
    }

    /**
     * 读原厂当前生效的主唤醒词列表。
     *
     * ★ 为什么不能把 getEffectWakeupword 放第一：
     *   播放音乐期间，PlaybackWakeupSync/原厂会把「继续播放」「暂停播放」「上一首」等
     *   免唤醒词一并写入 effectiveWakeupword（SharedPreferences 无序 StringSet）；
     *   若先读它再取首元素，哈希迭代经常把「继续播放」排在第一位，导致 UI 误显示为
     *   当前生效唤醒词。因此优先读 getActuallyMainWakeupWord / getWakeupWord，
     *   且 collectWords 会过滤掉播放期免唤醒控制词。
     */
    private static java.util.List<String> readFactoryWakeWords() {
        String[] ms = {"getActuallyMainWakeupWord", "getWakeupWord", "getEffectWakeupword"};
        for (int i = 0; i < ms.length; i++) {
            java.util.List<String> ws = readFactoryWakeWordsByMethod(ms[i]);
            if (!ws.isEmpty()) return ws;
        }
        return java.util.Collections.emptyList();
    }

    private static java.util.List<String> readFactoryWakeWordsByMethod(String method) {
        JSONObject q = J.obj();
        J.put(q, "m", method);
        JSONObject r = DevProxy.forward("dev.prefs", q);
        if (r == null || !r.optBoolean("ok", false)) return java.util.Collections.emptyList();
        JSONObject data = r.optJSONObject("data");
        if (data == null) return java.util.Collections.emptyList();
        return collectWords(data.opt("ret"));
    }

    /** 原厂返回可能是 String / List / JSONArray，提取全部有效主唤醒词（保序去重，跳过播放免唤醒词） */
    public static java.util.List<String> collectWords(Object ret) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<String>();
        if (ret == null || ret == JSONObject.NULL) return java.util.Collections.emptyList();
        if (ret instanceof String) {
            String w = clean((String) ret);
            if (w.length() > 0 && !isPlaybackWakeFreeWord(w)) out.add(w);
        } else if (ret instanceof org.json.JSONArray) {
            org.json.JSONArray a = (org.json.JSONArray) ret;
            for (int i = 0; i < a.length(); i++) {
                String w = clean(a.optString(i, ""));
                if (w.length() > 0 && !isPlaybackWakeFreeWord(w)) out.add(w);
            }
        } else if (ret instanceof java.util.List) {
            java.util.List<?> l = (java.util.List<?>) ret;
            for (int i = 0; i < l.size(); i++) {
                Object o = l.get(i);
                String w = clean(o == null ? "" : String.valueOf(o));
                if (w.length() > 0 && !isPlaybackWakeFreeWord(w)) out.add(w);
            }
        } else {
            String w = clean(String.valueOf(ret));
            if (w.length() > 0 && !isPlaybackWakeFreeWord(w)) out.add(w);
        }
        return new java.util.ArrayList<String>(out);
    }

    /** 原厂返回可能是 String / List / JSONArray，统一挖出第一个有效主唤醒词（跳过播放免唤醒词） */
    public static String pickWord(Object ret) {
        java.util.List<String> ws = collectWords(ret);
        return ws.isEmpty() ? "" : ws.get(0);
    }

    /**
     * 从原厂主唤醒词列表中选择展示用的"当前实际生效"词：
     *   因 UserPerferenceUtil.getMainWakeupWord() 返回 HashSet（无序）且恒合并出厂默认词，
     *   列表常同时含 ["小讯小讯", "自定义词"]。
     *   ① saved 非空且确实在列表中 → 返回 saved（准确反映自定义词已生效）
     *   ② 否则优先返回非出厂默认的自定义词
     *   ③ 否则返回首元素（若 saved 不在列表里，诚实返回原厂实际词以触发不一致提示）
     */
    public static String pickWordPreferred(Object ret, String preferred) {
        java.util.List<String> ws = collectWords(ret);
        if (ws.isEmpty()) return "";
        String p = preferred == null ? "" : preferred.trim();
        if (p.length() > 0 && ws.contains(p)) return p;
        for (int i = 0; i < ws.size(); i++) {
            String w = ws.get(i);
            if (!FACTORY_DEFAULT_WAKEUP.equals(w) && !"交接手续".equals(w)) {
                return w;
            }
        }
        return ws.get(0);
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
