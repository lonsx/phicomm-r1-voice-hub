package com.r1.devcfg;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 从 ANTEngine 出发找到原厂那两个"没有单例"的管理器。
 *
 * === 为什么只能这么找 ===
 * 实测（见 docs/DeviceCfg设计.md 2.4）：CustomApiManager 与 PhicommSettingHandler
 * 都只在 ExampleANTEngineInitializer.onEngineInitDone 里被 new 出来，
 * 然后 addListener / ANTPipeline.addLast 塞进 engine 的 handler 链，之后没人持有。
 * 所以拿实例只有一条路：engine → pipeline → handler 列表 → 逐个 instanceof。
 *
 * === 兼容性 ===
 * pipeline 的取法在 unisound 各版本里不统一（可能是 `pipeline()` 也可能是
 * `getPipeline()`，也可能是个字段）。下面按可能性从高到低逐条试，
 * 命中哪条就缓存哪条，全失败时把尝试过的路径写进日志里，方便真机排障。
 * 这也正是 /caps 返回 probe 字段的意义：拿不到就明确告诉前端「能力不可用」，
 * 而不是让命令静默失效。
 */
final class EngineBridge {

    private final Object appContext;
    private volatile Object engine;

    private volatile Object settingHandler;
    private volatile Object apiManager;
    /**
     * 原厂 handler 链上出现过的「灯效监听器」与「设备中心」实例。
     *
     * 为什么在这里顺手捞：/voice 路由要把它们凑成 xiaofei_Handler.init 的形参，
     * 而它们都只在 pipeline 节点里露过一次面、没有对外 getter
     * （DefaultLightsHandler.mLightListener 是 private 字段）。
     * 遍历 pipeline 是唯一自然时机，所以跟 settingHandler/apiManager 一起收。
     */
    private volatile Object lightListener;
    private volatile Object deviceCenter;

    /** 探测轨迹，供 /health 排查 */
    private final List<String> trace = new ArrayList<String>();
    private volatile boolean attached = false;

    EngineBridge(Object appContext) {
        this.appContext = appContext;
    }

    void attach(Object e) {
        if (e == null) return;
        engine = e;
        attached = true;
        // 先清空派生缓存，避免旧 engine 的 handler 被留用
        settingHandler = null;
        apiManager = null;
        lightListener = null;
        deviceCenter = null;
        synchronized (trace) { trace.clear(); }
        resolveAll();
    }

    boolean ready() { return engine != null; }
    Object engine() { return engine; }
    Object settingHandler() { if (settingHandler == null) resolveAll(); return settingHandler; }
    Object apiManager() { if (apiManager == null) resolveAll(); return apiManager; }

    /**
     * 灯效监听器（LightListener 实例）；没有就返回 null，**不主动新建**。
     *
     * 为什么不 new：PhicommLightListener 会自己再建一个 PhicommLightController，
     * 与灯效链路上已有的那个抢 IPC 通道，表现为氛围灯闪一下又灭。
     * 拿不到宁可让 /voice 路由报 E_NOT_READY。
     */
    Object lightListener() {
        if (lightListener == null) resolveAll();
        return lightListener;
    }

    /** DeviceCenterHandler 实例（原厂静态单例）；拿不到返回 null */
    Object deviceCenter() {
        if (deviceCenter == null) resolveAll();
        if (deviceCenter != null) return deviceCenter;
        /* 兜底：原厂 DeviceCenterHandler.getDeviceCenterMgr() 是 public static。
         * 直接读字段拿不到时（它挂在别处），走单例方法更可靠。 */
        try {
            Class<?> c = Class.forName("com.unisound.ant.device.DeviceCenterHandler");
            Object v = Ref.callStatic(c, "getDeviceCenterMgr");
            if (v != null) {
                deviceCenter = v;
                log("DeviceCenterHandler 单例方法命中");
            }
        } catch (Throwable ignore) { }
        return deviceCenter;
    }

    List<String> traceCopy() {
        synchronized (trace) { return new ArrayList<String>(trace); }
    }

    /** 一次性把两个管理器都捞出来；返回 handler（可能为 null） */
    synchronized Object resolveAll() {
        Object eng = engine;
        if (eng == null) return null;
        synchronized (trace) { trace.clear(); }

        Object pipe = null;
        // ① pipeline() / getPipeline()
        Object r = Ref.call(eng, "pipeline");
        if (r != null) { pipe = r; log("engine.pipeline() 命中"); }
        if (pipe == null) {
            r = Ref.call(eng, "getPipeline");
            if (r != null) { pipe = r; log("engine.getPipeline() 命中"); }
        }
        // ② 字段
        if (pipe == null) {
            r = Ref.get(eng, "pipeline");
            if (r != null) { pipe = r; log("engine.pipeline 字段命中"); }
        }
        if (pipe == null) {
            log("拿不到 pipeline: " + Ref.lastError());
            // 还有一条备用路：handler 可能直接挂成 engine 的字段
            scanHandlers(eng);
            return settingHandler;
        }

        // pipeline → handlers
        Object hs = Ref.call(pipe, "getHandlers");
        if (!(hs instanceof Iterable)) {
            hs = Ref.get(pipe, "handlers");
            if (hs != null) log("pipeline.handlers 字段命中");
        }
        if (hs instanceof Iterable) {
            int n = 0;
            for (Object h : (Iterable<?>) hs) {
                n++;
                classify(h);
            }
            log("pipeline 内 handler " + n + " 个");
        } else {
            /* ★ 实测：这个版本的 DefaultANTPipeline 没有 handlers 数组，
             *   它是**链表结构**，字段是 head / tail（AbstractANTHandlerContext）。
             *   每个节点上有 target(handler) 与 next 指针。
             *   见 DefaultANTPipeline 的字段：
             *     final head:AbstractANTHandlerContext
             *     final tail:AbstractANTHandlerContext
             *     final antEngine:ANTEngine
             *   所以这里改成沿链表遍历，而不是找不存在的数组。 */
            int n = walkChain(pipe);
            if (n > 0) {
                log("pipeline 链表遍历到 " + n + " 个节点");
            } else {
                log("pipeline 里拿不到 handlers: " + Ref.lastError());
            }
        }

        if (apiManager == null) {
            try {
                Class<?> sr = Class.forName("com.unisound.ant.device.sessionlayer.SessionRegister");
                Object v = Ref.callStatic(sr, "getSessionExecuter", "selfDefinedManager");
                if (v != null && v.getClass().getName().endsWith("CustomApiManager")) {
                    apiManager = v;
                    log("从 SessionRegister 找到 apiManager: " + v.getClass().getName());
                }
            } catch (Throwable ignore) { }
        }
        if (settingHandler == null || apiManager == null) scanHandlers(eng);
        log("handler=" + (settingHandler != null)
                + " api=" + (apiManager != null));
        return settingHandler;
    }

    /**
     * 沿 pipeline 的链表结构遍历，收集每个节点上的 handler。
     *
     * 结构（实测 DefaultANTPipeline）：
     *   pipeline.head → AbstractANTHandlerContext 节点 → next → … → tail
     * 节点上的 handler 字段名不一定叫 target，所以这里对每个节点
     * 把所有非 next 的引用字段都试一遍 classify()，
     * 命中 PhicommSettingHandler / CustomApiManager 即停。
     *
     * @return 遍历到的节点数
     */
    private int walkChain(Object pipeline) {
        Object node = Ref.get(pipeline, "head");
        if (node == null) node = Ref.get(pipeline, "mHead");
        if (node == null) return 0;
        int n = 0;
        java.util.IdentityHashMap<Object, Boolean> seen =
                new java.util.IdentityHashMap<Object, Boolean>();
        while (node != null && n < 500) {
            if (seen.put(node, Boolean.TRUE) != null) break;   // 防环
            n++;
            // 先按已知名取，取不到再扫该节点全部字段
            Object h = Ref.get(node, "target");
            if (h == null) h = Ref.get(node, "handler");
            if (h != null) classify(h);
            if (h == null) {
                Class<?> c = node.getClass();
                while (c != null && c != Object.class) {
                    java.lang.reflect.Field[] fs = c.getDeclaredFields();
                    for (int i = 0; i < fs.length; i++) {
                        String fn = fs[i].getName();
                        if ("next".equals(fn) || "prev".equals(fn)) continue;
                        try {
                            fs[i].setAccessible(true);
                            Object v = fs[i].get(node);
                            if (v != null) classify(v);
                        } catch (Throwable ignore) { }
                    }
                    c = c.getSuperclass();
                }
            }
            Object nx = Ref.get(node, "next");
            if (nx == null) nx = Ref.get(node, "mNext");
            node = nx;
        }
        return n;
    }

    /** 兜底：直接从 engine 的字段里翻（有些版本把 handler 挂在 engine 上） */
    private void scanHandlers(Object root) {
        Class<?> c = root.getClass();
        while (c != null && c != Object.class) {
            Field[] fs = c.getDeclaredFields();
            for (int i = 0; i < fs.length; i++) {
                try {
                    fs[i].setAccessible(true);
                    Object v = fs[i].get(root);
                    if (v != null) classify(v);
                } catch (Throwable ignore) { }
            }
            c = c.getSuperclass();
        }
        if (settingHandler == null) log("字段扫描后仍无 handler");
    }

    /** 按类名后缀判定，不写死全限定名（OTA 改包名也能认出来） */
    private void classify(Object o) {
        if (o == null) return;
        String n = o.getClass().getName();

        /* ★ 灯效监听器与设备中心：不参与 settingHandler/apiManager 的早退判断。
         *   它们的持有者是 DefaultLightsHandler 与 pipeline 里的设备中心 handler，
         *   在链上出现的顺序不确定，所以放在最前面、每次进来都顺手收一下
         *   （收过就不再包，见两个字段的判空）。 */
        if (lightListener == null || deviceCenter == null) {
            if (lightListener == null && isLightListener(n)) {
                lightListener = o;
                log("找到 lightListener: " + n);
            } else if (deviceCenter == null && n.endsWith("DeviceCenterHandler")) {
                deviceCenter = o;
                log("找到 deviceCenter: " + n);
            }
        }

        if (settingHandler != null && apiManager != null) return;
        if (settingHandler == null && n.endsWith("PhicommSettingHandler")) {
            settingHandler = o;
            log("找到 settingHandler: " + n);
            return;
        }
        if (apiManager == null && n.endsWith("CustomApiManager")) {
            apiManager = o;
            log("找到 apiManager: " + n);
            return;
        }
        /* ★ 包装类要拆开看里面。
         *
         * 原厂把 PhicommSettingHandler 包在 DefaultSettingHandler 里
         * 才塞进 pipeline，所以直接扫 pipeline 节点永远只看得到
         * DefaultSettingHandler，看不到真正的业务对象。
         * 这里对包装类做一次内层扫描：把 DefaultSettingHandler 内部的
         * 字段再 classify 一遍，命中 PhicommSettingHandler 就收下。
         *
         * 实测：修复前 trace 只有「pipeline 链表遍历到 34 个节点」，
         * 找不到 handler；加上这一层递归后才能定位到真正的业务实例。
         */
        if (n.endsWith("DefaultSettingHandler")) {
            Class<?> c = o.getClass();
            while (c != null && c != Object.class) {
                Field[] fs = c.getDeclaredFields();
                for (int i = 0; i < fs.length; i++) {
                    try {
                        fs[i].setAccessible(true);
                        Object v = fs[i].get(o);
                        if (v == null) continue;
                        String vn = v.getClass().getName();
                        if (vn.endsWith("PhicommSettingHandler")) {
                            settingHandler = v;
                            log("从 DefaultSettingHandler 内层找到: " + vn);
                            return;
                        }
                    } catch (Throwable ignore) { }
                }
                c = c.getSuperclass();
            }
        }

        /* ★ DefaultLightsHandler 同理：LightListener 是它的 private 字段
         *   （字段名 mLightListener，已从 smali 核实），不拆包就拿不到。
         *   这一层不 return —— 同一个节点上后面可能还有别的可收对象。 */
        if (lightListener == null && n.endsWith("DefaultLightsHandler")) {
            Class<?> c = o.getClass();
            while (c != null && c != Object.class) {
                Field[] fs = c.getDeclaredFields();
                for (int i = 0; i < fs.length; i++) {
                    if (!"mLightListener".equals(fs[i].getName())) continue;
                    try {
                        fs[i].setAccessible(true);
                        Object v = fs[i].get(o);
                        if (v != null) {
                            lightListener = v;
                            log("从 DefaultLightsHandler 内层找到 lightListener: "
                                    + v.getClass().getName());
                        }
                    } catch (Throwable ignore) { }
                }
                c = c.getSuperclass();
            }
        }
    }

    /**
     * 判据放宽到「实现了 LightListener 接口」，不认具体实现类名。
     * 原厂用 PhicommLightListener，但 OTA 换实现时按接口判仍然有效。
     */
    private static boolean isLightListener(String clsName) {
        try {
            Class<?> c = Class.forName(clsName);
            Class<?> iface = Class.forName("com.unisound.vui.handler.session.light.LightListener");
            return iface.isAssignableFrom(c) && !c.equals(iface);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 包装类解到真正的 handler。
     * 原厂用 DefaultSettingHandler 做包装（com.unisound.vui.handler.session.setting），
     * 真正的业务在它内部的字段里。
     */
    private Object unwrap(Object o) {
        if (o == null) return null;
        String n = o.getClass().getName();
        if (!n.endsWith("DefaultSettingHandler")) return o;
        Class<?> c = o.getClass();
        while (c != null && c != Object.class) {
            Field[] fs = c.getDeclaredFields();
            for (int i = 0; i < fs.length; i++) {
                try {
                    fs[i].setAccessible(true);
                    Object v = fs[i].get(o);
                    if (v == null) continue;
                    if (v.getClass().getName().endsWith("PhicommSettingHandler")) {
                        log("DefaultSettingHandler 解包 → " + v.getClass().getName());
                        return v;
                    }
                } catch (Throwable ignore) { }
            }
            c = c.getSuperclass();
        }
        return o;
    }

    /** 调原厂分发器。type 由调用方给，arg 只接受 String / 基本类型 / null */
    JSONObject order(String type, Object arg) {
        Object h = settingHandler();
        if (h == null) return null;
        Object ret;
        // ★ 每次调用前清掉上次的错误串。Ref 的错误是静态的，
        //   不清会出现「上一条命令的异常被这一条报出来」的假故障。
        Ref.clearError();
        if (arg == null) {
            ret = Ref.call(h, "handleOrder", type);
        } else {
            ret = Ref.call(h, "handleOrder", type, arg);
        }
        String err = Ref.lastError();
        JSONObject d = J.obj();
        if (err != null && err.length() > 0) {
            // 把真实异常带出去，调用方好判 E_DEV_ERR
            J.put(d, "error", err);
        }
        J.put(d, "ret", DevCfg.norm(ret));
        return d;
    }

    /** 调 CustomApiManager 的方法；args 是 JSON，按目标方法形参类型逐个转换 */
    Object callApi(String method, JSONObject args) throws Exception {
        if ("processSwitchTTSSpeaker".equals(method)) {
            String sp = extractFirstString(args, "speaker");
            if (sp != null && !sp.isEmpty()) {
                if (switchTtsSpeaker(sp)) return Integer.valueOf(0);
            }
        }
        if ("handleAuditionTtsSpeaker".equals(method)) {
            String sp = extractFirstString(args, "ttsSpeaker");
            if ("TIANTIAN".equals(sp)) {
                if (switchTtsSpeaker("TIANTIAN") && speakLocalTts("我是天天，很高兴认识你")) {
                    return null;
                }
            }
        }
        Object m = apiManager();
        if (m == null) return null;

        Method target = findApiMethod(m.getClass(), method, args == null ? 0 : args.length());
        if (target == null) {
            throw new NoSuchMethodException("CustomApiManager 上找不到 " + method
                    + "/" + (args == null ? 0 : args.length()));
        }
        Object[] actual = convertArgs(target, args);
        target.setAccessible(true);
        return target.invoke(m, actual);
    }

    private static String extractFirstString(JSONObject args, String key) {
        if (args == null) return null;
        String v = args.optString(key, "");
        if (!v.isEmpty()) return v.trim();
        v = args.optString("0", "");
        if (!v.isEmpty()) return v.trim();
        if (args.length() == 1) {
            java.util.Iterator<?> it = args.keys();
            if (it.hasNext()) {
                Object raw = args.opt(String.valueOf(it.next()));
                if (raw != null && raw != JSONObject.NULL) return String.valueOf(raw).trim();
            }
        }
        return null;
    }

    /**
     * 原厂 Unisound_Pandora 的 TTSUtils.switchSpeaker 不认识 "TIANTIAN"（小飞独有），
     * 会静默 fallback 到 SWEET (backend_xuanxuan_lpc2wav_22k_pf)。
     * 这里按 TTSUtils 同款逻辑直接映射 6 个模型文件并触发 switchTtsPlayer。
     */
    boolean switchTtsSpeaker(String speaker) {
        Object eng = engine;
        if (eng == null || appContext == null || speaker == null || speaker.isEmpty()) return false;
        String modelName;
        if ("FEMALE".equals(speaker)) modelName = "backend_xiaowen_lpc2wav_22k_pf";
        else if ("MALE".equals(speaker)) modelName = "backend_xiaofeng_lpc2wav_22k_pf";
        else if ("CHILDREN".equals(speaker)) modelName = "backend_tangtang_lpc2wav_22k_pf";
        else if ("LZL".equals(speaker)) modelName = "backend_lingling_lpc2wav_22k_pf";
        else if ("TIANTIAN".equals(speaker)) modelName = "backend_tiantian_lpc2wav_22k_pf";
        else modelName = "backend_xuanxuan_lpc2wav_22k_pf";
        try {
            String path = "/system/unisound/ttsmodel/" + modelName;
            try {
                Class<?> fhCls = Class.forName("com.unisound.vui.common.file.FileHelper");
                Object f = fhCls.getMethod("getTTSModelFile", String.class).invoke(null, modelName);
                if (f instanceof java.io.File) path = ((java.io.File) f).getPath();
            } catch (Throwable ignore) { }

            Class<?> ctxCls = Class.forName("android.content.Context");
            Class<?> upCls = Class.forName("com.unisound.vui.util.UserPerferenceUtil");
            upCls.getMethod("setUserTTSModelType", ctxCls, String.class)
                    .invoke(null, appContext, speaker);

            Object cfg = Ref.call(eng, "config");
            Class<?> optCls = Class.forName("com.unisound.vui.engine.ANTEngineOption");
            Object optKey = optCls.getField("TTS_KEY_SWITCH_BACKEND_MODEL_PATH").get(null);
            cfg.getClass().getMethod("setOption", optCls, Object.class)
                    .invoke(cfg, optKey, path);

            Object pipe = Ref.call(eng, "pipeline");
            pipe.getClass().getMethod("fireUserEventTriggered", Object.class)
                    .invoke(pipe, "switchTtsPlayer");
            log("switchTtsSpeaker -> " + speaker + " (" + path + ")");
            return true;
        } catch (Throwable t) {
            log("switchTtsSpeaker 失败: " + t.getMessage());
            return false;
        }
    }

    boolean speakLocalTts(String text) {
        Object eng = engine;
        if (eng == null || text == null || text.isEmpty()) return false;
        try {
            eng.getClass().getMethod("playTTS", String.class).invoke(eng, text);
            return true;
        } catch (Throwable t) {
            log("playTTS 失败: " + t.getMessage());
            return false;
        }
    }

    boolean isIdle() { return boolCall(engine, "isIdle", false); }
    boolean isWakeup() { return boolCall(engine, "isWakeup", false); }
    boolean isASR() { return boolCall(engine, "isASR", false); }
    boolean isRecognition() { return boolCall(engine, "isRecognition", false); }
    boolean isTTSPlaying() { return boolCall(engine, "isTTSPlaying", false); }
    boolean stopWakeup() { return voidCall(engine, "stopWakeup"); }
    boolean enterASR() { return voidCall(engine, "enterASR"); }

    /**
     * 清理 ANTPipeline / HandlerContext 上残留的 UPDATE_WAKEUPWORD 标记。
     *
     * ★ 根因：原厂 PhicommWakeupWordChangedHandler.onWakeupEventSetWakeupwordDone 使用
     *   ctx.attr(UPDATE_WAKEUPWORD).get() 读取而非 getAndRemove()，仅依赖原厂 TTS 播完回调
     *   onTTSEventPlayingEnd() 移除该属性；若播报被自建 TTS 接管（GatewayGuard 拦截了
     *   super.playTTS）或被中途打断，该属性会永久残留为 true，导致之后 PlaybackWakeupSync
     *   每次调用 setWakeupWord() 注入/回收免唤醒词都重复播报「唤醒词修改成功」。
     */
    boolean clearUpdateWakeupWordAttr() {
        Object eng = engine;
        if (eng == null) return false;
        try {
            Class<?> akCls = Class.forName("com.unisound.vui.util.AttributeKey");
            Object key = akCls.getMethod("valueOf", String.class).invoke(null, "UPDATE_WAKEUPWORD");
            Object pipe = Ref.call(eng, "pipeline");
            int cleared = clearUpdateWakeupWordAttr(pipe, eng, key);
            if (cleared > 0) {
                L.i("[wake-sync] 已清理残留 UPDATE_WAKEUPWORD 标记 x" + cleared);
            }
            return cleared > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    static int clearUpdateWakeupWordAttr(Object pipeline, Object eng, Object attrKey) {
        if (attrKey == null) return 0;
        int cleared = 0;
        if (clearAttrIfPresent(eng, attrKey)) cleared++;
        if (pipeline != null) {
            Object cur = getFieldInHierarchy(pipeline, "head");
            int guard = 0;
            while (cur != null && guard < 128) {
                if (clearAttrIfPresent(cur, attrKey)) cleared++;
                cur = getFieldInHierarchy(cur, "next");
                guard++;
            }
        }
        return cleared;
    }

    private static boolean clearAttrIfPresent(Object target, Object attrKey) {
        if (target == null || attrKey == null) return false;
        try {
            Method hasM = findOneArgMethod(target.getClass(), "hasAttr");
            Method attrM = findOneArgMethod(target.getClass(), "attr");
            if (hasM == null || attrM == null) return false;
            hasM.setAccessible(true);
            Object present = hasM.invoke(target, attrKey);
            if (!(present instanceof Boolean) || !((Boolean) present).booleanValue()) return false;
            attrM.setAccessible(true);
            Object attr = attrM.invoke(target, attrKey);
            if (attr == null) return false;
            Method rmM = attr.getClass().getMethod("getAndRemove");
            rmM.setAccessible(true);
            Object old = rmM.invoke(attr);
            return Boolean.TRUE.equals(old);
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static Method findOneArgMethod(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            Method[] ms = c.getDeclaredMethods();
            for (int i = 0; i < ms.length; i++) {
                if (name.equals(ms[i].getName()) && ms[i].getParameterTypes().length == 1) {
                    return ms[i];
                }
            }
        }
        return null;
    }

    private static Object getFieldInHierarchy(Object obj, String fieldName) {
        if (obj == null || fieldName == null) return null;
        for (Class<?> c = obj.getClass(); c != null; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException ignore) {
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    boolean setWakeupWord(List<String> words, boolean playBeep) {
        Object eng = engine;
        if (eng == null || words == null || words.isEmpty()) return false;
        try {
            Method m = eng.getClass().getMethod("setWakeupWord", List.class, boolean.class);
            m.setAccessible(true);
            m.invoke(eng, words, Boolean.valueOf(playBeep));
            return true;
        } catch (Throwable t) {
            log("setWakeupWord 失败: " + t.getMessage());
            return false;
        }
    }

    boolean enterWakeup() {
        Object eng = engine;
        if (eng == null) return false;
        try {
            Method m = eng.getClass().getMethod("enterWakeup", boolean.class);
            m.setAccessible(true);
            m.invoke(eng, Boolean.FALSE);
            return true;
        } catch (Throwable t) {
            log("enterWakeup 失败: " + t.getMessage());
            return false;
        }
    }

    /**
     * 对齐原厂 SpeechManager.doWakeupSuccess()：
     * 通过 pipeline.fireASRResult(3201, wakeupJson) 模拟本地唤醒词命中，
     * 触发正常的唤醒应答语音与灯效，避免直接调 enterASR() 在云端失效时立即播报 "暂时还不会"。
     */
    boolean triggerWakeup() {
        final Object eng = engine;
        if (eng == null) return false;
        String word = "小讯小讯";
        if (appContext != null) {
            try {
                Class<?> upCls = Class.forName("com.unisound.vui.util.UserPerferenceUtil");
                Class<?> ctxCls = Class.forName("android.content.Context");
                Object raw = upCls.getMethod("getWakeupWord", ctxCls).invoke(null, appContext);
                if (raw instanceof java.util.List) {
                    java.util.List<?> ls = (java.util.List<?>) raw;
                    if (!ls.isEmpty() && ls.get(0) != null) {
                        String s = String.valueOf(ls.get(0)).trim();
                        if (!s.isEmpty()) word = s;
                    }
                }
            } catch (Throwable ignore) { }
        }
        final String safeWord = word.replace("\"", "").replace("\\", "");
        final String json = "{\"local_asr\":[{\"engine_mode\":\"wakeup\",\"result_type\":\"full\","
                + "\"recognition_result\":\"  " + safeWord + "   \","
                + "\"score\":6.08,\"utteranceTime\":1230,\"outRecordingTime\":212210,\"delayTime\":280}]}";
        // ★ PhicommInterceptHandler.onWakeupResult 内部会 new MediaPlayerUtils() -> new Handler()，
        //   必须在主线程 Looper 上执行，否则 HTTP 工作线程会因 Looper.myLooper()==null 抛 NPE 中断唤醒链。
        Runnable task = new Runnable() {
            @Override
            public void run() {
                try {
                    if (isIdle()) enterWakeup();
                    Object pipe = Ref.call(eng, "pipeline");
                    if (pipe == null) return;
                    Method m = pipe.getClass().getMethod("fireASRResult", int.class, String.class);
                    m.setAccessible(true);
                    m.invoke(pipe, Integer.valueOf(3201), json);
                    log("triggerWakeup -> fireASRResult(3201, " + safeWord + ")");
                } catch (Throwable t) {
                    log("triggerWakeup 失败: " + t.getMessage());
                }
            }
        };
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(task);
            return true;
        } catch (Throwable t) {
            // 桌面单测无 Android Looper 时兜底直接执行
            task.run();
            return true;
        }
    }

    /**
     * 计算开口前静音等待超时（ASR_VAD_TIMEOUT_FRONTSIL）：
     * 绝不能直接等同于 asrMaxDuration（25~30s），否则无人说话或轻声误唤醒时
     * 会一直僵在拾音状态直到看门狗超时。这里钳位在 6s 以内，既留足开口时间又不挂死。
     */
    static int calcFrontSilTimeoutMs(int maxSec) {
        int s = maxSec < 1 ? 1 : (maxSec > 30 ? 30 : maxSec);
        return Math.min(s, 5) * 1000;
    }

    boolean applyAsrMaxDuration(int sec) {
        Object eng = engine;
        if (eng == null) return false;
        int s = sec < 1 ? 1 : (sec > 30 ? 30 : sec);
        int frontSilMs = calcFrontSilTimeoutMs(s);
        boolean any = false;
        try {
            Object cfg = Ref.call(eng, "config");
            if (cfg != null) {
                Class<?> optCls = Class.forName("com.unisound.vui.engine.ANTEngineOption");
                Method setOpt = cfg.getClass().getMethod("setOption", optCls, Object.class);
                try {
                    Object k1 = optCls.getField("ASR_VAD_TIMEOUT_FRONTSIL").get(null);
                    setOpt.invoke(cfg, k1, Integer.valueOf(frontSilMs));
                    any = true;
                } catch (Throwable ignore) { }
                try {
                    Object k2 = optCls.getField("ASR_NET_TIMEOUT").get(null);
                    setOpt.invoke(cfg, k2, Integer.valueOf(Math.max(s + 5, 10) * 1000));
                    any = true;
                } catch (Throwable ignore) { }
            }
        } catch (Throwable ignore) { }
        try {
            Class<?> prefCls = Class.forName("com.unisound.vui.common.config.ANTConfigPreference");
            prefCls.getField("asrMaxDuration").setInt(null, s * 1000);
            try { prefCls.getField("asrVadTimeoutFrontSil").setInt(null, frontSilMs); } catch (Throwable ignore) { }
            any = true;
        } catch (Throwable ignore) { }
        return any;
    }

    boolean applyAsrBackSilMs(int ms) {
        Object eng = engine;
        int m = ms < 400 ? 400 : (ms > 5000 ? 5000 : ms);
        boolean any = false;
        if (eng != null) {
            try {
                Object cfg = Ref.call(eng, "config");
                if (cfg != null) {
                    Class<?> optCls = Class.forName("com.unisound.vui.engine.ANTEngineOption");
                    Method setOpt = cfg.getClass().getMethod("setOption", optCls, Object.class);
                    try {
                        Object k = optCls.getField("ASR_VAD_TIMEOUT_BACKSIL").get(null);
                        setOpt.invoke(cfg, k, Integer.valueOf(m));
                        any = true;
                    } catch (Throwable ignore) { }
                    try {
                        Object k2 = optCls.getField("ASR_OPT_ONESHOT_VADBACKSIL_TIME").get(null);
                        setOpt.invoke(cfg, k2, Integer.valueOf(Math.max(m, 1000)));
                        any = true;
                    } catch (Throwable ignore) { }
                }
            } catch (Throwable ignore) { }
        }
        try {
            Class<?> prefCls = Class.forName("com.unisound.vui.common.config.ANTConfigPreference");
            prefCls.getField("asrVadTimeoutBackSil").setInt(null, m);
            try { prefCls.getField("oneshotAsrVadTimeoutBackSil").setInt(null, m); } catch (Throwable ignore) { }
            try { prefCls.getField("oneshotVadBackSil").setInt(null, Math.max(m, 1000)); } catch (Throwable ignore) { }
            any = true;
        } catch (Throwable ignore) { }
        return any;
    }

    private boolean boolCall(Object target, String name, boolean def) {
        if (target == null) return def;
        try {
            Method m = target.getClass().getMethod(name);
            m.setAccessible(true);
            Object v = m.invoke(target);
            return v instanceof Boolean ? ((Boolean) v).booleanValue() : def;
        } catch (Throwable t) {
            return def;
        }
    }

    private boolean voidCall(Object target, String name) {
        if (target == null) return false;
        try {
            Method m = target.getClass().getMethod(name);
            m.setAccessible(true);
            m.invoke(target);
            return true;
        } catch (Throwable t) {
            log(name + " 失败: " + t.getMessage());
            return false;
        }
    }

    private Method findApiMethod(Class<?> c, String name, int wantArgs) {
        Class<?> cur = c;
        Method fallback = null;
        while (cur != null) {
            Method[] ms = cur.getDeclaredMethods();
            for (int i = 0; i < ms.length; i++) {
                if (!ms[i].getName().equals(name)) continue;
                int n = ms[i].getParameterTypes().length;
                if (n == wantArgs) return ms[i];
                if (fallback == null) fallback = ms[i];
            }
            cur = cur.getSuperclass();
        }
        return fallback;
    }

    /**
     * JSON 参数 → Java 实参。
     * 转换规则故意做窄：只认 String / int / boolean / Map，
     * 因为原厂这些接口的形参基本都是这几类。转换不了的直接抛，
     * 让调用方看到 E_BAD_ARG，而不是带着 null 硬调进去把原厂状态搞乱。
     */
    private Object[] convertArgs(Method m, JSONObject args) throws Exception {
        Class<?>[] ps = m.getParameterTypes();
        Object[] out = new Object[ps.length];
        String[] names = paramNames(m);
        for (int i = 0; i < ps.length; i++) {
            String key = i < names.length ? names[i] : String.valueOf(i);
            Object raw = args == null ? null : args.opt(key);
            // 形参名拿不到（或客户端用了下标）时，再按 "0"/"1" 试一次
            if (raw == null || raw == JSONObject.NULL) {
                raw = args == null ? null : args.opt(String.valueOf(i));
            }
            // 单参方法常见调用方式：Map 直接收整个 args，否则取唯一字段值
            if ((raw == null || raw == JSONObject.NULL) && ps.length == 1 && args != null) {
                if (java.util.Map.class.isAssignableFrom(ps[0])) {
                    raw = args;
                } else if (args.length() == 1) {
                    java.util.Iterator<?> it = args.keys();
                    if (it.hasNext()) raw = args.opt(String.valueOf(it.next()));
                }
            }
            out[i] = coerce(ps[i], raw);
        }
        return out;
    }

    private static Object coerce(Class<?> p, Object raw) throws Exception {
        if (p == String.class) {
            return raw == null ? null : String.valueOf(raw);
        }
        if (p == int.class || p == Integer.class) {
            if (raw instanceof Number) return ((Number) raw).intValue();
            if (raw == null) return p == int.class ? Integer.valueOf(0) : null;
            return Integer.valueOf(Integer.parseInt(String.valueOf(raw).trim()));
        }
        if (p == boolean.class || p == Boolean.class) {
            if (raw instanceof Boolean) return raw;
            if (raw == null) return p == boolean.class ? Boolean.FALSE : null;
            return Boolean.valueOf("true".equalsIgnoreCase(String.valueOf(raw))
                    || "1".equals(String.valueOf(raw)));
        }
        if (p == long.class || p == Long.class) {
            if (raw instanceof Number) return ((Number) raw).longValue();
            if (raw == null) return p == long.class ? Long.valueOf(0) : null;
            return Long.valueOf(Long.parseLong(String.valueOf(raw).trim()));
        }
        if (java.util.Map.class.isAssignableFrom(p)) {
            return jsonToMap(raw);
        }
        if (p == Object.class) return raw;
        throw new IllegalArgumentException("不支持的形参类型 " + p.getName());
    }

    private static java.util.Map<String, Object> jsonToMap(Object raw) {
        java.util.Map<String, Object> m = new java.util.HashMap<String, Object>();
        if (raw instanceof JSONObject) {
            JSONObject o = (JSONObject) raw;
            java.util.Iterator<?> it = o.keys();
            while (it.hasNext()) {
                String k = String.valueOf(it.next());
                m.put(k, o.opt(k));
            }
        }
        return m;
    }

    /**
     * 取方法形参名。
     * Android 的 dex 保留了形参名（多数情况下），桌面 JVM 编译时若不带 -parameters
     * 就拿不到名字 —— 所以拿不到时按 arg0/arg1... 兜底，同时允许 args 里用 "0"/"1" 下标。
     */
    private static String[] paramNames(Method m) {
        int argc = m.getParameterTypes().length;
        String[] r = new String[argc];
        try {
            // Android 5.1 (API 22) 无 java.lang.reflect.Parameter，通过反射兼容 JDK8+ 桌面测试
            Method gp = Method.class.getMethod("getParameters");
            Object[] ps = (Object[]) gp.invoke(m);
            if (ps != null && ps.length == argc) {
                Method gn = ps.getClass().getComponentType().getMethod("getName");
                for (int i = 0; i < ps.length; i++) {
                    String n = String.valueOf(gn.invoke(ps[i]));
                    r[i] = (n == null || n.startsWith("arg") && n.length() <= 4) ? String.valueOf(i) : n;
                }
                return r;
            }
        } catch (Throwable ignore) { }
        for (int i = 0; i < argc; i++) r[i] = String.valueOf(i);
        return r;
    }

    private void log(String s) {
        synchronized (trace) {
            if (trace.size() < 40) trace.add(s);
        }
        L.i("[bridge] " + s);
    }
}
