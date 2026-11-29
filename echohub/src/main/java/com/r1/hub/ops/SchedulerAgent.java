package com.r1.hub.ops;

import com.r1.hub.L;
import org.json.JSONObject;

import java.util.Calendar;

/**
 * 轻量后台定时守护：单线程承载「语音报时」与「每日定时重启」。
 *
 * <ul>
 *   <li>仅起 1 个低频守护线程（每 15 秒醒一次，零轮询负担）</li>
 *   <li>全部配置由 {@link ConfigAgent} 持久化，重启恢复</li>
 *   <li>防重启死循环：自动重启要求系统运行时长 &ge; 120 秒，且同一天只触发一次</li>
 * </ul>
 */
public final class SchedulerAgent {

    private static volatile boolean started = false;
    private static int lastSpokenMinuteKey = -1;
    private static int lastRestartDayKey = -1;

    private SchedulerAgent() { }

    public static synchronized void start() {
        if (started) return;
        started = true;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                while (started) {
                    try {
                        Thread.sleep(15000L);
                        tick(Calendar.getInstance(), uptimeSeconds());
                    } catch (InterruptedException ie) {
                        return;
                    } catch (Throwable t) {
                        L.w("[sched] tick 异常: " + t.getMessage());
                    }
                }
            }
        }, "hub-scheduler");
        t.setDaemon(true);
        t.start();
    }

    static void tick(Calendar cal, long uptimeSec) {
        checkTimeReport(cal);
        checkAutoRestart(cal, uptimeSec);
    }

    private static void checkTimeReport(Calendar cal) {
        if (!ConfigAgent.getBool("voice.timeReport.enabled")) return;
        int min = cal.get(Calendar.MINUTE);
        boolean onHour = ConfigAgent.getBool("voice.timeReport.hour");
        boolean onHalf = ConfigAgent.getBool("voice.timeReport.halfHour");
        if (!((min == 0 && onHour) || (min == 30 && onHalf))) return;

        int h24 = cal.get(Calendar.HOUR_OF_DAY);
        int curMin = h24 * 60 + min;
        int startMin = parseMinutes(ConfigAgent.str("voice.timeReport.startTime", "08:00"), 8 * 60);
        int endMin = parseMinutes(ConfigAgent.str("voice.timeReport.endTime", "22:00"), 22 * 60);
        if (!inWindow(curMin, startMin, endMin)) return;

        int minuteKey = minuteKeyOf(cal);
        if (lastSpokenMinuteKey == minuteKey) return;
        lastSpokenMinuteKey = minuteKey;

        // 休眠状态下不打扰（手动点击试听不受此限制）
        if (VoiceAgent.isDormant()) return;

        boolean h12 = ConfigAgent.getBool("voice.timeReport.time12h");
        String text = formatAnnouncement(h24, min, h12);
        L.i("[sched] 触发语音报时: " + text);
        VoiceAgent.speakText(text);
    }

    private static void checkAutoRestart(Calendar cal, long uptimeSec) {
        if (!ConfigAgent.getBool("device.autoRestart.enabled")) return;
        if (uptimeSec >= 0 && uptimeSec < 120L) return;

        int targetMin = parseMinutes(ConfigAgent.str("device.autoRestart.time", "03:00"), 3 * 60);
        int curMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        if (curMin != targetMin) return;

        int dayKey = cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR);
        if (lastRestartDayKey == dayKey) return;
        lastRestartDayKey = dayKey;

        L.w("[sched] 到达定时重启时间 " + ConfigAgent.str("device.autoRestart.time", "03:00") + "，执行系统重启");
        SysAgent.triggerRebootNow();
    }

    public static String formatAnnouncement(int hour24, int minute, boolean use12h) {
        StringBuilder sb = new StringBuilder("现在是北京时间");
        if (use12h) {
            String period;
            if (hour24 < 6) period = "凌晨";
            else if (hour24 < 12) period = "上午";
            else if (hour24 == 12) period = "中午";
            else if (hour24 < 18) period = "下午";
            else period = "晚上";
            int h12 = hour24 % 12;
            if (h12 == 0) h12 = (hour24 == 0 ? 0 : 12);
            sb.append(period).append(h12).append("点");
        } else {
            sb.append(hour24).append("点");
        }
        if (minute == 0) {
            sb.append("整");
        } else {
            sb.append(minute).append("分");
        }
        return sb.toString();
    }

    static boolean inWindow(int curMin, int startMin, int endMin) {
        if (startMin == endMin) return true;
        if (startMin < endMin) return curMin >= startMin && curMin <= endMin;
        // 跨午夜时段，例如 22:00 ~ 07:00
        return curMin >= startMin || curMin <= endMin;
    }

    static String normalizeHHmm(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        int idx = s.indexOf(':');
        if (idx <= 0 || idx >= s.length() - 1) return null;
        try {
            int h = Integer.parseInt(s.substring(0, idx).trim());
            int m = Integer.parseInt(s.substring(idx + 1).trim());
            if (h < 0 || h > 23 || m < 0 || m > 59) return null;
            return (h < 10 ? "0" : "") + h + ":" + (m < 10 ? "0" : "") + m;
        } catch (Throwable t) {
            return null;
        }
    }

    private static int parseMinutes(String hhmm, int defMin) {
        String norm = normalizeHHmm(hhmm);
        if (norm == null) return defMin;
        int h = Integer.parseInt(norm.substring(0, 2));
        int m = Integer.parseInt(norm.substring(3, 5));
        return h * 60 + m;
    }

    private static int minuteKeyOf(Calendar cal) {
        return cal.get(Calendar.YEAR) * 1000000
                + cal.get(Calendar.DAY_OF_YEAR) * 10000
                + cal.get(Calendar.HOUR_OF_DAY) * 100
                + cal.get(Calendar.MINUTE);
    }

    private static long uptimeSeconds() {
        try {
            Class<?> sc = Class.forName("android.os.SystemClock");
            Object v = sc.getMethod("elapsedRealtime").invoke(null);
            if (v instanceof Number) return ((Number) v).longValue() / 1000L;
        } catch (Throwable ignore) { }
        return -1L;
    }
}
