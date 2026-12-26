package com.r1.devcfg;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 最近语音对话记录环形缓冲区（内存保留最近 30 轮），
 * 记录每轮 ASR/TTS 引擎、流式标识、延迟（首包/合成耗时）及路由信息，
 * 供 WebUI「屏幕」页直观对比不同引擎效果。
 */
final class DialogLog {

    private static final int MAX_ENTRIES = 30;
    private static final AtomicLong SEQ = new AtomicLong(0L);
    private static final Object LOCK = new Object();
    private static final List<Turn> ENTRIES = new ArrayList<Turn>();
    private static volatile Turn currentTurn = null;

    private DialogLog() { }

    static final class Turn {
        final long id;
        final long tsWallMs;
        final long startedMonoMs;
        final String asrText;
        final String asrEngine;
        final boolean asrStream;
        final long asrMs;

        String route = "";
        String llmModel = "";
        long llmMs = 0L;
        final StringBuilder replyBuf = new StringBuilder();
        String ttsEngine = "";
        boolean ttsStream = false;
        long ttsMs = 0L;
        int ttsBytes = 0;
        long totalMs = 0L;
        JSONObject track = null;

        Turn(long id, long tsWallMs, long startedMonoMs,
             String asrText, String asrEngine, boolean asrStream, long asrMs) {
            this.id = id;
            this.tsWallMs = tsWallMs;
            this.startedMonoMs = startedMonoMs;
            this.asrText = asrText == null ? "" : asrText.trim();
            this.asrEngine = asrEngine == null ? "" : asrEngine.trim();
            this.asrStream = asrStream;
            this.asrMs = Math.max(0L, asrMs);
        }

        JSONObject toJson() {
            JSONObject o = J.obj();
            J.put(o, "id", Long.valueOf(id));
            J.put(o, "ts", Long.valueOf(tsWallMs));
            J.put(o, "asrText", asrText);
            J.put(o, "asrEngine", asrEngine);
            J.put(o, "asrStream", Boolean.valueOf(asrStream));
            J.put(o, "asrMs", Long.valueOf(asrMs));
            J.put(o, "route", route);
            J.put(o, "llmModel", llmModel);
            J.put(o, "llmMs", Long.valueOf(llmMs));
            J.put(o, "replyText", replyBuf.toString().trim());
            J.put(o, "ttsEngine", ttsEngine);
            J.put(o, "ttsStream", Boolean.valueOf(ttsStream));
            J.put(o, "ttsMs", Long.valueOf(ttsMs));
            J.put(o, "ttsBytes", Integer.valueOf(ttsBytes));
            J.put(o, "totalMs", Long.valueOf(totalMs));
            if (track != null) {
                J.put(o, "track", track);
            }
            return o;
        }
    }

    static long beginTurn(String asrText, String asrEngine, boolean asrStream, long asrMs) {
        String txt = asrText == null ? "" : asrText.trim();
        if (txt.isEmpty()) return 0L;
        long nowWall = System.currentTimeMillis();
        long nowMono = monoMs();
        Turn t = new Turn(SEQ.incrementAndGet(), nowWall, nowMono, txt, asrEngine, asrStream, asrMs);
        synchronized (LOCK) {
            currentTurn = t;
            ENTRIES.add(t);
            while (ENTRIES.size() > MAX_ENTRIES) {
                ENTRIES.remove(0);
            }
        }
        return t.id;
    }

    static void setRoute(String route, String llmModel, long llmMs) {
        Turn t = currentTurn;
        if (t == null) return;
        synchronized (LOCK) {
            if (route != null && !route.trim().isEmpty()) {
                t.route = route.trim();
            }
            if (llmModel != null && !llmModel.trim().isEmpty()) {
                t.llmModel = llmModel.trim();
            }
            if (llmMs > 0L && t.llmMs <= 0L) {
                t.llmMs = llmMs;
            }
        }
    }

    static void appendReplyText(String text) {
        Turn t = currentTurn;
        if (t == null || text == null) return;
        String clean = text.trim();
        if (clean.isEmpty()) return;
        synchronized (LOCK) {
            String existing = t.replyBuf.toString();
            if (existing.equals(clean) || existing.contains(clean)) return;
            if (t.replyBuf.length() < 600) {
                t.replyBuf.append(clean);
            }
        }
    }

    static void recordTts(String engine, boolean stream, long latencyMs, int bytes, String text) {
        Turn t = currentTurn;
        if (t == null) return;
        long nowMono = monoMs();
        synchronized (LOCK) {
            if (engine != null && !engine.trim().isEmpty() && t.ttsEngine.isEmpty()) {
                t.ttsEngine = engine.trim();
            }
            if (stream && !t.ttsStream) {
                t.ttsStream = true;
            }
            if (latencyMs > 0L && t.ttsMs <= 0L) {
                t.ttsMs = latencyMs;
            }
            if (bytes > 0) {
                t.ttsBytes += bytes;
            }
            if (text != null) {
                String clean = text.trim();
                if (!clean.isEmpty()) {
                    String existing = t.replyBuf.toString();
                    if (!existing.equals(clean) && !existing.contains(clean) && t.replyBuf.length() < 600) {
                        t.replyBuf.append(clean);
                    }
                }
            }
            if (t.totalMs <= 0L && nowMono >= t.startedMonoMs) {
                t.totalMs = t.asrMs + (nowMono - t.startedMonoMs);
            }
        }
    }

    static void setTrack(JSONObject src, String fallbackQuery, String opName) {
        Turn t = currentTurn;
        if (t == null) return;
        JSONObject info = J.obj();
        if (src != null) {
            putIfNotEmpty(info, "title", src.optString("title", src.optString("name", "")));
            putIfNotEmpty(info, "artist", src.optString("artist", ""));
            putIfNotEmpty(info, "album", src.optString("album", ""));
            putIfNotEmpty(info, "url", src.optString("url", ""));
            putIfNotEmpty(info, "pic", src.optString("pic", src.optString("cover", "")));
            putIfNotEmpty(info, "source", src.optString("source", src.optString("type", "")));
            putIfNotEmpty(info, "sourceName", src.optString("sourceName", ""));
            putIfNotEmpty(info, "id", src.optString("id", ""));
        }
        if (info.optString("title", "").isEmpty() && fallbackQuery != null && !fallbackQuery.trim().isEmpty()) {
            J.put(info, "title", fallbackQuery.trim());
        }
        if (fallbackQuery != null && !fallbackQuery.trim().isEmpty()) {
            J.put(info, "query", fallbackQuery.trim());
        }
        if (opName != null && !opName.trim().isEmpty()) {
            J.put(info, "op", opName.trim());
        }
        if (info.optString("title", "").isEmpty() && info.optString("url", "").isEmpty()
                && info.optString("query", "").isEmpty()) {
            return;
        }
        synchronized (LOCK) {
            t.track = info;
        }
    }

    private static void putIfNotEmpty(JSONObject dst, String key, String val) {
        if (val == null) return;
        String s = val.trim();
        if (!s.isEmpty()) J.put(dst, key, s);
    }

    static void setReplyIfEmpty(String text) {
        Turn t = currentTurn;
        if (t == null || text == null) return;
        String clean = text.trim();
        if (clean.isEmpty()) return;
        synchronized (LOCK) {
            if (t.replyBuf.length() == 0) {
                t.replyBuf.append(clean);
            }
        }
    }

    static void clearCurrent() {
        currentTurn = null;
    }

    static JSONObject listJson(int limit) {
        int max = limit <= 0 ? 20 : Math.min(MAX_ENTRIES, limit);
        JSONArray arr = new JSONArray();
        int total;
        synchronized (LOCK) {
            total = ENTRIES.size();
            for (int i = total - 1; i >= 0 && arr.length() < max; i--) {
                arr.put(ENTRIES.get(i).toJson());
            }
        }
        JSONObject res = J.obj();
        J.put(res, "items", arr);
        J.put(res, "total", Integer.valueOf(total));
        return res;
    }

    static void clearAll() {
        synchronized (LOCK) {
            ENTRIES.clear();
            currentTurn = null;
        }
    }

    private static long monoMs() {
        try {
            return System.nanoTime() / 1000000L;
        } catch (Throwable ignore) {
            return System.currentTimeMillis();
        }
    }
}
