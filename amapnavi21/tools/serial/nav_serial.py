#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Navigation 串口小工具 (COM5 = 2.1 寸板)

用法:
  python nav_serial.py send  page m          # 发命令, 不复位 (dtr/rts 保持 false)
  python nav_serial.py watch 8               # 监听 8 秒
  python nav_serial.py dump  fb.raw          # 逐行 base64 抓整帧 (480x480 RGB565LE)
  python nav_serial.py png   fb.raw fb.png   # raw -> PNG (纯 python, 无需 PIL)
"""
import sys, time, os, base64, zlib, struct, binascii
import serial

PORT = os.environ.get("AMAP_PORT", "COM5")
SLOW = 115200
FAST = 921600
W = H = 480
FRAME = W * H * 2


def open_port(baud=SLOW):
    s = serial.Serial()
    s.port = PORT
    s.baudrate = baud
    s.timeout = 0.3
    # 必须在 open 之前压住, 否则 DTR 会把 GPIO0 拉低进下载模式
    s.dtr = False
    s.rts = False
    s.open()
    time.sleep(0.25)
    s.reset_input_buffer()
    return s


def cmd_send(cmd):
    s = open_port()
    s.write((cmd + "\n").encode())
    s.flush()
    time.sleep(0.9)
    out = s.read(4000).decode("utf-8", "replace")
    s.close()
    for line in out.splitlines():
        if line.strip().startswith("[") or "=" in line:
            print(line.rstrip())


def cmd_watch(secs):
    s = open_port()
    t0 = time.time()
    while time.time() - t0 < secs:
        d = s.read(4096)
        if d:
            sys.stdout.write(d.decode("utf-8", "replace"))
            sys.stdout.flush()
    s.close()


def cmd_dump(path):
    s = open_port(SLOW)
    s.write(b"dump\n")
    s.flush()

    # 先确认固件已经切到 921600 (看到 "[DUMP] 切 921600" 为止), 再切主机端口
    t0 = time.time()
    got = b""
    while time.time() - t0 < 2.0:
        d = s.read(256)
        if d:
            got += d
            if b"921600" in got:
                break
    time.sleep(0.2)
    s.baudrate = FAST
    time.sleep(0.15)
    s.write(b"A")           # 主机 ACK
    s.flush()

    rows = {}
    buf = bytearray()
    t0 = time.time()
    while time.time() - t0 < 45 and len(rows) < H:
        n = s.in_waiting
        d = s.read(n if n > 0 else 1)
        if not d:
            continue
        buf += d
        while True:
            nl = buf.find(b"\n")
            if nl < 0:
                break
            line = bytes(buf[:nl]).strip()
            del buf[:nl + 1]
            if not line.startswith(b"R") or b":" not in line:
                continue
            try:
                idx, b64 = line[1:].split(b":", 1)
                rows[int(idx)] = base64.b64decode(b64 + b"=" * (-len(b64) % 4))
            except Exception:
                pass
    s.close()

    frame = bytearray(FRAME)
    got = 0
    for r, data in rows.items():
        n = min(len(data), W * 2)
        frame[r * W * 2: r * W * 2 + n] = data[:n]
        got += 1
    with open(path, "wb") as f:
        f.write(frame)
    print("rows=%d/%d bytes=%d elapsed=%.1fs -> %s" % (got, H, len(frame), time.time() - t0, path))


def cmd_png(raw_path, png_path):
    raw = open(raw_path, "rb").read()
    assert len(raw) == FRAME, "raw 大小不对: %d" % len(raw)
    rows = bytearray()
    for y in range(H):
        rows.append(0)                      # filter type 0
        line = raw[y * W * 2:(y + 1) * W * 2]
        rgb = bytearray(W * 3)
        for x in range(W):
            v = line[2 * x] | (line[2 * x + 1] << 8)     # RGB565LE
            r = (v >> 11) & 0x1F
            g = (v >> 5) & 0x3F
            b = v & 0x1F
            rgb[3 * x] = (r * 255 + 15) // 31
            rgb[3 * x + 1] = (g * 255 + 31) // 63
            rgb[3 * x + 2] = (b * 255 + 15) // 31
        rows += rgb

    def chunk(tag, data):
        return (struct.pack(">I", len(data)) + tag + data +
                struct.pack(">I", binascii.crc32(tag + data) & 0xFFFFFFFF))

    png = b"\x89PNG\r\n\x1a\n"
    png += chunk(b"IHDR", struct.pack(">IIBBBBB", W, H, 8, 2, 0, 0, 0))
    png += chunk(b"IDAT", zlib.compress(bytes(rows), 6))
    png += chunk(b"IEND", b"")
    open(png_path, "wb").write(png)
    print("PNG:", png_path)


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(0)
    op = sys.argv[1]
    if op == "send":
        cmd_send(" ".join(sys.argv[2:]))
    elif op == "watch":
        cmd_watch(float(sys.argv[2]) if len(sys.argv) > 2 else 8)
    elif op == "dump":
        cmd_dump(sys.argv[2] if len(sys.argv) > 2 else "fb.raw")
    elif op == "png":
        cmd_png(sys.argv[2], sys.argv[3])
    else:
        print(__doc__)
