#pragma once
// ---------------------------------------------------------------------------
// 显示层: PSRAM 帧缓冲 + Waveshare 官方 esp_lcd ST77916 驱动
// ---------------------------------------------------------------------------
#include "board_pins.h"
#include "fb_gfx.h"

void displayBegin();
void backlightSet(uint8_t percent);
uint8_t backlightGet();
