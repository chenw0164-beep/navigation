#pragma once
#include <stdint.h>
// ---------------------------------------------------------------------------
// 硬件: Waveshare ESP32-S3-Touch-LCD-1.85B  (ESP32-S3R8 / 16MB Flash / 8MB PSRAM)
//   LCD : ST77916  360x360  QSPI
//   触摸: CST816S  0x15      I2C
//   IMU : QMI8658  0x6B      (本固件未使用)
//   RTC : PCF85063 0x51      (本固件未使用)
//   电量: BQ27220  0x55      (预留)
//   PWR 按键为硬件电源开关（长按 2s 开/关机），不接 GPIO。
//   TF 卡: SDMMC 4-bit (CLK15/CMD14/D0 16/D1 17/D2 12/D3 13) 地图从卡里读
//   唯一可用按键: BOOT  GPIO0（低电平按下）
// ---------------------------------------------------------------------------

// ---- LCD (QSPI) ----
#define PIN_LCD_CS    21
#define PIN_LCD_SCK   40
#define PIN_LCD_D0    46
#define PIN_LCD_D1    45
#define PIN_LCD_D2    42
#define PIN_LCD_D3    41
#define PIN_LCD_RST    3
#define PIN_LCD_BL     5

// ---- I2C 触摸 ----
#define PIN_TP_SDA    11
#define PIN_TP_SCL    10
#define PIN_TP_RST     1
#define PIN_TP_INT     4
#define TP_I2C_ADDR 0x15

// ---- Micro SD (SDMMC 4-bit, 官方引脚表) ----
#define PIN_SD_CLK   15
#define PIN_SD_CMD   14
#define PIN_SD_D0    16
#define PIN_SD_D1    17
#define PIN_SD_D2    12
#define PIN_SD_D3    13

// ---- 按键 ----
#define PIN_BTN_BOOT   0

static constexpr int SCREEN_W = 360;
static constexpr int SCREEN_H = 360;
static constexpr int SCREEN_CX = SCREEN_W / 2;

// 圆屏安全半径: 所有内容都必须落在该圆内
static constexpr int SAFE_R = 170;

// ---------------------------------------------------------------------------
// RGB565
// ---------------------------------------------------------------------------
static constexpr uint16_t rgb565(uint8_t r, uint8_t g, uint8_t b) {
  return (uint16_t)(((r & 0xF8) << 8) | ((g & 0xFC) << 3) | (b >> 3));
}

// ---------------------------------------------------------------------------
// 主题
// ---------------------------------------------------------------------------
struct Palette {
  uint16_t bg;      // 页面底色
  uint16_t card;    // 卡片/条底
  uint16_t line;    // 分隔线/圆环
  uint16_t text;    // 主文字
  uint16_t muted;   // 次文字
  uint16_t amber;   // 转向图标 / 距离
  uint16_t green;   // 速度 / 已连接
  uint16_t red;     // 未连接 / 红灯
  uint16_t white;
};

extern Palette P;
void paletteSetDark(bool dark);
