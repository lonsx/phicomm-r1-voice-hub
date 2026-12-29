"""R1 自建 Docker 语音网关主服务：/ 、/asr 、/tts 、/nlu 、/nlu_stream 、/ack 、/health。

设计原则（边界清晰 · 双路对称）：
1. 容器侧托管 ASR（豆包/硅基/讯飞 竞速或主备）、TTS（豆包/Edge/讯飞 主备）、
   全量规则 NLU 与 AI 大模型兜底；音箱端只需填网关 URL，无需透传 API Key。
2. 1:1 复刻音箱 IntentRouter 规则；命中家居控制（HOME_ASSISTANT）、天气（WEATHER）、
   音乐、有声书、电台、灯光、闹钟等意图时直接将结构化意图交回音箱侧使用本地凭据执行。
3. NLU 未命中即说明无设备控制/家居意图，仅送入容器主/备 AI 大模型兜底（不再混杂调用 HA）。
"""
import asyncio
import hashlib
import ipaddress
import json
import logging
import os
import random
import re
import secrets
import time
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any, Dict, List, Optional
from urllib.parse import urlparse

import httpx
from fastapi import FastAPI, File, Request, UploadFile, WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import HTMLResponse, JSONResponse, Response, StreamingResponse

from config_store import (
    _coerce_config,
    load_config,
    pair_doubao_creds,
    pair_xf_creds,
    save_config,
    split_tokens,
)
from doubao_ext import build_extension_zip
from doubao_free import (
    apply_pending_web_cookie,
    cancel_web_qr_login,
    clear_pending_web_cookie,
    clear_web_session,
    close_doubao_http_client,
    doubao_web_tts_chunks,
    ensure_ime_creds,
    get_pending_web_cookie,
    get_test_speech_wav,
    ime_creds_status,
    import_web_session,
    load_web_session,
    poll_web_qr_login,
    stage_pending_web_cookie,
    start_web_qr_login,
    web_session_status,
)
from nlu_engine import decide as nlu_decide, is_meta_question, parse_llm_command
from speech_engines import (
    AsrNoSpeech,
    asr_doubao,
    asr_doubao_ime,
    asr_doubao_web,
    asr_local,
    asr_siliconflow,
    asr_xfyun,
    close_shared_clients,
    edge_tts_chunks,
    get_http_client,
    is_tts_stream_enabled,
    normalize_local_url,
    primary_voice_for_tts,
    probe_local_speech,
    stream_tts_chunks,
    run_asr_pipeline,
    run_asr_stream_pipeline,
    run_tts_pipeline,
    tts_cache_get,
    tts_cache_key,
    tts_cache_put,
    wrap_pcm_wav,
)
from webui_html import GATEWAY_WEBUI_HTML

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("gateway")

ACK_DIR = Path(os.environ.get("ACK_DIR", "/data/ack"))
AI_CONVS_MAX = 8
AI_HISTORY: Dict[str, List[Dict[str, str]]] = {}
_TTS_STREAMS: Dict[str, Dict[str, Any]] = {}

_SENT_PUNCT = re.compile(r"[^。！？；!?;\n\r]*[。！？；!?;\n\r]+")
_SENT_PUNCT_EARLY = re.compile(r"[^。！？；!?;，,\n\r]*[。！？；!?;，,\n\r]+")


def _effective_cfg(request: Request) -> Dict[str, Any]:
    cfg = load_config()
    if not cfg.get("allow_header_override"):
        return cfg
    patch: Dict[str, Any] = {}
    hdr = request.headers
    if hdr.get("X-SF-ApiKey"):
        patch["sf_api_key"] = hdr["X-SF-ApiKey"]
    if hdr.get("X-ASR-Model"):
        patch["sf_asr_model"] = hdr["X-ASR-Model"]
    if hdr.get("X-XF-AppID") and hdr.get("X-XF-ApiKey") and hdr.get("X-XF-ApiSecret"):
        patch["xf_app_id"] = hdr["X-XF-AppID"]
        patch["xf_api_key"] = hdr["X-XF-ApiKey"]
        patch["xf_api_secret"] = hdr["X-XF-ApiSecret"]
    if hdr.get("X-Edge-Voice"):
        patch["edge_voice"] = hdr["X-Edge-Voice"]
    if hdr.get("X-XF-Voice"):
        patch["xf_voice"] = hdr["X-XF-Voice"]
    if hdr.get("X-AI-Base-Url") and hdr.get("X-AI-Api-Key") and hdr.get("X-AI-Model"):
        patch["ai_enabled"] = True
        patch["ai_base_url"] = hdr["X-AI-Base-Url"]
        patch["ai_api_key"] = hdr["X-AI-Api-Key"]
        patch["ai_model"] = hdr["X-AI-Model"]
    if not patch:
        return cfg
    return _coerce_config({**cfg, **patch})


def _ack_file(i: int, suffix: str = "") -> Path:
    return ACK_DIR / f"ack_{i}{suffix}.mp3"


def _fallback_file() -> Path:
    return ACK_DIR / "fallback.mp3"


_BG_TASKS: set = set()
_LAST_FALLBACK_SIG = ""


def _sweep_tts_streams(max_age_s: float = 300.0) -> None:
    now = time.monotonic()
    for k in list(_TTS_STREAMS):
        ent = _TTS_STREAMS.get(k)
        if not ent or now - ent["ts"] > max_age_s:
            old = _TTS_STREAMS.pop(k, None)
            if old and old.get("task") and not old["task"].done():
                old["task"].cancel()


def _write_bytes_atomic(dst: Path, data: bytes) -> None:
    tmp = dst.with_name(f".{dst.name}.{os.getpid()}.{secrets.token_hex(4)}.tmp")
    tmp.write_bytes(data)
    tmp.replace(dst)


async def _ensure_ack_cache(cfg: Optional[Dict[str, Any]] = None) -> None:
    global _LAST_FALLBACK_SIG
    use_cfg = cfg or load_config()
    ACK_DIR.mkdir(parents=True, exist_ok=True)
    ack_texts = use_cfg.get("ack_texts") or ["我在"]
    for i, txt in enumerate(ack_texts):
        dst = _ack_file(i)
        if not dst.exists():
            try:
                mp3, _ = await run_tts_pipeline(txt, use_cfg, force_engine="edge")
                if mp3:
                    _write_bytes_atomic(dst, mp3)
            except Exception as e:
                log.warning("ack cache %d failed: %s", i, e)
    fb_text = use_cfg.get("fallback_text") or "网络故障，请稍后重试"
    fb_sig = hashlib.md5(f"{fb_text}|{primary_voice_for_tts('edge', use_cfg)}".encode("utf-8")).hexdigest()[:8]
    fb = _fallback_file()
    if not fb.exists() or (_LAST_FALLBACK_SIG and _LAST_FALLBACK_SIG != fb_sig):
        try:
            mp3, _ = await run_tts_pipeline(fb_text, use_cfg, force_engine="edge")
            if mp3:
                _write_bytes_atomic(fb, mp3)
                _LAST_FALLBACK_SIG = fb_sig
        except Exception as e:
            log.warning("fallback cache failed: %s", e)


@asynccontextmanager
async def lifespan(_app: FastAPI):
    load_config()
    t = asyncio.create_task(_ensure_ack_cache())
    _BG_TASKS.add(t)
    t.add_done_callback(_BG_TASKS.discard)
    yield
    for bg in list(_BG_TASKS):
        bg.cancel()
    _sweep_tts_streams(max_age_s=-1.0)
    await close_shared_clients()
    await close_doubao_http_client()


_ALLOW_NON_LAN = os.environ.get("R1_ALLOW_NON_LAN", "0").strip() == "1"
_LAN_ORIGIN_RE = (
    r"^((chrome-extension|moz-extension|extension)://[A-Za-z0-9-]{8,64}|"
    r"https?://(localhost|127\.\d+\.\d+\.\d+|10\.\d+\.\d+\.\d+|"
    r"172\.(1[6-9]|2\d|3[01])\.\d+\.\d+|192\.168\.\d+\.\d+|"
    r"169\.254\.\d+\.\d+|\[::1\]|\[f[cd][0-9a-fA-F:]*\]|"
    r"\[fe[89abAB][0-9a-fA-F:]*\]|[A-Za-z0-9-]+\.local)(:\d+)?)$"
)


def _is_lan_ip(raw_ip: str) -> bool:
    s = (raw_ip or "").strip().strip("[]")
    if not s:
        return False
    if s in ("testclient", "localhost"):
        return True
    try:
        ip = ipaddress.ip_address(s.split("%", 1)[0])
        if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped:
            ip = ip.ipv4_mapped
        return ip.is_loopback or ip.is_private or ip.is_link_local
    except ValueError:
        return False


def _is_lan_origin(origin: str) -> bool:
    o = (origin or "").strip()
    if not o or o.lower() == "null":
        return True
    try:
        u = urlparse(o)
        if u.scheme in ("chrome-extension", "moz-extension", "extension"):
            return bool(re.fullmatch(r"[A-Za-z0-9-]{8,64}", u.netloc or ""))
        if u.scheme not in ("http", "https"):
            return False
        host = (u.hostname or "").lower()
    except Exception:
        return False
    if host == "localhost" or host.endswith(".local"):
        return True
    return _is_lan_ip(host)


app = FastAPI(title="R1 Voice Gateway", lifespan=lifespan)


@app.middleware("http")
async def _lan_only_guard(request: Request, call_next):
    if not _ALLOW_NON_LAN:
        peer = request.client.host if request.client else ""
        if not _is_lan_ip(peer):
            return JSONResponse({"ok": False, "error": "LAN access only"}, status_code=403)
        xff = request.headers.get("x-forwarded-for", "")
        if xff:
            for part in xff.split(","):
                if part.strip() and not _is_lan_ip(part):
                    return JSONResponse({"ok": False, "error": "LAN access only"}, status_code=403)
        origin = request.headers.get("origin", "")
        if origin and not _is_lan_origin(origin):
            return JSONResponse({"ok": False, "error": "LAN origin only"}, status_code=403)
    return await call_next(request)


app.add_middleware(
    CORSMiddleware,
    allow_origin_regex=_LAN_ORIGIN_RE if not _ALLOW_NON_LAN else r".*",
    allow_methods=["*"],
    allow_headers=["*"],
)


# ==================== 自带 Web 管理面板与配置 API ====================

@app.get("/", response_class=HTMLResponse)
async def webui_index():
    return HTMLResponse(GATEWAY_WEBUI_HTML)


@app.get("/api/config")
async def api_get_config():
    return {"ok": True, "config": load_config()}


@app.post("/api/config")
async def api_save_config(request: Request):
    try:
        body = await request.json()
    except Exception:
        return JSONResponse({"ok": False, "error": "invalid json"}, status_code=400)
    saved = save_config(body if isinstance(body, dict) else {})
    return {"ok": True, "config": saved}


@app.post("/api/local_speech/probe")
async def api_local_speech_probe(request: Request):
    try:
        body = await request.json()
    except Exception:
        body = {}
    if not isinstance(body, dict):
        body = {}
    raw_cfg = body.get("config") if isinstance(body.get("config"), dict) else {}
    patch = dict(raw_cfg)
    if body.get("url"):
        patch["local_speech_url"] = body["url"]
    if body.get("engine"):
        patch["local_tts_engine"] = body["engine"]
    cfg = _coerce_config({**load_config(), **patch})
    test_stream = body.get("test_stream", True) is not False
    res = await probe_local_speech(cfg, test_stream=test_stream, engine_override=str(body.get("engine") or ""))
    return JSONResponse(res, status_code=200 if res.get("ok") else 502)


@app.post("/api/test/asr")
async def api_test_asr(request: Request):
    try:
        body = await request.json()
    except Exception:
        return JSONResponse({"ok": False, "error": "invalid json"}, status_code=400)
    eng = str(body.get("engine") or "").strip().lower()
    req_mode = str(body.get("mode") or "speech").strip().lower()
    raw_cfg = body.get("config")
    cfg = _coerce_config({**load_config(), **(raw_cfg if isinstance(raw_cfg, dict) else {})})
    if eng == "doubao" and not pair_doubao_creds(cfg):
        return JSONResponse({"ok": False, "error": "请填写豆包 Token"}, status_code=400)
    if eng == "doubao_web" and not load_web_session():
        return JSONResponse({"ok": False, "error": "请先登录豆包网页账号"}, status_code=400)
    if eng == "sf" and not split_tokens(cfg.get("sf_api_key")):
        return JSONResponse({"ok": False, "error": "请填写硅基流动 API Key"}, status_code=400)
    if eng == "xf" and not pair_xf_creds(cfg):
        return JSONResponse({"ok": False, "error": "请填写讯飞 APPID / APIKey / APISecret"}, status_code=400)
    if eng == "local" and not normalize_local_url(cfg.get("local_speech_url")):
        return JSONResponse({"ok": False, "error": "请填写本地语音模型服务地址（如 http://192.168.1.11:8099）"}, status_code=400)
    if eng not in ("doubao", "doubao_ime", "doubao_web", "sf", "xf", "local"):
        return JSONResponse({"ok": False, "error": f"未知 ASR 引擎: {eng}"}, status_code=400)

    sample_text = "你好，语音测试"
    test_wav = b""
    use_speech = (req_mode != "probe")
    if use_speech:
        test_wav = await get_test_speech_wav(sample_text)
        if not test_wav:
            use_speech = False
    if not use_speech:
        test_wav = wrap_pcm_wav(bytes(9600))

    t0 = time.monotonic()
    try:
        recognized = ""
        if eng == "doubao":
            try:
                recognized = await asr_doubao(test_wav, cfg)
            except AsrNoSpeech:
                if use_speech:
                    raise RuntimeError("真实语音测试未识别出任何文字")
        elif eng == "doubao_ime":
            try:
                recognized = await asr_doubao_ime(test_wav, cfg)
            except AsrNoSpeech:
                if use_speech:
                    raise RuntimeError("真实语音测试未识别出任何文字")
        elif eng == "doubao_web":
            try:
                recognized = await asr_doubao_web(test_wav, cfg, probe_mode=(not use_speech))
            except AsrNoSpeech:
                if use_speech:
                    raise RuntimeError("真实语音测试未识别出任何文字")
        elif eng == "sf":
            try:
                recognized = await asr_siliconflow(test_wav, cfg)
            except AsrNoSpeech:
                if use_speech:
                    raise RuntimeError("真实语音测试未识别出任何文字")
        elif eng == "xf":
            try:
                recognized = await asr_xfyun(test_wav, cfg)
            except AsrNoSpeech:
                if use_speech:
                    raise RuntimeError("真实语音测试未识别出任何文字")
        elif eng == "local":
            try:
                recognized = await asr_local(test_wav, cfg)
            except AsrNoSpeech:
                if use_speech:
                    raise RuntimeError("真实语音测试未识别出任何文字")

        latency_ms = int((time.monotonic() - t0) * 1000)
        if use_speech:
            if not (recognized or "").strip():
                return JSONResponse(
                    {"ok": False, "error": "真实语音测试未识别出文字", "latency_ms": latency_ms},
                    status_code=502,
                )
            return {
                "ok": True,
                "mode": "speech",
                "sample_text": sample_text,
                "recognized": recognized,
                "note": f"真实语音识别通过：「{recognized}」",
                "latency_ms": latency_ms,
            }
        note_map = {
            "doubao": "豆包流式 ASR 鉴权与建连通过（静音探活）",
            "doubao_ime": f"豆包输入法免费 ASR 建连通过（设备 {ime_creds_status().get('device_id','')}）",
            "doubao_web": "豆包网页账号 WSS 鉴权与首包确认通过",
            "sf": "硅基流动 ASR 接口校验通过（静音探活）",
            "xf": "讯飞 IAT WSS 鉴权与建连通过（静音探活）",
            "local": "本地模型服务 /asr 调用通过（静音探活）",
        }
        return {"ok": True, "mode": "probe", "note": note_map[eng], "latency_ms": latency_ms}
    except Exception as e:
        err_msg = str(e).strip() or type(e).__name__
        return JSONResponse({"ok": False, "error": err_msg, "latency_ms": int((time.monotonic() - t0) * 1000)}, status_code=502)


def _tts_media_type(engine: str, cfg: Dict[str, Any]) -> str:
    if engine == "doubao_web":
        return "audio/aac"
    if engine == "local" and str(cfg.get("local_tts_format") or "mp3").lower() == "wav":
        return "audio/wav"
    return "audio/mpeg"


@app.post("/api/test/tts")
async def api_test_tts(request: Request):
    try:
        body = await request.json()
    except Exception:
        return JSONResponse({"ok": False, "error": "invalid json"}, status_code=400)
    eng = str(body.get("engine") or "edge").strip().lower()
    text = str(body.get("text") or "你好，语音网关合成测试").strip()
    raw_cfg = body.get("config")
    cfg = _coerce_config({**load_config(), **(raw_cfg if isinstance(raw_cfg, dict) else {})})
    if eng == "doubao_web" and not load_web_session():
        return JSONResponse({"ok": False, "error": "请先登录豆包网页账号（可与 ASR 复用同一账号 Cookie）"}, status_code=400)
    if eng == "local" and not normalize_local_url(cfg.get("local_speech_url")):
        return JSONResponse({"ok": False, "error": "请填写本地语音模型服务地址（如 http://192.168.1.11:8099）"}, status_code=400)
    mp3, used = await run_tts_pipeline(text, cfg, force_engine=eng)
    if not mp3:
        return JSONResponse({"ok": False, "error": f"{eng} 合成失败，请检查凭据/登录态或网络"}, status_code=502)
    mtype = _tts_media_type(used, cfg)
    return Response(mp3, media_type=mtype, headers={"X-TTS-Engine": used})


@app.post("/api/test/llm")
async def api_test_llm(request: Request):
    try:
        body = await request.json()
    except Exception:
        return JSONResponse({"ok": False, "error": "invalid json"}, status_code=400)
    role = str(body.get("role") or "primary")
    raw_cfg = body.get("config")
    cfg = _coerce_config({**load_config(), **(raw_cfg if isinstance(raw_cfg, dict) else {})})
    if role == "backup":
        base = cfg["ai_backup_base_url"] or cfg["ai_base_url"]
        key = cfg["ai_backup_api_key"] or cfg["ai_api_key"]
        model = cfg["ai_backup_model"] or cfg["ai_model"]
    else:
        base, key, model = cfg["ai_base_url"], cfg["ai_api_key"], cfg["ai_model"]
    keys = split_tokens(key)
    if not (base and keys and model):
        return JSONResponse({"ok": False, "error": "Base URL / API Key / Model 未填写完整"}, status_code=400)
    t0 = time.monotonic()
    try:
        reply = await _ai_request(
            [{"role": "user", "content": "请仅回复OK两个字母"}],
            base, keys[0], model, temperature=0.2, max_tokens=32, timeout_s=12.0,
        )
        return {"ok": True, "reply": reply, "latency_ms": int((time.monotonic() - t0) * 1000)}
    except Exception as e:
        err_msg = str(e).strip() or type(e).__name__
        return JSONResponse({"ok": False, "error": err_msg, "latency_ms": int((time.monotonic() - t0) * 1000)}, status_code=502)


@app.post("/api/test/nlu")
async def api_test_nlu(request: Request):
    try:
        body = await request.json()
    except Exception:
        return JSONResponse({"ok": False, "error": "invalid json"}, status_code=400)
    text = str(body.get("text") or "").strip()
    has_ha = bool(body.get("has_ha", True))
    has_weather = bool(body.get("has_weather", True))
    raw_cfg = body.get("config")
    cfg = _coerce_config({**load_config(), **(raw_cfg if isinstance(raw_cfg, dict) else {})})
    res = await _nlu_process(text, cfg, conv_id="playground", has_ha=has_ha, has_weather=has_weather)
    return res


# ==================== 免费豆包双引擎账号/设备管理 API ====================

@app.get("/api/doubao_ime/status")
async def api_doubao_ime_status():
    return {"ok": True, **ime_creds_status()}


@app.post("/api/doubao_ime/reset")
async def api_doubao_ime_reset():
    try:
        creds = await ensure_ime_creds(force_reregister=True, force_refresh_token=True)
        return {"ok": True, "device_id": creds.get("device_id", ""), "has_token": bool(creds.get("token"))}
    except Exception as e:
        return JSONResponse({"ok": False, "error": str(e)}, status_code=502)


@app.get("/api/doubao_web/status")
async def api_doubao_web_status():
    return {"ok": True, **web_session_status()}


@app.post("/api/doubao_web/qr/start")
async def api_doubao_web_qr_start():
    try:
        res = await start_web_qr_login()
        return {"ok": True, **res}
    except Exception as e:
        err_msg = str(e).strip() or type(e).__name__
        return JSONResponse({"ok": False, "error": err_msg}, status_code=502)


@app.get("/api/doubao_web/qr/poll")
async def api_doubao_web_qr_poll(flow_id: str = ""):
    if not (flow_id or "").strip():
        return JSONResponse({"ok": False, "error": "缺少 flow_id"}, status_code=400)
    try:
        res = await poll_web_qr_login(flow_id)
        return {"ok": True, **res}
    except Exception as e:
        err_msg = str(e).strip() or type(e).__name__
        return JSONResponse({"ok": False, "error": err_msg}, status_code=502)


@app.delete("/api/doubao_web/qr")
async def api_doubao_web_qr_cancel(flow_id: str = ""):
    cancel_web_qr_login(flow_id)
    return {"ok": True}


@app.get("/api/doubao_web/extension.zip")
async def api_doubao_web_extension_zip(request: Request):
    proto = (request.headers.get("x-forwarded-proto") or "").split(",")[0].strip().lower()
    if proto not in ("http", "https"):
        proto = request.url.scheme
    host = (request.headers.get("x-forwarded-host") or request.headers.get("host") or "").split(",")[0].strip()
    gw_url = f"{proto}://{host}" if host else str(request.base_url).rstrip("/")
    try:
        data = build_extension_zip(gw_url)
    except Exception as e:
        return JSONResponse({"ok": False, "error": str(e)}, status_code=400)
    return Response(
        content=data,
        media_type="application/zip",
        headers={
            "Content-Disposition": 'attachment; filename="r1-doubao-cookie-ext.zip"',
            "Cache-Control": "no-store",
        },
    )


@app.get("/api/doubao_web/pending_cookie")
async def api_doubao_web_pending_get():
    return {"ok": True, **get_pending_web_cookie()}


@app.post("/api/doubao_web/pending_cookie")
async def api_doubao_web_pending_post(request: Request):
    try:
        body = await request.json()
        raw = str(body.get("cookie") or body.get("raw") or "").strip()
        did = str(body.get("device_id") or "").strip()
        wid = str(body.get("web_id") or "").strip()
        src = str(body.get("source") or "extension").strip()
        summary = stage_pending_web_cookie(raw, device_id=did, web_id=wid, source=src)
        return {"ok": True, **summary}
    except Exception as e:
        return JSONResponse({"ok": False, "error": str(e)}, status_code=400)


@app.post("/api/doubao_web/pending_cookie/apply")
async def api_doubao_web_pending_apply():
    try:
        sess = await apply_pending_web_cookie()
        return {"ok": True, "session": sess}
    except Exception as e:
        return JSONResponse({"ok": False, "error": str(e)}, status_code=400)


@app.delete("/api/doubao_web/pending_cookie")
async def api_doubao_web_pending_delete():
    clear_pending_web_cookie()
    return {"ok": True, **get_pending_web_cookie()}


@app.post("/api/doubao_web/import")
async def api_doubao_web_import(request: Request):
    try:
        body = await request.json()
        raw = str(body.get("cookie") or body.get("raw") or "").strip()
        did = str(body.get("device_id") or "").strip()
        wid = str(body.get("web_id") or "").strip()
        sess = await import_web_session(raw, device_id=did, web_id=wid)
        return {"ok": True, "session": sess}
    except Exception as e:
        return JSONResponse({"ok": False, "error": str(e)}, status_code=400)


@app.post("/api/doubao_web/logout")
async def api_doubao_web_logout():
    clear_web_session()
    return {"ok": True, "session": web_session_status()}


# ==================== ASR / TTS / ACK 网关标准接口 ====================

@app.post("/asr")
async def asr(request: Request, audio: UploadFile = File(...)):
    t0 = time.monotonic()
    data = await audio.read()
    if not data:
        return JSONResponse({"error": "empty audio"}, status_code=400)
    cfg = _effective_cfg(request)
    force_engine = request.query_params.get("engine", "").strip().lower()
    text, eng, status = await run_asr_pipeline(data, cfg, force_engine=force_engine)
    elapsed_ms = int((time.monotonic() - t0) * 1000)
    if status == "ok":
        log.info("asr done: engine=%s total=%dms text=%r", eng, elapsed_ms, text[:32])
        return {"text": text, "engine": eng}
    if status == "no_speech":
        log.info("asr no speech total=%dms", elapsed_ms)
        return {"text": "", "reason": "no_speech"}
    if status == "no_engine":
        return JSONResponse({"error": "no asr engine configured in gateway"}, status_code=503)
    log.warning("asr all engines failed total=%dms", elapsed_ms)
    return JSONResponse({"error": "all asr engines failed"}, status_code=503)


@app.websocket("/asr_stream")
async def asr_stream(ws: WebSocket):
    """端到端实时流式 ASR：接收 16kHz/16bit/mono 裸 PCM 二进制帧，收到 {"event":"stop"} 后返回 final JSON。"""
    await ws.accept()
    t0 = time.monotonic()
    t_stop: Optional[float] = None
    cfg = load_config()
    force_engine = ws.query_params.get("engine", "").strip().lower()
    pcm_queue: asyncio.Queue = asyncio.Queue()
    got_audio = False
    total_bytes = 0
    max_pcm_bytes = 2 * 1024 * 1024

    pipeline_task = asyncio.create_task(run_asr_stream_pipeline(pcm_queue, cfg, force_engine=force_engine))

    async def _pump_in() -> None:
        nonlocal got_audio, total_bytes, t_stop
        try:
            while True:
                msg = await ws.receive()
                if msg.get("type") == "websocket.disconnect":
                    break
                raw_bytes = msg.get("bytes")
                if raw_bytes:
                    if total_bytes + len(raw_bytes) <= max_pcm_bytes:
                        pcm_queue.put_nowait(raw_bytes)
                        total_bytes += len(raw_bytes)
                        got_audio = True
                    continue
                raw_text = msg.get("text")
                if raw_text:
                    try:
                        obj = json.loads(raw_text)
                        ev = str(obj.get("event") or "").strip().lower()
                        if ev in ("stop", "finish", "end", "eos"):
                            t_stop = time.monotonic()
                            break
                    except Exception:
                        pass
        except WebSocketDisconnect:
            pass
        except Exception as e:
            log.info("asr_stream recv closed: %s", e)
        finally:
            if t_stop is None:
                t_stop = time.monotonic()
            pcm_queue.put_nowait(None)

    pump_task = asyncio.create_task(_pump_in())
    try:
        done, _ = await asyncio.wait(
            {pipeline_task, pump_task},
            return_when=asyncio.FIRST_COMPLETED,
        )
        if pipeline_task not in done:
            text, eng, status = await pipeline_task
        else:
            text, eng, status = pipeline_task.result()
            if not pump_task.done():
                pump_task.cancel()
                await asyncio.gather(pump_task, return_exceptions=True)
        now = time.monotonic()
        elapsed_ms = int((now - t0) * 1000)
        after_stop_ms = int((now - t_stop) * 1000) if t_stop is not None else elapsed_ms
        if after_stop_ms < 0:
            after_stop_ms = 0
        if not got_audio and status != "no_engine":
            status = "no_speech"
            text = ""
            eng = ""
        log.info(
            "asr_stream done: status=%s engine=%s bytes=%d after_stop=%dms total=%dms text=%r",
            status, eng, total_bytes, after_stop_ms, elapsed_ms, text[:32],
        )
        try:
            await ws.send_text(json.dumps({
                "event": "final",
                "text": text,
                "engine": eng,
                "status": status,
                "after_stop_ms": after_stop_ms,
                "elapsed_ms": elapsed_ms,
            }, ensure_ascii=False))
        except Exception:
            pass
    except Exception as e:
        log.warning("asr_stream failed: %s", e)
        try:
            await ws.send_text(json.dumps({
                "event": "final",
                "text": "",
                "engine": "",
                "status": "error",
                "error": str(e)[:160],
                "elapsed_ms": int((time.monotonic() - t0) * 1000),
            }, ensure_ascii=False))
        except Exception:
            pass
    finally:
        for t in (pump_task, pipeline_task):
            if not t.done():
                t.cancel()
        await asyncio.gather(pump_task, pipeline_task, return_exceptions=True)
        try:
            await ws.close()
        except Exception:
            pass


@app.post("/tts")
async def tts(text: str, request: Request):
    t0 = time.monotonic()
    cfg = _effective_cfg(request)
    force_engine = request.query_params.get("engine", "").strip()
    voice_override = request.query_params.get("voice", "").strip()
    if cfg.get("allow_header_override"):
        if not force_engine and request.headers.get("X-TTS-Engine"):
            force_engine = request.headers.get("X-TTS-Engine", "").strip().lower()
        if not voice_override:
            if force_engine == "edge":
                voice_override = request.headers.get("X-Edge-Voice") or ""
            elif force_engine == "xf":
                voice_override = request.headers.get("X-XF-Voice") or ""
    mp3, used = await run_tts_pipeline(text, cfg, force_engine=force_engine, voice_override=voice_override)
    if mp3 is not None:
        mtype = _tts_media_type(used, cfg)
        return Response(mp3, media_type=mtype, headers={"X-TTS-Engine": used})
    log.warning("tts all engines failed %dms", int((time.monotonic() - t0) * 1000))
    return JSONResponse({"error": "all tts engines failed"}, status_code=503)


@app.post("/tts_request")
async def tts_request(text: str, request: Request):
    cfg = _effective_cfg(request)
    chain = cfg.get("tts_chain") or ["edge"]
    primary = chain[0]
    voice = primary_voice_for_tts(primary, cfg, request.query_params.get("voice", ""))

    mtype = _tts_media_type(primary, cfg)
    q: asyncio.Queue = asyncio.Queue(maxsize=256)
    sid = secrets.token_urlsafe(16)

    def _safe_end() -> None:
        try:
            q.put_nowait(None)
        except asyncio.QueueFull:
            pass

    async def _produce():
        sent_any = False
        try:
            if is_tts_stream_enabled(primary, cfg) and (
                primary == "edge"
                or (primary == "doubao_web" and load_web_session())
                or (primary == "doubao" and pair_doubao_creds(cfg, for_tts=True))
                or (primary == "xf" and pair_xf_creds(cfg))
                or (primary == "local" and bool(normalize_local_url(cfg.get("local_speech_url"))))
            ):
                buf = bytearray()
                if primary == "doubao_web":
                    ckey = tts_cache_key(
                        primary,
                        f"{voice}|{cfg.get('doubao_web_tts_format','aac')}|{cfg.get('doubao_web_tts_speed',0.0)}|{cfg.get('doubao_web_tts_pitch',0.0)}",
                        text,
                    )
                elif primary == "doubao":
                    ckey = tts_cache_key(primary, f"{voice}|{cfg.get('doubao_tts_resource','')}", text)
                else:
                    ckey = tts_cache_key(primary, voice, text)
                cached = tts_cache_get(ckey)
                if cached is not None:
                    await q.put(cached)
                    sent_any = True
                    return
                async for chunk in stream_tts_chunks(primary, text, cfg, voice_override=voice):
                    await q.put(chunk)
                    sent_any = True
                    buf += chunk
                if len(buf) >= 64:
                    tts_cache_put(ckey, bytes(buf))
                    return
                raise RuntimeError(f"{primary} tts stream empty")
            mp3, used = await run_tts_pipeline(text, cfg)
            if mp3:
                if used == "doubao_web":
                    _TTS_STREAMS.get(sid, {})["media_type"] = "audio/aac"
                elif sid in _TTS_STREAMS:
                    _TTS_STREAMS[sid]["media_type"] = _tts_media_type(used, cfg)
                if sid in _TTS_STREAMS:
                    _TTS_STREAMS[sid]["engine"] = used
                await q.put(mp3)
                sent_any = True
        except Exception as e:
            if sent_any:
                log.warning("tts_request primary(%s) failed mid-stream (%s), aborting without double audio", primary, e)
            else:
                log.warning("tts_request primary(%s) failed (%s), fallback chain", primary, e)
                mp3, used = await run_tts_pipeline(text, cfg)
                if mp3:
                    if sid in _TTS_STREAMS:
                        _TTS_STREAMS[sid]["media_type"] = _tts_media_type(used, cfg)
                        _TTS_STREAMS[sid]["engine"] = used
                    await q.put(mp3)
        finally:
            _safe_end()

    task = asyncio.ensure_future(_produce())
    _TTS_STREAMS[sid] = {"q": q, "task": task, "ts": time.monotonic(), "media_type": mtype, "engine": primary}
    _sweep_tts_streams()
    return {"id": sid, "engine": primary}


@app.get("/tts_stream")
async def tts_stream(id: str = ""):
    _sweep_tts_streams()
    st = _TTS_STREAMS.pop(id, None)
    if st is None:
        return JSONResponse({"error": "invalid or expired handle"}, status_code=404)

    async def gen():
        try:
            while True:
                try:
                    chunk = await asyncio.wait_for(st["q"].get(), timeout=120.0)
                except asyncio.TimeoutError:
                    break
                if chunk is None:
                    break
                yield chunk
        finally:
            task = st.get("task")
            if task is not None and not task.done():
                task.cancel()

    return StreamingResponse(
        gen(),
        media_type=st.get("media_type", "audio/mpeg"),
        headers={"X-TTS-Engine": st.get("engine", "")},
    )


@app.get("/ack")
async def ack(request: Request):
    cfg = _effective_cfg(request)
    chain = cfg.get("tts_chain") or ["edge"]
    primary = chain[0]
    voice = primary_voice_for_tts(primary, cfg)
    suffix = "_" + hashlib.md5(f"{primary}:{voice}".encode("utf-8")).hexdigest()[:8]
    ack_texts = cfg.get("ack_texts") or ["我在"]
    files = [_ack_file(i, suffix) for i in range(len(ack_texts))]
    existing = [f for f in files if f.exists()]
    if not existing:
        try:
            ACK_DIR.mkdir(parents=True, exist_ok=True)
            for i, txt in enumerate(ack_texts):
                mp3, _ = await run_tts_pipeline(txt, cfg)
                if mp3:
                    _write_bytes_atomic(files[i], mp3)
            existing = [f for f in files if f.exists()]
        except Exception as e:
            log.warning("ack gen failed: %s", e)
    if not existing:
        await _ensure_ack_cache(cfg)
        existing = [f for f in (_ack_file(i) for i in range(len(ack_texts))) if f.exists()]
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


# ==================== NLU + HA + AI 大模型兜底 ====================

def _norm_chat_url(base_url: str) -> str:
    u = (base_url or "").strip().rstrip("/")
    if not u:
        return ""
    if not u.endswith("/chat/completions"):
        u += "/chat/completions"
    return u


def _ai_hist(conv_id: str, system_prompt: str) -> List[Dict[str, str]]:
    hist = AI_HISTORY.get(conv_id)
    if hist is None:
        if len(AI_HISTORY) >= AI_CONVS_MAX:
            AI_HISTORY.pop(next(iter(AI_HISTORY)), None)
        hist = [{"role": "system", "content": system_prompt}]
        AI_HISTORY[conv_id] = hist
    else:
        hist[0] = {"role": "system", "content": system_prompt}
    return hist


async def _ai_request(msgs: List[Dict[str, str]], base_url: str, api_key: str, model: str,
                      temperature: float = 0.7, max_tokens: int = 1024, timeout_s: float = 12.0) -> str:
    endpoint = _norm_chat_url(base_url)
    c = get_http_client()
    resp = await c.post(
        endpoint,
        headers={"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"},
        json={"model": model, "messages": msgs, "temperature": temperature, "max_tokens": max_tokens},
        timeout=httpx.Timeout(timeout_s, connect=4.0),
    )
    if resp.status_code != 200:
        raise RuntimeError(f"ai http {resp.status_code}: {resp.text[:160]}")
    content = ((resp.json().get("choices") or [{}])[0].get("message") or {}).get("content", "")
    if not str(content).strip():
        raise RuntimeError("empty ai reply")
    return str(content).strip()


def _ai_ready(cfg: Dict[str, Any]) -> bool:
    return bool(cfg.get("ai_enabled") and cfg.get("ai_base_url")
                and split_tokens(cfg.get("ai_api_key")) and cfg.get("ai_model"))


async def _ai_chat(text: str, conv_id: str, cfg: Dict[str, Any]) -> Dict[str, Any]:
    hist = _ai_hist(conv_id, cfg.get("ai_prompt") or "")
    hist.append({"role": "user", "content": text})
    rounds = int(cfg.get("chat_rounds", 5))
    msgs = hist if len(hist) <= 2 else hist[:1] + hist[-(rounds * 2):]
    temp = float(cfg.get("ai_temperature", 0.7))
    max_tok = int(cfg.get("ai_max_tokens", 1024))

    keys = split_tokens(cfg.get("ai_api_key"))
    raw_reply = ""
    last_err: Optional[Exception] = None
    for k in keys:
        try:
            raw_reply = await _ai_request(msgs, cfg["ai_base_url"], k, cfg["ai_model"], temp, max_tok, 12.0)
            break
        except Exception as e:
            last_err = e

    if not raw_reply and cfg.get("ai_backup_enabled"):
        bk_base = cfg.get("ai_backup_base_url") or cfg.get("ai_base_url")
        bk_keys = split_tokens(cfg.get("ai_backup_api_key")) or keys
        bk_model = cfg.get("ai_backup_model") or cfg.get("ai_model")
        if bk_base and bk_keys and bk_model:
            for k in bk_keys:
                try:
                    raw_reply = await _ai_request(msgs, bk_base, k, bk_model, temp, max_tok, 8.0)
                    break
                except Exception as e:
                    last_err = e

    if not raw_reply:
        hist.pop()
        raise last_err or RuntimeError("ai failed")

    cmd_res = parse_llm_command(raw_reply, text)
    clean_text = cmd_res["clean_reply"]
    hist.append({"role": "assistant", "content": clean_text})

    cmd = cmd_res.get("command")
    if cmd:
        cmd["source"] = "ai"
        cmd["conversation_id"] = conv_id
        return cmd
    return {"type": "reply", "route": "REPLY", "text": clean_text, "source": "ai", "conversation_id": conv_id}


async def _nlu_process(text: str, cfg: Dict[str, Any], conv_id: str = "ai-default",
                       has_ha: bool = True, has_weather: bool = True) -> Dict[str, Any]:
    if cfg.get("nlu_enabled", True):
        r = nlu_decide(text, has_ha=has_ha, has_weather=has_weather)
        if r:
            r["conversation_id"] = conv_id
            return r

    # NLU 未命中即说明无设备控制/家居控制意图，纯送大模型兜底（主模型 + 备用模型）
    if _ai_ready(cfg):
        try:
            return await _ai_chat(text, conv_id, cfg)
        except Exception as e:
            log.warning("ai fallback failed: %s", e)
            return {"type": "reply", "route": "REPLY", "text": "大模型暂时开小差了，请稍后再试",
                    "source": "ai", "conversation_id": conv_id}
    return {"type": "none", "route": "FALLBACK", "text": "", "source": "nlu", "conversation_id": conv_id}


@app.post("/nlu")
async def nlu(text: str, request: Request):
    t0 = time.monotonic()
    cfg = _effective_cfg(request)
    conv_id = (request.headers.get("X-Conversation-Id") or "").strip() or "ai-default"
    has_ha = request.headers.get("X-Has-Ha", "1") != "0"
    has_weather = request.headers.get("X-Has-Weather", "1") != "0"
    res = await _nlu_process(text, cfg, conv_id=conv_id, has_ha=has_ha, has_weather=has_weather)
    log.info("nlu done: route=%s source=%s %dms text=%r",
             res.get("route", res.get("type", "?")), res.get("source", "?"),
             int((time.monotonic() - t0) * 1000), text[:32])
    return res


def _drain_sentences(buf: str, min_len: int = 6, early: bool = False):
    pat = _SENT_PUNCT_EARLY if early else _SENT_PUNCT
    out: List[str] = []
    pos = 0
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


def _trim_hist(hist: List[Dict[str, str]], rounds: int) -> None:
    keep = max(0, rounds) * 2
    if keep == 0:
        del hist[1:]
    elif len(hist) > 1 + keep:
        del hist[1:len(hist) - keep]


async def _ai_chat_stream(text: str, conv_id: str, cfg: Dict[str, Any],
                          cmd_out: Optional[List[Dict[str, Any]]] = None):
    hist = _ai_hist(conv_id, cfg.get("ai_prompt") or "")
    rounds = int(cfg.get("chat_rounds", 5))
    msgs = list(hist if len(hist) <= 2 else hist[:1] + hist[-(rounds * 2):])
    msgs.append({"role": "user", "content": text})
    temp = float(cfg.get("ai_temperature", 0.7))
    max_tok = int(cfg.get("ai_max_tokens", 1024))

    attempts: List[tuple] = []
    keys = split_tokens(cfg.get("ai_api_key"))
    for k in keys:
        attempts.append((cfg["ai_base_url"], k, cfg["ai_model"], 17.0))
    if cfg.get("ai_backup_enabled"):
        bk_base = cfg.get("ai_backup_base_url") or cfg.get("ai_base_url")
        bk_keys = split_tokens(cfg.get("ai_backup_api_key")) or keys
        bk_model = cfg.get("ai_backup_model") or cfg.get("ai_model")
        if bk_base and bk_keys and bk_model:
            for k in bk_keys:
                attempts.append((bk_base, k, bk_model, 12.0))

    produced: List[str] = []
    last_err: Optional[Exception] = None
    c = get_http_client()
    for base_u, key, model, t_out in attempts:
        try:
            async with c.stream(
                "POST", _norm_chat_url(base_u),
                headers={"Authorization": f"Bearer {key}", "Content-Type": "application/json"},
                json={"model": model, "messages": msgs,
                      "temperature": temp, "max_tokens": max_tok, "stream": True},
                timeout=httpx.Timeout(t_out, connect=4.0),
            ) as resp:
                    if resp.status_code != 200:
                        raise RuntimeError(f"ai http {resp.status_code}")
                    buf = ""
                    first_out = False
                    cmd_gate_open = False
                    cmd_capturing = False
                    async for line in resp.aiter_lines():
                        if not line.startswith("data:"):
                            continue
                        pl = line[5:].strip()
                        if pl == "[DONE]":
                            break
                        try:
                            obj = json.loads(pl)
                        except ValueError:
                            continue
                        delta = ((obj.get("choices") or [{}])[0].get("delta") or {}).get("content") or ""
                        if not delta:
                            continue
                        buf += delta
                        if cmd_capturing:
                            continue
                        if not first_out and not cmd_gate_open:
                            ls = buf.lstrip()
                            if ls.startswith("["):
                                end_b = ls.find("]")
                                if end_b >= 0:
                                    cmd_gate_open = True
                                    # 在断句前完整解析并剥离前导 [CMD:...] 标签，防止内部逗号切开泄漏到 TTS
                                    parsed_cmd = parse_llm_command(ls, text)
                                    m_cmd = re.match(r"^\s*\[CMD:[^\]]*\]\s*", ls)
                                    if m_cmd:
                                        buf = ls[m_cmd.end():]
                                        if parsed_cmd.get("command") and cmd_out is not None:
                                            cmd_obj = dict(parsed_cmd["command"])
                                            cmd_obj["source"] = "ai"
                                            cmd_out.append(cmd_obj)
                                            cmd_capturing = True
                                            continue
                                elif len(ls) < 96:
                                    continue
                                else:
                                    cmd_gate_open = True
                            else:
                                cmd_gate_open = True
                        if first_out or cmd_gate_open:
                            clean_buf = re.sub(r"[*#`>]+", "", buf)
                            sents, buf = _drain_sentences(clean_buf, early=not first_out)
                            for s in sents:
                                if "[CMD:" in s:
                                    continue
                                first_out = True
                                produced.append(s)
                                yield s
                    if cmd_capturing and cmd_out:
                        clean_rest = re.sub(r"[*#`>\[\]]+", "", buf).strip()
                        if clean_rest:
                            cmd_out[-1]["text"] = clean_rest
                        hist.append({"role": "user", "content": text})
                        hist.append({"role": "assistant", "content": clean_rest or cmd_out[-1].get("text", "")})
                        _trim_hist(hist, rounds)
                        return
                    tail = re.sub(r"[*#`>]+", "", buf).strip()
                    if tail and not tail.lstrip().startswith("[CMD:") and "[CMD:" not in tail:
                        produced.append(tail)
                        yield tail
            if produced:
                hist.append({"role": "user", "content": text})
                hist.append({"role": "assistant", "content": "".join(produced)})
                _trim_hist(hist, rounds)
                return
        except Exception as e:
            last_err = e
            if produced:
                hist.append({"role": "user", "content": text})
                hist.append({"role": "assistant", "content": "".join(produced)})
                _trim_hist(hist, rounds)
                return
    raise last_err or RuntimeError("ai stream failed")


@app.post("/nlu_stream")
async def nlu_stream(text: str, request: Request):
    cfg = _effective_cfg(request)
    conv_id = (request.headers.get("X-Conversation-Id") or "").strip() or "ai-default"
    has_ha = request.headers.get("X-Has-Ha", "1") != "0"
    has_weather = request.headers.get("X-Has-Weather", "1") != "0"

    async def ev(name: str, obj: Any) -> str:
        return f"event: {name}\ndata: {json.dumps(obj, ensure_ascii=False)}\n\n"

    async def _gen():
        pipe_q = None
        try:
            if cfg.get("nlu_enabled", True):
                r = nlu_decide(text, has_ha=has_ha, has_weather=has_weather)
                if r:
                    r["conversation_id"] = conv_id
                    yield await ev("result", r)
                    return

            if not _ai_ready(cfg) or not cfg.get("ai_stream", True):
                res = await _nlu_process(text, cfg, conv_id=conv_id, has_ha=has_ha, has_weather=has_weather)
                yield await ev("result", res)
                return

            tts_chain = cfg.get("tts_chain") or ["edge"]
            primary_tts = tts_chain[0]
            _sweep_tts_streams()
            can_pipe_tts = is_tts_stream_enabled(primary_tts, cfg) and (
                primary_tts == "edge"
                or (primary_tts == "doubao_web" and load_web_session())
                or (primary_tts == "doubao" and pair_doubao_creds(cfg, for_tts=True))
                or (primary_tts == "xf" and pair_xf_creds(cfg))
                or (primary_tts == "local" and bool(normalize_local_url(cfg.get("local_speech_url"))))
            )
            pipe_mtype = _tts_media_type(primary_tts, cfg)
            if can_pipe_tts:
                pipe_q = asyncio.Queue(maxsize=512)
                pipe_id = secrets.token_urlsafe(16)
                _TTS_STREAMS[pipe_id] = {
                    "q": pipe_q, "task": None, "ts": time.monotonic(),
                    "media_type": pipe_mtype, "engine": primary_tts,
                }
                yield await ev("tts", {"id": pipe_id, "engine": primary_tts})

            pipe_voice = primary_voice_for_tts(primary_tts, cfg)
            sent_q: Optional[asyncio.Queue] = None
            tts_task: Optional[asyncio.Task] = None
            if pipe_q is not None:
                sent_q = asyncio.Queue(maxsize=64)

                async def _tts_consumer() -> None:
                    assert sent_q is not None and pipe_q is not None
                    try:
                        while True:
                            sent = await sent_q.get()
                            if sent is None:
                                break
                            if primary_tts == "doubao_web":
                                ckey = tts_cache_key(
                                    primary_tts,
                                    f"{pipe_voice}|{cfg.get('doubao_web_tts_format','aac')}|{cfg.get('doubao_web_tts_speed',0.0)}|{cfg.get('doubao_web_tts_pitch',0.0)}",
                                    sent,
                                )
                            elif primary_tts == "doubao":
                                ckey = tts_cache_key(primary_tts, f"{pipe_voice}|{cfg.get('doubao_tts_resource','')}", sent)
                            else:
                                ckey = tts_cache_key(primary_tts, pipe_voice, sent)
                            cached = tts_cache_get(ckey)
                            if cached is not None:
                                await pipe_q.put(cached)
                                continue
                            buf = bytearray()
                            try:
                                async for ch in stream_tts_chunks(primary_tts, sent, cfg, voice_override=pipe_voice):
                                    await pipe_q.put(ch)
                                    buf += ch
                                if len(buf) >= 64:
                                    tts_cache_put(ckey, bytes(buf))
                            except Exception:
                                pass
                    finally:
                        try:
                            pipe_q.put_nowait(None)
                        except Exception:
                            pass

                tts_task = asyncio.create_task(_tts_consumer())
                if pipe_id in _TTS_STREAMS:
                    _TTS_STREAMS[pipe_id]["task"] = tts_task

            sentences = 0
            cmd_out: List[Dict[str, Any]] = []
            try:
                async for s in _ai_chat_stream(text, conv_id, cfg, cmd_out=cmd_out):
                    sentences += 1
                    yield await ev("sentence", {"text": s})
                    if sent_q is not None:
                        await sent_q.put(s)
            except Exception:
                if sentences == 0 and not cmd_out:
                    if tts_task is not None:
                        tts_task.cancel()
                    res = await _nlu_process(text, cfg, conv_id=conv_id, has_ha=has_ha, has_weather=has_weather)
                    yield await ev("result", res)
                elif cmd_out:
                    if tts_task is not None:
                        tts_task.cancel()
                    cmd_obj = cmd_out[0]
                    cmd_obj["conversation_id"] = conv_id
                    yield await ev("result", cmd_obj)
                else:
                    yield await ev("done", {"source": "ai", "conversation_id": conv_id, "partial": True})
                return
            finally:
                if sent_q is not None:
                    try:
                        sent_q.put_nowait(None)
                    except Exception:
                        if tts_task is not None:
                            tts_task.cancel()
            if cmd_out and sentences == 0:
                if tts_task is not None:
                    tts_task.cancel()
                if pipe_q is not None:
                    try:
                        pipe_q.put_nowait(None)
                    except Exception:
                        pass
                cmd_obj = cmd_out[0]
                cmd_obj["conversation_id"] = conv_id
                yield await ev("result", cmd_obj)
                return
            if sentences:
                yield await ev("done", {"source": "ai", "conversation_id": conv_id})
                return
            yield await ev("result", await _nlu_process(text, cfg, conv_id=conv_id, has_ha=has_ha, has_weather=has_weather))
        except Exception as e:
            log.warning("nlu_stream error: %s", e)
            yield await ev("result", {"type": "none", "stream_error": 1})
        finally:
            if pipe_q is not None and tts_task is None:
                try:
                    pipe_q.put_nowait(None)
                except Exception:
                    pass

    return StreamingResponse(_gen(), media_type="text/event-stream")


# ==================== 健康检查 ====================

@app.get("/health")
async def health():
    cfg = load_config()
    ack_texts = cfg.get("ack_texts") or ["我在"]
    ack_n = sum(1 for i in range(len(ack_texts)) if _ack_file(i).exists())
    ws_st = web_session_status()
    try:
        import opuslib  # noqa: F401
        ime_ok = True
    except Exception:
        ime_ok = False
    return {
        "ok": True,
        "config_managed": True,
        "doubao_asr": bool(pair_doubao_creds(cfg, for_tts=False)),
        "doubao_ime_asr": ime_ok and ("doubao_ime" in (cfg.get("asr_chain") or [])),
        "doubao_web_asr": bool(ws_st["logged"]),
        "doubao_web_logged": bool(ws_st["logged"]),
        "doubao_web_nickname": ws_st["nickname"],
        "sf_asr": bool(split_tokens(cfg.get("sf_api_key"))),
        "xf_asr": bool(pair_xf_creds(cfg)),
        "local_asr": bool(normalize_local_url(cfg.get("local_speech_url"))),
        "doubao_tts": bool(pair_doubao_creds(cfg, for_tts=True)),
        "doubao_web_tts": bool(ws_st["logged"]),
        "xf_tts": bool(pair_xf_creds(cfg)),
        "local_tts": bool(normalize_local_url(cfg.get("local_speech_url"))),
        "local_speech_url": normalize_local_url(cfg.get("local_speech_url")),
        "asr_mode": cfg.get("asr_mode", "race"),
        "asr_chain": cfg.get("asr_chain", []),
        "tts_chain": cfg.get("tts_chain", []),
        "nlu_enabled": bool(cfg.get("nlu_enabled", True)),
        "ai_enabled": _ai_ready(cfg),
        "ack_cached": ack_n,
        "fallback_cached": _fallback_file().exists(),
    }
