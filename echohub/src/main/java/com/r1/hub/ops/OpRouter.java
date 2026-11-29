package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.ws.WsSession;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * op 路由。
 *
 * 三级降级路径（与小智 WebSrv 一致）：
 *   ① 本地 handler（播放/屏幕/外设）—— 零跨进程
 *   ② 总线 handler（需要 EasyPlayer 内部状态的）
 *   ③ 转发到 device 的 127.0.0.1:18080（配置类，低频）
 *
 * 注册顺序即优先级；任何一级返回 null 就落到下一级。
 */
public final class OpRouter {

    /** 单个 op 的处理器 */
    public interface Handler {
        /** 返回响应 JSON；返回 null 表示"我不处理，交给下一级" */
        JSONObject handle(String op, JSONObject args) throws Exception;
    }

    /** 精确 op → handler */
    private final Map<String, Handler> exact = new HashMap<String, Handler>();
    /** 前缀 → handler（用于 player.* / screen.* 这类成组 op） */
    private final List<PrefixRoute> prefixes = new ArrayList<PrefixRoute>();

    /** 转发器：认不出的 op 全交给它（DevProxy） */
    private Handler fallback;

    private static final class PrefixRoute {
        final String prefix;
        final Handler handler;
        PrefixRoute(String p, Handler h) { prefix = p; handler = h; }
    }

    public OpRouter register(String op, Handler h) {
        exact.put(op, h);
        return this;
    }

    public OpRouter registerPrefix(String prefix, Handler h) {
        prefixes.add(new PrefixRoute(prefix, h));
        return this;
    }

    public OpRouter setFallback(Handler h) {
        fallback = h;
        return this;
    }

    /** 已在注册表里的 op 名（供 ui.info 上报能力位） */
    public List<String> ops() {
        List<String> r = new ArrayList<String>(exact.keySet());
        java.util.Collections.sort(r);
        return r;
    }

    /**
     * 入口：解析并分发，永远返回一个响应（不抛异常到传输层）。
     */
    public JSONObject dispatch(String rawText) {
        String id = "";
        String op = "";
        try {
            JSONObject req = new JSONObject(rawText);
            id = req.optString("id", "");
            op = req.optString("op", "");

            // 兼容：老格式 {"type":"get_info"} 也当 op 处理
            if (op.isEmpty()) {
                String t = req.optString("type", "");
                if (!t.isEmpty()) op = t;
            }
            if (op.isEmpty()) return J.err(id, "E_NO_OP");

            JSONObject args = J.args(req);
            JSONObject resp = route(op, args);
            if (resp == null) return J.err(id, "E_UNKNOWN_OP", "未实现的 op: " + op);

            // handler 返回的 resp 里可能没带 id，这里统一补上
            J.put(resp, "id", id);
            return resp;
        } catch (org.json.JSONException je) {
            L.w("JSON 解析失败: " + rawText);
            return J.err(id, "E_BAD_JSON");
        } catch (Throwable t) {
            L.e("op 执行异常 op=" + op, t);
            return J.err(id, "E_INTERNAL", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    private JSONObject route(String op, JSONObject args) throws Exception {
        // ① 精确匹配
        Handler h = exact.get(op);
        if (h != null) {
            JSONObject r = h.handle(op, args);
            if (r != null) return r;
        }
        // ② 前缀匹配（长的优先，便于 player.volume.* 压过 player.*）
        PrefixRoute best = null;
        for (int i = 0; i < prefixes.size(); i++) {
            PrefixRoute pr = prefixes.get(i);
            if (op.startsWith(pr.prefix)) {
                if (best == null || pr.prefix.length() > best.prefix.length()) best = pr;
            }
        }
        if (best != null) {
            JSONObject r = best.handler.handle(op, args);
            if (r != null) return r;
        }
        // ③ 兜底转发
        if (fallback != null) {
            JSONObject r = fallback.handle(op, args);
            if (r != null) return r;
        }
        return null;
    }

    /** 便捷包装：成功 */
    public static JSONObject ok() {
        return J.ok("");
    }

    public static JSONObject ok(JSONObject data) {
        return J.ok("", data);
    }
}
