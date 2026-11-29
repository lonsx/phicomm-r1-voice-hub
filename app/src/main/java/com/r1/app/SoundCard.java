package com.r1.app;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONObject;

/**
 * 卡片 3：音效调节 —— EQ 均衡器、低音增强、响度补偿。
 * 消息格式取自控制台实测：set_eq_* / set_bass_* / set_loudness_*
 */
public class SoundCard {

    private final Activity act;
    private final MainActivity m;
    private final LinearLayout root;

    private Switch eqSwitch, bassSwitch, loudSwitch;
    private SeekBar bassBar, loudBar;
    private TextView bassVal, loudVal;
    private LinearLayout eqBands;
    private boolean suppress = false;

    /** EQ 预设（展示名 + 音箱实际识别名） */
    private static final String[][] PRESETS = {
            {"正常", "Normal"}, {"流行", "Pop"}, {"摇滚", "Rock"},
            {"爵士", "Jazz"}, {"古典", "Classical"}, {"舞曲", "Dance"}
    };

    public SoundCard(Activity act, MainActivity m) {
        this.act = act;
        this.m = m;
        root = Ui.card(act);
        build();
    }

    public View view() { return root; }

    private void build() {
        root.addView(Ui.cardHeader(act, "音效调节", null));

        // EQ 开关
        LinearLayout eqRow = rowWithSwitch("均衡器", "按频段微调音色", v -> {
            if (!suppress) m.hub().eqEnable(v);
        });
        eqSwitch = (Switch) eqRow.getTag();
        LinearLayout.LayoutParams eLp = Ui.matchWrap();
        eLp.topMargin = Ui.dp(act, 8);
        root.addView(eqRow, eLp);

        // EQ 预设
        LinearLayout presetRow = Ui.row(act);
        presetRow.setPadding(0, Ui.dp(act, 8), 0, Ui.dp(act, 4));
        presetRow.addView(Ui.text(act, "预设", 13f, Ui.color(act, R.color.tx2)));
        LinearLayout presets = Ui.row(act);
        presets.setPadding(Ui.dp(act, 10), 0, 0, 0);
        for (final String[] p : PRESETS) {
            TextView chip = chip(p[0]);
            chip.setOnClickListener(v -> {
                m.hub().eqPreset(p[1]);
                m.toast("已切换预设：" + p[0]);
            });
            LinearLayout.LayoutParams cl = Ui.wrapWrap();
            cl.rightMargin = Ui.dp(act, 6);
            presets.addView(chip, cl);
        }
        android.widget.HorizontalScrollView hs = new android.widget.HorizontalScrollView(act);
        hs.setHorizontalScrollBarEnabled(false);
        hs.addView(presets);
        presetRow.addView(hs, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(presetRow);

        // EQ 频段（通常 5 段）
        eqBands = Ui.column(act);
        LinearLayout.LayoutParams ebLp = Ui.matchWrap();
        ebLp.topMargin = Ui.dp(act, 4);
        root.addView(eqBands, ebLp);
        buildBands();

        root.addView(Ui.divider(act));

        // 低音增强
        LinearLayout bassRow = rowWithSwitch("低音增强", "DSP 低频补偿", v -> {
            if (!suppress) m.hub().bassEnable(v);
        });
        bassSwitch = (Switch) bassRow.getTag();
        root.addView(bassRow);

        bassBar = new SeekBar(act);
        bassBar.setMax(10);
        bassVal = Ui.text(act, "—", 13f, Ui.color(act, R.color.tx));
        LinearLayout bassWrap = sliderRow("强度", bassBar, bassVal);
        root.addView(bassWrap);
        bassBar.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (fromUser) {
                    bassVal.setText(String.valueOf(p));
                    m.hub().bassStrength(p);
                }
            }
        });

        root.addView(Ui.divider(act));

        // 响度补偿
        LinearLayout loudRow = rowWithSwitch("响度补偿", "小音量下提升细节", v -> {
            if (!suppress) m.hub().loudEnable(v);
        });
        loudSwitch = (Switch) loudRow.getTag();
        root.addView(loudRow);

        loudBar = new SeekBar(act);
        loudBar.setMax(10);
        loudVal = Ui.text(act, "—", 13f, Ui.color(act, R.color.tx));
        root.addView(sliderRow("增益", loudBar, loudVal));
        loudBar.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (fromUser) {
                    loudVal.setText(String.valueOf(p));
                    m.hub().loudGain(p);
                }
            }
        });

        // 首次进入取一次配置（未连上时由 MainActivity.onReady 触发）
        if (m.hub() != null && m.hub().connected()) {
            m.hub().eqGet();
            m.hub().sqGet();
        }
    }

    private void buildBands() {
        eqBands.removeAllViews();
        String[] names = {"60Hz", "230Hz", "910Hz", "3.6kHz", "14kHz"};
        for (int i = 0; i < names.length; i++) {
            final int band = i;
            SeekBar sb = new SeekBar(act);
            sb.setMax(200);
            sb.setProgress(100);
            TextView val = Ui.text(act, "0", 12f, Ui.color(act, R.color.tx2));
            LinearLayout r = sliderRow(names[i], sb, val);
            pb_bind(sb, band, val);
            eqBands.addView(r);
        }
    }

    private void pb_bind(SeekBar sb, int band, TextView val) {
        sb.setOnSeekBarChangeListener(new SimpleSeek() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                if (!fromUser) return;
                int level = p - 100;   // -100..100
                val.setText(level > 0 ? "+" + level : String.valueOf(level));
                // 控制台用 level = 100 * 归一化值，这里直接传 -100..100 缩放
                m.hub().eqBand(band, level * 10);
            }
        });
    }

    private LinearLayout rowWithSwitch(String title, String desc, SwitchCb cb) {
        LinearLayout r = Ui.row(act);
        LinearLayout col = Ui.column(act);
        col.addView(Ui.text(act, title, 14f, Ui.color(act, R.color.tx)));
        col.addView(Ui.text(act, desc, 11f, Ui.color(act, R.color.tx3)));
        r.addView(col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Switch sw = new Switch(act);
        sw.setText("");
        sw.setOnCheckedChangeListener((bv, v) -> cb.on(v));
        r.addView(sw);
        r.setTag(sw);
        return r;
    }

    private LinearLayout sliderRow(String label, SeekBar bar, TextView val) {
        LinearLayout r = Ui.row(act);
        r.addView(Ui.text(act, label, 12f, Ui.color(act, R.color.tx2)),
                new LinearLayout.LayoutParams(Ui.dp(act, 52),
                        ViewGroup.LayoutParams.WRAP_CONTENT));
        r.addView(bar, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        val.setMinWidth(Ui.dp(act, 32));
        r.addView(val);
        return r;
    }

    private TextView chip(String s) {
        TextView t = Ui.text(act, s, 12f, Ui.color(act, R.color.tx));
        t.setBackground(Ui.round(act, Ui.color(act, R.color.card2), 99f));
        t.setPadding(Ui.dp(act, 12), Ui.dp(act, 6), Ui.dp(act, 12), Ui.dp(act, 6));
        return t;
    }

    private interface SwitchCb { void on(boolean v); }

    private abstract static class SimpleSeek implements SeekBar.OnSeekBarChangeListener {
        @Override public void onStartTrackingTouch(SeekBar sb) { }
        @Override public void onStopTrackingTouch(SeekBar sb) { }
    }

    public void update(JSONObject info) { }

    /** Echo / Hub 回包：EQ 配置 */
    public void onEqConfig(JSONObject d) {
        if (d == null) return;
        suppress = true;
        if (d.has("enable") || d.has("eqEnabled")) {
            eqSwitch.setChecked(d.has("eqEnabled") ? d.optBoolean("eqEnabled") : d.optBoolean("enable"));
        }
        org.json.JSONArray bands = d.optJSONArray("band_levels");
        if (bands == null) bands = d.optJSONArray("bands");
        if (bands != null) {
            for (int i = 0; i < Math.min(bands.length(), eqBands.getChildCount()); i++) {
                int lv = bands.optInt(i, 0);
                LinearLayout row = (LinearLayout) eqBands.getChildAt(i);
                if (row == null) continue;
                SeekBar sb = (SeekBar) row.getChildAt(1);
                if (sb != null) sb.setProgress(100 + lv / 10);
            }
        }
        suppress = false;
    }

    /** Echo / Hub 回包：音效强度 */
    public void onSqConfig(JSONObject d) {
        if (d == null) return;
        suppress = true;
        if (d.has("bass_enable") || d.has("bassEnabled")) {
            bassSwitch.setChecked(d.has("bassEnabled") ? d.optBoolean("bassEnabled") : d.optBoolean("bass_enable"));
        }
        int bs = d.has("bassStrength") ? d.optInt("bassStrength", -1) : d.optInt("bass_strength", -1);
        if (bs >= 0) {
            int v = bs / 100;
            bassBar.setProgress(Math.min(10, v));
            bassVal.setText(String.valueOf(Math.min(10, v)));
        }
        if (d.has("loudness_enable") || d.has("loudnessEnabled")) {
            loudSwitch.setChecked(d.has("loudnessEnabled") ? d.optBoolean("loudnessEnabled") : d.optBoolean("loudness_enable"));
        }
        int lg = d.has("loudnessGain") ? d.optInt("loudnessGain", -1) : d.optInt("loudness_gain", -1);
        if (lg >= 0) {
            loudBar.setProgress(lg);
            loudVal.setText(String.valueOf(lg));
        }
        suppress = false;
    }
}
