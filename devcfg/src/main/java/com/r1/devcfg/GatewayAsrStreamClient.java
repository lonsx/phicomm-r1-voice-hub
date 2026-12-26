package com.r1.devcfg;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 自建 Docker 语音网关端到端实时流式 ASR 客户端（WS /asr_stream）：
 * - 边录音边通过 LivePcmTailer 实时向网关发送 16kHz/16bit/mono 裸 PCM 分块；
 * - 支持局域网明文 ws:// 与公网/反代加密 wss://；
 * - 句尾发送 {"event":"stop"} 后等待服务端返回 {"event":"final","text":...,"engine":...,"status":...}；
 * - 兼容老版本网关（404/405 或握手失败时返回 error，由 VoiceGateway 无缝回退 POST /asr）。
 */
final class GatewayAsrStreamClient {

    private static final int CHUNK_MONO_BYTES = 3200; // 100ms @ 16kHz 16bit mono

    private GatewayAsrStreamClient() { }

    static final class Endpoint {
        final boolean tls;
        final String host;
        final int port;
        final String path;

        Endpoint(boolean tls, String host, int port, String path) {
            this.tls = tls;
            this.host = host;
            this.port = port;
            this.path = path;
        }
    }

    static Endpoint parseStreamEndpoint(String baseUrl) {
        if (baseUrl == null) return null;
        String s = baseUrl.trim();
        if (s.isEmpty()) return null;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        try {
            URI u = new URI(s);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            boolean tls;
            int defPort;
            if ("http".equals(scheme) || "ws".equals(scheme)) {
                tls = false;
                defPort = 80;
            } else if ("https".equals(scheme) || "wss".equals(scheme)) {
                tls = true;
                defPort = 443;
            } else {
                return null;
            }
            String host = u.getHost();
            if (host == null || host.trim().isEmpty()) return null;
            int port = u.getPort() > 0 ? u.getPort() : defPort;
            String rawPath = u.getRawPath() == null ? "" : u.getRawPath();
            while (rawPath.endsWith("/")) rawPath = rawPath.substring(0, rawPath.length() - 1);
            String path = rawPath + "/asr_stream";
            return new Endpoint(tls, host.trim(), port, path);
        } catch (Throwable ignore) {
            return null;
        }
    }

    static final class StreamingResult {
        final String text;
        final String engine;
        final String status;
        final long elapsedMs;
        final byte[] monoPcm;
        final String error;

        StreamingResult(String text, String engine, String status, byte[] monoPcm, String error) {
            this(text, engine, status, 0L, monoPcm, error);
        }

        StreamingResult(String text, String engine, String status, long elapsedMs, byte[] monoPcm, String error) {
            this.text = text == null ? "" : text.trim();
            this.engine = engine == null ? "" : engine.trim();
            this.status = status == null ? "" : status.trim();
            this.elapsedMs = Math.max(0L, elapsedMs);
            this.monoPcm = monoPcm;
            this.error = error == null ? "" : error;
        }
    }

    static final class StreamingSession {
        private final Endpoint endpoint;
        private final File recordDir;
        private final Map<String, Long> preSnapshot;
        private final long startMs;

        private final AtomicBoolean aborted = new AtomicBoolean(false);
        private final AtomicBoolean rxFailed = new AtomicBoolean(false);
        private final AtomicBoolean stopSignaled = new AtomicBoolean(false);
        private final CountDownLatch workerDone = new CountDownLatch(1);
        private final CountDownLatch readerDone = new CountDownLatch(1);

        private volatile WsClient ws;
        private volatile String finalText = "";
        private volatile String finalEngine = "";
        private volatile String finalStatus = "";
        private volatile long finalElapsedMs = 0L;
        private volatile String errorMsg = "";
        private final AtomicLong finalDurationMs = new AtomicLong(0L);
        private final ByteArrayOutputStream capturedMono = new ByteArrayOutputStream(65536);

        private StreamingSession(Endpoint endpoint, File recordDir, Map<String, Long> preSnapshot, long startMs) {
            this.endpoint = endpoint;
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
            }, "Gw-ASR-TX");
            t.setDaemon(true);
            t.start();
        }

        private void runStreamingLoop() {
            WsClient client = null;
            Thread rxThread = null;
            try {
                client = WsClient.connect(endpoint.host, endpoint.port, endpoint.path, null, 15000, endpoint.tls);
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
                                WsClient.Frame f = fClient.readFrame();
                                if (f == null) break;
                                if (f.opcode == 0x1) {
                                    JSONObject obj = new JSONObject(f.text());
                                    String ev = obj.optString("event", "");
                                    if ("final".equals(ev)) {
                                        finalText = obj.optString("text", "");
                                        finalEngine = obj.optString("engine", "");
                                        finalStatus = obj.optString("status", "");
                                        long afterStop = obj.optLong("after_stop_ms", -1L);
                                        finalElapsedMs = afterStop >= 0L ? afterStop : obj.optLong("elapsed_ms", 0L);
                                        String e = obj.optString("error", "");
                                        if (!e.isEmpty()) errorMsg = e;
                                        break;
                                    }
                                }
                            }
                        } catch (Throwable err) {
                            if (!aborted.get() && errorMsg.isEmpty()) {
                                errorMsg = err.getMessage() != null ? err.getMessage() : "GW WS 读取异常";
                            }
                            rxFailed.set(true);
                        } finally {
                            readerDone.countDown();
                        }
                    }
                }, "Gw-ASR-RX");
                rxThread.setDaemon(true);
                rxThread.start();

                streamLivePcmFile(client);
            } catch (Throwable err) {
                if (!aborted.get() && errorMsg.isEmpty()) {
                    errorMsg = err.getMessage() != null ? err.getMessage() : err.getClass().getSimpleName();
                }
                if (finalStatus.isEmpty()) finalStatus = "error";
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

        private void streamLivePcmFile(final WsClient client) throws Exception {
            final boolean[] stopSent = new boolean[]{false};
            LivePcmTailer.tailLoop(
                    recordDir,
                    preSnapshot,
                    startMs,
                    CHUNK_MONO_BYTES,
                    aborted,
                    stopSignaled,
                    finalDurationMs,
                    capturedMono,
                    new LivePcmTailer.ChunkConsumer() {
                        @Override
                        public void onChunk(byte[] pkt) throws Exception {
                            if (rxFailed.get()) return;
                            client.sendBinary(pkt);
                        }

                        @Override
                        public void onTail(byte[] tail) throws Exception {
                            if (stopSent[0] || rxFailed.get()) return;
                            if (tail != null && tail.length > 0) {
                                client.sendBinary(tail);
                            }
                            client.sendText("{\"event\":\"stop\"}");
                            stopSent[0] = true;
                        }
                    },
                    "[gw-asr]");
        }

        void signalStop(long durationMs) {
            finalDurationMs.set(Math.max(400L, durationMs));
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
            byte[] captured;
            synchronized (capturedMono) {
                captured = capturedMono.toByteArray();
            }
            return new StreamingResult(finalText, finalEngine, finalStatus, finalElapsedMs, captured, errorMsg);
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

    static StreamingSession startLiveSession(String baseUrl, File recordDir, long sessionStartMs) {
        Endpoint ep = parseStreamEndpoint(baseUrl);
        if (ep == null) return null;
        Map<String, Long> snapshot = LivePcmTailer.snapshotPcmFiles(recordDir);
        StreamingSession s = new StreamingSession(ep, recordDir, snapshot, sessionStartMs);
        s.start();
        return s;
    }
}
