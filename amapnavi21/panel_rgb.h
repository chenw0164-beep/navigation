#pragma once
#include <stdint.h>
// ---------------------------------------------------------------------------
// ST7701S 480x480 RGB565 面板 (ESP32-S3 RGB 外设 + PSRAM 帧缓冲)
//   初始化走 3 线 9bit SPI: CS=1 SCK=13 SDA=20
//   背光: GPIO19
// ---------------------------------------------------------------------------
void panelBegin();
bool panelReady();
uint16_t* panelFramebuffer();
bool panelFramebuffers(uint16_t** fb0, uint16_t** fb1);   // 双缓冲
void panelShowBuffer(uint16_t* fb);                        // 切换扫描缓冲
void panelDrawBand(int y0, int y1, const uint16_t* data);
void panelSetBacklight(uint8_t percent);
void panelDisplayOff();
void panelStats(uint32_t* bands, uint32_t* timeouts);
