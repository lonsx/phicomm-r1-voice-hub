"""R1 QQ 音乐自建代理服务（搜索 + 播放 vkey 解析 + 歌单/热榜 + QQ/微信双通道扫码 + 流代理）。

核心端点（兼容 EchoHub MusicAgent / DockerAuthAgent / DirectMusicProxy）：
  GET /health
  GET /recommend/get_recommend_newsong
  GET /search/general_search?keyword=<kw>&page=1&limit=20
  GET /song/get_cdn_dispatch
  GET /song/{mid}/url?file_type=12&media_mid=<mmid>
  GET /song/{mid}/detail
  GET /lyric?mid=<mid>
  GET /user/songlist?id=<uin>
  GET /login/qrcode/qq
  GET /login/qrcode/qq/status?identifier=<id>
  GET /login/qrcode/wx
  GET /login/qrcode/wx/status?identifier=<id>
  GET|HEAD /stream?mid=<mid>&file_type=12
"""
import base64
import json
import logging
import os
import re
import time
import uuid as uuidlib
from typing import Any, Dict, List, Optional, Tuple
from urllib.parse import parse_qs, quote, urljoin, urlparse

import httpx
from fastapi import FastAPI, Query, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse, Response, StreamingResponse

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
log = logging.getLogger("r1-qq-api")

DEFAULT_COOKIE = os.environ.get("QQ_COOKIE", "").strip()
UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36")
MUSICU_URL = "https://u.y.qq.com/cgi-bin/musicu.fcg"

QQ_QR_PAGE_URL = "https://xui.ptlogin2.qq.com/cgi-bin/xlogin"
QQ_QR_SHOW_URL = "https://ssl.ptlogin2.qq.com/ptqrshow"
QQ_QR_LOGIN_URL = "https://ssl.ptlogin2.qq.com/ptqrlogin"
QQ_OAUTH_JUMP = "https://graph.qq.com/oauth2.0/login_jump"
QQ_OAUTH_AUTH = "https://graph.qq.com/oauth2.0/authorize"
QQ_OAUTH_CLIENT_ID = "100497308"
QQ_WX_APP_ID = "wx48db31d50e334801"
QQ_WX_REDIRECT = "https://y.qq.com/portal/wx_redirect.html?login_type=2&surl=https://y.qq.com/"
QQ_WX_CONNECT = "https://open.weixin.qq.com/connect/qrconnect"
QQ_WX_POLL = "https://lp.open.weixin.qq.com/connect/l/qrconnect"

_QR_SESSIONS: Dict[str, Dict[str, Any]] = {}
_QR_TTL = 300.0
_URL_CACHE: Dict[str, Tuple[float, str]] = {}
_URL_TTL = 600.0

app = FastAPI(title="R1 QQ Music API")
app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_methods=["*"],
    allow_headers=["*"],
)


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


def _parse_cookie_dict(raw: str) -> Dict[str, str]:
    s = (raw or "").strip()
    if not s:
        return {}
    out: Dict[str, str] = {}
    if s.startswith("{"):
        try:
            obj = json.loads(s)
            if isinstance(obj, dict):
                for k, v in obj.items():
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
    if out.get("musicid") and not out.get("uin"):
        out["uin"] = out["musicid"]
    if out.get("musickey"):
        out.setdefault("qqmusic_key", out["musickey"])
        out.setdefault("qm_keyst", out["musickey"])
    return out


def _cookie_for_request(request: Request) -> Dict[str, str]:
    hdr = request.headers.get("cookie", "").strip()
    parsed = _parse_cookie_dict(hdr)
    # 忽略占位 cookie（DockerAuthAgent.ping 默认带 os=android; appver=1.0.0）
    if parsed.get("musicid") or parsed.get("musickey") or parsed.get("qqmusic_key") or parsed.get("uin"):
        return parsed
    return _parse_cookie_dict(DEFAULT_COOKIE)


def _to_cookie_header(ck: Dict[str, str]) -> str:
    return "; ".join(f"{k}={v}" for k, v in ck.items() if k and v)


def _clean_uin(val: str) -> str:
    u = (val or "").strip()
    while u.startswith("o") or u.startswith("0"):
        u = u[1:]
    return u or "0"


async def _musicu(module: str, method: str, param: Dict[str, Any], ck: Dict[str, str]) -> Dict[str, Any]:
    uid = _clean_uin(ck.get("musicid") or ck.get("uin") or "0")
    mkey = ck.get("musickey") or ck.get("qqmusic_key") or ck.get("qm_keyst") or ""
    body = {
        "comm": {
            "uin": uid,
            "format": "json",
            "ct": 24,
            "cv": 4747474,
            "g_tk": _hash33(mkey, 0) if mkey else 5381,
            "platform": "yqq",
        },
        "req": {
            "module": module,
            "method": method,
            "param": param,
        },
    }
    headers = {
        "User-Agent": UA,
        "Referer": "https://y.qq.com/",
        "Origin": "https://y.qq.com",
        "Content-Type": "application/json; charset=UTF-8",
    }
    if ck:
        headers["Cookie"] = _to_cookie_header(ck)
    async with httpx.AsyncClient(timeout=10.0, follow_redirects=True) as client:
        r = await client.post(MUSICU_URL, json=body, headers=headers)
        r.raise_for_status()
        return r.json()


def _file_spec(ft: str) -> Tuple[str, str]:
    ft = str(ft or "12").strip()
    if ft == "7":
        return "F000", ".flac"
    if ft == "14":
        return "M800", ".mp3"
    if ft == "12":
        return "M500", ".mp3"
    return "C400", ".m4a"


async def _resolve_purl(mid: str, media_mid: str, file_type: str, ck: Dict[str, str]) -> str:
    uid = _clean_uin(ck.get("musicid") or ck.get("uin") or "0")
    mmid = media_mid.strip() or mid
    prefix, suffix = _file_spec(file_type)
    cache_key = f"{uid}:{mid}:{mmid}:{file_type}"
    now = time.monotonic()
    hit = _URL_CACHE.get(cache_key)
    if hit and now < hit[0]:
        return hit[1]

    param = {
        "guid": "10000",
        "songmid": [mid],
        "songtype": [0],
        "filename": [f"{prefix}{mmid}{suffix}"],
        "uin": uid,
        "loginflag": 1,
        "platform": "20",
    }
    res = await _musicu("vkey.GetVkeyServer", "CgiGetVkey", param, ck)
    infos = ((res.get("req") or {}).get("data") or {}).get("midurlinfo") or []
    purl = ""
    if infos and isinstance(infos, list):
        purl = str((infos[0] or {}).get("purl") or "").strip()
    if purl:
        if len(_URL_CACHE) > 500:
            _URL_CACHE.clear()
        _URL_CACHE[cache_key] = (now + _URL_TTL, purl)
    return purl


@app.get("/health")
async def health():
    return {"ok": True, "service": "r1-qq-api", "qr": ["qq", "wx"]}


@app.get("/recommend/get_recommend_newsong")
async def recommend_newsong(limit: int = Query(12, ge=1, le=50)):
    try:
        param = {"type": 5, "sin": 0, "ein": limit}
        res = await _musicu("music.musichall.MusicHallServer", "GetNewSong", param, {})
        raw_list = (((res.get("req") or {}).get("data") or {}).get("songlist")) or []
        return JSONResponse({"code": 0, "data": {"songlist": raw_list[:limit]}})
    except Exception as exc:
        log.warning("recommend_newsong fallback: %s", exc)
        return JSONResponse({"code": 0, "data": {"songlist": []}})


@app.get("/search/general_search")
async def general_search(
    request: Request,
    keyword: str = Query(""),
    q: str = Query(""),
    page: int = Query(1, ge=1, le=20),
    limit: int = Query(20, ge=1, le=50),
    num: int = Query(0, ge=0, le=50),
):
    kw = (keyword or q).strip()
    if not kw:
        return JSONResponse({"code": 0, "data": {"song": {"items": [], "list": []}}})
    lim = num if num > 0 else limit
    ck = _cookie_for_request(request)
    url = (
        f"https://c.y.qq.com/soso/fcgi-bin/client_search_cp"
        f"?w={quote(kw)}&format=json&p={page}&n={lim}&cr=1&new_json=1"
    )
    headers = {"User-Agent": UA, "Referer": "https://y.qq.com/"}
    if ck:
        headers["Cookie"] = _to_cookie_header(ck)
    async with httpx.AsyncClient(timeout=10.0, follow_redirects=True) as client:
        r = await client.get(url, headers=headers)
        r.raise_for_status()
        raw = r.json()
    items = ((raw.get("data") or {}).get("song") or {}).get("list") or []
    return JSONResponse({"code": 0, "data": {"song": {"items": items, "list": items}}})


@app.get("/song/get_cdn_dispatch")
async def cdn_dispatch():
    return JSONResponse({
        "code": 0,
        "data": {
            "sip": [
                "http://ws.stream.qqmusic.qq.com/",
                "http://aqqmusic.tc.qq.com/",
            ]
        },
    })


@app.get("/song/{mid}/url")
async def song_url(
    request: Request,
    mid: str,
    file_type: str = Query("12"),
    media_mid: str = Query(""),
):
    ck = _cookie_for_request(request)
    candidates = [file_type]
    for ft in ("12", "0", "14"):
        if ft not in candidates:
            candidates.append(ft)
    for ft in candidates:
        try:
            purl = await _resolve_purl(mid, media_mid, ft, ck)
            if purl:
                return JSONResponse({"code": 0, "data": {"data": [{"purl": purl, "file_type": ft}]}})
        except Exception as exc:
            log.warning("resolve_purl failed mid=%s ft=%s: %s", mid, ft, exc)
    return JSONResponse({"code": 0, "data": {"data": []}})


@app.get("/song/{mid}/detail")
async def song_detail(request: Request, mid: str):
    ck = _cookie_for_request(request)
    res = await _musicu("music.pf_song_detail_svr", "get_song_detail_yqq", {"song_mid": mid}, ck)
    return JSONResponse(res)


@app.get("/lyric")
async def lyric(mid: str = Query("")):
    if not mid.strip():
        return JSONResponse({"code": -1, "lyric": ""})
    u = f"https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid={quote(mid.strip())}&format=json&nobase64=1"
    async with httpx.AsyncClient(timeout=10.0) as client:
        r = await client.get(u, headers={"User-Agent": UA, "Referer": "https://y.qq.com/"})
        return JSONResponse(r.json())


@app.get("/user/songlist")
async def user_songlist(request: Request, id: str = Query("")):
    ck = _cookie_for_request(request)
    uin = (id or ck.get("musicid") or ck.get("uin") or "").strip()
    if not uin:
        return JSONResponse({"code": 0, "data": {"list": []}})
    u = f"https://c.y.qq.com/rsc/fcgi-bin/fcg_user_created_diss?hostUin={quote(uin)}&sin=0&size=30&format=json"
    headers = {"User-Agent": UA, "Referer": "https://y.qq.com/"}
    if ck:
        headers["Cookie"] = _to_cookie_header(ck)
    async with httpx.AsyncClient(timeout=10.0) as client:
        r = await client.get(u, headers=headers)
        raw = r.json()
    diss = (raw.get("data") or {}).get("disslist") or []
    return JSONResponse({"code": 0, "data": {"list": diss}})


@app.api_route("/stream", methods=["GET", "HEAD"])
async def stream_song(
    request: Request,
    mid: str = Query(...),
    file_type: str = Query("12"),
    media_mid: str = Query(""),
):
    ck = _cookie_for_request(request)
    purl = ""
    for ft in (file_type, "12", "0"):
        purl = await _resolve_purl(mid, media_mid, ft, ck)
        if purl:
            break
    if not purl:
        return JSONResponse({"error": "no playable purl"}, status_code=404)
    upstream = purl if purl.startswith("http") else f"http://ws.stream.qqmusic.qq.com/{purl.lstrip('/')}"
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
    req = client.build_request("GET", upstream, headers=fwd)
    r = await client.send(req, stream=True)
    h = {k: v for k, v in r.headers.items() if k.lower() in ("content-type", "content-length", "content-range", "accept-ranges")}
    h.setdefault("Accept-Ranges", "bytes")

    async def body():
        try:
            async for chunk in r.aiter_bytes(65536):
                yield chunk
        finally:
            await r.aclose()
            await client.aclose()

    return StreamingResponse(body(), status_code=r.status_code, headers=h, media_type=r.headers.get("content-type", "audio/mp4"))


# ==================== QQ / 微信双通道扫码登录 ====================

@app.get("/login/qrcode/qq")
async def qr_create_qq():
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
                "pt_3rd_aid": QQ_OAUTH_CLIENT_ID,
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
                "pt_3rd_aid": QQ_OAUTH_CLIENT_ID,
                "u1": QQ_OAUTH_JUMP,
            },
            headers={"User-Agent": UA, "Referer": "https://xui.ptlogin2.qq.com/"},
        )
        r.raise_for_status()
        jar = {c.name: c.value for c in client.cookies.jar}
        qrsig = jar.get("qrsig", "")
        if not qrsig:
            return JSONResponse({"code": -1, "msg": "missing qrsig"}, status_code=502)
        ident = uuidlib.uuid4().hex
        img_b64 = base64.b64encode(r.content).decode("ascii")
        data_uri = f"data:image/png;base64,{img_b64}"
        _QR_SESSIONS[ident] = {
            "kind": "qq",
            "created": time.monotonic(),
            "qrsig": qrsig,
            "login_sig": jar.get("pt_login_sig", ""),
            "cookies": jar,
        }
        return JSONResponse({
            "code": 0,
            "identifier": ident,
            "img": data_uri,
            "data": {"identifier": ident, "img": data_uri},
        })


@app.get("/login/qrcode/qq/status")
async def qr_status_qq(identifier: str = Query("")):
    sess = _QR_SESSIONS.get(identifier.strip())
    if not sess or sess.get("kind") != "qq":
        return JSONResponse({"code": 0, "data": {"event": "expired"}})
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
                "pt_3rd_aid": QQ_OAUTH_CLIENT_ID,
                "o1vId": "",
            },
            headers={"User-Agent": UA, "Referer": "https://xui.ptlogin2.qq.com/"},
        )
        m = re.findall(r"'([^']*)'", r.text)
        code = m[0] if len(m) > 0 else ""
        redirect_url = m[2] if len(m) > 2 else ""
        nick = m[5] if len(m) > 5 else ""
        if code == "66":
            return JSONResponse({"code": 0, "data": {"event": "wait"}})
        if code == "67":
            return JSONResponse({"code": 0, "data": {"event": "scan"}})
        if code != "0" or not redirect_url:
            _QR_SESSIONS.pop(identifier, None)
            return JSONResponse({"code": 0, "data": {"event": "expired", "raw": r.text[:160]}})

        # 跟随 ptlogin 重定向拿 p_skey，再 OAuth2 authorize -> musicu LoginServer
        cur = redirect_url
        for _ in range(8):
            rr = await client.get(cur, headers={"User-Agent": UA, "Referer": "https://xui.ptlogin2.qq.com/"})
            for c in rr.cookies.jar:
                cookies[c.name] = c.value
            if rr.status_code in (301, 302, 303, 307, 308) and "location" in rr.headers:
                cur = urljoin(cur, rr.headers["location"])
            else:
                break
        p_skey = cookies.get("p_skey", "")
        uin = _clean_uin(cookies.get("uin") or cookies.get("pt2gguin") or "")
        g_tk = _hash33(p_skey, 5381) if p_skey else 5381
        auth_redirect = "https://y.qq.com/portal/wx_redirect.html?login_type=1&surl=https://y.qq.com/"
        ar = await client.post(
            QQ_OAUTH_AUTH,
            data={
                "response_type": "code",
                "client_id": QQ_OAUTH_CLIENT_ID,
                "redirect_uri": auth_redirect,
                "scope": "get_user_info,get_app_friends",
                "state": "state",
                "switch": "",
                "from_ptlogin": "1",
                "src": "1",
                "update_auth": "1",
                "openapi": "80901010",
                "g_tk": str(g_tk),
                "auth_time": str(int(time.time())),
                "ui": str(uuidlib.uuid4()),
            },
            cookies=cookies,
            headers={"User-Agent": UA, "Referer": QQ_OAUTH_JUMP, "Origin": "https://graph.qq.com"},
        )
        loc = ar.headers.get("location", "")
        oauth_code = (parse_qs(urlparse(loc).query).get("code") or [""])[0]
        if not oauth_code:
            return JSONResponse({"code": 0, "data": {"event": "expired", "msg": "oauth code missing"}})

        mr = await client.post(
            MUSICU_URL,
            json={
                "comm": {
                    "tmeAppID": "qqmusic",
                    "tmeLoginType": "2",
                    "g_tk": 5381,
                    "platform": "yqq",
                    "ct": 24,
                    "cv": 0,
                },
                "req": {
                    "module": "music.login.LoginServer",
                    "method": "Login",
                    "param": {
                        "openid": "",
                        "access_token": "",
                        "refresh_token": "",
                        "expired_in": 0,
                        "musicid": 0,
                        "musickey": "",
                        "g_openid": "",
                        "oauth_type": 2,
                        "platform": 1,
                        "strAppid": QQ_OAUTH_CLIENT_ID,
                        "code": oauth_code,
                    },
                },
            },
            headers={"User-Agent": UA, "Referer": "https://y.qq.com/", "Origin": "https://y.qq.com"},
        )
        mj = mr.json()
        ldata = ((mj.get("req") or {}).get("data")) or {}
        musicid = str(ldata.get("musicid") or ldata.get("userid") or uin or "")
        musickey = str(ldata.get("musickey") or ldata.get("qqmusic_key") or "")
        cred = {
            "musicid": musicid,
            "str_musicid": str(ldata.get("str_musicid") or musicid),
            "musickey": musickey,
            "uin": musicid,
            "qqmusic_key": musickey,
            "qm_keyst": musickey,
            "nick": str(ldata.get("nick") or nick or ""),
            "refresh_key": str(ldata.get("refresh_key") or ""),
            "refresh_token": str(ldata.get("refresh_token") or ""),
        }
        _QR_SESSIONS.pop(identifier, None)
        return JSONResponse({"code": 0, "data": {"event": "done", "credential": cred}})


@app.get("/login/qrcode/wx")
async def qr_create_wx():
    _cleanup_qr()
    state = f"r1-{int(time.time() * 1000)}"
    async with httpx.AsyncClient(timeout=15.0, follow_redirects=True) as client:
        r = await client.get(
            QQ_WX_CONNECT,
            params={
                "appid": QQ_WX_APP_ID,
                "redirect_uri": QQ_WX_REDIRECT,
                "response_type": "code",
                "scope": "snsapi_login",
                "state": state,
                "href": "https://y.qq.com/mediastyle/music_v17/src/css/popup_wechat.css#wechat_redirect",
            },
            headers={"User-Agent": UA, "Referer": "https://y.qq.com/"},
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
            return JSONResponse({"code": -1, "msg": "wx qr uuid missing"}, status_code=502)
        img_resp = await client.get(f"https://open.weixin.qq.com/connect/qrcode/{uuid}", headers={"User-Agent": UA})
        img_resp.raise_for_status()
        data_uri = "data:image/png;base64," + base64.b64encode(img_resp.content).decode("ascii")
        ident = uuidlib.uuid4().hex
        _QR_SESSIONS[ident] = {"kind": "wx", "created": time.monotonic(), "uuid": uuid}
        return JSONResponse({
            "code": 0,
            "identifier": ident,
            "img": data_uri,
            "data": {"identifier": ident, "img": data_uri},
        })


@app.get("/login/qrcode/wx/status")
async def qr_status_wx(identifier: str = Query("")):
    sess = _QR_SESSIONS.get(identifier.strip())
    if not sess or sess.get("kind") != "wx":
        return JSONResponse({"code": 0, "data": {"event": "expired"}})
    uuid = sess["uuid"]
    async with httpx.AsyncClient(timeout=4.0) as client:
        try:
            r = await client.get(
                QQ_WX_POLL,
                params={"uuid": uuid, "last": sess.get("last", "408"), "_": str(int(time.time() * 1000))},
                headers={"User-Agent": UA, "Referer": QQ_WX_CONNECT},
            )
        except httpx.TimeoutException:
            # lp.open.weixin.qq.com 为长轮询，等待扫码期间会挂起连接；超时直接按 wait 返回，避免 R1 8s 套接字超时
            return JSONResponse({"code": 0, "data": {"event": "wait"}})
        mc = re.search(r"wx_errcode\s*=\s*'?([0-9]+)'?", r.text)
        mw = re.search(r"wx_code\s*=\s*[\"']([^\"']*)[\"']", r.text)
        errcode = mc.group(1) if mc else ""
        wx_code = mw.group(1) if mw else ""
        if errcode in ("408", "404"):
            sess["last"] = errcode
        if errcode == "408":
            return JSONResponse({"code": 0, "data": {"event": "wait"}})
        if errcode == "404":
            return JSONResponse({"code": 0, "data": {"event": "scan"}})
        if errcode != "405" or not wx_code:
            _QR_SESSIONS.pop(identifier, None)
            return JSONResponse({"code": 0, "data": {"event": "expired", "raw": r.text[:160]}})

        mr = await client.post(
            MUSICU_URL,
            json={
                "comm": {
                    "tmeAppID": "qqmusic",
                    "tmeLoginType": "1",
                    "g_tk": 5381,
                    "platform": "yqq",
                    "ct": 24,
                    "cv": 0,
                },
                "req": {
                    "module": "music.login.LoginServer",
                    "method": "Login",
                    "param": {"strAppid": QQ_WX_APP_ID, "code": wx_code},
                },
            },
            headers={
                "User-Agent": UA,
                "Referer": QQ_WX_REDIRECT,
                "Origin": "https://y.qq.com",
                "Cookie": "login_type=2",
            },
        )
        mj = mr.json()
        ldata = ((mj.get("req") or {}).get("data")) or {}
        resp_ck = {c.name: c.value for c in mr.cookies.jar}
        musicid = str(ldata.get("musicid") or ldata.get("userid") or resp_ck.get("uin") or "")
        musickey = str(ldata.get("musickey") or ldata.get("qqmusic_key") or resp_ck.get("qqmusic_key") or "")
        cred = {
            "musicid": musicid,
            "str_musicid": str(ldata.get("str_musicid") or musicid),
            "musickey": musickey,
            "uin": musicid,
            "qqmusic_key": musickey,
            "qm_keyst": musickey,
            "nick": str(ldata.get("nick") or ""),
            "refresh_key": str(ldata.get("refresh_key") or ""),
            "refresh_token": str(ldata.get("refresh_token") or ""),
        }
        _QR_SESSIONS.pop(identifier, None)
        return JSONResponse({"code": 0, "data": {"event": "done", "credential": cred}})
