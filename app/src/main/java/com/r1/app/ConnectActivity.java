package com.r1.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/**
 * 连接页：首次进入的界面。
 * - 输入 IP 或扫描局域网设备
 * - 提供 ADB 控制台、配网入口
 * - 有历史 IP 时自动静默重连，成功直接进主页，失败才停留在此页
 */
public class ConnectActivity extends Activity {

    private Prefs prefs;
    private EditText ipInput;
    private Button connectBtn, scanBtn;
    private ProgressBar progress;
    private TextView statusText, scanHint;
    private LinearLayout deviceList, historyBox;
    private DeviceScanner scanner;
    private R1Client probeClient;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean autoTrying = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = new Prefs(this);
        buildUi();
        boolean noAuto = getIntent() != null && getIntent().getBooleanExtra("noAuto", false);
        if (!noAuto) {
            tryAutoReconnect();
        } else {
            String last = prefs.lastIp();
            if (!last.isEmpty()) ipInput.setText(last);
            setStatus("请选择或输入音箱 IP", R.color.tx2);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String last = prefs.lastIp();
        if (!last.isEmpty()) ipInput.setText(last);
        setStatus("请选择或输入音箱 IP", R.color.tx2);
    }

    private void buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Ui.color(this, R.color.bg));
        sv.setFillViewport(true);

        LinearLayout root = Ui.column(this);
        root.setPadding(Ui.dp(this, 20), Ui.dp(this, 44), Ui.dp(this, 20), Ui.dp(this, 24));

        // 标题
        TextView h = Ui.text(this, "R1 控制台", 28f, Ui.color(this, R.color.tx));
        h.setTypeface(h.getTypeface(), android.graphics.Typeface.BOLD);
        root.addView(h);

        TextView sub = Ui.text(this, "连接你的斐讯 R1 音箱", 14f, Ui.color(this, R.color.tx2));
        LinearLayout.LayoutParams subLp = Ui.wrapWrap();
        subLp.topMargin = Ui.dp(this, 4);
        subLp.bottomMargin = Ui.dp(this, 22);
        root.addView(sub, subLp);

        // IP 输入卡片
        LinearLayout card = Ui.card(this);
        TextView label = Ui.text(this, "音箱地址", 13f, Ui.color(this, R.color.tx2));
        card.addView(label);

        ipInput = new EditText(this);
        ipInput.setHint("例如 192.168.1.100");
        ipInput.setHintTextColor(Ui.color(this, R.color.tx3));
        ipInput.setTextColor(Ui.color(this, R.color.tx));
        ipInput.setTextSize(16f);
        ipInput.setSingleLine(true);
        ipInput.setInputType(InputType.TYPE_CLASS_TEXT);
        ipInput.setBackground(Ui.roundStroke(this, Ui.color(this, R.color.card2),
                Ui.color(this, R.color.line), 10f));
        int ph = Ui.dp(this, 12);
        ipInput.setPadding(ph, ph, ph, ph);
        LinearLayout.LayoutParams ipLp = Ui.matchWrap();
        ipLp.topMargin = Ui.dp(this, 8);
        card.addView(ipInput, ipLp);

        LinearLayout btns = Ui.row(this);
        LinearLayout.LayoutParams btnLp = Ui.matchWrap();
        btnLp.topMargin = Ui.dp(this, 12);
        connectBtn = Ui.button(this, "连接", true);
        scanBtn = Ui.button(this, "扫描设备", false);
        LinearLayout.LayoutParams cl = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cl.rightMargin = Ui.dp(this, 8);
        btns.addView(connectBtn, cl);
        btns.addView(scanBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(btns, btnLp);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(254);
        progress.setVisibility(View.GONE);
        LinearLayout.LayoutParams pgLp = Ui.matchWrap();
        pgLp.topMargin = Ui.dp(this, 10);
        card.addView(progress, pgLp);

        statusText = Ui.text(this, "", 12f, Ui.color(this, R.color.tx2));
        LinearLayout.LayoutParams stLp = Ui.matchWrap();
        stLp.topMargin = Ui.dp(this, 8);
        card.addView(statusText, stLp);

        root.addView(card);

        // 历史连接
        historyBox = Ui.column(this);
        root.addView(historyBox);
        renderHistory();

        // 扫描结果
        LinearLayout scanCard = Ui.card(this);
        scanCard.addView(Ui.cardHeader(this, "扫描到的设备", null));
        scanHint = Ui.sub(this, "点击「扫描设备」查找局域网内的音箱");
        LinearLayout.LayoutParams shLp = Ui.matchWrap();
        shLp.topMargin = Ui.dp(this, 6);
        scanCard.addView(scanHint, shLp);
        deviceList = Ui.column(this);
        LinearLayout.LayoutParams dlLp = Ui.matchWrap();
        dlLp.topMargin = Ui.dp(this, 8);
        scanCard.addView(deviceList, dlLp);
        root.addView(scanCard);

        // 工具入口
        LinearLayout tools = Ui.card(this);
        tools.addView(Ui.cardHeader(this, "工具", null));
        LinearLayout trow = Ui.row(this);
        LinearLayout.LayoutParams trLp = Ui.matchWrap();
        trLp.topMargin = Ui.dp(this, 10);
        Button adb = Ui.button(this, "ADB 控制台", false);
        Button net = Ui.button(this, "配网", false);
        LinearLayout.LayoutParams a1 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        a1.rightMargin = Ui.dp(this, 8);
        trow.addView(adb, a1);
        trow.addView(net, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tools.addView(trow, trLp);
        root.addView(tools);

        sv.addView(root);
        setContentView(sv);

        connectBtn.setOnClickListener(v -> doConnect(ipInput.getText().toString().trim(), false));
        scanBtn.setOnClickListener(v -> startScan());
        ipInput.setOnEditorActionListener((tv, actionId, ev) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                doConnect(ipInput.getText().toString().trim(), false);
                return true;
            }
            return false;
        });
        // ★ 把当前输入框里的 IP 带过去：ADC/配网都要"连谁"，
        //   不带的话后者只能靠 Prefs 猜（用户刚改了 IP 却没连上时会连错）。
        adb.setOnClickListener(v -> {
            Intent i = new Intent(this, AdbActivity.class);
            i.putExtra("ip", ipInput.getText().toString().trim());
            startActivity(i);
        });
            // 配网有两种入口，但进去之后是**同一套流程**：
        // ① 首次：设备不在网里 → 只能人工长按开启
        // ② 重新：设备在线 → 我们代替长按，后面一模一样
        net.setOnClickListener(v -> new android.app.AlertDialog.Builder(this)
                .setTitle("选择配网入口")
                .setItems(new String[]{
                        "① 首次配网（设备还没进家里网络）",
                        "② 重新配网（设备已在线，只是要换 Wi-Fi）"},
                        (d, w) -> {
                    Intent i = new Intent(ConnectActivity.this, NetworkActivity.class);
                    i.putExtra("ip", ipInput.getText().toString().trim());
                    i.putExtra("mode", w == 0 ? NetworkActivity.MODE_FIRST : NetworkActivity.MODE_AGAIN);
                    startActivity(i);
                }).show());
    }

    /** 有历史 IP 就静默尝试重连 */
    private void tryAutoReconnect() {
        String last = prefs.lastIp();
        if (last.isEmpty() || !prefs.autoReconnect()) {
            return;
        }
        autoTrying = true;
        ipInput.setText(last);
        setStatus("正在尝试重连 " + last + " …", R.color.tx2);
        connectBtn.setEnabled(false);
        scanBtn.setEnabled(false);
        doConnect(last, true);
    }

    private void doConnect(String ip, boolean auto) {
        if (ip.isEmpty()) {
            toast("请先输入音箱 IP");
            return;
        }
        // 去掉用户可能粘贴的 http:// 与端口
        ip = ip.replace("http://", "").replace("https://", "").replace("/", "").trim();
        if (ip.contains(":")) ip = ip.substring(0, ip.indexOf(':'));

        setStatus("正在连接 " + ip + " …", R.color.tx2);
        connectBtn.setEnabled(false);
        scanBtn.setEnabled(false);
        progress.setVisibility(View.VISIBLE);
        progress.setIndeterminate(true);

        final String target = ip;
        if (probeClient != null) probeClient.close();
        probeClient = new R1Client(target, DeviceScanner.PORT_ECHO, new R1Client.Listener() {
            @Override
            public void onOpen() { }

            @Override
            public void onInfo(org.json.JSONObject info) {
                // 拿到 get_info 才算真正可用
                ui.post(() -> {
                    prefs.remember(target, DeviceScanner.PORT_ECHO);
                    progress.setVisibility(View.GONE);
                    setStatus("连接成功，正在进入…", R.color.ok);
                    openMain(target);
                });
            }

            @Override
            public void onMessage(org.json.JSONObject msg) { }

            @Override
            public void onBinary(byte[] data) { }

            @Override
            public void onClose(int code, String reason) {
                ui.post(() -> {
                    progress.setVisibility(View.GONE);
                    connectBtn.setEnabled(true);
                    scanBtn.setEnabled(true);
                    boolean wasAuto = autoTrying;
                    autoTrying = false;
                    if (wasAuto) {
                        setStatus("自动重连失败（" + reason + "），请确认音箱已开机或重新扫描", R.color.warn);
                    } else {
                        setStatus("连接失败：" + reason, R.color.err);
                    }
                });
            }
        });
        probeClient.connect();

        // 5 秒没拿到 get_info 就判失败
        ui.postDelayed(() -> {
            if (probeClient != null && !probeClient.isClosed() && probeClient.lastInfo == null) {
                probeClient.close();
            }
        }, 5000);
    }

    private void openMain(String ip) {
        if (probeClient != null) {
            probeClient.close();
            probeClient = null;
        }
        Intent i = new Intent(this, MainActivity.class);
        i.putExtra("ip", ip);
        startActivity(i);
        finish();
    }

    private void startScan() {
        scanBtn.setEnabled(false);
        deviceList.removeAllViews();
        scanHint.setText("正在扫描局域网，约需 10 秒…");
        progress.setVisibility(View.VISIBLE);
        progress.setIndeterminate(false);
        progress.setProgress(0);
        if (scanner != null) scanner.shutdown();
        scanner = new DeviceScanner();
        scanner.scan(new DeviceScanner.Callback() {
            @Override
            public void onFound(DeviceScanner.Found f) {
                ui.post(() -> addDeviceRow(f));
            }

            @Override
            public void onProgress(int done, int total) {
                ui.post(() -> {
                    progress.setProgress(done);
                    scanHint.setText("已扫描 " + done + " / " + total);
                });
            }

            @Override
            public void onDone(List<DeviceScanner.Found> all) {
                ui.post(() -> {
                    scanBtn.setEnabled(true);
                    progress.setVisibility(View.GONE);
                    if (all.isEmpty()) {
                        scanHint.setText("未发现设备。请确认手机与音箱在同一个 Wi-Fi，且音箱已开机。");
                    } else {
                        scanHint.setText("发现 " + all.size() + " 台设备，点击下方条目连接");
                    }
                });
            }
        });
    }

    private void addDeviceRow(DeviceScanner.Found f) {
        LinearLayout row = Ui.row(this);
        row.setBackground(Ui.round(this, Ui.color(this, R.color.card2), 10f));
        int p = Ui.dp(this, 12);
        row.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.topMargin = Ui.dp(this, 6);
        row.setLayoutParams(lp);

        LinearLayout col = Ui.column(this);
        TextView ip = Ui.text(this, f.ip, 15f, Ui.color(this, R.color.tx));
        ip.setTypeface(ip.getTypeface(), android.graphics.Typeface.BOLD);
        col.addView(ip);
        String tag = f.echo ? (f.adb ? "音箱 · ADB 已开" : "音箱") : "仅 ADB 可用";
        TextView s = Ui.text(this, tag, 12f,
                f.echo ? Ui.color(this, R.color.ok) : Ui.color(this, R.color.tx3));
        col.addView(s);
        row.addView(col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (f.echo) {
            Button c = Ui.button(this, "连接", true);
            c.setOnClickListener(v -> {
                ipInput.setText(f.ip);
                doConnect(f.ip, false);
            });
            row.addView(c);
        } else {
            TextView t = Ui.text(this, "无 EchoService", 11f, Ui.color(this, R.color.tx3));
            row.addView(t);
        }
        deviceList.addView(row);
    }

    private void renderHistory() {
        historyBox.removeAllViews();
        String last = prefs.lastIp();
        if (last.isEmpty()) return;
        LinearLayout card = Ui.card(this);
        card.addView(Ui.cardHeader(this, "上次连接", null));
        LinearLayout r = Ui.row(this);
        LinearLayout.LayoutParams rLp = Ui.matchWrap();
        rLp.topMargin = Ui.dp(this, 8);

        LinearLayout col = Ui.column(this);
        TextView ip = Ui.text(this, last, 15f, Ui.color(this, R.color.tx));
        col.addView(ip);
        long at = prefs.lastOkAt();
        String when = at == 0 ? "未知时间" : android.text.format.DateUtils
                .getRelativeTimeSpanString(at, System.currentTimeMillis(),
                        android.text.format.DateUtils.MINUTE_IN_MILLIS).toString();
        col.addView(Ui.text(this, when, 12f, Ui.color(this, R.color.tx3)));
        r.addView(col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button c = Ui.button(this, "重连", true);
        c.setOnClickListener(v -> doConnect(last, false));
        r.addView(c);
        card.addView(r, rLp);
        historyBox.addView(card);
    }

    private void setStatus(String s, int colorRes) {
        statusText.setText(s);
        statusText.setTextColor(Ui.color(this, colorRes));
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        if (probeClient != null) probeClient.close();
        if (scanner != null) scanner.shutdown();
    }
}
