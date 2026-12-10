#include "navi_bitmap.h"
#include <Arduino.h>
#include <string.h>
#include <math.h>

static NaviBitmapArea g_areas[NAVI_AREA_COUNT];
static uint16_t g_primaryColor = 0xFFFF;
static uint16_t g_secondaryColor = 0xC618;
static uint16_t g_backgroundColor = 0x0000;
static uint16_t s_row[PANEL_W];

static constexpr float kUiToPhysF = (float)UI_SCALE_N / (float)UI_SCALE_D;

static inline uint16_t areaForegroundColor(int id) {
  return id == 3 ? g_secondaryColor : g_primaryColor;
}

static inline uint16_t rd16(const uint8_t* p) {
  return (uint16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8));
}

void naviBitmapInit() {
  for (int i = 0; i < NAVI_AREA_COUNT; ++i) {
    NaviBitmapArea& a = g_areas[i];
    memset(&a, 0, sizeof(a));
    a.fg = 0xFFFF;
    a.bg = 0xFFFF;
    a.bpp = 2;
    a.scale = 1.0f;
  }
}

static inline uint32_t fnv1aBytes(const uint8_t* p, uint32_t n) {
  uint32_t h = 2166136261u;
  for (uint32_t i = 0; i < n; ++i) {
    h = (h ^ p[i]) * 16777619u;
  }
  return h;
}

void naviBitmapReset() {
  for (int i = 0; i < NAVI_AREA_COUNT; ++i) {
    NaviBitmapArea& a = g_areas[i];
    if (a.valid && a.w > 0 && a.h > 0) {
      a.clearReq = true;
    }
    a.valid = false;
    a.dirty = true;
    a.chunkMask = 0;
    a.rxChunkMask = 0;
    a.contentHash = 0;
  }
}

void naviBitmapSetColors(uint16_t primary, uint16_t secondary, uint16_t background) {
  g_primaryColor = primary;
  g_secondaryColor = secondary;
  g_backgroundColor = background;
  for (int i = 0; i < NAVI_AREA_COUNT; ++i) {
    NaviBitmapArea& a = g_areas[i];
    if (a.valid) {
      a.fg = areaForegroundColor(i + 1);
      a.bg = g_backgroundColor;
      a.dirty = true;
    }
    if (a.drawnValid) a.drawnBg = g_backgroundColor;
  }
}

NaviBitmapArea* naviBitmapArea(int id) {
  if (id < 1 || id > NAVI_AREA_COUNT) return nullptr;
  return &g_areas[id - 1];
}

void naviBitmapSetAnchor(int id, int cx, int y, float scale) {
  NaviBitmapArea* ap = naviBitmapArea(id);
  if (!ap) return;
  if (ap->useAnchor && ap->anchorCx == cx && ap->anchorY == y &&
      fabsf(ap->scale - scale) < 0.01f) {
    return;
  }
  ap->useAnchor = true;
  ap->anchorCx = (int16_t)cx;
  ap->anchorY = (int16_t)y;
  ap->scale = scale;
  ap->dirty = true;
}

void naviBitmapClearAnchor(int id) {
  NaviBitmapArea* ap = naviBitmapArea(id);
  if (ap) ap->useAnchor = false;
}

void naviBitmapForget(int id) {
  NaviBitmapArea* ap = naviBitmapArea(id);
  if (!ap) return;
  ap->dirty = true;
  ap->drawnValid = false;
}

bool naviBitmapFeed(const uint8_t* pkt, uint16_t len) {
  if (pkt == nullptr || len < 24) return false;
  if (pkt[0] != 0x4E || pkt[1] != 0x42) return false;
  const uint8_t version = pkt[2];
  const uint8_t bpp = version == 2 ? 2 : 1;
  if ((version != 1 && version != 2) || pkt[3] != 1) return false;
  const int id = pkt[4];
  NaviBitmapArea* ap = naviBitmapArea(id);
  if (ap == nullptr) return false;
  NaviBitmapArea& a = *ap;

  const uint8_t flags = pkt[5];
  const uint16_t x = rd16(pkt + 6);
  const uint16_t y = rd16(pkt + 8);
  const uint16_t w = rd16(pkt + 10);
  const uint16_t h = rd16(pkt + 12);
  const uint16_t idx = rd16(pkt + 18);
  uint16_t total = rd16(pkt + 20);
  uint16_t plen = rd16(pkt + 22);
  if ((uint32_t)len < 24u + plen) return false;

  if (flags & 0x02) {           // 清除包
    const bool hadContent = a.valid || a.drawnValid;
    a.valid = false;
    a.chunkMask = 0;
    a.rxChunkMask = 0;
    a.contentHash = 0;
    if (hadContent) {
      a.dirty = true;
      a.clearReq = true;
    }
    return true;
  }

  if (w == 0 || h == 0) return false;
  const uint16_t bpr = (uint16_t)(bpp == 2 ? (w + 3) / 4 : (w + 7) / 8);
  const uint32_t totalBytes = (uint32_t)bpr * h;
  if (totalBytes == 0 || totalBytes > NAVI_AREA_MAX_BYTES) {
    if (Serial.availableForWrite() >= 48) {
      Serial.printf("[FFE2] area%d too big %ux%u\n", id, w, h);
    }
    return false;
  }
  if (total == 0) return false;
  if (total > 32) total = 32;

  if (idx == 0) {
    a.rxX = x; a.rxY = y; a.rxW = w; a.rxH = h;
    a.rxBpr = bpr;
    a.rxBpp = bpp;
    a.rxChunkTotal = total;
    a.rxChunkMask = 0;
    memset(a.rxBuf, 0, totalBytes);
  } else {
    if (w != a.rxW || h != a.rxH || a.rxChunkTotal != total || a.rxBpp != bpp) return false;
    a.rxX = x;
    a.rxY = y;
  }

  uint32_t off = (uint32_t)idx * NAVI_CHUNK_PAYLOAD;
  if (off >= totalBytes) return false;
  if (off + plen > totalBytes) plen = (uint16_t)(totalBytes - off);
  if (plen > NAVI_CHUNK_PAYLOAD) plen = NAVI_CHUNK_PAYLOAD;
  memcpy(a.rxBuf + off, pkt + 24, plen);
  a.rxChunkMask |= (uint16_t)(1u << (idx & 15));

  if (flags & 0x01) {           // 最后一块
    const uint16_t need = (uint16_t)((total >= 16) ? 0xFFFF : ((1u << total) - 1u));
    if ((a.rxChunkMask & need) == need) {
      const uint16_t fg = areaForegroundColor(id);
      const uint16_t bg = g_backgroundColor;
      const uint32_t hNew = fnv1aBytes(a.rxBuf, totalBytes);
      // 若与当前已绘制内容完全一致, 跳过冗余重绘 (消除每 3s 兜底重发引起的卡顿)
      if (a.valid && a.drawnValid && !a.clearReq &&
          a.w == a.rxW && a.h == a.rxH && a.bpp == a.rxBpp &&
          a.fg == fg && a.bg == bg && a.contentHash == hNew &&
          memcmp(a.buf, a.rxBuf, totalBytes) == 0) {
        return true;
      }
      a.x = a.rxX; a.y = a.rxY; a.w = a.rxW; a.h = a.rxH;
      a.bpr = a.rxBpr;
      a.bpp = a.rxBpp;
      a.fg = fg;
      a.bg = bg;
      a.chunkTotal = a.rxChunkTotal;
      a.chunkMask = a.rxChunkMask;
      a.contentHash = hNew;
      memcpy(a.buf, a.rxBuf, totalBytes);
      a.clearReq = false;
      a.valid = true;
      a.dirty = true;
    }
  }
  return true;
}

static inline uint16_t blend565u8(uint16_t bg, uint16_t fg, uint32_t alpha255) {
  if (alpha255 == 0u) return bg;
  if (alpha255 >= 255u) return fg;
  const uint32_t inv = 255u - alpha255;
  const uint32_t br = (bg >> 11) & 0x1Fu, bg6 = (bg >> 5) & 0x3Fu, bb = bg & 0x1Fu;
  const uint32_t fr = (fg >> 11) & 0x1Fu, fg6 = (fg >> 5) & 0x3Fu, fb = fg & 0x1Fu;
  const uint32_t r  = (br  * inv + fr  * alpha255 + 127u) / 255u;
  const uint32_t g6 = (bg6 * inv + fg6 * alpha255 + 127u) / 255u;
  const uint32_t b  = (bb  * inv + fb  * alpha255 + 127u) / 255u;
  return (uint16_t)((r << 11) | (g6 << 5) | b);
}

static inline int levelAt(const NaviBitmapArea& a, int col, int row) {
  if (col < 0) col = 0;
  if (row < 0) row = 0;
  if (col >= a.w) col = a.w - 1;
  if (row >= a.h) row = a.h - 1;
  const uint8_t* r = a.buf + (uint32_t)row * a.bpr;
  if (a.bpp == 2) return (r[col >> 2] >> (6 - 2 * (col & 3))) & 0x03;
  return (r[col >> 3] & (0x80 >> (col & 7))) ? 3 : 0;
}

// 直接双线性渲染到 466x466 物理帧缓冲，充分利用 2-bit 超采样路名清晰度
static void drawArea(NaviBitmapArea& a) {
  if (!a.valid || a.w == 0 || a.h == 0) return;

  if (a.drawnValid && a.drawnW > 0 && a.drawnH > 0) {
    gfx->rawFillRect((int16_t)a.drawnX, (int16_t)a.drawnY,
                     (int16_t)a.drawnW, (int16_t)a.drawnH, a.drawnBg);
  }

  const float logicSc = (a.scale > 0.05f) ? a.scale : 1.0f;
  const float physSc = logicSc * kUiToPhysF;
  const int w = (int)(a.w * physSc + 0.5f);
  const int h = (int)(a.h * physSc + 0.5f);
  const int x = a.useAnchor ? (uiToPhys(a.anchorCx) - w / 2) : uiToPhys(a.x);
  const int y = a.useAnchor ? uiToPhys(a.anchorY) : uiToPhys(a.y);
  if (w <= 0 || h <= 0) return;

  int x0 = x < 0 ? 0 : x;
  int y0 = y < 0 ? 0 : y;
  int x1 = (x + w > PANEL_W) ? PANEL_W : (x + w);
  int y1 = (y + h > PANEL_H) ? PANEL_H : (y + h);
  if (x1 <= x0 || y1 <= y0) return;

  gfx->rawFillRect((int16_t)x0, (int16_t)y0, (int16_t)(x1 - x0), (int16_t)(y1 - y0), a.bg);

  const bool fast = fabsf(physSc - 1.0f) < 0.01f;
  const uint16_t pal4[4] = {
    a.bg,
    blend565u8(a.bg, a.fg, 85u),
    blend565u8(a.bg, a.fg, 170u),
    a.fg
  };
  const uint32_t step16 = (uint32_t)(65536.0f / physSc + 0.5f);
  const uint32_t maxFx16 = (uint32_t)(a.w > 1 ? a.w - 1 : 0) << 16;
  const uint32_t maxFy16 = (uint32_t)(a.h > 1 ? a.h - 1 : 0) << 16;

  for (int dy = y0; dy < y1; ++dy) {
    const int r = dy - y;
    if (fast) {
      const uint8_t* rowp = a.buf + (uint32_t)r * a.bpr;
      for (int dx = x0; dx < x1; ++dx) {
        const int c = dx - x;
        const int level = (a.bpp == 2)
            ? ((rowp[c >> 2] >> (6 - 2 * (c & 3))) & 0x03)
            : ((rowp[c >> 3] & (0x80 >> (c & 7))) ? 3 : 0);
        s_row[dx - x0] = pal4[level];
      }
    } else {
      uint32_t fy16 = (uint32_t)r * step16;
      if (fy16 > maxFy16) fy16 = maxFy16;
      const int sy0 = (int)(fy16 >> 16);
      const int sy1 = (sy0 + 1 < a.h) ? sy0 + 1 : a.h - 1;
      const uint32_t ty = (fy16 >> 8) & 0xFFu;
      const uint32_t ity = 256u - ty;
      uint32_t fx16 = (uint32_t)(x0 - x) * step16;
      for (int dx = x0; dx < x1; ++dx) {
        const uint32_t cfx = fx16 > maxFx16 ? maxFx16 : fx16;
        fx16 += step16;
        const int sx0 = (int)(cfx >> 16);
        const int sx1 = (sx0 + 1 < a.w) ? sx0 + 1 : a.w - 1;
        const uint32_t tx = (cfx >> 8) & 0xFFu;
        const uint32_t itx = 256u - tx;
        const uint32_t l00 = (uint32_t)levelAt(a, sx0, sy0);
        const uint32_t l10 = (uint32_t)levelAt(a, sx1, sy0);
        const uint32_t l01 = (uint32_t)levelAt(a, sx0, sy1);
        const uint32_t l11 = (uint32_t)levelAt(a, sx1, sy1);
        const uint32_t l0 = l00 * itx + l10 * tx;
        const uint32_t l1 = l01 * itx + l11 * tx;
        const uint32_t sum = (l0 * ity + l1 * ty) >> 8; // 0..3*256 (768)
        const uint32_t alpha255 = (sum * 255u + 384u) / 768u;
        s_row[dx - x0] = blend565u8(a.bg, a.fg, alpha255);
      }
    }
    gfx->rawBlit((int16_t)x0, (int16_t)dy, s_row, (int16_t)(x1 - x0), 1);
  }

  a.drawnX = (uint16_t)x0;
  a.drawnY = (uint16_t)y0;
  a.drawnW = (uint16_t)(x1 - x0);
  a.drawnH = (uint16_t)(y1 - y0);
  a.drawnBg = a.bg;
  a.drawnValid = true;
}

bool naviBitmapFlush(int id, bool force) {
  NaviBitmapArea* ap = naviBitmapArea(id);
  if (ap == nullptr) return false;
  NaviBitmapArea& a = *ap;

  if (a.clearReq) {
    if (a.drawnValid && a.drawnW > 0 && a.drawnH > 0) {
      gfx->rawFillRect((int16_t)a.drawnX, (int16_t)a.drawnY,
                       (int16_t)a.drawnW, (int16_t)a.drawnH, a.drawnBg);
    }
    a.clearReq = false;
    a.valid = false;
    a.dirty = false;
    a.drawnValid = false;
    return true;
  }

  if (!a.dirty && !force) return false;
  a.dirty = false;
  if (!a.valid) return false;
  drawArea(a);
  return true;
}
