package com.r1.app;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

/**
 * 卡片 2：屏幕控制 —— 镜像画面 + 远程触控 + 按键。
 *
 * 屏幕流由 Hub 自己实现（Unisound / EchoService / 老汪 WebServer 三者均无 screencap 能力）：
 *   start_screencap → Hub 用 /system/bin/screencap 抓帧后持续推送 JPEG
 * 触控通过 input 消息回传：tap / swipe / keyevent
 */
public class ScreenCard {

    private final Activity act;
    private final MainActivity m;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final LinearLayout root;
    private ImageView screen;
    private TextView hint;
    private Button toggleBtn;
    private boolean streaming = false;
    private Bitmap lastBitmap;

    // 触控坐标换算
    private float downX, downY;
    private long downAt;
    private boolean moved = false;

    public ScreenCard(Activity act, MainActivity m) {
        this.act = act;
        this.m = m;
        root = Ui.card(act);
        build();
    }

    public View view() { return root; }

    private void build() {
        root.addView(Ui.cardHeader(act, "屏幕控制", null));

        hint = Ui.text(act, "R1 顶部屏幕 720×480，可远程查看并触控", 12f,
                Ui.color(act, R.color.tx2));
        LinearLayout.LayoutParams hLp = Ui.matchWrap();
        hLp.topMargin = Ui.dp(act, 6);
        root.addView(hint, hLp);

        screen = new ImageView(act);
        screen.setBackground(Ui.round(act, android.graphics.Color.BLACK, 10f));
        screen.setScaleType(ImageView.ScaleType.FIT_CENTER);
        screen.setAdjustViewBounds(true);
        LinearLayout.LayoutParams sLp = Ui.matchWrap();
        sLp.topMargin = Ui.dp(act, 10);
        screen.setMinimumHeight(Ui.dp(act, 150));
        root.addView(screen, sLp);
        screen.setOnTouchListener(this::onScreenTouch);

        LinearLayout btns = Ui.row(act);
        LinearLayout.LayoutParams bLp = Ui.matchWrap();
        bLp.topMargin = Ui.dp(act, 10);

        toggleBtn = Ui.button(act, "开始镜像", true);
        toggleBtn.setOnClickListener(v -> {
            if (streaming) stopStream();
            else startStream();
        });
        btns.addView(toggleBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button back = Ui.button(act, "返回键", false);
        back.setOnClickListener(v -> m.hub().key(4));
        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b1.leftMargin = Ui.dp(act, 8);
        btns.addView(back, b1);

        Button home = Ui.button(act, "主页键", false);
        home.setOnClickListener(v -> m.hub().key(3));
        LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b2.leftMargin = Ui.dp(act, 8);
        btns.addView(home, b2);

        root.addView(btns, bLp);
    }

    public void startStream() {
        streaming = true;
        toggleBtn.setText("停止镜像");
        toggleBtn.setBackground(Ui.round(act, Ui.color(act, R.color.err), 10f));
        hint.setText("正在接收画面（15fps）…");
        m.hub().screenStart(66);
    }

    public void stopStream() {
        streaming = false;
        toggleBtn.setText("开始镜像");
        toggleBtn.setBackground(Ui.round(act, Ui.color(act, R.color.pri), 10f));
        hint.setText("已停止镜像");
        m.hub().screenStop();
    }

    /** 收到二进制帧（兼容带 4 字节 seq 头与裸帧） */
    public void onFrame(byte[] data) {
        if (!streaming || data == null || data.length < 8) return;
        try {
            int off = 0;
            boolean hasHdr4 = ((data[4] & 0xFF) == 0xFF && (data[5] & 0xFF) == 0xD8)
                    || ((data[4] & 0xFF) == 0x89 && (data[5] & 0xFF) == 0x50);
            if (hasHdr4) off = 4;
            Bitmap bm = BitmapFactory.decodeByteArray(data, off, data.length - off);
            if (bm == null) return;
            if (lastBitmap != null && lastBitmap != bm) {
                // 旧图交给 GC
            }
            lastBitmap = bm;
            screen.setImageBitmap(bm);
        } catch (Exception ignore) {
        }
    }

    private boolean onScreenTouch(View v, MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getX();
                downY = e.getY();
                downAt = System.currentTimeMillis();
                moved = false;
                return true;
            case MotionEvent.ACTION_MOVE:
                if (Math.abs(e.getX() - downX) > Ui.dp(act, 8)
                        || Math.abs(e.getY() - downY) > Ui.dp(act, 8)) {
                    moved = true;
                }
                return true;
            case MotionEvent.ACTION_UP: {
                int[] src = mapToDevice(e.getX(), e.getY());
                int[] start = mapToDevice(downX, downY);
                long dt = System.currentTimeMillis() - downAt;
                if (!moved && dt < 500) {
                    // 点击
                    m.hub().tap(src[0], src[1]);
                } else if (moved) {
                    // 滑动
                    m.hub().swipe(start[0], start[1], src[0], src[1], 200);
                } else {
                    // 长按
                    m.hub().swipe(start[0], start[1], start[0], start[1], 800);
                }
                return true;
            }
        }
        return false;
    }

    /** View 坐标 → 设备坐标（720×480） */
    private int[] mapToDevice(float x, float y) {
        int dw = lastBitmap != null ? lastBitmap.getWidth() : 720;
        int dh = lastBitmap != null ? lastBitmap.getHeight() : 480;
        float vw = screen.getWidth();
        float vh = screen.getHeight();
        if (vw <= 0 || vh <= 0) return new int[]{(int) x, (int) y};

        // FIT_CENTER 的实际显示区域
        float scale = Math.min(vw / dw, vh / dh);
        float dispW = dw * scale;
        float dispH = dh * scale;
        float offX = (vw - dispW) / 2f;
        float offY = (vh - dispH) / 2f;

        float dx = (x - offX) / scale;
        float dy = (y - offY) / scale;
        dx = Math.max(0, Math.min(dw, dx));
        dy = Math.max(0, Math.min(dh, dy));
        return new int[]{(int) dx, (int) dy};
    }

    public void update(JSONObject info) { }

    public void onMessage(JSONObject msg) {
        String type = msg.optString("type");
        if ("screen_stream_stop".equals(type) || "screen_stream_ack".equals(type)) {
            // 服务端确认，无需额外动作
        }
    }

    public void release() {
        if (streaming) {
            m.hub().screenStop();
            streaming = false;
        }
    }
}
