#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""端到端联调：模拟手机 App 连 ws://<ip>:8080，走 Hub 的 op 信封。

用途：在不装 App 的前提下验证「App ↔ Hub ↔ DeviceCfg」这条链路是否打通。

协议（与 app/R1Client.java 一致）：
    请求：{"id":"s-1","op":"hub.ping","args":{}}
    响应：{"id":"s-1","ok":true,"data":{...}} 或 {"id":"s-1","ok":false,"err":"..."}

用法：
    python tools/probe_hub_ws.py 192.168.1.100
    python tools/probe_hub_ws.py 192.168.1.100 hub.hello cfg.get
"""
import base64
import json
import os
import socket
import struct
import sys


def ws_connect(host, port=8080, timeout=10):
    s = socket.create_connection((host, port), timeout=timeout)
    key = base64.b64encode(os.urandom(16)).decode()
    req = (
        "GET /ws HTTP/1.1\r\n"
        "Host: %s:%d\r\n"
        "Upgrade: websocket\r\n"
        "Connection: Upgrade\r\n"
        "Sec-WebSocket-Key: %s\r\n"
        "Sec-WebSocket-Version: 13\r\n"
        "\r\n" % (host, port, key)
    )
    s.sendall(req.encode())
    buf = b""
    while b"\r\n\r\n" not in buf:
        c = s.recv(1024)
        if not c:
            raise RuntimeError("握手时连接关闭")
        buf += c
    head, _, rest = buf.partition(b"\r\n\r\n")
    status = head.split(b"\r\n")[0].decode("latin1")
    if "101" not in status:
        raise RuntimeError("WebSocket 握手失败: %s\n%s" % (status, head.decode("latin1", "replace")))
    return s, rest


def ws_send(s, text):
    data = text.encode()
    hdr = bytearray([0x81])
    n = len(data)
    if n < 126:
        hdr.append(0x80 | n)
    elif n < 65536:
        hdr.append(0x80 | 126)
        hdr += struct.pack(">H", n)
    else:
        hdr.append(0x80 | 127)
        hdr += struct.pack(">Q", n)
    mask = os.urandom(4)
    hdr += mask
    masked = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
    s.sendall(bytes(hdr) + masked)


def _recv_exact(s, n, buf):
    while len(buf) < n:
        c = s.recv(4096)
        if not c:
            raise RuntimeError("连接关闭")
        buf += c
    return buf[:n], buf[n:]


def ws_recv(s, buf=b"", timeout=10):
    s.settimeout(timeout)
    hdr, buf = _recv_exact(s, 2, buf)
    opcode = hdr[0] & 0x0F
    length = hdr[1] & 0x7F
    if length == 126:
        ext, buf = _recv_exact(s, 2, buf)
        length = struct.unpack(">H", ext)[0]
    elif length == 127:
        ext, buf = _recv_exact(s, 8, buf)
        length = struct.unpack(">Q", ext)[0]
    payload, buf = _recv_exact(s, length, buf)
    if opcode == 0x8:
        raise RuntimeError("服务端关闭了连接")
    if opcode == 0x9:  # ping
        return ("__ping__", buf)
    return (payload.decode("utf-8", "replace"), buf)


def call(s, buf, op, args=None, timeout=10):
    req = json.dumps({"id": "p-1", "op": op, "args": args or {}}, ensure_ascii=False)
    ws_send(s, req)
    while True:
        msg, buf = ws_recv(s, buf, timeout)
        if msg == "__ping__":
            continue
        return msg, buf


def main():
    host = sys.argv[1] if len(sys.argv) > 1 else ".".join(["192", "168", "1", "113"])
    ops = sys.argv[2:] or ["hub.hello", "hub.ping", "device.info", "cfg.get"]

    print("连接 ws://%s:8080/ws ..." % host)
    s, buf = ws_connect(host)
    print("✓ WebSocket 已连接\n")

    for op in ops:
        try:
            resp, buf = call(s, buf, op)
            print("--- %s ---" % op)
            try:
                o = json.loads(resp)
                print(json.dumps(o, ensure_ascii=False, indent=2)[:800])
            except Exception:
                print(resp[:500])
            print()
        except Exception as e:
            print("--- %s --- 失败: %s\n" % (op, e))
            break
    s.close()


if __name__ == "__main__":
    main()
