#!/usr/bin/env python3
"""从 chinaroadlines/<province>.bin 裁剪出指定经纬度范围的路网子集。

输出文件格式与 1.75 寸原厂完全一致（sparse 变体），固件读取代码不用改：
  header : 10 x uint32   [0..2] float lon0/lat0/m/tile, [3] cols, [4] rows,
                         [5] 保留的 tile 数 (sparse = 索引项数), [6] max points
  index  : N 对 {uint32 tile_id, uint32 offset}，按 tile_id 升序
  data   : 每个 tile 若干 12 字节路段 {int16 x1,y1,x2,y2,uint32 0}

用法:
  python make_map.py --out map.bin                       # 默认东莞全市
  python make_map.py --bbox 22.85,23.20,113.55,114.15
  python make_map.py --bbox ... --src "F:/1.85地图文件/chinaroadlines/guangdong.bin"
"""
import argparse
import bisect
import math
import os
import struct
import sys

DEFAULT_SRC = r"F:\1.85地图文件\chinaroadlines\guangdong.bin"
DEFAULT_BBOX = (22.85, 23.20, 113.55, 114.15)   # 东莞全市


def read_header(path):
    with open(path, "rb") as f:
        hdr = f.read(40)
    lon0, lat0, mtile = struct.unpack("<3f", hdr[:12])
    cols, rows, count, maxpts = struct.unpack("<4I", hdr[12:28])
    return dict(lon0=lon0, lat0=lat0, mtile=mtile, cols=cols,
                rows=rows, count=count, maxpts=maxpts)


def load_index(path, info):
    with open(path, "rb") as f:
        f.seek(40)
        raw = f.read(info["count"] * 8)
    vals = struct.unpack("<%dI" % (info["count"] * 2), raw)
    ent = {}
    for i in range(info["count"]):
        ent[vals[2 * i]] = vals[2 * i + 1]
    return ent


def tile_id_of(lat, lon, info):
    mlat = 111320.0
    mlon = 111320.0 * math.cos(math.radians(info["lat0"]))
    col = int((lon - info["lon0"]) * mlon // info["mtile"])
    row = int((lat - info["lat0"]) * mlat // info["mtile"])
    return row * info["cols"] + col, col, row


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--src", default=DEFAULT_SRC)
    ap.add_argument("--out", default="map.bin")
    ap.add_argument("--bbox", default=",".join(str(v) for v in DEFAULT_BBOX),
                    help="lat_min,lat_max,lon_min,lon_max")
    ap.add_argument("--step", type=float, default=0.005, help="采样步长(度), 默认 0.005≈550m")
    args = ap.parse_args()

    lat1, lat2, lon1, lon2 = (float(v) for v in args.bbox.split(","))
    info = read_header(args.src)
    ent = load_index(args.src, info)
    fsize = os.path.getsize(args.src)
    data_start = 40 + info["count"] * 8
    data_size = fsize - data_start
    soff = sorted(ent.values())

    def payload_len(tid):
        o = ent[tid]
        i = bisect.bisect_right(soff, o)
        return (soff[i] if i < len(soff) else data_size) - o

    # 采样命中范围内的 tile
    hit = set()
    lat = lat1
    while lat <= lat2:
        lon = lon1
        while lon <= lon2:
            tid, _, _ = tile_id_of(lat, lon, info)
            if tid in ent:
                hit.add(tid)
            lon += args.step
        lat += args.step

    # 按 tile_id 升序写出，偏移在数据区内连续排布
    ids = sorted(hit)
    with open(args.src, "rb") as f, open(args.out, "wb") as out:
        out.write(struct.pack("<3f", info["lon0"], info["lat0"], info["mtile"]))
        out.write(struct.pack("<4I", info["cols"], info["rows"], len(ids), info["maxpts"]))
        out.write(b"\x00" * 12)                      # reserved[3]
        offset = 0
        index = []
        blobs = []
        for tid in ids:
            n = payload_len(tid)
            if n <= 0 or n % 12:
                continue
            f.seek(data_start + ent[tid])
            blob = f.read(n)
            index.append((tid, offset))
            blobs.append(blob)
            offset += n
        for tid, off in index:
            out.write(struct.pack("<2I", tid, off))
        for blob in blobs:
            out.write(blob)

    segs = sum(len(b) // 12 for b in blobs)
    print("tiles=%d  segments=%d  size=%.2f MB -> %s"
          % (len(blobs), segs, os.path.getsize(args.out) / 1048576, args.out))


if __name__ == "__main__":
    sys.exit(main())
