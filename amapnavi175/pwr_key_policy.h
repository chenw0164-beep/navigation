#pragma once

#include <stdint.h>

// Pure state machine for AXP2101 PWR key 3-second hardware shutdown.
// Uses falling/rising edge interrupts (INTSTS2 REG 0x49) combined with
// AXP2101's hardware 2.0s long-press interrupt (IRQLEVEL = 2.0s) so an I2C
// glitch or missed release edge can never cause an accidental shutdown.

static constexpr uint8_t AXP2101_IRQ2_PKEY_POS   = 0x01u; // bit 0: rising edge (released)
static constexpr uint8_t AXP2101_IRQ2_PKEY_NEG   = 0x02u; // bit 1: falling edge (pressed)
static constexpr uint8_t AXP2101_IRQ2_PKEY_LONG  = 0x04u; // bit 2: hardware long-press (>= 2.0s)
static constexpr uint8_t AXP2101_IRQ2_PKEY_SHORT = 0x08u; // bit 3: short-press released
static constexpr uint8_t AXP2101_IRQ2_PKEY_MASK  = 0x0Fu;

static constexpr uint32_t PWR_ARC_START_MS             = 250u;  // tap grace period before drawing arc
static constexpr uint32_t PWR_LONG_CONFIRM_DEADLINE_MS = 2450u; // hardware 2.0s IRQ must arrive before this
static constexpr uint32_t PWR_SHUTDOWN_MS              = 3000u; // full-circle shutdown threshold

enum class PwrKeyAction : uint8_t {
  None,
  ShortWake,
  DrawArc,
  CancelArc,
  ShutdownNow,
};

struct PwrKeyState {
  bool holding = false;
  bool longConfirmed = false;
  bool arcActive = false;
  uint32_t pressedAtMs = 0;
};

constexpr PwrKeyAction pwrKeyStep(PwrKeyState& st, uint8_t intsts2, uint32_t now) {
  const bool pos = (intsts2 & AXP2101_IRQ2_PKEY_POS) != 0u;
  const bool neg = (intsts2 & AXP2101_IRQ2_PKEY_NEG) != 0u;
  const bool lng = (intsts2 & AXP2101_IRQ2_PKEY_LONG) != 0u;
  const bool sht = (intsts2 & AXP2101_IRQ2_PKEY_SHORT) != 0u;

  if (!st.holding) {
    if (neg && !pos && !sht) {
      st.holding = true;
      st.longConfirmed = lng;
      st.arcActive = false;
      st.pressedAtMs = now;
      return PwrKeyAction::None;
    }
    if (sht || (neg && pos)) {
      return PwrKeyAction::ShortWake;
    }
    return PwrKeyAction::None;
  }

  if (lng) st.longConfirmed = true;

  if (pos || sht) {
    const bool wasArc = st.arcActive;
    st = PwrKeyState{};
    return wasArc ? PwrKeyAction::CancelArc : PwrKeyAction::ShortWake;
  }

  const uint32_t held = (uint32_t)(now - st.pressedAtMs);

  // Safety guard: AXP2101 hardware IRQLEVEL (2.0s) must independently confirm the key
  // is still held low. If not seen by 2.45s, assume release was missed and abort safely.
  if (held >= PWR_LONG_CONFIRM_DEADLINE_MS && !st.longConfirmed) {
    const bool wasArc = st.arcActive;
    st = PwrKeyState{};
    return wasArc ? PwrKeyAction::CancelArc : PwrKeyAction::None;
  }

  if (held >= PWR_SHUTDOWN_MS && st.longConfirmed) {
    st = PwrKeyState{};
    return PwrKeyAction::ShutdownNow;
  }

  if (held >= PWR_ARC_START_MS) {
    st.arcActive = true;
    return PwrKeyAction::DrawArc;
  }
  return PwrKeyAction::None;
}

constexpr uint16_t pwrKeyProgressPermille(const PwrKeyState& st, uint32_t now) {
  if (!st.holding) return 0u;
  const uint32_t held = (uint32_t)(now - st.pressedAtMs);
  if (held <= PWR_ARC_START_MS) return 0u;
  if (held >= PWR_SHUTDOWN_MS) return 1000u;
  return (uint16_t)(((held - PWR_ARC_START_MS) * 1000u) /
                    (PWR_SHUTDOWN_MS - PWR_ARC_START_MS));
}
