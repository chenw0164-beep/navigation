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
              "zero means unknown phase, not permission to switch lamp");
static_assert(pilotTrafficLightSeconds(sample(2, 4, 2, 0, 5000), 1000) == -1,
              "zero-second payload is hidden");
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
  return current.source == 2 && pilotTrafficLightSeconds(current, 1200) == -1;
}
static_assert(invalidationSuppressesPreviousLamp(), "explicit clear hides old lamp");

constexpr bool legacyFallbackReleasesPilot() {
  PilotTrafficLight current = red;
  pilotTrafficLightReceive(current, 1, 0, 4, 50, 0, 1200);
  return current.source == 0 && pilotTrafficLightSeconds(current, 1200) == -1;
}
static_assert(legacyFallbackReleasesPilot(), "explicit AMap source restores legacy path");
