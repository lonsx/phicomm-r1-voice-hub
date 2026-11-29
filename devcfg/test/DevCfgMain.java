package com.r1.devcfg;

/**
 * 测试用的启动壳。
 *
 * 为什么不直接调 DevCfg.start：它的端口写死 18080、且状态是静态的，
 * 测试需要可配端口 + 可停止。这里复制 start 的装配顺序，但端口可传。
 *
 * ★ 与 DevCfg.start 的装配必须保持一致。改一边就要改另一边 ——
 *   这是本文件唯一的存在意义，也是最容易漂移的地方。
 *   目前两边共用的构造只有 EngineBridge + DevCfgServer，所以还好。
 */
public final class DevCfgMain {

    private static Object server;
    private static int port;

    private DevCfgMain() { }

    public static void startForTest(Object ctx, int p) throws Exception {
        port = p;
        // 走包内可见的测试入口（DevCfgBootstrap 只在本模块内可见）
        DevCfgBootstrap.boot(ctx, p);
        server = Boolean.TRUE;
    }

    public static boolean running() {
        return DevCfgBootstrap.running();
    }

    public static boolean listening() {
        return DevCfgBootstrap.listening();
    }

    public static void stopForTest() {
        DevCfgBootstrap.stop();
        server = null;
    }
}
