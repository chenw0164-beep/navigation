#pragma once
// ---------------------------------------------------------------------------
// ST77916 QSPI 面板 (Waveshare 官方驱动方式: esp_lcd + quad_mode + 大端像素)
// 引脚/参数完全按官方 ESP32-S3-Touch-LCD-1.85B demo:
//   SCK=40 D0=46 D1=45 D2=42 D3=41 CS=21 RST=3 TE=18 BL=5
//   初始化 5MHz 读寄存器 0x04 选面板批次表, 之后 80MHz 传输
// ---------------------------------------------------------------------------
#include <stdint.h>

void panelBegin();
bool panelReady();

// 推一块横向条带到屏幕; data 必须是已按大端交换过的 RGB565
void panelDrawBand(int y0, int y1, const uint16_t* data);
void panelDrawFull(const uint16_t* data);   // 整屏一次写入 (不分窗)

void panelSetBacklight(uint8_t percent);
void panelDisplayOff();          // 关面板显示 (关机/深睡前)

// 自检: 已发起条带数 / 传输完成超时次数
void panelStats(uint32_t* bands, uint32_t* timeouts);
