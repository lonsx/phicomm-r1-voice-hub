package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.auth.QingtingDirect;
import com.r1.hub.net.TlsHttp;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 新闻热点与网络广播电台播放（news.play / news.next / news.prev / radio.play / fm.*）。
 */
public final class NewsAgent {

    private static final Pattern P_ITEM = Pattern.compile("<item[^>]*>(.*?)</item>", Pattern.DOTALL);
    private static final Pattern P_TITLE = Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.DOTALL);

    private static final String QT_CATS_URL = "https://rapi.qingting.fm/categories?type=channel";
    private static final String QT_RECS_URL = "https://rapi.qingting.fm/recommendations/0/channel_list?more=true&replay=false";
    private static final long FM_CACHE_TTL_MS = 15 * 60 * 1000L;
    private static final Object FM_CACHE_LOCK = new Object();
    private static JSONArray cachedCategories = null;
    private static long cachedCategoriesAt = 0L;

    private static final Object NEWS_LOCK = new Object();
    private static final List<String> NEWS_HEADLINES = new ArrayList<String>();
    private static int newsIndex = 0;
    private static String newsTopic = "热点";

    private NewsAgent() { }

    public static void install(OpRouter r) {
        r.register("news.play", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String topic = args.optString("topic", args.optString("q", "热点")).trim();
                if (topic.isEmpty()) topic = "热点";
                List<String> list = fetchNews(topic);
                if (list.isEmpty()) {
                    return J.err("", "E_UPSTREAM", "暂时获取不到新闻，请检查音箱网络连接");
                }
                synchronized (NEWS_LOCK) {
                    NEWS_HEADLINES.clear();
                    NEWS_HEADLINES.addAll(list);
                    newsIndex = 0;
                    newsTopic = topic;
                }
                String spoken = buildBatchSpoken(topic, list, 0);
                JSONObject d = J.obj();
                J.put(d, "topic", topic);
                J.put(d, "index", Integer.valueOf(0));
                J.put(d, "count", Integer.valueOf(list.size()));
                J.put(d, "spoken", spoken);
                return J.ok("", d);
            }
        });

        r.register("news.next", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return stepNews(1);
            }
        });

        r.register("news.prev", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return stepNews(-1);
            }
        });

        r.register("radio.play", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return handleRadioOrFmPlay(args);
            }
        });

        r.register("fm.play", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return handleRadioOrFmPlay(args);
            }
        });

        r.register("fm.ping", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                long t0 = System.currentTimeMillis();
                JSONArray cats = fetchQingtingCategories(true);
                long ms = System.currentTimeMillis() - t0;
                if (cats == null || cats.length() == 0) {
                    J.put(d, "reachable", Boolean.FALSE);
                    J.put(d, "ms", Long.valueOf(ms));
                    return J.err("", "E_UPSTREAM", "无法连接蜻蜓 FM 接口，请检查音箱外网连通性", d);
                }
                J.put(d, "reachable", Boolean.TRUE);
                J.put(d, "ms", Long.valueOf(ms));
                J.put(d, "categoryCount", Integer.valueOf(cats.length()));
                String fmCk = ConfigAgent.getStr("fm.cookie").trim();
                J.put(d, "logged", Boolean.valueOf(fmCk.length() > 0));
                J.put(d, "nick", ConfigAgent.getStr("auth.qingting.nick"));
                return J.ok("", d);
            }
        });

        r.register("fm.categories", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONArray list = new JSONArray();
                list.put(makeCat(0, "推荐热门"));
                if (ConfigAgent.getStr("fm.cookie").trim().length() > 0) {
                    list.put(makeCat(-98, "我的蜻蜓收藏"));
                }
                list.put(makeCat(-99, "央广与自定义"));
                if (isFmEnabled()) {
                    JSONArray qtCats = fetchQingtingCategories(false);
                    if (qtCats != null) {
                        for (int i = 0; i < qtCats.length(); i++) {
                            list.put(qtCats.opt(i));
                        }
                    }
                }
                JSONObject d = J.obj();
                J.put(d, "categories", list);
                J.put(d, "enabled", Boolean.valueOf(isFmEnabled()));
                J.put(d, "source", ConfigAgent.str("fm.source", "qingting"));
                return J.ok("", d);
            }
        });

        r.register("fm.channels", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int catId = args.optInt("catId", 0);
                int page = Math.max(1, args.optInt("page", 1));
                int size = Math.max(1, Math.min(50, args.optInt("size", 24)));
                JSONArray items = new JSONArray();
                if (catId == -98) {
                    items = QingtingDirect.fetchFavChannels(ConfigAgent.getStr("fm.cookie"));
                } else if (catId == -99 || !isFmEnabled()) {
                    appendPresetAndCustomStations(items, "");
                } else if (catId == 0) {
                    items = fetchQingtingRecommendations(size);
                    if (items.length() == 0) {
                        appendPresetAndCustomStations(items, "");
                    }
                } else {
                    items = fetchQingtingCategoryChannels(catId, page, size);
                }
                JSONObject d = J.obj();
                J.put(d, "catId", Integer.valueOf(catId));
                J.put(d, "items", items);
                J.put(d, "count", Integer.valueOf(items.length()));
                return J.ok("", d);
            }
        });

        r.register("fm.search", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String q = args.optString("q", "").trim();
                int limit = Math.max(1, Math.min(40, args.optInt("limit", 20)));
                JSONObject d = J.obj();
                J.put(d, "q", q);
                if (q.length() == 0) {
                    return J.err("", "E_BAD_ARG", "请输入电台名称或城市关键词", d);
                }
                JSONArray items = searchFmStations(q, limit);
                J.put(d, "items", items);
                J.put(d, "count", Integer.valueOf(items.length()));
                return J.ok("", d);
            }
        });
    }

    private static JSONObject stepNews(int delta) {
        synchronized (NEWS_LOCK) {
            if (NEWS_HEADLINES.isEmpty()) {
                List<String> loaded = fetchNews("热点");
                if (loaded.isEmpty()) {
                    return J.err("", "E_EMPTY", "暂无可播报的新闻条目");
                }
                NEWS_HEADLINES.addAll(loaded);
                newsIndex = 0;
                newsTopic = "热点";
            } else {
                newsIndex += delta;
                if (newsIndex < 0) newsIndex = NEWS_HEADLINES.size() - 1;
                if (newsIndex >= NEWS_HEADLINES.size()) newsIndex = 0;
            }
            String title = NEWS_HEADLINES.get(newsIndex);
            JSONObject d = J.obj();
            J.put(d, "topic", newsTopic);
            J.put(d, "index", Integer.valueOf(newsIndex));
            J.put(d, "count", Integer.valueOf(NEWS_HEADLINES.size()));
            J.put(d, "title", title);
            J.put(d, "spoken", "第" + (newsIndex + 1) + "条新闻：" + title);
            return J.ok("", d);
        }
    }

    private static String buildBatchSpoken(String topic, List<String> list, int start) {
        StringBuilder sb = new StringBuilder();
        sb.append("为你播报").append(topic).append("新闻。");
        int end = Math.min(list.size(), start + 3);
        for (int i = start; i < end; i++) {
            sb.append("第").append(i + 1).append("条：").append(list.get(i)).append("。");
        }
        return sb.toString();
    }

    public static List<String> parseRssTitles(String xml, int maxItems) {
        List<String> out = new ArrayList<String>();
        if (xml == null || xml.isEmpty()) return out;
        Matcher mi = P_ITEM.matcher(xml);
        while (mi.find() && out.size() < maxItems) {
            String block = mi.group(1);
            Matcher mt = P_TITLE.matcher(block);
            if (!mt.find()) continue;
            String raw = mt.group(1)
                    .replace("<![CDATA[", "")
                    .replace("]]>", "")
                    .replaceAll("<[^>]+>", "")
                    .replace("&amp;", "&")
                    .replace("&quot;", "\"")
                    .replace("&#39;", "'")
                    .replaceAll("\\s+", " ")
                    .trim();
            if (raw.length() >= 4 && !out.contains(raw)) {
                out.add(raw);
            }
        }
        return out;
    }

    private static List<String> fetchNews(String topic) {
        String[] urls = rssUrlsForTopic(topic);
        Map<String, String> hdrs = new LinkedHashMap<String, String>();
        hdrs.put("Accept", "application/xml, text/xml, */*");
        for (int i = 0; i < urls.length; i++) {
            try {
                TlsHttp.Resp r = TlsHttp.get(urls[i], hdrs, "", true);
                if (r.code >= 200 && r.code < 300) {
                    List<String> titles = parseRssTitles(r.text(), 15);
                    if (!titles.isEmpty()) return titles;
                }
            } catch (Throwable t) {
                L.w("拉取新闻 RSS 失败 " + urls[i] + ": " + t.getMessage());
            }
        }
        return new ArrayList<String>();
    }

    private static String[] rssUrlsForTopic(String topic) {
        String t = topic == null ? "" : topic;
        if (t.contains("科技") || t.contains("数码") || t.contains("互联网") || t.contains("AI")) {
            return new String[]{
                    "http://www.people.com.cn/rss/it.xml",
                    "https://www.chinanews.com.cn/rss/scroll-news.xml"
            };
        }
        if (t.contains("财经") || t.contains("经济") || t.contains("股市")) {
            return new String[]{
                    "https://www.chinanews.com.cn/rss/finance.xml",
                    "http://www.people.com.cn/rss/finance.xml"
            };
        }
        if (t.contains("体育")) {
            return new String[]{
                    "http://www.people.com.cn/rss/sports.xml",
                    "https://www.chinanews.com.cn/rss/scroll-news.xml"
            };
        }
        if (t.contains("国际") || t.contains("世界")) {
            return new String[]{
                    "http://www.people.com.cn/rss/world.xml",
                    "https://www.chinanews.com.cn/rss/scroll-news.xml"
            };
        }
        if (t.contains("娱乐") || t.contains("文娱")) {
            return new String[]{
                    "http://www.people.com.cn/rss/ent.xml",
                    "https://www.chinanews.com.cn/rss/scroll-news.xml"
            };
        }
        return new String[]{
                "https://www.chinanews.com.cn/rss/scroll-news.xml",
                "http://www.people.com.cn/rss/politics.xml"
        };
    }

    private static String[] matchRadioStation(String q) {
        String s = q == null ? "" : q;
        if (s.contains("经济之声")) {
            return new String[]{"央广经济之声", "http://ngcdn001.cnr.cn/live/jjzs/index.m3u8", "", "中央广播电视总台"};
        }
        if (s.contains("音乐之声")) {
            return new String[]{"央广音乐之声", "http://ngcdn001.cnr.cn/live/yyzs/index.m3u8", "", "中央广播电视总台"};
        }
        if (s.contains("文艺之声")) {
            return new String[]{"央广文艺之声", "http://ngcdn001.cnr.cn/live/wyzs/index.m3u8", "", "中央广播电视总台"};
        }
        if (s.contains("中国之声")) {
            return new String[]{"央广中国之声", "http://ngcdn001.cnr.cn/live/zgzs/index.m3u8", "http://lhttp.qtfm.cn/live/15318317/64k.mp3", "中央广播电视总台"};
        }
        return null;
    }

    private static boolean isFmEnabled() {
        Object v = ConfigAgent.get("fm.enabled");
        if (v == null) return true;
        if (v instanceof Boolean) return ((Boolean) v).booleanValue();
        String s = String.valueOf(v).trim();
        return !"false".equalsIgnoreCase(s) && !"0".equals(s);
    }

    private static JSONObject handleRadioOrFmPlay(JSONObject args) {
        if (!PCtl.available()) {
            return J.err("", PCtl.E_NO_PLAYER, PCtl.unavailableReason());
        }
        String directUrl = args.optString("url", "").trim();
        String directTitle = args.optString("title", args.optString("name", args.optString("station", ""))).trim();
        String directId = args.optString("id", "").trim();
        String fallbackUrl = args.optString("fallbackUrl", "").trim();
        String broadcaster = args.optString("broadcaster", args.optString("category", "蜻蜓FM")).trim();
        if (broadcaster.length() == 0) broadcaster = "蜻蜓FM";

        if (directUrl.length() > 0) {
            String name = directTitle.length() > 0 ? directTitle : "在线电台";
            boolean ok = PCtl.playUrl(name, directUrl, broadcaster, "网络电台 · FM");
            String playedUrl = directUrl;
            if (!ok && fallbackUrl.length() > 0) {
                playedUrl = fallbackUrl;
                ok = PCtl.playUrl(name, fallbackUrl, broadcaster, "网络电台 · FM");
            }
            if (!ok) return J.err("", PCtl.E_NO_API, "电台拉流失败：" + name);
            JSONObject d = J.obj();
            J.put(d, "station", name);
            J.put(d, "url", playedUrl);
            J.put(d, "spoken", "正在播放" + name);
            return J.ok("", d);
        }

        if (directId.length() > 0) {
            String u1 = qtLiveUrl(directId, false);
            String u2 = qtLiveUrl(directId, true);
            String name = directTitle.length() > 0 ? directTitle : ("蜻蜓FM电台 " + directId);
            boolean ok = PCtl.playUrl(name, u1, broadcaster, "网络电台 · 蜻蜓FM");
            String played = u1;
            if (!ok) {
                played = u2;
                ok = PCtl.playUrl(name, u2, broadcaster, "网络电台 · 蜻蜓FM");
            }
            if (!ok) return J.err("", PCtl.E_NO_API, "电台拉流失败：" + name);
            JSONObject d = J.obj();
            J.put(d, "station", name);
            J.put(d, "url", played);
            J.put(d, "spoken", "正在播放" + name);
            return J.ok("", d);
        }

        String rawQ = args.optString("q", args.optString("station", "")).trim();
        String q = cleanFmQuery(rawQ);

        // 1. 先匹配用户在「有声书与电台 FM」中自定义添加的电台
        JSONObject customMatch = pickBestCustomStation(q);
        if (customMatch != null) {
            String name = customMatch.optString("title", "自定义电台");
            String url = customMatch.optString("url", "");
            boolean ok = PCtl.playUrl(name, url, "自定义电台", "网络电台 · FM");
            if (!ok) return J.err("", PCtl.E_NO_API, "电台拉流失败：" + name);
            JSONObject d = J.obj();
            J.put(d, "station", name);
            J.put(d, "url", url);
            J.put(d, "spoken", "正在播放" + name);
            return J.ok("", d);
        }

        // 2. 央广四套精准匹配（不再把所有未识别台名强制回退成中国之声）
        String[] cnr = matchRadioStation(q);
        if (cnr != null) {
            boolean ok = PCtl.playUrl(cnr[0], cnr[1], cnr[3], "网络广播");
            String played = cnr[1];
            if (!ok && cnr[2].length() > 0) {
                played = cnr[2];
                ok = PCtl.playUrl(cnr[0], cnr[2], cnr[3], "网络广播");
            }
            if (!ok) return J.err("", PCtl.E_NO_API, "电台拉流失败：" + cnr[0]);
            JSONObject d = J.obj();
            J.put(d, "station", cnr[0]);
            J.put(d, "url", played);
            J.put(d, "spoken", "正在播放" + cnr[0]);
            return J.ok("", d);
        }

        // 3. 启用蜻蜓 FM 时，按关键词检索并匹配最贴近的电台直播流
        if (isFmEnabled() && q.length() > 0 && !isGenericRadioWord(q)) {
            JSONArray hits = searchQingtingLive(q, 10);
            JSONObject picked = pickBestChannel(q, hits);
            if (picked != null) {
                String name = picked.optString("title", q);
                String u1 = picked.optString("url", "");
                String u2 = picked.optString("fallbackUrl", "");
                boolean ok = PCtl.playUrl(name, u1, "蜻蜓FM", "网络电台 · 蜻蜓FM");
                String played = u1;
                if (!ok && u2.length() > 0) {
                    played = u2;
                    ok = PCtl.playUrl(name, u2, "蜻蜓FM", "网络电台 · 蜻蜓FM");
                }
                if (!ok) return J.err("", PCtl.E_NO_API, "电台拉流失败：" + name);
                JSONObject d = J.obj();
                J.put(d, "station", name);
                J.put(d, "url", played);
                J.put(d, "source", "qingting");
                J.put(d, "spoken", "正在播放" + name);
                return J.ok("", d);
            }
            return J.err("", "E_NOT_FOUND", "没有找到「" + rawQ + "」相关的电台节目");
        }

        // 4. 泛指「打开电台/收音机」时默认播放热门推荐或中国之声
        if (isFmEnabled()) {
            JSONArray recs = fetchQingtingRecommendations(5);
            if (recs.length() > 0 && isGenericRadioWord(q)) {
                JSONObject first = recs.optJSONObject(0);
                if (first != null && first.optString("url", "").length() > 0) {
                    String name = first.optString("title", "热门电台");
                    String url = first.optString("url", "");
                    if (PCtl.playUrl(name, url, "蜻蜓FM", "网络电台 · 蜻蜓FM")) {
                        JSONObject d = J.obj();
                        J.put(d, "station", name);
                        J.put(d, "url", url);
                        J.put(d, "source", "qingting");
                        J.put(d, "spoken", "正在为你播放" + name);
                        return J.ok("", d);
                    }
                }
            }
        }

        String[] fallback = new String[]{"央广中国之声", "http://ngcdn001.cnr.cn/live/zgzs/index.m3u8", "http://lhttp.qtfm.cn/live/15318317/64k.mp3"};
        boolean ok = PCtl.playUrl(fallback[0], fallback[1], "中央广播电视总台", "网络广播");
        String played = fallback[1];
        if (!ok) {
            played = fallback[2];
            ok = PCtl.playUrl(fallback[0], fallback[2], "中央广播电视总台", "网络广播");
        }
        if (!ok) return J.err("", PCtl.E_NO_API, "电台拉流失败：" + fallback[0]);
        JSONObject d = J.obj();
        J.put(d, "station", fallback[0]);
        J.put(d, "url", played);
        J.put(d, "spoken", "正在播放" + fallback[0]);
        return J.ok("", d);
    }

    private static String qtLiveUrl(String id, boolean backupHost) {
        return (backupHost ? "http://lhttp.qtfm.cn/live/" : "http://lhttp.qingting.fm/live/") + id + "/64k.mp3";
    }

    private static boolean isGenericRadioWord(String q) {
        String s = q == null ? "" : q.trim().toLowerCase();
        return s.isEmpty() || "电台".equals(s) || "广播".equals(s) || "收音机".equals(s)
                || "网络电台".equals(s) || "fm".equals(s) || "蜻蜓fm".equals(s) || "蜻蜓".equals(s);
    }

    private static String cleanFmQuery(String raw) {
        if (raw == null) return "";
        return raw.trim()
                .replaceAll("^(?:请|帮我|给我)?(?:打开|收听|播放|播|放|听)(?:一下)?", "")
                .replaceAll("^(?:蜻蜓(?:FM|fm|电台)?的?)", "")
                .replaceAll("(?:节目|吧)$", "")
                .trim();
    }

    private static JSONObject makeCat(int id, String title) {
        JSONObject o = J.obj();
        J.put(o, "id", Integer.valueOf(id));
        J.put(o, "title", title);
        return o;
    }

    private static JSONArray fetchQingtingCategories(boolean forceRefresh) {
        long now = System.currentTimeMillis();
        synchronized (FM_CACHE_LOCK) {
            if (!forceRefresh && cachedCategories != null && now - cachedCategoriesAt < FM_CACHE_TTL_MS) {
                return cachedCategories;
            }
        }
        JSONObject root = fmGet(QT_CATS_URL, 7000);
        JSONArray data = root == null ? null : root.optJSONArray("Data");
        if (data == null || data.length() == 0) return null;
        JSONArray out = new JSONArray();
        for (int i = 0; i < data.length(); i++) {
            JSONObject c = data.optJSONObject(i);
            if (c == null) continue;
            int id = c.optInt("id", 0);
            String title = c.optString("title", "").trim();
            if (id > 0 && title.length() > 0) out.put(makeCat(id, title));
        }
        if (out.length() > 0) {
            synchronized (FM_CACHE_LOCK) {
                cachedCategories = out;
                cachedCategoriesAt = System.currentTimeMillis();
            }
        }
        return out;
    }

    private static JSONArray fetchQingtingRecommendations(int limit) {
        JSONObject root = fmGet(QT_RECS_URL, 8000);
        JSONArray data = root == null ? null : root.optJSONArray("Data");
        return normalizeQingtingChannels(data, limit);
    }

    private static JSONArray fetchQingtingCategoryChannels(int catId, int page, int size) {
        String u = "https://rapi.qingting.fm/categories/" + catId + "/channels?with_total=true&page=" + page + "&pagesize=" + size;
        JSONObject root = fmGet(u, 8000);
        JSONObject data = root == null ? null : root.optJSONObject("Data");
        JSONArray items = data == null ? null : data.optJSONArray("items");
        return normalizeQingtingChannels(items, size);
    }

    private static JSONArray searchQingtingLive(String q, int limit) {
        String u = "https://search.qingting.fm/v3/search?categoryId=0&k=" + TlsHttp.urlEnc(q)
                + "&page=1&pagesize=" + limit + "&include=channel_live";
        JSONObject root = fmGet(u, 8000);
        JSONObject d1 = root == null ? null : root.optJSONObject("data");
        JSONObject d2 = d1 == null ? null : d1.optJSONObject("data");
        JSONArray docs = d2 == null ? null : d2.optJSONArray("docs");
        return normalizeQingtingChannels(docs, limit);
    }

    private static JSONArray normalizeQingtingChannels(JSONArray arr, int limit) {
        JSONArray out = new JSONArray();
        if (arr == null) return out;
        for (int i = 0; i < arr.length() && out.length() < limit; i++) {
            JSONObject c = arr.optJSONObject(i);
            if (c == null) continue;
            String id = c.optString("content_id", c.optString("mediainfo_id", c.optString("id", ""))).trim();
            String title = c.optString("title", c.optString("channel_title", "")).trim();
            if (id.length() == 0 || title.length() == 0) continue;
            String type = c.optString("type", "").trim();
            if (type.length() > 0 && !"channel_live".equals(type) && !"channel".equals(type)) continue;

            JSONObject o = J.obj();
            J.put(o, "id", id);
            J.put(o, "title", title);
            J.put(o, "category", c.optString("category", "广播电台"));
            J.put(o, "description", c.optString("description", ""));
            J.put(o, "cover", c.optString("cover", ""));
            J.put(o, "audience", c.optString("audience_count", ""));
            JSONObject np = c.optJSONObject("nowplaying");
            if (np != null) {
                J.put(o, "nowplaying", np.optString("title", np.optString("name", "")));
            }
            J.put(o, "url", qtLiveUrl(id, false));
            J.put(o, "fallbackUrl", qtLiveUrl(id, true));
            J.put(o, "source", "qingting");
            J.put(o, "sourceName", "蜻蜓FM");
            out.put(o);
        }
        return out;
    }

    private static JSONArray searchFmStations(String q, int limit) {
        JSONArray out = new JSONArray();
        appendPresetAndCustomStations(out, q);
        if (isFmEnabled() && out.length() < limit) {
            JSONArray qt = searchQingtingLive(q, limit);
            for (int i = 0; i < qt.length() && out.length() < limit; i++) {
                JSONObject item = qt.optJSONObject(i);
                if (item != null && !containsUrlOrTitle(out, item)) {
                    out.put(item);
                }
            }
        }
        return out;
    }

    private static boolean containsUrlOrTitle(JSONArray arr, JSONObject target) {
        String u = target.optString("url", "");
        String t = target.optString("title", "");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (u.length() > 0 && u.equals(o.optString("url", ""))) return true;
            if (t.length() > 0 && t.equalsIgnoreCase(o.optString("title", ""))) return true;
        }
        return false;
    }

    private static List<JSONObject> parseCustomStations() {
        List<JSONObject> list = new ArrayList<JSONObject>();
        String raw = ConfigAgent.getStr("fm.stations").trim();
        if (raw.length() == 0) return list;
        try {
            JSONArray arr;
            if (raw.startsWith("{")) {
                arr = new JSONObject(raw).optJSONArray("radios");
            } else if (raw.startsWith("[")) {
                arr = new JSONArray(raw);
            } else {
                // 支持「台名|http://...」或「台名,http://...」逐行快捷格式
                arr = new JSONArray();
                String[] lines = raw.split("\\r?\\n");
                for (int i = 0; i < lines.length; i++) {
                    String ln = lines[i].trim();
                    if (ln.isEmpty()) continue;
                    int idx = ln.indexOf('|');
                    if (idx < 0) idx = ln.indexOf(',');
                    if (idx > 0 && idx < ln.length() - 1) {
                        JSONObject row = J.obj();
                        J.put(row, "name", ln.substring(0, idx).trim());
                        J.put(row, "url", ln.substring(idx + 1).trim());
                        arr.put(row);
                    }
                }
            }
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.optJSONObject(i);
                    if (it == null) continue;
                    String name = it.optString("name", it.optString("title", "")).trim();
                    String url = it.optString("url", it.optString("stream", "")).trim();
                    if (name.length() > 0 && (url.startsWith("http://") || url.startsWith("https://"))) {
                        JSONObject o = J.obj();
                        J.put(o, "id", "custom_" + i);
                        J.put(o, "title", name);
                        J.put(o, "category", "自定义电台");
                        J.put(o, "url", url);
                        J.put(o, "source", "custom");
                        J.put(o, "sourceName", "自定义");
                        list.add(o);
                    }
                }
            }
        } catch (Throwable t) {
            L.w("解析自定义电台 fm.stations 失败: " + t.getMessage());
        }
        return list;
    }

    private static void appendPresetAndCustomStations(JSONArray out, String filterQ) {
        String f = filterQ == null ? "" : filterQ.trim().toLowerCase();
        List<JSONObject> custom = parseCustomStations();
        for (int i = 0; i < custom.size(); i++) {
            JSONObject o = custom.get(i);
            if (f.isEmpty() || o.optString("title", "").toLowerCase().contains(f)) {
                out.put(o);
            }
        }
        String[][] presets = {
                {"cnr_zgzs", "央广中国之声", "http://ngcdn001.cnr.cn/live/zgzs/index.m3u8", "http://lhttp.qtfm.cn/live/15318317/64k.mp3"},
                {"cnr_jjzs", "央广经济之声", "http://ngcdn001.cnr.cn/live/jjzs/index.m3u8", ""},
                {"cnr_yyzs", "央广音乐之声", "http://ngcdn001.cnr.cn/live/yyzs/index.m3u8", ""},
                {"cnr_wyzs", "央广文艺之声", "http://ngcdn001.cnr.cn/live/wyzs/index.m3u8", ""}
        };
        for (int i = 0; i < presets.length; i++) {
            String title = presets[i][1];
            if (f.isEmpty() || title.toLowerCase().contains(f) || f.contains(title.replace("央广", "").toLowerCase())) {
                JSONObject o = J.obj();
                J.put(o, "id", presets[i][0]);
                J.put(o, "title", title);
                J.put(o, "category", "中央广播电视总台");
                J.put(o, "url", presets[i][2]);
                if (presets[i][3].length() > 0) J.put(o, "fallbackUrl", presets[i][3]);
                J.put(o, "source", "cnr");
                J.put(o, "sourceName", "央广总台");
                out.put(o);
            }
        }
    }

    private static JSONObject pickBestCustomStation(String q) {
        if (q == null || q.trim().isEmpty()) return null;
        List<JSONObject> list = parseCustomStations();
        if (list.isEmpty()) return null;
        JSONArray arr = new JSONArray();
        for (int i = 0; i < list.size(); i++) arr.put(list.get(i));
        return pickBestChannel(q, arr, false);
    }

    private static JSONObject pickBestChannel(String q, JSONArray list) {
        return pickBestChannel(q, list, true);
    }

    private static JSONObject pickBestChannel(String q, JSONArray list, boolean allowFallbackFirst) {
        if (list == null || list.length() == 0) return null;
        String nq = normalizeStationName(q);
        JSONObject best = null;
        int bestScore = -1;
        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null) continue;
            String title = item.optString("title", "").trim();
            String nt = normalizeStationName(title);
            int score = 0;
            if (title.equalsIgnoreCase(q)) score = 100;
            else if (nt.length() > 0 && nt.equals(nq)) score = 90;
            else if (nt.length() > 0 && nq.length() > 0 && nt.contains(nq)) score = 70;
            else if (nt.length() > 0 && nq.length() > 0 && nq.contains(nt)) score = 55;
            else if (best == null) score = 10;
            if (score > bestScore) {
                bestScore = score;
                best = item;
            }
        }
        return bestScore >= 50 ? best : (allowFallbackFirst ? list.optJSONObject(0) : null);
    }

    private static String normalizeStationName(String s) {
        if (s == null) return "";
        return s.trim().toLowerCase()
                .replaceAll("(?:网络电台|广播电台|电台|广播|频道|调频|fm)", "")
                .replaceAll("[\\s\\p{Punct}]+", "");
    }

    private static JSONObject fmGet(String fullUrl, int timeoutMs) {
        try {
            Map<String, String> hdrs = new LinkedHashMap<String, String>();
            hdrs.put("User-Agent", "Mozilla/5.0");
            hdrs.put("Accept", "application/json");
            TlsHttp.Resp r = TlsHttp.request("GET", fullUrl, null, null, hdrs, "", true, timeoutMs);
            if (r.code < 200 || r.code >= 300) {
                L.w("FM GET HTTP " + r.code + " url=" + fullUrl);
                return null;
            }
            String txt = r.text().trim();
            return txt.length() == 0 ? null : new JSONObject(txt);
        } catch (Throwable t) {
            L.w("FM GET 失败 url=" + fullUrl + ": " + t.getMessage());
            return null;
        }
    }
}
