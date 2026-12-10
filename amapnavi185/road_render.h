#pragma once
// ---------------------------------------------------------------------------
// 路网页面渲染: 以当前 GPS 位置为中心, 按航向旋转, 把 map_data 里的路段画到
// PSRAM 帧缓冲 (整圆 360x360), 中心画一个车辆箭头。
// 比例尺与原厂一致: <=60km/h -> 0.90 px/m, 60~120 线性 -> 0.50, >=120 保持 0.50
// ---------------------------------------------------------------------------
#include <stdint.h>

bool roadRenderBegin();          // 初始化地图数据 (内部调 mapBegin)
bool roadRenderReady();
float roadRenderPpm(float speedKph);

// 画一整屏路网。lat/lon 无效 (< -90) 时只画空底 + 提示
void roadRenderDraw(double lat, double lon, double headingDeg, float speedKph,
                    const char* roadName);
