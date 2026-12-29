package com.r1.hub.ui;

/**
 * app.js \u7247\u6bb5 19/19\uff08\u81ea\u52a8\u751f\u6210\uff0c\u52ff\u624b\u6539\uff09\u3002
 */
public final class WebResJs18 {

    /** \u6bb5 37\uff08757 \u5b57\u7b26\uff09 */
    private static final String P0 = "    document.addEventListener('visibilitychange', function () {\n      if (!document.hidden && ws && ws.readyState === 1) {\n        if (curTab === 'music') {\n          syncPlayerExtras();\n          refreshPlay();\n          refreshSleepBadge();\n        }\n        if (assistRefreshFn && $('sub') && $('sub').style.display !== 'none') {\n          assistRefreshFn();\n        }\n      }\n    });\n    window.addEventListener('focus', function () {\n      if (!document.hidden && ws && ws.readyState === 1 && assistRefreshFn\n          && $('sub') && $('sub').style.display !== 'none') {\n        assistRefreshFn();\n      }\n    });\n  }\n\n  if (document.readyState === 'loading') {\n    document.addEventListener('DOMContentLoaded', boot);\n  } else {\n    boot();\n  }\n})();\n";

    public static final String TEXT = P0;

    private WebResJs18() { }
}

