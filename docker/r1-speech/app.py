"""r1-speech v0.4.0：语音引擎单容器门面（FastAPI）+ Web 控制台。

接口：
  GET  /                      Web 控制台（单页）
  GET  /health                引擎 / 内存 / 配置状态
  GET  /engines               同 /health
  GET  /api/config            读配置
  POST /api/config            改配置（tts_primary / tts_fallback / moss_voice / edge_voice / asr_primary / asr_quality）
  GET  /api/voices            音色列表（MOSS 内置 + 用户克隆）
  POST /api/voices            上传克隆参考音频（multipart: name + file）
  DELETE /api/voices/{name}   删除克隆音色
  GET  /api/voices/{name}.wav 试听克隆参考音频
  POST /asr                   multipart audio（任意格式，ffmpeg 统一转 16k wav）+ engine=auto|paraformer|qwen3|quality
  POST /tts                   form text + engine=auto|melo|suxin|moss|edge + voice
                                 voice: 覆盖本次音色（MOSS 内置名 / clone:<name> / Edge *Neural）；
                                 留空则用配置的默认音色（moss_voice / edge_voice）；auto+克隆音色→优先 MOSS
  POST /warmup                {"engine":"moss","text":"..."}
  POST /unload                {"engine":"moss"}
  GET  /metrics               耗时统计

2026-12-25 v0.4.0（面向 R1 网关接线）：
  * 新增 POST /tts_stream（R1 网关约定）与别名 /tts/stream：chunked 流式音频；
    /tts_stream 默认 audio/mpeg（mp3，对齐网关既有约定），/tts/stream 默认 pcm_s16le；
    Accept: text/event-stream（或 format=sse）→ SSE（meta/audio(base64 PCM)/done）。
    流式能力：suxin=原生 synthesize_stream；melo=分句流式（按标点 ≤24 字逐句）；
    moss/edge=整段单块；响应头 X-TTS-Engine / X-TTS-Voice / X-Sample-Rate / X-Stream。
  * /tts 默认改为 MP3（audio/mpeg，format=wav 可切回 WAV），与网关 audio/mpeg 约定对齐。
  * /tts、/tts_stream、/asr 同时支持 query 与 form 传 engine/voice/format（网关用 params=）。
  * 配置项 moss_keep=1/0：MOSS 常驻开关（默认常驻免 5–7s 重载；RSS 超 6.5G/空闲 30min 自动释放）。
  * Web 控制台：克隆区 🎤 录音；试听区预设文本（短句/长段/中英混杂/数字/多音字/英文等）+ 流式合成试听（首包 ms）。
(v0.3.2：ASR 识别测试；/asr 兼容 webm/mp3/m4a。 v0.3.1：多音色默认音色。)
"""
from __future__ import annotations

import asyncio
import base64
import json
import os
import re
import subprocess
import tempfile
import threading
import time
from typing import Any, Dict, List, Optional

from fastapi import FastAPI, File, Form, Request, UploadFile
from fastapi.responses import HTMLResponse, JSONResponse, Response, StreamingResponse

from engines import (
    build_registry,
    VOICES_DIR,
    VOICE_NAME_RE,
    MODEL_DIR,
    EDGE_VOICES,
    MOSS_DEFAULT_VOICE,
    EDGE_DEFAULT_VOICE,
    TTS_SAMPLE_RATE,
    moss_builtin_voices,
    wav_to_pcm,
)
from router import Router, IdleSweeper, LOAD_MODE
from web_ui import INDEX_HTML

app = FastAPI(title="r1-speech", version="0.4.0")

registry = build_registry()
registry.pop("edge", None)  # 纯本地离线模型模式：在线兜底统一由 r1-gateway 负责
router = Router(registry)
sweeper = IdleSweeper(router)

# 简单指标
_METRICS: Dict[str, Any] = {"asr": [], "tts": []}
_MAX_METRICS = 200


def _push_metric(kind: str, rec: Dict):
    arr = _METRICS[kind]
    arr.append(rec)
    if len(arr) > _MAX_METRICS:
        del arr[: len(arr) - _MAX_METRICS]


def _moss_builtin_voices() -> List[str]:
    """MOSS 内置音色名（来自 manifest）。"""
    return moss_builtin_voices()


def _list_clones() -> List[Dict]:
    out: List[Dict] = []
    try:
        os.makedirs(VOICES_DIR, exist_ok=True)
        for fn in sorted(os.listdir(VOICES_DIR)):
            if not fn.endswith(".wav"):
                continue
            name = fn[:-4]
            if not VOICE_NAME_RE.match(name):
                continue
            fp = os.path.join(VOICES_DIR, fn)
            dur = None
            try:
                import soundfile as sf
                info = sf.info(fp)
                dur = round(float(info.frames) / float(info.samplerate), 2)
            except Exception:
                pass
            out.append({"name": name, "file": fn, "size": os.path.getsize(fp), "duration": dur})
    except Exception:
        pass
    return out


def _apply_runtime_config(cfg: Dict[str, Any]):
    """把配置项下发到引擎（moss_keep → MOSS keep_loaded）。"""
    try:
        moss = registry.get("moss")
        if moss is not None:
            moss.keep_loaded = str(cfg.get("moss_keep", "1")) == "1"
    except Exception:
        pass


@app.on_event("startup")
def _startup():
    # 热路径常驻：paraformer + qwen3 + melo + suxin（edge 始终可用）
    # MOSS：按配置常驻（moss_keep=1，默认）或每次用完即卸；RSS 超阈值/空闲超时仍自动释放
    _apply_runtime_config(router.config)
    if LOAD_MODE in ("hot", "all"):
        for name in ("paraformer", "qwen3", "melo", "suxin"):
            ok, reason = router.ensure_loaded(name)
            if not ok:
                print(f"[r1-speech] warmup {name} failed: {reason}", flush=True)
    sweeper.start()


@app.on_event("shutdown")
def _shutdown():
    sweeper.stop()


# --------------------------------------------------------------------------
# Web 控制台
# --------------------------------------------------------------------------
@app.get("/")
def index():
    return HTMLResponse(INDEX_HTML)


# --------------------------------------------------------------------------
# 健康 / 状态
# --------------------------------------------------------------------------
@app.get("/health")
def health():
    return {"ok": True, **router.status()}


@app.get("/engines")
def engines():
    return router.status()


@app.get("/metrics")
def metrics():
    def _agg(arr):
        if not arr:
            return {"n": 0, "avg_ms": None, "max_ms": None}
        ts = [x["ms"] for x in arr]
        return {"n": len(ts), "avg_ms": round(sum(ts) / len(ts), 1), "max_ms": max(ts)}

    return {
        "asr": {**_agg(_METRICS["asr"]), "last": _METRICS["asr"][-1] if _METRICS["asr"] else None},
        "tts": {**_agg(_METRICS["tts"]), "last": _METRICS["tts"][-1] if _METRICS["tts"] else None},
        "evict_log": router.log()[-20:],
    }


# --------------------------------------------------------------------------
# 配置 API
# --------------------------------------------------------------------------
@app.get("/api/config")
def get_config():
    return {"ok": True, "config": dict(router.config)}


@app.post("/api/config")
async def set_config(request: Request):
    try:
        payload = await request.json()
    except Exception:
        return JSONResponse({"ok": False, "error": "invalid json"}, status_code=400)
    if not isinstance(payload, dict):
        return JSONResponse({"ok": False, "error": "body must be object"}, status_code=400)
    cfg, err = router.update_config(payload)
    if err:
        return JSONResponse({"ok": False, "error": err}, status_code=400)
    _apply_runtime_config(cfg)
    return {"ok": True, "config": cfg}


# --------------------------------------------------------------------------
# 音色 / 克隆 API
# --------------------------------------------------------------------------
@app.get("/api/voices")
def api_voices():
    return {
        "ok": True,
        "builtin": _moss_builtin_voices(),
        "clones": _list_clones(),
        "defaults": {
            "moss_voice": router.config.get("moss_voice") or MOSS_DEFAULT_VOICE,
            "edge_voice": router.config.get("edge_voice") or EDGE_DEFAULT_VOICE,
        },
        "edge_voices": [{"id": vid, "label": label} for vid, label in EDGE_VOICES],
    }


@app.post("/api/voices")
async def api_voice_upload(name: str = Form(...), file: UploadFile = File(...)):
    name = (name or "").strip()
    if not VOICE_NAME_RE.match(name):
        return JSONResponse({"ok": False, "error": "名称只能包含字母数字_-，长度 1-32"}, status_code=400)
    raw = await file.read()
    if not raw:
        return JSONResponse({"ok": False, "error": "空文件"}, status_code=400)
    if len(raw) > 30 * 1024 * 1024:
        return JSONResponse({"ok": False, "error": "文件过大（>30MB）"}, status_code=400)

    os.makedirs(VOICES_DIR, exist_ok=True)
    suffix = os.path.splitext(file.filename or "")[1] or ".bin"
    tmp_in = None
    try:
        with tempfile.NamedTemporaryFile(suffix=suffix, delete=False) as f:
            f.write(raw)
            tmp_in = f.name
        out_path = os.path.join(VOICES_DIR, name + ".wav")
        # 统一转 24k 单声道 wav，限长 15s（参考音频建议 3-10s）
        p = subprocess.run(
            ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
             "-i", tmp_in, "-ac", "1", "-ar", "24000", "-t", "15", out_path],
            stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=60,
        )
        if p.returncode != 0 or not os.path.exists(out_path):
            return JSONResponse({"ok": False, "error": "无法解析音频（需要 wav/mp3/m4a/ogg）"}, status_code=400)
        import soundfile as sf
        info = sf.info(out_path)
        dur = round(float(info.frames) / float(info.samplerate), 2)
        if dur < 0.3:
            try:
                os.unlink(out_path)
            except Exception:
                pass
            return JSONResponse({"ok": False, "error": "音频过短"}, status_code=400)
        return {"ok": True, "name": name, "duration": dur, "path": f"/api/voices/{name}.wav"}
    finally:
        try:
            if tmp_in and os.path.exists(tmp_in):
                os.unlink(tmp_in)
        except Exception:
            pass


@app.delete("/api/voices/{name}")
def api_voice_delete(name: str):
    if not VOICE_NAME_RE.match(name or ""):
        return JSONResponse({"ok": False, "error": "invalid name"}, status_code=400)
    fp = os.path.join(VOICES_DIR, name + ".wav")
    try:
        if os.path.exists(fp):
            os.unlink(fp)
        else:
            return JSONResponse({"ok": False, "error": "not found"}, status_code=404)
    except Exception as ex:
        return JSONResponse({"ok": False, "error": str(ex)}, status_code=500)
    reset = router.on_clone_deleted(name)
    return {"ok": True, "deleted": name, "config_reset": reset}


@app.get("/api/voices/{name}.wav")
def api_voice_audio(name: str):
    if not VOICE_NAME_RE.match(name or ""):
        return JSONResponse({"ok": False, "error": "invalid name"}, status_code=400)
    fp = os.path.join(VOICES_DIR, name + ".wav")
    if not os.path.exists(fp):
        return JSONResponse({"ok": False, "error": "not found"}, status_code=404)
    with open(fp, "rb") as f:
        return Response(f.read(), media_type="audio/wav")


# --------------------------------------------------------------------------
# ASR
# --------------------------------------------------------------------------
def _to_16k_wav(data: bytes) -> bytes:
    """任意音频（wav / mp3 / m4a / ogg / webm / flac）→ 16k 单声道 16bit wav。

    wav 直接交给引擎内部重采样；非 wav（浏览器录音 webm/opus、手机 m4a、mp3）先经 ffmpeg 转码。
    """
    if len(data) >= 12 and data[:4] == b"RIFF" and data[8:12] == b"WAVE":
        return data
    try:
        p = subprocess.run(
            ["ffmpeg", "-hide_banner", "-loglevel", "error",
             "-i", "pipe:0", "-ac", "1", "-ar", "16000", "-f", "wav", "-acodec", "pcm_s16le", "pipe:1"],
            input=data, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=120,
        )
        if p.returncode == 0 and len(p.stdout) > 44:
            return p.stdout
    except Exception:
        pass
    return data


MAX_ASR_BYTES = 20 * 1024 * 1024
MAX_TTS_CHARS = 2000


@app.post("/asr")
async def asr(request: Request, audio: Optional[UploadFile] = File(None), engine: Optional[str] = Form(None)):
    """ASR。engine 可来自 query（?engine=qwen3，R1 网关约定）或 form。"""
    t0 = time.monotonic()
    eng_name = (engine or request.query_params.get("engine") or "auto").strip()
    up = audio
    if up is None:
        # 兼容以原名 audio 的文件字段或其他字段名
        try:
            form = await request.form()
            for k in ("audio", "file", "wav"):
                if k in form and hasattr(form[k], "read"):
                    up = form[k]  # type: ignore
                    break
        except Exception:
            pass
    if up is None:
        return JSONResponse({"error": "missing audio"}, status_code=400)
    data = await up.read()
    if not data:
        return JSONResponse({"error": "empty audio"}, status_code=400)
    if len(data) > MAX_ASR_BYTES:
        return JSONResponse({"error": "audio too large (>20MB)"}, status_code=413)
    data = await asyncio.to_thread(_to_16k_wav, data)

    name = router.asr_name(eng_name)
    ok, reason = await asyncio.to_thread(router.ensure_loaded, name)
    if not ok:
        return JSONResponse({"error": f"{name} unavailable: {reason}"}, status_code=503)

    eng = registry[name]
    try:
        res = await asyncio.to_thread(eng.transcribe, data)
    except Exception as ex:  # pragma: no cover
        eng.error = f"{type(ex).__name__}: {ex}"
        return JSONResponse({"error": f"{name} failed: {ex}"}, status_code=503)

    ms = int((time.monotonic() - t0) * 1000)
    _push_metric("asr", {"ms": ms, "engine": res.get("engine", name), "text": (res.get("text") or "")[:24]})
    return {"text": res.get("text", ""), "engine": res.get("engine", name),
            "conf": res.get("conf", 1.0), "emotion": res.get("emotion", "neutral"),
            "elapsed_ms": ms,
            "bytes": len(data)}


# --------------------------------------------------------------------------
# TTS
# --------------------------------------------------------------------------
def _encode_mp3(wav_bytes: bytes, bitrate: str = "64k") -> bytes:
    """整段 WAV → MP3（audio/mpeg，与 R1 网关既有 TTS 约定对齐）。"""
    p = subprocess.run(
        ["ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "wav", "-i", "pipe:0",
         "-ac", "1", "-codec:a", "libmp3lame", "-b:a", bitrate, "-f", "mp3", "pipe:1"],
        input=wav_bytes, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=120,
    )
    if p.returncode == 0 and p.stdout:
        return p.stdout
    raise RuntimeError("mp3 encode failed")


def _tts_order(engine: str, req_voice: str):
    order = router.tts_order(engine, edge_enabled=_edge_enabled())
    if (engine or "auto").lower().strip() in ("", "auto") and router.is_moss_voice(req_voice):
        # auto 模式下显式指定 MOSS 音色（内置名或 clone:<name>）→ 优先走 MOSS
        order = ["moss"] + [x for x in order if x != "moss"]
    return order


def _pick_tts_engine(engine: str, req_voice: str):
    """按配置/请求选出第一个可加载的 TTS 引擎（流式用：发响应头前必须定好引擎）。返回 (name, voice, err)。"""
    last_err = ""
    for name in _tts_order(engine, req_voice):
        if name == "edge" and not _edge_enabled():
            continue
        ok, reason = router.ensure_loaded(name)
        if not ok:
            last_err = reason
            continue
        return name, router.voice_for(name, req_voice), ""
    return None, "", last_err or "no engine"


def _synth_with_fallback(engine: str, req_voice: str, text: str):
    """整段合成：按顺序尝试引擎（加载失败/合成异常都回落下一个）。返回 (name, voice, wav_bytes, err)。"""
    last_err = ""
    for name in _tts_order(engine, req_voice):
        if name == "edge" and not _edge_enabled():
            continue
        ok, reason = router.ensure_loaded(name)
        if not ok:
            last_err = reason
            continue
        v = router.voice_for(name, req_voice)
        try:
            wav = registry[name].synthesize(text, v)
        except Exception as ex:
            registry[name].error = f"{type(ex).__name__}: {ex}"
            last_err = str(ex)
            continue
        if wav and len(wav) > 64:
            return name, v, wav, ""
        last_err = "empty audio"
    return None, "", None, last_err or "no engine"


async def _read_tts_params(request: Request):
    """兼容 form 与 query 两种传参（R1 网关用 params= 传 engine；text 也可能在 form 或 query）。"""
    q = request.query_params
    form = {}
    try:
        if request.method == "POST" and "form" in (request.headers.get("content-type") or ""):
            form = await request.form()
    except Exception:
        form = {}
    def _get(k, default=""):
        v = form.get(k) if hasattr(form, "get") else None
        if v in (None, ""):
            v = q.get(k)
        return str(v).strip() if v not in (None, "") else default
    return {
        "text": _get("text"),
        "engine": _get("engine", "auto"),
        "voice": _get("voice"),
        "format": _get("format"),
    }


@app.post("/tts")
async def tts(request: Request):
    """整段合成。format=mp3（默认，audio/mpeg，对齐 R1 网关）| wav。"""
    t0 = time.monotonic()
    p = await _read_tts_params(request)
    text = p["text"]
    if not text:
        return JSONResponse({"error": "empty text"}, status_code=400)
    if len(text) > MAX_TTS_CHARS:
        return JSONResponse({"error": f"text too long (>{MAX_TTS_CHARS})"}, status_code=400)
    fmt = (p["format"] or "mp3").lower()
    if fmt in ("mpeg", "audio/mpeg"):
        fmt = "mp3"
    if fmt not in ("mp3", "wav"):
        return JSONResponse({"error": "format 必须是 mp3 或 wav"}, status_code=400)

    name, v, wav, last_err = await asyncio.to_thread(_synth_with_fallback, p["engine"], p["voice"], text)
    if not name or not wav:
        return JSONResponse({"error": f"tts failed: {last_err}"}, status_code=503)

    if fmt == "mp3":
        try:
            body = await asyncio.to_thread(_encode_mp3, wav)
            media = "audio/mpeg"
        except Exception as ex:
            return JSONResponse({"error": f"mp3 encode failed: {ex}"}, status_code=500)
    else:
        body, media = wav, "audio/wav"

    ms = int((time.monotonic() - t0) * 1000)
    _push_metric("tts", {"ms": ms, "engine": name, "voice": v, "format": fmt, "len": len(body), "text": text[:24]})
    return Response(body, media_type=media,
                    headers={"X-TTS-Engine": name, "X-TTS-Voice": v or "-",
                             "X-TTS-Format": fmt, "X-Elapsed-Ms": str(ms)})


# ---- 流式 TTS（v0.4.0）----
def _stream_mp3(pcm_iter, sr: int, bitrate: str = "64k"):
    """把 (pcm,s16le) 生成器实时喂给 ffmpeg，边收边吐 MP3 chunk。"""
    import queue

    q: "queue.Queue" = queue.Queue()
    cmd = ["ffmpeg", "-hide_banner", "-loglevel", "error",
           "-f", "s16le", "-ar", str(sr), "-ac", "1", "-i", "pipe:0",
           "-codec:a", "libmp3lame", "-b:a", bitrate, "-write_xing", "0", "-flush_packets", "1", "-f", "mp3", "pipe:1"]
    proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)

    def _reader():
        try:
            while True:
                # read1：有数据就返回，不等凑满缓冲区（降 MP3 首字节延迟）
                b = proc.stdout.read1(4096)
                if not b:
                    break
                q.put(b)
        except Exception:
            pass
        finally:
            q.put(None)

    def _feeder():
        try:
            for pcm in pcm_iter:
                if pcm:
                    proc.stdin.write(pcm)
                    proc.stdin.flush()
        except Exception:
            pass
        finally:
            try:
                proc.stdin.close()
            except Exception:
                pass

    t_read = threading.Thread(target=_reader, daemon=True)
    t_feed = threading.Thread(target=_feeder, daemon=True)
    t_read.start()
    t_feed.start()
    try:
        while True:
            b = q.get()
            if b is None:
                break
            yield b
    finally:
        # 必须 wait() 回收子进程，防止高频流式调用累积 ffmpeg 僵尸进程
        try:
            if proc.poll() is None:
                proc.kill()
        except Exception:
            pass
        for s in (proc.stdin, proc.stdout):
            try:
                if s is not None:
                    s.close()
            except Exception:
                pass
        try:
            proc.wait(timeout=2.0)
        except Exception:
            pass
        t_feed.join(timeout=1.0)
        t_read.join(timeout=1.0)


def _wav_header_stream(sr: int, channels: int = 1, bits: int = 16) -> bytes:
    """流式 WAV 头（长度字段置 0xFFFFFFFF，供边生成边播；严格校验的播放器可能不认）。"""
    import struct

    byte_rate = sr * channels * bits // 8
    block_align = channels * bits // 8
    return (b"RIFF" + struct.pack("<I", 0xFFFFFFFF) + b"WAVEfmt " + struct.pack("<IHHIIHH", 16, 1, channels, sr, byte_rate, block_align, bits)
            + b"data" + struct.pack("<I", 0xFFFFFFFF))


async def _tts_stream_impl(request: Request, default_format: str):
    """流式合成：chunked 分块音频流（mp3/wav/pcm）或 SSE（Accept: text/event-stream / format=sse）。

    响应头：X-TTS-Engine / X-TTS-Voice / X-Sample-Rate / X-Channels / X-Bits / X-Format / X-Stream。
    说明：melo 分句流式、suxin 原生流式；moss / edge 无原生块流式 → 首块=整段合成完。
    """
    t0 = time.monotonic()
    p = await _read_tts_params(request)
    text = p["text"]
    if not text:
        return JSONResponse({"error": "empty text"}, status_code=400)
    if len(text) > MAX_TTS_CHARS:
        return JSONResponse({"error": f"text too long (>{MAX_TTS_CHARS})"}, status_code=400)
    fmt = p["format"].lower()
    accept = (request.headers.get("accept") or "").lower()
    if not fmt:
        fmt = "sse" if "text/event-stream" in accept else default_format
    if fmt in ("mpeg", "audio/mpeg"):
        fmt = "mp3"
    if fmt not in ("mp3", "wav", "pcm", "sse"):
        return JSONResponse({"error": "format 必须是 mp3|wav|pcm|sse"}, status_code=400)

    name, v, last_err = await asyncio.to_thread(_pick_tts_engine, p["engine"], p["voice"])
    if not name:
        return JSONResponse({"error": f"tts failed: {last_err}"}, status_code=503)
    eng = registry[name]
    sr = TTS_SAMPLE_RATE.get(name, 22050)

    # 统计
    stats = {"first_ms": None, "bytes": 0, "chunks": 0}

    def _pcm_chunks():
        for pcm, _sr in eng.stream_synthesize(text, v):
            if pcm:
                yield pcm

    def _wrapped():
        """统一输出最终字节流并统计（含 mp3 转码、wav 头）。"""
        try:
            if fmt == "mp3":
                src = _stream_mp3(_pcm_chunks(), sr)
            elif fmt == "wav":
                yield _wav_header_stream(sr)
                src = _pcm_chunks()
            else:
                src = _pcm_chunks()
            for chunk in src:
                if not chunk:
                    continue
                if stats["first_ms"] is None:
                    stats["first_ms"] = int((time.monotonic() - t0) * 1000)
                stats["bytes"] += len(chunk)
                stats["chunks"] += 1
                yield chunk
        except Exception as ex:
            eng.error = f"{type(ex).__name__}: {ex}"
        finally:
            ms = int((time.monotonic() - t0) * 1000)
            _push_metric("tts", {"ms": ms, "engine": name, "voice": v, "format": fmt, "stream": True,
                                 "first_ms": stats["first_ms"], "chunks": stats["chunks"],
                                 "len": stats["bytes"], "text": text[:24]})

    headers = {
        "X-TTS-Engine": name, "X-TTS-Voice": v or "-", "X-Stream": "1",
        "X-Sample-Rate": str(sr), "X-Channels": "1", "X-Bits": "16",
        "Cache-Control": "no-store", "X-Accel-Buffering": "no",
    }

    if fmt == "sse":
        headers["X-Format"] = "pcm_s16le"
        headers["X-TTS-Format"] = "sse"

        def _sse():
            import json as _json

            yield "data: " + _json.dumps({"type": "meta", "engine": name, "voice": v or "-",
                                           "format": "pcm_s16le", "sample_rate": sr, "channels": 1, "bits": 16},
                                          ensure_ascii=False) + "\n\n"
            try:
                for pcm, _sr in eng.stream_synthesize(text, v):
                    if not pcm:
                        continue
                    if stats["first_ms"] is None:
                        stats["first_ms"] = int((time.monotonic() - t0) * 1000)
                    stats["bytes"] += len(pcm)
                    stats["chunks"] += 1
                    yield "data: " + _json.dumps({"type": "audio", "data": base64.b64encode(pcm).decode("ascii")}) + "\n\n"
                yield "data: " + _json.dumps({"type": "done", "elapsed_ms": int((time.monotonic() - t0) * 1000),
                                               "first_ms": stats["first_ms"], "chunks": stats["chunks"],
                                               "bytes": stats["bytes"]}) + "\n\n"
            except Exception as ex:
                eng.error = f"{type(ex).__name__}: {ex}"
                yield "data: " + _json.dumps({"type": "error", "error": str(ex)}) + "\n\n"
            finally:
                _push_metric("tts", {"ms": int((time.monotonic() - t0) * 1000), "engine": name, "voice": v,
                                     "format": "sse", "stream": True, "first_ms": stats["first_ms"],
                                     "chunks": stats["chunks"], "len": stats["bytes"], "text": text[:24]})

        return StreamingResponse(_sse(), media_type="text/event-stream", headers=headers)

    media = {"mp3": "audio/mpeg", "wav": "audio/wav", "pcm": "audio/L16"}[fmt]
    headers["X-Format"] = fmt if fmt != "pcm" else "pcm_s16le"
    headers["X-TTS-Format"] = fmt
    return StreamingResponse(_wrapped(), media_type=media, headers=headers)


@app.post("/tts_stream")
async def tts_stream(request: Request):
    """R1 网关约定的流式接口：默认 chunked MP3；Accept: text/event-stream → SSE(PCM)。"""
    return await _tts_stream_impl(request, "mp3")


@app.post("/tts/stream")
async def tts_stream_alias(request: Request):
    """别名：默认 chunked 原始 PCM（s16le mono，配合 X-Sample-Rate）。"""
    return await _tts_stream_impl(request, "pcm")


def _edge_enabled() -> bool:
    # 纯本地模型模式：不再在 r1-speech 内置云端 edge 兜底，失败时由 r1-gateway 统一回退在线 API
    return False


# --------------------------------------------------------------------------
# 预热 / 卸载
# --------------------------------------------------------------------------
@app.post("/warmup")
async def warmup(request: Request):
    payload: Dict[str, Any] = await request.json()
    name = str(payload.get("engine") or "").lower()
    text = str(payload.get("text") or "你好，语音服务预热")
    if name not in registry:
        return JSONResponse({"error": f"unknown engine {name}"}, status_code=400)
    ok, reason = router.ensure_loaded(name)
    if not ok:
        return JSONResponse({"ok": False, "error": reason}, status_code=503)
    out = {"ok": True, "engine": name, "reason": reason, "warm": None}
    try:
        e = registry[name]
        if e.kind == "tts":
            v = router.voice_for(name, "")
            data = e.synthesize(text, v)
            out["warm"] = {"bytes": len(data), "voice": v or "-"}
        elif e.kind == "asr":
            out["warm"] = {"bytes": 0}
    except Exception as ex:
        out["warm_error"] = f"{type(ex).__name__}: {ex}"
    return out


@app.post("/unload")
async def unload(request: Request):
    payload: Dict[str, Any] = await request.json()
    name = str(payload.get("engine") or "").lower()
    if name not in registry:
        return JSONResponse({"error": f"unknown engine {name}"}, status_code=400)
    try:
        registry[name].unload()
    except Exception as ex:
        return JSONResponse({"ok": False, "error": str(ex)}, status_code=500)
    return {"ok": True, "unloaded": name, "used_g": round(router.mem_used_g(), 2)}
