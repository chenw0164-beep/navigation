#!/usr/bin/env python3
"""往 1.8 板推一帧模拟导航 JSON (BLE), 用于验证 UI. 用法: push_frame18.py [重复秒数]"""
import asyncio
import json
import sys
import time

from bleak import BleakClient, BleakScanner

NAME = "NaviRelay-185"
UUID_FFE1 = "0000ffe1-0000-1000-8000-00805f9b34fb"
DUR = float(sys.argv[1]) if len(sys.argv) > 1 else 6.0


def frame(i):
    return {
        "v": 2, "ts": int(time.time()),
        "clock": time.strftime("%H:%M"),
        "nav_active": 1, "arrived": 0, "arrival_event": 0, "amap_connected": 1,
        "road": "东莞大道", "next_road": "鸿福路",
        "dist_m": 320 - i * 2, "time_s": 180, "eta": "12:40",
        "spd": 56, "next_m": 120,
        "act": 3, "lights": 0, "tl_s": -1, "tl_status": 0,
        "spd_limit": 60, "spd_limit_d": 200,
        "cam_n": 0, "cam_d": -1,
        "lane_n": 2, "lane_arrow": [1, 2], "lane_opt": [0, 0], "lane_rec_dir": 1, "lane_cur": 0,
        "msg": "",
    }


async def main():
    dev = await BleakScanner.find_device_by_name(NAME, timeout=15.0)
    if not dev:
        print("找不到设备", NAME)
        return
    async with BleakClient(dev) as c:
        print("connected", dev.address)
        t0 = time.time()
        i = 0
        while time.time() - t0 < DUR:
            data = json.dumps(frame(i), ensure_ascii=False).encode()
            await c.write_gatt_char(UUID_FFE1, data, response=False)
            i += 1
            await asyncio.sleep(0.4)
        print("sent", i, "frames")


asyncio.run(main())
