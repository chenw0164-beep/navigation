#!/usr/bin/env python3
"""持续读取 COM 口并写入日志文件, 供后台监控用。"""
import sys, time, serial

port = sys.argv[1] if len(sys.argv) > 1 else 'COM18'
out = sys.argv[2] if len(sys.argv) > 2 else 'monitor.log'
dur = float(sys.argv[3]) if len(sys.argv) > 3 else 900.0

s = serial.Serial(port, 115200, timeout=1)
f = open(out, 'w', encoding='utf-8', buffering=1)
t0 = time.time()
while time.time() - t0 < dur:
    data = s.read(4096)
    if data:
        f.write(data.decode('utf-8', 'replace'))
s.close()
f.close()
