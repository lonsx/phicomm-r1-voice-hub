package com.r1.hub;

import com.r1.hub.bus.BusAgent;
import com.r1.hub.http.HubServer;
import com.r1.hub.http.WebUi;
import com.r1.hub.ops.OpRouter;

import java.io.File;
import java.io.InputStream;

/**
 * EchoHub 启动入口。
 *
 * 注入方式（Janus 拼包）：
 *   在 player 的 EchoService.onCreate() 里插一行
 *       Lcom/r1/hub/Hub;->start(Landroid/content/Context;)V
 *
 * 为什么挂在 EchoService 而不是 Application：
 *   - EchoService 是常驻前台服务，不会像 Activity 一样被回收
 *   - 8080 属于 player 进程，挂在别处会跨进程
 *   - Application.onCreate 在 system_server 拉起的路径上也可能跑，服务更可控
 *
 * 幂等：重复调用只会启动一次（防止原厂重启服务时重复 bind 8080）。
 */
public final class Hub {

    public static final String VERSION = com.r1.hub.ui.BuildVersion.VERSION;
    public static final int PORT = 8080;

    private static HubServer server;
    private static OpRouter router;
    private static WebUi webUi;
    private static File filesDir;
    private static Object appContext;
    private static volatile boolean started = false;

    private Hub() { }

    /**
     * 上下文用 Object 接收，避免本类在 class 链接阶段就依赖 android.content.Context。
     * 真正需要时再反射取 —— 这样即使注入点写在很早期也不会 NoClassDefFound。
     */
    public static synchronized void start(Object context) {
        if (started) {
            L.i("Hub 已在运行，忽略重复启动");
            return;
        }
        started = true;
        appContext = context;

        try {
            filesDir = resolveFilesDir(context);
            L.init(filesDir);
            L.i("=== EchoHub " + VERSION + " 启动 ===");

            webUi = new WebUi();
            // 优先从 dex 常量载入：不动 APK 的 assets，签名不受影响
            webUi.loadFromDex();

            // 音量需要 Context，先注入
            com.r1.hub.ops.Volume.ContextHolder.set(context);

            router = new OpRouter();
            installAgents(router);

            server = new HubServer(PORT, router, webUi);
            com.r1.hub.ops.CapAgent.setServer(server);
            server.start();
            L.i("Hub 启动成功 http://" + HubServer.localIp() + ":" + PORT + "/");

            // 挂总线唤醒监听（照小智 WakeupBridge）。失败无害：
            // 语音设置页会如实显示"实际生效值读取不到"，不会编一个假值。
            startWakeupListener();
            // 语音报时与每日定时重启单线程守护
            com.r1.hub.ops.SchedulerAgent.start();
            // 从持久化配置恢复底部音乐氛围灯联动策略（原厂默认仅播放音乐时亮起）
            com.r1.hub.ops.LightAgent.initFromConfig();
            // 把已落盘的 AI/HA/天气/音源/cookie 下发到 device 侧 WebConfig（18080 晚起时重试）
            com.r1.hub.ops.ConfigAgent.syncOnStartupAsync();
        } catch (Throwable t) {
            L.e("Hub 启动失败", t);
            started = false;
        }
    }

    /**
     * 统一的 op 注册表。真机（Hub.start）与桌面测试（HubTestMain）必须共用这一份，
     * 否则会漂移 —— 已经踩过一次：测试脚手架漏挂 SysAgent，导致 5 条用例失败
     * 却看不出是"没注册"还是"实现有 bug"。
     */
    public static void installAgents(OpRouter r) {
        BasicOps.register(r);
        BusAgent.install(r);
        com.r1.hub.ops.PCtl.install(r);
        com.r1.hub.ops.SoundAgent.install(r);
        com.r1.hub.ops.LightAgent.install(r);
        com.r1.hub.ops.DevAgent.install(r);
        com.r1.hub.ops.CapAgent.install(r);
        com.r1.hub.ops.SysAgent.install(r);
        // ★ ConfigAgent 用「精确 op」接管 cfg.list/get/set/reset，
        //   OpRouter 先走精确匹配再走前缀，所以它一定压过下面 DevProxy 的 cfg. 前缀。
        //   想写原厂 sp 的仍可走 cfg.sp.* —— 那不在精确表里，会落到 DevProxy。
        com.r1.hub.ops.ConfigAgent.install(r);
        // ★ 扫码登录：auth.* 是精确 op，且不在 DevProxy 的前缀表里，位置安全。
        com.r1.hub.ops.AuthAgent.install(r);
        // ★ 路径 B：docker 在线音源扫码。auth.docker.* 同样是精确 op，
        //   必须先于 DevProxy —— 否则 auth. 前缀虽不在它的表里，但
        //   以后若有人图省事往 OWN_PREFIXES 加了 "auth." 就会被整段抢走。
        com.r1.hub.ops.DockerAuthAgent.install(r);
        // ★ 有声书（喜马拉雅）：book.* 同样是精确 op，只做转发。
        com.r1.hub.ops.BookAgent.install(r);
        // ★ 收藏歌单：fav.* 精确 op。
        com.r1.hub.ops.FavAgent.install(r);
        // ★ 音乐聚合与在线曲库：music.* / sleep.timer.* 精确 op。
        com.r1.hub.ops.MusicAgent.install(r);
        // ★ 新闻与广播电台：news.* / radio.play 精确 op。
        com.r1.hub.ops.NewsAgent.install(r);
        // ★ 实时天气：weather.query 精确 op。
        com.r1.hub.ops.WeatherAgent.install(r);
        // ★ VoiceAgent 同理：voice.*/gateway.* 是精确 op，必须先于 DevProxy 注册，
        //   否则会被 DevProxy 的 voice./ai. 前缀整段抢走（之前就是这么踩的）。
        com.r1.hub.ops.VoiceAgent.install(r);
        // ★ 必须最后注册：它按前缀接管 cfg./ai./voice./alarm./ha./device.order.，
        //   放在前面会把别的 agent 的同前缀 op 抢走。
        com.r1.hub.ops.DevProxy.install(r);
    }

    /**
     * 挂上 msgcenter 总线监听，抓原厂引擎上报的唤醒词。
     *
     * <p>为什么值得做：定稿要求语音设置页显示「当前实际生效值」，
     * 而唤醒词真正生效的地方是出厂固件里那套云知声四麦引擎
     * （宿主 device 进程，native 库在 /system/lib，无法移植）。
     * 它每次唤醒都会往总线投 type=33554432 的事件，带上 {@code wakeupWord} ——
     * 这就是唯一可信的"实际生效值"来源。做法照搬小智 WakeupBridge。</p>
     *
     * <p>失败不影响任何功能，只是 UI 会如实显示"读取不到"。</p>
     */
    public static void startWakeupListener() {
        if (wakeupListener != null) return;
        try {
            wakeupListener = new com.r1.hub.bus.WakeupListener(appContext,
                    new com.r1.hub.bus.WakeupListener.OnWakeup() {
                        @Override
                        public void onWakeup(String word) {
                            com.r1.hub.ops.VoiceAgent.noteWakeWord(word);
                        }
                    });
            boolean ok = wakeupListener.register();
            L.i("唤醒监听: " + (ok ? "已挂上总线" : "未挂上（唤醒词实际值将读不到）"));
        } catch (Throwable t) {
            L.w("唤醒监听启动失败: " + t);
        }
    }

    private static com.r1.hub.bus.WakeupListener wakeupListener;

    public static synchronized void stop() {
        if (server != null) {
            server.stop();
            server = null;
        }
        started = false;
    }

    public static HubServer server() { return server; }
    public static OpRouter router() { return router; }
    public static boolean isRunning() { return started && server != null && server.running(); }
    public static File filesDir() { return filesDir; }

    /** 原始 Context（Object 形态，调用方自己转）。给需要发广播的 op 用。 */
    public static Object ctx() { return appContext; }

    // ---------------- 反射桥（只用 Object，编译器不要求 android.jar 在运行时） ----------------

    private static File resolveFilesDir(Object ctx) {
        try {
            Object f = ctx.getClass().getMethod("getFilesDir").invoke(ctx);
            if (f instanceof File) {
                File dir = (File) f;
                if (!dir.exists()) dir.mkdirs();
                return dir;
            }
        } catch (Throwable t) {
            L.w("getFilesDir 失败: " + t.getMessage());
        }
        File f = new File("/data/local/tmp");
        if (!f.exists()) f = new File("/sdcard");
        return f;
    }

    private static InputStream openAsset(String name) throws Exception {
        if (appContext == null) return null;
        Object am = appContext.getClass().getMethod("getAssets").invoke(appContext);
        return (InputStream) am.getClass()
                .getMethod("open", String.class)
                .invoke(am, "webui/" + name);
    }

    /** 取包名，用于跨进程 SharedPreferences */
    public static String packageName() {
        try {
            return (String) appContext.getClass().getMethod("getPackageName").invoke(appContext);
        } catch (Throwable t) {
            return "com.phicomm.speaker.player";
        }
    }
}
