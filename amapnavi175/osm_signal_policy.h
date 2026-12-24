#pragma once
// ---------------------------------------------------------------------------
// Offline OSM traffic-signal approach distance freshness policy.
// Pure C++17 header (no Arduino dependencies) so host compile tests can
// verify bounds, invalidation, and uint32_t millis() rollover safety.
// ---------------------------------------------------------------------------
#include <stdint.h>

static constexpr int32_t OSM_SIGNAL_MAX_DIST_M = 500;
static constexpr uint32_t OSM_SIGNAL_MAX_TTL_MS = 5000u;

struct OsmSignalApproach {
  int32_t distanceM = -1;
  uint32_t receivedAtMs = 0u;
  uint32_t ttlMs = 0u;
  bool valid = false;
};

constexpr void osmSignalReceive(OsmSignalApproach& s, int32_t distM, int32_t ttlMs,
                                uint32_t nowMs) {
  if (distM < 0 || distM > OSM_SIGNAL_MAX_DIST_M || ttlMs <= 0) {
    s.distanceM = -1;
    s.receivedAtMs = 0u;
    s.ttlMs = 0u;
    s.valid = false;
    return;
  }
  const uint32_t boundedTtl = (uint32_t)ttlMs > OSM_SIGNAL_MAX_TTL_MS
                                  ? OSM_SIGNAL_MAX_TTL_MS
                                  : (uint32_t)ttlMs;
  s.distanceM = distM;
  s.receivedAtMs = nowMs;
  s.ttlMs = boundedTtl;
  s.valid = true;
}

constexpr int32_t osmSignalDistance(const OsmSignalApproach& s, uint32_t nowMs) {
  if (!s.valid || s.distanceM < 0 || s.distanceM > OSM_SIGNAL_MAX_DIST_M || s.ttlMs == 0u) {
    return -1;
  }
  const uint32_t elapsed = (uint32_t)(nowMs - s.receivedAtMs);
  if (elapsed >= s.ttlMs) return -1;
  return s.distanceM;
}
