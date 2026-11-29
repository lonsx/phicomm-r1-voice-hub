"""R1 酷我音乐开源代理服务（搜索 + 播放解析 + HTTP Range 流媒体代理）。

端点：
  GET /search?q=<kw>&limit=20         (兼容 /cloudsearch?keywords=...)
  GET /url?id=<rid>&br=192kmp3        (兼容 /song/url?id=...)
  GET|HEAD /stream?id=<rid>&br=192kmp3
  GET /lyric?id=<rid>
  GET /health
"""
import ast
import html
import json
import logging
import os
import time
from typing import Any, Dict, List, Optional
from urllib.parse import quote

import httpx
from fastapi import FastAPI, Query, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse, Response, StreamingResponse

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("r1-kuwo-api")

DEFAULT_BR = os.environ.get("KUWO_DEFAULT_BR", "192kmp3")
PROXY_AUDIO = os.environ.get("PROXY_AUDIO", "1") == "1"
UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")

_URL_CACHE: Dict[str, tuple] = {}
_URL_CACHE_TTL = 900.0

app = FastAPI(title="R1 Kuwo Music API")
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


def _clean_rid(rid: str) -> str:
    s = str(rid).strip()
    if s.upper().startswith("MUSIC_"):
        s = s[6:]
    return s


def _parse_kuwo_json(raw: str) -> Dict[str, Any]:
    txt = raw.strip()
    if not txt:
        return {}
    try:
        return json.loads(txt)
    except Exception:
        pass
    # 酷我 r.s 常返回单引号的类 Python/JS 对象字面量
    try:
        obj = ast.literal_eval(txt)
        return obj if isinstance(obj, dict) else {}
    except Exception:
        return {}


def _public_base(request: Request) -> str:
    scheme = request.headers.get("x-forwarded-proto") or request.url.scheme or "http"
    host = request.headers.get("x-forwarded-host") or request.headers.get("host") or request.url.netloc
    return f"{scheme}://{host}".rstrip("/")


async def _resolve_kuwo_url(rid: str, br: str = "") -> Optional[Dict[str, str]]:
    clean_id = _clean_rid(rid)
    key = f"{clean_id}:{br or DEFAULT_BR}"
    now = time.monotonic()
    cached = _URL_CACHE.get(key)
    if cached and now < cached[0]:
        return cached[1]

    candidates = []
    if br:
        candidates.append(br)
    for b in (DEFAULT_BR, "320kmp3", "192kmp3", "128kmp3"):
        if b not in candidates:
            candidates.append(b)

    async with httpx.AsyncClient(timeout=10.0, follow_redirects=True) as client:
        for b in candidates:
            u = f"http://antiserver.kuwo.cn/anti.s?rid=MUSIC_{quote(clean_id)}&response=url&type=convert_url3&br={quote(b)}"
            try:
                r = await client.get(u, headers={"User-Agent": UA})
                if r.status_code != 200:
                    continue
                j = r.json()
                play = (j.get("url") or "").strip()
                if play.startswith("http"):
                    res = {"url": play, "br": b}
                    if len(_URL_CACHE) > 500:
                        _URL_CACHE.clear()
                    _URL_CACHE[key] = (now + _URL_CACHE_TTL, res)
                    return res
            except Exception as e:
                log.warning("kuwo resolve failed id=%s br=%s: %s", clean_id, b, e)
    return None


@app.get("/search")
@app.get("/cloudsearch")
@app.get("/kuwo/search")
async def kuwo_search(
    request: Request,
    q: str = Query(""),
    keywords: str = Query(""),
    limit: int = Query(20, ge=1, le=50),
    page: int = Query(0, ge=0),
):
    kw = (q or keywords).strip()
    if not kw:
        return JSONResponse({"error": "missing q/keywords"}, status_code=400)
    url = "http://search.kuwo.cn/r.s"
    params = {
        "all": kw,
        "ft": "music",
        "itemset": "web_2013",
        "client": "kt",
        "pn": str(page),
        "rn": str(limit),
        "rformat": "json",
        "encoding": "utf8",
        "vipver": "1",
    }
    try:
        async with httpx.AsyncClient(timeout=10.0, follow_redirects=True) as client:
            r = await client.get(url, params=params, headers={"User-Agent": UA})
            r.raise_for_status()
            data = _parse_kuwo_json(r.text)
    except Exception as e:
        log.warning("kuwo search failed kw=%r: %s", kw, e)
        return JSONResponse({"songs": [], "error": str(e)}, status_code=502)

    raw_list: List[Dict[str, Any]] = data.get("abslist") or []
    base = _public_base(request)
    songs = []
    for item in raw_list[:limit]:
        rid = _clean_rid(item.get("MUSICRID") or item.get("DC_TARGETID") or "")
        if not rid:
            continue
        title = html.unescape(str(item.get("SONGNAME") or item.get("NAME") or "")).strip()
        artist = html.unescape(str(item.get("ARTIST") or "")).strip()
        album = html.unescape(str(item.get("ALBUM") or "")).strip()
        try:
            dur = int(item.get("DURATION") or 0)
        except Exception:
            dur = 0
        pic = str(item.get("hts_MVPIC") or item.get("MVPIC") or "").strip()
        songs.append({
            "id": rid,
            "rid": rid,
            "title": title,
            "name": title,
            "artist": artist,
            "album": album,
            "duration": dur,
            "pic": pic,
            "source": "kuwo",
            "sourceName": "酷我",
            "streamUrl": f"{base}/stream?id={quote(rid)}",
        })
    return {"songs": songs, "count": len(songs)}


@app.get("/url")
@app.get("/song/url")
@app.get("/kuwo/url")
async def kuwo_url(request: Request, id: str = Query(..., min_length=1), br: str = Query("")):
    rid = _clean_rid(id)
    resolved = await _resolve_kuwo_url(rid, br)
    if not resolved:
        return JSONResponse({"id": rid, "url": "", "error": "resolve failed"}, status_code=404)
    base = _public_base(request)
    stream_url = f"{base}/stream?id={quote(rid)}" + (f"&br={quote(br)}" if br else "")
    return {
        "id": rid,
        "url": stream_url if PROXY_AUDIO else resolved["url"],
        "directUrl": resolved["url"],
        "streamUrl": stream_url,
        "br": resolved["br"],
    }


@app.api_route("/stream", methods=["GET", "HEAD"])
async def kuwo_stream(request: Request, id: str = Query(..., min_length=1), br: str = Query("")):
    rid = _clean_rid(id)
    resolved = await _resolve_kuwo_url(rid, br)
    if not resolved:
        return JSONResponse({"error": "song url unavailable"}, status_code=404)

    req_headers = {"User-Agent": UA}
    rng = request.headers.get("range")
    if rng:
        req_headers["Range"] = rng

    client = httpx.AsyncClient(timeout=httpx.Timeout(25.0, connect=8.0), follow_redirects=True)
    req = client.build_request(request.method, resolved["url"], headers=req_headers)
    try:
        resp = await client.send(req, stream=True)
    except Exception as e:
        await client.aclose()
        return JSONResponse({"error": str(e)}, status_code=502)

    out_headers = {}
    for hk in ("content-type", "content-length", "content-range", "accept-ranges"):
        if hk in resp.headers:
            out_headers[hk] = resp.headers[hk]
    out_headers.setdefault("accept-ranges", "bytes")

    if request.method == "HEAD":
        await resp.aclose()
        await client.aclose()
        return Response(status_code=resp.status_code, headers=out_headers)

    async def body_iter():
        try:
            async for chunk in resp.aiter_bytes(65536):
                yield chunk
        finally:
            await resp.aclose()
            await client.aclose()

    return StreamingResponse(
        body_iter(),
        status_code=resp.status_code,
        headers=out_headers,
        media_type=resp.headers.get("content-type", "audio/mpeg"),
    )


@app.get("/lyric")
async def kuwo_lyric(id: str = Query(..., min_length=1)):
    rid = _clean_rid(id)
    u = f"https://m.kuwo.cn/newh5/singles/songinfoandlrc?musicId={quote(rid)}&httpsStatus=1"
    try:
        async with httpx.AsyncClient(timeout=8.0, follow_redirects=True) as client:
            r = await client.get(u, headers={"User-Agent": UA, "Referer": "https://m.kuwo.cn/"})
            r.raise_for_status()
            return r.json()
    except Exception as e:
        return JSONResponse({"error": str(e)}, status_code=502)


@app.get("/health")
async def health():
    return {"ok": True, "service": "r1-kuwo-api", "default_br": DEFAULT_BR}
