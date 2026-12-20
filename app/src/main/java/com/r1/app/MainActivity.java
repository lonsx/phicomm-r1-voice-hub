package com.r1.app;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 主控台：连接音箱后直接复用 8080 WebUI 界面控制，
 * 顶部仅保留轻量工具栏以便随时切换设备、进入 ADB 控制台或重新配网。
 */
public class MainActivity extends Activity {

    private String ip;
    private WebView webView;
    private ProgressBar loadingBar;
    private LinearLayout errorOverlay;
    private TextView errorMsg;
    private TextView statusTitle;
    private View statusDot;
    private boolean pageFailed = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        ip = getIntent() == null ? null : getIntent().getStringExtra("ip");
        if (ip == null || ip.isEmpty()) {
            ip = new Prefs(this).lastIp();
        }
        if (ip == null || ip.isEmpty()) {
            switchDevice();
            return;
        }
        buildUi();
        loadWebUi();
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void buildUi() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.color(this, R.color.bg));

        // 顶部紧凑工具栏（与 WebUI 同色系，方便跳转连接前原生工具）
        LinearLayout top = Ui.row(this);
        top.setBackgroundColor(Ui.color(this, R.color.bgElev));
        top.setPadding(Ui.dp(this, 12), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10));

        statusDot = new View(this);
        setDotColor(Ui.color(this, R.color.warn));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(Ui.dp(this, 8), Ui.dp(this, 8));
        dlp.rightMargin = Ui.dp(this, 8);
        top.addView(statusDot, dlp);

        statusTitle = Ui.text(this, "R1 · " + ip, 14f, Ui.color(this, R.color.tx));
        statusTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        statusTitle.setSingleLine(true);
        top.addView(statusTitle, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        top.addView(miniBtn("ADB", v -> openAdb()));
        top.addView(miniBtn("配网", v -> openNetwork()));
        top.addView(miniBtn("刷新", v -> loadWebUi()));
        top.addView(miniBtn("切设备", v -> switchDevice()));

        root.addView(top);

        loadingBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        loadingBar.setMax(100);
        loadingBar.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 3)));
        root.addView(loadingBar);

        FrameLayout body = new FrameLayout(this);
        webView = new WebView(this);
        webView.setBackgroundColor(Ui.color(this, R.color.bg));
        configureWebView(webView);
        body.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 断线 / 失败兜底覆盖层
        errorOverlay = Ui.column(this);
        errorOverlay.setBackgroundColor(Ui.color(this, R.color.bg));
        errorOverlay.setGravity(Gravity.CENTER);
        int ep = Ui.dp(this, 24);
        errorOverlay.setPadding(ep, ep, ep, ep);
        errorOverlay.setVisibility(View.GONE);

        TextView eh = Ui.text(this, "WebUI 加载失败", 18f, Ui.color(this, R.color.tx));
        eh.setTypeface(null, android.graphics.Typeface.BOLD);
        errorOverlay.addView(eh);

        errorMsg = Ui.text(this, "无法访问 http://" + ip + ":" + DeviceScanner.PORT_ECHO + "/",
                13f, Ui.color(this, R.color.tx2));
        errorMsg.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams eml = Ui.matchWrap();
        eml.topMargin = Ui.dp(this, 8);
        eml.bottomMargin = Ui.dp(this, 18);
        errorOverlay.addView(errorMsg, eml);

        Button retryBtn = Ui.button(this, "重新加载 WebUI", true);
        retryBtn.setOnClickListener(v -> loadWebUi());
        errorOverlay.addView(retryBtn, Ui.matchWrap());

        LinearLayout altRow = Ui.row(this);
        LinearLayout.LayoutParams arl = Ui.matchWrap();
        arl.topMargin = Ui.dp(this, 10);
        Button adbBtn = Ui.button(this, "ADB 控制台", false);
        adbBtn.setOnClickListener(v -> openAdb());
        Button netBtn = Ui.button(this, "配网", false);
        netBtn.setOnClickListener(v -> openNetwork());
        Button swBtn = Ui.button(this, "切换设备", false);
        swBtn.setOnClickListener(v -> switchDevice());

        LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b1.rightMargin = Ui.dp(this, 6);
        LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        b2.rightMargin = Ui.dp(this, 6);
        altRow.addView(adbBtn, b1);
        altRow.addView(netBtn, b2);
        altRow.addView(swBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        errorOverlay.addView(altRow, arl);

        body.addView(errorOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root.addView(body, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configureWebView(WebView wv) {
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        ws.setCacheMode(WebSettings.LOAD_NO_CACHE);
        ws.setUserAgentString(ws.getUserAgentString() + " R1App/1.5");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        wv.addJavascriptInterface(new HostBridge(), "R1Host");

        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (loadingBar == null) return;
                if (newProgress >= 100) {
                    loadingBar.setVisibility(View.GONE);
                } else {
                    loadingBar.setVisibility(View.VISIBLE);
                    loadingBar.setProgress(newProgress);
                }
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton("确定", (d, w) -> result.confirm())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setPositiveButton("确定", (d, w) -> result.confirm())
                        .setNegativeButton("取消", (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String def, JsPromptResult result) {
                final EditText in = new EditText(MainActivity.this);
                in.setText(def);
                new AlertDialog.Builder(MainActivity.this)
                        .setMessage(message)
                        .setView(in)
                        .setPositiveButton("确定", (d, w) -> result.confirm(in.getText().toString()))
                        .setNegativeButton("取消", (d, w) -> result.cancel())
                        .setOnCancelListener(d -> result.cancel())
                        .show();
                return true;
            }
        });

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if (url != null && url.startsWith("http://" + ip + ":" + DeviceScanner.PORT_ECHO)) {
                    return false;
                }
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                        return true;
                    } catch (Throwable ignore) { }
                }
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (!pageFailed) {
                    setDotColor(Ui.color(MainActivity.this, R.color.ok));
                    if (errorOverlay != null) errorOverlay.setVisibility(View.GONE);
                    if (webView != null) webView.setVisibility(View.VISIBLE);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && req != null && !req.isForMainFrame()) {
                    return;
                }
                String msg = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && err != null
                        ? String.valueOf(err.getDescription()) : "页面连接失败";
                showLoadError(msg);
            }

            @SuppressWarnings("deprecation")
            @Override
            public void onReceivedError(WebView view, int code, String desc, String failingUrl) {
                String cur = view != null ? view.getUrl() : null;
                if (failingUrl != null && cur != null && !failingUrl.equals(cur)) {
                    return;
                }
                showLoadError(desc + " (" + code + ")");
            }
        });
    }

    private void loadWebUi() {
        pageFailed = false;
        setDotColor(Ui.color(this, R.color.warn));
        if (errorOverlay != null) errorOverlay.setVisibility(View.GONE);
        if (webView != null) {
            webView.setVisibility(View.VISIBLE);
            webView.loadUrl("http://" + ip + ":" + DeviceScanner.PORT_ECHO + "/?client=app&embed=1");
        }
    }

    private final class HostBridge {
        @JavascriptInterface
        public void onStatus(final boolean connected, final String ver) {
            runOnUiThread(() -> {
                if (pageFailed || isFinishing() || isDestroyed()) return;
                setDotColor(Ui.color(MainActivity.this, connected ? R.color.ok : R.color.warn));
                if (statusTitle != null) {
                    String suffix = (ver != null && !ver.isEmpty()) ? (" · v" + ver) : "";
                    statusTitle.setText("R1 · " + ip + suffix);
                }
            });
        }
    }

    private void showLoadError(String detail) {
        pageFailed = true;
        setDotColor(Ui.color(this, R.color.err));
        if (errorMsg != null) {
            errorMsg.setText("地址：http://" + ip + ":" + DeviceScanner.PORT_ECHO + "/\n原因：" + detail);
        }
        if (errorOverlay != null) errorOverlay.setVisibility(View.VISIBLE);
    }

    private void setDotColor(int color) {
        if (statusDot == null) return;
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(color);
        statusDot.setBackground(g);
    }

    private Button miniBtn(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(11.5f);
        b.setAllCaps(false);
        b.setTextColor(Ui.color(this, R.color.tx));
        b.setBackground(Ui.round(this, Ui.color(this, R.color.card2), 7f));
        b.setPadding(Ui.dp(this, 9), 0, Ui.dp(this, 9), 0);
        b.setMinHeight(Ui.dp(this, 28));
        b.setMinimumHeight(Ui.dp(this, 28));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams lp = Ui.wrapWrap();
        lp.leftMargin = Ui.dp(this, 5);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    private void openAdb() {
        Intent i = new Intent(this, AdbActivity.class);
        i.putExtra("ip", ip);
        startActivity(i);
    }

    private void openNetwork() {
        new AlertDialog.Builder(this)
                .setTitle("选择配网入口")
                .setItems(new String[]{
                        "① 首次配网（设备还没进家里网络）",
                        "② 重新配网（设备已在线，只是要换 Wi-Fi）"},
                        (d, w) -> {
                    Intent i = new Intent(MainActivity.this, NetworkActivity.class);
                    i.putExtra("ip", ip);
                    i.putExtra("mode", w == 0 ? NetworkActivity.MODE_FIRST : NetworkActivity.MODE_AGAIN);
                    startActivity(i);
                }).show();
    }

    private void switchDevice() {
        Intent i = new Intent(this, ConnectActivity.class);
        i.putExtra("noAuto", true);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(i);
        finish();
    }

    @Override
    public void onBackPressed() {
        if (webView != null) {
            webView.evaluateJavascript(
                    "(function(){var q=document.querySelector('.qrMask');if(q&&q.parentNode){q.parentNode.removeChild(q);return 'ov';}var dm=document.getElementById('dlgMask');if(dm&&dm.style.display==='flex'){dm.style.display='none';return 'ov';}var mm=document.getElementById('moreMask');if(mm&&mm.style.display==='flex'){mm.style.display='none';return 'ov';}var s=document.getElementById('sub');if(s&&s.style.display==='block'){var b=document.getElementById('btnBackTop');if(b)b.click();else s.style.display='none';return 'sub';}return '';})()",
                    val -> {
                        if (isFinishing() || isDestroyed() || webView == null) return;
                        if (val != null && (val.contains("sub") || val.contains("ov"))) return;
                        if (webView.canGoBack()) {
                            webView.goBack();
                        } else {
                            switchDevice();
                        }
                    });
            return;
        }
        switchDevice();
    }

    // ---- 保留最小兼容方法，避免未删除的旧组件类编译报错 ----
    public HubClient hub() { return null; }
    public Activity act() { return this; }
    public void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
    }

    @Override
    protected void onPause() {
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.loadUrl("about:blank");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
