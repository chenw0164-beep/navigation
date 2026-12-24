#!/usr/bin/env python3
"""Build an offline OSM traffic-signal approach database (ALS1 binary format).

Reads OpenStreetMap extracts (.osm.pbf via pyosmium, or .osm XML / .geojson via
Python stdlib) and extracts sampled road approaches leading into mapped
`highway=traffic_signals` nodes for AMAP-LINK Android offline matching.

Binary layout (little-endian):
  Header (24 bytes):
    0..3   magic = b"ALS1"
    4..5   uint16 version = 1
    6..7   uint16 flags = 0
    8..11  uint32 cell_size_e5 (default 5000 = 0.05 deg)
    12..15 uint32 cell_count
    16..19 uint32 approach_count
    20..23 uint32 reserved = 0
  Cell Index (cell_count * 16 bytes, sorted ascending by cell_key):
    uint64 cell_key = ((lat_cell + 1_000_000) << 32) | (lon_cell + 1_000_000)
    uint32 byte_offset (relative to start of records section)
    uint32 count (number of approach records in this cell)
  Records Section:
    Per approach:
      int32  signal_lat_e5
      int32  signal_lon_e5
      uint16 bearing_deg       (0..359, direction of travel TOWARD signal)
      uint16 max_dist_m
      uint8  point_count       (2..16)
      uint8  flags             (bit0=oneway, bit1=major_road)
      uint16 reserved = 0
      point_count * 6 bytes:
        int16  dlat_e5         (point_lat_e5 - signal_lat_e5)
        int16  dlon_e5         (point_lon_e5 - signal_lon_e5)
        uint16 dist_to_signal_m
"""
from __future__ import annotations

import argparse
import json
import math
import os
import struct
import sys
import xml.etree.ElementTree as ET
from collections import defaultdict
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

MAGIC = b"ALS1"
VERSION = 1
CELL_BIAS = 1_000_000

DRIVABLE_HIGHWAYS = {
    "motorway",
    "motorway_link",
    "trunk",
    "trunk_link",
    "primary",
    "primary_link",
    "secondary",
    "secondary_link",
    "tertiary",
    "tertiary_link",
    "unclassified",
    "residential",
    "living_street",
    "service",
}
MAJOR_HIGHWAYS = {
    "motorway",
    "motorway_link",
    "trunk",
    "trunk_link",
    "primary",
    "primary_link",
    "secondary",
    "secondary_link",
}


def cell_key(lat_cell: int, lon_cell: int) -> int:
    return ((lat_cell + CELL_BIAS) << 32) | (lon_cell + CELL_BIAS)


def haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    r = 6_371_000.0
    p1 = math.radians(lat1)
    p2 = math.radians(lat2)
    dp = p2 - p1
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp * 0.5) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl * 0.5) ** 2
    return 2.0 * r * math.asin(min(1.0, math.sqrt(a)))


def bearing_deg(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    p1 = math.radians(lat1)
    p2 = math.radians(lat2)
    dl = math.radians(lon2 - lon1)
    y = math.sin(dl) * math.cos(p2)
    x = math.cos(p1) * math.sin(p2) - math.sin(p1) * math.cos(p2) * math.cos(dl)
    return (math.degrees(math.atan2(y, x)) + 360.0) % 360.0


def angular_diff_deg(a: float, b: float) -> float:
    d = (a - b + 180.0) % 360.0 - 180.0
    return abs(d)


def sample_approach(
    polyline_from_signal: Sequence[Tuple[float, float]],
    max_dist_m: float,
    step_m: float,
    max_points: int = 16,
) -> Optional[Tuple[List[Tuple[float, float, int]], int, int]]:
    """Trace backward from the signal node along an incoming road polyline."""
    if len(polyline_from_signal) < 2:
        return None
    sig_lat, sig_lon = polyline_from_signal[0]
    samples: List[Tuple[float, float, int]] = [(sig_lat, sig_lon, 0)]
    cum = 0.0
    next_mark = step_m

    for i in range(1, len(polyline_from_signal)):
        lat0, lon0 = polyline_from_signal[i - 1]
        lat1, lon1 = polyline_from_signal[i]
        seg_len = haversine_m(lat0, lon0, lat1, lon1)
        if seg_len < 0.5:
            continue
        while cum + seg_len >= next_mark and next_mark <= max_dist_m and len(samples) < max_points:
            frac = (next_mark - cum) / seg_len
            slat = lat0 + (lat1 - lat0) * frac
            slon = lon0 + (lon1 - lon0) * frac
            samples.append((slat, slon, int(round(next_mark))))
            next_mark += step_m
        cum += seg_len
        if cum >= max_dist_m or len(samples) >= max_points:
            break

    # Include tail endpoint if road ends before max_dist_m and is meaningful
    if len(samples) < max_points and cum >= 15.0:
        last_dist = samples[-1][2]
        if cum - last_dist >= 8.0 and cum <= max_dist_m:
            tail_lat, tail_lon = polyline_from_signal[min(len(polyline_from_signal) - 1, i)]
            samples.append((tail_lat, tail_lon, int(round(cum))))

    if len(samples) < 2 or samples[-1][2] < 15:
        return None

    # Travel bearing TOWARD the signal (use sample ~15-60m back for stable heading)
    ref_idx = 1
    for idx in range(1, len(samples)):
        ref_idx = idx
        if samples[idx][2] >= 30:
            break
    hdg = int(round(bearing_deg(samples[ref_idx][0], samples[ref_idx][1], sig_lat, sig_lon))) % 360
    return samples, hdg, samples[-1][2]


def parse_oneway(tags: Dict[str, str]) -> int:
    """Return 1 for forward oneway, -1 for reverse oneway, 0 for bidirectional."""
    v = tags.get("oneway", "").strip().lower()
    if v in ("yes", "true", "1"):
        return 1
    if v in ("-1", "reverse"):
        return -1
    if tags.get("junction", "").lower() == "roundabout":
        return 1
    if tags.get("highway", "").lower() in ("motorway", "motorway_link"):
        return 1
    return 0


def in_bbox(lat: float, lon: float, bbox: Optional[Tuple[float, float, float, float]]) -> bool:
    if bbox is None:
        return True
    return bbox[0] <= lat <= bbox[1] and bbox[2] <= lon <= bbox[3]


def extract_from_osm_xml(
    path: str,
    bbox: Optional[Tuple[float, float, float, float]],
    max_dist_m: float,
    step_m: float,
) -> List[dict]:
    nodes: Dict[int, Tuple[float, float]] = {}
    signal_nodes: Dict[int, Tuple[float, float]] = {}
    ways: List[Tuple[List[int], Dict[str, str]]] = []

    tree = ET.parse(path)
    root = tree.getroot()
    for elem in root:
        if elem.tag == "node":
            nid = int(elem.attrib["id"])
            lat = float(elem.attrib["lat"])
            lon = float(elem.attrib["lon"])
            nodes[nid] = (lat, lon)
            for child in elem:
                if child.tag == "tag" and child.attrib.get("k") == "highway" and child.attrib.get("v") == "traffic_signals":
                    if in_bbox(lat, lon, bbox):
                        signal_nodes[nid] = (lat, lon)
        elif elem.tag == "way":
            nds = [int(c.attrib["ref"]) for c in elem if c.tag == "nd"]
            tags = {c.attrib["k"]: c.attrib["v"] for c in elem if c.tag == "tag"}
            if tags.get("highway") in DRIVABLE_HIGHWAYS and len(nds) >= 2:
                ways.append((nds, tags))

    return build_approaches_from_graph(nodes, signal_nodes, ways, max_dist_m, step_m)


def extract_from_osm_pbf(
    path: str,
    bbox: Optional[Tuple[float, float, float, float]],
    max_dist_m: float,
    step_m: float,
) -> List[dict]:
    try:
        import osmium  # type: ignore
    except ImportError:
        from osm_pbf_reader import extract_signals_and_ways_from_pbf

        nodes, signal_nodes, ways = extract_signals_and_ways_from_pbf(
            path, DRIVABLE_HIGHWAYS, bbox=bbox, include_all_bbox_ways=True
        )
        return build_approaches_from_graph(nodes, signal_nodes, ways, max_dist_m, step_m)

    signal_nodes: Dict[int, Tuple[float, float]] = {}
    needed_nodes: set[int] = set()
    ways: List[Tuple[List[int], Dict[str, str]]] = []

    class SignalPass(osmium.SimpleHandler):
        def node(self, n):
            if n.tags.get("highway") == "traffic_signals" and n.location.valid():
                lat, lon = n.location.lat, n.location.lon
                if in_bbox(lat, lon, bbox):
                    signal_nodes[n.id] = (lat, lon)

    class WayPass(osmium.SimpleHandler):
        def way(self, w):
            hw = w.tags.get("highway")
            if hw not in DRIVABLE_HIGHWAYS or len(w.nodes) < 2:
                return
            refs = [n.ref for n in w.nodes]
            if any(ref in signal_nodes for ref in refs):
                tags = {"highway": hw}
                if "oneway" in w.tags:
                    tags["oneway"] = w.tags["oneway"]
                if "junction" in w.tags:
                    tags["junction"] = w.tags["junction"]
                ways.append((refs, tags))
                needed_nodes.update(refs)

    nodes: Dict[int, Tuple[float, float]] = {}

    class NodeCoordPass(osmium.SimpleHandler):
        def node(self, n):
            if n.id in needed_nodes and n.location.valid():
                nodes[n.id] = (n.location.lat, n.location.lon)

    SignalPass().apply_file(path, locations=True)
    WayPass().apply_file(path, locations=False)
    NodeCoordPass().apply_file(path, locations=True)
    return build_approaches_from_graph(nodes, signal_nodes, ways, max_dist_m, step_m)


def extract_from_geojson(
    path: str,
    bbox: Optional[Tuple[float, float, float, float]],
    max_dist_m: float,
    step_m: float,
) -> List[dict]:
    with open(path, "r", encoding="utf-8") as f:
        gj = json.load(f)

    signals: List[Tuple[float, float]] = []
    nodes: Dict[int, Tuple[float, float]] = {}
    coord_to_id: Dict[Tuple[int, int], int] = {}
    grid: Dict[Tuple[int, int], List[int]] = defaultdict(list)
    ways: List[Tuple[List[int], Dict[str, str]]] = []
    next_id = 1

    def intern_node(lat: float, lon: float) -> int:
        nonlocal next_id
        key = (int(round(lat * 1_000_000)), int(round(lon * 1_000_000)))
        nid = coord_to_id.get(key)
        if nid is None:
            nid = next_id
            next_id += 1
            coord_to_id[key] = nid
            nodes[nid] = (lat, lon)
            gx = int(math.floor(lat / 0.001))
            gy = int(math.floor(lon / 0.001))
            grid[(gx, gy)].append(nid)
        return nid

    for feat in gj.get("features", []):
        geom = feat.get("geometry") or {}
        props = feat.get("properties") or {}
        gtype = geom.get("type")
        coords = geom.get("coordinates")
        if gtype == "Point" and coords and len(coords) >= 2:
            if props.get("highway") == "traffic_signals" or props.get("signal") is True:
                lon, lat = float(coords[0]), float(coords[1])
                if in_bbox(lat, lon, bbox):
                    signals.append((lat, lon))
        elif gtype == "LineString" and coords and len(coords) >= 2:
            tags = {str(k): str(v) for k, v in props.items() if v is not None}
            if "highway" not in tags:
                tags["highway"] = "primary" if tags.get("role") == "major" else "secondary"
            if tags["highway"] not in DRIVABLE_HIGHWAYS:
                continue
            refs = [intern_node(float(c[1]), float(c[0])) for c in coords if len(c) >= 2]
            if len(refs) >= 2:
                ways.append((refs, tags))

    signal_nodes: Dict[int, Tuple[float, float]] = {}
    for slat, slon in signals:
        gx = int(math.floor(slat / 0.001))
        gy = int(math.floor(slon / 0.001))
        best_nid = -1
        best_d = 18.0
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                for nid in grid.get((gx + dx, gy + dy), ()):
                    nlat, nlon = nodes[nid]
                    d = haversine_m(slat, slon, nlat, nlon)
                    if d < best_d:
                        best_d = d
                        best_nid = nid
        if best_nid >= 0:
            signal_nodes[best_nid] = nodes[best_nid]

    return build_approaches_from_graph(nodes, signal_nodes, ways, max_dist_m, step_m)


def make_record(
    slat: float,
    slon: float,
    hdg: int,
    max_dist: int,
    samples: List[Tuple[float, float, int]],
    oneway: bool,
    major: bool,
) -> dict:
    flags = (1 if oneway else 0) | (2 if major else 0)
    return {
        "slat": slat,
        "slon": slon,
        "hdg": hdg % 360,
        "max_dist": max_dist,
        "flags": flags,
        "samples": samples,
    }


def build_approaches_from_graph(
    nodes: Dict[int, Tuple[float, float]],
    signal_nodes: Dict[int, Tuple[float, float]],
    ways: Sequence[Tuple[List[int], Dict[str, str]]],
    max_dist_m: float,
    step_m: float,
) -> List[dict]:
    # Build upstream adjacency: node_id -> list of (prev_node_id, oneway_flag, major_flag)
    # An edge (u -> v) in driving direction gives an upstream link v -> u.
    upstream: Dict[int, List[Tuple[int, bool, bool]]] = defaultdict(list)
    for refs, tags in ways:
        ow = parse_oneway(tags)
        major = tags.get("highway", "") in MAJOR_HIGHWAYS
        is_ow = ow != 0
        for i in range(1, len(refs)):
            a, b = refs[i - 1], refs[i]
            if a == b or a not in nodes or b not in nodes:
                continue
            if ow >= 0:
                upstream[b].append((a, is_ow, major))
            if ow <= 0:
                upstream[a].append((b, is_ow, major))

    def trace_upstream(start_sig: int, first_prev: int) -> List[Tuple[float, float]]:
        pts: List[Tuple[float, float]] = [nodes[start_sig], nodes[first_prev]]
        visited = {start_sig, first_prev}
        curr = first_prev
        prev = start_sig
        cum = haversine_m(pts[0][0], pts[0][1], pts[1][0], pts[1][1])
        hops = 0
        while cum < max_dist_m and hops < 48:
            if curr in signal_nodes and curr != start_sig:
                break
            cands = upstream.get(curr)
            if not cands:
                break
            cur_pt = nodes[curr]
            prv_pt = nodes[prev]
            back_hdg = bearing_deg(prv_pt[0], prv_pt[1], cur_pt[0], cur_pt[1])
            best_nxt: Optional[int] = None
            best_diff = 38.0
            for nxt, _, _ in cands:
                if nxt in visited or nxt not in nodes:
                    continue
                nxt_pt = nodes[nxt]
                if haversine_m(cur_pt[0], cur_pt[1], nxt_pt[0], nxt_pt[1]) < 0.5:
                    continue
                cand_hdg = bearing_deg(cur_pt[0], cur_pt[1], nxt_pt[0], nxt_pt[1])
                diff = angular_diff_deg(back_hdg, cand_hdg)
                if diff < best_diff:
                    best_diff = diff
                    best_nxt = nxt
            if best_nxt is None:
                break
            nxt_pt = nodes[best_nxt]
            cum += haversine_m(cur_pt[0], cur_pt[1], nxt_pt[0], nxt_pt[1])
            pts.append(nxt_pt)
            visited.add(best_nxt)
            prev = curr
            curr = best_nxt
            hops += 1
        return pts

    approaches: List[dict] = []
    for sig_id, (slat, slon) in signal_nodes.items():
        if sig_id not in nodes:
            continue
        seen_first = set()
        for first_prev, is_ow, major in upstream.get(sig_id, ()):
            if first_prev in seen_first or first_prev not in nodes:
                continue
            seen_first.add(first_prev)
            back_pts = trace_upstream(sig_id, first_prev)
            res = sample_approach(back_pts, max_dist_m, step_m)
            if res:
                samples, hdg, md = res
                approaches.append(make_record(slat, slon, hdg, md, samples, is_ow, major))
    return deduplicate_approaches(approaches)


def deduplicate_approaches(approaches: List[dict]) -> List[dict]:
    # Sort longest approaches first so we retain the most complete geometry
    approaches.sort(key=lambda a: (-a["max_dist"], a["slat"], a["slon"], a["hdg"]))
    buckets: Dict[Tuple[int, int], List[dict]] = defaultdict(list)
    kept: List[dict] = []
    for app in approaches:
        bx = int(math.floor(app["slat"] / 0.0005))
        by = int(math.floor(app["slon"] / 0.0005))
        dup = False
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                for prev in buckets.get((bx + dx, by + dy), ()):
                    if (
                        angular_diff_deg(app["hdg"], prev["hdg"]) <= 25.0
                        and haversine_m(app["slat"], app["slon"], prev["slat"], prev["slon"]) <= 20.0
                    ):
                        dup = True
                        break
                if dup:
                    break
            if dup:
                break
        if not dup:
            buckets[(bx, by)].append(app)
            kept.append(app)
    return kept


def write_als1(approaches: Sequence[dict], out_path: str, cell_size_e5: int) -> Tuple[int, int]:
    cells: Dict[int, List[dict]] = defaultdict(list)
    for app in approaches:
        slat_e5 = int(round(app["slat"] * 1e5))
        slon_e5 = int(round(app["slon"] * 1e5))
        lc = math.floor(slat_e5 / cell_size_e5)
        rc = math.floor(slon_e5 / cell_size_e5)
        cells[cell_key(lc, rc)].append(app)

    sorted_keys = sorted(cells.keys())
    index_entries: List[Tuple[int, int, int]] = []
    record_chunks: List[bytes] = []
    offset = 0

    for ck in sorted_keys:
        group = cells[ck]
        start_off = offset
        valid_count = 0
        for app in group:
            slat_e5 = int(round(app["slat"] * 1e5))
            slon_e5 = int(round(app["slon"] * 1e5))
            pts_packed: List[bytes] = []
            for plat, plon, dist_m in app["samples"][:16]:
                dlat = int(round(plat * 1e5)) - slat_e5
                dlon = int(round(plon * 1e5)) - slon_e5
                if dlat < -32768 or dlat > 32767 or dlon < -32768 or dlon > 32767:
                    continue
                pts_packed.append(struct.pack("<hhH", dlat, dlon, min(65535, max(0, int(dist_m)))))
            if len(pts_packed) < 2:
                continue
            hdr = struct.pack(
                "<iiHHBBH",
                slat_e5,
                slon_e5,
                app["hdg"] % 360,
                min(65535, max(0, int(app["max_dist"]))),
                len(pts_packed),
                app["flags"] & 0xFF,
                0,
            )
            blob = hdr + b"".join(pts_packed)
            record_chunks.append(blob)
            offset += len(blob)
            valid_count += 1
        if valid_count > 0:
            index_entries.append((ck, start_off, valid_count))

    total_approaches = sum(c for _, _, c in index_entries)
    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    with open(out_path, "wb") as f:
        f.write(struct.pack("<4sHHIIII", MAGIC, VERSION, 0, cell_size_e5, len(index_entries), total_approaches, 0))
        for ck, off, cnt in index_entries:
            f.write(struct.pack("<QII", ck, off, cnt))
        for chunk in record_chunks:
            f.write(chunk)

    sources_path = os.path.splitext(out_path)[0] + ".SOURCES.txt"
    with open(sources_path, "w", encoding="utf-8") as sf:
        sf.write(
            "Copyright OpenStreetMap contributors\n"
            "Data licensed under the Open Data Commons Open Database License 1.0 (ODbL 1.0).\n"
            "https://www.openstreetmap.org/copyright\n"
            "https://opendatacommons.org/licenses/odbl/1-0/\n"
            f"Built with tools/offline-map/build_signal_approaches.py ({total_approaches} approaches, {len(index_entries)} cells).\n"
        )
    return len(index_entries), total_approaches


def main() -> int:
    ap = argparse.ArgumentParser(description="Build AMAP-LINK offline OSM signal-approaches DB (ALS1).")
    src = ap.add_mutually_exclusive_group(required=True)
    src.add_argument("--osm-pbf", help="Geofabrik/OSM .osm.pbf extract (requires pyosmium)")
    src.add_argument("--osm-xml", help="OSM XML .osm file (stdlib parser)")
    src.add_argument("--geojson", help="WGS-84 GeoJSON FeatureCollection with roads + traffic_signals points")
    ap.add_argument("--out", required=True, help="Output .als1 binary file path")
    ap.add_argument("--bbox", help="Optional lat_min,lat_max,lon_min,lon_max filter")
    ap.add_argument("--approach-max-m", type=float, default=300.0, help="Max trace distance back from signal (m)")
    ap.add_argument("--sample-step-m", type=float, default=15.0, help="Approach sampling interval (m)")
    ap.add_argument("--cell-deg", type=float, default=0.05, help="Spatial index grid cell size in degrees")
    args = ap.parse_args()

    bbox = None
    if args.bbox:
        parts = [float(x.strip()) for x in args.bbox.split(",")]
        if len(parts) != 4:
            ap.error("--bbox must have 4 comma-separated floats: lat_min,lat_max,lon_min,lon_max")
        bbox = (parts[0], parts[1], parts[2], parts[3])

    if args.osm_pbf:
        approaches = extract_from_osm_pbf(args.osm_pbf, bbox, args.approach_max_m, args.sample_step_m)
    elif args.osm_xml:
        approaches = extract_from_osm_xml(args.osm_xml, bbox, args.approach_max_m, args.sample_step_m)
    else:
        approaches = extract_from_geojson(args.geojson, bbox, args.approach_max_m, args.sample_step_m)

    cell_size_e5 = max(500, int(round(args.cell_deg * 1e5)))
    cells, count = write_als1(approaches, args.out, cell_size_e5)
    print(f"Wrote {args.out}: cells={cells}, approaches={count}, bytes={os.path.getsize(args.out)}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
