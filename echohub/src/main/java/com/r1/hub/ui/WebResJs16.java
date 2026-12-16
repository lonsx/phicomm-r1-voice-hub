package com.r1.hub.ui;

/**
 * app.js \u7247\u6bb5 17/17\uff08\u81ea\u52a8\u751f\u6210\uff0c\u52ff\u624b\u6539\uff09\u3002
 */
public final class WebResJs16 {

    /** \u6bb5 33\uff081572 \u5b57\u7b26\uff09 */
    private static final String P0 = "    send('log.tail', { n: 100 }, function (ok, d) {\n      pre.textContent = (ok && d && d.text) ? d.text : '\uff08\u65e0\u65e5\u5fd7\uff09';\n    });\n  }\n\n  // ==================== \u521d\u59cb\u5316 ====================\n\n  function refreshAll() {\n    refreshPlay();\n    refreshVolume();\n    refreshSound();\n    refreshBt();\n    loadConfig();\n    refreshSleepBadge();\n  }\n\n  function boot() {\n    if (isEmbed && document.body) {\n      document.body.className = (document.body.className ? document.body.className + ' ' : '') + 'embedApp';\n    }\n    applyTheme(getStoredTheme());\n    buildThemeCard();\n    if ($('btnThemeToggle')) {\n      $('btnThemeToggle').onclick = function () {\n        var next = themeMode === 'dark' ? 'light' : (themeMode === 'light' ? 'auto' : 'dark');\n        applyTheme(next);\n        toast(next === 'light' ? '\u5df2\u5207\u81f3\u6d45\u8272\u6a21\u5f0f' : (next === 'auto' ? '\u5df2\u5207\u81f3\u8ddf\u968f\u7cfb\u7edf' : '\u5df2\u5207\u81f3\u6697\u8272\u6a21\u5f0f'));\n      };\n    }\n    bindTabs();\n    bindPlayer();\n    bindMoreSheet();\n    bindBars();\n    bindScreen();\n    bindSound();\n    bindBt();\n    buildEqRows();\n    buildMenu();\n\n    $('btnBackTop').onclick = closeSub;\n\n    switchTab('music');\n    connect();\n\n    // \u540c\u6b65\u6b4c\u540d\u6b4c\u8bcd\u6536\u85cf\u9ad8\u4eae\u4e0e\u7761\u7720\u5012\u8ba1\u65f6\uff0c\u6bcf 2.5 \u79d2\u515c\u5e95\u62c9\u4e00\u6b21\u8fdb\u5ea6\n    var pollTick = 0;\n    setInterval(function () {\n      pollTick++;\n      if (ws && ws.readyState === 1 && curTab === 'music') {\n        syncPlayerExtras();\n        if (pollTick % 2 === 0 || lrcMode) refreshPlay();\n        if (pollTick % 4 === 0) refreshSleepBadge();\n      }\n    }, 1000);\n  }\n\n  if (document.readyState === 'loading') {\n    document.addEventListener('DOMContentLoaded', boot);\n  } else {\n    boot();\n  }\n})();\n";

    public static final String TEXT = P0;

    private WebResJs16() { }
}

