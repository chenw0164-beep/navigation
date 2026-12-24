#include "fb_gfx.h"

#include <Arduino.h>
#include <esp_heap_caps.h>
#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>
#include <freertos/task.h>
#include <string.h>

#include "panel_co5300.h"

// 16 行 * 466 像素 = 7456 像素 = 14912 字节 (双 DMA 缓冲共 29.8KB, 减半 SPI 事务开销)
static constexpr int BAND_H = 16;

static void ensureInnerLut();

bool FbGfx::begin() {
  const size_t fbBytes = (size_t)PANEL_W * PANEL_H * 2;
  _fbPool[0] = (uint16_t*)heap_caps_aligned_alloc(
      16, fbBytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
  if (_fbPool[0] == nullptr) {
    Serial.println("[FB] PSRAM framebuffer[0] alloc failed, fallback to internal");
    _fbPool[0] = (uint16_t*)heap_caps_aligned_alloc(
        16, fbBytes, MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT);
  }
  _fbPool[1] = (uint16_t*)heap_caps_aligned_alloc(
      16, fbBytes, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);

  const size_t bandBytes = (size_t)PANEL_W * BAND_H * 2;
  for (int i = 0; i < 2; ++i) {
    _band[i] = (uint16_t*)heap_caps_aligned_alloc(
        16, bandBytes, MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT | MALLOC_CAP_DMA);
  }
  if (_fbPool[0] == nullptr || _band[0] == nullptr || _band[1] == nullptr) {
    Serial.println("[FB] framebuffer or DMA band alloc failed");
    return false;
  }
  memset(_fbPool[0], 0, fbBytes);
  if (_fbPool[1] != nullptr) {
    memset(_fbPool[1], 0, fbBytes);
  }
  _drawIdx = 0;
  _lastSubmittedIdx = 0;
  _fb = _fbPool[0];

  // Pre-build overspeed edge LUT once on init so Core 0 flush task never allocates lazily
  ensureInnerLut();

  // Launch Core 0 async QSPI flush worker (priority 2 < NimBLE host priority 5 -> zero BLE starvation)
  _asyncReady = false;
  _flushBusy = false;
  if (_fbPool[1] != nullptr) {
    SemaphoreHandle_t reqSem = xSemaphoreCreateBinary();
    SemaphoreHandle_t doneSem = xSemaphoreCreateBinary();
    TaskHandle_t task = nullptr;
    if (reqSem != nullptr && doneSem != nullptr) {
      _flushReqSem = reqSem;
      _flushDoneSem = doneSem;
      if (xTaskCreatePinnedToCore(flushTaskEntry, "lcd_flush", 4096, this, 2, &task, 0) == pdPASS) {
        _flushTask = task;
        _asyncReady = true;
      }
    }
  }

  Serial.printf("[FB] %dx%d fb0=%p fb1=%p (psram=%d, async=%d) bands=%p/%p (%u B each)\n",
                PANEL_W, PANEL_H, _fbPool[0], _fbPool[1],
                (int)esp_ptr_external_ram(_fbPool[0]), (int)_asyncReady,
                _band[0], _band[1], (unsigned)bandBytes);
  _dirty = true;
  return true;
}

inline void FbGfx::rawPx(int16_t x, int16_t y, uint16_t c) {
  if ((uint16_t)x >= PANEL_W || (uint16_t)y >= PANEL_H) return;
  _fb[(size_t)(uint16_t)y * PANEL_W + (uint16_t)x] = c;
}

void FbGfx::rawFillRect(int16_t x, int16_t y, int16_t w, int16_t h, uint16_t c) {
  if (_fb == nullptr || w <= 0 || h <= 0) return;
  int x0 = x < 0 ? 0 : x;
  int y0 = y < 0 ? 0 : y;
  int x1 = (int)x + w;
  int y1 = (int)y + h;
  if (x1 > PANEL_W) x1 = PANEL_W;
  if (y1 > PANEL_H) y1 = PANEL_H;
  if (x1 <= x0 || y1 <= y0) return;
  const int len = x1 - x0;
  for (int yy = y0; yy < y1; ++yy) {
    uint16_t* row = _fb + (size_t)yy * PANEL_W + x0;
    for (int i = 0; i < len; ++i) row[i] = c;
  }
  _dirty = true;
}

void FbGfx::rawBlit(int16_t x, int16_t y, const uint16_t* bmp, int16_t w, int16_t h) {
  if (_fb == nullptr || bmp == nullptr || w <= 0 || h <= 0) return;
  for (int r = 0; r < h; ++r) {
    const int dy = y + r;
    if (dy < 0 || dy >= PANEL_H) continue;
    int c0 = 0, c1 = w;
    if (x < 0) c0 = -x;
    if (x + w > PANEL_W) c1 = PANEL_W - x;
    if (c1 <= c0) continue;
    uint16_t* dst = _fb + (size_t)dy * PANEL_W + (x + c0);
    const uint16_t* src = bmp + (size_t)r * w + c0;
    memcpy(dst, src, (size_t)(c1 - c0) * 2);
  }
  _dirty = true;
}

void FbGfx::rawFillCircle(int16_t cx, int16_t cy, int16_t r, uint16_t c) {
  if (r <= 0) {
    rawPx(cx, cy, c);
    _dirty = true;
    return;
  }
  int x = 0, y = r, err = 1 - r;
  while (x <= y) {
    rawFillRect((int16_t)(cx - y), (int16_t)(cy - x), (int16_t)(2 * y + 1), 1, c);
    rawFillRect((int16_t)(cx - y), (int16_t)(cy + x), (int16_t)(2 * y + 1), 1, c);
    rawFillRect((int16_t)(cx - x), (int16_t)(cy - y), (int16_t)(2 * x + 1), 1, c);
    rawFillRect((int16_t)(cx - x), (int16_t)(cy + y), (int16_t)(2 * x + 1), 1, c);
    ++x;
    if (err < 0) {
      err += 2 * x + 1;
    } else {
      --y;
      err += 2 * (x - y) + 1;
    }
  }
}

void FbGfx::fillRect(int16_t x, int16_t y, int16_t w, int16_t h, uint16_t c) {
  if (w <= 0 || h <= 0) return;
  const int x0 = uiToPhys(x);
  const int y0 = uiToPhys(y);
  const int x1 = uiToPhys((int)x + w);
  const int y1 = uiToPhys((int)y + h);
  rawFillRect((int16_t)x0, (int16_t)y0, (int16_t)(x1 - x0), (int16_t)(y1 - y0), c);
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
  const int px = uiToPhys(cx);
  const int py = uiToPhys(cy);
  const int pr = uiToPhys(r);
  int x = pr, y = 0, err = 1 - pr;
  while (x >= y) {
    rawPx(px + x, py + y, c); rawPx(px + y, py + x, c);
    rawPx(px - y, py + x, c); rawPx(px - x, py + y, c);
    rawPx(px - x, py - y, c); rawPx(px - y, py - x, c);
    rawPx(px + y, py - x, c); rawPx(px + x, py - y, c);
    rawPx(px + x, py + y + 1, c); rawPx(px + y + 1, py + x, c);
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
  rawFillCircle((int16_t)uiToPhys(cx), (int16_t)uiToPhys(cy), (int16_t)uiToPhys(r), c);
}

void FbGfx::fillTriangle(int16_t x0, int16_t y0, int16_t x1, int16_t y1,
                         int16_t x2, int16_t y2, uint16_t c) {
  int px0 = uiToPhys(x0), py0 = uiToPhys(y0);
  int px1 = uiToPhys(x1), py1 = uiToPhys(y1);
  int px2 = uiToPhys(x2), py2 = uiToPhys(y2);
  if (py0 > py1) { int t = py0; py0 = py1; py1 = t; t = px0; px0 = px1; px1 = t; }
  if (py1 > py2) { int t = py1; py1 = py2; py2 = t; t = px1; px1 = px2; px2 = t; }
  if (py0 > py1) { int t = py0; py0 = py1; py1 = t; t = px0; px0 = px1; px1 = t; }
  const int total = py2 - py0;
  if (total <= 0) return;
  for (int yy = py0; yy <= py2; ++yy) {
    int xa, xb;
    const int d1 = py1 - py0;
    const int d2 = py2 - py0;
    xa = (d1 == 0) ? px0 : px0 + (int)(((long)(px1 - px0) * (yy - py0)) / (d1 ? d1 : 1));
    xb = (d2 == 0) ? px0 : px0 + (int)(((long)(px2 - px0) * (yy - py0)) / (d2 ? d2 : 1));
    if (yy >= py1) {
      const int d3 = py2 - py1;
      xa = (d3 == 0) ? px1 : px1 + (int)(((long)(px2 - px1) * (yy - py1)) / (d3 ? d3 : 1));
      xb = px0 + (int)(((long)(px2 - px0) * (yy - py0)) / (d2 ? d2 : 1));
    }
    if (xa > xb) { int t = xa; xa = xb; xb = t; }
    rawFillRect((int16_t)xa, (int16_t)yy, (int16_t)(xb - xa + 1), 1, c);
  }
}

void FbGfx::draw16bitRGBBitmap(int16_t x, int16_t y, const uint16_t* bmp,
                               int16_t w, int16_t h) {
  if (_fb == nullptr || bmp == nullptr || w <= 0 || h <= 0) return;
  const int x0 = uiToPhys(x), y0 = uiToPhys(y);
  const int x1 = uiToPhys((int)x + w), y1 = uiToPhys((int)y + h);
  const int pw = x1 - x0, ph = y1 - y0;
  if (pw <= 0 || ph <= 0) return;
  for (int r = 0; r < ph; ++r) {
    const int dy = y0 + r;
    if (dy < 0 || dy >= PANEL_H) continue;
    const int sr = (int)((long)r * h / ph);
    uint16_t* dst = _fb + (size_t)dy * PANEL_W;
    for (int i = 0; i < pw; ++i) {
      const int dx = x0 + i;
      if (dx < 0 || dx >= PANEL_W) continue;
      const int sc = (int)((long)i * w / pw);
      dst[dx] = bmp[(size_t)sr * w + sc];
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

static int16_t s_innerHalf[PANEL_H];
static int16_t s_outerHalf[PANEL_H];
static constexpr int kQuadDim = PANEL_CX + 1;   // 234 (abs(dx/dy) in 0..233)
static uint8_t* s_uQuad = nullptr;
static bool s_innerLutReady = false;

static uint8_t  s_aLut[256];
static uint8_t  s_tgLut[256];
static uint8_t  s_tbLut[256];
static uint16_t s_zeroOutLut[256];
static uint16_t s_bgOutLut[256];
static int16_t  s_lutEdgeGain = -1;
static uint32_t s_lutFastBg = 0xFFFFFFFFu;

static inline uint16_t blendEdgeFromU(uint16_t v, uint32_t a,
                                      uint32_t tg, uint32_t tb) {
  if (a > 0u) {
    const uint32_t tr = 31u;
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
  return (uint16_t)((v >> 8) | (v << 8));
}

// 超速红圈几何常量：按用户排版保存收窄至 20px 精致外圈光环 (R=213..233)，完全避开 HUD 且内圆 83.6% 走极速拷贝
static constexpr int32_t kEdgeInnerR  = 213;
static constexpr int32_t kEdgeOuterR  = 233;
static constexpr int32_t kEdgeInnerR2 = kEdgeInnerR * kEdgeInnerR;        // 45369
static constexpr int32_t kEdgeOuterR2 = kEdgeOuterR * kEdgeOuterR;        // 54289
static constexpr int32_t kEdgeSpanR2  = kEdgeOuterR2 - kEdgeInnerR2;      // 8920
static constexpr uint32_t kEdgeUScale = 1874u;                            // round(255 * 65536 / 8920)

static inline uint32_t edgeAlphaBaseFromU(uint32_t u) {
  // 20px 细环增强梯度：内缘平滑羽化，外沿 ~10px 饱满醒目（暗色/浅色主题均清晰）
  uint32_t quad = (u * u) >> 8;
  uint32_t alphaBase = (u * 140u + quad * 116u) >> 8;
  if (u > 190u) {
    alphaBase += (u - 190u) * 2u;
    if (alphaBase > 255u) alphaBase = 255u;
  }
  return alphaBase;
}

static void ensureInnerLut() {
  if (s_innerLutReady) return;
  constexpr int32_t kCy = PANEL_CY;
  constexpr int32_t kClipR2 = 235 * 235;  // 2px 越界余量防圆边黑缝，跳过四个黑角
  for (int y = 0; y < PANEL_H; ++y) {
    const int32_t dy = y - kCy;
    const int32_t dy2 = dy * dy;
    const int32_t remIn = kEdgeInnerR2 - dy2;
    if (remIn <= 0) {
      s_innerHalf[y] = -1;
    } else {
      int32_t r = 0;
      while ((r + 1) * (r + 1) <= remIn) ++r;
      s_innerHalf[y] = (int16_t)r;
    }
    const int32_t remOut = kClipR2 - dy2;
    if (remOut <= 0) {
      s_outerHalf[y] = -1;
    } else {
      int32_t r = 0;
      while ((r + 1) * (r + 1) <= remOut) ++r;
      if (r > PANEL_CX) r = PANEL_CX;
      s_outerHalf[y] = (int16_t)r;
    }
  }
  s_uQuad = (uint8_t*)heap_caps_malloc((size_t)kQuadDim * kQuadDim,
                                       MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
  if (s_uQuad == nullptr) {
    s_uQuad = (uint8_t*)malloc((size_t)kQuadDim * kQuadDim);
  }
  if (s_uQuad != nullptr) {
    for (int32_t ady = 0; ady < kQuadDim; ++ady) {
      const int32_t dy2 = ady * ady;
      uint8_t* row = s_uQuad + (size_t)ady * kQuadDim;
      for (int32_t adx = 0; adx < kQuadDim; ++adx) {
        const int32_t dist2 = adx * adx + dy2;
        if (dist2 <= kEdgeInnerR2) {
          row[adx] = 0u;
        } else {
          int32_t t = dist2 - kEdgeInnerR2;
          if (t > kEdgeSpanR2) t = kEdgeSpanR2;
          uint32_t u = ((uint32_t)t * kEdgeUScale) >> 16;
          if (u > 255u) u = 255u;
          row[adx] = (uint8_t)u;
        }
      }
    }
  }
  s_innerLutReady = true;
}

static void prepareEdgeFrameLuts(uint32_t edgeGain, uint16_t fastBg) {
  if (s_lutEdgeGain == (int16_t)edgeGain && s_lutFastBg == (uint32_t)fastBg) return;
  s_lutEdgeGain = (int16_t)edgeGain;
  s_lutFastBg = (uint32_t)fastBg;
  for (uint32_t u = 0u; u < 256u; ++u) {
    const uint32_t alphaBase = edgeAlphaBaseFromU(u);
    const uint32_t a = (alphaBase * edgeGain + 128u) >> 8;
    const uint32_t tg = (u > 215u) ? ((u - 215u) >> 3) : 1u;
    const uint32_t tb = (u > 215u) ? ((u - 215u) >> 4) : 1u;
    s_aLut[u] = (uint8_t)a;
    s_tgLut[u] = (uint8_t)tg;
    s_tbLut[u] = (uint8_t)tb;
    s_zeroOutLut[u] = blendEdgeFromU(0x0000u, a, tg, tb);
    s_bgOutLut[u]   = blendEdgeFromU(fastBg,  a, tg, tb);
  }
}

static inline uint16_t blendEdgePixel(uint16_t v, int32_t dist2,
                                      uint32_t edgeGain) {
  if (dist2 > kEdgeInnerR2) {
    int32_t t = dist2 - kEdgeInnerR2;
    if (t > kEdgeSpanR2) t = kEdgeSpanR2;
    uint32_t u = ((uint32_t)t * kEdgeUScale) >> 16;
    if (u > 255u) u = 255u;
    const uint32_t alphaBase = edgeAlphaBaseFromU(u);
    const uint32_t a = (alphaBase * edgeGain + 128u) >> 8;
    if (a > 0u) {
      const uint32_t tg = (u > 215u) ? ((u - 215u) >> 3) : 1u;
      const uint32_t tb = (u > 215u) ? ((u - 215u) >> 4) : 1u;
      return blendEdgeFromU(v, a, tg, tb);
    }
  }
  return (uint16_t)((v >> 8) | (v << 8));
}

void FbGfx::flushTaskEntry(void* arg) {
  static_cast<FbGfx*>(arg)->flushTaskLoop();
}

void FbGfx::flushTaskLoop() {
  SemaphoreHandle_t reqSem = static_cast<SemaphoreHandle_t>(_flushReqSem);
  SemaphoreHandle_t doneSem = static_cast<SemaphoreHandle_t>(_flushDoneSem);
  for (;;) {
    if (xSemaphoreTake(reqSem, portMAX_DELAY) == pdTRUE) {
      const uint16_t* src = _reqFb;
      const uint8_t edge = _reqEdge;
      const uint32_t t0 = micros();
      if (src != nullptr && panelIsDisplayOn()) {
        flushBufferBlocking(src, edge);
      }
      _lastAsyncFlushUs = (uint32_t)(micros() - t0);
      xSemaphoreGive(doneSem);
    }
  }
}

void FbGfx::waitFlushDone() {
  if (!_flushBusy || _flushDoneSem == nullptr) return;
  xSemaphoreTake(static_cast<SemaphoreHandle_t>(_flushDoneSem), portMAX_DELAY);
  _flushBusy = false;
}

void FbGfx::syncBackToFront() {
  waitFlushDone();
  if (_fbPool[_lastSubmittedIdx] != nullptr) {
    _drawIdx = _lastSubmittedIdx;
    _fb = _fbPool[_drawIdx];
  }
}

void FbGfx::flush() {
  if (!_dirty || _fb == nullptr || _band[0] == nullptr || _band[1] == nullptr) return;
  waitFlushDone();
  if (!panelIsDisplayOn()) return;
  _dirty = false;
  _lastSubmittedIdx = _drawIdx;
  const uint32_t t0 = micros();
  flushBufferBlocking(_fb, _edgeIntensity);
  _lastAsyncFlushUs = (uint32_t)(micros() - t0);
}

void FbGfx::flushAsync() {
  if (!_dirty || _fb == nullptr || _band[0] == nullptr || _band[1] == nullptr) return;
  if (!_asyncReady) {
    flush();
    return;
  }
  waitFlushDone();
  if (!panelIsDisplayOn()) return;
  const uint8_t submitIdx = _drawIdx;
  _lastSubmittedIdx = submitIdx;
  _reqFb = _fbPool[submitIdx];
  _reqEdge = _edgeIntensity;
  _dirty = false;
  // Swap drawing target to the idle buffer so Core 1 can draw frame N+1 while Core 0 flushes frame N
  _drawIdx = (uint8_t)(submitIdx ^ 1u);
  _fb = _fbPool[_drawIdx];
  _flushBusy = true;
  xSemaphoreGive(static_cast<SemaphoreHandle_t>(_flushReqSem));
}

void FbGfx::reblendFrontAsync() {
  if (!_dirty || _band[0] == nullptr || _band[1] == nullptr) return;
  const uint16_t* front = frontBuffer();
  if (front == nullptr) return;
  if (!_asyncReady) {
    waitFlushDone();
    if (!panelIsDisplayOn()) return;
    _dirty = false;
    const uint32_t t0 = micros();
    flushBufferBlocking(front, _edgeIntensity);
    _lastAsyncFlushUs = (uint32_t)(micros() - t0);
    return;
  }
  waitFlushDone();
  if (!panelIsDisplayOn()) return;
  _reqFb = front;
  _reqEdge = _edgeIntensity;
  _dirty = false;
  _flushBusy = true;
  xSemaphoreGive(static_cast<SemaphoreHandle_t>(_flushReqSem));
}

void FbGfx::flushBufferBlocking(const uint16_t* fbSrc, uint8_t edgeIntensity) {
  if (fbSrc == nullptr || _band[0] == nullptr || _band[1] == nullptr) return;
  if (!panelIsDisplayOn()) return;

  const uint32_t edgeGain = (uint32_t)edgeIntensity;
  constexpr int32_t kCx = PANEL_CX;
  constexpr int32_t kCy = PANEL_CY;
  uint16_t fastBg = 0x0000u;
  if (edgeGain > 0u) {
    ensureInnerLut();
    fastBg = fbSrc[(size_t)PANEL_CY * PANEL_W + 40];
    prepareEdgeFrameLuts(edgeGain, fastBg);
  }

  const bool fast = panelBeginFrame();
  int bi = 0;

  for (int y = 0; y < PANEL_H; y += BAND_H) {
    const int rows = (y + BAND_H > PANEL_H) ? (PANEL_H - y) : BAND_H;
    const uint16_t* src = fbSrc + (size_t)y * PANEL_W;
    uint16_t* dst = _band[fast ? bi : 0];

    if (edgeGain == 0u) {
      const uint32_t* s32 = (const uint32_t*)src;
      uint32_t* d32 = (uint32_t*)dst;
      const int n2 = (rows * PANEL_W) >> 1;   // PANEL_W=466 为偶数
      for (int i = 0; i < n2; ++i) {
        const uint32_t v = s32[i];
        d32[i] = ((v & 0x00FF00FFu) << 8) | ((v >> 8) & 0x00FF00FFu);
      }
    } else if (s_uQuad != nullptr) {
      for (int row = 0; row < rows; ++row) {
        const int yy = y + row;
        const int32_t ady = (yy >= kCy) ? (yy - kCy) : (kCy - yy);
        const uint8_t* uRow = s_uQuad + (size_t)ady * kQuadDim;
        const uint16_t* srcRow = src + (size_t)row * PANEL_W;
        uint16_t* dstRow = dst + (size_t)row * PANEL_W;
        const int16_t outHalf = s_outerHalf[yy];
        if (outHalf < 0) {
          memset(dstRow, 0, PANEL_W * sizeof(uint16_t));
          continue;
        }
        int oxL = (int)(kCx - outHalf);
        int oxR = (int)(kCx + outHalf);
        if (oxL < 0) oxL = 0;
        if (oxR > PANEL_W - 1) oxR = PANEL_W - 1;
        if (oxL > 0) memset(dstRow, 0, (size_t)oxL * sizeof(uint16_t));
        if (oxR + 1 < PANEL_W) {
          memset(dstRow + oxR + 1, 0, (size_t)(PANEL_W - 1 - oxR) * sizeof(uint16_t));
        }

        auto blendSpan = [&](int xFrom, int xToExcl) {
          for (int x = xFrom; x < xToExcl; ++x) {
            const uint16_t v = srcRow[x];
            const uint8_t u = uRow[(x >= kCx) ? (x - kCx) : (kCx - x)];
            if (v == 0u) {
              dstRow[x] = s_zeroOutLut[u];
            } else if (v == fastBg) {
              dstRow[x] = s_bgOutLut[u];
            } else {
              const uint32_t a = s_aLut[u];
              if (a == 0u) {
                dstRow[x] = (uint16_t)((v >> 8) | (v << 8));
              } else {
                dstRow[x] = blendEdgeFromU(v, a, s_tgLut[u], s_tbLut[u]);
              }
            }
          }
        };

        const int16_t half = s_innerHalf[yy];
        if (half <= 0) {
          blendSpan(oxL, oxR + 1);
        } else {
          int xL = (int)(kCx - half);
          int xR = (int)(kCx + half);
          if (xL < oxL) xL = oxL;
          if (xR > oxR) xR = oxR;
          blendSpan(oxL, xL);
          // 内圆无红光区域直接批量双像素字节交换 (跳过约 49% 屏幕像素)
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
          blendSpan(xR + 1, oxR + 1);
        }
      }
    } else {
      for (int row = 0; row < rows; ++row) {
        const int yy = y + row;
        const int32_t dy = yy - kCy;
        const int32_t dy2 = dy * dy;
        const uint16_t* srcRow = src + (size_t)row * PANEL_W;
        uint16_t* dstRow = dst + (size_t)row * PANEL_W;
        const int16_t half = s_innerHalf[yy];
        if (half <= 0) {
          for (int x = 0; x < PANEL_W; ++x) {
            const int32_t dx = x - kCx;
            dstRow[x] = blendEdgePixel(srcRow[x], dx * dx + dy2, edgeGain);
          }
        } else {
          int xL = (int)(kCx - half);
          int xR = (int)(kCx + half);
          if (xL < 0) xL = 0;
          if (xR > PANEL_W - 1) xR = PANEL_W - 1;
          for (int x = 0; x < xL; ++x) {
            const int32_t dx = x - kCx;
            dstRow[x] = blendEdgePixel(srcRow[x], dx * dx + dy2, edgeGain);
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
          for (int xr = xR + 1; xr < PANEL_W; ++xr) {
            const int32_t dx = xr - kCx;
            dstRow[xr] = blendEdgePixel(srcRow[xr], dx * dx + dy2, edgeGain);
          }
        }
      }
    }

    if (fast) {
      panelPushBand(dst, (uint32_t)rows * (uint32_t)PANEL_W, bi);
      bi ^= 1;
    } else {
      panelDrawBand(y, y + rows, dst);
    }
  }

  if (fast) {
    panelEndFrame();
  }
}

static FbGfx s_gfxObj;
FbGfx* gfx = &s_gfxObj;
