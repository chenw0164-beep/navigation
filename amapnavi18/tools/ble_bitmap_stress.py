#!/usr/bin/env python3
"""压力测试: 同时推 JSON 快照 + FFE2 文字位图, 看设备会不会重启。

用法: python tools/ble_bitmap_stress.py COM18 60
"""
import asyncio
import json
import struct
import sys
import threading
import time

import serial
from bleak import BleakClient, BleakScanner

PORT = sys.argv[1] if len(sys.argv) > 1 else "COM18"
DUR = float(sys.argv[2]) if len(sys.argv) > 2 else 60.0
UUID_FFE1 = "0000ffe1-0000-1000-8000-00805f9b34fb"
UUID_FFE2 = "0000ffe2-0000-1000-8000-00805f9b34fb"
NAME = "NaviRelay-185"
CHUNK = 480

lines = []
stop = False


def reader(s):
    while not stop:
        try:
            raw = s.readline()
        except Exception:
            break
        if raw:
            t = raw.decode("utf-8", "replace").rstrip()
            if t.strip():
                lines.append(t)


def packet(area_id, x, y, w, h, idx, total, flags, payload):
    hdr = b"NB" + bytes([2, 1, area_id, flags])
    hdr += struct.pack("<HHHH", x, y, w, h)
    hdr += struct.pack("<HH", 0, 0)          # 预留
    hdr += struct.pack("<HHH", idx, total, len(payload))
    assert len(hdr) == 24, len(hdr)
    return hdr + payload


def bitmap_frames(area_id, x, y, w, h, seed):
    bpr = (w + 3) // 4
    total_bytes = bpr * h
    chunks = (total_bytes + CHUNK - 1) // CHUNK
    out = []
    for i in range(chunks):
        off = i * CHUNK
        n = min(CHUNK, total_bytes - off)
        data = bytes(((seed + j) & 0x03) for j in range(n))
        flags = 0x01 if i == chunks - 1 else 0x00
        out.append(packet(area_id, x, y, w, h, i, chunks, flags, data))
    return out


def frame(i):
    return {
        "v": 2, "ts": int(time.time() * 1000), "clock": "19:05",
        "nav": 1, "nav_active": 1, "arrived": 0, "amap_connected": 1,
        "act": 5, "next_m": 200 + (i * 11) % 800, "dist_m": 9000 - i * 3,
        "time_s": 1500, "eta": "19:30", "spd": 40, "tl_s": -1, "tl_status": -1,
        "spd_limit": 60, "spd_limit_d": 120, "cam_n": 3, "cam_d": 150,
        "lane_n": 3, "lane_arrow": [1, 2, 3], "lane_opt": [1, 1, 0], "lane_cur": 1,
        "road": "环莞快速路", "next_road": "南环立交桥",
    }


async def main():
    s = serial.Serial(PORT, 115200, timeout=0.2)
    s.dtr = False
    s.rts = False
    time.sleep(0.5)
    threading.Thread(target=reader, args=(s,), daemon=True).start()
    time.sleep(3)

    dev = await BleakScanner.find_device_by_name(NAME, timeout=20.0)
    if dev is None:
        print("没扫到设备")
        return
    async with BleakClient(dev) as cli:
        print("已连接", dev.address, " mtu=", getattr(cli, "mtu_size", "?"))
        t0 = time.time()
        i = 0
        sent = 0
        while time.time() - t0 < DUR:
            await cli.write_gatt_char(UUID_FFE1,
                                      json.dumps(frame(i), ensure_ascii=False).encode(),
                                      response=False)
            for pkt in bitmap_frames(1 + (i % 3), 20, 100, 320, 22, i):
                await cli.write_gatt_char(UUID_FFE2, pkt, response=False)
                sent += 1
                await asyncio.sleep(0.01)
            i += 1
            await asyncio.sleep(0.4)
        print("帧数 JSON=%d FFE2=%d" % (i, sent))


try:
    asyncio.run(main())
finally:
    stop = True
    time.sleep(0.5)
    boots = [l for l in lines if "====" in l]
    errs = [l for l in lines if any(k in l for k in ("panic", "Guru", "abort", "assert", "FFE2", "too big"))]
    print("--- 重启次数:", len(boots), "---")
    for b in boots[:6]:
        print("  ", b)
    for e in errs[:8]:
        print("  ", e)
