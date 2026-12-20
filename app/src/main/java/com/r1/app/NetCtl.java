package com.r1.app;

import android.content.Context;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;

/**
 * 原厂配网通道的客户端 —— 只做"遥控器"，不自己实现配网。
 *
 * <h3>为什么不自研</h3>
 * 机器上本来就有 {@code /system/app/NetControl}（{@code com.phicomm.speaker.netctl}，
 * 以 {@code android.uid.system} 运行），配网的正主是它。它起的 SoftAP、写的 Wi-Fi 凭据
 * 都需要 system uid，普通 App 调 {@code WifiManager.setWifiApEnabled} 直接
 * SecurityException —— 这是我们早先误判"做不到"的根因。
 *
 * <h3>实测链路（2026-11-21 真机验证）</h3>
 * <pre>
 * service call msgcenter 2 i32 262144 i32 1      ← sendMsg(what=0x40000, arg1=1, arg2=0)
 *   → MessageDispatchManager 投给所有注册的 MessageReceiver
 *     → MessageReceiverImpl.notifyMsg(0x40000, 1, 0, null)
 *        sparse-switch(what) 只认 0x100 / 0x8000 / 0x40000 / 0x200000（位域过滤，别拼别的值）
 *        → notifyMsgReceived(MSG_RECV_TURN_ON_WIFI_CONFIG=1)
 *          → MainService$2.onMsgReceived → WifiConfigModeMgr.turnOnWifiConfigMode()
 *             ├ turnOnWifiConfigLed()              底部白光闪
 *             ├ BleServerMgr.start()               BLE GATT 下发通道
 *             ├ setupApHttpServer()                enableSoftAp + IJetty :8080
 *             ├ markWifiConfigCondition(true)      Settings.Global echo_scene_for_interrupt = 2
 *             └ postDelayed(5min) 自动退出
 * </pre>
 * {@code arg1=2} 是"关"。AIDL 事务码 2 = {@code sendMsg(int,int,int)}，
 * shell(uid 2000) 可调、无权限校验，所以走 ADB 就够，不需要 root。
 *
 * <h3>为什么不用 am startservice</h3>
 * MainService 不按 intent action 分发（{@code ESTABLISH_WIFI_CONNECTION} 只会重启进程），
 * 那条路已实测无效，代码里删掉了，别再走回头路。
 *
 * <h3>AP 侧 HTTP（已逆向，待首次真机跑通）</h3>
 * {@code ResourcesServlet} 只认这四个 URI（UriMatcher authority 写死 com.phicomm.echo）：
 * <pre>
 * POST /api/configwifi   {ssid, mac, pwd, pwd_v2, secure}  → DeviceInfo JSON
 * POST /api/getwifilist  {起始序号, 数量}                    → WifiBiz.procGetWifiList
 * GET  /api/wifilist     → Gson 直吐 WifiListItem[]
 * GET  /api/quit         → 退出配网模式
 * </pre>
 * 密码字段是 <b>AES 密文</b>：先 {@code HexUtils.hexStr2Bytes} 再
 * {@code AES/CBC/PKCS5 decrypt}，密钥在 {@code libnetctl_aes.so}（JNI {@code AesJni}）。
 * 我们拿不到密钥（包内无 .so，是 ROM 侧 so），所以 <b>明文密码这条路不通</b>。
 * 这也是"AP 侧下发"始终没被当作主路径的原因 —— 主路径永远是 {@code bus.wifi.config}
 * 让音箱自己进配网态，然后按原厂引导走。
 */
final class NetCtl {

    /** 原厂配网 AP 的默认前缀：NetControl 取 net.hostname，取不到则 Phicomm_R1_0000 */
    static final String AP_PREFIX = "Phicomm_R1_";

    /**
     * AP 网关的<b>兜底惯例值</b>，只在系统给不出 DHCP 信息时才用。
     *
     * <p>★ 正确做法是 {@link #apGateway(Context)}：手机连上热点后，系统通过 DHCP
     * 拿到的网关就是音箱自己，这是<b>唯一可信的来源</b>。
     * 2026-11-22 曾把 {@code 192.168.43.1} 当实测结论，后来发现本机有透明代理
     * （任意地址任意端口都"接受"但不回数据），那个结论作废。
     * 详见 docs/原厂配网通道.md 第八章。
     */
    static final String AP_GATEWAY_FALLBACK = "192" + "." + "168" + "." + "43" + "." + "1";

    /** 上次探测到的网关缓存，避免每次读 DHCP 都走一遍系统调用 */
    private static volatile String sApGateway = null;

    /** IJetty 端口。原厂写死 8080。 */
    static final int AP_PORT = 8080;

    /** 目标音箱局域网 IP（由 NetworkActivity 按 Intent/Prefs 注入，避免写死） */
    static final String DEFAULT_IP = "192.168.1.100";
    static final int ADB_PORT = 5555;
    private static volatile String sTargetIp = "";

    static void setTargetIp(String ip) {
        sTargetIp = ip == null ? "" : ip.trim();
    }

    static String targetIp() {
        return (sTargetIp != null && !sTargetIp.isEmpty()) ? sTargetIp : DEFAULT_IP;
    }

    /** Settings.Global 里 NetControl 用来标记"正在配网"的键，值 2 = 开 */
    static final String GLOBAL_KEY_CONFIG = "echo_scene_for_interrupt";

    private NetCtl() { }

    // ==================== 触发配网模式 ====================

    /**
     * 让 NetControl 进入配网模式（= 用户长按按键 5 秒的等效动作）。
     *
     * <p>这是<b>重新配网</b>用的：设备已经入网、手机也能连上它的时候，
     * 从设备控制页一键触发。首次配网请走长按引导（见 NetworkActivity 卡片 1）。
     */
    static String enterConfigMode() {
        String r = exec("service call msgcenter 2 i32 262144 i32 1");
        if (isSent(r)) {
            return "已请求进入配网模式 ✓\n"
                    + "设备底部会白光闪烁，并广播热点 " + AP_PREFIX + "xxxx。\n"
                    + "注意：这期间设备的 Wi-Fi 会被 SoftAP 抢占，本页的网页控制会断开，属正常现象。";
        }
        return "触发失败：" + brief(r);
    }

    /** 退出配网模式（arg1=2）。 */
    static String exitConfigMode() {
        String r = exec("service call msgcenter 2 i32 262144 i32 2");
        if (isSent(r)) return "已请求退出配网模式 ✓";
        // 有时状态位里已是 0，turnOffWifiConfigMode 会直接拒绝（打一条 "NOT in wifi config mode"），
        // 对用户来说结果一样，所以这里不报错。
        if (containsIgnoreCase(r, "0x00000000") || containsIgnoreCase(r, "result")) {
            return "已请求退出（若本来就没在配网，设备会忽略）";
        }
        return "退出失败：" + brief(r);
    }

    // ==================== 状态查询 ====================

    /**
     * 设备是否处于配网模式。
     *
     * <p>三个证据任取其一，返回可读结论：
     * <ol>
     *   <li>{@code Settings.Global.echo_scene_for_interrupt == 2}</li>
     *   <li>wlan0 是 AP 模式（{@code ip addr} 里 wlan0 的地址变成 192.168.43.1）</li>
     *   <li>IJetty 在 listen 8080</li>
     * </ol>
     */
    static String queryConfigState() {
        StringBuilder sb = new StringBuilder();

        // ★ 先探端口：设备不在线时不要一条条去跑命令，
        //   每条都要等 ADB 握手超时（5条 × 6s = 30s），界面会一直卡在"检测中"。
        boolean portOpen = tcpAlive(targetIp(), ADB_PORT, 800);
        if (!portOpen) {
            sb.append("设备不在线（").append(targetIp()).append(":").append(ADB_PORT)
              .append(" 连不上）\n");
            sb.append(GLOBAL_KEY_CONFIG).append(" = 无法读取\n");
            sb.append("wlan0 无法读取\n");
            sb.append("AP 网关 ").append(apGateway()).append(":").append(AP_PORT).append(" 无法检测\n");
            sb.append("推断：要么设备在配置态（已脱离局域网），"
                    + "要么它关机/断网了。");
            return sb.toString();
        }

        String g = exec("settings get global " + GLOBAL_KEY_CONFIG);
        // 权限不足时不要把 "Permission denied" 当成值显示，否则看不出是没读到
        String gv = isPrivileged(g) ? oneLine(g) : "（未能读取：" + oneLine(g) + "）";
        sb.append(GLOBAL_KEY_CONFIG).append(" = ").append(gv).append('\n');

        String ip = exec("ip -f inet addr show wlan0");
        sb.append("wlan0 ").append(!isPrivileged(ip) ? "（未能读取）"
                : ip.contains(apGateway()) ? "= " + apGateway() + "（AP 态）"
                : oneLine(ip.replaceAll("\\s+", " "))).append('\n');

        // ★ 配置态下 8080 会被原厂 Jetty 占用；常规状态下 8080 是老汪固件的设置面板。
        //   两者都在听，所以端口本身不能区分状态，只能当参考。
        sb.append(AP_PORT).append(" ").append(tcpAlive(targetIp(), AP_PORT, 800)
                ? "在监听（配置态：原厂 Jetty；常规：固件设置面板）"
                : "未监听").append('\n');

        String ps = exec("ps | grep -c netctl");
        sb.append("NetControl ").append("0".equals(ps.trim()) ? "未运行 ✗" : "在运行 ✓");
        return sb.toString();
    }

    /** NetControl 是否在跑（它在跑才有配网能力） */
    static boolean netctlAlive() {
        String r = exec("ps | grep netctl");
        return containsIgnoreCase(r, "netctl");
    }

    /** 当前手机连接的 Wi-Fi 名（优先读手机 WifiManager；避免误查脱离局域网的音箱 ADB） */
    static String currentSsid(Context ctx) {
        if (ctx != null) {
            try {
                WifiManager wm = (WifiManager) ctx.getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    android.net.wifi.WifiInfo wi = wm.getConnectionInfo();
                    if (wi != null) {
                        String s = wi.getSSID();
                        if (s != null) {
                            s = s.trim();
                            if (s.startsWith("\"") && s.endsWith("\"") && s.length() >= 2) {
                                s = s.substring(1, s.length() - 1);
                            }
                            if (!s.isEmpty() && !"<unknown ssid>".equalsIgnoreCase(s)) {
                                return s;
                            }
                        }
                    }
                }
            } catch (Throwable ignore) { }
        }
        return null;
    }

    /** 当前手机连的 Wi-Fi 是不是原厂配网热点 */
    static boolean onConfigAp(Context ctx) {
        String ssid = currentSsid(ctx);
        return ssid != null && ssid.startsWith(AP_PREFIX);
    }

    /**
     * 当前 DHCP 网关地址 —— 手机连上 {@code Phicomm_R1_xxxx} 之后，这个网关就是音箱本身。
     *
     * <p>探测顺序（先可信后兜底）：
     * <ol>
     *   <li>{@code WifiManager.getDhcpInfo().gateway}：系统 DHCP 分配的网关，最可信</li>
     *   <li>再读一次 {@code currentSsid()}，确认确实挂在 {@code Phicomm_R1_} 上</li>
     *   <li>都拿不到才回落 {@link #AP_GATEWAY_FALLBACK}</li>
     * </ol>
     *
     * <p>注意：{@code onConfigAp()} 为 false 时（没连热点）这个值没有意义，
     * 调用方应先判 {@code onConfigAp()}。
     */
    static String apGateway(Context ctx) {
        if (ctx != null) {
            String g = dhcpGateway(ctx);
            if (g != null) {
                sApGateway = g;
                return g;
            }
        }
        if (sApGateway != null) return sApGateway;
        return AP_GATEWAY_FALLBACK;
    }

    /** 读系统 DHCP 的网关；拿不到返回 null（不是返回 0.0.0.0） */
    private static String dhcpGateway(Context ctx) {
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return null;
            DhcpInfo d = wm.getDhcpInfo();
            if (d == null || d.gateway == 0) return null;
            int g = d.gateway;
            // DhcpInfo 里是小端序低字节在前，必须按位拆，不能直接 toString
            String ip = (g & 0xFF) + "." + ((g >> 8) & 0xFF) + "."
                    + ((g >> 16) & 0xFF) + "." + ((g >> 24) & 0xFF);
            return "0.0.0.0".equals(ip) ? null : ip;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 缓存里的网关（给不方便传 Context 的地方用；没探测过则给兜底值） */
    static String apGateway() {
        return sApGateway != null ? sApGateway : AP_GATEWAY_FALLBACK;
    }

    /** 探一次网关，并记下结果（供 UI 展示"实际探测到的网关"） */
    static String detectAndCacheGateway(Context ctx) {
        String g = dhcpGateway(ctx);
        if (g != null) sApGateway = g;
        return g;
    }

    /** AP 网关 8080 是否可达 */
    static boolean apReachable(Context ctx) {
        return tcpAlive(apGateway(ctx), AP_PORT, 1200);
    }

    static boolean tcpAlive(String host, int port, int timeoutMs) {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(InetAddress.getByName(host), port), timeoutMs);
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            try { s.close(); } catch (Throwable ignore) { }
        }
    }

    // ==================== AP 侧 HTTP ====================

    /**
     * 让设备自己扫一遍（GET /api/wifilist 是唯一不需要 body 的那个）。
     * <b>前提</b>：手机已连上 {@code Phicomm_R1_xxxx}，且 AP 侧 8080 可达。
     */
    static String fetchWifiList(Context ctx) {
        try {
            Resp r = get("http://" + apGateway(ctx) + ":" + AP_PORT + "/api/wifilist", 20000);
            return r.code == 200 ? r.body : "HTTP " + r.code + "：" + brief(r.body);
        } catch (Exception e) {
            return "连不上配网口：" + e;
        }
    }

    /** 退出配网（AP 侧 GET /api/quit，服务端响应后才异步退出） */
    static String quitConfigMode(Context ctx) {
        try {
            Resp r = get("http://" + apGateway(ctx) + ":" + AP_PORT + "/api/quit", 8000);
            return "quit → HTTP " + r.code;
        } catch (Exception e) {
            return "连不上：" + e;
        }
    }

    // ==================== 底层 ====================

    /**
     * 以 shell 身份执行一条命令：先试本机自带 ADB（5555），不行再试裸 su。
     *
     * <p>本机 ADB 是首选 —— R1 的 adbd 是 {@code ro.adb.secure=0}，免授权，
     * 而且 {@code service call} 由 shell(uid 2000) 调正好够用。
     */
    static String exec(String cmd) {
        String r = execAdb(cmd);
        if (okOutput(r)) return r;
        // ★ 不能用 "不以 error: 开头"当成功：ADB 连不上时，回退到普通 App 身份跑
        //   `settings get` 会吐 "Permission denied"，那不是成功，也不是设备真实状态。
        String s = Shell.runAs("su -c " + quote(cmd));
        if (okOutput(s)) return s;
        if (okOutput(r)) return r;
        // 两路都不行：把最有信息量的那条返回去，让 UI 能看出是权限问题而非"设备没设置"
        String bad = (s != null && s.contains("Permission")) ? s : r;
        return bad == null ? "error: 无输出" : bad;
    }

    /** 输出里是不是权限不足的报错 */
    static boolean isPrivileged(String r) {
        if (r == null) return false;
        String low = r.toLowerCase();
        return !(low.contains("permission denial") || low.contains("permission denied"));
    }

    /** 输出是否看得出来是一次成功的执行（而非连接失败 / 权限不足） */
    private static boolean okOutput(String r) {
        if (r == null) return false;
        String s = r.trim();
        if (s.isEmpty()) return false;
        if (s.startsWith("error:")) return false;
        String low = s.toLowerCase();
        return !(low.contains("permission denial") || low.contains("permission denied")
                || low.contains("securityexception") || low.startsWith("error:"));
    }

    /**
     * 走 ADB。设备自己连自己 5555，用 shell 身份执行。
     */
    static String execAdb(String cmd) {
        AdbShell a = null;
        try {
            a = new AdbShell(targetIp(), ADB_PORT, null);
            a.connect();
            // ★ exec 要求 shellLocalId 已就绪；connect 是异步的，必须等握手完成。
            long deadline = System.currentTimeMillis() + 6000;
            while (!a.connected() && System.currentTimeMillis() < deadline) Thread.sleep(80);
            if (!a.connected()) return "error: adb 握手超时（" + targetIp() + ":" + ADB_PORT + " 不通）";
            Thread.sleep(120);
            AdbShell.Result r = a.exec(cmd, 12000);
            return r.out == null ? "" : r.out;
        } catch (Throwable t) {
            return "error: adb 失败 " + t;
        } finally {
            if (a != null) { try { a.close(); } catch (Throwable ignore) { } }
        }
    }

    /**
     * {@code service call} 成功时输出 {@code Result: Parcel(00000000 00000000 '........')}，
     * 第一个 00000000 是异常码（0 = 没有异常）。
     */
    private static boolean isSent(String r) {
        return r != null && r.contains("Result: Parcel(00000000");
    }

    static final class Resp {
        int code;
        String body;
    }

    static Resp get(String url, int timeoutMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod("GET");
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            Resp r = new Resp();
            r.code = c.getResponseCode();
            InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            r.body = readAll(in);
            return r;
        } finally {
            c.disconnect();
        }
    }

    /** 原厂 POST 接口（configwifi / getwifilist）留着备用，密码需 AES 密文，见类注释 */
    static Resp postJson(String url, String json, int timeoutMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setRequestMethod("POST");
            c.setConnectTimeout(timeoutMs);
            c.setReadTimeout(timeoutMs);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] b = json.getBytes("UTF-8");
            c.setFixedLengthStreamingMode(b.length);
            OutputStream os = c.getOutputStream();
            try { os.write(b); } finally { os.close(); }
            Resp r = new Resp();
            r.code = c.getResponseCode();
            InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
            r.body = readAll(in);
            return r;
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        if (in == null) return "";
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[2048];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        in.close();
        return new String(bos.toByteArray(), "UTF-8");
    }

    // ==================== 小工具 ====================

    private static boolean containsIgnoreCase(String s, String sub) {
        return s != null && s.toLowerCase().contains(sub.toLowerCase());
    }

    private static String oneLine(String s) {
        if (s == null) return "(空)";
        s = s.trim().replaceAll("\\s+", " ");
        return s.isEmpty() ? "(空)" : s;
    }

    private static String brief(String b) {
        String s = oneLine(b);
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }

    private static String quote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
