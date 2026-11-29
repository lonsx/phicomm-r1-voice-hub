#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""wscall.py —— 通过 player 的 8080 WebSocket 调用一个 op，打印完整回包。

为什么需要：
    adb forward 在本机多次/长请求后会静默失效（连接能建、数据不回），
    而 curl 又只能测 HTTP。这个脚本每次自己重建转发 + 自建 WS，
    把"连接-握手-调用-收包"放在同一次执行里，避免跨调用的转发失效。

用法：
    python tools/wscall.py auth.qrcode.get '{"app":"netease"}'
    python tools/wscall.py dev.health
    python tools/wscall.py --list            # 列出常用 op
"""
import base64
import json
import os
import socket
import struct
import subprocess
import sys
import time

ADB = r'adb'
DEV = '192.168.1.100:5555'
LPORT = 28081

COMMON = [
    'hub.hello', 'dev.health', 'dev.caps',
    'auth.qrcode.get {"app":"netease"}',
    'auth.qrcode.state {"app":"netease","qrsig":"..."}',
    'auth.docker.qr.get {"app":"netease","url":"http://192.168.1.20:3000"}',
    'cfg.list', 'cfg.get {"name":"sp"}',
]


def ensure_forward():
    subprocess.run([ADB, 'start-server'], capture_output=True)
    subprocess.run([ADB, 'connect', DEV], capture_output=True)
    time.sleep(0.6)
    out = subprocess.run([ADB, 'devices'], capture_output=True, text=True).stdout
    if DEV not in out:
        raise SystemExit('设备未连接：\n' + out)
    subprocess.run([ADB, '-s', DEV, 'forward', '--remove-all'], capture_output=True)
    r = subprocess.run([ADB, '-s', DEV, 'forward',
                        'tcp:%d' % LPORT, 'tcp:8080'], capture_output=True, text=True)
    if r.returncode != 0:
        raise SystemExit('转发失败：' + r.stderr)
    time.sleep(0.4)


class WS:
    def __init__(self, host, port, path='/ws?c=web', timeout=90):
        self.s = socket.create_connection((host, port), timeout=timeout)
        self.s.settimeout(timeout)
        key = base64.b64encode(os.urandom(16)).decode()
        req = ('GET %s HTTP/1.1\r\nHost: %s:%d\r\nUpgrade: websocket\r\n'
               'Connection: Upgrade\r\nSec-WebSocket-Key: %s\r\n'
               'Sec-WebSocket-Version: 13\r\n\r\n' % (path, host, port, key))
        self.s.sendall(req.encode())
        buf = b''
        while b'\r\n\r\n' not in buf:
            d = self.s.recv(4096)
            if not d:
                raise SystemExit('握手被关闭')
            buf += d
        self.head = buf.split(b'\r\n\r\n')[0].decode('utf-8', 'replace')
        self.rest = buf.split(b'\r\n\r\n', 1)[1]

    def send(self, obj):
        d = json.dumps(obj).encode()
        mask = os.urandom(4)
        hdr = bytearray([0x81])
        n = len(d)
        if n < 126:
            hdr.append(0x80 | n)
        elif n < 65536:
            hdr.append(0x80 | 126)
            hdr += struct.pack('>H', n)
        else:
            hdr.append(0x80 | 127)
            hdr += struct.pack('>Q', n)
        hdr += mask
        self.s.sendall(bytes(hdr) + bytes(b ^ mask[i % 4] for i, b in enumerate(d)))

    def _need(self, n):
        while len(self.rest) < n:
            d = self.s.recv(65536)
            if not d:
                raise SystemExit('连接被关闭')
            self.rest += d

    def recv_frame(self):
        self._need(2)
        b0, b1 = self.rest[0], self.rest[1]
        opcode = b0 & 0x0F
        ln = b1 & 0x7F
        off = 2
        if ln == 126:
            self._need(4)
            ln = struct.unpack('>H', self.rest[2:4])[0]
            off = 4
        elif ln == 127:
            self._need(10)
            ln = struct.unpack('>Q', self.rest[2:10])[0]
            off = 10
        self._need(off + ln)
        payload = self.rest[off:off + ln]
        self.rest = self.rest[off + ln:]
        if opcode == 0x8:
            raise SystemExit('服务端关闭连接')
        if opcode == 0x9:      # ping → pong
            self.s.sendall(bytes([0x8A, len(payload)]) + payload)
            return self.recv_frame()
        return payload.decode('utf-8', 'replace')

    def close(self):
        try:
            self.s.close()
        except Exception:
            pass


def main():
    if len(sys.argv) < 2 or sys.argv[1] == '--list':
        print(__doc__)
        print('常用 op：')
        for c in COMMON:
            print('   ', c)
        return 0
    op = sys.argv[1]
    args = {}
    if len(sys.argv) > 2:
        args = json.loads(sys.argv[2])

    ensure_forward()
    ws = WS('127.0.0.1', LPORT)
    print('[握手]', ws.head.splitlines()[0])

    ws.send({'id': 'h', 'op': 'hub.hello'})
    print('[hello]', ws.recv_frame())

    req = {'id': '1', 'op': op, 'args': args}
    print('[调用]', json.dumps(req, ensure_ascii=False))
    ws.send(req)
    t0 = time.time()
    while True:
        raw = ws.recv_frame()
        try:
            msg = json.loads(raw)
        except Exception:
            print('[推送]', raw[:200])
            continue
        # 广播事件没有 id，业务回包带 id
        if msg.get('id') == '1':
            print('[回包 %.2fs] %s' % (time.time() - t0,
                                     json.dumps(msg, ensure_ascii=False)))
            break
        print('[推送]', json.dumps(msg, ensure_ascii=False)[:300])
        if time.time() - t0 > 120:
            print('超时未收到回包')
            break
    ws.close()
    return 0


if __name__ == '__main__':
    sys.exit(main())
