package com.r1.devcfg;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 自适应软 VAD（句尾判停观察器）：
 *
 * ★ 实测根因：R1 原厂 InputVadThread 使用硬编码 MINBACKENG = 5,000,000（约 RMS 125+），
 *   而四麦录音文件（saveRecognizerRecording）在安静环境/轻声说话时通常仅 peak=64~124、
 *   200ms winRms=15~27（云端与豆包输入法仍能以 0.99 置信度准确识别）。
 *   原厂 VAD 无法判定起音，于是每次都僵等满 frontSil（5~6s）才结束拾音。
 *
 * 本类在 enterASR() 后增量读取正在写入的 .pcm 文件：
 * - 前 200ms 校准环境底噪 floor（通常 1~3）；
 * - 连续 2 帧（100ms）超过动态起音阈值即判定开始说话；
 * - 说满 >= 200ms 后，连续静音达到用户配置的 backSilMs（默认 800ms）即回调触发 stopASR()；
 * - 全程自适应 1/2/4 声道（按帧长 50ms 跨声道取最大 RMS），不依赖提前锁死声道。
 */
final class SoftVadWatcher {

    interface StopCallback {
        void onSpeechEnd(int noiseFloor, int maxFrameRms, long speechMs, long silenceMs);
    }

    static final int FRAME_MS = 50;
    static final int CALIBRATION_FRAMES = 4; // 200ms
    static final int START_CONFIRM_FRAMES = 2; // 100ms
    static final long MIN_SPEECH_MS = 200L;

    /** 纯 JVM 可测的自适应 VAD 状态机 */
    static final class VadState {
        private final long backSilMs;
        private int framesSeen = 0;
        private double floorSum = 0.0;
        private double floorMin = Double.MAX_VALUE;
        private double noiseFloor = 2.0;
        private boolean calibrated = false;
        private boolean speaking = false;
        private boolean triggered = false;
        private int aboveStartStreak = 0;
        private long speechMs = 0L;
        private long silenceMs = 0L;
        private int maxFrameRms = 0;

        VadState(long backSilMs) {
            this.backSilMs = Math.max(400L, Math.min(5000L, backSilMs));
        }

        boolean feedFrame(int frameRms, int frameMs) {
            if (triggered) return false;
            framesSeen++;
            if (frameRms > maxFrameRms) maxFrameRms = frameRms;

            if (!calibrated) {
                // 避免一开始就抢说话污染底噪：同时记录均值与最小值，取较低者作为初始底噪
                floorSum += frameRms;
                if (frameRms < floorMin) floorMin = frameRms;
                if (framesSeen >= CALIBRATION_FRAMES) {
                    double avg = floorSum / framesSeen;
                    double est = Math.min(avg, floorMin * 1.5 + 1.0);
                    noiseFloor = clampFloor(est);
                    calibrated = true;
                    // 若校准窗口尾部用户已开口，直接参与起音计数
                    if (frameRms >= startThreshold()) {
                        aboveStartStreak = 1;
                    }
                }
                return false;
            }

            double startTh = startThreshold();
            double endTh = endThreshold();

            if (!speaking) {
                if (frameRms >= startTh) {
                    aboveStartStreak++;
                    if (aboveStartStreak >= START_CONFIRM_FRAMES) {
                        speaking = true;
                        speechMs = (long) aboveStartStreak * frameMs;
                        silenceMs = 0L;
                    }
                } else {
                    aboveStartStreak = 0;
                    // 未开口阶段缓慢跟踪环境底噪
                    noiseFloor = clampFloor(noiseFloor * 0.85 + frameRms * 0.15);
                }
                return false;
            }

            if (frameRms >= endTh) {
                speechMs += frameMs;
                silenceMs = 0L;
                return false;
            }

            silenceMs += frameMs;
            if (speechMs >= MIN_SPEECH_MS && silenceMs >= backSilMs) {
                triggered = true;
                return true;
            }
            return false;
        }

        double startThreshold() {
            return Math.max(noiseFloor * 2.4, Math.max(noiseFloor + 5.0, 8.0));
        }

        double endThreshold() {
            return Math.max(noiseFloor * 1.6, Math.max(noiseFloor + 3.0, 5.5));
        }

        int noiseFloorInt() { return (int) Math.round(noiseFloor); }
        int maxFrameRms() { return maxFrameRms; }
        long speechMs() { return speechMs; }
        long silenceMs() { return silenceMs; }
        boolean isSpeaking() { return speaking; }

        private static double clampFloor(double f) {
            if (f < 1.0) return 1.0;
            if (f > 120.0) return 120.0;
            return f;
        }
    }

    private SoftVadWatcher() { }

    static AtomicBoolean start(
            final File recordDir,
            final Map<String, Long> preSnapshot,
            final long startMs,
            final long backSilMs,
            final StopCallback callback) {
        final AtomicBoolean abort = new AtomicBoolean(false);
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                runLoop(recordDir, preSnapshot, startMs, backSilMs, abort, callback);
            }
        }, "R1-SoftVAD");
        t.setDaemon(true);
        t.start();
        return abort;
    }

    private static void runLoop(
            File recordDir,
            Map<String, Long> preSnapshot,
            long startMs,
            long backSilMs,
            AtomicBoolean abort,
            StopCallback callback) {
        File active = null;
        RandomAccessFile raf = null;
        long readOffset = 0L;
        long firstDataAtMs = 0L;
        int channels = 0;
        byte[] readBuf = new byte[16384];
        byte[] pending = new byte[0];
        VadState state = new VadState(backSilMs);
        long deadlineMs = startMs + 32000L;

        try {
            while (!abort.get() && System.currentTimeMillis() < deadlineMs) {
                if (active == null) {
                    active = LivePcmTailer.findGrowingPcmFile(recordDir, preSnapshot, startMs);
                }
                if (active != null && active.exists()) {
                    long len = active.length();
                    if (len < readOffset) {
                        closeQuiet(raf);
                        raf = null;
                        readOffset = 0L;
                        pending = new byte[0];
                    }
                    if (len > readOffset) {
                        if (raf == null) {
                            raf = new RandomAccessFile(active, "r");
                        }
                        raf.seek(readOffset);
                        int want = (int) Math.min(readBuf.length, len - readOffset);
                        int got = raf.read(readBuf, 0, want);
                        if (got > 0) {
                            if (firstDataAtMs == 0L) firstDataAtMs = System.currentTimeMillis();
                            readOffset += got;
                            byte[] merged = new byte[pending.length + got];
                            if (pending.length > 0) {
                                System.arraycopy(pending, 0, merged, 0, pending.length);
                            }
                            System.arraycopy(readBuf, 0, merged, pending.length, got);
                            pending = merged;
                        }
                    }
                }

                if (channels == 0 && pending.length > 0) {
                    int cached = LivePcmTailer.cachedChannels();
                    if (cached == 1 || cached == 2 || cached == 4) {
                        channels = cached;
                    } else if (firstDataAtMs > 0L) {
                        long elapsed = System.currentTimeMillis() - firstDataAtMs;
                        if (elapsed >= 160L && readOffset >= 4800L) {
                            channels = LivePcmTailer.detectChannelCount(readOffset, elapsed);
                        } else if (readOffset >= 16000L) {
                            // 回落 2 声道（R1 原厂默认 saveRecognizerRecording = 2ch 16kHz 16-bit）
                            channels = 2;
                        }
                    }
                }

                if (channels > 0) {
                    int frameBytes = channels * 2;
                    int sliceFrames = (16000 * FRAME_MS) / 1000; // 800 frames = 50ms
                    int sliceBytes = sliceFrames * frameBytes;
                    int off = 0;
                    while (!abort.get() && pending.length - off >= sliceBytes) {
                        int rms = maxChannelRms(pending, off, sliceFrames, channels);
                        if (state.feedFrame(rms, FRAME_MS)) {
                            abort.set(true);
                            if (callback != null) {
                                callback.onSpeechEnd(
                                        state.noiseFloorInt(),
                                        state.maxFrameRms(),
                                        state.speechMs(),
                                        state.silenceMs());
                            }
                            return;
                        }
                        off += sliceBytes;
                    }
                    if (off > 0) {
                        int rem = pending.length - off;
                        if (rem > 0) {
                            byte[] next = new byte[rem];
                            System.arraycopy(pending, off, next, 0, rem);
                            pending = next;
                        } else {
                            pending = new byte[0];
                        }
                    }
                }

                Thread.sleep(20L);
            }
        } catch (InterruptedException ignore) {
        } catch (Throwable t) {
            L.w("[vad] SoftVAD 异常: " + t.getMessage());
        } finally {
            closeQuiet(raf);
        }
    }

    static int maxChannelRms(byte[] buf, int offset, int frames, int channels) {
        int frameBytes = channels * 2;
        int best = 0;
        int step = frames > 200 ? 2 : 1;
        for (int ch = 0; ch < channels; ch++) {
            double sumSq = 0.0;
            int cnt = 0;
            for (int i = 0; i < frames; i += step) {
                int idx = offset + i * frameBytes + ch * 2;
                int lo = buf[idx] & 0xFF;
                int hi = buf[idx + 1];
                short s = (short) ((hi << 8) | lo);
                sumSq += (double) s * (double) s;
                cnt++;
            }
            if (cnt > 0) {
                int r = (int) Math.sqrt(sumSq / cnt);
                if (r > best) best = r;
            }
        }
        return best;
    }

    private static void closeQuiet(RandomAccessFile raf) {
        if (raf != null) {
            try { raf.close(); } catch (Throwable ignore) { }
        }
    }
}
