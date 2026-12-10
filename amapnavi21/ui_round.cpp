// ---------------------------------------------------------------------------
// 360x360 圆屏导航 UI
//   待机页: 大时钟 + 连接状态
//   导航页: 道路名 / 转向图标 / 距离 / 下一道路 / 车道 / 车速 / 红绿灯
//   到达页: 已到达
// 所有坐标都落在半径 SAFE_R 的圆内。增量刷新只在数据变化时重画对应区域。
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
#include "ui_speedo.h"

Palette P;

// ---------------------------------------------------------------------------
// 排版常量
// ---------------------------------------------------------------------------
// 360x360 圆屏排版: y 越靠上下, 可用宽度越窄 (y=28 处可用约 200px),
// 所以道路名不能贴顶, 否则会被圆边裁掉。
static constexpr int ROAD_Y     = 40;   // area1 顶部 (y=40 处圆弦约 226px, 标题最宽 200)
static constexpr int ICON_X     = 140;
static constexpr int ICON_Y     = 70;
static constexpr int ICON_SZ    = 80;
static constexpr int DIST_Y     = 146;  // 56px 数字
static constexpr int NEXT_Y     = 216;  // area2 顶部 (最大高 26px)
static constexpr int LANE_Y     = 244;
static constexpr int SPEED_Y    = 292;   // 40px 数字
static constexpr int LIGHT_CX   = 261;   // 往左 25px (原 286)
static constexpr int LIGHT_CY   = 86;
static constexpr int LIGHT_TXT  = 106;
// 右侧中心靠圆边的限速/摄像头圆牌
static constexpr int LIMIT_CX   = 302;
static constexpr int LIMIT_CY   = 180;
static constexpr int LIMIT_R    = 30;
static constexpr int TRIP_CX    = 92;   // 往右挪, 否则"剩余"首字出圆被切
static constexpr int TRIP_Y1    = 80;
static constexpr int TRIP_Y2    = 104;

static bool s_dark = true;

void paletteSetDark(bool dark) {
  s_dark = dark;
  if (dark) {
    P.bg    = rgb565(0x04, 0x07, 0x0C);
    P.card  = rgb565(0x0C, 0x14, 0x1E);
    P.line  = rgb565(0x1D, 0x2E, 0x40);
    P.text  = rgb565(0xF3, 0xF7, 0xFB);
    P.muted = rgb565(0x8C, 0xA0, 0xB4);
    P.amber = rgb565(0xFF, 0xC8, 0x57);
    P.green = rgb565(0x4B, 0xE0, 0x86);
    P.red   = rgb565(0xFF, 0x55, 0x66);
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
// 文字槽: 只在内容变化时重绘, 并清掉上一帧更大的旧内容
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
    gfx->fillRect(s.x, s.y, s.w, s.h, bg);
  }
  slotReset(s);
}

static void slotDraw(TextSlot& s, const char* txt, int cx, int y, int px,
                     uint16_t fg, uint16_t bg, bool force = false) {
  if (!force && s.valid && strcmp(s.last, txt) == 0) return;
  if (s.valid && s.w > 0 && s.h > 0) gfx->fillRect(s.x, s.y, s.w, s.h, bg);
  const int w = naviTextWidth(txt, px);
  s.x = (int16_t)(cx - w / 2);
  s.y = (int16_t)y;
  s.w = (int16_t)w;
  s.h = (int16_t)px;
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

static TextSlot s_clock, s_status, s_hint, s_bottom, s_diag;
static TextSlot s_trip1, s_trip2, s_lightTxt;
static TextSlot s_distNum, s_distUnit;
static int s_lastAct = -999;
static int s_lastTlS = -9999, s_lastTlStatus = -9999;
static uint32_t s_lastLaneSig = 0xFFFFFFFFu;
static int s_lastSpeed = -9999;

// ---------------------------------------------------------------------------
// 工具
// ---------------------------------------------------------------------------
static void fillCircleContent(uint16_t color) {
  // 只清圆内区域, 圆外保持底色(圆屏边缘本来就看不到)
  gfx->fillRect(0, 0, SCREEN_W, SCREEN_H, color);
}

static void drawRing(uint16_t color) {
  gfx->drawCircle(SCREEN_CX, SCREEN_CX, SAFE_R + 2, color);
  gfx->drawCircle(SCREEN_CX, SCREEN_CX, SAFE_R + 3, color);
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

static uint32_t laneSignature(const NavData& n) {
  uint32_t h = 2166136261u;
  h = h * 16777619u ^ (uint32_t)n.laneN;
  for (int i = 0; i < n.laneN; ++i) {
    h = h * 16777619u ^ (uint32_t)(uint8_t)n.laneArrow[i];
    h = h * 16777619u ^ (uint32_t)(uint8_t)n.laneOpt[i];
    h = h * 16777619u ^ (uint32_t)n.laneRecDir[i];
  }
  return h;
}

// ---------------------------------------------------------------------------
// 车道条
// ---------------------------------------------------------------------------
static void drawLanes(const NavData& nav, bool force) {
  const uint32_t sig = laneSignature(nav);
  if (!force && sig == s_lastLaneSig) return;
  s_lastLaneSig = sig;

  const int maxW = 300;
  gfx->fillRect(20, LANE_Y - 2, SCREEN_W - 40, 52, P.bg);
  if (nav.laneN <= 0) return;

  const int n = nav.laneN > NAVI_MAX_LANES ? NAVI_MAX_LANES : nav.laneN;
  int size = 48;
  int gap = 2;
  if (n * (size + gap) > maxW) {
    size = maxW / n - gap;
    if (size < 30) size = 30;
  }
  const int totalW = n * size + (n - 1) * gap;
  int x = SCREEN_CX - totalW / 2;

  for (int i = 0; i < n; ++i) {
    const int code = nav.laneArrow[i];
    const bool rec = nav.laneOpt[i] != 0;
    const uint16_t normal = P.muted;
    const uint16_t active = P.text;

    if (rec && nav.laneRecDir[i] != 0) {
      // 复合车道: 只把推荐子方向点亮
      naviDrawLaneIconSplit(code, nav.laneRecDir[i], x, LANE_Y, size,
                            active, normal, P.bg);
    } else {
      naviDrawLaneIcon(code, x, LANE_Y, size, rec ? active : normal, P.bg);
      if (rec) {
        gfx->drawRect(x - 1, LANE_Y - 1, size + 2, size + 2, P.amber);
      }
    }
    x += size + gap;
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
  // 清掉上一组
  if (s_distNum.valid) {
    const int x0 = s_distNum.x < s_distUnit.x ? s_distNum.x : s_distUnit.x;
    const int x1 = s_distNum.x + s_distNum.w > s_distUnit.x + s_distUnit.w
                       ? s_distNum.x + s_distNum.w
                       : s_distUnit.x + s_distUnit.w;
    gfx->fillRect(x0, DIST_Y, x1 - x0, 56, P.bg);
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
  if (!force && spd == s_lastSpeed) return;
  s_lastSpeed = spd;

  char num[12];
  if (spd < 0) snprintf(num, sizeof(num), "--");
  else snprintf(num, sizeof(num), "%d", spd);

  const int wNum = naviTextWidth(num, 40);
  const int wUnit = naviTextWidth("km/h", 16);
  const int gap = 6;
  const int totalW = wNum + gap + wUnit;
  const int x = SCREEN_CX - totalW / 2;

  gfx->fillRect(80, SPEED_Y - 2, 200, 46, P.bg);
  naviDrawText(num, x, SPEED_Y, 40, spd < 0 ? P.muted : P.text, P.bg);
  naviDrawText("km/h", x + wNum + gap, SPEED_Y + 40 - 16, 16, P.muted, P.bg);
}

// ---------------------------------------------------------------------------
// 红绿灯读秒
//   手机按 ~1Hz 下发 {tl_status, tl_s}; 两次下发之间固件本地递减, 保证每秒都在走。
//   超过 30s 没有新数据则整块隐藏, 避免显示一个已经冻结的数字。
// ---------------------------------------------------------------------------
static int32_t  s_tlRxSec = -999;      // 最近一次下发的秒数
static int8_t   s_tlRxStatus = -99;    // 最近一次下发的灯态
static uint32_t s_tlRxMs = 0;          // 收到时间
static int32_t  s_tlShowSec = -999;    // 当前已显示
static int8_t   s_tlShowStatus = -99;
static bool     s_tlShowVisible = false;

static uint16_t tlColor(int8_t st) {
  if (st == 2 || st == 3) return P.red;     // 红
  if (st == 4 || st == 5) return P.green;   // 绿
  if (st == 8) return P.amber;              // 黄
  return P.muted;
}


// ---------------------------------------------------------------------------
// 限速 / 电子眼圆牌 (右侧中心, 靠圆边)
//   - 平时显示当前路段限速 (白底红圈黑字, 中国限速牌样式)
//   - 收到电子眼数据时优先显示摄像头图形, 10 秒无新数据后回到限速
// ---------------------------------------------------------------------------
static uint32_t s_camKey = 0;
static uint32_t s_camSeenMs = 0;
static bool     s_camActive = false;
static int16_t  s_plateKey = -32768;

static void drawSpeedLimit(const NavData& nav, bool force) {
  // 只有电子眼真正临近 (<=500m) 才抢占显示; 远处的电子眼保持显示限速
  const bool camNear = (nav.camN > 0) && (nav.camD >= 0) && (nav.camD <= 500);
  if (camNear) s_camSeenMs = millis();
  const bool camActive = (s_camSeenMs != 0) && (millis() - s_camSeenMs < 10000u);

  const int16_t plateKey = (int16_t)(camActive ? 1000 + nav.camN
                                               : (nav.spdLimit > 0 ? nav.spdLimit : -1));
  if (!force && plateKey == s_plateKey && camActive == s_camActive) return;
  s_plateKey = plateKey;
  s_camActive = camActive;
  Serial.printf("[PLATE] %s lim=%d camD=%ld\n", camActive ? "camera" : "limit",
                (int)nav.spdLimit, (long)nav.camD);

  // 清掉整块
  const int box = (LIMIT_R + 5) * 2;
  gfx->fillRect(LIMIT_CX - LIMIT_R - 5, LIMIT_CY - LIMIT_R - 5, box, box, P.bg);

  if (plateKey < 0) return;   // 既无限速也无电子眼

  // 白底 + 红色圆环
  gfx->fillCircle(LIMIT_CX, LIMIT_CY, LIMIT_R, P.white);
  gfx->drawCircle(LIMIT_CX, LIMIT_CY, LIMIT_R, P.red);
  gfx->drawCircle(LIMIT_CX, LIMIT_CY, LIMIT_R - 1, P.red);
  gfx->drawCircle(LIMIT_CX, LIMIT_CY, LIMIT_R - 2, P.red);

  if (camActive) {
    // CCTV 摄像头剪影
    const int sz = 36;
    naviDrawCameraIcon(LIMIT_CX - sz / 2, LIMIT_CY - sz / 2 - 1, sz, 0x0000, P.white);
  } else {
    char num[8];
    snprintf(num, sizeof(num), "%d", (int)nav.spdLimit);
    // 字库只有 16/20/24/32/40/56 六种字号, 传其它值 findGlyph 返回空 -> 什么都不画
    const int px = (nav.spdLimit >= 100) ? 24 : 32;
    // 数字墨迹在字框内: 32px 占 y=2..26(中心14), 24px 占 y=1..19(中心10)
    const int inkCy = (px == 32) ? 14 : 10;
    const int w = naviTextWidth(num, px);
    naviDrawText(num, LIMIT_CX - w / 2, LIMIT_CY - inkCy, px, 0x0000, P.white);
  }
}

static void drawLight(const NavData& nav, bool force) {
  // 新数据到达 -> 重置本地倒计时基准
  if (nav.tlS != s_tlRxSec || nav.tlStatus != s_tlRxStatus) {
    s_tlRxSec = nav.tlS;
    s_tlRxStatus = nav.tlStatus;
    s_tlRxMs = millis();
  }

  const bool hasData = (s_tlRxStatus >= 0 || s_tlRxSec >= 0);
  const bool stale = !hasData || (millis() - s_tlRxMs) > 30000u;
  if (stale) {
    if (s_tlShowVisible || force) {
      gfx->fillRect(LIGHT_CX - 28, LIGHT_CY - 24, 56, 78, P.bg);
      slotReset(s_lightTxt);
      s_tlShowVisible = false;
      s_tlShowSec = -999;
      s_tlShowStatus = -99;
    }
    return;
  }

  int32_t shown = s_tlRxSec;
  if (shown >= 0) {
    shown -= (int32_t)((millis() - s_tlRxMs) / 1000u);
    if (shown < 0) shown = 0;
  }
  if (!force && shown == s_tlShowSec && s_tlRxStatus == s_tlShowStatus) return;

  s_tlShowSec = shown;
  s_tlShowStatus = s_tlRxStatus;
  s_tlShowVisible = true;

  gfx->fillRect(LIGHT_CX - 28, LIGHT_CY - 24, 56, 78, P.bg);
  if (!naviDrawLightIcon(s_tlRxStatus, LIGHT_CX, LIGHT_CY, P.bg)) {
    gfx->fillCircle(LIGHT_CX, LIGHT_CY, 15, tlColor(s_tlRxStatus));
  }
  char sec[8];
  if (shown >= 0) snprintf(sec, sizeof(sec), "%d", (int)shown);
  else snprintf(sec, sizeof(sec), "-");
  slotDraw(s_lightTxt, sec, LIGHT_CX, LIGHT_TXT, 26, tlColor(s_tlRxStatus), P.bg, true);
}

static void drawTrip(const NavData& nav, bool force) {
  char l1[40], l2[24];
  char num[12];
  const char* unit = "";
  fmtDistance(nav.distM, num, sizeof(num), &unit);
  if (nav.distM < 0) snprintf(l1, sizeof(l1), "剩余 --");
  else snprintf(l1, sizeof(l1), "剩余 %s%s", num, unit);
  if (nav.eta.length() == 0 || nav.eta == "-") snprintf(l2, sizeof(l2), "预计 --");
  else snprintf(l2, sizeof(l2), "预计 %s", nav.eta.c_str());

  slotDraw(s_trip1, l1, TRIP_CX, TRIP_Y1, 16, P.muted, P.bg, force);
  slotDraw(s_trip2, l2, TRIP_CX, TRIP_Y2, 16, P.muted, P.bg, force);
}

static void drawNavAll(const NavData& nav, bool connected) {
  fillCircleContent(P.bg);
  drawRing(P.line);

  slotReset(s_clock);
  slotReset(s_status);
  slotReset(s_hint);
  slotReset(s_bottom);
  slotReset(s_diag);
  slotReset(s_trip1);
  slotReset(s_trip2);
  slotReset(s_lightTxt);
  slotReset(s_distNum);
  slotReset(s_distUnit);
  s_lastAct = -999;
  s_lastTlS = -9999;
  s_lastTlStatus = -9999;
  s_plateKey = -32768;
  s_camKey = 0;
  s_camSeenMs = 0;
  s_lastLaneSig = 0xFFFFFFFFu;
  s_lastSpeed = -9999;

  bitmapAnchorFit(1, SCREEN_CX, ROAD_Y, 1.35f, 26.0f, 200.0f);
  bitmapAnchorFit(2, SCREEN_CX, NEXT_Y, 1.20f, 26.0f, 250.0f);
  naviBitmapForget(1);
  naviBitmapForget(2);
  naviBitmapFlush(1, true);
  naviBitmapFlush(2, true);

  naviDrawActionIcon(nav.act, ICON_X, ICON_Y, ICON_SZ, P.amber, P.bg);
  s_lastAct = nav.act;

  drawDistance(nav, true);
  drawTrip(nav, true);
  drawLight(nav, true);
  drawSpeedLimit(nav, true);
  drawLanes(nav, true);
  drawSpeed(nav, true);
  (void)connected;
}

static void updateNav(const NavData& nav, bool connected) {
  if (nav.act != s_lastAct) {
    gfx->fillRect(ICON_X, ICON_Y, ICON_SZ, ICON_SZ, P.bg);
    naviDrawActionIcon(nav.act, ICON_X, ICON_Y, ICON_SZ, P.amber, P.bg);
    s_lastAct = nav.act;
  }
  drawDistance(nav, false);
  drawTrip(nav, false);
  drawLight(nav, false);
  drawSpeedLimit(nav, false);
  drawLanes(nav, false);
  drawSpeed(nav, false);
  bitmapAnchorFit(1, SCREEN_CX, ROAD_Y, 1.35f, 26.0f, 200.0f);
  bitmapAnchorFit(2, SCREEN_CX, NEXT_Y, 1.20f, 26.0f, 250.0f);
  naviBitmapFlush(1, false);
  naviBitmapFlush(2, false);
  (void)connected;
}

// ---------------------------------------------------------------------------
// 待机页
// ---------------------------------------------------------------------------
// 待机标题(手机下发 area4)排版: 顶部从 TITLE_Y 开始, 居中, 并限制最大宽高,
// 保证不会顶到上方的状态图标行或下方的时钟。
static void standbyTitleAnchor() {
  const int TITLE_Y = 44;
  const float kMaxH = 40.0f;    // 标题最大高度
  const float kMaxW = 220.0f;   // 标题最大宽度 (y=44 处圆内可用宽度约 236)
  float sc = 1.0f;
  NaviBitmapArea* a = naviBitmapArea(4);
  if (a != nullptr && a->w > 0 && a->h > 0) {
    const float scH = kMaxH / (float)a->h;
    const float scW = kMaxW / (float)a->w;
    if (scH < sc) sc = scH;
    if (scW < sc) sc = scW;
    if (sc < 0.35f) sc = 0.35f;
  }
  naviBitmapSetAnchor(4, SCREEN_CX, TITLE_Y, sc);
}

extern const char* bootDiagText();

static int s_stdDy = 0;   // 无标题时整体上移, 保持视觉居中

static void drawStandbyAll(const NavData& nav, bool connected) {
  fillCircleContent(P.bg);
  drawRing(P.line);

  slotReset(s_clock);
  slotReset(s_status);
  slotReset(s_hint);
  slotReset(s_bottom);
  slotReset(s_trip1);
  slotReset(s_trip2);
  slotReset(s_lightTxt);
  slotReset(s_distNum);
  slotReset(s_distUnit);
  s_lastAct = -999;
  s_lastSpeed = -9999;
  s_lastTlS = -9999;
  s_lastTlStatus = -9999;
  s_lastLaneSig = 0xFFFFFFFFu;

  // 手机下发的自定义标题(area4)优先, 否则用状态文字
  standbyTitleAnchor();
  naviBitmapForget(4);
  const bool hasTitle = naviBitmapFlush(4, true);
  s_stdDy = hasTitle ? 0 : -26;   // 没标题就把整块往上挪 26, 保持居中

  char clock[8];
  if (nav.clock.length() >= 5) snprintf(clock, sizeof(clock), "%s", nav.clock.c_str());
  else snprintf(clock, sizeof(clock), "--:--");
  slotDraw(s_clock, clock, SCREEN_CX, 126 + s_stdDy, 56, P.text, P.bg, true);

  slotDraw(s_status, connected ? "已连接" : "未连接", SCREEN_CX, 196 + s_stdDy, 24,
           connected ? P.green : P.muted, P.bg, true);
  slotDraw(s_hint, connected ? "请开启高德导航" : "手机蓝牙", SCREEN_CX, 234 + s_stdDy, 20,
           P.muted, P.bg, true);
  slotDraw(s_bottom, "手机导航", SCREEN_CX, 280 + s_stdDy, 16, P.muted, P.bg, true);
  const char* diag = bootDiagText();
  if (diag && diag[0]) slotDraw(s_diag, diag, SCREEN_CX, 310, 16, P.amber, P.bg, true);

  // 状态图标(蓝牙/导航)已按用户要求移除
}

static void updateStandby(const NavData& nav, bool connected) {
  if (bootDiagText()[0]) slotDraw(s_diag, bootDiagText(), SCREEN_CX, 310, 16, P.amber, P.bg);
  char clock[8];
  if (nav.clock.length() >= 5) snprintf(clock, sizeof(clock), "%s", nav.clock.c_str());
  else snprintf(clock, sizeof(clock), "--:--");
  slotDraw(s_clock, clock, SCREEN_CX, 126 + s_stdDy, 56, P.text, P.bg);
  slotDraw(s_status, connected ? "已连接" : "未连接", SCREEN_CX, 196 + s_stdDy, 24,
           connected ? P.green : P.muted, P.bg);
  slotDraw(s_hint, connected ? "请开启高德导航" : "手机蓝牙", SCREEN_CX, 234 + s_stdDy, 20,
           P.muted, P.bg);
  standbyTitleAnchor();
  naviBitmapFlush(4, false);

  s_lastConnected = connected;
}

// ---------------------------------------------------------------------------
// 到达页
// ---------------------------------------------------------------------------
static bool s_endArrival = true;   // true=已到达, false=导航结束

void uiSetEndArrival(bool arrival) { s_endArrival = arrival; }

static void drawArrivedAll(const NavData& nav, bool connected) {
  fillCircleContent(P.bg);
  drawRing(P.line);
  slotReset(s_clock);
  slotReset(s_status);
  slotReset(s_hint);
  slotReset(s_bottom);

  naviDrawActionIcon(15, ICON_X, 70, ICON_SZ, P.green, P.bg);
  if (s_endArrival) {
    slotDraw(s_status, "已到达", SCREEN_CX, 160, 40, P.green, P.bg, true);
    slotDraw(s_hint, "目的地", SCREEN_CX, 212, 24, P.muted, P.bg, true);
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

void uiRender(const NavData& nav, bool connected, UiPage page) {
  if (page != s_page || s_force) {
    const bool changed = (page != s_page);
    s_page = page;
    s_force = false;
    if (changed) s_lastConnected = connected;
    if (page == UI_NAV) drawNavAll(nav, connected);
    else if (page == UI_ARRIVED) drawArrivedAll(nav, connected);
    else if (page == UI_SPEEDO) uiSpeedoEnter();
    else drawStandbyAll(nav, connected);
    return;
  }
  if (page == UI_NAV) updateNav(nav, connected);
  else if (page == UI_ARRIVED) { /* 静态页 */ }
  else if (page == UI_SPEEDO) uiSpeedoUpdate(nav.spd);
  else updateStandby(nav, connected);
}
