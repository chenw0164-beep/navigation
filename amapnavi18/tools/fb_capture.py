#!/usr/bin/env python3
"""同一次串口会话里: 等启动 -> 执行若干命令 -> dump 帧缓冲 -> 存 PNG。

关键: pyserial 打开端口会拉 DTR/RTS, 触发 ESP32 自动复位, 所以
"先开端口发 pos/road, 再关掉重开去 dump" 会把状态全清掉。
用法: python tools/fb_capture.py COM18 out.png "pos 23.0207 113.7518 45" road
"""
import sys
import time

import serial

PORT = sys.argv[1] if len(sys.argv) > 1 else "COM18"
OUT = sys.argv[2] if len(sys.argv) > 2 else "preview/capture.png"
CMDS = sys.argv[3:]

W = H = 360
NBYTES = W * H * 2
HEADER = b"FB565"


def main():
    s = serial.Serial(PORT, 115200, timeout=0.4)
    s.dtr = False          # 关键: DTR 拉低电平会把 GPIO0 拉低(=BOOT 按住)
    s.rts = False
    time.sleep(12.0)                     # 等复位后启动 + 手机 BLE 重连 + 首帧导航数据
    s.reset_input_buffer()
    for c in CMDS:
        s.write(c.encode() + b"\r")
        time.sleep(1.2)
    s.write(b"dump\r")

    buf = bytearray()
    t0 = time.time()
    while time.time() - t0 < 90:
        chunk = s.read(8192)
        if chunk:
            buf += chunk
            idx = buf.find(HEADER)
            if idx >= 0 and len(buf) - idx - 5 >= NBYTES:
                break
    s.close()

    idx = buf.find(HEADER)
    if idx < 0:
        print("没收到 FB565 头, 收到 %d 字节" % len(buf))
        return 1
    payload = bytes(buf[idx + 5: idx + 5 + NBYTES])

    from PIL import Image
    img = Image.new("RGB", (W, H))
    px = img.load()
    for y in range(H):
        row = y * W * 2
        for x in range(W):
            v = payload[row + x * 2] | (payload[row + x * 2 + 1] << 8)
            px[x, y] = (((v >> 11) & 0x1F) * 255 // 31,
                        ((v >> 5) & 0x3F) * 255 // 63,
                        (v & 0x1F) * 255 // 31)
    img.save(OUT)
    print("saved", OUT)
    return 0


if __name__ == "__main__":
    sys.exit(main())
