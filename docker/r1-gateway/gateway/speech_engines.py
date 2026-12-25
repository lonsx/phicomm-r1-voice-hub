"""R1 Docker 语音网关多引擎 ASR / TTS 统一实现。

支持：
- ASR：豆包（火山引擎 SAUC WSS + Flash REST）、硅基流动（OpenAI 转录接口）、讯飞（IAT WSS）
  支持两种调度策略：
    * race     ：多路已启用引擎并发竞速，最快产出有效中文文本者胜，取消其余慢任务
    * priority ：严格按 asr_chain 主备优先级顺序依次尝试与故障转移
- TTS：豆包 V3 单向流式、微软 Edge-TTS（含分块流式）、讯飞在线语音 WSS
  严格按 tts_chain 优先级顺序尝试与故障转移，且每个引擎支持多组凭据/音色逗号主备轮转。
"""
import asyncio
import base64
import gzip
import hashlib
import hmac
import inspect
import json
import logging
import re
import time
import uuid
from email.utils import formatdate
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import quote

import aiohttp
import edge_tts
import httpx
import websockets

from config_store import pair_doubao_creds, pair_xf_creds, split_tokens
from doubao_free import (
    DoubaoNoSpeech,
    asr_doubao_ime as _raw_asr_doubao_ime,
    asr_doubao_ime_stream as _raw_asr_doubao_ime_stream,
    asr_doubao_web as _raw_asr_doubao_web,
    asr_doubao_web_stream as _raw_asr_doubao_web_stream,
    doubao_web_tts_chunks,
    load_web_session,
    tts_doubao_web,
)

log = logging.getLogger("gateway.speech")

DOUBAO_HOST = "openspeech.bytedance.com"
DOUBAO_SAUC_URL = f"wss://{DOUBAO_HOST}/api/v3/sauc/bigmodel"
DOUBAO_FLASH_URL = f"https://{DOUBAO_HOST}/api/v3/auc/bigmodel/recognize/flash"
DOUBAO_V3_TTS_URL = f"https://{DOUBAO_HOST}/api/v3/tts/unidirectional"

XF_IAT_HOST = "iat-api.xfyun.cn"
XF_IAT_PATH = "/v2/iat"
XF_TTS_HOST = "tts-api.xfyun.cn"
XF_TTS_PATH = "/v2/tts"

_MSG_FULL_CLIENT_REQ = 0x1
_MSG_AUDIO_ONLY_REQ = 0x2
_MSG_FULL_SERVER_RESP = 0x9
_MSG_ERROR_RESP = 0xF
_FLAG_NONE = 0x0
_FLAG_POS_SEQ = 0x1
_FLAG_LAST_NO_SEQ = 0x2
_SER_RAW = 0x0
_SER_JSON = 0x1
_COMP_NONE = 0x0
_COMP_GZIP = 0x1

_WS_HDR_PARAM = "additional_headers" if "additional_headers" in inspect.signature(websockets.connect).parameters else "extra_headers"

# 句级 TTS LRU 缓存（300 条 ≈ 6MB）
_TTS_SENT_CACHE: Dict[str, Tuple[float, bytes]] = {}
_TTS_SENT_CACHE_MAX = 300
_BG_CLEANUP: set = set()


class AsrNoSpeech(Exception):
    """引擎正常完成识别，但结果为空语音（不视为故障，不重试报错）。"""


def _ws_connect(url: str, headers: Optional[Dict[str, str]] = None, open_timeout: float = 8.0):
    kw: Dict[str, Any] = {"open_timeout": open_timeout}
    if headers:
        kw[_WS_HDR_PARAM] = headers
    return websockets.connect(url, **kw)


def strip_wav_header(wav: bytes) -> bytes:
    """剥掉 WAV/RIFF 头取 16kHz 裸 PCM（兼容扩展 RIFF chunk）。"""
    if len(wav) < 44 or wav[:4] != b"RIFF" or wav[8:12] != b"WAVE":
        return wav
    pos = 12
    while pos + 8 <= len(wav):
        cid = wav[pos:pos + 4]
        size = int.from_bytes(wav[pos + 4:pos + 8], "little")
        if cid == b"data":
            avail = max(0, min(size if size > 0 else len(wav) - (pos + 8), len(wav) - (pos + 8)))
            return wav[pos + 8:pos + 8 + avail]
        if size < 0:
            break
        pos += 8 + size + (size & 1)
    return wav[44:]


def wrap_pcm_wav(pcm: bytes, sample_rate: int = 16000) -> bytes:
    data_len = len(pcm)
    hdr = bytearray(44)
    hdr[0:4] = b"RIFF"
    hdr[4:8] = (36 + data_len).to_bytes(4, "little")
    hdr[8:16] = b"WAVEfmt "
    hdr[16:20] = (16).to_bytes(4, "little")
    hdr[20:22] = (1).to_bytes(2, "little")
    hdr[22:24] = (1).to_bytes(2, "little")
    hdr[24:28] = sample_rate.to_bytes(4, "little")
    hdr[28:32] = (sample_rate * 2).to_bytes(4, "little")
    hdr[32:34] = (2).to_bytes(2, "little")
    hdr[34:36] = (16).to_bytes(2, "little")
    hdr[36:40] = b"data"
    hdr[40:44] = data_len.to_bytes(4, "little")
    return bytes(hdr) + pcm


# ==================== 豆包 SAUC ASR & V3 TTS ====================

def _doubao_headers(app_id: str, token: str, resource_id: str, is_asr: bool) -> Dict[str, str]:
    hdr: Dict[str, str] = {}
    if app_id:
        hdr["X-Api-App-Key" if is_asr else "X-Api-App-Id"] = app_id
        hdr["X-Api-Access-Key"] = token
    else:
        hdr["X-Api-Key"] = token
    if resource_id:
        hdr["X-Api-Resource-Id"] = resource_id
    hdr["X-Api-Connect-Id"] = str(uuid.uuid4())
    return hdr


_SHARED_HTTP_CLIENT: Optional[httpx.AsyncClient] = None
_SHARED_EDGE_CONNECTOR: Any = None


def get_http_client() -> httpx.AsyncClient:
    """复用全局 httpx.AsyncClient 连接池，消除每次请求的 TCP/TLS 握手。"""
    global _SHARED_HTTP_CLIENT
    if _SHARED_HTTP_CLIENT is None or _SHARED_HTTP_CLIENT.is_closed:
        _SHARED_HTTP_CLIENT = httpx.AsyncClient(
            timeout=httpx.Timeout(12.0, connect=4.0),
            limits=httpx.Limits(max_connections=32, max_keepalive_connections=16),
        )
    return _SHARED_HTTP_CLIENT


def _make_shared_connector_cls():
    base = getattr(aiohttp, "TCPConnector", None)
    if base is None:
        return None

    class _SharedTcpConnector(base):
        """edge_tts 7.2.8 的 ClientSession 会在退出时关闭传入的 connector，这里覆写 close 防止复用连接池被提前关闭。"""
        async def close(self) -> None:  # type: ignore[override]
            return

        async def real_close(self) -> None:
            await super().close()

    return _SharedTcpConnector


def _get_edge_connector():
    global _SHARED_EDGE_CONNECTOR
    if _SHARED_EDGE_CONNECTOR is None or getattr(_SHARED_EDGE_CONNECTOR, "closed", False):
        cls = _make_shared_connector_cls()
        if cls is None:
            return None
        _SHARED_EDGE_CONNECTOR = cls(limit=16, ttl_dns_cache=300)
    return _SHARED_EDGE_CONNECTOR


async def close_shared_clients() -> None:
    global _SHARED_HTTP_CLIENT, _SHARED_EDGE_CONNECTOR
    c = _SHARED_HTTP_CLIENT
    _SHARED_HTTP_CLIENT = None
    if c is not None and not c.is_closed:
        try:
            await c.aclose()
        except Exception:
            pass
    conn = _SHARED_EDGE_CONNECTOR
    _SHARED_EDGE_CONNECTOR = None
    if conn is not None and not conn.closed:
        try:
            await conn.real_close()
        except Exception:
            pass


def _doubao_encode_frame(msg_type: int, flags: int, ser: int, comp: int, raw: bytes) -> bytes:
    body = gzip.compress(raw, compresslevel=1) if (comp == _COMP_GZIP and raw) else raw
    hdr = bytes([
        0x11,
        ((msg_type & 0x0F) << 4) | (flags & 0x0F),
        ((ser & 0x0F) << 4) | (comp & 0x0F),
        0x00,
    ])
    return hdr + len(body).to_bytes(4, "big") + body


def _doubao_parse_frame(frame: bytes) -> Tuple[int, bool, int, str]:
    if len(frame) < 4:
        raise RuntimeError("doubao binary frame truncated")
    hdr_len = max(4, (frame[0] & 0x0F) * 4)
    msg_type = (frame[1] >> 4) & 0x0F
    flags = frame[1] & 0x0F
    comp = frame[2] & 0x0F
    is_last = (flags & 0x02) != 0
    pos = hdr_len
    if msg_type == _MSG_ERROR_RESP:
        if pos + 8 > len(frame):
            raise RuntimeError("doubao error frame truncated")
        code = int.from_bytes(frame[pos:pos + 4], "big", signed=True)
        size = int.from_bytes(frame[pos + 4:pos + 8], "big")
        if size < 0 or pos + 8 + size > len(frame):
            raise RuntimeError("doubao error frame size invalid")
        sl = frame[pos + 8:pos + 8 + size]
        if comp == _COMP_GZIP and sl:
            sl = gzip.decompress(sl)
        return msg_type, True, code, sl.decode("utf-8", "replace")
    if msg_type == _MSG_FULL_SERVER_RESP:
        if flags & _FLAG_POS_SEQ:
            pos += 4
        if pos + 4 > len(frame):
            return msg_type, is_last, 0, ""
        size = int.from_bytes(frame[pos:pos + 4], "big")
        if size <= 0 or pos + 4 + size > len(frame):
            return msg_type, is_last, 0, ""
        sl = frame[pos + 4:pos + 4 + size]
        if comp == _COMP_GZIP and sl:
            sl = gzip.decompress(sl)
        return msg_type, is_last, 0, sl.decode("utf-8", "replace")
    return msg_type, is_last, 0, ""


def _doubao_extract_text(payload: str) -> str:
    s = (payload or "").strip()
    if not s.startswith("{"):
        return ""
    try:
        obj = json.loads(s)
        t = ((obj.get("result") or {}).get("text") or "").strip()
        if t:
            return t
        return (((obj.get("payload_msg") or {}).get("result") or {}).get("text") or "").strip()
    except Exception:
        return ""


async def _doubao_asr_once(wav_bytes: bytes, app_id: str, token: str,
                           resource_id: str, timeout_s: float,
                           stream: bool = True) -> str:
    pcm = strip_wav_header(wav_bytes)
    if "auc_turbo" in resource_id:
        wav = wav_bytes if wav_bytes[:4] == b"RIFF" else wrap_pcm_wav(pcm)
        hdr = _doubao_headers(app_id, token, resource_id, is_asr=False)
        hdr["Content-Type"] = "application/json; charset=UTF-8"
        hdr["X-Api-Sequence"] = "-1"
        body = {
            "user": {"uid": "r1_gateway"},
            "audio": {"data": base64.b64encode(wav).decode("ascii")},
            "request": {"model_name": "bigmodel"},
        }
        c = get_http_client()
        resp = await c.post(DOUBAO_FLASH_URL, headers=hdr, json=body, timeout=timeout_s)
        if resp.status_code != 200:
            raise RuntimeError(f"doubao flash http {resp.status_code}: {resp.text[:160]}")
        text = _doubao_extract_text(resp.text)
        if not text:
            raise AsrNoSpeech("doubao flash empty text")
        return text

    req_json = json.dumps({
        "user": {"uid": "r1_gateway"},
        "audio": {"format": "pcm", "codec": "raw", "rate": 16000, "bits": 16, "channel": 1},
        "request": {"model_name": "bigmodel", "enable_itn": True, "enable_punc": True},
    }, ensure_ascii=False).encode("utf-8")

    hdr = _doubao_headers(app_id, token, resource_id, is_asr=True)

    async def _run() -> str:
        async with _ws_connect(DOUBAO_SAUC_URL, headers=hdr, open_timeout=min(timeout_s, 6.0)) as ws:
            await ws.send(_doubao_encode_frame(_MSG_FULL_CLIENT_REQ, _FLAG_NONE, _SER_JSON, _COMP_GZIP, req_json))
            if not pcm:
                await ws.send(_doubao_encode_frame(_MSG_AUDIO_ONLY_REQ, _FLAG_LAST_NO_SEQ, _SER_RAW, _COMP_NONE, b""))
            elif not stream:
                await ws.send(_doubao_encode_frame(_MSG_AUDIO_ONLY_REQ, _FLAG_LAST_NO_SEQ, _SER_RAW, _COMP_GZIP, pcm))
            else:
                off = 0
                while off < len(pcm):
                    chunk = pcm[off:off + 6400]
                    off += len(chunk)
                    last = off >= len(pcm)
                    await ws.send(_doubao_encode_frame(
                        _MSG_AUDIO_ONLY_REQ,
                        _FLAG_LAST_NO_SEQ if last else _FLAG_NONE,
                        _SER_RAW, _COMP_GZIP, chunk))
            best = ""
            while True:
                raw = await asyncio.wait_for(ws.recv(), timeout=timeout_s)
                if isinstance(raw, str):
                    raw = raw.encode("utf-8")
                mtype, is_last, code, payload = _doubao_parse_frame(raw)
                if mtype == _MSG_ERROR_RESP:
                    raise RuntimeError(f"doubao asr error {code}: {payload}")
                t = _doubao_extract_text(payload)
                if t:
                    best = t
                if is_last:
                    if not best:
                        raise AsrNoSpeech("doubao sauc empty text")
                    return best
    return await asyncio.wait_for(_run(), timeout=timeout_s + max(2.0, len(pcm) / 32000.0))


async def asr_doubao_stream(pcm_queue: asyncio.Queue, cfg: Dict[str, Any]) -> str:
    """豆包火山引擎 SAUC WSS 端到端实时流式 ASR。"""
    creds = pair_doubao_creds(cfg, for_tts=False)
    if not creds:
        raise RuntimeError("doubao not configured")
    resources = split_tokens(cfg.get("doubao_asr_resource")) or ["volc.seedasr.sauc.duration"]
    res = resources[0]
    if "auc_turbo" in res:
        raise RuntimeError("doubao auc_turbo does not support live streaming")
    aid, tk = creds[0]
    timeout_s = float(cfg.get("asr_timeout_s", 5.0))
    req_json = json.dumps({
        "user": {"uid": "r1_gateway"},
        "audio": {"format": "pcm", "codec": "raw", "rate": 16000, "bits": 16, "channel": 1},
        "request": {"model_name": "bigmodel", "enable_itn": True, "enable_punc": True},
    }, ensure_ascii=False).encode("utf-8")
    hdr = _doubao_headers(aid, tk, res, is_asr=True)

    async with _ws_connect(DOUBAO_SAUC_URL, headers=hdr, open_timeout=min(timeout_s, 6.0)) as ws:
        await ws.send(_doubao_encode_frame(_MSG_FULL_CLIENT_REQ, _FLAG_NONE, _SER_JSON, _COMP_GZIP, req_json))
        send_done = asyncio.Event()

        async def _send() -> None:
            try:
                while True:
                    chunk = await pcm_queue.get()
                    if chunk is None:
                        await ws.send(_doubao_encode_frame(_MSG_AUDIO_ONLY_REQ, _FLAG_LAST_NO_SEQ, _SER_RAW, _COMP_NONE, b""))
                        break
                    if chunk:
                        for off in range(0, len(chunk), 6400):
                            await ws.send(_doubao_encode_frame(
                                _MSG_AUDIO_ONLY_REQ, _FLAG_NONE, _SER_RAW, _COMP_GZIP, chunk[off:off + 6400]
                            ))
            finally:
                send_done.set()

        async def _recv() -> str:
            best = ""
            while True:
                wait_t = timeout_s if send_done.is_set() else 35.0
                raw = await asyncio.wait_for(ws.recv(), timeout=wait_t)
                if isinstance(raw, str):
                    raw = raw.encode("utf-8")
                mtype, is_last, code, payload = _doubao_parse_frame(raw)
                if mtype == _MSG_ERROR_RESP:
                    raise RuntimeError(f"doubao asr error {code}: {payload}")
                t = _doubao_extract_text(payload)
                if t:
                    best = t
                if is_last:
                    if not best:
                        raise AsrNoSpeech("doubao sauc stream empty text")
                    return best

        send_task = asyncio.create_task(_send())
        try:
            return await _recv()
        finally:
            send_task.cancel()
            await asyncio.gather(send_task, return_exceptions=True)


async def asr_doubao(wav_bytes: bytes, cfg: Dict[str, Any]) -> str:
    creds = pair_doubao_creds(cfg, for_tts=False)
    if not creds:
        raise RuntimeError("doubao not configured")
    resources = split_tokens(cfg.get("doubao_asr_resource")) or ["volc.seedasr.sauc.duration"]
    timeout_s = float(cfg.get("asr_timeout_s", 5.0))
    use_stream = bool(cfg.get("doubao_asr_stream", True))
    last_err: Exception = RuntimeError("doubao asr failed")
    for aid, tk in creds:
        for res in resources:
            try:
                return await _doubao_asr_once(wav_bytes, aid, tk, res, timeout_s, stream=use_stream)
            except AsrNoSpeech:
                raise
            except Exception as e:
                last_err = e
                low = str(e).lower()
                if res == "volc.seedasr.sauc.duration" and "volc.bigasr.sauc.duration" not in resources and any(
                        k in low for k in ("resource", "permission", "auth", "403", "450000")):
                    try:
                        return await _doubao_asr_once(wav_bytes, aid, tk, "volc.bigasr.sauc.duration", timeout_s, stream=use_stream)
                    except AsrNoSpeech:
                        raise
                    except Exception as e2:
                        last_err = e2
    raise last_err


def infer_doubao_tts_resource(voice: str, explicit_res: str = "") -> str:
    v = (voice or "").strip().lower()
    exp = (explicit_res or "").strip()
    looks_v1 = "_mars_" in v or "_moon_" in v or v.endswith("_streaming")
    if exp:
        if exp == "seed-tts-2.0" and looks_v1:
            return "seed-tts-1.0"
        if exp == "seed-tts-1.0" and ("_uranus_" in v or "_saturn_" in v):
            return "seed-tts-2.0"
        return exp
    return "seed-tts-1.0" if looks_v1 else "seed-tts-2.0"


async def doubao_tts_chunks(text: str, cfg: Dict[str, Any], voice_override: str = ""):
    """流式产出豆包大模型 V3 TTS MP3 分块（基于 NDJSON 逐行解码）。"""
    creds = pair_doubao_creds(cfg, for_tts=True)
    if not creds:
        raise RuntimeError("doubao tts not configured")
    voices = split_tokens(voice_override) or split_tokens(cfg.get("doubao_voice")) or ["zh_female_vv_uranus_bigtts"]
    exp_res = str(cfg.get("doubao_tts_resource") or "").strip()
    timeout_s = max(6.0, float(cfg.get("tts_timeout_s", 8.0)))
    last_err: Exception = RuntimeError("doubao tts failed")
    c = get_http_client()
    for aid, tk in creds:
        for spk in voices:
            rid = infer_doubao_tts_resource(spk, exp_res)
            tried_rids = [rid]
            if not exp_res and rid == "seed-tts-2.0":
                tried_rids.append("seed-tts-1.0")
            for use_rid in tried_rids:
                got_audio = False
                try:
                    hdr = _doubao_headers(aid, tk, use_rid, is_asr=False)
                    hdr["Content-Type"] = "application/json; charset=UTF-8"
                    body = {
                        "user": {"uid": "r1_gateway"},
                        "req_params": {
                            "text": text,
                            "speaker": spk,
                            "audio_params": {"format": "mp3", "sample_rate": 24000},
                        },
                    }
                    async with c.stream("POST", DOUBAO_V3_TTS_URL, headers=hdr, json=body, timeout=timeout_s) as resp:
                        if resp.status_code != 200:
                            err_body = (await resp.aread()).decode("utf-8", "replace")
                            raise RuntimeError(f"doubao tts http {resp.status_code}: {err_body[:160]}")
                        async for line in resp.aiter_lines():
                            ln = line.strip()
                            if not ln.startswith("{"):
                                continue
                            jo = json.loads(ln)
                            code = jo.get("code", 0)
                            if code not in (0, 20000000):
                                raise RuntimeError(f"doubao tts err {code}: {jo.get('message', '')}")
                            d = jo.get("data")
                            if d and d != "null":
                                chunk = base64.b64decode(d)
                                if chunk:
                                    got_audio = True
                                    yield chunk
                    if got_audio:
                        return
                    last_err = RuntimeError("doubao tts empty audio")
                except Exception as e:
                    if got_audio:
                        raise RuntimeError(f"doubao tts interrupted mid-stream: {e}") from e
                    last_err = e
    raise last_err


async def tts_doubao(text: str, cfg: Dict[str, Any], voice_override: str = "") -> bytes:
    buf = bytearray()
    async for ch in doubao_tts_chunks(text, cfg, voice_override=voice_override):
        buf += ch
    if len(buf) < 64:
        raise RuntimeError("doubao tts empty audio")
    return bytes(buf)


# ==================== 硅基流动 ASR ====================

async def asr_siliconflow(wav_bytes: bytes, cfg: Dict[str, Any]) -> str:
    keys = split_tokens(cfg.get("sf_api_key"))
    if not keys:
        raise RuntimeError("siliconflow api key not configured")
    models = split_tokens(cfg.get("sf_asr_model")) or ["FunAudioLLM/SenseVoiceSmall"]
    base = str(cfg.get("sf_base_url") or "https://api.siliconflow.cn").strip().rstrip("/")
    url = f"{base}/audio/transcriptions" if base.endswith("/v1") else f"{base}/v1/audio/transcriptions"
    timeout_s = float(cfg.get("asr_timeout_s", 5.0))
    last_err: Exception = RuntimeError("siliconflow asr failed")

    c = get_http_client()
    req_to = httpx.Timeout(timeout_s, connect=3.0)
    for key in keys:
        for model in models:
            for attempt in (1, 2):
                try:
                    resp = await c.post(
                        url,
                        headers={"Authorization": f"Bearer {key}"},
                        files={"file": ("r1.wav", wav_bytes, "audio/wav")},
                        data={"model": model},
                        timeout=req_to,
                    )
                    if resp.status_code != 200:
                        raise RuntimeError(f"sf http {resp.status_code}: {resp.text[:160]}")
                    text = (resp.json().get("text") or "").strip()
                    if not text:
                        raise AsrNoSpeech("sf empty text")
                    return text
                except AsrNoSpeech:
                    raise
                except (httpx.ConnectError, httpx.ConnectTimeout) as e:
                    last_err = e
                    if attempt == 2:
                        break
                except Exception as e:
                    last_err = e
                    break
    raise last_err


# ==================== 讯飞 IAT ASR & TTS ====================

def _xf_auth_url(host: str, path: str, api_key: str, api_secret: str) -> str:
    date = formatdate(usegmt=True)
    origin = f"host: {host}\ndate: {date}\nGET {path} HTTP/1.1"
    sig = base64.b64encode(
        hmac.new(api_secret.encode("utf-8"), origin.encode("utf-8"), hashlib.sha256).digest()
    ).decode("ascii")
    auth_origin = f'api_key="{api_key}",algorithm="hmac-sha256",headers="host date request-line",signature="{sig}"'
    auth = base64.b64encode(auth_origin.encode("utf-8")).decode("ascii")
    return f"wss://{host}{path}?authorization={quote(auth)}&date={quote(date)}&host={quote(host)}"


async def _xf_iat_once(wav_bytes: bytes, app_id: str, api_key: str, api_secret: str,
                       timeout_s: float, pace_s: float, stream: bool = True) -> str:
    pcm = strip_wav_header(wav_bytes)

    async def _run() -> str:
        async with _ws_connect(_xf_auth_url(XF_IAT_HOST, XF_IAT_PATH, api_key, api_secret),
                               open_timeout=min(timeout_s, 6.0)) as ws:
            def frame(st: int, chunk: bytes) -> str:
                return json.dumps({
                    "common": {"app_id": app_id},
                    "business": {"language": "zh_cn", "domain": "iat", "accent": "mandarin",
                                 "vad_eos": 3000, "ptt": 1, "nunum": 1},
                    "data": {"status": st, "format": "audio/L16;rate=16000", "encoding": "raw",
                             "audio": base64.b64encode(chunk).decode("ascii")},
                })

            if not stream:
                await ws.send(frame(2, pcm))
            else:
                await ws.send(frame(0, pcm[:1280]))
                pos = 1280
                while pos < len(pcm):
                    await ws.send(frame(1, pcm[pos:pos + 1280]))
                    pos += 1280
                    if pace_s > 0:
                        await asyncio.sleep(pace_s)
                await ws.send(frame(2, b""))

            out: List[str] = []
            while True:
                msg = await asyncio.wait_for(ws.recv(), timeout=timeout_s + 4.0)
                obj = json.loads(msg)
                code = obj.get("code", -1)
                if code != 0:
                    raise RuntimeError(f"xf iat error {code}: {obj.get('message', '')}")
                data = obj.get("data") or {}
                for ws_seg in ((data.get("result") or {}).get("ws") or []):
                    for cw in (ws_seg.get("cw") or []):
                        out.append(cw.get("w", ""))
                if data.get("status") == 2:
                    text = "".join(out).strip()
                    if not text:
                        raise AsrNoSpeech("xf empty text")
                    return text

    return await asyncio.wait_for(_run(), timeout=timeout_s + max(3.0, len(pcm) / 32000.0))


async def asr_xfyun_stream(pcm_queue: asyncio.Queue, cfg: Dict[str, Any]) -> str:
    """讯飞 IAT WSS 端到端实时流式 ASR。"""
    creds = pair_xf_creds(cfg)
    if not creds:
        raise RuntimeError("xfyun not configured")
    aid, ak, sec = creds[0]
    timeout_s = float(cfg.get("asr_timeout_s", 5.0))

    async with _ws_connect(_xf_auth_url(XF_IAT_HOST, XF_IAT_PATH, ak, sec),
                           open_timeout=min(timeout_s, 6.0)) as ws:
        def frame(st: int, chunk: bytes) -> str:
            return json.dumps({
                "common": {"app_id": aid},
                "business": {"language": "zh_cn", "domain": "iat", "accent": "mandarin",
                             "vad_eos": 3000, "ptt": 1, "nunum": 1},
                "data": {"status": st, "format": "audio/L16;rate=16000", "encoding": "raw",
                         "audio": base64.b64encode(chunk).decode("ascii")},
            })

        send_done = asyncio.Event()

        async def _send() -> None:
            sent_first = False
            try:
                while True:
                    chunk = await pcm_queue.get()
                    if chunk is None:
                        await ws.send(frame(2, b""))
                        break
                    if not chunk:
                        continue
                    for off in range(0, len(chunk), 1280):
                        sub = chunk[off:off + 1280]
                        st = 0 if not sent_first else 1
                        sent_first = True
                        await ws.send(frame(st, sub))
            finally:
                send_done.set()

        async def _recv() -> str:
            out: List[str] = []
            while True:
                wait_t = (timeout_s + 4.0) if send_done.is_set() else 35.0
                msg = await asyncio.wait_for(ws.recv(), timeout=wait_t)
                obj = json.loads(msg)
                code = obj.get("code", -1)
                if code != 0:
                    raise RuntimeError(f"xf iat error {code}: {obj.get('message', '')}")
                data = obj.get("data") or {}
                for ws_seg in ((data.get("result") or {}).get("ws") or []):
                    for cw in (ws_seg.get("cw") or []):
                        out.append(cw.get("w", ""))
                if data.get("status") == 2:
                    text = "".join(out).strip()
                    if not text:
                        raise AsrNoSpeech("xf stream empty text")
                    return text

        send_task = asyncio.create_task(_send())
        try:
            return await _recv()
        finally:
            send_task.cancel()
            await asyncio.gather(send_task, return_exceptions=True)


async def asr_xfyun(wav_bytes: bytes, cfg: Dict[str, Any]) -> str:
    creds = pair_xf_creds(cfg)
    if not creds:
        raise RuntimeError("xfyun not configured")
    timeout_s = float(cfg.get("asr_timeout_s", 5.0))
    pace_s = float(cfg.get("xf_iat_pace_s", 0.0))
    use_stream = bool(cfg.get("xf_asr_stream", True))
    last_err: Exception = RuntimeError("xf iat failed")
    for aid, ak, sec in creds:
        try:
            return await _xf_iat_once(wav_bytes, aid, ak, sec, timeout_s, pace_s, stream=use_stream)
        except AsrNoSpeech:
            raise
        except Exception as e:
            last_err = e
    raise last_err


async def xf_tts_chunks(text: str, cfg: Dict[str, Any], voice_override: str = ""):
    """流式产出讯飞在线语音 TTS MP3 分块。"""
    creds = pair_xf_creds(cfg)
    if not creds:
        raise RuntimeError("xfyun tts not configured")
    voices = split_tokens(voice_override) or split_tokens(cfg.get("xf_voice")) or ["xiaoyan"]
    timeout_s = float(cfg.get("tts_timeout_s", 8.0))
    last_err: Exception = RuntimeError("xfyun tts failed")
    for aid, ak, sec in creds:
        for v in voices:
            got_audio = False
            try:
                async with _ws_connect(_xf_auth_url(XF_TTS_HOST, XF_TTS_PATH, ak, sec),
                                       open_timeout=min(timeout_s, 6.0)) as ws:
                    req = {
                        "common": {"app_id": aid},
                        "business": {"aue": "lame", "sfl": 1, "vcn": v or "xiaoyan",
                                     "tte": "UTF8", "speed": 50, "volume": 50, "pitch": 50},
                        "data": {"status": 2, "text": base64.b64encode(text.encode("utf-8")).decode("ascii")},
                    }
                    await ws.send(json.dumps(req))
                    while True:
                        msg = await asyncio.wait_for(ws.recv(), timeout=timeout_s + 5.0)
                        obj = json.loads(msg)
                        code = obj.get("code", -1)
                        if code != 0:
                            raise RuntimeError(f"xf tts error {code}: {obj.get('message', '')}")
                        data = obj.get("data") or {}
                        aud = data.get("audio")
                        if aud:
                            chunk = base64.b64decode(aud)
                            if chunk:
                                got_audio = True
                                yield chunk
                        if data.get("status") == 2:
                            break
                if got_audio:
                    return
                last_err = RuntimeError("xf tts empty audio")
            except Exception as e:
                if got_audio:
                    raise RuntimeError(f"xf tts interrupted mid-stream: {e}") from e
                last_err = e
    raise last_err


def is_tts_stream_enabled(engine: str, cfg: Dict[str, Any]) -> bool:
    eng = (engine or "").strip().lower()
    if eng == "local":
        if not bool(cfg.get("local_tts_stream", True)):
            return False
        base = normalize_local_url(cfg.get("local_speech_url"))
        if not base:
            return False
        cached = _LOCAL_PROBE_CACHE.get(base) or {}
        if cached.get("stream_endpoint") is False:
            return False
        mode = local_tts_stream_mode(str(cfg.get("local_tts_engine") or "auto"), cached.get("config"))
        return mode in ("native", "sentence")
    key_map = {
        "doubao": "doubao_tts_stream",
        "doubao_web": "doubao_web_tts_stream",
        "edge": "edge_tts_stream",
        "xf": "xf_tts_stream",
    }
    k = key_map.get(eng, "")
    return bool(cfg.get(k, True)) if k else False


async def stream_tts_chunks(engine: str, text: str, cfg: Dict[str, Any], voice_override: str = ""):
    eng = (engine or "").strip().lower()
    if eng == "doubao":
        async for ch in doubao_tts_chunks(text, cfg, voice_override=voice_override):
            yield ch
    elif eng == "doubao_web":
        async for ch in doubao_web_tts_chunks(text, cfg, voice_override=voice_override):
            yield ch
    elif eng == "xf":
        async for ch in xf_tts_chunks(text, cfg, voice_override=voice_override):
            yield ch
    elif eng == "local":
        async for ch in local_tts_chunks(text, cfg, voice_override=voice_override):
            yield ch
    else:
        voice = voice_override or primary_voice_for_tts("edge", cfg)
        async for ch in edge_tts_chunks(text, voice):
            yield ch


# ==================== 本地小模型语音服务（docker/r1-speech） ====================

_LOCAL_PROBE_CACHE: Dict[str, Dict[str, Any]] = {}
_LOCAL_TTS_STREAM_CAPS = {
    "suxin": "native",     # 原生 token 流式
    "melo": "sentence",    # 分句流式（按标点 <=24 字）
    "moss": "none",        # 无原生块流式（整段单块）
}
_LOCAL_ASR_STREAM_CAPS = {
    "paraformer": "none",
    "qwen3": "none",
}


def normalize_local_url(raw: Any) -> str:
    u = str(raw or "").strip().rstrip("/")
    return u if u.startswith(("http://", "https://")) else ""


def local_tts_stream_mode(engine: str, health_cfg: Optional[Dict[str, Any]] = None) -> str:
    e = str(engine or "auto").strip().lower()
    if e == "auto":
        primary = str((health_cfg or {}).get("tts_primary") or "melo").strip().lower()
        return _LOCAL_TTS_STREAM_CAPS.get(primary, "none")
    return _LOCAL_TTS_STREAM_CAPS.get(e, "none")


async def probe_local_speech(
    cfg: Dict[str, Any],
    *,
    test_stream: bool = True,
    engine_override: str = "",
) -> Dict[str, Any]:
    """探测 r1-speech 服务可用性、引擎加载状态、音色列表及各引擎流式支持能力。"""
    base = normalize_local_url(cfg.get("local_speech_url"))
    if not base:
        return {"ok": False, "error": "请先填写本地语音模型服务地址（如 http://192.168.1.11:8099）"}
    c = get_http_client()
    t0 = time.monotonic()
    try:
        r_health = await c.get(f"{base}/health", timeout=httpx.Timeout(4.0, connect=2.5))
        if r_health.status_code != 200:
            return {"ok": False, "url": base, "error": f"/health 返回 HTTP {r_health.status_code}"}
        health = r_health.json()
    except Exception as e:
        return {"ok": False, "url": base, "error": f"无法连接 {base}: {e}"}

    health_cfg = health.get("config") if isinstance(health.get("config"), dict) else {}
    engines_raw = health.get("engines") if isinstance(health.get("engines"), dict) else {}
    voices_data: Dict[str, Any] = {"builtin": [], "clones": [], "defaults": {}, "edge_voices": []}
    try:
        r_v = await c.get(f"{base}/api/voices", timeout=httpx.Timeout(4.0, connect=2.5))
        if r_v.status_code == 200:
            vj = r_v.json()
            if isinstance(vj, dict):
                voices_data = {
                    "builtin": vj.get("builtin") or [],
                    "clones": vj.get("clones") or [],
                    "defaults": vj.get("defaults") or {},
                    "edge_voices": vj.get("edge_voices") or [],
                }
    except Exception:
        pass

    asr_caps: Dict[str, Dict[str, Any]] = {}
    tts_caps: Dict[str, Dict[str, Any]] = {}
    for name, info in engines_raw.items():
        if not isinstance(info, dict):
            continue
        kind = str(info.get("kind") or "")
        entry = {
            "loaded": bool(info.get("loaded")),
            "mem_est_g": info.get("mem_est_g"),
            "size_mb": info.get("size_mb"),
            "error": info.get("error"),
        }
        if kind == "asr":
            entry["stream_mode"] = _LOCAL_ASR_STREAM_CAPS.get(name, "none")
            entry["supports_stream"] = False
            asr_caps[name] = entry
        elif kind == "tts":
            if name == "edge":
                continue  # 本地服务仅保留离线小模型；在线兜底统一走 r1-gateway 链路
            sm = _LOCAL_TTS_STREAM_CAPS.get(name, "none")
            entry["stream_mode"] = sm
            entry["supports_stream"] = sm in ("native", "sentence")
            tts_caps[name] = entry

    stream_probe: Dict[str, Any] = {"tested": False, "endpoint_ok": None}
    sel_tts = (engine_override or str(cfg.get("local_tts_engine") or "auto")).strip().lower()
    sel_fmt = str(cfg.get("local_tts_format") or "mp3").strip().lower()
    if sel_fmt not in ("mp3", "wav"):
        sel_fmt = "mp3"
    if test_stream:
        stream_probe["tested"] = True
        pt0 = time.monotonic()
        first_ms: Optional[int] = None
        chunks = 0
        total_bytes = 0
        try:
            async with c.stream(
                "POST",
                f"{base}/tts_stream",
                params={"text": "测试。", "engine": sel_tts, "format": sel_fmt},
                timeout=httpx.Timeout(12.0, connect=3.0),
            ) as resp:
                if resp.status_code in (404, 405):
                    stream_probe.update({"endpoint_ok": False, "status": resp.status_code, "note": "服务端未提供 /tts_stream（将自动回退 /tts）"})
                elif resp.status_code != 200:
                    stream_probe.update({"endpoint_ok": False, "status": resp.status_code, "note": f"/tts_stream HTTP {resp.status_code}"})
                else:
                    used_eng = resp.headers.get("X-TTS-Engine", "")
                    x_stream = resp.headers.get("X-Stream", "")
                    sr = resp.headers.get("X-Sample-Rate", "")
                    async for ch in resp.aiter_bytes(chunk_size=4096):
                        if not ch:
                            continue
                        if first_ms is None:
                            first_ms = int((time.monotonic() - pt0) * 1000)
                        chunks += 1
                        total_bytes += len(ch)
                    eff_mode = local_tts_stream_mode(used_eng or sel_tts, health_cfg)
                    stream_probe.update({
                        "endpoint_ok": True,
                        "status": 200,
                        "format": sel_fmt,
                        "x_stream": x_stream,
                        "used_engine": used_eng,
                        "sample_rate": sr,
                        "stream_mode": eff_mode,
                        "supports_stream": eff_mode in ("native", "sentence"),
                        "first_ms": first_ms,
                        "total_ms": int((time.monotonic() - pt0) * 1000),
                        "chunks": chunks,
                        "bytes": total_bytes,
                    })
        except Exception as e:
            stream_probe.update({"endpoint_ok": False, "error": str(e)[:160]})

    cached_entry: Dict[str, Any] = {
        "ts": time.monotonic(),
        "config": health_cfg,
        "stream_endpoint": stream_probe.get("endpoint_ok") if stream_probe.get("tested") else None,
        "asr_caps": asr_caps,
        "tts_caps": tts_caps,
    }
    _LOCAL_PROBE_CACHE[base] = cached_entry

    return {
        "ok": True,
        "url": base,
        "latency_ms": int((time.monotonic() - t0) * 1000),
        "budget_g": health.get("budget_g"),
        "used_g": health.get("used_g"),
        "config": health_cfg,
        "asr_engines": asr_caps,
        "tts_engines": tts_caps,
        "voices": voices_data,
        "effective_tts_stream_mode": local_tts_stream_mode(sel_tts, health_cfg),
        "stream_probe": stream_probe,
    }


async def asr_local(wav_bytes: bytes, cfg: Dict[str, Any]) -> str:
    base = normalize_local_url(cfg.get("local_speech_url"))
    if not base:
        raise RuntimeError("local_speech_url not configured")
    eng = str(cfg.get("local_asr_engine") or "auto").strip().lower()
    timeout_s = max(float(cfg.get("asr_timeout_s", 5.0)), float(cfg.get("local_timeout_s", 12.0)))
    c = get_http_client()
    resp = await c.post(
        f"{base}/asr",
        params={"engine": eng},
        files={"audio": ("r1.wav", wav_bytes, "audio/wav")},
        timeout=httpx.Timeout(timeout_s, connect=3.0),
    )
    if resp.status_code != 200:
        raise RuntimeError(f"local asr http {resp.status_code}: {resp.text[:160]}")
    text = str((resp.json().get("text") or "")).strip()
    if not text:
        raise AsrNoSpeech("local asr empty text")
    return text


async def local_tts_chunks(text: str, cfg: Dict[str, Any], voice_override: str = ""):
    """流式调用 r1-speech POST /tts_stream（404/405 时自动回退 /tts 单块输出）。"""
    base = normalize_local_url(cfg.get("local_speech_url"))
    if not base:
        raise RuntimeError("local_speech_url not configured")
    eng = str(cfg.get("local_tts_engine") or "auto").strip().lower()
    voice = (voice_override or str(cfg.get("local_tts_voice") or "")).strip()
    fmt = str(cfg.get("local_tts_format") or "mp3").strip().lower()
    if fmt not in ("mp3", "wav"):
        fmt = "mp3"
    timeout_s = max(float(cfg.get("tts_timeout_s", 8.0)), float(cfg.get("local_timeout_s", 12.0)))
    params: Dict[str, str] = {"text": text, "engine": eng, "format": fmt}
    if voice:
        params["voice"] = voice
    c = get_http_client()
    cached = _LOCAL_PROBE_CACHE.get(base)
    if cached and cached.get("stream_endpoint") is False:
        data = await tts_local(text, cfg, voice_override=voice_override)
        yield data
        return
    got_audio = False
    async with c.stream(
        "POST",
        f"{base}/tts_stream",
        params=params,
        timeout=httpx.Timeout(timeout_s, connect=3.0),
    ) as resp:
        if resp.status_code in (404, 405):
            ent = _LOCAL_PROBE_CACHE.setdefault(base, {})
            ent["stream_endpoint"] = False
            mp3 = await tts_local(text, cfg, voice_override=voice_override)
            yield mp3
            return
        if resp.status_code != 200:
            err_body = (await resp.aread()).decode("utf-8", "replace")
            raise RuntimeError(f"local tts_stream http {resp.status_code}: {err_body[:160]}")
        ent = _LOCAL_PROBE_CACHE.setdefault(base, {})
        ent["stream_endpoint"] = True
        async for ch in resp.aiter_bytes(chunk_size=4096):
            if ch:
                got_audio = True
                yield ch
    if not got_audio:
        raise RuntimeError("local tts_stream empty audio")


async def tts_local(text: str, cfg: Dict[str, Any], voice_override: str = "") -> bytes:
    base = normalize_local_url(cfg.get("local_speech_url"))
    if not base:
        raise RuntimeError("local_speech_url not configured")
    eng = str(cfg.get("local_tts_engine") or "auto").strip().lower()
    voice = (voice_override or str(cfg.get("local_tts_voice") or "")).strip()
    fmt = str(cfg.get("local_tts_format") or "mp3").strip().lower()
    if fmt not in ("mp3", "wav"):
        fmt = "mp3"
    timeout_s = max(float(cfg.get("tts_timeout_s", 8.0)), float(cfg.get("local_timeout_s", 12.0)))
    params: Dict[str, str] = {"text": text, "engine": eng, "format": fmt}
    if voice:
        params["voice"] = voice
    c = get_http_client()
    resp = await c.post(
        f"{base}/tts",
        params=params,
        timeout=httpx.Timeout(timeout_s, connect=3.0),
    )
    if resp.status_code != 200:
        raise RuntimeError(f"local tts http {resp.status_code}: {resp.text[:160]}")
    data = resp.content
    if len(data) < 64:
        raise RuntimeError("local tts empty audio")
    return data


async def _xf_tts_once(text: str, app_id: str, api_key: str, api_secret: str, voice: str, timeout_s: float) -> bytes:
    async def _run() -> bytes:
        async with _ws_connect(_xf_auth_url(XF_TTS_HOST, XF_TTS_PATH, api_key, api_secret),
                               open_timeout=min(timeout_s, 6.0)) as ws:
            req = {
                "common": {"app_id": app_id},
                "business": {"aue": "lame", "sfl": 1, "vcn": voice or "xiaoyan",
                             "tte": "UTF8", "speed": 50, "volume": 50, "pitch": 50},
                "data": {"status": 2, "text": base64.b64encode(text.encode("utf-8")).decode("ascii")},
            }
            await ws.send(json.dumps(req))
            buf = bytearray()
            while True:
                msg = await asyncio.wait_for(ws.recv(), timeout=timeout_s + 5.0)
                obj = json.loads(msg)
                code = obj.get("code", -1)
                if code != 0:
                    raise RuntimeError(f"xf tts error {code}: {obj.get('message', '')}")
                data = obj.get("data") or {}
                aud = data.get("audio")
                if aud:
                    buf += base64.b64decode(aud)
                if data.get("status") == 2:
                    if len(buf) < 64:
                        raise RuntimeError("xf tts empty audio")
                    return bytes(buf)
    return await asyncio.wait_for(_run(), timeout=timeout_s + 8.0)


async def tts_xfyun(text: str, cfg: Dict[str, Any], voice_override: str = "") -> bytes:
    creds = pair_xf_creds(cfg)
    if not creds:
        raise RuntimeError("xfyun tts not configured")
    voices = split_tokens(voice_override) or split_tokens(cfg.get("xf_voice")) or ["xiaoyan"]
    timeout_s = float(cfg.get("tts_timeout_s", 8.0))
    last_err: Exception = RuntimeError("xfyun tts failed")
    for aid, ak, sec in creds:
        for v in voices:
            try:
                return await _xf_tts_once(text, aid, ak, sec, v, timeout_s)
            except Exception as e:
                last_err = e
    raise last_err


# ==================== 微软 Edge-TTS（含分块管道与重试） ====================

def _edge_retryable(e: BaseException) -> bool:
    if isinstance(e, aiohttp.ClientResponseError):
        return False
    return isinstance(e, (aiohttp.ClientError, asyncio.TimeoutError, OSError))


async def _edge_tts_once(text: str, voice: str, timeout_s: float) -> bytes:
    async def _run() -> bytes:
        buf = bytearray()
        com = edge_tts.Communicate(text, voice=voice, connector=_get_edge_connector())
        async for chunk in com.stream():
            if chunk["type"] == "audio":
                buf += chunk["data"]
        if len(buf) < 64:
            raise RuntimeError("edge tts empty audio")
        return bytes(buf)
    return await asyncio.wait_for(_run(), timeout=timeout_s)


async def edge_tts_chunks(text: str, voice: str = "zh-CN-XiaoxiaoNeural"):
    com = edge_tts.Communicate(
        text,
        voice=voice or "zh-CN-XiaoxiaoNeural",
        connector=_get_edge_connector(),
    )
    async for chunk in com.stream():
        if chunk["type"] == "audio":
            yield chunk["data"]


async def tts_edge(text: str, cfg: Dict[str, Any], voice_override: str = "") -> bytes:
    voices = split_tokens(voice_override) or split_tokens(cfg.get("edge_voice")) or ["zh-CN-XiaoxiaoNeural"]
    timeout_s = float(cfg.get("tts_timeout_s", 8.0))
    last_err: Exception = RuntimeError("edge tts failed")
    for v in voices:
        try:
            return await _edge_tts_once(text, v, timeout_s)
        except Exception as e:
            last_err = e
            if _edge_retryable(e):
                try:
                    return await _edge_tts_once(text, v, timeout_s)
                except Exception as e2:
                    last_err = e2
    raise last_err


# ==================== 统一 ASR / TTS 调度管线 ====================

async def asr_doubao_ime(wav_bytes: bytes, cfg: Dict[str, Any]) -> str:
    try:
        return await _raw_asr_doubao_ime(wav_bytes, cfg)
    except DoubaoNoSpeech as e:
        raise AsrNoSpeech(str(e)) from e


async def asr_doubao_ime_stream(pcm_queue: asyncio.Queue, cfg: Dict[str, Any]) -> str:
    try:
        return await _raw_asr_doubao_ime_stream(pcm_queue, cfg)
    except DoubaoNoSpeech as e:
        raise AsrNoSpeech(str(e)) from e


async def asr_doubao_web(
    wav_bytes: bytes,
    cfg: Dict[str, Any],
    *,
    probe_mode: bool = False,
    silence_timeout_s: Optional[float] = None,
) -> str:
    try:
        return await _raw_asr_doubao_web(
            wav_bytes, cfg, probe_mode=probe_mode, silence_timeout_s=silence_timeout_s
        )
    except DoubaoNoSpeech as e:
        raise AsrNoSpeech(str(e)) from e


async def asr_doubao_web_stream(pcm_queue: asyncio.Queue, cfg: Dict[str, Any]) -> str:
    try:
        return await _raw_asr_doubao_web_stream(pcm_queue, cfg)
    except DoubaoNoSpeech as e:
        raise AsrNoSpeech(str(e)) from e


def _has_asr_creds(engine: str, cfg: Dict[str, Any]) -> bool:
    if engine == "doubao":
        return bool(pair_doubao_creds(cfg, for_tts=False))
    if engine == "doubao_ime":
        return True  # 免配置：首次调用自动注册虚拟设备并获取 token
    if engine == "doubao_web":
        return bool(load_web_session())
    if engine == "sf":
        return bool(split_tokens(cfg.get("sf_api_key")))
    if engine == "xf":
        return bool(pair_xf_creds(cfg))
    if engine == "local":
        return bool(normalize_local_url(cfg.get("local_speech_url")))
    return False


def _has_tts_creds(engine: str, cfg: Dict[str, Any]) -> bool:
    if engine == "edge":
        return True
    if engine == "doubao":
        return bool(pair_doubao_creds(cfg, for_tts=True))
    if engine == "doubao_web":
        return bool(load_web_session())
    if engine == "xf":
        return bool(pair_xf_creds(cfg))
    if engine == "local":
        return bool(normalize_local_url(cfg.get("local_speech_url")))
    return False


async def _timed_asr(name: str, coro) -> str:
    s = time.monotonic()
    try:
        t = await coro
        log.info("asr [%s] ok %dms text=%r", name, int((time.monotonic() - s) * 1000), t[:32])
        return t
    except Exception as e:
        log.info("asr [%s] failed %dms: %s: %s", name, int((time.monotonic() - s) * 1000), type(e).__name__, e)
        raise


def _asr_coro(engine: str, wav_bytes: bytes, cfg: Dict[str, Any]):
    if engine == "doubao":
        return asr_doubao(wav_bytes, cfg)
    if engine == "doubao_ime":
        return asr_doubao_ime(wav_bytes, cfg)
    if engine == "doubao_web":
        return asr_doubao_web(wav_bytes, cfg)
    if engine == "sf":
        return asr_siliconflow(wav_bytes, cfg)
    if engine == "xf":
        return asr_xfyun(wav_bytes, cfg)
    if engine == "local":
        return asr_local(wav_bytes, cfg)
    raise RuntimeError(f"unknown asr engine {engine}")


def _is_streaming_asr_engine(engine: str, cfg: Dict[str, Any]) -> bool:
    if engine == "doubao_ime":
        return True
    if engine == "doubao_web":
        return bool(cfg.get("doubao_web_asr_stream", True))
    if engine == "doubao":
        if not bool(cfg.get("doubao_asr_stream", True)):
            return False
        resources = split_tokens(cfg.get("doubao_asr_resource")) or ["volc.seedasr.sauc.duration"]
        return "auc_turbo" not in resources[0]
    if engine == "xf":
        return bool(cfg.get("xf_asr_stream", True))
    return False


def _stream_asr_coro(engine: str, pcm_queue: asyncio.Queue, cfg: Dict[str, Any]):
    if engine == "doubao":
        return asr_doubao_stream(pcm_queue, cfg)
    if engine == "doubao_ime":
        return asr_doubao_ime_stream(pcm_queue, cfg)
    if engine == "doubao_web":
        return asr_doubao_web_stream(pcm_queue, cfg)
    if engine == "xf":
        return asr_xfyun_stream(pcm_queue, cfg)
    raise RuntimeError(f"engine {engine} does not support live streaming")


async def run_asr_stream_pipeline(
    pcm_queue: asyncio.Queue, cfg: Dict[str, Any], force_engine: str = ""
) -> Tuple[str, str, str]:
    """端到端实时流式 ASR 调度管线（边收 PCM 边推流上游，同时缓存 PCM 供主备回退与非流式引擎复用）。"""
    chain = [force_engine] if force_engine else [e for e in cfg.get("asr_chain", []) if _has_asr_creds(e, cfg)]
    if not chain:
        return "", "", "no_engine"

    require_cjk = bool(cfg.get("asr_require_cjk", True))
    mode = str(cfg.get("asr_mode", "race")).lower()
    pcm_buf = bytearray()
    max_buf = 2 * 1024 * 1024
    eof = asyncio.Event()
    fanout_queues: List[asyncio.Queue] = []

    async def _fanout() -> None:
        try:
            while True:
                chunk = await pcm_queue.get()
                if chunk is None:
                    break
                if chunk:
                    if len(pcm_buf) + len(chunk) <= max_buf:
                        pcm_buf.extend(chunk)
                    for q in fanout_queues:
                        q.put_nowait(chunk)
        finally:
            eof.set()
            for q in fanout_queues:
                q.put_nowait(None)

    def _cancel_tasks(ts) -> None:
        for t in ts:
            if not t.done():
                t.cancel()
                t.add_done_callback(lambda fut: fut.exception() if not fut.cancelled() else None)

    if mode == "race" and len(chain) > 1 and not force_engine:
        tasks: Dict[asyncio.Future, str] = {}
        for eng in chain:
            if _is_streaming_asr_engine(eng, cfg):
                q: asyncio.Queue = asyncio.Queue()
                fanout_queues.append(q)
                fut = asyncio.ensure_future(_timed_asr(f"{eng}:stream", _stream_asr_coro(eng, q, cfg)))
            else:
                async def _deferred(e: str = eng) -> str:
                    await eof.wait()
                    if not pcm_buf:
                        raise AsrNoSpeech(f"{e} empty audio")
                    return await _timed_asr(e, _asr_coro(e, wrap_pcm_wav(bytes(pcm_buf)), cfg))
                fut = asyncio.ensure_future(_deferred())
            tasks[fut] = eng

        fanout_task = asyncio.create_task(_fanout())
        pending = set(tasks)
        saw_no_speech = False
        try:
            while pending:
                done, pending = await asyncio.wait(pending, return_when=asyncio.FIRST_COMPLETED)
                for t in done:
                    eng = tasks[t]
                    try:
                        txt = t.result().strip()
                    except AsrNoSpeech:
                        saw_no_speech = True
                        continue
                    except asyncio.CancelledError:
                        continue
                    except Exception:
                        continue
                    if require_cjk and not re.search(r"[\u4e00-\u9fa5]", txt):
                        saw_no_speech = True
                        continue
                    _cancel_tasks(pending)
                    return txt, eng, "ok"
            return "", "", ("no_speech" if saw_no_speech else "error")
        finally:
            _cancel_tasks(pending)
            if not fanout_task.done():
                fanout_task.cancel()
            # 异步回收被取消的竞速任务（避免慢速 WSS 关闭握手阻塞 winner 的 final 立即返回）
            _bg_cleanup = asyncio.ensure_future(asyncio.gather(fanout_task, *tasks.keys(), return_exceptions=True))
            _BG_CLEANUP.add(_bg_cleanup)
            _bg_cleanup.add_done_callback(_BG_CLEANUP.discard)

    # priority 模式（或单引擎）：首选流式引擎立即边录边推；失败则等 EOF 后用已缓存 PCM 顺序回退
    first_eng = chain[0]
    first_stream = _is_streaming_asr_engine(first_eng, cfg) and _has_asr_creds(first_eng, cfg)
    q0: Optional[asyncio.Queue] = None
    if first_stream:
        q0 = asyncio.Queue()
        fanout_queues.append(q0)
    fanout_task = asyncio.create_task(_fanout())
    saw_no_speech = False
    try:
        start_idx = 0
        if first_stream and q0 is not None:
            start_idx = 1
            try:
                txt = (await _timed_asr(f"{first_eng}:stream", _stream_asr_coro(first_eng, q0, cfg))).strip()
                if require_cjk and not re.search(r"[\u4e00-\u9fa5]", txt):
                    saw_no_speech = True
                else:
                    return txt, first_eng, "ok"
            except AsrNoSpeech:
                saw_no_speech = True
            except Exception:
                pass
        if start_idx >= len(chain):
            await eof.wait()
            return "", "", ("no_speech" if saw_no_speech else "error")

        await eof.wait()
        if not pcm_buf:
            return "", "", "no_speech"
        wav_bytes = wrap_pcm_wav(bytes(pcm_buf))
        for eng in chain[start_idx:]:
            if not _has_asr_creds(eng, cfg):
                continue
            try:
                txt = (await _timed_asr(eng, _asr_coro(eng, wav_bytes, cfg))).strip()
                if require_cjk and not re.search(r"[\u4e00-\u9fa5]", txt):
                    saw_no_speech = True
                    continue
                return txt, eng, "ok"
            except AsrNoSpeech:
                saw_no_speech = True
            except Exception:
                continue
        return "", "", ("no_speech" if saw_no_speech else "error")
    finally:
        if not fanout_task.done():
            fanout_task.cancel()
        _bg_fan = asyncio.ensure_future(asyncio.gather(fanout_task, return_exceptions=True))
        _BG_CLEANUP.add(_bg_fan)
        _bg_fan.add_done_callback(_BG_CLEANUP.discard)


async def run_asr_pipeline(wav_bytes: bytes, cfg: Dict[str, Any], force_engine: str = "") -> Tuple[str, str, str]:
    """返回 (text, engine, status)；status in ('ok', 'no_speech', 'error')."""
    chain = [force_engine] if force_engine else [e for e in cfg.get("asr_chain", []) if _has_asr_creds(e, cfg)]
    if not chain:
        return "", "", "no_engine"

    require_cjk = bool(cfg.get("asr_require_cjk", True))
    mode = str(cfg.get("asr_mode", "race")).lower()

    if mode == "race" and len(chain) > 1 and not force_engine:
        tasks = {
            asyncio.ensure_future(_timed_asr(eng, _asr_coro(eng, wav_bytes, cfg))): eng
            for eng in chain
        }
        pending = set(tasks)
        saw_no_speech = False
        while pending:
            done, pending = await asyncio.wait(pending, return_when=asyncio.FIRST_COMPLETED)
            for t in done:
                eng = tasks[t]
                try:
                    txt = t.result().strip()
                except AsrNoSpeech:
                    saw_no_speech = True
                    continue
                except asyncio.CancelledError:
                    continue
                except Exception:
                    continue
                if require_cjk and not re.search(r"[\u4e00-\u9fa5]", txt):
                    saw_no_speech = True
                    continue
                for p in pending:
                    p.cancel()
                    p.add_done_callback(lambda fut: fut.exception() if not fut.cancelled() else None)
                return txt, eng, "ok"
        return "", "", ("no_speech" if saw_no_speech else "error")

    saw_no_speech = False
    for eng in chain:
        if not _has_asr_creds(eng, cfg):
            continue
        try:
            txt = (await _timed_asr(eng, _asr_coro(eng, wav_bytes, cfg))).strip()
            if require_cjk and not re.search(r"[\u4e00-\u9fa5]", txt):
                saw_no_speech = True
                continue
            return txt, eng, "ok"
        except AsrNoSpeech:
            saw_no_speech = True
        except Exception:
            continue
    return "", "", ("no_speech" if saw_no_speech else "error")


def tts_cache_key(engine: str, voice: str, text: str) -> str:
    return hashlib.sha1(f"{engine}|{voice}|{text}".encode("utf-8")).hexdigest()


def tts_cache_get(key: str) -> Optional[bytes]:
    v = _TTS_SENT_CACHE.pop(key, None)
    if v is not None:
        _TTS_SENT_CACHE[key] = (time.monotonic(), v[1])
        return v[1]
    return None


def tts_cache_put(key: str, data: bytes) -> None:
    if not data or len(data) > 512 * 1024:
        return
    _TTS_SENT_CACHE.pop(key, None)
    while len(_TTS_SENT_CACHE) >= _TTS_SENT_CACHE_MAX:
        _TTS_SENT_CACHE.pop(next(iter(_TTS_SENT_CACHE)), None)
    _TTS_SENT_CACHE[key] = (time.monotonic(), data)


def primary_voice_for_tts(engine: str, cfg: Dict[str, Any], voice_override: str = "") -> str:
    if voice_override:
        return voice_override
    if engine == "doubao":
        toks = split_tokens(cfg.get("doubao_voice"))
        return toks[0] if toks else "zh_female_vv_uranus_bigtts"
    if engine == "doubao_web":
        toks = split_tokens(cfg.get("doubao_web_tts_voice"))
        return toks[0] if toks else "zh_female_taozi_conversation_v4_wvae_bigtts"
    if engine == "xf":
        toks = split_tokens(cfg.get("xf_voice"))
        return toks[0] if toks else "xiaoyan"
    if engine == "local":
        return f"{cfg.get('local_tts_engine', 'auto')}|{cfg.get('local_tts_voice', '')}|{cfg.get('local_tts_format', 'mp3')}"
    toks = split_tokens(cfg.get("edge_voice"))
    return toks[0] if toks else "zh-CN-XiaoxiaoNeural"


async def run_tts_pipeline(text: str, cfg: Dict[str, Any],
                           force_engine: str = "", voice_override: str = "") -> Tuple[Optional[bytes], str]:
    """按 tts_chain 优先级依次尝试（或指定单引擎测试），命中句缓存即零延迟返回。"""
    alias = {
        "xfyun": "xf", "edge_tts": "edge", "doubao_say": "doubao_web",
        "doubao_tts_web": "doubao_web", "r1_speech": "local", "r1-speech": "local",
    }
    fe = alias.get(force_engine.strip().lower(), force_engine.strip().lower()) if force_engine else ""
    if fe and fe in ("doubao", "doubao_web", "edge", "xf", "local"):
        chain = [fe]
    else:
        chain = [e for e in cfg.get("tts_chain", []) if _has_tts_creds(e, cfg)]
        if "edge" not in chain:
            chain.append("edge")

    for eng in chain:
        if not _has_tts_creds(eng, cfg):
            continue
        pvoice = primary_voice_for_tts(eng, cfg, voice_override)
        if eng == "doubao_web":
            ckey = tts_cache_key(
                eng,
                f"{pvoice}|{cfg.get('doubao_web_tts_format','aac')}|{cfg.get('doubao_web_tts_speed',0.0)}|{cfg.get('doubao_web_tts_pitch',0.0)}",
                text,
            )
        elif eng == "doubao":
            ckey = tts_cache_key(eng, f"{pvoice}|{cfg.get('doubao_tts_resource','')}", text)
        else:
            ckey = tts_cache_key(eng, pvoice, text)
        cached = tts_cache_get(ckey)
        if cached is not None:
            log.info("tts cache hit engine=%s %dB", eng, len(cached))
            return cached, eng
        t0 = time.monotonic()
        try:
            if eng == "doubao":
                mp3 = await tts_doubao(text, cfg, voice_override)
            elif eng == "doubao_web":
                mp3 = await tts_doubao_web(text, cfg, voice_override)
            elif eng == "xf":
                mp3 = await tts_xfyun(text, cfg, voice_override)
            elif eng == "local":
                mp3 = await tts_local(text, cfg, voice_override)
            else:
                mp3 = await tts_edge(text, cfg, voice_override)
            if mp3 and len(mp3) >= 64:
                tts_cache_put(ckey, mp3)
                log.info("tts ok engine=%s %dB %dms", eng, len(mp3), int((time.monotonic() - t0) * 1000))
                return mp3, eng
        except Exception as e:
            log.warning("tts [%s] failed %dms: %s", eng, int((time.monotonic() - t0) * 1000), e)
    return None, ""
