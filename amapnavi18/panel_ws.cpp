#include "panel_ws.h"

#include <Arduino.h>
#include <freertos/FreeRTOS.h>
#include <freertos/semphr.h>
#include <driver/spi_master.h>
#include <esp_lcd_panel_io.h>
#include <esp_lcd_panel_vendor.h>
#include <esp_lcd_panel_ops.h>

#include "board_pins.h"
#include "esp_lcd_panel_st77916.h"
#include "panel_inits.h"


// 面板批次初始化表: 0 = 自动(读 reg 0x04), 1 = 强制 version_1, 2 = 强制 version_2
// 1.8" JC3636W518 的 BOE 屏初始化表 == version_1, 但用自动探测更保险
#ifndef PANEL_FORCE_INIT
#define PANEL_FORCE_INIT 1
#endif

// QSPI 像素传输时钟 —— 厂商 1.8" demo 用 50MHz; 80MHz 在这块板上信号完整性不够, 会花屏
#ifndef PANEL_SPI_HZ
#define PANEL_SPI_HZ (80 * 1000 * 1000)
#endif

static esp_lcd_panel_io_handle_t s_io = nullptr;
static esp_lcd_panel_handle_t s_panel = nullptr;
static SemaphoreHandle_t s_flushDone = nullptr;
static bool s_ready = false;
static uint32_t s_bands = 0;        // 已发起条带数
static uint32_t s_bandTimeouts = 0; // 传输完成超时次数

static bool IRAM_ATTR onColorDone(esp_lcd_panel_io_handle_t io,
                                  esp_lcd_panel_io_event_data_t* edata, void* ctx) {
  (void)io; (void)edata; (void)ctx;
  BaseType_t hp = pdFALSE;
  if (s_flushDone) xSemaphoreGiveFromISR(s_flushDone, &hp);
  return hp == pdTRUE;
}

static bool createIo(uint32_t hz) {
  esp_lcd_panel_io_spi_config_t cfg = {};
  cfg.cs_gpio_num = PIN_LCD_CS;
  cfg.dc_gpio_num = -1;
  cfg.spi_mode = 0;
  cfg.pclk_hz = hz;
  cfg.trans_queue_depth = 10;
  cfg.on_color_trans_done = onColorDone;
  cfg.user_ctx = nullptr;
  cfg.lcd_cmd_bits = 32;      // QSPI: 32 位命令字 (opcode 0x02 + 命令)
  cfg.lcd_param_bits = 8;
  cfg.flags.quad_mode = 1;
  return esp_lcd_new_panel_io_spi((esp_lcd_spi_bus_handle_t)SPI2_HOST, &cfg, &s_io) == ESP_OK;
}

// QSPI 命令: 32 位命令字 = 0x02(opcode) << 24 | cmd << 8
static void qspiCmd(int cmd, const uint8_t* data, size_t len) {
  if (!s_io) return;
  uint32_t c = ((uint32_t)(cmd & 0xFF) << 8) | ((uint32_t)0x02 << 24);
  esp_lcd_panel_io_tx_param(s_io, c, data, len);
}

void panelBegin() {
  // 背光先关, 复位后再开
  pinMode(PIN_LCD_BL, OUTPUT);
  digitalWrite(PIN_LCD_BL, LOW);

  // 本板 GPIO18 是音频 BCK, 没有 TE 引脚 (1.85B 的 TE18 不能照搬)

  spi_bus_config_t bus = {};
  bus.data0_io_num = PIN_LCD_D0;
  bus.data1_io_num = PIN_LCD_D1;
  bus.data2_io_num = PIN_LCD_D2;
  bus.data3_io_num = PIN_LCD_D3;
  bus.data4_io_num = -1;
  bus.data5_io_num = -1;
  bus.data6_io_num = -1;
  bus.data7_io_num = -1;
  bus.sclk_io_num = PIN_LCD_SCK;
  bus.max_transfer_sz = SCREEN_W * SCREEN_H * 2 + 4096;   // 允许整屏一次传输
  bus.flags = SPICOMMON_BUSFLAG_MASTER;
  bus.intr_flags = 0;
  if (spi_bus_initialize(SPI2_HOST, &bus, SPI_DMA_CH_AUTO) != ESP_OK) {
    Serial.println("[LCD] spi_bus_initialize failed");
    return;
  }

  s_flushDone = xSemaphoreCreateBinary();

  // 1) 3MHz 建立 io, 读面板寄存器 0x04 判断批次 (与 xiaozhi 官方板级代码一致)
  if (!createIo(3 * 1000 * 1000)) {
    Serial.println("[LCD] panel io (slow) failed");
    return;
  }
  uint8_t reg[4] = {0, 0, 0, 0};
  const uint32_t readCmd = ((uint32_t)0x0B << 24) | ((uint32_t)0x04 << 8);
  const esp_err_t rr = esp_lcd_panel_io_rx_param(s_io, readCmd, reg, 4);
  Serial.printf("[LCD] reg0x04 ret=%d data=%02X %02X %02X %02X\n",
                (int)rr, reg[0], reg[1], reg[2], reg[3]);
  esp_lcd_panel_io_del(s_io);
  s_io = nullptr;

  // 表选择: 不匹配任一已知批次 -> init_cmds 留空, 用驱动内置默认表
  const st77916_lcd_init_cmd_t* table = nullptr;
  uint16_t tableSize = 0;
  const char* tname = "driver default";
  if (reg[0] == 0x00 && reg[1] == 0x7F && reg[2] == 0x7F && reg[3] == 0x7F) {
    table = vendor_specific_init_version_1;
    tableSize = (uint16_t)(sizeof(vendor_specific_init_version_1) / sizeof(st77916_lcd_init_cmd_t));
    tname = "version_1";
  } else if (reg[0] == 0x00 && reg[1] == 0x02 && reg[2] == 0x7F && reg[3] == 0x7F) {
    table = vendor_specific_init_version_2;
    tableSize = (uint16_t)(sizeof(vendor_specific_init_version_2) / sizeof(st77916_lcd_init_cmd_t));
    tname = "version_2";
  }
  Serial.printf("[LCD] init table = %s (%u cmds)\n", tname, tableSize);

  // 2) 建立 io 并创建面板
  if (!createIo(PANEL_SPI_HZ)) {
    Serial.println("[LCD] panel io (fast) failed");
    return;
  }

  st77916_vendor_config_t vendor = {};
  vendor.init_cmds = table;
  vendor.init_cmds_size = tableSize;
  vendor.flags.use_qspi_interface = 1;

  esp_lcd_panel_dev_config_t pcfg = {};
  pcfg.reset_gpio_num = PIN_LCD_RST;
  pcfg.rgb_ele_order = LCD_RGB_ELEMENT_ORDER_RGB;
  pcfg.bits_per_pixel = 16;   // 初始化表末尾 PIXFMT=0x55 -> RGB565
  pcfg.flags.reset_active_high = 0;
  pcfg.vendor_config = &vendor;

  if (esp_lcd_new_panel_st77916(s_io, &pcfg, &s_panel) != ESP_OK) {
    Serial.println("[LCD] new_panel_st77916 failed");
    return;
  }
  esp_lcd_panel_reset(s_panel);
  esp_lcd_panel_init(s_panel);

  esp_lcd_panel_disp_on_off(s_panel, true);

  ledcAttach(PIN_LCD_BL, 20000, 10);
  panelSetBacklight(100);

  s_ready = true;
  Serial.printf("[LCD] ST77916 ready (esp_lcd quad, %dMHz)\n", (int)(PANEL_SPI_HZ / 1000000));
}

bool panelReady() { return s_ready; }

// 整屏写入: 只设一次全屏窗口(CASET/RASET), 数据分块连续灌入, 不反复重设窗口
void panelDrawFull(const uint16_t* data) {
  if (!s_ready || !s_io) return;
  uint8_t caset[4] = {0x00, 0x00, (uint8_t)((SCREEN_W - 1) >> 8), (uint8_t)((SCREEN_W - 1) & 0xFF)};
  uint8_t raset[4] = {0x00, 0x00, (uint8_t)((SCREEN_H - 1) >> 8), (uint8_t)((SCREEN_H - 1) & 0xFF)};
  qspiCmd(0x2A, caset, 4);
  qspiCmd(0x2B, raset, 4);

  const uint32_t colorCmd = ((uint32_t)0x32 << 24) | ((uint32_t)0x2C << 8);
  const size_t total = (size_t)SCREEN_W * SCREEN_H;
  const size_t chunk = 8192;              // 每次 16KB, 避开 DMA 单次上限
  for (size_t i = 0; i < total; i += chunk) {
    const size_t n = (total - i) < chunk ? (total - i) : chunk;
    esp_lcd_panel_io_tx_color(s_io, colorCmd, (const uint8_t*)(data + i), n * 2);
  }
}

void panelDrawBand(int y0, int y1, const uint16_t* data) {
  if (!s_ready) return;
  if (y0 < 0) y0 = 0;
  if (y1 > SCREEN_H) y1 = SCREEN_H;
  if (y1 <= y0) return;
  esp_lcd_panel_draw_bitmap(s_panel, 0, y0, SCREEN_W, y1, data);
  ++s_bands;
  if (s_flushDone && xSemaphoreTake(s_flushDone, pdMS_TO_TICKS(300)) != pdTRUE) {
    ++s_bandTimeouts;
  }
}

void panelStats(uint32_t* bands, uint32_t* timeouts) {
  if (bands) *bands = s_bands;
  if (timeouts) *timeouts = s_bandTimeouts;
}

void panelSetBacklight(uint8_t percent) {
  if (percent > 100) percent = 100;
  ledcWrite(PIN_LCD_BL, (uint32_t)percent * 1023u / 100u);
}

void panelDisplayOff() {
  if (s_panel) esp_lcd_panel_disp_on_off(s_panel, false);
}
