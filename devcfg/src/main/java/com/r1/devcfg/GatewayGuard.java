package com.r1.devcfg;

import com.unisound.vui.engine.ANTDuplexHandler;
import com.unisound.vui.engine.ANTHandlerContext;

/**
 * 挂在 ANTPipeline 最前端的语音网关拦截器（复刻老汪 GatewayGuard）。
 * 继承 ANTDuplexHandler（同时具备 Inbound 与 Outbound 能力）：
 * - 当网关关闭（gw.enabled=false）时全部透传给原厂/已加载业务 Handler，零侵入；
 * - 开启时拦截唤醒、拾音停止与识别事件交由 {@link VoiceGateway} 处理；
 * - Outbound playTTS 拦截裸 PCM 唤醒提示（如 TIANTIAN 音色缺失 assets PCM），转为当前音色离线合成「我在」。
 */
public final class GatewayGuard extends ANTDuplexHandler {

    private final Object light;

    public GatewayGuard(Object light) {
        this.light = light;
    }

    @Override
    public boolean onWakeupResult(ANTHandlerContext ctx, String result) {
        if (ctx != null) {
            if (VoiceGateway.onWakeupResult(ctx, light, ctx.androidContext(), result)) {
                return true;
            }
        }
        return super.onWakeupResult(ctx, result);
    }

    @Override
    public boolean onASREventRecordingStop(ANTHandlerContext ctx) {
        if (ctx != null && VoiceGateway.isActive(ctx.androidContext())) {
            VoiceGateway.onAsrSessionEnd(ctx, light, ctx.androidContext(), "recording_stop");
            return true;
        }
        if (VoiceGateway.isFactoryHandled()) {
            return true;
        }
        VoiceGateway.onFactoryRecordingStop();
        return super.onASREventRecordingStop(ctx);
    }

    @Override
    public boolean onASREventRecognitionEnd(ANTHandlerContext ctx) {
        if (ctx != null && VoiceGateway.isActive(ctx.androidContext())) {
            VoiceGateway.onAsrSessionEnd(ctx, light, ctx.androidContext(), "recognition_end");
            return true;
        }
        return super.onASREventRecognitionEnd(ctx);
    }

    @Override
    protected boolean onASREventCancel(ANTHandlerContext ctx) {
        if (ctx != null && !VoiceGateway.isActive(ctx.androidContext()) && !VoiceGateway.isFactoryHandled()) {
            VoiceGateway.turnOffLoadingLampIfActive(ctx, light);
        }
        return super.onASREventCancel(ctx);
    }

    @Override
    protected boolean onTTSEventPlayingEnd(ANTHandlerContext ctx) {
        VoiceGateway.notifyLocalTtsFinished();
        // 仅在录音结束点亮过加载灯后，于原厂 TTS 结束时调用 onTTSEnd() 灭加载灯（不碰唤醒白灯，且不误伤“我在”）。
        if (ctx != null && !VoiceGateway.isActive(ctx.androidContext()) && !VoiceGateway.isFactoryHandled()) {
            VoiceGateway.onFactoryTtsPlayingEnd(ctx, light);
        }
        return super.onTTSEventPlayingEnd(ctx);
    }

    @Override
    protected boolean onTTSEventStop(ANTHandlerContext ctx) {
        VoiceGateway.notifyLocalTtsFinished();
        if (ctx != null && !VoiceGateway.isActive(ctx.androidContext()) && !VoiceGateway.isFactoryHandled()) {
            VoiceGateway.turnOffLoadingLampIfActive(ctx, light);
        }
        return super.onTTSEventStop(ctx);
    }

    @Override
    public boolean onASRError(ANTHandlerContext ctx, String error) {
        if (ctx != null && VoiceGateway.isActive(ctx.androidContext())) {
            VoiceGateway.onAsrSessionEnd(ctx, light, ctx.androidContext(), "asr_error");
            return true;
        }
        if (VoiceGateway.flushPendingLocalAsr()) {
            return true;
        }
        if (VoiceGateway.onFactoryAsrErrorFallback(ctx, light, ctx != null ? ctx.androidContext() : null)) {
            return true;
        }
        if (VoiceGateway.isFactoryHandled()) {
            return true;
        }
        return super.onASRError(ctx, error);
    }

    @Override
    public boolean onASRResultLocal(ANTHandlerContext ctx, String result) {
        if (ctx != null) {
            if (VoiceGateway.isActive(ctx.androidContext())) {
                return true;
            }
            if (VoiceGateway.onFactoryAsrResult(ctx, light, ctx.androidContext(), result, false)) {
                return true;
            }
        }
        return super.onASRResultLocal(ctx, result);
    }

    @Override
    public boolean onASRResultNet(ANTHandlerContext ctx, String result) {
        if (ctx != null) {
            if (VoiceGateway.isActive(ctx.androidContext())) {
                return true;
            }
            if (VoiceGateway.onFactoryAsrResult(ctx, light, ctx.androidContext(), result, true)) {
                return true;
            }
        }
        return super.onASRResultNet(ctx, result);
    }

    @Override
    public void playTTS(ANTHandlerContext ctx, String text) throws Exception {
        // ★ 非甜美女声（如 TIANTIAN）在原厂 AudioFileHelper 中缺失 assets PCM 时，
        //   会退化为 <WAV>/system/unisound/audio/wakeup/please_say.pcm</WAV>；
        //   裸 PCM 无 RIFF 头导致 USCTTS_ENGINE 报 -75036 静默无声。
        //   复刻小飞做法转为文字由当前音色（如天天）离线合成 "我在"。
        if (text != null && text.startsWith("<WAV>/system/unisound/audio/wakeup/")
                && text.endsWith(".pcm</WAV>")) {
            L.i("[gw] 替换裸PCM唤醒提示为合成应答: " + text + " -> 我在");
            super.playTTS(ctx, "我在");
            return;
        }
        if (text != null && !text.startsWith("<WAV>")
                && !VoiceGateway.consumeLocalTtsPassThrough(text)
                && ctx != null
                && VoiceGateway.takeOverStockPlayTts(ctx, light, ctx.androidContext(), text)) {
            return;
        }
        super.playTTS(ctx, text);
    }

    @Override
    public void onNLUResult(int type, String result, ANTHandlerContext ctx) throws Exception {
        VoiceGateway.captureFactoryWeatherNlu(result);
        if (ctx != null) {
            if (VoiceGateway.isActive(ctx.androidContext())) {
                return;
            }
            if (VoiceGateway.onFactoryAsrResult(ctx, light, ctx.androidContext(), result, true)) {
                return;
            }
        }
        super.onNLUResult(type, result, ctx);
    }

    @Override
    public void onNLUError(int type, String err, ANTHandlerContext ctx) throws Exception {
        if ((ctx != null && VoiceGateway.isActive(ctx.androidContext())) || VoiceGateway.isFactoryHandled()) {
            return;
        }
        super.onNLUError(type, err, ctx);
    }

    @Override
    public void onNLUEvent(int type, ANTHandlerContext ctx) throws Exception {
        if ((ctx != null && VoiceGateway.isActive(ctx.androidContext())) || VoiceGateway.isFactoryHandled()) {
            return;
        }
        super.onNLUEvent(type, ctx);
    }
}
