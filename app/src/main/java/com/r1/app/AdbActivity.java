package com.r1.app;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * ADB 控制台（复刻小飞控制器里"能直接操作音箱"的那部分，并做得更实用）。
 *
 * 相比初版加了什么
 * ----------------
 *   1. **常驻 shell 通道**：一次握手，后续命令几十毫秒返回（原来每条命令都重连）
 *   2. **命令历史**：↑↓ 回填 + 最近 6 条做成 chips，落 SharedPreferences
 *   3. **命令收藏夹**：7 组预设（设备/网络/进程/应用包/日志/系统/危险）
 *   4. **设备快照**：一次拉全型号、固件、序列号、Wi-Fi IP、路由、运行时长
 *   5. **输出分流**：每条命令一个独立块，带耗时与退出码，可选中复制
 *   6. **危险命令二次确认**：预设和手输都过一遍粗筛
 *   7. **长命令不阻塞**：超时只放弃等待，通道继续可用
 *
 * 8. **连接参数自己填**（复刻小飞）：本页有 IP:端口 输入框 + 连接/断开按钮，
 *    不依赖"先在连接页连一次"。ADB 和 Hub 是两条独立通道，
 *    用户想单独调试 ADB 时不该被 Hub 状态绑住。
 * 9. **四个标签页**（复刻小飞）：控制台 / 设备信息 / 文件管理 / 应用管理。
 *
 * R1 是 Android 5.1 + toybox，预设命令都实测过（没有 awk/tr/wc）。
 */
public class AdbActivity extends Activity {

    /** 一条命令的预设 */
    private static final class Preset {
        final String group;
        final String label;
        final String cmd;
        final boolean danger;

        Preset(String g, String l, String c, boolean d) {
            group = g;
            label = l;
            cmd = c;
            danger = d;
        }
    }

    private static final String PM_CMD = "CLASSPATH=/system/framework/pm.jar app_process /system/bin com.android.commands.pm.Pm";

    private static final List<Preset> PRESETS = Arrays.asList(
            // 设备（全部实测兼容 R1 Android 5.1 + toybox）
            new Preset("设备", "全部属性", "getprop", false),
            new Preset("设备", "固件版本", "getprop ro.build.display.id", false),
            new Preset("设备", "序列号", "getprop ro.serialno", false),
            new Preset("设备", "运行时长", "cat /proc/uptime", false),
            new Preset("设备", "内存占用", "cat /proc/meminfo | grep -E 'MemTotal|MemFree|Cached'", false),
            new Preset("设备", "存储分区", "df /data /system", false),
            new Preset("设备", "CPU 频率", "cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq", false),
            // 网络
            new Preset("网络", "IP 地址", "ip addr show wlan0", false),
            new Preset("网络", "路由表", "ip route", false),
            new Preset("网络", "监听端口", "netstat -an", false),
            new Preset("网络", "Wi-Fi 详情", "dumpsys wifi | grep -m5 mWifiInfo", false),
            new Preset("网络", "DNS 配置", "getprop | grep dns", false),
            new Preset("网络", "重启 Wi-Fi", "svc wifi disable; sleep 2; svc wifi enable", true),
            // 进程与服务
            new Preset("进程", "全部进程", "ps", false),
            new Preset("进程", "音箱相关", "ps | grep phicomm", false),
            new Preset("进程", "前台 Activity", "dumpsys activity | grep -m3 mFocusedActivity", false),
            new Preset("进程", "启动 EchoService", "am startservice com.phicomm.speaker.player/.EchoService", false),
            new Preset("进程", "启动语音服务", "am startservice com.phicomm.speaker.device/.ui.service.WindowsService", false),
            new Preset("进程", "重启 player 服务", "am force-stop com.phicomm.speaker.player && am startservice com.phicomm.speaker.player/.EchoService", true),
            new Preset("进程", "重启 device 服务", "am force-stop com.phicomm.speaker.device && am startservice com.phicomm.speaker.device/.ui.service.WindowsService", true),
            // 应用包（R1 的 /system/bin/pm 失效，统一走 pm.jar）
            new Preset("应用包", "第三方应用", PM_CMD + " list packages -3", false),
            new Preset("应用包", "phicomm 包", PM_CMD + " list packages phicomm", false),
            new Preset("应用包", "全部应用", PM_CMD + " list packages", false),
            new Preset("应用包", "EchoService 路径", PM_CMD + " path com.phicomm.speaker.player", false),
            // 日志
            new Preset("日志", "最近 100 行", "logcat -d -t 100", false),
            new Preset("日志", "只看错误", "logcat -d -t 200 | grep -E ' E |FATAL'", false),
            new Preset("日志", "清空 logcat", "logcat -c", false),
            // 系统
            new Preset("系统", "Wi-Fi 开关状态", "settings get global wifi_on", false),
            new Preset("系统", "屏幕尺寸", "wm size", false),
            new Preset("系统", "电源键测试", "input keyevent 26", false),
            // 危险
            new Preset("危险", "重启设备", "reboot", true)
    );

    private String host;
    private int port = 5555;
    private AdbShell adb;

    /** 当前标签：0 控制台 1 设备信息 2 文件管理 3 应用管理 */
    private int tab = 0;
    private LinearLayout tabBar;
    private LinearLayout pageConsole, pageInfo, pageFiles, pageApps;
    private EditText ipInput;
    private EditText cmdInput;
    private LinearLayout outContainer;
    private ScrollView outScroll;
    private TextView statusLabel;
    private TextView snapshotBox;
    private LinearLayout chipRow;
    private SharedPreferences sp;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<String> history = new ArrayList<>();
    private int historyCursor = -1;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        host = getIntent().getStringExtra("ip");
        if (host == null || host.isEmpty()) host = new Prefs(this).lastIp();
        sp = getSharedPreferences("r1_adb", MODE_PRIVATE);

        buildUi();
        loadHistory();
        // 有地址就直接连；没有就先让用户填（不再盲目连一个空地址）
        if (host != null && !host.isEmpty()) {
            connect();
        } else {
            statusLabel.setText("请填设备地址");
        }
    }

    // ==================== UI ====================

    private void buildUi() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.color(this, R.color.bg));

        LinearLayout bar = Ui.row(this);
        bar.setBackgroundColor(Ui.color(this, R.color.bgElev));
        int p = Ui.dp(this, 12);
        bar.setPadding(p, Ui.dp(this, 38), p, p);
        TextView back = Ui.text(this, "‹", 28f, Ui.color(this, R.color.tx));
        back.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 14), 0);
        back.setOnClickListener(v -> finish());
        bar.addView(back);
        TextView title = Ui.text(this, "ADB 控制台", 18f, Ui.color(this, R.color.tx));
        title.setTypeface(title.getTypeface(), Typeface.BOLD);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        statusLabel = Ui.text(this, "未连接", 11f, Ui.color(this, R.color.tx3));
        bar.addView(statusLabel);
        root.addView(bar);

        // ---- 连接栏：地址自己填（复刻小飞，ADB 与 Hub 是两条独立通道）----
        LinearLayout conn = Ui.column(this);
        int cp = Ui.dp(this, 12);
        conn.setPadding(cp, Ui.dp(this, 10), cp, Ui.dp(this, 6));

        LinearLayout addrRow = Ui.row(this);
        ipInput = new EditText(this);
        String saved = sp.getString("addr", "");
        if (saved.isEmpty()) saved = (host == null || host.isEmpty()) ? "" : host + ":" + port;
        ipInput.setText(saved);
        ipInput.setHint("设备地址，如 192.168.1.100:5555");
        ipInput.setHintTextColor(Ui.color(this, R.color.tx3));
        ipInput.setTextColor(Ui.color(this, R.color.tx));
        ipInput.setTextSize(13f);
        ipInput.setTypeface(Typeface.MONOSPACE);
        ipInput.setSingleLine(true);
        ipInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        ipInput.setBackground(Ui.roundStroke(this, Ui.color(this, R.color.card2),
                Ui.color(this, R.color.line), 10f));
        int ap = Ui.dp(this, 10);
        ipInput.setPadding(ap, ap, ap, ap);
        addrRow.addView(ipInput, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button btnConnect = Ui.button(this, "连接", true);
        btnConnect.setOnClickListener(v -> connect());
        LinearLayout.LayoutParams bcLp = Ui.wrapWrap();
        bcLp.leftMargin = Ui.dp(this, 8);
        addrRow.addView(btnConnect, bcLp);

        Button btnDisc = Ui.button(this, "断开", false);
        btnDisc.setTextColor(0xFFFF4D4F);
        btnDisc.setOnClickListener(v -> disconnect());
        LinearLayout.LayoutParams bdLp = Ui.wrapWrap();
        bdLp.leftMargin = Ui.dp(this, 6);
        addrRow.addView(btnDisc, bdLp);
        conn.addView(addrRow);

        // ---- 标签栏 ----
        tabBar = Ui.row(this);
        tabBar.setBackgroundColor(Ui.color(this, R.color.bgElev));
        LinearLayout.LayoutParams tbLp = Ui.matchWrap();
        tbLp.topMargin = Ui.dp(this, 4);
        conn.addView(tabBar, tbLp);
        root.addView(conn);

        buildTabs();

        final ScrollView page = new ScrollView(this);
        LinearLayout body = Ui.column(this);
        body.setPadding(Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12), Ui.dp(this, 12));

        // ---- 设备快照 ----
        LinearLayout snapCard = Ui.card(this);
        snapCard.addView(Ui.cardHeader(this, "设备快照", null));
        snapshotBox = Ui.text(this, "点\"刷新快照\"读取", 11f, Ui.color(this, R.color.tx2));
        snapshotBox.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams sLp = Ui.matchWrap();
        sLp.topMargin = Ui.dp(this, 8);
        snapCard.addView(snapshotBox, sLp);

        LinearLayout snapBtns = Ui.row(this);
        Button snap = Ui.button(this, "刷新快照", true);
        snap.setOnClickListener(v -> refreshSnapshot());
        snapBtns.addView(snap, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button clear = Ui.button(this, "清空输出", false);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.leftMargin = Ui.dp(this, 8);
        clear.setOnClickListener(v -> outContainer.removeAllViews());
        snapBtns.addView(clear, clp);
        LinearLayout.LayoutParams sbLp = Ui.matchWrap();
        sbLp.topMargin = Ui.dp(this, 10);
        snapCard.addView(snapBtns, sbLp);
        body.addView(snapCard);

        // ---- 命令收藏夹（横向滚动 chips）----
        LinearLayout groupCard = Ui.card(this);
        groupCard.addView(Ui.cardHeader(this, "命令收藏夹", null));
        for (final String g : new String[]{"设备", "网络", "进程", "应用包", "日志", "系统", "危险"}) {
            HorizontalScrollView hsv = new HorizontalScrollView(this);
            hsv.setHorizontalScrollBarEnabled(false);
            LinearLayout row = Ui.row(this);
            TextView tag = Ui.text(this, g, 11f, Ui.color(this, R.color.tx3));
            tag.setWidth(Ui.dp(this, 48));
            row.addView(tag);
            for (final Preset pr : PRESETS) {
                if (!pr.group.equals(g)) continue;
                Button chip = Ui.button(this, pr.label, false);
                chip.setTextSize(11f);
                if (pr.danger) {
                    chip.setTextColor(0xFFFF4D4F);
                }
                chip.setOnClickListener(v -> runPreset(pr));
                LinearLayout.LayoutParams chLp = Ui.wrapWrap();
                chLp.rightMargin = Ui.dp(this, 6);
                row.addView(chip, chLp);
            }
            hsv.addView(row);
            LinearLayout.LayoutParams hLp = Ui.matchWrap();
            hLp.topMargin = Ui.dp(this, 6);
            groupCard.addView(hsv, hLp);
        }
        body.addView(groupCard);

        // ---- 命令行 ----
        LinearLayout inputCard = Ui.card(this);
        inputCard.addView(Ui.cardHeader(this, "命令行", null));
        cmdInput = new EditText(this);
        cmdInput.setHint("shell 命令，回车执行");
        cmdInput.setHintTextColor(Ui.color(this, R.color.tx3));
        cmdInput.setTextColor(Ui.color(this, R.color.tx));
        cmdInput.setTextSize(13f);
        cmdInput.setTypeface(Typeface.MONOSPACE);
        cmdInput.setSingleLine(true);
        cmdInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        cmdInput.setBackground(Ui.roundStroke(this, Ui.color(this, R.color.card2),
                Ui.color(this, R.color.line), 10f));
        int ip = Ui.dp(this, 10);
        cmdInput.setPadding(ip, ip, ip, ip);
        LinearLayout.LayoutParams inLp = Ui.matchWrap();
        inLp.topMargin = Ui.dp(this, 8);
        inputCard.addView(cmdInput, inLp);

        LinearLayout actRow = Ui.row(this);
        Button run = Ui.button(this, "执行", true);
        run.setOnClickListener(v -> runCmd(cmdInput.getText().toString().trim()));
        actRow.addView(run, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button prev = Ui.button(this, "↑", false);
        prev.setOnClickListener(v -> browseHistory(-1));
        LinearLayout.LayoutParams plp = Ui.wrapWrap();
        plp.leftMargin = Ui.dp(this, 8);
        actRow.addView(prev, plp);
        Button next = Ui.button(this, "↓", false);
        next.setOnClickListener(v -> browseHistory(1));
        LinearLayout.LayoutParams nlp = Ui.wrapWrap();
        nlp.leftMargin = Ui.dp(this, 6);
        actRow.addView(next, nlp);
        LinearLayout.LayoutParams aLp = Ui.matchWrap();
        aLp.topMargin = Ui.dp(this, 8);
        inputCard.addView(actRow, aLp);

        chipRow = Ui.row(this);
        LinearLayout.LayoutParams chRowLp = Ui.matchWrap();
        chRowLp.topMargin = Ui.dp(this, 8);
        inputCard.addView(chipRow, chRowLp);
        body.addView(inputCard);

        // ---- 输出 ----
        LinearLayout outCard = Ui.card(this);
        outCard.addView(Ui.cardHeader(this, "输出", null));
        outScroll = new ScrollView(this);
        outScroll.setBackgroundColor(android.graphics.Color.parseColor("#0A0E12"));
        outContainer = Ui.column(this);
        int op = Ui.dp(this, 10);
        outContainer.setPadding(op, op, op, op);
        outScroll.addView(outContainer);
        LinearLayout.LayoutParams oLp = Ui.matchWrap();
        oLp.topMargin = Ui.dp(this, 8);
        outCard.addView(outScroll, oLp);
        body.addView(outCard);

        // ★ body 就是"控制台"标签页的内容，只能有一个 parent。
        //   1.1.0 时它先 page.addView(body) 又 pages.addView(pageConsole=body)，
        //   直接 IllegalStateException：本页根本进不去。
        pageConsole = body;

        // 另外三个标签页（延迟到首次切换时构建，避免一进来就跑一堆命令）
        pageInfo = Ui.column(this);
        pageFiles = Ui.column(this);
        pageApps = Ui.column(this);

        LinearLayout pages = Ui.column(this);
        pages.addView(pageConsole, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pages.addView(pageInfo, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pages.addView(pageFiles, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pages.addView(pageApps, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        ScrollView allPages = new ScrollView(this);
        allPages.addView(pages);
        root.addView(allPages, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        switchTab(0);
        setContentView(root);
    }

    // ==================== 标签页 ====================

    private static final String[] TAB_NAMES = {"控制台", "设备信息", "文件管理", "应用管理"};

    private void buildTabs() {
        tabBar.removeAllViews();
        for (int i = 0; i < TAB_NAMES.length; i++) {
            final int idx = i;
            TextView t = Ui.text(this, TAB_NAMES[i], 13f, Ui.color(this, R.color.tx2));
            t.setGravity(android.view.Gravity.CENTER);
            t.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
            t.setOnClickListener(v -> switchTab(idx));
            tabBar.addView(t, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        styleTabs();
    }

    private void styleTabs() {
        for (int i = 0; i < tabBar.getChildCount(); i++) {
            TextView t = (TextView) tabBar.getChildAt(i);
            boolean on = i == tab;
            t.setTextColor(on ? 0xFF36D1DC : Ui.color(this, R.color.tx3));
            t.setTypeface(Typeface.DEFAULT, on ? Typeface.BOLD : Typeface.NORMAL);
            // 选中项：青色文字 + 底部 2dp 青线（不用下划线，汉字下划线很难看）
            if (on) {
                android.graphics.drawable.GradientDrawable bg =
                        new android.graphics.drawable.GradientDrawable();
                bg.setColor(0x00000000);
                bg.setStroke(Ui.dp(this, 2), 0xFF36D1DC);
                bg.setCornerRadius(Ui.dp(this, 2));
                t.setBackground(bg);
            } else {
                t.setBackground(null);
            }
        }
    }

    private void switchTab(int idx) {
        tab = idx;
        styleTabs();
        if (pageConsole != null) pageConsole.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        if (pageInfo != null) pageInfo.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        if (pageFiles != null) pageFiles.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        if (pageApps != null) pageApps.setVisibility(idx == 3 ? View.VISIBLE : View.GONE);
        if (idx == 1) renderInfoTab();
        if (idx == 2) renderFilesTab();
        if (idx == 3) renderAppsTab();
    }

    // ==================== 标签页 1：设备信息 ====================

    private void renderInfoTab() {
        pageInfo.removeAllViews();
        LinearLayout card = Ui.card(this);
        card.addView(Ui.cardHeader(this, "设备信息", null));

        if (adb == null || !adb.connected()) {
            card.addView(Ui.text(this, "未连接。先在顶部填地址并连接。", 12f,
                    Ui.color(this, R.color.tx3)));
            pageInfo.addView(card);
            return;
        }

        final TextView out = Ui.text(this, "读取中…", 11f, Ui.color(this, R.color.tx2));
        out.setTypeface(Typeface.MONOSPACE);
        LinearLayout.LayoutParams oLp = Ui.matchWrap();
        oLp.topMargin = Ui.dp(this, 8);
        card.addView(out, oLp);

        Button re = Ui.button(this, "重新读取", false);
        re.setOnClickListener(v -> renderInfoTab());
        LinearLayout.LayoutParams rLp = Ui.matchWrap();
        rLp.topMargin = Ui.dp(this, 8);
        card.addView(re, rLp);
        pageInfo.addView(card);

        new Thread(() -> {
            final List<String[]> rows = adb.snapshot();
            // 再补几条设备信息页常见的
            rows.add(new String[]{"存储 /data", df(adb, "/data")});
            rows.add(new String[]{"存储 /system", df(adb, "/system")});
            rows.add(new String[]{"CPU 核心", adb.exec("cat /proc/cpuinfo | grep -c processor", 8000).out.trim()});
            rows.add(new String[]{"屏幕分辨率", adb.exec("wm size", 8000).out.trim()});
            ui.post(() -> {
                StringBuilder sb = new StringBuilder();
                for (String[] kv : rows) {
                    sb.append(pad(kv[0], 11)).append(kv[1]).append('\n');
                }
                out.setText(sb.toString().trim());
            });
        }, "adb-info").start();
    }

    private static String df(AdbShell a, String path) {
        AdbShell.Result r = a.exec("df " + path, 8000);
        String[] lines = r.out.split("\n");
        return lines.length > 1 ? lines[1].trim() : "-";
    }

    // ==================== 标签页 2：文件管理 ====================

    private String curDir = "/data/local/tmp";
    private boolean pendingAutoInstall = false;

    private void renderFilesTab() {
        pageFiles.removeAllViews();

        // ---- 新机开荒：APK 推送与安装快捷卡（不依赖 8080 端口，纯 ADB 通道）----
        LinearLayout apkCard = Ui.card(this);
        apkCard.addView(Ui.cardHeader(this, "APK 安装与服务启用",
                "走纯 ADB 通道传输与安装；新设备尚未安装改造端时可直接从这里部署"));
        if (adb != null && adb.connected()) {
            LinearLayout opRow = Ui.row(this);
            Button installBtn = Ui.button(this, "选择并安装 APK", true);
            installBtn.setOnClickListener(v -> {
                pendingAutoInstall = true;
                pickUploadFile("选择要推送并安装的 APK", "*/*");
            });
            opRow.addView(installBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button pushOnlyBtn = Ui.button(this, "仅推送文件", false);
            pushOnlyBtn.setOnClickListener(v -> {
                pendingAutoInstall = false;
                pickUploadFile("选择要推送到 " + curDir + " 的文件", "*/*");
            });
            LinearLayout.LayoutParams poLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            poLp.leftMargin = Ui.dp(this, 8);
            opRow.addView(pushOnlyBtn, poLp);
            LinearLayout.LayoutParams orLp = Ui.matchWrap();
            orLp.topMargin = Ui.dp(this, 10);
            apkCard.addView(opRow, orLp);

            LinearLayout svcRow = Ui.row(this);
            Button startEcho = Ui.button(this, "启动 EchoService (8080)", false);
            startEcho.setTextSize(11f);
            startEcho.setOnClickListener(v -> runServiceAction("启动 EchoService",
                    "am force-stop com.phicomm.speaker.player && am startservice com.phicomm.speaker.player/.EchoService"));
            svcRow.addView(startEcho, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            Button startDev = Ui.button(this, "启动语音服务 (18080)", false);
            startDev.setTextSize(11f);
            startDev.setOnClickListener(v -> runServiceAction("启动语音服务",
                    "am force-stop com.phicomm.speaker.device && am startservice com.phicomm.speaker.device/.ui.service.WindowsService"));
            LinearLayout.LayoutParams sdLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            sdLp.leftMargin = Ui.dp(this, 8);
            svcRow.addView(startDev, sdLp);
            LinearLayout.LayoutParams srLp = Ui.matchWrap();
            srLp.topMargin = Ui.dp(this, 8);
            apkCard.addView(svcRow, srLp);
        } else {
            apkCard.addView(Ui.text(this, "请先在顶部连接 ADB。", 12f, Ui.color(this, R.color.tx3)));
        }
        pageFiles.addView(apkCard);

        LinearLayout card = Ui.card(this);
        card.addView(Ui.cardHeader(this, "目录浏览", "点 ⋯ 或长按可管理文件/文件夹"));

        if (adb == null || !adb.connected()) {
            card.addView(Ui.text(this, "未连接。", 12f, Ui.color(this, R.color.tx3)));
            pageFiles.addView(card);
            return;
        }

        // 路径栏 + 上一级 + 进入
        LinearLayout pathRow = Ui.row(this);
        final EditText path = new EditText(this);
        path.setText(curDir);
        path.setTextSize(12f);
        path.setTypeface(Typeface.MONOSPACE);
        path.setSingleLine(true);
        path.setTextColor(Ui.color(this, R.color.tx));
        path.setBackground(Ui.roundStroke(this, Ui.color(this, R.color.card2),
                Ui.color(this, R.color.line), 8f));
        int pp = Ui.dp(this, 8);
        path.setPadding(pp, pp, pp, pp);
        pathRow.addView(path, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button up = Ui.button(this, "↑", false);
        up.setOnClickListener(v -> {
            if (!"/".equals(curDir)) {
                curDir = parentDir(curDir);
                renderFilesTab();
            }
        });
        LinearLayout.LayoutParams upLp = Ui.wrapWrap();
        upLp.leftMargin = Ui.dp(this, 6);
        pathRow.addView(up, upLp);
        Button go = Ui.button(this, "进入", true);
        go.setOnClickListener(v -> {
            String next = path.getText().toString().trim();
            curDir = normalizeDir(next);
            renderFilesTab();
        });
        LinearLayout.LayoutParams goLp = Ui.wrapWrap();
        goLp.leftMargin = Ui.dp(this, 6);
        pathRow.addView(go, goLp);
        LinearLayout.LayoutParams prLp = Ui.matchWrap();
        prLp.topMargin = Ui.dp(this, 8);
        card.addView(pathRow, prLp);

        // 工具栏：新建文件夹 + 刷新
        LinearLayout toolsRow = Ui.row(this);
        Button mkdirBtn = Ui.button(this, "+ 新建文件夹", false);
        mkdirBtn.setTextSize(11f);
        mkdirBtn.setOnClickListener(v -> promptMkdir(curDir));
        toolsRow.addView(mkdirBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button refreshDirBtn = Ui.button(this, "↻ 刷新列表", false);
        refreshDirBtn.setTextSize(11f);
        refreshDirBtn.setOnClickListener(v -> renderFilesTab());
        LinearLayout.LayoutParams rdLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rdLp.leftMargin = Ui.dp(this, 8);
        toolsRow.addView(refreshDirBtn, rdLp);
        LinearLayout.LayoutParams trLp = Ui.matchWrap();
        trLp.topMargin = Ui.dp(this, 6);
        card.addView(toolsRow, trLp);

        // 常用目录快捷
        LinearLayout quick = Ui.row(this);
        for (final String d : new String[]{"/data/local/tmp", "/sdcard", "/system/app", "/data/app"}) {
            Button b = Ui.button(this, d, false);
            b.setTextSize(10f);
            b.setOnClickListener(v -> {
                curDir = d;
                renderFilesTab();
            });
            LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            bLp.rightMargin = Ui.dp(this, 6);
            quick.addView(b, bLp);
        }
        LinearLayout.LayoutParams qLp = Ui.matchWrap();
        qLp.topMargin = Ui.dp(this, 6);
        card.addView(quick, qLp);

        final LinearLayout list = Ui.column(this);
        LinearLayout.LayoutParams lLp = Ui.matchWrap();
        lLp.topMargin = Ui.dp(this, 8);
        card.addView(list, lLp);
        pageFiles.addView(card);

        final TextView hint = Ui.text(this, "读取中…", 11f, Ui.color(this, R.color.tx3));
        LinearLayout.LayoutParams hLp = Ui.matchWrap();
        hLp.topMargin = Ui.dp(this, 6);
        card.addView(hint, hLp);

        new Thread(() -> {
            String dirArg = curDir.endsWith("/") ? curDir : (curDir + "/");
            final AdbShell.Result r = adb.exec("ls -l " + shellQuote(dirArg), 12000);
            ui.post(() -> {
                list.removeAllViews();
                java.util.regex.Pattern lsPat = java.util.regex.Pattern.compile(
                        "^([dl\\-cbps][rwxstST\\-]{9})\\s+(?:\\d+\\s+)?\\S+\\s+\\S+(?:\\s+(\\d+|\\d+,\\s*\\d+))?\\s+(?:\\d{4}-\\d{2}-\\d{2}|[A-Z][a-z]{2}\\s+\\d{1,2})\\s+[\\d:]{4,5}\\s+(.+)$");
                String[] items = r.out.split("\n");
                int n = 0;
                for (String it : items) {
                    String line = it.trim();
                    if (line.isEmpty() || line.startsWith("total ")) continue;
                    java.util.regex.Matcher pm = lsPat.matcher(line);
                    if (!pm.matches()) continue;
                    String perms = pm.group(1);
                    String sizeStr = pm.group(2);
                    String rawName = pm.group(3).trim();
                    int arrow = rawName.indexOf(" -> ");
                    final String name = arrow > 0 ? rawName.substring(0, arrow).trim() : rawName;
                    if (name.isEmpty() || ".".equals(name) || "..".equals(name)) continue;

                    n++;
                    final boolean isSymlink = perms.startsWith("l");
                    final boolean dir = perms.startsWith("d") || isSymlink;
                    final boolean isApk = !dir && name.toLowerCase().endsWith(".apk");
                    final String full = joinPath(curDir, name);
                    String szTxt = "";
                    if (!dir && sizeStr != null) {
                        try {
                            long sz = Long.parseLong(sizeStr);
                            szTxt = sz >= 1048576 ? String.format("%.1f MB", sz / 1048576.0)
                                    : (sz >= 1024 ? String.format("%.0f KB", sz / 1024.0) : (sz + " B"));
                        } catch (Throwable ignore) { }
                    }

                    LinearLayout row = Ui.row(this);
                    row.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 4));
                    TextView tv = Ui.text(this,
                            (isSymlink ? "↪ " : (dir ? "▸ " : (isApk ? "[APK] " : "  ")))
                                    + name + (dir && !isSymlink ? "/" : ""),
                            12f,
                            dir ? 0xFF7FD1FF : (isApk ? 0xFF58D68D : Ui.color(this, R.color.tx2)));
                    tv.setTypeface(Typeface.MONOSPACE);
                    row.addView(tv, new LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    if (!szTxt.isEmpty()) {
                        TextView stv = Ui.text(this, szTxt, 10.5f, Ui.color(this, R.color.tx3));
                        stv.setTypeface(Typeface.MONOSPACE);
                        LinearLayout.LayoutParams stvLp = Ui.wrapWrap();
                        stvLp.rightMargin = Ui.dp(this, 4);
                        row.addView(stv, stvLp);
                    }
                    TextView more = Ui.text(this, "⋯", 16f, Ui.color(this, R.color.tx3));
                    more.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 6), Ui.dp(this, 4));
                    more.setOnClickListener(v -> {
                        if (dir) showDirActions(full, name, isSymlink);
                        else if (isApk) showApkActions(full, name);
                        else showFileActions(full, name);
                    });
                    row.addView(more);
                    if (dir) {
                        row.setOnClickListener(v -> {
                            curDir = full;
                            renderFilesTab();
                        });
                        row.setOnLongClickListener(v -> {
                            showDirActions(full, name, isSymlink);
                            return true;
                        });
                    } else if (isApk) {
                        row.setOnClickListener(v -> showApkActions(full, name));
                        row.setOnLongClickListener(v -> {
                            showApkActions(full, name);
                            return true;
                        });
                    } else {
                        row.setOnClickListener(v -> showFileActions(full, name));
                        row.setOnLongClickListener(v -> {
                            showFileActions(full, name);
                            return true;
                        });
                    }
                    list.addView(row, Ui.matchWrap());
                    if (n >= 200) break;
                }
                hint.setText(n == 0 ? "空目录或无权访问" : ("共 " + n + " 项" + (n >= 200 ? "（已截断）" : "")));
            });
        }, "adb-files").start();
    }

    private static String normalizeDir(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty() || "/".equals(s)) return "/";
        while (s.length() > 1 && s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s.startsWith("/") ? s : ("/" + s);
    }

    private static String parentDir(String path) {
        String s = normalizeDir(path);
        if ("/".equals(s)) return "/";
        int idx = s.lastIndexOf('/');
        return idx <= 0 ? "/" : s.substring(0, idx);
    }

    private static String joinPath(String dir, String name) {
        String d = normalizeDir(dir);
        return "/".equals(d) ? ("/" + name) : (d + "/" + name);
    }

    private static boolean isProtectedDir(String path) {
        String p = normalizeDir(path);
        for (String root : new String[]{
                "/", "/system", "/data", "/sdcard", "/storage", "/proc", "/sys", "/dev",
                "/etc", "/vendor", "/root", "/data/data", "/data/app", "/data/local", "/data/local/tmp"
        }) {
            if (root.equals(p)) return true;
        }
        return false;
    }

    private static boolean isValidEntryName(String name) {
        return name != null && !name.isEmpty()
                && !".".equals(name) && !"..".equals(name)
                && name.indexOf('/') < 0 && name.indexOf('\0') < 0
                && name.indexOf('\r') < 0 && name.indexOf('\n') < 0;
    }

    private static String shellQuote(String s) {
        return "'" + (s == null ? "" : s.replace("'", "'\\''")) + "'";
    }

    // ==================== 标签页 3：应用管理 ====================

    private String curAppsFlag = "-3";

    private void renderAppsTab() {
        pageApps.removeAllViews();
        LinearLayout card = Ui.card(this);
        card.addView(Ui.cardHeader(this, "应用管理", "支持安装 APK 到音箱，以及停用/卸载第三方应用"));

        if (adb == null || !adb.connected()) {
            card.addView(Ui.text(this, "未连接。", 12f, Ui.color(this, R.color.tx3)));
            pageApps.addView(card);
            return;
        }

        LinearLayout opRow = Ui.row(this);
        Button installBtn = Ui.button(this, "安装本地 APK", true);
        installBtn.setOnClickListener(v -> {
            pendingAutoInstall = true;
            pickUploadFile("选择要推送并安装的 APK", "*/*");
        });
        opRow.addView(installBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        final LinearLayout list = Ui.column(this);
        final TextView hint = Ui.text(this, "", 11f, Ui.color(this, R.color.tx3));

        Button refreshBtn = Ui.button(this, "刷新列表", false);
        refreshBtn.setOnClickListener(v -> loadApps(list, hint, curAppsFlag));
        LinearLayout.LayoutParams rfLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rfLp.leftMargin = Ui.dp(this, 8);
        opRow.addView(refreshBtn, rfLp);
        LinearLayout.LayoutParams orLp = Ui.matchWrap();
        orLp.topMargin = Ui.dp(this, 8);
        card.addView(opRow, orLp);

        LinearLayout filters = Ui.row(this);
        final Button third = Ui.button(this, "第三方", "-3".equals(curAppsFlag));
        final Button sys = Ui.button(this, "系统", "-s".equals(curAppsFlag));
        final Button all = Ui.button(this, "全部", "".equals(curAppsFlag));
        LinearLayout.LayoutParams fLp1 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        fLp1.rightMargin = Ui.dp(this, 6);
        LinearLayout.LayoutParams fLp2 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        fLp2.rightMargin = Ui.dp(this, 6);
        filters.addView(third, fLp1);
        filters.addView(sys, fLp2);
        filters.addView(all, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams flLp = Ui.matchWrap();
        flLp.topMargin = Ui.dp(this, 8);
        card.addView(filters, flLp);

        LinearLayout.LayoutParams lLp = Ui.matchWrap();
        lLp.topMargin = Ui.dp(this, 8);
        card.addView(list, lLp);
        LinearLayout.LayoutParams hLp = Ui.matchWrap();
        hLp.topMargin = Ui.dp(this, 6);
        card.addView(hint, hLp);
        pageApps.addView(card);

        third.setOnClickListener(v -> { curAppsFlag = "-3"; styleAppFilters(third, sys, all); loadApps(list, hint, "-3"); });
        sys.setOnClickListener(v -> { curAppsFlag = "-s"; styleAppFilters(third, sys, all); loadApps(list, hint, "-s"); });
        all.setOnClickListener(v -> { curAppsFlag = ""; styleAppFilters(third, sys, all); loadApps(list, hint, ""); });
        loadApps(list, hint, curAppsFlag);
    }

    private void styleAppFilters(Button third, Button sys, Button all) {
        styleFilterBtn(third, "-3".equals(curAppsFlag));
        styleFilterBtn(sys, "-s".equals(curAppsFlag));
        styleFilterBtn(all, "".equals(curAppsFlag));
    }

    private void styleFilterBtn(Button b, boolean on) {
        b.setTextColor(on ? android.graphics.Color.WHITE : Ui.color(this, R.color.tx));
        b.setBackground(Ui.round(this, Ui.color(this, on ? R.color.pri : R.color.card2), 10f));
    }

    private void loadApps(final LinearLayout list, final TextView hint, final String flag) {
        hint.setText("读取中…");
        new Thread(() -> {
            final AdbShell.Result r = adb.exec(PM_CMD + " list packages " + flag, 15000);
            ui.post(() -> {
                list.removeAllViews();
                java.util.List<String> pkgs = new ArrayList<>();
                for (String ln : r.out.split("\n")) {
                    String t = ln.trim();
                    if (t.startsWith("package:")) pkgs.add(t.substring(8));
                }
                java.util.Collections.sort(pkgs);
                hint.setText("共 " + pkgs.size() + " 个应用（点条目查看详情或卸载）");
                for (final String pkg : pkgs) {
                    LinearLayout row = Ui.row(this);
                    TextView tv = Ui.text(this, pkg, 12f, Ui.color(this, R.color.tx2));
                    tv.setTypeface(Typeface.MONOSPACE);
                    row.addView(tv, new LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    if ("-3".equals(flag)) {
                        Button un = Ui.button(this, "卸载", false);
                        un.setTextSize(10.5f);
                        un.setTextColor(0xFFFF4D4F);
                        un.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4));
                        un.setOnClickListener(v -> confirmUninstall(pkg, true, list, hint, flag));
                        LinearLayout.LayoutParams uLp = Ui.wrapWrap();
                        uLp.leftMargin = Ui.dp(this, 8);
                        row.addView(un, uLp);
                    }
                    row.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
                    row.setOnClickListener(v -> showPackage(pkg, list, hint, flag));
                    LinearLayout.LayoutParams rowLp = Ui.matchWrap();
                    list.addView(row, rowLp);
                }
            });
        }, "adb-apps").start();
    }

    private void showPackage(final String pkg, final LinearLayout list, final TextView hint, final String flag) {
        final AdbShell client = adb;
        if (client == null) return;
        new Thread(() -> {
            AdbShell.Result info = client.exec("dumpsys package " + shellQuote(pkg)
                    + " | grep -E 'versionName|versionCode|codePath|firstInstallTime|lastUpdateTime|flags='", 15000);
            AdbShell.Result path = client.exec(PM_CMD + " path " + shellQuote(pkg), 10000);
            final String pathOut = path.out.trim();
            final String infoOut = info.out.trim();
            final String text = infoOut + "\n" + pathOut;
            final boolean isSys = "-s".equals(flag) || infoOut.matches("(?s).*\\bSYSTEM\\b.*");
            final boolean canUninstall = "-3".equals(flag) || pathOut.contains("/data/app/");
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this)
                        .setTitle(pkg)
                        .setMessage(text)
                        .setPositiveButton("关闭", null)
                        .setNeutralButton("停用应用", (d, w) -> confirmDanger(
                                "停用 " + pkg, PM_CMD + " disable-user --user 0 " + shellQuote(pkg),
                                "应用将被停用（不会卸载，数据保留）。"));
                if (canUninstall) {
                    b.setNegativeButton(isSys ? "卸载更新" : "卸载应用",
                            (d, w) -> confirmUninstall(pkg, !isSys, list, hint, flag));
                }
                b.show();
            });
        }, "adb-pkg").start();
    }

    private void confirmUninstall(final String pkg, final boolean thirdParty,
                                  final LinearLayout list, final TextView hint, final String flag) {
        String title = (thirdParty ? "确认卸载第三方应用 " : "确认卸载更新 ") + pkg;
        String msg = thirdParty
                ? "将从音箱卸载 " + pkg + "（会清除该应用数据）。"
                : "将卸载 " + pkg + " 的用户更新并回退到系统原厂包。";
        new android.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(msg)
                .setNegativeButton("取消", null)
                .setPositiveButton("卸载", (d, w) -> {
                    final android.app.ProgressDialog dlg = new android.app.ProgressDialog(this);
                    dlg.setMessage("正在卸载 " + pkg + " …");
                    dlg.setCancelable(false);
                    dlg.show();
                    new Thread(() -> {
                        final AdbShell.Result res = adb.exec(PM_CMD + " uninstall " + shellQuote(pkg), 30000L);
                        ui.post(() -> {
                            try { dlg.dismiss(); } catch (Throwable ignore) { }
                            boolean ok = res.out.contains("Success");
                            new android.app.AlertDialog.Builder(this)
                                    .setTitle(ok ? ("已卸载：" + pkg) : ("卸载失败：" + pkg))
                                    .setMessage(res.out.trim().isEmpty() ? ("exit=" + res.code) : res.out.trim())
                                    .setPositiveButton("确定", null)
                                    .show();
                            if (ok) loadApps(list, hint, flag);
                        });
                    }, "adb-uninstall").start();
                })
                .show();
    }

    /** 危险动作统一确认（应用管理页也要用） */
    private void confirmDanger(String title, final String cmd, String msg) {
        new android.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(cmd + "\n\n" + msg)
                .setNegativeButton("取消", null)
                .setPositiveButton("执行", (d, w) -> doRun(cmd))
                .show();
    }

    // ==================== 连接 ====================

    /** 从输入框解析 "ip" 或 "ip:port" */
    private boolean parseAddr() {
        String raw = ipInput == null ? "" : ipInput.getText().toString().trim();
        if (raw.isEmpty()) raw = host == null ? "" : host;
        if (raw.isEmpty()) return false;
        int colon = raw.indexOf(':');
        if (colon > 0) {
            host = raw.substring(0, colon).trim();
            try {
                port = Integer.parseInt(raw.substring(colon + 1).trim());
            } catch (Exception e) {
                port = 5555;
            }
        } else {
            host = raw;
            port = 5555;
        }
        if (ipInput != null) ipInput.setText(host + ":" + port);
        sp.edit().putString("addr", host + ":" + port).apply();
        return host.length() > 0;
    }

    private void connect() {
        if (!parseAddr()) {
            statusLabel.setText("请先填设备地址");
            return;
        }
        if (adb != null) {
            adb.close();
            adb = null;
        }
        outContainer.removeAllViews();
        appendBlock("连接 ADB", "正在握手 " + host + ":" + port + " …", -1, -1, false);
        adb = new AdbShell(host, port, new AdbShell.Listener() {
            @Override
            public void onLog(String line) {
                ui.post(() -> statusLabel.setText(line.length() > 24 ? line.substring(0, 24) : line));
            }

            @Override
            public void onShellReady(final boolean ok, final String banner) {
                ui.post(() -> {
                    statusLabel.setText(ok ? "已连接" : "连接失败");
                    if (ok) {
                        appendBlock("握手结果", "ADB 就绪\n" + banner, -1, 0, false);
                        refreshSnapshot();
                    } else {
                        appendBlock("握手结果", "无法连接，检查：\n"
                                + "· 手机与音箱在同一 Wi-Fi\n"
                                + "· 音箱 5555 端口开放（老汪固件默认开）", -1, -1, true);
                    }
                });
            }

            @Override
            public void onClosed(String reason) {
                ui.post(() -> {
                    statusLabel.setText("已断开");
                    appendBlock("连接断开", reason, -1, -1, true);
                });
            }
        });
        adb.connect();
    }

    private void disconnect() {
        if (adb != null) {
            adb.close();
            adb = null;
        }
        statusLabel.setText("已断开");
        appendBlock("断开", "已主动断开 ADB 通道", -1, -1, false);
    }

    // ==================== 执行 ====================

    private void runPreset(final Preset pr) {
        if (pr.danger) {
            new android.app.AlertDialog.Builder(this)
                    .setTitle("确认执行")
                    .setMessage(pr.cmd + "\n\n这条命令会改变设备状态，可能断开连接。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("执行", (d, w) -> doRun(pr.cmd))
                    .show();
            return;
        }
        doRun(pr.cmd);
    }

    private void runCmd(final String cmd) {
        if (cmd.isEmpty()) return;
        if (isDangerous(cmd)) {
            new android.app.AlertDialog.Builder(this)
                    .setTitle("确认执行")
                    .setMessage(cmd + "\n\n这条命令会改变设备状态，可能断开连接。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("执行", (d, w) -> doRun(cmd))
                    .show();
            return;
        }
        doRun(cmd);
    }

    /** 手输也做一次粗筛，防手滑 */
    private static boolean isDangerous(String c) {
        String s = c.toLowerCase();
        return s.startsWith("reboot") || s.contains("wipe") || s.contains("rm -rf")
                || s.contains("format") || s.contains("force-stop")
                || s.startsWith("stop") || s.contains("pm uninstall");
    }

    private void doRun(final String cmd) {
        cmdInput.setText("");
        addHistory(cmd);
        final TextView body = appendBlock(cmd, "执行中…", -1, -1, false);
        new Thread(() -> {
            final AdbShell.Result r = adb == null
                    ? new AdbShell.Result(cmd, "ADB 未初始化", -1, 0, false)
                    : adb.exec(cmd, 30000);
            ui.post(() -> {
                body.setText(r.out.trim().isEmpty() ? "(无输出)" : r.out.trim());
                body.setTextColor(r.ok() ? 0xFF9AE6B4 : 0xFFFFB4AB);
                Object tag = body.getTag();
                if (tag instanceof TextView) {
                    TextView meta = (TextView) tag;
                    meta.setText((r.timeout ? "超时 " : "") + r.ms + "ms · exit=" + r.code);
                }
                scrollToBottom();
            });
        }, "adb-exec").start();
    }

    private void refreshSnapshot() {
        if (adb == null || !adb.connected()) {
            snapshotBox.setText("未连接，无法读取");
            return;
        }
        snapshotBox.setText("读取中…");
        new Thread(() -> {
            final List<String[]> rows = adb.snapshot();
            ui.post(() -> {
                StringBuilder sb = new StringBuilder();
                for (String[] kv : rows) {
                    sb.append(pad(kv[0], 10)).append(kv[1]).append('\n');
                }
                snapshotBox.setText(sb.toString().trim());
            });
        }, "adb-snapshot").start();
    }

    private static String pad(String s, int width) {
        StringBuilder sb = new StringBuilder(s);
        while (sb.length() < width) sb.append(' ');
        return sb.append(' ').toString();
    }

    // ==================== 输出块 ====================

    /** 返回正文 TextView；其 tag 指向同一块里显示耗时的 TextView */
    private TextView appendBlock(String title, String text, long ms, int code, boolean error) {
        LinearLayout box = Ui.column(this);

        LinearLayout head = Ui.row(this);
        TextView t = Ui.text(this, "$ " + title, 11f, 0xFF7FD1FF);
        t.setTypeface(Typeface.MONOSPACE);
        t.setSingleLine(true);
        head.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView meta = Ui.text(this, ms > 0 ? (ms + "ms · exit=" + code) : "", 10f, 0xFF6A7A88);
        head.addView(meta);
        box.addView(head);

        TextView body = Ui.text(this, text, 11f, error ? 0xFFFFB4AB : 0xFF9AE6B4);
        body.setTypeface(Typeface.MONOSPACE);
        body.setTextIsSelectable(true);
        LinearLayout.LayoutParams bLp = Ui.matchWrap();
        bLp.topMargin = Ui.dp(this, 3);
        box.addView(body, bLp);
        body.setTag(meta);

        LinearLayout.LayoutParams boxLp = Ui.matchWrap();
        boxLp.bottomMargin = Ui.dp(this, 12);
        outContainer.addView(box, boxLp);
        scrollToBottom();
        return body;
    }

    private void scrollToBottom() {
        outScroll.post(() -> outScroll.fullScroll(View.FOCUS_DOWN));
    }

    // ==================== 历史 ====================

    private void loadHistory() {
        history.clear();
        String raw = sp.getString("history", "");
        if (!raw.isEmpty()) {
            for (String s : raw.split("\n")) if (!s.trim().isEmpty()) history.add(s);
        }
        renderChips();
    }

    private void addHistory(String cmd) {
        history.remove(cmd);
        history.add(0, cmd);
        while (history.size() > 40) history.remove(history.size() - 1);
        historyCursor = -1;
        StringBuilder sb = new StringBuilder();
        for (String s : history) sb.append(s).append('\n');
        sp.edit().putString("history", sb.toString()).apply();
        renderChips();
    }

    private void renderChips() {
        chipRow.removeAllViews();
        int n = Math.min(history.size(), 6);
        for (int i = 0; i < n; i++) {
            final String h = history.get(i);
            String label = h.length() > 14 ? h.substring(0, 14) + "…" : h;
            Button chip = Ui.button(this, label, false);
            chip.setTextSize(10f);
            chip.setOnClickListener(v -> cmdInput.setText(h));
            LinearLayout.LayoutParams lp = Ui.wrapWrap();
            lp.rightMargin = Ui.dp(this, 6);
            chipRow.addView(chip, lp);
        }
    }

    private void browseHistory(int dir) {
        if (history.isEmpty()) return;
        historyCursor += dir;
        if (historyCursor < -1) historyCursor = -1;
        if (historyCursor >= history.size()) historyCursor = history.size() - 1;
        cmdInput.setText(historyCursor < 0 ? "" : history.get(historyCursor));
        cmdInput.setSelection(cmdInput.getText().length());
    }

    private static final int REQ_PICK_UPLOAD = 301;

    private void pickUploadFile(String title, String mime) {
        Intent it = new Intent(Intent.ACTION_GET_CONTENT);
        it.setType(mime);
        it.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(Intent.createChooser(it, title), REQ_PICK_UPLOAD);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_UPLOAD || resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        if (adb == null || !adb.connected()) {
            Toast.makeText(this, "请先连接 ADB", Toast.LENGTH_SHORT).show();
            return;
        }
        final Uri uri = data.getData();
        final String rawFname = queryFileName(uri);
        final String fname = rawFname.replaceAll("[/\\\\:*?\"<>|\\r\\n]", "_").replace("..", "_");
        final long fsize = queryFileSize(uri);
        final boolean autoInstall = pendingAutoInstall;
        pendingAutoInstall = false;
        if (autoInstall && !fname.toLowerCase().endsWith(".apk")) {
            Toast.makeText(this, "请选择 .apk 安装包文件", Toast.LENGTH_SHORT).show();
            return;
        }
        String dir = ("/sdcard".equals(curDir) || curDir.startsWith("/sdcard/")
                || "/data/local/tmp".equals(curDir)) ? curDir : "/data/local/tmp";
        if (autoInstall) dir = "/data/local/tmp";
        final String remotePath = (dir.endsWith("/") ? dir : dir + "/") + fname;

        final android.app.ProgressDialog dlg = new android.app.ProgressDialog(this);
        dlg.setTitle(autoInstall ? "推送并安装 APK" : "推送文件");
        dlg.setMessage("正在准备 " + fname + " …");
        dlg.setCancelable(false);
        dlg.show();

        new Thread(() -> {
            String pushErr;
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                if (is == null) {
                    pushErr = "无法打开选中文件";
                } else {
                    pushErr = adb.pushStream(is, fsize, remotePath, (sent, total) -> {
                        if (total > 0) {
                            int pct = (int) Math.min(100, sent * 100 / total);
                            ui.post(() -> dlg.setMessage("正在上传到 " + remotePath + "\n" + pct + "% (" + (sent / 1024) + " / " + (total / 1024) + " KB)"));
                        } else {
                            ui.post(() -> dlg.setMessage("正在上传到 " + remotePath + "\n已传输 " + (sent / 1024) + " KB"));
                        }
                    });
                }
            } catch (Throwable t) {
                pushErr = t.getMessage();
            }

            if (pushErr != null) {
                final String errTxt = pushErr;
                ui.post(() -> {
                    try { dlg.dismiss(); } catch (Throwable ignore) { }
                    new android.app.AlertDialog.Builder(this)
                            .setTitle("推送失败")
                            .setMessage(errTxt)
                            .setPositiveButton("知道了", null)
                            .show();
                });
                return;
            }

            if (!autoInstall) {
                ui.post(() -> {
                    try { dlg.dismiss(); } catch (Throwable ignore) { }
                    Toast.makeText(this, "已推送到 " + remotePath, Toast.LENGTH_SHORT).show();
                    if (tab == 2) renderFilesTab();
                });
                return;
            }

            ui.post(() -> dlg.setMessage("上传完成，正在安装 " + fname + " …\n（使用 pm.jar 安装，可能需要 10~30 秒）"));
            final AdbShell.Result instRes = adb.exec(PM_CMD + " install -r " + shellQuote(remotePath), 90000L);
            ui.post(() -> {
                try { dlg.dismiss(); } catch (Throwable ignore) { }
                showInstallResultDialog(fname, remotePath, instRes);
                if (tab == 2) renderFilesTab();
                if (tab == 3) renderAppsTab();
            });
        }, "adb-sync-upload").start();
    }

    private void showInstallResultDialog(String fname, String remotePath, AdbShell.Result r) {
        boolean ok = r.out.contains("Success");
        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this)
                .setTitle(ok ? ("安装成功：" + fname) : ("安装结果：" + fname))
                .setMessage(r.out.trim().isEmpty() ? ("exit=" + r.code) : r.out.trim())
                .setPositiveButton("完成", null);
        if (ok) {
            b.setNeutralButton("启动 EchoService", (d, w) -> runServiceAction("启动 EchoService",
                    "am force-stop com.phicomm.speaker.player && am startservice com.phicomm.speaker.player/.EchoService"));
            b.setNegativeButton("启动语音服务", (d, w) -> runServiceAction("启动语音服务",
                    "am force-stop com.phicomm.speaker.device && am startservice com.phicomm.speaker.device/.ui.service.WindowsService"));
        }
        b.show();
    }

    private void showApkActions(final String remotePath, final String fname) {
        new android.app.AlertDialog.Builder(this)
                .setTitle(fname)
                .setItems(new String[]{
                        "安装此 APK",
                        "安装并启动 EchoService (8080)",
                        "安装并启动语音服务 (18080)",
                        "重命名",
                        "删除文件"
                }, (d, which) -> {
                    if (which == 3) {
                        promptRename(remotePath, fname, false);
                        return;
                    }
                    if (which == 4) {
                        confirmFileOp("删除 " + fname, "rm -f " + shellQuote(remotePath), "将从音箱删除该文件。");
                        return;
                    }
                    final android.app.ProgressDialog dlg = new android.app.ProgressDialog(this);
                    dlg.setMessage("正在安装 " + fname + " …");
                    dlg.setCancelable(false);
                    dlg.show();
                    new Thread(() -> {
                        final AdbShell.Result r = adb.exec(PM_CMD + " install -r " + shellQuote(remotePath), 90000L);
                        if (r.out.contains("Success") && which == 1) {
                            adb.exec("am force-stop com.phicomm.speaker.player && am startservice com.phicomm.speaker.player/.EchoService", 10000L);
                        } else if (r.out.contains("Success") && which == 2) {
                            adb.exec("am force-stop com.phicomm.speaker.device && am startservice com.phicomm.speaker.device/.ui.service.WindowsService", 10000L);
                        }
                        ui.post(() -> {
                            try { dlg.dismiss(); } catch (Throwable ignore) { }
                            showInstallResultDialog(fname, remotePath, r);
                        });
                    }, "adb-apk-install").start();
                }).show();
    }

    private void showFileActions(final String remotePath, final String fname) {
        new android.app.AlertDialog.Builder(this)
                .setTitle(fname)
                .setItems(new String[]{"查看前 40 行", "重命名", "删除文件"}, (d, which) -> {
                    if (which == 0) {
                        new Thread(() -> {
                            final AdbShell.Result r = adb.exec("sed -n '1,40p' " + shellQuote(remotePath), 8000L);
                            ui.post(() -> new android.app.AlertDialog.Builder(this)
                                    .setTitle(fname)
                                    .setMessage(r.out.trim().isEmpty() ? "(空或二进制)" : r.out.trim())
                                    .setPositiveButton("关闭", null)
                                    .show());
                        }).start();
                    } else if (which == 1) {
                        promptRename(remotePath, fname, false);
                    } else {
                        confirmFileOp("删除 " + fname, "rm -f " + shellQuote(remotePath), "将从音箱删除该文件。");
                    }
                }).show();
    }

    private void showDirActions(final String remotePath, final String name, final boolean isSymlink) {
        final String delLabel = isSymlink ? "删除符号链接" : "删除文件夹";
        new android.app.AlertDialog.Builder(this)
                .setTitle(name + (isSymlink ? "（符号链接）" : "/"))
                .setItems(new String[]{"打开目录", "重命名", "新建子文件夹", delLabel}, (d, which) -> {
                    if (which == 0) {
                        curDir = remotePath;
                        renderFilesTab();
                    } else if (which == 1) {
                        promptRename(remotePath, name, true);
                    } else if (which == 2) {
                        promptMkdir(remotePath);
                    } else {
                        if (isSymlink) {
                            confirmFileOp("删除符号链接 " + name, "rm -f " + shellQuote(remotePath),
                                    "仅移除符号链接本身，不会删除其指向的目标目录内容。");
                        } else if (isProtectedDir(remotePath)) {
                            Toast.makeText(this, "受保护的系统/根目录，已禁止递归删除", Toast.LENGTH_SHORT).show();
                        } else {
                            confirmFileOp("删除文件夹 " + name, "rm -rf " + shellQuote(remotePath),
                                    "将递归删除该文件夹及其内全部内容，此操作不可恢复！");
                        }
                    }
                }).show();
    }

    private void promptRename(final String remotePath, final String oldName, final boolean isDir) {
        final EditText input = new EditText(this);
        input.setText(oldName);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        int dot = isDir ? -1 : oldName.lastIndexOf('.');
        if (dot > 0) input.setSelection(0, dot);
        else input.selectAll();
        new android.app.AlertDialog.Builder(this)
                .setTitle((isDir ? "重命名文件夹：" : "重命名文件：") + oldName)
                .setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("确定", (d, w) -> {
                    String newName = input.getText().toString().trim();
                    if (!isValidEntryName(newName)) {
                        Toast.makeText(this, "名称不合法（不能为空或包含 /）", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (newName.equals(oldName)) return;
                    String newPath = joinPath(parentDir(remotePath), newName);
                    String cmd = "if [ -e " + shellQuote(newPath) + " ] || [ -L " + shellQuote(newPath)
                            + " ]; then echo '目标名称已存在'; exit 1; fi; mv "
                            + shellQuote(remotePath) + " " + shellQuote(newPath);
                    execFileOp("重命名为 " + newName, cmd);
                }).show();
    }

    private void promptMkdir(final String parentPath) {
        final EditText input = new EditText(this);
        input.setHint("输入新文件夹名称");
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        new android.app.AlertDialog.Builder(this)
                .setTitle("新建文件夹（" + parentPath + "）")
                .setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("创建", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (!isValidEntryName(name)) {
                        Toast.makeText(this, "文件夹名称不合法（不能为空或包含 /）", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    String target = joinPath(parentPath, name);
                    String cmd = "if [ -e " + shellQuote(target) + " ] || [ -L " + shellQuote(target)
                            + " ]; then echo '目标名称已存在'; exit 1; fi; mkdir " + shellQuote(target);
                    execFileOp("创建文件夹 " + name, cmd);
                }).show();
    }

    private void confirmFileOp(final String title, final String cmd, final String msg) {
        new android.app.AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(cmd + "\n\n" + msg)
                .setNegativeButton("取消", null)
                .setPositiveButton("确定执行", (d, w) -> execFileOp(title, cmd))
                .show();
    }

    private void execFileOp(final String title, final String cmd) {
        final AdbShell client = adb;
        if (client == null || !client.connected()) {
            Toast.makeText(this, "请先连接 ADB", Toast.LENGTH_SHORT).show();
            return;
        }
        final android.app.ProgressDialog dlg = new android.app.ProgressDialog(this);
        dlg.setMessage("正在执行：" + title + " …");
        dlg.setCancelable(false);
        dlg.show();
        new Thread(() -> {
            final AdbShell.Result r = client.exec(cmd, 30000L);
            ui.post(() -> {
                try { dlg.dismiss(); } catch (Throwable ignore) { }
                if (isFinishing() || isDestroyed()) return;
                if (r.ok()) {
                    Toast.makeText(this, title + " · 完成", Toast.LENGTH_SHORT).show();
                } else {
                    String detail = r.out.trim().isEmpty()
                            ? ((r.timeout ? "执行超时 · " : "") + "exit=" + r.code)
                            : r.out.trim();
                    new android.app.AlertDialog.Builder(this)
                            .setTitle(title + " · 失败")
                            .setMessage(detail)
                            .setPositiveButton("确定", null)
                            .show();
                }
                if (tab == 2) renderFilesTab();
            });
        }, "adb-file-op").start();
    }

    private void runServiceAction(final String title, final String cmd) {
        Toast.makeText(this, "正在执行：" + title + " …", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            final AdbShell.Result r = adb.exec(cmd, 15000L);
            ui.post(() -> new android.app.AlertDialog.Builder(this)
                    .setTitle(title + (r.ok() ? " · 成功" : " · 完成"))
                    .setMessage(r.out.trim().isEmpty() ? ("exit=" + r.code) : r.out.trim())
                    .setPositiveButton("确定", null)
                    .show());
        }, "adb-svc").start();
    }

    private long queryFileSize(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Throwable ignore) { }
        return -1L;
    }

    private String queryFileName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) return n.trim();
            }
        } catch (Throwable ignore) { }
        return "upload_" + System.currentTimeMillis() + ".bin";
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        if (adb != null) adb.close();
    }
}
