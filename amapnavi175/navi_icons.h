#pragma once
#include <stdint.h>
#include "display.h"

// 高德官方图标(1-bit 蒙版) + 矢量兜底
bool naviDrawActionIcon(int act, int x, int y, int size, uint16_t fg, uint16_t bg);
bool naviDrawActionIconHalo(int act, int x, int y, int size, uint16_t fg,
                            uint16_t halo, int haloRadiusPx = 2);
bool naviDrawLaneIcon(int code, int x, int y, int size, uint16_t fg, uint16_t bg);
bool naviDrawLaneIconSplit(int code, uint8_t direction, int x, int y, int size,
                           uint16_t activeColor, uint16_t inactiveColor, uint16_t bg);
bool naviDrawLightIcon(int tlStatus, int cx, int cy, uint16_t bg);
bool naviDrawLightIconScaled(int tlStatus, int cx, int cy, int targetSize, uint16_t bg);
bool naviDrawCameraIcon(int x, int y, int size, uint16_t fg, uint16_t bg);
bool naviDrawStandbyIcon(bool bluetooth, int cx, int cy, uint16_t bg);
