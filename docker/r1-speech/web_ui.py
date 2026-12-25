"""Web 控制台（单页，内嵌于 r1-speech）。"""

INDEX_HTML = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>R1 语音服务控制台</title>
<style>
:root{--bg:#f5f7fa;--card:#fff;--ink:#1b2430;--sub:#5d6978;--line:#e3e8ef;--accent:#0b63f6;--green:#0a9f6e;--orange:#d97900;--red:#d43d33;--mono:"Cascadia Code",Consolas,monospace}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--ink);font:14px/1.6 "Segoe UI","Microsoft YaHei",system-ui,sans-serif;padding:20px 14px 60px}
.wrap{max-width:1080px;margin:0 auto}
h1{font-size:20px;margin:0 0 4px}
h2{font-size:15px;margin:0 0 10px}
.sub{color:var(--sub);font-size:12.5px}
.card{background:var(--card);border:1px solid var(--line);border-radius:12px;padding:14px 16px;margin:10px 0;box-shadow:0 1px 3px rgba(16,24,40,.04)}
.grid{display:grid;grid-template-columns:1fr 1fr;gap:12px}
@media(max-width:820px){.grid{grid-template-columns:1fr}}
.row{display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin:8px 0}
label.l{width:84px;font-size:12.5px;color:var(--sub)}
select,input[type=text]{padding:6px 9px;border:1px solid var(--line);border-radius:8px;font:13px/1.4 inherit;background:#fff;color:var(--ink)}
textarea{width:100%;padding:8px 10px;border:1px solid var(--line);border-radius:8px;font:13px/1.6 inherit;resize:vertical;min-height:74px}
button{padding:7px 14px;border:none;border-radius:8px;background:var(--accent);color:#fff;font:13px inherit;cursor:pointer}
button:hover{background:#0a56d6}
button.ghost{background:#eef2f7;color:var(--ink)}
button.ghost:hover{background:#e3e9f1}
button.danger{background:#fdecea;color:#b3271e}
button.danger:hover{background:#f9d7d3}
.chips{display:flex;gap:6px;flex-wrap:wrap}
.chip{font-size:12px;border-radius:99px;padding:2px 10px;border:1px solid var(--line);background:#f7f9fc;cursor:pointer}
.chip.on{background:#e6f7ee;color:#0a7d52;border-color:#bfe8d3}
.chip.off{background:#f3f4f6;color:#8a94a3}
input[type=file]{font-size:12px;max-width:100%}
.msg{font-size:12px;color:var(--sub);margin-left:8px}
.msg.ok{color:var(--green)}.msg.err{color:var(--red)}
table{width:100%;border-collapse:collapse;font-size:12.5px}
th,td{text-align:left;padding:5px 6px;border-bottom:1px solid var(--line)}
th{color:#44505e;font-size:12px}
.mono{font-family:var(--mono);font-size:12px}
audio{height:34px;width:100%;margin-top:6px}
.note{font-size:12px;color:var(--sub);background:#fbfcfd;border:1px dashed var(--line);border-radius:8px;padding:7px 10px;margin-top:8px}
.bar{height:8px;border-radius:6px;background:#e9edf3;overflow:hidden;flex:1;min-width:120px}
.bar>i{display:block;height:100%;background:var(--accent)}
.result{margin-top:8px;padding:9px 12px;border-radius:8px;background:#f7f9fc;border:1px solid var(--line);font-size:14px;line-height:1.7;white-space:pre-wrap;min-height:22px;word-break:break-word}
.result:empty{display:none}
button.rec{background:#d43d33}
button.rec:hover{background:#b62f26}
</style>
</head>
<body>
<div class="wrap">
<h1>R1 语音服务控制台</h1>
<div class="sub">r1-speech v0.4.0 · http://192.168.1.11:8099 · 修改后即时生效（持久化到 /data/config.json）</div>

<div class="card">
  <div class="row" style="margin-top:0">
    <b>内存</b>
    <span class="mono" id="memtxt">--</span>
    <div class="bar"><i id="membar" style="width:0%"></i></div>
    <span class="msg" id="statusmsg"></span>
  </div>
  <div class="chips" id="chips"></div>
</div>

<div class="grid">
  <div class="card">
    <h2>TTS 主 / 备用</h2>
    <div class="row"><label class="l">主引擎</label>
      <select id="tts_primary" onchange="syncVoiceRows()">
        <option value="melo">melo（MeloTTS 44.1k · 单音色女声）</option>
        <option value="suxin">suxin（Suxin-Light 22.05k 流式 · 单音色女声）</option>
        <option value="moss">moss（MOSS 多音色/克隆）</option>
      </select></div>
    <div class="row"><label class="l">备用引擎</label>
      <select id="tts_fallback" onchange="syncVoiceRows()">
        <option value="">（无备用，失败交由网关回退在线）</option>
        <option value="suxin">suxin（Suxin-Light 22.05k 流式 · 单音色女声）</option>
        <option value="melo">melo（MeloTTS 44.1k · 单音色女声）</option>
        <option value="moss">moss（MOSS 多音色/克隆）</option>
      </select></div>
    <div class="row" id="mossVoiceRow" style="display:none">
      <label class="l">MOSS 音色</label>
      <select id="moss_voice"></select>
      <span class="sub">内置 18 个 + 已上传克隆音色；/tts 时自动使用</span>
    </div>
    <div class="row" id="edgeVoiceRow" style="display:none">
      <label class="l">Edge 音色</label>
      <select id="edge_voice"></select>
      <span class="sub">仅 edge 引擎生效（云端兜底）</span>
    </div>
    <div class="row" id="mossKeepRow" style="display:none">
      <label class="l">MOSS 常驻</label>
      <label style="font-size:12.5px;display:flex;align-items:center;gap:6px;cursor:pointer">
        <input type="checkbox" id="moss_keep" checked> 常驻内存，避免每次重载 5–7s
      </label>
      <span class="sub">RSS 超 6.5G 或空闲 30 分钟自动释放</span>
    </div>
    <div class="row"><button onclick="saveTTS()">保存 TTS 设置</button><span class="msg" id="ttsms"></span></div>
    <div class="note">/tts 的 auto 顺序：主 → 备用（纯本地离线模型，不可用时由 r1-gateway 统一回退在线 API）。多音色引擎（moss）使用上面选定的默认音色；请求里显式传 voice 可临时覆盖；auto + 克隆音色会优先路由到 MOSS。单音色引擎（melo / suxin）无需也无法选音色。</div>
  </div>

  <div class="card">
    <h2>ASR 主 / 高质量</h2>
    <div class="row"><label class="l">主引擎</label>
      <select id="asr_primary">
        <option value="paraformer">paraformer（Paraformer small int8，快）</option>
        <option value="qwen3">qwen3（Qwen3-ASR 0.6B int8，带标点）</option>
      </select></div>
    <div class="row"><label class="l">高质量档</label>
      <select id="asr_quality">
        <option value="qwen3">qwen3（Qwen3-ASR 0.6B int8）</option>
        <option value="paraformer">paraformer（Paraformer small int8）</option>
      </select></div>
    <div class="row"><button onclick="saveASR()">保存 ASR 设置</button><span class="msg" id="asrmsg"></span></div>
    <div class="note">/asr 的 engine=auto 用「主引擎」；engine=quality 用「高质量档」；也可显式传 paraformer / qwen3。</div>
  </div>
</div>

<div class="card">
  <h2>合成试听</h2>
  <div class="sub" style="margin-bottom:6px">快速选一段测试文本（点击填入）：短句 / 长段落 / 中英混杂 / 数字单位 / 多音字 / 疑问感叹 / 纯英文 / 超长文本</div>
  <div class="chips" id="presets" style="margin-bottom:8px"></div>
  <textarea id="text"></textarea>
  <div class="row" style="margin-top:8px">
    <label class="l">引擎（手动选）</label>
    <select id="try_engine" onchange="onEngineChange()">
      <option value="auto">auto（按配置：主 → 备）</option>
      <option value="melo">melo（MeloTTS · 单音色女声）</option>
      <option value="suxin">suxin（Suxin-Light · 单音色女声）</option>
      <option value="moss">moss（MOSS · 多音色/克隆）</option>
    </select>
    <label class="l" id="voiceLabel" style="display:none;width:auto">MOSS 音色</label>
    <select id="try_voice" style="display:none"></select>
    <label class="l" id="edgeVoiceLabel" style="display:none;width:auto">Edge 音色</label>
    <select id="try_edge_voice" style="display:none"></select>
  </div>
  <div class="row">
    <button onclick="doTTS()">合成（整段）</button>
    <button class="ghost" onclick="doTTSStream()">流式合成 ▶（边合成边播）</button>
    <span class="msg" id="ttsres"></span>
  </div>
  <audio id="player" controls style="display:none"></audio>
  <div class="note">整段合成返回 MP3（audio/mpeg，对齐 R1 网关），单次等整段算完再播。流式合成走 <span class="mono">POST /tts/stream</span>（suxin 原生流式；melo 分句流式；moss/edge 整段一块），页面统计 <b>首包 ms</b> 与总耗时；流式播放期间再次点击会停止重播。</div>
</div>

<div class="card">
  <h2>ASR 识别测试</h2>
  <div class="sub">手动选择识别引擎，上传语音文件或直接录音，查看识别出的文字。</div>
  <div class="row" style="margin-top:8px">
    <label class="l">引擎</label>
    <select id="asr_try_engine">
      <option value="auto">auto（主引擎，当前 paraformer）</option>
      <option value="paraformer">paraformer（Paraformer small int8 · 快 · 无标点）</option>
      <option value="qwen3">qwen3（Qwen3-ASR 0.6B int8 · 带标点）</option>
      <option value="quality">quality（高质量档，当前 qwen3）</option>
    </select>
    <button id="recbtn" class="ghost" onclick="toggleRec()">🎤 录音</button>
    <span class="msg" id="recmsg"></span>
  </div>
  <div class="row">
    <label class="l">音频输入</label>
    <input type="file" id="asrfile" accept="audio/*,.wav,.mp3,.m4a,.ogg,.webm,.flac" onchange="onAsrFile()">
    <button onclick="doASR()">识别</button>
    <button class="ghost" onclick="useLastTTS()">用刚才合成的音频</button>
    <span class="msg" id="asrresmsg"></span>
  </div>
  <audio id="asrplayer" controls style="display:none"></audio>
  <div class="result" id="asrtext">（识别结果将显示在这里）</div>
  <div class="note">识别引擎：auto=主引擎 / quality=高质量档 / 也可直接指定 paraformer 或 qwen3。支持 wav/mp3/m4a/ogg/webm/flac（服务端 ffmpeg 统一转 16k 单声道）。<br>浏览器麦克风录音仅在 <b>HTTPS 或 localhost</b> 下可用；用 <span class="mono">http://192.168.1.11:8099</span> 访问时请改用「音频输入」上传录音文件（手机/电脑自带录音机录好后上传即可）。</div>
</div>

<div class="card">
  <h2>声音克隆（MOSS-TTS-Nano）</h2>
  <div class="sub">上传或<b>直接录音</b> 3–10 秒参考音频（wav/mp3/m4a/ogg/webm），即可在试听中用「克隆」音色合成。支持多个克隆音色。</div>
  <div class="row" style="margin-top:8px">
    <input type="text" id="clonename" placeholder="音色名（字母数字_-）" style="width:170px">
    <input type="file" id="clonefile" accept=".wav,.mp3,.m4a,.ogg,.webm,.flac" onchange="onCloneFile()">
    <button id="crecbtn" class="ghost" onclick="toggleCloneRec()">🎤 录音</button>
    <button onclick="uploadVoice()">上传/保存</button>
    <span class="msg" id="clonemsg"></span>
  </div>
  <div class="row" id="crecrow" style="display:none">
    <label class="l">录音预览</label>
    <audio id="crecplayer" controls style="flex:1;min-width:220px;height:34px"></audio>
    <button class="ghost" onclick="clearCloneRec()">清除录音</button>
    <span class="msg" id="crecmsg"></span>
  </div>
  <table>
    <thead><tr><th>克隆音色</th><th>时长</th><th>操作</th></tr></thead>
    <tbody id="clonelist"></tbody>
  </table>
  <div class="note">上传后可在「TTS 主 / 备用」的 <b>MOSS 音色</b> 中设为默认音色，或在试听里临时选择。克隆合成自动走 MOSS（engine=moss 或 auto + 克隆音色）。<br>🎤 录音需浏览器安全上下文（<b>HTTPS 或 localhost</b>）；用 <span class="mono">http://192.168.1.11:8099</span> 访问时浏览器会禁用麦克风，请改用文件选择上传录音（手机/电脑录音机录好后上传即可）。</div>
</div>

<div class="card">
  <h2>引擎状态</h2>
  <table>
    <thead><tr><th>引擎</th><th>类型</th><th>已加载</th><th>内存估算</th><th>错误</th></tr></thead>
    <tbody id="engtable"></tbody>
  </table>
</div>
</div>

<script>
const $=id=>document.getElementById(id);
let VOICES={builtin:[],clones:[],edge_voices:[],defaults:{}};
let CFG={};

async function jget(u){const r=await fetch(u);return await r.json();}
async function jpost(u,b){const r=await fetch(u,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(b)});return await r.json();}

function usesEngine(eng){ return CFG.tts_primary===eng || CFG.tts_fallback===eng; }
function voiceLabelOf(v){
  if(!v) return '默认';
  if(v.indexOf('clone:')===0) return '克隆 · '+v.slice(6);
  return '内置 · '+v;
}

async function refresh(){
  try{
    const h=await jget('/health');
    $('memtxt').textContent=h.used_g+' / '+h.budget_g+' G';
    $('membar').style.width=Math.min(100,100*h.used_g/Math.max(h.budget_g,0.1))+'%';
    const chips=$('chips'); chips.innerHTML='';
    for(const [k,v] of Object.entries(h.engines)){
      const d=document.createElement('span');
      d.className='chip '+(v.loaded?'on':'off');
      d.textContent=k+(v.loaded?' ●':' ○')+' '+(v.kind);
      d.title='已加载='+v.loaded+' 内存估算='+v.mem_est_g+'G'+(v.error?' 错误: '+v.error:'');
      if(v.error){d.textContent+=' ⚠'; d.style.borderColor='#f1b8b3';}
      d.onclick=async()=>{ if(v.loaded){ await fetch('/unload',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({engine:k})}); setTimeout(refresh,500);} };
      chips.appendChild(d);
    }
    let tb=$('engtable'); tb.innerHTML='';
    for(const [k,v] of Object.entries(h.engines)){
      const tr=document.createElement('tr');
      tr.innerHTML='<td><b>'+k+'</b></td><td>'+(v.kind==='asr'?'ASR':'TTS')+'</td><td>'+(v.loaded?'✅':'—')+'</td><td class="mono">'+v.mem_est_g+' G</td><td>'+((v.error||'')+'</td>');
      tb.appendChild(tr);
    }
  }catch(e){$('statusmsg').textContent='连接失败: '+e; $('statusmsg').className='msg err';}
}

async function loadCfg(){
  const h=await jget('/health'); const c=h.config||{};
  CFG=c;
  $('tts_primary').value=c.tts_primary||'melo';
  $('tts_fallback').value=c.tts_fallback||'';
  $('asr_primary').value=c.asr_primary||'paraformer';
  $('asr_quality').value=c.asr_quality||'qwen3';
  $('moss_keep').checked=(c.moss_keep||'1')==='1';
  $('try_engine').options[0].textContent='auto（按配置：'+(c.tts_primary||'melo')+' → '+(c.tts_fallback||'无')+'）';
  $('asr_try_engine').options[0].textContent='auto（主引擎，当前 '+(c.asr_primary||'paraformer')+'）';
  $('asr_try_engine').options[3].textContent='quality（高质量档，当前 '+(c.asr_quality||'qwen3')+'）';
  syncVoiceRows(); syncTryVoices();
  return c;
}
function setmsg(id,t,ok){const e=$(id); e.textContent=t; e.className='msg '+(ok?'ok':'err');}

// 配置区：仅当 moss / edge 被选为主或备用时，才显示其默认音色选择
function syncVoiceRows(){
  const moss = $('tts_primary').value==='moss' || $('tts_fallback').value==='moss';
  const edge = $('tts_primary').value==='edge' || $('tts_fallback').value==='edge';
  $('mossVoiceRow').style.display = moss?'flex':'none';
  $('mossKeepRow').style.display = moss?'flex':'none';
  $('edgeVoiceRow').style.display = edge?'flex':'none';
}

async function saveTTS(){
  const body={tts_primary:$('tts_primary').value, tts_fallback:$('tts_fallback').value, moss_keep:$('moss_keep').checked?'1':'0'};
  if($('moss_voice').value) body.moss_voice=$('moss_voice').value;
  if($('edge_voice').value) body.edge_voice=$('edge_voice').value;
  const r=await jpost('/api/config',body);
  if(r.ok){
    CFG=r.config; syncVoiceRows(); loadVoices();
    let extra='';
    if(usesEngine('moss')) extra+=' · MOSS 音色='+voiceLabelOf(r.config.moss_voice)+'（'+(r.config.moss_keep==='1'?'常驻':'用完即卸')+'）';
    if(usesEngine('edge')) extra+=' · Edge 音色='+r.config.edge_voice;
    setmsg('ttsms','已保存：'+r.config.tts_primary+' → '+(r.config.tts_fallback||'无')+extra,true);
  } else setmsg('ttsms',r.error||'保存失败',false);
}
async function saveASR(){
  const r=await jpost('/api/config',{asr_primary:$('asr_primary').value,asr_quality:$('asr_quality').value});
  if(r.ok){ CFG=r.config; setmsg('asrmsg','已保存：主 '+r.config.asr_primary+' / 高质量 '+r.config.asr_quality,true); }
  else setmsg('asrmsg',r.error||'保存失败',false);
}

// 试听区：moss 音色 / edge 音色选择器的显隐（auto 且配置用到该引擎时也显示）
function syncTryVoices(){
  const eng=$('try_engine').value;
  const moss = eng==='moss' || (eng==='auto' && usesEngine('moss'));
  const edge = eng==='edge' || (eng==='auto' && usesEngine('edge'));
  $('voiceLabel').style.display=moss?'inline':'none';
  $('try_voice').style.display=moss?'inline':'none';
  $('edgeVoiceLabel').style.display=edge?'inline':'none';
  $('try_edge_voice').style.display=edge?'inline':'none';
}
function onEngineChange(){ syncTryVoices(); }
function fillVoiceSelect(sel, includeDefault, defaultText){
  const prev=sel.value; sel.innerHTML='';
  if(includeDefault){ const o=document.createElement('option'); o.value=''; o.textContent=defaultText; sel.appendChild(o); }
  for(const b of VOICES.builtin){ const o=document.createElement('option'); o.value=b; o.textContent='内置 · '+b; sel.appendChild(o); }
  for(const c of VOICES.clones){ const o=document.createElement('option'); o.value='clone:'+c.name; o.textContent='克隆 · '+c.name; sel.appendChild(o); }
  if(prev && [...sel.options].some(o=>o.value===prev)) sel.value=prev;
}
function fillEdgeSelect(sel, includeDefault, defaultText){
  const prev=sel.value; sel.innerHTML='';
  if(includeDefault){ const o=document.createElement('option'); o.value=''; o.textContent=defaultText; sel.appendChild(o); }
  for(const v of (VOICES.edge_voices||[])){ const o=document.createElement('option'); o.value=v.id; o.textContent=v.label+'（'+v.id+'）'; sel.appendChild(o); }
  if(prev && [...sel.options].some(o=>o.value===prev)) sel.value=prev;
}
async function loadVoices(){
  VOICES=await jget('/api/voices');
  const mv=CFG.moss_voice||'';
  fillVoiceSelect($('moss_voice'), false, '');
  if(mv && [...$('moss_voice').options].some(o=>o.value===mv)) $('moss_voice').value=mv;
  fillVoiceSelect($('try_voice'), true, '默认（配置：'+voiceLabelOf(mv)+'）');
  const ev=CFG.edge_voice||'';
  fillEdgeSelect($('edge_voice'), false, '');
  if(ev && ![...$('edge_voice').options].some(o=>o.value===ev)){
    const o=document.createElement('option'); o.value=ev; o.textContent=ev; $('edge_voice').appendChild(o);
  }
  if(ev) $('edge_voice').value=ev;
  fillEdgeSelect($('try_edge_voice'), true, '默认（配置：'+(ev||'—')+'）');
  const tb=$('clonelist'); tb.innerHTML='';
  for(const c of VOICES.clones){
    const tr=document.createElement('tr');
    tr.innerHTML='<td><b>'+c.name+'</b></td><td>'+ (c.duration?c.duration+' s':'--') +'</td><td>'+
      '<button class="ghost" onclick="playVoice(\''+c.name+'\')">试听</button> '+
      '<button class="danger" onclick="delVoice(\''+c.name+'\')">删除</button></td>';
    tb.appendChild(tr);
  }
  syncTryVoices();
}
function playVoice(n){ const a=$('player'); a.style.display='block'; a.src='/api/voices/'+n+'.wav?'+Date.now(); a.play(); }

// ---------- 克隆区：直接录音（MediaRecorder，需 HTTPS/localhost） ----------
let CLONE_BLOB=null, CREC=null, CREC_CHUNKS=[], CREC_TIMER=null, CREC_START=0;

function onCloneFile(){
  const f=$('clonefile').files[0]; if(!f) return;
  CLONE_BLOB=null;
  $('crecrow').style.display='none';
  setmsg('clonemsg','已选择文件：'+f.name+'（'+(f.size/1024).toFixed(1)+' KB）',true);
}
function clearCloneRec(){
  CLONE_BLOB=null; $('crecrow').style.display='none';
  if(CREC && CREC.state!=='inactive'){ try{CREC.stop();}catch(e){} }
  setmsg('clonemsg','已清除录音',true);
}
async function toggleCloneRec(){
  if(CREC && CREC.state!=='inactive'){ try{CREC.stop();}catch(e){} return; }
  if(!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia || !window.MediaRecorder){
    setmsg('clonemsg','当前页面不能录音（需 HTTPS 或 localhost）：请改用文件上传',false); return;
  }
  try{
    const stream=await navigator.mediaDevices.getUserMedia({audio:true});
    CREC_CHUNKS=[];
    CREC=new MediaRecorder(stream);
    CREC.ondataavailable=e=>{ if(e.data && e.data.size) CREC_CHUNKS.push(e.data); };
    CREC.onstop=()=>{
      try{ stream.getTracks().forEach(t=>t.stop()); }catch(e){}
      clearInterval(CREC_TIMER);
      const blob=new Blob(CREC_CHUNKS,{type:CREC.mimeType||'audio/webm'});
      CLONE_BLOB=blob; $('clonefile').value='';
      $('crecrow').style.display='flex';
      $('crecplayer').src=URL.createObjectURL(blob);
      $('crecbtn').textContent='🎤 录音'; $('crecbtn').className='ghost';
      const dur=((Date.now()-CREC_START)/1000).toFixed(1);
      setmsg('clonemsg','已录音约 '+dur+' s（'+(blob.size/1024).toFixed(1)+' KB），建议 3–10 s；填写名称后点「上传/保存」',true);
    };
    CREC.start(); CREC_START=Date.now();
    $('crecbtn').textContent='⏹ 停止录音'; $('crecbtn').className='rec';
    $('crecrow').style.display='flex';
    setmsg('clonemsg','录音中… 0.0s（建议 3–10 秒）',true);
    CREC_TIMER=setInterval(()=>{ setmsg('clonemsg','录音中… '+((Date.now()-CREC_START)/1000).toFixed(1)+'s（建议 3–10 秒）',true); },200);
  }catch(e){ setmsg('clonemsg','无法打开麦克风：'+e,false); }
}

async function uploadVoice(){
  const name=$('clonename').value.trim(); const f=$('clonefile').files[0] || CLONE_BLOB;
  if(!name||!f){ setmsg('clonemsg','请填写名称，并选择文件或录音',false); return; }
  const fd=new FormData(); fd.append('name',name); fd.append('file',f,(f.name||'record.webm'));
  try{
    const r=await fetch('/api/voices',{method:'POST',body:fd}); const j=await r.json();
    if(j.ok){
      setmsg('clonemsg','已上传：'+name+'（'+j.duration+'s）',true);
      $('clonename').value=''; $('clonefile').value=''; CLONE_BLOB=null; $('crecrow').style.display='none';
      await loadVoices();
    }
    else setmsg('clonemsg',j.error||'上传失败',false);
  }catch(e){ setmsg('clonemsg','上传失败: '+e,false); }
}
async function delVoice(n){
  if(!confirm('删除克隆音色 '+n+' ?')) return;
  const r=await fetch('/api/voices/'+n,{method:'DELETE'}); const j=await r.json();
  if(j.ok){
    if(j.config_reset){ await loadCfg(); setmsg('clonemsg','已删除 '+n+'；它原为 MOSS 默认音色，已回退到内置默认',true); }
    await loadVoices();
  }
}

async function doTTS(){
  const t=$('text').value.trim(); if(!t) return;
  const eng=$('try_engine').value;
  const fd=new FormData(); fd.append('text',t); fd.append('engine',eng);
  const v=$('try_voice').value, ev=$('try_edge_voice').value;
  if((eng==='moss' || eng==='auto') && v) fd.append('voice',v);
  if((eng==='edge' || eng==='auto') && ev && !v) fd.append('voice',ev);
  setmsg('ttsres','合成中…',true);
  const t0=performance.now();
  try{
    const r=await fetch('/tts',{method:'POST',body:fd});
    if(!r.ok){ const j=await r.json().catch(()=>({})); setmsg('ttsres','失败: '+(j.error||r.status),false); return; }
    const blob=await r.blob();
    LAST_TTS=blob;
    const a=$('player'); a.style.display='block'; a.src=URL.createObjectURL(blob); a.play();
    const e=r.headers.get('X-TTS-Engine'); const vv=r.headers.get('X-TTS-Voice')||'-'; const ms=r.headers.get('X-Elapsed-Ms')||Math.round(performance.now()-t0);
    setmsg('ttsres','引擎='+e+' · 音色='+vv+' · '+ms+' ms',true);
  }catch(e){ setmsg('ttsres','请求失败: '+e,false); }
}

// ---------- ASR 识别测试（手动选引擎 + 文件/录音输入） ----------
let ASR_BLOB=null, REC=null, RECCHUNKS=[], LAST_TTS=null, REC_START=0, REC_TIMER=null;

function onAsrFile(){
  const f=$('asrfile').files[0]; if(!f) return;
  ASR_BLOB=f;
  const a=$('asrplayer'); a.style.display='block'; a.src=URL.createObjectURL(f);
  $('asrtext').textContent='';
  setmsg('asrresmsg','已选择：'+f.name+'（'+(f.size/1024).toFixed(1)+' KB）→ 点「识别」',true);
}
function useLastTTS(){
  if(!LAST_TTS){ setmsg('asrresmsg','还没有合成过音频，请先在「合成试听」里合成一次',false); return; }
  ASR_BLOB=LAST_TTS; $('asrfile').value='';
  const a=$('asrplayer'); a.style.display='block'; a.src=URL.createObjectURL(LAST_TTS);
  $('asrtext').textContent='';
  setmsg('asrresmsg','已载入上次合成的音频 → 点「识别」',true);
}
async function toggleRec(){
  if(REC && REC.state!=='inactive'){ try{REC.stop();}catch(e){} return; }
  if(!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia || !window.MediaRecorder){
    setmsg('recmsg','当前浏览器/页面不支持录音（非 HTTPS 或 localhost 时会被禁用）：请改用「音频输入」上传录音文件',false); return;
  }
  try{
    const stream=await navigator.mediaDevices.getUserMedia({audio:true});
    RECCHUNKS=[]; REC=new MediaRecorder(stream);
    REC.ondataavailable=e=>{ if(e.data && e.data.size) RECCHUNKS.push(e.data); };
    REC.onstop=()=>{
      try{ stream.getTracks().forEach(t=>t.stop()); }catch(e){}
      clearInterval(REC_TIMER);
      const blob=new Blob(RECCHUNKS,{type:REC.mimeType||'audio/webm'});
      ASR_BLOB=blob; $('asrfile').value='';
      const a=$('asrplayer'); a.style.display='block'; a.src=URL.createObjectURL(blob);
      $('recbtn').textContent='🎤 录音'; $('recbtn').className='ghost';
      $('asrtext').textContent='';
      setmsg('recmsg','已录音 '+(blob.size/1024).toFixed(1)+' KB → 点「识别」转文字',true);
    };
    REC.start(); REC_START=Date.now();
    $('recbtn').textContent='⏹ 停止录音'; $('recbtn').className='rec';
    setmsg('recmsg','录音中… 0.0s',true);
    REC_TIMER=setInterval(()=>{ setmsg('recmsg','录音中… '+((Date.now()-REC_START)/1000).toFixed(1)+'s',true); },200);
  }catch(e){ setmsg('recmsg','无法打开麦克风：'+e,false); }
}
async function doASR(){
  if(!ASR_BLOB){ setmsg('asrresmsg','请先选择音频文件或录音',false); return; }
  const eng=$('asr_try_engine').value;
  const fd=new FormData();
  fd.append('audio',ASR_BLOB,(ASR_BLOB.name||'record.webm'));
  fd.append('engine',eng);
  setmsg('asrresmsg','识别中…（'+eng+'）',true); $('asrtext').textContent='';
  const t0=performance.now();
  try{
    const r=await fetch('/asr',{method:'POST',body:fd});
    const j=await r.json().catch(()=>({}));
    if(!r.ok || j.error){ setmsg('asrresmsg','失败: '+(j.error||r.status),false); return; }
    const ms=j.elapsed_ms||Math.round(performance.now()-t0);
    $('asrtext').textContent=j.text||'（空结果）';
    setmsg('asrresmsg','引擎='+j.engine+' · '+ms+' ms',true);
  }catch(e){ setmsg('asrresmsg','请求失败: '+e,false); }
}

// ---------- 测试文本预设（点击快速填入） ----------
const PRESETS=[
 {n:'短句 · 日常', t:'今天天气不错，我们一起去公园散步吧。'},
 {n:'长段落 · 叙事', t:'今天天气不错，我们一起去公园散步吧。路上顺便买点水果回来，晚上七点记得看新闻。最近工作有点忙，周末想在家里好好休息一下。如果时间允许，我还想读几页书，听一会儿音乐。'},
 {n:'中英混杂', t:'这个项目的 API 文档我已经看完了，整体设计很 clean，不过 latency 还需要再优化一下。明天上午十点前把 report 发给我，记得 CC 一份给产品团队。'},
 {n:'数字 · 单位', t:'本季度营收同比增长 23.6%，达到 1,280 万元；订单量 45,300 单，客单价约 282 元，退货率下降到 1.8%。'},
 {n:'多音字 · 绕口', t:'行长说，银行今天要行个方便，让行动不便的老人先办理业务；他重重复复强调了好几遍，让大家不要重蹈覆辙。'},
 {n:'疑问 · 感叹', t:'你真的确定要这样做吗？这可是我们最后一次机会了！别再犹豫了，好吗？'},
 {n:'纯英文', t:"Good morning everyone, welcome to today's product review. Please keep your feedback short and specific, and we will wrap up before noon."},
 {n:'中英 · 长混排', t:'Please check the new release note: 修复了 ASR 在嘈杂环境下的断句问题，streaming latency 降低了大约 40%，并新增了 MOSS voice cloning 的录音入口，同时把 memory budget 控制在 9.5 GB 以内。'},
 {n:'超长文本（约 150 字）', t:'早上七点半，闹钟响了三遍我才起床。简单洗漱之后，我泡了一杯热茶，坐在窗边看了看今天的日程安排：上午要整理季度报告，下午两点和设计团队评审新版界面，晚上还得准备明天的线上分享。虽然事情不少，但天气晴朗，咖啡香气也很让人放松，我想一步一步来，应该都能顺利完成。'}
];
function renderPresets(){
  const box=$('presets'); box.innerHTML='';
  for(const p of PRESETS){
    const b=document.createElement('span'); b.className='chip'; b.textContent=p.n;
    b.onclick=()=>{ $('text').value=p.t; setmsg('ttsres','已填入「'+p.n+'」· '+p.t.length+' 字',true); };
    box.appendChild(b);
  }
}

// ---------- 流式合成播放（POST /tts/stream，格式 pcm s16le mono） ----------
let ACTX=null, STREAM_STOP=null;
function _concatU8(a,b){ const c=new Uint8Array(a.length+b.length); c.set(a,0); c.set(b,a.length); return c; }
async function doTTSStream(){
  const t=$('text').value.trim(); if(!t) return;
  if(STREAM_STOP){ const f=STREAM_STOP; STREAM_STOP=null; f(); }
  const eng=$('try_engine').value;
  const fd=new FormData(); fd.append('text',t); fd.append('engine',eng); fd.append('format','pcm');
  const v=$('try_voice').value, ev=$('try_edge_voice').value;
  if((eng==='moss' || eng==='auto') && v) fd.append('voice',v);
  if((eng==='edge' || eng==='auto') && ev && !v) fd.append('voice',ev);
  if(!ACTX) ACTX=new (window.AudioContext||window.webkitAudioContext)();
  if(ACTX.state==='suspended'){ try{ await ACTX.resume(); }catch(e){} }
  setmsg('ttsres','流式合成中…',true);
  const t0=performance.now();
  let stopped=false; const nodes=[];
  STREAM_STOP=()=>{ stopped=true; nodes.forEach(n=>{ try{n.stop();}catch(e){} }); };
  try{
    const r=await fetch('/tts/stream',{method:'POST',body:fd});
    if(!r.ok){ const j=await r.json().catch(()=>({})); setmsg('ttsres','失败: '+(j.error||r.status),false); return; }
    const sr=parseInt(r.headers.get('X-Sample-Rate')||'22050',10);
    const e=r.headers.get('X-TTS-Engine')||eng, vv=r.headers.get('X-TTS-Voice')||'-';
    const reader=r.body.getReader();
    let nextTime=0, firstMs=null, bytes=0, chunks=0, carry=null;
    while(true){
      const rd=await reader.read();
      if(rd.done) break;
      if(stopped){ try{ reader.cancel(); }catch(err){} break; }
      let buf=rd.value; if(!buf || !buf.length) continue;
      if(carry){ buf=_concatU8(carry,buf); carry=null; }
      if(buf.length % 2){ carry=buf.slice(buf.length-1); buf=buf.slice(0,buf.length-1); }
      if(!buf.length) continue;
      const n=buf.length>>1;
      const f32=new Float32Array(n);
      const dv=new DataView(buf.buffer, buf.byteOffset, buf.byteLength);
      for(let i=0;i<n;i++) f32[i]=dv.getInt16(i*2,true)/32768;
      const ab=ACTX.createBuffer(1,n,sr); ab.copyToChannel(f32,0);
      const src=ACTX.createBufferSource(); src.buffer=ab; src.connect(ACTX.destination);
      if(firstMs===null){ firstMs=Math.round(performance.now()-t0); nextTime=ACTX.currentTime+0.03; }
      const st=Math.max(nextTime, ACTX.currentTime);
      src.start(st); nextTime=st+ab.duration; nodes.push(src);
      bytes+=buf.length; chunks++;
      setmsg('ttsres','流式播放中 · 引擎='+e+' · 音色='+vv+' · 首包 '+firstMs+' ms · 已收 '+chunks+' 块 / '+(bytes/1024).toFixed(0)+' KB',true);
    }
    if(stopped){ setmsg('ttsres','已停止',true); return; }
    if(firstMs===null){ setmsg('ttsres','失败：没有收到音频',false); return; }
    setmsg('ttsres','流式完成 · 引擎='+e+' · 音色='+vv+' · 首包 '+firstMs+' ms · 总 '+Math.round(performance.now()-t0)+' ms · '+chunks+' 块 / '+(bytes/1024).toFixed(0)+' KB',true);
  }catch(err){ setmsg('ttsres','流式请求失败: '+err,false); }
}

(async function(){
  renderPresets();
  await loadCfg(); await loadVoices(); refresh();
  setInterval(refresh, 5000);
})();
</script>
</body>
</html>
"""
