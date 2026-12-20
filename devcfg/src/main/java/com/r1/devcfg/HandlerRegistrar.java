package com.r1.devcfg;

import java.lang.reflect.Array;
import java.lang.reflect.Method;

/**
 * 把配置相关的语音 handler 注册进原厂 ANTPipeline。
 *
 * ── 为什么要有这一步 ────────────────────────────────────────
 * 老汪的配置能力分两半：
 *   ① 存储层  WebConfig（music_config.ini）—— 我们已经搬进来
 *   ② 消费层  Phicomm*Handler —— 必须挂进 pipeline 才会被语音指令触发
 * 只搬 ① 不挂 ② ，用户在 UI 上改了 AI / 天气 / HA / 音乐源，
 * 配置文件变了但音箱行为不变 —— 这正是之前的缺口。
 *
 * ── 为什么用反射而不是直接 new ──────────────────────────────
 * devcfg 模块编译时 classpath 里没有 unisound 的 jar。
 * 整个 devcfg 的设计原则就是「不依赖原厂类型」，
 * 这样 OTA 换了引擎包名也不影响（见 DevCfgHook 的注释）。
 * 反射的代价是慢一点，但这里只在 engine 初始化时跑一次。
 *
 * ── 注册顺序 ────────────────────────────────────────────────
 * 必须与原厂 handler 的优先级配合：
 *   · ErrorInterceptor 最先（吞掉网络异常，避免重复播报）
 *   · ChatHandler      次之（AI 对话兜底，优先级最低）
 *   · Weather / HA / MusicSearch 各自判断 NLU 意图，互不冲突
 * 这里用 addLast 追加在末尾，让原厂已有 handler 先有机会处理，
 * 我们的 handler 只接管原厂没认领的意图 —— 这是最安全的位置。
 */
final class HandlerRegistrar {

    private static volatile boolean handlersRegistered = false;

    /**
     * 要注册的 handler。顺序即 addLast 顺序。
     *
     * 刻意不含 WebServer / GatewayClient / AlarmScheduler：
     *   · WebServer 依赖新增 R$string 与 8 个内部类，且与 Hub 的 8080 功能重叠
     *   · gateway/alarm 是独立能力，与「配置能不能生效」无关
     * 先把配置消费链打通，再单独评估那两块。
     */
    private static final String[] HANDLERS = {
            "com.phicomm.speaker.device.custom.handler.PhicommErrorInterceptor",
            "com.phicomm.speaker.device.custom.handler.PhicommWeatherHandler",
            "com.phicomm.speaker.device.custom.handler.PhicommHomeAssistantHandler",
            "com.phicomm.speaker.device.custom.handler.PhicommMusicSearchHandler",
            "com.phicomm.speaker.device.custom.handler.PhicommApiTtsHandler",
            "com.phicomm.speaker.device.custom.handler.PhicommChatHandler",
            /* ── 老汪 onEngineInitDone 里另外 4 个能力（2026-11-24 补齐）──
             *
             * 这 4 个类**早就随 laowang_cfg.dex 编进包了**（BFS 闭包带进来的），
             * 之前一直没注册 —— 于是「闹钟/提醒/定时音乐/外部音源」这些能力
             * 在包里存在、语音却触发不到。本轮的改动只是把它们挂上 pipeline。
             *
             * 构造签名各不相同（已从 dex 逐个核实）：
             *   PhicommAlarmHandler         (Context)
             *   PhicommReminderHandler      (Context)
             *   PhicommMusicScheduleHandler ()
             *   PhicommExternalMusicHandler (CommonPlayer, Context)
             *     ↑ PhicommPlayer 实现了 CommonPlayer 接口（已核），直接传进去
             *
             * ★ 顺序放在最后：这 4 个都靠 NLU 意图/系统广播触发，与 AI/天气/HA
             *   不抢同一个意图；放末尾可让原厂 handler 先有机会处理。 */
            "com.phicomm.speaker.device.custom.handler.PhicommAlarmHandler",
            "com.phicomm.speaker.device.custom.handler.PhicommReminderHandler",
            "com.phicomm.speaker.device.custom.handler.PhicommMusicScheduleHandler",
            "com.phicomm.speaker.device.custom.handler.PhicommExternalMusicHandler",
    };

    /** 注册时找到/新建的那个 PhicommPlayer，供 VoiceBridge 复用 */
    private static volatile Object playerRef;
    private static volatile Object engineRef;
    private static volatile Object lightListenerRef;
    private static volatile boolean guardRegistered;

    private HandlerRegistrar() { }

    /**
     * 取 PhicommPlayer：先查注册时记下的，没有就现场找/建。
     *
     * @param createIfMissing true 时照老汪做法自建（只在没有原厂实例时）
     */
    static Object playerOf(Object engine, boolean createIfMissing) {
        Object p = playerRef;
        if (p != null) return p;
        if (engine == null) return null;
        Object pipe = pipelineOf(engine);
        p = pipe == null ? null : playerOf(pipe);
        if (p == null) p = findInstance(engine, "PhicommPlayer", 8);
        if (p == null && pipe != null) p = findInChain(pipe, "PhicommPlayer", 6);
        if (p == null && createIfMissing) p = newPlayer(engine);
        if (p != null) playerRef = p;
        return p;
    }

    /**
     * 懒解析灯效监听器（PhicommLightListener）：
     * register() 在 onEngineInitDone@head 执行时 DefaultLightsHandler 往往尚未入链，
     * 这里在首次语音交互时再从当前 engine/pipeline 捞一次并缓存。
     */
    static Object lightOf(Object ctxOrNull) {
        if (lightListenerRef != null) return lightListenerRef;
        Object l = null;
        try {
            EngineBridge b = DevCfg.engineBridge();
            if (b == null) b = DevCfg.bootBridge();
            if (b != null) l = b.lightListener();
        } catch (Throwable ignore) { }
        if (l == null) {
            Object eng = engineRef;
            if (eng == null && ctxOrNull != null) {
                try { eng = Ref.call(ctxOrNull, "engine"); } catch (Throwable ignore) { }
            }
            if (eng != null) {
                try {
                    EngineBridge tmp = new EngineBridge(null);
                    tmp.attach(eng);
                    l = tmp.lightListener();
                } catch (Throwable ignore) { }
            }
        }
        if (l != null) lightListenerRef = l;
        return l;
    }

    /**
     * @param engine 原厂 ANTEngine 实例（Object 形态，全部走反射）
     * @return 实际注册成功的 handler 数；0 表示 pipeline 拿不到（会记日志）
     */
    static int register(Object engine) {
        if (engine != null) engineRef = engine;
        Object pipeline = pipelineOf(engine);
        if (pipeline == null) {
            L.w("拿不到 ANTPipeline，handler 未注册（配置改了不起作用）");
            return 0;
        }
        Class<?> handlerType = handlerTypeOf(pipeline);
        if (handlerType == null) {
            L.w("拿不到 ANTHandler 类型，handler 未注册");
            return 0;
        }
        // 初始化语音网关与本地闹钟守护，并把 GatewayGuard 挂到 pipeline 最前面
        Object appCtx = DevCfg.appContextRef();
        VoiceGateway.initFromPrefs(appCtx);
        PlaybackWakeupSync.start(appCtx);
        AlarmBridge.init(appCtx);
        if (!guardRegistered) {
            try {
                Object light = null;
                try {
                    EngineBridge tmpBridge = new EngineBridge(null);
                    tmpBridge.attach(engine);
                    tmpBridge.settingHandler();
                    light = tmpBridge.lightListener();
                    if (light != null) lightListenerRef = light;
                } catch (Throwable ignore) { }
                GatewayGuard guard = new GatewayGuard(light);
                Object gArr = Array.newInstance(handlerType, 1);
                Array.set(gArr, 0, guard);
                try {
                    Method addFirst = pipeline.getClass().getMethod("addFirst", gArr.getClass());
                    addFirst.setAccessible(true);
                    addFirst.invoke(pipeline, gArr);
                    guardRegistered = true;
                    L.i("GatewayGuard 已挂入 pipeline 头部 (addFirst)");
                } catch (NoSuchMethodException noFirst) {
                    Method addLast = pipeline.getClass().getMethod("addLast", gArr.getClass());
                    addLast.setAccessible(true);
                    addLast.invoke(pipeline, gArr);
                    guardRegistered = true;
                    L.i("GatewayGuard 已挂入 pipeline (addLast)");
                }
            } catch (Throwable t) {
                L.w("GatewayGuard 挂接跳过: " + t.getMessage());
            }
        }
        Object player = playerOf(pipeline);
        if (player == null) {
            /* pipeline 链表上没有 player（实测），改用更宽的搜索：
             * ① engine 对象图深度 8 层
             * ② pipeline 链表每个节点的对象图（handler 常持有 player） */
            player = findInstance(engine, "PhicommPlayer", 8);
            if (player == null) {
                player = findInChain(pipeline, "PhicommPlayer", 6);
            }
            if (player != null) {
                L.i("找到 PhicommPlayer（复用原厂实例，未新建）");
            } else {
                /* ③ 都没有 → 照老汪的做法**自建**一个。
                 *
                 * ★ 2026-11-24 反汇编实证（laowang front.dex 的
                 *   ExampleANTEngineInitializer.onEngineInitDone 偏移 0x1fe~0x224）：
                 *
                 *     01fe  engine.config()
                 *     0206  sget-object ANTEngineOption.GENERAL_UDID
                 *     020a  ANTEngineConfig.getOption(...)          → udid
                 *     0216  new PhicommPlayer(ctx, udid, engine)
                 *     0224  new PhicommMusicSearchHandler(player)
                 *
                 *   即**老汪自己 new 了一个**，根本不是从外部取的。
                 *   之前文档里"自建会抢音频焦点"的顾虑因此不成立 ——
                 *   线上跑通的老汪就是这么做的。
                 *
                 * 原厂包里 GENERAL_UDID 常量存在（已核），无 NoSuchFieldError 风险。 */
                player = newPlayer(engine);
            }
        }
        /* ★ 把 player 记下来：/voice 路由的 xiaofei_Handler.init 要用同一个实例。
         * 不复用会出两个播放器抢音频焦点（老汪线上跑的就是复用）。 */
        playerRef = player;

        if (handlersRegistered) {
            return HANDLERS.length;
        }
        int ok = 0;
        for (String cn : HANDLERS) {
            try {
                Class<?> hc = Class.forName(cn);
                Object inst = newHandler(hc, player);
                if (inst == null) {
                    L.w("handler 需要 PhicommPlayer 但拿不到，跳过: " + cn);
                    continue;
                }
                // addLast 的形参是 ANTHandler[]，反射要自己造数组
                Object arr = Array.newInstance(handlerType, 1);
                Array.set(arr, 0, inst);
                Method add = pipeline.getClass().getMethod("addLast", arr.getClass());
                add.setAccessible(true);
                add.invoke(pipeline, arr);
                ok++;
                L.i("handler 已注册: " + cn.substring(cn.lastIndexOf('.') + 1));
            } catch (Throwable t) {
                /* 单个 handler 失败不能拖累其它 —— 语音主程序绝不能因为我们而挂。
                 * 常见原因：该类依赖的构造签名与当前引擎版本不符。 */
                L.w("handler 注册失败 " + cn + " : " + t);
            }
        }
        if (ok > 0) handlersRegistered = true;
        L.i("handler 注册完成 " + ok + "/" + HANDLERS.length);
        return ok;
    }

    /**
     * 造 handler 实例。
     *
     * 按「形参逐个找得到就传、找不到就跳过这个构造器」的通用策略装，
     * 而不是给每个类写死一个特例 —— 原厂构造器签名有 4 种形态：
     *   ()
     *   (PhicommPlayer)
     *   (Context)
     *   (CommonPlayer, Context)
     * 每加一个 handler 就改一次 newHandler 是不可持续的，
     * 而且 OTA 后签名一变就静默失效。这里统一按类型匹配。
     *
     * 可供给的实例只有两个：Context 与 PhicommPlayer。
     * PhicommPlayer 实现了 CommonPlayer 接口，所以形参声明成 CommonPlayer
     * 的也能接（用 isInstance 判，不做字符串比类型名 —— 那样漏掉子类型）。
     *
     * 找不到任何可用的构造器时返回 null，调用方跳过该类并记日志，
     * 绝不抛异常（语音主程序不能因为我们起不来）。
     */
    private static Object newHandler(Class<?> hc, Object player) {
        Object ctx = DevCfg.appContextRef();
        java.lang.reflect.Constructor<?>[] cs = hc.getDeclaredConstructors();
        /* 先试无参 —— 最省事，也不引入任何外部依赖 */
        for (int i = 0; i < cs.length; i++) {
            if (cs[i].getParameterTypes().length != 0) continue;
            try {
                cs[i].setAccessible(true);
                return cs[i].newInstance();
            } catch (Throwable t) {
                L.w("无参构造失败 " + hc.getSimpleName() + " : " + t);
            }
        }
        /* 再按形参逐个凑：能给的只有 ctx 与 player */
        for (int i = 0; i < cs.length; i++) {
            java.lang.reflect.Constructor<?> c = cs[i];
            Class<?>[] ps = c.getParameterTypes();
            if (ps.length == 0) continue;
            Object[] actual = new Object[ps.length];
            boolean usable = true;
            for (int k = 0; k < ps.length; k++) {
                if (ctx != null && ps[k].isInstance(ctx)) {
                    actual[k] = ctx;
                } else if (player != null && ps[k].isInstance(player)) {
                    actual[k] = player;
                } else if (player != null && isCommonPlayerLike(ps[k])) {
                    /* 形参是接口/父类型时 isInstance 已能覆盖；这一支只为
                     * 兜住「ps[k] 是 CommonPlayer 而 player 是 PhicommPlayer」
                     * 在某些 ROM 的自定义 ClassLoader 下 isInstance 失手的场景 */
                    actual[k] = player;
                } else {
                    usable = false;
                    break;
                }
            }
            if (!usable) continue;
            try {
                c.setAccessible(true);
                Object inst = c.newInstance(actual);
                L.i("构造 " + hc.getSimpleName() + "（形参 "
                        + java.util.Arrays.toString(ps) + "）");
                return inst;
            } catch (Throwable t) {
                L.w("构造失败 " + hc.getSimpleName()
                        + java.util.Arrays.toString(ps) + " : " + t);
            }
        }
        return null;
    }

    /**
     * 从 pipeline 里捞出原厂的 PhicommPlayer 实例。
     *
     * 路径：pipeline 中有一个 CustomApiManager，它构造的第三个形参就是
     * 原厂正在用的 PhicommPlayer。这样拿到的是同一个播放器，
     * 不新造、不抢音频焦点。
     *
     * ★ 实测补充：CustomApiManager 本身**不在 pipeline 里**
     *   （它只是 onEngineInitDone 里的局部变量，被 addListener 之后就没持有者了）。
     *   所以除了扫 pipeline 节点，还要从 engine 往下深挖两层：
     *   engine → (handler 里的 context / engine 字段) → CustomApiManager → PhicommPlayer。
     */
    private static Object playerOf(Object pipeline) {
        try {
            Method m = pipeline.getClass().getMethod("toArray");
            Object[] all = (Object[]) m.invoke(pipeline);
            if (all != null) {
                for (Object h : all) {
                    if (h == null) continue;
                    Object p = readField(h, "mPhicommPlayer");
                    if (p == null) p = readField(h, "phicommPlayer");
                    if (p != null) return p;
                }
            }
        } catch (NoSuchMethodException e) {
            /* ★ ANTPipeline 是**链表**（head/tail/next），没有 toArray()。
             * 原先这里直接把异常打成 warning，日志里那句
             *   「从 pipeline 取 PhicommPlayer 失败: NoSuchMethodException: toArray []」
             * 就是它 —— 属于预期行为，不是故障。改为静默走链表路径。 */
        } catch (Throwable t) {
            L.w("从 pipeline 取 PhicommPlayer 失败: " + t);
        }
        /* 链表兜底：逐节点读 mPhicommPlayer / phicommPlayer 字段 */
        Object node = readField(pipeline, "head");
        if (node == null) node = readField(pipeline, "mHead");
        java.util.IdentityHashMap<Object, Boolean> seen =
                new java.util.IdentityHashMap<Object, Boolean>();
        int n = 0;
        while (node != null && n++ < 500) {
            if (seen.put(node, Boolean.TRUE) != null) break;
            Object p = readField(node, "mPhicommPlayer");
            if (p == null) p = readField(node, "phicommPlayer");
            if (p == null) p = readField(node, "mPlayer");
            if (p != null && p.getClass().getName().endsWith("PhicommPlayer")) return p;
            Object nx = readField(node, "next");
            if (nx == null) nx = readField(node, "mNext");
            node = nx;
        }
        return null;
    }

    /**
     * 自建 PhicommPlayer —— 完全照老汪 onEngineInitDone 的做法。
     *
     * 反汇编依据（写死在这里，避免后人再怀疑"为什么要自建"）：
     *   01fe  invoke ANTEngine.config()
     *   0206  sget-object ANTEngineOption.GENERAL_UDID
     *   020a  invoke ANTEngineConfig.getOption(ANTEngineOption)  → udid
     *   0216  new-instance PhicommPlayer(ctx, udid, engine)
     *   0224  new-instance PhicommMusicSearchHandler(player)
     *
     * 原厂包里 PhicommPlayer 只有这一个构造器：
     *   (Landroid/content/Context;Ljava/lang/String;Lcom/unisound/vui/engine/ANTEngine;)V
     * 且 ANTEngineOption.GENERAL_UDID 确实存在（已核）。
     *
     * 失败一律返回 null，绝不抛出 —— 语音主程序不能因为我们起不来。
     */
    private static Object newPlayer(Object engine) {
        try {
            Class<?> pc = Class.forName("com.phicomm.speaker.device.custom.music.PhicommPlayer");
            Object ctx = contextOf(engine);
            if (ctx == null) {
                L.w("自建 PhicommPlayer 失败：拿不到 Context");
                return null;
            }
            String udid = udidOf(engine);
            for (java.lang.reflect.Constructor<?> c : pc.getDeclaredConstructors()) {
                Class<?>[] ps = c.getParameterTypes();
                if (ps.length != 3) continue;
                if (!ps[1].getName().equals("java.lang.String")) continue;
                try {
                    c.setAccessible(true);
                    Object p = c.newInstance(ctx, udid, engine);
                    L.i("已自建 PhicommPlayer（照老汪做法，udid="
                            + (udid == null ? "null" : "set") + "）");
                    return p;
                } catch (Throwable t) {
                    L.w("自建 PhicommPlayer 构造失败: " + t);
                }
            }
        } catch (Throwable t) {
            L.w("自建 PhicommPlayer 异常: " + t);
        }
        return null;
    }

    /** engine.androidContext() → Context（原厂 ANTEngine 有这个无参方法） */
    private static Object contextOf(Object engine) {
        if (engine == null) return null;
        try {
            Method m = engine.getClass().getMethod("androidContext");
            m.setAccessible(true);
            Object c = m.invoke(engine);
            if (c != null) return c;
        } catch (Throwable ignore) { }
        /* 退一步：用 devcfg 自己存的 Context */
        return DevCfg.appContextRef();
    }

    /** engine.config().getOption(ANTEngineOption.GENERAL_UDID) → String */
    private static String udidOf(Object engine) {
        try {
            Object cfg = engine.getClass().getMethod("config").invoke(engine);
            if (cfg == null) return null;
            Class<?> optCls = Class.forName("com.unisound.vui.engine.ANTEngineOption");
            Object udidOpt = optCls.getField("GENERAL_UDID").get(null);
            Object v = cfg.getClass().getMethod("getOption", optCls).invoke(cfg, udidOpt);
            return v == null ? null : String.valueOf(v);
        } catch (Throwable t) {
            L.w("取 GENERAL_UDID 失败（不致命，player 可用空串构造）: " + t);
            return null;
        }
    }

    /**
     * 从任意根对象做有限深度 BFS，找第一个类名以 suffix 结尾的实例。
     *
     * 用途：CustomApiManager / PhicommPlayer 都不在 pipeline 链表上，
     * 只存在于 engine 对象图里。深度限制 4 层足够（实测命中在 2-3 层），
     * 再深会扫到大量无关对象、拖慢启动。
     */
    static Object findInstance(Object root, String suffix, int maxDepth) {
        if (root == null) return null;
        java.util.IdentityHashMap<Object, Boolean> seen =
                new java.util.IdentityHashMap<Object, Boolean>();
        java.util.ArrayDeque<Object> q = new java.util.ArrayDeque<Object>();
        java.util.ArrayDeque<Integer> dq = new java.util.ArrayDeque<Integer>();
        q.add(root); dq.add(Integer.valueOf(0));
        seen.put(root, Boolean.TRUE);
        while (!q.isEmpty()) {
            Object cur = q.poll();
            int d = dq.poll().intValue();
            if (cur == null) continue;
            String cn = cur.getClass().getName();
            if (cn.endsWith(suffix)) return cur;
            if (d >= maxDepth) continue;
            if (cur instanceof CharSequence || cur instanceof Number
                    || cur instanceof Boolean || cur.getClass().isArray()) continue;
            Class<?> c = cur.getClass();
            while (c != null && c != Object.class) {
                java.lang.reflect.Field[] fs = c.getDeclaredFields();
                for (int i = 0; i < fs.length; i++) {
                    Class<?> ft = fs[i].getType();
                    if (ft.isPrimitive()) continue;
                    try {
                        fs[i].setAccessible(true);
                        Object v = fs[i].get(cur);
                        if (v == null || seen.put(v, Boolean.TRUE) != null) continue;
                        q.add(v); dq.add(Integer.valueOf(d + 1));
                    } catch (Throwable ignore) { }
                }
                c = c.getSuperclass();
            }
        }
        return null;
    }

    /**
     * 沿 pipeline 链表逐节点做对象图搜索。
     *
     * 为什么要这一步：PhicommPlayer 是 onEngineInitDone 里的局部变量，
     * 唯一的长期持有者是某个 handler 的字段。从 engine 出发搜不到时，
     * 从每个 handler 节点再往下搜一层就能命中。
     */
    private static Object findInChain(Object pipeline, String suffix, int depth) {
        Object node = readField(pipeline, "head");
        if (node == null) node = readField(pipeline, "mHead");
        java.util.IdentityHashMap<Object, Boolean> seen =
                new java.util.IdentityHashMap<Object, Boolean>();
        int n = 0;
        while (node != null && n++ < 500) {
            if (seen.put(node, Boolean.TRUE) != null) break;
            Object hit = findInstance(node, suffix, depth);
            if (hit != null) return hit;
            Object nx = readField(node, "next");
            if (nx == null) nx = readField(node, "mNext");
            node = nx;
        }
        return null;
    }

    /** 清除原厂音乐 handler（含 PhicommMusicHandler 子类）的 shouldResume，避免手动暂停/停止后会话结束自动续播 */
    static void clearMusicShouldResume(Object ctxOrEngine) {
        try {
            Object p = pipelineOf(ctxOrEngine);
            if (p == null && ctxOrEngine != null) {
                Object eng = Ref.call(ctxOrEngine, "engine");
                if (eng != null) p = pipelineOf(eng);
            }
            if (p == null) {
                EngineBridge eb = DevCfg.engineBridge();
                if (eb != null) p = readField(eb, "pipeline");
                if (p == null && eb != null) p = pipelineOf(readField(eb, "engine"));
            }
            if (p == null) return;
            Object node = readField(p, "head");
            if (node == null) node = readField(p, "mHead");
            java.util.IdentityHashMap<Object, Boolean> seen =
                    new java.util.IdentityHashMap<Object, Boolean>();
            int n = 0;
            while (node != null && n++ < 500) {
                if (seen.put(node, Boolean.TRUE) != null) break;
                setBooleanField(node, "shouldResume", false);
                Object h = readField(node, "handler");
                if (h == null) h = readField(node, "mHandler");
                if (h != null) setBooleanField(h, "shouldResume", false);
                Object nx = readField(node, "next");
                if (nx == null) nx = readField(node, "mNext");
                node = nx;
            }
        } catch (Throwable ignore) { }
    }

    /**
     * 形参是不是 CommonPlayer（接口）或其子类型。
     *
     * 单独抽出来是因为这里要 Class.forName —— 放在 newHandler 的
     * 实参列表里会抛未捕获的 ClassNotFoundException（编译期就报错）。
     * CommonPlayer 在 UniSound 各版本里包名稳定，但类缺失时要安全返回 false。
     */
    private static boolean isCommonPlayerLike(Class<?> p) {
        try {
            Class<?> cp = Class.forName("com.unisound.vui.handler.session.music.CommonPlayer");
            return cp.isAssignableFrom(p) || p.isAssignableFrom(cp);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 沿类层次往上找字段（含私有） */
    private static Object readField(Object target, String name) {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    /** 沿类层次往上设布尔字段（含私有） */
    private static boolean setBooleanField(Object target, String name, boolean val) {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.setBoolean(target, val);
                return true;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return false;
            }
        }
        return false;
    }

    /** engine.pipeline()；类名不硬编，按方法名找 */
    private static Object pipelineOf(Object engine) {
        if (engine == null) return null;
        for (Method m : engine.getClass().getMethods()) {
            if (!"pipeline".equals(m.getName()) || m.getParameterTypes().length != 0) continue;
            try {
                m.setAccessible(true);
                return m.invoke(engine);
            } catch (Throwable ignore) {
                /* 换下一个同名重载 */
            }
        }
        return null;
    }

    /** ANTHandler 类型：从 addLast 的形参数组组件类型反推，不写死包名 */
    private static Class<?> handlerTypeOf(Object pipeline) {
        for (Method m : pipeline.getClass().getMethods()) {
            if (!"addLast".equals(m.getName())) continue;
            Class<?>[] ps = m.getParameterTypes();
            if (ps.length == 1 && ps[0].isArray()) return ps[0].getComponentType();
        }
        return null;
    }
}
