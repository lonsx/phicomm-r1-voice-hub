package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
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
 * 新闻热点与网络广播电台播放（news.play / news.next / news.prev / radio.play）。
 */
public final class NewsAgent {

    private static final Pattern P_ITEM = Pattern.compile("<item[^>]*>(.*?)</item>", Pattern.DOTALL);
    private static final Pattern P_TITLE = Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.DOTALL);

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
                if (!PCtl.available()) {
                    return J.err("", PCtl.E_NO_PLAYER, PCtl.unavailableReason());
                }
                String q = args.optString("q", args.optString("station", "中国之声")).trim();
                String[] station = matchRadioStation(q);
                String name = station[0];
                String url = station[1];
                boolean ok = PCtl.playUrl(name, url, "中央广播电视总台", "网络广播");
                if (!ok && station.length > 2 && station[2] != null && !station[2].isEmpty()) {
                    url = station[2];
                    ok = PCtl.playUrl(name, url, "中央广播电视总台", "网络广播");
                }
                if (!ok) {
                    return J.err("", PCtl.E_NO_API, "电台拉流失败：" + name);
                }
                JSONObject d = J.obj();
                J.put(d, "station", name);
                J.put(d, "url", url);
                J.put(d, "spoken", "正在播放" + name);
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
            return new String[]{"央广经济之声", "http://ngcdn001.cnr.cn/live/jjzs/index.m3u8", ""};
        }
        if (s.contains("音乐之声")) {
            return new String[]{"央广音乐之声", "http://ngcdn001.cnr.cn/live/yyzs/index.m3u8", ""};
        }
        if (s.contains("文艺之声")) {
            return new String[]{"央广文艺之声", "http://ngcdn001.cnr.cn/live/wyzs/index.m3u8", ""};
        }
        return new String[]{
                "央广中国之声",
                "http://ngcdn001.cnr.cn/live/zgzs/index.m3u8",
                "http://lhttp.qtfm.cn/live/15318317/64k.mp3"
        };
    }
}
