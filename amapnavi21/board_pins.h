#pragma once
#include <stdint.h>
// ---------------------------------------------------------------------------
// 硬件: ESP32-S3-N16R8 + ESP32-底板 V1.2 + 2.1" 圆屏 TK021F2699
//   LCD : ST7701S 480x480 RGB565 16bit 并行
//   触摸: 本板为 SPI 触摸(TCS12/SCK13/MOSI20/MISO14)，本固件暂未接
//   TF 卡: SPI (CS16/SCK6/MISO7/MOSI15)，本固件暂未接
//   背光: GPIO19 (高电平点亮)
//   注意: GPIO0 在此板上是 RGB 的 R4，**不能**再做 BOOT 按键
// ---------------------------------------------------------------------------

// ---- LCD RGB 并行 (来自厂商 demo rgb_lcd_example_main.c) ----
#define PIN_RGB_HSYNC   41
#define PIN_RGB_VSYNC   46
#define PIN_RGB_DE      42
#define PIN_RGB_PCLK     2
#define PIN_RGB_B0       4
#define PIN_RGB_B1       5
#define PIN_RGB_B2       6
#define PIN_RGB_B3       7
#define PIN_RGB_B4      15
#define PIN_RGB_G0      16
#define PIN_RGB_G1      17
#define PIN_RGB_G2      18
#define PIN_RGB_G3       9
#define PIN_RGB_G4      10
#define PIN_RGB_G5      11
#define PIN_RGB_R0       0
#define PIN_RGB_R1      45
#define PIN_RGB_R2      48
#define PIN_RGB_R3      47
#define PIN_RGB_R4      21

// ---- 3 线 SPI (ST7701S 初始化) ----
#define PIN_LCD_CS       1
#define PIN_LCD_SCLK    13
#define PIN_LCD_SDA     20
#define PIN_LCD_BL      19

// ---- 面板/UI 尺寸 ----
#define PANEL_W        480
#define PANEL_H        480
// UI 逻辑坐标仍按 360x360 排, 绘图时按 4/3 放大到 480x480, 铺满 2.1 寸圆屏
static constexpr int SCREEN_W = 360;
static constexpr int SCREEN_H = 360;
static constexpr int UI_SCALE_N = 4;
static constexpr int UI_SCALE_D = 3;

// RGB 面板帧缓冲是原生 RGB565(小端)，不需要字节交换
#define PANEL_RGB_BIG_ENDIAN 0

// ---- 功能开关 ----
// 本板 SD 为 SPI(CS16/SCK6/MISO7/MOSI15)，暂不启用；给个 -1 让 SD 代码能编译
#define PIN_SD_CLK (-1)
#define PIN_SD_CMD (-1)
#define PIN_SD_D0  (-1)
#define PIN_SD_D1  (-1)
#define PIN_SD_D2  (-1)
#define PIN_SD_D3  (-1)

#define HAS_TOUCH 0
#define PIN_BTN_BOOT (-1)   // 本板 GPIO0 是 R4，没有独立 BOOT 键
#define HAS_SD    0

static constexpr int SCREEN_CX = SCREEN_W / 2;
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
  uint16_t bg;
  uint16_t card;
  uint16_t line;
  uint16_t text;
  uint16_t muted;
  uint16_t amber;
  uint16_t green;
  uint16_t red;
  uint16_t white;
};

extern Palette P;
void paletteSetDark(bool dark);
