#!/usr/bin/env python3
"""从 ESP32 帧缓冲 dump 出 PNG (协议: 'FB565' + 360*360*2 字节 RGB565 小端)。

用法:
  python tools/fb_dump.py COM18 preview/glyph.png glyph
      glyph: 先执行的字幕自检命令 (空字符串表示不执行, 直接 dump 当前画面)
"""
import sys
import time

import serial

PORT = sys.argv[1] if len(sys.argv) > 1 else "COM18"
OUT = sys.argv[2] if len(sys.argv) > 2 else "preview/dump.png"
PRE = sys.argv[3] if len(sys.argv) > 3 else ""

W = H = 360
NBYTES = W * H * 2
HEADER = b"FB565"


def main():
    s = serial.Serial(PORT, 115200, timeout=0.5)
    s.dtr = False          # 关键: DTR 拉低电平会把 GPIO0 拉低(=BOOT 按住)
    s.rts = False
    time.sleep(0.4)
    s.reset_input_buffer()
    if PRE:
        s.write(PRE.encode() + b"\r")
        time.sleep(1.2)
    s.write(b"dump\r")

    buf = bytearray()
    t0 = time.time()
    while time.time() - t0 < 90:
        chunk = s.read(8192)
        if chunk:
            buf += chunk
            idx = buf.find(HEADER)
            if idx >= 0 and len(buf) - idx - len(HEADER) >= NBYTES:
                break
    s.close()

    idx = buf.find(HEADER)
    if idx < 0:
        print("没收到 FB565 头, 收到 %d 字节" % len(buf))
        return 1
    payload = bytes(buf[idx + len(HEADER): idx + len(HEADER) + NBYTES])
    if len(payload) < NBYTES:
        print("数据不足: %d / %d" % (len(payload), NBYTES))
        return 1

    from PIL import Image

    img = Image.new("RGB", (W, H))
    px = img.load()
    for y in range(H):
        row = y * W * 2
        for x in range(W):
            v = payload[row + x * 2] | (payload[row + x * 2 + 1] << 8)
            r = (v >> 11) & 0x1F
            g = (v >> 5) & 0x3F
            b = v & 0x1F
            px[x, y] = (r * 255 // 31, g * 255 // 63, b * 255 // 31)
    img.save(OUT)
    print("saved", OUT, len(payload), "bytes")
    return 0


if __name__ == "__main__":
    sys.exit(main())
