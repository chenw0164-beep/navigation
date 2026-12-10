// Host adapter built by tools/replay_cruise_ffe1.cjs. The parser include is
// extracted from the current sketch at build time so field names and defaults
// cannot drift from the receiver. Only the serial logger and Arduino String
// are shimmed. Each line is a receiver millisecond and an optional FFE1 frame.
#include <ArduinoJson.h>
#include <algorithm>
#include <cassert>
#include <iostream>
#include <string>
#include "json_rx_stream.h"
#include "navi_data.h"
#include "navigation_end_policy.h"

static PilotTrafficLight g_pilotLight;
static CruiseValue g_cruiseSpeed, g_cruiseLimit;
struct HostSerial {
  void printf(const char*, const char* error) { std::cerr << error << '\n'; }
} Serial;
#include "parseNavJson.inc"

// Capture the actual strings emitted by updateCruise. Drawing primitives are
// inert; this is a renderer-logic check, not a test of the panel or pixels.
static uint32_t hostMillis;
static uint32_t millis() { return hostMillis; }
using TextSlot = std::string;
static TextSlot s_clock, s_status, s_hint;
constexpr int SCREEN_CX = 180;
static struct { int bg=0,text=1,green=2,red=3,amber=4,muted=5,white=6; } P;
struct HostGraphics {
  void fillRect(int,int,int,int,int) {}
  void fillCircle(int,int,int,int) {}
};
static HostGraphics surface;
static HostGraphics* gfx = &surface;
static void slotDraw(TextSlot& slot,const char* text,int,int,int,int,int,bool) { slot = text; }
static void slotReset(TextSlot& slot) { slot.clear(); }
static void naviDrawText(const char*,int,int,int,int,int) {}
static int naviTextWidth(const char*,int) { return 0; }
static int tlColor(int code) { return code; }
static void naviDrawActionIcon(int,int,int,int,int,int) {}
static bool naviDrawLightIcon(int,int,int,int) { return true; }
#include "updateCruise.inc"

int main(int argc, char** argv) {
  const bool display = argc > 1 && std::string(argv[1]) == "--display-speed";
  JsonRxStream stream{};
  NavigationEndPolicy pages;
  NavData nav;
  navDataReset(nav);
  uint32_t now;
  std::string record;
  while (std::cin >> now && std::getline(std::cin, record)) {
    if (record.size() > 1) {
      record.erase(0, 1);
      for (size_t i = 0; i < record.size(); i += 20) {
        const size_t count = std::min<size_t>(20, record.size() - i);
        assert(jsonRxFeed(&stream, (const uint8_t*)record.data() + i, count, now) == 0);
      }
      char json[JSON_RX_BYTES];
      uint32_t received;
      assert(jsonRxPop(&stream, json, &received) && received == now && record == json);
      NavData frame;
      navDataReset(frame);
      bool heartbeat = false, stop = false;
      assert(parseNavJson(json, frame, heartbeat, stop, received));
      assert(heartbeat && !stop && frame.status == "cruise_only");
    }
    const int seconds = pilotTrafficLightSeconds(g_pilotLight, now);
    const int speed = cruiseValue(g_cruiseSpeed, now);
    const int limit = cruiseValue(g_cruiseLimit, now);
    const UiPage page = pages.page(true, false, false, seconds > 0);
    assert(page == UI_CRUISE);
    if (display) {
      hostMillis = now;
      nav.cruiseSpeed = g_cruiseSpeed;
      nav.cruiseLimit = g_cruiseLimit;
      nav.pilotLight = g_pilotLight;
      updateCruise(nav, true, false);
      std::cout << now << ' ' << s_cruiseSpeed << ' ' << s_hint << ' ' << s_status << '\n';
      continue;
    }
    std::cout << now << ' ' << speed << ' ' << limit << ' ' << seconds << ' '
              << (seconds > 0 ? (int)g_pilotLight.status : -1) << ' '
              << (seconds > 0 ? (int)g_pilotLight.direction : 0) << '\n';
  }
}
