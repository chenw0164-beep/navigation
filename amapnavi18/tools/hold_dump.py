#!/usr/bin/env python3
"""常驻抓帧服务: 端口一直开着(避免每次打开串口都复位板子), 看到触发文件就抓一帧。

用法: python hold_dump.py
  触发: echo "page n|out.png" > amapnavi18/docs/.trigger
  (内容格式: 命令|输出png, 命令可以为空)
"""
import os
import time

import serial

PORT = "COM21"
W = H = 360
NBYTES = W * H * 2
HEADER = b"FB565"
TRIG = os.path.join(os.path.dirname(__file__), "..", "docs", ".trigger")

s = serial.Serial(PORT, 115200, timeout=0.5)
s.dtr = False
s.rts = False
time.sleep(0.6)
s.reset_input_buffer()
print("ready, waiting for trigger...", flush=True)

from PIL import Image

while True:
    if not os.path.exists(TRIG):
        time.sleep(0.2)
        continue
    try:
        spec = open(TRIG, "r", encoding="utf-8").read().strip()
        os.remove(TRIG)
    except Exception:
        continue
    cmd, _, out = spec.partition("|")
    out = out.strip() or "capture.png"
    if cmd.strip():
        s.write(cmd.strip().encode() + b"\r")
        time.sleep(0.9)
    s.reset_input_buffer()
    time.sleep(0.2)
    s.write(b"dump\r")

    buf = bytearray()
    t0 = time.time()
    data = None
    while time.time() - t0 < 60:
        chunk = s.read(8192)
        if not chunk:
            continue
        buf += chunk
        i = buf.find(HEADER)
        if i >= 0 and len(buf) - i - len(HEADER) >= NBYTES:
            data = bytes(buf[i + len(HEADER): i + len(HEADER) + NBYTES])
            break
    if data is None:
        print("dump failed", flush=True)
        continue

    raw = bytearray(W * H * 3)
    for i in range(W * H):
        v = data[2 * i] | (data[2 * i + 1] << 8)
        r = (v >> 11) & 0x1F
        g = (v >> 5) & 0x3F
        b = v & 0x1F
        raw[3 * i] = (r << 3) | (r >> 2)
        raw[3 * i + 1] = (g << 2) | (g >> 4)
        raw[3 * i + 2] = (b << 3) | (b >> 2)
    Image.frombytes("RGB", (W, H), bytes(raw)).save(out)
    print("saved", out, flush=True)
