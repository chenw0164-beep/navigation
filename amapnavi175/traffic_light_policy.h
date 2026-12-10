#pragma once

#include <stdint.h>

// Independent source freshness: navigation hold and BLE heartbeats must not
// extend a TrafficPilot sample. Timestamps are receiver monotonic millis().
struct PilotTrafficLight {
  uint8_t source = 0;
  uint8_t direction = 0;
  int8_t status = -1;
  int32_t seconds = -1;
  uint32_t receivedMs = 0;
  uint16_t ttlMs = 0;
};

static constexpr uint16_t PILOT_LIGHT_MAX_TTL_MS = 5000;

constexpr void pilotTrafficLightReceive(PilotTrafficLight& sample, int source,
                                    int direction, int status, int32_t seconds,
                                    int32_t remainingTtlMs, uint32_t now) {
  sample = PilotTrafficLight{};
  // Keep source 2 on an explicit invalidation, so stale legacy raw fields
  // cannot reappear while waiting for another valid source sample.
  sample.source = source == 2 ? 2 : 0;
  // seconds == 0 explicitly represents a live color-only lamp (no countdown, e.g. small roads),
  // whereas seconds < 0 or remainingTtlMs <= 0 explicitly invalidates the lamp.
  if (source != 2 || direction < 1 || direction > 4 ||
      (status != 2 && status != 4 && status != 8) ||
      seconds < 0 || seconds > 999 || remainingTtlMs <= 0) return;
  sample.direction = (uint8_t)direction;
  sample.status = (int8_t)status;
  sample.seconds = seconds;
  sample.receivedMs = now;
  sample.ttlMs = remainingTtlMs > PILOT_LIGHT_MAX_TTL_MS
                     ? PILOT_LIGHT_MAX_TTL_MS : (uint16_t)remainingTtlMs;
}

constexpr int32_t pilotTrafficLightSeconds(const PilotTrafficLight& sample,
                                       uint32_t now) {
  if (sample.source != 2 || sample.ttlMs == 0 || sample.seconds < 0) return -1;
  const uint32_t elapsed = (uint32_t)(now - sample.receivedMs);
  if (elapsed >= sample.ttlMs) return -1;
  // Explicit color-only lamp (received seconds == 0): active within ttlMs with no numeric countdown.
  if (sample.seconds == 0) return 0;
  const int32_t seconds = sample.seconds - (int32_t)(elapsed / 1000u);
  // Reaching zero on a timed countdown does not imply a new lamp phase. Hide until a real update.
  return seconds > 0 ? seconds : -1;
}

constexpr int pilotTrafficLightAction(uint8_t direction) {
  switch (direction) {
    case 1: return 2; // left
    case 2: return 9; // straight
    case 3: return 3; // right
    case 4: return 8; // U-turn
    default: return -1;
  }
}
