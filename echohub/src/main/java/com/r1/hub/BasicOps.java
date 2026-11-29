package com.r1.hub;

import com.r1.hub.http.HubServer;
import com.r1.hub.ops.OpRouter;
import org.json.JSONObject;

/**
 * 基础 op：握手、设备信息、日志、探活。
 *
 * 这一组不碰原厂任何东西，只要 Hub 起来了就一定可用 ——
 * 是排障时唯一能依赖的表面。
 */
public final class BasicOps {

    private BasicOps() { }

    public static void register(OpRouter r) {
        r.register("hub.hello", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                J.put(d, "ver", Hub.VERSION);
                J.put(d, "proto", 1);
                J.put(d, "port", Hub.PORT);
                J.put(d, "ip", HubServer.localIp());
                return J.ok("", d);
            }
        });

        r.register("hub.ping", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return J.ok("");
            }
        });

        r.register("device.info", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                return J.ok("", deviceInfo());
            }
        });

        r.register("log.tail", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                int n = args.optInt("n", 200);
                if (n <= 0) n = 200;
                if (n > 400) n = 400;
                StringBuilder sb = new StringBuilder();
                for (String line : L.tail(n)) {
                    sb.append(mask(line)).append('\n');
                }
                JSONObject d = J.obj();
                J.put(d, "text", sb.toString());
                J.put(d, "lines", n);
                return J.ok("", d);
            }
        });

        r.register("hub.ops", new OpRouter.Handler() {            @Override
            public JSONObject handle(String op, JSONObject args) {
                JSONObject d = J.obj();
                J.put(d, "ops", new org.json.JSONArray(Hub.router().ops()));
                return J.ok("", d);
            }
        });

        /* 类存在性诊断：args.name 可以是逗号分隔的多个类名。
         * 排查"dex 里明明有、运行时却 ClassNotFound"这类多 dex 加载问题用，
         * 顺便把各个类加载器与 dex 路径报出来。 */
        r.register("hub.classCheck", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String names = args.optString("name", "");
                JSONObject d = J.obj();
                org.json.JSONArray res = new org.json.JSONArray();
                String[] arr = names.split(",");
                for (int i = 0; i < arr.length; i++) {
                    String n = arr[i].trim();
                    if (n.length() == 0) continue;
                    JSONObject o = J.obj();
                    J.put(o, "name", n);
                    J.put(o, "found", Boolean.valueOf(com.r1.hub.ref.Ref.has(n)));
                    res.put(o);
                }
                J.put(d, "results", res);
                ClassLoader cl = Hub.class.getClassLoader();
                J.put(d, "loader", cl == null ? "boot" : cl.getClass().getName());
                J.put(d, "loaderDesc", cl == null ? "" : String.valueOf(cl));
                ClassLoader ctx = Thread.currentThread().getContextClassLoader();
                J.put(d, "ctxLoader", ctx == null ? "null" : ctx.getClass().getName());
                J.put(d, "ctxLoaderDesc", ctx == null ? "" : String.valueOf(ctx));
                return J.ok("", d);
            }
        });
    }

    /** 设备信息：能拿多少拿多少，拿不到写 null，不让整个 op 失败 */
    public static JSONObject deviceInfo() {
        JSONObject d = J.obj();
        J.put(d, "hub_ver", Hub.VERSION);
        J.put(d, "ip", HubServer.localIp());
        J.put(d, "port", Hub.PORT);
        J.put(d, "android", android.os.Build.VERSION.RELEASE);
        J.put(d, "sdk", android.os.Build.VERSION.SDK_INT);
        J.put(d, "model", android.os.Build.MODEL);
        J.put(d, "brand", android.os.Build.BRAND);
        J.put(d, "device", android.os.Build.DEVICE);
        J.put(d, "pkg", Hub.packageName());
        try {
            d.put("uptime_s", android.os.SystemClock.elapsedRealtime() / 1000);
        } catch (Throwable ignore) { }
        return d;
    }

    /** 日志脱敏：把常见的 key/token 打码，避免 log.tail 泄露给 WebUI */
    private static String mask(String s) {
        if (s == null) return "";
        return s.replaceAll("(?i)(api[_-]?key|token|cookie|secret|passwd|password)=([^&\\s]{4,})",
                "$1=***");
    }
}
