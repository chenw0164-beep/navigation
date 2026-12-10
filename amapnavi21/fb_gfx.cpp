#include "fb_gfx.h"

#include <Arduino.h>
#include <esp_heap_caps.h>
#include <string.h>

#include "panel_rgb.h"

// 逻辑坐标(360) -> 物理坐标(480): 4/3
static inline int sx(int v) { return (v * UI_SCALE_N + UI_SCALE_D / 2) / UI_SCALE_D; }

bool FbGfx::begin() {
  // 双帧缓冲: 面板自己分配两块 PSRAM 帧缓冲, 我们只用它们
  if (panelFramebuffers(&_fbs[0], &_fbs[1])) {
    Serial.printf("[FB] 双缓冲 %p / %p\n", _fbs[0], _fbs[1]);
  } else {
    _fbs[0] = panelFramebuffer();
    _fbs[1] = nullptr;
    Serial.printf("[FB] 单缓冲 %p\n", _fbs[0]);
  }
  if (_fbs[0] == nullptr) {
    Serial.println("[FB] framebuffer alloc failed");
    return false;
  }
  const size_t bytes = (size_t)PANEL_W * PANEL_H * 2;
  memset(_fbs[0], 0, bytes);
  if (_fbs[1] != nullptr) memset(_fbs[1], 0, bytes);
  _idx = 0;
  _draw = _fbs[0];
  _hasDirty = false;
  _dirty = true;
  return true;
}

// 记录脏矩形 (物理坐标)
void FbGfx::markDirty(int x, int y, int w, int h) {
  if (w <= 0 || h <= 0) return;
  int x0 = x < 0 ? 0 : x;
  int y0 = y < 0 ? 0 : y;
  int x1 = x + w; if (x1 > PANEL_W) x1 = PANEL_W;
  int y1 = y + h; if (y1 > PANEL_H) y1 = PANEL_H;
  if (x1 <= x0 || y1 <= y0) return;
  if (!_hasDirty) { _dx0 = x0; _dy0 = y0; _dx1 = x1; _dy1 = y1; _hasDirty = true; return; }
  if (x0 < _dx0) _dx0 = x0;
  if (y0 < _dy0) _dy0 = y0;
  if (x1 > _dx1) _dx1 = x1;
  if (y1 > _dy1) _dy1 = y1;
}

// 先把扫描切到刚画好的那块(内容完整, 不撕裂), 再把脏矩形补到离屏的那块
void FbGfx::flush() {
  if (_draw == nullptr) return;
  if (_fbs[1] == nullptr) return;          // 单缓冲: 面板直接扫描, 无需切换
  if (!_hasDirty) return;
  const uint32_t t0 = micros();

  uint16_t* shown = _draw;                 // 刚画完的一块
  panelShowBuffer(shown);                  // 切到它: 此刻起整个画面都是新的
  _idx ^= 1;
  _draw = _fbs[_idx];                      // 新的绘制目标 = 旧前台 (离屏, 随便写)

  const int w = _dx1 - _dx0;               // 把改动同步到离屏那块, 保证两边一致
  for (int y = _dy0; y < _dy1; ++y) {
    const size_t off = (size_t)y * PANEL_W + _dx0;
    memcpy(_draw + off, shown + off, (size_t)w * 2);
  }

  _hasDirty = false;
  _dirty = false;
  _lastFlushUs = micros() - t0;
}

// 单像素混合: 圆边抗锯齿用
void FbGfx::rawBlend(int16_t x, int16_t y, uint16_t c, uint8_t alpha) {
  if (_draw == nullptr) return;
  if ((uint16_t)x >= PANEL_W || (uint16_t)y >= PANEL_H) return;
  if (alpha == 0) return;
  uint16_t* p = _draw + (size_t)(uint16_t)y * PANEL_W + (uint16_t)x;
  if (alpha >= 255) { *p = c; markDirty(x, y, 1, 1); _dirty = true; return; }
  const uint16_t d = *p;
  const int a = alpha, ia = 255 - alpha;
  const int r = (((c >> 11) & 0x1F) * a + ((d >> 11) & 0x1F) * ia) / 255;
  const int g = (((c >> 5) & 0x3F) * a + ((d >> 5) & 0x3F) * ia) / 255;
  const int b = ((c & 0x1F) * a + (d & 0x1F) * ia) / 255;
  *p = (uint16_t)((r << 11) | (g << 5) | b);
  markDirty(x, y, 1, 1);
  _dirty = true;
}

// 从模板(同为 PANEL_W 跨度)还原一块区域
void FbGfx::rawCopyFrom(const uint16_t* src, int16_t x, int16_t y, int16_t w, int16_t h) {
  if (_draw == nullptr || src == nullptr || w <= 0 || h <= 0) return;
  int x0 = x < 0 ? 0 : x, y0 = y < 0 ? 0 : y;
  int x1 = x + w; if (x1 > PANEL_W) x1 = PANEL_W;
  int y1 = y + h; if (y1 > PANEL_H) y1 = PANEL_H;
  if (x1 <= x0 || y1 <= y0) return;
  for (int yy = y0; yy < y1; ++yy) {
    const size_t off = (size_t)yy * PANEL_W + x0;
    memcpy(_draw + off, src + off, (size_t)(x1 - x0) * 2);
  }
  markDirty(x0, y0, x1 - x0, y1 - y0);
  _dirty = true;
}

// ---------------------------------------------------------------- 物理坐标
void FbGfx::rawFillRect(int16_t x, int16_t y, int16_t w, int16_t h, uint16_t c) {
  if (_draw == nullptr || w <= 0 || h <= 0) return;
  int x0 = x < 0 ? 0 : x;
  int y0 = y < 0 ? 0 : y;
  int x1 = x + w;
  int y1 = y + h;
  if (x1 > PANEL_W) x1 = PANEL_W;
  if (y1 > PANEL_H) y1 = PANEL_H;
  if (x1 <= x0 || y1 <= y0) return;
  const int len = x1 - x0;
  for (int yy = y0; yy < y1; ++yy) {
    uint16_t* row = _draw + (size_t)yy * PANEL_W + x0;
    for (int i = 0; i < len; ++i) row[i] = c;
  }
  markDirty(x0, y0, len, y1 - y0);
  _dirty = true;
}

void FbGfx::rawBlit(int16_t x, int16_t y, const uint16_t* bmp, int16_t w, int16_t h) {
  if (_draw == nullptr || bmp == nullptr || w <= 0 || h <= 0) return;
  for (int r = 0; r < h; ++r) {
    const int dy = y + r;
    if (dy < 0 || dy >= PANEL_H) continue;
    int c0 = 0, c1 = w;
    if (x < 0) c0 = -x;
    if (x + w > PANEL_W) c1 = PANEL_W - x;
    if (c1 <= c0) continue;
    uint16_t* dst = _draw + (size_t)dy * PANEL_W + (x + c0);
    const uint16_t* src = bmp + (size_t)r * w + c0;
    for (int i = 0; i < c1 - c0; ++i) dst[i] = src[i];
  }
  markDirty(x, y, w, h);
  _dirty = true;
}

void FbGfx::px(int16_t x, int16_t y, uint16_t c) {
  if (_draw == nullptr) return;
  if ((uint16_t)x >= PANEL_W || (uint16_t)y >= PANEL_H) return;
  _draw[(size_t)(uint16_t)y * PANEL_W + (uint16_t)x] = c;
  markDirty(x, y, 1, 1);
}

// ---------------------------------------------------------------- 逻辑坐标
void FbGfx::fillRect(int16_t x, int16_t y, int16_t w, int16_t h, uint16_t c) {
  if (w <= 0 || h <= 0) return;
  const int X0 = sx(x), Y0 = sx(y), X1 = sx((int)x + w), Y1 = sx((int)y + h);
  rawFillRect((int16_t)X0, (int16_t)Y0, (int16_t)(X1 - X0), (int16_t)(Y1 - Y0), c);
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
  // 在物理空间画, 半径按 4/3 放大, 线宽 2px 更接近原来的观感
  const int CX = sx(cx), CY = sx(cy);
  const int R = sx(r);
  int x = R, y = 0, err = 1 - R;
  while (x >= y) {
    px(CX + x, CY + y, c); px(CX + y, CY + x, c);
    px(CX - y, CY + x, c); px(CX - x, CY + y, c);
    px(CX - x, CY - y, c); px(CX - y, CY - x, c);
    px(CX + y, CY - x, c); px(CX + x, CY - y, c);
    px(CX + x, CY + y + 1, c); px(CX + y + 1, CY + x, c);
    ++y;
    if (err < 0) {
      err += 2 * y + 1;
    } else {
      --x;
      err += 2 * (y - x) + 1;
    }
  }
  _dirty = true;
}

void FbGfx::fillCircle(int16_t cx, int16_t cy, int16_t r, uint16_t c) {
  const int CX = sx(cx), CY = sx(cy), R = sx(r);
  int x = 0, y = R, err = 1 - R;
  while (x <= y) {
    rawFillRect((int16_t)(CX - y), (int16_t)(CY - x), (int16_t)(2 * y + 1), 1, c);
    rawFillRect((int16_t)(CX - y), (int16_t)(CY + x), (int16_t)(2 * y + 1), 1, c);
    rawFillRect((int16_t)(CX - x), (int16_t)(CY - y), (int16_t)(2 * x + 1), 1, c);
    rawFillRect((int16_t)(CX - x), (int16_t)(CY + y), (int16_t)(2 * x + 1), 1, c);
    ++x;
    if (err < 0) {
      err += 2 * x + 1;
    } else {
      --y;
      err += 2 * (x - y) + 1;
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
  const int X0 = sx(x), Y0 = sx(y), X1 = sx((int)x + w), Y1 = sx((int)y + h);
  const int W = X1 - X0, H = Y1 - Y0;
  if (W <= 0 || H <= 0) return;
  // 最近邻放大
  for (int r = 0; r < H; ++r) {
    const int sy = Y0 + r;
    if (sy < 0 || sy >= PANEL_H) continue;
    const int srcRow = (int)((long)r * h / H);
    uint16_t* dst = _draw + (size_t)sy * PANEL_W;
    for (int i = 0; i < W; ++i) {
      const int dx = X0 + i;
      if (dx < 0 || dx >= PANEL_W) continue;
      const int srcCol = (int)((long)i * w / W);
      dst[dx] = bmp[(size_t)srcRow * w + srcCol];
    }
  }
  markDirty(X0, Y0, W, H);
  _dirty = true;
}

static FbGfx s_gfxObj;
FbGfx* gfx = &s_gfxObj;
