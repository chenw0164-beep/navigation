#pragma once

#include <stdint.h>

// Both timestamps must come from the same monotonic millis() clock. The caller
// must sample decisionNow AFTER consuming work that can timestamp a new frame.
// Unsigned subtraction intentionally preserves natural millis() rollover; it
// must not be replaced with abs() or clamped negative ages.
constexpr bool navigationDataActive(bool valid, bool navActive,
                                    uint32_t lastMessageMs,
                                    uint32_t decisionNow,
                                    uint32_t timeoutMs) {
  return valid && navActive && lastMessageMs != 0u &&
         (uint32_t)(decisionNow - lastMessageMs) <= timeoutMs;
}

constexpr bool navigationHoldActive(uint32_t lastSeenMs,
                                    uint32_t decisionNow,
                                    uint32_t holdMs) {
  return lastSeenMs != 0u &&
         (uint32_t)(decisionNow - lastSeenMs) <= holdMs;
}
