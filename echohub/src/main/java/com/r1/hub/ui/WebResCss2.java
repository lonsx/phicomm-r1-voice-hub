package com.r1.hub.ui;

/**
 * app.css \u7247\u6bb5 3/3\uff08\u81ea\u52a8\u751f\u6210\uff0c\u52ff\u624b\u6539\uff09\u3002
 */
public final class WebResCss2 {

    /** \u6bb5 5\uff082475 \u5b57\u7b26\uff09 */
    private static final String P0 = "  background: var(--surface-2); border: 1px solid var(--border);\n  color: var(--text); border-radius: 10px; padding: 10px 12px;\n  font-size: 13px; font-family: ui-monospace, Menlo, Consolas, monospace;\n}\n.adbBar input:focus { outline: none; border-color: var(--primary); }\n.adbBar .btn { flex: none; padding: 10px 16px; }\n\n/* ==================== PC \u5bbd\u5c4f\u81ea\u9002\u5e94\uff08>= 820px\uff09==================== \u002a/\n@media (min-width: 820px) {\n  #app {\n    max-width: none;\n    width: 100%;\n    padding-left: 84px;\n  }\n  .embedApp #app, body.embedApp #app { padding-left: 84px; }\n  .tabbar {\n    position: fixed; left: 0; top: 0; bottom: 0; width: 84px; z-index: 30;\n    -webkit-box-orient: vertical; flex-direction: column;\n    align-items: stretch; justify-content: flex-start;\n    border-top: 0; border-right: 1px solid var(--border);\n    padding: 14px 8px; gap: 6px;\n  }\n  .railLogo {\n    display: -webkit-box; display: flex; align-items: center; justify-content: center;\n    width: 44px; height: 44px; border-radius: 13px;\n    background: var(--primary); color: #fff;\n    font-weight: 800; font-size: 17px; letter-spacing: -.5px;\n    margin: 0 auto 14px;\n    box-shadow: 0 4px 12px rgba(25,118,210,.28);\n  }\n  .tab {\n    -webkit-box-flex: 0; flex: none;\n    padding: 10px 4px;\n  }\n  .tab[data-pg=\"dev\"] { margin-top: auto; }\n  .sub { left: 84px; }\n  .subbody, #pg-screen, #pg-sound, #pg-bt, #pg-dev {\n    padding-left: max(24px, calc((100% - 760px) / 2));\n    padding-right: max(24px, calc((100% - 760px) / 2));\n  }\n  #pg-music {\n    padding: 0;\n  }\n  .musicStage {\n    -webkit-box-orient: horizontal; flex-direction: row;\n    align-items: center; justify-content: center;\n    padding: 20px 40px;\n    gap: 48px;\n  }\n  .musicStage .disc-wrap {\n    -webkit-box-flex: 0; flex: 0 0 auto;\n    width: 280px; height: 280px; min-height: 280px;\n  }\n  .musicStage .disc { width: 236px; height: 236px; }\n  .musicStage .disc-cover { width: 124px; height: 124px; }\n  .musicStage .tonearm { width: 18px; height: 96px; margin-left: 94px; margin-top: -124px; }\n  .musicStage .np {\n    -webkit-box-flex: 1; flex: 1; max-width: 460px;\n    text-align: center;\n  }\n  .musicStage .np-title { font-size: 26px; }\n  .musicStage .np-sub { font-size: 14px; margin-top: 8px; }\n  .playerDock {\n    padding: 10px 28px 16px;\n    background: var(--bar-bg);\n    border-top: 1px solid var(--border);\n  }\n  .playerDock .ctrl { max-width: none; margin: 8px auto 6px; }\n  .playerDock .vol { max-width: 420px; margin: 6px auto 0; }\n}\n";

    public static final String TEXT = P0;

    private WebResCss2() { }
}

