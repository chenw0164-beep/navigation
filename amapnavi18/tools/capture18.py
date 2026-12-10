#!/usr/bin/env python3
"""1.8 板抓帧: 先发若干命令, 再 dump 出 PNG.  (协议: 'FB565' + 360*360*2)

用法: python capture18.py out.png "page m" "spd 88"
"""
import sys
import time

import serial

PORT = "COM21"
W = H = 360
NBYTES = W * H * 2
HEADER = b"FB565"

out = sys.argv[1]
cmds = sys.argv[2:]

s = serial.Serial(PORT, 115200, timeout=0.5)
s.dtr = False
s.rts = False
time.sleep(2.8)          # 打开串口会让板子复位, 等它启动完再发命令
s.reset_input_buffer()
s.write(b"\r")
time.sleep(0.4)
for c in cmds:
    s.write(c.encode() + b"\r")
    time.sleep(0.8)
s.reset_input_buffer()
s.write(b"dump\r")

buf = bytearray()
t0 = time.time()
while time.time() - t0 < 120:
    chunk = s.read(8192)
    if chunk:
        buf += chunk
        i = buf.find(HEADER)
        if i >= 0 and len(buf) - i - len(HEADER) >= NBYTES:
            data = bytes(buf[i + len(HEADER): i + len(HEADER) + NBYTES])
            break
else:
    print("timeout, got", len(buf))
    sys.exit(1)
s.close()

from PIL import Image
raw = bytearray(W * H * 3)
for i in range(W * H):
    v = data[2 * i] | (data[2 * i + 1] << 8)
    r = (v >> 11) & 0x1F
    g = (v >> 5) & 0x3F
    b = v & 0x1F
    raw[3 * i] = (r << 3) | (r >> 2)
    raw[3 * i + 1] = (g << 2) | (g >> 4)
    raw[3 * i + 2] = (b << 3) | (b >> 2)
img = Image.frombytes("RGB", (W, H), bytes(raw))
img.save(out)
print("saved", out, len(data), "bytes")
