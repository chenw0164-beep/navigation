#pragma once
// ---------------------------------------------------------------------------
// 导航状态 (对应 App 侧 FFE1 JSON v2)
// ---------------------------------------------------------------------------
#include <Arduino.h>
#include <stdint.h>

static constexpr int NAVI_MAX_LANES = 6;

struct NavData {
  bool     valid;
  int32_t  v;
  int64_t  ts;
  String   status;
  String   clock;        // 手机时间 HH:MM
  String   road;         // 当前道路(调试/兜底用, 屏幕优先走 FFE2 位图)
  String   nextRoad;
  int32_t  distM;        // 剩余全程距离(米)
  int32_t  timeS;        // 剩余时间(秒)
  String   eta;          // 预计到达 HH:MM
  float    spd;          // 当前车速 km/h
  int32_t  nextM;        // 距下一动作距离(米)
  int32_t  act;          // 高德 AMapNaviIconType
  int32_t  lights;       // 前方红绿灯数
  int32_t  tlS;          // 红绿灯倒计时(秒)
  int8_t   tlStatus;     // 2/3=红 4/5=绿 8=黄
  int16_t  spdLimit;     // 当前路段限速 km/h, -1=无
  int32_t  spdLimitD;    // 到限速牌距离 m, -1=无
  int16_t  camN;         // 前方电子眼数量, -1=无
  int32_t  camD;         // 最近电子眼距离 m, -1=无
  int8_t   navActive;
  bool     arrived;
  int64_t  arrivalEvent;
  bool     amapConnected;
  int8_t   laneN;
  int8_t   laneArrow[NAVI_MAX_LANES];
  int8_t   laneOpt[NAVI_MAX_LANES];
  uint8_t  laneRecDir[NAVI_MAX_LANES];
  int8_t   laneCur;
  double   lat;          // 当前纬度, -999=无
  double   lon;          // 当前经度, -999=无
  double   hdg;          // 航向角(度, 0=北), 0=未知
  String   msg;
};

inline void navDataReset(NavData& d) {
  d.valid = false;
  d.v = -1;
  d.ts = 0;
  d.status = "";
  d.clock = "";
  d.road = "";
  d.nextRoad = "";
  d.distM = -1;
  d.timeS = -1;
  d.eta = "";
  d.spd = -1.0f;
  d.nextM = -1;
  d.act = -1;
  d.lights = -1;
  d.tlS = -1;
  d.tlStatus = -1;
  d.spdLimit = -1;
  d.spdLimitD = -1;
  d.camN = -1;
  d.camD = -1;
  d.navActive = 0;
  d.arrived = false;
  d.arrivalEvent = 0;
  d.amapConnected = false;
  d.laneN = 0;
  d.laneCur = -1;
  for (int i = 0; i < NAVI_MAX_LANES; ++i) {
    d.laneArrow[i] = 0;
    d.laneOpt[i] = 0;
    d.laneRecDir[i] = 0;
  }
  d.lat = -999.0;
  d.lon = -999.0;
  d.hdg = 0.0;
  d.msg = "";
}
