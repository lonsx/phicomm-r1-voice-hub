/* R1 控制台 · WebUI 客户端
 *
 * ★ 严格 ES5：目标设备是 Android 5.1 的内置 Chromium。
 *   禁用 let / const / 箭头函数 / 模板字符串 / async / Object.assign / Promise。
 *   构建脚本会用正则扫这些语法，命中即失败（见 echohub/tools/es5_check.py）。
 *
 * 布局：五 Tab（音乐/屏幕/音效/蓝牙/设备），每屏独立。
 * 配置：全部走 EchoHub 的 cfg.* op（真实落盘 config.json），
 *       不再依赖设备 18080 的 sp（那边只认固件自己的 7 个文件）。
 */
(function () {
  'use strict';

  // ==================== 基础工具 ====================

  function $(id) { return document.getElementById(id); }

  function pad2(n) { return n < 10 ? '0' + n : '' + n; }

  function fmtTime(sec) {
    if (!sec || sec < 0 || isNaN(sec)) return '00:00';
    sec = Math.floor(sec);
    var m = Math.floor(sec / 60);
    var s = sec % 60;
    if (m >= 60) {
      var h = Math.floor(m / 60);
      return h + ':' + pad2(m % 60) + ':' + pad2(s);
    }
    return pad2(m) + ':' + pad2(s);
  }

  var toastTimer = null;
  function toast(msg) {
    var t = $('toast');
    t.textContent = msg;
    t.className = 'toast show';
    if (toastTimer) clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { t.className = 'toast'; }, 2200);
  }

  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text != null) e.textContent = text;
    return e;
  }

  function queryParam(k) {
    var m = location.search.match(new RegExp('[?&]' + k + '=([^&]*)'));
    return m ? decodeURIComponent(m[1]) : null;
  }

  /* ---------- 外观主题（dark / light / auto，存 localStorage）---------- */
  var themeMode = 'dark';
  function getStoredTheme() {
    try { return (window.localStorage && localStorage.getItem('r1_theme')) || 'dark'; }
    catch (ignore) { return 'dark'; }
  }
  function applyTheme(mode) {
    if (mode !== 'light' && mode !== 'dark' && mode !== 'auto') mode = 'dark';
    themeMode = mode;
    try {
      if (document.documentElement && document.documentElement.setAttribute) {
        document.documentElement.setAttribute('data-theme', mode);
      }
      if (window.localStorage) localStorage.setItem('r1_theme', mode);
    } catch (ignore) { }
    var btn = $('btnThemeToggle');
    if (btn) {
      btn.textContent = mode === 'light' ? '☀' : (mode === 'auto' ? '◐' : '🌙');
      btn.title = mode === 'light' ? '当前浅色（点击切换）' : (mode === 'auto' ? '当前跟随系统（点击切换）' : '当前暗色（点击切换）');
    }
    var segs = document.querySelectorAll('#themeCard .segbtn');
    for (var i = 0; i < segs.length; i++) {
      var m = segs[i].getAttribute('data-theme-opt');
      segs[i].className = 'segbtn' + (m === mode ? ' active' : '');
    }
  }
  function buildThemeCard() {
    var box = $('themeCard');
    if (!box) return;
    box.innerHTML = '';
    box.appendChild(el('div', 'hd', '外观与色调'));
    var row = el('div', 'kv');
    row.appendChild(el('span', null, '显示主题'));
    var seg = el('div', 'seg');
    var opts = [
      { v: 'dark', t: '暗色' },
      { v: 'light', t: '浅色' },
      { v: 'auto', t: '跟随系统' }
    ];
    for (var i = 0; i < opts.length; i++) {
      (function (opt) {
        var b = el('button', 'segbtn' + (themeMode === opt.v ? ' active' : ''), opt.t);
        b.type = 'button';
        b.setAttribute('data-theme-opt', opt.v);
        b.onclick = function () { applyTheme(opt.v); toast('已切换为' + opt.t + '模式'); };
        seg.appendChild(b);
      })(opts[i]);
    }
    row.appendChild(seg);
    box.appendChild(row);
    box.appendChild(el('div', 'hint', '支持手机与电脑桌面宽屏自适应布局，偏好将保存在本浏览器中。'));
  }

  /* ---------- 小飞风格：图标 + 标题 + 解释说明 + 右侧动作行 ---------- */
  function mkActionRow(icoTxt, title, subText, endEl) {
    var row = el('div', 'actRow');
    row.appendChild(el('div', 'actIcon', icoTxt));
    var main = el('div', 'actMain');
    main.appendChild(el('div', 'actTitle', title));
    if (subText) main.appendChild(el('div', 'actSub', subText));
    row.appendChild(main);
    if (endEl) {
      var endWrap = el('div', 'actEnd');
      endWrap.appendChild(endEl);
      row.appendChild(endWrap);
    }
    return row;
  }

  // ==================== WS 客户端 ====================

  var ws = null;
  var seq = 0;
  var pending = {};
  var reconnectDelay = 1000;
  var manualClose = false;
  var selfIp = queryParam('ip');
  var isAppClient = queryParam('client') === 'app' || (navigator.userAgent && navigator.userAgent.indexOf('R1App') >= 0);
  var isEmbed = queryParam('embed') === '1';

  function notifyHostStatus(on, verTxt) {
    try {
      if (window.R1Host && window.R1Host.onStatus) {
        window.R1Host.onStatus(!!on, verTxt ? String(verTxt) : '');
      }
    } catch (ignore) { }
  }

  var connectTimer = null;

  function wsUrl() {
    var proto = (location && location.protocol === 'https:') ? 'wss://' : 'ws://';
    return proto + location.host + '/ws?c=web';
  }

  function clearConnectTimer() {
    if (connectTimer) {
      clearTimeout(connectTimer);
      connectTimer = null;
    }
  }

  function scheduleReconnect(label) {
    if (manualClose) return;
    setDot(false);
    notifyHostStatus(false, '');
    if (label) $('devName').textContent = label;
    clearConnectTimer();
    setTimeout(connect, reconnectDelay);
    reconnectDelay = Math.min(reconnectDelay * 1.6, 8000);
  }

  function connect() {
    manualClose = false;
    clearConnectTimer();
    var sock;
    try {
      sock = new WebSocket(wsUrl());
    } catch (e) {
      toast('无法建立连接：' + e.message);
      scheduleReconnect('无法连接，重连中…');
      return;
    }
    ws = sock;
    sock.binaryType = 'arraybuffer';

    connectTimer = setTimeout(function () {
      connectTimer = null;
      if (ws === sock && sock.readyState === 0) {
        $('devName').textContent = '连接超时，重连中…';
        try { sock.close(); } catch (ignore) { }
      }
    }, 6000);

    sock.onopen = function () {
      if (ws !== sock) return;
      clearConnectTimer();
      reconnectDelay = 1000;
      setDot(true);
      send('hub.subscribe', { events: ['play', 'progress', 'wake', 'screen'] });
      send('hub.hello', {}, function (ok, data) {
        if (ok && data) {
          var hostIp = selfIp || data.ip || (location && location.hostname) || '';
          if (hostIp) $('devName').textContent = '音箱 ' + hostIp;
          $('ver').textContent = 'v' + (data.ver || '?');
          notifyHostStatus(true, data.ver || '');
        } else {
          notifyHostStatus(true, '');
        }
      });
      send('device.info', {}, function (ok, data) {
        if (ok && data && data.ip) $('devName').textContent = '音箱 ' + data.ip;
        refreshAll();
      });
    };

    sock.onmessage = function (ev) {
      if (ws !== sock) return;
      if (typeof ev.data === 'string') handleJson(ev.data);
      else handleBinary(ev.data);
    };

    sock.onclose = function () {
      if (ws !== sock) return;
      clearConnectTimer();
      clearPending();
      scheduleReconnect('已断开，重连中…');
    };

    sock.onerror = function () { /* onclose 会接手 */ };
  }

  function setDot(on) {
    $('dot').className = 'dot ' + (on ? 'on' : 'off');
  }

  function errText(code, op) {
    if (!code) return '未知错误';
    if (code === 'E_OFFLINE') return '连接已断开，正在重连…';
    if (code === 'E_CLOSED') return '连接已关闭';
    if (code === 'E_UNKNOWN_KEY') return '未知配置项';
    if (code === 'E_TOO_LONG') return '内容过长';
    if (code === 'E_UNKNOWN_OP') {
      if (op && op.indexOf('cfg.') === 0) return '配置服务未就绪';
      return '该功能尚未实现';
    }
    if (code === 'E_NO_PLAYER') return '播放器未就绪（服务可能还在启动）';
    if (code === 'E_NO_SOUND') return '音效模块不可用';
    if (code === 'E_NO_BT') return '蓝牙不可用或未开启';
    if (code === 'E_NOT_FOUND') return '未找到匹配内容';
    if (code === 'E_NO_URL') return '暂无可用播放链接（可能需登录会员或换源）';
    if (code === 'E_NO_TTS') return '语音播报通道未就绪';
    if (code === 'E_EMPTY') return '内容为空';
    if (code === 'E_UPSTREAM') return '上游服务暂不可用';
    if (code === 'E_BAD_ARG') return '参数不合法';
    if (code === 'E_BUS_UNAVAILABLE') return '总线不可用（服务未就绪）';
    return code;
  }

  function send(op, args, cb) {
    if (!ws || ws.readyState !== 1) {
      if (cb) cb(false, null, 'E_OFFLINE');
      return null;
    }
    var id = 'w' + (++seq);
    if (cb) pending[id] = cb;
    var req = { id: id, op: op };
    if (args) req.args = args;
    ws.send(JSON.stringify(req));
    return id;
  }

  function clearPending() {
    for (var k in pending) {
      if (pending.hasOwnProperty(k)) {
        try { pending[k](false, null, 'E_CLOSED'); } catch (e) { }
      }
    }
    pending = {};
  }

  function handleJson(text) {
    var m;
    try { m = JSON.parse(text); } catch (e) { return; }

    if (m.id && pending[m.id]) {
      var cb = pending[m.id];
      delete pending[m.id];
      try { cb(!!m.ok, m.data, m.err || m.msg || '', m.msg || ''); } catch (e) { }
      return;
    }
    if (m.event) dispatchEvent(m.event, m.data);
  }

  function dispatchEvent(name, data) {
    switch (name) {
      case 'play': applyPlay(data); break;
      case 'progress': applyProgress(data); break;
      case 'wake': toast('已唤醒'); break;
      case 'screen': onScreenEvent(data); break;
    }
  }

  // ==================== Tab 切换 ====================

  var TABS = ['music', 'screen', 'sound', 'bt', 'dev'];
  var curTab = 'music';

  function switchTab(name) {
    if (TABS.indexOf(name) < 0) return;
    curTab = name;
    var i;
    for (i = 0; i < TABS.length; i++) {
      var pg = $('pg-' + TABS[i]);
      if (pg) pg.className = 'page' + (TABS[i] === name ? ' active' : '');
    }
    var tabs = document.querySelectorAll('.tabbar .tab');
    for (i = 0; i < tabs.length; i++) {
      tabs[i].className = 'tab' + (tabs[i].getAttribute('data-pg') === name ? ' active' : '');
    }
    // 切到某页时按需刷新，避免首屏一次拉全部
    if (name === 'bt') refreshBt();
    if (name === 'dev') loadConfig();
    if (name === 'sound') refreshSound();
  }

  function bindTabs() {
    var tabs = document.querySelectorAll('.tabbar .tab');
    for (var i = 0; i < tabs.length; i++) {
      (function (t) {
        t.onclick = function () { switchTab(t.getAttribute('data-pg')); };
      })(tabs[i]);
    }
  }

  // ==================== 配置（真实落盘） ====================

  /* 本地镜像：拿到一次全量后，所有开关/输入框都从这里回填。
   * 写操作统一走 saveCfg()，成功后回填镜像，保证"开关关掉再打开还在"。 */
  var CFG = {};

  function loadConfig(cb) {
    send('cfg.get', {}, function (ok, d) {
      if (ok && d && d.values) {
        CFG = d.values;
        applyCfgToUi();
      }
      if (cb) cb(ok);
    });
  }

  /* 把 CFG 回填到所有带 data-cfg 的元素上。
   * 约定：data-cfg="gw.url"  → 读 CFG["gw.url"]
   *       input[type=checkbox] 读布尔，其它读字符串 */
  function applyCfgToUi() {
    var nodes = document.querySelectorAll('[data-cfg]');
    for (var i = 0; i < nodes.length; i++) {
      var n = nodes[i];
      var key = n.getAttribute('data-cfg');
      var v = CFG[key];
      if (v == null) continue;
      if (n.type === 'checkbox') {
        n.checked = (v === true || v === 'true');
      } else {
        n.value = String(v);
      }
    }
  }

  /* 保存若干 key。vals 形如 {"gw.enabled":true} */
  function saveCfg(vals, okMsg, cb) {
    send('cfg.set', { values: vals }, function (ok, d, err) {
      if (ok && d) {
        CFG = d;
        applyCfgToUi();
      }
      if (cb) cb(ok, err);
      if (!ok) toast('保存失败：' + errText(err, 'cfg.set'));
      else if (okMsg) toast(okMsg);
    });
  }

  // ==================== 播放控制 ====================

  var state = { playing: false, songName: '', singer: '', url: '', pos: 0, dur: 0, vol: 0, mode: 2 };
  var MODE_TXT = { 1: '随机', 2: '顺序', 3: '单曲' };

  function applyPlay(d) {
    if (!d) return;
    if (d.songName != null) state.songName = d.songName;
    if (d.singer != null) state.singer = d.singer;
    if (d.url != null) state.url = d.url;
    if (d.duration != null) state.dur = d.duration;
    if (d.position != null) state.pos = d.position;
    if (d.playing != null) state.playing = !!d.playing;
    if (d.mode != null) state.mode = d.mode;
    renderPlay();
  }

  function applyProgress(d) {
    if (!d) return;
    if (d.pos != null) state.pos = d.pos;
    if (d.dur != null) state.dur = d.dur;
    renderProgress();
  }

  function renderPlay() {
    $('songName').textContent = state.songName || '未在播放';
    $('singer').textContent = state.singer || '--';
    var bp = $('btnPlay');
    if (bp) {
      bp.innerHTML = state.playing
        ? '<svg width="22" height="22" viewBox="0 0 24 24" fill="currentColor"><rect x="6" y="5" width="4" height="14" rx="1"/><rect x="14" y="5" width="4" height="14" rx="1"/></svg>'
        : '<svg width="24" height="24" viewBox="0 0 24 24" fill="currentColor"><polygon points="7,4 20,12 7,20"/></svg>';
    }
    $('disc').className = 'disc' + (state.playing ? ' playing' : '');
    var dw = document.querySelector('.disc-wrap');
    if (dw) dw.className = 'disc-wrap' + (state.playing ? ' playing' : '');
    $('discIcon').textContent = state.playing ? '♫' : '♪';
    $('btnMode').textContent = MODE_TXT[state.mode] || '顺序';
    renderProgress();
  }

  function renderProgress() {
    var pct = state.dur > 0 ? Math.min(100, state.pos / state.dur * 100) : 0;
    $('seekFill').style.width = pct + '%';
    $('posTxt').textContent = fmtTime((state.pos || 0) / 1000);
    $('durTxt').textContent = fmtTime((state.dur || 0) / 1000);
  }

  function refreshPlay() {
    send('player.state.get', {}, function (ok, d) {
      if (ok && d) applyPlay(d);
    });
  }

  function refreshVolume() {
    send('player.volume.get', {}, function (ok, d) {
      if (ok && d && d.vol != null) {
        state.vol = d.vol;
        $('volFill').style.width = state.vol + '%';
        $('volTxt').textContent = state.vol;
      }
    });
  }

  function bindBars() {
    var sb = $('seekBar');
    sb.addEventListener('click', function (e) {
      var r = sb.getBoundingClientRect();
      var pct = (e.clientX - r.left) / r.width;
      if (pct < 0 || pct > 1) return;
      var ms = Math.round(pct * state.dur);
      send('player.seek', { position_ms: ms, pos: ms }, function (ok) {
        if (!ok) toast('定位失败（原厂不支持精确定位）');
      });
    });

    var vb = $('volBar');
    var dragging = false;
    function volAt(e) {
      var r = vb.getBoundingClientRect();
      var pct = (e.clientX - r.left) / r.width;
      if (pct < 0) pct = 0;
      if (pct > 1) pct = 1;
      var v = Math.round(pct * 100);
      state.vol = v;
      $('volFill').style.width = v + '%';
      $('volTxt').textContent = v;
      return v;
    }
    vb.addEventListener('touchstart', function (e) {
      dragging = true; volAt(e.touches[0]);
    }, false);
    vb.addEventListener('touchmove', function (e) {
      if (dragging) { volAt(e.touches[0]); e.preventDefault(); }
    }, false);
    vb.addEventListener('touchend', function () {
      if (dragging) { dragging = false; send('player.volume.set', { vol: state.vol }); }
    }, false);
    vb.addEventListener('click', function (e) {
      volAt(e);
      send('player.volume.set', { vol: state.vol });
    });

    function stepVol(delta) {
      var next = (parseInt(state.vol, 10) || 0) + delta;
      if (next < 0) next = 0;
      if (next > 100) next = 100;
      state.vol = next;
      if ($('volFill')) $('volFill').style.width = next + '%';
      if ($('volTxt')) $('volTxt').textContent = next;
      send('player.volume.set', { vol: next });
    }
    if ($('btnVolDown')) $('btnVolDown').onclick = function () { stepVol(-5); };
    if ($('btnVolUp')) $('btnVolUp').onclick = function () { stepVol(5); };
  }

  function bindPlayer() {
    $('btnPlay').onclick = function () {
      if (state.playing) {
        send('player.pause', {}, function (ok) {
          if (ok) { state.playing = false; renderPlay(); } else toast('暂停失败');
        });
      } else {
        send('player.resume', {}, function (ok) {
          if (ok) { state.playing = true; renderPlay(); } else toast('播放失败');
        });
      }
    };
    $('btnNext').onclick = function () { send('player.next'); };
    $('btnPrev').onclick = function () { send('player.prev'); };
    // 模式按钮循环切换
    $('btnMode').onclick = function () {
      var order = [2, 1, 3];
      var i = order.indexOf(state.mode);
      var next = order[(i + 1) % order.length];
      send('player.mode.set', { mode: next }, function (ok) {
        if (ok) { state.mode = next; renderPlay(); toast('播放模式：' + MODE_TXT[next]); }
        else toast('切换模式失败');
      });
    };
    $('btnList').onclick = function () {
      send('player.queue', {}, function (ok, d, err) {
        if (!ok) { toast('播放列表不可用：' + errText(err, 'player.queue')); return; }
        showPlaylist(d);
      });
    };
    var bFav = $('btnFav');
    if (bFav) {
      bFav.onclick = function () { showFavorites(); };
    }
    var bMore = $('btnMore');
    if (bMore) {
      bMore.onclick = function () { openMoreSheet(); };
    }
    var bLrc = $('btnLrcToggle');
    if (bLrc) {
      bLrc.onclick = function () { toggleLrcMode(); };
    }
    var discEl = $('disc');
    if (discEl) {
      discEl.onclick = function () { toggleLrcMode(); };
    }
    var lrcBox = $('lrcBox');
    if (lrcBox) {
      lrcBox.onclick = function () { toggleLrcMode(false); };
    }
    var spPill = $('sleepPill');
    if (spPill) {
      spPill.onclick = function () { openSleepTimer(); };
    }
  }

  // ==================== 唱片 / 歌词切换与封面同步 ====================

  var lrcMode = false;
  var lrcLines = [];
  var lrcTrackKey = '';
  var lrcActiveIdx = -1;
  var lastExtrasKey = '';

  function parsePosTextMs() {
    var pt = $('posTxt');
    if (!pt) return 0;
    var s = String(pt.textContent || '').trim();
    var ps = s.split(':');
    if (ps.length === 2) {
      return (parseInt(ps[0], 10) * 60 + parseInt(ps[1], 10)) * 1000;
    }
    if (ps.length === 3) {
      return (parseInt(ps[0], 10) * 3600 + parseInt(ps[1], 10) * 60 + parseInt(ps[2], 10)) * 1000;
    }
    return 0;
  }

  function toggleLrcMode(force) {
    lrcMode = (force != null) ? !!force : !lrcMode;
    var lb = $('lrcBox');
    var tb = $('btnLrcToggle');
    if (lb) lb.style.display = lrcMode ? 'block' : 'none';
    if (tb) {
      tb.textContent = lrcMode ? '♪ 歌词中' : '♪ 唱片';
      tb.className = 'pillBtn' + (lrcMode ? ' on' : '');
    }
    if (lrcMode) {
      ensureLyricsForCurrent();
      renderLrcHighlight();
    }
  }

  function ensureLyricsForCurrent() {
    var title = $('songName') ? String($('songName').textContent || '').trim() : '';
    var artist = $('singer') ? String($('singer').textContent || '').trim() : '';
    if (!title || title === '未在播放') {
      lrcTrackKey = '';
      lrcLines = [];
      renderLrcList('暂无在播曲目，点下方 ⊞ 更多功能 可搜歌点播');
      return;
    }
    var key = title + '|' + (artist === '--' ? '' : artist);
    if (key === lrcTrackKey && lrcLines.length) {
      renderLrcList();
      return;
    }
    lrcTrackKey = key;
    renderLrcList('正在匹配歌词…');
    send('music.lyrics', { title: title, artist: artist === '--' ? '' : artist }, function (ok, d) {
      if (key !== lrcTrackKey) return;
      if (ok && d) {
        if ($('discCover')) {
          var img = $('discCover');
          if (d.cover) {
            img.onerror = function () { img.style.display = 'none'; };
            img.src = d.cover;
            img.style.display = 'block';
          } else {
            img.style.display = 'none';
            img.src = '';
          }
        }
        lrcLines = d.lines || [];
        renderLrcList(lrcLines.length ? '' : '暂无该曲目歌词，点击可返回唱片');
        renderLrcHighlight();
      } else {
        lrcLines = [];
        renderLrcList('暂无歌词，点击可返回唱片');
      }
    });
  }

  function renderLrcList(emptyMsg) {
    var lb = $('lrcBox');
    if (!lb) return;
    lb.innerHTML = '';
    lrcActiveIdx = -1;
    if (!lrcLines.length) {
      lb.appendChild(el('div', 'lrcEmpty', emptyMsg || '暂无歌词'));
      return;
    }
    for (var i = 0; i < lrcLines.length; i++) {
      var line = el('div', 'lrcLine', lrcLines[i].txt || '');
      line.id = 'lrcRow' + i;
      lb.appendChild(line);
    }
  }

  function renderLrcHighlight() {
    if (!lrcMode || !lrcLines.length) return;
    var lb = $('lrcBox');
    if (!lb) return;
    var ms = parsePosTextMs() + 300;
    var idx = -1;
    for (var i = 0; i < lrcLines.length; i++) {
      if ((lrcLines[i].t || 0) <= ms) idx = i;
      else break;
    }
    if (idx === lrcActiveIdx) return;
    if (lrcActiveIdx >= 0 && $('lrcRow' + lrcActiveIdx)) {
      $('lrcRow' + lrcActiveIdx).className = 'lrcLine';
    }
    lrcActiveIdx = idx;
    if (idx >= 0 && $('lrcRow' + idx)) {
      var row = $('lrcRow' + idx);
      row.className = 'lrcLine on';
      if (row.offsetTop > 70) {
        lb.scrollTop = Math.max(0, row.offsetTop - Math.floor((lb.clientHeight || 180) / 2) + 16);
      }
    }
  }

  function syncPlayerExtras() {
    var title = $('songName') ? String($('songName').textContent || '').trim() : '';
    var artist = $('singer') ? String($('singer').textContent || '').trim() : '';
    var playingKey = title + '|' + artist;
    if (playingKey !== lastExtrasKey) {
      lastExtrasKey = playingKey;
      var coverEl = $('discCover');
      if (!title || title === '未在播放') {
        if (coverEl) { coverEl.style.display = 'none'; coverEl.src = ''; }
        if ($('btnFav')) $('btnFav').className = 'ico sm';
        if (lrcMode) ensureLyricsForCurrent();
      } else {
        send('fav.has', { title: title, artist: artist === '--' ? '' : artist }, function (ok, d) {
          var bf = $('btnFav');
          if (bf) bf.className = 'ico sm' + (ok && d && d.has ? ' favOn' : '');
        });
        ensureLyricsForCurrent();
      }
    }
    if (lrcMode) renderLrcHighlight();
  }

  // ==================== 更多功能底部抽屉（小飞同款 9 宫格） ====================

  function svgTileIcon(kind) {
    var attrs = 'width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"';
    if (kind === 'demand') return '<svg ' + attrs + '><path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg>';
    if (kind === 'search') return '<svg ' + attrs + '><circle cx="11" cy="11" r="7"/><line x1="21" y1="21" x2="16.65" y2="16.65"/></svg>';
    if (kind === 'fav') return '<svg ' + attrs + '><path d="M20.84 4.61a5.5 5.5 0 0 0-7.78 0L12 5.67l-1.06-1.06a5.5 5.5 0 0 0-7.78 7.78l1.06 1.06L12 21.23l7.78-7.78 1.06-1.06a5.5 5.5 0 0 0 0-7.78z"/></svg>';
    if (kind === 'playlists') return '<svg ' + attrs + '><line x1="8" y1="6" x2="21" y2="6"/><line x1="8" y1="12" x2="21" y2="12"/><line x1="8" y1="18" x2="21" y2="18"/><circle cx="4" cy="6" r="1"/><circle cx="4" cy="12" r="1"/><circle cx="4" cy="18" r="1"/></svg>';
    if (kind === 'speaker') return '<svg ' + attrs + '><line x1="4" y1="21" x2="4" y2="14"/><line x1="4" y1="10" x2="4" y2="3"/><line x1="12" y1="21" x2="12" y2="12"/><line x1="12" y1="8" x2="12" y2="3"/><line x1="20" y1="21" x2="20" y2="16"/><line x1="20" y1="12" x2="20" y2="3"/><line x1="1" y1="14" x2="7" y2="14"/><line x1="9" y1="8" x2="15" y2="8"/><line x1="17" y1="16" x2="23" y2="16"/></svg>';
    if (kind === 'sources') return '<svg ' + attrs + '><polyline points="23 4 23 10 17 10"/><path d="M20.49 15a9 9 0 1 1-2.12-9.36L23 10"/></svg>';
    if (kind === 'light') return '<svg ' + attrs + '><path d="M9 18h6"/><path d="M10 22h4"/><path d="M12 2a7 7 0 0 0-4 12.7c.6.5 1 1.3 1 2.3h6c0-1 .4-1.8 1-2.3A7 7 0 0 0 12 2z"/></svg>';
    if (kind === 'hot') return '<svg ' + attrs + '><polygon points="12 2 15.09 8.26 22 9.27 17 14.14 18.18 21.02 12 17.77 5.82 21.02 7 14.14 2 9.27 8.91 8.26 12 2"/></svg>';
    return '<svg ' + attrs + '><path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"/></svg>';
  }

  var MORE_TILES = [
    { id: 'demand', label: '点播音乐', fn: function () { openDemandModal(); } },
    { id: 'search', label: '音乐搜索', fn: function () { openMusicSearch(); } },
    { id: 'fav', label: '小讯收藏', fn: function () { showFavorites(); } },
    { id: 'playlists', label: '我的歌单', fn: function () { openPlaylistsPage(); } },
    { id: 'speaker', label: '调整发音人', fn: function () { openQuickSpeaker(); } },
    { id: 'sources', label: '调整音乐源', fn: function () { openQuickSources(); } },
    { id: 'light', label: '氛围灯', fn: function () { openQuickLight(); } },
    { id: 'hot', label: '热榜推荐', fn: function () { openHotCharts(); } },
    { id: 'sleep', label: '睡眠定时', fn: function () { openSleepTimer(); } }
  ];

  function bindMoreSheet() {
    var grid = $('moreGrid');
    if (grid) {
      grid.innerHTML = '';
      for (var i = 0; i < MORE_TILES.length; i++) {
        (function (it) {
          var btn = el('button', 'moreTile');
          btn.type = 'button';
          btn.id = 'tile-' + it.id;
          var ico = el('div', 'moreIco');
          ico.innerHTML = svgTileIcon(it.id);
          btn.appendChild(ico);
          btn.appendChild(el('div', 'moreLbl', it.label));
          if (it.id === 'sleep') {
            var sub = el('div', 'moreSub', '');
            sub.id = 'tileSleepSub';
            btn.appendChild(sub);
          }
          btn.onclick = function () {
            closeMoreSheet();
            it.fn();
          };
          grid.appendChild(btn);
        })(MORE_TILES[i]);
      }
    }
    var mask = $('moreMask');
    if (mask) {
      mask.onclick = function (e) { if (e.target === mask) closeMoreSheet(); };
    }
    var closeBtn = $('btnMoreClose');
    if (closeBtn) {
      closeBtn.onclick = closeMoreSheet;
    }
    var dlgMask = $('dlgMask');
    if (dlgMask) {
      dlgMask.onclick = function (e) { if (e.target === dlgMask) closeDlg(); };
    }
  }

  function openMoreSheet() {
    refreshSleepBadge();
    var m = $('moreMask');
    if (m) m.style.display = '-webkit-box';
  }

  function closeMoreSheet() {
    var m = $('moreMask');
    if (m) m.style.display = 'none';
  }

  function openDlg(title, builder) {
    var mask = $('dlgMask');
    var box = $('dlgBox');
    if (!mask || !box) return;
    box.innerHTML = '';
    var hd = el('div', 'dlgHd');
    hd.appendChild(el('span', 'dlgTitle', title));
    var cb = el('button', 'sheetClose', '✕');
    cb.type = 'button';
    cb.onclick = closeDlg;
    hd.appendChild(cb);
    box.appendChild(hd);
    builder(box);
    mask.style.display = '-webkit-box';
  }

  function closeDlg() {
    var mask = $('dlgMask');
    if (mask) mask.style.display = 'none';
  }

  // ---- 1. 点播音乐 ----
  function openDemandModal() {
    openDlg('点播音乐', function (box) {
      box.appendChild(el('div', 'hint', '输入歌名或「歌手 + 歌名」，按音源优先级自动搜并推送音箱播放：'));
      var f = el('div', 'field');
      f.style.marginTop = '10px';
      var inp = mkInput('text', 'demandInput', '例如：周杰伦 晴天');
      f.appendChild(inp);
      box.appendChild(f);

      box.appendChild(mkChips([
        { v: '周杰伦 晴天', t: '周杰伦 晴天' },
        { v: '陈奕迅 十年', t: '陈奕迅 十年' },
        { v: '邓紫棋 光年之外', t: '邓紫棋 光年之外' }
      ], function (v) { inp.value = v; }, ''));

      function doDemand(mode) {
        var q = String(inp.value || '').trim();
        if (!q) { toast('请输入歌曲名或歌手'); return; }
        toast('正在点播「' + q + '」…');
        send('music.demand', { q: q, mode: mode }, function (ok, d, err) {
          if (!ok) {
            toast('点播失败：' + errText(err, 'music.demand'));
            return;
          }
          var tr = d && d.track;
          toast((mode === 'next' ? '已安排下一首：' : '正在播放：') + (tr ? tr.title : q));
          closeDlg();
          setTimeout(refreshPlay, 400);
        });
      }
      inp.onkeydown = function (e) { if (e && e.key === 'Enter') doDemand('play'); };

      var row = el('div', 'row2');
      var bNext = el('button', 'btn ghost', '下一首插队');
      bNext.onclick = function () { doDemand('next'); };
      var bPlay = el('button', 'btn', '立即点播');
      bPlay.onclick = function () { doDemand('play'); };
      row.appendChild(bNext);
      row.appendChild(bPlay);
      box.appendChild(row);
    });
  }

  // ---- 2. 音乐搜索（聚合 / 分源 + 喜马拉雅有声书 + 播放全部 / 插队 / 收藏） ----
  var searchState = { src: 'all', kw: '', list: [], books: [] };

  function openMusicSearch() {
    var box = $('subBody');
    $('subTitle').textContent = '音乐搜索';
    box.innerHTML = '';

    var topCard = el('div', 'card');
    var bar = el('div', 'searchBar');
    bar.style.marginTop = '10px';
    var inp = mkInput('text', 'musicSearchInput',
      searchState.src === 'ximalaya' ? '输入书名 / 专辑，如：三体 / 郭德纲' : '输入歌名 / 歌手');
    inp.value = searchState.kw || '';
    var sBtn = el('button', 'btn', '搜索');

    var srcRow = mkChips([
      { v: 'all', t: '全网聚合' },
      { v: 'netease', t: '网易云' },
      { v: 'qq', t: 'QQ 音乐' },
      { v: 'kuwo', t: '酷我' },
      { v: 'navidrome', t: '本地库' },
      { v: 'ximalaya', t: '喜马拉雅' }
    ], function (v) {
      searchState.src = v;
      inp.placeholder = (v === 'ximalaya') ? '输入书名 / 专辑，如：三体 / 郭德纲' : '输入歌名 / 歌手';
      renderResults();
    }, searchState.src);
    topCard.appendChild(srcRow);

    bar.appendChild(inp);
    bar.appendChild(sBtn);
    topCard.appendChild(bar);
    box.appendChild(topCard);

    var resCard = el('div', 'card');
    var hd = el('div', 'hd');
    var hdLbl = el('span', null, '搜索结果');
    var allBtn = el('button', 'actBtn pri', '▶ 播放全部');
    allBtn.style.marginLeft = 'auto';
    allBtn.style.display = 'none';
    allBtn.onclick = function () {
      if (!searchState.list.length) return;
      toast('正在推流 ' + Math.min(searchState.list.length, 25) + ' 首…');
      send('music.play', { items: searchState.list, index: 0 }, function (ok, d, err) {
        if (!ok) toast('播放失败：' + errText(err, 'music.play'));
        else { toast('已开始播放搜索结果'); setTimeout(refreshPlay, 400); }
      });
    };
    hd.appendChild(hdLbl);
    hd.appendChild(allBtn);
    resCard.appendChild(hd);
    var listWrap = el('div', 'list');
    resCard.appendChild(listWrap);
    box.appendChild(resCard);

    function openBookEpisodes(bk, sortVal) {
      var bname = bk.title || bk.name || '未知专辑';
      var bid = bk.id || bk.albumId || '';
      var sortMode = sortVal ? 1 : 0;
      listWrap.innerHTML = '';
      listWrap.appendChild(el('div', 'empty', '正在加载「' + bname + '」剧集列表…'));
      send('book.episodes', { albumId: bid, page: 1, size: 50, sort: sortMode }, function (ok2, d2, err2) {
        listWrap.innerHTML = '';
        allBtn.style.display = 'none';
        var navRow = el('div', 'row');
        navRow.style.marginBottom = '8px';
        navRow.style.gap = '8px';
        var backLk = el('button', 'btn ghost sm', '← 返回专辑列表');
        backLk.type = 'button';
        backLk.onclick = function () { renderResults(); };
        navRow.appendChild(backLk);
        var sortBtn = el('button', 'btn ghost sm', sortMode === 1 ? '当前：最新倒序（切正序）' : '当前：从头正序（看最新）');
        sortBtn.type = 'button';
        sortBtn.onclick = function () { openBookEpisodes(bk, sortMode === 1 ? 0 : 1); };
        navRow.appendChild(sortBtn);
        listWrap.appendChild(navRow);
        if (!ok2) {
          listWrap.appendChild(el('div', 'hint eff warn', (d2 && d2.msg) || errText(err2, 'book.episodes')));
          return;
        }
        var eps = (d2 && d2.episodes) || [];
        hdLbl.textContent = bname + '（' + eps.length + ' 集' + (sortMode === 1 ? ' · 最新' : '') + '）';
        if (!eps.length) {
          listWrap.appendChild(el('div', 'empty', '该专辑暂无可播放分集'));
          return;
        }
        for (var ei = 0; ei < eps.length; ei++) {
          (function (ep, idx) {
            var row = el('div', 'songRow');
            row.appendChild(el('span', 'songIdx', String(idx + 1)));
            var main = el('div', 'songMain');
            main.appendChild(el('div', 'songTitle', ep.title || ('第 ' + (idx + 1) + ' 集')));
            var meta = el('div', 'songMeta');
            meta.appendChild(el('span', 'srcTag', '喜马拉雅'));
            meta.appendChild(document.createTextNode(bname));
            main.appendChild(meta);
            var playEp = function () {
              var u = ep.url || ep.playUrl || '';
              send('book.play', {
                albumId: bid,
                album: bname,
                epIndex: idx,
                episodes: eps,
                url: u,
                title: ep.title || bname,
                author: bname
              }, function (ok3, d3, err3) {
                if (!ok3) toast('播放失败：' + ((d3 && d3.msg) || errText(err3, 'book.play')));
                else { toast('开始播放：' + (ep.title || bname)); setTimeout(refreshPlay, 400); }
              });
            };
            main.onclick = playEp;
            row.appendChild(main);
            var acts = el('div', 'songActs');
            var ebtn = el('button', 'actBtn pri', '播放');
            ebtn.type = 'button';
            ebtn.onclick = function (e) { if (e && e.stopPropagation) e.stopPropagation(); playEp(); };
            acts.appendChild(ebtn);
            row.appendChild(acts);
            listWrap.appendChild(row);
          })(eps[ei], ei);
        }
      });
    }

    function renderBookResults() {
      listWrap.innerHTML = '';
      allBtn.style.display = 'none';
      var books = searchState.books || [];
      hdLbl.textContent = books.length ? ('有声书结果（' + books.length + ' 项）') : '喜马拉雅有声书';
      if (!books.length) {
        listWrap.appendChild(el('div', 'empty', searchState.kw
          ? '未搜到相关有声书，请确认「设备 → 音源 → 有声书」已启用并填写服务地址'
          : '输入书名或主播名搜喜马拉雅专辑'));
        return;
      }
      for (var bi = 0; bi < books.length; bi++) {
        (function (bk, idx) {
          var row = el('div', 'songRow');
          row.appendChild(el('span', 'songIdx', String(idx + 1)));
          var bname = bk.title || bk.name || '未知专辑';
          var main = el('div', 'songMain');
          main.appendChild(el('div', 'songTitle', bname));
          var meta = el('div', 'songMeta');
          meta.appendChild(el('span', 'srcTag', '喜马拉雅'));
          var subTxt = bk.intro || bk.anchor || bk.author || (bk.tracks ? (bk.tracks + ' 集') : '点击选集播放');
          meta.appendChild(document.createTextNode(String(subTxt).slice(0, 40)));
          main.appendChild(meta);
          main.onclick = function () { openBookEpisodes(bk); };
          row.appendChild(main);
          var acts = el('div', 'songActs');
          var bplay = el('button', 'actBtn pri', '选集');
          bplay.type = 'button';
          bplay.onclick = function (e) { if (e && e.stopPropagation) e.stopPropagation(); openBookEpisodes(bk); };
          acts.appendChild(bplay);
          row.appendChild(acts);
          listWrap.appendChild(row);
        })(books[bi], bi);
      }
    }

    function renderResults() {
      if (searchState.src === 'ximalaya') {
        renderBookResults();
        return;
      }
      listWrap.innerHTML = '';
      var arr = searchState.list || [];
      allBtn.style.display = arr.length ? 'inline-block' : 'none';
      hdLbl.textContent = arr.length ? ('搜索结果（' + arr.length + ' 首）') : '搜索结果';
      if (!arr.length) {
        listWrap.appendChild(el('div', 'empty', searchState.kw ? '暂无匹配曲目，可切换其他音源试试' : '输入关键词点击搜索'));
        return;
      }
      renderTrackRows(listWrap, arr, function (it, idx) {
        toast('正在准备「' + (it.title || '') + '」…');
        send('music.play', { items: arr, index: idx }, function (ok, d, err) {
          if (!ok) toast('播放失败：' + errText(err, 'music.play'));
          else { toast('正在播放：' + (it.title || '')); setTimeout(refreshPlay, 400); }
        });
      });
    }

    function runSearch() {
      var kw = String(inp.value || '').trim();
      if (!kw) { toast(searchState.src === 'ximalaya' ? '请输入书名关键词' : '请输入搜索关键词'); return; }
      searchState.kw = kw;
      sBtn.disabled = true;
      sBtn.textContent = '搜索中…';
      listWrap.innerHTML = '';
      if (searchState.src === 'ximalaya') {
        listWrap.appendChild(el('div', 'empty', '正在检索喜马拉雅有声书…'));
        send('book.search', { q: kw, n: 15 }, function (ok, d, err) {
          sBtn.disabled = false;
          sBtn.textContent = '搜索';
          if (!ok) {
            listWrap.innerHTML = '';
            allBtn.style.display = 'none';
            hdLbl.textContent = '喜马拉雅有声书';
            listWrap.appendChild(el('div', 'hint eff warn', (d && d.msg) || errText(err, 'book.search')));
            searchState.books = [];
            return;
          }
          searchState.books = (d && d.books) || [];
          renderResults();
        });
        return;
      }
      listWrap.appendChild(el('div', 'empty', '正在跨源检索中…'));
      send('music.search', { q: kw, source: searchState.src, limit: 25 }, function (ok, d, err) {
        sBtn.disabled = false;
        sBtn.textContent = '搜索';
        if (!ok) {
          toast('搜索失败：' + errText(err, 'music.search'));
          searchState.list = [];
        } else {
          searchState.list = (d && d.items) || [];
        }
        renderResults();
      });
    }

    sBtn.onclick = runSearch;
    inp.onkeydown = function (e) { if (e && e.key === 'Enter') runSearch(); };
    renderResults();
    $('sub').style.display = 'block';
    $('sub').scrollTop = 0;
  }

  function renderTrackRows(container, items, onPlayItem) {
    for (var i = 0; i < items.length; i++) {
      (function (it, idx) {
        var row = el('div', 'songRow');
        row.appendChild(el('span', 'songIdx', String(idx + 1)));

        var main = el('div', 'songMain');
        main.appendChild(el('div', 'songTitle', it.title || '未命名'));
        var meta = el('div', 'songMeta');
        if (it.sourceName) meta.appendChild(el('span', 'srcTag', it.sourceName));
        meta.appendChild(document.createTextNode((it.artist || '未知歌手') + (it.album ? ' · ' + it.album : '')));
        main.appendChild(meta);
        main.onclick = function () { onPlayItem(it, idx); };
        row.appendChild(main);

        var acts = el('div', 'songActs');
        var bNext = el('button', 'actBtn', '插队');
        bNext.type = 'button';
        bNext.onclick = function (e) {
          if (e && e.stopPropagation) e.stopPropagation();
          send('music.insertNext', { item: it }, function (ok, d, err) {
            toast(ok ? ('下一首将播：' + (it.title || '')) : ('插队失败：' + errText(err, 'music.insertNext')));
          });
        };
        var bFav = el('button', 'actBtn', '★');
        bFav.type = 'button';
        bFav.onclick = function (e) {
          if (e && e.stopPropagation) e.stopPropagation();
          send('fav.add', {
            title: it.title || '', artist: it.artist || '',
            source: it.source || '', id: it.id || '', url: it.url || ''
          }, function (ok, d, err) {
            if (ok) toast(d && d.added ? '已加入收藏' : '已在收藏中');
            else toast('收藏失败：' + errText(err, 'fav.add'));
          });
        };
        acts.appendChild(bNext);
        acts.appendChild(bFav);
        row.appendChild(acts);
        container.appendChild(row);
      })(items[i], i);
    }
  }

  // ---- 3. 我的歌单 ----
  var plSource = 'netease';

  function openPlaylistsPage() {
    var box = $('subBody');
    $('subTitle').textContent = '我的歌单';
    box.innerHTML = '';

    var barCard = el('div', 'card');
    barCard.appendChild(mkChips([
      { v: 'netease', t: '网易云音乐' },
      { v: 'qq', t: 'QQ 音乐' },
      { v: 'navidrome', t: 'Navidrome 本地库' },
      { v: 'netease_podcast', t: '网易播客' }
    ], function (v) { plSource = v; podRow.style.display = (v === 'netease_podcast') ? 'flex' : 'none'; loadPls(); }, plSource));
    var podRow = el('div', 'row2');
    podRow.style.marginTop = '8px';
    podRow.style.display = (plSource === 'netease_podcast') ? 'flex' : 'none';
    var podIn = mkInput('text', 'pod-q', '搜网易播客名称，如：故事FM / 郭德纲');
    podIn.style.flex = '1';
    var podBtn = el('button', 'btn sm', '搜播客');
    podBtn.style.flex = 'none';
    podRow.appendChild(podIn);
    podRow.appendChild(podBtn);
    barCard.appendChild(podRow);
    podBtn.onclick = function () {
      var q = (podIn.value || '').replace(/^\s+|\s+$/g, '');
      if (!q) { loadPls(); return; }
      wrap.innerHTML = '';
      wrap.appendChild(el('div', 'empty', '正在搜索网易播客…'));
      send('music.podcast.search', { q: q, limit: 15 }, function (ok, d, err) {
        wrap.innerHTML = '';
        if (!ok || !d || !(d.items || []).length) {
          wrap.appendChild(el('div', 'empty', ok ? '未搜到相关播客' : errText(err, 'music.podcast.search')));
          return;
        }
        drawListCard('播客搜索结果', d.items);
      });
    };
    var tip = el('div', 'hint', '');
    barCard.appendChild(tip);
    box.appendChild(barCard);

    var wrap = el('div');
    box.appendChild(wrap);

    function drawListCard(title, arr) {
      if (!arr || !arr.length) return;
      var c = el('div', 'card');
      c.appendChild(el('div', 'hd', title));
      for (var i = 0; i < arr.length; i++) {
        (function (pl) {
          var row = el('div', 'plCard');
          var th = el('div', 'plThumb', '');
          if (pl.pic) {
            var im = document.createElement('img');
            im.src = pl.pic;
            im.onerror = function () { th.textContent = '♫'; };
            th.appendChild(im);
          } else {
            th.textContent = '♫';
          }
          row.appendChild(th);
          var inf = el('div', 'plInfo');
          inf.appendChild(el('b', null, pl.title || '未命名歌单'));
          inf.appendChild(el('em', null, (pl.count || 0) + ' 首 · 点击浏览曲目'));
          row.appendChild(inf);
          row.appendChild(el('span', 'a', '›'));
          row.onclick = function () { openPlaylistTracks(pl.source || plSource, pl.id, pl.title); };
          c.appendChild(row);
        })(arr[i]);
      }
      wrap.appendChild(c);
    }

    function loadPls() {
      wrap.innerHTML = '';
      wrap.appendChild(el('div', 'empty', '正在读取歌单…'));
      tip.textContent = '';
      send('music.playlists', { source: plSource }, function (ok, d, err) {
        wrap.innerHTML = '';
        if (!ok || !d) {
          wrap.appendChild(el('div', 'empty', '加载失败：' + errText(err, 'music.playlists')));
          return;
        }
        if (d.note) tip.textContent = d.note;
        var ul = d.userLists || [];
        var ft = d.featured || [];
        drawListCard('我的 / 同步歌单', ul);
        drawListCard('精选 / 推荐歌单', ft);
        if (!ul.length && !ft.length) {
          wrap.appendChild(el('div', 'empty', d.note || '暂无歌单'));
        }
      });
    }

    loadPls();
    $('sub').style.display = 'block';
    $('sub').scrollTop = 0;
  }

  function openPlaylistTracks(src, id, title) {
    var box = $('subBody');
    $('subTitle').textContent = title || '歌单详情';
    box.innerHTML = '';

    var c = el('div', 'card');
    var hd = el('div', 'hd');
    var hTxt = el('span', null, '曲目列表');
    var pAll = el('button', 'actBtn pri', '▶ 播放全部');
    pAll.style.marginLeft = 'auto';
    pAll.style.display = 'none';
    hd.appendChild(hTxt);
    hd.appendChild(pAll);
    c.appendChild(hd);
    var lw = el('div');
    lw.appendChild(el('div', 'empty', '正在加载歌单曲目…'));
    c.appendChild(lw);
    box.appendChild(c);

    send('music.playlist.tracks', { source: src, id: id }, function (ok, d, err) {
      lw.innerHTML = '';
      if (!ok || !d || !(d.items || []).length) {
        lw.appendChild(el('div', 'empty', '暂无曲目：' + errText(err, 'music.playlist.tracks')));
        return;
      }
      var arr = d.items;
      hTxt.textContent = '共 ' + arr.length + ' 首';
      pAll.style.display = 'inline-block';
      pAll.onclick = function () {
        toast('正在推流整张歌单…');
        send('music.play', { items: arr, index: 0 }, function (ok2, d2, err2) {
          toast(ok2 ? '开始播放歌单' : ('播放失败：' + errText(err2, 'music.play')));
          if (ok2) setTimeout(refreshPlay, 400);
        });
      };
      renderTrackRows(lw, arr, function (it, idx) {
        toast('正在加载「' + (it.title || '') + '」…');
        send('music.play', { items: arr, index: idx }, function (ok2, d2, err2) {
          toast(ok2 ? ('正在播放：' + (it.title || '')) : ('播放失败：' + errText(err2, 'music.play')));
          if (ok2) setTimeout(refreshPlay, 400);
        });
      });
    });
  }

  // ---- 4. 热榜推荐 ----
  var hotState = { src: 'netease', board: 'hot' };

  function openHotCharts() {
    var box = $('subBody');
    $('subTitle').textContent = '热榜推荐';
    box.innerHTML = '';

    var topCard = el('div', 'card');
    topCard.appendChild(mkChips([
      { v: 'netease', t: '网易云榜单' },
      { v: 'qq', t: 'QQ 音乐榜单' }
    ], function (v) { hotState.src = v; loadHot(); }, hotState.src));
    var bRow = mkChips([
      { v: 'hot', t: '热歌榜' },
      { v: 'new', t: '新歌榜' },
      { v: 'soar', t: '飙升榜' }
    ], function (v) { hotState.board = v; loadHot(); }, hotState.board);
    bRow.style.marginTop = '8px';
    topCard.appendChild(bRow);
    box.appendChild(topCard);

    var resCard = el('div', 'card');
    var hd = el('div', 'hd');
    var hTxt = el('span', null, '榜单曲目');
    var bAll = el('button', 'actBtn pri', '▶ 播放整榜');
    bAll.style.marginLeft = 'auto';
    bAll.style.display = 'none';
    hd.appendChild(hTxt);
    hd.appendChild(bAll);
    resCard.appendChild(hd);
    var lw = el('div');
    resCard.appendChild(lw);
    box.appendChild(resCard);

    function loadHot() {
      lw.innerHTML = '';
      lw.appendChild(el('div', 'empty', '正在拉取最新榜单…'));
      bAll.style.display = 'none';
      send('music.hot', { source: hotState.src, board: hotState.board, limit: 30 }, function (ok, d, err) {
        lw.innerHTML = '';
        if (!ok || !d || !(d.items || []).length) {
          lw.appendChild(el('div', 'empty', '榜单暂不可用：' + errText(err, 'music.hot')));
          return;
        }
        var arr = d.items;
        hTxt.textContent = '榜单 TOP ' + arr.length;
        bAll.style.display = 'inline-block';
        bAll.onclick = function () {
          toast('正在解析榜单并推流…');
          send('music.play', { items: arr, index: 0 }, function (ok2, d2, err2) {
            toast(ok2 ? '开始播放热榜' : ('播放失败：' + errText(err2, 'music.play')));
            if (ok2) setTimeout(refreshPlay, 400);
          });
        };
        renderTrackRows(lw, arr, function (it, idx) {
          toast('正在准备「' + (it.title || '') + '」…');
          send('music.play', { items: arr, index: idx }, function (ok2, d2, err2) {
            toast(ok2 ? ('正在播放：' + (it.title || '')) : ('播放失败：' + errText(err2, 'music.play')));
            if (ok2) setTimeout(refreshPlay, 400);
          });
        });
      });
    }

    loadHot();
    $('sub').style.display = 'block';
    $('sub').scrollTop = 0;
  }

  // ---- 5. 快捷调整发音人 ----
  function openQuickSpeaker() {
    openDlg('调整发音人', function (box) {
      var list = el('div');
      list.appendChild(el('div', 'empty', '正在读取当前音色…'));
      box.appendChild(list);

      send('voice.speaker.options', {}, function (ok, d) {
        list.innerHTML = '';
        var arr = (ok && d && d.speakers) || [
          { v: 'SWEET', t: '萱萱 · 甜美女声（默认）' },
          { v: 'FEMALE', t: '小雯 · 标准女声' },
          { v: 'CHILDREN', t: '糖糖 · 活泼童声' },
          { v: 'LZL', t: '玲玲 · 知性女声' },
          { v: 'MALE', t: '小峰 · 浑厚男声' },
          { v: 'TIANTIAN', t: '天天 · 清亮男声' }
        ];
        var cur = (d && d.current) || 'SWEET';
        for (var i = 0; i < arr.length; i++) {
          (function (sp) {
            var card = el('div', 'spkCard' + (sp.v === cur ? ' on' : ''));
            var info = el('div', 'spkInfo');
            var parts = String(sp.t || sp.v).split(' · ');
            info.appendChild(el('b', null, parts[0]));
            info.appendChild(el('em', null, parts[1] || sp.v));
            card.appendChild(info);
            var bTry = el('button', 'actBtn', '试听');
            bTry.type = 'button';
            bTry.onclick = function (e) {
              if (e && e.stopPropagation) e.stopPropagation();
              send('voice.speaker.preview', { speaker: sp.v }, function (ok2) {
                toast(ok2 ? '试听语音已发出…' : '试听未响应');
              });
            };
            card.appendChild(bTry);
            card.onclick = function () {
              send('voice.speaker.set', { speaker: sp.v }, function (ok2, d2, err2) {
                if (!ok2) { toast('切换失败：' + errText(err2, 'voice.speaker.set')); return; }
                toast('已切换发音人：' + parts[0]);
                closeDlg();
              });
            };
            list.appendChild(card);
          })(arr[i]);
        }
      });
    });
  }

  // ---- 6. 快捷调整音乐源 ----
  function openQuickSources() {
    if (CFG['music.online.mode'] === 'docker_agg') {
      toast('当前为聚合音乐 API 模式，快速切换音源不适用');
      openDlg('调整音乐源', function (box) {
        var boxMsg = el('div', 'guideBox warn');
        boxMsg.id = 'quickSourcesNotApp';
        boxMsg.innerHTML = '<b>不适用：当前在线音乐处于「聚合音乐 API」模式</b><br>'
          + '聚合音乐 API 由单容器统一调度网易云、QQ、酷狗、酷我、汽水等平台检索，分平台快速切换与优先级排序不适用。<br>'
          + '如需按平台独立控制与排序，请在「音源设置 → 在线音乐」切换为「多容器 API」。';
        box.appendChild(boxMsg);
        var row = el('div', 'row2');
        var goBtn = el('button', 'btn', '前往音源设置');
        goBtn.onclick = function () { closeDlg(); openSub('music'); };
        var clsBtn = el('button', 'btn ghost', '知道了');
        clsBtn.onclick = closeDlg;
        row.appendChild(goBtn);
        row.appendChild(clsBtn);
        box.appendChild(row);
      });
      return;
    }
    openDlg('调整音乐源', function (box) {
      var list = el('div');
      list.appendChild(el('div', 'empty', '正在读取音源状态…'));
      box.appendChild(list);

      function render(srcs, meta) {
        list.innerHTML = '';
        if (meta && meta.applicable === false) {
          var na = el('div', 'guideBox warn');
          na.id = 'quickSourcesNotApp';
          na.textContent = meta.note || '当前为聚合音乐 API 模式，分平台开关与优先级排序不适用。';
          list.appendChild(na);
        }
        for (var i = 0; i < srcs.length; i++) {
          (function (s, idx) {
            var row = el('div', 'spkCard' + (idx === 0 && s.enabled ? ' on' : ''));
            var info = el('div', 'spkInfo');
            var badge = idx === 0 ? ' · 当前首选' : '';
            info.appendChild(el('b', null, s.name + badge));
            var stTxt = s.enabled ? '已启用' : '未启用';
            if (s.nick) stTxt += ' · ' + s.nick;
            else if (s.hasApi) stTxt += ' · 已配服务地址';
            info.appendChild(el('em', null, stTxt));
            row.appendChild(info);

            var acts = el('div', 'songActs');
            if (idx > 0) {
              var bTop = el('button', 'actBtn pri', '首选');
              bTop.type = 'button';
              bTop.onclick = function (e) {
                if (e && e.stopPropagation) e.stopPropagation();
                srcs.splice(idx, 1);
                srcs.unshift(s);
                s.enabled = true;
                saveQuickSources(srcs);
              };
              acts.appendChild(bTop);
            }
            var bTgl = el('button', 'actBtn', s.enabled ? '停用' : '启用');
            bTgl.type = 'button';
            bTgl.onclick = function (e) {
              if (e && e.stopPropagation) e.stopPropagation();
              s.enabled = !s.enabled;
              saveQuickSources(srcs);
            };
            acts.appendChild(bTgl);
            row.appendChild(acts);
            list.appendChild(row);
          })(srcs[i], i);
        }
        var fullBtn = el('button', 'btn ghost', '打开完整音源与扫码配置');
        fullBtn.style.marginTop = '8px';
        fullBtn.style.width = '100%';
        fullBtn.onclick = function () { closeDlg(); openSub('music'); };
        list.appendChild(fullBtn);
      }

      function saveQuickSources(srcs) {
        var payload = { order: '' };
        var ord = [];
        for (var i = 0; i < srcs.length; i++) {
          ord.push(srcs[i].id);
          payload[srcs[i].id] = !!srcs[i].enabled;
        }
        payload.order = ord.join(',');
        send('music.sources.set', payload, function (ok, d) {
          if (ok && d && d.sources) {
            render(d.sources, d);
            toast('音源优先级已更新');
            loadConfig();
          } else {
            toast('更新失败');
          }
        });
      }

      send('music.sources.get', {}, function (ok, d) {
        if (!ok || !d || !d.sources) {
          list.innerHTML = '';
          list.appendChild(el('div', 'empty', '读取音源失败'));
          return;
        }
        render(d.sources, d);
      });
    });
  }

  // ---- 7. 快捷氛围灯 ----
  function openQuickLight() {
    openDlg('氛围灯快捷控制', function (box) {
      var wrap = el('div');
      box.appendChild(wrap);
      send('light.state', {}, function (ok, st) {
        var on = !!(st && st.powered);
        var curEff = (st && st.effect) || 'mono';
        var curColor = (st && st.color) || '#4C8DFF';
        var curBri = (st && st.brightness) || 80;

        var kv = el('div', 'kv');
        kv.appendChild(el('span', null, '氛围灯开关'));
        var sw = el('label', 'sw');
        var cb = document.createElement('input');
        cb.type = 'checkbox';
        cb.checked = on;
        sw.appendChild(cb);
        sw.appendChild(el('i'));
        kv.appendChild(sw);
        wrap.appendChild(kv);
        cb.onchange = function () {
          send('light.power', { on: this.checked }, function (ok2) {
            toast(ok2 ? (cb.checked ? '已打开氛围灯' : '已关闭氛围灯') : '切换失败');
          });
        };

        wrap.appendChild(el('div', 'hint', '灯效模式：'));
        wrap.appendChild(mkChips([
          { v: 'mono', t: '单色' },
          { v: 'rainbow', t: '七彩' },
          { v: 'rotate', t: '旋转' },
          { v: 'pulse', t: '律动' }
        ], function (eff) {
          curEff = eff;
          send('light.effect', { effect: eff, color: curColor }, function (ok2, d2, err2) {
            if (ok2) cb.checked = true;
            toast(ok2 ? '灯效已应用' : ('设置失败：' + errText(err2, 'light.effect')));
          });
        }, curEff));

        wrap.appendChild(el('div', 'hint', '颜色：'));
        var swRow = el('div', 'swatchRow');
        var colors = ['#4C8DFF', '#FF3B30', '#34C759', '#FF9F0A', '#AF52DE', '#FFFFFF'];
        for (var i = 0; i < colors.length; i++) {
          (function (hex) {
            var sb = el('button', 'swatch' + (hex.toUpperCase() === curColor.toUpperCase() ? ' on' : ''));
            sb.type = 'button';
            sb.style.background = hex;
            sb.onclick = function () {
              curColor = hex;
              var targetEff = (curEff === 'pulse') ? 'pulse' : 'mono';
              curEff = targetEff;
              send('light.effect', { effect: targetEff, color: hex }, function (ok2) {
                if (ok2) { cb.checked = true; toast('颜色已更新'); }
              });
            };
            swRow.appendChild(sb);
          })(colors[i]);
        }
        wrap.appendChild(swRow);

        wrap.appendChild(el('div', 'hint', '亮度：'));
        wrap.appendChild(mkChips([
          { v: 25, t: '25%' }, { v: 50, t: '50%' }, { v: 80, t: '80%' }, { v: 100, t: '100%' }
        ], function (v) {
          send('light.brightness', { value: parseInt(v, 10) }, function (ok2) {
            if (ok2) toast('亮度 ' + v + '%');
          });
        }, curBri));
      });
    });
  }

  // ---- 8. 睡眠定时 ----
  function openSleepTimer() {
    openDlg('睡眠定时暂停', function (box) {
      var stLine = el('div', 'hint', '正在查询定时状态…');
      box.appendChild(stLine);
      var offCb;
      var kv = el('div', 'kv');
      kv.style.marginTop = '8px';
      kv.appendChild(el('span', null, '到点后同步关闭氛围灯'));
      var sw = el('label', 'sw');
      offCb = document.createElement('input');
      offCb.type = 'checkbox';
      sw.appendChild(offCb);
      sw.appendChild(el('i'));
      kv.appendChild(sw);
      box.appendChild(kv);

      box.appendChild(mkChips([
        { v: 0, t: '关闭定时' },
        { v: 15, t: '15 分钟' },
        { v: 30, t: '30 分钟' },
        { v: 45, t: '45 分钟' },
        { v: 60, t: '60 分钟' },
        { v: 90, t: '90 分钟' }
      ], function (min) {
        send('sleep.timer.set', { minutes: parseInt(min, 10), offLight: !!offCb.checked }, function (ok, d) {
          if (!ok) { toast('设置失败'); return; }
          updateSleepUi(d);
          toast(parseInt(min, 10) > 0 ? ('将在 ' + min + ' 分钟后暂停播放') : '已取消睡眠定时');
          closeDlg();
        });
      }, -1));

      send('sleep.timer.get', {}, function (ok, d) {
        updateSleepUi(d);
        if (ok && d) {
          offCb.checked = !!d.offLight;
          stLine.textContent = d.active
            ? ('剩余 ' + fmtTime(d.remainingSec || 0) + ' 后暂停播放')
            : '当前未设置睡眠定时';
        }
      });
    });
  }

  function updateSleepUi(d) {
    var pill = $('sleepPill');
    var sub = $('tileSleepSub');
    if (d && d.active && d.remainingSec > 0) {
      var txt = fmtTime(d.remainingSec);
      if (pill) { pill.style.display = 'inline-block'; pill.textContent = '🌙 ' + txt; }
      if (sub) sub.textContent = txt;
    } else {
      if (pill) pill.style.display = 'none';
      if (sub) sub.textContent = '';
    }
  }

  function refreshSleepBadge() {
    send('sleep.timer.get', {}, function (ok, d) {
      if (ok) updateSleepUi(d);
    });
  }

  function showFavorites() {
    var box = $('subBody');
    $('subTitle').textContent = '收藏歌单';
    box.innerHTML = '';

    var topCard = el('div', 'card');
    topCard.appendChild(el('div', 'hd', '当前曲目与收藏'));
    var addCurBtn = el('button', 'btn', '★ 收藏当前播放歌曲');
    addCurBtn.onclick = function () {
      if (!state.songName || state.songName === '未在播放') {
        toast('当前没有在播放歌曲');
        return;
      }
      send('fav.add', {
        title: state.songName,
        artist: (state.singer && state.singer !== '--') ? state.singer : '',
        url: state.url || ''
      }, function (ok, d, err) {
        if (!ok) { toast('收藏失败：' + errText(err, 'fav.add')); return; }
        toast(d && d.added ? '已加入收藏' : '该歌曲已在收藏中');
        loadFavList(listCard);
      });
    };
    topCard.appendChild(addCurBtn);
    box.appendChild(topCard);

    var listCard = el('div', 'card');
    listCard.appendChild(el('div', 'hd', '已收藏曲目'));
    box.appendChild(listCard);
    loadFavList(listCard);
    $('sub').style.display = 'block';
  }

  function loadFavList(listCard) {
    while (listCard.childNodes.length > 1) listCard.removeChild(listCard.lastChild);
    var loading = el('div', 'hint', '正在加载收藏…');
    listCard.appendChild(loading);
    send('fav.list', {}, function (ok, d, err) {
      if (loading.parentNode) loading.parentNode.removeChild(loading);
      if (!ok) {
        listCard.appendChild(el('div', 'empty', '读取失败：' + errText(err, 'fav.list')));
        return;
      }
      var items = (d && d.items) || [];
      if (!items.length) {
        listCard.appendChild(el('div', 'empty', '暂无收藏歌曲'));
        return;
      }
      for (var i = 0; i < items.length; i++) {
        (function (it, idx) {
          var row = el('div', 'li');
          row.appendChild(el('span', 'n', (idx + 1) + '. ' + (it.title || '未知') + (it.artist ? ' · ' + it.artist : '')));
          var ops = el('div', 'row2');
          ops.style.flex = 'none';
          var pb = el('button', 'btn sm', '播放');
          pb.onclick = function () {
            send('fav.play', { index: idx, reverse: false }, function (ok2, d2, err2) {
              if (!ok2) toast('播放失败：' + errText(err2, 'fav.play'));
              else toast('开始播放收藏：' + (it.title || ''));
            });
          };
          var db = el('button', 'btn ghost sm', '移除');
          db.onclick = function () {
            send('fav.remove', { k: it.k, title: it.title, artist: it.artist }, function (ok3) {
              if (ok3) { toast('已移除'); loadFavList(listCard); }
            });
          };
          ops.appendChild(pb);
          ops.appendChild(db);
          row.appendChild(ops);
          listCard.appendChild(row);
        })(items[i], i);
      }
    });
  }

  function showPlaylist(d) {
    var items = (d && (d.queue || d.items || d.list)) || [];
    var curIdx = d && d.index != null ? d.index : -1;
    var box = $('subBody');
    $('subTitle').textContent = '播放队列（' + items.length + ' 首）';
    box.innerHTML = '';

    var topCard = el('div', 'card');
    var topRow = el('div', 'row');
    var bRef = el('button', 'btn ghost', '↻ 刷新');
    bRef.onclick = function () {
      send('player.queue', {}, function (ok, d2) {
        if (ok) showPlaylist(d2);
      });
    };
    var bLoc = el('button', 'btn soft', '定位当前');
    bLoc.id = 'btnLocateCur';
    bLoc.onclick = function () {
      var pEl = card.querySelector('.songRow.playing');
      if (pEl && pEl.scrollIntoView) pEl.scrollIntoView({ behavior: 'smooth', block: 'center' });
      else toast(curIdx >= 0 ? '当前高亮第 ' + (curIdx + 1) + ' 首' : '暂无在播曲目');
    };
    var bAddMore = el('button', 'btn', '+ 搜歌加歌');
    bAddMore.onclick = function () { openMusicSearch(); };
    topRow.appendChild(bRef);
    topRow.appendChild(bLoc);
    topRow.appendChild(bAddMore);
    topCard.appendChild(topRow);
    box.appendChild(topCard);

    var card = el('div', 'card');
    if (!items.length) {
      card.appendChild(el('div', 'empty', '当前播放队列为空，去搜歌或打开热榜听听看吧'));
    } else {
      for (var i = 0; i < items.length; i++) {
        var it = items[i];
        var isCur = i === curIdx;
        var row = el('div', 'songRow' + (isCur ? ' playing' : ''));
        row.appendChild(el('span', 'songIdx', isCur ? '♪' : String(i + 1)));

        var name = typeof it === 'string' ? it : (it.title || it.name || '未知');
        var sub = (typeof it === 'object' && it && it.artist) ? it.artist : '';
        var main = el('div', 'songMain');
        main.appendChild(el('div', 'songTitle', name));
        if (sub) main.appendChild(el('div', 'songMeta', sub));
        if (typeof it === 'object' && it) {
          (function (idx, songObj) {
            main.onclick = function () {
              send('player.playIndex', { index: idx }, function (ok) {
                if (ok) { toast('已切到第 ' + (idx + 1) + ' 首'); setTimeout(refreshPlay, 300); }
                else toast('切歌失败');
              });
            };
          })(i, it);
        }
        row.appendChild(main);

        if (typeof it === 'object' && it) {
          (function (idx, songObj) {
            var acts = el('div', 'songActs');
            if (idx > 0) {
              var bUp = el('button', 'actBtn', '↑');
              bUp.type = 'button';
              bUp.onclick = function () {
                send('player.queue.move', { from: idx, to: idx - 1 }, function (ok) {
                  if (ok) { send('player.queue', {}, function (ok2, d2) { if (ok2) showPlaylist(d2); }); }
                  else toast('队列调整失败');
                });
              };
              acts.appendChild(bUp);
            }
            var bDel = el('button', 'actBtn', '✕');
            bDel.type = 'button';
            bDel.onclick = function () {
              send('player.queue.remove', { index: idx }, function (ok) {
                if (ok) { toast('已移除'); send('player.queue', {}, function (ok2, d2) { if (ok2) showPlaylist(d2); }); }
                else toast('移除失败');
              });
            };
            acts.appendChild(bDel);
            row.appendChild(acts);
          })(i, it);
        }
        card.appendChild(row);
      }
    }
    box.appendChild(card);
    $('sub').style.display = 'block';
  }

  // ==================== 屏幕镜像 ====================

  var screenOn = false;
  var screenBusy = false;
  var lastFrameUrl = null;

  function handleBinary(buf) {
    if (!screenOn || screenBusy) return;
    screenBusy = true;
    var view = new Uint8Array(buf);
    var imgBytes = view.subarray(4);   // 前 4 字节是 seq
    var isJpeg = imgBytes.length > 2 && imgBytes[0] === 0xFF && imgBytes[1] === 0xD8;
    var blob = new Blob([imgBytes], { type: isJpeg ? 'image/jpeg' : 'image/png' });
    var url = URL.createObjectURL(blob);
    var img = $('screenImg');
    var old = lastFrameUrl;
    img.onload = function () {
      screenBusy = false;
      // 必须释放，老内核不释放几秒就爆内存
      if (old) URL.revokeObjectURL(old);
    };
    img.onerror = function () {
      screenBusy = false;
      URL.revokeObjectURL(url);
    };
    lastFrameUrl = url;
    img.src = url;
    img.style.display = 'block';
    $('screenHold').style.display = 'none';
  }

  function onScreenEvent(d) {
    if (!d) return;
    if (d.playing === false) {
      screenOn = false;
      screenBusy = false;
      $('screenTag').textContent = '未开启';
      $('screenImg').style.display = 'none';
      $('screenHold').style.display = 'block';
    }
  }

  function bindScreen() {
    $('btnScreenStart').onclick = function () {
      var fps = 15;
      screenBusy = false;
      send('screen.stream.start', { fps: fps, interval: Math.round(1000 / fps) },
        function (ok, d, err) {
          if (ok) {
            screenOn = true;
            var realFps = (d && d.fps) ? d.fps : fps;
            $('screenTag').textContent = '镜像中 ' + realFps + 'fps';
          } else {
            toast('开启失败：' + errText(err, 'screen.stream.start'));
          }
        });
    };
    $('btnScreenStop').onclick = function () {
      screenOn = false;
      screenBusy = false;
      send('screen.stream.stop');
      $('screenTag').textContent = '未开启';
      $('screenImg').style.display = 'none';
      $('screenHold').style.display = 'block';
    };
    $('btnHome').onclick = function () { send('screen.input.key', { code: 3 }); };
    $('btnBack').onclick = function () { send('screen.input.key', { code: 4 }); };
    $('btnWake').onclick = function () { send('device.wake'); };

    var scr = $('screenImg');
    scr.draggable = false;
    scr.ondragstart = function () { return false; };
    if (scr.style) scr.style.touchAction = 'none';

    var ptr = null;
    function normPt(clientX, clientY) {
      var r = scr.getBoundingClientRect();
      var x = r.width > 0 ? (clientX - r.left) / r.width : 0.5;
      var y = r.height > 0 ? (clientY - r.top) / r.height : 0.5;
      if (x < 0) x = 0; else if (x > 1) x = 1;
      if (y < 0) y = 0; else if (y > 1) y = 1;
      return { x: x, y: y, px: clientX, py: clientY };
    }
    function startPtr(cx, cy) {
      var p = normPt(cx, cy);
      ptr = { x0: p.x, y0: p.y, px0: cx, py0: cy, at: Date.now() };
    }
    function endPtr(cx, cy) {
      if (!ptr) return;
      var p = normPt(cx, cy);
      var dx = cx - ptr.px0;
      var dy = cy - ptr.py0;
      var dt = Date.now() - ptr.at;
      var st = ptr;
      ptr = null;
      if (dx * dx + dy * dy > 324) {
        send('screen.input.swipe', { x1: st.x0, y1: st.y0, x2: p.x, y2: p.y, ms: Math.min(600, Math.max(120, dt)) });
      } else if (dt > 550) {
        send('screen.input.swipe', { x1: st.x0, y1: st.y0, x2: st.x0, y2: st.y0, ms: 700 });
      } else {
        send('screen.input.tap', { x: p.x, y: p.y });
      }
    }
    if (scr.addEventListener) {
      scr.addEventListener('mousedown', function (e) {
        if (e.button !== 0) return;
        if (e.preventDefault) e.preventDefault();
        startPtr(e.clientX, e.clientY);
      });
      var upTarget = window.addEventListener ? window : document;
      if (upTarget && upTarget.addEventListener) {
        upTarget.addEventListener('mouseup', function (e) {
          if (ptr) endPtr(e.clientX, e.clientY);
        });
      } else {
        scr.addEventListener('mouseup', function (e) {
          if (ptr) endPtr(e.clientX, e.clientY);
        });
      }
      scr.addEventListener('touchstart', function (e) {
        if (!e.touches || !e.touches.length) return;
        if (e.preventDefault) e.preventDefault();
        startPtr(e.touches[0].clientX, e.touches[0].clientY);
      });
      scr.addEventListener('touchend', function (e) {
        if (!ptr) return;
        if (e.preventDefault) e.preventDefault();
        var t = (e.changedTouches && e.changedTouches[0]) || null;
        endPtr(t ? t.clientX : ptr.px0, t ? t.clientY : ptr.py0);
      });
    } else {
      scr.onclick = function (e) {
        var p = normPt(e.clientX, e.clientY);
        send('screen.input.tap', { x: p.x, y: p.y });
      };
    }

    // 语音喊话（让音箱直接朗读输入文本，照小飞屏幕页实用入口）
    var scrPage = $('pg-screen');
    if (scrPage && !$('speakCard')) {
      var spCard = el('div', 'card');
      spCard.id = 'speakCard';
      spCard.appendChild(el('div', 'hd', '语音喊话 / 文本朗读'));
      var sBar = el('div', 'searchBar');
      var spIn = mkInput('text', 'ttsSpeakInput', '输入让音箱播报的话…');
      var spBtn = el('button', 'btn', '播报');
      spBtn.type = 'button';
      spBtn.onclick = function () {
        var txt = String(spIn.value || '').trim();
        if (!txt) { toast('请输入播报文字'); return; }
        spBtn.disabled = true;
        send('voice.speak', { text: txt }, function (ok, d, err) {
          spBtn.disabled = false;
          if (ok) { toast('已发送语音播报'); spIn.value = ''; }
          else toast('播报失败：' + errText(err, 'voice.speak'));
        });
      };
      spIn.onkeydown = function (e) { if (e && e.key === 'Enter') spBtn.click(); };
      sBar.appendChild(spIn);
      sBar.appendChild(spBtn);
      spCard.appendChild(sBar);
      spCard.appendChild(el('div', 'hint', '优先走已启用的自建语音网关（Edge / 讯飞 TTS），未开启网关时尝试走原厂语音播报。'));
      scrPage.appendChild(spCard);
    }
  }

  // ==================== 音效 ====================

  var EQ_FREQS = ['60', '230', '910', '3.6k', '14k'];

  function buildEqRows() {
    var box = $('eqBands');
    box.innerHTML = '';
    for (var i = 0; i < EQ_FREQS.length; i++) {
      var row = el('div', 'eqRow');
      row.appendChild(el('label', null, EQ_FREQS[i] + 'Hz'));
      var bar = el('div', 'bar');
      var fill = el('i');
      fill.id = 'eqfill' + i;
      fill.style.width = '50%';
      bar.appendChild(fill);
      row.appendChild(bar);
      var val = el('span', 'val', '0');
      val.id = 'eqval' + i;
      row.appendChild(val);
      box.appendChild(row);
      bindEqBar(bar, i);
    }
  }

  function bindEqBar(bar, idx) {
    function at(e) {
      var r = bar.getBoundingClientRect();
      var pct = (e.clientX - r.left) / r.width;
      if (pct < 0) pct = 0;
      if (pct > 1) pct = 1;
      var level = Math.round(pct * 200 - 100);
      $('eqfill' + idx).style.width = pct * 100 + '%';
      $('eqval' + idx).textContent = (level > 0 ? '+' : '') + (level / 10).toFixed(1);
      return level;
    }
    bar.addEventListener('click', function (e) {
      var lv = at(e);
      send('sound.eq.band', { band: idx, level: lv }, function (ok) {
        if (!ok) toast('该频段设置失败（需先开启均衡器）');
        else {
          var pSel = $('eqPreset');
          if (pSel) pSel.value = '';
          saveCfg({ 'sound.eq.preset': '' });
        }
      });
    });
  }

  function syncEqUI() {
    var on = $('eqOn').checked;
    $('eqBands').className = 'eqBands' + (on ? '' : ' off');
    $('eqHint').textContent = on
      ? '共 5 个频段，中位为 0dB。拖动即生效。'
      : '均衡器已关闭，开启后可调各频段。';
  }

  function bindSound() {
    var eqSel = $('eqPreset');
    if (eqSel) {
      eqSel.onchange = function () {
        var p = this.value;
        if (!p) return;
        send('sound.eq.preset', { preset: p }, function (ok, d, err) {
          if (!ok) toast('预设切换失败：' + errText(err, 'sound.eq.preset'));
          else {
            $('eqOn').checked = true;
            syncEqUI();
            var keep = (d && d.preset) || p;
            eqSel.value = keep;
            saveCfg({ 'sound.eq.enabled': true, 'sound.eq.preset': keep });
            if (d && d.bands && d.bands.length) {
              for (var j = 0; j < d.bands.length && j < EQ_FREQS.length; j++) {
                var pct = (d.bands[j] + 100) / 200 * 100;
                $('eqfill' + j).style.width = pct + '%';
                $('eqval' + j).textContent = (d.bands[j] > 0 ? '+' : '') + (d.bands[j] / 10).toFixed(1);
              }
            }
            toast('已切换音场：' + keep);
            setTimeout(refreshSound, 250);
          }
        });
      };
    }
    $('eqOn').onchange = function () {
      var on = this.checked;
      syncEqUI();
      send('sound.eq.enable', { on: on }, function (ok, d, err) {
        if (!ok) { toast('切换失败：' + errText(err, 'sound.eq.enable')); return; }
        saveCfg({ 'sound.eq.enabled': on });
        if (on) refreshSound();
      });
    };
    $('bassOn').onchange = function () {
      var on = this.checked;
      send('sound.bass.enable', { on: on }, function (ok, d, err) {
        if (!ok) { toast('切换失败：' + errText(err, 'sound.bass.enable')); return; }
        saveCfg({ 'sound.bass.enabled': on });
        syncFxBars();
      });
    };
    $('loudOn').onchange = function () {
      var on = this.checked;
      send('sound.loudness.enable', { on: on }, function (ok, d, err) {
        if (!ok) { toast('切换失败：' + errText(err, 'sound.loudness.enable')); return; }
        saveCfg({ 'sound.loudness.enabled': on });
        syncFxBars();
      });
    };
    var bassBar = $('bassBar');
    if (bassBar) {
      bassBar.addEventListener('click', function (e) {
        var r = bassBar.getBoundingClientRect();
        var pct = (e.clientX - r.left) / r.width;
        if (pct < 0) pct = 0; if (pct > 1) pct = 1;
        var val = Math.round(pct * 1000);
        $('bassFill').style.width = (pct * 100) + '%';
        $('bassVal').textContent = String(val);
        send('sound.bass.strength', { strength: val }, function (ok, d, err) {
          if (!ok) { toast('低音强度调节失败：' + errText(err, 'sound.bass.strength')); return; }
          $('bassOn').checked = true;
          syncFxBars();
          saveCfg({ 'sound.bass.enabled': true, 'sound.bass.strength': val });
        });
      });
    }
    var loudBar = $('loudBar');
    if (loudBar) {
      loudBar.addEventListener('click', function (e) {
        var r = loudBar.getBoundingClientRect();
        var pct = (e.clientX - r.left) / r.width;
        if (pct < 0) pct = 0; if (pct > 1) pct = 1;
        var val = Math.round(pct * 2000);
        $('loudFill').style.width = (pct * 100) + '%';
        $('loudVal').textContent = (val / 100).toFixed(1) + 'dB';
        send('sound.loudness.gain', { gain: val }, function (ok, d, err) {
          if (!ok) { toast('响度增益调节失败：' + errText(err, 'sound.loudness.gain')); return; }
          $('loudOn').checked = true;
          syncFxBars();
          saveCfg({ 'sound.loudness.enabled': true, 'sound.loudness.gain': val });
        });
      });
    }
  }

  function syncFxBars() {
    var br = $('bassRow'), lr = $('loudRow');
    if (br) br.style.opacity = ($('bassOn') && $('bassOn').checked) ? '1' : '0.45';
    if (lr) lr.style.opacity = ($('loudOn') && $('loudOn').checked) ? '1' : '0.45';
  }

  function refreshSound() {
    // 先问模块是否可用：不可用就把所有开关置灰并说明原因，
    // 不能让用户点了没反应还以为是自己操作错了。
    send('sound.eq.get', {}, function (ok, d) {
      var avail = !!(ok && d && d.available);
      var ctrls = ['eqOn', 'bassOn', 'loudOn'];
      for (var i = 0; i < ctrls.length; i++) {
        var el2 = $(ctrls[i]);
        if (el2) el2.disabled = !avail;
      }
      if (!avail) {
        $('eqOn').checked = false;
        $('bassOn').checked = false;
        $('loudOn').checked = false;
        $('eqHint').textContent = '当前固件没有音效模块（sound_effects 类缺失），音效功能不可用。';
        $('eqBands').className = 'eqBands off';
        $('sqTag').textContent = '不可用';
        return;
      }
      $('eqOn').checked = !!d.eqEnabled;
      if (d.bassEnabled != null) $('bassOn').checked = !!d.bassEnabled;
      else if (CFG['sound.bass.enabled'] != null) $('bassOn').checked = !!CFG['sound.bass.enabled'];
      if (d.loudnessEnabled != null) $('loudOn').checked = !!d.loudnessEnabled;
      else if (CFG['sound.loudness.enabled'] != null) $('loudOn').checked = !!CFG['sound.loudness.enabled'];
      var bs = (d.bassStrength != null && d.bassStrength >= 0) ? d.bassStrength : (parseInt(CFG['sound.bass.strength'], 10) || 0);
      if (bs < 0) bs = 0; if (bs > 1000) bs = 1000;
      if ($('bassFill')) $('bassFill').style.width = (bs / 1000 * 100) + '%';
      if ($('bassVal')) $('bassVal').textContent = String(bs);
      var lg = (d.loudnessGain != null && d.loudnessGain >= 0) ? d.loudnessGain : (parseInt(CFG['sound.loudness.gain'], 10) || 0);
      if (lg < 0) lg = 0; if (lg > 2000) lg = 2000;
      if ($('loudFill')) $('loudFill').style.width = (lg / 2000 * 100) + '%';
      if ($('loudVal')) $('loudVal').textContent = (lg / 100).toFixed(1) + 'dB';
      syncFxBars();
      syncEqUI();
      var pBox = $('eqPresetBox');
      var pSel = $('eqPreset');
      if (pBox && pSel && d.presets && d.presets.length) {
        pSel.innerHTML = '';
        var defOpt = document.createElement('option');
        defOpt.value = ''; defOpt.textContent = '选择预设音场…';
        pSel.appendChild(defOpt);
        for (var pi = 0; pi < d.presets.length; pi++) {
          var raw = String(d.presets[pi]);
          var m = raw.match(/Name=([^,}]+)/);
          var pname = m ? m[1].trim() : raw;
          var opt = document.createElement('option');
          opt.value = pname; opt.textContent = pname;
          pSel.appendChild(opt);
        }
        var curPreset = (d.preset || CFG['sound.eq.preset'] || '');
        if (curPreset) pSel.value = curPreset;
        pBox.style.display = '';
      }
      var bands = d.bands;
      if (bands && bands.length) {
        for (var j = 0; j < bands.length && j < EQ_FREQS.length; j++) {
          var pct = (bands[j] + 100) / 200 * 100;
          $('eqfill' + j).style.width = pct + '%';
          $('eqval' + j).textContent = (bands[j] > 0 ? '+' : '') + (bands[j] / 10).toFixed(1);
        }
      }
    });
    send('sound.sq.get', {}, function (ok, d) {
      var t = $('sqTag');
      t.textContent = (ok && d && d.available) ? '可用' : '不可用';
    });
  }

  // ==================== 蓝牙 ====================

  function bindBt() {
    $('btOn').onchange = function () {
      var on = this.checked;
      var self = this;
      self.disabled = true;
      $('btTag').textContent = on ? '开启中…' : '关闭中…';
      send('bt.enable', { on: on }, function (ok) {
        self.disabled = false;
        // ★ 以设备真实状态为准回弹：系统可能拒绝切换，
        //   这时不能把开关留在用户点的位置上骗人。
        send('bt.list', {}, function (ok2, d) {
          var real = !!(ok2 && d && d.enabled);
          self.checked = real;
          $('btTag').textContent = real ? '已开启' : '已关闭';
          if (!ok) {
            toast(real ? '蓝牙仍在开启中，请稍后再试'
                       : '蓝牙切换失败（刚关过需等几秒）');
          } else saveCfg({ 'bt.enabled': real });
          if (real) setTimeout(refreshBtList, 900);
          else refreshBtList();
        });
      });
    };
    $('btnBtScan').onclick = function () {
      var btn = this;
      btn.disabled = true;
      btn.textContent = '扫描中…';
      send('bt.scan.start', {}, function (ok) {
        btn.disabled = false;
        btn.textContent = '扫描设备';
        if (ok) setTimeout(refreshBt, 1600);
        else toast('扫描失败');
      });
    };
  }

  function refreshBt() {
    send('bt.list', {}, function (ok, d) {
      if (ok && d) {
        $('btTag').textContent = d.enabled ? '已开启' : '已关闭';
        $('btOn').checked = !!d.enabled;
      }
      refreshBtList();
    });
  }

  function refreshBtList() {
    send('bt.list', {}, function (ok, d) {
      var box = $('btList');
      box.innerHTML = '';
      if (!ok || !d || !d.devices || !d.devices.length) {
        box.appendChild(el('div', 'empty', d && d.enabled === false
          ? '蓝牙未开启，请先打开上方开关' : '没有找到设备'));
        return;
      }
      var list = d.devices;
      for (var i = 0; i < list.length; i++) {
        var dev = list[i];
        var row = el('div', 'li');
        row.appendChild(el('span', 'n', dev.name || dev.mac || '未知设备'));
        row.appendChild(el('span', 'm', dev.connected ? '已连接' : (dev.paired ? '已配对' : '')));
        var b = el('button', null, dev.connected ? '断开' : '连接');
        bindBtAction(b, dev);
        row.appendChild(b);
        box.appendChild(row);
      }
    });
  }

  function bindBtAction(btn, dev) {
    btn.onclick = function () {
      var op = dev.connected ? 'bt.disconnect' : 'bt.connect';
      send(op, { mac: dev.mac }, function (ok, d, err) {
        if (ok) setTimeout(refreshBtList, 1200);
        else toast('操作失败：' + errText(err, op));
      });
    };
  }

  // ==================== 设备菜单 ====================

  var MENU = [
    { id: 'ai', t: 'AI 大模型', d: '对话模型与提示词' },
    { id: 'music', t: '音源', d: '曲库、平台账号、在线喜马拉雅' },
    { id: 'ha', t: '智能家居', d: 'Home Assistant 接入' },
    { id: 'weather', t: '天气', d: '和风天气密钥' },
    { id: 'voice', t: '语音设置', d: '唤醒、休眠与麦克风、语音网关' },
    { id: 'alarm', t: '闹钟与定时', d: '起床闹钟、语音报时、定时播歌' },
    { id: 'light', t: '灯光', d: '开关、亮度、七彩效果' },
    { id: 'cast', t: '投放服务', d: 'DLNA / AirPlay / MiPlay' },
    { id: 'maintain', t: '设备维护', d: '设备名、校准时间、定时重启、日志' },
    { id: 'about', t: '关于', d: '版本与连接信息' }
  ];

  function buildMenu() {
    var box = $('menuList');
    box.innerHTML = '';
    for (var i = 0; i < MENU.length; i++) {
      (function (item) {
        var row = el('div', 'mi');
        var t = el('div', 't');
        t.appendChild(el('b', null, item.t));
        t.appendChild(el('em', null, item.d));
        row.appendChild(t);
        row.appendChild(el('span', 'a', '›'));
        row.onclick = function () { openSub(item.id); };
        box.appendChild(row);
      })(MENU[i]);
    }
  }

  var subPages = {
    about: { title: '关于', build: buildAboutPage },
    ai: { title: 'AI 大模型', build: pageAi },
    music: { title: '音源', build: pageMusic },
    ha: { title: '智能家居', build: pageHa },
    weather: { title: '天气', build: pageWeather },
    voice: { title: '语音设置', build: pageVoice },
    alarm: { title: '闹钟与定时', build: pageAlarm },
    light: { title: '灯光', build: pageLight },
    cast: { title: '投放服务', build: pageCast },
    maintain: { title: '设备维护', build: pageMaintain }
  };

  function openSub(id) {
    var p = subPages[id];
    if (!p) return;
    $('subTitle').textContent = p.title;
    var body = $('subBody');
    body.innerHTML = '';
    p.build(body);
    $('sub').style.display = 'block';
    $('sub').scrollTop = 0;
  }

  function closeSub() {
    $('sub').style.display = 'none';
    loadConfig();   // 二级页可能改过配置，回来时重新拉一次
  }

  /* 生成一个带 data-cfg 的输入框，自动参与回填。
   * key 用配置里的点号名（如 gw.url），与 CFG 一一对应。 */
  function cfgField(box, label, key, hint, password) {
    var f = el('div', 'field');
    f.appendChild(el('label', null, label));
    var input = document.createElement('input');
    input.type = password ? 'password' : 'text';
    input.id = 'c_' + key.replace(/\./g, '_');
    input.setAttribute('data-cfg', key);
    f.appendChild(input);
    if (hint) f.appendChild(el('div', 'hint', hint));
    box.appendChild(f);
    var v = CFG[key];
    if (v != null) input.value = String(v);
    return input;
  }

  /* ★ 在字段下方加一行"当前实际生效：xxx"
   * 为什么需要：配置里存的是用户意图，设备上真正生效的可能是别的值
   * （老汪固件、语音助手、OTA 都能改）。只显示自己存的值会误导用户。 */
  function effectiveNote(box, text, isMismatch) {
    var d = el('div', 'hint eff' + (isMismatch ? ' warn' : ''));
    d.textContent = text;
    box.appendChild(d);
    return d;
  }

  /* ★ 下拉选择框（音色这类枚举值必须用下拉，让用户自己敲名字不现实）
   * opts: [{v:'zh-CN-XiaoxiaoNeural', t:'晓晓（女声·温柔）'}, ...] */
  function cfgSelect(box, label, key, opts, hint) {
    var f = el('div', 'field');
    f.appendChild(el('label', null, label));
    var sel = document.createElement('select');
    sel.id = 'c_' + key.replace(/\./g, '_');
    sel.setAttribute('data-cfg', key);
    var cur = CFG[key] == null ? '' : String(CFG[key]);
    var found = false;
    for (var i = 0; i < opts.length; i++) {
      var o = document.createElement('option');
      o.value = opts[i].v;
      o.textContent = opts[i].t;
      if (opts[i].v === cur) { o.selected = true; found = true; }
      sel.appendChild(o);
    }
    // 配置里存的值不在选项里（自定义/历史值）→ 保留它，别偷偷改掉
    if (!found && cur) {
      var o2 = document.createElement('option');
      o2.value = cur;
      o2.textContent = cur + '（当前值）';
      o2.selected = true;
      sel.insertBefore(o2, sel.firstChild);
    }
    f.appendChild(sel);
    if (hint) f.appendChild(el('div', 'hint', hint));
    box.appendChild(f);
    return sel;
  }

  /* 生成一个带 data-cfg 的开关行 */
  function cfgSwitch(box, label, key, onChange) {
    var kv = el('div', 'kv');
    kv.appendChild(el('span', null, label));
    var sw = el('label', 'sw');
    var cb = document.createElement('input');
    cb.type = 'checkbox';
    cb.id = 'c_' + key.replace(/\./g, '_');
    cb.setAttribute('data-cfg', key);
    cb.checked = CFG[key] === true || CFG[key] === 'true';
    sw.appendChild(cb);
    sw.appendChild(el('i'));
    kv.appendChild(sw);
    box.appendChild(kv);
    cb.onchange = function () {
      var on = this.checked;
      var vals = {};
      vals[key] = on;
      saveCfg(vals, on ? label + ' 已开启' : label + ' 已关闭');
      if (onChange) onChange(on);
    };
    return cb;
  }

  function readCfgInputs(box) {
    var vals = {};
    var nodes = box.querySelectorAll('[data-cfg]');
    for (var i = 0; i < nodes.length; i++) {
      var n = nodes[i];
      var k = n.getAttribute('data-cfg');
      vals[k] = (n.type === 'checkbox') ? n.checked : n.value;
    }
    return vals;
  }

  function saveBtn(box, label, msg) {
    var b = el('button', 'btn', label || '保存');
    b.onclick = function () {
      saveCfg(readCfgInputs(box), msg || '已保存');
    };
    box.appendChild(b);
    return b;
  }

  function buildAboutPage(box) {
    var card = el('div', 'card');
    card.appendChild(el('div', 'hd', '连接信息'));
    var rows = [
      ['地址', location.host],
      ['协议', 'Hub WebSocket v1'],
      ['客户端', isAppClient ? 'R1 手机控制端 App' : '浏览器']
    ];
    for (var i = 0; i < rows.length; i++) {
      var kv = el('div', 'kv');
      kv.appendChild(el('span', null, rows[i][0]));
      kv.appendChild(el('span', 'm', rows[i][1]));
      card.appendChild(kv);
    }
    box.appendChild(card);

    send('device.info', {}, function (ok, d) {
      if (!ok || !d) return;
      var c2 = el('div', 'card');
      c2.appendChild(el('div', 'hd', '设备'));
      var keys = ['hub_ver', 'model', 'android', 'ip', 'pkg', 'uptime_s'];
      var names = { hub_ver: 'Hub 版本', model: '型号', android: 'Android',
        ip: 'IP', pkg: '包名', uptime_s: '运行时长' };
      for (var j = 0; j < keys.length; j++) {
        var kv2 = el('div', 'kv');
        kv2.appendChild(el('span', null, names[keys[j]]));
        var v = d[keys[j]];
        if (keys[j] === 'uptime_s' && v) v = Math.floor(v / 60) + ' 分钟';
        kv2.appendChild(el('span', 'm', v == null ? '-' : String(v)));
        c2.appendChild(kv2);
      }
      box.insertBefore(c2, box.firstChild);
    });
  }

  function mkGuide(html, isWarn) {
    var d = el('div', 'guideBox' + (isWarn ? ' warn' : ''));
    d.innerHTML = html;
    return d;
  }

  function mkChips(items, onPick, activeVal) {
    var row = el('div', 'presetRow');
    var btns = [];
    for (var i = 0; i < items.length; i++) {
      (function (it) {
        var b = el('button', 'chip' + (String(it.v) === String(activeVal) ? ' on' : ''), it.t);
        b.type = 'button';
        b.onclick = function () {
          for (var j = 0; j < btns.length; j++) btns[j].className = 'chip';
          b.className = 'chip on';
          onPick(it.v);
        };
        btns.push(b);
        row.appendChild(b);
      })(items[i]);
    }
    return row;
  }

  function pageAi(box) {
    box.appendChild(mkGuide(
      '<b>说明：AI 大模型已与「小爱集成」解耦，可同时配置</b><br>'
      + '· 在非小爱模式下，无论是使用<b>原厂云知声 ASR</b> 还是<b>自建语音网关</b>，语音转文字都会先经过音箱内置<b>意图决策器</b>执行音乐/有声书/灯光/天气/闹钟等本地技能。<br>'
      + '· 未命中本地技能的闲聊与知识问答，只要开启下方开关并填好模型接口，就会自动交由这里的 AI 大模型回答；若未启用大模型，则继续交给原厂默认逻辑处理。<br>'
      + '· 小爱同学 Lite 独立接管开关已移至<b>「语音设置」</b>页。'
    ));

    var aiApiWrap = el('div', '');
    aiApiWrap.id = 'aiApiWrap';

    var card = el('div', 'card');
    card.appendChild(el('div', 'hd', 'AI 大模型（兜底对话与连续问答）'));
    cfgSwitch(card, '启用 AI 对话（未命中本地技能时兜底）', 'ai.enabled');

    var PRESETS = {
      deepseek: { p: 'openai', u: 'https://api.deepseek.com/v1', m: 'deepseek-chat' },
      siliconflow: { p: 'openai', u: 'https://api.siliconflow.cn/v1', m: 'Qwen/Qwen2.5-7B-Instruct' },
      dashscope: { p: 'openai', u: 'https://dashscope.aliyuncs.com/compatible-mode/v1', m: 'qwen-plus' },
      kimi: { p: 'openai', u: 'https://api.moonshot.cn/v1', m: 'moonshot-v1-8k' },
      ollama: { p: 'ollama', u: 'http://192.168.1.12:11434/v1', m: 'qwen2.5:7b' }
    };
    var preF = el('div', 'field');
    preF.appendChild(el('label', null, '快速填入模板（选择后自动填地址与默认模型）'));
    var preSel = mkSelect('ai-preset', [
      { v: '', t: '选择常用模型服务商快速填入…' },
      { v: 'deepseek', t: 'DeepSeek 官方（deepseek-chat）' },
      { v: 'siliconflow', t: '硅基流动 SiliconFlow（Qwen2.5-7B 免费/低价）' },
      { v: 'dashscope', t: '阿里云百炼 DashScope（qwen-plus）' },
      { v: 'kimi', t: 'Moonshot Kimi（moonshot-v1-8k）' },
      { v: 'ollama', t: 'Ollama 局域网本地大模型（:11434）' }
    ]);
    preF.appendChild(preSel);
    card.appendChild(preF);

    var pSel = cfgSelect(card, 'Provider（接口协议）', 'ai.provider', [
      { v: '', t: '自动识别（按 Base URL 判断）' },
      { v: 'openai', t: 'OpenAI 兼容接口（绝大多数云服务）' },
      { v: 'ollama', t: 'Ollama 本地接口' },
      { v: 'custom', t: '其他自定义兼容服务' }
    ], '绝大多数厂商与中转站均选 OpenAI 兼容接口即可。');
    var urlIn = cfgField(card, '接口地址 Base URL', 'ai.baseUrl',
      '一般以 /v1 结尾，如 https://api.deepseek.com/v1');
    cfgField(card, 'API Key', 'ai.apiKey',
      '填入服务商控制台申请的 sk-... 密钥（Ollama 本地可留空）', true);
    var modIn = cfgField(card, '模型名（Model）', 'ai.model',
      '例如：deepseek-chat / Qwen/Qwen2.5-7B-Instruct');
    preSel.onchange = function () {
      var pr = PRESETS[this.value];
      if (!pr) return;
      pSel.value = pr.p;
      urlIn.value = pr.u;
      modIn.value = pr.m;
      toast('已填入模板，请补全 API Key 后点击保存');
    };
    cfgSelect(card, 'Temperature（回答随机度）', 'ai.temperature', [
      { v: '0.2', t: '0.2 · 严谨精准（适合问答/控制指令）' },
      { v: '0.5', t: '0.5 · 稳健均衡' },
      { v: '0.7', t: '0.7 · 自然流畅（推荐）' },
      { v: '0.9', t: '0.9 · 创意发散（适合闲聊/讲故事）' }
    ]);
    cfgSelect(card, 'Max Tokens（单次回答最大长度）', 'ai.maxTokens', [
      { v: '256', t: '256 · 简短回答（播报更快）' },
      { v: '512', t: '512 · 适中长度' },
      { v: '1024', t: '1024 · 标准对话（推荐）' },
      { v: '2048', t: '2048 · 较长回答' },
      { v: '4096', t: '4096 · 长内容' }
    ], '音箱语音播报不宜过长，推荐 512~1024。');
    cfgField(card, '系统提示词（System Prompt）', 'ai.prompt',
      '控制音箱说话风格，例如：用口语回答，100 字以内');
    aiApiWrap.appendChild(card);

    var bk = el('div', 'card');
    bk.appendChild(el('div', 'hd', '备用模型（可选 · 主模型故障时自动切换）'));
    bk.appendChild(el('div', 'hint',
      '当主模型出现 429 限流、超时或欠费失败时自动切换到备用模型；推荐搭配硅基流动免费模型作为兜底。'));
    cfgSwitch(bk, '启用备用模型', 'ai.backupEnabled');
    var bkUrl = cfgField(bk, '备用 Base URL', 'ai.backupBaseUrl',
      '例如：https://api.siliconflow.cn/v1（留空则复用主模型地址）');
    cfgField(bk, '备用 API Key', 'ai.backupApiKey', 'sk-...（可选，留空同主模型）', true);
    var bkMod = cfgField(bk, '备用 Model', 'ai.backupModel', '例如：Qwen/Qwen3-8B');
    bk.appendChild(mkChips([
      { v: 'sf_qwen', t: '填入硅基流动 Qwen3-8B' },
      { v: 'ds_chat', t: '填入 DeepSeek-Chat' }
    ], function (v) {
      if (v === 'sf_qwen') {
        bkUrl.value = 'https://api.siliconflow.cn/v1';
        bkMod.value = 'Qwen/Qwen3-8B';
      } else {
        bkUrl.value = 'https://api.deepseek.com/v1';
        bkMod.value = 'deepseek-chat';
      }
      toast('已填入备用模型示例');
    }, ''));
    aiApiWrap.appendChild(bk);
    box.appendChild(aiApiWrap);

    saveBtn(box, '保存 AI 配置', 'AI 配置已保存并同步到音箱');
  }

  /* ============================================================
   * 音源设置 —— 三大分类架构：
   *   1. 在线音乐：多容器 API（URL 留空走直登通道） vs 聚合音乐 API（go-music-api）
   *   2. NAS 音乐：Navidrome 本地曲库（独立卡片，不影响在线模式）
   *   3. 有声书：在线喜马拉雅（独立卡片，含续播与选集）
   * ============================================================ */
  var ONLINE_SOURCES = [
    { id: 'netease', t: '网易云音乐', ph: 'http://192.168.1.20:3000', qr: 'netease',
      hint: '填 r1-netease-api（:3000）；留空时点击「网易云扫码」默认走直登通道' },
    { id: 'qq', t: 'QQ 音乐', ph: 'http://192.168.1.20:3300', qr: 'qqmusic',
      hint: '填 r1-qq-api（:3300）；留空时点「QQ 扫码」默认走直登通道' },
    { id: 'kuwo', t: '酷我音乐', ph: 'http://192.168.1.20:3301', qr: 'kuwo',
      hint: '可留空直连；填写 r1-kuwo-api（:3301）可走 NAS 音频流代理' }
  ];

  var AGG_QR_PLATFORMS = [
    { id: 'netease', app: 'agg:netease', label: '网易云扫码', title: '网易云音乐' },
    { id: 'qq', app: 'agg:qq', label: 'QQ 扫码', title: 'QQ 音乐' },
    { id: 'qq_wx', app: 'agg:qq_wx', label: '微信扫码', title: 'QQ 音乐（微信）' },
    { id: 'kugou', app: 'agg:kugou', label: '酷狗扫码', title: '酷狗音乐' },
    { id: 'soda', app: 'agg:soda', label: '汽水扫码', title: '汽水音乐' },
    { id: 'bilibili', app: 'agg:bilibili', label: 'B站扫码', title: '哔哩哔哩' }
  ];

  function resolveInitOnlineMode() {
    var m = CFG['music.online.mode'];
    if (m === 'docker_agg') return 'docker_agg';
    return 'docker_split';
  }

  function pageMusic(box) {
    box.appendChild(mkGuide(
      '<b>音源分为三大独立类别：</b><br>'
      + '· <b>1. 在线音乐</b>：可选「多容器 API」（按平台填自建服务地址，URL 留空则点扫码默认走设备直登通道），或「聚合音乐 API」（<code>go-music-api</code> 单容器）。<br>'
      + '· <b>2. NAS 音乐</b>：自建 <code>Navidrome</code> 本地曲库（:4533），无论在线采用哪种模式均可单独开启并叠加搜歌。<br>'
      + '· <b>3. 有声书</b>：对接 <code>r1-ximalaya</code>（:8091）在线专辑检索、选集与断点续播。'
    ));

    var initOnlineMode = resolveInitOnlineMode();

    /* ==================== 第一类：在线音乐 ==================== */
    var catOnline = el('div', 'card');
    catOnline.id = 'catOnlineCard';
    var olHd = el('div', 'hd');
    olHd.appendChild(el('span', 'srcCatTag', '分类 1'));
    olHd.appendChild(document.createTextNode('在线音乐'));
    catOnline.appendChild(olHd);

    catOnline.appendChild(el('div', 'hint', '选择在线音乐架构模式（多容器模式下平台地址留空即走直登通道）：'));
    var onlineMainSw = mkSegSwitch('online-main', [
      { v: 'docker_split', t: '多容器 API' },
      { v: 'docker_agg', t: '聚合音乐 API' }
    ], initOnlineMode);
    onlineMainSw.wrap.id = 'onlineModeSwitch';
    catOnline.appendChild(onlineMainSw.wrap);

    function currentOnlineMode() {
      return onlineMainSw.val() === 'docker_agg' ? 'docker_agg' : 'docker_split';
    }

    /* ---------- 多容器 API（分平台配置 & 排序） ---------- */
    var splitWrap = el('div');
    splitWrap.id = 'splitSourcesWrap';
    var splitHint = el('div', 'hint',
      '按住右侧 ⠿ 或点 ↑↓ 调整在线音源优先级；越靠前点歌时越先匹配。');
    splitHint.style.marginTop = '8px';
    splitWrap.appendChild(splitHint);

    var list = el('div', 'musicList');
    list.id = 'musicList';
    splitWrap.appendChild(list);

    var INPUTS = {};   /* id → {url, authTxt, logoutBtn, pingHint} */
    var dragging = null;

    function runDockerPing(pingApp, urlVal, pingBtn, pingHint) {
      if (!urlVal) {
        pingHint.textContent = '请先填写服务地址';
        pingHint.className = 'hint eff warn';
        pingHint.style.display = '';
        return;
      }
      pingBtn.disabled = true;
      pingHint.textContent = '探测中…';
      pingHint.className = 'hint';
      pingHint.style.display = '';
      send('auth.docker.ping', { app: pingApp, url: urlVal }, function (ok, d, err) {
        pingBtn.disabled = false;
        if (ok && d && d.reachable) {
          var qrMsg = d.qr_supported ? '（支持在线扫码）' : '（服务可达）';
          if (d.qr_sources && d.qr_sources.length) {
            var qrLabels = [];
            for (var si = 0; si < d.qr_sources.length; si++) {
              var it = d.qr_sources[si];
              if (it && typeof it === 'object') qrLabels.push(it.name || it.source || '');
              else if (it) qrLabels.push(String(it));
            }
            if (qrLabels.length) qrMsg = '（支持扫码：' + qrLabels.join(', ') + '）';
          }
          pingHint.textContent = '连接正常' + qrMsg;
          pingHint.className = 'hint eff';
        } else {
          pingHint.textContent = '连接失败：' + ((d && d.note) || errText(err, 'auth.docker.ping'));
          pingHint.className = 'hint eff warn';
        }
      });
    }

    function startDockerQr(qrApp, urlGetter, triggerBtn, hintEl, protocol) {
      var u = urlGetter();
      if (!u) {
        if (hintEl) {
          hintEl.textContent = '请先填写在线音源服务地址';
          hintEl.className = 'hint eff warn';
          hintEl.style.display = '';
        } else {
          toast('请先填写服务地址');
        }
        return;
      }
      triggerBtn.disabled = true;
      var args = { app: qrApp, url: u };
      if (protocol) args.protocol = protocol;
      send('auth.docker.qr.get', args, function (ok, d, err) {
        triggerBtn.disabled = false;
        if (!ok) {
          showQrFallback(appNameOf(qrApp),
            (d && d.note) || (d && d.msg) || errText(err, 'auth.docker.qr.get'), false, protocol);
          return;
        }
        showQrLayer(qrApp, d, function () { startDockerQr(qrApp, urlGetter, triggerBtn, hintEl, protocol); });
        waitLogin(qrApp, d && (d.qrsig || d.key), 'auth.docker.qr.state', u, protocol);
      });
    }

    for (var i = 0; i < ONLINE_SOURCES.length; i++) {
      (function (src) {
        var item = el('div', 'musicItem');
        item.id = 'item-' + src.id;
        item.setAttribute('draggable', 'true');

        var head = el('div', 'miHead');
        head.appendChild(el('span', 'miTitle', src.t));
        head.appendChild(el('span', 'miGrip', '⠿'));
        item.appendChild(head);

        var inUrl = mkInput('text', 'api-' + src.id, src.ph);
        var urlField = el('div', 'field');
        urlField.style.marginBottom = '0';
        urlField.appendChild(inUrl);
        urlField.appendChild(el('div', 'hint', src.hint));
        var getUrl = function () { return inUrl.value; };

        var dockBar = el('div', 'row2');
        dockBar.style.marginTop = '8px';
        var pingBtn = el('button', 'btn ghost mini', '测试连接');
        var pingHint = el('div', 'hint', '');
        pingHint.style.display = 'none';
        pingBtn.onclick = function () {
          runDockerPing(src.id === 'kuwo' ? 'kuwo' : (src.qr || src.id), getUrl(), pingBtn, pingHint);
        };
        dockBar.appendChild(pingBtn);

        if (src.id === 'qq') {
          dockBar.appendChild(qrBtn('QQ 扫码', 'qqmusic', getUrl, 'qq', 'btn ghost mini'));
          dockBar.appendChild(qrBtn('微信扫码', 'wx', getUrl, 'wx', 'btn ghost mini'));
        } else if (src.id === 'netease') {
          dockBar.appendChild(qrBtn('网易云扫码', 'netease', getUrl, 'netease', 'btn ghost mini'));
        } else {
          dockBar.appendChild(qrBtn('酷我扫码登录', 'kuwo', getUrl, 'kuwo', 'btn ghost mini'));
          var kwWxBtn = el('button', 'btn ghost mini', '微信扫码');
          kwWxBtn.onclick = function () {
            var u = String(getUrl() || '').replace(/\s/g, '');
            if (!u) {
              toast('请先填写 r1-kuwo-api 服务地址，再使用酷我微信扫码；留空可点左侧「酷我扫码登录」走 QQ 授权');
              return;
            }
            startDockerQr('kuwo_wx', getUrl, kwWxBtn, pingHint, 'kuwo');
          };
          dockBar.appendChild(kwWxBtn);
        }
        urlField.appendChild(dockBar);
        urlField.appendChild(pingHint);
        item.appendChild(urlField);

        var authBar = el('div', 'row2');
        authBar.style.marginTop = '6px';
        var authTxt = el('span', 'hint', '');
        authTxt.id = 'auth-st-' + src.id;
        var logoutBtn = el('button', 'btn ghost mini', '退出登录');
        logoutBtn.style.display = 'none';
        logoutBtn.onclick = function () {
          logoutBtn.disabled = true;
          send('auth.logout', { app: src.id }, function (ok) {
            logoutBtn.disabled = false;
            if (ok) {
              toast('已清除 ' + src.t + ' 登录态');
              refreshAuthStatus();
            }
          });
        };
        authBar.appendChild(authTxt);
        authBar.appendChild(logoutBtn);
        item.appendChild(authBar);

        item.ondragstart = function (e) {
          dragging = item;
          item.className = 'musicItem dragging';
          try { e.dataTransfer.setData('text', item.id); } catch (err) { }
        };
        item.ondragend = function () {
          item.className = 'musicItem';
          dragging = null;
        };
        item.ondragover = function (e) {
          if (e.preventDefault) e.preventDefault();
          return false;
        };
        item.ondrop = function (e) {
          if (e.preventDefault) e.preventDefault();
          if (!dragging || dragging === item) return false;
          var kids = list.children;
          var di = -1, ti = -1;
          for (var k = 0; k < kids.length; k++) {
            if (kids[k] === dragging) di = k;
            if (kids[k] === item) ti = k;
          }
          if (di < 0 || ti < 0) return false;
          if (di < ti) list.insertBefore(dragging, item.nextSibling);
          else list.insertBefore(dragging, item);
          return false;
        };

        var mv = el('div', 'miMove');
        var up = el('button', 'btn ghost mini', '↑ 上移');
        var dn = el('button', 'btn ghost mini', '↓ 下移');
        up.onclick = function () {
          var prev = item.previousSibling;
          if (prev) list.insertBefore(item, prev);
        };
        dn.onclick = function () {
          var next = item.nextSibling;
          if (next) list.insertBefore(next, item);
        };
        mv.appendChild(up);
        mv.appendChild(dn);
        item.appendChild(mv);

        INPUTS[src.id] = {
          url: inUrl,
          authTxt: authTxt,
          logoutBtn: logoutBtn
        };
        list.appendChild(item);
      })(ONLINE_SOURCES[i]);
    }
    catOnline.appendChild(splitWrap);

    /* ---------- 聚合音乐 API 面板（go-music-api） ---------- */
    var aggWrap = el('div');
    aggWrap.id = 'aggSourcesWrap';
    var aggNotApp = mkGuide(
      '<b>当前为聚合音乐 API 模式（单容器统一聚合）：</b><br>'
      + '· 分平台多容器地址配置、分平台优先级排序以及播放页「调整音乐源」操作均<b>不适用</b>，已自动隐藏。<br>'
      + '· 如需给 VIP 账号授权，可在下方直接点击对应平台「扫码登录」（凭证自动写入聚合容器 <code>cookies.json</code>）。',
      true
    );
    aggNotApp.id = 'aggNotApplicableNotice';
    aggWrap.appendChild(aggNotApp);

    var aggUrlIn = mkInput('text', 'api-agg', 'http://192.168.1.20:3302');
    var aggField = labelWithInput('聚合音乐 API 服务地址（go-music-api）', aggUrlIn);
    aggWrap.appendChild(aggField);

    var aggBar = el('div', 'row2');
    var aggPingBtn = el('button', 'btn ghost mini', '测试聚合服务连通性');
    var aggRefreshBtn = el('button', 'btn ghost mini', '刷新平台授权状态');
    var aggPingHint = el('div', 'hint', '');
    aggPingHint.style.display = 'none';
    aggPingBtn.onclick = function () {
      runDockerPing('agg', aggUrlIn.value, aggPingBtn, aggPingHint);
    };
    aggRefreshBtn.onclick = function () {
      refreshAuthStatus();
      toast('已刷新聚合平台授权状态');
    };
    aggBar.appendChild(aggPingBtn);
    aggBar.appendChild(aggRefreshBtn);
    aggWrap.appendChild(aggBar);
    aggWrap.appendChild(aggPingHint);

    var qF = el('div', 'field');
    qF.style.marginTop = '8px';
    qF.appendChild(el('label', null, '默认音质档位'));
    var aggQual = mkSelect('agg-quality', [
      { v: 'auto', t: 'auto · 自动最高可用（推荐）' },
      { v: 'high', t: 'high · 高品质 320k' },
      { v: 'lossless', t: 'lossless · 无损（由网关转流）' },
      { v: 'hires', t: 'hires · Hi-Res' }
    ]);
    qF.appendChild(aggQual);
    aggWrap.appendChild(qF);

    var sF = el('div', 'field');
    sF.appendChild(el('label', null, '限定检索平台（可留空）'));
    var aggSrcs = mkInput('text', 'agg-sources', '留空=默认全平台，或填 netease,qq,kuwo,kugou,soda');
    sF.appendChild(aggSrcs);
    aggWrap.appendChild(sF);

    var qrSecTitle = el('div', 'hint', '聚合容器平台扫码登录（直接把 Cookie 写入聚合服务）：');
    qrSecTitle.style.marginTop = '10px';
    qrSecTitle.style.fontWeight = '600';
    aggWrap.appendChild(qrSecTitle);

    var aggQrGrid = el('div', 'aggQrGrid');
    aggQrGrid.id = 'aggQrGrid';
    for (var qi = 0; qi < AGG_QR_PLATFORMS.length; qi++) {
      (function (qp) {
        var qb2 = el('button', 'btn ghost mini', qp.label);
        qb2.onclick = function () {
          startDockerQr(qp.app, function () { return aggUrlIn.value; }, qb2, aggPingHint, 'gomusic');
        };
        aggQrGrid.appendChild(qb2);
      })(AGG_QR_PLATFORMS[qi]);
    }
    aggWrap.appendChild(aggQrGrid);

    var aggAuthList = el('div', 'aggAuthList');
    aggAuthList.id = 'aggAuthList';
    aggWrap.appendChild(aggAuthList);

    catOnline.appendChild(aggWrap);
    box.appendChild(catOnline);

    /* ==================== 第二类：NAS 音乐（Navidrome） ==================== */
    var catNas = el('div', 'card');
    catNas.id = 'catNasCard';
    var nasHd = el('div', 'hd');
    nasHd.appendChild(el('span', 'srcCatTag', '分类 2'));
    nasHd.appendChild(document.createTextNode('NAS 音乐（Navidrome 本地曲库）'));
    catNas.appendChild(nasHd);
    catNas.appendChild(el('div', 'hint',
      '独立管理 NAS 私有无损曲库（如 r1-navidrome :4533），与上方在线音乐模式完全解耦。'));

    var nasItem = el('div', 'musicItem');
    nasItem.id = 'item-navidrome';
    var nasEnSw = mkSwitch('nasEnabled', CFG['music.local.enabled'] === true || CFG['music.local.enabled'] === 'true');
    var nasEnRow = el('div', 'kv');
    nasEnRow.appendChild(el('span', null, '启用 Navidrome 本地音乐库'));
    nasEnRow.appendChild(nasEnSw.wrap);
    nasItem.appendChild(nasEnRow);

    var initOrdStr = String(CFG['music.order'] || 'netease,qq,kuwo,navidrome');
    var nasIsFirst = initOrdStr.replace(/\s/g, '').indexOf('navidrome') === 0;
    var nasPriSw = mkSwitch('nasFirst', nasIsFirst);
    var nasPriRow = el('div', 'kv');
    nasPriRow.appendChild(el('span', null, '点歌时优先搜 NAS 本地曲库'));
    nasPriRow.appendChild(nasPriSw.wrap);
    nasItem.appendChild(nasPriRow);

    var urlIn = mkInput('text', 'nd-url', 'http://192.168.1.20:4533');
    nasItem.appendChild(labelWithInput('Navidrome 地址', urlIn));
    var cred = el('div', 'field2');
    cred.style.marginTop = '8px';
    var uf = el('div', 'field');
    uf.style.marginBottom = '0';
    var un = mkInput('text', 'nd-user', '用户名');
    uf.appendChild(un);
    var pf = el('div', 'field');
    pf.style.marginBottom = '0';
    var pw = mkInput('password', 'nd-pass', '密码');
    pf.appendChild(pw);
    cred.appendChild(uf);
    cred.appendChild(pf);
    nasItem.appendChild(cred);

    var brF = el('div', 'field');
    brF.style.marginTop = '10px';
    brF.appendChild(el('label', null, '转码码率（FLAC 等无损自动转 MP3 时生效）'));
    var br = mkSelect('nd-bitrate', [
      { v: '128', t: '128 kbps' },
      { v: '192', t: '192 kbps' },
      { v: '320', t: '320 kbps' }
    ]);
    br.value = '192';
    brF.appendChild(br);
    nasItem.appendChild(brF);
    nasItem.appendChild(el('div', 'hint', '无需扫码，账密即用；地址或密码留空则自动跳过本地库'));

    INPUTS.navidrome = { url: urlIn, user: un, pass: pw, bitrate: br, enabled: nasEnSw, first: nasPriSw };
    catNas.appendChild(nasItem);
    box.appendChild(catNas);

    /* ==================== 第三类：有声书（在线喜马拉雅） ==================== */
    var ab = el('div', 'card');
    ab.id = 'catBookCard';
    var abHd = el('div', 'hd');
    abHd.appendChild(el('span', 'srcCatTag', '分类 3'));
    abHd.appendChild(document.createTextNode('有声书（在线喜马拉雅）'));
    ab.appendChild(abHd);
    ab.appendChild(el('div', 'hint',
      '对接 r1-ximalaya（:8091）在线喜马拉雅与 NAS 有声书服务，支持搜专辑、选集并推送音箱续播。'));
    var abOn = mkSwitch('abOn', CFG['book.enabled'] === true);
    var abRow = el('div', 'kv');
    abRow.appendChild(el('span', null, '启用在线喜马拉雅有声书'));
    abRow.appendChild(abOn.wrap);
    ab.appendChild(abRow);
    var abUrl = mkInput('text', 'ab-url', 'http://192.168.1.20:8090');
    ab.appendChild(labelWithInput('喜马拉雅服务地址', abUrl));
    ab.appendChild(el('div', 'hint',
      '服务需提供 /api/ab/search、/api/ab/episodes 等接口；语音说「听有声书/喜马拉雅 书名」也可直接点播。'));

    /* 有声书播放行为（复刻 App 设置项，归类在有声书内） */
    var abSubHd = el('div', 'hint', '有声书播放行为');
    abSubHd.style.marginTop = '10px';
    abSubHd.style.fontWeight = '600';
    ab.appendChild(abSubHd);

    var abAuto = mkSwitch('abAuto', CFG['book.autoplayNext'] !== false && CFG['book.autoplayNext'] !== 'false');
    var abAutoRow = el('div', 'kv');
    abAutoRow.appendChild(el('span', null, '播完自动下一集'));
    abAutoRow.appendChild(abAuto.wrap);
    ab.appendChild(abAutoRow);
    abAuto.input.onchange = function () {
      var on = this.checked;
      saveCfg({ 'book.autoplayNext': on }, on ? '已开启播完自动下一集' : '已关闭播完自动下一集');
    };

    var abResume = mkSwitch('abResume', CFG['book.resume'] !== false && CFG['book.resume'] !== 'false');
    var abResumeRow = el('div', 'kv');
    abResumeRow.appendChild(el('span', null, '记住上次播放位置'));
    abResumeRow.appendChild(abResume.wrap);
    ab.appendChild(abResumeRow);
    abResume.input.onchange = function () {
      var on = this.checked;
      saveCfg({ 'book.resume': on }, on ? '已开启记住播放位置' : '已关闭记住播放位置');
    };

    var abLastRow = el('div', 'kv');
    abLastRow.style.display = 'none';
    var abLastTxt = el('span', 'hint', '');
    var abLastBtn = el('button', 'btn sm', '续播上次');
    abLastBtn.onclick = function () {
      send('book.play', { resume: true }, function (ok, d, err) {
        if (!ok) { toast((d && d.msg) || errText(err, 'book.play')); return; }
        toast('正在续播：' + ((d && d.title) || '上次有声书'));
      });
    };
    abLastRow.appendChild(abLastTxt);
    abLastRow.appendChild(abLastBtn);
    ab.appendChild(abLastRow);
    send('book.state', {}, function (ok, st) {
      if (!ok || !st || !st.lastEpTitle || !abResume.isOn()) return;
      var sec = Math.floor((st.lastPosMs || 0) / 1000);
      var mm = Math.floor(sec / 60);
      var ss = sec % 60;
      var posTxt = sec > 0 ? ('（已听 ' + mm + ':' + (ss < 10 ? '0' + ss : ss) + '）') : '';
      abLastTxt.textContent = '上次收听：' + st.lastEpTitle + posTxt;
      abLastRow.style.display = 'flex';
    });

    var abBtnRow = el('div', 'row2');
    var abTest = el('button', 'btn ghost', '测试连通性');
    var abQr = el('button', 'btn ghost', '喜马拉雅扫码');
    abQr.id = 'abQrBtn';
    abBtnRow.appendChild(abTest);
    abBtnRow.appendChild(abQr);
    ab.appendChild(abBtnRow);
    var abAuthBar = el('div', 'row2');
    abAuthBar.style.marginTop = '6px';
    var abAuthTxt = el('span', 'hint', '');
    abAuthTxt.id = 'auth-st-ximalaya';
    var abLogoutBtn = el('button', 'btn ghost mini', '退出登录');
    abLogoutBtn.style.display = 'none';
    abLogoutBtn.onclick = function () {
      abLogoutBtn.disabled = true;
      send('auth.logout', { app: 'ximalaya', url: abUrl.value }, function (ok) {
        abLogoutBtn.disabled = false;
        if (ok) {
          toast('已清除喜马拉雅登录态');
          refreshAuthStatus();
        }
      });
    };
    abAuthBar.appendChild(abAuthTxt);
    abAuthBar.appendChild(abLogoutBtn);
    ab.appendChild(abAuthBar);
    var abOut = el('div', 'hint', '');
    ab.appendChild(abOut);
    abQr.onclick = function () {
      var u = String(abUrl.value || '').replace(/\s/g, '');
      if (!u) {
        abOut.textContent = '请先填写喜马拉雅服务地址（r1-ximalaya）';
        abOut.className = 'hint eff warn';
        toast('请先填写喜马拉雅服务地址');
        return;
      }
      saveCfg({ 'book.url': abUrl.value }, null, function () {
        startDockerQr('ximalaya', function () { return abUrl.value; }, abQr, abOut, 'ximalaya');
      });
    };
    abTest.onclick = function () {
      abTest.disabled = true;
      abOut.textContent = '正在测试…';
      abOut.className = 'hint';
      saveCfg({ 'book.url': abUrl.value }, null, function () {
        send('book.ping', {}, function (ok, d, err) {
          abTest.disabled = false;
          if (!ok) {
            abOut.textContent = '连接失败：' + ((d && d.msg) || errText(err, 'book.ping'));
            abOut.className = 'hint eff warn';
            return;
          }
          abOut.textContent = '服务正常：' + (d && d.url ? d.url : '');
          abOut.className = 'hint eff';
        });
      });
    };

    var abTip = el('div', 'hint', '配置并开启后，可在「音乐 → 更多功能 → 音乐搜索 → 喜马拉雅」搜索专辑选集播放，或直接语音说「听有声书三体」。');
    abTip.style.marginTop = '8px';
    ab.appendChild(abTip);
    box.appendChild(ab);

    /* ---------- 保存 ---------- */
    var bSave = el('button', 'btn', '保存配置');
    bSave.onclick = function () {
      var modeNow = currentOnlineMode();
      var onlineOrd = [];
      var kids = list.children;
      for (var k = 0; k < kids.length; k++) {
        var id = (kids[k].id || '').replace('item-', '');
        if (id) onlineOrd.push(id);
      }
      var fullOrd = INPUTS.navidrome.first.isOn()
        ? ['navidrome'].concat(onlineOrd)
        : onlineOrd.concat(['navidrome']);

      var isSplit = (modeNow === 'docker_split');
      var neHasUrl = !!INPUTS.netease.url.value.replace(/\s/g, '');
      var qqHasUrl = !!INPUTS.qq.url.value.replace(/\s/g, '');
      var kwHasUrl = !!INPUTS.kuwo.url.value.replace(/\s/g, '');
      var neMode = isSplit ? (neHasUrl ? 'docker' : 'device') : (CFG['music.netease.mode'] || 'device');
      var qqMode = isSplit ? (qqHasUrl ? 'docker' : 'device') : (CFG['music.qq.mode'] || 'device');
      var kwMode = isSplit ? (kwHasUrl ? 'docker' : 'device') : (CFG['music.kuwo.mode'] || 'device');

      var vals = {
        'music.online.mode': modeNow,
        'music.agg.api': aggUrlIn.value,
        'music.agg.quality': aggQual.value,
        'music.agg.sources': aggSrcs.value,
        'music.order': fullOrd.join(','),
        'music.netease.mode': neMode,
        'music.qq.mode': qqMode,
        'music.kuwo.mode': kwMode,
        'music.netease.api': INPUTS.netease.url.value,
        'music.qq.api': INPUTS.qq.url.value,
        'music.kuwo.api': INPUTS.kuwo.url.value,
        'music.local.url': INPUTS.navidrome.url.value,
        'music.local.user': INPUTS.navidrome.user.value,
        'music.local.pass': INPUTS.navidrome.pass.value,
        'music.local.bitrate': INPUTS.navidrome.bitrate.value,
        'music.netease.enabled': true,
        'music.qq.enabled': true,
        'music.kuwo.enabled': true,
        'music.local.enabled': !!(INPUTS.navidrome.enabled.isOn() && INPUTS.navidrome.url.value && INPUTS.navidrome.pass.value),
        'book.enabled': abOn.isOn(),
        'book.url': abUrl.value,
        'book.autoplayNext': abAuto.isOn(),
        'book.resume': abResume.isOn()
      };
      saveCfg(vals, '音源配置已保存');
    };
    box.appendChild(bSave);

    /* ---------- 装载与显隐联动 ---------- */
    INPUTS.netease.url.value = CFG['music.netease.api'] || '';
    INPUTS.qq.url.value = CFG['music.qq.api'] || '';
    INPUTS.kuwo.url.value = CFG['music.kuwo.api'] || '';
    aggUrlIn.value = CFG['music.agg.api'] || '';
    aggQual.value = CFG['music.agg.quality'] || 'auto';
    aggSrcs.value = CFG['music.agg.sources'] || '';
    INPUTS.navidrome.url.value = CFG['music.local.url'] || '';
    INPUTS.navidrome.user.value = CFG['music.local.user'] || '';
    INPUTS.navidrome.pass.value = CFG['music.local.pass'] || '';
    if (CFG['music.local.bitrate']) INPUTS.navidrome.bitrate.value = String(CFG['music.local.bitrate']);
    abUrl.value = CFG['book.url'] || '';

    function syncOnlineView() {
      var isAgg = (currentOnlineMode() === 'docker_agg');
      splitWrap.style.display = isAgg ? 'none' : '';
      aggWrap.style.display = isAgg ? '' : 'none';
    }
    onlineMainSw.bind(syncOnlineView);
    syncOnlineView();

    /* 按 music.order 重排在线音乐 DOM */
    var ord = String(CFG['music.order'] || 'netease,qq,kuwo,navidrome').split(',');
    for (var oi = 0; oi < ord.length; oi++) {
      var sid = ord[oi].replace(/\s/g, '');
      if (sid === 'navidrome') continue;
      var el2 = $('item-' + sid);
      if (el2) list.appendChild(el2);
    }

    function renderAggAuthList(aggData) {
      aggAuthList.innerHTML = '';
      var plats = (aggData && aggData.platforms) || {};
      var defs = [
        { k: 'netease', t: '网易云音乐' },
        { k: 'qq', t: 'QQ 音乐' },
        { k: 'kugou', t: '酷狗音乐' },
        { k: 'soda', t: '汽水音乐' },
        { k: 'bilibili', t: '哔哩哔哩' }
      ];
      for (var ai = 0; ai < defs.length; ai++) {
        (function (df) {
          var row = el('div', 'aggAuthRow');
          var info = plats[df.k];
          var okLogin = !!(info && (info.logged || info.hasCookie));
          row.appendChild(el('span', null, df.t + '：' + (okLogin ? '已授权（Cookie 有效）' : '未授权')));
          if (okLogin) {
            var cBtn = el('button', 'btn ghost mini', '清除');
            cBtn.onclick = function () {
              cBtn.disabled = true;
              send('auth.logout', { app: 'agg:' + df.k, protocol: 'gomusic', url: aggUrlIn.value }, function () {
                cBtn.disabled = false;
                refreshAuthStatus();
                toast('已清除 ' + df.t + ' 授权');
              });
            };
            row.appendChild(cBtn);
          }
          aggAuthList.appendChild(row);
        })(defs[ai]);
      }
    }

    function refreshAuthStatus() {
      var stArgs = { agg: currentOnlineMode() === 'docker_agg' || !!aggUrlIn.value };
      if (aggUrlIn.value) stArgs.aggUrl = aggUrlIn.value;
      if (INPUTS.kuwo && INPUTS.kuwo.url && INPUTS.kuwo.url.value) {
        stArgs.kuwo = true;
        stArgs.kuwoUrl = INPUTS.kuwo.url.value;
      }
      if (abUrl.value) {
        stArgs.ximalaya = true;
        stArgs.bookUrl = abUrl.value;
      }
      send('auth.status', stArgs, function (ok, d) {
        if (!ok || !d) return;
        var keys = ['netease', 'qq', 'kuwo'];
        for (var ki = 0; ki < keys.length; ki++) {
          var k = keys[ki];
          var slot = INPUTS[k];
          if (!slot || !slot.authTxt) continue;
          var info = d[k];
          if (info && info.logged) {
            slot.authTxt.textContent = '已登录' + (info.nick ? '：' + info.nick : (info.uid ? '（' + info.uid + '）' : ''));
            if (slot.logoutBtn) slot.logoutBtn.style.display = '';
          } else {
            slot.authTxt.textContent = '未登录';
            if (slot.logoutBtn) slot.logoutBtn.style.display = 'none';
          }
        }
        renderAggAuthList(d.agg || null);
        var xm = d.ximalaya;
        if (xm && xm.logged) {
          abAuthTxt.textContent = '已登录' + (xm.nick ? '：' + xm.nick : (xm.uid ? '（' + xm.uid + '）' : '（Cookie 有效）'));
          abLogoutBtn.style.display = '';
        } else if (abUrl.value) {
          abAuthTxt.textContent = '未登录（免费专辑可直接收听，VIP 需扫码）';
          abLogoutBtn.style.display = 'none';
        } else {
          abAuthTxt.textContent = '';
          abLogoutBtn.style.display = 'none';
        }
      });
    }
    refreshAuthStatus();

    /* ---------- 扫码登录 ----------
     * 协议见 auth.qrcode.get（照小飞 sendToUnisound get_qrcode）。
     *
     * ★ 关键纠正（2026-11-24）：音箱**没有物理屏幕**。
     *   机身只有 LED 灯环 + 按键；WebUI 里那个"屏幕"是 screencap 抓的
     *   framebuffer 网络流（1080×1920），普通用户根本看不到。
     *   所以二维码**必须在网页里用 <img> 渲染**，不存在"显示到音箱屏上"这回事。
     *
     * ★ 两条取音源路径（见交接文档 §0.3），这里统一入口：
     *   路径 A 设备直登  → 调 auth.qrcode.get / auth.qrcode.state
     *   路径 B docker 版 → 调 auth.docker.qr.*（拿 base64 也是在同一弹层渲染）
     *   两者的图都在同一个弹层里显示，用户无感。 */

    /** 当前打开的扫码弹层（同时只允许一个） */
    var qrLayer = null;
    var qrTimer = null;

    function closeQr() {
      if (qrTimer) { clearInterval(qrTimer); qrTimer = null; }
      if (qrLayer && qrLayer.parentNode) qrLayer.parentNode.removeChild(qrLayer);
      qrLayer = null;
    }

    /**
     * 扫码按钮。
     *
     * @param label  按钮文字
     * @param app    平台标识（netease / qqmusic / kuwo）
     * @param apiUrl 在线音源服务地址（路径 B 用）。
     *               传函数是因为用户可能在按之前才刚改了输入框 ——
     *               取最新值而不是闭包里的旧值。
     *
     * ★ 两条路径的差别只在这里，弹层完全复用：
     *   设备直登 → auth.qrcode.get     （device 侧 xiaofei_Handler）
     *   docker   → auth.docker.qr.get  （player 侧直连平台接口，见 DockerAuthAgent）
     *   用户看到的都是同一个二维码弹层。
     */
    function qrBtn(label, app, apiUrl, dockerApp, btnCls) {
      var b = el('button', btnCls || 'btn ghost', label);
      /* 当前应该走哪条路：由服务地址是否填写决定。
       * 填了 → docker 版（auth.docker.qr.*）；留空（或 dockerApp === false）→ 设备直登（auth.qrcode.*）。 */
      function useDocker() {
        if (dockerApp === false || typeof apiUrl !== 'function') return false;
        var v = apiUrl();
        return !!(v && String(v).replace(/\s/g, '').length > 0);
      }
      function activeApp() {
        return useDocker() ? (dockerApp || app) : app;
      }
      function opGet() { return useDocker() ? 'auth.docker.qr.get' : 'auth.qrcode.get'; }
      function opState() { return useDocker() ? 'auth.docker.qr.state' : 'auth.qrcode.state'; }

      /* 抽成具名函数，好让弹层里的「刷新二维码」直接复用同一套逻辑 */
      function fetchQr() {
        var old = b.textContent;
        var op = opGet();
        var reqApp = activeApp();
        b.textContent = '获取中…';
        b.disabled = true;
        var args = useDocker() ? { app: reqApp, url: apiUrl() } : { app: reqApp };
        send(op, args, function (ok, d, err) {
          b.textContent = old;
          b.disabled = false;
          if (!ok) {
            var why = (d && d.note) || (d && d.msg) || errText(err, op);
            showQrFallback(appNameOf(reqApp), why, !useDocker());
            return;
          }
          showQrLayer(reqApp, d, fetchQr);
          waitLogin(reqApp, d && (d.qrsig || d.key), opState(), useDocker() ? apiUrl() : '');
        });
      }
      b.onclick = fetchQr;
      return b;
    }

    function appNameOf(app) {
      var a = String(app || '').replace(/^agg:/, '').toLowerCase();
      if (a === 'netease') return '网易云音乐';
      if (a === 'kw' || a === 'kuwo') return '酷我音乐';
      if (a === 'wx' || a === 'qq_wx') return 'QQ 音乐（微信）';
      if (a === 'kugou') return '酷狗音乐';
      if (a === 'soda') return '汽水音乐';
      if (a === 'bilibili') return '哔哩哔哩';
      if (a === 'ximalaya' || a === 'xmly' || a === 'book') return '喜马拉雅';
      return 'QQ 音乐';
    }

    /** 弹层骨架：标题 + 图片区 + 状态 + 按钮 */
    function buildQrBox(title) {
      closeQr();
      var mask = el('div', 'qrMask');
      var box = el('div', 'qrBox');
      box.appendChild(el('div', 'qrTitle', title + ' · 扫码登录'));
      var tip = el('div', 'qrTip', '请用手机 App 扫描下方二维码，并在手机上确认');
      box.appendChild(tip);
      var wrap = el('div', 'qrImgWrap');
      wrap.appendChild(el('div', 'qrSpin', '二维码加载中…'));
      box.appendChild(wrap);
      var st = el('div', 'qrState', '');
      box.appendChild(st);
      var acts = el('div', 'qrActs');
      box.appendChild(acts);
      mask.appendChild(box);
      /* 点遮罩空白处关闭；点 box 内部不关（stopPropagation 在老内核也支持） */
      mask.onclick = function (e) { if (e.target === mask) closeQr(); };
      document.body.appendChild(mask);
      qrLayer = mask;
      return { mask: mask, box: box, wrap: wrap, state: st, acts: acts, tip: tip };
    }

    function showQrLayer(app, d, onRefresh) {
      var ui = buildQrBox(appNameOf(app));
      var img = el('img');
      img.alt = '登录二维码';
      /* 协议给的是 http URL；也兼容直接给 base64（路径 B 的 docker 接口） */
      var src = d && d.image ? String(d.image) : '';
      ui.wrap.innerHTML = '';
      if (src.indexOf('data:') === 0 || src.indexOf('http') === 0) {
        img.src = src;
        ui.wrap.appendChild(img);
      } else if (d && d.qr_base64) {
        img.src = 'data:image/png;base64,' + d.qr_base64;
        ui.wrap.appendChild(img);
      } else {
        ui.wrap.appendChild(el('div', 'qrSpin', '未拿到二维码图片'));
      }
      ui.state.textContent = '等待扫码…';

      var refresh = el('button', 'btn ghost', '刷新二维码');
      refresh.onclick = function () {
        closeQr();
        if (onRefresh) onRefresh();
      };
      var cancel = el('button', 'btn ghost', '取消');
      cancel.onclick = closeQr;
      ui.acts.appendChild(refresh);
      ui.acts.appendChild(cancel);
    }

    /**
     * 拿不到二维码时的说明弹层（不是错误弹窗，是给出替代方案）。
     *
     * @param suggestDocker true 时建议改用 docker 在线音源（因为当前还没填地址）；
     *                      false 时说明 docker 侧也失败了，给出排查方向。
     */
    function showQrFallback(appName, errMsg, suggestDocker, protocol) {
      var ui = buildQrBox(appName);
      ui.wrap.className = 'qrImgWrap';
      ui.wrap.innerHTML = '';
      var fb = el('div', 'qrFallback');
      if (suggestDocker === false) {
        ui.tip.textContent = appName + ' · 在线音源服务未响应';
        fb.innerHTML = protocol === 'gomusic'
          ? ('已向聚合音乐服务请求扫码，但未返回二维码。<br>'
            + '请检查：① <code>go-music-api</code> 地址是否可达；② 服务版本是否支持该平台扫码。<br><br>'
            + '也可在顶部切回<b>多容器 API</b>，平台地址留空即可走直登扫码。')
          : protocol === 'ximalaya'
          ? ('已向 <code>r1-ximalaya</code> 服务请求扫码，但未返回二维码。<br>'
            + '请检查：① 喜马拉雅服务地址是否可达；② <code>r1-ximalaya</code> 是否已更新至支持 <code>/api/ab/qr/get</code> 的版本。')
          : ('已按「在线音源服务」方式去取二维码，但服务没有返回。<br>' +
            '请检查：① 服务地址是否可达；② 该 docker 版是否支持扫码接口<br>' +
            '（<code>/login/qr/key</code>、<code>/login/qrcode/qq</code>）。<br><br>' +
            '也可以把该平台地址留空，点击扫码自动走设备直登通道。');
      } else {
        ui.tip.textContent = '直连扫码暂不可用';
        fb.innerHTML = '音箱已尝试直连直登通道获取二维码，但未能成功。<br><br>'
          + '请检查音箱网络是否正常，或在对应平台填写自建 Docker 服务地址，或切换为 <b>聚合音乐 API</b> 在线扫码。<br><br>'
          + '原因：' + (errMsg || '未知');
      }
      /* 说明块不需要白底方框，直接铺满弹层 */
      ui.wrap.style.background = 'transparent';
      ui.wrap.style.width = '100%';
      ui.wrap.style.height = 'auto';
      ui.wrap.appendChild(fb);
      ui.state.className = 'qrState warn';
      ui.state.textContent = (errMsg || '').substring(0, 60);
      var close = el('button', 'btn ghost', '知道了');
      close.onclick = closeQr;
      ui.acts.appendChild(close);
    }

    function waitLogin(app, token, opState, dockerUrl, protocol) {
      if (!token) return;
      if (!opState) opState = 'auth.qrcode.state';
      var tries = 0;
      if (qrTimer) clearInterval(qrTimer);
      qrTimer = setInterval(function () {
        if (!qrLayer) { clearInterval(qrTimer); qrTimer = null; return; }
        tries++;
        if (tries > 60) {
          clearInterval(qrTimer); qrTimer = null;
          setQrState('二维码已超时，请点「刷新二维码」', 'warn');
          return;
        }
        var pArgs = { app: app, qrsig: token, key: token };
        if (dockerUrl) pArgs.url = dockerUrl;
        if (protocol) pArgs.protocol = protocol;
        send(opState, pArgs, function (ok, d) {
          if (!ok || !d) return;
          if (d.state === 'ok') {
            clearInterval(qrTimer); qrTimer = null;
            setQrState('登录成功' + (d.nick ? '，欢迎 ' + d.nick : ''), 'ok');
            refreshAuthStatus();
            setTimeout(closeQr, 1400);
          } else if (d.state === 'scanned') {
            setQrState('已扫码，请在手机上确认', '');
          } else if (d.state === 'expired' || d.state === 'error') {
            clearInterval(qrTimer); qrTimer = null;
            setQrState(d.msg || '二维码已失效，请刷新', 'warn');
          }
        });
      }, 2000);
    }

    /** 更新弹层里的状态文字（弹层已关就静默忽略） */
    function setQrState(text, cls) {
      if (!qrLayer) return;
      var st = qrLayer.querySelector('.qrState');
      if (!st) return;
      st.className = 'qrState' + (cls ? ' ' + cls : '');
      st.textContent = text;
    }
  }

  /* 迷你开关：返回 {wrap, isOn()}，供非 data-cfg 绑定的场景用 */
  function mkSwitch(id, on) {
    var wrap = el('label', 'sw');
    var cb = document.createElement('input');
    cb.type = 'checkbox';
    cb.id = id;
    cb.checked = !!on;
    wrap.appendChild(cb);
    wrap.appendChild(el('i'));
    return { wrap: wrap, isOn: function () { return !!cb.checked; }, input: cb };
  }

  /**
   * 「设备直登 / 在线音源服务」两选一控件。
   *
   * 用原生 radio 而不是自定义按钮：老内核（Android 5.1 Chromium）对自定义
   * 选中态的 :checked 兄弟选择器支持不全，原生 radio 一定能用。
   *
   * 返回 {wrap, input（第一个 radio，便于绑 onchange）, isDocker()}。
   * 注意两个 radio 都要绑 onchange，否则从 B 点回 A 不触发。
   */
  function mkSegSwitch(nameKey, options, initVal) {
    var wrap = el('div', 'modeSwitch');
    var name = 'mm-' + nameKey;
    var labels = [];
    var radios = [];
    var cbs = [];
    function opt(val, text) {
      var lb = el('label', 'modeOpt');
      var rd = document.createElement('input');
      rd.type = 'radio';
      rd.name = name;
      rd.value = val;
      if (String(val) === String(initVal)) rd.checked = true;
      lb.appendChild(rd);
      lb.appendChild(el('span', null, text));
      wrap.appendChild(lb);
      labels.push(lb);
      radios.push(rd);
      return rd;
    }
    for (var i = 0; i < options.length; i++) {
      opt(options[i].v, options[i].t);
    }
    function sync() {
      for (var k = 0; k < labels.length; k++) {
        labels[k].className = 'modeOpt' + (radios[k].checked ? ' on' : '');
      }
    }
    function handleChange() {
      sync();
      for (var c = 0; c < cbs.length; c++) {
        try { cbs[c](); } catch (e) { }
      }
    }
    for (var j = 0; j < radios.length; j++) {
      radios[j].onchange = handleChange;
    }
    sync();

    return {
      wrap: wrap,
      input: radios[0],
      val: function () {
        for (var r = 0; r < radios.length; r++) {
          if (radios[r].checked) return radios[r].value;
        }
        return options.length ? options[0].v : '';
      },
      bind: function (fn) { if (typeof fn === 'function') cbs.push(fn); }
    };
  }

  function mkModeSwitch(srcId, defDocker) {
    var sw = mkSegSwitch(srcId, [
      { v: 'device', t: '设备直登（扫码）' },
      { v: 'docker', t: '在线音源服务' }
    ], defDocker ? 'docker' : 'device');
    return {
      wrap: sw.wrap,
      input: sw.input,
      isDocker: function () { return sw.val() === 'docker'; }
    };
  }

  function pageHa(box) {
    box.appendChild(mkGuide(
      '<b>Home Assistant 填写指引：</b><br>'
      + '1. <b>服务地址</b>：填局域网 HA 访问地址（默认端口 <code>:8123</code>，不要带末尾斜杠）。<br>'
      + '2. <b>长期访问令牌</b>：登录 HA 网页 → 点击左下角用户头像 → 安全（Security）→ 滑到底部「长期访问令牌」点击创建。<br>'
      + '3. <b>对话代理 ID</b>：一般留空走 HA 默认 Assist；若接了自定义实体（如 <code>conversation.ollama_conversation</code>）再填入。'
    ));
    var card = el('div', 'card');
    card.appendChild(el('div', 'hd', 'Home Assistant 接入'));
    cfgSwitch(card, '启用智能家居控制与对话', 'ha.enabled');
    cfgField(card, '服务地址', 'ha.url', '例如：http://192.168.1.12:8123');
    cfgField(card, '长期访问令牌（Token）', 'ha.token', '在 HA 个人资料 → 安全最底部创建', true);
    cfgField(card, '对话代理 ID（可选）', 'ha.agent',
      '如 conversation.ollama_conversation，不确定请留空');
    box.appendChild(card);
    saveBtn(box, '保存 HA 配置', 'HA 配置已保存并同步到音箱');
  }

  function pageWeather(box) {
    box.appendChild(mkGuide(
      '<b>和风天气（QWeather）两种认证怎么选：</b><br>'
      + '· <b>方式 A · 传统 API Key（最简单）</b>：在 dev.qweather.com 创建项目并选 API KEY 凭据，只需填 <b>API Key + 默认地点</b>，下面 JWT 三项留空。<br>'
      + '· <b>方式 B · JWT（Ed25519）</b>：新版推荐，填入 <b>JWT 凭据 ID (Kid)</b>、<b>项目 ID (Project ID)</b> 与 <b>签发者</b>。'
    ));
    var card = el('div', 'card');
    card.appendChild(el('div', 'hd', '和风天气'));
    cfgSwitch(card, '启用和风天气预报', 'weather.enabled');

    var authModeF = el('div', 'field');
    authModeF.appendChild(el('label', null, '认证方式指引'));
    var authSel = mkSelect('qw-auth-mode', [
      { v: 'key', t: '传统 API Key（仅填 API Key + 默认城市）' },
      { v: 'jwt', t: 'Ed25519 JWT 认证（填 Kid + 项目 ID + Issuer）' }
    ]);
    authModeF.appendChild(authSel);
    card.appendChild(authModeF);

    cfgField(card, 'API Key（传统 Key 认证填写）', 'weather.key',
      '使用 JWT 认证时可留空', true);
    cfgField(card, 'JWT 凭据 ID (Kid)', 'weather.kid',
      '在和风控制台「项目管理 → 凭据」中查看 Credential ID');
    cfgField(card, 'JWT 项目 ID (Project ID)', 'weather.projectId',
      '控制台项目列表里的 10 位 Project ID（如 24A5B...）');
    cfgField(card, 'JWT 签发者 (Issuer，可选)', 'weather.iss',
      '一般留空或填与控制台一致的 Issuer');
    cfgField(card, '默认城市', 'weather.city',
      '语音问「今天/明天天气」且未说城市名时使用，如：北京 / 成都');
    box.appendChild(card);
    if (CFG['weather.kid'] || CFG['weather.projectId']) authSel.value = 'jwt';
    authSel.onchange = function () {
      toast(this.value === 'key'
        ? 'API Key 模式：只需填写 API Key 与默认城市'
        : 'JWT 模式：请填写 Kid 与 Project ID');
    };
    saveBtn(box, '保存天气配置', '天气配置已保存并同步到音箱');
  }

  /* 音色选项表：与老汪面板 1.3.12 的下拉逐项一致（含文字措辞）。
   * 老汪是所有安装包都验证过能用的，照抄不会有"网关不认这个 voice 名"的问题。 */
  var EDGE_VOICES = [
    { v: '', t: '默认（晓晓·女声）' },
    { v: 'zh-CN-YunxiNeural', t: '云希·男声（年轻）' },
    { v: 'zh-CN-YunjianNeural', t: '云健·男声（浑厚）' },
    { v: 'zh-CN-XiaoyiNeural', t: '晓伊·女声（活泼）' },
    { v: 'zh-CN-YunyangNeural', t: '云扬·男声（新闻）' },
    { v: 'zh-CN-liaoning-XiaobeiNeural', t: '晓北·女声（东北）' },
    { v: 'zh-CN-shaanxi-XiaoniNeural', t: '晓妮·女声（陕西）' }
  ];

  var XF_VOICES = [
    { v: '', t: '默认（小燕·女声）' },
    { v: 'xiaoyu', t: '小宇·男声' },
    { v: 'vixy', t: '小研·女声' },
    { v: 'vinn', t: '小楠·男声' }
  ];

  /* 设备侧默认音色是显式的 zh-CN-XiaoxiaoNeural，而老汪下拉里
   * 「晓晓」对应空 value（option value='' = 默认）。不归一化的话
   * select.value 赋了个不存在的值 → 下拉显示空白。 */
  function normEdgeVoice(v) {
    if (!v || v === 'zh-CN-XiaoxiaoNeural') return '';
    return v;
  }

  /* ============================================================
  /* ============================================================
   * 语音设置 —— 分区**完全**照老汪面板 1.3.12 的原始划分
   * ------------------------------------------------------------
   * 老汪把语音相关的东西分在两个互不相干的地方，之前混成一锅，
   * 才出现"播报音色到底是原厂的还是网关的"这种混乱：
   *
   *   ① 原厂固件能力 —— 老汪「声音与休眠」**一张卡**，原文顺序是：
   *        发音人（音色）        voice-select  FEMALE/SWEET/MALE/CHILDREN/LZL
   *        唤醒灵敏度            wk-sens      0.0/1.5/3.0/4.5/-1.5
   *        自定义唤醒词（4-6字）  wakeup-word  默认「小讯小讯」
   *        语速（0-100）         tts-speed    默认 70
   *        音调（0-100）         tts-pitch    默认 50
   *        休眠                  btn-dormant
   *      → 走原厂 CustomApiManager /set_voice /set_wakeup /set_tts /toggle_dormant
   *      → **语速音调也在这里**，不是网关的！关掉网关照样能调
   *
   *   ② 自建语音网关 —— 老汪「自建语音配置」Tab 的三张卡：
   *        网关地址       gw-url
   *        语音识别 ASR   sf-key（硅基流动）
   *        语音合成 TTS   AppID/APIKey/APISecret + Edge音色 + 讯飞发音人
   *                       + 连续对话轮数
   *      → 全部只在「自建语音模式」开启时有意义
   *      → 按定稿砍掉「语音激活」整块（激活码 + 6h 心跳）
   *
   * 小飞 r1_control「语音与音乐」里发音人是 6 项（多一个 TIANTIAN 天天），
   * 我们取并集：老汪 5 项 + 小飞天天 = 6 项，与后端 FACTORY_SPEAKERS 一致。
   * ============================================================ */

  /* 原厂发音人：必须与后端 VoiceAgent.FACTORY_SPEAKERS 的文案完全一致，
   * 避免下拉框选项名与下方「当前实际生效」提示不一致或缺少辨识度。 */
  var FACTORY_SPEAKERS = [
    { v: 'SWEET', t: '萱萱 · 甜美女声（出厂默认）' },
    { v: 'FEMALE', t: '小雯 · 标准女声' },
    { v: 'CHILDREN', t: '糖糖 · 活泼童声' },
    { v: 'LZL', t: '玲玲 · 知性女声 (LZL)' },
    { v: 'MALE', t: '小峰 · 浑厚男声' },
    { v: 'TIANTIAN', t: '天天 · 清亮男声（小飞独有）' }
  ];

  /* 唤醒灵敏度：老汪是 1 位小数的阈值偏移，默认 0.0（原厂标定） */
  var WAKE_SENS = [
    { v: '0', t: '默认（原厂标定）' },
    { v: '1.5', t: '稍抗误唤醒（+1.5）' },
    { v: '3', t: '明显抗误唤醒（+3）' },
    { v: '4.5', t: '强力抗误唤醒（+4.5）' },
    { v: '-1.5', t: '提高灵敏度（-1.5）' }
  ];

  function pageVoice(box) {
    var STATE = { engine: 'edge' };

    /* ============================================================
     * 第一区：原厂「声音与休眠」（与自建网关无关，永远可用）
     * ============================================================ */
    var c0 = el('div', 'card');
    c0.appendChild(el('div', 'hd', '声音与休眠（原厂）'));
    c0.appendChild(el('div', 'hint',
      '这一组是音箱固件自带的离线语音能力，关掉下面的自建语音网关也照样生效。'));

    /* ---------- 1. 发音人 ---------- */
    var spkSel = mkSelect('factory-speaker', FACTORY_SPEAKERS);
    c0.appendChild(labelWithInput('发音人（音色）', spkSel));
    var spkEff = effectiveNote(c0, '正在读取设备实际生效值…');
    var bSpkApply = el('button', 'btn', '切换音色');
    c0.appendChild(bSpkApply);

    /* 与后端 voice.speaker.options 同步下拉项文案，确保永不漂移 */
    send('voice.speaker.options', {}, function (ok, d) {
      if (!ok || !d || !d.speakers || !d.speakers.length) return;
      var keep = spkSel.value;
      spkSel.innerHTML = '';
      for (var i = 0; i < d.speakers.length; i++) {
        var it = d.speakers[i];
        var opt = document.createElement('option');
        opt.value = it.k || it.v || '';
        opt.textContent = it.t || it.n || opt.value;
        spkSel.appendChild(opt);
      }
      if (d.current) spkSel.value = d.current;
      else if (keep) spkSel.value = keep;
    });

    function loadSpeaker() {
      send('voice.speaker.get', {}, function (ok, d) {
        if (!ok || !d) {
          spkEff.textContent = '无法读取设备实际生效的发音人';
          spkEff.className = 'hint eff warn';
          return;
        }
        var cur = d.speaker || '';
        if (cur) {
          spkSel.value = cur;
          spkEff.textContent = d.isDefault
            ? '当前实际生效：' + (d.label || cur) + '（原厂出厂默认，从未修改过）'
            : '当前实际生效：' + (d.label || cur);
          spkEff.className = 'hint eff';
        } else {
          spkEff.textContent = '读不到实际生效值；可先选一项再点「切换音色」';
          spkEff.className = 'hint eff warn';
        }
      });
    }
    loadSpeaker();

    bSpkApply.onclick = function () {
      bSpkApply.disabled = true;
      send('voice.speaker.set', { speaker: spkSel.value }, function (ok, d, err) {
        bSpkApply.disabled = false;
        if (!ok) {
          toast('切换失败：' + ((d && d.note) || errText(err, 'voice.speaker.set')));
          return;
        }
        toast((d && d.note) || '已切换');
        loadSpeaker();
      });
    };

    /* ---------- 2. 唤醒灵敏度 ---------- */
    var sensF = el('div', 'field');
    sensF.style.marginTop = '15px';
    sensF.appendChild(el('label', null, '唤醒灵敏度'));
    var sensSel = mkSelect('wake-sens', WAKE_SENS);
    /* 老汪存的是 0.0/1.5/3.0/4.5/-1.5，可能是字符串也可能是数，
     * 统一按数值比较，避免 "3.0" 和 "3" 对不上导致下拉空白。 */
    var sensCur = parseFloat(CFG['voice.wakeupSens']);
    if (isNaN(sensCur)) sensCur = 0;
    for (var si = 0; si < WAKE_SENS.length; si++) {
      if (parseFloat(WAKE_SENS[si].v) === sensCur) sensSel.value = WAKE_SENS[si].v;
    }
    sensF.appendChild(sensSel);
    c0.appendChild(sensF);
    c0.appendChild(el('div', 'hint',
      '唤醒阈值偏移：正数更难唤醒，可抗电视/环境声误唤醒，但小声说话可能叫不应；'
      + '负数更灵敏。保存后立即生效，重启保持。'));
    var bSens = el('button', 'btn ghost', '保存唤醒灵敏度');
    c0.appendChild(bSens);

    /* ---------- 3. 自定义唤醒词 ---------- */
    var wakeF = el('div', 'field');
    wakeF.style.marginTop = '15px';
    wakeF.appendChild(el('label', null, '自定义唤醒词（4-6 个字）'));
    var wakeIn = mkInput('text', 'wakeWord', '小讯小讯');
    wakeF.appendChild(wakeIn);
    c0.appendChild(wakeF);

    /* ★ 当前实际生效值：定稿要求显示"设备真正在用的"，不是我们存的那份。
     *   ① 总线：原厂云知声引擎每次唤醒都投 type=33554432，
     *      载荷 {"wakeupWord":"小讯小讯"} —— 引擎自己报的，最可信
     *   ② 原厂 UserPerferenceUtil（effectiveWakeupword / 主唤醒词 / 唤醒词表） */
    var wakeEff = effectiveNote(c0, '正在读取设备实际生效值…');
    var wakeTag = el('div', 'hint', '');
    c0.appendChild(wakeTag);

    var wRow = el('div', 'row2');
    var bChk = el('button', 'btn ghost', '校验是否可用');
    var bWakeSet = el('button', 'btn', '修改唤醒词');
    wRow.appendChild(bChk);
    wRow.appendChild(bWakeSet);
    c0.appendChild(wRow);

    /* ---------- 4. 语速 / 音调（原厂 TTS，不是网关的）---------- */
    /* 语速/音调并排两列：用 .field2 而不是 .row2 —— row2 是给按钮用的，
     * 套在输入框上会把输入框压成窄条（已踩到，截图里只有 60px 宽）。 */
    var speedIn = mkInput('number', 'tts-speed', '70');
    speedIn.min = '0'; speedIn.max = '100';
    var pitchIn = mkInput('number', 'tts-pitch', '50');
    pitchIn.min = '0'; pitchIn.max = '100';
    var ttF = el('div', 'field2');
    ttF.style.marginTop = '15px';
    var sf = el('div', 'field');
    sf.appendChild(el('label', null, '语速（0-100，默认 70）'));
    sf.appendChild(speedIn);
    var pf = el('div', 'field');
    pf.appendChild(el('label', null, '音调（0-100，默认 50）'));
    pf.appendChild(pitchIn);
    ttF.appendChild(sf);
    ttF.appendChild(pf);
    c0.appendChild(ttF);
    c0.appendChild(mkChips([
      { v: '45,50', t: '慢速清晰 (45/50)' },
      { v: '70,50', t: '原厂标准 (70/50)' },
      { v: '85,55', t: '轻快活泼 (85/55)' }
    ], function (v) {
      var parts = v.split(',');
      speedIn.value = parts[0];
      pitchIn.value = parts[1];
    }, '70,50'));
    var bTts = el('button', 'btn ghost', '应用语速/音调');
    c0.appendChild(bTts);

    /* ---------- 5. 最长识别时长 + 唤醒与休眠 / 麦克风 ---------- */
    var asrMaxIn = mkInput('number', 'asr-max-sec', '25');
    asrMaxIn.min = '1'; asrMaxIn.max = '30';
    asrMaxIn.value = String(CFG['voice.asrMaxDuration'] || 25);
    c0.appendChild(labelWithInput('最长识别时长（1-30 秒，默认 25）', asrMaxIn));
    var bAsrMax = el('button', 'btn ghost', '保存识别时长');
    c0.appendChild(bAsrMax);

    c0.appendChild(el('div', 'subhd', '语音助手、休眠与麦克风'));
    var assistNote = effectiveNote(c0, '正在读取当前休眠与麦克风状态…');
    var assistList = el('div', 'actList');
    var bWakeNow = el('button', 'btn soft', '唤醒');
    bWakeNow.id = 'btnWakeAssistant';
    var bDormant = el('button', 'btn ghost', '执行');
    bDormant.id = 'btnDormantToggle';
    var bMic = el('button', 'btn danger', '禁用');
    bMic.id = 'btnMicToggle';
    assistList.appendChild(mkActionRow('🔊', '唤醒小讯', '立即唤醒音箱语音助手进入聆听', bWakeNow));
    var rDormant = mkActionRow('🌙', '开始休眠', '让设备进入低功耗休眠（停止语音响应）', bDormant);
    rDormant.id = 'rowDormant';
    assistList.appendChild(rDormant);
    var rMic = mkActionRow('🎙', '禁用麦克风', '临时关闭麦克风拾音（重启后自动恢复）', bMic);
    rMic.id = 'rowMic';
    assistList.appendChild(rMic);
    c0.appendChild(assistList);

    box.appendChild(c0);

    /* ============================================================
     * 第二区：小爱同学 Lite 集成（独立接管唤醒，与 AI 大模型互不互斥）
     * ============================================================ */
    var cXa = el('div', 'card');
    cXa.id = 'xiaoaiCard';
    cXa.appendChild(el('div', 'hd', '小爱同学 Lite 集成（独立接管）'));
    cXa.appendChild(el('div', 'hint',
      '开启后音箱被唤醒时将直接拉起小爱 Lite（com.xiaomi.xiaoailite）对话，优先级高于自建网关与原厂云知声；与「AI 大模型」互不冲突，关闭即恢复「ASR → 意图决策 → AI 兜底」链路。'));
    cfgSwitch(cXa, '启用小爱同学接管', 'voice.xiaoaiEnabled');
    var xiaoaiNote = effectiveNote(cXa, '正在检测设备是否安装小爱 Lite…');
    var xiaoaiList = el('div', 'actList');
    var bXiaoaiWake = el('button', 'btn soft', '唤醒');
    bXiaoaiWake.id = 'btnXiaoaiWake';
    var bXiaoaiRestart = el('button', 'btn ghost', '重启');
    bXiaoaiRestart.id = 'btnXiaoaiRestart';
    xiaoaiList.appendChild(mkActionRow('🎙', '唤醒小爱', '向 com.xiaomi.xiaoailite 发送语音唤醒指令', bXiaoaiWake));
    xiaoaiList.appendChild(mkActionRow('⟳', '重启小爱服务', '小爱响应异常时可尝试重启服务进程', bXiaoaiRestart));
    cXa.appendChild(xiaoaiList);
    box.appendChild(cXa);

    send('voice.xiaoai.state', {}, function (ok, xd) {
      if (ok && xd && xd.installed) {
        xiaoaiNote.textContent = '已检测到小爱 Lite（' + (xd.versionName || 'v' + xd.versionCode) + '）';
        xiaoaiNote.className = 'hint eff';
      } else {
        xiaoaiNote.textContent = '未检测到 com.xiaomi.xiaoailite（可通过「设备维护 → 文件/ADB」上传并安装小爱 Lite APK）';
        xiaoaiNote.className = 'hint eff warn';
      }
    });
    bXiaoaiWake.onclick = function () {
      send('voice.xiaoai.wake', {}, function (ok, d, err) {
        toast(ok ? '已发送小爱唤醒指令' : ('操作失败：' + ((d && d.msg) || errText(err, 'voice.xiaoai.wake'))));
      });
    };
    bXiaoaiRestart.onclick = function () {
      if (!confirm('确认重启小爱同学 Lite 服务？')) return;
      send('voice.xiaoai.restart', {}, function (ok, d, err) {
        toast(ok ? '已尝试重启小爱服务' : ('操作失败：' + ((d && d.msg) || errText(err, 'voice.xiaoai.restart'))));
      });
    };

    /* ============================================================
     * 第三区：自建语音网关（参考老汪面板 · 清晰拆解所需 API）
     * ============================================================ */
    var c1 = el('div', 'card');
    c1.appendChild(el('div', 'hd', '自建语音网关（参考老汪方案）'));
    c1.appendChild(mkGuide(
      '<b>看不懂需要填哪些项？按模式拆解如下（关掉下方开关则全部不用填）：</b><br>'
      + '· <b>免网关 · 本机直连</b>：只需填写下方<b>硅基流动 ASR Key</b>，并在「AI 大模型」页配好模型；<b>播报直接使用音箱本地离线音色</b>，无需 Edge/讯飞 TTS。<br>'
      + '· <b>Docker 容器网关（r1-gateway）</b>：填入局域网容器地址（如 <code>http://192.168.1.12:8090</code>），可选硅基流动或讯飞识别，并使用微软 Edge-TTS（免密钥）或讯飞 TTS 播报。<br>'
      + '<span style="color:#58D68D">关闭下方开关时仍可保留原厂云知声 ASR + 本地意图决策 + 已配置的 AI 大模型兜底（未配大模型则放行回原厂）。</span>',
      true
    ));

    var gwRow = el('div', 'kv');
    gwRow.appendChild(el('span', null, '自建语音模式'));
    var swWrap = el('label', 'sw');
    var gwCb = document.createElement('input');
    gwCb.type = 'checkbox';
    gwCb.id = 'gwOn';
    swWrap.appendChild(gwCb);
    swWrap.appendChild(el('i'));
    gwRow.appendChild(swWrap);
    c1.appendChild(gwRow);
    c1.appendChild(el('div', 'hint',
      '开启后由自建网关 / 硅基流动负责语音转文字（不走云知声 ASR）；关闭则使用原厂云知声 ASR，依然经过意图决策器执行本地技能与 AI 大模型兜底。'));

    var gwBody = el('div', 'gwBody');
    gwBody.id = 'gwBody';

    /* ---- 0. 对话模式选择（容器网关 / 免网关本机直连） ---- */
    var gwModeSel = mkSelect('gw-mode', [
      { v: 'gateway', t: '自建语音网关容器（r1-gateway · 完整能力）' },
      { v: 'direct_ai', t: '免网关 · 本机直连大模型（硅基流动 ASR + AI 大模型页配置）' }
    ]);
    gwBody.appendChild(labelWithInput('语音网关运行模式', gwModeSel));
    var gwModeHint = el('div', 'hint', '');
    gwBody.appendChild(gwModeHint);

    /* ---- ① 网关地址（仅 gateway 模式必填） ---- */
    var gwUrlWrap = el('div', '');
    gwUrlWrap.id = 'gwUrlWrap';
    gwUrlWrap.appendChild(el('div', 'subhd', '① 网关服务（容器模式必选）'));
    var gwUrl = mkInput('text', 'gw-url', 'http://192.168.1.12:8090');
    gwUrlWrap.appendChild(labelWithInput('网关容器地址（r1-gateway）', gwUrl));
    gwUrlWrap.appendChild(el('div', 'hint',
      '填局域网部署的 r1-gateway 地址（含 http:// 和端口，如 http://192.168.1.12:8090）；音箱将把麦克风音频 POST 到 /asr、对话发给 /nlu、合成走 /tts。'));
    gwBody.appendChild(gwUrlWrap);

    /* ---- ② 语音识别 ASR ---- */
    gwBody.appendChild(el('div', 'subhd', '② 语音识别 ASR（人声转文字）'));
    var asrSel = mkSelect('asr-model', [
      { v: 'FunAudioLLM/SenseVoiceSmall', t: '硅基流动 SenseVoiceSmall（默认推荐 · 免费）' },
      { v: 'TeleAI/TeleSpeechASR', t: '硅基流动 TeleSpeechASR（中文方言增强）' },
      { v: 'xfyun', t: '仅使用讯飞语音听写（容器网关模式下可用）' }
    ]);
    gwBody.appendChild(labelWithInput('ASR 识别模型', asrSel));
    var sfKey = mkInput('password', 'sf-key', 'sk-...（cloud.siliconflow.cn 获取）');
    gwBody.appendChild(labelWithInput('硅基流动 API Key（ASR 必填/网关可选）', sfKey));
    var asrGwGuide = mkGuide(
      '<b>语音识别说明：</b><br>'
      + '主力：<b>硅基流动 SenseVoiceSmall</b>（免费，需实名认证）。API Key 获取：<code>cloud.siliconflow.cn</code> 控制台 - API 密钥。<b>留空 = 识别走讯飞备用</b>。<br>'
      + '备用：<b>讯飞语音听写</b>，与下方语音合成密钥共用一套（同一 AppID，需在讯飞控制台开通「语音听写」服务；新用户礼包最高 50 万次/年 + 每日 500 次）。'
    );
    gwBody.appendChild(asrGwGuide);
    var asrDirectGuide = mkGuide(
      '<b>免网关 · 本机直连说明：</b><br>'
      + '本模式直接把四麦录音上传到<b>硅基流动</b>识别，再走本地意图决策 /「AI 大模型」页配置的模型，并用<b>音箱本地离线音色</b>播报回复，<b>无需 Edge-TTS 或讯飞 TTS</b>（已自动隐藏相关选项）。'
    );
    asrDirectGuide.style.display = 'none';
    gwBody.appendChild(asrDirectGuide);

    var crIn = mkSelect('chat-rounds', [
      { v: '1', t: '1 轮（单次问答结束）' },
      { v: '3', t: '3 轮' },
      { v: '5', t: '5 轮（推荐 · 连续追问）' },
      { v: '10', t: '10 轮' },
      { v: '20', t: '20 轮（上限）' }
    ]);
    var crF = el('div', 'field');
    crF.style.marginTop = '12px';
    crF.appendChild(el('label', null, '连续对话轮数（用完自动回到待唤醒状态）'));
    crF.appendChild(crIn);
    gwBody.appendChild(crF);

    /* ---- ③ 语音合成 TTS（仅容器网关生效，免网关模式自动隐藏） ---- */
    var gwTtsWrap = el('div', '');
    gwTtsWrap.id = 'gwTtsWrap';
    gwTtsWrap.appendChild(el('div', 'subhd', '③ 语音合成 TTS（仅容器网关模式生效）'));
    var engSel = mkSelect('tts-engine', [
      { v: 'edge', t: '微软 Edge-TTS（主力 · 免费免密钥）' },
      { v: 'xf', t: '科大讯飞在线语音合成（需填下方三件套）' }
    ]);
    gwTtsWrap.appendChild(labelWithInput('默认合成引擎', engSel));

    var xfApp = mkInput('text', 'xf-appid', '不用讯飞可留空');
    gwTtsWrap.appendChild(labelWithInput('讯飞 AppID（备用识别/合成，可选）', xfApp));
    var xfKey = mkInput('password', 'xf-apikey', '不用讯飞可留空');
    gwTtsWrap.appendChild(labelWithInput('讯飞 APIKey（可选）', xfKey));
    var xfSec = mkInput('password', 'xf-apisecret', '不用讯飞可留空');
    gwTtsWrap.appendChild(labelWithInput('讯飞 APISecret（可选）', xfSec));
    gwTtsWrap.appendChild(mkGuide(
      '<b>语音合成与讯飞密钥说明：</b><br>'
      + '主引擎为<b>微软 Edge-TTS</b>（免费、免配置）。此处填讯飞密钥后，Edge 故障时自动切换讯飞发音人（每日 500 次免费额度），并同时兼作 ASR 备用识别。<br>'
      + '密钥获取：<code>xfyun.cn</code> 控制台 - 在线语音合成服务页（创建应用并领取免费额度后，若兼作 ASR 备用还需在同一应用开通语音听写）。<b>三项全部留空 = 仅使用 Edge-TTS</b>。'
    ));

    var edgeSel = mkSelect('edge-voice', EDGE_VOICES);
    gwTtsWrap.appendChild(labelWithInput('Edge-TTS 音色', edgeSel));

    var xfSel = mkSelect('xf-voice', XF_VOICES);
    gwTtsWrap.appendChild(labelWithInput('讯飞发音人（备用音色）', xfSel));

    var pRow = el('div', 'row2');
    var bPrevEdge = el('button', 'btn ghost', '试听 Edge 音色');
    var bPrevXf = el('button', 'btn ghost', '试听讯飞音色');
    pRow.appendChild(bPrevEdge);
    pRow.appendChild(bPrevXf);
    gwTtsWrap.appendChild(pRow);
    gwBody.appendChild(gwTtsWrap);

    c1.appendChild(gwBody);
    box.appendChild(c1);

    /* ---------- 保存与测试 ---------- */
    var gwActRow = el('div', 'row2');
    var bSave = el('button', 'btn', '保存全部网关配置');
    var bGwPing = el('button', 'btn ghost', '测试网关连通');
    bGwPing.id = 'bGwPing';
    gwActRow.appendChild(bSave);
    gwActRow.appendChild(bGwPing);
    box.appendChild(gwActRow);
    var gwPingOut = el('div', 'hint', '');
    box.appendChild(gwPingOut);
    bGwPing.onclick = function () {
      bGwPing.disabled = true;
      gwPingOut.textContent = '正在测试…';
      send('gateway.ping', { url: gwUrl.value }, function (ok, d, err) {
        bGwPing.disabled = false;
        if (!ok) {
          gwPingOut.textContent = '网关不可达：' + ((d && d.msg) || errText(err, 'gateway.ping'));
          gwPingOut.className = 'hint eff warn';
        } else {
          gwPingOut.textContent = '网关连通正常（' + (d && d.url ? d.url : '') + '）';
          gwPingOut.className = 'hint eff';
        }
      });
    };

    /* ===================== 装载 ===================== */
    function applyEngine(e) {
      STATE.engine = (e === 'xf') ? 'xf' : 'edge';
      engSel.value = STATE.engine;
    }
    engSel.onchange = function () { applyEngine(this.value); };

    function syncGwModeUi(mode) {
      if (mode !== 'direct_ai') mode = 'gateway';
      var isGw = (mode === 'gateway');
      gwModeSel.value = mode;
      gwUrlWrap.style.display = isGw ? '' : 'none';
      gwTtsWrap.style.display = isGw ? '' : 'none';
      bGwPing.style.display = isGw ? '' : 'none';
      asrGwGuide.style.display = isGw ? '' : 'none';
      asrDirectGuide.style.display = isGw ? 'none' : '';
      if (!isGw) {
        gwPingOut.textContent = '';
        gwModeHint.textContent = '免部署 Docker 容器：直接使用下方硅基流动 API Key 识别人声，再调用「AI 大模型」页配置的模型对话，并用音箱本地离线音色播报回复。';
      } else {
        gwModeHint.textContent = '需在局域网 NAS/PC 运行 r1-gateway 容器，支持完整四麦 ASR + 多模型 + Edge/讯飞 TTS + Home Assistant。';
      }
    }
    gwModeSel.onchange = function () { syncGwModeUi(this.value); };

    send('gateway.get', {}, function (ok, g) {
      if (!ok || !g) return;
      gwCb.checked = !!g.enabled;
      gwBody.className = 'gwBody' + (g.enabled ? ' show' : '');
      syncGwModeUi(g.gw_mode || 'gateway');
      gwUrl.value = g.gw_url || '';
      sfKey.value = g.sf_key || '';
      if (g.asr_model) asrSel.value = g.asr_model;
      xfApp.value = g.app_id || '';
      xfKey.value = g.api_key || '';
      xfSec.value = g.api_secret || '';
      crIn.value = String(g.chat_rounds == null ? 5 : g.chat_rounds);
      edgeSel.value = normEdgeVoice(g.edge_voice);
      xfSel.value = g.xf_voice || '';
      applyEngine(g.tts_engine || 'edge');
    });

    /* 语速/音调：老汪默认 70 / 50，存在通用配置里 */
    if (CFG['voice.ttsSpeed'] != null && CFG['voice.ttsSpeed'] !== '1.0') {
      speedIn.value = String(CFG['voice.ttsSpeed']);
    } else {
      speedIn.value = '70';
    }
    if (CFG['voice.ttsPitch'] != null) pitchIn.value = String(CFG['voice.ttsPitch']);
    if (wakeIn.value === '' && CFG['voice.wakeupWord']) wakeIn.value = CFG['voice.wakeupWord'];

    /* ===================== 交互：原厂区 ===================== */
    function loadWake() {
      send('voice.wakeup.get', {}, function (ok, d) {
        if (!ok || !d) {
          wakeEff.textContent = '无法读取设备实际生效值';
          wakeEff.className = 'hint eff warn';
          return;
        }
        var actual = d.actual || '';
        var saved = d.saved || '';
        if (!saved && wakeIn.value === '' && actual) wakeIn.value = actual;
        /* 读不到就不再写"读取不到"——设备没改过唤醒词时用的就是原厂默认值，
         * 后端已经回填 FACTORY_DEFAULT_WAKEUP 并标 isDefault，这里按来源给措辞。 */
        var mis = saved && saved !== actual;
        var srcTxt = d.source === 'bus' ? '原厂引擎上报'
                   : d.source === 'device' ? '原厂固件配置'
                   : '原厂出厂默认';
        if (d.isDefault) {
          wakeEff.textContent = '当前实际生效：' + actual
            + '（原厂出厂默认，从未修改过；要换就改上面的输入框再点「修改唤醒词」）';
          wakeEff.className = 'hint eff';
        } else {
          wakeEff.textContent = '当前实际生效：' + actual + '（来源：' + srcTxt + '）'
            + (mis ? '，与输入框里的「' + saved + '」不一致，保存后才会切换' : '');
          wakeEff.className = 'hint eff' + (mis ? ' warn' : '');
        }
      });
    }
    loadWake();

    bSens.onclick = function () {
      saveCfg({ 'voice.wakeupSens': sensSel.value },
        '唤醒灵敏度已保存');
    };

    bChk.onclick = function () {
      var w = (wakeIn.value || '').replace(/\s/g, '');
      if (!w) { toast('请先填唤醒词'); return; }
      send('voice.wakeup.check', { word: w }, function (ok, d, err) {
        if (ok && d) {
          wakeTag.textContent = '「' + w + '」可用（校验来源：'
            + (d.source === 'factory' ? '原厂引擎' : '本地规则') + '）';
          wakeTag.className = 'hint eff';
        } else {
          wakeTag.textContent = (d && d.msg) || errText(err, 'voice.wakeup.check');
          wakeTag.className = 'hint eff warn';
        }
      });
    };

    bWakeSet.onclick = function () {
      var w = (wakeIn.value || '').replace(/\s/g, '');
      /* 老汪的校验是 4-6 个字，原厂 isWakeupWordValid 更严；
       * 先按老汪这条底线拦一次，给出和参考固件一致的提示。 */
      if (w.length < 4 || w.length > 6) { toast('唤醒词需 4-6 个字'); return; }
      send('voice.wakeup.set', { word: w }, function (ok, d, err) {
        if (!ok) { toast('修改失败：' + ((d && d.msg) || errText(err, 'voice.wakeup.set'))); return; }
        toast(d && d.applied ? '唤醒词已修改' : '已保存（引擎未接受，见提示）');
        loadWake();
      });
    };

    bTts.onclick = function () {
      send('voice.tts.set', {
        speed: String(parseInt(speedIn.value, 10) || 70),
        pitch: String(parseInt(pitchIn.value, 10) || 50)
      }, function (ok, d, err) {
        if (!ok) { toast('设置失败：' + errText(err, 'voice.tts.set')); return; }
        toast('已应用语速/音调');
      });
    };

    var assistState = { dormant: false, micEnabled: true };
    function loadAssistantState() {
      send('voice.assistant.state', {}, function (ok, d) {
        if (!ok || !d) {
          assistNote.textContent = '语音状态读取失败（请检查语音引擎是否就绪）';
          assistNote.className = 'hint eff warn';
          return;
        }
        assistState.dormant = !!d.dormant;
        assistState.micEnabled = d.micEnabled !== false && !d.isIdle;
        bDormant.textContent = assistState.dormant ? '退出' : '执行';
        if ($('rowDormant')) {
          $('rowDormant').querySelector('.actTitle').textContent = assistState.dormant ? '退出休眠' : '开始休眠';
          $('rowDormant').querySelector('.actSub').textContent = assistState.dormant ? '当前处于休眠状态，点击恢复工作' : '让设备进入低功耗休眠（停止语音响应）';
        }
        bMic.textContent = assistState.micEnabled ? '禁用' : '启用';
        bMic.className = assistState.micEnabled ? 'btn danger' : 'btn soft';
        if ($('rowMic')) {
          $('rowMic').querySelector('.actTitle').textContent = assistState.micEnabled ? '禁用麦克风' : '启用麦克风';
          $('rowMic').querySelector('.actSub').textContent = assistState.micEnabled ? '临时关闭麦克风拾音（重启后自动恢复）' : '当前已静音，点击恢复语音唤醒';
        }
        if (d.asrMaxDuration) asrMaxIn.value = String(d.asrMaxDuration);
        var stText = assistState.dormant ? '休眠中'
          : (!assistState.micEnabled ? '麦克风已禁用（仅临时）' : '正常聆听');
        assistNote.textContent = '当前状态：' + stText + ' · 识别上限 ' + (d.asrMaxDuration || 25) + ' 秒';
        assistNote.className = 'hint eff' + ((assistState.dormant || !assistState.micEnabled) ? ' warn' : '');
      });
    }
    loadAssistantState();

    bAsrMax.onclick = function () {
      var n = parseInt(asrMaxIn.value, 10);
      if (isNaN(n) || n < 1) n = 1;
      if (n > 30) n = 30;
      asrMaxIn.value = String(n);
      bAsrMax.disabled = true;
      send('voice.asrMax.set', { duration: n }, function (ok, d, err) {
        bAsrMax.disabled = false;
        if (!ok) { toast('设置失败：' + errText(err, 'voice.asrMax.set')); return; }
        CFG['voice.asrMaxDuration'] = n;
        toast('识别时长已设为 ' + n + ' 秒');
        loadAssistantState();
      });
    };

    bWakeNow.onclick = function () {
      bWakeNow.disabled = true;
      send('device.wake', {}, function (ok, d, err) {
        bWakeNow.disabled = false;
        if (!ok) { toast('唤醒失败：' + errText(err, 'device.wake')); return; }
        toast('已唤醒语音助手');
        setTimeout(loadAssistantState, 400);
      });
    };

    bDormant.onclick = function () {
      var want = !assistState.dormant;
      if (!confirm(want ? '进入休眠后音箱将停止响应语音唤醒，确定？' : '将退出休眠并恢复正常工作，确定？')) return;
      bDormant.disabled = true;
      send('voice.dormant.toggle', { on: want }, function (ok, d, err) {
        bDormant.disabled = false;
        if (ok && d) {
          assistState.dormant = !!d.dormant;
          toast(assistState.dormant ? '已下发进入休眠' : '已下发退出休眠');
          setTimeout(loadAssistantState, 600);
        } else {
          toast('操作失败：' + errText(err, 'voice.dormant.toggle'));
        }
      });
    };

    bMic.onclick = function () {
      var wantMic = !assistState.micEnabled;
      if (!wantMic && !confirm('禁用麦克风后音箱将无法被语音唤醒（重启自动恢复），确定？')) return;
      bMic.disabled = true;
      send('voice.mic.set', { enabled: wantMic }, function (ok, d, err) {
        bMic.disabled = false;
        if (!ok) { toast('操作失败：' + errText(err, 'voice.mic.set')); return; }
        toast(wantMic ? '麦克风已启用' : '麦克风已禁用');
        loadAssistantState();
      });
    };

    /* ===================== 交互：网关区 ===================== */
    gwCb.onchange = function () {
      var want = this.checked;
      var self = this;
      send('gateway.toggle', { on: want, gw_mode: gwModeSel.value || 'gateway' }, function (ok, d, err) {
        if (!ok) {
          self.checked = false;
          gwBody.className = 'gwBody';
          if (err === 'E_NO_URL' || (d && d.needUrl)) {
            toast('请先填写网关地址再开启');
            gwBody.className = 'gwBody show';
          } else {
            toast('切换失败：' + errText(err, 'gateway.toggle'));
          }
          return;
        }
        gwBody.className = 'gwBody' + (d.on ? ' show' : '');
        self.checked = !!d.on;
        toast(d.on ? '自建语音模式:已开启' : '自建语音模式:已关闭');
      });
    };

    bSave.onclick = function () {
      var body = {
        gw_mode: gwModeSel.value || 'gateway',
        gw_url: gwUrl.value,
        sf_key: sfKey.value,
        asr_model: asrSel.value,
        app_id: xfApp.value,
        api_key: xfKey.value,
        api_secret: xfSec.value,
        edge_voice: edgeSel.value || 'zh-CN-XiaoxiaoNeural',
        xf_voice: xfSel.value,
        tts_engine: engSel.value || STATE.engine,
        chat_rounds: parseInt(crIn.value, 10) || 5
      };
      send('gateway.set', body, function (ok, d, err) {
        if (!ok) { toast('保存失败：' + errText(err, 'gateway.set')); return; }
        send('voice.tone.set', {
          edgeVoice: edgeSel.value || 'zh-CN-XiaoxiaoNeural',
          xfVoice: xfSel.value,
          engine: STATE.engine
        }, function () { });
        loadConfig();
        toast('配置已保存');
      });
    };

    bPrevEdge.onclick = function () {
      preview('edge', edgeSel.value || 'zh-CN-XiaoxiaoNeural', bPrevEdge);
    };
    bPrevXf.onclick = function () { preview('xf', xfSel.value, bPrevXf); };

    function preview(engine, voice, btn) {
      var u = (gwUrl.value || '').trim();
      if (!u) { toast('请先填写「网关地址 URL」'); return; }
      var old = btn.textContent;
      btn.textContent = '合成中…';
      btn.disabled = true;
      send('voice.tts.preview', {
        engine: engine,
        voice: voice,
        url: u,
        sf_key: sfKey.value,
        app_id: xfApp.value,
        api_key: xfKey.value,
        api_secret: xfSec.value,
        edge_voice: edgeSel.value || 'zh-CN-XiaoxiaoNeural',
        xf_voice: xfSel.value
      }, function (ok, d, err) {
        btn.textContent = old;
        btn.disabled = false;
        if (!ok) { toast('试听失败：' + errText(err, 'voice.tts.preview')); return; }
        toast('试听播放完成');
      });
    }
  }

  /* 生成「标签 + 已有 input」的一行（给动态创建的元素复用） */
  function labelWithInput(label, input) {
    var f = el('div', 'field');
    f.appendChild(el('label', null, label));
    f.appendChild(input);
    return f;
  }

  function mkInput(type, id, ph) {
    var i = document.createElement('input');
    i.type = type || 'text';
    i.id = id;
    if (ph) i.placeholder = ph;
    return i;
  }

  function mkSelect(id, opts) {
    var s = document.createElement('select');
    s.id = id;
    for (var i = 0; i < opts.length; i++) {
      var o = document.createElement('option');
      o.value = opts[i].v;
      o.textContent = opts[i].t;
      s.appendChild(o);
    }
    return s;
  }

  function pageLight(box) {
    var c1 = el('div', 'card');
    c1.appendChild(el('div', 'hd', '基础'));
    var kv = el('div', 'kv');
    kv.appendChild(el('span', null, '灯光开关'));
    var sw = el('label', 'sw');
    var cb = document.createElement('input');
    cb.type = 'checkbox';
    cb.id = 'lightOn';
    sw.appendChild(cb);
    sw.appendChild(el('i'));
    kv.appendChild(sw);
    c1.appendChild(kv);
    cb.onchange = function () {
      var on = this.checked;
      var self = this;
      self.disabled = true;
      send('light.power', { on: on }, function (ok, d, err) {
        self.disabled = false;
        if (!ok) {
          // 以设备真实状态回弹，不骗人
          send('light.state', {}, function (ok2, st) {
            self.checked = !!(ok2 && st && st.powered);
            toast('灯光切换失败：' + errText(err, 'light.power'));
          });
          return;
        }
        toast(on ? '灯光已开启' : '灯光已关闭');
      });
    };
    // 进页面时同步真实开关态
    send('light.state', {}, function (ok, st) {
      if (ok && st) cb.checked = !!st.powered;
    });
    var scSw = mkSwitch('lightScale', CFG['light.scale'] === 1 || CFG['light.scale'] === '1' || CFG['light.scale'] === true);
    var scRow = el('div', 'kv');
    scRow.appendChild(el('span', null, '灯环缩放（节奏扩展）'));
    scRow.appendChild(scSw.wrap);
    c1.appendChild(scRow);
    scSw.input.onchange = function () {
      var val = this.checked ? 1 : 0;
      send('light.scale', { value: val }, function (ok, d, err) {
        if (!ok) { toast('缩放切换失败：' + errText(err, 'light.scale')); return; }
        saveCfg({ 'light.scale': val }, val ? '灯环缩放已开启' : '灯环缩放已关闭');
      });
    };
    box.appendChild(c1);

    var c2 = el('div', 'card');
    c2.appendChild(el('div', 'hd', '效果与颜色'));
    cfgSelect(c2, '灯光效果', 'light.effect', [
      { v: 'mono', t: '单色常亮 (mono)' },
      { v: 'off', t: '关闭灯光 (off)' },
      { v: 'rainbow', t: '七彩呼吸 (rainbow · 需扩展支持)' },
      { v: 'rotate', t: '旋转流光 (rotate · 需扩展支持)' },
      { v: 'pulse', t: '音乐律动 (pulse · 需扩展支持)' }
    ], '注：R1 原厂底包仅实现了单色与开关；动态效果未支持时会提示不可用。');
    var brIn = cfgField(c2, '亮度（0-100）', 'light.brightness', '0 为最暗，100 为最亮');
    c2.appendChild(mkChips([
      { v: '20', t: '20% 夜灯' },
      { v: '50', t: '50% 柔和' },
      { v: '80', t: '80% 标准' },
      { v: '100', t: '100% 最亮' }
    ], function (v) { brIn.value = v; }, String(CFG['light.brightness'] || '80')));

    var spIn = cfgField(c2, '动画速度（1-100）', 'light.speed', '动态模式时的流动速度');
    c2.appendChild(mkChips([
      { v: '20', t: '慢速 20' },
      { v: '50', t: '标准 50' },
      { v: '85', t: '快速 85' }
    ], function (v) { spIn.value = v; }, String(CFG['light.speed'] || '50')));

    var colIn = cfgField(c2, '灯环颜色（十六进制 #RRGGBB）', 'light.color', '点下方色块快速选色，或手填十六进制值');
    var swRow = el('div', 'swatchRow');
    var COLORS = ['#4C8DFF', '#34C759', '#FF9F0A', '#FF453A', '#BF5AF2', '#FFFFFF'];
    var swBtns = [];
    for (var ci2 = 0; ci2 < COLORS.length; ci2++) {
      (function (hex) {
        var sb = el('button', 'swatch' + (String(CFG['light.color'] || '#4C8DFF').toUpperCase() === hex ? ' on' : ''));
        sb.type = 'button';
        sb.style.background = hex;
        sb.title = hex;
        sb.onclick = function () {
          for (var j = 0; j < swBtns.length; j++) swBtns[j].className = 'swatch';
          sb.className = 'swatch on';
          colIn.value = hex;
        };
        swBtns.push(sb);
        swRow.appendChild(sb);
      })(COLORS[ci2]);
    }
    c2.appendChild(swRow);
    box.appendChild(c2);

    var b = el('button', 'btn', '应用灯光设置');
    b.onclick = function () {
      var effect = $('c_light_effect').value;
      var color = $('c_light_color').value;
      var isOff = (effect === 'off');
      // ★ 先下发亮度/速度（!isOff 时）再切换效果，确保动画启动即按最新参数运行；
      //   effect=off 时绝不发亮度，避免把刚熄灭的灯重新点亮。
      if (!isOff) {
        send('light.brightness', { value: parseInt($('c_light_brightness').value, 10) });
        send('light.speed', { value: parseInt($('c_light_speed').value, 10) });
        send('light.scale', { value: scSw.isOn() ? 1 : 0 });
      }
      send('light.effect', { effect: effect, color: color }, function (ok, d, err) {
        if (!ok) {
          toast('应用失败：' + errText(err, 'light.effect') + '（该效果可能未实现）');
          return;
        }
        // 开关跟着效果走，避免"灯灭了但开关还显示开着"
        var sw = document.getElementById('lightOn');
        if (sw) sw.checked = !isOff;
        // 存下参数，下次进来还是这套
        saveCfg({
          'light.effect': effect,
          'light.color': color,
          'light.brightness': $('c_light_brightness').value,
          'light.speed': $('c_light_speed').value,
          'light.scale': scSw.isOn() ? 1 : 0
        }, isOff ? '灯光已关闭' : '灯光已应用');
      });
    };
    box.appendChild(b);
  }

  function pageCast(box) {
    var card = el('div', 'card');
    card.appendChild(el('div', 'hd', '投放服务'));
    // 开关既落盘也真实下发
    cfgSwitch(card, 'DLNA', 'cast.dlna', function (on) {
      send('cast.dlna', { on: on }, function (ok, d, err) {
        if (!ok) toast('切换失败：' + errText(err, 'cast.dlna'));
      });
    });
    cfgSwitch(card, 'AirPlay', 'cast.airplay', function (on) {
      send('cast.airplay', { on: on }, function (ok, d, err) {
        if (!ok) toast('切换失败：' + errText(err, 'cast.airplay'));
      });
    });
    cfgSwitch(card, 'MiPlay（小米投屏）', 'cast.miplay', function (on) {
      send('cast.miplay', { on: on }, function (ok, d, err) {
        if (!ok) toast('该设备不支持 MiPlay');
      });
    });
    cfgSwitch(card, '投放服务后台常驻', 'cast.keepAlive');
    card.appendChild(el('div', 'hint', '开启「后台常驻」后，音箱重启时将自动恢复上面已开启的投放服务。'));

    // 显示设备实际状态，让"开了但没生效"一眼可见
    send('cast.state', {}, function (ok, d) {
      if (!ok || !d) return;
      var kv = el('div', 'kv');
      kv.appendChild(el('span', null, '设备当前支持'));
      kv.appendChild(el('span', 'm',
        'DLNA ' + (d.dlna ? '✓' : '✗') +
        ' · AirPlay ' + (d.airport ? '✓' : '✗') +
        ' · MiPlay ' + (d.miplay ? '✓' : '✗')));
      card.appendChild(kv);
    });
    box.appendChild(card);

    /* ============================================================
     * MiPlay 妙播设置 —— 照小飞「MiPlay设置」复刻
     * ------------------------------------------------------------
     * 小飞原版有：服务开关、声道（仅左/立体声/仅右）、同步补偿
     * -500~500ms、队列水位、组队与局域网发现。
     * 组队/发现依赖小飞自己的私有扩展，宿主没暴露就明确提示，
     * 不摆一个点了没反应的按钮。
     * ============================================================ */
    var mp = el('div', 'card');
    mp.appendChild(el('div', 'hd', 'MiPlay 妙播'));
    mp.appendChild(el('div', 'hint',
      '小米妙播支持多台音箱组立体声。声道与同步补偿只对 MiPlay 投送生效。'));

    var mpRow = el('div', 'kv');
    mpRow.appendChild(el('span', null, 'MiPlay 服务'));
    var mpSw = mkSwitch('miplayOn', CFG['cast.miplay'] === true);
    mpRow.appendChild(mpSw.wrap);
    mp.appendChild(mpRow);
    mpSw.input.onchange = function () {
      var on = this.checked;
      send('cast.miplay.open', { on: on }, function (ok, d, err) {
        if (!ok) {
          toast((d && d.msg) || errText(err, 'cast.miplay.open'));
          return;
        }
        saveCfg({ 'cast.miplay': on }, on ? 'MiPlay 已开启' : 'MiPlay 已关闭');
      });
    };

    /* 声道：三选一（小飞是 0 立体声 / 1 仅左 / 2 仅右） */
    var chRow = el('div', 'kv');
    chRow.appendChild(el('span', null, '声道'));
    var chBox = el('div', 'seg');
    var chBtns = [];
    var CH = [['仅左', 1], ['立体声', 0], ['仅右', 2]];
    for (var ci = 0; ci < CH.length; ci++) {
      (function (label, mode) {
        var b = el('button', 'segbtn' + (mode === 0 ? ' active' : ''), label);
        b.onclick = function () {
          send('cast.miplay.channel', { mode: mode }, function (ok, d, err) {
            if (!ok) { toast((d && d.msg) || errText(err, 'cast.miplay.channel')); return; }
            for (var k = 0; k < chBtns.length; k++) chBtns[k].className = 'segbtn';
            b.className = 'segbtn active';
            toast('已切换为' + label);
          });
        };
        chBtns.push(b);
        chBox.appendChild(b);
      })(CH[ci][0], CH[ci][1]);
    }
    chRow.appendChild(chBox);
    mp.appendChild(chRow);

    /* 同步补偿：小飞限定 -500 ~ 500 的整数毫秒 */
    /* 输入框和按钮不能放同一个 .row2：row2 里 .btn 会 flex:1，
     * 把输入框挤成窄条（在「语速/音调」上已经踩过一次）。
     * 这里输入框单独一行，按钮独占一行。 */
    var syIn = mkInput('number', 'mp-sync', '0');
    syIn.min = '-500'; syIn.max = '500';
    mp.appendChild(labelWithInput('同步补偿（毫秒）', syIn));
    var syBtn = el('button', 'btn', '应用同步补偿');
    mp.appendChild(syBtn);
    mp.appendChild(el('div', 'hint',
      '正值晚播、负值早播。多台音箱左右声像不齐时微调这一项，以听感为准。'));
    syBtn.onclick = function () {
      var ms = parseInt(syIn.value, 10);
      if (isNaN(ms) || ms < -500 || ms > 500) {
        toast('请输入 -500 到 500 的整数毫秒值');
        return;
      }
      syBtn.disabled = true;
      send('cast.miplay.sync', { ms: ms }, function (ok, d, err) {
        syBtn.disabled = false;
        if (!ok) { toast((d && d.msg) || errText(err, 'cast.miplay.sync')); return; }
        toast('已设置 ' + ms + 'ms');
      });
    };

    /* 局域网发现：能拿到目标音箱 IP 才能做远程声道/组队 */
    var lanRow = el('div', 'row2');
    var lanBtn = el('button', 'btn ghost', '发现局域网音箱');
    lanRow.appendChild(lanBtn);
    mp.appendChild(lanRow);
    var lanOut = el('div', 'hint', '');
    mp.appendChild(lanOut);
    lanBtn.onclick = function () {
      lanBtn.disabled = true;
      send('cast.miplay.lanDevices', {}, function (ok, d, err) {
        lanBtn.disabled = false;
        if (!ok) {
          lanOut.textContent = '当前播放器未暴露局域网发现接口（' + errText(err, 'cast.miplay.lanDevices') + '）';
          lanOut.className = 'hint eff warn';
          return;
        }
        lanOut.textContent = '发现结果：' + (d && d.devices ? d.devices : '（空）');
        lanOut.className = 'hint eff';
      });
    };

    box.appendChild(mp);
  }

  function pageAlarm(box) {
    box.appendChild(mkGuide(
      '<b>闹钟与定时播歌：</b>常驻在音箱语音进程守护线程，即使关闭语音网关也会按时触发；支持填写点播歌名作为闹钟铃声。'
    ));

    var c1 = el('div', 'card');
    c1.appendChild(el('div', 'hd', '新建闹钟'));
    var hrs = [], mins = [], i;
    for (i = 0; i < 24; i++) hrs.push({ v: String(i), t: (i < 10 ? '0' : '') + i + ' 时' });
    for (i = 0; i < 60; i++) mins.push({ v: String(i), t: (i < 10 ? '0' : '') + i + ' 分' });
    var hSel = mkSelect('al-hour', hrs); hSel.value = '7';
    var mSel = mkSelect('al-min', mins); mSel.value = '30';
    var tmRow = el('div', 'row2');
    tmRow.appendChild(hSel);
    tmRow.appendChild(mSel);
    c1.appendChild(tmRow);

    var repSel = mkSelect('al-repeat', [
      { v: 'daily', t: '每天重复' },
      { v: 'weekdays', t: '工作日（周一至周五）' },
      { v: 'weekends', t: '周末（周六、周日）' },
      { v: 'once', t: '仅一次（响后自动停用）' }
    ]);
    c1.appendChild(labelWithInput('重复周期', repSel));
    var lblIn = mkInput('text', 'al-label', '例如：起床 / 吃药');
    c1.appendChild(labelWithInput('闹钟标签', lblIn));
    var songIn = mkInput('text', 'al-query', '留空=语音提醒；填歌名=定时播歌');
    c1.appendChild(labelWithInput('定时点播歌曲（可选）', songIn));

    var actRow = el('div', 'row2');
    var bAdd = el('button', 'btn', '添加闹钟');
    var bDis = el('button', 'btn ghost', '关闭当前响铃');
    actRow.appendChild(bAdd);
    actRow.appendChild(bDis);
    c1.appendChild(actRow);
    box.appendChild(c1);

    var c2 = el('div', 'card');
    c2.appendChild(el('div', 'hd', '闹钟列表'));
    box.appendChild(c2);

    function renderAlarms(alarms) {
      while (c2.childNodes.length > 1) c2.removeChild(c2.lastChild);
      if (!alarms || !alarms.length) {
        c2.appendChild(el('div', 'empty', '还没有设置闹钟'));
        return;
      }
      for (var ai = 0; ai < alarms.length; ai++) {
        (function (al) {
          var row = el('div', 'li');
          var hh = al.hour < 10 ? ('0' + al.hour) : String(al.hour);
          var mm = al.minute < 10 ? ('0' + al.minute) : String(al.minute);
          var repTxt = al.repeat === 'weekdays' ? '工作日'
            : al.repeat === 'weekends' ? '周末'
            : al.repeat === 'once' ? '仅一次' : '每天';
          var txt = hh + ':' + mm + ' · ' + (al.label || '闹钟') + '（' + repTxt + '）';
          if (al.query) txt += ' ♪' + al.query;
          row.appendChild(el('span', 'n', txt));

          var ops = el('div', 'row2');
          ops.style.flex = 'none';
          var tgl = el('button', 'btn sm' + (al.enabled ? '' : ' ghost'), al.enabled ? '已开' : '已关');
          tgl.onclick = function () {
            send('alarm.toggle', { id: al.id, enabled: !al.enabled }, function (ok, d) {
              if (ok && d) renderAlarms(d.alarms);
            });
          };
          var del = el('button', 'btn ghost sm', '删');
          del.onclick = function () {
            send('alarm.delete', { id: al.id }, function (ok, d) {
              if (ok && d) renderAlarms(d.alarms);
            });
          };
          ops.appendChild(tgl);
          ops.appendChild(del);
          row.appendChild(ops);
          c2.appendChild(row);
        })(alarms[ai]);
      }
    }

    function loadAlarms() {
      send('alarm.list', {}, function (ok, d) {
        renderAlarms(ok && d ? d.alarms : []);
      });
    }
    loadAlarms();

    bAdd.onclick = function () {
      bAdd.disabled = true;
      send('alarm.add', {
        hour: parseInt(hSel.value, 10),
        minute: parseInt(mSel.value, 10),
        repeat: repSel.value,
        label: (lblIn.value || '').trim() || '闹钟',
        query: (songIn.value || '').trim()
      }, function (ok, d, err) {
        bAdd.disabled = false;
        if (!ok) { toast('添加失败：' + errText(err, 'alarm.add')); return; }
        toast('闹钟已保存');
        renderAlarms((d && d.alarms) || []);
      });
    };

    bDis.onclick = function () {
      send('alarm.dismiss', {}, function (ok) {
        toast(ok ? '已关闭响铃' : '操作失败');
      });
    };

    /* ===== 语音报时（对齐小飞 Voice_time_reporting，持久化到 config.json）===== */
    var cTr = el('div', 'card');
    cTr.id = 'timeReportCard';
    cTr.appendChild(el('div', 'hd', '语音报时'));
    cTr.appendChild(el('div', 'hint', '开启后将在生效时段内按整点/半点自动播报北京时间（休眠时自动静音）。'));

    function addTrSwitch(id, label, defChecked) {
      var r = el('div', 'kv');
      r.appendChild(el('span', null, label));
      var sw = el('label', 'sw');
      var cb = document.createElement('input');
      cb.type = 'checkbox';
      cb.id = id;
      cb.checked = !!defChecked;
      sw.appendChild(cb);
      sw.appendChild(el('i'));
      r.appendChild(sw);
      cTr.appendChild(r);
      return cb;
    }

    var trEn = addTrSwitch('trEnable', '启用语音报时', false);
    var trHr = addTrSwitch('trHour', '整点报时', true);
    var trHalf = addTrSwitch('trHalfHour', '半点报时', false);
    var tr12h = addTrSwitch('trTime12h', '12 小时制（上午 / 下午）', false);

    var trStart = document.createElement('input');
    trStart.type = 'time'; trStart.id = 'trStart'; trStart.value = '08:00';
    var trEnd = document.createElement('input');
    trEnd.type = 'time'; trEnd.id = 'trEnd'; trEnd.value = '22:00';
    var trTimeRow = el('div', 'field2');
    trTimeRow.style.marginTop = '12px';
    var fSt = el('div', 'field'); fSt.appendChild(el('label', null, '生效开始时间')); fSt.appendChild(trStart);
    var fEn = el('div', 'field'); fEn.appendChild(el('label', null, '生效结束时间')); fEn.appendChild(trEnd);
    trTimeRow.appendChild(fSt);
    trTimeRow.appendChild(fEn);
    cTr.appendChild(trTimeRow);

    function syncTrDisabled() {
      var off = !trEn.checked;
      trHr.disabled = off;
      trHalf.disabled = off;
      tr12h.disabled = off;
      trStart.disabled = off;
      trEnd.disabled = off;
    }
    trEn.onchange = syncTrDisabled;

    var trBtns = el('div', 'row');
    var bTrSave = el('button', 'btn', '保存报时设置');
    var bTrTest = el('button', 'btn ghost', '立即试听报时');
    trBtns.appendChild(bTrSave);
    trBtns.appendChild(bTrTest);
    cTr.appendChild(trBtns);
    box.appendChild(cTr);

    send('voice.timeReport.get', {}, function (ok, d) {
      if (ok && d) {
        trEn.checked = !!d.enabled;
        trHr.checked = d.hour !== false;
        trHalf.checked = !!d.halfHour;
        tr12h.checked = !!d.time12h;
        if (d.startTime) trStart.value = d.startTime;
        if (d.endTime) trEnd.value = d.endTime;
      }
      syncTrDisabled();
    });

    bTrSave.onclick = function () {
      bTrSave.disabled = true;
      send('voice.timeReport.set', {
        enabled: !!trEn.checked,
        hour: !!trHr.checked,
        halfHour: !!trHalf.checked,
        time12h: !!tr12h.checked,
        startTime: trStart.value || '08:00',
        endTime: trEnd.value || '22:00'
      }, function (ok, d, err) {
        bTrSave.disabled = false;
        if (!ok) { toast('保存失败：' + errText(err, 'voice.timeReport.set')); return; }
        toast(trEn.checked ? '语音报时已保存并启用' : '已关闭语音报时');
      });
    };

    bTrTest.onclick = function () {
      bTrTest.disabled = true;
      send('voice.timeReport.test', { time12h: !!tr12h.checked }, function (ok, d, err) {
        bTrTest.disabled = false;
        if (!ok) { toast('播报失败：' + errText(err, 'voice.timeReport.test')); return; }
        toast('已播报：' + ((d && d.text) || '北京时间'));
      });
    };
  }

  function pageMaintain(box) {
    var c1 = el('div', 'card');
    c1.appendChild(el('div', 'hd', '设备名'));

    /* 输入框必须回显设备**真实**在用的名字。
     * 原来只绑 device.name（我们自己的配置），新机上是空串 →
     * 用户看到空白框，以为没设置过。改为进页时读原厂
     * getDeviceNick（SP unicar_user_settings/nickName）。 */
    var nameIn = mkInput('text', 'cfgDevName', '如：客厅的音箱');
    if (CFG['device.name']) nameIn.value = String(CFG['device.name']);
    c1.appendChild(labelWithInput('设备名称', nameIn));
    var nameEff = effectiveNote(c1, '正在读取设备当前名称…');

    function loadDevName() {
      send('device.name.get', {}, function (ok, d) {
        if (!ok || !d) {
          nameEff.textContent = '无法读取设备当前名称';
          nameEff.className = 'hint eff warn';
          return;
        }
        var cur = d.name || '';
        var defName = d.defaultName || 'Phicomm R1';
        nameIn.placeholder = defName;
        if (cur) {
          nameIn.value = cur;
          nameEff.textContent = '当前自定义设备名称：' + cur + '（原厂默认名：' + defName + '）';
          nameEff.className = 'hint eff';
        } else {
          nameEff.textContent = '未设置自定义名称（当前生效原厂默认名：' + defName + '）';
          nameEff.className = 'hint eff warn';
        }
      });
    }
    loadDevName();

    var setBtn = el('button', 'btn', '修改设备名');
    setBtn.onclick = function () {
      var name = (nameIn.value || '').trim();
      if (!name) { toast('请输入设备名'); return; }
      setBtn.disabled = true;
      send('device.name', { name: name }, function (ok, d, err) {
        setBtn.disabled = false;
        if (!ok) {
          toast('修改失败：' + ((d && d.note) || errText(err, 'device.name')));
          return;
        }
        toast('设备名已修改');
        loadDevName();
      });
    };
    c1.appendChild(setBtn);
    box.appendChild(c1);

    var cInfo = el('div', 'card');
    cInfo.appendChild(el('div', 'hd', '设备信息'));
    var infoRows = el('div', 'hint', '正在读取设备信息…');
    cInfo.appendChild(infoRows);
    box.appendChild(cInfo);
    send('device.info', {}, function (ok, d) {
      if (!ok || !d) { infoRows.textContent = '设备信息读取失败'; return; }
      infoRows.textContent = '';
      var fields = [
        ['设备型号', d.model || 'R1'],
        ['Android 版本', d.android || '-'],
        ['IP 地址', d.ip || '-'],
        ['Hub 版本', d.hub_ver ? ('v' + d.hub_ver) : '-'],
        ['运行时长', d.uptime_s != null ? (Math.floor(d.uptime_s / 60) + ' 分钟') : '-']
      ];
      for (var fi = 0; fi < fields.length; fi++) {
        var rkv = el('div', 'kv');
        rkv.appendChild(el('span', null, fields[fi][0]));
        rkv.appendChild(el('span', 'm', String(fields[fi][1])));
        cInfo.appendChild(rkv);
      }
    });

    var c2b = el('div', 'card');
    c2b.id = 'clockCard';
    c2b.appendChild(el('div', 'hd', '校准音箱时间'));
    var clkNote = effectiveNote(c2b, '正在读取音箱当前时间…');
    function loadClock() {
      send('device.time.get', {}, function (ok, d) {
        if (!ok || !d) {
          clkNote.textContent = '无法读取音箱系统时间';
          clkNote.className = 'hint eff warn';
          return;
        }
        clkNote.textContent = '当前时间：' + (d.formatted || '-') + ' · 时区：' + (d.tz || '-')
          + (d.ntpServer ? (' · NTP：' + d.ntpServer) : '');
        clkNote.className = 'hint eff';
      });
    }
    loadClock();

    var clkBtns = el('div', 'row');
    var bSyncNtp = el('button', 'btn', '联网 NTP 校时');
    var bSyncClient = el('button', 'btn ghost', '用当前设备时间直校');
    clkBtns.appendChild(bSyncNtp);
    clkBtns.appendChild(bSyncClient);
    c2b.appendChild(clkBtns);
    c2b.appendChild(el('div', 'hint', '写入 ntp1.aliyun.com 并将音箱时钟与 NTP 或本机对齐（确保闹钟/语音报时准点）。'));

    function runTimeSync(mode) {
      bSyncNtp.disabled = true; bSyncClient.disabled = true;
      send('device.time.sync', { ms: Date.now(), mode: mode, ntpServer: 'ntp1.aliyun.com' }, function (ok, d, err) {
        bSyncNtp.disabled = false; bSyncClient.disabled = false;
        if (!ok) {
          toast('校时失败：' + errText(err, 'device.time.sync'));
          return;
        }
        toast('时间已校准：' + ((d && d.formatted) || '成功'));
        loadClock();
      });
    }
    bSyncNtp.onclick = function () { runTimeSync('auto'); };
    bSyncClient.onclick = function () { runTimeSync('client'); };
    box.appendChild(c2b);

    var cRestart = el('div', 'card');
    cRestart.id = 'restartCard';
    cRestart.appendChild(el('div', 'hd', '开机设置、定时重启与维护'));

    cfgSwitch(cRestart, '屏蔽开机音效（静音启动）', 'device.muteBootSound');
    cRestart.appendChild(el('div', 'hint', '开启后音箱开机/重启初始化完成时不再播放“叮咚”开机提示音（已持久化到本机，下次启动生效）。'));

    var arRow = el('div', 'kv');
    arRow.appendChild(el('span', null, '启用每日定时重启'));
    var arSw = el('label', 'sw');
    var arCb = document.createElement('input');
    arCb.type = 'checkbox'; arCb.id = 'arEnable';
    arSw.appendChild(arCb); arSw.appendChild(el('i'));
    arRow.appendChild(arSw);
    cRestart.appendChild(arRow);

    var arTimeIn = document.createElement('input');
    arTimeIn.type = 'time'; arTimeIn.id = 'arTime'; arTimeIn.value = '03:00';
    var arTimeField = labelWithInput('每日重启时间（建议凌晨）', arTimeIn);
    cRestart.appendChild(arTimeField);
    arCb.onchange = function () { arTimeIn.disabled = !arCb.checked; };

    var bArSave = el('button', 'btn', '保存定时重启');
    cRestart.appendChild(bArSave);
    send('device.autoRestart.get', {}, function (ok, d) {
      if (ok && d) {
        arCb.checked = !!d.enabled;
        if (d.time) arTimeIn.value = d.time;
      }
      arTimeIn.disabled = !arCb.checked;
    });
    bArSave.onclick = function () {
      bArSave.disabled = true;
      send('device.autoRestart.set', {
        enabled: !!arCb.checked,
        time: arTimeIn.value || '03:00'
      }, function (ok, d, err) {
        bArSave.disabled = false;
        if (!ok) { toast('保存失败：' + errText(err, 'device.autoRestart.set')); return; }
        toast(arCb.checked ? ('已设置每天 ' + (arTimeIn.value || '03:00') + ' 自动重启') : '已关闭定时重启');
      });
    };

    cRestart.appendChild(el('div', 'subhd', '手动重启（需二次确认）'));
    var rList = el('div', 'actList');
    var bRbDev = el('button', 'btn danger', '重启设备');
    var bRbEcho = el('button', 'btn ghost', '重启服务');
    var bRbAdb = el('button', 'btn ghost', '重启 ADB');
    rList.appendChild(mkActionRow('⏻', '重启音箱', '整台设备重新启动，期间将离线约 30 秒', bRbDev));
    rList.appendChild(mkActionRow('⟳', '重启 Echo 服务', '仅重启播放与控制台服务进程，几秒内恢复', bRbEcho));
    rList.appendChild(mkActionRow('⌘', '重启 adbd', '调试连接异常时重新拉起设备端 ADB 守护进程', bRbAdb));
    cRestart.appendChild(rList);

    bRbDev.onclick = function () {
      if (!confirm('确认重启整台音箱设备？期间会离线约 30 秒。')) return;
      send('device.reboot.echo', { confirm: 'yes' }, function (ok, d, err) {
        toast(ok ? '设备即将重启，请稍候重连' : ('重启失败：' + errText(err, 'device.reboot.echo')));
      });
    };
    bRbEcho.onclick = function () {
      if (!confirm('确认重启 Echo/播放服务进程？')) return;
      send('device.reboot.player', { confirm: 'yes' }, function (ok, d, err) {
        toast(ok ? 'Echo 服务正在重启…' : ('重启失败：' + errText(err, 'device.reboot.player')));
      });
    };
    bRbAdb.onclick = function () {
      if (!confirm('确认重启音箱的 ADB 调试进程？')) return;
      send('device.reboot.adbd', { confirm: 'yes' }, function (ok, d, err) {
        toast(ok ? 'adbd 已重启' : ('重启未生效：' + errText(err, 'device.reboot.adbd')));
      });
    };
    box.appendChild(cRestart);

    /* ===== 简易 Web ADB 命令行窗口（走 device.shell）===== */
    var cAdb = el('div', 'card');
    cAdb.id = 'adbCard';
    var adbHd = el('div', 'hd', 'ADB 控制台（Web Shell）');
    var bAdbClr = el('button', 'btn ghost mini', '清空');
    bAdbClr.id = 'btnAdbClear';
    bAdbClr.style.marginLeft = 'auto';
    adbHd.appendChild(bAdbClr);
    cAdb.appendChild(adbHd);
    cAdb.appendChild(el('div', 'hint', '在设备上直接执行 Shell 命令（system 权限）。危险命令（如 rm/reboot）请谨慎输入。'));

    var adbChips = el('div', 'adbChips');
    var quickCmds = [
      { label: '包列表', cmd: 'pm list packages' },
      { label: '内存', cmd: "grep -E 'MemTotal|MemFree|Buffers|Cached|SwapTotal' /proc/meminfo" },
      { label: 'IP 地址', cmd: 'ip addr show wlan0' },
      { label: '系统版本', cmd: 'getprop ro.build.version.release' },
      { label: '存储', cmd: 'df' },
      { label: '进程', cmd: 'ps | grep phicomm' }
    ];
    var adbTerm = document.createElement('pre');
    adbTerm.className = 'adbTerm';
    adbTerm.id = 'adbOut';
    adbTerm.textContent = '暂无输出，输入命令或点击上方快捷指令开始。';

    var adbBar = el('div', 'adbBar');
    var adbIn = mkInput('text', 'adbIn', '输入 Shell 命令，回车执行…');
    var bAdbRun = el('button', 'btn', '执行');
    bAdbRun.id = 'btnAdbRun';

    function runShellCmd(cmdText) {
      var cmd = String(cmdText || '').trim();
      if (!cmd) { toast('请输入 Shell 命令'); return; }
      adbIn.value = cmd;
      bAdbRun.disabled = true;
      var prefix = '$ ' + cmd + '\n';
      if (adbTerm.textContent.indexOf('暂无输出') >= 0) adbTerm.textContent = prefix + '执行中…\n';
      else adbTerm.textContent += '\n' + prefix + '执行中…\n';
      send('device.shell', { cmd: cmd, timeout: 8000 }, function (ok, d, err) {
        bAdbRun.disabled = false;
        var out = ok && d ? (d.out || '(无输出)') : ('执行失败：' + errText(err, 'device.shell'));
        var cur = adbTerm.textContent.replace(/执行中…\n$/, '');
        adbTerm.textContent = cur + out + '\n';
        adbTerm.scrollTop = adbTerm.scrollHeight;
      });
    }

    for (var qi = 0; qi < quickCmds.length; qi++) {
      (function (qc) {
        var cb = el('button', 'adbChip', qc.label);
        cb.type = 'button';
        cb.onclick = function () { runShellCmd(qc.cmd); };
        adbChips.appendChild(cb);
      })(quickCmds[qi]);
    }
    cAdb.appendChild(adbChips);
    cAdb.appendChild(adbTerm);
    adbBar.appendChild(adbIn);
    adbBar.appendChild(bAdbRun);
    cAdb.appendChild(adbBar);
    bAdbRun.onclick = function () { runShellCmd(adbIn.value); };
    adbIn.onkeydown = function (e) {
      if ((e && e.keyCode === 13) || (e && e.key === 'Enter')) {
        if (e.preventDefault) e.preventDefault();
        runShellCmd(adbIn.value);
      }
    };
    bAdbClr.onclick = function () { adbTerm.textContent = '暂无输出，输入命令或点击上方快捷指令开始。'; };
    box.appendChild(cAdb);

    var c3 = el('div', 'card');
    c3.appendChild(el('div', 'hd', '日志（最近 100 行）'));
    var pre = document.createElement('pre');
    pre.style.cssText = 'font-size:11px;line-height:1.5;color:#767D87;'
      + 'max-height:260px;overflow:auto;white-space:pre-wrap;margin:0';
    pre.textContent = '加载中…';
    c3.appendChild(pre);
    box.appendChild(c3);
    send('log.tail', { n: 100 }, function (ok, d) {
      pre.textContent = (ok && d && d.text) ? d.text : '（无日志）';
    });
  }

  // ==================== 初始化 ====================

  function refreshAll() {
    refreshPlay();
    refreshVolume();
    refreshSound();
    refreshBt();
    loadConfig();
    refreshSleepBadge();
  }

  function boot() {
    if (isEmbed && document.body) {
      document.body.className = (document.body.className ? document.body.className + ' ' : '') + 'embedApp';
    }
    applyTheme(getStoredTheme());
    buildThemeCard();
    if ($('btnThemeToggle')) {
      $('btnThemeToggle').onclick = function () {
        var next = themeMode === 'dark' ? 'light' : (themeMode === 'light' ? 'auto' : 'dark');
        applyTheme(next);
        toast(next === 'light' ? '已切至浅色模式' : (next === 'auto' ? '已切至跟随系统' : '已切至暗色模式'));
      };
    }
    bindTabs();
    bindPlayer();
    bindMoreSheet();
    bindBars();
    bindScreen();
    bindSound();
    bindBt();
    buildEqRows();
    buildMenu();

    $('btnBackTop').onclick = closeSub;

    switchTab('music');
    connect();

    // 同步歌名歌词收藏高亮与睡眠倒计时，每 2.5 秒兜底拉一次进度
    var pollTick = 0;
    setInterval(function () {
      pollTick++;
      if (ws && ws.readyState === 1 && curTab === 'music') {
        syncPlayerExtras();
        if (pollTick % 2 === 0 || lrcMode) refreshPlay();
        if (pollTick % 4 === 0) refreshSleepBadge();
      }
    }, 1000);
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot);
  } else {
    boot();
  }
})();
