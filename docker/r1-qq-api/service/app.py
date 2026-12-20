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
    """仅当同时具备 musicid(>0) 与 musickey 时序列化 Cookie 头，避免占位 Cookie 触发 422。"""
    mid = str(ck.get("musicid") or "").strip()
    mkey = str(ck.get("musickey") or "").strip()
    if not (mid.isdigit() and int(mid) > 0 and mkey):
        return ""
    return "; ".join(f"{k}={v}" for k, v in ck.items() if k and v)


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
    settings.security.cors_enabled = True
    if not settings.security.cors_allow_origins:
        settings.security.cors_allow_origins = ["*"]
    # allow_credentials + wildcard origin is forbidden by CORS spec; disable credentials
    # since this is an internal LAN API and credentials are not needed
    settings.security.cors_allow_credentials = False
    settings.security.rate_limit_enabled = False
    Path(settings.client.device_path).parent.mkdir(parents=True, exist_ok=True)
    Path(settings.credential.store.path).parent.mkdir(parents=True, exist_ok=True)

    from web.src.app import create_app  # noqa: E402

    fastapi_app = create_app()

    async def _internal_get(path: str, cookie_header: str = "") -> Optional[Dict[str, Any]]:
        hdrs = {"cookie": cookie_header} if cookie_header else {}
        transport = httpx.ASGITransport(app=fastapi_app)
        async with httpx.AsyncClient(transport=transport, base_url="http://r1-qq.internal", timeout=15.0) as client:
            r = await client.get(path, headers=hdrs)
            if r.status_code >= 400:
                return None
            return r.json()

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
        res = await _internal_get(f"/song/{quote(m)}/lyric", request.headers.get("cookie", ""))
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
        res = await _internal_get(f"/user/{quote(uin)}/created_songlists", request.headers.get("cookie", ""))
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
        for ft in (file_type, "12", "13", "14"):
            if ft and ft not in candidates:
                candidates.append(ft)
        purl = ""
        for ft in candidates:
            q_url = f"/song/{quote(mid.strip())}/url?file_type={quote(ft)}"
            if media_mid.strip():
                q_url += f"&media_mid={quote(media_mid.strip())}"
            res = await _internal_get(q_url, ck_hdr)
            items = ((res or {}).get("data") or {}).get("data") or []
            if isinstance(items, list) and items:
                p = str((items[0] or {}).get("purl") or "").strip()
                if p:
                    purl = p
                    break
        if not purl:
            return JSONResponse({"error": "no playable purl"}, status_code=404)

        host = "http://ws.stream.qqmusic.qq.com/"
        cdn = await _internal_get("/song/get_cdn_dispatch", ck_hdr)
        sips = ((cdn or {}).get("data") or {}).get("sip") or []
        if isinstance(sips, list) and sips:
            s0 = str(sips[0] or "").strip()
            if s0.startswith("http"):
                host = s0 if s0.endswith("/") else s0 + "/"

        upstream = purl if purl.startswith("http") else f"{host}{purl.lstrip('/')}"
        fwd = {"User-Agent": UA}
        if "range" in request.headers:
            fwd["Range"] = request.headers["range"]
        if request.method == "HEAD":
            async with httpx.AsyncClient(timeout=10.0, follow_redirects=True) as client:
                r = await client.head(upstream, headers=fwd)
                h = {k: v for k, v in r.headers.items() if k.lower() in ("content-type", "content-length", "accept-ranges")}
                h.setdefault("Accept-Ranges", "bytes")
                return Response(status_code=r.status_code, headers=h)

        client = httpx.AsyncClient(timeout=60.0, follow_redirects=True)
        try:
            req = client.build_request("GET", upstream, headers=fwd)
            r = await client.send(req, stream=True)
        except Exception:
            await client.aclose()
            raise
        h = {
            k: v
            for k, v in r.headers.items()
            if k.lower() in ("content-type", "content-length", "content-range", "accept-ranges")
        }
        h.setdefault("Accept-Ranges", "bytes")

        async def body():
            try:
                async for chunk in r.aiter_bytes(65536):
                    yield chunk
            finally:
                await r.aclose()
                await client.aclose()

        return StreamingResponse(
            body(),
            status_code=r.status_code,
            headers=h,
            media_type=r.headers.get("content-type", "audio/mp4"),
        )

    return R1CompatMiddleware(fastapi_app)


if __name__ == "__main__":
    uvicorn.run(
        build_app(),
        host=os.environ.get("QQMUSIC_SERVER_HOST", "0.0.0.0"),
        port=int(os.environ.get("QQMUSIC_SERVER_PORT", "3300")),
        log_level=os.environ.get("QQMUSIC_LOGGING_LEVEL", "INFO").lower(),
    )
