package com.unisound.vui.engine;

import android.content.Context;

/** Compile-time stub resolved at runtime by factory Unisound classes. */
public interface ANTHandlerContext {
    Context androidContext();
    void enterASR();
    void enterWakeup(boolean flag);
    void stopASR();
    void playTTS(String text);
    void cancelTTS();
    void fireNLUError(int type, String err);
    void fireNLUEvent(int type);
    void fireNLUResult(int type, String json);
}
