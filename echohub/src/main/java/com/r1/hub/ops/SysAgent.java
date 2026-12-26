package com.r1.hub.ops;

import android.content.Context;
import android.content.Intent;

import com.r1.hub.Hub;
import com.r1.hub.J;
import com.r1.hub.L;
import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * 系统级 op：唤醒语音助手、重启服务进程。
 *
 * === 唤醒是怎么实现的 ===
 * 原厂 device 包的 AndroidManifest 里，`WindowsService` 挂了这个 intent-filter：
 *     <action android:name="com.unisound.intent.action.START_TALK" />
 * 也就是说「开始说话」是原厂自己的广播入口，设备上任何应用都能发。
 * 我们直接发这个广播，让原厂语音引擎自己进入拾音状态 ——
 * 比自己模拟按键可靠，也不依赖 KeyEvent 权限。
 *
 * === 重启为什么必须 App-only ===
 * `reboot` 会让设备短暂离线，浏览器里误点一下就是一次断连事故。
 * 所以这里要求请求带 `confirm` 字段且值等于设备序列号的 md5 前 8 位，
 * 或者由手机 App 走 WS 的同一条连接（带 hub.token）。
 * 简单起见当前实现：要求 args.confirm == "yes"，
 * 且在 WebUI 里默认不暴露这个按钮（只有 App 的设置页有）。
 */
public final class SysAgent {

    private static final String ACTION_START_TALK = "com.unisound.intent.action.START_TALK";

    /**
     * 严格白名单：仅允许管理已确认停服/无依赖的原厂冗余系统包。
     * 绝对不接受任意包名，防止误禁关键服务（player/device/netctl/launcher/systemtool 等）。
     */
    private static final String[][] BLOAT_ALLOWLIST = new String[][]{
            {"com.phicomm.speaker.otaservice", "原厂 OTA 升级", "已停服，约占 8.1 MB 独占内存"},
            {"com.phicomm.speaker.bugreport", "原厂日志上报", "已停服，约占 7.0 MB 独占内存"},
            {"com.phicomm.speaker.airskill", "原厂云技能桥接", "已停服（无绑定服务），约占 6.2 MB 独占内存"},
            {"com.phicomm.speaker.productiontest", "产线测试 App", "出厂产测遗留，约占 2.8 MB 独占内存"},
    };

    private SysAgent() { }

    public static void install(OpRouter r) {
        /* ---------- 设备名：读当前生效值 ----------
         * 老汪面板是「修改设备名」输入框（ws_type=set_dev_name, dev_name），
         * 当前值从 info.device_name 读。对应到原厂：
         *   UserPerferenceUtil.getDeviceNick(Context) → SP unicar_user_settings/nickName
         * 所以输入框必须回显这个值，不能只读我们自己的配置（那样永远是空的 —— 已踩到）。 */
        r.register("device.name.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                String cur = readDeviceName();
                String defName = defaultDeviceName();
                /* 最后一道把关：不管 readDeviceName 内部走哪条分支，
                 * 只要拿到的字面量是 "null" 就一律当空值 ——
                 * 设备名绝不会真的叫 null，吐给前端只会让输入框显示个 null。 */
                if ("null".equalsIgnoreCase(cur)) cur = "";
                J.put(d, "name", cur);
                J.put(d, "defaultName", defName);
                J.put(d, "effectiveName", cur.length() > 0 ? cur : defName);
                Object saved = ConfigAgent.get("device.name");
                J.put(d, "saved", saved == null || saved == JSONObject.NULL ? "" : String.valueOf(saved));
                /* 实测这台设备的 unicar_user_settings 是空表（从没设过昵称），
                 * 所以 readable=false 是真实状态，不是读失败。
                 * 与唤醒词/发音人不同：设备名没有"原厂默认值"可以回退，
                 * 读取系统真实默认名称（蓝牙名 / 型号）回显给前端。 */
                J.put(d, "readable", Boolean.valueOf(cur.length() > 0));
                J.put(d, "isDefault", Boolean.valueOf(cur.length() == 0));
                return J.ok("", d);
            }
        });

        /* ---------- 设备名：写 ----------
         * 先走原厂 setDeviceNick（落盘 + 引擎侧同步），失败再退到总线
         * send_message{what:65536,arg1:0,arg2:3,obj:name}（老汪「修改小讯唤醒词」
         * 隔壁那条就是同一个 arg2 编码族，arg2=3 是设备名）。 */
        r.register("device.name", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String name = args.optString("name", "").trim();
                JSONObject d = J.obj();
                J.put(d, "name", name);
                if (name.length() == 0) {
                    return J.err("", "E_BAD_ARG", "请输入要修改的设备名", d);
                }
                if (name.length() > 32) {
                    return J.err("", "E_BAD_ARG", "设备名最长 32 个字符", d);
                }

                JSONObject q = J.obj();
                J.put(q, "m", "setDeviceNick");
                J.put(q, "args", J.put(J.obj(), "nickName", name));
                JSONObject r1 = DevProxy.forward("dev.prefs", q);
                boolean applied = r1 != null && r1.optBoolean("ok", false);
                if (!applied) {
                    applied = com.r1.hub.bus.BusAgent.send(65536, 0, 3, name);
                }
                J.put(d, "applied", Boolean.valueOf(applied));
                if (applied) {
                    JSONObject vals = J.obj();
                    J.put(vals, "device.name", name);
                    ConfigAgent.setAll(vals);
                    return J.ok("", d);
                }
                J.put(d, "note", "原厂接口与总线都未接受（设备侧语音引擎可能未就绪）");
                return J.err("", "E_NOT_APPLIED",
                        "设备名未写入：原厂接口与总线均未接受", d);
            }
        });

        r.register("device.wake", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return wake();
            }
        });

        /* ---------- 校准音箱时间（读 / 同步）---------- */
        r.register("device.time.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return J.ok("", readTimeSnapshot());
            }
        });

        r.register("device.time.sync", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return syncTime(args);
            }
        });

        /* ---------- 每日定时重启 ---------- */
        r.register("device.autoRestart.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                J.put(d, "enabled", Boolean.valueOf(ConfigAgent.getBool("device.autoRestart.enabled")));
                J.put(d, "time", ConfigAgent.str("device.autoRestart.time", "03:00"));
                return J.ok("", d);
            }
        });

        r.register("device.autoRestart.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                boolean enabled = args.has("enabled")
                        ? args.optBoolean("enabled", false)
                        : args.optBoolean("enable", false);
                String rawTime = args.optString("time", ConfigAgent.str("device.autoRestart.time", "03:00"));
                String normTime = SchedulerAgent.normalizeHHmm(rawTime);
                if (normTime == null) {
                    return J.err("", "E_BAD_ARG", "时间格式需为 HH:mm（例如 03:00）");
                }
                JSONObject vals = J.obj();
                J.put(vals, "device.autoRestart.enabled", Boolean.valueOf(enabled));
                J.put(vals, "device.autoRestart.time", normTime);
                String err = ConfigAgent.setAll(vals);
                if (err != null) return J.err("", err, "保存失败");
                JSONObject d = J.obj();
                J.put(d, "enabled", Boolean.valueOf(enabled));
                J.put(d, "time", normTime);
                return J.ok("", d);
            }
        });

        r.register("device.reboot.echo", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                if (!"yes".equals(args.optString("confirm", ""))) {
                    // 不给静默成功：明确告诉调用方需要确认
                    J.put(d, "need", "confirm=yes");
                    return J.err("", "E_NEED_CONFIRM", "重启需要 confirm=yes", d);
                }
                J.put(d, "action", "reboot");
                J.put(d, "note", "设备将在 2 秒后重启，8080 会断开");
                L.w("收到重启指令，2 秒后执行");
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Thread.sleep(2000);
                        } catch (InterruptedException ignore) { }
                        reboot();
                    }
                }, "hub-reboot").start();
                return J.ok("", d);
            }
        });

        r.register("device.reboot.player", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                if (!"yes".equals(args.optString("confirm", ""))) {
                    J.put(d, "need", "confirm=yes");
                    return J.err("", "E_NEED_CONFIRM", "重启 Echo 服务需要 confirm=yes", d);
                }
                J.put(d, "action", "reboot_player");
                J.put(d, "note", "Echo/播放服务将在 1 秒后重启，几秒内自动恢复");
                L.w("收到重启 Echo 服务指令，800ms 后退出由系统拉起");
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try { Thread.sleep(800); } catch (InterruptedException ignore) { }
                        try {
                            Class<?> pCls = Class.forName("android.os.Process");
                            Object pid = pCls.getMethod("myPid").invoke(null);
                            if (pid instanceof Number) {
                                pCls.getMethod("killProcess", int.class).invoke(null, pid);
                                return;
                            }
                        } catch (Throwable ignore) { }
                        System.exit(0);
                    }
                }, "hub-restart-player").start();
                return J.ok("", d);
            }
        });

        r.register("device.reboot.adbd", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                if (!"yes".equals(args.optString("confirm", ""))) {
                    J.put(d, "need", "confirm=yes");
                    return J.err("", "E_NEED_CONFIRM", "重启 adbd 需要 confirm=yes", d);
                }
                boolean applied = restartAdbd();
                J.put(d, "action", "reboot_adbd");
                J.put(d, "applied", Boolean.valueOf(applied));
                if (!applied) {
                    return J.err("", "E_NOT_APPLIED", "adbd 重启未成功（权限不足或服务无响应）", d);
                }
                return J.ok("", d);
            }
        });

        /* ---------- 原厂冗余系统服务管理（白名单，uid=1000 可逆禁用/恢复）---------- */
        r.register("sys.bloat.list", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return listBloatServices();
            }
        });

        r.register("sys.bloat.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return setBloatServiceState(args);
            }
        });

        // 唤醒词的合法性校验：原厂 CustomApiManager.isWakeupWordValid(String) 有实现，
        // 这里先只做非空/长度检查，真正的校验等 DeviceCfg（18080）转发过去。
        r.register("device.wakeword.check", new OpRouter.Handler() {            @Override
            public JSONObject handle(String op, JSONObject args) {
                String w = args.optString("word", "").trim();
                JSONObject d = J.obj();
                J.put(d, "word", w);
                boolean ok = w.length() >= 2 && w.length() <= 8;
                J.put(d, "ok", ok);
                if (!ok) {
                    return J.err("", "E_BAD_ARG", "唤醒词长度需 2~8 个字", d);
                }
                return J.ok("", d);
            }
        });
    }

    /** 读原厂默认设备名：优先系统蓝牙名称，再退回 Build.MODEL。 */
    private static String defaultDeviceName() {
        try {
            Class<?> cls = Class.forName("android.bluetooth.BluetoothAdapter");
            Object ad = cls.getMethod("getDefaultAdapter").invoke(null);
            if (ad != null) {
                Object n = cls.getMethod("getName").invoke(ad);
                if (n != null) {
                    String s = String.valueOf(n).trim();
                    if (s.length() > 0 && !"null".equalsIgnoreCase(s)) return s;
                }
            }
        } catch (Throwable ignore) { }
        try {
            String model = android.os.Build.MODEL;
            if (model != null) {
                model = model.trim();
                if (model.length() > 0 && !"null".equalsIgnoreCase(model)) {
                    if (model.toLowerCase().contains("phicomm")) return model;
                    return "Phicomm " + model;
                }
            }
        } catch (Throwable ignore) { }
        return "Phicomm R1";
    }

    /**
     * 读当前设备名。
     * 权威来源：UserPerferenceUtil.getDeviceNick(Context)
     *          → SP 文件 unicar_user_settings 的 nickName 键（默认空串）。
     * 拿不到再退到本机配置缓存。
     */
    private static String readDeviceName() {
        JSONObject q = J.obj();
        J.put(q, "m", "getDeviceNick");
        JSONObject r = DevProxy.forward("dev.prefs", q);
        if (r != null && r.optBoolean("ok", false)) {
            JSONObject data = r.optJSONObject("data");
            Object ret = data == null ? null : data.opt("ret");
            if (ret != null && ret != JSONObject.NULL) {
                String s = String.valueOf(ret).trim();
                if (s.length() > 0 && !"{}".equals(s) && !"null".equalsIgnoreCase(s)) return s;
            }
        }
        // 退路：直接读 SP
        JSONObject cq = J.obj();
        J.put(cq, "name", "unicar_user_settings");
        J.put(cq, "key", "nickName");
        JSONObject cr = DevProxy.forward("cfg.get", cq);
        if (cr != null && cr.optBoolean("ok", false)) {
            JSONObject data = cr.optJSONObject("data");
            /* ★ 不要用 optString("value", "")：org.json 在值为 JSON null 时
             *   返回的是**字面量 "null"**（四个字母），不是默认值。
             *   这就是"设备名输入框显示 null"的真凶 —— 改了 readDeviceName
             *   末尾的判断没用，因为在这里就已经把 "null" 当有效值返回了。
             *   必须先 opt() 取原值，判掉 JSONObject.NULL 再转字符串。 */
            Object v = data == null ? null : data.opt("value");
            if (v != null && v != JSONObject.NULL) {
                String s = String.valueOf(v).trim();
                if (s.length() > 0 && !"null".equalsIgnoreCase(s)) return s;
            }
        }
        Object cached = ConfigAgent.get("device.name");
        /* ★ 必须挡 JSONObject.NULL：它是 org.json 的"空值"哨兵对象，
         *   String.valueOf() 会得到字面量 "null"（四个字母），
         *   于是设备名输入框里会出现一个叫 null 的设备名（实测踩到）。
         *   原来只写 cached == null 是不够的。 */
        if (cached == null || cached == JSONObject.NULL) return "";
        String s = String.valueOf(cached).trim();
        return "null".equalsIgnoreCase(s) ? "" : s;
    }

    static void triggerRebootNow() {
        reboot();
    }

    private static JSONObject wake() {
        JSONObject d = J.obj();
        JSONObject eq = J.obj();
        J.put(eq, "action", "wake");
        JSONObject er = DevProxy.forward("dev.engine", eq);
        boolean engineWake = er != null && er.optBoolean("ok", false);

        // ★ 引擎侧已触发本地模拟唤醒时，绝不再额外发 START_TALK / 总线 256：
        //   原厂 START_TALK/总线会跳过本地唤醒提示直接调 doEnterASR -> 触发已下线云端报错
        //   (-63542 "语言识别服务地址设置失败") -> 音箱播报 "Emm，我暂时还不会"。
        boolean broadcastSent = false;
        boolean busSent = false;
        if (!engineWake) {
            Object ctxObj = Hub.ctx();
            if (ctxObj instanceof Context) {
                try {
                    Context ctx = (Context) ctxObj;
                    Intent it = new Intent(ACTION_START_TALK);
                    it.setPackage("com.phicomm.speaker.device");
                    ctx.sendBroadcast(it);
                    broadcastSent = true;
                } catch (Throwable t) {
                    L.w("发唤醒广播失败: " + t.getMessage());
                }
            }
            busSent = com.r1.hub.bus.BusAgent.send(256, 1, -1, null);
        }
        J.put(d, "action", ACTION_START_TALK);
        J.put(d, "engineWake", Boolean.valueOf(engineWake));
        J.put(d, "broadcastSent", Boolean.valueOf(broadcastSent));
        J.put(d, "busSent", Boolean.valueOf(busSent));
        if (!engineWake && !broadcastSent && !busSent) {
            if (!(Hub.ctx() instanceof Context)) {
                return J.err("", "E_NO_CTX", "Hub 没有 Context，无法发广播", d);
            }
            return J.err("", "E_WAKE_FAIL", "唤醒通道不可用（语音引擎与总线均未就绪）", d);
        }
        L.i("已发送唤醒指令 engineWake=" + engineWake + " bus=" + busSent);
        return J.ok("", d);
    }

    private static JSONObject readTimeSnapshot() {
        long now = System.currentTimeMillis();
        TimeZone tz = TimeZone.getDefault();
        SimpleDateFormat fmtAll = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);
        SimpleDateFormat fmtDate = new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA);
        SimpleDateFormat fmtTime = new SimpleDateFormat("HH:mm:ss", Locale.CHINA);
        fmtAll.setTimeZone(tz);
        fmtDate.setTimeZone(tz);
        fmtTime.setTimeZone(tz);
        Date dt = new Date(now);

        String ntp = readGlobalSetting("ntp_server");
        JSONObject d = J.obj();
        J.put(d, "epochMs", Long.valueOf(now));
        J.put(d, "formatted", fmtAll.format(dt));
        J.put(d, "dateStr", fmtDate.format(dt));
        J.put(d, "timeStr", fmtTime.format(dt));
        J.put(d, "tz", tz.getID());
        J.put(d, "ntpServer", ntp);
        return d;
    }

    private static JSONObject syncTime(JSONObject args) {
        long beforeMs = System.currentTimeMillis();
        String mode = args == null ? "auto" : args.optString("mode", "auto").trim();
        long clientMs = args == null ? 0L : args.optLong("ms", 0L);
        String reqNtp = args == null ? "" : args.optString("ntpServer", "").trim();
        if (reqNtp.isEmpty()) reqNtp = "ntp1.aliyun.com";

        long targetMs = 0L;
        String source = "";
        if ("client".equalsIgnoreCase(mode) && clientMs > 1500000000000L) {
            targetMs = clientMs;
            source = "client";
        } else {
            String[] hosts = { reqNtp, "ntp.aliyun.com", "cn.pool.ntp.org" };
            for (int i = 0; i < hosts.length; i++) {
                long t = querySntpMs(hosts[i], 2500);
                if (t > 1500000000000L) {
                    targetMs = t;
                    source = "ntp:" + hosts[i];
                    reqNtp = hosts[i];
                    break;
                }
            }
            if (targetMs <= 0L && clientMs > 1500000000000L) {
                targetMs = clientMs;
                source = "client_fallback";
            }
        }

        if (targetMs <= 0L) {
            JSONObject d = readTimeSnapshot();
            J.put(d, "beforeMs", Long.valueOf(beforeMs));
            J.put(d, "applied", Boolean.FALSE);
            return J.err("", "E_TIME_SYNC", "NTP 对时失败且未提供浏览器参考时间", d);
        }

        boolean ntpWritten = writeGlobalSetting("ntp_server", reqNtp);
        ensureChinaTimezone();
        String method = applySystemClock(targetMs);
        boolean applied = method.length() > 0;
        JSONObject d = readTimeSnapshot();
        long afterMs = d.optLong("epochMs", System.currentTimeMillis());
        J.put(d, "beforeMs", Long.valueOf(beforeMs));
        J.put(d, "afterMs", Long.valueOf(afterMs));
        J.put(d, "targetMs", Long.valueOf(targetMs));
        J.put(d, "driftMs", Long.valueOf(afterMs - beforeMs));
        J.put(d, "source", source);
        J.put(d, "method", applied ? method : "none");
        J.put(d, "ntpWritten", Boolean.valueOf(ntpWritten));
        J.put(d, "applied", Boolean.valueOf(applied));
        if (!applied) {
            return J.err("", "E_TIME_SET", "未能写入系统时间（AlarmManager/SystemClock 均未接受）", d);
        }
        return J.ok("", d);
    }

    private static String applySystemClock(long targetMs) {
        Object ctxObj = Hub.ctx();
        if (ctxObj instanceof Context) {
            try {
                Context ctx = (Context) ctxObj;
                Class<?> amCls = Class.forName("android.app.AlarmManager");
                Object am = ctx.getSystemService("alarm");
                if (am != null) {
                    amCls.getMethod("setTime", long.class).invoke(am, Long.valueOf(targetMs));
                    return "AlarmManager.setTime";
                }
            } catch (Throwable t) {
                L.w("AlarmManager.setTime 失败: " + t.getMessage());
            }
        }
        try {
            Class<?> sc = Class.forName("android.os.SystemClock");
            Object r = sc.getMethod("setCurrentTimeMillis", long.class).invoke(null, Long.valueOf(targetMs));
            if (r instanceof Boolean && ((Boolean) r).booleanValue()) {
                return "SystemClock.setCurrentTimeMillis";
            }
        } catch (Throwable t) {
            L.w("SystemClock.setCurrentTimeMillis 失败: " + t.getMessage());
        }
        try {
            long sec = targetMs / 1000L;
            Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", "date " + sec});
            if (p.waitFor() == 0) return "shell:date";
        } catch (Throwable ignore) { }
        return "";
    }

    private static void ensureChinaTimezone() {
        String id = TimeZone.getDefault().getID();
        if (id != null && ("Asia/Shanghai".equals(id) || "Asia/Chongqing".equals(id))) return;
        if (id != null && (id.contains("UTC") || "GMT".equalsIgnoreCase(id))) {
            Object ctxObj = Hub.ctx();
            if (ctxObj instanceof Context) {
                try {
                    Class<?> amCls = Class.forName("android.app.AlarmManager");
                    Object am = ((Context) ctxObj).getSystemService("alarm");
                    if (am != null) amCls.getMethod("setTimeZone", String.class).invoke(am, "Asia/Shanghai");
                } catch (Throwable ignore) { }
            }
        }
    }

    private static String readGlobalSetting(String key) {
        Object ctxObj = Hub.ctx();
        if (!(ctxObj instanceof Context)) return "";
        try {
            Object cr = ((Context) ctxObj).getContentResolver();
            Class<?> g = Class.forName("android.provider.Settings$Global");
            Object v = g.getMethod("getString", Class.forName("android.content.ContentResolver"), String.class)
                    .invoke(null, cr, key);
            return v == null ? "" : String.valueOf(v);
        } catch (Throwable t) {
            return "";
        }
    }

    private static boolean writeGlobalSetting(String key, String value) {
        Object ctxObj = Hub.ctx();
        if (!(ctxObj instanceof Context)) return false;
        try {
            Object cr = ((Context) ctxObj).getContentResolver();
            Class<?> g = Class.forName("android.provider.Settings$Global");
            Object v = g.getMethod("putString", Class.forName("android.content.ContentResolver"), String.class, String.class)
                    .invoke(null, cr, key, value);
            return !(v instanceof Boolean) || ((Boolean) v).booleanValue();
        } catch (Throwable t) {
            return false;
        }
    }

    /** RFC 5905 极简 SNTP 请求（UDP 123，48 字节）。 */
    static long querySntpMs(String host, int timeoutMs) {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            sock.setSoTimeout(timeoutMs);
            byte[] buf = new byte[48];
            buf[0] = 0x1B; // LI=0, VN=3, Mode=3 (client)
            InetAddress addr = InetAddress.getByName(host);
            sock.send(new DatagramPacket(buf, buf.length, addr, 123));
            DatagramPacket resp = new DatagramPacket(buf, buf.length);
            sock.receive(resp);
            long sec = ((buf[40] & 0xFFL) << 24)
                    | ((buf[41] & 0xFFL) << 16)
                    | ((buf[42] & 0xFFL) << 8)
                    | (buf[43] & 0xFFL);
            long frac = ((buf[44] & 0xFFL) << 24)
                    | ((buf[45] & 0xFFL) << 16)
                    | ((buf[46] & 0xFFL) << 8)
                    | (buf[47] & 0xFFL);
            if (sec <= 2208988800L) return -1L;
            return (sec - 2208988800L) * 1000L + (frac * 1000L) / 0x100000000L;
        } catch (Throwable t) {
            return -1L;
        } finally {
            if (sock != null) {
                try { sock.close(); } catch (Throwable ignore) { }
            }
        }
    }

    private static boolean restartAdbd() {
        String[] cmds = {
                "setprop ctl.restart adbd",
                "stop adbd && sleep 1 && start adbd"
        };
        for (int i = 0; i < cmds.length; i++) {
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", cmds[i]});
                if (p.waitFor() == 0) {
                    L.i("adbd 重启已执行: " + cmds[i]);
                    return true;
                }
            } catch (Throwable ignore) { }
        }
        return false;
    }

    /**
     * 重启。按可靠性从高到低依次尝试。
     *
     * ★ 曾经的错误判断（记录避免重犯）：原以为「不 root 就调不了
     *   PowerManager.reboot()，因为需要 REBOOT 权限」，所以只走
     *   `sh -c reboot` —— 结果三条 shell 全失败，设备一次也没真正重启过，
     *   表现就是"发了 reboot 指令、8080 一秒就恢复、adbd 依旧 offline"。
     *
     *   实测依据：原厂 EchoService 的 AndroidManifest 里写着
     *       android:sharedUserId="android.uid.system"
     *   我们注入的 Hub 代码就跑在这个进程里，**本身就是 system uid**，
     *   REBOOT 权限天然持有。走 PowerManager 才是对的路。
     */
    private static void reboot() {
        // ① 首选：PowerManager.reboot()（system uid 直接可调）
        try {
            Object ctx = Hub.ctx();
            Class<?> pmCls = Class.forName("android.os.PowerManager");
            Object pm = ((Context) ctx).getSystemService("power");
            if (pm != null) {
                // API 21 起有 reboot(String)，5.1.1(R1) 可用
                pmCls.getMethod("reboot", String.class).invoke(pm, (String) null);
                L.i("已通过 PowerManager.reboot() 下发重启");
                return;
            }
        } catch (Throwable t) {
            L.w("PowerManager.reboot() 失败: " + t);
        }

        // ② 退路：直接向 init 发 sys.powerctl（system uid 可写）
        try {
            Process p = Runtime.getRuntime().exec(
                    new String[]{"sh", "-c", "echo reboot > /dev/sys/powerctl"});
            p.waitFor();
            Process p2 = Runtime.getRuntime().exec(
                    new String[]{"sh", "-c", "setprop sys.powerctl reboot"});
            int rc = p2.waitFor();
            L.i("setprop sys.powerctl reboot rc=" + rc);
            if (rc == 0) return;
        } catch (Throwable t) {
            L.w("sys.powerctl 方式失败: " + t.getMessage());
        }

        // ③ 最后的 shell 尝试（未 root 时通常无效，保留以防某些固件放开）
        String[] cmds = {"reboot", "su -c reboot"};
        for (String c : cmds) {
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"sh", "-c", c});
                int rc = p.waitFor();
                L.i("reboot 尝试 `" + c + "` rc=" + rc);
                if (rc == 0) return;
            } catch (Throwable t) {
                L.w("reboot `" + c + "` 失败: " + t.getMessage());
            }
        }
        L.w("所有 reboot 方式均失败");
    }

    private static boolean isAllowedBloat(String pkg) {
        if (pkg == null) return false;
        for (int i = 0; i < BLOAT_ALLOWLIST.length; i++) {
            if (BLOAT_ALLOWLIST[i][0].equals(pkg)) return true;
        }
        return false;
    }

    private static final int PM_STATE_DEFAULT = 0;
    private static final int PM_STATE_ENABLED = 1;
    private static final int PM_STATE_DISABLED = 2;
    private static final int FLAG_PERSISTENT = 0x00000008;

    private static JSONObject listBloatServices() {
        Object ctx = Hub.ctx();
        if (ctx == null) {
            return J.err("", "E_NO_CTX", "Hub 没有 Context");
        }
        Object pm;
        try {
            pm = ctx.getClass().getMethod("getPackageManager").invoke(ctx);
        } catch (Throwable t) {
            return J.err("", "E_NO_PM", "获取 PackageManager 失败：" + t.getMessage());
        }
        Object am = null;
        Method mGetMemInfo = null;
        Map<String, Integer> runningPids = new HashMap<String, Integer>();
        try {
            am = ctx.getClass().getMethod("getSystemService", String.class).invoke(ctx, "activity");
            if (am != null) {
                Object procsObj = am.getClass().getMethod("getRunningAppProcesses").invoke(am);
                if (procsObj instanceof List) {
                    List<?> procs = (List<?>) procsObj;
                    for (int i = 0; i < procs.size(); i++) {
                        Object p = procs.get(i);
                        if (p == null) continue;
                        try {
                            String pn = String.valueOf(p.getClass().getField("processName").get(p));
                            int pidVal = p.getClass().getField("pid").getInt(p);
                            runningPids.put(pn, Integer.valueOf(pidVal));
                        } catch (Throwable ignore) { }
                    }
                }
                mGetMemInfo = am.getClass().getMethod("getProcessMemoryInfo", int[].class);
            }
        } catch (Throwable ignore) { }

        Method mGetAppInfo = null;
        Method mGetEnabled = null;
        try {
            mGetAppInfo = pm.getClass().getMethod("getApplicationInfo", String.class, int.class);
            mGetEnabled = pm.getClass().getMethod("getApplicationEnabledSetting", String.class);
        } catch (Throwable ignore) { }

        JSONArray items = new JSONArray();
        int runningCount = 0;
        int disabledCount = 0;
        int totalPssKb = 0;

        for (int i = 0; i < BLOAT_ALLOWLIST.length; i++) {
            String pkg = BLOAT_ALLOWLIST[i][0];
            String label = BLOAT_ALLOWLIST[i][1];
            String desc = BLOAT_ALLOWLIST[i][2];
            boolean installed = false;
            boolean enabled = false;
            boolean persistent = false;
            boolean running = false;
            int pid = 0;
            int pssKb = 0;

            try {
                if (mGetAppInfo != null) {
                    Object ai = mGetAppInfo.invoke(pm, pkg, Integer.valueOf(0));
                    if (ai != null) {
                        installed = true;
                        Field fFlags = ai.getClass().getField("flags");
                        persistent = (fFlags.getInt(ai) & FLAG_PERSISTENT) != 0;
                    }
                }
                if (installed && mGetEnabled != null) {
                    int state = ((Number) mGetEnabled.invoke(pm, pkg)).intValue();
                    enabled = (state == PM_STATE_DEFAULT || state == PM_STATE_ENABLED);
                    if (!enabled) disabledCount++;
                }
            } catch (Throwable t) {
                if (String.valueOf(t.getCause()).contains("NameNotFound")
                        || String.valueOf(t).contains("NameNotFound")) {
                    installed = false;
                } else {
                    L.w("读取包状态失败 " + pkg + ": " + t.getMessage());
                }
            }

            Integer pObj = runningPids.get(pkg);
            if (pObj != null) {
                running = true;
                runningCount++;
                pid = pObj.intValue();
                if (am != null && mGetMemInfo != null) {
                    try {
                        Object[] mis = (Object[]) mGetMemInfo.invoke(am, new Object[]{new int[]{pid}});
                        if (mis != null && mis.length > 0 && mis[0] != null) {
                            Object pss = mis[0].getClass().getMethod("getTotalPss").invoke(mis[0]);
                            if (pss instanceof Number) {
                                pssKb = ((Number) pss).intValue();
                                totalPssKb += pssKb;
                            }
                        }
                    } catch (Throwable ignore) { }
                }
            }

            JSONObject it = J.obj();
            J.put(it, "pkg", pkg);
            J.put(it, "label", label);
            J.put(it, "desc", desc);
            J.put(it, "installed", Boolean.valueOf(installed));
            J.put(it, "enabled", Boolean.valueOf(enabled));
            J.put(it, "persistent", Boolean.valueOf(persistent));
            J.put(it, "running", Boolean.valueOf(running));
            J.put(it, "pid", Integer.valueOf(pid));
            J.put(it, "pssKb", Integer.valueOf(pssKb));
            items.put(it);
        }

        JSONObject d = J.obj();
        J.put(d, "items", items);
        J.put(d, "runningCount", Integer.valueOf(runningCount));
        J.put(d, "disabledCount", Integer.valueOf(disabledCount));
        J.put(d, "runningPssKb", Integer.valueOf(totalPssKb));
        return J.ok("", d);
    }

    private static JSONObject setBloatServiceState(JSONObject args) {
        Object ctx = Hub.ctx();
        if (ctx == null) {
            return J.err("", "E_NO_CTX", "Hub 没有 Context");
        }
        Object pm;
        try {
            pm = ctx.getClass().getMethod("getPackageManager").invoke(ctx);
        } catch (Throwable t) {
            return J.err("", "E_NO_PM", "获取 PackageManager 失败：" + t.getMessage());
        }

        boolean enable = args.optBoolean("enabled", false);
        boolean doAll = args.optBoolean("all", false);
        String singlePkg = args.optString("pkg", "").trim();

        if (!doAll && !isAllowedBloat(singlePkg)) {
            return J.err("", "E_BAD_ARG", "仅允许操作白名单中的 4 个原厂冗余服务");
        }

        int targetState = enable ? PM_STATE_DEFAULT : PM_STATE_DISABLED;
        Object am = null;
        Method mForceStop = null;
        try {
            am = ctx.getClass().getMethod("getSystemService", String.class).invoke(ctx, "activity");
            if (am != null) {
                mForceStop = am.getClass().getMethod("forceStopPackage", String.class);
            }
        } catch (Throwable ignore) { }

        Method mGetAppInfo = null;
        Method mSetEnabled = null;
        try {
            mGetAppInfo = pm.getClass().getMethod("getApplicationInfo", String.class, int.class);
            mSetEnabled = pm.getClass().getMethod("setApplicationEnabledSetting", String.class, int.class, int.class);
        } catch (Throwable t) {
            return J.err("", "E_NO_PM", "PackageManager 方法不可用：" + t.getMessage());
        }

        int okCount = 0;
        int failCount = 0;
        String lastErr = "";
        for (int i = 0; i < BLOAT_ALLOWLIST.length; i++) {
            String pkg = BLOAT_ALLOWLIST[i][0];
            if (!doAll && !pkg.equals(singlePkg)) continue;
            try {
                mGetAppInfo.invoke(pm, pkg, Integer.valueOf(0));
                mSetEnabled.invoke(pm, pkg, Integer.valueOf(targetState), Integer.valueOf(0));
                if (!enable && am != null && mForceStop != null) {
                    try { mForceStop.invoke(am, pkg); } catch (Throwable ignore) { }
                }
                okCount++;
                L.i("原厂服务状态变更: " + pkg + " enabled=" + enable);
            } catch (Throwable t) {
                if (String.valueOf(t.getCause()).contains("NameNotFound")
                        || String.valueOf(t).contains("NameNotFound")) {
                    continue;
                }
                failCount++;
                Throwable cause = t.getCause() != null ? t.getCause() : t;
                lastErr = String.valueOf(cause.getMessage());
                L.w("原厂服务状态变更失败 " + pkg + ": " + lastErr);
            }
        }

        JSONObject snap = listBloatServices();
        JSONObject data = snap.optJSONObject("data");
        if (data == null) data = J.obj();
        J.put(data, "changed", Integer.valueOf(okCount));
        J.put(data, "failed", Integer.valueOf(failCount));
        boolean hasNonPersistentRunning = false;
        JSONArray arr = data.optJSONArray("items");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it != null && !it.optBoolean("enabled", true)
                        && it.optBoolean("running", false)
                        && !it.optBoolean("persistent", false)) {
                    hasNonPersistentRunning = true;
                    break;
                }
            }
        }
        J.put(data, "needReboot", Boolean.valueOf(!enable && hasNonPersistentRunning));
        if (okCount == 0 && failCount > 0) {
            return J.err("", "E_NOT_APPLIED", "设置失败：" + lastErr, data);
        }
        return J.ok("", data);
    }
}
