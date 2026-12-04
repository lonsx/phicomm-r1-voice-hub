package com.unisound.vui.handler;

import com.unisound.vui.engine.ANTHandler;
import com.unisound.vui.engine.ANTHandlerContext;

/** Compile-time stub for ANTEventDispatcher (not packaged into classes.dex). */
public class ANTEventDispatcher implements ANTHandler {
    public boolean onWakeupResult(ANTHandlerContext ctx, String result) { return false; }
    public boolean onASRError(ANTHandlerContext ctx, String error) { return false; }
    public boolean onASREventRecordingStop(ANTHandlerContext ctx) { return false; }
    public boolean onASREventRecognitionEnd(ANTHandlerContext ctx) { return false; }
    protected boolean onASREventCancel(ANTHandlerContext ctx) { return false; }
    protected boolean onTTSEventPlayingEnd(ANTHandlerContext ctx) { return false; }
    protected boolean onTTSEventStop(ANTHandlerContext ctx) { return false; }
    public boolean onASRResultLocal(ANTHandlerContext ctx, String result) { return false; }
    public boolean onASRResultNet(ANTHandlerContext ctx, String result) { return false; }
    public void playTTS(ANTHandlerContext ctx, String text) throws Exception { ctx.playTTS(text); }
    public void onNLUResult(int type, String result, ANTHandlerContext ctx) throws Exception {
        ctx.fireNLUResult(type, result);
    }
    public void onNLUError(int type, String err, ANTHandlerContext ctx) throws Exception {
        ctx.fireNLUError(type, err);
    }
    public void onNLUEvent(int type, ANTHandlerContext ctx) throws Exception {
        ctx.fireNLUEvent(type);
    }
}
