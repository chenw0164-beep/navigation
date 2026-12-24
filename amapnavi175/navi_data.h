#pragma once
// ---------------------------------------------------------------------------
// 导航状态 (对应 App 侧 FFE1 JSON v2)
// ---------------------------------------------------------------------------
#include <Arduino.h>
#include <stdint.h>
#include "traffic_light_policy.h"
#include "cruise_policy.h"
#include "osm_signal_policy.h"

static constexpr int NAVI_MAX_LANES = 6;
static constexpr int NAVI_MAX_TRAFFIC_BAR = 24;

struct NavData {
  bool     valid;
  int32_t  v;
  int64_t  ts;
  String   status;
  String   clock;        // 手机时间 HH:MM
  String   road;         // 当前道路(调试/兜底用, 屏幕优先走 FFE2 位图)
  String   nextRoad;
  int32_t  distM;        // 剩余全程距离(米)
  int32_t  totalM;       // 路线总距离(米), -1=未知
  uint8_t  trafficN;     // 路况进度条有效段数 (0..NAVI_MAX_TRAFFIC_BAR)
  uint8_t  traffic[NAVI_MAX_TRAFFIC_BAR]; // 0=未知 1=畅通 2=缓行 3=拥堵 4=严重拥堵
  int32_t  timeS;        // 剩余时间(秒)
  String   eta;          // 预计到达 HH:MM
  float    spd;          // 当前车速 km/h
  int32_t  nextM;        // 距下一动作距离(米)
  int32_t  act;          // 高德 AMapNaviIconType
  int32_t  lights;       // 前方红绿灯数
  int32_t  tlS;          // 红绿灯倒计时(秒)
  int8_t   tlStatus;     // 2/3=红 4/5=绿 8=黄
  PilotTrafficLight pilotLight; // source 2 has independent <=5s freshness
  OsmSignalApproach osmSignal;  // offline OSM intersection approach distance (0..500m, <=5s TTL)
  CruiseValue cruiseSpeed; // tenths km/h, system GPS only, no navigation fallback
  CruiseValue cruiseLimit; // km/h, independent source validity
  CruiseValue cruiseCamera; // meters (1..500), speed camera ahead during cruise
  bool cruiseOverspeed;
  bool navOverspeed;
  uint8_t cruiseOverspeedLevel; // 0..255 progressive overspeed intensity
  uint8_t navOverspeedLevel;    // 0..255 progressive overspeed intensity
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
  d.totalM = -1;
  d.trafficN = 0;
  for (int i = 0; i < NAVI_MAX_TRAFFIC_BAR; ++i) d.traffic[i] = 0;
  d.timeS = -1;
  d.eta = "";
  d.spd = -1.0f;
  d.nextM = -1;
  d.act = -1;
  d.lights = -1;
  d.tlS = -1;
  d.tlStatus = -1;
  d.pilotLight = PilotTrafficLight{};
  d.osmSignal = OsmSignalApproach{};
  d.cruiseSpeed = CruiseValue{};
  d.cruiseLimit = CruiseValue{};
  d.cruiseCamera = CruiseValue{};
  d.cruiseOverspeed = false;
  d.navOverspeed = false;
  d.cruiseOverspeedLevel = 0;
  d.navOverspeedLevel = 0;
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
