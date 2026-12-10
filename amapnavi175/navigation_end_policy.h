#pragma once

#include <stdint.h>

enum UiPage { UI_STANDBY = 0, UI_NAV = 1, UI_ARRIVED = 2, UI_ROADMAP = 3,
              UI_TRAFFIC = 4, UI_CRUISE = 5 };
enum class NavEndNotice { None, Arrived, Stopped };
enum class NavEndFrame { Normal, Ignore, Terminal };

// Full navigation frames drive the route lifecycle. Cruise heartbeats never restart its clock.
struct NavigationEndPolicy {
  static constexpr uint32_t noticeMs = 3000;
  NavEndNotice notice = NavEndNotice::None;
  bool routeOpen = false;
  bool ended = false;
  bool idlePending = false;
  bool suppressPilot = false;
  uint32_t idleSince = 0;
  uint32_t endedAt = 0;
  uint32_t homeAt = 0;
  int64_t endedTs = 0;
  int64_t routeStartTs = 0;
  int64_t lastArrivalId = 0;

  void finish(NavEndNotice kind, uint32_t now, int64_t ts) {
    notice = kind;
    routeOpen = false;
    ended = true;
    idlePending = false;
    endedAt = now;
    endedTs = ts;
  }

  NavEndFrame receive(bool nav, bool arrived, bool explicitStop, int64_t eventId, int64_t ts, uint32_t now) {
    if (routeOpen && (arrived || explicitStop) && ts > 0 && routeStartTs > 0 && ts < routeStartTs)
      return NavEndFrame::Ignore;
    if (arrived) { // Some older senders also set nav_active on their arrival frame.
      if (ended || (eventId > 0 && eventId == lastArrivalId)) return NavEndFrame::Ignore;
      if (eventId > 0) lastArrivalId = eventId;
      finish(NavEndNotice::Arrived, now, ts);
      return NavEndFrame::Terminal;
    }
    if (explicitStop) {
      if (!routeOpen) return NavEndFrame::Ignore;
      finish(NavEndNotice::Stopped, now, ts);
      return NavEndFrame::Terminal;
    }
    if (nav) {
      // Only discriminate old snapshots during the terminal/reconnect replay window.
      if (ended && (uint32_t)(now - endedAt) <= noticeMs && ts > 0 && endedTs > 0 && ts < endedTs)
        return NavEndFrame::Ignore;
      if (!routeOpen) routeStartTs = ts;
      routeOpen = true;
      ended = false;
      idlePending = false;
      suppressPilot = false;
      notice = NavEndNotice::None;
    } else if (routeOpen) {
      if (!idlePending) {
        idlePending = true;
        idleSince = now;
      } else if ((uint32_t)(now - idleSince) >= 3000) {
        finish(NavEndNotice::Stopped, now, ts);
        return NavEndFrame::Terminal;
      }
    }
    return NavEndFrame::Normal;
  }

  bool returnHome(uint32_t now, bool pilotActive, uint32_t maxOldLampMs, bool& cruisePage, bool& roadPage) {
    if (suppressPilot && (uint32_t)(now - homeAt) >= maxOldLampMs) suppressPilot = false;
    if (notice == NavEndNotice::None || (uint32_t)(now - endedAt) < noticeMs) return false;
    notice = NavEndNotice::None;
    suppressPilot = pilotActive;
    homeAt = now;
    cruisePage = false;
    roadPage = false;
    return true;
  }

  UiPage page(bool cruise, bool navHold, bool roadmap, bool pilotActive) {
    // A new light after an inactive interval can open the independent page immediately.
    // An uninterrupted stream is also accepted once the previous sample's maximum lease has elapsed.
    if (!pilotActive) suppressPilot = false;
    if (notice != NavEndNotice::None) return UI_ARRIVED;
    if (cruise) return UI_CRUISE;
    if (roadmap) return UI_ROADMAP;
    if (navHold) return UI_NAV;
    if (pilotActive && !suppressPilot) return UI_TRAFFIC;
    return UI_STANDBY;
  }
};
