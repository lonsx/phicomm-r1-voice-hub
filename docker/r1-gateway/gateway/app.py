"""R1 语音网关：/asr /tts /nlu /ack /health

TTS 引擎链：Edge-TTS 主力（免费无限，MP3）→ 讯飞在线语音合成备用（密钥由 APK 请求头透传，网关不落盘）。
ASR 引擎链：硅基流动 SenseVoiceSmall 主力（免费，OpenAI 兼容 REST）→ 讯飞语音听写备用（WS，密钥同 TTS 透传）。
FunASR 本地引擎已移除（省内存）。/ack 应答声与全挂兜底提示音均在启动时用 Edge 预生成缓存。
"""
import asyncio, base64, hashlib, hmac, json, os, re, random, secrets, time, datetime, logging

from email.utils import formatdate
from pathlib import Path
from urllib.parse import quote

import httpx
import websockets
from fastapi import FastAPI, Request, UploadFile, File
from fastapi.responses import Response, JSONResponse, StreamingResponse

import aiohttp
import edge_tts

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("gateway")

HA_URL = os.environ.get("HA_URL", "")           # 兜底：正常全走 APK 透传的 X-HA-Url 头
HA_TOKEN = os.environ.get("HA_TOKEN", "")       # 同上；唯一配置源是 8080 面板
# LLM 对话代理回复需数秒；规则命中不走 HA 不受影响，只有落 LLM 的才会等这里。
# 2026-10-25 预算收敛（延迟方案 P0-5）25s→12s：AI 直调是主力 LLM 路径
# （主 10s + 备 6s，见 _ai_chat），HA 第二跳 LLM 代理只做兜底；端侧 /nlu 读超时
# 25s，/nlu 返回后还要走 /tts，预算必须给 TTS 留量
HA_TIMEOUT = float(os.environ.get("HA_TIMEOUT_MS", "12000")) / 1000.0
# HA 对话代理 id：留空自动发现（取 /api/conversation/agents 里第一个非
# homeassistant 的代理，即用户配置的 LLM 大模型代理）；env 显式指定优先
_ha_agent_cache: dict = {}


async def _ha_agent_id(c: "httpx.AsyncClient", ha_url: str, ha_agent: str = "", ha_token: str = ""):
    """取 HA 对话代理 id：显式指定（面板 ha_agent / env）优先，否则自动发现
    （取 /api/conversation/agents 里第一个非 homeassistant 且 supported 的代理，
    即用户配置的 LLM 大模型代理）。缓存按 HA 地址隔离：命中 10 分钟；
    2026-10-25 负缓存（P1-6）：发现失败/无 LLM 代理也缓存 60s，避免每次
    /nlu 第二跳都先白打一跳 agents 请求。"""
    if ha_agent:
        return ha_agent
    now = time.monotonic()
    cached = _ha_agent_cache.get(ha_url)
    if cached and now - cached["ts"] < (600 if cached.get("id") else 60):
        return cached["id"]
    try:
        hdrs = {"Authorization": f"Bearer {ha_token}"} if ha_token else {}
        resp = await c.get(f"{ha_url.rstrip('/')}/api/conversation/agents", headers=hdrs)
        for a in resp.json().get("agents", []):
            if a.get("id") and a["id"] != "homeassistant" and a.get("supported", True):
                _ha_agent_cache[ha_url] = {"id": a["id"], "ts": now}
                log.info("ha conversation agent discovered: %s", a["id"])
                return a["id"]
    except Exception as e:
        log.warning("ha agents discover failed: %s", e)
    _ha_agent_cache[ha_url] = {"id": None, "ts": now}
    return None

# ---------------- TTS 配置 ----------------
TTS_TIMEOUT = float(os.environ.get("TTS_TIMEOUT_S", "5"))   # Edge 单次合成超时（秒），超时降级讯飞
EDGE_VOICE = os.environ.get("EDGE_VOICE", "zh-CN-XiaoxiaoNeural")
XF_HOST = "tts-api.xfyun.cn"
XF_PATH = "/v2/tts"
XF_VCN = os.environ.get("XF_VCN", "xiaoyan")

ACK_DIR = Path(os.environ.get("ACK_DIR", "/data/ack"))
# 应答声 5 变体 + 双引擎全挂兜底提示音
ACK_TEXTS = ["诶……", "在呢", "有什么可以帮你", "我在", "嗯"]
FALLBACK_TEXT = "网络故障，请稍后重试"

app = FastAPI(title="R1 Voice Gateway")

# CORS：8080 面板的"试听测试"从浏览器跨域 fetch 本网关（带 X-XF-* 自定义头会触发
# OPTIONS 预检），必须放行，否则面板测试永远"合成失败"（APK 侧直连不受影响）
from fastapi.middleware.cors import CORSMiddleware
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)

# ---------------- Edge-TTS ----------------

async def _edge_tts(text: str, voice: str = "") -> bytes:
    buf = bytearray()
    com = edge_tts.Communicate(text, voice=voice or EDGE_VOICE)
    async for chunk in com.stream():
        if chunk["type"] == "audio":
            buf += chunk["data"]
    if not buf:
        raise RuntimeError("edge tts returned no audio")
    return bytes(buf)


async def _edge_tts_chunks(text: str, voice: str = ""):
    """Edge 分块产出（不缓冲）——连续音频管道逐句追加进同一队列用。"""
    com = edge_tts.Communicate(text, voice=voice or EDGE_VOICE)
    async for chunk in com.stream():
        if chunk["type"] == "audio":
            yield chunk["data"]

# ---------------- 讯飞在线语音合成（备用） ----------------
# 鉴权：HMAC-SHA256("host: ..\ndate: ..\nGET /v2/tts HTTP/1.1", APISecret)，RFC1123 GMT 时间
# 服务端时钟偏差容忍 300s；aue=lame + sfl=1 流式返回 MP3

def _xf_auth_url(api_key: str, api_secret: str) -> str:
    date = formatdate(usegmt=True)
    origin = f"host: {XF_HOST}\ndate: {date}\nGET {XF_PATH} HTTP/1.1"
    sig = base64.b64encode(
        hmac.new(api_secret.encode("utf-8"), origin.encode("utf-8"), hashlib.sha256).digest()
    ).decode("ascii")
    auth_origin = (f'api_key="{api_key}",algorithm="hmac-sha256",'
                   f'headers="host date request-line",signature="{sig}"')
    auth = base64.b64encode(auth_origin.encode("utf-8")).decode("ascii")
    return f"wss://{XF_HOST}{XF_PATH}?authorization={quote(auth)}&date={quote(date)}&host={quote(XF_HOST)}"

async def _xf_tts(text: str, app_id: str, api_key: str, api_secret: str, voice: str = "") -> bytes:
    async def _run():
        async with websockets.connect(_xf_auth_url(api_key, api_secret), open_timeout=TTS_TIMEOUT) as ws:
            req = {
                "common": {"app_id": app_id},
                "business": {"aue": "lame", "sfl": 1, "vcn": voice or XF_VCN,
                             "tte": "UTF8", "speed": 50, "volume": 50, "pitch": 50},
                "data": {"status": 2,
                         "text": base64.b64encode(text.encode("utf-8")).decode("ascii")},
            }
            await ws.send(json.dumps(req))
            buf = bytearray()
            while True:
                msg = await asyncio.wait_for(ws.recv(), timeout=TTS_TIMEOUT + 10)
                obj = json.loads(msg)
                code = obj.get("code", -1)
                if code != 0:
                    raise RuntimeError(f"xf error {code}: {obj.get('message')}")
                data = obj.get("data") or {}   # data 可能为 null，文档要求非空判断
                audio = data.get("audio")
                if audio:
                    buf += base64.b64decode(audio)
                if data.get("status") == 2:
                    if not buf:
                        raise RuntimeError("xf tts returned no audio")
                    return bytes(buf)
    return await asyncio.wait_for(_run(), timeout=TTS_TIMEOUT + 15)

# ---------------- /tts 引擎链 ----------------

def _tts_retryable(e: BaseException) -> bool:
    """2026-10-25（延迟方案 P0-6）：仅网络类/超时类失败值得立即重试一次；
    HTTP 语义错误（429 限流、403 封禁、鉴权失败）与 edge-tts 专有异常
    （NoAudioReceived/UnknownResponse 等，均为服务端策略类）重试无意义，
    直接降级讯飞——否则 Edge 故障时最坏 2×TTS_TIMEOUT 白等一半预算。"""
    if isinstance(e, aiohttp.ClientResponseError):
        return False
    return isinstance(e, (aiohttp.ClientError, asyncio.TimeoutError, OSError))


@app.post("/tts")
async def tts(text: str, request: Request):
    t0 = time.monotonic()
    # 引擎二选一锁定（X-TTS-Engine 头，2026-10-12）：edge/xf 不做故障切换，失败 503；
    # 空 = 旧版 APK 兼容（Edge 主力+讯飞兜底）。query engine 为试听参数
    force = request.query_params.get("engine", "") or request.headers.get("X-TTS-Engine", "")
    q_voice = request.query_params.get("voice", "")
    edge_voice = q_voice or request.headers.get("X-Edge-Voice", "")
    xf_voice = q_voice or request.headers.get("X-XF-Voice", "")
    mp3 = None
    engine = ""
    # 1) Edge-TTS 主力（试听讯飞音色时跳过）；句级缓存命中零合成
    if force != "xf":
        ckey = _tts_cache_key(edge_voice, text)
        cached = _tts_cache_get(ckey)
        if cached is not None:
            log.info("tts cache hit %dB %r", len(cached), text[:24])
            engine = "edge"
            mp3 = cached
        else:
            try:
                mp3 = await asyncio.wait_for(
                    _edge_tts(text, edge_voice), timeout=TTS_TIMEOUT)
                engine = "edge"
                _tts_cache_put(ckey, mp3)
            except Exception as e:
                # 瞬时网络抖动（<2s）一次失败即落讯飞会白白浪费可用引擎
                # （2026-10-14 23:50 装测：Edge+讯飞全 503 播"网络故障"）。
                # 2026-10-25（P0-6）：仅网络类错误立即重试一次（不加退避），
                # 429/403 等语义错误直接落讯飞
                if _tts_retryable(e):
                    log.warning("edge tts transient fail (%r), retrying", e)
                    try:
                        mp3 = await asyncio.wait_for(
                            _edge_tts(text, edge_voice), timeout=TTS_TIMEOUT)
                        engine = "edge"
                        _tts_cache_put(ckey, mp3)
                    except Exception as e2:
                        log.warning("edge tts retry failed (%r), falling back to xfyun", e2)
                else:
                    log.warning("edge tts non-transient fail (%r), fallback to xfyun", e)
    # 2) 讯飞备用：密钥从请求头透传（面板配置），网关不落盘。
    # 2026-10-23 改：引擎"锁定"改"首选+故障切换"——首选（含 force=edge）失败即切讯飞，
    # 旧逻辑 force=edge 时跳过讯飞导致 Edge 429 限流时 TTS 全挂（汪Sir 装测实锤）。
    if mp3 is None:
        app_id = request.headers.get("X-XF-AppID", "")
        api_key = request.headers.get("X-XF-ApiKey", "")
        api_secret = request.headers.get("X-XF-ApiSecret", "")
        if app_id and api_key and api_secret:
            try:
                mp3 = await _xf_tts(text, app_id, api_key, api_secret, xf_voice)
                engine = "xfyun"
            except Exception as e:
                log.warning("xfyun tts failed: %s", e)
        else:
            log.warning("xfyun skipped: no credentials in request headers (面板未配讯飞密钥)")
    if mp3 is not None:
        # P0-8 打点：引擎、字节数、合成总耗时
        log.info("tts done: engine=%s %dB %dms",
                 engine, len(mp3), int((time.monotonic() - t0) * 1000))
        return Response(mp3, media_type="audio/mpeg", headers={"X-TTS-Engine": engine})
    log.warning("tts all engines failed %dms", int((time.monotonic() - t0) * 1000))
    return JSONResponse({"error": "all tts engines failed"}, status_code=503)

# ---------------- /ack 应答声缓存 ----------------

def _ack_file(i: int) -> Path:
    return ACK_DIR / f"ack_{i}.mp3"

def _fallback_file() -> Path:
    return ACK_DIR / "fallback.mp3"

async def _gen_cache(idx_text: tuple[int, str]):
    i, text = idx_text
    dst = _ack_file(i) if i >= 0 else _fallback_file()
    dst.parent.mkdir(parents=True, exist_ok=True)
    mp3 = await _edge_tts(text)
    tmp = dst.with_suffix(".tmp")
    tmp.write_bytes(mp3)
    tmp.replace(dst)
    log.info("ack cache ready: %s", dst)

async def _ensure_ack_cache():
    # 幂等：已存在的跳过
    jobs = []
    for i, t in enumerate(ACK_TEXTS):
        if not _ack_file(i).exists():
            jobs.append((i, t))
    if not _fallback_file().exists():
        jobs.append((-1, FALLBACK_TEXT))
    for job in jobs:
        try:
            await _gen_cache(job)
        except Exception as e:
            log.error("ack cache failed %s: %s", job, e)

@app.on_event("startup")
async def startup():
    asyncio.create_task(_ensure_ack_cache())

@app.get("/ack")
async def ack(request: Request):
    # 按引擎+音色分缓存（TTS 引擎二选一锁定）：应答声跟随所选引擎，保证与回答同音色；
    # 合成失败回落默认 Edge 缓存
    engine = (request.headers.get("X-TTS-Engine", "") or "edge").strip()
    if engine == "xf":
        app_id = request.headers.get("X-XF-AppID", "")
        api_key = request.headers.get("X-XF-ApiKey", "")
        api_secret = request.headers.get("X-XF-ApiSecret", "")
        xv = request.headers.get("X-XF-Voice", "") or ""
        if app_id and api_key and api_secret:
            suffix = "_xf_" + hashlib.md5(xv.encode()).hexdigest()[:8]
            files = [ACK_DIR / f"ack_{i}{suffix}.mp3" for i in range(len(ACK_TEXTS))]
            existing = [f for f in files if f.exists()]
            if not existing:
                try:
                    ACK_DIR.mkdir(parents=True, exist_ok=True)
                    for i, t in enumerate(ACK_TEXTS):
                        mp3 = await asyncio.wait_for(
                            _xf_tts(t, app_id, api_key, api_secret, xv), timeout=TTS_TIMEOUT + 5)
                        tmp = files[i].with_suffix(".tmp")
                        tmp.write_bytes(mp3)
                        tmp.replace(files[i])
                    existing = files
                    log.info("ack cache generated for xf %s", suffix)
                except Exception as e:
                    log.warning("ack xf cache failed: %s", e)
            if existing:
                return Response(random.choice(existing).read_bytes(), media_type="audio/mpeg")
        # 讯飞不可用：落到底部 Edge 默认缓存
        await _ensure_ack_cache()
        existing = [f for f in (_ack_file(i) for i in range(len(ACK_TEXTS))) if f.exists()]
        if not existing:
            return JSONResponse({"error": "ack cache unavailable"}, status_code=503)
        return Response(random.choice(existing).read_bytes(), media_type="audio/mpeg")
    voice = request.headers.get("X-Edge-Voice", "") or ""
    suffix = ("_" + hashlib.md5(voice.encode()).hexdigest()[:8]) if voice else ""
    files = [ACK_DIR / f"ack_{i}{suffix}.mp3" for i in range(len(ACK_TEXTS))]
    existing = [f for f in files if f.exists()]
    if not existing and voice:
        try:
            ACK_DIR.mkdir(parents=True, exist_ok=True)
            for i, t in enumerate(ACK_TEXTS):
                mp3 = await asyncio.wait_for(_edge_tts(t, voice), timeout=TTS_TIMEOUT + 3)
                tmp = files[i].with_suffix(".tmp")
                tmp.write_bytes(mp3)
                tmp.replace(files[i])
            existing = files
            log.info("ack cache generated for voice %s", voice)
        except Exception as e:
            log.warning("ack per-voice cache failed: %s", e)
    if not existing:
        await _ensure_ack_cache()
        existing = [f for f in (_ack_file(i) for i in range(len(ACK_TEXTS))) if f.exists()]
        if not existing:
            return JSONResponse({"error": "ack cache unavailable"}, status_code=503)
    return Response(random.choice(existing).read_bytes(), media_type="audio/mpeg")

@app.get("/tts_fallback")
async def tts_fallback():
    f = _fallback_file()
    if not f.exists():
        await _ensure_ack_cache()
    if not f.exists():
        return JSONResponse({"error": "fallback cache unavailable"}, status_code=503)
    return Response(f.read_bytes(), media_type="audio/mpeg")

# ---------------- ASR 引擎链：硅基流动主 → 讯飞听写备 ----------------
# 硅基流动：POST {SF_BASE}/v1/audio/transcriptions，Bearer 认证，multipart(file+model)，
# 响应 {"text": ..}。免费模型 FunAudioLLM/SenseVoiceSmall（≤1h/≤50MB）。
# 密钥优先级：请求头 X-SF-ApiKey（面板配置，实时生效）> env SF_API_KEY（兜底，可空）。
SF_BASE = os.environ.get("SF_BASE", "https://api.siliconflow.cn")
SF_MODEL = os.environ.get("SF_ASR_MODEL", "FunAudioLLM/SenseVoiceSmall")
SF_API_KEY = os.environ.get("SF_API_KEY", "")
# 2026-10-25 收紧 5→3（延迟方案 P0-2）：SF 抖动 0.4~8.8s，3s 内不回就快速落讯飞，
# 双引擎竞速总时长可控；同时 /asr 503 响应时间从 ~5.4s 压到 ~3.5s
# （配合端侧重传降级，持续故障场景白等 18s→~8s）
ASR_TIMEOUT = float(os.environ.get("ASR_TIMEOUT_S", "3"))
# 讯飞 IAT 离线上传发送节拍（秒/1280B 帧）。2026-10-25（延迟方案 P0-1）：
# 官方 40ms 节拍是流式麦克环节拍，离线整段上传可压缩——20ms（2 倍速）→ 5ms
# （8 倍速），5.2s 音频纯节拍 2.6s→0.65s，/asr 地板 4.3s→~1.5-2s。
# 若装测出现讯飞限速/拒包（WS error 10105/10300 等），env 调回 0.02
XF_IAT_PACE_S = float(os.environ.get("XF_IAT_PACE_S", "0.005"))

IAT_HOST = "iat-api.xfyun.cn"
IAT_PATH = "/v2/iat"


class AsrNoSpeech(Exception):
    """引擎正常完成但无有效语音（空文本）——区别于引擎故障。
    2026-10-25 装测修正：真没说话时双引擎输出均为空，此前与真故障混为
    503，端侧重传静音两轮（~13s）还播"没听清"。现 /asr 对无语音回
    200 {"text":"","reason":"no_speech"}，端侧立即停止重试、静默重听。"""


def _strip_wav_header(wav: bytes) -> bytes:
    """剥掉 WAV/RIFF 头取裸 PCM（讯飞 IAT encoding=raw 要求裸 PCM，带头识别为空）。
    P2（2026-10-25）：原实现硬编码 pcm[44:]，遇扩展头（fmt 块 >16B，如
    WAVE_FORMAT_EXTENSIBLE）会把数据切碎；按 RIFF chunk 走查找 data 块。
    无头/结构异常退回 44B（旧行为兜底）。"""
    if wav[:4] != b"RIFF" or wav[8:12] != b"WAVE":
        return wav
    pos = 12
    while pos + 8 <= len(wav):
        cid = wav[pos:pos + 4]
        size = int.from_bytes(wav[pos + 4:pos + 8], "little")
        if cid == b"data":
            return wav[pos + 8:pos + 8 + size]
        pos += 8 + size + (size & 1)   # chunk 按 2 字节对齐
    return wav[44:]

async def _sf_asr(wav_bytes: bytes, api_key: str) -> str:
    # SF 间歇抖动，串行等待会拖到 10s+：总超时收紧 5s，仅连接类错误
    # 快速重试一次，读超时/空结果直接落讯飞（SenseVoice 对 2-4s 音频通常 <2s 返回）
    last: Exception = RuntimeError("sf asr not attempted")
    for attempt in (1, 2):
        try:
            async with httpx.AsyncClient(
                    timeout=httpx.Timeout(ASR_TIMEOUT, connect=3.0)) as c:
                resp = await c.post(
                    f"{SF_BASE}/v1/audio/transcriptions",
                    headers={"Authorization": f"Bearer {api_key}"},
                    files={"file": ("r1.wav", wav_bytes, "audio/wav")},
                    data={"model": SF_MODEL})
            if resp.status_code != 200:
                raise RuntimeError(f"sf asr http {resp.status_code}: {resp.text[:200]}")
            text = (resp.json().get("text") or "").strip()
            if not text:
                raise AsrNoSpeech("sf empty text")
            return text
        except (httpx.ConnectError, httpx.ConnectTimeout) as e:
            last = e
            log.warning("siliconflow asr attempt %d connect failed: %s: %s",
                        attempt, type(e).__name__, e)
        except Exception as e:
            log.warning("siliconflow asr failed: %s: %s", type(e).__name__, e)
            raise
    raise last

def _iat_auth_url(api_key: str, api_secret: str) -> str:
    date = formatdate(usegmt=True)
    origin = f"host: {IAT_HOST}\ndate: {date}\nGET {IAT_PATH} HTTP/1.1"
    sig = base64.b64encode(
        hmac.new(api_secret.encode("utf-8"), origin.encode("utf-8"), hashlib.sha256).digest()
    ).decode("ascii")
    auth_origin = (f'api_key="{api_key}",algorithm="hmac-sha256",'
                   f'headers="host date request-line",signature="{sig}"')
    auth = base64.b64encode(auth_origin.encode("utf-8")).decode("ascii")
    return f"wss://{IAT_HOST}{IAT_PATH}?authorization={quote(auth)}&date={quote(date)}&host={quote(IAT_HOST)}"

async def _xf_iat(wav_bytes: bytes, app_id: str, api_key: str, api_secret: str) -> str:
    # encoding=raw 要求裸 PCM：若带 WAV/RIFF 头必须剥掉（实测带头会导致识别为空）
    pcm = _strip_wav_header(wav_bytes)
    async def _run():
        async with websockets.connect(_iat_auth_url(api_key, api_secret), open_timeout=ASR_TIMEOUT) as ws:
            def frame(status: int, chunk: bytes) -> str:
                return json.dumps({"common": {"app_id": app_id}, "business": {
                                       "language": "zh_cn", "domain": "iat", "accent": "mandarin",
                                       "vad_eos": 3000, "ptt": 1, "nunum": 1},
                                   "data": {"status": status, "format": "audio/L16;rate=16000",
                                            "encoding": "raw",
                                            "audio": base64.b64encode(chunk).decode("ascii")}})
            await ws.send(frame(0, pcm[:1280]))
            pos = 1280
            while pos < len(pcm):
                await ws.send(frame(1, pcm[pos:pos + 1280]))
                pos += 1280
                # 官方 40ms 节拍是给麦克风流式用的；离线整段上传可压缩节拍：
                # 20ms（2 倍速）→ 5ms（8 倍速，2026-10-25 延迟方案 P0-1，见 XF_IAT_PACE_S）
                await asyncio.sleep(XF_IAT_PACE_S)
            await ws.send(frame(2, b""))
            buf = []
            while True:
                msg = await asyncio.wait_for(ws.recv(), timeout=ASR_TIMEOUT)
                obj = json.loads(msg)
                code = obj.get("code", -1)
                if code != 0:
                    raise RuntimeError(f"xf iat error {code}: {obj.get('message')}")
                data = obj.get("data") or {}
                for ws_seg in ((data.get("result") or {}).get("ws") or []):
                    for cw in (ws_seg.get("cw") or []):
                        buf.append(cw.get("w", ""))
                if data.get("status") == 2:
                    text = "".join(buf).strip()
                    if not text:
                        raise AsrNoSpeech("xf empty text")
                    return text
    # 1280B/帧 × 40ms 节拍 ≈ 实时速率，超时按音频时长放宽
    audio_sec = len(pcm) / 32000.0
    return await asyncio.wait_for(_run(), timeout=ASR_TIMEOUT + audio_sec + 5)

async def _timed_asr(name: str, coro):
    """P0-8 打点（2026-10-25）：分引擎耗时，成功/失败都记，竞速结果一目了然。"""
    s = time.monotonic()
    try:
        text = await coro
    except Exception as e:
        log.info("asr engine %s failed %dms: %s: %s",
                 name, int((time.monotonic() - s) * 1000), type(e).__name__, e)
        raise
    log.info("asr engine %s ok %dms text=%r",
             name, int((time.monotonic() - s) * 1000), text[:32])
    return text


@app.post("/asr")
async def asr(request: Request, audio: UploadFile = File(...)):
    t0 = time.monotonic()
    data = await audio.read()
    if not data:
        return JSONResponse({"error": "empty audio"}, status_code=400)
    sf_key = request.headers.get("X-SF-ApiKey", "") or SF_API_KEY
    app_id = request.headers.get("X-XF-AppID", "")
    api_key = request.headers.get("X-XF-ApiKey", "")
    api_secret = request.headers.get("X-XF-ApiSecret", "")
    # 双引擎并发竞速：SF 波动大（0.4~8.8s）而讯飞稳定 ~2.6s，
    # 先成功者胜，取消另一个，整体稳定在讯飞耗时内
    tasks = {}
    if sf_key:
        tasks[asyncio.ensure_future(
            _timed_asr("siliconflow", _sf_asr(data, sf_key)))] = "siliconflow"
    else:
        log.warning("siliconflow skipped: no api key (header/env)")
    if app_id and api_key and api_secret:
        tasks[asyncio.ensure_future(
            _timed_asr("xfyun", _xf_iat(data, app_id, api_key, api_secret)))] = "xfyun"
    if not tasks:
        return JSONResponse({"error": "no asr engine configured"}, status_code=503)
    pending = set(tasks)
    no_speech = False
    while pending:
        done, pending = await asyncio.wait(pending, return_when=asyncio.FIRST_COMPLETED)
        for t in done:
            try:
                text = t.result()
            except AsrNoSpeech:
                no_speech = True
                continue
            except asyncio.CancelledError:
                continue
            except Exception:
                continue  # 分引擎耗时与原因已由 _timed_asr 打点
            if not re.search(r"[\u4e00-\u9fa5]", text):
                # 纯非中文结果 = 背景外文/噪声误识别（2026-10-25 装测：背景英文
                # 背诵声识别出英文残句），按无语音处理，不进对话链路
                no_speech = True
                log.info("asr no-cjk text -> no_speech: %r", text[:24])
                continue
            for p in pending:
                p.cancel()
            log.info("asr done: engine=%s total=%dms",
                     tasks[t], int((time.monotonic() - t0) * 1000))
            return {"text": text, "engine": tasks[t]}
    if no_speech:
        log.info("asr no speech total=%dms", int((time.monotonic() - t0) * 1000))
        return {"text": "", "reason": "no_speech"}
    log.warning("asr all engines failed total=%dms", int((time.monotonic() - t0) * 1000))
    return JSONResponse({"error": "all asr engines failed"}, status_code=503)

# ---------------- NLU：规则引擎 + HA 兜底 ----------------

# 百科/疑问句不得进入设备动作规则或 HA 原生控制代理。
# 例如“大模型是什么”“暂停播放是什么意思”“如何进入休眠”都应交给 AI 回答。
META_QUESTION_RE = re.compile(
    r"是什么|什么是|什么叫|什么意思|为什么|为啥|怎么回事|怎么用|怎么办|怎么设置|怎么开启|怎么打开|怎么关闭|怎样|如何|"
    r"原理|区别|含义|解释|介绍|科普|是不是|能不能|可不可以|有没有|有哪些|有什么|谁是|是谁|哪个|多少|多大|多高|多长|多远|"
    r"吗$|呢$|么$")


def _is_meta_question(text: str) -> bool:
    return bool(META_QUESTION_RE.search(text or ""))


RULES = [
    # 提醒/闹钟：优先于音乐规则（"提醒我"与播放词不冲突）
    (r"提醒", "__remind__"),
    # 英语听力：Navidrome 专用专辑随机 3 集，优先于音乐规则（否则落 HA 大模型）
    (r"(?:英语|英文)听力", "__lesson__"),
    # 退出连续对话：精确锚定，防"退出播放"误入
    # 退出词宽容匹配（2026-10-14 装测：ASR 把"退出对话"识别成"退出兑换"，
    # 精确锚定 miss → 落 HA → 无法退出）。退出/退下开头 ≤4 字噪声后缀均命中；
    # 负向前瞻排除"退出播放/音乐/歌"（属 stop 动作）
    # 2026-10-23 contains 化："Yeah.退出对话。"类前缀污染（SenseVoice 尾噪）不再漏匹配
    (r"(?:退出|退下)(?!(?:播放|音乐|歌)).{0,4}$", "exit_chat"),
    (r"(?:结束|退出)(?:对话|聊天)", "exit_chat"),
    # "没叫你/没有叫你"（2026-10-16 汪Sir 补充：AI 抢答后的常用退出语）
    (r"^没(?:有)?叫你.{0,3}$", "exit_chat"),
    (r"(大声|调大|大一点|放大音量|放大点|大点声|大点|音量.{0,2}放大|音量.{0,2}大点?)", "vol_up"),
    (r"(小声|调小|小一点|调低|放小|小点声|小点|音量.{0,2}小点?|音量.{0,2}低点?)", "vol_down"),
    (r"音量.{0,3}(\d{1,3})", "set_volume"),
    (r"暂停", "pause"),
    (r"(继续|恢复).{0,2}(播放|播)", "resume"),
    (r"(退出|停止|关闭|结束)播放", "stop"),
    (r"(几点了|现在几点|现在时间|几点钟)", "__time__"),
    # ---- 音乐控制（设备端 PhicommPlayer，播放列表非空才生效）----
    (r"(下一首|换一首)", "next"),
    (r"(上一首|前一首)", "prev"),
    # 随机/无目标：随机播放/放首歌/来点音乐/歌曲/点歌（锚定句首，防误入点歌）
    # 2026-10-16 装测：ASR 把"随便播放"识别成"随播放"，随机词补"随"
    # （后必须跟播/放/听/来，"随口说说"等不会误命中）
    (r"^(?:随机|随便|随).{0,4}(?:播|放|听|来)|^唱[个首]歌|^来(?:点|首|一首)?(?:音乐|歌曲)|^播放(?:音乐|歌曲)|^(?:来|放)首?[个]?歌(?:曲)?$|^点歌$|^放歌$", "__music_random__"),
    # 点歌：播放张靓颖的歌 / 我想听青花瓷 / 来一首七里香 / 唱刘德华的歌（锚定句首）
    (r"^(?:我想听|我想|给我放|帮我放|放一下|播放|放首|放|来首|来|听|唱首|唱个|唱)(.{1,20}?)(?:这首歌|的歌|的歌声|的歌曲|的音乐|歌曲|音乐|专辑)", "__music_query__"),
    (r"^(?:我想听|我想|给我放|帮我放|放一下|播放|放首|放|来首|来|听)(.{1,20})", "__music_query__"),
    # 名词式点歌（2026-10-16 装测：口语省略动词，"张靓颖的歌""周杰伦歌曲"直接点歌）。
    # 放 RULES 末尾且整句锚定 ^$：仅"XX(的)歌/歌曲/音乐"收尾才命中，
    # 长句如"他们的歌声很美"不会误入；query 为纯歌手名，清洗逻辑沿用下方
    # 惰性量词：防贪婪把"的"吞进 query（"张靓颖的歌"→"张靓颖的"）
    (r"^([\u4e00-\u9fa5A-Za-z0-9 ]{2,10}?)(?:的)?(?:歌|歌曲|音乐)[。]?$", "__music_query__"),
]

# 动作执行成功后的播报话术（设备端 APK 播；不在此列的动作保持静默执行）
ACTION_FEEDBACK = {
    "vol_up": "音量已调大",
    "vol_down": "音量已调小",
    "stop": "已退出音乐播放",
    "pause": "已暂停播放",
    "next": "已切换到下一首",
    "prev": "已切换到上一首",
    "resume": "已恢复播放",
    "exit_chat": "好的，已退出对话，有需要随时叫我",
}

AI_HISTORY = {}          # conv_id -> [messages]
AI_HISTORY_MAX_ROUNDS = 6
AI_CONVS_MAX = 4


def _clean_md(t: str) -> str:
    # 去 Markdown 符号（GLM 回复带 **粗体**，TTS 念出来难听）
    return re.sub(r"[*#`>\[\]]+", "", t).strip()


def _cn2int(s: str) -> int:
    # 简易中文数字转 int（提醒规则的"一分钟后/两小时后"用）：
    # 支持阿拉伯数字与 一~九十九（含"两""十五""二十"），超出范围返回 0
    if s.isdigit():
        return int(s)
    m = {"一": 1, "两": 2, "二": 2, "三": 3, "四": 4,
         "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}
    if "十" in s:
        a, _, b = s.partition("十")
        return m.get(a, 1) * 10 + m.get(b, 0)
    return m.get(s, 0)


def _norm_chat_url(base_url: str) -> str:
    u = (base_url or "").strip().rstrip("/")
    if not u:
        return u
    if not u.endswith("/chat/completions"):
        u += "/chat/completions"
    return u


async def _ai_request(msgs: list, base_url: str, api_key: str, model: str,
                      timeout_s: float = 10.0) -> str:
    endpoint = _norm_chat_url(base_url)
    async with httpx.AsyncClient(timeout=httpx.Timeout(timeout_s, connect=4.0)) as c:
        resp = await c.post(endpoint,
                            headers={"Authorization": f"Bearer {api_key}",
                                     "Content-Type": "application/json"},
                            json={"model": model, "messages": msgs, "temperature": 0.7})
        if resp.status_code != 200:
            raise RuntimeError(f"ai http {resp.status_code}")
        obj = resp.json()
        content = (obj.get("choices") or [{}])[0].get("message", {}).get("content", "")
    if not content.strip():
        raise RuntimeError("empty ai reply")
    return _clean_md(content)


SYSTEM_PROMPT = ("你是斐讯R1智能音箱的语音助手。用简短、口语化的中文回答（一两句话为宜，除非用户要求详细）。"
                 "直接输出纯文本，禁止使用 Markdown 符号（星号、井号等）。用户说\"再来一首/再来一次/换一个\""
                 "这类指代时，延续上一轮的作者或主题（例：上一首是王维，\"再来一首\"就再出一首王维的诗）。"
                 "用户请求诗词（如\"来一首李白的诗\"\"再来一首\"）时：必须先单独输出一行短句报诗名和作者"
                 "（如\"《将进酒》，唐·李白。\"），然后再念诗文——这能让音箱尽快开口；"
                 "超过八句的长诗或词默认只念前四句到前六句，但用户明确要求\"完整的/全部\"（如\"说出完整的\""
                 "\"念全诗\"）时，必须念完整诗文，一字不落。你没有播放音乐或控制设备的能力。"
                 "当用户想听某位歌手或某首歌时，回复引导他直接说\"播放XX的歌\"，绝对不要声称\"正在为您播放\""
                 "或表示已经开始播放。")


def _ai_hist(conv_id: str) -> list:
    """按 conv_id 取/建会话历史（网关自管多轮，最近 6 轮；_ai_chat 与流式共用）。"""
    hist = AI_HISTORY.get(conv_id)
    if hist is None:
        if len(AI_HISTORY) >= AI_CONVS_MAX:
            AI_HISTORY.pop(next(iter(AI_HISTORY)), None)
        hist = [{"role": "system", "content": SYSTEM_PROMPT}]
        AI_HISTORY[conv_id] = hist
    return hist


async def _ai_chat(text: str, conv_id: str, base_url: str, api_key: str, model: str,
                   bk_base: str = "", bk_key: str = "", bk_model: str = "") -> str:
    hist = _ai_hist(conv_id)
    hist.append({"role": "user", "content": text})
    msgs = hist if len(hist) <= 2 else hist[:1] + hist[-(AI_HISTORY_MAX_ROUNDS * 2):]
    # 备用模型自动切换（2026-10-14 汪Sir 定）：主模型 429/超时/故障 → 备胎重试。
    # 历史由网关按 conv_id 自管，切备胎上下文不丢；下次请求仍先试主模型，主恢复自动回切
    try:
        reply = await _ai_request(msgs, base_url, api_key, model)
    except Exception as e:
        if bk_base and bk_key and bk_model:
            log.warning("ai primary failed (%r), trying backup model", e)
            reply = await _ai_request(msgs, bk_base, bk_key, bk_model, timeout_s=6.0)
        else:
            raise
    hist.append({"role": "assistant", "content": reply})
    return reply


def _match_rule(text: str):
    t = text.replace(" ", "").replace("，", "").replace("。", "")
    if _is_meta_question(t):
        return None
    for pat, action in RULES:
        m = re.search(pat, t)
        if m:
            if action == "__time__":
                return {"type": "reply",
                        "text": "现在是" + datetime.datetime.now().strftime("%H点%M分")}
            if action == "__lesson__":
                return {"type": "action", "action": "lesson"}
            if action in ("__music_random__", "__music_query__"):
                q = (m.group(1) or "").strip() if action == "__music_query__" and m.lastindex else ""
                # 掐掉触发词残留和口语尾巴
                q = re.sub(r"^(个|首|一首|点|一下|个歌|歌)+", "", q)
                q = re.sub(r"(吧|啊|呀|嘛|哦|呗|听听|一下)+$", "", q)
                # 泛词归随机，防止把"音乐/歌曲"当歌名去搜
                if q in ("音乐", "歌曲", "歌", "歌声", "个歌", "首歌", "点歌", "音乐吧"):
                    q = ""
                if action == "__music_random__" or not q:
                    return {"type": "music", "query": "", "source": "rule"}
                return {"type": "music", "query": q, "source": "rule"}
            if action == "__remind__":
                # "19点57分提醒我运动"/"下午3点半提醒我开会" → 本地闹钟（面板同步可见）
                m2 = re.search(r"(上午|中午|下午|晚上)?(\d{1,2})[点:：]\s*(半|\d{1,2})?分?(?:钟)?提醒我?(.*)", t)
                if not m2:
                    # 2026-10-16 装测："X分钟(之)后提醒我Y"/"X小时(之)后提醒我Y"
                    # → now + delta 直取（点分的"最近未来时刻"逻辑不适用此格式）。
                    # ASR 常回汉字数字（"一分钟后"），\d 会 miss，故加中文数字换算
                    m3 = re.search(r"(?:([\d一二两三四五六七八九十半]{1,3})分钟|半(?:个)?小时)(?:之|以)?后提醒", t)
                    m4 = re.search(r"([\d一二两三四五六七八九十]{1,3})(?:个)?小时(?:之|以)?后提醒", t)
                    if not (m3 or m4):
                        # 2026-10-16 装测："提醒我19点57分运动"（时间在"提醒我"之后）
                        # 存量 miss（m2 要求时间在前），镜像点分正则兜住
                        m5 = re.search(r"提醒我?\s*(上午|中午|下午|晚上)?(\d{1,2})[点:：]\s*(半|\d{1,2})?分?(?:钟)?(.*)", t)
                        if not m5:
                            return None
                        h = int(m5.group(2))
                        mm = 30 if m5.group(3) == "半" else (int(m5.group(3)) if m5.group(3) else 0)
                        if h > 23 or mm > 59:
                            return None
                        if m5.group(1) in ("下午", "晚上") and h < 12:
                            h += 12
                        label = (m5.group(4) or "").strip("。，,. ")
                        out = {"type": "action", "action": "remind",
                               "args": {"hour": h, "minute": mm, "text": label}}
                        out["text"] = ("好的，%d点%02d分提醒你%s" % (h, mm, label)) if label \
                            else ("好的，%d点%02d分提醒你" % (h, mm))
                        return out
                    # m3 命中"半小时"分支时无捕获组，视作 30 分钟
                    g3 = (m3.group(1) if m3 else "") or (m4.group(1) if m4 else "") or "半"
                    n = 30 if g3 == "半" else _cn2int(g3)
                    delta = datetime.timedelta(minutes=n) if m3 else datetime.timedelta(hours=n)
                    now = datetime.datetime.now()
                    target = (now + delta).replace(second=0, microsecond=0)
                    label = (re.search(r"提醒我?(.*)", t).group(1) or "").strip("。，,. ")
                    out = {"type": "action", "action": "remind",
                           "args": {"hour": target.hour, "minute": target.minute, "text": label}}
                    out["text"] = ("好的，%d点%02d分提醒你%s" % (target.hour, target.minute, label)) if label \
                        else ("好的，%d点%02d分提醒你" % (target.hour, target.minute))
                    return out
                h = int(m2.group(2))
                mm = 30 if m2.group(3) == "半" else (int(m2.group(3)) if m2.group(3) else 0)
                if h > 23 or mm > 59:
                    return None
                ampm = m2.group(1)
                if ampm in ("下午", "晚上") and h < 12:
                    h += 12
                if not ampm:
                    # 无上午/下午前缀：口语常省略，取最近的未来时刻
                    now = datetime.datetime.now()
                    future = []
                    for add in (0, 12):
                        ch = h + add
                        if ch > 23:
                            continue
                        cand = now.replace(hour=ch, minute=mm, second=0, microsecond=0)
                        if cand > now + datetime.timedelta(minutes=1):
                            future.append(cand)
                    if future:
                        h = min(future).hour
                label = (m2.group(4) or "").strip("。，,. ")
                out = {"type": "action", "action": "remind",
                       "args": {"hour": h, "minute": mm, "text": label}}
                out["text"] = ("好的，%d点%02d分提醒你%s" % (h, mm, label)) if label \
                    else ("好的，%d点%02d分提醒你" % (h, mm))
                return out
            args = {}
            if action == "set_volume":
                args = {"volume": int(m.group(2) if m.lastindex and m.lastindex >= 2 and m.group(2) else m.group(1))}
            out = {"type": "action", "action": action, **({"args": args} if args else {})}
            # 动作语音反馈（APK 执行成功后播报；不播报的动作保持静默）
            fb = ACTION_FEEDBACK.get(action)
            if fb:
                out["text"] = fb
            return out
    return None

def _nlu_headers(request: Request) -> dict:
    """/nlu / /nlu_stream 共用：HA 配置合一 + AI 直调配置，
    全由 APK 从 8080 面板透传（X-HA-* / X-AI-* 头），env 仅兜底。"""
    return {
        "ha_url": request.headers.get("X-HA-Url") or HA_URL,
        "ha_token": request.headers.get("X-HA-Token") or HA_TOKEN,
        "ha_agent": (request.headers.get("X-HA-Agent") or "").strip(),
        # HA 多轮上下文（2026-10-13）：APK 连续对话期间透传固定 conversation_id，
        # HA 官方支持按此 id 延续对话（否则每轮都是新会话，"再来一首"无上文）
        "conv_id": (request.headers.get("X-Conversation-Id") or "").strip(),
        # AI 大模型直调（2026-10-14 汪Sir 定：面板启用时优先，HA 备用）。
        # 网关自管多轮历史（按 conversation_id 分会话，最近 6 轮），回复去 Markdown 供 TTS
        "ai_enabled": (request.headers.get("X-AI-Enabled") or "") == "1",
        "ai_base": (request.headers.get("X-AI-Base-Url") or "").strip(),
        "ai_key": (request.headers.get("X-AI-Api-Key") or "").strip(),
        "ai_model": (request.headers.get("X-AI-Model") or "").strip(),
        "bk_base": (request.headers.get("X-AI-Backup-Base-Url") or "").strip(),
        "bk_key": (request.headers.get("X-AI-Backup-Api-Key") or "").strip(),
        "bk_model": (request.headers.get("X-AI-Backup-Model") or "").strip(),
        # 连续音频管道（2026-10-25 装测修正）：端侧透传所选引擎/音色，
        # 引擎锁 xf 时不开管道（管道仅 Edge），端侧自动回落逐句模式
        "tts_engine": (request.headers.get("X-TTS-Engine") or "").strip(),
        "edge_voice": request.headers.get("X-Edge-Voice") or "",
    }


def _ai_ok(h: dict) -> bool:
    ok = h["ai_enabled"] and h["ai_base"] and h["ai_key"] and h["ai_model"]
    if h["ai_enabled"] and not ok:
        log.warning("ai enabled but base/key/model incomplete, skip ai")
    return ok


async def _ai_hop(text: str, h: dict) -> dict:
    # 主 10s + 备胎 6s，外层 17s（2026-10-25 预算收敛 P0-5：原 14/8/24s 会
    # 把端侧 /nlu 25s 读超时顶满，/tts 无预算可用）
    reply = await asyncio.wait_for(
        _ai_chat(text, h["conv_id"] or "ai-default", h["ai_base"], h["ai_key"], h["ai_model"],
                 bk_base=h["bk_base"], bk_key=h["bk_key"], bk_model=h["bk_model"]),
        timeout=17.0)
    return {"type": "reply", "text": reply, "source": "ai",
            "conversation_id": h["conv_id"] or "ai-default"}


async def _ha_first_hop(text: str, conv_id: str, ha_url: str, ha_token: str):
    """HA 原生代理一跳（不带 agent_id）：毫秒级命中设备控制/本地意图。
    response_type 区分：action_done（设备控制，不进连续对话）/ query_done（问答，进连续对话）。
    miss/网络错误返回 None（2026-10-25 起记录日志，不再静默吞）。"""
    try:
        async with httpx.AsyncClient(timeout=HA_TIMEOUT) as c:
            body = {"text": text, "language": "zh-CN"}
            if conv_id:
                body["conversation_id"] = conv_id
            resp = await c.post(
                f"{ha_url.rstrip('/')}/api/conversation/process",
                headers={"Authorization": f"Bearer {ha_token}",
                         "Content-Type": "application/json"},
                json=body)
            obj = resp.json()
            rt = obj.get("response", {}).get("response_type", "")
            if rt != "error":
                speech = (obj.get("response", {}).get("speech", {})
                          .get("plain", {}).get("speech", ""))
                if speech:
                    typ = "action" if rt == "action_done" else "reply"
                    return {"type": typ, "text": speech, "source": "ha",
                            "conversation_id": obj.get("conversation_id", conv_id)}
    except Exception as e:
        log.warning("ha first hop failed: %s: %s", type(e).__name__, e)
    return None


async def _ha_llm_hop(text: str, h: dict) -> dict:
    """③ 第二跳：LLM 大模型代理（自动发现/面板指定），开放问题兜底如"李白的诗"。"""
    if not (h["ha_url"] and h["ha_token"]):
        return {"type": "none"}
    try:
        async with httpx.AsyncClient(timeout=HA_TIMEOUT) as c:
            agent_id = await _ha_agent_id(c, h["ha_url"], h["ha_agent"], h["ha_token"])
            if agent_id:
                body2 = {"text": text, "language": "zh-CN", "agent_id": agent_id}
                if h["conv_id"]:
                    body2["conversation_id"] = h["conv_id"]
                resp = await c.post(
                    f"{h['ha_url'].rstrip('/')}/api/conversation/process",
                    headers={"Authorization": f"Bearer {h['ha_token']}",
                             "Content-Type": "application/json"},
                    json=body2)
                obj = resp.json()
                if obj.get("response", {}).get("response_type") != "error":
                    speech = (obj.get("response", {}).get("speech", {})
                              .get("plain", {}).get("speech", ""))
                    if speech:
                        return {"type": "reply", "text": speech, "source": "ha",
                                "conversation_id": obj.get("conversation_id", h["conv_id"])}
    except Exception as e:
        # 超时/不可用 → 降级为 none，绝不让 R1 等秒级响应
        log.warning("ha llm hop failed: %s: %s", type(e).__name__, e)
    return {"type": "none"}


async def _nlu_process(text: str, request: Request):
    """/nlu 主体（激活校验与耗时打点在外层端点做）。

    优先级（2026-10-25 延迟方案 P0-7 重排）：
    ① 规则引擎（毫秒）→ ② AI 直调 ∥ HA 第一跳（原生代理）并发竞速，先出有效
    结果者胜——HA 原生命令毫秒级不再被 AI 慢回复拖住，AI miss 时 HA 兜底仍生效
    → ③ 双双 miss 才落 HA 第二跳（LLM 大模型代理）→ none。"""
    r = _match_rule(text)
    if r:
        r["source"] = "rule"
        return r
    h = _nlu_headers(request)
    hops = {}
    if _ai_ok(h):
        hops[asyncio.ensure_future(_ai_hop(text, h))] = "ai"
    if h["ha_url"] and h["ha_token"] and not _is_meta_question(text):
        hops[asyncio.ensure_future(
            _ha_first_hop(text, h["conv_id"], h["ha_url"], h["ha_token"]))] = "ha"
    pending = set(hops)
    while pending:
        done, pending = await asyncio.wait(pending, return_when=asyncio.FIRST_COMPLETED)
        for t in done:
            try:
                res = t.result()
            except asyncio.CancelledError:
                continue
            except Exception as e:
                log.warning("%s hop failed: %s: %s", hops[t], type(e).__name__, e)
                continue
            if res:
                for p in pending:
                    p.cancel()
                return res
    return await _ha_llm_hop(text, h)


@app.post("/nlu")
async def nlu(text: str, request: Request):
    t0 = time.monotonic()
    res = await _nlu_process(text, request)
    # null 防御（2026-10-31 实锤："明天天气"GLM 失败 → 全路径 miss → null JSON →
    # 端侧播兜底文案后连续对话状态异常）：miss 时返回固定回复而非 null
    if res is None:
        log.warning("nlu all paths miss, return fallback reply for %r", text[:32])
        res = {"type": "reply", "text": "这个问题把我难住了，换个问法试试", "source": "ai"}
    # P0-8 打点：每请求 source+耗时（"回复慢"排查的基础数据）
    log.info("nlu done: source=%s %dms text=%r",
             res.get("source", res.get("type", "?")),
             int((time.monotonic() - t0) * 1000), text[:32])
    return res


# ---------------- P1-2：/nlu_stream SSE（AI 流式分句 + HA 第一跳竞速） ----------------

_SENT_PUNCT = re.compile(r"[^。！？；!?;\n\r]*[。！？；!?;\n\r]+")
# 首句快速出声（2026-10-25 装测）：首个切分点等到句号太晚（整行 7-8s LLM+合成），
# 逗号即可先开口——仅首句启用，正文仍按句切分保韵律
_SENT_PUNCT_EARLY = re.compile(r"[^。！？；!?;，,\n\r]*[。！？；!?;，,\n\r]+")
AI_STREAM_TOTAL_S = 22.0   # 流式整体预算（> 非流式 17s：首句先行，总时长放宽一点点）


def _drain_sentences(buf: str, min_len: int = 6, early: bool = False):
    """从累计缓冲取出完整句（含结尾标点），返回 (句子列表, 剩余尾巴)。
    过短碎片并入上一句，避免"嗯。""类半句单独触发一次 TTS。
    early=True 时逗号也算切分点（首句快速出声用）。"""
    pat = _SENT_PUNCT_EARLY if early else _SENT_PUNCT
    out, pos = [], 0
    for m in pat.finditer(buf):
        seg = buf[pos:m.end()].strip()
        pos = m.end()
        if not seg:
            continue
        if out and len(seg) < min_len:
            out[-1] += seg
        else:
            out.append(seg)
    return out, buf[pos:].strip()


async def _ai_chat_stream(text: str, h: dict):
    """AI 大模型直调流式版（P1-2，2026-10-25）：按句产出（已去 Markdown）。
    - 历史与 _ai_chat 同一份（_ai_hist，按 conv_id 自管）
    - 主模型流式失败且一句未出 → 备胎整段兜底（yield 一整句）
    - 中途失败 → 以已出内容收尾（端侧播已到的句子）
    - 彻底失败 → 回滚 user 消息并 raise（由 /nlu_stream 落 result/none）"""
    conv_id = h["conv_id"] or "ai-default"
    hist = _ai_hist(conv_id)
    hist.append({"role": "user", "content": text})
    msgs = hist if len(hist) <= 2 else hist[:1] + hist[-(AI_HISTORY_MAX_ROUNDS * 2):]
    produced: list[str] = []
    try:
        async with httpx.AsyncClient(timeout=httpx.Timeout(17.0, connect=4.0)) as c:
            async with c.stream("POST", _norm_chat_url(h["ai_base"]),
                                headers={"Authorization": f"Bearer {h['ai_key']}",
                                         "Content-Type": "application/json"},
                                json={"model": h["ai_model"], "messages": msgs,
                                      "temperature": 0.7, "stream": True}) as resp:
                if resp.status_code != 200:
                    raise RuntimeError(f"ai http {resp.status_code}")
                buf = ""
                first_out = False   # 首句前逗号也算切分点（快速出声），首句后回到句号切分保韵律
                async for line in resp.aiter_lines():
                    if not line.startswith("data:"):
                        continue
                    payload = line[5:].strip()
                    if payload == "[DONE]":
                        break
                    try:
                        obj = json.loads(payload)
                    except ValueError:
                        continue
                    delta = (obj.get("choices") or [{}])[0].get("delta", {}).get("content") or ""
                    if not delta:
                        continue
                    buf = _clean_md(buf + delta)
                    sents, buf = _drain_sentences(buf, early=not first_out)
                    for s in sents:
                        first_out = True
                        produced.append(s)
                        yield s
                tail = buf.strip()
                if tail:
                    produced.append(tail)
                    yield tail
        hist.append({"role": "assistant", "content": "".join(produced)})
    except Exception as e:
        if produced:
            hist.append({"role": "assistant", "content": "".join(produced)})
            log.warning("ai stream interrupted (%r), %d sentence(s) kept", e, len(produced))
            return
        if h["bk_base"] and h["bk_key"] and h["bk_model"]:
            log.warning("ai stream failed before first sentence (%r), backup model", e)
            try:
                reply = await _ai_request(msgs, h["bk_base"], h["bk_key"], h["bk_model"],
                                          timeout_s=6.0)
                hist.append({"role": "assistant", "content": reply})
                yield reply
                return
            except Exception as e2:
                log.warning("ai backup model failed: %r", e2)
        hist.pop()  # 回滚 user，下次重试不残留悬空上下文
        raise


async def _aclose_ai(agen, nxt):
    """安全收尾 AI 流式生成器：先取消未决的 __anext__ 任务并等它退出，
    再 aclose 生成器（直接 aclose 会撞上 anext 任务还占着生成器帧的 asyncio 限制）。"""
    try:
        if not nxt.done():
            nxt.cancel()
            await nxt
    except BaseException:
        pass
    try:
        await agen.aclose()
    except Exception:
        pass


@app.post("/nlu_stream")
async def nlu_stream(text: str, request: Request):
    """/nlu 的流式版（P1-2，2026-10-25）。SSE 事件协议：
      event: result   data: {与 /nlu 完全一致的 JSON}   ← 规则/HA 命中/动作/none
      event: sentence data: {"text": "..."}             ← AI 流式分句，端侧逐句 TTS
      event: done     data: {"source", "conversation_id"}
    与 /nlu 等价的优先级语义：规则 → HA 第一跳 ∥ AI 流式（HA 先到且 AI 尚无句子
    产出则 HA 胜）→ done/none。旧版 APK 不调此端点；新版失败回落 /nlu。
    result 带 stream_error=1 时表示网关内部异常，端侧应回落 /nlu 重试。"""
    t0 = time.monotonic()

    async def ev(name: str, obj) -> str:
        return f"event: {name}\ndata: {json.dumps(obj, ensure_ascii=False)}\n\n"

    async def _gen():
        pipe_q = None   # 连续音频管道（见 AI 分支注释）
        try:
            r = _match_rule(text)
            if r:
                r["source"] = "rule"
                yield await ev("result", r)
                return
            h = _nlu_headers(request)
            ha_task = None
            if h["ha_url"] and h["ha_token"] and not _is_meta_question(text):
                ha_task = asyncio.ensure_future(
                    _ha_first_hop(text, h["conv_id"], h["ha_url"], h["ha_token"]))
            deadline = time.monotonic() + AI_STREAM_TOTAL_S
            sentences = 0
            if _ai_ok(h):
                # 连续音频管道（2026-10-25 装测修正）：端侧逐句 /tts 往返造成
                # "每句 2.5~4.7s 停顿"（行路难实测整首 54s）。改为网关侧把每句
                # Edge 合成追加进同一句柄队列，端侧一段连续流播完整句群——
                # 合成在上一句播放期间提前完成，句间零停顿。仅 Edge 引擎开管道
                # （引擎锁 xf 走端侧逐句）；端侧起播失败亦自动回落逐句模式。
                if h["tts_engine"] != "xf":
                    pipe_q = asyncio.Queue(maxsize=512)
                    pipe_id = secrets.token_urlsafe(16)
                    _TTS_STREAMS[pipe_id] = {"q": pipe_q, "task": None, "ts": time.monotonic()}
                    yield await ev("tts", {"id": pipe_id})
                agen = _ai_chat_stream(text, h)
                nxt = asyncio.ensure_future(agen.__anext__())
                while True:
                    remain = deadline - time.monotonic()
                    if remain <= 0:
                        break
                    tasks = {nxt}
                    if ha_task is not None and not ha_task.done():
                        tasks.add(ha_task)
                    done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED,
                                                 timeout=remain)
                    if ha_task is not None and ha_task in done:
                        res = ha_task.result()  # _ha_first_hop 内部不抛
                        ha_task = None
                        if res and sentences == 0:
                            # HA 原生命令先到（毫秒级常态）→ 放弃 AI 流式
                            await _aclose_ai(agen, nxt)
                            yield await ev("result", res)
                            return
                        continue  # HA miss/迟到 → 继续等 AI
                    if nxt in done:
                        try:
                            s = nxt.result()
                        except StopAsyncIteration:
                            break
                        except Exception as e:
                            log.warning("nlu_stream ai failed after %d sentence(s): %s", sentences, e)
                            break
                        sentences += 1
                        if sentences == 1:
                            # P0-8 延伸打点：首句 = "说完→出声"里 LLM 侧的净耗时
                            log.info("nlu_stream first sentence %dms: %r",
                                     int((time.monotonic() - t0) * 1000), s[:24])
                        yield await ev("sentence", {"text": s})
                        if pipe_q is not None:
                            # 本句音频追加进管道（合成 1.7~6.9s 波动，与播放并行；
                            # 缓存命中则零合成直接入队）
                            ckey = _tts_cache_key(h["edge_voice"], s)
                            cached = _tts_cache_get(ckey)
                            if cached is not None:
                                log.info("pipe synth cache hit %dB %r", len(cached), s[:24])
                                await pipe_q.put(cached)
                            else:
                                ts0 = time.monotonic()
                                n = 0
                                buf = bytearray()
                                try:
                                    async for ch in _edge_tts_chunks(s, h["edge_voice"]):
                                        await pipe_q.put(ch)
                                        buf += ch
                                        n += len(ch)
                                except Exception as e:
                                    log.warning("pipe synth failed, sentence audio partial: %r", e)
                                else:
                                    if n > 0:
                                        _tts_cache_put(ckey, bytes(buf))   # 仅完整合成入缓存
                                log.info("pipe synth: %dms %dB %r",
                                         int((time.monotonic() - ts0) * 1000), n, s[:24])
                        nxt = asyncio.ensure_future(agen.__anext__())
                if ha_task is not None and not ha_task.done():
                    ha_task.cancel()
                await _aclose_ai(agen, nxt)
                if sentences:
                    yield await ev("done", {"source": "ai",
                                            "conversation_id": h["conv_id"] or "ai-default"})
                    return
            if ha_task is not None:
                try:
                    res = await asyncio.wait_for(ha_task, timeout=max(0.5, deadline - time.monotonic()))
                except Exception:
                    res = None
                if res:
                    yield await ev("result", res)
                    return
            yield await ev("result", {"type": "none"})
        except Exception as e:
            log.warning("nlu_stream error: %s: %s", type(e).__name__, e)
            yield await ev("result", {"type": "none", "stream_error": 1})
        finally:
            if pipe_q is not None:
                # 句柄音频终结（done/异常/HA 抢答/预算耗尽全覆盖）；
                # put_nowait：QueueFull（客户端未消费）时靠消费端 120s 超时兜底
                try:
                    pipe_q.put_nowait(None)
                except Exception:
                    pass

    try:
        # P0-8 打点：流式端点开启即记录（总耗时随事件产出，由端侧 latency 锚覆盖）
        log.info("nlu stream open: text=%r", text[:32])
        return StreamingResponse(_gen(), media_type="text/event-stream")
    finally:
        pass


# ---------------- P1-1：/tts_request + /tts_stream 流式 TTS ----------------
# POST /tts_request?text=（带激活头）→ {"id": 句柄}；GET /tts_stream?id=（MediaPlayer
# 不支持自定义请求头，句柄即能力令牌：随机 128bit、单次使用、5 分钟过期）。
# Edge-TTS 内部本就是分块产出，网关边收边透传（chunked）——端侧首声 = Edge 首包，
# 长回答不再"全量合成+全量下载完才出声"。端侧失败自动回落整段 POST /tts（零回归）。

_TTS_STREAMS: dict = {}   # id -> {"q": Queue, "task": Task, "ts": monotonic}

# ---------------- 句级 TTS 缓存（2026-10-25 网关日志驱动） ----------------
# Edge 逐句合成 1.7~6.9s 波动且与文本长度无关（服务端排队），是首声的最大
# 不确定项；诗词回复跨会话高度重复（琵琶行当晚三刷）。句级缓存：重复内容
# 零合成直接出声；/tts 的固定提示语（"好的，已退出对话…"）同样受益。
_TTS_SENT_CACHE: dict = {}          # key -> (last_used monotonic, mp3 bytes)
_TTS_SENT_CACHE_MAX = 300           # ~300 × 20KB ≈ 6MB


def _tts_cache_key(voice: str, text: str) -> str:
    return hashlib.sha1(((voice or EDGE_VOICE) + "|" + text).encode("utf-8")).hexdigest()


def _tts_cache_get(key: str):
    v = _TTS_SENT_CACHE.get(key)
    if v is not None:
        _TTS_SENT_CACHE[key] = (time.monotonic(), v[1])   # LRU touch
        return v[1]
    return None


def _tts_cache_put(key: str, data: bytes):
    if len(_TTS_SENT_CACHE) >= _TTS_SENT_CACHE_MAX:
        _TTS_SENT_CACHE.pop(min(_TTS_SENT_CACHE, key=lambda k: _TTS_SENT_CACHE[k][0]), None)
    _TTS_SENT_CACHE[key] = (time.monotonic(), data)


@app.post("/tts_request")
async def tts_request(text: str, request: Request):
    # 流式仅支持 Edge 主力；引擎锁定 xf 时回 503，端侧自动走旧版整段 /tts
    if (request.headers.get("X-TTS-Engine", "") or "").strip() == "xf":
        return JSONResponse({"error": "xf engine not supported in stream mode"}, status_code=503)
    q: asyncio.Queue = asyncio.Queue(maxsize=256)
    sid = secrets.token_urlsafe(16)

    async def _produce():
        try:
            com = edge_tts.Communicate(text, voice=request.headers.get("X-Edge-Voice", "") or EDGE_VOICE)
            async for chunk in com.stream():
                if chunk["type"] == "audio":
                    await q.put(chunk["data"])
        except Exception as e:
            # 2026-11-10（P1-2）：Edge 失败（429/超时等）时流式路径降级讯飞，与 /tts
            # 全量路径同源逻辑——讯飞凭据从请求头透传（X-XF-*），全量合成后整段
            # yield（消费方仍是合法 mp3 流，端侧 MediaPlayer 正常播），免去端侧
            # "10 秒起播超时→改走全量 /tts"的 5-10 秒额外等待
            st = getattr(e, "status", None)   # WSServerHandshakeError.status → 429 等
            reason = ("%s status=%s" % (type(e).__name__, st) if st is not None
                      else type(e).__name__)[:80]
            app_id = request.headers.get("X-XF-AppID", "")
            api_key = request.headers.get("X-XF-ApiKey", "")
            api_secret = request.headers.get("X-XF-ApiSecret", "")
            if app_id and api_key and api_secret:
                try:
                    mp3 = await _xf_tts(text, app_id, api_key, api_secret,
                                        request.headers.get("X-XF-Voice", ""))
                    await q.put(mp3)
                    log.warning("tts stream fallback to xfyun (edge failed: %s)", reason)
                except Exception as e2:
                    log.warning("tts stream xfyun fallback failed (%s), serve 0B",
                                type(e2).__name__)
            else:
                log.warning("tts stream edge failed, no xfyun creds, serve 0B (%s)", reason)
        finally:
            try:
                await q.put(None)  # EOF 哨兵
            except Exception:
                pass

    task = asyncio.ensure_future(_produce())
    _TTS_STREAMS[sid] = {"q": q, "task": task, "ts": time.monotonic()}
    # 过期句柄清理（5 分钟 TTL，未消费的取消生产任务防泄漏）
    now = time.monotonic()
    for k in list(_TTS_STREAMS):
        st = _TTS_STREAMS[k]
        if now - st["ts"] > 300:
            _TTS_STREAMS.pop(k, None)
            task = st.get("task")
            if task is not None and not task.done():
                task.cancel()
    return {"id": sid, "engine": "edge"}


@app.get("/tts_stream")
async def tts_stream(id: str = ""):
    st = _TTS_STREAMS.pop(id, None)   # 句柄一次性：取走即失效
    if st is None:
        return JSONResponse({"error": "invalid or expired handle"}, status_code=404)

    async def gen():
        served = 0
        t0 = time.monotonic()
        try:
            while True:
                try:
                    chunk = await asyncio.wait_for(st["q"].get(), timeout=120.0)
                except asyncio.TimeoutError:
                    log.warning("tts stream consumer timeout (handle=%s...)", id[:8])
                    break
                if chunk is None:   # EOF：合成完成或生产失败（空流由端侧回落整段 /tts 兜底）
                    break
                served += len(chunk)
                yield chunk
        finally:
            log.info("tts stream served: %dB %dms",
                     served, int((time.monotonic() - t0) * 1000))
            task = st.get("task")
            if task is not None and not task.done():
                task.cancel()   # 客户端提前断开（播放中止）时回收生产任务

    return StreamingResponse(gen(), media_type="audio/mpeg")

# ---------------- 健康 ----------------

@app.get("/health")
async def health():
    ack_n = sum(1 for i in range(len(ACK_TEXTS)) if _ack_file(i).exists())
    # ha：配置合一后 HA 凭据由 APK 请求头透传（X-HA-*），health 无法预知，恒报 true 表示"按请求透传"
    return {"sf_asr": bool(SF_API_KEY), "ha": "via-request-headers",
            "ack_cached": ack_n, "fallback_cached": _fallback_file().exists()}
