#pragma once
// ---------------------------------------------------------------------------
// 466x466 PSRAM 全屏帧缓冲 + GFX 兼容绘图子集
//   * 逻辑坐标 360x360 自动按 233/180 映射到 466x466 物理帧缓冲
//   * 字体/图标/位图/进度弧走 raw* 接口或直接写物理帧缓冲以获得原生清晰度
//   * flush() 阶段实时叠加 360° 边缘渐变超速红光，并通过双 DMA 缓冲推给 CO5300
// ---------------------------------------------------------------------------
#include <stdint.h>
#include "board_pins.h"

class FbGfx {
 public:
  bool begin();
  void flush();                 // 脏帧才推屏
  void markDirty() { _dirty = true; }
  void invalidate() { _dirty = true; }
  void setOverspeedEdge(uint8_t intensity);
  uint8_t overspeedEdge() const { return _edgeIntensity; }

  // 与 Arduino_GFX 同名接口 (逻辑坐标 360x360)
  void startWrite() {}
  void endWrite() {}
  void setRotation(uint8_t) {}
  void fillScreen(uint16_t c) { rawFillRect(0, 0, PANEL_W, PANEL_H, c); }
  void fillRect(int16_t x, int16_t y, int16_t w, int16_t h, uint16_t c);
  void drawRect(int16_t x, int16_t y, int16_t w, int16_t h, uint16_t c);
  void drawFastHLine(int16_t x, int16_t y, int16_t w, uint16_t c);
  void drawFastVLine(int16_t x, int16_t y, int16_t h, uint16_t c);
  void drawCircle(int16_t cx, int16_t cy, int16_t r, uint16_t c);
  void fillCircle(int16_t cx, int16_t cy, int16_t r, uint16_t c);
  void fillTriangle(int16_t x0, int16_t y0, int16_t x1, int16_t y1,
                    int16_t x2, int16_t y2, uint16_t c);
  void draw16bitRGBBitmap(int16_t x, int16_t y, const uint16_t* bmp,
                          int16_t w, int16_t h);

  // 物理坐标直写接口 (466x466，不做缩放)
  void rawFillRect(int16_t x, int16_t y, int16_t w, int16_t h, uint16_t c);
  void rawBlit(int16_t x, int16_t y, const uint16_t* bmp, int16_t w, int16_t h);
  void rawFillCircle(int16_t cx, int16_t cy, int16_t r, uint16_t c);

  uint16_t* buffer() { return _fb; }

 private:
  void rawPx(int16_t x, int16_t y, uint16_t c);
  uint16_t* _fb = nullptr;
  uint16_t* _band[2] = {nullptr, nullptr};
  bool _dirty = true;
  uint8_t _edgeIntensity = 0;
};

extern FbGfx* gfx;
