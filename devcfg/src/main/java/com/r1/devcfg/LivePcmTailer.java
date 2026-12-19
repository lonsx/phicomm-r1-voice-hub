package com.r1.devcfg;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 实时录音 PCM 文件增量跟踪器与声道锁定器（供豆包 / 讯飞流式 ASR 共用）：
 * - 维护静态声道数缓存（cachedChannels / cachedBestChannel），首轮校准后后续轮次零等待即刻推流；
 * - 未命中缓存时仅需 160ms / 4800B 样本即锁定最佳声道（原 380ms / 12800B），大幅压缩首包延迟；
 * - 若运行中检测到采样字节率与缓存声道不匹配，自动重新校准并更新缓存。
 */
final class LivePcmTailer {

    interface ChunkConsumer {
        void onChunk(byte[] monoPcmChunk) throws Exception;
        void onTail(byte[] monoPcmTail) throws Exception;
    }

    private static final long INITIAL_LOCK_WINDOW_MS = 160L;
    private static final int INITIAL_LOCK_MIN_BYTES = 4800;
    private static final long VERIFY_WINDOW_MS = 260L;
    private static final int VERIFY_MIN_BYTES = 6400;

    private static volatile int cachedChannels = 0;
    private static volatile int cachedBestChannel = 0;

    private LivePcmTailer() { }

    static void resetChannelCache() {
        cachedChannels = 0;
        cachedBestChannel = 0;
    }

    static int cachedChannels() {
        return cachedChannels;
    }

    static int cachedBestChannel() {
        return cachedBestChannel;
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

    static File findGrowingPcmFile(File dir, Map<String, Long> snapshot, long startMs) {
        if (dir == null || !dir.isDirectory()) return null;
        File[] fs = dir.listFiles();
        if (fs == null) return null;
        File best = null;
        for (int i = 0; i < fs.length; i++) {
            File f = fs[i];
            if (!f.isFile() || !f.getName().endsWith(".pcm")) continue;
            long sig = f.lastModified() ^ (f.length() << 20);
            Long prev = snapshot == null ? null : snapshot.get(f.getName());
            if ((prev == null || prev.longValue() != sig || f.lastModified() >= startMs - 500L)
                    && f.length() > 0) {
                if (best == null || f.lastModified() > best.lastModified()) {
                    best = f;
                }
            }
        }
        return best;
    }

    static int detectChannelCount(long totalBytes, long elapsedMs) {
        long safeMs = Math.max(150L, elapsedMs);
        long bytesPerSec = (totalBytes * 1000L) / safeMs;
        if (bytesPerSec < 48000L) return 1;
        return bytesPerSec >= 80000L ? 4 : 2;
    }

    static void tailLoop(
            File recordDir,
            Map<String, Long> preSnapshot,
            long startMs,
            int packetMonoBytes,
            AtomicBoolean aborted,
            AtomicBoolean stopSignaled,
            AtomicLong finalDurationHolder,
            ByteArrayOutputStream capturedMono,
            ChunkConsumer consumer,
            String logTag) throws Exception {

        File activeFile = null;
        long readOffset = 0L;
        long firstDataAtMs = 0L;
        int detectedChannels = 0;
        int bestChannel = 0;
        boolean lockedFromCache = false;
        boolean cacheVerified = false;
        ByteArrayOutputStream pendingRaw = new ByteArrayOutputStream(16384);
        ByteArrayOutputStream pendingMono = new ByteArrayOutputStream(16384);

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

            if (detectedChannels == 0 && pendingRaw.size() > 0) {
                int cc = cachedChannels;
                if (cc > 0 && pendingRaw.size() >= cc * 20) {
                    detectedChannels = cc;
                    bestChannel = Math.max(0, Math.min(cachedBestChannel, cc - 1));
                    lockedFromCache = true;
                    L.i(logTag + " 命中缓存声道即刻推流: channels=" + detectedChannels + " bestCh=" + bestChannel);
                } else {
                    long dur = finalDurationHolder != null ? finalDurationHolder.get() : 0L;
                    long elapsed = stopped
                            ? Math.max(200L, dur > 0L ? dur : (System.currentTimeMillis() - startMs))
                            : (firstDataAtMs > 0L ? (System.currentTimeMillis() - firstDataAtMs) : 0L);
                    if ((elapsed >= INITIAL_LOCK_WINDOW_MS && pendingRaw.size() >= INITIAL_LOCK_MIN_BYTES)
                            || (stopped && pendingRaw.size() >= 200)) {
                        long totalBytes = Math.max(readOffset, pendingRaw.size());
                        detectedChannels = detectChannelCount(totalBytes, elapsed);
                        bestChannel = detectedChannels <= 1 ? 0
                                : pickBestChannelIndex(pendingRaw.toByteArray(), detectedChannels);
                        cachedChannels = detectedChannels;
                        cachedBestChannel = bestChannel;
                        cacheVerified = true;
                        long bps = (totalBytes * 1000L) / Math.max(150L, elapsed);
                        L.i(logTag + " 流式声道锁定: channels=" + detectedChannels
                                + " bestCh=" + bestChannel + " bps=" + bps);
                    }
                }
            } else if (lockedFromCache && !cacheVerified && firstDataAtMs > 0L) {
                long elapsed = System.currentTimeMillis() - firstDataAtMs;
                if (elapsed >= VERIFY_WINDOW_MS && readOffset >= VERIFY_MIN_BYTES) {
                    int actualCh = detectChannelCount(readOffset, elapsed);
                    if (actualCh != detectedChannels) {
                        L.w(logTag + " 检测到声道变化 " + detectedChannels + " -> " + actualCh + "，自动重校准");
                        detectedChannels = actualCh;
                        bestChannel = (actualCh > 1 && pendingRaw.size() >= actualCh * 2)
                                ? pickBestChannelIndex(pendingRaw.toByteArray(), actualCh) : 0;
                        cachedChannels = actualCh;
                        cachedBestChannel = bestChannel;
                    }
                    cacheVerified = true;
                }
            }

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
                    if (capturedMono != null) capturedMono.write(monoSlice);
                    pendingMono.write(monoSlice);
                }
                while (!aborted.get() && pendingMono.size() >= packetMonoBytes + (stopped ? 0 : 1)) {
                    byte[] all = pendingMono.toByteArray();
                    byte[] pkt = new byte[packetMonoBytes];
                    System.arraycopy(all, 0, pkt, 0, packetMonoBytes);
                    pendingMono.reset();
                    pendingMono.write(all, packetMonoBytes, all.length - packetMonoBytes);
                    consumer.onChunk(pkt);
                }
            }

            if (stopped && !readAny) {
                if (pendingMono.size() > 0) {
                    byte[] tail = pendingMono.toByteArray();
                    pendingMono.reset();
                    consumer.onTail(tail);
                } else {
                    consumer.onTail(new byte[0]);
                }
                break;
            }

            Thread.sleep(stopped ? 20L : 30L);
        }
    }

    static int pickBestChannelIndex(byte[] raw, int channels) {
        if (channels <= 1 || raw == null) return 0;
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

    static byte[] extractSingleChannel(byte[] raw, int frames, int channels, int ch) {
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
}
