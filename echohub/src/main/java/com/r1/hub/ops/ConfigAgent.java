package com.r1.hub.ops;

import com.r1.hub.Hub;
import com.r1.hub.J;
import com.r1.hub.L;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
/**
 * 自建配置存储（config.json）。
 *
 * ── 为什么需要它 ──────────────────────────────────────────────
 *   原厂 SharedPreferences 里只有 wakeupkeys / onlinewakeup 等 7 个文件，
 *   且值是引擎私有格式，放不下「语音网关地址」「AI Key」这类自定义配置。
 *   WebUI 之前写的 cfg.get / cfg.set 是发给 device 侧 18080 的，
 *   但那边只认自己白名单里的 sp 文件名 → 一律 E_FORBIDDEN，
 *   于是所有设置页填了等于没填（这就是"开关没保留"的根因）。
 *
 *   本类在 player 进程里维护一份自己的 config.json，
 *   与设备固件配置完全隔离：不改 SP、不碰原厂文件、卸载包即消失。
 *
 * ── 存储格式 ─────────────────────────────────────────────────
 *   {"gw.enabled":true, "gw.url":"http://...", "ai.enabled":false, ...}
 *   扁平 KV，值只允许 String / Boolean / Number。
 *
 * ── op 契约（WebUI 与 App 共用）──────────────────────────────
 *   cfg.list  {}                    → {"values":{...all...}, "schema":{...}}
 *   cfg.get   {"key":"gw.url"}      → {"key":"gw.url","value":...}
 *             {"prefix":"gw."}      → {"values":{"gw.url":...,"gw.enabled":...}}
 *   cfg.set   {"key":"gw.url","value":"..."}  或  {"values":{...批量...}}
 *   cfg.reset {"key":"gw.url"}     或不带 key 全部重置
 *
 *   注意：这里注册的是 cfg.* 的**精确 handler**，优先级高于 DevProxy 的
 *   cfg. 前缀路由（OpRouter 先走精确匹配），所以不会再去打 18080。
 *   想访问原厂 sp 的话保留 cfg.sp.* 这类前缀（见下）。
 */
public final class ConfigAgent {

    private static final String FILE_NAME = "config.json";

    /** 已知配置项的定义：key → 默认值。不在表里的 key 一律拒绝写入 */
    private static final Map<String, Object> DEFAULTS = new HashMap<String, Object>();

    static {
        // ---- 语音网关（用户重点关心：必须有总开关）----
        // ★ 字段名对齐老汪面板 /xf_config 的入参（gw_url / sf_key / edge_voice /
        //   xf_voice / tts_engine / chat_rounds），这样"复刻"是逐字段对齐的，
        //   以后要接老汪那套后端也不用改前端。
        DEFAULTS.put("gw.enabled", Boolean.FALSE);
        DEFAULTS.put("gw.mode", "direct_ai");                    // direct_ai | gateway | xiaoai
        DEFAULTS.put("gw.asrChain", "");                         // 逗号分隔: unisound,gw,doubao,sf_direct,xf
        DEFAULTS.put("gw.ttsChain", "");                         // 逗号分隔: local,gw,doubao,edge,xf
        DEFAULTS.put("gw.url", "");
        DEFAULTS.put("gw.gatewayFormat", "auto");                // auto | r1_gateway | openai
        DEFAULTS.put("gw.gatewayApiKey", "");                    // OpenAI 兼容网关可选 Bearer Key
        DEFAULTS.put("gw.gatewayAsrModel", "whisper-1");         // OpenAI 兼容 /v1/audio/transcriptions model
        DEFAULTS.put("gw.gatewayTtsModel", "tts-1");             // OpenAI 兼容 /v1/audio/speech model
        DEFAULTS.put("gw.gatewayTtsVoice", "alloy");             // OpenAI 兼容 /v1/audio/speech voice
        DEFAULTS.put("gw.llmRoute", "device");                   // device (本地NLU+直连LLM) | gateway (网关/nlu转交)
        DEFAULTS.put("gw.asrModel", "FunAudioLLM/SenseVoiceSmall");
        DEFAULTS.put("gw.doubaoAppId", "");
        DEFAULTS.put("gw.doubaoToken", "");
        DEFAULTS.put("gw.doubaoVoice", "zh_female_vv_uranus_bigtts");
        DEFAULTS.put("gw.doubaoAsrResource", "volc.seedasr.sauc.duration");
        DEFAULTS.put("gw.doubaoTtsResource", "seed-tts-2.0");
        DEFAULTS.put("gw.doubaoAsrStream", Boolean.TRUE);
        DEFAULTS.put("gw.xfAsrStream", Boolean.TRUE);
        DEFAULTS.put("gw.asrStream", Boolean.TRUE);
        DEFAULTS.put("gw.ttsStream", Boolean.TRUE);
        DEFAULTS.put("gw.edgeVoice", "zh-CN-XiaoxiaoNeural");   // = edge_voice
        DEFAULTS.put("gw.xfVoice", "");                          // = xf_voice（空=小燕）
        DEFAULTS.put("gw.ttsEngine", "edge");                    // = tts_engine：doubao|edge|xf
        DEFAULTS.put("gw.chatRounds", Integer.valueOf(5));       // = chat_rounds
        DEFAULTS.put("gw.sfKey", "");                            // = sf_key（硅基流动）
        DEFAULTS.put("gw.xfAppId", "");                          // = app_id
        DEFAULTS.put("gw.xfApiKey", "");                         // = api_key
        DEFAULTS.put("gw.xfApiSecret", "");                      // = api_secret

        // ---- AI 大模型 ----
        DEFAULTS.put("ai.enabled", Boolean.FALSE);
        DEFAULTS.put("ai.stream", Boolean.TRUE);                 // 流式思考 + 分句并发 TTS
        DEFAULTS.put("ai.engineMode", "api");        // api | xiaoai（小爱集成）
        DEFAULTS.put("ai.provider", "");             // 老汪 ai_provider（openai/ollama/…）
        DEFAULTS.put("ai.baseUrl", "");
        DEFAULTS.put("ai.apiKey", "");
        DEFAULTS.put("ai.model", "deepseek-chat");
        DEFAULTS.put("ai.maxTokens", Integer.valueOf(1024));
        DEFAULTS.put("ai.temperature", "0.7");
        DEFAULTS.put("ai.prompt", "用口语回答，100 字以内");
        /* 备用模型：主模型 429/超时/故障时自动切换（老汪同名四件套） */
        DEFAULTS.put("ai.backupEnabled", Boolean.FALSE);
        DEFAULTS.put("ai.backupBaseUrl", "");
        DEFAULTS.put("ai.backupApiKey", "");
        DEFAULTS.put("ai.backupModel", "");

        // ---- 唤醒与音色 ----
        DEFAULTS.put("voice.wakeupWord", "");
        /* 原厂发音人（CustomApiManager.processSwitchTTSSpeaker）：
         * 只缓存"我们上次下发成功的值"，真正的生效值读原厂 SP
         * unicar_user_settings/ttsModelType。原厂默认 SWEET（萱萱）。 */
        DEFAULTS.put("voice.factorySpeaker", "");
        /* 唤醒灵敏度：老汪是 1 位小数的阈值偏移（0.0/1.5/3.0/4.5/-1.5），
         * 存字符串，避免整数化把 1.5 变成 1。 */
        DEFAULTS.put("voice.wakeupSens", "0");
        DEFAULTS.put("voice.ttsVoice", "zh-CN-XiaoxiaoNeural");
        DEFAULTS.put("voice.ttsVoiceCustom", "");
        /* 语速/音调：老汪「声音与休眠」卡是 0-100 的整数档，
         * 出厂默认 70 / 50（原厂自定义 TTS 的标定值），不是 1.0 倍速。 */
        DEFAULTS.put("voice.ttsSpeed", Integer.valueOf(70));
        DEFAULTS.put("voice.ttsPitch", Integer.valueOf(50));
        DEFAULTS.put("voice.ttsEngine", "edge");     // edge | xf
        DEFAULTS.put("voice.xfVoice", "");           // 讯飞发音人：空=小燕
        DEFAULTS.put("voice.chatRounds", Integer.valueOf(5));

        // ---- 音源 ----
        /* 在线音乐总模式：device（扫码直登）| docker_split（分平台多容器）| docker_agg（聚合音乐 API：go-music-api 或落雪 lxserver） */
        DEFAULTS.put("music.online.mode", "device");
        DEFAULTS.put("music.agg.provider", "gomusic"); // gomusic | lxserver
        DEFAULTS.put("music.agg.api", "");
        DEFAULTS.put("music.agg.user", "");
        DEFAULTS.put("music.agg.token", "");
        DEFAULTS.put("music.agg.sources", "");
        DEFAULTS.put("music.agg.quality", "auto");
        DEFAULTS.put("music.local.enabled", Boolean.FALSE);
        DEFAULTS.put("music.netease.enabled", Boolean.FALSE);
        DEFAULTS.put("music.qq.enabled", Boolean.FALSE);
        DEFAULTS.put("music.kuwo.enabled", Boolean.TRUE);
        DEFAULTS.put("music.local.url", "");
        DEFAULTS.put("music.local.user", "");
        DEFAULTS.put("music.local.pass", "");
        DEFAULTS.put("music.netease.api", "");
        DEFAULTS.put("music.qq.api", "");
        DEFAULTS.put("music.kuwo.api", "");
        DEFAULTS.put("music.netease.mode", "device");
        DEFAULTS.put("music.qq.mode", "device");
        DEFAULTS.put("music.kuwo.mode", "device");
        DEFAULTS.put("music.netease.cookie", "");
        DEFAULTS.put("music.qq.cookie", "");
        DEFAULTS.put("music.kuwo.cookie", "");
        DEFAULTS.put("music.kugou.cookie", "");
        DEFAULTS.put("music.soda.cookie", "");
        DEFAULTS.put("music.bilibili.cookie", "");
        /* 登录态展示用（直登 / Docker 多容器 / 聚合 API 扫码成功后回填） */
        DEFAULTS.put("auth.netease.nick", "");
        DEFAULTS.put("auth.netease.uid", "");
        DEFAULTS.put("auth.qq.nick", "");
        DEFAULTS.put("auth.qq.uid", "");
        DEFAULTS.put("auth.kuwo.nick", "");
        DEFAULTS.put("auth.kuwo.uid", "");
        DEFAULTS.put("auth.kugou.nick", "");
        DEFAULTS.put("auth.kugou.uid", "");
        DEFAULTS.put("auth.soda.nick", "");
        DEFAULTS.put("auth.soda.uid", "");
        DEFAULTS.put("auth.bilibili.nick", "");
        DEFAULTS.put("auth.bilibili.uid", "");
        /* 转码码率：FLAC 等无损转 MP3 时生效（R1 不能直放 FLAC） */
        DEFAULTS.put("music.local.bitrate", "192");
        /* 音源优先级：逗号分隔的 id 列表，靠前优先。
         * 与老汪面板 /save_config?music_order=qq,netease,navidrome 同构，
         * UI 上是「音乐源配置（拖动排序）」那张卡，拖动改的就是它。 */
        DEFAULTS.put("music.order", "netease,qq,kuwo,navidrome");

        // ---- 有声书（喜马拉雅内置直连，零 Docker 依赖，对齐蜻蜓 FM） ----
        DEFAULTS.put("book.enabled", Boolean.TRUE);
        DEFAULTS.put("book.source", "ximalaya");
        DEFAULTS.put("book.cookie", "");
        DEFAULTS.put("auth.ximalaya.nick", "");
        DEFAULTS.put("auth.ximalaya.uid", "");
        DEFAULTS.put("book.url", "");
        DEFAULTS.put("book.autoplayNext", Boolean.TRUE);
        DEFAULTS.put("book.resume", Boolean.TRUE);
        DEFAULTS.put("book.lastAlbumId", "");
        DEFAULTS.put("book.lastAlbum", "");
        DEFAULTS.put("book.lastEpIndex", Integer.valueOf(0));
        DEFAULTS.put("book.lastEpTitle", "");
        DEFAULTS.put("book.lastUrl", "");
        DEFAULTS.put("book.lastPosMs", Long.valueOf(0L));

        // ---- 在线电台 FM（蜻蜓 FM + 自定义电台清单） ----
        DEFAULTS.put("fm.enabled", Boolean.TRUE);
        DEFAULTS.put("fm.source", "qingting");
        DEFAULTS.put("fm.cookie", "");
        DEFAULTS.put("auth.qingting.nick", "");
        DEFAULTS.put("auth.qingting.uid", "");
        DEFAULTS.put("fm.stations", "");

        // ---- 智能家居 ----
        DEFAULTS.put("ha.enabled", Boolean.FALSE);
        DEFAULTS.put("ha.url", "");
        DEFAULTS.put("ha.token", "");
        /* HA 对话代理 ID（conversation.ollama_conversation 这类，留空用 HA 默认） */
        DEFAULTS.put("ha.agent", "");

        // ---- 天气 ----
        DEFAULTS.put("weather.enabled", Boolean.FALSE);
        DEFAULTS.put("weather.url", "https://devapi.qweather.com");
        DEFAULTS.put("weather.key", "");
        DEFAULTS.put("weather.kid", "");
        DEFAULTS.put("weather.projectId", "");
        DEFAULTS.put("weather.iss", "");
        DEFAULTS.put("weather.privateKey", "");
        DEFAULTS.put("weather.privateKeyPath", "");
        /* 默认地点：语音问「明天天气」且没带城市名时用（老汪 qw_city） */
        DEFAULTS.put("weather.city", "");

        // ---- 灯光默认参数（原厂逻辑：默认仅在播放音乐时点亮底部 15 颗氛围灯）----
        DEFAULTS.put("light.enabled", Boolean.FALSE);
        DEFAULTS.put("light.musicOnly", Boolean.TRUE);
        DEFAULTS.put("light.effect", "mono");
        DEFAULTS.put("light.color", "#4C8DFF");
        DEFAULTS.put("light.brightness", Integer.valueOf(80));
        DEFAULTS.put("light.speed", Integer.valueOf(50));
        DEFAULTS.put("light.scale", Integer.valueOf(0));
        // ---- 纯夜灯模式 ----
        DEFAULTS.put("light.night.enabled", Boolean.FALSE);
        DEFAULTS.put("light.night.part", "both"); // both | top | bottom
        DEFAULTS.put("light.night.color", "#FF8C1A");
        DEFAULTS.put("light.night.brightness", Integer.valueOf(30));
        // ---- 独立闹钟音量（0=沿用当前媒体音量；1..100=响铃时临时调整并在结束时还原） ----
        DEFAULTS.put("alarm.volume", Integer.valueOf(60));

        // ---- 投放服务（开关位，实际切换由 cast.* op 执行）----
        DEFAULTS.put("cast.dlna", Boolean.FALSE);
        DEFAULTS.put("cast.airplay", Boolean.FALSE);
        DEFAULTS.put("cast.miplay", Boolean.FALSE);
        DEFAULTS.put("cast.keepAlive", Boolean.FALSE);

        // ---- 音效开关位 ----
        DEFAULTS.put("sound.eq.enabled", Boolean.FALSE);
        DEFAULTS.put("sound.eq.preset", "");
        DEFAULTS.put("sound.bass.enabled", Boolean.FALSE);
        DEFAULTS.put("sound.bass.strength", Integer.valueOf(500));
        DEFAULTS.put("sound.loudness.enabled", Boolean.FALSE);
        DEFAULTS.put("sound.loudness.gain", Integer.valueOf(600));

        // ---- 蓝牙开关位（实际切换由 bt.enable 执行）----
        DEFAULTS.put("bt.enabled", Boolean.FALSE);

        // ---- 设备与定时守护 ----
        DEFAULTS.put("device.name", "");
        DEFAULTS.put("device.autoRestart.enabled", Boolean.FALSE);
        DEFAULTS.put("device.autoRestart.time", "03:00");
        DEFAULTS.put("device.muteBootSound", Boolean.FALSE);
        DEFAULTS.put("voice.asrMaxDuration", Integer.valueOf(25));
        DEFAULTS.put("voice.asrBackSilMs", Integer.valueOf(800));
        DEFAULTS.put("voice.xiaoaiEnabled", Boolean.FALSE);
        DEFAULTS.put("voice.timeReport.enabled", Boolean.FALSE);
        DEFAULTS.put("voice.timeReport.hour", Boolean.TRUE);
        DEFAULTS.put("voice.timeReport.halfHour", Boolean.FALSE);
        DEFAULTS.put("voice.timeReport.time12h", Boolean.FALSE);
        DEFAULTS.put("voice.timeReport.startTime", "08:00");
        DEFAULTS.put("voice.timeReport.endTime", "22:00");
    }

    /** 值类型白名单：只允许这三种，防止塞嵌套对象把文件写坏 */
    private static final Set<String> NUMERIC_KEYS = new HashSet<String>(Arrays.asList(
            "light.brightness", "light.speed",
            /* 下面这几项由前端以字符串提交（input 框），必须是整数值，
             * 放进 NUMERIC_KEYS 才能把 "0.7abc" 这种直接挡在落盘之前。 */
            "voice.ttsPitch", "ai.maxTokens", "voice.ttsSpeed", "voice.asrMaxDuration", "voice.asrBackSilMs"));

    private static final Object LOCK = new Object();
    private static JSONObject cache = null;

    private ConfigAgent() { }

    // ---------------- 落盘 / 载入 ----------------

    private static File file() {
        File dir = Hub.filesDir();
        if (dir == null) {
            File tmp = new File(System.getProperty("java.io.tmpdir", "/tmp"), "r1_hub");
            if (!tmp.exists()) tmp.mkdirs();
            return new File(tmp, FILE_NAME);
        }
        return new File(dir, FILE_NAME);
    }

    private static JSONObject load() {
        if (cache != null) return cache;
        JSONObject o = new JSONObject();
        File f = file();
        if (f.exists()) {
            FileInputStream in = null;
            try {
                in = new FileInputStream(f);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                JSONObject raw = new JSONObject(new String(bos.toByteArray(), "UTF-8"));
                java.util.Iterator<String> it = raw.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = raw.opt(k);
                    if (v != null && !(v instanceof JSONObject) && !(v instanceof org.json.JSONArray)) {
                        o.put(k, v);
                    }
                }
            } catch (Throwable t) {
                // 文件坏了不能让整个 Hub 起不来：备份后从默认值重来
                L.w("config.json 解析失败，将丢弃: " + t.getMessage());
                try { f.renameTo(new File(f.getPath() + ".broken")); } catch (Throwable ignore) { }
            } finally {
                close(in);
            }
        }
        cache = o;
        return cache;
    }

    private static void close(FileInputStream in) {
        if (in != null) try { in.close(); } catch (IOException ignore) { }
    }

    /** 原子写：先更新内存缓存，再写 .tmp 并 rename，避免掉电写坏 */
    private static synchronized void save(JSONObject o) {
        cache = o;
        File f = file();
        if (f.getParentFile() != null && !f.getParentFile().exists()) {
            f.getParentFile().mkdirs();
        }
        File tmp = new File(f.getPath() + ".tmp");
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(tmp);
            out.write(o.toString().getBytes("UTF-8"));
            out.flush();
            out.getFD().sync();
            out.close();
            out = null;
            if (!tmp.renameTo(f)) {
                // 某些文件系统 rename 覆盖会失败，退回直接写
                if (f.exists() && !f.delete()) {
                    L.w("config.json 删除失败");
                }
                if (!tmp.renameTo(f)) L.w("config.json rename 失败");
            }
        } catch (Throwable t) {
            L.w("config.json 写入失败: " + t.getMessage());
        } finally {
            if (out != null) try { out.close(); } catch (IOException ignore) { }
        }
    }

    // ---------------- 读 ----------------

    public static Object get(String key) {
        if (key == null || key.length() == 0) return null;
        synchronized (LOCK) {
            JSONObject o = load();
            if (o.has(key)) return o.opt(key);
            return DEFAULTS.get(key);
        }
    }

    public static boolean getBool(String key) {
        Object v = get(key);
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        if (v instanceof String) return "true".equalsIgnoreCase((String) v) || "1".equals(v);
        return false;
    }

    public static String getStr(String key) {
        Object v = get(key);
        return v == null ? "" : String.valueOf(v);
    }

    public static String str(String key, String def) {
        String s = getStr(key);
        return (s == null || s.length() == 0) ? def : s;
    }

    public static int getInt(String key, int def) {
        Object v = get(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return Integer.parseInt((String) v); } catch (Throwable ignore) { }
        }
        return def;
    }

    /** 全量快照：默认值打底，再覆盖已保存的值。前端拿到的永远是完整对象 */
    public static JSONObject snapshot() {
        JSONObject out = new JSONObject();
        synchronized (LOCK) {
            for (Map.Entry<String, Object> e : DEFAULTS.entrySet()) {
                try { out.put(e.getKey(), e.getValue()); } catch (Throwable ignore) { }
            }
            JSONObject o = load();
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = o.opt(k);
                if (v == null) continue;
                try { out.put(k, v); } catch (Throwable ignore) { }
            }
        }
        return out;
    }

    /** 按前缀取子集，如 prefix="gw." 只返回语音网关那几项 */
    public static JSONObject snapshotPrefix(String prefix) {
        JSONObject all = snapshot();
        if (prefix == null || prefix.length() == 0) return all;
        JSONObject out = new JSONObject();
        java.util.Iterator<String> it = all.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (k.startsWith(prefix)) {
                try { out.put(k, all.opt(k)); } catch (Throwable ignore) { }
            }
        }
        return out;
    }

    // ---------------- 写 ----------------

    /**
     * 写一个 key。
     * @return null 表示成功；非 null 是错误码
     */
    public static String set(String key, Object value) {
        if (key == null || key.length() == 0) return "E_BAD_ARG";
        if (!DEFAULTS.containsKey(key)) return "E_UNKNOWN_KEY";

        synchronized (LOCK) {
            JSONObject o = load();
            // 拷一份再改，失败时原对象不受污染
            JSONObject next = new JSONObject();
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                try { next.put(k, o.opt(k)); } catch (Throwable ignore) { }
            }
            String err = putNormalized(next, key, value);
            if (err != null) return err;
            save(next);
        }
        if (needsDeviceSync(key)) syncToDeviceAsync();
        return null;
    }

    /** 批量写：任一 key 非法则整体不落盘（要么全成功要么全不动） */
    public static String setAll(JSONObject values) {
        if (values == null) return "E_BAD_ARG";
        boolean needSync = false;
        synchronized (LOCK) {
            // 1) 先全部校验，不碰存储
            java.util.List<String> keys = new java.util.ArrayList<String>();
            java.util.Iterator<String> it = values.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (!DEFAULTS.containsKey(k)) return "E_UNKNOWN_KEY:" + k;
                keys.add(k);
                if (needsDeviceSync(k)) needSync = true;
            }
            // 2) 备份当前快照，逐项写入内存副本
            JSONObject o = load();
            JSONObject next = new JSONObject();
            java.util.Iterator<String> oit = o.keys();
            while (oit.hasNext()) {
                String k = oit.next();
                try { next.put(k, o.opt(k)); } catch (Throwable ignore) { }
            }
            for (int i = 0; i < keys.size(); i++) {
                String k = keys.get(i);
                String err = putNormalized(next, k, values.opt(k));
                if (err != null) return err;   // 此时还没落盘，天然"整体不动"
            }
            // 3) 一次性落盘
            save(next);
        }
        if (needSync) syncToDeviceAsync();
        return null;
    }

    /**
     * 把 value 归一化后写进给定 JSONObject（不落盘）。
     * set / setAll 共用，避免两处校验逻辑漂移。
     */
    private static String putNormalized(JSONObject target, String key, Object value) {
        Object v;
        if (NUMERIC_KEYS.contains(key)) {
            int n;
            if (value instanceof Number) n = ((Number) value).intValue();
            else {
                try { n = Integer.parseInt(String.valueOf(value)); }
                catch (Throwable t) { return "E_BAD_ARG"; }
            }
            if ("light.brightness".equals(key)) {
                if (n < 0) n = 0;
                if (n > 100) n = 100;
            } else if ("voice.ttsPitch".equals(key)) {
                if (n < 0) n = 0;
                if (n > 100) n = 100;
            } else if ("ai.maxTokens".equals(key)) {
                if (n < 64) n = 64;
                if (n > 8192) n = 8192;
            } else if ("voice.asrMaxDuration".equals(key)) {
                if (n < 1) n = 1;
                if (n > 30) n = 30;
            } else if ("voice.asrBackSilMs".equals(key)) {
                if (n < 400) n = 400;
                if (n > 5000) n = 5000;
            } else {
                if (n < 1) n = 1;
                if (n > 100) n = 100;
            }
            v = Integer.valueOf(n);
        } else if (value instanceof Boolean) {
            v = value;
        } else if (value instanceof Number) {
            v = value;
        } else {
            String s = value == null ? "" : String.valueOf(value);
            int maxLen = (key.endsWith(".cookie") || "music.agg.token".equals(key))
                    ? 16384
                    : ("weather.privateKey".equals(key) ? 4096 : 2000);
            if (s.length() > maxLen) return "E_TOO_LONG";
            v = s;
        }
        try { target.put(key, v); } catch (Throwable t) { return "E_BAD_ARG"; }
        return null;
    }

    // ---------------- op 注册 ----------------

    public static void install(OpRouter r) {
        r.register("cfg.list", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject out = J.obj();
                J.put(out, "values", snapshot());
                J.put(out, "count", DEFAULTS.size());
                return J.ok("", out);
            }
        });

        r.register("cfg.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String name = args.optString("name", "");
                if (name.length() > 0) {
                    // ★ 带了 name = 想读**原厂 SharedPreferences**（wakeupkeys 等），
                    //   这是我们自己的配置文件之外的东西，必须交回 DevProxy。
                    //   精确 op 会压过 DevProxy 的 cfg. 前缀，所以这里必须显式转发，
                    //   否则原厂 SP 永远读不到（曾导致唤醒词读出来是空）。
                    return DevProxy.forward(op, args);
                }
                String key = args.optString("key", "");
                String prefix = args.optString("prefix", "");
                if (prefix.length() > 0) {
                    JSONObject out = J.obj();
                    J.put(out, "prefix", prefix);
                    J.put(out, "values", snapshotPrefix(prefix));
                    return J.ok("", out);
                }
                if (key.length() == 0) {
                    // 不带参数时返回全量：前端首屏一次拿完，少往返
                    JSONObject out = J.obj();
                    J.put(out, "values", snapshot());
                    return J.ok("", out);
                }
                if (!DEFAULTS.containsKey(key)) {
                    return J.err("", "E_UNKNOWN_KEY", "未知配置项: " + key);
                }
                JSONObject out = J.obj();
                J.put(out, "key", key);
                J.put(out, "value", get(key));
                return J.ok("", out);
            }
        });

        r.register("cfg.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                // ★ 带 name = 写原厂 SP，交回 DevProxy（同 cfg.get 的理由）
                if (args.optString("name", "").length() > 0) {
                    return DevProxy.forward(op, args);
                }
                // 批量优先
                JSONObject values = args.optJSONObject("values");
                if (values != null) {
                    String err = setAll(values);
                    if (err != null) return J.err("", err, humanErr(err));
                    return J.ok("", snapshot());
                }
                String key = args.optString("key", "");
                if (key.length() == 0) return J.err("", "E_BAD_ARG", "需要 key 或 values");
                String err = set(key, args.opt("value"));
                if (err != null) return J.err("", err, humanErr(err));
                JSONObject out = J.obj();
                J.put(out, "key", key);
                J.put(out, "value", get(key));
                return J.ok("", out);
            }
        });

        r.register("cfg.reset", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String key = args.optString("key", "");
                synchronized (LOCK) {
                    JSONObject o = load();
                    if (key.length() > 0) {
                        if (!DEFAULTS.containsKey(key)) {
                            return J.err("", "E_UNKNOWN_KEY", "未知配置项: " + key);
                        }
                        o.remove(key);
                    } else {
                        o = new JSONObject();
                    }
                    save(o);
                }
                syncToDeviceAsync();
                return J.ok("", snapshot());
            }
        });

        r.register("cfg.sync", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject res = syncToDeviceNow();
                if (res != null && res.optBoolean("ok", false)) return res;
                return res != null ? res : J.err("", "E_DEV_OFFLINE", "device 侧未响应 /webcfg");
            }
        });

        /*
         * 读「设备上真正生效的值」，用于设置页标注"当前实际生效：xxx"。
         *
         * 背景：voice.wakeupWord 这类配置只是我们存下来的**意图**，
         * 设备真正在用的唤醒词存在原厂 wakeupkeys SP 里，两者可能不一致
         * （老汪固件、语音助手、OTA 都可能改过它）。
         * UI 光显示自己存的值会让用户误以为已生效 —— 所以单开一个 op
         * 去读原厂那份，由前端并排展示。
         */
        r.register("cfg.effective", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject out = J.obj();

                // ① 唤醒词：原厂 wakeupkeys SP
                JSONObject q = J.obj();
                J.put(q, "name", "wakeupkeys");
                JSONObject wk = DevProxy.forward("cfg.get", q);
                String wake = "";
                String src = "unknown";
                if (wk != null && wk.optBoolean("ok", false)) {
                    JSONObject data = wk.optJSONObject("data");
                    JSONObject v = null;
                    if (data != null) {
                        v = data.optJSONObject("all");
                        if (v == null) v = data.optJSONObject("values");
                    }
                    if (v != null && v.length() > 0) {
                        // 原厂可能用 wa / wakeup / word / key 等不同名字，挨个找
                        String[] cand = {"wakeup_word", "wakeupWord", "word",
                                "wake", "wa", "wakeup_key", "key"};
                        for (int i = 0; i < cand.length; i++) {
                            String s = cleanWord(v.optString(cand[i], ""));
                            if (s.length() > 0) { wake = s; src = "device"; break; }
                        }
                        if (wake.length() == 0) {
                            // 兜底：找第一个像唤醒词的值（2~8 个字符，中文/字母）
                            java.util.Iterator<String> it = v.keys();
                            while (it.hasNext()) {
                                String k = it.next();
                                String s = cleanWord(v.optString(k, ""));
                                if (s.length() >= 2 && s.length() <= 8
                                        && s.matches("[\\u4e00-\\u9fa5A-Za-z]{2,8}")) {
                                    wake = s; src = "device"; break;
                                }
                            }
                        }
                    }
                }
                J.put(out, "wakeupWord", wake);
                J.put(out, "wakeupSource", src);
                // 原厂语音引擎没起来时，SP 是空的，读不到真实值 —— UI 要如实说明
                J.put(out, "wakeupReadable", wake.length() > 0);

                // ② 音色/语速：我们存的就是能用的那份（原厂没有对应 SP）
                J.put(out, "ttsVoice", get("voice.ttsVoice"));
                J.put(out, "ttsSpeed", get("voice.ttsSpeed"));

                // ③ 网关开关的真实态 = 配置值（我们自己实现的功能）
                J.put(out, "gwEnabled", get("gw.enabled"));

                return J.ok("", out);
            }
        });
    }

    /** 清掉原厂 SP 里常见的不算值的占位内容（"{}"、"null"、纯符号） */
    private static String cleanWord(String s) {
        if (s == null) return "";
        s = s.trim();
        if (s.length() == 0) return "";
        if ("{}".equals(s) || "[]".equals(s) || "null".equalsIgnoreCase(s)) return "";
        // 只剩标点/数字的也算无效（唤醒词必须含中文或字母）
        if (!s.matches(".*[\\u4e00-\\u9fa5A-Za-z].*")) return "";
        return s;
    }

    private static String humanErr(String err) {
        if (err == null) return "";
        if (err.startsWith("E_UNKNOWN_KEY")) {
            int i = err.indexOf(':');
            return i > 0 ? "未知配置项: " + err.substring(i + 1) : "未知配置项";
        }
        if ("E_TOO_LONG".equals(err)) return "内容过长（上限 2000 字符）";
        return "参数不合法";
    }

    // ---------------- 与 device 侧 WebConfig 同步 ----------------

    /**
     * 把 ConfigAgent 配置转换为老汪 {@code WebConfig / music_config.ini} 字段。
     * 这样 WebUI / App 的所有配置（AI、HA、和风天气、网易云/QQ/Navidrome 音源、cookie）
     * 都会同步写进 device 进程（127.0.0.1:18080 POST /webcfg），让语音引擎立即可用。
     */
    public static JSONObject toWebCfgPayload() {
        JSONObject s = snapshot();
        JSONObject w = J.obj();

        // AI 主备与引擎模式（api | xiaoai）
        J.put(w, "ai_enabled", Boolean.valueOf(s.optBoolean("ai.enabled", false)));
        J.put(w, "ai_stream", Boolean.valueOf(s.optBoolean("ai.stream", true)));
        J.put(w, "ai_engine_mode", s.optString("ai.engineMode", "api"));
        J.put(w, "ai_provider", s.optString("ai.provider", ""));
        J.put(w, "ai_base_url", s.optString("ai.baseUrl", ""));
        J.put(w, "ai_api_key", s.optString("ai.apiKey", ""));
        J.put(w, "ai_model", s.optString("ai.model", ""));
        J.put(w, "ai_temperature", s.optString("ai.temperature", "0.7"));
        J.put(w, "ai_max_tokens", Integer.valueOf(s.optInt("ai.maxTokens", 1024)));
        J.put(w, "ai_prompt", s.optString("ai.prompt", ""));
        boolean bkOn = s.optBoolean("ai.backupEnabled", false);
        J.put(w, "ai_backup_enabled", Boolean.valueOf(bkOn));
        J.put(w, "ai_backup_base_url", bkOn ? s.optString("ai.backupBaseUrl", "") : "");
        J.put(w, "ai_backup_api_key", bkOn ? s.optString("ai.backupApiKey", "") : "");
        J.put(w, "ai_backup_model", bkOn ? s.optString("ai.backupModel", "") : "");

        // Home Assistant
        boolean haOn = s.optBoolean("ha.enabled", false);
        J.put(w, "ha_url", haOn ? normBaseUrl(s.optString("ha.url", "")) : "");
        J.put(w, "ha_token", haOn ? s.optString("ha.token", "") : "");
        J.put(w, "ha_agent", haOn ? s.optString("ha.agent", "") : "");

        // 天气（和风）
        boolean wOn = s.optBoolean("weather.enabled", false);
        String wUrl = normBaseUrl(s.optString("weather.url", "https://devapi.qweather.com"));
        if (wUrl.length() == 0) wUrl = "https://devapi.qweather.com";
        J.put(w, "qweather_url", wUrl);
        J.put(w, "qweather_token", wOn ? s.optString("weather.key", "") : "");
        J.put(w, "qw_city", s.optString("weather.city", ""));
        J.put(w, "qw_kid", wOn ? s.optString("weather.kid", "") : "");
        J.put(w, "qw_project_id", wOn ? s.optString("weather.projectId", "") : "");
        J.put(w, "qw_iss", wOn ? s.optString("weather.iss", "") : "");
        J.put(w, "qw_private_key_path", wOn ? s.optString("weather.privateKeyPath", "") : "");

        // 音源（device 直登模式自动指向 EchoHub 本机回环 /direct/* 代理）
        boolean neOn = s.optBoolean("music.netease.enabled", false);
        String neMode = s.optString("music.netease.mode", "device");
        String neUrl = !neOn ? ""
                : ("device".equals(neMode)
                    ? "http://127.0.0.1:" + com.r1.hub.Hub.PORT + "/direct/netease"
                    : normBaseUrl(s.optString("music.netease.api", "")));
        J.put(w, "api_url", neUrl);
        J.put(w, "cookie", s.optString("music.netease.cookie", ""));

        boolean qqOn = s.optBoolean("music.qq.enabled", false);
        String qqMode = s.optString("music.qq.mode", "device");
        String qqUrl = !qqOn ? ""
                : ("device".equals(qqMode)
                    ? "http://127.0.0.1:" + com.r1.hub.Hub.PORT + "/direct/qq"
                    : normBaseUrl(s.optString("music.qq.api", "")));
        J.put(w, "qq_api_url", qqUrl);
        J.put(w, "qq_cookie", s.optString("music.qq.cookie", ""));

        // Navidrome
        boolean ndOn = s.optBoolean("music.local.enabled", false);
        J.put(w, "nd_url", ndOn ? normBaseUrl(s.optString("music.local.url", "")) : "");
        J.put(w, "nd_user", s.optString("music.local.user", ""));
        J.put(w, "nd_pass", s.optString("music.local.pass", ""));
        J.put(w, "nd_bitrate", s.optString("music.local.bitrate", "192"));

        // 音源顺序与唤醒灵敏度偏移
        J.put(w, "music_order", s.optString("music.order", "netease,qq,kuwo,navidrome"));
        J.put(w, "wakeup_sens_offset", s.optString("voice.wakeupSens", "0"));

        // 自建语音引擎与 Docker/OpenAI 兼容网关配置
        J.put(w, "gw_enabled", Boolean.valueOf(s.optBoolean("gw.enabled", false)));
        J.put(w, "gw_mode", s.optString("gw.mode", "direct_ai"));
        J.put(w, "gw_asr_chain", s.optString("gw.asrChain", ""));
        J.put(w, "gw_tts_chain", s.optString("gw.ttsChain", ""));
        J.put(w, "gw_url", normBaseUrlList(s.optString("gw.url", "")));
        J.put(w, "gw_protocol", s.optString("gw.gatewayFormat", "auto"));
        J.put(w, "gw_api_key", s.optString("gw.gatewayApiKey", ""));
        J.put(w, "gw_openai_asr_model", s.optString("gw.gatewayAsrModel", "whisper-1"));
        J.put(w, "gw_tts_model", s.optString("gw.gatewayTtsModel", "tts-1"));
        J.put(w, "gw_tts_voice", s.optString("gw.gatewayTtsVoice", "alloy"));
        J.put(w, "gw_llm_route", s.optString("gw.llmRoute", "device"));
        J.put(w, "gw_asr_model", s.optString("gw.asrModel", "FunAudioLLM/SenseVoiceSmall"));
        J.put(w, "gw_doubao_app_id", s.optString("gw.doubaoAppId", ""));
        J.put(w, "gw_doubao_token", s.optString("gw.doubaoToken", ""));
        J.put(w, "gw_doubao_voice", s.optString("gw.doubaoVoice", "zh_female_vv_uranus_bigtts"));
        J.put(w, "gw_doubao_asr_resource", s.optString("gw.doubaoAsrResource", "volc.seedasr.sauc.duration"));
        J.put(w, "gw_doubao_tts_resource", s.optString("gw.doubaoTtsResource", "seed-tts-2.0"));
        J.put(w, "gw_doubao_asr_stream", Boolean.valueOf(s.optBoolean("gw.doubaoAsrStream", true)));
        J.put(w, "gw_xf_asr_stream", Boolean.valueOf(s.optBoolean("gw.xfAsrStream", true)));
        J.put(w, "gw_asr_stream", Boolean.valueOf(s.optBoolean("gw.asrStream", true)));
        J.put(w, "gw_tts_stream", Boolean.valueOf(s.optBoolean("gw.ttsStream", true)));
        J.put(w, "gw_tts_engine", s.optString("gw.ttsEngine", "edge"));
        J.put(w, "gw_edge_voice", s.optString("gw.edgeVoice", "zh-CN-XiaoxiaoNeural"));
        J.put(w, "gw_chat_rounds", Integer.valueOf(s.optInt("gw.chatRounds", 5)));
        J.put(w, "gw_sf_key", s.optString("gw.sfKey", ""));
        J.put(w, "gw_xf_app_id", s.optString("gw.xfAppId", ""));
        J.put(w, "gw_xf_api_key", s.optString("gw.xfApiKey", ""));
        J.put(w, "gw_xf_api_secret", s.optString("gw.xfApiSecret", ""));
        J.put(w, "gw_xf_voice", s.optString("gw.xfVoice", ""));
        J.put(w, "asr_max_duration", Integer.valueOf(s.optInt("voice.asrMaxDuration", 25)));
        J.put(w, "asr_back_sil_ms", Integer.valueOf(s.optInt("voice.asrBackSilMs", 800)));
        J.put(w, "xiaoai_enabled", Boolean.valueOf(s.optBoolean("voice.xiaoaiEnabled", false)));
        J.put(w, "mute_boot_sound", Boolean.valueOf(s.optBoolean("device.muteBootSound", false)));
        J.put(w, "night_light_enabled", Boolean.valueOf(s.optBoolean("light.night.enabled", false)));
        J.put(w, "alarm_volume", Integer.valueOf(s.optInt("alarm.volume", 60)));

        return w;
    }

    static String normBaseUrl(String u) {
        if (u == null) return "";
        String s = u.trim();
        if (s.length() == 0) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://" + s;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static String normBaseUrlList(String raw) {
        if (raw == null || raw.trim().length() == 0) return "";
        String[] parts = raw.split("[,;，；\\r\\n]+");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            String n = normBaseUrl(parts[i]);
            if (n.length() == 0) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(n);
        }
        return sb.toString();
    }

    private static final java.util.concurrent.ScheduledExecutorService SYNC_EXEC =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(new java.util.concurrent.ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "hub-webcfg-sync");
                    t.setDaemon(true);
                    return t;
                }
            });
    private static final Object SYNC_LOCK = new Object();
    private static java.util.concurrent.ScheduledFuture<?> pendingSync;

    /** 仅当变更键会影响 device 侧 WebConfig 时才触发同步，避免高频 UI 配置产生无效 IPC */
    private static boolean needsDeviceSync(String key) {
        if (key == null || key.isEmpty()) return true;
        return key.startsWith("ai.") || key.startsWith("ha.") || key.startsWith("weather.")
                || key.startsWith("music.") || key.startsWith("gw.") || key.startsWith("voice.")
                || key.startsWith("book.") || key.startsWith("fm.") || key.startsWith("device.")
                || "alarm.volume".equals(key) || "light.night.enabled".equals(key);
    }

    public static JSONObject syncToDeviceNow() {
        return DevProxy.forward("dev.webcfg.set", toWebCfgPayload());
    }

    /** 防抖合并（200ms 窗口），避免连续滑块/批量切换并发乱序写 /webcfg */
    public static void syncToDeviceAsync() {
        synchronized (SYNC_LOCK) {
            if (pendingSync != null) {
                pendingSync.cancel(false);
            }
            pendingSync = SYNC_EXEC.schedule(new Runnable() {
                @Override
                public void run() {
                    try {
                        syncToDeviceNow();
                    } catch (Throwable ignore) { }
                }
            }, 200L, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    /** Hub 启动后异步重试同步到 device（18080 进程可能比 8080 晚起几秒） */
    public static void syncOnStartupAsync() {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                int[] waits = {1000, 2000, 4000, 6000, 10000};
                for (int i = 0; i < waits.length; i++) {
                    try {
                        Thread.sleep(waits[i]);
                        JSONObject r = syncToDeviceNow();
                        if (r != null && r.optBoolean("ok", false)) {
                            L.i("启动配置已同步到 device WebConfig");
                            restoreCastOnBoot();
                            return;
                        }
                    } catch (InterruptedException ie) {
                        return;
                    } catch (Throwable ignore) { }
                }
            }
        }, "hub-webcfg-boot-sync");
        t.setDaemon(true);
        t.start();
    }

    /** 投放服务后台常驻开启时，开机/重启后自动恢复已启用的投放协议 */
    private static void restoreCastOnBoot() {
        try {
            if (!getBool("cast.keepAlive")) return;
            if (getBool("cast.miplay")) MiPlay.setOpen(true);
            if (getBool("cast.dlna")) DevAgent.setCast("dlna", true);
            if (getBool("cast.airplay")) DevAgent.setCast("airplay", true);
            L.i("投放服务常驻：已自动恢复投放开关");
        } catch (Throwable t) {
            L.w("恢复投放服务失败: " + t.getMessage());
        }
    }
}
