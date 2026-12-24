#include "panel_co5300.h"

#include <Arduino.h>
#include <Arduino_GFX_Library.h>
#include <driver/spi_master.h>
#include <string.h>

#include "board_pins.h"

// QSPI 时钟 (Waveshare 1.75 AMOLED 默认 40MHz)
#ifndef PANEL_SPI_HZ
#define PANEL_SPI_HZ (40 * 1000 * 1000)
#endif

// 共享 SPI2 总线，以便使用双缓冲队列 DMA 整帧连续推屏
static Arduino_ESP32QSPI s_bus(
    PIN_LCD_CS, PIN_LCD_SCK, PIN_LCD_D0, PIN_LCD_D1, PIN_LCD_D2, PIN_LCD_D3, true);
static Arduino_CO5300 s_panel(
    &s_bus, PIN_LCD_RST, 0, PANEL_W, PANEL_H, PANEL_COL_OFFSET, 0, 0, 0);

static spi_device_handle_t s_fastDev = nullptr;
static spi_transaction_ext_t s_tr[2];
static int s_inFlight = 0;
static bool s_frameFirst = true;
static bool s_frameActive = false;

static bool s_ready = false;
static bool s_displayOn = false;
static uint32_t s_bands = 0;
static uint32_t s_bandTimeouts = 0;

static void drainOneFast() {
  if (s_inFlight <= 0 || s_fastDev == nullptr) return;
  spi_transaction_t* r = nullptr;
  if (spi_device_get_trans_result(s_fastDev, &r, pdMS_TO_TICKS(300)) != ESP_OK) {
    ++s_bandTimeouts;
    spi_device_get_trans_result(s_fastDev, &r, portMAX_DELAY);
  }
  --s_inFlight;
}

void panelBegin() {
  if (!s_panel.begin(PANEL_SPI_HZ)) {
    Serial.println("[LCD] CO5300 begin failed");
    return;
  }

  spi_device_interface_config_t dc = {};
  dc.command_bits = 8;
  dc.address_bits = 24;
  dc.mode = 0;
  dc.clock_source = SPI_CLK_SRC_DEFAULT;
  dc.clock_speed_hz = PANEL_SPI_HZ;
  dc.spics_io_num = -1;            // 由固件按整帧手动拉低 CS
  dc.flags = SPI_DEVICE_HALFDUPLEX;
  dc.queue_size = 2;
  if (spi_bus_add_device(SPI2_HOST, &dc, &s_fastDev) != ESP_OK) {
    s_fastDev = nullptr;
    Serial.println("[LCD] fast QSPI device init failed, using fallback");
  }

  s_ready = true;
  s_displayOn = true;
  panelSetBacklight(100);
  Serial.printf("[LCD] CO5300 ready (QSPI %uMHz, %dx%d, col_offset=%d, fast=%d)\n",
                (unsigned)(PANEL_SPI_HZ / 1000000), PANEL_W, PANEL_H,
                PANEL_COL_OFFSET, s_fastDev ? 1 : 0);
}

bool panelReady() { return s_ready; }
bool panelIsDisplayOn() { return s_ready && s_displayOn; }

bool panelBeginFrame() {
  if (!s_ready || !s_displayOn) return false;
  if (s_fastDev == nullptr) return false;
  s_panel.startWrite();
  s_panel.writeAddrWindow(0, 0, PANEL_W, PANEL_H);
  s_panel.endWrite();

  spi_device_acquire_bus(s_fastDev, portMAX_DELAY);
  digitalWrite(PIN_LCD_CS, LOW);
  s_frameFirst = true;
  s_frameActive = true;
  s_inFlight = 0;
  return true;
}

void panelPushBand(const uint16_t* beData, uint32_t pixels, int bufIdx) {
  if (!s_frameActive || s_fastDev == nullptr || beData == nullptr || pixels == 0) return;
  if (s_inFlight >= 2) {
    drainOneFast();
  }
  spi_transaction_ext_t& t = s_tr[bufIdx & 1];
  memset(&t, 0, sizeof(t));
  if (s_frameFirst) {
    t.base.flags = SPI_TRANS_MODE_QIO;
    t.base.cmd = 0x32;
    t.base.addr = 0x003C00;
    s_frameFirst = false;
  } else {
    t.base.flags = SPI_TRANS_MODE_QIO | SPI_TRANS_VARIABLE_CMD |
                   SPI_TRANS_VARIABLE_ADDR | SPI_TRANS_VARIABLE_DUMMY;
  }
  t.base.tx_buffer = beData;
  t.base.length = pixels * 16u;
  spi_device_queue_trans(s_fastDev, (spi_transaction_t*)&t, portMAX_DELAY);
  ++s_inFlight;
  ++s_bands;
}

void panelEndFrame() {
  if (!s_frameActive || s_fastDev == nullptr) return;
  while (s_inFlight > 0) {
    drainOneFast();
  }
  digitalWrite(PIN_LCD_CS, HIGH);
  spi_device_release_bus(s_fastDev);
  s_frameActive = false;
}

void panelDrawBand(int y0, int y1, const uint16_t* beData) {
  if (!s_ready || !s_displayOn || beData == nullptr) return;
  if (y0 < 0) y0 = 0;
  if (y1 > PANEL_H) y1 = PANEL_H;
  if (y1 <= y0) return;
  const uint32_t bytes = (uint32_t)PANEL_W * (uint32_t)(y1 - y0) * 2u;
  s_panel.startWrite();
  s_panel.writeAddrWindow(0, (int16_t)y0, (uint16_t)PANEL_W, (uint16_t)(y1 - y0));
  s_bus.writeBytes(const_cast<uint8_t*>(reinterpret_cast<const uint8_t*>(beData)), bytes);
  s_panel.endWrite();
  ++s_bands;
}

void panelStats(uint32_t* bands, uint32_t* timeouts) {
  if (bands) *bands = s_bands;
  if (timeouts) *timeouts = s_bandTimeouts;
}

void panelSetBacklight(uint8_t percent) {
  if (!s_ready) return;
  if (percent > 100) percent = 100;
  if (percent == 0) {
    s_panel.setBrightness(0);
    if (s_displayOn) {
      s_panel.displayOff();
      s_displayOn = false;
    }
    return;
  }
  // Perceptual gamma-2.0 brightness curve so 15%..100% steps are visibly even on AMOLED
  const float t = (float)percent / 100.0f;
  const uint8_t level = (uint8_t)(12.0f + 243.0f * t * t + 0.5f);
  if (!s_displayOn) {
    // CO5300 MIPI DCS 唤醒顺序: 先 SLPOUT (0x11) 等待 120ms，再 DISPON (0x29) 并恢复亮度，
    // 避免库自带 displayOn() 先 DISPON 后 SLPOUT 导致长时间熄屏后偶发唤醒异常
    s_bus.sendCommand(CO5300_C_SLPOUT);
    delay(CO5300_SLPOUT_DELAY);
    s_bus.beginWrite();
    s_bus.writeC8D8(CO5300_W_WCTRLD1, 0x20);
    s_bus.endWrite();
    s_panel.setBrightness(0);
    s_bus.sendCommand(CO5300_C_DISPON);
    delay(20);
    s_displayOn = true;
  }
  s_panel.setBrightness(level);
}

void panelDisplayOff() {
  if (!s_ready) return;
  s_panel.setBrightness(0);
  if (s_displayOn) {
    s_panel.displayOff();
    s_displayOn = false;
  }
}
