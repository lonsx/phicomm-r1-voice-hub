"""R1 喜马拉雅有声书 & NAS 本地有声书服务（兼容小智 /api/ab/* 与 /api/abl/* 协议）。

端侧（BookAgent / 小智 WebSrv）依赖端点：
  GET  /api/ab/search?q=<kw>&n=20
  GET  /api/ab/episodes?albumId=<id>&page=1&size=30
  GET  /api/ab/stream?trackId=<id>        (Range 代理，解决老设备 TLS 与防盗链问题)
  GET  /api/abl/books?q=<kw>
  GET  /api/abl/eps?id=<id>&page=1&size=100
  GET  /api/abl/stream?file=<relpath>
  GET  /api/abl/pos?id=<id>&ep=<idx>&pos=<sec>&title=<title>
  GET  /api/ab/resume
  GET  /health
"""
import hashlib
import html
import ipaddress
import json
import logging
import os
import re
import time
from pathlib import Path
from typing import Any, Dict, List, Optional
from urllib.parse import quote, unquote, urlparse

import httpx
from fastapi import FastAPI, Query, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse, Response, StreamingResponse

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("r1-ximalaya")

AUDIOBOOKS_DIR = Path(os.environ.get("AUDIOBOOKS_DIR", "/audiobooks"))
DATA_DIR = Path(os.environ.get("DATA_DIR", "/data"))
PROXY_AUDIO = os.environ.get("PROXY_AUDIO", "1") == "1"
XMLY_COOKIE = os.environ.get("XIMALAYA_COOKIE", "").strip()

AUDIO_EXTS = {".mp3", ".m4a", ".aac", ".ogg", ".wav", ".flac", ".opus"}
UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")

DATA_DIR.mkdir(parents=True, exist_ok=True)
PROGRESS_FILE = DATA_DIR / "progress.json"
COOKIE_FILE = DATA_DIR / "cookie.json"

# qrId -> (created_monotonic, {cookie_name: cookie_val})
_QR_SESSIONS: Dict[str, tuple] = {}
# trackId -> (expire_monotonic, {"url": str, "title": str, "duration": int})
_TRACK_CACHE: Dict[str, tuple] = {}
_TRACK_CACHE_TTL = 1800.0
_TRACK_CACHE_MAX = 500

_ALLOW_NON_LAN = os.environ.get("R1_ALLOW_NON_LAN", "0").strip() == "1"
_LAN_ORIGIN_RE = (
    r"^https?://(localhost|127\.\d+\.\d+\.\d+|10\.\d+\.\d+\.\d+|"
    r"172\.(1[6-9]|2\d|3[01])\.\d+\.\d+|192\.168\.\d+\.\d+|"
    r"169\.254\.\d+\.\d+|\[::1\]|\[f[cd][0-9a-fA-F:]*\]|"
    r"\[fe[89abAB][0-9a-fA-F:]*\]|[A-Za-z0-9-]+\.local)(:\d+)?$"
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
        if u.scheme not in ("http", "https"):
            return False
        host = (u.hostname or "").lower()
    except Exception:
        return False
    return host == "localhost" or host.endswith(".local") or _is_lan_ip(host)


app = FastAPI(title="R1 Ximalaya Audiobook Service")


@app.middleware("http")
async def _lan_only_guard(request: Request, call_next):
    if not _ALLOW_NON_LAN:
        peer = request.client.host if request.client else ""
        if not _is_lan_ip(peer):
            return JSONResponse({"error": "LAN access only"}, status_code=403)
        xff = request.headers.get("x-forwarded-for", "")
        if xff and any(p.strip() and not _is_lan_ip(p) for p in xff.split(",")):
            return JSONResponse({"error": "LAN access only"}, status_code=403)
        origin = request.headers.get("origin", "")
        if origin and not _is_lan_origin(origin):
            return JSONResponse({"error": "LAN origin only"}, status_code=403)
    return await call_next(request)


app.add_middleware(
    CORSMiddleware,
    allow_origin_regex=_LAN_ORIGIN_RE if not _ALLOW_NON_LAN else r".*",
    allow_methods=["*"],
    allow_headers=["*"],
)


def _clean_text(s: Any) -> str:
    if s is None:
        return ""
    txt = html.unescape(str(s))
    return re.sub(r"<[^>]+>", "", txt).strip()


def _load_cookie_info() -> Dict[str, Any]:
    if COOKIE_FILE.exists():
        try:
            d = json.loads(COOKIE_FILE.read_text("utf-8"))
            if isinstance(d, dict) and str(d.get("cookie") or "").strip():
                return d
        except Exception:
            pass
    if XMLY_COOKIE:
        return {"cookie": XMLY_COOKIE, "uid": "", "nick": "", "source": "env"}
    return {"cookie": "", "uid": "", "nick": "", "source": ""}


def _save_cookie_info(cookie: str, uid: str = "", nick: str = "", source: str = "qr") -> None:
    tmp = DATA_DIR / "cookie.json.tmp"
    payload = {
        "cookie": cookie.strip(),
        "uid": str(uid or "").strip(),
        "nick": str(nick or "").strip(),
        "source": source if cookie.strip() else "",
        "ts": int(time.time()),
    }
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2), "utf-8")
    tmp.replace(COOKIE_FILE)
    _TRACK_CACHE.clear()


def _get_active_cookie() -> str:
    return str(_load_cookie_info().get("cookie") or "").strip()


def _xmly_headers(referer: str = "https://www.ximalaya.com/") -> Dict[str, str]:
    h = {"User-Agent": UA, "Referer": referer}
    c = _get_active_cookie()
    if c:
        h["Cookie"] = c
    return h


def _public_base(request: Request) -> str:
    scheme = request.headers.get("x-forwarded-proto") or request.url.scheme or "http"
    host = request.headers.get("x-forwarded-host") or request.headers.get("host") or request.url.netloc
    return f"{scheme}://{host}".rstrip("/")


def _load_progress() -> Dict[str, Any]:
    if not PROGRESS_FILE.exists():
        return {}
    try:
        return json.loads(PROGRESS_FILE.read_text("utf-8"))
    except Exception:
        return {}


def _save_progress(data: Dict[str, Any]) -> None:
    tmp = DATA_DIR / "progress.json.tmp"
    tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2), "utf-8")
    tmp.replace(PROGRESS_FILE)


def _natural_key(s: str):
    return [int(c) if c.isdigit() else c.lower() for c in re.split(r"(\d+)", s)]


def _local_book_id(rel_path: str) -> str:
    return "local_" + hashlib.sha1(rel_path.encode("utf-8")).hexdigest()[:12]


def _scan_local_books() -> List[Dict[str, Any]]:
    if not AUDIOBOOKS_DIR.exists() or not AUDIOBOOKS_DIR.is_dir():
        return []
    out = []
    for entry in sorted(AUDIOBOOKS_DIR.iterdir(), key=lambda p: _natural_key(p.name)):
        if not entry.is_dir() or entry.name.startswith("."):
            continue
        tracks = [
            f for f in entry.rglob("*")
            if f.is_file() and f.suffix.lower() in AUDIO_EXTS and not f.name.startswith(".")
        ]
        if not tracks:
            continue
        rel = entry.relative_to(AUDIOBOOKS_DIR).as_posix()
        out.append({
            "id": _local_book_id(rel),
            "albumId": _local_book_id(rel),
            "rel": rel,
            "title": entry.name,
            "name": entry.name,
            "author": "本地有声书库",
            "narrator": "NAS",
            "tracks": len(tracks),
            "kind": "local",
        })
    return out


async def _resolve_track_url(track_id: str) -> Optional[str]:
    now = time.monotonic()
    cached = _TRACK_CACHE.get(track_id)
    if cached and now < cached[0]:
        return cached[1]

    url = f"https://m.ximalaya.com/tracks/{track_id}.json"
    async with httpx.AsyncClient(timeout=12.0, follow_redirects=True) as client:
        resp = await client.get(url, headers=_xmly_headers("https://m.ximalaya.com/"))
        if resp.status_code == 200:
            data = resp.json()
            play = (
                data.get("play_path_64")
                or data.get("play_path")
                or data.get("play_path_aacv224")
                or data.get("play_path_aacv164")
                or data.get("play_path_32")
                or ""
            ).strip()
            if play:
                if len(_TRACK_CACHE) >= _TRACK_CACHE_MAX:
                    _TRACK_CACHE.pop(next(iter(_TRACK_CACHE)), None)
                _TRACK_CACHE[track_id] = (now + _TRACK_CACHE_TTL, play)
                return play

        # 带 Cookie 时尝试新版音频接口作为备胎
        if _get_active_cookie():
            r2 = await client.get(
                f"https://www.ximalaya.com/revision/play/v1/audio?id={track_id}&ptype=1",
                headers=_xmly_headers(),
            )
            if r2.status_code == 200:
                d2 = (r2.json().get("data") or {})
                play2 = (d2.get("src") or "").strip()
                if play2:
                    _TRACK_CACHE[track_id] = (now + _TRACK_CACHE_TTL, play2)
                    return play2
    return None


@app.get("/api/ab/search")
async def ab_search(q: str = Query(..., min_length=1), n: int = Query(20, ge=1, le=50)):
    kw = q.strip()
    url = "https://searchwsa.ximalaya.com/front/v1"
    params = {
        "appid": "0",
        "core": "album",
        "device": "android",
        "kw": kw,
        "live": "true",
        "page": "1",
        "rows": str(n),
    }
    try:
        async with httpx.AsyncClient(timeout=12.0, follow_redirects=True) as client:
            resp = await client.get(url, params=params, headers=_xmly_headers())
            resp.raise_for_status()
            raw = resp.json()
    except Exception as e:
        log.warning("ab/search failed kw=%r: %s", kw, e)
        return JSONResponse({"books": [], "error": str(e)}, status_code=502)

    docs = ((raw.get("response") or {}).get("docs")) or []
    books = []
    for d in docs[:n]:
        aid = str(d.get("id") or d.get("albumId") or "").strip()
        if not aid:
            continue
        title = _clean_text(d.get("title"))
        author = _clean_text(d.get("nickname") or d.get("anchorName") or "喜马拉雅")
        cover = str(d.get("cover_path") or d.get("coverPath") or "").strip()
        if cover.startswith("//"):
            cover = "https:" + cover
        books.append({
            "id": aid,
            "albumId": aid,
            "title": title,
            "name": title,
            "author": author,
            "narrator": author,
            "cover": cover,
            "tracks": int(d.get("tracks") or 0),
            "isPaid": bool(d.get("is_paid") or d.get("isPaid")),
        })
    return {"books": books, "count": len(books)}


@app.get("/api/ab/episodes")
async def ab_episodes(
    request: Request,
    albumId: str = Query(..., min_length=1),
    page: int = Query(1, ge=1),
    size: int = Query(30, ge=1, le=200),
    sort: int = Query(0, ge=0, le=1),
):
    aid = albumId.strip()
    base = _public_base(request)
    items: List[Dict[str, Any]] = []
    total = 0
    max_page = page
    book_name = ""
    narrator = ""
    last_err: Optional[Exception] = None

    async with httpx.AsyncClient(timeout=12.0, follow_redirects=True) as client:
        # 1) 有登录态时优先走 web 完整分页列表
        if _get_active_cookie():
            try:
                r_pc = await client.get(
                    "https://www.ximalaya.com/revision/album/v1/getTracksList",
                    params={
                        "albumId": aid,
                        "pageNum": str(page),
                        "pageSize": str(size),
                        "sort": str(sort),
                    },
                    headers=_xmly_headers(f"https://www.ximalaya.com/album/{aid}"),
                )
                r_pc.raise_for_status()
                j_pc = r_pc.json()
                d_pc = j_pc.get("data") or {}
                if j_pc.get("ret") == 200 and d_pc.get("tracks"):
                    items = d_pc.get("tracks") or []
                    total = int(d_pc.get("trackTotalCount") or len(items))
                    max_page = max(page, (total + size - 1) // size)
            except Exception as e:
                last_err = e

        # 2) 兼容尝试 mobile/v1/album/track
        if not items:
            ts = int(time.time() * 1000)
            url = f"https://mobile.ximalaya.com/mobile/v1/album/track/ts-{ts}"
            params = {
                "albumId": aid,
                "device": "android",
                "pageId": str(page),
                "pageSize": str(size),
                "isAsc": "false" if sort == 1 else "true",
            }
            try:
                resp = await client.get(url, params=params, headers=_xmly_headers("https://m.ximalaya.com/"))
                resp.raise_for_status()
                raw = resp.json()
                data = raw.get("data") or {}
                if raw.get("ret") == 0 and data.get("list"):
                    items = data.get("list") or []
                    total = int(data.get("totalCount") or len(items))
                    max_page = int(data.get("maxPageId") or page)
            except Exception as e:
                last_err = e

        # 3) mobile/v1 下线 (ret=924) 时回退至免登录免 webtk 的 revision/play/v1/show（每侧最多 50 集）
        if not items and page <= 1:
            try:
                show_size = max(1, min(size, 50))
                r_show = await client.get(
                    "https://www.ximalaya.com/revision/play/v1/show",
                    params={
                        "id": aid,
                        "sort": str(sort),
                        "size": str(show_size),
                        "ptype": "0",
                    },
                    headers=_xmly_headers(f"https://www.ximalaya.com/album/{aid}"),
                )
                r_show.raise_for_status()
                j_show = r_show.json()
                d_show = j_show.get("data") or {}
                if j_show.get("ret") == 200 and d_show.get("tracksAudioPlay"):
                    items = d_show.get("tracksAudioPlay") or []
                    total = len(items)
                    max_page = 1
            except Exception as e:
                last_err = e

    if not items and last_err is not None:
        log.warning("ab/episodes failed albumId=%s: %s", aid, last_err)
        return JSONResponse({"episodes": [], "error": str(last_err)}, status_code=502)

    episodes = []
    for idx, it in enumerate(items):
        tid = str(it.get("trackId") or it.get("id") or "").strip()
        if not tid:
            continue
        if not book_name:
            book_name = _clean_text(it.get("albumTitle") or it.get("albumName"))
        if not narrator:
            narrator = _clean_text(it.get("nickname") or it.get("anchorName"))
        if PROXY_AUDIO:
            play_url = f"{base}/api/ab/stream?trackId={quote(tid)}"
        else:
            play_url = await _resolve_track_url(tid) or f"{base}/api/ab/stream?trackId={quote(tid)}"
        raw_index = it.get("index")
        ep_index = (int(raw_index) - 1) if raw_index is not None else ((page - 1) * size + idx)
        episodes.append({
            "id": tid,
            "trackId": tid,
            "title": _clean_text(it.get("title") or it.get("trackName") or f"第 {idx + 1} 集"),
            "url": play_url,
            "playUrl": play_url,
            "duration": int(it.get("duration") or 0),
            "dur": int(it.get("duration") or 0),
            "index": max(0, ep_index),
            "isPaid": bool(it.get("isPaid")),
        })

    return {
        "albumId": aid,
        "book": book_name,
        "narrator": narrator,
        "total": total,
        "page": page,
        "size": size,
        "sort": sort,
        "hasMore": page < max_page,
        "episodes": episodes,
    }


@app.api_route("/api/ab/stream", methods=["GET", "HEAD"])
async def ab_stream(request: Request, trackId: str = Query(..., min_length=1)):
    tid = trackId.strip()
    upstream = await _resolve_track_url(tid)
    if not upstream:
        return JSONResponse({"error": f"track {tid} unavailable"}, status_code=404)

    req_headers = {"User-Agent": UA}
    rng = request.headers.get("range")
    if rng:
        req_headers["Range"] = rng

    client = httpx.AsyncClient(timeout=httpx.Timeout(30.0, connect=8.0), follow_redirects=True)
    req = client.build_request(request.method, upstream, headers=req_headers)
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
        media_type=resp.headers.get("content-type", "audio/mp4"),
    )


@app.get("/api/abl/books")
async def abl_books(q: str = Query("")):
    off = not AUDIOBOOKS_DIR.exists()
    books = _scan_local_books()
    kw = q.strip().lower()
    if kw:
        books = [b for b in books if kw in b["title"].lower()]
    return {
        "off": off,
        "dir": str(AUDIOBOOKS_DIR),
        "at": int(time.time()),
        "books": books,
    }


@app.get("/api/abl/eps")
async def abl_eps(
    request: Request,
    id: str = Query(..., min_length=1),
    page: int = Query(1, ge=1),
    size: int = Query(100, ge=1, le=500),
):
    target = None
    for b in _scan_local_books():
        if b["id"] == id or b["rel"] == id or b["title"] == id:
            target = b
            break
    if target is None:
        return JSONResponse({"episodes": [], "error": "book not found"}, status_code=404)

    book_dir = AUDIOBOOKS_DIR / target["rel"]
    files = sorted(
        [f for f in book_dir.rglob("*") if f.is_file() and f.suffix.lower() in AUDIO_EXTS and not f.name.startswith(".")],
        key=lambda p: _natural_key(p.relative_to(book_dir).as_posix()),
    )
    total = len(files)
    start = (page - 1) * size
    slice_files = files[start:start + size]
    base = _public_base(request)

    episodes = []
    for i, fp in enumerate(slice_files):
        rel_file = fp.relative_to(AUDIOBOOKS_DIR).as_posix()
        u = f"{base}/api/abl/stream?file={quote(rel_file)}"
        episodes.append({
            "id": str(start + i + 1),
            "title": fp.stem,
            "url": u,
            "playUrl": u,
            "index": start + i,
        })

    prog = _load_progress().get(target["id"], {})
    return {
        "id": target["id"],
        "name": target["title"],
        "title": target["title"],
        "kind": "local",
        "total": total,
        "page": page,
        "hasMore": start + size < total,
        "lastEp": int(prog.get("ep", 0)),
        "lastPos": int(prog.get("pos", 0)),
        "lastTitle": str(prog.get("title", "")),
        "episodes": episodes,
        "subs": [],
    }


@app.api_route("/api/abl/stream", methods=["GET", "HEAD"])
async def abl_stream(file: str = Query(..., min_length=1)):
    rel = unquote(file).lstrip("/")
    target = (AUDIOBOOKS_DIR / rel).resolve()
    root = AUDIOBOOKS_DIR.resolve()
    if root not in target.parents or not target.is_file():
        return JSONResponse({"error": "file not found"}, status_code=404)
    return FileResponse(path=str(target))


@app.get("/api/abl/pos")
async def abl_pos(id: str = Query(...), ep: int = Query(0), pos: int = Query(0), title: str = Query("")):
    prog = _load_progress()
    prog[id] = {"id": id, "ep": ep, "pos": pos, "title": title, "ts": int(time.time())}
    prog["_latest"] = prog[id]
    _save_progress(prog)
    return {"ok": True, "saved": prog[id]}


@app.get("/api/ab/resume")
async def ab_resume():
    prog = _load_progress()
    return {"ok": True, "latest": prog.get("_latest")}


@app.get("/api/ab/qr/get")
async def ab_qr_get():
    url = "https://passport.ximalaya.com/web/qrCode/gen?level=L"
    try:
        async with httpx.AsyncClient(timeout=10.0, follow_redirects=True) as client:
            resp = await client.get(url, headers={"User-Agent": UA, "Referer": "https://www.ximalaya.com/"})
            resp.raise_for_status()
            data = resp.json()
    except Exception as e:
        log.warning("ab/qr/get failed: %s", e)
        return JSONResponse({"ok": False, "error": str(e)}, status_code=502)

    qr_id = str(data.get("qrId") or "").strip()
    img = str(data.get("img") or "").strip()
    if data.get("ret") != 0 or not qr_id or not img:
        return JSONResponse(
            {"ok": False, "ret": data.get("ret"), "msg": data.get("msg") or "生成喜马拉雅二维码失败"},
            status_code=502,
        )

    now = time.monotonic()
    for k in [k for k, v in _QR_SESSIONS.items() if now - v[0] > 600]:
        _QR_SESSIONS.pop(k, None)
    _QR_SESSIONS[qr_id] = (now, dict(resp.cookies))
    return {"ok": True, "key": qr_id, "qrId": qr_id, "qr_base64": img}


@app.get("/api/ab/qr/state")
async def ab_qr_state(key: str = Query(""), qrId: str = Query("")):
    qid = (key or qrId).strip()
    if not qid:
        return JSONResponse({"ok": False, "state": "error", "msg": "缺少 key/qrId"}, status_code=400)

    sess = _QR_SESSIONS.get(qid)
    jar: Dict[str, str] = dict(sess[1]) if sess else {}
    ts = int(time.time() * 1000)
    url = f"https://passport.ximalaya.com/web/qrCode/check/{quote(qid)}/{ts}"
    try:
        async with httpx.AsyncClient(timeout=10.0, follow_redirects=True) as client:
            resp = await client.get(
                url,
                headers={"User-Agent": UA, "Referer": "https://www.ximalaya.com/"},
                cookies=jar,
            )
            resp.raise_for_status()
            data = resp.json()
            for ck, cv in resp.cookies.items():
                jar[ck] = cv
            if qid in _QR_SESSIONS:
                _QR_SESSIONS[qid] = (_QR_SESSIONS[qid][0], jar)

            ret = data.get("ret")
            msg = str(data.get("msg") or "").strip()
            has_token = any("token" in k.lower() for k in jar.keys())
            if ret == 0 and has_token:
                cookie_str = "; ".join(f"{k}={v}" for k, v in jar.items())
                uid = ""
                nick = ""
                tok = jar.get("1&_token", "")
                if "&" in tok:
                    uid = tok.split("&", 1)[0]
                try:
                    uinfo = await client.get(
                        "https://www.ximalaya.com/revision/my/getCurrentUserInfo",
                        headers={"User-Agent": UA, "Referer": "https://www.ximalaya.com/", "Cookie": cookie_str},
                    )
                    if uinfo.status_code == 200:
                        ud = uinfo.json().get("data") or {}
                        if isinstance(ud, dict):
                            uid = str(ud.get("uid") or uid).strip()
                            nick = str(ud.get("nickName") or ud.get("nickname") or "").strip()
                except Exception:
                    pass
                _save_cookie_info(cookie_str, uid=uid, nick=nick, source="qr")
                _QR_SESSIONS.pop(qid, None)
                return {"ok": True, "state": "ok", "uid": uid, "nick": nick, "cookie": cookie_str}

            if ret == 32000:
                return {"ok": True, "state": "pending", "ret": ret, "msg": msg or "等待扫码"}
            if ret == 32002 or (ret == 0 and data.get("status") == 1):
                return {"ok": True, "state": "scanned", "ret": ret, "msg": msg or "已扫码，请在手机确认"}
            return {"ok": True, "state": "expired", "ret": ret, "msg": msg or "二维码已失效"}
    except Exception as e:
        log.warning("ab/qr/state failed qid=%s: %s", qid, e)
        return {"ok": True, "state": "pending", "msg": str(e)}


@app.get("/api/ab/auth/status")
async def ab_auth_status():
    info = _load_cookie_info()
    has = bool(str(info.get("cookie") or "").strip())
    return {
        "ok": True,
        "logged": has,
        "hasCookie": has,
        "uid": str(info.get("uid") or ""),
        "nick": str(info.get("nick") or ""),
        "source": str(info.get("source") or ""),
    }


@app.api_route("/api/ab/auth/logout", methods=["GET", "POST"])
async def ab_auth_logout():
    _save_cookie_info("", uid="", nick="", source="")
    return {"ok": True, "logged": False}


@app.get("/health")
async def health():
    return {
        "ok": True,
        "service": "r1-ximalaya",
        "proxy_audio": PROXY_AUDIO,
        "local_books": len(_scan_local_books()),
        "logged": bool(_get_active_cookie()),
    }
