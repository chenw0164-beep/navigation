// ============================================================================
//  amapnavi175 — Navigation 导航接收显示端 (1.75" AMOLED 硬件版)
//  硬件: Waveshare ESP32-S3-Touch-AMOLED-1.75
//        ESP32-S3 + 16MB+ Flash + OPI PSRAM
//        CO5300 466x466 QSPI AMOLED + CST9217/CST92xx I2C 触摸 + BOOT(GPIO0)
//  链路: 手机 App (Navigation 鸿蒙/安卓) 作为 BLE 主机 -> 本机作为 BLE 外设
//        FFE1: 导航 JSON v2 / 红绿灯领航 / 独立巡航 GPS
//        FFE2: 中文 2-bit 灰度位图分块
//  广播名统一为 "NaviRelay-175"，与鸿蒙端(精确过滤 NaviRelay-175)和安卓端(前缀 NaviRelay-)匹配
// ============================================================================
#include <Arduino.h>
#include <NimBLEDevice.h>
#include <ArduinoJson.h>
#include <Preferences.h>
#include <esp_task_wdt.h>

#include "board_pins.h"
#include "display.h"
#include "panel_co5300.h"
#include "navi_data.h"
#include "json_rx_stream.h"
#include "navigation_timing_policy.h"
#include "pwr_key_policy.h"
#include "navi_bitmap.h"
#include "navi_text.h"
#include "navi_icons.h"
#include "ui_round.h"
#include "road_render.h"
#include "map_data.h"
#include "live_map_parse.h"
#include "live_map_render.h"
#include <Wire.h>
#include <esp_sleep.h>
#include <SD_MMC.h>
#include "touch.h"

// ---------------------------------------------------------------------------
// 常量
// ---------------------------------------------------------------------------
// 与鸿蒙端(精确过滤 NaviRelay-175)和安卓端(前缀 NaviRelay-)完全匹配
static const char* kDeviceName   = "NaviRelay-175";
static const char* kFwVersion    = "1.5.46-hud-175-dualcore";
static const char* kServiceUuid  = "0000ffe0-0000-1000-8000-00805f9b34fb";
static const char* kJsonUuid     = "0000ffe1-0000-1000-8000-00805f9b34fb";
static const char* kBinUuid      = "0000ffe2-0000-1000-8000-00805f9b34fb";

static constexpr uint16_t kMtuTarget    = 517;
static constexpr uint32_t kNavTimeoutMs = 30000;   // 30s 无快照才回待机
static constexpr bool kRoadmap  = true;            // BLE LiveMap 实时矢量路网页（启动零 SD 挂载）
static constexpr bool kPowerOff = false;           // BOOT 长按关机 (深睡)
static constexpr uint32_t kBlankAfterMs = 1800000; // 待机 30 分钟才熄屏
static constexpr uint32_t kUiIntervalMs = 16;

static constexpr bool kDebugJson = false;
static uint32_t g_lastSummaryMs = 0;
static volatile uint32_t g_rxFrames = 0;

// ---------------------------------------------------------------------------
// BLE 接收 (回调里只做 memcpy + 置标志)
// ---------------------------------------------------------------------------
static constexpr uint16_t kNoConnection = 0xFFFF;
static volatile uint16_t g_connHandle = kNoConnection;
static uint32_t g_ffe1Writes = 0;      // under g_rxMux
static uint32_t g_rxHeartbeats = 0;    // main loop only

static JsonRxStream g_jsonRx = {};
static uint32_t g_jsonDropped = 0;     // under g_rxMux

// FFE2: 二进制重组 (按 "NB" 魔数 + 包长)
static uint8_t  g_binStage[24 + 480];
static uint16_t g_binStageLen = 0;
static constexpr int kBinSlots = 12;
static uint8_t  g_binQ[kBinSlots][512];
static uint16_t g_binQLen[kBinSlots];
static volatile uint8_t g_binHead = 0, g_binTail = 0;
static volatile uint32_t g_binDropped = 0;
static uint8_t  g_binTmp[512];

static portMUX_TYPE g_rxMux = portMUX_INITIALIZER_UNLOCKED;

static int8_t   g_lastRemoteTheme  = -1; // -1=unset, 0=light, 1=dark
static int16_t  g_lastRemoteBright = -1; // -1=unset, 15..100
static int32_t  g_lastThemeRev     = -1;
static int32_t  g_lastBrightRev    = -1;
static int32_t  g_lastLayoutRev    = -1; // 基线同步后仅在 App 主动点击递增时切页
static int32_t  g_lastFovRev       = -1; // 基线同步后 App 调整路网视野时重置双指缩放基线
static uint8_t  g_view3dPitchDeg   = 44; // 已保存的 3D 俯仰倾角 (0=纯2D, 44=经典3D, 0..60可由App实时同步)
static bool     g_hasRemoteNavStyle = false;
static uint8_t  g_navStyle         = 1;  // 1=导航页(UI_ROADMAP), 2=经典版(UI_NAV)
static constexpr uint8_t kPageSlotCount = 4;
// 4 页循环: 0=主页(UI_STANDBY) -> 1=导航页(UI_ROADMAP) -> 2=经典版(UI_NAV) -> 3=巡航页(UI_CRUISE) -> 0
static uint8_t  g_pageSlot         = 0;
static bool     g_wasDataActive    = false;
static NimBLECharacteristic* g_chJson = nullptr;
static uint16_t g_zoomX100         = 100; // 40..260 (two-finger pinch free zoom)
static uint16_t g_pinchBaseZoom    = 100;
static bool     g_pinchActive      = false;
static uint16_t g_zoomSyncTarget   = 0;
static uint32_t g_zoomSyncWaitUntilMs = 0;
static uint32_t g_zoomChangedMs    = 0;
static uint32_t g_lastZoomNotifyMs = 0;

static const char* pageSlotName(uint8_t slot) {
  switch (slot % kPageSlotCount) {
    case 0: return "home";
    case 1: return "roadmap";
    case 2: return "classic";
    default: return "cruise";
  }
}

static void notifyPageToPhone() {
  if (g_connHandle == kNoConnection || g_chJson == nullptr) return;
  char msg[36];
  snprintf(msg, sizeof(msg), "{\"page\":\"%s\"}", pageSlotName(g_pageSlot));
  g_chJson->notify((const uint8_t*)msg, strlen(msg), g_connHandle);
}

static void notifyJsonToPhone(const char* msg) {
  if (!msg || !msg[0] || g_connHandle == kNoConnection || g_chJson == nullptr) return;
  g_chJson->notify((const uint8_t*)msg, strlen(msg), g_connHandle);
}

static void notifyZoomToPhone(bool force) {
  if (g_connHandle == kNoConnection || g_chJson == nullptr) return;
  const uint32_t now = millis();
  if (!force && (uint32_t)(now - g_lastZoomNotifyMs) < 220u) return;
  g_lastZoomNotifyMs = now;
  char msg[32];
  snprintf(msg, sizeof(msg), "{\"zoom\":%u}", (unsigned)g_zoomX100);
  g_chJson->notify((const uint8_t*)msg, strlen(msg), g_connHandle);
}

static void resetIncomingSession() {
  jsonRxReset(&g_jsonRx);
  g_binStageLen = 0;
  g_binHead = g_binTail = 0;
  g_lastRemoteTheme = -1;
  g_lastRemoteBright = -1;
  g_lastThemeRev = -1;
  g_lastBrightRev = -1;
  g_lastLayoutRev = -1;
  g_lastFovRev = -1;
  g_hasRemoteNavStyle = false;
  g_zoomX100 = 100;
  g_pinchBaseZoom = 100;
  g_pinchActive = false;
  g_zoomSyncTarget = 0;
  g_zoomSyncWaitUntilMs = 0;
  g_zoomChangedMs = 0;
}

static void pushBinPacket(const uint8_t* pkt, uint16_t len) {
  portENTER_CRITICAL(&g_rxMux);
  const uint8_t next = (uint8_t)((g_binHead + 1) % kBinSlots);
  if (next == g_binTail) {
    g_binDropped++;
  } else {
    memcpy(g_binQ[g_binHead], pkt, len);
    g_binQLen[g_binHead] = len;
    g_binHead = next;
  }
  portEXIT_CRITICAL(&g_rxMux);
}

static void feedBinBytes(const uint8_t* p, size_t len) {
  for (size_t i = 0; i < len; ++i) {
    if (g_binStageLen >= sizeof(g_binStage)) {
      memmove(g_binStage, g_binStage + 1, sizeof(g_binStage) - 1);
      g_binStageLen--;
      g_binDropped++;
    }
    g_binStage[g_binStageLen++] = p[i];
    for (;;) {
      if (g_binStageLen < 24) break;
      if (g_binStage[0] != 0x4E || g_binStage[1] != 0x42) {
        memmove(g_binStage, g_binStage + 1, g_binStageLen - 1);
        g_binStageLen--;
        g_binDropped++;
        continue;
      }
      const uint16_t plen = (uint16_t)(g_binStage[22] | (g_binStage[23] << 8));
      if (plen > sizeof(g_binStage) - 24) {
        memmove(g_binStage, g_binStage + 2, g_binStageLen - 2);
        g_binStageLen -= 2;
        g_binDropped++;
        continue;
      }
      const uint16_t need = (uint16_t)(24 + plen);
      if (g_binStageLen < need) break;
      pushBinPacket(g_binStage, need);
      const uint16_t rest = (uint16_t)(g_binStageLen - need);
      if (rest) memmove(g_binStage, g_binStage + need, rest);
      g_binStageLen = rest;
    }
  }
}

// ---------------------------------------------------------------------------
// NimBLE 回调
// ---------------------------------------------------------------------------
class ServerCallbacks : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer* srv, NimBLEConnInfo& info) override {
    const uint16_t handle = info.getConnHandle();
    if (g_connHandle == handle) return;
    if (g_connHandle != kNoConnection) {
      srv->disconnect(handle);
      return;
    }
    portENTER_CRITICAL(&g_rxMux);
    resetIncomingSession();
    g_connHandle = handle;
    portEXIT_CRITICAL(&g_rxMux);
    srv->updateConnParams(handle, 6, 12, 0, 400);
    Serial.println("[BLE] app connected");
  }
  void onDisconnect(NimBLEServer* srv, NimBLEConnInfo& info, int reason) override {
    (void)srv;
    if (info.getConnHandle() != g_connHandle) return;
    portENTER_CRITICAL(&g_rxMux);
    g_connHandle = kNoConnection;
    resetIncomingSession();
    portEXIT_CRITICAL(&g_rxMux);
    Serial.printf("[BLE] disconnected (reason=%d), re-advertising\n", reason);
    NimBLEDevice::startAdvertising();
  }
  void onMTUChange(uint16_t mtu, NimBLEConnInfo& info) override {
    (void)info;
    Serial.printf("[BLE] mtu=%u\n", mtu);
  }
};

class JsonCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* ch, NimBLEConnInfo& info) override {
    const NimBLEAttValue& v = ch->getValue();
    if (v.size() == 0) return;
    const uint32_t now = millis();
    portENTER_CRITICAL(&g_rxMux);
    if (info.getConnHandle() == g_connHandle) {
      ++g_ffe1Writes;
      g_jsonDropped += jsonRxFeed(&g_jsonRx, v.data(), v.size(), now);
    }
    portEXIT_CRITICAL(&g_rxMux);
  }
};

class BinCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* ch, NimBLEConnInfo& info) override {
    if (info.getConnHandle() != g_connHandle) return;
    const NimBLEAttValue& v = ch->getValue();
    if (v.size() == 0) return;
    feedBinBytes(v.data(), v.size());
  }
};

// ---------------------------------------------------------------------------
// 导航状态
// ---------------------------------------------------------------------------
static NavData  g_nav;
static PilotTrafficLight g_pilotLight;
static CruiseValue g_cruiseSpeed, g_cruiseLimit, g_cruiseCamera;
static CruiseOverspeed g_cruiseOverspeed;
static CruiseOverspeed g_navOverspeed;
static OsmSignalApproach g_osmSignal;
static LiveMapFrame g_liveMap;
static int32_t  g_routeTotalM = -1;
static uint8_t  g_routeTrafficN = 0;
static uint8_t  g_routeTraffic[NAVI_MAX_TRAFFIC_BAR] = {0};
static uint32_t g_lastMsgMs = 0;
static bool     g_navLatch = false;
static uint32_t g_navLatchMs = 0;
static NavigationEndPolicy g_routeEnd;
static bool g_cruisePage = false;
static bool g_roadPage = false;
static uint32_t g_navSeenMs = 0;
static uint8_t  g_bright = 100;
static bool     g_roadDirty = true;
static bool     g_remotePowerOffReq = false;

static void setBrightness(uint8_t v);
static void setScreenOff(bool off);

static void setPageSlot(uint8_t slot, const char* reason, bool notifyPhone = true) {
  slot = (uint8_t)(slot % kPageSlotCount);
  g_pageSlot = slot;
  g_roadPage = (slot == 1u);
  g_cruisePage = (slot == 3u);
  if (slot == 1u) g_roadDirty = true;
  uiForceRedraw();
  Serial.printf("[UI] page -> %s (slot=%u, %s)\n", pageSlotName(slot), (unsigned)slot, reason);
  if (notifyPhone) notifyPageToPhone();
}

static int8_t layoutWireToSlot(const char* lay) {
  if (!lay || !lay[0]) return -1;
  if (!strcmp(lay, "home") || !strcmp(lay, "classic_clock")) return 0;
  if (!strcmp(lay, "roadmap") || !strcmp(lay, "nav")) return 1;
  if (!strcmp(lay, "classic_nav") || !strcmp(lay, "classic")) return 2;
  if (!strcmp(lay, "classic_cruise") || !strcmp(lay, "cruise")) return 3;
  return -1;
}

// ---------------------------------------------------------------------------
// JSON 解析
// ---------------------------------------------------------------------------
static bool parseNavJson(const char* json, NavData& d, bool& heartbeat, bool& explicitStop, uint32_t receivedMs) {
#if ARDUINOJSON_VERSION_MAJOR >= 7
  JsonDocument doc;
#else
  DynamicJsonDocument doc(1536);
#endif
  const DeserializationError err = deserializeJson(doc, json);
  if (err) {
    Serial.printf("[JSON] parse error: %s\n", err.c_str());
    return false;
  }

  // Remote BLE hardware shutdown command: {"cmd":"power_off"} or {"power_off":1}
  if ((doc.containsKey("cmd") && !strcmp(doc["cmd"] | "", "power_off")) ||
      (doc.containsKey("power_off") && (doc["power_off"] | 0) != 0)) {
    Serial.println("[PMU] Remote BLE power_off command accepted");
    notifyJsonToPhone("{\"power_off\":1}");
    g_remotePowerOffReq = true;
    heartbeat = true;
    return true;
  }

  // Remote BLE screen-off / wake command: {"cmd":"screen_off","on":1|0} or {"screen_off":1|0}
  if ((doc.containsKey("cmd") && !strcmp(doc["cmd"] | "", "screen_off")) ||
      (doc.containsKey("screen_off") && !doc.containsKey("road") && !doc.containsKey("nav_active"))) {
    const bool off = doc.containsKey("on") ? ((doc["on"] | 1) != 0) : ((doc["screen_off"] | 1) != 0);
    setScreenOff(off);
    notifyJsonToPhone(off ? "{\"screen_off\":1}" : "{\"screen_off\":0}");
    heartbeat = true;
    return true;
  }

  if (doc.containsKey("tl_src") || doc.containsKey("tl_s") ||
      doc.containsKey("tl_status")) {
    pilotTrafficLightReceive(g_pilotLight, doc["tl_src"] | 0,
                             doc["tl_dir"] | 0, doc["tl_status"] | -1,
                             doc["tl_s"] | -1, doc["tl_ttl_ms"] | 0,
                             receivedMs);
  }

  heartbeat = false;
  explicitStop = (doc["nav_end"] | 0) != 0;
  if (doc.containsKey("cr_spd") || doc.containsKey("cr_ttl_ms")) {
    const int32_t spdVal = doc["cr_spd"] | -1;
    const int32_t spdTtl = doc.containsKey("cr_ttl_ms") ? (int32_t)(doc["cr_ttl_ms"] | 0)
                                                        : (spdVal >= 0 ? 3000 : 0);
    cruiseReceive(g_cruiseSpeed, spdVal, spdTtl, receivedMs, 2000, 3000, true);
  }
  if (doc.containsKey("cr_lim") || doc.containsKey("cr_lim_ttl_ms")) {
    const int32_t limVal = doc["cr_lim"] | -1;
    const int32_t limTtl = doc.containsKey("cr_lim_ttl_ms") ? (int32_t)(doc["cr_lim_ttl_ms"] | 0)
                                                            : (limVal >= 1 ? 5000 : 0);
    cruiseReceive(g_cruiseLimit, limVal, limTtl, receivedMs, 200, 5000, false);
  }
  if (doc.containsKey("cr_cam") || doc.containsKey("cr_cam_ttl")) {
    cruiseReceive(g_cruiseCamera, doc["cr_cam"] | -1, doc["cr_cam_ttl"] | 0,
                  receivedMs, 500, 5000, false);
  }
  if (doc.containsKey("osm_sig_d") || doc.containsKey("osm_sig_ttl_ms")) {
    osmSignalReceive(g_osmSignal, doc["osm_sig_d"] | -1,
                     doc["osm_sig_ttl_ms"] | 0, receivedMs);
  }
  if (doc.containsKey("theme_mode")) {
    const char* tm = doc["theme_mode"] | "";
    const int8_t req = (!strcmp(tm, "dark")) ? 1 : (!strcmp(tm, "light") ? 0 : -1);
    const bool hasRev = doc.containsKey("theme_rev");
    const int32_t rev = hasRev ? (int32_t)(doc["theme_rev"] | -1) : g_lastThemeRev;
    if (req >= 0 && (req != g_lastRemoteTheme || (hasRev && rev != g_lastThemeRev))) {
      g_lastRemoteTheme = req;
      if (hasRev) g_lastThemeRev = rev;
      uiSetDark(req == 1);
      g_roadDirty = true;
      uiForceRedraw();
      Serial.printf("[UI] remote theme -> %s (rev=%ld)\n", req == 1 ? "dark" : "light", (long)rev);
    }
  }
  if (doc.containsKey("bright")) {
    const int br = doc["bright"] | -1;
    const bool hasRev = doc.containsKey("bright_rev");
    const int32_t rev = hasRev ? (int32_t)(doc["bright_rev"] | -1) : g_lastBrightRev;
    if (br >= 15 && br <= 100 && (br != g_lastRemoteBright || (hasRev && rev != g_lastBrightRev))) {
      g_lastRemoteBright = (int16_t)br;
      if (hasRev) g_lastBrightRev = rev;
      setBrightness((uint8_t)br);
    }
  }
  if (doc.containsKey("nav_style")) {
    const char* ns = doc["nav_style"] | "";
    if (!strcmp(ns, "classic_nav") || !strcmp(ns, "classic")) {
      g_navStyle = 2u;
      g_hasRemoteNavStyle = true;
    } else if (!strcmp(ns, "roadmap") || !strcmp(ns, "nav")) {
      g_navStyle = 1u;
      g_hasRemoteNavStyle = true;
    }
  }
  if (doc.containsKey("ui_layout")) {
    const char* lay = doc["ui_layout"] | "";
    const int8_t targetSlot = layoutWireToSlot(lay);
    if (!g_hasRemoteNavStyle) {
      if (targetSlot == 1) { g_navStyle = 1u; g_hasRemoteNavStyle = true; }
      else if (targetSlot == 2) { g_navStyle = 2u; g_hasRemoteNavStyle = true; }
    }
    const bool hasRev = doc.containsKey("layout_rev");
    const int32_t rev = hasRev ? (int32_t)(doc["layout_rev"] | 0) : -1;
    if (targetSlot >= 0 && hasRev) {
      if (g_lastLayoutRev < 0) {
        // 首次连接建立版本基线，保持开机默认主页不被抢占
        g_lastLayoutRev = rev;
      } else if (rev != g_lastLayoutRev) {
        g_lastLayoutRev = rev;
        g_routeEnd.notice = NavEndNotice::None;
        setPageSlot((uint8_t)targetSlot, "app");
      }
    }
  }
  if (doc.containsKey("fov_rev")) {
    const int32_t rev = (int32_t)(doc["fov_rev"] | 0);
    if (g_lastFovRev < 0) {
      g_lastFovRev = rev;
    } else if (rev != g_lastFovRev) {
      g_lastFovRev = rev;
      g_pinchActive = false;
      g_zoomX100 = 100u;
      g_zoomSyncTarget = 0u;
      g_zoomSyncWaitUntilMs = 0u;
      g_zoomChangedMs = receivedMs;
      g_roadDirty = true;
      Serial.printf("[UI] remote fov updated -> zoom reset 100%% (rev=%ld)\n", (long)rev);
    }
  }
  if (doc.containsKey("view3d_pitch")) {
    int p = (int)(doc["view3d_pitch"] | 44);
    if (p < 0) p = 0;
    if (p > 60) p = 60;
    if ((uint8_t)p != g_view3dPitchDeg) {
      g_view3dPitchDeg = (uint8_t)p;
      g_roadDirty = true;
      Serial.printf("[UI] remote view3d_pitch=%u\n", (unsigned)g_view3dPitchDeg);
    }
  }
  {
    const double la = doc["lat"] | -999.0;
    const double lo = doc["lon"] | -999.0;
    if (la > -90.0 && la < 90.0 && lo > -180.0 && lo < 180.0) {
      d.lat = la;
      d.lon = lo;
      d.hdg = doc["hdg"] | 0.0;
    }
  }
  d.clock = (const char*)(doc["clock"] | "");
  if (doc.containsKey("ts")) d.ts = doc["ts"].as<int64_t>();

  if (doc.containsKey("status")) {
    const char* st = doc["status"] | "";
    if (!doc.containsKey("nav_active") && !doc.containsKey("road") && !explicitStop && (doc["arrived"] | 0) == 0) {
      heartbeat = true;
      d.status = st;
      return true;
    }
  }

  d.valid = true;
  d.v = doc["v"] | -1;
  d.status = (const char*)(doc["status"] | "-");
  d.arrived = (doc["arrived"] | 0) != 0;
  if (doc.containsKey("arrival_event")) d.arrivalEvent = doc["arrival_event"].as<int64_t>();
  d.amapConnected = (doc["amap_connected"] | 0) != 0;
  d.road = (const char*)(doc["road"] | "-");
  d.nextRoad = (const char*)(doc["next_road"] | "-");
  d.distM = doc["dist_m"] | -1;
  {
    const int32_t tm = doc["total_m"] | -1;
    d.totalM = (tm > 0) ? tm : -1;
  }
  if (doc.containsKey("tbar")) {
    const char* tb = doc["tbar"] | "";
    int tn = 0;
    for (int i = 0; tb[i] != '\0' && tn < NAVI_MAX_TRAFFIC_BAR; ++i) {
      if (tb[i] >= '0' && tb[i] <= '4') {
        d.traffic[tn++] = (uint8_t)(tb[i] - '0');
      }
    }
    d.trafficN = (uint8_t)tn;
  }
  d.timeS = doc["time_s"] | -1;
  d.eta = (const char*)(doc["eta"] | "-");
  {
    const float rawSpd = doc["spd"] | -1.0f;
    d.spd = (rawSpd < 0.0f || rawSpd > 200.0f) ? -1.0f : rawSpd;
  }
  d.nextM = doc["next_m"] | -1;
  d.act = doc["act"] | -1;
  d.lights = doc["lights"] | -1;
  d.tlS = doc["tl_s"] | -1;
  d.tlStatus = doc["tl_status"] | -1;
  {
    const int lim = doc["spd_limit"] | -1;
    d.spdLimit = (lim > 0 && lim <= 200) ? (int16_t)lim : -1;
    if (d.spdLimit >= 1 && !doc.containsKey("cr_lim") && !doc.containsKey("cr_lim_ttl_ms")) {
      // 若导航包仅含 spd_limit（如字节预算裁剪掉 cr_lim），同步给 g_cruiseLimit 3s 缓冲防止单帧缺失闪断红圈
      cruiseReceive(g_cruiseLimit, (int32_t)d.spdLimit, 3000, receivedMs, 200, 5000, false);
    }
    d.spdLimitD = doc["spd_limit_d"] | -1;
    const int camN = doc["cam_n"] | -1;
    d.camN = (camN > 0) ? (int16_t)camN : -1;
    const int camD = doc["cam_d"] | -1;
    d.camD = (camD >= 0) ? camD : -1;

    const double la = doc["lat"] | -999.0;
    const double lo = doc["lon"] | -999.0;
    if (la > -90.0 && la < 90.0 && lo > -180.0 && lo < 180.0) {
      d.lat = la;
      d.lon = lo;
      d.hdg = doc["hdg"] | 0.0;
    }
  }
  d.msg = (const char*)(doc["msg"] | "-");

  JsonArray la = doc["lane_arrow"].as<JsonArray>();
  JsonArray lo = doc["lane_opt"].as<JsonArray>();
  JsonArray ld = doc["lane_rec_dir"].as<JsonArray>();
  int na = 0, no = 0, nd = 0;
  for (JsonVariant v : la) { if (na >= NAVI_MAX_LANES) break; d.laneArrow[na++] = (int8_t)v.as<int>(); }
  for (JsonVariant v : lo) { if (no >= NAVI_MAX_LANES) break; d.laneOpt[no++] = (int8_t)(v.as<int>() ? 1 : 0); }
  for (JsonVariant v : ld) { if (nd >= NAVI_MAX_LANES) break; d.laneRecDir[nd++] = (uint8_t)v.as<int>(); }

  int ln = doc["lane_n"] | na;
  if (ln < 0) ln = 0;
  if (ln > NAVI_MAX_LANES) ln = NAVI_MAX_LANES;
  d.laneN = (int8_t)ln;
  for (int i = na; i < d.laneN; ++i) d.laneArrow[i] = 0;
  for (int i = no; i < d.laneN; ++i) d.laneOpt[i] = 0;
  for (int i = nd; i < d.laneN; ++i) d.laneRecDir[i] = 0;

  int lc = doc["lane_cur"] | -1;
  if (lc < -1) lc = -1;
  if (lc > NAVI_MAX_LANES) lc = NAVI_MAX_LANES;
  d.laneCur = (int8_t)lc;

  if (doc.containsKey("nav_active")) d.navActive = (doc["nav_active"] | 0) ? 1 : 0;
  else if (doc.containsKey("road")) d.navActive = 1;
  else d.navActive = 0;
  return true;
}

static void printSummary(const NavData& d) {
  if (Serial.availableForWrite() < 64) return;
  Serial.printf("  v=%d ts=%lld clock=%s nav=%d arrived=%d act=%d next_m=%d dist_m=%d "
                "time_s=%d eta=%s spd=%.0f tl=%d/%d lim=%d/%ld cam=%d/%ld lane_n=%d road=%s next=%s\n",
                (int)d.v, (long long)d.ts, d.clock.c_str(), d.navActive,
                d.arrived ? 1 : 0, (int)d.act, (int)d.nextM, (int)d.distM,
                (int)d.timeS, d.eta.c_str(), d.spd, (int)d.tlStatus, (int)d.tlS,
                (int)d.spdLimit, (long)d.spdLimitD, (int)d.camN, (long)d.camD,
                (int)d.laneN, d.road.c_str(), d.nextRoad.c_str());
}

static void processJson(const char* json, uint32_t receivedMs) {
  if (kDebugJson) Serial.println(json);
  NavData d;
  navDataReset(d);
  bool heartbeat = false;
  bool explicitStop = false;
  if (!parseNavJson(json, d, heartbeat, explicitStop, receivedMs)) return;

  const uint32_t now = millis();

  if (heartbeat) {
    ++g_rxHeartbeats;
    if (d.clock.length()) g_nav.clock = d.clock;
    if (d.ts > 0) g_nav.ts = d.ts;
    if (kDebugJson) Serial.println("  heartbeat");
    return;
  }

  if (kDebugJson || (uint32_t)(now - g_lastSummaryMs) >= 1000) {
    g_lastSummaryMs = now;
    printSummary(d);
  }

  ++g_rxFrames;
  const NavEndFrame result = g_routeEnd.receive(d.navActive, d.arrived, explicitStop, d.arrivalEvent, d.ts, now);
  if (result == NavEndFrame::Ignore) return;
  if (result == NavEndFrame::Terminal) {
    d.navActive = 0;
    g_navLatch = false;
    g_navSeenMs = 0;
    g_routeTotalM = -1;
    g_routeTrafficN = 0;
    g_navOverspeed = CruiseOverspeed{};
    g_pageSlot = 0u;
    g_wasDataActive = false;
    g_cruisePage = false;
    g_roadPage = false;
    uiSetEndArrival(g_routeEnd.notice == NavEndNotice::Arrived);
    uiForceRedraw();
    Serial.printf("[NAV] terminal=%s start_ms=%lu hold_ms=%lu\n",
                  g_routeEnd.notice == NavEndNotice::Arrived ? "arrived" : "stopped",
                  (unsigned long)now, (unsigned long)NavigationEndPolicy::noticeMs);
  } else if (d.navActive) {
    g_navLatch = true;
    g_navLatchMs = now;
  } else if (g_navLatch && (uint32_t)(now - g_navLatchMs) <= 30000u) {
    d.navActive = 1;
  } else {
    g_navLatch = false;
    g_routeTotalM = -1;
    g_routeTrafficN = 0;
  }
  if (d.navActive) {
    if (d.totalM > 0) {
      g_routeTotalM = d.totalM;
    }
    if (d.distM > 0 && d.distM > g_routeTotalM) {
      g_routeTotalM = d.distM;
    }
    d.totalM = g_routeTotalM;
    if (d.trafficN > 0) {
      g_routeTrafficN = d.trafficN;
      memcpy(g_routeTraffic, d.traffic, d.trafficN);
    } else if (g_routeTrafficN > 0) {
      d.trafficN = g_routeTrafficN;
      memcpy(d.traffic, g_routeTraffic, g_routeTrafficN);
    }
  } else {
    d.totalM = -1;
    d.trafficN = 0;
  }
  g_nav = d;
  g_nav.valid = true;
  g_lastMsgMs = now;
}

// ---------------------------------------------------------------------------
// 按键 / 触摸 / 亮度
// ---------------------------------------------------------------------------
static CruiseButton g_cruiseButton;
static bool     g_screenOff = false;
static uint32_t g_lastStandbyMs = 0;
static bool     g_freezeUi  = false;
static double   g_testLat = -999.0, g_testLon = -999.0, g_testHdg = 0.0;
static int32_t  g_testOverSpdTenths = -1;
static int32_t  g_testOverLimKph    = -1;
static uint32_t g_testOverUntilMs   = 0;

static void setBrightness(uint8_t v) {
  if (v < 15) v = 15;
  if (v > 100) v = 100;
  g_bright = v;
  if (!g_screenOff) backlightSet(g_bright);
  Serial.printf("[UI] brightness %u%%\n", g_bright);
}

static void setScreenOff(bool off) {
  g_screenOff = off;
  backlightSet(off ? 0 : g_bright);
  if (!off) {
    // 亮屏后从唤醒完成时刻重新计时 30 分钟，防止同帧或后续立即再次熄屏
    g_lastStandbyMs = millis();
  }
  Serial.printf("[UI] screen %s\n", off ? "off" : "on");
}

static char g_bootDiag[28] = "";
const char* bootDiagText() { return g_bootDiag; }

static void initBootDiag() {
  const esp_reset_reason_t r = esp_reset_reason();
  const char* tag = "";
  switch (r) {
    case ESP_RST_BROWNOUT:  tag = "掉电BROWNOUT"; break;
    case ESP_RST_PANIC:     tag = "崩溃PANIC"; break;
    case ESP_RST_TASK_WDT:  tag = "卡死WDT"; break;
    case ESP_RST_INT_WDT:   tag = "中断WDT"; break;
    case ESP_RST_WDT:       tag = "看门狗"; break;
    case ESP_RST_POWERON:   tag = "断电重启"; break;
    default: break;
  }
  Preferences p;
  p.begin("diag", false);
  uint32_t n = p.getUInt("n", 0) + 1;
  p.putUInt("n", n);
  p.putUInt("last", (uint32_t)r);
  p.end();
  if (tag[0]) snprintf(g_bootDiag, sizeof(g_bootDiag), "%s #%lu", tag, (unsigned long)n);
  else g_bootDiag[0] = 0;
}

static const char* resetReasonStr() {
  switch (esp_reset_reason()) {
    case ESP_RST_POWERON:   return "POWERON(上电/断电恢复)";
    case ESP_RST_DEEPSLEEP: return "DEEPSLEEP(此前是软件关机)";
    case ESP_RST_BROWNOUT:  return "BROWNOUT(电压跌落!)";
    case ESP_RST_PANIC:     return "PANIC(固件崩溃!)";
    case ESP_RST_TASK_WDT:  return "TASK_WDT(任务卡死!)";
    case ESP_RST_INT_WDT:   return "INT_WDT(中断卡死!)";
    case ESP_RST_WDT:       return "WDT(看门狗)";
    case ESP_RST_SW:        return "SW(软件重启)";
    case ESP_RST_EXT:       return "EXT(外部复位)";
    default:                return "USB/其它";
  }
}

// ---------------------------------------------------------------------------
// AXP2101 (0x34) 电源键 3 秒彻底断电 + 底部红电源标 + 16px 亮浓黄粗弧
//   * 绝不修改任何 DCDC / LDO 电压或充电配置，仅使用 0x03/0x10/0x22/0x27/0x41/0x49
// ---------------------------------------------------------------------------
static constexpr uint8_t kAxpAddr       = 0x34;
static constexpr uint8_t kAxpRegStatus1 = 0x00;
static constexpr uint8_t kAxpRegIcType  = 0x03;
static constexpr uint8_t kAxpRegCommon  = 0x10;
static constexpr uint8_t kAxpRegPwrOff  = 0x22;
static constexpr uint8_t kAxpRegKeyLvl  = 0x27;
static constexpr uint8_t kAxpRegIntEn2  = 0x41;
static constexpr uint8_t kAxpRegIntSts2 = 0x49;

static constexpr uint16_t kPwrArcColor  = rgb565(0xFF, 0xC4, 0x00); // 亮浓黄 #FFC400 (0xFE20)
static constexpr uint16_t kPwrIconRed   = rgb565(0xFF, 0x2A, 0x40); // 纯红电源标 #FF2A40
static constexpr float    kPwrArcR      = 221.0f;                   // 466x466 物理半径
static constexpr int16_t  kPwrArcBallR  = 8;                        // 线宽 16~17px
static constexpr int16_t  kPwrIconCx    = PANEL_CX;                 // 233
static constexpr int16_t  kPwrIconCy    = 445;                      // 底部正中 6 点钟缺口
static constexpr float    kPwrIconR     = 15.0f;                    // 外径 ~35px (无外细红圈)
static constexpr int16_t  kPwrIconBallR = 2;                        // 线宽 ~5px
// 弧端圆头中心离 6 点钟角偏移: asin((17.4 + 17.0 + 8.0) / 221.0) = 11.06° -> 左右净留白精确 17px
static constexpr float    kPwrHalfGapDeg   = 11.1f;
static constexpr float    kPwrStartDeg     = 90.0f + kPwrHalfGapDeg;
static constexpr float    kPwrFullSweepDeg = 360.0f - 2.0f * kPwrHalfGapDeg;
static constexpr int      kPwrTotalSteps   = 676; // 每步 ~0.5°

static bool        g_pmuOk = false;
static PwrKeyState g_pwrKey;
static uint32_t    g_lastPmuPollMs = 0;
static int         g_pwrArcStepsDrawn = 0;
static bool        g_pwrIconDrawn = false;

static bool axpReadReg(uint8_t reg, uint8_t& out) {
  Wire.beginTransmission(kAxpAddr);
  Wire.write(reg);
  if (Wire.endTransmission(false) != 0) return false;
  if (Wire.requestFrom((int)kAxpAddr, 1) != 1) return false;
  out = Wire.read();
  return true;
}

static bool axpWriteReg(uint8_t reg, uint8_t val) {
  Wire.beginTransmission(kAxpAddr);
  Wire.write(reg);
  Wire.write(val);
  return Wire.endTransmission(true) == 0;
}

static void pmuBegin() {
  uint8_t id = 0;
  if (!axpReadReg(kAxpRegIcType, id) || id != 0x4A) {
    Serial.printf("[PMU] AXP2101 not found @0x%02X (id=0x%02X)\n", kAxpAddr, id);
    g_pmuOk = false;
    return;
  }
  uint8_t reg22 = 0, reg27 = 0, reg41 = 0;
  axpReadReg(kAxpRegPwrOff, reg22);
  axpReadReg(kAxpRegKeyLvl, reg27);
  axpReadReg(kAxpRegIntEn2, reg41);

  // REG 0x27: IRQLEVEL[5:4]=2 (2.0s 硬件长按确认), OFFLEVEL[3:2]=1 (6s 死机兜底硬关), 保留 ONLEVEL[1:0]
  const uint8_t newReg27 = (uint8_t)((reg27 & 0xC3u) | (0x02u << 4) | (0x01u << 2));
  axpWriteReg(kAxpRegKeyLvl, newReg27);
  // REG 0x22: 确保长按关机使能且为关机(非重启), 仅改 bit1=1, bit0=0, 保留其余位
  const uint8_t newReg22 = (uint8_t)((reg22 | 0x02u) & ~0x01u);
  if (newReg22 != reg22) axpWriteReg(kAxpRegPwrOff, newReg22);
  // REG 0x41: 使能 PWR 键按下/松手/长按/短按 4 位中断状态标志 (保留高 4 位)
  axpWriteReg(kAxpRegIntEn2, (uint8_t)(reg41 | AXP2101_IRQ2_PKEY_MASK));
  // REG 0x49: 清掉开机阶段残留按键边沿标志
  axpWriteReg(kAxpRegIntSts2, AXP2101_IRQ2_PKEY_MASK);

  uint8_t chk27 = 0;
  axpReadReg(kAxpRegKeyLvl, chk27);
  g_pmuOk = true;
  Serial.printf("[PMU] AXP2101 ready id=0x%02X reg22=0x%02X->0x%02X reg27=0x%02X->0x%02X (PWR 3s off)\n",
                id, reg22, newReg22, reg27, chk27);
}

static void drawBottomRedPowerIcon() {
  // 纯红电源标 (⏻)，无外圈细红线，底部正中 (233, 445)，外径 ~35px
  for (int deg = -52; deg <= 232; deg += 3) {
    const float rad = (float)deg * 0.0174532925f;
    const int16_t x = (int16_t)(kPwrIconCx + cosf(rad) * kPwrIconR + 0.5f);
    const int16_t y = (int16_t)(kPwrIconCy + sinf(rad) * kPwrIconR + 0.5f);
    gfx->rawFillCircle(x, y, kPwrIconBallR, kPwrIconRed);
  }
  for (int16_t y = (int16_t)(kPwrIconCy - 19); y <= (int16_t)(kPwrIconCy - 2); ++y) {
    gfx->rawFillCircle(kPwrIconCx, y, kPwrIconBallR, kPwrIconRed);
  }
}

static void drawPwrHoldArc(uint16_t permille) {
  if (permille > 1000u) permille = 1000u;
  const int targetSteps = (int)(((uint32_t)permille * (uint32_t)kPwrTotalSteps) / 1000u);
  bool changed = false;
  if (!g_pwrIconDrawn) {
    gfx->syncBackToFront();
    gfx->setOverspeedEdge(0);
    drawBottomRedPowerIcon();
    g_pwrIconDrawn = true;
    changed = true;
  }
  if (targetSteps > g_pwrArcStepsDrawn) {
    for (int s = g_pwrArcStepsDrawn; s <= targetSteps; ++s) {
      const float deg = kPwrStartDeg + (kPwrFullSweepDeg * (float)s) / (float)kPwrTotalSteps;
      const float rad = deg * 0.0174532925f;
      const int16_t x = (int16_t)(PANEL_CX + cosf(rad) * kPwrArcR + 0.5f);
      const int16_t y = (int16_t)(PANEL_CY + sinf(rad) * kPwrArcR + 0.5f);
      gfx->rawFillCircle(x, y, kPwrArcBallR, kPwrArcColor);
    }
    g_pwrArcStepsDrawn = targetSteps;
    changed = true;
  }
  if (changed) gfx->flush();
}

static void doPmuPowerOff(bool waitKeyRelease = true) {
  Serial.printf("[PMU] shutting down AXP2101 (waitKeyRelease=%d)\n", (int)waitKeyRelease);
  if (g_screenOff) {
    setScreenOff(false);
  }
  gfx->setOverspeedEdge(0);
  gfx->fillScreen(0x0000);
  g_pwrArcStepsDrawn = 0;
  g_pwrIconDrawn = false;
  drawPwrHoldArc(1000u);
  naviDrawTextCenter("关机中", SCREEN_CX, 160, 32, kPwrArcColor, 0x0000);
  gfx->flush();
  Serial.flush();

  // 短暂展示满圈“关机中”(350ms)，随后立刻熄灭 AMOLED
  const uint32_t tSplash = millis();
  while ((uint32_t)(millis() - tSplash) < 350u) {
    esp_task_wdt_reset();
    delay(20);
  }
  backlightSet(0);
  panelDisplayOff();
  Serial.flush();

  // 物理电源键触发时等待用户抬手 (PKEY_POSITIVE，最长 1.5s)，BLE 远程关机无需等待
  if (g_pmuOk) {
    if (waitKeyRelease) {
      const uint32_t tWait = millis();
      while ((uint32_t)(millis() - tWait) < 1500u) {
        esp_task_wdt_reset();
        uint8_t sts = 0;
        if (axpReadReg(kAxpRegIntSts2, sts)) {
          if (sts & AXP2101_IRQ2_PKEY_MASK) {
            axpWriteReg(kAxpRegIntSts2, (uint8_t)(sts & AXP2101_IRQ2_PKEY_MASK));
          }
          if (sts & AXP2101_IRQ2_PKEY_POS) break;
        }
        delay(20);
      }
    }
    // 写入 AXP2101 REG 0x10 bit 0 = 1，彻底切断全部 DCDC/LDO 供电轨
    uint8_t cfg10 = 0;
    if (axpReadReg(kAxpRegCommon, cfg10)) {
      axpWriteReg(kAxpRegCommon, (uint8_t)(cfg10 | 0x01u));
    }
    delay(300);
  }
  // 兜底：若接 USB 外部供电仍保持存活，转入深睡保持熄屏
  Serial.println("[PMU] still powered (USB/VBUS) -> entering deep sleep");
  Serial.flush();
  esp_sleep_enable_ext0_wakeup((gpio_num_t)PIN_BTN_BOOT, 0);
  esp_deep_sleep_start();
}

static void pollPwrButton(uint32_t now) {
  if (!g_pmuOk) return;
  if ((uint32_t)(now - g_lastPmuPollMs) < 20u) return;
  g_lastPmuPollMs = now;

  uint8_t sts = 0;
  if (!axpReadReg(kAxpRegIntSts2, sts)) return;
  const uint8_t pkeyFlags = (uint8_t)(sts & AXP2101_IRQ2_PKEY_MASK);
  if (pkeyFlags != 0u) {
    axpWriteReg(kAxpRegIntSts2, pkeyFlags);
    g_lastStandbyMs = millis();
  }

  const PwrKeyAction act = pwrKeyStep(g_pwrKey, pkeyFlags, now);
  if (g_pwrKey.holding || g_pwrKey.arcActive) {
    g_lastStandbyMs = millis();
  }
  if (act == PwrKeyAction::DrawArc) {
    if (g_screenOff) {
      setScreenOff(false);
    }
    drawPwrHoldArc(pwrKeyProgressPermille(g_pwrKey, now));
  } else if (act == PwrKeyAction::CancelArc) {
    g_pwrArcStepsDrawn = 0;
    g_pwrIconDrawn = false;
    Serial.println("[PMU] PWR hold cancelled before 3s");
    uiForceRedraw();
  } else if (act == PwrKeyAction::ShortWake) {
    if (g_screenOff) {
      setScreenOff(false);
      uiForceRedraw();
      Serial.println("[PMU] PWR short press -> wake display");
    }
  } else if (act == PwrKeyAction::ShutdownNow) {
    g_pwrArcStepsDrawn = 0;
    g_pwrIconDrawn = false;
    doPmuPowerOff();
  }
}

static void doPowerOff() {
  Serial.println("[SYS] power off -> deep sleep (wake: BOOT)");
  gfx->setOverspeedEdge(0);
  gfx->fillScreen(0x0000);
  naviDrawTextCenter("关机中", SCREEN_W / 2, 148, 32, rgb565(0xFF, 0xC8, 0x57), 0x0000);
  naviDrawTextCenter("按住 BOOT 开机", SCREEN_W / 2, 200, 16, rgb565(0x9E, 0xB2, 0xC6), 0x0000);
  gfx->flush();
  Serial.flush();
  delay(900);
  backlightSet(0);
  panelDisplayOff();
  Serial.flush();
  esp_sleep_enable_ext0_wakeup((gpio_num_t)PIN_BTN_BOOT, 0);
  esp_deep_sleep_start();
}

static void doReboot() {
  Serial.println("[SYS] reboot ...");
  gfx->setOverspeedEdge(0);
  gfx->fillScreen(0x0000);
  naviDrawTextCenter("重启中", SCREEN_W / 2, 160, 32, rgb565(0xFF, 0xC8, 0x57), 0x0000);
  gfx->flush();
  backlightSet(100);
  Serial.flush();
  delay(400);
  ESP.restart();
}

static int g_holdDrawn = 0;

// 按住 BOOT 时的进度弧 (466 物理坐标半径 221, 顺时针)
static void drawHoldArc(uint32_t held, uint32_t total) {
  if (g_holdDrawn == 0) gfx->syncBackToFront();
  const int target = (int)(360.0f * (float)held / (float)total);
  for (int a = g_holdDrawn; a < target; ++a) {
    const float rad = (a - 90) * 3.14159265f / 180.0f;
    const int x = PANEL_CX + (int)(cosf(rad) * 221.0f);
    const int y = PANEL_CY + (int)(sinf(rad) * 221.0f);
    gfx->rawFillCircle((int16_t)x, (int16_t)y, 4, rgb565(0xFF, 0xC8, 0x57));
  }
  g_holdDrawn = target;
  if (target > 0) gfx->flush();
}

static void pollButton(uint32_t now) {
  const bool down = (digitalRead(PIN_BTN_BOOT) == LOW);
  const CruiseButtonEvent event = cruiseButtonUpdate(g_cruiseButton, down, now);
  if (event != CruiseButtonEvent::None) {
    g_lastStandbyMs = now;
  }
  if (event == CruiseButtonEvent::Pressed) {
    g_holdDrawn = 0;
    if (g_screenOff) {
      g_cruiseButton.consumed = true;
      setScreenOff(false);
      uiForceRedraw();
      Serial.println("[BTN] BOOT press -> wake display");
      return;
    }
  }
  if (g_cruiseButton.armed && g_cruiseButton.stableDown && down && !g_cruiseButton.consumed) {
    const uint32_t held = (uint32_t)(now - g_cruiseButton.pressedAtMs);
    if (kPowerOff && held >= 600 && held < 3000) drawHoldArc(held, 3000);
  }
  if (event == CruiseButtonEvent::LongHold) {
    Serial.println(kPowerOff ? "[BTN] BOOT long press 3s -> power off" : "[BTN] BOOT long press ignored (power off disabled)");
    if (kPowerOff) doPowerOff();
    return;
  }
  if (event == CruiseButtonEvent::ShortRelease) {
    if (g_screenOff) {
      setScreenOff(false);
      uiForceRedraw();
    } else {
      setPageSlot((uint8_t)((g_pageSlot + 1u) % kPageSlotCount), "boot");
    }
  }
}

static void handleTouch() {
  TouchEvent ev;
  if (!touchPoll(ev)) return;
  g_lastStandbyMs = millis();

  if (g_screenOff) {
    setScreenOff(false);
    uiForceRedraw();
    return;
  }
  if (ev.pinchStart) {
    if (kRoadmap && g_roadPage) {
      g_pinchActive = true;
      g_pinchBaseZoom = g_zoomX100;
      g_zoomChangedMs = millis();
      g_roadDirty = true;
    }
    return;
  }
  if (ev.pinchEnd) {
    if (kRoadmap && g_roadPage) {
      if (ev.pinchScaleX100 > 0u) {
        int nextZ = (int)((float)g_pinchBaseZoom * (float)ev.pinchScaleX100 / 100.0f + 0.5f);
        if (nextZ < 40) nextZ = 40;
        if (nextZ > 260) nextZ = 260;
        g_zoomX100 = (uint16_t)nextZ;
      }
      g_pinchActive = false;
      g_zoomChangedMs = millis();
      g_zoomSyncTarget = g_zoomX100;
      g_zoomSyncWaitUntilMs = g_zoomChangedMs + 900u;
      g_roadDirty = true;
      notifyZoomToPhone(true);
      Serial.printf("[UI] pinch zoom -> %u%%\n", (unsigned)g_zoomX100);
    }
    return;
  }
  if (ev.pinchScaleX100 > 0u) {
    if (kRoadmap && g_roadPage && g_pinchActive) {
      int nextZ = (int)((float)g_pinchBaseZoom * (float)ev.pinchScaleX100 / 100.0f + 0.5f);
      if (nextZ < 40) nextZ = 40;
      if (nextZ > 260) nextZ = 260;
      if (abs(nextZ - (int)g_zoomX100) >= 2) {
        g_zoomX100 = (uint16_t)nextZ;
        g_zoomChangedMs = millis();
        g_roadDirty = true;
      }
    }
    return;
  }
  if (ev.doubleTap && kRoadmap && g_roadPage && g_zoomX100 != 100u) {
    g_pinchActive = false;
    g_zoomX100 = 100u;
    g_zoomChangedMs = millis();
    g_zoomSyncTarget = 100u;
    g_zoomSyncWaitUntilMs = g_zoomChangedMs + 900u;
    g_roadDirty = true;
    notifyZoomToPhone(true);
    Serial.println("[UI] double-tap zoom reset -> 100%");
    return;
  }
  if (ev.longPress) {
    uiToggleTheme();
    g_roadDirty = true;
    uiForceRedraw();
    Serial.printf("[UI] theme -> %s\n", uiIsDark() ? "dark" : "light");
  } else if (ev.tap) {
    // 忽略短按防骑行误触
  } else if (ev.swipeUp) {
    const int nextBr = (int)g_bright + 20;
    setBrightness((uint8_t)(nextBr > 100 ? 100 : nextBr));
  } else if (ev.swipeDown) {
    const int nextBr = (int)g_bright - 20;
    setBrightness((uint8_t)(nextBr < 15 ? 15 : nextBr));
  } else if (ev.swipeLeft || ev.swipeRight) {
    const uint8_t nextSlot = ev.swipeLeft
        ? (uint8_t)((g_pageSlot + 1u) % kPageSlotCount)
        : (uint8_t)((g_pageSlot + kPageSlotCount - 1u) % kPageSlotCount);
    setPageSlot(nextSlot, ev.swipeLeft ? "swipe-left" : "swipe-right");
  }
}

static void handleSerialCmd() {
  static char buf[48];
  static uint8_t n = 0;
  while (Serial.available()) {
    const int c = Serial.read();
    if (c == 13 || c == 10) {
      if (n == 0) continue;
      buf[n] = 0;
      n = 0;
      if (!strcmp(buf, "home")) {
        g_freezeUi = false; g_routeEnd.notice = NavEndNotice::None; g_nav.arrived = false;
        setPageSlot(0u, "cmd");
      } else if (!strcmp(buf, "road")) {
        g_freezeUi = false; g_routeEnd.notice = NavEndNotice::None; g_nav.arrived = false;
        setPageSlot(1u, "cmd");
      } else if (!strcmp(buf, "nav") || !strcmp(buf, "classic")) {
        g_freezeUi = false; g_routeEnd.notice = NavEndNotice::None; g_nav.arrived = false;
        setPageSlot(2u, "cmd");
      } else if (!strcmp(buf, "cruise")) {
        g_freezeUi = false; g_routeEnd.notice = NavEndNotice::None; g_nav.arrived = false;
        setPageSlot(3u, "cmd");
      } else if (!strcmp(buf, "boot")) {
        g_freezeUi = false; g_routeEnd.notice = NavEndNotice::None;
        setPageSlot((uint8_t)((g_pageSlot + 1u) % kPageSlotCount), "cmd-boot");
      } else if (!strcmp(buf, "map")) {
        int c0 = 0, r0 = 0;
        const bool ok = mapGeoTile(g_nav.lat, g_nav.lon, &c0, &r0);
        size_t nseg = 0;
        const MapSeg* sg = ok ? mapTile(c0, r0, &nseg) : nullptr;
        Serial.printf("[CMD] tile(%d,%d) n=%u ptr=%p\n", c0, r0, (unsigned)nseg, (const void*)sg);
        if (sg && nseg) {
          for (size_t k = 0; k < nseg && k < 3; ++k)
            Serial.printf("  seg%u: (%d,%d)-(%d,%d)\n", (unsigned)k, sg[k].x1, sg[k].y1, sg[k].x2, sg[k].y2);
        }
        Serial.printf("[CMD] map=%s tiles=%lu pos=%.6f,%.6f hdg=%.1f tile=%s(%d,%d) roadDist=%.1fm\n",
                      mapStatus(), (unsigned long)mapTileCount(), g_nav.lat, g_nav.lon, g_nav.hdg,
                      ok ? "in" : "out", c0, r0, mapNearestRoadDistance(g_nav.lat, g_nav.lon));
      } else if (!strcmp(buf, "sd") || !strcmp(buf, "sdls")) {
        const bool ok = mapSdRemount();
        Serial.printf("[SD] remount=%d\n", ok);
        mapSdList(Serial);
      } else if (!strcmp(buf, "dbg")) {
        int dc = 0, dr = 0;
        if (mapGeoTile(g_nav.lat, g_nav.lon, &dc, &dr)) mapDebugTile(dc, dr);
        else Serial.println("[DBG] pos out of map");
      } else if (!strcmp(buf, "glyph")) {
        g_freezeUi = true;
        gfx->setOverspeedEdge(0);
        gfx->fillScreen(0x0000);
        naviDrawTextCenter("关机中", SCREEN_CX, 46, 32, rgb565(0xFF, 0xC8, 0x57), 0x0000);
        naviDrawTextCenter("按住 BOOT 开机", SCREEN_CX, 116, 20, rgb565(0x9E, 0xB2, 0xC6), 0x0000);
        naviDrawTextCenter("重启中", SCREEN_CX, 176, 32, rgb565(0xFF, 0xC8, 0x57), 0x0000);
        naviDrawTextCenter("等待定位", SCREEN_CX, 240, 20, rgb565(0xFF, 0xFF, 0xFF), 0x0000);
        naviDrawTextCenter("超出地图范围", SCREEN_CX, 286, 20, rgb565(0xFF, 0xFF, 0xFF), 0x0000);
        gfx->flush();
        Serial.println("[CMD] glyph test (dump 取图, nav 恢复)");
      } else if (!strcmp(buf, "pmu")) {
        uint8_t id = 0, st1 = 0, r22 = 0, r27 = 0, r41 = 0, r49 = 0;
        const bool ok = axpReadReg(kAxpRegIcType, id) && axpReadReg(kAxpRegStatus1, st1) &&
                        axpReadReg(kAxpRegPwrOff, r22) && axpReadReg(kAxpRegKeyLvl, r27) &&
                        axpReadReg(kAxpRegIntEn2, r41) && axpReadReg(kAxpRegIntSts2, r49);
        Serial.printf("[PMU] ok=%d id=0x%02X st1=0x%02X(vbus=%d) r22=0x%02X r27=0x%02X r41=0x%02X r49=0x%02X\n",
                      (int)ok, id, st1, (int)((st1 >> 5) & 1), r22, r27, r41, r49);
      } else if (!strcmp(buf, "off") || !strcmp(buf, "poweroff")) {
        if (g_pmuOk) doPmuPowerOff();
        else doPowerOff();
      } else if (!strcmp(buf, "endtest")) {
        g_routeEnd.finish(NavEndNotice::Stopped, millis(), 0);
        g_nav.navActive = false;
        g_navSeenMs = 0;
        g_navLatch = false;
        g_routeTotalM = -1;
        g_routeTrafficN = 0;
        g_navOverspeed = CruiseOverspeed{};
        uiSetEndArrival(false);
        uiForceRedraw();
        Serial.println("[CMD] endtest: 导航结束页 3 秒");
      } else if (!strcmp(buf, "wdt")) {
        Serial.println("[WDT] 故意阻塞 15 秒, 应被看门狗在 10 秒时重启");
        delay(15000);
        Serial.println("[WDT] 没被重启 —— 看门狗未生效!");
      } else if (!strcmp(buf, "reboot")) {
        doReboot();
      } else if (!strcmp(buf, "dump")) {
        gfx->waitFlushDone();
        Serial.setTxTimeoutMs(5000);
        const uint8_t* fb = (const uint8_t*)gfx->frontBuffer();
        const size_t total = (size_t)PANEL_W * PANEL_H * 2;
        Serial.write((const uint8_t*)"FB565", 5);
        for (size_t off = 0; off < total; off += 4096) {
          const size_t chunk = (total - off) > 4096 ? 4096 : (total - off);
          Serial.write(fb + off, chunk);
          Serial.flush();
        }
        Serial.setTxTimeoutMs(0);
        Serial.println();
      } else if (!strcmp(buf, "dark")) {
        uiSetDark(true); g_roadDirty = true; uiForceRedraw();
        Serial.println("[CMD] theme -> dark");
      } else if (!strcmp(buf, "light")) {
        uiSetDark(false); g_roadDirty = true; uiForceRedraw();
        Serial.println("[CMD] theme -> light");
      } else if (!strncmp(buf, "bright ", 7)) {
        const int br = atoi(buf + 7);
        if (br >= 15 && br <= 100) setBrightness((uint8_t)br);
      } else if (!strncmp(buf, "zoom ", 5)) {
        int z = atoi(buf + 5);
        if (z < 40) z = 40;
        if (z > 260) z = 260;
        g_pinchActive = false;
        g_zoomX100 = (uint16_t)z;
        g_zoomChangedMs = millis();
        g_zoomSyncTarget = g_zoomX100;
        g_zoomSyncWaitUntilMs = g_zoomChangedMs + 900u;
        g_roadDirty = true;
        notifyZoomToPhone(true);
        Serial.printf("[CMD] zoom -> %u%%\n", (unsigned)g_zoomX100);
      } else if (!strncmp(buf, "overspeed ", 10)) {
        if (!strcmp(buf + 10, "off")) {
          g_testOverSpdTenths = -1;
          g_testOverLimKph = -1;
          g_testOverUntilMs = 0;
          g_navOverspeed = CruiseOverspeed{};
          g_cruiseOverspeed = CruiseOverspeed{};
          uiUpdateOverspeedEdgeGlow(0, true);
          g_roadDirty = true;
          uiForceRedraw();
          Serial.println("[CMD] overspeed test off");
        } else {
          float spd = 0.0f;
          int lim = 0;
          if (sscanf(buf + 10, "%f %d", &spd, &lim) == 2 && spd >= 0.0f && spd <= 200.0f && lim >= 1 && lim <= 200) {
            g_testOverSpdTenths = (int32_t)(spd * 10.0f + 0.5f);
            g_testOverLimKph = lim;
            g_testOverUntilMs = millis() + 20000u;
            g_roadDirty = true;
            uiForceRedraw();
            Serial.printf("[CMD] overspeed test spd=%.1f lim=%d (20s)\n", spd, lim);
          } else {
            Serial.println("[CMD] usage: overspeed <spd> <lim> | overspeed off");
          }
        }
      } else if (!strncmp(buf, "pos ", 4)) {
        double a = 0, b = 0, h = 0;
        if (sscanf(buf + 4, "%lf %lf %lf", &a, &b, &h) >= 2) {
          g_testLat = a; g_testLon = b; g_testHdg = h;
          g_nav.lat = a; g_nav.lon = b; g_nav.hdg = h;
          g_nav.valid = true; g_nav.navActive = 1;
          g_roadDirty = true; uiForceRedraw();
          Serial.printf("[CMD] pos=%.6f,%.6f hdg=%.1f\n", a, b, h);
        }
      } else {
        Serial.printf("[CMD] unknown '%s' (road|nav|map)\n", buf);
      }
    } else if (n < sizeof(buf) - 1) {
      buf[n++] = (char)c;
    }
  }
}

// ---------------------------------------------------------------------------
// BLE 初始化
// ---------------------------------------------------------------------------
static void bleBegin() {
  NimBLEDevice::init(kDeviceName);
  NimBLEDevice::setMTU(kMtuTarget);
  NimBLEDevice::setPower(ESP_PWR_LVL_P9);

  NimBLEServer* server = NimBLEDevice::createServer();
  server->setCallbacks(new ServerCallbacks());

  NimBLEService* svc = server->createService(kServiceUuid);
  NimBLECharacteristic* chJson = svc->createCharacteristic(
      kJsonUuid, NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR | NIMBLE_PROPERTY::NOTIFY);
  chJson->setCallbacks(new JsonCallbacks());
  g_chJson = chJson;
  NimBLECharacteristic* chBin = svc->createCharacteristic(
      kBinUuid, NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR);
  chBin->setCallbacks(new BinCallbacks());
  svc->start();

  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  adv->addServiceUUID(NimBLEUUID((uint16_t)0xFFE0));
  adv->setName(kDeviceName);
  adv->enableScanResponse(true);
  adv->setMinInterval(0x20);
  adv->setMaxInterval(0x30);
  adv->setPreferredParams(0x0C, 0x18);
  const bool started = NimBLEDevice::startAdvertising();
  delay(120);
  Serial.printf("[BLE] adv start=%d isAdvertising=%d name=%s mtu=%u addr=%s\n",
                (int)started, (int)adv->isAdvertising(), kDeviceName,
                NimBLEDevice::getMTU(), NimBLEDevice::getAddress().toString().c_str());
}

// ---------------------------------------------------------------------------
// setup / loop
// ---------------------------------------------------------------------------
static uint32_t g_lastUiMs = 0;
static constexpr uint32_t kTaskWdt = 10;

void setup() {
  Serial.begin(115200);
  {
    esp_task_wdt_config_t twdt = {};
    twdt.timeout_ms = kTaskWdt * 1000;
    twdt.idle_core_mask = 0;
    twdt.trigger_panic = true;
    if (esp_task_wdt_init(&twdt) != ESP_OK) {
      esp_task_wdt_reconfigure(&twdt);
    }
    esp_task_wdt_add(NULL);
  }
  Serial.setTxTimeoutMs(50);
  delay(200);
  Serial.println();
  Serial.printf("==== Navigation receiver v%s (ESP32-S3 1.75\" 466x466 AMOLED) ====\n",
                kFwVersion);
  Serial.printf("[SYS] reset reason: %s\n", resetReasonStr());
  Serial.printf("chip=%s cores=%d psram=%u flash=%luMB\n",
                ESP.getChipModel(), ESP.getChipCores(),
                (unsigned)ESP.getPsramSize(),
                (unsigned long)(ESP.getFlashChipSize() / (1024 * 1024)));

  pinMode(PIN_BTN_BOOT, INPUT_PULLUP);

  displayBegin();
  uiBegin();
  // BLE LiveMap 路网页通过手机推送矢量帧，启动阶段不挂载 SD 卡以保持零阻塞开机。
  touchBegin();
  pmuBegin();
  navDataReset(g_nav);

  // 启动画面
  gfx->fillScreen(P.bg);
  naviDrawTextCenter("Navigation", SCREEN_CX, 114, 40, P.text, P.bg);
  naviDrawTextCenter("等待手机连接", SCREEN_CX, 180, 20, P.muted, P.bg);
  gfx->flush();
  delay(600);

  uiForceRedraw();
  uiRender(g_nav, false, UI_STANDBY);
  gfx->flush();

  bleBegin();
  Serial.setTxTimeoutMs(0); // 运行期串口非阻塞，避免未接电脑时每秒/每5秒硬卡 50ms
  g_lastUiMs = millis();
  g_lastStandbyMs = millis();
}

void loop() {
  esp_task_wdt_reset();
  uint32_t now = millis();

  // 1) 消费接收队列
  static char local[JSON_RX_BYTES];
  for (uint8_t i = 0; i < JSON_RX_SLOTS - 1; ++i) {
    portENTER_CRITICAL(&g_rxMux);
    uint32_t receivedMs;
    const bool ready = jsonRxPop(&g_jsonRx, local, &receivedMs);
    portEXIT_CRITICAL(&g_rxMux);
    if (!ready) break;
    processJson(local, receivedMs);
  }
  for (;;) {
    uint16_t len = 0;
    portENTER_CRITICAL(&g_rxMux);
    if (g_binTail == g_binHead) {
      portEXIT_CRITICAL(&g_rxMux);
      break;
    }
    len = g_binQLen[g_binTail];
    memcpy(g_binTmp, g_binQ[g_binTail], len);
    g_binTail = (uint8_t)((g_binTail + 1) % kBinSlots);
    portEXIT_CRITICAL(&g_rxMux);
    if (len >= 24 && g_binTmp[0] == 0x4E && g_binTmp[1] == 0x42 &&
        g_binTmp[2] == 2 && g_binTmp[3] == 2) {
      const uint32_t pktNow = millis();
      const uint16_t rawPktZoom = (uint16_t)((uint16_t)g_binTmp[8] | ((uint16_t)g_binTmp[9] << 8));
      const uint16_t normPktZoom = (rawPktZoom >= 30u && rawPktZoom <= 300u) ? rawPktZoom : 100u;
      const bool waitingZoomSync = (g_zoomSyncTarget >= 40u) &&
                                   ((int32_t)(g_zoomSyncWaitUntilMs - pktNow) > 0);
      if (g_pinchActive) {
        if (g_liveMap.valid) g_liveMap.updatedMs = pktNow;
      } else if (waitingZoomSync && normPktZoom != g_zoomSyncTarget) {
        if (g_liveMap.valid) g_liveMap.updatedMs = pktNow;
      } else {
        if (waitingZoomSync && normPktZoom == g_zoomSyncTarget) {
          g_zoomSyncTarget = 0u;
        }
        if (liveMapFeedPacket(g_liveMap, g_binTmp, len, pktNow)) {
          g_roadDirty = true;
        }
      }
    } else {
      if (naviBitmapFeed(g_binTmp, len) && len >= 5 &&
          (g_binTmp[4] == 1 || g_binTmp[4] == 2 || g_binTmp[4] == 4)) {
        g_roadDirty = true;
      }
    }
  }

  // 2) 交互
  if (g_remotePowerOffReq) {
    g_remotePowerOffReq = false;
    delay(80); // let BLE {"power_off":1} notify flush over the air
    doPmuPowerOff(false);
  }
  pollPwrButton(now);
  pollButton(now);
  handleTouch();
  handleSerialCmd();

  now = millis();

  // 3) 链路/页面状态
  g_nav.pilotLight = g_pilotLight;
  g_nav.osmSignal = g_osmSignal;
  const bool pilotActive = pilotTrafficLightSeconds(g_pilotLight, now) >= 0;
  const bool dataActive = navigationDataActive(g_nav.valid, g_nav.navActive,
                                               g_lastMsgMs, now, kNavTimeoutMs);
  g_nav.cruiseSpeed = g_cruiseSpeed;
  g_nav.cruiseLimit = g_cruiseLimit;
  g_nav.cruiseCamera = g_cruiseCamera;
  if (g_testOverUntilMs != 0u && (int32_t)(g_testOverUntilMs - now) > 0 &&
      g_testOverSpdTenths >= 0 && g_testOverLimKph > 0) {
    cruiseReceive(g_nav.cruiseSpeed, g_testOverSpdTenths, 2000, now, 2000, 3000, true);
    cruiseReceive(g_nav.cruiseLimit, g_testOverLimKph, 2000, now, 200, 5000, false);
    if (dataActive) {
      g_nav.spd = (float)g_testOverSpdTenths * 0.1f;
      g_nav.spdLimit = (int16_t)g_testOverLimKph;
    }
  } else if (g_testOverUntilMs != 0u) {
    g_testOverSpdTenths = -1;
    g_testOverLimKph = -1;
    g_testOverUntilMs = 0;
  }
  // 导航态下若手机未单独下发 cr_spd / cr_lim，用当前新鲜导航车速与限速同步供巡航页与超速红圈无缝使用
  if (cruiseValue(g_nav.cruiseSpeed, now) < 0 && dataActive && g_nav.spd >= 0.0f && g_nav.spd <= 200.0f) {
    cruiseReceive(g_nav.cruiseSpeed, (int32_t)(g_nav.spd * 10.0f + 0.5f), 1500, now, 2000, 3000, true);
  }
  if (cruiseValue(g_nav.cruiseLimit, now) < 0 && dataActive && g_nav.spdLimit >= 1 && g_nav.spdLimit <= 200) {
    cruiseReceive(g_nav.cruiseLimit, (int32_t)g_nav.spdLimit, 1500, now, 200, 5000, false);
  }
  const int32_t liveMapSpdTenths =
      (liveMapIsFresh(g_liveMap, now) && g_liveMap.speedTenths <= 2000u)
          ? (int32_t)g_liveMap.speedTenths : -1;
  int32_t crSpdVal = cruiseValue(g_nav.cruiseSpeed, now);
  if (crSpdVal < 0 && g_nav.valid && (uint32_t)(now - g_lastMsgMs) < 5000u &&
      g_nav.spd >= 0.0f && g_nav.spd <= 200.0f) {
    crSpdVal = (int32_t)(g_nav.spd * 10.0f + 0.5f);
  }
  if (crSpdVal < 0 && liveMapSpdTenths >= 0) {
    crSpdVal = liveMapSpdTenths;
  }
  const int32_t crLimVal = cruiseValue(g_nav.cruiseLimit, now);
  g_nav.cruiseOverspeed = cruiseUpdateOverspeed(g_cruiseOverspeed, crSpdVal, crLimVal, now);
  g_nav.cruiseOverspeedLevel = cruiseOverspeedTargetIntensity(crSpdVal, crLimVal);
  int32_t navSpdTenths = (dataActive && g_nav.spd >= 0.0f && g_nav.spd <= 200.0f)
      ? (int32_t)(g_nav.spd * 10.0f + 0.5f) : -1;
  if (navSpdTenths < 0 && dataActive && crSpdVal >= 0) {
    navSpdTenths = crSpdVal;
  }
  if (navSpdTenths < 0 && dataActive && liveMapSpdTenths >= 0) {
    navSpdTenths = liveMapSpdTenths;
  }
  const int32_t navLimitKph = dataActive ? effectiveNavSpeedLimit(g_nav.spdLimit, g_nav.cruiseLimit, now) : -1;
  g_nav.navOverspeed = cruiseUpdateOverspeed(g_navOverspeed, navSpdTenths, navLimitKph, now);
  g_nav.navOverspeedLevel = cruiseOverspeedTargetIntensity(navSpdTenths, navLimitKph);
  const bool connected = (g_connHandle != kNoConnection) || dataActive;

  static bool s_wasConnected = false;
  if (connected) {
    s_wasConnected = true;
  } else if (s_wasConnected) {
    s_wasConnected = false;
    Serial.println("[BLE] link lost -> 保留上一帧30s");
    g_nav.amapConnected = false;
    uiForceRedraw();
  }

  // 收到导航信号（上升沿）直接自动跳入目标导航页（App 所选路网导航页或经典版）
  if (dataActive && !g_wasDataActive) {
    g_wasDataActive = true;
    const uint8_t targetNavSlot = g_hasRemoteNavStyle
        ? g_navStyle
        : (liveMapIsFresh(g_liveMap, now) ? 1u : 2u);
    if (g_pageSlot != targetNavSlot) {
      setPageSlot(targetNavSlot, "nav-signal");
    }
  } else if (!dataActive && g_wasDataActive) {
    g_wasDataActive = false;
    g_nav.navActive = 0;
    g_nav.act = -1;
  }

  if (dataActive) { g_lastStandbyMs = now; g_navSeenMs = now; }
  if (pilotActive || connected) g_lastStandbyMs = now;

  if ((dataActive || pilotActive || g_routeEnd.notice != NavEndNotice::None) && g_screenOff) {
    setScreenOff(false);
    uiForceRedraw();
    Serial.println("[LCD] 收到导航数据 -> 唤醒显示");
  }
  const bool navHold = navigationHoldActive(g_navSeenMs, now, 60000u);
  if (!navHold) {
    g_routeTotalM = -1;
    g_routeTrafficN = 0;
  }

  if (g_routeEnd.returnHome(now, pilotActive, PILOT_LIGHT_MAX_TTL_MS, g_cruisePage, g_roadPage)) {
    g_pageSlot = 0u;
    g_lastStandbyMs = now;
    uiForceRedraw();
    notifyPageToPhone();
    Serial.printf("[NAV] terminal -> main elapsed_ms=%lu\n", (unsigned long)(now - g_routeEnd.endedAt));
  }
  UiPage page;
  if (g_routeEnd.notice != NavEndNotice::None) {
    page = UI_ARRIVED;
  } else {
    switch (g_pageSlot) {
      case 1u: page = kRoadmap ? UI_ROADMAP : UI_NAV; break;
      case 2u: page = UI_NAV; break;
      case 3u: page = UI_CRUISE; break;
      default:
        page = (pilotActive && !g_routeEnd.suppressPilot && !g_hasRemoteNavStyle)
            ? UI_TRAFFIC
            : UI_STANDBY;
        break;
    }
  }
  if (g_testLat > -90.0) {
    g_nav.lat = g_testLat;
    g_nav.lon = g_testLon;
    g_nav.hdg = g_testHdg;
  }

  // 4) UI 刷新 (限频；长按 PWR 画黄色关机弧期间暂停底层重绘防覆盖)
  static uint32_t s_lmDraws5s = 0;
  static uint32_t s_lmDrawUsAcc = 0;
  static uint32_t s_lmWaitUsAcc = 0;
  static uint32_t s_lmC0FlushUsAcc = 0;
  if (!g_freezeUi && !g_pwrKey.arcActive && now - g_lastUiMs >= kUiIntervalMs) {
    g_lastUiMs = now;
    if (page == UI_ROADMAP) {
      const uint8_t roadEdgeTarget = dataActive ? g_nav.navOverspeedLevel : g_nav.cruiseOverspeedLevel;
      uiUpdateOverspeedEdgeGlow(roadEdgeTarget);
      static double s_lat = -999, s_lon = -999, s_hdg = -999;
      static bool s_drawn = false;
      static bool s_lastNavActive = false;
      static int32_t s_lastAct = -1, s_lastNextM = -1, s_lastDistM = -1, s_lastTotalM = -1, s_lastTlS = -1;
      static int32_t s_lastSpdTenths = -999;
      static int32_t s_lastSpdLimit = -1;
      static bool s_lastOverAlert = false;
      static uint32_t s_lastTbarHash = 0;
      static uint8_t s_liveSeq = 0xFF;
      static uint32_t s_lastRoadDrawMs = 0;
      static bool s_zoomToastVis = false;
      static String s_lastClock;
      static int32_t s_lastOsmDist = -1;
      const bool zoomToastNow = (g_zoomChangedMs > 0u) && ((uint32_t)(now - g_zoomChangedMs) < 1800u);
      const int32_t osmDistNow = osmSignalDistance(g_nav.osmSignal, now);
      const int32_t spdTenthsNow = dataActive ? navSpdTenths : crSpdVal;
      const int32_t effLimNow = dataActive ? navLimitKph : crLimVal;
      const bool overAlertNow = dataActive
          ? (g_nav.navOverspeed || g_nav.navOverspeedLevel >= 165u)
          : (g_nav.cruiseOverspeed || g_nav.cruiseOverspeedLevel >= 165u);
      uint32_t tbarHashNow = g_nav.trafficN;
      for (uint8_t ti = 0; ti < g_nav.trafficN; ++ti) {
        tbarHashNow = tbarHashNow * 33u + g_nav.traffic[ti];
      }
      const bool moved = fabs(g_nav.lat - s_lat) > 1e-6 || fabs(g_nav.lon - s_lon) > 1e-6 ||
                         fabs(g_nav.hdg - s_hdg) > 0.5;
      const bool navChanged = (dataActive != s_lastNavActive) ||
                              (g_nav.act != s_lastAct) ||
                              (g_nav.nextM != s_lastNextM) ||
                              (g_nav.distM != s_lastDistM) ||
                              (g_nav.totalM != s_lastTotalM) ||
                              (tbarHashNow != s_lastTbarHash) ||
                              (g_nav.tlS != s_lastTlS) ||
                              (spdTenthsNow != s_lastSpdTenths) ||
                              (effLimNow != s_lastSpdLimit) ||
                              (overAlertNow != s_lastOverAlert) ||
                              (osmDistNow != s_lastOsmDist) ||
                              (g_nav.clock != s_lastClock);
      const bool liveChanged = g_liveMap.seq != s_liveSeq ||
                               (s_zoomToastVis != zoomToastNow) ||
                               liveMapMotionActive(g_liveMap, now) ||
                               (uint32_t)(now - s_lastRoadDrawMs) >= 1500u;
      if (!s_drawn || moved || navChanged || g_roadDirty || liveChanged) {
        const uint32_t t0Us = micros();
        if (!roadRenderReady() || liveMapIsFresh(g_liveMap, now)) {
          liveMapRenderDraw(g_liveMap, g_nav, connected, dataActive, now,
                            g_zoomX100, g_zoomChangedMs, g_view3dPitchDeg);
        } else {
          roadRenderDraw(g_nav.lat, g_nav.lon, g_nav.hdg, g_nav.spd, g_nav.road.c_str());
        }
        const uint32_t t1Us = micros();
        gfx->flushAsync();
        const uint32_t t2Us = micros();
        ++s_lmDraws5s;
        s_lmDrawUsAcc += (uint32_t)(t1Us - t0Us);
        s_lmWaitUsAcc += (uint32_t)(t2Us - t1Us);
        s_lmC0FlushUsAcc += gfx->lastAsyncFlushUs();
        s_lat = g_nav.lat;
        s_lon = g_nav.lon;
        s_hdg = g_nav.hdg;
        s_lastNavActive = dataActive;
        s_lastAct = g_nav.act;
        s_lastNextM = g_nav.nextM;
        s_lastDistM = g_nav.distM;
        s_lastTotalM = g_nav.totalM;
        s_lastTbarHash = tbarHashNow;
        s_lastTlS = g_nav.tlS;
        s_lastSpdTenths = spdTenthsNow;
        s_lastSpdLimit = effLimNow;
        s_lastOverAlert = overAlertNow;
        s_lastOsmDist = osmDistNow;
        s_lastClock = g_nav.clock;
        s_liveSeq = g_liveMap.seq;
        s_zoomToastVis = zoomToastNow;
        s_lastRoadDrawMs = now;
        s_drawn = true;
        g_roadDirty = false;
      } else if (gfx->isDirty()) {
        // 地图静止但超速红圈淡入/淡出/呼吸脉动中：复刷前台帧缓冲叠加红光，零地图重绘开销
        const uint32_t t1Us = micros();
        gfx->reblendFrontAsync();
        const uint32_t t2Us = micros();
        ++s_lmDraws5s;
        s_lmWaitUsAcc += (uint32_t)(t2Us - t1Us);
        s_lmC0FlushUsAcc += gfx->lastAsyncFlushUs();
      }
    } else {
      gfx->waitFlushDone();
      uiRender(g_nav, connected, page);
      gfx->flush();
    }
  }

  // 4b) 显示自检: 每 5s 打印条带/超时/渲染耗时计数
  static uint32_t s_lastStatMs = 0;
  static uint32_t s_lastBands = 0;
  if (now - s_lastStatMs >= 5000) {
    uint32_t bands = 0, timeouts = 0;
    panelStats(&bands, &timeouts);
    portENTER_CRITICAL(&g_rxMux);
    const uint32_t writes = g_ffe1Writes, dropped = g_jsonDropped;
    g_ffe1Writes = 0;
    g_jsonDropped = 0;
    const bool ble = g_connHandle != kNoConnection;
    portEXIT_CRITICAL(&g_rxMux);
    if (Serial.availableForWrite() >= 64) {
      const float avgDrawMs = s_lmDraws5s ? ((float)s_lmDrawUsAcc / (float)s_lmDraws5s / 1000.0f) : 0.0f;
      const float avgWaitMs = s_lmDraws5s ? ((float)s_lmWaitUsAcc / (float)s_lmDraws5s / 1000.0f) : 0.0f;
      const float avgC0Ms = s_lmDraws5s ? ((float)s_lmC0FlushUsAcc / (float)s_lmDraws5s / 1000.0f) : 0.0f;
      Serial.printf("[LCD] bands=%u (+%u) lm=%lu(%.1ffps draw=%.1fms wait=%.1fms c0flush=%.1fms async=%d) timeouts=%u ui=%dms frames=%lu/5s heap=%lu psram=%lu "
                    "valid=%d nav=%d data=%d hold=%d page=%d age=%lu freeze=%d lastmsg=%lu ble=%d ffe1writes=%lu hb=%lu jsondrop=%lu edge=%u\n",
                    bands, bands - s_lastBands, (unsigned long)s_lmDraws5s,
                    (float)s_lmDraws5s * 0.2f, avgDrawMs, avgWaitMs, avgC0Ms, (int)gfx->isAsyncReady(),
                    timeouts, (int)(now - g_lastUiMs),
                    (unsigned long)g_rxFrames, (unsigned long)ESP.getFreeHeap(),
                    (unsigned long)ESP.getFreePsram(), (int)g_nav.valid,
                    (int)g_nav.navActive, (int)dataActive, (int)navHold, (int)page,
                    (unsigned long)(uint32_t)(now - g_lastMsgMs), (int)g_freezeUi,
                    (unsigned long)g_lastMsgMs, (int)ble, (unsigned long)writes,
                    (unsigned long)g_rxHeartbeats, (unsigned long)dropped,
                    (unsigned)gfx->overspeedEdge());
      if (liveMapIsFresh(g_liveMap, now)) {
        const NaviBitmapArea* a2 = naviBitmapArea(2);
        const NaviBitmapArea* a4 = naviBitmapArea(4);
        uint8_t trkSegs = 0;
        for (uint8_t i = 0; i < g_liveMap.segCount; ++i) {
          if (g_liveMap.segs[i].roadClass >= 4u && g_liveMap.segs[i].roadClass <= 6u) trkSegs++;
        }
        Serial.printf("[LM] segs=%u trk=%u sigs=%u spd=%.1f hdg=%.1f ppm=%.2f z=%u/%u dark=%d nav=%d act=%d next=%d dist=%d road2=%dx%d road4=%dx%d\n",
                      (unsigned)g_liveMap.segCount, (unsigned)trkSegs, (unsigned)g_liveMap.sigCount,
                      g_liveMap.speedTenths / 10.0f,
                      g_liveMap.headingTenths < 3600u ? (g_liveMap.headingTenths / 10.0f) : (float)g_nav.hdg,
                      g_liveMap.scalePpmX100 / 100.0f, (unsigned)g_zoomX100, (unsigned)g_liveMap.zoomX100, uiIsDark() ? 1 : 0,
                      (int)dataActive, (int)g_nav.act, (int)g_nav.nextM, (int)g_nav.distM,
                      (a2 && a2->valid) ? (int)a2->w : 0, (a2 && a2->valid) ? (int)a2->h : 0,
                      (a4 && a4->valid) ? (int)a4->w : 0, (a4 && a4->valid) ? (int)a4->h : 0);
      }
    }
    s_lmDraws5s = 0;
    s_lmDrawUsAcc = 0;
    s_lmWaitUsAcc = 0;
    s_lmC0FlushUsAcc = 0;
    g_rxFrames = 0;
    g_rxHeartbeats = 0;
    s_lastBands = bands;
    s_lastStatMs = now;
  }

  // 5) 待机熄屏（所有唤醒与刷屏完成后再采样当前时钟，避免无符号相减下溢或唤醒同帧立即再熄屏）
  const uint32_t blankNow = millis();
  if (standbyShouldBlank(page == UI_STANDBY, connected, g_screenOff,
                         g_pwrKey.arcActive || g_pwrKey.holding,
                         g_lastStandbyMs, blankNow, kBlankAfterMs)) {
    setScreenOff(true);
  }

  if (g_binDropped) {
    const uint32_t d = g_binDropped;
    g_binDropped = 0;
    Serial.printf("[FFE2] dropped %lu byte(s)\n", (unsigned long)d);
  }
}
