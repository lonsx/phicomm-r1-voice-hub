package com.r1.app;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** 卡片 1：播放控制 —— 封面、标题、进度、播放/暂停、上下曲、音量 */
public class PlayCard {

    private final Activity act;
    private final MainActivity m;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final LinearLayout root;
    private ImageView cover;
    private TextView title, artist, timeNow, timeTotal, stateLabel;
    private SeekBar progressBar, volumeBar;
    private TextView volLabel;
    private Button playBtn;

    private String lastCoverUrl = "";
    private int lastVol = -1;
    private boolean userSeeking = false;
    private boolean playingNow = false;

    public PlayCard(Activity act, MainActivity m) {
        this.act = act;
        this.m = m;
        root = Ui.card(act);
        build();
    }

    public View view() { return root; }

    private void build() {
        root.addView(Ui.cardHeader(act, "播放控制", null));

        // 封面 + 信息
        LinearLayout head = Ui.row(act);
        LinearLayout.LayoutParams hLp = Ui.matchWrap();
        hLp.topMargin = Ui.dp(act, 12);

        cover = new ImageView(act);
        cover.setBackground(Ui.round(act, Ui.color(act, R.color.card2), 10f));
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        LinearLayout.LayoutParams covLp = new LinearLayout.LayoutParams(
                Ui.dp(act, 76), Ui.dp(act, 76));
        covLp.rightMargin = Ui.dp(act, 14);
        head.addView(cover, covLp);

        LinearLayout info = Ui.column(act);
        title = Ui.text(act, "未在播放", 16f, Ui.color(act, R.color.tx));
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(title);

        artist = Ui.text(act, "—", 13f, Ui.color(act, R.color.tx2));
        artist.setSingleLine(true);
        artist.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams aLp = Ui.wrapWrap();
        aLp.topMargin = Ui.dp(act, 4);
        info.addView(artist, aLp);

        stateLabel = Ui.text(act, "", 11f, Ui.color(act, R.color.tx3));
        LinearLayout.LayoutParams sLp = Ui.wrapWrap();
        sLp.topMargin = Ui.dp(act, 6);
        info.addView(stateLabel, sLp);

        head.addView(info, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(head, hLp);

        // 进度条
        progressBar = new SeekBar(act);
        progressBar.setMax(1000);
        LinearLayout.LayoutParams pLp = Ui.matchWrap();
        pLp.topMargin = Ui.dp(act, 8);
        root.addView(progressBar, pLp);

        LinearLayout times = Ui.row(act);
        timeNow = Ui.text(act, "0:00", 11f, Ui.color(act, R.color.tx3));
        timeTotal = Ui.text(act, "0:00", 11f, Ui.color(act, R.color.tx3));
        times.addView(timeNow, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        times.addView(timeTotal);
        root.addView(times);

        progressBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int prog, boolean fromUser) {
                if (fromUser) {
                    int total = playDurationMs();
                    timeNow.setText(fmt((long) (total * prog / 1000.0)));
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { userSeeking = true; }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                userSeeking = false;
                int total = playDurationMs();
                if (total > 0) m.hub().seek((long) (total * sb.getProgress() / 1000.0));
            }
        });

        // 播放控制按钮
        LinearLayout ctrl = Ui.row(act);
        ctrl.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams cLp = Ui.matchWrap();
        cLp.topMargin = Ui.dp(act, 6);

        Button prev = roundBtn("⏮", 46);
        prev.setOnClickListener(v -> m.hub().prev());
        playBtn = roundBtn("▶", 58);
        playBtn.setOnClickListener(v -> {
            if (playingNow) m.hub().pause();
            else m.hub().play();
        });
        Button next = roundBtn("⏭", 46);
        next.setOnClickListener(v -> m.hub().next());

        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(
                Ui.dp(act, 46), Ui.dp(act, 46));
        b1.rightMargin = Ui.dp(act, 22);
        ctrl.addView(prev, b1);
        ctrl.addView(playBtn, new LinearLayout.LayoutParams(
                Ui.dp(act, 58), Ui.dp(act, 58)));
        LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(
                Ui.dp(act, 46), Ui.dp(act, 46));
        b2.leftMargin = Ui.dp(act, 22);
        ctrl.addView(next, b2);
        root.addView(ctrl, cLp);

        // 音量
        root.addView(Ui.divider(act));
        LinearLayout volRow = Ui.row(act);
        volRow.addView(Ui.text(act, "音量", 13f, Ui.color(act, R.color.tx2)));
        volumeBar = new SeekBar(act);
        volumeBar.setMax(100);
        LinearLayout.LayoutParams vLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        vLp.leftMargin = Ui.dp(act, 10);
        volRow.addView(volumeBar, vLp);
        volLabel = Ui.text(act, "—", 13f, Ui.color(act, R.color.tx));
        volRow.addView(volLabel);
        root.addView(volRow);

        volumeBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int prog, boolean fromUser) {
                if (fromUser) volLabel.setText(String.valueOf(prog));
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                m.hub().setVolume(sb.getProgress());
            }
        });
    }

    private Button roundBtn(String label, int sizeDp) {
        Button b = new Button(act);
        b.setText(label);
        b.setTextSize(18f);
        b.setTextColor(label.equals("▶") ? android.graphics.Color.WHITE
                : Ui.color(act, R.color.tx));
        b.setBackground(Ui.round(act, Ui.color(act, label.equals("▶") ? R.color.pri
                : R.color.card2), 99f));
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinHeight(0);
        b.setStateListAnimator(null);
        return b;
    }

    private JSONObject musicInfo;

    private int playDurationMs() {
        if (musicInfo == null) return 0;
        long d = musicInfo.optLong("duration", 0);
        // 控制台里 duration 可能是秒或毫秒，取较大解释
        if (d > 0 && d < 100000) d = d * 1000;
        return (int) d;
    }

    public void update(JSONObject info) {
        if (info == null) return;
        JSONObject mi = info.optJSONObject("music_info");
        if (mi == null && (info.has("title") || info.has("artist") || info.has("duration"))) {
            mi = info;
        }
        musicInfo = mi;

        if (mi != null) {
            String t = mi.optString("title", "");
            String ar = mi.optString("artist", mi.optString("arist", ""));
            title.setText(t.isEmpty() ? "未在播放" : t);
            artist.setText(ar.isEmpty() ? "—" : ar);

            String cov = mi.optString("albumUrl", mi.optString("cover", ""));
            if (!cov.isEmpty() && !cov.equals(lastCoverUrl)) {
                lastCoverUrl = cov;
                loadCover(cov);
            }
        } else {
            int playType = info.optInt("play_type", 0);
            if (playType == 4) {
                title.setText("蓝牙模式");
            } else if (playType == 2) {
                title.setText("DLNA 模式");
            } else if (playType == 3) {
                title.setText("AirPlay 模式");
            } else {
                title.setText("未在播放");
            }
            artist.setText("—");
        }

        // 播放状态（兼容 Hub playing/playState 与旧协议 play_state）
        int ps = info.optInt("play_state", info.optInt("playState", 0));
        boolean playing = info.has("playing") ? info.optBoolean("playing", false) : (ps == 1 || ps == 2);
        playingNow = playing;
        playBtn.setText(playing ? "⏸" : "▶");
        stateLabel.setText(playing ? "正在播放" : (ps == 3 ? "已暂停" : "已停止"));

        // 音量（兼容 Hub volume 与旧协议 vol）
        int vol = info.has("volume") ? info.optInt("volume", -1) : info.optInt("vol", -1);
        if (vol >= 0 && vol != lastVol) {
            lastVol = vol;
            volumeBar.setProgress(vol);
            volLabel.setText(String.valueOf(vol));
        }

        // 进度
        int total = playDurationMs();
        if (total > 0 && !userSeeking) {
            progressBar.setEnabled(true);
            timeTotal.setText(fmt(total));
            // 进度由 play_state 内的 position 提供（部分固件没有，退化为不确定）
            long pos = mi != null ? mi.optLong("position", 0) : info.optLong("position", 0);
            if (pos > 0 && pos < 100000 && total >= 100000) pos = pos * 1000;
            if (pos > 0) {
                progressBar.setProgress((int) (pos * 1000 / total));
                timeNow.setText(fmt(pos));
            }
        } else {
            progressBar.setEnabled(false);
            timeTotal.setText("0:00");
        }
    }

    public void onMessage(JSONObject msg) {
        String type = msg.optString("type");
        if ("shell".equals(type) || "sends".equals(type)) return;
    }

    private void loadCover(String url) {
        new Thread(() -> {
            try {
                String u = url;
                if (!u.startsWith("http")) {
                    u = "http://" + m.hub().host() + ":" + m.hub().port() + "/" + u;
                }
                HttpURLConnection conn = (HttpURLConnection) new URL(u).openConnection();
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(6000);
                InputStream is = conn.getInputStream();
                Bitmap bm = BitmapFactory.decodeStream(is);
                is.close();
                if (bm != null) ui.post(() -> cover.setImageBitmap(bm));
            } catch (Exception ignore) {
            }
        }).start();
    }

    private static String fmt(long ms) {
        if (ms <= 0) return "0:00";
        long s = ms / 1000;
        return String.format(java.util.Locale.US, "%d:%02d", s / 60, s % 60);
    }
}
