package com.r1.app;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/**
 * 在本机执行 shell 命令。
 *
 * <p>只用于 /system/bin/sh 一次性命令（ps / dumpsys / am / su -c），
 * **不是**给用户敲命令的控制台 —— 那个走 {@link AdbShell} 的常驻通道。
 *
 * <p>为什么两套并存：常驻通道要维护 adb 协议状态，适合"几百条命令连续跑"；
 * 而这里只需要偶尔问一句"netctl 还在吗""su 能用吗"，重连一次更省心。
 */
final class Shell {

    private Shell() { }

    /** 以当前 App 身份执行（等价于 Runtime.exec，但保证 UTF-8 且合并 stderr） */
    static String run(String cmd) {
        return runAs(cmd);
    }

    /** 执行一条命令，返回 stdout + stderr 合并文本；失败返回以 "error: " 开头的串 */
    static String runAs(String cmd) {
        try {
            // ★ 不能用 "sh -c cmd" 拼字符串：命令里带引号时会被二次解析。
            //   直接把 cmd 交给 sh -c 的单个参数最稳。
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", cmd);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            final Process proc = p;
            // 3 秒兜底：必须先于 read() 启动，避免 su 卡在授权弹窗时永久阻塞
            Thread killer = new Thread(new Runnable() {
                @Override public void run() {
                    try { Thread.sleep(3000); } catch (InterruptedException ignore) { return; }
                    try { proc.destroy(); } catch (Throwable ignore) { }
                }
            }, "shell-timeout");
            killer.setDaemon(true);
            killer.start();
            InputStream in = p.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (bos.size() < 262144) bos.write(buf, 0, Math.min(n, 262144 - bos.size()));
            }
            in.close();
            p.waitFor();
            killer.interrupt();
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return "error: " + t;
        }
    }

    /** 单独判定是否能拿到 root（su 存在且 grant 了） */
    static boolean hasRoot() {
        String r = runAs("su -c id");
        return r != null && r.contains("uid=0");
    }
}
