#include "fb_gfx.h"

#include <Arduino.h>
#include <esp_heap_caps.h>
#include <string.h>

#include "panel_ws.h"

static constexpr int BAND_H = 24;   // 与探针验证过的条带高度一致

bool FbGfx::begin() {
  _fb = (uint16_t*)heap_caps_malloc((size_t)SCREEN_W * SCREEN_H * 2,
                                    MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
  if (_fb == nullptr) {
    Serial.println("[FB] PSRAM framebuffer alloc failed, fallback to internal");
    _fb = (uint16_t*)heap_caps_malloc((size_t)SCREEN_W * SCREEN_H * 2,
                                      MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT);
  }
  _band = (uint16_t*)heap_caps_malloc((size_t)SCREEN_W * BAND_H * 2,
                                      MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT | MALLOC_CAP_DMA);
  if (_fb == nullptr || _band == nullptr) {
    Serial.println("[FB] framebuffer alloc failed");
    return false;
  }
  memset(_fb, 0, (size_t)SCREEN_W * SCREEN_H * 2);
  Serial.printf("[FB] fb=%p (psram=%d) band=%p\n", _fb,
                (int)esp_ptr_external_ram(_fb), _band);
  _dirty = true;
  return true;
}

inline void FbGfx::px(int16_t x, int16_t y, uint16_t c) {
  if ((uint16_t)x >= SCREEN_W || (uint16_t)y >= SCREEN_H) return;
  _fb[(uint16_t)y * SCREEN_W + (uint16_t)x] = c;
}

void FbGfx::fillRect(int16_t x, int16_t y, int16_t w, int16_t h, uint16_t c) {
  if (w <= 0 || h <= 0) return;
  int16_t x0 = x < 0 ? 0 : x;
  int16_t y0 = y < 0 ? 0 : y;
  int16_t x1 = (int16_t)(x + w);
  int16_t y1 = (int16_t)(y + h);
  if (x1 > SCREEN_W) x1 = SCREEN_W;
  if (y1 > SCREEN_H) y1 = SCREEN_H;
  if (x1 <= x0 || y1 <= y0) return;
  const int16_t len = (int16_t)(x1 - x0);
  for (int16_t yy = y0; yy < y1; ++yy) {
    uint16_t* row = _fb + (uint16_t)yy * SCREEN_W + (uint16_t)x0;
    for (int16_t i = 0; i < len; ++i) row[i] = c;
  }
  _dirty = true;
}

void FbGfx::drawRect(int16_t x, int16_t y, int16_t w, int16_t h, uint16_t c) {
  if (w <= 0 || h <= 0) return;
  fillRect(x, y, w, 1, c);
  fillRect(x, (int16_t)(y + h - 1), w, 1, c);
  fillRect(x, y, 1, h, c);
  fillRect((int16_t)(x + w - 1), y, 1, h, c);
}

void FbGfx::drawFastHLine(int16_t x, int16_t y, int16_t w, uint16_t c) {
  fillRect(x, y, w, 1, c);
}

void FbGfx::drawFastVLine(int16_t x, int16_t y, int16_t h, uint16_t c) {
  fillRect(x, y, 1, h, c);
}

void FbGfx::drawCircle(int16_t cx, int16_t cy, int16_t r, uint16_t c) {
  int16_t x = r, y = 0, err = (int16_t)(1 - r);
  while (x >= y) {
    px(cx + x, cy + y, c); px(cx + y, cy + x, c);
    px(cx - y, cy + x, c); px(cx - x, cy + y, c);
    px(cx - x, cy - y, c); px(cx - y, cy - x, c);
    px(cx + y, cy - x, c); px(cx + x, cy - y, c);
    ++y;
    if (err < 0) {
      err = (int16_t)(err + 2 * y + 1);
    } else {
      --x;
      err = (int16_t)(err + 2 * (y - x) + 1);
    }
  }
  _dirty = true;
}

void FbGfx::fillCircle(int16_t cx, int16_t cy, int16_t r, uint16_t c) {
  int16_t x = 0, y = r, err = (int16_t)(1 - r);
  while (x <= y) {
    fillRect((int16_t)(cx - y), (int16_t)(cy - x), (int16_t)(2 * y + 1), 1, c);
    fillRect((int16_t)(cx - y), (int16_t)(cy + x), (int16_t)(2 * y + 1), 1, c);
    fillRect((int16_t)(cx - x), (int16_t)(cy - y), (int16_t)(2 * x + 1), 1, c);
    fillRect((int16_t)(cx - x), (int16_t)(cy + y), (int16_t)(2 * x + 1), 1, c);
    ++x;
    if (err < 0) {
      err = (int16_t)(err + 2 * x + 1);
    } else {
      --y;
      err = (int16_t)(err + 2 * (x - y) + 1);
    }
  }
}

void FbGfx::fillTriangle(int16_t x0, int16_t y0, int16_t x1, int16_t y1,
                         int16_t x2, int16_t y2, uint16_t c) {
  if (y0 > y1) { int16_t t = y0; y0 = y1; y1 = t; t = x0; x0 = x1; x1 = t; }
  if (y1 > y2) { int16_t t = y1; y1 = y2; y2 = t; t = x1; x1 = x2; x2 = t; }
  if (y0 > y1) { int16_t t = y0; y0 = y1; y1 = t; t = x0; x0 = x1; x1 = t; }
  const int total = (int)y2 - (int)y0;
  if (total <= 0) return;
  for (int16_t yy = y0; yy <= y2; ++yy) {
    int xa, xb;
    const int d1 = (int)y1 - (int)y0;
    const int d2 = (int)y2 - (int)y0;
    xa = (d1 == 0) ? x0 : x0 + (int)(((long)(x1 - x0) * (yy - y0)) / (d1 ? d1 : 1));
    xb = (d2 == 0) ? x0 : x0 + (int)(((long)(x2 - x0) * (yy - y0)) / (d2 ? d2 : 1));
    if (yy >= y1) {
      const int d3 = (int)y2 - (int)y1;
      xa = (d3 == 0) ? x1 : x1 + (int)(((long)(x2 - x1) * (yy - y1)) / (d3 ? d3 : 1));
      xb = x0 + (int)(((long)(x2 - x0) * (yy - y0)) / (d2 ? d2 : 1));
    }
    if (xa > xb) { int t = xa; xa = xb; xb = t; }
    fillRect((int16_t)xa, yy, (int16_t)(xb - xa + 1), 1, c);
  }
}

void FbGfx::draw16bitRGBBitmap(int16_t x, int16_t y, const uint16_t* bmp,
                               int16_t w, int16_t h) {
  if (bmp == nullptr || w <= 0 || h <= 0) return;
  for (int16_t r = 0; r < h; ++r) {
    const int16_t dy = (int16_t)(y + r);
    if (dy < 0 || dy >= SCREEN_H) continue;
    for (int16_t c = 0; c < w; ++c) {
      const int16_t dx = (int16_t)(x + c);
      if (dx < 0 || dx >= SCREEN_W) continue;
      _fb[(uint16_t)dy * SCREEN_W + (uint16_t)dx] = bmp[(uint16_t)r * w + (uint16_t)c];
    }
  }
  _dirty = true;
}

void FbGfx::flush() {
  if (!_dirty || _fb == nullptr || _band == nullptr) return;
  _dirty = false;
  for (int y = 0; y < SCREEN_H; y += BAND_H) {
    const int rows = (y + BAND_H > SCREEN_H) ? (SCREEN_H - y) : BAND_H;
    const uint16_t* src = _fb + (size_t)y * SCREEN_W;
    const int n = rows * SCREEN_W;
    for (int i = 0; i < n; ++i) {
      const uint16_t v = src[i];
      _band[i] = (uint16_t)((v >> 8) | (v << 8));   // 面板要大端 RGB565
    }
    panelDrawBand(y, y + rows, _band);
  }
}

static FbGfx s_gfxObj;
FbGfx* gfx = &s_gfxObj;
