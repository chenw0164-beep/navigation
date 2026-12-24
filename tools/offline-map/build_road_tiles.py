#!/usr/bin/env python3
"""Build an offline vector road map (ALR1 binary format) for AMAP-LINK Android LiveMap.

Supports:
  - --osm-pbf <file.osm.pbf>     Geofabrik/OSM PBF extract (requires pyosmium)
  - --osm-xml <file.osm>         OSM XML file (pure Python stdlib)
  - --geojson <file.geojson>     WGS-84 GeoJSON LineStrings (pure Python stdlib)
  - --from-amap-bin <map.bin>    Convert existing AMAP-LINK/chinaroadlines tile binary directly

Binary layout (little-endian):
  Header (24 bytes):
    0..3   magic = b"ALR1"
    4..5   uint16 version = 1
    6..7   uint16 flags (bit0: 0=WGS84, 1=GCJ02)
    8..11  uint32 cell_size_e5 (default 2000 = 0.02 deg)
    12..15 uint32 cell_count
    16..19 uint32 segment_count
    20..23 uint32 reserved = 0
  Cell Index (cell_count * 16 bytes, sorted ascending by cell_key):
    uint64 cell_key = ((lat_cell + 1_000_000) << 32) | (lon_cell + 1_000_000)
    uint32 byte_offset (relative to start of records section)
    uint32 segment_count (number of 10-byte segments in this cell)
  Records Section (each segment = 10 bytes):
    int16 dlat1_e5 (relative to cell origin lat_cell * cell_size_e5)
    int16 dlon1_e5 (relative to cell origin lon_cell * cell_size_e5)
    int16 dlat2_e5
    int16 dlon2_e5
    uint8 road_class (0=minor, 1=tertiary, 2=secondary, 3=primary/trunk/motorway)
    uint8 flags (bit0=oneway)
"""
from __future__ import annotations

import argparse
import bisect
import json
import math
import os
import struct
import sys
import xml.etree.ElementTree as ET
from collections import defaultdict
from typing import Dict, List, Optional, Sequence, Tuple

MAGIC = b"ALR1"
VERSION = 1
CELL_BIAS = 1_000_000

HIGHWAY_CLASS = {
    "motorway": 3,
    "motorway_link": 3,
    "trunk": 3,
    "trunk_link": 3,
    "primary": 3,
    "primary_link": 3,
    "secondary": 2,
    "secondary_link": 2,
    "tertiary": 1,
    "tertiary_link": 1,
    "unclassified": 1,
    "residential": 0,
    "living_street": 0,
}


def cell_key(lat_cell: int, lon_cell: int) -> int:
    return ((lat_cell + CELL_BIAS) << 32) | (lon_cell + CELL_BIAS)


def in_bbox(lat: float, lon: float, bbox: Optional[Tuple[float, float, float, float]]) -> bool:
    if bbox is None:
        return True
    return bbox[0] <= lat <= bbox[1] and bbox[2] <= lon <= bbox[3]


def polyline_to_segments(
    pts: Sequence[Tuple[float, float]],
    road_class: int,
    oneway: bool,
    bbox: Optional[Tuple[float, float, float, float]],
) -> List[Tuple[float, float, float, float, int, int]]:
    segs: List[Tuple[float, float, float, float, int, int]] = []
    fl = 1 if oneway else 0
    for i in range(1, len(pts)):
        la1, lo1 = pts[i - 1]
        la2, lo2 = pts[i]
        if bbox is not None and not (in_bbox(la1, lo1, bbox) or in_bbox(la2, lo2, bbox)):
            continue
        if abs(la1 - la2) < 1e-6 and abs(lo1 - lo2) < 1e-6:
            continue
        segs.append((la1, lo1, la2, lo2, road_class, fl))
    return segs


def extract_from_osm_xml(path: str, bbox: Optional[Tuple[float, float, float, float]]) -> List[Tuple[float, float, float, float, int, int]]:
    nodes: Dict[int, Tuple[float, float]] = {}
    segs: List[Tuple[float, float, float, float, int, int]] = []
    tree = ET.parse(path)
    root = tree.getroot()
    for elem in root:
        if elem.tag == "node":
            nodes[int(elem.attrib["id"])] = (float(elem.attrib["lat"]), float(elem.attrib["lon"]))
        elif elem.tag == "way":
            tags = {c.attrib["k"]: c.attrib["v"] for c in elem if c.tag == "tag"}
            hw = tags.get("highway", "")
            if hw not in HIGHWAY_CLASS:
                continue
            pts = [nodes[int(c.attrib["ref"])] for c in elem if c.tag == "nd" and int(c.attrib["ref"]) in nodes]
            oneway = tags.get("oneway", "").lower() in ("yes", "true", "1")
            segs.extend(polyline_to_segments(pts, HIGHWAY_CLASS[hw], oneway, bbox))
    return segs


def extract_from_osm_pbf(path: str, bbox: Optional[Tuple[float, float, float, float]]) -> List[Tuple[float, float, float, float, int, int]]:
    try:
        import osmium  # type: ignore
    except ImportError:
        from osm_pbf_reader import extract_signals_and_ways_from_pbf

        nodes, _, ways = extract_signals_and_ways_from_pbf(
            path, set(HIGHWAY_CLASS.keys()), bbox=bbox, include_all_bbox_ways=True
        )
        segs: List[Tuple[float, float, float, float, int, int]] = []
        for refs, tags in ways:
            hw = tags.get("highway", "")
            if hw not in HIGHWAY_CLASS:
                continue
            pts = [nodes[r] for r in refs if r in nodes]
            if len(pts) < 2:
                continue
            oneway = tags.get("oneway", "").lower() in ("yes", "true", "1")
            segs.extend(polyline_to_segments(pts, HIGHWAY_CLASS[hw], oneway, bbox))
        return segs

    segs: List[Tuple[float, float, float, float, int, int]] = []

    class RoadHandler(osmium.SimpleHandler):
        def way(self, w):
            hw = w.tags.get("highway")
            if hw not in HIGHWAY_CLASS or len(w.nodes) < 2:
                return
            pts = [(n.lat, n.lon) for n in w.nodes if n.location.valid()]
            if len(pts) < 2:
                return
            oneway = w.tags.get("oneway", "").lower() in ("yes", "true", "1")
            segs.extend(polyline_to_segments(pts, HIGHWAY_CLASS[hw], oneway, bbox))

    RoadHandler().apply_file(path, locations=True)
    return segs


def extract_from_geojson(path: str, bbox: Optional[Tuple[float, float, float, float]]) -> List[Tuple[float, float, float, float, int, int]]:
    with open(path, "r", encoding="utf-8") as f:
        gj = json.load(f)
    segs: List[Tuple[float, float, float, float, int, int]] = []
    for feat in gj.get("features", []):
        geom = feat.get("geometry") or {}
        props = feat.get("properties") or {}
        gtype = geom.get("type")
        coords = geom.get("coordinates") or []
        hw = str(props.get("highway", ""))
        if hw in HIGHWAY_CLASS:
            rc = HIGHWAY_CLASS[hw]
        elif props.get("role") == "major":
            rc = 3
        elif props.get("role") == "secondary":
            rc = 2
        else:
            rc = 1
        oneway = str(props.get("oneway", "")).lower() in ("yes", "true", "1")
        if gtype == "LineString" and len(coords) >= 2:
            pts = [(float(c[1]), float(c[0])) for c in coords if len(c) >= 2]
            segs.extend(polyline_to_segments(pts, rc, oneway, bbox))
        elif gtype == "MultiLineString":
            for line in coords:
                pts = [(float(c[1]), float(c[0])) for c in line if len(c) >= 2]
                segs.extend(polyline_to_segments(pts, rc, oneway, bbox))
    return segs


def extract_from_amap_bin(path: str, bbox: Optional[Tuple[float, float, float, float]]) -> List[Tuple[float, float, float, float, int, int]]:
    """Convert an existing AMAP-LINK/chinaroadlines tile binary (40B header + sparse tiles) to segments."""
    with open(path, "rb") as f:
        hdr = f.read(40)
        lon0, lat0, mtile = struct.unpack("<3f", hdr[:12])
        cols, rows, count, _maxpts = struct.unpack("<4I", hdr[12:28])
        raw_idx = f.read(count * 8)
        vals = struct.unpack(f"<{count * 2}I", raw_idx)
        entries = [(vals[2 * i], vals[2 * i + 1]) for i in range(count)]
        data_start = 40 + count * 8
        fsize = os.path.getsize(path)
        data_size = fsize - data_start
        soff = sorted(off for _, off in entries)

        m_per_deg_lat = 111320.0
        m_per_deg_lon = 111320.0 * math.cos(math.radians(lat0))
        m_per_unit = mtile / 4096.0
        segs: List[Tuple[float, float, float, float, int, int]] = []

        for tid, off in entries:
            i = bisect.bisect_right(soff, off)
            nbytes = (soff[i] if i < len(soff) else data_size) - off
            if nbytes <= 0 or nbytes % 12 != 0:
                continue
            col = tid % cols
            row = tid // cols
            ox = col * mtile
            oy = row * mtile
            f.seek(data_start + off)
            blob = f.read(nbytes)
            for pos in range(0, len(blob), 12):
                x1, y1, x2, y2, _ = struct.unpack_from("<hhhhI", blob, pos)
                la1 = lat0 + (oy + y1 * m_per_unit) / m_per_deg_lat
                lo1 = lon0 + (ox + x1 * m_per_unit) / m_per_deg_lon
                la2 = lat0 + (oy + y2 * m_per_unit) / m_per_deg_lat
                lo2 = lon0 + (ox + x2 * m_per_unit) / m_per_deg_lon
                if bbox is not None and not (in_bbox(la1, lo1, bbox) or in_bbox(la2, lo2, bbox)):
                    continue
                segs.append((la1, lo1, la2, lo2, 1, 0))
    return segs


def write_alr1(
    segments: Sequence[Tuple[float, float, float, float, int, int]],
    out_path: str,
    cell_size_e5: int,
    flags: int = 0,
) -> Tuple[int, int]:
    cells: Dict[Tuple[int, int], List[bytes]] = defaultdict(list)
    for la1, lo1, la2, lo2, rc, fl in segments:
        la1_e5 = int(round(la1 * 1e5))
        lo1_e5 = int(round(lo1 * 1e5))
        la2_e5 = int(round(la2 * 1e5))
        lo2_e5 = int(round(lo2 * 1e5))
        mid_la = (la1_e5 + la2_e5) // 2
        mid_lo = (lo1_e5 + lo2_e5) // 2
        lc = math.floor(mid_la / cell_size_e5)
        rc_cell = math.floor(mid_lo / cell_size_e5)
        orig_la = lc * cell_size_e5
        orig_lo = rc_cell * cell_size_e5
        d1a, d1o = la1_e5 - orig_la, lo1_e5 - orig_lo
        d2a, d2o = la2_e5 - orig_la, lo2_e5 - orig_lo
        if any(v < -32768 or v > 32767 for v in (d1a, d1o, d2a, d2o)):
            continue
        cells[(lc, rc_cell)].append(struct.pack("<hhhhBB", d1a, d1o, d2a, d2o, rc & 0xFF, fl & 0xFF))

    sorted_cells = sorted(cells.keys(), key=lambda c: cell_key(c[0], c[1]))
    index_entries: List[Tuple[int, int, int]] = []
    chunks: List[bytes] = []
    offset = 0
    for lc, rc_cell in sorted_cells:
        items = cells[(lc, rc_cell)]
        blob = b"".join(items)
        index_entries.append((cell_key(lc, rc_cell), offset, len(items)))
        chunks.append(blob)
        offset += len(blob)

    total_segs = sum(c for _, _, c in index_entries)
    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    with open(out_path, "wb") as f:
        f.write(struct.pack("<4sHHIIII", MAGIC, VERSION, flags & 0xFFFF, cell_size_e5, len(index_entries), total_segs, 0))
        for ck, off, cnt in index_entries:
            f.write(struct.pack("<QII", ck, off, cnt))
        for ch in chunks:
            f.write(ch)
    return len(index_entries), total_segs


def main() -> int:
    ap = argparse.ArgumentParser(description="Build AMAP-LINK offline vector road map (ALR1).")
    src = ap.add_mutually_exclusive_group(required=True)
    src.add_argument("--osm-pbf", help="Geofabrik/OSM .osm.pbf extract (requires pyosmium)")
    src.add_argument("--osm-xml", help="OSM XML .osm file")
    src.add_argument("--geojson", help="WGS-84 GeoJSON roads FeatureCollection")
    src.add_argument("--from-amap-bin", help="Existing AMAP-LINK / chinaroadlines sparse .bin")
    ap.add_argument("--out", required=True, help="Output .alr1 binary path")
    ap.add_argument("--bbox", help="Optional lat_min,lat_max,lon_min,lon_max filter")
    ap.add_argument("--cell-deg", type=float, default=0.02, help="Spatial index grid cell size in degrees")
    ap.add_argument("--gcj02", action="store_true", help="Mark output coordinates as GCJ-02 (default WGS-84)")
    args = ap.parse_args()

    bbox = None
    if args.bbox:
        parts = [float(x.strip()) for x in args.bbox.split(",")]
        if len(parts) != 4:
            ap.error("--bbox requires 4 floats: lat_min,lat_max,lon_min,lon_max")
        bbox = (parts[0], parts[1], parts[2], parts[3])

    if args.osm_pbf:
        segs = extract_from_osm_pbf(args.osm_pbf, bbox)
    elif args.osm_xml:
        segs = extract_from_osm_xml(args.osm_xml, bbox)
    elif args.geojson:
        segs = extract_from_geojson(args.geojson, bbox)
    else:
        segs = extract_from_amap_bin(args.from_amap_bin, bbox)

    cell_size_e5 = max(500, int(round(args.cell_deg * 1e5)))
    flags = 1 if args.gcj02 else 0
    cells, count = write_alr1(segs, args.out, cell_size_e5, flags)
    print(f"Wrote {args.out}: cells={cells}, segments={count}, bytes={os.path.getsize(args.out)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
