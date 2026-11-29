package com.r1.devcfg;

import org.json.JSONObject;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 把 {@code com.xiaofei.xiaofei_Handler} 接进 18080 的 HTTP 服务。
 *
 * ── 为什么需要这一层 ────────────────────────────────────────
 * 扫码登录（增加音乐源）的全部业务逻辑在小飞的 {@code xiaofei_Handler} 里，
 * 它已经随 {@code tools/vendor/xiaofei_unisound.dex} 搬进了本包
 * （361 个类，含 23 个内部类）。但它是 device 进程内的**单例**，
 * 外面没有任何入口能调它 —— player 侧的 {@code AuthAgent.viaUnisound()}
 * 发的 {@code voice.call} 在 {@code DevCfgServer} 里必然 404
 * （路由只有 health/caps/order/api/cfg）。
 *
 * 这个类补的就是「一层反射 + 一次 init」。
 *
 * ── 初始化链（顺序不能颠倒，逆向自 smali）────────────────────
 * <pre>
 *   xiaofei_Handler.getInstance()                       ← 单例，clinit 里 instance
 *   handler.init(Context, ANTEngine, PhicommPlayer,
 *                LightListener, DeviceCenterHandler)   ← 5 个形参
 *   handler.get_qrcode(fastjson.JSONObject)             ← 返回 {image, cookies:{qrsig}}
 *   handler.qrcode_login(String, fastjson.JSONObject)   ← 轮询
 *   handler.exit_login(String)                          ← 退出
 * </pre>
 *
 * init 里实际做的事（smali 逐条核过，不是猜）：
 *   · mContext / mANTEngine / mPhicommPlayer / mLightListener / mDeviceCenterHandler
 *   · mMsgCenter = MessageDispatchManager.from(p1)
 *     然后 registerMessageReceiver(new Receiver(this), 0x10000)  ← 0x10000 是消息基址
 *   · new Voice_time_reporting(ctx, handler) → mVoice_time_reporting
 *   · 启动 4 个 Thread 内部类（心跳 / token / 上报）—— 各自带 try/catch，
 *     网络失败只会刷日志
 *   · login_state 复位为 0
 *
 * ★ 只调一次：init 里有「启动线程」的副作用，重复调用会叠出两套心跳线程。
 *   用 {@link #ready} 标志挡住，并且外部可通过 {@link #reset} 强制重建。
 *
 * ── 形参怎么凑（每个都有实证来源）──────────────────────────
 * <pre>
 *   Context         DevCfg.appContextRef()（主进程 Application）
 *   ANTEngine       EngineBridge.engine()
 *   PhicommPlayer   HandlerRegistrar 自建的那个（udid 取自 ANTEngineOption.GENERAL_UDID）
 *   LightListener   pipeline 里 DefaultLightsHandler 的内层 mLightListener
 *   DeviceCenter    DeviceCenterHandler.getDeviceCenterMgr()（public static）
 * </pre>
 * 前两个拿不到就不 init，如实返回原因；后两个拿不到时代 null 传进去
 * —— get_qrcode 全程不读这两个字段（已 grep 全文核实），而 init 内部
 * 对它们是直接赋值，不会解引用，所以 null 是安全的。
 *
 * ── 为什么全部用反射 ────────────────────────────────────────
 * devcfg 编译时 classpath 里没有 xiaofei 的类，也没有 fastjson。
 * 整个模块的设计原则就是「编译期不依赖原厂类型」，见 DevCfgHook 注释。
 */
final class VoiceBridge {

    /** 小飞主类全名（搬入清单里 confirmed 存在） */
    static final String CLS_HANDLER = "com.xiaofei.xiaofei_Handler";
    private static final String CLS_FASTJSON = "com.alibaba.fastjson.JSONObject";

    private final EngineBridge engine;
    private volatile Object handler;
    private volatile boolean ready;
    private volatile String lastError = "";
    private volatile String initTrace = "";

    VoiceBridge(EngineBridge engine) {
        this.engine = engine;
    }

    /**
     * ★ 主线程预创建（onEngine0 里调用）。
     *
     * 为什么必须在主线程：xiaofei_Handler 的构造器里 new 了 android.os.Handler，
     * 而 Handler 要求创建它的线程已经 Looper.prepare()。
     * 18080 的请求跑在 "devcfg-N" 线程上（无 Looper），
     * 直接在请求线程里 getInstance() 会抛：
     *     RuntimeException: Can't create handler inside thread
     *         that has not called Looper.prepare()
     * 真机实测就是这个（trace 里能直接看到）。
     *
     * onEngine0 钩子挂在 ExampleANTEngineInitializer.onEngineInitDone 的方法头，
     * 该方法是主线程调的，有 Looper —— 在这里把单例建好存起来，
     * 后面 HTTP 线程只读不建，问题消失。
     *
     * 失败不抛：拿不到就保持 null，HTTP 侧照常报 E_VOICE 并带 trace。
     */
    void precreate() {
        if (handler != null) return;
        Class<?> hc = Ref.cls(CLS_HANDLER);
        if (hc == null) {
            L.w("[voice] 预创建跳过：包内无 " + CLS_HANDLER);
            return;
        }
        try {
            Method g = hc.getMethod("getInstance");
            g.setAccessible(true);
            Object h = g.invoke(null);
            if (h != null) {
                handler = h;
                L.i("[voice] 主线程预创建 xiaofei_Handler 成功");
            } else {
                L.w("[voice] getInstance() 返回 null（预创建）");
            }
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            L.e("[voice] 主线程预创建失败", c);
        }
    }

    boolean ready() { return ready && handler != null; }
    String lastError() { return lastError; }
    String initTrace() { return initTrace; }
    Object handler() { return handler; }

    /** 强制作废，下次调用时重建（改 phicommPlayer 之类后需要） */
    synchronized void reset() {
        handler = null;
        ready = false;
        initTrace = "";
    }

    // ---------------------------------------------------------------- 初始化

    /**
     * 确保 handler 已 init。幂等。
     *
     * @return null 表示成功；否则是失败原因（中文，可直接回给前端）
     */
    synchronized String ensure() {
        if (ready && handler != null) return null;

        Object eng = engine.engine();
        if (eng == null) {
            lastError = "语音引擎尚未就绪";
            return lastError;
        }
        Class<?> hc = Ref.cls(CLS_HANDLER);
        if (hc == null) {
            lastError = "包内找不到 " + CLS_HANDLER + "（扫码能力未随包编入）";
            return lastError;
        }

        StringBuilder tr = new StringBuilder();

        // ① 单例：优先用 onEngine0 主线程预创建的那个（HTTP 线程建不了，见 precreate）
        Object h = handler;
        if (h != null) {
            tr.append("getInstance=预创建复用");
        } else {
        try {
            Method g = hc.getMethod("getInstance");
            g.setAccessible(true);
            h = g.invoke(null);
            tr.append("getInstance=").append(h != null ? "ok" : "null");
        } catch (Throwable t) {
            /* 拆开 cause —— NoSuchMethodError / InvocationTargetException
             * 外层信息毫无用处，必须看 cause 才知道是签名不符还是 <clinit> 炸了 */
            Throwable c = t.getCause() != null ? t.getCause() : t;
            tr.append("getInstance 异常:").append(c.getClass().getSimpleName())
              .append(":").append(c.getMessage());
            L.e("[voice] getInstance 失败", c);
        }
        }
        if (h == null) {
            try {
                Constructor<?> c = hc.getDeclaredConstructor();
                c.setAccessible(true);
                h = c.newInstance();
                tr.append(" | 改用无参构造");
            } catch (Throwable t) {
                Throwable c = t.getCause() != null ? t.getCause() : t;
                tr.append(" | 无参构造异常:").append(c.getClass().getSimpleName())
                  .append(":").append(c.getMessage());
                L.e("[voice] 无参构造失败", c);
            }
        }
        if (h == null) {
            initTrace = tr.toString();
            lastError = "拿不到 xiaofei_Handler 实例";
            return lastError;
        }

        // ② 凑 5 个形参
        Object ctx = DevCfg.appContextRef();
        Object player = HandlerRegistrar.playerOf(eng, true);
        Object light = engine.lightListener();
        Object dcm = engine.deviceCenter();
        tr.append(" | ctx=").append(ctx != null ? "ok" : "null")
          .append(" player=").append(player != null ? "ok" : "null")
          .append(" light=").append(light != null ? "ok" : "null")
          .append(" dcm=").append(dcm != null ? "ok" : "null");

        if (ctx == null || player == null) {
            initTrace = tr.toString();
            lastError = "init 前置条件不足：" + (ctx == null ? "无 Context " : "")
                    + (player == null ? "无 PhicommPlayer " : "");
            return lastError;
        }

        // ③ 找 init(Context, ANTEngine, PhicommPlayer, LightListener, DeviceCenterHandler)
        Method init = findInit(hc);
        if (init == null) {
            initTrace = tr.toString();
            lastError = "xiaofei_Handler 上没有 init(5 参) 方法（版本不符）";
            return lastError;
        }
        try {
            init.setAccessible(true);
            init.invoke(h, ctx, eng, player, light, dcm);
            handler = h;
            ready = true;
            lastError = "";
            tr.append(" | init=ok");
            initTrace = tr.toString();
            L.i("[voice] xiaofei_Handler 已就绪 —— " + initTrace);
            return null;
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            tr.append(" | init 抛 ").append(c);
            initTrace = tr.toString();
            lastError = "init 失败: " + c.getClass().getSimpleName()
                    + ": " + c.getMessage();
            L.w("[voice] " + lastError + " —— " + initTrace);
            return lastError;
        }
    }

    /** 按「第一个形参是 Context、共 5 个形参」找 init，不写死中间的类型名 */
    private static Method findInit(Class<?> hc) {
        Class<?> cur = hc;
        while (cur != null && cur != Object.class) {
            Method[] ms = cur.getDeclaredMethods();
            for (int i = 0; i < ms.length; i++) {
                if (!"init".equals(ms[i].getName())) continue;
                Class<?>[] ps = ms[i].getParameterTypes();
                if (ps.length != 5) continue;
                if (ps[0].getName().equals("android.content.Context")) return ms[i];
            }
            cur = cur.getSuperclass();
        }
        return null;
    }

    // ---------------------------------------------------------------- 业务调用

    /** 取二维码：get_qrcode(JSONObject) → {image, cookies:{qrsig}} */
    /**
     * 取二维码。
     *
     * ★ 必须异步 + 超时（2026-11-25 真机实测）：
     *   get_qrcode 内部是 OkHttp 异步请求 + 混淆控制流，
     *   直接在 18080 的请求线程里调用会把线程占死 90 秒以上
     *   （实测 curl 一直是 timeout，而进程状态是 R，说明在跑不在锁）。
     *   这样做的坏处是：一旦它真卡住，连"状态查询"都进不来。
     *
     *   现在改成：丢到一个后台线程去跑，最多等 QR_TIMEOUT_MS；
     *   超时就返回"已发出请求但还没拿到图"，让前端可以轮询/重试，
     *   而不是把整个 HTTP 线程拖死。
     */
    /**
     * get_qrcode 的等待上限。
     *
     * ★ 从 25s 提到 150s 的原因（2026-11-25 真机）：
     *   25 秒不够。它的内部有一个 Thread.sleep，混淆控制流让它
     *   走了「等待」分支，实测 150 秒内仍未返回。
     *   提到 150s 是为了拿到"最终是否会醒"这个事实 ——
     *   如果 150s 还不醒，就说明它是真的等一个永远不会来的信号，
     *   同步调用这条路彻底走不通，得换异步回调。
     */
    private static final int QR_TIMEOUT_MS = 150000;

    JSONObject getQr(int aid) {
        final Object req = newFastjsonObj();
        putFastjson(req, "type", "get_qrcode");
        Object lp = newFastjsonObj();
        putFastjson(lp, "pt_3rd_aid", Integer.valueOf(aid));
        putFastjson(req, "login_param", lp);

        final Object[] box = new Object[1];
        final String[] errBox = new String[1];
        final Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                long t0 = System.currentTimeMillis();
                L.i("[voice] get_qrcode 开始");
                try {
                    box[0] = callReturningJsonRaw("get_qrcode",
                            new Class<?>[]{ fastjsonCls() }, req);
                    L.i("[voice] get_qrcode 返回 " + (box[0] == null ? "null" : "非空"));
                } catch (Throwable e) {
                    Throwable c = e.getCause() != null ? e.getCause() : e;
                    errBox[0] = c.getClass().getSimpleName() + ": " + c.getMessage();
                    L.e("[voice] get_qrcode 抛异常", c);
                }
                L.i("[voice] get_qrcode 耗时 " + (System.currentTimeMillis() - t0) + "ms");
            }
        }, "voice-qr");
        t.setDaemon(true);
        t.start();
        try {
            t.join(QR_TIMEOUT_MS);
        } catch (InterruptedException ignore) { }

        if (t.isAlive()) {
            /* ★ 把线程栈打出来。没有 root 不能在设备上 kill -3，
             *   而"卡在哪一行"是唯一能定位问题的信息。
             *   StackTraceElement 只给类名+方法名，足够判断是在等网络、
             *   等在 sleep、还是陷在某个混淆循环里。 */
            StringBuilder st = new StringBuilder();
            StackTraceElement[] es = t.getStackTrace();
            for (int i = 0; i < es.length && i < 60; i++) {
                if (i > 0) st.append(" <- ");
                String cn = es[i].getClassName();
                st.append(cn.substring(cn.lastIndexOf('.') + 1))
                  .append('.').append(es[i].getMethodName())
                  .append(':').append(es[i].getLineNumber());
            }
            lastError = "get_qrcode 超过 " + (QR_TIMEOUT_MS / 1000) + " 秒未返回（栈帧 " + es.length + "）";
            L.w("[voice] get_qrcode 超时，线程栈: " + st);
            JSONObject d = J.obj();
            J.put(d, "pending", Boolean.TRUE);
            J.put(d, "timeout_ms", Integer.valueOf(QR_TIMEOUT_MS));
            J.put(d, "stack", st.toString());
            return d;
        }
        if (errBox[0] != null) {
            lastError = errBox[0];
            return null;
        }
        return fromFastjson(box[0]);
    }

    /**
     * 轮询扫码状态。qrsig 不是独立参数 —— 它是 get_qrcode 回包 cookies 里的
     * 那一个，调用方原样带回来塞进请求体即可（qrcode_state 的入参就是一个
     * JSONObject，跟 get_qrcode 同签名）。
     */
    JSONObject qrState(int aid, String qrsig) {
        Object req = newFastjsonObj();
        putFastjson(req, "type", "qrcode_state");
        putFastjson(req, "qrsig", qrsig);
        Object lp = newFastjsonObj();
        putFastjson(lp, "pt_3rd_aid", Integer.valueOf(aid));
        putFastjson(req, "login_param", lp);
        return callReturningJson("qrcode_state", new Class<?>[]{ fastjsonCls() }, req);
    }

    /**
     * 扫码状态 → 我方三态。规则照小飞 r1_control.full.js：
     *   code=1 且 login_state=1        → ok（已登录）
     *   code=2                         → expired（二维码过期，要刷新）
     *   其余（含 scanned 字段为真）    → pending / scanned
     *
     * 为什么不直接信 login_state：小飞在「已扫码待确认」阶段也会把它置 1，
     * 只有 code 同时为 1 才是真的换了登录态。
     */
    static String stateOf(JSONObject resp) {
        if (resp == null) return "pending";
        int code = resp.optInt("code", 0);
        int ls = resp.optInt("login_state", 0);
        if (code == 1 && ls == 1) return "ok";
        if (code == 2) return "expired";
        if (resp.optBoolean("scanned", false)) return "scanned";
        return "pending";
    }

    /** 退出登录：exit_login(String 平台) → boolean */
    JSONObject exitLogin(String app) {
        Object r = invokeByName("exit_login", new Class<?>[]{ String.class },
                app == null ? "" : app);
        JSONObject d = J.obj();
        if (lastError.length() > 0) return null;
        J.put(d, "done", Boolean.valueOf(r instanceof Boolean && ((Boolean) r).booleanValue()));
        J.put(d, "ret", DevCfg.norm(r));
        return d;
    }

    /**
     * 通用入口：{@code POST /voice {"m":"xxx","args":{...}}}
     *
     * 只放行**白名单**里的方法。理由：xiaofei_Handler 里有 exit_login、
     * 还有一堆上报/加密/写文件的私有方法，把任意方法名透到 HTTP 上
     * 等于开了个后门。白名单之外一律 E_FORBIDDEN。
     */
    private static final String[] ALLOWED = {
            "get_qrcode", "qrcode_state", "qrcode_login",
            "exit_login", "login_netease_music", "login_qqmusic",
            "login_kuwo_music", "get_xlogin_cookies", "second_login",
            "send_login_state",
            "pipe",     /* 原生消息入口探测（DevCfgServer.voiceCall 用） */
            "login_state",  /* 读/写登录态（伪造登录态调试，走 DevCfgServer 专用分支） */
    };

    /**
     * 读/写 xiaofei_Handler.login_state —— 给「伪造登录态」用的调试通道。
     *
     * ★ 为什么单独开一个而不是塞进 ALLOWED：
     *   它是字段读写，不是业务方法，签名与 call(m,args) 的反射路径不同。
     *
     * ★ 为什么需要它（2026-11-25 真机实测结论）：
     *   把 RSAUtils.verify 固定成 true 之后，设备**仍然**播报
     *   「请稍后。。。→ 音箱未登录！」。说明拦路的是 login_state
     *   这个**业务登录状态**，跟 RSA 请求验签是两套独立机制：
     *     · verify          = 给服务端请求做签名/验回执，补丁后已恒真
     *     · login_state     = 音箱自己的账号是否登录，get_qrcode 的前置条件
     *   所以「要能扫码」还得把 login_state 置成已登录。
     *
     * 观察到的取值（静态 + 运行期）：
     *     -4 = 未登录/登录失败（login/second_login 的失败分支）
     *     -1 = 另一种失败态（exit_login 后）
     *      1 = 已登录（login 成功分支）
     * @param value null=只读；否则写入该值
     */
    JSONObject loginState(Integer value) {
        Object h = handler;
        JSONObject d = J.obj();
        if (h == null) {
            lastError = "voice 通道未初始化";
            return null;
        }
        try {
            Field f = h.getClass().getField("login_state");
            f.setAccessible(true);
            int before = f.getInt(h);
            J.put(d, "before", Integer.valueOf(before));
            if (value != null) {
                f.setInt(h, value.intValue());
                J.put(d, "after", Integer.valueOf(f.getInt(h)));
                J.put(d, "written", Boolean.TRUE);
                L.i("[voice] login_state 改写 " + before + " -> " + value);
            } else {
                J.put(d, "after", Integer.valueOf(before));
                J.put(d, "written", Boolean.FALSE);
            }
            // 顺带把提示语读出来，便于判断设备认为的登录态
            try {
                Method m = h.getClass().getMethod("get_login_state_tips");
                m.setAccessible(true);
                Object tips = m.invoke(h);
                J.put(d, "tips", tips == null ? "" : String.valueOf(tips));
            } catch (Throwable ignore) { }
            lastError = "";
            return d;
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            lastError = c.getClass().getSimpleName() + ": " + c.getMessage();
            L.e("[voice] login_state 读写失败", c);
            return null;
        }
    }

    static boolean allowed(String m) {
        if (m == null) return false;
        for (int i = 0; i < ALLOWED.length; i++) {
            if (ALLOWED[i].equals(m)) return true;
        }
        return false;
    }

    static String[] allowedList() { return ALLOWED.clone(); }

    /**
     * 走 xiaofei_Handler **原生消息入口** 的调用方式（不是直接反射业务方法）。
     *
     * ★ 为什么需要（2026-11-25 真机 + smali 双向验证）：
     *   直接反射 get_qrcode 会永久卡在 Thread.sleep（150 秒不醒）。
     *   smali 证据：get_qrcode 是被 xiaofei_Handler.۟ۦۧۧ۟(Object,Object)
     *   这个分发器调用的，而分发器**只从 message_handler 里被调**：
     *
     *       message_handler(0x10000, p2, p3, ParcelableUtil(data))
     *           └─ JSON 字符串 → fastjson
     *              └─ ۟ۦۧۧ۟(self, json) → get_qrcode / qrcode_login / exit_login
     *
     *   也就是说：小飞的真实入口是**消息**，不是方法。
     *   直接调方法绕过了消息上下文，那套混淆控制流就会走进"等待"分支。
     *
     * @param pipeType message_handler 的第三个形参（混淆数值，需实测确定）
     */
    JSONObject viaMessageHandler(int pipeType, String json) {
        Object h = handler;
        if (h == null) {
            lastError = "voice 通道未初始化";
            return null;
        }
        try {
            Object parcel = obtainParcelable(json);
            if (parcel == null) {
                lastError = "ParcelableUtil.obtain 失败（包内无该类或签名不符）";
                return null;
            }
            Method m = h.getClass().getMethod("message_handler",
                    int.class, int.class, int.class, Object.class);
            m.setAccessible(true);
            long t0 = System.currentTimeMillis();
            m.invoke(h, Integer.valueOf(0x10000), Integer.valueOf(0),
                    Integer.valueOf(pipeType), parcel);
            lastError = "";
            JSONObject d = J.obj();
            J.put(d, "sent", Boolean.TRUE);
            J.put(d, "pipe", Integer.valueOf(pipeType));
            J.put(d, "elapsed_ms", Long.valueOf(System.currentTimeMillis() - t0));
            return d;
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            lastError = c.getClass().getSimpleName() + ": " + c.getMessage();
            L.e("[voice] message_handler 失败 pipe=" + pipeType, c);
            return null;
        }
    }

    /** Ref.callStatic 没有带参数类型的重载，这里补一个本地实现 */
    private static Object obtainParcelable(String json) {
        try {
            Class<?> pu = Ref.cls("android.os.ParcelableUtil");
            if (pu == null) return null;
            for (Method m : pu.getMethods()) {
                if (!"obtain".equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 1 && ps[0].isAssignableFrom(String.class)) {
                    m.setAccessible(true);
                    return m.invoke(null, json);
                }
            }
        } catch (Throwable ignore) { }
        return null;
    }

    /** 调 handler 上的方法，第二个形参若是 fastjson.JSONObject 就把 args 转过去 */
    JSONObject call(String m, JSONObject args) {
        if (!allowed(m)) {
            JSONObject d = J.obj();
            J.put(d, "allowed", new org.json.JSONArray(java.util.Arrays.asList(ALLOWED)));
            lastError = "方法不在白名单: " + m;
            return withErr(d);
        }
        Object h = handler;
        if (h == null) {
            lastError = "voice 通道未初始化";
            return null;
        }

        Method target = findMethod(h.getClass(), m);
        if (target == null) {
            lastError = "handler 上找不到方法 " + m;
            return null;
        }
        Class<?>[] ps = target.getParameterTypes();
        Object[] actual = new Object[ps.length];
        for (int i = 0; i < ps.length; i++) {
            String pn = ps[i].getName();
            if (ps[i] == String.class) {
                actual[i] = firstStringArg(args);
            } else if (CLS_FASTJSON.equals(pn)) {
                actual[i] = toFastjson(args);
            } else if (isJsonObjectClass(ps[i])) {
                actual[i] = args;
            } else if (ps[i] == boolean.class || ps[i] == Boolean.class) {
                actual[i] = Boolean.valueOf(args != null && args.optBoolean("flag", false));
            } else if (ps[i] == int.class || ps[i] == Integer.class) {
                actual[i] = Integer.valueOf(args == null ? 0 : args.optInt("n", 0));
            } else {
                actual[i] = null;
            }
        }
        Ref.clearError();
        Object ret;
        try {
            target.setAccessible(true);
            ret = target.invoke(h, actual);
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            lastError = c.getClass().getSimpleName() + ": " + c.getMessage();
            L.w("[voice] " + m + " 失败: " + lastError);
            return null;
        }
        lastError = "";
        JSONObject d = J.obj();
        J.put(d, "ret", DevCfg.norm(ret));
        /* 回包若是 fastjson 对象，顺手摊平成普通 JSON —— 前端拿 fastjson
         * 的 toString 也能读，但类型名不同，统一成 org.json 更省事。 */
        if (ret != null && isFastjsonObj(ret)) {
            String s = String.valueOf(Ref.call(ret, "toJSONString"));
            if (s != null && s.length() > 0 && s.startsWith("{")) {
                try {
                    JSONObject flat = new JSONObject(s);
                    J.put(d, "data", flat);
                } catch (Throwable ignore) { }
            }
        }
        return d;
    }

    // ---------------------------------------------------------------- 反射工具

    private JSONObject callReturningJson(String m, Class<?>[] sig, Object fastjsonArg) {
        Object ret = callReturningJsonRaw(m, sig, fastjsonArg);
        return fromFastjson(ret);
    }

    /** 同上但返回 handler 的**原始**返回值（fastjson 对象），由调用方决定怎么转 */
    private Object callReturningJsonRaw(String m, Class<?>[] sig, Object fastjsonArg) {
        Object h = handler;
        if (h == null) {
            lastError = "voice 通道未初始化";
            return null;
        }
        try {
            Method target = h.getClass().getDeclaredMethod(m, sig);
            target.setAccessible(true);
            Object ret = target.invoke(h, fastjsonArg);
            lastError = "";
            return ret;
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            lastError = c.getClass().getSimpleName() + ": " + c.getMessage();
            L.w("[voice] " + m + " 失败: " + lastError);
            return null;
        }
    }

    private Object invokeByName(String m, Class<?>[] sig, Object... args) {
        Object h = handler;
        if (h == null) {
            lastError = "voice 通道未初始化";
            return null;
        }
        try {
            Method target = h.getClass().getDeclaredMethod(m, sig);
            target.setAccessible(true);
            lastError = "";
            return target.invoke(h, args);
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            lastError = c.getClass().getSimpleName() + ": " + c.getMessage();
            L.w("[voice] " + m + " 失败: " + lastError);
            return null;
        }
    }

    /** 同名方法只保留参数最少的那个（这些方法在 handler 上都只有一个重载） */
    private static Method findMethod(Class<?> c, String name) {
        Method best = null;
        Class<?> cur = c;
        while (cur != null && cur != Object.class) {
            Method[] ms = cur.getDeclaredMethods();
            for (int i = 0; i < ms.length; i++) {
                if (!ms[i].getName().equals(name)) continue;
                if (best == null || ms[i].getParameterTypes().length
                        < best.getParameterTypes().length) {
                    best = ms[i];
                }
            }
            if (best != null) return best;
            cur = cur.getSuperclass();
        }
        return null;
    }

    private static boolean isJsonObjectClass(Class<?> c) {
        return "org.json.JSONObject".equals(c.getName());
    }

    private static boolean isFastjsonObj(Object o) {
        return o != null && CLS_FASTJSON.equals(o.getClass().getName());
    }

    private static Class<?> fastjsonCls() {
        return Ref.cls(CLS_FASTJSON);
    }

    /** new com.alibaba.fastjson.JSONObject() */
    private static Object newFastjsonObj() {
        Class<?> c = fastjsonCls();
        if (c == null) return null;
        try {
            Constructor<?> ct = c.getDeclaredConstructor();
            ct.setAccessible(true);
            return ct.newInstance();
        } catch (Throwable t) {
            return null;
        }
    }

    /** fastjson JSONObject.put(String, Object) */
    private static void putFastjson(Object obj, String k, Object v) {
        if (obj == null) return;
        try {
            Method m = obj.getClass().getMethod("put", String.class, Object.class);
            m.setAccessible(true);
            m.invoke(obj, k, v);
        } catch (Throwable ignore) { }
    }

    /**
     * org.json.JSONObject → fastjson JSONObject。
     *
     * 两层 JSON 库不通用（fastjson 的 JSONObject 是 Map，org.json 的不是），
     * 这里逐键搬运；嵌套对象递归一层就够 —— 扫码协议的 login_param 只有一层。
     */
    private static Object toFastjson(JSONObject src) {
        Object out = newFastjsonObj();
        if (src == null || out == null) return out;
        java.util.Iterator<?> it = src.keys();
        while (it.hasNext()) {
            String k = String.valueOf(it.next());
            Object v = src.opt(k);
            if (v instanceof JSONObject) v = toFastjson((JSONObject) v);
            putFastjson(out, k, v);
        }
        return out;
    }

    /** fastjson (或它的 toJSONString) → org.json.JSONObject */
    private static JSONObject fromFastjson(Object ret) {
        if (ret == null) return null;
        if (ret instanceof JSONObject) return (JSONObject) ret;
        if (!isFastjsonObj(ret)) {
            // 不是 JSON 对象（可能是 String / Boolean），包一层返回
            JSONObject d = J.obj();
            J.put(d, "ret", DevCfg.norm(ret));
            return d;
        }
        String s = null;
        try {
            Method m = ret.getClass().getMethod("toJSONString");
            m.setAccessible(true);
            Object v = m.invoke(ret);
            if (v != null) s = String.valueOf(v);
        } catch (Throwable ignore) { }
        if (s != null) {
            try {
                return new JSONObject(s);
            } catch (Throwable ignore) { }
        }
        /* toJSONString 拿不到时逐键搬 —— fastjson JSONObject 实现了 Map */
        JSONObject d = J.obj();
        try {
            java.util.Map<?, ?> m = (java.util.Map<?, ?>) ret;
            for (java.util.Map.Entry<?, ?> e : m.entrySet()) {
                Object v = e.getValue();
                if (isFastjsonObj(v)) v = String.valueOf(Ref.call(v, "toJSONString"));
                J.put(d, String.valueOf(e.getKey()), v);
            }
        } catch (Throwable ignore) { }
        return d;
    }

    /** 把 args 里的第一个字符串取出来（exit_login / qrcode_login 的 String 形参） */
    private static String firstStringArg(JSONObject args) {
        if (args == null) return "";
        String[] keys = { "app", "platform", "type", "arg", "s" };
        for (int i = 0; i < keys.length; i++) {
            String v = args.optString(keys[i], "");
            if (v.length() > 0) return v;
        }
        return "";
    }

    /**
     * 失败回包。★ 用 J.obj() 逐字段拼，不用 J.err：
     * J.err 会把 data 塞进 "data"，而前端（以及 /voice 的调用方）
     * 要的是顶层直接可读的 {ok:false, err:..., allowed:[...]}。
     */
    private JSONObject withErr(JSONObject d) {
        JSONObject o = J.obj();
        J.put(o, "ok", Boolean.FALSE);
        J.put(o, "err", "E_VOICE");
        J.put(o, "msg", lastError);
        if (d != null) {
            java.util.Iterator<?> it = d.keys();
            while (it.hasNext()) {
                String k = String.valueOf(it.next());
                if (!o.has(k)) J.put(o, k, d.opt(k));
            }
        }
        return o;
    }
}
