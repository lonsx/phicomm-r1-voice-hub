package com.r1.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 二级设置页：按 page 参数渲染不同的配置表单。
 * 层级仿微信：主页 → 设备菜单 → 这里 → (返回)
 */
public class SettingsActivity extends Activity {

    private String page = "ai";
    private String ip;
    private R1Client client;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout content;
    private final Map<String, TextView> accountStates = new LinkedHashMap<>();

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        page = getIntent().getStringExtra("page");
        if (page == null) page = "ai";
        ip = getIntent().getStringExtra("ip");
        if (ip == null) ip = new Prefs(this).lastIp();

        buildShell();
        buildPage(page);

        client = new R1Client(ip, DeviceScanner.PORT_ECHO, new R1Client.Listener() {
            @Override public void onOpen() {
                client.call("cfg.get", null, resp -> ui.post(() -> absorbCfg(resp)));
                if ("music".equals(page) || "book".equals(page)) refreshAuthStatus();
            }
            @Override public void onInfo(JSONObject info) { ui.post(() -> absorb(info)); }
            @Override public void onMessage(JSONObject msg) { }
            @Override public void onBinary(byte[] data) { }
            @Override public void onClose(int code, String reason) { }
        });
        client.connect();
    }

    private void buildShell() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.color(this, R.color.bg));

        // 顶栏
        LinearLayout bar = Ui.row(this);
        bar.setBackgroundColor(Ui.color(this, R.color.bgElev));
        int p = Ui.dp(this, 12);
        bar.setPadding(p, Ui.dp(this, 38), p, p);

        TextView back = Ui.text(this, "‹", 28f, Ui.color(this, R.color.tx));
        back.setGravity(Gravity.CENTER);
        back.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 14), 0);
        back.setOnClickListener(v -> finish());
        bar.addView(back);

        TextView title = Ui.text(this, titleOf(page), 18f, Ui.color(this, R.color.tx));
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        bar.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(bar);

        ScrollView sv = new ScrollView(this);
        content = Ui.column(this);
        content.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 32));
        sv.addView(content);
        root.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
    }

    private String titleOf(String p) {
        switch (p) {
            case "ai": return "AI 大模型";
            case "music": return "音源";
            case "book": return "有声书";
            case "ha": return "智能家居";
            case "weather": return "天气";
            case "voice": return "语音设置";
            case "light": return "灯光";
            case "cast": return "投放服务";
            case "gateway": return "语音网关";
            case "maintain": return "设备维护";
            default: return "关于";
        }
    }

    // 表单收集器：key → 控件
    private final Map<String, View> fields = new LinkedHashMap<>();

    private void buildPage(String p) {
        switch (p) {
            case "ai": buildAi(); break;
            case "music": buildMusic(); break;
            case "book": buildMusic(); break;   // 有声书已并入音源页
            case "ha": buildHa(); break;
            case "weather": buildWeather(); break;
            case "voice": buildVoice(); break;
            case "light": buildLight(); break;
            case "cast": buildCast(); break;
            case "gateway": buildVoice(); break;   // 网关已并入语音设置
            case "maintain": buildMaintain(); break;
            default: buildAbout(); break;
        }
    }

    // ==================== 各页实现 ====================

    private void buildAi() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.cardHeader(this, "对话模型", null));
        addInput(card, "ai_base_url", "接口地址", "https://api.deepseek.com/v1");
        addInput(card, "ai_api_key", "API Key", "sk-…");
        addInput(card, "ai_model", "模型名", "deepseek-chat");
        addInput(card, "ai_prompt", "系统提示词（可选）", "用口语回答，100 字以内");
        content.addView(card);

        LinearLayout card2 = Ui.card(this);
        card2.addView(Ui.cardHeader(this, "备用模型", "主模型失败时自动切换"));
        addInput(card2, "ai_backup_base_url", "接口地址", "");
        addInput(card2, "ai_backup_api_key", "API Key", "");
        addInput(card2, "ai_backup_model", "模型名", "");
        content.addView(card2);

        addSaveButton("保存 AI 配置");
    }

    /**
     * 音源：统一页，四个分组。有声书与三平台账号都归属这里。
     * ① 开关与优先级  ② 本地与在线曲库  ③ 平台账号（扫码）  ④ 有声书
     */
    private void buildMusic() {
        // ① 开关与优先级
        LinearLayout g1 = Ui.card(this);
        g1.addView(Ui.cardHeader(this, "音源开关与优先级", "数字越小越优先，关掉则不参与搜索"));
        addSwitch(g1, "src_local_enable", "本地音乐库（Navidrome）", true);
        addSwitch(g1, "src_netease_enable", "网易云音乐", true);
        addSwitch(g1, "src_qq_enable", "QQ 音乐", false);
        addSwitch(g1, "src_kuwo_enable", "酷我音乐", false);
        addSwitch(g1, "src_book_enable", "有声书", true);
        addInput(g1, "order_local", "本地库顺序", "1");
        addInput(g1, "order_netease", "网易云顺序", "2");
        addInput(g1, "order_qq", "QQ 音乐顺序", "3");
        content.addView(g1);

        // ② 本地与在线曲库
        LinearLayout g2 = Ui.card(this);
        g2.addView(Ui.cardHeader(this, "本地音乐库", "Navidrome / Subsonic"));
        addInput(g2, "nd_url", "服务器地址", "http://[IP]:4533");
        addInput(g2, "nd_user", "用户名", "admin");
        addInput(g2, "nd_pass", "密码", "");
        addInput(g2, "nd_bitrate", "转码码率 (kbps)", "320");
        content.addView(g2);

        LinearLayout g3 = Ui.card(this);
        g3.addView(Ui.cardHeader(this, "在线曲库", "需要对应的 API 服务"));
        addInput(g3, "netease_api", "网易云 API 地址", "http://[IP]:3000");
        addInput(g3, "qq_api", "QQ 音乐 API 地址", "");
        addInput(g3, "kuwo_api", "酷我接口地址（留空用内置 SDK）", "");
        content.addView(g3);

        // ③ 平台账号
        LinearLayout g4 = Ui.card(this);
        g4.addView(Ui.cardHeader(this, "平台账号", "扫码登录后可搜索全曲库、同步收藏"));
        addAccountRow(g4, "kuwo", "酷我音乐");
        addAccountRow(g4, "netease", "网易云音乐");
        addAccountRow(g4, "qq", "QQ 音乐");
        TextView noteAcc = Ui.text(this,
                "点「扫码登录」后，二维码直接显示在手机弹窗上（音箱无屏幕），扫码确认即可长期保持登录态。",
                11f, Ui.color(this, R.color.tx3));
        LinearLayout.LayoutParams nAccLp = Ui.matchWrap();
        nAccLp.topMargin = Ui.dp(this, 8);
        g4.addView(noteAcc, nAccLp);
        content.addView(g4);

        // ④ 有声书（仅在线喜马拉雅）
        LinearLayout g5 = Ui.card(this);
        g5.addView(Ui.cardHeader(this, "有声书 · 在线喜马拉雅", "设备转发检索、选集与断点续播"));
        addSwitch(g5, "book_online_enable", "启用喜马拉雅在线有声书", false);
        addInput(g5, "xmly_proxy", "喜马拉雅服务地址", "http://192.168.1.20:8090");
        TextView note2 = Ui.text(this,
                "需配合服务端提供 /api/ab/search、/api/ab/episodes 等接口；语音说「听有声书/喜马拉雅…」即可点播。",
                11f, Ui.color(this, R.color.tx3));
        LinearLayout.LayoutParams n2Lp = Ui.matchWrap();
        n2Lp.topMargin = Ui.dp(this, 8);
        g5.addView(note2, n2Lp);
        content.addView(g5);

        LinearLayout g8 = Ui.card(this);
        g8.addView(Ui.cardHeader(this, "播放行为", null));
        addSwitch(g8, "book_autoplay_next", "播完自动下一集", true);
        addSwitch(g8, "book_resume", "记住上次播放位置", true);
        content.addView(g8);

        addSaveButton("保存音源设置");
    }

    /**
     * 平台账号行：名称 + 登录状态 + 扫码登录按钮（在本机弹窗展示 Base64 二维码并轮询）。
     */
    private void addAccountRow(LinearLayout parent, final String platform, String label) {
        LinearLayout row = Ui.row(this);
        row.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));

        LinearLayout col = Ui.column(this);
        col.addView(Ui.text(this, label, 15f, Ui.color(this, R.color.tx)));
        final TextView state = Ui.text(this, "未登录", 11f, Ui.color(this, R.color.tx3));
        accountStates.put(platform, state);
        col.addView(state);
        row.addView(col, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        Button btn = Ui.button(this, "扫码登录", false);
        btn.setOnClickListener(v -> {
            if (client == null || client.isClosed()) {
                toast("未连接音箱");
                return;
            }
            btn.setEnabled(false);
            JSONObject args = new JSONObject();
            try { args.put("app", platform); } catch (Exception ignored) { }
            client.call("auth.qrcode.get", args, resp -> ui.post(() -> {
                btn.setEnabled(true);
                if (resp == null || !resp.optBoolean("ok")) {
                    JSONObject d = resp == null ? null : resp.optJSONObject("data");
                    toast(d != null ? d.optString("note", "获取二维码失败") : "获取二维码失败");
                    return;
                }
                JSONObject d = resp.optJSONObject("data");
                String img = d == null ? "" : d.optString("image", "");
                String token = d == null ? "" : d.optString("qrsig", d.optString("key", ""));
                if (img.isEmpty() || token.isEmpty()) {
                    toast("未返回有效二维码");
                    return;
                }
                state.setText("等待扫码…");
                state.setTextColor(Ui.color(this, R.color.warn));
                showQrDialog(platform, label, img, token, state);
            }));
        });
        row.addView(btn);
        parent.addView(row);
    }

    private void showQrDialog(String platform, String label, String imgDataUri, String token, TextView rowState) {
        Bitmap bmp = decodeQrBitmap(imgDataUri);
        if (bmp == null) {
            toast("二维码图片解码失败");
            return;
        }
        LinearLayout box = Ui.column(this);
        box.setPadding(Ui.dp(this, 20), Ui.dp(this, 16), Ui.dp(this, 20), Ui.dp(this, 12));
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        ImageView iv = new ImageView(this);
        iv.setImageBitmap(bmp);
        int sz = Ui.dp(this, 220);
        box.addView(iv, new LinearLayout.LayoutParams(sz, sz));
        TextView tv = Ui.text(this, "请用对应 App 扫描并在手机确认", 13f, Ui.color(this, R.color.tx2));
        tv.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tvLp = Ui.matchWrap();
        tvLp.topMargin = Ui.dp(this, 12);
        box.addView(tv, tvLp);

        final boolean[] alive = { true };
        AlertDialog dlg = new AlertDialog.Builder(this)
                .setTitle(label + " · 扫码登录")
                .setView(box)
                .setNegativeButton("关闭", (d, w) -> alive[0] = false)
                .create();
        dlg.setOnDismissListener(d -> alive[0] = false);
        dlg.show();

        pollQrDialog(platform, token, alive, dlg, tv, rowState, 0);
    }

    private void pollQrDialog(String platform, String token, boolean[] alive, AlertDialog dlg,
                              TextView tv, TextView rowState, int tries) {
        if (!alive[0] || client == null || client.isClosed()) return;
        if (tries > 60) {
            tv.setText("二维码已超时，请重新获取");
            return;
        }
        ui.postDelayed(() -> {
            if (!alive[0] || client == null || client.isClosed()) return;
            JSONObject args = new JSONObject();
            try {
                args.put("app", platform);
                args.put("qrsig", token);
                args.put("key", token);
            } catch (Exception ignored) { }
            client.call("auth.qrcode.state", args, resp -> ui.post(() -> {
                if (!alive[0]) return;
                JSONObject d = resp == null ? null : resp.optJSONObject("data");
                String st = d == null ? "pending" : d.optString("state", "pending");
                if ("ok".equals(st)) {
                    alive[0] = false;
                    String nick = d.optString("nick", "");
                    rowState.setText("已登录" + (nick.isEmpty() ? "" : "：" + nick));
                    rowState.setTextColor(Ui.color(this, R.color.ok));
                    toast(labelOf(platform) + " 登录成功");
                    try { dlg.dismiss(); } catch (Throwable ignore) { }
                } else if ("scanned".equals(st)) {
                    tv.setText("已扫码，请在手机上点击确认");
                    pollQrDialog(platform, token, alive, dlg, tv, rowState, tries + 1);
                } else if ("expired".equals(st) || "error".equals(st)) {
                    alive[0] = false;
                    tv.setText(d != null ? d.optString("msg", "二维码已失效") : "二维码已失效");
                } else {
                    pollQrDialog(platform, token, alive, dlg, tv, rowState, tries + 1);
                }
            }));
        }, 2000);
    }

    private static Bitmap decodeQrBitmap(String dataUri) {
        if (dataUri == null) return null;
        int idx = dataUri.indexOf("base64,");
        if (idx < 0) return null;
        try {
            byte[] raw = Base64.decode(dataUri.substring(idx + 7), Base64.DEFAULT);
            return BitmapFactory.decodeByteArray(raw, 0, raw.length);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String labelOf(String p) {
        if ("netease".equals(p)) return "网易云音乐";
        if ("kuwo".equals(p)) return "酷我音乐";
        return "QQ 音乐";
    }

    /** 灯光：开关 / 亮度 / 速度 / 缩放 / 效果 / 自定义颜色（效果模式复刻小飞 arg1=68/70） */
    private void buildLight() {
        LinearLayout c1 = Ui.card(this);
        c1.addView(Ui.cardHeader(this, "基础", null));
        addSwitch(c1, "light_power", "灯光开关", true);
        addInput(c1, "light_brightness", "亮度 (0-100)", "80");
        addInput(c1, "light_speed", "渐变速度 (1-100)", "50");
        addInput(c1, "light_scale", "缩放 (0 或 1)", "0");
        content.addView(c1);

        LinearLayout c2 = Ui.card(this);
        c2.addView(Ui.cardHeader(this, "效果模式", "七彩与旋转为自研扩展"));
        addInput(c2, "light_effect", "效果 (off/rainbow/rotate/mono/pulse)", "mono");
        addInput(c2, "light_color", "自定义颜色 (#RRGGBB)", "#4C8DFF");
        TextView note = Ui.text(this,
                "mono 单色常亮 · rainbow 七彩呼吸 · rotate 旋转 · pulse 随音乐律动。"
                        + "律动模式读音频频谱，低频映射暖色、高频映射冷色。",
                11f, Ui.color(this, R.color.tx3));
        LinearLayout.LayoutParams nLp = Ui.matchWrap();
        nLp.topMargin = Ui.dp(this, 8);
        c2.addView(note, nLp);
        content.addView(c2);

        addSaveButton("保存灯光设置");
    }

    private void buildHa() {        LinearLayout card = Ui.card(this);
        card.addView(Ui.cardHeader(this, "Home Assistant", null));
        addInput(card, "ha_url", "服务地址", "http://192.168.1.10:8123");
        addInput(card, "ha_token", "长期访问令牌", "");
        addInput(card, "ha_agent", "对话代理 ID", "conversation.home_assistant");
        TextView note = Ui.text(this, "令牌在 HA 个人资料页底部「长期访问令牌」创建。", 11f,
                Ui.color(this, R.color.tx3));
        LinearLayout.LayoutParams nLp = Ui.matchWrap();
        nLp.topMargin = Ui.dp(this, 8);
        card.addView(note, nLp);
        content.addView(card);
        addSaveButton("保存 HA 配置");
    }

    private void buildWeather() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.cardHeader(this, "和风天气", null));
        addInput(card, "qw_url", "API Host", "https://devapi.qweather.com");
        addInput(card, "qw_key", "API Key", "");
        addInput(card, "qw_kid", "凭据 ID (Kid)", "");
        addInput(card, "qw_iss", "签发者 (Issuer，可选)", "");
        addInput(card, "qw_project_id", "项目 ID (Project ID)", "");
        addInput(card, "qw_private_key", "Ed25519 私钥 (PEM/Base64/Hex)", "");
        addInput(card, "qw_city", "默认城市", "");
        TextView note = Ui.text(this, "新版和风天气使用 Ed25519 JWT 签名，需填写 API Host、Kid、Project ID 与私钥。",
                11f, Ui.color(this, R.color.tx3));
        LinearLayout.LayoutParams nLp = Ui.matchWrap();
        nLp.topMargin = Ui.dp(this, 8);
        card.addView(note, nLp);
        content.addView(card);
        addSaveButton("保存天气配置");
    }

    private void buildVoice() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.cardHeader(this, "唤醒", null));
        addInput(card, "wakeup_word", "唤醒词", "小讯小讯");
        addSwitch(card, "wakeup_xiaoai", "同时启用小爱唤醒", false);
        content.addView(card);

        LinearLayout card2 = Ui.card(this);
        card2.addView(Ui.cardHeader(this, "播报音色", null));
        addInput(card2, "tts_voice", "音色", "zh-CN-XiaoxiaoNeural");
        addInput(card2, "tts_speed", "语速 (0.5 ~ 2.0)", "1.0");
        TextView note = Ui.text(this, "音色由 R1 原生 TTS 引擎决定，部分参数需要网关支持。",
                11f, Ui.color(this, R.color.tx3));
        LinearLayout.LayoutParams nLp = Ui.matchWrap();
        nLp.topMargin = Ui.dp(this, 8);
        card2.addView(note, nLp);
        content.addView(card2);

        // 语音网关：仅地址与密钥，无激活码、无心跳
        LinearLayout card3 = Ui.card(this);
        card3.addView(Ui.cardHeader(this, "语音网关", "可选。留空则走原厂云知声"));
        addSwitch(card3, "gw_enable", "启用自建网关", false);
        addInput(card3, "gw_url", "网关地址", "http://[IP]:8090");
        addInput(card3, "gw_asr_model", "识别模型", "FunAudioLLM/SenseVoiceSmall");
        addInput(card3, "gw_tts_engine", "合成引擎 (edge/xfyun)", "edge");
        addInput(card3, "gw_edge_voice", "Edge 音色", "zh-CN-XiaoxiaoNeural");
        addInput(card3, "gw_xf_appid", "讯飞 AppID", "");
        addInput(card3, "gw_xf_apikey", "讯飞 APIKey", "");
        addInput(card3, "gw_xf_apisecret", "讯飞 APISecret", "");
        TextView gwNote = Ui.text(this,
                "本项目不自带激活码体系，填好地址与密钥即刻生效，无到期续期。",
                11f, Ui.color(this, R.color.tx3));
        LinearLayout.LayoutParams gwLp = Ui.matchWrap();
        gwLp.topMargin = Ui.dp(this, 8);
        card3.addView(gwNote, gwLp);
        content.addView(card3);

        addSaveButton("保存语音设置");
    }

    private void buildCast() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.cardHeader(this, "投放服务", "允许手机 / 电脑投送音频"));
        addSwitch(card, "dlna_enable", "DLNA", false);
        addSwitch(card, "airplay_enable", "AirPlay", false);
        addSwitch(card, "miplay_enable", "MiPlay（小米投屏）", false);
        addSwitch(card, "bt_service_enable", "蓝牙服务常开", false);
        addSwitch(card, "service_normally", "投放服务后台常驻", false);
        content.addView(card);

        LinearLayout card2 = Ui.card(this);
        card2.addView(Ui.cardHeader(this, "说明", null));
        card2.addView(Ui.text(this,
                "投放开关直接下发到音箱，部分选项需要音箱端服务支持，切换后可能需重启播放服务才生效。",
                12f, Ui.color(this, R.color.tx2)));
        content.addView(card2);
    }

    private void buildMaintain() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.cardHeader(this, "设备信息", null));
        LinearLayout infoBox = Ui.column(this);
        card.addView(infoBox);
        content.addView(card);
        infoBox.setTag("__info__");

        LinearLayout card2 = Ui.card(this);
        card2.addView(Ui.cardHeader(this, "设备名", null));
        addInput(card2, "device_name", "名称", "");
        Button setName = Ui.button(this, "修改设备名", true);
        setName.setOnClickListener(v -> {
            String name = textOf("device_name");
            if (name.isEmpty()) {
                toast("请输入名称");
                return;
            }
            if (client != null) client.setDeviceName(name);
            toast("已下发修改");
        });
        LinearLayout.LayoutParams snLp = Ui.matchWrap();
        snLp.topMargin = Ui.dp(this, 10);
        card2.addView(setName, snLp);
        content.addView(card2);

        LinearLayout card3 = Ui.card(this);
        card3.addView(Ui.cardHeader(this, "操作", null));
        Button reboot = Ui.button(this, "重启播放服务", false);
        reboot.setOnClickListener(v -> {
            if (client != null) client.rebootEcho();
            toast("已下发重启，约需 30 秒");
        });
        LinearLayout.LayoutParams rLp = Ui.matchWrap();
        rLp.topMargin = Ui.dp(this, 10);
        card3.addView(reboot, rLp);

        Button adb = Ui.button(this, "打开 ADB 控制台", false);
        adb.setOnClickListener(v -> {
            android.content.Intent i = new android.content.Intent(this, AdbActivity.class);
            i.putExtra("ip", ip);
            startActivity(i);
        });
        LinearLayout.LayoutParams aLp = Ui.matchWrap();
        aLp.topMargin = Ui.dp(this, 8);
        card3.addView(adb, aLp);
        content.addView(card3);
    }

    private void buildAbout() {
        LinearLayout card = Ui.card(this);
        card.addView(Ui.cardHeader(this, "连接信息", null));
        card.addView(Ui.infoRow(this, "音箱地址", ip));
        card.addView(Ui.infoRow(this, "控制端口", String.valueOf(DeviceScanner.PORT_ECHO)));
        card.addView(Ui.infoRow(this, "调试端口", String.valueOf(DeviceScanner.PORT_ADB)));
        content.addView(card);

        LinearLayout card2 = Ui.card(this);
        card2.addView(Ui.cardHeader(this, "关于", null));
        card2.addView(Ui.text(this, "R1 控制台", 14f, Ui.color(this, R.color.tx)));
        card2.addView(Ui.text(this,
                "手机端 App，与音箱端 EchoService 配合使用。\n"
                        + "播放控制、屏幕镜像、音效、蓝牙均通过音箱 WebSocket 下发。",
                12f, Ui.color(this, R.color.tx2)));
        content.addView(card2);

        LinearLayout card3 = Ui.card(this);
        card3.addView(Ui.cardHeader(this, "切换设备", null));
        Button sw = Ui.button(this, "断开并选择其他设备", false);
        sw.setOnClickListener(v -> {
            android.content.Intent i = new android.content.Intent(this, ConnectActivity.class);
            i.setFlags(android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            finish();
        });
        LinearLayout.LayoutParams sLp = Ui.matchWrap();
        sLp.topMargin = Ui.dp(this, 10);
        card3.addView(sw, sLp);
        content.addView(card3);
    }

    // ==================== 表单控件 ====================

    private void addInput(LinearLayout parent, String key, String label, String hint) {
        LinearLayout box = Ui.column(this);
        LinearLayout.LayoutParams bLp = Ui.matchWrap();
        bLp.topMargin = Ui.dp(this, 12);

        box.addView(Ui.text(this, label, 12f, Ui.color(this, R.color.tx2)));
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(Ui.color(this, R.color.tx3));
        et.setTextColor(Ui.color(this, R.color.tx));
        et.setTextSize(14f);
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        et.setBackground(Ui.roundStroke(this, Ui.color(this, R.color.card2),
                Ui.color(this, R.color.line), 10f));
        int p = Ui.dp(this, 11);
        et.setPadding(p, p, p, p);
        LinearLayout.LayoutParams eLp = Ui.matchWrap();
        eLp.topMargin = Ui.dp(this, 6);
        box.addView(et, eLp);

        fields.put(key, et);
        parent.addView(box, bLp);
    }

    private void addSwitch(LinearLayout parent, String key, String label, boolean def) {
        LinearLayout r = Ui.row(this);
        LinearLayout.LayoutParams rLp = Ui.matchWrap();
        rLp.topMargin = Ui.dp(this, 10);
        r.addView(Ui.text(this, label, 14f, Ui.color(this, R.color.tx)),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(this);
        sw.setChecked(def);
        r.addView(sw);
        fields.put(key, sw);
        parent.addView(r, rLp);
    }

    private void addSaveButton(String label) {
        Button b = Ui.button(this, label, true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 48));
        lp.topMargin = Ui.dp(this, 8);
        b.setOnClickListener(v -> save());
        content.addView(b, lp);
    }

    /** 通过 EchoHub WebSocket `cfg.set` 下发配置（并同步到 device WebConfig） */
    private void save() {
        if (client == null || client.isClosed()) {
            toast("未连接音箱，无法保存");
            return;
        }
        JSONObject vals = new JSONObject();
        try {
            collectMappedConfig(vals);
        } catch (Exception ignored) { }
        if (vals.length() == 0) {
            toast("没有需要保存的配置项");
            return;
        }
        JSONObject args = new JSONObject();
        try { args.put("values", vals); } catch (Exception ignored) { }
        client.call("cfg.set", args, resp -> ui.post(() -> {
            if (resp != null && resp.optBoolean("ok")) {
                toast("已保存并同步到音箱（" + vals.length() + " 项）");
            } else {
                String err = resp == null ? "无响应" : resp.optString("msg", resp.optString("err", "保存失败"));
                toast("保存失败: " + err);
            }
        }));
    }

    private void refreshAuthStatus() {
        if (client == null || client.isClosed()) return;
        client.call("auth.status", null, resp -> ui.post(() -> absorbAuth(resp)));
    }

    private void absorbAuth(JSONObject resp) {
        if (resp == null || !resp.optBoolean("ok")) return;
        JSONObject d = resp.optJSONObject("data");
        if (d == null) return;
        for (Map.Entry<String, TextView> e : accountStates.entrySet()) {
            JSONObject st = d.optJSONObject(e.getKey());
            if (st == null) continue;
            if (st.optBoolean("logged")) {
                String nick = st.optString("nick", "");
                e.getValue().setText("已登录" + (nick.isEmpty() ? "" : "：" + nick));
                e.getValue().setTextColor(Ui.color(this, R.color.ok));
            } else {
                e.getValue().setText("未登录");
                e.getValue().setTextColor(Ui.color(this, R.color.tx3));
            }
        }
    }

    private void absorbCfg(JSONObject resp) {
        if (resp == null || !resp.optBoolean("ok")) return;
        JSONObject v = resp.optJSONObject("data");
        if (v == null) return;
        setField("ai_base_url", v.optString("ai.baseUrl", ""));
        setField("ai_api_key", v.optString("ai.apiKey", ""));
        setField("ai_model", v.optString("ai.model", ""));
        setField("ai_prompt", v.optString("ai.prompt", ""));
        setField("ai_backup_base_url", v.optString("ai.backupBaseUrl", ""));
        setField("ai_backup_api_key", v.optString("ai.backupApiKey", ""));
        setField("ai_backup_model", v.optString("ai.backupModel", ""));
        setField("src_local_enable", v.optBoolean("music.local.enabled", false));
        setField("src_netease_enable", v.optBoolean("music.netease.enabled", false));
        setField("src_qq_enable", v.optBoolean("music.qq.enabled", false));
        setField("src_kuwo_enable", v.optBoolean("music.kuwo.enabled", true));
        setField("nd_url", v.optString("music.local.url", ""));
        setField("nd_user", v.optString("music.local.user", ""));
        setField("nd_pass", v.optString("music.local.pass", ""));
        setField("nd_bitrate", v.optString("music.local.bitrate", "192"));
        setField("netease_api", v.optString("music.netease.api", ""));
        setField("qq_api", v.optString("music.qq.api", ""));
        setField("book_online_enable", v.optBoolean("book.enabled", false));
        setField("xmly_proxy", v.optString("book.url", ""));
        setField("ha_url", v.optString("ha.url", ""));
        setField("ha_token", v.optString("ha.token", ""));
        setField("ha_agent", v.optString("ha.agent", ""));
        setField("qw_url", v.optString("weather.url", "https://devapi.qweather.com"));
        setField("qw_key", v.optString("weather.key", ""));
        setField("qw_kid", v.optString("weather.kid", ""));
        setField("qw_iss", v.optString("weather.iss", ""));
        setField("qw_project_id", v.optString("weather.projectId", ""));
        setField("qw_private_key", v.optString("weather.privateKey", ""));
        setField("qw_city", v.optString("weather.city", ""));
        setField("wakeup_word", v.optString("voice.wakeupWord", ""));
        setField("tts_voice", v.optString("voice.ttsVoice", ""));
        setField("tts_speed", String.valueOf(v.opt("voice.ttsSpeed")));
        setField("gw_enable", v.optBoolean("gw.enabled", false));
        setField("gw_url", v.optString("gw.url", ""));
        setField("gw_asr_model", v.optString("gw.asrModel", ""));
        setField("gw_tts_engine", v.optString("gw.ttsEngine", ""));
        setField("gw_edge_voice", v.optString("gw.edgeVoice", ""));
        setField("gw_xf_appid", v.optString("gw.xfAppId", ""));
        setField("gw_xf_apikey", v.optString("gw.xfApiKey", ""));
        setField("gw_xf_apisecret", v.optString("gw.xfApiSecret", ""));
        setField("light_power", !"off".equals(v.optString("light.effect", "mono")));
        setField("light_brightness", String.valueOf(v.opt("light.brightness")));
        setField("light_speed", String.valueOf(v.opt("light.speed")));
        setField("light_effect", v.optString("light.effect", "mono"));
        setField("light_color", v.optString("light.color", "#4C8DFF"));
        setField("dlna_enable", v.optBoolean("cast.dlna", false));
        setField("airplay_enable", v.optBoolean("cast.airplay", false));
        setField("miplay_enable", v.optBoolean("cast.miplay", false));
        setField("bt_service_enable", v.optBoolean("bt.enabled", false));
    }

    private void setField(String key, Object val) {
        View v = fields.get(key);
        if (v instanceof EditText) {
            String s = val == null ? "" : String.valueOf(val);
            if (!"null".equals(s)) ((EditText) v).setText(s);
        } else if (v instanceof Switch) {
            ((Switch) v).setChecked(Boolean.TRUE.equals(val));
        }
    }

    private void collectMappedConfig(JSONObject vals) throws Exception {
        putStr(vals, "ai_base_url", "ai.baseUrl");
        putStr(vals, "ai_api_key", "ai.apiKey");
        putStr(vals, "ai_model", "ai.model");
        putStr(vals, "ai_prompt", "ai.prompt");
        if (fields.containsKey("ai_base_url")) {
            vals.put("ai.enabled", !textOf("ai_base_url").isEmpty());
        }
        putStr(vals, "ai_backup_base_url", "ai.backupBaseUrl");
        putStr(vals, "ai_backup_api_key", "ai.backupApiKey");
        putStr(vals, "ai_backup_model", "ai.backupModel");
        if (fields.containsKey("ai_backup_base_url")) {
            vals.put("ai.backupEnabled", !textOf("ai_backup_base_url").isEmpty());
        }
        putBool(vals, "src_local_enable", "music.local.enabled");
        putBool(vals, "src_netease_enable", "music.netease.enabled");
        putBool(vals, "src_qq_enable", "music.qq.enabled");
        putBool(vals, "src_kuwo_enable", "music.kuwo.enabled");
        putStr(vals, "nd_url", "music.local.url");
        putStr(vals, "nd_user", "music.local.user");
        putStr(vals, "nd_pass", "music.local.pass");
        putStr(vals, "nd_bitrate", "music.local.bitrate");
        if (fields.containsKey("netease_api")) {
            String u = textOf("netease_api");
            vals.put("music.netease.api", u);
            vals.put("music.netease.mode", u.isEmpty() ? "device" : "docker");
        }
        if (fields.containsKey("qq_api")) {
            String u = textOf("qq_api");
            vals.put("music.qq.api", u);
            vals.put("music.qq.mode", u.isEmpty() ? "device" : "docker");
        }
        putBool(vals, "book_online_enable", "book.enabled");
        putStr(vals, "xmly_proxy", "book.url");
        putStr(vals, "ha_url", "ha.url");
        putStr(vals, "ha_token", "ha.token");
        putStr(vals, "ha_agent", "ha.agent");
        if (fields.containsKey("ha_url")) {
            vals.put("ha.enabled", !textOf("ha_url").isEmpty());
        }
        putStr(vals, "qw_url", "weather.url");
        putStr(vals, "qw_key", "weather.key");
        putStr(vals, "qw_kid", "weather.kid");
        putStr(vals, "qw_iss", "weather.iss");
        putStr(vals, "qw_project_id", "weather.projectId");
        putStr(vals, "qw_private_key", "weather.privateKey");
        putStr(vals, "qw_city", "weather.city");
        if (fields.containsKey("qw_key") || fields.containsKey("qw_kid") || fields.containsKey("qw_private_key")) {
            vals.put("weather.enabled", !textOf("qw_key").isEmpty()
                    || (!textOf("qw_kid").isEmpty() && (!textOf("qw_project_id").isEmpty() || !textOf("qw_iss").isEmpty())));
        }
        putStr(vals, "wakeup_word", "voice.wakeupWord");
        putStr(vals, "tts_voice", "voice.ttsVoice");
        putStr(vals, "tts_speed", "voice.ttsSpeed");
        putBool(vals, "gw_enable", "gw.enabled");
        putStr(vals, "gw_url", "gw.url");
        putStr(vals, "gw_asr_model", "gw.asrModel");
        putStr(vals, "gw_tts_engine", "gw.ttsEngine");
        putStr(vals, "gw_edge_voice", "gw.edgeVoice");
        putStr(vals, "gw_xf_appid", "gw.xfAppId");
        putStr(vals, "gw_xf_apikey", "gw.xfApiKey");
        putStr(vals, "gw_xf_apisecret", "gw.xfApiSecret");
        putStr(vals, "light_effect", "light.effect");
        putStr(vals, "light_color", "light.color");
        putStr(vals, "light_brightness", "light.brightness");
        putStr(vals, "light_speed", "light.speed");
        putBool(vals, "dlna_enable", "cast.dlna");
        putBool(vals, "airplay_enable", "cast.airplay");
        putBool(vals, "miplay_enable", "cast.miplay");
        putBool(vals, "bt_service_enable", "bt.enabled");
    }

    private void putStr(JSONObject dst, String fieldKey, String cfgKey) throws Exception {
        View v = fields.get(fieldKey);
        if (v instanceof EditText) {
            dst.put(cfgKey, ((EditText) v).getText().toString().trim());
        }
    }

    private void putBool(JSONObject dst, String fieldKey, String cfgKey) throws Exception {
        View v = fields.get(fieldKey);
        if (v instanceof Switch) {
            dst.put(cfgKey, ((Switch) v).isChecked());
        }
    }

    private String textOf(String key) {
        View v = fields.get(key);
        if (v instanceof EditText) return ((EditText) v).getText().toString().trim();
        return "";
    }

    private void absorb(JSONObject info) {
        // 设备维护页填入当前设备名
        View v = fields.get("device_name");
        if (v instanceof EditText) {
            String name = info.optString("hostname", info.optString("device_name", ""));
            if (!name.isEmpty() && ((EditText) v).getText().length() == 0) {
                ((EditText) v).setText(name);
            }
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        if (client != null) client.close();
    }
}
