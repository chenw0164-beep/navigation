#include "navi_bitmap.h"
#include <Arduino.h>
#include <string.h>
#include <math.h>

static NaviBitmapArea g_areas[NAVI_AREA_COUNT];
static uint16_t g_primaryColor = 0xFFFF;
static uint16_t g_secondaryColor = 0xC618;
static uint16_t g_backgroundColor = 0x0000;
static uint16_t s_row[SCREEN_W];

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

void naviBitmapReset() {
  for (int i = 0; i < NAVI_AREA_COUNT; ++i) {
    NaviBitmapArea& a = g_areas[i];
    if (a.valid && a.w > 0 && a.h > 0) {
      a.clearReq = true;
    }
    a.valid = false;
    a.dirty = true;
    a.chunkMask = 0;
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
    a.valid = false;
    a.dirty = true;
    a.clearReq = true;
    a.chunkMask = 0;
    return true;
  }

  if (w == 0 || h == 0) return false;
  const uint16_t bpr = (uint16_t)(bpp == 2 ? (w + 3) / 4 : (w + 7) / 8);
  const uint32_t totalBytes = (uint32_t)bpr * h;
  if (totalBytes == 0 || totalBytes > NAVI_AREA_MAX_BYTES) {
    Serial.printf("[FFE2] area%d too big %ux%u\n", id, w, h);
    return false;
  }
  if (total == 0) return false;
  if (total > 32) total = 32;

  if (idx == 0) {
    a.x = x; a.y = y; a.w = w; a.h = h;
    a.bpr = bpr;
    a.bpp = bpp;
    a.fg = areaForegroundColor(id);
    a.bg = g_backgroundColor;
    a.chunkTotal = total;
    a.chunkMask = 0;
    a.valid = false;
    memset(a.buf, 0, totalBytes);
  } else {
    if (w != a.w || h != a.h || a.chunkTotal != total || a.bpp != bpp) return false;
    a.fg = areaForegroundColor(id);
    a.bg = g_backgroundColor;
    a.x = x;
    a.y = y;
  }

  uint32_t off = (uint32_t)idx * NAVI_CHUNK_PAYLOAD;
  if (off >= totalBytes) return false;
  if (off + plen > totalBytes) plen = (uint16_t)(totalBytes - off);
  if (plen > NAVI_CHUNK_PAYLOAD) plen = NAVI_CHUNK_PAYLOAD;
  memcpy(a.buf + off, pkt + 24, plen);
  a.chunkMask |= (uint16_t)(1u << (idx & 15));

  if (flags & 0x01) {           // 最后一块
    const uint16_t need = (uint16_t)((total >= 16) ? 0xFFFF : ((1u << total) - 1u));
    if ((a.chunkMask & need) == need) {
      a.valid = true;
      a.dirty = true;
    }
  }
  return true;
}

static inline uint16_t blend565f(uint16_t bg, uint16_t fg, float t) {
  if (t <= 0.0f) return bg;
  if (t >= 1.0f) return fg;
  const int br = (bg >> 11) & 0x1F, bg6 = (bg >> 5) & 0x3F, bb = bg & 0x1F;
  const int fr = (fg >> 11) & 0x1F, fg6 = (fg >> 5) & 0x3F, fb = fg & 0x1F;
  const int r  = br  + (int)((fr  - br)  * t + 0.5f);
  const int g6 = bg6 + (int)((fg6 - bg6) * t + 0.5f);
  const int b  = bb  + (int)((fb  - bb)  * t + 0.5f);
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

static void drawArea(NaviBitmapArea& a) {
  if (!a.valid || a.w == 0 || a.h == 0) return;

  // 清掉上一帧的绘制范围
  if (a.drawnValid && a.drawnW > 0 && a.drawnH > 0) {
    gfx->fillRect(a.drawnX, a.drawnY, a.drawnW, a.drawnH, a.drawnBg);
  }

  const float sc = (a.scale > 0.05f) ? a.scale : 1.0f;
  int w = (int)(a.w * sc + 0.5f);
  int h = (int)(a.h * sc + 0.5f);
  int x = a.useAnchor ? (a.anchorCx - w / 2) : (int)a.x;
  int y = a.useAnchor ? (int)a.anchorY : (int)a.y;
  if (w <= 0 || h <= 0) return;

  int x0 = x, y0 = y;
  if (x0 < 0) x0 = 0;
  if (y0 < 0) y0 = 0;
  int x1 = x + w, y1 = y + h;
  if (x1 > SCREEN_W) x1 = SCREEN_W;
  if (y1 > SCREEN_H) y1 = SCREEN_H;
  if (x1 <= x0 || y1 <= y0) return;

  // 背景
  gfx->fillRect(x0, y0, x1 - x0, y1 - y0, a.bg);

  const bool fast = fabsf(sc - 1.0f) < 0.01f;
  gfx->startWrite();
  for (int dy = y0; dy < y1; ++dy) {
    const int r = dy - y;
    if (fast) {
      const uint8_t* rowp = a.buf + (uint32_t)r * a.bpr;
      for (int dx = x0; dx < x1; ++dx) {
        const int c = dx - x;
        const int level = (a.bpp == 2)
            ? ((rowp[c >> 2] >> (6 - 2 * (c & 3))) & 0x03)
            : ((rowp[c >> 3] & (0x80 >> (c & 7))) ? 3 : 0);
        s_row[dx - x0] = blend565f(a.bg, a.fg, level / 3.0f);
      }
    } else {
      const float fy = (float)r / sc;
      const int sy0 = (int)fy;
      const int sy1 = (sy0 + 1 < a.h) ? sy0 + 1 : a.h - 1;
      const float ty = fy - sy0;
      for (int dx = x0; dx < x1; ++dx) {
        const int c = dx - x;
        const float fx = (float)c / sc;
        const int sx0 = (int)fx;
        const int sx1 = (sx0 + 1 < a.w) ? sx0 + 1 : a.w - 1;
        const float tx = fx - sx0;
        const float l00 = levelAt(a, sx0, sy0);
        const float l10 = levelAt(a, sx1, sy0);
        const float l01 = levelAt(a, sx0, sy1);
        const float l11 = levelAt(a, sx1, sy1);
        const float l0 = l00 + (l10 - l00) * tx;
        const float l1 = l01 + (l11 - l01) * tx;
        const float lv = (l0 + (l1 - l0) * ty) / 3.0f;
        s_row[dx - x0] = blend565f(a.bg, a.fg, lv);
      }
    }
    gfx->draw16bitRGBBitmap(x0, dy, s_row, x1 - x0, 1);
  }
  gfx->endWrite();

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
      gfx->fillRect(a.drawnX, a.drawnY, a.drawnW, a.drawnH, a.drawnBg);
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
