#pragma once
#include <stdint.h>
// ---------------------------------------------------------------------------
// 硬件: 京彩 JC3636W518 (ESP32-S3R8 / 16MB Flash / 8MB PSRAM)
//   1.8" 圆屏 360x360  ST77916  QSPI (BOE 屏, 初始化表 = 1.85 的 version_1)
//   触摸: CST816S  0x15      I2C
//   音频: PCM5100A DAC (I2S BCK18/WS16/DO17/MUTE48) —— 本固件不使用
//   麦克: I2S WS45/SD46/SCK42                        —— 本固件不使用
//   TF 卡: SDMMC 4-bit (CLK3/CMD4/D0 2/D1 1/D2 6/D3 5)
//   唯一按键: BOOT  GPIO0（低电平按下）
//
//   引脚来源: 厂商 2-样例/Demo_Arduino/ST77916_LVGL_DEMO/pincfg.h
//   注意: GPIO18 在本板是音频 BCK, 不能像 1.85B 那样当 TE 用
// ---------------------------------------------------------------------------

// ---- LCD (QSPI) ----
#define PIN_LCD_CS    10
#define PIN_LCD_SCK    9
#define PIN_LCD_D0    11
#define PIN_LCD_D1    12
#define PIN_LCD_D2    13
#define PIN_LCD_D3    14
#define PIN_LCD_RST   47
#define PIN_LCD_BL    15

// ---- I2C 触摸 ----
#define PIN_TP_SDA     7
#define PIN_TP_SCL     8
#define PIN_TP_RST    40
#define PIN_TP_INT    41
#define TP_I2C_ADDR 0x15

// ---- Micro SD (SDMMC 4-bit) ----
#define PIN_SD_CLK     3
#define PIN_SD_CMD     4
#define PIN_SD_D0      2
#define PIN_SD_D1      1
#define PIN_SD_D2      6
#define PIN_SD_D3      5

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
