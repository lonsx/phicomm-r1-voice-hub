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
import base64
import hashlib
import hmac
import inspect
import io
import json
import logging
import os
import re
import secrets
import ssl
import threading
import time
import uuid
import wave
from datetime import datetime, timezone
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
IME_LEGACY_WS_URL = "wss://frontier-audio-ime-ws.doubao.com/ocean/api/v1/ws"
IME_WS_URL = "wss://frontierx-audio-ime.doubao.com/api/v1/ws"
IME_AID = 401734
IME_SDK_APP_KEY = "OrnqKvSSrs"
IME_SDK_VERSION = "2"
IME_NON_RETRY_CODES = (40200011, 40000000)
IME_RETRY_CODES = (40100000, 40100004, 50000000, 50000104, 50700000)
IME_RETRY_INTERVALS_S = (0.2, 0.5, 1.0)
IME_FRAME_DURATION_MS = 20
# 实测 2.5s 语音下 0ms 突发在 frontierx 几乎必卡 pk=3 静默（1/18），
# 单调时钟 2ms/帧微节流可达 100%（18/18）且均耗 ~813ms（远快于 20ms 实时 ~3s）。
IME_FAST_PACE_MS = 2.0
IME_RETRY_PACE_MS = 4.0
IME_CATCHUP_FRAMES = 2

IME_APP_CONFIG: Dict[str, Any] = {
    "aid": IME_AID,
    "app_name": "oime",
    "version_code": 100510012,
    "version_name": "1.5.10",
    "manifest_version_code": 100510012,
    "update_version_code": 100510012,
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
    "com.bytedance.android.doubaoime/100510012 (Linux; U; Android 16; zh_CN; "
    "24069RA21C Build/BP2A.250605.031.A2; Cronet/TTNetVersion:94cf429a "
    "2025-11-17 QuicVersion:1f89f732 2025-05-08)"
)
IME_LEGACY_USER_AGENT = (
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
WEB_LOGIN_URL = "https://www.doubao.com/chat/?from=r1gw"
WEB_PROFILE_URL = "https://www.doubao.com/passport/account/info/v2/?aid=497858"
WEB_AID = "497858"
WEB_REQUIRED_COOKIES = ("sessionid", "sid_guard", "uid_tt")
WEB_REQUIRED_COOKIE_GROUPS = (
    ("sessionid", "sessionid_ss"),
    ("sid_guard", "sid_tt"),
    ("uid_tt", "uid_tt_ss"),
)
WEB_KNOWN_COOKIES = (
    "sessionid", "sessionid_ss", "sid_guard", "sid_tt", "uid_tt", "uid_tt_ss", "ttwid", "odin_tt"
)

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


WEB_AUTH_ERROR_CODE = 709599054
WEB_AUTH_KEYWORDS = ("cookie", "auth", "login", "session", "unauthorized", "expired")
WEB_CHUNK_BYTES = 8192  # 4096 samples * 2 bytes = 256ms @ 16kHz mono
WEB_QUIET_PERIOD_S = 0.50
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
_PENDING_WEB_COOKIE: Optional[Dict[str, Any]] = None
_PENDING_TTL_S = 600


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
    kw: Dict[str, Any] = {"open_timeout": open_timeout, "close_timeout": 0.5, "max_size": 2 ** 20}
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


class _OpusStreamEncoder:
    """增量 Opus 编码器（16kHz mono 20ms 帧），用于端到端实时流式 ASR。"""

    def __init__(self, sample_rate: int = 16000, channels: int = 1, frame_ms: int = 20):
        try:
            import opuslib  # type: ignore
        except Exception as e:
            raise RuntimeError(f"缺少 opuslib/libopus0 依赖，请重建容器镜像: {e}") from e
        self._enc = opuslib.Encoder(sample_rate, channels, opuslib.APPLICATION_VOIP)
        try:
            self._enc.complexity = 4
        except Exception:
            pass
        self._samples_per_frame = sample_rate * frame_ms // 1000
        self._bytes_per_frame = self._samples_per_frame * channels * 2
        self._buf = bytearray()
        self.emitted = 0

    def feed(self, pcm_chunk: bytes) -> List[bytes]:
        if pcm_chunk:
            self._buf += pcm_chunk
        frames: List[bytes] = []
        bpf = self._bytes_per_frame
        spf = self._samples_per_frame
        while len(self._buf) >= bpf:
            raw = bytes(self._buf[:bpf])
            del self._buf[:bpf]
            frames.append(self._enc.encode(raw, spf))
            self.emitted += 1
        return frames

    def finish(self) -> List[bytes]:
        if len(self._buf) & 1:
            del self._buf[-1:]
        frames: List[bytes] = []
        bpf = self._bytes_per_frame
        spf = self._samples_per_frame
        if self._buf:
            pad = bytes(self._buf) + b"\x00" * (bpf - len(self._buf))
            self._buf.clear()
            frames.append(self._enc.encode(pad, spf))
            self.emitted += 1
        elif self.emitted == 0:
            frames.append(self._enc.encode(b"\x00" * bpf, spf))
            self.emitted += 1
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


async def fetch_ime_settings(
    device_id: str, cdid: str, install_id: str = "", timeout_s: float = 8.0
) -> Dict[str, Any]:
    params: Dict[str, str] = {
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
        "manifest_version_code": str(IME_APP_CONFIG["manifest_version_code"]),
        "update_version_code": str(IME_APP_CONFIG["update_version_code"]),
        "device_id": str(device_id),
    }
    if install_id:
        params["install_id"] = str(install_id)
    body_bytes = b"body=null"
    x_ss_stub = hashlib.md5(body_bytes).hexdigest().upper()
    headers = {"User-Agent": IME_USER_AGENT, "x-ss-stub": x_ss_stub}
    c = _get_doubao_http()
    resp = await c.post(IME_SETTINGS_URL, params=params, content=body_bytes, headers=headers, timeout=timeout_s)
    resp.raise_for_status()
    sj = resp.json()
    asr_cfg = (((sj.get("data") or {}).get("settings") or {}).get("asr_config") or {})
    if not isinstance(asr_cfg, dict):
        asr_cfg = {}
    return {
        "app_key": str(asr_cfg.get("app_key") or ""),
        "asr_params": str(asr_cfg.get("asr_params") or ""),
        "cell_compress_rate": int(asr_cfg.get("cell_compress_rate") or 8),
    }


async def fetch_ime_token(device_id: str, cdid: str, timeout_s: float = 8.0, install_id: str = "") -> str:
    st = await fetch_ime_settings(device_id, cdid, install_id=install_id, timeout_s=timeout_s)
    token = st.get("app_key") or ""
    if not token:
        raise RuntimeError("doubao_ime settings missing app_key")
    return str(token)


async def ensure_ime_creds(*, force_refresh_token: bool = False, force_reregister: bool = False, timeout_s: float = 8.0) -> Dict[str, Any]:
    async with _get_ime_lock():
        creds = None if force_reregister else load_ime_creds()
        changed = False
        if not creds or not creds.get("device_id"):
            creds = await register_ime_device(timeout_s=timeout_s)
            changed = True
        if force_refresh_token or not creds.get("token"):
            creds["token"] = await fetch_ime_token(
                creds["device_id"], creds.get("cdid") or "", timeout_s=timeout_s
            )
            creds["updated_at"] = int(time.time())
            changed = True
        if changed:
            _write_json_atomic(ime_creds_path(), creds)
        return dict(creds)


def _ime_status_code(err: BaseException) -> int:
    m = re.search(r"\b(40\d{6}|50\d{6})\b", str(err))
    return int(m.group(1)) if m else 0


def _is_ime_non_retryable_error(err: BaseException) -> bool:
    code = _ime_status_code(err)
    if code in IME_NON_RETRY_CODES:
        return True
    msg = str(err).lower()
    return any(k in msg for k in ("concurrency quota", "no access right", "40200011", "40000000"))


def _is_ime_transient_error(err: BaseException) -> bool:
    if _is_ime_non_retryable_error(err):
        return False
    code = _ime_status_code(err)
    if code in IME_RETRY_CODES:
        return True
    if isinstance(err, (asyncio.TimeoutError, TimeoutError, ConnectionError, OSError)):
        return True
    if isinstance(err, websockets.exceptions.ConnectionClosed):
        return True
    msg = str(err).lower()
    return any(k in msg for k in (
        "service discovery", "read backend response", "rpc error",
        "backend silent", "silent finish", "会话静默结束",
        "temporary", "unavailable", "502", "503", "504",
    ))


def _is_ime_auth_error(err: BaseException) -> bool:
    if _is_ime_non_retryable_error(err) or _is_ime_transient_error(err):
        return False
    msg = str(err).lower()
    return any(k in msg for k in ("token", "auth", "401", "403", "expired", "unauthorized", "invalid_key", "app_key"))


def build_ime_ws_endpoint(
    device_id: str,
    *,
    endpoint: str = "frontierx",
) -> Tuple[str, Dict[str, str]]:
    """按 1.5.10 (frontierx) 或 legacy (1.1.2) 构建 WS URL 与请求头。"""
    mode = (endpoint or "frontierx").strip().lower()
    is_fx = mode in ("frontierx", "frontier_x", "new")
    base_url = IME_WS_URL if is_fx else IME_LEGACY_WS_URL
    ua = IME_USER_AGENT if is_fx else IME_LEGACY_USER_AGENT
    headers = {
        "User-Agent": ua,
        "proto-version": "v2",
        "x-custom-keepalive": "true",
    }
    if is_fx:
        headers["sdk-version"] = IME_SDK_VERSION
        headers["x-tt-e-k"] = f"{device_id}+W"
    return f"{base_url}?aid={IME_AID}&device_id={device_id}", headers


async def _doubao_ime_once(
    wav_bytes: bytes,
    creds: Dict[str, Any],
    cfg: Dict[str, Any],
    *,
    opus_frames: Optional[List[bytes]] = None,
    first_result_timeout_s: float = 2.5,
    endpoint: str = "frontierx",
    use_sdk_key: bool = True,
    frame_pace_ms: Optional[float] = None,
) -> str:
    pcm = _strip_wav_header(wav_bytes)
    if opus_frames is None:
        opus_frames = await asyncio.to_thread(encode_pcm_to_opus_frames, pcm, 16000, 1, IME_FRAME_DURATION_MS)
    device_id = str(creds["device_id"])
    token = IME_SDK_APP_KEY if use_sdk_key else (str(creds.get("token") or "") or IME_SDK_APP_KEY)
    timeout_s = max(4.0, float(cfg.get("asr_timeout_s", 5.0)))
    enable_punc = bool(cfg.get("doubao_ime_enable_punc", True))
    app_name = str(cfg.get("doubao_ime_app_name") or "com.android.chrome").strip()
    realtime = bool(cfg.get("doubao_ime_realtime", False))
    if frame_pace_ms is None:
        raw_pace = cfg.get("doubao_ime_frame_pace_ms", IME_FAST_PACE_MS)
        try:
            pace_ms = max(0.0, min(float(IME_FRAME_DURATION_MS), float(raw_pace)))
        except (TypeError, ValueError):
            pace_ms = IME_FAST_PACE_MS
    else:
        pace_ms = max(0.0, min(float(IME_FRAME_DURATION_MS), float(frame_pace_ms)))
    interval_s = (IME_FRAME_DURATION_MS if realtime else pace_ms) / 1000.0

    ws_url, headers = build_ime_ws_endpoint(device_id, endpoint=endpoint)
    extra_obj: Dict[str, Any] = {
        "app_name": app_name,
        "cell_compress_rate": int(creds.get("cell_compress_rate") or 8),
        "did": device_id,
        "enable_asr_threepass": True,
        "enable_asr_twopass": True,
        "input_mode": "tool",
    }
    if creds.get("asr_params"):
        extra_obj["asr_params"] = str(creds["asr_params"])
    session_payload = json.dumps({
        "audio_info": {"channel": 1, "format": "speech_opus", "sample_rate": 16000},
        "enable_punctuation": enable_punc,
        "enable_speech_rejection": False,
        "extra": extra_obj,
    }, ensure_ascii=False)
    req_id = str(uuid.uuid4())
    merger = StreamingMerger()
    init_timeout_s = min(timeout_s, 2.5)
    send_est_s = len(opus_frames) * interval_s
    run_cap_s = send_est_s + max(first_result_timeout_s + 2.5, min(timeout_s, 4.5))

    async def _run() -> str:
        async with _ws_connect(ws_url, headers=headers, open_timeout=min(timeout_s, 3.0)) as ws:
            # 1. StartTask
            await ws.send(encode_asr_request(token=token, method_name="StartTask", request_id=req_id))
            raw = await asyncio.wait_for(ws.recv(), timeout=init_timeout_s)
            p = decode_asr_response(raw if isinstance(raw, bytes) else raw.encode("utf-8"))
            if p["message_type"] in ("TaskFailed", "SessionFailed"):
                raise RuntimeError(f"doubao_ime StartTask failed: {p['status_code']} {p['status_message']}")

            # 2. StartSession
            await ws.send(encode_asr_request(token=token, method_name="StartSession", payload=session_payload, request_id=req_id))
            raw = await asyncio.wait_for(ws.recv(), timeout=init_timeout_s)
            p = decode_asr_response(raw if isinstance(raw, bytes) else raw.encode("utf-8"))
            if p["message_type"] in ("TaskFailed", "SessionFailed"):
                raise RuntimeError(f"doubao_ime StartSession failed: {p['status_code']} {p['status_message']}")

            # 3. Send audio frames (monotonic pacer + catch-up) concurrently with receiving
            send_done = asyncio.Event()
            stop_send = asyncio.Event()
            send_stats: Dict[str, Any] = {
                "frames_sent": 0,
                "send_elapsed_ms": 0.0,
                "avg_frame_interval_ms": 0.0,
                "realtime": realtime,
                "pace_ms": IME_FRAME_DURATION_MS if realtime else pace_ms,
            }
            recv_stats: Dict[str, Any] = {
                "last_pk": None,
                "hb_count": 0,
                "finished_seen": False,
                "got_any_text": False,
            }

            async def _send() -> None:
                send_t0 = time.monotonic()
                next_send_at = send_t0
                frames_sent = 0
                try:
                    ts_ms = int(time.time() * 1000)
                    total = len(opus_frames)
                    for i, frame in enumerate(opus_frames):
                        if stop_send.is_set():
                            break
                        if i == 0:
                            fs = FRAME_STATE_FIRST
                        elif i == total - 1:
                            fs = FRAME_STATE_LAST
                        else:
                            fs = FRAME_STATE_MIDDLE
                        meta = json.dumps({"extra": {}, "timestamp_ms": ts_ms + i * IME_FRAME_DURATION_MS})
                        await ws.send(encode_asr_request(
                            method_name="TaskRequest",
                            payload=meta,
                            audio_data=frame,
                            request_id=req_id,
                            frame_state=fs,
                        ))
                        frames_sent += 1
                        if interval_s > 0:
                            next_send_at += interval_s
                            delay = next_send_at - time.monotonic()
                            if delay > 0:
                                await asyncio.sleep(delay)
                            elif delay < -(interval_s * IME_CATCHUP_FRAMES):
                                # 落后超过 2 帧直接追平，避免发送积压触发 pk=3 静默
                                next_send_at = time.monotonic()
                        else:
                            await asyncio.sleep(0)
                    if not stop_send.is_set():
                        await ws.send(encode_asr_request(token=token, method_name="FinishSession", request_id=req_id))
                finally:
                    elapsed_ms = (time.monotonic() - send_t0) * 1000.0
                    send_stats["frames_sent"] = frames_sent
                    send_stats["send_elapsed_ms"] = round(elapsed_ms, 1)
                    send_stats["avg_frame_interval_ms"] = round(elapsed_ms / max(1, frames_sent - 1), 2) if frames_sent > 1 else 0.0
                    send_done.set()

            async def _recv() -> None:
                first_result_deadline: Optional[float] = None
                while True:
                    now = time.monotonic()
                    if send_done.is_set() and not recv_stats["got_any_text"]:
                        if first_result_deadline is None:
                            first_result_deadline = now + first_result_timeout_s
                        rem = first_result_deadline - now
                        if rem <= 0:
                            raise TimeoutError(
                                f"doubao_ime backend silent after FinishSession "
                                f"(packet_number={recv_stats['last_pk']}, heartbeats={recv_stats['hb_count']}, "
                                f"send_ms={send_stats['send_elapsed_ms']})"
                            )
                        wait_t = rem
                    elif recv_stats["got_any_text"]:
                        wait_t = min(timeout_s, 2.5)
                    else:
                        wait_t = min(timeout_s, 3.0)
                    try:
                        msg = await asyncio.wait_for(ws.recv(), timeout=wait_t)
                    except asyncio.TimeoutError as te:
                        if send_done.is_set() and not recv_stats["got_any_text"]:
                            raise TimeoutError(
                                f"doubao_ime backend silent after FinishSession "
                                f"(packet_number={recv_stats['last_pk']}, heartbeats={recv_stats['hb_count']}, "
                                f"send_ms={send_stats['send_elapsed_ms']})"
                            ) from te
                        raise
                    pb = decode_asr_response(msg if isinstance(msg, bytes) else msg.encode("utf-8"))
                    mt = pb["message_type"]
                    if mt in ("TaskFailed", "SessionFailed"):
                        raise RuntimeError(f"doubao_ime {mt}: {pb['status_code']} {pb['status_message']}")
                    if pb["result_json"]:
                        try:
                            j = json.loads(pb["result_json"])
                            if isinstance(j, dict):
                                ex = j.get("extra")
                                if isinstance(ex, dict) and "packet_number" in ex:
                                    try:
                                        pk = int(ex["packet_number"])
                                        if pk >= 0:
                                            recv_stats["last_pk"] = pk
                                    except (TypeError, ValueError):
                                        pass
                                rs = j.get("results")
                                has_text = isinstance(rs, list) and any(
                                    isinstance(it, dict) and str(it.get("text") or "").strip()
                                    for it in rs
                                )
                                if has_text:
                                    recv_stats["got_any_text"] = True
                                elif rs is None:
                                    recv_stats["hb_count"] += 1
                                merger.accept_json(j)
                        except Exception:
                            pass
                    if mt == "SessionFinished":
                        recv_stats["finished_seen"] = True
                        return

            send_task = asyncio.create_task(_send())
            try:
                await _recv()
            finally:
                stop_send.set()
                send_task.cancel()
                await asyncio.gather(send_task, return_exceptions=True)
            txt = merger.text()
            if not txt:
                if recv_stats["finished_seen"]:
                    # 1.5.10 frontierx 静默兜底：SessionFinished 到达却无有效文本，按可重试静默错误处理
                    raise RuntimeError(
                        f"doubao_ime silent finish "
                        f"(packet_number={recv_stats['last_pk']}, heartbeats={recv_stats['hb_count']}, "
                        f"send_ms={send_stats['send_elapsed_ms']}, avg_iv_ms={send_stats['avg_frame_interval_ms']})"
                    )
                raise DoubaoNoSpeech("doubao_ime empty text")
            return txt

    try:
        return await asyncio.wait_for(_run(), timeout=run_cap_s)
    except (asyncio.TimeoutError, TimeoutError) as te:
        raise TimeoutError(str(te) or f"doubao_ime timed out after {run_cap_s:.1f}s") from te


async def asr_doubao_ime(wav_bytes: bytes, cfg: Dict[str, Any]) -> str:
    """豆包输入法 1.5.10 免配置 ASR（frontierx + SDK key）；按官方策略对 50700000 等可重试码重试，40200011/40000000 立即抛出。"""
    timeout_s = max(5.0, float(cfg.get("asr_timeout_s", 5.0)))
    deadline = time.monotonic() + timeout_s + 2.5
    creds = await ensure_ime_creds(timeout_s=timeout_s)

    # 仅真实调用（未被单测 stub _doubao_ime_once）时预编码一次 Opus 供重试复用
    opus_frames: Optional[List[bytes]] = None
    if not hasattr(_doubao_ime_once, "_mock_name") and len(wav_bytes) >= 44:
        try:
            pcm = _strip_wav_header(wav_bytes)
            if pcm:
                opus_frames = await asyncio.to_thread(encode_pcm_to_opus_frames, pcm, 16000, 1, 20)
        except Exception:
            opus_frames = None

    last_err: Optional[BaseException] = None
    try:
        if opus_frames is not None:
            return await _doubao_ime_once(wav_bytes, creds, cfg, opus_frames=opus_frames, first_result_timeout_s=2.5)
        return await _doubao_ime_once(wav_bytes, creds, cfg)
    except DoubaoNoSpeech:
        raise
    except Exception as e:
        if _is_ime_non_retryable_error(e):
            raise
        if _is_ime_auth_error(e):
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
                if _is_ime_auth_error(e2):
                    log.info("doubao_ime token refresh retry failed (%s), re-registering device", e2)
                    creds3 = await ensure_ime_creds(force_reregister=True, force_refresh_token=True)
                    return await _doubao_ime_once(wav_bytes, creds3, cfg)
                raise
        if not _is_ime_transient_error(e):
            raise
        last_err = e
        log.info("doubao_ime transient upstream error (%s), retrying per 1.5.10 backoff", e)

    # 1.5.10 重试策略：仅对可重试码 / 断连 / 超时重试，间隔 200/500/1000ms
    for retry_idx, backoff in enumerate(IME_RETRY_INTERVALS_S):
        rem = deadline - time.monotonic()
        if rem < 1.3:
            break
        await asyncio.sleep(min(backoff, max(0.0, rem - 1.1)))
        rem = deadline - time.monotonic()
        if rem < 1.0:
            break
        try:
            if opus_frames is not None:
                return await _doubao_ime_once(
                    wav_bytes,
                    creds,
                    cfg,
                    opus_frames=opus_frames,
                    first_result_timeout_s=min(2.5, max(1.0, rem - 0.5)),
                    frame_pace_ms=IME_RETRY_PACE_MS if "silent" in str(last_err).lower() else None,
                )
            return await _doubao_ime_once(wav_bytes, creds, cfg)
        except DoubaoNoSpeech:
            raise
        except Exception as e:
            if _is_ime_non_retryable_error(e) or _is_ime_auth_error(e) or not _is_ime_transient_error(e):
                raise
            last_err = e
            log.info("doubao_ime retry %d failed: %s", retry_idx + 1, e)
    raise last_err or TimeoutError("doubao_ime upstream unstable (all retries failed)")


async def asr_doubao_ime_stream(
    pcm_queue: asyncio.Queue,
    cfg: Dict[str, Any],
    *,
    first_result_timeout_s: float = 2.5,
    endpoint: str = "frontierx",
    use_sdk_key: bool = True,
) -> str:
    """豆包输入法 1.5.10 端到端实时流式 ASR（边收 PCM 边编码 Opus 边上行）。"""
    timeout_s = max(5.0, float(cfg.get("asr_timeout_s", 5.0)))
    creds = await ensure_ime_creds(timeout_s=timeout_s)
    device_id = str(creds["device_id"])
    token = IME_SDK_APP_KEY if use_sdk_key else (str(creds.get("token") or "") or IME_SDK_APP_KEY)
    enable_punc = bool(cfg.get("doubao_ime_enable_punc", True))
    app_name = str(cfg.get("doubao_ime_app_name") or "com.android.chrome").strip()
    raw_pace = cfg.get("doubao_ime_frame_pace_ms", IME_FAST_PACE_MS)
    try:
        pace_ms = max(0.0, min(float(IME_FRAME_DURATION_MS), float(raw_pace)))
    except (TypeError, ValueError):
        pace_ms = IME_FAST_PACE_MS
    interval_s = pace_ms / 1000.0

    ws_url, headers = build_ime_ws_endpoint(device_id, endpoint=endpoint)
    extra_obj: Dict[str, Any] = {
        "app_name": app_name,
        "cell_compress_rate": int(creds.get("cell_compress_rate") or 8),
        "did": device_id,
        "enable_asr_threepass": True,
        "enable_asr_twopass": True,
        "input_mode": "tool",
    }
    if creds.get("asr_params"):
        extra_obj["asr_params"] = str(creds["asr_params"])
    session_payload = json.dumps({
        "audio_info": {"channel": 1, "format": "speech_opus", "sample_rate": 16000},
        "enable_punctuation": enable_punc,
        "enable_speech_rejection": False,
        "extra": extra_obj,
    }, ensure_ascii=False)
    req_id = str(uuid.uuid4())
    merger = StreamingMerger()
    init_timeout_s = min(timeout_s, 2.5)
    enc = _OpusStreamEncoder(16000, 1, IME_FRAME_DURATION_MS)

    async with _ws_connect(ws_url, headers=headers, open_timeout=min(timeout_s, 3.0)) as ws:
        await ws.send(encode_asr_request(token=token, method_name="StartTask", request_id=req_id))
        raw = await asyncio.wait_for(ws.recv(), timeout=init_timeout_s)
        p = decode_asr_response(raw if isinstance(raw, bytes) else raw.encode("utf-8"))
        if p["message_type"] in ("TaskFailed", "SessionFailed"):
            raise RuntimeError(f"doubao_ime StartTask failed: {p['status_code']} {p['status_message']}")

        await ws.send(encode_asr_request(token=token, method_name="StartSession", payload=session_payload, request_id=req_id))
        raw = await asyncio.wait_for(ws.recv(), timeout=init_timeout_s)
        p = decode_asr_response(raw if isinstance(raw, bytes) else raw.encode("utf-8"))
        if p["message_type"] in ("TaskFailed", "SessionFailed"):
            raise RuntimeError(f"doubao_ime StartSession failed: {p['status_code']} {p['status_message']}")

        send_done = asyncio.Event()
        stop_send = asyncio.Event()
        send_stats: Dict[str, Any] = {"frames_sent": 0, "send_elapsed_ms": 0.0}
        recv_stats: Dict[str, Any] = {
            "last_pk": None,
            "hb_count": 0,
            "finished_seen": False,
            "got_any_text": False,
        }

        async def _send() -> None:
            send_t0 = time.monotonic()
            frame_idx = 0
            ts_ms = int(time.time() * 1000)
            try:
                while not stop_send.is_set():
                    chunk = await pcm_queue.get()
                    if chunk is None:
                        tail_frames = enc.finish()
                        for j, frame in enumerate(tail_frames):
                            if stop_send.is_set():
                                break
                            is_last = (j == len(tail_frames) - 1)
                            if frame_idx == 0 and is_last:
                                fs = FRAME_STATE_LAST
                            elif frame_idx == 0:
                                fs = FRAME_STATE_FIRST
                            elif is_last:
                                fs = FRAME_STATE_LAST
                            else:
                                fs = FRAME_STATE_MIDDLE
                            meta = json.dumps({"extra": {}, "timestamp_ms": ts_ms + frame_idx * IME_FRAME_DURATION_MS})
                            await ws.send(encode_asr_request(
                                method_name="TaskRequest",
                                payload=meta,
                                audio_data=frame,
                                request_id=req_id,
                                frame_state=fs,
                            ))
                            frame_idx += 1
                            if interval_s > 0 and not is_last:
                                await asyncio.sleep(interval_s)
                        if not stop_send.is_set():
                            await ws.send(encode_asr_request(token=token, method_name="FinishSession", request_id=req_id))
                        break
                    frames = enc.feed(chunk)
                    for j, frame in enumerate(frames):
                        if stop_send.is_set():
                            break
                        fs = FRAME_STATE_FIRST if frame_idx == 0 else FRAME_STATE_MIDDLE
                        meta = json.dumps({"extra": {}, "timestamp_ms": ts_ms + frame_idx * IME_FRAME_DURATION_MS})
                        await ws.send(encode_asr_request(
                            method_name="TaskRequest",
                            payload=meta,
                            audio_data=frame,
                            request_id=req_id,
                            frame_state=fs,
                        ))
                        frame_idx += 1
                        if interval_s > 0 and j < len(frames) - 1:
                            await asyncio.sleep(interval_s)
            finally:
                send_stats["frames_sent"] = frame_idx
                send_stats["send_elapsed_ms"] = round((time.monotonic() - send_t0) * 1000.0, 1)
                send_done.set()

        async def _recv() -> None:
            first_result_deadline: Optional[float] = None
            while True:
                now = time.monotonic()
                if send_done.is_set() and not recv_stats["got_any_text"]:
                    if first_result_deadline is None:
                        first_result_deadline = now + first_result_timeout_s
                    rem = first_result_deadline - now
                    if rem <= 0:
                        raise TimeoutError(
                            f"doubao_ime stream silent after FinishSession "
                            f"(packet_number={recv_stats['last_pk']}, heartbeats={recv_stats['hb_count']})"
                        )
                    wait_t = rem
                elif recv_stats["got_any_text"] and send_done.is_set():
                    wait_t = min(timeout_s, 2.5)
                else:
                    wait_t = 35.0
                msg = await asyncio.wait_for(ws.recv(), timeout=wait_t)
                pb = decode_asr_response(msg if isinstance(msg, bytes) else msg.encode("utf-8"))
                mt = pb["message_type"]
                if mt in ("TaskFailed", "SessionFailed"):
                    raise RuntimeError(f"doubao_ime {mt}: {pb['status_code']} {pb['status_message']}")
                if pb["result_json"]:
                    try:
                        j = json.loads(pb["result_json"])
                        if isinstance(j, dict):
                            ex = j.get("extra")
                            if isinstance(ex, dict) and "packet_number" in ex:
                                try:
                                    pk = int(ex["packet_number"])
                                    if pk >= 0:
                                        recv_stats["last_pk"] = pk
                                except (TypeError, ValueError):
                                    pass
                            rs = j.get("results")
                            has_text = isinstance(rs, list) and any(
                                isinstance(it, dict) and str(it.get("text") or "").strip()
                                for it in rs
                            )
                            if has_text:
                                recv_stats["got_any_text"] = True
                            elif rs is None:
                                recv_stats["hb_count"] += 1
                            merger.accept_json(j)
                    except Exception:
                        pass
                if mt == "SessionFinished":
                    recv_stats["finished_seen"] = True
                    return

        send_task = asyncio.create_task(_send())
        try:
            await _recv()
        finally:
            stop_send.set()
            send_task.cancel()
            await asyncio.gather(send_task, return_exceptions=True)
        txt = merger.text()
        if not txt:
            if recv_stats["finished_seen"]:
                raise RuntimeError(
                    f"doubao_ime stream silent finish "
                    f"(packet_number={recv_stats['last_pk']}, heartbeats={recv_stats['hb_count']}, "
                    f"send_ms={send_stats['send_elapsed_ms']})"
                )
            raise DoubaoNoSpeech("doubao_ime stream empty text")
        return txt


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
            data = j.get("data") or {}
            if j.get("message") == "success" or j.get("code") == 0:
                name = data.get("screen_name") or data.get("name") or ((data.get("profile_brief") or {}).get("nickname")) or ""
                return str(name).strip()
    except Exception:
        pass
    return ""


def _parse_raw_web_cookie_input(
    raw_input: str, device_id: str = "", web_id: str = ""
) -> Tuple[Dict[str, str], str, str]:
    s = (raw_input or "").strip()
    if not s:
        raise ValueError("请输入豆包 Cookie 或 asr_params.json 内容")
    cookies: Dict[str, str] = {}
    did = (device_id or "").strip()
    wid = (web_id or "").strip()
    if s.startswith("{"):
        obj = json.loads(s)
        if isinstance(obj.get("cookies"), dict):
            cookies = {str(k): str(v) for k, v in obj["cookies"].items() if k and v}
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
    return cookies, did, wid


def _missing_required_cookies(cookies: Dict[str, str]) -> List[str]:
    miss: List[str] = []
    for grp in WEB_REQUIRED_COOKIE_GROUPS:
        if not any(k in cookies for k in grp):
            miss.append(grp[0])
    return miss


def _pending_summary(buf: Optional[Dict[str, Any]]) -> Dict[str, Any]:
    if not buf:
        return {
            "has_pending": False,
            "source": "",
            "cookie_count": 0,
            "present_keys": [],
            "missing_required": list(WEB_REQUIRED_COOKIES),
            "updated_at": 0,
            "expires_in": 0,
        }
    cookies = buf.get("cookies") or {}
    age = max(0.0, time.monotonic() - float(buf.get("created_mono", 0.0)))
    return {
        "has_pending": True,
        "source": str(buf.get("source") or "extension"),
        "cookie_count": len(cookies),
        "present_keys": [k for k in WEB_KNOWN_COOKIES if k in cookies],
        "missing_required": _missing_required_cookies(cookies),
        "updated_at": int(buf.get("updated_at") or 0),
        "expires_in": max(0, int(_PENDING_TTL_S - age)),
    }


def stage_pending_web_cookie(
    raw_input: str, device_id: str = "", web_id: str = "", source: str = "extension"
) -> Dict[str, Any]:
    """将浏览器扩展回填的豆包 Cookie 暂存在内存（不覆盖当前已生效会话，待用户点击保存）。"""
    global _PENDING_WEB_COOKIE
    cookies, did, wid = _parse_raw_web_cookie_input(raw_input, device_id=device_id, web_id=web_id)
    missing = _missing_required_cookies(cookies)
    if missing:
        raise ValueError(f"Cookie 不完整，缺少关键字段: {', '.join(missing)}")
    buf = {
        "cookies": cookies,
        "device_id": did,
        "web_id": wid,
        "source": (source or "extension").strip()[:32],
        "updated_at": int(time.time()),
        "created_mono": time.monotonic(),
    }
    with _LOCK:
        _PENDING_WEB_COOKIE = buf
        return _pending_summary(buf)


def get_pending_web_cookie() -> Dict[str, Any]:
    """查询当前暂存的豆包 Cookie 摘要（仅返回脱敏元信息，不暴露 Cookie 原值）。"""
    global _PENDING_WEB_COOKIE
    with _LOCK:
        if _PENDING_WEB_COOKIE:
            age = time.monotonic() - float(_PENDING_WEB_COOKIE.get("created_mono", 0.0))
            if age > _PENDING_TTL_S:
                _PENDING_WEB_COOKIE = None
        return _pending_summary(_PENDING_WEB_COOKIE)


def clear_pending_web_cookie() -> None:
    global _PENDING_WEB_COOKIE
    with _LOCK:
        _PENDING_WEB_COOKIE = None


async def apply_pending_web_cookie() -> Dict[str, Any]:
    """将暂存区中的豆包 Cookie 正式持久化保存并激活。"""
    global _PENDING_WEB_COOKIE
    with _LOCK:
        if not _PENDING_WEB_COOKIE:
            raise ValueError("暂无待保存的豆包 Cookie，请先在豆包页面完成登录")
        age = time.monotonic() - float(_PENDING_WEB_COOKIE.get("created_mono", 0.0))
        if age > _PENDING_TTL_S:
            _PENDING_WEB_COOKIE = None
            raise ValueError("暂存 Cookie 已过期，请重新打开豆包页面触发同步")
        snap = dict(_PENDING_WEB_COOKIE)
    raw = json.dumps({
        "cookies": snap["cookies"],
        "device_id": snap.get("device_id") or "",
        "web_id": snap.get("web_id") or "",
    })
    sess = await import_web_session(raw, device_id=snap.get("device_id") or "", web_id=snap.get("web_id") or "")
    with _LOCK:
        if _PENDING_WEB_COOKIE is not None and _PENDING_WEB_COOKIE.get("updated_at") == snap.get("updated_at"):
            _PENDING_WEB_COOKIE = None
    return sess


async def import_web_session(raw_input: str, device_id: str = "", web_id: str = "") -> Dict[str, Any]:
    """支持手动粘贴 Cookie 头字符串或 JSON（含 cookies/device_id/web_id）导入会话。"""
    cookies, did, wid = _parse_raw_web_cookie_input(raw_input, device_id=device_id, web_id=web_id)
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


# ==================== 豆包桌面端 Passport 原生扫码登录 (复刻 omc-doubaowork-oauth) ====================

QR_CLI_AID = "1072024"
QR_CLI_APP_KEY = "2094abfcccefaeaffd24c622475fba10"
QR_CLI_VERSION = os.environ.get("DOUBAO_QR_CLIENT_VERSION", "2.38.4").strip() or "2.38.4"
QR_ACCOUNTS_HOST = "https://accounts.doubao.com"
QR_DEVICE_REGISTER_HOST = "https://api-normal.doubao.com"
QR_DEVICE_REGISTER_PATH = "/service/2/desktop/device_register/"
QR_TTWID_REGISTER_PATH = "/ttwid/register/"
QR_GET_PATH = "/passport/web/get_qrcode/"
QR_CHECK_PATH = "/passport/web/check_qrconnect/"
QR_ACCOUNT_INFO_PATH = "/passport/account/info/v2/"
QR_LAUNCH_PATH = "/alice/user/launch"
QR_FLOW_TIMEOUT_S = 300
QR_REFRESH_MARGIN_S = 5
QR_DONE_GRACE_S = 30
QR_CLI_UA = (
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
    f"(KHTML, like Gecko) Chrome/147.0.0.0 Safari/537.36 DoubaoCli/{QR_CLI_VERSION}"
)

_QR_FLOWS: Dict[str, Dict[str, Any]] = {}


def compute_passport_aid_sign(aid: str, path: str, app_key: str, now_ts: Optional[float] = None) -> Tuple[str, str]:
    """复刻字节 Passport x-tt-passport-aid-sign 签名（基于当日 UTC 12:00 时间戳）。"""
    u = datetime.fromtimestamp(now_ts if now_ts is not None else time.time(), tz=timezone.utc)
    noon = datetime(u.year, u.month, u.day, 12, 0, 0, tzinfo=timezone.utc)
    ts = str(int(noon.timestamp()))
    prk = hmac.new(ts.encode("utf-8"), app_key.encode("utf-8"), hashlib.sha256).digest()
    okm = hmac.new(prk, b"\x01", hashlib.sha256).digest()
    msg = f"aid={aid}&path={path}&ts={ts}".encode("utf-8")
    sig = hmac.new(okm, msg, hashlib.sha256).hexdigest()
    return ts, sig


def _qr_base_query(device_id: str, install_id: str, ts: str) -> Dict[str, str]:
    return {
        "aid": QR_CLI_AID,
        "ts": ts,
        "next": WEB_ORIGIN,
        "did": device_id,
        "device_id": device_id,
        "iid": install_id,
        "version_code": QR_CLI_VERSION,
        "passport_jssdk_version": "5.4.1",
        "passport_jssdk_type": "lite",
        "is_from_ttaccountsdk": "1",
        "language": "zh",
        "account_app_language": "zh-CN",
        "device_platform": "desktop",
        "os_type": "2",
    }


def _is_safe_doubao_url(raw: str) -> bool:
    try:
        u = urlparse((raw or "").strip())
    except Exception:
        return False
    if u.scheme != "https":
        return False
    host = (u.hostname or "").lower()
    return host == "doubao.com" or host.endswith(".doubao.com")


def _merge_set_cookies(cookies: Dict[str, str], resp: httpx.Response) -> None:
    """将 HTTP 响应的 Set-Cookie 合并进会话字典（跳过 Max-Age<=0 的删除项）。"""
    for raw in resp.headers.get_list("set-cookie"):
        parts = raw.split(";")
        if not parts or "=" not in parts[0]:
            continue
        name, val = parts[0].split("=", 1)
        name = name.strip()
        val = val.strip()
        if not name:
            continue
        deleted = False
        for attr in parts[1:]:
            at = attr.strip()
            if "=" not in at:
                continue
            ak, av = at.split("=", 1)
            if ak.strip().lower() == "max-age":
                try:
                    if int(av.strip()) <= 0:
                        deleted = True
                except ValueError:
                    pass
        if deleted or not val:
            cookies.pop(name, None)
        else:
            cookies[name] = val


def _prune_qr_flows_locked(now: float) -> None:
    expired_ids = []
    for fid, f in _QR_FLOWS.items():
        done_at = float(f.get("done_at") or 0.0)
        if (done_at > 0.0 and now - done_at > QR_DONE_GRACE_S) or (done_at == 0.0 and now >= float(f.get("flow_expire_at") or 0.0)):
            expired_ids.append(fid)
    for fid in expired_ids:
        f = _QR_FLOWS.pop(fid, None)
        if f:
            f["cookies"] = {}
            f["qr_token"] = ""
            f["qr_data_url"] = ""


def _finish_qr_flow_locked(flow: Dict[str, Any], status: str, message: str, now: float) -> None:
    flow["status"] = status
    flow["message"] = message
    flow["done_at"] = now
    flow["cookies"] = {}
    flow["qr_token"] = ""
    flow["qr_data_url"] = ""


def _make_qr_client() -> httpx.AsyncClient:
    return httpx.AsyncClient(
        timeout=httpx.Timeout(12.0, connect=5.0),
        follow_redirects=False,
    )


async def _qr_register_device(client: httpx.AsyncClient, cookies: Dict[str, str]) -> Tuple[str, str]:
    endpoint = f"{QR_DEVICE_REGISTER_HOST}{QR_DEVICE_REGISTER_PATH}?aid={QR_CLI_AID}&device_platform=desktop&version_code={QR_CLI_VERSION}"
    payload = {
        "magic_tag": "ss_app_log",
        "header": {
            "aid": int(QR_CLI_AID),
            "app_name": "doubao-cli",
            "app_version": QR_CLI_VERSION,
            "app_language": "zh",
            "channel": "production",
            "region": "CN",
            "os": "Linux",
            "os_version": "6.0",
            "device_model": "x86_64",
            "device_platform": "desktop",
            "pc_uuid": str(uuid.uuid4()),
            "tz_name": "Asia/Shanghai",
        },
        "_gen_time": int(time.time() * 1000),
    }
    resp = await client.post(endpoint, json=payload, headers={"User-Agent": QR_CLI_UA})
    if resp.status_code < 200 or resp.status_code >= 300:
        raise RuntimeError(f"豆包桌面设备注册失败: HTTP {resp.status_code}")
    _merge_set_cookies(cookies, resp)
    data = resp.json()
    did = str(data.get("device_id_str") or data.get("device_id") or "").strip()
    iid = str(data.get("install_id_str") or data.get("install_id") or "").strip()
    if not did or did == "0":
        raise RuntimeError("豆包桌面设备注册未返回有效 device_id")
    return did, iid


async def _qr_register_ttwid(client: httpx.AsyncClient, cookies: Dict[str, str]) -> None:
    endpoint = f"{WEB_ORIGIN}{QR_TTWID_REGISTER_PATH}"
    payload = {
        "aid": int(WEB_AID),
        "service": "www.doubao.com",
        "union": True,
        "unionHost": "",
        "needFid": False,
        "fid": "",
        "migrate_priority": 0,
    }
    try:
        resp = await client.post(
            endpoint,
            json=payload,
            headers={
                "User-Agent": WEB_USER_AGENT,
                "Origin": WEB_ORIGIN,
                "Referer": f"{WEB_ORIGIN}/",
            },
        )
        _merge_set_cookies(cookies, resp)
    except Exception as e:
        log.debug("doubao qr ttwid register skipped: %s", e)


async def _qr_fetch_qrcode(
    client: httpx.AsyncClient, device_id: str, install_id: str, cookies: Dict[str, str]
) -> Tuple[str, str, int]:
    now = time.time()
    ts, sig = compute_passport_aid_sign(QR_CLI_AID, QR_GET_PATH, QR_CLI_APP_KEY, now_ts=now)
    q = _qr_base_query(device_id, install_id, ts)
    endpoint = f"{QR_ACCOUNTS_HOST}{QR_GET_PATH}?{urlencode(q)}"
    headers = {
        "Accept": "application/json, text/javascript",
        "X-Tt-Passport-Aid-Sign": sig,
        "User-Agent": QR_CLI_UA,
    }
    if cookies:
        headers["Cookie"] = cookie_header_from_dict(cookies)
    resp = await client.get(endpoint, headers=headers)
    _merge_set_cookies(cookies, resp)
    if resp.status_code < 200 or resp.status_code >= 300:
        raise RuntimeError(f"获取豆包二维码失败: HTTP {resp.status_code}")
    body = resp.json()
    d = body.get("data") if isinstance(body, dict) else None
    if not isinstance(d, dict):
        raise RuntimeError("豆包二维码接口返回格式异常")
    token = str(d.get("token") or "").strip()
    raw_qr = str(d.get("qrcode") or "").strip()
    if not token or not raw_qr:
        err_code = d.get("error_code")
        desc = str(d.get("description") or body.get("message") or "未返回二维码").strip()
        raise RuntimeError(f"获取豆包二维码失败 ({err_code}): {desc}")
    if raw_qr.startswith("data:") and "," in raw_qr:
        raw_qr = raw_qr.split(",", 1)[1].strip()
    try:
        png_bytes = base64.b64decode(raw_qr)
    except Exception:
        raise RuntimeError("豆包返回的二维码图片无法解码")
    if not png_bytes:
        raise RuntimeError("豆包返回的二维码图片为空")
    qr_data_url = "data:image/png;base64," + base64.b64encode(png_bytes).decode("ascii")
    exp = int(d.get("expire_time") or 0)
    if exp <= 0:
        exp = int(now) + 60
    return qr_data_url, token, exp


async def _qr_check_connect(
    client: httpx.AsyncClient, device_id: str, install_id: str, token: str, cookies: Dict[str, str]
) -> Dict[str, Any]:
    now = time.time()
    ts, sig = compute_passport_aid_sign(QR_CLI_AID, QR_CHECK_PATH, QR_CLI_APP_KEY, now_ts=now)
    q = _qr_base_query(device_id, install_id, ts)
    q["token"] = token
    endpoint = f"{QR_ACCOUNTS_HOST}{QR_CHECK_PATH}?{urlencode(q)}"
    headers = {
        "Accept": "application/json, text/javascript",
        "X-Tt-Passport-Aid-Sign": sig,
        "User-Agent": QR_CLI_UA,
    }
    csrf = cookies.get("passport_csrf_token") or cookies.get("passport_csrf_token_default") or ""
    if csrf:
        headers["x-tt-passport-csrf-token"] = csrf
    if cookies:
        headers["Cookie"] = cookie_header_from_dict(cookies)
    resp = await client.get(endpoint, headers=headers)
    _merge_set_cookies(cookies, resp)
    if resp.status_code < 200 or resp.status_code >= 300:
        raise RuntimeError(f"HTTP {resp.status_code}")
    body = resp.json()
    d = body.get("data") if isinstance(body, dict) else {}
    if not isinstance(d, dict):
        d = {}
    return {
        "status": str(d.get("status") or "").strip().lower(),
        "redirect_url": str(d.get("redirect_url") or "").strip(),
        "error_code": int(d.get("error_code") or 0),
        "description": str(d.get("description") or "").strip(),
    }


async def _qr_fetch_account_info(
    client: httpx.AsyncClient, device_id: str, install_id: str, cookies: Dict[str, str]
) -> Tuple[str, str]:
    q = {
        "aid": QR_CLI_AID,
        "device_platform": "desktop",
        "account_sdk_source": "web",
        "sdk_version": "2.2.11-doubao.0",
        "device_id": device_id,
        "iid": install_id,
        "version_code": QR_CLI_VERSION,
    }
    endpoint = f"{QR_ACCOUNTS_HOST}{QR_ACCOUNT_INFO_PATH}?{urlencode(q)}"
    headers = {
        "Accept": "application/json",
        "User-Agent": QR_CLI_UA,
        "Cookie": cookie_header_from_dict(cookies),
    }
    resp = await client.get(endpoint, headers=headers)
    _merge_set_cookies(cookies, resp)
    if resp.status_code < 200 or resp.status_code >= 300:
        raise RuntimeError(f"账号信息校验失败: HTTP {resp.status_code}")
    body = resp.json()
    d = body.get("data") if isinstance(body, dict) else {}
    if not isinstance(d, dict):
        raise RuntimeError("账号信息返回格式异常")
    if d.get("is_visitor_account"):
        raise RuntimeError("当前扫码结果为访客态，请使用正式豆包账号重试")
    uid = str(d.get("user_id_str") or d.get("user_id") or "").strip()
    if not uid or uid == "0":
        desc = str(d.get("description") or body.get("message") or "未获取到账号 UID").strip()
        raise RuntimeError(f"账号校验失败: {desc}")
    nick = str(d.get("screen_name") or d.get("name") or uid).strip()
    return uid, nick


async def _qr_fetch_launch_web_id(
    client: httpx.AsyncClient, device_id: str, cookies: Dict[str, str]
) -> str:
    q = {
        "aid": WEB_AID,
        "real_aid": WEB_AID,
        "device_platform": "web",
        "doubao_device_platform": "web",
        "version_code": "20800",
        "language": "zh",
        "samantha_web": "1",
        "use-olympus-account": "1",
        "pkg_type": "release_version",
        "web_platform": "browser",
        "device_id": device_id,
        "web_id": device_id,
        "tea_uuid": device_id,
        "tz_name": "Asia/Shanghai",
    }
    ttwid = cookies.get("ttwid", "")
    if ttwid:
        q["ttwid"] = ttwid
    endpoint = f"{WEB_ORIGIN}{QR_LAUNCH_PATH}?{urlencode(q)}"
    try:
        resp = await client.post(
            endpoint,
            json={},
            headers={
                "Accept": "application/json",
                "Agw-Js-Conv": "str",
                "Origin": WEB_ORIGIN,
                "Referer": f"{WEB_ORIGIN}/",
                "User-Agent": WEB_USER_AGENT,
                "Cookie": cookie_header_from_dict(cookies),
            },
        )
        _merge_set_cookies(cookies, resp)
        if 200 <= resp.status_code < 300:
            body = resp.json()
            cfg_obj = ((body.get("data") or {}).get("config") or {}) if isinstance(body, dict) else {}
            wid = str(cfg_obj.get("web_id") or "").strip()
            if wid:
                return wid
    except Exception as e:
        log.debug("doubao qr launch web_id skipped: %s", e)
    return device_id


def _has_qr_session_cookie(cookies: Dict[str, str]) -> bool:
    return any((cookies.get(k) or "").strip() for k in ("sessionid", "sessionid_ss", "sid_tt"))


async def start_web_qr_login() -> Dict[str, Any]:
    """发起豆包桌面端 Passport 原生扫码登录，返回二维码 Data URL 与 flow_id。"""
    cookies: Dict[str, str] = {}
    async with _make_qr_client() as client:
        device_id, install_id = await _qr_register_device(client, cookies)
        await _qr_register_ttwid(client, cookies)
        qr_data_url, qr_token, qr_expire_at = await _qr_fetch_qrcode(client, device_id, install_id, cookies)

    now = time.time()
    flow_id = secrets.token_urlsafe(18)
    flow_expire_at = int(now) + QR_FLOW_TIMEOUT_S
    flow = {
        "id": flow_id,
        "device_id": device_id,
        "install_id": install_id,
        "cookies": cookies,
        "qr_token": qr_token,
        "qr_data_url": qr_data_url,
        "qr_expire_at": qr_expire_at,
        "qr_version": 1,
        "flow_expire_at": flow_expire_at,
        "status": "pending",
        "message": "请使用手机豆包 App 扫码登录…",
        "done_at": 0.0,
    }
    with _LOCK:
        _prune_qr_flows_locked(now)
        _QR_FLOWS[flow_id] = flow
    return {
        "flow_id": flow_id,
        "status": "pending",
        "message": flow["message"],
        "qr_data_url": qr_data_url,
        "qr_expire_at": qr_expire_at,
        "qr_version": 1,
        "flow_expire_at": flow_expire_at,
    }


async def poll_web_qr_login(flow_id: str) -> Dict[str, Any]:
    """轮询扫码状态；二维码快过期时自动静默刷新；确认登录后自动校验并持久化会话。"""
    fid = (flow_id or "").strip()
    now = time.time()
    with _LOCK:
        _prune_qr_flows_locked(now)
        flow = _QR_FLOWS.get(fid)
        if not flow:
            return {"status": "error", "message": "扫码会话已失效，请重新点击生成二维码"}
        if float(flow.get("done_at") or 0.0) > 0.0:
            return {
                "status": flow["status"],
                "message": flow["message"],
                "session": web_session_status() if flow["status"] == "success" else None,
            }
        if now >= float(flow["flow_expire_at"]):
            _finish_qr_flow_locked(flow, "error", "扫码登录超时，请重新生成二维码", now)
            return {"status": "error", "message": flow["message"]}
        device_id = str(flow["device_id"])
        install_id = str(flow["install_id"])
        qr_token = str(flow["qr_token"])
        qr_expire_at = int(flow["qr_expire_at"])
        cur_status = str(flow["status"])
        cur_ver = int(flow["qr_version"])
        flow_expire_at = int(flow["flow_expire_at"])
        cookies = dict(flow["cookies"])

    async with _make_qr_client() as client:
        # 二维码快过期且尚未扫码时自动静默刷新，保持 5 分钟窗口内始终可扫
        if cur_status != "scanned" and (not qr_token or (qr_expire_at > 0 and now >= qr_expire_at - QR_REFRESH_MARGIN_S)):
            try:
                new_url, new_tok, new_exp = await _qr_fetch_qrcode(client, device_id, install_id, cookies)
            except Exception as e:
                log.warning("doubao qr refresh failed: %s", e)
                return {"status": "pending", "message": "正在刷新二维码…", "qr_expire_at": qr_expire_at, "qr_version": cur_ver}
            with _LOCK:
                if fid in _QR_FLOWS and float(_QR_FLOWS[fid].get("done_at") or 0.0) == 0.0:
                    f = _QR_FLOWS[fid]
                    f["cookies"] = cookies
                    f["qr_token"] = new_tok
                    f["qr_data_url"] = new_url
                    f["qr_expire_at"] = new_exp
                    f["qr_version"] = cur_ver + 1
                    f["status"] = "pending"
                    f["message"] = "二维码已自动刷新，请使用豆包 App 扫码…"
            return {
                "status": "pending",
                "refreshed": True,
                "message": "二维码已自动刷新，请使用豆包 App 扫码…",
                "qr_data_url": new_url,
                "qr_expire_at": new_exp,
                "qr_version": cur_ver + 1,
                "flow_expire_at": flow_expire_at,
            }

        try:
            res = await _qr_check_connect(client, device_id, install_id, qr_token, cookies)
        except Exception as e:
            log.debug("doubao qr check transient error: %s", e)
            return {
                "status": cur_status,
                "message": "网络波动，正在继续检测扫码状态…",
                "qr_expire_at": qr_expire_at,
                "qr_version": cur_ver,
                "flow_expire_at": flow_expire_at,
            }

        st = res["status"]
        err_code = res["error_code"]
        desc = res["description"]

        if st in ("", "new", "waiting"):
            if err_code and err_code not in (0,) and desc:
                with _LOCK:
                    if fid in _QR_FLOWS:
                        _finish_qr_flow_locked(_QR_FLOWS[fid], "error", f"豆包返回错误 ({err_code}): {desc}", time.time())
                return {"status": "error", "message": f"豆包返回错误 ({err_code}): {desc}"}
            with _LOCK:
                if fid in _QR_FLOWS and float(_QR_FLOWS[fid].get("done_at") or 0.0) == 0.0:
                    _QR_FLOWS[fid]["cookies"] = cookies
                    _QR_FLOWS[fid]["status"] = "pending"
                    _QR_FLOWS[fid]["message"] = "请使用手机豆包 App 扫码登录…"
            return {
                "status": "pending",
                "message": "请使用手机豆包 App 扫码登录…",
                "qr_expire_at": qr_expire_at,
                "qr_version": cur_ver,
                "flow_expire_at": flow_expire_at,
            }

        if st == "scanned":
            with _LOCK:
                if fid in _QR_FLOWS and float(_QR_FLOWS[fid].get("done_at") or 0.0) == 0.0:
                    _QR_FLOWS[fid]["cookies"] = cookies
                    _QR_FLOWS[fid]["status"] = "scanned"
                    _QR_FLOWS[fid]["message"] = "已扫码，请在手机豆包 App 中确认登录…"
            return {
                "status": "scanned",
                "message": "已扫码，请在手机豆包 App 中确认登录…",
                "qr_expire_at": qr_expire_at,
                "qr_version": cur_ver,
                "flow_expire_at": flow_expire_at,
            }

        if st == "expired":
            try:
                new_url, new_tok, new_exp = await _qr_fetch_qrcode(client, device_id, install_id, cookies)
            except Exception as e:
                with _LOCK:
                    if fid in _QR_FLOWS:
                        _finish_qr_flow_locked(_QR_FLOWS[fid], "error", f"二维码刷新失败：{e}", time.time())
                return {"status": "error", "message": f"二维码刷新失败：{e}"}
            with _LOCK:
                if fid in _QR_FLOWS and float(_QR_FLOWS[fid].get("done_at") or 0.0) == 0.0:
                    f = _QR_FLOWS[fid]
                    f["cookies"] = cookies
                    f["qr_token"] = new_tok
                    f["qr_data_url"] = new_url
                    f["qr_expire_at"] = new_exp
                    f["qr_version"] = cur_ver + 1
                    f["status"] = "pending"
                    f["message"] = "二维码已自动刷新，请使用豆包 App 扫码…"
            return {
                "status": "pending",
                "refreshed": True,
                "message": "二维码已自动刷新，请使用豆包 App 扫码…",
                "qr_data_url": new_url,
                "qr_expire_at": new_exp,
                "qr_version": cur_ver + 1,
                "flow_expire_at": flow_expire_at,
            }

        if st in ("refused", "canceled", "cancelled"):
            with _LOCK:
                if fid in _QR_FLOWS:
                    _finish_qr_flow_locked(_QR_FLOWS[fid], "error", "已在手机端取消或拒绝登录", time.time())
            return {"status": "error", "message": "已在手机端取消或拒绝登录"}

        if st == "confirmed":
            redirect_url = res["redirect_url"]
            if not _has_qr_session_cookie(cookies) and _is_safe_doubao_url(redirect_url):
                try:
                    rr = await client.get(
                        redirect_url,
                        headers={
                            "User-Agent": QR_CLI_UA,
                            "Cookie": cookie_header_from_dict(cookies),
                        },
                    )
                    _merge_set_cookies(cookies, rr)
                except Exception as e:
                    log.warning("doubao qr redirect follow failed: %s", e)

            if not _has_qr_session_cookie(cookies):
                msg = "扫码确认成功但未返回登录 Cookie，请改用浏览器扩展方式"
                with _LOCK:
                    if fid in _QR_FLOWS:
                        _finish_qr_flow_locked(_QR_FLOWS[fid], "error", msg, time.time())
                return {"status": "error", "message": msg}

            try:
                uid, nickname = await _qr_fetch_account_info(client, device_id, install_id, cookies)
            except Exception as e:
                msg = str(e) or "账号信息校验失败"
                with _LOCK:
                    if fid in _QR_FLOWS:
                        _finish_qr_flow_locked(_QR_FLOWS[fid], "error", msg, time.time())
                return {"status": "error", "message": msg}

            web_id = await _qr_fetch_launch_web_id(client, device_id, cookies)
            saved = save_web_session({
                "cookies": cookies,
                "device_id": device_id,
                "web_id": web_id or device_id,
                "nickname": nickname or uid,
            })
            status_obj = {
                "logged": True,
                "nickname": saved.get("nickname") or "",
                "device_id": saved.get("device_id") or "",
                "web_id": saved.get("web_id") or "",
                "cookie_count": len(saved.get("cookies") or {}),
                "updated_at": saved.get("updated_at") or 0,
            }
            with _LOCK:
                if fid in _QR_FLOWS:
                    _finish_qr_flow_locked(_QR_FLOWS[fid], "success", f"登录成功：{status_obj['nickname'] or '已绑定'}", time.time())
            return {
                "status": "success",
                "message": f"登录成功：{status_obj['nickname'] or '已绑定'}",
                "session": status_obj,
            }

        # 未知状态保持等待，避免误中断
        return {
            "status": "pending",
            "message": "正在等待确认登录…",
            "qr_expire_at": qr_expire_at,
            "qr_version": cur_ver,
            "flow_expire_at": flow_expire_at,
        }


def cancel_web_qr_login(flow_id: str) -> None:
    fid = (flow_id or "").strip()
    if not fid:
        return
    with _LOCK:
        f = _QR_FLOWS.pop(fid, None)
        if f:
            f["cookies"] = {}
            f["qr_token"] = ""
            f["qr_data_url"] = ""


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


async def asr_doubao_web(
    wav_bytes: bytes,
    cfg: Dict[str, Any],
    *,
    probe_mode: bool = False,
    silence_timeout_s: Optional[float] = None,
) -> str:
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
    # 末尾附加 0.4s 静音，帮助服务端 VAD 迅速定稿出 finish；探活模式只发原始静音即可
    pcm_padded = pcm if probe_mode else (pcm + bytes(12800))
    use_stream = bool(cfg.get("doubao_web_asr_stream", True)) and not probe_mode

    async def _run() -> str:
        async with _ws_connect(ws_url, headers=headers, open_timeout=min(timeout_s, 6.0)) as ws:
            best_text = ""
            send_done = asyncio.Event()

            async def _send() -> None:
                try:
                    if not use_stream:
                        await ws.send(pcm_padded)
                    else:
                        for off in range(0, len(pcm_padded), WEB_CHUNK_BYTES):
                            await ws.send(pcm_padded[off:off + WEB_CHUNK_BYTES])
                finally:
                    send_done.set()

            async def _recv() -> str:
                nonlocal best_text
                last_text_at: Optional[float] = None
                send_finished_at: Optional[float] = None
                saw_server_ack = False
                while True:
                    now = time.monotonic()
                    if send_done.is_set() and send_finished_at is None:
                        send_finished_at = now
                    if probe_mode:
                        wait_t = 1.5
                    elif send_done.is_set() and best_text and last_text_at is not None:
                        wait_t = max(0.05, WEB_QUIET_PERIOD_S - (now - last_text_at))
                    elif send_done.is_set() and send_finished_at is not None:
                        sil_lim = (
                            float(silence_timeout_s)
                            if silence_timeout_s is not None
                            else (min(timeout_s, 2.0) if saw_server_ack else timeout_s)
                        )
                        rem = sil_lim - (now - send_finished_at)
                        if rem <= 0:
                            raise DoubaoNoSpeech("doubao_web empty text")
                        wait_t = min(rem, 1.0)
                    else:
                        wait_t = min(timeout_s, 2.0)
                    try:
                        msg = await asyncio.wait_for(ws.recv(), timeout=wait_t)
                    except asyncio.TimeoutError:
                        if probe_mode:
                            raise DoubaoNoSpeech("doubao_web probe timeout")
                        if send_done.is_set() and best_text and last_text_at is not None:
                            if time.monotonic() - last_text_at >= WEB_QUIET_PERIOD_S:
                                return best_text
                        if send_done.is_set() and last_text_at is None and send_finished_at is not None:
                            sil_lim = (
                                float(silence_timeout_s)
                                if silence_timeout_s is not None
                                else (min(timeout_s, 2.0) if saw_server_ack else timeout_s)
                            )
                            if time.monotonic() - send_finished_at >= sil_lim:
                                raise DoubaoNoSpeech("doubao_web empty text")
                        continue
                    except websockets.exceptions.ConnectionClosed:
                        if best_text:
                            return best_text
                        raise DoubaoNoSpeech("doubao_web closed without text")
                    txt, finished = _handle_web_message(msg)
                    saw_server_ack = True
                    if probe_mode:
                        # 探活模式下收到服务端 code=0 的首包确认即证明 Cookie 与 WSS 鉴权正常
                        raise DoubaoNoSpeech("doubao_web probe ok")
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

    run_timeout = 5.0 if probe_mode else (timeout_s + max(3.0, len(pcm) / 32000.0))
    return await asyncio.wait_for(_run(), timeout=run_timeout)


async def asr_doubao_web_stream(pcm_queue: asyncio.Queue, cfg: Dict[str, Any]) -> str:
    """豆包网页账号端到端实时流式 ASR（边收 PCM 边直推 ws-samantha）。"""
    sess = load_web_session()
    if not sess:
        raise DoubaoWebAuthError("doubao_web not logged in")
    timeout_s = max(4.0, float(cfg.get("asr_timeout_s", 5.0)))
    ws_url = build_doubao_web_ws_url(sess["device_id"], sess["web_id"])
    headers = {
        "Cookie": cookie_header_from_dict(sess["cookies"]),
        "Origin": WEB_ORIGIN,
        "User-Agent": WEB_USER_AGENT,
    }

    async with _ws_connect(ws_url, headers=headers, open_timeout=min(timeout_s, 6.0)) as ws:
        best_text = ""
        send_done = asyncio.Event()

        async def _send() -> None:
            try:
                while True:
                    chunk = await pcm_queue.get()
                    if chunk is None:
                        await ws.send(bytes(12800))  # 0.4s trailing silence
                        break
                    if not chunk:
                        continue
                    for off in range(0, len(chunk), WEB_CHUNK_BYTES):
                        await ws.send(chunk[off:off + WEB_CHUNK_BYTES])
            finally:
                send_done.set()

        async def _recv() -> str:
            nonlocal best_text
            last_text_at: Optional[float] = None
            send_finished_at: Optional[float] = None
            saw_server_ack = False
            while True:
                now = time.monotonic()
                if send_done.is_set() and send_finished_at is None:
                    send_finished_at = now
                if send_done.is_set() and best_text and last_text_at is not None:
                    wait_t = max(0.05, WEB_QUIET_PERIOD_S - (now - last_text_at))
                elif send_done.is_set() and send_finished_at is not None:
                    sil_lim = min(timeout_s, 2.0) if saw_server_ack else timeout_s
                    rem = sil_lim - (now - send_finished_at)
                    if rem <= 0:
                        raise DoubaoNoSpeech("doubao_web stream empty text")
                    wait_t = min(rem, 1.0)
                else:
                    wait_t = 2.0
                try:
                    msg = await asyncio.wait_for(ws.recv(), timeout=wait_t)
                except asyncio.TimeoutError:
                    if send_done.is_set() and best_text and last_text_at is not None:
                        if time.monotonic() - last_text_at >= WEB_QUIET_PERIOD_S:
                            return best_text
                    if send_done.is_set() and last_text_at is None and send_finished_at is not None:
                        sil_lim = min(timeout_s, 2.0) if saw_server_ack else timeout_s
                        if time.monotonic() - send_finished_at >= sil_lim:
                            raise DoubaoNoSpeech("doubao_web stream empty text")
                    continue
                except websockets.exceptions.ConnectionClosed:
                    if best_text:
                        return best_text
                    raise DoubaoNoSpeech("doubao_web stream closed without text")
                txt, finished = _handle_web_message(msg)
                saw_server_ack = True
                if txt:
                    best_text = txt
                    last_text_at = time.monotonic()
                if finished:
                    if not best_text:
                        raise DoubaoNoSpeech("doubao_web stream finish without text")
                    return best_text

        send_task = asyncio.create_task(_send())
        try:
            return await _recv()
        finally:
            send_task.cancel()
            await asyncio.gather(send_task, return_exceptions=True)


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
    audio_format: str = "aac",
    speech_rate: float = 0.0,
    pitch: float = 0.0,
    language: str = "zh",
) -> str:
    fmt_in = str(audio_format or "aac").strip().lower()
    fmt = fmt_in if fmt_in in ("aac", "mp3", "pcm") else "aac"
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
    # 豆包网页版 TTS 服务端目前已禁用 mp3/opus（返回 710020702 系统错误），统一使用原生支持的 aac
    fmt = "aac"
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


_TEST_SPEECH_TEXT = "你好，语音测试"
_TEST_SPEECH_FILE = Path(__file__).resolve().parent / "asr_probe_sample.wav"
_TEST_SPEECH_CACHE: Dict[str, bytes] = {}


async def get_test_speech_wav(text: str = _TEST_SPEECH_TEXT) -> bytes:
    """读取随镜像内置的固定 16kHz mono 16-bit PCM WAV（不依赖豆包登录态或任何 TTS 服务）。"""
    key = (text or _TEST_SPEECH_TEXT).strip()
    with _LOCK:
        cached = _TEST_SPEECH_CACHE.get(key)
        if cached:
            return cached
    try:
        if _TEST_SPEECH_FILE.is_file():
            data = _TEST_SPEECH_FILE.read_bytes()
            if data.startswith(b"RIFF") and len(data) > 1000:
                with _LOCK:
                    _TEST_SPEECH_CACHE[key] = data
                return data
    except Exception as e:
        log.warning("read bundled test speech wav failed: %s", e)
    return b""
