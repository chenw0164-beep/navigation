#!/usr/bin/env python3
"""同一次串口会话内: BLE 推帧 + 分阶段截屏, 复现"导航跳回主页"。

用法: python tools/ble_phase.py COM18
"""
import asyncio
import json
import sys
import threading
import time

import serial
from bleak import BleakClient, BleakScanner
from PIL import Image

PORT = sys.argv[1] if len(sys.argv) > 1 else "COM18"
UUID_FFE1 = "0000ffe1-0000-1000-8000-00805f9b34fb"
NAME = "NaviRelay-185"

W = H = 360
NBYTES = W * H * 2
HEADER = b"FB565"

lock = threading.Lock()
log_lines = []
dump_buf = None
dumping = False
stop = False
ser = None


def reader():
    global dump_buf, dumping
    buf = bytearray()
    while not stop:
        try:
            chunk = ser.read(4096)
        except Exception:
            break
        if not chunk:
            continue
        if dumping:
            buf += chunk
            idx = buf.find(HEADER)
            if idx >= 0 and len(buf) - idx - 5 >= NBYTES:
                dump_buf = bytes(buf[idx + 5: idx + 5 + NBYTES])
                dumping = False
        else:
            # 普通日志: 按行拆
            buf += chunk
            while b"\n" in buf:
                line, buf = buf.split(b"\n", 1)
                t = line.decode("utf-8", "replace").rstrip()
                if t.strip():
                    log_lines.append(t)


def capture(name):
    global dump_buf, dumping
    dump_buf = None
    dumping = True
    ser.write(b"dump\r")
    t0 = time.time()
    while dumping and time.time() - t0 < 60:
        time.sleep(0.1)
    if dump_buf is None:
        print("  [%s] dump 失败" % name)
        return
    img = Image.new("RGB", (W, H))
    px = img.load()
    for y in range(H):
        row = y * W * 2
        for x in range(W):
            v = dump_buf[row + x * 2] | (dump_buf[row + x * 2 + 1] << 8)
            px[x, y] = (((v >> 11) & 0x1F) * 255 // 31,
                        ((v >> 5) & 0x3F) * 255 // 63,
                        (v & 0x1F) * 255 // 31)
    path = "preview/phase_%s.png" % name
    img.save(path)
    print("  截图 ->", path)


def frame(i, nav_active=1, arrived=0):
    return {
        "v": 2, "ts": int(time.time() * 1000), "clock": "18:40",
        "nav": nav_active, "nav_active": nav_active, "arrived": arrived,
        "amap_connected": 1,
        "act": 5 if i % 10 < 4 else 2,
        "next_m": 120 + (i * 7) % 900, "dist_m": 12000 - i * 5,
        "time_s": 1800, "eta": "19:05", "spd": 30 + (i % 20),
        "tl_s": -1, "tl_status": -1, "spd_limit": 80, "spd_limit_d": 300,
        "cam_n": 3, "cam_d": 200 + (i % 300),
        "lane_n": 3, "lane_arrow": [1, 2, 3], "lane_opt": [1, 1, 0], "lane_cur": 1,
        "road": "环莞快速路", "next_road": "南环立交桥",
    }


async def drive(cli, seconds, nav_active=1, arrived=0, period=0.5):
    t0 = time.time()
    i = 0
    while time.time() - t0 < seconds:
        await cli.write_gatt_char(UUID_FFE1,
                                  json.dumps(frame(i, nav_active, arrived), ensure_ascii=False).encode(),
                                  response=False)
        i += 1
        await asyncio.sleep(period)


async def main():
    global ser
    ser = serial.Serial(PORT, 115200, timeout=0.2)
    ser.dtr = False
    ser.rts = False
    time.sleep(0.5)
    th = threading.Thread(target=reader, daemon=True)
    th.start()
    time.sleep(3.0)                    # 等启动完成

    dev = await BleakScanner.find_device_by_name(NAME, timeout=20.0)
    if dev is None:
        print("没扫到设备")
        return
    async with BleakClient(dev) as cli:
        print("已连接", dev.address)
        print("阶段1: 正常导航帧 8s")
        await drive(cli, 8)
        capture("1_nav")

        print("阶段2: nav_active=0 (模拟高德断流) 8s")
        await drive(cli, 8, nav_active=0)
        capture("2_navactive0")

        print("阶段3: arrived=1 一帧 + 继续导航")
        await drive(cli, 0.6, arrived=1)
        await drive(cli, 3)
        capture("3_arrived")

        print("阶段4: 完全停发 10s")
        await asyncio.sleep(10)
        capture("4_silent10s")


try:
    asyncio.run(main())
finally:
    stop = True
    time.sleep(0.3)
    key = [l for l in log_lines if any(k in l for k in ("====", "reset reason", "panic", "Guru", "abort", "link lost", "[BTN]"))]
    print("--- 关键日志 ---")
    for l in key[:15]:
        print(" ", l)
    print("--- 重启次数:", sum(1 for l in log_lines if "====" in l), " v=2 行:", sum(1 for l in log_lines if "v=2" in l))
