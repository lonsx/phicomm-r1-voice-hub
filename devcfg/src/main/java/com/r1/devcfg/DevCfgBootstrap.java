package com.r1.devcfg;

import java.io.File;

/**
 * 装配入口（包内可见）。
 *
 * 为什么单独一个类
 * ----------------
 * DevCfg.start 的端口写死 18080、状态是静态单例，没法在同一个 JVM 里
 * 反复起停、也没法避开真机端口。测试要的是「换个端口跑同样的装配」。
 *
 * ★ 装配逻辑**只有这一份**（{@link #boot(Object, int)}），
 *   DevCfg.start 也调它 —— 这样"测试过了真机挂"这种漂移从根上不会发生。
 */
final class DevCfgBootstrap {

    private static DevCfgServer server;

    private DevCfgBootstrap() { }

    static void boot(Object context, int port) throws Exception {
        Object fd = null;
        try {
            fd = context.getClass().getMethod("getFilesDir").invoke(context);
        } catch (Throwable ignore) { }
        File filesDir = fd instanceof File ? (File) fd : null;
        L.init(filesDir);
        DialogLog.init(filesDir);
        L.i("=== DeviceCfg 装配 port=" + port + " ===");

        DevCfg.setContextRef(context);

        /* ★★★ 端口已在监听 → 只刷新 bridge，绝不重新 new / start（2026-11-24 修）
         *
         * 真机血泪：这里以前是**无条件** `server = new DevCfgServer(...)` 再 start。
         * 而 server 是静态字段，所以第二次 boot 时会发生：
         *   ① `server = new DevCfgServer(...)` —— 先把**成功监听着 18080 的那个
         *      实例的引用覆盖掉**（旧实例没被 stop，socket 仍占着端口）；
         *   ② `server.start()` → bind(18080) → EADDRINUSE；
         *   ③ 异常抛给 DevCfg.start 的 catch → started=false；
         *   ④ 但真正听在 18080 上的旧 server 已经没人引用了，既 stop 不掉也查不到；
         *   ⑤ 此后每次 start() 都因 started=false 又走一遍 ①②③ —— 永远失败。
         *
         * 在 devcfg.log 里看到的就是这种自相矛盾的序列：
         *   20:21:08.975 监听 127.0.0.1:18080     ← 成功
         *   20:21:11.087 装配 port=18080          ← 2 秒后又来一次
         *   20:21:11.109 BindException EADDRINUSE ← 被判为"启动失败"
         * 明明端口是通的，日志却在喊失败，误导了整轮排查。
         *
         * 正确做法：**先判断是否已在跑**，在跑就只把 bridge 换新（engine 每次
         * 启动都会变，bridge 必须跟着换），server 与端口一律不动。 */
        if (server != null && server.running()) {
            EngineBridge bridge = new EngineBridge(context);
            DevCfg.bindBridge(bridge);
            server.rebind(bridge);
            L.i("端口已在监听，仅刷新 bridge（不重复 bind）");
            return;
        }

        EngineBridge bridge = new EngineBridge(context);
        DevCfg.bindBridge(bridge);
        /* ★ 先建到局部变量、start 成功后才赋值给静态字段。
         * 这样 start 抛异常时静态字段仍是旧值（或 null），不会出现
         * "静态字段指向坏对象、真 socket 无人引用"的分裂状态。 */
        DevCfgServer s = new DevCfgServer(port, bridge);
        s.start();
        server = s;
        L.i("监听 127.0.0.1:" + port);
    }

    static boolean running() {
        return server != null && server.running();
    }

    /** 测试断言用：确认端口真的在监听 */
    static boolean listening() {
        return running();
    }

    static void stop() {
        if (server != null) {
            server.stop();
            server = null;
        }
    }

    static DevCfgServer server() { return server; }
}
