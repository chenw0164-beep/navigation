// ---------------------------------------------------------------------------
// ST7701S 480x480 RGB565 面板驱动 (ESP32-S3)
//   1) 3 线 9bit SPI 写 ST7701S 初始化表 (CS=1 SCK=13 SDA=20)
//   2) esp_lcd RGB 外设 + PSRAM 单帧缓冲 (480*480*2 = 460KB)
//   3) 硬件持续扫描输出, 所以 panelDrawBand 只是把 UI 条带拷进帧缓冲
//   参数全部来自厂商 demo: TK021F2699_ESP32_LVGL_GIF_LED
// ---------------------------------------------------------------------------
#include "panel_rgb.h"

#include <Arduino.h>
#include <esp_heap_caps.h>
#include <esp_lcd_panel_ops.h>
#include <esp_lcd_panel_rgb.h>
#include <string.h>

#include "board_pins.h"

static esp_lcd_panel_handle_t s_panel = nullptr;
static uint16_t* s_fb = nullptr;
static uint16_t* s_fb2 = nullptr;
static bool s_ready = false;
static uint32_t s_bands = 0;
static uint32_t s_timeouts = 0;
static uint8_t s_blPercent = 100;

// ---------------------------------------------------------------- 3 线 SPI
static inline void spiBit(uint8_t v) {
  digitalWrite(PIN_LCD_SDA, v ? HIGH : LOW);
  delayMicroseconds(1);
  digitalWrite(PIN_LCD_SCLK, HIGH);
  delayMicroseconds(1);
  digitalWrite(PIN_LCD_SCLK, LOW);
  delayMicroseconds(1);
}

// 9bit: 第 1 位是 D/C (0=命令 1=数据), 后 8 位是内容
static void spi9(uint8_t dc, uint8_t value) {
  digitalWrite(PIN_LCD_CS, LOW);
  spiBit(dc);
  for (int i = 7; i >= 0; --i) {
    spiBit((value >> i) & 1);
  }
  digitalWrite(PIN_LCD_CS, HIGH);
}

static void wrCmd(uint8_t cmd) { spi9(0, cmd); }
static void wrData(uint8_t d) { spi9(1, d); }

struct St7701Entry {
  uint8_t cmd;
  uint8_t count;
  uint16_t delayMs;      // 非 0 = 纯延时
  const uint8_t* data;
};

static const uint8_t d_3A[]  = {0x70};
static const uint8_t d_ff10[] = {0x77, 0x01, 0x00, 0x00, 0x10};
static const uint8_t d_c0[]  = {0x3B, 0x00};
static const uint8_t d_c1[]  = {0x06, 0x05};
static const uint8_t d_c2[]  = {0x37, 0x02};
static const uint8_t d_c6[]  = {0x21};
static const uint8_t d_cc[]  = {0x30};
static const uint8_t d_b0a[] = {0xC0, 0x54, 0x5C, 0x0D, 0x51, 0x06, 0x09, 0x08,
                                0x07, 0x24, 0x03, 0x11, 0x0F, 0xAC, 0xB5, 0x7F};
static const uint8_t d_b1a[] = {0xC0, 0x54, 0x5C, 0x0E, 0x11, 0x07, 0x0A, 0x09,
                                0x08, 0x24, 0x04, 0x51, 0x10, 0xAD, 0x75, 0x7F};
static const uint8_t d_ff11[] = {0x77, 0x01, 0x00, 0x00, 0x11};
static const uint8_t d_b0b[] = {0x7D};
static const uint8_t d_b1b[] = {0x3B};
static const uint8_t d_b2[]  = {0x07};
static const uint8_t d_b3[]  = {0x80};
static const uint8_t d_b5[]  = {0x45};
static const uint8_t d_b7[]  = {0x87};
static const uint8_t d_b8[]  = {0x33};
static const uint8_t d_b9[]  = {0x10};
static const uint8_t d_bb[]  = {0x03};
static const uint8_t d_c0b[] = {0x03};
static const uint8_t d_c1b[] = {0x70};
static const uint8_t d_c2b[] = {0x70};
static const uint8_t d_d0[]  = {0x88};
static const uint8_t d_e0[]  = {0x00, 0x18, 0x00, 0x00, 0x00, 0x20};
static const uint8_t d_e1[]  = {0x02, 0x00, 0x04, 0x00, 0x01, 0x00,
                                0x03, 0x00, 0x00, 0x22, 0x22};
static const uint8_t d_e2[]  = {0x10, 0x10, 0x20, 0x20, 0xE7, 0x00, 0x00,
                                0x00, 0xE6, 0x00, 0x00, 0x00, 0x00};
static const uint8_t d_e3[]  = {0x00, 0x00, 0x11, 0x11};
static const uint8_t d_e4[]  = {0x44, 0x44};
static const uint8_t d_e5[]  = {0x03, 0xE0, 0x00, 0xF5, 0x05, 0xE2, 0x00, 0xF5,
                                0x07, 0xE4, 0x00, 0xF5, 0x09, 0xE6, 0x00, 0xF5};
static const uint8_t d_e6[]  = {0x00, 0x00, 0x11, 0x11};
static const uint8_t d_e7[]  = {0x44, 0x44};
static const uint8_t d_e8a[] = {0x02, 0xDF, 0x00, 0xF5, 0x04, 0xE1, 0x00, 0xF5,
                                0x06, 0xE3, 0x00, 0xF5, 0x08, 0xE5, 0x00, 0xF5};
static const uint8_t d_eb[]  = {0x00, 0x02, 0xE4, 0xE4, 0x88, 0x00, 0x10};
static const uint8_t d_ec[]  = {0x3D, 0x02, 0x02};
static const uint8_t d_ed[]  = {0x20, 0x76, 0x54, 0x98, 0xBA, 0xFF, 0xFF, 0xFF,
                                0xFF, 0xFF, 0xFF, 0xAB, 0x89, 0x45, 0x67, 0x02};
static const uint8_t d_ef[]  = {0x00, 0x00, 0x04, 0x00, 0x3F, 0x1F};
static const uint8_t d_ff13[] = {0x77, 0x01, 0x00, 0x00, 0x13};
static const uint8_t d_e8b[] = {0x00, 0x0E};
static const uint8_t d_e8c[] = {0x00, 0x0C};
static const uint8_t d_e8d[] = {0x00, 0x00};
static const uint8_t d_ff00[] = {0x77, 0x01, 0x00, 0x00, 0x00};
static const uint8_t d_36[]  = {0x00};

static const St7701Entry kInit[] = {
  {0x3A, 1, 0, d_3A},
  {0xFF, 5, 0, d_ff10},
  {0xC0, 2, 0, d_c0},
  {0xC1, 2, 0, d_c1},
  {0xC2, 2, 0, d_c2},
  {0xC6, 1, 0, d_c6},
  {0xCC, 1, 0, d_cc},
  {0xB0, 16, 0, d_b0a},
  {0xB1, 16, 0, d_b1a},
  {0xFF, 5, 0, d_ff11},
  {0xB0, 1, 0, d_b0b},
  {0xB1, 1, 0, d_b1b},
  {0xB2, 1, 0, d_b2},
  {0xB3, 1, 0, d_b3},
  {0xB5, 1, 0, d_b5},
  {0xB7, 1, 0, d_b7},
  {0xB8, 1, 0, d_b8},
  {0xB9, 1, 0, d_b9},
  {0xBB, 1, 0, d_bb},
  {0xC0, 1, 0, d_c0b},
  {0xC1, 1, 0, d_c1b},
  {0xC2, 1, 0, d_c2b},
  {0xD0, 1, 0, d_d0},
  {0x00, 0, 50, nullptr},
  {0xE0, 5, 0, d_e0},
  {0xE1, 11, 0, d_e1},
  {0xE2, 13, 0, d_e2},
  {0xE3, 4, 0, d_e3},
  {0xE4, 2, 0, d_e4},
  {0xE5, 16, 0, d_e5},
  {0xE6, 4, 0, d_e6},
  {0xE7, 2, 0, d_e7},
  {0xE8, 16, 0, d_e8a},
  {0xEB, 7, 0, d_eb},
  {0xEC, 3, 0, d_ec},
  {0xED, 16, 0, d_ed},
  {0xEF, 6, 0, d_ef},
  {0xFF, 5, 0, d_ff13},
  {0xE8, 2, 0, d_e8b},
  {0xE8, 2, 0, d_e8c},
  {0xE8, 2, 0, d_e8d},
  {0xFF, 5, 0, d_ff00},
  {0x11, 0, 0, nullptr},
  {0x00, 0, 50, nullptr},
  {0x20, 0, 0, nullptr},
  {0x36, 1, 0, d_36},
  {0x29, 0, 0, nullptr},
};

static void st7701Init() {
  for (size_t i = 0; i < sizeof(kInit) / sizeof(kInit[0]); ++i) {
    const St7701Entry& e = kInit[i];
    if (e.delayMs > 0) {
      delay(e.delayMs);
      continue;
    }
    wrCmd(e.cmd);
    for (uint8_t k = 0; k < e.count; ++k) {
      wrData(e.data[k]);
    }
  }
}

// ---------------------------------------------------------------- 面板
void panelBegin() {
  // 3 线 SPI 引脚
  pinMode(PIN_LCD_CS, OUTPUT);
  pinMode(PIN_LCD_SCLK, OUTPUT);
  pinMode(PIN_LCD_SDA, OUTPUT);
  digitalWrite(PIN_LCD_CS, HIGH);
  digitalWrite(PIN_LCD_SCLK, LOW);
  digitalWrite(PIN_LCD_SDA, HIGH);

  // 背光先关
  pinMode(PIN_LCD_BL, OUTPUT);
  digitalWrite(PIN_LCD_BL, LOW);

  Serial.println("[LCD] ST7701S init ...");
  st7701Init();

  esp_lcd_rgb_panel_config_t cfg = {};
  cfg.data_width = 16;
  cfg.psram_trans_align = 64;
  cfg.num_fbs = 2;   // 双帧缓冲: 绘制写后台, 画完切换前台, 扫描期间不改正在显示的内存
  // bounce buffer 会在每帧重启 DMA, 重启偏差会让画面整体漂移(慢慢滚动)。
  // 实测用户能看到"屏幕又动了", 先关掉; 欠载问题改用别的方式压。
  cfg.bounce_buffer_size_px = 0;
  cfg.clk_src = LCD_CLK_SRC_PLL240M;
  cfg.disp_gpio_num = -1;
  cfg.pclk_gpio_num = PIN_RGB_PCLK;
  cfg.vsync_gpio_num = PIN_RGB_VSYNC;
  cfg.hsync_gpio_num = PIN_RGB_HSYNC;
  cfg.de_gpio_num = PIN_RGB_DE;
  cfg.data_gpio_nums[0] = PIN_RGB_B0;
  cfg.data_gpio_nums[1] = PIN_RGB_B1;
  cfg.data_gpio_nums[2] = PIN_RGB_B2;
  cfg.data_gpio_nums[3] = PIN_RGB_B3;
  cfg.data_gpio_nums[4] = PIN_RGB_B4;
  cfg.data_gpio_nums[5] = PIN_RGB_G0;
  cfg.data_gpio_nums[6] = PIN_RGB_G1;
  cfg.data_gpio_nums[7] = PIN_RGB_G2;
  cfg.data_gpio_nums[8] = PIN_RGB_G3;
  cfg.data_gpio_nums[9] = PIN_RGB_G4;
  cfg.data_gpio_nums[10] = PIN_RGB_G5;
  cfg.data_gpio_nums[11] = PIN_RGB_R0;
  cfg.data_gpio_nums[12] = PIN_RGB_R1;
  cfg.data_gpio_nums[13] = PIN_RGB_R2;
  cfg.data_gpio_nums[14] = PIN_RGB_R3;
  cfg.data_gpio_nums[15] = PIN_RGB_R4;
  // 16MHz 时 CPU 写 PSRAM 会和 RGB DMA 抢带宽 -> 大字号数字横向撕裂。
  // 降到 12MHz 给 DMA 留余量 (帧率约 44Hz)。
  cfg.timings.pclk_hz = 12 * 1000 * 1000;
  cfg.timings.h_res = PANEL_W;
  cfg.timings.v_res = PANEL_H;
  cfg.timings.hsync_back_porch = 9;
  cfg.timings.hsync_front_porch = 4;
  cfg.timings.hsync_pulse_width = 2;
  // 实测: 厂商值 vbp=9 时画面整体上移 8 行(第 0 行从底部绕回, 顶部红条消失);
  // 实机仍偏上: vbp 24 -> 44 -> 64, 每 +20 行画面整体下移 20px。
  cfg.timings.vsync_back_porch = 64;
  cfg.timings.vsync_front_porch = 4;
  cfg.timings.vsync_pulse_width = 2;
  cfg.timings.flags.pclk_active_neg = true;
  cfg.flags.fb_in_psram = 1;

  esp_err_t err = esp_lcd_new_rgb_panel(&cfg, &s_panel);
  if (err != ESP_OK) {
    Serial.printf("[LCD] new_rgb_panel failed: %d\n", (int)err);
    return;
  }
  ESP_ERROR_CHECK(esp_lcd_panel_reset(s_panel));
  ESP_ERROR_CHECK(esp_lcd_panel_init(s_panel));

  void* fb = nullptr;
  void* fb2 = nullptr;
  err = esp_lcd_rgb_panel_get_frame_buffer(s_panel, 2, &fb, &fb2);
  if (err != ESP_OK || fb == nullptr) {
    Serial.printf("[LCD] get_frame_buffer failed: %d\n", (int)err);
    return;
  }
  s_fb = (uint16_t*)fb;
  s_fb2 = (uint16_t*)fb2;
  memset(s_fb, 0, (size_t)PANEL_W * PANEL_H * 2);
  if (s_fb2) memset(s_fb2, 0, (size_t)PANEL_W * PANEL_H * 2);
  s_ready = true;
  Serial.printf("[LCD] RGB ready %dx%d fb=%p psram=%d\n", PANEL_W, PANEL_H, s_fb,
                (int)esp_ptr_external_ram(s_fb));

  digitalWrite(PIN_LCD_BL, HIGH);
}

bool panelReady() { return s_ready; }

// 面板帧缓冲指针: FbGfx 直接画进去, 省掉一次整帧拷贝
uint16_t* panelFramebuffer() { return s_fb; }

bool panelFramebuffers(uint16_t** fb0, uint16_t** fb1) {
  if (s_fb == nullptr || s_fb2 == nullptr) return false;
  if (fb0) *fb0 = s_fb;
  if (fb1) *fb1 = s_fb2;
  return true;
}

void panelShowBuffer(uint16_t* fb) {
  if (s_panel == nullptr || fb == nullptr) return;
  // 传入驱动自己分配的帧缓冲 -> 驱动只切换扫描地址, 不做整帧拷贝
  esp_lcd_panel_draw_bitmap(s_panel, 0, 0, PANEL_W, PANEL_H, fb);
}

// 保留接口: 本板不用条带推送 (硬件持续扫描)
void panelDrawBand(int y0, int y1, const uint16_t* data) {
  (void)y0;
  (void)y1;
  (void)data;
}

void panelSetBacklight(uint8_t percent) {
  if (percent > 100) percent = 100;
  s_blPercent = percent;
  digitalWrite(PIN_LCD_BL, percent > 0 ? HIGH : LOW);
}

void panelDisplayOff() {
  digitalWrite(PIN_LCD_BL, LOW);
}

void panelStats(uint32_t* bands, uint32_t* timeouts) {
  if (bands) *bands = s_bands;
  if (timeouts) *timeouts = s_timeouts;
}
