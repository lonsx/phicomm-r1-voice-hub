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
        checkServer();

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
            final boolean[] flags = new boolean[3]; // [0]=start, [1]=interrupt, [2]=stop
            Object dummyLight = new Object() {
                @SuppressWarnings("unused")
                public void onRecognizeStart() { flags[0] = true; }
                @SuppressWarnings("unused")
                public void onInterrupt() { flags[1] = true; }
                @SuppressWarnings("unused")
                public void onRecognizeStop() { flags[2] = true; }
            };
            VoiceGateway.lightLamp(dummyLight, true);
            eq("lightLamp(true) -> 调用 onRecognizeStart", true, flags[0] && !flags[1]);
            VoiceGateway.lightLamp(dummyLight, false);
            eq("lightLamp(false) -> 调用 onInterrupt 关闭加载呼吸灯", true, flags[1] && flags[2]);
            eq("未初始化引擎时 HandlerRegistrar.lightOf 安全返回 null", null, HandlerRegistrar.lightOf(null));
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
        eq("playState=2(MEDIA_PAUSED) 保持播放期", true, PlaybackWakeupSync.isPlaybackWakeupActive(pausedSt, false));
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
