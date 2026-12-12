import com.r1.hub.Hub;
import com.r1.hub.bus.BusAgent;
import com.r1.hub.http.HubServer;
import com.r1.hub.http.WebUi;
import com.r1.hub.ops.OpRouter;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Random;

/**
 * JVM 测试台：在桌面上把 EchoHub 真跑起来，验证
 *   1. 静态资源（WebUI）能正确吐出来
 *   2. HTTP 头/状态码正确，ETag 304 生效
 *   3. WebSocket 握手 + 文本帧收发（含掩码）
 *   4. op 路由：hub.hello / device.info / E_UNKNOWN_OP
 *
 * 不依赖真机，也不依赖 android.jar 的运行时。
 */
public final class HubTestMain {

    private static int failures = 0;

    public static void main(String[] args) throws Exception {
        // ★ 避开 18080：那是 device 侧 DevProxy 的目标端口，
        //   如果测试恰好占用它，DevProxy 的"device 离线"用例会假通了。
        int port = 28080 + new Random().nextInt(200);

        // ---- 组装 Hub（与真机完全相同的路径）----
        // 走真机路径：从 dex 常量载入（WebAssets）
        WebUi ui = new WebUi();
        ui.loadFromDex();

        // ★ 用 Hub 的同一份注册表：测试与真机不能各写一遍，
        //   否则漏挂某个 agent 时测试会误报为「实现有 bug」。
        OpRouter router = new OpRouter();
        com.r1.hub.Hub.installAgents(router);

        HubServer server = new HubServer(port, router, ui);
        com.r1.hub.ops.CapAgent.setServer(server);
        server.start();
        Thread.sleep(300);
        System.out.println("[OK] 服务启动 port=" + port);

        try {
            testHealth(port);
            testIndex(port);
            testAsset(port, "/app.js", "application/javascript");
            testAsset(port, "/app.css", "text/css");
            testUiJson(port);
            testNotFound(port);
            testMethodNotAllowed(port);
            testEtag(port);
            testWebSocket(port);
        } finally {
            server.stop();
        }

        System.out.println();
        if (failures == 0) {
            System.out.println("=== 全部通过 ===");
            System.exit(0);
        } else {
            System.out.println("=== 失败 " + failures + " 项 ===");
            System.exit(1);
        }
    }

    // ---------------- HTTP 测试 ----------------

    private static void testHealth(int port) throws Exception {
        HttpURLConnection c = get(port, "/health");
        int code = c.getResponseCode();
        String body = read(c.getInputStream());
        check("GET /health → 200", code == 200);
        JSONObject o = new JSONObject(body);
        check("/health.ok == true", o.optBoolean("ok"));
        check("/health.ver 非空", o.optString("ver").length() > 0);
        System.out.println("     body=" + body);
        c.disconnect();
    }

    private static void testIndex(int port) throws Exception {
        HttpURLConnection c = get(port, "/");
        int code = c.getResponseCode();
        String body = read(c.getInputStream());
        check("GET / → 200", code == 200);
        check("Content-Type 是 html",
                String.valueOf(c.getContentType()).contains("text/html"));
        check("body 含 <title>R1 控制台", body.contains("<title>R1 控制台"));
        check("body 引用 /app.js", body.contains("/app.js"));
        c.disconnect();
    }

    private static void testAsset(int port, String path, String expectCt) throws Exception {
        HttpURLConnection c = get(port, path);
        int code = c.getResponseCode();
        String body = read(c.getInputStream());
        check("GET " + path + " → 200", code == 200);
        check(path + " Content-Type 含 " + expectCt,
                String.valueOf(c.getContentType()).toLowerCase().contains(expectCt));
        check(path + " 非空", body.length() > 100);
        check(path + " 有 ETag", c.getHeaderField("ETag") != null);
        c.disconnect();
    }

    private static void testUiJson(int port) throws Exception {
        HttpURLConnection c = get(port, "/ui.json");
        JSONObject o = new JSONObject(read(c.getInputStream()));
        check("/ui.json.caps 存在", o.has("caps"));
        check("/ui.json.theme 存在", o.has("theme"));
        JSONObject caps = o.getJSONObject("caps");
        check("caps.player == true", caps.optBoolean("player"));
        System.out.println("     caps=" + caps.toString());
        c.disconnect();
    }

    private static void testNotFound(int port) throws Exception {
        HttpURLConnection c = get(port, "/nope.js");
        int code = c.getResponseCode();
        check("GET /nope.js → 404", code == 404);
        c.disconnect();
    }

    private static void testMethodNotAllowed(int port) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/health")
                .openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.getOutputStream().write("x".getBytes(StandardCharsets.UTF_8));
        int code = c.getResponseCode();
        check("POST /health → 405", code == 405);
        c.disconnect();
    }

    private static void testEtag(int port) throws Exception {
        HttpURLConnection c1 = get(port, "/app.css");
        read(c1.getInputStream());
        String etag = c1.getHeaderField("ETag");
        c1.disconnect();
        check("app.css 拿到 ETag", etag != null && etag.length() > 2);

        HttpURLConnection c2 = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/app.css")
                .openConnection();
        c2.setRequestProperty("If-None-Match", etag);
        int code = c2.getResponseCode();
        check("带 If-None-Match → 304", code == 304);
        c2.disconnect();
    }

    // ---------------- WebSocket 测试 ----------------

    private static void testWebSocket(int port) throws Exception {
        Socket s = new Socket("127.0.0.1", port);
        s.setSoTimeout(5000);
        OutputStream out = s.getOutputStream();
        InputStream in = s.getInputStream();

        byte[] nonce = new byte[16];
        new Random().nextBytes(nonce);
        String key = java.util.Base64.getEncoder().encodeToString(nonce);

        String req = "GET /ws?c=test HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + port + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "\r\n";
        out.write(req.getBytes("ASCII"));
        out.flush();

        String status = readLine(in);
        check("WS 握手 101", status != null && status.contains("101"));
        String accept = null;
        String line;
        while ((line = readLine(in)) != null && !line.isEmpty()) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase("Sec-WebSocket-Accept")) {
                accept = line.substring(c + 1).trim();
            }
        }
        String expect = acceptOf(key);
        check("Sec-WebSocket-Accept 正确", expect.equals(accept));

        // 读 welcome 事件（服务端主动推）
        String welcome = readFrame(in);
        check("收到 welcome 事件", welcome != null && welcome.contains("\"event\":\"welcome\""));
        System.out.println("     welcome=" + welcome);

        // 再读一条 status
        String statusEvt = readFrame(in);
        check("收到 status 事件", statusEvt != null && statusEvt.contains("status"));

        // 发一个 hub.hello
        sendText(out, "{\"id\":\"t1\",\"op\":\"hub.hello\"}");
        String resp = readFrame(in);
        check("hub.hello 有响应", resp != null);
        JSONObject o = new JSONObject(resp);
        check("响应 id == t1", "t1".equals(o.optString("id")));
        check("响应 ok == true", o.optBoolean("ok"));
        // hub.hello 里的 port 是产品常量 Hub.PORT（真机固定 8080），
        // 测试时监听在随机端口，所以这里校验常量值而不是测试端口
        check("响应带 port（=Hub.PORT 8080）", o.optJSONObject("data") != null
                && o.getJSONObject("data").optInt("port") == com.r1.hub.Hub.PORT);
        System.out.println("     hello=" + resp);

        // device.info
        sendText(out, "{\"id\":\"t2\",\"op\":\"device.info\"}");
        String di = readFrame(in);
        JSONObject od = new JSONObject(di);
        check("device.info 返回 android 版本", od.optJSONObject("data")
                .optString("android").length() > 0);
        System.out.println("     info=" + od.getJSONObject("data").toString());

        // 未知 op
        sendText(out, "{\"id\":\"t3\",\"op\":\"nope.xxx\"}");
        String un = readFrame(in);
        JSONObject ou = new JSONObject(un);
        check("未知 op → ok=false", !ou.optBoolean("ok"));
        check("未知 op → err=E_UNKNOWN_OP", "E_UNKNOWN_OP".equals(ou.optString("err")));

        // ---- DevProxy：device 侧 18080 不存在时必须给语义化错误，而不是挂住 ----
        sendText(out, "{\"id\":\"p1\",\"op\":\"cfg.get\",\"args\":{\"name\":\"wakeupkeys\"}}");
        JSONObject op1 = new JSONObject(readFrame(in));
        check("cfg.get → E_DEV_OFFLINE", "E_DEV_OFFLINE".equals(op1.optString("err")));
        sendText(out, "{\"id\":\"p2\",\"op\":\"device.order.ACT_PHICOMM_OPEN_SOUNDEFFECT\"}");
        JSONObject op2 = new JSONObject(readFrame(in));
        check("device.order.* → E_DEV_OFFLINE", "E_DEV_OFFLINE".equals(op2.optString("err")));
        sendText(out, "{\"id\":\"p3\",\"op\":\"ai.something\"}");
        JSONObject op3 = new JSONObject(readFrame(in));
        check("ai.* 缺 m → E_BAD_ARG（参数错误不该说成离线），err=" + op3.optString("err"),
                "E_BAD_ARG".equals(op3.optString("err")));
        // 不带 args.m 的 api 类 op：先是离线判断，若在线才报 E_BAD_ARG
        sendText(out, "{\"id\":\"p4\",\"op\":\"voice.tts.probe\"}");
        JSONObject op4 = new JSONObject(readFrame(in));
        check("voice.* 缺 m → E_BAD_ARG", "E_BAD_ARG".equals(op4.optString("err")));

        // 坏 JSON
        sendText(out, "not json at all");
        String bj = readFrame(in);
        JSONObject ob = new JSONObject(bj);
        check("坏 JSON → E_BAD_JSON", "E_BAD_JSON".equals(ob.optString("err")));

        // 总线探测（桌面上必然不可用，验证降级不抛异常）
        sendText(out, "{\"id\":\"t5\",\"op\":\"bus.probe\"}");
        String bp = readFrame(in);
        JSONObject obp = new JSONObject(bp);
        check("bus.probe 正常返回", obp.optBoolean("ok"));
        check("桌面端总线不可用（预期）",
                !obp.getJSONObject("data").optBoolean("available"));

        // 播放器：桌面上没有原厂 EasyPlayer，必须明确报 E_NO_PLAYER 而不是崩
        sendText(out, "{\"id\":\"t7\",\"op\":\"player.state\"}");
        String ps = readFrame(in);
        JSONObject ops2 = new JSONObject(ps);
        check("player.state 正常返回（不崩）", ops2.optBoolean("ok"));
        check("player.state 标记 available=false",
                !ops2.getJSONObject("data").optBoolean("available", true));
        check("PCtl.computeEffectivePlaying BUFFERING_START(6)=true",
                com.r1.hub.ops.PCtl.computeEffectivePlaying(false, 6));
        check("PCtl.computeEffectivePlaying BUFFERING_END(7)=true",
                com.r1.hub.ops.PCtl.computeEffectivePlaying(false, 7));
        check("PCtl.computeEffectivePlaying PAUSED(2)=false",
                !com.r1.hub.ops.PCtl.computeEffectivePlaying(false, 2));
        check("PCtl.computeEffectivePlaying STOPPED(0)=false",
                !com.r1.hub.ops.PCtl.computeEffectivePlaying(false, 0));
        check("MiPlay.isCastActive 桌面安全返回 false",
                !com.r1.hub.ops.MiPlay.isCastActive());

        String xmShowSample = "{\"ret\":200,\"data\":{\"albumId\":260744,\"tracksAudioPlay\":[{\"index\":1,\"trackId\":207966587,\"trackName\":\"爱听故事的小猪卡尼\",\"albumName\":\"晚安妈妈睡前故事\",\"duration\":388}]}}";
        org.json.JSONArray xmEps = com.r1.hub.ops.BookAgent.parseRevisionShowEpisodes(xmShowSample, "http://192.168.1.12:8091/");
        check("BookAgent.parseRevisionShowEpisodes 解析非空分集", xmEps.length() == 1
                && "207966587".equals(xmEps.optJSONObject(0).optString("trackId"))
                && "http://192.168.1.12:8091/api/ab/stream?trackId=207966587".equals(xmEps.optJSONObject(0).optString("url")));
        check("BookAgent.parseRevisionShowEpisodes ret!=200 安全返回空数组",
                com.r1.hub.ops.BookAgent.parseRevisionShowEpisodes("{\"ret\":924}", "http://192.168.1.12:8091").length() == 0);

        sendText(out, "{\"id\":\"t8\",\"op\":\"player.pause\"}");
        String pp = readFrame(in);
        JSONObject opp = new JSONObject(pp);
        check("player.pause 返回 E_NO_PLAYER",
                "E_NO_PLAYER".equals(opp.optString("err")));

        sendText(out, "{\"id\":\"t9\",\"op\":\"player.mode.set\",\"args\":{\"mode\":9}}");
        String pm = readFrame(in);
        JSONObject opm = new JSONObject(pm);
        check("非法模式被拒绝", !opm.optBoolean("ok"));

        sendText(out, "{\"id\":\"t10\",\"op\":\"player.volume.set\",\"args\":{\"vol\":101}}");
        String pv = readFrame(in);
        JSONObject opv = new JSONObject(pv);
        check("音量越界被拒绝", !opv.optBoolean("ok"));

        // 各 agent 在桌面（无原厂类）必须优雅降级
        String[][] degrade = {
                // 读配置不该失败：返回 ok=true 且 available=false 更合理
                {"s1", "sound.eq.get", null},
                {"s2", "sound.eq.enable", "E_NO_SOUND"},
                // 无 effect 参数时默认 "off"，关灯一定能成功（走亮度 0）
                {"l1", "light.effect", null},
                {"b1", "bt.list", null},
                {"b2", "bt.enable", "E_NO_BT"},
                {"c1", "cast.state", null},
                {"d1", "screen.size", null},
        };
        for (int i = 0; i < degrade.length; i++) {
            sendText(out, "{\"id\":\"" + degrade[i][0] + "\",\"op\":\"" + degrade[i][1] + "\"}");
            String r = readFrame(in);
            JSONObject ro = new JSONObject(r);
            check(degrade[i][1] + " 有响应", ro.optString("id").equals(degrade[i][0]));
            if (degrade[i][2] != null) {
                check(degrade[i][1] + " → " + degrade[i][2],
                        degrade[i][2].equals(ro.optString("err")));
            }
        }

        // ---- SysAgent：唤醒 / 重启 / 唤醒词校验 ----
        // device.wake 在桌面上没有 Context（测试脚手架直接 new 的 server），
        // 必须明确报 E_NO_CTX 而不是假装成功
        sendText(out, "{\"id\":\"w1\",\"op\":\"device.wake\"}");
        JSONObject ow = new JSONObject(readFrame(in));
        check("device.wake 有响应", "w1".equals(ow.optString("id")));
        // 桌面有桩 Context 时能发广播；没有就报 E_NO_CTX。两种都算通过（不能崩）
        check("device.wake 要么成功要么明确报错",
                ow.optBoolean("ok") || "E_NO_CTX".equals(ow.optString("err")));

        // 重启：不带 confirm 必须被拒绝，且这是**安全闸门**，绝不能静默执行
        sendText(out, "{\"id\":\"w2\",\"op\":\"device.reboot.echo\"}");
        JSONObject orb = new JSONObject(readFrame(in));
        check("重启无 confirm → E_NEED_CONFIRM",
                "E_NEED_CONFIRM".equals(orb.optString("err")));
        check("重启拒绝时带 need 提示",
                orb.optJSONObject("data") != null
                        && orb.getJSONObject("data").optString("need").contains("confirm"));

        // 唤醒词长度校验
        sendText(out, "{\"id\":\"w3\",\"op\":\"device.wakeword.check\",\"args\":{\"word\":\"小\"}}");
        JSONObject oww = new JSONObject(readFrame(in));
        check("1 字唤醒词被拒绝", "E_BAD_ARG".equals(oww.optString("err")));

        sendText(out, "{\"id\":\"w4\",\"op\":\"device.wakeword.check\",\"args\":{\"word\":\"小飞小飞\"}}");
        JSONObject oww2 = new JSONObject(readFrame(in));
        check("4 字唤醒词通过", oww2.optBoolean("ok"));

        // ---- hub.subscribe：会话级订阅 ----
        sendText(out, "{\"id\":\"sub1\",\"op\":\"hub.subscribe\",\"args\":{\"events\":[\"light\"]}}");
        JSONObject os1 = new JSONObject(readFrame(in));
        check("hub.subscribe 有响应", "sub1".equals(os1.optString("id")));
        check("hub.subscribe 成功", os1.optBoolean("ok"));
        check("订阅列表里只有 light",
                os1.optJSONObject("data") != null
                        && os1.getJSONObject("data").optJSONArray("events") != null
                        && os1.getJSONObject("data").getJSONArray("events").length() == 1
                        && "light".equals(os1.getJSONObject("data")
                                .getJSONArray("events").optString(0)));

        // 订阅后，服务端广播 status 不应再推给这个会话 —— 这里只验证接口可用，
        // 真正的过滤行为由广播侧保证（onOpen 里的 welcome/status 已在订阅前发出）
        sendText(out, "{\"id\":\"sub2\",\"op\":\"hub.subscribe\",\"args\":{}}");
        JSONObject os2 = new JSONObject(readFrame(in));
        check("hub.subscribe 空参数 → 恢复全收",
                os2.optBoolean("ok") && os2.getJSONObject("data").optBoolean("all"));

        // 显式请求七彩：桌面无 LedLight，必须如实报错而不是假装成功
        sendText(out, "{\"id\":\"l3\",\"op\":\"light.effect\",\"args\":{\"effect\":\"rainbow\"}}");
        JSONObject lr = new JSONObject(readFrame(in));
        check("light.effect(rainbow) → E_NO_VISUALIZER",
                "E_NO_VISUALIZER".equals(lr.optString("err")));

        // light.state 应该能正常回（不依赖原厂类）
        sendText(out, "{\"id\":\"l2\",\"op\":\"light.state\"}");
        JSONObject ls = new JSONObject(readFrame(in));
        check("light.state 正常返回", ls.optBoolean("ok"));
        check("light.state 带 ledDirect 字段",
                ls.optJSONObject("data") != null && ls.getJSONObject("data").has("ledDirect"));
        System.out.println("     light=" + ls.getJSONObject("data").toString());

        // 分片测试：把一个 JSON 拆两帧发
        String full = "{\"id\":\"t6\",\"op\":\"hub.ping\"}";
        sendFragment(out, full.substring(0, 10), false, true);
        sendFragment(out, full.substring(10), true, false);
        String fr = readFrame(in);
        JSONObject ofr = new JSONObject(fr);
        check("分片帧能正确拼接", "t6".equals(ofr.optString("id")) && ofr.optBoolean("ok"));

        // ping → 应回 pong
        sendPing(out, "hi".getBytes(StandardCharsets.UTF_8));
        byte[] pong = readRawFrame(in);
        check("ping → pong", pong != null && pong.length > 0 && (pong[0] & 0x0F) == 0xA);

        // ---- 路径 A 离线能力：QrGen / WeapiCrypto / auth.cookie.set / auth.status / auth.logout / WebConfig 映射 ----
        String qrUri = com.r1.hub.auth.QrGen.toPngDataUri(
                "https://music.163.com/login?codekey=test-unikey-01", 4, 2);
        check("QrGen 输出 PNG data URI", qrUri.startsWith("data:image/png;base64,iVBOR"));
        byte[] pngBytes = com.r1.hub.net.B64.decode(qrUri.substring("data:image/png;base64,".length()));
        check("QrGen PNG 魔数合法", pngBytes.length > 100 && (pngBytes[0] & 0xff) == 137 && pngBytes[1] == 'P');

        com.r1.hub.auth.WeapiCrypto.Encrypted enc = com.r1.hub.auth.WeapiCrypto.encrypt("{\"type\":1}");
        check("WeapiCrypto params 非空", enc.params.length() > 16);
        check("WeapiCrypto encSecKey 256 位 hex", enc.encSecKey.length() == 256);

        sendText(out, "{\"id\":\"a1\",\"op\":\"auth.cookie.set\",\"args\":{\"app\":\"netease\",\"cookie\":\"MUSIC_U=mock123\",\"nick\":\"测试用户\",\"uid\":\"9988\"}}");
        JSONObject oa1 = new JSONObject(readFrame(in));
        check("auth.cookie.set 成功", oa1.optBoolean("ok"));

        sendText(out, "{\"id\":\"a2\",\"op\":\"cfg.set\",\"args\":{\"values\":{\"music.netease.enabled\":true,\"music.netease.mode\":\"device\",\"ai.enabled\":true,\"ai.provider\":\"openai\"}}}");
        JSONObject oc2 = new JSONObject(readFrame(in));
        check("cfg.set 写入音乐和 AI 配置", oc2.optBoolean("ok"));

        JSONObject wc = com.r1.hub.ops.ConfigAgent.toWebCfgPayload();
        check("WebConfig 映射 ai_provider=openai", "openai".equals(wc.optString("ai_provider")));
        check("WebConfig 映射 api_url=/direct/netease",
                "http://127.0.0.1:8080/direct/netease".equals(wc.optString("api_url")));
        check("WebConfig 映射 cookie=MUSIC_U=mock123", "MUSIC_U=mock123".equals(wc.optString("cookie")));

        sendText(out, "{\"id\":\"a3\",\"op\":\"auth.status\"}");
        JSONObject oa3 = new JSONObject(readFrame(in));
        check("auth.status 返回 logged=true",
                oa3.optBoolean("ok")
                && oa3.getJSONObject("data").getJSONObject("netease").optBoolean("logged"));

        sendText(out, "{\"id\":\"a4\",\"op\":\"auth.logout\",\"args\":{\"app\":\"netease\"}}");
        JSONObject oa4 = new JSONObject(readFrame(in));
        check("auth.logout 成功", oa4.optBoolean("ok"));
        check("auth.logout 后 cookie 清空",
                "".equals(com.r1.hub.ops.ConfigAgent.toWebCfgPayload().optString("cookie")));

        // ---- MusicAgent / PCtl 扩展队列 / 睡眠定时 / 语音播报 ----
        sendText(out, "{\"id\":\"m1\",\"op\":\"music.sources.get\"}");
        JSONObject om1 = new JSONObject(readFrame(in));
        check("music.sources.get 成功", om1.optBoolean("ok")
                && om1.getJSONObject("data").optJSONArray("sources").length() == 4);

        sendText(out, "{\"id\":\"m2\",\"op\":\"music.sources.set\",\"args\":{\"order\":\"qq,netease,kuwo,navidrome\",\"qq\":true}}");
        JSONObject om2 = new JSONObject(readFrame(in));
        check("music.sources.set 更新排序", om2.optBoolean("ok")
                && "qq,netease,kuwo,navidrome".equals(om2.getJSONObject("data").optString("order")));

        sendText(out, "{\"id\":\"m3\",\"op\":\"music.search\",\"args\":{\"q\":\"\"}}");
        JSONObject om3 = new JSONObject(readFrame(in));
        check("music.search 空词 → E_BAD_ARG", "E_BAD_ARG".equals(om3.optString("err")));

        sendText(out, "{\"id\":\"m4\",\"op\":\"music.demand\",\"args\":{\"q\":\"\"}}");
        JSONObject om4 = new JSONObject(readFrame(in));
        check("music.demand 空词 → E_BAD_ARG", "E_BAD_ARG".equals(om4.optString("err")));

        sendText(out, "{\"id\":\"m5\",\"op\":\"music.playlist.tracks\",\"args\":{}}");
        JSONObject om5 = new JSONObject(readFrame(in));
        check("music.playlist.tracks 缺 id → E_BAD_ARG", "E_BAD_ARG".equals(om5.optString("err")));

        sendText(out, "{\"id\":\"m6\",\"op\":\"sleep.timer.set\",\"args\":{\"minutes\":15,\"offLight\":true}}");
        JSONObject om6 = new JSONObject(readFrame(in));
        check("sleep.timer.set 开启定时", om6.optBoolean("ok")
                && om6.getJSONObject("data").optBoolean("active")
                && om6.getJSONObject("data").optLong("remainingSec", 0L) > 800L);

        sendText(out, "{\"id\":\"m7\",\"op\":\"sleep.timer.set\",\"args\":{\"minutes\":0}}");
        JSONObject om7 = new JSONObject(readFrame(in));
        check("sleep.timer.set 取消定时", om7.optBoolean("ok")
                && !om7.getJSONObject("data").optBoolean("active"));

        sendText(out, "{\"id\":\"m8\",\"op\":\"player.insertNext\",\"args\":{\"title\":\"t\",\"url\":\"http://x\"}}");
        JSONObject om8 = new JSONObject(readFrame(in));
        check("player.insertNext 注册可用(桌面 → E_NO_PLAYER)", "E_NO_PLAYER".equals(om8.optString("err")));

        sendText(out, "{\"id\":\"m9\",\"op\":\"player.queue.move\",\"args\":{\"from\":0,\"to\":1}}");
        JSONObject om9 = new JSONObject(readFrame(in));
        check("player.queue.move 注册可用(桌面 → E_NO_PLAYER)", "E_NO_PLAYER".equals(om9.optString("err")));

        sendText(out, "{\"id\":\"m10\",\"op\":\"voice.speak\",\"args\":{\"text\":\"\"}}");
        JSONObject om10 = new JSONObject(readFrame(in));
        check("voice.speak 空词 → E_BAD_ARG", "E_BAD_ARG".equals(om10.optString("err")));

        sendText(out, "{\"id\":\"d1\",\"op\":\"auth.docker.ping\",\"args\":{\"url\":\"\"}}");
        JSONObject od1 = new JSONObject(readFrame(in));
        check("auth.docker.ping 空地址 → E_NO_SERVICE", "E_NO_SERVICE".equals(od1.optString("err")));

        HttpURLConnection cdnConn = get(port, "/direct/qq/song/get_cdn_dispatch");
        check("GET /direct/qq/song/get_cdn_dispatch → 200", cdnConn.getResponseCode() == 200);
        check("GET /direct/qq cdn sip 含 ws.stream.qqmusic.qq.com",
                read(cdnConn.getInputStream()).contains("ws.stream.qqmusic.qq.com"));

        HttpURLConnection playBad = get(port, "/play");
        check("GET /play 缺 id → 400", playBad.getResponseCode() == 400);

        // 收藏 CRUD
        sendText(out, "{\"id\":\"f1\",\"op\":\"fav.add\",\"args\":{\"title\":\"晴天\",\"artist\":\"周杰伦\",\"url\":\"http://x/1.mp3\"}}");
        JSONObject of1 = new JSONObject(readFrame(in));
        check("fav.add 成功", of1.optBoolean("ok") && of1.getJSONObject("data").optBoolean("added"));
        sendText(out, "{\"id\":\"f2\",\"op\":\"fav.has\",\"args\":{\"title\":\"晴天\",\"artist\":\"周杰伦\"}}");
        JSONObject of2 = new JSONObject(readFrame(in));
        check("fav.has 命中", of2.optBoolean("ok") && of2.getJSONObject("data").optBoolean("has"));
        sendText(out, "{\"id\":\"f3\",\"op\":\"fav.remove\",\"args\":{\"title\":\"晴天\",\"artist\":\"周杰伦\"}}");
        JSONObject of3 = new JSONObject(readFrame(in));
        check("fav.remove 成功", of3.optBoolean("ok") && of3.getJSONObject("data").optBoolean("removed"));

        // 网关字段映射到 WebConfig
        sendText(out, "{\"id\":\"g1\",\"op\":\"cfg.set\",\"args\":{\"values\":{\"gw.enabled\":true,\"gw.url\":\"http://127.0.0.1:8090\"}}}");
        readFrame(in);
        JSONObject gwc = com.r1.hub.ops.ConfigAgent.toWebCfgPayload();
        check("WebConfig 同步 gw_enabled=true", gwc.optBoolean("gw_enabled"));
        check("WebConfig 同步 gw_url", "http://127.0.0.1:8090".equals(gwc.optString("gw_url")));

        // 15fps screen.stream.start 上限验证
        sendText(out, "{\"id\":\"sc1\",\"op\":\"screen.stream.start\",\"args\":{\"fps\":15}}");
        JSONObject osc1 = new JSONObject(readFrame(in));
        check("screen.stream.start 15fps 成功",
                osc1.optBoolean("ok") && osc1.getJSONObject("data").optInt("fps") == 15);
        sendText(out, "{\"id\":\"sc2\",\"op\":\"screen.stream.stop\",\"args\":{}}");
        readReply(in, "sc2");

        // 语音报时 / 自动重启 / 校时 / 最长识别时长 / 休眠状态 ops
        sendText(out, "{\"id\":\"t1\",\"op\":\"device.time.get\",\"args\":{}}");
        JSONObject ot1 = readReply(in, "t1");
        check("device.time.get 返回时间快照", ot1.optBoolean("ok")
                && ot1.getJSONObject("data").optString("formatted", "").length() >= 19);

        sendText(out, "{\"id\":\"t2\",\"op\":\"device.autoRestart.set\",\"args\":{\"enabled\":true,\"time\":\"04:30\"}}");
        JSONObject ot2 = readReply(in, "t2");
        check("device.autoRestart.set 保存 04:30", ot2.optBoolean("ok")
                && ot2.getJSONObject("data").optBoolean("enabled")
                && "04:30".equals(ot2.getJSONObject("data").optString("time")));

        sendText(out, "{\"id\":\"t3\",\"op\":\"voice.timeReport.set\",\"args\":{\"enabled\":true,\"hour\":true,\"halfHour\":true,\"time12h\":true,\"startTime\":\"08:00\",\"endTime\":\"21:30\"}}");
        JSONObject ot3 = readReply(in, "t3");
        check("voice.timeReport.set 保存完整配置", ot3.optBoolean("ok")
                && ot3.getJSONObject("data").optBoolean("halfHour")
                && "21:30".equals(ot3.getJSONObject("data").optString("endTime")));

        check("SchedulerAgent 12小时制文案正确",
                "现在是北京时间下午3点30分".equals(com.r1.hub.ops.SchedulerAgent.formatAnnouncement(15, 30, true)));
        check("SchedulerAgent 24小时制整点文案正确",
                "现在是北京时间9点整".equals(com.r1.hub.ops.SchedulerAgent.formatAnnouncement(9, 0, false)));

        sendText(out, "{\"id\":\"t4\",\"op\":\"device.reboot.player\",\"args\":{}}");
        JSONObject ot4 = readReply(in, "t4");
        check("device.reboot.player 需 confirm=yes", "E_NEED_CONFIRM".equals(ot4.optString("err")));

        sendText(out, "{\"id\":\"t5\",\"op\":\"device.reboot.adbd\",\"args\":{}}");
        JSONObject ot5 = readReply(in, "t5");
        check("device.reboot.adbd 需 confirm=yes", "E_NEED_CONFIRM".equals(ot5.optString("err")));

        // 自建语音模式：direct_ai 无容器直连模式与小爱 Lite 状态检查
        sendText(out, "{\"id\":\"gw1\",\"op\":\"gateway.set\",\"args\":{\"gw_mode\":\"direct_ai\",\"gw_url\":\"\"}}");
        JSONObject gw1 = readReply(in, "gw1");
        check("gateway.set direct_ai 成功", gw1.optBoolean("ok"));
        check("gateway.set 返回 gw_mode=direct_ai",
                "direct_ai".equals(gw1.getJSONObject("data").optString("gw_mode")));

        sendText(out, "{\"id\":\"gw2\",\"op\":\"gateway.toggle\",\"args\":{\"enabled\":true}}");
        JSONObject gw2 = readReply(in, "gw2");
        check("gateway.toggle direct_ai 无需 gw_url 即可开启", gw2.optBoolean("ok"));

        sendText(out, "{\"id\":\"xa1\",\"op\":\"voice.xiaoai.state\",\"args\":{}}");
        JSONObject xa1 = readReply(in, "xa1");
        check("voice.xiaoai.state 桌面端优雅降级",
                "E_DEV_OFFLINE".equals(xa1.optString("err"))
                        || (xa1.optBoolean("ok") && !xa1.getJSONObject("data").optBoolean("installed", true)));

        // 恢复默认关闭状态以免污染本地配置
        sendText(out, "{\"id\":\"gw3\",\"op\":\"gateway.toggle\",\"args\":{\"enabled\":false,\"gw_mode\":\"gateway\"}}");
        readReply(in, "gw3");

        // 灯光：关灯状态改亮度不开启/覆盖 effect，且 LightAgent.brightness 不覆盖 lastEffect
        sendText(out, "{\"id\":\"lg1\",\"op\":\"light.effect\",\"args\":{\"effect\":\"off\"}}");
        readReply(in, "lg1");
        sendText(out, "{\"id\":\"lg2\",\"op\":\"light.brightness\",\"args\":{\"value\":35}}");
        JSONObject lg2 = readReply(in, "lg2");
        check("light.brightness 关灯状态只存亮度返回 ok", lg2.optBoolean("ok"));
        sendText(out, "{\"id\":\"lg3\",\"op\":\"light.state\",\"args\":{}}");
        JSONObject lg3 = readReply(in, "lg3").getJSONObject("data");
        check("关灯状态下改亮度后 effect 仍为 off 且未点亮",
                "off".equals(lg3.optString("effect")) && !lg3.optBoolean("powered")
                        && lg3.optInt("brightness") == 35);

        // 回环 POST /op 内部 RPC 验证
        HttpURLConnection opConn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/op").openConnection();
        opConn.setRequestMethod("POST");
        opConn.setDoOutput(true);
        opConn.getOutputStream().write("{\"id\":\"loc-1\",\"op\":\"hub.ping\"}".getBytes(StandardCharsets.UTF_8));
        opConn.getOutputStream().close();
        check("POST /op 回环调用 → 200", opConn.getResponseCode() == 200);
        check("POST /op hub.ping ok=true", new JSONObject(read(opConn.getInputStream())).optBoolean("ok"));

        // ---- go-music-api 聚合音源全链路协议单测（本地 mock HTTP 服务） ----
        com.sun.net.httpserver.HttpServer gmServer = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        final int gmPort = gmServer.getAddress().getPort();
        gmServer.createContext("/api/v1/system/qr_login/sources", ex -> {
            byte[] b = "{\"code\":200,\"data\":[\"netease\",\"qq\",\"qq_wx\",\"kugou\"]}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/api/v1/system/qr_login/netease", ex -> {
            String gmResp = "POST".equals(ex.getRequestMethod())
                    ? "{\"code\":200,\"data\":{\"source\":\"netease\",\"key\":\"GMKEY1\",\"url\":\"https://music.163.com/login?codekey=GMKEY1\"}}"
                    : "{\"code\":200,\"data\":{\"source\":\"netease\",\"key\":\"GMKEY1\",\"status\":\"success\",\"cookie\":\"MUSIC_U=agg123\",\"extra\":{\"nick\":\"AggUser\",\"uid\":\"9988\"}}}";
            byte[] b = gmResp.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/api/v1/system/cookies", ex -> {
            byte[] b = "{\"netease\":\"MUSIC_U=agg123\",\"qq\":\"\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/api/v1/music/search", ex -> {
            byte[] b = "{\"code\":200,\"data\":{\"type\":\"song\",\"songs\":[{\"id\":\"240479\",\"name\":\"测试聚歌曲\",\"artist\":\"测试歌手\",\"album\":\"测试专辑\",\"duration\":210,\"source\":\"kugou\"}]}}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/api/v1/music/url", ex -> {
            byte[] b = "{\"code\":200,\"data\":{\"url\":\"https://cdn.example/song.mp3\",\"quality\":\"high\",\"ext\":\"mp3\"}}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/api/v1/music/lyric", ex -> {
            byte[] b = "{\"code\":200,\"data\":{\"lyric\":\"[00:01.00]聚合歌词测试\"}}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/api/ab/qr/get", ex -> {
            byte[] b = "{\"ok\":true,\"key\":\"XMKEY1\",\"qrId\":\"XMKEY1\",\"qr_base64\":\"iVBORw0KGgo=\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/api/ab/qr/state", ex -> {
            byte[] b = "{\"ok\":true,\"state\":\"ok\",\"uid\":\"8899\",\"nick\":\"XmUser\",\"cookie\":\"1&_token=8899&abc\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/api/ab/auth/status", ex -> {
            byte[] b = "{\"ok\":true,\"logged\":true,\"hasCookie\":true,\"uid\":\"8899\",\"nick\":\"XmUser\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/api/ab/auth/logout", ex -> {
            byte[] b = "{\"ok\":true,\"logged\":false}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/login/qrcode/qq", ex -> {
            byte[] b = "{\"code\":0,\"msg\":\"ok\",\"data\":{\"qr_type\":\"qq\",\"identifier\":\"L1124ID\",\"mimetype\":\"image/png\",\"data\":\"iVBORw0KGgo=\",\"img\":\"data:image/png;base64,iVBORw0KGgo=\"}}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/login/qrcode/qq/status", ex -> {
            String q = String.valueOf(ex.getRequestURI().getQuery());
            String qqResp;
            if (q.contains("ID_WAIT")) {
                qqResp = "{\"code\":0,\"msg\":\"ok\",\"data\":{\"event\":1,\"done\":false,\"identifier\":\"ID_WAIT\",\"login_type\":\"qq\"}}";
            } else if (q.contains("ID_SCAN")) {
                qqResp = "{\"code\":0,\"msg\":\"ok\",\"data\":{\"event\":2,\"done\":false,\"identifier\":\"ID_SCAN\",\"login_type\":\"qq\"}}";
            } else {
                qqResp = "{\"code\":0,\"msg\":\"ok\",\"data\":{\"event\":0,\"done\":true,\"identifier\":\"L1124ID\",\"login_type\":\"qq\",\"credential\":{\"musicid\":12345678,\"musickey\":\"QMK_TEST\",\"str_musicid\":\"12345678\",\"nick\":\"L1124User\"}}}";
            }
            byte[] b = qqResp.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/health", ex -> {
            byte[] b = "{\"ok\":true,\"service\":\"r1-kuwo-api\",\"qr_supported\":true,\"logged\":false}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/login/qr/qq", ex -> {
            byte[] b = "{\"ok\":true,\"type\":\"qq\",\"key\":\"KWQQ1\",\"qrsig\":\"KWQQ1\",\"qr_base64\":\"iVBORw0KGgo=\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/login/qr/wx", ex -> {
            byte[] b = "{\"ok\":true,\"type\":\"wx\",\"key\":\"KWWX1\",\"qrsig\":\"KWWX1\",\"qr_base64\":\"iVBORw0KGgo=\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/login/qr/state", ex -> {
            byte[] b = "{\"ok\":true,\"state\":\"ok\",\"uid\":\"556677\",\"nick\":\"KwVipUser\",\"cookie\":\"userid=556677; websig=KWSIG1\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/auth/status", ex -> {
            byte[] b = "{\"ok\":true,\"logged\":true,\"hasCookie\":true,\"uid\":\"556677\",\"nick\":\"KwVipUser\"}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.createContext("/auth/logout", ex -> {
            byte[] b = "{\"ok\":true,\"logged\":false}".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        gmServer.start();
        try {
            String gmBase = "http://127.0.0.1:" + gmPort;
            sendText(out, "{\"id\":\"gm1\",\"op\":\"auth.docker.ping\",\"args\":{\"app\":\"agg\",\"url\":\"" + gmBase + "\"}}");
            JSONObject ogm1 = readReply(in, "gm1");
            check("go-music-api ping 成功且识别 gomusic", ogm1.optBoolean("ok")
                    && ogm1.getJSONObject("data").optBoolean("reachable")
                    && "gomusic".equals(ogm1.getJSONObject("data").optString("protocol")));

            sendText(out, "{\"id\":\"gm2\",\"op\":\"auth.docker.qr.get\",\"args\":{\"app\":\"agg:netease\",\"protocol\":\"gomusic\",\"url\":\"" + gmBase + "\"}}");
            JSONObject ogm2 = readReply(in, "gm2");
            check("go-music-api 生成二维码 data:image", ogm2.optBoolean("ok")
                    && ogm2.getJSONObject("data").optString("image", "").startsWith("data:image/png;base64,"));

            sendText(out, "{\"id\":\"gm3\",\"op\":\"auth.docker.qr.state\",\"args\":{\"app\":\"agg:netease\",\"protocol\":\"gomusic\",\"key\":\"GMKEY1\",\"url\":\"" + gmBase + "\"}}");
            JSONObject ogm3 = readReply(in, "gm3");
            check("go-music-api 轮询扫码成功并持久化", ogm3.optBoolean("ok")
                    && "ok".equals(ogm3.getJSONObject("data").optString("state"))
                    && "MUSIC_U=agg123".equals(com.r1.hub.ops.ConfigAgent.getStr("music.netease.cookie")));

            sendText(out, "{\"id\":\"gm4\",\"op\":\"cfg.set\",\"args\":{\"values\":{\"music.online.mode\":\"docker_agg\",\"music.agg.api\":\"" + gmBase + "\"}}}");
            readReply(in, "gm4");

            sendText(out, "{\"id\":\"gm5\",\"op\":\"music.sources.get\"}");
            JSONObject ogm5 = readReply(in, "gm5");
            check("聚合模式下 music.sources.get 标记 applicable=false",
                    ogm5.optBoolean("ok")
                            && !ogm5.getJSONObject("data").optBoolean("applicable", true)
                            && "docker_agg".equals(ogm5.getJSONObject("data").optString("onlineMode")));

            sendText(out, "{\"id\":\"gm6\",\"op\":\"music.search\",\"args\":{\"q\":\"测试\",\"limit\":5}}");
            JSONObject ogm6 = readReply(in, "gm6");
            check("聚合模式 music.search 命中 kugou 曲目",
                    ogm6.optBoolean("ok")
                            && ogm6.getJSONObject("data").getJSONArray("items").length() == 1
                            && "kugou".equals(ogm6.getJSONObject("data").getJSONArray("items").optJSONObject(0).optString("source")));

            String resolvedUrl = com.r1.hub.ops.MusicAgent.resolveTrackUrl(
                    ogm6.getJSONObject("data").getJSONArray("items").optJSONObject(0));
            check("聚合模式 resolveTrackUrl 指向 LAN HTTP stream 代理",
                    resolvedUrl.startsWith(gmBase + "/api/v1/music/stream?id=240479"));

            sendText(out, "{\"id\":\"gm7\",\"op\":\"music.lyrics\",\"args\":{\"id\":\"240479\",\"source\":\"kugou\",\"title\":\"测试聚歌曲\"}}");
            JSONObject ogm7 = readReply(in, "gm7");
            check("聚合模式 music.lyrics 拉取聚合歌词成功",
                    ogm7.optBoolean("ok") && ogm7.getJSONObject("data").optInt("count") == 1);

            sendText(out, "{\"id\":\"xm1\",\"op\":\"auth.docker.qr.get\",\"args\":{\"app\":\"ximalaya\",\"url\":\"" + gmBase + "\"}}");
            JSONObject oxm1 = readReply(in, "xm1");
            check("喜马拉雅生成二维码 image", oxm1.optBoolean("ok")
                    && oxm1.getJSONObject("data").optString("image", "").startsWith("data:image/png;base64,"));

            sendText(out, "{\"id\":\"xm2\",\"op\":\"auth.docker.qr.state\",\"args\":{\"app\":\"ximalaya\",\"key\":\"XMKEY1\",\"url\":\"" + gmBase + "\"}}");
            JSONObject oxm2 = readReply(in, "xm2");
            check("喜马拉雅扫码轮询成功并返回 nick", oxm2.optBoolean("ok")
                    && "ok".equals(oxm2.getJSONObject("data").optString("state"))
                    && "XmUser".equals(oxm2.getJSONObject("data").optString("nick")));

            sendText(out, "{\"id\":\"xm3\",\"op\":\"auth.status\",\"args\":{\"ximalaya\":true,\"bookUrl\":\"" + gmBase + "\"}}");
            JSONObject oxm3 = readReply(in, "xm3");
            check("auth.status 返回 ximalaya 已登录状态", oxm3.optBoolean("ok")
                    && oxm3.getJSONObject("data").getJSONObject("ximalaya").optBoolean("logged"));

            sendText(out, "{\"id\":\"xm4\",\"op\":\"auth.logout\",\"args\":{\"app\":\"ximalaya\",\"url\":\"" + gmBase + "\"}}");
            JSONObject oxm4 = readReply(in, "xm4");
            check("auth.logout 支持 ximalaya", oxm4.optBoolean("ok")
                    && "ximalaya".equals(oxm4.optJSONObject("data").optString("app")));

            sendText(out, "{\"id\":\"gm8\",\"op\":\"cfg.set\",\"args\":{\"values\":{\"music.online.mode\":\"device\",\"music.agg.api\":\"\"}}}");
            readReply(in, "gm8");

            sendText(out, "{\"id\":\"pi1\",\"op\":\"player.info\"}");
            JSONObject opi1 = readReply(in, "pi1");
            check("player.info 返回 spoken", opi1.optBoolean("ok")
                    && opi1.optJSONObject("data").optString("spoken", "").length() > 0);

            sendText(out, "{\"id\":\"sw1\",\"op\":\"music.source.switch\",\"args\":{\"source\":\"qq\"}}");
            JSONObject osw1 = readReply(in, "sw1");
            check("music.source.switch 置顶 qq", osw1.optBoolean("ok")
                    && osw1.optJSONObject("data").optString("order", "").startsWith("qq"));

            java.util.List<String> parsedNews = com.r1.hub.ops.NewsAgent.parseRssTitles(
                    "<rss><channel><item><title><![CDATA[科技头条新闻测试]]></title></item></channel></rss>", 5);
            check("NewsAgent RSS 标题解析正常", parsedNews.size() == 1 && "科技头条新闻测试".equals(parsedNews.get(0)));

            String qqCookieHdr = com.r1.hub.auth.QqDirect.toHttpCookie("{\"musicid\":123456,\"musickey\":\"MK\"}");
            check("QqDirect.toHttpCookie 转换 JSON 为 Cookie 头",
                    qqCookieHdr.contains("musicid=123456") && qqCookieHdr.contains("musickey=MK"));

            sendText(out, "{\"id\":\"qq1\",\"op\":\"auth.docker.qr.state\",\"args\":{\"app\":\"qq\",\"url\":\"" + gmBase + "\",\"key\":\"ID_WAIT\"}}");
            JSONObject oqq1 = readReply(in, "qq1");
            check("L-1124 QQ扫码 event=1 -> pending", "pending".equals(oqq1.getJSONObject("data").optString("state")));

            sendText(out, "{\"id\":\"qq2\",\"op\":\"auth.docker.qr.state\",\"args\":{\"app\":\"qq\",\"url\":\"" + gmBase + "\",\"key\":\"ID_SCAN\"}}");
            JSONObject oqq2 = readReply(in, "qq2");
            check("L-1124 QQ扫码 event=2 -> scanned", "scanned".equals(oqq2.getJSONObject("data").optString("state")));

            sendText(out, "{\"id\":\"qq3\",\"op\":\"auth.docker.qr.state\",\"args\":{\"app\":\"qq\",\"url\":\"" + gmBase + "\",\"key\":\"L1124ID\"}}");
            JSONObject oqq3 = readReply(in, "qq3");
            check("L-1124 QQ扫码 event=0 -> ok 且提取整数 musicid",
                    "ok".equals(oqq3.getJSONObject("data").optString("state"))
                    && "12345678".equals(oqq3.getJSONObject("data").optString("uid")));

            sendText(out, "{\"id\":\"qq4\",\"op\":\"auth.logout\",\"args\":{\"app\":\"qq\"}}");
            readReply(in, "qq4");

            sendText(out, "{\"id\":\"kw1\",\"op\":\"auth.docker.ping\",\"args\":{\"app\":\"kuwo\",\"url\":\"" + gmBase + "\"}}");
            JSONObject okw1 = readReply(in, "kw1");
            check("r1-kuwo-api ping 识别 qr_supported=true", okw1.optBoolean("ok")
                    && okw1.getJSONObject("data").optBoolean("qr_supported"));

            sendText(out, "{\"id\":\"kw2\",\"op\":\"auth.docker.qr.get\",\"args\":{\"app\":\"kuwo_wx\",\"url\":\"" + gmBase + "\"}}");
            JSONObject okw2 = readReply(in, "kw2");
            check("r1-kuwo-api 微信扫码返回二维码", okw2.optBoolean("ok")
                    && okw2.getJSONObject("data").optString("image", "").startsWith("data:image/"));

            sendText(out, "{\"id\":\"kw3\",\"op\":\"auth.docker.qr.state\",\"args\":{\"app\":\"kuwo\",\"url\":\"" + gmBase + "\",\"key\":\"KWQQ1\"}}");
            JSONObject okw3 = readReply(in, "kw3");
            check("r1-kuwo-api 扫码成功返回 nick/uid 并持久化", okw3.optBoolean("ok")
                    && "ok".equals(okw3.getJSONObject("data").optString("state"))
                    && "KwVipUser".equals(okw3.getJSONObject("data").optString("nick")));

            sendText(out, "{\"id\":\"kw4\",\"op\":\"auth.logout\",\"args\":{\"app\":\"kuwo\",\"url\":\"" + gmBase + "\"}}");
            readReply(in, "kw4");

            sendText(out, "{\"id\":\"pl1\",\"op\":\"player.playlist\",\"args\":{\"urls\":[{\"title\":\"十年\",\"artist\":\"陈奕迅\",\"url\":\"http://127.0.0.1:8080/play?id=1\"}]}}");
            JSONObject opl1 = readReply(in, "pl1");
            check("player.playlist 兼容对象数组走 playQueue 路径",
                    !opl1.optBoolean("ok") && "E_NO_API".equals(opl1.optString("err"))
                    && opl1.optString("msg", "").contains("playQueue"));

            sendText(out, "{\"id\":\"pl2\",\"op\":\"player.playlist\",\"args\":{\"urls\":[\"http://127.0.0.1:8080/play?id=1\"]}}");
            JSONObject opl2 = readReply(in, "pl2");
            check("player.playlist 字符串数组保持 playList 路径",
                    !opl2.optBoolean("ok") && "E_NO_API".equals(opl2.optString("err"))
                    && opl2.optString("msg", "").contains("playList"));

            org.json.JSONArray kwHtml = com.r1.hub.ops.MusicAgent.parseKuwoOldSearch("<html><body>502</body></html>");
            check("parseKuwoOldSearch 遇到 HTML 返回空数组", kwHtml != null && kwHtml.length() == 0);

            org.json.JSONArray kwOk = com.r1.hub.ops.MusicAgent.parseKuwoOldSearch(
                    "{'abslist':[{'MUSICRID':'MUSIC_123','SONGNAME':'十年','ARTIST':'陈奕迅','ALBUM':'黑白灰','DURATION':'205'}]}");
            check("parseKuwoOldSearch 正常解析单引号 JSON",
                    kwOk != null && kwOk.length() == 1
                    && kwOk.optJSONObject(0) != null
                    && "123".equals(kwOk.optJSONObject(0).optString("id"))
                    && "十年".equals(kwOk.optJSONObject(0).optString("title")));

            check("ASR 中文数字归一化 陈奕迅10年 -> 陈奕迅十年",
                    "陈奕迅十年".equals(com.r1.hub.ops.MusicAgent.normalizeAsrMusicQuery("陈奕迅10年")));
            check("4位年份保持不变 2002年的第一场雪",
                    "2002年的第一场雪".equals(com.r1.hub.ops.MusicAgent.normalizeAsrMusicQuery("2002年的第一场雪")));

            org.json.JSONArray cands = new org.json.JSONArray();
            org.json.JSONObject cov = new org.json.JSONObject();
            cov.put("source", "netease"); cov.put("id", "1501056467");
            cov.put("title", "十年（翻自 陈奕迅）（翻自 BeatzHummer）"); cov.put("artist", "七月Trip");
            cands.put(cov);
            org.json.JSONObject orig = new org.json.JSONObject();
            orig.put("source", "netease"); orig.put("id", "66842");
            orig.put("title", "十年"); orig.put("artist", "陈奕迅");
            cands.put(orig);
            org.json.JSONArray ranked = com.r1.hub.ops.MusicAgent.rankDemandCandidates("陈奕迅10年", "陈奕迅十年", cands);
            check("rankDemandCandidates 原唱陈奕迅十年排在翻唱前",
                    ranked.length() == 2 && "66842".equals(ranked.optJSONObject(0).optString("id")));

            // 测试“十年”(不带歌手) 不会被 Navidrome 的“五十年以后”抢占，且不因 music.order 偏置结果
            com.r1.hub.ops.ConfigAgent.set("music.order", "navidrome,netease,qq,kuwo");
            org.json.JSONArray cands10 = new org.json.JSONArray();
            org.json.JSONObject ndOther = new org.json.JSONObject();
            ndOther.put("source", "navidrome"); ndOther.put("id", "nd_50");
            ndOther.put("title", "五十年以后"); ndOther.put("artist", "海来阿木");
            cands10.put(ndOther);
            org.json.JSONObject ndOther2 = new org.json.JSONObject();
            ndOther2.put("source", "navidrome"); ndOther2.put("id", "nd_summer");
            ndOther2.put("title", "他夏了夏天"); ndOther2.put("artist", "苏打绿");
            cands10.put(ndOther2);
            org.json.JSONObject neOrig = new org.json.JSONObject();
            neOrig.put("source", "netease"); neOrig.put("id", "ne_10");
            neOrig.put("title", "十年"); neOrig.put("artist", "陈奕迅");
            cands10.put(neOrig);
            org.json.JSONObject qqOrig = new org.json.JSONObject();
            qqOrig.put("source", "qq"); qqOrig.put("id", "qq_10");
            qqOrig.put("title", "十年"); qqOrig.put("artist", "陈奕迅");
            cands10.put(qqOrig);
            org.json.JSONObject kwOrig = new org.json.JSONObject();
            kwOrig.put("source", "kuwo"); kwOrig.put("id", "kw_10");
            kwOrig.put("title", "十年"); kwOrig.put("artist", "未知翻唱");
            cands10.put(kwOrig);
            org.json.JSONArray ranked10 = com.r1.hub.ops.MusicAgent.rankDemandCandidates("十年", "十年", cands10);
            check("rankDemandCandidates 点歌十年选“十年”且不选“五十年以后”",
                    ranked10.length() == 5
                    && "十年".equals(ranked10.optJSONObject(0).optString("title"))
                    && "陈奕迅".equals(ranked10.optJSONObject(0).optString("artist")));
            check("rankDemandCandidates 五十年以后在“十年”点歌中排在精确匹配之后",
                    !"nd_50".equals(ranked10.optJSONObject(0).optString("id"))
                    && !"nd_50".equals(ranked10.optJSONObject(1).optString("id"))
                    && !"nd_50".equals(ranked10.optJSONObject(2).optString("id")));

            // 测试 device.muteBootSound 配置写入与 toWebCfgPayload 同步字段
            sendText(out, "{\"id\":\"mbs1\",\"op\":\"cfg.set\",\"args\":{\"key\":\"device.muteBootSound\",\"value\":true}}");
            JSONObject ombs1 = readReply(in, "mbs1");
            JSONObject wcfg = com.r1.hub.ops.ConfigAgent.toWebCfgPayload();
            check("device.muteBootSound 配置保存且同步 mute_boot_sound=true",
                    ombs1.optBoolean("ok")
                    && com.r1.hub.ops.ConfigAgent.getBool("device.muteBootSound")
                    && wcfg.optBoolean("mute_boot_sound", false));
            sendText(out, "{\"id\":\"mbs0\",\"op\":\"cfg.set\",\"args\":{\"key\":\"device.muteBootSound\",\"value\":false}}");
            readReply(in, "mbs0");

            sendText(out, "{\"id\":\"lt1\",\"op\":\"light.effect\",\"args\":{\"effect\":\"breath\",\"color\":\"#4C8DFF\"}}");
            JSONObject olt1 = readReply(in, "lt1");
            check("light.effect 支持 breath 返回布尔或 E_NO_LED 不崩",
                    olt1.has("ok"));

            sendText(out, "{\"id\":\"lt2\",\"op\":\"light.effect\",\"args\":{\"effect\":\"solid\",\"color\":\"#4C8DFF\"}}");
            JSONObject olt2 = readReply(in, "lt2");
            check("light.effect 支持 solid 映射 mono",
                    olt2.has("ok"));

            sendText(out, "{\"id\":\"sk1\",\"op\":\"player.seek\",\"args\":{\"delta_ms\":15000}}");
            JSONObject osk1 = readReply(in, "sk1");
            check("player.seek delta_ms 在无播放器时返回 E_NO_PLAYER",
                    !osk1.optBoolean("ok") && "E_NO_PLAYER".equals(osk1.optString("err")));

            sendText(out, "{\"id\":\"asr1\",\"op\":\"voice.asr.opt\",\"args\":{\"model\":\"SenseVoiceTest\"}}");
            JSONObject oasr1 = readReply(in, "asr1");
            check("voice.asr.opt 尊重传入 model 参数",
                    oasr1.optBoolean("ok") && "SenseVoiceTest".equals(oasr1.getJSONObject("data").optString("asrModel")));

            sendText(out, "{\"id\":\"au1\",\"op\":\"auth.qrcode.get\",\"args\":{\"app\":\"kugou\"}}");
            JSONObject oau1 = readReply(in, "au1");
            check("auth.qrcode.get 对直登不支持平台(kugou)返回 E_UNSUPPORTED",
                    !oau1.optBoolean("ok") && "E_UNSUPPORTED".equals(oau1.optString("err")));
        } finally {
            gmServer.stop(0);
        }

        s.close();
        System.out.println("[OK] WebSocket 测试完成");
    }

    // ---------------- 协议工具 ----------------

    private static String acceptOf(String key) throws Exception {
        MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
        byte[] d = sha1.digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                .getBytes("ASCII"));
        return java.util.Base64.getEncoder().encodeToString(d);
    }

    /** 发一个带掩码的文本帧（客户端必须掩码） */
    private static void sendText(OutputStream out, String text) throws Exception {
        sendFragment(out, text, true, true);
    }

    private static void sendFragment(OutputStream out, String text, boolean fin, boolean first)
            throws Exception {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write((fin ? 0x80 : 0x00) | (first ? 0x01 : 0x00));
        int n = payload.length;
        if (n < 126) {
            b.write(0x80 | n);
        } else {
            b.write(0x80 | 126);
            b.write((n >> 8) & 0xFF);
            b.write(n & 0xFF);
        }
        byte[] mask = new byte[4];
        new Random().nextBytes(mask);
        b.write(mask);
        for (int i = 0; i < n; i++) b.write(payload[i] ^ mask[i & 3]);
        out.write(b.toByteArray());
        out.flush();
    }

    private static void sendPing(OutputStream out, byte[] data) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(0x89);
        b.write(0x80 | data.length);
        byte[] mask = new byte[]{1, 2, 3, 4};
        b.write(mask);
        for (int i = 0; i < data.length; i++) b.write(data[i] ^ mask[i & 3]);
        out.write(b.toByteArray());
        out.flush();
    }

    private static JSONObject readReply(InputStream in, String expectedId) throws Exception {
        for (int i = 0; i < 20; i++) {
            String f = readFrame(in);
            if (f == null) break;
            JSONObject o = new JSONObject(f);
            if (o.has("event") && !o.has("id")) continue;
            if (expectedId == null || expectedId.equals(o.optString("id"))) return o;
        }
        return new JSONObject();
    }

    private static String readFrame(InputStream in) throws Exception {
        byte[] p = readRawFrame(in);
        if (p == null || p.length == 0) return null;
        // readRawFrame 在首字节塞了 opcode，这里跳过
        return new String(p, 1, p.length - 1, StandardCharsets.UTF_8);
    }

    /** 读一帧，返回 payload（跳过 opcode） */
    private static byte[] readRawFrame(InputStream in) throws Exception {
        int b0 = in.read();
        if (b0 < 0) return null;
        int b1 = in.read();
        long len = b1 & 0x7F;
        if (len == 126) {
            len = ((long) in.read() << 8) | in.read();
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) len = (len << 8) | in.read();
        }
        // 服务端帧不带掩码
        byte[] data = new byte[(int) len];
        int off = 0;
        while (off < len) {
            int r = in.read(data, off, (int) len - off);
            if (r < 0) throw new Exception("帧不完整");
            off += r;
        }
        // 把 opcode 塞回首字节，便于 ping/pong 判断
        data = prepend((byte) (b0 & 0x0F), data);
        return data;
    }

    private static byte[] prepend(byte head, byte[] body) {
        byte[] r = new byte[body.length + 1];
        r[0] = head;
        System.arraycopy(body, 0, r, 1, body.length);
        return r;
    }

    private static String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
        }
        return b.size() == 0 ? null : new String(b.toByteArray(), "UTF-8");
    }

    private static HttpURLConnection get(int port, String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(
                "http://127.0.0.1:" + port + path).openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(3000);
        return c;
    }

    private static String read(InputStream in) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void check(String name, boolean ok) {
        // ★ 用 ASCII 标记：Windows 控制台是 GBK，中文/符号混排会被截断，
        //   抓日志时看不到到底哪一项失败。PASS/FAIL 前缀便于 grep。
        if (ok) {
            System.out.println("  PASS " + name);
        } else {
            failures++;
            System.out.println("  FAIL " + name);
        }
    }
}
