package com.r1.devcfg;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;

/**
 * DeviceCfg 桌面协议测试。
 *
 * 跑法：gradle :devcfg:testDevCfg
 *
 * 真服务、真 socket、真 HTTP —— 不打桩传输层。这是纪律：
 * 只有真的连上去发请求，才能发现"端口绑错到 0.0.0.0""没有 Content-Length"
 * 这类只在真机才炸的问题。
 *
 * 原厂的 org.json 用 test/stubs 的实现（android.jar 里是抛 Stub! 的壳）。
 */
public final class DevCfgTestMain {

    private static int passed = 0;
    private static int failed = 0;
    private static int port;

    public static void main(String[] args) throws Exception {
        System.out.println("=== DeviceCfg 桌面协议测试 ===");

        checkJsonMap();
        checkWhitelist();
        checkCoerce();
        checkVoiceWhit();
        checkGatewayDsp();
        checkIntentRouter();
        checkPlaybackWakeupSync();
        checkLatencyAndDockerGateway();
        checkServer();
        checkSecurityAndPerf();

        System.out.println();
        System.out.println("通过 " + passed + "，失败 " + failed);
        if (failed > 0) System.exit(1);
    }

    // ---------------- 1. 类名映射 ----------------

    private static void checkJsonMap() {
        JSONObject d = AppClasses.describe();
        eq("映射来自 JSON", true, d.optBoolean("fromJson", false));
        eq("settingHandler 类名", "com.phicomm.speaker.device.custom.setting.PhicommSettingHandler",
                d.optString("settingHandlerClass", ""));
        eq("apiManager 类名", "com.phicomm.speaker.device.custom.api.CustomApiManager",
                d.optString("apiManagerClass", ""));
        eq("指令表非空", true, AppClasses.orders().length >= 8);
    }

    // ---------------- 2. sp 白名单 ----------------

    private static void checkWhitelist() {
        eq("白名单命中 wakeupkeys", true, AppClasses.spAllowed("wakeupkeys"));
        eq("白名单命中 music_schedule", true, AppClasses.spAllowed("music_schedule"));
        eq("白名单拒绝 ../etc", false, AppClasses.spAllowed("../etc/passwd"));
        eq("白名单拒绝空串", false, AppClasses.spAllowed(""));
        eq("白名单拒绝 null", false, AppClasses.spAllowed(null));
    }

    // ---------------- 3. 参数转换（EngineBridge 私有方法） ----------------

    private static void checkCoerce() throws Exception {
        Method m = EngineBridge.class.getDeclaredMethod("coerce", Class.class, Object.class);
        m.setAccessible(true);

        eq("String ← 数字", "12", m.invoke(null, String.class, Integer.valueOf(12)));
        eq("int ← 字符串", Integer.valueOf(7), m.invoke(null, int.class, "7"));
        eq("int ← null 给 0", Integer.valueOf(0), m.invoke(null, int.class, null));
        eq("boolean ← \"1\"", Boolean.TRUE, m.invoke(null, boolean.class, "1"));
        eq("boolean ← \"false\"", Boolean.FALSE, m.invoke(null, boolean.class, "false"));
        eq("long ← 数字", Long.valueOf(99L), m.invoke(null, long.class, Integer.valueOf(99)));

        // Map 形参：JSONObject → HashMap
        JSONObject o = new JSONObject();
        o.put("a", "x");
        Object mm = m.invoke(null, java.util.Map.class, o);
        eq("Map ← JSONObject", true, mm instanceof java.util.Map
                && "x".equals(((java.util.Map<?, ?>) mm).get("a")));

        // 不支持的类型必须明确抛，而不是塞 null 进去把原厂状态搞乱
        boolean threw = false;
        try {
            m.invoke(null, Runnable.class, "x");
        } catch (java.lang.reflect.InvocationTargetException e) {
            threw = e.getCause() instanceof IllegalArgumentException;
        }
        eq("不支持的形参类型抛 IAE", true, threw);
    }

    // ---------------- 3b. /voice 白名单与状态映射 ----------------

    /**
     * 这两组断言挡的是「静默出错」：
     *   · 白名单写漏 → 前端点扫码得到 E_FORBIDDEN，看起来像设备坏了
     *   · 白名单写宽 → exit_login 之外的私有方法被 HTTP 触达（安全边界）
     *   · 状态映射写错 → 二维码扫完永远停在"待扫码"，用户反复扫
     */
    private static void checkVoiceWhit() {
        eq("voice 白名单含 get_qrcode", true, VoiceBridge.allowed("get_qrcode"));
        eq("voice 白名单含 qrcode_state", true, VoiceBridge.allowed("qrcode_state"));
        eq("voice 白名单含 exit_login", true, VoiceBridge.allowed("exit_login"));
        eq("voice 白名单拒绝空", false, VoiceBridge.allowed(""));
        eq("voice 白名单拒绝 null", false, VoiceBridge.allowed(null));
        // handler 上真实存在的「危险/内部」方法必须挡住
        eq("voice 拒绝 sendMessage", false, VoiceBridge.allowed("sendMessage"));
        eq("voice 拒绝 message_handler", false, VoiceBridge.allowed("message_handler"));
        eq("voice 拒绝 weapi", false, VoiceBridge.allowed("weapi"));
        eq("voice 拒绝 add_play_record", false, VoiceBridge.allowed("add_play_record"));
        eq("voice 白名单条数", 12, VoiceBridge.allowedList().length);

        // 小飞口径：code=1 && login_state=1 才是真登录
        eq("state code=1 ls=1 → ok", "ok",
                VoiceBridge.stateOf(obj("code", 1, "login_state", 1)));
        eq("state code=0 ls=1 → pending", "pending",
                VoiceBridge.stateOf(obj("code", 0, "login_state", 1)));
        eq("state code=2 → expired", "expired", VoiceBridge.stateOf(obj("code", 2)));
        eq("state scanned=true → scanned", "scanned",
                VoiceBridge.stateOf(obj("code", 0, "scanned", true)));
        eq("state 空 → pending", "pending", VoiceBridge.stateOf(new JSONObject()));
    }

    /** 造一个临时 JSONObject：k1,v1,k2,v2… */
    private static JSONObject obj(Object... kv) {
        JSONObject o = new JSONObject();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            try { o.put(String.valueOf(kv[i]), kv[i + 1]); } catch (Throwable ignore) { }
        }
        return o;
    }

    // ---------------- 4. 真服务 ----------------

    private static void checkSecurityAndPerf() throws Exception {
        // 1. HttpResp Origin 局域网边界校验
        eq("devcfg HttpResp 放行 127.0.0.1 Origin", true, com.r1.devcfg.http.HttpResp.isAllowedOrigin("http://127.0.0.1:8080"));
        eq("devcfg HttpResp 放行 192.168.1.5 Origin", true, com.r1.devcfg.http.HttpResp.isAllowedOrigin("http://192.168.1.5:8080"));
        eq("devcfg HttpResp 拒绝公网 Origin", false, com.r1.devcfg.http.HttpResp.isAllowedOrigin("https://evil.example.com"));

        // 2. DoubaoClient 复用 Deflater 生成的标准 gzip 帧可正确解压还原
        String sample = "{\"user\":{\"uid\":\"r1\"},\"audio\":{\"rate\":16000}}";
        byte[] frame = DoubaoClient.encodeClientFrame(
                DoubaoClient.MSG_FULL_CLIENT_REQ, 0x0, DoubaoClient.SER_JSON, DoubaoClient.COMP_GZIP,
                sample.getBytes("UTF-8"));
        int payloadLen = ((frame[4] & 0xFF) << 24) | ((frame[5] & 0xFF) << 16)
                | ((frame[6] & 0xFF) << 8) | (frame[7] & 0xFF);
        java.util.zip.GZIPInputStream gis = new java.util.zip.GZIPInputStream(
                new java.io.ByteArrayInputStream(frame, 8, payloadLen));
        String roundTrip = readAll(gis);
        eq("DoubaoClient 复用 Deflater gzip 帧往返还原一致", sample, roundTrip);
    }

    private static void checkServer() throws Exception {
        // 用 19080 而不是 18080：桌面 JVM 上 18080 不冲突更保险，且不依赖真机端口
        port = 19080;
        Object ctx = FakeContext.create();

        DevCfgMain.startForTest(ctx, port);
        eq("服务已启动", true, DevCfgMain.running());

        // 保留一行 /caps 原文：字段改名时这是最快的线索
        System.out.println("  [info] /caps = " + getJson("/caps").toString());

        // --- /health ---
        JSONObject h = getJson("/health");
        eq("/health ok", true, h.optBoolean("ok", false));
        eq("/health engine 未就绪", false, h.optBoolean("engine", true));
        eq("/health orders=12", 12, h.optInt("orders", -1));

        // --- /caps ---
        JSONObject c = getJson("/caps");
        eq("/caps order=false", false, c.optBoolean("order", true));
        // ★ 注意：不能写 c.optJSONObject("ver") —— ver 里已经被 AppClasses.describe()
        //   放了一个同名字段（"ver" → 版本串），老的 optJSONObject 会拿错。
        //   所以 /caps 另开一个 verStr 字段存版本号。
        eq("/caps ver 是对象", true, c.optJSONObject("ver") != null);
        eq("/caps ver.settingHandlerClass",
                "com.phicomm.speaker.device.custom.setting.PhicommSettingHandler",
                c.optJSONObject("ver").optString("settingHandlerClass", ""));
        eq("/caps verStr", DevCfg.VERSION, c.optString("verStr", ""));

        // --- /order 在 engine 未就绪时必须 503 + E_NOT_READY ---
        Reply r = post("/order", "{\"type\":\"ACT_PHICOMM_OPEN_SOUNDEFFECT\"}");
        eq("/order 未就绪 HTTP 503", 503, r.code);
        eq("/order 未就绪 E_NOT_READY", "E_NOT_READY", r.json.optString("err", ""));

        // --- /order 缺 type → E_BAD_ARG（400 语义，但保持 200 便于前端统一处理）---
        r = post("/order", "{}");
        eq("/order 缺 type E_BAD_ARG", "E_BAD_ARG", r.json.optString("err", ""));

        // --- /api 黑名单 ---
        r = post("/api", "{\"m\":\"handleResetDevice\"}");
        eq("/api 黑名单 E_FORBIDDEN", "E_FORBIDDEN", r.json.optString("err", ""));
        r = post("/api", "{\"m\":\"\"}");
        eq("/api 缺 m E_BAD_ARG", "E_BAD_ARG", r.json.optString("err", ""));

        // --- /cfg 白名单 ---
        r = get("/cfg?name=../evil&key=a");
        eq("/cfg 非白名单 E_FORBIDDEN", "E_FORBIDDEN", r.json.optString("err", ""));
        r = get("/cfg?name=wakeupkeys&key=a");
        eq("/cfg 白名单可读", true, r.json.optBoolean("ok", false));
        r = post("/cfg", "{\"name\":\"wakeupkeys\",\"key\":\"a\",\"value\":\"xiaodu\"}");
        eq("/cfg 可写", true, r.json.optBoolean("ok", false));

        // --- /voice 通道健康（不触发 init）---
        JSONObject vs = getJson("/voice");
        eq("/voice 健康 ok", true, vs.optBoolean("ok", false));
        JSONObject vsd = vs.optJSONObject("data");
        eq("/voice init=false（桌面无引擎）", false, vsd == null || vsd.optBoolean("init", true));
        eq("/voice 带 allowed 列表", true,
                vsd != null && vsd.optJSONArray("allowed") != null
                        && vsd.optJSONArray("allowed").length() == 12);

        // --- /voice 白名单（非白名单方法必须 E_FORBIDDEN，不能落到反射）---
        r = post("/voice", "{\"m\":\"sendMessage\"}");
        eq("/voice 非白名单 E_FORBIDDEN", "E_FORBIDDEN", r.json.optString("err", ""));
        r = post("/voice", "{\"m\":\"get_qrcode\"}");
        eq("/voice 白名单但无引擎 E_NOT_READY", "E_NOT_READY", r.json.optString("err", ""));

        // --- /webcfg & /prefs 端点 ---
        Reply webcfgGet = get("/webcfg");
        eq("GET /webcfg 返回 200", 200, webcfgGet.code);
        eq("GET /webcfg ok=true", true, webcfgGet.json.optBoolean("ok", false));

        Reply webcfgPost = post("/webcfg", "{\"ai_provider\":\"openai\",\"ai_model\":\"gpt-4o-mini\",\"api_url\":\"http://127.0.0.1:8080/direct/netease\",\"cookie\":\"MUSIC_U=test123\",\"gw_enabled\":true,\"gw_url\":\"http://127.0.0.1:9999\"}");
        eq("POST /webcfg 返回 200", 200, webcfgPost.code);
        eq("POST /webcfg ok=true", true, webcfgPost.json.optBoolean("ok", false));
        Reply webcfgAfter = get("/webcfg");
        JSONObject webcfgVals = webcfgAfter.json.optJSONObject("data") == null
                ? null : webcfgAfter.json.optJSONObject("data").optJSONObject("values");
        eq("POST /webcfg 写回生效 ai_model", "gpt-4o-mini",
                webcfgVals == null ? "" : webcfgVals.optString("ai_model", ""));
        eq("POST /webcfg 写回生效 cookie", "MUSIC_U=test123",
                webcfgVals == null ? "" : webcfgVals.optString("cookie", ""));

        // --- /gateway & /alarm 端点 ---
        Reply gwGet = get("/gateway");
        eq("GET /gateway 返回 200", 200, gwGet.code);
        eq("GET /gateway ok=true", true, gwGet.json.optBoolean("ok", false));
        JSONObject gwData = gwGet.json.optJSONObject("data");
        eq("POST /webcfg 同步 gw_enabled=true", true, gwData != null && gwData.optBoolean("enabled", false));
        eq("POST /webcfg 同步 gw_url", "http://127.0.0.1:9999",
                gwData == null ? "" : gwData.optString("gw_url", ""));
        Reply gwStatus = post("/gateway", "{\"action\":\"status\"}");
        eq("POST /gateway status ok=true", true, gwStatus.json.optBoolean("ok", false));
        Reply gwRoute = post("/gateway", "{\"action\":\"route\",\"text\":\"播放周杰伦的晴天\"}");
        eq("POST /gateway route ok=true", true, gwRoute.json.optBoolean("ok", false));
        eq("POST /gateway route=MUSIC", "MUSIC", gwRoute.json.optJSONObject("data").optString("route", ""));

        Reply alarmAdd = post("/alarm", "{\"action\":\"add\",\"args\":{\"hour\":7,\"minute\":30,\"repeat\":\"daily\",\"label\":\"WakeTest\"}}");
        eq("POST /alarm add ok=true", true, alarmAdd.json.optBoolean("ok", false));
        JSONObject alarmItem = alarmAdd.json.optJSONObject("data") == null
                ? null : alarmAdd.json.optJSONObject("data").optJSONObject("item");
        String alarmId = alarmItem == null ? "" : alarmItem.optString("id", "");
        eq("POST /alarm add 返回 id", true, alarmId.length() > 0);
        Reply alarmList = post("/alarm", "{\"action\":\"list\"}");
        eq("POST /alarm list ok=true", true, alarmList.json.optBoolean("ok", false));
        eq("POST /alarm list 含新增闹钟", true,
                alarmList.json.optJSONObject("data") != null
                        && alarmList.json.optJSONObject("data").optJSONArray("alarms").length() >= 1);
        Reply alarmToggle = post("/alarm", "{\"action\":\"toggle\",\"args\":{\"id\":\"" + alarmId + "\"}}");
        eq("POST /alarm toggle ok=true", true, alarmToggle.json.optBoolean("ok", false));
        Reply alarmDismiss = post("/alarm", "{\"action\":\"dismiss\"}");
        eq("POST /alarm dismiss ok=true", true, alarmDismiss.json.optBoolean("ok", false));
        Reply alarmDel = post("/alarm", "{\"action\":\"delete\",\"args\":{\"id\":\"" + alarmId + "\"}}");
        eq("POST /alarm delete ok=true", true, alarmDel.json.optBoolean("ok", false));

        Reply prefsBad = post("/prefs", "{}");
        eq("POST /prefs 缺 m E_BAD_ARG", "E_BAD_ARG", prefsBad.json.optString("err", ""));
        Reply prefsNoHost = post("/prefs", "{\"m\":\"getDeviceNick\"}");
        eq("POST /prefs 无宿主类 ok=false", false, prefsNoHost.json.optBoolean("ok", true));

        // --- /engine 状态端点（无宿主引擎时返回 ok=true, engine=false；POST 报 E_NOT_READY）---
        Reply engGet = get("/engine");
        eq("GET /engine → 200", 200, engGet.code);
        eq("GET /engine ok=true", true, engGet.json.optBoolean("ok", false));
        eq("GET /engine engine=false", false, engGet.json.optJSONObject("data").optBoolean("engine", true));
        Reply engPost = post("/engine", "{\"action\":\"mic_off\"}");
        eq("POST /engine 无引擎 E_NOT_READY", "E_NOT_READY", engPost.json.optString("err", ""));

        // --- 404 ---
        eq("/nope 返回 404", 404, get("/nope").code);

        // --- 只绑 127.0.0.1（这是本设计的核心安全边界）---
        eq("绑定地址为回环", true, isLoopbackOnly());

        // --- 停止后端口真的释放（这句必须放在 stop 之前判断「还在监听」）---
        eq("停止前仍在监听", true, DevCfgMain.listening());
        DevCfgMain.stopForTest();
        eq("停止后端口释放", false, canConnect());
    }

    private static void checkGatewayDsp() {
        byte[] pcm = new byte[16];
        pcm[0] = 0x12; pcm[1] = 0x34;
        pcm[8] = 0x56; pcm[9] = 0x78;
        byte[] ch0 = VoiceGateway.deinterleaveCh0(pcm);
        eq("deinterleaveCh0 长度=4", 4, ch0.length);
        eq("deinterleaveCh0 ch0 字节", 0x12, ch0[0] & 0xFF);
        eq("deinterleaveCh0 第2帧字节", 0x78, ch0[3] & 0xFF);

        byte[] wav = VoiceGateway.wavBytes(ch0, 16000);
        eq("wavBytes 长度=48", 48, wav.length);
        eq("wavBytes RIFF 头", "RIFF", new String(wav, 0, 4));
        eq("wavBytes WAVE 头", "WAVE", new String(wav, 8, 4));

        // normalizeMonoPcm: 1ch 32KB/s 保持原样不 4 倍速抽稀; 4ch 128KB/s 自动选最高能量声道
        byte[] mono1ch = new byte[32000];
        mono1ch[0] = 0x21; mono1ch[1] = 0x43;
        byte[] norm1ch = VoiceGateway.normalizeMonoPcm(mono1ch, 1000L);
        eq("normalizeMonoPcm 1ch(32KB/s) 不抽稀", 32000, norm1ch.length);
        eq("normalizeMonoPcm 1ch 首字节保留", 0x21, norm1ch[0] & 0xFF);

        byte[] pcm4ch = new byte[128000];
        // Ch0 保持静音，Ch2 注入正幅度波形
        for (int f = 0; f < 16000; f++) {
            pcm4ch[f * 8 + 4] = 0x00;
            pcm4ch[f * 8 + 5] = 0x10;
        }
        byte[] norm4ch = VoiceGateway.normalizeMonoPcm(pcm4ch, 1000L);
        eq("normalizeMonoPcm 4ch(128KB/s) 抽取单声道长度=32000", 32000, norm4ch.length);
        eq("normalizeMonoPcm 4ch 自动选中 Ch2", 0x10, norm4ch[1] & 0xFF);

        // 2ch: Ch0 恒定底噪 30, Ch1 仅 0.75s 有幅度 120 语音 -> 峰值窗口应选中 Ch1
        byte[] pcm2chBurst = new byte[192000]; // 3s @ 16kHz 2ch
        for (int f = 0; f < 48000; f++) {
            int b0 = f * 4;
            pcm2chBurst[b0] = 30;
            pcm2chBurst[b0 + 1] = 0;
            if (f >= 8000 && f < 20000) {
                pcm2chBurst[b0 + 2] = 120;
                pcm2chBurst[b0 + 3] = 0;
            }
        }
        byte[] norm2chBurst = VoiceGateway.normalizeMonoPcm(pcm2chBurst, 3000L);
        eq("normalizeMonoPcm 2ch 短语音胜过恒定底噪", 120, norm2chBurst[10000 * 2] & 0xFF);

        // 6s 长窗口中仅含 0.75s 轻声语音(幅度 35): 全局 RMS 被稀释，但 200ms 窗口 RMS 仍能保留 -> 不可误判纯静音
        byte[] mono6s = new byte[192000];
        for (int s = 6400; s < 18400; s++) {
            mono6s[s * 2] = 35;
            mono6s[s * 2 + 1] = 0;
        }
        int gRms = VoiceGateway.calcPcmRms(mono6s);
        int wRms = VoiceGateway.calcMaxWindowRms(mono6s, 3200);
        eq("6s 短语音全局 RMS 低能量", true, gRms < 20);
        eq("6s 短语音窗口 RMS 保留峰值 35", 35, wRms);
        eq("6s 短语音不被误判纯静音", false, VoiceGateway.isSilentPcm(gRms, wRms));
        eq("R1 轻声语音(4/15/64)不被剪枝", false, VoiceGateway.isSilentPcm(4, 15, 64));
        eq("R1 纯死静底噪(1/3/10)仍被剪枝", true, VoiceGateway.isSilentPcm(1, 3, 10));

        // SoftVadWatcher 状态机测试：模拟 R1 真实轻声电平（底噪 2，说话 15~27 持续 750ms，后静音 800ms）
        SoftVadWatcher.VadState vad = new SoftVadWatcher.VadState(800L);
        boolean fired = false;
        for (int i = 0; i < 6; i++) fired |= vad.feedFrame(2, 50); // 300ms 校准 + 静音
        eq("SoftVAD 校准静音不误触发", false, fired);
        for (int i = 0; i < 15; i++) fired |= vad.feedFrame(i % 2 == 0 ? 15 : 27, 50); // 750ms 轻声说话
        eq("SoftVAD 识别轻声起音", true, vad.isSpeaking());
        eq("SoftVAD 说话中不误判停", false, fired);
        int silFramesToFire = 0;
        for (int i = 1; i <= 20; i++) {
            if (vad.feedFrame(2, 50)) { silFramesToFire = i; break; }
        }
        eq("SoftVAD 说完 800ms 精准判停", 16, silFramesToFire);

        // SoftVadWatcher 抗单帧爆音测试
        SoftVadWatcher.VadState vadNoise = new SoftVadWatcher.VadState(800L);
        boolean noiseFired = false;
        for (int i = 0; i < 6; i++) noiseFired |= vadNoise.feedFrame(2, 50);
        noiseFired |= vadNoise.feedFrame(40, 50); // 单帧 50ms 杂音
        for (int i = 0; i < 40; i++) noiseFired |= vadNoise.feedFrame(3, 50);
        eq("SoftVAD 单帧杂音不误触发", false, noiseFired);
    }

    private static void checkIntentRouter() {
        java.util.Calendar fixedNow = java.util.Calendar.getInstance();
        fixedNow.set(java.util.Calendar.HOUR_OF_DAY, 10);
        fixedNow.set(java.util.Calendar.MINUTE, 5);

        IntentRouter.Decision exitD = IntentRouter.decideAt("退出对话", false, fixedNow);
        eq("退出对话 → LOCAL_ACTION/exit_chat", "LOCAL_ACTION:exit_chat", exitD.route + ":" + exitD.action);

        IntentRouter.Decision stopD = IntentRouter.decideAt("停止播放", false, fixedNow);
        eq("停止播放 → stop", "LOCAL_ACTION:stop", stopD.route + ":" + stopD.action);

        IntentRouter.Decision volUp = IntentRouter.decideAt("音量调大一点", false, fixedNow);
        eq("音量调大一点 → volume_up (不误判1%)", "LOCAL_ACTION:volume_up", volUp.route + ":" + volUp.action);

        IntentRouter.Decision volSet = IntentRouter.decideAt("把音量调到六十", false, fixedNow);
        eq("把音量调到六十 → set_volume=60", 60, volSet.args.optInt("volume", -1));

        IntentRouter.Decision timeD = IntentRouter.decideAt("现在几点了", false, fixedNow);
        eq("现在几点了 → REPLY 10点05分", "现在是10点05分", timeD.reply);

        IntentRouter.Decision sleepD = IntentRouter.decideAt("30分钟后停止播放", false, fixedNow);
        eq("30分钟后停止播放 → SLEEP_TIMER 30", 30, sleepD.args.optInt("minutes", -1));

        IntentRouter.Decision alarmD = IntentRouter.decideAt("五分钟后提醒我喝水", false, fixedNow);
        eq("五分钟后提醒我喝水 → ALARM_ADD 10:10", "ALARM_ADD:10:10",
                alarmD.route + ":" + alarmD.args.optInt("hour") + ":" + alarmD.args.optInt("minute"));

        IntentRouter.Decision bookD = IntentRouter.decideAt("我想听鬼吹灯有声书", false, fixedNow);
        eq("有声书 → BOOK", "BOOK", bookD.route.name());
        eq("播放晚安妈妈睡前故事 → BOOK", "BOOK",
                IntentRouter.decideAt("播放晚安，妈妈睡前故事。", false, fixedNow).route.name());
        eq("帮我放个童话故事 → BOOK", "BOOK",
                IntentRouter.decideAt("帮我放个童话故事", false, fixedNow).route.name());
        eq("讲个故事不走有声书 → FALLBACK", "FALLBACK",
                IntentRouter.decideAt("讲个故事", false, fixedNow).route.name());
        eq("我想听你讲故事不走有声书 → FALLBACK", "FALLBACK",
                IntentRouter.decideAt("我想听你讲故事", false, fixedNow).route.name());
        eq("播放故事里的事不误判有声书", Boolean.TRUE,
                Boolean.valueOf(IntentRouter.decideAt("播放故事里的事", false, fixedNow).route != IntentRouter.Route.BOOK));

        IntentRouter.Decision ringLight = IntentRouter.decideAt("把氛围灯换成彩虹灯", true, fixedNow);
        eq("音箱氛围灯 → LIGHT/rainbow", "LIGHT:rainbow",
                ringLight.route + ":" + ringLight.args.optString("effect", ""));

        IntentRouter.Decision haLight = IntentRouter.decideAt("打开客厅的灯", true, false, fixedNow);
        eq("客厅的灯(有HA) → HOME_ASSISTANT", "HOME_ASSISTANT", haLight.route.name());

        IntentRouter.Decision weatherToday = IntentRouter.decideAt("今天天气怎么样", false, true, fixedNow);
        eq("和风天气(默认城市/今天) → WEATHER day=0", "WEATHER::0",
                weatherToday.route + ":" + weatherToday.query + ":" + weatherToday.args.optInt("dayOffset", -1));

        IntentRouter.Decision weatherCity = IntentRouter.decideAt("明天北京天气怎么样", false, true, fixedNow);
        eq("和风天气(北京/明天) → WEATHER 北京 day=1", "WEATHER:北京:1",
                weatherCity.route + ":" + weatherCity.query + ":" + weatherCity.args.optInt("dayOffset", -1));

        IntentRouter.Decision haTemp = IntentRouter.decideAt("客厅温度多少", true, true, fixedNow);
        eq("客厅温度(有HA) → HOME_ASSISTANT", "HOME_ASSISTANT", haTemp.route.name());
        eq("室内气温(有HA) → HOME_ASSISTANT", "HOME_ASSISTANT",
                IntentRouter.decideAt("现在室内气温多少", true, true, fixedNow).route.name());
        eq("室内温度(有HA) → HOME_ASSISTANT", "HOME_ASSISTANT",
                IntentRouter.decideAt("室内的温度是多少", true, true, fixedNow).route.name());
        eq("家里几度(有HA) → HOME_ASSISTANT", "HOME_ASSISTANT",
                IntentRouter.decideAt("家里现在几度", true, true, fixedNow).route.name());
        eq("屋里热不热(有HA) → HOME_ASSISTANT", "HOME_ASSISTANT",
                IntentRouter.decideAt("屋里热不热", true, true, fixedNow).route.name());
        eq("室外气温(有HA+天气) → WEATHER", "WEATHER",
                IntentRouter.decideAt("今天室外温度多少", true, true, fixedNow).route.name());

        IntentRouter.Decision favAdd = IntentRouter.decideAt("收藏这首歌", false, false, fixedNow);
        eq("收藏当前歌曲 → FAV_CURRENT:add", "FAV_CURRENT:add", favAdd.route + ":" + favAdd.action);

        IntentRouter.Decision favPlay = IntentRouter.decideAt("播放我的收藏", false, false, fixedNow);
        eq("播放收藏 → HUB_OP:fav.play", "HUB_OP:fav.play", favPlay.route + ":" + favPlay.action);

        IntentRouter.Decision playMode = IntentRouter.decideAt("单曲循环", false, false, fixedNow);
        eq("单曲循环 → HUB_OP:player.mode.set mode=3", "player.mode.set:3",
                playMode.action + ":" + playMode.args.optInt("mode", -1));

        IntentRouter.Decision bassOn = IntentRouter.decideAt("开启低音增强", false, false, fixedNow);
        eq("低音增强 → sound.bass.enable on=true", "sound.bass.enable:true",
                bassOn.action + ":" + bassOn.args.optBoolean("on", false));

        IntentRouter.Decision eqRock = IntentRouter.decideAt("切换摇滚音效", false, false, fixedNow);
        eq("摇滚音效 → sound.eq.preset", "sound.eq.preset:摇滚",
                eqRock.action + ":" + eqRock.args.optString("preset", ""));

        IntentRouter.Decision btOff = IntentRouter.decideAt("关闭蓝牙", false, false, fixedNow);
        eq("关闭蓝牙 → bt.enable on=false", "bt.enable:false",
                btOff.action + ":" + btOff.args.optBoolean("on", true));

        IntentRouter.Decision castDlna = IntentRouter.decideAt("打开DLNA投屏", false, false, fixedNow);
        eq("DLNA投屏 → cast.dlna on=true", "cast.dlna:true",
                castDlna.action + ":" + castDlna.args.optBoolean("on", false));

        IntentRouter.Decision spk = IntentRouter.decideAt("换成男声音色", false, false, fixedNow);
        eq("切换音色 → voice.speaker.set MALE", "voice.speaker.set:MALE",
                spk.action + ":" + spk.args.optString("speaker", ""));

        IntentRouter.Decision xiaoai = IntentRouter.decideAt("召唤小爱同学", false, false, fixedNow);
        eq("召唤小爱 → XIAOAI", "XIAOAI", xiaoai.route.name());

        IntentRouter.Decision musicQ = IntentRouter.decideAt("播放周杰伦的晴天", false, fixedNow);
        eq("点歌 → MUSIC 周杰伦的晴天", "MUSIC:周杰伦的晴天", musicQ.route + ":" + musicQ.query);

        IntentRouter.Decision seekFwd = IntentRouter.decideAt("快进1分钟", false, fixedNow);
        eq("快进1分钟 → player.seek +60000ms", "player.seek:60000",
                seekFwd.action + ":" + seekFwd.args.optLong("delta_ms", 0L));

        IntentRouter.Decision seekBack = IntentRouter.decideAt("快退30秒", false, fixedNow);
        eq("快退30秒 → player.seek -30000ms", "player.seek:-30000",
                seekBack.action + ":" + seekBack.args.optLong("delta_ms", 0L));

        IntentRouter.Decision seekAbs = IntentRouter.decideAt("从2分30秒开始播放", false, fixedNow);
        eq("从2分30秒开始播放 → player.seek 150000ms", "player.seek:150000",
                seekAbs.action + ":" + seekAbs.args.optLong("position_ms", 0L));

        IntentRouter.Decision infoD = IntentRouter.decideAt("查询播放信息", false, fixedNow);
        eq("查询播放信息 → HUB_OP:player.info", "HUB_OP:player.info", infoD.route + ":" + infoD.action);

        IntentRouter.Decision trOn = IntentRouter.decideAt("打开语音报时", false, fixedNow);
        eq("打开语音报时 → voice.timeReport.set true", "voice.timeReport.set:true",
                trOn.action + ":" + trOn.args.optBoolean("enabled", false));

        IntentRouter.Decision swQq = IntentRouter.decideAt("切换QQ音乐", false, fixedNow);
        eq("切换QQ音乐 → music.source.switch qq", "music.source.switch:qq",
                swQq.action + ":" + swQq.args.optString("source", ""));

        IntentRouter.Decision radarD = IntentRouter.decideAt("播放神秘雷达", false, fixedNow);
        eq("神秘雷达 → music.special.play radar", "music.special.play:radar:神秘雷达",
                radarD.action + ":" + radarD.args.optString("kind") + ":" + radarD.args.optString("q"));

        IntentRouter.Decision fmD = IntentRouter.decideAt("打开私人FM", false, fixedNow);
        eq("私人FM → music.special.play fm", "music.special.play:fm",
                fmD.action + ":" + fmD.args.optString("kind"));

        IntentRouter.Decision likedD = IntentRouter.decideAt("播放我喜欢的歌", false, fixedNow);
        eq("我喜欢的歌 → music.special.play liked", "music.special.play:liked",
                likedD.action + ":" + likedD.args.optString("kind"));

        IntentRouter.Decision podD = IntentRouter.decideAt("播放网易播客故事FM", false, fixedNow);
        eq("网易播客 → music.special.play podcast", "music.special.play:podcast:故事FM",
                podD.action + ":" + podD.args.optString("kind") + ":" + podD.args.optString("q"));

        IntentRouter.Decision radioD = IntentRouter.decideAt("收听中国之声", false, fixedNow);
        eq("中国之声 → radio.play 中国之声", "radio.play:中国之声",
                radioD.action + ":" + radioD.args.optString("q"));

        IntentRouter.Decision fmCity = IntentRouter.decideAt("打开上海新闻广播", false, fixedNow);
        eq("城市广播 → radio.play 上海新闻广播", "radio.play:上海新闻广播",
                fmCity.action + ":" + fmCity.args.optString("q"));

        IntentRouter.Decision fmTraffic = IntentRouter.decideAt("听北京交通广播", false, fixedNow);
        eq("交通广播 → radio.play 北京交通广播", "radio.play:北京交通广播",
                fmTraffic.action + ":" + fmTraffic.args.optString("q"));

        IntentRouter.Decision fmGen = IntentRouter.decideAt("打开收音机", false, fixedNow);
        eq("打开收音机 → radio.play", "radio.play:",
                fmGen.action + ":" + fmGen.args.optString("q"));

        IntentRouter.Decision fmFreq = IntentRouter.decideAt("听 FM91.8", false, fixedNow);
        eq("调频频点 → radio.play FM918", "radio.play:FM918",
                fmFreq.action + ":" + fmFreq.args.optString("q"));

        IntentRouter.Decision newsD = IntentRouter.decideAt("播放科技新闻", false, fixedNow);
        eq("播放科技新闻 → news.play 科技", "news.play:科技",
                newsD.action + ":" + newsD.args.optString("topic"));

        IntentRouter.Decision newsNext = IntentRouter.decideAt("下一条新闻", false, fixedNow);
        eq("下一条新闻 → news.next", "news.next", newsNext.action);

        eq("唤醒词小讯小讯识别为主唤醒", true, VoiceGateway.matchesMainWakeWord(null, "小讯小讯"));
        eq("免唤醒词下一首不视为普通唤醒", false, VoiceGateway.matchesMainWakeWord(null, "下一首"));
        String wfJson = "{\"local_asr\":[{\"engine_mode\":\"wakeup\",\"result_type\":\"full\",\"recognition_result\":\"下一首\"}]}";
        eq("提取免唤醒指令文本", "下一首", VoiceGateway.extractFactoryAsrText(wfJson, false));

        IntentRouter.Decision joke = IntentRouter.decideAt("我想听一个笑话", false, fixedNow);
        eq("笑话不被点歌劫持 → FALLBACK", "FALLBACK", joke.route.name());

        String[] questions = {
                "大模型是什么", "我想知道大模型是什么", "暂停播放是什么意思",
                "如何进入休眠模式", "电脑休眠是什么", "播放功能怎么用",
                "天气为什么变化", "蓝牙是什么", "大模型能做什么"
        };
        for (int i = 0; i < questions.length; i++) {
            IntentRouter.Decision qd = IntentRouter.decideAt(questions[i], true, true, fixedNow);
            eq("普通问答不触发设备控制 → " + questions[i], "FALLBACK", qd.route.name());
            eq("普通问答禁止 AI 控制回流 → " + questions[i], false,
                    IntentRouter.allowsLlmDeviceCommand(questions[i]));
        }
        eq("明确暂停仍走本地控制", "LOCAL_ACTION:pause",
                IntentRouter.decideAt("暂停", false, fixedNow).route + ":"
                        + IntentRouter.decideAt("暂停", false, fixedNow).action);
        eq("明确休眠仍走本地控制", "HUB_OP:voice.dormant.toggle",
                IntentRouter.decideAt("进入休眠", false, fixedNow).route + ":"
                        + IntentRouter.decideAt("进入休眠", false, fixedNow).action);
        eq("明确命令允许 AI 控制回流", true, IntentRouter.allowsLlmDeviceCommand("暂停播放"));
        IntentRouter.LlmCommandResult qaCmd = IntentRouter.parseLlmCommand("[CMD:pause]已暂停播放");
        eq("模型可返回控制标签供调用方按原问题过滤", "pause", qaCmd.command.action);
        IntentRouter.LlmCommandResult proseCmd = IntentRouter.parseLlmCommand("大模型是AI系统，[CMD:pause]只是示例");
        eq("正文中的控制示例不得执行", null, proseCmd.command);

        IntentRouter.LlmCommandResult cmd = IntentRouter.parseLlmCommand("[CMD:music|夜曲]好的，马上为你播放夜曲");
        eq("LLM [CMD:music] 解析", "MUSIC:夜曲:好的，马上为你播放夜曲",
                cmd.command.route + ":" + cmd.command.query + ":" + cmd.cleanReply);

        // --- 原厂 ASR/NLU 提取与兜底分流逻辑 ---
        String netNluJson = "{\"net_nlu\":[{\"text\":\"播放周杰伦的晴天\",\"service\":\"cn.yunzhisheng.music\"}],"
                + "\"net_asr\":[{\"result_type\":\"full\",\"recognition_result\":\"播放周杰伦的晴天\"}]}";
        eq("提取 net_nlu text", "播放周杰伦的晴天", VoiceGateway.extractFactoryAsrText(netNluJson, true));

        String partialJson = "{\"net_asr\":[{\"result_type\":\"partial\",\"recognition_result\":\"播放周\"}]}";
        eq("过滤 partial 中间态 ASR", "", VoiceGateway.extractFactoryAsrText(partialJson, true));

        String wakeJson = "{\"local_asr\":[{\"engine_mode\":\"wakeup\",\"result_type\":\"full\",\"recognition_result\":\"小讯小讯\"}]}";
        eq("过滤唤醒词 local_asr", "", VoiceGateway.extractFactoryAsrText(wakeJson, true));

        String localCmdJson = "{\"local_asr\":[{\"engine_mode\":\"asr\",\"result_type\":\"full\",\"recognition_result\":\"音量调大一点\"}]}";
        eq("提取本地控制指令 ASR", "音量调大一点", VoiceGateway.extractFactoryAsrText(localCmdJson, true));

        IntentRouter.Decision facLocalHit = VoiceGateway.decideFactoryFallbackRoute(localCmdJson, false, false, false, false);
        eq("原厂本地ASR命中意图 → 拦截本地控制", "LOCAL_ACTION", facLocalHit == null ? "null" : facLocalHit.route.name());

        IntentRouter.Decision facNetHitNoAi = VoiceGateway.decideFactoryFallbackRoute(netNluJson, true, false, false, false);
        eq("未开AI时原厂ASR命中技能 → 仍由IntentRouter拦截", "MUSIC", facNetHitNoAi == null ? "null" : facNetHitNoAi.route.name());

        String chatJson = "{\"net_nlu\":[{\"text\":\"为什么天空是蓝色的\",\"service\":\"cn.yunzhisheng.chat\"}]}";
        IntentRouter.Decision facChatNoAi = VoiceGateway.decideFactoryFallbackRoute(chatJson, true, false, false, false);
        eq("未配AI且未命中技能 → 放行原厂 pipeline (null)", null, facChatNoAi);

        IntentRouter.Decision facChatWithAi = VoiceGateway.decideFactoryFallbackRoute(chatJson, true, false, false, true);
        eq("已配AI且未命中技能 → FALLBACK交大模型", "FALLBACK", facChatWithAi == null ? "null" : facChatWithAi.route.name());

        // --- 小爱集成独立开关与 AI 配置互不互斥 ---
        try {
            org.json.JSONObject wcReq = new org.json.JSONObject();
            wcReq.put("xiaoai_enabled", true);
            wcReq.put("ai_enabled", true);
            VoiceGateway.writeConfig(null, wcReq);
            org.json.JSONObject wcOut = VoiceGateway.readConfig(null);
            eq("xiaoai_enabled=true 且 ai_enabled=true 共存", true,
                    wcOut.optBoolean("xiaoai_enabled", false) && wcOut.optBoolean("ai_enabled", false));
            eq("xiaoai_enabled=true 时 isActive=true", true, VoiceGateway.isActive(null));

            wcReq.put("xiaoai_enabled", false);
            wcReq.put("gw_enabled", false);
            VoiceGateway.writeConfig(null, wcReq);
            eq("关闭小爱与网关时 isActive=false（走原厂ASR+IntentRouter）", false, VoiceGateway.isActive(null));
        } catch (Exception e) {
            eq("xiaoai_enabled/isActive 校验无异常", true, false);
        }

        // --- 语音点歌 "播放十年" + PhicommLightListener 灭灯回归验证 ---
        IntentRouter.Decision tenYears = IntentRouter.decide("播放十年", false, false);
        eq("播放十年 -> MUSIC 路由", "MUSIC", tenYears.route.name());
        eq("播放十年 -> 提取歌名 十年", "十年", tenYears.query);
        eq("播放十年 -> 无 TTS 回复", "", tenYears.reply);
        try {
            final boolean[] flags = new boolean[5]; // [0]=start, [1]=interrupt, [2]=stop, [3]=wakeup, [4]=ttsEnd
            final int[] gotAngle = new int[]{-1};
            Object dummyLight = new Object() {
                @SuppressWarnings("unused")
                public void onRecognizeStart() { flags[0] = true; }
                @SuppressWarnings("unused")
                public void onInterrupt() { flags[1] = true; }
                @SuppressWarnings("unused")
                public void onRecognizeStop() { flags[2] = true; }
                @SuppressWarnings("unused")
                public void onWakeupSuccess(int angle) { flags[3] = true; gotAngle[0] = angle; }
                @SuppressWarnings("unused")
                public void onTTSEnd() { flags[4] = true; }
            };
            VoiceGateway.lightWakeupLamp(null, dummyLight);
            eq("lightWakeupLamp -> 仅点亮唤醒定向灯(onWakeupSuccess)不亮加载灯",
                    true, flags[3] && !flags[0] && flags[4] && gotAngle[0] >= 0);
            VoiceGateway.lightLamp(dummyLight, true);
            eq("lightLamp(true) -> 调用 onRecognizeStart", true, flags[0] && !flags[1]);
            VoiceGateway.lightLamp(dummyLight, false);
            eq("lightLamp(false) -> 调用 onInterrupt 关闭加载呼吸灯", true, flags[1] && flags[2]);
            eq("未初始化引擎时 HandlerRegistrar.lightOf 安全返回 null", null, HandlerRegistrar.lightOf(null));
            eq("长文 TTS 超时按时长自适应 (>25s, 不再 12s 截断)", true,
                    VoiceGateway.calcMp3PlaybackTimeoutMs(35000, 210000) >= 40000L);
            eq("离线 TTS 等待按文本字数自适应 (>35s)", true,
                    VoiceGateway.calcLocalTtsWaitMs("花儿为什么这样红主要是因为植物细胞中含有花青素和类胡萝卜素等色素物质它们在不同酸碱度和光照温度条件下会呈现出红色或紫红色并受基因调控与传粉需求影响") > 35000L);
            eq("低能量单字幻觉过滤 rms=30 Yeah.", true,
                    VoiceGateway.isLowEnergyNoiseHallucination("Yeah。", 30));
            eq("正常音量正常对话不误过滤 rms=136", false,
                    VoiceGateway.isLowEnergyNoiseHallucination("花儿为什么这样红？", 136));
            eq("EdgeTtsClient 识别 429 限流状态码", true, EdgeTtsClient.isRateLimitStatus(429));
        } catch (Exception e) {
            eq("lightLamp 灭灯测试无异常", true, false);
        }

        // --- 当前播放信息查询与随机放歌防误吸 ---
        String[] infoPhrases = {
                "当前正在播放的歌曲",
                "现在播放的是什么歌",
                "正在播放哪首歌",
                "这首歌是谁唱的",
                "查询当前播放信息"
        };
        for (int i = 0; i < infoPhrases.length; i++) {
            IntentRouter.Decision dInfo = IntentRouter.decide(infoPhrases[i], false, false);
            eq("播放信息查询 [" + infoPhrases[i] + "] -> player.info",
                    "player.info", dInfo.action);
        }
        IntentRouter.Decision randSong = IntentRouter.decide("播放歌曲", false, false);
        eq("随机点歌 [播放歌曲] 不被 player.info 误吸", "MUSIC", randSong.route.name());
        IntentRouter.Decision askSongs = IntentRouter.decide("周杰伦有什么歌", false, false);
        eq("普通问答 [周杰伦有什么歌] -> FALLBACK", "FALLBACK", askSongs.route.name());

        String mixLocalGoodbye = "{\"local_asr\":[{\"engine_mode\":\"mix\",\"result_type\":\"full\","
                + "\"recognition_result\":\"{\\\"rc\\\":0,\\\"text\\\":\\\"再见\\\",\\\"service\\\":\\\"cn.yunzhisheng.setting\\\"}\"}]}";
        eq("提取 mix local_asr 嵌套 JSON text=再见", "再见", VoiceGateway.extractFactoryAsrText(mixLocalGoodbye, true));
        IntentRouter.Decision byeDec = VoiceGateway.decideFactoryFallbackRoute(mixLocalGoodbye, false, false, false, true);
        eq("mix local_asr 再见 -> LOCAL_ACTION/exit_chat", "exit_chat", byeDec == null ? "" : byeDec.action);

        // --- "我在" 播报结束时未经历录音停止，绝不能误灭唤醒白灯 ---
        final boolean[] ttsLightFlags = new boolean[2]; // [0]=interrupt, [1]=ttsEnd
        Object guardDummyLight = new Object() {
            @SuppressWarnings("unused")
            public void onInterrupt() { ttsLightFlags[0] = true; }
            @SuppressWarnings("unused")
            public void onTTSEnd() { ttsLightFlags[1] = true; }
            @SuppressWarnings("unused")
            public void onRecognizeStop() { }
        };
        VoiceGateway.onFactoryWakeup(null, guardDummyLight, null);
        VoiceGateway.turnOffLoadingLampIfActive(null, guardDummyLight);
        eq("我在结束(未录音停止)不触发 onInterrupt/onTTSEnd", true, !ttsLightFlags[0] && !ttsLightFlags[1]);
        VoiceGateway.onFactoryRecordingStop();
        VoiceGateway.turnOffLoadingLampIfActive(null, guardDummyLight);
        eq("录音停止后 TTS 结束仅触发 onTTSEnd 灭加载灯", true, !ttsLightFlags[0] && ttsLightFlags[1]);

        // --- "点歌十年" 路由 + 兜底相关性排序 + 屏蔽开机音效开关同步 ---
        IntentRouter.Decision orderTen = IntentRouter.decide("点歌十年", false, false);
        eq("点歌十年 -> MUSIC 路由且歌名为 十年", "MUSIC:十年", orderTen.route + ":" + orderTen.query);

        try {
            org.json.JSONArray fb = new org.json.JSONArray();
            org.json.JSONObject fb50 = new org.json.JSONObject();
            fb50.put("title", "五十年以后"); fb50.put("artist", "海来阿木"); fb50.put("url", "u1");
            org.json.JSONObject fb10 = new org.json.JSONObject();
            fb10.put("title", "十年"); fb10.put("artist", "陈奕迅"); fb10.put("url", "u2");
            fb.put(fb50); fb.put(fb10);
            org.json.JSONArray fbSorted = VoiceGateway.sortFallbackTracksByRelevance("十年", fb);
            eq("兜底搜歌十年把 十年 排在 五十年以后 前", "十年", fbSorted.optJSONObject(0).optString("title"));
        } catch (Exception e) {
            eq("兜底搜歌相关性重排无异常", true, false);
        }

        try {
            org.json.JSONObject mb = new org.json.JSONObject();
            mb.put("mute_boot_sound", true);
            VoiceGateway.writeConfig(null, mb);
            eq("mute_boot_sound=true 时 DevCfgHook.isBootSoundMuted 返回 true", true, DevCfgHook.isBootSoundMuted(null));
            eq("readConfig 回显 mute_boot_sound=true", true, VoiceGateway.readConfig(null).optBoolean("mute_boot_sound", false));
            mb.put("mute_boot_sound", false);
            VoiceGateway.writeConfig(null, mb);
            eq("mute_boot_sound=false 恢复默认", false, DevCfgHook.isBootSoundMuted(null));
        } catch (Exception e) {
            eq("mute_boot_sound 同步校验无异常", true, false);
        }

        // --- 原厂云端 FORECAST 天气解析 & mix 离线误吸防抖 ---
        String forecastJson = "{\"net_nlu\":[{\"code\":\"FORECAST\",\"data\":{\"result\":{"
                + "\"cityName\":\"徐州\",\"focusDateIndex\":0,\"weatherDays\":["
                + "{\"weather\":\"雪\",\"currentTemperature\":0,\"highestTemperature\":1,\"lowestTemperature\":0,\"wind\":\"2级(东北风)\"},"
                + "{\"weather\":\"大雪转小雨\",\"highestTemperature\":1,\"lowestTemperature\":-2,\"wind\":\"微风(东北风)\"}"
                + "]}}}]}";
        eq("formatUnisoundWeatherText 今天徐州",
                "徐州今天天气雪，当前0度，最高1度，最低0度，2级(东北风)",
                VoiceGateway.formatUnisoundWeatherText(forecastJson, 0, "徐州"));
        eq("formatUnisoundWeatherText 明天徐州",
                "徐州明天天气大雪转小雨，最高1度，最低-2度，微风(东北风)",
                VoiceGateway.formatUnisoundWeatherText(forecastJson, 1, "徐州"));
        eq("formatUnisoundWeatherText 城市不匹配返回空以改查目标城市",
                "", VoiceGateway.formatUnisoundWeatherText(forecastJson, 0, "北京"));

        String mixLocalCollect = "{\"local_asr\":[{\"engine_mode\":\"mix\",\"result_type\":\"full\",\"recognition_result\":\"{\\\"text\\\":\\\"收藏\\\"}\"}]}";
        eq("isMixModeLocalResult 识别 mix 模式", true, VoiceGateway.isMixModeLocalResult(mixLocalCollect));
        String offlineLocalOnly = "{\"local_asr\":[{\"engine_mode\":\"local\",\"result_type\":\"full\",\"recognition_result\":\"暂停\"}]}";
        eq("isMixModeLocalResult 放行纯 local 模式", false, VoiceGateway.isMixModeLocalResult(offlineLocalOnly));
        eq("isQWeatherErrorReply 拦截 404 错误提示以便降级", true,
                VoiceGateway.isQWeatherErrorReply("获取徐州天气失败: Geo API failed: 404"));
        eq("isQWeatherErrorReply 放行正常和风预报文本", false,
                VoiceGateway.isQWeatherErrorReply("徐州今天雪，当前0度，最高1度，最低0度"));

        // --- mix 离线误吸彻底屏蔽：不启动抢占定时器、低分不兜底、仅高分留作 onASRError 兜底 ---
        VoiceGateway.onFactoryWakeup(null, null, null);
        String mixFakePause = "{\"local_asr\":[{\"engine_mode\":\"mix\",\"result_type\":\"full\","
                + "\"recognition_result\":\"{\\\"text\\\":\\\"暂停\\\"}\",\"score\":-44.87}]}";
        eq("mix 低分误听暂停被消费且不触发执行", true,
                VoiceGateway.onFactoryAsrResult(null, null, null, mixFakePause, false)
                        && !VoiceGateway.isFactoryHandled() && !VoiceGateway.hasPendingLocalAsr());
        String mixFakeVol = "{\"local_asr\":[{\"engine_mode\":\"mix\",\"result_type\":\"full\","
                + "\"recognition_result\":\"{\\\"text\\\":\\\"增加声音\\\"}\",\"score\":-28.61}]}";
        eq("mix 非指令 FALLBACK 同样被吞掉不漏给原厂", true,
                VoiceGateway.onFactoryAsrResult(null, null, null, mixFakeVol, false)
                        && !VoiceGateway.isFactoryHandled() && !VoiceGateway.hasPendingLocalAsr());
        String mixHighBye = "{\"local_asr\":[{\"engine_mode\":\"mix\",\"result_type\":\"full\","
                + "\"recognition_result\":\"{\\\"text\\\":\\\"再见\\\"}\",\"score\":-7.32}]}";
        eq("mix 高置信命令仅暂存为断网兜底且不抢占云端", true,
                VoiceGateway.onFactoryAsrResult(null, null, null, mixHighBye, false)
                        && !VoiceGateway.isFactoryHandled() && VoiceGateway.hasPendingLocalAsr());
        VoiceGateway.onFactoryAsrResult(null, null, null,
                "{\"net_asr\":[{\"engine_mode\":\"mix\",\"result_type\":\"partial\",\"last_result\":true,\"recognition_result\":\"\"}]}", true);
        eq("云端通道返回即使为空也清空待兜底离线候选", false, VoiceGateway.hasPendingLocalAsr());

        // --- XunfeiClient 纯 Java 协议单测 + ASR/TTS 独立组合与多主备解析 ---
        String xfB64 = XunfeiClient.base64Encode("R1-Xunfei".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        eq("XunfeiClient Base64 往返编解码", "R1-Xunfei",
                new String(XunfeiClient.base64Decode(xfB64), java.nio.charset.StandardCharsets.UTF_8));
        try {
            String authQ = XunfeiClient.buildAuthQuery("iat-api.xfyun.cn", "/v2/iat", "k1", "sec1", new java.util.Date(0L));
            eq("XunfeiClient 鉴权串包含 host/date/authorization", true,
                    authQ.contains("authorization=") && authQ.contains("date=") && authQ.contains("host=iat-api.xfyun.cn"));
        } catch (Exception e) {
            eq("XunfeiClient 鉴权无异常", true, false);
        }
        byte[] extWav = new byte[56];
        System.arraycopy("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, extWav, 0, 4);
        System.arraycopy("WAVE".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, extWav, 8, 4);
        System.arraycopy("fmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, extWav, 12, 4);
        extWav[16] = 18; // 非标准 18B fmt 块
        System.arraycopy("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, extWav, 38, 4);
        extWav[42] = 10;
        extWav[46] = 0x5A;
        eq("XunfeiClient stripWavHeader 按 chunk 剥离扩展头", (byte) 0x5A, XunfeiClient.stripWavHeader(extWav)[0]);

        eq("splitMulti 逗号/换行去重拆箱", "[http://a:8090, http://b:8090]",
                VoiceGateway.splitMulti("http://a:8090,\nhttp://b:8090; http://a:8090").toString());
        java.util.List<String[]> xfPairs = VoiceGateway.splitXunfeiCredentials(
                "app1", "key1\nkey2", "sec1,sec2");
        eq("splitXunfeiCredentials 单 AppID 配多 Key/Secret 生成 2 组主备", 2, xfPairs.size());
        eq("splitXunfeiCredentials 第 2 组配对正确", "app1|key2|sec2",
                xfPairs.get(1)[0] + "|" + xfPairs.get(1)[1] + "|" + xfPairs.get(1)[2]);

        try {
            org.json.JSONObject combo = new org.json.JSONObject();
            combo.put("gw_enabled", true);
            combo.put("gw_asr_chain", "unisound,gateway_sf,xf");
            combo.put("gw_tts_chain", "edge,xf,local");
            VoiceGateway.writeConfig(null, combo);
            eq("ASR 首选 unisound 时不拦截离线麦克风接管(isActive=false)", false, VoiceGateway.isActive(null));
            eq("ASR 含备选 sf_direct 时 hasNonUnisoundAsr=true", true, VoiceGateway.hasNonUnisoundAsr());
            eq("gateway_sf 自动平滑迁为 sf_direct 并保留顺序", "[unisound, sf_direct, xf]", VoiceGateway.effectiveAsrChain().toString());
            eq("effectiveTtsChain 保留顺序", "[edge, xf, local]", VoiceGateway.effectiveTtsChain().toString());

            // EdgeTtsClient 纯 Java 协议单元测试
            String gec1 = EdgeTtsClient.generateSecMsGec(1700000000000L);
            eq("EdgeTtsClient Sec-MS-GEC 为 64 位大写十六进制", true, gec1.matches("^[0-9A-F]{64}$"));
            eq("EdgeTtsClient formatVoiceName 标准中文音色",
                    "Microsoft Server Speech Text to Speech Voice (zh-CN, XiaoxiaoNeural)",
                    EdgeTtsClient.formatVoiceName("zh-CN-XiaoxiaoNeural"));
            eq("EdgeTtsClient formatVoiceName 东北方言音色",
                    "Microsoft Server Speech Text to Speech Voice (zh-CN-liaoning, XiaobeiNeural)",
                    EdgeTtsClient.formatVoiceName("zh-CN-liaoning-XiaobeiNeural"));
            eq("EdgeTtsClient escapeXml 转义特殊字符", "1 &lt; 2 &amp; &quot;ok&quot;",
                    EdgeTtsClient.escapeXml("1 < 2 & \"ok\""));
            byte[] binHdr = ("Path:audio\r\nContent-Type:audio/mpeg\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
            byte[] fakeFrame = new byte[2 + binHdr.length + 3];
            fakeFrame[0] = (byte) ((binHdr.length >> 8) & 0xFF);
            fakeFrame[1] = (byte) (binHdr.length & 0xFF);
            System.arraycopy(binHdr, 0, fakeFrame, 2, binHdr.length);
            fakeFrame[2 + binHdr.length] = 0x11;
            fakeFrame[2 + binHdr.length + 1] = 0x22;
            fakeFrame[2 + binHdr.length + 2] = 0x33;
            byte[] mp3Out = EdgeTtsClient.extractAudioFromBinaryFrame(fakeFrame);
            eq("EdgeTtsClient 提取二进制音频载荷长度=3", 3, mp3Out.length);
            eq("EdgeTtsClient 识别 turn.end 文本帧", true, EdgeTtsClient.isTurnEndTextFrame("Path:turn.end\r\n\r\n{}"));
            eq("EdgeTtsClient 403 Date 时钟偏移解析成功", true,
                    EdgeTtsClient.adjustClockSkewFromDate("Sun, 13 Dec 2026 05:00:00 GMT"));

            org.json.JSONObject sfEmpty = VoiceGateway.testSiliconFlow(null, new org.json.JSONObject());
            eq("testSiliconFlow 缺 Key 返回 E_BAD_ARG", "E_BAD_ARG", sfEmpty.optString("err"));
            org.json.JSONObject xfEmpty = VoiceGateway.testXunfei(null, new org.json.JSONObject());
            eq("testXunfei 缺三件套返回 E_BAD_ARG", "E_BAD_ARG", xfEmpty.optString("err"));
            org.json.JSONObject dbEmpty = VoiceGateway.testDoubao(null, new org.json.JSONObject());
            eq("testDoubao 缺 Token 返回 E_BAD_ARG", "E_BAD_ARG", dbEmpty.optString("err"));
            byte[] probePcm = AsrProbeSampleData.getPcm16k();
            byte[] probeWav = AsrProbeSampleData.getWav16k();
            eq("AsrProbeSampleData PCM 解压长度正确", 80000, probePcm.length);
            eq("AsrProbeSampleData WAV 长度与 RIFF 头正确", true,
                    probeWav.length == 80044 && probeWav[0] == 'R' && probeWav[1] == 'I' && probeWav[2] == 'F' && probeWav[3] == 'F');

            // --- DoubaoClient 二进制帧编解码 + V3 TTS NDJSON + 资源路由单测 ---
            byte[] reqFrame = DoubaoClient.encodeClientFrame(
                    DoubaoClient.MSG_FULL_CLIENT_REQ, DoubaoClient.FLAG_NONE,
                    DoubaoClient.SER_JSON, DoubaoClient.COMP_GZIP,
                    DoubaoClient.buildAsrFullRequestJson().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            eq("DoubaoClient 请求帧魔数 0x11 0x10 0x11", true,
                    reqFrame.length > 8 && reqFrame[0] == 0x11 && reqFrame[1] == 0x10 && reqFrame[2] == 0x11);

            byte[] saucJson = "{\"result\":{\"text\":\"花儿为什么这样红\"}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            java.io.ByteArrayOutputStream gzOut = new java.io.ByteArrayOutputStream();
            java.util.zip.GZIPOutputStream gz = new java.util.zip.GZIPOutputStream(gzOut);
            gz.write(saucJson);
            gz.close();
            byte[] gzBytes = gzOut.toByteArray();
            java.io.ByteArrayOutputStream srvRaw = new java.io.ByteArrayOutputStream();
            srvRaw.write(0x11);
            srvRaw.write((DoubaoClient.MSG_FULL_SERVER_RESP << 4) | DoubaoClient.FLAG_LAST_WITH_SEQ);
            srvRaw.write((DoubaoClient.SER_JSON << 4) | DoubaoClient.COMP_GZIP);
            srvRaw.write(0x00);
            srvRaw.write(0); srvRaw.write(0); srvRaw.write(0); srvRaw.write(7); // seq=7
            srvRaw.write((gzBytes.length >>> 24) & 0xFF);
            srvRaw.write((gzBytes.length >>> 16) & 0xFF);
            srvRaw.write((gzBytes.length >>> 8) & 0xFF);
            srvRaw.write(gzBytes.length & 0xFF);
            srvRaw.write(gzBytes);
            DoubaoClient.ServerFrame sfParsed = DoubaoClient.parseServerFrame(srvRaw.toByteArray());
            eq("DoubaoClient parseServerFrame 解析末帧与文本", "true|花儿为什么这样红",
                    sfParsed.isLast + "|" + DoubaoClient.extractSaucText(sfParsed.payload));

            eq("DoubaoClient inferTtsResource uranus -> seed-tts-2.0",
                    "seed-tts-2.0", DoubaoClient.inferTtsResource("zh_female_vv_uranus_bigtts", ""));
            eq("DoubaoClient inferTtsResource mars/moon -> seed-tts-1.0",
                    "seed-tts-1.0", DoubaoClient.inferTtsResource("zh_female_cancan_mars_bigtts", "seed-tts-2.0"));

            String ndjson = "{\"code\":0,\"data\":\"" + WsClient.base64Encode("ABC".getBytes(java.nio.charset.StandardCharsets.US_ASCII)) + "\"}\n"
                    + "{\"code\":0,\"data\":\"" + WsClient.base64Encode("DE".getBytes(java.nio.charset.StandardCharsets.US_ASCII)) + "\"}\n"
                    + "{\"code\":20000000,\"message\":\"OK\",\"data\":null}\n";
            byte[] mergedAudio = DoubaoClient.parseV3TtsNdjson(
                    new java.io.ByteArrayInputStream(ndjson.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            eq("DoubaoClient parseV3TtsNdjson 拼接流式音频与忽略 20000000 结束哨兵",
                    "ABCDE", new String(mergedAudio, java.nio.charset.StandardCharsets.US_ASCII));

            java.util.Map<String, String> dbHdr1 = DoubaoClient.buildAuthHeaders("aid1", "tok1", "res1", true);
            eq("DoubaoClient AppID 模式使用 X-Api-App-Key", "aid1", dbHdr1.get("X-Api-App-Key"));
            java.util.Map<String, String> dbHdr2 = DoubaoClient.buildAuthHeaders("", "apikey1", "res1", false);
            eq("DoubaoClient 单 Key 模式使用 X-Api-Key", "apikey1", dbHdr2.get("X-Api-Key"));

            // --- AI SSE 流式解析与句末断句 / [CMD:...] 标签屏蔽单测 ---
            eq("extractSseDelta 提取 delta.content", "花青素",
                    VoiceGateway.extractSseDelta("{\"choices\":[{\"delta\":{\"content\":\"花青素\"}}]}"));
            eq("extractSseDelta [DONE] 返回空", "", VoiceGateway.extractSseDelta("[DONE]"));

            VoiceGateway.SseSentenceSplitter sp = new VoiceGateway.SseSentenceSplitter();
            java.util.List<String> chunks = new java.util.ArrayList<String>();
            sp.appendDelta("花儿为什么这么红，主要是细胞里的", chunks);
            eq("SseSentenceSplitter 首句超过阈值遇逗号极速切出", "花儿为什么这么红，",
                    chunks.isEmpty() ? "" : chunks.get(0));
            chunks.clear();
            sp.appendDelta("**花青素**浓度约为3.14毫克。", chunks);
            eq("SseSentenceSplitter 小数点不误切分且去除 markdown", "主要是细胞里的花青素浓度约为3.14毫克。",
                    chunks.isEmpty() ? "" : chunks.get(0));
            chunks.clear();
            sp.flushRemaining(chunks);
            eq("SseSentenceSplitter flush 无残留", 0, chunks.size());

            VoiceGateway.SseSentenceSplitter cmdSp = new VoiceGateway.SseSentenceSplitter();
            java.util.List<String> cmdChunks = new java.util.ArrayList<String>();
            cmdSp.appendDelta("[CMD:vol", cmdChunks);
            eq("SseSentenceSplitter 未闭合 [CMD: 不提前抢播", 0, cmdChunks.size());
            cmdSp.appendDelta("ume|50]已为您把音量调至50%。", cmdChunks);
            eq("SseSentenceSplitter 剥离 [CMD:...] 后仅播报正文", "已为您把音量调至50%。",
                    cmdChunks.isEmpty() ? "" : cmdChunks.get(0));

            org.json.JSONObject dbCombo = new org.json.JSONObject();
            dbCombo.put("gw_enabled", true);
            dbCombo.put("gw_asr_chain", "doubao,sf_direct");
            dbCombo.put("gw_tts_chain", "doubao,edge,local");
            dbCombo.put("ai_stream", false);
            VoiceGateway.writeConfig(null, dbCombo);
            eq("配置写入 doubao ASR/TTS 链顺序生效", "[doubao, sf_direct]|[doubao, edge, local]",
                    VoiceGateway.effectiveAsrChain().toString() + "|" + VoiceGateway.effectiveTtsChain().toString());
            eq("ai_stream 配置开关回显 false", false, VoiceGateway.readConfig(null).optBoolean("ai_stream", true));
            eq("流式 TTS 失败回退跳过已失败在线引擎直接从 local 开始", 2,
                    VoiceGateway.streamingFallbackStartIndex(VoiceGateway.effectiveTtsChain(), true));
            eq("流式 TTS 无 local 时回退索引越过在线引擎直接兜底本地", 2,
                    VoiceGateway.streamingFallbackStartIndex(java.util.Arrays.asList("doubao", "edge"), true));

            org.json.JSONObject dbLegacyTts = new org.json.JSONObject();
            dbLegacyTts.put("gw_enabled", true);
            dbLegacyTts.put("gw_tts_chain", "");
            dbLegacyTts.put("gw_tts_engine", "doubao");
            VoiceGateway.writeConfig(null, dbLegacyTts);
            eq("旧字段 gw_tts_engine=doubao 自动展开主备 TTS 链", "[doubao, edge, xf, local]",
                    VoiceGateway.effectiveTtsChain().toString());

            Object fakeCtx = FakeContext.create();
            eq("在线 TTS 为首选时 shouldTakeOverStockPlayTts=true", true,
                    VoiceGateway.shouldTakeOverStockPlayTts(fakeCtx));
            VoiceGateway.writeConfig(fakeCtx, new org.json.JSONObject("{\"gw_tts_chain\":\"local,doubao\"}"));
            eq("local 为首选时 shouldTakeOverStockPlayTts=false", false,
                    VoiceGateway.shouldTakeOverStockPlayTts(fakeCtx));

            VoiceGateway.markLocalTtsPassThroughForTest("本地兜底透传");
            eq("consumeLocalTtsPassThrough 首次消费放行", true,
                    VoiceGateway.consumeLocalTtsPassThrough("本地兜底透传"));
            eq("consumeLocalTtsPassThrough 不可重复消费", false,
                    VoiceGateway.consumeLocalTtsPassThrough("本地兜底透传"));

            VoiceGateway.onFactoryWakeup(null, null, fakeCtx);
            VoiceGateway.onFactoryTtsPlayingEnd(null, null);
            Thread.sleep(30);
            VoiceGateway.onFactoryRecordingStop();
            eq("原厂 TTS 结束进入拾音至录音停止打点供备选 ASR 检测声道", true, VoiceGateway.lastRecordedDurationMs() >= 15L);

            eq("Doubao 2.0 鉴权/资源报错触发 1.0 降级", true,
                    DoubaoClient.shouldFallbackAsrResource("HTTP 403 resource permission denied"));
            eq("Doubao 普通超时不触发 1.0 降级", false,
                    DoubaoClient.shouldFallbackAsrResource("SocketTimeoutException"));

            // AI 主备配置解析 & 阻塞模式主模型抛异常时自动故障转移到备模型
            org.json.JSONObject bkDisCfg = new org.json.JSONObject(
                    "{\"ai_backup_enabled\":false,\"ai_backup_base_url\":\"http://127.0.0.1:9999/v1\",\"ai_backup_model\":\"bk\"}");
            eq("ai_backup_enabled=false 禁用备用模型", true,
                    VoiceGateway.resolveAiBackupConfig(bkDisCfg, "http://127.0.0.1:8888/v1", "k1", "m1") == null);

            org.json.JSONObject bkInheritCfg = new org.json.JSONObject(
                    "{\"ai_backup_enabled\":true,\"ai_backup_base_url\":\"\",\"ai_backup_api_key\":\"\",\"ai_backup_model\":\"Qwen/Qwen3-8B\"}");
            String[] resolvedBk = VoiceGateway.resolveAiBackupConfig(
                    bkInheritCfg, "https://api.example.com/v1", "k-main", "deepseek-chat");
            eq("备用地址/密钥留空时复用主模型配置并切换备用模型名",
                    "https://api.example.com/v1|k-main|Qwen/Qwen3-8B",
                    resolvedBk == null ? "null" : (resolvedBk[0] + "|" + resolvedBk[1] + "|" + resolvedBk[2]));

            com.sun.net.httpserver.HttpServer aiMock = com.sun.net.httpserver.HttpServer.create(
                    new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            final int aiPort = aiMock.getAddress().getPort();
            final java.util.List<String> seenModels = new java.util.ArrayList<String>();
            aiMock.createContext("/v1/chat/completions", new com.sun.net.httpserver.HttpHandler() {
                @Override
                public void handle(com.sun.net.httpserver.HttpExchange ex) throws IOException {
                    String body = readAll(ex.getRequestBody());
                    String m;
                    try {
                        org.json.JSONObject req = new org.json.JSONObject(body);
                        m = req.optString("model", "");
                    } catch (org.json.JSONException je) {
                        throw new IOException(je);
                    }
                    seenModels.add(m);
                    if ("primary-bad".equals(m)) {
                        byte[] err = "{\"error\":\"rate_limit\"}".getBytes("UTF-8");
                        ex.sendResponseHeaders(429, err.length);
                        ex.getResponseBody().write(err);
                        ex.close();
                        return;
                    }
                    byte[] ok = "{\"choices\":[{\"message\":{\"content\":\"备用模型已接管\"}}]}".getBytes("UTF-8");
                    ex.sendResponseHeaders(200, ok.length);
                    ex.getResponseBody().write(ok);
                    ex.close();
                }
            });
            aiMock.start();
            try {
                org.json.JSONObject wcVals = new org.json.JSONObject();
                wcVals.put("ai_enabled", true);
                wcVals.put("ai_base_url", "http://127.0.0.1:" + aiPort + "/v1");
                wcVals.put("ai_api_key", "sk-main");
                wcVals.put("ai_model", "primary-bad");
                wcVals.put("ai_backup_enabled", true);
                wcVals.put("ai_backup_base_url", "");
                wcVals.put("ai_backup_api_key", "");
                wcVals.put("ai_backup_model", "backup-ok");
                WebConfigBridge.write(fakeCtx, wcVals);
                java.util.concurrent.atomic.AtomicBoolean aiFailed = new java.util.concurrent.atomic.AtomicBoolean(false);
                String aiReply = VoiceGateway.callDirectLlm(fakeCtx, "测试主备切换", aiFailed);
                eq("阻塞模式主模型 429 自动故障转移到备用模型", "备用模型已接管", aiReply);
                eq("阻塞模式先尝试主模型再尝试备模型", "[primary-bad, backup-ok]", seenModels.toString());
            } finally {
                aiMock.stop(0);
            }

            org.json.JSONObject restoreOff = new org.json.JSONObject();
            restoreOff.put("gw_enabled", false);
            restoreOff.put("ai_stream", true);
            restoreOff.put("ai_backup_enabled", false);
            restoreOff.put("gw_asr_chain", "");
            restoreOff.put("gw_tts_chain", "");
            VoiceGateway.writeConfig(null, restoreOff);
        } catch (Exception e) {
            eq("ASR/TTS 与 EdgeTtsClient 测试无异常", true, false);
        }
    }

    private static void checkPlaybackWakeupSync() throws Exception {
        java.util.List<String> mainWords = java.util.Collections.singletonList("小智小智");
        java.util.List<String> idleWords = PlaybackWakeupSync.buildTargetWords(mainWords, null, false);
        eq("非播放态仅保留主唤醒词", true, idleWords.size() == 1 && "小智小智".equals(idleWords.get(0)));

        java.util.List<String> playWords = PlaybackWakeupSync.buildTargetWords(mainWords, null, true);
        eq("播放态保留自定义主唤醒词", true, playWords.contains("小智小智"));
        eq("播放态包含原厂暂停播放", true, playWords.contains("暂停播放"));
        eq("播放态包含原厂继续播放", true, playWords.contains("继续播放"));
        eq("播放态包含原厂下一首", true, playWords.contains("下一首"));
        eq("播放态包含扩展停止播放", true, playWords.contains("停止播放"));

        java.util.List<String> shuffled = new java.util.ArrayList<String>(playWords);
        java.util.Collections.reverse(shuffled);
        eq("sameWordSet 对顺序不敏感", true, PlaybackWakeupSync.sameWordSet(playWords, shuffled));

        JSONObject playingSt = new JSONObject("{\"ok\":true,\"data\":{\"available\":true,\"playing\":true,\"playState\":1}}");
        eq("playing=true 判定播放期", true, PlaybackWakeupSync.isPlaybackWakeupActive(playingSt, false));
        JSONObject pausedSt = new JSONObject("{\"ok\":true,\"data\":{\"available\":true,\"playing\":false,\"playState\":2}}");
        eq("playState=2(MEDIA_PAUSED) 退出播放期免唤醒（防误起播）", false, PlaybackWakeupSync.isPlaybackWakeupActive(pausedSt, true));
        JSONObject userPausedPlayingSt = new JSONObject("{\"ok\":true,\"data\":{\"available\":true,\"playing\":true,\"playState\":1,\"userPaused\":true}}");
        eq("userPaused=true 强制退出播放期免唤醒", false, PlaybackWakeupSync.isPlaybackWakeupActive(userPausedPlayingSt, true));
        JSONObject preparingSt = new JSONObject("{\"ok\":true,\"data\":{\"available\":true,\"playing\":false,\"playState\":3}}");
        eq("playState=3(MEDIA_PREPARING) 保持播放期", true, PlaybackWakeupSync.isPlaybackWakeupActive(preparingSt, false));
        JSONObject bufStartSt = new JSONObject("{\"ok\":true,\"data\":{\"available\":true,\"playing\":false,\"playState\":6}}");
        eq("playState=6(MEDIA_BUFFERING_START) 保持播放期", true, PlaybackWakeupSync.isPlaybackWakeupActive(bufStartSt, false));
        JSONObject bufEndSt = new JSONObject("{\"ok\":true,\"data\":{\"available\":true,\"playing\":false,\"playState\":7}}");
        eq("playState=7(MEDIA_BUFFERING_END) 保持播放期", true, PlaybackWakeupSync.isPlaybackWakeupActive(bufEndSt, false));
        JSONObject errSt = new JSONObject("{\"ok\":true,\"data\":{\"available\":true,\"playing\":false,\"playState\":4}}");
        eq("playState=4(MEDIA_PLAY_ERROR) 退出播放期", false, PlaybackWakeupSync.isPlaybackWakeupActive(errSt, true));
        JSONObject compSt = new JSONObject("{\"ok\":true,\"data\":{\"available\":true,\"playing\":false,\"playState\":5}}");
        eq("playState=5(MEDIA_COMPLETED) 退出播放期", false, PlaybackWakeupSync.isPlaybackWakeupActive(compSt, true));
        JSONObject stoppedSt = new JSONObject("{\"ok\":true,\"data\":{\"available\":true,\"playing\":false,\"playState\":0}}");
        eq("playState=0(MEDIA_STOPPED) 退出播放期", false, PlaybackWakeupSync.isPlaybackWakeupActive(stoppedSt, true));
        eq("player.state 暂不可达(null)保持原状态", true, PlaybackWakeupSync.isPlaybackWakeupActive(null, true));

        JSONObject wakeNormalSt = new JSONObject("{\"ok\":true,\"data\":{\"available\":true,\"playState\":2,\"userPaused\":false,\"pauseEpoch\":3}}");
        eq("未触发手动暂停允许唤醒恢复", false, VoiceGateway.shouldSkipWakeupResume(wakeNormalSt, 3L));
        JSONObject userPausedSt = new JSONObject("{\"ok\":true,\"data\":{\"available\":true,\"playState\":2,\"userPaused\":true,\"pauseEpoch\":3}}");
        eq("userPaused=true 禁止唤醒自动续播", true, VoiceGateway.shouldSkipWakeupResume(userPausedSt, 3L));
        JSONObject epochChangedSt = new JSONObject("{\"ok\":true,\"data\":{\"available\":true,\"playState\":2,\"userPaused\":false,\"pauseEpoch\":4}}");
        eq("pauseEpoch 递增禁止唤醒自动续播", true, VoiceGateway.shouldSkipWakeupResume(epochChangedSt, 3L));
        JSONObject stoppedWakeSt = new JSONObject("{\"ok\":true,\"data\":{\"available\":true,\"playState\":0,\"userPaused\":false,\"pauseEpoch\":3}}");
        eq("playState=0 禁止唤醒自动续播", true, VoiceGateway.shouldSkipWakeupResume(stoppedWakeSt, 3L));

        eq("识别唤醒词修改成功反馈文案", true, VoiceGateway.isUpdateWakeupWordFeedback("唤醒词修改成功"));
        eq("识别唤醒词修改失败反馈文案", true, VoiceGateway.isUpdateWakeupWordFeedback("当前网络异常，唤醒词修改失败"));
        eq("普通播报不误判为唤醒词修改反馈", false, VoiceGateway.isUpdateWakeupWordFeedback("好的，已暂停播放"));

        final java.util.Map<Object, Boolean> node1Map = new java.util.HashMap<Object, Boolean>();
        final java.util.Map<Object, Boolean> node2Map = new java.util.HashMap<Object, Boolean>();
        node1Map.put("UPDATE_WAKEUPWORD", Boolean.TRUE);
        node2Map.put("UPDATE_WAKEUPWORD", Boolean.TRUE);
        class FakeAttr {
            private final java.util.Map<Object, Boolean> map;
            private final Object key;
            FakeAttr(java.util.Map<Object, Boolean> map, Object key) { this.map = map; this.key = key; }
            public Object getAndRemove() { return map.remove(key); }
        }
        class FakeCtx {
            FakeCtx next;
            private final java.util.Map<Object, Boolean> map;
            FakeCtx(java.util.Map<Object, Boolean> map) { this.map = map; }
            public boolean hasAttr(Object k) { return map.containsKey(k); }
            public Object attr(Object k) { return new FakeAttr(map, k); }
        }
        class FakePipeline {
            FakeCtx head;
            FakePipeline(FakeCtx head) { this.head = head; }
        }
        FakeCtx ctx1 = new FakeCtx(node1Map);
        FakeCtx ctx2 = new FakeCtx(node2Map);
        ctx1.next = ctx2;
        FakePipeline pipe = new FakePipeline(ctx1);
        int clearedCount = EngineBridge.clearUpdateWakeupWordAttr(pipe, null, "UPDATE_WAKEUPWORD");
        eq("clearUpdateWakeupWordAttr 清理全部残留节点", 2, clearedCount);
        eq("clearUpdateWakeupWordAttr 移除后节点不再残留", false, node1Map.containsKey("UPDATE_WAKEUPWORD") || node2Map.containsKey("UPDATE_WAKEUPWORD"));

        String[] expectedActions = {
                "暂停播放", "LOCAL_ACTION:pause",
                "停止播放", "LOCAL_ACTION:stop",
                "继续播放", "LOCAL_ACTION:resume",
                "上一首", "LOCAL_ACTION:prev",
                "下一首", "LOCAL_ACTION:next",
                "上一首歌", "LOCAL_ACTION:prev",
                "下一首歌", "LOCAL_ACTION:next",
                "上一条新闻", "HUB_OP:news.prev",
                "下一条新闻", "HUB_OP:news.next",
                "随便来首歌", "MUSIC:",
                "音量增大", "LOCAL_ACTION:volume_up",
                "音量减小", "LOCAL_ACTION:volume_down"
        };
        for (int i = 0; i < expectedActions.length; i += 2) {
            IntentRouter.Decision d = IntentRouter.decide(expectedActions[i], false, false);
            eq("免唤醒词 [" + expectedActions[i] + "] 路由",
                    expectedActions[i + 1], d.route + ":" + d.action);
        }

        // --- QQ 直连 /direct/qq 搜歌响应兼容 (items vs body.song.list) & gw_xf_voice 同步 ---
        JSONObject qqItemsPayload = new JSONObject("{\"code\":0,\"data\":{\"song\":{\"items\":[{\"mid\":\"001ABC\",\"name\":\"十年\",\"file\":{\"media_mid\":\"002XYZ\"}}]}}}");
        org.json.JSONArray parsedItems = VoiceGateway.parseQqSearchSongs(qqItemsPayload, "十年");
        eq("parseQqSearchSongs 解析 DirectMusicProxy items", 1, parsedItems.length());
        eq("parseQqSearchSongs URL 含 id 与 mmid",
                "http://127.0.0.1:8080/play?id=001ABC&mmid=002XYZ&type=qq",
                parsedItems.getJSONObject(0).optString("url"));

        JSONObject qqBodyPayload = new JSONObject("{\"code\":0,\"data\":{\"body\":{\"song\":{\"list\":[{\"mid\":\"003DEF\",\"name\":\"浮夸\",\"media_mid\":\"004UVW\"}]}}}}");
        org.json.JSONArray parsedBody = VoiceGateway.parseQqSearchSongs(qqBodyPayload, "浮夸");
        eq("parseQqSearchSongs 解析 Docker body.song.list", 1, parsedBody.length());
        eq("parseQqSearchSongs Docker fallback media_mid",
                "http://127.0.0.1:8080/play?id=003DEF&mmid=004UVW&type=qq",
                parsedBody.getJSONObject(0).optString("url"));

        JSONObject xfCfg = new JSONObject();
        xfCfg.put("gw_xf_voice", "xiaofeng");
        VoiceGateway.writeConfig(null, xfCfg);
        eq("gw_xf_voice 写入并可读回", "xiaofeng", VoiceGateway.readConfig(null).optString("xf_voice"));

        // --- 小智 V2.0.8 复刻能力单测：我的节目与按书续播 / 按歌手连播与随机池 / 纯夜灯 / 独立闹钟音量 / 顶部按键 ---
        IntentRouter.Decision progAdd = IntentRouter.decide("收藏这本书", false, false);
        eq("收藏这本书 -> HUB_OP prog.add", "HUB_OP:prog.add", progAdd.route + ":" + progAdd.action);
        IntentRouter.Decision progRm = IntentRouter.decide("取消收藏这本书", false, false);
        eq("取消收藏这本书 -> HUB_OP prog.remove", "HUB_OP:prog.remove", progRm.route + ":" + progRm.action);
        IntentRouter.Decision progPlay = IntentRouter.decide("播放我的节目", false, false);
        eq("播放我的节目 -> HUB_OP prog.play", "HUB_OP:prog.play", progPlay.route + ":" + progPlay.action);
        IntentRouter.Decision bkResLast = IntentRouter.decide("继续听上次那本", false, false);
        eq("继续听上次那本 -> HUB_OP book.play(resume)", "HUB_OP:book.play:true:",
                bkResLast.route + ":" + bkResLast.action + ":" + bkResLast.args.optBoolean("resume") + ":" + bkResLast.args.optString("q"));
        IntentRouter.Decision bkResName = IntentRouter.decide("继续听三体", false, false);
        eq("继续听三体 -> HUB_OP book.play(q=三体)", "HUB_OP:book.play:true:三体",
                bkResName.route + ":" + bkResName.action + ":" + bkResName.args.optBoolean("resume") + ":" + bkResName.args.optString("q"));

        IntentRouter.Decision art1 = IntentRouter.decide("放周杰伦的歌", false, false);
        eq("放周杰伦的歌 -> music.play.artist 周杰伦", "HUB_OP:music.play.artist:周杰伦:12",
                art1.route + ":" + art1.action + ":" + art1.args.optString("artist") + ":" + art1.args.optInt("count"));
        IntentRouter.Decision art2 = IntentRouter.decide("来5首邓丽君", false, false);
        eq("来5首邓丽君 -> music.play.artist 邓丽君 count=5", "HUB_OP:music.play.artist:邓丽君:5",
                art2.route + ":" + art2.action + ":" + art2.args.optString("artist") + ":" + art2.args.optInt("count"));
        IntentRouter.Decision randOnline = IntentRouter.decide("随机播放在线音乐", false, false);
        eq("随机播放在线音乐 -> music.random", "HUB_OP:music.random", randOnline.route + ":" + randOnline.action);
        IntentRouter.Decision randBatch = IntentRouter.decide("换一批", false, false);
        eq("换一批 -> music.random", "HUB_OP:music.random", randBatch.route + ":" + randBatch.action);

        IntentRouter.Decision nightOn = IntentRouter.decide("夜灯只开下面的灯调成暖橙亮度20", false, false);
        eq("夜灯设置 -> LIGHT light.night.set", "LIGHT:light.night.set:true:bottom:#FF8C1A:20",
                nightOn.route + ":" + nightOn.action + ":" + nightOn.args.optBoolean("enabled")
                        + ":" + nightOn.args.optString("part") + ":" + nightOn.args.optString("color")
                        + ":" + nightOn.args.optInt("brightness"));
        IntentRouter.Decision nightOff = IntentRouter.decide("关夜灯", false, false);
        eq("关夜灯 -> LIGHT light.night.set false", "LIGHT:light.night.set:false",
                nightOff.route + ":" + nightOff.action + ":" + nightOff.args.optBoolean("enabled"));
        IntentRouter.Decision lightOff = IntentRouter.decide("把灯关掉", false, false);
        eq("把灯关掉 -> LIGHT light.power false", "LIGHT:light.power:false",
                lightOff.route + ":" + lightOff.action + ":" + lightOff.args.optBoolean("on"));

        IntentRouter.Decision lightDemo1 = IntentRouter.decide("展示一下灯光", false, false);
        eq("展示一下灯光 -> LIGHT light.demo rainbow", "LIGHT:light.demo:rainbow:10000",
                lightDemo1.route + ":" + lightDemo1.action + ":" + lightDemo1.args.optString("effect") + ":" + lightDemo1.args.optInt("durationMs"));
        IntentRouter.Decision lightDemo2 = IntentRouter.decide("把彩虹灯打开给我看看", false, false);
        eq("把彩虹灯打开给我看看 -> LIGHT light.demo rainbow", "LIGHT:light.demo:rainbow",
                lightDemo2.route + ":" + lightDemo2.action + ":" + lightDemo2.args.optString("effect"));
        IntentRouter.Decision lightDemo3 = IntentRouter.decide("操控灯光给我看", false, false);
        eq("操控灯光给我看 -> LIGHT light.demo rainbow", "LIGHT:light.demo:rainbow",
                lightDemo3.route + ":" + lightDemo3.action + ":" + lightDemo3.args.optString("effect"));
        IntentRouter.Decision lightDemo4 = IntentRouter.decide("播放七彩灯光", false, false);
        eq("播放七彩灯光 -> LIGHT light.effect rainbow", "LIGHT:light.effect:rainbow",
                lightDemo4.route + ":" + lightDemo4.action + ":" + lightDemo4.args.optString("effect"));
        IntentRouter.LlmCommandResult llmDemo = IntentRouter.parseLlmCommand("[CMD:light|rainbow]好的，这就给你展示彩虹灯。");
        eq("LLM [CMD:light|rainbow] -> LIGHT light.demo", "LIGHT:light.demo:rainbow:10000",
                llmDemo.command.route + ":" + llmDemo.command.action + ":" + llmDemo.command.args.optString("effect") + ":" + llmDemo.command.args.optInt("durationMs"));
        eq("LLM [CMD:light|rainbow] 剥离标签保留口语", "好的，这就给你展示彩虹灯。", llmDemo.cleanReply);
        IntentRouter.LlmCommandResult llmDemoDef = IntentRouter.parseLlmCommand("[CMD:light|demo]看好了。");
        eq("LLM [CMD:light|demo] -> LIGHT light.demo rainbow", "LIGHT:light.demo:rainbow",
                llmDemoDef.command.route + ":" + llmDemoDef.command.action + ":" + llmDemoDef.command.args.optString("effect"));
        IntentRouter.LlmCommandResult llmLightOff = IntentRouter.parseLlmCommand("[CMD:light|off]已关灯。");
        eq("LLM [CMD:light|off] -> LIGHT light.power false", "LIGHT:light.power:false",
                llmLightOff.command.route + ":" + llmLightOff.command.action + ":" + llmLightOff.command.args.optBoolean("on"));
        eq("clampAsrBackSilMs 下限钳位 400", 400, VoiceGateway.clampAsrBackSilMs(100));
        eq("clampAsrBackSilMs 正常值 1500", 1500, VoiceGateway.clampAsrBackSilMs(1500));
        eq("clampAsrBackSilMs 上限钳位 5000", 5000, VoiceGateway.clampAsrBackSilMs(9000));
        eq("calcFrontSilTimeoutMs 25s 钳位为 5000ms", 5000, EngineBridge.calcFrontSilTimeoutMs(25));
        eq("calcFrontSilTimeoutMs 3s 保留 3000ms", 3000, EngineBridge.calcFrontSilTimeoutMs(3));
        eq("calcFrontSilTimeoutMs 30s 钳位为 5000ms", 5000, EngineBridge.calcFrontSilTimeoutMs(30));

        IntentRouter.Decision alVol = IntentRouter.decide("闹钟音量调到75", false, false);
        eq("闹钟音量调到75 -> cfg.set alarm.volume=75", "HUB_OP:cfg.set:alarm.volume:75",
                alVol.route + ":" + alVol.action + ":" + alVol.args.optString("key") + ":" + alVol.args.optInt("value"));

        AlarmBridge.handle("vol", new JSONObject("{\"volume\":72}"));
        eq("AlarmBridge vol 设置并读回", 72, AlarmBridge.handle("list", new JSONObject()).optJSONObject("data").optInt("volume"));
        VoiceGateway.writeConfig(null, new JSONObject("{\"night_light_enabled\":true,\"alarm_volume\":55,\"gw_doubao_asr_stream\":false,\"gw_xf_asr_stream\":false,\"gw_asr_stream\":false,\"gw_tts_stream\":false}"));
        eq("VoiceGateway night_light_enabled 同步", true, VoiceGateway.readConfig(null).optBoolean("night_light_enabled"));
        eq("VoiceGateway doubao_asr_stream 关闭", false, VoiceGateway.readConfig(null).optBoolean("doubao_asr_stream", true));
        eq("VoiceGateway xf_asr_stream 关闭", false, VoiceGateway.readConfig(null).optBoolean("xf_asr_stream", true));
        eq("VoiceGateway gw_asr_stream 关闭", false, VoiceGateway.readConfig(null).optBoolean("gw_asr_stream", true));
        eq("VoiceGateway gw_tts_stream 关闭", false, VoiceGateway.readConfig(null).optBoolean("gw_tts_stream", true));
        VoiceGateway.writeConfig(null, new JSONObject("{\"gw_doubao_asr_stream\":true,\"gw_xf_asr_stream\":true,\"gw_asr_stream\":true,\"gw_tts_stream\":true}"));
        eq("VoiceGateway 流式开关恢复开启", true, VoiceGateway.readConfig(null).optBoolean("doubao_asr_stream", false)
                && VoiceGateway.readConfig(null).optBoolean("xf_asr_stream", false)
                && VoiceGateway.readConfig(null).optBoolean("gw_asr_stream", false)
                && VoiceGateway.readConfig(null).optBoolean("gw_tts_stream", false));
        GatewayAsrStreamClient.Endpoint epHttp = GatewayAsrStreamClient.parseStreamEndpoint("http://192.168.1.11:8090/");
        eq("GW WS http->ws endpoint", "false:192.168.1.11:8090:/asr_stream",
                epHttp == null ? "null" : (epHttp.tls + ":" + epHttp.host + ":" + epHttp.port + ":" + epHttp.path));
        GatewayAsrStreamClient.Endpoint epHttps = GatewayAsrStreamClient.parseStreamEndpoint("https://gw.example.com/r1/");
        eq("GW WS https->wss endpoint", "true:gw.example.com:443:/r1/asr_stream",
                epHttps == null ? "null" : (epHttps.tls + ":" + epHttps.host + ":" + epHttps.port + ":" + epHttps.path));
        VoiceGateway.resetGatewayHealthForTest();
        String multiGw = "http://192.168.1.12:8090,http://192.168.1.11:8090";
        eq("GW 初始顺序保持主优先", "http://192.168.1.12:8090", VoiceGateway.orderedGatewayUrls(multiGw).get(0));
        VoiceGateway.markGatewayUnhealthy("http://192.168.1.12:8090");
        eq("GW 主网关冷却中自动优先备网关", "http://192.168.1.11:8090", VoiceGateway.orderedGatewayUrls(multiGw).get(0));
        eq("GW 主网关仍在冷却列表中", true, VoiceGateway.isGatewayInCooldown("http://192.168.1.12:8090"));
        VoiceGateway.markGatewayHealthy("http://192.168.1.12:8090");
        eq("GW 主网关恢复健康切回首位", "http://192.168.1.12:8090", VoiceGateway.orderedGatewayUrls(multiGw).get(0));
        VoiceGateway.resetGatewayHealthForTest();
        eq("VoiceGateway alarm_volume 同步", 55, AlarmBridge.getAlarmVolume());
        VoiceGateway.writeConfig(null, new JSONObject("{\"night_light_enabled\":false}"));
        eq("TopKeyController 非响铃单击放行", false, TopKeyController.onClick());
    }

    private static void checkLatencyAndDockerGateway() throws Exception {
        // 1. LivePcmTailer 声道缓存、160ms 快速锁定与飘移重校准测试
        LivePcmTailer.resetChannelCache();
        eq("detectChannelCount 1ch", 1, LivePcmTailer.detectChannelCount(32000L, 1000L));
        eq("detectChannelCount 2ch", 2, LivePcmTailer.detectChannelCount(64000L, 1000L));
        eq("detectChannelCount 4ch", 4, LivePcmTailer.detectChannelCount(128000L, 1000L));

        java.io.File tmpDir = java.nio.file.Files.createTempDirectory("r1-pcm-tailer-test").toFile();
        try {
            final java.io.File pcm1 = new java.io.File(tmpDir, "turn1.pcm");
            java.io.FileOutputStream fos1 = new java.io.FileOutputStream(pcm1);
            // 写入 4160 帧 4声道（33280B = 260ms 真实 4ch 16kHz 16-bit 语音数据），只在 ch2 写强信号
            byte[] buf1 = new byte[4160 * 8];
            for (int f = 0; f < 4160; f++) {
                short s = (short) ((f % 32 < 16) ? 3000 : -3000);
                int off = f * 8 + 2 * 2;
                buf1[off] = (byte) (s & 0xFF);
                buf1[off + 1] = (byte) ((s >>> 8) & 0xFF);
            }
            fos1.write(buf1);
            fos1.close();

            java.util.concurrent.atomic.AtomicBoolean aborted1 = new java.util.concurrent.atomic.AtomicBoolean(false);
            java.util.concurrent.atomic.AtomicBoolean stop1 = new java.util.concurrent.atomic.AtomicBoolean(true);
            java.util.concurrent.atomic.AtomicLong dur1 = new java.util.concurrent.atomic.AtomicLong(260L);
            java.io.ByteArrayOutputStream cap1 = new java.io.ByteArrayOutputStream();
            final java.io.ByteArrayOutputStream emitted1 = new java.io.ByteArrayOutputStream();
            LivePcmTailer.tailLoop(
                    tmpDir,
                    new java.util.HashMap<String, Long>(),
                    System.currentTimeMillis() - 100L,
                    1280,
                    aborted1,
                    stop1,
                    dur1,
                    cap1,
                    new LivePcmTailer.ChunkConsumer() {
                        @Override
                        public void onChunk(byte[] monoPcmChunk) {
                            emitted1.write(monoPcmChunk, 0, monoPcmChunk.length);
                        }

                        @Override
                        public void onTail(byte[] monoPcmTail) {
                            if (monoPcmTail != null && monoPcmTail.length > 0) {
                                emitted1.write(monoPcmTail, 0, monoPcmTail.length);
                            }
                        }
                    },
                    "[test-pcm1]");
            eq("LivePcmTailer 轮1 提取 4ch ch2 单声道输出非空", true, emitted1.size() >= 1600);
            eq("LivePcmTailer 轮1 缓存声道数=4", 4, LivePcmTailer.cachedChannels());
            eq("LivePcmTailer 轮1 缓存最佳通道=2", 2, LivePcmTailer.cachedBestChannel());

            // 轮2：直接命中缓存，零等待快速推流
            java.util.Map<String, Long> snap2 = LivePcmTailer.snapshotPcmFiles(tmpDir);
            final java.io.File pcm2 = new java.io.File(tmpDir, "turn2.pcm");
            java.io.FileOutputStream fos2 = new java.io.FileOutputStream(pcm2);
            fos2.write(buf1);
            fos2.close();
            java.util.concurrent.atomic.AtomicBoolean stop2 = new java.util.concurrent.atomic.AtomicBoolean(true);
            java.util.concurrent.atomic.AtomicLong dur2 = new java.util.concurrent.atomic.AtomicLong(260L);
            java.io.ByteArrayOutputStream cap2 = new java.io.ByteArrayOutputStream();
            final java.io.ByteArrayOutputStream emitted2 = new java.io.ByteArrayOutputStream();
            LivePcmTailer.tailLoop(
                    tmpDir, snap2, System.currentTimeMillis() - 100L, 1280,
                    new java.util.concurrent.atomic.AtomicBoolean(false), stop2, dur2, cap2,
                    new LivePcmTailer.ChunkConsumer() {
                        @Override
                        public void onChunk(byte[] c) { emitted2.write(c, 0, c.length); }
                        @Override
                        public void onTail(byte[] t) { if (t != null) emitted2.write(t, 0, t.length); }
                    },
                    "[test-pcm2]");
            eq("LivePcmTailer 轮2 命中缓存秒锁出流", true, emitted2.size() == emitted1.size());
            LivePcmTailer.resetChannelCache();
        } finally {
            java.io.File[] fs = tmpDir.listFiles();
            if (fs != null) {
                for (int i = 0; i < fs.length; i++) fs[i].delete();
            }
            tmpDir.delete();
        }

        // 2. XunfeiClient 流式帧构造与结果结构测试
        String f0 = XunfeiClient.buildIatFrame("xf_app_1", 0, new byte[]{1, 2, 3, 4});
        JSONObject j0 = new JSONObject(f0);
        eq("XunfeiClient 首帧 status=0 & app_id 正确", "0:xf_app_1",
                j0.getJSONObject("data").optInt("status") + ":" + j0.getJSONObject("common").optString("app_id"));
        String f2 = XunfeiClient.buildIatFrame("xf_app_1", 2, new byte[0]);
        eq("XunfeiClient 尾帧 status=2", 2, new JSONObject(f2).getJSONObject("data").optInt("status"));
        XunfeiClient.StreamingResult xsr = new XunfeiClient.StreamingResult("今天天气", new byte[]{9, 8}, "");
        eq("XunfeiClient StreamingResult 字段可读", "今天天气:2:", xsr.text + ":" + xsr.monoPcm.length + ":" + xsr.error);

        // 3. Docker R1 语音网关 + OpenAI 兼容网关本地真 HTTP 联测
        com.sun.net.httpserver.HttpServer gwSrv = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        final int gwPort = gwSrv.getAddress().getPort();
        final byte[] fakeMp3 = new byte[128];
        fakeMp3[0] = 'I'; fakeMp3[1] = 'D'; fakeMp3[2] = '3';

        gwSrv.createContext("/r1/health", new com.sun.net.httpserver.HttpHandler() {
            @Override
            public void handle(com.sun.net.httpserver.HttpExchange ex) throws IOException {
                byte[] b = "{\"sf_asr\":true,\"ack_cached\":3}".getBytes("UTF-8");
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
            }
        });
        gwSrv.createContext("/r1/asr", new com.sun.net.httpserver.HttpHandler() {
            @Override
            public void handle(com.sun.net.httpserver.HttpExchange ex) throws IOException {
                readAll(ex.getRequestBody());
                byte[] b = "{\"text\":\"R1网关识别结果\",\"engine\":\"sf\"}".getBytes("UTF-8");
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
            }
        });
        gwSrv.createContext("/r1/tts", new com.sun.net.httpserver.HttpHandler() {
            @Override
            public void handle(com.sun.net.httpserver.HttpExchange ex) throws IOException {
                readAll(ex.getRequestBody());
                ex.getResponseHeaders().add("Content-Type", "audio/mpeg");
                ex.sendResponseHeaders(200, fakeMp3.length);
                ex.getResponseBody().write(fakeMp3);
                ex.close();
            }
        });
        gwSrv.createContext("/oai/v1/models", new com.sun.net.httpserver.HttpHandler() {
            @Override
            public void handle(com.sun.net.httpserver.HttpExchange ex) throws IOException {
                String auth = String.valueOf(ex.getRequestHeaders().getFirst("Authorization"));
                if (!"Bearer sk-gw-test".equals(auth)) {
                    byte[] eb = "{\"error\":\"unauth\"}".getBytes("UTF-8");
                    ex.sendResponseHeaders(401, eb.length);
                    ex.getResponseBody().write(eb);
                    ex.close();
                    return;
                }
                byte[] b = "{\"data\":[{\"id\":\"whisper-1\"}]}".getBytes("UTF-8");
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
            }
        });
        gwSrv.createContext("/oai/v1/audio/transcriptions", new com.sun.net.httpserver.HttpHandler() {
            @Override
            public void handle(com.sun.net.httpserver.HttpExchange ex) throws IOException {
                String reqBody = readAll(ex.getRequestBody());
                String auth = String.valueOf(ex.getRequestHeaders().getFirst("Authorization"));
                boolean ok = "Bearer sk-gw-test".equals(auth) && reqBody.contains("whisper-1");
                byte[] b = (ok ? "{\"text\":\"OpenAI兼容识别成功\"}" : "{\"text\":\"\"}").getBytes("UTF-8");
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, b.length);
                ex.getResponseBody().write(b);
                ex.close();
            }
        });
        gwSrv.createContext("/oai/v1/audio/speech", new com.sun.net.httpserver.HttpHandler() {
            @Override
            public void handle(com.sun.net.httpserver.HttpExchange ex) throws IOException {
                String reqBody = readAll(ex.getRequestBody());
                String auth = String.valueOf(ex.getRequestHeaders().getFirst("Authorization"));
                if (!"Bearer sk-gw-test".equals(auth) || !reqBody.contains("\"voice\":\"nova\"")) {
                    ex.sendResponseHeaders(400, -1);
                    ex.close();
                    return;
                }
                ex.getResponseHeaders().add("Content-Type", "audio/mpeg");
                ex.sendResponseHeaders(200, fakeMp3.length);
                ex.getResponseBody().write(fakeMp3);
                ex.close();
            }
        });
        gwSrv.createContext("/oai-compat/health", new com.sun.net.httpserver.HttpHandler() {
            @Override
            public void handle(com.sun.net.httpserver.HttpExchange ex) throws IOException {
                ex.sendResponseHeaders(404, -1);
                ex.close();
            }
        });
        gwSrv.start();
        try {
            String r1Url = "http://127.0.0.1:" + gwPort + "/r1";
            String oaiUrl = "http://127.0.0.1:" + gwPort + "/oai/v1";
            String probeUrl = "http://127.0.0.1:" + gwPort + "/oai-compat";

            JSONObject gwCfg = new JSONObject();
            gwCfg.put("gw_url", r1Url);
            gwCfg.put("gw_protocol", "auto");
            gwCfg.put("gw_api_key", "sk-gw-test");
            gwCfg.put("gw_openai_asr_model", "whisper-1");
            gwCfg.put("gw_tts_model", "tts-1");
            gwCfg.put("gw_tts_voice", "nova");
            gwCfg.put("gw_llm_route", "gateway");
            gwCfg.put("gw_asr_chain", "gw,sf_direct");
            gwCfg.put("gw_tts_chain", "gw,edge,local");
            VoiceGateway.writeConfig(null, gwCfg);

            JSONObject readBack = VoiceGateway.readConfig(null);
            eq("VoiceGateway readConfig 保留 gw_url", r1Url, readBack.optString("gw_url"));
            eq("VoiceGateway readConfig 保留 gw_llm_route", "gateway", readBack.optString("gw_llm_route"));
            eq("VoiceGateway readConfig 保留 gw_tts_voice", "nova", readBack.optString("gw_tts_voice"));

            JSONObject pingR1 = VoiceGateway.testGateway(null, new JSONObject("{\"url\":\"" + r1Url + "\"}"));
            eq("testGateway 自动识别 R1 Docker 网关", "true:r1_gateway",
                    pingR1.optBoolean("ok") + ":" + pingR1.getJSONObject("data").optString("protocol"));

            JSONObject pingOai = VoiceGateway.testGateway(null, new JSONObject(
                    "{\"url\":\"" + oaiUrl + "\",\"gw_api_key\":\"sk-gw-test\"}"));
            eq("testGateway 自动识别 OpenAI 兼容网关", "true:openai",
                    pingOai.optBoolean("ok") + ":" + pingOai.getJSONObject("data").optString("protocol"));

            eq("detectGatewayProtocol /health 404 推断 openai", "openai",
                    VoiceGateway.detectGatewayProtocol(probeUrl));

            byte[] dummyWav = new byte[]{82, 73, 70, 70, 36, 0, 0, 0, 87, 65, 86, 69, 102, 109, 116, 32};
            eq("R1 Docker 网关 /asr 识别返回", "R1网关识别结果",
                    VoiceGateway.transcribeViaGatewayChain(null, dummyWav, new boolean[1]));
            byte[] r1Audio = VoiceGateway.synthesizeViaGatewaySingle(null, r1Url, "auto", "", "tts-1", "测试", "zh-CN-XiaoxiaoNeural", 3000);
            eq("R1 Docker 网关 /tts 合成返回 MP3", 128, r1Audio == null ? -1 : r1Audio.length);

            JSONObject oaiCfg = new JSONObject();
            oaiCfg.put("gw_url", oaiUrl);
            VoiceGateway.writeConfig(null, oaiCfg);
            eq("OpenAI 兼容网关 /v1/audio/transcriptions 识别返回", "OpenAI兼容识别成功",
                    VoiceGateway.transcribeViaGatewayChain(null, dummyWav, new boolean[1]));
            byte[] oaiAudio = VoiceGateway.synthesizeViaGatewaySingle(null, oaiUrl, "auto", "sk-gw-test", "tts-1", "你好", "nova", 3000);
            eq("OpenAI 兼容网关 /v1/audio/speech 合成返回 MP3", 128, oaiAudio == null ? -1 : oaiAudio.length);

            // 验证网关全量 NLU /nlu 返回映射覆盖 HUB_OP / LIGHT / ALARM_ADD / SLEEP_TIMER / BOOK / MUSIC / WEATHER
            IntentRouter.Decision dHub = VoiceGateway.decisionFromGatewayJson(
                    new JSONObject("{\"route\":\"HUB_OP\",\"type\":\"hub_op\",\"action\":\"music.play.artist\",\"args\":{\"artist\":\"周杰伦\",\"count\":5}}"),
                    "放5首周杰伦");
            eq("decisionFromGatewayJson HUB_OP", "HUB_OP:music.play.artist:周杰伦",
                    dHub.route + ":" + dHub.action + ":" + dHub.args.optString("artist"));
            IntentRouter.Decision dLight = VoiceGateway.decisionFromGatewayJson(
                    new JSONObject("{\"route\":\"LIGHT\",\"type\":\"light\",\"action\":\"light.night.set\",\"args\":{\"enabled\":true,\"part\":\"bottom\"}}"),
                    "开夜灯");
            eq("decisionFromGatewayJson LIGHT", "LIGHT:light.night.set:bottom",
                    dLight.route + ":" + dLight.action + ":" + dLight.args.optString("part"));
            IntentRouter.Decision dLegacyRemind = VoiceGateway.decisionFromGatewayJson(
                    new JSONObject("{\"type\":\"action\",\"action\":\"remind\",\"args\":{\"hour\":8,\"minute\":30},\"text\":\"好的\"}"),
                    "8点半提醒我");
            eq("decisionFromGatewayJson 兼容旧 remind -> ALARM_ADD", "ALARM_ADD:add:8:30",
                    dLegacyRemind.route + ":" + dLegacyRemind.action + ":" + dLegacyRemind.args.optInt("hour") + ":" + dLegacyRemind.args.optInt("minute"));
            IntentRouter.Decision dHa = VoiceGateway.decisionFromGatewayJson(
                    new JSONObject("{\"route\":\"HOME_ASSISTANT\",\"type\":\"home_assistant\",\"query\":\"打开客厅空调\"}"),
                    "打开客厅空调");
            eq("decisionFromGatewayJson HOME_ASSISTANT 交回音箱执行", "HOME_ASSISTANT:打开客厅空调",
                    dHa.route + ":" + dHa.query);
            IntentRouter.Decision dWeather = VoiceGateway.decisionFromGatewayJson(
                    new JSONObject("{\"route\":\"WEATHER\",\"type\":\"weather\",\"args\":{\"city\":\"徐州\",\"dayOffset\":1}}"),
                    "明天徐州天气");
            eq("decisionFromGatewayJson WEATHER 交回音箱执行", "WEATHER:徐州:1",
                    dWeather.route + ":" + dWeather.args.optString("city") + ":" + dWeather.args.optInt("dayOffset"));

            // 还原默认测试配置以免污染后续用例
            JSONObject reset = new JSONObject();
            reset.put("gw_url", "");
            reset.put("gw_protocol", "auto");
            reset.put("gw_api_key", "");
            reset.put("gw_llm_route", "device");
            reset.put("gw_asr_chain", "sf_direct,xf");
            reset.put("gw_tts_chain", "edge,xf,local");
            VoiceGateway.writeConfig(null, reset);
        } finally {
            gwSrv.stop(0);
        }
    }

    private static boolean isLoopbackOnly() {
        // 连 127.0.0.1 能通；连本机非回环 IP 应该被拒
        String lan = firstLanIp();
        if (lan == null) {
            System.out.println("  (跳过局域网侧校验：本机没有非回环 IPv4)");
            return true;
        }
        try {
            Socket s = new Socket();
            s.connect(new java.net.InetSocketAddress(lan, port), 800);
            s.close();
            return false;
        } catch (IOException expected) {
            return true;
        }
    }

    private static String firstLanIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> en =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                java.util.Enumeration<java.net.InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    java.net.InetAddress a = as.nextElement();
                    if (a instanceof java.net.Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignore) { }
        return null;
    }

    private static boolean canConnect() {
        try {
            Socket s = new Socket();
            s.connect(new java.net.InetSocketAddress("127.0.0.1", port), 500);
            s.close();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // ---------------- HTTP 小工具 ----------------

    private static final class Reply {
        int code;
        JSONObject json;
    }

    private static JSONObject getJson(String path) throws Exception {
        return get(path).json;
    }

    private static Reply get(String path) throws Exception {
        return http("GET", path, null);
    }

    private static Reply post(String path, String body) throws Exception {
        return http("POST", path, body);
    }

    private static Reply http(String method, String path, String body) throws Exception {
        URL u = new URL("http://127.0.0.1:" + port + path);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(2000);
        c.setReadTimeout(3000);
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            byte[] b = body.getBytes("UTF-8");
            c.setRequestProperty("Content-Length", String.valueOf(b.length));
            OutputStream o = c.getOutputStream();
            o.write(b);
            o.flush();
            o.close();
        }
        Reply r = new Reply();
        r.code = c.getResponseCode();
        InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
        String s = readAll(in);
        r.json = new JSONObject(s.trim().isEmpty() ? "{}" : s);
        c.disconnect();
        return r;
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[2048];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    // ---------------- 断言 ----------------

    private static void eq(String what, Object expect, Object actual) {
        boolean ok = expect == null ? actual == null : expect.equals(actual);
        if (ok) {
            passed++;
            System.out.println("  PASS " + what);
        } else {
            failed++;
            System.out.println("  FAIL " + what + "  期望=" + expect + " 实际=" + actual);
        }
    }
}
