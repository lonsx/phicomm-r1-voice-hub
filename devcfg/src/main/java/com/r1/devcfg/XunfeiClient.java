package com.r1.devcfg;

import org.json.JSONArray;
import org.json.JSONObject;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Map;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 科大讯飞 WebSocket 客户端（基于 WsClient + HMAC-SHA256）：
 * - 语音听写 ASR：{@code wss://iat-api.xfyun.cn/v2/iat}
 * - 在线合成 TTS：{@code wss://tts-api.xfyun.cn/v2/tts}
 *
 * 兼容 Android 5.1.1（API 22）与桌面 JDK 17，自动信任 GlobalSign Root R46。
 */
final class XunfeiClient {

    private static final String IAT_HOST = "iat-api.xfyun.cn";
    private static final String IAT_PATH = "/v2/iat";
    private static final String TTS_HOST = "tts-api.xfyun.cn";
    private static final String TTS_PATH = "/v2/tts";

    private XunfeiClient() { }

    static String transcribeIat(byte[] wavBytes, String appId, String apiKey, String apiSecret, int timeoutMs)
            throws Exception {
        if (appId == null || appId.trim().isEmpty()
                || apiKey == null || apiKey.trim().isEmpty()
                || apiSecret == null || apiSecret.trim().isEmpty()) {
            throw new IllegalArgumentException("讯飞三件套凭证不完整");
        }
        byte[] pcm = stripWavHeader(wavBytes);
        if (pcm.length == 0) throw new IllegalArgumentException("音频数据为空");

        String authQuery = buildAuthQuery(IAT_HOST, IAT_PATH, apiKey.trim(), apiSecret.trim(), new Date());
        WsClient ws = WsClient.connect(IAT_HOST, 443, IAT_PATH + "?" + authQuery, null, Math.max(4000, timeoutMs));
        try {
            int pos = Math.min(1280, pcm.length);
            ws.sendText(buildIatFrame(appId.trim(), 0, slice(pcm, 0, pos)));
            while (pos < pcm.length) {
                int next = Math.min(pcm.length, pos + 1280);
                ws.sendText(buildIatFrame(appId.trim(), 1, slice(pcm, pos, next)));
                pos = next;
            }
            ws.sendText(buildIatFrame(appId.trim(), 2, new byte[0]));

            StringBuilder out = new StringBuilder();
            long deadline = System.currentTimeMillis() + Math.max(5000, timeoutMs);
            while (System.currentTimeMillis() < deadline) {
                String msg = ws.readTextFrame();
                if (msg == null) break;
                JSONObject obj = new JSONObject(msg);
                int code = obj.optInt("code", -1);
                if (code != 0) {
                    throw new IOException("讯飞 IAT 错误 " + code + ": " + obj.optString("message", ""));
                }
                JSONObject data = obj.optJSONObject("data");
                if (data != null) {
                    out.append(extractIatText(data));
                    if (data.optInt("status", 0) == 2) break;
                }
            }
            return out.toString().trim();
        } finally {
            ws.close();
        }
    }

    static byte[] synthesizeTts(String text, String appId, String apiKey, String apiSecret,
                                String voice, int timeoutMs) throws Exception {
        if (text == null || text.trim().isEmpty()) throw new IllegalArgumentException("合成文本为空");
        if (appId == null || appId.trim().isEmpty()
                || apiKey == null || apiKey.trim().isEmpty()
                || apiSecret == null || apiSecret.trim().isEmpty()) {
            throw new IllegalArgumentException("讯飞三件套凭证不完整");
        }
        String authQuery = buildAuthQuery(TTS_HOST, TTS_PATH, apiKey.trim(), apiSecret.trim(), new Date());
        WsClient ws = WsClient.connect(TTS_HOST, 443, TTS_PATH + "?" + authQuery, null, Math.max(4000, timeoutMs));
        try {
            JSONObject req = new JSONObject();
            JSONObject common = new JSONObject();
            common.put("app_id", appId.trim());
            JSONObject biz = new JSONObject();
            biz.put("aue", "lame");
            biz.put("sfl", 1);
            biz.put("vcn", (voice == null || voice.trim().isEmpty()) ? "xiaoyan" : voice.trim());
            biz.put("tte", "UTF8");
            biz.put("speed", 50);
            biz.put("volume", 50);
            biz.put("pitch", 50);
            JSONObject data = new JSONObject();
            data.put("status", 2);
            data.put("text", base64Encode(text.trim().getBytes("UTF-8")));
            req.put("common", common);
            req.put("business", biz);
            req.put("data", data);
            ws.sendText(req.toString());

            ByteArrayOutputStream audioOut = new ByteArrayOutputStream(8192);
            long deadline = System.currentTimeMillis() + Math.max(5000, timeoutMs);
            while (System.currentTimeMillis() < deadline) {
                String msg = ws.readTextFrame();
                if (msg == null) break;
                JSONObject obj = new JSONObject(msg);
                int code = obj.optInt("code", -1);
                if (code != 0) {
                    throw new IOException("讯飞 TTS 错误 " + code + ": " + obj.optString("message", ""));
                }
                JSONObject respData = obj.optJSONObject("data");
                if (respData != null) {
                    String b64 = respData.optString("audio", "");
                    if (!b64.isEmpty()) {
                        audioOut.write(base64Decode(b64));
                    }
                    if (respData.optInt("status", 0) == 2) break;
                }
            }
            byte[] mp3 = audioOut.toByteArray();
            if (mp3.length < 64) {
                throw new IOException("讯飞 TTS 返回音频为空");
            }
            return mp3;
        } finally {
            ws.close();
        }
    }

    // ==================== 讯飞 IAT 边录边传流式识别 ====================

    static final class StreamingResult {
        final String text;
        final byte[] monoPcm;
        final String error;

        StreamingResult(String text, byte[] monoPcm, String error) {
            this.text = text == null ? "" : text.trim();
            this.monoPcm = monoPcm;
            this.error = error == null ? "" : error;
        }
    }

    static StreamingSession startLiveSession(String appId, String apiKey, String apiSecret,
                                             File recordDir, long sessionStartMs) {
        Map<String, Long> snapshot = LivePcmTailer.snapshotPcmFiles(recordDir);
        StreamingSession s = new StreamingSession(appId, apiKey, apiSecret, recordDir, snapshot, sessionStartMs);
        s.start();
        return s;
    }

    static final class StreamingSession {
        private static final int LIVE_CHUNK_BYTES = 1280;

        private final String appId;
        private final String apiKey;
        private final String apiSecret;
        private final File recordDir;
        private final Map<String, Long> preSnapshot;
        private final long startMs;

        private final AtomicBoolean aborted = new AtomicBoolean(false);
        private final AtomicBoolean rxFailed = new AtomicBoolean(false);
        private final AtomicBoolean stopSignaled = new AtomicBoolean(false);
        private final CountDownLatch workerDone = new CountDownLatch(1);
        private final CountDownLatch readerDone = new CountDownLatch(1);

        private volatile WsClient ws;
        private final StringBuilder resultBuf = new StringBuilder();
        private volatile String errorMsg = "";
        private final AtomicLong finalDurationMs = new AtomicLong(0L);
        private final ByteArrayOutputStream capturedMono = new ByteArrayOutputStream(65536);

        private StreamingSession(String appId, String apiKey, String apiSecret,
                                 File recordDir, Map<String, Long> preSnapshot, long startMs) {
            this.appId = appId == null ? "" : appId.trim();
            this.apiKey = apiKey == null ? "" : apiKey.trim();
            this.apiSecret = apiSecret == null ? "" : apiSecret.trim();
            this.recordDir = recordDir;
            this.preSnapshot = preSnapshot;
            this.startMs = startMs;
        }

        private void start() {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    runLoop();
                }
            }, "Xunfei-IAT-TX");
            t.setDaemon(true);
            t.start();
        }

        private void runLoop() {
            WsClient client = null;
            Thread rxThread = null;
            try {
                String authQuery = buildAuthQuery(IAT_HOST, IAT_PATH, apiKey, apiSecret, new Date());
                client = WsClient.connect(IAT_HOST, 443, IAT_PATH + "?" + authQuery, null, 12000);
                synchronized (this) {
                    if (aborted.get()) {
                        client.close();
                        return;
                    }
                    ws = client;
                }

                final WsClient fClient = client;
                rxThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            while (!aborted.get()) {
                                String msg = fClient.readTextFrame();
                                if (msg == null) break;
                                JSONObject obj = new JSONObject(msg);
                                int code = obj.optInt("code", -1);
                                if (code != 0) {
                                    errorMsg = "讯飞流式IAT错误(" + code + "): " + obj.optString("message", "");
                                    rxFailed.set(true);
                                    break;
                                }
                                JSONObject data = obj.optJSONObject("data");
                                if (data != null) {
                                    String seg = extractIatText(data);
                                    if (!seg.isEmpty()) {
                                        synchronized (resultBuf) {
                                            resultBuf.append(seg);
                                        }
                                    }
                                    if (data.optInt("status", 0) == 2) break;
                                }
                            }
                        } catch (Throwable err) {
                            if (!aborted.get() && errorMsg.isEmpty()) {
                                errorMsg = err.getMessage() != null ? err.getMessage() : "WS 读取异常";
                            }
                            rxFailed.set(true);
                        } finally {
                            readerDone.countDown();
                        }
                    }
                }, "Xunfei-IAT-RX");
                rxThread.setDaemon(true);
                rxThread.start();

                final WsClient txClient = client;
                final boolean[] firstSent = new boolean[]{false};
                final boolean[] lastSent = new boolean[]{false};
                LivePcmTailer.tailLoop(
                        recordDir,
                        preSnapshot,
                        startMs,
                        LIVE_CHUNK_BYTES,
                        aborted,
                        stopSignaled,
                        finalDurationMs,
                        capturedMono,
                        new LivePcmTailer.ChunkConsumer() {
                            @Override
                            public void onChunk(byte[] pkt) throws Exception {
                                if (rxFailed.get()) return;
                                int status = firstSent[0] ? 1 : 0;
                                firstSent[0] = true;
                                txClient.sendText(buildIatFrame(appId, status, pkt));
                            }

                            @Override
                            public void onTail(byte[] tail) throws Exception {
                                if (lastSent[0] || rxFailed.get()) return;
                                if (tail != null && tail.length > 0) {
                                    int status = firstSent[0] ? 1 : 0;
                                    firstSent[0] = true;
                                    txClient.sendText(buildIatFrame(appId, status, tail));
                                } else if (!firstSent[0]) {
                                    firstSent[0] = true;
                                    txClient.sendText(buildIatFrame(appId, 0, new byte[0]));
                                }
                                txClient.sendText(buildIatFrame(appId, 2, new byte[0]));
                                lastSent[0] = true;
                            }
                        },
                        "[xf]");
            } catch (Throwable err) {
                if (!aborted.get() && errorMsg.isEmpty()) {
                    errorMsg = err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName();
                }
            } finally {
                if (rxThread == null) {
                    if (client != null) client.close();
                    readerDone.countDown();
                } else if (aborted.get()) {
                    close();
                }
                workerDone.countDown();
            }
        }

        void signalStop(long durationMs) {
            finalDurationMs.set(Math.max(200L, durationMs));
            stopSignaled.set(true);
        }

        StreamingResult awaitResult(long timeoutMs) {
            stopSignaled.set(true);
            long deadline = System.currentTimeMillis() + Math.max(500L, timeoutMs);
            try {
                long rem = Math.max(1L, deadline - System.currentTimeMillis());
                workerDone.await(rem, TimeUnit.MILLISECONDS);
            } catch (Throwable ignore) { }
            try {
                long rem = deadline - System.currentTimeMillis();
                if (rem > 0L) readerDone.await(rem, TimeUnit.MILLISECONDS);
            } catch (Throwable ignore) { }
            close();
            String text;
            synchronized (resultBuf) {
                text = resultBuf.toString();
            }
            byte[] captured;
            synchronized (capturedMono) {
                captured = capturedMono.toByteArray();
            }
            return new StreamingResult(text, captured, errorMsg);
        }

        void abort() {
            aborted.set(true);
            stopSignaled.set(true);
            close();
        }

        private void close() {
            WsClient c = ws;
            ws = null;
            if (c != null) c.close();
        }
    }

    static String buildAuthQuery(String host, String path, String apiKey, String apiSecret, Date now)
            throws Exception {
        SimpleDateFormat fmt = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("GMT"));
        String date = fmt.format(now == null ? new Date() : now);
        String origin = "host: " + host + "\ndate: " + date + "\nGET " + path + " HTTP/1.1";
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(apiSecret.getBytes("UTF-8"), "HmacSHA256"));
        String sig = base64Encode(mac.doFinal(origin.getBytes("UTF-8")));
        String authOrigin = "api_key=\"" + apiKey + "\",algorithm=\"hmac-sha256\","
                + "headers=\"host date request-line\",signature=\"" + sig + "\"";
        String authorization = base64Encode(authOrigin.getBytes("UTF-8"));
        return "authorization=" + URLEncoder.encode(authorization, "UTF-8")
                + "&date=" + URLEncoder.encode(date, "UTF-8")
                + "&host=" + URLEncoder.encode(host, "UTF-8");
    }

    static byte[] stripWavHeader(byte[] wav) {
        if (wav == null || wav.length < 44) return wav == null ? new byte[0] : wav;
        if (wav[0] != 'R' || wav[1] != 'I' || wav[2] != 'F' || wav[3] != 'F'
                || wav[8] != 'W' || wav[9] != 'A' || wav[10] != 'V' || wav[11] != 'E') {
            return wav;
        }
        int pos = 12;
        while (pos + 8 <= wav.length) {
            boolean isData = wav[pos] == 'd' && wav[pos + 1] == 'a'
                    && wav[pos + 2] == 't' && wav[pos + 3] == 'a';
            int size = (wav[pos + 4] & 0xFF)
                    | ((wav[pos + 5] & 0xFF) << 8)
                    | ((wav[pos + 6] & 0xFF) << 16)
                    | ((wav[pos + 7] & 0xFF) << 24);
            if (isData) {
                int start = pos + 8;
                int avail = Math.max(0, Math.min(size > 0 ? size : (wav.length - start), wav.length - start));
                return slice(wav, start, start + avail);
            }
            if (size < 0) break;
            pos += 8 + size + (size & 1);
        }
        return slice(wav, 44, wav.length);
    }

    static String extractIatText(JSONObject data) {
        if (data == null) return "";
        JSONObject res = data.optJSONObject("result");
        if (res == null) return "";
        JSONArray wsArr = res.optJSONArray("ws");
        if (wsArr == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < wsArr.length(); i++) {
            JSONObject wsObj = wsArr.optJSONObject(i);
            if (wsObj == null) continue;
            JSONArray cwArr = wsObj.optJSONArray("cw");
            if (cwArr == null) continue;
            for (int j = 0; j < cwArr.length(); j++) {
                JSONObject cw = cwArr.optJSONObject(j);
                if (cw != null) sb.append(cw.optString("w", ""));
            }
        }
        return sb.toString();
    }

    static String buildIatFrame(String appId, int status, byte[] pcmChunk) throws Exception {
        JSONObject req = new JSONObject();
        if (status == 0) {
            JSONObject common = new JSONObject();
            common.put("app_id", appId);
            JSONObject biz = new JSONObject();
            biz.put("language", "zh_cn");
            biz.put("domain", "iat");
            biz.put("accent", "mandarin");
            biz.put("vad_eos", 3000);
            biz.put("ptt", 1);
            biz.put("nunum", 1);
            req.put("common", common);
            req.put("business", biz);
        }
        JSONObject data = new JSONObject();
        data.put("status", status);
        data.put("format", "audio/L16;rate=16000");
        data.put("encoding", "raw");
        data.put("audio", base64Encode(pcmChunk));
        req.put("data", data);
        return req.toString();
    }

    private static byte[] slice(byte[] src, int from, int to) {
        int len = Math.max(0, to - from);
        byte[] dst = new byte[len];
        if (len > 0) System.arraycopy(src, from, dst, 0, len);
        return dst;
    }

    static String base64Encode(byte[] data) {
        return WsClient.base64Encode(data);
    }

    static byte[] base64Decode(String s) {
        return WsClient.base64Decode(s);
    }
}
