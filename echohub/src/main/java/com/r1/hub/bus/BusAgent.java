package com.r1.hub.bus;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.ops.OpRouter;
import org.json.JSONObject;

import java.lang.reflect.Method;

/**
 * 原厂消息总线（android.os.MessageDispatchManager）。
 *
 * ★ 三方（老汪/小飞/小智）都是靠这条通道驱动播放器的，它不是 AIDL、也不是
 *   PhicommXController。总线上只有 4 个入参：type / subType / arg2 / Parcelable。
 *
 * 为什么全部用反射：
 *   这个类属于斐讯 framework，不在标准 android.jar 里，
 *   编译期根本没有签名可以引用。反射是唯一可行方式，顺带天然兼容缺席场景。
 *
 * 已验证常量（来自小智源码实测）：
 *   type = 4              MSG_TYPE_PLAYER
 *   subType = 1..7        播放动作
 *   arg1 = 64..67         灯光基础参数
 *   type = 33554432       USER_DATA（player → 监听者的回推）
 */
public final class BusAgent {

    public static final int TYPE_PLAYER = 4;
    public static final int TYPE_USER_DATA = 33554432;

    /**
     * 配网开关。**这是小飞配网的原始做法**，从小飞前端
     * {@code js/r1_control.min.js} 里逆出来的：
     *
     * <pre>
     *   sendAction(262144, 1)   // 打开配网
     *   → sendWs({type:"send_message", what:262144, arg1:1})
     *   → 音箱侧 msgcenter 把 Message{what=0x40000, arg1=1} 分发给 NetControl
     *   → NetControl 的 MessageReceiverImpl 命中 `0x40000 -> :sswitch_55`
     *   → packed-switch(arg1) 1 → notifyMsgReceived(1) = MSG_RECV_TURN_ON_WIFI_CONFIG
     *   → WifiConfigModeMgr.turnOnWifiConfigMode()
     *        ├ turnOnWifiConfigLed()   底部白光闪
     *        ├ BleServerMgr.start()    BLE 下发通道
     *        └ setupApHttpServer()     SoftAP + IJetty :8080
     * </pre>
     *
     * ★ 关键点：接收端是**按位域过滤**的（MessageReceiverImpl 的 sparse-switch：
     *   0x100 / 0x8000 / 0x40000 / 0x200000），所以 what 必须恰好是 0x40000，
     *   arg1 = 1 表示开、2 表示关。手工 {@code service call} 拼别的值进不去，已踩过。
     */
    public static final int TYPE_WIFI_CONFIG = 0x40000;   // 262144
    public static final int WIFI_CONFIG_ON = 1;
    public static final int WIFI_CONFIG_OFF = 2;

    // 播放 subType
    public static final int SUB_PLAY_SPECIFIED = 1;
    public static final int SUB_PAUSE = 2;
    public static final int SUB_PLAY = 3;
    public static final int SUB_EXIT = 4;
    public static final int SUB_PREV = 5;
    public static final int SUB_NEXT = 6;
    public static final int SUB_SET_MODE = 7;

    // 灯光 arg1
    public static final int LIGHT_POWER = 64;
    public static final int LIGHT_BRIGHTNESS = 65;
    public static final int LIGHT_SPEED = 66;
    public static final int LIGHT_SCALE = 67;
    public static final int LIGHT_EFFECT = 68;   // 小飞私有扩展
    public static final int LIGHT_COLOR = 70;    // 小飞私有扩展

    private static Method sendMessage;
    private static boolean available = false;
    private static boolean probed = false;

    private BusAgent() { }

    /** 探测总线是否可用。不可用时所有发送返回 false，调用方降级。 */
    public static synchronized boolean available() {
        if (probed) return available;
        probed = true;
        try {
            Class<?> c = Class.forName("android.os.MessageDispatchManager");
            // 三方里见过的重载：sendMessage(int,int,int,Parcelable)
            for (Method m : c.getMethods()) {
                if (!"sendMessage".equals(m.getName())) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 4 && ps[0] == int.class && ps[1] == int.class
                        && ps[2] == int.class) {
                    sendMessage = m;
                    m.setAccessible(true);
                    break;
                }
            }
            available = (sendMessage != null);
        } catch (Throwable t) {
            available = false;
        }
        L.i("总可用=" + available + (sendMessage == null ? "" : " (" + sendMessage + ")"));
        return available;
    }

    /**
     * 发一条总线消息。
     *
     * 三条路依次尝试（前面的成功就不走后面）：
     *   ① IMessageCenterService.sendMsg(type, subType, arg2)
     *      —— 只收三个 int，天然对应我们的参数，且不依赖 Parcelable。
     *         MessageDispatchManager 内部也是把消息转给这个 binder 服务。
     *   ② MessageDispatchManager 若存在实例构造器，用 Context 建一个再调。
     *   ③ 静态方法（某些底包可能是静态的）。
     *
     * ★ 历史坑：早期只走 ③，在实例方法上 getInstance() 拿不到对象，
     *   日志里是 `null receiver`，被误报成"总线不可用"。实测类里根本没有
     *   单例字段，只有 (Context, IMessageCenterService) 构造器。
     *
     * @param type    4 = player
     * @param subType 播放动作（见 SUB_*）
     * @param arg2    备用参数（灯光时为 0）
     * @param obj     Parcelable，播放曲目时为 [{"title":..,"url":..}] 包装；可为 null
     */
    public static boolean send(int type, int subType, int arg2, Object obj) {
        // ① 优先走 IMessageCenterService.sendMsg
        if (obj == null && sendViaService(type, subType, arg2)) return true;
        // ② 退回 MessageDispatchManager 反射
        if (!available()) return false;
        try {
            if (java.lang.reflect.Modifier.isStatic(sendMessage.getModifiers())) {
                sendMessage.invoke(null, type, subType, arg2, obj);
                return true;
            }
            Class<?> c = sendMessage.getDeclaringClass();
            Object target = null;
            try {
                target = c.getMethod("getInstance").invoke(null);
            } catch (Throwable ignore) { }
            if (target == null && centerSvc != null) {
                // 尝试 (Context, IMessageCenterService) 构造器（跳过直接 NPE）
                try {
                    Class<?> ic = Class.forName("android.os.IMessageCenterService");
                    Class<?> ctxCls = Class.forName("android.content.Context");
                    target = c.getConstructor(ctxCls, ic).newInstance(null, centerSvc);
                } catch (Throwable ignore) { }
            }
            if (target == null) return false;
            sendMessage.invoke(target, type, subType, arg2, obj);
            return true;
        } catch (Throwable t) {
            L.w("总线发送失败 type=" + type + " sub=" + subType + " " + t.getMessage());
            return false;
        }
    }

    /** IMessageCenterService 缓存 */
    private static Object centerSvc = null;
    private static Method centerSendMsg = null;
    private static boolean centerProbed = false;
    private static String centerErr = null;

    /**
     * 服务名候选。
     * ★ 实测（bus.diag 枚举 71 个已注册服务）真正叫 `msgcenter`，
     *   其余名字都是当初瞎猜的，留着只是兼容其他底包。
     *   之前因为全是错的，sendMsg 拿不到 binder，日志报 `null receiver`，
     *   被误判成"总线不可用" —— 灯光开关因此长期失效。
     */
    private static final String[] SVC_NAMES = {
            "msgcenter",
            "message_center", "MessageCenter", "messagecenter", "msg_center",
            "IMessageCenter", "message"
    };

    /**
     * 通过 IMessageCenterService.sendMsg(int,int,int) 发消息。
     * 成功返回 true。
     */
    static boolean sendViaService(int type, int subType, int arg2) {
        if (!probeCenter()) return false;
        try {
            centerSendMsg.invoke(centerSvc, type, subType, arg2);
            return true;
        } catch (Throwable t) {
            L.w("中心服务发送失败: " + t.getMessage());
            return false;
        }
    }

    private static synchronized boolean probeCenter() {
        if (centerProbed) return centerSvc != null;
        centerProbed = true;
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method getService = sm.getMethod("getService", String.class);
            Object binder = null;
            for (int i = 0; i < SVC_NAMES.length; i++) {
                binder = getService.invoke(null, SVC_NAMES[i]);
                if (binder != null) {
                    L.i("找到中心服务: " + SVC_NAMES[i]);
                    break;
                }
            }
            if (binder == null) {
                centerErr = "未找到 IMessageCenterService（枚举过 " + SVC_NAMES.length + " 个名字）";
                return false;
            }
            Class<?> stub = Class.forName("android.os.IMessageCenterService$Stub");
            Object iface = stub.getMethod("asInterface", Class.forName("android.os.IBinder"))
                    .invoke(null, binder);
            Class<?> ic = Class.forName("android.os.IMessageCenterService");
            centerSendMsg = ic.getMethod("sendMsg", int.class, int.class, int.class);
            centerSvc = iface;
            L.i("中心服务就绪: " + iface);
            return true;
        } catch (Throwable t) {
            centerErr = t.getClass().getSimpleName() + ": " + t.getMessage();
            L.w("中心服务探测失败: " + centerErr);
            return false;
        }
    }

    /** 诊断用：中心服务状态 */
    public static String centerStatus() {
        boolean ok = probeCenter();
        return (ok ? "OK " : "FAIL ") + (centerErr == null ? "" : centerErr);
    }

    /**
     * 构造 ParcelableUtil.obtain(String) —— 总线唯一认的 Parcelable 包装。
     * 返回 null 表示构造失败（framework 没有这个类），调用方应降级。
     */
    public static Object parcelString(String s) {
        try {
            Class<?> c = Class.forName("android.os.ParcelableUtil");
            Method m = c.getMethod("obtain", String.class);
            return m.invoke(null, s);
        } catch (Throwable t) {
            L.w("ParcelableUtil.obtain 不可用: " + t.getMessage());
            return null;
        }
    }

    /**
     * 诊断：dump MessageDispatchManager 的真实结构。
     *
     * 为什么需要：日志里出现 `总线发送失败 ... null receiver`，
     * 说明 sendMessage 是**实例方法**而 getInstance() 没拿到对象。
     * 这个类不在标准 SDK 里，猜名字不可靠，只能运行时反射枚举。
     *
     * 返回 {ok, constructors[], methods[], fields[], staticMethods[], err}
     */
    public static JSONObject diagnose() {
        JSONObject out = J.obj();
        try {
            Class<?> c = Class.forName("android.os.MessageDispatchManager");
            J.put(out, "class", c.getName());
            J.put(out, "isInterface", c.isInterface());

            // 构造器
            org.json.JSONArray ctors = new org.json.JSONArray();
            java.lang.reflect.Constructor<?>[] cs = c.getDeclaredConstructors();
            for (int i = 0; i < cs.length; i++) {
                ctors.put(cs[i].toGenericString());
            }
            J.put(out, "constructors", ctors);

            // 所有方法 / 字段
            org.json.JSONArray ms = new org.json.JSONArray();
            org.json.JSONArray statics = new org.json.JSONArray();
            Method[] all = c.getDeclaredMethods();
            for (int i = 0; i < all.length; i++) {
                String sig = all[i].toGenericString();
                if (java.lang.reflect.Modifier.isStatic(all[i].getModifiers())) {
                    statics.put(sig);
                }
                if ("sendMessage".equals(all[i].getName())) {
                    ms.put(sig);
                }
            }
            J.put(out, "sendMessageOverloads", ms);
            J.put(out, "staticMethods", statics);

            org.json.JSONArray fs = new org.json.JSONArray();
            java.lang.reflect.Field[] flds = c.getDeclaredFields();
            for (int i = 0; i < flds.length; i++) {
                String s = flds[i].toGenericString();
                boolean isStatic = java.lang.reflect.Modifier.isStatic(flds[i].getModifiers());
                // 静态字段顺手取一下值：单例常叫 INSTANCE / sInstance / sSingleton
                if (isStatic && !flds[i].getType().isPrimitive()) {
                    try {
                        flds[i].setAccessible(true);
                        Object v = flds[i].get(null);
                        s += "  ==> " + (v == null ? "null" : v.getClass().getName() + "@"
                                + Integer.toHexString(System.identityHashCode(v)));
                    } catch (Throwable t) {
                        s += "  ==> <读取失败 " + t.getMessage() + ">";
                    }
                }
                fs.put(s);
            }
            J.put(out, "fields", fs);

            // 额外：Application 里也许能查到已注册的实例
            J.put(out, "contextClass",
                    com.r1.hub.Hub.ctx() == null ? "null" : com.r1.hub.Hub.ctx().getClass().getName());

            // ★ 关键探查：IMessageCenterService 的获取方式
            //   MessageDispatchManager 没有静态单例，但它的构造器要这个 binder 服务。
            //   只要能从 ServiceManager 拿到同名服务，就可以自己 new 一个 manager，
            //   或者直接调它的 sendMessage。
            org.json.JSONArray svc = new org.json.JSONArray();
            try {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                Method getService = sm.getMethod("getService", String.class);
                String[] names = {"message_center", "MessageCenter", "messagecenter",
                        "msg_center", "IMessageCenter"};
                for (int i = 0; i < names.length; i++) {
                    try {
                        Object b = getService.invoke(null, names[i]);
                        svc.put(names[i] + " => " + (b == null ? "null" : b.getClass().getName()));
                    } catch (Throwable t) {
                        svc.put(names[i] + " => ERR " + t.getMessage());
                    }
                }
            } catch (Throwable t) {
                svc.put("ServiceManager ERR " + t.getMessage());
            }
            J.put(out, "services", svc);

            // 也试试 IMessageCenterService.Stub.asInterface
            org.json.JSONArray stubs = new org.json.JSONArray();
            try {
                Class<?> iface = Class.forName("android.os.IMessageCenterService");
                J.put(out, "ifaceClass", iface.getName());
                Method[] im = iface.getDeclaredMethods();
                for (int i = 0; i < im.length; i++) stubs.put(im[i].toGenericString());
            } catch (Throwable t) {
                J.put(out, "ifaceClass", "ERR " + t.getMessage());
            }
            J.put(out, "ifaceMethods", stubs);

            // ★ 服务名猜不到就枚举：listServices() 把所有已注册 binder 列出来，
            //   筛出名字里带 message/msg/center 的，避免再瞎猜。
            org.json.JSONArray listed = new org.json.JSONArray();
            try {
                Class<?> sm = Class.forName("android.os.ServiceManager");
                Method list = sm.getMethod("listServices");
                String[] svcList = (String[]) list.invoke(null);
                int hit = 0;
                for (int i = 0; i < svcList.length; i++) {
                    String n = svcList[i];
                    if (n == null) continue;
                    String low = n.toLowerCase();
                    if (low.indexOf("message") >= 0 || low.indexOf("msg") >= 0
                            || low.indexOf("center") >= 0 || low.indexOf("phicomm") >= 0
                            || low.indexOf("unisound") >= 0) {
                        listed.put(n);
                        hit++;
                    }
                }
                J.put(out, "matchedServices", listed);
                J.put(out, "totalServices", svcList.length);
            } catch (Throwable t) {
                J.put(out, "listErr", t.getMessage());
            }

            J.put(out, "ok", true);
        } catch (Throwable t) {
            J.put(out, "ok", false);
            J.put(out, "err", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        J.put(out, "centerStatus", centerStatus());
        return out;
    }

    /** 播放一首指定曲目：[{"title":..,"url":..}] */
    public static boolean playMusic(String title, String url) {
        JSONObject item = J.obj();
        J.put(item, "title", title == null ? "" : title);
        J.put(item, "url", url == null ? "" : url);
        org.json.JSONArray arr = new org.json.JSONArray();
        arr.put(item);
        Object p = parcelString(arr.toString());
        if (p == null) return false;
        return send(TYPE_PLAYER, SUB_PLAY_SPECIFIED, 0, p);
    }

    /**
     * 打开/关闭配网模式。等价于小飞的 sendAction(262144, 1|2)。
     *
     * <p>打开后：底部白光闪、BLE 广播起来、SoftAP + IJetty :8080 起来，
     * 5 分钟后自动退出（NetControl 内部写死 0x493e0 ms）。
     *
     * <p>⚠ 打开期间**网页控制会断开** —— 这不是 bug，是小飞前端原话：
     * "确定要打开配网模式吗？打开后网页控制将断开！"。
     * 因为 SoftAP 要抢 wlan0，STA 连接必然断。
     */
    public static boolean setWifiConfigMode(boolean on) {
        return send(TYPE_WIFI_CONFIG, on ? WIFI_CONFIG_ON : WIFI_CONFIG_OFF, 0, null);
    }

    /** 挂到路由表：把 bus.* 暴露给客户端，便于真机验证总线可用性 */
    public static void install(OpRouter r) {
        r.register("bus.probe", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                J.put(d, "available", available());
                J.put(d, "method", sendMessage == null ? null : sendMessage.toString());
                J.put(d, "center", centerStatus());
                return J.ok("", d);
            }
        });

        r.register("bus.diag", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return J.ok("", diagnose());
            }
        });

        r.register("bus.send", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int type = args.optInt("type", TYPE_PLAYER);
                int sub = args.optInt("sub", SUB_PLAY);
                int arg2 = args.optInt("arg2", 0);
                String text = args.optString("parcel", null);
                Object obj = text == null ? null : parcelString(text);
                boolean ok = send(type, sub, arg2, obj);
                JSONObject d = J.obj();
                J.put(d, "sent", ok);
                return ok ? J.ok("", d) : J.err("", "E_BUS_UNAVAILABLE");
            }
        });

        // ---- 配网开关：与小飞 sendAction(262144, 1) 完全等价 ----
        r.register("bus.wifi.config", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                // 默认 on=true；传 {"on":false} 关闭
                boolean on = args == null || args.optBoolean("on", true);
                boolean ok = setWifiConfigMode(on);
                JSONObject d = J.obj();
                J.put(d, "sent", ok);
                J.put(d, "on", on);
                J.put(d, "what", TYPE_WIFI_CONFIG);
                J.put(d, "arg1", on ? WIFI_CONFIG_ON : WIFI_CONFIG_OFF);
                if (!ok) return J.err("", "E_BUS_UNAVAILABLE", "总线不可用，配网指令发不出去", d);
                // 把副作用说清楚，客户端不用去查文档
                J.put(d, "note", on ? "已发送。白光闪 + 热点 Phicomm_R1_xxxx 应在 5 秒内出现；"
                                + "打开期间网页控制会断（SoftAP 抢占 wlan0，正常）"
                                : "已发送关闭指令");
                return J.ok("", d);
            }
        });
    }
}
