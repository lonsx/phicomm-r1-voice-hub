"""免费豆包双引擎 ASR 实现（免浏览器 · 轻量原生协议）：

1. doubao_ime（复刻 RayMorTwinkle/doubao-asr-free）：
   - 豆包输入法非官方 WebSocket + Protobuf + Opus 流式 ASR
   - 零配置：自动注册虚拟设备（device_register）并拉取 ASR app_key（settings/v3）
   - 凭据持久化缓存到 /data/doubao_ime_creds.json，失效自动刷新/重注册重试一次
   - 纯 Python 手写极简 protobuf 编解码，零 protobuf/pydantic/miniaudio 依赖

2. doubao_web（复刻 quanru/doubao-say）：
   - 豆包网页账号 WebSocket 裸 PCM 流式 ASR（wss://ws-samantha.doubao.com/samantha/audio/asr）
   - 原生支持豆包官网 Passport 扫码登录（get_qrcode / check_qrconnect -> 自动换取 Cookie 与昵称）
   - 同时保留手动导入 Cookie / JSON 兜底（防止极端风控/验证码场景阻塞）
   - 会话持久化到 /data/doubao_web_session.json（0600 权限）
"""
from __future__ import annotations

import asyncio
import hashlib
import inspect
import json
import logging
import os
import re
import secrets
import ssl
import threading
import time
import uuid
from difflib import SequenceMatcher
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import urlencode, urlparse

import httpx
import websockets

log = logging.getLogger("gateway.doubao_free")

# ==================== 豆包输入法 (doubao-asr-free) 常量 ====================

IME_REGISTER_URL = "https://log.snssdk.com/service/2/device_register/"
IME_SETTINGS_URL = "https://is.snssdk.com/service/settings/v3/"
IME_WS_URL = "wss://frontier-audio-ime-ws.doubao.com/ocean/api/v1/ws"
IME_AID = 401734

IME_APP_CONFIG: Dict[str, Any] = {
    "aid": IME_AID,
    "app_name": "oime",
    "version_code": 100102018,
    "version_name": "1.1.2",
    "manifest_version_code": 100102018,
    "update_version_code": 100102018,
    "channel": "official",
    "package": "com.bytedance.android.doubaoime",
}

IME_DEVICE_CONFIG: Dict[str, Any] = {
    "device_platform": "android",
    "os": "android",
    "os_api": "34",
    "os_version": "16",
    "device_type": "Pixel 7 Pro",
    "device_brand": "google",
    "device_model": "Pixel 7 Pro",
    "resolution": "1080*2400",
    "dpi": "420",
    "language": "zh",
    "timezone": 8,
    "access": "wifi",
    "rom": "UP1A.231005.007",
    "rom_version": "UP1A.231005.007",
}

IME_USER_AGENT = (
    "com.bytedance.android.doubaoime/100102018 (Linux; U; Android 16; en_US; "
    "Pixel 7 Pro; Build/BP2A.250605.031.A2; Cronet/TTNetVersion:94cf429a "
    "2025-11-17 QuicVersion:1f89f732 2025-05-08)"
)

FRAME_STATE_UNSPECIFIED = 0
FRAME_STATE_FIRST = 1
FRAME_STATE_MIDDLE = 3
FRAME_STATE_LAST = 9

# ==================== 豆包网页账号 (doubao-say) 常量 ====================

WEB_WSS_URL = "wss://ws-samantha.doubao.com/samantha/audio/asr"
WEB_TTS_WSS_URL = "wss://ws-samantha.doubao.com/samantha/audio/tts"
WEB_TTS_PC_VERSION = "2.46.3"
WEB_TTS_SPEAKERS: Dict[str, str] = {
    "taozi": "zh_female_taozi_conversation_v4_wvae_bigtts",
    "shuangkuai": "zh_female_shuangkuai_emo_v3_wvae_bigtts",
    "tianmei": "zh_female_tianmei_conversation_v4_wvae_bigtts",
    "qingche": "zh_female_qingche_moon_bigtts",
    "yangguang": "zh_male_yangguang_conversation_v4_wvae_bigtts",
    "chenwen": "zh_male_chenwen_moon_bigtts",
    "rap": "zh_male_rap_mars_bigtts",
    "en_female": "en_female_sarah_conversation_bigtts",
    "en_male": "en_male_adam_conversation_bigtts",
}
WEB_ORIGIN = "https://www.doubao.com"
WEB_LOGIN_URL = "https://www.doubao.com/chat/"
WEB_QR_GET_URL = "https://www.doubao.com/passport/web/get_qrcode/"
WEB_QR_CHECK_URL = "https://www.doubao.com/passport/web/check_qrconnect/"
WEB_PROFILE_URL = "https://www.doubao.com/alice/profile/self"
WEB_AID = "497858"

WEB_FIXED_QUERY: Dict[str, str] = {
    "version_code": "20800",
    "language": "zh",
    "device_platform": "web",
    "aid": WEB_AID,
    "real_aid": WEB_AID,
    "pkg_type": "release_version",
    "pc_version": "3.12.3",
    "region": "",
    "sys_region": "",
    "samantha_web": "1",
    "use-olympus-account": "1",
    "format": "pcm",
}

WEB_USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)


def _web_qr_headers(csrf_tok: str = "") -> Dict[str, str]:
    h = {
        "User-Agent": WEB_USER_AGENT,
        "Accept": "application/json, text/javascript, */*; q=0.01",
        "Accept-Language": "zh-CN,zh;q=0.9",
        "Origin": WEB_ORIGIN,
        "Referer": WEB_LOGIN_URL,
        "Sec-Fetch-Site": "same-origin",
        "Sec-Fetch-Mode": "cors",
        "Sec-Fetch-Dest": "empty",
    }
    if csrf_tok:
        h["x-tt-passport-csrf-token"] = csrf_tok
    return h

WEB_AUTH_ERROR_CODE = 709599054
WEB_AUTH_KEYWORDS = ("cookie", "auth", "login", "session", "unauthorized", "expired")
WEB_CHUNK_BYTES = 8192  # 4096 samples * 2 bytes = 256ms @ 16kHz mono
WEB_QUIET_PERIOD_S = 0.35
_SHARED_DOUBAO_HTTP: Optional[httpx.AsyncClient] = None


def _get_doubao_http() -> httpx.AsyncClient:
    global _SHARED_DOUBAO_HTTP
    if _SHARED_DOUBAO_HTTP is None or _SHARED_DOUBAO_HTTP.is_closed:
        _SHARED_DOUBAO_HTTP = httpx.AsyncClient(
            timeout=httpx.Timeout(10.0, connect=4.0),
            limits=httpx.Limits(max_connections=16, max_keepalive_connections=8),
            follow_redirects=True,
        )
    return _SHARED_DOUBAO_HTTP


async def close_doubao_http_client() -> None:
    global _SHARED_DOUBAO_HTTP
    c = _SHARED_DOUBAO_HTTP
    _SHARED_DOUBAO_HTTP = None
    if c is not None and not c.is_closed:
        try:
            await c.aclose()
        except Exception:
            pass

_WS_HDR_PARAM = (
    "additional_headers"
    if "additional_headers" in inspect.signature(websockets.connect).parameters
    else "extra_headers"
)

_LOCK = threading.RLock()
_IME_ASYNC_LOCK: Optional[asyncio.Lock] = None
_QR_SESSIONS: Dict[str, Dict[str, Any]] = {}
_QR_MAX_SESSIONS = 12


class DoubaoNoSpeech(Exception):
    """正常结束但无识别文本。"""


class DoubaoWebAuthError(RuntimeError):
    """豆包网页账号 Cookie / 登录态已失效。"""


def _get_ime_lock() -> asyncio.Lock:
    global _IME_ASYNC_LOCK
    if _IME_ASYNC_LOCK is None:
        _IME_ASYNC_LOCK = asyncio.Lock()
    return _IME_ASYNC_LOCK


def _data_dir() -> Path:
    return Path(os.environ.get("GW_DATA_DIR", "/data").strip() or "/data")


def ime_creds_path() -> Path:
    explicit = os.environ.get("GW_DOUBAO_IME_FILE", "").strip()
    return Path(explicit) if explicit else _data_dir() / "doubao_ime_creds.json"


def web_session_path() -> Path:
    explicit = os.environ.get("GW_DOUBAO_WEB_FILE", "").strip()
    return Path(explicit) if explicit else _data_dir() / "doubao_web_session.json"


_TLS12_CTX: Optional[ssl.SSLContext] = None
_IME_CREDS_CACHE: Tuple[str, int, int, Optional[Dict[str, Any]]] = ("", -1, -1, None)
_WEB_SESS_CACHE: Tuple[str, int, int, Optional[Dict[str, Any]]] = ("", -1, -1, None)


def _make_tls12_ctx() -> ssl.SSLContext:
    # Debian trixie OpenSSL 3.5+ 默认 TLS 1.3 ClientHello（含后量子扩展）会被字节 Frontier 边缘重置连接；
    # 固定 TLS 1.2 并模块级复用（避免每次 WS 建连同步解析 CA bundle 阻塞事件循环）。
    global _TLS12_CTX
    if _TLS12_CTX is None:
        ctx = ssl.create_default_context()
        ctx.maximum_version = ssl.TLSVersion.TLSv1_2
        _TLS12_CTX = ctx
    return _TLS12_CTX


def _ws_connect(url: str, headers: Optional[Dict[str, str]] = None, open_timeout: float = 8.0):
    kw: Dict[str, Any] = {"open_timeout": open_timeout, "max_size": 2 ** 20}
    if url.startswith("wss://"):
        kw["ssl"] = _make_tls12_ctx()
    if headers:
        kw[_WS_HDR_PARAM] = headers
    return websockets.connect(url, **kw)


def _strip_wav_header(wav: bytes) -> bytes:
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


def _write_json_atomic(path: Path, obj: Dict[str, Any], mode: int = 0o600) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(f".{path.name}.{os.getpid()}.{secrets.token_hex(4)}.tmp")
    tmp.write_text(json.dumps(obj, ensure_ascii=False, indent=2), encoding="utf-8")
    try:
        os.chmod(tmp, mode)
    except OSError:
        pass
    tmp.replace(path)
    try:
        os.chmod(path, mode)
    except OSError:
        pass


# ==================== 纯 Python 极简 Protobuf 编解码 ====================

def _pb_encode_varint(val: int) -> bytes:
    if val < 0:
        val &= (1 << 64) - 1
    out = bytearray()
    while True:
        b = val & 0x7F
        val >>= 7
        if val:
            out.append(b | 0x80)
        else:
            out.append(b)
            break
    return bytes(out)


def _pb_encode_bytes(field_no: int, data: bytes) -> bytes:
    if not data:
        return b""
    tag = (field_no << 3) | 2
    return _pb_encode_varint(tag) + _pb_encode_varint(len(data)) + data


def _pb_encode_str(field_no: int, s: str) -> bytes:
    if not s:
        return b""
    return _pb_encode_bytes(field_no, s.encode("utf-8"))


def _pb_encode_int(field_no: int, v: int) -> bytes:
    if not v:
        return b""
    tag = (field_no << 3) | 0
    return _pb_encode_varint(tag) + _pb_encode_varint(v)


def encode_asr_request(
    *,
    token: str = "",
    service_name: str = "ASR",
    method_name: str = "",
    payload: str = "",
    audio_data: bytes = b"",
    request_id: str = "",
    frame_state: int = 0,
) -> bytes:
    parts = [
        _pb_encode_str(2, token),
        _pb_encode_str(3, service_name),
        _pb_encode_str(5, method_name),
        _pb_encode_str(6, payload),
        _pb_encode_bytes(7, audio_data),
        _pb_encode_str(8, request_id),
        _pb_encode_int(9, frame_state),
    ]
    return b"".join(parts)


def _pb_read_varint(buf: bytes, pos: int) -> Tuple[int, int]:
    shift = 0
    val = 0
    n = len(buf)
    while pos < n:
        b = buf[pos]
        pos += 1
        val |= (b & 0x7F) << shift
        if not (b & 0x80):
            return val, pos
        shift += 7
        if shift > 70:
            raise ValueError("protobuf varint too long")
    raise ValueError("protobuf varint truncated")


def decode_asr_response(buf: bytes) -> Dict[str, Any]:
    out: Dict[str, Any] = {
        "request_id": "",
        "task_id": "",
        "service_name": "",
        "message_type": "",
        "status_code": 0,
        "status_message": "",
        "result_json": "",
        "unknown_field_9": 0,
    }
    pos = 0
    n = len(buf)
    while pos < n:
        tag, pos = _pb_read_varint(buf, pos)
        field_no = tag >> 3
        wire_type = tag & 0x07
        if wire_type == 0:
            val, pos = _pb_read_varint(buf, pos)
            if field_no == 5:
                if val >= (1 << 31):
                    val -= 1 << 32
                out["status_code"] = val
            elif field_no == 9:
                out["unknown_field_9"] = val
        elif wire_type == 2:
            ln, pos = _pb_read_varint(buf, pos)
            if pos + ln > n:
                break
            raw = buf[pos:pos + ln]
            pos += ln
            txt = raw.decode("utf-8", "replace")
            if field_no == 1:
                out["request_id"] = txt
            elif field_no == 2:
                out["task_id"] = txt
            elif field_no == 3:
                out["service_name"] = txt
            elif field_no == 4:
                out["message_type"] = txt
            elif field_no == 6:
                out["status_message"] = txt
            elif field_no == 7:
                out["result_json"] = txt
        elif wire_type == 1:
            if pos + 8 > n:
                break
            pos += 8
        elif wire_type == 5:
            if pos + 4 > n:
                break
            pos += 4
        else:
            break
    return out


# ==================== 流式分句合并器（移植自 doubao-asr-free/merge.py） ====================

def _norm_text(s: str) -> str:
    return re.sub(r"[^\w]", "", s).lower()


def _related_text(a: str, b: str) -> bool:
    a, b = _norm_text(a), _norm_text(b)
    if not a or not b:
        return False
    n = min(12, len(a), len(b))
    return (n >= 6 and a[:n] == b[:n]) or SequenceMatcher(None, a, b, autojunk=False).ratio() >= 0.65


class StreamingMerger:
    def __init__(self) -> None:
        self.items: List[Dict[str, Any]] = []
        self.current: Optional[int] = None
        self.conflicts: List[Dict[str, Any]] = []
        self._by_index: Dict[int, List[int]] = {}
        self._closed_indexes = set()
        self._max_index = -1
        self._last_signature: Dict[int, Any] = {}

    def accept_json(self, raw: Dict[str, Any]) -> None:
        extra = raw.get("extra") or {}
        audio_ms = extra.get("audio_duration", 0)
        if not isinstance(audio_ms, (int, float)):
            audio_ms = 0
        results = raw.get("results")
        if isinstance(results, list):
            for r in results:
                if isinstance(r, dict):
                    self.accept_result(r, audio_ms=audio_ms)

    def accept_result(self, result: Dict[str, Any], *, audio_ms: float = 0) -> None:
        index = result.get("index")
        text = result.get("text", "") or ""
        start = result.get("start_time")
        final = bool(
            (result.get("is_vad_finished") and result.get("is_interim") is False)
            or (result.get("extra") or {}).get("nonstream_result")
        )
        if not isinstance(index, int) or isinstance(index, bool) or index < 0:
            self.accept(text, start=start, audio_ms=audio_ms, final=final)
            return
        sig = (text, start, audio_ms, final, bool(result.get("is_vad_finished")))
        if self._last_signature.get(index) == sig:
            return
        self._last_signature[index] = sig
        parts = self._by_index.get(index, [])
        if not text.strip():
            if result.get("is_vad_finished"):
                self._closed_indexes.add(index)
            return
        alts = result.get("alternatives") or []
        historical = index < self._max_index or index in self._closed_indexes
        if historical and (len(parts) != 1 or not final):
            return
        target = self.items[parts[-1]] if parts else None
        if target and not historical:
            forced_new = (
                target.get("force_checkpoint")
                and isinstance(start, (int, float))
                and target["max_start"] is not None
                and start > target["max_start"] + 1
                and len(text) < len(target["text"])
            )
            if target.get("piece_closed") or forced_new:
                target = None
        if index > self._max_index:
            if self._max_index >= 0:
                self._closed_indexes.add(self._max_index)
            self._max_index = index
        if target is None:
            target = {
                "text": text,
                "min_start": start,
                "max_start": start,
                "first_ms": audio_ms,
                "last_ms": audio_ms,
                "final": final,
                "result_index": index,
                "piece_closed": False,
                "force_checkpoint": False,
            }
            self.items.append(target)
            self.current = len(self.items) - 1
            self._by_index.setdefault(index, []).append(self.current)
        else:
            if final or not target["final"]:
                target["text"] = text
            target["final"] = bool(target["final"] or final)
            target["last_ms"] = max(target["last_ms"], audio_ms)
            if start is not None:
                target["min_start"] = min(target["min_start"], start) if target["min_start"] is not None else start
                target["max_start"] = max(target["max_start"], start) if target["max_start"] is not None else start
        if len(alts) > 1 and not alts[-1].get("text"):
            target["piece_closed"] = True
        target["force_checkpoint"] = bool(result.get("is_force_finished"))
        if result.get("is_vad_finished"):
            self._closed_indexes.add(index)

    def accept(self, text: str, *, start: Any = None, audio_ms: float = 0, final: bool = False) -> None:
        if not text.strip():
            return
        current = self.items[self.current] if self.current is not None else None
        target = None
        if isinstance(start, (int, float)):
            for item in reversed(self.items):
                if (
                    item["min_start"] is not None
                    and item["min_start"] - 1 <= start <= item["max_start"] + 1
                    and _related_text(item["text"], text)
                ):
                    target = item
                    break
        if target is None and current:
            boundary = (
                len(text) * 2 < len(current["text"])
                or (
                    start is not None
                    and current["min_start"] is not None
                    and start > current["min_start"] + 1
                    and (len(text) < len(current["text"]) or (final and not _related_text(current["text"], text)))
                )
            )
            later = (
                start is not None
                and current["last_ms"] > 0
                and start > current["last_ms"] / 1000.0 + 0.5
                and audio_ms - current["last_ms"] > 2000
            )
            if not later and (
                not boundary
                or (
                    final
                    and start is not None
                    and current["min_start"] is not None
                    and current["min_start"] - 1 <= start <= current["max_start"] + 1
                )
            ):
                target = current
        if target is None:
            target = {
                "text": text,
                "min_start": start,
                "max_start": start,
                "first_ms": audio_ms,
                "last_ms": audio_ms,
                "final": final,
            }
            self.items.append(target)
            self.current = len(self.items) - 1
        else:
            if final or not target["final"]:
                target["text"] = text
            target["final"] = bool(target["final"] or final)
            target["last_ms"] = max(target["last_ms"], audio_ms)
            if start is not None:
                target["min_start"] = min(target["min_start"], start) if target["min_start"] is not None else start
                target["max_start"] = max(target["max_start"], start) if target["max_start"] is not None else start

    def text(self) -> str:
        texts = [item["text"] for item in self.items]
        for i in range(1, len(self.items)):
            prev, cur = self.items[i - 1], self.items[i]
            if prev.get("result_index") is not None and cur.get("result_index") is not None:
                if prev["result_index"] != cur["result_index"]:
                    continue
            if cur["min_start"] is None or prev["last_ms"] / 1000.0 - cur["min_start"] < 1:
                continue
            a, b = _norm_text(prev["text"]), _norm_text(cur["text"])
            size = next((n for n in range(min(len(a), len(b)), 11, -1) if a[-n:] == b[:n]), 0)
            if size:
                idxs = [j for j, c in enumerate(cur["text"]) if re.match(r"\w", c)]
                if len(idxs) >= size:
                    texts[i] = cur["text"][idxs[size - 1] + 1:].lstrip("，。！？、；：,.!?;: ")
        return "".join(texts).strip()


# ==================== Opus 编码器（16kHz mono 20ms 帧） ====================

def encode_pcm_to_opus_frames(pcm_data: bytes, sample_rate: int = 16000, channels: int = 1, frame_ms: int = 20) -> List[bytes]:
    try:
        import opuslib  # type: ignore
    except Exception as e:
        raise RuntimeError(f"缺少 opuslib/libopus0 依赖，请重建容器镜像: {e}") from e

    if len(pcm_data) & 1:
        pcm_data = pcm_data[:-1]
    enc = opuslib.Encoder(sample_rate, channels, opuslib.APPLICATION_VOIP)
    try:
        enc.complexity = 4
    except Exception:
        pass
    samples_per_frame = sample_rate * frame_ms // 1000
    bytes_per_frame = samples_per_frame * channels * 2
    frames: List[bytes] = []
    for off in range(0, len(pcm_data), bytes_per_frame):
        chunk = pcm_data[off:off + bytes_per_frame]
        if len(chunk) < bytes_per_frame:
            chunk += b"\x00" * (bytes_per_frame - len(chunk))
        frames.append(enc.encode(chunk, samples_per_frame))
    if not frames:
        frames.append(enc.encode(b"\x00" * bytes_per_frame, samples_per_frame))
    return frames


# ==================== 豆包输入法设备注册与 ASR ====================

def load_ime_creds() -> Optional[Dict[str, Any]]:
    global _IME_CREDS_CACHE
    p = ime_creds_path()
    ps = str(p)
    try:
        st = p.stat()
    except OSError:
        _IME_CREDS_CACHE = (ps, -1, -1, None)
        return None
    if _IME_CREDS_CACHE[0] == ps and _IME_CREDS_CACHE[1] == st.st_mtime_ns and _IME_CREDS_CACHE[2] == st.st_size:
        return dict(_IME_CREDS_CACHE[3]) if _IME_CREDS_CACHE[3] is not None else None
    try:
        data = json.loads(p.read_text(encoding="utf-8"))
        if isinstance(data, dict) and data.get("device_id"):
            _IME_CREDS_CACHE = (ps, st.st_mtime_ns, st.st_size, data)
            return dict(data)
    except Exception:
        pass
    _IME_CREDS_CACHE = (ps, st.st_mtime_ns, st.st_size, None)
    return None


def clear_ime_creds() -> None:
    global _IME_CREDS_CACHE
    _IME_CREDS_CACHE = ("", -1, -1, None)
    p = ime_creds_path()
    try:
        p.unlink(missing_ok=True)
    except Exception:
        pass


def ime_creds_status() -> Dict[str, Any]:
    c = load_ime_creds() or {}
    return {
        "registered": bool(c.get("device_id")),
        "device_id": str(c.get("device_id") or ""),
        "has_token": bool(c.get("token")),
        "updated_at": c.get("updated_at") or 0,
        "file": str(ime_creds_path()),
    }


async def register_ime_device(timeout_s: float = 8.0) -> Dict[str, Any]:
    cdid = str(uuid.uuid4())
    openudid = secrets.token_hex(8)
    clientudid = str(uuid.uuid4())
    now_ms = int(time.time() * 1000)
    header = {
        **IME_APP_CONFIG,
        **IME_DEVICE_CONFIG,
        "device_id": 0,
        "install_id": 0,
        "openudid": openudid,
        "clientudid": clientudid,
        "cdid": cdid,
        "region": "CN",
        "tz_name": "Asia/Shanghai",
        "tz_offset": 28800,
        "sim_region": "cn",
        "carrier_region": "cn",
        "cpu_abi": "arm64-v8a",
        "build_serial": "unknown",
        "not_request_sender": 0,
        "sig_hash": "",
        "google_aid": "",
        "mc": "",
        "serial_number": "",
    }
    body = {"magic_tag": "ss_app_log", "header": header, "_gen_time": now_ms}
    params = {
        "device_platform": "android",
        "os": "android",
        "ssmix": "a",
        "_rticket": str(now_ms),
        "cdid": cdid,
        "channel": IME_APP_CONFIG["channel"],
        "aid": str(IME_APP_CONFIG["aid"]),
        "app_name": IME_APP_CONFIG["app_name"],
        "version_code": str(IME_APP_CONFIG["version_code"]),
        "version_name": IME_APP_CONFIG["version_name"],
        "manifest_version_code": str(IME_APP_CONFIG["manifest_version_code"]),
        "update_version_code": str(IME_APP_CONFIG["update_version_code"]),
        "resolution": IME_DEVICE_CONFIG["resolution"],
        "dpi": IME_DEVICE_CONFIG["dpi"],
        "device_type": IME_DEVICE_CONFIG["device_type"],
        "device_brand": IME_DEVICE_CONFIG["device_brand"],
        "language": IME_DEVICE_CONFIG["language"],
        "os_api": IME_DEVICE_CONFIG["os_api"],
        "os_version": IME_DEVICE_CONFIG["os_version"],
        "ac": "wifi",
    }
    c = _get_doubao_http()
    resp = await c.post(IME_REGISTER_URL, params=params, json=body, headers={"User-Agent": IME_USER_AGENT}, timeout=timeout_s)
    resp.raise_for_status()
    rj = resp.json()
    did = str(rj.get("device_id") or rj.get("device_id_str") or "")
    if not did or did == "0":
        raise RuntimeError(f"doubao_ime register returned empty device_id: {str(rj)[:180]}")
    return {
        "device_id": did,
        "install_id": str(rj.get("install_id") or rj.get("install_id_str") or ""),
        "cdid": cdid,
        "openudid": openudid,
        "clientudid": clientudid,
        "token": "",
        "updated_at": int(time.time()),
    }


async def fetch_ime_token(device_id: str, cdid: str, timeout_s: float = 8.0) -> str:
    params = {
        "device_platform": "android",
        "os": "android",
        "ssmix": "a",
        "_rticket": str(int(time.time() * 1000)),
        "cdid": cdid or str(uuid.uuid4()),
        "channel": IME_APP_CONFIG["channel"],
        "aid": str(IME_APP_CONFIG["aid"]),
        "app_name": IME_APP_CONFIG["app_name"],
        "version_code": str(IME_APP_CONFIG["version_code"]),
        "version_name": IME_APP_CONFIG["version_name"],
        "device_id": str(device_id),
    }
    body_bytes = b"body=null"
    x_ss_stub = hashlib.md5(body_bytes).hexdigest().upper()
    headers = {"User-Agent": IME_USER_AGENT, "x-ss-stub": x_ss_stub}
    c = _get_doubao_http()
    resp = await c.post(IME_SETTINGS_URL, params=params, content=body_bytes, headers=headers, timeout=timeout_s)
    resp.raise_for_status()
    sj = resp.json()
    token = (((sj.get("data") or {}).get("settings") or {}).get("asr_config") or {}).get("app_key", "")
    if not token:
        raise RuntimeError(f"doubao_ime settings missing app_key: {str(sj)[:180]}")
    return str(token)


async def ensure_ime_creds(*, force_refresh_token: bool = False, force_reregister: bool = False, timeout_s: float = 8.0) -> Dict[str, Any]:
    async with _get_ime_lock():
        creds = None if force_reregister else load_ime_creds()
        changed = False
        if not creds or not creds.get("device_id"):
            creds = await register_ime_device(timeout_s=timeout_s)
            changed = True
        if force_refresh_token or not creds.get("token"):
            creds["token"] = await fetch_ime_token(creds["device_id"], creds.get("cdid") or "", timeout_s=timeout_s)
            creds["updated_at"] = int(time.time())
            changed = True
        if changed:
            _write_json_atomic(ime_creds_path(), creds)
        return dict(creds)


async def _doubao_ime_once(wav_bytes: bytes, creds: Dict[str, Any], cfg: Dict[str, Any]) -> str:
    pcm = _strip_wav_header(wav_bytes)
    opus_frames = await asyncio.to_thread(encode_pcm_to_opus_frames, pcm, 16000, 1, 20)
    device_id = str(creds["device_id"])
    token = str(creds["token"])
    timeout_s = max(4.0, float(cfg.get("asr_timeout_s", 5.0)))
    enable_punc = bool(cfg.get("doubao_ime_enable_punc", True))
    app_name = str(cfg.get("doubao_ime_app_name") or "com.android.chrome").strip()
    realtime = bool(cfg.get("doubao_ime_realtime", False))

    ws_url = f"{IME_WS_URL}?aid={IME_AID}&device_id={device_id}"
    headers = {
        "User-Agent": IME_USER_AGENT,
        "proto-version": "v2",
        "x-custom-keepalive": "true",
    }
    session_payload = json.dumps({
        "audio_info": {"channel": 1, "format": "speech_opus", "sample_rate": 16000},
        "enable_punctuation": enable_punc,
        "enable_speech_rejection": False,
        "extra": {
            "app_name": app_name,
            "cell_compress_rate": 8,
            "did": device_id,
            "enable_asr_threepass": True,
            "enable_asr_twopass": True,
            "input_mode": "tool",
        },
    }, ensure_ascii=False)
    req_id = str(uuid.uuid4())
    merger = StreamingMerger()

    async def _run() -> str:
        async with _ws_connect(ws_url, headers=headers, open_timeout=min(timeout_s, 6.0)) as ws:
            # 1. StartTask
            await ws.send(encode_asr_request(token=token, method_name="StartTask", request_id=req_id))
            raw = await asyncio.wait_for(ws.recv(), timeout=timeout_s)
            p = decode_asr_response(raw if isinstance(raw, bytes) else raw.encode("utf-8"))
            if p["message_type"] in ("TaskFailed", "SessionFailed"):
                raise RuntimeError(f"doubao_ime StartTask failed: {p['status_code']} {p['status_message']}")

            # 2. StartSession
            await ws.send(encode_asr_request(token=token, method_name="StartSession", payload=session_payload, request_id=req_id))
            raw = await asyncio.wait_for(ws.recv(), timeout=timeout_s)
            p = decode_asr_response(raw if isinstance(raw, bytes) else raw.encode("utf-8"))
            if p["message_type"] in ("TaskFailed", "SessionFailed"):
                raise RuntimeError(f"doubao_ime StartSession failed: {p['status_code']} {p['status_message']}")

            # 3. Send audio frames + FinishSession concurrently with receiving
            async def _send() -> None:
                ts_ms = int(time.time() * 1000)
                total = len(opus_frames)
                for i, frame in enumerate(opus_frames):
                    if i == 0:
                        fs = FRAME_STATE_FIRST
                    elif i == total - 1:
                        fs = FRAME_STATE_LAST
                    else:
                        fs = FRAME_STATE_MIDDLE
                    meta = json.dumps({"extra": {}, "timestamp_ms": ts_ms + i * 20})
                    await ws.send(encode_asr_request(
                        method_name="TaskRequest",
                        payload=meta,
                        audio_data=frame,
                        request_id=req_id,
                        frame_state=fs,
                    ))
                    if realtime:
                        await asyncio.sleep(0.02)
                await ws.send(encode_asr_request(token=token, method_name="FinishSession", request_id=req_id))

            async def _recv() -> None:
                while True:
                    msg = await asyncio.wait_for(ws.recv(), timeout=timeout_s)
                    pb = decode_asr_response(msg if isinstance(msg, bytes) else msg.encode("utf-8"))
                    mt = pb["message_type"]
                    if mt in ("TaskFailed", "SessionFailed"):
                        raise RuntimeError(f"doubao_ime {mt}: {pb['status_code']} {pb['status_message']}")
                    if pb["result_json"]:
                        try:
                            j = json.loads(pb["result_json"])
                            if isinstance(j, dict):
                                merger.accept_json(j)
                        except Exception:
                            pass
                    if mt == "SessionFinished":
                        return

            send_task = asyncio.create_task(_send())
            try:
                await _recv()
            finally:
                send_task.cancel()
                await asyncio.gather(send_task, return_exceptions=True)
            txt = merger.text()
            if not txt:
                raise DoubaoNoSpeech("doubao_ime empty text")
            return txt

    return await asyncio.wait_for(_run(), timeout=timeout_s + max(3.0, len(pcm) / 32000.0))


async def asr_doubao_ime(wav_bytes: bytes, cfg: Dict[str, Any]) -> str:
    """豆包输入法免配置 ASR：凭据缓存失效自动刷新 token 或重新注册虚拟设备重试一次。"""
    creds = await ensure_ime_creds(timeout_s=max(5.0, float(cfg.get("asr_timeout_s", 5.0))))
    try:
        return await _doubao_ime_once(wav_bytes, creds, cfg)
    except DoubaoNoSpeech:
        raise
    except Exception as e:
        msg = str(e).lower()
        if any(k in msg for k in ("taskfailed", "sessionfailed", "token", "auth", "401", "403", "expired")):
            log.info("doubao_ime auth/token error (%s), refreshing token and retrying", e)
            cur = load_ime_creds()
            if cur and cur.get("token") and cur.get("token") != creds.get("token"):
                creds2 = cur
            else:
                creds2 = await ensure_ime_creds(force_refresh_token=True)
            try:
                return await _doubao_ime_once(wav_bytes, creds2, cfg)
            except DoubaoNoSpeech:
                raise
            except Exception as e2:
                log.info("doubao_ime token refresh retry failed (%s), re-registering device", e2)
                creds3 = await ensure_ime_creds(force_reregister=True, force_refresh_token=True)
                return await _doubao_ime_once(wav_bytes, creds3, cfg)
        raise


# ==================== 豆包网页账号扫码登录与 ASR ====================

def _gen_numeric_id() -> str:
    # 19 位十进制数字 ID（匹配豆包 web_id / device_id 常见格式）
    return str(secrets.randbelow(8 * 10 ** 18) + 10 ** 18)


def parse_cookie_header(raw: str) -> Dict[str, str]:
    out: Dict[str, str] = {}
    for seg in (raw or "").split(";"):
        seg = seg.strip()
        if "=" not in seg:
            continue
        k, v = seg.split("=", 1)
        k = k.strip()
        v = v.strip()
        if k and v:
            out[k] = v
    return out


def validate_web_session(sess: Optional[Dict[str, Any]]) -> bool:
    if not isinstance(sess, dict):
        return False
    cookies = sess.get("cookies")
    if not isinstance(cookies, dict) or not cookies:
        return False
    return bool(str(sess.get("device_id") or "").strip() and str(sess.get("web_id") or "").strip())


def load_web_session() -> Optional[Dict[str, Any]]:
    global _WEB_SESS_CACHE
    p = web_session_path()
    ps = str(p)
    try:
        st = p.stat()
    except OSError:
        _WEB_SESS_CACHE = (ps, -1, -1, None)
        return None
    if _WEB_SESS_CACHE[0] == ps and _WEB_SESS_CACHE[1] == st.st_mtime_ns and _WEB_SESS_CACHE[2] == st.st_size:
        return dict(_WEB_SESS_CACHE[3]) if _WEB_SESS_CACHE[3] is not None else None
    try:
        data = json.loads(p.read_text(encoding="utf-8"))
        if validate_web_session(data):
            _WEB_SESS_CACHE = (ps, st.st_mtime_ns, st.st_size, data)
            return dict(data)
    except Exception:
        pass
    _WEB_SESS_CACHE = (ps, st.st_mtime_ns, st.st_size, None)
    return None


def save_web_session(sess: Dict[str, Any]) -> Dict[str, Any]:
    cookies = sess.get("cookies") or {}
    if not isinstance(cookies, dict) or not cookies:
        raise ValueError("缺少有效豆包 Cookie")
    clean = {
        "cookies": {str(k): str(v) for k, v in cookies.items() if k},
        "device_id": str(sess.get("device_id") or _gen_numeric_id()).strip(),
        "web_id": str(sess.get("web_id") or _gen_numeric_id()).strip(),
        "nickname": str(sess.get("nickname") or "").strip(),
        "updated_at": int(time.time()),
    }
    _write_json_atomic(web_session_path(), clean, mode=0o600)
    return clean


def clear_web_session() -> None:
    try:
        web_session_path().unlink(missing_ok=True)
    except Exception:
        pass


def web_session_status() -> Dict[str, Any]:
    s = load_web_session()
    if not s:
        return {"logged": False, "nickname": "", "device_id": "", "web_id": "", "cookie_count": 0, "updated_at": 0}
    return {
        "logged": True,
        "nickname": s.get("nickname") or "",
        "device_id": s.get("device_id") or "",
        "web_id": s.get("web_id") or "",
        "cookie_count": len(s.get("cookies") or {}),
        "updated_at": s.get("updated_at") or 0,
    }


def cookie_header_from_dict(cookies: Dict[str, str]) -> str:
    return "; ".join(f"{k}={v}" for k, v in cookies.items() if k)


def build_doubao_web_ws_url(device_id: str, web_id: str) -> str:
    q = dict(
        WEB_FIXED_QUERY,
        device_id=device_id,
        web_id=web_id,
        tea_uuid=web_id,
        web_tab_id=str(uuid.uuid4()),
    )
    return f"{WEB_WSS_URL}?{urlencode(q)}"


def _extract_web_ids_from_html_or_cookies(html_text: str, cookies: Dict[str, str]) -> Tuple[str, str]:
    dev_id = ""
    web_id = ""
    m_web = re.search(r'"web_id"\s*:\s*"?(\d{10,22})"?', html_text or "") or re.search(
        r'samantha_web_web_id["\']?\s*[:=]\s*["\']?(\d{10,22})', html_text or ""
    )
    if m_web:
        web_id = m_web.group(1)
    m_dev = re.search(r'"device_id"\s*:\s*"?(\d{10,22})"?', html_text or "")
    if m_dev:
        dev_id = m_dev.group(1)
    # 若页面未暴露，回退使用 ttwid 或随机 19 位 ID（实测可用）
    if not web_id:
        web_id = _gen_numeric_id()
    if not dev_id:
        dev_id = web_id
    return dev_id, web_id


async def _fetch_profile_nickname(cookies: Dict[str, str], timeout_s: float = 8.0) -> str:
    headers = {
        "User-Agent": WEB_USER_AGENT,
        "Origin": WEB_ORIGIN,
        "Referer": WEB_LOGIN_URL,
        "Cookie": cookie_header_from_dict(cookies),
    }
    try:
        c = _get_doubao_http()
        r = await c.get(WEB_PROFILE_URL, headers=headers, timeout=timeout_s)
        if r.status_code == 200:
            j = r.json()
            if j.get("code") == 0:
                return str((((j.get("data") or {}).get("profile_brief") or {}).get("nickname")) or "")
    except Exception:
        pass
    return ""


async def doubao_web_qr_start(timeout_s: float = 10.0) -> Dict[str, Any]:
    """申请豆包官网 Passport 扫码登录二维码（返回 data:image/png;base64,... 与 token）。"""
    qp = {
        "aid": WEB_AID,
        "service": WEB_ORIGIN,
        "account_sdk_source": "web",
        "language": "zh",
        "next": WEB_LOGIN_URL,
    }
    headers = _web_qr_headers()
    async with httpx.AsyncClient(timeout=timeout_s, follow_redirects=True) as c:
        # 先访问 /chat/ 预热拿到 ttwid / hook_slardar_session_id，避免 Passport 扫码确认时缺会话 Cookie 报 2156
        try:
            await c.get(
                WEB_LOGIN_URL,
                headers={
                    "User-Agent": WEB_USER_AGENT,
                    "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
                    "Accept-Language": "zh-CN,zh;q=0.9",
                },
            )
        except Exception as e:
            log.warning("doubao_web /chat/ warmup warning: %s", e)
        r = await c.get(WEB_QR_GET_URL, params=qp, headers=headers)
        r.raise_for_status()
        j = r.json()
        jar_cookies = {ck.name: ck.value for ck in c.cookies.jar if ck.value}
        log.info("doubao_web qr/get msg=%s cookies=%s logid=%s",
                 j.get("message"), sorted(jar_cookies.keys()), r.headers.get("x-tt-logid", ""))
    data = j.get("data") or {}
    if j.get("message") != "success" or not data.get("token"):
        err_code = data.get("error_code")
        desc = data.get("description") or j.get("message") or "获取二维码失败"
        raise RuntimeError(f"豆包二维码接口异常 ({err_code}): {desc}")

    token = str(data["token"])
    qr_img = str(data.get("qrcode") or "")
    if qr_img and not qr_img.startswith("data:"):
        qr_img = "data:image/png;base64," + qr_img

    with _LOCK:
        # 清理过期临时会话
        now = time.time()
        expired_keys = [k for k, v in _QR_SESSIONS.items() if now - v.get("ts", 0) > 600]
        for k in expired_keys:
            _QR_SESSIONS.pop(k, None)
        while len(_QR_SESSIONS) >= _QR_MAX_SESSIONS:
            oldest = min(_QR_SESSIONS, key=lambda k: _QR_SESSIONS[k].get("ts", 0))
            _QR_SESSIONS.pop(oldest, None)
        _QR_SESSIONS[token] = {"cookies": jar_cookies, "ts": now, "created": time.monotonic()}

    return {
        "ok": True,
        "token": token,
        "qrcode": qr_img,
        "qrcode_index_url": str(data.get("qrcode_index_url") or ""),
        "expire_time": data.get("expire_time") or 0,
        "web_name": str(data.get("web_name") or "豆包 Web"),
        "captcha": bool(data.get("captcha")),
    }


async def doubao_web_qr_check(token: str, timeout_s: float = 10.0) -> Dict[str, Any]:
    """轮询豆包扫码状态；confirmed 时自动跟随 redirect_url 提取完整 Cookie 并持久化。"""
    tok = (token or "").strip()
    if not tok:
        return {"ok": False, "status": "error", "error": "缺少二维码 token"}

    with _LOCK:
        sess_buf = _QR_SESSIONS.get(tok)
        if not sess_buf or time.monotonic() - float(sess_buf.get("created", 0)) > 600:
            _QR_SESSIONS.pop(tok, None)
            return {"ok": True, "status": "expired", "message": "二维码已过期，请点击刷新"}
        init_cookies = dict(sess_buf.get("cookies") or {})

    qp = {
        "aid": WEB_AID,
        "service": WEB_ORIGIN,
        "account_sdk_source": "web",
        "language": "zh",
        "next": WEB_LOGIN_URL,
        "token": tok,
        "need_short_url": "true",
    }
    csrf_tok = init_cookies.get("passport_csrf_token") or init_cookies.get("passport_csrf_token_default") or ""
    headers = _web_qr_headers(csrf_tok)
    async with httpx.AsyncClient(timeout=timeout_s, follow_redirects=False, cookies=init_cookies) as c:
        r = await c.get(WEB_QR_CHECK_URL, params=qp, headers=headers)
        r.raise_for_status()
        try:
            j = r.json()
        except Exception:
            return {"ok": False, "status": "error", "error": "豆包扫码接口返回非 JSON 响应"}
        merged_cookies = dict(init_cookies)
        for ck in c.cookies.jar:
            if ck.value:
                merged_cookies[ck.name] = ck.value
        with _LOCK:
            if tok in _QR_SESSIONS:
                _QR_SESSIONS[tok]["cookies"] = dict(merged_cookies)

        data = j.get("data") or {}
        if data.get("captcha"):
            return {"ok": True, "status": "captcha", "message": "触发豆包安全验证，请改用手动导入 Cookie 登录"}

        st = str(data.get("status") or "").lower()
        if st in ("new", "waiting"):
            return {"ok": True, "status": "new", "message": "等待手机豆包 App 扫码…"}
        if st == "scanned":
            return {"ok": True, "status": "scanned", "message": "已扫码，请在手机豆包 App 点击确认登录"}
        if st == "expired":
            with _LOCK:
                _QR_SESSIONS.pop(tok, None)
            return {"ok": True, "status": "expired", "message": "二维码已过期，请点击刷新"}
        if st == "refused":
            with _LOCK:
                _QR_SESSIONS.pop(tok, None)
            return {"ok": True, "status": "refused", "message": "已在手机端取消登录"}
        if st != "confirmed":
            err_code = data.get("error_code")
            desc = data.get("description") or j.get("message") or st or "未知状态"
            err_num = 0
            try:
                err_num = int(err_code) if err_code not in (None, "") else 0
            except (TypeError, ValueError):
                err_num = -1
            if err_num != 0:
                log.warning("doubao_web qr/check err=%s status=%s desc=%s logid=%s",
                            err_code, st, desc, r.headers.get("x-tt-logid", ""))
                if err_num == 2156 or "繁忙" in desc:
                    return {
                        "ok": True,
                        "status": "busy",
                        "error_code": err_code,
                        "retryable": True,
                        "message": f"豆包服务繁忙 ({err_code})，正在自动重试…",
                    }
                return {"ok": False, "status": "error", "error_code": err_code, "error": f"({err_code}) {desc}"}
            return {"ok": True, "status": st or "new", "message": desc}

        # confirmed：跟随 redirect_url 与访问 /chat 收集完整 Cookie（含 sessionid / sid_tt / ttwid）
        redirect_url = str(data.get("redirect_url") or "").strip()
        if redirect_url and urlparse(redirect_url).scheme not in ("http", "https"):
            redirect_url = ""
        html_text = ""
        follow_client = httpx.AsyncClient(timeout=timeout_s, follow_redirects=True, cookies=merged_cookies)
        async with follow_client as fc:
            if redirect_url:
                try:
                    rr = await fc.get(redirect_url, headers={"User-Agent": WEB_USER_AGENT, "Referer": WEB_LOGIN_URL})
                    html_text = rr.text or ""
                except Exception as e:
                    log.warning("doubao_web redirect follow warning: %s", e)
            try:
                cr = await fc.get(WEB_LOGIN_URL, headers={"User-Agent": WEB_USER_AGENT, "Referer": WEB_ORIGIN})
                if not html_text:
                    html_text = cr.text or ""
            except Exception as e:
                log.warning("doubao_web chat page fetch warning: %s", e)
            for ck in fc.cookies.jar:
                if ck.value:
                    merged_cookies[ck.name] = ck.value

    if not merged_cookies:
        return {"ok": False, "status": "error", "error": "扫码确认成功，但未收到有效 Cookie"}

    dev_id, web_id = _extract_web_ids_from_html_or_cookies(html_text, merged_cookies)
    nickname = await _fetch_profile_nickname(merged_cookies, timeout_s=timeout_s)
    saved = save_web_session({
        "cookies": merged_cookies,
        "device_id": dev_id,
        "web_id": web_id,
        "nickname": nickname,
    })
    with _LOCK:
        _QR_SESSIONS.pop(tok, None)

    return {
        "ok": True,
        "status": "confirmed",
        "message": f"登录成功{('：' + nickname) if nickname else ''}",
        "session": {
            "logged": True,
            "nickname": saved.get("nickname") or "",
            "device_id": saved.get("device_id") or "",
            "web_id": saved.get("web_id") or "",
            "cookie_count": len(saved.get("cookies") or {}),
            "updated_at": saved.get("updated_at") or 0,
        },
    }


async def import_web_session(raw_input: str, device_id: str = "", web_id: str = "") -> Dict[str, Any]:
    """支持手动粘贴 Cookie 头字符串或 JSON（含 cookies/device_id/web_id）导入会话。"""
    s = (raw_input or "").strip()
    if not s:
        raise ValueError("请输入豆包 Cookie 或 asr_params.json 内容")
    cookies: Dict[str, str] = {}
    did = (device_id or "").strip()
    wid = (web_id or "").strip()
    if s.startswith("{"):
        obj = json.loads(s)
        if isinstance(obj.get("cookies"), dict):
            cookies = {str(k): str(v) for k, v in obj["cookies"].items() if k}
        elif isinstance(obj.get("cookie"), str):
            cookies = parse_cookie_header(obj["cookie"])
        did = did or str(obj.get("device_id") or "").strip()
        wid = wid or str(obj.get("web_id") or "").strip()
    else:
        if s.lower().startswith("cookie:"):
            s = s.split(":", 1)[1].strip()
        cookies = parse_cookie_header(s)
    if not cookies:
        raise ValueError("未能解析出任何 Cookie 键值对，请检查格式")
    if not wid:
        wid = _gen_numeric_id()
    if not did:
        did = wid
    nickname = await _fetch_profile_nickname(cookies)
    saved = save_web_session({"cookies": cookies, "device_id": did, "web_id": wid, "nickname": nickname})
    return {
        "logged": True,
        "nickname": saved.get("nickname") or "",
        "device_id": saved.get("device_id") or "",
        "web_id": saved.get("web_id") or "",
        "cookie_count": len(saved.get("cookies") or {}),
        "updated_at": saved.get("updated_at") or 0,
    }


def _handle_web_message(message: Any) -> Tuple[str, bool]:
    """解析 ws-samantha 消息，返回 (text, finished)。认证错误抛 DoubaoWebAuthError。"""
    if isinstance(message, bytes):
        message = message.decode("utf-8", "replace")
    try:
        data = json.loads(message)
    except Exception:
        return "", False
    if not isinstance(data, dict):
        return "", False
    code = data.get("code", 0)
    msg = str(data.get("message") or "")
    event = str(data.get("event") or "")
    if code != 0:
        low = msg.lower()
        if code == WEB_AUTH_ERROR_CODE or any(k in low for k in WEB_AUTH_KEYWORDS):
            raise DoubaoWebAuthError(f"豆包网页账号登录态已失效 ({code}): {msg}")
        raise RuntimeError(f"doubao_web error {code}: {msg}")
    if event == "result":
        res = data.get("result")
        txt = res.get("Text") if isinstance(res, dict) else ""
        return (str(txt).strip() if txt else ""), False
    if event == "finish":
        return "", True
    return "", False


async def asr_doubao_web(wav_bytes: bytes, cfg: Dict[str, Any]) -> str:
    sess = load_web_session()
    if not sess:
        raise DoubaoWebAuthError("doubao_web not logged in")
    pcm = _strip_wav_header(wav_bytes)
    timeout_s = max(4.0, float(cfg.get("asr_timeout_s", 5.0)))
    ws_url = build_doubao_web_ws_url(sess["device_id"], sess["web_id"])
    headers = {
        "Cookie": cookie_header_from_dict(sess["cookies"]),
        "Origin": WEB_ORIGIN,
        "User-Agent": WEB_USER_AGENT,
    }
    # 末尾附加 0.4s 静音，帮助服务端 VAD 迅速定稿出 finish
    pcm_padded = pcm + bytes(12800)

    async def _run() -> str:
        async with _ws_connect(ws_url, headers=headers, open_timeout=min(timeout_s, 6.0)) as ws:
            best_text = ""
            send_done = asyncio.Event()

            async def _send() -> None:
                try:
                    for off in range(0, len(pcm_padded), WEB_CHUNK_BYTES):
                        await ws.send(pcm_padded[off:off + WEB_CHUNK_BYTES])
                finally:
                    send_done.set()

            async def _recv() -> str:
                nonlocal best_text
                last_text_at: Optional[float] = None
                send_finished_at: Optional[float] = None
                while True:
                    if send_done.is_set() and send_finished_at is None:
                        send_finished_at = time.monotonic()
                    wait_t = WEB_QUIET_PERIOD_S if (send_done.is_set() and best_text) else min(timeout_s, 2.0)
                    try:
                        msg = await asyncio.wait_for(ws.recv(), timeout=wait_t)
                    except asyncio.TimeoutError:
                        if send_done.is_set() and best_text and last_text_at is not None:
                            if time.monotonic() - last_text_at >= WEB_QUIET_PERIOD_S:
                                return best_text
                        if send_done.is_set() and last_text_at is None and send_finished_at is not None:
                            if time.monotonic() - send_finished_at >= timeout_s:
                                raise DoubaoNoSpeech("doubao_web empty text")
                        continue
                    except websockets.exceptions.ConnectionClosed:
                        if best_text:
                            return best_text
                        raise DoubaoNoSpeech("doubao_web closed without text")
                    txt, finished = _handle_web_message(msg)
                    if txt:
                        best_text = txt
                        last_text_at = time.monotonic()
                    if finished:
                        if not best_text:
                            raise DoubaoNoSpeech("doubao_web finish without text")
                        return best_text

            send_task = asyncio.create_task(_send())
            try:
                return await _recv()
            finally:
                send_task.cancel()
                await asyncio.gather(send_task, return_exceptions=True)

    return await asyncio.wait_for(_run(), timeout=timeout_s + max(3.0, len(pcm) / 32000.0))


# ==================== 豆包网页账号 TTS（复刻 callmerio/doubao-tts & VanillaNahida/doubao-tts-webui） ====================

def resolve_web_tts_speaker(speaker: str) -> str:
    s = (speaker or "").strip()
    if not s:
        return WEB_TTS_SPEAKERS["taozi"]
    return WEB_TTS_SPEAKERS.get(s.lower(), s)


def build_doubao_web_tts_url(
    device_id: str,
    web_id: str,
    speaker: str = "zh_female_taozi_conversation_v4_wvae_bigtts",
    audio_format: str = "mp3",
    speech_rate: float = 0.0,
    pitch: float = 0.0,
    language: str = "zh",
) -> str:
    fmt = "aac" if str(audio_format or "mp3").strip().lower() == "aac" else "mp3"
    sr = max(-1.0, min(1.0, float(speech_rate or 0.0)))
    pt = max(-1.0, min(1.0, float(pitch or 0.0)))
    params = {
        "speaker": resolve_web_tts_speaker(speaker),
        "format": fmt,
        "speech_rate": int(round(sr * 100)) if sr != 0 else 0,
        "pitch": int(round(pt * 100)) if pt != 0 else 0,
        "version_code": "20800",
        "language": language or "zh",
        "device_platform": "web",
        "aid": WEB_AID,
        "real_aid": WEB_AID,
        "pkg_type": "release_version",
        "device_id": device_id,
        "pc_version": WEB_TTS_PC_VERSION,
        "web_id": web_id,
        "tea_uuid": web_id,
        "region": "",
        "sys_region": "",
        "samantha_web": "1",
        "use-olympus-account": "1",
        "web_tab_id": str(uuid.uuid4()),
    }
    return f"{WEB_TTS_WSS_URL}?{urlencode(params)}"


async def doubao_web_tts_chunks(
    text: str,
    cfg: Dict[str, Any],
    voice_override: str = "",
):
    """流式产出豆包网页账号 TTS 音频块（复用 doubao_web_session.json 扫码 Cookie）。"""
    sess = load_web_session()
    if not sess:
        raise DoubaoWebAuthError("doubao_web not logged in")
    t = (text or "").strip()
    if not t:
        return
    voices_raw = voice_override or cfg.get("doubao_web_tts_voice") or ""
    voices = [v.strip() for v in re.split(r"[,;，；\r\n]+", str(voices_raw)) if v.strip()]
    if not voices:
        voices = [WEB_TTS_SPEAKERS["taozi"]]
    fmt = str(cfg.get("doubao_web_tts_format") or "mp3").strip().lower()
    rate = float(cfg.get("doubao_web_tts_speed") or 0.0)
    pitch = float(cfg.get("doubao_web_tts_pitch") or 0.0)
    timeout_s = max(6.0, float(cfg.get("tts_timeout_s", 8.0)))

    headers = {
        "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8",
        "Cache-Control": "no-cache",
        "Pragma": "no-cache",
        "Origin": WEB_ORIGIN,
        "User-Agent": WEB_USER_AGENT,
        "Cookie": cookie_header_from_dict(sess["cookies"]),
    }

    last_err: Exception = RuntimeError("doubao_web tts failed")
    for spk in voices:
        got_audio = False
        ws_url = build_doubao_web_tts_url(
            sess["device_id"], sess["web_id"],
            speaker=spk, audio_format=fmt, speech_rate=rate, pitch=pitch,
        )
        try:
            async with _ws_connect(ws_url, headers=headers, open_timeout=min(timeout_s, 6.0)) as ws:
                await ws.send(json.dumps({"event": "text", "text": t}, ensure_ascii=False))
                await ws.send(json.dumps({"event": "finish"}))
                saw_sentence_end = False
                while True:
                    wait_t = 0.25 if (saw_sentence_end and got_audio) else timeout_s
                    try:
                        msg = await asyncio.wait_for(ws.recv(), timeout=wait_t)
                    except asyncio.TimeoutError:
                        break
                    except websockets.exceptions.ConnectionClosed:
                        break
                    if isinstance(msg, bytes):
                        if msg:
                            got_audio = True
                            yield msg
                    else:
                        try:
                            data = json.loads(msg)
                        except Exception:
                            continue
                        if not isinstance(data, dict):
                            continue
                        code = data.get("code", 0)
                        ev = str(data.get("event") or "")
                        emsg = str(data.get("message") or "")
                        try:
                            code_num = int(code) if code not in (None, "") else 0
                        except (TypeError, ValueError):
                            code_num = -1
                        if ev == "error" or code_num != 0:
                            low = emsg.lower()
                            if code == WEB_AUTH_ERROR_CODE or any(k in low for k in WEB_AUTH_KEYWORDS):
                                raise DoubaoWebAuthError(f"豆包网页账号登录态已失效 ({code}): {emsg}")
                            raise RuntimeError(f"doubao_web tts error ({code}): {emsg}")
                        if ev == "sentence_end":
                            saw_sentence_end = True
                        elif ev in ("finish", "tts_finish", "end"):
                            break
            if got_audio:
                return
            last_err = RuntimeError(f"doubao_web tts empty audio for speaker={spk}")
        except DoubaoWebAuthError:
            raise
        except Exception as e:
            if got_audio:
                raise RuntimeError(f"doubao_web tts interrupted mid-stream: {e}") from e
            last_err = e
    raise last_err


async def tts_doubao_web(text: str, cfg: Dict[str, Any], voice_override: str = "") -> bytes:
    buf = bytearray()
    async for ch in doubao_web_tts_chunks(text, cfg, voice_override=voice_override):
        buf += ch
    if len(buf) < 64:
        raise RuntimeError("doubao_web tts audio too short")
    return bytes(buf)
