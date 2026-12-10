#include "../cruise_policy.h"

constexpr CruiseValue speed(int value, int ttl = 3000, uint32_t now = 1000) {
  CruiseValue out;
  cruiseReceive(out, value, ttl, now, 2000, 3000, true);
  return out;
}
constexpr CruiseValue limit(int value, int ttl = 5000, uint32_t now = 1000) {
  CruiseValue out;
  cruiseReceive(out, value, ttl, now, 200, 5000, false);
  return out;
}
static_assert(cruiseValue(speed(0), 1000) == 0, "explicit stationary zero is valid");
static_assert(cruiseValue(speed(386), 3999) == 386, "fresh GPS speed independent of navigation");
static_assert(cruiseValue(speed(386), 4000) == -1, "speed expires exactly at TTL");
static_assert(cruiseValue(speed(386, 100), 1100) == -1, "remaining sender TTL preserved");
static_assert(cruiseValue(speed(386, 9000), 4000) == -1, "maximum speed lease three seconds");
static_assert(cruiseValue(speed(-1), 1000) == -1, "missing speed is not zero");
static_assert(cruiseValue(speed(2001), 1000) == -1, "out of range speed rejected");
static_assert(cruiseValue(speed(100, 0), 1000) == -1, "missing speed TTL rejected");
static_assert(cruiseValue(speed(100, 3000, 0xfffffff0), 0x10) == 100, "speed across millis rollover");
static_assert(cruiseValue(speed(100, 30, 0xfffffff0), 0x10) == -1, "expiry across millis rollover");
static_assert(cruiseValue(limit(60), 5999) == 60, "limit has separate freshness");
static_assert(cruiseValue(limit(60), 6000) == -1, "limit expires exactly");
static_assert(cruiseValue(limit(0), 1000) == -1, "unknown zero limit not guessed");
static_assert(cruiseValue(limit(201), 1000) == -1, "invalid road limit rejected");
static_assert(cruiseValue(limit(60, 9000), 6000) == -1, "limit max five seconds");

constexpr bool alertBehavior() {
  CruiseOverspeed s;
  if (cruiseUpdateOverspeed(s, 610, 60, 1000)) return false;
  if (cruiseUpdateOverspeed(s, 659, 60, 4000)) return false;  // <1.10x keeps speed text white
  if (cruiseUpdateOverspeed(s, 660, 60, 5000)) return false;  // 1.10x starts 2s grace
  if (cruiseUpdateOverspeed(s, 670, 60, 6999)) return false;
  if (!cruiseUpdateOverspeed(s, 670, 60, 7000)) return false;
  if (cruiseUpdateOverspeed(s, 659, 60, 7001)) return false;
  if (cruiseUpdateOverspeed(s, 660, 60, 7002)) return false;
  if (!cruiseUpdateOverspeed(s, 660, 60, 9002)) return false;
  if (cruiseUpdateOverspeed(s, -1, 60, 9003)) return false;
  if (cruiseUpdateOverspeed(s, 680, -1, 9004)) return false;
  return true;
}
static_assert(alertBehavior(), "alert requires >=1.10x for two continuous seconds and clears below 1.10x/invalid");
constexpr bool changedLimitRestartsAlert() {
  CruiseOverspeed s;
  cruiseUpdateOverspeed(s, 900, 60, 1000);
  if (!cruiseUpdateOverspeed(s, 900, 60, 3000)) return false;
  if (cruiseUpdateOverspeed(s, 900, 80, 3001)) return false;
  return cruiseUpdateOverspeed(s, 900, 80, 5001);
}
static_assert(changedLimitRestartsAlert(), "different road limit starts its own grace interval");
constexpr bool alertWrap() {
  CruiseOverspeed s;
  cruiseUpdateOverspeed(s, 900, 60, 0xffffff00);
  return cruiseUpdateOverspeed(s, 900, 60, 0x000006d0);
}
static_assert(alertWrap(), "overspeed elapsed wraps naturally");

constexpr bool initialHoldIgnored() {
  CruiseButton s;
  if (cruiseButtonUpdate(s, true, 1000) != CruiseButtonEvent::None) return false;
  if (cruiseButtonUpdate(s, true, 5000) != CruiseButtonEvent::None) return false;
  cruiseButtonUpdate(s, false, 6000);
  if (cruiseButtonUpdate(s, false, 6030) != CruiseButtonEvent::None || !s.armed) return false;
  return true;
}
static_assert(initialHoldIgnored(), "boot-held button must release before arming");
constexpr CruiseButtonEvent pressFor(uint32_t duration) {
  CruiseButton s;
  cruiseButtonUpdate(s, false, 0);
  cruiseButtonUpdate(s, true, 100);
  cruiseButtonUpdate(s, true, 130);
  cruiseButtonUpdate(s, false, 100 + duration);
  return cruiseButtonUpdate(s, false, 130 + duration);
}
static_assert(pressFor(30) == CruiseButtonEvent::ShortRelease, "minimum short press");
static_assert(pressFor(899) == CruiseButtonEvent::ShortRelease, "maximum short press");
static_assert(pressFor(900) == CruiseButtonEvent::None, "900ms hold does not switch");
static_assert(pressFor(2999) == CruiseButtonEvent::None, "medium hold does not switch");
static_assert(pressFor(3000) == CruiseButtonEvent::LongHold, "long release preserves long action");
constexpr bool bounceIgnored() {
  CruiseButton s;
  cruiseButtonUpdate(s, false, 0);
  cruiseButtonUpdate(s, true, 100);
  cruiseButtonUpdate(s, false, 110);
  return cruiseButtonUpdate(s, false, 140) == CruiseButtonEvent::None && !s.stableDown;
}
static_assert(bounceIgnored(), "sub30ms chatter cannot switch pages");
constexpr bool longFiresOnce() {
  CruiseButton s;
  cruiseButtonUpdate(s, false, 0);
  cruiseButtonUpdate(s, true, 100);
  cruiseButtonUpdate(s, true, 130);
  if (cruiseButtonUpdate(s, true, 3100) != CruiseButtonEvent::LongHold) return false;
  if (cruiseButtonUpdate(s, true, 4100) != CruiseButtonEvent::None) return false;
  cruiseButtonUpdate(s, false, 4200);
  return cruiseButtonUpdate(s, false, 4230) == CruiseButtonEvent::None;
}
static_assert(longFiresOnce(), "long hold never leaks a short action");
constexpr bool twoQuickShorts() {
  CruiseButton s;
  cruiseButtonUpdate(s, false, 0);
  cruiseButtonUpdate(s, true, 100); cruiseButtonUpdate(s, true, 130);
  cruiseButtonUpdate(s, false, 200);
  if (cruiseButtonUpdate(s, false, 230) != CruiseButtonEvent::ShortRelease) return false;
  cruiseButtonUpdate(s, true, 300); cruiseButtonUpdate(s, true, 330);
  cruiseButtonUpdate(s, false, 400);
  return cruiseButtonUpdate(s, false, 430) == CruiseButtonEvent::ShortRelease;
}
static_assert(twoQuickShorts(), "two short presses switch twice rather than reboot");
constexpr bool buttonWrap() {
  CruiseButton s;
  cruiseButtonUpdate(s, false, 0xffffff00);
  cruiseButtonUpdate(s, true, 0xffffffd0);
  cruiseButtonUpdate(s, true, 0xfffffff0);
  cruiseButtonUpdate(s, false, 0x30);
  return cruiseButtonUpdate(s, false, 0x50) == CruiseButtonEvent::ShortRelease;
}
static_assert(buttonWrap(), "short button works across millis rollover");

// Progressive 1.15x quadratic overspeed intensity (faint -> brightest) & smooth ramp
static_assert(cruiseOverspeedTargetIntensity(600, 60) == 0, "at limit produces zero glow");
static_assert(cruiseOverspeedTargetIntensity(-1, 60) == 0, "missing speed produces zero glow");
static_assert(cruiseOverspeedTargetIntensity(700, -1) == 0, "missing limit produces zero glow");
static_assert(cruiseOverspeedTargetIntensity(610, 60) > 0 && cruiseOverspeedTargetIntensity(610, 60) <= 15,
              "slight +1 km/h overspeed starts ultra-faint");
static_assert(cruiseOverspeedTargetIntensity(630, 60) > cruiseOverspeedTargetIntensity(610, 60) &&
                  cruiseOverspeedTargetIntensity(630, 60) <= 40,
              "+5% (+3 km/h on 60) stays gentle faint red");
static_assert(cruiseOverspeedTargetIntensity(650, 60) > cruiseOverspeedTargetIntensity(630, 60) &&
                  cruiseOverspeedTargetIntensity(650, 60) < 95,
              "+8.3% (+5 km/h on 60) is moderate light red");
static_assert(cruiseOverspeedTargetIntensity(660, 60) >= 115 && cruiseOverspeedTargetIntensity(660, 60) <= 125,
              "+10% (1.10x) reaches clear medium warning");
static_assert(cruiseOverspeedTargetIntensity(680, 60) > 180 && cruiseOverspeedTargetIntensity(680, 60) < 255,
              "+13.3% approaches full brightness");
static_assert(cruiseOverspeedTargetIntensity(690, 60) == 255, "1.15x (69 on 60) reaches brightest warning");
static_assert(cruiseOverspeedTargetIntensity(840, 80) <= 40, "80 limit +5% stays gentle faint");
static_assert(cruiseOverspeedTargetIntensity(920, 80) == 255, "1.15x (92 on 80) reaches brightest warning");
static_assert(cruiseOverspeedTargetIntensity(1260, 120) <= 40, "highway +5% (126 on 120) stays gentle faint");
static_assert(cruiseOverspeedTargetIntensity(1380, 120) == 255, "1.15x (138 on 120) reaches brightest warning");
static_assert(cruiseOverspeedRampStep(0, 255, 33) > 0 && cruiseOverspeedRampStep(0, 255, 33) < 15,
              "red ring never snaps immediately from 0 to full intensity");
static_assert(cruiseOverspeedRampStep(255, 0, 33) < 255 && cruiseOverspeedRampStep(255, 0, 33) > 235,
              "red ring fades out smoothly rather than cutting abruptly");

constexpr CruiseValue cruiseCam(int dist, int ttl = 4000, uint32_t now = 1000) {
  CruiseValue out;
  cruiseReceive(out, dist, ttl, now, 500, 5000, false);
  return out;
}
static_assert(cruiseValue(cruiseCam(260), 1000) == 260, "valid cruise speed camera active");
static_assert(cruiseValue(cruiseCam(0), 1000) == -1, "zero distance clears cruise camera immediately");
static_assert(cruiseValue(cruiseCam(501), 1000) == -1, "camera beyond 500m rejected");
static_assert(cruiseValue(cruiseCam(260, 3000), 4000) == -1, "cruise camera expires cleanly at TTL");

// Navigation road speed-limit fusion: AMap spd_limit first, fresh cr_lim fallback
static_assert(effectiveNavSpeedLimit(80, limit(60), 2000) == 80, "AMap nav limit takes precedence over cr_lim");
static_assert(effectiveNavSpeedLimit(-1, limit(60), 2000) == 60, "missing AMap limit falls back to fresh cr_lim");
static_assert(effectiveNavSpeedLimit(0, limit(60), 2000) == 60, "zero AMap limit falls back to fresh cr_lim");
static_assert(effectiveNavSpeedLimit(-1, limit(60), 6000) == -1, "expired cr_lim is never reused on nav page");
static_assert(effectiveNavSpeedLimit(-1, limit(0), 2000) == -1, "invalid cr_lim produces no nav limit");
