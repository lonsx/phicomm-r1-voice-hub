package com.r1.hub.auth;

import com.r1.hub.J;
import org.json.JSONObject;

/**
 * 路径 A：酷我音乐直登（复用 QQ OAuth {@code pt_3rd_aid=100243533}）。
 */
public final class KuwoDirect {

    private KuwoDirect() { }

    public static JSONObject qrGet() {
        return QqDirect.qrGet("kuwo", QqDirect.AID_KUWO_QQ);
    }

    public static JSONObject qrState(String qrsig) {
        return QqDirect.qrState("kuwo", QqDirect.AID_KUWO_QQ, qrsig);
    }

    public static JSONObject setAccount(String uid, String nick, String cookie) {
        JSONObject d = J.obj();
        J.put(d, "app", "kuwo");
        J.put(d, "uid", uid == null ? "" : uid);
        J.put(d, "nick", nick == null ? "" : nick);
        J.put(d, "cookie", cookie == null ? "" : cookie);
        return d;
    }
}
