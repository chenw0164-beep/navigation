#pragma once
#include <stdint.h>

struct CruiseValue {
  int32_t value = -1;
  uint32_t receivedMs = 0;
  uint16_t ttlMs = 0;
};

constexpr void cruiseReceive(CruiseValue& sample, int32_t value, int32_t ttlMs,
                             uint32_t now, int32_t maximum, uint16_t maximumTtl,
                             bool allowZero) {
  sample = CruiseValue{};
  if (value < (allowZero ? 0 : 1) || value > maximum || ttlMs <= 0) return;
  sample.value = value;
  sample.receivedMs = now;
  sample.ttlMs = ttlMs > maximumTtl ? maximumTtl : (uint16_t)ttlMs;
}

constexpr int32_t cruiseValue(const CruiseValue& sample, uint32_t now) {
  return sample.ttlMs != 0 && (uint32_t)(now - sample.receivedMs) < sample.ttlMs
             ? sample.value : -1;
}

// 导航页当前路段限速融合：优先使用高德导航下发限速，缺失时回退新鲜有效的 cr_lim（如红绿灯领航路段限速）
constexpr int32_t effectiveNavSpeedLimit(int32_t navLimit,
                                         const CruiseValue& cruiseLimit,
                                         uint32_t now) {
  if (navLimit >= 1 && navLimit <= 200) return navLimit;
  const int32_t cr = cruiseValue(cruiseLimit, now);
  return (cr >= 1 && cr <= 200) ? cr : -1;
}

struct CruiseOverspeed {
  bool tracking = false;
  bool alert = false;
  int32_t limit = -1;
  uint32_t sinceMs = 0;
};

constexpr bool cruiseUpdateOverspeed(CruiseOverspeed& state, int32_t speedTenths,
                                     int32_t limitKph, uint32_t now) {
  // 明显超速阈值：达到限速 1.10×（+10%）持续 2 秒才将车速数字标红，刚超一点保持白色
  if (speedTenths < 0 || limitKph <= 0 || speedTenths < limitKph * 11) {
    state = CruiseOverspeed{};
    return false;
  }
  if (!state.tracking || state.limit != limitKph) {
    state.tracking = true;
    state.limit = limitKph;
    state.sinceMs = now;
    state.alert = false;
  } else if ((uint32_t)(now - state.sinceMs) >= 2000u) {
    state.alert = true;
  }
  return state.alert;
}

constexpr int32_t cruiseOverspeedExcessTenths(int32_t speedTenths, int32_t limitKph) {
  if (speedTenths < 0 || limitKph <= 0) return 0;
  const int32_t excess = speedTenths - limitKph * 10;
  return excess > 0 ? excess : 0;
}

constexpr uint8_t cruiseOverspeedTargetIntensity(int32_t speedTenths, int32_t limitKph) {
  const int32_t excess = cruiseOverspeedExcessTenths(speedTenths, limitKph);
  if (excess <= 0) return 0u;
  // 按限速值 1.15×（超速 15%）做平方缓升映射：刚超限速极淡（10），接近 1.15× 达最亮（255）
  int32_t fullScale = (limitKph * 3 + 1) / 2;  // 15% over limit (in 0.1 km/h units)
  if (fullScale < 30) fullScale = 30;
  const uint32_t clamped = (uint32_t)(excess >= fullScale ? fullScale : excess);
  const uint32_t span = (uint32_t)fullScale;
  return (uint8_t)(10u + (clamped * clamped * 245u) / (span * span));
}

constexpr uint8_t cruiseOverspeedRampStep(uint8_t current, uint8_t target, uint32_t dtMs) {
  if (current == target || dtMs == 0u) return current;
  if (dtMs > 500u) dtMs = 500u;
  if (target > current) {
    uint32_t step = (dtMs * 140u) / 1000u;
    if (step == 0u) step = 1u;
    const uint32_t next = (uint32_t)current + step;
    return next >= target ? target : (uint8_t)next;
  }
  uint32_t step = (dtMs * 220u) / 1000u;
  if (step == 0u) step = 1u;
  return step >= current || (uint32_t)current - step <= target
             ? target
             : (uint8_t)((uint32_t)current - step);
}

enum class CruiseButtonEvent : uint8_t { None, Pressed, ShortRelease, LongHold };
struct CruiseButton {
  bool initialized = false;
  bool rawDown = false;
  bool stableDown = false;
  bool armed = false;
  bool consumed = false;
  uint32_t rawChangedMs = 0;
  uint32_t pressedAtMs = 0;
};

constexpr CruiseButtonEvent cruiseButtonUpdate(CruiseButton& state, bool down,
                                               uint32_t now) {
  if (!state.initialized) {
    state.initialized = true;
    state.rawDown = state.stableDown = down;
    state.rawChangedMs = now;
    state.armed = !down;
    return CruiseButtonEvent::None;
  }
  if (down != state.rawDown) {
    state.rawDown = down;
    state.rawChangedMs = now;
  }
  if (state.stableDown != state.rawDown &&
      (uint32_t)(now - state.rawChangedMs) >= 30u) {
    state.stableDown = state.rawDown;
    if (!state.armed) {
      if (!state.stableDown) state.armed = true;
      return CruiseButtonEvent::None;
    }
    if (state.stableDown) {
      state.pressedAtMs = state.rawChangedMs;
      state.consumed = false;
      return CruiseButtonEvent::Pressed;
    }
    const uint32_t held = (uint32_t)(state.rawChangedMs - state.pressedAtMs);
    if (!state.consumed && held >= 3000u) {
      state.consumed = true;
      return CruiseButtonEvent::LongHold;
    }
    if (!state.consumed && held >= 30u && held < 900u) {
      state.consumed = true;
      return CruiseButtonEvent::ShortRelease;
    }
  }
  if (state.armed && state.stableDown && state.rawDown && !state.consumed &&
      (uint32_t)(now - state.pressedAtMs) >= 3000u) {
    state.consumed = true;
    return CruiseButtonEvent::LongHold;
  }
  return CruiseButtonEvent::None;
}
