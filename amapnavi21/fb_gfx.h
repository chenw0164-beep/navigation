#pragma once
// ---------------------------------------------------------------------------
// 全屏帧缓冲 + GFX 兼容绘图子集 (双帧缓冲)
//   * 面板有 2 块 PSRAM 帧缓冲: 只往后台那块画, 画完切前台扫描 -> 不撕裂
//   * 每帧只把改动区域(脏矩形)镜像到另一块, 两块内容保持一致
//   * 对外接口使用 **逻辑坐标 360x360**, 内部按 4/3 放大到 480x480
//   * 字库/图标走 raw* 接口, 自己给物理坐标(按物理尺寸渲染才清晰)
// ---------------------------------------------------------------------------
#include <stdint.h>
#include "board_pins.h"

class FbGfx {
 public:
  bool begin();
  void flush();                 // 镜像脏矩形 + 切换扫描缓冲
  void markDirty() { _dirty = true; }
  void invalidate() { _dirty = true; }
  uint32_t lastFlushUs() const { return _lastFlushUs; }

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
  // 物理坐标 (480 空间), 不做任何缩放
  void rawFillRect(int16_t x, int16_t y, int16_t w, int16_t h, uint16_t c);
  void rawBlit(int16_t x, int16_t y, const uint16_t* bmp, int16_t w, int16_t h);
  // 从同尺寸(PANEL_W 跨度)的模板缓冲拷一块回来, 用于擦掉指针
  void rawCopyFrom(const uint16_t* src, int16_t x, int16_t y, int16_t w, int16_t h);
  // 单像素混合 (alpha 0..255), 用于圆边抗锯齿
  void rawBlend(int16_t x, int16_t y, uint16_t c, uint8_t alpha);

  uint16_t* buffer() { return _draw; }   // 当前绘制目标 (内容 = 最新)

 private:
  void px(int16_t x, int16_t y, uint16_t c);
  void markDirty(int x, int y, int w, int h);

  uint16_t* _fbs[2] = {nullptr, nullptr};
  uint16_t* _draw = nullptr;      // 当前绘制目标
  int _idx = 0;                   // _draw 在 _fbs 里的下标
  bool _dirty = true;
  uint32_t _lastFlushUs = 0;
  // 脏矩形 (物理坐标, x1/y1 开区间)
  int _dx0 = 0, _dy0 = 0, _dx1 = 0, _dy1 = 0;
  bool _hasDirty = false;
};

extern FbGfx* gfx;
