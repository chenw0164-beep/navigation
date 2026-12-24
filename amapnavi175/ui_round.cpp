// ---------------------------------------------------------------------------
// 466x466 圆屏导航 UI (逻辑坐标 360x360 -> 物理 466x466 原生抗锯齿渲染)
//   待机页: 大时钟 + 连接状态
//   导航页: 顶部 1/4 进度弧 / 道路名 / 转向图标 / 距离 / 下一道路 / 车道 / 车速 / 红绿灯 / 限速牌
//   红绿灯页: 独立红绿灯领航读秒
//   巡航页: 独立 GPS 车速 + 路段限速牌 + 红绿灯读秒 + 超速 360° 边缘红光
//   到达页: 到达目的地 / 导航结束
// 所有坐标都落在逻辑半径 SAFE_R 的圆内。增量刷新只在数据变化时重画对应区域。
// ---------------------------------------------------------------------------
#include "ui_round.h"

#include <Arduino.h>
#include <stdio.h>
#include <string.h>
#include <math.h>

#include "display.h"
#include "navi_text.h"
#include "navi_bitmap.h"
#include "navi_icons.h"

Palette P;

// ---------------------------------------------------------------------------
// 排版常量 (逻辑 360x360 空间)
// ---------------------------------------------------------------------------
static constexpr int ROAD_Y     = 36;   // area1 顶部 (位于顶部进度弧下方, 最大高 22px)
static constexpr int ICON_X     = 142;
static constexpr int ICON_Y     = 62;
static constexpr int ICON_SZ    = 76;
static constexpr int DIST_Y     = 146;  // 56px 数字 (物理 72px)
static constexpr int NEXT_Y     = 204;  // area2 顶部 (最大高 26px)
// 导航/巡航共用样式 A 横向三色实体胶囊灯箱 (左红/中黄/右绿) + 右侧外部超大号 56px 读秒
static constexpr int LIGHT_BAR_CY       = 255; // 导航页灯箱中心 y (灯箱 233..277, 外部 56px 读秒 230..286)
static constexpr int LIGHT_BAR_H        = 44;  // 导航页独立三色胶囊灯箱高 (圆角 22)
static constexpr int LIGHT_BOX_W        = 116; // 导航页独立三色灯箱宽
static constexpr int CRUISE_LIGHT_CY    = 250; // 巡航页大号灯箱中心 y (灯箱 222..278)
static constexpr int CRUISE_LIGHT_BAR_H = 56;  // 巡航页放大三色胶囊灯箱高 (物理 72px, 圆角 28)
static constexpr int CRUISE_LIGHT_BOX_W = 152; // 巡航页放大三色灯箱宽
static constexpr int LIGHT_ARROW_SZ     = 26;
static constexpr int LIGHT_ARROW_GAP    = 7;
static constexpr int LIGHT_TXT_PX       = 56;  // 外部读秒单独加大至 56px (物理 72px; >=100 自动降档 40px)
static constexpr int SPEED_Y    = 288;  // 40px 数字 (物理 52px, 与 56px 读秒完全不重叠)
// 右侧中心靠圆边的限速/摄像头圆牌
static constexpr int LIMIT_CX   = 302;
static constexpr int LIMIT_CY   = 180;
static constexpr int LIMIT_R    = 30;
// 左侧靠边与黄色距离数字水平对齐 (落在 R=170 安全圆内)
static constexpr int TRIP_X     = 18;
static constexpr int TRIP_Y1    = 156;
static constexpr int TRIP_Y2    = 180;

static bool s_dark = true;

void paletteSetDark(bool dark) {
  s_dark = dark;
  if (dark) {
    P.bg    = 0x0000;
    P.card  = rgb565(0x0C, 0x14, 0x1E);
    P.line  = rgb565(0x1D, 0x2E, 0x40);
    P.text  = rgb565(0xF3, 0xF7, 0xFB);
    P.muted = rgb565(0x8C, 0xA0, 0xB4);
    P.amber = rgb565(0xFF, 0xC8, 0x57);
    P.green = rgb565(0x4B, 0xE0, 0x86);
    P.red   = rgb565(0xFF, 0x2E, 0x2E);
    P.white = rgb565(0xFF, 0xFF, 0xFF);
  } else {
    P.bg    = rgb565(0xFA, 0xFB, 0xFD);
    P.card  = rgb565(0xEC, 0xF1, 0xF7);
    P.line  = rgb565(0xC6, 0xD2, 0xDF);
    P.text  = rgb565(0x10, 0x18, 0x24);
    P.muted = rgb565(0x55, 0x66, 0x78);
    P.amber = rgb565(0xC0, 0x76, 0x00);
    P.green = rgb565(0x0E, 0x7A, 0x3C);
    P.red   = rgb565(0xC6, 0x28, 0x36);
    P.white = rgb565(0xFF, 0xFF, 0xFF);
  }
}

bool uiIsDark() { return s_dark; }

// ---------------------------------------------------------------------------
// 文字槽: 只在内容变化时重绘, 并清掉上一帧更大的旧内容 (留 1px 舍入余量防残影)
// ---------------------------------------------------------------------------
struct TextSlot {
  char last[48];
  int16_t x, y, w, h;
  bool valid;
};

static void slotReset(TextSlot& s) {
  s.last[0] = 0;
  s.x = s.y = s.w = s.h = 0;
  s.valid = false;
}

static void slotClear(TextSlot& s, uint16_t bg) {
  if (s.valid && s.w > 0 && s.h > 0) {
    gfx->fillRect((int16_t)(s.x - 1), (int16_t)(s.y - 1),
                  (int16_t)(s.w + 2), (int16_t)(s.h + 2), bg);
  }
  slotReset(s);
}

static void slotDraw(TextSlot& s, const char* txt, int cx, int y, int px,
                     uint16_t fg, uint16_t bg, bool force = false) {
  if (!force && s.valid && strcmp(s.last, txt) == 0) return;
  if (s.valid && s.w > 0 && s.h > 0) {
    gfx->fillRect((int16_t)(s.x - 1), (int16_t)(s.y - 1),
                  (int16_t)(s.w + 2), (int16_t)(s.h + 2), bg);
  }
  const int w = naviTextWidth(txt, px);
  const int h = naviTextHeight(txt, px);
  s.x = (int16_t)(cx - w / 2);
  s.y = (int16_t)y;
  s.w = (int16_t)w;
  s.h = (int16_t)h;
  s.valid = true;
  snprintf(s.last, sizeof(s.last), "%s", txt);
  naviDrawText(txt, s.x, y, px, fg, bg);
}

static void slotDrawLeft(TextSlot& s, const char* txt, int x, int y, int px,
                         uint16_t fg, uint16_t bg, bool force = false) {
  if (!force && s.valid && strcmp(s.last, txt) == 0) return;
  if (s.valid && s.w > 0 && s.h > 0) {
    gfx->fillRect((int16_t)(s.x - 1), (int16_t)(s.y - 1),
                  (int16_t)(s.w + 2), (int16_t)(s.h + 2), bg);
  }
  const int w = naviTextWidth(txt, px);
  const int h = naviTextHeight(txt, px);
  s.x = (int16_t)x;
  s.y = (int16_t)y;
  s.w = (int16_t)w;
  s.h = (int16_t)h;
  s.valid = true;
  snprintf(s.last, sizeof(s.last), "%s", txt);
  naviDrawText(txt, s.x, y, px, fg, bg);
}

// ---------------------------------------------------------------------------
// 状态
// ---------------------------------------------------------------------------
static UiPage s_page = UI_STANDBY;
static bool s_force = true;
static bool s_lastConnected = false;

static TextSlot s_title, s_clock, s_status, s_hint, s_bottom, s_diag;
static TextSlot s_trip1, s_trip2;
static TextSlot s_distNum, s_distUnit;
static int s_lastAct = -999;
static int s_lastTlS = -9999, s_lastTlStatus = -9999;
static int s_lastSpeed = -9999;
static bool s_lastSpeedAlert = false;
static int s_lastArcStep = -999;
static uint32_t s_lastArcTrafficSig = 0xFFFFFFFFu;
static uint32_t s_lastEdgeMs = 0;
static uint8_t s_edgeRamp = 0;

// ---------------------------------------------------------------------------
// 工具
// ---------------------------------------------------------------------------
static void fillCircleContent(uint16_t color) {
  gfx->fillScreen(color);
}

static inline uint16_t blend565(uint16_t dst, uint16_t src, uint8_t alpha) {
  if (alpha == 0u) return dst;
  if (alpha == 255u) return src;
  const uint32_t a = alpha;
  const uint32_t inv = 255u - a;
  const uint32_t dr = (dst >> 11) & 0x1Fu, dg = (dst >> 5) & 0x3Fu, db = dst & 0x1Fu;
  const uint32_t sr = (src >> 11) & 0x1Fu, sg = (src >> 5) & 0x3Fu, sb = src & 0x1Fu;
  const uint32_t r = (dr * inv + sr * a + 127u) / 255u;
  const uint32_t g = (dg * inv + sg * a + 127u) / 255u;
  const uint32_t b = (db * inv + sb * a + 127u) / 255u;
  return (uint16_t)((r << 11) | (g << 5) | b);
}

static inline uint16_t lerp565(uint16_t c0, uint16_t c1, float t) {
  if (t <= 0.0f) return c0;
  if (t >= 1.0f) return c1;
  return blend565(c0, c1, (uint8_t)(t * 255.0f + 0.5f));
}

// 导航/巡航共用 360° 边缘渐进红光超速提醒（按超速幅度由浅变深，平滑淡入淡出，中心纯黑区域不受影响）
static void updateOverspeedEdgeGlow(uint8_t targetLevel, bool immediateReset = false) {
  const uint32_t now = millis();
  if (immediateReset) {
    s_edgeRamp = 0;
    s_lastEdgeMs = now;
    gfx->setOverspeedEdge(0);
    return;
  }
  const uint32_t dt = (s_lastEdgeMs == 0u) ? 33u : (uint32_t)(now - s_lastEdgeMs);
  if (s_edgeRamp == 0u && targetLevel == 0u) {
    s_lastEdgeMs = now;
    gfx->setOverspeedEdge(0);
    return;
  }
  if (dt < 33u && s_edgeRamp != 0u) return;
  s_lastEdgeMs = now;
  s_edgeRamp = cruiseOverspeedRampStep(s_edgeRamp, targetLevel, dt);
  if (s_edgeRamp == 0u) {
    gfx->setOverspeedEdge(0);
    return;
  }
  uint8_t intensity = s_edgeRamp;
  if (s_edgeRamp >= 115u) {
    const float severity = (float)(s_edgeRamp - 115u) / 140.0f;
    const uint32_t period = (uint32_t)(1500.0f - severity * 450.0f);
    const float phase = (float)(now % period) * (6.2831853f / (float)period);
    const float wave = 0.5f - 0.5f * cosf(phase);
    const float depth = 0.16f * severity;
    const float scaled = (float)s_edgeRamp * (1.0f - depth + depth * 1.4f * wave);
    if (scaled >= 255.0f) intensity = 255u;
    else if (scaled <= 1.0f) intensity = 1u;
    else intensity = (uint8_t)(scaled + 0.5f);
  }
  gfx->setOverspeedEdge(intensity);
}

void uiUpdateOverspeedEdgeGlow(uint8_t targetLevel, bool immediateReset) {
  updateOverspeedEdgeGlow(targetLevel, immediateReset);
}

static inline uint16_t trafficArcColor565(uint8_t status) {
  if (s_dark) {
    switch (status) {
      case 1: return rgb565(0x2E, 0xDB, 0x7A); // 畅通：翠绿
      case 2: return rgb565(0xFF, 0xB8, 0x2E); // 缓行：亮琥珀黄
      case 3: return rgb565(0xFF, 0x3B, 0x4E); // 拥堵：警示红
      case 4: return rgb565(0xB8, 0x10, 0x2A); // 严重拥堵：深暗红
      default: return rgb565(0x3B, 0x9E, 0xFF); // 未知：清透蓝
    }
  } else {
    switch (status) {
      case 1: return rgb565(0x0E, 0x8A, 0x44);
      case 2: return rgb565(0xD9, 0x77, 0x06);
      case 3: return rgb565(0xDC, 0x26, 0x26);
      case 4: return rgb565(0x88, 0x0D, 0x1E);
      default: return rgb565(0x25, 0x63, 0xEB);
    }
  }
}

static inline uint16_t sampleTrafficArcColor(const NavData& nav, float routePos) {
  if (routePos < 0.0f) routePos = 0.0f;
  if (routePos > 0.9999f) routePos = 0.9999f;
  const uint8_t tn = nav.trafficN > NAVI_MAX_TRAFFIC_BAR ? (uint8_t)NAVI_MAX_TRAFFIC_BAR : nav.trafficN;
  if (tn == 0) return P.green;
  const float fidx = routePos * (float)tn;
  int idx = (int)fidx;
  if (idx < 0) idx = 0;
  if (idx >= (int)tn) idx = (int)tn - 1;
  const uint16_t base = trafficArcColor565(nav.traffic[idx]);
  const float frac = fidx - (float)idx;
  if (frac < 0.10f && idx > 0 && nav.traffic[idx - 1] != nav.traffic[idx]) {
    return lerp565(trafficArcColor565(nav.traffic[idx - 1]), base, 0.5f + frac * 5.0f);
  }
  if (frac > 0.90f && idx + 1 < (int)tn && nav.traffic[idx + 1] != nav.traffic[idx]) {
    return lerp565(base, trafficArcColor565(nav.traffic[idx + 1]), (frac - 0.90f) * 5.0f);
  }
  return base;
}

static uint32_t trafficBarSignature(const NavData& nav, bool& hasKnown) {
  hasKnown = false;
  uint32_t h = 2166136261u;
  const uint8_t n = nav.trafficN > NAVI_MAX_TRAFFIC_BAR ? (uint8_t)NAVI_MAX_TRAFFIC_BAR : nav.trafficN;
  h = (h ^ n) * 16777619u;
  for (uint8_t i = 0; i < n; ++i) {
    const uint8_t st = nav.traffic[i];
    if (st >= 1 && st <= 4) hasKnown = true;
    h = (h ^ st) * 16777619u;
  }
  return h;
}

// 导航页顶部 1/4 圆弧剩余路程进度条（-135° 到 -45°，有实时路况时按畅通/缓行/拥堵分色，直接在 466x466 物理缓冲抗锯齿绘制）
static void drawTopQuarterProgressArc(const NavData& nav, bool force) {
  float remainRatio = -1.0f;
  if (nav.distM >= 0 && nav.totalM > 0) {
    remainRatio = (float)nav.distM / (float)nav.totalM;
    if (remainRatio < 0.0f) remainRatio = 0.0f;
    if (remainRatio > 1.0f) remainRatio = 1.0f;
  }
  const int step = (remainRatio < 0.0f) ? -1 : (int)(remainRatio * 90.0f + 0.5f);
  bool hasTraffic = false;
  const uint32_t trafficSig = trafficBarSignature(nav, hasTraffic);
  if (!force && step == s_lastArcStep && trafficSig == s_lastArcTrafficSig) return;
  s_lastArcStep = step;
  s_lastArcTrafficSig = trafficSig;

  uint16_t* fb = gfx->buffer();
  if (fb == nullptr) return;

  constexpr float kDegToRad = 0.0174532925f;
  constexpr float kRadToDeg = 57.2957795f;
  constexpr float kStartDeg = -135.0f;
  constexpr float kEndDeg   = -45.0f;
  constexpr float kTotalSpan = kEndDeg - kStartDeg;
  constexpr float kArcR     = 221.35f;   // 171 * 233 / 180
  constexpr float kHalfW    = 3.9f;      // 3.0 * 233 / 180

  const float startX = (float)PANEL_CX + cosf(kStartDeg * kDegToRad) * kArcR;
  const float startY = (float)PANEL_CY + sinf(kStartDeg * kDegToRad) * kArcR;
  const float endX   = (float)PANEL_CX + cosf(kEndDeg * kDegToRad) * kArcR;
  const float endY   = (float)PANEL_CY + sinf(kEndDeg * kDegToRad) * kArcR;
  const float curDeg = (step >= 0) ? (kEndDeg - (float)step) : kStartDeg;
  const float curX   = (float)PANEL_CX + cosf(curDeg * kDegToRad) * kArcR;
  const float curY   = (float)PANEL_CY + sinf(curDeg * kDegToRad) * kArcR;
  const float progSpan = (kEndDeg - curDeg) > 1.0f ? (kEndDeg - curDeg) : 1.0f;

  const uint16_t trackCol = s_dark ? rgb565(0x1E, 0x33, 0x4D) : rgb565(0xC6, 0xD2, 0xDF);
  const uint8_t tn = nav.trafficN > NAVI_MAX_TRAFFIC_BAR ? (uint8_t)NAVI_MAX_TRAFFIC_BAR : nav.trafficN;
  const uint16_t headRingCol = (hasTraffic && tn > 0) ? sampleTrafficArcColor(nav, (curDeg - kStartDeg) / kTotalSpan) : P.green;
  const uint16_t endDotCol   = (hasTraffic && tn > 0) ? trafficArcColor565(nav.traffic[tn - 1]) : P.amber;

  constexpr float kMinR  = 212.0f;
  constexpr float kMaxR  = 232.0f;
  constexpr float kMinR2 = kMinR * kMinR;
  constexpr float kMaxR2 = kMaxR * kMaxR;
  constexpr float kConeK = 1.10f; // > tan(47.5°) = 1.0913
  constexpr float kEndR2 = 3.9f * 3.9f;
  constexpr float kHeadR2 = 7.2f * 7.2f;
  uint16_t lineBuf[PANEL_W];

  auto drawSpan = [&](int y, float dy, float dy2, uint16_t* row, int sx0, int sx1) {
    if (sx0 < 64) sx0 = 64;
    if (sx1 > 402) sx1 = 402;
    if (sx1 < sx0) return;
    const int len = sx1 - sx0 + 1;
    memcpy(lineBuf, row + sx0, (size_t)len * sizeof(uint16_t));
    bool touched = false;
    for (int x = sx0; x <= sx1; ++x) {
      const float dx = (float)(x - PANEL_CX);
      const float dist2 = dx * dx + dy2;
      if (dist2 < kMinR2 || dist2 > kMaxR2) continue;
      const float r = sqrtf(dist2);
      const float deg = atan2f(dy, dx) * kRadToDeg;
      if (deg < -137.5f || deg > -42.5f) continue;

      uint16_t col = P.bg;

      // 1) 底部 1/4 圆弧深色底槽（已行驶路段保持暗底槽）
      float dTrack;
      if (deg >= kStartDeg && deg <= kEndDeg) {
        dTrack = fabsf(r - kArcR);
      } else {
        const float dx0 = (float)x - startX, dy0 = (float)y - startY;
        const float dx1 = (float)x - endX,   dy1 = (float)y - endY;
        const float d02 = dx0 * dx0 + dy0 * dy0;
        const float d12 = dx1 * dx1 + dy1 * dy1;
        dTrack = sqrtf(d02 < d12 ? d02 : d12);
      }
      if (dTrack < kHalfW + 0.8f) {
        float cov = kHalfW + 0.5f - dTrack;
        if (cov > 1.0f) cov = 1.0f;
        if (cov > 0.0f) col = blend565(col, trackCol, (uint8_t)(cov * 255.0f + 0.5f));
      }

      // 2) 剩余路程高亮弧：有实时路况时按畅通(绿)/缓行(黄)/拥堵(红)/严重拥堵(深红)分色，否则绿->琥珀渐变
      if (step > 0) {
        float dProg;
        if (deg >= curDeg && deg <= kEndDeg) {
          dProg = fabsf(r - kArcR);
        } else {
          const float dx0 = (float)x - curX, dy0 = (float)y - curY;
          const float dx1 = (float)x - endX, dy1 = (float)y - endY;
          const float d02 = dx0 * dx0 + dy0 * dy0;
          const float d12 = dx1 * dx1 + dy1 * dy1;
          dProg = sqrtf(d02 < d12 ? d02 : d12);
        }
        if (dProg < kHalfW + 0.8f) {
          float cov = kHalfW + 0.5f - dProg;
          if (cov > 1.0f) cov = 1.0f;
          if (cov > 0.0f) {
            uint16_t segCol;
            if (hasTraffic) {
              segCol = sampleTrafficArcColor(nav, (deg - kStartDeg) / kTotalSpan);
            } else {
              const float t = (deg - curDeg) / progSpan;
              segCol = lerp565(P.green, P.amber, t);
            }
            col = blend565(col, segCol, (uint8_t)(cov * 255.0f + 0.5f));
          }
        }
      }

      // 3) 终点锚点（-45° 小圆点，平方距离早退）
      const float ex = (float)x - endX, ey = (float)y - endY;
      const float endD2 = ex * ex + ey * ey;
      if (endD2 < kEndR2) {
        float cov = 3.6f - sqrtf(endD2);
        if (cov > 1.0f) cov = 1.0f;
        if (cov > 0.0f) col = blend565(col, endDotCol, (uint8_t)(cov * 255.0f + 0.5f));
      }

      // 4) 当前位置指示点（白芯 + 当前路况色外圈，平方距离早退）
      if (step >= 0) {
        const float hx = (float)x - curX, hy = (float)y - curY;
        const float headD2 = hx * hx + hy * hy;
        if (headD2 < kHeadR2) {
          const float dHead = sqrtf(headD2);
          float covRing = 7.0f - dHead;
          if (covRing > 1.0f) covRing = 1.0f;
          if (covRing > 0.0f) col = blend565(col, headRingCol, (uint8_t)(covRing * 255.0f + 0.5f));
          if (dHead < 4.8f) {
            float covCore = 4.6f - dHead;
            if (covCore > 1.0f) covCore = 1.0f;
            if (covCore > 0.0f) col = blend565(col, P.white, (uint8_t)(covCore * 255.0f + 0.5f));
          }
        }
      }

      lineBuf[x - sx0] = col;
      touched = true;
    }
    if (touched) {
      memcpy(row + sx0, lineBuf, (size_t)len * sizeof(uint16_t));
    }
  };

  for (int y = 2; y <= 86; ++y) {
    const float dy = (float)(y - PANEL_CY);
    const float dy2 = dy * dy;
    if (dy2 > kMaxR2) continue;
    const int coneHalf = (int)ceilf((-dy) * kConeK);
    const int outerHalf = (int)ceilf(sqrtf(kMaxR2 - dy2));
    const int spanOuter = outerHalf < coneHalf ? outerHalf : coneHalf;
    uint16_t* row = fb + (size_t)y * PANEL_W;
    if (dy2 >= kMinR2) {
      drawSpan(y, dy, dy2, row, PANEL_CX - spanOuter, PANEL_CX + spanOuter);
    } else {
      const int innerHalf = (int)floorf(sqrtf(kMinR2 - dy2));
      drawSpan(y, dy, dy2, row, PANEL_CX - spanOuter, PANEL_CX - innerHalf);
      drawSpan(y, dy, dy2, row, PANEL_CX + innerHalf, PANEL_CX + spanOuter);
    }
  }
  gfx->markDirty();
}

// 手机下发的中文位图: 按圆屏可用宽高限制缩放, 防止顶到圆边被裁掉
static void bitmapAnchorFit(int id, int cx, int yTop, float baseScale,
                            float maxH, float maxW) {
  float sc = baseScale;
  NaviBitmapArea* a = naviBitmapArea(id);
  if (a != nullptr && a->w > 0 && a->h > 0) {
    const float w = (float)a->w, h = (float)a->h;
    if (h * sc > maxH) sc = maxH / h;
    if (w * sc > maxW) sc = maxW / w;
    if (sc < 0.30f) sc = 0.30f;
  }
  naviBitmapSetAnchor(id, cx, yTop, sc);
}

static void fmtDistance(int32_t m, char* num, size_t n, const char** unit) {
  if (m < 0) {
    snprintf(num, n, "--");
    *unit = "";
    return;
  }
  if (m < 1000) {
    snprintf(num, n, "%d", (int)m);
    *unit = "米";
  } else if (m < 10000) {
    snprintf(num, n, "%.1f", m / 1000.0);
    *unit = "公里";
  } else {
    snprintf(num, n, "%d", (int)(m / 1000));
    *unit = "公里";
  }
}

// ---------------------------------------------------------------------------
// 导航页
// ---------------------------------------------------------------------------
static void drawDistance(const NavData& nav, bool force) {
  char num[12];
  const char* unit = "";
  fmtDistance(nav.nextM, num, sizeof(num), &unit);
  if (!force && s_distNum.valid && strcmp(s_distNum.last, num) == 0 &&
      strcmp(s_distUnit.last, unit) == 0) {
    return;
  }
  if (s_distNum.valid) {
    const int x0 = s_distNum.x < s_distUnit.x ? s_distNum.x : s_distUnit.x;
    const int x1 = s_distNum.x + s_distNum.w > s_distUnit.x + s_distUnit.w
                       ? s_distNum.x + s_distNum.w
                       : s_distUnit.x + s_distUnit.w;
    gfx->fillRect((int16_t)(x0 - 2), DIST_Y - 1, (int16_t)(x1 - x0 + 4), 58, P.bg);
    slotReset(s_distNum);
    slotReset(s_distUnit);
  }

  const int wNum = naviTextWidth(num, 56);
  const int wUnit = unit[0] ? naviTextWidth(unit, 24) : 0;
  const int gap = unit[0] ? 8 : 0;
  const int totalW = wNum + gap + wUnit;
  int x = SCREEN_CX - totalW / 2;

  s_distNum.x = (int16_t)x;
  s_distNum.y = DIST_Y;
  s_distNum.w = (int16_t)wNum;
  s_distNum.h = 56;
  s_distNum.valid = true;
  snprintf(s_distNum.last, sizeof(s_distNum.last), "%s", num);
  naviDrawText(num, x, DIST_Y, 56, P.amber, P.bg);

  if (unit[0]) {
    s_distUnit.x = (int16_t)(x + wNum + gap);
    s_distUnit.y = (int16_t)(DIST_Y + 56 - 24);
    s_distUnit.w = (int16_t)wUnit;
    s_distUnit.h = 24;
    s_distUnit.valid = true;
    snprintf(s_distUnit.last, sizeof(s_distUnit.last), "%s", unit);
    naviDrawText(unit, s_distUnit.x, s_distUnit.y, 24, P.muted, P.bg);
  }
}

static void drawSpeed(const NavData& nav, bool force) {
  int spd = (nav.spd < 0) ? -1 : (int)(nav.spd + 0.5f);
  if (spd < 0) {
    const int32_t crRaw = cruiseValue(nav.cruiseSpeed, millis());
    if (crRaw >= 0) spd = (int)((crRaw + 5) / 10);
  }
  const bool alert = (nav.navActive
      ? (nav.navOverspeed || nav.navOverspeedLevel >= 165u)
      : (nav.cruiseOverspeed || nav.cruiseOverspeedLevel >= 165u)) && spd >= 0;
  if (!force && spd == s_lastSpeed && alert == s_lastSpeedAlert) return;
  s_lastSpeed = spd;
  s_lastSpeedAlert = alert;

  char num[12];
  if (spd < 0) snprintf(num, sizeof(num), "--");
  else snprintf(num, sizeof(num), "%d", spd);

  const int wNum = naviTextWidth(num, 40);
  const int wUnit = naviTextWidth("km/h", 16);
  const int gap = 6;
  const int totalW = wNum + gap + wUnit;
  const int x = SCREEN_CX - totalW / 2;

  gfx->fillRect(76, SPEED_Y - 2, 208, 46, P.bg);
  naviDrawText(num, x, SPEED_Y, 40, spd < 0 ? P.muted : (alert ? P.red : P.text), P.bg);
  naviDrawText("km/h", x + wNum + gap, SPEED_Y + 40 - 16, 16, P.muted, P.bg);
}

// ---------------------------------------------------------------------------
// 红绿灯读秒 (样式 A: 独立三色实体胶囊灯箱 + 右侧外部 56px 超大读秒)
// ---------------------------------------------------------------------------
static int32_t  s_tlRxSec = -999;
static int8_t   s_tlRxStatus = -99;
static uint32_t s_tlRxMs = 0;
static int32_t  s_tlShowSec = -999;
static int8_t   s_tlShowStatus = -99;
static bool     s_tlBarDrawn = false;
static int8_t   s_tlBarStatus = -99;
static bool     s_tlBarHasArrow = false;
static uint8_t  s_tlBarDir = 0;
static int8_t   s_tlShowSource = -1;
static uint8_t  s_tlShowDirection = 0;

static uint16_t tlColor(int8_t st) {
  if (st == 2 || st == 3) return P.red;     // 红
  if (st == 4 || st == 5) return P.green;   // 绿
  if (st == 8) return P.amber;              // 黄
  return P.muted;
}

struct TlBarStyle {
  int cy;
  int boxW;
  int boxH;
  int cornerR;
  int lampR10;    // 灯珠半径 * 10 (逻辑像素)
  int lampCx[3];  // 三颗灯珠中心 X (相对 boxX)
  int arrowSz;
  int arrowGap;
  int secGap;     // 灯箱右侧到外部大号读秒区的间距
  int secW;       // 外部读秒固定槽宽 (单/双位数居中防灯箱跳动)
  int txtPx;      // 主读秒字号 (56px -> 物理 72px)
  int maxTxtW;    // 超过此宽自动降档 (56 -> 40 -> 32)
};

static constexpr TlBarStyle kNavTlStyle = {
  LIGHT_BAR_CY, LIGHT_BOX_W, LIGHT_BAR_H, 22,
  135, { 24, 58, 92 },
  LIGHT_ARROW_SZ, LIGHT_ARROW_GAP, 10, 68, LIGHT_TXT_PX, 68
};

static constexpr TlBarStyle kCruiseTlStyle = {
  CRUISE_LIGHT_CY, CRUISE_LIGHT_BOX_W, CRUISE_LIGHT_BAR_H, 28,
  180, { 31, 76, 121 },
  30, 7, 12, 70, 56, 70
};

// 直接在 466x466 物理分辨率绘制样式 A 3D 独立横向三色实体胶囊灯箱 (仅灯色/布局变化时重绘)
static void drawPhysicalTrafficLightBar(int boxX, int boxY, const TlBarStyle& st,
                                        int8_t activeStatus, uint16_t outerBg) {
  const int px0 = uiToPhys(boxX);
  const int py0 = uiToPhys(boxY);
  const int pw = uiToPhys(boxX + st.boxW) - px0;
  const int ph = uiToPhys(boxY + st.boxH) - py0;
  if (pw <= 0 || ph <= 0 || pw > PANEL_W) return;

  const float halfW = (float)pw * 0.5f;
  const float halfH = (float)ph * 0.5f;
  const float rad = (float)uiToPhys(st.cornerR);
  const float innerW = halfW - rad;
  const float innerH = halfH - rad;

  const float lampR = (float)uiToPhys(st.lampR10) * 0.1f;
  const float lampCy = halfH;
  const float lampCx[3] = {
    (float)uiToPhys(st.lampCx[0]),
    (float)uiToPhys(st.lampCx[1]),
    (float)uiToPhys(st.lampCx[2])
  };
  const bool lampLit[3] = {
    (activeStatus == 2 || activeStatus == 3),
    (activeStatus == 8),
    (activeStatus == 4 || activeStatus == 5)
  };

  struct LampPal {
    uint16_t litHi, litCore, litMid, litEdge, glow;
    uint16_t offCore, offMid, offEdge;
  };
  const LampPal pals[3] = {
    { rgb565(0xFF, 0xEE, 0xEE), rgb565(0xFF, 0x40, 0x40), rgb565(0xF2, 0x0E, 0x0E),
      rgb565(0x8C, 0x00, 0x00), rgb565(0xFF, 0x20, 0x20),
      rgb565(0x4E, 0x12, 0x12), rgb565(0x2E, 0x08, 0x08), rgb565(0x16, 0x03, 0x03) },
    { rgb565(0xFF, 0xF2, 0xBA), rgb565(0xFF, 0xC9, 0x3C), rgb565(0xDF, 0x8A, 0x00),
      rgb565(0x84, 0x49, 0x00), rgb565(0xFF, 0xC8, 0x38),
      rgb565(0x4A, 0x38, 0x13), rgb565(0x2B, 0x20, 0x09), rgb565(0x14, 0x0F, 0x04) },
    { rgb565(0xC8, 0xFF, 0xE0), rgb565(0x38, 0xE8, 0x82), rgb565(0x12, 0xA8, 0x54),
      rgb565(0x07, 0x5C, 0x2C), rgb565(0x38, 0xE8, 0x82),
      rgb565(0x13, 0x40, 0x28), rgb565(0x0A, 0x24, 0x16), rgb565(0x04, 0x12, 0x0A) }
  };

  const uint16_t shellTop  = s_dark ? rgb565(0x2C, 0x38, 0x4A) : rgb565(0x3C, 0x49, 0x5C);
  const uint16_t shellMid  = s_dark ? rgb565(0x18, 0x20, 0x2C) : rgb565(0x22, 0x2C, 0x3A);
  const uint16_t shellBot  = s_dark ? rgb565(0x0B, 0x10, 0x18) : rgb565(0x0F, 0x15, 0x1E);
  const uint16_t rimTop    = rgb565(0x98, 0xB4, 0xD4);
  const uint16_t rimBot    = rgb565(0x20, 0x2C, 0x3C);
  const uint16_t wellCol   = rgb565(0x07, 0x0A, 0x10);

  const float wellPad = (st.boxH >= 52) ? 3.2f : 2.6f;
  const float wellR = lampR + wellPad;
  const float haloR = lampR * 1.48f;
  const float haloR2 = haloR * haloR;
  const float invSpecRx = 1.0f / (lampR * 0.36f);
  const float invSpecRy = 1.0f / (lampR * 0.20f);

  uint16_t row[PANEL_W];
  for (int ly = 0; ly < ph; ++ly) {
    const float fy = (float)ly + 0.5f;
    const float tY = fy / (float)ph;
    const uint16_t baseShell = (tY < 0.22f)
        ? lerp565(shellTop, shellMid, tY / 0.22f)
        : lerp565(shellMid, shellBot, (tY - 0.22f) / 0.78f);
    const uint16_t baseRim = lerp565(rimTop, rimBot, tY);
    const float qy = fabsf(fy - halfH) - innerH;
    const float qyPos = qy > 0.0f ? qy : 0.0f;
    const float qyPos2 = qyPos * qyPos;

    for (int lx = 0; lx < pw; ++lx) {
      const float fx = (float)lx + 0.5f;
      const float qx = fabsf(fx - halfW) - innerW;
      const float qxPos = qx > 0.0f ? qx : 0.0f;
      float sd;
      if (qxPos > 0.0f && qyPos > 0.0f) {
        sd = sqrtf(qxPos * qxPos + qyPos2) - rad;
      } else {
        sd = (qx > qy ? qx : qy) - rad;
      }

      if (sd >= 0.8f) {
        row[lx] = outerBg;
        continue;
      }

      uint16_t col = baseShell;

      // 金属圆角边框高光
      if (sd > -2.2f) {
        const float rimA = (sd + 2.2f) / 2.2f;
        const uint8_t a = (uint8_t)((rimA > 1.0f ? 1.0f : rimA) * 145.0f);
        col = blend565(col, baseRim, a);
      }

      // 三颗 3D 实体信号灯珠 (红 / 黄 / 绿)
      for (int k = 0; k < 3; ++k) {
        const float dx = fx - lampCx[k];
        if (fabsf(dx) > haloR) continue;
        const float dy = fy - lampCy;
        const float d2 = dx * dx + dy * dy;
        if (d2 >= haloR2) continue;

        const float d = sqrtf(d2);
        const LampPal& lp = pals[k];
        if (lampLit[k] && d > lampR) {
          const float g = 1.0f - (d - lampR) / (haloR - lampR);
          if (g > 0.0f) {
            col = blend565(col, lp.glow, (uint8_t)(g * g * 135.0f));
          }
        }
        if (d <= wellR + 0.8f) {
          uint16_t wellC = wellCol;
          if (d > lampR + 0.6f && dy > lampR * 0.35f) {
            wellC = blend565(wellC, 0xFFFF, 28u);
          }
          if (d > wellR - 0.8f) {
            const float cov = (wellR + 0.8f - d) * 0.625f;
            col = blend565(col, wellC, (uint8_t)(cov * 255.0f));
          } else {
            col = wellC;
          }
        }
        if (d <= lampR + 0.7f) {
          const float hdx = dx + lampR * 0.22f;
          const float hdy = dy + lampR * 0.26f;
          float ht = sqrtf(hdx * hdx + hdy * hdy) / (lampR * 1.15f);
          if (ht > 1.0f) ht = 1.0f;
          uint16_t lampC;
          if (lampLit[k]) {
            if (ht < 0.30f) lampC = lerp565(lp.litHi, lp.litCore, ht / 0.30f);
            else if (ht < 0.78f) lampC = lerp565(lp.litCore, lp.litMid, (ht - 0.30f) / 0.48f);
            else lampC = lerp565(lp.litMid, lp.litEdge, (ht - 0.78f) / 0.22f);
            const float sx = (dx + lampR * 0.24f) * invSpecRx;
            const float sy = (dy + lampR * 0.30f) * invSpecRy;
            const float sp = sx * sx + sy * sy;
            if (sp < 1.0f) {
              lampC = blend565(lampC, 0xFFFF, (uint8_t)((1.0f - sp) * 115.0f));
            }
          } else {
            if (ht < 0.60f) lampC = lerp565(lp.offCore, lp.offMid, ht / 0.60f);
            else lampC = lerp565(lp.offMid, lp.offEdge, (ht - 0.60f) / 0.40f);
            const float sx = (dx + lampR * 0.24f) * invSpecRx;
            const float sy = (dy + lampR * 0.30f) * invSpecRy;
            const float sp = sx * sx + sy * sy;
            if (sp < 1.0f) {
              lampC = blend565(lampC, 0xFFFF, (uint8_t)((1.0f - sp) * 26.0f));
            }
          }
          if (dy < -lampR * 0.22f && d > lampR - wellPad) {
            lampC = blend565(lampC, 0x0000, 110u);
          }
          if (d > lampR - 0.7f) {
            const float cov = (lampR + 0.7f - d) * 0.714f;
            col = blend565(col, lampC, (uint8_t)((cov > 1.0f ? 1.0f : cov) * 255.0f));
          } else {
            col = lampC;
          }
        }
        break;
      }

      // 外轮廓抗锯齿混合
      if (sd > -0.8f) {
        float cov = (0.8f - sd) * 0.625f;
        if (cov < 0.0f) cov = 0.0f;
        if (cov > 1.0f) cov = 1.0f;
        col = blend565(outerBg, col, (uint8_t)(cov * 255.0f));
      }
      row[lx] = col;
    }
    gfx->rawBlit((int16_t)px0, (int16_t)(py0 + ly), row, (int16_t)pw, 1);
  }
}

// ---------------------------------------------------------------------------
// 限速 / 电子眼圆牌 (右侧中心, 靠圆边)
//   - 仅当检测到前方有效限速摄像头 (0 < camD <= 500m) 时显示摄像头标志
//   - 经过摄像头位置后立即取消摄像头标志，其余时间显示当前路段限速值
// ---------------------------------------------------------------------------
static bool     s_camActive = false;
static int16_t  s_plateKey = -32768;

static void drawSpeedLimit(const NavData& nav, bool force) {
  const uint32_t now = millis();
  const int32_t effLimit = effectiveNavSpeedLimit(nav.spdLimit, nav.cruiseLimit, now);
  const bool camActive = (nav.camN > 0) && (nav.camD > 0) && (nav.camD <= 500);
  const int16_t plateKey = (int16_t)(camActive ? 1000
                                               : (effLimit > 0 ? effLimit : -1));
  if (!force && plateKey == s_plateKey && camActive == s_camActive) return;
  s_plateKey = plateKey;
  s_camActive = camActive;
  if (Serial.availableForWrite() >= 48) {
    Serial.printf("[PLATE] %s lim=%ld (nav=%d) camD=%ld\n",
                  camActive ? "camera" : "limit", (long)effLimit,
                  (int)nav.spdLimit, (long)nav.camD);
  }

  const int box = (LIMIT_R + 5) * 2;
  gfx->fillRect(LIMIT_CX - LIMIT_R - 5, LIMIT_CY - LIMIT_R - 5, box, box, P.bg);

  if (plateKey < 0) return;

  // 实心红圆套实心白圆: 466 物理分辨率下圆环连续厚实无白缝
  gfx->fillCircle(LIMIT_CX, LIMIT_CY, LIMIT_R, P.red);
  gfx->fillCircle(LIMIT_CX, LIMIT_CY, LIMIT_R - 3, P.white);

  if (camActive) {
    const int sz = 36;
    naviDrawCameraIcon(LIMIT_CX - sz / 2, LIMIT_CY - sz / 2 - 1, sz, 0x0000, P.white);
  } else {
    char num[8];
    snprintf(num, sizeof(num), "%ld", (long)effLimit);
    const int px = (effLimit >= 100) ? 24 : 32;
    const int inkCy = (px == 32) ? 14 : 10;
    const int w = naviTextWidth(num, px);
    naviDrawText(num, LIMIT_CX - w / 2, LIMIT_CY - inkCy, px, 0x0000, P.white);
  }
}

static void drawTrafficLightModule(const TlBarStyle& st, bool active, int8_t activeStatus,
                                   bool hasArrow, uint8_t dir, int32_t secShown,
                                   bool needFullBar) {
  const int arrowBlockW = hasArrow ? (st.arrowSz + st.arrowGap) : 0;
  const int totalW = arrowBlockW + st.boxW + st.secGap + st.secW;
  const int startX = SCREEN_CX - totalW / 2;
  const int boxX = startX + arrowBlockW;
  const int boxY = st.cy - st.boxH / 2;
  const int secX = boxX + st.boxW + st.secGap;
  const int txtY0 = st.cy - 25;   // 56px 数字墨迹中心偏移 25px, 字框 [cy-25 .. cy+31]

  if (needFullBar) {
    const int maxTotalW = st.arrowSz + st.arrowGap + st.boxW + st.secGap + st.secW;
    const int clearX = SCREEN_CX - maxTotalW / 2 - 4;
    const int barY0 = boxY - 2;
    const int barY1 = boxY + st.boxH + 2;
    const int clearY0 = barY0 < txtY0 ? barY0 : txtY0;
    const int clearY1 = barY1 > (txtY0 + 56) ? barY1 : (txtY0 + 56);
    gfx->fillRect(clearX, clearY0, maxTotalW + 8, clearY1 - clearY0, P.bg);
    if (hasArrow) {
      naviDrawActionIcon(pilotTrafficLightAction(dir), startX,
                         st.cy - st.arrowSz / 2, st.arrowSz,
                         tlColor(activeStatus), P.bg);
    }
    drawPhysicalTrafficLightBar(boxX, boxY, st, activeStatus, P.bg);
  } else {
    // 仅读秒数字变化: 只清右侧外部读秒槽 (<0.2ms, 零闪烁不重绘灯箱)
    gfx->fillRect(secX - 2, txtY0, st.secW + 4, 56, P.bg);
  }

  char sec[8];
  if (active && secShown >= 0) snprintf(sec, sizeof(sec), "%d", (int)secShown);
  else snprintf(sec, sizeof(sec), "--");

  // 样式 A 外部大读秒: 1~2 位数字使用 56px (物理 72px), 3 位数自动降档 40px, 无灯 "--" 用 40px 居中不越界
  int px = (sec[0] == '-') ? 40 : st.txtPx;
  int w = naviTextWidth(sec, px);
  if (w > st.maxTxtW && px > 40) {
    px = 40;
    w = naviTextWidth(sec, px);
  }
  if (w > st.maxTxtW && px > 32) {
    px = 32;
    w = naviTextWidth(sec, px);
  }
  const int inkCy = (sec[0] == '-')
      ? ((px == 40) ? 22 : 17)
      : ((px == 56) ? 25 : (px == 40) ? 18 : 14);
  const int numCx = secX + st.secW / 2;
  naviDrawText(sec, numCx - w / 2, st.cy - inkCy, px, tlColor(activeStatus), P.bg);
}

static void drawLight(const NavData& nav, bool force) {
  const uint32_t now = millis();
  const bool pilot = nav.pilotLight.source == 2;
  const int8_t source = pilot ? 2 : 0;
  const uint8_t direction = pilot ? nav.pilotLight.direction : 0;
  int32_t shown;
  int8_t status;
  bool stale;
  if (pilot) {
    shown = pilotTrafficLightSeconds(nav.pilotLight, now);
    status = nav.pilotLight.status;
    stale = shown < 0;
  } else {
    if (nav.tlS != s_tlRxSec || nav.tlStatus != s_tlRxStatus || s_tlShowSource == 2) {
      s_tlRxSec = nav.tlS;
      s_tlRxStatus = nav.tlStatus;
      s_tlRxMs = now;
    }
    const bool hasData = (s_tlRxStatus >= 0 || s_tlRxSec >= 0);
    stale = !hasData || (uint32_t)(now - s_tlRxMs) > 30000u;
    shown = s_tlRxSec;
    status = s_tlRxStatus;
    if (shown >= 0) {
      shown -= (int32_t)((uint32_t)(now - s_tlRxMs) / 1000u);
      if (shown < 0) shown = 0;
    }
  }
  const bool active = !stale;
  const int8_t activeStatus = active ? status : -1;
  const uint8_t fallbackDir = (nav.act == 2 || nav.act == 4 || nav.act == 6) ? 1u
                            : ((nav.act == 3 || nav.act == 5 || nav.act == 7) ? 3u
                            : ((nav.act == 8 || nav.act == 19) ? 4u : 2u));
  const bool hasArrow = active && (pilot ? (direction > 0) : true);
  const uint8_t dir = hasArrow ? (pilot ? direction : fallbackDir) : 0;
  // Pilot color-only lamp (shown == 0) lights the lamp + arrow and renders "--" instead of "0".
  const int32_t secShown = active ? ((pilot && shown == 0) ? -1 : shown) : -1;

  if (!force && s_tlBarDrawn && secShown == s_tlShowSec && activeStatus == s_tlShowStatus &&
      source == s_tlShowSource && hasArrow == s_tlBarHasArrow && dir == s_tlBarDir) {
    return;
  }

  const bool needFullBar = force || !s_tlBarDrawn || activeStatus != s_tlBarStatus ||
                           hasArrow != s_tlBarHasArrow || dir != s_tlBarDir;

  s_tlShowSec = secShown;
  s_tlShowStatus = activeStatus;
  s_tlShowSource = source;
  s_tlShowDirection = direction;

  drawTrafficLightModule(kNavTlStyle, active, activeStatus, hasArrow, dir, secShown, needFullBar);
  if (needFullBar) {
    s_tlBarDrawn = true;
    s_tlBarStatus = activeStatus;
    s_tlBarHasArrow = hasArrow;
    s_tlBarDir = dir;
  }
}

static void drawTrip(const NavData& nav, bool force) {
  char l1[40], l2[24];
  char num[12];
  const char* unit = "";
  fmtDistance(nav.distM, num, sizeof(num), &unit);
  if (nav.distM < 0) {
    snprintf(l1, sizeof(l1), "剩余--");
  } else {
    snprintf(l1, sizeof(l1), "剩余%s%s", num, unit);
    if (naviTextWidth(l1, 16) > 86) {
      snprintf(l1, sizeof(l1), "剩%s%s", num, unit);
    }
  }
  if (nav.eta.length() == 0 || nav.eta == "-") snprintf(l2, sizeof(l2), "预计--");
  else snprintf(l2, sizeof(l2), "预计%s", nav.eta.c_str());

  slotDrawLeft(s_trip1, l1, TRIP_X, TRIP_Y1, 16, P.muted, P.bg, force);
  slotDrawLeft(s_trip2, l2, TRIP_X, TRIP_Y2, 16, P.muted, P.bg, force);
}

static void drawPageDots(int activeSlot) {
  const uint16_t onCol = s_dark ? rgb565(0x38, 0xBD, 0xF8) : rgb565(0x02, 0x84, 0xC7);
  const uint16_t offCol = s_dark ? rgb565(0x28, 0x34, 0x44) : rgb565(0xB8, 0xC4, 0xD2);
  constexpr int16_t y = 447;
  for (int i = 0; i < 4; ++i) {
    const int16_t cx = (int16_t)(PANEL_CX + (i * 2 - 3) * 8);
    gfx->rawFillCircle(cx, y, (i == activeSlot) ? 4 : 2, (i == activeSlot) ? onCol : offCol);
  }
}

static void drawNavAll(const NavData& nav, bool connected) {
  fillCircleContent(P.bg);

  slotReset(s_clock);
  slotReset(s_status);
  slotReset(s_hint);
  slotReset(s_bottom);
  slotReset(s_diag);
  slotReset(s_trip1);
  slotReset(s_trip2);
  slotReset(s_distNum);
  slotReset(s_distUnit);
  s_lastAct = -999;
  s_lastTlS = -9999;
  s_lastTlStatus = -9999;
  s_tlBarDrawn = false;
  s_tlBarStatus = -99;
  s_tlBarHasArrow = false;
  s_tlBarDir = 0;
  s_plateKey = -32768;
  s_camActive = false;
  s_lastSpeed = -9999;
  s_lastSpeedAlert = false;
  s_lastArcStep = -999;
  s_lastArcTrafficSig = 0xFFFFFFFFu;

  bitmapAnchorFit(1, SCREEN_CX, ROAD_Y, 1.25f, 22.0f, 152.0f);
  bitmapAnchorFit(2, SCREEN_CX, NEXT_Y, 1.20f, 26.0f, 250.0f);
  naviBitmapForget(1);
  naviBitmapForget(2);
  naviBitmapFlush(1, true);
  naviBitmapFlush(2, true);

  const int effAct = (nav.navActive && nav.act > 0) ? nav.act : -1;
  if (effAct > 0) {
    naviDrawActionIcon(effAct, ICON_X, ICON_Y, ICON_SZ, P.amber, P.bg);
  }
  s_lastAct = effAct;

  drawTopQuarterProgressArc(nav, true);
  drawDistance(nav, true);
  drawTrip(nav, true);
  drawLight(nav, true);
  drawSpeedLimit(nav, true);
  drawSpeed(nav, true);
  drawPageDots(2);
  updateOverspeedEdgeGlow(nav.navActive ? nav.navOverspeedLevel : nav.cruiseOverspeedLevel);
  (void)connected;
}

static void updateNav(const NavData& nav, bool connected) {
  const int effAct = (nav.navActive && nav.act > 0) ? nav.act : -1;
  if (effAct != s_lastAct) {
    gfx->fillRect(ICON_X - 1, ICON_Y - 1, ICON_SZ + 2, ICON_SZ + 2, P.bg);
    if (effAct > 0) {
      naviDrawActionIcon(effAct, ICON_X, ICON_Y, ICON_SZ, P.amber, P.bg);
    }
    s_lastAct = effAct;
  }
  drawTopQuarterProgressArc(nav, false);
  drawDistance(nav, false);
  drawTrip(nav, false);
  drawLight(nav, false);
  drawSpeedLimit(nav, false);
  drawSpeed(nav, false);
  bitmapAnchorFit(1, SCREEN_CX, ROAD_Y, 1.25f, 22.0f, 152.0f);
  bitmapAnchorFit(2, SCREEN_CX, NEXT_Y, 1.20f, 26.0f, 250.0f);
  naviBitmapFlush(1, false);
  naviBitmapFlush(2, false);
  updateOverspeedEdgeGlow(nav.navActive ? nav.navOverspeedLevel : nav.cruiseOverspeedLevel);
  (void)connected;
}

// ---------------------------------------------------------------------------
// 待机页
// ---------------------------------------------------------------------------
// 首页/独立红绿灯页顶部导航名称直接以 466x466 原生 40px (物理 52px) 字体绘制，
// 避免手机端旧版 FFE2 area 4 小号位图覆盖导致连接蓝牙后字号回缩或放大发虚。
static void drawStandbyTitle(bool force) {
  slotDraw(s_title, "Navigation", SCREEN_CX, 58, 40, P.text, P.bg, force);
}

extern const char* bootDiagText();

static void drawStandbyAll(const NavData& nav, bool connected) {
  fillCircleContent(P.bg);

  slotReset(s_title);
  slotReset(s_clock);
  slotReset(s_status);
  slotReset(s_hint);
  slotReset(s_bottom);
  slotReset(s_trip1);
  slotReset(s_trip2);
  slotReset(s_distNum);
  slotReset(s_distUnit);
  s_lastAct = -999;
  s_lastSpeed = -9999;
  s_lastSpeedAlert = false;
  s_lastArcStep = -999;
  s_lastArcTrafficSig = 0xFFFFFFFFu;
  s_lastTlS = -9999;
  s_lastTlStatus = -9999;
  s_tlBarDrawn = false;
  updateOverspeedEdgeGlow(0, true);

  drawStandbyTitle(true);

  char clock[8];
  if (nav.clock.length() >= 5) snprintf(clock, sizeof(clock), "%s", nav.clock.c_str());
  else snprintf(clock, sizeof(clock), "--:--");
  slotDraw(s_clock, clock, SCREEN_CX, 137, 56, P.text, P.bg, true);

  slotDraw(s_status, connected ? "已连接" : "未连接", SCREEN_CX, 201, 24,
           connected ? P.green : P.muted, P.bg, true);
  slotDraw(s_hint, connected ? "请开启高德导航" : "手机蓝牙", SCREEN_CX, 237, 20,
           P.muted, P.bg, true);
  slotDraw(s_bottom, "手机导航", SCREEN_CX, 287, 16, P.muted, P.bg, true);
  const char* diag = bootDiagText();
  if (diag && diag[0]) slotDraw(s_diag, diag, SCREEN_CX, 316, 16, P.amber, P.bg, true);
  drawPageDots(0);
}

static void updateStandby(const NavData& nav, bool connected) {
  if (bootDiagText()[0]) slotDraw(s_diag, bootDiagText(), SCREEN_CX, 316, 16, P.amber, P.bg);
  char clock[8];
  if (nav.clock.length() >= 5) snprintf(clock, sizeof(clock), "%s", nav.clock.c_str());
  else snprintf(clock, sizeof(clock), "--:--");
  slotDraw(s_clock, clock, SCREEN_CX, 137, 56, P.text, P.bg);
  slotDraw(s_status, connected ? "已连接" : "未连接", SCREEN_CX, 201, 24,
           connected ? P.green : P.muted, P.bg);
  slotDraw(s_hint, connected ? "请开启高德导航" : "手机蓝牙", SCREEN_CX, 237, 20,
           P.muted, P.bg);
  drawStandbyTitle(false);
  updateOverspeedEdgeGlow(0, true);

  s_lastConnected = connected;
}

// ---------------------------------------------------------------------------
// 独立红绿灯页 (TrafficPilot)
// ---------------------------------------------------------------------------
static TextSlot s_pilotSeconds;
static int32_t s_pilotShownSeconds = -1;
static int8_t s_pilotShownStatus = -1;
static uint8_t s_pilotShownDirection = 0;

static void updateTraffic(const NavData& nav, bool connected, bool force) {
  char clock[8];
  if (nav.clock.length() >= 5) snprintf(clock, sizeof(clock), "%s", nav.clock.c_str());
  else snprintf(clock, sizeof(clock), "--:--");
  slotDraw(s_clock, clock, SCREEN_CX, 112, 32, P.text, P.bg, force);
  slotDraw(s_status, connected ? "已连接" : "未连接", SCREEN_CX, 292, 20,
           connected ? P.green : P.muted, P.bg, force);
  drawStandbyTitle(force);

  const int32_t seconds = pilotTrafficLightSeconds(nav.pilotLight, millis());
  const int8_t status = nav.pilotLight.status;
  const uint8_t direction = nav.pilotLight.direction;
  if (!force && seconds == s_pilotShownSeconds && status == s_pilotShownStatus &&
      direction == s_pilotShownDirection) return;
  s_pilotShownSeconds = seconds;
  s_pilotShownStatus = status;
  s_pilotShownDirection = direction;
  gfx->fillRect(88, 152, 184, 64, P.bg);
  slotClear(s_pilotSeconds, P.bg);
  if (seconds < 0) return;
  naviDrawActionIcon(pilotTrafficLightAction(direction), 108, 156, 56,
                     tlColor(status), P.bg);
  if (!naviDrawLightIcon(status, 232, 184, P.bg)) {
    gfx->fillCircle(232, 184, 20, tlColor(status));
  }
  char text[8];
  if (seconds > 0) snprintf(text, sizeof(text), "%d", (int)seconds);
  else snprintf(text, sizeof(text), "--");
  slotDraw(s_pilotSeconds, text, SCREEN_CX, 226, seconds > 0 ? 56 : 40, tlColor(status), P.bg, true);
}

static void drawTrafficAll(const NavData& nav, bool connected) {
  fillCircleContent(P.bg);
  slotReset(s_title);
  slotReset(s_clock);
  slotReset(s_status);
  slotReset(s_pilotSeconds);
  s_pilotShownSeconds = -1;
  s_pilotShownStatus = -1;
  s_pilotShownDirection = 0;
  updateOverspeedEdgeGlow(0, true);
  updateTraffic(nav, connected, true);
}

// ---------------------------------------------------------------------------
// 独立巡航页 (独立系统 GPS 车速 + 路段限速 + 红绿灯读秒)
// ---------------------------------------------------------------------------
static TextSlot s_cruiseSpeed;
static int32_t s_cruiseShownSpeed = -999;
static int32_t s_cruiseShownLimit = -999;
static int32_t s_cruiseShownSeconds = -999;
static bool s_cruiseBarDrawn = false;
static int8_t s_cruiseBarStatus = -99;
static bool s_cruiseBarHasArrow = false;
static uint8_t s_cruiseBarDir = 0;
static bool s_cruiseShownAlert = false;
static bool s_cruiseShownCam = false;
static int32_t s_cruiseLegacySec = -1;
static int8_t s_cruiseLegacyStatus = -1;
static uint32_t s_cruiseLegacyMs = 0;

static void updateCruise(const NavData& nav, bool connected, bool force) {
  const uint32_t now = millis();
  char clock[8];
  snprintf(clock, sizeof(clock), "%s", nav.clock.length() >= 5 ? nav.clock.c_str() : "--:--");
  slotDraw(s_clock, clock, SCREEN_CX, 32, 32, P.text, P.bg, force);
  const int32_t osmDist = osmSignalDistance(nav.osmSignal, now);
  if (osmDist >= 0) {
    char distText[32];
    snprintf(distText, sizeof(distText), "前方路口 %ld米", (long)osmDist);
    slotDraw(s_status, distText, SCREEN_CX, 298, 20, P.amber, P.bg, force);
  } else {
    slotDraw(s_status, connected ? "已连接" : "未连接", SCREEN_CX, 298, 20,
             connected ? P.green : P.muted, P.bg, force);
  }

  const int32_t rawSpeed = cruiseValue(nav.cruiseSpeed, now);
  const int32_t speed = rawSpeed < 0 ? -1 : (rawSpeed + 5) / 10;
  const int32_t limit = cruiseValue(nav.cruiseLimit, now);
  const int32_t camDist = cruiseValue(nav.cruiseCamera, now);
  const bool camActive = (camDist > 0 && camDist <= 500);
  const bool alert = rawSpeed >= 0 && limit > 0 && (nav.cruiseOverspeed || nav.cruiseOverspeedLevel >= 165u);
  updateOverspeedEdgeGlow(nav.cruiseOverspeedLevel);
  if (force || speed != s_cruiseShownSpeed || alert != s_cruiseShownAlert) {
    char text[8];
    if (speed < 0) snprintf(text, sizeof(text), "--");
    else snprintf(text, sizeof(text), "%ld", (long)speed);
    slotDraw(s_cruiseSpeed, text, 150, 108, 56, alert ? P.red : P.text, P.bg, true);
    slotDraw(s_hint, speed < 0 ? "等待定位" : "GPS", 150, 77, 20,
             speed < 0 ? P.amber : P.muted, P.bg, true);
    s_cruiseShownSpeed = speed;
  }
  if (force || limit != s_cruiseShownLimit || camActive != s_cruiseShownCam || alert != s_cruiseShownAlert) {
    gfx->fillRect(249, 106, 66, 66, P.bg);
    const uint16_t ringCol = (camActive || alert || limit > 0) ? P.red : P.muted;
    gfx->fillCircle(282, 139, 29, ringCol);
    gfx->fillCircle(282, 139, 25, P.white);
    if (camActive) {
      const int sz = 34;
      naviDrawCameraIcon(282 - sz / 2, 139 - sz / 2 - 1, sz, 0x0000, P.white);
    } else {
      char text[8];
      if (limit < 0) snprintf(text, sizeof(text), "--");
      else snprintf(text, sizeof(text), "%ld", (long)limit);
      const int px = limit >= 100 ? 24 : 32;
      const int inkCy = px == 32 ? 14 : 10;
      naviDrawText(text, 282 - naviTextWidth(text, px) / 2, 139 - inkCy, px, 0x0000, P.white);
    }
    s_cruiseShownLimit = limit;
    s_cruiseShownCam = camActive;
  }
  s_cruiseShownAlert = alert;

  int32_t seconds = -1;
  int8_t status = -1;
  uint8_t direction = 0;
  if (nav.pilotLight.source == 2) {
    seconds = pilotTrafficLightSeconds(nav.pilotLight, now);
    if (seconds >= 0) {
      status = nav.pilotLight.status;
      direction = nav.pilotLight.direction;
    }
  } else {
    if (nav.tlS != s_cruiseLegacySec || nav.tlStatus != s_cruiseLegacyStatus) {
      s_cruiseLegacySec = nav.tlS;
      s_cruiseLegacyStatus = nav.tlStatus;
      s_cruiseLegacyMs = now;
    }
    if (s_cruiseLegacySec > 0 && (uint32_t)(now - s_cruiseLegacyMs) < 5000u) {
      seconds = s_cruiseLegacySec - (int32_t)((uint32_t)(now - s_cruiseLegacyMs) / 1000u);
      if (seconds > 0) status = s_cruiseLegacyStatus;
      else seconds = -1;
    }
  }
  const bool active = (seconds >= 0);
  const int8_t activeStatus = active ? status : -1;
  const bool hasArrow = active && direction > 0;
  const uint8_t dir = hasArrow ? direction : 0;
  const int32_t secShown = (active && seconds > 0) ? seconds : -1;
  if (force || !s_cruiseBarDrawn || secShown != s_cruiseShownSeconds ||
      activeStatus != s_cruiseBarStatus || hasArrow != s_cruiseBarHasArrow ||
      dir != s_cruiseBarDir) {
    const bool needFullBar = force || !s_cruiseBarDrawn || activeStatus != s_cruiseBarStatus ||
                             hasArrow != s_cruiseBarHasArrow || dir != s_cruiseBarDir;
    drawTrafficLightModule(kCruiseTlStyle, active, activeStatus, hasArrow, dir, secShown, needFullBar);
    s_cruiseShownSeconds = secShown;
    if (needFullBar) {
      s_cruiseBarDrawn = true;
      s_cruiseBarStatus = activeStatus;
      s_cruiseBarHasArrow = hasArrow;
      s_cruiseBarDir = dir;
    }
  }
}

static void drawCruiseAll(const NavData& nav, bool connected) {
  fillCircleContent(P.bg);
  slotReset(s_clock);
  slotReset(s_status);
  slotReset(s_hint);
  slotReset(s_cruiseSpeed);
  s_cruiseShownSpeed = s_cruiseShownLimit = s_cruiseShownSeconds = -999;
  s_cruiseBarDrawn = false;
  s_cruiseBarStatus = -99;
  s_cruiseBarHasArrow = false;
  s_cruiseBarDir = 0;
  s_cruiseShownAlert = false;
  s_cruiseShownCam = false;
  naviDrawTextCenter("km/h", 150, 171, 24, P.muted, P.bg);
  gfx->drawFastHLine(49, 205, 262, P.line);
  updateCruise(nav, connected, true);
  drawPageDots(3);
}

// ---------------------------------------------------------------------------
// 到达页
// ---------------------------------------------------------------------------
static bool s_endArrival = true;   // true=已到达, false=导航结束

void uiSetEndArrival(bool arrival) { s_endArrival = arrival; }

static void drawArrivedAll(const NavData& nav, bool connected) {
  updateOverspeedEdgeGlow(0, true);
  fillCircleContent(P.bg);
  slotReset(s_clock);
  slotReset(s_status);
  slotReset(s_hint);
  slotReset(s_bottom);

  naviDrawActionIcon(15, ICON_X, 70, ICON_SZ, P.green, P.bg);
  if (s_endArrival) {
    slotDraw(s_status, "到达目的地", SCREEN_CX, 168, 40, P.green, P.bg, true);
  } else {
    slotDraw(s_status, "导航结束", SCREEN_CX, 160, 40, P.text, P.bg, true);
    slotDraw(s_hint, "本次导航", SCREEN_CX, 212, 24, P.muted, P.bg, true);
  }
  char clock[8];
  if (nav.clock.length() >= 5) snprintf(clock, sizeof(clock), "%s", nav.clock.c_str());
  else snprintf(clock, sizeof(clock), "--:--");
  slotDraw(s_clock, clock, SCREEN_CX, 268, 32, P.text, P.bg, true);
  (void)connected;
}

// ---------------------------------------------------------------------------
// 对外
// ---------------------------------------------------------------------------
void uiBegin() {
  paletteSetDark(true);
  naviBitmapInit();
  naviBitmapSetColors(P.text, P.muted, P.bg);
  s_page = UI_STANDBY;
  s_force = true;
}

void uiForceRedraw() { s_force = true; }

void uiToggleTheme() {
  paletteSetDark(!s_dark);
  naviBitmapSetColors(P.text, P.muted, P.bg);
  s_force = true;
}

void uiSetDark(bool dark) {
  if (dark == s_dark) return;
  paletteSetDark(dark);
  naviBitmapSetColors(P.text, P.muted, P.bg);
  s_force = true;
}

void uiRender(const NavData& nav, bool connected, UiPage page) {
  if (page != s_page || s_force) {
    const bool changed = (page != s_page);
    s_page = page;
    s_force = false;
    if (changed) s_lastConnected = connected;
    if (page == UI_NAV) drawNavAll(nav, connected);
    else if (page == UI_ARRIVED) drawArrivedAll(nav, connected);
    else if (page == UI_TRAFFIC) drawTrafficAll(nav, connected);
    else if (page == UI_CRUISE) drawCruiseAll(nav, connected);
    else drawStandbyAll(nav, connected);
    return;
  }
  if (page == UI_NAV) updateNav(nav, connected);
  else if (page == UI_STANDBY) updateStandby(nav, connected);
  else if (page == UI_TRAFFIC) updateTraffic(nav, connected, false);
  else if (page == UI_CRUISE) updateCruise(nav, connected, false);
}
