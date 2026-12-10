#pragma once
#include <stdint.h>

// 码表页 (第三屏) — 从 1.75 寸 GPS 码表移植, 按 480x480 物理坐标重算
//   深蓝底 + 蓝紫刻度带 + 270° 表盘 + 橙红渐变指针 + 白色大字车速
void uiSpeedoEnter();                 // 进入/重画整页 (会重建静态模板)
void uiSpeedoUpdate(float spdKmh);    // 只更新指针和数字
