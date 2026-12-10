#include "touch.h"
#include "board_pins.h"

#include <Arduino.h>
#include <Wire.h>
#include <TouchDrvCSTXXX.hpp>

static TouchDrvCST92xx s_touch;
static bool s_touchOk = false;

static bool s_pressed = false;
static int16_t s_x0 = 0, s_y0 = 0;
static int16_t s_x1 = 0, s_y1 = 0;
static uint32_t s_lastRead = 0;
static uint32_t s_pressMs = 0;
static uint32_t s_lastSeenMs = 0;

static constexpr uint32_t kLongPressMs  = 700;
static constexpr uint32_t kHoldOffMs    = 3000;  // 按住 3 秒
static constexpr uint32_t kReleaseGapMs = 80;    // 防 CST9217 偶发单帧丢点误判松手
static constexpr int16_t  kSwipeThresh  = 70;    // 466px 屏滑动阈值 (对应 360px 屏 55px)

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
  ev.tap = ev.longPress = ev.hold3s = ev.swipeLeft = ev.swipeRight =
      ev.swipeUp = ev.swipeDown = false;
  ev.x = ev.y = 0;

  if (!s_touchOk) return false;

  const uint32_t now = millis();
  const uint32_t interval =
      (s_pressed || digitalRead(PIN_TP_INT) == LOW) ? 12u : 40u;
  if ((uint32_t)(now - s_lastRead) < interval) return false;
  s_lastRead = now;

  int16_t tx[2] = {0, 0};
  int16_t ty[2] = {0, 0};
  const uint8_t points = s_touch.getPoint(tx, ty, 1);

  if (points > 0) {
    if (!s_pressed) {
      s_pressed = true;
      s_x0 = s_x1 = tx[0];
      s_y0 = s_y1 = ty[0];
      s_pressMs = now;
    } else {
      s_x1 = tx[0];
      s_y1 = ty[0];
    }
    s_lastSeenMs = now;
    return false;
  }

  if (s_pressed && (uint32_t)(now - s_lastSeenMs) > kReleaseGapMs) {
    s_pressed = false;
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
      ev.tap = true;
    }
    return true;
  }

  return false;
}
