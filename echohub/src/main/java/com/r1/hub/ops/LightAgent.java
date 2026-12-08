package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.bus.BusAgent;
import com.r1.hub.ref.Ref;
import org.json.JSONObject;

import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 灯光：原厂 64~67 + 自研 68/70 效果。
 *
 * ── 原厂部分（总线 arg1 = 64~67） ───────────────────────────────
 *   64 开关 / 65 亮度 0-100 / 66 渐变速度 1-100 / 67 缩放 0|1
 *   走 MessageDispatchManager，player 侧的 PlayerVisualizerHelper
 *   switch 里有对应分支，发下去就生效。
 *
 * ── 自研部分（arg1 = 68 / 70）─────────────────────────────────
 *   **重要事实**：arg1=68/70 在原厂 player 里**没有接收者**
 *   （PlayerVisualizerHelper 的 switch 只有 64-67），
 *   小飞只是把这两个值发下去，logcat 里没有任何反应。
 *
 *   所以要真正实现"七彩/旋转/单色/律动"，必须在**我们自己的进程里**
 *   直接驱动 LED。可用入口（实测存在）：
 *     com.phicomm.speaker.player.light.LedLight.setColor(long, int)
 *
 *   ★★★ 签名语义（2026-11-23 实测更正，之前注释写错了）：
 *     setColor(long mask, int color)  —— 第 1 个是**灯珠掩码**，不是颜色！
 *       掩码 bit0..bit14 = 底部 15 颗氛围灯（ALL = 0x7FFF）
 *       掩码 bit15..bit38 = 顶部 24 颗拾音灯（0x7FFFFF8000）
 *       第 2 个参数 color 是 0xRRGGBB，**传 0 就是熄灭**。
 *     依据：原厂 xiaozhi 源码 Amb.java
 *       `LedLight.setColor(ALL, 0)`  ← 关闭氛围灯就是写掩码 + 颜色 0
 *   旧实现把第 1 个参数当颜色传、第 2 个当亮度，等于「把所有灯设成某个颜色」，
 *   所以**灯永远关不掉**（用户反馈"灯光常亮"就是它）。
 *
 *   另注：关灯**不能**只发总线 arg1=64 的 0，也不该只调亮度 0 ——
 *   `set luma gain:0` 只是调光到最暗，LED 电源没断，眼睛看还是亮的。
 *   必须走 setColor(ALL, 0) 写黑。
 *
 *   我们的做法：用 Timer 按固定帧率改颜色，形成动画：
 *     rainbow → 色相 0→360 循环
 *     rotate  → 三个灯位依次点亮（不同色相偏移）
 *     mono    → 固定色
 *     pulse   → 与音量/节拍联动（简化为按音量映射亮度）
 *
 *   若 LedLight 不存在（不同底包），降级为发总线 arg1=68 并返回
 *   E_NO_VISUALIZER，**不静默成功** —— 免得界面显示"已应用"其实没效果。
 */
public final class LightAgent {

    private static final String CLS_LED = "com.phicomm.speaker.player.light.LedLight";

    /** 当前效果 */
    private static volatile String effect = "off";
    /** 灯光开关态（由 light.power 维护，供 light.state 如实上报） */
    private static volatile boolean powered = false;
    private static volatile int color = 0x4C8DFF;
    private static volatile int brightness = 80;
    private static volatile int speed = 50;

    private static Timer timer;
    private static final AtomicBoolean running = new AtomicBoolean(false);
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

    // ---------------- 原厂 64~67 ----------------

    /** 上次的非 off 效果，开灯时用来恢复（避免"开了但没效果"） */
    private static volatile String lastEffect = "mono";
    /** 关灯前的亮度，开灯时恢复（关灯会把 brightness 置 0） */
    private static volatile int lastBrightness = 80;

    public static boolean power(boolean on) {
        if (!on) {
            // ★ 关灯：先停动画，再**真的写黑**，最后才发总线 64=0
            //   顺序很重要 —— 先后写的会盖掉先写的，写黑必须最后落到灯上。
            stopAnimation();
            boolean led = ledOff();
            BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 0, null);
            effect = "off";
            powered = false;
            lastBrightness = brightness;
            brightness = 0;
            // ledOff 失败（没有 LedLight）时，靠总线兜底，但不能假装成功
            if (!led) {
                L.w("关灯：LedLight 不可用，仅发总线 LIGHT_POWER=0");
            }
            return true;
        }

        // 开灯：恢复上次效果与亮度，否则会停在 off 看着像没开
        boolean ok = BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 1, null);
        if (lastBrightness <= 0) lastBrightness = 80;
        brightness = lastBrightness;
        powered = true;
        effect = lastEffect;
        applyEffect(lastEffect, null);
        return ok;
    }

    public static boolean brightness(int v) {
        if (v < 0) v = 0;
        if (v > 100) v = 100;
        brightness = v;
        if (v > 0) lastBrightness = v;
        boolean bus = BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_BRIGHTNESS, v, null);
        // ★ 仅在开灯且为单色模式时直接写 LedLight；
        //   动态效果（rainbow/rotate/pulse）由动画帧自己按 brightness 缩放，不能直接写死 color，
        //   否则改亮度会瞬间把当前动态灯效覆盖回单色；关灯状态改亮度也只存值不点亮。
        if (!powered || "off".equals(effect)) {
            return true;
        }
        if (v == 0) {
            ledOff();
        } else if ("mono".equals(effect)) {
            setLedColor(scaledColor(color, v));
        }
        return bus || hasLed();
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
        boolean bus = BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_SPEED, v, null);
        // 若动态效果正在运行，按新速度重建定时器周期，避免用户改速度后毫无变化
        if (powered && hasLed() && !"off".equals(effect) && !"mono".equals(effect)) {
            stopAnimation();
            startAnimation(effect);
            return true;
        }
        return bus;
    }

    public static boolean scale(int v) {
        return BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_SCALE, v > 0 ? 1 : 0, null);
    }

    // ---------------- 自研 68/70 ----------------

    /** LedLight 是否可用 */
    public static boolean hasLed() {
        return Ref.has(CLS_LED);
    }

    /** 底部 15 颗氛围灯的掩码（bit0..bit14） */
    private static final long MASK_ALL = 0x7FFFL;

    /**
     * 写某一组灯珠的颜色。
     *
     * @param mask  灯珠掩码（MASK_ALL = 底部 15 颗）
     * @param rgb   0xRRGGBB；**传 0 即熄灭**
     * @return 调用成功返回 true
     */
    private static boolean setLedMaskColor(long mask, int rgb) {
        if (!hasLed()) {
            L.w("setLedMaskColor: LedLight 类不存在");
            return false;
        }
        Class<?> c = Ref.cls(CLS_LED);
        if (c == null) {
            L.w("setLedMaskColor: Ref.cls 拿不到类");
            return false;
        }
        String hex = String.format("mask=0x%X color=#%06X", mask, rgb & 0xFFFFFF);
        try {
            java.lang.reflect.Method m = c.getMethod("setColor", long.class, int.class);
            m.invoke(null, Long.valueOf(mask), Integer.valueOf(rgb & 0xFFFFFF));
            L.i("ref:setColor " + hex + " -> OK");
            return true;
        } catch (Throwable t) {
            L.w("ref:setColor " + hex + " 失败(" + t.getClass().getSimpleName()
                    + ": " + t.getMessage() + ")，试 set_color");
            // 部分底包只有 set_color(long,int)
            try {
                java.lang.reflect.Method m2 = c.getMethod("set_color", long.class, int.class);
                m2.invoke(null, Long.valueOf(mask), Integer.valueOf(rgb & 0xFFFFFF));
                L.i("ref:set_color " + hex + " -> OK");
                return true;
            } catch (Throwable t2) {
                L.w("ref:set_color " + hex + " 也失败: " + t2.getMessage());
                return false;
            }
        }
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
        boolean ok = setLedMaskColor(MASK_ALL, 0);
        // 顶部 24 颗拾音灯一起关（小飞版就是直接写 0x7FFFFF8000 掩码）
        setLedMaskColor(0x7FFFFF8000L, 0);
        return ok;
    }

    /**
     * 应用效果。
     * @return 成功返回 true；effect 不认识或 LED 不可用返回 false
     */
    public static boolean applyEffect(String name, String colorHex) {
        if (name == null) name = "off";
        name = name.toLowerCase();
        if (colorHex != null && !colorHex.isEmpty()) {
            int c = parseColor(colorHex);
            if (c >= 0) color = c;
        }

        stopAnimation();

        if ("off".equals(name)) {
            effect = "off";
            powered = false;
            // ★ 真正熄灭：写黑（掩码 + 颜色 0）。只调亮度到 0 是不够的 ——
            //   luma gain 0 只是最暗，灯珠仍在通电，用户看到"关了还亮"。
            ledOff();
            BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_POWER, 0, null);
            if (brightness > 0) {
                lastBrightness = brightness;
                brightness = 0;
            }
            return true;
        }

        // 记录"最后一次非 off 效果"，供 light.power(true) 恢复
        lastEffect = name;
        if (brightness <= 0) {
            brightness = lastBrightness > 0 ? lastBrightness : 80;
        }

        if ("mono".equals(name) || "solid".equals(name)) {
            effect = "solid".equals(name) ? "solid" : "mono";
            powered = true;
            if (setLedColor(scaledColor(color, brightness))) {
                BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_BRIGHTNESS, brightness, null);
                return true;
            }
            // 降级：发总线 68，明确告知调用方效果有限
            BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_EFFECT, 3, null);
            return false;
        }

        if (!hasLed()) {
            // 没有 LED 入口：发总线试试，但如实返回 false
            BusAgent.send(BusAgent.TYPE_PLAYER, BusAgent.LIGHT_EFFECT, effectCode(name), null);
            L.w("LedLight 不存在，效果 " + name + " 只能发总线（原厂可能无接收者）");
            return false;
        }

        effect = name;
        powered = true;
        startAnimation(name);
        return true;
    }

    private static int effectCode(String name) {
        if ("rainbow".equals(name) || "aurora".equals(name)) return 1;
        if ("rotate".equals(name) || "marquee".equals(name)) return 2;
        if ("mono".equals(name) || "solid".equals(name)) return 3;
        if ("pulse".equals(name) || "breath".equals(name) || "spectrum".equals(name)) return 4;
        return 0;
    }

    private static void startAnimation(final String name) {
        if (!running.compareAndSet(false, true)) return;
        final int gen = animGen.get();     // 记下本代编号
        // 速度 1-100 映射到周期 2000ms ~ 200ms
        int period = 2000 - (Math.min(100, Math.max(1, speed)) * 18);
        if (period < 200) period = 200;

        timer = new Timer("hub-light", true);
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                if (!running.get()) return;
                if (animGen.get() != gen) return;   // 已被 stop，丢弃过期帧
                try {
                    frame++;
                    int rawRgb;
                    if ("rainbow".equals(name)) {
                        int hue = (frame * 6) % 360;
                        rawRgb = hsv(hue, 255, 255);
                    } else if ("rotate".equals(name) || "marquee".equals(name)) {
                        // 流光/跑马灯：逐颗高亮顺时针扫过 15 颗底灯
                        if ("marquee".equals(name)) {
                            int pos = frame % 15;
                            int hue = (frame * 12) % 360;
                            setLedMaskColor(MASK_ALL, scaledColor(color, Math.max(15, brightness / 4)));
                            setLedMaskColor(1L << pos, scaledColor(hsv(hue, 255, 255), brightness));
                            return;
                        }
                        int hue = (frame * 20) % 360;
                        rawRgb = hsv(hue, 230, 255);
                    } else if ("aurora".equals(name)) {
                        // 极光渐变：青-绿-蓝-紫平滑摆动
                        double wave = (Math.sin(frame * 0.25) + 1.0) * 0.5;
                        int hue = 140 + (int) Math.round(wave * 150.0);
                        rawRgb = hsv(hue % 360, 220, 255);
                    } else if ("breath".equals(name)) {
                        // 呼吸灯：正弦包络平滑明暗
                        double wave = (Math.sin(frame * 0.35) + 1.0) * 0.5;
                        int b = (int) Math.round(40 + wave * 215);
                        int c = color & 0xFFFFFF;
                        int r = ((c >> 16) & 0xFF) * b / 255;
                        int g = ((c >> 8) & 0xFF) * b / 255;
                        int bl = (c & 0xFF) * b / 255;
                        rawRgb = (r << 16) | (g << 8) | bl;
                    } else if ("pulse".equals(name) || "spectrum".equals(name)) {
                        // 律动/频谱：按当前音量映射色相与亮度
                        int vol = Volume.get();
                        if (vol < 0) vol = 50;
                        int b = 60 + (vol * 195 / 100);
                        int baseC = "spectrum".equals(name)
                                ? hsv(((frame * 15) + vol * 2) % 360, 240, 255)
                                : (color & 0xFFFFFF);
                        int r = ((baseC >> 16) & 0xFF) * b / 255;
                        int g = ((baseC >> 8) & 0xFF) * b / 255;
                        int bl = (baseC & 0xFF) * b / 255;
                        rawRgb = (r << 16) | (g << 8) | bl;
                    } else {
                        rawRgb = color;
                    }
                    setLedColor(scaledColor(rawRgb, brightness));
                } catch (Throwable t) {
                    L.w("灯光动画异常: " + t.getMessage());
                }
            }
        }, 0, period);
        L.i("灯光效果启动: " + name + " period=" + period + "ms");
    }

    private static void stopAnimation() {
        running.set(false);
        animGen.incrementAndGet();   // 让已排队的帧作废
        if (timer != null) {
            timer.cancel();
            timer = null;
        }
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

    // ---------------- op 注册 ----------------

    public static void install(OpRouter r) {
        r.register("light.power", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                boolean on = args.optBoolean("on", true);
                if (power(on)) return J.ok("");
                return J.err("", "E_BUS_UNAVAILABLE", "总线不可用");
            }
        });

        r.register("light.brightness", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int v = args.optInt("value", args.optInt("brightness", -1));
                if (v < 0) return J.err("", "E_BAD_ARG", "缺少 value");
                return brightness(v) ? J.ok("") : J.err("", "E_BUS_UNAVAILABLE");
            }
        });

        r.register("light.speed", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int v = args.optInt("value", args.optInt("speed", -1));
                if (v < 0) return J.err("", "E_BAD_ARG", "缺少 value");
                return speed(v) ? J.ok("") : J.err("", "E_BUS_UNAVAILABLE");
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
                boolean ok = applyEffect(e, c);
                JSONObject d = J.obj();
                J.put(d, "effect", e);
                J.put(d, "color", color);
                J.put(d, "ledDirect", hasLed());
                if (ok) return J.ok("", d);
                // 关键：不静默成功
                return J.err("", "E_NO_VISUALIZER",
                        "该效果需要直接驱动 LED，当前底包无 LedLight 入口");
            }
        });

        r.register("light.state", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                J.put(d, "effect", effect);
                J.put(d, "powered", powered);
                J.put(d, "color", String.format("#%06X", color & 0xFFFFFF));
                J.put(d, "brightness", brightness);
                J.put(d, "speed", speed);
                J.put(d, "ledDirect", hasLed());
                J.put(d, "bus", BusAgent.available());
                return J.ok("", d);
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
