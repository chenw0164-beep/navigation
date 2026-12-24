#pragma once
// ---------------------------------------------------------------------------
// BLE FFE2 "NB" v2 type=2 LiveMap vector frame parser (framework-free C++17).
//
// Wire layout (little-endian, single BLE write <= 504 B):
//   Header (24 bytes):
//     0..1   magic = 'N','B' (0x4E, 0x42)
//     2      version = 2
//     3      type = 2 (LiveMap vector frame; type=1 is text bitmap)
//     4      areaId (0)
//     5      flags (bit0=last/valid, bit1=clear_map, bit2=has_step_delta, bit3=same_pos_refresh, bit5=subpixel_q2, bit6=packed_polylines)
//     6..7   uint16 heading_tenths_deg (0..3599, or 0xFFFF if unknown)
//     8..9   uint16 zoom_x100 (40..260, or 0=100 legacy default)
//     10..11 uint16 seg_count (0..52 legacy, or 0..80 chain_count if flags&0x40)
//     12..13 uint16 sig_count (0..4)
//     14..15 uint16 speed_tenths_kph
//     16..17 uint16 scale_ppm_x100
//     18..19 int16  step_right_dm (if flags&0x04; else legacy chunkIndex=0)
//     20..21 int16  step_fwd_dm   (if flags&0x04; else legacy chunkTotal=1)
//     22..23 uint16 payload_len (<= 480)
//   Payload (legacy flags&0x40==0):
//     seg_count * 9 bytes: int16 sx1, int16 sy1, int16 sx2, int16 sy2, uint8 road_class
//     sig_count * 5 bytes: int16 sx, int16 sy, uint8 status
//   Payload (packed polylines flags&0x40!=0, Q2 0.25-px fixed-point):
//     chain_count variable chains:
//       uint8 hdr = (road_class & 0x07) | (((pt_count - 2) & 0x1F) << 3)
//       int16 x0, int16 y0 (first vertex in Q2)
//       (pt_count - 1) vertices: int8 dx, int8 dy (if dx in -127..127), else int8(-128), int16 x, int16 y
//     sig_count * 5 bytes: int16 sx, int16 sy, uint8 status
// ---------------------------------------------------------------------------
#include <stddef.h>
#include <stdint.h>

static constexpr uint8_t LIVEMAP_MAX_LEGACY_SEGS = 52;
static constexpr uint8_t LIVEMAP_MAX_SEGS = 160;
static constexpr uint8_t LIVEMAP_MAX_CHAINS = 80;
static constexpr uint8_t LIVEMAP_MAX_SIGS = 4;
static constexpr uint32_t LIVEMAP_FRESH_MS = 15000u;
static constexpr uint16_t LIVEMAP_HEADING_UNKNOWN = 0xFFFFu;

struct LiveMapSeg {
  int16_t sx1;
  int16_t sy1;
  int16_t sx2;
  int16_t sy2;
  uint8_t roadClass; // 0=minor, 1=tertiary, 2=secondary, 3=major, 4=route clear, 5=route slow, 6=route jam
};

struct LiveMapSig {
  int16_t sx;
  int16_t sy;
  uint8_t status; // 0=static OSM, 2/3=red, 4/5=green, 8=amber
};

struct LiveMapFrame {
  bool valid = false;
  uint8_t seq = 0;
  uint8_t flags = 0;
  uint16_t headingTenths = LIVEMAP_HEADING_UNKNOWN;
  uint16_t zoomX100 = 100;
  uint16_t speedTenths = 0;
  uint16_t scalePpmX100 = 72;
  int16_t stepRightDm = 0;
  int16_t stepFwdDm = 0;
  bool hasStepDelta = false;
  bool samePosRefresh = false;
  bool subpixelQ2 = false;
  uint8_t segCount = 0;
  uint8_t sigCount = 0;
  uint32_t updatedMs = 0;
  LiveMapSeg segs[LIVEMAP_MAX_SEGS] = {};
  LiveMapSig sigs[LIVEMAP_MAX_SIGS] = {};
};

static inline uint16_t lmRdU16(const uint8_t* p) {
  return (uint16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8));
}

static inline int16_t lmRdI16(const uint8_t* p) {
  return (int16_t)lmRdU16(p);
}

inline bool liveMapFeedPacket(LiveMapFrame& out, const uint8_t* pkt, size_t len, uint32_t nowMs) {
  if (!pkt || len < 24u) return false;
  if (pkt[0] != 0x4Eu || pkt[1] != 0x42u || pkt[2] != 2u || pkt[3] != 2u) return false;

  const uint8_t flags = pkt[5];
  const uint16_t hdgTenths = lmRdU16(pkt + 6);
  const uint16_t frameZoomX100 = lmRdU16(pkt + 8);
  const uint16_t segCnt = lmRdU16(pkt + 10);
  const uint16_t sigCnt = lmRdU16(pkt + 12);
  const uint16_t spdTenths = lmRdU16(pkt + 14);
  const uint16_t ppmX100 = lmRdU16(pkt + 16);
  const bool hasDelta = (flags & 0x04u) != 0u;
  const bool samePos = !hasDelta && ((flags & 0x08u) != 0u);
  const bool subpixelQ2 = (flags & 0x20u) != 0u;
  const bool packedPoly = (flags & 0x40u) != 0u;
  const int16_t stepRightDm = hasDelta ? lmRdI16(pkt + 18) : 0;
  const int16_t stepFwdDm = hasDelta ? lmRdI16(pkt + 20) : 0;
  const uint16_t plen = lmRdU16(pkt + 22);

  if (flags & 0x02u) {
    out.valid = false;
    out.seq = (uint8_t)(out.seq + 1u);
    out.flags = flags;
    out.headingTenths = LIVEMAP_HEADING_UNKNOWN;
    out.stepRightDm = 0;
    out.stepFwdDm = 0;
    out.hasStepDelta = false;
    out.samePosRefresh = false;
    out.subpixelQ2 = false;
    out.segCount = 0;
    out.sigCount = 0;
    out.updatedMs = nowMs;
    return true;
  }

  if (sigCnt > LIVEMAP_MAX_SIGS || plen > 480u || len < 24u + (size_t)plen) return false;

  uint16_t decodedSegs = 0;
  const uint8_t* sigPtr = nullptr;

  if (packedPoly) {
    const uint16_t chainCnt = segCnt;
    const size_t sigBytes = (size_t)sigCnt * 5u;
    if (chainCnt > LIVEMAP_MAX_CHAINS || (size_t)plen < sigBytes) return false;
    const uint8_t* p = pkt + 24u;
    const uint8_t* polyEnd = pkt + 24u + ((size_t)plen - sigBytes);

    for (uint16_t ci = 0; ci < chainCnt; ++ci) {
      if (p + 5u > polyEnd) return false;
      const uint8_t chHdr = *p++;
      const uint8_t cls = chHdr & 0x07u;
      const uint8_t ptCnt = (uint8_t)(((chHdr >> 3) & 0x1Fu) + 2u);
      int16_t px = lmRdI16(p);
      int16_t py = lmRdI16(p + 2);
      p += 4u;
      for (uint8_t k = 1u; k < ptCnt; ++k) {
        if (p >= polyEnd) return false;
        const int8_t b0 = (int8_t)(*p++);
        int16_t nx, ny;
        if (b0 == (int8_t)-128) {
          if (p + 4u > polyEnd) return false;
          nx = lmRdI16(p);
          ny = lmRdI16(p + 2);
          p += 4u;
        } else {
          if (p >= polyEnd) return false;
          const int8_t b1 = (int8_t)(*p++);
          nx = (int16_t)(px + b0);
          ny = (int16_t)(py + b1);
        }
        if (decodedSegs < LIVEMAP_MAX_SEGS) {
          out.segs[decodedSegs].sx1 = px;
          out.segs[decodedSegs].sy1 = py;
          out.segs[decodedSegs].sx2 = nx;
          out.segs[decodedSegs].sy2 = ny;
          out.segs[decodedSegs].roadClass = cls;
          ++decodedSegs;
        }
        px = nx;
        py = ny;
      }
    }
    if (p != polyEnd) return false;
    sigPtr = polyEnd;
  } else {
    if (segCnt > LIVEMAP_MAX_LEGACY_SEGS) return false;
    const size_t expectedPlen = (size_t)segCnt * 9u + (size_t)sigCnt * 5u;
    if ((size_t)plen != expectedPlen) return false;

    const uint8_t* p = pkt + 24u;
    for (uint16_t i = 0; i < segCnt; ++i) {
      out.segs[i].sx1 = lmRdI16(p + 0);
      out.segs[i].sy1 = lmRdI16(p + 2);
      out.segs[i].sx2 = lmRdI16(p + 4);
      out.segs[i].sy2 = lmRdI16(p + 6);
      out.segs[i].roadClass = p[8] & 0x07u;
      p += 9u;
    }
    decodedSegs = segCnt;
    sigPtr = p;
  }

  for (uint16_t i = 0; i < sigCnt; ++i) {
    out.sigs[i].sx = lmRdI16(sigPtr + 0);
    out.sigs[i].sy = lmRdI16(sigPtr + 2);
    out.sigs[i].status = sigPtr[4];
    sigPtr += 5u;
  }

  out.valid = true;
  out.seq = (uint8_t)(out.seq + 1u);
  out.flags = flags;
  out.headingTenths = (hdgTenths < 3600u) ? hdgTenths : LIVEMAP_HEADING_UNKNOWN;
  out.zoomX100 = (frameZoomX100 >= 30u && frameZoomX100 <= 300u) ? frameZoomX100 : 100u;
  out.speedTenths = spdTenths;
  out.scalePpmX100 = ppmX100;
  out.stepRightDm = stepRightDm;
  out.stepFwdDm = stepFwdDm;
  out.hasStepDelta = hasDelta;
  out.samePosRefresh = samePos;
  out.subpixelQ2 = subpixelQ2 || packedPoly;
  out.segCount = (uint8_t)decodedSegs;
  out.sigCount = (uint8_t)sigCnt;
  out.updatedMs = nowMs;
  return true;
}

inline bool liveMapIsFresh(const LiveMapFrame& frame, uint32_t nowMs) {
  if (!frame.valid) return false;
  return (uint32_t)(nowMs - frame.updatedMs) <= LIVEMAP_FRESH_MS;
}
