package com.r1.devcfg;

import android.os.Handler;
import android.os.Looper;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * 播放期免唤醒词动态同步器。
 *
 * 背景：
 *   1. 原厂仅在 DefaultMusicHandler / PhicommExternalMusicHandler(status==3) 内部播歌时
 *      通过 setWakeupWord(list, false) 注入 music_running_wakeup_words；
 *   2. EchoHub 点歌/听书/电台由 EchoService 播放，绕开了原厂 DefaultMusicHandler，
 *      导致引擎只加载主唤醒词（如「小讯小讯」），免唤醒「暂停播放」无法识别；
 *   3. 原厂 music_running_wakeup_words 列表自身也不含「停止播放」。
 *
 * 方案：
 *   在播放态（playing / MEDIA_PLAYING=1 / MEDIA_PAUSED=2 / MEDIA_PREPARING=3）期间，
 *   将主唤醒词 + 原厂 music_running_wakeup_words + 「停止播放」下发给 NativeANTEngine；
 *   停止或播完后恢复为主唤醒词，避免待机误唤醒，同时避开 ASR/TTS/休眠/外接音源期。
 */
final class PlaybackWakeupSync {

    private static final long POLL_INTERVAL_MS = 2000L;
    private static final long MIN_APPLY_INTERVAL_MS = 1200L;

    // EchoService Constant.java 中的 PlayState 数值定义
    private static final int MEDIA_PLAYING = 1;
    private static final int MEDIA_PAUSED = 2;
    private static final int MEDIA_PREPARING = 3;
    private static final int MEDIA_BUFFERING_START = 6;
    private static final int MEDIA_BUFFERING_END = 7;

    static final List<String> DEFAULT_MAIN_WAKEUP_WORDS = Collections.singletonList("小讯小讯");

    static final List<String> FALLBACK_MUSIC_WAKEUP_WORDS = Collections.unmodifiableList(Arrays.asList(
            "上一首", "下一首", "上一首歌", "下一首歌",
            "上一条新闻", "下一条新闻", "随便来首歌",
            "音量增大", "音量减小", "继续播放", "暂停播放"
    ));

    static final List<String> EXTRA_PLAYBACK_WAKEUP_WORDS = Collections.singletonList("停止播放");

    private static volatile Object appContextRef;
    private static volatile boolean started = false;
    private static volatile boolean lastPlaybackActive = false;
    private static volatile Boolean appliedPlaybackMode = null;
    private static volatile long lastApplyMs = 0L;
    private static volatile ScheduledExecutorService scheduler;
    private static volatile ScheduledFuture<?> pendingTrigger;
    private static final Object SYNC_LOCK = new Object();

    private PlaybackWakeupSync() { }

    static synchronized void start(Object appCtx) {
        if (appCtx != null) appContextRef = appCtx;
        if (started || appContextRef == null) return;
        started = true;
        scheduler = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "playback-wakeup-sync");
                t.setDaemon(true);
                return t;
            }
        });
        scheduler.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                try {
                    syncOnce();
                } catch (Throwable t) {
                    L.w("[wake-sync] 轮询异常: " + t.getMessage());
                }
            }
        }, 1200L, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
        L.i("[wake-sync] 播放期免唤醒词同步器已启动");
    }

    static void triggerSoon(long delayMs) {
        ScheduledExecutorService exec = scheduler;
        if (exec == null) return;
        synchronized (SYNC_LOCK) {
            if (pendingTrigger != null) {
                pendingTrigger.cancel(false);
            }
            pendingTrigger = exec.schedule(new Runnable() {
                @Override
                public void run() {
                    try {
                        syncOnce();
                    } catch (Throwable t) {
                        L.w("[wake-sync] 触发同步异常: " + t.getMessage());
                    }
                }
            }, Math.max(80L, delayMs), TimeUnit.MILLISECONDS);
        }
    }

    static boolean isPlaybackWakeupActive(JSONObject stateResp, boolean prevActive) {
        if (stateResp == null) return prevActive;
        if (stateResp.has("ok") && !stateResp.optBoolean("ok", true)) return prevActive;
        JSONObject data = stateResp.has("data") ? stateResp.optJSONObject("data") : stateResp;
        if (data == null) return prevActive;
        if (data.has("available") && !data.optBoolean("available", false)) return false;
        if (data.optBoolean("userPaused", false)) return false;
        boolean playing = data.optBoolean("playing", false);
        int playState = data.optInt("playState", 0);
        return playing
                || playState == MEDIA_PLAYING
                || playState == MEDIA_PREPARING
                || playState == MEDIA_BUFFERING_START
                || playState == MEDIA_BUFFERING_END;
    }

    static List<String> buildTargetWords(List<String> mainWords, List<String> musicWords, boolean playbackActive) {
        Set<String> set = new LinkedHashSet<String>();
        addCleanWords(set, mainWords);
        if (set.isEmpty()) {
            addCleanWords(set, DEFAULT_MAIN_WAKEUP_WORDS);
        }
        if (playbackActive) {
            List<String> base = (musicWords != null && !musicWords.isEmpty())
                    ? musicWords : FALLBACK_MUSIC_WAKEUP_WORDS;
            addCleanWords(set, base);
            addCleanWords(set, EXTRA_PLAYBACK_WAKEUP_WORDS);
        }
        return new ArrayList<String>(set);
    }

    static boolean sameWordSet(List<String> a, List<String> b) {
        if (a == null || b == null) return false;
        Set<String> sa = new LinkedHashSet<String>();
        Set<String> sb = new LinkedHashSet<String>();
        addCleanWords(sa, a);
        addCleanWords(sb, b);
        return !sa.isEmpty() && sa.equals(sb);
    }

    private static void addCleanWords(Set<String> dst, List<String> src) {
        if (src == null) return;
        for (int i = 0; i < src.size(); i++) {
            String s = src.get(i);
            if (s == null) continue;
            String trimmed = s.trim();
            if (!trimmed.isEmpty()) dst.add(trimmed);
        }
    }

    private static void syncOnce() {
        final Object appCtx = appContextRef;
        final EngineBridge eb = DevCfg.engineBridge();
        if (appCtx == null || eb == null || !eb.ready()) return;
        if (isExternalAudioMode()) return;
        if (!canMutateWakeupNow(eb)) return;

        JSONObject state = VoiceGateway.queryPlayerBriefState();
        final boolean nextActive = isPlaybackWakeupActive(state, lastPlaybackActive);
        lastPlaybackActive = nextActive;

        List<String> mainWords = resolveMainWakeupWords(appCtx);
        List<String> musicWords = nextActive ? resolveFactoryMusicWords(appCtx) : Collections.<String>emptyList();
        final List<String> desired = buildTargetWords(mainWords, musicWords, nextActive);

        List<String> currentEffective = resolveEffectiveWakeupWords(appCtx);
        boolean matchesEffective = currentEffective != null && !currentEffective.isEmpty()
                && sameWordSet(desired, currentEffective);
        boolean matchesApplied = appliedPlaybackMode != null && appliedPlaybackMode.booleanValue() == nextActive;
        if (matchesEffective || (currentEffective == null && matchesApplied)) {
            return;
        }

        long now = System.currentTimeMillis();
        if (now - lastApplyMs < MIN_APPLY_INTERVAL_MS) return;
        lastApplyMs = now;

        Runnable task = new Runnable() {
            @Override
            public void run() {
                if (isExternalAudioMode() || !canMutateWakeupNow(eb)) return;
                // 同步免唤醒词前清掉残留的 UPDATE_WAKEUPWORD，避免原厂误播「唤醒词修改成功」
                eb.clearUpdateWakeupWordAttr();
                boolean ok = eb.setWakeupWord(desired, false);
                if (ok) {
                    appliedPlaybackMode = Boolean.valueOf(nextActive);
                    L.i("[wake-sync] 同步唤醒词列表 playbackActive=" + nextActive + " words=" + desired);
                }
            }
        };
        try {
            new Handler(Looper.getMainLooper()).post(task);
        } catch (Throwable t) {
            task.run();
        }
    }

    private static boolean canMutateWakeupNow(EngineBridge eb) {
        if (eb == null || !eb.ready()) return false;
        if (VoiceGateway.isBusyForWakeupSync()) return false;
        if (eb.isIdle() || eb.isASR() || eb.isRecognition() || eb.isTTSPlaying()) return false;
        return eb.isWakeup();
    }

    private static boolean isExternalAudioMode() {
        try {
            Class<?> cls = Class.forName("com.phicomm.speaker.device.custom.status.PhicommDeviceStatusProcessor");
            Object inst = cls.getMethod("getInstance").invoke(null);
            if (inst != null) {
                Object st = cls.getMethod("getDeviceStatus").invoke(inst);
                if (st instanceof Number && ((Number) st).intValue() == 3) {
                    return true;
                }
            }
        } catch (Throwable ignore) { }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static List<String> resolveMainWakeupWords(Object appCtx) {
        if (appCtx != null) {
            try {
                Class<?> upCls = Class.forName("com.unisound.vui.util.UserPerferenceUtil");
                Class<?> ctxCls = Class.forName("android.content.Context");
                Object raw = upCls.getMethod("getWakeupWord", ctxCls).invoke(null, appCtx);
                if (raw instanceof List) {
                    return (List<String>) raw;
                }
            } catch (Throwable ignore) { }
        }
        return DEFAULT_MAIN_WAKEUP_WORDS;
    }

    @SuppressWarnings("unchecked")
    private static List<String> resolveFactoryMusicWords(Object appCtx) {
        if (appCtx != null) {
            try {
                Class<?> upCls = Class.forName("com.unisound.vui.util.UserPerferenceUtil");
                Class<?> ctxCls = Class.forName("android.content.Context");
                Method[] ms = upCls.getMethods();
                for (int i = 0; i < ms.length; i++) {
                    Method m = ms[i];
                    if ("getMusicRunningWakeupWords".equals(m.getName())
                            && m.getParameterTypes().length == 1) {
                        Object raw = m.invoke(null, appCtx);
                        if (raw instanceof List && !((List<?>) raw).isEmpty()) {
                            return (List<String>) raw;
                        }
                    }
                }
                Object res = appCtx.getClass().getMethod("getResources").invoke(appCtx);
                String pkg = String.valueOf(appCtx.getClass().getMethod("getPackageName").invoke(appCtx));
                if (res != null) {
                    int id = ((Integer) res.getClass().getMethod("getIdentifier", String.class, String.class, String.class)
                            .invoke(res, "music_running_wakeup_words", "array", pkg)).intValue();
                    if (id != 0) {
                        String[] arr = (String[]) res.getClass().getMethod("getStringArray", int.class).invoke(res, Integer.valueOf(id));
                        if (arr != null && arr.length > 0) {
                            return Arrays.asList(arr);
                        }
                    }
                }
            } catch (Throwable ignore) { }
        }
        return FALLBACK_MUSIC_WAKEUP_WORDS;
    }

    @SuppressWarnings("unchecked")
    private static List<String> resolveEffectiveWakeupWords(Object appCtx) {
        if (appCtx == null) return null;
        try {
            Class<?> upCls = Class.forName("com.unisound.vui.util.UserPerferenceUtil");
            Class<?> ctxCls = Class.forName("android.content.Context");
            Object raw = upCls.getMethod("getEffectWakeupword", ctxCls).invoke(null, appCtx);
            if (raw instanceof List) {
                return (List<String>) raw;
            }
        } catch (Throwable ignore) { }
        return null;
    }
}
