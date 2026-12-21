"""动态生成预填当前网关地址的 Chrome / Edge MV3 扩展包，用于安全同步豆包登录 Cookie。

说明：
- 用户在真实浏览器中打开豆包官方页面并登录（扫码/手机号/抖音均可）；
- 扩展通过 `chrome.cookies` 读取当前浏览器中 doubao.com 的登录态（含 HttpOnly 的 sessionid/sid_guard/uid_tt），
  并回填至网关 `/api/doubao_web/pending_cookie` 暂存区；
- 不会绕过豆包任何安全校验，也不会在用户点击“保存并生效”前覆盖现有会话。
"""
import io
import json
import zipfile
from urllib.parse import urlparse

DOUBAO_LOGIN_URL = "https://www.doubao.com/chat/?from=r1gw"
EXT_VERSION = "1.0.1"


def normalize_gateway_url(raw_url: str) -> str:
    s = (raw_url or "").strip().rstrip("/")
    if not s:
        raise ValueError("网关地址不能为空")
    u = urlparse(s)
    if u.scheme not in ("http", "https") or not u.netloc:
        raise ValueError(f"无效的网关地址: {raw_url!r}")
    return f"{u.scheme}://{u.netloc}"


def _build_background_js() -> str:
    return """/* R1 豆包 Cookie 同步助手 - MV3 Service Worker */
const DOUBAO_LOGIN_URL = 'https://www.doubao.com/chat/?from=r1gw';
const REQUIRED_GROUPS = [
  ['sessionid', 'sessionid_ss'],
  ['sid_guard', 'sid_tt'],
  ['uid_tt', 'uid_tt_ss']
];
const WATCH_COOKIES = [
  'sessionid', 'sessionid_ss', 'sid_guard', 'sid_tt', 'uid_tt', 'uid_tt_ss', 'ttwid'
];

let _debounceTimer = null;
let _syncing = false;

function normUrl(u) {
  return String(u || '').trim().replace(/\\/+$/, '');
}

async function loadBundledConfig() {
  try {
    const resp = await fetch(chrome.runtime.getURL('config.json'));
    if (!resp.ok) return {};
    return await resp.json();
  } catch (e) {
    return {};
  }
}

async function getGatewayUrl() {
  const st = await chrome.storage.local.get(['gatewayUrl']);
  const cur = normUrl(st.gatewayUrl);
  if (cur) return cur;
  const cfg = await loadBundledConfig();
  const seeded = normUrl(cfg.gateway_url);
  if (seeded) {
    await chrome.storage.local.set({ gatewayUrl: seeded });
  }
  return seeded;
}

async function seedConfig(overwrite) {
  const cfg = await loadBundledConfig();
  const seeded = normUrl(cfg.gateway_url);
  if (!seeded) return;
  const st = await chrome.storage.local.get(['gatewayUrl']);
  if (overwrite || !normUrl(st.gatewayUrl)) {
    await chrome.storage.local.set({ gatewayUrl: seeded });
  }
}

function setBadge(text, color) {
  try {
    chrome.action.setBadgeText({ text: text || '' });
    if (color) chrome.action.setBadgeBackgroundColor({ color });
  } catch (e) {}
}

async function setStatus(patch) {
  await chrome.storage.local.set(patch);
}

async function _safeGetAll(query) {
  try {
    return (await chrome.cookies.getAll(query)) || [];
  } catch (e) {
    return [];
  }
}

async function readDoubaoCookies() {
  const map = new Map();
  const storeIds = new Set();
  try {
    const stores = await chrome.cookies.getAllCookieStores();
    for (const s of (stores || [])) {
      if (s && s.id) storeIds.add(s.id);
    }
  } catch (e) {}
  if (storeIds.size === 0) storeIds.add(undefined);

  // 优先查询默认 store，再合并其他可用 store（例如 Edge 工作区/隐私窗口）
  const orderedStores = Array.from(storeIds);
  const queries = [];
  for (const sid of orderedStores) {
    const base = sid ? { storeId: sid } : {};
    queries.push({ ...base, domain: 'doubao.com' });
    queries.push({ ...base, domain: '.doubao.com' });
    queries.push({ ...base, url: 'https://www.doubao.com/' });
    queries.push({ ...base, url: 'http://www.doubao.com/' });
    queries.push({ ...base, url: 'https://doubao.com/' });
    queries.push({ ...base, url: 'http://doubao.com/' });
  }
  const results = await Promise.all(queries.map(_safeGetAll));
  for (const arr of results) {
    for (const c of arr) {
      if (c && c.name && c.value && !map.has(c.name)) {
        map.set(c.name, c.value);
      }
    }
  }
  // 兼容 Chrome 119+ 分区 Cookie（CHIPS）
  try {
    const partArr = await chrome.cookies.getAll({ domain: 'doubao.com', partitionKey: {} });
    for (const c of (partArr || [])) {
      if (c && c.name && c.value && !map.has(c.name)) {
        map.set(c.name, c.value);
      }
    }
  } catch (e) {}
  return map;
}

function getMissingGroups(map) {
  const miss = [];
  for (const grp of REQUIRED_GROUPS) {
    if (!grp.some(k => map.has(k))) {
      miss.push(grp[0]);
    }
  }
  return miss;
}

function computeHash(cookieHeader) {
  let h = 2166136261;
  for (let i = 0; i < cookieHeader.length; i++) {
    h ^= cookieHeader.charCodeAt(i);
    h = Math.imul(h, 16777619);
  }
  return (h >>> 0).toString(16) + ':' + cookieHeader.length;
}

async function syncCookies(force) {
  if (_syncing) return { ok: false, error: '正在同步中，请稍候' };
  _syncing = true;
  try {
    const gw = await getGatewayUrl();
    if (!gw) {
      await setStatus({ lastState: 'error', lastError: '未配置网关地址', lastCheckAt: Date.now() });
      setBadge('!', '#FF453A');
      return { ok: false, error: '未配置网关地址' };
    }
    const map = await readDoubaoCookies();
    const missing = getMissingGroups(map);
    const foundKeys = Array.from(map.keys()).sort();
    if (missing.length > 0) {
      await setStatus({
        lastState: 'waiting',
        missingKeys: missing,
        foundKeys,
        lastCookieCount: map.size,
        lastError: '',
        lastCheckAt: Date.now()
      });
      setBadge('', '');
      return {
        ok: false,
        waiting: true,
        missing,
        foundKeys,
        cookie_count: map.size,
        error: '尚未检测到完整登录 Cookie，缺少：' + missing.join(', ')
      };
    }
    const pairs = Array.from(map.entries()).sort((a, b) => a[0].localeCompare(b[0]));
    const cookieHeader = pairs.map(([k, v]) => k + '=' + v).join('; ');
    const hash = computeHash(cookieHeader);
    const st = await chrome.storage.local.get(['lastHash', 'lastState']);
    if (!force && st.lastHash === hash && st.lastState === 'synced') {
      return { ok: true, skipped: true, cookie_count: pairs.length };
    }
    const resp = await fetch(gw + '/api/doubao_web/pending_cookie', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ cookie: cookieHeader, source: 'extension' })
    });
    let data = {};
    try { data = await resp.json(); } catch (e) {}
    if (!resp.ok || !data.ok) {
      const msg = data.error || ('HTTP ' + resp.status);
      await setStatus({ lastState: 'error', lastError: msg, lastCheckAt: Date.now() });
      setBadge('!', '#FF453A');
      return { ok: false, error: msg };
    }
    await setStatus({
      lastState: 'synced',
      lastHash: hash,
      lastSyncAt: Date.now(),
      lastCheckAt: Date.now(),
      lastCookieCount: data.cookie_count || pairs.length,
      missingKeys: [],
      foundKeys,
      lastError: ''
    });
    setBadge('OK', '#34C759');
    return { ok: true, cookie_count: data.cookie_count || pairs.length };
  } catch (e) {
    const msg = (e && e.message) ? e.message : String(e);
    await setStatus({ lastState: 'error', lastError: msg, lastCheckAt: Date.now() });
    setBadge('!', '#FF453A');
    return { ok: false, error: msg };
  } finally {
    _syncing = false;
  }
}

function scheduleSync(force) {
  if (_debounceTimer) clearTimeout(_debounceTimer);
  _debounceTimer = setTimeout(() => {
    _debounceTimer = null;
    syncCookies(!!force);
  }, 1200);
}

chrome.runtime.onInstalled.addListener(() => {
  seedConfig(true);
});

chrome.runtime.onStartup.addListener(() => {
  seedConfig(false);
});

chrome.cookies.onChanged.addListener((info) => {
  if (!info || info.removed || !info.cookie) return;
  const dom = String(info.cookie.domain || '').toLowerCase();
  if (!dom.includes('doubao.com')) return;
  if (!WATCH_COOKIES.includes(info.cookie.name)) return;
  scheduleSync(false);
});

chrome.tabs.onUpdated.addListener((tabId, changeInfo, tab) => {
  if (changeInfo.status !== 'complete' || !tab || !tab.url) return;
  const u = String(tab.url);
  if (u.startsWith('https://www.doubao.com/') && u.includes('from=r1gw')) {
    scheduleSync(true);
  }
});

chrome.runtime.onMessage.addListener((msg, sender, sendResponse) => {
  if (!msg || !msg.type) return false;
  (async () => {
    if (msg.type === 'getState') {
      const gw = await getGatewayUrl();
      const st = await chrome.storage.local.get([
        'lastState', 'lastSyncAt', 'lastCheckAt', 'lastCookieCount', 'missingKeys', 'foundKeys', 'lastError'
      ]);
      sendResponse({ ok: true, gatewayUrl: gw, version: '1.0.1', ...st });
    } else if (msg.type === 'setGatewayUrl') {
      const gw = normUrl(msg.gatewayUrl);
      if (!/^https?:\\/\\/[^/]+/i.test(gw)) {
        sendResponse({ ok: false, error: '请输入有效的 http:// 或 https:// 网关地址' });
        return;
      }
      await chrome.storage.local.set({ gatewayUrl: gw, lastHash: '' });
      sendResponse({ ok: true, gatewayUrl: gw });
    } else if (msg.type === 'syncNow') {
      const res = await syncCookies(true);
      sendResponse(res);
    } else if (msg.type === 'openDoubao') {
      await chrome.tabs.create({ url: DOUBAO_LOGIN_URL });
      sendResponse({ ok: true });
    } else {
      sendResponse({ ok: false, error: 'unknown message' });
    }
  })();
  return true;
});
"""


def _build_popup_html() -> str:
    return """<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<title>R1 豆包 Cookie 同步助手</title>
<style>
  body {
    width: 310px; margin: 0; padding: 14px;
    font-family: -apple-system, "Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif;
    font-size: 13px; color: #1c2430; background: #f6f8fb;
  }
  h1 { font-size: 14px; margin: 0 0 8px; }
  label { display: block; font-size: 11px; color: #64748b; margin-bottom: 4px; }
  input {
    width: 100%; box-sizing: border-box; padding: 7px 9px; border-radius: 8px;
    border: 1px solid #cbd5e1; background: #fff; font-size: 12px;
  }
  .row { display: flex; gap: 8px; margin-top: 8px; }
  button {
    flex: 1; border: 0; border-radius: 8px; padding: 8px 10px; font-size: 12px;
    cursor: pointer; font-weight: 500;
  }
  .pri { background: #2563eb; color: #fff; }
  .sec { background: #e2e8f0; color: #1e293b; }
  button:disabled { opacity: .5; cursor: not-allowed; }
  .box {
    margin-top: 10px; padding: 9px 10px; border-radius: 8px;
    background: #fff; border: 1px solid #e2e8f0; font-size: 12px; line-height: 1.5;
  }
  .ok { color: #16a34a; }
  .warn { color: #d97706; }
  .err { color: #dc2626; }
</style>
</head>
<body>
  <h1>R1 豆包 Cookie 同步助手 <span style="font-size:11px;font-weight:400;color:#64748b;">v1.0.1</span></h1>
  <label for="gwUrl">R1 网关地址（已自动预填）</label>
  <input id="gwUrl" type="text" placeholder="http://192.168.1.12:8090" />
  <div class="row">
    <button class="sec" id="btnSaveUrl">保存地址</button>
    <button class="sec" id="btnOpen">打开豆包登录</button>
  </div>
  <div class="row">
    <button class="pri" id="btnSync">立即提取并回填</button>
  </div>
  <div class="box" id="statusBox">正在读取状态…</div>
  <script src="popup.js"></script>
</body>
</html>
"""


def _build_popup_js() -> str:
    return """const gwInput = document.getElementById('gwUrl');
const statusBox = document.getElementById('statusBox');
const btnSync = document.getElementById('btnSync');
const btnSaveUrl = document.getElementById('btnSaveUrl');
const btnOpen = document.getElementById('btnOpen');

function fmtTime(ts) {
  if (!ts) return '';
  const d = new Date(ts);
  return d.toLocaleTimeString('zh-CN', { hour12: false });
}

function setMsg(parts) {
  statusBox.textContent = '';
  for (const p of parts) {
    if (typeof p === 'string') {
      statusBox.appendChild(document.createTextNode(p));
    } else if (p.br) {
      statusBox.appendChild(document.createElement('br'));
    } else {
      const el = document.createElement('span');
      if (p.cls) el.className = p.cls;
      el.textContent = p.text;
      statusBox.appendChild(el);
    }
  }
}

function renderState(st) {
  if (st && st.gatewayUrl && document.activeElement !== gwInput) {
    gwInput.value = st.gatewayUrl;
  }
  statusBox.className = 'box';
  if (!st || !st.lastState) {
    setMsg(['等待登录豆包官网。登录后将自动回填 Cookie 至网关，请在网关页面点击「保存并生效」。']);
    return;
  }
  if (st.lastState === 'synced') {
    setMsg([
      { cls: 'ok', text: '已回填至网关' },
      '（' + (st.lastCookieCount || 0) + ' 个 Cookie · ' + fmtTime(st.lastSyncAt) + '）',
      { br: true },
      '请回到网关弹窗点击「保存并生效」。'
    ]);
  } else if (st.lastState === 'waiting') {
    const miss = (st.missingKeys || []).join(', ');
    const found = st.foundKeys || [];
    const parts = [
      { cls: 'warn', text: '未检测到完整登录 Cookie' },
      miss ? ('（缺少：' + miss + '）') : '',
      { br: true }
    ];
    if (found.length > 0) {
      parts.push('已读到 ' + found.length + ' 个 Cookie 名称：' + found.slice(0, 12).join(', ') + (found.length > 12 ? '…' : ''));
    } else {
      parts.push('当前未读到任何 doubao.com Cookie（请确认已在本浏览器登录，且扩展已重新加载）。');
    }
    setMsg(parts);
  } else {
    setMsg([{ cls: 'err', text: '回填失败：' }, st.lastError || '未知错误']);
  }
}

function refresh() {
  chrome.runtime.sendMessage({ type: 'getState' }, (res) => {
    if (res && res.ok) renderState(res);
  });
}

btnSaveUrl.addEventListener('click', () => {
  chrome.runtime.sendMessage({ type: 'setGatewayUrl', gatewayUrl: gwInput.value }, (res) => {
    if (res && res.ok) {
      setMsg([{ cls: 'ok', text: '网关地址已保存：' }, res.gatewayUrl]);
    } else {
      setMsg([{ cls: 'err', text: (res && res.error) || '保存失败' }]);
    }
  });
});

btnOpen.addEventListener('click', () => {
  chrome.runtime.sendMessage({ type: 'openDoubao' });
});

btnSync.addEventListener('click', () => {
  btnSync.disabled = true;
  statusBox.textContent = '正在读取 doubao.com Cookie 并回填…';
  chrome.runtime.sendMessage({ type: 'syncNow' }, (res) => {
    btnSync.disabled = false;
    if (res && res.ok) {
      refresh();
    } else if (res && res.waiting) {
      renderState({
        lastState: 'waiting',
        missingKeys: res.missing || [],
        foundKeys: res.foundKeys || []
      });
    } else {
      setMsg([{ cls: 'err', text: (res && res.error) || '回填失败' }]);
    }
  });
});

refresh();
"""


def _build_readme_txt(gw_url: str) -> str:
    return (
        "R1 豆包 Cookie 同步助手（Chrome / Edge 扩展）\n"
        "=============================================\n\n"
        f"已预填网关地址：{gw_url}\n\n"
        "首次安装步骤（只需一次，安装过可跳过）：\n"
        "1. 解压本 zip 到任意本地文件夹（安装后请勿删除该文件夹）；\n"
        "2. 在浏览器地址栏打开：\n"
        "   - Chrome：chrome://extensions\n"
        "   - Edge：edge://extensions\n"
        "3. 开启右上角（或左侧）的「开发者模式」；\n"
        "4. 点击「加载已解压的扩展程序」，选择刚解压出来的文件夹即可。\n\n"
        "使用方法：\n"
        "1. 回到 R1 网关 WebUI，点击「登录豆包账号」→「打开豆包登录页」；\n"
        "2. 在豆包官方页面完成登录（扫码首选，手机号/抖音均可）；\n"
        "3. 扩展会自动读取登录 Cookie 并回填至网关暂存区（图标亮绿 OK）；\n"
        "4. 回到网关弹窗，确认检测成功后点击「保存并生效」。\n\n"
        "安全说明：\n"
        "- 本扩展仅访问 doubao.com 与你配置的内网网关地址，不含任何第三方上报；\n"
        "- 回填仅进入网关内存暂存区，必须由你在网关页面手动点击保存才会生效。\n"
    )


def build_extension_zip(gateway_url: str) -> bytes:
    """构建预填当前网关 URL 的 Chrome/Edge MV3 扩展 ZIP（内存生成，零磁盘副作用）。"""
    gw = normalize_gateway_url(gateway_url)
    manifest = {
        "manifest_version": 3,
        "name": "R1 豆包 Cookie 同步助手",
        "version": EXT_VERSION,
        "description": "在真实浏览器登录豆包后，自动将登录 Cookie 回填至你的 R1 局域网语音网关。",
        "permissions": ["cookies", "storage", "tabs"],
        "host_permissions": [
            "*://*.doubao.com/*",
            "*://doubao.com/*",
            f"{gw}/*",
        ],
        "background": {
            "service_worker": "background.js",
        },
        "action": {
            "default_title": "R1 豆包 Cookie 同步助手",
            "default_popup": "popup.html",
        },
    }
    config = {
        "gateway_url": gw,
        "login_url": DOUBAO_LOGIN_URL,
    }

    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("manifest.json", json.dumps(manifest, ensure_ascii=False, indent=2))
        zf.writestr("config.json", json.dumps(config, ensure_ascii=False, indent=2))
        zf.writestr("background.js", _build_background_js())
        zf.writestr("popup.html", _build_popup_html())
        zf.writestr("popup.js", _build_popup_js())
        zf.writestr("README.txt", _build_readme_txt(gw))
    return buf.getvalue()
