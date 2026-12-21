package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.ref.Ref;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 外设：蓝牙 + 四种投放（DLNA / AirPlay / MiPlay / 蓝牙服务）。
 *
 * ★ 蓝牙开关的真实情况（bt.diag 实测，2026-11-22）：
 *   BluetoothPlayer 一共 32 个公开方法，**没有 enable()/disable()**
 *   （早期注释里写的这对方法是从别处抄来的，并不存在）。
 *   它只有从 AbsPlayer 继承来的播放类方法 + 扫描/配对/连接 A2DP。
 *   所以开关必须走系统 BluetoothAdapter：
 *     BluetoothAdapter.getDefaultAdapter()
 *       ├ isEnabled()
 *       ├ enable()   —— 系统级，非系统应用调用无效（返回 false）
 *       └ 广播 ACTION_REQUEST_ENABLE —— 正常做法，但要界面配合
 *
 *   在音箱上 Hub 跑在 player 进程里，不是系统应用，
 *   adapter.enable() 会被 SELinux/权限拦下。所以这里如实返回失败并说明，
 *   绝不假装成功 —— 否则用户点了开关以为开了，实际毫无反应。
 *
 * 蓝牙的扫描/配对/连接仍走 BluetoothPlayer（这些方法真实存在）。
 *
 * 投放走原厂 {@code model/ExternalServicePolicy} 与各 Player 的启停；
 * 由于不同底包差异较大，这一层先做成「尽力而为 + 如实回报」：
 *   能调到的就调，调不到返回 E_NO_API 并在 msg 里说明缺哪个方法。
 */
public final class DevAgent {

    private static final String CLS_BT = "com.phicomm.speaker.player.model.BluetoothPlayer";

    private DevAgent() { }

    // ---------------- 蓝牙 ----------------

    /** 取 BluetoothPlayer 实例：EasyPlayer.mBluetoothPlayer */
    public static Object bt() {
        Object easy = PCtl.easyPlayer();
        if (easy == null) return null;
        Object b = Ref.get(easy, "mBluetoothPlayer");
        if (b != null) return b;
        // 兜底：自己 new（需要 Context）
        Class<?> c = Ref.cls(CLS_BT);
        Object ctx = Volume.ContextHolder.get();
        if (c == null || ctx == null) return null;
        try {
            java.lang.reflect.Constructor<?> ctor =
                    c.getDeclaredConstructor(Class.forName("android.content.Context"));
            ctor.setAccessible(true);
            return ctor.newInstance(ctx);
        } catch (Throwable t) {
            L.w("实例化 BluetoothPlayer 失败: " + t.getMessage());
            return null;
        }
    }

    /**
     * 开/关蓝牙。
     *
     * ★ 判据只能看**最终真实状态**，不能看返回值。
     *   踩过：enable() 返回 true 但 disable() 被系统静默拒绝，
     *   当时用"没抛异常就算成功"，结果 UI 显示已关闭、实际还开着。
     *
     * 做法：调用后短暂轮询 isEnabled()，直到达到目标态或超时。
     *   蓝牙状态机切换有延迟（约 0.5~2 秒），必须给它时间。
     */
    public static boolean btEnable(boolean on) {
        Object ad = btAdapter();
        if (ad == null) {
            L.w("蓝牙开关失败：BluetoothAdapter 不可用");
            return false;
        }
        if (btIsEnabled() == on) return true;

        String[] names = on
                ? new String[]{"enable", "enableNoAutoConnect"}
                : new String[]{"disable", "disableNoAutoConnect"};
        for (int i = 0; i < names.length; i++) {
            Ref.clearError();
            try {
                Ref.call(ad, names[i]);
            } catch (Throwable ignore) { }
        }

        // 轮询真实状态（最长 8 秒）
        // ★ 首次开蓝牙要等 HCI 栈初始化，实测可到 4~6 秒；
        //   早期只等 3 秒，冷启动时第一下总失败，误报"被系统拒绝"。
        for (int i = 0; i < 40; i++) {
            if (btIsEnabled() == on) return true;
            try { Thread.sleep(200); } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        boolean now = btIsEnabled();
        if (now != on) {
            L.w("蓝牙未能切换到 " + (on ? "开" : "关") + "（当前 " + (now ? "开" : "关")
                    + "）—— 非系统应用可能被拦");
        }
        return now == on;
    }

    /** 取系统蓝牙适配器 */
    private static Object btAdapter() {
        try {
            Class<?> c = Class.forName("android.bluetooth.BluetoothAdapter");
            return c.getMethod("getDefaultAdapter").invoke(null);
        } catch (Throwable t) {
            L.w("BluetoothAdapter 取不到: " + t.getMessage());
            return null;
        }
    }

    /** 蓝牙是否已开启（以系统 Adapter 为准，比 getScanMode 可靠） */
    public static boolean btIsEnabled() {
        Object ad = btAdapter();
        if (ad == null) return false;
        Object r = Ref.call(ad, "isEnabled");
        return r instanceof Boolean && ((Boolean) r).booleanValue();
    }

    /** 设备清单：{mac,name,paired,connected,type} */
    public static JSONArray btList() {
        JSONArray arr = new JSONArray();
        Object b = bt();
        if (b == null) return arr;

        java.util.HashSet<String> connected = new java.util.HashSet<String>();
        Object conn = Ref.call(b, "getA2dpConnectedDevice");
        Object connSink = Ref.call(b, "getA2dpSinkConnectedDevice");
        collectMacs(conn, connected);
        collectMacs(connSink, connected);

        // getDevices() 返回 HashMap<mac, Map>
        Object devices = Ref.call(b, "getDevices");
        if (devices instanceof HashMap) {
            HashMap<?, ?> m = (HashMap<?, ?>) devices;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                JSONObject o = toDevice(e.getKey(), e.getValue(), connected.contains(
                        String.valueOf(e.getKey())));
                if (o != null) arr.put(o);
            }
        }
        // 已配对但不在 getDevices 里的也补上
        Object bonded = Ref.call(b, "getBondedDevices");
        if (bonded instanceof List) {
            for (Object d : (List<?>) bonded) {
                String mac = (String) Ref.call(d, "getAddress");
                if (mac == null || hasMac(arr, mac)) continue;
                JSONObject o = J.obj();
                J.put(o, "mac", mac);
                J.put(o, "name", String.valueOf(Ref.call(d, "getName")));
                J.put(o, "paired", true);
                J.put(o, "connected", connected.contains(mac));
                arr.put(o);
            }
        }
        return arr;
    }

    private static void collectMacs(Object list, java.util.Set<String> out) {
        if (!(list instanceof List)) return;
        for (Object d : (List<?>) list) {
            String mac = (String) Ref.call(d, "getAddress");
            if (mac != null) out.add(mac);
        }
    }

    private static boolean hasMac(JSONArray arr, String mac) {
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && mac.equals(o.optString("mac"))) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static JSONObject toDevice(Object mac, Object info, boolean connected) {
        if (mac == null) return null;
        JSONObject o = J.obj();
        J.put(o, "mac", String.valueOf(mac));
        String name = null;
        boolean paired = false;
        if (info instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) info;
            Object n = m.containsKey("name") ? m.get("name") : m.get("Name");
            if (n != null) name = String.valueOf(n);
            Object p = m.containsKey("paired") ? m.get("paired") : m.get("Paired");
            paired = p instanceof Boolean && ((Boolean) p).booleanValue();
        }
        if (name == null) name = String.valueOf(info);
        J.put(o, "name", name);
        J.put(o, "paired", paired);
        J.put(o, "connected", connected);
        return o;
    }

    // ---------------- 投放 ----------------

    private static final String[] CAST_FIELDS = {
            "mDlnaPlayer", "mAirPortPlayer", "mMiPlayPlayer"
    };

    /** 投放服务概览：拿不到的写 unknown，不猜 */
    public static JSONObject castState() {
        JSONObject d = J.obj();
        Object easy = PCtl.easyPlayer();
        if (easy == null) {
            J.put(d, "available", false);
            return d;
        }
        J.put(d, "available", true);
        for (int i = 0; i < CAST_FIELDS.length; i++) {
            Object p = Ref.get(easy, CAST_FIELDS[i]);
            String key = CAST_FIELDS[i].substring(1).replace("Player", "").toLowerCase();
            J.put(d, key, p != null);
        }
        /* MiPlay 单独报：原厂 mMiPlayPlayer 恒为 null（底包没实现），
         * 但我们已经自己创建了实例并挂回该字段，
         * 所以这里用 MiPlay.get(false) 的真实状态，而不是字段是否为 null。 */
        JSONObject mp = MiPlay.state();
        J.put(d, "miplay", mp.optBoolean("instantiated", false));
        J.put(d, "miplayActive", mp.optBoolean("active", false));
        return d;
    }

    /**
     * 开关投放服务。
     * 各底包方法名不统一，按候选列表逐个试，成功即止。
     */
    public static boolean setCast(String kind, boolean on) {
        Object easy = PCtl.easyPlayer();
        if (easy == null) return false;

        Object target = null;
        String field;
        if ("dlna".equals(kind)) field = "mDlnaPlayer";
        else if ("airplay".equals(kind)) field = "mAirPortPlayer";
        else if ("miplay".equals(kind)) field = "mMiPlayPlayer";
        else return false;

        target = Ref.get(easy, field);
        if (target == null) {
            L.w("投放实例不存在: " + field);
            return false;
        }

        // RemotePlayer 同时存在 start()/stop()（控制播放）与 startServer()/stopServer()（启停投放服务）。
        // 必须优先调用 startServer/stopServer，避免误调播放接口并返回虚假成功导致 AirPlay/DLNA 未真正启动。
        String[] startNames = {"startServer", "start", "connect", "connectRemoteService"};
        String[] stopNames = {"stopServer", "stop", "disconnect", "disconnectRemoteService"};
        String[] names = on ? startNames : stopNames;

        for (int i = 0; i < names.length; i++) {
            Ref.clearError();
            Object r = Ref.call(target, names[i]);
            if (r != null || Ref.lastError().isEmpty()) {
                L.i("投放开关已执行: " + kind + " -> " + names[i]);
                return true;
            }
        }
        L.w("投放开关无可用方法: " + kind + " " + Ref.lastError());
        return false;
    }

    // ---------------- op 注册 ----------------

    public static void install(OpRouter r) {
        r.register("bt.enable", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                boolean on = args.optBoolean("on", true);
                if (btEnable(on)) return J.ok("");
                return J.err("", "E_NO_BT", "蓝牙模块不可用");
            }
        });

        // 诊断：蓝牙对象到底有没有、有哪些方法
        // 排查「bt.list 说 available:true，bt.enable 却失败」这种自相矛盾时用
        r.register("bt.diag", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                Object b = bt();
                J.put(d, "instance", b == null ? "null" : b.getClass().getName());
                Object easy = PCtl.easyPlayer();
                J.put(d, "easyPlayer", easy == null ? "null" : easy.getClass().getName());
                if (b != null) {
                    java.lang.reflect.Method[] ms = b.getClass().getMethods();
                    JSONArray names = new JSONArray();
                    for (int i = 0; i < ms.length; i++) {
                        String n = ms[i].getName();
                        if (n.indexOf("enable") >= 0 || n.indexOf("isable") >= 0
                                || n.indexOf("Scan") >= 0 || n.indexOf("Bluetooth") >= 0
                                || n.indexOf("State") >= 0 || n.indexOf("open") >= 0) {
                            names.put(ms[i].toGenericString());
                        }
                    }
                    J.put(d, "relevantMethods", names);
                    J.put(d, "methodCount", ms.length);
                }
                Object ad = btAdapter();
                J.put(d, "adapter", ad == null ? "null" : ad.getClass().getName());
                J.put(d, "adapterEnabled", btIsEnabled());
                return J.ok("", d);
            }
        });

        r.register("bt.list", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                Object b = bt();
                J.put(d, "available", b != null);
                J.put(d, "devices", btList());
                J.put(d, "enabled", btIsEnabled());
                return J.ok("", d);
            }
        });

        r.register("bt.scan.start", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                Object b = bt();
                if (b == null) return J.err("", "E_NO_BT", "蓝牙模块不可用");
                return Ref.callBool(b, "StartScan") ? J.ok("")
                        : J.err("", "E_NO_API", "StartScan 失败");
            }
        });

        r.register("bt.scan.stop", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                Object b = bt();
                if (b == null) return J.err("", "E_NO_BT", "蓝牙模块不可用");
                return Ref.callBool(b, "StopScan") ? J.ok("")
                        : J.err("", "E_NO_API", "StopScan 失败");
            }
        });

        r.register("bt.pair", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String mac = args.optString("mac", "");
                if (mac.isEmpty()) return J.err("", "E_BAD_ARG", "缺少 mac");
                Object b = bt();
                if (b == null) return J.err("", "E_NO_BT", "蓝牙模块不可用");
                return Ref.callBool(b, "createBond", mac) ? J.ok("")
                        : J.err("", "E_NO_API", "配对失败");
            }
        });

        r.register("bt.connect", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String mac = args.optString("mac", "");
                if (mac.isEmpty()) return J.err("", "E_BAD_ARG", "缺少 mac");
                boolean sink = args.optBoolean("sink", false);
                Object b = bt();
                if (b == null) return J.err("", "E_NO_BT", "蓝牙模块不可用");
                String m = sink ? "Connect_A2dpSink_Device" : "Connect_A2dp_Device";
                return Ref.callBool(b, m, mac) ? J.ok("")
                        : J.err("", "E_NO_API", "连接失败");
            }
        });

        r.register("bt.disconnect", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String mac = args.optString("mac", "");
                Object b = bt();
                if (b == null) return J.err("", "E_NO_BT", "蓝牙模块不可用");
                // mac 为空时断开当前会话
                if (mac.isEmpty()) {
                    Ref.call(b, "disconnectSession");
                    return J.ok("");
                }
                boolean sink = args.optBoolean("sink", false);
                String m = sink ? "Disconnect_A2dpSink_Device" : "Disconnect_A2dp_Device";
                return Ref.callBool(b, m, mac) ? J.ok("")
                        : J.err("", "E_NO_API", "断开失败");
            }
        });

        // 投放
        r.register("cast.state", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return J.ok("", castState());
            }
        });

        /* cast.miplay 单独处理：走我们自己的 MiPlay 服务实现，
         * 而不是 setCast()（那条路依赖 EasyPlayer.mMiPlayPlayer，
         * 原厂底包里这个字段永远是 null —— 实测 cast.state 的 miplay=false）。 */
        r.register("cast.miplay", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                boolean on = args.optBoolean("on", true);
                if (MiPlay.setOpen(on)) return J.ok("");
                return J.err("", "E_NO_API", "MiPlay 服务启动失败：" + MiPlay.lastError());
            }
        });

        for (final String kind : new String[]{"dlna", "airplay"}) {
            r.register("cast." + kind, new OpRouter.Handler() {
                @Override
                public JSONObject handle(String op, JSONObject args) {
                    boolean on = args.optBoolean("on", true);
                    if (setCast(kind, on)) return J.ok("");
                    return J.err("", "E_NO_API", kind + " 开关失败（该底包方法名不匹配）");
                }
            });
        }

        /* ============================================================
         * MiPlay 妙播（照小飞 r1_control 的「MiPlay设置」全套复刻）
         * ------------------------------------------------------------
         * 小飞用的是一组 WS 消息类型（不是 send_message），
         * 整个 MiPlay 扩展是小飞自己加在 player 侧的，指令表：
         *
         *   Set_MiPlay_Open         {open:true|false}          服务开关
         *   Set_MiPlay_Channel      {mode:0|1|2}               声道：0立体声/1仅左/2仅右
         *   Set_MiPlay_Sync_Delay   {sync_delay_ms:-500..500}  同步补偿（正值晚播）
         *   Set_MiPlay_Tuning       {queue_target_ms}          队列水位
         *   Set_MiPlay_Group        {role, peer}               组队：role 0=单机
         *   Set_MiPlay_Group_Auto   （无参）                   一键组队（自动发现副机）
         *   Get_MiPlay_Diag         （无参）                   本机诊断
         *   Get_Lan_Devices         （无参）                   局域网音箱发现
         *
         * ★ 这些能力宿主是 **player 进程里的 MiPlay 播放器实例**，
         *   本 Hub 就住在 player 里，所以走 PCtl.easyPlayer() 拿实例后
         *   反射调用；方法名按小飞消息名去掉 Set_/Get_ 前缀、
         *   转成驼峰做候选（如 Set_MiPlay_Open → setMiPlayOpen）。
         *   都调不通就如实回 E_NO_API，不假装成功。
         * ============================================================ */
        r.register("cast.miplay.open", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                boolean on = args.optBoolean("on", true);
                JSONObject d = J.obj();
                J.put(d, "open", Boolean.valueOf(on));
                if (MiPlay.setOpen(on)) return J.ok("", d);
                return J.err("", "E_NO_API",
                        "MiPlay 服务启动失败：" + MiPlay.lastError(), d);
            }
        });

        /* MiPlayHost 内部字段快照 —— 开关不生效时用它定位卡在哪一步。
         * 排查完可以保留：它只读状态，不产生副作用，长期有用。 */
        r.register("cast.miplay.host", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return J.ok("", MiPlay.hostState());
            }
        });

        r.register("cast.miplay.channel", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int mode = args.optInt("mode", 0);
                if (mode < 0 || mode > 2) {
                    return J.err("", "E_BAD_ARG", "mode 只能是 0(立体声)/1(仅左)/2(仅右)");
                }
                JSONObject d = J.obj();
                J.put(d, "mode", Integer.valueOf(mode));
                if (MiPlay.setChannel(mode)) return J.ok("", d);
                return J.err("", "E_NO_API", "声道切换失败：" + MiPlay.lastError(), d);
            }
        });

        r.register("cast.miplay.sync", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int ms = args.optInt("ms", 0);
                if (ms < -500 || ms > 500) {
                    return J.err("", "E_BAD_ARG", "同步补偿需在 -500 ~ 500 毫秒之间");
                }
                JSONObject d = J.obj();
                J.put(d, "sync_delay_ms", Integer.valueOf(ms));
                J.put(d, "note", "正值晚播，负值早播；以听感判断");
                JSONObject r = MiPlay.setSyncDelay(ms);
                J.put(d, "confirmed", r.opt("confirmed"));
                if (r.optBoolean("ok", false)) return J.ok("", d);
                return J.err("", "E_NO_API",
                        (String) r.optString("note", "同步补偿失败"), d);
            }
        });

        r.register("cast.miplay.diag", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                /* 走 MiPlayHost.getMiPlayDiag()（小飞中控面板用同一个接口），
                 * 它返回的是服务内部真实诊断，不是我们拼的。 */
                return J.ok("", MiPlay.diag());
            }
        });

        /* 组队 / 发现：小飞是小智以外的私有扩展，宿主可能没有，
         * 这里只暴露"能不能用"，不做伪实现。 */
        r.register("cast.miplay.lanDevices", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                /* MiPlayHost.discoverLanDevices() —— 小飞的"一键组队/自动发现副机"就是它 */
                JSONObject d = MiPlay.discover();
                if (!d.optBoolean("ok", false)) {
                    return J.err("", "E_NO_API",
                            (String) d.optString("note", "局域网发现失败"), d);
                }
                return J.ok("", d);
            }
        });
    }

}
