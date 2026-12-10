#pragma once
// ---------------------------------------------------------------------------
// CO5300 QSPI AMOLED 面板驱动 (Waveshare ESP32-S3-Touch-AMOLED-1.75)
//   CS=12 SCK=38 D0=4 D1=5 D2=6 D3=7 RST=39, 466x466, col_offset=6
//   40MHz QSPI + 双 DMA 缓冲流水线整帧推屏, 命令 0x51 调节亮度
// ---------------------------------------------------------------------------
#include <stdint.h>

void panelBegin();
bool panelReady();
bool panelIsDisplayOn();

// 整帧流水线推屏: data 必须为 16 字节对齐内部 DMA RAM 且已转为大端 RGB565
bool panelBeginFrame();
void panelPushBand(const uint16_t* beData, uint32_t pixels, int bufIdx);
void panelEndFrame();

// 单条带回退接口 (仅当快速 DMA 通道不可用时使用)
void panelDrawBand(int y0, int y1, const uint16_t* beData);

void panelSetBacklight(uint8_t percent);   // 0=息屏(displayOff), 1..100=CO5300 亮度
void panelDisplayOff();                    // 关面板显示 (关机/深睡前)

// 自检: 已发起条带数 / 传输完成超时次数
void panelStats(uint32_t* bands, uint32_t* timeouts);
