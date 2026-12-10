// ---------------------------------------------------------------------------
// 码表页 (第三屏) — 1.75 寸 GPS 码表移植到 2.1 寸 480x480 圆屏
//   深蓝底 #0B1B45 · 蓝紫刻度带 #3C55A4 · 270° 表盘(135°->405°) · 0-180km/h
//   每 2km/h 一格, 每 20 带数字; 140 以上红区; 橙红渐变指针 30 段
// 坐标约定 (坑, 别踩):
//   gfx->fillRect / fillTriangle / fillCircle 收 **逻辑 360 坐标**, 内部按 4/3 放大;
//   gfx->rawFillRect / rawBlit / rawCopyFrom 收 **物理 480 坐标**。
//   navi_text 全部逻辑坐标(px 也是逻辑值, 内部换物理字库)。
//   本文件主体用逻辑坐标, 只有清底和模板还原用物理坐标。
//
// 刷新策略: 静态表盘渲染一次存进 PSRAM 模板; 每次只还原指针扫过的矩形 +
// 画新指针 + 必要时重画数字。双缓冲下脏矩形很小, 不会撕裂。
// ---------------------------------------------------------------------------
#include "ui_speedo.h"

#include <Arduino.h>
#include <math.h>
#include <string.h>
#include <stdio.h>

#include "display.h"
#include "fb_gfx.h"
#include "navi_text.h"
#include "board_pins.h"

// 逻辑坐标常量 (360 空间)
static constexpr int   CX = 180, CY = 180;              // 圆心
static constexpr int   VMAX    = 180;
static constexpr float A0_DEG  = 135.0f;                // 起点(左下)
static constexpr float SWEEP   = 270.0f;
static constexpr int   BAND_R  = 159, BAND_W = 22;      // 物理 212 / 29, 外沿 227 贴圆边
static constexpr int   TICK_OUT = 137;
static constexpr int   TICK_IN_MAJOR = 126;
static constexpr int   TICK_IN_MID   = 134;
static constexpr int   TICK_IN_MIN   = 137;
static constexpr int   LABEL_R = 102;
static constexpr int   RED_FROM = 140;
// 真实感指针: 从表心转出, 由粗到细, 带配重尾巴和轴帽
static constexpr int   ND_TAIL = -30, ND_BASE = 13, ND_TIP = 132;
static constexpr float ND_WTAIL = 5.0f, ND_WBASE = 8.0f, ND_WTIP = 1.2f;
static constexpr int   HUB_R = 12, HUB_IN = 4;
static constexpr int   NUM_CY = 247;                    // 大字中心 y (挪到下方缺口)

static inline int sxf(int v) { return (v * UI_SCALE_N + UI_SCALE_D / 2) / UI_SCALE_D; }

// 颜色 (RGB565)
static inline uint16_t c565(uint8_t r, uint8_t g, uint8_t b) {
  return (uint16_t)(((r & 0xF8) << 8) | ((g & 0xFC) << 3) | (b >> 3));
}
static const uint16_t C_BG      = c565(0x0B, 0x1B, 0x45);
static const uint16_t C_BAND    = c565(0x3C, 0x55, 0xA4);
static const uint16_t C_RED     = c565(0xE8, 0x39, 0x4B);
static const uint16_t C_TICK    = c565(0x9F, 0xB6, 0xE8);
static const uint16_t C_TICK_HI = c565(0xFF, 0xFF, 0xFF);
static const uint16_t C_LABEL   = c565(0xDC, 0xE7, 0xFA);
static const uint16_t C_LABEL_R = c565(0xFF, 0x8A, 0x96);
static const uint16_t C_NEEDLE0 = c565(0xFF, 0x8A, 0x1E);
static const uint16_t C_NEEDLE1 = c565(0xFF, 0x2D, 0x2D);
static const uint16_t C_SUB     = c565(0x8F, 0xA6, 0xCC);
static const uint16_t C_WHITE   = c565(0xFF, 0xFF, 0xFF);

static uint16_t* s_tpl = nullptr;      // 静态表盘模板 (480x480)
static bool  s_ready = false;
static int   s_lastShown = -9999;
static float s_lastV = -9999.0f;      // 上一次画的数值
static bool  s_hasNeedle = false;
static int   s_nx0 = 0, s_ny0 = 0, s_nx1 = 0, s_ny1 = 0;   // 旧指针包围盒

static inline float angOf(float v) {
  if (v < 0) v = 0;
  if (v > VMAX) v = VMAX;
  return (A0_DEG + v * (SWEEP / VMAX)) * 0.0174532925f;
}

static inline void tri(int x0, int y0, int x1, int y1, int x2, int y2, uint16_t c) {
  gfx->fillTriangle((int16_t)x0, (int16_t)y0, (int16_t)x1, (int16_t)y1,
                    (int16_t)x2, (int16_t)y2, c);
}

// 一段"径向粗线"(刻度/指针)
static void radialSeg(float a, float r0, float r1, float halfW, uint16_t c) {
  const float ca = cosf(a), sa = sinf(a);
  const float nx = -sa * halfW, ny = ca * halfW;
  const int x0 = (int)lrintf(CX + ca * r0 + nx), y0 = (int)lrintf(CY + sa * r0 + ny);
  const int x1 = (int)lrintf(CX + ca * r0 - nx), y1 = (int)lrintf(CY + sa * r0 - ny);
  const int x2 = (int)lrintf(CX + ca * r1 - nx), y2 = (int)lrintf(CY + sa * r1 - ny);
  const int x3 = (int)lrintf(CX + ca * r1 + nx), y3 = (int)lrintf(CY + sa * r1 + ny);
  tri(x0, y0, x1, y1, x2, y2, c);
  tri(x0, y0, x2, y2, x3, y3, c);
}

// 环形扇区(刻度带)
// 物理坐标画一根径向刻度线 (逐点填充, 不会再出现长短不一)
static void tickLinePhys(float a, int rIn, int rOut, int w, uint16_t c) {
  const float ca = cosf(a), sa = sinf(a);
  const int px = PANEL_W / 2, py = PANEL_H / 2;      // 物理圆心 (240,240)
  const int half = w / 2;
  for (int r = rIn; r <= rOut; ++r) {
    const int x = (int)lrintf(px + ca * r);
    const int y = (int)lrintf(py + sa * r);
    gfx->rawFillRect((int16_t)(x - half), (int16_t)(y - half), (int16_t)w, (int16_t)w, c);
  }
}

static void arcBand(float a0, float a1, float rIn, float rOut, uint16_t c) {
  // 按弧长决定分段: 每段约 6px。段太短(<1px)会被栅格化丢掉, 刻度就会断成点
  const float arcPx = fabsf(a1 - a0) * rOut;
  int N = (int)(arcPx / 6.0f);
  if (N < 1) N = 1;
  if (N > 12) N = 12;
  for (int i = 0; i < N; ++i) {
    const float aa = a0 + (a1 - a0) * i / N;
    const float ab = a0 + (a1 - a0) * (i + 1) / N;
    const float caa = cosf(aa), saa = sinf(aa), cab = cosf(ab), sab = sinf(ab);
    const int x0 = (int)lrintf(CX + caa * rIn),  y0 = (int)lrintf(CY + saa * rIn);
    const int x1 = (int)lrintf(CX + caa * rOut), y1 = (int)lrintf(CY + saa * rOut);
    const int x2 = (int)lrintf(CX + cab * rOut), y2 = (int)lrintf(CY + sab * rOut);
    const int x3 = (int)lrintf(CX + cab * rIn),  y3 = (int)lrintf(CY + sab * rIn);
    tri(x0, y0, x1, y1, x2, y2, c);
    tri(x0, y0, x2, y2, x3, y3, c);
  }
}

// 表盘刻度数字 (navi_text 要逻辑坐标, 这里 0.75 折算)
static void dialLabel(int v) {
  const float a = angOf((float)v);
  const float x = CX + cosf(a) * LABEL_R;
  const float y = CY + sinf(a) * LABEL_R;
  char buf[8];
  snprintf(buf, sizeof(buf), "%d", v);
  const int lx = (int)lrintf(x);
  const int ly = (int)lrintf(y) - 10;               // 20 号字, 上沿 = 中心 - 10
  naviDrawTextCenter(buf, lx, ly, 20, v >= RED_FROM ? C_LABEL_R : C_LABEL, C_BG);
}

// 指针: 沿半径逐像素铺 (三角形画细长条会漏行 -> 指针看着断开)
//   物理坐标: 表心(240,240), 尾巴 -40 -> 根部 17 -> 尖 176
static void drawNeedle(float v) {
  const float a = angOf(v);
  const float ca = cosf(a), sa = sinf(a);
  const int pcx = PANEL_W / 2, pcy = PANEL_H / 2;

  const int rTail = ND_TAIL * UI_SCALE_N / UI_SCALE_D;   // -40
  const int rBase = ND_BASE * UI_SCALE_N / UI_SCALE_D;   // 17
  const int rTip  = ND_TIP  * UI_SCALE_N / UI_SCALE_D;   // 176

  // 配重尾巴
  for (int r = rTail; r <= rBase; ++r) {
    const float t = (float)(r - rTail) / (float)(rBase - rTail);
    const int w = (int)lrintf(7.0f + (11.0f - 7.0f) * t);
    const int x = (int)lrintf(pcx + ca * r), y = (int)lrintf(pcy + sa * r);
    gfx->rawFillRect((int16_t)(x - w / 2), (int16_t)(y - w / 2), (int16_t)w, (int16_t)w,
                     c565(0x2C, 0x3B, 0x66));
  }

  // 主体: 由粗到细, 橙 -> 红
  for (int r = rBase; r <= rTip; ++r) {
    const float t = (float)(r - rBase) / (float)(rTip - rBase);
    const int w = (int)lrintf(11.0f + (2.5f - 11.0f) * t);
    const int k = (int)(t * 255.0f);
    const uint16_t c = c565(0xFF,
                            (uint8_t)(0x8A + (0x2D - 0x8A) * k / 255),
                            (uint8_t)(0x1E + (0x2D - 0x1E) * k / 255));
    const int x = (int)lrintf(pcx + ca * r), y = (int)lrintf(pcy + sa * r);
    gfx->rawFillRect((int16_t)(x - w / 2), (int16_t)(y - w / 2), (int16_t)w, (int16_t)w, c);
  }

  // 轴帽
  gfx->fillCircle(CX, CY, HUB_R, c565(0x15, 0x24, 0x49));
  gfx->drawCircle(CX, CY, HUB_R, c565(0x3C, 0x55, 0xA4));
  gfx->fillCircle(CX, CY, HUB_IN, c565(0xFF, 0x8A, 0x1E));

  // 包围盒 (逻辑坐标, 供擦除)
  const float xA = CX + ca * (float)ND_TAIL, yA = CY + sa * (float)ND_TAIL;
  const float xB = CX + ca * (float)ND_TIP,  yB = CY + sa * (float)ND_TIP;
  const int pad = 14 + HUB_R + 3;
  s_nx0 = (int)floorf(fminf(xA, xB)) - pad;
  s_ny0 = (int)floorf(fminf(yA, yB)) - pad;
  s_nx1 = (int)ceilf(fmaxf(xA, xB)) + pad;
  s_ny1 = (int)ceilf(fmaxf(yA, yB)) + pad;
  s_hasNeedle = true;
}

// 大字车速 + km/h
static void drawNumber(float spd, bool valid) {
  char buf[8];
  if (valid) snprintf(buf, sizeof(buf), "%d", (int)lrintf(spd));
  else       snprintf(buf, sizeof(buf), "--");
  // 先清掉字号/位数变化留下的残影 (字库只画墨迹覆盖的列, 不清底会留碎片)
  gfx->fillRect(127, 196, 106, 96, C_BG);

  // 三位数用 56 号 (物理 75), 否则会和下方 180 刻度数字打架
  const int px = (valid && (int)lrintf(spd) >= 100) ? 56 : 72;
  naviDrawTextCenter(buf, CX, NUM_CY - px / 2, px, C_WHITE, C_BG);
  naviDrawTextCenter("km/h", CX, NUM_CY + 46, 20, C_SUB, C_BG);
}

// 环带: 逐像素抗锯齿 (多边形栅格化的顶点取整会产生 1px 台阶, 就是"锯齿")
static void drawBandAA() {
  const float cx = PANEL_W * 0.5f, cy = PANEL_H * 0.5f;
  const float rOut = (BAND_R + BAND_W / 2) * UI_SCALE_N / (float)UI_SCALE_D;
  const float rIn  = (BAND_R - BAND_W / 2) * UI_SCALE_N / (float)UI_SCALE_D;

  for (int y = 0; y < PANEL_H; ++y) {
    const float dy = (float)y + 0.5f - cy;
    if (fabsf(dy) > rOut + 1.0f) continue;
    for (int x = 0; x < PANEL_W; ++x) {
      const float dx = (float)x + 0.5f - cx;
      const float r = sqrtf(dx * dx + dy * dy);
      if (r > rOut + 1.0f || r < rIn - 1.0f) continue;

      float cov = 1.0f;
      if (r > rOut - 1.0f) cov *= (rOut - r + 0.5f);
      if (r < rIn + 1.0f)  cov *= (r - rIn + 0.5f);
      if (cov <= 0.02f) continue;
      if (cov > 1.0f) cov = 1.0f;

      float deg = atan2f(dy, dx) * 57.2957795f;
      if (deg < 0.0f) deg += 360.0f;
      if (deg > 45.0f && deg < 135.0f) continue;           // 270° 缺口
      const bool red = (deg >= 345.0f) || (deg <= 45.0f);  // 红区 140-180
      gfx->rawBlend((int16_t)x, (int16_t)y, red ? C_RED : C_BAND, (uint8_t)(cov * 255.0f));
    }
  }
}

static void drawDialStatic() {
  gfx->rawFillRect(0, 0, PANEL_W, PANEL_H, C_BG);

  drawBandAA();
  // 刻度线
  // 刻度线 (物理坐标逐点画, 长短粗细一致)
  for (int v = 0; v <= VMAX; v += 2) {
    const bool major = (v % 20 == 0);
    const bool mid   = (v % 10 == 0);
    const int rIn = major ? (TICK_IN_MAJOR * 4 / 3) : (mid ? (TICK_IN_MID * 4 / 3) : (TICK_IN_MIN * 4 / 3));
    const int wpx = major ? 5 : (mid ? 4 : 3);
    const uint16_t c = (v >= RED_FROM) ? c565(0xFF, 0x7C, 0x88)
                                       : (major ? C_TICK_HI : C_TICK);
    tickLinePhys(angOf((float)v), rIn, TICK_OUT * 4 / 3, wpx, c);
  }
  // 数字
  for (int v = 0; v <= VMAX; v += 20) dialLabel(v);
}

void uiSpeedoEnter() {
  if (s_tpl == nullptr) {
    s_tpl = (uint16_t*)heap_caps_malloc((size_t)PANEL_W * PANEL_H * 2,
                                        MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
    if (s_tpl != nullptr) Serial.printf("[SPEEDO] 模板 %p (%u B)\n", s_tpl, (unsigned)(PANEL_W * PANEL_H * 2));
  }
  drawDialStatic();
  if (s_tpl != nullptr) {
    memcpy(s_tpl, gfx->buffer(), (size_t)PANEL_W * PANEL_H * 2);
  }
  s_hasNeedle = false;
  s_lastShown = -9999;
  drawNeedle(0.0f);
  drawNumber(0.0f, false);
  s_lastShown = -1;          // 下一次 update 会重画数字
  s_ready = true;
}

void uiSpeedoUpdate(float spd) {
  if (!s_ready) { uiSpeedoEnter(); return; }
  const bool valid = (spd >= 0.0f);
  const float v = valid ? spd : 0.0f;
  const int shown = valid ? (int)lrintf(v) : -1;
  // 车速几乎没变就什么都不用画 (UI 每 25ms 调一次)
  if (fabsf(v - s_lastV) < 0.6f && shown == s_lastShown) return;
  s_lastV = v;

  // 1) 还原旧指针扫过的区域 (从静态模板)
  if (s_hasNeedle && s_tpl != nullptr) {
    const int px0 = sxf(s_nx0), py0 = sxf(s_ny0);
    gfx->rawCopyFrom(s_tpl, (int16_t)px0, (int16_t)py0,
                     (int16_t)(sxf(s_nx1) - px0 + 1), (int16_t)(sxf(s_ny1) - py0 + 1));
  }

  // 2) 画新指针
  drawNeedle(v);

  // 3) 数字每次都重画 (指针擦除框可能压到它, 反正只有 1~2ms)
  s_lastShown = shown;
  drawNumber(v, valid);
}
