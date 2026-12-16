package com.r1.devcfg;

import org.json.JSONObject;

import javax.net.ssl.HttpsURLConnection;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 火山引擎（豆包语音）纯 Java 客户端，兼容 Android 5.1.1 (API 22) 与桌面 JDK 17：
 * <ul>
 *   <li>双向流式 ASR：{@code wss://openspeech.bytedance.com/api/v3/sauc/bigmodel}（支持录音边录边传与离线缓冲直传）</li>
 *   <li>极速版 REST ASR 备选：{@code https://openspeech.bytedance.com/api/v3/auc/bigmodel/recognize/flash}</li>
 *   <li>单向流式 TTS V3：{@code https://openspeech.bytedance.com/api/v3/tts/unidirectional}（MP3 24kHz）</li>
 * </ul>
 * 鉴权支持「AppID + AccessToken（推荐）」或单一「API Key」。
 */
final class DoubaoClient {

    static final String HOST = "openspeech.bytedance.com";
    static final int PORT = 443;
    static final String SAUC_PATH = "/api/v3/sauc/bigmodel";
    static final String FLASH_ASR_URL = "https://" + HOST + "/api/v3/auc/bigmodel/recognize/flash";
    static final String V3_TTS_URL = "https://" + HOST + "/api/v3/tts/unidirectional";

    static final String DEFAULT_ASR_RESOURCE = "volc.seedasr.sauc.duration";
    static final String FALLBACK_ASR_RESOURCE = "volc.bigasr.sauc.duration";
    static final String FLASH_ASR_RESOURCE = "volc.bigasr.auc_turbo";
    static final String DEFAULT_TTS_RESOURCE = "seed-tts-2.0";
    static final String LEGACY_TTS_RESOURCE = "seed-tts-1.0";
    static final String DEFAULT_VOICE = "zh_female_vv_uranus_bigtts";

    static final int MSG_FULL_CLIENT_REQ = 0x1;
    static final int MSG_AUDIO_ONLY_REQ = 0x2;
    static final int MSG_FULL_SERVER_RESP = 0x9;
    static final int MSG_ERROR_RESP = 0xF;

    static final int FLAG_NONE = 0x0;
    static final int FLAG_POS_SEQ = 0x1;
    static final int FLAG_LAST_NO_SEQ = 0x2;
    static final int FLAG_LAST_WITH_SEQ = 0x3;

    static final int SER_RAW = 0x0;
    static final int SER_JSON = 0x1;
    static final int COMP_NONE = 0x0;
    static final int COMP_GZIP = 0x1;

    private static final int CHUNK_MONO_BYTES = 6400; // 200ms @ 16kHz 16-bit mono PCM

    private DoubaoClient() { }

    static final class ServerFrame {
        final int msgType;
        final int flags;
        final boolean isLast;
        final int errorCode;
        final String payload;

        ServerFrame(int msgType, int flags, boolean isLast, int errorCode, String payload) {
            this.msgType = msgType;
            this.flags = flags;
            this.isLast = isLast;
            this.errorCode = errorCode;
            this.payload = payload;
        }
    }

    static final class StreamingResult {
        final String text;
        final byte[] monoPcm;
        final String error;

        StreamingResult(String text, byte[] monoPcm, String error) {
            this.text = text == null ? "" : text.trim();
            this.monoPcm = monoPcm == null ? new byte[0] : monoPcm;
            this.error = error == null ? "" : error;
        }
    }

    /** 打包豆包 SAUC 二进制客户端请求帧：4 字节大端头部 + 4 字节载荷长度 +（可选 gzip）载荷 */
    static byte[] encodeClientFrame(int msgType, int flags, int serialization, int compression, byte[] rawPayload)
            throws IOException {
        byte[] body = rawPayload == null ? new byte[0] : rawPayload;
        if (compression == COMP_GZIP && body.length > 0) {
            body = gzipCompress(body);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(8 + body.length);
        out.write(0x11); // protocol v1 (0x1), header size 1*4 bytes (0x1)
        out.write(((msgType & 0x0F) << 4) | (flags & 0x0F));
        out.write(((serialization & 0x0F) << 4) | (compression & 0x0F));
        out.write(0x00);
        writeInt32BE(out, body.length);
        if (body.length > 0) out.write(body);
        return out.toByteArray();
    }

    /** 解析豆包 SAUC 二进制服务端响应帧 */
    static ServerFrame parseServerFrame(byte[] frame) throws IOException {
        if (frame == null || frame.length < 4) {
            throw new IOException("豆包二进制帧长度非法");
        }
        int hdrWords = frame[0] & 0x0F;
        int hdrLen = Math.max(4, hdrWords * 4);
        int msgType = (frame[1] >> 4) & 0x0F;
        int flags = frame[1] & 0x0F;
        int comp = frame[2] & 0x0F;
        boolean isLast = (flags & 0x02) != 0;
        int pos = hdrLen;

        if (msgType == MSG_ERROR_RESP) {
            if (pos + 8 > frame.length) {
                throw new IOException("豆包错误帧截断");
            }
            int code = readInt32BE(frame, pos);
            pos += 4;
            int msgSize = readInt32BE(frame, pos);
            pos += 4;
            byte[] slice = sliceBytes(frame, pos, msgSize);
            if (comp == COMP_GZIP && slice.length > 0) slice = gzipDecompress(slice);
            String msg = new String(slice, "UTF-8");
            return new ServerFrame(msgType, flags, true, code, msg);
        }

        if (msgType == MSG_FULL_SERVER_RESP) {
            if ((flags & FLAG_POS_SEQ) != 0) {
                pos += 4; // sequence number present when bit 0 is set (flags 1 or 3)
            }
            if (pos + 4 > frame.length) {
                return new ServerFrame(msgType, flags, isLast, 0, "");
            }
            int payloadSize = readInt32BE(frame, pos);
            pos += 4;
            if (payloadSize <= 0) {
                return new ServerFrame(msgType, flags, isLast, 0, "");
            }
            byte[] slice = sliceBytes(frame, pos, payloadSize);
            if (comp == COMP_GZIP && slice.length > 0) slice = gzipDecompress(slice);
            return new ServerFrame(msgType, flags, isLast, 0, new String(slice, "UTF-8"));
        }

        return new ServerFrame(msgType, flags, isLast, 0, "");
    }

    /** 构造 SAUC Initial FullClientRequest JSON 载荷 */
    static String buildAsrFullRequestJson() {
        try {
            JSONObject user = new JSONObject();
            user.put("uid", "r1_speaker");

            JSONObject audio = new JSONObject();
            audio.put("format", "pcm");
            audio.put("codec", "raw");
            audio.put("rate", 16000);
            audio.put("bits", 16);
            audio.put("channel", 1);

            JSONObject request = new JSONObject();
            request.put("model_name", "bigmodel");
            request.put("enable_itn", true);
            request.put("enable_punc", true);

            JSONObject root = new JSONObject();
            root.put("user", user);
            root.put("audio", audio);
            root.put("request", request);
            return root.toString();
        } catch (Throwable t) {
            return "{\"user\":{\"uid\":\"r1_speaker\"},\"audio\":{\"format\":\"pcm\",\"codec\":\"raw\",\"rate\":16000,\"bits\":16,\"channel\":1},\"request\":{\"model_name\":\"bigmodel\",\"enable_itn\":true,\"enable_punc\":true}}";
        }
    }

    static String extractSaucText(String payload) {
        if (payload == null) return "";
        String s = payload.trim();
        if (!s.startsWith("{")) return "";
        try {
            JSONObject root = new JSONObject(s);
            JSONObject res = root.optJSONObject("result");
            if (res != null) {
                String t = res.optString("text", "").trim();
                if (!t.isEmpty()) return t;
            }
            JSONObject payloadMsg = root.optJSONObject("payload_msg");
            if (payloadMsg != null) {
                JSONObject r2 = payloadMsg.optJSONObject("result");
                if (r2 != null) {
                    String t = r2.optString("text", "").trim();
                    if (!t.isEmpty()) return t;
                }
            }
        } catch (Throwable ignore) { }
        return "";
    }

    /** 按音色命名自动匹配 seed-tts-1.0 或 seed-tts-2.0（避免 1.0/2.0 Resource-Id 不匹配报错） */
    static String inferTtsResource(String voice, String explicitResource) {
        String exp = explicitResource == null ? "" : explicitResource.trim();
        String v = voice == null ? "" : voice.trim().toLowerCase(Locale.ROOT);
        boolean looksV1Voice = v.contains("_mars_") || v.contains("_moon_") || v.endsWith("_streaming");
        if (!exp.isEmpty()) {
            if (DEFAULT_TTS_RESOURCE.equals(exp) && looksV1Voice) {
                return LEGACY_TTS_RESOURCE;
            }
            if (LEGACY_TTS_RESOURCE.equals(exp) && (v.contains("_uranus_") || v.contains("_saturn_"))) {
                return DEFAULT_TTS_RESOURCE;
            }
            return exp;
        }
        return looksV1Voice ? LEGACY_TTS_RESOURCE : DEFAULT_TTS_RESOURCE;
    }

    /** 解析 V3 TTS 流式 NDJSON 响应并拼接音频字节 */
    static byte[] parseV3TtsNdjson(InputStream is) throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(is, "UTF-8"));
        ByteArrayOutputStream audioOut = new ByteArrayOutputStream(24576);
        StringBuilder nonJson = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (!t.startsWith("{")) {
                if (nonJson.length() < 400) nonJson.append(t).append(' ');
                continue;
            }
            try {
                JSONObject jo = new JSONObject(t);
                int code = jo.optInt("code", 0);
                if (code != 0 && code != 20000000) {
                    String msg = jo.optString("message", jo.optString("msg", ""));
                    throw new IOException("豆包 TTS 错误(" + code + "): " + msg);
                }
                String data = jo.optString("data", "");
                if (!data.isEmpty() && !"null".equalsIgnoreCase(data)) {
                    byte[] dec = WsClient.base64Decode(data);
                    if (dec.length > 0) audioOut.write(dec);
                }
            } catch (IOException ioe) {
                throw ioe;
            } catch (Throwable parseErr) {
                L.w("[doubao] TTS NDJSON 行解析忽略: " + parseErr.getMessage());
            }
        }
        byte[] out = audioOut.toByteArray();
        if (out.length == 0 && nonJson.length() > 0) {
            throw new IOException("豆包 TTS 返回异常内容: " + nonJson.toString().trim());
        }
        return out;
    }

    // ==================== 离线/缓冲 PCM 识别 ====================

    static String transcribe(byte[] monoPcm, String appId, String token, String resourceId) throws Exception {
        String tk = token == null ? "" : token.trim();
        if (tk.isEmpty()) throw new IOException("未配置豆包 Access Token / API Key");
        String rid = resourceId == null ? "" : resourceId.trim();
        if (rid.isEmpty()) rid = DEFAULT_ASR_RESOURCE;

        if (FLASH_ASR_RESOURCE.equals(rid) || rid.contains("auc_turbo")) {
            return transcribeFlashRest(monoPcm, appId, tk, rid);
        }

        try {
            return transcribeViaSaucWs(monoPcm, appId, tk, rid);
        } catch (IOException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
            if (DEFAULT_ASR_RESOURCE.equals(rid) && shouldFallbackAsrResource(msg)) {
                L.w("[doubao] seedasr 2.0 鉴权/资源受限，自动降级尝试 1.0 (" + FALLBACK_ASR_RESOURCE + ")");
                return transcribeViaSaucWs(monoPcm, appId, tk, FALLBACK_ASR_RESOURCE);
            }
            throw e;
        }
    }

    private static String transcribeViaSaucWs(byte[] monoPcm, String appId, String token, String resourceId)
            throws Exception {
        byte[] pcm = monoPcm == null ? new byte[0] : monoPcm;
        Map<String, String> hdr = buildAuthHeaders(appId, token, resourceId, true);
        WsClient ws = WsClient.connect(HOST, PORT, SAUC_PATH, hdr, 15000);
        try {
            ws.sendBinary(encodeClientFrame(
                    MSG_FULL_CLIENT_REQ, FLAG_NONE, SER_JSON, COMP_GZIP,
                    buildAsrFullRequestJson().getBytes("UTF-8")));

            if (pcm.length == 0) {
                ws.sendBinary(encodeClientFrame(MSG_AUDIO_ONLY_REQ, FLAG_LAST_NO_SEQ, SER_RAW, COMP_NONE, new byte[0]));
            } else {
                int off = 0;
                while (off < pcm.length) {
                    int n = Math.min(CHUNK_MONO_BYTES, pcm.length - off);
                    boolean last = (off + n) >= pcm.length;
                    byte[] slice = new byte[n];
                    System.arraycopy(pcm, off, slice, 0, n);
                    ws.sendBinary(encodeClientFrame(
                            MSG_AUDIO_ONLY_REQ,
                            last ? FLAG_LAST_NO_SEQ : FLAG_NONE,
                            SER_RAW,
                            COMP_GZIP,
                            slice));
                    off += n;
                }
            }

            String best = "";
            long deadline = System.currentTimeMillis() + 12000L;
            while (System.currentTimeMillis() < deadline) {
                WsClient.Frame f = ws.readFrame();
                if (f == null) break;
                if (f.opcode == 0x2 || f.opcode == 0x1) {
                    byte[] raw = f.opcode == 0x2 ? f.data : f.text().getBytes("UTF-8");
                    ServerFrame sf = parseServerFrame(raw);
                    if (sf.msgType == MSG_ERROR_RESP) {
                        throw new IOException("豆包 ASR 错误(" + sf.errorCode + "): " + sf.payload);
                    }
                    String t = extractSaucText(sf.payload);
                    if (!t.isEmpty()) best = t;
                    if (sf.isLast) break;
                }
            }
            return best.trim();
        } finally {
            ws.close();
        }
    }

    static String transcribeFlashRest(byte[] monoPcm, String appId, String token, String resourceId) throws Exception {
        byte[] wav = VoiceGateway.wavBytes(monoPcm == null ? new byte[0] : monoPcm, 16000);
        JSONObject user = new JSONObject();
        user.put("uid", "r1_speaker");
        JSONObject audio = new JSONObject();
        audio.put("data", WsClient.base64Encode(wav));
        JSONObject req = new JSONObject();
        req.put("model_name", "bigmodel");
        JSONObject body = new JSONObject();
        body.put("user", user);
        body.put("audio", audio);
        body.put("request", req);

        Map<String, String> hdr = buildAuthHeaders(appId, token,
                (resourceId == null || resourceId.isEmpty()) ? FLASH_ASR_RESOURCE : resourceId, false);
        hdr.put("Content-Type", "application/json; charset=UTF-8");
        hdr.put("X-Api-Sequence", "-1");

        byte[] raw = httpPostBytes(FLASH_ASR_URL, hdr, body.toString().getBytes("UTF-8"), 15000);
        return extractSaucText(new String(raw, "UTF-8"));
    }

    // ==================== 实时双向流式 ASR 会话（边录边传） ====================

    static final class StreamingSession {
        private final String appId;
        private final String token;
        private final String resourceId;
        private final File recordDir;
        private final Map<String, Long> preSnapshot;
        private final long startMs;

        private final AtomicBoolean aborted = new AtomicBoolean(false);
        private final AtomicBoolean stopSignaled = new AtomicBoolean(false);
        private final CountDownLatch workerDone = new CountDownLatch(1);
        private final CountDownLatch readerDone = new CountDownLatch(1);

        private volatile WsClient ws;
        private volatile String latestText = "";
        private volatile String errorMsg = "";
        private volatile boolean finalPacketAcked = false;
        private volatile long finalDurationMs = 0L;
        private final ByteArrayOutputStream capturedMono = new ByteArrayOutputStream(65536);

        private StreamingSession(String appId, String token, String resourceId,
                                 File recordDir, Map<String, Long> preSnapshot, long startMs) {
            this.appId = appId == null ? "" : appId.trim();
            this.token = token == null ? "" : token.trim();
            this.resourceId = (resourceId == null || resourceId.trim().isEmpty())
                    ? DEFAULT_ASR_RESOURCE : resourceId.trim();
            this.recordDir = recordDir;
            this.preSnapshot = preSnapshot != null ? preSnapshot : new LinkedHashMap<String, Long>();
            this.startMs = startMs;
        }

        private void start() {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    runStreamingLoop();
                }
            }, "Doubao-SAUC-TX");
            t.setDaemon(true);
            t.start();
        }

        private void runStreamingLoop() {
            WsClient client = null;
            Thread rxThread = null;
            try {
                Map<String, String> hdr = buildAuthHeaders(appId, token, resourceId, true);
                client = WsClient.connect(HOST, PORT, SAUC_PATH, hdr, 15000);
                ws = client;
                client.sendBinary(encodeClientFrame(
                        MSG_FULL_CLIENT_REQ, FLAG_NONE, SER_JSON, COMP_GZIP,
                        buildAsrFullRequestJson().getBytes("UTF-8")));

                final WsClient fClient = client;
                rxThread = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            while (!aborted.get()) {
                                WsClient.Frame f = fClient.readFrame();
                                if (f == null) break;
                                if (f.opcode == 0x2 || f.opcode == 0x1) {
                                    byte[] raw = f.opcode == 0x2 ? f.data : f.text().getBytes("UTF-8");
                                    ServerFrame sf = parseServerFrame(raw);
                                    if (sf.msgType == MSG_ERROR_RESP) {
                                        errorMsg = "豆包流式ASR错误(" + sf.errorCode + "): " + sf.payload;
                                        break;
                                    }
                                    String t = extractSaucText(sf.payload);
                                    if (!t.isEmpty()) latestText = t;
                                    if (sf.isLast) {
                                        finalPacketAcked = true;
                                        break;
                                    }
                                }
                            }
                        } catch (Throwable err) {
                            if (!aborted.get() && errorMsg.isEmpty()) {
                                errorMsg = err.getMessage() != null ? err.getMessage() : "WS 读取异常";
                            }
                        } finally {
                            readerDone.countDown();
                        }
                    }
                }, "Doubao-SAUC-RX");
                rxThread.setDaemon(true);
                rxThread.start();

                streamLivePcmFile(client);
            } catch (Throwable err) {
                if (!aborted.get() && errorMsg.isEmpty()) {
                    errorMsg = err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName();
                }
            } finally {
                if (rxThread == null) readerDone.countDown();
                workerDone.countDown();
            }
        }

        private void streamLivePcmFile(WsClient client) throws Exception {
            File activeFile = null;
            long readOffset = 0L;
            long firstDataAtMs = 0L;
            int detectedChannels = 0;
            int bestChannel = 0;
            ByteArrayOutputStream pendingRaw = new ByteArrayOutputStream(32768);
            ByteArrayOutputStream pendingMono = new ByteArrayOutputStream(16384);
            boolean lastSent = false;

            while (!aborted.get()) {
                boolean stopped = stopSignaled.get();
                if (activeFile == null) {
                    activeFile = findGrowingPcmFile(recordDir, preSnapshot, startMs);
                }

                boolean readAny = false;
                if (activeFile != null && activeFile.exists()) {
                    long len = activeFile.length();
                    if (len > readOffset) {
                        byte[] delta = readRange(activeFile, readOffset, (int) Math.min(262144L, len - readOffset));
                        if (delta.length > 0) {
                            if (firstDataAtMs == 0L) firstDataAtMs = System.currentTimeMillis();
                            readOffset += delta.length;
                            pendingRaw.write(delta);
                            readAny = true;
                        }
                    }
                }

                // 通道探测：拿到足够时长样本后锁定最佳声道（1/2/4 麦）
                if (detectedChannels == 0 && pendingRaw.size() > 0) {
                    long elapsed = stopped
                            ? Math.max(400L, finalDurationMs > 0 ? finalDurationMs : (System.currentTimeMillis() - startMs))
                            : (firstDataAtMs > 0L ? (System.currentTimeMillis() - firstDataAtMs) : 0L);
                    if ((elapsed >= 380L && pendingRaw.size() >= 12800) || (stopped && pendingRaw.size() >= 200)) {
                        long totalBytes = Math.max(readOffset, pendingRaw.size());
                        long bytesPerSec = (totalBytes * 1000L) / Math.max(350L, elapsed);
                        if (bytesPerSec < 48000L) {
                            detectedChannels = 1;
                            bestChannel = 0;
                        } else {
                            detectedChannels = bytesPerSec >= 80000L ? 4 : 2;
                            bestChannel = pickBestChannelIndex(pendingRaw.toByteArray(), detectedChannels);
                        }
                        L.i("[doubao] 流式声道锁定: channels=" + detectedChannels
                                + " bestCh=" + bestChannel + " bps=" + bytesPerSec);
                    }
                }

                // 从 pendingRaw 抽取单声道并立即按 200ms 块发送
                if (detectedChannels > 0 && pendingRaw.size() >= detectedChannels * 2) {
                    byte[] rawBuf = pendingRaw.toByteArray();
                    int frameBytes = detectedChannels * 2;
                    int completeFrames = rawBuf.length / frameBytes;
                    int consumeBytes = completeFrames * frameBytes;
                    byte[] monoSlice = extractSingleChannel(rawBuf, completeFrames, detectedChannels, bestChannel);
                    pendingRaw.reset();
                    if (rawBuf.length > consumeBytes) {
                        pendingRaw.write(rawBuf, consumeBytes, rawBuf.length - consumeBytes);
                    }
                    if (monoSlice.length > 0) {
                        capturedMono.write(monoSlice);
                        pendingMono.write(monoSlice);
                    }
                    while (!aborted.get() && pendingMono.size() >= CHUNK_MONO_BYTES + (stopped ? 0 : 1)) {
                        byte[] all = pendingMono.toByteArray();
                        byte[] pkt = new byte[CHUNK_MONO_BYTES];
                        System.arraycopy(all, 0, pkt, 0, CHUNK_MONO_BYTES);
                        pendingMono.reset();
                        pendingMono.write(all, CHUNK_MONO_BYTES, all.length - CHUNK_MONO_BYTES);
                        client.sendBinary(encodeClientFrame(
                                MSG_AUDIO_ONLY_REQ, FLAG_NONE, SER_RAW, COMP_GZIP, pkt));
                    }
                }

                if (stopped) {
                    // 等最后一批文件落盘（最多 80ms）后发尾帧
                    if (!readAny) {
                        if (pendingMono.size() > 0) {
                            byte[] tail = pendingMono.toByteArray();
                            pendingMono.reset();
                            client.sendBinary(encodeClientFrame(
                                    MSG_AUDIO_ONLY_REQ, FLAG_LAST_NO_SEQ, SER_RAW, COMP_GZIP, tail));
                            lastSent = true;
                        } else if (!lastSent) {
                            client.sendBinary(encodeClientFrame(
                                    MSG_AUDIO_ONLY_REQ, FLAG_LAST_NO_SEQ, SER_RAW, COMP_NONE, new byte[0]));
                            lastSent = true;
                        }
                        break;
                    }
                }

                Thread.sleep(stopped ? 25L : 45L);
            }
        }

        void signalStop(long durationMs) {
            finalDurationMs = Math.max(400L, durationMs);
            stopSignaled.set(true);
        }

        StreamingResult awaitResult(long timeoutMs) {
            stopSignaled.set(true);
            try { workerDone.await(Math.max(500L, timeoutMs), TimeUnit.MILLISECONDS); } catch (Throwable ignore) { }
            try { readerDone.await(Math.max(500L, timeoutMs), TimeUnit.MILLISECONDS); } catch (Throwable ignore) { }
            close();
            return new StreamingResult(latestText, capturedMono.toByteArray(), errorMsg);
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

    static StreamingSession startLiveSession(String appId, String token, String resourceId,
                                             File recordDir, long sessionStartMs) {
        Map<String, Long> snapshot = snapshotPcmFiles(recordDir);
        StreamingSession s = new StreamingSession(appId, token, resourceId, recordDir, snapshot, sessionStartMs);
        s.start();
        return s;
    }

    static Map<String, Long> snapshotPcmFiles(File dir) {
        Map<String, Long> map = new LinkedHashMap<String, Long>();
        if (dir == null || !dir.isDirectory()) return map;
        File[] fs = dir.listFiles();
        if (fs == null) return map;
        for (int i = 0; i < fs.length; i++) {
            File f = fs[i];
            if (f.isFile() && f.getName().endsWith(".pcm")) {
                map.put(f.getName(), Long.valueOf(f.lastModified() ^ (f.length() << 20)));
            }
        }
        return map;
    }

    private static File findGrowingPcmFile(File dir, Map<String, Long> snapshot, long startMs) {
        if (dir == null || !dir.isDirectory()) return null;
        File[] fs = dir.listFiles();
        if (fs == null) return null;
        File best = null;
        for (int i = 0; i < fs.length; i++) {
            File f = fs[i];
            if (!f.isFile() || !f.getName().endsWith(".pcm")) continue;
            long sig = f.lastModified() ^ (f.length() << 20);
            Long prev = snapshot.get(f.getName());
            if ((prev == null || prev.longValue() != sig || f.lastModified() >= startMs - 500L)
                    && f.length() > 0) {
                if (best == null || f.lastModified() > best.lastModified()) {
                    best = f;
                }
            }
        }
        return best;
    }

    // ==================== 豆包 V3 单向流式 TTS ====================

    static byte[] synthesizeTts(String text, String appId, String token, String voice, String explicitResource)
            throws Exception {
        String tk = token == null ? "" : token.trim();
        if (tk.isEmpty()) throw new IOException("未配置豆包 Access Token / API Key");
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) throw new IOException("合成文本为空");
        String spk = (voice == null || voice.trim().isEmpty()) ? DEFAULT_VOICE : voice.trim();
        String rid = inferTtsResource(spk, explicitResource);

        try {
            return synthesizeTtsV3Once(t, appId, tk, spk, rid);
        } catch (IOException e) {
            String em = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
            if ((explicitResource == null || explicitResource.trim().isEmpty())
                    && DEFAULT_TTS_RESOURCE.equals(rid) && shouldFallbackTtsResource(em)) {
                L.w("[doubao] seed-tts-2.0 不支持当前音色或未开通，尝试 seed-tts-1.0");
                return synthesizeTtsV3Once(t, appId, tk, spk, LEGACY_TTS_RESOURCE);
            }
            throw e;
        }
    }

    private static byte[] synthesizeTtsV3Once(String text, String appId, String token, String voice, String resourceId)
            throws Exception {
        JSONObject user = new JSONObject();
        user.put("uid", "r1_speaker");

        JSONObject audioParams = new JSONObject();
        audioParams.put("format", "mp3");
        audioParams.put("sample_rate", 24000);

        JSONObject reqParams = new JSONObject();
        reqParams.put("text", text);
        reqParams.put("speaker", voice);
        reqParams.put("audio_params", audioParams);

        JSONObject body = new JSONObject();
        body.put("user", user);
        body.put("req_params", reqParams);

        Map<String, String> hdr = buildAuthHeaders(appId, token, resourceId, false);
        hdr.put("Content-Type", "application/json; charset=UTF-8");

        HttpURLConnection conn = (HttpURLConnection) new URL(V3_TTS_URL).openConnection();
        if (conn instanceof HttpsURLConnection) {
            ((HttpsURLConnection) conn).setSSLSocketFactory(WsClient.tls12Factory());
        }
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(20000);
        conn.setDoOutput(true);
        for (Map.Entry<String, String> e : hdr.entrySet()) {
            conn.setRequestProperty(e.getKey(), e.getValue());
        }
        OutputStream os = conn.getOutputStream();
        try {
            os.write(body.toString().getBytes("UTF-8"));
            os.flush();
        } finally {
            os.close();
        }

        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        try {
            if (code < 200 || code >= 300) {
                String errBody = is == null ? "" : new String(readStreamBytes(is), "UTF-8");
                throw new IOException("HTTP " + code + (errBody.isEmpty() ? "" : ": " + errBody));
            }
            if (is == null) throw new IOException("豆包 TTS 空响应");
            return parseV3TtsNdjson(is);
        } finally {
            if (is != null) try { is.close(); } catch (Throwable ignore) { }
            conn.disconnect();
        }
    }

    // ==================== 连通性测试 ====================

    static JSONObject testCredentials(String appId, String token, String voice,
                                      String asrResource, String ttsResource,
                                      boolean checkAsr, boolean checkTts) {
        JSONObject d = J.obj();
        String tk = token == null ? "" : token.trim();
        if (tk.isEmpty()) {
            return J.err("", "E_BAD_ARG", "请先填写豆包 Access Token 或 API Key", d);
        }
        long t0 = System.currentTimeMillis();
        StringBuilder notes = new StringBuilder();
        boolean asrOk = !checkAsr;
        boolean ttsOk = !checkTts;
        String firstErr = "";

        if (checkAsr) {
            try {
                byte[] silent = new byte[9600]; // 0.3s 16kHz mono PCM
                transcribe(silent, appId, tk, asrResource);
                asrOk = true;
                notes.append("流式ASR连通");
            } catch (Throwable t) {
                asrOk = false;
                firstErr = "ASR: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                notes.append("ASR失败(").append(t.getMessage()).append(')');
            }
        }
        if (checkTts) {
            try {
                byte[] mp3 = synthesizeTts("测试", appId, tk, voice, ttsResource);
                if (mp3 == null || mp3.length < 128) throw new IOException("音频为空");
                ttsOk = true;
                if (notes.length() > 0) notes.append("，");
                notes.append("V3 TTS 连通(").append(mp3.length).append("B)");
            } catch (Throwable t) {
                ttsOk = false;
                String te = "TTS: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                if (firstErr.isEmpty()) firstErr = te;
                if (notes.length() > 0) notes.append("，");
                notes.append("TTS失败(").append(t.getMessage()).append(')');
            }
        }

        J.put(d, "asrOk", Boolean.valueOf(asrOk));
        J.put(d, "ttsOk", Boolean.valueOf(ttsOk));
        J.put(d, "latencyMs", Long.valueOf(Math.max(1L, System.currentTimeMillis() - t0)));
        J.put(d, "note", notes.toString());
        if ((checkAsr && !asrOk) || (checkTts && !ttsOk)) {
            if ((checkAsr && asrOk) || (checkTts && ttsOk)) {
                return J.err("", "E_PARTIAL", "部分验证失败：" + notes.toString(), d);
            }
            return J.err("", "E_UPSTREAM", "豆包验证失败：" + firstErr, d);
        }
        return J.ok("", d);
    }

    // ==================== 辅助工具 ====================

    static Map<String, String> buildAuthHeaders(String appId, String token, String resourceId, boolean isAsr) {
        Map<String, String> hdr = new LinkedHashMap<String, String>();
        String aid = appId == null ? "" : appId.trim();
        String tk = token == null ? "" : token.trim();
        if (!aid.isEmpty()) {
            hdr.put(isAsr ? "X-Api-App-Key" : "X-Api-App-Id", aid);
            hdr.put("X-Api-Access-Key", tk);
        } else {
            hdr.put("X-Api-Key", tk);
        }
        if (resourceId != null && !resourceId.trim().isEmpty()) {
            hdr.put("X-Api-Resource-Id", resourceId.trim());
        }
        hdr.put("X-Api-Connect-Id", UUID.randomUUID().toString());
        return hdr;
    }

    private static boolean shouldFallbackAsrResource(String lowMsg) {
        return lowMsg.contains("resource") || lowMsg.contains("permission")
                || lowMsg.contains("auth") || lowMsg.contains("403")
                || lowMsg.contains("not found") || lowMsg.contains("450000");
    }

    private static boolean shouldFallbackTtsResource(String lowMsg) {
        return lowMsg.contains("resource") || lowMsg.contains("speaker")
                || lowMsg.contains("voice") || lowMsg.contains("403")
                || lowMsg.contains("450000") || lowMsg.contains("mismatch");
    }

    private static byte[] httpPostBytes(String url, Map<String, String> hdr, byte[] body, int timeoutMs)
            throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        if (conn instanceof HttpsURLConnection) {
            ((HttpsURLConnection) conn).setSSLSocketFactory(WsClient.tls12Factory());
        }
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setDoOutput(true);
        for (Map.Entry<String, String> e : hdr.entrySet()) {
            conn.setRequestProperty(e.getKey(), e.getValue());
        }
        OutputStream os = conn.getOutputStream();
        try {
            os.write(body);
            os.flush();
        } finally {
            os.close();
        }
        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        try {
            byte[] resp = is == null ? new byte[0] : readStreamBytes(is);
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code + ": " + new String(resp, "UTF-8"));
            }
            return resp;
        } finally {
            if (is != null) try { is.close(); } catch (Throwable ignore) { }
            conn.disconnect();
        }
    }

    private static byte[] readStreamBytes(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    private static byte[] readRange(File f, long off, int len) throws IOException {
        FileInputStream fis = new FileInputStream(f);
        try {
            long skipped = 0;
            while (skipped < off) {
                long s = fis.skip(off - skipped);
                if (s <= 0) break;
                skipped += s;
            }
            byte[] buf = new byte[len];
            int total = 0;
            while (total < len) {
                int r = fis.read(buf, total, len - total);
                if (r <= 0) break;
                total += r;
            }
            if (total == len) return buf;
            byte[] trim = new byte[total];
            System.arraycopy(buf, 0, trim, 0, total);
            return trim;
        } finally {
            fis.close();
        }
    }

    private static int pickBestChannelIndex(byte[] raw, int channels) {
        if (channels <= 1) return 0;
        int frameBytes = channels * 2;
        int frames = raw.length / frameBytes;
        if (frames <= 0) return 0;
        int bestCh = 0;
        double bestRms = -1.0;
        int step = Math.max(1, frames / 1000);
        for (int ch = 0; ch < channels; ch++) {
            double sum = 0.0;
            int cnt = 0;
            for (int i = 0; i < frames; i += step) {
                int idx = i * frameBytes + ch * 2;
                int lo = raw[idx] & 0xFF;
                int hi = raw[idx + 1];
                short s = (short) ((hi << 8) | lo);
                sum += (double) s * (double) s;
                cnt++;
            }
            double rms = cnt > 0 ? Math.sqrt(sum / cnt) : 0.0;
            if (rms > bestRms) {
                bestRms = rms;
                bestCh = ch;
            }
        }
        return bestCh;
    }

    private static byte[] extractSingleChannel(byte[] raw, int frames, int channels, int ch) {
        if (frames <= 0) return new byte[0];
        if (channels <= 1) {
            byte[] out = new byte[frames * 2];
            System.arraycopy(raw, 0, out, 0, out.length);
            return out;
        }
        int frameBytes = channels * 2;
        byte[] out = new byte[frames * 2];
        for (int i = 0; i < frames; i++) {
            int src = i * frameBytes + ch * 2;
            out[i * 2] = raw[src];
            out[i * 2 + 1] = raw[src + 1];
        }
        return out;
    }

    private static byte[] gzipCompress(byte[] data) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(data.length);
        GZIPOutputStream gz = new GZIPOutputStream(bos);
        try {
            gz.write(data);
        } finally {
            gz.close();
        }
        return bos.toByteArray();
    }

    private static byte[] gzipDecompress(byte[] data) throws IOException {
        GZIPInputStream gz = new GZIPInputStream(new ByteArrayInputStream(data));
        try {
            return readStreamBytes(gz);
        } finally {
            gz.close();
        }
    }

    private static void writeInt32BE(OutputStream out, int v) throws IOException {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static int readInt32BE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static byte[] sliceBytes(byte[] src, int off, int len) throws IOException {
        if (len < 0 || off < 0 || off + len > src.length) {
            throw new IOException("豆包帧长度越界: off=" + off + " len=" + len + " total=" + src.length);
        }
        byte[] out = new byte[len];
        System.arraycopy(src, off, out, 0, len);
        return out;
    }
}
