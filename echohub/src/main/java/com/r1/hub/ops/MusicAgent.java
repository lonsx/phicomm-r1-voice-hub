package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.auth.NetEaseDirect;
import com.r1.hub.auth.QqDirect;
import com.r1.hub.net.TlsHttp;
import org.json.JSONArray;
import org.json.JSONObject;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 音乐聚合与在线曲库控制（对齐并超越小飞新 UI 能力，完全本地/直连，零云端锁定）：
 *
 * <ul>
 *   <li>{@code music.search} —— 多源聚合 / 分源搜索（网易云 / QQ / 酷我 / Navidrome）</li>
 *   <li>{@code music.demand} —— 一键点播（按音源优先级自动搜并跳过无链接曲目，直推音箱）</li>
 *   <li>{@code music.play} / {@code music.insertNext} / {@code music.queue.add} —— 播控与下一首插队</li>
 *   <li>{@code music.hot} —— 官方热歌榜 / 新歌榜 / 飙升榜（5 分钟内存缓存 + 一键播整榜）</li>
 *   <li>{@code music.playlists} / {@code music.playlist.tracks} —— 用户歌单与推荐歌单浏览点播</li>
 *   <li>{@code music.lyrics} —— LRC 逐句歌词抓取（支撑封面/动态歌词切换）</li>
 *   <li>{@code music.sources.get/set} —— 快捷调整音源开关与优先级顺序</li>
 *   <li>{@code sleep.timer.get/set} —— 睡眠定时暂停（可选同时熄灭氛围灯）</li>
 * </ul>
 */
public final class MusicAgent {

    private static final long CACHE_TTL_MS = 5 * 60 * 1000L;
    private static final long QQ_SIP_TTL_MS = 30 * 60 * 1000L;
    private static final int DEMAND_TRY_CANDIDATES = 8;
    private static final int QUEUE_RESOLVE_LIMIT = 25;
    private static final Pattern P_ASR_CN_NUM = Pattern.compile("(?<!\\d)(\\d{1,2})(?=[年月天号岁次里步层首只双倍个])");

    /** 共享守护线程池：避免每次搜歌/取链/探活反复创建与销毁固定线程池 */
    private static final java.util.concurrent.ThreadPoolExecutor SHARED_IO_POOL;
    private static volatile String cachedQqSip = "";
    private static volatile long cachedQqSipExpireMs = 0L;

    static {
        java.util.concurrent.ThreadPoolExecutor exec = new java.util.concurrent.ThreadPoolExecutor(
                4, 8, 30L, TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<Runnable>(128),
                new java.util.concurrent.ThreadFactory() {
                    private final java.util.concurrent.atomic.AtomicInteger seq =
                            new java.util.concurrent.atomic.AtomicInteger(0);
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "hub-io-" + seq.incrementAndGet());
                        t.setDaemon(true);
                        return t;
                    }
                },
                new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
        exec.allowCoreThreadTimeOut(true);
        SHARED_IO_POOL = exec;
    }

    static <T> Future<T> submitSharedIo(Callable<T> task) {
        return SHARED_IO_POOL.submit(task);
    }

    private static final Map<String, CacheEntry> HOT_CACHE = new ConcurrentHashMap<String, CacheEntry>();
    private static final Map<String, JSONObject> LX_SONG_INFO_CACHE = Collections.synchronizedMap(
            new LinkedHashMap<String, JSONObject>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, JSONObject> eldest) {
                    return size() > 400;
                }
            });
    private static final List<String> RECENT_RANDOM_KEYS = Collections.synchronizedList(new ArrayList<String>());

    private static final Object SLEEP_LOCK = new Object();
    private static Timer sleepTimer;
    private static volatile long sleepEndAtMs = 0L;
    private static volatile boolean sleepOffLight = false;

    private static final class CacheEntry {
        final long ts;
        final JSONArray items;
        CacheEntry(long ts, JSONArray items) {
            this.ts = ts;
            this.items = items;
        }
    }

    private MusicAgent() { }

    public static void install(OpRouter r) {

        r.register("music.search", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String q = args.optString("q", args.optString("keyword", "")).trim();
                if (q.length() == 0) return J.err("", "E_BAD_ARG", "请输入歌名或歌手");
                String src = args.optString("source", "all").trim().toLowerCase();
                int limit = clamp(args.optInt("limit", 20), 1, 50);

                JSONArray items = searchMulti(q, src, limit);
                JSONObject d = J.obj();
                J.put(d, "q", q);
                J.put(d, "source", src);
                J.put(d, "items", items);
                J.put(d, "count", Integer.valueOf(items.length()));
                return J.ok("", d);
            }
        });

        r.register("music.demand", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String q = args.optString("q", args.optString("keyword", "")).trim();
                if (q.length() == 0) return J.err("", "E_BAD_ARG", "请输入要点播的歌名或歌手");
                String src = args.optString("source", "all").trim().toLowerCase();
                String mode = args.optString("mode", "play").trim().toLowerCase();

                Map<JSONObject, Integer> inSrcRanks = new java.util.IdentityHashMap<JSONObject, Integer>();
                JSONArray candidates = searchDemandPool(q, src, 10, inSrcRanks);
                String zhQ = normalizeAsrMusicQuery(q);
                if (!zhQ.equals(q)) {
                    JSONArray extra = searchDemandPool(zhQ, src, 10, inSrcRanks);
                    candidates = mergeUniqueTracks(candidates, extra);
                }
                if (candidates.length() == 0) {
                    return J.err("", "E_NOT_FOUND", "未搜到「" + q + "」相关歌曲");
                }
                candidates = rankDemandCandidates(q, zhQ, candidates, inSrcRanks);
                JSONObject picked = null;
                int tried = Math.min(candidates.length(), DEMAND_TRY_CANDIDATES);
                for (int i = 0; i < tried; i++) {
                    JSONObject it = candidates.optJSONObject(i);
                    if (it == null) continue;
                    String url = resolveTrackUrl(it);
                    if (url.length() > 0) {
                        picked = cloneObj(it);
                        J.put(picked, "url", url);
                        break;
                    }
                }
                if (picked == null) {
                    return J.err("", "E_NO_URL", "搜到结果但均暂无可播音频链接（可能需要会员或换音源）");
                }
                if (!PCtl.available()) {
                    return J.err("", PCtl.E_NO_PLAYER, PCtl.unavailableReason());
                }

                boolean ok;
                if ("next".equals(mode)) {
                    ok = PCtl.insertNext(
                            picked.optString("title", ""),
                            picked.optString("url", ""),
                            picked.optString("artist", ""),
                            picked.optString("album", ""),
                            picked.optString("id", ""));
                } else {
                    JSONArray qArr = new JSONArray();
                    qArr.put(picked);
                    ok = PCtl.playQueue(qArr, 0);
                }
                if (!ok) return J.err("", PCtl.E_NO_API, "点播下发播放器失败");

                JSONObject d = J.obj();
                J.put(d, "track", picked);
                J.put(d, "mode", mode);
                return J.ok("", d);
            }
        });

        r.register("music.play", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                if (!PCtl.available()) {
                    return J.err("", PCtl.E_NO_PLAYER, PCtl.unavailableReason());
                }
                JSONArray items = args.optJSONArray("items");
                if (items != null && items.length() > 0) {
                    int idx = clamp(args.optInt("index", 0), 0, items.length() - 1);
                    JSONArray resolved = resolveBatch(items, idx, QUEUE_RESOLVE_LIMIT);
                    if (resolved.length() == 0) {
                        return J.err("", "E_NO_URL", "所选曲目均暂无可用播放链接（可尝试登录账号或切换音源）");
                    }
                    int startIdx = 0;
                    JSONObject tgt = items.optJSONObject(idx);
                    String targetId = tgt != null ? tgt.optString("id", "").trim() : "";
                    String targetSrc = tgt != null ? tgt.optString("source", "").trim() : "";
                    String targetTitle = tgt != null ? tgt.optString("title", "") : "";
                    for (int i = 0; i < resolved.length(); i++) {
                        JSONObject rIt = resolved.optJSONObject(i);
                        if (rIt == null) continue;
                        if (targetId.length() > 0
                                && targetId.equals(rIt.optString("id", "").trim())
                                && (targetSrc.length() == 0 || targetSrc.equals(rIt.optString("source", "").trim()))) {
                            startIdx = i;
                            break;
                        }
                        if (targetId.length() == 0 && targetTitle.equals(rIt.optString("title", ""))) {
                            startIdx = i;
                            break;
                        }
                    }
                    boolean ok = PCtl.playQueue(resolved, startIdx);
                    if (!ok) return J.err("", PCtl.E_NO_API, "推流队列到播放器失败");
                    JSONObject d = J.obj();
                    J.put(d, "count", Integer.valueOf(resolved.length()));
                    J.put(d, "index", Integer.valueOf(startIdx));
                    J.put(d, "track", resolved.optJSONObject(startIdx));
                    return J.ok("", d);
                }

                JSONObject item = args.optJSONObject("item");
                if (item == null) item = args;
                String url = resolveTrackUrl(item);
                if (url.length() == 0) {
                    return J.err("", "E_NO_URL", "该歌曲暂无可播链接（VIP 限制或音源未配置）");
                }
                JSONObject track = cloneObj(item);
                J.put(track, "url", url);
                JSONArray single = new JSONArray();
                single.put(track);
                boolean ok = PCtl.playQueue(single, 0);
                if (!ok) return J.err("", PCtl.E_NO_API, "播放器拒绝播放请求");
                JSONObject d = J.obj();
                J.put(d, "track", track);
                return J.ok("", d);
            }
        });

        r.register("music.insertNext", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                if (!PCtl.available()) {
                    return J.err("", PCtl.E_NO_PLAYER, PCtl.unavailableReason());
                }
                JSONObject item = args.optJSONObject("item");
                if (item == null) item = args;
                String url = resolveTrackUrl(item);
                if (url.length() == 0) {
                    return J.err("", "E_NO_URL", "该歌曲暂无可用链接");
                }
                boolean ok = PCtl.insertNext(
                        item.optString("title", ""),
                        url,
                        item.optString("artist", ""),
                        item.optString("album", ""),
                        item.optString("id", ""));
                if (!ok) return J.err("", PCtl.E_NO_API, "下一首插队失败");
                JSONObject d = J.obj();
                J.put(d, "title", item.optString("title", ""));
                return J.ok("", d);
            }
        });

        r.register("music.queue.add", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                if (!PCtl.available()) {
                    return J.err("", PCtl.E_NO_PLAYER, PCtl.unavailableReason());
                }
                JSONObject item = args.optJSONObject("item");
                if (item == null) item = args;
                String url = resolveTrackUrl(item);
                if (url.length() == 0) {
                    return J.err("", "E_NO_URL", "该歌曲暂无可用链接");
                }
                JSONObject st = PCtl.state();
                JSONArray curQ = st.optJSONArray("queue");
                JSONArray nextQ = new JSONArray();
                if (curQ != null) {
                    for (int i = 0; i < curQ.length(); i++) {
                        JSONObject row = curQ.optJSONObject(i);
                        if (row != null) nextQ.put(row);
                    }
                }
                JSONObject add = cloneObj(item);
                J.put(add, "url", url);
                nextQ.put(add);

                // 如果原本有在播歌曲，优先直接 insertNext，避免打断当前正在播的进度；队列为空则新建播放
                boolean ok;
                if (curQ != null && curQ.length() > 0 && st.optBoolean("playing", false)) {
                    ok = PCtl.insertNext(
                            add.optString("title", ""), url,
                            add.optString("artist", ""), add.optString("album", ""),
                            add.optString("id", ""));
                } else {
                    ok = PCtl.playQueue(nextQ, Math.max(0, nextQ.length() - 1));
                }
                if (!ok) return J.err("", PCtl.E_NO_API, "加入队列失败");
                JSONObject d = J.obj();
                J.put(d, "title", add.optString("title", ""));
                return J.ok("", d);
            }
        });

        r.register("music.hot", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String src = args.optString("source", "netease").trim().toLowerCase();
                if (src.length() == 0) src = "netease";
                if (!isGoMusicAggMode() && !"qq".equals(src)) src = "netease";
                String board = args.optString("board", "hot").trim().toLowerCase();
                if (!"new".equals(board) && !"soar".equals(board)) board = "hot";
                int limit = clamp(args.optInt("limit", 30), 1, 60);
                boolean force = args.optBoolean("force", false);

                String key = src + ":" + board + ":" + limit;
                CacheEntry ce = force ? null : HOT_CACHE.get(key);
                long now = System.currentTimeMillis();
                JSONArray items;
                if (ce != null && now - ce.ts < CACHE_TTL_MS && ce.items.length() > 0) {
                    items = sliceArr(ce.items, limit);
                } else {
                    items = fetchHot(src, board, limit);
                    if (items.length() > 0) {
                        HOT_CACHE.put(key, new CacheEntry(now, items));
                    }
                }
                JSONObject d = J.obj();
                J.put(d, "source", src);
                J.put(d, "board", board);
                J.put(d, "items", items);
                J.put(d, "count", Integer.valueOf(items.length()));
                if (items.length() == 0) {
                    return J.err("", "E_UPSTREAM", "当前榜单暂不可用，请检查音箱外网连通性或稍后重试", d);
                }
                return J.ok("", d);
            }
        });

        r.register("music.playlists", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String src = args.optString("source", "netease").trim().toLowerCase();
                JSONObject res = fetchPlaylists(src);
                return J.ok("", res);
            }
        });

        r.register("music.playlist.tracks", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String src = args.optString("source", "netease").trim().toLowerCase();
                String id = args.optString("id", "").trim();
                if (id.length() == 0) return J.err("", "E_BAD_ARG", "缺少歌单 id");
                JSONArray items = fetchPlaylistTracks(src, id);
                JSONObject d = J.obj();
                J.put(d, "source", src);
                J.put(d, "id", id);
                J.put(d, "items", items);
                J.put(d, "count", Integer.valueOf(items.length()));
                if (items.length() == 0) {
                    return J.err("", "E_EMPTY", "该歌单暂无曲目或账号未授权查看", d);
                }
                return J.ok("", d);
            }
        });

        r.register("music.lyrics", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String title = args.optString("title", "").trim();
                String artist = args.optString("artist", "").trim();
                String id = args.optString("id", "").trim();
                String src = args.optString("source", "").trim().toLowerCase();
                if (title.length() == 0 && id.length() == 0) {
                    return J.err("", "E_BAD_ARG", "缺少歌曲名或 id");
                }
                JSONObject res = fetchLyrics(title, artist, src, id);
                return J.ok("", res);
            }
        });

        r.register("music.sources.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return J.ok("", sourceSnapshot());
            }
        });

        r.register("music.sources.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject vals = J.obj();
                if (args.has("order")) {
                    String ord = normOrder(args.optString("order", ""));
                    if (ord.length() > 0) J.put(vals, "music.order", ord);
                }
                String[] srcs = {"netease", "qq", "kuwo", "navidrome"};
                for (int i = 0; i < srcs.length; i++) {
                    String s = srcs[i];
                    String cfgKey = "navidrome".equals(s) ? "music.local.enabled" : ("music." + s + ".enabled");
                    if (args.has(s)) {
                        J.put(vals, cfgKey, Boolean.valueOf(args.optBoolean(s, false)));
                    }
                }
                if (vals.length() > 0) {
                    String err = ConfigAgent.setAll(vals);
                    if (err != null) return J.err("", err, "保存音源状态失败");
                }
                return J.ok("", sourceSnapshot());
            }
        });

        r.register("sleep.timer.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return J.ok("", sleepSnapshot());
            }
        });

        r.register("sleep.timer.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int min = args.optInt("minutes", 0);
                boolean offLight = args.optBoolean("offLight", false);
                if (min < 0 || min > 480) {
                    return J.err("", "E_BAD_ARG", "定时分钟数需在 0~480 之间");
                }
                setSleepTimer(min, offLight);
                return J.ok("", sleepSnapshot());
            }
        });

        r.register("music.source.switch", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String src = args.optString("source", "").trim().toLowerCase();
                return switchSource(src);
            }
        });

        r.register("music.special.play", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String kind = args.optString("kind", "daily").trim().toLowerCase();
                String q = args.optString("q", "").trim();
                return playSpecial(kind, q);
            }
        });

        r.register("music.podcast.search", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String q = args.optString("q", "").trim();
                if (q.isEmpty()) return J.err("", "E_BAD_ARG", "请输入播客关键字");
                int limit = clamp(args.optInt("limit", 15), 1, 30);
                JSONArray items = searchPodcasts(q, limit);
                JSONObject d = J.obj();
                J.put(d, "q", q);
                J.put(d, "items", items);
                J.put(d, "count", Integer.valueOf(items.length()));
                return J.ok("", d);
            }
        });

        r.register("music.play.artist", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String artist = args.optString("artist", args.optString("q", "")).trim();
                if (artist.isEmpty()) return J.err("", "E_BAD_ARG", "请说明要听哪位歌手");
                int count = clamp(args.optInt("count", 12), 1, QUEUE_RESOLVE_LIMIT);
                return playArtist(artist, count);
            }
        });

        r.register("music.random", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int count = clamp(args.optInt("count", 12), 1, QUEUE_RESOLVE_LIMIT);
                boolean onlineOnly = args.optBoolean("onlineOnly", true);
                return playOnlineRandom(count, onlineOnly);
            }
        });
    }

    // ==================== 音源配置与快照 ====================

    private static JSONObject sourceSnapshot() {
        String order = normOrder(ConfigAgent.getStr("music.order"));
        if (order.length() == 0) order = "netease,qq,kuwo,navidrome";
        String onlineMode = ConfigAgent.str("music.online.mode", "device");
        String aggApi = aggApiBase();
        boolean applicable = !"docker_agg".equals(onlineMode);

        JSONObject d = J.obj();
        J.put(d, "order", order);
        J.put(d, "onlineMode", onlineMode);
        J.put(d, "aggProvider", ConfigAgent.str("music.agg.provider", "gomusic"));
        J.put(d, "aggHasApi", Boolean.valueOf(aggApi.length() > 0));
        J.put(d, "applicable", Boolean.valueOf(applicable));
        if (!applicable) {
            J.put(d, "note", "当前在线音乐为「聚合音乐 API」模式，分平台开关与优先级排序不适用。");
        }
        JSONArray list = new JSONArray();
        String[] parts = order.split(",");
        for (int i = 0; i < parts.length; i++) {
            String id = parts[i].trim();
            if (id.length() == 0) continue;
            JSONObject item = J.obj();
            J.put(item, "id", id);
            J.put(item, "name", sourceLabel(id));
            boolean en = "navidrome".equals(id)
                    ? ConfigAgent.getBool("music.local.enabled")
                    : ConfigAgent.getBool("music." + id + ".enabled");
            J.put(item, "enabled", Boolean.valueOf(en));
            if ("netease".equals(id) || "qq".equals(id) || "kuwo".equals(id)) {
                String mode = ConfigAgent.str("music." + id + ".mode", "device");
                String uid = ConfigAgent.getStr("auth." + id + ".uid");
                String nick = ConfigAgent.getStr("auth." + id + ".nick");
                String api = ConfigAgent.getStr("music." + id + ".api");
                J.put(item, "mode", mode);
                J.put(item, "loggedIn", Boolean.valueOf(uid.length() > 0));
                J.put(item, "nick", nick);
                J.put(item, "hasApi", Boolean.valueOf(api.length() > 0));
            } else if ("navidrome".equals(id)) {
                J.put(item, "hasApi", Boolean.valueOf(ConfigAgent.getStr("music.local.url").length() > 0));
            }
            list.put(item);
        }
        J.put(d, "sources", list);
        return d;
    }

    private static String sourceLabel(String id) {
        if ("netease".equals(id)) return "网易云";
        if ("qq".equals(id)) return "QQ音乐";
        if ("kuwo".equals(id)) return "酷我";
        if ("kugou".equals(id)) return "酷狗";
        if ("migu".equals(id)) return "咪咕";
        if ("soda".equals(id)) return "汽水";
        if ("bilibili".equals(id)) return "B站";
        if ("qianqian".equals(id)) return "千千";
        if ("navidrome".equals(id)) return "Navidrome";
        return id;
    }

    private static String aggApiBase() {
        return normBase(ConfigAgent.getStr("music.agg.api"));
    }

    private static boolean isAggMode() {
        return "docker_agg".equals(ConfigAgent.str("music.online.mode", "device"))
                && aggApiBase().length() > 0;
    }

    private static boolean isLxAggMode() {
        return isAggMode()
                && "lxserver".equalsIgnoreCase(ConfigAgent.str("music.agg.provider", "gomusic"));
    }

    private static boolean isGoMusicAggMode() {
        return isAggMode() && !isLxAggMode();
    }

    private static String normOrder(String raw) {
        String[] allowed = {"netease", "qq", "kuwo", "navidrome"};
        List<String> out = new ArrayList<String>();
        if (raw != null && raw.trim().length() > 0) {
            String[] ps = raw.split(",");
            for (int i = 0; i < ps.length; i++) {
                String s = ps[i].trim().toLowerCase();
                for (int j = 0; j < allowed.length; j++) {
                    if (allowed[j].equals(s) && !out.contains(s)) {
                        out.add(s);
                        break;
                    }
                }
            }
        }
        for (int i = 0; i < allowed.length; i++) {
            if (!out.contains(allowed[i])) out.add(allowed[i]);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < out.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(out.get(i));
        }
        return sb.toString();
    }

    // ==================== 搜索聚合 ====================

    /**
     * 语音点播专用的公平多源采样：
     * - 忽略 music.order 的先后截取，让每个已启用音源都并行拉取 perSrc 条候选；
     * - 记录每条结果在其所属音源内的原始排名 inSrcIdx，供相关度排序做流行度/原唱参考。
     * WebUI 搜索（music.search）仍走 searchMulti，保留按音源顺序分组展示。
     */
    private static JSONArray searchDemandPool(final String query, String src, final int perSrc,
                                              Map<JSONObject, Integer> inSrcRanks) {
        if (isAggMode()) {
            if ("navidrome".equals(src)) {
                try {
                    JSONArray nd = searchNavidrome(query, perSrc);
                    recordSourceRanks(nd, inSrcRanks);
                    return nd;
                } catch (Throwable t) {
                    return new JSONArray();
                }
            }
            JSONArray out = new JSONArray();
            try {
                JSONArray aggHits = isLxAggMode()
                        ? searchLxMusic(query, src, perSrc * 3)
                        : searchGoMusic(query, src, perSrc * 3);
                Map<String, Integer> perAggIdx = new HashMap<String, Integer>();
                for (int i = 0; i < aggHits.length(); i++) {
                    JSONObject o = aggHits.optJSONObject(i);
                    if (o == null) continue;
                    String k = o.optString("source", "other");
                    int idx = perAggIdx.containsKey(k) ? perAggIdx.get(k).intValue() : 0;
                    perAggIdx.put(k, Integer.valueOf(idx + 1));
                    if (inSrcRanks != null) inSrcRanks.put(o, Integer.valueOf(idx));
                    out.put(o);
                }
            } catch (Throwable t) {
                L.w("searchDemandPool agg 失败: " + t.getMessage());
            }
            if (("all".equals(src) || src.length() == 0)
                    && ConfigAgent.getBool("music.local.enabled")
                    && ConfigAgent.getStr("music.local.url").length() > 0) {
                try {
                    JSONArray nd = searchNavidrome(query, perSrc);
                    for (int i = 0; i < nd.length(); i++) {
                        JSONObject o = nd.optJSONObject(i);
                        if (o == null) continue;
                        if (inSrcRanks != null) inSrcRanks.put(o, Integer.valueOf(i));
                        out.put(o);
                    }
                } catch (Throwable ignore) { }
            }
            return out;
        }
        if (!"all".equals(src) && src.length() > 0) {
            JSONArray one = searchSingle(query, src, perSrc);
            recordSourceRanks(one, inSrcRanks);
            return one;
        }
        final List<String> targets = new ArrayList<String>();
        String[] all = {"netease", "qq", "kuwo", "navidrome"};
        for (int i = 0; i < all.length; i++) {
            String s = all[i];
            boolean en = "navidrome".equals(s)
                    ? (ConfigAgent.getBool("music.local.enabled") && ConfigAgent.getStr("music.local.url").length() > 0)
                    : ConfigAgent.getBool("music." + s + ".enabled");
            if (en) targets.add(s);
        }
        if (targets.isEmpty()) {
            Collections.addAll(targets, "netease", "qq", "kuwo");
        }
        List<Future<JSONArray>> futs = new ArrayList<Future<JSONArray>>();
        for (int i = 0; i < targets.size(); i++) {
            final String source = targets.get(i);
            futs.add(submitSharedIo(new Callable<JSONArray>() {
                @Override
                public JSONArray call() {
                    return searchSingle(query, source, perSrc);
                }
            }));
        }
        JSONArray merged = new JSONArray();
        long deadline = System.currentTimeMillis() + 5500L;
        for (int i = 0; i < futs.size(); i++) {
            try {
                long rem = Math.max(100L, deadline - System.currentTimeMillis());
                JSONArray sub = futs.get(i).get(rem, TimeUnit.MILLISECONDS);
                if (sub == null) continue;
                for (int j = 0; j < sub.length(); j++) {
                    JSONObject row = sub.optJSONObject(j);
                    if (row == null) continue;
                    if (inSrcRanks != null) inSrcRanks.put(row, Integer.valueOf(j));
                    merged.put(row);
                }
            } catch (Throwable ignore) {
                futs.get(i).cancel(true);
            }
        }
        return merged;
    }

    private static void recordSourceRanks(JSONArray arr, Map<JSONObject, Integer> inSrcRanks) {
        if (arr == null || inSrcRanks == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) inSrcRanks.put(o, Integer.valueOf(i));
        }
    }

    static JSONArray searchMulti(final String query, String src, final int limit) {
        if (isAggMode()) {
            if ("navidrome".equals(src)) {
                try { return searchNavidrome(query, limit); }
                catch (Throwable t) { return new JSONArray(); }
            }
            JSONArray out = new JSONArray();
            try {
                JSONArray aggHits = isLxAggMode()
                        ? searchLxMusic(query, src, limit)
                        : searchGoMusic(query, src, limit);
                for (int i = 0; i < aggHits.length() && out.length() < limit; i++) {
                    out.put(aggHits.opt(i));
                }
            } catch (Throwable t) {
                L.w("searchGoMusic 失败: " + t.getMessage());
            }
            if ("netease".equals(src) && out.length() == 0) {
                try {
                    JSONArray ne = searchNetease(query, limit);
                    for (int i = 0; i < ne.length() && out.length() < limit; i++) {
                        out.put(ne.opt(i));
                    }
                } catch (Throwable t) {
                    L.w("netease 直搜兜底失败: " + t.getMessage());
                }
            }
            if (("all".equals(src) || src.length() == 0)
                    && ConfigAgent.getBool("music.local.enabled")
                    && ConfigAgent.getStr("music.local.url").length() > 0
                    && out.length() < limit) {
                try {
                    JSONArray nd = searchNavidrome(query, Math.max(3, limit / 4));
                    for (int i = 0; i < nd.length() && out.length() < limit; i++) {
                        out.put(nd.opt(i));
                    }
                } catch (Throwable ignore) { }
            }
            return out;
        }
        if (!"all".equals(src) && src.length() > 0) {
            return searchSingle(query, src, limit);
        }
        String order = normOrder(ConfigAgent.getStr("music.order"));
        String[] parts = order.split(",");
        final List<String> targets = new ArrayList<String>();
        for (int i = 0; i < parts.length; i++) {
            String s = parts[i].trim();
            boolean en = "navidrome".equals(s)
                    ? (ConfigAgent.getBool("music.local.enabled") && ConfigAgent.getStr("music.local.url").length() > 0)
                    : ConfigAgent.getBool("music." + s + ".enabled");
            if (en) targets.add(s);
        }
        // 新设备尚未手动启用任何开关时，默认开放网易云 + QQ + 酷我免费直搜，保证搜歌开箱可用
        if (targets.isEmpty()) {
            Collections.addAll(targets, "netease", "qq", "kuwo");
        }
        if (targets.size() == 1) {
            return searchSingle(query, targets.get(0), limit);
        }

        final int perSrc = Math.max(5, Math.min(12, (limit + targets.size() - 1) / targets.size() + 3));
        List<Future<JSONArray>> futs = new ArrayList<Future<JSONArray>>();
        for (int i = 0; i < targets.size(); i++) {
            final String source = targets.get(i);
            futs.add(submitSharedIo(new Callable<JSONArray>() {
                @Override
                public JSONArray call() {
                    return searchSingle(query, source, perSrc);
                }
            }));
        }
        JSONArray merged = new JSONArray();
        long deadline = System.currentTimeMillis() + 5500L;
        for (int i = 0; i < futs.size(); i++) {
            try {
                long rem = Math.max(100L, deadline - System.currentTimeMillis());
                JSONArray sub = futs.get(i).get(rem, TimeUnit.MILLISECONDS);
                if (sub == null) continue;
                for (int j = 0; j < sub.length() && merged.length() < limit; j++) {
                    merged.put(sub.opt(j));
                }
            } catch (Throwable ignore) {
                futs.get(i).cancel(true);
            }
        }
        return merged;
    }

    private static JSONArray searchSingle(String q, String src, int limit) {
        try {
            if ("netease".equals(src)) return searchNetease(q, limit);
            if ("qq".equals(src)) return searchQq(q, limit);
            if ("kuwo".equals(src)) return searchKuwo(q, limit);
            if ("navidrome".equals(src)) return searchNavidrome(q, limit);
        } catch (Throwable t) {
            L.w("MusicAgent searchSingle 失败 src=" + src + ": " + t.getMessage());
        }
        return new JSONArray();
    }

    private static JSONArray searchNetease(String q, int limit) throws Exception {
        String mode = ConfigAgent.str("music.netease.mode", "device");
        String api = normBase(ConfigAgent.getStr("music.netease.api"));
        String ck = ConfigAgent.getStr("music.netease.cookie");
        JSONObject res;
        if ("docker".equals(mode) && api.length() > 0) {
            res = dockerGet(api + "/cloudsearch?keywords=" + TlsHttp.urlEnc(q) + "&type=1&limit=" + limit, ck);
        } else {
            res = NetEaseDirect.search(q, 1, limit, 0, ck);
        }
        JSONArray out = new JSONArray();
        JSONObject r = res == null ? null : res.optJSONObject("result");
        JSONArray songs = r == null ? null : r.optJSONArray("songs");
        if (songs == null) return out;
        for (int i = 0; i < songs.length(); i++) {
            JSONObject s = songs.optJSONObject(i);
            if (s == null) continue;
            out.put(normalizeNeteaseTrack(s));
        }
        return out;
    }

    private static JSONObject normalizeNeteaseTrack(JSONObject s) {
        JSONObject o = J.obj();
        String id = String.valueOf(s.optLong("id", 0L));
        if ("0".equals(id)) id = s.optString("id", "");
        J.put(o, "id", id);
        J.put(o, "title", s.optString("name", ""));
        JSONArray ars = s.optJSONArray("ar");
        if (ars == null) ars = s.optJSONArray("artists");
        J.put(o, "artist", joinNames(ars, "name"));
        JSONObject al = s.optJSONObject("al");
        if (al == null) al = s.optJSONObject("album");
        J.put(o, "album", al == null ? "" : al.optString("name", ""));
        J.put(o, "pic", al == null ? "" : al.optString("picUrl", ""));
        int dt = s.optInt("dt", s.optInt("duration", 0));
        if (dt > 0) J.put(o, "duration", Integer.valueOf(dt / 1000));
        J.put(o, "source", "netease");
        J.put(o, "sourceName", "网易云");
        return o;
    }

    private static JSONArray searchQq(String q, int limit) throws Exception {
        String mode = ConfigAgent.str("music.qq.mode", "device");
        String api = normBase(ConfigAgent.getStr("music.qq.api"));
        String ck = ConfigAgent.getStr("music.qq.cookie");
        JSONArray list = null;
        if ("docker".equals(mode) && api.length() > 0) {
            JSONObject res = dockerGet(api + "/search/general_search?keyword="
                    + TlsHttp.urlEnc(q) + "&page=1&limit=" + limit + "&num=" + limit,
                    com.r1.hub.auth.QqDirect.toHttpCookie(ck));
            JSONObject d = res == null ? null : res.optJSONObject("data");
            JSONObject song = d == null ? null : d.optJSONObject("song");
            list = song == null ? null : song.optJSONArray("items");
            if (list == null && d != null) list = d.optJSONArray("list");
        }
        if (list == null || list.length() == 0) {
            JSONObject res = QqDirect.search(q, limit, ck);
            JSONObject d = res == null ? null : res.optJSONObject("data");
            JSONObject song = d == null ? null : d.optJSONObject("song");
            list = song == null ? null : song.optJSONArray("items");
        }
        JSONArray out = new JSONArray();
        if (list == null) return out;
        for (int i = 0; i < list.length(); i++) {
            JSONObject s = list.optJSONObject(i);
            if (s != null) out.put(normalizeQqTrack(s));
        }
        return out;
    }

    private static JSONObject normalizeQqTrack(JSONObject s) {
        JSONObject o = J.obj();
        String mid = s.optString("mid", s.optString("songmid", ""));
        String mmid = s.optString("strMediaMid", "");
        if (mmid.length() == 0 && s.optJSONObject("file") != null) {
            mmid = s.optJSONObject("file").optString("media_mid", "");
        }
        if (mmid.length() == 0) mmid = mid;

        String title = s.optString("title", s.optString("name", s.optString("songname", "")));
        JSONArray singers = s.optJSONArray("singer");
        String artist = joinNames(singers, "name");
        if (artist.length() == 0) artist = s.optString("singername", "");

        String album = s.optString("albumname", "");
        String alMid = s.optString("albummid", "");
        JSONObject alObj = s.optJSONObject("album");
        if (alObj != null) {
            if (album.length() == 0) album = alObj.optString("name", "");
            if (alMid.length() == 0) alMid = alObj.optString("mid", "");
        }
        String pic = alMid.length() > 0
                ? "https://y.gtimg.cn/music/photo_new/T002R300x300M000" + alMid + ".jpg"
                : "";
        J.put(o, "id", mid);
        J.put(o, "mid", mid);
        J.put(o, "mmid", mmid);
        J.put(o, "title", title);
        J.put(o, "artist", artist);
        J.put(o, "album", album);
        J.put(o, "pic", pic);
        int interval = s.optInt("interval", 0);
        if (interval > 0) J.put(o, "duration", Integer.valueOf(interval));
        J.put(o, "source", "qq");
        J.put(o, "sourceName", "QQ音乐");
        return o;
    }

    private static JSONArray searchGoMusic(String q, String src, int limit) throws Exception {
        String api = aggApiBase();
        if (api.length() == 0) return new JSONArray();
        StringBuilder u = new StringBuilder(api);
        u.append("/api/v1/music/search?q=").append(TlsHttp.urlEnc(q));
        if (src != null && src.length() > 0 && !"all".equals(src) && !"agg".equals(src)) {
            u.append("&sources=").append(TlsHttp.urlEnc(src));
        } else {
            String cfgSrcs = ConfigAgent.getStr("music.agg.sources").trim();
            if (cfgSrcs.length() > 0) {
                String[] sp = cfgSrcs.split(",");
                for (int i = 0; i < sp.length; i++) {
                    String s = sp[i].trim().toLowerCase();
                    if (s.length() > 0) u.append("&sources=").append(TlsHttp.urlEnc(s));
                }
            }
        }
        JSONObject res = dockerGet(u.toString(), "");
        JSONObject data = res == null ? null : res.optJSONObject("data");
        JSONArray songs = data == null ? null : data.optJSONArray("songs");
        JSONArray out = new JSONArray();
        if (songs == null) return out;
        // 聚合全源搜索时按平台轮转交错排列，避免单平台 VIP 曲目连续占满前 5 名导致点播跳过过多
        if (src == null || src.length() == 0 || "all".equals(src) || "agg".equals(src)) {
            Map<String, List<JSONObject>> buckets = new LinkedHashMap<String, List<JSONObject>>();
            for (int i = 0; i < songs.length(); i++) {
                JSONObject s = songs.optJSONObject(i);
                if (s == null) continue;
                JSONObject norm = normalizeGoMusicTrack(s);
                String k = norm.optString("source", "other");
                List<JSONObject> grp = buckets.get(k);
                if (grp == null) {
                    grp = new ArrayList<JSONObject>();
                    buckets.put(k, grp);
                }
                grp.add(norm);
            }
            int idx = 0;
            boolean added = true;
            while (added && out.length() < limit) {
                added = false;
                for (List<JSONObject> grp : buckets.values()) {
                    if (idx < grp.size() && out.length() < limit) {
                        out.put(grp.get(idx));
                        added = true;
                    }
                }
                idx++;
            }
            return out;
        }
        for (int i = 0; i < songs.length() && out.length() < limit; i++) {
            JSONObject s = songs.optJSONObject(i);
            if (s != null) out.put(normalizeGoMusicTrack(s));
        }
        return out;
    }

    private static JSONObject normalizeGoMusicTrack(JSONObject s) {
        JSONObject o = J.obj();
        String src = s.optString("source", "").trim().toLowerCase();
        String id = s.optString("id", "").trim();
        J.put(o, "id", id);
        J.put(o, "title", s.optString("name", s.optString("title", "")));
        J.put(o, "artist", s.optString("artist", ""));
        J.put(o, "album", s.optString("album", ""));
        J.put(o, "pic", s.optString("cover", s.optString("pic", "")));
        int dur = s.optInt("duration", 0);
        if (dur > 0) J.put(o, "duration", Integer.valueOf(dur));
        J.put(o, "source", src);
        J.put(o, "sourceName", sourceLabel(src));
        J.put(o, "_agg", Boolean.TRUE);
        JSONObject extra = s.optJSONObject("extra");
        if (extra != null && extra.length() > 0) {
            J.put(o, "extra", extra.toString());
        }
        return o;
    }

    // ==================== 落雪 Docker (lxserver) 聚合兼容 ====================

    private static String toLxSource(String src) {
        String s = src == null ? "" : src.trim().toLowerCase(Locale.ROOT);
        if ("netease".equals(s) || "wy".equals(s)) return "wy";
        if ("qq".equals(s) || "tx".equals(s)) return "tx";
        if ("kuwo".equals(s) || "kw".equals(s)) return "kw";
        if ("kugou".equals(s) || "kg".equals(s)) return "kg";
        if ("migu".equals(s) || "mg".equals(s)) return "mg";
        return s;
    }

    private static String fromLxSource(String lxSrc) {
        String s = lxSrc == null ? "" : lxSrc.trim().toLowerCase(Locale.ROOT);
        if ("wy".equals(s)) return "netease";
        if ("tx".equals(s)) return "qq";
        if ("kw".equals(s)) return "kuwo";
        if ("kg".equals(s)) return "kugou";
        if ("mg".equals(s)) return "migu";
        return s;
    }

    private static Map<String, String> lxHeaders() {
        Map<String, String> hdrs = new LinkedHashMap<String, String>();
        hdrs.put("User-Agent", "Mozilla/5.0");
        hdrs.put("Accept", "application/json");
        String user = ConfigAgent.getStr("music.agg.user").trim();
        String token = ConfigAgent.getStr("music.agg.token").trim();
        if (user.length() > 0 && token.length() > 0) {
            hdrs.put("x-user-name", user);
            hdrs.put("x-user-token", token);
        }
        return hdrs;
    }

    private static JSONObject lxGet(String fullUrl, int timeoutMs) {
        try {
            TlsHttp.Resp r = TlsHttp.request("GET", fullUrl, null, null, lxHeaders(), "", true, timeoutMs);
            if (r.code < 200 || r.code >= 300) {
                L.w("lxserver GET HTTP " + r.code + " url=" + fullUrl);
                return null;
            }
            String txt = r.text().trim();
            return txt.length() == 0 ? null : new JSONObject(txt);
        } catch (Throwable t) {
            L.w("lxserver GET 失败 url=" + fullUrl + ": " + t.getMessage());
            return null;
        }
    }

    private static JSONObject lxPost(String fullUrl, JSONObject body, int timeoutMs) {
        try {
            byte[] payload = (body == null ? "{}" : body.toString()).getBytes("UTF-8");
            TlsHttp.Resp r = TlsHttp.request("POST", fullUrl, payload,
                    "application/json; charset=UTF-8", lxHeaders(), "", true, timeoutMs);
            String txt = r.text().trim();
            if (r.code < 200 || r.code >= 300) {
                L.w("lxserver POST HTTP " + r.code + " url=" + fullUrl + " body=" + txt);
                return null;
            }
            return txt.length() == 0 ? null : new JSONObject(txt);
        } catch (Throwable t) {
            L.w("lxserver POST 失败 url=" + fullUrl + ": " + t.getMessage());
            return null;
        }
    }

    private static List<String> resolveLxTargetSources(String src) {
        List<String> out = new ArrayList<String>();
        if (src != null && src.length() > 0 && !"all".equals(src) && !"agg".equals(src)) {
            String lx = toLxSource(src);
            if ("kw".equals(lx) || "wy".equals(lx) || "tx".equals(lx) || "kg".equals(lx) || "mg".equals(lx)) {
                out.add(lx);
            }
            return out;
        }
        String cfgSrcs = ConfigAgent.getStr("music.agg.sources").trim();
        if (cfgSrcs.length() > 0) {
            String[] sp = cfgSrcs.split(",");
            for (int i = 0; i < sp.length; i++) {
                String lx = toLxSource(sp[i]);
                if (lx.length() > 0 && !out.contains(lx)) out.add(lx);
            }
        }
        if (out.isEmpty()) {
            Collections.addAll(out, "kw", "wy", "tx", "kg", "mg");
        }
        return out;
    }

    private static JSONArray searchLxMusic(final String q, String src, final int limit) {
        final String api = aggApiBase();
        if (api.length() == 0) return new JSONArray();
        List<String> targets = resolveLxTargetSources(src);
        if (targets.isEmpty()) return new JSONArray();

        final int perSrc = targets.size() == 1
                ? clamp(limit, 1, 50)
                : clamp((limit + targets.size() - 1) / targets.size() + 4, 5, 15);
        Map<String, List<JSONObject>> buckets = new LinkedHashMap<String, List<JSONObject>>();
        List<String> order = new ArrayList<String>();
        List<Future<JSONArray>> futs = new ArrayList<Future<JSONArray>>();
        for (int i = 0; i < targets.size(); i++) {
            final String lxSrc = targets.get(i);
            order.add(lxSrc);
            futs.add(submitSharedIo(new Callable<JSONArray>() {
                @Override
                public JSONArray call() {
                    String u = api + "/api/music/search?source=" + TlsHttp.urlEnc(lxSrc)
                            + "&name=" + TlsHttp.urlEnc(q)
                            + "&limit=" + perSrc;
                    JSONObject res = lxGet(u, 5500);
                    return res == null ? null : res.optJSONArray("list");
                }
            }));
        }
        long deadline = System.currentTimeMillis() + 6000L;
        for (int i = 0; i < futs.size(); i++) {
            String lxSrc = order.get(i);
            JSONArray rawList = null;
            try {
                long rem = Math.max(100L, deadline - System.currentTimeMillis());
                rawList = futs.get(i).get(rem, TimeUnit.MILLISECONDS);
            } catch (Throwable t) {
                futs.get(i).cancel(true);
                L.w("lxserver 搜歌超时/失败 src=" + lxSrc + ": " + t.getMessage());
            }
            if (rawList == null || rawList.length() == 0) continue;
            List<JSONObject> grp = new ArrayList<JSONObject>();
            for (int j = 0; j < rawList.length() && grp.size() < perSrc; j++) {
                JSONObject item = rawList.optJSONObject(j);
                if (item != null) grp.add(normalizeLxTrack(item, lxSrc));
            }
            if (!grp.isEmpty()) buckets.put(lxSrc, grp);
        }

        JSONArray out = new JSONArray();
        int idx = 0;
        boolean added = true;
        while (added && out.length() < limit) {
            added = false;
            for (List<JSONObject> grp : buckets.values()) {
                if (idx < grp.size() && out.length() < limit) {
                    out.put(grp.get(idx));
                    added = true;
                }
            }
            idx++;
        }
        return out;
    }

    private static JSONObject normalizeLxTrack(JSONObject s, String fallbackLxSrc) {
        String lxSrc = toLxSource(s.optString("source", fallbackLxSrc));
        if (lxSrc.length() == 0) lxSrc = fallbackLxSrc;
        String stdSrc = fromLxSource(lxSrc);
        String rid = s.optString("songmid", "").trim();
        if (rid.length() == 0) rid = s.optString("id", "").trim();
        if (rid.length() == 0) rid = s.optString("hash", "").trim();

        JSONObject rawCopy = cloneObj(s);
        if (rid.length() > 0) {
            J.put(rawCopy, "source", lxSrc);
            J.put(rawCopy, "songmid", rid);
            J.put(rawCopy, "id", rid);
            if (!rawCopy.has("hash") || rawCopy.optString("hash", "").length() == 0) {
                J.put(rawCopy, "hash", rid);
            }
            LX_SONG_INFO_CACHE.put(lxSrc + ":" + rid, rawCopy);
        }

        JSONObject o = J.obj();
        J.put(o, "id", rid);
        J.put(o, "title", s.optString("name", s.optString("title", "")));
        J.put(o, "artist", s.optString("singer", s.optString("artist", "")));
        J.put(o, "album", s.optString("albumName", s.optString("album", "")));
        J.put(o, "pic", s.optString("img", s.optString("pic", "")));
        int dur = s.optInt("interval", 0);
        if (dur > 0) J.put(o, "duration", Integer.valueOf(dur));
        J.put(o, "source", stdSrc);
        J.put(o, "sourceName", sourceLabel(stdSrc));
        J.put(o, "_agg", Boolean.TRUE);
        J.put(o, "_lx", Boolean.TRUE);
        J.put(o, "extra", rawCopy.toString());
        return o;
    }

    private static String[] lxQualityChain(String cfgQuality) {
        String q = cfgQuality == null ? "" : cfgQuality.trim().toLowerCase(Locale.ROOT);
        if ("128k".equals(q) || "low".equals(q)) return new String[]{"128k"};
        if ("192k".equals(q)) return new String[]{"192k", "128k"};
        if ("lossless".equals(q) || "flac".equals(q) || "hires".equals(q)) {
            return new String[]{"flac", "320k", "192k", "128k"};
        }
        if ("high".equals(q) || "320k".equals(q)) return new String[]{"320k", "192k", "128k"};
        // auto：优先 320k/192k，失败自动降级到最稳的 128k
        return new String[]{"320k", "192k", "128k"};
    }

    private static String resolveLxMusicUrl(JSONObject item) {
        String api = aggApiBase();
        if (api.length() == 0) return "";
        String id = item.optString("id", "").trim();
        String src = item.optString("source", "").trim().toLowerCase(Locale.ROOT);
        String lxSrc = toLxSource(src);
        if (id.length() == 0 || lxSrc.length() == 0) return "";

        JSONObject songInfo = null;
        String extra = item.optString("extra", "").trim();
        if (extra.startsWith("{")) {
            try { songInfo = new JSONObject(extra); } catch (Throwable ignore) { }
        }
        if (songInfo == null) {
            JSONObject cached = LX_SONG_INFO_CACHE.get(lxSrc + ":" + id);
            songInfo = cached != null ? cloneObj(cached) : new JSONObject();
        }
        J.put(songInfo, "source", lxSrc);
        J.put(songInfo, "songmid", id);
        J.put(songInfo, "id", id);
        if (!songInfo.has("hash") || songInfo.optString("hash", "").length() == 0) {
            J.put(songInfo, "hash", id);
        }
        if (!songInfo.has("name") || songInfo.optString("name", "").length() == 0) {
            J.put(songInfo, "name", item.optString("title", ""));
        }
        if (!songInfo.has("singer") || songInfo.optString("singer", "").length() == 0) {
            J.put(songInfo, "singer", item.optString("artist", ""));
        }

        String[] chain = lxQualityChain(ConfigAgent.str("music.agg.quality", "auto"));
        for (int i = 0; i < chain.length; i++) {
            JSONObject payload = new JSONObject();
            J.put(payload, "songInfo", songInfo);
            J.put(payload, "quality", chain[i]);
            J.put(payload, "enableAutoSwitchApiSource", Boolean.TRUE);
            JSONObject r = lxPost(api + "/api/music/url", payload, 12000);
            String url = r == null ? "" : r.optString("url", "").trim();
            if (url.startsWith("http://") || url.startsWith("https://")) {
                return url;
            }
        }
        return "";
    }

    private static String fetchLxLyric(String src, String id) {
        String api = aggApiBase();
        String lxSrc = toLxSource(src);
        if (api.length() == 0 || lxSrc.length() == 0 || id.length() == 0) return "";
        JSONObject r = lxGet(api + "/api/music/lyric?source=" + TlsHttp.urlEnc(lxSrc)
                + "&songmid=" + TlsHttp.urlEnc(id), 8000);
        return r == null ? "" : r.optString("lyric", "");
    }

    private static JSONArray searchKuwo(String q, int limit) throws Exception {
        String mode = ConfigAgent.str("music.kuwo.mode", "device");
        String api = normBase(ConfigAgent.getStr("music.kuwo.api"));
        String ck = com.r1.hub.auth.QqDirect.toHttpCookie(ConfigAgent.getStr("music.kuwo.cookie"));
        if ("docker".equals(mode) && api.length() > 0) {
            JSONObject res = dockerGet(api + "/search?q=" + TlsHttp.urlEnc(q) + "&limit=" + limit, ck);
            JSONArray songs = res == null ? null : res.optJSONArray("songs");
            JSONArray out = new JSONArray();
            if (songs != null) {
                for (int i = 0; i < songs.length() && out.length() < limit; i++) {
                    JSONObject s = songs.optJSONObject(i);
                    if (s == null) continue;
                    String rid = s.optString("id", s.optString("rid", "")).trim();
                    if (rid.length() == 0) continue;
                    JSONObject o = J.obj();
                    J.put(o, "id", rid);
                    J.put(o, "title", s.optString("title", s.optString("name", "")));
                    J.put(o, "artist", s.optString("artist", ""));
                    J.put(o, "album", s.optString("album", ""));
                    J.put(o, "pic", s.optString("pic", ""));
                    int dur = s.optInt("duration", 0);
                    if (dur > 0) J.put(o, "duration", Integer.valueOf(dur));
                    J.put(o, "source", "kuwo");
                    J.put(o, "sourceName", "酷我");
                    out.put(o);
                }
            }
            if (out.length() > 0) return out;
        }
        Map<String, String> hdrs = new LinkedHashMap<String, String>();
        hdrs.put("Referer", "https://www.kuwo.cn/");
        String url = "https://www.kuwo.cn/search/searchMusicBykeyWord?vipver=1&client=kt&ft=music"
                + "&cluster=0&strategy=2012&encoding=utf8&rformat=json&mobi=1&issubtitle=1"
                + "&show_copyright_off=1&pn=0&rn=" + limit + "&all=" + TlsHttp.urlEnc(q);
        try {
            TlsHttp.Resp r = TlsHttp.get(url, hdrs, ck, true);
            JSONArray out = parseKuwoOldSearch(r.text());
            if (out.length() > 0) return out;
        } catch (Throwable t) {
            L.w("MusicAgent kuwo 主搜索失败: " + t.getMessage());
        }
        String fallbackUrl = "http://search.kuwo.cn/r.s?client=kt&all=" + TlsHttp.urlEnc(q)
                + "&pn=0&rn=" + limit + "&uid=794762570&ver=kwplayer_ar_9.2.2.1&vipver=1"
                + "&show_copyright_off=1&newver=1&ft=music&cluster=0&strategy=2012"
                + "&encoding=utf8&rformat=json&vermerge=1&mobi=1&issubtitle=1";
        TlsHttp.Resp r2 = TlsHttp.get(fallbackUrl, hdrs, ck, true);
        return parseKuwoOldSearch(r2.text());
    }

    /** 解析酷我旧接口返回（支持单引号 JSON；非 JSON/HTML 响应返回空数组） */
    public static JSONArray parseKuwoOldSearch(String rawText) throws Exception {
        JSONArray out = new JSONArray();
        String txt = rawText == null ? "" : rawText.trim();
        if (txt.length() == 0 || !txt.startsWith("{")) {
            if (txt.length() > 0) L.w("MusicAgent kuwo 返回非 JSON，已跳过 len=" + txt.length());
            return out;
        }
        // 酷我旧接口返回单引号 JSON（{'abslist':[...]}），仅转换结构分隔符单引号，保留歌名/歌手中的英文撇号（如 Don't Cry）
        String norm = singleQuotedJsonToStd(txt);
        JSONObject raw = new JSONObject(norm);
        JSONArray list = raw.optJSONArray("abslist");
        if (list == null) return out;
        for (int i = 0; i < list.length(); i++) {
            JSONObject s = list.optJSONObject(i);
            if (s == null) continue;
            String rid = s.optString("MUSICRID", s.optString("DC_TARGETID", "")).replace("MUSIC_", "").trim();
            if (rid.length() == 0) continue;
            JSONObject o = J.obj();
            J.put(o, "id", rid);
            J.put(o, "title", unescapeHtml(s.optString("SONGNAME", s.optString("NAME", ""))));
            J.put(o, "artist", unescapeHtml(s.optString("ARTIST", "")));
            J.put(o, "album", unescapeHtml(s.optString("ALBUM", "")));
            J.put(o, "pic", "");
            int dur = parseIntSafe(s.optString("DURATION", "0"), 0);
            if (dur > 0) J.put(o, "duration", Integer.valueOf(dur));
            J.put(o, "source", "kuwo");
            J.put(o, "sourceName", "酷我");
            out.put(o);
        }
        return out;
    }

    private static String singleQuotedJsonToStd(String src) {
        StringBuilder sb = new StringBuilder(src.length() + 16);
        boolean inStr = false;
        char delim = 0;
        for (int i = 0; i < src.length(); i++) {
            char c = src.charAt(i);
            if (!inStr) {
                if (c == '\'' || c == '"') {
                    inStr = true;
                    delim = c;
                    sb.append('"');
                } else {
                    sb.append(c);
                }
            } else {
                if (c == '\\' && i + 1 < src.length()) {
                    char next = src.charAt(i + 1);
                    if (delim == '\'' && next == '\'') {
                        sb.append('\'');
                        i++;
                        continue;
                    }
                    sb.append(c).append(next);
                    i++;
                } else if (c == delim) {
                    if (delim == '\'') {
                        // 窥视下一非空字符：仅在 JSON 结构边界才视作字符串结束，否则视为单词内撇号
                        int j = i + 1;
                        while (j < src.length() && Character.isWhitespace(src.charAt(j))) j++;
                        char nxt = j < src.length() ? src.charAt(j) : '\0';
                        if (nxt == ':' || nxt == ',' || nxt == '}' || nxt == ']' || nxt == '\0') {
                            inStr = false;
                            sb.append('"');
                        } else {
                            sb.append('\'');
                        }
                    } else {
                        inStr = false;
                        sb.append('"');
                    }
                } else if (delim == '\'' && c == '"') {
                    sb.append("\\\"");
                } else {
                    sb.append(c);
                }
            }
        }
        return sb.toString();
    }

    private static JSONArray searchNavidrome(String q, int limit) throws Exception {
        JSONArray out = queryNavidromeRaw(q, limit);
        if (out.length() > 0) return out;
        String zh = normalizeAsrMusicQuery(q);
        if (!zh.equals(q)) {
            out = queryNavidromeRaw(zh, limit);
            if (out.length() > 0) return out;
        }
        // 语音常把「歌手+歌名」连在一起（如 "陈奕迅十年"），Navidrome search3 需要空格拆词才能同时匹配 artist 与 title
        if (!zh.contains(" ") && zh.length() >= 4) {
            int[] splits = zh.length() >= 6 ? new int[]{3, 2, 4} : new int[]{3, 2};
            for (int i = 0; i < splits.length; i++) {
                int sp = splits[i];
                if (sp <= 0 || sp >= zh.length()) continue;
                out = queryNavidromeRaw(zh.substring(0, sp) + " " + zh.substring(sp), limit);
                if (out.length() > 0) return out;
            }
        }
        return out;
    }

    private static JSONArray queryNavidromeRaw(String q, int limit) throws Exception {
        String url = subsonicUrl("search3.view", "&query=" + TlsHttp.urlEnc(q)
                + "&songCount=" + limit + "&artistCount=0&albumCount=0");
        if (url.length() == 0) return new JSONArray();
        TlsHttp.Resp r = TlsHttp.get(url, null, "", true);
        JSONObject root = new JSONObject(r.text());
        JSONObject sub = root.optJSONObject("subsonic-response");
        JSONObject sr3 = sub == null ? null : sub.optJSONObject("searchResult3");
        JSONArray songs = sr3 == null ? null : sr3.optJSONArray("song");
        JSONArray out = new JSONArray();
        if (songs == null) return out;
        for (int i = 0; i < songs.length(); i++) {
            JSONObject s = songs.optJSONObject(i);
            if (s != null) out.put(normalizeSubsonicTrack(s));
        }
        return out;
    }

    /** 把语音识别里的 1..99 阿拉伯数字量词还原为歌名常用中文数字（如 "陈奕迅10年" -> "陈奕迅十年"） */
    public static String normalizeAsrMusicQuery(String raw) {
        if (raw == null) return "";
        String trimmed = raw.trim();
        Matcher m = P_ASR_CN_NUM.matcher(trimmed);
        StringBuffer sb = new StringBuffer();
        boolean changed = false;
        while (m.find()) {
            int n = parseIntSafe(m.group(1), -1);
            String cn = toSmallCnNum(n);
            if (cn != null) {
                m.appendReplacement(sb, Matcher.quoteReplacement(cn));
                changed = true;
            }
        }
        if (!changed) return trimmed;
        m.appendTail(sb);
        return sb.toString();
    }

    private static String toSmallCnNum(int n) {
        if (n <= 0 || n >= 100) return null;
        String[] d = {"", "一", "二", "三", "四", "五", "六", "七", "八", "九"};
        if (n < 10) return d[n];
        int tens = n / 10;
        int ones = n % 10;
        if (tens == 1) return ones == 0 ? "十" : ("十" + d[ones]);
        return d[tens] + "十" + d[ones];
    }

    private static JSONArray mergeUniqueTracks(JSONArray a, JSONArray b) {
        JSONArray out = new JSONArray();
        Set<String> seen = new HashSet<String>();
        appendUniqueTracks(out, seen, a);
        appendUniqueTracks(out, seen, b);
        return out;
    }

    private static void appendUniqueTracks(JSONArray out, Set<String> seen, JSONArray src) {
        if (src == null) return;
        for (int i = 0; i < src.length(); i++) {
            JSONObject o = src.optJSONObject(i);
            if (o == null) continue;
            String key = o.optString("source", "") + ":" + o.optString("id", o.optString("title", ""));
            if (seen.add(key)) out.put(o);
        }
    }

    /** 语音点播按纯相关度+原唱贴合度+多源共识排序，不再按音源顺序偏置 */
    public static JSONArray rankDemandCandidates(String rawQuery, String normQuery, JSONArray candidates) {
        return rankDemandCandidates(rawQuery, normQuery, candidates, null);
    }

    static JSONArray rankDemandCandidates(String rawQuery, String normQuery, JSONArray candidates,
                                          final Map<JSONObject, Integer> inSrcRanks) {
        if (candidates == null || candidates.length() <= 1) return candidates == null ? new JSONArray() : candidates;

        final String qRaw = rawQuery == null ? "" : rawQuery.trim();
        final String qZh = (normQuery == null || normQuery.trim().isEmpty()) ? qRaw : normQuery.trim();
        final String qCmp = normCmpText(qZh);
        final String qRawLow = (qRaw + " " + qZh).toLowerCase(Locale.ROOT);

        List<JSONObject> list = new ArrayList<JSONObject>();
        Map<String, Set<String>> consensus = new HashMap<String, Set<String>>();
        for (int i = 0; i < candidates.length(); i++) {
            JSONObject o = candidates.optJSONObject(i);
            if (o == null) continue;
            list.add(o);
            String ck = canonicalConsensusKey(o);
            String src = o.optString("source", "");
            if (!ck.isEmpty() && !src.isEmpty()) {
                Set<String> srcs = consensus.get(ck);
                if (srcs == null) {
                    srcs = new HashSet<String>();
                    consensus.put(ck, srcs);
                }
                srcs.add(src);
            }
        }
        final Map<JSONObject, Integer> origIdx = new java.util.IdentityHashMap<JSONObject, Integer>();
        final Map<JSONObject, Integer> scores = new java.util.IdentityHashMap<JSONObject, Integer>();
        for (int i = 0; i < list.size(); i++) {
            JSONObject o = list.get(i);
            origIdx.put(o, Integer.valueOf(i));
            int rank = (inSrcRanks != null && inSrcRanks.containsKey(o))
                    ? inSrcRanks.get(o).intValue() : -1;
            Set<String> srcs = consensus.get(canonicalConsensusKey(o));
            int hitSources = srcs == null ? 1 : srcs.size();
            scores.put(o, Integer.valueOf(scoreCandidate(qRawLow, qCmp, o, rank, hitSources)));
        }
        Collections.sort(list, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                int sa = scores.get(a).intValue();
                int sb = scores.get(b).intValue();
                if (sa != sb) return sb - sa;
                int ra = (inSrcRanks != null && inSrcRanks.containsKey(a)) ? inSrcRanks.get(a).intValue() : 999;
                int rb = (inSrcRanks != null && inSrcRanks.containsKey(b)) ? inSrcRanks.get(b).intValue() : 999;
                if (ra != rb) return ra - rb;
                return origIdx.get(a).intValue() - origIdx.get(b).intValue();
            }
        });
        JSONArray out = new JSONArray();
        for (int i = 0; i < list.size(); i++) out.put(list.get(i));
        return out;
    }

    private static String canonicalConsensusKey(JSONObject track) {
        String title = track.optString("title", "").replaceAll("[（(][^（）()]{1,32}[）)]", "").trim();
        String tCmp = normCmpText(title);
        if (tCmp.isEmpty()) return "";
        String artist = track.optString("artist", "");
        String firstArt = artist.split("[/,&、]")[0];
        String aCmp = normCmpText(firstArt);
        return aCmp.isEmpty() ? "" : (tCmp + "|" + aCmp);
    }

    private static int scoreCandidate(String qLow, String qCmp, JSONObject track,
                                      int inSrcIdx, int hitSources) {
        String title = track.optString("title", "");
        String artist = track.optString("artist", "");
        String titleLow = title.toLowerCase(Locale.ROOT);
        int score = 0;

        String[] coverTags = {"翻自", "翻唱", "cover", "原唱", "仿唱", "翻弹", "翻吹"};
        for (int i = 0; i < coverTags.length; i++) {
            if (titleLow.contains(coverTags[i]) && !qLow.contains(coverTags[i])) {
                score -= 260;
                break;
            }
        }
        String[] remixTags = {"伴奏", "消音", "dj", "remix", "钢琴版", "手碟版", "纯音乐",
                "吉他版", "唢呐", "铃声", "片段", "高潮版", "戏腔", "女生版", "男声版",
                "温柔女版", "烟嗓版", "女版", "男版", "加快版", "降调版", "ver."};
        for (int i = 0; i < remixTags.length; i++) {
            if (titleLow.contains(remixTags[i]) && !qLow.contains(remixTags[i])) {
                score -= 110;
                break;
            }
        }
        String[] liveTags = {"live", "现场", "演唱会"};
        for (int i = 0; i < liveTags.length; i++) {
            if (titleLow.contains(liveTags[i]) && !qLow.contains(liveTags[i])) {
                score -= 40;
                break;
            }
        }

        String rawTitleCmp = normCmpText(title);
        String baseTitle = title.replaceAll("[（(][^（）()]{1,32}[）)]", "").trim();
        String baseTitleCmp = normCmpText(baseTitle);

        int bestArtLen = 0;
        if (!artist.isEmpty()) {
            String[] parts = artist.split("[/,&、]");
            for (int i = 0; i < parts.length; i++) {
                String aCmp = normCmpText(parts[i]);
                if (aCmp.length() >= 2 && qCmp.contains(aCmp) && aCmp.length() > bestArtLen) {
                    bestArtLen = aCmp.length();
                }
            }
        }

        boolean titleMatched = false;
        if (!baseTitleCmp.isEmpty()) {
            if (qCmp.equals(baseTitleCmp)) {
                score += 220;
                titleMatched = true;
            } else if (baseTitleCmp.length() >= 2 && qCmp.endsWith(baseTitleCmp)) {
                score += 140;
                titleMatched = true;
            } else if (baseTitleCmp.length() >= 2 && qCmp.startsWith(baseTitleCmp)) {
                score += 120;
                titleMatched = true;
            } else if (baseTitleCmp.length() >= 2 && qCmp.contains(baseTitleCmp)) {
                score += 75;
                titleMatched = true;
            } else if (!qCmp.isEmpty() && baseTitleCmp.startsWith(qCmp)) {
                int extra = Math.max(0, baseTitleCmp.length() - qCmp.length());
                score += 55 - Math.min(35, extra * 8);
            } else if (!qCmp.isEmpty() && baseTitleCmp.contains(qCmp)) {
                int extra = Math.max(0, baseTitleCmp.length() - qCmp.length());
                score += 25 - Math.min(35, extra * 8);
            } else if (bestArtLen == 0) {
                score -= 120;
            }
            if (rawTitleCmp.equals(qCmp)) {
                score += 25;
            } else if (!rawTitleCmp.equals(baseTitleCmp) && !qLow.contains("(") && !qLow.contains("（")) {
                score -= 10;
            }
        }

        if (bestArtLen > 0) {
            score += 110;
            if (titleMatched && qCmp.length() <= bestArtLen + baseTitleCmp.length() + 3) {
                score += 60;
            }
        }

        if (hitSources > 1) {
            score += Math.min(3, hitSources - 1) * 18;
        }
        if (inSrcIdx >= 0) {
            score += Math.max(0, 12 - inSrcIdx * 2);
        }
        return score;
    }

    private static String normCmpText(String s) {
        if (s == null) return "";
        return s.toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\-—_()（）\\[\\]【】·.,，。!！?？'\"、/&]+", "");
    }

    private static JSONObject normalizeSubsonicTrack(JSONObject s) {
        JSONObject o = J.obj();
        String id = s.optString("id", "");
        J.put(o, "id", id);
        J.put(o, "title", s.optString("title", ""));
        J.put(o, "artist", s.optString("artist", ""));
        J.put(o, "album", s.optString("album", ""));
        J.put(o, "pic", "");
        int dur = s.optInt("duration", 0);
        if (dur > 0) J.put(o, "duration", Integer.valueOf(dur));
        J.put(o, "source", "navidrome");
        J.put(o, "sourceName", "Navidrome");
        String stream = subsonicStreamUrl(id);
        if (stream.length() > 0) J.put(o, "url", stream);
        return o;
    }

    // ==================== 播放地址解析 ====================

    private static JSONArray resolveBatch(JSONArray items, int focusIndex, int cap) {
        int total = items.length();
        int start = 0;
        int end = Math.min(total, cap);
        if (focusIndex >= end) {
            start = Math.max(0, focusIndex - 5);
            end = Math.min(total, start + cap);
        }
        final List<JSONObject> slice = new ArrayList<JSONObject>();
        for (int i = start; i < end; i++) {
            JSONObject it = items.optJSONObject(i);
            if (it != null) slice.add(cloneObj(it));
        }
        if (slice.isEmpty()) return new JSONArray();

        List<Future<JSONObject>> futs = new ArrayList<Future<JSONObject>>();
        for (int i = 0; i < slice.size(); i++) {
            final JSONObject row = slice.get(i);
            futs.add(submitSharedIo(new Callable<JSONObject>() {
                @Override
                public JSONObject call() {
                    String u = resolveTrackUrl(row);
                    if (u.length() == 0) return null;
                    J.put(row, "url", u);
                    return row;
                }
            }));
        }
        JSONArray out = new JSONArray();
        long deadline = System.currentTimeMillis() + 6000L;
        for (int i = 0; i < futs.size(); i++) {
            try {
                long rem = Math.max(100L, deadline - System.currentTimeMillis());
                JSONObject resolved = futs.get(i).get(rem, TimeUnit.MILLISECONDS);
                if (resolved != null) out.put(resolved);
            } catch (Throwable ignore) {
                futs.get(i).cancel(true);
            }
        }
        return out;
    }

    public static String resolveTrackUrl(JSONObject item) {
        if (item == null) return "";
        String existing = item.optString("url", "").trim();
        if (existing.startsWith("http://") || existing.startsWith("https://")) {
            return existing;
        }
        String src = item.optString("source", "").trim().toLowerCase();
        String id = item.optString("id", "").trim();
        String mid = item.optString("mid", id).trim();
        String mmid = item.optString("mmid", mid).trim();

        try {
            if ("navidrome".equals(src) && id.length() > 0) {
                return subsonicStreamUrl(id);
            }
            if ((item.optBoolean("_lx", false) || isLxAggMode()) && src.length() > 0 && id.length() > 0) {
                String u = resolveLxMusicUrl(item);
                if (u.length() > 0) return u;
            }
            if ((item.optBoolean("_agg", false) || isGoMusicAggMode()) && src.length() > 0 && id.length() > 0) {
                String u = resolveGoMusicUrl(item);
                if (u.length() > 0) return u;
            }
            if ("netease".equals(src) && id.length() > 0) {
                return resolveNeteaseUrl(id);
            }
            if ("qq".equals(src) && mid.length() > 0) {
                return resolveQqUrl(mid, mmid);
            }
            if ("kuwo".equals(src) && id.length() > 0) {
                return resolveKuwoUrl(id);
            }
        } catch (Throwable t) {
            L.w("resolveTrackUrl 失败 src=" + src + " id=" + id + ": " + t.getMessage());
        }
        return "";
    }

    private static String resolveNeteaseUrl(String id) throws Exception {
        String mode = ConfigAgent.str("music.netease.mode", "device");
        String api = normBase(ConfigAgent.getStr("music.netease.api"));
        String ck = ConfigAgent.getStr("music.netease.cookie");
        JSONObject res;
        if ("docker".equals(mode) && api.length() > 0) {
            res = dockerGet(api + "/song/url/v1?id=" + TlsHttp.urlEnc(id) + "&level=exhigh", ck);
        } else {
            res = NetEaseDirect.songUrl(id, "exhigh", ck);
        }
        JSONArray data = res == null ? null : res.optJSONArray("data");
        if (data != null && data.length() > 0) {
            JSONObject first = data.optJSONObject(0);
            String u = first == null ? "" : first.optString("url", "").trim();
            if (u.startsWith("http://") || u.startsWith("https://")) return u;
        }
        return "";
    }

    private static String getCachedQqSip(String dockerApi) {
        long now = System.currentTimeMillis();
        String sip = cachedQqSip;
        if (sip.length() > 0 && now < cachedQqSipExpireMs) return sip;
        String found = "";
        if (dockerApi != null && dockerApi.length() > 0) {
            found = extractFirstSip(dockerGet(dockerApi + "/song/get_cdn_dispatch", ""));
        }
        if (found.length() == 0) {
            try { found = extractFirstSip(QqDirect.getCdnDispatch()); } catch (Throwable ignore) { }
        }
        if (found.length() > 0) {
            cachedQqSip = found;
            cachedQqSipExpireMs = now + QQ_SIP_TTL_MS;
            return found;
        }
        return "http://ws.stream.qqmusic.qq.com/";
    }

    private static String resolveQqUrl(String mid, String mmid) throws Exception {
        String mode = ConfigAgent.str("music.qq.mode", "device");
        String api = normBase(ConfigAgent.getStr("music.qq.api"));
        String ck = ConfigAgent.getStr("music.qq.cookie");

        String dockerApi = ("docker".equals(mode) && api.length() > 0) ? api : "";
        String host = getCachedQqSip(dockerApi);
        String httpCk = com.r1.hub.auth.QqDirect.toHttpCookie(ck);
        if (dockerApi.length() > 0) {
            String[] fts = {"12", "13", "14", "0"};
            for (int i = 0; i < fts.length; i++) {
                JSONObject r = dockerGet(dockerApi + "/song/" + TlsHttp.urlEnc(mid)
                        + "/url?file_type=" + fts[i] + "&media_mid=" + TlsHttp.urlEnc(mmid), httpCk);
                String purl = extractQqPurl(r);
                if (purl.length() > 0) return buildQqPlayUrl(host, purl);
            }
        }
        String[] fts = {"12", "0"};
        for (int i = 0; i < fts.length; i++) {
            JSONObject r = QqDirect.songUrl(mid, mmid, fts[i], ck);
            String purl = extractQqPurl(r);
            if (purl.length() > 0) return buildQqPlayUrl(host, purl);
        }
        return "";
    }

    private static String resolveGoMusicUrl(JSONObject item) {
        String api = aggApiBase();
        if (api.length() == 0) return "";
        String id = item.optString("id", "").trim();
        String src = item.optString("source", "").trim().toLowerCase();
        if (id.length() == 0 || src.length() == 0) return "";
        String qLevel = ConfigAgent.str("music.agg.quality", "auto");
        String extra = item.optString("extra", "").trim();
        String title = item.optString("title", "").trim();
        String artist = item.optString("artist", "").trim();

        StringBuilder q = new StringBuilder();
        q.append("id=").append(TlsHttp.urlEnc(id));
        q.append("&source=").append(TlsHttp.urlEnc(src));
        q.append("&quality=").append(TlsHttp.urlEnc(qLevel));
        if (extra.length() > 0) q.append("&extra=").append(TlsHttp.urlEnc(extra));

        JSONObject r = dockerGet(api + "/api/v1/music/url?" + q.toString(), "");
        JSONObject data = r == null ? null : r.optJSONObject("data");
        String directUrl = data == null ? "" : data.optString("url", "").trim();
        if (!directUrl.startsWith("http://") && !directUrl.startsWith("https://")) {
            return "";
        }
        StringBuilder stream = new StringBuilder(api);
        stream.append("/api/v1/music/stream?id=").append(TlsHttp.urlEnc(id));
        stream.append("&source=").append(TlsHttp.urlEnc(src));
        stream.append("&quality=").append(TlsHttp.urlEnc(qLevel));
        if (title.length() > 0) stream.append("&name=").append(TlsHttp.urlEnc(title));
        if (artist.length() > 0) stream.append("&artist=").append(TlsHttp.urlEnc(artist));
        if (extra.length() > 0) stream.append("&extra=").append(TlsHttp.urlEnc(extra));
        return stream.toString();
    }

    public static String resolveKuwoUrl(String id) throws Exception {
        String mode = ConfigAgent.str("music.kuwo.mode", "device");
        String api = normBase(ConfigAgent.getStr("music.kuwo.api"));
        String rawCk = ConfigAgent.getStr("music.kuwo.cookie");
        String ck = com.r1.hub.auth.QqDirect.toHttpCookie(rawCk);
        if ("docker".equals(mode) && api.length() > 0) {
            JSONObject r = dockerGet(api + "/url?id=" + TlsHttp.urlEnc(id), ck);
            String u = r == null ? "" : r.optString("url", "").trim();
            if (u.startsWith("http://") || u.startsWith("https://")) return u;
        }
        String uid = ConfigAgent.getStr("auth.kuwo.uid");
        if (uid.length() == 0) uid = "C_APK_guanwang_" + System.currentTimeMillis();
        String[] mobiBrs = {"320kmp3", "192kmp3", "128kmp3"};
        int mobiNetErr = 0;
        for (int i = 0; i < mobiBrs.length; i++) {
            try {
                String mu = "https://mobi.kuwo.cn/mobi.s?f=web&source=kwplayercar_ar_6.0.0.9_B_jiakong_vh.apk"
                        + "&from=PC&type=convert_url_with_sign&br=" + mobiBrs[i]
                        + "&rid=" + TlsHttp.urlEnc(id) + "&user=" + TlsHttp.urlEnc(uid);
                TlsHttp.Resp mr = TlsHttp.get(mu, null, ck, true, 4500);
                String mt = mr.text().trim();
                if (mt.startsWith("{")) {
                    JSONObject mo = new JSONObject(mt);
                    JSONObject md = mo.optJSONObject("data");
                    String u = md == null ? "" : md.optString("url", "").trim();
                    if (u.startsWith("http://") || u.startsWith("https://")) return u;
                }
            } catch (java.io.IOException ioe) {
                if (++mobiNetErr >= 1) break; // 网络不可达/超时直接跳备源，避免 3×超时串联
            } catch (Throwable ignored) { }
        }
        String[] brs = {"320kmp3", "192kmp3", "128kmp3"};
        int antiNetErr = 0;
        for (int i = 0; i < brs.length; i++) {
            try {
                String url = "http://antiserver.kuwo.cn/anti.s?rid=MUSIC_" + TlsHttp.urlEnc(id)
                        + "&response=url&type=convert_url3&br=" + brs[i];
                TlsHttp.Resp r = TlsHttp.get(url, null, ck, true, 4500);
                String txt = r.text().trim();
                if (txt.startsWith("{")) {
                    JSONObject o = new JSONObject(txt);
                    String u = o.optString("url", "").trim();
                    if (u.startsWith("http://") || u.startsWith("https://")) return u;
                } else if (txt.startsWith("http://") || txt.startsWith("https://")) {
                    return txt;
                }
            } catch (java.io.IOException ioe) {
                if (++antiNetErr >= 1) break;
            } catch (Throwable ignored) { }
        }
        return "";
    }

    // ==================== 热榜推荐 ====================

    private static JSONArray fetchHot(String src, String board, int limit) {
        JSONArray out = new JSONArray();
        try {
            if (isGoMusicAggMode()) {
                String api = aggApiBase();
                JSONObject r = dockerGet(api + "/api/v1/ranking/hot?source=" + TlsHttp.urlEnc(src) + "&limit=" + limit, "");
                JSONObject data = r == null ? null : r.optJSONObject("data");
                JSONArray songs = data == null ? null : data.optJSONArray("songs");
                if (songs != null) {
                    for (int i = 0; i < songs.length() && out.length() < limit; i++) {
                        JSONObject s = songs.optJSONObject(i);
                        if (s != null) out.put(normalizeGoMusicTrack(s));
                    }
                    if (out.length() > 0) return out;
                }
            }
            if ("netease".equals(src)) {
                String pid = "new".equals(board) ? "3779629"
                        : ("soar".equals(board) ? "19723756" : "3778678");
                out = fetchNeteasePlaylistTracks(pid, limit);
                if (out.length() == 0) {
                    JSONObject ns = NetEaseDirect.personalNewSongs(limit, ConfigAgent.getStr("music.netease.cookie"));
                    JSONArray res = ns == null ? null : ns.optJSONArray("result");
                    if (res != null) {
                        for (int i = 0; i < res.length() && out.length() < limit; i++) {
                            JSONObject item = res.optJSONObject(i);
                            JSONObject song = item == null ? null : item.optJSONObject("song");
                            if (song != null) out.put(normalizeNeteaseTrack(song));
                        }
                    }
                }
            } else if ("qq".equals(src)) {
                int topId = "new".equals(board) ? 27 : ("soar".equals(board) ? 62 : 26);
                String url = "https://c.y.qq.com/v8/fcg-bin/fcg_v8_toplist_cp.fcg?topid="
                        + topId + "&format=json&inCharset=utf8&outCharset=utf-8";
                Map<String, String> hdrs = new LinkedHashMap<String, String>();
                hdrs.put("Referer", "https://y.qq.com/");
                TlsHttp.Resp r = TlsHttp.get(url, hdrs, "", true);
                JSONObject raw = new JSONObject(r.text());
                JSONArray sl = raw.optJSONArray("songlist");
                if (sl != null) {
                    for (int i = 0; i < sl.length() && out.length() < limit; i++) {
                        JSONObject row = sl.optJSONObject(i);
                        JSONObject data = row == null ? null : row.optJSONObject("data");
                        if (data != null) out.put(normalizeQqTrack(data));
                    }
                }
            }
        } catch (Throwable t) {
            L.w("fetchHot 失败 src=" + src + " board=" + board + ": " + t.getMessage());
        }
        return out;
    }

    // ==================== 我的歌单 & 推荐歌单 ====================

    private static JSONObject fetchPlaylists(String src) {
        JSONObject d = J.obj();
        J.put(d, "source", src);
        JSONArray userLists = new JSONArray();
        JSONArray featured = new JSONArray();
        String note = "";

        try {
            if ("netease_podcast".equals(src)) {
                J.put(d, "featured", searchPodcasts("热门播客", 12));
                J.put(d, "userLists", userLists);
                J.put(d, "note", note);
                return d;
            }
            if ("navidrome".equals(src)) {
                String u = subsonicUrl("getPlaylists.view", "");
                if (u.length() == 0) {
                    note = "请先在「设备 -> 音源」填好 Navidrome 地址与账密";
                } else {
                    TlsHttp.Resp r = TlsHttp.get(u, null, "", true);
                    JSONObject root = new JSONObject(r.text());
                    JSONObject sub = root.optJSONObject("subsonic-response");
                    JSONObject pls = sub == null ? null : sub.optJSONObject("playlists");
                    JSONArray arr = pls == null ? null : pls.optJSONArray("playlist");
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            JSONObject p = arr.optJSONObject(i);
                            if (p == null) continue;
                            JSONObject row = J.obj();
                            J.put(row, "id", p.optString("id", ""));
                            J.put(row, "title", p.optString("name", "未命名歌单"));
                            J.put(row, "count", Integer.valueOf(p.optInt("songCount", 0)));
                            J.put(row, "source", "navidrome");
                            userLists.put(row);
                        }
                    }
                }
            } else if (isGoMusicAggMode()) {
                String api = aggApiBase();
                JSONObject ur = dockerGet(api + "/api/v1/playlist/user?source=" + TlsHttp.urlEnc(src) + "&limit=30", "");
                JSONObject ud = ur == null ? null : ur.optJSONObject("data");
                JSONArray upl = ud == null ? null : ud.optJSONArray("playlists");
                if (upl != null) {
                    for (int i = 0; i < upl.length(); i++) {
                        JSONObject p = upl.optJSONObject(i);
                        if (p == null) continue;
                        JSONObject row = J.obj();
                        J.put(row, "id", p.optString("id", ""));
                        J.put(row, "title", p.optString("name", "未命名歌单"));
                        J.put(row, "count", Integer.valueOf(p.optInt("track_count", 0)));
                        J.put(row, "pic", p.optString("cover", ""));
                        J.put(row, "source", p.optString("source", src));
                        userLists.put(row);
                    }
                }
                JSONObject rr = dockerGet(api + "/api/v1/playlist/recommend?sources=" + TlsHttp.urlEnc(src), "");
                JSONArray rpl = rr == null ? null : rr.optJSONArray("data");
                if (rpl != null) {
                    for (int i = 0; i < rpl.length() && featured.length() < 12; i++) {
                        JSONObject p = rpl.optJSONObject(i);
                        if (p == null) continue;
                        JSONObject row = J.obj();
                        J.put(row, "id", p.optString("id", ""));
                        J.put(row, "title", p.optString("name", "精选歌单"));
                        J.put(row, "count", Integer.valueOf(p.optInt("track_count", 0)));
                        J.put(row, "pic", p.optString("cover", ""));
                        J.put(row, "source", p.optString("source", src));
                        featured.put(row);
                    }
                }
                if (userLists.length() == 0) {
                    note = "在「音源设置 → 聚合音乐 API」完成该平台扫码后，可同步个人歌单";
                }
            } else if ("qq".equals(src)) {
                String uid = ConfigAgent.getStr("auth.qq.uid");
                String ck = ConfigAgent.getStr("music.qq.cookie");
                if (uid.length() > 0 && ck.length() > 0) {
                    String u = "https://c.y.qq.com/rsc/fcgi-bin/fcg_get_created_songlist.fcg?hostuin="
                            + TlsHttp.urlEnc(uid) + "&format=json&utf8=1";
                    Map<String, String> hdrs = new LinkedHashMap<String, String>();
                    hdrs.put("Referer", "https://y.qq.com/");
                    TlsHttp.Resp r = TlsHttp.get(u, hdrs, com.r1.hub.auth.QqDirect.toHttpCookie(ck), true);
                    JSONObject raw = new JSONObject(r.text());
                    JSONObject data = raw.optJSONObject("data");
                    JSONArray cl = data == null ? null : data.optJSONArray("cdlist");
                    if (cl != null) {
                        for (int i = 0; i < cl.length(); i++) {
                            JSONObject p = cl.optJSONObject(i);
                            if (p == null) continue;
                            String tid = String.valueOf(p.optLong("tid", 0L));
                            if ("0".equals(tid)) continue;
                            JSONObject row = J.obj();
                            J.put(row, "id", tid);
                            J.put(row, "title", p.optString("dissname", ""));
                            J.put(row, "count", Integer.valueOf(p.optInt("songnum", 0)));
                            J.put(row, "pic", p.optString("dir_pic_url2", ""));
                            J.put(row, "source", "qq");
                            userLists.put(row);
                        }
                    }
                } else {
                    note = "在「音源」登录 QQ 音乐后可同步个人歌单";
                }
                // QQ 官方热歌/新歌/怀旧榜单作为预设歌单，免登录可直接整单播
                featured.put(quickPlaylist("toplist:26", "QQ 热歌榜 TOP30", 30, "qq"));
                featured.put(quickPlaylist("toplist:27", "QQ 新歌榜 TOP30", 30, "qq"));
                featured.put(quickPlaylist("toplist:62", "QQ 飙升榜 TOP30", 30, "qq"));
            } else {
                // NetEase
                String uid = ConfigAgent.getStr("auth.netease.uid");
                String ck = ConfigAgent.getStr("music.netease.cookie");
                String mode = ConfigAgent.str("music.netease.mode", "device");
                String api = normBase(ConfigAgent.getStr("music.netease.api"));
                if (ck.length() > 0) {
                    userLists.put(quickPlaylist("daily", "每日推荐歌曲", 30, "netease"));
                }
                if (uid.length() > 0) {
                    JSONObject res = ("docker".equals(mode) && api.length() > 0)
                            ? dockerGet(api + "/user/playlist?uid=" + TlsHttp.urlEnc(uid), ck)
                            : NetEaseDirect.userPlaylists(uid, 30, 0, ck);
                    JSONArray pl = res == null ? null : res.optJSONArray("playlist");
                    if (pl != null) {
                        for (int i = 0; i < pl.length(); i++) {
                            JSONObject p = pl.optJSONObject(i);
                            if (p == null) continue;
                            JSONObject row = J.obj();
                            J.put(row, "id", String.valueOf(p.optLong("id", 0L)));
                            J.put(row, "title", p.optString("name", ""));
                            J.put(row, "count", Integer.valueOf(p.optInt("trackCount", 0)));
                            J.put(row, "pic", p.optString("coverImgUrl", ""));
                            J.put(row, "source", "netease");
                            userLists.put(row);
                        }
                    }
                } else {
                    note = "在「音源」扫码登录网易云账号后，可同步「我喜欢的音乐」和个人歌单";
                }
                featured.put(quickPlaylist("3136952023", "私人雷达", 30, "netease"));
                featured.put(quickPlaylist("5320167908", "新歌雷达", 30, "netease"));
                featured.put(quickPlaylist("5362359247", "时光雷达", 30, "netease"));
                JSONObject top = NetEaseDirect.topPlaylists("全部", 8, ck);
                JSONArray tpl = top == null ? null : top.optJSONArray("playlists");
                if (tpl != null) {
                    for (int i = 0; i < tpl.length(); i++) {
                        JSONObject p = tpl.optJSONObject(i);
                        if (p == null) continue;
                        JSONObject row = J.obj();
                        J.put(row, "id", String.valueOf(p.optLong("id", 0L)));
                        J.put(row, "title", p.optString("name", ""));
                        J.put(row, "count", Integer.valueOf(p.optInt("trackCount", 0)));
                        J.put(row, "pic", p.optString("coverImgUrl", ""));
                        J.put(row, "source", "netease");
                        featured.put(row);
                    }
                }
            }
        } catch (Throwable t) {
            L.w("fetchPlaylists 失败 src=" + src + ": " + t.getMessage());
            if (note.length() == 0) note = "获取歌单失败：" + t.getMessage();
        }

        J.put(d, "userLists", userLists);
        J.put(d, "featured", featured);
        J.put(d, "note", note);
        return d;
    }

    private static JSONArray fetchPlaylistTracks(String src, String id) {
        try {
            if ("netease_podcast".equals(src)) {
                return fetchNeteasePodcastTracks(id, 30);
            }
            if ("navidrome".equals(src)) {
                String u = subsonicUrl("getPlaylist.view", "&id=" + TlsHttp.urlEnc(id));
                if (u.length() == 0) return new JSONArray();
                TlsHttp.Resp r = TlsHttp.get(u, null, "", true);
                JSONObject root = new JSONObject(r.text());
                JSONObject sub = root.optJSONObject("subsonic-response");
                JSONObject pl = sub == null ? null : sub.optJSONObject("playlist");
                JSONArray entries = pl == null ? null : pl.optJSONArray("entry");
                JSONArray out = new JSONArray();
                if (entries != null) {
                    for (int i = 0; i < entries.length() && i < 60; i++) {
                        JSONObject e = entries.optJSONObject(i);
                        if (e != null) out.put(normalizeSubsonicTrack(e));
                    }
                }
                return out;
            }
            if (isGoMusicAggMode()) {
                String api = aggApiBase();
                JSONObject r = dockerGet(api + "/api/v1/playlist/detail?id=" + TlsHttp.urlEnc(id) + "&source=" + TlsHttp.urlEnc(src), "");
                JSONArray songs = r == null ? null : r.optJSONArray("data");
                JSONArray out = new JSONArray();
                if (songs != null) {
                    for (int i = 0; i < songs.length() && i < 60; i++) {
                        JSONObject s = songs.optJSONObject(i);
                        if (s != null) out.put(normalizeGoMusicTrack(s));
                    }
                    if (out.length() > 0) return out;
                }
            }
            if ("qq".equals(src)) {
                if (id.startsWith("toplist:")) {
                    String tid = id.substring("toplist:".length());
                    String board = "27".equals(tid) ? "new" : ("62".equals(tid) ? "soar" : "hot");
                    return fetchHot("qq", board, 30);
                }
                String u = "https://c.y.qq.com/qzone/fcg-bin/fcg_ucc_getcdinfo_byids_cp.fcg?type=1&json=1&utf8=1&onlysong=0&new_format=1&disstid="
                        + TlsHttp.urlEnc(id) + "&format=json";
                Map<String, String> hdrs = new LinkedHashMap<String, String>();
                hdrs.put("Referer", "https://y.qq.com/");
                String ck = com.r1.hub.auth.QqDirect.toHttpCookie(ConfigAgent.getStr("music.qq.cookie"));
                TlsHttp.Resp r = TlsHttp.get(u, hdrs, ck, true);
                JSONObject raw = new JSONObject(r.text());
                JSONArray cdlist = raw.optJSONArray("cdlist");
                JSONObject first = (cdlist != null && cdlist.length() > 0) ? cdlist.optJSONObject(0) : null;
                JSONArray list = first == null ? null : first.optJSONArray("songlist");
                JSONArray out = new JSONArray();
                if (list != null) {
                    for (int i = 0; i < list.length() && i < 60; i++) {
                        JSONObject s = list.optJSONObject(i);
                        if (s != null) out.put(normalizeQqTrack(s));
                    }
                }
                return out;
            }
            // NetEase
            if ("daily".equals(id)) {
                String ck = ConfigAgent.getStr("music.netease.cookie");
                JSONObject res = NetEaseDirect.recommendSongs(ck);
                JSONObject data = res == null ? null : res.optJSONObject("data");
                JSONArray ds = data == null ? null : data.optJSONArray("dailySongs");
                JSONArray out = new JSONArray();
                if (ds != null) {
                    for (int i = 0; i < ds.length() && i < 60; i++) {
                        JSONObject s = ds.optJSONObject(i);
                        if (s != null) out.put(normalizeNeteaseTrack(s));
                    }
                }
                return out;
            }
            return fetchNeteasePlaylistTracks(id, 50);
        } catch (Throwable t) {
            L.w("fetchPlaylistTracks 失败 src=" + src + " id=" + id + ": " + t.getMessage());
            return new JSONArray();
        }
    }

    private static JSONArray fetchNeteasePlaylistTracks(String pid, int limit) throws Exception {
        String mode = ConfigAgent.str("music.netease.mode", "device");
        String api = normBase(ConfigAgent.getStr("music.netease.api"));
        String ck = ConfigAgent.getStr("music.netease.cookie");
        JSONArray out = new JSONArray();
        if ("docker".equals(mode) && api.length() > 0) {
            JSONObject r = dockerGet(api + "/playlist/track/all?id=" + TlsHttp.urlEnc(pid) + "&limit=" + limit, ck);
            JSONArray songs = r == null ? null : r.optJSONArray("songs");
            if (songs != null) {
                for (int i = 0; i < songs.length() && out.length() < limit; i++) {
                    JSONObject s = songs.optJSONObject(i);
                    if (s != null) out.put(normalizeNeteaseTrack(s));
                }
                return out;
            }
        }
        JSONObject det = NetEaseDirect.playlistDetail(pid, ck);
        JSONObject pl = det == null ? null : det.optJSONObject("playlist");
        JSONArray tracks = pl == null ? null : pl.optJSONArray("tracks");
        if (tracks != null) {
            for (int i = 0; i < tracks.length() && out.length() < limit; i++) {
                JSONObject s = tracks.optJSONObject(i);
                if (s != null) out.put(normalizeNeteaseTrack(s));
            }
        }
        return out;
    }

    // ==================== 歌词抓取 ====================

    private static JSONObject fetchLyrics(String title, String artist, String src, String id) {
        JSONObject d = J.obj();
        JSONArray lines = new JSONArray();
        String matchedId = id;
        String cover = "";
        try {
            if (isLxAggMode() && src.length() > 0 && id.length() > 0 && !"navidrome".equals(src)) {
                String lrcTxt = fetchLxLyric(src, id);
                if (lrcTxt.length() > 0) {
                    parseLrcLines(lrcTxt, lines);
                    J.put(d, "lines", lines);
                    J.put(d, "cover", cover);
                    J.put(d, "count", Integer.valueOf(lines.length()));
                    return d;
                }
            } else if (isGoMusicAggMode() && src.length() > 0 && id.length() > 0 && !"navidrome".equals(src)) {
                JSONObject r = dockerGet(aggApiBase() + "/api/v1/music/lyric?id="
                        + TlsHttp.urlEnc(id) + "&source=" + TlsHttp.urlEnc(src), "");
                JSONObject data = r == null ? null : r.optJSONObject("data");
                String lrcTxt = data == null ? "" : data.optString("lyric", "");
                if (lrcTxt.length() > 0) {
                    parseLrcLines(lrcTxt, lines);
                    J.put(d, "lines", lines);
                    J.put(d, "cover", cover);
                    J.put(d, "count", Integer.valueOf(lines.length()));
                    return d;
                }
            }
            String ck = ConfigAgent.getStr("music.netease.cookie");
            if (!"netease".equals(src) || matchedId.length() == 0 || !isDigits(matchedId)) {
                String q = (title + " " + artist).trim();
                if (q.length() > 0) {
                    JSONArray hits = searchNetease(q, 3);
                    if (hits.length() > 0) {
                        JSONObject best = hits.optJSONObject(0);
                        matchedId = best.optString("id", "");
                        cover = best.optString("pic", "");
                    }
                }
            }
            if (matchedId.length() > 0 && isDigits(matchedId)) {
                String u = "https://music.163.com/api/song/lyric?id=" + TlsHttp.urlEnc(matchedId) + "&lv=1&tv=-1";
                Map<String, String> hdrs = new LinkedHashMap<String, String>();
                hdrs.put("Referer", "https://music.163.com/");
                TlsHttp.Resp r = TlsHttp.get(u, hdrs, ck, true);
                JSONObject raw = new JSONObject(r.text());
                JSONObject lrcObj = raw.optJSONObject("lrc");
                String lrcTxt = lrcObj == null ? "" : lrcObj.optString("lyric", "");
                if (lrcTxt.length() > 0) {
                    parseLrcLines(lrcTxt, lines);
                }
            }
        } catch (Throwable t) {
            L.w("fetchLyrics 失败: " + t.getMessage());
        }
        J.put(d, "lines", lines);
        J.put(d, "cover", cover);
        J.put(d, "count", Integer.valueOf(lines.length()));
        return d;
    }

    private static void parseLrcLines(String raw, JSONArray out) {
        List<JSONObject> parsed = new ArrayList<JSONObject>();
        String[] rows = raw.split("\\r?\\n");
        for (int i = 0; i < rows.length; i++) {
            String line = rows[i].trim();
            if (line.length() == 0) continue;
            int idx = 0;
            List<Integer> times = new ArrayList<Integer>();
            while (idx < line.length() && line.charAt(idx) == '[') {
                int close = line.indexOf(']', idx);
                if (close < 0) break;
                String tag = line.substring(idx + 1, close);
                int ms = parseLrcTagMs(tag);
                if (ms >= 0) times.add(Integer.valueOf(ms));
                idx = close + 1;
            }
            String text = line.substring(idx).trim();
            if (times.isEmpty() || text.length() == 0) continue;
            for (int j = 0; j < times.size(); j++) {
                JSONObject o = J.obj();
                J.put(o, "t", times.get(j));
                J.put(o, "txt", text);
                parsed.add(o);
            }
        }
        Collections.sort(parsed, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                return Integer.compare(a.optInt("t", 0), b.optInt("t", 0));
            }
        });
        for (int i = 0; i < parsed.size(); i++) out.put(parsed.get(i));
    }

    private static int parseLrcTagMs(String tag) {
        int col = tag.indexOf(':');
        if (col <= 0) return -1;
        try {
            int min = Integer.parseInt(tag.substring(0, col).trim());
            double sec = Double.parseDouble(tag.substring(col + 1).trim());
            return (int) Math.round((min * 60.0 + sec) * 1000.0);
        } catch (Throwable t) {
            return -1;
        }
    }

    // ==================== 睡眠定时 ====================

    private static void setSleepTimer(int minutes, final boolean offLight) {
        synchronized (SLEEP_LOCK) {
            if (sleepTimer != null) {
                sleepTimer.cancel();
                sleepTimer = null;
            }
            if (minutes <= 0) {
                sleepEndAtMs = 0L;
                sleepOffLight = false;
                return;
            }
            long delayMs = minutes * 60L * 1000L;
            sleepEndAtMs = System.currentTimeMillis() + delayMs;
            sleepOffLight = offLight;
            sleepTimer = new Timer("hub-sleep-timer", true);
            sleepTimer.schedule(new TimerTask() {
                @Override
                public void run() {
                    synchronized (SLEEP_LOCK) {
                        sleepEndAtMs = 0L;
                        sleepTimer = null;
                    }
                    L.i("睡眠定时触发：暂停播放" + (offLight ? " 并关闭氛围灯" : ""));
                    try { PCtl.pause(); } catch (Throwable ignore) { }
                    if (offLight) {
                        try { LightAgent.power(false); } catch (Throwable ignore) { }
                    }
                }
            }, delayMs);
        }
    }

    private static JSONObject sleepSnapshot() {
        JSONObject d = J.obj();
        long end = sleepEndAtMs;
        long remMs = end > 0 ? Math.max(0L, end - System.currentTimeMillis()) : 0L;
        if (end > 0 && remMs == 0L) sleepEndAtMs = 0L;
        J.put(d, "active", Boolean.valueOf(remMs > 0));
        J.put(d, "remainingSec", Long.valueOf(remMs / 1000L));
        J.put(d, "offLight", Boolean.valueOf(sleepOffLight));
        return d;
    }

    // ==================== 通用辅助 ====================

    private static JSONObject dockerGet(String fullUrl, String cookie) {
        try {
            TlsHttp.Resp r = TlsHttp.get(fullUrl, null, cookie == null ? "" : cookie, true);
            String txt = r.text().trim();
            return txt.length() == 0 ? null : new JSONObject(txt);
        } catch (Throwable t) {
            L.w("Docker API 请求失败 url=" + fullUrl + ": " + t.getMessage());
            return null;
        }
    }

    private static String subsonicUrl(String endpoint, String extraParams) {
        String base = normBase(ConfigAgent.getStr("music.local.url"));
        String user = ConfigAgent.getStr("music.local.user");
        String pass = ConfigAgent.getStr("music.local.pass");
        if (base.length() == 0 || user.length() == 0) return "";
        String salt = "r1h" + (System.currentTimeMillis() % 100000);
        String token = md5Hex(pass + salt);
        return base + "/rest/" + endpoint
                + "?u=" + TlsHttp.urlEnc(user)
                + "&t=" + token
                + "&s=" + salt
                + "&v=1.16.1&c=r1hub&f=json"
                + (extraParams == null ? "" : extraParams);
    }

    private static String subsonicStreamUrl(String id) {
        String br = ConfigAgent.str("music.local.bitrate", "192");
        return subsonicUrl("stream.view", "&id=" + TlsHttp.urlEnc(id) + "&format=mp3&maxBitRate=" + TlsHttp.urlEnc(br));
    }

    private static String md5Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] dig = md.digest((s == null ? "" : s).getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < dig.length; i++) {
                int v = dig[i] & 0xFF;
                if (v < 16) sb.append('0');
                sb.append(Integer.toHexString(v));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static JSONObject quickPlaylist(String id, String title, int count, String src) {
        JSONObject row = J.obj();
        J.put(row, "id", id);
        J.put(row, "title", title);
        J.put(row, "count", Integer.valueOf(count));
        J.put(row, "source", src);
        return row;
    }

    private static String extractFirstSip(JSONObject cdn) {
        if (cdn == null) return "";
        JSONObject data = cdn.optJSONObject("data");
        JSONArray sip = data == null ? null : data.optJSONArray("sip");
        if (sip != null && sip.length() > 0) return sip.optString(0, "").trim();
        return "";
    }

    private static String extractQqPurl(JSONObject r) {
        if (r == null) return "";
        JSONObject d = r.optJSONObject("data");
        JSONArray arr = d == null ? null : d.optJSONArray("data");
        if (arr != null && arr.length() > 0) {
            JSONObject first = arr.optJSONObject(0);
            if (first != null) return first.optString("purl", "").trim();
        }
        return "";
    }

    private static String buildQqPlayUrl(String host, String purl) {
        if (purl.startsWith("http://") || purl.startsWith("https://")) return purl;
        if (!host.endsWith("/")) host += "/";
        while (purl.startsWith("/")) purl = purl.substring(1);
        return host + purl;
    }

    private static String joinNames(JSONArray arr, String field) {
        if (arr == null || arr.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            String n = o == null ? "" : o.optString(field, "").trim();
            if (n.length() > 0) {
                if (sb.length() > 0) sb.append(" / ");
                sb.append(n);
            }
        }
        return sb.toString();
    }

    private static JSONArray sliceArr(JSONArray src, int limit) {
        JSONArray out = new JSONArray();
        for (int i = 0; i < src.length() && i < limit; i++) {
            out.put(src.opt(i));
        }
        return out;
    }

    private static JSONObject cloneObj(JSONObject src) {
        if (src == null) return J.obj();
        try { return new JSONObject(src.toString()); }
        catch (Throwable t) { return src; }
    }

    private static String unescapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&amp;", "&").replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ");
    }

    private static String normBase(String u) {
        if (u == null) return "";
        String s = u.trim();
        if (s.length() == 0) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://" + s;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static boolean isDigits(String s) {
        if (s == null || s.length() == 0) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }

    private static int parseIntSafe(String s, int defVal) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable t) { return defVal; }
    }

    private static int clamp(int v, int lo, int hi) {
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }

    // ==================== 音源切换 / 雷达 / 私人FM / 播客 / 电台 ====================

    private static JSONObject switchSource(String rawSrc) {
        if (isAggMode()) {
            return J.err("", "E_NOT_APPLICABLE", "当前处于聚合音乐 API 模式，请切为多容器 API 后再切换单平台音源");
        }
        String s = rawSrc == null ? "" : rawSrc.trim().toLowerCase();
        if ("qqmusic".equals(s)) s = "qq";
        if ("local".equals(s)) s = "navidrome";
        if (!"netease".equals(s) && !"qq".equals(s) && !"kuwo".equals(s) && !"navidrome".equals(s)) {
            return J.err("", "E_BAD_ARG", "不支持的音源：" + rawSrc);
        }
        String curOrd = normOrder(ConfigAgent.getStr("music.order"));
        List<String> next = new ArrayList<String>();
        next.add(s);
        String[] parts = curOrd.split(",");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i].trim();
            if (!p.isEmpty() && !next.contains(p)) next.add(p);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < next.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(next.get(i));
        }
        JSONObject vals = J.obj();
        J.put(vals, "music.order", sb.toString());
        if ("navidrome".equals(s)) {
            J.put(vals, "music.local.enabled", Boolean.TRUE);
        } else {
            J.put(vals, "music." + s + ".enabled", Boolean.TRUE);
        }
        String err = ConfigAgent.setAll(vals);
        if (err != null) return J.err("", err, "切换默认音源失败");
        JSONObject d = sourceSnapshot();
        String label = sourceLabel(s);
        J.put(d, "switched", s);
        J.put(d, "label", label);
        J.put(d, "spoken", "已将默认音源切换为" + label);
        return J.ok("", d);
    }

    private static JSONObject playSpecial(String kind, String q) {
        if (!PCtl.available()) {
            return J.err("", PCtl.E_NO_PLAYER, PCtl.unavailableReason());
        }
        JSONArray candidates = new JSONArray();
        String label = "音乐";
        try {
            String neCk = ConfigAgent.getStr("music.netease.cookie");
            if ("daily".equals(kind)) {
                label = "每日推荐";
                candidates = fetchPlaylistTracks("netease", "daily");
                if (candidates.length() == 0) {
                    JSONObject ns = NetEaseDirect.personalNewSongs(25, neCk);
                    JSONArray res = ns == null ? null : ns.optJSONArray("result");
                    if (res != null) {
                        for (int i = 0; i < res.length(); i++) {
                            JSONObject item = res.optJSONObject(i);
                            JSONObject song = item == null ? null : item.optJSONObject("song");
                            if (song != null) candidates.put(normalizeNeteaseTrack(song));
                        }
                    }
                }
                if (candidates.length() == 0) candidates = fetchHot("netease", "hot", 25);
            } else if ("liked".equals(kind)) {
                label = "我喜欢的歌";
                String neUid = ConfigAgent.getStr("auth.netease.uid");
                if (neUid.length() > 0 && neCk.length() > 0) {
                    JSONObject upl = NetEaseDirect.userPlaylists(neUid, 5, 0, neCk);
                    JSONArray arr = upl == null ? null : upl.optJSONArray("playlist");
                    if (arr != null && arr.length() > 0) {
                        String favId = String.valueOf(arr.optJSONObject(0).optLong("id", 0L));
                        if (!"0".equals(favId)) candidates = fetchNeteasePlaylistTracks(favId, 40);
                    }
                }
                if (candidates.length() == 0 && ConfigAgent.getStr("auth.qq.uid").length() > 0) {
                    JSONArray uq = fetchPlaylists("qq").optJSONArray("userLists");
                    if (uq != null && uq.length() > 0) {
                        String qid = uq.optJSONObject(0).optString("id", "");
                        if (!qid.isEmpty()) candidates = fetchPlaylistTracks("qq", qid);
                    }
                }
                if (candidates.length() == 0) {
                    JSONArray localFav = FavAgent.loadItems();
                    if (localFav.length() > 0) {
                        JSONArray qArr = new JSONArray();
                        for (int i = localFav.length() - 1; i >= 0; i--) {
                            JSONObject it = localFav.optJSONObject(i);
                            if (it != null && it.optString("url", "").length() > 0) qArr.put(it);
                        }
                        if (qArr.length() > 0 && PCtl.playQueue(qArr, 0)) {
                            JSONObject d = J.obj();
                            J.put(d, "kind", kind);
                            J.put(d, "count", Integer.valueOf(qArr.length()));
                            J.put(d, "spoken", "正在播放我喜欢的歌");
                            return J.ok("", d);
                        }
                    }
                }
            } else if ("fm".equals(kind)) {
                label = "私人FM";
                JSONObject fm = NetEaseDirect.personalFm(neCk);
                JSONArray arr = fm == null ? null : fm.optJSONArray("data");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject s = arr.optJSONObject(i);
                        if (s != null) candidates.put(normalizeNeteaseTrack(s));
                    }
                }
                if (candidates.length() == 0) candidates = fetchHot("netease", "soar", 25);
            } else if ("radar".equals(kind)) {
                label = q.isEmpty() ? "私人雷达" : q;
                String pid = knownRadarPlaylistId(label);
                if (pid.isEmpty()) {
                    JSONObject sr = NetEaseDirect.playlistSearch(label, 5, neCk);
                    JSONObject res = sr == null ? null : sr.optJSONObject("result");
                    JSONArray pls = res == null ? null : res.optJSONArray("playlists");
                    if (pls != null && pls.length() > 0) {
                        pid = String.valueOf(pls.optJSONObject(0).optLong("id", 0L));
                    }
                }
                if (!pid.isEmpty() && !"0".equals(pid)) {
                    candidates = fetchNeteasePlaylistTracks(pid, 40);
                }
                if (candidates.length() == 0) candidates = fetchHot("netease", "hot", 25);
            } else if ("radio".equals(kind)) {
                label = q.isEmpty() ? "个性电台" : q;
                String kw = label.replace("电台", "").trim();
                if (kw.isEmpty()) kw = "华语";
                JSONObject sr = NetEaseDirect.playlistSearch(kw, 5, neCk);
                JSONObject res = sr == null ? null : sr.optJSONObject("result");
                JSONArray pls = res == null ? null : res.optJSONArray("playlists");
                if (pls != null && pls.length() > 0) {
                    String pid = String.valueOf(pls.optJSONObject(0).optLong("id", 0L));
                    if (!"0".equals(pid)) candidates = fetchNeteasePlaylistTracks(pid, 35);
                }
                if (candidates.length() == 0) candidates = searchMulti(kw, "all", 20);
            } else if ("podcast".equals(kind)) {
                label = q.isEmpty() ? "网易播客" : q;
                JSONArray pods = searchPodcasts(label.replaceAll("^(?:网易)?播客", "").trim(), 5);
                if (pods.length() > 0) {
                    String rid = pods.optJSONObject(0).optString("id", "");
                    candidates = fetchNeteasePodcastTracks(rid, 25);
                }
            }
        } catch (Throwable t) {
            L.w("playSpecial 异常 kind=" + kind + ": " + t.getMessage());
        }
        if (candidates.length() == 0) {
            return J.err("", "E_NOT_FOUND", "没有找到「" + label + "」相关内容");
        }
        JSONArray resolved = resolveBatch(candidates, 0, QUEUE_RESOLVE_LIMIT);
        if (resolved.length() == 0) {
            return J.err("", "E_NO_URL", "「" + label + "」暂无可播链接");
        }
        if (!PCtl.playQueue(resolved, 0)) {
            return J.err("", PCtl.E_NO_API, "推流播放失败");
        }
        JSONObject d = J.obj();
        J.put(d, "kind", kind);
        J.put(d, "label", label);
        J.put(d, "count", Integer.valueOf(resolved.length()));
        J.put(d, "track", resolved.optJSONObject(0));
        J.put(d, "spoken", "正在播放" + label);
        return J.ok("", d);
    }

    private static String knownRadarPlaylistId(String name) {
        if (name == null) return "";
        if (name.contains("私人雷达")) return "3136952023";
        if (name.contains("新歌雷达")) return "5320167908";
        if (name.contains("时光雷达")) return "5362359247";
        if (name.contains("宝藏雷达")) return "5327906368";
        return "";
    }

    private static JSONArray searchPodcasts(String q, int limit) {
        JSONArray out = new JSONArray();
        String kw = (q == null || q.trim().isEmpty()) ? "热门播客" : q.trim();
        try {
            String ck = ConfigAgent.getStr("music.netease.cookie");
            JSONObject res = NetEaseDirect.djRadioSearch(kw, limit, ck);
            JSONObject r = res == null ? null : res.optJSONObject("result");
            JSONArray radios = r == null ? null : r.optJSONArray("djRadios");
            if (radios != null) {
                for (int i = 0; i < radios.length() && out.length() < limit; i++) {
                    JSONObject dj = radios.optJSONObject(i);
                    if (dj == null) continue;
                    JSONObject row = J.obj();
                    J.put(row, "id", String.valueOf(dj.optLong("id", 0L)));
                    J.put(row, "title", dj.optString("name", ""));
                    J.put(row, "count", Integer.valueOf(dj.optInt("programCount", 0)));
                    J.put(row, "pic", dj.optString("picUrl", ""));
                    J.put(row, "source", "netease_podcast");
                    out.put(row);
                }
            }
        } catch (Throwable t) {
            L.w("searchPodcasts 失败: " + t.getMessage());
        }
        return out;
    }

    private static JSONArray fetchNeteasePodcastTracks(String radioId, int limit) {
        JSONArray out = new JSONArray();
        if (radioId == null || radioId.trim().isEmpty()) return out;
        try {
            String ck = ConfigAgent.getStr("music.netease.cookie");
            JSONObject res = NetEaseDirect.djRadioPrograms(radioId.trim(), limit, ck);
            JSONArray progs = res == null ? null : res.optJSONArray("programs");
            if (progs != null) {
                for (int i = 0; i < progs.length() && out.length() < limit; i++) {
                    JSONObject pr = progs.optJSONObject(i);
                    if (pr == null) continue;
                    JSONObject ms = pr.optJSONObject("mainSong");
                    if (ms == null) continue;
                    JSONObject row = normalizeNeteaseTrack(ms);
                    String progName = pr.optString("name", "").trim();
                    if (!progName.isEmpty()) J.put(row, "title", progName);
                    out.put(row);
                }
            }
        } catch (Throwable t) {
            L.w("fetchNeteasePodcastTracks 失败: " + t.getMessage());
        }
        return out;
    }

    // ==================== 按歌手连播 & 在线随机池 ====================

    private static JSONObject playArtist(String artist, int count) {
        if (!PCtl.available()) {
            return J.err("", PCtl.E_NO_PLAYER, PCtl.unavailableReason());
        }
        String normArt = artist.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        JSONArray raw = searchDemandPool(artist, "all", 15, null);
        if (raw.length() == 0) {
            return J.err("", "E_NOT_FOUND", "没有找到歌手「" + artist + "」的歌曲");
        }

        List<JSONObject> exactArtist = new ArrayList<JSONObject>();
        List<JSONObject> others = new ArrayList<JSONObject>();
        Set<String> seen = new HashSet<String>();
        for (int i = 0; i < raw.length(); i++) {
            JSONObject it = raw.optJSONObject(i);
            if (it == null) continue;
            String title = it.optString("title", "").trim();
            String art = it.optString("artist", "").trim();
            String dedupKey = title.toLowerCase(Locale.ROOT) + "|" + art.toLowerCase(Locale.ROOT);
            if (title.isEmpty() || !seen.add(dedupKey)) continue;
            String artNorm = art.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
            if (artNorm.contains(normArt) || normArt.contains(artNorm) && artNorm.length() > 0) {
                exactArtist.add(it);
            } else {
                others.add(it);
            }
        }
        // 分别洗牌，保证精确歌手命中永远排在兜底结果之前
        Collections.shuffle(exactArtist);
        Collections.shuffle(others);
        List<JSONObject> ordered = new ArrayList<JSONObject>(exactArtist);
        if (ordered.size() < count) ordered.addAll(others);
        if (ordered.isEmpty()) {
            return J.err("", "E_NOT_FOUND", "没有找到「" + artist + "」的可播歌曲");
        }

        JSONArray candidates = new JSONArray();
        for (int i = 0; i < ordered.size(); i++) candidates.put(ordered.get(i));
        JSONArray resolved = resolvePlayableSubset(candidates, count);
        if (resolved.length() == 0) {
            return J.err("", "E_NO_URL", "「" + artist + "」的搜索结果均暂无可用音频链接");
        }
        if (!PCtl.playQueue(resolved, 0)) {
            return J.err("", PCtl.E_NO_API, "推流播放歌手歌单失败");
        }
        JSONObject d = J.obj();
        J.put(d, "artist", artist);
        J.put(d, "count", Integer.valueOf(resolved.length()));
        J.put(d, "track", resolved.optJSONObject(0));
        J.put(d, "spoken", "正在为你连播" + artist + "的歌");
        return J.ok("", d);
    }

    private static JSONObject playOnlineRandom(int count, boolean onlineOnly) {
        if (!PCtl.available()) {
            return J.err("", PCtl.E_NO_PLAYER, PCtl.unavailableReason());
        }
        String[] boards = {"hot", "new", "soar"};
        int bIdx = (int) (Math.abs(System.nanoTime()) % boards.length);
        String board = boards[bIdx];

        List<JSONObject> pool = new ArrayList<JSONObject>();
        if (isLxAggMode()) {
            String[] seeds = {"热歌", "流行", "经典", "华语", "民谣", "粤语", "治愈", "摇滚"};
            int s1 = (int) (Math.abs(System.nanoTime()) % seeds.length);
            int s2 = (s1 + 3) % seeds.length;
            appendJsonArr(pool, searchLxMusic(seeds[s1], "all", 20));
            appendJsonArr(pool, searchLxMusic(seeds[s2], "all", 20));
        } else {
            appendJsonArr(pool, fetchHot("netease", board, 30));
            appendJsonArr(pool, fetchHot("qq", boards[(bIdx + 1) % boards.length], 30));
            if (isGoMusicAggMode()) {
                appendJsonArr(pool, fetchHot("kuwo", board, 25));
            }
        }
        if (!onlineOnly && ConfigAgent.getBool("music.local.enabled")
                && ConfigAgent.getStr("music.local.url").length() > 0) {
            appendJsonArr(pool, fetchNavidromeRandom(Math.min(15, count)));
        }
        if (pool.isEmpty()) {
            appendJsonArr(pool, searchDemandPool("流行热歌", "all", 15, null));
        }
        if (pool.isEmpty()) {
            return J.err("", "E_NOT_FOUND", "当前没有拉取到在线随机曲目");
        }

        Collections.shuffle(pool);
        List<JSONObject> fresh = new ArrayList<JSONObject>();
        List<JSONObject> fallbackOld = new ArrayList<JSONObject>();
        Set<String> seen = new HashSet<String>();
        for (int i = 0; i < pool.size(); i++) {
            JSONObject it = pool.get(i);
            String k = trackRandomKey(it);
            if (!seen.add(k)) continue;
            if (RECENT_RANDOM_KEYS.contains(k)) {
                fallbackOld.add(it);
            } else {
                fresh.add(it);
            }
        }
        fresh.addAll(fallbackOld);

        JSONArray candidates = new JSONArray();
        for (int i = 0; i < fresh.size(); i++) candidates.put(fresh.get(i));
        JSONArray resolved = resolvePlayableSubset(candidates, count);
        if (resolved.length() == 0) {
            return J.err("", "E_NO_URL", "随机曲池暂未解析到可播音频链接");
        }
        for (int i = 0; i < resolved.length(); i++) {
            rememberRandomKey(trackRandomKey(resolved.optJSONObject(i)));
        }
        if (!PCtl.playQueue(resolved, 0)) {
            return J.err("", PCtl.E_NO_API, "推流在线随机歌单失败");
        }
        JSONObject d = J.obj();
        J.put(d, "count", Integer.valueOf(resolved.length()));
        J.put(d, "board", board);
        J.put(d, "track", resolved.optJSONObject(0));
        J.put(d, "spoken", "好的，随机为你播放" + resolved.length() + "首在线音乐");
        return J.ok("", d);
    }

    private static JSONArray resolvePlayableSubset(JSONArray candidates, int targetCount) {
        JSONArray out = new JSONArray();
        if (candidates == null || targetCount <= 0) return out;
        int maxTry = Math.min(candidates.length(), Math.max(targetCount * 2, 16));
        List<JSONObject> slice = new ArrayList<JSONObject>();
        for (int i = 0; i < maxTry; i++) {
            JSONObject it = candidates.optJSONObject(i);
            if (it != null) slice.add(cloneObj(it));
        }
        if (slice.isEmpty()) return out;
        List<Future<JSONObject>> futs = new ArrayList<Future<JSONObject>>();
        for (int i = 0; i < slice.size(); i++) {
            final JSONObject row = slice.get(i);
            futs.add(submitSharedIo(new Callable<JSONObject>() {
                @Override
                public JSONObject call() {
                    String u = resolveTrackUrl(row);
                    if (u.length() == 0) return null;
                    J.put(row, "url", u);
                    return row;
                }
            }));
        }
        long deadline = System.currentTimeMillis() + 9000L;
        for (int i = 0; i < futs.size(); i++) {
            if (out.length() >= targetCount) {
                futs.get(i).cancel(true);
                continue;
            }
            try {
                long rem = Math.max(100L, deadline - System.currentTimeMillis());
                JSONObject resolved = futs.get(i).get(rem, TimeUnit.MILLISECONDS);
                if (resolved != null) out.put(resolved);
            } catch (Throwable ignore) {
                futs.get(i).cancel(true);
            }
        }
        return out;
    }

    private static JSONArray fetchNavidromeRandom(int size) {
        JSONArray out = new JSONArray();
        try {
            String u = subsonicUrl("getRandomSongs.view", "&size=" + Math.max(1, size));
            if (u.length() == 0) return out;
            TlsHttp.Resp r = TlsHttp.get(u, null, "", true);
            JSONObject root = new JSONObject(r.text());
            JSONObject sub = root.optJSONObject("subsonic-response");
            JSONObject rs = sub == null ? null : sub.optJSONObject("randomSongs");
            JSONArray songs = rs == null ? null : rs.optJSONArray("song");
            if (songs != null) {
                for (int i = 0; i < songs.length(); i++) {
                    JSONObject s = songs.optJSONObject(i);
                    if (s != null) out.put(normalizeSubsonicTrack(s));
                }
            }
        } catch (Throwable ignore) { }
        return out;
    }

    private static void appendJsonArr(List<JSONObject> dst, JSONArray arr) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) dst.add(o);
        }
    }

    private static String trackRandomKey(JSONObject it) {
        if (it == null) return "";
        String t = it.optString("title", "").trim().toLowerCase(Locale.ROOT);
        String a = it.optString("artist", "").trim().toLowerCase(Locale.ROOT);
        return t + "|" + a;
    }

    private static void rememberRandomKey(String key) {
        if (key == null || key.length() == 0) return;
        synchronized (RECENT_RANDOM_KEYS) {
            RECENT_RANDOM_KEYS.remove(key);
            RECENT_RANDOM_KEYS.add(key);
            while (RECENT_RANDOM_KEYS.size() > 80) {
                RECENT_RANDOM_KEYS.remove(0);
            }
        }
    }
}
