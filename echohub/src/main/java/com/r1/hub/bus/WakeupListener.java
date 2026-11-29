package com.r1.hub.bus;

import com.r1.hub.L;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * 总线唤醒监听 —— 读「设备上真正在用的唤醒词」。
 *
 * <p>这不是我们的发明，是<b>从小智 {@code WakeupBridge} 原样搬来的</b>已验证做法。
 * 小智的注释里写得很清楚：R1 出厂固件里本来就跑着一套云知声四麦唤醒引擎
 * （宿主进程 {@code com.phicomm.speaker.device}，native 库 {@code libus4.so}
 * 在 /system/lib 里，不在任何 APK 内 ⇒ <b>无法移植</b>）。
 * 与其自己再跑一遍 KWS 抢麦，不如「搭车」：原厂引擎每识别到唤醒词，
 * 就往 msgcenter 总线上投一条 {@code type=33554432} 的事件。</p>
 *
 * <p>总线上抓到的真实样本（小智注释里的原文）：</p>
 * <pre>
 *   [bus33554432] what=33554432 arg1=3 arg2=-1
 *     val={"data":{"wakeupWord":"小讯小讯","wakeupType":1},
 *          "from":"unisound","key":"wakeup",
 *          "msgId":"3e2dd4bf-5945-40cc-a7b1-a553f9e5282e"}
 * </pre>
 *
 * <h3>三个必须踩准的细节（小智踩过、注释里也写了）</h3>
 * <ol>
 *   <li><b>接口名是内部类</b>：{@code android.os.MessageDispatchManager$MessageReceiver}。
 *       写成顶层 {@code android.os.IMessageReceiver} 会 ClassNotFoundException
 *       （隐藏 API 被 @hide 从公开 SDK 抹掉了）。</li>
 *   <li><b>不要硬编码 registerMessageReceiver 的签名</b>：遍历 getMethods()，
 *       用 {@code pt[0].isAssignableFrom(iface)} 动态校验参数类型，
 *       因为不同 ROM 的参数顺序可能是 (receiver, mask) 或 (mask, receiver)。</li>
 *   <li><b>InvocationHandler 不能给原始类型返回 null</b>：系统会对代理调 equals()，
 *       返回 null 会让 MessageDispatchManager 拆箱 boolean 时 NPE
 *       （小智的旧 probe APK 正是死在这行）。</li>
 * </ol>
 *
 * <p>普通 APK（非 system 签名、无 root）也能注册成功 —— R1 ROM 对 msgcenter
 * 没做签名校验，小智实测 8 个 type 全部 REGISTERED。</p>
 */
public final class WakeupListener {

    /** 唤醒事件所在的 msgcenter type（小智实测值） */
    public static final int TYPE_WAKEUP = 33554432;

    /** 回调：word 是原厂引擎上报的唤醒词 */
    public interface OnWakeup {
        void onWakeup(String word);
    }

    private final Object ctx;
    private final OnWakeup cb;

    private Object receiverProxy;
    private volatile boolean registered;

    public WakeupListener(Object ctx, OnWakeup cb) {
        this.ctx = ctx;
        this.cb = cb;
    }

    public boolean isRegistered() { return registered; }

    /** 注册到 msgcenter 总线；失败返回 false，调用方据此如实上报"读不到" */
    public boolean register() {
        if (registered) return true;
        if (ctx == null) {
            L.w("WakeupListener: 没有 Context");
            return false;
        }
        try {
            Object mgr = ctx.getClass().getMethod("getSystemService", String.class)
                    .invoke(ctx, "msgcenter");
            if (mgr == null) {
                L.w("WakeupListener: msgcenter 服务为 null");
                return false;
            }
            Class<?> mgrCls = mgr.getClass();

            // ---- 找 receiver 接口（按可能性排序）----
            Class<?> iface = null;
            String[] names = {
                    "android.os.MessageDispatchManager$MessageReceiver",  // 实测可用
                    "android.os.IMessageReceiver",
                    "android.os.MessageDispatchManager$IReceiver"
            };
            for (int i = 0; i < names.length; i++) {
                try {
                    iface = Class.forName(names[i]);
                    L.i("WakeupListener: receiver 接口 = " + names[i]);
                    break;
                } catch (Throwable ignore) { }
            }
            if (iface == null) {
                iface = guessIface(mgrCls.getMethods());
                if (iface != null) L.i("WakeupListener: 签名反查接口 = " + iface.getName());
            }
            if (iface == null) {
                L.w("WakeupListener: 找不到 receiver 接口");
                return false;
            }

            final Class<?> fi = iface;
            receiverProxy = Proxy.newProxyInstance(
                    fi.getClassLoader(),
                    new Class<?>[]{fi},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            String n = method.getName();
                            try {
                                if ("notifyMsg".equals(n) || "sendMessage".equals(n)
                                        || "onMessage".equals(n)) {
                                    handle(method, args);
                                    return def(method.getReturnType());
                                }
                                // ★ 坑 3：这几个必须返回合理值，返回 null 会 NPE
                                if ("equals".equals(n)) {
                                    return Boolean.valueOf(proxy == (args != null && args.length > 0 ? args[0] : null));
                                }
                                if ("hashCode".equals(n)) return Integer.valueOf(System.identityHashCode(proxy));
                                if ("toString".equals(n)) return "R1WakeupReceiver@" + Integer.toHexString(System.identityHashCode(proxy));
                                if ("asBinder".equals(n)) return null;
                            } catch (Throwable t) {
                                L.w("WakeupListener 回调异常: " + t);
                            }
                            return def(method.getReturnType());
                        }
                    });

            // ---- 注册：动态找 2 参数的那个 registerMessageReceiver ----
            // ★ 参数顺序因 ROM 而异，必须按**位置**判断谁收 receiver：
            //   某位置上的形参类型「能接受」我们的代理，那个位置就放 receiver，
            //   另一个位置放 type 掩码。
            //   踩过：把 maskPos 写反 → IllegalArgumentException
            //   "argument 1 has type ...MessageReceiver, got java.lang.Integer"。
            Method reg = null;
            int rxPos = -1;
            Method[] ms = mgrCls.getMethods();
            for (int i = 0; i < ms.length; i++) {
                if (!"registerMessageReceiver".equals(ms[i].getName())) continue;
                Class<?>[] pt = ms[i].getParameterTypes();
                if (pt.length != 2) continue;
                if (pt[0].isAssignableFrom(fi)) { reg = ms[i]; rxPos = 0; break; }
                if (pt[1].isAssignableFrom(fi)) { reg = ms[i]; rxPos = 1; break; }
            }
            if (reg == null) {
                L.w("WakeupListener: 找不到 registerMessageReceiver(receiver, mask)");
                return false;
            }
            reg.setAccessible(true);
            Object[] a = new Object[2];
            a[rxPos] = receiverProxy;                 // 接口类型的位置
            a[1 - rxPos] = Integer.valueOf(TYPE_WAKEUP);   // 另一个位置放掩码
            Object r = reg.invoke(mgr, a);
            registered = true;
            L.i("WakeupListener: 注册成功 type=" + TYPE_WAKEUP
                    + " ret=" + r + " sig=" + reg);
            return true;
        } catch (Throwable t) {
            L.w("WakeupListener 注册失败: " + t);
            return false;
        }
    }

    /** 从解析后的消息里抠唤醒词 */
    private void handle(Method m, Object[] args) {
        String word = null;
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                String w = extract(args[i]);
                if (w != null && w.length() > 0) { word = w; break; }
            }
        }
        if (word == null || word.length() == 0) return;   // 不是唤醒事件
        L.i("WakeupListener: 抓到唤醒词 = " + word);
        try {
            if (cb != null) cb.onWakeup(word);
        } catch (Throwable t) {
            L.w("onWakeup 回调失败: " + t);
        }
    }

    /** 从任意对象里找 "wakeupWord" 字段（Object/Parcelable/JSON/Map 都试一遍） */
    private static String extract(Object o) {
        if (o == null) return null;
        // 字符串里直接含 wakeupWord= 的情形（toString 兜底）
        String ts;
        try {
            ts = String.valueOf(o);
        } catch (Throwable t) {
            return null;
        }
        if (ts == null || ts.indexOf("wakeup") < 0) return null;
        int k = ts.indexOf("wakeupWord");
        if (k < 0) k = ts.indexOf("wakeupword");
        if (k < 0) return null;
        // 形如 "wakeupWord":"小讯小讯"  或  wakeupWord=小讯小讯
        int c = ts.indexOf(':', k);
        if (c < 0) c = ts.indexOf('=', k);
        if (c < 0) return null;
        int p = c + 1;
        while (p < ts.length() && (ts.charAt(p) == ' ' || ts.charAt(p) == '"')) p++;
        int e = p;
        while (e < ts.length()) {
            char ch = ts.charAt(e);
            if (ch == '"' || ch == ',' || ch == '}' || ch == ' ') break;
            e++;
        }
        if (e <= p) return null;
        return ts.substring(p, e);
    }

    /** 从方法签名反查 receiver 接口类型 */
    private static Class<?> guessIface(Method[] methods) {
        for (int i = 0; i < methods.length; i++) {
            if (!"registerMessageReceiver".equals(methods[i].getName())) continue;
            Class<?>[] pt = methods[i].getParameterTypes();
            for (int k = 0; k < pt.length; k++) {
                if (pt[k].isInterface()) return pt[k];
            }
        }
        return null;
    }

    /** 原始类型的默认值（返回 null 会拆箱 NPE） */
    private static Object def(Class<?> t) {
        if (t == void.class) return null;
        if (t == boolean.class) return Boolean.FALSE;
        if (t == int.class) return Integer.valueOf(0);
        if (t == long.class) return Long.valueOf(0L);
        if (t == byte.class) return Byte.valueOf((byte) 0);
        if (t == short.class) return Short.valueOf((short) 0);
        if (t == char.class) return Character.valueOf('\0');
        if (t == float.class) return Float.valueOf(0f);
        if (t == double.class) return Double.valueOf(0D);
        return null;
    }
}
