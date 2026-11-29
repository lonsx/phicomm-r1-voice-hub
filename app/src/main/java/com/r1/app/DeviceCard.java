package com.r1.app;

import android.app.Activity;
import android.content.Intent;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

/**
 * 卡片 5：设备菜单 —— 列表项，点击进入二级页（仿微信设置层级）。
 * 这里只放入口，具体配置在各 SettingsXxxActivity 内。
 */
public class DeviceCard {

    private final Activity act;
    private final MainActivity m;
    private final String ip;
    private final LinearLayout root;
    private TextView verLabel;

    private static class Item {
        final String id, title, desc;
        Item(String id, String title, String desc) {
            this.id = id; this.title = title; this.desc = desc;
        }
    }

    private static final Item[] ITEMS = {
            new Item("ai", "AI 大模型", "配置对话模型与提示词"),
            new Item("music", "音源", "本地库、在线曲库、平台账号、有声书"),
            new Item("ha", "智能家居", "Home Assistant 接入"),
            new Item("weather", "天气", "和风天气密钥"),
            new Item("voice", "语音设置", "唤醒词、音色、语音网关"),
            new Item("light", "灯光", "开关、亮度、七彩效果"),
            new Item("cast", "投放服务", "DLNA / AirPlay / MiPlay"),
            new Item("maintain", "设备维护", "设备名、重启、OTA"),
            new Item("about", "关于", "版本与连接信息"),
    };

    public DeviceCard(Activity act, MainActivity m, String ip) {
        this.act = act;
        this.m = m;
        this.ip = ip;
        root = Ui.card(act);
        build();
    }

    public View view() { return root; }

    private void build() {
        LinearLayout header = Ui.row(act);
        header.addView(Ui.title(act, "设备菜单"), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        verLabel = Ui.text(act, "", 11f, Ui.color(act, R.color.tx3));
        header.addView(verLabel);
        root.addView(header);

        for (int i = 0; i < ITEMS.length; i++) {
            Item it = ITEMS[i];
            root.addView(itemRow(it));
            if (i != ITEMS.length - 1) {
                View line = new View(act);
                line.setBackgroundColor(Ui.color(act, R.color.line));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(act, 1));
                lp.leftMargin = Ui.dp(act, 4);
                root.addView(line, lp);
            }
        }
    }

    private LinearLayout itemRow(Item it) {
        LinearLayout r = Ui.row(act);
        r.setPadding(Ui.dp(act, 4), Ui.dp(act, 13), Ui.dp(act, 4), Ui.dp(act, 13));
        r.setBackgroundColor(android.graphics.Color.TRANSPARENT);

        LinearLayout col = Ui.column(act);
        col.addView(Ui.text(act, it.title, 15f, Ui.color(act, R.color.tx)));
        col.addView(Ui.text(act, it.desc, 11f, Ui.color(act, R.color.tx3)));
        r.addView(col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView arrow = Ui.text(act, "›", 20f, Ui.color(act, R.color.tx3));
        r.addView(arrow);

        r.setOnClickListener(v -> open(it.id));
        // 触摸反馈
        r.setOnTouchListener((v, e) -> {
            if (e.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                v.setBackgroundColor(Ui.color(act, R.color.card2));
            } else if (e.getAction() == android.view.MotionEvent.ACTION_UP
                    || e.getAction() == android.view.MotionEvent.ACTION_CANCEL) {
                v.setBackgroundColor(android.graphics.Color.TRANSPARENT);
            }
            return false;
        });
        return r;
    }

    private void open(String id) {
        Intent i = new Intent(act, SettingsActivity.class);
        i.putExtra("page", id);
        i.putExtra("ip", ip);
        act.startActivity(i);
    }

    public void update(JSONObject info) {
        if (info == null) return;
        String ver = info.optString("ver", "");
        if (!ver.isEmpty()) verLabel.setText("Echo " + ver);
    }

    public void onMessage(JSONObject msg) { }
}
