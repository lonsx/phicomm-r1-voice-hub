package com.r1.hub.ops;

import com.r1.hub.Hub;
import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.auth.XimalayaDirect;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Locale;

/**
 * 有声书（喜马拉雅纯 Java 直连，对齐蜻蜓 FM，零外部 Docker 依赖）。
 *
 * <p>直连喜马拉雅搜索、分页剧集、{@code /play?type=ximalaya} Range 流代理，
 * 并内置「我的节目」收藏与按书分集进度持久化（{@code r1_prog.json} / {@code r1_book_pos.json}）。</p>
 */
public final class BookAgent {

    private static final int TIMEOUT_MS = 15000;
    private static final int MAX_PROGS = 500;
    private static final int MAX_BOOK_POS = 200;
    private static final String PROG_FILE = "r1_prog.json";
    private static final String POS_FILE = "r1_book_pos.json";
    private static final Object PROG_LOCK = new Object();
    private static JSONArray progCache = null;
    private static JSONObject posCache = null;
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

    /** 播放状态轮询时节流记录当前有声书进度（供"记住上次播放位置"及按书续播） */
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
        String aid = ConfigAgent.getStr("book.lastAlbumId");
        String album = ConfigAgent.getStr("book.lastAlbum");
        int epIdx = ConfigAgent.getInt("book.lastEpIndex", 0);
        String epTitle = ConfigAgent.getStr("book.lastEpTitle");
        if (aid.length() > 0 || album.length() > 0) {
            savePerBookProgress(aid, album, epIdx, epTitle, playingUrl, posMs);
        }
    }

    private static void saveLastBook(String albumId, String album, int epIdx,
                                     String epTitle, String url, long posMs) {
        if (!boolCfg("book.resume", true)) return;
        long safePos = Math.max(0L, posMs);
        JSONObject vals = J.obj();
        if (albumId != null) J.put(vals, "book.lastAlbumId", albumId);
        if (album != null) J.put(vals, "book.lastAlbum", album);
        if (epIdx >= 0) J.put(vals, "book.lastEpIndex", Integer.valueOf(epIdx));
        if (epTitle != null) J.put(vals, "book.lastEpTitle", epTitle);
        if (url != null) J.put(vals, "book.lastUrl", url);
        J.put(vals, "book.lastPosMs", Long.valueOf(safePos));
        lastTrackSaveMs = System.currentTimeMillis();
        ConfigAgent.setAll(vals);
        savePerBookProgress(albumId, album, epIdx, epTitle, url, safePos);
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

    private static String cookie() {
        return ConfigAgent.getStr("book.cookie").trim();
    }

    public static void install(final OpRouter r) {

        /* ---------- 搜索专辑（纯 Java 直连） ---------- */
        r.register("book.search", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String q = args == null ? "" : args.optString("q", "").trim();
                int n = args == null ? 20 : args.optInt("n", 20);
                JSONObject d = J.obj();
                J.put(d, "q", q);
                if (q.length() == 0) {
                    return J.err("", "E_BAD_ARG", "请输入书名或作者", d);
                }
                if (!boolCfg("book.enabled", true)) {
                    return J.err("", "E_DISABLED", "有声书已停用，请在「音源 → 有声书」开启", d);
                }
                JSONArray books = XimalayaDirect.search(q, n, cookie());
                if (books == null) {
                    return J.err("", "E_UPSTREAM", "喜马拉雅搜索接口暂不可达，请检查音箱外网连通性", d);
                }
                J.put(d, "books", books);
                J.put(d, "count", Integer.valueOf(books.length()));
                return J.ok("", d);
            }
        });

        /* ---------- 专辑分集（纯 Java 直连） ---------- */
        r.register("book.episodes", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String albumId = args == null ? "" : args.optString("albumId", args.optString("id", "")).trim();
                JSONObject d = J.obj();
                J.put(d, "albumId", albumId);
                if (albumId.length() == 0) return J.err("", "E_BAD_ARG", "缺少 albumId", d);
                int page = args == null ? 1 : Math.max(1, args.optInt("page", 1));
                int size = args == null ? 30 : Math.max(1, Math.min(200, args.optInt("size", 30)));
                int sort = args == null ? 0 : (args.optInt("sort", 0) == 1 ? 1 : 0);
                JSONArray eps = XimalayaDirect.episodes(albumId, page, size, sort, cookie());
                if (eps == null) return J.err("", "E_UPSTREAM", "喜马拉雅分集接口暂不可达", d);
                J.put(d, "episodes", eps);
                J.put(d, "sort", Integer.valueOf(sort));
                return J.ok("", d);
            }
        });

        /* ---------- 我的书架（转接本地「我的节目」） ---------- */
        r.register("book.books", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String q = args == null ? "" : args.optString("q", "").trim();
                JSONArray all = loadProgs();
                JSONArray filtered = new JSONArray();
                String nk = normBookKey(q);
                for (int i = 0; i < all.length(); i++) {
                    JSONObject it = all.optJSONObject(i);
                    if (it == null) continue;
                    if (nk.length() == 0 || normBookKey(it.optString("album", "")).contains(nk)) {
                        filtered.put(it);
                    }
                }
                JSONObject d = J.obj();
                J.put(d, "books", filtered);
                return J.ok("", d);
            }
        });

        /* ---------- 保存进度（本地持久化） ---------- */
        r.register("book.pos.save", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String id = args == null ? "" : args.optString("id", "").trim();
                int ep = args == null ? 0 : args.optInt("ep", 0);
                int posSec = args == null ? 0 : args.optInt("pos", 0);
                JSONObject d = J.obj();
                if (id.length() == 0) return J.err("", "E_BAD_ARG", "缺少 id", d);
                savePerBookProgress(id, args.optString("album", ""), ep,
                        args.optString("title", ""), args.optString("url", ""), Math.max(0L, posSec * 1000L));
                J.put(d, "saved", Boolean.TRUE);
                return J.ok("", d);
            }
        });

        /* ---------- 喜马拉雅连通性检测（对齐 fm.ping） ---------- */
        r.register("book.ping", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                long t0 = System.currentTimeMillis();
                String ck = cookie();
                JSONArray books = XimalayaDirect.search("三体", 2, ck);
                long ms = System.currentTimeMillis() - t0;
                J.put(d, "source", "ximalaya");
                J.put(d, "ms", Long.valueOf(ms));
                J.put(d, "logged", Boolean.valueOf(ck.length() > 0));
                J.put(d, "nick", ConfigAgent.getStr("auth.ximalaya.nick"));
                if (books == null) {
                    J.put(d, "reachable", Boolean.FALSE);
                    J.put(d, "ok", Boolean.FALSE);
                    return J.err("", "E_UPSTREAM", "无法连接喜马拉雅接口，请检查音箱外网连通性", d);
                }
                J.put(d, "reachable", Boolean.TRUE);
                J.put(d, "ok", Boolean.TRUE);
                J.put(d, "count", Integer.valueOf(books.length()));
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
                String qArg = args == null ? "" : args.optString("q", "").trim();
                String url = args == null ? "" : args.optString("url", "").trim();
                if (resumeReq && qArg.length() == 0 && url.length() == 0) {
                    String reqAid = args == null ? "" : args.optString("albumId", "").trim();
                    JSONObject bp = reqAid.length() > 0 ? getBookProgress(reqAid, "") : null;
                    String lastAid = bp != null ? bp.optString("albumId", reqAid)
                            : (reqAid.length() > 0 ? reqAid : ConfigAgent.getStr("book.lastAlbumId"));
                    String lastAlbum = bp != null ? bp.optString("album", "")
                            : (reqAid.length() > 0 ? args.optString("album", "") : ConfigAgent.getStr("book.lastAlbum"));
                    int lastIdx = bp != null ? bp.optInt("epIndex", 0)
                            : (reqAid.length() > 0 ? 0 : ConfigAgent.getInt("book.lastEpIndex", 0));
                    String lastTitle = bp != null ? bp.optString("epTitle", "")
                            : (reqAid.length() > 0 ? "" : ConfigAgent.getStr("book.lastEpTitle"));
                    String lastUrl = bp != null ? bp.optString("url", "")
                            : (reqAid.length() > 0 ? "" : ConfigAgent.getStr("book.lastUrl"));
                    long rawPos = resumeCfg
                            ? (bp != null ? bp.optLong("posMs", 0L) : (reqAid.length() > 0 ? 0L : longCfg("book.lastPosMs", 0L)))
                            : 0L;
                    long lastPos = rawPos > 5000L ? rawPos - 5000L : rawPos;
                    if (lastUrl.length() == 0 && lastAid.length() == 0) {
                        return J.err("", "E_NOT_FOUND", "还没有有声书收听记录");
                    }
                    if (lastAid.length() > 0 && (lastPos <= 0L || lastUrl.length() == 0)) {
                        JSONObject bp2 = getBookProgress(lastAid, lastAlbum);
                        if (bp2 != null) {
                            if (lastIdx <= 0) lastIdx = bp2.optInt("epIndex", lastIdx);
                            if (lastPos <= 0L) {
                                long p2 = bp2.optLong("posMs", 0L);
                                lastPos = p2 > 5000L ? p2 - 5000L : p2;
                            }
                            if (lastUrl.length() == 0) lastUrl = bp2.optString("url", "");
                            if (lastTitle.length() == 0) lastTitle = bp2.optString("epTitle", "");
                        }
                    }
                    if (autoplay && lastAid.length() > 0) {
                        int page = Math.max(1, (lastIdx / 50) + 1);
                        int localIdx = Math.max(0, lastIdx % 50);
                        JSONArray eps = XimalayaDirect.episodes(lastAid, page, 50, 0, cookie());
                        if ((eps == null || eps.length() == 0) && page > 1) {
                            page = 1;
                            localIdx = 0;
                            eps = XimalayaDirect.episodes(lastAid, 1, 50, 0, cookie());
                        }
                        JSONArray q = buildQueue(eps, lastAlbum);
                        if (q.length() > 0) {
                            int qIdx = Math.max(0, Math.min(localIdx, q.length() - 1));
                            int globalIdx = (page - 1) * 50 + qIdx;
                            JSONObject epObj = q.optJSONObject(qIdx);
                            if (epObj != null && epObj.optString("url", "").length() > 0) {
                                lastUrl = epObj.optString("url", lastUrl);
                                lastTitle = epObj.optString("title", lastTitle);
                            }
                            if (!PCtl.playQueue(q, qIdx)) {
                                return J.err("", "E_NO_PLAYER", "播放器不可用，有声书起播失败");
                            }
                            saveLastBook(lastAid, lastAlbum, globalIdx, lastTitle, lastUrl, lastPos);
                            scheduleSeekIfNeeded(lastPos);
                            JSONObject d = J.obj();
                            J.put(d, "playing", Boolean.TRUE);
                            J.put(d, "resumed", Boolean.TRUE);
                            J.put(d, "title", lastTitle);
                            J.put(d, "album", lastAlbum);
                            J.put(d, "epIndex", Integer.valueOf(globalIdx));
                            J.put(d, "posMs", Long.valueOf(lastPos));
                            return J.ok("", d);
                        }
                    }
                    if (lastUrl.length() == 0) {
                        return J.err("", "E_NOT_FOUND", "有声书播放地址获取失败，请重新搜索点播");
                    }
                    if (!PCtl.playUrl(lastTitle.length() > 0 ? lastTitle : "有声书", lastUrl,
                            lastAlbum.length() > 0 ? lastAlbum : "喜马拉雅", "喜马拉雅有声书")) {
                        return J.err("", "E_NO_PLAYER", "播放器不可用，有声书起播失败");
                    }
                    scheduleSeekIfNeeded(lastPos);
                    JSONObject d = J.obj();
                    J.put(d, "playing", Boolean.TRUE);
                    J.put(d, "resumed", Boolean.TRUE);
                    J.put(d, "title", lastTitle);
                    J.put(d, "posMs", Long.valueOf(lastPos));
                    return J.ok("", d);
                }

                String title = args == null ? "有声书" : args.optString("title", "有声书");
                String author = args == null ? "喜马拉雅" : args.optString("author", "喜马拉雅");
                String album = args == null ? author : args.optString("album", author);
                String albumId = args == null ? "" : args.optString("albumId", "");
                int epIndex = args == null ? 0 : Math.max(0, args.optInt("epIndex", 0));
                JSONArray passedEps = args == null ? null : args.optJSONArray("episodes");

                if (url.length() > 0) {
                    long seekMs = 0L;
                    if (resumeCfg) {
                        JSONObject bp = getBookProgress(albumId, album);
                        if (bp != null && url.equals(bp.optString("url", ""))) {
                            long p = bp.optLong("posMs", 0L);
                            seekMs = p > 5000L ? p - 5000L : p;
                        } else if (url.equals(ConfigAgent.getStr("book.lastUrl"))) {
                            seekMs = longCfg("book.lastPosMs", 0L);
                        }
                    }
                    boolean queued = false;
                    boolean played = false;
                    if (autoplay && passedEps != null && passedEps.length() > 1) {
                        JSONArray q = buildQueue(passedEps, album);
                        if (q.length() > 1) {
                            int idx = Math.max(0, Math.min(epIndex, q.length() - 1));
                            played = PCtl.playQueue(q, idx);
                            queued = true;
                        }
                    }
                    if (!queued) {
                        played = PCtl.playUrl(title, url, author, "喜马拉雅有声书");
                    }
                    if (!played) {
                        return J.err("", "E_NO_PLAYER", "播放器不可用，有声书起播失败");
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

                String q = qArg;
                if (q.length() == 0) return J.err("", "E_BAD_ARG", "缺少 url 或 q");
                if (!boolCfg("book.enabled", true)) {
                    return J.err("", "E_DISABLED", "有声书已停用，请在「音源 → 有声书」开启");
                }
                JSONArray books = XimalayaDirect.search(q, 5, cookie());
                if (books == null || books.length() == 0) {
                    return J.err("", "E_NOT_FOUND", "没有搜到相关喜马拉雅专辑：" + q);
                }
                JSONObject firstBook = books.optJSONObject(0);
                String aid = firstBook == null ? "" : firstBook.optString("id", firstBook.optString("albumId", ""));
                String bookTitle = firstBook == null ? q : firstBook.optString("title", q);
                if (aid.length() == 0) return J.err("", "E_NOT_FOUND", "专辑缺少 ID");
                JSONArray eps = XimalayaDirect.episodes(aid, 1, 50, 0, cookie());
                if (eps == null || eps.length() == 0) {
                    return J.err("", "E_NOT_FOUND", "专辑暂无可播放分集：" + bookTitle);
                }
                JSONArray queue = buildQueue(eps, bookTitle);
                if (queue.length() == 0) return J.err("", "E_NOT_FOUND", "分集缺少播放链接");
                int startIdx = 0;
                long savedRawPos = 0L;
                if (resumeCfg) {
                    JSONObject bp = getBookProgress(aid, bookTitle);
                    if (bp != null) {
                        startIdx = Math.max(0, Math.min(bp.optInt("epIndex", 0), queue.length() - 1));
                        savedRawPos = bp.optLong("posMs", 0L);
                    } else if (aid.equals(ConfigAgent.getStr("book.lastAlbumId"))) {
                        startIdx = Math.max(0, Math.min(ConfigAgent.getInt("book.lastEpIndex", 0), queue.length() - 1));
                        savedRawPos = longCfg("book.lastPosMs", 0L);
                    }
                }
                JSONObject curEp = queue.optJSONObject(startIdx);
                String curTitle = curEp == null ? bookTitle : curEp.optString("title", bookTitle);
                String curUrl = curEp == null ? "" : curEp.optString("url", "");
                long seekMs = savedRawPos > 5000L ? savedRawPos - 5000L : savedRawPos;
                boolean played = (autoplay && queue.length() > 1)
                        ? PCtl.playQueue(queue, startIdx)
                        : PCtl.playUrl(curTitle, curUrl, bookTitle, "喜马拉雅有声书");
                if (!played) {
                    return J.err("", "E_NO_PLAYER", "播放器不可用，有声书起播失败");
                }
                saveLastBook(aid, bookTitle, startIdx, curTitle, curUrl, seekMs);
                scheduleSeekIfNeeded(seekMs);
                JSONObject d = J.obj();
                J.put(d, "albumId", aid);
                J.put(d, "album", bookTitle);
                J.put(d, "epIndex", Integer.valueOf(startIdx));
                J.put(d, "resumedMs", Long.valueOf(seekMs));
                J.put(d, "count", Integer.valueOf(queue.length()));
                J.put(d, "autoplayNext", Boolean.valueOf(autoplay));
                return J.ok("", d);
            }
        });

        /* ---------- 我的节目（有声书收藏 & 按书续播） ---------- */
        r.register("prog.list", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONArray items = loadProgs();
                JSONObject d = J.obj();
                J.put(d, "items", items);
                J.put(d, "count", Integer.valueOf(items.length()));
                return J.ok("", d);
            }
        });

        r.register("prog.has", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String aid = args == null ? "" : args.optString("albumId", "").trim();
                String album = args == null ? "" : args.optString("album", args.optString("title", "")).trim();
                boolean has = findProgIndex(loadProgs(), aid, album) >= 0;
                JSONObject d = J.obj();
                J.put(d, "has", Boolean.valueOf(has));
                return J.ok("", d);
            }
        });

        r.register("prog.add", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return handleProgAdd(args);
            }
        });

        r.register("prog.remove", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return handleProgRemove(args);
            }
        });

        r.register("prog.play", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return handleProgPlay(r, args);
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

    /** 兼容保留：委托给 XimalayaDirect 解析 /revision/play/v1/show 响应 */
    public static JSONArray parseRevisionShowEpisodes(String rawJson, String streamBaseUrl) {
        return XimalayaDirect.parseRevisionShow(rawJson);
    }

    // ==================== 我的节目 & 按书续播持久化 ====================

    private static File hubFile(String name) {
        File dir = Hub.filesDir();
        if (dir == null) dir = new File(System.getProperty("java.io.tmpdir", "/tmp"));
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, name);
    }

    private static String normBookKey(String s) {
        if (s == null) return "";
        return s.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{Punct}《》【】]+", "");
    }

    private static JSONObject loadPosMap() {
        synchronized (PROG_LOCK) {
            if (posCache != null) {
                try { return new JSONObject(posCache.toString()); } catch (Throwable ignore) { }
            }
            File f = hubFile(POS_FILE);
            if (!f.exists()) {
                posCache = new JSONObject();
                return new JSONObject();
            }
            try {
                posCache = new JSONObject(readFileUtf8(f));
            } catch (Throwable t) {
                posCache = new JSONObject();
            }
            try { return new JSONObject(posCache.toString()); } catch (Throwable t) { return new JSONObject(); }
        }
    }

    private static void savePosMap(JSONObject map) {
        synchronized (PROG_LOCK) {
            posCache = map;
            writeFileUtf8(hubFile(POS_FILE), map.toString());
        }
    }

    private static void savePerBookProgress(String albumId, String album, int epIdx,
                                            String epTitle, String url, long posMs) {
        String key = (albumId != null && albumId.trim().length() > 0)
                ? ("id:" + albumId.trim())
                : ("name:" + normBookKey(album));
        if ("id:".equals(key) || "name:".equals(key)) return;
        synchronized (PROG_LOCK) {
            JSONObject map = loadPosMap();
            JSONObject row = J.obj();
            J.put(row, "albumId", albumId == null ? "" : albumId.trim());
            J.put(row, "album", album == null ? "" : album.trim());
            J.put(row, "epIndex", Integer.valueOf(Math.max(0, epIdx)));
            J.put(row, "epTitle", epTitle == null ? "" : epTitle.trim());
            J.put(row, "url", url == null ? "" : url.trim());
            J.put(row, "posMs", Long.valueOf(Math.max(0L, posMs)));
            J.put(row, "updatedAt", Long.valueOf(System.currentTimeMillis()));
            J.put(map, key, row);
            if (map.length() > MAX_BOOK_POS) {
                String oldestKey = null;
                long oldestTs = Long.MAX_VALUE;
                java.util.Iterator<String> it = map.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    JSONObject o = map.optJSONObject(k);
                    long ts = o == null ? 0L : o.optLong("updatedAt", 0L);
                    if (ts < oldestTs) { oldestTs = ts; oldestKey = k; }
                }
                if (oldestKey != null) map.remove(oldestKey);
            }
            savePosMap(map);
        }

        // 同步更新「我的节目」中对应书籍的播放进度
        synchronized (PROG_LOCK) {
            JSONArray progs = loadProgs();
            int idx = findProgIndex(progs, albumId, album);
            if (idx >= 0) {
                JSONObject p = progs.optJSONObject(idx);
                if (p != null) {
                    J.put(p, "epIndex", Integer.valueOf(Math.max(0, epIdx)));
                    J.put(p, "epTitle", epTitle == null ? "" : epTitle.trim());
                    J.put(p, "url", url == null ? "" : url.trim());
                    J.put(p, "posMs", Long.valueOf(Math.max(0L, posMs)));
                    J.put(p, "updatedAt", Long.valueOf(System.currentTimeMillis()));
                    saveProgs(progs);
                }
            }
        }
    }

    private static JSONObject getBookProgress(String albumId, String album) {
        JSONObject map = loadPosMap();
        if (albumId != null && albumId.trim().length() > 0) {
            JSONObject hit = map.optJSONObject("id:" + albumId.trim());
            if (hit != null) return hit;
        }
        String nk = normBookKey(album);
        if (nk.length() > 0) {
            JSONObject hit = map.optJSONObject("name:" + nk);
            if (hit != null) return hit;
            java.util.Iterator<String> it = map.keys();
            while (it.hasNext()) {
                JSONObject o = map.optJSONObject(it.next());
                if (o != null && nk.equals(normBookKey(o.optString("album", "")))) return o;
            }
        }
        JSONArray progs = loadProgs();
        int pIdx = findProgIndex(progs, albumId, album);
        return pIdx >= 0 ? progs.optJSONObject(pIdx) : null;
    }

    private static JSONArray loadProgs() {
        synchronized (PROG_LOCK) {
            if (progCache != null) return cloneJsonArr(progCache);
            File f = hubFile(PROG_FILE);
            if (!f.exists()) {
                progCache = new JSONArray();
                return new JSONArray();
            }
            try {
                progCache = new JSONArray(readFileUtf8(f));
            } catch (Throwable t) {
                progCache = new JSONArray();
            }
            return cloneJsonArr(progCache);
        }
    }

    private static void saveProgs(JSONArray arr) {
        synchronized (PROG_LOCK) {
            progCache = cloneJsonArr(arr);
            writeFileUtf8(hubFile(PROG_FILE), progCache.toString());
        }
    }

    private static int findProgIndex(JSONArray arr, String albumId, String album) {
        String aid = albumId == null ? "" : albumId.trim();
        String nk = normBookKey(album);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject it = arr.optJSONObject(i);
            if (it == null) continue;
            String ia = it.optString("albumId", "").trim();
            if (aid.length() > 0 && ia.length() > 0 && aid.equals(ia)) return i;
            if (nk.length() > 0 && nk.equals(normBookKey(it.optString("album", "")))) return i;
        }
        return -1;
    }

    private static JSONObject handleProgAdd(JSONObject args) {
        boolean cur = args == null || args.optBoolean("current", true);
        String aid = args == null ? "" : args.optString("albumId", args.optString("id", "")).trim();
        String album = args == null ? "" : args.optString("album", args.optString("title", "")).trim();
        String anchor = args == null ? "" : args.optString("anchor", "").trim();
        String cover = args == null ? "" : args.optString("cover", "").trim();
        int epIdx = args == null ? -1 : args.optInt("epIndex", -1);
        String epTitle = args == null ? "" : args.optString("epTitle", "").trim();
        String url = args == null ? "" : args.optString("url", "").trim();
        long posMs = args == null ? -1L : args.optLong("posMs", -1L);

        if (cur && aid.length() == 0 && album.length() == 0) {
            aid = ConfigAgent.getStr("book.lastAlbumId").trim();
            album = ConfigAgent.getStr("book.lastAlbum").trim();
            epIdx = ConfigAgent.getInt("book.lastEpIndex", 0);
            epTitle = ConfigAgent.getStr("book.lastEpTitle").trim();
            url = ConfigAgent.getStr("book.lastUrl").trim();
            posMs = longCfg("book.lastPosMs", 0L);
        }
        if (aid.length() == 0 && album.length() == 0) {
            return J.err("", "E_NOT_FOUND", "当前没有正在播放或最近播放的有声书可收藏");
        }
        if (album.length() == 0) album = "未知有声书 " + aid;
        if (epIdx < 0) epIdx = 0;
        if (posMs < 0L) {
            JSONObject bp = getBookProgress(aid, album);
            posMs = bp == null ? 0L : bp.optLong("posMs", 0L);
        }

        synchronized (PROG_LOCK) {
            JSONArray arr = loadProgs();
            int idx = findProgIndex(arr, aid, album);
            if (idx >= 0) {
                JSONObject ex = arr.optJSONObject(idx);
                if (ex != null) {
                    if (epTitle.length() > 0) J.put(ex, "epTitle", epTitle);
                    if (url.length() > 0) J.put(ex, "url", url);
                    if (cover.length() > 0) J.put(ex, "cover", cover);
                    if (anchor.length() > 0) J.put(ex, "anchor", anchor);
                    J.put(ex, "epIndex", Integer.valueOf(epIdx));
                    J.put(ex, "posMs", Long.valueOf(posMs));
                    J.put(ex, "updatedAt", Long.valueOf(System.currentTimeMillis()));
                    saveProgs(arr);
                }
                JSONObject d = J.obj();
                J.put(d, "added", Boolean.FALSE);
                J.put(d, "album", album);
                J.put(d, "count", Integer.valueOf(arr.length()));
                J.put(d, "items", arr);
                return J.ok("", d);
            }
            if (arr.length() >= MAX_PROGS) {
                return J.err("", "E_LIMIT", "我的节目收藏数量已达上限");
            }
            JSONObject entry = J.obj();
            J.put(entry, "albumId", aid);
            J.put(entry, "album", album);
            J.put(entry, "anchor", anchor);
            J.put(entry, "cover", cover);
            J.put(entry, "epIndex", Integer.valueOf(epIdx));
            J.put(entry, "epTitle", epTitle);
            J.put(entry, "url", url);
            J.put(entry, "posMs", Long.valueOf(Math.max(0L, posMs)));
            J.put(entry, "updatedAt", Long.valueOf(System.currentTimeMillis()));
            JSONArray next = new JSONArray();
            next.put(entry);
            for (int i = 0; i < arr.length(); i++) next.put(arr.opt(i));
            saveProgs(next);
            JSONObject d = J.obj();
            J.put(d, "added", Boolean.TRUE);
            J.put(d, "album", album);
            J.put(d, "count", Integer.valueOf(next.length()));
            J.put(d, "items", next);
            return J.ok("", d);
        }
    }

    private static JSONObject handleProgRemove(JSONObject args) {
        String aid = args == null ? "" : args.optString("albumId", args.optString("id", "")).trim();
        String album = args == null ? "" : args.optString("album", args.optString("title", "")).trim();
        if ((args == null || args.optBoolean("current", false)) && aid.length() == 0 && album.length() == 0) {
            aid = ConfigAgent.getStr("book.lastAlbumId").trim();
            album = ConfigAgent.getStr("book.lastAlbum").trim();
        }
        synchronized (PROG_LOCK) {
            JSONArray arr = loadProgs();
            int idx = findProgIndex(arr, aid, album);
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                if (i != idx) next.put(arr.opt(i));
            }
            if (idx >= 0) saveProgs(next);
            JSONObject d = J.obj();
            J.put(d, "removed", Boolean.valueOf(idx >= 0));
            J.put(d, "count", Integer.valueOf(next.length()));
            J.put(d, "items", next);
            return J.ok("", d);
        }
    }

    private static JSONObject handleProgPlay(OpRouter r, JSONObject args) {
        String aid = args == null ? "" : args.optString("albumId", args.optString("id", "")).trim();
        String q = args == null ? "" : args.optString("q", args.optString("album", "")).trim();
        JSONArray arr = loadProgs();
        if (arr.length() == 0) {
            return J.err("", "E_NOT_FOUND", "「我的节目」还是空的，播书时说「收藏这本书」即可加入");
        }
        JSONObject target = null;
        int idx = findProgIndex(arr, aid, q);
        if (idx >= 0) {
            target = arr.optJSONObject(idx);
        } else if (q.length() > 0) {
            String nk = normBookKey(q);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject it = arr.optJSONObject(i);
                if (it != null && normBookKey(it.optString("album", "")).contains(nk)) {
                    target = it;
                    break;
                }
            }
        } else {
            target = arr.optJSONObject(0);
        }
        if (target == null) {
            return J.err("", "E_NOT_FOUND", "在「我的节目」里没有找到：" + q);
        }
        String tAid = target.optString("albumId", "").trim();
        String tAlbum = target.optString("album", "").trim();
        int tEp = Math.max(0, target.optInt("epIndex", 0));
        long rawPos = Math.max(0L, target.optLong("posMs", 0L));
        long seekMs = rawPos > 5000L ? rawPos - 5000L : rawPos;
        String tUrl = target.optString("url", "").trim();
        String tEpTitle = target.optString("epTitle", tAlbum).trim();
        boolean autoplay = boolCfg("book.autoplayNext", true);
        if (autoplay && tAid.length() > 0) {
            JSONArray eps = XimalayaDirect.episodes(tAid, 1, 50, 0, cookie());
            JSONArray queue = buildQueue(eps, tAlbum);
            if (queue.length() > 0) {
                int playIdx = Math.max(0, Math.min(tEp, queue.length() - 1));
                JSONObject ep = queue.optJSONObject(playIdx);
                if (ep != null && ep.optString("url", "").length() > 0) {
                    tUrl = ep.optString("url", tUrl);
                    tEpTitle = ep.optString("title", tEpTitle);
                }
                PCtl.playQueue(queue, playIdx);
                saveLastBook(tAid, tAlbum, playIdx, tEpTitle, tUrl, seekMs);
                scheduleSeekIfNeeded(seekMs);
                JSONObject d = J.obj();
                J.put(d, "playing", Boolean.TRUE);
                J.put(d, "album", tAlbum);
                J.put(d, "title", tEpTitle);
                J.put(d, "epIndex", Integer.valueOf(playIdx));
                J.put(d, "resumedMs", Long.valueOf(seekMs));
                J.put(d, "spoken", "正在继续播放收藏有声书 " + tAlbum);
                return J.ok("", d);
            }
        }
        if (tUrl.length() > 0) {
            PCtl.playUrl(tEpTitle, tUrl, tAlbum, "喜马拉雅有声书");
            saveLastBook(tAid, tAlbum, tEp, tEpTitle, tUrl, seekMs);
            scheduleSeekIfNeeded(seekMs);
            JSONObject d = J.obj();
            J.put(d, "playing", Boolean.TRUE);
            J.put(d, "album", tAlbum);
            J.put(d, "title", tEpTitle);
            J.put(d, "spoken", "正在继续播放 " + tAlbum);
            return J.ok("", d);
        }
        if (tAlbum.length() > 0) {
            JSONObject fwd = J.obj();
            J.put(fwd, "q", tAlbum);
            J.put(fwd, "resume", Boolean.TRUE);
            JSONObject req = J.obj();
            J.put(req, "op", "book.play");
            J.put(req, "args", fwd);
            return r.dispatch(req.toString());
        }
        return J.err("", "E_NOT_FOUND", "节目缺少可播放链接");
    }

    private static String readFileUtf8(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        } finally {
            in.close();
        }
    }

    private static void writeFileUtf8(File f, String content) {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try {
            FileOutputStream fos = new FileOutputStream(tmp);
            try {
                fos.write(content.getBytes("UTF-8"));
            } finally {
                fos.close();
            }
            if (!tmp.renameTo(f)) {
                f.delete();
                tmp.renameTo(f);
            }
        } catch (Throwable t) {
            try { tmp.delete(); } catch (Throwable ignore) { }
            L.w("BookAgent 写入文件失败 " + f.getName() + ": " + t.getMessage());
        }
    }

    private static JSONArray cloneJsonArr(JSONArray src) {
        JSONArray out = new JSONArray();
        if (src == null) return out;
        for (int i = 0; i < src.length(); i++) {
            JSONObject it = src.optJSONObject(i);
            if (it != null) {
                try { out.put(new JSONObject(it.toString())); }
                catch (Throwable t) { out.put(it); }
            }
        }
        return out;
    }
}
