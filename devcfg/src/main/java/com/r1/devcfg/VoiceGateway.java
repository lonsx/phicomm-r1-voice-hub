package com.r1.devcfg;

import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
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
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * 自建语音网关引擎（纯 Java 复刻老汪 GatewayClient + GatewayGuard 核心链路，无激活码/无心跳校验）。
 *
 * ── 工作流 ─────────────────────────────────────────────────
 *   1. 配置开启 (gw.enabled=true) 后自动置位 ANTConfigPreference.saveRecognizerRecording = true，
 *      让原厂 IAudioSourceAEC 把 4 麦回声消除后的 PCM 写入 /sdcard/unisound/record/asr/。
 *   2. GatewayGuard 挂在 ANTPipeline 头部，拦截唤醒 / 录音结束 / 识别结果：
 *      · onWakeupResult      → 防抖 + 暂停音乐 + 本地/缓存提示音 + 进入 ASR 拾音
 *      · onASREventRecordingStop / RecognitionEnd / Error
 *                            → 取最新 .pcm 抽出第 0 声道转为 16kHz 单声道 WAV
 *                            → 按 asrChain 依次尝试 原厂云知声 / 直连硅基流动 / 直连讯飞
 *                            → 本地 IntentRouter + 天气 / HA / 大模型直连 NLU
 *                            → 分发 action（音量/播控/闹钟）/ music / book / reply TTS
 *      · TTS 播报            → 按 ttsChain 直连 Edge-TTS / 讯飞 / 原厂离线播报并自动续聊
 */
final class VoiceGateway {

    private static final String PREFS = "gateway_prefs";
    private static final int SAMPLE_RATE = 16000;
    private static final int MIN_PCM_BYTES = 8000;
    private static final int MAX_PCM_BYTES = 50 * 1024 * 1024;
    private static final int DEFAULT_ASR_MAX_SEC = 25;
    private static final int DEFAULT_ASR_BACK_SIL_MS = 800;
    private static volatile int asrMaxDurationSec = DEFAULT_ASR_MAX_SEC;
    private static volatile int asrBackSilMs = DEFAULT_ASR_BACK_SIL_MS;

    static {
        try {
            System.setProperty("http.keepAlive", "true");
            System.setProperty("http.maxConnections", "8");
        } catch (Throwable ignore) { }
    }

    private static ExecutorService newIdlePool(int maxThreads, long keepAliveSec, final String prefix) {
        java.util.concurrent.ThreadPoolExecutor ex = new java.util.concurrent.ThreadPoolExecutor(
                maxThreads, maxThreads, keepAliveSec, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(),
                new java.util.concurrent.ThreadFactory() {
                    private final AtomicInteger seq = new AtomicInteger(0);
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, maxThreads == 1 ? prefix : (prefix + "-" + seq.incrementAndGet()));
                        t.setDaemon(true);
                        return t;
                    }
                });
        ex.allowCoreThreadTimeOut(true);
        return ex;
    }

    private static final ExecutorService EXEC = newIdlePool(1, 60L, "gw-exec");
    /** 快通道执行器：专门运行免唤醒控制与打断指令，不被慢 LLM/TTS 会话阻塞 */
    private static final ExecutorService CTL_EXEC = newIdlePool(1, 60L, "gw-ctl");
    private static final ExecutorService ACK_EXEC = newIdlePool(1, 45L, "gw-ack");
    private static final ExecutorService TTS_PREP_EXEC = newIdlePool(2, 45L, "gw-tts-prep");
    private static final ExecutorService ABORT_EXEC = newIdlePool(1, 45L, "gw-abort");
    private static final java.util.Set<HttpURLConnection> ACTIVE_CONNS =
            Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<HttpURLConnection, Boolean>());
    private static final Object LOCAL_TTS_WAIT_LOCK = new Object();
    private static final AtomicInteger LOCAL_TTS_DONE_SEQ = new AtomicInteger(0);
    private static final Object MP3_WAIT_LOCK = new Object();
    private static final int SILENT_RMS_THRESHOLD = 3;
    private static final int SILENT_WINDOW_RMS_THRESHOLD = 8;
    private static final int SILENT_PEAK_THRESHOLD = 24;
    private static final int SILENT_WINDOW_SAMPLES = 3200; // 200ms @ 16kHz
    private static volatile String lastChannelStats = "";
    private static volatile java.util.concurrent.atomic.AtomicBoolean activeSoftVadAbort = null;
    private static volatile Handler mainHandler;

    static void notifyLocalTtsFinished() {
        LOCAL_TTS_DONE_SEQ.incrementAndGet();
        synchronized (LOCAL_TTS_WAIT_LOCK) {
            LOCAL_TTS_WAIT_LOCK.notifyAll();
        }
    }

    static void abortActiveConnections() {
        synchronized (MP3_WAIT_LOCK) {
            MP3_WAIT_LOCK.notifyAll();
        }
        if (ACTIVE_CONNS.isEmpty()) return;
        final List<HttpURLConnection> snapshot = new ArrayList<HttpURLConnection>(ACTIVE_CONNS);
        ACTIVE_CONNS.clear();
        ABORT_EXEC.submit(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < snapshot.size(); i++) {
                    try { snapshot.get(i).disconnect(); } catch (Throwable ignore) { }
                }
            }
        });
    }
    private static final AtomicBoolean SESSION_BUSY = new AtomicBoolean(false);
    private static final AtomicInteger SPEECH_GEN = new AtomicInteger(0);
    private static final Pattern P_LLM_CMD_INLINE = Pattern.compile("\\[CMD:[^\\]]*\\]");
    private static final Pattern P_SENTENCE_VALID = Pattern.compile(".*[\\p{L}\\p{N}\\u4e00-\\u9fa5].*");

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

    private static final String[] ASR_PROVIDERS = {"unisound", "gw", "doubao", "sf_direct", "xf"};
    private static final String[] TTS_PROVIDERS = {"local", "gw", "doubao", "edge", "xf"};

    private static volatile boolean gwEnabled = false;
    private static volatile String gwMode = "direct_ai"; // direct_ai | xiaoai (legacy gateway tolerated)
    private static volatile String asrChain = "";      // 逗号分隔: unisound,doubao,sf_direct,xf
    private static volatile String ttsChain = "";      // 逗号分隔: local,doubao,edge,xf
    private static volatile boolean aiEnabled = false;
    private static volatile boolean aiStream = true;
    private static volatile boolean aiBackupEnabled = false;
    private static volatile boolean aiBackupFlagSet = false;
    private static volatile String aiEngineMode = "api"; // legacy compat
    private static volatile boolean xiaoaiEnabled = false;
    private static volatile boolean muteBootSound = false;
    private static volatile boolean nightLightEnabled = false;
    private static volatile String gwUrl = "";
    private static volatile String gwProtocol = "auto";      // auto | r1_gateway | openai
    private static volatile String gwApiKey = "";
    private static volatile String gwAsrModel = "whisper-1";
    private static volatile String gwTtsModel = "tts-1";
    private static volatile String gwTtsVoice = "alloy";
    private static volatile String gwLlmRoute = "device";    // device | gateway
    private static volatile String asrModel = "FunAudioLLM/SenseVoiceSmall";
    private static volatile String sfKey = "";
    private static volatile String doubaoAppId = "";
    private static volatile String doubaoToken = "";
    private static volatile String doubaoVoice = DoubaoClient.DEFAULT_VOICE;
    private static volatile String doubaoAsrResource = DoubaoClient.DEFAULT_ASR_RESOURCE;
    private static volatile String doubaoTtsResource = DoubaoClient.DEFAULT_TTS_RESOURCE;
    private static volatile boolean doubaoAsrStream = true;
    private static volatile boolean xfAsrStream = true;
    private static volatile boolean gwAsrStream = true;
    private static volatile boolean gwTtsStream = true;
    private static volatile DoubaoClient.StreamingSession activeDoubaoAsr = null;
    private static volatile XunfeiClient.StreamingSession activeXunfeiAsr = null;
    private static volatile GatewayAsrStreamClient.StreamingSession activeGwAsr = null;
    private static volatile String activeGwAsrUrl = "";
    private static final Map<String, String[]> GATEWAY_PROTO_CACHE =
            new java.util.concurrent.ConcurrentHashMap<String, String[]>();
    private static final Map<String, Long> GATEWAY_COOLDOWN_UNTIL =
            new java.util.concurrent.ConcurrentHashMap<String, Long>();
    private static final long GATEWAY_COOLDOWN_MS = 60000L;
    private static final long GATEWAY_PROBE_INTERVAL_MS = 30000L;
    private static volatile long lastGwProbeAtMs = 0L;
    private static final AtomicBoolean GW_PROBE_RUNNING = new AtomicBoolean(false);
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
    private static volatile boolean lastUserPaused = false;
    private static volatile long asrRecordStartMs = 0L;
    private static volatile long asrRecordStopMs = 0L;
    private static volatile boolean inFollowUpTurn = false;
    private static volatile boolean syntheticWakeup = false;
    private static volatile boolean factoryUtteranceHandled = false;
    private static volatile boolean factoryLoadingLightOn = false;
    private static volatile String convId = "";
    private static volatile Object lastCtx;
    private static volatile Object lastLight;
    private static volatile int lastWakeupAngle = 0;
    private static volatile Runnable watchdogTask;
    private static volatile File lastRecordingFile;
    private static final double MIX_LOCAL_FALLBACK_MIN_SCORE = -20.0;
    private static volatile Runnable pendingLocalAction;
    private static volatile String lastFactoryWeatherJson = "";
    private static volatile long lastFactoryWeatherAtMs = 0L;
    private static final Object LOCAL_TTS_LOCK = new Object();
    private static String localTtsPassThroughText = "";
    private static long localTtsPassThroughUntilMs = 0L;

    private VoiceGateway() { }

    private static long monotonicMs() {
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable ignore) {
            return System.nanoTime() / 1000000L;
        }
    }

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
            gwMode = def(spStr(sp, "gw_mode", ""), "direct_ai");
            asrChain = nz(spStr(sp, "asr_chain", ""));
            ttsChain = nz(spStr(sp, "tts_chain", ""));
            aiEnabled = spBool(sp, "ai_enabled", false);
            aiStream = spBool(sp, "ai_stream", true);
            aiBackupEnabled = spBool(sp, "ai_backup_enabled", false);
            aiBackupFlagSet = spBool(sp, "ai_backup_flag_set", false);
            aiEngineMode = def(spStr(sp, "ai_engine_mode", ""), "api");
            xiaoaiEnabled = spBool(sp, "xiaoai_enabled", false);
            gwUrl = normUrlList(spStr(sp, "gw_url", ""));
            gwProtocol = def(spStr(sp, "gw_protocol", ""), "auto");
            gwApiKey = nz(spStr(sp, "gw_api_key", ""));
            gwAsrModel = def(spStr(sp, "gw_openai_asr_model", ""), "whisper-1");
            gwTtsModel = def(spStr(sp, "gw_tts_model", ""), "tts-1");
            gwTtsVoice = def(spStr(sp, "gw_tts_voice", ""), "alloy");
            gwLlmRoute = def(spStr(sp, "gw_llm_route", ""), "device");
            sfKey = nz(spStr(sp, "sf_api_key", ""));
            asrModel = def(spStr(sp, "asr_model", ""), "FunAudioLLM/SenseVoiceSmall");
            doubaoAppId = nz(spStr(sp, "doubao_app_id", ""));
            doubaoToken = nz(spStr(sp, "doubao_token", ""));
            doubaoVoice = def(spStr(sp, "doubao_voice", ""), DoubaoClient.DEFAULT_VOICE);
            doubaoAsrResource = def(spStr(sp, "doubao_asr_resource", ""), DoubaoClient.DEFAULT_ASR_RESOURCE);
            doubaoTtsResource = def(spStr(sp, "doubao_tts_resource", ""), DoubaoClient.DEFAULT_TTS_RESOURCE);
            doubaoAsrStream = spBool(sp, "doubao_asr_stream", true);
            xfAsrStream = spBool(sp, "xf_asr_stream", true);
            gwAsrStream = spBool(sp, "gw_asr_stream", true);
            gwTtsStream = spBool(sp, "gw_tts_stream", true);
            ttsEngine = def(spStr(sp, "tts_engine", ""), "edge");
            edgeVoice = def(spStr(sp, "edge_voice", ""), "zh-CN-XiaoxiaoNeural");
            xfAppId = nz(spStr(sp, "xf_app_id", ""));
            xfApiKey = nz(spStr(sp, "xf_api_key", ""));
            xfApiSecret = nz(spStr(sp, "xf_api_secret", ""));
            xfVoice = nz(spStr(sp, "xf_voice", ""));
            chatRounds = spInt(sp, "chat_rounds", 5);
            asrMaxDurationSec = clampAsrSec(spInt(sp, "asr_max_sec", DEFAULT_ASR_MAX_SEC));
            asrBackSilMs = clampAsrBackSilMs(spInt(sp, "asr_back_sil_ms", DEFAULT_ASR_BACK_SIL_MS));
            muteBootSound = spBool(sp, "mute_boot_sound", false);
            nightLightEnabled = spBool(sp, "night_light_enabled", false);
            AlarmBridge.setAlarmVolume(spInt(sp, "alarm_volume", 60));
            prefsLoaded = true;
            applyRecordingFlag(!isXiaoaiActive() && gwEnabled && hasNonUnisoundAsr());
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
        if (values.has("ai_stream")) {
            aiStream = asBool(values.opt("ai_stream"));
            edPutBool(ed, "ai_stream", aiStream);
            touched = true;
        }
        if (values.has("ai_backup_enabled")) {
            aiBackupEnabled = asBool(values.opt("ai_backup_enabled"));
            aiBackupFlagSet = true;
            edPutBool(ed, "ai_backup_enabled", aiBackupEnabled);
            edPutBool(ed, "ai_backup_flag_set", true);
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
        if (values.has("night_light_enabled")) {
            boolean prevNight = nightLightEnabled;
            nightLightEnabled = asBool(values.opt("night_light_enabled"));
            edPutBool(ed, "night_light_enabled", nightLightEnabled);
            if (nightLightEnabled && (!prevNight || factoryLoadingLightOn)) {
                suppressAllWakeupAndLoadingLights(lastCtx != null ? lastCtx : ctx, lastLight);
            }
            touched = true;
        }
        if (values.has("alarm_volume")) {
            try {
                int av = Integer.parseInt(String.valueOf(values.opt("alarm_volume")).trim());
                AlarmBridge.setAlarmVolume(av);
                edPutInt(ed, "alarm_volume", AlarmBridge.getAlarmVolume());
                touched = true;
            } catch (Throwable ignore) { }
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
        if (values.has("gw_asr_chain") || values.has("asr_chain")) {
            String ac = values.has("gw_asr_chain")
                    ? values.optString("gw_asr_chain", "")
                    : values.optString("asr_chain", "");
            asrChain = joinList(parseChain(ac, "", ASR_PROVIDERS));
            edPutStr(ed, "asr_chain", asrChain);
            touched = true;
        }
        if (values.has("gw_tts_chain") || values.has("tts_chain")) {
            String tc = values.has("gw_tts_chain")
                    ? values.optString("gw_tts_chain", "")
                    : values.optString("tts_chain", "");
            ttsChain = joinList(parseChain(tc, "", TTS_PROVIDERS));
            edPutStr(ed, "tts_chain", ttsChain);
            touched = true;
        }
        if (values.has("gw_url")) {
            gwUrl = normUrlList(values.optString("gw_url", ""));
            GATEWAY_PROTO_CACHE.clear();
            GATEWAY_COOLDOWN_UNTIL.clear();
            edPutStr(ed, "gw_url", gwUrl);
            touched = true;
        }
        if (values.has("gw_protocol") || values.has("gw_gateway_format")) {
            String gp = values.has("gw_protocol")
                    ? nz(values.optString("gw_protocol", "auto"))
                    : nz(values.optString("gw_gateway_format", "auto"));
            if (!"r1_gateway".equals(gp) && !"openai".equals(gp)) gp = "auto";
            gwProtocol = gp;
            GATEWAY_PROTO_CACHE.clear();
            edPutStr(ed, "gw_protocol", gwProtocol);
            touched = true;
        }
        if (values.has("gw_api_key")) {
            gwApiKey = nz(values.optString("gw_api_key", ""));
            edPutStr(ed, "gw_api_key", gwApiKey);
            touched = true;
        }
        if (values.has("gw_openai_asr_model")) {
            gwAsrModel = def(values.optString("gw_openai_asr_model", ""), "whisper-1");
            edPutStr(ed, "gw_openai_asr_model", gwAsrModel);
            touched = true;
        }
        if (values.has("gw_tts_model")) {
            gwTtsModel = def(values.optString("gw_tts_model", ""), "tts-1");
            edPutStr(ed, "gw_tts_model", gwTtsModel);
            touched = true;
        }
        if (values.has("gw_tts_voice")) {
            gwTtsVoice = def(values.optString("gw_tts_voice", ""), "alloy");
            edPutStr(ed, "gw_tts_voice", gwTtsVoice);
            touched = true;
        }
        if (values.has("gw_llm_route")) {
            String lr = nz(values.optString("gw_llm_route", "device"));
            if (!"gateway".equals(lr)) lr = "device";
            gwLlmRoute = lr;
            edPutStr(ed, "gw_llm_route", gwLlmRoute);
            touched = true;
        }
        if (values.has("gw_sf_key")) {
            sfKey = nz(values.optString("gw_sf_key", ""));
            edPutStr(ed, "sf_api_key", sfKey);
            touched = true;
        }
        if (values.has("gw_doubao_app_id")) {
            doubaoAppId = nz(values.optString("gw_doubao_app_id", ""));
            edPutStr(ed, "doubao_app_id", doubaoAppId);
            touched = true;
        }
        if (values.has("gw_doubao_token")) {
            doubaoToken = nz(values.optString("gw_doubao_token", ""));
            edPutStr(ed, "doubao_token", doubaoToken);
            touched = true;
        }
        if (values.has("gw_doubao_voice")) {
            doubaoVoice = def(values.optString("gw_doubao_voice", ""), DoubaoClient.DEFAULT_VOICE);
            edPutStr(ed, "doubao_voice", doubaoVoice);
            touched = true;
        }
        if (values.has("gw_doubao_asr_resource")) {
            doubaoAsrResource = def(values.optString("gw_doubao_asr_resource", ""), DoubaoClient.DEFAULT_ASR_RESOURCE);
            edPutStr(ed, "doubao_asr_resource", doubaoAsrResource);
            touched = true;
        }
        if (values.has("gw_doubao_tts_resource")) {
            doubaoTtsResource = def(values.optString("gw_doubao_tts_resource", ""), DoubaoClient.DEFAULT_TTS_RESOURCE);
            edPutStr(ed, "doubao_tts_resource", doubaoTtsResource);
            touched = true;
        }
        if (values.has("gw_doubao_asr_stream")) {
            doubaoAsrStream = asBool(values.opt("gw_doubao_asr_stream"));
            edPutBool(ed, "doubao_asr_stream", doubaoAsrStream);
            touched = true;
        }
        if (values.has("gw_xf_asr_stream")) {
            xfAsrStream = asBool(values.opt("gw_xf_asr_stream"));
            edPutBool(ed, "xf_asr_stream", xfAsrStream);
            touched = true;
        }
        if (values.has("gw_asr_stream")) {
            gwAsrStream = asBool(values.opt("gw_asr_stream"));
            edPutBool(ed, "gw_asr_stream", gwAsrStream);
            touched = true;
        }
        if (values.has("gw_tts_stream")) {
            gwTtsStream = asBool(values.opt("gw_tts_stream"));
            edPutBool(ed, "gw_tts_stream", gwTtsStream);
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
            EngineBridge eb = DevCfg.engineBridge();
            if (eb != null && eb.ready()) {
                eb.applyAsrMaxDuration(asrMaxDurationSec);
            }
            touched = true;
        }
        if (values.has("asr_back_sil_ms")) {
            try { asrBackSilMs = clampAsrBackSilMs(Integer.parseInt(String.valueOf(values.opt("asr_back_sil_ms")).trim())); }
            catch (Throwable ignore) { }
            if (ed != null) {
                try {
                    ed.getClass().getMethod("putInt", String.class, int.class)
                            .invoke(ed, "asr_back_sil_ms", Integer.valueOf(asrBackSilMs));
                } catch (Throwable ignore) { }
            }
            EngineBridge eb = DevCfg.engineBridge();
            if (eb != null && eb.ready()) {
                eb.applyAsrBackSilMs(asrBackSilMs);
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
            applyRecordingFlag(!isXiaoaiActive() && gwEnabled && hasNonUnisoundAsr());
            L.i("[gw] 网关配置已同步 enabled=" + gwEnabled + " mode=" + gwMode + " asr=" + joinList(effectiveAsrChain())
                    + " tts=" + joinList(effectiveTtsChain()) + " url=" + gwUrl
                    + " xiaoai=" + xiaoaiEnabled + " aiEnabled=" + aiEnabled + " rounds=" + chatRounds);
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

    private static void edPutInt(Object ed, String k, int v) {
        if (ed == null) return;
        try {
            ed.getClass().getMethod("putInt", String.class, int.class)
                    .invoke(ed, k, Integer.valueOf(v));
        } catch (Throwable ignore) { }
    }

    static synchronized void persistAlarmVolumeOnly(Object ctx, int vol) {
        Object sp = prefsOf(ctx != null ? ctx : lastCtx);
        if (sp == null) return;
        try {
            Object ed = sp.getClass().getMethod("edit").invoke(sp);
            edPutInt(ed, "alarm_volume", vol);
            if (ed != null) {
                try { ed.getClass().getMethod("apply").invoke(ed); }
                catch (Throwable ignore) { ed.getClass().getMethod("commit").invoke(ed); }
            }
        } catch (Throwable ignore) { }
    }

    static JSONObject readConfig(Object ctx) {
        ensurePrefsLoaded(ctx);
        JSONObject o = J.obj();
        J.put(o, "enabled", Boolean.valueOf(gwEnabled));
        J.put(o, "gw_mode", gwMode);
        J.put(o, "gw_asr_chain", joinList(effectiveAsrChain()));
        J.put(o, "gw_tts_chain", joinList(effectiveTtsChain()));
        J.put(o, "ai_enabled", Boolean.valueOf(aiEnabled));
        J.put(o, "ai_stream", Boolean.valueOf(aiStream));
        J.put(o, "ai_backup_enabled", Boolean.valueOf(aiBackupEnabled));
        J.put(o, "ai_engine_mode", aiEngineMode);
        J.put(o, "xiaoai_enabled", Boolean.valueOf(xiaoaiEnabled));
        J.put(o, "mute_boot_sound", Boolean.valueOf(muteBootSound));
        J.put(o, "night_light_enabled", Boolean.valueOf(nightLightEnabled));
        J.put(o, "alarm_volume", Integer.valueOf(AlarmBridge.getAlarmVolume()));
        J.put(o, "gw_url", gwUrl);
        J.put(o, "gw_protocol", gwProtocol);
        J.put(o, "gw_api_key", gwApiKey);
        J.put(o, "gw_openai_asr_model", gwAsrModel);
        J.put(o, "gw_tts_model", gwTtsModel);
        J.put(o, "gw_tts_voice", gwTtsVoice);
        J.put(o, "gw_llm_route", gwLlmRoute);
        J.put(o, "asr_model", asrModel);
        J.put(o, "tts_engine", ttsEngine);
        J.put(o, "edge_voice", edgeVoice);
        J.put(o, "xf_voice", xfVoice);
        J.put(o, "doubao_voice", doubaoVoice);
        J.put(o, "doubao_asr_resource", doubaoAsrResource);
        J.put(o, "doubao_tts_resource", doubaoTtsResource);
        J.put(o, "doubao_asr_stream", Boolean.valueOf(doubaoAsrStream));
        J.put(o, "xf_asr_stream", Boolean.valueOf(xfAsrStream));
        J.put(o, "gw_asr_stream", Boolean.valueOf(gwAsrStream));
        J.put(o, "gw_tts_stream", Boolean.valueOf(gwTtsStream));
        J.put(o, "chat_rounds", Integer.valueOf(chatRounds));
        J.put(o, "has_sf_key", Boolean.valueOf(!splitMulti(sfKey).isEmpty()));
        J.put(o, "has_xf", Boolean.valueOf(!splitXunfeiCredentials(xfAppId, xfApiKey, xfApiSecret).isEmpty()));
        J.put(o, "has_doubao", Boolean.valueOf(!splitMulti(doubaoToken).isEmpty()));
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
        return gwEnabled;
    }

    static boolean isGatewayNluMode() {
        return gwEnabled && !isXiaoaiActive() && !gwUrl.isEmpty() && "gateway".equals(gwLlmRoute);
    }

    static List<String> effectiveAsrChain() {
        if (!gwEnabled) return Collections.singletonList("unisound");
        List<String> parsed = parseChain(asrChain, "", ASR_PROVIDERS);
        if (!parsed.isEmpty()) return parsed;
        if ("xfyun".equalsIgnoreCase(firstItem(asrModel, ""))) {
            return java.util.Arrays.asList("xf", "sf_direct");
        }
        return java.util.Arrays.asList("sf_direct", "xf");
    }

    static List<String> effectiveTtsChain() {
        if (!gwEnabled) return Collections.singletonList("local");
        List<String> parsed = parseChain(ttsChain, "", TTS_PROVIDERS);
        if (!parsed.isEmpty()) return parsed;
        if ("direct_ai".equals(gwMode) && ttsChain.isEmpty() && !hasAnyTtsCredOrEdgeDefault()) {
            return Collections.singletonList("local");
        }
        if ("gw".equalsIgnoreCase(ttsEngine)) {
            return java.util.Arrays.asList("gw", "edge", "xf", "local");
        }
        if ("doubao".equalsIgnoreCase(ttsEngine)) {
            return java.util.Arrays.asList("doubao", "edge", "xf", "local");
        }
        if ("xf".equalsIgnoreCase(ttsEngine)) {
            return java.util.Arrays.asList("xf", "edge", "local");
        }
        return java.util.Arrays.asList("edge", "xf", "local");
    }

    private static boolean hasAnyTtsCredOrEdgeDefault() {
        return true;
    }

    static boolean isPrimaryUnisound() {
        List<String> c = effectiveAsrChain();
        return !c.isEmpty() && "unisound".equals(c.get(0));
    }

    static boolean hasNonUnisoundAsr() {
        List<String> c = effectiveAsrChain();
        for (int i = 0; i < c.size(); i++) {
            if (!"unisound".equals(c.get(i))) return true;
        }
        return false;
    }

    static boolean isActive(Object ctx) {
        ensurePrefsLoaded(ctx);
        return isXiaoaiActive() || (gwEnabled && !isPrimaryUnisound());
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
                // 打断语义的免唤醒指令立即递增代次并中止在途 HTTP 流，随后走快通道 CTL_EXEC
                if (dec.route == IntentRouter.Route.LOCAL_ACTION
                        && ("pause".equals(dec.action) || "stop".equals(dec.action)
                        || "exit_chat".equals(dec.action) || "sleep".equals(dec.action)
                        || "next".equals(dec.action) || "prev".equals(dec.action))) {
                    SPEECH_GEN.incrementAndGet();
                    abortActiveConnections();
                    notifyLocalTtsFinished();
                }
                CTL_EXEC.submit(new Runnable() {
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

        SPEECH_GEN.incrementAndGet();
        abortActiveConnections();
        notifyLocalTtsFinished();
        abortLiveAsrSessions();
        applyRecordingFlag(true);
        sessionStartMs = now;
        asrRecordStartMs = 0L;
        asrRecordStopMs = 0L;
        inFollowUpTurn = false;
        SESSION_BUSY.set(false);
        convId = "r1-" + Long.toHexString(now);
        chatLeft = chatRounds;

        // 若正在播歌（且非用户已暂停状态），先暂停以便清晰拾音
        try {
            AudioManager am = (AudioManager) Ref.call(appCtx, "getSystemService", "audio");
            if (!lastUserPaused && am != null && am.isMusicActive()) {
                Object p = HandlerRegistrar.playerOf(null, false);
                if (p != null) {
                    Ref.call(p, "pause");
                    wakeupHubPauseEpoch = lastObservedPauseEpoch;
                    musicPausedByWakeup = true;
                }
            }
        } catch (Throwable ignore) { }

        lightWakeupLamp(ctx, light);
        armWatchdog(ctx);
        maybeStartLiveAsrSession(appCtx, now);

        if (wasSyn) {
            postMain(new Runnable() {
                @Override
                public void run() {
                    enterAsrSafe(ctx);
                }
            }, 300L);
        } else {
            final int ackGen = SPEECH_GEN.get();
            ACK_EXEC.submit(new Runnable() {
                @Override
                public void run() {
                    playAck(appCtx);
                    postMain(new Runnable() {
                        @Override
                        public void run() {
                            if (SPEECH_GEN.get() == ackGen) enterAsrSafe(ctx);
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
        lightLamp(light, true);
        asrRecordStopMs = monotonicMs();
        disarmWatchdog();
        abortSoftVad();
        if ("asr_error".equals(reason)) {
            stopAsrSafe(ctx);
        }
        final DoubaoClient.StreamingSession liveDoubao = activeDoubaoAsr;
        activeDoubaoAsr = null;
        final XunfeiClient.StreamingSession liveXunfei = activeXunfeiAsr;
        activeXunfeiAsr = null;
        final GatewayAsrStreamClient.StreamingSession liveGw = activeGwAsr;
        activeGwAsr = null;
        final String liveGwUrl = activeGwAsrUrl;
        activeGwAsrUrl = "";
        long durMs = (asrRecordStopMs > asrRecordStartMs && asrRecordStartMs > 0L)
                ? (asrRecordStopMs - asrRecordStartMs) : 0L;
        if (liveDoubao != null) {
            liveDoubao.signalStop(durMs);
        }
        if (liveXunfei != null) {
            liveXunfei.signalStop(durMs);
        }
        if (liveGw != null) {
            liveGw.signalStop(durMs);
        }
        final Object fLight = light != null ? light : lastLight;
        final Object fCtx = ctx != null ? ctx : lastCtx;
        EXEC.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    processSessionWithStartIndex(appCtx, fCtx, fLight, 0, liveDoubao, liveXunfei, liveGw, liveGwUrl);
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
        cancelPendingLocalAsr();
        asrRecordStartMs = 0L;
        asrRecordStopMs = 0L;
        factoryUtteranceHandled = false;
        factoryLoadingLightOn = false;
        convId = "r1-" + Long.toHexString(System.currentTimeMillis());
        chatLeft = chatRounds;
    }

    static void onFactoryTtsPlayingEnd(Object ctx, Object light) {
        if (!factoryLoadingLightOn) {
            if (asrRecordStartMs <= 0L) {
                asrRecordStartMs = monotonicMs();
            }
            return;
        }
        turnOffLoadingLampIfActive(ctx, light);
    }

    static void onFactoryRecordingStop() {
        asrRecordStopMs = monotonicMs();
        factoryLoadingLightOn = true;
    }

    static void onFactoryRecordingStart(Object ctx, Object light) {
        if (ctx != null) lastCtx = ctx;
        if (light != null) lastLight = light;
        cancelPendingLocalAsr();
        if (asrRecordStartMs <= 0L) {
            asrRecordStartMs = monotonicMs();
        }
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
        captureFactoryWeatherNlu(rawResult);
        if (factoryUtteranceHandled) return true;

        final boolean mixLocal = !isFinalChannel && isMixModeLocalResult(rawResult);
        if (isFinalChannel) {
            cancelPendingLocalAsr();
        }

        final String text = extractFactoryAsrText(rawResult, true);
        if (text.isEmpty()) return false;

        boolean hasHa = hasHaConfigured(appCtx);
        final boolean aiReady = hasAiConfigured(appCtx);
        boolean hasWeather = hasWeatherConfigured(appCtx) || aiReady || isGatewayActive();
        final IntentRouter.Decision dec = IntentRouter.decide(text, hasHa, hasWeather);

        final Object fApp = appCtx;
        final Object fCtx = ctx != null ? ctx : lastCtx;
        final Object fLight = resolveLight(light, fCtx);

        // 在 mix 模式下，离线 local_asr 仅按 ~30 个固定命令模板做强迫对齐；
        // 问自由口语（如“马能骑吗”）时会在说话未结束前以 -28~-64 分误命中“暂停/调大音量/退下”，
        // 绝不能启动定时抢占云端 ASR，也不能放行给下游原厂 Handler。
        // 仅当置信度较高（score >= -20）且确为控制意图时暂存，仅在云端真正报错断网(onASRError)时兜底执行。
        if (mixLocal) {
            double score = extractLocalAsrScore(rawResult);
            if (dec.route != IntentRouter.Route.FALLBACK && score >= MIX_LOCAL_FALLBACK_MIN_SCORE) {
                pendingLocalAction = new Runnable() {
                    @Override
                    public void run() {
                        if (factoryUtteranceHandled) return;
                        pendingLocalAction = null;
                        dispatchInterceptedFactory(fCtx, fLight, fApp, text, dec, aiReady);
                    }
                };
                L.i("[asr] mix 离线候选暂存为断网兜底 (score=" + score + "): text=[" + text + "] route=" + dec.route);
            } else {
                L.i("[asr] 忽略低置信/非指令 mix 离线候选 (score=" + score + "): text=[" + text + "] route=" + dec.route);
            }
            return true;
        }

        boolean gwNluReady = isGatewayNluMode();
        if (dec.route == IntentRouter.Route.FALLBACK
                && (!isFinalChannel || (!aiReady && !gwNluReady))) {
            if (isFinalChannel) {
                L.i("[asr] 未命中意图且未配置大模型，放行原厂处理: [" + text + "]");
            }
            return false;
        }

        dispatchInterceptedFactory(fCtx, fLight, fApp, text, dec, aiReady);
        return true;
    }

    private static synchronized void dispatchInterceptedFactory(
            final Object ctx, final Object light, final Object appCtx,
            final String text, final IntentRouter.Decision dec, final boolean aiReady) {
        if (factoryUtteranceHandled) return;
        factoryUtteranceHandled = true;
        cancelPendingLocalAsr();
        if (ctx != null) lastCtx = ctx;
        if (light != null) lastLight = light;
        cancelFactoryEngine(ctx);
        deleteLatestRecordingQuiet();

        final boolean gwNlu = isGatewayNluMode();
        final long factoryAsrMs = (asrRecordStopMs > 0L) ? Math.max(0L, monotonicMs() - asrRecordStopMs) : 0L;
        L.i("[asr] 原厂ASR拦截路由: text=[" + text + "] route=" + dec.route + " aiReady=" + aiReady + " gwNlu=" + gwNlu);
        EXEC.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    DialogLog.beginTurn(text, "unisound", true, factoryAsrMs);
                    if (gwNlu) {
                        handleRecognizedText(appCtx, ctx, light, text);
                    } else {
                        DialogLog.setRoute(dec.route != null ? dec.route.name() : "", "", 0L);
                        dispatchDecision(appCtx, ctx, light, text, dec, false, aiReady);
                    }
                } catch (Throwable t) {
                    L.e("[asr] 意图执行异常", t);
                    restoreWakeup(ctx, light);
                }
            }
        });
    }

    /** 原厂云知声报错/超时时，若用户配置了除 unisound 外的备选 ASR（如 sf_direct/gateway_sf/xf），用同轮录音走备选 ASR 链路 */
    static boolean onFactoryAsrErrorFallback(final Object ctx, final Object light, final Object appCtx) {
        ensurePrefsLoaded(appCtx);
        synchronized (VoiceGateway.class) {
            if (!gwEnabled || !isPrimaryUnisound() || !hasNonUnisoundAsr() || factoryUtteranceHandled) {
                return false;
            }
            factoryUtteranceHandled = true;
        }
        cancelPendingLocalAsr();
        final Object fCtx = ctx != null ? ctx : lastCtx;
        final Object fLight = resolveLight(light, fCtx);
        EXEC.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    processSessionWithStartIndex(appCtx, fCtx, fLight, 1);
                } catch (Throwable t) {
                    L.e("[asr] 备选ASR兜底异常", t);
                    restoreWakeup(fCtx, fLight);
                }
            }
        });
        return true;
    }

    private static void deleteLatestRecordingQuiet() {
        try {
            deleteLastRecording();
            File dir = new File(Environment.getExternalStorageDirectory(), "unisound/record/asr");
            File[] fs = dir.listFiles();
            if (fs == null || fs.length == 0) return;
            File latest = null;
            for (int i = 0; i < fs.length; i++) {
                File f = fs[i];
                if (!f.isFile() || !f.getName().endsWith(".pcm")) continue;
                if (latest == null || f.lastModified() > latest.lastModified()) latest = f;
            }
            if (latest != null) {
                try { latest.delete(); } catch (Throwable ignore) { }
            }
        } catch (Throwable ignore) { }
    }

    private static void cancelPendingLocalAsr() {
        pendingLocalAction = null;
    }

    static boolean hasPendingLocalAsr() {
        return pendingLocalAction != null;
    }

    static boolean flushPendingLocalAsr() {
        Runnable action = pendingLocalAction;
        if (action == null || factoryUtteranceHandled) return false;
        pendingLocalAction = null;
        action.run();
        return true;
    }

    static double extractLocalAsrScore(String rawResult) {
        if (rawResult == null) return -999.0;
        String s = rawResult.trim();
        if (!s.startsWith("{")) return -999.0;
        try {
            JSONObject root = new JSONObject(s);
            JSONArray localAsr = root.optJSONArray("local_asr");
            if (localAsr == null || localAsr.length() == 0) return -999.0;
            JSONObject first = localAsr.optJSONObject(0);
            if (first == null || !first.has("score")) return -999.0;
            return first.optDouble("score", -999.0);
        } catch (Throwable ignore) {
            return -999.0;
        }
    }

    static boolean isMixModeLocalResult(String rawResult) {
        if (rawResult == null) return false;
        String s = rawResult.trim();
        if (!s.startsWith("{")) return false;
        try {
            JSONObject root = new JSONObject(s);
            JSONArray localAsr = root.optJSONArray("local_asr");
            if (localAsr == null || localAsr.length() == 0) return false;
            JSONObject first = localAsr.optJSONObject(0);
            return first != null && "mix".equalsIgnoreCase(nz(first.optString("engine_mode", "")));
        } catch (Throwable ignore) {
            return false;
        }
    }

    static void captureFactoryWeatherNlu(String raw) {
        if (raw == null || !raw.contains("weatherDays")) return;
        lastFactoryWeatherJson = raw;
        lastFactoryWeatherAtMs = System.currentTimeMillis();
    }

    private static void cancelFactoryEngine(Object ctx) {
        if (ctx == null) return;
        try { Ref.call(ctx, "cancelEngine"); } catch (Throwable ignore) { }
        stopAsrSafe(ctx);
    }

    // ==================== 录音采集 + ASR + NLU + TTS ====================

    private static void processSessionWithStartIndex(Object appCtx, Object ctx, Object light, int startIdx) {
        processSessionWithStartIndex(appCtx, ctx, light, startIdx, null, null, null, "");
    }

    private static void processSessionWithStartIndex(
            Object appCtx, Object ctx, Object light, int startIdx,
            DoubaoClient.StreamingSession liveDoubao,
            XunfeiClient.StreamingSession liveXunfei,
            GatewayAsrStreamClient.StreamingSession liveGw,
            String liveGwUrl) {
        String streamedText = "";
        byte[] streamedMono = null;
        String liveDoubaoErr = "";
        boolean liveDoubaoTried = (startIdx == 0 && liveDoubao != null);
        boolean liveXunfeiTried = (startIdx == 0 && liveXunfei != null);
        boolean liveGwTried = (startIdx == 0 && liveGw != null);
        boolean liveGwNoSpeech = false;
        String liveEngine = "";
        boolean asrIsStream = false;
        long asrLatencyMs = 0L;
        if (liveDoubaoTried) {
            long wt0 = monotonicMs();
            DoubaoClient.StreamingResult sr = liveDoubao.awaitResult(4000L);
            if (!sr.text.isEmpty()) {
                streamedText = sr.text;
                liveEngine = "doubao";
                asrIsStream = true;
                asrLatencyMs = asrRecordStopMs > 0L ? Math.max(0L, monotonicMs() - asrRecordStopMs) : Math.max(0L, monotonicMs() - wt0);
            }
            if (sr.monoPcm != null && sr.monoPcm.length >= 3200) streamedMono = sr.monoPcm;
            if (!sr.error.isEmpty()) {
                liveDoubaoErr = sr.error;
                L.w("[doubao] 实时流式识别反馈: " + sr.error);
            }
        } else if (liveXunfeiTried) {
            long wt0 = monotonicMs();
            XunfeiClient.StreamingResult sr = liveXunfei.awaitResult(4000L);
            if (!sr.text.isEmpty()) {
                streamedText = sr.text;
                liveEngine = "xf";
                asrIsStream = true;
                asrLatencyMs = asrRecordStopMs > 0L ? Math.max(0L, monotonicMs() - asrRecordStopMs) : Math.max(0L, monotonicMs() - wt0);
            }
            if (sr.monoPcm != null && sr.monoPcm.length >= 3200) streamedMono = sr.monoPcm;
            if (!sr.error.isEmpty()) {
                L.w("[xf] 实时流式识别反馈: " + sr.error);
            }
        } else if (liveGwTried) {
            long wt0 = monotonicMs();
            GatewayAsrStreamClient.StreamingResult sr = liveGw.awaitResult(5500L);
            if ("ok".equals(sr.status) && !sr.text.isEmpty()) {
                streamedText = sr.text;
                liveEngine = sr.engine.isEmpty() ? "gw" : ("gw:" + sr.engine);
                asrIsStream = true;
                long waitMs = asrRecordStopMs > 0L ? Math.max(0L, monotonicMs() - asrRecordStopMs) : Math.max(0L, monotonicMs() - wt0);
                asrLatencyMs = sr.elapsedMs > 0L ? sr.elapsedMs : waitMs;
                if (!liveGwUrl.isEmpty()) markGatewayHealthy(liveGwUrl);
            } else if ("no_speech".equals(sr.status)) {
                liveGwNoSpeech = true;
                if (!liveGwUrl.isEmpty()) markGatewayHealthy(liveGwUrl);
            } else if ("error".equals(sr.status) && !liveGwUrl.isEmpty() && !sr.error.isEmpty()) {
                markGatewayUnhealthy(liveGwUrl);
            }
            if (sr.monoPcm != null && sr.monoPcm.length >= 3200) streamedMono = sr.monoPcm;
            if (!sr.error.isEmpty()) {
                L.w("[gw-asr] 实时流式识别反馈: " + sr.error);
            }
        }

        boolean liveHit = !streamedText.isEmpty() && streamedMono != null;
        byte[] pcm = null;
        if (liveHit) {
            // 流式 ASR 已命中且已持有单声道 PCM，跳过整文件读盘与 WAV 打包，仅异步清理最新录音文件
            deleteLatestRecordingQuiet();
        } else {
            pcm = findLatestRecording();
            deleteLastRecording();
        }

        long durMs = (asrRecordStopMs > asrRecordStartMs && asrRecordStartMs > 0L)
                ? (asrRecordStopMs - asrRecordStartMs) : 0L;
        byte[] mono;
        if (streamedMono != null) {
            mono = streamedMono;
        } else {
            if (pcm == null || pcm.length < MIN_PCM_BYTES || pcm.length > MAX_PCM_BYTES) {
                L.i("[gw] 录音为空或过短 (" + (pcm == null ? -1 : pcm.length) + "B)");
                restoreWakeup(ctx, light);
                return;
            }
            mono = normalizeMonoPcm(pcm, durMs);
        }
        if (mono.length == 0) {
            L.i("[gw] 归一化单声道音频为空");
            restoreWakeup(ctx, light);
            return;
        }
        int chEst = (pcm != null && mono.length > 0) ? Math.max(1, Math.round((float) pcm.length / (float) mono.length)) : 1;
        int rms = calcPcmRms(mono);
        int maxWinRms = calcMaxWindowRms(mono, SILENT_WINDOW_SAMPLES);
        int peak = calcPeakAbs(mono);
        String chInfo = (streamedMono != null || pcm == null || chEst <= 1) ? "" : (" " + lastChannelStats);
        L.i("[asr] 采集音频 dur=" + durMs + "ms raw=" + (pcm == null ? 0 : pcm.length) + "B ch=" + chEst
                + " mono=" + mono.length + "B rms=" + rms + " winRms=" + maxWinRms + " peak=" + peak
                + chInfo + (streamedMono != null ? " (live)" : ""));

        String[] statusOut = new String[]{""};
        String[] asrEngineOut = new String[]{liveEngine};
        long[] asrMsOut = new long[]{asrLatencyMs};
        String text = streamedText;
        if (text.isEmpty()) {
            if (liveGwNoSpeech) {
                L.i("[gw-asr] 网关流式识别明确返回无人说话");
                statusOut[0] = "no_speech";
            } else if (startIdx == 0 && isSilentPcm(rms, maxWinRms, peak)) {
                // 仅剪枝真正死静/底噪文件，避免误杀 R1 低增益轻声语音（实测 peak=64/winRms=15 云端仍可 0.99 识别）
                L.i("[asr] 纯静音能量剪枝 rms=" + rms + "(<" + SILENT_RMS_THRESHOLD
                        + ") winRms=" + maxWinRms + "(<" + SILENT_WINDOW_RMS_THRESHOLD
                        + ") peak=" + peak + "(<" + SILENT_PEAK_THRESHOLD + ")");
                statusOut[0] = "no_speech";
            } else {
                byte[] wav = wavBytes(mono, SAMPLE_RATE);
                text = transcribeByAsrChain(appCtx, wav, mono, startIdx, statusOut,
                        asrEngineOut, asrMsOut,
                        liveDoubaoTried, liveDoubaoErr, liveXunfeiTried);
            }
        } else {
            L.i("[asr] " + liveEngine + " 流式实时识别命中 (" + asrLatencyMs + "ms)");
        }
        boolean noSpeech = "no_speech".equals(statusOut[0]);
        if (!noSpeech && isLowEnergyNoiseHallucination(text, rms)) {
            L.i("[asr] 过滤低能量底噪幻觉识别: [" + text + "] rms=" + rms);
            noSpeech = true;
            text = "";
        }

        if (noSpeech || text.isEmpty()) {
            L.w("[asr] 未识别到有效语音 status=" + statusOut[0] + " rms=" + rms + " mono=" + mono.length + "B");
            if (!inFollowUpTurn && appCtx != null) {
                DialogLog.clearCurrent();
                playTtsSync(appCtx, "我没听清，请再说一遍");
            }
            chatLeft = 0;
            restoreWakeup(ctx, light);
            return;
        }

        L.i("[gw] ASR 识别: [" + text + "] engine=" + asrEngineOut[0] + " stream=" + asrIsStream + " ms=" + asrMsOut[0]);
        DialogLog.beginTurn(text, asrEngineOut[0], asrIsStream, asrMsOut[0]);
        handleRecognizedText(appCtx, ctx, light, text);
    }

    private static String transcribeByAsrChain(
            Object appCtx, byte[] wav, byte[] monoPcm, int startIdx, String[] statusOut,
            String[] engineOut, long[] msOut,
            boolean liveDoubaoPrimaryTried, String liveDoubaoPrimaryErr, boolean liveXunfeiPrimaryTried) {
        List<String> chain = effectiveAsrChain();
        boolean sawNoSpeech = false;
        for (int i = Math.max(0, startIdx); i < chain.size(); i++) {
            String p = chain.get(i);
            if ("unisound".equals(p)) continue; // 实时流式识音不可对事后 WAV 运行
            if ("gw".equals(p)) {
                boolean[] gwNoSpeech = new boolean[]{false};
                long t0 = monotonicMs();
                String t = transcribeViaGatewayChain(appCtx, wav, gwNoSpeech, engineOut);
                if (!t.isEmpty()) {
                    if (msOut != null && msOut.length > 0) msOut[0] = Math.max(1L, monotonicMs() - t0);
                    return t;
                }
                if (gwNoSpeech[0]) {
                    sawNoSpeech = true;
                    break; // 网关明确判定无人说话，剪枝退出避免后续主备级联空转
                }
            } else if ("doubao".equals(p)) {
                List<String[]> creds = splitDoubaoCredentials(doubaoAppId, doubaoToken);
                List<String> resources = splitMulti(doubaoAsrResource);
                if (resources.isEmpty()) resources = Collections.singletonList(DoubaoClient.DEFAULT_ASR_RESOURCE);
                for (int ci = 0; ci < creds.size(); ci++) {
                    String[] c = creds.get(ci);
                    for (int ri = 0; ri < resources.size(); ri++) {
                        String res = resources.get(ri);
                        if (liveDoubaoPrimaryTried && i == 0 && ci == 0 && ri == 0) {
                            // 主流式已试过 (cred[0], res[0])：仅在 2.0 资源鉴权受限时补试 1.0，其余直接跳过试备选资源/凭证
                            if (DoubaoClient.DEFAULT_ASR_RESOURCE.equals(res)
                                    && !resources.contains(DoubaoClient.FALLBACK_ASR_RESOURCE)
                                    && DoubaoClient.shouldFallbackAsrResource(liveDoubaoPrimaryErr)) {
                                res = DoubaoClient.FALLBACK_ASR_RESOURCE;
                            } else {
                                continue;
                            }
                        }
                        try {
                            long t0 = monotonicMs();
                            String t = DoubaoClient.transcribe(monoPcm, c[0], c[1], res);
                            if (!t.isEmpty()) {
                                if (engineOut != null && engineOut.length > 0) engineOut[0] = "doubao";
                                if (msOut != null && msOut.length > 0) msOut[0] = Math.max(1L, monotonicMs() - t0);
                                L.i("[asr] doubao 识别成功 credIdx=" + ci + " res=" + res);
                                return t;
                            }
                            sawNoSpeech = true;
                            if (statusOut != null && statusOut.length > 0) statusOut[0] = "no_speech";
                            return "";
                        } catch (Throwable t) {
                            L.w("[asr] doubao 识别失败 credIdx=" + ci + " res=" + res + ": " + t.getMessage());
                        }
                    }
                }
            } else if ("sf_direct".equals(p)) {
                List<String> keys = splitMulti(sfKey);
                List<String> models = splitMulti(asrModel);
                if (models.isEmpty()) models = Collections.singletonList("FunAudioLLM/SenseVoiceSmall");
                for (int ki = 0; ki < keys.size(); ki++) {
                    for (int mi = 0; mi < models.size(); mi++) {
                        try {
                            long t0 = monotonicMs();
                            String mName = models.get(mi);
                            String t = transcribeSiliconFlowWith(wav, keys.get(ki), mName);
                            if (!t.isEmpty()) {
                                if (engineOut != null && engineOut.length > 0) engineOut[0] = "sf:" + mName;
                                if (msOut != null && msOut.length > 0) msOut[0] = Math.max(1L, monotonicMs() - t0);
                                L.i("[asr] sf_direct 成功 model=" + mName + " keyIdx=" + ki);
                                return t;
                            }
                            sawNoSpeech = true;
                            if (statusOut != null && statusOut.length > 0) statusOut[0] = "no_speech";
                            return "";
                        } catch (Throwable t) {
                            L.w("[asr] sf_direct 失败 keyIdx=" + ki + " model=" + models.get(mi) + ": " + t.getMessage());
                        }
                    }
                }
            } else if ("xf".equals(p)) {
                List<String[]> creds = splitXunfeiCredentials(xfAppId, xfApiKey, xfApiSecret);
                for (int ci = 0; ci < creds.size(); ci++) {
                    if (liveXunfeiPrimaryTried && i == 0 && ci == 0) continue;
                    String[] c = creds.get(ci);
                    try {
                        long t0 = monotonicMs();
                        String t = XunfeiClient.transcribeIat(wav, c[0], c[1], c[2], 12000);
                        if (!t.isEmpty()) {
                            if (engineOut != null && engineOut.length > 0) engineOut[0] = "xf";
                            if (msOut != null && msOut.length > 0) msOut[0] = Math.max(1L, monotonicMs() - t0);
                            L.i("[asr] 讯飞直连识别成功 credIdx=" + ci);
                            return t;
                        }
                        sawNoSpeech = true;
                        if (statusOut != null && statusOut.length > 0) statusOut[0] = "no_speech";
                        return "";
                    } catch (Throwable t) {
                        L.w("[asr] 讯飞直连识别失败 credIdx=" + ci + ": " + t.getMessage());
                    }
                }
            }
        }
        if (sawNoSpeech && statusOut != null && statusOut.length > 0) statusOut[0] = "no_speech";
        return "";
    }

    private static void handleRecognizedText(Object appCtx, Object ctx, Object light, String text) {
        boolean allowAiFallback = hasAiConfigured(appCtx);
        boolean hasHa = hasHaConfigured(appCtx);
        boolean useGatewayNlu = isGatewayNluMode();
        if (useGatewayNlu) {
            L.i("[gw] 决策路径=gateway，交由 Docker 网关 /nlu 全量处理 text=[" + text + "]");
            if (handleGatewayNlu(appCtx, ctx, light, text)) {
                return;
            }
            L.w("[gw] Docker 网关 /nlu 未处理或不可达，优雅回退至端侧本地 NLU + 直连 AI");
        }
        boolean hasWeather = hasWeatherConfigured(appCtx) || allowAiFallback || isGatewayActive();
        long nluT0 = monotonicMs();
        IntentRouter.Decision dec = IntentRouter.decide(text, hasHa, hasWeather);
        long localNluMs = Math.max(1L, monotonicMs() - nluT0);
        if (dec.route != IntentRouter.Route.FALLBACK) {
            DialogLog.setRoute(dec.route.name(), "", localNluMs);
        }
        L.i("[gw] 意图决策: route=" + dec.route + " action=" + dec.action + " query=" + dec.query
                + " gwNlu=" + useGatewayNlu + " nluMs=" + localNluMs);

        if (!dispatchDecision(appCtx, ctx, light, text, dec, false, allowAiFallback)) {
            if (dec.route == IntentRouter.Route.HOME_ASSISTANT && hasHa
                    && handleDirectHomeAssistant(appCtx, ctx, light, text)) {
                return;
            }
        } else {
            return;
        }

        if (allowAiFallback) {
            handleDirectAiChat(appCtx, ctx, light, text);
            return;
        }
        playTtsSync(appCtx, useGatewayNlu
                ? "网关不可达且本机未配置大模型，请检查网关地址或开启本地直连大模型"
                : "请先在管理面板大模型设置填写 API 地址和密钥");
        restoreWakeup(ctx, light);
    }

    static IntentRouter.Decision decisionFromGatewayJson(JSONObject obj, String fallbackText) {
        if (obj == null) return null;
        String type = nz(obj.optString("type", "")).toLowerCase(Locale.ROOT);
        String routeStr = nz(obj.optString("route", "")).toUpperCase(Locale.ROOT);
        if ("none".equals(type) || (type.isEmpty() && routeStr.isEmpty())) return null;

        String action = nz(obj.optString("action", ""));
        String query = nz(obj.optString("query", ""));
        String reply = nz(obj.optString("text", ""));
        JSONObject args = obj.optJSONObject("args");
        if (args == null) args = new JSONObject();
        boolean cont = obj.optBoolean("continue_chat", false);

        if ("action".equals(type) && "remind".equals(action) && (routeStr.isEmpty() || "LOCAL_ACTION".equals(routeStr))) {
            routeStr = "ALARM_ADD";
            action = "add";
        }
        IntentRouter.Route route = null;
        if (!routeStr.isEmpty()) {
            try { route = IntentRouter.Route.valueOf(routeStr); } catch (Throwable ignore) { }
        }
        if (route == null) {
            if ("hub_op".equals(type)) route = IntentRouter.Route.HUB_OP;
            else if ("light".equals(type)) route = IntentRouter.Route.LIGHT;
            else if ("sleep_timer".equals(type)) route = IntentRouter.Route.SLEEP_TIMER;
            else if ("alarm_add".equals(type)) route = IntentRouter.Route.ALARM_ADD;
            else if ("fav_current".equals(type)) route = IntentRouter.Route.FAV_CURRENT;
            else if ("book".equals(type)) route = IntentRouter.Route.BOOK;
            else if ("music".equals(type)) route = IntentRouter.Route.MUSIC;
            else if ("weather".equals(type)) route = IntentRouter.Route.WEATHER;
            else if ("home_assistant".equals(type)) route = IntentRouter.Route.HOME_ASSISTANT;
            else if ("xiaoai".equals(type)) route = IntentRouter.Route.XIAOAI;
            else if ("action".equals(type)) route = IntentRouter.Route.LOCAL_ACTION;
            else route = IntentRouter.Route.REPLY;
        }
        String finalQuery = (route == IntentRouter.Route.MUSIC) ? query : (query.isEmpty() ? nz(fallbackText) : query);
        return new IntentRouter.Decision(route, action, finalQuery, reply, args, cont);
    }

    private static boolean handleGatewayNlu(Object appCtx, Object ctx, Object light, String text) {
        List<String> urls = orderedGatewayUrls(gwUrl);
        if (urls.isEmpty()) return false;
        int gen = SPEECH_GEN.get();
        for (int i = 0; i < urls.size(); i++) {
            String base = urls.get(i);
            String proto = detectGatewayProtocol(base);
            if ("openai".equals(proto)) continue;
            // 仅在开启流式管道开关时优先走端到端流式 /nlu_stream + /tts_stream（网关 404/405 时自动回退阻塞 /nlu）
            if (gwTtsStream) {
                int streamRc = tryHandleGatewayNluStream(appCtx, ctx, light, base, text, gen);
                if (streamRc > 0) {
                    markGatewayHealthy(base);
                    return true;
                }
                if (streamRc == 0) {
                    markGatewayHealthy(base);
                    continue; // 明确判定未命中/可尝试下一网关
                }
                if (SPEECH_GEN.get() != gen) return true;
            }
            try {
                Map<String, String> hdr = new LinkedHashMap<String, String>();
                hdr.put("X-Client", "r1-speaker");
                hdr.put("X-Has-Ha", hasHaConfigured(appCtx) ? "1" : "0");
                hdr.put("X-Has-Weather", (hasWeatherConfigured(appCtx) || hasAiConfigured(appCtx) || isGatewayActive()) ? "1" : "0");
                if (!convId.isEmpty()) hdr.put("X-Conversation-Id", convId);
                String u = base + "/nlu?text=" + URLEncoder.encode(text, "UTF-8");
                long nluReqT0 = monotonicMs();
                byte[] raw = httpRequestBytes("POST", u, hdr, new byte[0], 22000);
                long nluReqMs = Math.max(1L, monotonicMs() - nluReqT0);
                markGatewayHealthy(base);
                JSONObject obj = new JSONObject(new String(raw, "UTF-8"));
                if (handleGatewayNluResultJson(appCtx, ctx, light, text, obj, nluReqMs)) return true;
            } catch (Throwable t) {
                if (isGatewayFailureThrowable(t)) markGatewayUnhealthy(base);
                L.w("[gw] Docker 网关 /nlu 调用失败 url=" + base + ": " + t.getMessage());
            }
        }
        return false;
    }

    /**
     * 调用网关 POST /nlu_stream（SSE）。
     * @return 1=已处理完成，0=结果为空/FALLBACK可试下一网关，-1=接口不支持或首句前出错需回退 /nlu
     */
    private static int tryHandleGatewayNluStream(
            final Object appCtx, Object ctx, Object light, final String base, String text, final int gen) {
        HttpURLConnection conn = null;
        BufferedReader br = null;
        Thread streamPlayer = null;
        final AtomicBoolean streamPlayDone = new AtomicBoolean(false);
        final AtomicBoolean streamPlayOk = new AtomicBoolean(false);
        final LinkedBlockingQueue<AudioChunkTask> fallbackQueue = new LinkedBlockingQueue<AudioChunkTask>();
        Thread fallbackConsumer = null;
        boolean startedOutput = false;
        StringBuilder fullReply = new StringBuilder();
        final long nluStartAt = monotonicMs();
        final java.util.concurrent.atomic.AtomicLong firstSentAt = new java.util.concurrent.atomic.AtomicLong(0L);
        final java.util.concurrent.atomic.AtomicLong ttsFirstReadyAt = new java.util.concurrent.atomic.AtomicLong(0L);
        try {
            String u = base + "/nlu_stream?text=" + URLEncoder.encode(text, "UTF-8");
            conn = (HttpURLConnection) new URL(u).openConnection();
            if (conn instanceof javax.net.ssl.HttpsURLConnection) {
                ((javax.net.ssl.HttpsURLConnection) conn).setSSLSocketFactory(WsClient.tls12Factory());
            }
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(25000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Accept", "text/event-stream");
            conn.setRequestProperty("X-Client", "r1-speaker");
            conn.setRequestProperty("X-Has-Ha", hasHaConfigured(appCtx) ? "1" : "0");
            conn.setRequestProperty("X-Has-Weather", (hasWeatherConfigured(appCtx) || hasAiConfigured(appCtx) || isGatewayActive()) ? "1" : "0");
            if (!convId.isEmpty()) conn.setRequestProperty("X-Conversation-Id", convId);
            ACTIVE_CONNS.add(conn);
            OutputStream os = conn.getOutputStream();
            os.close();
            int code = conn.getResponseCode();
            if (code == 404 || code == 405) return -1;
            if (code < 200 || code >= 300) return -1;
            InputStream is = conn.getInputStream();
            if (is == null) return -1;
            br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
            String curEvent = "";
            StringBuilder dataBuf = new StringBuilder();
            String line;
            boolean hasPipeTts = false;
            boolean anySentence = false;
            final List<String> localChain = effectiveTtsChain();

            while ((line = br.readLine()) != null) {
                if (SPEECH_GEN.get() != gen) break;
                if (line.isEmpty()) {
                    if (dataBuf.length() > 0) {
                        String payload = dataBuf.toString().trim();
                        dataBuf.setLength(0);
                        String ev = curEvent;
                        curEvent = "";
                        if (!payload.isEmpty()) {
                            JSONObject obj = new JSONObject(payload);
                            if ("result".equals(ev)) {
                                if (obj.optInt("stream_error", 0) == 1 && !startedOutput) return -1;
                                long nluResMs = Math.max(1L, monotonicMs() - nluStartAt);
                                return handleGatewayNluResultJson(appCtx, ctx, light, text, obj, nluResMs) ? 1 : 0;
                            } else if ("tts".equals(ev)) {
                                final String pipeId = nz(obj.optString("id", ""));
                                final String pipeEngine = nz(obj.optString("engine", ""));
                                if (!pipeId.isEmpty()) {
                                    hasPipeTts = true;
                                    startedOutput = true;
                                    final String streamUrl = base + "/tts_stream?id=" + URLEncoder.encode(pipeId, "UTF-8");
                                    final long ttsReqAt = monotonicMs();
                                    streamPlayer = new Thread(new Runnable() {
                                        @Override
                                        public void run() {
                                            final long[] prepMs = new long[]{0L};
                                            final AtomicBoolean startLogged = new AtomicBoolean(false);
                                            Runnable onFirstAudio = new Runnable() {
                                                @Override
                                                public void run() {
                                                    if (!startLogged.compareAndSet(false, true)) return;
                                                    long startAt = monotonicMs();
                                                    ttsFirstReadyAt.compareAndSet(0L, startAt);
                                                    long sentAt = firstSentAt.get();
                                                    // 仅统计“首句文本到达 → MediaPlayer 首声起播”耗时，不含整段播报时长
                                                    long effMs = sentAt > 0L
                                                            ? Math.max(1L, startAt - sentAt)
                                                            : (prepMs[0] > 0L ? prepMs[0] : Math.max(1L, startAt - ttsReqAt));
                                                    String engTag = pipeEngine.isEmpty() ? "gw" : ("gw:" + pipeEngine);
                                                    DialogLog.recordTts(engTag, true, effMs, 0, fullReply.toString());
                                                }
                                            };
                                            boolean ok = playStreamUrl(streamUrl, gen, prepMs, onFirstAudio);
                                            if (ok && startLogged.compareAndSet(false, true)) {
                                                onFirstAudio.run();
                                            }
                                            streamPlayOk.set(ok);
                                            streamPlayDone.set(true);
                                        }
                                    }, "gw-tts-stream");
                                    streamPlayer.setDaemon(true);
                                    streamPlayer.start();
                                }
                            } else if ("sentence".equals(ev)) {
                                String s = nz(obj.optString("text", ""));
                                if (!s.isEmpty()) {
                                    anySentence = true;
                                    startedOutput = true;
                                    fullReply.append(s);
                                    long nowS = monotonicMs();
                                    long llmFirstMs = firstSentAt.compareAndSet(0L, nowS)
                                            ? Math.max(1L, nowS - nluStartAt) : 0L;
                                    DialogLog.setRoute("GW_AI", "", llmFirstMs);
                                    DialogLog.appendReplyText(s);
                                    if (!hasPipeTts) {
                                        if (fallbackConsumer == null) {
                                            fallbackConsumer = startFallbackAudioConsumer(appCtx, fallbackQueue, gen);
                                        }
                                        enqueueSpeechChunk(fallbackQueue, appCtx, s, gen);
                                    }
                                }
                            } else if ("done".equals(ev)) {
                                String nextConv = nz(obj.optString("conversation_id", ""));
                                if (!nextConv.isEmpty()) convId = nextConv;
                                break;
                            }
                        }
                    }
                    continue;
                }
                if (line.startsWith("event:")) {
                    curEvent = line.substring(6).trim();
                } else if (line.startsWith("data:")) {
                    if (dataBuf.length() > 0) dataBuf.append('\n');
                    dataBuf.append(line.substring(5).trim());
                }
            }
            if (!anySentence && !startedOutput) {
                return SPEECH_GEN.get() != gen ? 1 : -1;
            }
            if (fallbackConsumer != null) {
                fallbackQueue.offer(new AudioChunkTask(true, "", null, null, false));
                try { fallbackConsumer.join(35000L); } catch (InterruptedException ignore) { }
            }
            if (streamPlayer != null) {
                long waitEnd = System.currentTimeMillis() + 60000L;
                while (!streamPlayDone.get() && SPEECH_GEN.get() == gen && System.currentTimeMillis() < waitEnd) {
                    sleep(80);
                }
                if (SPEECH_GEN.get() == gen && !streamPlayOk.get() && fullReply.length() > 0) {
                    // 若 MediaPlayer 直连流式失败，兜底本地/主链播报文本
                    playTtsChain(appCtx, fullReply.toString(), localChain, 0, gen);
                }
            }
            if (SPEECH_GEN.get() == gen) {
                lastChatAtMs = monotonicMs();
                if (chatLeft > 0 && !musicPausedByWakeup) {
                    chatLeft--;
                    reenterChat(ctx, light);
                } else {
                    restoreWakeup(ctx, light);
                }
            }
            return 1;
        } catch (Throwable t) {
            if (startedOutput) {
                L.w("[gw] /nlu_stream 播放中异常 url=" + base + ": " + t.getMessage());
                if (fallbackConsumer != null) {
                    fallbackQueue.offer(new AudioChunkTask(true, "", null, null, false));
                    try { fallbackConsumer.join(5000L); } catch (InterruptedException ignore) { }
                }
                if (SPEECH_GEN.get() == gen) restoreWakeup(ctx, light);
                return 1;
            }
            L.w("[gw] /nlu_stream 不可用，回退 /nlu url=" + base + ": " + t.getMessage());
            return -1;
        } finally {
            if (br != null) try { br.close(); } catch (Throwable ignore) { }
            if (conn != null) {
                ACTIVE_CONNS.remove(conn);
                try { conn.disconnect(); } catch (Throwable ignore) { }
            }
        }
    }

    private static Thread startFallbackAudioConsumer(
            final Object appCtx, final java.util.concurrent.BlockingQueue<AudioChunkTask> queue, final int gen) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (SPEECH_GEN.get() == gen) {
                    AudioChunkTask task;
                    try {
                        task = queue.poll(35, TimeUnit.SECONDS);
                    } catch (InterruptedException ie) {
                        break;
                    }
                    if (task == null || task.isEnd || SPEECH_GEN.get() != gen) break;
                    byte[] mp3 = null;
                    if (task.futureMp3 != null) {
                        try { mp3 = task.futureMp3.get(25, TimeUnit.SECONDS); } catch (Throwable ignore) { }
                    }
                    if (SPEECH_GEN.get() != gen) break;
                    if (mp3 != null && mp3.length >= 64) {
                        playMp3Bytes(appCtx, mp3, "gw_nlu_stream.mp3", gen);
                    } else {
                        int fbIdx = streamingFallbackStartIndex(task.ttsChain, task.onlinePreSynthAttempted);
                        playTtsChain(appCtx, task.text, task.ttsChain, fbIdx, gen);
                    }
                }
            }
        }, "gw-nlu-audio");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static boolean playStreamUrl(String url, int expectedGen) {
        return playStreamUrl(url, expectedGen, null, null);
    }

    private static boolean playStreamUrl(String url, int expectedGen, long[] outPrepareMs) {
        return playStreamUrl(url, expectedGen, outPrepareMs, null);
    }

    private static boolean playStreamUrl(String url, int expectedGen, long[] outPrepareMs, Runnable onStart) {
        if (url == null || url.isEmpty() || SPEECH_GEN.get() != expectedGen) return false;
        MediaPlayer mp = new MediaPlayer();
        final AtomicBoolean done = new AtomicBoolean(false);
        final AtomicBoolean failed = new AtomicBoolean(false);
        long t0 = monotonicMs();
        try {
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            MpWaitHelper.attach(mp, done, failed, MP3_WAIT_LOCK);
            mp.setDataSource(url);
            mp.prepare();
            if (outPrepareMs != null && outPrepareMs.length > 0) {
                outPrepareMs[0] = Math.max(1L, monotonicMs() - t0);
            }
            if (SPEECH_GEN.get() != expectedGen) return false;
            mp.start();
            if (onStart != null) {
                try { onStart.run(); } catch (Throwable ignore) { }
            }
            long endAt = System.currentTimeMillis() + 90000L;
            synchronized (MP3_WAIT_LOCK) {
                while (!done.get() && SPEECH_GEN.get() == expectedGen && System.currentTimeMillis() < endAt) {
                    MP3_WAIT_LOCK.wait(150L);
                }
            }
            return !failed.get() && SPEECH_GEN.get() == expectedGen;
        } catch (Throwable t) {
            L.w("[gw] 流式 TTS URL 播放失败: " + t.getMessage());
            return false;
        } finally {
            try { mp.stop(); } catch (Throwable ignore) { }
            try { mp.release(); } catch (Throwable ignore) { }
        }
    }

    private static boolean handleGatewayNluResultJson(
            Object appCtx, Object ctx, Object light, String text, JSONObject obj) {
        return handleGatewayNluResultJson(appCtx, ctx, light, text, obj, 0L);
    }

    private static boolean handleGatewayNluResultJson(
            Object appCtx, Object ctx, Object light, String text, JSONObject obj, long nluMs) {
        String nextConv = nz(obj.optString("conversation_id", ""));
        if (!nextConv.isEmpty()) convId = nextConv;

        IntentRouter.Decision dec = decisionFromGatewayJson(obj, text);
        if (dec == null || dec.route == IntentRouter.Route.FALLBACK) return false;
        DialogLog.setRoute("GW:" + dec.route.name(), "", nluMs);

        if (dec.route == IntentRouter.Route.WEATHER) {
            if (handleQWeather(appCtx, ctx, light, dec)) return true;
            playTtsSync(appCtx, "暂时无法获取实时天气，请检查网络连接");
            restoreWakeup(ctx, light);
            return true;
        }
        if (dec.route == IntentRouter.Route.HOME_ASSISTANT) {
            if (hasHaConfigured(appCtx) && handleDirectHomeAssistant(appCtx, ctx, light, text)) {
                return true;
            }
            if (!dec.reply.isEmpty()) {
                playTtsSync(appCtx, dec.reply);
                restoreWakeup(ctx, light);
                return true;
            }
            playTtsSync(appCtx, "智能家居指令执行失败，请检查 Home Assistant 配置");
            restoreWakeup(ctx, light);
            return true;
        }
        if (dec.route == IntentRouter.Route.REPLY) {
            String reply = nz(dec.reply);
            if (reply.isEmpty()) return false;
            IntentRouter.LlmCommandResult lcr = IntentRouter.parseLlmCommand(reply);
            if (lcr.command != null && IntentRouter.allowsLlmDeviceCommand(text)) {
                executeDecision(appCtx, ctx, light, lcr.command);
                return true;
            }
            playTtsSync(appCtx, lcr.cleanReply.isEmpty() ? reply : lcr.cleanReply);
            lastChatAtMs = monotonicMs();
            if (dec.continueChat && chatLeft > 0 && !musicPausedByWakeup) {
                chatLeft--;
                reenterChat(ctx, light);
            } else {
                restoreWakeup(ctx, light);
            }
            return true;
        }
        executeDecision(appCtx, ctx, light, dec);
        return true;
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
                JSONObject dd = dr.optJSONObject("data");
                JSONObject trk = dd == null ? null : dd.optJSONObject("track");
                DialogLog.setTrack(trk, q, "music.demand");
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
                    DialogLog.setTrack(urls.optJSONObject(0), q, "music.demand");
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
                DialogLog.setTrack(urls.optJSONObject(0), q, "music.demand");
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
                DialogLog.setTrack(urls.optJSONObject(0), q, "music.demand");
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
        String q = text == null ? "" : text.trim();
        q = q.replaceAll("^(请|帮我|给我|我想听|想听|请播|播放|播一下|播|放一下|放|听一下|听|来一本|来一集|来一个|来一段|来个|查一下|搜一下|找一下|查|搜|找|有声书|喜马拉雅|的|小说)+", "").trim();
        q = q.replaceAll("[。！？!?，,；;]+$", "").trim();
        if (q.isEmpty()) q = text;
        try {
            JSONObject args = new JSONObject();
            args.put("q", q);
            JSONObject r = callHubOp("book.play", args);
            if (r != null && r.optBoolean("ok", false)) {
                JSONObject d = r.optJSONObject("data");
                DialogLog.setTrack(d != null && d.optJSONObject("track") != null ? d.optJSONObject("track") : d, q, "book.play");
                return true;
            }
            return false;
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
        int gen = SPEECH_GEN.get();
        if (!gwEnabled || isXiaoaiActive()) {
            return playLocalTtsWithWait(text);
        }
        return playTtsChain(ctx, text, effectiveTtsChain(), 0, gen);
    }

    static boolean playTtsChain(Object ctx, String text, List<String> chain, int startIdx, int gen) {
        if (text == null || text.isEmpty()) return false;
        if (chain != null) {
            for (int i = Math.max(0, startIdx); i < chain.size(); i++) {
                if (SPEECH_GEN.get() != gen) return false;
                String eng = chain.get(i);
                if ("local".equals(eng)) {
                    if (playLocalTtsWithWait(text)) return true;
                } else if ("gw".equals(eng) || "doubao".equals(eng) || "edge".equals(eng) || "xf".equals(eng)) {
                    JSONObject q = J.obj();
                    J.put(q, "engine", eng);
                    J.put(q, "text", text);
                    if (previewTtsWithGen(ctx, q, gen).optBoolean("ok", false)) return true;
                }
            }
        }
        return SPEECH_GEN.get() == gen && playLocalTtsWithWait(text);
    }

    static int streamingFallbackStartIndex(List<String> chain, boolean onlinePreSynthAttempted) {
        if (chain == null || chain.isEmpty()) return 0;
        if (!onlinePreSynthAttempted) return 0;
        int localIdx = chain.indexOf("local");
        return localIdx >= 0 ? localIdx : chain.size();
    }

    static void markLocalTtsPassThroughForTest(String text) {
        synchronized (LOCAL_TTS_LOCK) {
            localTtsPassThroughText = text == null ? "" : text;
            localTtsPassThroughUntilMs = System.currentTimeMillis() + 5000L;
        }
    }

    static long lastRecordedDurationMs() {
        return (asrRecordStopMs > asrRecordStartMs && asrRecordStartMs > 0L)
                ? (asrRecordStopMs - asrRecordStartMs) : 0L;
    }

    static boolean consumeLocalTtsPassThrough(String text) {
        if (text == null) return false;
        synchronized (LOCAL_TTS_LOCK) {
            if (System.currentTimeMillis() <= localTtsPassThroughUntilMs
                    && text.equals(localTtsPassThroughText)) {
                localTtsPassThroughText = "";
                localTtsPassThroughUntilMs = 0L;
                return true;
            }
            return false;
        }
    }

    static boolean shouldTakeOverStockPlayTts(Object appCtx) {
        if (appCtx == null) return false;
        ensurePrefsLoaded(appCtx);
        if (!gwEnabled || isXiaoaiActive()) return false;
        List<String> chain = effectiveTtsChain();
        return !chain.isEmpty() && !"local".equals(chain.get(0));
    }

    static boolean isUpdateWakeupWordFeedback(String text) {
        if (text == null) return false;
        return text.contains("唤醒词修改成功") || text.contains("唤醒词修改失败");
    }

    static boolean takeOverStockPlayTts(final Object ctx, final Object light, final Object appCtx, final String text) {
        if (text == null || text.trim().isEmpty()) return false;
        if (!shouldTakeOverStockPlayTts(appCtx)) return false;
        // 自建 TTS 接管后不会触发原厂 onTTSEventPlayingEnd，必须同步清掉 UPDATE_WAKEUPWORD，
        // 否则之后每次 setWakeupWord（如 PlaybackWakeupSync）都会反复播报「唤醒词修改成功」。
        if (isUpdateWakeupWordFeedback(text)) {
            EngineBridge eb = DevCfg.engineBridge();
            if (eb != null) eb.clearUpdateWakeupWordAttr();
        }
        L.i("[tts] 自建在线 TTS 接管原厂播报: " + text);
        EXEC.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    playTtsSync(appCtx, text);
                } catch (Throwable t) {
                    L.w("[tts] 接管原厂播报异常: " + t.getMessage());
                } finally {
                    turnOffLoadingLampIfActive(ctx, light);
                    if (!SESSION_BUSY.get() && sessionStartMs == 0L && ctx != null) {
                        postMain(new Runnable() {
                            @Override
                            public void run() {
                                EngineBridge eb = DevCfg.engineBridge();
                                if (eb == null || !eb.isWakeup()) {
                                    enterWakeupSafe(ctx);
                                }
                            }
                        }, 0L);
                    }
                }
            }
        });
        return true;
    }

    static boolean isLowEnergyNoiseHallucination(String text, int rms) {
        if (text == null) return true;
        String norm = text.trim().replaceAll("^[\\s，。！？,.!?~…]+|[\\s，。！？,.!?~…]+$", "").toLowerCase(Locale.ROOT);
        if (norm.isEmpty()) return true;
        if (rms >= 0 && rms <= 55) {
            if (norm.length() == 1 && norm.charAt(0) < 128) return true;
            if (norm.matches("^(?:y|yeah|yes|uh|um|oh|ah|eh|hm+|mm+|ok|bye|you|thanks|thank you|嗯|啊|哦|呃|唉|哈)$")) {
                return true;
            }
        }
        return false;
    }

    static long calcLocalTtsWaitMs(String text) {
        int len = text == null ? 0 : text.length();
        long est = Math.max(25000L, len * 450L + 6000L);
        return Math.min(180000L, est);
    }

    static long calcMp3PlaybackTimeoutMs(int durationMs, int audioBytes) {
        if (durationMs > 0) {
            return Math.min(180000L, Math.max(20000L, durationMs + 8000L));
        }
        long estByBytes = (Math.max(0, audioBytes) / 2L) + 12000L;
        return Math.min(180000L, Math.max(25000L, estByBytes));
    }

    static boolean playLocalTtsWithWait(String text) {
        EngineBridge eb = DevCfg.engineBridge();
        if (eb == null || text == null || text.isEmpty()) return false;
        int startSeq = LOCAL_TTS_DONE_SEQ.get();
        int gen = SPEECH_GEN.get();
        synchronized (LOCAL_TTS_LOCK) {
            localTtsPassThroughText = text;
            localTtsPassThroughUntilMs = System.currentTimeMillis() + 5000L;
        }
        boolean ok = eb.speakLocalTts(text);
        if (!ok) {
            synchronized (LOCAL_TTS_LOCK) {
                if (text.equals(localTtsPassThroughText)) {
                    localTtsPassThroughText = "";
                    localTtsPassThroughUntilMs = 0L;
                }
            }
            return false;
        }
        long startAt = System.currentTimeMillis();
        long deadline = startAt + calcLocalTtsWaitMs(text);
        synchronized (LOCAL_TTS_WAIT_LOCK) {
            while (LOCAL_TTS_DONE_SEQ.get() == startSeq
                    && SPEECH_GEN.get() == gen
                    && System.currentTimeMillis() < deadline) {
                try {
                    LOCAL_TTS_WAIT_LOCK.wait(200L);
                } catch (InterruptedException ie) {
                    break;
                }
                // 兜底：若 ROM 未回调 PlayingEnd 事件，400ms 后允许用 isTTSPlaying() 收尾退出
                if ((System.currentTimeMillis() - startAt) >= 400L && !eb.isTTSPlaying()) {
                    break;
                }
            }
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
                playTtsSync(appCtx, "暂时无法获取实时天气，请检查网络连接或和风天气配置");
                restoreWakeup(ctx, light);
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
                dispatchLightDecision(appCtx, ctx, light, dec, true, true);
                return;
            case SLEEP_TIMER:
                runHubOp(appCtx, ctx, light, "sleep.timer.set", dec.args,
                        dec.reply.isEmpty() ? "睡眠定时已设置" : dec.reply,
                        "睡眠定时设置失败");
                return;
            case HUB_OP:
                if ("fav.play".equals(dec.action)
                        || "music.special.play".equals(dec.action)
                        || "music.play.artist".equals(dec.action)
                        || "music.random".equals(dec.action)
                        || "prog.play".equals(dec.action)
                        || "book.play".equals(dec.action)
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
                dispatchLightDecision(appCtx, ctx, light, dec, infoOp, false);
                ensureWakeupAfterWakeFree(ctx);
                PlaybackWakeupSync.triggerSoon(350L);
                return;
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

    private static void dispatchLightDecision(Object appCtx, Object ctx, Object light,
                                              IntentRouter.Decision dec, boolean speakOk, boolean doRestoreWakeup) {
        JSONObject args = dec.args;
        String okReply = dec.reply.isEmpty() ? "灯光已调整" : dec.reply;
        boolean prevNight = nightLightEnabled;
        boolean wantNightOn = false;
        boolean suppressLoadingFirst = false;
        if ("light.power".equals(dec.action) && args != null && !args.optBoolean("on", true) && nightLightEnabled) {
            try {
                JSONObject copy = new JSONObject(args.toString());
                copy.put("clearNight", true);
                args = copy;
                nightLightEnabled = false;
                if ("好的，已关闭氛围灯".equals(okReply)) {
                    okReply = "好的，已关闭灯光与夜灯";
                }
            } catch (Throwable ignore) { }
        } else if ("light.night.set".equals(dec.action) && args != null) {
            if (args.has("enabled")) {
                nightLightEnabled = args.optBoolean("enabled", nightLightEnabled);
            } else if (args.has("on")) {
                nightLightEnabled = args.optBoolean("on", nightLightEnabled);
            }
            wantNightOn = nightLightEnabled;
            suppressLoadingFirst = wantNightOn;
        } else if ("light.demo".equals(dec.action) || "light.effect".equals(dec.action)
                || ("light.power".equals(dec.action) && (args == null || args.optBoolean("on", true)))) {
            suppressLoadingFirst = true;
        }
        if (suppressLoadingFirst) {
            // LIGHT_ID_LOADING(203) 与底部氛围灯/夜灯共用 multi_leds0，必须在写灯色前先关闭 203；
            // liblight.so light_close(203) 会在内核提交约 200ms 渐灭动画，这里等足 280ms。
            boolean hadLoading = factoryLoadingLightOn;
            suppressAllWakeupAndLoadingLights(ctx, light);
            if (hadLoading) {
                try { Thread.sleep(280L); } catch (InterruptedException ignore) { }
            }
        }
        boolean ok = runHubOpWithResult(appCtx, ctx, light, dec.action, args, okReply,
                "氛围灯控制失败，请检查音箱服务", speakOk, doRestoreWakeup);
        if (!ok && ("light.night.set".equals(dec.action)
                || ("light.power".equals(dec.action) && args != null && args.optBoolean("clearNight", false)))) {
            nightLightEnabled = prevNight;
        }
    }

    private static void runHubOp(Object appCtx, Object ctx, Object light,
                                 String op, JSONObject args, String okReply, String failReply) {
        runHubOpWithResult(appCtx, ctx, light, op, args, okReply, failReply, true, true);
    }

    private static void runHubOp(Object appCtx, Object ctx, Object light,
                                 String op, JSONObject args, String okReply, String failReply,
                                 boolean speakOk, boolean doRestoreWakeup) {
        runHubOpWithResult(appCtx, ctx, light, op, args, okReply, failReply, speakOk, doRestoreWakeup);
    }

    private static boolean runHubOpWithResult(Object appCtx, Object ctx, Object light,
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
            if (isPlaybackTrackOp(op)) {
                JSONObject trk = data == null ? null : data.optJSONObject("track");
                if (trk == null && data != null) trk = data;
                String fbQ = args == null ? "" : args.optString("q", args.optString("keyword", args.optString("artist", args.optString("name", ""))));
                DialogLog.setTrack(trk, fbQ, op);
            }
            if (speakOk && !okReply.isEmpty()) playTtsSync(appCtx, okReply);
        } else {
            playTtsSync(appCtx, failReply);
        }
        if (doRestoreWakeup) {
            restoreWakeup(ctx, light);
        }
        return ok;
    }

    private static boolean isPlaybackTrackOp(String op) {
        return "music.demand".equals(op)
                || "music.play".equals(op)
                || "music.play.artist".equals(op)
                || "music.random".equals(op)
                || "music.special.play".equals(op)
                || "fav.play".equals(op)
                || "prog.play".equals(op)
                || "book.play".equals(op)
                || "radio.play".equals(op);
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
        String city = dec.args.optString("city", "").trim();
        int dayOffset = dec.args.optInt("dayOffset", 0);

        // 1. 已启用和风天气时，优先查用户配置的和风接口（失败不放弃，自动落到下面实时天气兜底）
        if (hasWeatherConfigured(appCtx)) {
            try {
                Class<?> wcCls = Class.forName(WebConfigBridge.CLS_WEB_CONFIG);
                Object wc = Ref.callStatic(wcCls, "load", appCtx);
                if (wc != null) {
                    String url = nzObj(Ref.call(wc, "getQweatherUrl"));
                    String tok = nzObj(Ref.call(wc, "getQweatherToken"));
                    String qwCity = city.isEmpty() ? nzObj(Ref.call(wc, "getQwCity")) : city;
                    Class<?> qwCls = Class.forName("com.phicomm.speaker.device.custom.weather.QWeather");
                    Object qw = qwCls.getConstructor(String.class, String.class, wcCls).newInstance(url, tok, wc);
                    if (Boolean.TRUE.equals(qwCls.getMethod("isAvailable").invoke(qw))) {
                        Object txt = qwCls.getMethod("fetchWeatherText", String.class, int.class)
                                .invoke(qw, qwCity, Integer.valueOf(dayOffset));
                        String reply = txt == null ? "" : nz(String.valueOf(txt));
                        if (!isQWeatherErrorReply(reply)) {
                            playTtsSync(appCtx, reply);
                            restoreWakeup(ctx, light);
                            return true;
                        }
                        L.w("[gw] 和风天气返回异常，自动降级实时天气: " + reply);
                    }
                }
            } catch (Throwable t) {
                L.w("[gw] 和风天气直查失败，尝试其他实时天气源: " + t.getMessage());
            }
        }

        // 2. 命中原厂云端刚刚下发的 FORECAST 实时天气（8 秒内且城市匹配），0 延迟直接播报
        if (System.currentTimeMillis() - lastFactoryWeatherAtMs <= 8000L && !lastFactoryWeatherJson.isEmpty()) {
            String fallbackCity = city;
            if (fallbackCity.isEmpty()) {
                JSONObject cfg = WebConfigBridge.read(appCtx).optJSONObject("values");
                if (cfg != null) fallbackCity = nz(cfg.optString("qw_city", ""));
            }
            String uscReply = formatUnisoundWeatherText(lastFactoryWeatherJson, dayOffset, fallbackCity);
            if (!uscReply.isEmpty()) {
                playTtsSync(appCtx, uscReply);
                restoreWakeup(ctx, light);
                return true;
            }
        }

        // 3. 回退 EchoHub weather.query（支持自定义和风 Host、Open-Meteo、wttr.in，经 TlsHttp 兼容 Android 5.1 TLS）
        try {
            JSONObject wArgs = new JSONObject();
            if (!city.isEmpty()) wArgs.put("city", city);
            wArgs.put("dayOffset", dayOffset);
            JSONObject wr = callHubOp("weather.query", wArgs, 10000);
            if (wr != null && wr.optBoolean("ok", false)) {
                JSONObject d = wr.optJSONObject("data");
                String spoken = d == null ? "" : nz(d.optString("spoken", ""));
                if (!spoken.isEmpty()) {
                    playTtsSync(appCtx, spoken);
                    restoreWakeup(ctx, light);
                    return true;
                }
            }
        } catch (Throwable t) {
            L.w("[gw] EchoHub weather.query 失败: " + t.getMessage());
        }
        return false;
    }

    static boolean isQWeatherErrorReply(String reply) {
        if (reply == null || reply.trim().isEmpty()) return true;
        String s = reply.trim();
        return s.contains("天气失败")
                || s.contains("和风天气服务未配置")
                || s.contains("和风天气 API 报错")
                || s.contains("解析天气数据失败")
                || s.contains("解析 API 响应失败")
                || s.startsWith("暂无 ")
                || s.contains("failed:");
    }

    static String formatUnisoundWeatherText(String rawJson, int dayOffset, String requestedCity) {
        if (rawJson == null || rawJson.trim().isEmpty()) return "";
        try {
            JSONObject root = new JSONObject(rawJson);
            JSONObject node = root;
            JSONArray netNlu = root.optJSONArray("net_nlu");
            if (netNlu != null && netNlu.length() > 0 && netNlu.optJSONObject(0) != null) {
                node = netNlu.optJSONObject(0);
            }
            if (!"FORECAST".equalsIgnoreCase(nz(node.optString("code", "")))) return "";
            JSONObject data = node.optJSONObject("data");
            JSONObject res = data == null ? null : data.optJSONObject("result");
            if (res == null) return "";
            String cityName = nz(res.optString("cityName", ""));
            if (!requestedCity.isEmpty() && !cityName.isEmpty()) {
                String reqClean = requestedCity.replaceAll("[市省县区]$", "");
                String gotClean = cityName.replaceAll("[市省县区]$", "");
                if (!reqClean.isEmpty() && !gotClean.contains(reqClean) && !reqClean.contains(gotClean)) {
                    return "";
                }
            }
            JSONArray days = res.optJSONArray("weatherDays");
            if (days == null || days.length() == 0) return "";
            int idx = dayOffset > 0 ? res.optInt("focusDateIndex", dayOffset) : 0;
            if (dayOffset > 0 && idx == 0 && days.length() > dayOffset) idx = dayOffset;
            if (idx < 0) idx = 0;
            if (idx >= days.length()) idx = days.length() - 1;
            JSONObject day = days.optJSONObject(idx);
            if (day == null) return "";

            String dayWord = dayOffset == 1 ? "明天" : (dayOffset == 2 ? "后天" : "今天");
            String weather = nz(day.optString("weather", ""));
            String wind = nz(day.optString("wind", ""));
            StringBuilder sb = new StringBuilder();
            sb.append(cityName.isEmpty() ? "当地" : cityName).append(dayWord).append("天气").append(weather);
            if (idx == 0 && day.has("currentTemperature")) {
                sb.append("，当前").append(day.opt("currentTemperature")).append("度");
            }
            if (day.has("highestTemperature") && day.has("lowestTemperature")) {
                sb.append("，最高").append(day.opt("highestTemperature")).append("度，最低")
                        .append(day.opt("lowestTemperature")).append("度");
            }
            if (!wind.isEmpty()) {
                sb.append("，").append(wind);
            }
            return sb.toString();
        } catch (Throwable ignore) {
            return "";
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

    private static final class AudioChunkTask {
        final boolean isEnd;
        final String text;
        final Future<byte[]> futureMp3;
        final List<String> ttsChain;
        final boolean onlinePreSynthAttempted;
        final boolean streamFirst;
        final String[] outEngine;
        final long[] outSynthMs;
        final long enqueuedAt;

        AudioChunkTask(boolean isEnd, String text, Future<byte[]> futureMp3,
                       List<String> ttsChain, boolean onlinePreSynthAttempted) {
            this(isEnd, text, futureMp3, ttsChain, onlinePreSynthAttempted, false, null, null);
        }

        AudioChunkTask(boolean isEnd, String text, Future<byte[]> futureMp3,
                       List<String> ttsChain, boolean onlinePreSynthAttempted,
                       boolean streamFirst, String[] outEngine, long[] outSynthMs) {
            this.isEnd = isEnd;
            this.text = text;
            this.futureMp3 = futureMp3;
            this.ttsChain = ttsChain;
            this.onlinePreSynthAttempted = onlinePreSynthAttempted;
            this.streamFirst = streamFirst;
            this.outEngine = outEngine;
            this.outSynthMs = outSynthMs;
            this.enqueuedAt = monotonicMs();
        }
    }

    /** 流式 LLM SSE 增量断句器：保护前导 [CMD:...] 标签，首句短分句极速抢播，后续按完整句末断句 */
    static final class SseSentenceSplitter {
        private final StringBuilder rawAll = new StringBuilder();
        private final StringBuilder pending = new StringBuilder();
        private boolean commandGateOpen = false;
        private int emittedCount = 0;

        String fullRawText() {
            return rawAll.toString();
        }

        int emittedCount() {
            return emittedCount;
        }

        void appendDelta(String delta, List<String> outChunks) {
            if (delta == null || delta.isEmpty()) return;
            rawAll.append(delta);
            pending.append(delta);
            if (!commandGateOpen) {
                String trimmed = rawAll.toString().trim();
                if (trimmed.isEmpty()) return;
                if (trimmed.startsWith("[") && trimmed.indexOf(']') < 0 && rawAll.length() < 192) {
                    return; // 等待 [CMD:...] 标签闭合，避免被误切分播报
                }
                commandGateOpen = true;
                stripCmdFromPending();
            } else if (delta.indexOf(']') >= 0 || pending.indexOf("[CMD:") >= 0) {
                stripCmdFromPending();
            }
            drainReadyChunks(outChunks);
        }

        void flushRemaining(List<String> outChunks) {
            commandGateOpen = true;
            stripCmdFromPending();
            String tail = cleanForSpeech(pending.toString());
            pending.setLength(0);
            if (isSpeakable(tail)) {
                outChunks.add(tail);
                emittedCount++;
            }
        }

        private void stripCmdFromPending() {
            if (pending.indexOf("[") < 0) return;
            String s = P_LLM_CMD_INLINE.matcher(pending.toString()).replaceAll("");
            pending.setLength(0);
            pending.append(s);
        }

        private void drainReadyChunks(List<String> outChunks) {
            while (true) {
                int splitAt = findSplitIndex(pending, emittedCount == 0);
                if (splitAt < 0) return;
                String rawPiece = pending.substring(0, splitAt + 1);
                pending.delete(0, splitAt + 1);
                String cleaned = cleanForSpeech(rawPiece);
                if (isSpeakable(cleaned)) {
                    outChunks.add(cleaned);
                    emittedCount++;
                }
            }
        }

        private static int findSplitIndex(CharSequence sb, boolean firstChunk) {
            int len = sb.length();
            for (int i = 0; i < len; i++) {
                char c = sb.charAt(i);
                if (c == '。' || c == '！' || c == '？' || c == '\n') {
                    if (hasSpeakablePrefix(sb, i)) return i;
                } else if (c == '.' || c == '!' || c == '?') {
                    if (c == '.' && isDecimalDot(sb, i)) continue;
                    if (hasSpeakablePrefix(sb, i)) return i;
                } else if (firstChunk && (c == '，' || c == '、' || c == '；' || c == '：' || c == ',' || c == ';' || c == ':')) {
                    if (i >= 4 && hasSpeakablePrefix(sb, i)) return i;
                } else if (!firstChunk && (c == '，' || c == '；' || c == ',' || c == ';') && i >= 56) {
                    if (hasSpeakablePrefix(sb, i)) return i;
                }
            }
            return -1;
        }

        private static boolean isDecimalDot(CharSequence sb, int idx) {
            char prev = idx > 0 ? sb.charAt(idx - 1) : 0;
            char next = (idx + 1 < sb.length()) ? sb.charAt(idx + 1) : 0;
            return prev >= '0' && prev <= '9' && next >= '0' && next <= '9';
        }

        private static boolean hasSpeakablePrefix(CharSequence sb, int endInclusive) {
            return isSpeakable(cleanForSpeech(sb.subSequence(0, endInclusive + 1).toString()));
        }

        private static String cleanForSpeech(String raw) {
            if (raw == null) return "";
            return P_LLM_CMD_INLINE.matcher(raw).replaceAll("")
                    .replaceAll("[*#`>\\[\\]]+", "")
                    .trim();
        }

        private static boolean isSpeakable(String s) {
            return s != null && !s.isEmpty() && P_SENTENCE_VALID.matcher(s).matches();
        }
    }

    static String extractSseDelta(String dataLine) {
        if (dataLine == null) return "";
        String t = dataLine.trim();
        if (t.isEmpty() || "[DONE]".equals(t)) return "";
        try {
            JSONObject jo = new JSONObject(t);
            JSONArray choices = jo.optJSONArray("choices");
            if (choices != null && choices.length() > 0) {
                JSONObject c0 = choices.optJSONObject(0);
                if (c0 != null) {
                    JSONObject delta = c0.optJSONObject("delta");
                    if (delta != null) {
                        String c = delta.optString("content", "");
                        return "null".equals(c) ? "" : c;
                    }
                    JSONObject msg = c0.optJSONObject("message");
                    if (msg != null) {
                        String c = msg.optString("content", "");
                        return "null".equals(c) ? "" : c;
                    }
                }
            }
        } catch (Throwable ignore) { }
        return "";
    }

    static String[] resolveAiBackupConfig(JSONObject cfg, String baseUrl, String apiKey, String model) {
        if (cfg == null) return null;
        boolean enabled = cfg.has("ai_backup_enabled")
                ? asBool(cfg.opt("ai_backup_enabled"))
                : (!aiBackupFlagSet || aiBackupEnabled);
        if (!enabled) return null;
        String rawUrl = normUrl(cfg.optString("ai_backup_base_url", ""));
        String rawKey = nz(cfg.optString("ai_backup_api_key", ""));
        String rawModel = nz(cfg.optString("ai_backup_model", ""));
        if (rawUrl.isEmpty() && rawKey.isEmpty() && rawModel.isEmpty()) return null;
        String effUrl = rawUrl.isEmpty() ? baseUrl : rawUrl;
        String effKey = rawKey.isEmpty() ? apiKey : rawKey;
        String effModel = rawModel.isEmpty() ? model : rawModel;
        if (effUrl.isEmpty()) return null;
        if (effUrl.equals(baseUrl) && effModel.equals(model) && effKey.equals(apiKey)) return null;
        return new String[]{effUrl, effKey, effModel};
    }

    private static void handleDirectAiChat(final Object appCtx, final Object ctx, final Object light, final String text) {
        ensurePrefsLoaded(appCtx);
        if (!aiStream) {
            handleDirectAiChatBlocking(appCtx, ctx, light, text);
            return;
        }

        final JSONObject cfg = WebConfigBridge.read(appCtx).optJSONObject("values");
        final String baseUrl = cfg == null ? "" : normUrl(cfg.optString("ai_base_url", ""));
        if (baseUrl.isEmpty()) {
            playTtsSync(appCtx, "请先在配置中填写 AI 大模型接口地址与密钥");
            restoreWakeup(ctx, light);
            return;
        }

        final int gen = SPEECH_GEN.get();
        final String apiKey = nz(cfg.optString("ai_api_key", ""));
        final String model = def(cfg.optString("ai_model", ""), "deepseek-chat");
        final String[] bkCfg = resolveAiBackupConfig(cfg, baseUrl, apiKey, model);
        final String bkUrl = bkCfg != null ? bkCfg[0] : "";
        final String bkKey = bkCfg != null ? bkCfg[1] : "";
        final String bkModel = bkCfg != null ? bkCfg[2] : "";
        final String prompt = def(cfg.optString("ai_prompt", ""), "用简洁自然口语回答，不超过100字")
                + IntentRouter.directAiRouterPromptSuffix();
        int maxTokTmp = 1024;
        try { maxTokTmp = Integer.parseInt(cfg.optString("ai_max_tokens", "1024")); } catch (Throwable ignore) { }
        final int maxTok = maxTokTmp;
        double tempTmp = 0.7;
        try { tempTmp = Double.parseDouble(cfg.optString("ai_temperature", "0.7")); } catch (Throwable ignore) { }
        final double temp = tempTmp;

        final LinkedBlockingQueue<AudioChunkTask> audioQueue = new LinkedBlockingQueue<AudioChunkTask>();
        final SseSentenceSplitter splitter = new SseSentenceSplitter();
        final AtomicBoolean streamFailed = new AtomicBoolean(false);
        final AtomicBoolean earlyLightFired = new AtomicBoolean(false);
        final AtomicBoolean streamFirstClaimed = new AtomicBoolean(false);
        final long chatT0 = monotonicMs();
        DialogLog.setRoute("AI", model, 0L);

        Thread sseThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    boolean ok = false;
                    try {
                        ok = postChatCompletionsStream(baseUrl, apiKey, model, prompt, text, maxTok, temp,
                                splitter, audioQueue, appCtx, ctx, light, earlyLightFired, streamFirstClaimed, gen);
                    } catch (Throwable t) {
                        streamFailed.set(true);
                        L.w("[gw] AI 流式主模型失败: " + t.getMessage());
                    }
                    if (!ok && splitter.emittedCount() == 0 && !bkUrl.isEmpty() && SPEECH_GEN.get() == gen) {
                        L.i("[gw] 切换备用 AI 流式模型: " + bkModel);
                        if (postChatCompletionsStream(bkUrl, bkKey, bkModel, prompt, text, maxTok, temp,
                                splitter, audioQueue, appCtx, ctx, light, earlyLightFired, streamFirstClaimed, gen)) {
                            streamFailed.set(false);
                        }
                    }
                } catch (Throwable t) {
                    streamFailed.set(true);
                    L.w("[gw] AI 流式对话失败: " + t.getMessage());
                } finally {
                    List<String> rest = new ArrayList<String>();
                    splitter.flushRemaining(rest);
                    for (int i = 0; i < rest.size(); i++) {
                        enqueueSpeechChunk(audioQueue, appCtx, rest.get(i), gen, streamFirstClaimed);
                    }
                    audioQueue.offer(new AudioChunkTask(true, "", null, null, false));
                }
            }
        }, "R1-AI-SSE");
        sseThread.setDaemon(true);
        sseThread.start();

        boolean playedAny = false;
        long firstAudioMs = 0L;
        while (true) {
            if (SPEECH_GEN.get() != gen) break;
            AudioChunkTask task;
            try {
                task = audioQueue.poll(35, TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                break;
            }
            if (task == null || task.isEnd) break;
            if (SPEECH_GEN.get() != gen) break;

            if (task.streamFirst) {
                final long llmFirstMs = task.enqueuedAt > 0L
                        ? Math.max(1L, task.enqueuedAt - chatT0)
                        : Math.max(1L, monotonicMs() - chatT0);
                DialogLog.setRoute("AI", model, llmFirstMs);
                boolean streamedOk = false;
                List<String> urls = orderedGatewayUrls(gwUrl);
                for (int ui = 0; ui < urls.size(); ui++) {
                    if (SPEECH_GEN.get() != gen) break;
                    String u = urls.get(ui);
                    if ("openai".equals(detectGatewayProtocolWith(u, gwProtocol))) continue;
                    final String[] usedEng = new String[]{"gw"};
                    final long[] prepMs = new long[]{0L};
                    final String sentText = task.text;
                    final AtomicBoolean startLogged = new AtomicBoolean(false);
                    Runnable onFirstAudio = new Runnable() {
                        @Override
                        public void run() {
                            if (!startLogged.compareAndSet(false, true)) return;
                            long elapsed = monotonicMs() - chatT0;
                            L.i("[gw] 流式首句(直连/tts_stream)起播 elapsed=" + elapsed + "ms llm=" + llmFirstMs + "ms ttsPrep=" + prepMs[0] + "ms text=[" + sentText + "]");
                            DialogLog.recordTts(usedEng[0], true, prepMs[0], 0, sentText);
                        }
                    };
                    if (tryPlayViaGatewayStream(u, sentText, null, gen, usedEng, prepMs, onFirstAudio)) {
                        markGatewayHealthy(u);
                        if (firstAudioMs == 0L) {
                            firstAudioMs = llmFirstMs;
                        }
                        if (startLogged.compareAndSet(false, true)) {
                            DialogLog.recordTts(usedEng[0], true, prepMs[0], 0, sentText);
                        }
                        streamedOk = true;
                        break;
                    }
                }
                if (streamedOk) {
                    playedAny = true;
                    continue;
                }
                if (SPEECH_GEN.get() != gen) break;
                if (playTtsChain(appCtx, task.text, task.ttsChain, 0, gen)) {
                    playedAny = true;
                    if (firstAudioMs == 0L) {
                        firstAudioMs = llmFirstMs;
                    }
                }
                continue;
            }
            byte[] mp3 = null;
            if (task.futureMp3 != null) {
                try {
                    mp3 = task.futureMp3.get(25, TimeUnit.SECONDS);
                } catch (Throwable t) {
                    L.w("[gw] 流水线 TTS 预合成失败: " + t.getMessage());
                }
            }
            if (SPEECH_GEN.get() != gen) break;
            if (firstAudioMs == 0L) {
                long llmFirstMs = task.enqueuedAt > 0L
                        ? Math.max(1L, task.enqueuedAt - chatT0)
                        : Math.max(1L, monotonicMs() - chatT0);
                firstAudioMs = llmFirstMs;
                DialogLog.setRoute("AI", model, llmFirstMs);
                L.i("[gw] 流式首个语音片段准备就绪 llm=" + llmFirstMs + "ms elapsed=" + (monotonicMs() - chatT0) + "ms text=[" + task.text + "]");
            }
            boolean ok;
            if (mp3 != null && mp3.length >= 64) {
                String usedEng = (task.outEngine != null && task.outEngine.length > 0) ? nz(task.outEngine[0]) : "";
                long synthMs = (task.outSynthMs != null && task.outSynthMs.length > 0) ? task.outSynthMs[0] : 0L;
                DialogLog.recordTts(usedEng, true, synthMs, mp3.length, task.text);
                ok = playMp3Bytes(appCtx, mp3, "gw_stream_tts.mp3", gen);
            } else {
                int fbIdx = streamingFallbackStartIndex(task.ttsChain, task.onlinePreSynthAttempted);
                ok = playTtsChain(appCtx, task.text, task.ttsChain, fbIdx, gen);
            }
            if (ok) playedAny = true;
        }

        try { sseThread.join(2500L); } catch (InterruptedException ignore) { }
        String rawReply = splitter.fullRawText().trim();

        if (rawReply.isEmpty()) {
            if (!playedAny && SPEECH_GEN.get() == gen) {
                playTtsSync(appCtx, streamFailed.get()
                        ? "大模型响应超时或配置异常，请检查网络和密钥"
                        : "请先在配置中填写 AI 大模型接口地址与密钥");
            }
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
        boolean renewEarlyDemo = false;
        if (parsed.command != null) {
            if (earlyLightFired.get() && parsed.command.route == IntentRouter.Route.LIGHT) {
                L.i("[gw] 灯光指令已在流式首部提前触发，跳过重复执行");
                renewEarlyDemo = "light.demo".equals(parsed.command.action);
            } else {
                L.i("[gw] AI 语义指令回流: route=" + parsed.command.route + " action=" + parsed.command.action);
                IntentRouter.Decision cmd = parsed.command;
                if (playedAny && cmd.reply != null && !cmd.reply.isEmpty()) {
                    cmd = new IntentRouter.Decision(cmd.route, cmd.action, cmd.query, "", cmd.args, cmd.continueChat);
                }
                executeDecision(appCtx, ctx, light, cmd);
                return;
            }
        }

        if (!playedAny && !parsed.cleanReply.isEmpty() && SPEECH_GEN.get() == gen) {
            playTtsSync(appCtx, parsed.cleanReply);
        }
        if (renewEarlyDemo && SPEECH_GEN.get() == gen) {
            try {
                JSONObject rArgs = new JSONObject();
                rArgs.put("renew", true);
                rArgs.put("durationMs", 10000);
                callHubOp("light.demo", rArgs);
            } catch (Throwable ignore) { }
        }

        lastChatAtMs = monotonicMs();
        if (chatLeft > 0 && !musicPausedByWakeup && SPEECH_GEN.get() == gen) {
            chatLeft--;
            reenterChat(ctx, light);
        } else {
            restoreWakeup(ctx, light);
        }
    }

    private static void enqueueSpeechChunk(
            LinkedBlockingQueue<AudioChunkTask> queue, final Object appCtx, final String sentence, final int gen) {
        enqueueSpeechChunk(queue, appCtx, sentence, gen, null);
    }

    private static void enqueueSpeechChunk(
            LinkedBlockingQueue<AudioChunkTask> queue, final Object appCtx, final String sentence, final int gen,
            final AtomicBoolean streamFirstClaimed) {
        if (sentence == null || sentence.isEmpty() || SPEECH_GEN.get() != gen) return;
        final List<String> ttsChain = effectiveTtsChain();
        final boolean needOnlinePreSynth = gwEnabled && !isXiaoaiActive()
                && !ttsChain.isEmpty() && !"local".equals(ttsChain.get(0));
        if (!needOnlinePreSynth) {
            queue.offer(new AudioChunkTask(false, sentence, null, ttsChain, false));
            return;
        }
        // 直连 LLM 首句优先走网关 /tts_request + /tts_stream（边合成边播，不必等整句 MP3 落盘）；
        // 后续句子仍在首句播放期间后台预合成，消除句间停顿。
        if (streamFirstClaimed != null && gwTtsStream && "gw".equals(ttsChain.get(0))
                && hasR1GatewayEndpoint() && streamFirstClaimed.compareAndSet(false, true)) {
            queue.offer(new AudioChunkTask(false, sentence, null, ttsChain, false, true, null, null));
            return;
        }
        final String[] engOut = new String[]{""};
        final long[] msOut = new long[]{0L};
        Future<byte[]> fut = TTS_PREP_EXEC.submit(new Callable<byte[]>() {
            @Override
            public byte[] call() {
                if (SPEECH_GEN.get() != gen) return null;
                return synthesizeOnlineForSentence(appCtx, sentence, ttsChain, gen, engOut, msOut);
            }
        });
        queue.offer(new AudioChunkTask(false, sentence, fut, ttsChain, true, false, engOut, msOut));
    }

    private static boolean hasR1GatewayEndpoint() {
        List<String> urls = orderedGatewayUrls(gwUrl);
        for (int i = 0; i < urls.size(); i++) {
            if (!"openai".equals(detectGatewayProtocolWith(urls.get(i), gwProtocol))) {
                return true;
            }
        }
        return false;
    }

    private static byte[] synthesizeOnlineForSentence(
            Object ctx, String text, List<String> chain, int gen, String[] engOut, long[] msOut) {
        ensurePrefsLoaded(ctx);
        for (int i = 0; i < chain.size(); i++) {
            if (SPEECH_GEN.get() != gen) return null;
            String eng = chain.get(i);
            if ("local".equals(eng)) return null;
            try {
                long t0 = monotonicMs();
                String[] used = new String[]{eng};
                byte[] mp3 = synthesizeOnlineTtsBytes(eng, text, null, 20000, used);
                if (mp3 != null && mp3.length >= 64) {
                    if (engOut != null && engOut.length > 0) engOut[0] = used[0];
                    if (msOut != null && msOut.length > 0) msOut[0] = Math.max(1L, monotonicMs() - t0);
                    return mp3;
                }
            } catch (Throwable t) {
                L.w("[gw] 在线分段 TTS 失败 engine=" + eng + ": " + t.getMessage());
            }
        }
        return null;
    }

    private static void handleDirectAiChatBlocking(Object appCtx, Object ctx, Object light, String text) {
        AtomicBoolean failed = new AtomicBoolean(false);
        long llmT0 = monotonicMs();
        String rawReply = callDirectLlm(appCtx, text, failed);
        long llmMs = Math.max(1L, monotonicMs() - llmT0);
        String aiModelName = "";
        try {
            JSONObject cfg = WebConfigBridge.read(appCtx).optJSONObject("values");
            if (cfg != null) aiModelName = def(cfg.optString("ai_model", ""), "deepseek-chat");
        } catch (Throwable ignore) { }
        DialogLog.setRoute("AI", aiModelName, llmMs);
        if (rawReply == null || rawReply.isEmpty()) {
            playTtsSync(appCtx, failed.get()
                    ? "大模型响应超时或配置异常，请检查网络和密钥"
                    : "请先在配置中填写 AI 大模型接口地址与密钥");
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
        lastChatAtMs = monotonicMs();
        if (chatLeft > 0 && !musicPausedByWakeup) {
            chatLeft--;
            reenterChat(ctx, light);
        } else {
            restoreWakeup(ctx, light);
        }
    }

    private static void tryDispatchEarlyLightCommand(
            final Object appCtx, final Object ctx, final Object light,
            String userText, String rawSoFar, AtomicBoolean earlyLightFired, int gen) {
        if (earlyLightFired == null || earlyLightFired.get() || SPEECH_GEN.get() != gen) return;
        if (rawSoFar == null || rawSoFar.indexOf(']') < 0) return;
        if (!IntentRouter.allowsLlmDeviceCommand(userText)) return;
        final IntentRouter.LlmCommandResult lcr = IntentRouter.parseLlmCommand(rawSoFar);
        if (lcr.command == null || lcr.command.route != IntentRouter.Route.LIGHT) return;
        if (!earlyLightFired.compareAndSet(false, true)) return;
        L.i("[gw] 流式首部提前执行灯光指令: action=" + lcr.command.action);
        final IntentRouter.Decision earlyDec;
        if ("light.demo".equals(lcr.command.action)) {
            JSONObject copyArgs = new JSONObject();
            try {
                if (lcr.command.args != null) copyArgs = new JSONObject(lcr.command.args.toString());
                copyArgs.put("durationMs", 20000);
            } catch (Throwable ignore) { }
            earlyDec = new IntentRouter.Decision(lcr.command.route, lcr.command.action,
                    lcr.command.query, lcr.command.reply, copyArgs, lcr.command.continueChat);
        } else {
            earlyDec = lcr.command;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                dispatchLightDecision(appCtx, ctx, light, earlyDec, false, false);
            }
        }, "R1-EarlyLight");
        t.setDaemon(true);
        t.start();
    }

    private static boolean postChatCompletionsStream(
            String baseUrl, String apiKey, String model,
            String sysPrompt, String userText, int maxTokens, double temp,
            SseSentenceSplitter splitter, LinkedBlockingQueue<AudioChunkTask> audioQueue,
            Object appCtx, Object ctx, Object light, AtomicBoolean earlyLightFired,
            AtomicBoolean streamFirstClaimed, int gen) throws Exception {
        String url = baseUrl.endsWith("/chat/completions") ? baseUrl : (baseUrl + "/chat/completions");
        JSONArray msgs = new JSONArray();
        JSONObject sys = new JSONObject();
        sys.put("role", "system");
        sys.put("content", sysPrompt);
        msgs.put(sys);
        synchronized (DIRECT_HISTORY) {
            if (lastChatAtMs > 0L && monotonicMs() - lastChatAtMs > 90000L) {
                DIRECT_HISTORY.clear();
            }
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
        body.put("stream", true);

        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        if (conn instanceof javax.net.ssl.HttpsURLConnection) {
            ((javax.net.ssl.HttpsURLConnection) conn).setSSLSocketFactory(WsClient.tls12Factory());
        }
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(25000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setRequestProperty("Accept", "text/event-stream, application/json");
        if (!apiKey.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + apiKey);

        ACTIVE_CONNS.add(conn);
        BufferedReader br = null;
        boolean okConn = false;
        try {
            OutputStream os = conn.getOutputStream();
            try {
                os.write(body.toString().getBytes("UTF-8"));
                os.flush();
            } finally {
                os.close();
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (code < 200 || code >= 300) {
                byte[] errRaw = readStream(is);
                String snip = errRaw.length > 0 ? new String(errRaw, 0, Math.min(errRaw.length, 160), "UTF-8") : "";
                throw new HttpStatusException(code, snip);
            }
            if (is == null) return false;
            br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
            StringBuilder nonSseBuf = new StringBuilder();
            String line;
            List<String> chunkOut = new ArrayList<String>();
            while ((line = br.readLine()) != null) {
                if (SPEECH_GEN.get() != gen) break;
                String t = line.trim();
                if (t.isEmpty()) continue;
                if (t.startsWith("data:")) {
                    String data = t.substring(5).trim();
                    if ("[DONE]".equals(data)) break;
                    String delta = extractSseDelta(data);
                    if (!delta.isEmpty()) {
                        chunkOut.clear();
                        splitter.appendDelta(delta, chunkOut);
                        tryDispatchEarlyLightCommand(appCtx, ctx, light, userText,
                                splitter.fullRawText(), earlyLightFired, gen);
                        for (int i = 0; i < chunkOut.size(); i++) {
                            enqueueSpeechChunk(audioQueue, appCtx, chunkOut.get(i), gen, streamFirstClaimed);
                        }
                    }
                } else if (!t.startsWith("event:") && !t.startsWith("id:") && !t.startsWith(":")) {
                    nonSseBuf.append(t);
                }
            }
            if (splitter.fullRawText().isEmpty() && nonSseBuf.length() > 0) {
                // 兼容个别不返回 SSE 格式的 OpenAI 代理
                String whole = extractSseDelta(nonSseBuf.toString());
                if (!whole.isEmpty()) {
                    chunkOut.clear();
                    splitter.appendDelta(whole, chunkOut);
                    for (int i = 0; i < chunkOut.size(); i++) {
                        enqueueSpeechChunk(audioQueue, appCtx, chunkOut.get(i), gen, streamFirstClaimed);
                    }
                }
            }
            String finalReply = splitter.fullRawText().trim();
            okConn = true;
            if (SPEECH_GEN.get() == gen && !finalReply.isEmpty()) {
                synchronized (DIRECT_HISTORY) {
                    DIRECT_HISTORY.add(usr);
                    JSONObject ast = new JSONObject();
                    ast.put("role", "assistant");
                    ast.put("content", finalReply);
                    DIRECT_HISTORY.add(ast);
                    int maxKeep = Math.max(0, chatRounds * 2);
                    while (DIRECT_HISTORY.size() > maxKeep) DIRECT_HISTORY.remove(0);
                }
                return true;
            }
            return false;
        } finally {
            ACTIVE_CONNS.remove(conn);
            if (br != null) try { br.close(); } catch (Throwable ignore) { }
            if (!okConn) try { conn.disconnect(); } catch (Throwable ignore) { }
        }
    }

    private static String transcribeSiliconFlowWith(byte[] wav, String key, String model) throws Exception {
        String effKey = nz(key);
        if (effKey.isEmpty()) throw new IllegalStateException("未配置硅基流动 API Key");
        String effModel = def(model, "FunAudioLLM/SenseVoiceSmall");
        return transcribeOpenAiCompat("https://api.siliconflow.cn/v1/audio/transcriptions", wav, effKey, effModel, "");
    }

    static String openAiAudioUrl(String baseUrl, String audioSubpath) {
        String b = normUrl(baseUrl);
        if (b.isEmpty()) return "";
        if (b.endsWith("/audio/" + audioSubpath)) return b;
        if (b.endsWith("/v1/audio")) return b + "/" + audioSubpath;
        if (b.endsWith("/v1")) return b + "/audio/" + audioSubpath;
        return b + "/v1/audio/" + audioSubpath;
    }

    static void resetGatewayHealthForTest() {
        GATEWAY_COOLDOWN_UNTIL.clear();
        lastGwProbeAtMs = 0L;
        GW_PROBE_RUNNING.set(false);
    }

    static void markGatewayHealthy(String baseUrl) {
        String b = normUrl(baseUrl);
        if (b.isEmpty()) return;
        Long prev = GATEWAY_COOLDOWN_UNTIL.remove(b);
        if (prev != null) {
            L.i("[gw] 网关恢复健康，解除冷却: " + b);
        }
    }

    static void markGatewayUnhealthy(String baseUrl) {
        String b = normUrl(baseUrl);
        if (b.isEmpty()) return;
        long until = System.currentTimeMillis() + GATEWAY_COOLDOWN_MS;
        Long prev = GATEWAY_COOLDOWN_UNTIL.put(b, Long.valueOf(until));
        if (prev == null || prev.longValue() < System.currentTimeMillis()) {
            L.w("[gw] 网关连接异常，进入 " + (GATEWAY_COOLDOWN_MS / 1000L) + "s 冷却熔断: " + b);
        }
    }

    static boolean isGatewayInCooldown(String baseUrl) {
        String b = normUrl(baseUrl);
        if (b.isEmpty()) return false;
        Long until = GATEWAY_COOLDOWN_UNTIL.get(b);
        if (until == null) return false;
        if (System.currentTimeMillis() >= until.longValue()) {
            GATEWAY_COOLDOWN_UNTIL.remove(b);
            return false;
        }
        return true;
    }

    private static boolean isGatewayFailureThrowable(Throwable t) {
        if (t instanceof HttpStatusException) {
            return ((HttpStatusException) t).code >= 500;
        }
        return true;
    }

    static List<String> orderedGatewayUrls(String rawUrls) {
        List<String> all = splitMulti(rawUrls);
        if (all.size() <= 1) return all;
        List<String> healthy = new ArrayList<String>(all.size());
        List<String> cooling = new ArrayList<String>();
        for (int i = 0; i < all.size(); i++) {
            String u = all.get(i);
            if (isGatewayInCooldown(u)) cooling.add(u);
            else healthy.add(u);
        }
        if (!cooling.isEmpty()) {
            maybeTriggerGatewayRecoveryProbe(cooling);
            healthy.addAll(cooling);
        }
        return healthy;
    }

    private static void maybeTriggerGatewayRecoveryProbe(final List<String> coolingUrls) {
        long now = System.currentTimeMillis();
        if (now - lastGwProbeAtMs < GATEWAY_PROBE_INTERVAL_MS) return;
        if (!GW_PROBE_RUNNING.compareAndSet(false, true)) return;
        lastGwProbeAtMs = now;
        final List<String> targets = new ArrayList<String>(coolingUrls);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    for (int i = 0; i < targets.size(); i++) {
                        String base = normUrl(targets.get(i));
                        if (base.isEmpty()) continue;
                        try {
                            String body = httpGetText(base + "/health", null, 1500);
                            if (body != null && body.trim().length() > 0) {
                                markGatewayHealthy(base);
                            }
                        } catch (Throwable ignore) { }
                    }
                } finally {
                    GW_PROBE_RUNNING.set(false);
                }
            }
        }, "gw-health-probe");
        t.setDaemon(true);
        t.start();
    }

    static String detectGatewayProtocol(String baseUrl) {
        if ("r1_gateway".equals(gwProtocol) || "openai".equals(gwProtocol)) return gwProtocol;
        String b = normUrl(baseUrl);
        if (b.isEmpty()) return "r1_gateway";
        if (b.endsWith("/v1") || b.endsWith("/v1/audio")
                || b.endsWith("/audio/transcriptions") || b.endsWith("/audio/speech")) {
            return "openai";
        }
        String[] cached = GATEWAY_PROTO_CACHE.get(b);
        long now = System.currentTimeMillis();
        if (cached != null && cached.length >= 2) {
            try {
                if (now - Long.parseLong(cached[1]) < 120000L) return cached[0];
            } catch (Throwable ignore) { }
        }
        String detected = "r1_gateway";
        boolean probedOk = false;
        try {
            String health = httpGetText(b + "/health", null, 1500);
            JSONObject jo = new JSONObject(health);
            if (!jo.has("ack_cached") && !jo.has("sf_asr")) {
                detected = "openai";
            }
            probedOk = true;
        } catch (HttpStatusException he) {
            if (he.code == 404 || he.code == 405) {
                detected = "openai";
                probedOk = true;
            }
        } catch (Throwable ignore) { }
        if (probedOk) {
            GATEWAY_PROTO_CACHE.put(b, new String[]{detected, String.valueOf(now)});
        }
        return detected;
    }

    static String transcribeViaGatewayChain(Object appCtx, byte[] wav, boolean[] outNoSpeech) {
        return transcribeViaGatewayChain(appCtx, wav, outNoSpeech, null);
    }

    static String transcribeViaGatewayChain(
            Object appCtx, byte[] wav, boolean[] outNoSpeech, String[] outEngine) {
        List<String> urls = orderedGatewayUrls(gwUrl);
        if (urls.isEmpty()) {
            L.w("[asr] 启用了网关 ASR 但未配置 gw_url");
            return "";
        }
        List<String> models = splitMulti(gwAsrModel);
        if (models.isEmpty()) models = Collections.singletonList("whisper-1");
        List<String> apiKeys = splitMulti(gwApiKey);
        if (apiKeys.isEmpty()) apiKeys = Collections.singletonList("");

        for (int ui = 0; ui < urls.size(); ui++) {
            String base = urls.get(ui);
            String proto = detectGatewayProtocol(base);
            if ("openai".equals(proto)) {
                String endpoint = openAiAudioUrl(base, "transcriptions");
                for (int ki = 0; ki < apiKeys.size(); ki++) {
                    for (int mi = 0; mi < models.size(); mi++) {
                        try {
                            String mName = models.get(mi);
                            String t = transcribeOpenAiCompat(endpoint, wav, apiKeys.get(ki), mName, "zh");
                            if (!t.isEmpty()) {
                                if (outEngine != null && outEngine.length > 0) outEngine[0] = "gw:openai:" + mName;
                                L.i("[asr] OpenAI 兼容网关 ASR 成功 url=" + base + " model=" + mName);
                                return t;
                            }
                            if (outNoSpeech != null && outNoSpeech.length > 0) outNoSpeech[0] = true;
                            return ""; // HTTP 200 返回空文本代表无人说话，剪枝退出不再遍历其余 key/model
                        } catch (Throwable t) {
                            L.w("[asr] OpenAI 兼容网关 ASR 失败 url=" + base + ": " + t.getMessage());
                        }
                    }
                }
            } else {
                try {
                    String raw = httpPostMultipart(base + "/asr", wav, null, 15000);
                    markGatewayHealthy(base);
                    JSONObject jo = new JSONObject(raw);
                    if ("no_speech".equals(jo.optString("reason", ""))) {
                        if (outNoSpeech != null && outNoSpeech.length > 0) outNoSpeech[0] = true;
                        return "";
                    }
                    String t = jo.optString("text", "").trim();
                    if (!t.isEmpty()) {
                        String eng = jo.optString("engine", "").trim();
                        if (outEngine != null && outEngine.length > 0) {
                            outEngine[0] = eng.isEmpty() ? "gw" : ("gw:" + eng);
                        }
                        L.i("[asr] Docker 语音网关 ASR 成功 url=" + base + " engine=" + eng);
                        return t;
                    }
                    if (outNoSpeech != null && outNoSpeech.length > 0) outNoSpeech[0] = true;
                } catch (Throwable t) {
                    if (isGatewayFailureThrowable(t)) markGatewayUnhealthy(base);
                    L.w("[asr] Docker 语音网关 ASR 失败 url=" + base + ": " + t.getMessage());
                }
            }
        }
        return "";
    }

    private static String transcribeOpenAiCompat(String urlStr, byte[] wav, String key, String model, String lang)
            throws Exception {
        String effKey = nz(key);
        String effModel = def(model, "whisper-1");
        String boundary = "----R1OaiBoundary" + System.currentTimeMillis();
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        if (conn instanceof javax.net.ssl.HttpsURLConnection) {
            ((javax.net.ssl.HttpsURLConnection) conn).setSSLSocketFactory(WsClient.tls12Factory());
        }
        conn.setConnectTimeout(4000);
        conn.setReadTimeout(15000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        if (!effKey.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + effKey);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        ACTIVE_CONNS.add(conn);
        try {
            OutputStream out = conn.getOutputStream();
            try {
                String p1 = "--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"model\"\r\n\r\n"
                        + effModel + "\r\n";
                out.write(p1.getBytes("UTF-8"));
                if (lang != null && !lang.isEmpty()) {
                    String pLang = "--" + boundary + "\r\n"
                            + "Content-Disposition: form-data; name=\"language\"\r\n\r\n"
                            + lang + "\r\n";
                    out.write(pLang.getBytes("UTF-8"));
                }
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
            if (code < 200 || code >= 300) {
                conn.disconnect();
                throw new HttpStatusException(code, new String(resp, "UTF-8"));
            }
            JSONObject jo = new JSONObject(new String(resp, "UTF-8"));
            return jo.optString("text", "").trim();
        } catch (Exception e) {
            conn.disconnect();
            throw e;
        } finally {
            ACTIVE_CONNS.remove(conn);
        }
    }

    static String callDirectLlm(Object ctx, String userText, AtomicBoolean outFailed) {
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
            String reply = "";
            try {
                reply = postChatCompletions(baseUrl, apiKey, model, prompt, userText, maxTok, temp);
            } catch (Throwable t) {
                L.w("[gw] AI 主模型阻塞调用失败: " + t.getMessage());
            }
            String[] bkCfg = (reply == null || reply.isEmpty())
                    ? resolveAiBackupConfig(cfg, baseUrl, apiKey, model) : null;
            if ((reply == null || reply.isEmpty()) && bkCfg != null) {
                L.i("[gw] 切换备用 AI 模型: " + bkCfg[2]);
                reply = postChatCompletions(bkCfg[0], bkCfg[1], bkCfg[2], prompt, userText, maxTok, temp);
            }
            if ((reply == null || reply.isEmpty()) && outFailed != null) {
                outFailed.set(true);
            }
            return reply == null ? "" : reply;
        } catch (Throwable t) {
            if (outFailed != null) outFailed.set(true);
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
            if (lastChatAtMs > 0L && monotonicMs() - lastChatAtMs > 90000L) {
                DIRECT_HISTORY.clear();
            }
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
        return previewTtsWithGen(ctx, req, SPEECH_GEN.get());
    }

    private static JSONObject previewTtsWithGen(Object ctx, JSONObject req, int expectedGen) {
        JSONObject d = J.obj();
        if (ctx == null) return J.err("", "E_NOT_READY", "Context 未就绪", d);
        ensurePrefsLoaded(ctx);

        JSONObject args = req != null ? req : J.obj();
        String text = args.optString("text", "你好，我是斐讯音箱，这是音色试听").trim();
        if (text.isEmpty()) text = "你好，我是斐讯音箱，这是音色试听";
        String effEngine = def(args.optString("engine", ""), ttsEngine);
        String reqVoice = nz(args.optString("voice", ""));

        if ("local".equalsIgnoreCase(effEngine)) {
            J.put(d, "engine", "local");
            if (playLocalTtsWithWait(text)) {
                DialogLog.recordTts("local", false, 0L, 0, text);
                return J.ok("", d);
            }
            return J.err("", "E_PREVIEW_FAIL", "原厂离线语音播报未就绪", d);
        }

        int synthTimeoutMs = Math.min(45000, Math.max(15000, 12000 + text.length() * 60));

        if ("gw".equalsIgnoreCase(effEngine)) {
            effEngine = "gw";
            String rawGwUrl = args.has("gw_url") ? normUrlList(args.optString("gw_url", "")) : gwUrl;
            String rawProto = args.has("gw_protocol") ? args.optString("gw_protocol", gwProtocol) : gwProtocol;
            String rawKey = args.has("gw_api_key") ? args.optString("gw_api_key", "") : gwApiKey;
            String rawTtsMod = args.has("gw_tts_model") ? args.optString("gw_tts_model", "") : gwTtsModel;
            String rawTtsVoice = reqVoice.isEmpty()
                    ? def(args.optString("gw_tts_voice", ""), gwTtsVoice) : reqVoice;
            J.put(d, "engine", "gw");
            J.put(d, "voice", firstItem(rawTtsVoice, "alloy"));
            if (splitMulti(rawGwUrl).isEmpty()) {
                return J.err("", "E_NO_CREDENTIAL", "请先填写 Docker / OpenAI 兼容网关地址", d);
            }
            String lastErr = "";
            List<String> urls = orderedGatewayUrls(rawGwUrl);
            for (int ui = 0; ui < urls.size(); ui++) {
                if (SPEECH_GEN.get() != expectedGen) return J.err("", "E_ABORTED", "已中断", d);
                String u = urls.get(ui);
                try {
                    final String[] usedEng = new String[]{"gw"};
                    final long[] prepMs = new long[]{0L};
                    final String ttsText = text;
                    final AtomicBoolean startLogged = new AtomicBoolean(false);
                    Runnable onStreamStart = new Runnable() {
                        @Override
                        public void run() {
                            if (startLogged.compareAndSet(false, true)) {
                                DialogLog.recordTts(usedEng[0], true, prepMs[0], 0, ttsText);
                            }
                        }
                    };
                    if (gwTtsStream && !"openai".equals(detectGatewayProtocolWith(u, rawProto))
                            && tryPlayViaGatewayStream(u, ttsText, rawTtsVoice, expectedGen, usedEng, prepMs, onStreamStart)) {
                        markGatewayHealthy(u);
                        if (startLogged.compareAndSet(false, true)) {
                            DialogLog.recordTts(usedEng[0], true, prepMs[0], 0, ttsText);
                        }
                        J.put(d, "url", u);
                        J.put(d, "stream", Boolean.TRUE);
                        J.put(d, "via", "r1_gateway_stream");
                        return J.ok("", d);
                    }
                    if (SPEECH_GEN.get() != expectedGen) return J.err("", "E_ABORTED", "已中断", d);
                    long t0 = monotonicMs();
                    final byte[] mp3 = synthesizeViaGatewaySingle(
                            ctx, u, rawProto, rawKey, rawTtsMod, text, rawTtsVoice, synthTimeoutMs, usedEng);
                    final long synthMs = Math.max(1L, monotonicMs() - t0);
                    final AtomicBoolean mp3Logged = new AtomicBoolean(false);
                    Runnable onMp3Start = new Runnable() {
                        @Override
                        public void run() {
                            if (mp3Logged.compareAndSet(false, true)) {
                                DialogLog.recordTts(usedEng[0], false, synthMs, mp3.length, ttsText);
                            }
                        }
                    };
                    if (playMp3Bytes(ctx, mp3, "gw_docker_tts.mp3", expectedGen, onMp3Start)) {
                        markGatewayHealthy(u);
                        if (mp3Logged.compareAndSet(false, true)) {
                            DialogLog.recordTts(usedEng[0], false, synthMs, mp3.length, ttsText);
                        }
                        J.put(d, "url", u);
                        J.put(d, "bytes", Integer.valueOf(mp3.length));
                        J.put(d, "via", detectGatewayProtocolWith(u, rawProto));
                        return J.ok("", d);
                    }
                } catch (Throwable t) {
                    if (isGatewayFailureThrowable(t)) markGatewayUnhealthy(u);
                    lastErr = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                    L.w("[gw] 网关 TTS 失败 url=" + u + ": " + lastErr);
                }
            }
            return J.err("", "E_PREVIEW_FAIL",
                    lastErr.isEmpty() ? "网关 TTS 合成失败，请检查地址与接口格式" : lastErr, d);
        }

        if ("doubao".equalsIgnoreCase(effEngine)) {
            effEngine = "doubao";
            String dbId = args.has("doubao_app_id") ? args.optString("doubao_app_id", "") : doubaoAppId;
            String dbTok = args.has("doubao_token") ? args.optString("doubao_token", "") : doubaoToken;
            String dbRes = args.has("doubao_tts_resource")
                    ? args.optString("doubao_tts_resource", "") : doubaoTtsResource;
            String dv = reqVoice.isEmpty() ? def(args.optString("doubao_voice", ""), doubaoVoice) : reqVoice;
            List<String[]> creds = splitDoubaoCredentials(dbId, dbTok);
            List<String> voices = splitMulti(dv);
            if (voices.isEmpty()) voices = Collections.singletonList(DoubaoClient.DEFAULT_VOICE);
            J.put(d, "engine", "doubao");
            J.put(d, "voice", voices.get(0));
            if (creds.isEmpty()) {
                return J.err("", "E_NO_CREDENTIAL", "请先填写豆包 Access Token / API Key", d);
            }
            String lastErr = "";
            for (int ci = 0; ci < creds.size(); ci++) {
                String[] c = creds.get(ci);
                for (int vi = 0; vi < voices.size(); vi++) {
                    if (SPEECH_GEN.get() != expectedGen) return J.err("", "E_ABORTED", "已中断", d);
                    String v = voices.get(vi);
                    try {
                        long t0 = monotonicMs();
                        final byte[] mp3 = DoubaoClient.synthesizeTts(text, c[0], c[1], v, dbRes);
                        final long synthMs = Math.max(1L, monotonicMs() - t0);
                        final String ttsText = text;
                        final AtomicBoolean mp3Logged = new AtomicBoolean(false);
                        Runnable onStart = new Runnable() {
                            @Override
                            public void run() {
                                if (mp3Logged.compareAndSet(false, true)) {
                                    DialogLog.recordTts("doubao", false, synthMs, mp3.length, ttsText);
                                }
                            }
                        };
                        if (playMp3Bytes(ctx, mp3, "gw_doubao_tts.mp3", expectedGen, onStart)) {
                            if (mp3Logged.compareAndSet(false, true)) {
                                DialogLog.recordTts("doubao", false, synthMs, mp3.length, ttsText);
                            }
                            J.put(d, "voice", v);
                            J.put(d, "bytes", Integer.valueOf(mp3.length));
                            J.put(d, "via", "direct");
                            return J.ok("", d);
                        }
                    } catch (Throwable t) {
                        lastErr = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                        L.w("[gw] 豆包 V3 TTS 失败 credIdx=" + ci + " voice=" + v + ": " + lastErr);
                    }
                }
            }
            return J.err("", "E_PREVIEW_FAIL",
                    lastErr.isEmpty() ? "豆包语音合成失败，请检查密钥与音色" : lastErr, d);
        }

        String rawId = args.has("app_id") ? args.optString("app_id", "") : xfAppId;
        String rawKey = args.has("api_key") ? args.optString("api_key", "") : xfApiKey;
        String rawSec = args.has("api_secret") ? args.optString("api_secret", "") : xfApiSecret;

        List<String> voices;
        if ("xf".equalsIgnoreCase(effEngine)) {
            String xv = reqVoice.isEmpty() ? args.optString("xf_voice", xfVoice) : reqVoice;
            voices = splitMulti(xv);
            if (voices.isEmpty()) voices = Collections.singletonList("xiaoyan");
        } else {
            effEngine = "edge";
            String ev = reqVoice.isEmpty() ? def(args.optString("edge_voice", ""), edgeVoice) : reqVoice;
            voices = splitMulti(ev);
            if (voices.isEmpty()) voices = Collections.singletonList(EdgeTtsClient.DEFAULT_VOICE);
        }

        J.put(d, "engine", effEngine);
        J.put(d, "voice", voices.get(0));

        // 1. 讯飞在线语音：纯 Java WSS 直连官方
        if ("xf".equalsIgnoreCase(effEngine)) {
            List<String[]> creds = splitXunfeiCredentials(rawId, rawKey, rawSec);
            if (creds.isEmpty()) {
                return J.err("", "E_NO_CREDENTIAL", "请先填写讯飞 AppID / APIKey / APISecret", d);
            }
            String lastErr = "";
            for (int ci = 0; ci < creds.size(); ci++) {
                String[] c = creds.get(ci);
                for (int vi = 0; vi < voices.size(); vi++) {
                    if (SPEECH_GEN.get() != expectedGen) return J.err("", "E_ABORTED", "已中断", d);
                    String v = voices.get(vi);
                    try {
                        long t0 = monotonicMs();
                        final byte[] mp3 = XunfeiClient.synthesizeTts(text, c[0], c[1], c[2], v, synthTimeoutMs);
                        final long synthMs = Math.max(1L, monotonicMs() - t0);
                        final String ttsText = text;
                        final AtomicBoolean mp3Logged = new AtomicBoolean(false);
                        Runnable onStart = new Runnable() {
                            @Override
                            public void run() {
                                if (mp3Logged.compareAndSet(false, true)) {
                                    DialogLog.recordTts("xf", false, synthMs, mp3.length, ttsText);
                                }
                            }
                        };
                        if (playMp3Bytes(ctx, mp3, "gw_xf_tts.mp3", expectedGen, onStart)) {
                            if (mp3Logged.compareAndSet(false, true)) {
                                DialogLog.recordTts("xf", false, synthMs, mp3.length, ttsText);
                            }
                            J.put(d, "voice", v);
                            J.put(d, "bytes", Integer.valueOf(mp3.length));
                            J.put(d, "via", "direct");
                            return J.ok("", d);
                        }
                    } catch (Throwable t) {
                        lastErr = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                        L.w("[gw] 讯飞直连 TTS 失败 credIdx=" + ci + " voice=" + v + ": " + lastErr);
                    }
                }
            }
            return J.err("", "E_PREVIEW_FAIL",
                    lastErr.isEmpty() ? "讯飞在线语音合成失败，请检查三件套或网络" : lastErr, d);
        }

        // 2. Edge-TTS：纯 Java WSS 直连微软官方（免容器）
        String lastErr = "";
        for (int vi = 0; vi < voices.size(); vi++) {
            if (SPEECH_GEN.get() != expectedGen) return J.err("", "E_ABORTED", "已中断", d);
            String v = voices.get(vi);
            try {
                long t0 = monotonicMs();
                final byte[] mp3 = EdgeTtsClient.synthesizeTts(text, v, synthTimeoutMs);
                final long synthMs = Math.max(1L, monotonicMs() - t0);
                final String ttsText = text;
                final AtomicBoolean mp3Logged = new AtomicBoolean(false);
                Runnable onStart = new Runnable() {
                    @Override
                    public void run() {
                        if (mp3Logged.compareAndSet(false, true)) {
                            DialogLog.recordTts("edge", false, synthMs, mp3.length, ttsText);
                        }
                    }
                };
                if (playMp3Bytes(ctx, mp3, "gw_edge_tts.mp3", expectedGen, onStart)) {
                    if (mp3Logged.compareAndSet(false, true)) {
                        DialogLog.recordTts("edge", false, synthMs, mp3.length, ttsText);
                    }
                    J.put(d, "voice", v);
                    J.put(d, "bytes", Integer.valueOf(mp3.length));
                    J.put(d, "via", "direct");
                    return J.ok("", d);
                }
                lastErr = "MP3 播放器启动失败";
            } catch (Throwable t) {
                lastErr = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                L.w("[gw] Edge-TTS 直连播报失败 voice=" + v + ": " + lastErr);
            }
        }
        return J.err("", "E_PREVIEW_FAIL", lastErr.isEmpty() ? "Edge-TTS 试听失败" : lastErr, d);
    }

    private static byte[] synthesizeOnlineTtsBytes(
            String engine, String text, String voiceOverride, int timeoutMs) throws Exception {
        return synthesizeOnlineTtsBytes(engine, text, voiceOverride, timeoutMs, null);
    }

    private static byte[] synthesizeOnlineTtsBytes(
            String engine, String text, String voiceOverride, int timeoutMs, String[] outEngine)
            throws Exception {
        if ("gw".equalsIgnoreCase(engine)) {
            List<String> urls = orderedGatewayUrls(gwUrl);
            if (urls.isEmpty()) throw new IllegalStateException("未配置 Docker / OpenAI 兼容网关地址");
            Exception lastErr = null;
            for (int ui = 0; ui < urls.size(); ui++) {
                String u = urls.get(ui);
                try {
                    byte[] mp3 = synthesizeViaGatewaySingle(
                            lastCtx, u, gwProtocol, gwApiKey, gwTtsModel, text, voiceOverride, timeoutMs, outEngine);
                    if (mp3 != null && mp3.length >= 64) {
                        markGatewayHealthy(u);
                        return mp3;
                    }
                } catch (Exception e) {
                    if (isGatewayFailureThrowable(e)) markGatewayUnhealthy(u);
                    lastErr = e;
                }
            }
            if (lastErr != null) throw lastErr;
            return null;
        }
        if ("doubao".equalsIgnoreCase(engine)) {
            List<String[]> creds = splitDoubaoCredentials(doubaoAppId, doubaoToken);
            if (creds.isEmpty()) throw new IllegalStateException("未配置豆包 Token");
            List<String> voices = splitMulti(nz(voiceOverride).isEmpty() ? doubaoVoice : voiceOverride);
            if (voices.isEmpty()) voices = Collections.singletonList(DoubaoClient.DEFAULT_VOICE);
            Exception lastErr = null;
            for (int ci = 0; ci < creds.size(); ci++) {
                String[] c = creds.get(ci);
                for (int vi = 0; vi < voices.size(); vi++) {
                    try {
                        byte[] mp3 = DoubaoClient.synthesizeTts(text, c[0], c[1], voices.get(vi), doubaoTtsResource);
                        if (mp3 != null && mp3.length >= 64) {
                            if (outEngine != null && outEngine.length > 0) outEngine[0] = "doubao";
                            return mp3;
                        }
                    } catch (Exception e) {
                        lastErr = e;
                    }
                }
            }
            if (lastErr != null) throw lastErr;
            return null;
        }
        if ("xf".equalsIgnoreCase(engine)) {
            List<String[]> creds = splitXunfeiCredentials(xfAppId, xfApiKey, xfApiSecret);
            if (creds.isEmpty()) throw new IllegalStateException("未配置讯飞凭证");
            List<String> voices = splitMulti(nz(voiceOverride).isEmpty() ? xfVoice : voiceOverride);
            if (voices.isEmpty()) voices = Collections.singletonList("xiaoyan");
            Exception lastErr = null;
            for (int ci = 0; ci < creds.size(); ci++) {
                String[] c = creds.get(ci);
                for (int vi = 0; vi < voices.size(); vi++) {
                    try {
                        byte[] mp3 = XunfeiClient.synthesizeTts(text, c[0], c[1], c[2], voices.get(vi), timeoutMs);
                        if (mp3 != null && mp3.length >= 64) {
                            if (outEngine != null && outEngine.length > 0) outEngine[0] = "xf";
                            return mp3;
                        }
                    } catch (Exception e) {
                        lastErr = e;
                    }
                }
            }
            if (lastErr != null) throw lastErr;
            return null;
        }
        List<String> voices = splitMulti(nz(voiceOverride).isEmpty() ? edgeVoice : voiceOverride);
        if (voices.isEmpty()) voices = Collections.singletonList(EdgeTtsClient.DEFAULT_VOICE);
        Exception lastErr = null;
        for (int vi = 0; vi < voices.size(); vi++) {
            try {
                byte[] mp3 = EdgeTtsClient.synthesizeTts(text, voices.get(vi), timeoutMs);
                if (mp3 != null && mp3.length >= 64) {
                    if (outEngine != null && outEngine.length > 0) outEngine[0] = "edge";
                    return mp3;
                }
            } catch (Exception e) {
                lastErr = e;
            }
        }
        if (lastErr != null) throw lastErr;
        return null;
    }

    private static boolean playMp3Bytes(Object ctx, byte[] audio, String fileName) {
        return playMp3Bytes(ctx, audio, fileName, SPEECH_GEN.get(), null);
    }

    private static boolean playMp3Bytes(Object ctx, byte[] audio, String fileName, int expectedGen) {
        return playMp3Bytes(ctx, audio, fileName, expectedGen, null);
    }

    private static boolean playMp3Bytes(Object ctx, byte[] audio, String fileName, int expectedGen, Runnable onStart) {
        if (audio == null || audio.length < 64 || ctx == null) return false;
        if (SPEECH_GEN.get() != expectedGen) return false;
        MediaPlayer mp = new MediaPlayer();
        final AtomicBoolean done = new AtomicBoolean(false);
        final AtomicBoolean failed = new AtomicBoolean(false);
        File dir = (File) Ref.call(ctx, "getCacheDir");
        File tmp = new File(dir != null ? dir : new File("/data/local/tmp"),
                fileName + "." + System.nanoTime() + ".tmp");
        try {
            FileOutputStream fos = new FileOutputStream(tmp);
            try { fos.write(audio); } finally { fos.close(); }
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            MpWaitHelper.attach(mp, done, failed, MP3_WAIT_LOCK);
            mp.setDataSource(tmp.getAbsolutePath());
            mp.prepare();
            int durMs = 0;
            try { durMs = mp.getDuration(); } catch (Throwable ignore) { }
            long timeoutMs = calcMp3PlaybackTimeoutMs(durMs, audio.length);
            if (SPEECH_GEN.get() != expectedGen) return false;
            mp.start();
            if (onStart != null) {
                try { onStart.run(); } catch (Throwable ignore) { }
            }
            long endAt = System.currentTimeMillis() + timeoutMs;
            synchronized (MP3_WAIT_LOCK) {
                while (!done.get() && SPEECH_GEN.get() == expectedGen && System.currentTimeMillis() < endAt) {
                    MP3_WAIT_LOCK.wait(200L);
                }
            }
            return !failed.get() && SPEECH_GEN.get() == expectedGen;
        } catch (Throwable t) {
            L.w("[gw] MP3 播放异常: " + t.getMessage());
            return false;
        } finally {
            try { mp.stop(); } catch (Throwable ignore) { }
            try { mp.release(); } catch (Throwable ignore) { }
            try { tmp.delete(); } catch (Throwable ignore) { }
        }
    }

    static JSONObject testGateway(Object ctx, Object reqOrUrl) {
        if (ctx != null) ensurePrefsLoaded(ctx);
        String rawUrl = gwUrl;
        String rawProto = gwProtocol;
        String rawKey = gwApiKey;
        if (reqOrUrl instanceof JSONObject) {
            JSONObject r = (JSONObject) reqOrUrl;
            if (r.has("url") || r.has("gw_url")) {
                rawUrl = normUrlList(r.optString("url", r.optString("gw_url", "")));
            }
            if (r.has("gw_protocol") || r.has("protocol")) {
                rawProto = def(r.optString("gw_protocol", r.optString("protocol", "")), "auto");
            }
            if (r.has("gw_api_key") || r.has("api_key")) {
                rawKey = nz(r.optString("gw_api_key", r.optString("api_key", "")));
            }
        } else if (reqOrUrl instanceof String) {
            String s = normUrlList((String) reqOrUrl);
            if (!s.isEmpty()) rawUrl = s;
        }
        List<String> urls = splitMulti(rawUrl);
        JSONObject d = J.obj();
        if (urls.isEmpty()) {
            J.put(d, "reachable", Boolean.TRUE);
            J.put(d, "direct", Boolean.TRUE);
            J.put(d, "note", "未填写网关 URL，当前全功能可纯端侧直连运行");
            return J.ok("", d);
        }
        long t0 = System.currentTimeMillis();
        int okCnt = 0;
        String firstProto = "";
        String firstErr = "";
        StringBuilder notes = new StringBuilder();
        for (int i = 0; i < urls.size(); i++) {
            String base = urls.get(i);
            String proto = detectGatewayProtocolWith(base, rawProto);
            if (firstProto.isEmpty()) firstProto = proto;
            try {
                if ("openai".equals(proto)) {
                    Map<String, String> hdr = new LinkedHashMap<String, String>();
                    String k = firstItem(rawKey, "");
                    if (!k.isEmpty()) hdr.put("Authorization", "Bearer " + k);
                    String modelsUrl = base.endsWith("/v1") ? (base + "/models")
                            : (base.contains("/audio/") ? base.replaceAll("/audio/.*$", "/models") : (base + "/v1/models"));
                    try {
                        httpGetText(modelsUrl, hdr, 3500);
                    } catch (HttpStatusException he) {
                        if (he.code != 401 && he.code != 404 && he.code != 405) throw he;
                    }
                    okCnt++;
                    if (notes.length() > 0) notes.append("; ");
                    notes.append(base).append("(OpenAI 兼容可达)");
                } else {
                    String body = httpGetText(base + "/health", null, 3500);
                    JSONObject hj = new JSONObject(body);
                    okCnt++;
                    if (notes.length() > 0) notes.append("; ");
                    notes.append(base).append("(R1 网关");
                    if (hj.has("sf_asr")) notes.append(" · sf_asr=").append(hj.optBoolean("sf_asr"));
                    if (hj.has("ack_cached")) notes.append(" · ack=").append(hj.optInt("ack_cached"));
                    notes.append(')');
                }
            } catch (Throwable t) {
                String em = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                if (firstErr.isEmpty()) firstErr = em;
                if (notes.length() > 0) notes.append("; ");
                notes.append(base).append("(失败: ").append(em).append(')');
            }
        }
        J.put(d, "reachable", Boolean.valueOf(okCnt > 0));
        J.put(d, "direct", Boolean.FALSE);
        J.put(d, "protocol", firstProto);
        J.put(d, "okCount", Integer.valueOf(okCnt));
        J.put(d, "totalCount", Integer.valueOf(urls.size()));
        J.put(d, "latencyMs", Long.valueOf(Math.max(1L, System.currentTimeMillis() - t0)));
        J.put(d, "note", notes.toString());
        if (okCnt == 0) {
            return J.err("", "E_UPSTREAM", "网关连接失败：" + firstErr, d);
        }
        return J.ok("", d);
    }

    private static String detectGatewayProtocolWith(String baseUrl, String protoSetting) {
        if ("r1_gateway".equals(protoSetting) || "openai".equals(protoSetting)) return protoSetting;
        return detectGatewayProtocol(baseUrl);
    }

    static byte[] synthesizeViaGatewaySingle(
            Object ctx, String baseUrl, String protoSetting, String apiKeyRaw,
            String ttsModelRaw, String text, String voiceOverride, int timeoutMs) throws Exception {
        return synthesizeViaGatewaySingle(ctx, baseUrl, protoSetting, apiKeyRaw, ttsModelRaw, text, voiceOverride, timeoutMs, null);
    }

    static byte[] synthesizeViaGatewaySingle(
            Object ctx, String baseUrl, String protoSetting, String apiKeyRaw,
            String ttsModelRaw, String text, String voiceOverride, int timeoutMs, String[] outEngine) throws Exception {
        String proto = detectGatewayProtocolWith(baseUrl, protoSetting);
        if ("openai".equals(proto)) {
            String endpoint = openAiAudioUrl(baseUrl, "speech");
            List<String> keys = splitMulti(apiKeyRaw);
            if (keys.isEmpty()) keys = Collections.singletonList("");
            List<String> voices = splitMulti(nz(voiceOverride).isEmpty() ? gwTtsVoice : voiceOverride);
            if (voices.isEmpty()) voices = Collections.singletonList("alloy");
            String model = firstItem(ttsModelRaw, "tts-1");
            Exception lastErr = null;
            for (int ki = 0; ki < keys.size(); ki++) {
                String k = keys.get(ki);
                for (int vi = 0; vi < voices.size(); vi++) {
                    String v = voices.get(vi);
                    try {
                        JSONObject body = new JSONObject();
                        body.put("model", model);
                        body.put("input", text);
                        body.put("voice", v);
                        body.put("response_format", "mp3");
                        Map<String, String> hdr = new LinkedHashMap<String, String>();
                        hdr.put("Content-Type", "application/json; charset=UTF-8");
                        if (!k.isEmpty()) hdr.put("Authorization", "Bearer " + k);
                        byte[] mp3 = httpRequestBytes("POST", endpoint, hdr,
                                body.toString().getBytes("UTF-8"), timeoutMs);
                        if (mp3 != null && mp3.length >= 64) {
                            if (outEngine != null && outEngine.length > 0) outEngine[0] = "gw:openai:" + model;
                            return mp3;
                        }
                    } catch (Exception e) {
                        lastErr = e;
                    }
                }
            }
            if (lastErr != null) throw lastErr;
            return null;
        }
        // R1 Docker 网关：配置全在容器侧管理，音箱端无需传引擎或凭据，仅在显式试听指定音色时透传 voice
        StringBuilder q = new StringBuilder();
        q.append(normUrl(baseUrl)).append("/tts?text=").append(URLEncoder.encode(text, "UTF-8"));
        String explicitVoice = nz(voiceOverride).isEmpty() ? "" : firstItem(voiceOverride, "");
        if (!explicitVoice.isEmpty()) q.append("&voice=").append(URLEncoder.encode(explicitVoice, "UTF-8"));
        String[] hdrOut = new String[]{""};
        byte[] mp3 = httpRequestBytes("POST", q.toString(), null, new byte[0], timeoutMs, "X-TTS-Engine", hdrOut);
        if (outEngine != null && outEngine.length > 0) {
            String e = nz(hdrOut[0]);
            outEngine[0] = e.isEmpty() ? "gw" : ("gw:" + e);
        }
        return mp3;
    }

    private static boolean tryPlayViaGatewayStream(
            String baseUrl, String text, String voiceOverride, int expectedGen,
            String[] outEngine, long[] outPrepareMs) {
        return tryPlayViaGatewayStream(baseUrl, text, voiceOverride, expectedGen, outEngine, outPrepareMs, null);
    }

    private static boolean tryPlayViaGatewayStream(
            String baseUrl, String text, String voiceOverride, int expectedGen,
            String[] outEngine, final long[] outPrepareMs, final Runnable onStart) {
        if (SPEECH_GEN.get() != expectedGen) return false;
        try {
            String base = normUrl(baseUrl);
            StringBuilder q = new StringBuilder();
            q.append(base).append("/tts_request?text=").append(URLEncoder.encode(text, "UTF-8"));
            String explicitVoice = nz(voiceOverride).isEmpty() ? "" : firstItem(voiceOverride, "");
            if (!explicitVoice.isEmpty()) q.append("&voice=").append(URLEncoder.encode(explicitVoice, "UTF-8"));
            final long t0 = monotonicMs();
            byte[] raw = httpRequestBytes("POST", q.toString(), null, new byte[0], 5000);
            if (raw == null || raw.length == 0) return false;
            JSONObject obj = new JSONObject(new String(raw, "UTF-8"));
            String sid = nz(obj.optString("id", ""));
            String eng = nz(obj.optString("engine", ""));
            if (outEngine != null && outEngine.length > 0) {
                outEngine[0] = eng.isEmpty() ? "gw" : ("gw:" + eng);
            }
            if (sid.isEmpty()) return false;
            String streamUrl = base + "/tts_stream?id=" + URLEncoder.encode(sid, "UTF-8");
            final long[] mpPrep = new long[]{0L};
            Runnable wrappedStart = new Runnable() {
                @Override
                public void run() {
                    if (outPrepareMs != null && outPrepareMs.length > 0) {
                        outPrepareMs[0] = Math.max(1L, monotonicMs() - t0);
                    }
                    if (onStart != null) onStart.run();
                }
            };
            boolean ok = playStreamUrl(streamUrl, expectedGen, mpPrep, wrappedStart);
            if (outPrepareMs != null && outPrepareMs.length > 0 && outPrepareMs[0] <= 0L) {
                outPrepareMs[0] = mpPrep[0] > 0L ? mpPrep[0] : Math.max(1L, monotonicMs() - t0);
            }
            return ok;
        } catch (Throwable t) {
            L.w("[gw] 单句流式 /tts_request 不可用或失败，回退 /tts: " + t.getMessage());
            return false;
        }
    }

    static JSONObject testSiliconFlow(Object ctx, JSONObject req) {
        if (ctx != null) ensurePrefsLoaded(ctx);
        JSONObject args = req != null ? req : J.obj();
        String rawSf = args.has("sf_key") ? args.optString("sf_key", "") : sfKey;
        String rawModel = args.has("asr_model") ? args.optString("asr_model", "") : asrModel;
        List<String> keys = splitMulti(rawSf);
        List<String> models = splitMulti(rawModel);
        if (models.isEmpty()) models = Collections.singletonList("FunAudioLLM/SenseVoiceSmall");

        JSONObject d = J.obj();
        J.put(d, "keyCount", Integer.valueOf(keys.size()));
        J.put(d, "modelCount", Integer.valueOf(models.size()));
        if (keys.isEmpty()) {
            return J.err("", "E_BAD_ARG", "请先填写至少 1 个硅基流动 API Key", d);
        }

        byte[] sampleWav = AsrProbeSampleData.getWav16k();
        int total = keys.size() * models.size();
        int okCnt = 0;
        long t0 = System.currentTimeMillis();
        String firstErr = "";
        String firstText = "";
        StringBuilder errs = new StringBuilder();
        for (int ki = 0; ki < keys.size(); ki++) {
            for (int mi = 0; mi < models.size(); mi++) {
                String m = models.get(mi);
                try {
                    String txt = transcribeSiliconFlowWith(sampleWav, keys.get(ki), m);
                    String clean = txt == null ? "" : txt.trim();
                    if (clean.isEmpty()) {
                        throw new java.io.IOException("真实语音测试未识别出文字");
                    }
                    if (firstText.isEmpty()) firstText = clean;
                    okCnt++;
                } catch (Throwable t) {
                    String em = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                    if (firstErr.isEmpty()) firstErr = em;
                    if (errs.length() > 0) errs.append("; ");
                    errs.append("Key#").append(ki + 1).append('[').append(m).append("]: ").append(em);
                }
            }
        }
        J.put(d, "okCount", Integer.valueOf(okCnt));
        J.put(d, "totalCount", Integer.valueOf(total));
        J.put(d, "latencyMs", Long.valueOf(Math.max(1L, System.currentTimeMillis() - t0)));
        J.put(d, "errors", errs.toString());
        if (!firstText.isEmpty()) J.put(d, "recognized", firstText);
        if (okCnt == 0) {
            return J.err("", "E_UPSTREAM", "硅基流动验证失败：" + firstErr, d);
        }
        J.put(d, "partial", Boolean.valueOf(okCnt < total));
        J.put(d, "note", okCnt == total
                ? ("真实语音识别通过（" + okCnt + "/" + total + " 组）：「" + firstText + "」")
                : ("部分通过（" + okCnt + "/" + total + "）：" + errs.toString()));
        return J.ok("", d);
    }

    static JSONObject testXunfei(Object ctx, JSONObject req) {
        if (ctx != null) ensurePrefsLoaded(ctx);
        JSONObject args = req != null ? req : J.obj();
        String rawId = args.has("app_id") ? args.optString("app_id", "") : xfAppId;
        String rawKey = args.has("api_key") ? args.optString("api_key", "") : xfApiKey;
        String rawSec = args.has("api_secret") ? args.optString("api_secret", "") : xfApiSecret;
        boolean checkAsr = !args.has("check_asr") || args.optBoolean("check_asr", true);
        boolean checkTts = !args.has("check_tts") || args.optBoolean("check_tts", true);
        if (!checkAsr && !checkTts) {
            checkAsr = true;
            checkTts = true;
        }
        String voice = firstItem(args.has("xf_voice") ? args.optString("xf_voice", "") : xfVoice, "xiaoyan");
        List<String[]> creds = splitXunfeiCredentials(rawId, rawKey, rawSec);

        JSONObject d = J.obj();
        J.put(d, "credCount", Integer.valueOf(creds.size()));
        if (creds.isEmpty()) {
            return J.err("", "E_BAD_ARG", "请填写完整的讯飞 AppID / APIKey / APISecret", d);
        }

        byte[] sampleWav = AsrProbeSampleData.getWav16k();
        int okCreds = 0;
        int asrOkCnt = 0;
        int ttsOkCnt = 0;
        long t0 = System.currentTimeMillis();
        StringBuilder details = new StringBuilder();
        String firstErr = "";
        String firstText = "";

        for (int ci = 0; ci < creds.size(); ci++) {
            String[] c = creds.get(ci);
            boolean asrOk = false;
            boolean ttsOk = false;
            String asrErr = "";
            String asrTxt = "";
            String ttsErr = "";
            if (checkAsr) {
                try {
                    String txt = XunfeiClient.transcribeIat(sampleWav, c[0], c[1], c[2], 8000);
                    asrTxt = txt == null ? "" : txt.trim();
                    if (asrTxt.isEmpty()) {
                        throw new java.io.IOException("真实语音测试未识别出文字");
                    }
                    if (firstText.isEmpty()) firstText = asrTxt;
                    asrOk = true;
                    asrOkCnt++;
                } catch (Throwable t) {
                    asrErr = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                }
            }
            if (checkTts) {
                try {
                    byte[] mp3 = XunfeiClient.synthesizeTts("测试", c[0], c[1], c[2], voice, 8000);
                    if (mp3 != null && mp3.length >= 64) {
                        ttsOk = true;
                        ttsOkCnt++;
                    } else {
                        ttsErr = "返回音频为空";
                    }
                } catch (Throwable t) {
                    ttsErr = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
                }
            }
            boolean pass = asrOk || ttsOk;
            if (pass) okCreds++;
            if (details.length() > 0) details.append("; ");
            details.append("第").append(ci + 1).append("组(");
            if (checkAsr) details.append("听写").append(asrOk ? ("✓「" + asrTxt + "」") : ("✗:" + asrErr));
            if (checkAsr && checkTts) details.append(" / ");
            if (checkTts) details.append("合成").append(ttsOk ? "✓" : "✗:" + ttsErr);
            details.append(")");
            if (!pass && firstErr.isEmpty()) {
                firstErr = !asrErr.isEmpty() ? asrErr : ttsErr;
            }
        }
        J.put(d, "okCount", Integer.valueOf(okCreds));
        J.put(d, "asrOkCount", Integer.valueOf(asrOkCnt));
        J.put(d, "ttsOkCount", Integer.valueOf(ttsOkCnt));
        if (!firstText.isEmpty()) J.put(d, "recognized", firstText);
        J.put(d, "latencyMs", Long.valueOf(Math.max(1L, System.currentTimeMillis() - t0)));
        J.put(d, "detail", details.toString());
        if (okCreds == 0) {
            return J.err("", "E_UPSTREAM", "讯飞密钥验证失败：" + (firstErr.isEmpty() ? details.toString() : firstErr), d);
        }
        J.put(d, "note", details.toString());
        return J.ok("", d);
    }

    static JSONObject testDoubao(Object ctx, JSONObject req) {
        if (ctx != null) ensurePrefsLoaded(ctx);
        JSONObject args = req != null ? req : J.obj();
        String rawId = args.has("doubao_app_id") ? args.optString("doubao_app_id", "") : doubaoAppId;
        String rawTok = args.has("doubao_token") ? args.optString("doubao_token", "") : doubaoToken;
        String asrRes = firstItem(args.has("doubao_asr_resource")
                ? args.optString("doubao_asr_resource", "") : doubaoAsrResource, DoubaoClient.DEFAULT_ASR_RESOURCE);
        String ttsRes = firstItem(args.has("doubao_tts_resource")
                ? args.optString("doubao_tts_resource", "") : doubaoTtsResource, DoubaoClient.DEFAULT_TTS_RESOURCE);
        String voice = firstItem(args.has("doubao_voice")
                ? args.optString("doubao_voice", "") : doubaoVoice, DoubaoClient.DEFAULT_VOICE);
        boolean checkAsr = !args.has("check_asr") || args.optBoolean("check_asr", true);
        boolean checkTts = !args.has("check_tts") || args.optBoolean("check_tts", true);
        if (!checkAsr && !checkTts) {
            checkAsr = true;
            checkTts = true;
        }
        List<String[]> creds = splitDoubaoCredentials(rawId, rawTok);
        if (creds.isEmpty()) {
            return J.err("", "E_BAD_ARG", "请先填写豆包 Access Token（及 AppID）");
        }
        if (creds.size() == 1) {
            String[] first = creds.get(0);
            return DoubaoClient.testCredentials(first[0], first[1], voice, asrRes, ttsRes, checkAsr, checkTts);
        }
        JSONObject d = J.obj();
        J.put(d, "credCount", Integer.valueOf(creds.size()));
        int okCreds = 0;
        long t0 = System.currentTimeMillis();
        StringBuilder details = new StringBuilder();
        String firstErr = "";
        for (int ci = 0; ci < creds.size(); ci++) {
            String[] c = creds.get(ci);
            JSONObject single = DoubaoClient.testCredentials(c[0], c[1], voice, asrRes, ttsRes, checkAsr, checkTts);
            boolean pass = single.optBoolean("ok", false);
            JSONObject sd = single.optJSONObject("data");
            String note = sd == null ? "" : nz(sd.optString("note", ""));
            if (pass) okCreds++;
            else if (firstErr.isEmpty()) firstErr = nz(single.optString("msg", note));
            if (details.length() > 0) details.append("; ");
            details.append("第").append(ci + 1).append("组(").append(note.isEmpty() ? (pass ? "通过" : "失败") : note).append(')');
        }
        J.put(d, "okCount", Integer.valueOf(okCreds));
        J.put(d, "partial", Boolean.valueOf(okCreds > 0 && okCreds < creds.size()));
        J.put(d, "latencyMs", Long.valueOf(Math.max(1L, System.currentTimeMillis() - t0)));
        J.put(d, "note", details.toString());
        if (okCreds == 0) {
            return J.err("", "E_UPSTREAM", firstErr.isEmpty() ? "豆包密钥验证失败" : firstErr, d);
        }
        return J.ok("", d);
    }

    private static String ackVoiceForEngine(String eng) {
        if ("gw".equals(eng)) return firstItem(gwTtsVoice, "alloy");
        if ("doubao".equals(eng)) return firstItem(doubaoVoice, DoubaoClient.DEFAULT_VOICE);
        if ("xf".equals(eng)) return firstItem(xfVoice, "xiaoyan");
        return firstItem(edgeVoice, EdgeTtsClient.DEFAULT_VOICE);
    }

    private static File ackCacheFile(File cacheDir, String eng, String voice) {
        String safeVoice = voice.replaceAll("[^A-Za-z0-9_-]", "_");
        return new File(cacheDir, "gw_ack_" + eng + "_" + safeVoice + ".mp3");
    }

    private static void playAck(final Object ctx) {
        if (ctx == null) return;
        final List<String> tts = effectiveTtsChain();
        if (tts.isEmpty() || "local".equals(tts.get(0))) return;
        File dir = (File) Ref.call(ctx, "getCacheDir");
        final File cacheDir = dir != null ? dir : new File("/data/local/tmp");
        for (int i = 0; i < tts.size(); i++) {
            String eng = tts.get(i);
            if ("local".equals(eng)) break;
            File cached = ackCacheFile(cacheDir, eng, ackVoiceForEngine(eng));
            if (cached.isFile() && cached.length() >= 64) {
                playMp3FileShort(cached);
                return;
            }
        }
        playLocalTtsWithWait("我在");
        ACK_EXEC.submit(new Runnable() {
            @Override
            public void run() {
                for (int i = 0; i < tts.size(); i++) {
                    String eng = tts.get(i);
                    if ("local".equals(eng)) break;
                    String voice = ackVoiceForEngine(eng);
                    File cached = ackCacheFile(cacheDir, eng, voice);
                    try {
                        byte[] mp3 = null;
                        if ("gw".equals(eng)) {
                            List<String> urls = splitMulti(gwUrl);
                            for (int ui = 0; ui < urls.size(); ui++) {
                                String base = urls.get(ui);
                                if (!"openai".equals(detectGatewayProtocol(base))) {
                                    try {
                                        mp3 = httpGetBytes(base + "/ack", null, 5000);
                                        if (mp3 != null && mp3.length >= 64) break;
                                    } catch (Throwable ignore) { }
                                }
                            }
                        }
                        if (mp3 == null || mp3.length < 64) {
                            mp3 = synthesizeOnlineTtsBytes(eng, "我在", voice, 8000);
                        }
                        if (mp3 != null && mp3.length >= 64) {
                            File tmp = new File(cached.getParentFile(), cached.getName() + ".tmp");
                            FileOutputStream fos = new FileOutputStream(tmp);
                            try { fos.write(mp3); } finally { fos.close(); }
                            tmp.renameTo(cached);
                            return;
                        }
                    } catch (Throwable ignore) { }
                }
            }
        });
    }

    /** 隔离 MediaPlayer 回调接口引用，避免纯 JVM 桌面测试加载 VoiceGateway 时触发 NoClassDefFoundError */
    private static final class MpWaitHelper {
        static void attach(MediaPlayer mp, final AtomicBoolean done, final AtomicBoolean failed, final Object lock) {
            mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer m) {
                    done.set(true);
                    synchronized (lock) { lock.notifyAll(); }
                }
            });
            mp.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer m, int what, int extra) {
                    if (failed != null) failed.set(true);
                    done.set(true);
                    synchronized (lock) { lock.notifyAll(); }
                    return true;
                }
            });
        }
    }

    private static void playMp3FileShort(File mp3File) {
        MediaPlayer mp = new MediaPlayer();
        final AtomicBoolean done = new AtomicBoolean(false);
        try {
            mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            MpWaitHelper.attach(mp, done, null, MP3_WAIT_LOCK);
            mp.setDataSource(mp3File.getAbsolutePath());
            mp.prepare();
            mp.start();
            long end = System.currentTimeMillis() + 1800L;
            synchronized (MP3_WAIT_LOCK) {
                while (!done.get() && System.currentTimeMillis() < end) {
                    MP3_WAIT_LOCK.wait(150L);
                }
            }
        } catch (Throwable ignore) {
        } finally {
            try { mp.stop(); } catch (Throwable ignore) { }
            try { mp.release(); } catch (Throwable ignore) { }
        }
    }

    // ==================== 引擎状态辅助 ====================

    private static void maybeStartLiveAsrSession(Object appCtx, long startMs) {
        abortLiveAsrSessions();
        if (!isActive(appCtx)) return;
        List<String> chain = effectiveAsrChain();
        if (chain.isEmpty()) return;
        String primary = chain.get(0);
        File dir = new File(Environment.getExternalStorageDirectory(), "unisound/record/asr");
        if ("doubao".equals(primary)) {
            if (!doubaoAsrStream) return;
            List<String[]> creds = splitDoubaoCredentials(doubaoAppId, doubaoToken);
            if (creds.isEmpty()) return;
            String[] p = creds.get(0);
            String resId = firstItem(doubaoAsrResource, DoubaoClient.DEFAULT_ASR_RESOURCE);
            activeDoubaoAsr = DoubaoClient.startLiveSession(p[0], p[1], resId, dir, startMs);
        } else if ("xf".equals(primary)) {
            if (!xfAsrStream) return;
            List<String[]> creds = splitXunfeiCredentials(xfAppId, xfApiKey, xfApiSecret);
            if (creds.isEmpty()) return;
            String[] p = creds.get(0);
            activeXunfeiAsr = XunfeiClient.startLiveSession(p[0], p[1], p[2], dir, startMs);
        } else if ("gw".equals(primary)) {
            if (!gwAsrStream) return;
            List<String> urls = orderedGatewayUrls(gwUrl);
            if (urls.isEmpty()) return;
            String base = urls.get(0);
            if ("openai".equals(detectGatewayProtocol(base))) return;
            activeGwAsrUrl = base;
            activeGwAsr = GatewayAsrStreamClient.startLiveSession(base, dir, startMs);
        }
    }

    private static void abortSoftVad() {
        AtomicBoolean ab = activeSoftVadAbort;
        activeSoftVadAbort = null;
        if (ab != null) ab.set(true);
    }

    private static void abortLiveAsrSessions() {
        abortSoftVad();
        DoubaoClient.StreamingSession ds = activeDoubaoAsr;
        activeDoubaoAsr = null;
        if (ds != null) ds.abort();
        XunfeiClient.StreamingSession xs = activeXunfeiAsr;
        activeXunfeiAsr = null;
        if (xs != null) xs.abort();
        GatewayAsrStreamClient.StreamingSession gs = activeGwAsr;
        activeGwAsr = null;
        activeGwAsrUrl = "";
        if (gs != null) gs.abort();
    }

    private static void reenterChat(final Object ctx, final Object light) {
        syntheticWakeup = true;
        factoryUtteranceHandled = false;
        inFollowUpTurn = true;
        asrRecordStartMs = 0L;
        asrRecordStopMs = 0L;
        lightWakeupLamp(ctx, light);
        maybeStartLiveAsrSession(lastCtx != null ? lastCtx : ctx, System.currentTimeMillis());
        postMain(new Runnable() {
            @Override
            public void run() {
                enterAsrSafe(ctx);
            }
        }, 250L);
    }

    private static void restoreWakeup(final Object ctx, final Object light) {
        abortLiveAsrSessions();
        sessionStartMs = 0L;
        asrRecordStartMs = 0L;
        asrRecordStopMs = 0L;
        inFollowUpTurn = false;
        factoryUtteranceHandled = false;
        final boolean needOffLamp = !nightLightEnabled || factoryLoadingLightOn;
        factoryLoadingLightOn = false;
        final Object resolvedLight = resolveLight(light, ctx);
        if (needOffLamp) {
            lightLamp(resolvedLight, false);
        }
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
                if (needOffLamp) {
                    lightLamp(resolvedLight, false);
                }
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

    private static void enterAsrSafe(final Object ctx) {
        if (ctx == null) return;
        try {
            if (asrRecordStartMs <= 0L) {
                asrRecordStartMs = monotonicMs();
            }
            abortSoftVad();
            final File recordDir = new File(Environment.getExternalStorageDirectory(), "unisound/record/asr");
            final Map<String, Long> preSnap = LivePcmTailer.snapshotPcmFiles(recordDir);
            final long startWallMs = System.currentTimeMillis();
            final int myGen = SPEECH_GEN.get();
            Method m = ctx.getClass().getMethod("enterASR");
            m.setAccessible(true);
            m.invoke(ctx);
            if (isActive(DevCfg.appContextRef())) {
                final int backSil = clampAsrBackSilMs(asrBackSilMs);
                activeSoftVadAbort = SoftVadWatcher.start(recordDir, preSnap, startWallMs, backSil,
                        new SoftVadWatcher.StopCallback() {
                            @Override
                            public void onSpeechEnd(int noiseFloor, int maxFrameRms, long speechMs, long silenceMs) {
                                if (SPEECH_GEN.get() != myGen || sessionStartMs == 0L || SESSION_BUSY.get()) {
                                    return;
                                }
                                L.i("[vad] 软VAD句尾判停 floor=" + noiseFloor + " maxRms=" + maxFrameRms
                                        + " speech=" + speechMs + "ms sil=" + silenceMs + "ms (th=" + backSil + "ms)");
                                postMain(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (SPEECH_GEN.get() != myGen || sessionStartMs == 0L || SESSION_BUSY.get()) {
                                            return;
                                        }
                                        stopAsrSafe(ctx);
                                        // 若原厂未及时回调 onASREventRecordingStop，180ms 后兜底收尾（减少无谓等待）
                                        postMain(new Runnable() {
                                            @Override
                                            public void run() {
                                                if (SPEECH_GEN.get() == myGen && sessionStartMs != 0L && !SESSION_BUSY.get()) {
                                                    onAsrSessionEnd(ctx, resolveLight(lastLight, ctx),
                                                            DevCfg.appContextRef(), "soft_vad");
                                                }
                                            }
                                        }, 180L);
                                    }
                                }, 0L);
                            }
                        });
            }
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

    static boolean isNightLightEnabled() {
        return nightLightEnabled;
    }

    static void suppressAllWakeupAndLoadingLights(Object ctx, Object light) {
        factoryLoadingLightOn = false;
        Object resolved = resolveLight(light, ctx != null ? ctx : lastCtx);
        if (resolved != null) {
            try { Ref.call(resolved, "onInterrupt"); } catch (Throwable ignore) { }
            try { Ref.call(resolved, "onTTSEnd"); } catch (Throwable ignore) { }
            try { Ref.call(resolved, "onRecognizeStop"); } catch (Throwable ignore) { }
        }
        Object c = resolveAndroidContext(ctx);
        if (c != null) {
            try {
                Class<?> plcCls = Class.forName("com.phicomm.speaker.device.custom.ipc.PhicommLightController");
                Object plc = plcCls.getConstructor(Class.forName("android.content.Context")).newInstance(c);
                plcCls.getMethod("turnOffLoadingLight").invoke(plc);
                plcCls.getMethod("turnOffALLWakeupLight").invoke(plc);
            } catch (Throwable ignore) { }
        }
    }

    static void setDormantLed(Object ctx, boolean on) {
        Object c = resolveAndroidContext(ctx);
        if (c == null) return;
        try {
            Class<?> plcCls = Class.forName("com.phicomm.speaker.device.custom.ipc.PhicommLightController");
            Object plc = plcCls.getConstructor(Class.forName("android.content.Context")).newInstance(c);
            plcCls.getMethod(on ? "turnOnDormantLight" : "turnOffDormantLight").invoke(plc);
        } catch (Throwable t) {
            L.w("[gw] 设置休眠灯效失败: " + t.getMessage());
        }
    }

    static void resumeWakeupAfterDormant(Object ctx) {
        Object c = ctx != null ? ctx : lastCtx;
        setDormantLed(c, false);
        enterWakeupSafe(c);
        PlaybackWakeupSync.triggerSoon(300L);
    }

    private static Object resolveAndroidContext(Object ctx) {
        if (ctx instanceof android.content.Context) return ctx;
        if (ctx != null) {
            try {
                Object ac = Ref.call(ctx, "androidContext");
                if (ac instanceof android.content.Context) return ac;
            } catch (Throwable ignore) { }
        }
        if (lastCtx instanceof android.content.Context) return lastCtx;
        if (lastCtx != null) {
            try {
                Object ac = Ref.call(lastCtx, "androidContext");
                if (ac instanceof android.content.Context) return ac;
            } catch (Throwable ignore) { }
        }
        return DevCfg.appContextRef();
    }

    static void lightWakeupLamp(Object ctx, Object light) {
        if (nightLightEnabled) {
            suppressAllWakeupAndLoadingLights(ctx, light);
            return;
        }
        Object resolved = resolveLight(light, ctx != null ? ctx : lastCtx);
        if (resolved == null) return;
        int angle = readWakeupAngle(ctx != null ? ctx : lastCtx);
        // 先关闭可能残留的加载呼吸灯，再按 DOA 声源方位角点亮单颗白色唤醒灯（原厂等待拾音状态）
        try { Ref.call(resolved, "onTTSEnd"); } catch (Throwable ignore) { }
        try { Ref.call(resolved, "onWakeupSuccess", Integer.valueOf(angle)); } catch (Throwable ignore) { }
    }

    private static int readWakeupAngle(Object ctx) {
        if (ctx != null) {
            try {
                Object eng = Ref.call(ctx, "engine");
                Object cfg = eng == null ? null : Ref.call(eng, "config");
                Class<?> optCls = Class.forName("com.unisound.vui.engine.ANTEngineOption");
                Object doaOpt = optCls.getField("ASR_FOURMIC_DOA_RESULT").get(null);
                if (cfg != null && doaOpt != null) {
                    Object val = cfg.getClass().getMethod("getOption", optCls).invoke(cfg, doaOpt);
                    if (val instanceof Number) {
                        int a = ((Number) val).intValue();
                        lastWakeupAngle = a;
                        return a;
                    }
                }
            } catch (Throwable ignore) { }
        }
        return lastWakeupAngle;
    }

    static void lightLamp(Object light, boolean on) {
        if (on && nightLightEnabled) {
            suppressAllWakeupAndLoadingLights(lastCtx, light);
            return;
        }
        light = resolveLight(light, lastCtx);
        if (light == null) return;
        if (on) {
            factoryLoadingLightOn = true;
            try { Ref.call(light, "onRecognizeStart"); } catch (Throwable ignore) { }
            return;
        }
        factoryLoadingLightOn = false;
        // PhicommLightListener 未覆写 onRecognizeStop（继承 SimpleLightListener 空实现），
        // 仅在 onInterrupt / onTTSEnd 里调用 turnOffLoadingLight() 关闭顶部闪烁呼吸灯。
        try { Ref.call(light, "onInterrupt"); } catch (Throwable ignore) { }
        try { Ref.call(light, "onRecognizeStop"); } catch (Throwable ignore) { }
    }

    static int getAsrMaxDurationSec() {
        return asrMaxDurationSec;
    }

    static int getAsrBackSilMs() {
        return asrBackSilMs;
    }

    static void applyPersistedAsrTimings(Object ctx) {
        ensurePrefsLoaded(ctx);
        EngineBridge eb = DevCfg.engineBridge();
        if (eb != null && eb.ready()) {
            eb.applyAsrMaxDuration(asrMaxDurationSec);
            eb.applyAsrBackSilMs(asrBackSilMs);
            L.i("[gw] 已下发 ASR 时长参数: max=" + asrMaxDurationSec + "s frontSil="
                    + EngineBridge.calcFrontSilTimeoutMs(asrMaxDurationSec) + "ms backSil=" + asrBackSilMs + "ms");
        }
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

    static synchronized void setAsrBackSilMs(Object ctx, int ms) {
        asrBackSilMs = clampAsrBackSilMs(ms);
        Object sp = prefsOf(ctx);
        if (sp != null) {
            try {
                Object ed = sp.getClass().getMethod("edit").invoke(sp);
                if (ed != null) {
                    ed.getClass().getMethod("putInt", String.class, int.class)
                            .invoke(ed, "asr_back_sil_ms", Integer.valueOf(asrBackSilMs));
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

    static int clampAsrBackSilMs(int ms) {
        if (ms < 400) return 400;
        if (ms > 5000) return 5000;
        return ms;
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
                postMain(new Runnable() {
                    @Override
                    public void run() {
                        if (sessionStartMs != 0L && !SESSION_BUSY.get()) {
                            onAsrSessionEnd(ctx, resolveLight(lastLight, ctx), DevCfg.appContextRef(), "watchdog");
                        }
                    }
                }, 1500L);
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

    /**
     * 自适应将原厂录音 PCM 归一化为 16kHz 单声道 16-bit PCM：
     * - 1 声道（~32 KB/s）：原厂已完成 AEC 输出，直接使用，避免错误按 4 声道抽样导致 4 倍速失真；
     * - 2 声道（~64 KB/s）：提取能量最高的声道；
     * - 4 声道（~128 KB/s）：提取能量最高的声道。
     */
    static byte[] normalizeMonoPcm(byte[] pcm, long durationMs) {
        if (pcm == null || pcm.length == 0) return new byte[0];
        if (durationMs > 0L) {
            long bytesPerSec = (pcm.length * 1000L) / Math.max(400L, durationMs);
            if (bytesPerSec < 48000L) {
                return pcm;
            }
            int channels = bytesPerSec >= 80000L ? 4 : 2;
            return extractBestChannel(pcm, channels);
        }
        int cachedCh = LivePcmTailer.cachedChannels();
        if (cachedCh == 1) return pcm;
        if (cachedCh == 2) return extractBestChannel(pcm, 2);
        if (cachedCh == 4) return extractBestChannel(pcm, 4);
        return pcm;
    }

    private static byte[] extractBestChannel(byte[] pcm, int channels) {
        int frameBytes = channels * 2;
        int frames = pcm.length / frameBytes;
        if (frames <= 0) {
            lastChannelStats = "";
            return pcm;
        }
        int bestCh = 0;
        int bestWinRms = -1;
        int bestGlobalRms = -1;
        StringBuilder sb = new StringBuilder();
        int winFrames = Math.min(frames, SILENT_WINDOW_SAMPLES);
        int innerStep = winFrames > 400 ? 4 : 1;
        for (int ch = 0; ch < channels; ch++) {
            double totalSumSq = 0.0;
            int totalCount = 0;
            int chMaxWinRms = 0;
            for (int start = 0; start < frames; start += winFrames) {
                int end = Math.min(frames, start + winFrames);
                int len = end - start;
                if (len < 160 && start > 0) break;
                double wSumSq = 0.0;
                int wCount = 0;
                for (int i = start; i < end; i += innerStep) {
                    int idx = i * frameBytes + ch * 2;
                    int lo = pcm[idx] & 0xFF;
                    int hi = pcm[idx + 1];
                    short s = (short) ((hi << 8) | lo);
                    double sq = (double) s * (double) s;
                    wSumSq += sq;
                    wCount++;
                    totalSumSq += sq;
                    totalCount++;
                }
                if (wCount > 0) {
                    int wRms = (int) Math.sqrt(wSumSq / wCount);
                    if (wRms > chMaxWinRms) chMaxWinRms = wRms;
                }
            }
            int globalRms = totalCount > 0 ? (int) Math.sqrt(totalSumSq / totalCount) : 0;
            if (sb.length() > 0) sb.append(',');
            sb.append("c").append(ch).append('=').append(globalRms).append('/').append(chMaxWinRms);
            if (chMaxWinRms > bestWinRms || (chMaxWinRms == bestWinRms && globalRms > bestGlobalRms)) {
                bestWinRms = chMaxWinRms;
                bestGlobalRms = globalRms;
                bestCh = ch;
            }
        }
        lastChannelStats = "bestCh=" + bestCh + " chRms=[" + sb + "]";
        byte[] out = new byte[frames * 2];
        for (int i = 0; i < frames; i++) {
            int src = i * frameBytes + bestCh * 2;
            out[i * 2] = pcm[src];
            out[i * 2 + 1] = pcm[src + 1];
        }
        return out;
    }

    static boolean isSilentPcm(int globalRms, int maxWinRms) {
        return globalRms < SILENT_RMS_THRESHOLD && maxWinRms < SILENT_WINDOW_RMS_THRESHOLD;
    }

    static boolean isSilentPcm(int globalRms, int maxWinRms, int peak) {
        return globalRms < SILENT_RMS_THRESHOLD
                && maxWinRms < SILENT_WINDOW_RMS_THRESHOLD
                && peak < SILENT_PEAK_THRESHOLD;
    }

    static int calcPcmRms(byte[] monoPcm) {
        if (monoPcm == null || monoPcm.length < 2) return 0;
        int samples = monoPcm.length / 2;
        int step = Math.max(1, samples / 2000);
        double sumSq = 0.0;
        int count = 0;
        for (int i = 0; i < samples; i += step) {
            int idx = i * 2;
            int lo = monoPcm[idx] & 0xFF;
            int hi = monoPcm[idx + 1];
            short s = (short) ((hi << 8) | lo);
            sumSq += (double) s * (double) s;
            count++;
        }
        return count > 0 ? (int) Math.sqrt(sumSq / count) : 0;
    }

    static int calcMaxWindowRms(byte[] monoPcm, int windowSamples) {
        if (monoPcm == null || monoPcm.length < 2) return 0;
        int samples = monoPcm.length / 2;
        int win = windowSamples <= 0 ? SILENT_WINDOW_SAMPLES : windowSamples;
        if (win > samples) win = samples;
        int step = win > 400 ? 4 : 1;
        int maxRms = 0;
        for (int start = 0; start < samples; start += win) {
            int end = Math.min(samples, start + win);
            if (end - start < 160 && start > 0) break;
            double sumSq = 0.0;
            int count = 0;
            for (int i = start; i < end; i += step) {
                int idx = i * 2;
                int lo = monoPcm[idx] & 0xFF;
                int hi = monoPcm[idx + 1];
                short s = (short) ((hi << 8) | lo);
                sumSq += (double) s * (double) s;
                count++;
            }
            if (count > 0) {
                int rms = (int) Math.sqrt(sumSq / count);
                if (rms > maxRms) maxRms = rms;
            }
        }
        return maxRms;
    }

    static int calcPeakAbs(byte[] monoPcm) {
        if (monoPcm == null || monoPcm.length < 2) return 0;
        int samples = monoPcm.length / 2;
        int step = samples > 8000 ? 2 : 1;
        int peak = 0;
        for (int i = 0; i < samples; i += step) {
            int idx = i * 2;
            int lo = monoPcm[idx] & 0xFF;
            int hi = monoPcm[idx + 1];
            short s = (short) ((hi << 8) | lo);
            int a = s == Short.MIN_VALUE ? 32768 : Math.abs((int) s);
            if (a > peak) peak = a;
        }
        return peak;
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

    private static String httpPostMultipart(String urlStr, byte[] wav, Map<String, String> headers, int timeoutMs) throws Exception {
        String boundary = "----R1GwBoundary" + System.currentTimeMillis();
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        if (conn instanceof javax.net.ssl.HttpsURLConnection) {
            ((javax.net.ssl.HttpsURLConnection) conn).setSSLSocketFactory(WsClient.tls12Factory());
        }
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
        ACTIVE_CONNS.add(conn);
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
            if (code < 200 || code >= 300) {
                conn.disconnect();
                throw new Exception("HTTP " + code + ": " + new String(resp, "UTF-8"));
            }
            return new String(resp, "UTF-8");
        } catch (Exception e) {
            conn.disconnect();
            throw e;
        } finally {
            ACTIVE_CONNS.remove(conn);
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
        return httpRequestBytes(method, urlStr, headers, body, timeoutMs, null, null);
    }

    private static byte[] httpRequestBytes(String method, String urlStr, Map<String, String> headers,
                                           byte[] body, int timeoutMs,
                                           String captureHeaderName, String[] outHeaderVal) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        if (conn instanceof javax.net.ssl.HttpsURLConnection) {
            ((javax.net.ssl.HttpsURLConnection) conn).setSSLSocketFactory(WsClient.tls12Factory());
        }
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
        ACTIVE_CONNS.add(conn);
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
            if (captureHeaderName != null && outHeaderVal != null && outHeaderVal.length > 0) {
                String hv = conn.getHeaderField(captureHeaderName);
                outHeaderVal[0] = hv == null ? "" : hv.trim();
            }
            if (code < 200 || code >= 300) {
                String snippet = resp.length > 0 ? new String(resp, 0, Math.min(resp.length, 160), "UTF-8") : "";
                conn.disconnect();
                throw new HttpStatusException(code, snippet);
            }
            return resp;
        } catch (Exception e) {
            conn.disconnect();
            throw e;
        } finally {
            ACTIVE_CONNS.remove(conn);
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
        SPEECH_GEN.incrementAndGet();
        abortActiveConnections();
        notifyLocalTtsFinished();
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
        lastUserPaused = userPaused;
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
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignore) { }
            return null;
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

    static String normUrlList(String raw) {
        List<String> items = splitMulti(raw);
        List<String> normed = new ArrayList<String>(items.size());
        for (int i = 0; i < items.size(); i++) {
            String u = normUrl(items.get(i));
            if (!u.isEmpty()) normed.add(u);
        }
        return joinList(normed);
    }

    static List<String> splitMulti(String raw) {
        List<String> rawList = splitMultiKeepDups(raw);
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<String>(rawList);
        return new ArrayList<String>(set);
    }

    static List<String> splitMultiKeepDups(String raw) {
        List<String> out = new ArrayList<String>();
        if (raw == null) return out;
        String[] parts = raw.split("[,;，；\\r\\n]+");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i].trim();
            if (!p.isEmpty()) out.add(p);
        }
        return out;
    }

    static String firstItem(String raw, String fallback) {
        List<String> ls = splitMulti(raw);
        return ls.isEmpty() ? fallback : ls.get(0);
    }

    static String joinList(List<String> items) {
        if (items == null || items.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(items.get(i));
        }
        return sb.toString();
    }

    static List<String> parseChain(String raw, String fallbackCsv, String[] allowed) {
        List<String> items = splitMulti(raw);
        if (items.isEmpty() && fallbackCsv != null && !fallbackCsv.isEmpty()) {
            items = splitMulti(fallbackCsv);
        }
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < items.size(); i++) {
            String token = items.get(i).toLowerCase(java.util.Locale.ROOT);
            if ("gateway_sf".equals(token)) token = "sf_direct";
            for (int j = 0; j < allowed.length; j++) {
                if (allowed[j].equals(token) && !out.contains(token)) {
                    out.add(token);
                    break;
                }
            }
        }
        return out;
    }

    static List<String[]> splitXunfeiCredentials(String appIdsRaw, String keysRaw, String secretsRaw) {
        List<String> ids = splitMultiKeepDups(appIdsRaw);
        List<String> keys = splitMultiKeepDups(keysRaw);
        List<String> secs = splitMultiKeepDups(secretsRaw);
        List<String[]> out = new ArrayList<String[]>();
        if (ids.isEmpty() || keys.isEmpty() || secs.isEmpty()) return out;
        int n = Math.max(ids.size(), Math.max(keys.size(), secs.size()));
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (int i = 0; i < n; i++) {
            String id = ids.get(Math.min(i, ids.size() - 1));
            String k = keys.get(Math.min(i, keys.size() - 1));
            String s = secs.get(Math.min(i, secs.size() - 1));
            String sig = id + "\n" + k + "\n" + s;
            if (!id.isEmpty() && !k.isEmpty() && !s.isEmpty() && seen.add(sig)) {
                out.add(new String[]{id, k, s});
            }
        }
        return out;
    }

    static List<String[]> splitDoubaoCredentials(String appIdsRaw, String tokensRaw) {
        List<String> ids = splitMultiKeepDups(appIdsRaw);
        List<String> toks = splitMultiKeepDups(tokensRaw);
        List<String[]> out = new ArrayList<String[]>();
        if (toks.isEmpty()) return out;
        int n = Math.max(toks.size(), ids.isEmpty() ? 1 : ids.size());
        java.util.Set<String> seen = new java.util.HashSet<String>();
        for (int i = 0; i < n; i++) {
            String aid = ids.isEmpty() ? "" : ids.get(Math.min(i, ids.size() - 1));
            String tk = toks.get(Math.min(i, toks.size() - 1));
            String sig = aid + "\n" + tk;
            if (!tk.isEmpty() && seen.add(sig)) {
                out.add(new String[]{aid, tk});
            }
        }
        return out;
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
