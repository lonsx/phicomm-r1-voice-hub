#!/usr/bin/env node
/**
 * WebUI 离线结构断言（零依赖，不需要浏览器 / 不需要设备）。
 *
 * ── 为什么不用 Playwright / 截图 ──────────────────────────────
 * 要验证的东西是「点开音源页后 DOM 里到底生成了哪些控件」，
 * 这是结构问题，不是像素问题。截图只能靠人眼比对，而且没法断言。
 * 所以这里实现一个最小 DOM，把 app.js 原样跑起来，然后检查：
 *   · 音源页出了几个音乐项、分别是哪些 id
 *   · 「设备直登 / 在线音源服务」切换是否只对网易云+QQ 出现
 *   · docker 模式下扫码按钮隐藏、地址输入框显示（反之亦然）
 *   · 点扫码按钮能拿到二维码并在弹层里生成 <img>
 *   · 拿不到通道时弹层给出替代路径说明（而不是只说"失败"）
 *
 * ── 局限（如实说明）────���──────────────────────────────────
 * 这是结构验证，不验证 CSS 视觉效果。样式问题仍需要人眼看一次。
 *
 * 用法：
 *   node tools/webui_assert.js            # 跑全部
 *   node tools/webui_assert.js --verbose
 */
'use strict';

const fs = require('fs');
const path = require('path');
const vm = require('vm');

const ROOT = path.resolve(__dirname, '..');
const WEB = path.join(ROOT, 'echohub', 'src', 'main', 'assets', 'webui');
const VERBOSE = process.argv.indexOf('--verbose') >= 0;

/* ==========================================================================
 * 最小 DOM 实现
 * ========================================================================== */
class ClassList {
  constructor(node) { this.node = node; }
  get _set() {
    return new Set(String(this.node.className || '').split(/\s+/).filter(Boolean));
  }
  _write(s) { this.node.className = Array.from(s).join(' '); }
  add(...cs) { const s = this._set; cs.forEach(c => s.add(c)); this._write(s); }
  remove(...cs) { const s = this._set; cs.forEach(c => s.delete(c)); this._write(s); }
  contains(c) { return this._set.has(c); }
  toggle(c, force) {
    const has = this.contains(c);
    const want = force === undefined ? !has : !!force;
    if (want) this.add(c); else this.remove(c);
    return want;
  }
}

class Node_ {
  constructor(tag) {
    this.tagName = String(tag || '').toUpperCase();
    this.nodeName = this.tagName;
    this.childNodes = [];
    this.parentNode = null;
    this.attributes = {};
    this.style = {};
    this._className = '';
    this._text = '';
    this._listeners = {};
    this.nodeType = 1;
    this._checked = false;
    this.value = '';
    this.disabled = false;
    this.type = '';
    this.name = '';
    this._id = '';
    this.alt = '';
    this.src = '';
    this.classList = new ClassList(this);
  }

  /* ★ radio 互斥必须自己实现：真实浏览器里同 name 的 radio 只有一个能 checked，
   *   而 app.js 的 mkModeSwitch 依赖这个行为（两个都赋 checked=true，
   *   靠浏览器自动取消前一个）。不实现的话测试会看到两个都选中，
   *   进而误判高亮逻辑有问题。 */
  get checked() { return this._checked; }
  set checked(v) {
    this._checked = !!v;
    if (!this._checked || this.type !== 'radio' || !this.name) return;
    if (!this.parentNode) return;
    let scope = this.parentNode;
    while (scope.parentNode) scope = scope.parentNode;  // 到根
    allDescendants(scope).forEach(e => {
      if (e !== this && e.type === 'radio' && e.name === this.name) e._checked = false;
    });
  }

  /* ★ id 必须双向同步：app.js 既用 `item.id = 'x'` 也读 `getAttribute('id')`，
   *   真实浏览器里这两者本来就是同一个东西（反射属性）。
   *   这里如果只做单向，测试会误判「项目没渲染出来」。 */
  get id() { return this._id; }
  set id(v) {
    this._id = String(v);
    this.attributes['id'] = this._id;
  }

  /* className 同理：classList / className / setAttribute('class') 要一致 */
  get className() { return this._className; }
  set className(v) {
    this._className = String(v == null ? '' : v);
    this.attributes['class'] = this._className;
  }

  get children() { return this.childNodes.filter(n => n.nodeType === 1); }
  get firstChild() { return this.childNodes[0] || null; }
  get lastChild() { return this.childNodes[this.childNodes.length - 1] || null; }
  get nextSibling() {
    if (!this.parentNode) return null;
    const i = this.parentNode.childNodes.indexOf(this);
    return i < 0 ? null : (this.parentNode.childNodes[i + 1] || null);
  }
  get previousSibling() {
    if (!this.parentNode) return null;
    const i = this.parentNode.childNodes.indexOf(this);
    return i <= 0 ? null : this.parentNode.childNodes[i - 1];
  }

  get textContent() {
    if (this.nodeType === 3) return this._text;
    return this.childNodes.map(n => n.textContent).join('');
  }
  set textContent(v) {
    if (this.nodeType === 3) { this._text = String(v); return; }
    this.childNodes.forEach(n => { n.parentNode = null; });
    this.childNodes = [];
    if (v !== '' && v != null) {
      const t = new Node_('#text');
      t.nodeType = 3;
      t._text = String(v);
      t.parentNode = this;
      this.childNodes.push(t);
    }
  }

  get innerHTML() { return this._innerHTML != null ? this._innerHTML : this._serialize(); }
  set innerHTML(v) {
    this._innerHTML = String(v);
    this.childNodes.forEach(n => { n.parentNode = null; });
    this.childNodes = [];
    if (this._innerHTML) {
      /* 只为断言用途：把 <b>/<code> 之类的纯文本提取成文本节点，
       * 让 textContent 能反映 innerHTML 里的文字。 */
      const txt = this._innerHTML.replace(/<[^>]*>/g, '');
      if (txt) {
        const t = new Node_('#text');
        t.nodeType = 3;
        t._text = txt;
        t.parentNode = this;
        this.childNodes.push(t);
      }
    }
  }

  _serialize() {
    return '<' + this.tagName.toLowerCase() + '>' +
      this.childNodes.map(n => n.nodeType === 3 ? n._text : n._serialize()).join('') +
      '</' + this.tagName.toLowerCase() + '>';
  }

  appendChild(n) {
    if (!n) return n;
    if (n.parentNode) n.parentNode.removeChild(n);
    n.parentNode = this;
    this.childNodes.push(n);
    return n;
  }
  insertBefore(n, ref) {
    if (!n) return n;
    if (n.parentNode) n.parentNode.removeChild(n);
    n.parentNode = this;
    const i = ref ? this.childNodes.indexOf(ref) : -1;
    if (i < 0) this.childNodes.push(n);
    else this.childNodes.splice(i, 0, n);
    return n;
  }
  removeChild(n) {
    const i = this.childNodes.indexOf(n);
    if (i >= 0) { this.childNodes.splice(i, 1); n.parentNode = null; }
    return n;
  }
  replaceChild(n, old) {
    const i = this.childNodes.indexOf(old);
    if (i >= 0) { this.childNodes[i] = n; n.parentNode = this; old.parentNode = null; }
    return old;
  }

  setAttribute(k, v) {
    this.attributes[k] = String(v);
    if (k === 'id') this.id = String(v);
    if (k === 'class') this.className = String(v);
    if (k === 'type') this.type = String(v);
  }
  getAttribute(k) { return this.attributes[k] != null ? this.attributes[k] : null; }
  hasAttribute(k) { return this.attributes[k] != null; }
  removeAttribute(k) { delete this.attributes[k]; }

  addEventListener(t, fn) { (this._listeners[t] = this._listeners[t] || []).push(fn); }
  removeEventListener(t, fn) {
    const a = this._listeners[t]; if (!a) return;
    const i = a.indexOf(fn); if (i >= 0) a.splice(i, 1);
  }
  dispatch(t, ev) {
    const e = ev || {};
    e.type = t;
    e.target = e.target || this;
    e.preventDefault = e.preventDefault || function () { };
    e.stopPropagation = e.stopPropagation || function () { };
    (this._listeners[t] || []).forEach(fn => fn.call(this, e));
    const h = this['on' + t];
    if (typeof h === 'function') h.call(this, e);
  }
  click() { this.dispatch('click'); }
  querySelector() { return null; }
  querySelectorAll() { return []; }
  focus() { }
  blur() { }
}

function matches(el, sel) {
  if (!el || el.nodeType !== 1) return false;
  sel = sel.trim();
  /* 支持：tag / .cls / #id / tag.cls / [attr] / 及简单后代（用空格分隔，取最后一段） */
  if (sel.indexOf(' ') >= 0) {
    const parts = sel.split(/\s+/);
    const last = parts[parts.length - 1];
    /* 后代选择器：先匹配最后一段，再向上找祖先 */
    let hit = matches(el, last);
    if (!hit) return false;
    let cur = el.parentNode, k = parts.length - 2;
    while (k >= 0 && cur) {
      if (matches(cur, parts[k])) k--;
      cur = cur.parentNode;
    }
    return k < 0;
  }
  if (sel.indexOf(',') >= 0) return sel.split(',').some(s => matches(el, s));

  let m;
  if ((m = sel.match(/^#([\w-]+)$/))) return el.id === m[1];
  /* ★ 支持多重类名 .a.b.c（测试里用 '.modeOpt.on' 判断高亮态） */
  if ((m = sel.match(/^((?:\.[\w-]+)+)$/))) {
    const cls = m[1].split('.').filter(Boolean);
    return cls.every(c => el.classList.contains(c));
  }
  if ((m = sel.match(/^\.([\w-]+)$/))) return el.classList.contains(m[1]);
  if ((m = sel.match(/^\[([\w-]+)(?:=["']?([^"'\]]*)["']?)?\]$/))) {
    const v = el.getAttribute(m[1]);
    if (v == null) return false;
    return m[2] === undefined || v === m[2];
  }
  if ((m = sel.match(/^([a-zA-Z][\w-]*)\.([\w-]+)$/))) {
    return el.tagName === m[1].toUpperCase() && el.classList.contains(m[2]);
  }
  if ((m = sel.match(/^([a-zA-Z][\w-]*)$/))) return el.tagName === m[1].toUpperCase();
  return false;
}

function allDescendants(root, out) {
  out = out || [];
  for (const c of root.childNodes) {
    if (c.nodeType === 1) { out.push(c); allDescendants(c, out); }
  }
  return out;
}

Node_.prototype.querySelectorAll = function (sel) {
  return allDescendants(this).filter(e => matches(e, sel));
};
Node_.prototype.querySelector = function (sel) {
  return allDescendants(this).find(e => matches(e, sel)) || null;
};

/* ==========================================================================
 * 搭一个和 index.html 等价的骨架
 * ========================================================================== */
function buildDoc() {
  const document = {
    readyState: 'complete',
    _byId: {},
    createElement(tag) { return new Node_(tag); },
    createTextNode(t) { const n = new Node_('#text'); n.nodeType = 3; n._text = String(t); return n; },
    getElementById(id) {
      /* 预注册表里的是骨架固定节点；其余（音源页 item-* 等）是运行时创建的，
       * 必须实时扫，不能缓存 —— 页面重建后旧节点就失效了。 */
      const hit = allDescendants(document.body).find(e => e._id === id);
      return hit || document._byId[id] || null;
    },
    querySelector(sel) { return document.body.querySelector(sel); },
    querySelectorAll(sel) { return document.body.querySelectorAll(sel); },
    addEventListener() { },
    body: new Node_('body'),
    documentElement: new Node_('html')
  };

  const app = new Node_('div');
  app.id = 'app'; document._byId['app'] = app;

  const topbar = new Node_('div'); topbar.className = 'topbar';
  const dot = new Node_('span'); dot.id = 'dot'; dot.className = 'dot off'; document._byId['dot'] = dot;
  const devName = new Node_('span'); devName.id = 'devName'; document._byId['devName'] = devName;
  const ver = new Node_('span'); ver.id = 'ver'; document._byId['ver'] = ver;
  const btnThemeToggle = new Node_('button'); btnThemeToggle.id = 'btnThemeToggle'; document._byId['btnThemeToggle'] = btnThemeToggle;
  [dot, devName, ver, btnThemeToggle].forEach(n => topbar.appendChild(n));
  app.appendChild(topbar);

  const pages = new Node_('div'); pages.id = 'pages';
  const ids = ['songName', 'singer', 'disc', 'discCover', 'discIcon', 'tonearm', 'posTxt', 'seekBar',
    'seekFill', 'durTxt', 'btnMode', 'btnPrev', 'btnPlay', 'btnNext', 'btnList', 'btnFav', 'btnMore',
    'btnLrcToggle', 'sleepPill', 'lrcBox', 'volBar', 'volFill', 'volTxt', 'btnVolDown', 'btnVolUp',
    'themeCard', 'screenTag', 'screenHold', 'screenImg',
    'btnScreenStart', 'btnScreenStop', 'btnHome', 'btnBack', 'btnWake',
    'eqOn', 'eqPreset', 'eqBands', 'eqHint', 'eqPresetBox',
    'bassOn', 'bassRow', 'bassBar', 'bassFill', 'bassVal',
    'loudOn', 'loudRow', 'loudBar', 'loudFill', 'loudVal',
    'sqTag', 'btTag', 'btOn',
    'btnBtScan', 'btList', 'menuList'];
  ids.forEach(id => { const n = new Node_('div'); n.id = id; document._byId[id] = n; });

  // 每个 tab 页
  ['music', 'screen', 'sound', 'bt', 'dev'].forEach(pg => {
    const p = new Node_('div');
    p.className = 'page' + (pg === 'music' ? ' active' : '');
    p.id = 'pg-' + pg;
    pages.appendChild(p);
  });
  pages.appendChild(document._byId['menuList']);
  app.appendChild(pages);

  const tabbar = new Node_('div'); tabbar.className = 'tabbar';
  ['music', 'screen', 'sound', 'bt', 'dev'].forEach(pg => {
    const t = new Node_('div');
    t.className = 'tab' + (pg === 'music' ? ' active' : '');
    t.setAttribute('data-pg', pg);
    tabbar.appendChild(t);
  });
  app.appendChild(tabbar);

  const sub = new Node_('div'); sub.id = 'sub'; sub.style.display = 'none'; document._byId['sub'] = sub;
  const subTitle = new Node_('span'); subTitle.id = 'subTitle'; document._byId['subTitle'] = subTitle;
  const subBody = new Node_('div'); subBody.id = 'subBody'; document._byId['subBody'] = subBody;
  const btnBackTop = new Node_('button'); btnBackTop.id = 'btnBackTop'; document._byId['btnBackTop'] = btnBackTop;
  sub.appendChild(subTitle);
  sub.appendChild(subBody);
  app.appendChild(sub);

  const moreMask = new Node_('div'); moreMask.id = 'moreMask'; moreMask.style.display = 'none'; document._byId['moreMask'] = moreMask;
  const moreSheet = new Node_('div'); moreSheet.id = 'moreSheet'; document._byId['moreSheet'] = moreSheet;
  const btnMoreClose = new Node_('button'); btnMoreClose.id = 'btnMoreClose'; document._byId['btnMoreClose'] = btnMoreClose;
  const moreGrid = new Node_('div'); moreGrid.id = 'moreGrid'; document._byId['moreGrid'] = moreGrid;
  moreSheet.appendChild(btnMoreClose);
  moreSheet.appendChild(moreGrid);
  moreMask.appendChild(moreSheet);
  app.appendChild(moreMask);

  const dlgMask = new Node_('div'); dlgMask.id = 'dlgMask'; dlgMask.style.display = 'none'; document._byId['dlgMask'] = dlgMask;
  const dlgBox = new Node_('div'); dlgBox.id = 'dlgBox'; document._byId['dlgBox'] = dlgBox;
  dlgMask.appendChild(dlgBox);
  app.appendChild(dlgMask);

  const toast = new Node_('div'); toast.id = 'toast'; toast.className = 'toast'; document._byId['toast'] = toast;
  app.appendChild(toast);

  document.body.appendChild(app);
  return document;
}

/* ==========================================================================
 * 假后端
 * ========================================================================== */
function makeBackend(cfg, opts) {
  opts = opts || {};
  const state = { cfg: cfg, ops: [] };
  state.reply = function (req) {
    state.ops.push(req.op);
    const op = req.op, args = req.args || {};
    if (op === 'hub.hello') return { ok: true, data: { ver: 'assert' } };
    if (op === 'device.info') return { ok: true, data: { ip: '1.2.3.4', model: 'x', hub_ver: 'assert' } };
    if (op === 'cfg.list') return { ok: true, data: { values: cfg, schema: {} } };
    if (op === 'cfg.get') {
      /* ★ 与 ConfigAgent 保持一致：不带 key/prefix 时返回**全量** values。
       *   前端 loadConfig() 就是靠这个一次拿完首屏配置。
       *   之前这里只返回单值，导致 CFG 一直是空的、页面上什么都读不到。 */
      const key = args.key || '';
      if (!key) return { ok: true, data: { values: cfg } };
      return { ok: true, data: { key: key, value: cfg[key] } };
    }
    if (op === 'cfg.set') {
      if (args.values) Object.keys(args.values).forEach(k => { cfg[k] = args.values[k]; });
      if (args.key) cfg[args.key] = args.value;
      return { ok: true, data: { saved: true } };
    }
    if (op === 'auth.qrcode.get') {
      if (opts.qrFail) return { ok: false, err: 'E_NO_QR_CHANNEL', msg: '设备侧语音程序未提供二维码通道（需 new_Unisound）' };
      return { ok: true, data: { app: args.app, image: 'http://example.invalid/qr.png', qrsig: 'SIG123', available: true } };
    }
    if (op === 'auth.qrcode.state') {
      return { ok: true, data: { app: args.app, state: opts.state || 'pending', nick: '' } };
    }
    /* ---- 路径 B：docker 在线音源扫码 ----
     * 刻意把回包字段名做得跟路径 A 不同（qr_base64 而不是 image），
     * 这样才能验证前端确实两条路都兼容，而不是只认设备直登那种形状。 */
    if (op === 'auth.docker.qr.get') {
      if (opts.dockerQrFail) {
        return { ok: false, err: 'E_DOCKER_QR',
                 msg: '在线音源服务未响应：连不上 ' + (args.url || '') };
      }
      if (!args.url) {
        return { ok: false, err: 'E_BAD_ARG', msg: '缺少在线音源服务地址' };
      }
      return { ok: true, data: { app: args.app, key: 'DKEY1', url: args.url,
                                 qr_base64: 'iVBORw0KGgo=', available: true } };
    }
    if (op === 'auth.docker.qr.state') {
      return { ok: true, data: { app: args.app, key: args.key,
                                 state: opts.dockerState || 'pending' } };
    }
    if (op === 'music.search') {
      return { ok: true, data: { q: args.q, items: [{ id: '101', title: '晴天', artist: '周杰伦', source: 'netease', sourceName: '网易云' }] } };
    }
    if (op === 'book.search') {
      return { ok: true, data: { books: [{ id: 'xm1', title: '三体广播剧', anchor: '喜马拉雅官方', tracks: 50 }] } };
    }
    if (op === 'book.episodes') {
      return { ok: true, data: { episodes: [{ title: '第1集 科学边界', url: 'http://example.invalid/ep1.mp3' }] } };
    }
    if (op === 'music.hot') {
      return { ok: true, data: { source: args.source, board: args.board, items: [{ id: '201', title: '热榜曲目', artist: '歌手A', source: args.source || 'netease' }] } };
    }
    if (op === 'music.playlists') {
      return { ok: true, data: { source: args.source, userLists: [{ id: 'daily', title: '每日推荐歌曲', count: 30, source: 'netease' }], featured: [] } };
    }
    if (op === 'music.sources.get') {
      return { ok: true, data: { order: 'netease,qq,kuwo,navidrome', sources: [{ id: 'netease', name: '网易云音乐', enabled: true }, { id: 'qq', name: 'QQ 音乐', enabled: false }] } };
    }
    if (op === 'sleep.timer.get') {
      return { ok: true, data: { active: false, remainingSec: 0, offLight: false } };
    }
    if (op === 'sleep.timer.set') {
      return { ok: true, data: { active: (args.minutes || 0) > 0, remainingSec: (args.minutes || 0) * 60, offLight: !!args.offLight } };
    }
    if (op === 'voice.speaker.options') {
      return { ok: true, data: { current: 'SWEET', speakers: [{ v: 'SWEET', t: '萱萱 · 甜美女声' }] } };
    }
    if (op === 'voice.assistant.state') {
      return { ok: true, data: { engine: true, dormant: false, isIdle: false, micEnabled: true, asrMaxDuration: 25 } };
    }
    if (op === 'voice.mic.set') {
      return { ok: true, data: { micEnabled: !!args.enabled, isIdle: !args.enabled, dormant: false, asrMaxDuration: 25 } };
    }
    if (op === 'voice.asrMax.set') {
      return { ok: true, data: { duration: args.duration || 25, applied: true } };
    }
    if (op === 'voice.timeReport.get') {
      return { ok: true, data: { enabled: false, hour: true, halfHour: false, time12h: false, startTime: '08:00', endTime: '22:00' } };
    }
    if (op === 'voice.timeReport.set') {
      return { ok: true, data: args };
    }
    if (op === 'voice.timeReport.test') {
      return { ok: true, data: { text: '现在是北京时间12点整' } };
    }
    if (op === 'device.time.get') {
      return { ok: true, data: { formatted: '2026-11-28 15:25:00', tz: 'Asia/Shanghai', ntpServer: 'ntp1.aliyun.com' } };
    }
    if (op === 'device.time.sync') {
      return { ok: true, data: { formatted: '2026-11-28 15:25:01', tz: 'Asia/Shanghai', ntpServer: 'ntp1.aliyun.com', applied: true } };
    }
    if (op === 'device.autoRestart.get') {
      return { ok: true, data: { enabled: false, time: '03:00' } };
    }
    if (op === 'device.autoRestart.set') {
      return { ok: true, data: args };
    }
    if (op === 'device.wake') {
      return { ok: true, data: { engineWake: true, broadcastSent: true, busSent: true } };
    }
    if (op === 'gateway.get') {
      return {
        ok: true,
        data: {
          enabled: !!cfg['gw.enabled'],
          gw_mode: cfg['gw.mode'] || 'direct_ai',
          gw_url: cfg['gw.url'] || '',
          gw_protocol: cfg['gw.gatewayFormat'] || 'auto',
          gw_api_key: cfg['gw.gatewayApiKey'] || '',
          gw_openai_asr_model: cfg['gw.gatewayAsrModel'] || 'whisper-1',
          gw_tts_model: cfg['gw.gatewayTtsModel'] || 'tts-1',
          gw_tts_voice: cfg['gw.gatewayTtsVoice'] || 'alloy',
          asr_chain: cfg['gw.asr_chain'] || '',
          tts_chain: cfg['gw.tts_chain'] || '',
          engine_ok: true
        }
      };
    }
    if (op === 'gateway.set') {
      if (args.gw_mode) cfg['gw.mode'] = args.gw_mode;
      if (args.gw_url != null) cfg['gw.url'] = args.gw_url;
      if (args.gw_protocol != null) cfg['gw.gatewayFormat'] = args.gw_protocol;
      if (args.gw_api_key != null) cfg['gw.gatewayApiKey'] = args.gw_api_key;
      if (args.asr_chain != null) cfg['gw.asr_chain'] = args.asr_chain;
      if (args.tts_chain != null) cfg['gw.tts_chain'] = args.tts_chain;
      return {
        ok: true,
        data: {
          gw_mode: cfg['gw.mode'] || 'direct_ai',
          gw_url: cfg['gw.url'] || '',
          asr_chain: cfg['gw.asr_chain'] || '',
          tts_chain: cfg['gw.tts_chain'] || ''
        }
      };
    }
    if (op === 'gateway.ping') {
      return { ok: true, data: { reachable: true, protocol: args.gw_protocol || 'auto', latencyMs: 12, note: 'mock gateway ok' } };
    }
    if (op === 'gateway.toggle') {
      if (args.gw_mode) cfg['gw.mode'] = args.gw_mode;
      if (args.asr_chain != null) cfg['gw.asr_chain'] = args.asr_chain;
      if (args.tts_chain != null) cfg['gw.tts_chain'] = args.tts_chain;
      cfg['gw.enabled'] = !!(args.on != null ? args.on : args.enabled);
      return { ok: true, data: { on: cfg['gw.enabled'], enabled: cfg['gw.enabled'], gw_mode: cfg['gw.mode'] || 'direct_ai' } };
    }
    if (op === 'voice.xiaoai.state') {
      return { ok: true, data: { installed: false, package: 'com.xiaomi.xiaoailite', enabled: !!cfg['voice.xiaoaiEnabled'] } };
    }
    if (op === 'device.shell') {
      return { ok: true, data: { out: 'package:com.phicomm.speaker.player\ncmd=' + (args.cmd || ''), exit: 0 } };
    }
    if (op === 'player.volume.set') {
      return { ok: true, data: { vol: args.vol } };
    }
    return { ok: true, data: {} };
  };
  return state;
}

/* ==========================================================================
 * 启动
 * ========================================================================== */
function boot(cfgOverrides, opts) {
  const document = buildDoc();
  const cfg = Object.assign({
    'music.order': 'netease,qq,kuwo,navidrome',
    'music.netease.mode': 'device',
    'music.qq.mode': 'device',
    'music.netease.api': '',
    'music.qq.api': '',
    'music.local.url': '', 'music.local.user': '', 'music.local.pass': '',
    'music.local.bitrate': '192',
    'book.enabled': false, 'book.url': '',
    'book.autoplayNext': true, 'book.resume': true,
    'cast.keepAlive': false, 'light.scale': 0,
    'gw.enabled': false, 'gw.mode': 'direct_ai'
  }, cfgOverrides || {});
  const backend = makeBackend(cfg, opts);

  const lsStore = {};
  const sandbox = {
    document: document,
    console: VERBOSE ? console : { log() { }, warn() { }, error() { } },
    setInterval: () => 0,
    clearInterval: () => { },
    addEventListener: () => { },
    removeEventListener: () => { },
    localStorage: {
      getItem: (k) => (Object.prototype.hasOwnProperty.call(lsStore, k) ? lsStore[k] : null),
      setItem: (k, v) => { lsStore[k] = String(v); }
    },
    location: { host: 'localhost:8080', search: '' },
    navigator: { userAgent: 'node' },
    JSON: JSON, Math: Math, Date: Date, parseInt: parseInt, parseFloat: parseFloat,
    isNaN: isNaN, isFinite: isFinite, encodeURIComponent: encodeURIComponent,
    decodeURIComponent: decodeURIComponent, btoa: (s) => Buffer.from(s, 'binary').toString('base64'),
    atob: (s) => Buffer.from(s, 'base64').toString('binary'),
    Error: Error, Object: Object, Array: Array, String: String, Number: Number,
    Boolean: Boolean, RegExp: RegExp, Map: Map, Set: Set, Promise: Promise
  };

  /* ★ setTimeout 改成「入队 + 手动 flush」，而不是立即执行。
   *
   *   app.js 的启动是回调套回调（hub.hello → device.info → refreshAll →
   *   cfg.get）。如果 setTimeout 立即执行，这些链条会在 boot() 内部一次跑完，
   *   但 boot() 返回后测试就点菜单了，可能刚好卡在某一步之间。
   *
   *   改成队列后，flush() 能把整条链稳定跑到底，测试再点菜单就一定读到
   *   CFG 已就绪的状态。这也更接近真实浏览器的语义。 */
  const timerQueue = [];
  sandbox.setTimeout = (fn) => { timerQueue.push(fn); return timerQueue.length; };
  sandbox.clearTimeout = () => { };
  sandbox.__flush = () => {
    let guard = 0;
    while (timerQueue.length && guard++ < 5000) {
      const fn = timerQueue.shift();
      try { fn(); } catch (e) { if (VERBOSE) console.log('  [timer] ' + e.message); }
    }
    return guard;
  };
  sandbox.window = sandbox;
  sandbox.global = sandbox;

  /* 假 WebSocket
   * ★ 必须用 sandbox.setTimeout（队列版），不能用 Node 的 setTimeout。
   *   踩过的坑：FakeWS 定义在 Node 主上下文里，内部 setTimeout 指向 Node 真定时器，
   *   于是 ws.send 的应答被排到真实事件循环，而测试的 __flush() 只看 timerQueue
   *   → 队列永远是空的 → 启动链一步都推不动 → CFG 一直空 →
   *   页面上所有东西都按默认值渲染，看起来像源码 bug，其实是测试脚手架的问题。 */
  const later = (fn) => sandbox.setTimeout(fn);
  class FakeWS {
    constructor(url) {
      this.url = url; this.readyState = 0; this.binaryType = '';
      FakeWS.last = this;
      later(() => { this.readyState = 1; if (this.onopen) this.onopen(); });
    }
    send(raw) {
      let req; try { req = JSON.parse(raw); } catch (e) { return; }
      const resp = backend.reply(req);
      resp.id = req.id;
      later(() => { if (this.onmessage) this.onmessage({ data: JSON.stringify(resp) }); });
    }
    close() { this.readyState = 3; }
  }
  sandbox.WebSocket = FakeWS;
  sandbox.WebSocket.OPEN = 1;

  const code = fs.readFileSync(path.join(WEB, 'app.js'), 'utf8');
  vm.createContext(sandbox);
  vm.runInContext(code, sandbox, { filename: 'app.js' });

  /* ★ 立刻把启动链跑完再返回。
   *   否则调用方拿到的 document 是「刚构造骨架、CFG 还是空」的中间态，
   *   所有依赖配置的断言都会按默认值渲染而误判。 */
  sandbox.__flush();

  return { document, cfg, backend, sandbox, ws: FakeWS.last };
}

/* ==========================================================================
 * 断言
 * ========================================================================== */
let pass = 0, fail = 0;
const failures = [];

function ok(cond, msg, detail) {
  if (cond) { pass++; if (VERBOSE) console.log('  ✓ ' + msg); }
  else {
    fail++;
    failures.push(msg + (detail ? '  → ' + detail : ''));
    console.log('  ✗ ' + msg + (detail ? '  → ' + detail : ''));
  }
}
function eq(actual, expect, msg) {
  ok(actual === expect, msg, 'got ' + JSON.stringify(actual) + ', want ' + JSON.stringify(expect));
}

/** 打开音源二级页（等价于 device tab → 菜单「音源」）
 *
 * ★ 时序问题（踩过一次）：
 *   app.js 的启动链是 hub.hello → device.info → refreshAll → loadConfig
 *   → cfg.get（无 key，拿全量）。CFG 是**最后一步**才填好的。
 *   如果测试在 CFG 还没填时点开音源页，pageMusic 读到的全是 undefined，
 *   于是所有断言都按"默认值"渲染 —— 看起来像源码 bug，其实是时序。
 *
 *   所以这里先 drain 一轮事件队列（真实异步 shim），确认 CFG 已就绪再点。
 */
function drain(ctx) {
  /* flush 会把启动链（hub.hello → device.info → refreshAll → cfg.get）
   * 一直跑到队列空。跑完 CFG 一定已就绪。 */
  if (ctx.sandbox && ctx.sandbox.__flush) ctx.sandbox.__flush();
  return true;
}

function openMusicPage(ctx) {
  drain(ctx);
  const menu = ctx.document.getElementById('menuList');
  const rows = menu.querySelectorAll('.mi');
  if (!rows.length) throw new Error('菜单为空 —— device.info 回调没有执行');
  const row = rows.find(r => (r.textContent || '').indexOf('音源') >= 0);
  if (!row) throw new Error('菜单里找不到「音源」项');
  row.click();
  return ctx.document.getElementById('subBody');
}

/* ---------------------------------- 用例 ---------------------------------- */

function caseMusicItems() {
  console.log('\n[1] 音源页：三大分类与 4 类音源项是否齐全');
  const ctx = boot();
  const body = openMusicPage(ctx);

  ok(!!ctx.document.getElementById('catOnlineCard'), '有分类 1「在线音乐」卡片');
  ok(!!ctx.document.getElementById('catNasCard'), '有分类 2「NAS 音乐」卡片');
  ok(!!ctx.document.getElementById('catBookCard'), '有分类 3「有声书」卡片');

  const items = ctx.document.getElementById('musicList').querySelectorAll('.musicItem');
  const ids = items.map(i => i.getAttribute('id'));
  eq(items.length, 3, '在线音乐排序表内有 3 个可排序平台（网易云/QQ/酷我）');
  ok(ids.indexOf('item-netease') >= 0, '有 item-netease');
  ok(ids.indexOf('item-qq') >= 0, '有 item-qq');
  ok(ids.indexOf('item-kuwo') >= 0, '有 item-kuwo');
  ok(!!ctx.document.getElementById('item-navidrome'), 'NAS 音乐分类内有 item-navidrome');

  const titles = body.querySelectorAll('.hd').map(h => h.textContent);
  ok(titles.some(t => t.indexOf('在线音乐') >= 0), '有「在线音乐」标题');
  ok(titles.some(t => t.indexOf('NAS 音乐') >= 0), '有「NAS 音乐」标题');
  ok(titles.some(t => t.indexOf('有声书') >= 0), '有「有声书（在线喜马拉雅）」标题');
}

function caseModeSwitch() {
  console.log('\n[2] 接入方式选择器：多容器 API / 聚合音乐 API');
  const ctx = boot();
  openMusicPage(ctx);

  const ol = ctx.document.getElementById('onlineModeSwitch');
  const da = ctx.document.getElementById('dockerArchSwitch');
  ok(!!ol && ol.querySelectorAll('input').length === 2, '在线音乐选择器仅保留 2 个 radio（多容器 API / 聚合音乐 API）');
  ok(!da, '已移除旧版二级架构选择器（dockerArchSwitch）');
  const vals = ol ? ol.querySelectorAll('input').map(r => r.value) : [];
  ok(vals.indexOf('docker_split') >= 0 && vals.indexOf('docker_agg') >= 0, '选项值为 docker_split 与 docker_agg');
  eq(ctx.document.getElementById('item-navidrome').querySelectorAll('.modeSwitch').length, 0,
    'Navidrome 没有在线接入方式选择器');
}

function caseDeviceModeShowsQr() {
  console.log('\n[3] 多容器 API 默认态（URL 留空）：点扫码默认走直登通道');
  const ctx = boot({ 'music.online.mode': 'docker_split' });
  openMusicPage(ctx);

  const itNe = ctx.document.getElementById('item-netease');
  const neQr = itNe.querySelectorAll('button').find(b => (b.textContent || '').trim() === '网易云扫码');
  ok(!!neQr, 'item-netease 显示「网易云扫码」按钮（不再显示「服务授权二维码」）');
  ok(!itNe.querySelectorAll('button').find(b => (b.textContent || '').trim() === '服务授权二维码'),
    '已移除「服务授权二维码」按钮文字');

  ['item-netease', 'item-qq', 'item-kuwo'].forEach(id => {
    const it = ctx.document.getElementById(id);
    const urlInput = it.querySelectorAll('input').find(i => (i.id || '').indexOf('api-') === 0);
    ok(!!urlInput && urlInput.parentNode.style.display !== 'none', id + ' 保留可填写的地址框');
  });

  neQr.click();
  ctx.sandbox.__flush();
  const ops = ctx.backend.ops || [];
  ok(ops.indexOf('auth.qrcode.get') >= 0, 'URL 留空点击「网易云扫码」默认走直登 auth.qrcode.get');
  ok(ops.indexOf('auth.docker.qr.get') < 0, 'URL 留空时不走 auth.docker.qr.get');
}

function caseDockerModeShowsUrl() {
  console.log('\n[4] 多容器 API 模式：显示各平台地址框、测试连接与扫码入口');
  const ctx = boot({
    'music.online.mode': 'docker_split',
    'music.netease.mode': 'docker',
    'music.qq.mode': 'docker',
    'music.kuwo.mode': 'docker'
  });
  openMusicPage(ctx);

  ok(ctx.document.getElementById('splitSourcesWrap').style.display !== 'none', 'docker_split 下显示多容器 API 区');
  eq(ctx.document.getElementById('aggSourcesWrap').style.display, 'none', 'docker_split 下隐藏聚合 API 区');

  ['item-netease', 'item-qq', 'item-kuwo'].forEach(id => {
    const it = ctx.document.getElementById(id);
    const urlInput = it.querySelectorAll('input').find(i => (i.id || '').indexOf('api-') === 0);
    ok(!!urlInput && urlInput.parentNode.style.display !== 'none', id + ' 的地址输入框可见');
  });
}

function caseModeToggleLive() {
  console.log('\n[5] 切换单选：多容器 API 与聚合音乐 API 实时显隐联动');
  const ctx = boot({});
  openMusicPage(ctx);

  const olRadios = ctx.document.getElementById('onlineModeSwitch').querySelectorAll('input');
  const rdSplit = olRadios.find(r => r.value === 'docker_split');
  const rdAgg = olRadios.find(r => r.value === 'docker_agg');
  ok(rdSplit.checked, '初始默认选中 docker_split（多容器 API）');

  /* 切到聚合音乐 API */
  rdSplit.checked = false; rdAgg.checked = true; rdAgg.onchange();
  eq(ctx.document.getElementById('splitSourcesWrap').style.display, 'none', '切到聚合 API 后隐藏多容器区');
  ok(ctx.document.getElementById('aggSourcesWrap').style.display !== 'none', '切到聚合 API 后立即显示聚合区');

  /* 再切回多容器 API */
  rdAgg.checked = false; rdSplit.checked = true; rdSplit.onchange();
  ok(ctx.document.getElementById('splitSourcesWrap').style.display !== 'none', '切回多容器 API 后立即显示分平台列表');
  eq(ctx.document.getElementById('aggSourcesWrap').style.display, 'none', '切回多容器 API 后隐藏聚合区');
}

function caseSaveModes() {
  console.log('\n[6] 保存：按平台地址留空/填写写回 device/docker 与总模式');
  const ctx = boot({
    'music.online.mode': 'docker_split',
    'music.netease.mode': 'docker',
    'music.netease.api': 'http://192.168.1.20:3000',
    'music.qq.mode': 'docker'
  });
  const body = openMusicPage(ctx);

  const save = body.querySelectorAll('button').find(b => (b.textContent || '').trim() === '保存配置');
  ok(!!save, '有「保存配置」按钮');
  save.click();

  eq(ctx.cfg['music.online.mode'], 'docker_split', 'music.online.mode = docker_split');
  eq(ctx.cfg['music.netease.mode'], 'docker', '网易云填了地址 → mode = docker');
  eq(ctx.cfg['music.qq.mode'], 'device', 'QQ 地址留空 → 自动切为 device 直登');
  eq(ctx.cfg['music.kuwo.mode'], 'device', '酷我地址留空 → 自动切为 device');
  ok(ctx.cfg['music.order'].indexOf('kuwo') >= 0, 'music.order 含 kuwo');
  eq(ctx.cfg['music.kuwo.enabled'], true, 'music.kuwo.enabled = true');
  eq(ctx.cfg['music.qq.enabled'], true, 'QQ 留空走直登 → enabled = true');
  eq(ctx.cfg['music.netease.enabled'], true, '网易云多容器已填地址 → enabled = true');
}

function caseQrLayerRenders() {
  console.log('\n[7] 扫码弹层：URL 留空点「网易云扫码」用 <img> 渲染在网页里');
  const ctx = boot({});
  openMusicPage(ctx);

  const it = ctx.document.getElementById('item-netease');
  const qr = it.querySelectorAll('button').find(b => (b.textContent || '').trim() === '网易云扫码');
  ok(!!qr, '找到「网易云扫码」按钮');
  qr.click();
  ctx.sandbox.__flush();

  const mask = ctx.document.body.querySelector('.qrMask');
  ok(!!mask, '网页里出现了 .qrMask 弹层（不是"显示在音箱屏上"）');
  const img = mask ? mask.querySelector('img') : null;
  ok(!!img, '弹层里有 <img>');
  eq(img ? img.src : null, 'http://example.invalid/qr.png', 'img.src 就是直登协议返回的二维码地址');
  const title = mask ? mask.querySelector('.qrTitle') : null;
  ok(!!title && title.textContent.indexOf('网易云音乐') >= 0, '标题显示「网易云音乐」');
  const acts = mask ? mask.querySelectorAll('button') : [];
  ok(acts.some(b => (b.textContent || '').indexOf('刷新') >= 0), '有「刷新二维码」按钮');
  ok(acts.some(b => (b.textContent || '').trim() === '取消'), '有「取消」按钮');

  const cancel = acts.find(b => (b.textContent || '').trim() === '取消');
  cancel.click();
  eq(ctx.document.body.querySelectorAll('.qrMask').length, 0, '点取消后弹层被移除');
}

function caseDockerQrRoute() {
  console.log('\n[11] Docker 多容器（已填 URL）：点击「网易云扫码」走 auth.docker.qr.get');
  const ctx = boot({
    'music.online.mode': 'docker_split',
    'music.netease.mode': 'docker',
    'music.netease.api': 'http://192.168.1.20:3000'
  }, {});
  openMusicPage(ctx);

  const it = ctx.document.getElementById('item-netease');
  const qr = it.querySelectorAll('button').find(b => (b.textContent || '').trim() === '网易云扫码');
  ok(!!qr, 'docker_split 网易云存在「网易云扫码」按钮');

  qr.click();
  ctx.sandbox.__flush();

  const ops = ctx.backend.ops || [];
  ok(ops.indexOf('auth.docker.qr.get') >= 0, '已填 URL 时实际发出了 auth.docker.qr.get');
  eq(ops.indexOf('auth.qrcode.get') < 0, true, '已填 URL 时没有走设备直登通道');

  const mask = ctx.document.body.querySelector('.qrMask');
  ok(!!mask, 'docker 模式也弹出同一个二维码弹层');
  const img = mask ? mask.querySelector('img') : null;
  ok(!!img, '弹层里有 <img>');
  eq(img ? img.src : null, 'data:image/png;base64,iVBORw0KGgo=', 'qr_base64 被拼成 data: URL 渲染');
}

function caseDockerQrFail() {
  console.log('\n[12] Docker 扫码失败：提示排查地址并引导留空走直登');
  const ctx = boot({
    'music.online.mode': 'docker_split',
    'music.netease.mode': 'docker',
    'music.netease.api': 'http://192.168.1.20:3000'
  }, { dockerQrFail: true });
  openMusicPage(ctx);

  const it = ctx.document.getElementById('item-netease');
  const qr = it.querySelectorAll('button').find(b => (b.textContent || '').trim() === '网易云扫码');
  qr.click();
  ctx.sandbox.__flush();

  const mask = ctx.document.body.querySelector('.qrMask');
  ok(!!mask, '失败也弹说明层');
  const txt = mask ? mask.textContent : '';
  ok(txt.indexOf('在线音源服务') >= 0, '文案明确指向在线音源服务');
  ok(txt.indexOf('地址') >= 0, '文案提示检查地址');
  ok(txt.indexOf('直登通道') >= 0, '文案给出留空走设备直登通道退路');
}

function caseQrFallback() {
  console.log('\n[8] 无通道时：给出替代路径，而不是只说失败');
  const ctx = boot({}, { qrFail: true });
  openMusicPage(ctx);

  const it = ctx.document.getElementById('item-netease');
  const qr = it.querySelectorAll('button').find(b => (b.textContent || '').trim() === '网易云扫码');
  qr.click();
  ctx.sandbox.__flush();

  const mask = ctx.document.body.querySelector('.qrMask');
  ok(!!mask, '仍然弹出说明层');
  const txt = mask ? mask.textContent : '';
  ok(txt.indexOf('聚合音乐 API') >= 0 || txt.indexOf('Docker') >= 0, '说明里提到可填 Docker 服务地址或切换聚合 API');
  ok(txt.indexOf('音箱屏') < 0, '说明里不再出现「音箱屏」');
}

function caseNoWrongWording() {
  console.log('\n[9] 文案检查：用户可见的地方不得再出现「音箱屏幕」类错误表述');
  const src = fs.readFileSync(path.join(WEB, 'app.js'), 'utf8');
  ok(src.indexOf('二维码已显示在音箱屏幕上') < 0, '旧的错误 toast 文案已删除');
  const lines = src.split('\n');
  const badToasts = [];
  for (const raw of lines) {
    const iLine = raw.indexOf('//');
    const line = iLine >= 0 ? raw.substring(0, iLine) : raw;
    if (line.indexOf('toast(') < 0) continue;
    if (line.indexOf('音箱') >= 0) badToasts.push(raw.trim());
  }
  ok(badToasts.length === 0, '没有 toast 文案提到「音箱屏」', badToasts.join(' | '));
  ok(src.indexOf('显示在音箱屏幕上') < 0, '不存在「显示在音箱屏幕上」');
}

function caseOrderLoad() {
  console.log('\n[10] 顺序装载：按 music.order 重排在线音乐与 NAS 优先开关');
  const ctx = boot({ 'music.order': 'navidrome,kuwo,netease,qq' });
  openMusicPage(ctx);
  const list = ctx.document.getElementById('musicList');
  const order = list.children.map(c => c.getAttribute('id'));
  eq(order.join(','), 'item-kuwo,item-netease,item-qq', '在线列表顺序与 music.order 一致');
  ok(ctx.document.getElementById('nasFirst').checked, 'navidrome 排首时自动勾选 NAS 优先');
}

function caseDockerPingAndAuthStatus() {
  console.log('\n[13] Docker 多容器测试连接 + 登录态渲染');
  const ctx = boot({
    'music.online.mode': 'docker_split',
    'music.netease.mode': 'docker',
    'music.netease.api': 'http://192.168.1.20:3000'
  }, {});
  openMusicPage(ctx);
  ctx.sandbox.__flush();

  const it = ctx.document.getElementById('item-netease');
  const ping = it.querySelectorAll('button').find(b => (b.textContent || '').trim() === '测试连接');
  ok(!!ping, 'netease 存在「测试连接」按钮');
  ping.click();
  ctx.sandbox.__flush();
  ok((ctx.backend.ops || []).indexOf('auth.docker.ping') >= 0, '点「测试连接」发出 auth.docker.ping');
  ok((ctx.backend.ops || []).indexOf('auth.status') >= 0, '打开音源页查询 auth.status');
}

function openMenuRow(ctx, keyword) {
  drain(ctx);
  const menu = ctx.document.getElementById('menuList');
  const rows = menu.querySelectorAll('.mi');
  const row = rows.find(r => (r.textContent || '').indexOf(keyword) >= 0);
  if (!row) throw new Error('菜单里找不到「' + keyword + '」项');
  row.click();
  return ctx.document.getElementById('subBody');
}

function caseSettingsEnhanced() {
  console.log('\n[14] 优化后设置页：下拉框 / 指引卡片 / 色块 / 播放列表');
  const ctx = boot({
    'ai.model': 'deepseek-chat',
    'ai.temperature': '0.7',
    'ai.maxTokens': '300',
    'weather.projectId': 'PJ123',
    'light.effect': 'rainbow',
    'gw.asr_model': 'FunAudioLLM/SenseVoiceSmall',
    'gw.tts_engine': 'edge',
    'gw.chat_rounds': '6'
  });
  drain(ctx);

  // 播放列表按钮应请求 player.queue
  ctx.document.getElementById('btnList').click();
  ctx.sandbox.__flush();
  ok((ctx.backend.ops || []).indexOf('player.queue') >= 0, '点播放列表发送 player.queue');

  // AI 页：指引卡片 + 至少 3 个下拉选择（预设 / 温度 / 字数）
  let body = openMenuRow(ctx, 'AI');
  ok(body.querySelectorAll('.guideBox').length >= 1, 'AI 页含填写指引卡片');
  ok(body.querySelectorAll('select').length >= 3, 'AI 页含供应商预设与参数下拉框');

  // 天气页：指引卡片 + Project ID + 认证模式下拉
  body = openMenuRow(ctx, '天气');
  ok(body.querySelectorAll('.guideBox').length >= 1, '天气页含认证指引卡片');
  ok(body.querySelectorAll('select').length >= 1, '天气页含认证方式下拉框');
  ok((body.textContent || '').indexOf('Project ID') >= 0, '天气页展示 Project ID 项');

  // 音色与语音网关页：网关 API 指引 + 语音网关参数下拉
  body = openMenuRow(ctx, '语音');
  ok(body.querySelectorAll('.guideBox').length >= 1, '语音页含自建语音网关 API 填写指引');
  ok(body.querySelectorAll('select').length >= 3, '语音页含 ASR/TTS/轮数下拉框');

  // 灯光页：灯效模式下拉 + 6 个颜色快捷色块 + 灯环缩放
  body = openMenuRow(ctx, '灯光');
  ok(body.querySelectorAll('select').length >= 1, '灯光页含灯效模式下拉框');
  ok(body.querySelectorAll('.swatch').length === 6, '灯光页含 6 个快捷颜色色块');
  ok((body.textContent || '').indexOf('灯环缩放') >= 0, '灯光页含灯环缩放开关');

  // 音源页：有声书播放行为开关 + Docker QQ 双码登录
  body = openMenuRow(ctx, '音源');
  ok((body.textContent || '').indexOf('播完自动下一集') >= 0, '音源页含有声书「播完自动下一集」开关');
  ok((body.textContent || '').indexOf('记住上次播放位置') >= 0, '音源页含有声书「记住上次播放位置」开关');
  const qqItem = ctx.document.getElementById('item-qq');
  const qqBtnTexts = qqItem ? qqItem.querySelectorAll('button').map(b => (b.textContent || '').trim()) : [];
  ok(qqBtnTexts.indexOf('QQ 扫码') >= 0, 'QQ 音乐 Docker 区含「QQ 扫码」按钮');
  ok(qqBtnTexts.indexOf('微信扫码') >= 0, 'QQ 音乐 Docker 区含「微信扫码」按钮');

  // 投放服务页：后台常驻开关
  body = openMenuRow(ctx, '投放');
  ok((body.textContent || '').indexOf('投放服务后台常驻') >= 0, '投放页含「投放服务后台常驻」开关');

  // 设备维护页：已移除 /data/local/tmp 上传卡片，含设备信息
  body = openMenuRow(ctx, '设备维护');
  ok(!ctx.document.getElementById('uploadFile'), '设备维护页已移除文件上传控件');
  ok((body.textContent || '').indexOf('设备信息') >= 0, '设备维护页含设备信息卡');

  const srcJs = fs.readFileSync(path.join(WEB, 'app.js'), 'utf8');
  const srcCss = fs.readFileSync(path.join(WEB, 'app.css'), 'utf8');
  ok(srcJs.indexOf('R1 手机控制端 App') >= 0, 'WebUI 支持识别手机 App 客户端显示');
  ok(srcJs.indexOf('embedApp') >= 0, 'WebUI 支持嵌 App 隐藏重复顶栏');
  ok(srcCss.indexOf('rotate(-18deg)') >= 0
    && srcCss.indexOf('.disc-wrap.playing .tonearm') >= 0
    && srcCss.indexOf('top: 26px') < 0,
    '唱片指针默认向外摆开(-18deg)，播放时向内落针(26deg)而非上飘');
}

function caseMoreFeaturesSheet() {
  console.log('\n[15] 小飞风格「更多功能」底部抽屉与搜歌/歌单/热榜/定时');
  const ctx = boot();
  drain(ctx);

  // 打开更多功能抽屉，应有 10 个功能磁贴（含在线随机听）
  ctx.document.getElementById('btnMore').click();
  ctx.sandbox.__flush();
  const grid = ctx.document.getElementById('moreGrid');
  const tiles = grid ? grid.querySelectorAll('.moreTile') : [];
  ok(tiles.length === 10, '更多功能抽屉渲染 10 个图标入口 (实得 ' + tiles.length + ')');
  ['点播音乐', '音乐搜索', '在线随机听', '小讯收藏', '我的歌单', '调整发音人', '调整音乐源', '氛围灯', '热榜推荐', '睡眠定时']
    .forEach(lbl => ok((grid.textContent || '').indexOf(lbl) >= 0, '包含「' + lbl + '」磁贴'));

  // 点「音乐搜索」→ 输入关键词点搜索 → 发 music.search
  ctx.document.getElementById('tile-search').click();
  ctx.sandbox.__flush();
  const sIn = ctx.document.getElementById('musicSearchInput');
  ok(!!sIn, '音乐搜索页渲染输入框');
  sIn.value = '晴天';
  const sBtns = ctx.document.getElementById('subBody').querySelectorAll('button');
  const goBtn = sBtns.find(b => (b.textContent || '').trim() === '搜索');
  if (goBtn) goBtn.click();
  ctx.sandbox.__flush();
  ok((ctx.backend.ops || []).indexOf('music.search') >= 0, '音乐搜索发送 music.search');
  ok((ctx.document.getElementById('subBody').textContent || '').indexOf('周杰伦') >= 0, '展示搜歌结果');

  // 点「热榜推荐」→ 自动请求 music.hot
  ctx.document.getElementById('tile-hot').click();
  ctx.sandbox.__flush();
  ok((ctx.backend.ops || []).indexOf('music.hot') >= 0, '热榜推荐发送 music.hot');
  ok((ctx.document.getElementById('subBody').textContent || '').indexOf('热榜曲目') >= 0, '展示热榜曲目');

  // 点「我的歌单」→ 自动请求 music.playlists 且支持网易播客检索
  ctx.document.getElementById('tile-playlists').click();
  ctx.sandbox.__flush();
  ok((ctx.backend.ops || []).indexOf('music.playlists') >= 0, '我的歌单发送 music.playlists');
  ok((ctx.document.getElementById('subBody').textContent || '').indexOf('网易播客') >= 0, '我的歌单含「网易播客」分类');
  ok(!!ctx.document.getElementById('pod-q'), '我的歌单含网易播客搜索输入框');

  // 点「调整音乐源」→ 请求 music.sources.get
  ctx.document.getElementById('tile-sources').click();
  ctx.sandbox.__flush();
  ok((ctx.backend.ops || []).indexOf('music.sources.get') >= 0, '调整音乐源请求 music.sources.get');

  // 屏幕页含「语音喊话」卡片与「最近对话记录」入口（点开二级页）
  ok(!!ctx.document.getElementById('speakCard'), '屏幕页包含语音喊话卡片');
  ok(!!ctx.document.getElementById('dialogEntryCard'), '屏幕页包含最近对话记录入口卡片');
  ok(!!ctx.document.getElementById('btnOpenDialogPage'), '屏幕页包含打开对话记录二级页按钮');
  ctx.document.getElementById('btnOpenDialogPage').click();
  ctx.sandbox.__flush();
  ok(ctx.document.getElementById('sub').style.display === 'block', '点击对话记录按钮打开二级页');
  ok(!!ctx.document.getElementById('dialogList'), '对话记录二级页包含列表容器');
  ok((ctx.backend.ops || []).indexOf('dev.gateway.dialog') >= 0, '打开对话记录二级页自动拉取 dev.gateway.dialog');
}

function caseXiaofeiDeviceControls() {
  console.log('\n[16] 复刻小飞 newui：时间校准、语音报时、定时重启、唤醒与休眠麦克风');
  const ctx = boot();
  drain(ctx);
  ctx.sandbox.confirm = () => true;

  // 1. 语音设置页：立即唤醒、进入休眠、禁用麦克风、最长识别时长
  const vBody = openMenuRow(ctx, '语音');
  ok((vBody.textContent || '').indexOf('最长识别时长') >= 0, '语音页含最长识别时长设置');
  ok(!!ctx.document.getElementById('btnWakeAssistant'), '语音页含「立即唤醒」按钮');
  ok(!!ctx.document.getElementById('btnDormantToggle'), '语音页含「进入/退出休眠」按钮');
  ok(!!ctx.document.getElementById('btnMicToggle'), '语音页含「禁用/启用麦克风」按钮');
  ctx.document.getElementById('btnWakeAssistant').click();
  ctx.sandbox.__flush();
  ok((ctx.backend.ops || []).indexOf('device.wake') >= 0, '点立即唤醒发送 device.wake');
  ctx.document.getElementById('btnMicToggle').click();
  ctx.sandbox.__flush();
  ok((ctx.backend.ops || []).indexOf('voice.mic.set') >= 0, '点麦克风开关发送 voice.mic.set');

  // 2. 闹钟与定时页：语音报时卡片（总开关、整点、半点、12小时制、时段、试听）
  const aBody = openMenuRow(ctx, '闹钟');
  ok(!!ctx.document.getElementById('timeReportCard'), '闹钟页含语音报时卡片');
  ok(!!ctx.document.getElementById('trEnable'), '语音报时含总开关');
  ok(!!ctx.document.getElementById('trHalfHour'), '语音报时含半点开关');
  ok(!!ctx.document.getElementById('trTime12h'), '语音报时含12小时制开关');
  ok((aBody.textContent || '').indexOf('立即试听报时') >= 0, '语音报时含试听按钮');
  ctx.document.getElementById('trEnable').checked = true;
  const saveTr = aBody.querySelectorAll('button').find(b => (b.textContent || '').trim() === '保存报时设置');
  if (saveTr) saveTr.click();
  ctx.sandbox.__flush();
  ok((ctx.backend.ops || []).indexOf('voice.timeReport.set') >= 0, '保存报时发送 voice.timeReport.set');

  // 3. 设备维护页：校准音箱时间 + 定时重启 + 手动重启 3 项
  const mBody = openMenuRow(ctx, '设备维护');
  ok(!!ctx.document.getElementById('clockCard'), '设备维护页含校准音箱时间卡片');
  ok(!!ctx.document.getElementById('restartCard'), '设备维护页含定时重启与手动维护卡片');
  ok(!!ctx.document.getElementById('arEnable'), '定时重启含开关');
  ok(!!ctx.document.getElementById('arTime'), '定时重启含时间输入');
  const ntpBtn = mBody.querySelectorAll('button').find(b => (b.textContent || '').trim() === '联网 NTP 校时');
  if (ntpBtn) ntpBtn.click();
  const rbEcoBtn = mBody.querySelectorAll('button').find(b => (b.textContent || '').trim() === '重启服务');
  if (rbEcoBtn) rbEcoBtn.click();
  ctx.sandbox.__flush();
  ok((ctx.backend.ops || []).indexOf('device.time.sync') >= 0, '校时按钮发送 device.time.sync');
  ok((ctx.backend.ops || []).indexOf('device.reboot.player') >= 0, '重启 Echo 服务按钮发送 device.reboot.player');
}

function caseUiFixesAndAdb() {
  console.log('\n[17] 音色中文显示、音量加减、主题切换、语音网关3模式与 Web ADB 控制台');
  const ctx = boot();
  drain(ctx);

  // 1. 音量加减按钮
  ctx.document.getElementById('btnVolUp').click();
  ctx.document.getElementById('btnVolDown').click();
  ctx.sandbox.__flush();
  ok((ctx.backend.ops || []).indexOf('player.volume.set') >= 0, '音量 +/- 按钮发送 player.volume.set');

  // 2. 主题切换卡片
  const lightBtn = ctx.document.getElementById('themeCard').querySelectorAll('button')
    .find(b => b.getAttribute('data-theme-opt') === 'light');
  ok(!!lightBtn, 'themeCard 包含浅色切换按钮');
  if (lightBtn) lightBtn.click();
  eq(ctx.document.documentElement.getAttribute('data-theme'), 'light', '点击浅色模式更新 data-theme=light');

  // 3. AI 大模型页：独立配置自配 AI API（不与小爱集成互斥）
  openMenuRow(ctx, 'AI');
  ctx.sandbox.__flush();
  const aiEngineSel = ctx.document.getElementById('ai-engine-mode');
  const aiApiWrap = ctx.document.getElementById('aiApiWrap');
  const aiEnabledSw = ctx.document.getElementById('c_ai_enabled');
  const btnAiTest = ctx.document.getElementById('btnAiTest');
  const btnAiBkTest = ctx.document.getElementById('btnAiBkTest');
  ok(!aiEngineSel && !!aiApiWrap && !!aiEnabledSw && !!btnAiTest && !!btnAiBkTest,
    'AI 大模型页独立显示开关、自配 API 表单与主/备模型连通测试按钮');

  // 3b. Home Assistant 页：包含连通测试按钮
  openMenuRow(ctx, 'Home Assistant');
  ctx.sandbox.__flush();
  const btnHaTest = ctx.document.getElementById('btnHaTest');
  ok(!!btnHaTest, 'Home Assistant 页包含「测试 HA 连通」按钮');

  // 4. 语音页：音色中文名 + 小爱集成卡片 + 网关模式切换（gateway / direct_ai）
  const vBody = openMenuRow(ctx, '语音');
  ctx.sandbox.__flush();
  const xiaoaiCard = ctx.document.getElementById('xiaoaiCard');
  const xiaoaiSw = ctx.document.getElementById('c_voice_xiaoaiEnabled');
  const btnXiaoaiWake = ctx.document.getElementById('btnXiaoaiWake');
  const btnXiaoaiRestart = ctx.document.getElementById('btnXiaoaiRestart');
  ok(!!xiaoaiCard && !!xiaoaiSw && !!btnXiaoaiWake && !!btnXiaoaiRestart, '语音页包含独立的小爱同学集成卡片、开关与控制按钮');
  ok((ctx.backend.ops || []).indexOf('voice.xiaoai.state') >= 0, '进入语音页查询 voice.xiaoai.state');
  const spkSel = ctx.document.getElementById('factory-speaker');
  const spkTexts = (spkSel && spkSel.childNodes || []).map(o => o.textContent || '');
  ok(spkTexts.some(t => t.indexOf('萱萱') >= 0), '音色下拉保留中文名称而非英文字母');
  ok(!spkTexts.some(t => t.trim() === 'SWEET'), '音色下拉不再只显示 SWEET');

  const gwCard = ctx.document.getElementById('gwCard');
  const gwUrlIn = ctx.document.getElementById('gw-url');
  const gwProtoSel = ctx.document.getElementById('gw-protocol');
  const gwOnCb = ctx.document.getElementById('gwOn');
  const asrSfCb = ctx.document.getElementById('asrChainList-sf_direct');
  const asrGwCb = ctx.document.getElementById('asrChainList-gw');
  const ttsEdgeCb = ctx.document.getElementById('ttsChainList-edge');
  const ttsGwCb = ctx.document.getElementById('ttsChainList-gw');
  const bSpkSet = ctx.document.getElementById('btnSpeakerSet');
  const crSel = ctx.document.getElementById('chat-rounds');
  ok(!!gwCard && !!gwUrlIn && !!gwProtoSel && !!gwOnCb && !!asrSfCb && !!asrGwCb && !!ttsEdgeCb && !!ttsGwCb && !!crSel,
    '语音页支持重新配置网关地址与协议，并保留原生直连与网关 ASR/TTS 主备列表');
  eq(asrSfCb.disabled, false, '直连硅基流动默认即可用无需容器地址');
  eq(ttsEdgeCb.disabled, false, '微软 Edge-TTS 默认即可用无需容器地址');
  eq(asrGwCb.disabled, true, '网关 URL 留空时默认锁定 ASR 网关项');
  eq(ttsGwCb.disabled, true, '网关 URL 留空时默认锁定 TTS 网关项');

  gwUrlIn.value = 'http://192.168.1.10:8899';
  if (gwUrlIn.oninput) gwUrlIn.oninput();
  eq(ctx.document.getElementById('asrChainList-gw').disabled, false, '填写网关 URL 后立即解锁 ASR 网关项');
  eq(ctx.document.getElementById('ttsChainList-gw').disabled, false, '填写网关 URL 后立即解锁 TTS 网关项');
  gwUrlIn.value = '';
  if (gwUrlIn.oninput) gwUrlIn.oninput();
  eq(ctx.document.getElementById('asrChainList-gw').disabled, true, '清空网关 URL 后重新锁定 ASR 网关项');

  const edgeSel = ctx.document.getElementById('edge-voice');
  const edgeBkSel = ctx.document.getElementById('edge-voice-backup');
  const xfSel = ctx.document.getElementById('xf-voice');
  const xfBkSel = ctx.document.getElementById('xf-voice-backup');
  ok(!!edgeSel && edgeSel.tagName === 'SELECT' && !!edgeBkSel && edgeBkSel.tagName === 'SELECT'
    && !!xfSel && xfSel.tagName === 'SELECT' && !!xfBkSel && xfBkSel.tagName === 'SELECT',
    'Edge-TTS 与讯飞发音人均改为纯下拉选择（主用+备用），可一键切回默认音色');
  const sfWrapEl = ctx.document.getElementById('sfWrap');
  const xfCredEl = ctx.document.getElementById('xfCredPanel');
  const btnSfTest = ctx.document.getElementById('btnSfTest');
  const btnXfTest = ctx.document.getElementById('btnXfTest');
  ok(!!sfWrapEl && sfWrapEl.textContent.indexOf('cloud.siliconflow.cn') >= 0
    && !!xfCredEl && xfCredEl.textContent.indexOf('console.xfyun.cn') >= 0
    && !!btnSfTest && !!btnXfTest,
    '保留硅基流动与讯飞的密钥获取方式说明及测试按钮');

  gwOnCb.checked = true;
  if (gwOnCb.onchange) gwOnCb.onchange();
  ctx.sandbox.__flush();
  eq(spkSel.disabled, true, '自建语音模式开启且首选在线 TTS 时禁用原厂发音人选择');
  eq(bSpkSet.disabled, true, '自建语音模式开启且首选在线 TTS 时禁用切换音色按钮');

  // 5. 设备维护页：Web ADB 命令行窗口
  openMenuRow(ctx, '设备维护');
  const adbCard = ctx.document.getElementById('adbCard');
  const adbOut = ctx.document.getElementById('adbOut');
  const adbIn = ctx.document.getElementById('adbIn');
  const btnAdbRun = ctx.document.getElementById('btnAdbRun');
  ok(!!adbCard && !!adbOut && !!adbIn && !!btnAdbRun, '设备维护页包含 Web ADB 控制台');
  const pkgChip = adbCard.querySelectorAll('button').find(b => (b.textContent || '').trim() === '包列表');
  ok(!!pkgChip, 'ADB 控制台包含「包列表」快捷指令');
  if (pkgChip) pkgChip.click();
  ctx.sandbox.__flush();
  ok((ctx.backend.ops || []).indexOf('device.shell') >= 0, '点击包列表快捷指令发送 device.shell');
  ok((adbOut.textContent || '').indexOf('com.phicomm.speaker.player') >= 0, 'ADB 终端显示命令输出');
}

function caseAggregateModeAndQuickSources() {
  console.log('\n[18] 聚合音乐 API 模式：扫码入口 + 分平台不适用提示（含播放页调整音乐源）');
  const ctx = boot({
    'music.online.mode': 'docker_agg',
    'music.agg.api': 'http://192.168.1.20:3302'
  });
  drain(ctx);

  // 1. 播放页更多抽屉 -> 调整音乐源：直接提示不适用且不发 music.sources.set
  ctx.document.getElementById('btnMore').click();
  ctx.sandbox.__flush();
  ctx.document.getElementById('tile-sources').click();
  ctx.sandbox.__flush();
  const na = ctx.document.getElementById('quickSourcesNotApp');
  ok(!!na && na.textContent.indexOf('不适用') >= 0, '聚合模式下点击播放页「调整音乐源」直接提示不适用');
  ok((ctx.backend.ops || []).indexOf('music.sources.set') < 0, '聚合模式下不提交分平台切换请求');

  // 2. 音源页聚合卡片：含不适用提示 + 多平台扫码按钮 + 测试连接 + 弹窗扫码
  openMusicPage(ctx);
  ctx.sandbox.__flush();
  ok(ctx.document.getElementById('aggSourcesWrap').style.display !== 'none', '聚合模式下展示 #aggSourcesWrap');
  eq(ctx.document.getElementById('splitSourcesWrap').style.display, 'none', '聚合模式下隐藏分平台排序区');
  ok(!!ctx.document.getElementById('aggNotApplicableNotice'), '聚合模式下显示分平台不适用说明');

  const grid = ctx.document.getElementById('aggQrGrid');
  const qrBtns = grid ? grid.querySelectorAll('button') : [];
  eq(qrBtns.length, 6, '聚合扫码区包含 6 个平台扫码入口（网易云/QQ/微信/酷狗/汽水/B站）');
  const wxBtn = qrBtns.find(b => (b.textContent || '').indexOf('微信扫码') >= 0);
  ok(!!wxBtn, '聚合扫码区提供「微信扫码」按钮');
  wxBtn.click();
  ctx.sandbox.__flush();
  const mask = ctx.document.body.querySelector('.qrMask');
  ok(!!mask && !!mask.querySelector('img'), '聚合模式下扫码同样弹出二维码 <img> 弹层');
}

function caseXimalayaQr() {
  console.log('\n[19] 有声书：喜马拉雅直连扫码按钮与弹窗流程（免 Docker）');
  const ctx = boot({});
  openMusicPage(ctx);
  ctx.sandbox.__flush();
  const btn = ctx.document.getElementById('abQrBtn');
  ok(!!btn && (btn.textContent || '').trim() === '喜马拉雅扫码', '分类 3 有声书内存在「喜马拉雅扫码」按钮');
  ok(!ctx.document.getElementById('ab-url'), '喜马拉雅已对齐蜻蜓 FM，移除 Docker 服务地址输入框');
  btn.click();
  ctx.sandbox.__flush();
  ok((ctx.backend.ops || []).indexOf('auth.qrcode.get') >= 0, '点击「喜马拉雅扫码」直接发出 auth.qrcode.get（免容器直登）');
  const mask = ctx.document.body.querySelector('.qrMask');
  ok(!!mask && !!mask.querySelector('img'), '弹出喜马拉雅二维码 <img> 弹层');
  const title = mask ? mask.querySelector('.qrTitle') : null;
  ok(!!title && title.textContent.indexOf('喜马拉雅') >= 0, '弹层标题显示「喜马拉雅」');

  const qtBtn = ctx.document.getElementById('fmQrBtn');
  ok(!!qtBtn && (qtBtn.textContent || '').trim() === '蜻蜓扫码', '分类 3 电台 FM 内存在「蜻蜓扫码」按钮');
  const prevClose = ctx.document.querySelector('.qrMask .sheetClose');
  if (prevClose) prevClose.click();
  qtBtn.click();
  ctx.sandbox.__flush();
  const qtMask = ctx.document.body.querySelector('.qrMask');
  const qtTitle = qtMask ? qtMask.querySelector('.qrTitle') : null;
  ok(!!qtMask && !!qtMask.querySelector('img') && !!qtTitle && qtTitle.textContent.indexOf('蜻蜓') >= 0, '点击「蜻蜓扫码」弹出蜻蜓 FM 二维码弹层');
}

function caseKuwoDockerQr() {
  console.log('\n[20] 酷我音乐：填入 r1-kuwo-api 后支持 QQ 扫码与微信扫码');
  const ctx = boot({
    'music.online.mode': 'docker_split',
    'music.kuwo.mode': 'docker',
    'music.kuwo.api': 'http://192.168.1.20:3301'
  }, {});
  openMusicPage(ctx);
  ctx.sandbox.__flush();

  const it = ctx.document.getElementById('item-kuwo');
  const btns = it.querySelectorAll('button');
  const qqBtn = btns.find(b => (b.textContent || '').trim() === '酷我扫码登录');
  const wxBtn = btns.find(b => (b.textContent || '').trim() === '微信扫码');
  ok(!!qqBtn && !!wxBtn, '酷我卡片存在「酷我扫码登录」与「微信扫码」按钮');

  qqBtn.click();
  ctx.sandbox.__flush();
  ok((ctx.backend.ops || []).indexOf('auth.docker.qr.get') >= 0, '填好酷我地址点击「酷我扫码登录」发出 auth.docker.qr.get');
  const closeBtn = ctx.document.body.querySelector('.qrMask button');
  if (closeBtn) closeBtn.click();

  wxBtn.click();
  ctx.sandbox.__flush();
  const mask = ctx.document.body.querySelector('.qrMask');
  ok(!!mask && !!mask.querySelector('img'), '填好酷我地址点击「微信扫码」弹出二维码弹层');
}

function caseXimalayaSearchInMusicPage() {
  console.log('\n[21] 音乐搜索支持「喜马拉雅」搜书选集（音源设置页不再内嵌搜索框）');
  const ctxSet = boot({});
  openMusicPage(ctxSet);
  ok(!ctxSet.document.getElementById('ab-query'), '音源设置页分类 3 不再显示 #ab-query 搜索框');

  const ctx = boot({});
  ctx.document.getElementById('btnMore').click();
  ctx.sandbox.__flush();
  ctx.document.getElementById('tile-search').click();
  ctx.sandbox.__flush();

  const chips = ctx.document.getElementById('subBody').querySelectorAll('button');
  const xmChip = chips.find(b => (b.textContent || '').trim() === '喜马拉雅');
  ok(!!xmChip, '音乐搜索页芯片栏包含「喜马拉雅」');
  xmChip.click();
  ctx.sandbox.__flush();

  const sIn = ctx.document.getElementById('musicSearchInput');
  sIn.value = '三体';
  const sBtn = ctx.document.getElementById('subBody').querySelectorAll('button')
    .find(b => (b.textContent || '').trim() === '搜索');
  sBtn.click();
  ctx.sandbox.__flush();

  ok((ctx.backend.ops || []).indexOf('book.search') >= 0, '在音乐搜索选「喜马拉雅」后搜索调用 book.search');
  const epBtn = ctx.document.getElementById('subBody').querySelectorAll('button')
    .find(b => (b.textContent || '').trim() === '选集');
  ok(!!epBtn, '渲染专辑列表并显示「选集」按钮');
  epBtn.click();
  ctx.sandbox.__flush();
  ok((ctx.backend.ops || []).indexOf('book.episodes') >= 0, '点击「选集」调用 book.episodes');
  const playBtn = ctx.document.getElementById('subBody').querySelectorAll('button')
    .find(b => (b.textContent || '').trim() === '播放');
  ok(!!playBtn, '剧集列表显示「播放」按钮');
}

function caseAlarmVolumePlacement() {
  console.log('\n[22] 独立闹钟音量仅出现在闹钟设置页，不出现在灯光与关于页');
  const openMenuItem = (ctx, id) => {
    ctx.document.querySelectorAll('.tabbar .tab').find(t => t.getAttribute('data-pg') === 'dev').click();
    ctx.sandbox.__flush();
    const row = ctx.document.getElementById('menuList').querySelectorAll('div')
      .find(el => el.className === 'mi' && (el.textContent || '').indexOf(id) >= 0 && typeof el.onclick === 'function');
    ok(!!row, '找到菜单项：' + id);
    if (row) row.click();
    ctx.sandbox.__flush();
  };

  const ctxLight = boot({});
  openMenuItem(ctxLight, '灯光');
  const lightSubBody = ctxLight.document.getElementById('subBody');
  const lightTxt = lightSubBody.textContent || '';
  ok(lightTxt.indexOf('纯夜灯模式') >= 0, '灯光页正常渲染纯夜灯卡片');
  ok(lightTxt.indexOf('独立闹钟音量') < 0, '灯光页不再乱入独立闹钟音量卡片');
  const directBtns = (lightSubBody.children || []).filter(ch => ch.tagName === 'BUTTON');
  eq(directBtns.length, 0, '灯光页不存在卡片外游离的应用按钮');
  const lightCards = (lightSubBody.children || []).filter(ch => (ch.className || '').indexOf('card') >= 0);
  ok(lightCards.length === 3, '灯光页包含 基础控制 / 音乐灯效与颜色 / 纯夜灯模式 三张卡片');
  const musicApplyBtn = lightCards[1] && lightCards[1].querySelectorAll('button').find(btn => (btn.textContent || '').indexOf('保存并应用音乐灯效') >= 0);
  const nightApplyBtn = lightCards[2] && lightCards[2].querySelectorAll('button').find(btn => (btn.textContent || '').indexOf('保存并应用夜灯参数') >= 0);
  ok(!!musicApplyBtn && (musicApplyBtn.className || '').indexOf('block') >= 0, '音乐灯效按钮位于音乐灯效卡片内部且明确作用范围');
  ok(!!nightApplyBtn && (nightApplyBtn.className || '').indexOf('block') >= 0, '夜灯参数按钮位于纯夜灯卡片内部且与上方样式统一');
  if (musicApplyBtn) {
    ctxLight.backend.ops.length = 0;
    musicApplyBtn.click();
    ctxLight.sandbox.__flush();
    ok(ctxLight.backend.ops.indexOf('light.effect') >= 0, '点击保存并应用音乐灯效下发 light.effect');
    ok(ctxLight.backend.ops.indexOf('light.scale') < 0, '点击保存并应用音乐灯效不越权重复下发基础卡片的 light.scale');
    ok(ctxLight.backend.ops.indexOf('light.night.set') < 0, '点击保存并应用音乐灯效不影响纯夜灯参数');
  }

  const ctxInfo = boot({});
  openMenuItem(ctxInfo, '关于');
  const infoTxt = ctxInfo.document.getElementById('subBody').textContent || '';
  ok(infoTxt.indexOf('独立闹钟音量') < 0, '关于页不再乱入独立闹钟音量卡片');

  const ctxAlarm = boot({});
  openMenuItem(ctxAlarm, '闹钟与定时');
  const alarmTxt = ctxAlarm.document.getElementById('subBody').textContent || '';
  ok(alarmTxt.indexOf('独立闹钟音量') >= 0, '闹钟与定时页保留独立闹钟音量卡片');
}

/* ---------------------------------- 跑 ---------------------------------- */
console.log('WebUI 结构断言（离线，不连设备）');
console.log('源文件: ' + path.relative(ROOT, path.join(WEB, 'app.js')));

const CASES = [
  caseMusicItems, caseModeSwitch, caseDeviceModeShowsQr, caseDockerModeShowsUrl,
  caseDockerQrRoute, caseDockerQrFail, caseDockerPingAndAuthStatus,
  caseModeToggleLive, caseSaveModes, caseQrLayerRenders, caseQrFallback,
  caseNoWrongWording, caseOrderLoad, caseSettingsEnhanced, caseMoreFeaturesSheet,
  caseXiaofeiDeviceControls, caseUiFixesAndAdb, caseAggregateModeAndQuickSources,
  caseXimalayaQr, caseKuwoDockerQr, caseXimalayaSearchInMusicPage,
  caseAlarmVolumePlacement
];

for (const c of CASES) {
  try { c(); } catch (e) {
    fail++;
    failures.push(c.name + ' 抛异常: ' + e.message);
    console.log('  ✗ ' + c.name + ' 抛异常: ' + e.message);
    if (VERBOSE) console.log(e.stack);
  }
}

console.log('\n' + '='.repeat(56));
console.log('通过 ' + pass + ' / 失败 ' + fail);
if (fail) {
  console.log('\n失败项:');
  failures.forEach(f => console.log('  · ' + f));
}
process.exit(fail ? 1 : 0);
