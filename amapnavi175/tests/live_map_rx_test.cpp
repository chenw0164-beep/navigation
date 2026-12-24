#include <assert.h>
#include <stdint.h>
#include <string.h>
#include "../live_map_parse.h"

static void putU16(uint8_t* p, uint16_t v) {
  p[0] = (uint8_t)(v & 0xFFu);
  p[1] = (uint8_t)((v >> 8) & 0xFFu);
}

static void putI16(uint8_t* p, int16_t v) {
  putU16(p, (uint16_t)v);
}

int main() {
  LiveMapFrame f{};
  assert(!liveMapIsFresh(f, 0u));

  uint8_t pkt[24 + 2 * 9 + 1 * 5];
  memset(pkt, 0, sizeof(pkt));
  pkt[0] = 0x4E;
  pkt[1] = 0x42;
  pkt[2] = 2;
  pkt[3] = 2;
  pkt[4] = 0;
  pkt[5] = 0x01;
  putU16(pkt + 6, 1354);
  putU16(pkt + 10, 2);
  putU16(pkt + 12, 1);
  putU16(pkt + 14, 425);
  putU16(pkt + 16, 72);
  putU16(pkt + 20, 1);
  putU16(pkt + 22, 23);

  uint8_t* p = pkt + 24;
  putI16(p + 0, 180); putI16(p + 2, 260); putI16(p + 4, 180); putI16(p + 6, 100); p[8] = 3;
  p += 9;
  putI16(p + 0, 80); putI16(p + 2, 180); putI16(p + 4, 280); putI16(p + 6, 180); p[8] = 2;
  p += 9;
  putI16(p + 0, 180); putI16(p + 2, 120); p[4] = 4;

  assert(liveMapFeedPacket(f, pkt, sizeof(pkt), 1000u));
  assert(f.valid && f.seq == 1 && f.headingTenths == 1354 && f.speedTenths == 425 && f.scalePpmX100 == 72);
  assert(f.segCount == 2 && f.sigCount == 1);
  assert(f.segs[0].roadClass == 3 && f.segs[1].roadClass == 2);
  assert(f.sigs[0].sx == 180 && f.sigs[0].sy == 120 && f.sigs[0].status == 4);
  assert(liveMapIsFresh(f, 7000u));
  assert(!liveMapIsFresh(f, 7001u));

  uint8_t clr[24];
  memset(clr, 0, sizeof(clr));
  clr[0] = 0x4E; clr[1] = 0x42; clr[2] = 2; clr[3] = 2; clr[4] = 8; clr[5] = 0x02;
  assert(liveMapFeedPacket(f, clr, sizeof(clr), 2000u));
  assert(!f.valid && f.segCount == 0 && f.sigCount == 0 && f.headingTenths == LIVEMAP_HEADING_UNKNOWN);

  // 52 segments fits 468 <= 480 B payload (including route track classes 4=clear, 5=slow, 6=jam)
  uint8_t maxPkt[24 + 52 * 9];
  memset(maxPkt, 0, sizeof(maxPkt));
  maxPkt[0] = 0x4E; maxPkt[1] = 0x42; maxPkt[2] = 2; maxPkt[3] = 2; maxPkt[5] = 0x01;
  putU16(maxPkt + 6, 0xFFFF);
  putU16(maxPkt + 10, 52);
  putU16(maxPkt + 20, 1);
  putU16(maxPkt + 22, 52 * 9);
  maxPkt[24 + 0 * 9 + 8] = 4;
  maxPkt[24 + 1 * 9 + 8] = 5;
  maxPkt[24 + 2 * 9 + 8] = 6;
  assert(liveMapFeedPacket(f, maxPkt, sizeof(maxPkt), 2500u));
  assert(f.segCount == 52 && f.headingTenths == LIVEMAP_HEADING_UNKNOWN && !f.subpixelQ2);
  assert(f.segs[0].roadClass == 4 && f.segs[1].roadClass == 5 && f.segs[2].roadClass == 6);

  // Verify subpixel_q2 flag (bit5 = 0x20) quarter-pixel fixed-point parsing
  uint8_t q2Pkt[24 + 9];
  memset(q2Pkt, 0, sizeof(q2Pkt));
  q2Pkt[0] = 0x4E; q2Pkt[1] = 0x42; q2Pkt[2] = 2; q2Pkt[3] = 2; q2Pkt[5] = 0x21;
  putU16(q2Pkt + 6, 900);
  putU16(q2Pkt + 10, 1);
  putU16(q2Pkt + 22, 9);
  putI16(q2Pkt + 24, 721); putI16(q2Pkt + 26, 719); putI16(q2Pkt + 28, 725); putI16(q2Pkt + 30, 500); q2Pkt[32] = 2;
  assert(liveMapFeedPacket(f, q2Pkt, sizeof(q2Pkt), 2600u));
  assert(f.valid && f.subpixelQ2 && f.segCount == 1 && f.segs[0].sx1 == 721 && f.segs[0].sy1 == 719);

  pkt[3] = 1;
  assert(!liveMapFeedPacket(f, pkt, sizeof(pkt), 3000u));
  pkt[3] = 2;
  putU16(pkt + 10, 53);
  assert(!liveMapFeedPacket(f, pkt, sizeof(pkt), 3000u));

  return 0;
}
