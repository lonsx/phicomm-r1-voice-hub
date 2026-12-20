package com.r1.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 网络配置页 —— 两种配网，语义彻底分开。
 *
 * <h3>① 首次配网（新机器 / 换了路由器）</h3>
 * 设备还没接入家里局域网，App 根本连不上它，所以 <b>只能靠设备自己引导</b>：
 * <pre>
 * 长按顶部按键 5 秒 → 听到"开始网络配置" → 底部白光闪 → 广播 Phicomm_R1_xxxx
 * → 手机 WLAN 连这个热点 → 浏览器/本页填 SSID+密码 → POST /api/configwifi
 * </pre>
 * 这一页把它做成 15 步以内的图文引导 + 倒计时。不要在这里放"一键进入配网"，
 * 那会误导用户 —— 第一次配网时 App 根本连不到设备。
 *
 * <h3>② 重新配网（设备已入网，只是要换 Wi-Fi）</h3>
 * 控制页快捷入口：{@code bus.wifi.config} → msgcenter(0x40000, 1)
 * → 设备白光闪、Wi-Fi 被 SoftAP 抢占。<b>期间网页控制会断开</b>，所以必须
 * 先警告、后执行，并告诉用户怎么回来。
 *
 * <p>原理与逆向全文见 {@code docs/原厂配网通道.md}。
 */
public class NetworkActivity extends Activity {

    /**
     * 进入方式：首次配网（设备不在线，只能长按引导）。
     *
     * <p>★ 两种配网其实是**同一套流程**，只是“刚才是谁把设备切进去的”不同：
     * 首次配网靠人按键；重新配网靠我们发一条消息代替按键。
     * 切进去之后，后面的步骤（连热点 → 配网页 → 下发）一模一样。
     */
    static final int MODE_FIRST = 1;
    /** 进入方式：重新配网（设备在线，我们自动完成“长按”） */
    static final int MODE_AGAIN = 2;

    private int mode = MODE_FIRST;

    private LinearLayout cardState, cardEnter, cardHotspot, cardConfig;

    private TextView statusLabel;
    private TextView stateText;
    private TextView gwText;
    private TextView enterHint;
    private TextView firstHint;
    private TextView apHint;
    private TextView listHint;
    private LinearLayout list;
    private EditText ssidInput;
    private EditText pwdInput;
    private EditText bssidInput;
    private Button secBtn;
    private TextView log;

    /** 当前选中加密方式，取值与原厂 WifiHelper.connectWifi 的 encryptionType 一致 */
    private String secure = "WPA";

    /** 首次配网倒计时（配网模式 5 分钟自动退出，这里有参考价值） */
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private long firstDeadline = 0;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (firstDeadline <= 0) return;
            long left = firstDeadline - System.currentTimeMillis();
            if (left <= 0) {
                firstHint.setText("窗口已过 5 分钟 —— 设备可能已退出配网模式。"
                        + "白光不闪了就再长按 5 秒重新进入。");
                firstDeadline = 0;
                return;
            }
            long m = left / 60000, s = (left % 60000) / 1000;
            firstHint.setText("配网窗口剩余 " + m + " 分 " + s + " 秒（5 分钟自动退出）");
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        String ip = getIntent() == null ? null : getIntent().getStringExtra("ip");
        if (ip == null || ip.trim().isEmpty()) ip = new Prefs(this).lastIp();
        NetCtl.setTargetIp(ip);
        int m = getIntent() == null ? MODE_FIRST : getIntent().getIntExtra("mode", MODE_FIRST);
        if (m == MODE_FIRST || m == MODE_AGAIN) mode = m;
        buildUi();
        applyMode();   // ★ 首次进来就得把提示文字填上，不能只等模式变化
        probe();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(tick);
        super.onDestroy();
    }

    // ==================== UI ====================

    private void buildUi() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.color(this, R.color.bg));

        LinearLayout bar = Ui.row(this);
        bar.setPadding(Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 14), Ui.dp(this, 10));
        bar.setBackgroundColor(Ui.color(this, R.color.bgElev));
        TextView back = Ui.text(this, "‹", 22f, Ui.color(this, R.color.tx));
        back.setOnClickListener(v -> finish());
        bar.addView(back);
        TextView title = Ui.text(this, "网络配置", 16f, Ui.color(this, R.color.tx));
        title.setPadding(Ui.dp(this, 10), 0, 0, 0);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        bar.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        statusLabel = Ui.text(this, "检测中…", 11f, Ui.color(this, R.color.tx3));
        bar.addView(statusLabel);
        root.addView(bar);

        LinearLayout page = Ui.column(this);
        int p = Ui.dp(this, 12);
        page.setPadding(p, p, p, p);

        // ---------- 设备状态 ----------
        LinearLayout cs = Ui.card(this);
        cs.addView(Ui.cardHeader(this, "设备状态", null));
        stateText = Ui.text(this, "", 11f, Ui.color(this, R.color.tx2));
        stateText.setTypeface(android.graphics.Typeface.MONOSPACE);
        stateText.setLineSpacing(0, 1.35f);
        LinearLayout.LayoutParams stLp = Ui.matchWrap();
        stLp.topMargin = Ui.dp(this, 6);
        cs.addView(stateText, stLp);
        Button refresh = Ui.button(this, "重新检测", false);
        refresh.setOnClickListener(v -> probe());
        LinearLayout.LayoutParams rfLp = Ui.matchWrap();
        rfLp.topMargin = Ui.dp(this, 10);
        cs.addView(refresh, rfLp);
        page.addView(cs);
        cardState = cs;

        // ---------- 进入配网模式（两种配网共用的第 1 步） ----------
        LinearLayout c1 = Ui.card(this);
        c1.addView(Ui.cardHeader(this, "第 1 步 · 让音箱进入配网模式", null));

        enterHint = Ui.text(this, "", 12f, Ui.color(this, R.color.tx2));
        enterHint.setLineSpacing(Ui.dp(this, 3), 1.3f);
        LinearLayout.LayoutParams ehLp = Ui.matchWrap();
        ehLp.topMargin = Ui.dp(this, 6);
        c1.addView(enterHint, ehLp);

        // 手动路径：长按按键（首次配网唯一能用的方式）
        firstHint = Ui.text(this, "", 11f, Ui.color(this, R.color.tx3));
        firstHint.setLineSpacing(Ui.dp(this, 3), 1.3f);
        LinearLayout.LayoutParams fhLp = Ui.matchWrap();
        fhLp.topMargin = Ui.dp(this, 8);
        c1.addView(firstHint, fhLp);

        LinearLayout rowEnter = Ui.row(this);
        Button bAuto = Ui.button(this, "自动进入配网（免长按）", true);
        bAuto.setOnClickListener(v -> confirmEnter());
        rowEnter.addView(bAuto, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button openWifi = Ui.button(this, "打开系统 WLAN", false);
        LinearLayout.LayoutParams owLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        owLp.leftMargin = Ui.dp(this, 8);
        openWifi.setOnClickListener(v -> openWifiSettings());
        rowEnter.addView(openWifi, owLp);
        LinearLayout.LayoutParams reLp = Ui.matchWrap();
        reLp.topMargin = Ui.dp(this, 10);
        c1.addView(rowEnter, reLp);
        page.addView(c1);
        cardEnter = c1;

        // ---------- 第 2 步 · 手机连热点（此时设备已脱离局域网） ----------
        LinearLayout c2 = Ui.card(this);
        c2.addView(Ui.cardHeader(this, "第 2 步 · 手机连音箱热点", null));
        TextView apTip = Ui.text(this,
                "配网模式开起来后，音箱会广播热点 Phicomm_R1_xxxx（无密码）。\n"
                        + "请到手机「设置 → WLAN」连上它，再回来点「我已连上」。\n\n"
                        + "这一步不能省：设备此时已经不在你家的 Wi-Fi 上了，"
                        + "App 与它的 ADB、网页控制全部断开，只能靠这个热点跟它说话。\n\n"
                        + "连上之后网关地址不用你填 —— 我用系统 DHCP 自动读，"
                        + "读到什么就用什么。",
                12f, Ui.color(this, R.color.tx2));
        apTip.setLineSpacing(Ui.dp(this, 3), 1.3f);
        LinearLayout.LayoutParams atLp = Ui.matchWrap();
        atLp.topMargin = Ui.dp(this, 6);
        c2.addView(apTip, atLp);

        // 实际探测到的网关（每次点「检测」刷新）
        gwText = Ui.text(this, "网关：未探测（先连上热点）", 11f, Ui.color(this, R.color.tx3));
        LinearLayout.LayoutParams gwLp = Ui.matchWrap();
        gwLp.topMargin = Ui.dp(this, 6);
        c2.addView(gwText, gwLp);

        LinearLayout row2 = Ui.row(this);
        Button recheck = Ui.button(this, "我已连上，检测", true);
        recheck.setOnClickListener(v -> {
            probe();
            fetchList();
        });
        row2.addView(recheck, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button quit = Ui.button(this, "退出配网", false);
        LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        qLp.leftMargin = Ui.dp(this, 8);
        quit.setOnClickListener(v -> new Thread(() -> {
            final String r = NetCtl.quitConfigMode(this);
            runOnUiThread(() -> { appendLog("quit → " + brief(r)); probe(); });
        }, "net-quit").start());
        row2.addView(quit, qLp);
        LinearLayout.LayoutParams r2Lp = Ui.matchWrap();
        r2Lp.topMargin = Ui.dp(this, 10);
        c2.addView(row2, r2Lp);
        page.addView(c2);
        cardHotspot = c2;

        // ---------- 凭据下发（两种模式共用） ----------
        LinearLayout c3 = Ui.card(this);
        c3.addView(Ui.cardHeader(this, "下发 Wi-Fi 凭据", null));

        apHint = Ui.text(this, "", 11f, Ui.color(this, R.color.tx3));
        apHint.setLineSpacing(0, 1.3f);
        LinearLayout.LayoutParams ahLp = Ui.matchWrap();
        ahLp.topMargin = Ui.dp(this, 6);
        c3.addView(apHint, ahLp);

        ssidInput = mkInput("家里 Wi-Fi 名称（SSID）", false);
        c3.addView(field("SSID", ssidInput));

        bssidInput = mkInput("可选，一般不用填", false);
        c3.addView(field("BSSID", bssidInput));

        pwdInput = mkInput("Wi-Fi 密码", true);
        c3.addView(field("密码", pwdInput));

        LinearLayout secRow = Ui.row(this);
        TextView secLab = Ui.text(this, "加密", 12f, Ui.color(this, R.color.tx2));
        secLab.setWidth(Ui.dp(this, 52));
        secRow.addView(secLab);
        secBtn = Ui.button(this, secure, false);
        secBtn.setOnClickListener(v -> cycleSec());
        secRow.addView(secBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams secLp = Ui.matchWrap();
        secLp.topMargin = Ui.dp(this, 8);
        c3.addView(secRow, secLp);

        LinearLayout scanRow = Ui.row(this);
        Button scanDev = Ui.button(this, "让音箱扫一遍附近 Wi-Fi", false);
        scanDev.setOnClickListener(v -> fetchList());
        scanRow.addView(scanDev, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button openPage = Ui.button(this, "用浏览器打开配网页", false);
        LinearLayout.LayoutParams opLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        opLp.leftMargin = Ui.dp(this, 8);
        openPage.setOnClickListener(v -> openApPage());
        scanRow.addView(openPage, opLp);
        LinearLayout.LayoutParams srLp = Ui.matchWrap();
        srLp.topMargin = Ui.dp(this, 8);
        c3.addView(scanRow, srLp);

        listHint = Ui.text(this, "", 11f, Ui.color(this, R.color.tx3));
        LinearLayout.LayoutParams lhLp = Ui.matchWrap();
        lhLp.topMargin = Ui.dp(this, 8);
        c3.addView(listHint, lhLp);

        list = Ui.column(this);
        LinearLayout.LayoutParams lLp = Ui.matchWrap();
        lLp.topMargin = Ui.dp(this, 6);
        c3.addView(list, lLp);

        Button send = Ui.button(this, "下发并连接", true);
        send.setOnClickListener(v -> doConfig());
        LinearLayout.LayoutParams sLp = Ui.matchWrap();
        sLp.topMargin = Ui.dp(this, 12);
        c3.addView(send, sLp);

        TextView note = Ui.text(this,
                "说明：凭据由设备自己的 NetControl（system uid）写入，App 只是转发，"
                        + "不接触你的路由器，也不保存密码。",
                10f, Ui.color(this, R.color.tx3));
        note.setLineSpacing(0, 1.3f);
        LinearLayout.LayoutParams nLp = Ui.matchWrap();
        nLp.topMargin = Ui.dp(this, 8);
        c3.addView(note, nLp);

        log = Ui.text(this, "", 10f, Ui.color(this, R.color.tx3));
        log.setTypeface(android.graphics.Typeface.MONOSPACE);
        log.setLineSpacing(0, 1.3f);
        log.setTextIsSelectable(true);
        LinearLayout.LayoutParams logLp = Ui.matchWrap();
        logLp.topMargin = Ui.dp(this, 10);
        c3.addView(log, logLp);
        page.addView(c3);
        cardConfig = c3;

        ScrollView sv = new ScrollView(this);
        sv.addView(page);
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    private EditText mkInput(String hint, boolean pwd) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setTextSize(13f);
        e.setSingleLine(true);
        e.setHintTextColor(Ui.color(this, R.color.tx3));
        e.setTextColor(Ui.color(this, R.color.tx));
        e.setBackground(Ui.roundStroke(this, Ui.color(this, R.color.card2),
                Ui.color(this, R.color.line), 10f));
        int p = Ui.dp(this, 10);
        e.setPadding(p, p, p, p);
        e.setInputType(InputType.TYPE_CLASS_TEXT
                | (pwd ? InputType.TYPE_TEXT_VARIATION_PASSWORD : 0)
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        if (pwd) e.setTypeface(android.graphics.Typeface.MONOSPACE);
        return e;
    }

    private LinearLayout field(String label, EditText input) {
        LinearLayout row = Ui.row(this);
        TextView lab = Ui.text(this, label, 12f, Ui.color(this, R.color.tx2));
        lab.setWidth(Ui.dp(this, 52));
        row.addView(lab);
        row.addView(input, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.topMargin = Ui.dp(this, 8);
        row.setLayoutParams(lp);
        return row;
    }

    // ==================== 模式 ====================

    /**
     * 两种配网共用同一套页面，只区别在“第 1 步由谁完成”。
     */
    private void applyMode() {
        boolean again = mode == MODE_AGAIN;
        enterHint.setText(again
                ? "设备已在线，可以省掉长按：点下面的按钮，"
                  + "我们会直接给设备发一条“进入配网”消息，"
                  + "效果等同于你长按 5 秒。\n"
                  + "设备会失去当前 Wi-Fi，所以下一步必须用手机连它的热点。"
                : "设备还没进入你家的网络，App 连不到它，"
                  + "所以只能在设备上手动长按开启：\n"
                  + "长按机身顶部按键约 5 秒，听到「开始网络配置」，"
                  + "底部白光闪烁即成功。\n"
                  + "（绝大多数设备不支持远程进入；能远程的那台会自动切到「免长按」）");

        // 第 1 步卡片始终在；第 2 步在发现已进配置态后才提醒
        if (mode == MODE_FIRST) {
            if (firstDeadline <= 0) startCountdown();
        } else {
            firstHint.setText("");
        }
    }

    private void startCountdown() {
        firstDeadline = System.currentTimeMillis() + 5 * 60 * 1000L;
        ui.removeCallbacks(tick);
        ui.post(tick);
    }

    // ==================== 检测 ====================

    private void probe() {
        statusLabel.setText("检测中…");
        new Thread(() -> {
            final String state = NetCtl.queryConfigState();
            final String ssid = NetCtl.currentSsid(NetworkActivity.this);
            final boolean onAp = ssid != null && ssid.startsWith(NetCtl.AP_PREFIX);
            // ★ 连上热点后，DHCP 给的网关就是音箱本身 —— 现探现用，不写死
            final String gw = onAp ? NetCtl.detectAndCacheGateway(NetworkActivity.this) : null;
            final boolean reach = onAp && NetCtl.apReachable(NetworkActivity.this);
            final boolean online = NetCtl.tcpAlive(NetCtl.targetIp(), NetCtl.ADB_PORT, 900);
            runOnUiThread(() -> {
                stateText.setText(state);
                boolean inConfig = state.contains("= 2");
                statusLabel.setText(onAp ? "已连配网热点" : (inConfig ? "已进配网态" : "常规联网"));

                if (gwText != null) {
                    gwText.setText(gw != null
                            ? "网关：" + gw + "（DHCP 自动探测）"
                            : (onAp ? "网关：系统尚未给出 DHCP 网关" : "网关：未探测（先连上热点）"));
                }

                StringBuilder sb = new StringBuilder();
                if (onAp) {
                    if (reach) {
                        sb.append("✓ 已连上配置热点（" + ssid + "），网关 "
                                + NetCtl.apGateway() + "（DHCP 自动探测）\n"
                                + "配置口 " + NetCtl.apGateway() + ":" + NetCtl.AP_PORT
                                + " 可达，可以去第 3 步下发了。");
                    } else if (gw == null) {
                        sb.append("已连 " + ssid + "，但系统还没给出 DHCP 网关 —— "
                                + "等 2~3 秒再点一次检测。");
                    } else {
                        sb.append("已连 " + ssid + "，网关 " + gw + "，"
                                + "但 " + NetCtl.AP_PORT + " 还没起来，等 2~3 秒再点一次检测。");
                    }
                } else if (inConfig) {
                    sb.append("设备已在配置态（已脱离你家 Wi-Fi）。"
                            + "请到手机 WLAN 里连 " + NetCtl.AP_PREFIX + "xxxx（无密码）。");
                } else if (online) {
                    sb.append("设备在线（" + NetCtl.targetIp() + "），正常联网。"
                            + "要换 Wi-Fi 就走上面的「自动进入配置」。");
                } else {
                    sb.append("设备不在线。这中间大概率是它已经进了配置态（已脱离局域网）。\n"
                            + "下一步：手机连 " + NetCtl.AP_PREFIX + "xxxx 热点，"
                            + "连上后点下面的「我已连上，检测」。");
                }
                apHint.setText(sb.toString());

                // 自动选进入方式：能连上设备 → 免长按；连不上 → 长按
                int want = (online || inConfig) ? MODE_AGAIN : MODE_FIRST;
                if (want != mode) { mode = want; applyMode(); }
            });
        }, "net-probe").start();
    }

    // ==================== 重新配网 ====================

    private void confirmEnter() {
        new AlertDialog.Builder(this)
                .setTitle("确认进入配网模式？")
                .setMessage("实测定论（2026-11-22 真机）：触发后设备会\n"
                        + "· 底部白光闪烁\n"
                        + "· 关掉当前 Wi-Fi，改开热点 Phicomm_R1_xxxx（无密码）\n"
                        + "· 5 分钟后只关热点，不会自己连回原来的网络\n\n"
                        + "也就是说：点下去这一刻，App 与设备就彻底失联了 —— "
                        + "ADB、网页控制、播放控制全部不能再用。\n\n"
                        + "接下来你必须用手机 WLAN 连它的热点，在配网页里重新选 Wi-Fi。"
                        + "准备好了再点确认。")
                .setNegativeButton("取消", null)
                .setPositiveButton("我已准备好，进入", (d, w) -> doEnter())
                .show();
    }

    private void doEnter() {
        appendLog("enter → service call msgcenter 2 i32 262144 i32 1");
        new Thread(() -> {
            final String r = NetCtl.enterConfigMode();
            runOnUiThread(() -> {
                appendLog("enter ← " + brief(r));
                // ★ 强引导：不再假装 App 还能继续下发。设备此刻已脱离局域网，
                //   把界面直接切成"收尾指引"，并把配网页地址摆到最显眼的位置。
                showHandoff(r);
            });
        }, "net-enter").start();
    }

    /** 触发配网后的收尾页：只讲一件事 —— 用手机连热点去配网页。 */
    private void showHandoff(String result) {
        String apUrl = "http://" + NetCtl.apGateway(this) + ":" + NetCtl.AP_PORT + "/";
        new AlertDialog.Builder(this)
                .setTitle("设备已进入配网模式")
                .setMessage("底层返回：" + brief(result) + "\n\n"
                        + "现在设备已经不在你家的 Wi-Fi 上了，App 这边断得干干净净 —— "
                        + "这是设计行为，不是故障。\n\n"
                        + "接下来 3 步：\n"
                        + "1) 手机「设置 → WLAN」连 " + NetCtl.AP_PREFIX + "xxxx（无密码）\n"
                        + "2) 浏览器打开 " + apUrl + "\n"
                        + "3) 在页面里选你家 Wi-Fi、输密码，提交\n\n"
                        + "提交成功后设备会自己连回家里网络，热点消失即成功。\n"
                        + "如果 5 分钟没配，热点会自动关闭，设备会停在「无网络」状态 —— "
                        + "此时长按按键 5 秒可以重新进入。")
                .setNegativeButton("知道了", null)
                .setPositiveButton("打开 WLAN 设置", (d, w) -> openWifiSettings())
                .show();

        apHint.setText("设备已进入配网态（已脱离局域网）。\n"
                + "请用手机连热点 " + NetCtl.AP_PREFIX + "xxxx，再打开 " + apUrl);
        startCountdown();
        // 10 秒后自动重新检测一次：设备若已掉线，页面会显示"设备不在线"
        startDeadlineHint();
    }

    /** 延时把页面提示刷新成"设备已离线，去接热点" */
    private void startDeadlineHint() {
        ui.postDelayed(() -> {
            if (!isFinishing()) probe();
        }, 10000);
    }

    // ==================== 列表 ====================

    private void fetchList() {
        listHint.setText("请求设备扫描（约 5 秒）…");
        new Thread(() -> {
            final String raw = NetCtl.fetchWifiList(NetworkActivity.this);
            final java.util.List<String[]> parsed = parseList(raw);
            runOnUiThread(() -> {
                appendLog("/api/wifilist → " + brief(raw));
                if (parsed.isEmpty()) {
                    listHint.setText("设备没返回列表：" + brief(raw)
                            + "\n（多半是手机还没连上 " + NetCtl.AP_PREFIX + "xxxx 热点）");
                    return;
                }
                list.removeAllViews();
                for (String[] ap : parsed) addRow(ap);
                listHint.setText("设备扫到 " + parsed.size() + " 个（点一条自动填入）");
            });
        }, "net-scan").start();
    }

    /** 解析 WifiListItem[] JSON：{ssid, mac, level, type/secure} */
    private static java.util.List<String[]> parseList(String json) {
        java.util.List<String[]> out = new java.util.ArrayList<>();
        if (json == null) return out;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "\\{[^{}]*\"ssid\"\\s*:\\s*\"([^\"]*)\"[^{}]*\\}").matcher(json);
        java.util.LinkedHashMap<String, String[]> uniq = new java.util.LinkedHashMap<>();
        while (m.find()) {
            String obj = m.group();
            String ssid = m.group(1);
            if (ssid.isEmpty() || uniq.containsKey(ssid)) continue;
            String mac = pick(obj, "mac");
            String lv = pick(obj, "level");
            String sec = pick(obj, "secure");
            if (sec.isEmpty()) sec = pick(obj, "type");
            uniq.put(ssid, new String[]{ssid, mac, lv, sec});
        }
        out.addAll(uniq.values());
        return out;
    }

    private static String pick(String obj, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "\"" + key + "\"\\s*:\\s*\"?([^\",}]*)").matcher(obj);
        return m.find() ? m.group(1) : "";
    }

    private void addRow(final String[] ap) {
        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 9), 0, Ui.dp(this, 9));
        TextView tv = Ui.text(this, ap[0], 13f, Ui.color(this, R.color.tx));
        row.addView(tv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        String meta = (ap[2].isEmpty() ? "" : ap[2] + "dBm ")
                + shortSec(ap[3]);
        row.addView(Ui.text(this, meta, 10f, Ui.color(this, R.color.tx3)));
        row.setOnClickListener(v -> {
            ssidInput.setText(ap[0]);
            if (!ap[1].isEmpty()) bssidInput.setText(ap[1]);
            secure = normSec(ap[3]);
            secBtn.setText(secure);
            toast("已选 " + ap[0]);
        });
        list.addView(row, Ui.matchWrap());
        list.addView(Ui.divider(this));
    }

    private static String shortSec(String s) {
        String u = s == null ? "" : s.toUpperCase();
        if (u.contains("WPA3")) return "WPA3";
        if (u.contains("WPA2")) return "WPA2";
        if (u.contains("WPA")) return "WPA";
        if (u.contains("WEP")) return "WEP";
        return "开放";
    }

    /** 归一到原厂认识的四个值：WPA / WEP / INSECURE（WPA3 原厂降级按 WPA 处理） */
    private static String normSec(String s) {
        String u = s == null ? "" : s.toUpperCase();
        if (u.contains("WEP")) return "WEP";
        if (u.contains("WPA") || u.contains("SAE")) return "WPA";
        return "INSECURE";
    }

    private void cycleSec() {
        String[] all = {"WPA", "WEP", "INSECURE"};
        int i = 0;
        for (int k = 0; k < all.length; k++) if (all[k].equals(secure)) i = k;
        secure = all[(i + 1) % all.length];
        secBtn.setText("INSECURE".equals(secure) ? "开放(无密码)" : secure);
    }

    // ==================== 下发 ====================

    private void doConfig() {
        final String ssid = ssidInput.getText().toString().trim();
        final String pwd = pwdInput.getText().toString();
        final String bssid = bssidInput.getText().toString().trim();

        if (ssid.isEmpty()) { toast("请填 SSID"); return; }
        if (!"INSECURE".equals(secure) && pwd.isEmpty()) {
            toast("请填密码（开放网络请把加密切成「开放」）");
            return;
        }
        if (!NetCtl.onConfigAp(this) || !NetCtl.apReachable(this)) {
            new AlertDialog.Builder(this)
                    .setTitle("还没连上配网热点")
                    .setMessage("要下发凭据，手机必须先连上设备的配网热点 "
                            + NetCtl.AP_PREFIX + "xxxx（无密码），"
                            + "这样 App 才能直接跟设备的配网服务对话。\n\n"
                            + "现在的状态：\n" + apHint.getText())
                    .setNegativeButton("取消", null)
                    .setPositiveButton("打开 WLAN 设置", (d, w) -> openWifiSettings())
                    .show();
            return;
        }

        // ★ AP 侧 POST /api/configwifi 的 pwd 字段要求 AES 密文，密钥在 ROM 侧
        //   libnetctl_aes.so 里，App 拿不到 → 这条路只能用设备自带的网页下发。
        //   我们退而求其次：把 SSID/密码填好，直接把官方配网页打开。
        new AlertDialog.Builder(this)
                .setTitle("交给设备自己的配网页下发")
                .setMessage("设备的配网服务要求密码是加密串，密钥烧在系统 libnetctl_aes.so 里，App 取不到，"
                        + "所以这一步不能由 App 代发。\n\n"
                        + "点「打开配网页」会用浏览器打开 http://" + NetCtl.apGateway(this) + ":"
                        + NetCtl.AP_PORT + "/ ，在页面里选 Wi-Fi、输密码即可 —— "
                        + "这就是原厂和小飞用的同一套页面。\n\n"
                        + "要下发的是：\n"
                        + "  SSID：" + ssid + "\n"
                        + "  加密：" + ("INSECURE".equals(secure) ? "开放" : secure) + "\n"
                        + "  密码：" + (pwd.isEmpty() ? "(无)" : "已填，请复制后粘贴"))
                .setNegativeButton("取消", null)
                .setNeutralButton("复制密码", (d, w) -> copyPwd(pwd))
                .setPositiveButton("打开配网页", (d, w) -> openApPage())
                .show();
    }

    private void copyPwd(String pwd) {
        if (pwd == null || pwd.isEmpty()) { toast("没有密码可复制"); return; }
        android.content.ClipboardManager cm =
                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        cm.setPrimaryClip(android.content.ClipData.newPlainText("wifi_pwd", pwd));
        toast("密码已复制到剪贴板");
    }

    private void openApPage() {
        if (!NetCtl.apReachable(this)) {
            toast("配网口不可达：先把手机 WLAN 连到 " + NetCtl.AP_PREFIX + "xxxx");
            return;
        }
        try {
            startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("http://" + NetCtl.apGateway(this) + ":" + NetCtl.AP_PORT + "/")));
        } catch (Throwable t) {
            toast("没有可用浏览器：" + t);
        }
    }

    private void openWifiSettings() {
        try {
            startActivity(new android.content.Intent(
                    android.provider.Settings.ACTION_WIFI_SETTINGS));
        } catch (Throwable t) {
            toast("打不开系统设置：" + t);
        }
    }

    // ==================== 杂项 ====================

    private void appendLog(String s) {
        CharSequence old = log.getText();
        String add = "[" + new java.text.SimpleDateFormat("HH:mm:ss",
                java.util.Locale.US).format(new java.util.Date()) + "] " + s;
        String all = old.length() == 0 ? add : old + "\n" + add;
        if (all.length() > 6000) all = all.substring(all.length() - 6000);
        log.setText(all);
    }

    private static String brief(String s) {
        if (s == null) return "(空)";
        s = s.trim().replaceAll("\\s+", " ");
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }

    private void toast(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }
}
