package com.r1.hub;

/**
 * Janus 注入方的唯一静态入口（trampoline）。
 *
 * 原厂 EchoService.onCreate() 里被插入的只有这一行：
 *     invoke-static {p0}, Lcom/r1/hub/JanusHook;->start(Landroid/content/Context;)V
 *
 * 这个类的形参必须是 Landroid/content/Context;，因为注入点传进来的是
 * EchoService（Context 的子类）。而 Hub.start 的形参故意写成 Object，
 * 目的是让 Hub 在 class 链接阶段完全不依赖 android.jar —— 这样即使
 * 注入点被放在很早期（framework 还没准备好 Context 类）也不会 NoClassDefFound。
 *
 * 有了这一层，换注入点/换签名都不用重新打补丁，只改这一个方法体。
 *
 * ★ 本类不引用任何 android.* 类型（Context 只出现在方法签名里，
 *   ART 校验时会去查类，但不需要真的加载），因此可以安全地在
 *   任何位置被调用。
 */
public final class JanusHook {

    private JanusHook() { }

    /** 由补丁插入的调用点。 */
    public static void start(android.content.Context context) {
        Hub.start(context);
    }
}
