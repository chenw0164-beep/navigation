// ============================================================================
//  amapnavi185 — Navigation 导航接收显示端
//  硬件: Waveshare ESP32-S3-Touch-LCD-1.85B
//        ESP32-S3R8 + 16MB Flash + 8MB PSRAM
//        ST77916 360x360 QSPI LCD + CST816S 触摸
//  链路: 手机 App (Navigation) 作为 BLE 主机 -> 本机作为 BLE 外设
//        FFE1: 导航 JSON v2
//        FFE2: 中文 2-bit 灰度位图分块
//  协议与 App 源码/APK 逆向结果一致 (NaviRelay- 前缀, MTU 517, 单包 504B)
// ============================================================================
#include <Arduino.h>
#include <NimBLEDevice.h>
#include <ArduinoJson.h>
#include <Preferences.h>
#include <esp_task_wdt.h>

#include "board_pins.h"
#include "display.h"
#include "panel_ws.h"
#include "navi_data.h"
#include "json_rx_stream.h"
#include "navigation_timing_policy.h"
#include "navi_bitmap.h"
#include "navi_text.h"
#include "navi_icons.h"
#include "ui_round.h"
#include "road_render.h"
#include "map_data.h"
#include <esp_sleep.h>
#include <SD_MMC.h>
#include "touch.h"

// ---------------------------------------------------------------------------
// 常量
// ---------------------------------------------------------------------------
static const char* kDeviceName   = "NaviRelay-185";
static const char* kFwVersion    = "1.5.12-hud";
static const char* kServiceUuid  = "0000ffe0-0000-1000-8000-00805f9b34fb";
static const char* kJsonUuid     = "0000ffe1-0000-1000-8000-00805f9b34fb";
static const char* kBinUuid      = "0000ffe2-0000-1000-8000-00805f9b34fb";

static constexpr uint16_t kMtuTarget    = 517;
static constexpr uint32_t kNavTimeoutMs = 30000;   // 30s 无快照才回待机(骑行中短暂断流很常见)
// ===== 版本开关: false = 回到 v1.3.5 的行为 (无路网页/不读SD卡/无软件关机) =====
static constexpr bool kRoadmap  = false;   // 路网页 + SD 卡地图
static constexpr bool kPowerOff = false;   // BOOT 长按关机 (深睡)
static constexpr uint32_t kBlankAfterMs = 1800000; // 待机 30 分钟才熄屏(骑行中不熄)
static constexpr uint32_t kUiIntervalMs = 25;

// 调试开关: 打开后会把每个 JSON 原样打印(会拖慢 USB CDC, 仅排障时用)
static constexpr bool kDebugJson = false;
static uint32_t g_lastSummaryMs = 0;
static volatile uint32_t g_rxFrames = 0;   // 收到的导航帧计数(每5秒打印)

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

// Called under g_rxMux. The previous connection may have ended between ATT writes.
static void resetIncomingSession() {
  jsonRxReset(&g_jsonRx);
  g_binStageLen = 0;
  g_binHead = g_binTail = 0;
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
      // 失步: 尝试重新同步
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
      // Only one phone may contribute fragments to the stream.
      srv->disconnect(handle);
      return;
    }
    portENTER_CRITICAL(&g_rxMux);
    resetIncomingSession();
    g_connHandle = handle;
    portEXIT_CRITICAL(&g_rxMux);
    srv->updateConnParams(handle, 12, 24, 0, 400);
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
static int32_t  g_routeTotalM = -1;
static uint8_t  g_routeTrafficN = 0;
static uint8_t  g_routeTraffic[NAVI_MAX_TRAFFIC_BAR] = {0};
static uint32_t g_lastMsgMs = 0;
static bool     g_navLatch = false;
static uint32_t g_navLatchMs = 0;
static NavigationEndPolicy g_routeEnd;
static bool g_cruisePage = false;
static bool g_roadPage = false;    // true = 显示路网页 (左右滑动切换)
static uint32_t g_navSeenMs = 0;   // 最近一次"确实在导航中"的时刻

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

  // Explicit lamp payloads alone update source freshness. A heartbeat or
  // unrelated navigation frame leaves the existing monotonic deadline intact.
  if (doc.containsKey("tl_src") || doc.containsKey("tl_s") ||
      doc.containsKey("tl_status")) {
    pilotTrafficLightReceive(g_pilotLight, doc["tl_src"] | 0,
                            doc["tl_dir"] | 0, doc["tl_status"] | -1,
                            doc["tl_s"] | -1, doc["tl_ttl_ms"] | 0,
                            receivedMs);
  }

  heartbeat = false;
  explicitStop = (doc["nav_end"] | 0) != 0;
  // Independent cruise fields are also accepted on a thin telemetry heartbeat.
  // Missing fields do not renew leases; partial/invalid fields clear that value.
  if (doc.containsKey("cr_spd") || doc.containsKey("cr_ttl_ms")) {
    cruiseReceive(g_cruiseSpeed, doc["cr_spd"] | -1, doc["cr_ttl_ms"] | 0,
                  receivedMs, 2000, 3000, true);
  }
  if (doc.containsKey("cr_lim") || doc.containsKey("cr_lim_ttl_ms")) {
    cruiseReceive(g_cruiseLimit, doc["cr_lim"] | -1, doc["cr_lim_ttl_ms"] | 0,
                  receivedMs, 200, 5000, false);
  }
  if (doc.containsKey("cr_cam") || doc.containsKey("cr_cam_ttl")) {
    cruiseReceive(g_cruiseCamera, doc["cr_cam"] | -1, doc["cr_cam_ttl"] | 0,
                  receivedMs, 500, 5000, false);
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
    // 高德"模拟导航"下发的 speed 不是真实车速 (会跳到 480 之类),
    // 超出合理范围的值一律当无效, 界面显示 "--"
    const float rawSpd = doc["spd"] | -1.0f;
    d.spd = (rawSpd < 0.0f || rawSpd > 200.0f) ? -1.0f : rawSpd;
  }
  d.nextM = doc["next_m"] | -1;
  d.act = doc["act"] | -1;
  d.lights = doc["lights"] | -1;
  d.tlS = doc["tl_s"] | -1;
  d.tlStatus = doc["tl_status"] | -1;
  {
    // 限速/电子眼 (App v2 新增字段; 老版本 App 没有这两个键则为 -1)
    const int lim = doc["spd_limit"] | -1;
    d.spdLimit = (lim > 0 && lim <= 200) ? (int16_t)lim : -1;
    d.spdLimitD = doc["spd_limit_d"] | -1;
    const int camN = doc["cam_n"] | -1;
    d.camN = (camN > 0) ? (int16_t)camN : -1;
    const int camD = doc["cam_d"] | -1;
    d.camD = (camD >= 0) ? camD : -1;

    // 路网页需要的位置/航向 (App 从高德 type16 的 coords/heading 转出来)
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

  // 串口只在需要时输出: 每 1s 一条精简状态, 避免 USB CDC 堵塞主循环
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
    d.navActive = 1;  // Older senders can emit a transient empty snapshot while navigating.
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
static uint8_t  g_bright = 100;
static bool     g_screenOff = false;
static bool     g_roadDirty = true;
static bool     g_freezeUi  = false;     // glyph 自检时冻结界面刷新, 方便 dump 取图
static double   g_testLat = -999.0, g_testLon = -999.0, g_testHdg = 0.0;  // 串口 pos 注入的调试坐标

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
  Serial.printf("[UI] screen %s\n", off ? "off" : "on");
}

#include <Preferences.h>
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
    default: break;                    // SW/USB/深睡 不显示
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

static void doPowerOff() {
  Serial.println("[SYS] power off -> deep sleep (wake: BOOT)");
  gfx->setOverspeedEdge(0);
  gfx->fillScreen(0x0000);
  naviDrawTextCenter("关机中", SCREEN_W / 2, 148, 32, rgb565(0xFF, 0xC8, 0x57), 0x0000);
  naviDrawTextCenter("按住 BOOT 开机", SCREEN_W / 2, 200, 16, rgb565(0x9E, 0xB2, 0xC6), 0x0000);
  gfx->flush();
  Serial.flush();
  delay(900);                     // 让人看清提示
  backlightSet(0);
  panelDisplayOff();
  Serial.flush();
  // 深睡: 只有 BOOT(GPIO0) 能被按醒来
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

static int      g_holdDrawn = 0;         // 已画出的进度弧角度

// 按住 BOOT 时的进度弧 (半径 172, 顺时针), 只补画新增的一段
static void drawHoldArc(uint32_t held, uint32_t total) {
  const int target = (int)(360.0f * (float)held / (float)total);
  for (int a = g_holdDrawn; a < target; ++a) {
    const float rad = (a - 90) * 3.14159265f / 180.0f;
    const int x = SCREEN_CX + (int)(cosf(rad) * 171.0f);
    const int y = (SCREEN_H / 2) + (int)(sinf(rad) * 171.0f);
    gfx->fillCircle(x, y, 3, rgb565(0xFF, 0xC8, 0x57));
  }
  g_holdDrawn = target;
  if (target > 0) gfx->flush();
}

static void pollButton(uint32_t now) {
  const bool down = (digitalRead(PIN_BTN_BOOT) == LOW);
  const CruiseButtonEvent event = cruiseButtonUpdate(g_cruiseButton, down, now);
  if (event == CruiseButtonEvent::Pressed) {
    g_holdDrawn = 0;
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
    } else {
      g_cruisePage = !g_cruisePage;
      Serial.printf("[BTN] short press -> %s\n", g_cruisePage ? "cruise" : "main");
    }
    uiForceRedraw();
  }
}

static void handleTouch() {
  TouchEvent ev;
  if (!touchPoll(ev)) return;

  if (g_screenOff) {
    setScreenOff(false);
    uiForceRedraw();
    return;
  }
  // 屏幕长按不再关机: 骑行中雨水/手套/绑带压住屏幕 3 秒会误触发自动关机
  // (关机只保留 BOOT 实体键长按 3 秒)
  if (ev.longPress) {
    uiToggleTheme();
    Serial.printf("[UI] theme -> %s\n", uiIsDark() ? "dark" : "light");
  } else if (ev.tap) {
    // 短按已被忽略: 骑行中误触不再切黑白主题
  } else if (ev.swipeUp) {
    setBrightness(g_bright + 20);
  } else if (ev.swipeDown) {
    setBrightness(g_bright - 20);
  } else if (kRoadmap && (ev.swipeLeft || ev.swipeRight)) {
    // 左滑 -> 路网页, 右滑 -> 回导航页
    g_roadPage = ev.swipeLeft;
    g_roadDirty = true;
    uiForceRedraw();
    Serial.printf("[UI] page -> %s\n", g_roadPage ? "roadmap" : "nav");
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
      if (!strcmp(buf, "road")) {
        g_roadPage = true; g_roadDirty = true;
        g_routeEnd.notice = NavEndNotice::None; g_nav.arrived = false;   // 调试时压过到达页
        uiForceRedraw();
        Serial.println("[CMD] page -> roadmap");
      } else if (!strcmp(buf, "nav")) {
        g_roadPage = false; g_freezeUi = false; uiForceRedraw();
        Serial.println("[CMD] page -> nav");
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
        Serial.printf("  roads.bin=%d gd.bin=%d\n",
                      (int)SD_MMC.exists("/sdcard/roads.bin"),
                      (int)SD_MMC.exists("/sdcard/chinaroadlines/guangdong.bin"));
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
      } else if (!strcmp(buf, "off") || !strcmp(buf, "poweroff")) {
        doPowerOff();
      } else if (!strcmp(buf, "endtest")) {  // Exercise the same three-second end screen.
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
      } else if (!strcmp(buf, "wdt")) {   // 自检: 故意卡住主循环验证看门狗
        Serial.println("[WDT] 故意阻塞 15 秒, 应被看门狗在 10 秒时重启");
        delay(15000);
        Serial.println("[WDT] 没被重启 —— 看门狗未生效!");
      } else if (!strcmp(buf, "reboot")) {
        doReboot();
      } else if (!strcmp(buf, "dump")) {
        // 帧缓冲整帧输出: TX 超时必须临时打开, 否则非阻塞写会丢数据
        Serial.setTxTimeoutMs(5000);
        const uint8_t* fb = (const uint8_t*)gfx->buffer();
        const size_t total = (size_t)SCREEN_W * SCREEN_H * 2;
        Serial.write((const uint8_t*)"FB565", 5);
        for (size_t off = 0; off < total; off += 4096) {
          const size_t n = (total - off) > 4096 ? 4096 : (total - off);
          Serial.write(fb + off, n);
          Serial.flush();
        }
        Serial.setTxTimeoutMs(0);
        Serial.println();
      } else if (!strncmp(buf, "pos ", 4)) {
        double a = 0, b = 0, h = 0;
        if (sscanf(buf + 4, "%lf %lf %lf", &a, &b, &h) >= 2) {
          g_testLat = a; g_testLon = b; g_testHdg = h;
          g_nav.lat = a; g_nav.lon = b; g_nav.hdg = h;
          g_nav.valid = true; g_nav.navActive = 1;
          g_nav.navActive = 1; g_roadDirty = true; uiForceRedraw();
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
      kJsonUuid, NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR);
  chJson->setCallbacks(new JsonCallbacks());
  NimBLECharacteristic* chBin = svc->createCharacteristic(
      kBinUuid, NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR);
  chBin->setCallbacks(new BinCallbacks());
  svc->start();

  NimBLEAdvertising* adv = NimBLEDevice::getAdvertising();
  // 只用 16 位 UUID 形式 (0xFFE0), 128 位会把广播包撑过 31 字节导致广播发不出去
  adv->addServiceUUID(NimBLEUUID((uint16_t)0xFFE0));
  adv->setName(kDeviceName);
  adv->enableScanResponse(true);
  adv->setMinInterval(0x20);
  adv->setMaxInterval(0x30);
  adv->setPreferredParams(0x0C, 0x18);   // 15~30ms 连接间隔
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
static uint32_t g_lastStandbyMs = 0;

// 任务看门狗: 主循环卡死超过 10 秒就自动重启, 避免"设备僵死、手机却还连着"的状态
static constexpr uint32_t kTaskWdt = 10;

void setup() {
  Serial.begin(115200);
  {
    esp_task_wdt_config_t twdt = {};
    twdt.timeout_ms = kTaskWdt * 1000;
    twdt.idle_core_mask = 0;
    twdt.trigger_panic = true;
    if (esp_task_wdt_init(&twdt) != ESP_OK) {
      esp_task_wdt_reconfigure(&twdt);   // 已初始化过就改配置
    }
    esp_task_wdt_add(NULL);              // 监控 loopTask
  }
  Serial.setTxTimeoutMs(50);     // 开机日志不能丢; 50ms 上限不会拖住主循环
  delay(200);
  Serial.println();
  Serial.printf("==== Navigation receiver v%s (ESP32-S3 1.85\" 360x360) ====\n",
                kFwVersion);
  Serial.printf("[SYS] reset reason: %s\n", resetReasonStr());
  Serial.printf("chip=%s cores=%d psram=%u flash=%luMB\n",
                ESP.getChipModel(), ESP.getChipCores(),
                (unsigned)ESP.getPsramSize(),
                (unsigned long)(ESP.getFlashChipSize() / (1024 * 1024)));

  pinMode(PIN_BTN_BOOT, INPUT_PULLUP);

  displayBegin();
  uiBegin();
  if (kRoadmap) roadRenderBegin();   // 路网数据(SD 卡 / ffat)
  touchBegin();
  navDataReset(g_nav);

  // 启动画面
  gfx->fillScreen(P.bg);
  naviDrawTextCenter("导航屏", SCREEN_CX, 120, 40, P.text, P.bg);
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
    naviBitmapFeed(g_binTmp, len);
  }

  // 2) 交互
  pollButton(now);
  handleTouch();
  handleSerialCmd();

  // processJson() stamps frames during the work above. Reusing the loop-start
  // time can place a just-received timestamp in the "future", underflow its
  // unsigned age and indefinitely leave the UI on standby under continuous RX.
  now = millis();

  // 3) 链路/页面状态
  g_nav.pilotLight = g_pilotLight;
  g_nav.cruiseSpeed = g_cruiseSpeed;
  g_nav.cruiseLimit = g_cruiseLimit;
  g_nav.cruiseCamera = g_cruiseCamera;
  const int32_t crSpdVal = cruiseValue(g_cruiseSpeed, now);
  const int32_t crLimVal = cruiseValue(g_cruiseLimit, now);
  g_nav.cruiseOverspeed = cruiseUpdateOverspeed(g_cruiseOverspeed, crSpdVal, crLimVal, now);
  g_nav.cruiseOverspeedLevel = cruiseOverspeedTargetIntensity(crSpdVal, crLimVal);
  const bool pilotActive = pilotTrafficLightSeconds(g_pilotLight, now) > 0;
  const bool dataActive = navigationDataActive(g_nav.valid, g_nav.navActive,
                                               g_lastMsgMs, now, kNavTimeoutMs);
  const int32_t navSpdTenths = (dataActive && g_nav.spd >= 0.0f && g_nav.spd <= 200.0f)
      ? (int32_t)(g_nav.spd * 10.0f + 0.5f) : -1;
  const int32_t navLimitKph = dataActive ? effectiveNavSpeedLimit(g_nav.spdLimit, g_cruiseLimit, now) : -1;
  g_nav.navOverspeed = cruiseUpdateOverspeed(g_navOverspeed, navSpdTenths, navLimitKph, now);
  g_nav.navOverspeedLevel = cruiseOverspeedTargetIntensity(navSpdTenths, navLimitKph);
  const bool connected = (g_connHandle != kNoConnection) || dataActive;


  static bool s_wasConnected = false;
  if (connected) {
    s_wasConnected = true;
  } else if (s_wasConnected) {
    s_wasConnected = false;
    Serial.println("[BLE] link lost -> 保留上一帧30s");
    g_nav.amapConnected = false;   // 不清 g_lastMsgMs: 短时断连不要跳回主页
    uiForceRedraw();
  }

  if (dataActive) { g_lastStandbyMs = now; g_navSeenMs = now; }
  if (pilotActive) g_lastStandbyMs = now;

  // 关键: 熄屏(背光关)状态下收到导航数据, 必须自己点亮, 否则看着像"没反应"
  if ((dataActive || pilotActive || g_routeEnd.notice != NavEndNotice::None) && g_screenOff) {
    setScreenOff(false);
    uiForceRedraw();
    Serial.println("[LCD] 收到导航数据 -> 唤醒背光");
  }
  // 进过导航页后 60 秒内不回主页: 高德/手机短暂断流不会把界面打回待机
  const bool navHold = navigationHoldActive(g_navSeenMs, now, 60000u);
  if (!navHold) {
    g_routeTotalM = -1;
    g_routeTrafficN = 0;
  }

  if (g_routeEnd.returnHome(now, pilotActive, PILOT_LIGHT_MAX_TTL_MS, g_cruisePage, g_roadPage)) {
    g_lastStandbyMs = now;
    uiForceRedraw();
    Serial.printf("[NAV] terminal -> main elapsed_ms=%lu\n", (unsigned long)(now - g_routeEnd.endedAt));
  }
  const UiPage page = g_routeEnd.page(g_cruisePage, navHold, kRoadmap && g_roadPage, pilotActive);
  // 调试注入的坐标在导航数据超时重置后仍然有效
  if (g_testLat > -90.0) {
    g_nav.lat = g_testLat;
    g_nav.lon = g_testLon;
    g_nav.hdg = g_testHdg;
  }
  if (!dataActive && g_testLat < -90.0) g_roadPage = false;

  // 4) UI 刷新 (限频)
  if (!g_freezeUi && now - g_lastUiMs >= kUiIntervalMs) {
    g_lastUiMs = now;
    if (page == UI_ROADMAP) {
      gfx->setOverspeedEdge(0);
      static double s_lat = -999, s_lon = -999, s_hdg = -999;
      static bool s_drawn = false;
      const bool moved = fabs(g_nav.lat - s_lat) > 1e-6 || fabs(g_nav.lon - s_lon) > 1e-6 ||
                         fabs(g_nav.hdg - s_hdg) > 0.5;
      if (!s_drawn || moved || g_roadDirty) {
        roadRenderDraw(g_nav.lat, g_nav.lon, g_nav.hdg, g_nav.spd, g_nav.road.c_str());
        gfx->flush();
        s_lat = g_nav.lat;
        s_lon = g_nav.lon;
        s_hdg = g_nav.hdg;
        s_drawn = true;
        g_roadDirty = false;
      }
    } else {
      uiRender(g_nav, connected, page);
      gfx->flush();
    }
  }

  // 4b) 显示自检: 每 5s 打印条带/超时计数, 判断 DMA 是否真的把像素送完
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
      Serial.printf("[LCD] bands=%u (+%u) timeouts=%u ui=%dms frames=%lu/5s heap=%lu psram=%lu "
                    "valid=%d nav=%d data=%d hold=%d page=%d age=%lu freeze=%d lastmsg=%lu ble=%d ffe1writes=%lu hb=%lu jsondrop=%lu\n", bands,
                    bands - s_lastBands, timeouts, (int)(now - g_lastUiMs),
                    (unsigned long)g_rxFrames, (unsigned long)ESP.getFreeHeap(),
                    (unsigned long)ESP.getFreePsram(), (int)g_nav.valid,
                    (int)g_nav.navActive, (int)dataActive, (int)navHold, (int)page,
                    (unsigned long)(uint32_t)(now - g_lastMsgMs), (int)g_freezeUi,
                    (unsigned long)g_lastMsgMs, (int)ble, (unsigned long)writes,
                    (unsigned long)g_rxHeartbeats, (unsigned long)dropped);
    }
    g_rxFrames = 0;
    g_rxHeartbeats = 0;
    s_lastBands = bands;
    s_lastStatMs = now;
  }

  // 5) 待机熄屏
  if (page == UI_STANDBY && !connected && !g_screenOff && now - g_lastStandbyMs >= kBlankAfterMs) {
    setScreenOff(true);
  }

  if (g_binDropped) {
    const uint32_t d = g_binDropped;
    g_binDropped = 0;
    Serial.printf("[FFE2] dropped %lu byte(s)\n", (unsigned long)d);
  }
}
