// Compiler-evaluated tests of the AXP2101 PWR key 3-second shutdown policy.
#include "../pwr_key_policy.h"

constexpr bool quickTapWakesWithoutArc() {
  PwrKeyState st{};
  if (pwrKeyStep(st, AXP2101_IRQ2_PKEY_NEG, 1000u) != PwrKeyAction::None) return false;
  if (!st.holding || st.arcActive) return false;
  if (pwrKeyStep(st, 0u, 1120u) != PwrKeyAction::None) return false;
  if (pwrKeyStep(st, AXP2101_IRQ2_PKEY_POS | AXP2101_IRQ2_PKEY_SHORT, 1150u) != PwrKeyAction::ShortWake) return false;
  return !st.holding && !st.arcActive;
}
static_assert(quickTapWakesWithoutArc(), "quick tap < 250ms wakes without flashing arc");

constexpr bool samePollTapWakesWithoutHolding() {
  PwrKeyState st{};
  const auto act = pwrKeyStep(st, AXP2101_IRQ2_PKEY_NEG | AXP2101_IRQ2_PKEY_POS, 2000u);
  return act == PwrKeyAction::ShortWake && !st.holding;
}
static_assert(samePollTapWakesWithoutHolding(), "press+release inside one poll never latches holding");

constexpr bool bootReleaseIgnored() {
  PwrKeyState st{};
  return pwrKeyStep(st, AXP2101_IRQ2_PKEY_POS, 500u) == PwrKeyAction::None && !st.holding;
}
static_assert(bootReleaseIgnored(), "releasing PWR after power-on does nothing");

constexpr bool earlyReleaseCancelsArc() {
  PwrKeyState st{};
  if (pwrKeyStep(st, AXP2101_IRQ2_PKEY_NEG, 1000u) != PwrKeyAction::None) return false;
  if (pwrKeyStep(st, 0u, 1249u) != PwrKeyAction::None) return false;
  if (pwrKeyStep(st, 0u, 1250u) != PwrKeyAction::DrawArc) return false;
  if (!st.arcActive || pwrKeyProgressPermille(st, 1250u) != 0u) return false;
  if (pwrKeyStep(st, 0u, 2625u) != PwrKeyAction::DrawArc) return false;
  if (pwrKeyProgressPermille(st, 2625u) != 500u) return false;
  // Release after 1.625s -> CancelArc and clean reset
  if (pwrKeyStep(st, AXP2101_IRQ2_PKEY_POS, 2650u) != PwrKeyAction::CancelArc) return false;
  return !st.holding && !st.arcActive && !st.longConfirmed;
}
static_assert(earlyReleaseCancelsArc(), "releasing early cancels arc cleanly");

constexpr bool missedReleaseWithoutHardwareLongIrqAbortsSafely() {
  PwrKeyState st{};
  if (pwrKeyStep(st, AXP2101_IRQ2_PKEY_NEG, 1000u) != PwrKeyAction::None) return false;
  if (pwrKeyStep(st, 0u, 2500u) != PwrKeyAction::DrawArc) return false;
  // At 2.45s without AXP2101 PKEY_LONG_IRQ, must abort and never shut down!
  if (pwrKeyStep(st, 0u, 3450u) != PwrKeyAction::CancelArc) return false;
  return !st.holding && !st.arcActive;
}
static_assert(missedReleaseWithoutHardwareLongIrqAbortsSafely(),
              "missing hardware 2s long-press confirmation aborts instead of false shutdown");

constexpr bool fullThreeSecondHoldShutsDown() {
  PwrKeyState st{};
  if (pwrKeyStep(st, AXP2101_IRQ2_PKEY_NEG, 1000u) != PwrKeyAction::None) return false;
  if (pwrKeyStep(st, 0u, 2000u) != PwrKeyAction::DrawArc) return false;
  // Hardware 2.0s long-press IRQ arrives
  if (pwrKeyStep(st, AXP2101_IRQ2_PKEY_LONG, 3000u) != PwrKeyAction::DrawArc) return false;
  if (!st.longConfirmed) return false;
  if (pwrKeyStep(st, 0u, 3999u) != PwrKeyAction::DrawArc) return false;
  if (pwrKeyProgressPermille(st, 3999u) < 999u) return false;
  // Exact 3.000s -> ShutdownNow!
  if (pwrKeyStep(st, 0u, 4000u) != PwrKeyAction::ShutdownNow) return false;
  return !st.holding && !st.arcActive;
}
static_assert(fullThreeSecondHoldShutsDown(),
              "holding 3.000s with hardware 2s confirmation triggers ShutdownNow");

constexpr bool releaseAfterLongIrqBefore3sStillCancels() {
  PwrKeyState st{};
  if (pwrKeyStep(st, AXP2101_IRQ2_PKEY_NEG, 1000u) != PwrKeyAction::None) return false;
  if (pwrKeyStep(st, AXP2101_IRQ2_PKEY_LONG, 3000u) != PwrKeyAction::DrawArc) return false;
  if (pwrKeyStep(st, AXP2101_IRQ2_PKEY_POS, 3500u) != PwrKeyAction::CancelArc) return false;
  return !st.holding;
}
static_assert(releaseAfterLongIrqBefore3sStillCancels(),
              "releasing between 2.0s and 3.0s cancels safely");

constexpr bool millisWraparoundSafe() {
  PwrKeyState st{};
  const uint32_t t0 = 0xFFFFFC18u; // -1000ms before wrap
  if (pwrKeyStep(st, AXP2101_IRQ2_PKEY_NEG, t0) != PwrKeyAction::None) return false;
  if (pwrKeyStep(st, AXP2101_IRQ2_PKEY_LONG, (uint32_t)(t0 + 2000u)) != PwrKeyAction::DrawArc) return false;
  if (pwrKeyStep(st, 0u, (uint32_t)(t0 + 3000u)) != PwrKeyAction::ShutdownNow) return false;
  return !st.holding;
}
static_assert(millisWraparoundSafe(), "32-bit millis() wraparound keeps 3s timing exact");
