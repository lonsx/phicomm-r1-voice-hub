package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.ref.Ref;
import org.json.JSONObject;

import java.util.Map;

/**
 * MiPlay 妙播 —— 服务端实现。
 *
 * ── 背景：原厂底包根本没有 MiPlay ───────────────────────────
 * 原厂 EchoService 的 EasyPlayer 里只有一个**空字段** mMiPlayPlayer，
 * 而 MiPlayPlayer / ExternalSession / SessionCallbackGuard 这三个类
 * 在原厂 classes.dex 里连 class_def 都不存在（只出现在字符串池）。
 * 所以 cast.state 实测 miplay=false，开关必然失败。
 *
 * 小飞在自己的包里把 MiPlay 完整实现了一遍，已由
 * tools/make_front_dex.py 的 merge_from 整包搬进来：
 *     com.xiaofei.miplay.**                          232 个类
 *     ...player.model.MiPlayPlayer / ExternalSession / SessionCallbackGuard
 *
 * ── 入口是 MiPlayHost，且**全部是静态方法** ─────────────────
 * 反编译实证的两条弯路，都在这里记下来避免再走：
 *   ① MiPlayPlayer.startServer() 只有三行，调的是
 *      EchoService.setMiPlayEnabled(true)，而底包 EchoService 没这个方法
 *      （是小飞加的）→ 走 MiPlayPlayer 永远失败。
 *   ② MiPlayHost 没有无参构造（<init>(Context, EasyPlayer)），
 *      但它所有对外方法都是 **static**，根本不需要实例。
 *
 * 真实静态签名（逐个反编译核对过）：
 *    init(Context, EasyPlayer)
 *    isRunning() / isMiPlayRunning() / getMiPlayState()
 *    setMiPlayEnabled(boolean)
 *    setMiPlayChannel(int)                 0 立体声 / 1 仅左 / 2 仅右
 *    setMiPlaySyncDelayConfirmed(int)      ±500 ms，返回回读值
 *    setMiPlayTuning(int, Integer)         队列水位
 *    setMiPlayGroup(int, String)           组队
 *    discoverLanDevices()                  局域网发现
 *    getMiPlayDiag() / getMiPlayChannel() …
 *
 * ── 服务端驻留在哪：:NetPlayer 进程的原厂 NetPlayerService ──────
 * MiPlayHost 是 bindService(new Intent(ctx, NetPlayerService.class)
 * + action "com.phicomm.speaker.player.MiPlay.BIND") 去取 Binder 的，
 * 而原厂 NetPlayerService.onBind 只有一条 return mPlayer.getBinder()，
 * 所以 Host 永远连不上 → getMiPlayDiag() 的 runtime_connected 恒为 false。
 *
 * 解法与小飞 EchoService_1.8.87 完全一致：给原厂 NetPlayerService 打补丁
 *   onCreate(): new MiPlayRuntime(this).start();
 *   onBind(  ): action == MiPlay.BIND ? mMiPlayRuntime.getBinder() : 原厂逻辑
 * 补丁源 = tools/patch/NetPlayerService.smali，由 tools/make_front_dex.py
 * 汇编后替换原厂同名类（ClassReplacer）。
 *
 * ★ 曾经走过一条弯路（记下来别重犯）：
 *   在 Hub 进程内自己 new MiPlayRuntime 再把 Binder 反射塞进 MiPlayHost。
 *   那是错的 —— Hub 与 :NetPlayer 是两个进程，Hub 自造的 Runtime 只属于
 *   Hub 自己，跨进程的播放端根本用不上，只会在诊断里造出「已连接」的假象。
 */
public final class MiPlay {

    public static final String CLS_HOST = "com.xiaofei.miplay.bootstrap.MiPlayHost";
    /** MiPlay 服务端主体（驻留在 :NetPlayer 进程的 NetPlayerService 里） */
    public static final String CLS_RUNTIME = "com.xiaofei.miplay.bootstrap.MiPlayRuntime";
    /** Host 绑定时用的 action，必须与 tools/patch/NetPlayerService.smali 里一致 */
    public static final String ACTION_BIND = "com.phicomm.speaker.player.MiPlay.BIND";

    private static volatile boolean inited = false;
    private static String lastErr = "";

    private MiPlay() { }

    public static String lastError() { return lastErr; }

    private static Class<?> hostCls() {
        Class<?> c = Ref.cls(CLS_HOST);
        if (c == null) lastErr = "MiPlayHost 类不存在（外部模块未并入 dex？）";
        return c;
    }

    /**
     * MiPlayHost 与服务端的连通状态。
     *
     * ★ 判据要小心（踩过）：`getMiPlayDiag()` 有两条返回路径 ——
     *   · 服务端连通 → 返回完整诊断（release_build、channel、sync_delay_* …），
     *     **不含** runtime_connected 字段
     *   · 服务端不通 → 返回降级诊断，**只有** release_build / debug_enabled /
     *     runtime_connected / miplay_open / miplay_state / playback_active 六个
     * 所以「有 runtime_connected 字段」本身就意味着没连通；
     * 直接读该字段会得到 null → false，把「已连通」误判成「未连通」。
     * 正确判据：出现了连通态才有的字段（如 channel）即为已连通。
     */
    public static boolean connected() {
        Class<?> c = hostCls();
        if (c == null) return false;
        Object r = Ref.callStatic(c, "getMiPlayDiag");
        if (!(r instanceof java.util.Map)) return false;
        java.util.Map<?, ?> m = (java.util.Map<?, ?>) r;
        if (m.containsKey("runtime_connected")) {
            // 降级诊断：连通标记显式为 true 才算连通
            return Boolean.TRUE.equals(m.get("runtime_connected"));
        }
        // 完整诊断：有 channel 等实时字段 → 服务端确实在应答
        return m.containsKey("channel") || m.containsKey("queue_target_ms");
    }

    /** 初始化（幂等）。init(Context, EasyPlayer)，传 EasyPlayer 实例作为宿主。 */
    public static synchronized boolean ensureInit() {
        Class<?> c = hostCls();
        if (c == null) return false;
        if (inited) {
            Object r = Ref.callStatic(c, "isRunning");
            if (Boolean.TRUE.equals(r)) return true;
        }
        Object easy = PCtl.easyPlayer();
        if (easy == null) {
            lastErr = "EasyPlayer 单例为空，无法初始化 MiPlay";
            return false;
        }
        Ref.clearError();
        Ref.callStatic(c, "init", (android.content.Context) com.r1.hub.Hub.ctx(), easy);
        String e = Ref.lastError();
        if (!e.isEmpty()) {
            lastErr = "MiPlayHost.init 调用失败：" + e;
            return false;
        }
        /* init 内部会 bindService(ctx, NetPlayerService, action=MiPlay.BIND)。
         * 绑定是异步的、且失败会自动重试（Host 里 3 秒一次），
         * 所以这里不等待、也不自造 runtime —— 只要原厂 NetPlayerService
         * 的补丁在（tools/patch/NetPlayerService.smali），回调一定会来。 */
        inited = true;
        lastErr = "";
        L.i("MiPlayHost.init 完成（已在后台绑定 :NetPlayer 的 MiPlay 服务端）");
        return true;
    }

    /**
     * Host 内部状态快照（排查用）。
     *
     * 为什么需要它：`setMiPlayEnabled` 返回 void，成功后也没有回执。
     * 开关不生效时无法从外部区分三种情况：
     *   ① MiPlayHost.init 没成功（sInstance 为 null，command() 直接在开头 return）
     *   ② 命令进了 mPending 队列但连接始终没建立（mRuntime 为 null）
     *   ③ 命令发出去了但服务端 setEnabled 失败
     * 这三者的表现完全一样（diag 里 miplay_open 一直是 false），
     * 所以直接把字段读出来看，比反复构建试错快得多。
     */
    public static JSONObject hostState() {
        JSONObject d = J.obj();
        Class<?> c = hostCls();
        if (c == null) {
            J.put(d, "note", lastErr);
            return d;
        }
        Object inst = Ref.getStatic(c, "sInstance");
        J.put(d, "sInstance", Boolean.valueOf(inst != null));
        if (inst == null) {
            J.put(d, "note", "Host 单例未创建 —— init 未成功，command() 会直接返回");
            return d;
        }
        Object rt = Ref.get(inst, "mRuntime");
        J.put(d, "mRuntime", Boolean.valueOf(rt != null));
        J.put(d, "mConnected", Boolean.valueOf(Boolean.TRUE.equals(Ref.get(inst, "mConnected"))));
        J.put(d, "mBound", Boolean.valueOf(Boolean.TRUE.equals(Ref.get(inst, "mBound"))));
        J.put(d, "mDestroyed", Boolean.valueOf(Boolean.TRUE.equals(Ref.get(inst, "mDestroyed"))));
        Object des = Ref.get(inst, "mDesiredEnabled");
        J.put(d, "mDesiredEnabled", des == null ? "null" : String.valueOf(des));
        Object pend = Ref.get(inst, "mPending");
        int n = -1;
        if (pend instanceof java.util.Map) n = ((java.util.Map<?, ?>) pend).size();
        J.put(d, "mPending", Integer.valueOf(n));
        return d;
    }

    public static boolean setOpen(boolean on) {
        if (!ensureInit()) return false;
        Class<?> c = hostCls();
        Ref.clearError();
        Ref.callStatic(c, "setMiPlayEnabled", Boolean.valueOf(on));
        String e = Ref.lastError();
        if (!e.isEmpty()) {
            lastErr = "setMiPlayEnabled 调用失败：" + e;
            return false;
        }
        lastErr = "";
        L.i("MiPlay 服务 → " + (on ? "开启" : "关闭"));
        return true;
    }

    /** 声道：0 立体声 / 1 仅左 / 2 仅右 */
    public static boolean setChannel(int mode) {
        if (!ensureInit()) return false;
        Class<?> c = hostCls();
        Ref.clearError();
        Ref.callStatic(c, "setMiPlayChannel", Integer.valueOf(mode));
        String e = Ref.lastError();
        if (!e.isEmpty()) {
            lastErr = "setMiPlayChannel 调用失败：" + e;
            return false;
        }
        lastErr = "";
        return true;
    }

    /** 同步补偿（毫秒，-500..500）。用 Confirmed 版本，它返回服务端回读值。 */
    public static JSONObject setSyncDelay(int ms) {
        JSONObject d = J.obj();
        J.put(d, "requested", Integer.valueOf(ms));
        if (!ensureInit()) {
            J.put(d, "ok", false);
            J.put(d, "note", lastErr);
            return d;
        }
        Class<?> c = hostCls();
        Ref.clearError();
        Object r = Ref.callStatic(c, "setMiPlaySyncDelayConfirmed", Integer.valueOf(ms));
        String e = Ref.lastError();
        if (!e.isEmpty()) {
            J.put(d, "ok", false);
            J.put(d, "note", "setMiPlaySyncDelayConfirmed 不可用：" + e);
            return d;
        }
        lastErr = "";
        J.put(d, "ok", Boolean.TRUE);
        J.put(d, "confirmed", r == null ? null : String.valueOf(r));
        return d;
    }

    public static JSONObject discover() {
        JSONObject d = J.obj();
        if (!ensureInit()) {
            J.put(d, "ok", Boolean.FALSE);
            J.put(d, "note", lastErr);
            return d;
        }
        Object r = Ref.callStatic(hostCls(), "discoverLanDevices");
        J.put(d, "ok", Boolean.valueOf(r != null));
        J.put(d, "devices", r instanceof Map ? new JSONObject((Map<?, ?>) r).toString()
                : (r == null ? "" : String.valueOf(r)));
        return d;
    }

    /** 状态快照 */
    public static JSONObject state() {
        JSONObject d = J.obj();
        Class<?> c = hostCls();
        if (c == null) {
            J.put(d, "instantiated", Boolean.FALSE);
            J.put(d, "active", Boolean.FALSE);
            J.put(d, "note", lastErr);
            return d;
        }
        Object running = Ref.callStatic(c, "isRunning");
        Object enabled = Ref.callStatic(c, "isMiPlayRunning");
        Object st = Ref.callStatic(c, "getMiPlayState");
        Object ch = Ref.callStatic(c, "getMiPlayChannel");
        J.put(d, "instantiated", Boolean.TRUE);
        J.put(d, "running", Boolean.valueOf(Boolean.TRUE.equals(running)));
        J.put(d, "enabled", Boolean.valueOf(Boolean.TRUE.equals(enabled)));
        J.put(d, "active", Boolean.valueOf(Boolean.TRUE.equals(enabled)));
        J.put(d, "state", st == null ? null : String.valueOf(st));
        J.put(d, "channel", ch == null ? null : String.valueOf(ch));
        return d;
    }

    /** MiPlay 是否正在串流投屏中（state != 0 或 playbackActive == true） */
    public static boolean isCastActive() {
        if (!inited) return false;
        Class<?> c = hostCls();
        if (c == null) return false;
        Object act = Ref.callStatic(c, "getMiPlayPlaybackActive");
        if (Boolean.TRUE.equals(act)) return true;
        Object st = Ref.callStatic(c, "getMiPlayState");
        return st instanceof Number && ((Number) st).intValue() != 0;
    }

    /** 若 MiPlay 正在串流，先断开其投屏会话，避免与本地点歌双流混播 */
    public static void disconnectActiveCast() {
        if (!isCastActive()) return;
        Class<?> c = hostCls();
        if (c == null) return;
        Ref.callStatic(c, "disconnectCast", Long.valueOf(1500L));
        LightAgent.syncPlaybackAsync();
    }

    /** 诊断详情（小飞中控面板用的同一个 getMiPlayDiag） */
    public static JSONObject diag() {
        JSONObject d = J.obj();
        if (!ensureInit()) {
            J.put(d, "ok", Boolean.FALSE);
            J.put(d, "note", lastErr);
            return d;
        }
        Object r = Ref.callStatic(hostCls(), "getMiPlayDiag");
        J.put(d, "ok", Boolean.valueOf(r != null));
        if (r instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) r;
            /* 把关键字段抬到顶层，前端不必再解析嵌套 JSON。
             * connected 统一走 connected() 的判据 —— 见那个方法的注释：
             * 降级诊断与完整诊断字段不同，不能只看 runtime_connected。 */
            J.put(d, "connected", Boolean.valueOf(connected()));
            J.put(d, "open", Boolean.valueOf(Boolean.TRUE.equals(m.get("miplay_open"))));
            Object stt = m.get("miplay_state");
            J.put(d, "state", stt == null ? null : String.valueOf(stt));
            J.put(d, "diag", new JSONObject(m).toString());
        } else {
            J.put(d, "connected", Boolean.FALSE);
            J.put(d, "diag", r == null ? "" : String.valueOf(r));
        }
        return d;
    }
}
