package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.bus.BusAgent;
import com.r1.hub.ref.Ref;
import org.json.JSONObject;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 灯光：原厂逻辑联动（仅播放音乐时点亮底部 15 颗氛围灯） + 自研动画效果。
 *
 * ── 硬件灯环分工 ────────────────────────────────────────────────
 *   LedLight.setColor(long mask, int color)：
 *     - bit0..bit14  (MASK_ALL = 0x7FFF)      ：底部 15 颗 RGB 氛围灯
 *     - bit15..bit38 (0x7FFFFF8000)           ：顶部 24 颗白灯（唤醒方向 / 加载呼吸，由 device 侧控制）
 *   ★ 重要约束：LightAgent 只操作底部 0x7FFF，绝不写入顶部 0x7FFFFF8000 掩码，
 *     避免关闭氛围灯或暂停音乐时误灭顶部唤醒/拾音指示灯。
 *
 * ── 原厂逻辑对齐 ────────────────────────────────────────────────
 *   - 默认 musicOnly = true：灯光开关与效果设置仅作用于「音乐/媒体播放期间」。
 *   - 暂停、停止、待机或语音唤醒暂停音乐期间，自动熄灭底部氛围灯（LedLight 写 0）；
 *     恢复播放或切歌起播时自动恢复当前配置的灯效；若 LedLight 可用，同时通过总线
 *     LIGHT_POWER=0 关闭原厂 PlayerVisualizer，避免两套动画互相覆盖闪烁。
 */
public final class LightAgent {

    public interface PlaybackProbe {
        boolean isPlaying();
    }

    private static final PlaybackProbe DEFAULT_PROBE = new PlaybackProbe() {
        @Override
        public boolean isPlaying() {
            return PCtl.isPlaybackActiveNow();
        }
    };

    private static final String CLS_LED = "com.phicomm.speaker.player.light.LedLight";

    /** 当前效果 */
    private static volatile String effect = "off";
    /** 灯光功能总开关（开启后在 musicOnly 模式下会在播放音乐时自动亮起） */
    private static volatile boolean powered = false;
    /** 原厂逻辑开关：true = 仅播放音乐时亮起；false = 常亮 */
    private static volatile boolean musicOnly = true;
    /** 最近观测到的音乐播放态 */
    private static volatile boolean playbackActive = false;
    private static volatile int color = 0x4C8DFF;
    private static volatile int brightness = 80;
    private static volatile int speed = 50;
    private static volatile int scaleMode = 0;
    private static volatile boolean nightEnabled = false;
    private static volatile String nightPart = "both"; // both | top | bottom
    private static volatile int nightColor = 0xFF8C1A;
    private static volatile int nightBrightness = 30;
    private static volatile boolean demoActive = false;
    private static volatile String demoEffect = "rainbow";
    private static volatile int demoColor = 0x4C8DFF;
    private static volatile int demoBrightness = 80;
    private static ScheduledFuture<?> demoFuture;
    private static final java.util.concurrent.atomic.AtomicInteger demoGen =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static ScheduledFuture<?> nightAssertFuture;
    private static final java.util.concurrent.atomic.AtomicInteger nightAssertGen =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static ScheduledExecutorService lightExec;
    private static volatile PlaybackProbe playbackProbe = DEFAULT_PROBE;

    private static ScheduledFuture<?> animFuture;
    private static int cachedHsvColor = -1;
    private static float[] cachedHsv = new float[]{0f, 0f, 0f};
    private static int cachedBeatVol = 50;
    private static int cachedBeatVolFrame = -100;

    private static synchronized ScheduledExecutorService lightScheduler() {
        if (lightExec == null) {
            ScheduledThreadPoolExecutor ex = new ScheduledThreadPoolExecutor(1, new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "hub-light-sched");
                    t.setDaemon(true);
                    return t;
                }
            });
            try { ex.setRemoveOnCancelPolicy(true); } catch (Throwable ignore) { }
            lightExec = ex;
        }
        return lightExec;
    }
    private static final AtomicBoolean running = new AtomicBoolean(false);
    private static volatile Object beatVisualizer = null;
    private static volatile float beatLevel = 0f;
    private static volatile float beatLow = 0f;
    private static volatile float beatMid = 0f;
    private static volatile float beatHigh = 0f;
    private static volatile long lastFftMs = 0L;
    private static volatile boolean beatHasSignal = false;
    private static final Object WATCH_LOCK = new Object();
    private static Thread watchThread = null;
    private static int frame = 0;
    /**
     * 动画代数：每次 stopAnimation 自增。
     * ★ 必须有它 —— Timer.cancel() 之后已排队的那一帧仍会执行，
     *   会把刚熄灭的灯重新点亮（"关灯后闪一下又亮"就是这么来的）。
     *   帧任务里比对代数，不一致就直接返回。
     */
    private static final java.util.concurrent.atomic.AtomicInteger animGen =
            new java.util.concurrent.atomic.AtomicInteger(0);

    private LightAgent() { }

    // ---------------- 原厂 64~67 + 播放联动 ----------------

    /** 上次的非 off 效果，开灯时用来恢复（避免"开了但没效果"） */
    private static volatile String lastEffect = "mono";
    /** 关灯前的亮度，开灯时恢复（关灯会把 brightness 置 0） */
    private static volatile int lastBrightness = 80;

    public static synchronized void setPlaybackProbeForTest(PlaybackProbe probe) {
        playbackProbe = probe != null ? probe : DEFAULT_PROBE;
        playbackActive = probePlayback();
        syncHardwareState();
    }

    private static boolean probePlayback() {
        try {
            return playbackProbe.isPlaying();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 启动时从持久化配置恢复灯光设置 */
    public static void initFromConfig() {
        try {
            musicOnly = ConfigAgent.getBool("light.musicOnly");
            String cfgEff = ConfigAgent.str("light.effect", "mono");
            int c = parseColor(ConfigAgent.str("light.color", "#4C8DFF"));
            if (c >= 0) color = c;
            int bri = ConfigAgent.getInt("light.brightness", 80);
            if (bri > 0) lastBrightness = Math.min(100, bri);
            speed = Math.max(1, Math.min(100, ConfigAgent.getInt("light.speed", 50)));
            scaleMode = ConfigAgent.getInt("light.scale", 0) > 0 ? 1 : 0;

            boolean enabled = ConfigAgent.getBool("light.enabled");
            if (!"off".equalsIgnoreCase(cfgEff)) {
                lastEffect = cfgEff.toLowerCase();
            }
            if (enabled) {
                powered = true;
                effect = "off".equalsIgnoreCase(cfgEff) ? lastEffect : cfgEff.toLowerCase();
                brightness = lastBrightness > 0 ? lastBrightness : 80;
            } else {
                powered = false;
                effect = "off";
                brightness = 0;
            }
            nightEnabled = ConfigAgent.getBool("light.night.enabled");
            String np = ConfigAgent.str("light.night.part", "both").trim().toLowerCase();
            if ("top".equals(np) || "bottom".equals(np) || "amb".equals(np)) {
                nightPart = "amb".equals(np) ? "bottom" : np;
            } else {
                nightPart = "both";
            }
            int nc = parseColor(ConfigAgent.str("light.night.color", "#FF8C1A"));
            if (nc >= 0) nightColor = nc;
            int nb = ConfigAgent.getInt("light.night.brightness", 30);
            nightBrightness = Math.max(0, Math.min(100, nb));
            if (hasLed()) {
                BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 0, null);
            }
            playbackActive = probePlayback();
            syncHardwareState(true);
            ensureWatcherIfNeeded();
        } catch (Throwable t) {
            L.w("恢复灯光配置失败: " + t.getMessage());
        }
    }

    /** 正在播放音乐且氛围灯已开启：优先级高于夜灯（播音乐切氛围灯，停音乐回夜灯） */
    private static boolean isMusicAmbientActive() {
        return powered && !"off".equals(effect) && brightness > 0 && playbackActive;
    }

    /** 当前硬件底部 15 颗灯是否应该点亮（临时演示 > 播放中的音乐氛围灯 > 夜灯 > 待机常亮氛围灯） */
    public static boolean shouldEmitHardwareLight() {
        return demoActive
                || isMusicAmbientActive()
                || (!nightEnabled && powered && !"off".equals(effect) && brightness > 0 && !musicOnly);
    }

    private static String effectiveMode() {
        if (demoActive) return "demo";
        if (isMusicAmbientActive()) return "ambient";
        if (nightEnabled) return "night";
        if (shouldEmitHardwareLight()) return "ambient";
        return "off";
    }

    private static int activeColor() {
        return demoActive ? demoColor : color;
    }

    private static int activeBrightness() {
        return demoActive ? demoBrightness : brightness;
    }

    private static void cancelNightAssert() {
        nightAssertGen.incrementAndGet();
        if (nightAssertFuture != null) {
            try { nightAssertFuture.cancel(false); } catch (Throwable ignore) { }
            nightAssertFuture = null;
        }
    }

    /**
     * 夜灯点亮后的延迟补写：原厂 LIGHT_ID_LOADING(203) 在 /system/etc/lights_effects.conf 中是
     * 3300ms 周期的内核 color_group 呼吸动画（关闭时另附 200ms 渐灭动画）。实测刚说完“打开夜灯”后
     * 1.3s 内写入 led_color 仍会被尚未结束的 203 内核动画覆盖成黑灯，必须覆盖完整 3.3s+0.2s 窗口。
     */
    private static void scheduleNightAssert() {
        cancelNightAssert();
        if (!nightEnabled || !hasLed()) return;
        final int myGen = nightAssertGen.get();
        final int[] delays = {400, 1200, 2400, 3800};
        ScheduledExecutorService exec = lightScheduler();
        for (int i = 0; i < delays.length; i++) {
            final boolean last = (i == delays.length - 1);
            final int dMs = delays[i];
            ScheduledFuture<?> f = exec.schedule(new Runnable() {
                @Override
                public void run() {
                    synchronized (LightAgent.class) {
                        if (nightAssertGen.get() != myGen || !nightEnabled || demoActive) {
                            if (last) nightAssertFuture = null;
                            return;
                        }
                        applyNightHardware(true);
                        if (last) {
                            L.i("夜灯延迟补写完成: +" + dMs + "ms");
                            nightAssertFuture = null;
                        }
                    }
                }
            }, dMs, TimeUnit.MILLISECONDS);
            if (last) nightAssertFuture = f;
        }
    }

    /** 静态氛围灯（mono/solid）在播放恢复时也可能遇上 203 的 3.3s 内核动画尾巴，补写一次兜底 */
    private static void scheduleStaticAmbientAssert(final int rgb) {
        if (!hasLed()) return;
        final int myGen = animGen.get();
        lightScheduler().schedule(new Runnable() {
            @Override
            public void run() {
                synchronized (LightAgent.class) {
                    if (animGen.get() != myGen || demoActive) return;
                    if (!shouldEmitHardwareLight()) return;
                    if (!"mono".equals(effect) && !"solid".equals(effect)) return;
                    setLedColor(rgb);
                }
            }
        }, 3800L, TimeUnit.MILLISECONDS);
    }

    private static void cancelDemo() {
        demoGen.incrementAndGet();
        demoActive = false;
        if (demoFuture != null) {
            try { demoFuture.cancel(false); } catch (Throwable ignore) { }
            demoFuture = null;
        }
    }

    /**
     * 临时灯光演示（不影响已保存的 musicOnly / light.enabled / light.effect 配置）。
     * 到时自动恢复进入演示前的真实硬件灯态；若期间有手动调灯操作则立即取消恢复定时器。
     */
    public static synchronized boolean renewDemo(int durationMs) {
        if (!demoActive) return false;
        int dur = Math.max(1000, Math.min(30000, durationMs <= 0 ? 10000 : durationMs));
        final int myGen = demoGen.incrementAndGet();
        if (demoFuture != null) {
            try { demoFuture.cancel(false); } catch (Throwable ignore) { }
            demoFuture = null;
        }
        demoFuture = lightScheduler().schedule(new Runnable() {
            @Override
            public void run() {
                synchronized (LightAgent.class) {
                    if (demoGen.get() != myGen) return;
                    demoActive = false;
                    demoFuture = null;
                    playbackActive = probePlayback();
                    syncHardwareState(true);
                }
            }
        }, dur, TimeUnit.MILLISECONDS);
        L.i("临时灯光演示续期: effect=" + demoEffect + " duration=" + dur + "ms");
        return true;
    }

    public static synchronized boolean demo(String name, String colorHex, int durationMs) {
        String eff = (name == null || name.trim().isEmpty()) ? "rainbow" : name.trim().toLowerCase();
        if ("demo".equals(eff) || "on".equals(eff)) eff = "rainbow";
        int dur = Math.max(1000, Math.min(30000, durationMs <= 0 ? 10000 : durationMs));
        int useColor = color;
        if (colorHex != null && !colorHex.trim().isEmpty()) {
            int parsed = parseColor(colorHex);
            if (parsed >= 0) useColor = parsed;
        }
        int useBri = lastBrightness > 0 ? lastBrightness : 80;
        if (brightness > useBri) useBri = brightness;

        cancelDemo();
        cancelNightAssert();
        if (!hasLed()) {
            BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_EFFECT, effectCode(eff), null);
            L.w("LedLight 不存在，临时演示 " + eff + " 仅发总线");
            return false;
        }

        final int myGen = demoGen.incrementAndGet();
        demoEffect = eff;
        demoColor = useColor;
        demoBrightness = Math.max(20, Math.min(100, useBri));
        demoActive = true;
        syncHardwareState(false);

        demoFuture = lightScheduler().schedule(new Runnable() {
            @Override
            public void run() {
                synchronized (LightAgent.class) {
                    if (demoGen.get() != myGen) return;
                    demoActive = false;
                    demoFuture = null;
                    playbackActive = probePlayback();
                    syncHardwareState(true);
                }
            }
        }, dur, TimeUnit.MILLISECONDS);
        L.i("临时灯光演示启动: effect=" + eff + " duration=" + dur + "ms");
        return true;
    }

    private static boolean needPlaybackWatcher() {
        return powered && hasLed() && (musicOnly || nightEnabled);
    }

    /** 由 PCtl 播放控制操作主动推送状态提示，零延迟同步灯效 */
    public static void onPlaybackStateHint(boolean playing) {
        boolean wasPlaying = playbackActive;
        playbackActive = playing;
        if (powered && (musicOnly || nightEnabled)) {
            syncHardwareState(wasPlaying && !playing);
        }
    }

    /** 切歌/起播/断开投屏后异步多点复核一次真实播放状态 */
    public static void syncPlaybackAsync() {
        if (!powered || (!musicOnly && !nightEnabled)) return;
        int[] waits = {0, 200, 600};
        ScheduledExecutorService exec = lightScheduler();
        for (int i = 0; i < waits.length; i++) {
            exec.schedule(new Runnable() {
                @Override
                public void run() {
                    try {
                        boolean cur = probePlayback();
                        if (cur != playbackActive) {
                            boolean wasPlaying = playbackActive;
                            playbackActive = cur;
                            syncHardwareState(wasPlaying && !cur);
                        }
                    } catch (Throwable ignore) { }
                }
            }, waits[i], TimeUnit.MILLISECONDS);
        }
    }

    private static void ensureWatcherIfNeeded() {
        if (!needPlaybackWatcher()) return;
        synchronized (WATCH_LOCK) {
            if (watchThread != null && watchThread.isAlive()) return;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (powered && (musicOnly || nightEnabled)) {
                        try {
                            Thread.sleep(playbackActive ? 500L : 800L);
                            boolean cur = probePlayback();
                            if (cur != playbackActive) {
                                boolean wasPlaying = playbackActive;
                                playbackActive = cur;
                                syncHardwareState(wasPlaying && !cur);
                            }
                        } catch (InterruptedException ie) {
                            return;
                        } catch (Throwable ignore) { }
                    }
                }
            }, "hub-light-watch");
            t.setDaemon(true);
            watchThread = t;
            t.start();
        }
    }

    private static void syncHardwareState() {
        syncHardwareState(false);
    }

    private static synchronized void syncHardwareState(boolean restoreNight) {
        stopAnimation();
        if (demoActive) {
            if (!hasLed()) return;
            BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 0, null);
            if ("mono".equals(demoEffect) || "solid".equals(demoEffect)) {
                setLedColor(scaledColor(demoColor, demoBrightness));
            } else {
                startAnimation(demoEffect);
            }
            return;
        }
        if (isMusicAmbientActive()) {
            // 播放中的音乐氛围灯优先于夜灯：取消夜灯延迟补写，熄灭顶部夜灯珠，切入氛围灯效
            cancelNightAssert();
            if (!hasLed()) return;
            BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 0, null);
            if (nightEnabled) {
                setLedMaskColor(MASK_TOP, 0, true);
            }
            if ("mono".equals(effect) || "solid".equals(effect)) {
                int outRgb = scaledColor(color, brightness);
                setLedColor(outRgb);
                scheduleStaticAmbientAssert(outRgb);
            } else {
                startAnimation(effect);
            }
            return;
        }
        if (nightEnabled) {
            // 无音乐播放时夜灯优先；仅在启动恢复、夜灯开关、音乐停止、演示结束时传 restoreNight=true，
            // 普通氛围灯操作传 restoreNight=false，避免未播音乐打开氛围灯时误点亮夜灯。
            if (restoreNight && hasLed()) {
                BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 0, null);
                applyNightHardware();
                scheduleNightAssert();
            }
            return;
        }
        if (!shouldEmitHardwareLight()) {
            if (hasLed()) {
                BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 0, null);
                ledOff();
            }
            return;
        }
        if (!hasLed()) return;
        BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 0, null);
        if ("mono".equals(effect) || "solid".equals(effect)) {
            int outRgb = scaledColor(color, brightness);
            setLedColor(outRgb);
            scheduleStaticAmbientAssert(outRgb);
        } else {
            startAnimation(effect);
        }
    }

    private static void persistKey(String key, Object val) {
        try {
            ConfigAgent.set(key, val);
        } catch (Throwable ignore) { }
    }

    public static boolean power(boolean on) {
        cancelDemo();
        if (!on) {
            boolean wasMusicAmbient = isMusicAmbientActive();
            effect = "off";
            powered = false;
            if (brightness > 0) lastBrightness = brightness;
            brightness = 0;
            persistKey("light.enabled", Boolean.FALSE);
            if (nightEnabled) {
                if (wasMusicAmbient) {
                    syncHardwareState(true);
                }
            } else {
                stopAnimation();
                boolean led = ledOff();
                BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 0, null);
                if (!led) {
                    L.w("关灯：LedLight 不可用，仅发总线 LIGHT_POWER=0");
                }
            }
            return true;
        }

        if (lastBrightness <= 0) lastBrightness = 80;
        brightness = lastBrightness;
        powered = true;
        if (lastEffect == null || lastEffect.isEmpty() || "off".equals(lastEffect)) {
            lastEffect = "mono";
        }
        effect = lastEffect;
        persistKey("light.enabled", Boolean.TRUE);
        if (hasLed()) {
            BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 0, null);
            playbackActive = probePlayback();
            syncHardwareState(false);
            ensureWatcherIfNeeded();
            return true;
        }
        return BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 1, null);
    }

    public static boolean setMusicOnly(boolean only) {
        cancelDemo();
        musicOnly = only;
        persistKey("light.musicOnly", Boolean.valueOf(only));
        playbackActive = probePlayback();
        syncHardwareState();
        ensureWatcherIfNeeded();
        return true;
    }

    public static boolean brightness(int v) {
        if (v < 0) v = 0;
        if (v > 100) v = 100;
        brightness = v;
        if (v > 0) lastBrightness = v;
        persistKey("light.brightness", Integer.valueOf(v));
        boolean bus = BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_BRIGHTNESS, v, null);
        if (!powered || "off".equals(effect)) {
            return true;
        }
        if (hasLed()) {
            syncHardwareState();
            return true;
        }
        return bus;
    }

    /** 按亮度百分比压暗一个颜色（0% → 全黑） */
    private static int scaledColor(int rgb, int pct) {
        if (pct <= 0) return 0;
        if (pct >= 100) return rgb & 0xFFFFFF;
        int r = (int) (((rgb >> 16) & 0xFF) * pct / 100);
        int g = (int) (((rgb >> 8) & 0xFF) * pct / 100);
        int b = (int) ((rgb & 0xFF) * pct / 100);
        return (r << 16) | (g << 8) | b;
    }

    public static boolean speed(int v) {
        if (v < 1) v = 1;
        if (v > 100) v = 100;
        speed = v;
        persistKey("light.speed", Integer.valueOf(v));
        boolean bus = BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_SPEED, v, null);
        if (hasLed() && shouldEmitHardwareLight() && !"mono".equals(effect) && !"solid".equals(effect)) {
            syncHardwareState();
            return true;
        }
        return bus;
    }

    public static boolean scale(int v) {
        scaleMode = v > 0 ? 1 : 0;
        persistKey("light.scale", Integer.valueOf(scaleMode));
        return BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_SCALE, scaleMode, null);
    }

    // ---------------- 自研 68/70 ----------------

    /** 反射句柄缓存：避免动画循环每帧重复执行 Class.forName / getMethod / getDeclaredField */
    private static volatile boolean ledLookupDone = false;
    private static volatile Class<?> cachedLedCls = null;
    private static volatile java.lang.reflect.Method cachedSetColorNative = null;
    private static volatile java.lang.reflect.Method cachedSetColorFallback = null;
    private static volatile java.lang.reflect.Field cachedMColorField = null;
    private static volatile long lastLoggedMask = -1L;
    private static volatile int lastLoggedRgb = -1;
    private static volatile String lastLoggedApi = "";

    private static void ensureLedHandles() {
        if (ledLookupDone) return;
        synchronized (LightAgent.class) {
            if (ledLookupDone) return;
            Class<?> c = Ref.cls(CLS_LED);
            cachedLedCls = c;
            if (c != null) {
                try {
                    cachedSetColorNative = c.getMethod("set_color", long.class, int.class);
                } catch (Throwable ignore) { }
                try {
                    cachedSetColorFallback = c.getMethod("setColor", long.class, int.class);
                } catch (Throwable ignore) { }
                try {
                    java.lang.reflect.Field f = c.getDeclaredField("mColor");
                    f.setAccessible(true);
                    cachedMColorField = f;
                } catch (Throwable ignore) { }
            }
            ledLookupDone = true;
        }
    }

    /** LedLight 是否可用 */
    public static boolean hasLed() {
        if (!ledLookupDone) ensureLedHandles();
        if (cachedLedCls != null) return true;
        // 早期进程可能尚未加载类，未拿到时允许按需重试
        Class<?> c = Ref.cls(CLS_LED);
        if (c != null) {
            ledLookupDone = false;
            ensureLedHandles();
            return cachedLedCls != null;
        }
        return false;
    }

    /** 底部 15 颗氛围灯的掩码（bit0..bit14） */
    private static final long MASK_ALL = 0x7FFFL;
    /** 顶部 24 颗拾音灯的掩码（bit15..bit38，与小智 Amb.TOP 一致） */
    private static final long MASK_TOP = 0x7FFFFF8000L;

    /**
     * 写某一组灯珠的颜色。
     *
     * @param mask  灯珠掩码（MASK_ALL = 底部 15 颗）
     * @param rgb   0xRRGGBB；**传 0 即熄灭**
     * @return 调用成功返回 true
     */
    private static boolean setLedMaskColor(long mask, int rgb) {
        return setLedMaskColor(mask, rgb, false);
    }

    private static boolean setLedMaskColor(long mask, int rgb, boolean quiet) {
        if (!hasLed()) {
            if (!"missing".equals(lastLoggedApi)) {
                lastLoggedApi = "missing";
                L.w("setLedMaskColor: LedLight 类不存在");
            }
            return false;
        }
        int maskedRgb = rgb & 0xFFFFFF;
        // ★ 优先直调 native set_color(long, int)，绕过原厂 LedLight.setColor 只比较
        //   单个静态 mColor（不区分 mask）导致的缓存吞调用 bug：否则先关顶部 MASK_TOP=0
        //   会把 mColor 置 0，紧接着关底部 MASK_ALL=0 时被 setColor 直接跳过，夜灯永远关不掉。
        if (cachedSetColorNative != null) {
            try {
                cachedSetColorNative.invoke(null, Long.valueOf(mask), Integer.valueOf(maskedRgb));
                resetLedCacheSentinel();
                if (!quiet) logLedWriteOnce("set_color", mask, maskedRgb);
                return true;
            } catch (Throwable t2) {
                L.w("ref:set_color 失败(" + t2.getClass().getSimpleName()
                        + ": " + t2.getMessage() + ")，回退 setColor");
            }
        }
        if (cachedSetColorFallback != null) {
            try {
                cachedSetColorFallback.invoke(null, Long.valueOf(mask), Integer.valueOf(maskedRgb));
                if (!quiet) logLedWriteOnce("setColor", mask, maskedRgb);
                return true;
            } catch (Throwable t) {
                L.w("ref:setColor 失败: " + t.getMessage());
            }
        }
        return false;
    }

    private static void logLedWriteOnce(String api, long mask, int maskedRgb) {
        boolean sameKind = api.equals(lastLoggedApi) && mask == lastLoggedMask;
        boolean powerFlip = (lastLoggedRgb <= 0 && maskedRgb > 0) || (lastLoggedRgb > 0 && maskedRgb == 0);
        if (!sameKind || powerFlip) {
            lastLoggedApi = api;
            lastLoggedMask = mask;
            lastLoggedRgb = maskedRgb;
            L.i("ref:" + api + String.format(" mask=0x%X color=#%06X -> OK", mask, maskedRgb));
        } else {
            lastLoggedRgb = maskedRgb;
        }
    }

    private static void resetLedCacheSentinel() {
        java.lang.reflect.Field f = cachedMColorField;
        if (f == null) return;
        try {
            // 置为 24-bit RGB 不可达哨兵 -1，防止原厂 PlayerVisualizer.disable() 等调 setColor(..., 0) 被跳过
            f.setInt(null, -1);
        } catch (Throwable ignore) { }
    }

    /** 写底部 15 颗灯为某个颜色 */
    private static boolean setLedColor(int rgb) {
        return setLedMaskColor(MASK_ALL, rgb);
    }

    /**
     * 真正把灯熄灭：掩码全写颜色 0。
     *
     * <p>★ 这是唯一可靠的关灯方式。之前的实现发总线 64=0 或调亮度 0，
     * 前者在原厂固件里只改 mUserEnable 不保证断光，后者只是把 luma gain
     * 调到 0（最暗），灯珠其实还在通电 —— 用户看到的就是"关了还亮着"。</p>
     */
    private static boolean ledOff() {
        return setLedMaskColor(MASK_ALL, 0);
    }

    /**
     * 应用效果。
     * @return 成功返回 true；effect 不认识或 LED 不可用返回 false
     */
    public static boolean applyEffect(String name, String colorHex) {
        cancelDemo();
        if (name == null) name = "off";
        name = name.toLowerCase();
        if (colorHex != null && !colorHex.isEmpty()) {
            int c = parseColor(colorHex);
            if (c >= 0) color = c;
        }

        stopAnimation();

        if ("off".equals(name)) {
            return power(false);
        }

        // 记录"最后一次非 off 效果"，供 light.power(true) 恢复
        String normEff = "solid".equals(name) ? "solid" : name;
        lastEffect = normEff;
        if (brightness <= 0) {
            brightness = lastBrightness > 0 ? lastBrightness : 80;
        }

        if ("mono".equals(normEff) || "solid".equals(normEff)) {
            effect = normEff;
            powered = true;
            if (!hasLed()) {
                BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_EFFECT, 3, null);
                return false;
            }
            BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 0, null);
            persistKey("light.enabled", Boolean.TRUE);
            persistKey("light.effect", effect);
            persistKey("light.color", String.format("#%06X", color & 0xFFFFFF));
            playbackActive = probePlayback();
            syncHardwareState(false);
            ensureWatcherIfNeeded();
            return true;
        }

        if (!hasLed()) {
            // 没有 LED 入口：发总线试试，但如实返回 false
            BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_EFFECT, effectCode(normEff), null);
            L.w("LedLight 不存在，效果 " + normEff + " 只能发总线（原厂可能无接收者）");
            return false;
        }

        effect = normEff;
        powered = true;
        BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 0, null);
        persistKey("light.enabled", Boolean.TRUE);
        persistKey("light.effect", effect);
        persistKey("light.color", String.format("#%06X", color & 0xFFFFFF));
        playbackActive = probePlayback();
        syncHardwareState();
        ensureWatcherIfNeeded();
        return true;
    }

    private static int effectCode(String name) {
        if ("rainbow".equals(name) || "aurora".equals(name)) return 1;
        if ("rotate".equals(name) || "marquee".equals(name)) return 2;
        if ("mono".equals(name) || "solid".equals(name)) return 3;
        if ("pulse".equals(name) || "breath".equals(name) || "spectrum".equals(name)) return 4;
        return 0;
    }

    private static void startBeatVisualizer() {
        stopBeatVisualizer();
        try {
            Class<?> visCls = Class.forName("android.media.audiofx.Visualizer");
            Class<?> listenerCls = Class.forName("android.media.audiofx.Visualizer$OnDataCaptureListener");
            final Object vis = visCls.getConstructor(int.class).newInstance(Integer.valueOf(0));
            try {
                int[] range = (int[]) visCls.getMethod("getCaptureSizeRange").invoke(null);
                int capSize = (range != null && range.length > 0) ? range[0] : 128;
                if (capSize < 128 && range != null && range.length > 1) capSize = Math.min(256, range[1]);
                visCls.getMethod("setCaptureSize", int.class).invoke(vis, Integer.valueOf(capSize));
            } catch (Throwable ignore) { }
            try {
                visCls.getMethod("setScalingMode", int.class).invoke(vis, Integer.valueOf(scaleMode > 0 ? 1 : 0));
            } catch (Throwable ignore) { }
            int rate = 10000;
            try {
                Integer maxR = (Integer) visCls.getMethod("getMaxCaptureRate").invoke(null);
                if (maxR != null && maxR.intValue() > 0) {
                    rate = Math.max(4000, Math.min(12000, maxR.intValue() / 2));
                }
            } catch (Throwable ignore) { }
            Object proxy = java.lang.reflect.Proxy.newProxyInstance(
                    listenerCls.getClassLoader(),
                    new Class<?>[]{listenerCls},
                    new java.lang.reflect.InvocationHandler() {
                        @Override
                        public Object invoke(Object p, java.lang.reflect.Method m, Object[] args) {
                            if ("onFftDataCapture".equals(m.getName()) && args != null && args.length >= 2 && args[1] instanceof byte[]) {
                                onBeatFft((byte[]) args[1]);
                            }
                            return null;
                        }
                    });
            visCls.getMethod("setDataCaptureListener", listenerCls, int.class, boolean.class, boolean.class)
                    .invoke(vis, proxy, Integer.valueOf(rate), Boolean.FALSE, Boolean.TRUE);
            visCls.getMethod("setEnabled", boolean.class).invoke(vis, Boolean.TRUE);
            beatVisualizer = vis;
            L.i("律动 FFT Visualizer 已启用 rate=" + rate + "mHz scale=" + scaleMode);
        } catch (Throwable t) {
            beatVisualizer = null;
            L.w("律动 FFT Visualizer 不可用，回退动态律动波: " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private static void stopBeatVisualizer() {
        Object vis = beatVisualizer;
        beatVisualizer = null;
        beatHasSignal = false;
        beatLevel = 0f;
        beatLow = 0f;
        beatMid = 0f;
        beatHigh = 0f;
        lastFftMs = 0L;
        if (vis == null) return;
        try {
            vis.getClass().getMethod("setEnabled", boolean.class).invoke(vis, Boolean.FALSE);
        } catch (Throwable ignore) { }
        try {
            vis.getClass().getMethod("release").invoke(vis);
        } catch (Throwable ignore) { }
    }

    private static void onBeatFft(byte[] fft) {
        if (fft == null || fft.length < 16) return;
        int bins = fft.length / 2;
        double sumLow = 0, sumMid = 0, sumHigh = 0;
        int cLow = 0, cMid = 0, cHigh = 0;
        for (int k = 1; k < bins; k++) {
            int re = fft[2 * k];
            int im = fft[2 * k + 1];
            double mag = Math.sqrt(re * re + im * im);
            if (k < bins / 6) {
                sumLow += mag; cLow++;
            } else if (k < bins / 2) {
                sumMid += mag; cMid++;
            } else {
                sumHigh += mag; cHigh++;
            }
        }
        float rawLow = cLow > 0 ? (float) Math.min(1.0, (sumLow / cLow) / 42.0) : 0f;
        float rawMid = cMid > 0 ? (float) Math.min(1.0, (sumMid / cMid) / 28.0) : 0f;
        float rawHigh = cHigh > 0 ? (float) Math.min(1.0, (sumHigh / cHigh) / 20.0) : 0f;
        float rawAll = Math.min(1.0f, rawLow * 0.55f + rawMid * 0.30f + rawHigh * 0.15f);
        // 快升慢落包络，节拍更跟手不闪烁
        beatLow = rawLow > beatLow ? (beatLow * 0.30f + rawLow * 0.70f) : (beatLow * 0.72f + rawLow * 0.28f);
        beatMid = rawMid > beatMid ? (beatMid * 0.30f + rawMid * 0.70f) : (beatMid * 0.72f + rawMid * 0.28f);
        beatHigh = rawHigh > beatHigh ? (beatHigh * 0.30f + rawHigh * 0.70f) : (beatHigh * 0.72f + rawHigh * 0.28f);
        beatLevel = rawAll > beatLevel ? (beatLevel * 0.28f + rawAll * 0.72f) : (beatLevel * 0.74f + rawAll * 0.26f);
        if (rawAll > 0.04f) {
            beatHasSignal = true;
            lastFftMs = System.currentTimeMillis();
        }
    }

    private static void startAnimation(final String name) {
        if (!running.compareAndSet(false, true)) return;
        final int gen = animGen.get();     // 记下本代编号
        frame = 0;
        final boolean isBeat = "pulse".equals(name) || "spectrum".equals(name);
        if (isBeat) {
            startBeatVisualizer();
        }
        int sp = Math.min(100, Math.max(1, speed));
        int period;
        if ("rainbow".equals(name) || "aurora".equals(name) || "marquee".equals(name)
                || "rotate".equals(name) || isBeat) {
            period = Math.max(55, 255 - sp * 2);
            if (demoActive && period > 90) period = 90;
        } else {
            period = Math.max(60, 460 - sp * 4);
            if (demoActive && period > 120) period = 120;
        }

        animFuture = lightScheduler().scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                if (!running.get()) return;
                if (animGen.get() != gen) return;   // 已被 stop，丢弃过期帧
                try {
                    frame++;
                    boolean quiet = frame > 1;
                    int rawRgb;
                    int useColor = activeColor();
                    int useBri = activeBrightness();
                    if ("rainbow".equals(name)) {
                        // 真·15 颗七彩环形流光：每颗间隔 24° 铺满 360° 色相环，随帧平滑旋转
                        int baseHue = (frame * 15) % 360;
                        for (int i = 0; i < 15; i++) {
                            int rgb = hsv((baseHue + i * 24) % 360, 255, 255);
                            setLedMaskColor(1L << i, scaledColor(rgb, useBri), quiet);
                        }
                        return;
                    } else if ("rotate".equals(name) || "marquee".equals(name)) {
                        // 流光/跑马灯：亮头 + 拖尾渐变顺时针扫过 15 颗底灯
                        int pos = frame % 15;
                        int hue = (frame * 18) % 360;
                        setLedMaskColor(MASK_ALL, scaledColor(useColor, Math.max(10, useBri / 6)), quiet);
                        setLedMaskColor(1L << ((pos + 13) % 15), scaledColor(hsv((hue + 320) % 360, 255, 255), Math.max(15, useBri * 30 / 100)), quiet);
                        setLedMaskColor(1L << ((pos + 14) % 15), scaledColor(hsv((hue + 340) % 360, 255, 255), Math.max(25, useBri * 65 / 100)), quiet);
                        setLedMaskColor(1L << pos, scaledColor(hsv(hue, 255, 255), useBri), quiet);
                        return;
                    } else if ("aurora".equals(name)) {
                        // 极光多灯渐变：青-绿-蓝-紫在整环上同时波动流转
                        for (int i = 0; i < 15; i++) {
                            double wave = (Math.sin(frame * 0.28 + i * 0.42) + 1.0) * 0.5;
                            int hue = 140 + (int) Math.round(wave * 150.0);
                            setLedMaskColor(1L << i, scaledColor(hsv(hue % 360, 225, 255), useBri), quiet);
                        }
                        return;
                    } else if ("breath".equals(name)) {
                        // 呼吸灯：正弦包络平滑明暗
                        double wave = (Math.sin(frame * 0.22) + 1.0) * 0.5;
                        int b = (int) Math.round(30 + wave * 225);
                        int c = useColor & 0xFFFFFF;
                        int r = ((c >> 16) & 0xFF) * b / 255;
                        int g = ((c >> 8) & 0xFF) * b / 255;
                        int bl = (c & 0xFF) * b / 255;
                        rawRgb = (r << 16) | (g << 8) | bl;
                    } else if ("pulse".equals(name) || "spectrum".equals(name)) {
                        // 音乐律动/频谱：有实时 FFT 能量时真跟节奏跳动；无信号/不支持时走动态 15 珠双拍律动波（绝不静止）
                        boolean liveFft = beatHasSignal && (System.currentTimeMillis() - lastFftMs < 900L);
                        if (frame - cachedBeatVolFrame >= 10 || frame < cachedBeatVolFrame) {
                            int v = Volume.get();
                            cachedBeatVol = v < 0 ? 50 : v;
                            cachedBeatVolFrame = frame;
                        }
                        float volBoost = 0.55f + 0.45f * (Math.min(100, Math.max(10, cachedBeatVol)) / 100f);
                        if (cachedHsvColor != useColor) {
                            cachedHsv = rgbToHsv(useColor);
                            cachedHsvColor = useColor;
                        }
                        float baseHue = cachedHsv[0];
                        float baseSat = Math.max(0.75f, cachedHsv[1]);
                        if (liveFft) {
                            float low = beatLow;
                            float mid = beatMid;
                            float high = beatHigh;
                            float energy = Math.min(1.0f, beatLevel * 1.15f);
                            for (int i = 0; i < 15; i++) {
                                float phase = (float) Math.abs(Math.sin((frame * 0.25) + (i * Math.PI / 7.5)));
                                float band = (i % 3 == 0) ? low : ((i % 3 == 1) ? mid : high);
                                float ledLvl = Math.min(1.0f, Math.max(0.12f,
                                        (band * 0.72f + energy * 0.28f) * (0.65f + 0.35f * phase) * volBoost));
                                int hue;
                                if ("spectrum".equals(name)) {
                                    hue = ((int) (i * 24 + frame * 10 + energy * 90f)) % 360;
                                } else {
                                    // 围绕用户选定色相随低频/节拍轻微漂移，视觉层次鲜明
                                    hue = ((int) (baseHue + (i - 7) * 4 + low * 45f + frame * 3) + 360) % 360;
                                }
                                int rgb = hsv(hue, "spectrum".equals(name) ? 245 : (int) (baseSat * 255),
                                        (int) Math.round(ledLvl * 255f));
                                setLedMaskColor(1L << i, scaledColor(rgb, useBri), quiet);
                            }
                        } else {
                            // 兜底动态 15 珠律动波（双拍心跳 + 环形追光）
                            double t = frame * 0.34;
                            double beat = Math.pow(Math.max(0.0, Math.sin(t)), 2.0) * 0.75
                                    + Math.pow(Math.max(0.0, Math.sin(t * 2.0 + 0.6)), 4.0) * 0.45;
                            double env = Math.min(1.0, 0.18 + beat * 0.82) * volBoost;
                            int crest = frame % 15;
                            for (int i = 0; i < 15; i++) {
                                int d = Math.min((i - crest + 15) % 15, (crest - i + 15) % 15);
                                double spot = Math.max(0.0, 1.0 - d / 5.0);
                                float ledLvl = (float) Math.min(1.0, Math.max(0.10, env * (0.38 + 0.62 * spot)));
                                int hue = "spectrum".equals(name)
                                        ? (frame * 14 + i * 24) % 360
                                        : ((int) (baseHue + (spot * 36.0) + (frame * 4) - 18.0) + 360) % 360;
                                int rgb = hsv(hue, "spectrum".equals(name) ? 245 : (int) (baseSat * 255),
                                        (int) Math.round(ledLvl * 255f));
                                setLedMaskColor(1L << i, scaledColor(rgb, useBri), quiet);
                            }
                        }
                        return;
                    } else {
                        rawRgb = useColor;
                    }
                    setLedMaskColor(MASK_ALL, scaledColor(rawRgb, useBri), quiet);
                } catch (Throwable t) {
                    L.w("灯光动画异常: " + t.getMessage());
                }
            }
        }, 0, period, TimeUnit.MILLISECONDS);
        L.i("灯光效果启动: " + name + " period=" + period + "ms demo=" + demoActive);
    }

    private static void stopAnimation() {
        running.set(false);
        animGen.incrementAndGet();   // 让已排队的帧作废
        stopBeatVisualizer();
        if (animFuture != null) {
            try { animFuture.cancel(false); } catch (Throwable ignore) { }
            animFuture = null;
        }
    }

    /** RGB → HSV (h: 0..360, s: 0..1, v: 0..1) */
    private static float[] rgbToHsv(int rgb) {
        float r = ((rgb >> 16) & 0xFF) / 255f;
        float g = ((rgb >> 8) & 0xFF) / 255f;
        float b = (rgb & 0xFF) / 255f;
        float max = Math.max(r, Math.max(g, b));
        float min = Math.min(r, Math.min(g, b));
        float d = max - min;
        float h = 0f;
        if (d > 1e-5f) {
            if (max == r) h = 60f * (((g - b) / d) % 6f);
            else if (max == g) h = 60f * (((b - r) / d) + 2f);
            else h = 60f * (((r - g) / d) + 4f);
            if (h < 0f) h += 360f;
        }
        float s = max <= 1e-5f ? 0f : (d / max);
        return new float[]{h, s, max};
    }

    /** HSV → RGB（HV 都 0-360/0-255） */
    private static int hsv(int h, int s, int v) {
        float hh = (h % 360) / 60f;
        int i = (int) Math.floor(hh);
        float f = hh - i;
        int p = v * (255 - s) / 255;
        int q = (int) (v * (255 - s * f) / 255);
        int t = (int) (v * (255 - s * (1 - f)) / 255);
        int r, g, b;
        switch (i % 6) {
            case 0: r = v; g = t; b = p; break;
            case 1: r = q; g = v; b = p; break;
            case 2: r = p; g = v; b = t; break;
            case 3: r = p; g = q; b = v; break;
            case 4: r = t; g = p; b = v; break;
            default: r = v; g = p; b = q; break;
        }
        return (r << 16) | (g << 8) | b;
    }

    private static int parseColor(String hex) {
        if (hex == null) return -1;
        String s = hex.trim();
        if (s.startsWith("#")) s = s.substring(1);
        if (s.length() != 6) return -1;
        try {
            return (int) Long.parseLong(s, 16);
        } catch (Throwable t) {
            return -1;
        }
    }

    // ---------------- 状态快照 & op 注册 ----------------

    public static JSONObject stateSnapshot() {
        boolean playing = probePlayback();
        playbackActive = playing;
        JSONObject d = J.obj();
        J.put(d, "effect", effect);
        J.put(d, "powered", powered);
        J.put(d, "musicOnly", musicOnly);
        J.put(d, "musicPlaying", playing);
        J.put(d, "lit", shouldEmitHardwareLight());
        J.put(d, "effectiveMode", effectiveMode());
        J.put(d, "demo", Boolean.valueOf(demoActive));
        J.put(d, "color", String.format("#%06X", color & 0xFFFFFF));
        J.put(d, "brightness", brightness);
        J.put(d, "speed", speed);
        J.put(d, "scale", scaleMode);
        J.put(d, "night", nightStateJson());
        J.put(d, "ledDirect", hasLed());
        J.put(d, "bus", BusAgent.available());
        return d;
    }

    public static JSONObject nightStateJson() {
        JSONObject n = J.obj();
        J.put(n, "enabled", Boolean.valueOf(nightEnabled));
        J.put(n, "part", nightPart);
        J.put(n, "color", String.format("#%06X", nightColor & 0xFFFFFF));
        J.put(n, "brightness", Integer.valueOf(nightBrightness));
        return n;
    }

    private static void applyNightHardware() {
        applyNightHardware(false);
    }

    private static void applyNightHardware(boolean quiet) {
        if (!hasLed()) return;
        int scaled = scaledColor(nightColor, nightBrightness);
        boolean wantTop = "both".equals(nightPart) || "top".equals(nightPart);
        boolean wantBot = "both".equals(nightPart) || "bottom".equals(nightPart);
        setLedMaskColor(MASK_TOP, wantTop ? scaled : 0, quiet);
        setLedMaskColor(MASK_ALL, wantBot ? scaled : 0, quiet);
    }

    public static synchronized JSONObject applyNightConfig(Boolean on, String part, String colorHex, Integer bri) {
        cancelDemo();
        cancelNightAssert();
        boolean wasEnabled = nightEnabled;
        if (part != null && part.trim().length() > 0) {
            String np = part.trim().toLowerCase();
            if ("top".equals(np)) nightPart = "top";
            else if ("bottom".equals(np) || "amb".equals(np)) nightPart = "bottom";
            else nightPart = "both";
            persistKey("light.night.part", nightPart);
        }
        if (colorHex != null && colorHex.trim().length() > 0) {
            int nc = parseColor(colorHex);
            if (nc >= 0) {
                nightColor = nc;
                persistKey("light.night.color", String.format("#%06X", nightColor & 0xFFFFFF));
            }
        }
        if (bri != null) {
            nightBrightness = Math.max(0, Math.min(100, bri.intValue()));
            persistKey("light.night.brightness", Integer.valueOf(nightBrightness));
        }
        if (on != null) {
            nightEnabled = on.booleanValue();
            persistKey("light.night.enabled", Boolean.valueOf(nightEnabled));
        }
        if (nightEnabled) {
            // ★ 先同步给 device 侧并让其关闭顶部唤醒灯与 LIGHT_ID_LOADING(203)
            try {
                ConfigAgent.syncToDeviceNow();
            } catch (Throwable ignore) { }
            playbackActive = probePlayback();
            if (isMusicAmbientActive()) {
                // 当前正播放音乐且氛围灯开启：保持氛围灯运行，待音乐停止后自动切回夜灯
                ensureWatcherIfNeeded();
                L.i("夜灯已启用，当前正在播放音乐，氛围灯优先；音乐停止后将自动切回夜灯");
            } else {
                if (!wasEnabled && hasLed()) {
                    try { Thread.sleep(80L); } catch (InterruptedException ignore) { }
                }
                stopAnimation();
                BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 0, null);
                applyNightHardware();
                scheduleNightAssert();
                ensureWatcherIfNeeded();
            }
        } else {
            if (hasLed()) {
                BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 0, null);
                setLedMaskColor(MASK_TOP, 0);
            }
            syncHardwareState(false);
            try {
                ConfigAgent.syncToDeviceNow();
            } catch (Throwable ignore) { }
        }
        return stateSnapshot();
    }

    public static void install(OpRouter r) {
        r.register("light.power", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                boolean on = args.optBoolean("on", true);
                if (!on && args.optBoolean("clearNight", false) && nightEnabled) {
                    applyNightConfig(Boolean.FALSE, null, null, null);
                }
                if (power(on)) return J.ok("", stateSnapshot());
                return J.err("", "E_BUS_UNAVAILABLE", "总线不可用");
            }
        });

        r.register("light.musicOnly", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                boolean only = args.has("on")
                        ? args.optBoolean("on", true)
                        : args.optBoolean("value", true);
                setMusicOnly(only);
                return J.ok("", stateSnapshot());
            }
        });

        r.register("light.brightness", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int v = args.optInt("value", args.optInt("brightness", -1));
                if (v < 0) return J.err("", "E_BAD_ARG", "缺少 value");
                return brightness(v) ? J.ok("", stateSnapshot()) : J.err("", "E_BUS_UNAVAILABLE");
            }
        });

        r.register("light.speed", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int v = args.optInt("value", args.optInt("speed", -1));
                if (v < 0) return J.err("", "E_BAD_ARG", "缺少 value");
                return speed(v) ? J.ok("", stateSnapshot()) : J.err("", "E_BUS_UNAVAILABLE");
            }
        });

        r.register("light.scale", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return scale(args.optInt("value", 0)) ? J.ok("") : J.err("", "E_BUS_UNAVAILABLE");
            }
        });

        r.register("light.effect", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String e = args.optString("effect", "off");
                String c = args.optString("color", null);
                int demoMs = args.optInt("demoMs", 0);
                boolean ok = demoMs > 0 ? demo(e, c, demoMs) : applyEffect(e, c);
                JSONObject d = stateSnapshot();
                J.put(d, "effect", demoMs > 0 ? demoEffect : e);
                J.put(d, "colorInt", demoMs > 0 ? demoColor : color);
                if (demoMs > 0) J.put(d, "durationMs", Math.max(1000, Math.min(30000, demoMs)));
                if (ok) return J.ok("", d);
                // 关键：不静默成功
                return J.err("", "E_NO_VISUALIZER",
                        "该效果需要直接驱动 LED，当前底包无 LedLight 入口");
            }
        });

        r.register("light.demo", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int dur = args.optInt("durationMs", 10000);
                if (args.optBoolean("renew", false) && demoActive) {
                    renewDemo(dur);
                    JSONObject d = stateSnapshot();
                    J.put(d, "demoEffect", demoEffect);
                    J.put(d, "durationMs", Math.max(1000, Math.min(30000, dur <= 0 ? 10000 : dur)));
                    J.put(d, "renewed", Boolean.TRUE);
                    return J.ok("", d);
                }
                String e = args.optString("effect", "rainbow");
                String c = args.optString("color", null);
                boolean ok = demo(e, c, dur);
                JSONObject d = stateSnapshot();
                J.put(d, "demoEffect", demoEffect);
                J.put(d, "durationMs", Math.max(1000, Math.min(30000, dur <= 0 ? 10000 : dur)));
                if (ok) return J.ok("", d);
                return J.err("", "E_NO_VISUALIZER",
                        "该效果需要直接驱动 LED，当前底包无 LedLight 入口");
            }
        });

        r.register("light.state", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return J.ok("", stateSnapshot());
            }
        });

        r.register("light.night.state", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return J.ok("", nightStateJson());
            }
        });

        r.register("light.night.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                Boolean on = args.has("on") ? Boolean.valueOf(args.optBoolean("on", false))
                        : (args.has("enabled") ? Boolean.valueOf(args.optBoolean("enabled", false)) : null);
                String part = args.has("part") ? args.optString("part", "both") : null;
                String col = args.has("color") ? args.optString("color", "") : null;
                Integer bri = args.has("brightness") ? Integer.valueOf(args.optInt("brightness", 30)) : null;
                if (on == null && part == null && col == null && bri == null) {
                    on = Boolean.valueOf(!nightEnabled);
                }
                JSONObject st = applyNightConfig(on, part, col, bri);
                return J.ok("", st);
            }
        });

        // 诊断：列出 LedLight 的全部方法，用于确认"关灯"到底该调哪个
        r.register("light.diag", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                Class<?> c = Ref.cls(CLS_LED);
                J.put(d, "class", CLS_LED);
                J.put(d, "exists", c != null);
                if (c == null) return J.ok("", d);
                org.json.JSONArray methods = new org.json.JSONArray();
                java.lang.reflect.Method[] ms = c.getDeclaredMethods();
                for (int i = 0; i < ms.length; i++) {
                    String n = ms[i].getName();
                    if (n.indexOf("$") >= 0) continue;   // 跳过合成方法
                    StringBuilder sb = new StringBuilder();
                    sb.append(java.lang.reflect.Modifier.isStatic(ms[i].getModifiers()) ? "static " : "")
                      .append(ms[i].getReturnType().getSimpleName())
                      .append(" ").append(n).append("(");
                    Class<?>[] ps = ms[i].getParameterTypes();
                    for (int k = 0; k < ps.length; k++) {
                        if (k > 0) sb.append(", ");
                        sb.append(ps[k].getSimpleName());
                    }
                    sb.append(")");
                    methods.put(sb.toString());
                }
                J.put(d, "methods", methods);
                J.put(d, "current", "powered=" + powered + " effect=" + effect
                        + " brightness=" + brightness);
                return J.ok("", d);
            }
        });
    }
}
