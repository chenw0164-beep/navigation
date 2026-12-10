// ---------------------------------------------------------------------------
// 码表页 (第三屏) —— 汽车仪表盘风格
//   深蓝底 #0B1B45 · 蓝紫刻度带 #3C55A4 · 270° 表盘(135°->405°) · 0-180km/h
//   每 2km/h 一格, 每 20 带数字; 140 以上红区; 橙红锥形指针 + 配重尾 + 轴帽
//
//   本板是 360x360 QSPI 屏, 逻辑坐标 == 物理坐标, 不需要 4/3 放大。
//   刷新策略: 静态表盘画一次存进 PSRAM 模板; 每次只还原指针扫过的矩形 +
//             重画指针 + 重画数字, 然后整帧推屏 (QSPI 80MHz 约 6.5ms)。
// ---------------------------------------------------------------------------
#include "ui_speedo.h"

#include <Arduino.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>

#include "board_pins.h"
#include "display.h"
#include "fb_gfx.h"
#include "navi_text.h"

namespace {

// ---- 几何 (逻辑=物理, 圆心 180,180) ----
constexpr int   CX = SCREEN_W / 2, CY = SCREEN_H / 2;
constexpr int   VMAX = 180;
constexpr float A0_DEG = 135.0f;
constexpr float SWEEP_DEG = 270.0f;
constexpr int   RED_FROM = 140;

constexpr int   BAND_R = 159, BAND_W = 22;      // 外沿 170 = 安全半径
constexpr int   TICK_OUT = 148;
constexpr int   TICK_IN_MAJOR = 126, TICK_IN_MID = 134, TICK_IN_MIN = 137;
constexpr int   LABEL_R = 110;

// 指针: 从表心转出, 由粗到细, 带配重尾和轴帽
constexpr int   ND_TAIL = -30, ND_BASE = 13, ND_TIP = 132;
constexpr float ND_WTAIL = 5.5f, ND_WBASE = 8.0f, ND_WTIP = 2.0f;
constexpr int   HUB_R = 12, HUB_IN = 4;
constexpr int   NUM_CY = 247;                   // 大字中心 y (下方缺口处)

// ---- 颜色 ----
inline uint16_t c565(uint8_t r, uint8_t g, uint8_t b) { return rgb565(r, g, b); }
const uint16_t C_BG   = c565(0x0B, 0x1B, 0x45);
const uint16_t C_BAND = c565(0x3C, 0x55, 0xA4);
const uint16_t C_RED  = c565(0xE8, 0x39, 0x4B);
const uint16_t C_TICK = c565(0x9F, 0xB6, 0xE8);
const uint16_t C_TICK_HI = c565(0xFF, 0xFF, 0xFF);
const uint16_t C_LABEL = c565(0xDC, 0xE7, 0xFA);
const uint16_t C_LABEL_RED = c565(0xFF, 0x8A, 0x96);
const uint16_t C_SUB = c565(0x8F, 0xA6, 0xCC);
const uint16_t C_WHITE = 0xFFFF;

// ---- 状态 ----
uint16_t* s_tmpl = nullptr;     // 静态表盘模板 (PSRAM)
int  s_nx0 = 0, s_ny0 = 0, s_nx1 = 0, s_ny1 = 0;
bool s_hasNeedle = false;
bool s_hasNum = false;
int  s_nbx0 = 0, s_nby0 = 0, s_nbx1 = 0, s_nby1 = 0;
float s_lastV = -9999.0f;
int   s_lastShown = -9999;

// 逻辑角度 (canvas: 0°=右, 正=顺时针)
inline float angOf(float v) {
  if (v < 0) v = 0;
  if (v > VMAX) v = VMAX;
  return (A0_DEG + v / VMAX * SWEEP_DEG) * 3.14159265f / 180.0f;
}

inline uint16_t* fb() { return gfx->buffer(); }

// 单像素混合 (圆边抗锯齿)
inline void blendPx(int x, int y, uint16_t c, int a) {
  if ((unsigned)x >= (unsigned)SCREEN_W || (unsigned)y >= (unsigned)SCREEN_H) return;
  if (a <= 0) return;
  uint16_t* p = fb() + y * SCREEN_W + x;
  if (a >= 255) { *p = c; return; }
  const uint16_t d = *p;
  const int ia = 255 - a;
  const int r = (((c >> 11) & 0x1F) * a + ((d >> 11) & 0x1F) * ia) / 255;
  const int g = (((c >> 5) & 0x3F) * a + ((d >> 5) & 0x3F) * ia) / 255;
  const int b = ((c & 0x1F) * a + (d & 0x1F) * ia) / 255;
  *p = (uint16_t)((r << 11) | (g << 5) | b);
}

// 环带: 逐像素抗锯齿 (多边形栅格化的顶点取整会产生 1px 台阶, 就是"锯齿")
void drawBandAA() {
  const float rOut = (float)(BAND_R + BAND_W / 2);
  const float rIn  = (float)(BAND_R - BAND_W / 2);
  for (int y = 0; y < SCREEN_H; ++y) {
    const float dy = (float)y + 0.5f - (float)CY;
    if (fabsf(dy) > rOut + 1.0f) continue;
    for (int x = 0; x < SCREEN_W; ++x) {
      const float dx = (float)x + 0.5f - (float)CX;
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
      blendPx(x, y, red ? C_RED : C_BAND, (int)(cov * 255.0f));
    }
  }
}

// 一根径向刻度线 (逐点填充, 长短粗细一致)
void tickLine(float a, int rIn, int rOut, int w, uint16_t c) {
  const float ca = cosf(a), sa = sinf(a);
  const int half = w / 2;
  for (int r = rIn; r <= rOut; ++r) {
    const int x = (int)lrintf((float)CX + ca * r);
    const int y = (int)lrintf((float)CY + sa * r);
    gfx->fillRect((int16_t)(x - half), (int16_t)(y - half), (int16_t)w, (int16_t)w, c);
  }
}

void drawDialStatic() {
  gfx->fillScreen(C_BG);
  drawBandAA();

  for (int v = 0; v <= VMAX; v += 2) {
    const bool major = (v % 20 == 0);
    const bool mid   = (v % 10 == 0);
    const int rIn = major ? TICK_IN_MAJOR : (mid ? TICK_IN_MID : TICK_IN_MIN);
    const int wpx = major ? 4 : (mid ? 3 : 2);
    const uint16_t c = (v >= RED_FROM) ? c565(0xFF, 0x7C, 0x88)
                                       : (major ? C_TICK_HI : C_TICK);
    tickLine(angOf((float)v), rIn, TICK_OUT, wpx, c);
  }

  char buf[8];
  for (int v = 0; v <= VMAX; v += 20) {
    snprintf(buf, sizeof(buf), "%d", v);
    const float a = angOf((float)v);
    const int x = (int)lrintf(CX + cosf(a) * (float)LABEL_R);
    const int y = (int)lrintf(CY + sinf(a) * (float)LABEL_R);
    naviDrawTextCenter(buf, x, y - 10, 20,
                       (v >= RED_FROM) ? C_LABEL_RED : C_LABEL, C_BG);
  }
}

// 指针: 逐像素按覆盖率混合 (边缘抗锯齿, 锥形由粗到细, 带配重尾)
void drawNeedle(float v) {
  const float a = angOf(v);
  const float ca = cosf(a), sa = sinf(a);

  for (int y = s_ny0; y < s_ny1; ++y) {
    const float dy = (float)y + 0.5f - (float)CY;
    for (int x = s_nx0; x < s_nx1; ++x) {
      const float dx = (float)x + 0.5f - (float)CX;
      const float along = dx * ca + dy * sa;              // 沿指针方向
      if (along < (float)ND_TAIL || along > (float)ND_TIP) continue;
      const float perp = fabsf(-dx * sa + dy * ca);       // 离中心线距离

      float w, cov;
      uint16_t c;
      if (along < (float)ND_BASE) {                       // 配重尾巴
        const float t = (along - (float)ND_TAIL) / (float)(ND_BASE - ND_TAIL);
        w = 4.0f + 4.0f * t;
        c = c565(0x2C, 0x3B, 0x66);
      } else {                                            // 主体: 粗 -> 细, 橙 -> 红
        const float t = (along - (float)ND_BASE) / (float)(ND_TIP - ND_BASE);
        w = 8.0f + (2.0f - 8.0f) * t;
        const int k = (int)(t * 255.0f);
        c = c565(0xFF,
                 (uint8_t)(0x8A + (0x2D - 0x8A) * k / 255),
                 (uint8_t)(0x1E + (0x2D - 0x1E) * k / 255));
      }
      cov = w * 0.5f - perp + 0.5f;
      if (cov <= 0.0f) continue;
      if (cov > 1.0f) cov = 1.0f;
      blendPx(x, y, c, (int)(cov * 255.0f));
    }
  }

  // 轴帽
  gfx->fillCircle(CX, CY, HUB_R, c565(0x15, 0x24, 0x49));
  gfx->drawCircle(CX, CY, HUB_R, c565(0x3C, 0x55, 0xA4));
  gfx->fillCircle(CX, CY, HUB_IN, c565(0xFF, 0x8A, 0x1E));
}

void drawNumber(float v) {
  const bool valid = (v >= 0.0f);
  char buf[8];
  if (valid) snprintf(buf, sizeof(buf), "%d", (int)lrintf(v));
  else       snprintf(buf, sizeof(buf), "--");

  // 先清掉字号/位数变化留下的残影
  gfx->fillRect(127, 196, 106, 96, C_BG);

  // 三位数用 56 号, 否则会和下方 180 刻度数字打架
  const int px = (valid && (int)lrintf(v) >= 100) ? 56 : 72;
  naviDrawTextCenter(buf, CX, NUM_CY - px / 2, px, C_WHITE, C_BG);
  naviDrawTextCenter("km/h", CX, NUM_CY + 46, 20, C_SUB, C_BG);
}

// 从模板还原一块 (逻辑坐标 == 物理坐标)
void restoreBox(int x0, int y0, int x1, int y1) {
  if (!s_tmpl) return;
  if (x0 < 0) x0 = 0;
  if (y0 < 0) y0 = 0;
  if (x1 > SCREEN_W) x1 = SCREEN_W;
  if (y1 > SCREEN_H) y1 = SCREEN_H;
  if (x1 <= x0 || y1 <= y0) return;
  for (int y = y0; y < y1; ++y) {
    memcpy(fb() + y * SCREEN_W + x0, s_tmpl + y * SCREEN_W + x0,
           (size_t)(x1 - x0) * 2);
  }
}

}  // namespace

// ---------------------------------------------------------------------------
void uiSpeedoEnter() {
  if (!s_tmpl) {
    s_tmpl = (uint16_t*)ps_malloc((size_t)SCREEN_W * SCREEN_H * 2);
    if (!s_tmpl) Serial.println("[SPEEDO] 模板内存不足!");
    else Serial.printf("[SPEEDO] 模板 %p (%u B)\n", s_tmpl,
                       (unsigned)(SCREEN_W * SCREEN_H * 2));
  }
  drawDialStatic();
  drawNumber(-1.0f);
  if (s_tmpl) memcpy(s_tmpl, fb(), (size_t)SCREEN_W * SCREEN_H * 2);
  s_hasNeedle = false;
  s_hasNum = false;
  s_lastV = -9999.0f;
  s_lastShown = -9999;
  gfx->markDirty();
}

void uiSpeedoUpdate(float spdKmh) {
  if (!s_tmpl) { uiSpeedoEnter(); }

  float v = spdKmh;
  if (v < 0.0f) v = 0.0f;
  if (v > (float)VMAX) v = (float)VMAX;
  const int shown = (spdKmh >= 0.0f) ? (int)lrintf(spdKmh) : -1;
  if (fabsf(v - s_lastV) < 0.4f && shown == s_lastShown && s_hasNeedle) return;

  // 1) 擦掉上一次的指针 (含轴帽) 和数字框
  if (s_hasNeedle) restoreBox(s_nx0, s_ny0, s_nx1, s_ny1);
  if (s_hasNum)    restoreBox(s_nbx0, s_nby0, s_nbx1, s_nby1);

  // 2) 画指针, 记录包围盒
  const float a = angOf(v);
  const float ca = cosf(a), sa = sinf(a);
  const float xA = CX + ca * (float)ND_TAIL, yA = CY + sa * (float)ND_TAIL;
  const float xB = CX + ca * (float)ND_TIP,  yB = CY + sa * (float)ND_TIP;
  const int pad = 8 + HUB_R + 3;
  s_nx0 = (int)floorf(fminf(xA, xB)) - pad;
  s_ny0 = (int)floorf(fminf(yA, yB)) - pad;
  s_nx1 = (int)ceilf(fmaxf(xA, xB)) + pad;
  s_ny1 = (int)ceilf(fmaxf(yA, yB)) + pad;
  s_hasNeedle = true;
  drawNeedle(v);

  // 3) 画数字, 记录包围盒
  s_nbx0 = 127; s_nby0 = 196; s_nbx1 = 233; s_nby1 = 292;
  s_hasNum = true;
  drawNumber(spdKmh);

  s_lastV = v;
  s_lastShown = shown;
  gfx->markDirty();
}
