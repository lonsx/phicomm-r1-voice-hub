"""R1 酷我音乐增强代理服务（搜索 + 认证高音质解析 + QQ/微信双通道扫码 + 榜单/逐字歌词 + HTTP Range 流媒体代理）。

参考 guohuiyuan/go-music-api (music-lib/kuwo) 与酷我公开 Web/Mobi 接口规范实现；
支持扫码登录本人酷我账号并持久化 Cookie 至 /data/cookie.json，登录后携权解析账号授权曲目与高码率音频流。

端点：
  GET  /health
  GET  /search?q=<kw>&limit=20         (兼容 /cloudsearch, /kuwo/search)
  GET  /url?id=<rid>&br=320kmp3        (兼容 /song/url, /kuwo/url)
  GET|HEAD /stream?id=<rid>&br=320kmp3
  GET  /toplist?id=16&limit=30
  GET  /lyric?id=<rid>
  GET  /login/qr/qq  |  /login/qr/wx  |  /login/qr/get?type=qq|wx
  GET  /login/qr/state?key=<k>
  GET  /auth/status  |  POST /auth/logout  |  POST /auth/cookie
"""
import ast
import base64
import html
import ipaddress
import json
import logging
import os
import re
import time
import uuid as uuidlib
import zlib
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import parse_qs, quote, urljoin, urlparse

import httpx
from fastapi import Body, FastAPI, Query, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse, Response, StreamingResponse

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("r1-kuwo-api")

DEFAULT_BR = os.environ.get("KUWO_DEFAULT_BR", "320kmp3")
PROXY_AUDIO = os.environ.get("PROXY_AUDIO", "1") == "1"
DATA_DIR = Path(os.environ.get("DATA_DIR", "/data"))
COOKIE_FILE = DATA_DIR / "cookie.json"
ENV_COOKIE = os.environ.get("KUWO_COOKIE", "").strip()

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36")

QQ_QR_PAGE_URL = "https://xui.ptlogin2.qq.com/cgi-bin/xlogin"
QQ_QR_SHOW_URL = "https://ssl.ptlogin2.qq.com/ptqrshow"
QQ_QR_LOGIN_URL = "https://ssl.ptlogin2.qq.com/ptqrlogin"
QQ_OAUTH_JUMP = "https://graph.qq.com/oauth2.0/login_jump"
QQ_OAUTH_AUTH = "https://graph.qq.com/oauth2.0/authorize"
KUWO_QQ_APP_ID = "100243533"
KUWO_QQ_CALLBACK = "http://i.kuwo.cn/US/platform/qq.jsp?f=web&callbackUrl=https%3A%2F%2Fwww.kuwo.cn%2Fcallback"

KUWO_WX_APP_ID = "wx41c1275bb3e28427"
KUWO_WX_CALLBACK = "http://i.kuwo.cn/US/platform/WeixinCallback.jsp?f=web&callbackUrl=https%3A%2F%2Fwww.kuwo.cn%2Fcallback"
WX_CONNECT_URL = "https://open.weixin.qq.com/connect/qrconnect"
WX_POLL_URL = "https://lp.open.weixin.qq.com/connect/l/qrconnect"

_URL_CACHE: Dict[str, Tuple[float, Dict[str, Any]]] = {}
_URL_CACHE_TTL = 900.0
_QR_SESSIONS: Dict[str, Dict[str, Any]] = {}
_QR_TTL = 300.0
_AUTH_STATE: Dict[str, Any] = {"cookie": "", "uid": "", "nick": "", "vip": False}

_SHARED_HTTP: Optional[httpx.AsyncClient] = None
_ALLOW_NON_LAN = os.environ.get("R1_ALLOW_NON_LAN", "0").strip() == "1"
_LAN_ORIGIN_RE = (
    r"^https?://(localhost|127\.\d+\.\d+\.\d+|10\.\d+\.\d+\.\d+|"
    r"172\.(1[6-9]|2\d|3[01])\.\d+\.\d+|192\.168\.\d+\.\d+|"
    r"169\.254\.\d+\.\d+|\[::1\]|\[f[cd][0-9a-fA-F:]*\]|"
    r"\[fe[89abAB][0-9a-fA-F:]*\]|[A-Za-z0-9-]+\.local)(:\d+)?$"
)


def _get_http() -> httpx.AsyncClient:
    global _SHARED_HTTP
    if _SHARED_HTTP is None or _SHARED_HTTP.is_closed:
        _SHARED_HTTP = httpx.AsyncClient(
            timeout=httpx.Timeout(12.0, connect=6.0),
            limits=httpx.Limits(max_connections=32, max_keepalive_connections=16),
            follow_redirects=True,
        )
    return _SHARED_HTTP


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


@asynccontextmanager
async def _lifespan(_app: FastAPI):
    yield
    global _SHARED_HTTP
    if _SHARED_HTTP is not None and not _SHARED_HTTP.is_closed:
        await _SHARED_HTTP.aclose()
    _SHARED_HTTP = None


app = FastAPI(title="R1 Kuwo Music API", lifespan=_lifespan)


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


def parse_kuwo_cookie(raw: str) -> Dict[str, str]:
    """解析 JSON 凭证或 HTTP Cookie 字符串为键值对。"""
    s = (raw or "").strip()
    if not s:
        return {}
    out: Dict[str, str] = {}
    if s.startswith("{"):
        try:
            obj = json.loads(s)
            if isinstance(obj, dict):
                raw_ck = obj.get("raw_cookie") or obj.get("cookie")
                if isinstance(raw_ck, str) and raw_ck.strip():
                    out.update(parse_kuwo_cookie(raw_ck))
                for k, v in obj.items():
                    if k in ("raw_cookie", "cookie") or v is None:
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
    if out.get("userid") and not out.get("uid"):
        out["uid"] = out["userid"]
    if out.get("uid") and not out.get("userid"):
        out["userid"] = out["uid"]
    if out.get("websig") and not out.get("sid"):
        out["sid"] = out["websig"]
    return out


def format_cookie_header(ck: Dict[str, str]) -> str:
    skip = {"raw_cookie", "cookie", "os", "appver", "nick"}
    return "; ".join(f"{k}={v}" for k, v in ck.items() if k and v and k not in skip)


def _load_persisted_auth() -> None:
    if COOKIE_FILE.exists():
        try:
            obj = json.loads(COOKIE_FILE.read_text(encoding="utf-8"))
            if isinstance(obj, dict) and obj.get("cookie"):
                _AUTH_STATE.update({
                    "cookie": str(obj.get("cookie") or ""),
                    "uid": str(obj.get("uid") or ""),
                    "nick": str(obj.get("nick") or ""),
                    "vip": bool(obj.get("vip", False)),
                })
                return
        except Exception as exc:
            log.warning("load cookie.json failed: %s", exc)
    if ENV_COOKIE:
        parsed = parse_kuwo_cookie(ENV_COOKIE)
        hdr = format_cookie_header(parsed)
        if hdr:
            _AUTH_STATE.update({
                "cookie": hdr,
                "uid": parsed.get("userid") or parsed.get("uid") or "",
                "nick": parsed.get("uname") or parsed.get("nick") or "",
                "vip": False,
            })


def _save_persisted_auth(cookie: str, uid: str, nick: str, vip: bool = False) -> None:
    _AUTH_STATE.update({"cookie": cookie, "uid": uid, "nick": nick, "vip": vip})
    _URL_CACHE.clear()
    try:
        DATA_DIR.mkdir(parents=True, exist_ok=True)
        tmp = COOKIE_FILE.with_name(f".{COOKIE_FILE.name}.{os.getpid()}.tmp")
        tmp.write_text(
            json.dumps(
                {"cookie": cookie, "uid": uid, "nick": nick, "vip": vip, "updated_at": int(time.time())},
                ensure_ascii=False,
                indent=2,
            ),
            encoding="utf-8",
        )
        try:
            os.chmod(tmp, 0o600)
        except OSError:
            pass
        tmp.replace(COOKIE_FILE)
    except Exception as exc:
        log.warning("save cookie.json failed: %s", exc)


def _clear_persisted_auth() -> None:
    _AUTH_STATE.update({"cookie": "", "uid": "", "nick": "", "vip": False})
    _URL_CACHE.clear()
    try:
        if COOKIE_FILE.exists():
            COOKIE_FILE.unlink()
    except Exception as exc:
        log.warning("remove cookie.json failed: %s", exc)


_load_persisted_auth()


def _cookie_for_request(request: Request) -> Dict[str, str]:
    hdr = request.headers.get("cookie", "").strip()
    parsed = parse_kuwo_cookie(hdr)
    # 忽略 DockerAuthAgent 探测占位 Cookie (os=android; appver=1.0.0)
    has_real = any(k in parsed for k in ("userid", "uid", "websig", "sid", "p_skey", "skey", "t3", "lt"))
    if has_real:
        return parsed
    if _AUTH_STATE.get("cookie"):
        return parse_kuwo_cookie(_AUTH_STATE["cookie"])
    return parse_kuwo_cookie(ENV_COOKIE) if ENV_COOKIE else {}


def _cleanup_qr() -> None:
    now = time.monotonic()
    stale = [k for k, v in _QR_SESSIONS.items() if now - v.get("created", 0) > _QR_TTL]
    for k in stale:
        _QR_SESSIONS.pop(k, None)


def _hash33(s: str, init: int = 0) -> int:
    h = init
    for ch in s:
        h = (h + (h << 5) + ord(ch)) & 0x7FFFFFFF
    return h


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
    try:
        obj = ast.literal_eval(txt)
        return obj if isinstance(obj, dict) else {}
    except Exception:
        return {}


def _public_base(request: Request) -> str:
    scheme = request.headers.get("x-forwarded-proto") or request.url.scheme or "http"
    host = request.headers.get("x-forwarded-host") or request.headers.get("host") or request.url.netloc
    return f"{scheme}://{host}".rstrip("/")


def decode_kuwo_new_lyric(buf: bytes) -> str:
    """解码 newer/newlyric.lrc 响应（参考 guohuiyuan/music-lib: XOR 'yeelion' + zlib + GB18030）。"""
    if not buf.startswith(b"tp=content"):
        return ""
    sep = buf.find(b"\r\n\r\n")
    if sep < 0:
        return ""
    try:
        plain = zlib.decompress(buf[sep + 4:])
    except Exception:
        return ""
    try:
        raw_b64 = "".join(plain.decode("ascii", "ignore").split())
        enc = base64.b64decode(raw_b64)
        key = b"yeelion"
        dec = bytes(b ^ key[i % len(key)] for i, b in enumerate(enc))
        text = dec.decode("gb18030", "replace")
    except Exception:
        text = plain.decode("gb18030", "replace")
    # 清理 <offset,dur> 逐字标签保留标准 LRC 行
    lines = []
    for line in text.splitlines():
        s = line.strip()
        if not s:
            continue
        cleaned = re.sub(r"<-?\d+,-?\d+>", "", s)
        if cleaned:
            lines.append(cleaned)
    return "\n".join(lines)


def _encode_new_lyric_param(rid: str) -> str:
    raw = f"user=12345,web,web,web&requester=localhost&req=1&rid=MUSIC_{rid}&lrcx=1".encode("utf-8")
    key = b"yeelion"
    xored = bytes(b ^ key[i % len(key)] for i, b in enumerate(raw))
    return base64.b64encode(xored).decode("ascii")


async def _resolve_kuwo_url(rid: str, br: str = "", ck: Optional[Dict[str, str]] = None) -> Optional[Dict[str, Any]]:
    clean_id = _clean_rid(rid)
    ck = ck or {}
    uid = (ck.get("userid") or ck.get("uid") or "").strip()
    sid = (ck.get("websig") or ck.get("sid") or "").strip()
    ck_hdr = format_cookie_header(ck)

    key = f"{uid or 'anon'}:{clean_id}:{br or DEFAULT_BR}"
    now = time.monotonic()
    cached = _URL_CACHE.get(key)
    if cached and now < cached[0]:
        return cached[1]

    candidates: List[str] = []
    if br.strip():
        candidates.append(br.strip())
    for b in (DEFAULT_BR, "320kmp3", "192kmp3", "128kmp3", "flac", "2000kflac"):
        if b not in candidates:
            candidates.append(b)

    headers: Dict[str, str] = {"User-Agent": UA}
    if ck_hdr:
        headers["Cookie"] = ck_hdr

    user_param = uid if (uid and uid != "0") else f"C_APK_guanwang_{int(time.time() * 1000)}"
    client = _get_http()
    if True:
        # 1) 主路径：mobi.kuwo.cn/mobi.s（携用户 Cookie + uid/sid 解析高码率/会员权限曲目）
        for b in candidates:
            params: Dict[str, str] = {
                "f": "web",
                "source": "kwplayercar_ar_6.0.0.9_B_jiakong_vh.apk",
                "from": "PC",
                "type": "convert_url_with_sign",
                "br": b,
                "rid": clean_id,
                "user": user_param,
            }
            if uid and uid != "0":
                params["uid"] = uid
            if sid:
                params["sid"] = sid
            try:
                r = await client.get("https://mobi.kuwo.cn/mobi.s", params=params, headers=headers)
                if r.status_code == 200:
                    j = r.json()
                    data = j.get("data") or {}
                    play = str(data.get("url") or "").strip()
                    if play.startswith("http"):
                        res = {
                            "url": play,
                            "br": b,
                            "bitrate": data.get("bitrate") or 0,
                            "format": str(data.get("format") or ""),
                        }
                        if len(_URL_CACHE) > 500:
                            _URL_CACHE.clear()
                        _URL_CACHE[key] = (now + _URL_CACHE_TTL, res)
                        return res
            except Exception as exc:
                log.warning("kuwo mobi.s failed id=%s br=%s: %s", clean_id, b, exc)

        # 2) 降级路径：antiserver.kuwo.cn/anti.s（透传 Cookie）
        for b in candidates[:4]:
            u = f"http://antiserver.kuwo.cn/anti.s?rid=MUSIC_{quote(clean_id)}&response=url&type=convert_url3&br={quote(b)}"
            try:
                r = await client.get(u, headers=headers)
                if r.status_code != 200:
                    continue
                j = r.json()
                play = str(j.get("url") or "").strip()
                if play.startswith("http"):
                    res = {"url": play, "br": b, "bitrate": 0, "format": ""}
                    if len(_URL_CACHE) > 500:
                        _URL_CACHE.clear()
                    _URL_CACHE[key] = (now + _URL_CACHE_TTL, res)
                    return res
            except Exception as exc:
                log.warning("kuwo anti.s failed id=%s br=%s: %s", clean_id, b, exc)
    return None


def _normalize_search_items(raw_list: List[Dict[str, Any]], base: str, limit: int) -> List[Dict[str, Any]]:
    songs: List[Dict[str, Any]] = []
    for item in raw_list[:limit]:
        rid = _clean_rid(item.get("MUSICRID") or item.get("DC_TARGETID") or item.get("rid") or item.get("id") or "")
        if not rid:
            continue
        title = html.unescape(str(item.get("SONGNAME") or item.get("NAME") or item.get("name") or "")).strip()
        artist = html.unescape(str(item.get("ARTIST") or item.get("artist") or "")).strip()
        album = html.unescape(str(item.get("ALBUM") or item.get("album") or "")).strip()
        try:
            dur = int(item.get("DURATION") or item.get("duration") or 0)
        except Exception:
            dur = 0
        pic = str(item.get("hts_MVPIC") or item.get("MVPIC") or item.get("pic") or "").strip()
        if pic and not pic.startswith("http"):
            pic = "https://img1.kuwo.cn/star/albumcover/" + pic.lstrip("/")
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
    return songs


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
    ck_hdr = format_cookie_header(_cookie_for_request(request))
    hdrs: Dict[str, str] = {"User-Agent": UA}
    if ck_hdr:
        hdrs["Cookie"] = ck_hdr

    raw_list: List[Dict[str, Any]] = []
    client = _get_http()
    if True:
        # 1) 主搜：www.kuwo.cn/search/searchMusicBykeyWord（走 HTTPS 防止明文 Cookie 泄露）
        try:
            r = await client.get(
                "https://www.kuwo.cn/search/searchMusicBykeyWord",
                params={
                    "vipver": "1",
                    "client": "kt",
                    "ft": "music",
                    "cluster": "0",
                    "strategy": "2012",
                    "encoding": "utf8",
                    "rformat": "json",
                    "mobi": "1",
                    "issubtitle": "1",
                    "show_copyright_off": "1",
                    "pn": str(page),
                    "rn": str(limit),
                    "all": kw,
                },
                headers=hdrs,
            )
            if r.status_code == 200:
                data = _parse_kuwo_json(r.text)
                raw_list = data.get("abslist") or []
        except Exception as exc:
            log.warning("kuwo primary search failed kw=%r: %s", kw, exc)

        # 2) 备选：search.kuwo.cn/r.s
        if not raw_list:
            try:
                r = await client.get(
                    "http://search.kuwo.cn/r.s",
                    params={
                        "all": kw,
                        "ft": "music",
                        "itemset": "web_2013",
                        "client": "kt",
                        "pn": str(page),
                        "rn": str(limit),
                        "rformat": "json",
                        "encoding": "utf8",
                        "vipver": "1",
                    },
                    headers=hdrs,
                )
                r.raise_for_status()
                data = _parse_kuwo_json(r.text)
                raw_list = data.get("abslist") or []
            except Exception as exc:
                log.warning("kuwo fallback search failed kw=%r: %s", kw, exc)
                return JSONResponse({"songs": [], "error": str(exc)}, status_code=502)

    base = _public_base(request)
    songs = _normalize_search_items(raw_list, base, limit)
    return {"songs": songs, "count": len(songs)}


@app.get("/toplist")
async def kuwo_toplist(
    request: Request,
    id: str = Query("16"),
    limit: int = Query(30, ge=1, le=100),
):
    top_id = re.sub(r"[^0-9]", "", id) or "16"
    ck_hdr = format_cookie_header(_cookie_for_request(request))
    hdrs: Dict[str, str] = {"User-Agent": UA, "Referer": "http://www.kuwo.cn/rankList"}
    if ck_hdr:
        hdrs["Cookie"] = ck_hdr
    try:
        client = _get_http()
        r = await client.get(
            "http://kbangserver.kuwo.cn/ksong.s",
            params={"from": "pc", "fmt": "json", "pn": "0", "rn": str(limit), "type": "bang", "data": "content", "id": top_id},
            headers=hdrs,
            timeout=10.0,
        )
        r.raise_for_status()
        raw = r.json()
    except Exception as exc:
        return JSONResponse({"songs": [], "error": str(exc)}, status_code=502)

    ml = raw.get("musiclist") or []
    base = _public_base(request)
    songs = _normalize_search_items(ml, base, limit)
    return {"id": top_id, "name": raw.get("name", ""), "songs": songs, "count": len(songs)}


@app.get("/url")
@app.get("/song/url")
@app.get("/kuwo/url")
async def kuwo_url(request: Request, id: str = Query(..., min_length=1), br: str = Query("")):
    rid = _clean_rid(id)
    ck = _cookie_for_request(request)
    resolved = await _resolve_kuwo_url(rid, br, ck)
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
        "bitrate": resolved.get("bitrate", 0),
        "format": resolved.get("format", ""),
    }


@app.api_route("/stream", methods=["GET", "HEAD"])
async def kuwo_stream(request: Request, id: str = Query(..., min_length=1), br: str = Query("")):
    rid = _clean_rid(id)
    ck = _cookie_for_request(request)
    resolved = await _resolve_kuwo_url(rid, br, ck)
    if not resolved:
        return JSONResponse({"error": "song url unavailable"}, status_code=404)

    req_headers = {"User-Agent": UA}
    rng = request.headers.get("range")
    if rng:
        req_headers["Range"] = rng

    client = _get_http()
    req = client.build_request(request.method, resolved["url"], headers=req_headers, timeout=httpx.Timeout(25.0, connect=8.0))
    try:
        resp = await client.send(req, stream=True)
    except Exception as exc:
        return JSONResponse({"error": str(exc)}, status_code=502)

    out_headers = {}
    for hk in ("content-length", "content-range", "accept-ranges"):
        if hk in resp.headers:
            out_headers[hk] = resp.headers[hk]
    out_headers.setdefault("accept-ranges", "bytes")

    if resp.status_code in (403, 404, 410):
        uid = (ck.get("userid") or ck.get("uid") or "").strip()
        _URL_CACHE.pop(f"{uid or 'anon'}:{rid}:{br or DEFAULT_BR}", None)

    if request.method == "HEAD":
        await resp.aclose()
        if "content-type" in resp.headers:
            out_headers["content-type"] = resp.headers["content-type"]
        return Response(status_code=resp.status_code, headers=out_headers)

    from starlette.background import BackgroundTask

    async def _cleanup():
        await resp.aclose()

    async def body_iter():
        try:
            async for chunk in resp.aiter_bytes(65536):
                yield chunk
        finally:
            await _cleanup()

    return StreamingResponse(
        body_iter(),
        status_code=resp.status_code,
        headers=out_headers,
        media_type=resp.headers.get("content-type", "audio/mpeg"),
        background=BackgroundTask(_cleanup),
    )


@app.get("/lyric")
async def kuwo_lyric(id: str = Query(..., min_length=1)):
    rid = _clean_rid(id)
    client = _get_http()
    if True:
        try:
            u = f"https://m.kuwo.cn/newh5/singles/songinfoandlrc?musicId={quote(rid)}&httpsStatus=1"
            r = await client.get(u, headers={"User-Agent": UA, "Referer": "https://m.kuwo.cn/"}, timeout=8.0)
            if r.status_code == 200:
                j = r.json()
                lrc_list = ((j.get("data") or {}).get("lrclist")) or []
                if lrc_list:
                    return j
        except Exception as exc:
            log.warning("kuwo m.kuwo lyric fallback id=%s: %s", rid, exc)

        # Fallback: newlyric.kuwo.cn XOR+zlib 逐字歌词解析
        try:
            nu = f"http://newlyric.kuwo.cn/newlyric.lrc?{_encode_new_lyric_param(rid)}"
            nr = await client.get(nu, headers={"User-Agent": UA})
            if nr.status_code == 200:
                lrc_text = decode_kuwo_new_lyric(nr.content)
                if lrc_text:
                    return {"status": 200, "data": {"lrclist": []}, "lrc": lrc_text}
        except Exception as exc:
            return JSONResponse({"error": str(exc)}, status_code=502)

    return {"status": 200, "data": {"lrclist": []}, "lrc": ""}


# ==================== 官方 QQ / 微信扫码登录与 Cookie 持久化 ====================


async def _follow_kuwo_oauth_callback(client: httpx.AsyncClient, start_url: str, cookies: Dict[str, str]) -> Dict[str, str]:
    """跟随酷我第三方 OAuth 回调跳转链，收集 .kuwo.cn 会话 Cookie。"""
    cur = start_url
    for _ in range(10):
        rr = await client.get(cur, cookies=cookies, headers={"User-Agent": UA, "Referer": "https://www.kuwo.cn/"})
        for c in rr.cookies.jar:
            cookies[c.name] = c.value
        if rr.status_code in (301, 302, 303, 307, 308) and "location" in rr.headers:
            cur = urljoin(cur, rr.headers["location"])
        else:
            break
    return cookies


@app.get("/login/qr/qq")
async def kuwo_qr_qq():
    _cleanup_qr()
    async with httpx.AsyncClient(timeout=15.0, follow_redirects=True) as client:
        await client.get(
            QQ_QR_PAGE_URL,
            params={
                "appid": "716027609",
                "daid": "383",
                "style": "33",
                "login_text": "登录",
                "hide_title_bar": "1",
                "hide_border": "1",
                "target": "self",
                "s_url": QQ_OAUTH_JUMP,
                "pt_3rd_aid": KUWO_QQ_APP_ID,
                "theme": "2",
            },
            headers={"User-Agent": UA},
        )
        r = await client.get(
            QQ_QR_SHOW_URL,
            params={
                "appid": "716027609",
                "e": "2",
                "l": "M",
                "s": "3",
                "d": "72",
                "v": "4",
                "t": f"{time.time():.6f}",
                "daid": "383",
                "pt_3rd_aid": KUWO_QQ_APP_ID,
                "u1": QQ_OAUTH_JUMP,
            },
            headers={"User-Agent": UA, "Referer": "https://xui.ptlogin2.qq.com/"},
        )
        r.raise_for_status()
        jar = {c.name: c.value for c in client.cookies.jar}
        qrsig = jar.get("qrsig", "")
        if not qrsig:
            return JSONResponse({"ok": False, "msg": "missing qrsig"}, status_code=502)
        ident = uuidlib.uuid4().hex
        img_b64 = base64.b64encode(r.content).decode("ascii")
        _QR_SESSIONS[ident] = {
            "kind": "qq",
            "created": time.monotonic(),
            "qrsig": qrsig,
            "login_sig": jar.get("pt_login_sig", ""),
            "cookies": jar,
        }
        return {
            "ok": True,
            "type": "qq",
            "key": ident,
            "qrsig": ident,
            "qr_base64": img_b64,
            "img": f"data:image/png;base64,{img_b64}",
        }


@app.get("/login/qr/wx")
async def kuwo_qr_wx():
    _cleanup_qr()
    state = f"r1kw-{int(time.time() * 1000)}"
    async with httpx.AsyncClient(timeout=15.0, follow_redirects=True) as client:
        r = await client.get(
            WX_CONNECT_URL,
            params={
                "appid": KUWO_WX_APP_ID,
                "redirect_uri": KUWO_WX_CALLBACK,
                "response_type": "code",
                "scope": "snsapi_login",
                "state": state,
            },
            headers={"User-Agent": UA, "Referer": "https://www.kuwo.cn/"},
        )
        r.raise_for_status()
        uuid = ""
        for pat in (
            r"connect/l/qrconnect\?uuid=([A-Za-z0-9_-]+)",
            r'window\.QRLogin\.uuid\s*=\s*"([^"]+)"',
            r"/connect/qrcode/([A-Za-z0-9_-]+)",
        ):
            m = re.search(pat, r.text)
            if m:
                uuid = m.group(1)
                break
        if not uuid:
            return JSONResponse({"ok": False, "msg": "wx qr uuid missing"}, status_code=502)
        img_resp = await client.get(f"https://open.weixin.qq.com/connect/qrcode/{uuid}", headers={"User-Agent": UA})
        img_resp.raise_for_status()
        img_b64 = base64.b64encode(img_resp.content).decode("ascii")
        ident = uuidlib.uuid4().hex
        _QR_SESSIONS[ident] = {"kind": "wx", "created": time.monotonic(), "uuid": uuid, "state": state}
        return {
            "ok": True,
            "type": "wx",
            "key": ident,
            "qrsig": ident,
            "qr_base64": img_b64,
            "img": f"data:image/png;base64,{img_b64}",
        }


@app.get("/login/qr/get")
async def kuwo_qr_get(type: str = Query("qq")):
    if type.strip().lower() in ("wx", "wechat"):
        return await kuwo_qr_wx()
    return await kuwo_qr_qq()


@app.get("/login/qr/state")
async def kuwo_qr_state(key: str = Query("")):
    sess = _QR_SESSIONS.get(key.strip())
    if not sess:
        return {"ok": True, "state": "expired"}

    kind = sess.get("kind")
    if kind == "wx":
        uuid = sess["uuid"]
        async with httpx.AsyncClient(timeout=4.0, follow_redirects=False) as client:
            try:
                r = await client.get(
                    WX_POLL_URL,
                    params={"uuid": uuid, "last": sess.get("last", "408"), "_": str(int(time.time() * 1000))},
                    headers={"User-Agent": UA, "Referer": WX_CONNECT_URL},
                )
            except httpx.TimeoutException:
                return {"ok": True, "state": "pending"}
            mc = re.search(r"wx_errcode\s*=\s*'?([0-9]+)'?", r.text)
            mw = re.search(r"wx_code\s*=\s*[\"']([^\"']*)[\"']", r.text)
            errcode = mc.group(1) if mc else ""
            wx_code = mw.group(1) if mw else ""
            if errcode in ("408", "404"):
                sess["last"] = errcode
            if errcode == "408":
                return {"ok": True, "state": "pending"}
            if errcode == "404":
                return {"ok": True, "state": "scanned"}
            if errcode != "405" or not wx_code:
                _QR_SESSIONS.pop(key, None)
                return {"ok": True, "state": "expired", "msg": r.text[:160]}

            cookies = await _follow_kuwo_oauth_callback(
                client,
                f"{KUWO_WX_CALLBACK}&code={quote(wx_code)}&state={quote(sess.get('state', 'r1'))}",
                {},
            )
            uid = (cookies.get("userid") or cookies.get("uid") or "").strip()
            nick = (cookies.get("uname") or cookies.get("nick") or "").strip()
            ck_hdr = format_cookie_header(cookies)
            if not ck_hdr or not any(cookies.get(k) for k in ("userid", "uid", "websig", "sid", "t3", "lt")):
                _QR_SESSIONS.pop(key.strip(), None)
                return {"ok": False, "state": "error", "msg": "微信授权成功但未返回有效酷我 Cookie"}
            _save_persisted_auth(ck_hdr, uid, nick, vip=False)
            _QR_SESSIONS.pop(key.strip(), None)
            return {"ok": True, "state": "ok", "uid": uid, "nick": nick, "cookie": ck_hdr}

    # QQ 扫码会话轮询 + OAuth2 authorize -> i.kuwo.cn 回调兑换 .kuwo.cn 会话 Cookie
    qrsig = sess["qrsig"]
    login_sig = sess.get("login_sig", "")
    cookies = dict(sess.get("cookies") or {})
    async with httpx.AsyncClient(timeout=15.0, follow_redirects=False, cookies=cookies) as client:
        r = await client.get(
            QQ_QR_LOGIN_URL,
            params={
                "u1": QQ_OAUTH_JUMP,
                "ptqrtoken": str(_hash33(qrsig, 0)),
                "ptredirect": "0",
                "h": "1",
                "t": "1",
                "g": "1",
                "from_ui": "1",
                "ptlang": "2052",
                "action": f"0-0-{int(time.time() * 1000)}",
                "js_ver": "26071711",
                "js_type": "1",
                "login_sig": login_sig,
                "pt_uistyle": "40",
                "aid": "716027609",
                "daid": "383",
                "pt_3rd_aid": KUWO_QQ_APP_ID,
                "o1vId": "",
            },
            headers={"User-Agent": UA, "Referer": "https://xui.ptlogin2.qq.com/"},
        )
        m = re.findall(r"'([^']*)'", r.text)
        code = m[0] if len(m) > 0 else ""
        redirect_url = m[2] if len(m) > 2 else ""
        nick_hint = m[5] if len(m) > 5 else ""
        if code == "66":
            return {"ok": True, "state": "pending"}
        if code == "67":
            return {"ok": True, "state": "scanned"}
        if code != "0" or not redirect_url:
            _QR_SESSIONS.pop(key, None)
            return {"ok": True, "state": "expired", "msg": r.text[:160]}

        cookies = await _follow_kuwo_oauth_callback(client, redirect_url, cookies)
        p_skey = cookies.get("p_skey") or cookies.get("skey") or ""
        gtk = _hash33(p_skey, 5381) if p_skey else 5381
        ar = await client.post(
            QQ_OAUTH_AUTH,
            data={
                "response_type": "code",
                "client_id": KUWO_QQ_APP_ID,
                "redirect_uri": KUWO_QQ_CALLBACK,
                "scope": "get_user_info,add_share",
                "state": "state",
                "switch": "",
                "from_ptlogin": "1",
                "src": "1",
                "update_auth": "1",
                "openapi": "80901010",
                "g_tk": str(gtk),
                "auth_time": str(int(time.time())),
                "ui": str(uuidlib.uuid4()),
            },
            cookies=cookies,
            headers={"User-Agent": UA, "Referer": QQ_OAUTH_JUMP, "Origin": "https://graph.qq.com"},
        )
        loc = ar.headers.get("location", "")
        oauth_code = (parse_qs(urlparse(loc).query).get("code") or [""])[0]
        if oauth_code:
            kw_cookies = await _follow_kuwo_oauth_callback(
                client,
                f"{KUWO_QQ_CALLBACK}&code={quote(oauth_code)}&state=state",
                {},
            )
            for ck_k, ck_v in kw_cookies.items():
                cookies[ck_k] = ck_v
        has_kw_session = any(cookies.get(k) for k in ("userid", "uid", "websig", "sid", "t3", "lt"))
        if not oauth_code or not has_kw_session:
            _QR_SESSIONS.pop(key.strip(), None)
            return {"ok": False, "state": "error", "msg": "QQ 授权成功但未兑换到有效的酷我会话 Cookie"}
        uid = (cookies.get("userid") or cookies.get("uid") or cookies.get("uin") or "").lstrip("o0") or ""
        nick = (cookies.get("uname") or cookies.get("nick") or nick_hint or "").strip()
        ck_hdr = format_cookie_header(cookies)
        _save_persisted_auth(ck_hdr, uid, nick, vip=False)
        _QR_SESSIONS.pop(key.strip(), None)
        return {"ok": True, "state": "ok", "uid": uid, "nick": nick, "cookie": ck_hdr}


@app.get("/auth/status")
async def kuwo_auth_status():
    ck = _AUTH_STATE.get("cookie") or ""
    return {
        "ok": True,
        "logged": bool(ck),
        "hasCookie": bool(ck),
        "uid": _AUTH_STATE.get("uid") or "",
        "nick": _AUTH_STATE.get("nick") or "",
        "vip": bool(_AUTH_STATE.get("vip", False)),
    }


@app.post("/auth/logout")
async def kuwo_auth_logout():
    _clear_persisted_auth()
    return {"ok": True, "logged": False}


@app.post("/auth/cookie")
async def kuwo_auth_cookie(payload: Dict[str, Any] = Body(...)):
    raw = str(payload.get("cookie") or "").strip()
    if not raw:
        return JSONResponse({"ok": False, "msg": "cookie required"}, status_code=400)
    parsed = parse_kuwo_cookie(raw)
    hdr = format_cookie_header(parsed) or raw
    uid = str(payload.get("uid") or parsed.get("userid") or parsed.get("uid") or "").strip()
    nick = str(payload.get("nick") or parsed.get("uname") or parsed.get("nick") or "").strip()
    _save_persisted_auth(hdr, uid, nick, vip=bool(payload.get("vip", False)))
    return {"ok": True, "logged": True, "uid": uid, "nick": nick}


@app.get("/health")
async def health():
    return {
        "ok": True,
        "service": "r1-kuwo-api",
        "default_br": DEFAULT_BR,
        "qr_supported": True,
        "qr": ["qq", "wx"],
        "logged": bool(_AUTH_STATE.get("cookie")),
        "uid": _AUTH_STATE.get("uid") or "",
        "nick": _AUTH_STATE.get("nick") or "",
    }
