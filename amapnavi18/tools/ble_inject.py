#!/usr/bin/env python3
"""在桌面模拟手机 App, 通过 BLE 连续推导航帧, 同时抓串口看设备有没有重启。

用法: python tools/ble_inject.py COM18 60
"""
import asyncio
import json
import sys
import threading
import time

import serial
from bleak import BleakClient, BleakScanner

PORT = sys.argv[1] if len(sys.argv) > 1 else "COM18"
DUR = float(sys.argv[2]) if len(sys.argv) > 2 else 60.0

UUID_FFE1 = "0000ffe1-0000-1000-8000-00805f9b34fb"
NAME = "NaviRelay-185"

lines = []
stop = False


def serial_reader():
    s = serial.Serial(PORT, 115200, timeout=0.5)
    s.dtr = False
    s.rts = False
    while not stop:
        try:
            raw = s.readline()
        except Exception:
            break
        if raw:
            t = raw.decode("utf-8", "replace").rstrip()
            if t.strip():
                lines.append((time.time(), t))
    s.close()


def frame(i):
    return {
        "v": 2, "ts": int(time.time() * 1000), "clock": "18:35",
        "nav": 1, "nav_active": 1, "arrived": 0, "amap_connected": 1,
        "act": 5 if i % 10 < 4 else 2,
        "next_m": 120 + (i * 7) % 900,
        "dist_m": 12000 - i * 5,
        "time_s": 1800, "eta": "19:05", "spd": 30 + (i % 20),
        "tl_s": -1, "tl_status": -1,
        "spd_limit": 80, "spd_limit_d": 300,
        "cam_n": 3, "cam_d": 200 + (i % 300),
        "lane_n": 3, "lane_arrow": [1, 2, 3], "lane_opt": [1, 1, 0], "lane_cur": 1,
        "road": "环莞快速路", "next_road": "南环立交桥",
    }


async def main():
    th = threading.Thread(target=serial_reader, daemon=True)
    th.start()

    dev = await BleakScanner.find_device_by_name(NAME, timeout=20.0)
    if dev is None:
        print("没扫描到", NAME)
        return 1
    print("找到", dev.address)

    async with BleakClient(dev) as cli:
        print("已连接, mtu=", getattr(cli, "mtu_size", "?"))
        t0 = time.time()
        i = 0
        while time.time() - t0 < DUR:
            payload = json.dumps(frame(i), ensure_ascii=False)
            await cli.write_gatt_char(UUID_FFE1, payload.encode(), response=False)
            i += 1
            await asyncio.sleep(0.5)
        print("共发送", i, "帧")
    return 0


try:
    asyncio.run(main())
finally:
    stop = True
    time.sleep(0.3)
    banners = [l for _, l in lines if "====" in l or "reset reason" in l or "panic" in l.lower()
               or "guru" in l.lower() or "abort" in l.lower()]
    print("--- 串口关键行 ---")
    for b in banners[:20]:
        print(b)
    print("--- v=2 帧数:", sum(1 for _, l in lines if "v=2" in l), "/ 总行数", len(lines))
    reboots = sum(1 for _, l in lines if "====" in l)
    print(">>> 设备重启次数:", reboots)
