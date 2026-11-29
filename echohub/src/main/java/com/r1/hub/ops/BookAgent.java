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
                String path = "/api/ab/episodes?albumId=" + enc(albumId);
                if (args.has("page")) path += "&page=" + args.optInt("page", 1);
                if (args.has("size")) path += "&size=" + args.optInt("size", 30);
                JSONObject resp = get(b, path);
                if (resp == null) return J.err("", "E_UPSTREAM", "有声书服务没应答", d);
                J.put(d, "episodes", resp.optJSONArray("episodes"));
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
                        JSONObject er = get(b, "/api/ab/episodes?albumId=" + enc(lastAid) + "&page=1&size=30");
                        JSONArray eps = er == null ? null : er.optJSONArray("episodes");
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
                JSONObject er = get(b, "/api/ab/episodes?albumId=" + enc(aid) + "&page=1&size=30");
                JSONArray eps = er == null ? null : er.optJSONArray("episodes");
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

    // ==================== 极简 HTTP（只用 GET + JSON） ====================

    private static String enc(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (Throwable t) {
            return s;
        }
    }

    /** GET 并解析为 JSONObject；任何失败返回 null（调用方统一回 E_UPSTREAM） */
    private static JSONObject get(String baseUrl, String path) {
        try {
            URI u = new URI(baseUrl + path);
            String host = u.getHost();
            int port = u.getPort() > 0 ? u.getPort() : 80;
            String reqPath = u.getRawPath() + (u.getRawQuery() == null ? "" : "?" + u.getRawQuery());
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(host, port), TIMEOUT_MS);
                s.setSoTimeout(TIMEOUT_MS);
                String req = "GET " + reqPath + " HTTP/1.1\r\n"
                        + "Host: " + host + (port == 80 ? "" : ":" + port) + "\r\n"
                        + "Connection: close\r\n"
                        + "Accept: application/json\r\n\r\n";
                OutputStream os = s.getOutputStream();
                os.write(req.getBytes("UTF-8"));
                os.flush();

                InputStream is = s.getInputStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 4 * 1024 * 1024) break;  // 防跑飞
                }
                String raw = new String(bos.toByteArray(), "UTF-8");
                int sp = raw.indexOf("\r\n\r\n");
                String body = sp >= 0 ? raw.substring(sp + 4) : raw;
                body = body.trim();
                if (body.length() == 0) return null;
                return new JSONObject(body);
            } finally {
                try { s.close(); } catch (Throwable ignore) { }
            }
        } catch (Throwable t) {
            L.w("BookAgent GET 失败 " + baseUrl + path + " " + t);
            return null;
        }
    }
}
