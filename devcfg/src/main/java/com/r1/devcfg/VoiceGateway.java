package com.r1.devcfg;

import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 自建语音网关引擎（纯 Java 复刻老汪 GatewayClient + GatewayGuard 核心链路，无激活码/无心跳校验）。
 *
 * ── 工作流 ─────────────────────────────────────────────────
 *   1. 配置开启 (gw.enabled=true) 后自动置位 ANTConfigPreference.saveRecognizerRecording = true，
 *      让原厂 IAudioSourceAEC 把 4 麦回声消除后的 PCM 写入 /sdcard/unisound/record/asr/。
 *   2. GatewayGuard 挂在 ANTPipeline 头部，拦截唤醒 / 录音结束 / 识别结果：
 *      · onWakeupResult      → 防抖 + 暂停音乐 + 播 /ack 提示音 + 进入 ASR 拾音
 *      · onASREventRecordingStop / RecognitionEnd / Error
 *                            → 取最新 .pcm 抽出第 0 声道转为 16kHz 单声道 WAV
 *                            → multipart POST <gw_url>/asr 拿转写 text
 *                            → GET <gw_url>/nlu?text=...（附带 AI / HA / 语音 Key 请求头）
 *                            → 分发 action（音量/播控/闹钟）/ music / book / reply TTS
 *      · TTS 播报            → 拉取 <gw_url>/tts 音频交由 MediaPlayer 播报，并按 chatRounds 自动续聊
 */
final class VoiceGateway {

    private static final String PREFS = "gateway_prefs";
    private static final int SAMPLE_RATE = 16000;
    private static final int MIN_PCM_BYTES = 8000;
    private static final int MAX_PCM_BYTES = 50 * 1024 * 1024;
    private static final int DEFAULT_ASR_MAX_SEC = 25;
    private static volatile int asrMaxDurationSec = DEFAULT_ASR_MAX_SEC;

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();
    private static final ExecutorService ACK_EXEC = Executors.newSingleThreadExecutor();
    private static volatile Handler mainHandler;
    private static final AtomicBoolean SESSION_BUSY = new AtomicBoolean(false);

    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h == null) {
            try {
                h = new Handler(Looper.getMainLooper());
                mainHandler = h;
            } catch (Throwable ignore) { }
        }
        return h;
    }

    private static void postMain(Runnable r, long delayMs) {
        Handler h = mainHandler();
        if (h == null) return;
        if (delayMs > 0) h.postDelayed(r, delayMs);
        else h.post(r);
    }

    private static void removeMain(Runnable r) {
        Handler h = mainHandler();
        if (h != null && r != null) h.removeCallbacks(r);
    }

    private static final String XIAOAI_PKG = "com.xiaomi.xiaoailite";

    private static volatile boolean gwEnabled = false;
    private static volatile String gwMode = "gateway"; // gateway | direct_ai
    private static volatile boolean aiEnabled = false;
    private static volatile String aiEngineMode = "api"; // legacy compat
    private static volatile boolean xiaoaiEnabled = false;
    private static volatile boolean muteBootSound = false;
    private static volatile String gwUrl = "";
    private static volatile String asrModel = "FunAudioLLM/SenseVoiceSmall";
    private static volatile String sfKey = "";
    private static volatile String ttsEngine = "edge";
    private static volatile String edgeVoice = "zh-CN-XiaoxiaoNeural";
    private static volatile String xfAppId = "";
    private static volatile String xfApiKey = "";
    private static volatile String xfApiSecret = "";
    private static volatile String xfVoice = "";
    private static volatile int chatRounds = 5;
    private static volatile boolean prefsLoaded = false;
    private static final List<JSONObject> DIRECT_HISTORY = new ArrayList<JSONObject>();

    private static volatile long lastWakeupMs = 0L;
    private static volatile long lastWakeFreeMs = 0L;
    private static volatile String lastWakeFreeCmd = "";
    private static volatile long sessionStartMs = 0L;
    private static volatile long lastChatAtMs = 0L;
    private static volatile int chatLeft = 0;
    private static volatile boolean musicPausedByWakeup = false;
    private static volatile long wakeupHubPauseEpoch = -1L;
    private static volatile long lastObservedPauseEpoch = -1L;
    private static volatile boolean syntheticWakeup = false;
    private static volatile boolean factoryUtteranceHandled = false;
    private static volatile boolean factoryLoadingLightOn = false;
    private static volatile String convId = "";
    private static volatile Object lastCtx;
    private static volatile Object lastLight;
    private static volatile Runnable watchdogTask;
    private static volatile File lastRecordingFile;

    private VoiceGateway() { }

    // ==================== 配置同步 ====================

    private static Object prefsOf(Object ctx) {
        if (ctx == null) return null;
        try {
            Method m = ctx.getClass().getMethod("getSharedPreferences", String.class, int.class);
            return m.invoke(ctx, PREFS, Integer.valueOf(0));
        } catch (Throwable ignore) {
            return null;
        }
    }

    private static boolean spBool(Object sp, String k, boolean def) {
        try {
            Object v = sp.getClass().getMethod("getBoolean", String.class, boolean.class)
                    .invoke(sp, k, Boolean.valueOf(def));
            return v instanceof Boolean ? ((Boolean) v).booleanValue() : def;
        } catch (Throwable ignore) { return def; }
    }

    private static String spStr(Object sp, String k, String def) {
        try {
            Object v = sp.getClass().getMethod("getString", String.class, String.class)
                    .invoke(sp, k, def);
            return v == null ? def : String.valueOf(v);
        } catch (Throwable ignore) { return def; }
    }

    private static int spInt(Object sp, String k, int def) {
        try {
            Object v = sp.getClass().getMethod("getInt", String.class, int.class)
                    .invoke(sp, k, Integer.valueOf(def));
            return v instanceof Number ? ((Number) v).intValue() : def;
        } catch (Throwable ignore) { return def; }
    }

    static synchronized void initFromPrefs(Object ctx) {
        Object sp = prefsOf(ctx);
        if (sp == null) return;
        try {
            gwEnabled = spBool(sp, "enabled", false);
            gwMode = def(spStr(sp, "gw_mode", ""), "gateway");
            aiEnabled = spBool(sp, "ai_enabled", false);
            aiEngineMode = def(spStr(sp, "ai_engine_mode", ""), "api");
            xiaoaiEnabled = spBool(sp, "xiaoai_enabled", false);
            gwUrl = normUrl(spStr(sp, "gw_url", ""));
            sfKey = nz(spStr(sp, "sf_api_key", ""));
            asrModel = def(spStr(sp, "asr_model", ""), "FunAudioLLM/SenseVoiceSmall");
            ttsEngine = def(spStr(sp, "tts_engine", ""), "edge");
            edgeVoice = def(spStr(sp, "edge_voice", ""), "zh-CN-XiaoxiaoNeural");
            xfAppId = nz(spStr(sp, "xf_app_id", ""));
            xfApiKey = nz(spStr(sp, "xf_api_key", ""));
            xfApiSecret = nz(spStr(sp, "xf_api_secret", ""));
            xfVoice = nz(spStr(sp, "xf_voice", ""));
            chatRounds = spInt(sp, "chat_rounds", 5);
            asrMaxDurationSec = clampAsrSec(spInt(sp, "asr_max_sec", DEFAULT_ASR_MAX_SEC));
            muteBootSound = spBool(sp, "mute_boot_sound", false);
            prefsLoaded = true;
            applyRecordingFlag(!isXiaoaiActive() && isGatewayActive());
            PlaybackWakeupSync.start(ctx);
        } catch (Throwable t) {
            L.w("[gw] 读取配置失败: " + t.getMessage());
        }
    }

    static synchronized void writeConfig(Object ctx, JSONObject values) {
        if (values == null) return;
        ensurePrefsLoaded(ctx);
        prefsLoaded = true;
        boolean touched = false;
        Object ed = null;
        Object sp = prefsOf(ctx);
        if (sp != null) {
            try { ed = sp.getClass().getMethod("edit").invoke(sp); } catch (Throwable ignore) { }
        }
        if (values.has("ai_enabled")) {
            aiEnabled = asBool(values.opt("ai_enabled"));
            edPutBool(ed, "ai_enabled", aiEnabled);
            touched = true;
        }
        if (values.has("ai_engine_mode")) {
            String am = nz(values.optString("ai_engine_mode", "api"));
            if (!"xiaoai".equals(am)) am = "api";
            aiEngineMode = am;
            edPutStr(ed, "ai_engine_mode", aiEngineMode);
            touched = true;
        }
        if (values.has("xiaoai_enabled")) {
            xiaoaiEnabled = asBool(values.opt("xiaoai_enabled"));
            edPutBool(ed, "xiaoai_enabled", xiaoaiEnabled);
            touched = true;
        }
        if (values.has("mute_boot_sound")) {
            muteBootSound = asBool(values.opt("mute_boot_sound"));
            edPutBool(ed, "mute_boot_sound", muteBootSound);
            touched = true;
        }
        if (values.has("gw_enabled")) {
            gwEnabled = asBool(values.opt("gw_enabled"));
            edPutBool(ed, "enabled", gwEnabled);
            touched = true;
        }
        if (values.has("gw_mode")) {
            String m = nz(values.optString("gw_mode", "gateway"));
            if (!"gateway".equals(m) && !"direct_ai".equals(m) && !"xiaoai".equals(m)) m = "gateway";
            gwMode = m;
            edPutStr(ed, "gw_mode", gwMode);
            touched = true;
        }
        if (values.has("gw_url")) {
            gwUrl = normUrl(values.optString("gw_url", ""));
            edPutStr(ed, "gw_url", gwUrl);
            touched = true;
        }
        if (values.has("gw_sf_key")) {
            sfKey = nz(values.optString("gw_sf_key", ""));
            edPutStr(ed, "sf_api_key", sfKey);
            touched = true;
        }
        if (values.has("gw_asr_model")) {
            asrModel = def(values.optString("gw_asr_model", ""), "FunAudioLLM/SenseVoiceSmall");
            edPutStr(ed, "asr_model", asrModel);
            touched = true;
        }
        if (values.has("gw_tts_engine")) {
            ttsEngine = def(values.optString("gw_tts_engine", ""), "edge");
            edPutStr(ed, "tts_engine", ttsEngine);
            touched = true;
        }
        if (values.has("gw_edge_voice")) {
            edgeVoice = def(values.optString("gw_edge_voice", ""), "zh-CN-XiaoxiaoNeural");
            edPutStr(ed, "edge_voice", edgeVoice);
            touched = true;
        }
        if (values.has("gw_xf_app_id")) {
            xfAppId = nz(values.optString("gw_xf_app_id", ""));
            edPutStr(ed, "xf_app_id", xfAppId);
            touched = true;
        }
        if (values.has("gw_xf_api_key")) {
            xfApiKey = nz(values.optString("gw_xf_api_key", ""));
            edPutStr(ed, "xf_api_key", xfApiKey);
            touched = true;
        }
        if (values.has("gw_xf_api_secret")) {
            xfApiSecret = nz(values.optString("gw_xf_api_secret", ""));
            edPutStr(ed, "xf_api_secret", xfApiSecret);
            touched = true;
        }
        if (values.has("gw_xf_voice")) {
            xfVoice = nz(values.optString("gw_xf_voice", ""));
            edPutStr(ed, "xf_voice", xfVoice);
            touched = true;
        }
        if (values.has("gw_chat_rounds")) {
            try { chatRounds = Integer.parseInt(String.valueOf(values.opt("gw_chat_rounds")).trim()); }
            catch (Throwable ignore) { }
            if (chatRounds < 0) chatRounds = 0;
            if (chatRounds > 20) chatRounds = 20;
            if (ed != null) {
                try {
                    ed.getClass().getMethod("putInt", String.class, int.class)
                            .invoke(ed, "chat_rounds", Integer.valueOf(chatRounds));
                } catch (Throwable ignore) { }
            }
            touched = true;
        }
        if (values.has("asr_max_duration")) {
            try { asrMaxDurationSec = clampAsrSec(Integer.parseInt(String.valueOf(values.opt("asr_max_duration")).trim())); }
            catch (Throwable ignore) { }
            if (ed != null) {
                try {
                    ed.getClass().getMethod("putInt", String.class, int.class)
                            .invoke(ed, "asr_max_sec", Integer.valueOf(asrMaxDurationSec));
                } catch (Throwable ignore) { }
            }
            touched = true;
        }
        if (touched) {
            if (ed != null) {
                try {
                    ed.getClass().getMethod("apply").invoke(ed);
                } catch (Throwable ignore) {
                    try { ed.getClass().getMethod("commit").invoke(ed); } catch (Throwable ignore2) { }
                }
            }
            applyRecordingFlag(!isXiaoaiActive() && isGatewayActive());
            L.i("[gw] 网关配置已同步 enabled=" + gwEnabled + " mode=" + gwMode + " url=" + gwUrl
                    + " xiaoai=" + xiaoaiEnabled + " aiEnabled=" + aiEnabled
                    + " tts=" + ttsEngine + " rounds=" + chatRounds);
        }
    }

    private static void edPutBool(Object ed, String k, boolean v) {
        if (ed == null) return;
        try {
            ed.getClass().getMethod("putBoolean", String.class, boolean.class)
                    .invoke(ed, k, Boolean.valueOf(v));
        } catch (Throwable ignore) { }
    }

    private static void edPutStr(Object ed, String k, String v) {
        if (ed == null) return;
        try {
            ed.getClass().getMethod("putString", String.class, String.class)
                    .invoke(ed, k, v);
        } catch (Throwable ignore) { }
    }

    static JSONObject readConfig(Object ctx) {
        ensurePrefsLoaded(ctx);
        JSONObject o = J.obj();
        J.put(o, "enabled", Boolean.valueOf(gwEnabled));
        J.put(o, "gw_mode", gwMode);
        J.put(o, "ai_enabled", Boolean.valueOf(aiEnabled));
        J.put(o, "ai_engine_mode", aiEngineMode);
        J.put(o, "xiaoai_enabled", Boolean.valueOf(xiaoaiEnabled));
        J.put(o, "mute_boot_sound", Boolean.valueOf(muteBootSound));
        J.put(o, "gw_url", gwUrl);
        J.put(o, "asr_model", asrModel);
        J.put(o, "tts_engine", ttsEngine);
        J.put(o, "edge_voice", edgeVoice);
        J.put(o, "xf_voice", xfVoice);
        J.put(o, "chat_rounds", Integer.valueOf(chatRounds));
        J.put(o, "has_sf_key", Boolean.valueOf(!sfKey.isEmpty()));
        J.put(o, "has_xf", Boolean.valueOf(!xfAppId.isEmpty() && !xfApiKey.isEmpty() && !xfApiSecret.isEmpty()));
        return o;
    }

    private static void ensurePrefsLoaded(Object ctx) {
        if (ctx != null && !prefsLoaded) {
            initFromPrefs(ctx);
        }
    }

    private static boolean isXiaoaiActive() {
        return xiaoaiEnabled || (gwEnabled && "xiaoai".equals(gwMode));
    }

    private static boolean isGatewayActive() {
        if (!gwEnabled) return false;
        if ("direct_ai".equals(gwMode)) return true;
        return !gwUrl.isEmpty();
    }

    static boolean isActive(Object ctx) {
        ensurePrefsLoaded(ctx);
        return isXiaoaiActive() || isGatewayActive();
    }

    static boolean isBootSoundMuted(Object ctx) {
        ensurePrefsLoaded(ctx);
        return muteBootSound;
    }

    private static void applyRecordingFlag(boolean on) {
        try {
            Class<?> pref = Class.forName("com.unisound.vui.common.config.ANTConfigPreference");
            Field f = pref.getField("saveRecognizerRecording");
            f.setBoolean(null, on);
        } catch (Throwable ignore) { }
    }

    // ==================== GatewayGuard 生命周期回调 ====================

    static boolean onWakeupResult(final Object ctx, final Object light, final Object appCtx, String result) {
        ensurePrefsLoaded(appCtx);
        String wakeText = extractFactoryAsrText(result, false).trim();
        if (!wakeText.isEmpty() && !matchesMainWakeWord(appCtx, wakeText)) {
            IntentRouter.Decision dec = IntentRouter.decide(
                    wakeText, hasHaConfigured(appCtx), hasWeatherConfigured(appCtx));
            if (dec.route != IntentRouter.Route.FALLBACK) {
                long now = System.currentTimeMillis();
                if (now - lastWakeFreeMs < 700L && wakeText.equals(lastWakeFreeCmd)) {
                    return true;
                }
                lastWakeFreeMs = now;
                lastWakeFreeCmd = wakeText;
                lastCtx = ctx;
                if (light != null) lastLight = light;
                L.i("[wake-free] 免唤醒指令命中: [" + wakeText + "] route=" + dec.route + " action=" + dec.action);
                final IntentRouter.Decision fDec = dec;
                EXEC.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            executeWakeFreeDecision(appCtx, ctx, light, fDec);
                        } catch (Throwable t) {
                            L.w("[wake-free] 执行异常: " + t.getMessage());
                        }
                    }
                });
                return true;
            }
        }
        if (isActive(appCtx)) {
            return onWakeup(ctx, light, appCtx);
        }
        onFactoryWakeup(ctx, light, appCtx);
        return false;
    }

    static boolean matchesMainWakeWord(Object appCtx, String wakeText) {
        String norm = wakeText.replaceAll("[\\s，。！？,.!?]+", "").toLowerCase();
        if (norm.isEmpty()) return true;
        if ("小讯小讯".equals(norm) || "小迅小迅".equals(norm)) return true;
        if (appCtx != null) {
            try {
                Class<?> upCls = Class.forName("com.unisound.vui.util.UserPerferenceUtil");
                Class<?> ctxCls = Class.forName("android.content.Context");
                Object raw = upCls.getMethod("getWakeupWord", ctxCls).invoke(null, appCtx);
                if (raw instanceof List) {
                    List<?> ls = (List<?>) raw;
                    for (int i = 0; i < ls.size(); i++) {
                        Object item = ls.get(i);
                        if (item == null) continue;
                        String w = String.valueOf(item).replaceAll("[\\s，。！？,.!?]+", "").toLowerCase();
                        if (!w.isEmpty() && norm.equals(w)) return true;
                    }
                }
            } catch (Throwable ignore) { }
        }
        return false;
    }

    static boolean onWakeup(Object ctx, Object light, final Object appCtx) {
        if (!isActive(appCtx)) return false;
        long now = System.currentTimeMillis();
        if (now - lastWakeupMs < 1500L) {
            return true;
        }
        lastWakeupMs = now;
        lastCtx = ctx;
        if (light != null) lastLight = light;

        if (isXiaoaiActive()) {
            JSONObject st = xiaoaiState(appCtx);
            if (!st.optBoolean("installed", false)) {
                speakAsync(appCtx, "未安装小爱同学 Lite，请先通过 ADB 安装或在语音设置中关闭小爱接管");
                scheduleRestoreWakeup(ctx, light, 1800L);
                return true;
            }
            musicPausedByWakeup = false;
            wakeXiaoai(appCtx);
            restoreWakeup(ctx, light);
            return true;
        }

        boolean wasSyn = syntheticWakeup;
        syntheticWakeup = false;

        if (AlarmBridge.isRinging()) {
            AlarmBridge.dismiss();
            L.i("[gw] 唤醒停止正在响铃的闹钟");
            speakAsync(appCtx, "好的");
            scheduleRestoreWakeup(ctx, light, 1500L);
            return true;
        }

        applyRecordingFlag(true);
        sessionStartMs = now;
        SESSION_BUSY.set(false);
        convId = "r1-" + Long.toHexString(now);
        chatLeft = chatRounds;

        // 若正在播歌，先暂停以便清晰拾音
        try {
            AudioManager am = (AudioManager) Ref.call(appCtx, "getSystemService", "audio");
            if (am != null && am.isMusicActive()) {
                Object p = HandlerRegistrar.playerOf(null, false);
                if (p != null) {
                    Ref.call(p, "pause");
                    wakeupHubPauseEpoch = lastObservedPauseEpoch;
                    musicPausedByWakeup = true;
                }
            }
        } catch (Throwable ignore) { }

        lightLamp(light, true);
        armWatchdog(ctx);

        if (wasSyn) {
            postMain(new Runnable() {
                @Override
                public void run() {
                    enterAsrSafe(ctx);
                }
            }, 300L);
        } else {
            ACK_EXEC.submit(new Runnable() {
                @Override
                public void run() {
                    playAck(appCtx);
                    postMain(new Runnable() {
                        @Override
                        public void run() {
                            enterAsrSafe(ctx);
                        }
                    }, 0L);
                }
            });
        }
        return true;
    }

    static void onAsrSessionEnd(Object ctx, Object light, final Object appCtx, String reason) {
        if (!isActive(appCtx)) return;
        if (!SESSION_BUSY.compareAndSet(false, true)) return;
        if (sessionStartMs == 0L) {
            SESSION_BUSY.set(false);
            return;
        }
        disarmWatchdog();
        if ("asr_error".equals(reason)) {
            stopAsrSafe(ctx);
        }
        final Object fLight = light != null ? light : lastLight;
        final Object fCtx = ctx != null ? ctx : lastCtx;
        EXEC.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    processSession(appCtx, fCtx, fLight);
                } catch (Throwable t) {
                    L.e("[gw] 会话处理异常", t);
                    restoreWakeup(fCtx, fLight);
                } finally {
                    SESSION_BUSY.set(false);
                }
            }
        });
    }

    // ==================== 原厂 ASR -> 意图决策 -> 本地技能 / 大模型兜底 ====================

    static void onFactoryWakeup(Object ctx, Object light, Object appCtx) {
        ensurePrefsLoaded(appCtx);
        if (ctx != null) lastCtx = ctx;
        if (light != null) lastLight = light;
        factoryUtteranceHandled = false;
        factoryLoadingLightOn = false;
        convId = "r1-" + Long.toHexString(System.currentTimeMillis());
        chatLeft = chatRounds;
    }

    static void onFactoryRecordingStop() {
        factoryLoadingLightOn = true;
    }

    static void onFactoryRecordingStart(Object ctx, Object light) {
        if (ctx != null) lastCtx = ctx;
        if (light != null) lastLight = light;
        factoryUtteranceHandled = false;
        factoryLoadingLightOn = false;
    }

    static boolean isFactoryHandled() {
        return factoryUtteranceHandled;
    }

    /**
     * 从原厂云知声 ASR / NLU 回调载荷中提取最终用户话术（自动过滤 partial 中间态与唤醒词）。
     */
    static String extractFactoryAsrText(String raw, boolean skipWakeup) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        if (!s.startsWith("{")) {
            return s.startsWith("[") ? "" : s;
        }
        try {
            JSONObject root = new JSONObject(s);
            if ("partial".equalsIgnoreCase(nz(root.optString("result_type", "")))
                    && root.optJSONArray("net_nlu") == null) {
                return "";
            }
            JSONArray netNlu = root.optJSONArray("net_nlu");
            if (netNlu != null && netNlu.length() > 0) {
                JSONObject first = netNlu.optJSONObject(0);
                if (first != null) {
                    String t = nz(first.optString("text", ""));
                    if (t.isEmpty()) t = nz(first.optString("asr_result", ""));
                    if (!t.isEmpty()) return t;
                }
            }
            JSONArray netAsr = root.optJSONArray("net_asr");
            if (netAsr != null && netAsr.length() > 0) {
                JSONObject first = netAsr.optJSONObject(0);
                if (first != null) {
                    String rtype = nz(first.optString("result_type", ""));
                    if ("partial".equalsIgnoreCase(rtype)) return "";
                    if (first.has("lastResult") && !first.optBoolean("lastResult", true)
                            && !"full".equalsIgnoreCase(rtype)) {
                        return "";
                    }
                    String t = unwrapRecognitionText(first.optString("recognition_result", ""));
                    if (t.isEmpty()) t = unwrapRecognitionText(first.optString("text", ""));
                    if (!t.isEmpty()) return t;
                }
            }
            JSONArray localAsr = root.optJSONArray("local_asr");
            if (localAsr != null && localAsr.length() > 0) {
                JSONObject first = localAsr.optJSONObject(0);
                if (first != null) {
                    if (skipWakeup && "wakeup".equalsIgnoreCase(nz(first.optString("engine_mode", "")))) {
                        return "";
                    }
                    if ("partial".equalsIgnoreCase(nz(first.optString("result_type", "")))) {
                        return "";
                    }
                    String t = unwrapRecognitionText(first.optString("recognition_result", ""));
                    if (t.isEmpty()) t = unwrapRecognitionText(first.optString("text", ""));
                    if (!t.isEmpty()) return t;
                }
            }
            String direct = unwrapRecognitionText(root.optString("text", ""));
            if (direct.isEmpty()) direct = unwrapRecognitionText(root.optString("recognition_result", ""));
            if (direct.isEmpty()) direct = unwrapRecognitionText(root.optString("asr_text", ""));
            return direct;
        } catch (Throwable ignore) {
            return "";
        }
    }

    /** 兼容原厂 mix 模式把整段 NLU JSON 塞进 local_asr[].recognition_result 的格式 */
    private static String unwrapRecognitionText(String raw) {
        String s = nz(raw).trim();
        if (s.startsWith("{")) {
            try {
                JSONObject inner = new JSONObject(s);
                String t = nz(inner.optString("text", ""));
                if (t.isEmpty()) t = nz(inner.optString("asr_result", ""));
                if (t.isEmpty()) t = nz(inner.optString("asr_recongize", ""));
                return t;
            } catch (Throwable ignore) {
                return "";
            }
        }
        return s;
    }

    /**
     * 决定原厂 ASR 结果是否应由本框架接管（供单测与运行时共用）：
     * - 本地技能命中：拦截
     * - 未命中但已配置 AI 大模型（仅终态通道）：拦截并交由 AI 大模型回答
     * - 未命中且未配置 AI 大模型：返回 null，放行原厂 NLU/错误提示
     */
    static IntentRouter.Decision decideFactoryFallbackRoute(
            String rawResult, boolean isFinalChannel, boolean hasHa, boolean hasWeather, boolean aiReady) {
        String text = extractFactoryAsrText(rawResult, true);
        if (text.isEmpty()) return null;
        IntentRouter.Decision dec = IntentRouter.decide(text, hasHa, hasWeather);
        if (dec.route != IntentRouter.Route.FALLBACK) return dec;
        if (isFinalChannel && aiReady) return dec;
        return null;
    }

    static boolean onFactoryAsrResult(final Object ctx, final Object light, final Object appCtx,
                                        String rawResult, boolean isFinalChannel) {
        ensurePrefsLoaded(appCtx);
        if (isActive(appCtx)) return true;
        if (factoryUtteranceHandled) return true;

        final String text = extractFactoryAsrText(rawResult, true);
        if (text.isEmpty()) return false;

        boolean hasHa = hasHaConfigured(appCtx);
        boolean hasWeather = hasWeatherConfigured(appCtx);
        final boolean aiReady = hasAiConfigured(appCtx);
        final IntentRouter.Decision dec = IntentRouter.decide(text, hasHa, hasWeather);

        if (dec.route == IntentRouter.Route.FALLBACK && (!isFinalChannel || !aiReady)) {
            if (isFinalChannel) {
                L.i("[asr] 未命中意图且未配置大模型，放行原厂处理: [" + text + "]");
            }
            return false;
        }

        factoryUtteranceHandled = true;
        if (ctx != null) lastCtx = ctx;
        if (light != null) lastLight = light;
        cancelFactoryEngine(ctx);

        L.i("[asr] 原厂ASR拦截路由: text=[" + text + "] route=" + dec.route + " aiReady=" + aiReady);
        final Object fApp = appCtx;
        final Object fCtx = ctx != null ? ctx : lastCtx;
        final Object fLight = resolveLight(light, fCtx);
        EXEC.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    dispatchDecision(fApp, fCtx, fLight, text, dec, false, aiReady);
                } catch (Throwable t) {
                    L.e("[asr] 意图执行异常", t);
                    restoreWakeup(fCtx, fLight);
                }
            }
        });
        return true;
    }

    private static void cancelFactoryEngine(Object ctx) {
        if (ctx == null) return;
        try { Ref.call(ctx, "cancelEngine"); } catch (Throwable ignore) { }
        stopAsrSafe(ctx);
    }

    // ==================== 录音采集 + ASR + NLU + TTS ====================

    private static void processSession(Object appCtx, Object ctx, Object light) {
        byte[] pcm = findLatestRecording();
        deleteLastRecording();
        if (pcm == null || pcm.length < MIN_PCM_BYTES || pcm.length > MAX_PCM_BYTES) {
            L.i("[gw] 录音为空或过短 (" + (pcm == null ? -1 : pcm.length) + "B)");
            restoreWakeup(ctx, light);
            return;
        }

        byte[] mono = deinterleaveCh0(pcm);
        byte[] wav = wavBytes(mono, SAMPLE_RATE);

        String text = "";
        boolean noSpeech = false;
        if ("direct_ai".equals(gwMode) || gwUrl.isEmpty()) {
            try {
                text = transcribeSiliconFlow(wav);
            } catch (Throwable t) {
                L.w("[gw] 硅基流动直连识别失败: " + t.getMessage());
            }
        } else {
            for (int attempt = 0; attempt < 2; attempt++) {
                try {
                    String resp = httpPostMultipart(gwUrl + "/asr", wav, buildGatewayHeaders(appCtx), 15000);
                    JSONObject jo = new JSONObject(resp);
                    text = jo.optString("text", "").trim();
                    if ("no_speech".equals(jo.optString("reason", ""))) {
                        noSpeech = true;
                        break;
                    }
                    if (!text.isEmpty()) break;
                } catch (Throwable t) {
                    L.w("[gw] /asr 第 " + (attempt + 1) + " 次失败: " + t.getMessage());
                    sleep(600);
                }
            }
        }

        if (noSpeech || text.isEmpty()) {
            if (!musicPausedByWakeup && chatLeft > 0 && SystemClock.elapsedRealtime() - lastChatAtMs < 30000L) {
                chatLeft--;
                reenterChat(ctx, light);
            } else {
                if (!noSpeech && appCtx != null) {
                    playTtsSync(appCtx, "我没听清，请再说一遍");
                }
                restoreWakeup(ctx, light);
            }
            return;
        }

        L.i("[gw] ASR 识别: [" + text + "]");
        handleRecognizedText(appCtx, ctx, light, text);
    }

    private static void handleRecognizedText(Object appCtx, Object ctx, Object light, String text) {
        boolean directAi = "direct_ai".equals(gwMode) || gwUrl.isEmpty();
        boolean hasHa = hasHaConfigured(appCtx);
        boolean hasWeather = hasWeatherConfigured(appCtx);
        IntentRouter.Decision dec = IntentRouter.decide(text, hasHa, hasWeather);
        L.i("[gw] 意图决策: route=" + dec.route + " action=" + dec.action + " query=" + dec.query);

        if (dispatchDecision(appCtx, ctx, light, text, dec, !directAi, directAi)) {
            return;
        }

        // 调自建语音网关 /nlu（老汪 r1-gateway 为 POST /nlu，兼容仅支持 GET 的网关）
        JSONObject nlu = null;
        try {
            Map<String, String> hdr = buildGatewayHeaders(appCtx);
            appendConfigHeaders(appCtx, hdr);
            if (!convId.isEmpty()) hdr.put("X-Conversation-Id", convId);
            hdr.put("X-Chat-Rounds", String.valueOf(chatRounds));
            String url = gwUrl + "/nlu?text=" + URLEncoder.encode(text, "UTF-8");
            byte[] rawBody;
            try {
                rawBody = httpRequestBytes("POST", url, hdr, new byte[0], 25000);
            } catch (HttpStatusException hse) {
                if (hse.code == 405 || hse.code == 404) {
                    rawBody = httpGetBytes(url, hdr, 25000);
                } else {
                    throw hse;
                }
            }
            String body = new String(rawBody, "UTF-8");
            nlu = new JSONObject(body);
            String nextConv = nlu.optString("conversation_id", "");
            if (!nextConv.isEmpty()) convId = nextConv;
        } catch (Throwable t) {
            L.w("[gw] /nlu 调用失败: " + t.getMessage());
        }

        if (nlu == null) {
            playTtsSync(appCtx, "网关暂时没有响应，请检查语音网关地址");
            restoreWakeup(ctx, light);
            return;
        }

        String type = nlu.optString("type", "reply");
        L.i("[gw] NLU 响应: type=" + type);

        if ("action".equals(type)) {
            String act = nlu.optString("action", "");
            JSONObject args = nlu.optJSONObject("args");
            boolean ok = performAction(appCtx, act, args);
            String reply = nlu.optString("text", "");
            if (ok && !reply.isEmpty()) {
                playTtsSync(appCtx, reply);
            } else if (!ok) {
                playTtsSync(appCtx, reply.isEmpty() ? "这个操作暂时无法执行" : reply);
            }
            restoreWakeup(ctx, light);
            return;
        }

        if ("music".equals(type)) {
            String query = nlu.optString("query", "");
            playMusicQuery(appCtx, query);
            restoreWakeup(ctx, light);
            return;
        }

        // reply / weather / chat
        String replyText = nlu.optString("text", nlu.optString("reply", ""));
        if (!replyText.isEmpty()) {
            playTtsSync(appCtx, replyText);
        }
        lastChatAtMs = SystemClock.elapsedRealtime();

        if ("reply".equals(type) && chatLeft > 0 && !musicPausedByWakeup) {
            chatLeft--;
            reenterChat(ctx, light);
        } else {
            restoreWakeup(ctx, light);
        }
    }

    // ==================== 本地动作 & 音乐 & 在线喜马拉雅 ====================

    private static boolean performAction(Object ctx, String action, JSONObject args) {
        AudioManager am = ctx == null ? null : (AudioManager) Ref.call(ctx, "getSystemService", "audio");
        if (am != null) {
            if ("volume_up".equals(action) || "vol_up".equals(action)) {
                int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.min(max, cur + 2), 0);
                return true;
            }
            if ("volume_down".equals(action) || "vol_down".equals(action)) {
                int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(0, cur - 2), 0);
                return true;
            }
            if ("set_volume".equals(action) && args != null) {
                int pct = args.optInt("volume", -1);
                if (pct >= 0 && pct <= 100) {
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(pct * max / 100f), 0);
                    return true;
                }
            }
        }

        if ("remind".equals(action) && args != null) {
            AlarmBridge.init(ctx);
            JSONObject r = AlarmBridge.handle("add", args);
            return r != null && r.optBoolean("ok", false);
        }

        if ("alarm_dismiss".equals(action)) {
            musicPausedByWakeup = false;
            AlarmBridge.dismiss();
            return true;
        }
        if ("exit_chat".equals(action)) {
            musicPausedByWakeup = false;
            return true;
        }

        Object p = HandlerRegistrar.playerOf(null, false);
        if ("pause".equals(action)) {
            onPauseOrStopCleared(lastCtx);
            if (p != null) Ref.call(p, "pause");
            callHubOp("player.pause", new JSONObject());
            PlaybackWakeupSync.triggerSoon(250L);
            return true;
        }
        if ("resume".equals(action)) {
            musicPausedByWakeup = false;
            JSONObject r = callHubOp("player.resume", new JSONObject());
            if ((r == null || !r.optBoolean("ok", false)) && p != null) {
                Ref.call(p, "resume");
            }
            PlaybackWakeupSync.triggerSoon(250L);
            return true;
        }
        if ("stop".equals(action)) {
            AlarmBridge.dismiss();
            onPauseOrStopCleared(lastCtx);
            if (p != null) Ref.call(p, "stop");
            callHubOp("player.stop", new JSONObject());
            PlaybackWakeupSync.triggerSoon(250L);
            return true;
        }
        if ("next".equals(action)) {
            musicPausedByWakeup = false;
            JSONObject r = callHubOp("player.next", new JSONObject());
            if ((r == null || !r.optBoolean("ok", false)) && p != null) {
                Ref.call(p, "playNext");
            }
            PlaybackWakeupSync.triggerSoon(250L);
            return true;
        }
        if ("prev".equals(action)) {
            musicPausedByWakeup = false;
            JSONObject r = callHubOp("player.prev", new JSONObject());
            if ((r == null || !r.optBoolean("ok", false)) && p != null) {
                Ref.call(p, "playPrev");
            }
            PlaybackWakeupSync.triggerSoon(250L);
            return true;
        }
        return false;
    }

    private static void playMusicQuery(Object ctx, String query) {
        musicPausedByWakeup = false;
        String q = (query == null || query.isEmpty()) ? "热门歌曲" : query;
        // 1. 优先走 EchoHub music.demand（语音点播默认按相关度+多源共识排序，不按音源顺序偏置）
        try {
            JSONObject dReq = new JSONObject();
            dReq.put("q", q);
            JSONObject dr = callHubOp("music.demand", dReq, 15000);
            if (dr != null && dr.optBoolean("ok", false)) {
                return;
            }
        } catch (Throwable t) {
            L.w("[gw] music.demand 调起失败，走直连兜底: " + t.getMessage());
        }

        // 2. 次选本地 Navidrome 客户端直连（当 EchoHub 未就绪时的兼容兜底，按歌名相关度重排）
        try {
            Class<?> ndCls = Class.forName("com.phicomm.speaker.device.custom.music.NavidromeMusicClient");
            Class<?> ctxCls = Class.forName("android.content.Context");
            Object nd = ndCls.getConstructor(ctxCls).newInstance(ctx);
            boolean configured = Boolean.TRUE.equals(ndCls.getMethod("isConfigured").invoke(nd));
            if (configured) {
                @SuppressWarnings("unchecked")
                List<Object> list = (query == null || query.isEmpty())
                        ? (List<Object>) ndCls.getMethod("getRandomSongs", int.class).invoke(nd, Integer.valueOf(20))
                        : (List<Object>) ndCls.getMethod("searchSongs", String.class).invoke(nd, query);
                if (list != null && !list.isEmpty()) {
                    JSONArray urls = new JSONArray();
                    for (int i = 0; i < Math.min(20, list.size()); i++) {
                        Object it = list.get(i);
                        String id = String.valueOf(it.getClass().getField("id").get(it));
                        String name = String.valueOf(it.getClass().getField("name").get(it));
                        String artist = String.valueOf(it.getClass().getField("artist").get(it));
                        JSONObject song = new JSONObject();
                        song.put("title", name);
                        song.put("artist", artist);
                        song.put("url", "http://127.0.0.1:8080/play?id=" + URLEncoder.encode(id, "UTF-8") + "&type=nd");
                        urls.put(song);
                    }
                    urls = sortFallbackTracksByRelevance(q, urls);
                    JSONObject req = new JSONObject();
                    req.put("urls", urls);
                    callHubOp("player.playlist", req);
                    return;
                }
            }
        } catch (Throwable t) {
            L.w("[gw] Navidrome 播放尝试失败: " + t.getMessage());
        }

        // 3. 兜底：依次尝试 EchoHub /direct/netease 与 /direct/qq 搜歌并播放
        try {
            String raw = httpGetText("http://127.0.0.1:8080/direct/netease/cloudsearch?keywords="
                    + URLEncoder.encode(q, "UTF-8") + "&limit=10", null, 8000);
            JSONObject jo = new JSONObject(raw);
            JSONObject res = jo.optJSONObject("result");
            JSONArray songs = res == null ? null : res.optJSONArray("songs");
            if (songs != null && songs.length() > 0) {
                JSONArray urls = new JSONArray();
                for (int i = 0; i < songs.length(); i++) {
                    JSONObject s = songs.optJSONObject(i);
                    if (s == null) continue;
                    String id = String.valueOf(s.opt("id"));
                    JSONObject entry = new JSONObject();
                    entry.put("title", s.optString("name", q));
                    entry.put("url", "http://127.0.0.1:8080/play?id=" + id + "&type=netease");
                    urls.put(entry);
                }
                urls = sortFallbackTracksByRelevance(q, urls);
                JSONObject req = new JSONObject();
                req.put("urls", urls);
                callHubOp("player.playlist", req);
                return;
            }
        } catch (Throwable t) {
            L.w("[gw] /direct/netease 搜歌兜底失败: " + t.getMessage());
        }
        try {
            String raw = httpGetText("http://127.0.0.1:8080/direct/qq/search/general_search?keyword="
                    + URLEncoder.encode(q, "UTF-8") + "&num=10", null, 8000);
            JSONArray urls = parseQqSearchSongs(new JSONObject(raw), q);
            if (urls.length() > 0) {
                urls = sortFallbackTracksByRelevance(q, urls);
                JSONObject req = new JSONObject();
                req.put("urls", urls);
                callHubOp("player.playlist", req);
                return;
            }
        } catch (Throwable t) {
            L.w("[gw] /direct/qq 搜歌兜底失败: " + t.getMessage());
        }
        playTtsSync(ctx, "没有找到相关歌曲");
    }

    /** 兜底直连搜歌按歌名相关度排序，避免 Navidrome/在线接口把“五十年以后”排在“十年”前 */
    static JSONArray sortFallbackTracksByRelevance(String query, JSONArray list) {
        if (list == null || list.length() <= 1 || query == null || query.trim().isEmpty()) {
            return list == null ? new JSONArray() : list;
        }
        final String qCmp = query.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[\\s\\-—_()（）\\[\\]【】·.,，。!！?？'\"、/&]+", "");
        if (qCmp.isEmpty()) return list;
        List<JSONObject> items = new ArrayList<JSONObject>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o != null) items.add(o);
        }
        final Map<JSONObject, Integer> scores = new java.util.IdentityHashMap<JSONObject, Integer>();
        final Map<JSONObject, Integer> idxMap = new java.util.IdentityHashMap<JSONObject, Integer>();
        for (int i = 0; i < items.size(); i++) {
            JSONObject o = items.get(i);
            idxMap.put(o, Integer.valueOf(i));
            String title = nz(o.optString("title", ""));
            String artist = nz(o.optString("artist", ""));
            String tLow = title.toLowerCase(java.util.Locale.ROOT);
            String base = title.replaceAll("[（(][^（）()]{1,32}[）)]", "").trim();
            String baseCmp = base.toLowerCase(java.util.Locale.ROOT)
                    .replaceAll("[\\s\\-—_()（）\\[\\]【】·.,，。!！?？'\"、/&]+", "");
            int sc = 0;
            if (tLow.contains("翻自") || tLow.contains("翻唱") || tLow.contains("cover")) sc -= 200;
            if (tLow.contains("伴奏") || tLow.contains("dj") || tLow.contains("remix")) sc -= 100;
            if (qCmp.equals(baseCmp)) sc += 220;
            else if (baseCmp.length() >= 2 && (qCmp.endsWith(baseCmp) || qCmp.startsWith(baseCmp))) sc += 130;
            else if (baseCmp.length() >= 2 && qCmp.contains(baseCmp)) sc += 70;
            else if (baseCmp.startsWith(qCmp)) sc += 50 - Math.min(35, (baseCmp.length() - qCmp.length()) * 8);
            else if (baseCmp.contains(qCmp)) sc += 20 - Math.min(35, (baseCmp.length() - qCmp.length()) * 8);
            else sc -= 100;
            if (!artist.isEmpty()) {
                String aCmp = artist.toLowerCase(java.util.Locale.ROOT)
                        .replaceAll("[\\s\\-—_()（）\\[\\]【】·.,，。!！?？'\"、/&]+", "");
                if (aCmp.length() >= 2 && qCmp.contains(aCmp)) sc += 100;
            }
            scores.put(o, Integer.valueOf(sc));
        }
        Collections.sort(items, new java.util.Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                int sa = scores.get(a).intValue();
                int sb = scores.get(b).intValue();
                if (sa != sb) return sb - sa;
                return idxMap.get(a).intValue() - idxMap.get(b).intValue();
            }
        });
        JSONArray out = new JSONArray();
        for (int i = 0; i < items.size(); i++) out.put(items.get(i));
        return out;
    }

    /** 兼容 EchoHub DirectMusicProxy (`data.song.items`) 与 Docker QQ API (`data.body.song.list`) 搜歌返回 */
    static JSONArray parseQqSearchSongs(JSONObject jo, String fallbackTitle) {
        JSONArray urls = new JSONArray();
        if (jo == null) return urls;
        JSONObject data = jo.optJSONObject("data");
        if (data == null) return urls;
        JSONArray list = null;
        JSONObject song = data.optJSONObject("song");
        if (song != null) {
            list = song.optJSONArray("items");
            if (list == null) list = song.optJSONArray("list");
        }
        if (list == null) {
            JSONObject body = data.optJSONObject("body");
            JSONObject bSong = body == null ? null : body.optJSONObject("song");
            if (bSong != null) {
                list = bSong.optJSONArray("list");
                if (list == null) list = bSong.optJSONArray("items");
            }
        }
        if (list == null) return urls;
        for (int i = 0; i < list.length(); i++) {
            JSONObject s = list.optJSONObject(i);
            if (s == null) continue;
            String mid = nz(s.optString("mid", s.optString("songmid", "")));
            if (mid.isEmpty()) continue;
            JSONObject file = s.optJSONObject("file");
            String mmid = file == null ? nz(s.optString("media_mid", "")) : nz(file.optString("media_mid", ""));
            try {
                JSONObject entry = new JSONObject();
                entry.put("title", s.optString("name", s.optString("songname", fallbackTitle)));
                entry.put("url", "http://127.0.0.1:8080/play?id=" + URLEncoder.encode(mid, "UTF-8")
                        + "&mmid=" + URLEncoder.encode(mmid, "UTF-8") + "&type=qq");
                urls.put(entry);
            } catch (Throwable ignore) { }
        }
        return urls;
    }

    /** 在线喜马拉雅语音直连：通过 EchoHub book.search -> book.play */
    private static boolean tryPlayOnlineBook(String text) {
        String q = text.replaceAll("^(我想听|请播|播放|放|听|来一本|来一集|有声书|喜马拉雅|的|小说)+", "").trim();
        if (q.isEmpty()) q = text;
        try {
            JSONObject args = new JSONObject();
            args.put("q", q);
            JSONObject r = callHubOp("book.play", args);
            return r != null && r.optBoolean("ok", false);
        } catch (Throwable t) {
            return false;
        }
    }

    // ==================== TTS 与提示音 ====================

    static void speakAsync(final Object ctx, final String text) {
        if (ctx == null || text == null || text.isEmpty()) return;
        EXEC.submit(new Runnable() {
            @Override
            public void run() {
                playTtsSync(ctx, text);
            }
        });
    }

    static boolean playTtsSync(Object ctx, String text) {
        if (text == null || text.isEmpty()) return false;
        ensurePrefsLoaded(ctx);
        if (gwEnabled && !"direct_ai".equals(gwMode) && !gwUrl.isEmpty()) {
            boolean ok = previewTts(ctx, J.put(J.obj(), "text", text)).optBoolean("ok", false);
            if (ok) return true;
        }
        return playLocalTtsWithWait(text);
    }

    static boolean playLocalTtsWithWait(String text) {
        EngineBridge eb = DevCfg.engineBridge();
        if (eb == null || text == null || text.isEmpty()) return false;
        boolean ok = eb.speakLocalTts(text);
        if (!ok) return false;
        sleep(300);
        long deadline = System.currentTimeMillis() + 15000L;
        while (System.currentTimeMillis() < deadline && eb.isTTSPlaying()) {
            sleep(120);
        }
        return true;
    }

    private static boolean dispatchDecision(
            Object appCtx, Object ctx, Object light, String text, IntentRouter.Decision dec,
            boolean useGatewayNlu, boolean allowAiFallback) {
        if (dec == null) return false;
        if (dec.route == IntentRouter.Route.WEATHER) {
            if (handleQWeather(appCtx, ctx, light, dec)) return true;
            if (!useGatewayNlu) {
                if (allowAiFallback && hasAiConfigured(appCtx)) {
                    handleDirectAiChat(appCtx, ctx, light, text);
                } else {
                    playTtsSync(appCtx, "天气查询失败，请检查和风天气配置");
                    restoreWakeup(ctx, light);
                }
                return true;
            }
            return false;
        }
        if (dec.route == IntentRouter.Route.HOME_ASSISTANT) {
            if (!useGatewayNlu) {
                if (handleDirectHomeAssistant(appCtx, ctx, light, text)) return true;
                if (allowAiFallback && hasAiConfigured(appCtx)) {
                    handleDirectAiChat(appCtx, ctx, light, text);
                } else {
                    playTtsSync(appCtx, "智能家居指令执行失败，请检查 Home Assistant 配置");
                    restoreWakeup(ctx, light);
                }
                return true;
            }
            return false;
        }
        if (dec.route != IntentRouter.Route.FALLBACK) {
            executeDecision(appCtx, ctx, light, dec);
            return true;
        }
        if (!useGatewayNlu) {
            handleDirectAiChat(appCtx, ctx, light, text);
            return true;
        }
        return false;
    }

    private static void executeDecision(Object appCtx, Object ctx, Object light, IntentRouter.Decision dec) {
        if (dec == null) {
            restoreWakeup(ctx, light);
            return;
        }
        switch (dec.route) {
            case REPLY:
                if (!dec.reply.isEmpty()) playTtsSync(appCtx, dec.reply);
                restoreWakeup(ctx, light);
                return;
            case BOOK:
                if (tryPlayOnlineBook(dec.query)) {
                    musicPausedByWakeup = false;
                    playTtsSync(appCtx, dec.reply.isEmpty() ? "正在为你查找喜马拉雅有声书" : dec.reply);
                } else {
                    playTtsSync(appCtx, "没有找到相关有声书");
                }
                restoreWakeup(ctx, light);
                return;
            case MUSIC:
                musicPausedByWakeup = false;
                if (!dec.reply.isEmpty()) playTtsSync(appCtx, dec.reply);
                playMusicQuery(appCtx, dec.query);
                restoreWakeup(ctx, light);
                return;
            case LIGHT:
                runHubOp(appCtx, ctx, light, dec.action, dec.args,
                        dec.reply.isEmpty() ? "灯光已调整" : dec.reply,
                        "氛围灯控制失败，请检查音箱服务");
                return;
            case SLEEP_TIMER:
                runHubOp(appCtx, ctx, light, "sleep.timer.set", dec.args,
                        dec.reply.isEmpty() ? "睡眠定时已设置" : dec.reply,
                        "睡眠定时设置失败");
                return;
            case HUB_OP:
                if ("fav.play".equals(dec.action)
                        || "music.special.play".equals(dec.action)
                        || "radio.play".equals(dec.action)) {
                    musicPausedByWakeup = false;
                }
                runHubOp(appCtx, ctx, light, dec.action, dec.args,
                        dec.reply.isEmpty() ? "好的，已执行" : dec.reply,
                        "该操作暂不可用");
                return;
            case FAV_CURRENT:
                handleFavCurrent(appCtx, ctx, light, dec);
                return;
            case XIAOAI: {
                musicPausedByWakeup = false;
                JSONObject st = xiaoaiState(appCtx);
                if (!st.optBoolean("installed", false)) {
                    playTtsSync(appCtx, "未检测到小爱同学 Lite，请先通过 ADB 安装");
                } else {
                    wakeXiaoai(appCtx);
                }
                restoreWakeup(ctx, light);
                return;
            }
            case ALARM_ADD: {
                AlarmBridge.init(appCtx);
                JSONObject r = AlarmBridge.handle("add", dec.args);
                boolean ok = r != null && r.optBoolean("ok", false);
                playTtsSync(appCtx, ok
                        ? (dec.reply.isEmpty() ? "闹钟已设置" : dec.reply)
                        : "闹钟设置失败");
                restoreWakeup(ctx, light);
                return;
            }
            case LOCAL_ACTION:
            default: {
                boolean ok = performAction(appCtx, dec.action, dec.args);
                if (!ok) {
                    playTtsSync(appCtx, "这个操作暂时无法执行");
                } else if (!dec.reply.isEmpty()) {
                    playTtsSync(appCtx, dec.reply);
                }
                restoreWakeup(ctx, light);
                return;
            }
        }
    }

    private static void executeWakeFreeDecision(Object appCtx, Object ctx, Object light, IntentRouter.Decision dec) {
        if (dec == null) return;
        boolean infoOp = "player.info".equals(dec.action)
                || "news.play".equals(dec.action)
                || "news.next".equals(dec.action)
                || "news.prev".equals(dec.action)
                || dec.route == IntentRouter.Route.REPLY;
        switch (dec.route) {
            case REPLY:
                if (!dec.reply.isEmpty()) playTtsSync(appCtx, dec.reply);
                ensureWakeupAfterWakeFree(ctx);
                return;
            case LIGHT:
            case SLEEP_TIMER:
            case HUB_OP:
                if ("player.pause".equals(dec.action) || "player.stop".equals(dec.action)) {
                    onPauseOrStopCleared(ctx);
                }
                runHubOp(appCtx, ctx, light, dec.action, dec.args,
                        dec.reply.isEmpty() ? "好的，已执行" : dec.reply,
                        "该操作暂不可用", infoOp, false);
                ensureWakeupAfterWakeFree(ctx);
                PlaybackWakeupSync.triggerSoon(350L);
                return;
            case FAV_CURRENT:
                handleFavCurrent(appCtx, ctx, light, dec, false);
                ensureWakeupAfterWakeFree(ctx);
                return;
            case LOCAL_ACTION:
                performAction(appCtx, dec.action, dec.args);
                ensureWakeupAfterWakeFree(ctx);
                return;
            default:
                executeDecision(appCtx, ctx, light, dec);
        }
    }

    private static void runHubOp(Object appCtx, Object ctx, Object light,
                                 String op, JSONObject args, String okReply, String failReply) {
        runHubOp(appCtx, ctx, light, op, args, okReply, failReply, true, true);
    }

    private static void runHubOp(Object appCtx, Object ctx, Object light,
                                 String op, JSONObject args, String okReply, String failReply,
                                 boolean speakOk, boolean doRestoreWakeup) {
        JSONObject r = callHubOp(op, args);
        boolean ok = r != null && r.optBoolean("ok", false);
        JSONObject data = r == null ? null : r.optJSONObject("data");
        String dynSpoken = data == null ? "" : nz(data.optString("spoken", ""));
        if (ok && !dynSpoken.isEmpty()) {
            okReply = dynSpoken;
        }
        if (!ok && r != null && !nz(r.optString("msg", "")).isEmpty()) {
            failReply = r.optString("msg", failReply);
        }
        if (ok) {
            if (speakOk && !okReply.isEmpty()) playTtsSync(appCtx, okReply);
        } else {
            playTtsSync(appCtx, failReply);
        }
        if (doRestoreWakeup) {
            restoreWakeup(ctx, light);
        }
    }

    private static void handleFavCurrent(Object appCtx, Object ctx, Object light, IntentRouter.Decision dec) {
        handleFavCurrent(appCtx, ctx, light, dec, true);
    }

    private static void handleFavCurrent(Object appCtx, Object ctx, Object light,
                                         IntentRouter.Decision dec, boolean speakAndRestore) {
        JSONObject st = callHubOp("player.state", new JSONObject());
        JSONObject d = st == null ? null : st.optJSONObject("data");
        String title = d == null ? "" : nz(d.optString("songName", d.optString("title", "")));
        String artist = d == null ? "" : nz(d.optString("singer", d.optString("artist", "")));
        String url = d == null ? "" : nz(d.optString("url", ""));
        String itemId = d == null ? "" : nz(d.optString("itemId", ""));
        if (title.isEmpty() && url.isEmpty()) {
            if (speakAndRestore) {
                playTtsSync(appCtx, "当前没有正在播放的歌曲");
                restoreWakeup(ctx, light);
            }
            return;
        }
        JSONObject req = new JSONObject();
        J.put(req, "title", title);
        J.put(req, "artist", artist);
        J.put(req, "url", url);
        if (!itemId.isEmpty()) J.put(req, "id", itemId);
        boolean remove = "remove".equals(dec.action);
        runHubOp(appCtx, ctx, light, remove ? "fav.remove" : "fav.add", req,
                dec.reply.isEmpty() ? (remove ? "已取消收藏" : "已收藏这首歌") : dec.reply,
                remove ? "取消收藏失败" : "收藏失败",
                speakAndRestore, speakAndRestore);
    }

    private static boolean hasWeatherConfigured(Object ctx) {
        try {
            JSONObject cfg = WebConfigBridge.read(ctx).optJSONObject("values");
            if (cfg == null) return false;
            return !nz(cfg.optString("qweather_token", "")).isEmpty()
                    || (!nz(cfg.optString("qw_kid", "")).isEmpty() && !nz(cfg.optString("qw_project_id", "")).isEmpty());
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static boolean handleQWeather(Object appCtx, Object ctx, Object light, IntentRouter.Decision dec) {
        if (appCtx == null) return false;
        try {
            Class<?> wcCls = Class.forName(WebConfigBridge.CLS_WEB_CONFIG);
            Object wc = Ref.callStatic(wcCls, "load", appCtx);
            if (wc == null) return false;
            String url = nzObj(Ref.call(wc, "getQweatherUrl"));
            String tok = nzObj(Ref.call(wc, "getQweatherToken"));
            String city = dec.args.optString("city", "");
            if (city.isEmpty()) city = nzObj(Ref.call(wc, "getQwCity"));
            int dayOffset = dec.args.optInt("dayOffset", 0);

            Class<?> qwCls = Class.forName("com.phicomm.speaker.device.custom.weather.QWeather");
            Object qw = qwCls.getConstructor(String.class, String.class, wcCls).newInstance(url, tok, wc);
            Object avail = qwCls.getMethod("isAvailable").invoke(qw);
            if (!Boolean.TRUE.equals(avail)) return false;
            Object txt = qwCls.getMethod("fetchWeatherText", String.class, int.class)
                    .invoke(qw, city, Integer.valueOf(dayOffset));
            String reply = txt == null ? "" : nz(String.valueOf(txt));
            if (reply.isEmpty()) return false;
            playTtsSync(appCtx, reply);
            restoreWakeup(ctx, light);
            return true;
        } catch (Throwable t) {
            L.w("[gw] 和风天气直查失败: " + t.getMessage());
            return false;
        }
    }

    static boolean hasAiConfigured(Object ctx) {
        if (ctx == null) return false;
        try {
            JSONObject cfg = WebConfigBridge.read(ctx).optJSONObject("values");
            if (cfg == null) return false;
            boolean aiOn = cfg.optBoolean("ai_enabled", false)
                    || "true".equalsIgnoreCase(cfg.optString("ai_enabled", ""));
            return aiOn && !normUrl(cfg.optString("ai_base_url", "")).isEmpty();
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static boolean hasHaConfigured(Object ctx) {
        try {
            JSONObject cfg = WebConfigBridge.read(ctx).optJSONObject("values");
            return cfg != null
                    && !nz(cfg.optString("ha_url", "")).isEmpty()
                    && !nz(cfg.optString("ha_token", "")).isEmpty();
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static boolean handleDirectHomeAssistant(Object appCtx, Object ctx, Object light, String text) {
        try {
            JSONObject cfg = WebConfigBridge.read(appCtx).optJSONObject("values");
            if (cfg == null) return false;
            String haUrl = normUrl(cfg.optString("ha_url", ""));
            String haToken = nz(cfg.optString("ha_token", ""));
            if (haUrl.isEmpty() || haToken.isEmpty()) return false;

            JSONObject body = new JSONObject();
            body.put("text", text);
            body.put("language", "zh-CN");
            String haAgent = nz(cfg.optString("ha_agent", ""));
            if (!haAgent.isEmpty()) body.put("agent_id", haAgent);
            if (!convId.isEmpty()) body.put("conversation_id", convId);

            Map<String, String> hdr = new LinkedHashMap<String, String>();
            hdr.put("Content-Type", "application/json; charset=UTF-8");
            hdr.put("Authorization", "Bearer " + haToken);

            byte[] raw = httpRequestBytes("POST", haUrl + "/api/conversation/process", hdr,
                    body.toString().getBytes("UTF-8"), 6000);
            JSONObject obj = new JSONObject(new String(raw, "UTF-8"));
            JSONObject resp = obj.optJSONObject("response");
            if (resp == null || "error".equals(resp.optString("response_type", ""))) return false;
            JSONObject speech = resp.optJSONObject("speech");
            JSONObject plain = speech == null ? null : speech.optJSONObject("plain");
            String answer = plain == null ? "" : nz(plain.optString("speech", ""));
            if (answer.isEmpty()) return false;
            String nextConv = obj.optString("conversation_id", "");
            if (!nextConv.isEmpty()) convId = nextConv;
            playTtsSync(appCtx, answer);
            restoreWakeup(ctx, light);
            return true;
        } catch (Throwable t) {
            L.w("[gw] 免网关直连 HA 失败: " + t.getMessage());
            return false;
        }
    }

    private static void handleDirectAiChat(Object appCtx, Object ctx, Object light, String text) {
        String rawReply = callDirectLlm(appCtx, text);
        if (rawReply == null || rawReply.isEmpty()) {
            playTtsSync(appCtx, "请先在配置中填写 AI 大模型接口地址与密钥");
            restoreWakeup(ctx, light);
            return;
        }
        IntentRouter.LlmCommandResult parsed = IntentRouter.parseLlmCommand(rawReply);
        if (parsed.command != null && !IntentRouter.allowsLlmDeviceCommand(text)) {
            L.i("[gw] 普通问答忽略 AI 设备指令: action=" + parsed.command.action);
            String answer = parsed.cleanReply;
            if (answer.matches("^(?:好的[，,]?)?已(?:暂停|停止|恢复)播放[。！!]?$|^好的，音箱即将进入休眠$")) {
                answer = "";
            }
            parsed = new IntentRouter.LlmCommandResult(null, answer);
        }
        if (parsed.command != null) {
            L.i("[gw] AI 语义指令回流: route=" + parsed.command.route + " action=" + parsed.command.action);
            executeDecision(appCtx, ctx, light, parsed.command);
            return;
        }
        String reply = parsed.cleanReply;
        if (!reply.isEmpty()) playTtsSync(appCtx, reply);
        lastChatAtMs = SystemClock.elapsedRealtime();
        if (chatLeft > 0 && !musicPausedByWakeup) {
            chatLeft--;
            reenterChat(ctx, light);
        } else {
            restoreWakeup(ctx, light);
        }
    }

    private static String transcribeSiliconFlow(byte[] wav) throws Exception {
        if (sfKey.isEmpty()) throw new IllegalStateException("未配置硅基流动 API Key");
        String model = def(asrModel, "FunAudioLLM/SenseVoiceSmall");
        String boundary = "----R1SfBoundary" + System.currentTimeMillis();
        HttpURLConnection conn = (HttpURLConnection) new URL("https://api.siliconflow.cn/v1/audio/transcriptions").openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(15000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "Bearer " + sfKey);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        try {
            OutputStream out = conn.getOutputStream();
            try {
                String p1 = "--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"model\"\r\n\r\n"
                        + model + "\r\n";
                out.write(p1.getBytes("UTF-8"));
                String p2 = "--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"file\"; filename=\"a.wav\"\r\n"
                        + "Content-Type: audio/wav\r\n\r\n";
                out.write(p2.getBytes("UTF-8"));
                out.write(wav);
                out.write(("\r\n--" + boundary + "--\r\n").getBytes("UTF-8"));
                out.flush();
            } finally {
                out.close();
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            byte[] resp = readStream(in);
            if (code < 200 || code >= 300) throw new Exception("SF HTTP " + code + ": " + new String(resp, "UTF-8"));
            JSONObject jo = new JSONObject(new String(resp, "UTF-8"));
            return jo.optString("text", "").trim();
        } finally {
            conn.disconnect();
        }
    }

    private static String callDirectLlm(Object ctx, String userText) {
        try {
            JSONObject cfg = WebConfigBridge.read(ctx).optJSONObject("values");
            if (cfg == null) return "";
            String baseUrl = normUrl(cfg.optString("ai_base_url", ""));
            String apiKey = nz(cfg.optString("ai_api_key", ""));
            String model = def(cfg.optString("ai_model", ""), "deepseek-chat");
            String prompt = def(cfg.optString("ai_prompt", ""), "用简洁自然口语回答，不超过100字")
                    + IntentRouter.directAiRouterPromptSuffix();
            int maxTok = 1024;
            try { maxTok = Integer.parseInt(cfg.optString("ai_max_tokens", "1024")); } catch (Throwable ignore) { }
            double temp = 0.7;
            try { temp = Double.parseDouble(cfg.optString("ai_temperature", "0.7")); } catch (Throwable ignore) { }

            if (baseUrl.isEmpty()) return "";
            String reply = postChatCompletions(baseUrl, apiKey, model, prompt, userText, maxTok, temp);
            if ((reply == null || reply.isEmpty()) && !nz(cfg.optString("ai_backup_base_url", "")).isEmpty()) {
                reply = postChatCompletions(
                        normUrl(cfg.optString("ai_backup_base_url", "")),
                        nz(cfg.optString("ai_backup_api_key", "")),
                        def(cfg.optString("ai_backup_model", ""), model),
                        prompt, userText, maxTok, temp);
            }
            return reply == null ? "" : reply;
        } catch (Throwable t) {
            L.w("[gw] AI 直连对话失败: " + t.getMessage());
            return "";
        }
    }

    private static String postChatCompletions(String baseUrl, String apiKey, String model,
                                              String sysPrompt, String userText, int maxTokens, double temp) throws Exception {
        String url = baseUrl.endsWith("/chat/completions") ? baseUrl : (baseUrl + "/chat/completions");
        JSONArray msgs = new JSONArray();
        JSONObject sys = new JSONObject();
        sys.put("role", "system");
        sys.put("content", sysPrompt);
        msgs.put(sys);
        synchronized (DIRECT_HISTORY) {
            for (int i = 0; i < DIRECT_HISTORY.size(); i++) msgs.put(DIRECT_HISTORY.get(i));
        }
        JSONObject usr = new JSONObject();
        usr.put("role", "user");
        usr.put("content", userText);
        msgs.put(usr);

        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("messages", msgs);
        body.put("max_tokens", maxTokens);
        body.put("temperature", temp);
        body.put("stream", false);

        Map<String, String> hdr = new LinkedHashMap<String, String>();
        hdr.put("Content-Type", "application/json; charset=UTF-8");
        if (!apiKey.isEmpty()) hdr.put("Authorization", "Bearer " + apiKey);

        byte[] raw = httpRequestBytes("POST", url, hdr, body.toString().getBytes("UTF-8"), 25000);
        JSONObject resp = new JSONObject(new String(raw, "UTF-8"));
        JSONArray choices = resp.optJSONArray("choices");
        if (choices == null || choices.length() == 0) return "";
        JSONObject msg = choices.optJSONObject(0).optJSONObject("message");
        String reply = msg == null ? "" : msg.optString("content", "").trim();
        if (!reply.isEmpty()) {
            synchronized (DIRECT_HISTORY) {
                DIRECT_HISTORY.add(usr);
                JSONObject ast = new JSONObject();
                ast.put("role", "assistant");
                ast.put("content", reply);
                DIRECT_HISTORY.add(ast);
                int maxKeep = Math.max(2, chatRounds * 2);
                while (DIRECT_HISTORY.size() > maxKeep) DIRECT_HISTORY.remove(0);
            }
        }
        return reply;
    }

    // ==================== 小爱同学 Lite 桥接（复刻小飞协议）====================

    static JSONObject xiaoaiState(Object ctx) {
        JSONObject d = J.obj();
        boolean installed = false;
        String verName = "";
        int verCode = 0;
        if (ctx instanceof android.content.Context) {
            try {
                android.content.pm.PackageManager pm = ((android.content.Context) ctx).getPackageManager();
                android.content.pm.PackageInfo pi = pm.getPackageInfo(XIAOAI_PKG, 0);
                if (pi != null) {
                    installed = true;
                    verName = nz(pi.versionName);
                    verCode = pi.versionCode;
                }
            } catch (Throwable ignore) { }
        }
        J.put(d, "package", XIAOAI_PKG);
        J.put(d, "installed", Boolean.valueOf(installed));
        J.put(d, "versionName", verName);
        J.put(d, "versionCode", Integer.valueOf(verCode));
        J.put(d, "modeActive", Boolean.valueOf(isXiaoaiActive()));
        return d;
    }

    static JSONObject wakeXiaoai(Object ctx) {
        JSONObject d = xiaoaiState(ctx);
        if (!d.optBoolean("installed", false)) {
            return J.err("", "E_XIAOAI_NOT_INSTALLED",
                    "未检测到小爱同学 Lite（" + XIAOAI_PKG + "），请先通过 ADB 安装", d);
        }
        try {
            android.content.Context ac = (android.content.Context) ctx;
            android.content.Intent it = new android.content.Intent("com.xiaomi.xiaoailit.wakeupstart");
            it.setPackage(XIAOAI_PKG);
            ac.sendBroadcast(it);
            J.put(d, "waked", Boolean.TRUE);
            return J.ok("", d);
        } catch (Throwable t) {
            return J.err("", "E_XIAOAI_FAIL", "发送小爱唤醒广播失败: " + t.getMessage(), d);
        }
    }

    static JSONObject restartXiaoai(Object ctx) {
        JSONObject d = xiaoaiState(ctx);
        if (!d.optBoolean("installed", false)) {
            return J.err("", "E_XIAOAI_NOT_INSTALLED",
                    "未检测到小爱同学 Lite（" + XIAOAI_PKG + "），无法重启", d);
        }
        try {
            android.content.Context ac = (android.content.Context) ctx;
            try {
                android.app.ActivityManager am = (android.app.ActivityManager) ac.getSystemService("activity");
                if (am != null) am.killBackgroundProcesses(XIAOAI_PKG);
            } catch (Throwable ignore) { }
            android.content.Intent launch = ac.getPackageManager().getLaunchIntentForPackage(XIAOAI_PKG);
            if (launch != null) {
                launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                ac.startActivity(launch);
            }
            J.put(d, "restarted", Boolean.TRUE);
            return J.ok("", d);
        } catch (Throwable t) {
            return J.err("", "E_XIAOAI_FAIL", "重启小爱服务失败: " + t.getMessage(), d);
        }
    }

    static JSONObject previewTts(Object ctx, JSONObject req) {
        JSONObject d = J.obj();
        if (ctx == null) return J.err("", "E_NOT_READY", "Context 未就绪", d);
        ensurePrefsLoaded(ctx);

        JSONObject args = req != null ? req : J.obj();
        String effUrl = normUrl(args.optString("url", args.optString("gw_url", gwUrl)));
        if (effUrl.isEmpty()) {
            return J.err("", "E_NO_GATEWAY", "网关地址为空，请先填写并保存语音网关地址", d);
        }
        String text = args.optString("text", "你好，我是斐讯音箱，这是音色试听").trim();
        if (text.isEmpty()) text = "你好，我是斐讯音箱，这是音色试听";
        String effEngine = def(args.optString("engine", ""), ttsEngine);
        String effVoice = nz(args.optString("voice", ""));

        Map<String, String> hdr = buildGatewayHeaders(ctx);
        hdr.put("X-TTS-Engine", effEngine);
        if ("edge".equalsIgnoreCase(effEngine)) {
            String ev = effVoice.isEmpty() ? def(args.optString("edge_voice", ""), edgeVoice) : effVoice;
            if (!ev.isEmpty()) {
                hdr.put("X-Edge-Voice", ev);
                effVoice = ev;
            }
        } else if ("xf".equalsIgnoreCase(effEngine)) {
            String xv = effVoice.isEmpty() ? def(args.optString("xf_voice", ""), xfVoice) : effVoice;
            if (!xv.isEmpty()) {
                hdr.put("X-XF-Voice", xv);
                effVoice = xv;
            }
        }
        String ovSf = nz(args.optString("sf_key", ""));
        if (!ovSf.isEmpty()) hdr.put("X-SF-ApiKey", ovSf);
        String ovId = nz(args.optString("app_id", ""));
        String ovKey = nz(args.optString("api_key", ""));
        String ovSec = nz(args.optString("api_secret", ""));
        if (!ovId.isEmpty()) hdr.put("X-XF-AppID", ovId);
        if (!ovKey.isEmpty()) hdr.put("X-XF-ApiKey", ovKey);
        if (!ovSec.isEmpty()) hdr.put("X-XF-ApiSecret", ovSec);

        J.put(d, "url", effUrl);
        J.put(d, "engine", effEngine);
        J.put(d, "voice", effVoice);

        MediaPlayer mp = new MediaPlayer();
        File dir = (File) Ref.call(ctx, "getCacheDir");
        File tmp = new File(dir != null ? dir : new File("/data/local/tmp"), "gw_tts.mp3");
        try {
            StringBuilder u = new StringBuilder(effUrl)
                    .append("/tts?engine=").append(URLEncoder.encode(effEngine, "UTF-8"));
            if (!effVoice.isEmpty()) {
                u.append("&voice=").append(URLEncoder.encode(effVoice, "UTF-8"));
            }
            u.append("&text=").append(URLEncoder.encode(text, "UTF-8"));
            String reqUrl = u.toString();

            byte[] audio;
            try {
                audio = httpRequestBytes("POST", reqUrl, hdr, new byte[0], 15000);
            } catch (HttpStatusException hse) {
                if (hse.code == 405 || hse.code == 404) {
                    audio = httpRequestBytes("GET", reqUrl, hdr, null, 15000);
                } else {
                    throw hse;
                }
            }
            if (audio == null || audio.length < 64) {
                return J.err("", "E_PREVIEW_FAIL", "网关返回音频为空（长度=" + (audio == null ? 0 : audio.length) + "）", d);
            }
            FileOutputStream fos = new FileOutputStream(tmp);
            try { fos.write(audio); } finally { fos.close(); }
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setDataSource(tmp.getAbsolutePath());
            mp.prepare();
            mp.start();
            long endAt = System.currentTimeMillis() + 12000L;
            while (mp.isPlaying() && System.currentTimeMillis() < endAt) sleep(100);
            J.put(d, "bytes", Integer.valueOf(audio.length));
            return J.ok("", d);
        } catch (Throwable t) {
            L.w("[gw] TTS 播报失败: " + t.getMessage());
            return J.err("", "E_PREVIEW_FAIL", t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName(), d);
        } finally {
            try { mp.stop(); } catch (Throwable ignore) { }
            try { mp.release(); } catch (Throwable ignore) { }
        }
    }

    static JSONObject testGateway(Object ctx, String urlOverride) {
        String u = normUrl(urlOverride);
        if (u.isEmpty()) {
            if (ctx != null) initFromPrefs(ctx);
            u = gwUrl;
        }
        JSONObject d = J.obj();
        J.put(d, "url", u);
        if (u.isEmpty()) return J.err("", "E_NO_SERVICE", "未配置自建语音网关地址", d);
        try {
            byte[] ack = httpGetBytes(u + "/ack", null, 5000);
            J.put(d, "reachable", Boolean.TRUE);
            J.put(d, "ackBytes", Integer.valueOf(ack == null ? 0 : ack.length));
            return J.ok("", d);
        } catch (Throwable t) {
            return J.err("", "E_UPSTREAM", "连接网关失败: " + t.getMessage(), d);
        }
    }

    private static void playAck(Object ctx) {
        if (gwUrl.isEmpty() || ctx == null) return;
        MediaPlayer mp = new MediaPlayer();
        File dir = (File) Ref.call(ctx, "getCacheDir");
        File tmp = new File(dir != null ? dir : new File("/data/local/tmp"), "gw_ack.mp3");
        try {
            byte[] data = httpGetBytes(gwUrl + "/ack", buildGatewayHeaders(ctx), 2500);
            if (data == null || data.length < 64) return;
            FileOutputStream fos = new FileOutputStream(tmp);
            try { fos.write(data); } finally { fos.close(); }
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            mp.setDataSource(tmp.getAbsolutePath());
            mp.prepare();
            mp.start();
            long end = System.currentTimeMillis() + 1800L;
            while (mp.isPlaying() && System.currentTimeMillis() < end) sleep(60);
        } catch (Throwable ignore) {
        } finally {
            try { mp.stop(); } catch (Throwable ignore) { }
            try { mp.release(); } catch (Throwable ignore) { }
        }
    }

    // ==================== 引擎状态辅助 ====================

    private static void reenterChat(final Object ctx, final Object light) {
        syntheticWakeup = true;
        factoryUtteranceHandled = false;
        lightLamp(light, true);
        postMain(new Runnable() {
            @Override
            public void run() {
                enterAsrSafe(ctx);
            }
        }, 250L);
    }

    private static void restoreWakeup(final Object ctx, final Object light) {
        sessionStartMs = 0L;
        factoryUtteranceHandled = false;
        factoryLoadingLightOn = false;
        final Object resolvedLight = resolveLight(light, ctx);
        lightLamp(resolvedLight, false);
        if (musicPausedByWakeup) {
            final long wakeEpochSnapshot = wakeupHubPauseEpoch;
            musicPausedByWakeup = false;
            EXEC.submit(new Runnable() {
                @Override
                public void run() {
                    JSONObject st = callHubOp("player.state", new JSONObject());
                    if (shouldSkipWakeupResume(st, wakeEpochSnapshot)) {
                        HandlerRegistrar.clearMusicShouldResume(ctx);
                        return;
                    }
                    JSONObject r = callHubOp("player.resume", new JSONObject());
                    if (r == null || !r.optBoolean("ok", false)) {
                        Object p = HandlerRegistrar.playerOf(null, false);
                        if (p != null) {
                            try { Ref.call(p, "resume"); } catch (Throwable ignore) { }
                        }
                    }
                }
            });
        }
        postMain(new Runnable() {
            @Override
            public void run() {
                enterWakeupSafe(ctx);
                lightLamp(resolvedLight, false);
            }
        }, 0L);
        PlaybackWakeupSync.triggerSoon(400L);
    }

    private static void scheduleRestoreWakeup(final Object ctx, final Object light, long delayMs) {
        postMain(new Runnable() {
            @Override
            public void run() {
                restoreWakeup(ctx, light);
            }
        }, delayMs);
    }

    private static void enterAsrSafe(Object ctx) {
        if (ctx == null) return;
        try {
            Method m = ctx.getClass().getMethod("enterASR");
            m.setAccessible(true);
            m.invoke(ctx);
        } catch (Throwable t) {
            L.w("[gw] enterASR 失败: " + t.getMessage());
        }
    }

    private static void stopAsrSafe(Object ctx) {
        if (ctx == null) return;
        try {
            Method m = ctx.getClass().getMethod("stopASR");
            m.setAccessible(true);
            m.invoke(ctx);
        } catch (Throwable ignore) { }
    }

    private static void enterWakeupSafe(Object ctx) {
        if (ctx == null) return;
        try {
            Method m = ctx.getClass().getMethod("enterWakeup", boolean.class);
            m.setAccessible(true);
            m.invoke(ctx, Boolean.FALSE);
        } catch (Throwable ignore) { }
    }

    private static Object resolveLight(Object light, Object ctx) {
        if (light != null) {
            lastLight = light;
            return light;
        }
        if (lastLight != null) return lastLight;
        Object found = HandlerRegistrar.lightOf(ctx != null ? ctx : lastCtx);
        if (found != null) lastLight = found;
        return found;
    }

    /**
     * 仅在当前轮已经历 onASREventRecordingStop（loading 灯已点亮）时才熄灭加载呼吸灯，
     * 避免在“我在”唤醒提示播报结束（即将 enterASR 拾音）时误调 onInterrupt() 熄灭白色唤醒听音灯。
     */
    static void turnOffLoadingLampIfActive(Object ctx, Object light) {
        if (!factoryLoadingLightOn) return;
        factoryLoadingLightOn = false;
        Object resolved = resolveLight(light, ctx);
        if (resolved == null) return;
        try { Ref.call(resolved, "onTTSEnd"); } catch (Throwable ignore) { }
        try { Ref.call(resolved, "onRecognizeStop"); } catch (Throwable ignore) { }
    }

    static void lightLamp(Object light, boolean on) {
        light = resolveLight(light, lastCtx);
        if (light == null) return;
        if (on) {
            try { Ref.call(light, "onRecognizeStart"); } catch (Throwable ignore) { }
            return;
        }
        // PhicommLightListener 未覆写 onRecognizeStop（继承 SimpleLightListener 空实现），
        // 仅在 onInterrupt / onTTSEnd 里调用 turnOffLoadingLight() 关闭顶部闪烁呼吸灯。
        try { Ref.call(light, "onInterrupt"); } catch (Throwable ignore) { }
        try { Ref.call(light, "onRecognizeStop"); } catch (Throwable ignore) { }
    }

    static int getAsrMaxDurationSec() {
        return asrMaxDurationSec;
    }

    static synchronized void setAsrMaxDurationSec(Object ctx, int sec) {
        asrMaxDurationSec = clampAsrSec(sec);
        Object sp = prefsOf(ctx);
        if (sp != null) {
            try {
                Object ed = sp.getClass().getMethod("edit").invoke(sp);
                if (ed != null) {
                    ed.getClass().getMethod("putInt", String.class, int.class)
                            .invoke(ed, "asr_max_sec", Integer.valueOf(asrMaxDurationSec));
                    ed.getClass().getMethod("apply").invoke(ed);
                }
            } catch (Throwable ignore) { }
        }
    }

    private static int clampAsrSec(int sec) {
        if (sec < 1) return 1;
        if (sec > 30) return 30;
        return sec;
    }

    private static synchronized void armWatchdog(final Object ctx) {
        disarmWatchdog();
        final int sec = clampAsrSec(asrMaxDurationSec);
        Runnable r = new Runnable() {
            @Override
            public void run() {
                if (watchdogTask != this) return;
                L.w("[gw] ASR " + sec + "s 超时看门狗触发");
                stopAsrSafe(ctx);
            }
        };
        watchdogTask = r;
        postMain(r, sec * 1000L);
    }

    private static synchronized void disarmWatchdog() {
        if (watchdogTask != null) {
            removeMain(watchdogTask);
            watchdogTask = null;
        }
    }

    // ==================== 录音文件 & PCM→WAV 纯算法 ====================

    private static byte[] findLatestRecording() {
        try {
            File dir = new File(Environment.getExternalStorageDirectory(), "unisound/record/asr");
            File[] fs = dir.listFiles();
            if (fs == null || fs.length == 0) return null;
            File latest = null;
            for (int i = 0; i < fs.length; i++) {
                File f = fs[i];
                if (!f.isFile() || !f.getName().endsWith(".pcm")) continue;
                if (latest == null || f.lastModified() > latest.lastModified()) {
                    latest = f;
                }
            }
            if (latest == null) return null;
            lastRecordingFile = latest;
            return readAll(latest);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void deleteLastRecording() {
        File f = lastRecordingFile;
        lastRecordingFile = null;
        if (f != null) {
            try { f.delete(); } catch (Throwable ignore) { }
        }
        try {
            File dir = new File(Environment.getExternalStorageDirectory(), "unisound/record/asr");
            File[] fs = dir.listFiles();
            if (fs != null && fs.length > 4) {
                long cutoff = System.currentTimeMillis() - 120000L;
                for (int i = 0; i < fs.length; i++) {
                    if (fs[i].isFile() && fs[i].getName().endsWith(".pcm") && fs[i].lastModified() < cutoff) {
                        try { fs[i].delete(); } catch (Throwable ignore) { }
                    }
                }
            }
        } catch (Throwable ignore) { }
    }

    /** 4 通道 16-bit 交织 PCM → 取第 0 通道单声道（1/4 长度 -> 2 字节采样） */
    static byte[] deinterleaveCh0(byte[] pcm) {
        if (pcm == null) return new byte[0];
        int frames = pcm.length / 8; // 4 ch * 2 bytes = 8 bytes per multi-mic frame
        if (frames <= 0) {
            // 非 4 通道时按每帧 4 字节（双声道）或原样兜底
            int f2 = pcm.length / 4;
            if (f2 <= 0) return pcm;
            byte[] out2 = new byte[f2 * 2];
            for (int i = 0; i < f2; i++) {
                out2[i * 2] = pcm[i * 4];
                out2[i * 2 + 1] = pcm[i * 4 + 1];
            }
            return out2;
        }
        byte[] out = new byte[frames * 2];
        for (int i = 0; i < frames; i++) {
            int src = i * 8;
            out[i * 2] = pcm[src];
            out[i * 2 + 1] = pcm[src + 1];
        }
        return out;
    }

    /** 单声道 16-bit PCM 封装 44 字节 RIFF/WAVE 头 */
    static byte[] wavBytes(byte[] monoPcm, int sampleRate) {
        int len = monoPcm == null ? 0 : monoPcm.length;
        byte[] out = new byte[44 + len];
        putAscii(out, 0, "RIFF");
        putIntLE(out, 4, 36 + len);
        putAscii(out, 8, "WAVE");
        putAscii(out, 12, "fmt ");
        putIntLE(out, 16, 16);
        putShortLE(out, 20, 1);
        putShortLE(out, 22, 1);
        putIntLE(out, 24, sampleRate);
        putIntLE(out, 28, sampleRate * 2);
        putShortLE(out, 32, 2);
        putShortLE(out, 34, 16);
        putAscii(out, 36, "data");
        putIntLE(out, 40, len);
        if (len > 0) System.arraycopy(monoPcm, 0, out, 44, len);
        return out;
    }

    // ==================== HTTP 客户端 ====================

    private static Map<String, String> buildGatewayHeaders(Object ctx) {
        ensurePrefsLoaded(ctx);
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put("X-SF-ApiKey", sfKey);
        h.put("X-ASR-Model", asrModel);
        h.put("X-TTS-Engine", ttsEngine);
        h.put("X-Edge-Voice", edgeVoice);
        if (!xfVoice.isEmpty()) h.put("X-XF-Voice", xfVoice);
        if (!xfAppId.isEmpty() && !xfApiKey.isEmpty() && !xfApiSecret.isEmpty()) {
            h.put("X-XF-AppID", xfAppId);
            h.put("X-XF-ApiKey", xfApiKey);
            h.put("X-XF-ApiSecret", xfApiSecret);
        }
        return h;
    }

    private static void appendConfigHeaders(Object ctx, Map<String, String> hdr) {
        try {
            JSONObject cfg = WebConfigBridge.read(ctx).optJSONObject("values");
            if (cfg == null) return;
            boolean aiOn = cfg.optBoolean("ai_enabled", false)
                    || "true".equalsIgnoreCase(cfg.optString("ai_enabled", ""));
            if (aiOn && !cfg.optString("ai_base_url", "").isEmpty()) {
                hdr.put("X-AI-Enabled", "1");
                hdr.put("X-AI-Base-Url", cfg.optString("ai_base_url", ""));
                hdr.put("X-AI-Api-Key", cfg.optString("ai_api_key", ""));
                hdr.put("X-AI-Model", cfg.optString("ai_model", ""));
                hdr.put("X-AI-Backup-Base-Url", cfg.optString("ai_backup_base_url", ""));
                hdr.put("X-AI-Backup-Api-Key", cfg.optString("ai_backup_api_key", ""));
                hdr.put("X-AI-Backup-Model", cfg.optString("ai_backup_model", ""));
            }
            if (!cfg.optString("ha_url", "").isEmpty()) {
                hdr.put("X-HA-Url", cfg.optString("ha_url", ""));
                hdr.put("X-HA-Token", cfg.optString("ha_token", ""));
                hdr.put("X-HA-Agent", cfg.optString("ha_agent", ""));
            }
        } catch (Throwable ignore) { }
    }

    private static String httpPostMultipart(String urlStr, byte[] wav, Map<String, String> headers, int timeoutMs) throws Exception {
        String boundary = "----R1GwBoundary" + System.currentTimeMillis();
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getValue() != null && !e.getValue().isEmpty()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
        }
        try {
            OutputStream out = conn.getOutputStream();
            try {
                String partHdr = "--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"audio\"; filename=\"a.wav\"\r\n"
                        + "Content-Type: audio/wav\r\n\r\n";
                out.write(partHdr.getBytes("UTF-8"));
                out.write(wav);
                out.write(("\r\n--" + boundary + "--\r\n").getBytes("UTF-8"));
                out.flush();
            } finally {
                out.close();
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            byte[] resp = readStream(in);
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code + ": " + new String(resp, "UTF-8"));
            return new String(resp, "UTF-8");
        } finally {
            conn.disconnect();
        }
    }

    private static String httpGetText(String urlStr, Map<String, String> headers, int timeoutMs) throws Exception {
        return new String(httpGetBytes(urlStr, headers, timeoutMs), "UTF-8");
    }

    private static final class HttpStatusException extends Exception {
        final int code;
        HttpStatusException(int code, String body) {
            super("HTTP " + code + (body != null && !body.isEmpty() ? ": " + body : ""));
            this.code = code;
        }
    }

    private static byte[] httpGetBytes(String urlStr, Map<String, String> headers, int timeoutMs) throws Exception {
        return httpRequestBytes("GET", urlStr, headers, null, timeoutMs);
    }

    private static byte[] httpRequestBytes(String method, String urlStr, Map<String, String> headers,
                                           byte[] body, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setConnectTimeout(Math.min(timeoutMs, 2500));
        conn.setReadTimeout(timeoutMs);
        conn.setRequestMethod(method);
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getValue() != null && !e.getValue().isEmpty()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
        }
        try {
            if (body != null) {
                conn.setDoOutput(true);
                OutputStream out = conn.getOutputStream();
                try {
                    if (body.length > 0) out.write(body);
                    out.flush();
                } finally {
                    out.close();
                }
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            byte[] resp = readStream(in);
            if (code < 200 || code >= 300) {
                String snippet = resp.length > 0 ? new String(resp, 0, Math.min(resp.length, 160), "UTF-8") : "";
                throw new HttpStatusException(code, snippet);
            }
            return resp;
        } finally {
            conn.disconnect();
        }
    }

    static boolean isBusyForWakeupSync() {
        return SESSION_BUSY.get() || sessionStartMs != 0L;
    }

    static JSONObject queryPlayerBriefState() {
        JSONObject args = new JSONObject();
        J.put(args, "brief", Boolean.TRUE);
        JSONObject res = callHubOp("player.state", args, 1500);
        observeHubState(res);
        return res;
    }

    static void onPauseOrStopCleared(Object ctx) {
        musicPausedByWakeup = false;
        HandlerRegistrar.clearMusicShouldResume(ctx != null ? ctx : lastCtx);
    }

    static boolean shouldSkipWakeupResume(JSONObject stateResp, long wakeEpochSnapshot) {
        if (stateResp == null) return false;
        JSONObject d = stateResp.has("data") ? stateResp.optJSONObject("data") : stateResp;
        if (d == null) return false;
        if (d.optBoolean("userPaused", false)) return true;
        if (d.has("pauseEpoch")) {
            long curEpoch = d.optLong("pauseEpoch", -1L);
            if (wakeEpochSnapshot >= 0L && curEpoch != wakeEpochSnapshot) return true;
        }
        int ps = d.optInt("playState", -1);
        return ps == 0 || ps == 5;
    }

    static void observeHubState(JSONObject stateResp) {
        if (stateResp == null) return;
        JSONObject d = stateResp.has("data") ? stateResp.optJSONObject("data") : stateResp;
        if (d == null) return;
        long epoch = d.optLong("pauseEpoch", -1L);
        boolean userPaused = d.optBoolean("userPaused", false);
        boolean epochAdvanced = epoch >= 0L && epoch != lastObservedPauseEpoch;
        if (epoch >= 0L) lastObservedPauseEpoch = epoch;
        if (userPaused || epochAdvanced) {
            if (epochAdvanced && wakeupHubPauseEpoch >= 0L && epoch != wakeupHubPauseEpoch) {
                musicPausedByWakeup = false;
            }
            if (userPaused) {
                musicPausedByWakeup = false;
                HandlerRegistrar.clearMusicShouldResume(lastCtx);
            }
        }
    }

    private static void ensureWakeupAfterWakeFree(final Object ctx) {
        final EngineBridge eb = DevCfg.engineBridge();
        if (eb != null && eb.isIdle()) {
            postMain(new Runnable() {
                @Override
                public void run() {
                    enterWakeupSafe(ctx);
                }
            }, 0L);
        }
    }

    private static JSONObject callHubOp(String op, JSONObject args) {
        return callHubOp(op, args, 8000);
    }

    private static JSONObject callHubOp(String op, JSONObject args, int readTimeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("http://127.0.0.1:8080/op").openConnection();
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            JSONObject body = new JSONObject();
            body.put("op", op);
            body.put("args", args == null ? new JSONObject() : args);
            OutputStream out = conn.getOutputStream();
            try {
                out.write(body.toString().getBytes("UTF-8"));
                out.flush();
            } finally {
                out.close();
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            byte[] resp = readStream(in);
            return new JSONObject(new String(resp, "UTF-8"));
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignore) { }
        }
    }

    private static byte[] readAll(File f) throws Exception {
        FileInputStream fis = new FileInputStream(f);
        try {
            return readStream(fis);
        } finally {
            fis.close();
        }
    }

    private static byte[] readStream(InputStream in) throws Exception {
        if (in == null) return new byte[0];
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally {
            try { in.close(); } catch (Throwable ignore) { }
        }
    }

    private static void putAscii(byte[] dst, int off, String s) {
        for (int i = 0; i < s.length(); i++) dst[off + i] = (byte) s.charAt(i);
    }

    private static void putIntLE(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >> 8) & 0xFF);
        dst[off + 2] = (byte) ((v >> 16) & 0xFF);
        dst[off + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static void putShortLE(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >> 8) & 0xFF);
    }

    private static String normUrl(String s) {
        if (s == null) return "";
        String t = s.trim();
        while (t.endsWith("/")) t = t.substring(0, t.length() - 1);
        return t;
    }

    private static String nz(String s) { return s == null ? "" : s.trim(); }
    private static String nzObj(Object o) { return o == null ? "" : String.valueOf(o).trim(); }
    private static String def(String s, String d) { String t = nz(s); return t.isEmpty() ? d : t; }
    private static boolean asBool(Object v) {
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        return "true".equalsIgnoreCase(String.valueOf(v)) || "1".equals(String.valueOf(v));
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignore) { }
    }
}
