// Compiler-evaluated tests of the exact receiver policy. No hardware or SDK
// stubs are needed, and all assertions run during compilation.
#include "../traffic_light_policy.h"

constexpr PilotTrafficLight sample(int source, int direction, int status,
                                  int seconds, int ttl, uint32_t at = 1000u) {
  PilotTrafficLight result;
  pilotTrafficLightReceive(result, source, direction, status, seconds, ttl, at);
  return result;
}

constexpr auto red = sample(2, 1, 2, 8, 5000);
static_assert(pilotTrafficLightSeconds(red, 1000) == 8, "receive red phase");
static_assert(pilotTrafficLightSeconds(red, 1999) == 8, "no premature decrement");
static_assert(pilotTrafficLightSeconds(red, 2000) == 7, "local one-second countdown");
static_assert(pilotTrafficLightSeconds(red, 5999) == 4, "last valid millisecond");
static_assert(pilotTrafficLightSeconds(red, 6000) == -1, "expire at exact TTL");
static_assert(pilotTrafficLightSeconds(red, 31000) == -1, "navHold cannot extend TTL");

constexpr auto green = sample(2, 2, 4, 40, 800);
static_assert(pilotTrafficLightSeconds(green, 1799) == 40, "short remaining validity");
static_assert(pilotTrafficLightSeconds(green, 1800) == -1, "remaining TTL preserved");
static_assert(pilotTrafficLightSeconds(sample(2, 3, 8, 2, 5000), 3000) == -1,
              "timed countdown reaching zero hides lamp until real update");
constexpr auto colorOnlyRed = sample(2, 4, 2, 0, 5000);
static_assert(pilotTrafficLightSeconds(colorOnlyRed, 1000) == 0,
              "explicit color-only payload (seconds == 0) activates lamp");
static_assert(pilotTrafficLightSeconds(colorOnlyRed, 5999) == 0,
              "color-only lamp stays active through final TTL millisecond");
static_assert(pilotTrafficLightSeconds(colorOnlyRed, 6000) == -1,
              "color-only lamp expires at exact TTL");
static_assert(pilotTrafficLightSeconds(colorOnlyRed, 31000) == -1,
              "navHold cannot extend color-only TTL");
static_assert(pilotTrafficLightSeconds(sample(2, 2, 4, 0, 5001), 6000) == -1,
              "color-only maximum TTL is capped at five seconds");
static_assert(pilotTrafficLightSeconds(sample(2, 2, 4, 0, 0), 1000) == -1,
              "color-only lamp without TTL is rejected");
static_assert(pilotTrafficLightSeconds(sample(2, 2, 7, 0, 5000), 1000) == -1,
              "color-only lamp with unknown status is rejected");
static_assert(pilotTrafficLightSeconds(sample(2, 0, 2, 0, 5000), 1000) == -1,
              "color-only lamp with unknown direction is rejected");
static_assert(pilotTrafficLightSeconds(sample(2, 2, 2, -1, 5000), 1000) == -1,
              "negative seconds explicitly hides lamp");
static_assert(pilotTrafficLightSeconds(sample(2, 2, 2, 0, 5000, 0xfffffff0u),
                                      0x00001377u) == 0,
              "millis wraparound keeps color-only lamp active within TTL");
static_assert(pilotTrafficLightSeconds(sample(2, 2, 2, 0, 5000, 0xfffffff0u),
                                      0x00001378u) == -1,
              "millis wraparound expires color-only lamp at exact TTL");
static_assert(pilotTrafficLightSeconds(sample(2, 2, 4, 60, 5001), 6000) == -1,
              "maximum TTL is five seconds");
static_assert(pilotTrafficLightSeconds(sample(2, 2, 4, 60, 0), 1000) == -1,
              "missing TTL invalidates pilot sample");
static_assert(pilotTrafficLightSeconds(sample(2, 2, 7, 60, 5000), 1000) == -1,
              "unknown color cannot appear as an authoritative lamp");
static_assert(pilotTrafficLightSeconds(sample(2, 0, 2, 60, 5000), 1000) == -1,
              "unknown direction is not guessed");
static_assert(pilotTrafficLightSeconds(sample(2, 5, 2, 60, 5000), 1000) == -1,
              "unsupported direction rejected");
static_assert(pilotTrafficLightSeconds(sample(2, 2, 2, 1000, 5000), 1000) == -1,
              "out-of-range countdown rejected");
static_assert(pilotTrafficLightSeconds(sample(0, 2, 2, 60, 5000), 1000) == -1,
              "legacy sample does not acquire pilot semantics");
static_assert(pilotTrafficLightSeconds(sample(2, 2, 2, 10, 5000, 0xfffffff0u),
                                      0x000003d8u) == 9,
              "millis wraparound keeps countdown monotonic");
static_assert(pilotTrafficLightSeconds(sample(2, 2, 2, 10, 5000, 0xfffffff0u),
                                      0x00001378u) == -1,
              "millis wraparound keeps expiry monotonic");
static_assert(pilotTrafficLightAction(1) == 2 && pilotTrafficLightAction(2) == 9 &&
              pilotTrafficLightAction(3) == 3 && pilotTrafficLightAction(4) == 8,
              "all four directions map explicitly");
static_assert(pilotTrafficLightAction(0) == -1, "unknown direction has no arrow");

constexpr bool invalidationSuppressesPreviousLamp() {
  PilotTrafficLight current = red;
  pilotTrafficLightReceive(current, 2, 1, 2, -1, 0, 1200);
  PilotTrafficLight colorOnly = colorOnlyRed;
  pilotTrafficLightReceive(colorOnly, 2, 0, -1, -1, 0, 1200);
  return current.source == 2 && pilotTrafficLightSeconds(current, 1200) == -1 &&
         colorOnly.source == 2 && pilotTrafficLightSeconds(colorOnly, 1200) == -1;
}
static_assert(invalidationSuppressesPreviousLamp(), "explicit clear hides old timed and color-only lamps");

constexpr bool legacyFallbackReleasesPilot() {
  PilotTrafficLight current = red;
  pilotTrafficLightReceive(current, 1, 0, 4, 50, 0, 1200);
  return current.source == 0 && pilotTrafficLightSeconds(current, 1200) == -1;
}
static_assert(legacyFallbackReleasesPilot(), "explicit AMap source restores legacy path");
