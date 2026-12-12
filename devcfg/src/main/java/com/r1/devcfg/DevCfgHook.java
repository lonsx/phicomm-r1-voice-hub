package com.r1.devcfg;

/**
 * DeviceCfg 注入方的唯一静态入口（trampoline）。
 *
 * 原厂 ExampleApp.onCreate() 里被插入的只有这一行：
 *     invoke-static {p0}, Lcom/r1/devcfg/DevCfgHook;->start(Landroid/content/Context;)V
 *
 * 形参必须是 Landroid/content/Context; —— 注入点传进来的是 ExampleApp。
 * 而 DevCfg.start 的形参故意写成 Object，让主类在 class 链接阶段不依赖
 * android.jar（和 echohub 的 JanusHook 保持同一套路）。
 *
 * 两个入口都只依赖 android.content.Context 与 java.lang.Object，
 * 不引用任何 unisound 类型 —— 这样原厂 OTA 换了引擎包名也不影响注入。
 */
public final class DevCfgHook {

    private DevCfgHook() { }

    /** 注入点 ①：ExampleApp.onCreate 末尾 */
    public static void start(android.content.Context context) {
        DevCfg.start(context);
    }

    /**
     * 注入点 ②：ExampleANTEngineInitializer.onEngineInitDone(ANTEngine) 末尾。
     *
     * 为什么需要这一枪：CustomApiManager / PhicommSettingHandler 都没有静态单例，
     * 只在 onEngineInitDone 里被 new 出来然后塞进 ANTPipeline。要拿到它们，
     * 必须从这个方法的形参（engine）出发沿 pipeline 走。
     * 这是全包唯一能稳定拿到 engine 的地方。
     *
     * ★ 形参刻意写成 Object，不写 ANTEngine：
     *   invoke-static 传进去的是 p1（静态类型 ANTEngine），ART 校验只要求
     *   「可赋值给形参类型」，Object 恒成立 —— 于是这一枪完全不依赖原厂类型，
     *   OTA 换了引擎包名也照样能注入。引擎实例一路按 Object 传到 EngineBridge，
     *   全部走反射，不需要它的真实类型。
     *
     * ★ 若原厂后续 OTA 把方法签名改了，DexMerger 会直接报「找不到锚点」，
     *   而不是产出一个半残的包 —— 这是故意的。
     */
    public static void onEngine0(Object engine) {
        /* ★ 直写 logcat 的探针，不走 L 的文件日志。
         *
         * 为什么需要：L 只写 /data/data/<pkg>/files/devcfg.log。
         * 排查「钩子到底有没有执行」时，如果 logFile 还没 init
         * （onCreate 那枪没跑成功），L 就静默丢弃 —— 看起来像钩子没执行，
         * 实际可能是日志没落地。用 android.util.Log 直接打到 logcat，
         * 这个问题就排除了。调试完成后可以删掉这两行。
         *
         * 用 try/catch 包住：任何情况下都不能让探针影响主流程。 */
        try {
            android.util.Log.i("R1DevCfg", "onEngine0 钩子已执行，engine="
                    + (engine == null ? "null" : engine.getClass().getName()));
        } catch (Throwable ignore) { }
        DevCfg.onEngine(engine);
    }

    /** 供原厂 PhicommInitializeHandler 查询“屏蔽开机音效”开关（直接读本地 SP，开机即生效） */
    public static boolean isBootSoundMuted(Object context) {
        return VoiceGateway.isBootSoundMuted(context);
    }
}
