package com.r1.devcfg;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 最近语音对话记录（内存 + 本地文件持久化）。
 *
 * 保留上限（三重约束，兼顾回看与闪存/内存保护）：
 *   - 条数上限：最近 100 轮
 *   - 时长上限：14 天内
 *   - 体积上限：256 KB（超出时按最旧淘汰）
 *
 * 落盘策略：
 *   - 防抖异步原子写（dialog_history.json.tmp → rename），避免流式吐字频繁刷写闪存。
 */
final class DialogLog {

    static final int MAX_ENTRIES = 100;
    static final long MAX_AGE_MS = 14L * 24L * 3600L * 1000L;
    static final int MAX_FILE_BYTES = 256 * 1024;
    private static final long SAVE_DELAY_MS = 1500L;
    private static final String FILE_NAME = "dialog_history.json";

    private static final AtomicLong SEQ = new AtomicLong(0L);
    private static final Object LOCK = new Object();
    private static final List<Turn> ENTRIES = new ArrayList<Turn>();
    private static volatile Turn currentTurn = null;

    private static volatile File storeFile = null;
    private static volatile boolean loaded = false;
    private static ScheduledThreadPoolExecutor saveExec = null;
    private static ScheduledFuture<?> pendingSave = null;

    private DialogLog() { }

    static void init(File filesDir) {
        if (filesDir == null) return;
        File f = new File(filesDir, FILE_NAME);
        synchronized (LOCK) {
            storeFile = f;
            if (loaded) return;
            loaded = true;
            loadLocked(f);
        }
    }

    private static void loadLocked(File f) {
        if (f == null || !f.isFile() || f.length() <= 0L) return;
        if (f.length() > MAX_FILE_BYTES * 2L) {
            L.w("[dialog] 历史文件异常过大，跳过加载: " + f.length() + " B");
            return;
        }
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) >= 0) {
                if (n > 0) bos.write(buf, 0, n);
            }
            String raw = new String(bos.toByteArray(), "UTF-8").trim();
            if (raw.isEmpty()) return;
            JSONArray arr = new JSONArray(raw);
            long now = System.currentTimeMillis();
            long maxId = SEQ.get();
            int loadedCnt = 0;
            // 文件按时间升序保存（最旧在前，最新在后）
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                Turn t = Turn.fromJson(o);
                if (t == null) continue;
                if (t.tsWallMs > 0L && now > t.tsWallMs && (now - t.tsWallMs) > MAX_AGE_MS) {
                    continue;
                }
                ENTRIES.add(t);
                if (t.id > maxId) maxId = t.id;
                loadedCnt++;
            }
            pruneLocked(now);
            if (maxId > SEQ.get()) SEQ.set(maxId);
            if (loadedCnt > 0) {
                L.i("[dialog] 已加载持久化对话记录: " + ENTRIES.size() + " 轮");
            }
        } catch (Throwable t) {
            L.w("[dialog] 读取历史对话失败（忽略）: " + t.getMessage());
        } finally {
            if (fis != null) try { fis.close(); } catch (Throwable ignore) { }
        }
    }

    private static void pruneLocked(long nowWallMs) {
        if (nowWallMs > 0L) {
            for (int i = ENTRIES.size() - 1; i >= 0; i--) {
                Turn t = ENTRIES.get(i);
                if (t.tsWallMs > 0L && nowWallMs > t.tsWallMs && (nowWallMs - t.tsWallMs) > MAX_AGE_MS) {
                    ENTRIES.remove(i);
                }
            }
        }
        while (ENTRIES.size() > MAX_ENTRIES) {
            ENTRIES.remove(0);
        }
    }

    private static void scheduleSaveLocked() {
        if (storeFile == null) return;
        if (saveExec == null) {
            ScheduledThreadPoolExecutor ex = new ScheduledThreadPoolExecutor(1, new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "dialog-persist");
                    t.setDaemon(true);
                    return t;
                }
            });
            ex.setKeepAliveTime(30L, TimeUnit.SECONDS);
            ex.allowCoreThreadTimeOut(true);
            try { ex.setRemoveOnCancelPolicy(true); } catch (Throwable ignore) { }
            saveExec = ex;
        }
        if (pendingSave != null) {
            try { pendingSave.cancel(false); } catch (Throwable ignore) { }
        }
        pendingSave = saveExec.schedule(new Runnable() {
            @Override
            public void run() {
                persistNow();
            }
        }, SAVE_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    private static void persistNow() {
        File f;
        JSONArray arr = new JSONArray();
        synchronized (LOCK) {
            f = storeFile;
            if (f == null) return;
            pruneLocked(System.currentTimeMillis());
            for (int i = 0; i < ENTRIES.size(); i++) {
                arr.put(ENTRIES.get(i).toJson());
            }
            pendingSave = null;
        }
        try {
            if (arr.length() == 0) {
                if (f.exists()) f.delete();
                return;
            }
            byte[] data = arr.toString().getBytes("UTF-8");
            while (data.length > MAX_FILE_BYTES && arr.length() > 1) {
                arr.remove(0);
                data = arr.toString().getBytes("UTF-8");
            }
            File parent = f.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            File tmp = new File(parent, FILE_NAME + ".tmp");
            FileOutputStream fos = new FileOutputStream(tmp, false);
            try {
                fos.write(data);
                fos.flush();
            } finally {
                fos.close();
            }
            if (!tmp.renameTo(f)) {
                if (f.exists()) f.delete();
                tmp.renameTo(f);
            }
        } catch (Throwable t) {
            L.w("[dialog] 持久化对话记录失败: " + t.getMessage());
        }
    }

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

        static Turn fromJson(JSONObject o) {
            if (o == null) return null;
            String asrText = o.optString("asrText", "").trim();
            if (asrText.isEmpty()) return null;
            long id = o.optLong("id", 0L);
            long ts = o.optLong("ts", 0L);
            Turn t = new Turn(
                    id > 0L ? id : SEQ.incrementAndGet(),
                    ts > 0L ? ts : System.currentTimeMillis(),
                    0L,
                    asrText,
                    o.optString("asrEngine", ""),
                    o.optBoolean("asrStream", false),
                    o.optLong("asrMs", 0L)
            );
            t.route = o.optString("route", "").trim();
            t.llmModel = o.optString("llmModel", "").trim();
            t.llmMs = Math.max(0L, o.optLong("llmMs", 0L));
            String reply = o.optString("replyText", "").trim();
            if (!reply.isEmpty()) {
                t.replyBuf.append(reply.length() > 600 ? reply.substring(0, 600) : reply);
            }
            t.ttsEngine = o.optString("ttsEngine", "").trim();
            t.ttsStream = o.optBoolean("ttsStream", false);
            t.ttsMs = Math.max(0L, o.optLong("ttsMs", 0L));
            t.ttsBytes = Math.max(0, o.optInt("ttsBytes", 0));
            t.totalMs = Math.max(0L, o.optLong("totalMs", 0L));
            JSONObject trk = o.optJSONObject("track");
            if (trk != null) {
                t.track = trk;
            }
            return t;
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
            pruneLocked(nowWall);
            scheduleSaveLocked();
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
            scheduleSaveLocked();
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
                scheduleSaveLocked();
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
            scheduleSaveLocked();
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
            scheduleSaveLocked();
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
                scheduleSaveLocked();
            }
        }
    }

    static void clearCurrent() {
        currentTurn = null;
    }

    static JSONObject listJson(int limit) {
        int max = limit <= 0 ? 50 : Math.min(MAX_ENTRIES, limit);
        JSONArray arr = new JSONArray();
        int total;
        synchronized (LOCK) {
            pruneLocked(System.currentTimeMillis());
            total = ENTRIES.size();
            for (int i = total - 1; i >= 0 && arr.length() < max; i--) {
                arr.put(ENTRIES.get(i).toJson());
            }
        }
        JSONObject res = J.obj();
        J.put(res, "items", arr);
        J.put(res, "total", Integer.valueOf(total));
        J.put(res, "maxEntries", Integer.valueOf(MAX_ENTRIES));
        J.put(res, "maxAgeDays", Integer.valueOf(14));
        return res;
    }

    static void clearAll() {
        File f;
        synchronized (LOCK) {
            ENTRIES.clear();
            currentTurn = null;
            if (pendingSave != null) {
                try { pendingSave.cancel(false); } catch (Throwable ignore) { }
                pendingSave = null;
            }
            f = storeFile;
        }
        if (f != null) {
            try {
                File tmp = new File(f.getParentFile(), FILE_NAME + ".tmp");
                if (tmp.exists()) tmp.delete();
                if (f.exists()) f.delete();
            } catch (Throwable ignore) { }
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
