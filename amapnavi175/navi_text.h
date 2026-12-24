#pragma once
// ---------------------------------------------------------------------------
// 中文/数字 2-bit 灰度字库绘制 (navi_font2bpp.h, 由 tools/gen_font.ps1 生成)
// ---------------------------------------------------------------------------
#include <stdint.h>
#include "board_pins.h"

int  naviTextWidth(const char* utf8, int px);
int  naviTextHeight(const char* utf8, int px);
int  naviDrawText(const char* utf8, int x, int y, int px, uint16_t fg, uint16_t bg);
int  naviDrawTextCenter(const char* utf8, int cx, int y, int px, uint16_t fg, uint16_t bg);
int  naviDrawTextRight(const char* utf8, int rightX, int y, int px,
                       uint16_t fg, uint16_t bg);
int  naviDrawTextHalo(const char* utf8, int x, int y, int px, uint16_t fg,
                      uint16_t halo, int haloRadiusPx = 2);
int  naviDrawTextCenterHalo(const char* utf8, int cx, int y, int px, uint16_t fg,
                            uint16_t halo, int haloRadiusPx = 2);
