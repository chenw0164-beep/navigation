#include "touch.h"
#include "board_pins.h"

#include <Arduino.h>
#include <Wire.h>
#include <math.h>
#include <TouchDrvCSTXXX.hpp>

static TouchDrvCST92xx s_touch;
static bool s_touchOk = false;

static bool s_pressed = false;
static bool s_pinching = false;
static bool s_pinchUsed = false;
static bool s_pinchStarted = false;
static bool s_pinchEndSent = false;
static uint8_t s_pinchConfirm = 0;
static float s_pinchConfirmSum = 0.0f;
static float s_pinchStartDist = 0.0f;
static float s_pinchFiltDist = 0.0f;
static uint16_t s_pinchLastEmit = 100;
static uint16_t s_pinchHist[3] = {100, 100, 100};
static uint8_t s_pinchHistN = 0;
static uint8_t s_pinchSpikeCnt = 0;
static uint32_t s_lastTwoFingerMs = 0;
static int16_t s_x0 = 0, s_y0 = 0;
static int16_t s_x1 = 0, s_y1 = 0;
static uint32_t s_lastRead = 0;
static uint32_t s_pressMs = 0;
static uint32_t s_lastSeenMs = 0;
static uint32_t s_lastTapMs = 0;
static int16_t s_lastTapX = 0, s_lastTapY = 0;

static constexpr uint32_t kLongPressMs      = 700;
static constexpr uint32_t kHoldOffMs        = 3000;  // 按住 3 秒
static constexpr uint32_t kReleaseGapMs     = 80;    // 防 CST9217 偶发单帧丢点误判松手
static constexpr uint32_t kPinchDropGraceMs = 110;   // 双指过程中允许单指短暂丢失 110ms 不重置锚点
static constexpr uint32_t kDoubleTapMs      = 340;   // 双击复位缩放窗口
static constexpr int16_t  kSwipeThresh      = 70;    // 466px 屏滑动阈值 (对应 360px 屏 55px)
static constexpr float    kPinchMinDist     = 44.0f; // 有效双指最小间距，防两指合并/误触跳点
static constexpr float    kPinchSpikeJump   = 85.0f; // 单帧 12ms 间距突变上限，滤除容性毛刺
static constexpr int      kPinchDeadband    = 3;     // 3% 累计比例死区，静止握持零抖动

void touchBegin() {
  Wire.begin(PIN_TP_SDA, PIN_TP_SCL);
  s_touch.setPins(PIN_TP_RST, PIN_TP_INT);
  s_touchOk = s_touch.begin(Wire, TP_I2C_ADDR, PIN_TP_SDA, PIN_TP_SCL);
  if (s_touchOk) {
    // ESP32 Core 3.3.10 不安装 GPIO ISR，改用主动轮询 + INT 低电平加速，避免 IPC 栈溢出
    pinMode(PIN_TP_INT, INPUT_PULLUP);
    Serial.printf("[TP] %s ready @0x%02X (polling)\n",
                  s_touch.getModelName(), TP_I2C_ADDR);
  } else {
    Serial.printf("[TP] CST92xx not found @0x%02X\n", TP_I2C_ADDR);
  }
}

bool touchPoll(TouchEvent& ev) {
  ev.tap = ev.doubleTap = ev.longPress = ev.hold3s = ev.swipeLeft = ev.swipeRight =
      ev.swipeUp = ev.swipeDown = ev.pinchStart = ev.pinchEnd = false;
  ev.pinchScaleX100 = 0;
  ev.x = ev.y = 0;

  if (!s_touchOk) return false;

  const uint32_t now = millis();
  const uint32_t interval =
      (s_pressed || s_pinching || digitalRead(PIN_TP_INT) == LOW) ? 12u : 40u;
  if ((uint32_t)(now - s_lastRead) < interval) return false;
  s_lastRead = now;

  int16_t tx[2] = {0, 0};
  int16_t ty[2] = {0, 0};
  const uint8_t points = s_touch.getPoint(tx, ty, 2);

  if (points >= 2) {
    const bool validPts = (tx[0] >= 0 && tx[0] < PANEL_W && ty[0] >= 0 && ty[0] < PANEL_H &&
                           tx[1] >= 0 && tx[1] < PANEL_W && ty[1] >= 0 && ty[1] < PANEL_H);
    const float dxp = (float)(tx[1] - tx[0]);
    const float dyp = (float)(ty[1] - ty[0]);
    const float dist = sqrtf(dxp * dxp + dyp * dyp);
    s_lastSeenMs = now;
    s_pressed = true;
    s_pinchUsed = true;
    if (!validPts || dist < kPinchMinDist) {
      return false;
    }
    s_lastTwoFingerMs = now;

    if (!s_pinching) {
      // 连续 3 帧稳定双指后再锁定锚点，彻底杜绝落指瞬间/鬼点跳变
      s_pinchConfirm++;
      s_pinchConfirmSum += dist;
      if (s_pinchConfirm >= 3u) {
        s_pinching = true;
        s_pinchStarted = true;
        s_pinchEndSent = false;
        s_pinchStartDist = s_pinchConfirmSum / (float)s_pinchConfirm;
        s_pinchFiltDist = s_pinchStartDist;
        s_pinchLastEmit = 100u;
        s_pinchHist[0] = s_pinchHist[1] = s_pinchHist[2] = 100u;
        s_pinchHistN = 1u;
        s_pinchSpikeCnt = 0u;
        ev.pinchStart = true;
        ev.x = (int16_t)((tx[0] + tx[1]) / 2);
        ev.y = (int16_t)((ty[0] + ty[1]) / 2);
        return true;
      }
      return false;
    }

    // 滤除 CST9217 单帧容性毛刺跳点
    if (fabsf(dist - s_pinchFiltDist) > kPinchSpikeJump) {
      s_pinchSpikeCnt++;
      if (s_pinchSpikeCnt < 3u) return false;
      s_pinchSpikeCnt = 0u;
    } else {
      s_pinchSpikeCnt = 0u;
    }

    s_pinchFiltDist = s_pinchFiltDist * 0.68f + dist * 0.32f;
    float ratio = s_pinchFiltDist / s_pinchStartDist;
    if (ratio < 0.25f) ratio = 0.25f;
    if (ratio > 4.00f) ratio = 4.00f;
    const uint16_t ratioX100 = (uint16_t)(ratio * 100.0f + 0.5f);

    // 记录最近 3 帧稳定比例，松手瞬间若出现单指先抬导致的骤跳自动回退到 2 帧前稳定值
    s_pinchHist[0] = s_pinchHist[1];
    s_pinchHist[1] = s_pinchHist[2];
    s_pinchHist[2] = ratioX100;
    if (s_pinchHistN < 3u) s_pinchHistN++;

    if (abs((int)ratioX100 - (int)s_pinchLastEmit) >= kPinchDeadband) {
      s_pinchLastEmit = ratioX100;
      ev.pinchScaleX100 = ratioX100;
      ev.x = (int16_t)((tx[0] + tx[1]) / 2);
      ev.y = (int16_t)((ty[0] + ty[1]) / 2);
      return true;
    }
    return false;
  }

  if (points == 1) {
    s_pinchConfirm = 0u;
    s_pinchConfirmSum = 0.0f;
    s_lastSeenMs = now;
    if (s_pinching) {
      // 容忍 110ms 内单帧丢点，不重置双指锚点
      if ((uint32_t)(now - s_lastTwoFingerMs) <= kPinchDropGraceMs) {
        return false;
      }
      // 确认为一指抬起，平滑收尾并回退抬手毛刺
      s_pinching = false;
      s_pinchEndSent = true;
      ev.pinchEnd = true;
      const uint16_t safeRatio = (s_pinchHistN >= 3u && abs((int)s_pinchHist[2] - (int)s_pinchHist[0]) > 8)
          ? s_pinchHist[0] : s_pinchLastEmit;
      ev.pinchScaleX100 = safeRatio;
      return true;
    }
    if (!s_pressed) {
      s_pressed = true;
      s_pinchUsed = false;
      s_pinchStarted = false;
      s_pinchEndSent = false;
      s_x0 = s_x1 = tx[0];
      s_y0 = s_y1 = ty[0];
      s_pressMs = now;
    } else if (!s_pinchUsed) {
      s_x1 = tx[0];
      s_y1 = ty[0];
    }
    return false;
  }

  if (s_pressed && (uint32_t)(now - s_lastSeenMs) > kReleaseGapMs) {
    const bool wasPinch = s_pinchUsed;
    const bool needPinchEnd = s_pinchStarted && !s_pinchEndSent;
    const uint16_t safeRatio = (s_pinchHistN >= 3u && abs((int)s_pinchHist[2] - (int)s_pinchHist[0]) > 8)
        ? s_pinchHist[0] : s_pinchLastEmit;
    s_pressed = false;
    s_pinching = false;
    s_pinchUsed = false;
    s_pinchStarted = false;
    s_pinchEndSent = false;
    s_pinchConfirm = 0u;
    s_pinchConfirmSum = 0.0f;
    if (wasPinch) {
      if (needPinchEnd) {
        ev.pinchEnd = true;
        ev.pinchScaleX100 = safeRatio;
        return true;
      }
      return false;
    }

    const int16_t dx = (int16_t)(s_x1 - s_x0);
    const int16_t dy = (int16_t)(s_y1 - s_y0);
    const uint32_t held = (uint32_t)(s_lastSeenMs - s_pressMs);
    ev.x = s_x0;
    ev.y = s_y0;

    if (abs(dx) > kSwipeThresh && abs(dx) > abs(dy)) {
      if (dx < 0) ev.swipeLeft = true;
      else ev.swipeRight = true;
    } else if (abs(dy) > kSwipeThresh && abs(dy) >= abs(dx)) {
      if (dy < 0) ev.swipeUp = true;
      else ev.swipeDown = true;
    } else if (held >= kHoldOffMs) {
      ev.hold3s = true;
    } else if (held >= kLongPressMs) {
      ev.longPress = true;
    } else {
      const int16_t dtDx = (int16_t)(ev.x - s_lastTapX);
      const int16_t dtDy = (int16_t)(ev.y - s_lastTapY);
      if (s_lastTapMs > 0 && (uint32_t)(now - s_lastTapMs) <= kDoubleTapMs &&
          (dtDx * dtDx + dtDy * dtDy) <= 55 * 55) {
        ev.doubleTap = true;
        s_lastTapMs = 0;
      } else {
        ev.tap = true;
        s_lastTapMs = now;
        s_lastTapX = ev.x;
        s_lastTapY = ev.y;
      }
    }
    return true;
  }

  return false;
}
