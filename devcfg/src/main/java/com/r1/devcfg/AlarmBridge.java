package com.r1.devcfg;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Calendar;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 闹钟与定时（device 侧常驻守护实现，兼容 Janus 无静态 Receiver 约束）。
 * 持久化到 {@code files/custom_alarms.json}，支持一次性/每天/每周多选、
 * 开关启停、停止正在响铃的闹钟、定时播音乐或默认提示音。
 */
final class AlarmBridge {

    private static final String FILE_NAME = "custom_alarms.json";
    private static final int MAX_ALARMS = 100;

    private static volatile Object appCtx;
    private static volatile boolean started = false;
    private static volatile boolean ringing = false;
    private static volatile int alarmVolume = 60; // 0=跟随当前音乐音量, 1-100=响铃独立音量(%)
    private static volatile int savedMusicVol = -1;
    private static volatile boolean volGuarded = false;
    private static final AtomicLong RING_SEQ = new AtomicLong(0L);
    private static final JSONArray list = new JSONArray();
    private static final Object LOCK = new Object();

    private AlarmBridge() { }

    static synchronized void init(Object ctx) {
        if (ctx != null) appCtx = ctx;
        if (started) return;
        load(ctx);
        started = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (started) {
                    try {
                        Thread.sleep(5000L);
                        tick();
                    } catch (InterruptedException ie) {
                        return;
                    } catch (Throwable ignore) { }
                }
            }
        }, "devcfg-alarm");
        t.setDaemon(true);
        t.start();
    }

    static int getAlarmVolume() { return alarmVolume; }

    static void setAlarmVolume(int pct) {
        if (pct < 0) pct = 0;
        if (pct > 100) pct = 100;
        alarmVolume = pct;
    }

    private static Object getAudioManager() {
        Object ctx = appCtx;
        if (ctx == null) ctx = DevCfg.appContextRef();
        if (ctx == null) return null;
        try {
            return ctx.getClass().getMethod("getSystemService", String.class).invoke(ctx, "audio");
        } catch (Throwable ignore) {
            return null;
        }
    }

    static synchronized void guardVolume() {
        int pct = alarmVolume;
        if (pct <= 0) return;
        Object am = getAudioManager();
        if (am == null) return;
        try {
            final int streamMusic = 3; // AudioManager.STREAM_MUSIC
            int max = ((Number) am.getClass().getMethod("getStreamMaxVolume", int.class)
                    .invoke(am, Integer.valueOf(streamMusic))).intValue();
            if (max <= 0) return;
            if (!volGuarded) {
                int cur = ((Number) am.getClass().getMethod("getStreamVolume", int.class)
                        .invoke(am, Integer.valueOf(streamMusic))).intValue();
                savedMusicVol = cur;
                volGuarded = true;
            }
            int target = Math.max(1, Math.min(max, Math.round(pct * max / 100f)));
            am.getClass().getMethod("setStreamVolume", int.class, int.class, int.class)
                    .invoke(am, Integer.valueOf(streamMusic), Integer.valueOf(target), Integer.valueOf(0));
            L.i("[alarm] 独立闹钟音量已守护: " + pct + "% -> " + target + "/" + max + " (原音量=" + savedMusicVol + ")");
        } catch (Throwable t) {
            L.w("[alarm] 守护闹钟音量失败: " + t.getMessage());
        }
    }

    static synchronized void restoreVolume() {
        if (!volGuarded) return;
        int prev = savedMusicVol;
        savedMusicVol = -1;
        volGuarded = false;
        if (prev < 0) return;
        Object am = getAudioManager();
        if (am == null) return;
        try {
            final int streamMusic = 3; // AudioManager.STREAM_MUSIC
            int max = ((Number) am.getClass().getMethod("getStreamMaxVolume", int.class)
                    .invoke(am, Integer.valueOf(streamMusic))).intValue();
            int clamped = Math.max(0, Math.min(max, prev));
            am.getClass().getMethod("setStreamVolume", int.class, int.class, int.class)
                    .invoke(am, Integer.valueOf(streamMusic), Integer.valueOf(clamped), Integer.valueOf(0));
            L.i("[alarm] 已恢复媒体音量: " + clamped + "/" + max);
        } catch (Throwable t) {
            L.w("[alarm] 恢复媒体音量失败: " + t.getMessage());
        }
    }

    static boolean isRinging() { return ringing; }

    static void dismiss() {
        RING_SEQ.incrementAndGet();
        ringing = false;
        restoreVolume();
        new Thread(new Runnable() {
            @Override
            public void run() {
                hubPost("player.stop", new JSONObject());
            }
        }, "alarm-dismiss").start();
    }

    static JSONObject handle(String action, JSONObject args) {
        if (args == null) args = new JSONObject();
        if ("list".equals(action)) {
            JSONObject d = J.obj();
            J.put(d, "alarms", copyList());
            J.put(d, "ringing", Boolean.valueOf(ringing));
            J.put(d, "volume", Integer.valueOf(alarmVolume));
            return J.ok("", d);
        }
        if ("add".equals(action)) {
            int h = args.optInt("hour", -1);
            int m = args.optInt("minute", -1);
            if (h < 0 || h > 23 || m < 0 || m > 59) {
                return J.err("", "E_BAD_ARG", "请填写正确的小时(0-23)与分钟(0-59)");
            }
            JSONObject item = new JSONObject();
            String id = args.optString("id", "").trim();
            if (id.isEmpty()) id = "a" + System.currentTimeMillis();
            J.put(item, "id", id);
            J.put(item, "hour", Integer.valueOf(h));
            J.put(item, "minute", Integer.valueOf(m));
            J.put(item, "repeat", args.optString("repeat", "daily")); // daily | once | weekdays | weekends
            J.put(item, "label", args.optString("label", "闹钟"));
            J.put(item, "query", args.optString("query", ""));
            J.put(item, "enabled", Boolean.valueOf(args.optBoolean("enabled", true)));
            J.put(item, "lastMinute", Integer.valueOf(-1));
            synchronized (LOCK) {
                if (list.length() >= MAX_ALARMS) return J.err("", "E_LIMIT", "闹钟数量已达上限");
                list.put(item);
                save();
            }
            JSONObject d = J.obj();
            J.put(d, "item", item);
            J.put(d, "alarms", copyList());
            return J.ok("", d);
        }
        if ("toggle".equals(action)) {
            String id = args.optString("id", "").trim();
            if (id.isEmpty()) return J.err("", "E_BAD_ARG", "缺少闹钟 id");
            synchronized (LOCK) {
                for (int i = 0; i < list.length(); i++) {
                    JSONObject it = list.optJSONObject(i);
                    if (it != null && id.equals(it.optString("id"))) {
                        boolean on = args.has("enabled")
                                ? args.optBoolean("enabled", true)
                                : !it.optBoolean("enabled", true);
                        J.put(it, "enabled", Boolean.valueOf(on));
                        save();
                        JSONObject d = J.obj();
                        J.put(d, "alarms", copyList());
                        return J.ok("", d);
                    }
                }
            }
            return J.err("", "E_NOT_FOUND", "未找到闹钟");
        }
        if ("delete".equals(action)) {
            String id = args.optString("id", "").trim();
            if (id.isEmpty()) return J.err("", "E_BAD_ARG", "缺少闹钟 id");
            synchronized (LOCK) {
                JSONArray next = new JSONArray();
                boolean hit = false;
                for (int i = 0; i < list.length(); i++) {
                    JSONObject it = list.optJSONObject(i);
                    if (it != null && id.equals(it.optString("id"))) {
                        hit = true;
                        continue;
                    }
                    if (it != null) next.put(it);
                }
                if (!hit) return J.err("", "E_NOT_FOUND", "未找到闹钟");
                while (list.length() > 0) list.remove(list.length() - 1);
                for (int i = 0; i < next.length(); i++) list.put(next.opt(i));
                save();
            }
            JSONObject d = J.obj();
            J.put(d, "alarms", copyList());
            return J.ok("", d);
        }
        if ("dismiss".equals(action)) {
            dismiss();
            JSONObject d = J.obj();
            J.put(d, "ringing", Boolean.FALSE);
            return J.ok("", d);
        }
        if ("test".equals(action)) {
            fireRing(args.optString("label", "闹钟测试"), args.optString("query", ""));
            JSONObject d = J.obj();
            J.put(d, "ringing", Boolean.TRUE);
            J.put(d, "volume", Integer.valueOf(alarmVolume));
            return J.ok("", d);
        }
        if ("vol".equals(action) || "volume".equals(action)) {
            if (args.has("volume") || args.has("value")) {
                int v = args.has("volume") ? args.optInt("volume", alarmVolume) : args.optInt("value", alarmVolume);
                setAlarmVolume(v);
                Object c = appCtx != null ? appCtx : DevCfg.appContextRef();
                if (c != null) VoiceGateway.persistAlarmVolumeOnly(c, alarmVolume);
            }
            JSONObject d = J.obj();
            J.put(d, "volume", Integer.valueOf(alarmVolume));
            return J.ok("", d);
        }
        return J.err("", "E_BAD_ARG", "未知闹钟操作: " + action);
    }

    private static void tick() {
        Calendar cal = Calendar.getInstance();
        int h = cal.get(Calendar.HOUR_OF_DAY);
        int m = cal.get(Calendar.MINUTE);
        int dow = cal.get(Calendar.DAY_OF_WEEK); // 1=Sun,2=Mon..7=Sat
        int minuteKey = cal.get(Calendar.YEAR) * 1000000
                + cal.get(Calendar.DAY_OF_YEAR) * 10000 + h * 100 + m;

        JSONObject fire = null;
        synchronized (LOCK) {
            for (int i = 0; i < list.length(); i++) {
                JSONObject it = list.optJSONObject(i);
                if (it == null || !it.optBoolean("enabled", true)) continue;
                if (it.optInt("hour", -1) != h || it.optInt("minute", -1) != m) continue;
                if (it.optInt("lastMinute", -1) == minuteKey) continue;
                String rep = it.optString("repeat", "daily");
                if ("weekdays".equals(rep) && (dow == Calendar.SUNDAY || dow == Calendar.SATURDAY)) continue;
                if ("weekends".equals(rep) && (dow != Calendar.SUNDAY && dow != Calendar.SATURDAY)) continue;
                J.put(it, "lastMinute", Integer.valueOf(minuteKey));
                if ("once".equals(rep)) J.put(it, "enabled", Boolean.FALSE);
                fire = it;
                save();
                break;
            }
        }
        if (fire != null) {
            fireRing(fire.optString("label", "闹钟"), fire.optString("query", ""));
        }
    }

    private static void fireRing(String label, String query) {
        final long seq = RING_SEQ.incrementAndGet();
        ringing = true;
        guardVolume();
        L.i("[alarm] 触发闹钟: " + label + " query=" + query + " vol=" + alarmVolume);
        // 尝试播报提示或拉取歌曲
        if (appCtx instanceof android.content.Context) {
            VoiceGateway.speakAsync(appCtx,
                    (label == null || label.isEmpty() ? "时间到了" : label + "时间到了"));
        }
        boolean startedSong = false;
        if (query != null && !query.isEmpty()) {
            try {
                String raw = new String(httpGet("http://127.0.0.1:8080/direct/netease/cloudsearch?keywords="
                        + java.net.URLEncoder.encode(query, "UTF-8") + "&limit=5"), "UTF-8");
                JSONObject res = new JSONObject(raw).optJSONObject("result");
                JSONArray songs = res == null ? null : res.optJSONArray("songs");
                if (songs != null && songs.length() > 0 && RING_SEQ.get() == seq) {
                    JSONObject s = songs.optJSONObject(0);
                    if (s != null && RING_SEQ.get() == seq) {
                        JSONObject a = new JSONObject();
                        a.put("url", "http://127.0.0.1:8080/play?id=" + s.opt("id") + "&type=netease");
                        a.put("title", s.optString("name", label));
                        hubPost("player.play", a);
                        startedSong = true;
                    }
                }
            } catch (Throwable ignore) { }
        }
        // 纯 TTS 提醒或搜歌失败/已取消后，兜底清理 ringing 与音量守护，避免常驻闹钟音量
        final long delayMs = startedSong ? 180000L : 10000L;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try { Thread.sleep(delayMs); } catch (InterruptedException ignore) { }
                if (RING_SEQ.get() == seq) {
                    ringing = false;
                    restoreVolume();
                }
            }
        }, "alarm-ring-clear").start();
    }

    private static void hubPost(String op, JSONObject args) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:8080/op").openConnection();
            c.setConnectTimeout(2000);
            c.setReadTimeout(3000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            JSONObject b = new JSONObject();
            b.put("op", op);
            b.put("args", args == null ? new JSONObject() : args);
            OutputStream os = c.getOutputStream();
            try {
                os.write(b.toString().getBytes("UTF-8"));
                os.flush();
            } finally {
                os.close();
            }
            c.getResponseCode();
        } catch (Throwable ignore) {
        } finally {
            if (c != null) try { c.disconnect(); } catch (Throwable ignore) { }
        }
    }

    private static byte[] httpGet(String u) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(5000);
        java.io.InputStream in = null;
        try {
            in = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignore) { }
            try { c.disconnect(); } catch (Throwable ignore) { }
        }
    }

    private static JSONArray copyList() {
        synchronized (LOCK) {
            JSONArray out = new JSONArray();
            for (int i = 0; i < list.length(); i++) {
                JSONObject it = list.optJSONObject(i);
                if (it != null) {
                    try { out.put(new JSONObject(it.toString())); }
                    catch (Throwable t) { out.put(it); }
                }
            }
            return out;
        }
    }

    private static File file(Object ctx) {
        File dir = null;
        if (ctx != null) {
            try {
                Object f = ctx.getClass().getMethod("getFilesDir").invoke(ctx);
                if (f instanceof File) dir = (File) f;
            } catch (Throwable ignore) { }
        }
        if (dir == null) dir = new File(System.getProperty("java.io.tmpdir", "/tmp"));
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, FILE_NAME);
    }

    private static void load(Object ctx) {
        File f = file(ctx);
        if (!f.exists()) return;
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[2048];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            JSONArray arr = new JSONArray(new String(bos.toByteArray(), "UTF-8"));
            synchronized (LOCK) {
                while (list.length() > 0) list.remove(list.length() - 1);
                for (int i = 0; i < arr.length(); i++) list.put(arr.opt(i));
            }
        } catch (Throwable ignore) {
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignore) { }
        }
    }

    private static void save() {
        File f = file(appCtx);
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try {
            FileOutputStream fos = new FileOutputStream(tmp);
            try { fos.write(list.toString().getBytes("UTF-8")); } finally { fos.close(); }
            if (!tmp.renameTo(f)) {
                f.delete();
                tmp.renameTo(f);
            }
        } catch (Throwable ignore) {
            try { tmp.delete(); } catch (Throwable ignore2) { }
        }
    }
}
