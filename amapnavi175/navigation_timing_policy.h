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

// Standby auto-blanking policy.
// Caller must refresh lastActivityMs on EVERY wake (BOOT/touch/PWR/data) and
// while BLE is connected, and must sample decisionNow AFTER wake/UI work so
// unsigned subtraction never underflows across displayOn() delays.
constexpr bool standbyShouldBlank(bool isStandbyPage,
                                  bool connected,
                                  bool screenOff,
                                  bool pwrKeyBusy,
                                  uint32_t lastActivityMs,
                                  uint32_t decisionNow,
                                  uint32_t blankAfterMs) {
  return isStandbyPage && !connected && !screenOff && !pwrKeyBusy &&
         (uint32_t)(decisionNow - lastActivityMs) >= blankAfterMs;
}
