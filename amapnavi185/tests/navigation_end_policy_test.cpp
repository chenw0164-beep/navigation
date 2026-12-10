#include <assert.h>
#include "../navigation_end_policy.h"

static void arrivalAndHome(uint32_t start) {
  NavigationEndPolicy p;
  bool cruise = true, road = true;
  assert(p.receive(true, false, false, 0, 100, start - 10) == NavEndFrame::Normal);
  assert(p.receive(true, true, false, 110, 110, start) == NavEndFrame::Terminal);
  assert(!p.routeOpen && p.notice == NavEndNotice::Arrived);
  assert(p.page(cruise, true, road, true) == UI_ARRIVED);
  assert(p.receive(false, false, false, 0, 111, start + 1) == NavEndFrame::Normal);
  assert(p.receive(false, false, true, 0, 112, start + 2) == NavEndFrame::Ignore);
  assert(p.receive(false, true, false, 110, 123, start + 13) == NavEndFrame::Ignore);
  assert(p.receive(true, false, false, 0, 101, start + 99) == NavEndFrame::Ignore);
  assert(!p.returnHome(start + 2999u, true, 5000u, cruise, road));
  assert(p.page(cruise, false, road, true) == UI_ARRIVED);
  assert(p.returnHome(start + 3000u, true, 5000u, cruise, road));
  assert(!cruise && !road && p.notice == NavEndNotice::None);
  assert(p.page(cruise, false, road, true) == UI_STANDBY);
  assert(!p.returnHome(start + 3001u, true, 5000u, cruise, road));
  assert(p.receive(false, true, false, 110, 124, start + 3002u) == NavEndFrame::Ignore);
  NavigationEndPolicy continuous = p;
  assert(!continuous.returnHome(start + 7999u, true, 5000u, cruise, road));
  assert(continuous.page(false, false, false, true) == UI_STANDBY);
  assert(!continuous.returnHome(start + 8000u, true, 5000u, cruise, road));
  assert(continuous.page(false, false, false, true) == UI_TRAFFIC);
  assert(p.page(true, false, false, true) == UI_CRUISE);  // Short press after return.
  assert(p.page(false, false, false, false) == UI_STANDBY);
  assert(p.page(false, false, false, true) == UI_TRAFFIC);  // Independent lamp reappears.
}

static void routeRestart() {
  NavigationEndPolicy p;
  bool cruise = false, road = false;
  p.receive(true, false, false, 0, 1000, 10);
  p.receive(false, true, false, 1010, 1010, 20);
  assert(p.receive(true, false, false, 0, 1011, 21) == NavEndFrame::Normal);
  assert(p.routeOpen && p.page(false, true, false, false) == UI_NAV);
  assert(p.receive(false, true, false, 1010, 1012, 22) == NavEndFrame::Ignore);
  assert(p.receive(false, false, true, 0, 1009, 23) == NavEndFrame::Ignore);
  assert(p.receive(false, true, false, 0, 1008, 24) == NavEndFrame::Ignore);
  assert(!p.returnHome(3020, false, 5000u, cruise, road));  // Old deadline cannot hide the new route.
  assert(p.receive(false, true, false, 4000, 4000, 3021) == NavEndFrame::Terminal);
  assert(p.notice == NavEndNotice::Arrived);
}

static void oldSenderAndManualStop() {
  NavigationEndPolicy p;
  bool cruise = false, road = false;
  assert(p.receive(false, false, true, 0, 0, 0) == NavEndFrame::Ignore);  // No active route.
  assert(p.receive(true, false, false, 0, 0, 1) == NavEndFrame::Normal);
  assert(p.receive(false, false, true, 0, 0, 2) == NavEndFrame::Terminal);
  assert(p.notice == NavEndNotice::Stopped);
  assert(p.returnHome(3002, false, 5000u, cruise, road));
  // Legacy arrival frames do not have a unique ID. Require a fresh navigation start to re-arm them.
  p.receive(true, false, false, 0, 0, 4000);
  assert(p.receive(true, true, false, 0, 0, 4001) == NavEndFrame::Terminal);
  p.receive(false, false, false, 0, 0, 4002);
  assert(p.receive(true, true, false, 0, 0, 4020) == NavEndFrame::Ignore);
  assert(p.returnHome(7001, false, 5000u, cruise, road));
  p.receive(true, false, false, 0, 0, 8000);
  assert(p.receive(false, false, false, 0, 0, 8001) == NavEndFrame::Normal);
  p.receive(true, false, false, 0, 0, 9000);  // Transient empty snapshot recovers.
  assert(p.receive(false, false, false, 0, 0, 12000) == NavEndFrame::Normal);
  assert(p.receive(false, false, false, 0, 0, 14999) == NavEndFrame::Normal);
  assert(p.receive(false, false, false, 0, 0, 15000) == NavEndFrame::Terminal);
  assert(p.notice == NavEndNotice::Stopped);
}

int main() {
  arrivalAndHome(110u);
  arrivalAndHome(UINT32_MAX - 2999u);  // Exactly zero at the 3000 ms boundary.
  arrivalAndHome(UINT32_MAX - 800u);
  routeRestart();
  oldSenderAndManualStop();
  return 0;
}
