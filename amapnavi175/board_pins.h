#pragma once
#include <stdint.h>
// ---------------------------------------------------------------------------
// 硬件: Waveshare ESP32-S3-Touch-AMOLED-1.75 (ESP32-S3 / 16MB+ Flash / OPI PSRAM)
//   LCD : CO5300   466x466  QSPI AMOLED (列偏移 col_offset=6, 命令 0x51 调亮度)
//   触摸: CST9217/CST92xx  0x5A  I2C (SDA=15, SCL=14, INT=11, RST=40)
//   电源: AXP2101  0x34  I2C (与触摸共用 I2C，仅配置 PWR 键 IRQ/关机位，绝不修改任何电压/充电轨)
//   TF卡: SDMMC 1-bit (CLK=2, CMD=1, DATA=3, CS=41；kRoadmap=false 时不挂载)
//   按键: BOOT  GPIO0 (低电平按下，外部上拉)；PWR  AXP2101 PWRON (长按 3 秒满弧断电)
// ---------------------------------------------------------------------------

// ---- AMOLED (CO5300 QSPI) ----
#define PIN_LCD_CS    12
#define PIN_LCD_SCK   38
#define PIN_LCD_D0     4
#define PIN_LCD_D1     5
#define PIN_LCD_D2     6
#define PIN_LCD_D3     7
#define PIN_LCD_RST   39
#define PANEL_COL_OFFSET 6

// ---- I2C 触摸 (CST92xx) ----
#define PIN_TP_SDA    15
#define PIN_TP_SCL    14
#define PIN_TP_INT    11
#define PIN_TP_RST    40
#define TP_I2C_ADDR 0x5A

// ---- Micro SD (Waveshare 1.75 1-bit SDMMC) ----
#define PIN_SD_CLK     2
#define PIN_SD_CMD     1
#define PIN_SD_D0      3
#define PIN_SD_D1   (-1)
#define PIN_SD_D2   (-1)
#define PIN_SD_D3   (-1)
#define PIN_SD_CS     41

// ---- 按键 ----
#define PIN_BTN_BOOT   0

// ---- 物理面板 / 逻辑 UI 尺寸 ----
// 物理屏幕 466x466，UI 逻辑布局沿用 360x360 并按 233/180 (=466/360) 精确映射到 466x466，
// 字体、图标、进度弧、位图与边缘红光均在 466x466 物理分辨率下原生抗锯齿渲染。
static constexpr int PANEL_W    = 466;
static constexpr int PANEL_H    = 466;
static constexpr int PANEL_CX   = PANEL_W / 2;   // 233
static constexpr int PANEL_CY   = PANEL_H / 2;   // 233

static constexpr int SCREEN_W   = 360;
static constexpr int SCREEN_H   = 360;
static constexpr int SCREEN_CX  = SCREEN_W / 2;  // 180
static constexpr int UI_SCALE_N = 233;
static constexpr int UI_SCALE_D = 180;

// 圆屏逻辑安全半径: 所有内容都必须落在该圆内 (对应物理半径 ~220px)
static constexpr int SAFE_R = 170;

static constexpr inline int uiToPhys(int v) {
  return (v >= 0) ? ((v * UI_SCALE_N + UI_SCALE_D / 2) / UI_SCALE_D)
                  : ((v * UI_SCALE_N - UI_SCALE_D / 2) / UI_SCALE_D);
}

static constexpr inline int physToUi(int v) {
  return (v >= 0) ? ((v * UI_SCALE_D + UI_SCALE_N / 2) / UI_SCALE_N)
                  : ((v * UI_SCALE_D - UI_SCALE_N / 2) / UI_SCALE_N);
}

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
