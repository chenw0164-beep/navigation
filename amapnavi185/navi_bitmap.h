#pragma once
// ---------------------------------------------------------------------------
// FFE2 中文位图接收缓存 (协议 v2: 24 字节小端头 + payload <=480)
//   areaId: 1=当前道路 2=下一道路 3=播报 4=待机标题
// 与开源参考实现的差异: 固件按自己的圆屏排版放大/居中显示, 不再使用
// App 侧的 x/y (App 是按 320x240 横屏排的), 只取 w/h/fg/bg 与像素数据。
// ---------------------------------------------------------------------------
#include <stdint.h>
#include "display.h"

static constexpr int NAVI_AREA_COUNT     = 4;
static constexpr int NAVI_AREA_MAX_BYTES = 2048;
static constexpr int NAVI_CHUNK_PAYLOAD  = 480;

struct NaviBitmapArea {
  uint16_t x, y, w, h;
  uint16_t fg, bg;
  uint16_t bpr;
  uint8_t  bpp;               // 1=1bpp, 2=2bpp
  uint16_t chunkTotal;
  uint16_t chunkMask;
  uint8_t  buf[NAVI_AREA_MAX_BYTES];
  uint32_t contentHash;
  bool     valid;
  bool     dirty;
  bool     clearReq;

  // 分片暂存缓冲: 收齐整帧后再与当前内容哈希比对, 避免 3s 重复下发引发闪烁和无效重绘
  uint16_t rxX, rxY, rxW, rxH, rxBpr;
  uint8_t  rxBpp;
  uint16_t rxChunkTotal;
  uint16_t rxChunkMask;
  uint8_t  rxBuf[NAVI_AREA_MAX_BYTES];

  // 排版
  bool     useAnchor;
  int16_t  anchorCx;
  int16_t  anchorY;
  float    scale;

  // 上一次实际绘制范围
  uint16_t drawnX, drawnY, drawnW, drawnH, drawnBg;
  bool     drawnValid;
};

void naviBitmapInit();
void naviBitmapReset();
void naviBitmapSetColors(uint16_t primary, uint16_t secondary, uint16_t background);
bool naviBitmapFeed(const uint8_t* pkt, uint16_t len);
NaviBitmapArea* naviBitmapArea(int id);

// 设置排版锚点: 水平居中于 cx, 顶部 y, scale 缩放 (1.0=原始大小)
void naviBitmapSetAnchor(int id, int cx, int y, float scale);
void naviBitmapClearAnchor(int id);

// 把脏区域画到屏幕; force=true 强制重画
bool naviBitmapFlush(int id, bool force = false);
void naviBitmapForget(int id);   // 让下一次 flush 重画(不改变数据)
