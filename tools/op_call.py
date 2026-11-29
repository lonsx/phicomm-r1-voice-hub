#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""按 id 精确匹配响应的 op 调用器。

probe_hub_ws.py 有个 bug：连接后服务端先推一条 welcome 事件，
它的 call() 把那条事件当成了响应返回，于是后续所有 op 都拿不到结果。
这里改成"跳过所有带 event 字段的消息，按 id 匹配"。

用法：
    python tools/op_call.py <ip> <op> [json-args]

示例：
    python tools/op_call.py 192.168.1.100 voice.speaker.get
    python tools/op_call.py 192.168.1.100 voice.speaker.set '{"speaker":"FEMALE"}'
"""
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from probe_hub_ws import ws_connect, ws_send, ws_recv  # noqa: E402


def call(s, buf, op, args=None, timeout=15):
    req = json.dumps({"id": "c-1", "op": op, "args": args or {}}, ensure_ascii=False)
    ws_send(s, req)
    while True:
        msg, buf = ws_recv(s, buf, timeout)
        if msg == "__ping__":
            continue
        try:
            o = json.loads(msg)
        except Exception:
            continue
        if "event" in o and "id" not in o:
            continue          # 事件推送，跳过
        if o.get("id") in ("c-1", None, ""):
            return o, buf
        # 别的 id 也跳过


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        return 1
    host = sys.argv[1]
    op = sys.argv[2]
    args = json.loads(sys.argv[3]) if len(sys.argv) > 3 else {}
    s, buf = ws_connect(host)
    try:
        o, buf = call(s, buf, op, args)
        print(json.dumps(o, ensure_ascii=False, indent=2))
    finally:
        try:
            s.close()
        except Exception:
            pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
