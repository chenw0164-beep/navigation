#include "touch.h"
#include "board_pins.h"
#include <Arduino.h>
#include <Wire.h>

#if !HAS_TOUCH
void touchBegin() {}
bool touchPoll(TouchEvent& ev) { (void)ev; return false; }
#else

static bool s_pressed = false;
static int16_t s_x0 = 0, s_y0 = 0;
static uint32_t s_lastRead = 0;
static uint32_t s_pressMs  = 0;
static constexpr uint32_t kLongPressMs = 700;
static constexpr uint32_t kHoldOffMs   = 3000;   // 按住 3 秒 -> 关机

void touchBegin() {
  pinMode(PIN_TP_RST, OUTPUT);
  digitalWrite(PIN_TP_RST, LOW);
  delay(10);
  digitalWrite(PIN_TP_RST, HIGH);
  delay(80);
  pinMode(PIN_TP_INT, INPUT_PULLUP);
  Wire.begin(PIN_TP_SDA, PIN_TP_SCL, 400000);

  // 探测一下, 失败不影响 BLE/显示
  Wire.beginTransmission(TP_I2C_ADDR);
  Wire.write(0xA7);
  if (Wire.endTransmission(false) == 0) {
    if (Wire.requestFrom((uint8_t)TP_I2C_ADDR, (uint8_t)1) == 1) {
      uint8_t id = Wire.read();
      Serial.printf("[TP] CST816S id=0x%02X\n", id);
    }
  } else {
    Serial.println("[TP] CST816S not found");
  }
}

bool touchPoll(TouchEvent& ev) {
  ev.tap = ev.longPress = ev.hold3s = ev.swipeLeft = ev.swipeRight = ev.swipeUp = ev.swipeDown = false;
  ev.x = ev.y = 0;

  const uint32_t now = millis();
  if (now - s_lastRead < 12) return false;
  s_lastRead = now;

  Wire.beginTransmission(TP_I2C_ADDR);
  Wire.write(0x01);
  if (Wire.endTransmission(false) != 0) return false;
  if (Wire.requestFrom((uint8_t)TP_I2C_ADDR, (uint8_t)6) != 6) return false;

  const uint8_t gesture = Wire.read();
  const uint8_t points = Wire.read();
  const uint8_t xh = Wire.read();
  const uint8_t xl = Wire.read();
  const uint8_t yh = Wire.read();
  const uint8_t yl = Wire.read();
  (void)gesture;

  const int16_t x = (int16_t)(((xh & 0x0F) << 8) | xl);
  const int16_t y = (int16_t)(((yh & 0x0F) << 8) | yl);

  if (points > 0 && !s_pressed) {
    s_pressed = true;
    s_x0 = x;
    s_y0 = y;
    s_pressMs = now;
    return false;
  }
  if (points == 0 && s_pressed) {
    s_pressed = false;
    const int16_t dx = x - s_x0;
    const int16_t dy = y - s_y0;
    ev.x = s_x0;
    ev.y = s_y0;
    if (abs(dx) > 55 && abs(dx) > abs(dy)) {
      if (dx < 0) ev.swipeLeft = true; else ev.swipeRight = true;
    } else if (abs(dy) > 55 && abs(dy) >= abs(dx)) {
      if (dy < 0) ev.swipeUp = true; else ev.swipeDown = true;
    } else if (now - s_pressMs >= kHoldOffMs) {
      ev.hold3s = true;             // 按住 3 秒: 关机(深度睡眠)
    } else if (now - s_pressMs >= kLongPressMs) {
      ev.longPress = true;          // 长按: 用来切主题, 避免衣服/雨点误触
    } else {
      ev.tap = true;                // 短按: 不再做任何事
    }
    return true;
  }
  return false;
}
#endif  // HAS_TOUCH
