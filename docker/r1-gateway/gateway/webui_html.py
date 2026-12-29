"""R1 Docker 语音网关自包含 Web 管理后台 HTML（与音箱 8080 WebUI 风格完全统一，内置新手引导与全量下拉选择）。"""

GATEWAY_WEBUI_HTML = r"""<!DOCTYPE html>
<html lang="zh-CN" data-theme="auto">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1" />
<title>R1 Docker 语音网关控制台</title>
<script>
(function(){
  try {
    var t = localStorage.getItem('r1gw_theme') || 'auto';
    document.documentElement.setAttribute('data-theme', t);
  } catch (e) {}
})();
</script>
<style>
  :root {
    --bg: #0D1017;
    --bg-glow: #192234;
    --surface: #171B24;
    --surface-2: #12151A;
    --surface-hover: #232830;
    --bar-bg: #131720;
    --topbar-bg: rgba(16,20,28,.94);
    --border: #252C3A;
    --border-sub: #232830;
    --text: #EBF0F5;
    --text-2: #B0B8C5;
    --muted: #8794A6;
    --primary: #4C8DFF;
    --primary-soft: rgba(76,141,255,.16);
    --sw-off: #2E343D;
    --term-bg: #0B0E14;
    --term-fg: #C5D1E3;
    --shadow: 0 4px 16px rgba(0,0,0,.22);
  }
  html[data-theme="light"] {
    --bg: #F3F6FA;
    --bg-glow: #E6EFFA;
    --surface: #FFFFFF;
    --surface-2: #F7F9FC;
    --surface-hover: #EDF2F8;
    --bar-bg: #FFFFFF;
    --topbar-bg: rgba(255,255,255,.94);
    --border: #E2E8F0;
    --border-sub: #EDF2F7;
    --text: #1A2230;
    --text-2: #4A5568;
    --muted: #718096;
    --primary: #1976D2;
    --primary-soft: rgba(25,118,210,.11);
    --sw-off: #CBD5E1;
    --term-bg: #18202C;
    --term-fg: #E2E8F0;
    --shadow: 0 4px 18px rgba(15,23,42,.06);
  }
  @media (prefers-color-scheme: light) {
    html[data-theme="auto"] {
      --bg: #F3F6FA;
      --bg-glow: #E6EFFA;
      --surface: #FFFFFF;
      --surface-2: #F7F9FC;
      --surface-hover: #EDF2F8;
      --bar-bg: #FFFFFF;
      --topbar-bg: rgba(255,255,255,.94);
      --border: #E2E8F0;
      --border-sub: #EDF2F7;
      --text: #1A2230;
      --text-2: #4A5568;
      --muted: #718096;
      --primary: #1976D2;
      --primary-soft: rgba(25,118,210,.11);
      --sw-off: #CBD5E1;
      --term-bg: #18202C;
      --term-fg: #E2E8F0;
      --shadow: 0 4px 18px rgba(15,23,42,.06);
    }
  }

  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; }
  html, body {
    margin: 0; padding: 0; min-height: 100%;
    background: var(--bg);
    background-image: radial-gradient(circle at 50% 0%, var(--bg-glow) 0%, var(--bg) 65%);
    color: var(--text);
    font: 14px/1.45 -apple-system, "PingFang SC", "Noto Sans CJK SC", system-ui, sans-serif;
  }

  /* 顶栏 */
  .topbar {
    position: sticky; top: 0; z-index: 20;
    display: flex; align-items: center; gap: 8px;
    padding: 12px 16px 10px;
    background: var(--topbar-bg);
    backdrop-filter: blur(10px);
    border-bottom: 1px solid var(--border);
  }
  .topbar-inner {
    width: 100%; max-width: 860px; margin: 0 auto;
    display: flex; align-items: center; gap: 8px;
  }
  .dot {
    width: 8px; height: 8px; border-radius: 50%; flex: none;
    background: #767D87;
  }
  .dot.on { background: #34C759; box-shadow: 0 0 8px rgba(52,199,89,.75); }
  .dot.off { background: #FF453A; }
  .devname { flex: 1; font-size: 15px; font-weight: 600; letter-spacing: .2px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  .ver {
    font-size: 11px; color: var(--primary);
    background: var(--primary-soft); padding: 3px 9px; border-radius: 10px;
    white-space: nowrap;
  }
  .themeBtn {
    width: 30px; height: 30px; border-radius: 9px;
    border: 1px solid var(--border); background: var(--surface);
    color: var(--text); font-size: 14px; line-height: 1; cursor: pointer;
    display: flex; align-items: center; justify-content: center; flex: none;
  }
  .themeBtn:active { opacity: .65; }

  .wrap { max-width: 860px; margin: 0 auto; padding: 14px 14px 96px; }

  /* 顶部导航胶囊 */
  .tabs {
    display: flex; flex-wrap: wrap; gap: 6px;
    margin-bottom: 14px;
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: 14px;
    padding: 6px;
    box-shadow: var(--shadow);
  }
  .tab {
    flex: 1 1 auto; text-align: center;
    border: 0; background: transparent; color: var(--muted);
    border-radius: 10px; padding: 8px 10px;
    cursor: pointer; font-size: 13px; font-weight: 500; font-family: inherit;
    transition: background .15s, color .15s;
  }
  .tab.on { background: var(--primary-soft); color: var(--primary); font-weight: 600; }

  /* 卡片与引导块 */
  .card {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: 16px;
    padding: 15px;
    margin-bottom: 12px;
    box-shadow: var(--shadow);
  }
  .hd {
    display: flex; align-items: center; gap: 8px;
    font-size: 13.5px; font-weight: 600; color: var(--text);
    margin-bottom: 10px;
  }
  .hd .sw { margin-left: auto; }
  .srcCatTag {
    display: inline-block; font-size: 10.5px; font-weight: 600;
    color: var(--primary); background: var(--primary-soft);
    padding: 2px 7px; border-radius: 6px; flex: none;
  }
  .subhd {
    font-size: 12px; font-weight: 600; color: var(--text-2);
    margin: 14px 0 8px; padding-left: 9px;
    border-left: 3px solid var(--primary); line-height: 1.2;
  }
  .guideBox {
    background: var(--primary-soft);
    border: 1px solid rgba(76,141,255,.22);
    border-left: 3px solid var(--primary);
    border-radius: 10px;
    padding: 10px 12px;
    font-size: 12px;
    line-height: 1.68;
    color: var(--text-2);
    margin-bottom: 12px;
  }
  .guideBox b { color: var(--text); font-weight: 600; }
  .guideBox.warn {
    background: rgba(255,159,10,.10);
    border-color: rgba(255,159,10,.26);
    border-left-color: #FF9F0A;
  }
  code {
    background: var(--surface-2); border: 1px solid var(--border);
    padding: 1px 6px; border-radius: 5px; font-size: 11.5px; color: var(--primary);
  }
  .guideTbl {
    width: 100%; border-collapse: collapse; margin: 8px 0 10px;
    font-size: 12px; color: var(--text-2);
  }
  .guideTbl th, .guideTbl td {
    border: 1px solid var(--border); padding: 7px 9px; text-align: left; vertical-align: top;
  }
  .guideTbl th { background: var(--surface-2); color: var(--text); font-weight: 600; }

  /* 键值行 + 左右滑动圆形开关（与音箱 WebUI 完全同款） */
  .kv {
    display: flex; align-items: center; gap: 10px;
    padding: 10px 0; border-top: 1px solid var(--border-sub);
    font-size: 13.5px; color: var(--text);
  }
  .kv:first-of-type { border-top: 0; }
  .kv > span:first-child { flex: 1; min-width: 0; }
  .sw { position: relative; width: 46px; height: 27px; flex: none; display: block; cursor: pointer; }
  .sw input { position: absolute; opacity: 0; width: 100%; height: 100%; margin: 0; z-index: 2; cursor: pointer; }
  .sw i {
    position: absolute; left: 0; top: 0; right: 0; bottom: 0;
    background: var(--sw-off); border-radius: 14px; transition: background .18s;
  }
  .sw i:after {
    content: ""; position: absolute; left: 3px; top: 3px;
    width: 21px; height: 21px; border-radius: 50%;
    background: #FFFFFF; box-shadow: 0 1px 3px rgba(0,0,0,.28);
    transition: transform .18s;
  }
  .sw input:checked + i { background: #34C759; }
  .sw input:checked + i:after { transform: translateX(19px); }
  .sw input:disabled + i { opacity: .4; }

  /* 表单控件 */
  .field { margin-bottom: 11px; }
  .field label { display: block; font-size: 12px; color: var(--muted); margin-bottom: 5px; }
  .field input[type=text], .field input[type=password],
  .field input[type=number], .field select, .field textarea {
    width: 100%; background: var(--surface-2); border: 1px solid var(--border);
    color: var(--text); border-radius: 10px; padding: 10px 12px;
    font-size: 13.5px; font-family: inherit;
    -webkit-appearance: none; appearance: none;
  }
  .field textarea { min-height: 62px; resize: vertical; line-height: 1.45; }
  .field select {
    background-image: url("data:image/svg+xml;charset=utf8,%3Csvg xmlns='http://www.w3.org/2000/svg' width='10' height='6'%3E%3Cpath d='M0 0l5 6 5-6z' fill='%238794A6'/%3E%3C/svg%3E");
    background-repeat: no-repeat; background-position: right 14px center; padding-right: 34px;
  }
  .field input:focus, .field select:focus, .field textarea:focus { outline: none; border-color: var(--primary); }
  .field2 { display: flex; flex-wrap: wrap; gap: 10px; }
  .field2 > .field { flex: 1 1 240px; min-width: 0; }
  .customInp { display: none; margin-top: 6px; }
  .customInp.show { display: block; }

  /* 快捷芯片 */
  .presetRow { display: flex; flex-wrap: wrap; gap: 6px; margin: 4px 0 10px; }
  .chip {
    background: var(--surface-2); border: 1px solid var(--border); color: var(--text-2);
    border-radius: 16px; padding: 5px 11px; font-size: 11.5px;
    cursor: pointer; font-family: inherit;
  }
  .chip:hover { border-color: var(--primary); color: var(--primary); }

  /* 优先级排序行（对齐音箱 .chainRow） */
  .chainList { display: flex; flex-direction: column; gap: 6px; margin: 8px 0 10px; }
  .chainRow {
    display: flex; align-items: center; gap: 8px;
    padding: 9px 11px; border-radius: 10px;
    background: var(--surface-2); border: 1px solid var(--border);
  }
  .chainRow.off { opacity: .55; }
  .chainRow .chainLabel { flex: 1; min-width: 0; font-size: 13px; color: var(--text); }
  .chainBadge {
    font-size: 11px; padding: 2px 8px; border-radius: 999px;
    background: var(--primary-soft); color: var(--primary); flex: none;
  }
  .chainRow.off .chainBadge { background: transparent; color: var(--muted); border: 1px solid var(--border); }

  /* 按钮与提示 */
  .row { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; margin-top: 6px; }
  .btn {
    background: var(--primary); color: #fff; border: 0; border-radius: 10px;
    padding: 10px 14px; font-size: 13.5px; font-weight: 500; cursor: pointer; font-family: inherit;
  }
  .btn:active { opacity: .82; }
  .btn.ghost { background: var(--surface-hover); color: var(--text-2); border: 1px solid var(--border); }
  .btn.soft { background: var(--primary-soft); color: var(--primary); }
  .btn.mini { padding: 5px 10px; font-size: 12px; border-radius: 8px; }
  .btn:disabled { opacity: .4; cursor: not-allowed; }
  .hint { font-size: 12px; color: var(--muted); margin-top: 6px; line-height: 1.55; }
  .hint.eff {
    margin-top: 8px; padding: 7px 10px; border-radius: 8px;
    background: var(--primary-soft); color: var(--primary); font-size: 12px;
  }
  .hint.ok { color: #34C759; }
  .hint.err { color: #FF453A; }
  .pill {
    display: inline-block; font-size: 11px; padding: 2px 9px; border-radius: 999px;
    background: var(--surface-2); color: var(--muted); border: 1px solid var(--border);
  }
  .pill.ok { background: rgba(52,199,89,.15); color: #34C759; border-color: rgba(52,199,89,.35); }
  .pill.warn { background: rgba(255,159,10,.15); color: #FF9F0A; border-color: rgba(255,159,10,.35); }
  .modalBg {
    position: fixed; inset: 0; background: rgba(15,23,42,.58);
    display: none; align-items: center; justify-content: center;
    z-index: 999; padding: 16px;
  }
  .modalBg.show { display: flex; }
  .modalBox {
    width: 100%; max-width: 560px; max-height: 90vh; overflow-y: auto;
    background: var(--surface); border: 1px solid var(--border);
    border-radius: 16px; padding: 18px 20px;
    box-shadow: 0 20px 60px rgba(0,0,0,.35);
  }
  .modalHd {
    display: flex; align-items: center; gap: 8px;
    font-size: 15px; font-weight: 600; margin-bottom: 10px;
  }
  .stepBox {
    margin-top: 10px; padding: 12px 14px; border-radius: 12px;
    background: var(--surface-2); border: 1px solid var(--border);
    font-size: 12.5px; line-height: 1.6;
  }
  .stepTitle {
    display: flex; align-items: center; gap: 8px;
    font-size: 13px; font-weight: 600; color: var(--text); margin-bottom: 6px;
  }
  .stepNum {
    display: inline-flex; align-items: center; justify-content: center;
    width: 20px; height: 20px; border-radius: 999px;
    background: var(--primary-soft); color: var(--primary);
    font-size: 11px; font-weight: 700; flex: none;
  }
  .stepTag {
    font-size: 11px; padding: 1px 7px; border-radius: 999px;
    background: var(--surface-hover); color: var(--muted); border: 1px solid var(--border);
    font-weight: 400; margin-left: auto;
  }
  .modalTabs {
    display: flex; gap: 6px; margin: 10px 0 12px; padding: 4px;
    border-radius: 10px; background: var(--surface-2); border: 1px solid var(--border);
  }
  .modalTab {
    flex: 1; border: 0; background: transparent; color: var(--muted);
    font-size: 12.5px; font-weight: 600; padding: 7px 10px; border-radius: 7px;
    cursor: pointer; transition: background .15s, color .15s;
  }
  .modalTab.active {
    background: var(--surface); color: var(--text);
    box-shadow: 0 1px 3px rgba(0,0,0,.18);
  }
  .qrPanel {
    display: flex; flex-direction: column; align-items: center; text-align: center;
    padding: 16px 14px; border-radius: 12px; background: var(--surface-2); border: 1px solid var(--border);
  }
  .qrFrame {
    width: 216px; height: 216px; padding: 8px; border-radius: 12px;
    background: #fff; border: 1px solid rgba(0,0,0,.08);
    display: flex; align-items: center; justify-content: center;
    color: #555; font-size: 12px; margin: 10px 0;
  }
  .qrFrame img { width: 200px; height: 200px; display: block; image-rendering: pixelated; }
  details.adv {
    margin-top: 10px; border-top: 1px solid var(--border-sub); padding-top: 8px;
  }
  details.adv summary {
    cursor: pointer; font-size: 12px; color: var(--muted); user-select: none;
  }

  .pane { display: none; }
  .pane.on { display: block; }

  /* 底部悬浮保存栏 + Toast */
  .savebar {
    position: fixed; left: 0; right: 0; bottom: 0; z-index: 30;
    background: var(--topbar-bg); backdrop-filter: blur(10px);
    border-top: 1px solid var(--border); padding: 10px 14px;
  }
  .savebar-inner {
    max-width: 860px; margin: 0 auto;
    display: flex; align-items: center; justify-content: space-between; gap: 10px;
  }
  .toast {
    position: fixed; left: 50%; bottom: 72px; transform: translateX(-50%);
    background: rgba(23,27,36,.95); color: #fff; border: 1px solid var(--border);
    padding: 9px 16px; border-radius: 10px; font-size: 13px; z-index: 50;
    box-shadow: 0 8px 24px rgba(0,0,0,.35); display: none;
  }
  pre {
    background: var(--term-bg); color: var(--term-fg);
    border: 1px solid var(--border); border-radius: 10px;
    padding: 11px 12px; font-size: 12px; overflow-x: auto;
    white-space: pre-wrap; word-break: break-word; margin: 10px 0 0;
  }
</style>
</head>
<body>
  <div class="topbar">
    <div class="topbar-inner">
      <span class="dot" id="statusDot"></span>
      <span class="devname">R1 Docker 语音网关</span>
      <span class="ver" id="statusBadge">检测中…</span>
      <button class="themeBtn" id="btnTheme" title="切换深色/浅色主题">🌓</button>
    </div>
  </div>

  <div class="wrap">
    <div class="tabs" id="tabs">
      <button class="tab on" data-tab="asr">1. 语音识别 ASR</button>
      <button class="tab" data-tab="tts">2. 语音合成 TTS</button>
      <button class="tab" data-tab="ai">3. NLU 与大模型</button>
      <button class="tab" data-tab="play">4. NLU 演练</button>
      <button class="tab" data-tab="guide">5. 接入说明</button>
    </div>

    <!-- 1. ASR -->
    <div class="pane on" id="pane-asr">
      <div class="card">
        <div class="hd"><span class="srcCatTag">ASR</span> 识别调度策略与优先级排序</div>
        <div class="guideBox">
          <b>新手推荐配置：</b>建议同时填写「豆包 ASR」与「硅基流动（免费 SenseVoiceSmall）」，调度策略保持 <b>多路并发竞速</b>。<br>
          · <b>多路并发竞速（race）</b>：同时向下方所有已启用且有凭据的引擎发送语音，谁最快返回有效中文结果就立刻采用谁。<br>
          · <b>按顺序主备故障转移（priority）</b>：严格从上往下尝试，第 1 个失败或超时后才切换到第 2 个，适合严格控制付费配额。
        </div>
        <div class="field2">
          <div class="field">
            <label>ASR 调度策略</label>
            <select id="asr_mode">
              <option value="race">多路并发竞速（推荐 · 先出有效结果胜）</option>
              <option value="priority">按顺序主备故障转移（仅主挂时切备）</option>
            </select>
          </div>
          <div class="field">
            <label>单路 ASR 超时时间</label>
            <select id="asr_timeout_s_sel" onchange="onComboSel('asr_timeout_s', this)">
              <option value="3">3 秒（局域网/极速抢答）</option>
              <option value="4">4 秒（较快响应）</option>
              <option value="5">5 秒（推荐默认）</option>
              <option value="8">8 秒（弱网宽容）</option>
              <option value="10">10 秒（长句识别）</option>
              <option value="15">15 秒（极限兜底）</option>
              <option value="__custom__">自定义秒数…</option>
            </select>
            <input type="text" id="asr_timeout_s" class="customInp" placeholder="输入 2~30 之间的秒数，例如 6.5" />
          </div>
        </div>
        <div class="kv">
          <span>过滤纯外文/无汉字噪声（命中视为无语音，防环境杂音误唤醒）</span>
          <label class="sw"><input type="checkbox" id="asr_require_cjk" /><i></i></label>
        </div>
        <div class="subhd">ASR 识别引擎启用与优先级（右侧开关启用 · ↑/↓ 调整顺序）</div>
        <div id="asrChainBox" class="chainList"></div>
      </div>

      <div class="card">
        <div class="hd"><span class="srcCatTag">引擎 1</span> 豆包 ASR（火山引擎 · 识别极准）<span class="pill ok" style="margin-left:auto;">支持流式输入</span></div>
        <div class="guideBox">
          <b>火山引擎豆包凭证获取步骤（新应用含免费体验额度）：</b><br>
          1. 登录控制台 <code>console.volcengine.com/speech/app</code> 创建应用；<br>
          2. 开通「<b>流式语音识别大模型</b>」（与下方「语音合成大模型 Seed-TTS」共用同一应用）；<br>
          3. 复制 <b>App ID</b> 和 <b>Access Token</b> 填入下方（若使用统一 <code>API Key</code>，App ID 可留空）；逗号或换行可填多组作主备。<br>
          · <b>流式说明：</b>SAUC 1.0/2.0 走 WSS 6400B 分片流水发送（<code>auc_turbo</code> 极速录音版为非流式 REST）。
        </div>
        <div class="kv">
          <span>启用流式分片发送（开启=WSS 6400B 分片流水推送；关闭=单帧整包发送）</span>
          <label class="sw"><input type="checkbox" id="doubao_asr_stream" checked /><i></i></label>
        </div>
        <div class="field2">
          <div class="field">
            <label>豆包 APP ID（支持逗号多组；纯 API Key 模式可留空）</label>
            <input type="text" id="doubao_app_id" placeholder="例 1234567890" />
          </div>
          <div class="field">
            <label>豆包 ASR Resource-Id（接口版本）</label>
            <select id="doubao_asr_resource_sel" onchange="onComboSel('doubao_asr_resource', this)">
              <option value="volc.seedasr.sauc.duration">2.0 小时版 SAUC（volc.seedasr.sauc.duration · 推荐）</option>
              <option value="volc.bigasr.sauc.duration">1.0 小时版 SAUC（volc.bigasr.sauc.duration · 兼容）</option>
              <option value="volc.bigasr.auc_turbo">极速录音 REST 版（volc.bigasr.auc_turbo）</option>
              <option value="__custom__">自定义 Resource-Id…</option>
            </select>
            <input type="text" id="doubao_asr_resource" class="customInp" placeholder="输入自定义 Resource-Id" />
          </div>
        </div>
        <div class="field">
          <label>豆包 Access Token / API Key（支持逗号或换行填多个作主备）</label>
          <textarea id="doubao_token" rows="2" placeholder="填入 Access Token 或 API Key"></textarea>
        </div>
        <div class="row">
          <button class="btn ghost mini" onclick="testAsr('doubao', this)">测试豆包 ASR 连通</button>
          <span class="hint" id="out-asr-doubao" style="margin:0;"></span>
        </div>
      </div>

      <div class="card">
        <div class="hd"><span class="srcCatTag">引擎 2</span> 硅基流动 ASR（SenseVoiceSmall 免费推荐）<span class="pill" style="margin-left:auto;">非流式 · 整段上传</span></div>
        <div class="guideBox">
          <b>硅基流动 Key 获取步骤（零门槛免费兜底）：</b><br>
          1. 打开官网 <code>cloud.siliconflow.cn</code> 注册登录 → 左侧进入「API 密钥」→ 新建 <code>sk-</code> 密钥；<br>
          2. <code>SenseVoiceSmall</code> 模型目前免费且响应快；可用逗号或换行填多个 <code>sk-</code> 密钥作主备轮转。
        </div>
        <div class="field">
          <label>硅基流动 API Base URL</label>
          <select id="sf_base_url_sel" onchange="onComboSel('sf_base_url', this)">
            <option value="https://api.siliconflow.cn">硅基流动官方主站（https://api.siliconflow.cn · 推荐）</option>
            <option value="https://api.siliconflow.cn/v1">硅基流动 /v1 兼容地址（https://api.siliconflow.cn/v1）</option>
            <option value="__custom__">自定义第三方 OpenAI 兼容转写地址…</option>
          </select>
          <input type="text" id="sf_base_url" class="customInp" placeholder="输入兼容转写接口 Base URL，例如 http://192.168.1.50:8000/v1" />
        </div>
        <div class="field2">
          <div class="field">
            <label>主用识别模型</label>
            <select id="sf_asr_model_p" onchange="onPairSel('sf_asr_model')">
              <option value="FunAudioLLM/SenseVoiceSmall">SenseVoiceSmall（中英混合 · 免费推荐）</option>
              <option value="TeleAI/TeleSpeechASR">TeleSpeechASR（中文与方言优化）</option>
              <option value="openai/whisper-large-v3">Whisper Large v3（多语种通用）</option>
              <option value="__custom__">自定义模型 / 多模型逗号列表…</option>
            </select>
          </div>
          <div class="field" id="sf_asr_model_b_wrap">
            <label>备用识别模型（主模型报错自动切换）</label>
            <select id="sf_asr_model_b" onchange="onPairSel('sf_asr_model')">
              <option value="">不使用备用模型</option>
              <option value="TeleAI/TeleSpeechASR">TeleSpeechASR（中文与方言优化）</option>
              <option value="FunAudioLLM/SenseVoiceSmall">SenseVoiceSmall（免费推荐）</option>
              <option value="openai/whisper-large-v3">Whisper Large v3</option>
            </select>
          </div>
        </div>
        <input type="text" id="sf_asr_model" class="customInp" style="margin-bottom:10px;" placeholder="例如：FunAudioLLM/SenseVoiceSmall,TeleAI/TeleSpeechASR" />
        <div class="field">
          <label>硅基流动 API Key（支持逗号或换行填多个作主备）</label>
          <textarea id="sf_api_key" rows="2" placeholder="sk-..."></textarea>
        </div>
        <div class="row">
          <button class="btn ghost mini" onclick="testAsr('sf', this)">测试硅基流动 ASR</button>
          <span class="hint" id="out-asr-sf" style="margin:0;"></span>
        </div>
      </div>

      <div class="card">
        <div class="hd"><span class="srcCatTag">引擎 3</span> 科大讯飞 ASR（IAT 听写）<span class="pill ok" style="margin-left:auto;">支持流式输入</span></div>
        <div class="guideBox">
          <b>讯飞三件套获取步骤（与下方讯飞 TTS 共用同一套密钥）：</b><br>
          1. 打开 <code>console.xfyun.cn</code> 创建应用，按需开通「<b>语音听写（流式版）</b>」和「<b>在线语音合成（流式版）</b>」；<br>
          2. 在应用概览右侧复制 <b>APPID</b>、<b>APIKey</b>、<b>APISecret</b>；多组账号可用逗号/换行按相同顺序填入作主备。
        </div>
        <div class="kv">
          <span>启用流式分片发送（开启=WSS 1280B 分片流水推送；关闭=单帧整包发送）</span>
          <label class="sw"><input type="checkbox" id="xf_asr_stream" checked /><i></i></label>
        </div>
        <div class="field2">
          <div class="field"><label>APPID（支持逗号多组）</label><input type="text" id="xf_app_id" placeholder="例 5a1b2c3d" /></div>
          <div class="field"><label>APIKey（支持逗号多组）</label><input type="text" id="xf_api_key" placeholder="与 APPID 一一对应" /></div>
        </div>
        <div class="field2">
          <div class="field"><label>APISecret（支持逗号多组）</label><input type="text" id="xf_api_secret" placeholder="与 APPID 一一对应" /></div>
          <div class="field">
            <label>分片发送节拍（影响识别速度与限流）</label>
            <select id="xf_iat_pace_s_sel" onchange="onComboSel('xf_iat_pace_s', this)">
              <option value="0">0 ms（极速连续发送 · 内网优先）</option>
              <option value="0.005">5 ms（推荐默认 · 兼顾速度与稳定）</option>
              <option value="0.01">10 ms（稳健节流）</option>
              <option value="0.02">20 ms（弱网/防 QPS 限流）</option>
              <option value="0.04">40 ms（官网文档原速）</option>
              <option value="__custom__">自定义秒数（0~0.04）…</option>
            </select>
            <input type="text" id="xf_iat_pace_s" class="customInp" placeholder="输入 0~0.04，例如 0.005" />
          </div>
        </div>
        <div class="row">
          <button class="btn ghost mini" onclick="testAsr('xf', this)">测试讯飞 ASR 连通</button>
          <span class="hint" id="out-asr-xf" style="margin:0;"></span>
        </div>
      </div>

      <div class="card">
        <div class="hd">
          <span class="srcCatTag">引擎 4 · 免费</span> 豆包输入法 ASR（复刻 doubao-asr-free · 免配置）
          <span class="pill ok" style="margin-left:auto;">流式分帧 · 免配置</span>
          <span class="pill ok" id="imeStatusBadge" style="margin-left:6px;">可用</span>
        </div>
        <div class="guideBox">
          <b>零门槛免密钥方案（已升级豆包输入法 1.5.10 协议）：</b>复刻自 <code>RayMorTwinkle/doubao-asr-free</code>（<code>frontierx-audio-ime.doubao.com</code> + 内置 SDK Key + <code>sdk-version=2</code> / <code>x-tt-e-k</code>）。<br>
          · 无需申请账号或填写 Key，启用上方 ASR 链中的「豆包输入法」开关并保存后，首次调用将自动向字节注册虚拟设备并缓存至 <code>/data/doubao_ime_creds.json</code>；<br>
          · 遇到 <code>50700000</code> / 断连 / 超时自动按 <code>200/500/1000ms</code> 重试，遇到 <code>40200011</code> / <code>40000000</code> 立即抛出避免加剧限流。
        </div>
        <div class="kv">
          <span>识别结果自动添加标点符号</span>
          <label class="sw"><input type="checkbox" id="doubao_ime_enable_punc" checked /><i></i></label>
        </div>
        <div class="field2">
          <div class="field">
            <label>模拟宿主应用（影响识别策略）</label>
            <select id="doubao_ime_app_name_sel" onchange="onComboSel('doubao_ime_app_name', this)">
              <option value="com.android.chrome">Chrome 浏览器（com.android.chrome · 通用推荐）</option>
              <option value="com.bytedance.android.doubaoime">豆包输入法原生（com.bytedance.android.doubaoime）</option>
              <option value="com.tencent.mm">微信聊天场景（com.tencent.mm）</option>
              <option value="__custom__">自定义包名…</option>
            </select>
            <input type="text" id="doubao_ime_app_name" class="customInp" placeholder="如 com.android.chrome" />
          </div>
          <div class="field">
            <label>发送节拍模式</label>
            <select id="doubao_ime_realtime">
              <option value="false">极速突发发送（推荐 · 识别更快）</option>
              <option value="true">实时节拍发送（每帧 20ms · 更稳健）</option>
            </select>
          </div>
        </div>
        <div class="hint" id="imeStatusLine" style="margin-top:0;margin-bottom:6px;">设备凭据状态检测中…</div>
        <div class="row">
          <button class="btn ghost mini" onclick="testAsr('doubao_ime', this)">测试豆包输入法 ASR</button>
          <button class="btn ghost mini" onclick="resetImeCreds(this)">重新注册虚拟设备</button>
          <span class="hint" id="out-asr-doubao_ime" style="margin:0;"></span>
        </div>
      </div>

      <div class="card">
        <div class="hd">
          <span class="srcCatTag">引擎 5 · 账号</span> 豆包网页账号 ASR（复刻 doubao-say · 浏览器登录）
          <span class="pill ok" style="margin-left:auto;">支持流式输入</span>
          <span class="pill" id="webStatusBadge" style="margin-left:6px;">未登录</span>
        </div>
        <div class="guideBox">
          <b>使用个人豆包网页账号免费识别：</b>复刻自 <code>quanru/doubao-say</code>（<code>ws-samantha.doubao.com</code> 裸 PCM 流式识别）。<br>
          · <b>首选 · 扫码登录</b>：复用豆包桌面端 Passport 协议（<code>omc-doubaowork-oauth</code>），打开手机豆包 App 直接扫码，自动保存至 <code>/data/doubao_web_session.json</code>；<br>
          · <b>备选 · 扩展同步</b>：安装一次网关内置扩展，打开豆包网页自动回填 Cookie；<b>兜底 · 手动导入</b>：粘贴 Cookie/JSON（ASR/TTS 共用）。
        </div>
        <div class="kv">
          <span>启用流式分块发送（开启=WSS 按块流水推送；关闭=单包整段发送）</span>
          <label class="sw"><input type="checkbox" id="doubao_web_asr_stream" checked /><i></i></label>
        </div>
        <div class="hint" id="webStatusLine" style="margin-top:0;margin-bottom:6px;">正在查询登录状态…</div>
        <div class="row">
          <button class="btn mini" onclick="openDoubaoLoginGuide('qr')">扫码登录豆包</button>
          <button class="btn ghost mini" onclick="openDoubaoLoginGuide('ext')">扩展同步（备选）</button>
          <button class="btn ghost mini" onclick="testAsr('doubao_web', this)">测试网页账号 ASR</button>
          <button class="btn ghost mini" id="btnWebLogout" onclick="logoutWeb()" style="display:none;">退出登录</button>
          <span class="hint" id="out-asr-doubao_web" style="margin:0;"></span>
        </div>
        <details class="adv" id="webImportDetails">
          <summary>兜底方式：手动导入豆包 Cookie / asr_params.json</summary>
          <div class="field" style="margin-top:8px;">
            <label>粘贴浏览器 Cookie 头字符串，或 doubao-say 导出的 JSON</label>
            <textarea id="webCookieInput" rows="2" placeholder='sessionid=...; ttwid=...  或 {"cookies":{...},"device_id":"...","web_id":"..."}'></textarea>
          </div>
          <div class="row">
            <button class="btn ghost mini" onclick="importWebCookie(this)">导入登录态</button>
            <span class="hint" id="out-web-import" style="margin:0;"></span>
          </div>
        </details>
      </div>

      <div class="card">
        <div class="hd"><span class="srcCatTag">引擎 6</span> 本地 CPU 小模型 ASR（r1-speech Docker）<span class="pill warn" style="margin-left:auto;">非流式 · 整段上传</span></div>
        <div class="guideBox">
          <b>对接同局域网/本机 <code>docker/r1-speech</code> 容器（默认端口 <code>8099</code>）：</b><br>
          · <code>paraformer</code>（~200MB，RTF ~0.02，纯中文无标点极速）与 <code>qwen3</code>（~1.6GB，RTF ~0.45，带标点/方言）当前<b>均不支持实时流式输入</b>，由网关缓存音频后调用 <code>POST /asr</code>。<br>
          · 下方服务地址与超时同时供「2. 语音合成 TTS → 本地 CPU 小模型 TTS」共用；点击「探测本地服务与流式能力」可实时检测各引擎是否加载及 TTS 流式支持情况。
        </div>
        <div class="field2">
          <div class="field">
            <label>本地语音服务地址（r1-speech URL）</label>
            <input type="text" id="local_speech_url" placeholder="如 http://192.168.1.11:8099（留空=禁用本地模型）" />
          </div>
          <div class="field">
            <label>本地 ASR 引擎选择</label>
            <select id="local_asr_engine">
              <option value="auto">auto · 跟随 r1-speech 主配置</option>
              <option value="paraformer">paraformer · 中文极速 int8（非流式）</option>
              <option value="qwen3">qwen3 · Qwen3-ASR 0.6B（非流式 · 带标点/方言）</option>
              <option value="quality">quality · 跟随 r1-speech 高质量档</option>
            </select>
          </div>
        </div>
        <div class="field">
          <label>本地模型调用超时时间（秒 · qwen3/moss 建议 ≥12s）</label>
          <select id="local_timeout_s_sel" onchange="onComboSel('local_timeout_s', this)">
            <option value="8">8 秒（仅极速 paraformer/suxin）</option>
            <option value="12">12 秒（推荐默认）</option>
            <option value="20">20 秒（兼顾 qwen3 / moss 长句）</option>
            <option value="30">30 秒（CPU 低配兜底）</option>
            <option value="60">60 秒（moss 长文本约 20s 音频）</option>
            <option value="120">120 秒（moss 长文本约 40s 音频）</option>
            <option value="__custom__">自定义秒数…</option>
          </select>
          <input type="text" id="local_timeout_s" class="customInp" placeholder="输入 2~180 之间的秒数" />
        </div>
        <div class="row">
          <button class="btn mini" onclick="probeLocalSpeech(this)">探测本地服务与流式能力</button>
          <button class="btn ghost mini" onclick="testAsr('local', this)">测试本地 ASR</button>
          <span class="hint" id="out-asr-local" style="margin:0;"></span>
        </div>
        <div class="hint" id="localProbeBox" style="margin-top:8px;white-space:pre-line;">尚未探测本地模型服务（填入地址后点击上方探测按钮）。</div>
      </div>
    </div>

    <!-- 2. TTS -->
    <div class="pane" id="pane-tts">
      <div class="card">
        <div class="hd"><span class="srcCatTag">TTS</span> 合成优先级与全局超时设置</div>
        <div class="guideBox">
          <b>主备容灾机制：</b>音箱播报时严格按下方顺序合成，第 1 个失败/超时立即自动切换第 2 个，确保音箱永远“说得出话”。<br>
          · <b>零门槛省心方案</b>：可直接把「微软 Edge-TTS」调到第一位（完全免费免密钥）；有豆包额度时推荐「豆包首位 + Edge 备选」。<br>
          · 容器内置 <b>300 句音频缓存</b>，常见提示语（如“已暂停”、“音量已调到50”）二次播报毫秒直出。
        </div>
        <div class="field">
          <label>单次 TTS 合成超时时间</label>
          <select id="tts_timeout_s_sel" onchange="onComboSel('tts_timeout_s', this)">
            <option value="5">5 秒（快速切换备选）</option>
            <option value="8">8 秒（推荐默认）</option>
            <option value="10">10 秒（稳健）</option>
            <option value="12">12 秒（长段落回答）</option>
            <option value="15">15 秒（慢网兜底）</option>
            <option value="20">20 秒（极限长文本）</option>
            <option value="__custom__">自定义秒数…</option>
          </select>
          <input type="text" id="tts_timeout_s" class="customInp" placeholder="输入 2~30 之间的秒数" />
        </div>
        <div class="subhd">TTS 合成引擎启用与优先级（右侧开关启用 · ↑/↓ 调整顺序）</div>
        <div id="ttsChainBox" class="chainList"></div>
      </div>

      <div class="card">
        <div class="hd"><span class="srcCatTag">音色 1</span> 豆包大模型 TTS（高拟真情感音色）<span class="pill ok" style="margin-left:auto;">支持流式输出</span></div>
        <div class="guideBox">
          · 若与豆包 ASR 使用同一应用，<b>App ID 与 Token 留空即可自动继承</b>，不用重复填写。<br>
          · 音色名含 <code>_uranus_</code> 属 <b>2.0 版</b>，配 <code>seed-tts-2.0</code>；含 <code>_moon_</code>/<code>_mars_</code> 属 <b>1.0 版</b>，配 <code>seed-tts-1.0</code>（或选自动推断）。<br>
          · <b>流水线说明：</b>开启下方流式开关后，网关 <code>/tts_request</code>+<code>/tts_stream</code> 与 <code>/nlu_stream</code> 将逐行解码上游 NDJSON 分块实时推送 MP3。
        </div>
        <div class="kv">
          <span>启用流式输出（边收上游 NDJSON 分块边吐音频流；关闭=整句合成完再返回）</span>
          <label class="sw"><input type="checkbox" id="doubao_tts_stream" checked /><i></i></label>
        </div>
        <div class="field2">
          <div class="field"><label>豆包 TTS APP ID（留空继承 ASR）</label><input type="text" id="doubao_tts_app_id" placeholder="留空自动复用 ASR App ID" /></div>
          <div class="field"><label>豆包 TTS Token（留空继承 ASR）</label><input type="text" id="doubao_tts_token" placeholder="留空自动复用 ASR Token" /></div>
        </div>
        <div class="field">
          <label>豆包 TTS Resource-Id（服务版本）</label>
          <select id="doubao_tts_resource_sel" onchange="onComboSel('doubao_tts_resource', this)">
            <option value="seed-tts-2.0">Seed-TTS 2.0（seed-tts-2.0 · uranus 2.0 音色推荐）</option>
            <option value="seed-tts-1.0">Seed-TTS 1.0（seed-tts-1.0 · moon/mars 1.0 音色兼容）</option>
            <option value="">自动推断（按所选音色后缀自动匹配 2.0 / 1.0）</option>
            <option value="__custom__">自定义 Resource-Id…</option>
          </select>
          <input type="text" id="doubao_tts_resource" class="customInp" placeholder="输入自定义 Resource-Id" />
        </div>
        <div class="field2">
          <div class="field">
            <label>主用豆包音色（首选）</label>
            <select id="doubao_voice_p" onchange="onPairSel('doubao_voice')">
              <option value="zh_female_vv_uranus_bigtts">Vivi · 多语甜美（2.0 默认推荐）</option>
              <option value="zh_female_xiaohe_uranus_bigtts">小禾 · 温柔清晰（2.0）</option>
              <option value="zh_male_m191_uranus_bigtts">云舟 · 温暖磁性男声（2.0）</option>
              <option value="zh_male_taocheng_uranus_bigtts">小天/陶成 · 阳光沉稳男声（2.0）</option>
              <option value="zh_female_tianmeixiaoyuan_moon_bigtts">甜美小源（1.0）</option>
              <option value="zh_female_shuangkuaisisi_moon_bigtts">爽快思思（1.0）</option>
              <option value="zh_female_wanwanxiaohe_moon_bigtts">湾湾小何（1.0）</option>
              <option value="zh_male_yangguangqingnian_moon_bigtts">阳光青年（1.0）</option>
              <option value="zh_female_cancan_mars_bigtts">灿灿 · 通用活力女声（1.0）</option>
              <option value="__custom__">自定义 / 声音复刻 ID（S_xxx 等）…</option>
            </select>
          </div>
          <div class="field" id="doubao_voice_b_wrap">
            <label>备用豆包音色（可选 · 故障切换）</label>
            <select id="doubao_voice_b" onchange="onPairSel('doubao_voice')">
              <option value="">不使用备用音色</option>
              <option value="zh_female_xiaohe_uranus_bigtts">小禾 · 温柔清晰（2.0）</option>
              <option value="zh_female_vv_uranus_bigtts">Vivi · 多语甜美（2.0）</option>
              <option value="zh_male_m191_uranus_bigtts">云舟 · 温暖男声（2.0）</option>
              <option value="zh_male_taocheng_uranus_bigtts">小天 · 阳光男声（2.0）</option>
              <option value="zh_female_cancan_mars_bigtts">灿灿 · 通用女声（1.0）</option>
            </select>
          </div>
        </div>
        <input type="text" id="doubao_voice" class="customInp" style="margin-bottom:10px;" placeholder="例如 S_custom_xxx 或逗号分隔多个音色 ID" />
        <div class="row">
          <button class="btn ghost mini" onclick="previewTts('doubao', this)">试听豆包 TTS</button>
          <span class="hint" id="out-tts-doubao" style="margin:0;"></span>
        </div>
      </div>

      <div class="card">
        <div class="hd"><span class="srcCatTag">音色 2</span> 微软 Edge-TTS（免费免密钥 · 14 款中文音色）<span class="pill ok" style="margin-left:auto;">支持流式输出</span></div>
        <div class="guideBox">
          完全免费、无需申请任何 Key，适合作为长期主力或兜底备选。已按 <code>TalkifyTTS</code> 参考并经容器 <code>edge-tts</code> 实测筛选全部 <b>14 款中文可用音色</b>（含普通话/童声/方言/粤语/台湾）。<br>
          · 注：<code>TalkifyTTS</code> 中部分音色（如 <code>Xiaochen/Xiaohan/Yunfan/Yunze</code> 等）属付费 Azure Speech 专属，免费 Edge 接口不支持，未混入下拉。
        </div>
        <div class="kv">
          <span>启用流式输出（边合成边吐 MP3 音频流；关闭=整句合成完再返回）</span>
          <label class="sw"><input type="checkbox" id="edge_tts_stream" checked /><i></i></label>
        </div>
        <div class="field2">
          <div class="field">
            <label>主用 Edge 音色（首选）</label>
            <select id="edge_voice_p" onchange="onPairSel('edge_voice')">
              <optgroup label="中文 · 普通话（6 款）">
                <option value="zh-CN-XiaoxiaoNeural">晓晓 · 女声（温暖自然 · 默认推荐）</option>
                <option value="zh-CN-XiaoyiNeural">晓伊 · 女声（活泼甜美）</option>
                <option value="zh-CN-YunxiNeural">云希 · 男声（年轻阳光）</option>
                <option value="zh-CN-YunjianNeural">云健 · 男声（浑厚稳重）</option>
                <option value="zh-CN-YunyangNeural">云扬 · 男声（新闻播音）</option>
                <option value="zh-CN-YunxiaNeural">云夏 · 男童声（可爱少年）</option>
              </optgroup>
              <optgroup label="中文 · 方言（2 款）">
                <option value="zh-CN-liaoning-XiaobeiNeural">晓北 · 东北方言女声</option>
                <option value="zh-CN-shaanxi-XiaoniNeural">晓妮 · 陕西方言女声</option>
              </optgroup>
              <optgroup label="中文 · 粤语与台湾（6 款）">
                <option value="zh-HK-HiuMaanNeural">曉曼 · 粤语女声</option>
                <option value="zh-HK-HiuGaaiNeural">曉佳 · 粤语女声</option>
                <option value="zh-HK-WanLungNeural">雲龍 · 粤语男声</option>
                <option value="zh-TW-HsiaoChenNeural">曉臻 · 台湾普通话女声</option>
                <option value="zh-TW-HsiaoYuNeural">曉雨 · 台湾普通话女声</option>
                <option value="zh-TW-YunJheNeural">雲哲 · 台湾普通话男声</option>
              </optgroup>
              <option value="__custom__">自定义 Edge 发音人 ID…</option>
            </select>
          </div>
          <div class="field" id="edge_voice_b_wrap">
            <label>备用 Edge 音色（可选 · 故障切换）</label>
            <select id="edge_voice_b" onchange="onPairSel('edge_voice')">
              <option value="">不使用备用音色</option>
              <optgroup label="中文 · 普通话 / 方言">
                <option value="zh-CN-XiaoyiNeural">晓伊 · 活泼甜美女声</option>
                <option value="zh-CN-XiaoxiaoNeural">晓晓 · 温暖自然女声</option>
                <option value="zh-CN-YunxiNeural">云希 · 年轻活力男声</option>
                <option value="zh-CN-YunjianNeural">云健 · 浑厚稳重男声</option>
                <option value="zh-CN-YunyangNeural">云扬 · 新闻播音男声</option>
                <option value="zh-CN-YunxiaNeural">云夏 · 可爱少年音</option>
                <option value="zh-CN-liaoning-XiaobeiNeural">晓北 · 东北方言女声</option>
                <option value="zh-CN-shaanxi-XiaoniNeural">晓妮 · 陕西方言女声</option>
              </optgroup>
              <optgroup label="中文 · 粤语 / 台湾">
                <option value="zh-HK-HiuMaanNeural">曉曼 · 粤语女声</option>
                <option value="zh-HK-HiuGaaiNeural">曉佳 · 粤语女声</option>
                <option value="zh-HK-WanLungNeural">雲龍 · 粤语男声</option>
                <option value="zh-TW-HsiaoChenNeural">曉臻 · 台湾普通话女声</option>
                <option value="zh-TW-HsiaoYuNeural">曉雨 · 台湾普通话女声</option>
                <option value="zh-TW-YunJheNeural">雲哲 · 台湾普通话男声</option>
              </optgroup>
            </select>
          </div>
        </div>
        <input type="text" id="edge_voice" class="customInp" style="margin-bottom:10px;" placeholder="例如 zh-CN-XiaoxiaoNeural,zh-CN-YunxiNeural" />
        <div class="row">
          <button class="btn ghost mini" onclick="previewTts('edge', this)">试听 Edge TTS</button>
          <span class="hint" id="out-tts-edge" style="margin:0;"></span>
        </div>
      </div>

      <div class="card">
        <div class="hd"><span class="srcCatTag">音色 3</span> 科大讯飞 TTS（复用第 1 页讯飞三件套）<span class="pill ok" style="margin-left:auto;">支持流式输出</span></div>
        <div class="guideBox">
          自动读取「1. 语音识别 ASR」中填写的讯飞 <code>APPID / APIKey / APISecret</code>，请确认在讯飞控制台为同一应用开通了「<b>在线语音合成（流式版）</b>」。
        </div>
        <div class="kv">
          <span>启用流式输出（WSS 逐帧返回边吐音频流；关闭=整句合成完再返回）</span>
          <label class="sw"><input type="checkbox" id="xf_tts_stream" checked /><i></i></label>
        </div>
        <div class="field2">
          <div class="field">
            <label>主用讯飞发音人（首选）</label>
            <select id="xf_voice_p" onchange="onPairSel('xf_voice')">
              <option value="xiaoyan">小燕 · 青年女声（默认）</option>
              <option value="aisxping">小萍 · 亲切女声</option>
              <option value="aisjinger">小婧 · 柔和女声</option>
              <option value="aisbabyxu">许小宝 · 童声</option>
              <option value="x4_yezi">叶子 · 高表现力女声</option>
              <option value="aisjiuxu">许久 · 沉稳男声</option>
              <option value="xiaofeng">小峰 · 青年男声</option>
              <option value="__custom__">自定义讯飞 vcn 编码…</option>
            </select>
          </div>
          <div class="field" id="xf_voice_b_wrap">
            <label>备用讯飞发音人（可选 · 故障切换）</label>
            <select id="xf_voice_b" onchange="onPairSel('xf_voice')">
              <option value="">不使用备用音色</option>
              <option value="aisxping">小萍 · 亲切女声</option>
              <option value="xiaoyan">小燕 · 青年女声</option>
              <option value="aisjiuxu">许久 · 沉稳男声</option>
              <option value="xiaofeng">小峰 · 青年男声</option>
            </select>
          </div>
        </div>
        <input type="text" id="xf_voice" class="customInp" style="margin-bottom:10px;" placeholder="例如 xiaoyan,aisxping" />
        <div class="row">
          <button class="btn ghost mini" onclick="previewTts('xf', this)">试听讯飞 TTS</button>
          <span class="hint" id="out-tts-xf" style="margin:0;"></span>
        </div>
      </div>

      <div class="card">
        <div class="hd">
          <span class="srcCatTag">音色 4 · 账号</span> 豆包网页账号 TTS（复用登录 Cookie · 免费）
          <span class="pill ok" style="margin-left:auto;">支持流式输出</span>
          <span class="pill warn" id="webTtsStatusBadge" style="margin-left:6px;">未登录</span>
        </div>
        <div class="guideBox">
          <b>复刻自 <code>callmerio/doubao-tts</code> 与 <code>VanillaNahida/doubao-tts-webui</code>：</b><br>
          · 与「1. 语音识别 ASR → 引擎 5（豆包网页账号）」<b>共用同一份登录 Cookie</b>（<code>/data/doubao_web_session.json</code>），<b>登录一次同时解锁 ASR 与 TTS</b>；<br>
          · 启用上方 TTS 优先级链中的「豆包网页账号 TTS」并拖到所需顺序保存后，R1 音箱调用 <code>/tts</code> 或流式 <code>/tts_request</code> 即可直接播报。
        </div>
        <div class="kv">
          <span>启用流式输出（WSS 分块边收边吐 AAC 音频流；关闭=整句合成完再返回）</span>
          <label class="sw"><input type="checkbox" id="doubao_web_tts_stream" checked /><i></i></label>
        </div>
        <div class="hint" id="webTtsStatusLine" style="margin-top:0;margin-bottom:6px;">正在查询登录状态…</div>
        <div class="field2">
          <div class="field">
            <label>主用豆包网页音色（首选）</label>
            <select id="doubao_web_tts_voice_p" onchange="onPairSel('doubao_web_tts_voice')">
              <option value="zh_female_taozi_conversation_v4_wvae_bigtts">桃子 · 自然对话女声（默认推荐）</option>
              <option value="zh_female_shuangkuai_emo_v3_wvae_bigtts">爽快 · 情感活力女声</option>
              <option value="zh_female_tianmei_conversation_v4_wvae_bigtts">甜美 · 对话甜美女声</option>
              <option value="zh_female_qingche_moon_bigtts">清澈 · 清亮温柔女声</option>
              <option value="zh_male_yangguang_conversation_v4_wvae_bigtts">阳光 · 温暖男声</option>
              <option value="zh_male_chenwen_moon_bigtts">沉稳 · 成熟磁性男声</option>
              <option value="zh_male_rap_mars_bigtts">说唱 · 韵律男声</option>
              <option value="en_female_sarah_conversation_bigtts">Sarah · 英文女声</option>
              <option value="en_male_adam_conversation_bigtts">Adam · 英文男声</option>
              <option value="__custom__">自定义网页音色 ID…</option>
            </select>
          </div>
          <div class="field" id="doubao_web_tts_voice_b_wrap">
            <label>备用豆包网页音色（可选 · 故障切换）</label>
            <select id="doubao_web_tts_voice_b" onchange="onPairSel('doubao_web_tts_voice')">
              <option value="">不使用备用音色</option>
              <option value="zh_female_shuangkuai_emo_v3_wvae_bigtts">爽快 · 情感女声</option>
              <option value="zh_female_taozi_conversation_v4_wvae_bigtts">桃子 · 对话女声</option>
              <option value="zh_female_tianmei_conversation_v4_wvae_bigtts">甜美 · 对话女声</option>
              <option value="zh_female_qingche_moon_bigtts">清澈 · 温柔女声</option>
              <option value="zh_male_yangguang_conversation_v4_wvae_bigtts">阳光 · 温暖男声</option>
              <option value="zh_male_chenwen_moon_bigtts">沉稳 · 磁性男声</option>
            </select>
          </div>
        </div>
        <input type="text" id="doubao_web_tts_voice" class="customInp" style="margin-bottom:10px;" placeholder="如 zh_female_taozi_conversation_v4_wvae_bigtts" />
        <div class="field2">
          <div class="field">
            <label>输出音频格式</label>
            <select id="doubao_web_tts_format">
              <option value="aac">AAC（推荐 · 豆包网页版原生支持，音箱/浏览器兼容）</option>
            </select>
            <div class="hint" style="margin-top:4px;">豆包网页版服务端已下线 MP3 格式（返回 710020702），现统一输出 ADTS AAC。</div>
          </div>
          <div class="field">
            <label>语速调节</label>
            <select id="doubao_web_tts_speed_sel" onchange="onComboSel('doubao_web_tts_speed', this)">
              <option value="-0.3">-0.3 · 偏慢清晰</option>
              <option value="-0.1">-0.1 · 稍慢</option>
              <option value="0">0 · 正常语速（推荐）</option>
              <option value="0.2">+0.2 · 稍快</option>
              <option value="0.4">+0.4 · 较快</option>
              <option value="__custom__">自定义（-1.0 ~ 1.0）…</option>
            </select>
            <input type="text" id="doubao_web_tts_speed" class="customInp" placeholder="输入 -1.0 到 1.0，例如 0.15" />
          </div>
          <div class="field">
            <label>音调调节</label>
            <select id="doubao_web_tts_pitch_sel" onchange="onComboSel('doubao_web_tts_pitch', this)">
              <option value="-0.3">-0.3 · 低沉</option>
              <option value="-0.1">-0.1 · 略低</option>
              <option value="0">0 · 正常音调（推荐）</option>
              <option value="0.1">+0.1 · 略高</option>
              <option value="0.3">+0.3 · 明亮偏高</option>
              <option value="__custom__">自定义（-1.0 ~ 1.0）…</option>
            </select>
            <input type="text" id="doubao_web_tts_pitch" class="customInp" placeholder="输入 -1.0 到 1.0，例如 0.1" />
          </div>
        </div>
        <div class="row">
          <button class="btn mini" onclick="openDoubaoLoginGuide('qr')">扫码登录豆包</button>
          <button class="btn ghost mini" onclick="openDoubaoLoginGuide('ext')">扩展同步（备选）</button>
          <button class="btn ghost mini" onclick="previewTts('doubao_web', this)">试听豆包网页 TTS</button>
          <button class="btn ghost mini" id="btnWebTtsLogout" onclick="logoutWeb()" style="display:none;">退出登录</button>
          <span class="hint" id="out-tts-doubao_web" style="margin:0;"></span>
        </div>
      </div>

      <div class="card">
        <div class="hd"><span class="srcCatTag">音色 5</span> 本地 CPU 小模型 TTS（r1-speech Docker）<span class="pill" id="localTtsStreamBadge" style="margin-left:auto;">按引擎探测流式</span></div>
        <div class="guideBox">
          <b>共用「1. 语音识别 ASR → 引擎 6」中的本地服务地址与超时设置：</b><br>
          · <code>suxin</code>：<b>原生流式</b>（RTF ~0.044，首包最快，22.05k）；<br>
          · <code>melo</code>：<b>分句流式</b>（RTF ~0.45，44.1k，听感更自然）；<br>
          · <code>moss</code>：<b>非流式</b>（整段单块返回；网关探测后自动走 <code>POST /tts</code>）；<br>
          · 本地服务不再内置云端 edge 兜底，不可用时自动按上方 <b>TTS 优先级链</b>回退至网关在线引擎（如豆包 / 微软 Edge / 讯飞）。
        </div>
        <div class="kv">
          <span>启用本地 TTS 流式输出（仅对探测支持流式的引擎走 /tts_stream；关闭=统一走 /tts）</span>
          <label class="sw"><input type="checkbox" id="local_tts_stream" checked /><i></i></label>
        </div>
        <div class="field2">
          <div class="field">
            <label>本地 TTS 引擎选择</label>
            <select id="local_tts_engine" onchange="updateLocalTtsBadge()">
              <option value="auto">auto · 跟随 r1-speech 主配置</option>
              <option value="suxin">suxin · Suxin-Light [原生流式 · 最快]</option>
              <option value="melo">melo · MeloTTS zh_en [分句流式 · 44.1k]</option>
              <option value="moss">moss · MOSS-TTS-Nano [非流式 · 克隆/18音色]</option>
            </select>
          </div>
          <div class="field">
            <label>输出编码格式（WAV 可跳过 ffmpeg 转码降首包）</label>
            <select id="local_tts_format">
              <option value="mp3">MP3（兼容全部播放器 · 经 ffmpeg 转码）</option>
              <option value="wav">WAV（零转码直出 · 首包更快）</option>
            </select>
          </div>
        </div>
        <div class="field">
          <label>音色覆盖（MOSS 内置名 / clone:名 / 留空默认）</label>
          <input type="text" id="local_tts_voice" list="localVoiceList" placeholder="留空跟随 r1-speech 默认音色" />
          <datalist id="localVoiceList"></datalist>
        </div>
        <div class="row">
          <button class="btn mini" onclick="probeLocalSpeech(this)">探测并刷新音色与流式</button>
          <button class="btn ghost mini" onclick="previewTts('local', this)">试听本地 TTS</button>
          <span class="hint" id="out-tts-local" style="margin:0;"></span>
        </div>
      </div>
      <audio id="previewAudio" controls style="width:100%;display:none;margin-top:8px;"></audio>
    </div>

    <!-- 3. NLU & AI -->
    <div class="pane" id="pane-ai">
      <div class="card">
        <div class="hd"><span class="srcCatTag">NLU + LLM</span> 本地规则复刻与大模型兜底分流</div>
        <div class="guideBox">
          <b>仅当音箱端「AI 大模型 → 决策路径」选择「由 Docker 网关 /nlu 托管」时由容器接管大模型：</b><br>
          1. 网关先执行与音箱 <code>IntentRouter</code> 对齐的全量规则 NLU（点歌/翻唱、有声书、蜻蜓FM、闹钟、灯光、<b>Home Assistant 家居控制</b>、<b>天气查询</b>）；<br>
          2. 命中上述能力时，网关直接把结构化意图传回<b>音箱端用本地凭据执行</b>；<br>
          3. <b>NLU 未命中</b>才说明不是设备/家居控制，<b>仅发送给下方主/备 AI 大模型兜底回答</b>。
        </div>
        <div class="kv">
          <span>启用网关 NLU 规则匹配（关闭后所有话语跳过控制规则，直接送大模型）</span>
          <label class="sw"><input type="checkbox" id="nlu_enabled" /><i></i></label>
        </div>
        <div class="kv">
          <span>启用大模型兜底（NLU 未命中自动转 AI 问答与闲聊）</span>
          <label class="sw"><input type="checkbox" id="ai_enabled" /><i></i></label>
        </div>
        <div class="kv">
          <span>AI 流式分段输出（配合网关边生成边合成，大幅缩短首句等待）</span>
          <label class="sw"><input type="checkbox" id="ai_stream" /><i></i></label>
        </div>

        <div class="subhd">主大模型配置（支持所有 OpenAI 兼容协议与本地 Ollama）</div>
        <div class="field">
          <label>一键选择常用模型服务商（自动匹配接口地址与推荐模型，填入 Key 即可）</label>
          <select id="ai_provider_preset" onchange="onAiProviderPreset(this)">
            <option value="">-- 请选择模型服务商快速填入 --</option>
            <option value="sf_qwen3">硅基流动 SiliconFlow · Qwen/Qwen3-8B（免费推荐 · 速度快）</option>
            <option value="sf_qwen25">硅基流动 SiliconFlow · Qwen/Qwen2.5-7B-Instruct（免费稳健）</option>
            <option value="deepseek">DeepSeek 官方 · deepseek-chat（聪明性价比高）</option>
            <option value="dashscope">阿里云百炼 DashScope · qwen-plus</option>
            <option value="zhipu">智谱 BigModel · glm-4-flash（免费推荐）</option>
            <option value="kimi">Moonshot Kimi · moonshot-v1-8k</option>
            <option value="ark">字节火山方舟 Ark · doubao-1-5-pro-32k</option>
            <option value="ollama">局域网本地 Ollama（NAS 默认 11434 端口 · 免 Key）</option>
          </select>
        </div>
        <div class="field2">
          <div class="field">
            <label>主模型 Base URL（OpenAI /v1 接口）</label>
            <select id="ai_base_url_sel" onchange="onComboSel('ai_base_url', this)">
              <option value="https://api.siliconflow.cn/v1">硅基流动（https://api.siliconflow.cn/v1）</option>
              <option value="https://api.deepseek.com/v1">DeepSeek（https://api.deepseek.com/v1）</option>
              <option value="https://dashscope.aliyuncs.com/compatible-mode/v1">阿里云百炼（dashscope.aliyuncs.com/.../v1）</option>
              <option value="https://open.bigmodel.cn/api/paas/v4">智谱清言（https://open.bigmodel.cn/api/paas/v4）</option>
              <option value="https://api.moonshot.cn/v1">Moonshot Kimi（https://api.moonshot.cn/v1）</option>
              <option value="https://ark.cn-beijing.volces.com/api/v3">火山方舟（https://ark.cn-beijing.volces.com/api/v3）</option>
              <option value="http://192.168.1.12:11434/v1">本地 Ollama（http://192.168.1.12:11434/v1）</option>
              <option value="__custom__">自定义地址 / 中转站（OneAPI/NewAPI）…</option>
            </select>
            <input type="text" id="ai_base_url" class="customInp" placeholder="如 https://your-proxy.example.com/v1" />
          </div>
          <div class="field">
            <label>主模型名称（Model）</label>
            <select id="ai_model_sel" onchange="onComboSel('ai_model', this)">
              <option value="Qwen/Qwen3-8B">Qwen/Qwen3-8B（硅基免费推荐）</option>
              <option value="Qwen/Qwen2.5-7B-Instruct">Qwen/Qwen2.5-7B-Instruct（硅基免费）</option>
              <option value="deepseek-chat">deepseek-chat（DeepSeek V3）</option>
              <option value="qwen-plus">qwen-plus（阿里通义千问）</option>
              <option value="qwen-turbo">qwen-turbo（阿里快速版）</option>
              <option value="glm-4-flash">glm-4-flash（智谱免费版）</option>
              <option value="moonshot-v1-8k">moonshot-v1-8k（Kimi）</option>
              <option value="qwen2.5:7b">qwen2.5:7b（Ollama 本地）</option>
              <option value="__custom__">自定义模型名 / Endpoint ID…</option>
            </select>
            <input type="text" id="ai_model" class="customInp" placeholder="输入自定义模型名或 ep-xxxx 接入点 ID" />
          </div>
        </div>
        <div class="field">
          <label>主模型 API Key（支持逗号或换行填多个 Key 作主备；Ollama 可随意填 ollama）</label>
          <textarea id="ai_api_key" rows="2" placeholder="sk-..."></textarea>
        </div>
        <div class="field2">
          <div class="field">
            <label>Temperature（回答发散度）</label>
            <select id="ai_temperature_sel" onchange="onComboSel('ai_temperature', this)">
              <option value="0.2">0.2 · 严谨准确（适合事实问答）</option>
              <option value="0.5">0.5 · 稳健均衡</option>
              <option value="0.7">0.7 · 自然流畅（推荐默认）</option>
              <option value="0.9">0.9 · 创意活泼（适合聊天讲故事）</option>
              <option value="__custom__">自定义（0~2）…</option>
            </select>
            <input type="text" id="ai_temperature" class="customInp" placeholder="输入 0~2 小数，如 0.6" />
          </div>
          <div class="field">
            <label>Max Tokens（单次回答长度上限）</label>
            <select id="ai_max_tokens_sel" onchange="onComboSel('ai_max_tokens', this)">
              <option value="256">256 · 简短快答（播报最快）</option>
              <option value="512">512 · 适中长度</option>
              <option value="1024">1024 · 标准对话（推荐默认）</option>
              <option value="2048">2048 · 详细讲解</option>
              <option value="4096">4096 · 长文本（语音不建议过大）</option>
              <option value="__custom__">自定义 Token 数…</option>
            </select>
            <input type="text" id="ai_max_tokens" class="customInp" placeholder="输入 64~8192" />
          </div>
          <div class="field">
            <label>多轮对话记忆轮数</label>
            <select id="chat_rounds_sel" onchange="onComboSel('chat_rounds', this)">
              <option value="1">1 轮（单次独立问答）</option>
              <option value="3">3 轮（轻量记忆）</option>
              <option value="5">5 轮（推荐 · 支持连续追问）</option>
              <option value="10">10 轮（长对话上下文）</option>
              <option value="20">20 轮（上限）</option>
              <option value="__custom__">自定义轮数（1~20）…</option>
            </select>
            <input type="text" id="chat_rounds" class="customInp" placeholder="输入 1~20" />
          </div>
        </div>
        <div class="field">
          <label>系统提示词人设模板（选择后自动填入下方输入框，可二次微调）</label>
          <select id="ai_prompt_preset" onchange="onPromptPreset(this)">
            <option value="">-- 选择音箱性格与输出规范模板 --</option>
            <option value="default">全能默认（口语简洁 + 诗词分批念 + 支持 [CMD:] 纠偏动作）</option>
            <option value="concise">极简百科助手（强制 60 字内一两句话直给结论，极快播报）</option>
            <option value="kids">儿童温柔陪伴（语气温柔生动，讲故事/科普通俗易懂）</option>
            <option value="chatonly">纯聊天禁止控制标签（绝不输出任何 [CMD:] 指令）</option>
          </select>
        </div>
        <div class="field">
          <label>系统提示词（System Prompt）</label>
          <textarea id="ai_prompt" rows="4"></textarea>
        </div>
        <div class="row">
          <button class="btn ghost mini" onclick="testLlm('primary', this)">测试主模型连通</button>
          <span class="hint" id="out-llm-primary" style="margin:0;"></span>
        </div>
      </div>

      <div class="card">
        <div class="hd">
          <span>备用大模型（主模型限流 / 超时时自动无缝切换）</span>
          <label class="sw"><input type="checkbox" id="ai_backup_enabled" /><i></i></label>
        </div>
        <div class="guideBox">
          推荐在主模型填 DeepSeek/百炼等付费主力，在备用模型配置 <b>硅基流动 Qwen3-8B</b> 或 <b>智谱 GLM-4-Flash</b>（免费模型），主力限流或欠费时自动兜底。
        </div>
        <div class="field">
          <label>快速填入备用模型服务商</label>
          <select id="ai_backup_preset" onchange="onAiBackupPreset(this)">
            <option value="">-- 选择常用备用模型快速填入 --</option>
            <option value="sf_qwen3">硅基流动 · Qwen/Qwen3-8B（免费推荐）</option>
            <option value="zhipu">智谱清言 · glm-4-flash（免费兜底）</option>
            <option value="deepseek">DeepSeek · deepseek-chat</option>
            <option value="same_turbo">复用主模型地址 · 仅切换 qwen-turbo</option>
          </select>
        </div>
        <div class="field2">
          <div class="field">
            <label>备用 Base URL（选留空则复用主地址）</label>
            <select id="ai_backup_base_url_sel" onchange="onComboSel('ai_backup_base_url', this)">
              <option value="">留空 · 复用主模型 Base URL</option>
              <option value="https://api.siliconflow.cn/v1">硅基流动（https://api.siliconflow.cn/v1）</option>
              <option value="https://open.bigmodel.cn/api/paas/v4">智谱清言（https://open.bigmodel.cn/api/paas/v4）</option>
              <option value="https://api.deepseek.com/v1">DeepSeek（https://api.deepseek.com/v1）</option>
              <option value="https://dashscope.aliyuncs.com/compatible-mode/v1">阿里云百炼（dashscope.aliyuncs.com/.../v1）</option>
              <option value="__custom__">自定义备用地址…</option>
            </select>
            <input type="text" id="ai_backup_base_url" class="customInp" placeholder="输入备用 Base URL" />
          </div>
          <div class="field">
            <label>备用 Model（选留空则复用主模型名）</label>
            <select id="ai_backup_model_sel" onchange="onComboSel('ai_backup_model', this)">
              <option value="">留空 · 复用主模型名</option>
              <option value="Qwen/Qwen3-8B">Qwen/Qwen3-8B（硅基免费）</option>
              <option value="Qwen/Qwen2.5-7B-Instruct">Qwen/Qwen2.5-7B-Instruct（硅基免费）</option>
              <option value="glm-4-flash">glm-4-flash（智谱免费）</option>
              <option value="deepseek-chat">deepseek-chat</option>
              <option value="qwen-turbo">qwen-turbo</option>
              <option value="__custom__">自定义备用模型名…</option>
            </select>
            <input type="text" id="ai_backup_model" class="customInp" placeholder="输入备用模型名" />
          </div>
        </div>
        <div class="field"><label>备用 API Key（可选，留空同主模型 Key）</label><input type="password" id="ai_backup_api_key" placeholder="留空自动复用主 Key，填 sk-... 则独立认证" /></div>
        <div class="row">
          <button class="btn ghost mini" onclick="testLlm('backup', this)">测试备用模型</button>
          <span class="hint" id="out-llm-backup" style="margin:0;"></span>
        </div>
      </div>
    </div>

    <!-- 4. Playground -->
    <div class="pane" id="pane-play">
      <div class="card">
        <div class="hd"><span class="srcCatTag">调试</span> NLU + 大模型在线演练（免音箱直测）</div>
        <div class="guideBox">
          <b>原理演示：</b>在此无需对着音箱说话，即可验证某句话会被识别为「本地音箱意图」还是「AI 大模型回答」。<br>
          · 命中家居控制（<code>HOME_ASSISTANT</code>）或天气查询（<code>WEATHER</code>）时，网关只返回结构化意图，交给<b>音箱用本地 HA/和风密钥执行</b>；<br>
          · 未命中 NLU（例如“花为什么这样红”）才送往大模型兜底。
        </div>
        <div class="kv">
          <span>模拟音箱已配置智能家居（has_ha · 打开时家居指令返回给音箱执行）</span>
          <label class="sw"><input type="checkbox" id="sim_has_ha" checked /><i></i></label>
        </div>
        <div class="kv">
          <span>模拟音箱已启用天气查询（has_weather · 打开时查天气返回给音箱执行）</span>
          <label class="sw"><input type="checkbox" id="sim_has_weather" checked /><i></i></label>
        </div>
        <div class="field" style="margin-top:10px;">
          <label>常用测试语句下拉（选中即测）</label>
          <select id="play_preset" onchange="onPlayPreset(this)">
            <option value="">-- 选择典型语音场景一键测试 --</option>
            <option value="打开客厅空调">家居 HA：打开客厅空调</option>
            <option value="把卧室灯调亮一点">家居 HA：把卧室灯调亮一点</option>
            <option value="明天徐州天气怎么样">天气查询：明天徐州天气怎么样</option>
            <option value="播放陈奕迅十年">音乐点播：播放陈奕迅十年</option>
            <option value="换一首周杰伦原唱的稻香">音乐选版：换一首周杰伦原唱的稻香</option>
            <option value="播放晚安妈妈睡前故事">有声书：播放晚安妈妈睡前故事</option>
            <option value="打开中国之声广播">电台 FM：打开中国之声广播</option>
            <option value="夜灯只开下面的灯调成暖橙亮度20">灯光效果：夜灯只开下面的灯调成暖橙亮度20</option>
            <option value="半小时后停止播放">睡眠定时：半小时后停止播放</option>
            <option value="花为什么这样红">大模型兜底：花为什么这样红</option>
            <option value="马能骑吗">防误触校验：马能骑吗（不应误判暂停播放）</option>
          </select>
        </div>
        <div class="field">
          <label>或手动输入任意测试语句</label>
          <div class="row" style="margin-top:0;">
            <input type="text" id="playInput" placeholder="如：打开客厅空调 / 明天徐州天气 / 播放陈奕迅十年 / 花为什么这样红" style="flex:1;" />
            <button class="btn" onclick="runPlayground()">测试 /nlu</button>
          </div>
        </div>
        <div class="presetRow">
          <button class="chip" onclick="quickPlay('打开客厅空调')">打开客厅空调</button>
          <button class="chip" onclick="quickPlay('夜灯只开下面的灯调成暖橙亮度20')">夜灯调暖橙</button>
          <button class="chip" onclick="quickPlay('播放陈奕迅十年')">播放十年</button>
          <button class="chip" onclick="quickPlay('花为什么这样红')">花为什么这样红</button>
        </div>
        <pre id="playOut">等待测试…</pre>
      </div>
    </div>

    <!-- 5. Guide -->
    <div class="pane" id="pane-guide">
      <div class="card">
        <div class="hd"><span class="srcCatTag">接入</span> 音箱端免凭据配置指引（3 步生效）</div>
        <div class="guideBox">
          <b>当前网关地址：</b> <code id="curOrigin"></code>
          <button class="btn ghost mini" style="margin-left:6px;" onclick="copyOrigin()">复制地址</button><br><br>
          <b>第 1 步 · 填写网关凭证：</b>在本页「1. ASR」「2. TTS」「3. NLU 与大模型」填好对应密钥并点击底部 <b>保存全部设置</b>，用各卡片自带的「测试/试听」按钮确保全部绿字通过。<br><br>
          <b>第 2 步 · 音箱端免密钥接入：</b>打开音箱控制台 <code>http://&lt;音箱IP&gt;:8080/</code> → <b>语音与唤醒</b>：<br>
          · 开启「自建语音模式」并在 <b>「自建 Docker 语音网关 URL」</b> 填入上方网关地址（音箱端无需再填任何 ASR / TTS / 大模型 Key）；<br>
          · 在「ASR 主备链」和「TTS 主备链」把 <b>「自建 Docker / OpenAI 兼容网关」</b> 调到第 1 位。<br><br>
          <b>第 3 步 · 选择大模型协同模式（按需二选一）：</b>
        </div>
        <table class="guideTbl">
          <thead>
            <tr><th>音箱「AI 大模型 → 决策路径」</th><th>ASR / TTS 走谁</th><th>NLU 规则谁执行</th><th>LLM 大模型密钥填在哪</th></tr>
          </thead>
          <tbody>
            <tr>
              <td><b>音箱本地决策直连</b></td>
              <td>可走本网关，也可音箱直连</td>
              <td>音箱本地 IntentRouter</td>
              <td>音箱端 8080 控制台（支持流式）</td>
            </tr>
            <tr>
              <td><b>由 Docker R1 网关 /nlu 托管</b></td>
              <td>本容器统一托管（race/主备）</td>
              <td>本容器全量复刻后回传音箱</td>
              <td>本容器「3. NLU 与大模型」托管（音箱免填）</td>
            </tr>
          </tbody>
        </table>
        <div class="guideBox warn">
          <b>智能家居（HA）与天气安全边界：</b><br>
          HA 的 URL/Token 与和风天气 Key 始终安全保存在音箱端 <code>8080</code>，<b>不需要也不建议写入 Docker 网关</b>。容器 /nlu 识别到家居或天气意图后只把指令传回音箱执行；只有未命中控制规则的通用问题才会进入容器大模型。
        </div>
        <div class="subhd">排查与高级兼容</div>
        <div class="hint" style="margin-top:0;margin-bottom:8px;">
          · 若音箱请求网关失败，请检查 NAS 防火墙是否放行 <code>8090</code> 端口，并可在 NAS 终端执行 <code>docker logs -f --tail=100 r1-gateway</code> 查看实时耗时与识别文本。<br>
          · 本容器配置持久化在宿主机映射目录 <code>/data/gateway_config.json</code>，重启或升级镜像不会丢失密钥。
        </div>
        <div class="kv">
          <span>允许旧版 APK 通过 HTTP 请求头临时覆盖容器密钥（默认关闭 · 彻底由本页托管）</span>
          <label class="sw"><input type="checkbox" id="allow_header_override" /><i></i></label>
        </div>
      </div>
    </div>
  </div>

  <div class="savebar">
    <div class="savebar-inner">
      <div class="hint" id="saveState" style="margin:0;">配置保存在容器 /data/gateway_config.json</div>
      <div class="row" style="margin:0;flex:none;">
        <button class="btn ghost" onclick="loadAll()">刷新</button>
        <button class="btn" onclick="saveAll()">保存全部设置</button>
      </div>
    </div>
  </div>
  <div class="toast" id="toast"></div>

  <div class="modalBg" id="doubaoLoginModal" onclick="if(event.target===this) closeDoubaoLoginGuide();">
    <div class="modalBox">
      <div class="modalHd">
        <span>登录豆包账号（ASR 与 TTS 共用）</span>
        <button class="btn ghost mini" style="margin-left:auto;" onclick="closeDoubaoLoginGuide()">关闭</button>
      </div>
      <div class="hint" style="margin-top:0;margin-bottom:4px;">
        优先级：<b>① 豆包 App 扫码（首选）</b> → ② 浏览器扩展自动回填（备选） → ③ 手动导入 Cookie（兜底）。
      </div>

      <div class="modalTabs">
        <button type="button" class="modalTab active" id="tabDoubaoQr" onclick="switchDoubaoLoginTab('qr')">① 扫码登录（首选）</button>
        <button type="button" class="modalTab" id="tabDoubaoExt" onclick="switchDoubaoLoginTab('ext')">② 扩展同步（备选）</button>
      </div>

      <div id="paneDoubaoQr">
        <div class="qrPanel">
          <div style="display:flex;align-items:center;gap:8px;justify-content:center;width:100%;">
            <span class="pill warn" id="doubaoQrPill">准备中</span>
            <span class="hint" id="doubaoQrTimer" style="margin:0;"></span>
          </div>
          <div class="qrFrame" id="doubaoQrFrame">
            <span>正在向豆包申请登录二维码…</span>
          </div>
          <div class="hint" id="doubaoQrMsg" style="margin:2px 0 10px;">
            打开手机「豆包 App」→ 扫一扫上方二维码并在手机端确认登录（60 秒自动静默刷新，5 分钟内有效）。
          </div>
          <div class="row" style="justify-content:center;margin:0;">
            <button type="button" class="btn mini" id="btnQrRefresh" onclick="startDoubaoQrLogin()">重新生成二维码</button>
            <button type="button" class="btn ghost mini" onclick="switchDoubaoLoginTab('ext')">改用浏览器扩展</button>
            <button type="button" class="btn ghost mini" onclick="jumpToDoubaoImport()">兜底：手动导入</button>
          </div>
        </div>
      </div>

      <div id="paneDoubaoExt" style="display:none;">
        <div class="stepBox" style="margin-top:0;">
          <div class="stepTitle">
            <span class="stepNum">前</span>
            <span>下载并安装 Cookie 同步扩展</span>
            <span class="stepTag">仅首次需要 · 已安装可跳过</span>
          </div>
          <div>
            扩展由本网关动态生成，已内置当前网关回填地址：<code id="extGatewayOrigin"></code><br>
            1. 点击下载并解压到任意本地目录（安装后请勿删除该文件夹）；<br>
            2. 打开 <code>chrome://extensions</code>（Edge 为 <code>edge://extensions</code>），开启「开发者模式」；<br>
            3. 点击「加载已解压的扩展程序」，选中刚解压出来的文件夹即可。
          </div>
          <div class="hint" style="margin-top:4px;margin-bottom:6px;">
            注：浏览器安全策略禁止普通 HTTP 网页静默自动安装扩展，因此首次需手动加载一次；后续无需重复安装。
          </div>
          <div class="row">
            <a class="btn mini" href="/api/doubao_web/extension.zip" download="r1-doubao-cookie-ext.zip" style="text-decoration:none;display:inline-flex;align-items:center;">下载同步扩展 v1.0.1 (.zip)</a>
            <button class="btn ghost mini" onclick="copyText('chrome://extensions', '已复制 chrome://extensions')">复制 Chrome 扩展页</button>
            <button class="btn ghost mini" onclick="copyText('edge://extensions', '已复制 edge://extensions')">复制 Edge 扩展页</button>
          </div>
        </div>

        <div class="stepBox">
          <div class="stepTitle">
            <span class="stepNum">1</span>
            <span>打开豆包官方登录页</span>
            <span class="stepTag">扫码 / 手机 / 抖音均可</span>
          </div>
          <div>点击下方按钮会在新标签页打开 <code>doubao.com</code> 官方页面，完成登录即可（若当前浏览器已登录，打开页面后扩展也会自动同步）。</div>
          <div class="row">
            <button class="btn mini" onclick="openDoubaoOfficialPage()">打开豆包登录页</button>
          </div>
        </div>

        <div class="stepBox">
          <div class="stepTitle">
            <span class="stepNum">2</span>
            <span>等待扩展自动回填 Cookie</span>
            <span class="pill warn" id="pendingCookiePill" style="margin-left:auto;">等待回填</span>
          </div>
          <div id="pendingCookieMsg">正在监听网关暂存区…（在豆包页面登录后，扩展图标会亮绿 OK 并自动回填到这里）</div>
          <div class="row" style="margin-top:8px;">
            <button class="btn ghost mini" onclick="pollPendingCookie(true)">立即刷新状态</button>
            <button class="btn ghost mini" id="btnClearPending" onclick="clearPendingCookie()" style="display:none;">清除暂存</button>
          </div>
        </div>

        <div class="stepBox">
          <div class="stepTitle">
            <span class="stepNum">3</span>
            <span>确认保存并生效</span>
          </div>
          <div>回填仅写入网关内存暂存区，<b>不会自动覆盖现有账号</b>；确认第 2 步检测到完整 Cookie 后点击保存。</div>
          <div class="row" style="margin-top:8px;">
            <button class="btn" id="btnApplyPending" onclick="applyPendingCookie(this)" disabled>保存并生效</button>
            <button class="btn ghost mini" onclick="jumpToDoubaoImport()">兜底：手动导入</button>
            <button class="btn ghost" onclick="closeDoubaoLoginGuide()">稍后处理</button>
            <span class="hint" id="out-web-apply" style="margin:0;"></span>
          </div>
        </div>
      </div>
    </div>
  </div>

<script>
const ALL_ASR_KEYS = ['doubao', 'doubao_ime', 'doubao_web', 'sf', 'xf', 'local'];
const ASR_META = {
  doubao: '豆包 SAUC 官方 [流式输入 · WSS]',
  doubao_ime: '豆包输入法免费 ASR [流式分帧 · 免配置]',
  doubao_web: '豆包网页账号 ASR [流式输入 · WSS]',
  sf: '硅基流动 SenseVoiceSmall [非流式 · 整段上传]',
  xf: '科大讯飞 IAT 听写 [流式输入 · WSS]',
  local: '本地 CPU 小模型 r1-speech [非流式 · 整段上传]'
};
const ALL_TTS_KEYS = ['doubao', 'doubao_web', 'edge', 'xf', 'local'];
const TTS_META = {
  doubao: '豆包大模型 V3 语音 [流式输出 · NDJSON]',
  doubao_web: '豆包网页账号 TTS [流式输出 · WSS]',
  edge: '微软 Edge-TTS [流式输出 · WSS · 免费]',
  xf: '科大讯飞在线语音 [流式输出 · WSS]',
  local: '本地 CPU 小模型 r1-speech [按引擎探测流式]'
};
const COMBO_IDS = [
  { id: 'asr_timeout_s', num: true },
  { id: 'doubao_asr_resource', num: false },
  { id: 'doubao_ime_app_name', num: false },
  { id: 'sf_base_url', num: false },
  { id: 'xf_iat_pace_s', num: true },
  { id: 'tts_timeout_s', num: true },
  { id: 'doubao_tts_resource', num: false },
  { id: 'doubao_web_tts_speed', num: true },
  { id: 'doubao_web_tts_pitch', num: true },
  { id: 'ai_base_url', num: false },
  { id: 'ai_model', num: false },
  { id: 'ai_temperature', num: true },
  { id: 'ai_max_tokens', num: true },
  { id: 'chat_rounds', num: true },
  { id: 'ai_backup_base_url', num: false },
  { id: 'ai_backup_model', num: false },
  { id: 'local_timeout_s', num: true }
];
const PAIR_IDS = ['sf_asr_model', 'doubao_voice', 'doubao_web_tts_voice', 'edge_voice', 'xf_voice'];
const NUM_MAP = Object.fromEntries(COMBO_IDS.map(x => [x.id, x.num]));

const AI_PRESETS = {
  sf_qwen3: { url: 'https://api.siliconflow.cn/v1', model: 'Qwen/Qwen3-8B' },
  sf_qwen25: { url: 'https://api.siliconflow.cn/v1', model: 'Qwen/Qwen2.5-7B-Instruct' },
  deepseek: { url: 'https://api.deepseek.com/v1', model: 'deepseek-chat' },
  dashscope: { url: 'https://dashscope.aliyuncs.com/compatible-mode/v1', model: 'qwen-plus' },
  zhipu: { url: 'https://open.bigmodel.cn/api/paas/v4', model: 'glm-4-flash' },
  kimi: { url: 'https://api.moonshot.cn/v1', model: 'moonshot-v1-8k' },
  ark: { url: 'https://ark.cn-beijing.volces.com/api/v3', model: 'doubao-1-5-pro-32k-250115' },
  ollama: { url: 'http://192.168.1.12:11434/v1', model: 'qwen2.5:7b' }
};
const AI_BACKUP_PRESETS = {
  sf_qwen3: { url: 'https://api.siliconflow.cn/v1', model: 'Qwen/Qwen3-8B' },
  zhipu: { url: 'https://open.bigmodel.cn/api/paas/v4', model: 'glm-4-flash' },
  deepseek: { url: 'https://api.deepseek.com/v1', model: 'deepseek-chat' },
  same_turbo: { url: '', model: 'qwen-turbo' }
};
const PROMPT_PRESETS = {
  default: '你是斐讯R1智能音箱的语音助手。用简短、口语化的中文回答（一两句话为宜，除非用户要求详细）。直接输出纯文本，禁止使用 Markdown 符号（星号、井号等）。用户说"再来一首/再来一次/换一个"这类指代时，延续上一轮的作者或主题。用户请求诗词（如"来一首李白的诗"）时：必须先单独输出一行短句报诗名和作者，然后再念诗文——超过八句默认只念前四到六句，明确要求完整/全诗时再念完整。若用户明确要求执行设备动作，可在回复最前面附带一个指令标签后再用简短口语确认：点歌用 [CMD:music|歌名或歌手]，听书用 [CMD:book|书名]，播控用 [CMD:pause]、[CMD:resume]、[CMD:next]、[CMD:prev]、[CMD:stop]，调音量用 [CMD:volume|0到100]，睡眠定时用 [CMD:sleep|分钟数]，音箱灯光用 [CMD:light|demo/rainbow/breath/aurora/marquee/spectrum/on/off]（其中 demo 与各种灯效会立即临时演示 10 秒后自动恢复原设置）。如果用户要求展示/操控灯光，必须在回复最开头输出 [CMD:light|...] 标签后再用简短口语说明；未输出标签时不要声称已经操控或展示了灯光。普通问答与聊天不要输出任何 [CMD:...] 标签。',
  concise: '你是斐讯R1智能音箱语音助手。请用极简、口语化的中文直接回答核心结论，控制在两句话、60字以内。禁止输出 Markdown 符号、项目列表、星号或多余寒暄。',
  kids: '你是斐讯R1小智温柔语音伙伴。用生动、有耐心、浅显易懂的口语中文陪伴聊天、解答百科或讲故事，每次回复简洁明快（约50-120字），不使用任何 Markdown 符号或特殊标记。',
  chatonly: '你是斐讯R1智能音箱的语音助手。用自然、简洁、口语化的中文回答日常问题，每次控制在两三句话以内，禁止输出 Markdown 符号，且不要输出任何 [CMD:...] 控制标签。'
};

let curAsrChain = ['doubao', 'sf', 'xf'];
let curTtsChain = ['doubao', 'edge', 'xf'];

document.getElementById('curOrigin').textContent = location.origin;

const themeOrder = ['auto', 'dark', 'light'];
document.getElementById('btnTheme').onclick = () => {
  const cur = document.documentElement.getAttribute('data-theme') || 'auto';
  const next = themeOrder[(themeOrder.indexOf(cur) + 1) % themeOrder.length];
  document.documentElement.setAttribute('data-theme', next);
  try { localStorage.setItem('r1gw_theme', next); } catch (e) {}
  toast('主题已切换：' + (next === 'auto' ? '跟随系统' : (next === 'dark' ? '深色' : '浅色')));
};

let _toastTm = null;
function toast(msg) {
  const el = document.getElementById('toast');
  el.textContent = msg;
  el.style.display = 'block';
  clearTimeout(_toastTm);
  _toastTm = setTimeout(() => { el.style.display = 'none'; }, 2400);
}

function copyOrigin() {
  const txt = location.origin;
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText(txt).then(() => toast('已复制网关地址：' + txt)).catch(() => fallbackCopy(txt));
  } else {
    fallbackCopy(txt);
  }
}
function fallbackCopy(txt) {
  const ta = document.createElement('textarea');
  ta.value = txt; ta.style.position = 'fixed'; ta.style.opacity = '0';
  document.body.appendChild(ta); ta.select();
  try { document.execCommand('copy'); toast('已复制网关地址：' + txt); }
  catch (e) { toast('请手动复制：' + txt); }
  document.body.removeChild(ta);
}

document.querySelectorAll('.tab').forEach(btn => {
  btn.onclick = () => {
    document.querySelectorAll('.tab').forEach(b => b.classList.remove('on'));
    document.querySelectorAll('.pane').forEach(p => p.classList.remove('on'));
    btn.classList.add('on');
    document.getElementById('pane-' + btn.dataset.tab).classList.add('on');
  };
});

function splitMulti(s) {
  return String(s || '').split(/[,;，；\r\n]+/).map(x => x.trim()).filter(Boolean);
}

function onComboSel(id, sel) {
  const inp = document.getElementById(id);
  if (!inp) return;
  if (sel.value === '__custom__') {
    inp.classList.add('show');
    inp.focus();
  } else {
    inp.classList.remove('show');
    inp.value = sel.value;
  }
}

function syncComboFromValue(id, val) {
  const inp = document.getElementById(id);
  const sel = document.getElementById(id + '_sel');
  if (!inp) return;
  const s = val === null || val === undefined ? '' : String(val);
  inp.value = s;
  if (!sel) return;
  const isNum = !!NUM_MAP[id];
  let matched = null;
  for (let i = 0; i < sel.options.length; i++) {
    const ov = sel.options[i].value;
    if (ov === '__custom__') continue;
    if (ov === s || (isNum && ov !== '' && s !== '' && !isNaN(ov) && !isNaN(s) && parseFloat(ov) === parseFloat(s))) {
      matched = ov;
      break;
    }
  }
  if (matched !== null) {
    sel.value = matched;
    inp.classList.remove('show');
  } else {
    sel.value = '__custom__';
    inp.classList.add('show');
  }
}

function onPairSel(id) {
  const p = document.getElementById(id + '_p');
  const b = document.getElementById(id + '_b');
  const bWrap = document.getElementById(id + '_b_wrap');
  const inp = document.getElementById(id);
  if (!p || !inp) return;
  if (p.value === '__custom__') {
    inp.classList.add('show');
    if (bWrap) bWrap.style.opacity = '.45';
    if (b) b.disabled = true;
  } else {
    inp.classList.remove('show');
    if (bWrap) bWrap.style.opacity = '1';
    if (b) b.disabled = false;
    const bv = b ? b.value : '';
    inp.value = (bv && bv !== p.value) ? (p.value + ',' + bv) : p.value;
  }
}

function syncPairFromValue(id, raw) {
  const p = document.getElementById(id + '_p');
  const b = document.getElementById(id + '_b');
  const bWrap = document.getElementById(id + '_b_wrap');
  const inp = document.getElementById(id);
  if (!p || !inp) return;
  inp.value = raw === null || raw === undefined ? '' : String(raw);
  const parts = splitMulti(inp.value);
  const hasOpt = (sel, v) => !!sel && Array.from(sel.options).some(o => o.value !== '__custom__' && o.value === v);
  if (parts.length <= 2 && parts[0] && hasOpt(p, parts[0]) && (!parts[1] || hasOpt(b, parts[1]))) {
    p.value = parts[0];
    if (b) { b.value = parts[1] || ''; b.disabled = false; }
    if (bWrap) bWrap.style.opacity = '1';
    inp.classList.remove('show');
  } else {
    p.value = '__custom__';
    if (b) b.disabled = true;
    if (bWrap) bWrap.style.opacity = '.45';
    inp.classList.add('show');
  }
}

function onAiProviderPreset(sel) {
  const pr = AI_PRESETS[sel.value];
  if (!pr) return;
  syncComboFromValue('ai_base_url', pr.url);
  syncComboFromValue('ai_model', pr.model);
  toast('已填入主模型模板，请补全 API Key 后保存');
}
function onAiBackupPreset(sel) {
  const pr = AI_BACKUP_PRESETS[sel.value];
  if (!pr) return;
  syncComboFromValue('ai_backup_base_url', pr.url);
  syncComboFromValue('ai_backup_model', pr.model);
  toast('已填入备用模型模板');
}
function onPromptPreset(sel) {
  const txt = PROMPT_PRESETS[sel.value];
  if (!txt) return;
  document.getElementById('ai_prompt').value = txt;
  toast('已切换提示词人设模板');
}
function onPlayPreset(sel) {
  if (!sel.value) return;
  document.getElementById('playInput').value = sel.value;
  runPlayground();
}
function quickPlay(q) {
  document.getElementById('playInput').value = q;
  runPlayground();
}

function renderChain(boxId, allKeys, meta, activeList, setter) {
  const box = document.getElementById(boxId);
  box.innerHTML = '';
  const merged = [...activeList, ...allKeys.filter(k => !activeList.includes(k))];
  merged.forEach(k => {
    const enabled = activeList.includes(k);
    const idx = activeList.indexOf(k);
    const row = document.createElement('div');
    row.className = 'chainRow' + (enabled ? '' : ' off');

    const badge = document.createElement('span');
    badge.className = 'chainBadge';
    badge.textContent = enabled ? (idx === 0 ? '首选' : '备选' + idx) : '关闭';

    const lb = document.createElement('span');
    lb.className = 'chainLabel';
    lb.textContent = meta[k] || k;

    const up = document.createElement('button');
    up.className = 'btn ghost mini';
    up.textContent = '↑';
    up.disabled = !enabled || idx === 0;
    up.onclick = () => {
      if (idx > 0) {
        const next = [...activeList];
        [next[idx - 1], next[idx]] = [next[idx], next[idx - 1]];
        setter(next);
        renderChain(boxId, allKeys, meta, next, setter);
      }
    };

    const dn = document.createElement('button');
    dn.className = 'btn ghost mini';
    dn.textContent = '↓';
    dn.disabled = !enabled || idx === activeList.length - 1;
    dn.onclick = () => {
      if (idx >= 0 && idx < activeList.length - 1) {
        const next = [...activeList];
        [next[idx], next[idx + 1]] = [next[idx + 1], next[idx]];
        setter(next);
        renderChain(boxId, allKeys, meta, next, setter);
      }
    };

    const sw = document.createElement('label');
    sw.className = 'sw';
    const cb = document.createElement('input');
    cb.type = 'checkbox';
    cb.checked = enabled;
    cb.onchange = () => {
      let next = [...activeList];
      if (cb.checked) { if (!next.includes(k)) next.push(k); }
      else { next = next.filter(x => x !== k); if (!next.length) next = [k]; }
      setter(next);
      renderChain(boxId, allKeys, meta, next, setter);
    };
    const track = document.createElement('i');
    sw.append(cb, track);

    row.append(badge, lb, up, dn, sw);
    box.appendChild(row);
  });
}

const FIELDS = [
  'asr_mode','asr_timeout_s','asr_require_cjk',
  'doubao_app_id','doubao_token','doubao_asr_resource','doubao_asr_stream',
  'doubao_ime_enable_punc','doubao_ime_app_name','doubao_ime_realtime','doubao_web_asr_stream',
  'sf_base_url','sf_api_key','sf_asr_model',
  'xf_app_id','xf_api_key','xf_api_secret','xf_iat_pace_s','xf_asr_stream',
  'tts_timeout_s','doubao_tts_app_id','doubao_tts_token','doubao_tts_resource','doubao_tts_stream','doubao_voice',
  'doubao_web_tts_voice','doubao_web_tts_format','doubao_web_tts_speed','doubao_web_tts_pitch','doubao_web_tts_stream',
  'edge_voice','edge_tts_stream','xf_voice','xf_tts_stream',
  'local_speech_url','local_asr_engine','local_tts_engine','local_tts_voice','local_tts_format','local_tts_stream','local_timeout_s',
  'nlu_enabled','ai_enabled','ai_stream','ai_base_url','ai_api_key','ai_model',
  'ai_temperature','ai_max_tokens','chat_rounds','ai_prompt',
  'ai_backup_enabled','ai_backup_base_url','ai_backup_api_key','ai_backup_model',
  'allow_header_override'
];

function collectPayload() {
  const p = { asr_chain: curAsrChain, tts_chain: curTtsChain };
  FIELDS.forEach(id => {
    const el = document.getElementById(id);
    if (!el) return;
    p[id] = el.type === 'checkbox' ? el.checked : el.value;
  });
  return p;
}

function applyConfig(c) {
  const comboSet = new Set(COMBO_IDS.map(x => x.id));
  const pairSet = new Set(PAIR_IDS);
  FIELDS.forEach(id => {
    if (c[id] === undefined) return;
    if (comboSet.has(id)) {
      syncComboFromValue(id, c[id]);
    } else if (pairSet.has(id)) {
      syncPairFromValue(id, c[id]);
    } else {
      const el = document.getElementById(id);
      if (!el) return;
      if (el.type === 'checkbox') el.checked = !!c[id];
      else el.value = c[id] === null ? '' : String(c[id]);
    }
  });
  curAsrChain = Array.isArray(c.asr_chain) && c.asr_chain.length ? c.asr_chain : ['doubao', 'sf', 'xf'];
  curTtsChain = Array.isArray(c.tts_chain) && c.tts_chain.length ? c.tts_chain : ['doubao', 'edge', 'xf'];
  renderChain('asrChainBox', ALL_ASR_KEYS, ASR_META, curAsrChain, v => { curAsrChain = v; });
  renderChain('ttsChainBox', ALL_TTS_KEYS, TTS_META, curTtsChain, v => { curTtsChain = v; });
  updateLocalTtsBadge();
}

let _lastLocalProbe = null;
function _streamModeLabel(mode) {
  if (mode === 'native') return '原生流式';
  if (mode === 'sentence') return '分句流式';
  return '非流式';
}
function updateLocalTtsBadge() {
  const badge = document.getElementById('localTtsStreamBadge');
  if (!badge) return;
  const eng = (document.getElementById('local_tts_engine')?.value || 'auto').toLowerCase();
  const cfgPrimary = (_lastLocalProbe && _lastLocalProbe.config && _lastLocalProbe.config.tts_primary) || 'melo';
  const eff = eng === 'auto' ? cfgPrimary : eng;
  if (_lastLocalProbe && _lastLocalProbe.stream_probe && _lastLocalProbe.stream_probe.endpoint_ok === false) {
    badge.className = 'pill warn';
    badge.textContent = '服务端无流式接口（回退 /tts）';
    return;
  }
  if (eff === 'suxin') {
    badge.className = 'pill ok';
    badge.textContent = '支持原生流式';
  } else if (eff === 'melo') {
    badge.className = 'pill ok';
    badge.textContent = '支持分句流式';
  } else {
    badge.className = 'pill warn';
    badge.textContent = '非流式 · 整段输出';
  }
}

async function probeLocalSpeech(btn) {
  const box = document.getElementById('localProbeBox');
  const url = (document.getElementById('local_speech_url')?.value || '').trim();
  if (!url) {
    if (box) box.textContent = '请先填写本地语音模型服务地址（如 http://192.168.1.11:8099）';
    toast('请先填写本地语音服务地址');
    return;
  }
  if (btn) btn.disabled = true;
  if (box) box.textContent = '正在探测 ' + url + ' 的引擎状态与 /tts_stream 流式能力…';
  try {
    const r = await fetch('/api/local_speech/probe', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ url, config: collectPayload(), test_stream: true })
    });
    const d = await r.json();
    if (!r.ok || !d.ok) {
      if (box) box.textContent = '探测失败：' + (d.error || r.status);
      toast('本地模型探测失败');
      return;
    }
    _lastLocalProbe = d;
    updateLocalTtsBadge();
    const dl = document.getElementById('localVoiceList');
    if (dl && d.voices) {
      dl.innerHTML = '';
      const opts = [];
      (d.voices.builtin || []).forEach(v => opts.push(v));
      (d.voices.clones || []).forEach(c => { if (c && c.name) opts.push('clone:' + c.name); });
      opts.forEach(v => { const o = document.createElement('option'); o.value = v; dl.appendChild(o); });
    }
    const asrLines = Object.entries(d.asr_engines || {}).map(([k, v]) =>
      `  ASR ${k}: ${v.loaded ? '已加载' : '未加载'} (${v.mem_est_g || '?'}G) · ${_streamModeLabel(v.stream_mode)}`
    );
    const ttsLines = Object.entries(d.tts_engines || {}).map(([k, v]) =>
      `  TTS ${k}: ${v.loaded ? '已加载' : '按需'} (${v.mem_est_g || '?'}G) · ${_streamModeLabel(v.stream_mode)}`
    );
    const sp = d.stream_probe || {};
    const spLine = sp.endpoint_ok
      ? `流式探测 /tts_stream (${sp.format||'mp3'})：可用 · 实际引擎=${sp.used_engine || '?'} (${_streamModeLabel(sp.stream_mode)}) · 首包=${sp.first_ms}ms / 总计=${sp.total_ms}ms / ${sp.chunks}块`
      : `流式探测 /tts_stream：${sp.note || sp.error || '不可用（自动回退 /tts）'}`;
    if (box) {
      box.textContent = [
        `连接成功 (${d.latency_ms}ms) · 内存 ${d.used_g || '?'}G / ${d.budget_g || '?'}G · 默认 ASR=${(d.config||{}).asr_primary} / TTS=${(d.config||{}).tts_primary}`,
        ...asrLines,
        ...ttsLines,
        spLine
      ].join('\n');
    }
    toast('本地模型探测成功');
  } catch (e) {
    if (box) box.textContent = '探测异常：' + e.message;
  } finally {
    if (btn) btn.disabled = false;
  }
}

async function refreshHealth() {
  const dot = document.getElementById('statusDot');
  try {
    const r = await fetch('/health');
    const d = await r.json();
    const ready = [];
    if (d.doubao_asr) ready.push('豆包');
    if (d.doubao_ime_asr) ready.push('输入法');
    if (d.doubao_web_asr) ready.push('网页');
    if (d.sf_asr) ready.push('硅基');
    if (d.xf_asr) ready.push('讯飞');
    if (d.local_asr) ready.push('本地');
    dot.className = 'dot on';
    document.getElementById('statusBadge').textContent =
      `在线 · ${(d.asr_mode||'race')} [${ready.join('/') || '待配ASR'}]`;
  } catch (e) {
    dot.className = 'dot off';
    document.getElementById('statusBadge').textContent = '离线';
  }
}

async function refreshDoubaoFreeStatus() {
  try {
    const r1 = await fetch('/api/doubao_ime/status');
    const d1 = await r1.json();
    const line1 = document.getElementById('imeStatusLine');
    if (line1) {
      line1.textContent = d1.registered
        ? `已缓存虚拟设备：${d1.device_id} · Token ${d1.has_token ? '已就绪' : '待拉取'}`
        : '尚未注册虚拟设备（首次识别或点测试时将自动免费注册）';
    }
  } catch (e) {}
  try {
    const r2 = await fetch('/api/doubao_web/status');
    const d2 = await r2.json();
    updateWebStatusUI(d2);
  } catch (e) {}
}

function updateWebStatusUI(st) {
  const targets = [
    { badge: 'webStatusBadge', line: 'webStatusLine', lo: 'btnWebLogout' },
    { badge: 'webTtsStatusBadge', line: 'webTtsStatusLine', lo: 'btnWebTtsLogout' }
  ];
  targets.forEach(t => {
    const badge = document.getElementById(t.badge);
    const line = document.getElementById(t.line);
    const lo = document.getElementById(t.lo);
    if (st && st.logged) {
      if (badge) { badge.className = 'pill ok'; badge.textContent = st.nickname ? ('已登录：' + st.nickname) : '已登录'; }
      if (line) line.textContent = `账号已绑定（${st.cookie_count || 0} 个 Cookie · ASR 与 TTS 共用）`;
      if (lo) lo.style.display = '';
    } else {
      if (badge) { badge.className = 'pill warn'; badge.textContent = '未登录'; }
      if (line) line.textContent = '尚未绑定豆包网页账号，请点击「登录豆包账号」（ASR/TTS 共享同一登录态）。';
      if (lo) lo.style.display = 'none';
    }
  });
}

let _pendingPollTimer = null;
let _qrPollTimer = null;
let _qrCountdownTimer = null;
let _qrFlowId = '';
let _qrFlowExpireAt = 0;
let _qrActiveTab = 'qr';
const DOUBAO_LOGIN_PAGE_URL = 'https://www.doubao.com/chat/?from=r1gw';

function copyText(text, okMsg) {
  const done = () => toast(okMsg || ('已复制：' + text));
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText(text).then(done).catch(() => _fallbackCopy(text, done));
  } else {
    _fallbackCopy(text, done);
  }
}
function _fallbackCopy(text, cb) {
  const ta = document.createElement('textarea');
  ta.value = text; ta.style.position = 'fixed'; ta.style.opacity = '0';
  document.body.appendChild(ta); ta.select();
  try { document.execCommand('copy'); } catch (e) {}
  document.body.removeChild(ta);
  if (cb) cb();
}

function stopPendingPoll() {
  if (_pendingPollTimer) { clearTimeout(_pendingPollTimer); _pendingPollTimer = null; }
}

function stopDoubaoQrTimers() {
  if (_qrPollTimer) { clearTimeout(_qrPollTimer); _qrPollTimer = null; }
  if (_qrCountdownTimer) { clearInterval(_qrCountdownTimer); _qrCountdownTimer = null; }
}

function cancelDoubaoQrFlow() {
  stopDoubaoQrTimers();
  const fid = _qrFlowId;
  _qrFlowId = '';
  _qrFlowExpireAt = 0;
  if (fid) {
    fetch('/api/doubao_web/qr?flow_id=' + encodeURIComponent(fid), { method: 'DELETE' }).catch(() => {});
  }
}

function renderDoubaoQrImage(dataUrl, placeholderText) {
  const frame = document.getElementById('doubaoQrFrame');
  if (!frame) return;
  frame.textContent = '';
  if (dataUrl) {
    const img = document.createElement('img');
    img.src = dataUrl;
    img.alt = '豆包扫码登录二维码';
    frame.appendChild(img);
  } else {
    const sp = document.createElement('span');
    sp.textContent = placeholderText || '暂无二维码';
    frame.appendChild(sp);
  }
}

function updateDoubaoQrCountdown() {
  const el = document.getElementById('doubaoQrTimer');
  if (!el) return;
  if (!_qrFlowExpireAt) { el.textContent = ''; return; }
  const left = Math.max(0, Math.floor(_qrFlowExpireAt - Date.now() / 1000));
  if (left <= 0) {
    el.textContent = '会话已过期';
    return;
  }
  const mm = String(Math.floor(left / 60)).padStart(2, '0');
  const ss = String(left % 60).padStart(2, '0');
  el.textContent = '剩余 ' + mm + ':' + ss;
}

async function startDoubaoQrLogin() {
  cancelDoubaoQrFlow();
  const pill = document.getElementById('doubaoQrPill');
  const msg = document.getElementById('doubaoQrMsg');
  const btn = document.getElementById('btnQrRefresh');
  if (pill) { pill.className = 'pill warn'; pill.textContent = '申请中'; }
  if (msg) msg.textContent = '正在向豆包官方 Passport 申请登录二维码…';
  renderDoubaoQrImage('', '正在加载二维码…');
  if (btn) btn.disabled = true;
  try {
    const r = await fetch('/api/doubao_web/qr/start', { method: 'POST', cache: 'no-store' });
    const d = await r.json();
    if (!r.ok || !d.ok) throw new Error(d.error || ('HTTP ' + r.status));
    const modal = document.getElementById('doubaoLoginModal');
    if (!modal || !modal.classList.contains('show') || _qrActiveTab !== 'qr') {
      if (d.flow_id) fetch('/api/doubao_web/qr?flow_id=' + encodeURIComponent(d.flow_id), { method: 'DELETE' }).catch(() => {});
      return;
    }
    _qrFlowId = d.flow_id || '';
    _qrFlowExpireAt = Number(d.flow_expire_at || 0);
    renderDoubaoQrImage(d.qr_data_url || '', '二维码加载失败');
    if (pill) { pill.className = 'pill warn'; pill.textContent = '等待扫码'; }
    if (msg) msg.textContent = d.message || '请使用手机「豆包 App」扫一扫上方二维码并在手机端确认登录。';
    updateDoubaoQrCountdown();
    _qrCountdownTimer = setInterval(updateDoubaoQrCountdown, 1000);
    _qrPollTimer = setTimeout(() => pollDoubaoQrLogin(_qrFlowId), 1500);
  } catch (e) {
    if (pill) { pill.className = 'pill err'; pill.textContent = '获取失败'; }
    if (msg) msg.textContent = '获取二维码失败：' + e.message + '。可重试或切换至「扩展同步（备选）」。';
    renderDoubaoQrImage('', '获取失败');
  } finally {
    if (btn) btn.disabled = false;
  }
}

async function pollDoubaoQrLogin(flowId) {
  const modal = document.getElementById('doubaoLoginModal');
  if (!modal || !modal.classList.contains('show') || _qrActiveTab !== 'qr' || !flowId || flowId !== _qrFlowId) return;
  const pill = document.getElementById('doubaoQrPill');
  const msg = document.getElementById('doubaoQrMsg');
  try {
    const r = await fetch('/api/doubao_web/qr/poll?flow_id=' + encodeURIComponent(flowId), { cache: 'no-store' });
    const d = await r.json();
    if (flowId !== _qrFlowId) return;
    if (!r.ok || !d.ok) throw new Error(d.error || ('HTTP ' + r.status));
    if (d.qr_data_url && d.refreshed) {
      renderDoubaoQrImage(d.qr_data_url, '');
      toast('豆包二维码已自动刷新');
    }
    if (d.flow_expire_at) _qrFlowExpireAt = Number(d.flow_expire_at);
    if (d.status === 'scanned') {
      if (pill) { pill.className = 'pill ok'; pill.textContent = '已扫码'; }
      if (msg) msg.textContent = d.message || '已扫码，请在手机豆包 App 中点击确认登录…';
    } else if (d.status === 'success') {
      stopDoubaoQrTimers();
      _qrFlowId = '';
      if (pill) { pill.className = 'pill ok'; pill.textContent = '登录成功'; }
      const nick = (d.session && d.session.nickname) ? ('：' + d.session.nickname) : '';
      if (msg) msg.textContent = '登录成功' + nick + '（ASR 与 TTS 已共享保存）';
      if (d.session) updateWebStatusUI(d.session);
      toast('豆包扫码登录成功' + nick);
      await refreshHealth();
      setTimeout(() => closeDoubaoLoginGuide(), 900);
      return;
    } else if (d.status === 'error') {
      stopDoubaoQrTimers();
      _qrFlowId = '';
      if (pill) { pill.className = 'pill err'; pill.textContent = '已中止'; }
      if (msg) msg.textContent = (d.message || '扫码登录失败') + '。可点击「重新生成二维码」或改用扩展同步。';
      return;
    } else {
      if (pill) { pill.className = 'pill warn'; pill.textContent = '等待扫码'; }
      if (msg && d.message) msg.textContent = d.message;
    }
  } catch (e) {
    if (msg) msg.textContent = '状态轮询波动：' + e.message;
  }
  if (flowId === _qrFlowId && modal.classList.contains('show') && _qrActiveTab === 'qr') {
    _qrPollTimer = setTimeout(() => pollDoubaoQrLogin(flowId), 1800);
  }
}

function switchDoubaoLoginTab(tab) {
  _qrActiveTab = (tab === 'ext') ? 'ext' : 'qr';
  const tQr = document.getElementById('tabDoubaoQr');
  const tExt = document.getElementById('tabDoubaoExt');
  const pQr = document.getElementById('paneDoubaoQr');
  const pExt = document.getElementById('paneDoubaoExt');
  if (tQr) tQr.classList.toggle('active', _qrActiveTab === 'qr');
  if (tExt) tExt.classList.toggle('active', _qrActiveTab === 'ext');
  if (pQr) pQr.style.display = _qrActiveTab === 'qr' ? '' : 'none';
  if (pExt) pExt.style.display = _qrActiveTab === 'ext' ? '' : 'none';
  if (_qrActiveTab === 'qr') {
    stopPendingPoll();
    startDoubaoQrLogin();
  } else {
    cancelDoubaoQrFlow();
    pollPendingCookie(true);
  }
}

function jumpToDoubaoImport() {
  closeDoubaoLoginGuide();
  const asrTab = document.querySelector('#tabs .tab[data-tab="asr"]');
  if (asrTab && !asrTab.classList.contains('on')) asrTab.click();
  const det = document.getElementById('webImportDetails');
  if (det) {
    det.open = true;
    det.scrollIntoView({ behavior: 'smooth', block: 'center' });
    const inp = document.getElementById('webCookieInput');
    if (inp) setTimeout(() => inp.focus(), 250);
  }
}

function openDoubaoLoginGuide(mode) {
  const modal = document.getElementById('doubaoLoginModal');
  const orig = document.getElementById('extGatewayOrigin');
  if (orig) orig.textContent = location.origin;
  const out = document.getElementById('out-web-apply');
  if (out) { out.textContent = ''; out.className = 'hint'; }
  modal.classList.add('show');
  switchDoubaoLoginTab(mode === 'ext' ? 'ext' : 'qr');
}

function closeDoubaoLoginGuide() {
  stopPendingPoll();
  cancelDoubaoQrFlow();
  const modal = document.getElementById('doubaoLoginModal');
  if (modal) modal.classList.remove('show');
}

function openDoubaoOfficialPage() {
  window.open(DOUBAO_LOGIN_PAGE_URL, '_blank', 'noopener');
  toast('已打开豆包登录页，完成后扩展会自动回填 Cookie');
}

function renderPendingCookie(d) {
  const pill = document.getElementById('pendingCookiePill');
  const msg = document.getElementById('pendingCookieMsg');
  const btnApply = document.getElementById('btnApplyPending');
  const btnClear = document.getElementById('btnClearPending');
  if (!pill || !msg || !btnApply || !btnClear) return;

  if (d && d.has_pending) {
    const miss = d.missing_required || [];
    const ts = d.updated_at ? new Date(d.updated_at * 1000).toLocaleTimeString('zh-CN', { hour12: false }) : '';
    const keys = (d.present_keys || []).join(', ');
    if (miss.length === 0) {
      pill.className = 'pill ok';
      pill.textContent = '已检测到 Cookie';
      msg.textContent = '';
      const addText = (t) => msg.appendChild(document.createTextNode(t));
      const addTag = (tag, t) => { const el = document.createElement(tag); el.textContent = t; msg.appendChild(el); };
      addText('已收到来自 ');
      addTag('b', d.source || 'extension');
      addText(' 的完整登录态（共 ');
      addTag('b', String(d.cookie_count || 0));
      addText(' 个 Cookie · 关键项：');
      addTag('code', keys || 'sessionid, sid_guard, uid_tt');
      addText((ts ? ' · ' + ts : '') + '）。请点击下方「保存并生效」。');
      btnApply.disabled = false;
    } else {
      pill.className = 'pill warn';
      pill.textContent = 'Cookie 不完整';
      msg.textContent = '缺少关键字段：' + miss.join(', ') + '，请在豆包页面确认已完成登录后再试。';
      btnApply.disabled = true;
    }
    btnClear.style.display = '';
  } else {
    pill.className = 'pill warn';
    pill.textContent = '等待回填';
    msg.textContent = '尚未收到扩展回填的 Cookie。请确认已加载同步扩展并在豆包页面完成登录（扩展图标亮绿 OK 后这里会自动更新）。';
    btnApply.disabled = true;
    btnClear.style.display = 'none';
  }
}

async function pollPendingCookie(immediate) {
  stopPendingPoll();
  const modal = document.getElementById('doubaoLoginModal');
  if (!modal || !modal.classList.contains('show')) return;
  try {
    const r = await fetch('/api/doubao_web/pending_cookie', { cache: 'no-store' });
    const d = await r.json();
    if (r.ok && d.ok) renderPendingCookie(d);
  } catch (e) {}
  if (modal.classList.contains('show')) {
    _pendingPollTimer = setTimeout(() => pollPendingCookie(false), immediate ? 1500 : 2000);
  }
}

async function clearPendingCookie() {
  try {
    const r = await fetch('/api/doubao_web/pending_cookie', { method: 'DELETE' });
    const d = await r.json();
    if (r.ok && d.ok) {
      renderPendingCookie(d);
      toast('已清除暂存 Cookie');
    }
  } catch (e) {
    toast('清除失败：' + e.message);
  }
}

async function applyPendingCookie(btn) {
  const out = document.getElementById('out-web-apply');
  btn.disabled = true;
  if (out) { out.textContent = '正在校验并保存…'; out.className = 'hint'; }
  try {
    const r = await fetch('/api/doubao_web/pending_cookie/apply', { method: 'POST' });
    const d = await r.json();
    if (!r.ok || !d.ok) throw new Error(d.error || '保存失败');
    updateWebStatusUI(d.session);
    const msg = '保存成功' + (d.session && d.session.nickname ? ('：' + d.session.nickname) : '');
    if (out) { out.textContent = msg; out.className = 'hint ok'; }
    toast(msg + '（ASR/TTS 已同步就绪）');
    await refreshHealth();
    setTimeout(() => closeDoubaoLoginGuide(), 900);
  } catch (e) {
    if (out) { out.textContent = '失败：' + e.message; out.className = 'hint err'; }
    btn.disabled = false;
  }
}

document.addEventListener('keydown', (e) => {
  if (e.key === 'Escape') closeDoubaoLoginGuide();
});
async function logoutWeb() {
  try {
    const r = await fetch('/api/doubao_web/logout', { method: 'POST' });
    if (!r.ok) throw new Error('HTTP ' + r.status);
    updateWebStatusUI({ logged: false });
    toast('已退出豆包网页账号');
    await refreshHealth();
  } catch (e) {
    toast('退出失败：' + e.message);
  }
}
async function importWebCookie(btn) {
  const out = document.getElementById('out-web-import');
  const raw = (document.getElementById('webCookieInput').value || '').trim();
  if (!raw) { out.textContent = '请先粘贴 Cookie 或 JSON'; out.className = 'hint err'; return; }
  btn.disabled = true; out.textContent = '正在校验并保存…'; out.className = 'hint';
  try {
    const r = await fetch('/api/doubao_web/import', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ raw })
    });
    const d = await r.json();
    if (!r.ok || !d.ok) throw new Error(d.error || '导入失败');
    updateWebStatusUI(d.session);
    document.getElementById('webCookieInput').value = '';
    out.textContent = '导入成功' + (d.session && d.session.nickname ? ('：' + d.session.nickname) : '');
    out.className = 'hint ok';
    await refreshHealth();
  } catch (e) {
    out.textContent = '导入失败：' + e.message; out.className = 'hint err';
  } finally { btn.disabled = false; }
}
async function resetImeCreds(btn) {
  const out = document.getElementById('out-asr-doubao_ime');
  btn.disabled = true; out.textContent = '正在重新注册虚拟设备…'; out.className = 'hint';
  try {
    const r = await fetch('/api/doubao_ime/reset', { method: 'POST' });
    const d = await r.json();
    if (!r.ok || !d.ok) throw new Error(d.error || '注册失败');
    out.textContent = `已重置设备：${d.device_id}`; out.className = 'hint ok';
    await refreshDoubaoFreeStatus();
  } catch (e) {
    out.textContent = '失败：' + e.message; out.className = 'hint err';
  } finally { btn.disabled = false; }
}

let _cfgLoaded = false;
let _prevPreviewUrl = '';
async function loadAll() {
  const st = document.getElementById('saveState');
  try {
    const r = await fetch('/api/config');
    const d = await r.json();
    if (!r.ok || !d.ok) throw new Error(d.error || ('HTTP ' + r.status));
    applyConfig(d.config || {});
    _cfgLoaded = true;
    await refreshHealth();
    await refreshDoubaoFreeStatus();
  } catch (e) {
    _cfgLoaded = false;
    st.textContent = '配置加载失败（已禁止保存以免覆盖）：' + e.message;
    st.className = 'hint err';
    toast('配置加载失败，请刷新页面重试');
  }
}

async function saveAll() {
  const st = document.getElementById('saveState');
  if (!_cfgLoaded) {
    st.textContent = '当前未成功加载配置，已阻止覆盖保存，请先刷新页面';
    st.className = 'hint err';
    toast('请先刷新成功加载配置');
    return;
  }
  st.textContent = '正在保存…'; st.className = 'hint';
  try {
    const r = await fetch('/api/config', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(collectPayload())
    });
    const d = await r.json();
    if (!r.ok || !d.ok) throw new Error(d.error || '保存失败');
    applyConfig(d.config);
    st.textContent = '已保存到 /data/gateway_config.json 并实时生效';
    st.className = 'hint ok';
    toast('网关配置已保存并生效');
    await refreshHealth();
  } catch (e) {
    st.textContent = '保存失败：' + e.message;
    st.className = 'hint err';
    toast('保存失败：' + e.message);
  }
}

async function testAsr(eng, btn) {
  const out = document.getElementById('out-asr-' + eng);
  out.textContent = '正在探测建连与鉴权…'; out.className = 'hint';
  btn.disabled = true;
  try {
    const r = await fetch('/api/test/asr', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ engine: eng, config: collectPayload() })
    });
    const d = await r.json();
    out.textContent = (d.ok ? '可用：' : '失败：') + (d.note || d.error || '') + (d.latency_ms ? ` (${d.latency_ms}ms)` : '');
    out.className = 'hint ' + (d.ok ? 'ok' : 'err');
  } catch (e) {
    out.textContent = '请求异常：' + e.message; out.className = 'hint err';
  } finally { btn.disabled = false; }
}

async function previewTts(eng, btn) {
  const out = document.getElementById('out-tts-' + eng);
  out.textContent = '正在合成试听音频…'; out.className = 'hint';
  btn.disabled = true;
  try {
    const r = await fetch('/api/test/tts', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ engine: eng, text: '你好，这是 R1 语音网关实时合成试听测试。', config: collectPayload() })
    });
    if (!r.ok) {
      const err = await r.json().catch(() => ({}));
      throw new Error(err.error || ('HTTP ' + r.status));
    }
    const blob = await r.blob();
    const audio = document.getElementById('previewAudio');
    if (_prevPreviewUrl) { try { URL.revokeObjectURL(_prevPreviewUrl); } catch (_) {} }
    _prevPreviewUrl = URL.createObjectURL(blob);
    audio.src = _prevPreviewUrl;
    audio.style.display = 'block';
    audio.play().catch(() => {});
    out.textContent = `合成成功 (${blob.size} B)`; out.className = 'hint ok';
  } catch (e) {
    out.textContent = '试听失败：' + e.message; out.className = 'hint err';
  } finally { btn.disabled = false; }
}

async function testLlm(role, btn) {
  const out = document.getElementById('out-llm-' + role);
  out.textContent = '正在请求大模型…'; out.className = 'hint';
  btn.disabled = true;
  try {
    const r = await fetch('/api/test/llm', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ role, config: collectPayload() })
    });
    const d = await r.json();
    out.textContent = (d.ok ? `连通成功（回复：${d.reply}）` : `失败：${d.error}`) + (d.latency_ms ? ` (${d.latency_ms}ms)` : '');
    out.className = 'hint ' + (d.ok ? 'ok' : 'err');
  } catch (e) {
    out.textContent = '请求异常：' + e.message; out.className = 'hint err';
  } finally { btn.disabled = false; }
}

async function runPlayground() {
  const text = (document.getElementById('playInput').value || '').trim();
  if (!text) return;
  const out = document.getElementById('playOut');
  out.textContent = '执行中…';
  try {
    const r = await fetch('/api/test/nlu', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({
        text,
        has_ha: !!document.getElementById('sim_has_ha').checked,
        has_weather: !!document.getElementById('sim_has_weather').checked,
        config: collectPayload()
      })
    });
    const d = await r.json();
    out.textContent = JSON.stringify(d, null, 2);
  } catch (e) {
    out.textContent = '请求失败：' + e.message;
  }
}

loadAll();
</script>
</body>
</html>
"""
