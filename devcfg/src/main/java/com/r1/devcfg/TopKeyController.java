package com.r1.devcfg;

/**
 * 顶部触控按键扩展控制器（由 patched {@code PhicommKeyEventController} 调用）：
 * <ul>
 *   <li>单击：响铃中的闹钟优先一键停止并恢复原媒体音量；非响铃放行原厂单击逻辑。</li>
 *   <li>双击：双向切换休眠闭麦状态（已唤醒/拾音 ⇄ 休眠闭麦 + 休眠指示灯）。</li>
 * </ul>
 */
public final class TopKeyController {

    private static volatile long lastDoubleClickMs = 0L;

    private TopKeyController() { }

    public static boolean onClick() {
        try {
            if (AlarmBridge.isRinging()) {
                L.i("[topkey] 单击停止正在响铃的闹钟");
                AlarmBridge.dismiss();
                return true;
            }
        } catch (Throwable t) {
            L.w("[topkey] onClick 异常: " + t.getMessage());
        }
        return false;
    }

    public static boolean onDoubleClick() {
        long now = System.currentTimeMillis();
        if (now - lastDoubleClickMs < 350L) {
            return true;
        }
        lastDoubleClickMs = now;
        final EngineBridge bridge = DevCfg.engineBridge();
        if (bridge == null) {
            return false;
        }
        boolean curDormant = false;
        try {
            Object ds = bridge.callApi("getDormantStatus", null);
            curDormant = "1".equals(String.valueOf(ds).trim());
        } catch (Throwable ignore) { }
        final boolean wantDormant = !curDormant;
        L.i("[topkey] 双击切换闭麦休眠: " + curDormant + " -> " + wantDormant);
        if (wantDormant) {
            VoiceGateway.abortActiveConnections();
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    bridge.callApi(wantDormant ? "openSleepMode" : "closeSleepMode", null);
                } catch (Throwable t) {
                    L.w("[topkey] 切换休眠接口异常: " + t.getMessage());
                }
                Object ctx = DevCfg.appContextRef();
                VoiceGateway.setDormantLed(ctx, wantDormant);
                if (wantDormant) {
                    bridge.stopWakeup();
                    VoiceGateway.suppressAllWakeupAndLoadingLights(ctx, null);
                } else {
                    VoiceGateway.resumeWakeupAfterDormant(ctx);
                }
            }
        }, "topkey-double").start();
        return true;
    }
}
