#pragma once
// ---------------------------------------------------------------------------
// 466x466 PSRAM 双全屏帧缓冲 + Core0 异步 QSPI 刷屏 + GFX 兼容绘图子集
//   * 逻辑坐标 360x360 自动按 233/180 映射到 466x466 物理帧缓冲
//   * 字体/图标/位图/进度弧走 raw* 接口或直接写物理帧缓冲以获得原生清晰度
//   * flushAsync(): Core1 绘下一帧与 Core0 字节交换/超速红光/QSPI DMA 推屏双核并行
// ---------------------------------------------------------------------------
#include <stdint.h>
#include "board_pins.h"

class FbGfx {
 public:
  bool begin();
  void flush();                 // 同步刷屏 (非全屏重绘页 / 启动页 / 关机弧)
  void flushAsync();            // 双核异步刷屏 (全屏重绘页: 交换前后缓冲并交由 Core0 推屏)
  void reblendFrontAsync();     // 地图静止但超速红光脉动时，复刷当前前台帧缓冲而不切换回旧后缓冲
  void waitFlushDone();         // 等待 Core0 刷屏完成 (SPI2 调光/熄屏/切页/截屏前调用)
  void syncBackToFront();       // 等待刷完并将绘图指针切回前台帧，供叠加关机弧使用
  bool isAsyncReady() const { return _asyncReady; }
  uint32_t lastAsyncFlushUs() const { return _lastAsyncFlushUs; }
  void markDirty() { _dirty = true; }
  void invalidate() { _dirty = true; }
  bool isDirty() const { return _dirty; }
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
  const uint16_t* frontBuffer() const { return _fbPool[_lastSubmittedIdx] ? _fbPool[_lastSubmittedIdx] : _fb; }

 private:
  void rawPx(int16_t x, int16_t y, uint16_t c);
  void flushBufferBlocking(const uint16_t* fbSrc, uint8_t edgeIntensity);
  static void flushTaskEntry(void* arg);
  void flushTaskLoop();

  uint16_t* _fb = nullptr;
  uint16_t* _fbPool[2] = {nullptr, nullptr};
  uint8_t _drawIdx = 0;
  uint8_t _lastSubmittedIdx = 0;
  uint16_t* _band[2] = {nullptr, nullptr};
  bool _dirty = true;
  uint8_t _edgeIntensity = 0;

  bool _asyncReady = false;
  bool _flushBusy = false;
  void* _flushTask = nullptr;
  void* _flushReqSem = nullptr;
  void* _flushDoneSem = nullptr;
  const uint16_t* volatile _reqFb = nullptr;
  volatile uint8_t _reqEdge = 0;
  volatile uint32_t _lastAsyncFlushUs = 0;
};

extern FbGfx* gfx;
