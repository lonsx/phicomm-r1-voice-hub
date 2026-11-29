package com.unisound.vui.engine;

import com.unisound.vui.handler.ANTEventDispatcher;

/** Compile-time stub for ANTDuplexHandler (not packaged into classes.dex). */
public class ANTDuplexHandler extends ANTEventDispatcher {
    @Override
    public void playTTS(ANTHandlerContext ctx, String text) throws Exception {
        ctx.playTTS(text);
    }
}
