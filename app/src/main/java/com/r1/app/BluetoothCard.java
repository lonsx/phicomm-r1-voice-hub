package com.r1.app;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

/** 卡片 4：蓝牙 —— 开关、扫描、已配对/周边设备列表、连接与断开 */
public class BluetoothCard {

    private final Activity act;
    private final MainActivity m;
    private final LinearLayout root;

    private Switch btSwitch;
    private LinearLayout list;
    private TextView hint;
    private boolean suppress = false;

    public BluetoothCard(Activity act, MainActivity m) {
        this.act = act;
        this.m = m;
        root = Ui.card(act);
        build();
    }

    public View view() { return root; }

    private void build() {
        LinearLayout header = Ui.row(act);
        header.addView(Ui.title(act, "蓝牙"), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btSwitch = new Switch(act);
        btSwitch.setOnCheckedChangeListener((bv, v) -> {
            if (!suppress) m.hub().btEnable(v);
        });
        header.addView(btSwitch);
        root.addView(header);

        hint = Ui.text(act, "作为蓝牙音箱使用，可连接手机、电脑", 12f,
                Ui.color(act, R.color.tx2));
        LinearLayout.LayoutParams hLp = Ui.matchWrap();
        hLp.topMargin = Ui.dp(act, 4);
        root.addView(hint, hLp);

        LinearLayout btns = Ui.row(act);
        LinearLayout.LayoutParams bLp = Ui.matchWrap();
        bLp.topMargin = Ui.dp(act, 10);
        Button scan = Ui.button(act, "扫描设备", true);
        scan.setOnClickListener(v -> {
            hint.setText("正在扫描…");
            list.removeAllViews();
            m.hub().btScan();
        });
        btns.addView(scan, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button refresh = Ui.button(act, "刷新列表", false);
        refresh.setOnClickListener(v -> {
            if (m.hub().isHub()) {
                m.hub().callAsync("bt.list", null, resp -> act.runOnUiThread(() -> {
                    JSONObject d = resp == null ? null : resp.optJSONObject("data");
                    if (resp != null && resp.optBoolean("ok") && d != null) {
                        update(d);
                        onEchoDevices(d);
                    }
                }));
            } else {
                m.hub().btList();
            }
        });
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        rLp.leftMargin = Ui.dp(act, 8);
        btns.addView(refresh, rLp);
        root.addView(btns, bLp);

        list = Ui.column(act);
        LinearLayout.LayoutParams lLp = Ui.matchWrap();
        lLp.topMargin = Ui.dp(act, 8);
        root.addView(list, lLp);
    }

    public void update(JSONObject info) {
        if (info != null && (info.has("bt_enable") || info.has("enabled"))) {
            suppress = true;
            btSwitch.setChecked(info.has("enabled") ? info.optBoolean("enabled") : info.optBoolean("bt_enable"));
            suppress = false;
        }
    }

    /** 由 MainActivity 分发 Echo 回包 */
    public void onEchoDevices(JSONObject payload) {
        org.json.JSONArray arr = payload.optJSONArray("data");
        if (arr == null) {
            arr = payload.optJSONArray("devices");
        }
        if (arr == null) return;

        list.removeAllViews();
        if (arr.length() == 0) {
            hint.setText("未发现蓝牙设备");
            return;
        }
        hint.setText("发现 " + arr.length() + " 台设备");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject d = arr.optJSONObject(i);
            if (d == null) continue;
            addDevice(d);
        }
    }

    private void addDevice(JSONObject d) {
        String name = d.optString("name", d.optString("device_name", "未知设备"));
        String mac = d.optString("mac", d.optString("address", ""));
        boolean connected = d.optBoolean("connected", false);
        boolean bonded = d.optBoolean("bonded", d.optBoolean("paired", false));

        LinearLayout r = Ui.row(act);
        r.setBackground(Ui.round(act, Ui.color(act, R.color.card2), 10f));
        int p = Ui.dp(act, 11);
        r.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.topMargin = Ui.dp(act, 6);
        r.setLayoutParams(lp);

        LinearLayout col = Ui.column(act);
        TextView n = Ui.text(act, name, 14f, Ui.color(act, R.color.tx));
        col.addView(n);
        String tag = connected ? "已连接" : (bonded ? "已配对" : mac);
        col.addView(Ui.text(act, tag, 11f,
                connected ? Ui.color(act, R.color.ok) : Ui.color(act, R.color.tx3)));
        r.addView(col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (mac.isEmpty()) {
            list.addView(r);
            return;
        }

        Button b = Ui.button(act, connected ? "断开" : "连接", !connected);
        b.setOnClickListener(v -> {
            if (connected) m.hub().btDisconnect(mac);
            else m.hub().btConnect(mac);
            m.toast("指令已下发");
        });
        r.addView(b);
        list.addView(r);
    }
}
