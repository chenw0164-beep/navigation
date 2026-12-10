// Compile-time regression tests of the exact helpers used by the receiver.
#include "../navigation_timing_policy.h"

static_assert(!navigationDataActive(true, true, 1002u, 1000u, 30000u),
              "old pre-processing time reproduces unsigned future-frame rejection");
static_assert(navigationDataActive(true, true, 1002u, 1003u, 30000u),
              "post-processing decision accepts the first new navigation frame");
static_assert(navigationHoldActive(1003u, 1003u, 60000u),
              "the first accepted frame immediately seeds navigation hold");

constexpr bool continuousBusyLoopsCanEnterNavigation() {
  uint32_t lastSeen = 0u;
  for (uint32_t i = 0u; i < 20u; ++i) {
    const uint32_t beforeWork = 1000u + i * 25u;
    const uint32_t packetStampedDuringWork = beforeWork + 2u;
    const uint32_t afterWork = beforeWork + 3u;
    if (navigationDataActive(true, true, packetStampedDuringWork, afterWork, 30000u)) {
      lastSeen = afterWork;
    }
    if (!navigationHoldActive(lastSeen, afterWork, 60000u)) return false;
  }
  return true;
}
static_assert(continuousBusyLoopsCanEnterNavigation(),
              "a new timestamp during every busy loop must not trap UI in standby");

constexpr bool oldBusyLoopsReproduceStandbyTrap() {
  uint32_t lastSeen = 0u;
  for (uint32_t i = 0u; i < 20u; ++i) {
    const uint32_t beforeWork = 1000u + i * 25u;
    const uint32_t packetStampedDuringWork = beforeWork + 2u;
    if (navigationDataActive(true, true, packetStampedDuringWork, beforeWork, 30000u)) {
      lastSeen = beforeWork;
    }
  }
  return !navigationHoldActive(lastSeen, 1500u, 60000u);
}
static_assert(oldBusyLoopsReproduceStandbyTrap(),
              "the regression fixture actually fails to seed hold under the old ordering");

static_assert(navigationDataActive(true, true, 1000u, 31000u, 30000u),
              "existing navigation freshness includes the exact thirty-second boundary");
static_assert(!navigationDataActive(true, true, 1000u, 31001u, 30000u),
              "stale navigation remains inactive beyond the existing timeout");
static_assert(!navigationDataActive(false, true, 1000u, 1001u, 30000u),
              "invalid data cannot activate navigation");
static_assert(!navigationDataActive(true, false, 1000u, 1001u, 30000u),
              "a fresh non-navigation packet cannot activate navigation");
static_assert(!navigationDataActive(true, true, 0u, 1001u, 30000u),
              "zero timestamp retains the existing no-message sentinel");
static_assert(!navigationHoldActive(0u, 1001u, 60000u),
              "no real navigation history means no hold");
static_assert(navigationHoldActive(1000u, 61000u, 60000u),
              "existing hold remains valid at exactly sixty seconds");
static_assert(!navigationHoldActive(1000u, 61001u, 60000u),
              "navigation hold expires after sixty seconds");
static_assert(navigationDataActive(true, true, 0xfffffffdu, 2u, 30000u),
              "fresh-frame age remains correct across millis rollover");
static_assert(!navigationDataActive(true, true, 0xfffffffdu, 0xfffffffcu, 30000u),
              "a genuinely future message is not turned fresh by abs or clamping");
static_assert(navigationHoldActive(0xffffff00u, 0x00000100u, 60000u),
              "hold remains monotonic across millis rollover");
static_assert(!navigationHoldActive(0xfffffff0u, 0x0000ea51u, 60000u),
              "hold expires across millis rollover");
static_assert(!navigationDataActive(true, true, 0xffff0000u, 2u, 30000u),
              "old frames do not become fresh merely because millis wrapped");

// Standby auto-blank & BOOT/touch/PWR wake regression tests
static_assert(standbyShouldBlank(true, false, false, false, 1000u, 1801000u, 1800000u),
              "disconnected standby blanks at exact 30-minute idle threshold");
static_assert(!standbyShouldBlank(true, false, false, false, 1000u, 1800999u, 1800000u),
              "disconnected standby stays awake before 30-minute threshold");
static_assert(standbyShouldBlank(true, false, false, false, 1000u, 1860025u, 1800000u),
              "old bug: waking without resetting lastActivityMs immediately re-blanks on same loop (single flash)");
static_assert(!standbyShouldBlank(true, false, false, false, 1860000u, 1860025u, 1800000u),
              "fix: resetting lastActivityMs on wake keeps screen on after BOOT/touch/PWR wake");
static_assert(!standbyShouldBlank(true, false, false, false, 1860000u, 3659999u, 1800000u),
              "after wake, screen remains on for full 30-minute window");
static_assert(standbyShouldBlank(true, false, false, false, 1860000u, 3660000u, 1800000u),
              "after wake, screen blanks again only after another full 30 minutes idle");
static_assert(!standbyShouldBlank(true, true, false, false, 1000u, 5000000u, 1800000u),
              "connected standby never auto-blanks");
static_assert(!standbyShouldBlank(false, false, false, false, 1000u, 5000000u, 1800000u),
              "non-standby pages never auto-blank");
static_assert(!standbyShouldBlank(true, false, true, false, 1000u, 5000000u, 1800000u),
              "already-blank screen does not re-trigger blank");
static_assert(!standbyShouldBlank(true, false, false, true, 1000u, 5000000u, 1800000u),
              "PWR key press or shutdown arc suppresses auto-blank");
static_assert(!standbyShouldBlank(true, false, false, false, 0xfffff000u, 0x00001000u, 1800000u),
              "standby timer stays monotonic across 32-bit millis rollover");
static_assert(standbyShouldBlank(true, false, false, false, 0xfffff000u, 0x001b6740u, 1800000u),
              "standby timer triggers cleanly at 30 minutes across 32-bit millis rollover");
