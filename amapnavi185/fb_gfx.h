#pragma once
// ---------------------------------------------------------------------------
// PSRAM 全屏帧缓冲 + GFX 兼容绘图子集
// (UI/字库/图标代码只用到这些图元; 每帧 flush 时按条带推给 ST77916)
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

  // 与 Arduino_GFX 同名接口 (本固件只用到这些)
  void startWrite() {}
  void endWrite() {}
  void setRotation(uint8_t) {}
  void fillScreen(uint16_t c) { fillRect(0, 0, SCREEN_W, SCREEN_H, c); }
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
  uint16_t* buffer() { return _fb; }

 private:
  void px(int16_t x, int16_t y, uint16_t c);
  uint16_t* _fb = nullptr;
  uint16_t* _band = nullptr;
  bool _dirty = true;
  uint8_t _edgeIntensity = 0;
};

extern FbGfx* gfx;
