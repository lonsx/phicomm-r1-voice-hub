package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;

/**
 * 有声书（喜马拉雅）。
 *
 * ── 为什么是「转发」而不是「自己实现」──────────────────────────
 * 小智的做法就是纯转发：设备侧只把请求转给 NAS 上的有声书服务，
 * 真正的搜索 / 选集 / 续播 / 进度保存全在那边（WebSrv.java 里
 * /api/absearch、/api/abepisodes、/api/abl/books、/api/abl/pos
 * 全部都是 httpGet(nasBase() + "/api/ab/...")）。
 *
 * 这样做的原因很实际：喜马拉雅接口需要 cookie/签名，且一集音频是
 * 几十分钟的大文件，不适合由音箱端去协商。NAS 上跑一个服务最省事，
 * 也能给多台音箱共用。
 *
 * ── 对齐的接口（与小智 /api/ab/* 完全同构）────────────────────
 *   GET  /api/ab/search?q=<关键字>&n=20      搜索专辑
 *   GET  /api/ab/episodes?albumId=<id>&...   某专辑的集数列表
 *   GET  /api/abl/books?q=<关键字>           「我的书架」/已添加的书
 *   GET  /api/abl/eps?id=<id>&page=&size=    某本书的分集（分页）
 *   GET  /api/abl/pos?id=&ep=&pos=           保存播放进度
 *   GET  /api/ab/resume?...                  续播位置
 *
 * 配置项：book.enabled / book.url（用户在「音源」页填的服务地址）
 */
public final class BookAgent {

    private static final int TIMEOUT_MS = 15000;
    private static volatile long lastTrackSaveMs = 0L;

    private BookAgent() { }

    private static boolean boolCfg(String key, boolean defVal) {
        Object v = ConfigAgent.get(key);
        if (v == null) return defVal;
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        String s = String.valueOf(v).trim();
        if ("false".equalsIgnoreCase(s) || "0".equals(s)) return false;
        if ("true".equalsIgnoreCase(s) || "1".equals(s)) return true;
        return defVal;
    }

    private static long longCfg(String key, long defVal) {
        Object v = ConfigAgent.get(key);
        if (v instanceof Number) return ((Number) v).longValue();
        if (v instanceof String) {
            try { return Long.parseLong(((String) v).trim()); } catch (Throwable ignore) { }
        }
        return defVal;
    }

    /** 播放状态轮询时节流记录当前有声书进度（供"记住上次播放位置"续播） */
    public static void trackProgress(String playingUrl, long posMs) {
        if (posMs <= 0 || playingUrl == null || playingUrl.length() == 0) return;
        if (!boolCfg("book.resume", true)) return;
        String lastUrl = ConfigAgent.getStr("book.lastUrl");
        if (lastUrl.length() == 0 || !lastUrl.equals(playingUrl)) return;
        long now = System.currentTimeMillis();
        if (now - lastTrackSaveMs < 5000L) return;
        lastTrackSaveMs = now;
        JSONObject vals = J.obj();
        J.put(vals, "book.lastPosMs", Long.valueOf(posMs));
        ConfigAgent.setAll(vals);
    }

    private static void saveLastBook(String albumId, String album, int epIdx,
                                     String epTitle, String url, long posMs) {
        if (!boolCfg("book.resume", true)) return;
        JSONObject vals = J.obj();
        if (albumId != null) J.put(vals, "book.lastAlbumId", albumId);
        if (album != null) J.put(vals, "book.lastAlbum", album);
        if (epIdx >= 0) J.put(vals, "book.lastEpIndex", Integer.valueOf(epIdx));
        if (epTitle != null) J.put(vals, "book.lastEpTitle", epTitle);
        if (url != null) J.put(vals, "book.lastUrl", url);
        J.put(vals, "book.lastPosMs", Long.valueOf(Math.max(0L, posMs)));
        lastTrackSaveMs = System.currentTimeMillis();
        ConfigAgent.setAll(vals);
    }

    private static void scheduleSeekIfNeeded(final long seekMs) {
        if (seekMs <= 3000L) return;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(1200L);
                    PCtl.seek(seekMs);
                } catch (Throwable ignore) { }
            }
        }, "book-resume-seek");
        t.setDaemon(true);
        t.start();
    }

    private static String base() {
        Object v = ConfigAgent.get("book.url");
        String s = v == null ? "" : String.valueOf(v).trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    public static void install(final OpRouter r) {

        /* ---------- 搜索专辑 ---------- */
        r.register("book.search", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String q = args.optString("q", "").trim();
                int n = args.optInt("n", 20);
                JSONObject d = J.obj();
                J.put(d, "q", q);
                if (q.length() == 0) {
                    return J.err("", "E_BAD_ARG", "请输入书名或作者", d);
                }
                String b = base();
                if (b.length() == 0) {
                    J.put(d, "needUrl", true);
                    return J.err("", "E_NO_SERVICE",
                            "还没填写有声书服务地址（音源页 → 有声书）", d);
                }
                String path = "/api/ab/search?q=" + enc(q) + "&n=" + n;
                JSONObject resp = get(b, path);
                if (resp == null) {
                    return J.err("", "E_UPSTREAM", "有声书服务没应答：" + b, d);
                }
                JSONArray books = resp.optJSONArray("books");
                J.put(d, "books", books == null ? new JSONArray() : books);
                J.put(d, "count", Integer.valueOf(books == null ? 0 : books.length()));
                return J.ok("", d);
            }
        });

        /* ---------- 专辑分集 ---------- */
        r.register("book.episodes", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String albumId = args.optString("albumId", args.optString("id", "")).trim();
                JSONObject d = J.obj();
                J.put(d, "albumId", albumId);
                if (albumId.length() == 0) return J.err("", "E_BAD_ARG", "缺少 albumId", d);
                String b = base();
                if (b.length() == 0) return J.err("", "E_NO_SERVICE", "未配置有声书服务地址", d);
                int page = args == null ? 1 : Math.max(1, args.optInt("page", 1));
                int size = args == null ? 30 : Math.max(1, Math.min(200, args.optInt("size", 30)));
                int sort = args == null ? 0 : (args.optInt("sort", 0) == 1 ? 1 : 0);
                JSONArray eps = fetchEpisodesWithFallback(b, albumId, page, size, sort);
                if (eps == null) return J.err("", "E_UPSTREAM", "有声书服务没应答", d);
                J.put(d, "episodes", eps);
                J.put(d, "sort", Integer.valueOf(sort));
                return J.ok("", d);
            }
        });

        /* ---------- 我的书架 ---------- */
        r.register("book.books", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String q = args.optString("q", "").trim();
                JSONObject d = J.obj();
                String b = base();
                if (b.length() == 0) return J.err("", "E_NO_SERVICE", "未配置有声书服务地址", d);
                String path = "/api/abl/books" + (q.length() > 0 ? "?q=" + enc(q) : "");
                JSONObject resp = get(b, path);
                if (resp == null) return J.err("", "E_UPSTREAM", "有声书服务没应答", d);
                J.put(d, "books", resp.optJSONArray("books"));
                return J.ok("", d);
            }
        });

        /* ---------- 保存进度 ---------- */
        r.register("book.pos.save", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String id = args.optString("id", "").trim();
                int ep = args.optInt("ep", 0);
                int pos = args.optInt("pos", 0);
                JSONObject d = J.obj();
                if (id.length() == 0) return J.err("", "E_BAD_ARG", "缺少 id", d);
                String b = base();
                if (b.length() == 0) return J.err("", "E_NO_SERVICE", "未配置有声书服务地址", d);
                String path = "/api/abl/pos?id=" + enc(id) + "&ep=" + ep + "&pos=" + pos;
                JSONObject resp = get(b, path);
                J.put(d, "saved", Boolean.valueOf(resp != null));
                if (resp == null) return J.err("", "E_UPSTREAM", "进度保存失败", d);
                return J.ok("", d);
            }
        });

        /* ---------- 服务连通性 ---------- */
        r.register("book.ping", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                String b = base();
                J.put(d, "url", b);
                if (b.length() == 0) {
                    J.put(d, "ok", false);
                    J.put(d, "needUrl", true);
                    return J.err("", "E_NO_SERVICE", "未配置有声书服务地址", d);
                }
                JSONObject resp = get(b, "/api/ab/search?q=" + enc("测试") + "&n=1");
                boolean ok = resp != null;
                J.put(d, "ok", Boolean.valueOf(ok));
                if (!ok) return J.err("", "E_UPSTREAM", "有声书服务没应答：" + b, d);
                return J.ok("", d);
            }
        });

        /* ---------- 播放状态 / 上次进度 ---------- */
        r.register("book.state", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject st = PCtl.state();
                long pos = st.optLong("position", -1L);
                String u = st.optString("url", "");
                if (pos > 0 && u.length() > 0) trackProgress(u, pos);
                JSONObject d = J.obj();
                J.put(d, "autoplayNext", Boolean.valueOf(boolCfg("book.autoplayNext", true)));
                J.put(d, "resume", Boolean.valueOf(boolCfg("book.resume", true)));
                J.put(d, "lastAlbumId", ConfigAgent.getStr("book.lastAlbumId"));
                J.put(d, "lastAlbum", ConfigAgent.getStr("book.lastAlbum"));
                J.put(d, "lastEpIndex", Integer.valueOf(ConfigAgent.getInt("book.lastEpIndex", 0)));
                J.put(d, "lastEpTitle", ConfigAgent.getStr("book.lastEpTitle"));
                J.put(d, "lastUrl", ConfigAgent.getStr("book.lastUrl"));
                J.put(d, "lastPosMs", Long.valueOf(longCfg("book.lastPosMs", 0L)));
                return J.ok("", d);
            }
        });

        /* ---------- 搜索并播放在线喜马拉雅有声书 ---------- */
        r.register("book.play", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                boolean autoplay = boolCfg("book.autoplayNext", true);
                boolean resumeCfg = boolCfg("book.resume", true);
                boolean resumeReq = args != null && args.optBoolean("resume", false);
                if (resumeReq) {
                    String lastUrl = ConfigAgent.getStr("book.lastUrl");
                    String lastTitle = ConfigAgent.getStr("book.lastEpTitle");
                    String lastAlbum = ConfigAgent.getStr("book.lastAlbum");
                    String lastAid = ConfigAgent.getStr("book.lastAlbumId");
                    int lastIdx = ConfigAgent.getInt("book.lastEpIndex", 0);
                    long lastPos = resumeCfg ? longCfg("book.lastPosMs", 0L) : 0L;
                    if (lastUrl.length() == 0 && lastAid.length() == 0) {
                        return J.err("", "E_NOT_FOUND", "还没有有声书收听记录");
                    }
                    String b = base();
                    if (autoplay && lastAid.length() > 0 && b.length() > 0) {
                        JSONArray eps = fetchEpisodesWithFallback(b, lastAid, 1, 50, 0);
                        JSONArray q = buildQueue(eps, lastAlbum);
                        if (q.length() > 0) {
                            int idx = Math.max(0, Math.min(lastIdx, q.length() - 1));
                            PCtl.playQueue(q, idx);
                            scheduleSeekIfNeeded(lastPos);
                            JSONObject d = J.obj();
                            J.put(d, "playing", Boolean.TRUE);
                            J.put(d, "resumed", Boolean.TRUE);
                            J.put(d, "title", lastTitle);
                            J.put(d, "album", lastAlbum);
                            J.put(d, "posMs", Long.valueOf(lastPos));
                            return J.ok("", d);
                        }
                    }
                    PCtl.playUrl(lastTitle.length() > 0 ? lastTitle : "有声书", lastUrl,
                            lastAlbum.length() > 0 ? lastAlbum : "喜马拉雅", "喜马拉雅有声书");
                    scheduleSeekIfNeeded(lastPos);
                    JSONObject d = J.obj();
                    J.put(d, "playing", Boolean.TRUE);
                    J.put(d, "resumed", Boolean.TRUE);
                    J.put(d, "title", lastTitle);
                    J.put(d, "posMs", Long.valueOf(lastPos));
                    return J.ok("", d);
                }

                String url = args == null ? "" : args.optString("url", "").trim();
                String title = args == null ? "有声书" : args.optString("title", "有声书");
                String author = args == null ? "喜马拉雅" : args.optString("author", "喜马拉雅");
                String album = args == null ? author : args.optString("album", author);
                String albumId = args == null ? "" : args.optString("albumId", "");
                int epIndex = args == null ? 0 : Math.max(0, args.optInt("epIndex", 0));
                JSONArray passedEps = args == null ? null : args.optJSONArray("episodes");

                if (url.length() > 0) {
                    long seekMs = (resumeCfg && url.equals(ConfigAgent.getStr("book.lastUrl")))
                            ? longCfg("book.lastPosMs", 0L) : 0L;
                    boolean queued = false;
                    if (autoplay && passedEps != null && passedEps.length() > 1) {
                        JSONArray q = buildQueue(passedEps, album);
                        if (q.length() > 1) {
                            int idx = Math.max(0, Math.min(epIndex, q.length() - 1));
                            PCtl.playQueue(q, idx);
                            queued = true;
                        }
                    }
                    if (!queued) {
                        PCtl.playUrl(title, url, author, "喜马拉雅有声书");
                    }
                    saveLastBook(albumId, album, epIndex, title, url, seekMs);
                    scheduleSeekIfNeeded(seekMs);
                    JSONObject d = J.obj();
                    J.put(d, "playing", Boolean.TRUE);
                    J.put(d, "title", title);
                    J.put(d, "url", url);
                    J.put(d, "autoplayNext", Boolean.valueOf(autoplay));
                    J.put(d, "resumedMs", Long.valueOf(seekMs));
                    return J.ok("", d);
                }

                String q = args == null ? "" : args.optString("q", "").trim();
                String b = base();
                if (q.length() == 0) return J.err("", "E_BAD_ARG", "缺少 url 或 q");
                if (b.length() == 0) return J.err("", "E_NO_SERVICE", "未配置喜马拉雅有声书服务地址");
                JSONObject sr = get(b, "/api/ab/search?q=" + enc(q) + "&n=5");
                JSONArray books = sr == null ? null : sr.optJSONArray("books");
                if (books == null || books.length() == 0) {
                    return J.err("", "E_NOT_FOUND", "没有搜到相关喜马拉雅专辑：" + q);
                }
                JSONObject firstBook = books.optJSONObject(0);
                String aid = firstBook == null ? "" : firstBook.optString("id", firstBook.optString("albumId", ""));
                String bookTitle = firstBook == null ? q : firstBook.optString("title", q);
                if (aid.length() == 0) return J.err("", "E_NOT_FOUND", "专辑缺少 ID");
                JSONArray eps = fetchEpisodesWithFallback(b, aid, 1, 50, 0);
                if (eps == null || eps.length() == 0) {
                    return J.err("", "E_NOT_FOUND", "专辑暂无可播放分集：" + bookTitle);
                }
                JSONArray queue = buildQueue(eps, bookTitle);
                if (queue.length() == 0) return J.err("", "E_NOT_FOUND", "分集缺少播放链接");
                int startIdx = (resumeCfg && aid.equals(ConfigAgent.getStr("book.lastAlbumId")))
                        ? Math.max(0, Math.min(ConfigAgent.getInt("book.lastEpIndex", 0), queue.length() - 1))
                        : 0;
                JSONObject curEp = queue.optJSONObject(startIdx);
                String curTitle = curEp == null ? bookTitle : curEp.optString("title", bookTitle);
                String curUrl = curEp == null ? "" : curEp.optString("url", "");
                long seekMs = (resumeCfg && curUrl.length() > 0 && curUrl.equals(ConfigAgent.getStr("book.lastUrl")))
                        ? longCfg("book.lastPosMs", 0L) : 0L;
                if (autoplay && queue.length() > 1) {
                    PCtl.playQueue(queue, startIdx);
                } else {
                    PCtl.playUrl(curTitle, curUrl, bookTitle, "喜马拉雅有声书");
                }
                saveLastBook(aid, bookTitle, startIdx, curTitle, curUrl, seekMs);
                scheduleSeekIfNeeded(seekMs);
                JSONObject d = J.obj();
                J.put(d, "album", bookTitle);
                J.put(d, "count", Integer.valueOf(queue.length()));
                J.put(d, "autoplayNext", Boolean.valueOf(autoplay));
                return J.ok("", d);
            }
        });
    }

    private static JSONArray buildQueue(JSONArray eps, String bookTitle) {
        JSONArray queue = new JSONArray();
        if (eps == null) return queue;
        for (int i = 0; i < eps.length(); i++) {
            JSONObject ep = eps.optJSONObject(i);
            if (ep == null) continue;
            String u = ep.optString("url", ep.optString("playUrl", ""));
            if (u.isEmpty()) continue;
            JSONObject item = new JSONObject();
            J.put(item, "title", ep.optString("title", bookTitle + " 第" + (i + 1) + "集"));
            J.put(item, "artist", bookTitle);
            J.put(item, "url", u);
            queue.put(item);
        }
        return queue;
    }

    /** 优先调有声书容器 /api/ab/episodes；容器返回空列表时回退喜马拉雅 web revision/play/v1/show */
    private static JSONArray fetchEpisodesWithFallback(
            String baseUrl, String albumId, int page, int size, int sort) {
        String path = "/api/ab/episodes?albumId=" + enc(albumId)
                + "&page=" + page + "&size=" + size + "&sort=" + sort;
        JSONObject resp = get(baseUrl, path);
        JSONArray eps = resp == null ? null : resp.optJSONArray("episodes");
        if (eps != null && eps.length() > 0) {
            return eps;
        }
        if (page > 1) {
            return resp != null ? (eps != null ? eps : new JSONArray()) : null;
        }
        int showSize = Math.max(1, Math.min(size, 50));
        String showUrl = "https://www.ximalaya.com/revision/play/v1/show?id="
                + enc(albumId) + "&sort=" + sort + "&size=" + showSize + "&ptype=0";
        try {
            java.util.LinkedHashMap<String, String> hdr = new java.util.LinkedHashMap<String, String>();
            hdr.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0.0.0 Safari/537.36");
            hdr.put("Referer", "https://www.ximalaya.com/album/" + albumId);
            com.r1.hub.net.TlsHttp.Resp r = com.r1.hub.net.TlsHttp.request(
                    "GET", showUrl, null, null, hdr, "", true, TIMEOUT_MS);
            if (r.code >= 200 && r.code < 400) {
                JSONArray parsed = parseRevisionShowEpisodes(r.text(), baseUrl);
                if (parsed.length() > 0 || resp != null) {
                    return parsed;
                }
            }
        } catch (Throwable t) {
            L.w("BookAgent 直连兜底拉取分集失败 albumId=" + albumId + " " + t);
        }
        return resp != null ? new JSONArray() : null;
    }

    /** 解析喜马拉雅 /revision/play/v1/show 响应为标准分集数组 */
    public static JSONArray parseRevisionShowEpisodes(String rawJson, String streamBaseUrl) {
        JSONArray out = new JSONArray();
        if (rawJson == null || rawJson.trim().length() == 0) return out;
        try {
            JSONObject root = new JSONObject(rawJson.trim());
            if (root.optInt("ret", -1) != 200) return out;
            JSONObject data = root.optJSONObject("data");
            JSONArray list = data == null ? null : data.optJSONArray("tracksAudioPlay");
            if (list == null) return out;
            String base = streamBaseUrl == null ? "" : streamBaseUrl.trim();
            while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            for (int i = 0; i < list.length(); i++) {
                JSONObject it = list.optJSONObject(i);
                if (it == null) continue;
                String tid = String.valueOf(it.opt("trackId")).trim();
                if (tid.length() == 0 || "null".equals(tid)) continue;
                String url = base.length() > 0
                        ? (base + "/api/ab/stream?trackId=" + enc(tid))
                        : resolveDirectTrackUrl(tid);
                if (url.length() == 0) continue;
                JSONObject ep = new JSONObject();
                J.put(ep, "id", tid);
                J.put(ep, "trackId", tid);
                J.put(ep, "title", it.optString("trackName", "第 " + (i + 1) + " 集"));
                J.put(ep, "url", url);
                J.put(ep, "playUrl", url);
                int dur = it.optInt("duration", 0);
                J.put(ep, "duration", Integer.valueOf(dur));
                J.put(ep, "dur", Integer.valueOf(dur));
                int idx = it.optInt("index", i + 1) - 1;
                J.put(ep, "index", Integer.valueOf(Math.max(0, idx)));
                J.put(ep, "isPaid", Boolean.valueOf(it.optBoolean("isPaid", false)));
                out.put(ep);
            }
        } catch (Throwable t) {
            L.w("BookAgent 解析 revision/show 失败: " + t);
        }
        return out;
    }

    private static String resolveDirectTrackUrl(String trackId) {
        try {
            java.util.LinkedHashMap<String, String> hdr = new java.util.LinkedHashMap<String, String>();
            hdr.put("User-Agent", "Mozilla/5.0 (Linux; Android 10) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36");
            hdr.put("Referer", "https://m.ximalaya.com/");
            com.r1.hub.net.TlsHttp.Resp r = com.r1.hub.net.TlsHttp.request(
                    "GET", "https://m.ximalaya.com/tracks/" + enc(trackId) + ".json",
                    null, null, hdr, "", true, TIMEOUT_MS);
            if (r.code >= 200 && r.code < 400) {
                JSONObject jo = new JSONObject(r.text().trim());
                String u = jo.optString("play_path_64", "");
                if (u.length() == 0) u = jo.optString("play_path", "");
                return u.trim();
            }
        } catch (Throwable ignore) { }
        return "";
    }

    // ==================== 极简 HTTP（只用 GET + JSON） ====================

    private static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    /** GET 并解析为 JSONObject；支持 HTTP/HTTPS 与 chunked 响应 */
    private static JSONObject get(String baseUrl, String path) {
        try {
            com.r1.hub.net.TlsHttp.Resp r = com.r1.hub.net.TlsHttp.request(
                    "GET", baseUrl + path, null, null, null, "", true, TIMEOUT_MS);
            if (r.code < 200 || r.code >= 400) {
                L.w("BookAgent GET HTTP " + r.code + " " + baseUrl + path);
                return null;
            }
            String body = r.text().trim();
            if (body.length() == 0) return null;
            return new JSONObject(body);
        } catch (Throwable t) {
            L.w("BookAgent GET 失败 " + baseUrl + path + " " + t);
            return null;
        }
    }
}
