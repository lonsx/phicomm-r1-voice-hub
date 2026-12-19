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

import httpx
from fastapi import FastAPI, File, Request, UploadFile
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
from doubao_free import (
    clear_web_session,
    doubao_web_qr_check,
    doubao_web_qr_start,
    doubao_web_tts_chunks,
    ensure_ime_creds,
    ime_creds_status,
    import_web_session,
    load_web_session,
    web_session_status,
)
from nlu_engine import decide as nlu_decide, is_meta_question, parse_llm_command
from speech_engines import (
    AsrNoSpeech,
    asr_doubao,
    asr_doubao_ime,
    asr_doubao_web,
    asr_siliconflow,
    asr_xfyun,
    edge_tts_chunks,
    primary_voice_for_tts,
    run_asr_pipeline,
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


async def _ensure_ack_cache(cfg: Optional[Dict[str, Any]] = None) -> None:
    use_cfg = cfg or load_config()
    ACK_DIR.mkdir(parents=True, exist_ok=True)
    ack_texts = use_cfg.get("ack_texts") or ["我在"]
    for i, txt in enumerate(ack_texts):
        dst = _ack_file(i)
        if not dst.exists():
            try:
                mp3, _ = await run_tts_pipeline(txt, use_cfg, force_engine="edge")
                if mp3:
                    tmp = dst.with_suffix(".tmp")
                    tmp.write_bytes(mp3)
                    tmp.replace(dst)
            except Exception as e:
                log.warning("ack cache %d failed: %s", i, e)
    fb = _fallback_file()
    if not fb.exists():
        try:
            mp3, _ = await run_tts_pipeline(use_cfg.get("fallback_text") or "网络故障，请稍后重试",
                                            use_cfg, force_engine="edge")
            if mp3:
                tmp = fb.with_suffix(".tmp")
                tmp.write_bytes(mp3)
                tmp.replace(fb)
        except Exception as e:
            log.warning("fallback cache failed: %s", e)


@asynccontextmanager
async def lifespan(_app: FastAPI):
    load_config()
    asyncio.create_task(_ensure_ack_cache())
    yield


app = FastAPI(title="R1 Voice Gateway", lifespan=lifespan)
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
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


@app.post("/api/test/asr")
async def api_test_asr(request: Request):
    body = await request.json()
    eng = str(body.get("engine") or "").strip().lower()
    raw_cfg = body.get("config")
    cfg = _coerce_config({**load_config(), **(raw_cfg if isinstance(raw_cfg, dict) else {})})
    silent_wav = wrap_pcm_wav(bytes(9600))
    t0 = time.monotonic()
    try:
        if eng == "doubao":
            if not pair_doubao_creds(cfg):
                return JSONResponse({"ok": False, "error": "请填写豆包 Token"}, status_code=400)
            try:
                await asr_doubao(silent_wav, cfg)
            except AsrNoSpeech:
                pass
            return {"ok": True, "note": "豆包流式 ASR 鉴权与建连通过", "latency_ms": int((time.monotonic() - t0) * 1000)}
        if eng == "doubao_ime":
            try:
                await asr_doubao_ime(silent_wav, cfg)
            except AsrNoSpeech:
                pass
            st = ime_creds_status()
            return {"ok": True, "note": f"豆包输入法免费 ASR 建连通过（设备 {st.get('device_id','')}）", "latency_ms": int((time.monotonic() - t0) * 1000)}
        if eng == "doubao_web":
            if not load_web_session():
                return JSONResponse({"ok": False, "error": "请先扫码登录豆包网页账号"}, status_code=400)
            try:
                await asr_doubao_web(silent_wav, cfg)
            except AsrNoSpeech:
                pass
            return {"ok": True, "note": "豆包网页账号 WSS 鉴权与建连通过", "latency_ms": int((time.monotonic() - t0) * 1000)}
        if eng == "sf":
            if not split_tokens(cfg.get("sf_api_key")):
                return JSONResponse({"ok": False, "error": "请填写硅基流动 API Key"}, status_code=400)
            try:
                await asr_siliconflow(silent_wav, cfg)
            except AsrNoSpeech:
                pass
            return {"ok": True, "note": "硅基流动 ASR 接口校验通过", "latency_ms": int((time.monotonic() - t0) * 1000)}
        if eng == "xf":
            if not pair_xf_creds(cfg):
                return JSONResponse({"ok": False, "error": "请填写讯飞 APPID / APIKey / APISecret"}, status_code=400)
            try:
                await asr_xfyun(silent_wav, cfg)
            except AsrNoSpeech:
                pass
            return {"ok": True, "note": "讯飞 IAT WSS 鉴权与建连通过", "latency_ms": int((time.monotonic() - t0) * 1000)}
        return JSONResponse({"ok": False, "error": f"未知 ASR 引擎: {eng}"}, status_code=400)
    except Exception as e:
        return JSONResponse({"ok": False, "error": str(e), "latency_ms": int((time.monotonic() - t0) * 1000)}, status_code=502)


@app.post("/api/test/tts")
async def api_test_tts(request: Request):
    body = await request.json()
    eng = str(body.get("engine") or "edge").strip().lower()
    text = str(body.get("text") or "你好，语音网关合成测试").strip()
    raw_cfg = body.get("config")
    cfg = _coerce_config({**load_config(), **(raw_cfg if isinstance(raw_cfg, dict) else {})})
    if eng == "doubao_web" and not load_web_session():
        return JSONResponse({"ok": False, "error": "请先扫码登录豆包网页账号（可与 ASR 复用同一账号 Cookie）"}, status_code=400)
    mp3, used = await run_tts_pipeline(text, cfg, force_engine=eng)
    if not mp3:
        return JSONResponse({"ok": False, "error": f"{eng} 合成失败，请检查凭据/登录态或网络"}, status_code=502)
    mtype = "audio/aac" if (used == "doubao_web" and cfg.get("doubao_web_tts_format") == "aac") else "audio/mpeg"
    return Response(mp3, media_type=mtype, headers={"X-TTS-Engine": used})


@app.post("/api/test/llm")
async def api_test_llm(request: Request):
    body = await request.json()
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
        return JSONResponse({"ok": False, "error": str(e), "latency_ms": int((time.monotonic() - t0) * 1000)}, status_code=502)


@app.post("/api/test/nlu")
async def api_test_nlu(request: Request):
    body = await request.json()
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


@app.post("/api/doubao_web/qr/get")
async def api_doubao_web_qr_get():
    try:
        return await doubao_web_qr_start()
    except Exception as e:
        return JSONResponse({"ok": False, "error": str(e)}, status_code=502)


@app.post("/api/doubao_web/qr/check")
async def api_doubao_web_qr_check(request: Request):
    try:
        body = await request.json()
    except Exception:
        body = {}
    token = str(body.get("token") or "").strip()
    try:
        return await doubao_web_qr_check(token)
    except Exception as e:
        return JSONResponse({"ok": False, "status": "error", "error": str(e)}, status_code=502)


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


@app.post("/tts")
async def tts(text: str, request: Request):
    t0 = time.monotonic()
    cfg = _effective_cfg(request)
    force_engine = request.query_params.get("engine", "").strip()
    voice_override = request.query_params.get("voice", "").strip()
    if cfg.get("allow_header_override"):
        if not force_engine and request.headers.get("X-TTS-Engine"):
            force_engine = request.headers.get("X-TTS-Engine", "")
        if not voice_override:
            voice_override = request.headers.get("X-Edge-Voice") or request.headers.get("X-XF-Voice") or ""
    mp3, used = await run_tts_pipeline(text, cfg, force_engine=force_engine, voice_override=voice_override)
    if mp3 is not None:
        mtype = "audio/aac" if (used == "doubao_web" and cfg.get("doubao_web_tts_format") == "aac") else "audio/mpeg"
        return Response(mp3, media_type=mtype, headers={"X-TTS-Engine": used})
    log.warning("tts all engines failed %dms", int((time.monotonic() - t0) * 1000))
    return JSONResponse({"error": "all tts engines failed"}, status_code=503)


@app.post("/tts_request")
async def tts_request(text: str, request: Request):
    cfg = _effective_cfg(request)
    chain = cfg.get("tts_chain") or ["edge"]
    primary = chain[0]
    voice = primary_voice_for_tts(primary, cfg, request.query_params.get("voice", ""))

    q: asyncio.Queue = asyncio.Queue(maxsize=256)
    sid = secrets.token_urlsafe(16)

    async def _produce():
        try:
            if primary == "edge":
                buf = bytearray()
                ckey = tts_cache_key("edge", voice, text)
                cached = tts_cache_get(ckey)
                if cached is not None:
                    await q.put(cached)
                    return
                async for chunk in edge_tts_chunks(text, voice):
                    await q.put(chunk)
                    buf += chunk
                if len(buf) >= 64:
                    tts_cache_put(ckey, bytes(buf))
                    return
                raise RuntimeError("edge stream empty")
            if primary == "doubao_web" and load_web_session():
                buf = bytearray()
                ckey = tts_cache_key(
                    "doubao_web",
                    f"{voice}|{cfg.get('doubao_web_tts_format','mp3')}|{cfg.get('doubao_web_tts_speed',0.0)}|{cfg.get('doubao_web_tts_pitch',0.0)}",
                    text,
                )
                cached = tts_cache_get(ckey)
                if cached is not None:
                    await q.put(cached)
                    return
                async for chunk in doubao_web_tts_chunks(text, cfg, voice_override=voice):
                    await q.put(chunk)
                    buf += chunk
                if len(buf) >= 64:
                    tts_cache_put(ckey, bytes(buf))
                    return
                raise RuntimeError("doubao_web tts stream empty")
            mp3, _ = await run_tts_pipeline(text, cfg)
            if mp3:
                await q.put(mp3)
        except Exception as e:
            log.warning("tts_request primary(%s) failed (%s), fallback chain", primary, e)
            mp3, _ = await run_tts_pipeline(text, cfg)
            if mp3:
                await q.put(mp3)
        finally:
            try:
                await q.put(None)
            except Exception:
                pass

    task = asyncio.ensure_future(_produce())
    _TTS_STREAMS[sid] = {"q": q, "task": task, "ts": time.monotonic()}
    now = time.monotonic()
    for k in list(_TTS_STREAMS):
        if now - _TTS_STREAMS[k]["ts"] > 300:
            old = _TTS_STREAMS.pop(k, None)
            if old and old.get("task") and not old["task"].done():
                old["task"].cancel()
    return {"id": sid, "engine": primary}


@app.get("/tts_stream")
async def tts_stream(id: str = ""):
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

    return StreamingResponse(gen(), media_type="audio/mpeg")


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
                    tmp = files[i].with_suffix(".tmp")
                    tmp.write_bytes(mp3)
                    tmp.replace(files[i])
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
    async with httpx.AsyncClient(timeout=httpx.Timeout(timeout_s, connect=4.0)) as c:
        resp = await c.post(
            endpoint,
            headers={"Authorization": f"Bearer {api_key}", "Content-Type": "application/json"},
            json={"model": model, "messages": msgs, "temperature": temperature, "max_tokens": max_tokens},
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


async def _ai_chat_stream(text: str, conv_id: str, cfg: Dict[str, Any]):
    hist = _ai_hist(conv_id, cfg.get("ai_prompt") or "")
    hist.append({"role": "user", "content": text})
    rounds = int(cfg.get("chat_rounds", 5))
    msgs = hist if len(hist) <= 2 else hist[:1] + hist[-(rounds * 2):]
    temp = float(cfg.get("ai_temperature", 0.7))
    max_tok = int(cfg.get("ai_max_tokens", 1024))
    keys = split_tokens(cfg.get("ai_api_key"))
    produced: List[str] = []
    try:
        async with httpx.AsyncClient(timeout=httpx.Timeout(17.0, connect=4.0)) as c:
            async with c.stream(
                "POST", _norm_chat_url(cfg["ai_base_url"]),
                headers={"Authorization": f"Bearer {keys[0]}", "Content-Type": "application/json"},
                json={"model": cfg["ai_model"], "messages": msgs,
                      "temperature": temp, "max_tokens": max_tok, "stream": True},
            ) as resp:
                if resp.status_code != 200:
                    raise RuntimeError(f"ai http {resp.status_code}")
                buf = ""
                first_out = False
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
                    if first_out or not buf.lstrip().startswith("[CMD:"):
                        clean_buf = re.sub(r"[*#`>]+", "", buf)
                        sents, buf = _drain_sentences(clean_buf, early=not first_out)
                        for s in sents:
                            first_out = True
                            produced.append(s)
                            yield s
                tail = re.sub(r"[*#`>]+", "", buf).strip()
                if tail:
                    produced.append(tail)
                    yield tail
        hist.append({"role": "assistant", "content": "".join(produced)})
    except Exception:
        if produced:
            hist.append({"role": "assistant", "content": "".join(produced)})
            return
        hist.pop()
        raise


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
            if tts_chain[0] == "edge":
                pipe_q = asyncio.Queue(maxsize=512)
                pipe_id = secrets.token_urlsafe(16)
                _TTS_STREAMS[pipe_id] = {"q": pipe_q, "task": None, "ts": time.monotonic()}
                yield await ev("tts", {"id": pipe_id})

            edge_voice = primary_voice_for_tts("edge", cfg)
            sentences = 0
            try:
                async for s in _ai_chat_stream(text, conv_id, cfg):
                    sentences += 1
                    yield await ev("sentence", {"text": s})
                    if pipe_q is not None:
                        ckey = tts_cache_key("edge", edge_voice, s)
                        cached = tts_cache_get(ckey)
                        if cached is not None:
                            await pipe_q.put(cached)
                        else:
                            buf = bytearray()
                            try:
                                async for ch in edge_tts_chunks(s, edge_voice):
                                    await pipe_q.put(ch)
                                    buf += ch
                                if len(buf) >= 64:
                                    tts_cache_put(ckey, bytes(buf))
                            except Exception:
                                pass
            except Exception:
                res = await _nlu_process(text, cfg, conv_id=conv_id, has_ha=has_ha, has_weather=has_weather)
                yield await ev("result", res)
                return
            if sentences:
                yield await ev("done", {"source": "ai", "conversation_id": conv_id})
                return
            yield await ev("result", await _nlu_process(text, cfg, conv_id=conv_id, has_ha=has_ha, has_weather=has_weather))
        except Exception as e:
            log.warning("nlu_stream error: %s", e)
            yield await ev("result", {"type": "none", "stream_error": 1})
        finally:
            if pipe_q is not None:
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
    return {
        "ok": True,
        "config_managed": True,
        "doubao_asr": bool(pair_doubao_creds(cfg, for_tts=False)),
        "doubao_ime_asr": True,
        "doubao_web_asr": bool(ws_st["logged"]),
        "doubao_web_logged": bool(ws_st["logged"]),
        "doubao_web_nickname": ws_st["nickname"],
        "sf_asr": bool(split_tokens(cfg.get("sf_api_key"))),
        "xf_asr": bool(pair_xf_creds(cfg)),
        "doubao_tts": bool(pair_doubao_creds(cfg, for_tts=True)),
        "doubao_web_tts": bool(ws_st["logged"]),
        "xf_tts": bool(pair_xf_creds(cfg)),
        "asr_mode": cfg.get("asr_mode", "race"),
        "asr_chain": cfg.get("asr_chain", []),
        "tts_chain": cfg.get("tts_chain", []),
        "nlu_enabled": bool(cfg.get("nlu_enabled", True)),
        "ai_enabled": _ai_ready(cfg),
        "ack_cached": ack_n,
        "fallback_cached": _fallback_file().exists(),
    }
