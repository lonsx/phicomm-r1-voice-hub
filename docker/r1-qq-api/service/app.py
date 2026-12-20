"""R1 QQ 音乐 Docker 服务入口（基于 L-1124/QQMusicApi 官方内核 + R1 兼容适配层）。

核心特性：
1. 直接复用 L-1124/QQMusicApi 官方 FastAPI 服务（web/src/app.py），完整具备
   zzc 签名、QIMEI 设备指纹持久化、Android/Web 双端会话、QRC 歌词解密、
   QQ/微信/App 扫码与凭证池自动刷新能力。
2. 保留 R1 兼容中间件与补充端点：
   - GET /health
   - GET /search/general_search 自动兼容 ?limit= / ?q= 参数
   - Cookie 头自动兼容 JSON Credential 与 QQ_COOKIE 环境变量
   - GET /lyric?mid=... & GET /user/songlist?id=... 兼容路由
   - GET|HEAD /stream?mid=...&file_type=12 Range 音频流代理
"""
import json
import logging
import os
import sys
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import parse_qsl, quote, urlencode

import httpx
import uvicorn
from fastapi import Query, Request
from fastapi.responses import JSONResponse, Response, StreamingResponse

APP_ROOT = Path(__file__).resolve().parent
if str(APP_ROOT) not in sys.path:
    sys.path.insert(0, str(APP_ROOT))

import qqmusic_api  # noqa: E402
from web.src.core.config import settings  # noqa: E402

logging.basicConfig(
    level=os.environ.get("QQMUSIC_LOGGING_LEVEL", "INFO").upper(),
    format="%(asctime)s | %(levelname)-8s | %(name)s | %(message)s",
)
log = logging.getLogger("r1-qq-api")

DEFAULT_COOKIE_RAW = os.environ.get("QQ_COOKIE", "").strip()
UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
)


def parse_qq_cookie(raw: str) -> Dict[str, str]:
    """解析 JSON Credential 或标准 Cookie 字符串为键值对。"""
    s = (raw or "").strip()
    if not s:
        return {}
    out: Dict[str, str] = {}
    if s.startswith("{"):
        try:
            obj = json.loads(s)
            if isinstance(obj, dict):
                for k, v in obj.items():
                    if v is None:
                        continue
                    sv = str(v).strip()
                    if sv and sv != "null":
                        out[str(k)] = sv
        except Exception:
            pass
    else:
        for part in s.split(";"):
            part = part.strip()
            if "=" not in part:
                continue
            k, v = part.split("=", 1)
            k = k.strip()
            v = v.strip()
            if k and v:
                out[k] = v
    if not out.get("musicid") and out.get("uin"):
        uin = out["uin"].lstrip("o0") or "0"
        if uin.isdigit() and int(uin) > 0:
            out["musicid"] = uin
    if not out.get("musickey"):
        mkey = out.get("qqmusic_key") or out.get("qm_keyst") or ""
        if mkey:
            out["musickey"] = mkey
    return out


def format_qq_cookie_header(ck: Dict[str, str]) -> str:
    """仅当同时具备 musicid(>0) 与 musickey 时序列化 Cookie 头，过滤非 Latin-1 字段避免 500。"""
    mid = str(ck.get("musicid") or "").strip()
    mkey = str(ck.get("musickey") or "").strip()
    if not (mid.isdigit() and int(mid) > 0 and mkey):
        return ""
    parts: List[str] = []
    for k, v in ck.items():
        if not k or not v:
            continue
        if k.lower() in ("nick", "nickname", "avatar", "headurl"):
            continue
        item = f"{k}={v}"
        try:
            item.encode("latin-1")
        except UnicodeEncodeError:
            continue
        parts.append(item)
    return "; ".join(parts)


def _rewrite_query_for_r1(path: str, raw_qs: bytes) -> bytes:
    if path != "/search/general_search" or not raw_qs:
        return raw_qs
    pairs = parse_qsl(raw_qs.decode("utf-8", "replace"), keep_blank_values=True)
    keys = {k for k, _ in pairs}
    changed = False
    new_pairs: List[Tuple[str, str]] = []
    for k, v in pairs:
        if k == "q":
            changed = True
            if "keyword" not in keys:
                new_pairs.append(("keyword", v))
                keys.add("keyword")
            continue
        if k == "limit":
            changed = True
            if "num" not in keys and v:
                new_pairs.append(("num", v))
                keys.add("num")
            continue
        new_pairs.append((k, v))
    return urlencode(new_pairs).encode("utf-8") if changed else raw_qs


class R1CompatMiddleware:
    """ASGI 适配层：统一 Cookie 格式、补全默认凭据并兼容旧查询参数。"""

    def __init__(self, app: Any) -> None:
        self.app = app
        self.default_cookie_hdr = format_qq_cookie_header(parse_qq_cookie(DEFAULT_COOKIE_RAW))

    async def __call__(self, scope: Dict[str, Any], receive: Any, send: Any) -> None:
        if scope.get("type") == "http":
            raw_qs = scope.get("query_string", b"")
            new_qs = _rewrite_query_for_r1(scope.get("path", ""), raw_qs)
            if new_qs is not raw_qs:
                scope["query_string"] = new_qs

            headers: List[Tuple[bytes, bytes]] = list(scope.get("headers") or [])
            cookie_vals = [v.decode("latin-1") for k, v in headers if k.lower() == b"cookie"]
            joined_ck = "; ".join(cookie_vals).strip()
            norm_hdr = format_qq_cookie_header(parse_qq_cookie(joined_ck))
            if not norm_hdr and self.default_cookie_hdr:
                norm_hdr = self.default_cookie_hdr

            new_headers = [(k, v) for k, v in headers if k.lower() != b"cookie"]
            if norm_hdr:
                new_headers.append((b"cookie", norm_hdr.encode("latin-1")))
            scope["headers"] = new_headers

        await self.app(scope, receive, send)


def build_app() -> Any:
    """配置并组装 L-1124/QQMusicApi FastAPI 应用与 R1 兼容路由。"""
    settings.server.host = os.environ.get("QQMUSIC_SERVER_HOST", "0.0.0.0")
    settings.server.port = int(os.environ.get("QQMUSIC_SERVER_PORT", "3300"))
    allow_non_lan = os.environ.get("R1_ALLOW_NON_LAN", "0").strip() == "1"
    settings.security.cors_enabled = False
    settings.security.cors_allow_origins = []
    settings.security.cors_allow_credentials = False
    settings.security.rate_limit_enabled = False
    Path(settings.client.device_path).parent.mkdir(parents=True, exist_ok=True)
    Path(settings.credential.store.path).parent.mkdir(parents=True, exist_ok=True)

    from web.src.app import create_app  # noqa: E402
    import ipaddress
    from urllib.parse import urlparse
    from fastapi.middleware.cors import CORSMiddleware

    fastapi_app = create_app()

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
            if u.scheme not in ("http", "https"):
                return False
            host = (u.hostname or "").lower()
        except Exception:
            return False
        return host == "localhost" or host.endswith(".local") or _is_lan_ip(host)

    @fastapi_app.middleware("http")
    async def _lan_only_guard(request: Request, call_next):
        if not allow_non_lan:
            peer = request.client.host if request.client else ""
            if not _is_lan_ip(peer):
                return JSONResponse({"code": 403, "error": "LAN access only"}, status_code=403)
            xff = request.headers.get("x-forwarded-for", "")
            if xff and any(p.strip() and not _is_lan_ip(p) for p in xff.split(",")):
                return JSONResponse({"code": 403, "error": "LAN access only"}, status_code=403)
            origin = request.headers.get("origin", "")
            if origin and not _is_lan_origin(origin):
                return JSONResponse({"code": 403, "error": "LAN origin only"}, status_code=403)
        return await call_next(request)

    _lan_origin_re = (
        r"^https?://(localhost|127\.\d+\.\d+\.\d+|10\.\d+\.\d+\.\d+|"
        r"172\.(1[6-9]|2\d|3[01])\.\d+\.\d+|192\.168\.\d+\.\d+|"
        r"169\.254\.\d+\.\d+|\[::1\]|\[f[cd][0-9a-fA-F:]*\]|"
        r"\[fe[89abAB][0-9a-fA-F:]*\]|[A-Za-z0-9-]+\.local)(:\d+)?$"
    )
    fastapi_app.add_middleware(
        CORSMiddleware,
        allow_origin_regex=_lan_origin_re if not allow_non_lan else r".*",
        allow_methods=["*"],
        allow_headers=["*"],
    )

    internal_client = httpx.AsyncClient(
        transport=httpx.ASGITransport(app=fastapi_app),
        base_url="http://r1-qq.internal",
        timeout=15.0,
    )
    ext_client = httpx.AsyncClient(
        timeout=httpx.Timeout(60.0, connect=8.0),
        limits=httpx.Limits(max_connections=32, max_keepalive_connections=16),
        follow_redirects=True,
    )

    @fastapi_app.on_event("shutdown")
    async def _close_clients():
        await ext_client.aclose()
        await internal_client.aclose()
    _cdn_cache: Dict[str, Any] = {"host": "", "exp": 0.0}

    async def _internal_get(path: str, cookie_header: str = "") -> Optional[Dict[str, Any]]:
        hdrs = {"cookie": cookie_header} if cookie_header else {}
        try:
            r = await internal_client.get(path, headers=hdrs)
            if r.status_code >= 400:
                return None
            return r.json()
        except Exception as exc:
            log.warning("internal_get %s failed: %s", path, exc)
            return None

    @fastapi_app.get("/health", include_in_schema=False)
    async def r1_health():
        return {
            "ok": True,
            "service": "r1-qq-api",
            "engine": "L-1124/QQMusicApi",
            "version": getattr(qqmusic_api, "__version__", "unknown"),
            "qr": ["qq", "wx"],
        }

    @fastapi_app.get("/lyric", include_in_schema=False)
    async def r1_lyric(request: Request, mid: str = Query("")):
        m = mid.strip()
        if not m:
            return JSONResponse({"code": -1, "lyric": ""})
        res = await _internal_get(f"/song/{quote(m, safe='')}/lyric", request.headers.get("cookie", ""))
        if not res:
            return JSONResponse({"code": -1, "lyric": ""})
        data = res.get("data") or {}
        if isinstance(data, dict) and "lyric" in data:
            return JSONResponse({"code": 0, "lyric": data.get("lyric", ""), "trans": data.get("trans", ""), "data": data})
        return JSONResponse(res)

    @fastapi_app.get("/user/songlist", include_in_schema=False)
    async def r1_user_songlist(request: Request, id: str = Query("")):
        ck = parse_qq_cookie(request.headers.get("cookie", ""))
        uin = (id or ck.get("musicid") or "").strip()
        if not (uin.isdigit() and int(uin) > 0):
            return JSONResponse({"code": 0, "data": {"list": []}})
        res = await _internal_get(f"/user/{quote(uin, safe='')}/created_songlists", request.headers.get("cookie", ""))
        if not res:
            return JSONResponse({"code": 0, "data": {"list": []}})
        return JSONResponse(res)

    @fastapi_app.api_route("/stream", methods=["GET", "HEAD"], include_in_schema=False)
    async def r1_stream(
        request: Request,
        mid: str = Query(...),
        file_type: str = Query("12"),
        media_mid: str = Query(""),
    ):
        ck_hdr = request.headers.get("cookie", "")
        candidates: List[str] = []
        for ft in (file_type, "12", "13", "14", "0"):
            if ft and ft not in candidates:
                candidates.append(ft)
        purl = ""
        for ft in candidates:
            q_url = f"/song/{quote(mid.strip(), safe='')}/url?file_type={quote(ft, safe='')}"
            if media_mid.strip():
                q_url += f"&media_mid={quote(media_mid.strip(), safe='')}"
            res = await _internal_get(q_url, ck_hdr)
            items = ((res or {}).get("data") or {}).get("data") or []
            if isinstance(items, list) and items:
                p = str((items[0] or {}).get("purl") or "").strip()
                if p:
                    purl = p
                    break
        if not purl:
            return JSONResponse({"error": "no playable purl"}, status_code=404)

        import time as _time
        now_m = _time.monotonic()
        host = _cdn_cache["host"] if now_m < _cdn_cache["exp"] else ""
        if not host:
            host = "http://ws.stream.qqmusic.qq.com/"
            cdn = await _internal_get("/song/get_cdn_dispatch", ck_hdr)
            sips = ((cdn or {}).get("data") or {}).get("sip") or []
            if isinstance(sips, list) and sips:
                s0 = str(sips[0] or "").strip()
                if s0.startswith("http"):
                    host = s0 if s0.endswith("/") else s0 + "/"
                    _cdn_cache["host"] = host
                    _cdn_cache["exp"] = now_m + 1800.0

        upstream = purl if purl.startswith("http") else f"{host}{purl.lstrip('/')}"
        fwd = {"User-Agent": UA}
        if "range" in request.headers:
            fwd["Range"] = request.headers["range"]
        if request.method == "HEAD":
            try:
                r = await ext_client.head(upstream, headers=fwd, timeout=10.0)
                h = {k.lower(): v for k, v in r.headers.items() if k.lower() in ("content-type", "content-length", "content-range", "accept-ranges")}
                h.setdefault("accept-ranges", "bytes")
                return Response(status_code=r.status_code, headers=h)
            except Exception as exc:
                return JSONResponse({"error": str(exc)}, status_code=502)

        try:
            req = ext_client.build_request("GET", upstream, headers=fwd)
            r = await ext_client.send(req, stream=True)
        except Exception as exc:
            return JSONResponse({"error": str(exc)}, status_code=502)
        h = {
            k.lower(): v
            for k, v in r.headers.items()
            if k.lower() in ("content-length", "content-range", "accept-ranges")
        }
        h.setdefault("accept-ranges", "bytes")
        from starlette.background import BackgroundTask

        async def _cleanup():
            await r.aclose()

        async def body():
            try:
                async for chunk in r.aiter_bytes(65536):
                    yield chunk
            finally:
                await _cleanup()

        return StreamingResponse(
            body(),
            status_code=r.status_code,
            headers=h,
            media_type=r.headers.get("content-type", "audio/mp4"),
            background=BackgroundTask(_cleanup),
        )

    return R1CompatMiddleware(fastapi_app)


if __name__ == "__main__":
    uvicorn.run(
        build_app(),
        host=os.environ.get("QQMUSIC_SERVER_HOST", "0.0.0.0"),
        port=int(os.environ.get("QQMUSIC_SERVER_PORT", "3300")),
        log_level=os.environ.get("QQMUSIC_LOGGING_LEVEL", "INFO").lower(),
    )
