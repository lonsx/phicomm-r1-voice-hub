package com.r1.devcfg;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * DeviceCfg 总入口。
 *
 * 两枪注入（见 DevCfgHook）：
 *   ① ExampleApp.onCreate  → {@link #start(Object)}：起 18080 + 建反射桥
 *   ② ExampleANTEngineInitializer.onEngineInitDone → {@link #onEngine(Object)}：喂 engine
 *
 * 为什么必须两枪：CustomApiManager / PhicommSettingHandler 都没有静态单例，
 * 只在 onEngineInitDone 里被 new 出来然后塞进 ANTPipeline。18080 必须先起来
 * （开机就能 /health），但命令类接口要等 engine 到位才能干活 ——
 * 所以 /health 会明确区分 server 就绪与 engine 就绪。
 *
 * 端口只绑 127.0.0.1：外部访问一律经 player 进程的 8080 转发（见 hub 侧 DevProxy）。
 * 这样对外只有一个口，且 device 进程不需要做任何鉴权。
 */
public final class DevCfg {

    public static final String VERSION = "0.1.0";
    public static final int PORT = 18080;

    private static DevCfgServer server;
    private static volatile boolean started = false;
    private static Object context0;

    /** 反射桥：engine → handler 实例的解析与缓存都在这里 */
    private static EngineBridge bridge;

    /** 最近一次 /order 的结果，供 /health 展示排障线索 */
    private static final Map<String, String> lastResults = new LinkedHashMap<String, String>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> e) {
            return size() > 16;
        }
    };

    private DevCfg() { }

    public static synchronized void start(Object context) {
        /* ★★★ 进程判定：只有主进程才装配 18080（2026-11-24 修，这是本轮的根因）
         *
         * 注入点 `ExampleApp.onCreate` 用 context@head 插在最前面 —— 这是对的，
         * 因为原厂方法体里有一句
         *     if (!"com.phicomm.speaker.device".equals(processName)) { return; }
         * 插尾部会落进那个分支，只有 :remote 跑得到（这正是上一轮修掉的坑）。
         *
         * 但插到开头后**两个进程都会执行**，于是：
         *   · 主进程 com.phicomm.speaker.device      → 有 engine，负责全部功能
         *   · 子进程 com.phicomm.speaker.device:remote → 无 engine，只跑辅助
         * 两者是**独立的 Linux 进程，静态变量完全隔离**，谁先起来谁抢到 18080：
         *   pid 4175（主）start() started=false server=null → bind 成功
         *   pid 4223（:remote）start() started=false server=null → bind 失败 EADDRINUSE
         * 日志里那条 "DeviceCfg 启动失败 | BindException" 就是这么来的，
         * 而它纯粹是**噪音**：真正干活的 18080 在主进程里一直是好的。
         *
         * 危害不止是日志难看：
         *   · :remote 每次都会白跑一遍装配与对象图扫描（CPU + 内存）；
         *   · 若 :remote 先绑上，主进程反而绑不到 —— 那就是真的要死了，
         *     因为 engine 只在主进程里，:remote 的 server 什么命令都执行不了。
         * 所以必须按进程名硬性分工。 */
        if (!isMainProcess(context)) {
            try {
                android.util.Log.i("R1DevCfg", "非主进程，跳过 devcfg 装配："
                        + currentProcessName(context));
            } catch (Throwable ignore) { }
            return;
        }

        /* 诊断探针（2026-11-24）：把每次进入 start 的状态写进 logcat。
         * 当年是为了查清「20:29:33 监听成功 → 20:29:35 又装配一次 → EADDRINUSE」，
         * 结论是 :remote 子进程也在抢端口（见上方进程判定）。
         * 保留这一行成本极低，排障时很有用，故不删。 */
        try {
            android.util.Log.i("R1DevCfg", "start() 进入 pid=" + android.os.Process.myPid()
                    + " started=" + started
                    + " server=" + (server == null ? "null" : (server.running() ? "running" : "dead"))
                    + " thread=" + Thread.currentThread().getName());
        } catch (Throwable ignore) { }

        if (started) {
            L.i("DeviceCfg 已启动，忽略重复调用");
            return;
        }
        /* ★ 端口已在监听就别再 bind 一次（2026-11-24 修）。
         *
         * 原先的坑：下面的 catch 会把 started 改回 false，于是
         *   ① 第一次 start() 绑好 18080；
         *   ② 某个后续 start()（onCreate 之外还有别的入口）进来，started 已是
         *      true → 直接返回，看似没问题；
         *   ③ 但只要有任何一次 boot 抛异常（如 EADDRINUSE），started 变 false，
         *      此后每次 start() 都会重新 boot → 必然再撞 EADDRINUSE → 永远失败。
         * 真机日志（devcfg.log）实测出现过：
         *   20:10:10 监听成功 → 20:10:15 engine 就绪、5/6 handler 注册
         *   → 20:10:16 「装配 port=18080」→ BindException EADDRINUSE
         * 也就是说 server 明明是活的，却因为多绑了一次而被判为「启动失败」。
         *
         * 所以幂等的判据不能只看 started 标志，要看**端口是否真的已经占住**。
         * 已经占住 → 复用现成的 server，只补做 bridge/engine 那部分。
         */
        if (server != null && server.running()) {
            L.i("DeviceCfg 端口已在监听，跳过重复装配");
            started = true;
            context0 = context;
            if (bridge == null) {
                try {
                    bridge = DevCfg.bootBridge();
                } catch (Throwable ignore) { }
            }
            if (pendingEngine != null) {
                Object e = pendingEngine;
                pendingEngine = null;
                L.i("补投此前暂存的 engine（复用已有 server）");
                onEngine(e);
            }
            return;
        }

        started = true;
        context0 = context;
        installCrashGuard();
        try {
            // 装配统一走 DevCfgBootstrap：桌面测试跑的是同一份逻辑（只是端口不同），
            // 免得「测试过了真机挂」这种最难查的漂移。
            DevCfgBootstrap.boot(context, PORT);
            server = DevCfgBootstrap.server();
            bridge = DevCfg.bootBridge();
            VoiceGateway.initFromPrefs(context);
            AlarmBridge.init(context);
            L.i("DeviceCfg 监听 127.0.0.1:" + PORT);

            // engine 比 start 早到：补投一次（走 onEngine，保证 handler 注册不遗漏）
            try {
                android.util.Log.i("R1DevCfg", "start 完成，pendingEngine="
                        + (pendingEngine == null ? "null" : "set"));
            } catch (Throwable ignore) { }
            if (pendingEngine != null) {
                L.i("补投此前暂存的 engine");
                Object e = pendingEngine;
                pendingEngine = null;
                onEngine(e);
            }
        } catch (Throwable t) {
            L.e("DeviceCfg 启动失败", t);
            started = false;
        }
    }

    /**
     * 拦截原厂废弃 Paho MQTT 线程的 {@code logcat_en_CN} 资源缺失崩溃，
     * 避免子线程未捕获异常触发 Android 进程自杀连累 18080 与语音主引擎。
     */
    private static void installCrashGuard() {
        try {
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override
                public void uncaughtException(Thread t, Throwable e) {
                    String tn = t == null ? "" : String.valueOf(t.getName());
                    boolean isMqtt = tn.indexOf("Mqtt") >= 0;
                    Throwable cur = e;
                    int depth = 0;
                    boolean isPahoRes = false;
                    while (cur != null && depth++ < 8) {
                        String msg = cur.getMessage();
                        if (msg != null && (msg.indexOf("paho") >= 0 || msg.indexOf("logcat_") >= 0)) {
                            isPahoRes = true;
                            break;
                        }
                        cur = cur.getCause();
                    }
                    if (isMqtt && isPahoRes && t != android.os.Looper.getMainLooper().getThread()) {
                        L.w("已拦截原厂 Paho MQTT 资源异常，保留 device 主进程存活: " + e.getClass().getSimpleName());
                        return;
                    }
                    if (prev != null) prev.uncaughtException(t, e);
                }
            });
        } catch (Throwable ignore) { }
    }

    /**
     * engine 就绪回调。可能比 start 早也可能晚（取决于原厂初始化顺序），
     * 所以两边都做幂等，谁先谁后都不影响。
     */
    public static void onEngine(Object engine) {
        try {
            try {
                android.util.Log.i("R1DevCfg", "DevCfg.onEngine 进入，bridge="
                        + (bridge == null ? "null" : "ok"));
            } catch (Throwable ignore) { }
            if (bridge == null) {
                /* ★ 两条路径都可能是这里的成因，必须都覆盖：
                 *
                 * ① engine 早于 start()：start() 里的补投逻辑会消费 pendingEngine。
                 * ② engine 晚于 start()：start() 已经跑完，没人再看 pendingEngine ——
                 *    这是我们实测踩到的真实情况（onCreate 的 start 在 16:19:41 完成，
                 *    onEngine0 在之后才到，于是 engine 被存进 pendingEngine 后永无人取，
                 *    /health 里 engine 恒为 false，handler 一个都没注册）。
                 *
                 * 所以这里不只是暂存：若 start() 已经跑过（started==true），
                 * 说明 bridge 本该就绪却为 null，属于异常态，
                 * 直接由本方法接管装配，不再依赖 start() 补投。
                 */
                pendingEngine = engine;
                try {
                    android.util.Log.w("R1DevCfg", "branch bridge=null started=" + started
                            + " pending=" + (pendingEngine == null ? "null" : "set"));
                } catch (Throwable ignore) { }
                L.w("engine 到达时 bridge 仍为 null（started=" + started + "），暂存");
                if (started) {
                    L.w("start() 已执行过但 bridge 缺失，此处重建 bridge 并接管引擎");
                    try {
                        bridge = DevCfg.bootBridge();
                        if (bridge == null) {
                            /* ★ 只有端口真的没起来时才 boot，否则必撞 EADDRINUSE。
                             * 见 start() 顶部的注释：多绑一次会把本来正常工作的
                             * server 判成「启动失败」，是本次真机 20:10:16 那条
                             * BindException 的直接来源。 */
                            if (server == null || !server.running()) {
                                DevCfgBootstrap.boot(context0, PORT);
                                server = DevCfgBootstrap.server();
                            } else {
                                L.i("端口已在监听，重建 bridge 时跳过 boot");
                            }
                            bridge = DevCfg.bootBridge();
                        }
                    } catch (Throwable t) {
                        L.e("重建 bridge 失败", t);
                    }
                    if (bridge != null) {
                        bridge.attach(engine);
                        pendingEngine = null;
                        L.i("已接管引擎，配置类 op 解锁");
                        try {
                            int n = HandlerRegistrar.register(engine);
                            noteResult("handler.register", String.valueOf(n));
                        } catch (Throwable t) {
                            L.e("handler 注册异常", t);
                        }
                        try {
                            VoiceGateway.applyPersistedAsrTimings(context0);
                        } catch (Throwable ignore) { }
                    }
                }
                return;
            }
            bridge.attach(engine);
            L.i("engine 已就绪，配置类 op 解锁");

            /* ★ 把配置消费端挂进语音链路。
             *
             * 这一步是「配置改了音箱真会变」的关键：
             * 前面只保证了配置存得下（WebConfig / music_config.ini），
             * 但没人读的配置等于没有。Phicomm*Handler 读 WebConfig 后
             * 才会让 AI 对话 / 天气 / HA / 音乐源真正生效。
             *
             * 放在 attach 之后：handler 构造时可能立刻读 WebConfig，
             * 而 WebConfig.load 要 Context —— start() 已保证 context0 就位。
             *
             * 整体 try/catch：语音主程序绝不能因为我们而启动失败。 */
            try {
                int n = HandlerRegistrar.register(engine);
                noteResult("handler.register", String.valueOf(n));
            } catch (Throwable t) {
                L.e("handler 注册异常（不影响语音主流程）", t);
            }
            try {
                VoiceGateway.applyPersistedAsrTimings(context0);
            } catch (Throwable ignore) { }

            /* ★ 在主线程预创建 xiaofei_Handler 单例。
             *
             * 它的构造器里 new 了 android.os.Handler，必须在有 Looper 的线程里做。
             * 这里是 onEngineInitDone 的方法头（主线程，有 Looper）；
             * 而 18080 的请求线程没有 Looper，直接 getInstance() 会抛
             *   "Can't create handler inside thread that has not called Looper.prepare()"
             * 真机实测就是这条，导致 /voice 永远拿不到实例。
             *
             * 放在 handler 注册之后：注册成功说明 engine / player 都到位了，
             * 此时 create 出来的单例才是可用状态。 */
            try {
                voiceBridge().precreate();
            } catch (Throwable t) {
                L.e("[voice] 预创建异常（不影响语音主流程）", t);
            }
        } catch (Throwable t) {
            L.e("onEngine 失败", t);
        }
    }

    private static Object pendingEngine;

    /**
     * 与 DevCfgServer 共用同一个 VoiceBridge 实例。
     *
     * 为什么不让 DevCfgServer 自己 new：
     *   precreate() 在主线程把 handler 存进去，HTTP 线程必须读到**同一份**，
     *   否则预创建白做、又回到"HTTP 线程建 singleton"的死路。
     */
    private static volatile VoiceBridge voiceBridgeRef;

    static synchronized VoiceBridge voiceBridge() {
        if (voiceBridgeRef == null) {
            EngineBridge b = bridge;
            if (b == null) {
                try { b = DevCfg.bootBridge(); } catch (Throwable ignore) { }
            }
            if (b != null) voiceBridgeRef = new VoiceBridge(b);
        }
        return voiceBridgeRef;
    }

    /** 主进程名（Android 里就是包名本身；带 `:` 后缀的都是私有子进程） */
    private static final String MAIN_PROCESS = "com.phicomm.speaker.device";

    private static String currentProcessName(Object context) {
        try {
            /* API 28+ 有 Application.getProcessName()，但这是 Android 5.1，
             * 只能读 /proc/self/cmdline。 */
            java.io.FileInputStream in = new java.io.FileInputStream("/proc/self/cmdline");
            try {
                byte[] buf = new byte[256];
                int n = in.read(buf);
                if (n <= 0) return null;
                int end = 0;
                while (end < n && buf[end] != 0) end++;
                return new String(buf, 0, end, "UTF-8");
            } finally {
                try { in.close(); } catch (Throwable ignore) { }
            }
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 是不是主进程。
     *
     * 读不到进程名时**返回 true**（宁可多跑一个也不让主进程装配不上）：
     * 若真读不到而返回 false，主进程就永远不起 18080，故障比多绑一次严重得多。
     */
    private static boolean isMainProcess(Object context) {
        String p = currentProcessName(context);
        if (p == null || p.length() == 0) return true;
        return p.equals(MAIN_PROCESS);
    }

    /** 给 server 用：engine 是否已经能用了 */
    static boolean engineReady() {
        return bridge != null && bridge.ready();
    }

    static EngineBridge engineBridge() {
        return bridge;
    }

    static EngineBridge bridge() { return bridge; }

    /** 启动装配完成后由 DevCfgBootstrap 回填；server 的 handler 从这取 */
    private static EngineBridge bootBridge;

    static void bindBridge(EngineBridge b) {
        bootBridge = b;
    }

    static EngineBridge bootBridge() { return bootBridge; }

    /** 原始 Context（Object 形态，供 Sp 反射用） */
    static Object appContextRef() { return context0; }

    static void setContextRef(Object c) { context0 = c; }

    static void noteResult(String type, String result) {
        synchronized (lastResults) {
            lastResults.put(type, result);
        }
    }

    static String lastResult(String type) {
        synchronized (lastResults) {
            return lastResults.get(type);
        }
    }

    public static synchronized void stop() {
        if (server != null) {
            server.stop();
            server = null;
        }
        started = false;
    }

    public static boolean isRunning() { return started && server != null && server.running(); }

    static Object pendingEngineValue() { return pendingEngine; }

    // ---------------- 反射小工具 ----------------

    private static Object call(Object target, String name) {
        if (target == null) return null;
        try {
            return target.getClass().getMethod(name).invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 把 handler 的返回值（int / boolean / Object）归一成 JSON 友好形态 */
    static Object norm(Object v) {
        if (v == null) return null;
        if (v instanceof Number || v instanceof Boolean || v instanceof String) return v;
        if (v instanceof Map) {
            JSONObject o = J.obj();
            Map<?, ?> m = (Map<?, ?>) v;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                J.put(o, String.valueOf(e.getKey()), norm(e.getValue()));
            }
            return o;
        }
        if (v instanceof java.util.Collection) {
            org.json.JSONArray a = new org.json.JSONArray();
            for (Object x : (java.util.Collection<?>) v) a.put(norm(x));
            return a;
        }
        if (v.getClass().isArray() && !v.getClass().getComponentType().isPrimitive()) {
            org.json.JSONArray a = new org.json.JSONArray();
            Object[] xs = (Object[]) v;
            for (Object x : xs) a.put(norm(x));
            return a;
        }
        // 其它对象：只回报类型 + toString 截断，避免把原厂内部对象图序列化出去
        String s = String.valueOf(v);
        if (s.length() > 200) s = s.substring(0, 200) + "...";
        return s;
    }
}
