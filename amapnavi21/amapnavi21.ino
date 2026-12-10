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
#include <Wire.h>
#include "soc/io_mux_reg.h"
#include "soc/gpio_struct.h"
#include "soc/gpio_reg.h"
#include <NimBLEDevice.h>
#include <ArduinoJson.h>
#include <Preferences.h>
#include <esp_task_wdt.h>

#include "board_pins.h"
#include "display.h"
#include "panel_rgb.h"

// USB-CDC 串口才支持发送超时; 本板日志走 UART0(CH343) 时该调用不存在
#if ARDUINO_USB_CDC_ON_BOOT
#define SER_TX_TIMEOUT(ms) Serial.setTxTimeoutMs(ms)
#else
#define SER_TX_TIMEOUT(ms) ((void)0)
#endif
#include "navi_data.h"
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
static const char* kDeviceName   = "NaviRelay-21";
static const char* kFwVersion    = "1.4.4";
static const char* kServiceUuid  = "0000ffe0-0000-1000-8000-00805f9b34fb";
static const char* kJsonUuid     = "0000ffe1-0000-1000-8000-00805f9b34fb";
static const char* kBinUuid      = "0000ffe2-0000-1000-8000-00805f9b34fb";

static constexpr uint16_t kMtuTarget    = 517;
static constexpr uint32_t kNavTimeoutMs = 30000;   // 30s 无快照才回待机(骑行中短暂断流很常见)
static constexpr uint32_t kArrivedHoldMs = 10000;  // 到达页停留
// ===== 版本开关: false = 回到 v1.3.5 的行为 (无路网页/不读SD卡/无软件关机) =====
static int g_pageOverride = -1;   // 调试: 0=待机 1=导航 2=码表, -1=自动
static int g_dbgSpd = -9999;      // 调试: 码表页强制车速, -9999=用手机数据
static UiPage g_shownPage = UI_STANDBY;   // 当前实际显示的页 (BOOT 键按它往后翻)
// BOOT 键(GPIO0) 与 RGB 的 R0 数据线共用:
// 读数据线上的电平不可靠(R0 随画面变化), 必须像厂商 demo 一样把引脚改成输入+上拉,
// 代价是红色最低位恒为 1 (32 级红 -> 只差 1/32, 肉眼无感)。
static void bootButtonInit() { pinMode(0, INPUT_PULLUP); }
static inline bool bootButtonDown() { return digitalRead(0) == LOW; }   // true = 按下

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
static volatile bool g_bleConnected = false;
static volatile uint32_t g_lastWriteMs = 0;   // 最近一次收到 BLE 写入的时刻(蓝牙僵死检测)
static volatile uint16_t g_connHandle = 0xFFFF;

// FFE1: JSON 重组 (按花括号配对, 兼容 MTU 不足导致的分片)
static char     g_jsonStage[900];
static uint16_t g_jsonStageLen = 0;
static int      g_jsonDepth = 0;
static bool     g_jsonInStr = false;
static bool     g_jsonEsc = false;
static char     g_jsonPkt[900];
static volatile bool     g_jsonReady = false;
static volatile uint32_t g_jsonDropped = 0;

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

static void resetJsonStage() {
  g_jsonStageLen = 0;
  g_jsonDepth = 0;
  g_jsonInStr = false;
  g_jsonEsc = false;
}

static void feedJsonBytes(const uint8_t* p, size_t len) {
  portENTER_CRITICAL(&g_rxMux);
  for (size_t i = 0; i < len; ++i) {
    const char c = (char)p[i];
    if (g_jsonReady) break;                     // 上一条还没被 loop 取走
    if (g_jsonStageLen + 1 >= sizeof(g_jsonStage)) {
      resetJsonStage();
      g_jsonDropped++;
    }
    g_jsonStage[g_jsonStageLen++] = c;

    if (g_jsonInStr) {
      if (g_jsonEsc) g_jsonEsc = false;
      else if (c == '\\') g_jsonEsc = true;
      else if (c == '"') g_jsonInStr = false;
      continue;
    }
    if (c == '"') { g_jsonInStr = true; continue; }
    if (c == '{') { g_jsonDepth++; continue; }
    if (c == '}') {
      g_jsonDepth--;
      if (g_jsonDepth <= 0) {
        g_jsonStage[g_jsonStageLen] = '\0';
        memcpy(g_jsonPkt, g_jsonStage, g_jsonStageLen + 1);
        g_jsonReady = true;
        resetJsonStage();
        break;
      }
    }
  }
  portEXIT_CRITICAL(&g_rxMux);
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
      const uint16_t need = (uint16_t)(24 + plen);
      if (need > sizeof(g_binStage)) {
        memmove(g_binStage, g_binStage + 2, g_binStageLen - 2);
        g_binStageLen -= 2;
        g_binDropped++;
        continue;
      }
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
    // 收紧连接间隔: App 每 20ms 写一个最多 504B 的位图包, 默认慢间隔会积压
    srv->updateConnParams(info.getConnHandle(), 12, 24, 0, 400);
    g_bleConnected = true;
    g_connHandle = info.getConnHandle();
    g_lastWriteMs = millis();
    Serial.println("[BLE] app connected");
  }
  void onDisconnect(NimBLEServer* srv, NimBLEConnInfo& info, int reason) override {
    (void)srv; (void)info;
    g_bleConnected = false;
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
    (void)info;
    const NimBLEAttValue& v = ch->getValue();
    if (v.size() == 0) return;
    g_lastWriteMs = millis();
    feedJsonBytes(v.data(), v.size());
  }
};

class BinCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* ch, NimBLEConnInfo& info) override {
    (void)info;
    const NimBLEAttValue& v = ch->getValue();
    if (v.size() == 0) return;
    g_lastWriteMs = millis();
    feedBinBytes(v.data(), v.size());
  }
};

// ---------------------------------------------------------------------------
// 导航状态
// ---------------------------------------------------------------------------
static NavData  g_nav;
static uint32_t g_lastMsgMs = 0;
static bool     g_navLatch = false;
static uint32_t g_navLatchMs = 0;
static uint32_t g_arrivedUntil = 0;
static uint32_t g_navEndMs = 0;          // 连续 nav_active=0 的起始时刻
static constexpr uint32_t kNavEndHoldMs = 8000;   // "导航结束"页停留
static uint32_t g_navSeenMs = 0;   // 最近一次"确实在导航中"的时刻

// ---------------------------------------------------------------------------
// JSON 解析
// ---------------------------------------------------------------------------
static bool parseNavJson(const char* json, NavData& d, bool& heartbeat) {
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

  heartbeat = false;
  d.clock = (const char*)(doc["clock"] | "");
  if (doc.containsKey("ts")) d.ts = doc["ts"].as<int64_t>();

  if (doc.containsKey("status")) {
    const char* st = doc["status"] | "";
    if (!doc.containsKey("nav_active") && !doc.containsKey("road")) {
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
  Serial.printf("  v=%d ts=%lld clock=%s nav=%d arrived=%d act=%d next_m=%d dist_m=%d "
                "time_s=%d eta=%s spd=%.0f tl=%d/%d lim=%d/%ld cam=%d/%ld lane_n=%d road=%s next=%s\n",
                (int)d.v, (long long)d.ts, d.clock.c_str(), d.navActive,
                d.arrived ? 1 : 0, (int)d.act, (int)d.nextM, (int)d.distM,
                (int)d.timeS, d.eta.c_str(), d.spd, (int)d.tlStatus, (int)d.tlS,
                (int)d.spdLimit, (long)d.spdLimitD, (int)d.camN, (long)d.camD,
                (int)d.laneN, d.road.c_str(), d.nextRoad.c_str());
}

static void processJson(const char* json) {
  if (kDebugJson) Serial.println(json);
  NavData d;
  navDataReset(d);
  bool heartbeat = false;
  if (!parseNavJson(json, d, heartbeat)) return;

  const uint32_t now = millis();

  if (heartbeat) {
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

  const bool rawNav = d.navActive;   // 手机原始状态(不受 30 秒 latch 影响)
  if (d.navActive) {
    g_navLatch = true;
    g_navLatchMs = now;
  } else if (d.arrived) {
    g_navLatch = false;
  } else if (g_navLatch && now - g_navLatchMs <= 30000) {
    d.navActive = 1;                 // 偶发空快照不闪回待机页
  } else {
    g_navLatch = false;
  }

  const bool becameArrived = d.arrived && !g_nav.arrived;
  g_nav = d;
  g_nav.valid = true;
  g_lastMsgMs = now;
  g_rxFrames++;

  if (becameArrived) {
    uiSetEndArrival(true);
    g_arrivedUntil = now + kArrivedHoldMs;
    uiForceRedraw();
  }

  // 导航结束提示: 手机关掉导航(连续 3 秒 nav_active=0 且未到达) -> 显示"导航结束"页 8 秒
  if (!rawNav && !g_nav.arrived && g_navSeenMs != 0 && g_arrivedUntil == 0) {
    if (g_navEndMs == 0) {
      g_navEndMs = now;
    } else if (now - g_navEndMs >= 3000) {
      g_navEndMs = 0;
      g_navLatch = false;
      g_navSeenMs = 0;                       // 结束 navHold, 8 秒后回待机
      uiSetEndArrival(false);
      g_arrivedUntil = now + kNavEndHoldMs;
      uiForceRedraw();
      Serial.println("[NAV] 导航结束 -> 显示结束页");
    }
  } else if (rawNav) {
    g_navEndMs = 0;
  }
}

// ---------------------------------------------------------------------------
// 按键 / 触摸 / 亮度
// ---------------------------------------------------------------------------
static bool     g_btnDown = false;
static bool     g_btnConsumed = false;
static uint32_t g_btnDownMs = 0;
static uint32_t g_btnLongFired = 0;   // 1=已触发长按(本次按下)
static uint8_t  g_bright = 100;
static bool     g_screenOff = false;
static bool     g_roadPage  = false;   // true = 显示路网页 (左右滑动切换)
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
  esp_deep_sleep_start();
}

static void doReboot() {
  Serial.println("[SYS] reboot ...");
  gfx->fillScreen(0x0000);
  naviDrawTextCenter("重启中", SCREEN_W / 2, 160, 32, rgb565(0xFF, 0xC8, 0x57), 0x0000);
  gfx->flush();
  backlightSet(100);
  Serial.flush();
  delay(400);
  ESP.restart();
}

static bool     g_btnArmed = false;      // 上电/唤醒时按键可能已按住: 必须先松开一次才武装
static uint32_t g_lastTapMs = 0;         // 上一次短按(用于双击识别)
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

// 从"当前屏幕显示的那一页"往后翻: 时钟 -> 导航 -> 码表 -> 时钟
static void cyclePage() {
  int cur;
  if (g_shownPage == UI_NAV || g_shownPage == UI_ARRIVED) cur = 1;
  else if (g_shownPage == UI_SPEEDO) cur = 2;
  else cur = 0;
  g_pageOverride = (cur + 1) % 3;
  uiForceRedraw();
  Serial.printf("[BTN] 切页: cur=%d -> %d (%s)\n", cur, g_pageOverride,
                g_pageOverride == 0 ? "时钟" : (g_pageOverride == 1 ? "导航" : "码表"));
}

static void pollButton(uint32_t now) {
#if PIN_BTN_BOOT >= 0
  const bool down = (digitalRead(PIN_BTN_BOOT) == LOW);
#else
  const bool down = bootButtonDown();   // 2.1 板: GPIO0 (与 R0 共用)
#endif

  // 开机/唤醒瞬间按键本来就是按下的 -> 忽略这一次, 等松开后才允许长按动作
  if (!g_btnArmed) {
    if (!down) g_btnArmed = true;
    g_btnDown = false;
    return;
  }

  if (down && !g_btnDown) {
    g_btnDown = true;
    g_btnDownMs = now;
    g_btnConsumed = false;
    g_holdDrawn = 0;
    return;
  }
  // 长按 BOOT 3 秒 -> 关机 (深度睡眠)
  if (down && g_btnDown && !g_btnConsumed) {
    const uint32_t held = now - g_btnDownMs;
    if (kPowerOff && held >= 600 && held < 3000) drawHoldArc(held, 3000);
    if (kPowerOff && held >= 3000) {
      g_btnConsumed = true;
      Serial.println("[BTN] BOOT long press 3s -> power off");
      doPowerOff();
      return;
    }
  }
  if (!down && g_btnDown) {
    g_btnDown = false;
    const uint32_t held = now - g_btnDownMs;
    g_btnLongFired = 0;
    if (!g_btnConsumed) {                        // 松开就切页 (不再有长按干扰)
      if (g_screenOff) {
        setScreenOff(false);
      } else {
        cyclePage();
      }
      uiForceRedraw();
    }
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
        g_arrivedUntil = 0; g_nav.arrived = false;   // 调试时压过到达页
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
      } else if (!strcmp(buf, "endtest")) {   // 自检: 直接显示"导航结束"页 8 秒
        uiSetEndArrival(false);
        g_arrivedUntil = millis() + kNavEndHoldMs;
        uiForceRedraw();
        Serial.println("[CMD] endtest: 导航结束页 8 秒");
      } else if (!strcmp(buf, "wdt")) {   // 自检: 故意卡住主循环验证看门狗
        Serial.println("[WDT] 故意阻塞 15 秒, 应被看门狗在 10 秒时重启");
        delay(15000);
        Serial.println("[WDT] 没被重启 —— 看门狗未生效!");
      } else if (!strcmp(buf, "fill") || !strcmp(buf, "black")) {
        // 纯色满屏: 用来看"驱动区"到底覆盖到哪里
        g_freezeUi = true;
        {
          const uint16_t c = (buf[0] == 'f') ? 0xFFFF : 0x0000;
          uint16_t* fb = gfx->buffer();
          for (size_t i = 0; i < (size_t)PANEL_W * PANEL_H; ++i) fb[i] = c;
        }
        gfx->flush();
        Serial.println(buf[0] == 'f' ? "[CMD] 全屏白" : "[CMD] 全屏黑");
      } else if (!strcmp(buf, "edge")) {
        // 四边异色条: 上红 下绿 左蓝 右黄 (各 8px) + 左上白方块
        g_freezeUi = true;
        {
          uint16_t* fb = gfx->buffer();
          for (size_t i = 0; i < (size_t)PANEL_W * PANEL_H; ++i) fb[i] = 0x0000;
          for (int y = 0; y < PANEL_H; ++y) {
            for (int x = 0; x < PANEL_W; ++x) {
              const bool top = y < 8, bot = y >= PANEL_H - 8;
              const bool left = x < 8, right = x >= PANEL_W - 8;
              uint16_t c = 0x0000;
              if (top) c = 0xF800;          // 红
              else if (bot) c = 0x07E0;     // 绿
              else if (left) c = 0x001F;    // 蓝
              else if (right) c = 0xFFE0;   // 黄
              fb[(size_t)y * PANEL_W + x] = c;
            }
          }
          for (int y = 16; y < 48; ++y)      // 左上白方块 = 原点标记
            for (int x = 16; x < 48; ++x) fb[(size_t)y * PANEL_W + x] = 0xFFFF;
        }
        gfx->flush();
        Serial.println("[CMD] edge: 上红/下绿/左蓝/右黄/左上白块");
      } else if (!strcmp(buf, "tpins")) {
        // 找"有东西连着"的空闲引脚 (外部上拉 = 可能是触摸 I2C/中断)
        // 注意: 33-37 是八线 PSRAM, 绝对不能碰
        static const int pins[] = {3, 8, 12, 13, 14, 20, 38, 39, 40, 43, 44};
        for (int i = 0; i < (int)(sizeof(pins) / sizeof(pins[0])); ++i) {
          pinMode(pins[i], INPUT_PULLUP);   delay(5);
          const int up = digitalRead(pins[i]);
          pinMode(pins[i], INPUT_PULLDOWN); delay(5);
          const int dn = digitalRead(pins[i]);
          pinMode(pins[i], INPUT);
          const char* tag = (up == 1 && dn == 0) ? "悬空" : (up == 1 && dn == 1) ? "外部上拉!" : "外部拉低!";
          Serial.printf("[TPIN] GPIO%-2d up=%d dn=%d %s\n", pins[i], up, dn, tag);
        }
        Serial.println("[TPIN] 结束");
      } else if (!strncmp(buf, "page ", 5)) {
        g_pageOverride = (buf[5] == 's') ? 0 : ((buf[5] == 'm') ? 2 : ((buf[5] == 'n') ? 1 : -1));
        uiForceRedraw();
        Serial.printf("[CMD] page override=%d\n", g_pageOverride);
      } else if (!strncmp(buf, "spd", 3)) {
        // spd 60 = 强制 60;  spd off = 用手机真实数据
        g_dbgSpd = ((buf[3] == ' ') && (buf[4] == 'o' || buf[4] == 'O')) ? -9999 : atoi(buf + 3);
        Serial.printf("[CMD] 调试车速=%s\n", g_dbgSpd < -9000 ? "off" : String(g_dbgSpd).c_str());
      } else if (!strcmp(buf, "key")) {
        cyclePage();
      } else if (!strcmp(buf, "btn")) {
        Serial.printf("[BTN] GPIO0=%d (0=按下/1=松开) armed=%d override=%d\n",
                      (int)digitalRead(0), (int)g_btnArmed, g_pageOverride);
      } else if (!strcmp(buf, "frame")) {
        // 显示标定图: 1) 整屏边框 2) 中心十字 3) 参考圆
        // 用手机拍一张就能量出画面是否被 RGB 时序推到偏移位置
        g_freezeUi = true;
        {
          uint16_t* fb = gfx->buffer();
          const uint16_t kWhite = 0xFFFF, kRed = 0xF800, kGreen = 0x07E0, kBlue = 0x001F;
          for (int i = 0; i < 4; ++i) {   // 4px 边框, 贴四个物理边
            for (int x = 0; x < PANEL_W; ++x) {
              fb[(size_t)i * PANEL_W + x] = kWhite;
              fb[(size_t)(PANEL_H - 1 - i) * PANEL_W + x] = kWhite;
            }
            for (int y = 0; y < PANEL_H; ++y) {
              fb[(size_t)y * PANEL_W + i] = kWhite;
              fb[(size_t)y * PANEL_W + (PANEL_W - 1 - i)] = kWhite;
            }
          }
          const int cx = PANEL_W / 2, cy = PANEL_H / 2;
          for (int i = -30; i <= 30; ++i) {   // 中心十字
            fb[(size_t)cy * PANEL_W + cx + i] = kRed;
            fb[(size_t)(cy + i) * PANEL_W + cx] = kRed;
          }
          const int radii[3] = {239, 190, 140};
          const uint16_t cols[3] = {kGreen, kBlue, kWhite};
          for (int k = 0; k < 3; ++k) {
            const int r = radii[k];
            for (int a = 0; a < 3600; ++a) {
              const float th = a * 0.0017453293f;   // 0.1 度
              const int x = cx + (int)(r * cosf(th));
              const int y = cy + (int)(r * sinf(th));
              if (x >= 0 && x < PANEL_W && y >= 0 && y < PANEL_H) {
                fb[(size_t)y * PANEL_W + x] = cols[k];
              }
            }
          }
        }
        gfx->flush();
        Serial.println("[CMD] frame 标定图: 白边框 + 红十字 + 绿圆r239/蓝r190/白r140");
      } else if (!strcmp(buf, "reboot")) {
        doReboot();
      } else if (!strcmp(buf, "dump")) {
        // 逐行 base64: "R<行号>:<1280字符>" -> 主机可按行号校验, 单行出错不影响整帧
        Serial.println("[DUMP] 切 921600");
        Serial.flush();
        delay(50);
        Serial.begin(921600);
        delay(50);
        Serial.print("READY\n");
        Serial.flush();
        {
          uint32_t t0 = millis();
          while (millis() - t0 < 3000) {
            if (Serial.available()) { Serial.read(); break; }
            delay(5);
          }
        }
        g_freezeUi = true;            // 冻结 UI, 保证整帧是同一时刻
        delay(120);
        {
          static const char kB64[] =
              "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
          const uint16_t* fb = gfx->buffer();
          static char line[1400];
          for (int y = 0; y < PANEL_H; ++y) {
            const uint8_t* row = (const uint8_t*)(fb + (size_t)y * PANEL_W);
            const int bytes = PANEL_W * 2;               // 960
            int n = snprintf(line, sizeof(line), "R%d:", y);
            for (int i = 0; i < bytes; i += 3) {
              const uint8_t b0 = row[i];
              const uint8_t b1 = (i + 1 < bytes) ? row[i + 1] : 0;
              const uint8_t b2 = (i + 2 < bytes) ? row[i + 2] : 0;
              const int trio = (b0 << 16) | (b1 << 8) | b2;
              line[n++] = kB64[(trio >> 18) & 63];
              line[n++] = kB64[(trio >> 12) & 63];
              line[n++] = kB64[(trio >> 6) & 63];
              line[n++] = kB64[trio & 63];
            }
            line[n++] = '\n';
            Serial.write((const uint8_t*)line, n);
            if ((y & 15) == 0) Serial.flush();
          }
          Serial.flush();
        }
        g_freezeUi = false;
        delay(80);
        Serial.begin(115200);
        Serial.println();
        Serial.println("[DUMP] done");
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
  SER_TX_TIMEOUT(50);     // 开机日志不能丢; 50ms 上限不会拖住主循环
  delay(200);
  Serial.println();
  Serial.printf("==== Navigation receiver v%s (ESP32-S3 1.85\" 360x360) ====\n",
                kFwVersion);
  Serial.printf("[SYS] reset reason: %s\n", resetReasonStr());
  Serial.printf("chip=%s cores=%d psram=%u flash=%luMB\n",
                ESP.getChipModel(), ESP.getChipCores(),
                (unsigned)ESP.getPsramSize(),
                (unsigned long)(ESP.getFlashChipSize() / (1024 * 1024)));

#if PIN_BTN_BOOT >= 0
  pinMode(PIN_BTN_BOOT, INPUT_PULLUP);
#endif

  displayBegin();
  bootButtonInit();
  uiBegin();
  if (kRoadmap) roadRenderBegin();   // 路网数据(SD 卡 / ffat)
#if HAS_TOUCH
  touchBegin();
#endif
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
  g_lastUiMs = millis();
  g_lastStandbyMs = millis();
}

void loop() {
  esp_task_wdt_reset();
  const uint32_t now = millis();

  // 1) 消费接收队列
  if (g_jsonReady) {
    static char local[900];
    portENTER_CRITICAL(&g_rxMux);
    memcpy(local, g_jsonPkt, sizeof(local));
    g_jsonReady = false;
    portEXIT_CRITICAL(&g_rxMux);
    processJson(local);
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

  // 3) 链路/页面状态
  const bool dataActive = g_nav.valid && g_nav.navActive && g_lastMsgMs != 0 &&
                          (uint32_t)(now - g_lastMsgMs) <= kNavTimeoutMs;
  const bool connected = g_bleConnected || dataActive;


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

  // 关键: 熄屏(背光关)状态下收到导航数据, 必须自己点亮, 否则看着像"没反应"
  if (dataActive && g_screenOff) {
    setScreenOff(false);
    uiForceRedraw();
    Serial.println("[LCD] 收到导航数据 -> 唤醒背光");
  }
  // 进过导航页后 60 秒内不回主页: 高德/手机短暂断流不会把界面打回待机
  const bool navHold = g_navSeenMs != 0 && (uint32_t)(now - g_navSeenMs) <= 60000;

  UiPage page = UI_STANDBY;
  if (g_arrivedUntil != 0 && (int32_t)(now - g_arrivedUntil) < 0) page = UI_ARRIVED;
  else if (navHold) page = (kRoadmap && g_roadPage) ? UI_ROADMAP : UI_NAV;
  else if (kRoadmap && g_roadPage) page = UI_ROADMAP;
  if (g_pageOverride == 0) page = UI_STANDBY;      // BOOT 键/调试: 强制待机页
  else if (g_pageOverride == 1) page = UI_NAV;     // BOOT 键: 强制导航页
  else if (g_pageOverride == 2) page = UI_SPEEDO;  // BOOT 键: 强制码表页
  // 调试注入的坐标在导航数据超时重置后仍然有效
  if (g_testLat > -90.0) {
    g_nav.lat = g_testLat;
    g_nav.lon = g_testLon;
    g_nav.hdg = g_testHdg;
  }
  if (!dataActive && g_testLat < -90.0) g_roadPage = false;

  if (g_arrivedUntil != 0 && (int32_t)(now - g_arrivedUntil) >= 0 && page != UI_ARRIVED) {
    g_arrivedUntil = 0;
    uiForceRedraw();
  }

  // 4) UI 刷新 (限频)
  if (!g_freezeUi && now - g_lastUiMs >= kUiIntervalMs) {
    g_lastUiMs = now;
    if (page == UI_ROADMAP) {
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
      g_shownPage = page;
      if (g_dbgSpd > -9000 && page == UI_SPEEDO) {
        NavData tmp = g_nav;
        tmp.spd = (float)g_dbgSpd;
        uiRender(tmp, connected, page);
      } else {
        uiRender(g_nav, connected, page);
      }
      gfx->flush();
    }
  }

  // 4b) 显示自检: 每 5s 打印条带/超时计数, 判断 DMA 是否真的把像素送完
  static uint32_t s_lastStatMs = 0;
  static uint32_t s_lastBands = 0;
  if (now - s_lastStatMs >= 5000) {
    uint32_t bands = 0, timeouts = 0;
    panelStats(&bands, &timeouts);
    Serial.printf("[LCD] bands=%u (+%u) timeouts=%u ui=%dms flush=%luus frames=%lu/5s heap=%lu psram=%lu\n", bands,
                  bands - s_lastBands, timeouts, (int)(now - g_lastUiMs),
                  (unsigned long)gfx->lastFlushUs(), (unsigned long)g_rxFrames, (unsigned long)ESP.getFreeHeap(),
                  (unsigned long)ESP.getFreePsram());
    g_rxFrames = 0;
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
  if (g_jsonDropped) {
    const uint32_t d = g_jsonDropped;
    g_jsonDropped = 0;
    Serial.printf("[FFE1] dropped %lu fragment(s)\n", (unsigned long)d);
  }
}
