package com.r1.devcfg;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * 微软 Edge 在线语音合成（Edge-TTS）纯 Java 客户端：
 * - 复刻 edge-tts 7.2.8 协议：连接 {@code wss://api.msedgeservices.com/tts/cognitiveservices/websocket/v1}
 * - 支持 Sec-MS-GEC (SHA-256) 签名 + MUID Cookie + 403 响应头 Date 时钟偏差自动校准重试
 * - 直接返回 audio-24khz-48kbitrate-mono-mp3 音频字节，无需 Docker 容器中转
 */
final class EdgeTtsClient {

    static final String HOST = "api.msedgeservices.com";
    static final String WS_PATH = "/tts/cognitiveservices/websocket/v1";
    static final String TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4";
    static final String CHROMIUM_FULL_VERSION = "143.0.3650.75";
    static final String CHROMIUM_MAJOR_VERSION = "143";
    static final String SEC_MS_GEC_VERSION = "1-" + CHROMIUM_FULL_VERSION;
    static final String DEFAULT_VOICE = "zh-CN-XiaoxiaoNeural";

    private static final long WIN_EPOCH_SEC = 11644473600L;
    private static final long TICKS_PER_SECOND = 10_000_000L;
    private static final int MAX_CHUNK_CHARS = 900;

    private static volatile long clockSkewMs = 0L;
    private static final long WS_POOL_TTL_MS = 20000L;
    private static final int WS_POOL_MAX = 2;
    private static final java.util.ArrayDeque<PooledWs> WS_POOL = new java.util.ArrayDeque<PooledWs>();

    private static final class PooledWs {
        final WsClient ws;
        final long returnedAtMs;

        PooledWs(WsClient ws, long returnedAtMs) {
            this.ws = ws;
            this.returnedAtMs = returnedAtMs;
        }
    }

    private EdgeTtsClient() { }

    static byte[] synthesizeTts(String text, String voice, int timeoutMs) throws Exception {
        String cleaned = cleanControlChars(text).trim();
        if (cleaned.isEmpty()) throw new IllegalArgumentException("合成文本为空");
        String ssmlVoice = formatVoiceName(voice);
        List<String> chunks = splitChunks(cleaned, MAX_CHUNK_CHARS);
        ByteArrayOutputStream allAudio = new ByteArrayOutputStream(16384);
        for (int i = 0; i < chunks.size(); i++) {
            byte[] part = synthesizeOneWithSkewRetry(chunks.get(i), ssmlVoice, timeoutMs);
            allAudio.write(part);
        }
        byte[] mp3 = allAudio.toByteArray();
        if (mp3.length < 64) {
            throw new IOException("Edge-TTS 返回音频为空");
        }
        return mp3;
    }

    private static byte[] synthesizeOneWithSkewRetry(String text, String ssmlVoice, int timeoutMs) throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return synthesizeOne(text, ssmlVoice, timeoutMs);
            } catch (WsClient.HttpErrorException he) {
                if (he.statusCode == 403 && he.headers != null) {
                    String dateStr = he.headers.get("date");
                    if (adjustClockSkewFromDate(dateStr)) {
                        return synthesizeOne(text, ssmlVoice, timeoutMs);
                    }
                }
                if (attempt == 0 && isRateLimitStatus(he.statusCode)) {
                    try {
                        Thread.sleep(400L + (System.nanoTime() & 0xFFL));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw he;
                    }
                    continue;
                }
                throw he;
            }
        }
        throw new IOException("Edge-TTS 合成失败");
    }

    static boolean isRateLimitStatus(int statusCode) {
        return statusCode == 429 || statusCode == 503;
    }

    private static void returnOrCloseWs(WsClient ws, boolean reusable) {
        if (ws == null) return;
        if (!reusable) {
            ws.close();
            return;
        }
        long now = System.currentTimeMillis();
        synchronized (WS_POOL) {
            if (WS_POOL.size() < WS_POOL_MAX) {
                WS_POOL.offerFirst(new PooledWs(ws, now));
                return;
            }
        }
        ws.close();
    }

    private static WsClient connectFreshWs(int timeoutMs) throws Exception {
        String connId = WsClient.randomHexLower(16);
        String gec = generateSecMsGec(System.currentTimeMillis() + clockSkewMs);
        String pathAndQuery = WS_PATH
                + "?Ocp-Apim-Subscription-Key=" + TRUSTED_CLIENT_TOKEN
                + "&ConnectionId=" + connId
                + "&Sec-MS-GEC=" + gec
                + "&Sec-MS-GEC-Version=" + SEC_MS_GEC_VERSION;

        Map<String, String> hdr = new LinkedHashMap<String, String>();
        hdr.put("Pragma", "no-cache");
        hdr.put("Cache-Control", "no-cache");
        hdr.put("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold");
        hdr.put("Accept-Language", "en-US,en;q=0.9");
        hdr.put("Cookie", "muid=" + WsClient.randomHexUpper(16) + ";");
        hdr.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                + "(KHTML, like Gecko) Chrome/" + CHROMIUM_MAJOR_VERSION + ".0.0.0 Safari/537.36 "
                + "Edg/" + CHROMIUM_MAJOR_VERSION + ".0.0.0");

        WsClient ws = WsClient.connect(HOST, 443, pathAndQuery, hdr, Math.max(5000, timeoutMs));
        String ts = edgeTimestamp(new Date(System.currentTimeMillis() + clockSkewMs));
        String cmdMsg = "X-Timestamp:" + ts + "\r\n"
                + "Content-Type:application/json; charset=utf-8\r\n"
                + "Path:speech.config\r\n\r\n"
                + "{\"context\":{\"synthesis\":{\"audio\":{\"metadataoptions\":{"
                + "\"sentenceBoundaryEnabled\":\"false\",\"wordBoundaryEnabled\":\"true\""
                + "},\"outputFormat\":\"audio-24khz-48kbitrate-mono-mp3\"}}}}\r\n";
        ws.sendText(cmdMsg);
        return ws;
    }

    private static byte[] synthesizeOne(String text, String ssmlVoice, int timeoutMs) throws Exception {
        for (int pass = 0; pass < 2; pass++) {
            boolean fromPool = false;
            WsClient ws;
            if (pass == 0) {
                long now = System.currentTimeMillis();
                synchronized (WS_POOL) {
                    WsClient popped = null;
                    while (!WS_POOL.isEmpty()) {
                        PooledWs p = WS_POOL.pollFirst();
                        if (now - p.returnedAtMs <= WS_POOL_TTL_MS) {
                            popped = p.ws;
                            fromPool = true;
                            break;
                        }
                        p.ws.close();
                    }
                    ws = popped;
                }
                if (ws == null) {
                    ws = connectFreshWs(timeoutMs);
                } else {
                    ws.setSoTimeout(Math.max(5000, timeoutMs));
                }
            } else {
                ws = connectFreshWs(timeoutMs);
            }
            boolean turnDone = false;
            try {
                String ts = edgeTimestamp(new Date(System.currentTimeMillis() + clockSkewMs));
                String reqId = WsClient.randomHexLower(16);
                String ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='en-US'>"
                        + "<voice name='" + escapeXml(ssmlVoice) + "'>"
                        + "<prosody pitch='+0Hz' rate='+0%' volume='+0%'>"
                        + escapeXml(text)
                        + "</prosody></voice></speak>";
                String ssmlMsg = "X-RequestId:" + reqId + "\r\n"
                        + "Content-Type:application/ssml+xml\r\n"
                        + "X-Timestamp:" + ts + "Z\r\n"
                        + "Path:ssml\r\n\r\n"
                        + ssml;
                ws.sendText(ssmlMsg);

                ByteArrayOutputStream audioOut = new ByteArrayOutputStream(16384);
                long deadline = System.currentTimeMillis() + Math.max(6000, timeoutMs);
                while (System.currentTimeMillis() < deadline) {
                    WsClient.Frame f = ws.readFrame();
                    if (f == null) break;
                    if (f.opcode == 0x2) {
                        byte[] audioPart = extractAudioFromBinaryFrame(f.data);
                        if (audioPart.length > 0) {
                            audioOut.write(audioPart);
                        }
                    } else if (f.opcode == 0x1) {
                        if (isTurnEndTextFrame(f.text())) {
                            turnDone = true;
                            break;
                        }
                    }
                }
                byte[] mp3 = audioOut.toByteArray();
                if (mp3.length < 64) {
                    if (fromPool && pass == 0) {
                        ws.close();
                        continue;
                    }
                    throw new IOException("Edge-TTS 未返回有效音频");
                }
                returnOrCloseWs(ws, turnDone);
                return mp3;
            } catch (Exception e) {
                ws.close();
                if (fromPool && pass == 0 && !(e instanceof WsClient.HttpErrorException)) {
                    continue;
                }
                throw e;
            }
        }
        throw new IOException("Edge-TTS 合成失败");
    }

    static String generateSecMsGec(long unixTimeMs) throws Exception {
        long unixSec = unixTimeMs / 1000L;
        long ticks = unixSec + WIN_EPOCH_SEC;
        ticks -= (ticks % 300L);
        if (ticks < 0L) ticks = 0L;
        ticks *= TICKS_PER_SECOND;
        String raw = String.valueOf(ticks) + TRUSTED_CLIENT_TOKEN;
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        byte[] digest = sha.digest(raw.getBytes("ASCII"));
        return WsClient.toHexUpper(digest);
    }

    static boolean adjustClockSkewFromDate(String rfc1123Date) {
        if (rfc1123Date == null || rfc1123Date.trim().isEmpty()) return false;
        try {
            SimpleDateFormat fmt = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US);
            fmt.setTimeZone(TimeZone.getTimeZone("GMT"));
            Date parsed = fmt.parse(rfc1123Date.trim());
            if (parsed == null) return false;
            clockSkewMs = parsed.getTime() - System.currentTimeMillis();
            return true;
        } catch (Throwable ignore) {
            return false;
        }
    }

    static String formatVoiceName(String voice) {
        String v = voice == null ? "" : voice.trim();
        if (v.isEmpty()) v = DEFAULT_VOICE;
        if (v.startsWith("Microsoft Server Speech Text to Speech Voice (")) {
            return v;
        }
        int p1 = v.indexOf('-');
        if (p1 > 0) {
            int p2 = v.indexOf('-', p1 + 1);
            if (p2 > p1 + 1) {
                String lang = v.substring(0, p1);
                String region = v.substring(p1 + 1, p2);
                String rest = v.substring(p2 + 1);
                int p3 = rest.indexOf('-');
                if (p3 > 0) {
                    region = region + "-" + rest.substring(0, p3);
                    rest = rest.substring(p3 + 1);
                }
                if (!rest.isEmpty()) {
                    return "Microsoft Server Speech Text to Speech Voice (" + lang + "-" + region + ", " + rest + ")";
                }
            }
        }
        return "Microsoft Server Speech Text to Speech Voice (zh-CN, XiaoxiaoNeural)";
    }

    static byte[] extractAudioFromBinaryFrame(byte[] payload) {
        if (payload == null || payload.length < 4) return new byte[0];
        int headerLen = ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
        int dataStart = 2 + headerLen;
        if (headerLen <= 0 || dataStart >= payload.length) return new byte[0];
        String hdr = new String(payload, 2, headerLen);
        if (!hdr.contains("Path:audio")) return new byte[0];
        if (!hdr.contains("audio/mpeg")) return new byte[0];
        byte[] out = new byte[payload.length - dataStart];
        System.arraycopy(payload, dataStart, out, 0, out.length);
        return out;
    }

    static boolean isTurnEndTextFrame(String text) {
        return text != null && text.contains("Path:turn.end");
    }

    static String cleanControlChars(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c <= 8) || (c >= 11 && c <= 12) || (c >= 14 && c <= 31)) {
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    static String escapeXml(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '&') sb.append("&amp;");
            else if (c == '<') sb.append("&lt;");
            else if (c == '>') sb.append("&gt;");
            else if (c == '"') sb.append("&quot;");
            else if (c == '\'') sb.append("&apos;");
            else sb.append(c);
        }
        return sb.toString();
    }

    static List<String> splitChunks(String text, int maxChars) {
        List<String> out = new ArrayList<String>();
        if (text == null || text.isEmpty()) return out;
        int n = text.length();
        int i = 0;
        while (i < n) {
            int end = Math.min(n, i + maxChars);
            if (end < n) {
                int cut = -1;
                for (int k = end; k > i + maxChars / 2; k--) {
                    char ch = text.charAt(k - 1);
                    if (ch == '\n' || ch == '。' || ch == '！' || ch == '？' || ch == '.' || ch == '，' || ch == ' ') {
                        cut = k;
                        break;
                    }
                }
                if (cut > i) end = cut;
            }
            String sub = text.substring(i, end).trim();
            if (!sub.isEmpty()) out.add(sub);
            i = end;
        }
        return out;
    }

    private static String edgeTimestamp(Date d) {
        SimpleDateFormat fmt = new SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("GMT"));
        return fmt.format(d);
    }
}
