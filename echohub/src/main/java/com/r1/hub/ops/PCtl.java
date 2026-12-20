package com.r1.hub.ops;

import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.ref.Ref;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.List;

/**
 * 播放控制：包装原厂播放器链路。
 *
 * 实测确认的链路（来自 EchoService 前置 DEX 反编译，非猜测）：
 *
 *   EasyPlayer.mInstance            （static 单例）
 *     └─ mNetPlayer : RemotePlayer  （在线播放）
 *     └─ mDlnaPlayer / mAirPortPlayer / mMiPlayPlayer / mBluetoothPlayer
 *     └─ mOnlinePlayer : interfaces/Player
 *
 *   RemotePlayer 实现了 interfaces/Player，公开方法：
 *     play(PlayRequestInfo, boolean)   playIndex(int, boolean)
 *     pause()  stop()  playNext(boolean)  playPre(boolean)
 *     setPlayMode(int)  seekInternal(int)  getPlayPosition()
 *     getPlayAllStates()  getCurrentSongName()  isPlaying()
 *     insertNext(PlaySong)  removeFromQueue(int)  moveInQueue(int,int)
 *
 * 关键事实：
 *   - 进度/总时长**可以拿到** —— getPlayPosition() 返回 PlayPositionInfo，
 *     含 getPlay_time / getTotal_time / getMusic_id / getStatus / getTimestamp
 *     （之前以为只有原厂云 MQTT 有，是错的）
 *   - 队列**直接可读** —— getPlayAllStates() 返回 PlayAllStates，
 *     含 getPlayList / getPlayIndex / getPlayMode / getPlayState
 *     （不需要插桩 EasyPlayer.play(pri) 去抓，之前方案是过度设计）
 *
 * 所有调用都走反射，任一环节缺失时返回明确错误码，不抛异常到传输层。
 */
public final class PCtl {

    private static final String CLS_EASY = "com.phicomm.speaker.player.model.EasyPlayer";
    private static final String CLS_RPI = "com.phicomm.speaker.player.model.PlayRequestInfo";
    private static final String CLS_SONG = "com.phicomm.speaker.player.model.PlaySong";

    // 错误码
    public static final String E_NO_PLAYER = "E_NO_PLAYER";
    public static final String E_NO_API = "E_NO_API";
    public static final String E_BAD_ARG = "E_BAD_ARG";

    private static Boolean available = null;
    private static String unavailableReason = "";

    /** 本地计时兜底：getPlayPosition 偶尔返回过期值，这里缓一张表 */
    private static long lastPosMs = -1;
    private static long lastPosTs = 0;
    private static boolean lastPlaying = false;
    private static volatile boolean userPaused = false;
    private static volatile long pauseEpoch = 0L;

    private static final String NETPLAYER_CTL_SOCKET = "r1_netplayer_ctl";
    private static final Object NETPLAYER_LOCK = new Object();
    private static volatile Object netPlayerRef = null;
    private static volatile LocalServerSocket netPlayerServer = null;
    private static boolean netPlayerThreadStarted = false;
    private static volatile String lastSeekError = "";

    private PCtl() { }

    // ---------------- 单例获取 ----------------

    /** 取 EasyPlayer 单例；不可用返回 null 并记录原因 */
    public static Object easyPlayer() {
        Class<?> c = Ref.cls(CLS_EASY);
        if (c == null) {
            unavailableReason = "EasyPlayer 类不存在";
            return null;
        }
        Object inst = Ref.getStatic(c, "mInstance");
        if (inst == null) {
            // 部分底包单例字段名不同，退回 getInstance()
            inst = Ref.callStatic(c, "getInstance");
        }
        if (inst == null) {
            unavailableReason = "EasyPlayer 单例为空（服务可能未启动）";
        }
        return inst;
    }

    /**
     * 取当前"在线播放"实例（mNetPlayer）。
     * 某些场景下正在播的是 DLNA/AirPlay/MiPlay，这里按顺序回退。
     */
    public static Object player() {
        Object easy = easyPlayer();
        if (easy == null) return null;

        String[] fields = {"mNetPlayer", "mOnlinePlayer", "mDlnaPlayer",
                "mAirPortPlayer", "mMiPlayPlayer", "mBluetoothPlayer"};
        for (int i = 0; i < fields.length; i++) {
            Object p = Ref.get(easy, fields[i]);
            if (p != null) return p;
        }
        unavailableReason = "所有播放器字段均为空";
        return null;
    }

    /** 能力探测（结果缓存，但允许 force 重探） */
    public static synchronized boolean available() {
        if (available != null && available.booleanValue()) return true;
        Object p = player();
        available = Boolean.valueOf(p != null);
        if (p == null) {
            L.w("播放器不可用: " + unavailableReason + " / " + Ref.lastError());
        } else {
            L.i("播放器就绪: " + p.getClass().getName());
        }
        return available.booleanValue();
    }

    public static String unavailableReason() { return unavailableReason; }

    // ---------------- 状态读取 ----------------

    /**
     * 汇总状态。字段名与 App/WebUI 约定一致：
     *   {songName, singer, position(ms), duration(ms), playing, mode, index, queue[]}
     */
    public static JSONObject state() {
        return state(false);
    }

    public static JSONObject state(boolean brief) {
        JSONObject d = J.obj();
        Object p = player();
        if (p == null) {
            J.put(d, "available", false);
            J.put(d, "reason", unavailableReason);
            return d;
        }
        J.put(d, "available", true);

        // --- 当前曲目 ---
        Object song = Ref.call(p, "getCurrentSongName");
        if (song != null) {
            J.put(d, "songName", str(Ref.call(song, "getTitle")));
            J.put(d, "singer", str(Ref.call(song, "getArtist")));
            J.put(d, "album", str(Ref.call(song, "getAlbum")));
            J.put(d, "albumUrl", str(Ref.call(song, "getAlbumUrl")));
            J.put(d, "itemId", str(Ref.call(song, "getItemId")));
            J.put(d, "url", str(Ref.call(song, "getUrl")));
        }

        // --- 播放状态 ---
        Boolean playing = (Boolean) Ref.call(p, "isPlaying");
        lastPlaying = playing != null && playing.booleanValue();
        J.put(d, "playing", lastPlaying);

        // --- 进度（PlayPositionInfo）---
        Object pos = Ref.call(p, "getPlayPosition");
        if (pos != null) {
            int playTime = Ref.callInt(pos, "getPlay_time", -1);
            int totalTime = Ref.callInt(pos, "getTotal_time", -1);
            J.put(d, "position", playTime >= 0 ? playTime : -1);
            J.put(d, "duration", totalTime >= 0 ? totalTime : -1);
            lastPosMs = playTime;
            lastPosTs = System.currentTimeMillis();
            if (playTime > 0) {
                BookAgent.trackProgress(d.optString("url", ""), playTime);
            }
        } else {
            J.put(d, "position", lastPosMs);
            J.put(d, "duration", -1);
        }

        // --- 队列与模式（PlayAllStates）---
        Object all = Ref.call(p, "getPlayAllStates");
        if (all != null) {
            J.put(d, "index", Ref.callInt(all, "getPlayIndex", -1));
            J.put(d, "mode", Ref.callInt(all, "getPlayMode", -1));
            int playState = Ref.callInt(all, "getPlayState", -1);
            J.put(d, "playState", playState);
            boolean effPlaying = computeEffectivePlaying(lastPlaying, playState);
            if (effPlaying != lastPlaying) {
                lastPlaying = effPlaying;
                J.put(d, "playing", effPlaying);
            }
            if (playState == 1 || playState == 6 || playState == 7
                    || playState == 0 || playState == 5) {
                userPaused = false;
            }
            Object list = brief ? null : Ref.call(all, "getPlayList");
            if (list instanceof List) {
                List<?> l = (List<?>) list;
                JSONArray arr = new JSONArray();
                int n = Math.min(l.size(), 200);
                for (int i = 0; i < n; i++) {
                    Object s = l.get(i);
                    if (s == null) continue;
                    JSONObject o = J.obj();
                    J.put(o, "title", str(Ref.call(s, "getTitle")));
                    J.put(o, "artist", str(Ref.call(s, "getArtist")));
                    J.put(o, "url", str(Ref.call(s, "getUrl")));
                    J.put(o, "itemId", str(Ref.call(s, "getItemId")));
                    arr.put(o);
                }
                J.put(d, "queue", arr);
                J.put(d, "queueSize", l.size());
            }
        }
        J.put(d, "userPaused", Boolean.valueOf(userPaused));
        J.put(d, "pauseEpoch", Long.valueOf(pauseEpoch));
        J.put(d, "miplayActive", Boolean.valueOf(MiPlay.isCastActive()));
        return d;
    }

    /** 缓冲态(6=BUFFERING_START, 7=BUFFERING_END)仍属于在播周期，避免误判已停止 */
    public static boolean computeEffectivePlaying(boolean reportedPlaying, int playState) {
        return reportedPlaying || playState == 1 || playState == 6 || playState == 7;
    }

    /** 轻量判断当前是否有音乐/投屏正在播放（供底部氛围灯联动使用，不扫描整张播放队列） */
    public static boolean isPlaybackActiveNow() {
        if (MiPlay.isCastActive()) return true;
        if (userPaused) return false;
        Object easy = easyPlayer();
        if (easy != null && Boolean.TRUE.equals(Ref.call(easy, "isPlaying"))) {
            return true;
        }
        Object p = player();
        if (p == null) return false;
        if (Boolean.TRUE.equals(Ref.call(p, "isPlaying"))) {
            return true;
        }
        Object all = Ref.call(p, "getPlayAllStates");
        if (all != null) {
            int st = Ref.callInt(all, "getPlayState", -1);
            return st == 1 || st == 6 || st == 7;
        }
        return false;
    }

    // ---------------- 控制 ----------------

    public static boolean pause() {
        Object p = player();
        if (p == null) return false;
        boolean ok = Ref.callBool(p, "pause");
        if (ok) {
            userPaused = true;
            pauseEpoch++;
            LightAgent.onPlaybackStateHint(false);
        }
        return ok;
    }

    /** 继续播放：优先原位 start() 恢复暂停进度；仅当已停止/未准备无法直接 start() 时才回退 playIndex */
    public static boolean resume() {
        Object p = player();
        if (p == null) return false;
        boolean prevPaused = userPaused;
        userPaused = false;
        MiPlay.disconnectActiveCast();
        boolean ok = resumePlayer(p, easyPlayer());
        if (ok) LightAgent.syncPlaybackAsync();
        else userPaused = prevPaused;
        return ok;
    }

    public static boolean resumePlayer(Object p, Object easy) {
        if (p == null) return false;
        if (tryStartInPlace(easy) || (p != easy && tryStartInPlace(p))) {
            return true;
        }
        int idx = currentIndex(p);
        if (idx >= 0) {
            Boolean r = (Boolean) Ref.call(p, "playIndex", Integer.valueOf(idx), Boolean.TRUE);
            if (r != null && r.booleanValue()) return true;
        }
        return false;
    }

    private static boolean tryStartInPlace(Object target) {
        if (target == null) return false;
        Ref.clearError();
        Boolean r = (Boolean) Ref.call(target, "start");
        return r != null && r.booleanValue();
    }

    public static boolean stop() {
        Object p = player();
        if (p == null) return false;
        boolean ok = Ref.callBool(p, "stop");
        if (ok) {
            userPaused = false;
            pauseEpoch++;
            LightAgent.onPlaybackStateHint(false);
        }
        return ok;
    }

    public static boolean next() {
        Object p = player();
        if (p == null) return false;
        userPaused = false;
        MiPlay.disconnectActiveCast();
        boolean ok = Ref.callBool(p, "playNext", Boolean.TRUE);
        if (ok) LightAgent.syncPlaybackAsync();
        return ok;
    }

    public static boolean prev() {
        Object p = player();
        if (p == null) return false;
        userPaused = false;
        MiPlay.disconnectActiveCast();
        boolean ok = Ref.callBool(p, "playPre", Boolean.TRUE);
        if (ok) LightAgent.syncPlaybackAsync();
        return ok;
    }

    /** 按索引切歌并立即起播（NetPlayer4.playIndex 第二个参数为 startSelf） */
    public static boolean playIndex(int index) {
        Object p = player();
        if (p == null) return false;
        if (index < 0) return false;
        userPaused = false;
        MiPlay.disconnectActiveCast();
        boolean ok = Ref.callBool(p, "playIndex", Integer.valueOf(index), Boolean.TRUE);
        if (ok) LightAgent.syncPlaybackAsync();
        return ok;
    }

    /** 模式 1=随机 2=顺序 3=单曲；其他值原厂会拒绝 */
    public static boolean setMode(int mode) {
        if (mode < 1 || mode > 3) return false;
        Object p = player();
        return p != null && Ref.callBool(p, "setPlayMode", Integer.valueOf(mode));
    }

    /** 由 :NetPlayer 进程 NetPlayerService.onCreate 注入本地 NetPlayer4，供跨进程 seek 使用 */
    public static void attachNetPlayer(Object netPlayer) {
        if (netPlayer == null) return;
        netPlayerRef = netPlayer;
        synchronized (NETPLAYER_LOCK) {
            if (netPlayerThreadStarted) return;
            netPlayerThreadStarted = true;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                LocalServerSocket srv = null;
                try {
                    srv = new LocalServerSocket(NETPLAYER_CTL_SOCKET);
                    netPlayerServer = srv;
                    L.i("NetPlayer seek IPC 已启动: " + NETPLAYER_CTL_SOCKET);
                    while (netPlayerRef != null && netPlayerServer == srv) {
                        LocalSocket client = null;
                        try {
                            client = srv.accept();
                            Object target = netPlayerRef;
                            handleNetPlayerClient(target, client);
                        } catch (Throwable acceptErr) {
                            if (netPlayerServer != srv || netPlayerRef == null) break;
                            L.w("NetPlayer IPC accept 异常: " + acceptErr.getMessage());
                        } finally {
                            if (client != null) {
                                try { client.close(); } catch (Throwable ignore) { }
                            }
                        }
                    }
                } catch (Throwable bindErr) {
                    L.e("NetPlayer seek IPC 启动失败", bindErr);
                } finally {
                    synchronized (NETPLAYER_LOCK) {
                        netPlayerThreadStarted = false;
                        if (netPlayerServer == srv) {
                            netPlayerServer = null;
                        }
                    }
                    if (srv != null) {
                        try { srv.close(); } catch (Throwable ignore) { }
                    }
                }
            }
        }, "r1-np-seek-ipc");
        t.setDaemon(true);
        t.start();
    }

    /** 由 :NetPlayer 进程 NetPlayerService.onDestroy 调用，释放本地控制 socket */
    public static void detachNetPlayer() {
        netPlayerRef = null;
        LocalServerSocket srv;
        synchronized (NETPLAYER_LOCK) {
            srv = netPlayerServer;
            netPlayerServer = null;
            netPlayerThreadStarted = false;
        }
        if (srv != null) {
            try { srv.close(); } catch (Throwable ignore) { }
        }
    }

    private static void handleNetPlayerClient(Object netPlayer, LocalSocket client) {
        try {
            client.setSoTimeout(3000);
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(client.getInputStream(), "UTF-8"));
            String line = br.readLine();
            String resp = processNetPlayerCommand(netPlayer, line);
            OutputStream os = client.getOutputStream();
            os.write((resp + "\n").getBytes("UTF-8"));
            os.flush();
        } catch (Throwable t) {
            L.w("NetPlayer IPC 处理异常: " + t.getMessage());
        }
    }

    public static String processNetPlayerCommand(Object netPlayer, String line) {
        if (netPlayer == null || line == null) return "ERR:bad_req";
        String cmd = line.trim();
        if (!cmd.startsWith("SEEK:")) return "ERR:unknown_cmd";
        int targetMs;
        try {
            targetMs = Integer.parseInt(cmd.substring(5).trim());
        } catch (Throwable e) {
            return "ERR:bad_pos";
        }
        if (targetMs < 0) targetMs = 0;
        Ref.clearError();
        Object r = Ref.call(netPlayer, "seekInternal", Integer.valueOf(targetMs));
        if (r instanceof Number) {
            int res = ((Number) r).intValue();
            return res >= 0 ? ("OK:" + res) : "ERR:seek_not_ready";
        }
        String err = Ref.lastError();
        return "ERR:" + (err == null || err.isEmpty() ? "seek_failed" : err);
    }

    private static int parseSeekResult(String resp, int fallbackMs) {
        if (resp == null || !resp.startsWith("OK:")) return -1;
        try {
            int v = Integer.parseInt(resp.substring(3).trim());
            return v >= 0 ? v : fallbackMs;
        } catch (Throwable ignore) {
            return fallbackMs;
        }
    }

    private static int seekViaNetPlayerIpc(int targetMs) {
        LocalSocket sock = null;
        try {
            sock = new LocalSocket();
            sock.connect(new LocalSocketAddress(NETPLAYER_CTL_SOCKET));
            sock.setSoTimeout(3000);
            OutputStream os = sock.getOutputStream();
            os.write(("SEEK:" + targetMs + "\n").getBytes("UTF-8"));
            os.flush();
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(sock.getInputStream(), "UTF-8"));
            String resp = br.readLine();
            if (resp != null && resp.startsWith("OK:")) {
                lastSeekError = "";
                return parseSeekResult(resp, targetMs);
            }
            lastSeekError = (resp != null && resp.startsWith("ERR:"))
                    ? resp.substring(4) : "seek IPC 无响应";
            return -1;
        } catch (Throwable t) {
            lastSeekError = "seek IPC 连接失败: " + t.getMessage();
            L.w(lastSeekError);
            return -1;
        } finally {
            if (sock != null) {
                try { sock.close(); } catch (Throwable ignore) { }
            }
        }
    }

    /** seek 单位毫秒；优先直调 seekInternal，RemotePlayer 无此 Binder 方法时经 IPC 调 :NetPlayer */
    public static boolean seek(long ms) {
        lastSeekError = "";
        if (ms < 0) {
            lastSeekError = "seek 位置不能为负";
            return false;
        }
        Object p = player();
        if (p == null) {
            lastSeekError = unavailableReason;
            return false;
        }
        // 越界保护：不超过已知总时长
        Object pos = Ref.call(p, "getPlayPosition");
        if (pos != null) {
            int total = Ref.callInt(pos, "getTotal_time", -1);
            if (total > 0 && ms > total) ms = total;
        }
        int targetMs = (int) Math.min(ms, (long) Integer.MAX_VALUE);
        Ref.clearError();
        Object r = Ref.call(p, "seekInternal", Integer.valueOf(targetMs));
        if (r instanceof Number) {
            int res = ((Number) r).intValue();
            if (res >= 0) {
                lastPosMs = res;
                lastPosTs = System.currentTimeMillis();
                return true;
            }
            lastSeekError = "seekInternal 返回 " + res;
            return false;
        }
        // 若同进程（或单测）已注入 netPlayerRef，直接调用
        Object np = netPlayerRef;
        if (np != null) {
            String resp = processNetPlayerCommand(np, "SEEK:" + targetMs);
            int res = parseSeekResult(resp, targetMs);
            if (res >= 0) {
                Ref.clearError();
                lastSeekError = "";
                lastPosMs = res;
                lastPosTs = System.currentTimeMillis();
                return true;
            }
            lastSeekError = resp.startsWith("ERR:") ? resp.substring(4) : resp;
            return false;
        }
        // RemotePlayer 走跨进程本地 socket 调 :NetPlayer 进程 NetPlayer4.seekInternal(ms)
        int ipcRes = seekViaNetPlayerIpc(targetMs);
        if (ipcRes >= 0) {
            Ref.clearError();
            lastSeekError = "";
            lastPosMs = ipcRes;
            lastPosTs = System.currentTimeMillis();
            return true;
        }
        return false;
    }

    /**
     * 播放一首指定 URL。
     * 构造 PlayRequestInfo{itemList=[PlaySong{title,url,artist,album}]} 后调 play()。
     */
    public static boolean playUrl(String title, String url, String artist, String album) {
        Object p = player();
        if (p == null) return false;
        Object req = buildRequest(title, url, artist, album);
        if (req == null) return false;
        return dispatchPlayReq(p, req, true);
    }

    /** 播放一整张歌单（url 数组），从 index 开始 */
    public static boolean playList(String[] titles, String[] urls, int startIndex) {
        return playListWithArtists(titles, urls, null, startIndex);
    }

    /** 播放队列 [{title, url, artist}]，从 startIndex 开始 */
    public static boolean playQueue(JSONArray queue, int startIndex) {
        if (queue == null || queue.length() == 0) return false;
        Object p = player();
        if (p == null) return false;

        Class<?> rpiCls = Ref.cls(CLS_RPI);
        Class<?> songCls = Ref.cls(CLS_SONG);
        if (rpiCls == null || songCls == null) {
            L.w("PlayRequestInfo/PlaySong 类不存在");
            return false;
        }
        Object req;
        try {
            req = rpiCls.getDeclaredConstructor().newInstance();
        } catch (Throwable t) {
            L.w("无法构造 PlayRequestInfo: " + t);
            return false;
        }

        java.util.ArrayList<Object> songs = new java.util.ArrayList<Object>();
        int mappedStart = 0;
        for (int i = 0; i < queue.length(); i++) {
            JSONObject o = queue.optJSONObject(i);
            if (o == null) continue;
            String url = o.optString("url", "");
            if (url.length() == 0) continue;
            if (i == startIndex) mappedStart = songs.size();
            Object s = newSong(songCls, o.optString("title", ""), url,
                    o.optString("artist", ""), o.optString("album", ""),
                    o.optString("id", o.optString("itemId", "")),
                    o.optString("pic", o.optString("albumUrl", "")));
            if (s != null) songs.add(s);
        }
        if (songs.isEmpty()) return false;

        Ref.call(req, "setItemList", songs);
        Ref.call(req, "setIndex", Integer.valueOf(Math.max(0, Math.min(mappedStart, songs.size() - 1))));
        return dispatchPlayReq(p, req, true);
    }

    /** 下一首插队（优先原生 insertNext，不支持时重排当前队列） */
    public static boolean insertNext(String title, String url, String artist, String album, String itemId) {
        Object p = player();
        if (p == null || url == null || url.length() == 0) return false;
        Class<?> songCls = Ref.cls(CLS_SONG);
        if (songCls == null) return false;
        Object s = newSong(songCls, title, url, artist, album, itemId, "");
        if (s == null) return false;
        if (hasMethod(p.getClass(), "insertNext")) {
            return Ref.callBool(p, "insertNext", s);
        }
        // 原厂 RemotePlayer 没有 insertNext：读取当前队列插到 curIndex+1 并刷新（保留播放进度）
        Object all = Ref.call(p, "getPlayAllStates");
        List<?> raw = all == null ? null : (List<?>) Ref.call(all, "getPlayList");
        int curIdx = currentIndex(p);
        if (raw == null || raw.isEmpty()) {
            return playUrl(title, url, artist, album);
        }
        java.util.ArrayList<Object> nextList = copySongs(songCls, raw);
        int insAt = curIdx >= 0 ? Math.min(nextList.size(), curIdx + 1) : 0;
        nextList.add(insAt, s);
        int targetIdx = curIdx >= 0 ? curIdx : 0;
        return applyQueuePreservingPos(p, nextList, targetIdx);
    }

    /** 移动播放队列中曲目位置 */
    public static boolean moveInQueue(int from, int to) {
        Object p = player();
        if (p == null || from < 0 || to < 0) return false;
        if (hasMethod(p.getClass(), "moveInQueue")) {
            return Ref.callBool(p, "moveInQueue", Integer.valueOf(from), Integer.valueOf(to));
        }
        Class<?> songCls = Ref.cls(CLS_SONG);
        Object all = Ref.call(p, "getPlayAllStates");
        List<?> raw = all == null ? null : (List<?>) Ref.call(all, "getPlayList");
        if (songCls == null || raw == null || from >= raw.size() || to >= raw.size()) return false;
        java.util.ArrayList<Object> list = copySongs(songCls, raw);
        int curIdx = currentIndex(p);
        Object moved = list.remove(from);
        list.add(to, moved);
        if (curIdx == from) curIdx = to;
        else if (from < curIdx && to >= curIdx) curIdx--;
        else if (from > curIdx && to <= curIdx) curIdx++;
        return applyQueuePreservingPos(p, list, Math.max(0, curIdx));
    }

    /** 从播放队列中删除指定序号曲目 */
    public static boolean removeFromQueue(int index) {
        Object p = player();
        if (p == null || index < 0) return false;
        if (hasMethod(p.getClass(), "removeFromQueue")) {
            return Ref.callBool(p, "removeFromQueue", Integer.valueOf(index));
        }
        Class<?> songCls = Ref.cls(CLS_SONG);
        Object all = Ref.call(p, "getPlayAllStates");
        List<?> raw = all == null ? null : (List<?>) Ref.call(all, "getPlayList");
        if (songCls == null || raw == null || index >= raw.size()) return false;
        java.util.ArrayList<Object> list = copySongs(songCls, raw);
        int curIdx = currentIndex(p);
        list.remove(index);
        if (list.isEmpty()) return stop();
        if (index < curIdx) curIdx--;
        else if (curIdx >= list.size()) curIdx = list.size() - 1;
        return applyQueuePreservingPos(p, list, Math.max(0, curIdx));
    }

    private static boolean hasMethod(Class<?> cls, String name) {
        if (cls == null) return false;
        for (java.lang.reflect.Method m : cls.getMethods()) {
            if (name.equals(m.getName())) return true;
        }
        return false;
    }

    private static java.util.ArrayList<Object> copySongs(Class<?> songCls, List<?> raw) {
        java.util.ArrayList<Object> out = new java.util.ArrayList<Object>();
        for (int i = 0; i < raw.size(); i++) {
            Object old = raw.get(i);
            if (old == null) continue;
            Object copy = newSong(songCls, str(Ref.call(old, "getTitle")), str(Ref.call(old, "getUrl")),
                    str(Ref.call(old, "getArtist")), str(Ref.call(old, "getAlbum")),
                    str(Ref.call(old, "getItemId")), str(Ref.call(old, "getAlbumUrl")));
            if (copy != null) out.add(copy);
        }
        return out;
    }

    private static boolean applyQueuePreservingPos(Object p, java.util.ArrayList<Object> songs, int index) {
        Class<?> rpiCls = Ref.cls(CLS_RPI);
        if (rpiCls == null || songs.isEmpty()) return false;
        boolean wasPlaying = Boolean.TRUE.equals(Ref.call(p, "isPlaying"));
        int prevPos = -1;
        Object posObj = Ref.call(p, "getPlayPosition");
        if (posObj != null) prevPos = Ref.callInt(posObj, "getPlay_time", -1);
        Object req;
        try {
            req = rpiCls.getDeclaredConstructor().newInstance();
        } catch (Throwable t) {
            return false;
        }
        Ref.call(req, "setItemList", songs);
        Ref.call(req, "setIndex", Integer.valueOf(Math.max(0, Math.min(index, songs.size() - 1))));
        boolean ok = dispatchPlayReq(p, req, wasPlaying);
        if (ok && wasPlaying && prevPos > 1500) {
            final long seekMs = prevPos;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    try { Thread.sleep(600L); seek(seekMs); } catch (Throwable ignore) { }
                }
            }, "pctl-restore-pos").start();
        }
        return ok;
    }

    private static boolean playListWithArtists(String[] titles, String[] urls,
                                                 String[] artists, int startIndex) {
        Object p = player();
        if (p == null || urls == null || urls.length == 0) return false;

        Class<?> rpiCls = Ref.cls(CLS_RPI);
        Class<?> songCls = Ref.cls(CLS_SONG);
        if (rpiCls == null || songCls == null) {
            L.w("PlayRequestInfo/PlaySong 类不存在");
            return false;
        }
        Object req;
        try {
            req = rpiCls.getDeclaredConstructor().newInstance();
        } catch (Throwable t) {
            L.w("无法构造 PlayRequestInfo: " + t);
            return false;
        }

        java.util.ArrayList<Object> songs = new java.util.ArrayList<Object>();
        for (int i = 0; i < urls.length; i++) {
            String t = (titles != null && i < titles.length) ? titles[i] : "";
            String a = (artists != null && i < artists.length) ? artists[i] : "";
            Object s = newSong(songCls, t, urls[i], a, "", "", "");
            if (s != null) songs.add(s);
        }
        if (songs.isEmpty()) return false;

        Ref.call(req, "setItemList", songs);
        Ref.call(req, "setIndex", Integer.valueOf(Math.max(0, startIndex)));
        return dispatchPlayReq(p, req, true);
    }

    /**
     * 优先通过 EasyPlayer.play(req, startSelf) 派发播放请求，确保外接播放态（DLNA/AirPlay 等）先退出；
     * 若 EasyPlayer 不可用或返回 false，则直接回落到 NetPlayer.play(req, startSelf)。
     */
    private static boolean dispatchPlayReq(Object netPlayer, Object req, boolean startSelf) {
        if (req == null) return false;
        if (startSelf) {
            userPaused = false;
            MiPlay.disconnectActiveCast();
        }
        Boolean start = Boolean.valueOf(startSelf);
        Object easy = easyPlayer();
        boolean ok = false;
        if (easy != null && easy != netPlayer) {
            Boolean r = (Boolean) Ref.call(easy, "play", req, start);
            if (r != null && r.booleanValue()) ok = true;
        }
        if (!ok && netPlayer != null) {
            ok = Ref.callBool(netPlayer, "play", req, start);
        }
        if (ok && startSelf) {
            LightAgent.syncPlaybackAsync();
        }
        return ok;
    }

    // ---------------- 内部 ----------------

    private static Object buildRequest(String title, String url, String artist, String album) {
        Class<?> rpiCls = Ref.cls(CLS_RPI);
        Class<?> songCls = Ref.cls(CLS_SONG);
        if (rpiCls == null || songCls == null) {
            L.w("PlayRequestInfo/PlaySong 类不存在");
            return null;
        }
        Object req;
        try {
            req = rpiCls.getDeclaredConstructor().newInstance();
        } catch (Throwable t) {
            L.w("构造 PlayRequestInfo 失败: " + t);
            return null;
        }
        Object song = newSong(songCls, title, url, artist, album, "", "");
        if (song == null) return null;

        java.util.ArrayList<Object> list = new java.util.ArrayList<Object>();
        list.add(song);
        Ref.call(req, "setItemList", list);
        Ref.call(req, "setIndex", Integer.valueOf(0));
        return req;
    }

    private static Object newSong(Class<?> songCls, String title, String url,
                                  String artist, String album, String itemId, String albumUrl) {
        Object s = null;
        try {
            s = songCls.getDeclaredConstructor().newInstance();
        } catch (Throwable ignore) {
            // 原厂 PlaySong 仅有 PlaySong(Parcel) 构造器，无无参构造
            try {
                Class<?> parcelCls = Class.forName("android.os.Parcel");
                Object parcel = parcelCls.getMethod("obtain").invoke(null);
                try {
                    java.lang.reflect.Method writeInt = parcelCls.getMethod("writeInt", int.class);
                    for (int i = 0; i < 12; i++) writeInt.invoke(parcel, Integer.valueOf(-1));
                    parcelCls.getMethod("setDataPosition", int.class).invoke(parcel, Integer.valueOf(0));
                    java.lang.reflect.Constructor<?> ctor = songCls.getDeclaredConstructor(parcelCls);
                    ctor.setAccessible(true);
                    s = ctor.newInstance(parcel);
                } finally {
                    try { parcelCls.getMethod("recycle").invoke(parcel); } catch (Throwable ignore2) { }
                }
            } catch (Throwable t) {
                L.w("构造 PlaySong 失败: " + t);
                return null;
            }
        }
        if (s == null) return null;
        Ref.call(s, "setTitle", title == null ? "" : title);
        Ref.call(s, "setUrl", url == null ? "" : url);
        Ref.call(s, "setArtist", artist == null ? "" : artist);
        Ref.call(s, "setAlbum", album == null ? "" : album);
        Ref.call(s, "setItemType", Integer.valueOf(0));
        if (itemId != null && itemId.length() > 0) Ref.call(s, "setItemId", itemId);
        if (albumUrl != null && albumUrl.length() > 0) Ref.call(s, "setAlbumUrl", albumUrl);
        return s;
    }

    private static int currentIndex(Object p) {
        Object all = Ref.call(p, "getPlayAllStates");
        if (all == null) return -1;
        return Ref.callInt(all, "getPlayIndex", -1);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    // ---------------- op 注册 ----------------

    public static void install(OpRouter r) {
        // 状态
        r.register("player.state", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                boolean brief = args != null && args.optBoolean("brief", false);
                return J.ok("", state(brief));
            }
        });
        r.register("player.state.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return J.ok("", state());
            }
        });

        // 播放控制
        r.register("player.pause", h(new Cmd() {
            public boolean run(JSONObject a) { return pause(); }
        }));
        r.register("player.resume", h(new Cmd() {
            public boolean run(JSONObject a) { return resume(); }
        }));
        r.register("player.play", h(new Cmd() {
            public boolean run(JSONObject a) {
                // 带 url 就播新歌，只带 index 就播队列里的那一首
                String url = a.optString("url", "");
                if (!url.isEmpty()) {
                    return playUrl(a.optString("title", ""), url,
                            a.optString("artist", ""), a.optString("album", ""));
                }
                if (a.has("index")) return playIndex(a.optInt("index", -1));
                // 无参数：当作「继续」
                return resume();
            }
        }));
        r.register("player.playIndex", h(new Cmd() {
            public boolean run(JSONObject a) { return playIndex(a.optInt("index", -1)); }
        }));
        r.register("player.insertNext", h(new Cmd() {
            public boolean run(JSONObject a) {
                return insertNext(a.optString("title", ""), a.optString("url", ""),
                        a.optString("artist", ""), a.optString("album", ""),
                        a.optString("itemId", a.optString("id", "")));
            }
        }));
        r.register("player.queue.move", h(new Cmd() {
            public boolean run(JSONObject a) { return moveInQueue(a.optInt("from", -1), a.optInt("to", -1)); }
        }));
        r.register("player.queue.remove", h(new Cmd() {
            public boolean run(JSONObject a) { return removeFromQueue(a.optInt("index", -1)); }
        }));
        r.register("player.stop", h(new Cmd() {
            public boolean run(JSONObject a) { return stop(); }
        }));
        r.register("player.next", h(new Cmd() {
            public boolean run(JSONObject a) { return next(); }
        }));
        r.register("player.prev", h(new Cmd() {
            public boolean run(JSONObject a) { return prev(); }
        }));
        r.register("player.mode.set", h(new Cmd() {
            public boolean run(JSONObject a) { return setMode(a.optInt("mode", 0)); }
        }));
        r.register("player.seek", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                if (!available()) return J.err("", E_NO_PLAYER, unavailableReason());
                long target;
                if (args.has("delta_ms")) {
                    JSONObject st = state(true);
                    long cur = Math.max(0L, st.optLong("position", st.optLong("posMs", 0L)));
                    target = Math.max(0L, cur + args.optLong("delta_ms", 0L));
                } else {
                    // 兼容两种入参：position_ms 与 pos
                    target = args.has("position_ms") ? args.optLong("position_ms", -1)
                            : args.optLong("pos", -1);
                }
                if (seek(target)) {
                    JSONObject d = J.obj();
                    J.put(d, "position", Long.valueOf(lastPosMs >= 0 ? lastPosMs : target));
                    return J.ok("", d);
                }
                String err = lastSeekError;
                if (err == null || err.isEmpty()) err = Ref.lastError();
                return J.err("", err == null || err.isEmpty() ? E_NO_API : err);
            }
        });
        r.register("player.info", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject st = state();
                String title = st.optString("songName", st.optString("title", "")).trim();
                String artist = st.optString("singer", st.optString("artist", "")).trim();
                if (title.isEmpty()) {
                    JSONArray q = st.optJSONArray("queue");
                    int idx = st.optInt("index", -1);
                    if (q != null && idx >= 0 && idx < q.length()) {
                        JSONObject row = q.optJSONObject(idx);
                        if (row != null) {
                            title = row.optString("title", "").trim();
                            if (artist.isEmpty()) artist = row.optString("artist", "").trim();
                        }
                    }
                }
                boolean playing = st.optBoolean("playing", false);
                String spoken;
                if (title.isEmpty()) {
                    spoken = "当前没有正在播放的曲目";
                } else if (artist.isEmpty()) {
                    spoken = (playing ? "正在播放" : "当前曲目是") + title;
                } else {
                    spoken = (playing ? "正在播放" : "当前曲目是") + artist + "的" + title;
                }
                JSONObject d = J.obj();
                J.put(d, "playing", Boolean.valueOf(playing));
                J.put(d, "title", title);
                J.put(d, "artist", artist);
                J.put(d, "posMs", Long.valueOf(st.optLong("position", st.optLong("posMs", 0L))));
                J.put(d, "durMs", Long.valueOf(st.optLong("duration", st.optLong("durMs", 0L))));
                J.put(d, "spoken", spoken);
                return J.ok("", d);
            }
        });

        // 队列
        r.register("player.queue", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject st = state();
                JSONObject d = J.obj();
                J.put(d, "queue", st.optJSONArray("queue"));
                J.put(d, "index", st.optInt("index", -1));
                J.put(d, "size", st.optInt("queueSize", 0));
                return J.ok("", d);
            }
        });
        r.register("player.playlist", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                if (args == null || !args.has("urls")) {
                    JSONObject st = state();
                    JSONObject d = J.obj();
                    J.put(d, "queue", st.optJSONArray("queue"));
                    J.put(d, "index", st.optInt("index", -1));
                    J.put(d, "size", st.optInt("queueSize", 0));
                    return J.ok("", d);
                }
                JSONArray urls = args.optJSONArray("urls");
                if (urls == null || urls.length() == 0) {
                    return J.err("", E_BAD_ARG, "缺少 urls");
                }
                int startIndex = args.optInt("index", 0);
                // 兼容 VoiceGateway 兜底传入的 [{title, artist, url}] 对象数组与常规 String[] URL 数组
                if (urls.optJSONObject(0) != null) {
                    boolean ok = playQueue(urls, startIndex);
                    return ok ? J.ok("") : J.err("", E_NO_API, "playQueue 失败");
                }
                String[] u = new String[urls.length()];
                String[] t = new String[urls.length()];
                JSONArray titles = args.optJSONArray("titles");
                for (int i = 0; i < urls.length(); i++) {
                    JSONObject item = urls.optJSONObject(i);
                    if (item != null) {
                        u[i] = item.optString("url", "");
                        t[i] = item.optString("title", "");
                    } else {
                        u[i] = urls.optString(i);
                        t[i] = titles == null ? "" : titles.optString(i);
                    }
                }
                boolean ok = playList(t, u, startIndex);
                return ok ? J.ok("") : J.err("", E_NO_API, "playList 失败");
            }
        });

        // 音量（AudioManager 直接控制，不经原厂）
        r.register("player.volume.set", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int vol = args.optInt("vol", -1);
                if (vol < 0 || vol > 100) return J.err("", E_BAD_ARG, "vol 需 0-100");
                boolean ok = Volume.set(vol);
                if (!ok) return J.err("", E_NO_API, Volume.lastError());
                JSONObject d = J.obj();
                J.put(d, "vol", vol);
                return J.ok("", d);
            }
        });
        r.register("player.volume.get", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                J.put(d, "vol", Volume.get());
                J.put(d, "max", Volume.max());
                return J.ok("", d);
            }
        });

        // 排障：把播放器方法清单打到日志
        r.register("player.dump", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                Object p = player();
                JSONObject d = J.obj();
                J.put(d, "available", p != null);
                J.put(d, "reason", unavailableReason);
                J.put(d, "lastError", Ref.lastError());
                if (p != null) {
                    J.put(d, "class", p.getClass().getName());
                    Ref.dumpMethods(p.getClass());
                }
                return J.ok("", d);
            }
        });
    }

    // ---------------- 小工具 ----------------

    private interface Cmd {
        boolean run(JSONObject args);
    }

    /** 把布尔命令包成 handler：成功 ok，失败带具体错误码 */
    private static OpRouter.Handler h(final Cmd cmd) {
        return new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                if (!available()) return J.err("", E_NO_PLAYER, unavailableReason());
                boolean ok = false;
                try {
                    ok = cmd.run(args);
                } catch (Throwable t) {
                    L.e("命令执行异常 op=" + op, t);
                    return J.err("", "E_INTERNAL", t.getMessage());
                }
                if (ok) return J.ok("");
                String err = Ref.lastError();
                return J.err("", err == null || err.isEmpty() ? E_NO_API : err);
            }
        };
    }
}
