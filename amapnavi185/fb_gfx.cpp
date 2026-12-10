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

void FbGfx::setOverspeedEdge(uint8_t intensity) {
  if (_edgeIntensity != intensity) {
    _edgeIntensity = intensity;
    _dirty = true;
  }
}

void FbGfx::flush() {
  if (!_dirty || _fb == nullptr || _band == nullptr) return;
  _dirty = false;
  const uint32_t edgeGain = (uint32_t)_edgeIntensity;
  constexpr int32_t kCx = SCREEN_W / 2;
  constexpr int32_t kCy = SCREEN_H / 2;
  constexpr int32_t kInnerR2 = 126 * 126;   // r <= 126 保持纯黑/原色中心，信息清晰无干扰
  constexpr int32_t kOuterR2 = 180 * 180;
  constexpr int32_t kSpanR2  = kOuterR2 - kInnerR2;

  static int16_t s_innerHalf[SCREEN_H];
  static bool s_innerLutReady = false;
  if (edgeGain > 0u && !s_innerLutReady) {
    for (int yy = 0; yy < SCREEN_H; ++yy) {
      const int32_t dy = yy - kCy;
      const int32_t rem = kInnerR2 - dy * dy;
      if (rem <= 0) {
        s_innerHalf[yy] = -1;
      } else {
        int32_t r = 0;
        while ((r + 1) * (r + 1) <= rem) ++r;
        s_innerHalf[yy] = (int16_t)r;
      }
    }
    s_innerLutReady = true;
  }

  auto blendEdge = [&](uint16_t v, int32_t dist2) -> uint16_t {
    if (dist2 > kInnerR2) {
      int32_t t = dist2 - kInnerR2;
      if (t > kSpanR2) t = kSpanR2;
      uint32_t u = ((uint32_t)t * 1015u) >> 16;   // 近似 t * 255 / 16524，无除法
      if (u > 255u) u = 255u;
      uint32_t alphaBase = (u * u) >> 8;
      if (u > 224u) {
        alphaBase += (u - 224u) * 2u;
        if (alphaBase > 255u) alphaBase = 255u;
      }
      const uint32_t a = (alphaBase * edgeGain + 128u) >> 8;
      if (a > 0u) {
        const uint32_t tr = 31u;
        const uint32_t tg = (u > 215u) ? ((u - 215u) >> 3) : 1u;
        const uint32_t tb = (u > 215u) ? ((u - 215u) >> 4) : 1u;
        const uint32_t sr = (v >> 11) & 0x1Fu;
        const uint32_t sg = (v >> 5) & 0x3Fu;
        const uint32_t sb = v & 0x1Fu;
        const uint32_t inv = 256u - a;
        uint32_t or_ = (sr * inv + tr * a + 128u) >> 8;
        uint32_t og_ = (sg * inv + tg * a + 128u) >> 8;
        uint32_t ob_ = (sb * inv + tb * a + 128u) >> 8;
        if (or_ > 31u) or_ = 31u;
        if (og_ > 63u) og_ = 63u;
        if (ob_ > 31u) ob_ = 31u;
        v = (uint16_t)((or_ << 11) | (og_ << 5) | ob_);
      }
    }
    return (uint16_t)((v >> 8) | (v << 8));
  };

  for (int y = 0; y < SCREEN_H; y += BAND_H) {
    const int rows = (y + BAND_H > SCREEN_H) ? (SCREEN_H - y) : BAND_H;
    const uint16_t* src = _fb + (size_t)y * SCREEN_W;
    if (edgeGain == 0u) {
      const uint32_t* s32 = (const uint32_t*)src;
      uint32_t* d32 = (uint32_t*)_band;
      const int n2 = (rows * SCREEN_W) >> 1;
      for (int i = 0; i < n2; ++i) {
        const uint32_t v = s32[i];
        d32[i] = ((v & 0x00FF00FFu) << 8) | ((v >> 8) & 0x00FF00FFu);
      }
    } else {
      for (int row = 0; row < rows; ++row) {
        const int yy = y + row;
        const int32_t dy = yy - kCy;
        const int32_t dy2 = dy * dy;
        const uint16_t* srcRow = src + (size_t)row * SCREEN_W;
        uint16_t* dstRow = _band + (size_t)row * SCREEN_W;
        const int16_t half = s_innerHalf[yy];
        if (half <= 0) {
          for (int x = 0; x < SCREEN_W; ++x) {
            const int32_t dx = x - kCx;
            dstRow[x] = blendEdge(srcRow[x], dx * dx + dy2);
          }
        } else {
          int xL = (int)(kCx - half);
          int xR = (int)(kCx + half);
          if (xL < 0) xL = 0;
          if (xR > SCREEN_W - 1) xR = SCREEN_W - 1;
          for (int x = 0; x < xL; ++x) {
            const int32_t dx = x - kCx;
            dstRow[x] = blendEdge(srcRow[x], dx * dx + dy2);
          }
          int x = xL;
          if ((x & 1) && x <= xR) {
            const uint16_t v = srcRow[x];
            dstRow[x] = (uint16_t)((v >> 8) | (v << 8));
            ++x;
          }
          const int xEvenEnd = (xR + 1) & ~1;
          const uint32_t* s32 = (const uint32_t*)(srcRow + x);
          uint32_t* d32 = (uint32_t*)(dstRow + x);
          const int pairs = (xEvenEnd - x) >> 1;
          for (int i = 0; i < pairs; ++i) {
            const uint32_t v = s32[i];
            d32[i] = ((v & 0x00FF00FFu) << 8) | ((v >> 8) & 0x00FF00FFu);
          }
          x = xEvenEnd;
          if (x <= xR) {
            const uint16_t v = srcRow[x];
            dstRow[x] = (uint16_t)((v >> 8) | (v << 8));
          }
          for (int xr = xR + 1; xr < SCREEN_W; ++xr) {
            const int32_t dx = xr - kCx;
            dstRow[xr] = blendEdge(srcRow[xr], dx * dx + dy2);
          }
        }
      }
    }
    panelDrawBand(y, y + rows, _band);
  }
}

static FbGfx s_gfxObj;
FbGfx* gfx = &s_gfxObj;
