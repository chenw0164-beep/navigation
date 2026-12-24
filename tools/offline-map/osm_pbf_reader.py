#!/usr/bin/env python3
"""Minimal, zero-dependency OpenStreetMap .osm.pbf reader (Python stdlib only).

Implements the official OSM PBF wire format (`fileformat.proto` + `osmformat.proto`)
using `struct` and `zlib`, with fast StringTable block-level pre-filtering so
regional extracts (~200 MB) can be parsed for traffic signals and drivable roads
in a few seconds without requiring `pyosmium`.
"""
from __future__ import annotations

import struct
import zlib
from typing import Dict, Iterator, List, Optional, Sequence, Set, Tuple


def _read_varint(buf: memoryview, pos: int) -> Tuple[int, int]:
    result = 0
    shift = 0
    while True:
        b = buf[pos]
        pos += 1
        result |= (b & 0x7F) << shift
        if b < 0x80:
            return result, pos
        shift += 7


def _zigzag(n: int) -> int:
    return (n >> 1) ^ -(n & 1)


def _skip_field(buf: memoryview, pos: int, wire: int) -> int:
    if wire == 0:
        while buf[pos] >= 0x80:
            pos += 1
        return pos + 1
    if wire == 1:
        return pos + 8
    if wire == 2:
        ln, pos = _read_varint(buf, pos)
        return pos + ln
    if wire == 5:
        return pos + 4
    raise ValueError(f"Unsupported protobuf wire type: {wire}")


def _decode_packed_uints(buf: memoryview) -> List[int]:
    out: List[int] = []
    pos = 0
    end = len(buf)
    while pos < end:
        v, pos = _read_varint(buf, pos)
        out.append(v)
    return out


def _decode_packed_delta_sints(buf: memoryview) -> List[int]:
    out: List[int] = []
    pos = 0
    end = len(buf)
    acc = 0
    while pos < end:
        v, pos = _read_varint(buf, pos)
        acc += (v >> 1) ^ -(v & 1)
        out.append(acc)
    return out


def iter_osm_data_blobs(path: str) -> Iterator[bytes]:
    """Yield decompressed PrimitiveBlock bytes for each OSMData blob in a PBF file."""
    with open(path, "rb") as f:
        while True:
            hdr_len_raw = f.read(4)
            if not hdr_len_raw:
                break
            if len(hdr_len_raw) < 4:
                break
            (hdr_len,) = struct.unpack(">I", hdr_len_raw)
            hdr_buf = memoryview(f.read(hdr_len))
            pos = 0
            end = len(hdr_buf)
            btype = ""
            datasize = 0
            while pos < end:
                tag, pos = _read_varint(hdr_buf, pos)
                fn, wire = tag >> 3, tag & 7
                if fn == 1 and wire == 2:
                    ln, pos = _read_varint(hdr_buf, pos)
                    btype = bytes(hdr_buf[pos : pos + ln]).decode("utf-8", errors="replace")
                    pos += ln
                elif fn == 3 and wire == 0:
                    datasize, pos = _read_varint(hdr_buf, pos)
                else:
                    pos = _skip_field(hdr_buf, pos, wire)

            blob_raw = f.read(datasize)
            if btype != "OSMData":
                continue

            bbuf = memoryview(blob_raw)
            pos = 0
            end = len(bbuf)
            raw_bytes: Optional[bytes] = None
            zlib_bytes: Optional[bytes] = None
            while pos < end:
                tag, pos = _read_varint(bbuf, pos)
                fn, wire = tag >> 3, tag & 7
                if fn == 1 and wire == 2:
                    ln, pos = _read_varint(bbuf, pos)
                    raw_bytes = bytes(bbuf[pos : pos + ln])
                    pos += ln
                elif fn == 3 and wire == 2:
                    ln, pos = _read_varint(bbuf, pos)
                    zlib_bytes = bytes(bbuf[pos : pos + ln])
                    pos += ln
                else:
                    pos = _skip_field(bbuf, pos, wire)

            if raw_bytes is not None:
                yield raw_bytes
            elif zlib_bytes is not None:
                yield zlib.decompress(zlib_bytes)


def _parse_primitive_block_header(
    raw: bytes,
) -> Tuple[List[bytes], List[memoryview], int, int, int]:
    buf = memoryview(raw)
    pos = 0
    end = len(buf)
    strings: List[bytes] = []
    groups: List[memoryview] = []
    granularity = 100
    lat_offset = 0
    lon_offset = 0

    while pos < end:
        tag, pos = _read_varint(buf, pos)
        fn, wire = tag >> 3, tag & 7
        if fn == 1 and wire == 2:
            ln, pos = _read_varint(buf, pos)
            sbuf = buf[pos : pos + ln]
            pos += ln
            spos = 0
            send = len(sbuf)
            while spos < send:
                stag, spos = _read_varint(sbuf, spos)
                sfn, swire = stag >> 3, stag & 7
                if sfn == 1 and swire == 2:
                    sln, spos = _read_varint(sbuf, spos)
                    strings.append(bytes(sbuf[spos : spos + sln]))
                    spos += sln
                else:
                    spos = _skip_field(sbuf, spos, swire)
        elif fn == 2 and wire == 2:
            ln, pos = _read_varint(buf, pos)
            groups.append(buf[pos : pos + ln])
            pos += ln
        elif fn == 17 and wire == 0:
            granularity, pos = _read_varint(buf, pos)
        elif fn == 19 and wire == 0:
            lat_offset, pos = _read_varint(buf, pos)
        elif fn == 20 and wire == 0:
            lon_offset, pos = _read_varint(buf, pos)
        else:
            pos = _skip_field(buf, pos, wire)

    return strings, groups, granularity, lat_offset, lon_offset


def _split_group(gbuf: memoryview) -> Tuple[List[memoryview], Optional[memoryview], List[memoryview]]:
    nodes: List[memoryview] = []
    dense: Optional[memoryview] = None
    ways: List[memoryview] = []
    pos = 0
    end = len(gbuf)
    while pos < end:
        tag, pos = _read_varint(gbuf, pos)
        fn, wire = tag >> 3, tag & 7
        if fn == 1 and wire == 2:
            ln, pos = _read_varint(gbuf, pos)
            nodes.append(gbuf[pos : pos + ln])
            pos += ln
        elif fn == 2 and wire == 2:
            ln, pos = _read_varint(gbuf, pos)
            dense = gbuf[pos : pos + ln]
            pos += ln
        elif fn == 3 and wire == 2:
            ln, pos = _read_varint(gbuf, pos)
            ways.append(gbuf[pos : pos + ln])
            pos += ln
        else:
            pos = _skip_field(gbuf, pos, wire)
    return nodes, dense, ways


def _parse_dense_fields(
    dbuf: memoryview,
) -> Tuple[Optional[memoryview], Optional[memoryview], Optional[memoryview], Optional[memoryview]]:
    ids_mv = lat_mv = lon_mv = kv_mv = None
    pos = 0
    end = len(dbuf)
    while pos < end:
        tag, pos = _read_varint(dbuf, pos)
        fn, wire = tag >> 3, tag & 7
        if wire == 2:
            ln, pos = _read_varint(dbuf, pos)
            sub = dbuf[pos : pos + ln]
            pos += ln
            if fn == 1:
                ids_mv = sub
            elif fn == 8:
                lat_mv = sub
            elif fn == 9:
                lon_mv = sub
            elif fn == 10:
                kv_mv = sub
        else:
            pos = _skip_field(dbuf, pos, wire)
    return ids_mv, lat_mv, lon_mv, kv_mv


def _parse_way_fields(
    wbuf: memoryview,
    hw_key_idx: int,
    drivable_val_indices: Dict[int, str],
    oneway_key_idx: int,
    junction_key_idx: int,
    strings: Sequence[bytes],
) -> Optional[Tuple[List[int], Dict[str, str]]]:
    pos = 0
    end = len(wbuf)
    keys_mv: Optional[memoryview] = None
    vals_mv: Optional[memoryview] = None
    refs_mv: Optional[memoryview] = None
    while pos < end:
        tag, pos = _read_varint(wbuf, pos)
        fn, wire = tag >> 3, tag & 7
        if wire == 2:
            ln, pos = _read_varint(wbuf, pos)
            sub = wbuf[pos : pos + ln]
            pos += ln
            if fn == 2:
                keys_mv = sub
            elif fn == 3:
                vals_mv = sub
            elif fn == 8:
                refs_mv = sub
        else:
            pos = _skip_field(wbuf, pos, wire)

    if keys_mv is None or vals_mv is None or refs_mv is None:
        return None
    keys = _decode_packed_uints(keys_mv)
    vals = _decode_packed_uints(vals_mv)
    hw_str: Optional[str] = None
    ow_str: Optional[str] = None
    jc_str: Optional[str] = None
    for k, v in zip(keys, vals):
        if k == hw_key_idx:
            hw_str = drivable_val_indices.get(v)
        elif k == oneway_key_idx and v < len(strings):
            ow_str = strings[v].decode("utf-8", errors="replace")
        elif k == junction_key_idx and v < len(strings):
            jc_str = strings[v].decode("utf-8", errors="replace")
    if hw_str is None:
        return None
    refs = _decode_packed_delta_sints(refs_mv)
    if len(refs) < 2:
        return None
    tags = {"highway": hw_str}
    if ow_str:
        tags["oneway"] = ow_str
    if jc_str:
        tags["junction"] = jc_str
    return refs, tags


def extract_signals_and_ways_from_pbf(
    path: str,
    drivable_highways: Set[str],
    bbox: Optional[Tuple[float, float, float, float]] = None,
    include_all_bbox_ways: bool = False,
) -> Tuple[Dict[int, Tuple[float, float]], Dict[int, Tuple[float, float]], List[Tuple[List[int], Dict[str, str]]]]:
    """Extract (nodes, signal_nodes, drivable_ways) from an .osm.pbf file.

    When `bbox` is provided as (min_lat, max_lat, min_lon, max_lon), only signal
    nodes inside `bbox` are kept. If `include_all_bbox_ways` is False, only ways
    directly referencing a signal node are retained (fast); if True, all drivable
    ways with at least one node inside an expanded bbox (+0.01 deg) are retained
    so multi-hop upstream road tracing can cross OSM way splits.
    """
    signal_nodes: Dict[int, Tuple[float, float]] = {}
    bbox_nodes: Dict[int, Tuple[float, float]] = {}

    if bbox is not None:
        min_lat, max_lat, min_lon, max_lon = bbox
        exp_min_lat = min_lat - 0.01
        exp_max_lat = max_lat + 0.01
        exp_min_lon = min_lon - 0.01
        exp_max_lon = max_lon + 0.01
    else:
        min_lat = max_lat = min_lon = max_lon = 0.0
        exp_min_lat = exp_max_lat = exp_min_lon = exp_max_lon = 0.0

    # Pass 1: Collect signal nodes (and if include_all_bbox_ways, collect all nodes in expanded bbox!)
    for raw in iter_osm_data_blobs(path):
        strings, groups, gran, lat_off, lon_off = _parse_primitive_block_header(raw)
        hw_idx = -1
        ts_idx = -1
        for i, s in enumerate(strings):
            if s == b"highway":
                hw_idx = i
            elif s == b"traffic_signals":
                ts_idx = i
        has_sig_strings = (hw_idx >= 0 and ts_idx >= 0)
        if not has_sig_strings and not include_all_bbox_ways:
            continue

        scale = 1e-9
        for gbuf in groups:
            nodes_list, dense, _ = _split_group(gbuf)
            if dense is not None:
                ids_mv, lat_mv, lon_mv, kv_mv = _parse_dense_fields(dense)
                if ids_mv is None or lat_mv is None or lon_mv is None:
                    continue
                if include_all_bbox_ways or (has_sig_strings and kv_mv is not None):
                    ids = _decode_packed_delta_sints(ids_mv)
                    lats = _decode_packed_delta_sints(lat_mv)
                    lons = _decode_packed_delta_sints(lon_mv)

                    if include_all_bbox_ways:
                        if bbox is None:
                            for nid, la, lo in zip(ids, lats, lons):
                                bbox_nodes[nid] = (
                                    scale * (lat_off + gran * la),
                                    scale * (lon_off + gran * lo),
                                )
                        else:
                            # Precompute integer thresholds for super-fast bbox filter
                            la_lo = int((exp_min_lat * 1e9 - lat_off) / gran) - 1
                            la_hi = int((exp_max_lat * 1e9 - lat_off) / gran) + 1
                            lo_lo = int((exp_min_lon * 1e9 - lon_off) / gran) - 1
                            lo_hi = int((exp_max_lon * 1e9 - lon_off) / gran) + 1
                            for nid, la, lo in zip(ids, lats, lons):
                                if la_lo <= la <= la_hi and lo_lo <= lo <= lo_hi:
                                    bbox_nodes[nid] = (
                                        scale * (lat_off + gran * la),
                                        scale * (lon_off + gran * lo),
                                    )

                    if has_sig_strings and kv_mv is not None:
                        kvs = _decode_packed_uints(kv_mv)
                        n_idx = 0
                        kpos = 0
                        klen = len(kvs)
                        while kpos < klen and n_idx < len(ids):
                            k = kvs[kpos]
                            if k == 0:
                                n_idx += 1
                                kpos += 1
                                continue
                            v = kvs[kpos + 1]
                            kpos += 2
                            if k == hw_idx and v == ts_idx:
                                lat = scale * (lat_off + gran * lats[n_idx])
                                lon = scale * (lon_off + gran * lons[n_idx])
                                if bbox is None or (min_lat <= lat <= max_lat and min_lon <= lon <= max_lon):
                                    signal_nodes[ids[n_idx]] = (lat, lon)

            if nodes_list and (has_sig_strings or include_all_bbox_ways):
                for nbuf in nodes_list:
                    pos = 0
                    end = len(nbuf)
                    nid = 0
                    nlat = 0
                    nlon = 0
                    nkeys: List[int] = []
                    nvals: List[int] = []
                    while pos < end:
                        tag, pos = _read_varint(nbuf, pos)
                        fn, wire = tag >> 3, tag & 7
                        if fn == 1 and wire == 0:
                            v, pos = _read_varint(nbuf, pos)
                            nid = _zigzag(v)
                        elif fn == 2 and wire == 2:
                            ln, pos = _read_varint(nbuf, pos)
                            nkeys = _decode_packed_uints(nbuf[pos : pos + ln])
                            pos += ln
                        elif fn == 3 and wire == 2:
                            ln, pos = _read_varint(nbuf, pos)
                            nvals = _decode_packed_uints(nbuf[pos : pos + ln])
                            pos += ln
                        elif fn == 8 and wire == 0:
                            v, pos = _read_varint(nbuf, pos)
                            nlat = _zigzag(v)
                        elif fn == 9 and wire == 0:
                            v, pos = _read_varint(nbuf, pos)
                            nlon = _zigzag(v)
                        else:
                            pos = _skip_field(nbuf, pos, wire)
                    lat = scale * (lat_off + gran * nlat)
                    lon = scale * (lon_off + gran * nlon)
                    if include_all_bbox_ways:
                        if bbox is None or (exp_min_lat <= lat <= exp_max_lat and exp_min_lon <= lon <= exp_max_lon):
                            bbox_nodes[nid] = (lat, lon)
                    if has_sig_strings:
                        for k, v in zip(nkeys, nvals):
                            if k == hw_idx and v == ts_idx:
                                if bbox is None or (min_lat <= lat <= max_lat and min_lon <= lon <= max_lon):
                                    signal_nodes[nid] = (lat, lon)

    # Pass 2: Collect drivable ways
    ways: List[Tuple[List[int], Dict[str, str]]] = []
    needed_nodes: Set[int] = set()
    drivable_bytes = {h.encode("ascii"): h for h in drivable_highways}

    for raw in iter_osm_data_blobs(path):
        strings, groups, _, _, _ = _parse_primitive_block_header(raw)
        hw_idx = -1
        ow_idx = -1
        jc_idx = -1
        drivable_val_indices: Dict[int, str] = {}
        for i, s in enumerate(strings):
            if s == b"highway":
                hw_idx = i
            elif s == b"oneway":
                ow_idx = i
            elif s == b"junction":
                jc_idx = i
            elif s in drivable_bytes:
                drivable_val_indices[i] = drivable_bytes[s]
        if hw_idx < 0 or not drivable_val_indices:
            continue

        for gbuf in groups:
            _, _, ways_list = _split_group(gbuf)
            if not ways_list:
                continue
            for wbuf in ways_list:
                parsed = _parse_way_fields(wbuf, hw_idx, drivable_val_indices, ow_idx, jc_idx, strings)
                if parsed is None:
                    continue
                refs, tags = parsed
                if include_all_bbox_ways:
                    if any(r in bbox_nodes for r in refs):
                        ways.append((refs, tags))
                        for r in refs:
                            if r not in bbox_nodes:
                                needed_nodes.add(r)
                else:
                    if any(r in signal_nodes for r in refs):
                        ways.append((refs, tags))
                        needed_nodes.update(refs)

    # Pass 3: Resolve any remaining needed nodes not yet in bbox_nodes
    nodes: Dict[int, Tuple[float, float]] = bbox_nodes if include_all_bbox_ways else dict(signal_nodes)
    remaining = needed_nodes - nodes.keys()
    if remaining:
        min_need = min(remaining)
        max_need = max(remaining)
        scale = 1e-9
        for raw in iter_osm_data_blobs(path):
            if not remaining:
                break
            _, groups, gran, lat_off, lon_off = _parse_primitive_block_header(raw)
            for gbuf in groups:
                nodes_list, dense, _ = _split_group(gbuf)
                if dense is not None:
                    ids_mv, lat_mv, lon_mv, _ = _parse_dense_fields(dense)
                    if ids_mv is None or lat_mv is None or lon_mv is None:
                        continue
                    ids = _decode_packed_delta_sints(ids_mv)
                    if not ids or ids[-1] < min_need or ids[0] > max_need:
                        continue
                    # Quick check if any ID in this block is needed
                    if not any(nid in remaining for nid in ids):
                        continue
                    lats = _decode_packed_delta_sints(lat_mv)
                    lons = _decode_packed_delta_sints(lon_mv)
                    for nid, la, lo in zip(ids, lats, lons):
                        if nid in remaining:
                            nodes[nid] = (
                                scale * (lat_off + gran * la),
                                scale * (lon_off + gran * lo),
                            )
                            remaining.discard(nid)

    return nodes, signal_nodes, ways
