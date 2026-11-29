package org.json;

/** 测试用异常（不参与 dex 打包） */
public class JSONException extends Exception {
    public JSONException(String msg) { super(msg); }
    public JSONException(String msg, Throwable cause) { super(msg, cause); }
}
