#include "live_map_render.h"

#include <Arduino.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "board_pins.h"
#include "fb_gfx.h"
#include "navi_bitmap.h"
#include "navi_icons.h"
#include "navi_text.h"
#include "ui_round.h"

// Native 466x466 AMOLED center & circular clip radius
static constexpr int LM_CX = PANEL_CX;
static constexpr int LM_CY = PANEL_CY;
static constexpr int LM_CLIP_R = 228;
static constexpr long LM_CLIP_R2 = (long)LM_CLIP_R * LM_CLIP_R;
static constexpr float kUiScaleF = (float)UI_SCALE_N / (float)UI_SCALE_D;

static uint16_t* s_lmFb = nullptr;
static int16_t s_clipSpan[PANEL_H];
static bool s_clipLutReady = false;

static void lmEnsureClipLut() {
  if (s_clipLutReady) return;
  for (int y = 0; y < PANEL_H; ++y) {
    const long dy = y - LM_CY;
    const long span2 = LM_CLIP_R2 - dy * dy;
    s_clipSpan[y] = (span2 > 0) ? (int16_t)sqrtf((float)span2) : -1;
  }
  s_clipLutReady = true;
}

static inline float lmWrap180(float deg) {
  float d = fmodf(deg + 180.0f, 360.0f);
  if (d < 0.0f) d += 360.0f;
  return d - 180.0f;
}

static inline float lmWrap360(float deg) {
  float d = fmodf(deg, 360.0f);
  if (d < 0.0f) d += 360.0f;
  return d;
}

// ---------------------------------------------------------------------------
// 33fps Unified 2D SE(2) Cruise-Control Smooth Monotonic Motion (Zero Pause / Zero Pull-Back):
// - Forward motion: exact Android displacement (stepRightDm, stepFwdDm) with 1.00x smooth
//   velocity estimation (0.72/0.28 EMA), wide 260px forward glide headroom (matches Android
//   -320px pre-buffer), and bounded proportional velocity servo ([0.62x .. 1.48x]) so the
//   road network NEVER hits a glide wall, NEVER slams brakes to 0.25x, NEVER surges 3.5x,
//   and NEVER pulls backwards!
// - Scale transitions: smooth dispScaleRatio blending across ppm changes (zero accordion jump).
// - Rotation: steady 260 deg/s linear sweep (>22 deg) + linear-in-time decel (<=22 deg),
//   with ZERO angular-velocity extrapolation overshoot on turn exits.
// ---------------------------------------------------------------------------
static constexpr float kMaxGlideFwdPx = 260.0f;

struct LiveMapMotionPose {
  float dispHdg = 0.0f;
  float dispRightPx = 0.0f;
  float dispFwdPx = 0.0f;
  float dispScaleRatio = 1.0f;
};

struct LiveMapMotionState {
  bool initialized = false;
  uint8_t lastSeq = 0xFFu;
  uint32_t lastPktMs = 0u;
  uint32_t lastDeltaPktMs = 0u;
  uint32_t lastStepMs = 0u;
  float prevPktHdg = 0.0f;
  float prevPktPpm = 0.72f;
  float targetHdg = 0.0f;
  float dispHdg = 0.0f;
  float dispScaleRatio = 1.0f;  // smooth scale handoff across ppm changes (decays -> 1.0)
  float estFwdPxPerSec = 0.0f;  // smooth forward pixel velocity (matches BOTH real & high-speed sim!)
  float glideFwdPx = 0.0f;      // forward advance since current position anchor
  float resRightPx = 0.0f;      // lateral residual (decays smoothly -> 0)
  float resFwdPx = 0.0f;        // longitudinal residual absorbed smoothly via [0.62x..1.48x] servo
};
static LiveMapMotionState s_mot;

static void lmMotionIngest(const LiveMapFrame& frame, uint32_t now) {
  if (!frame.valid || frame.headingTenths >= 3600u) return;
  if (s_mot.initialized && frame.seq == s_mot.lastSeq) return;

  const float pktHdg = (float)frame.headingTenths * 0.1f;
  const float pktPpm = (frame.scalePpmX100 >= 10u && frame.scalePpmX100 <= 500u)
      ? ((float)frame.scalePpmX100 * 0.01f) : 0.72f;
  const float speedFwdPxSec = ((float)frame.speedTenths / 36.0f) * pktPpm;

  if (!s_mot.initialized || (uint32_t)(now - s_mot.lastPktMs) > 3500u) {
    s_mot.initialized = true;
    s_mot.lastSeq = frame.seq;
    s_mot.lastPktMs = now;
    s_mot.lastDeltaPktMs = now;
    s_mot.lastStepMs = now;
    s_mot.prevPktHdg = pktHdg;
    s_mot.prevPktPpm = pktPpm;
    s_mot.targetHdg = pktHdg;
    s_mot.dispHdg = pktHdg;
    s_mot.dispScaleRatio = 1.0f;
    s_mot.estFwdPxPerSec = (frame.speedTenths >= 20u) ? speedFwdPxSec : 0.0f;
    s_mot.glideFwdPx = 0.0f;
    s_mot.resRightPx = 0.0f;
    s_mot.resFwdPx = 0.0f;
    return;
  }

  // Smoothly absorb any dynamic speed-zoom ppm change so the road network never stretches/snaps
  const float ppmRatio = (s_mot.prevPktPpm > 0.05f) ? (pktPpm / s_mot.prevPktPpm) : 1.0f;
  if (ppmRatio > 0.65f && ppmRatio < 1.55f && fabsf(ppmRatio - 1.0f) > 0.005f) {
    s_mot.dispScaleRatio *= (1.0f / ppmRatio);
    if (s_mot.dispScaleRatio < 0.65f) s_mot.dispScaleRatio = 0.65f;
    if (s_mot.dispScaleRatio > 1.55f) s_mot.dispScaleRatio = 1.55f;
  }

  const float dHdg = lmWrap180(pktHdg - s_mot.prevPktHdg);
  const float dRad = dHdg * 0.0174532925f;
  const float cs = cosf(dRad), sn = sinf(dRad);
  const float oldRight = s_mot.resRightPx * ppmRatio;
  const float oldFwd = (s_mot.glideFwdPx + s_mot.resFwdPx) * ppmRatio;
  const float prevInNewRight = oldRight * cs - oldFwd * sn;
  const float prevInNewFwd   = oldRight * sn + oldFwd * cs;

  if (frame.samePosRefresh && !frame.hasStepDelta) {
    // Non-position refresh (heading turn / lamp / zoom / keepalive at same anchor):
    // preserve exact visual glide in rotated frame and NEVER zero out forward velocity!
    float gFwd = (prevInNewFwd > 0.0f) ? prevInNewFwd : 0.0f;
    if (gFwd > kMaxGlideFwdPx) gFwd = kMaxGlideFwdPx;
    float rFwd = (prevInNewFwd < 0.0f) ? prevInNewFwd : 0.0f;
    if (rFwd < -240.0f) rFwd = -240.0f;
    float rRight = prevInNewRight;
    if (rRight > 60.0f) rRight = 60.0f;
    if (rRight < -60.0f) rRight = -60.0f;
    s_mot.glideFwdPx = gFwd;
    s_mot.resFwdPx = rFwd;
    s_mot.resRightPx = rRight;
    if (frame.speedTenths < 15u) {
      s_mot.estFwdPxPerSec = 0.0f;
    }
  } else if (frame.hasStepDelta) {
    // Exact SE(2) packet handoff from last dispatched position anchor -> zero snap!
    const uint32_t dtDeltaMs = (uint32_t)(now - s_mot.lastDeltaPktMs);
    const float dtDelta = (dtDeltaMs < 100u) ? 0.10f
        : ((dtDeltaMs > 3000u) ? 3.0f : (float)dtDeltaMs * 0.001f);
    const float stepRightPx = (float)frame.stepRightDm * 0.1f * pktPpm;
    const float stepFwdPx   = (float)frame.stepFwdDm   * 0.1f * pktPpm;

    float newResRight = prevInNewRight - stepRightPx;
    float newResFwd   = prevInNewFwd   - stepFwdPx;
    // Only reset on genuine teleport (>340 logical px); otherwise absorb seamlessly via velocity servo
    if (newResRight * newResRight + newResFwd * newResFwd > 340.0f * 340.0f) {
      newResRight = 0.0f;
      newResFwd = 0.0f;
    }
    if (newResRight > 60.0f) newResRight = 60.0f;
    if (newResRight < -60.0f) newResRight = -60.0f;
    if (newResFwd > 140.0f) newResFwd = 140.0f;
    if (newResFwd < -240.0f) newResFwd = -240.0f;
    s_mot.glideFwdPx = 0.0f;
    s_mot.resRightPx = newResRight;
    s_mot.resFwdPx   = newResFwd;

    // 1.00x steady velocity tracking (0.72/0.28 EMA dampens BLE arrival jitter & supports 200km/h sim!)
    if (dtDeltaMs >= 100u && dtDeltaMs <= 3000u) {
      float measRate = (stepFwdPx > 0.0f) ? (stepFwdPx / dtDelta) : 0.0f;
      float targetRate = 0.0f;
      if (frame.speedTenths <= 1850u) {
        if (speedFwdPxSec >= 1.0f) {
          const float lo = speedFwdPxSec * 0.65f;
          const float hi = speedFwdPxSec * 1.25f;
          if (measRate < lo) measRate = lo;
          if (measRate > hi) measRate = hi;
        }
        targetRate = measRate;
      } else {
        // High-speed simulation (e.g. 200 km/h AMap sim): allow up to 280 logical px/s without starving glide
        if (measRate > 280.0f) measRate = 280.0f;
        if (speedFwdPxSec > 1.0f && measRate < speedFwdPxSec * 0.70f) {
          measRate = speedFwdPxSec * 0.70f;
        }
        targetRate = measRate;
      }
      if (frame.speedTenths < 15u && stepFwdPx < 1.5f) {
        s_mot.estFwdPxPerSec = 0.0f;
      } else if (s_mot.estFwdPxPerSec < 0.5f) {
        s_mot.estFwdPxPerSec = targetRate;
      } else {
        s_mot.estFwdPxPerSec = s_mot.estFwdPxPerSec * 0.72f + targetRate * 0.28f;
      }
    } else {
      s_mot.estFwdPxPerSec = (frame.speedTenths >= 20u) ? speedFwdPxSec : 0.0f;
    }
    s_mot.lastDeltaPktMs = now;
  } else {
    // Discontinuity (source switch / teleport / legacy packet without step flags): clean reset
    s_mot.glideFwdPx = 0.0f;
    s_mot.resRightPx = 0.0f;
    s_mot.resFwdPx = 0.0f;
    s_mot.estFwdPxPerSec = (frame.speedTenths >= 20u) ? speedFwdPxSec : 0.0f;
    s_mot.lastDeltaPktMs = now;
  }

  s_mot.lastSeq = frame.seq;
  s_mot.lastPktMs = now;
  s_mot.prevPktHdg = pktHdg;
  s_mot.prevPktPpm = pktPpm;
  s_mot.targetHdg = pktHdg;
}

bool liveMapMotionActive(const LiveMapFrame& frame, uint32_t now) {
  if (!liveMapIsFresh(frame, now) || frame.headingTenths >= 3600u) return false;
  lmMotionIngest(frame, now);
  if (!s_mot.initialized) return false;
  const float sinceDelta = (float)(uint32_t)(now - s_mot.lastDeltaPktMs) * 0.001f;
  const float errAbs = fabsf(lmWrap180(s_mot.targetHdg - s_mot.dispHdg));
  if (errAbs >= 0.20f) return true;
  if (fabsf(s_mot.dispScaleRatio - 1.0f) >= 0.004f) return true;
  if (s_mot.estFwdPxPerSec >= 1.0f && sinceDelta < 2.6f && s_mot.glideFwdPx < kMaxGlideFwdPx - 0.5f) return true;
  if (fabsf(s_mot.resRightPx) >= 0.35f) return true;
  if (s_mot.resFwdPx <= -0.35f) return true;
  if (s_mot.resFwdPx > 18.0f && s_mot.estFwdPxPerSec < 0.5f) return true;
  return false;
}

static LiveMapMotionPose lmMotionStep(const LiveMapFrame& frame, uint32_t now, float fallbackHdg) {
  LiveMapMotionPose out;
  out.dispHdg = fallbackHdg;
  out.dispScaleRatio = 1.0f;
  if (!frame.valid || frame.headingTenths >= 3600u) return out;
  lmMotionIngest(frame, now);
  if (!s_mot.initialized) return out;

  const uint32_t dtMs = (uint32_t)(now - s_mot.lastStepMs);
  s_mot.lastStepMs = now;
  float dt = (float)dtMs * 0.001f;
  if (dt < 0.001f) dt = 0.001f;
  if (dt > 0.08f) dt = 0.08f;

  // Pure linear rotation tracking toward targetHdg (ZERO angular-rate extrapolation overshoot!)
  const float err = lmWrap180(s_mot.targetHdg - s_mot.dispHdg);
  const float errAbs = fabsf(err);
  static constexpr float kVLin = 260.0f;
  static constexpr float kDDecel = 22.0f;
  static constexpr float kADecel = (kVLin * kVLin) / (2.0f * kDDecel);

  if (errAbs <= 0.08f) {
    s_mot.dispHdg = s_mot.targetHdg;
  } else {
    const float spd = (errAbs >= kDDecel) ? kVLin : sqrtf(2.0f * kADecel * errAbs);
    float step = (err >= 0.0f ? spd : -spd) * dt;
    if (fabsf(step) >= errAbs) step = err;
    s_mot.dispHdg = lmWrap360(s_mot.dispHdg + step);
  }

  // Smooth scale transition across dynamic ppm changes
  if (fabsf(s_mot.dispScaleRatio - 1.0f) > 0.003f) {
    s_mot.dispScaleRatio += (1.0f - s_mot.dispScaleRatio) * (1.0f - expf(-dt / 0.25f));
    if (fabsf(s_mot.dispScaleRatio - 1.0f) <= 0.003f) s_mot.dispScaleRatio = 1.0f;
  }

  // Cruise-control bounded velocity servo:
  // Keeps visual forward rate strictly within [0.62x .. 1.48x] of estFwdPxPerSec
  // -> ZERO hard pause (0x), ZERO 75% brake stutter (0.25x), ZERO 3.5x lurch, ZERO backward pull!
  const float sinceDelta = (float)(uint32_t)(now - s_mot.lastDeltaPktMs) * 0.001f;
  const float coast = (sinceDelta <= 1.50f) ? 1.0f : ((sinceDelta < 2.60f) ? ((2.60f - sinceDelta) / 1.10f) : 0.0f);
  const float baseRate = s_mot.estFwdPxPerSec * coast;
  const float fwdStep = baseRate * dt;
  s_mot.glideFwdPx += fwdStep;

  if (s_mot.resFwdPx > 0.0f) {
    if (baseRate > 0.5f) {
      // Gently ease visual speed down to at lowest 0.62x so real fix catches up imperceptibly
      float corrRate = s_mot.resFwdPx / 0.65f;
      const float maxBrake = baseRate * 0.38f;
      if (corrRate > maxBrake) corrRate = maxBrake;
      const float dec = corrRate * dt;
      s_mot.resFwdPx = (dec >= s_mot.resFwdPx) ? 0.0f : (s_mot.resFwdPx - dec);
    } else if (s_mot.resFwdPx > 18.0f) {
      s_mot.resFwdPx *= expf(-dt / 0.65f);
    }
    if (s_mot.resFwdPx < 0.08f) s_mot.resFwdPx = 0.0f;
  } else if (s_mot.resFwdPx < 0.0f) {
    // Gently catch up at most +48% above cruise speed (or bounded slow floor when stopped)
    float corrRate = (-s_mot.resFwdPx) / 0.65f;
    float maxBoost = baseRate * 0.48f + 22.0f;
    if (-s_mot.resFwdPx > 80.0f && maxBoost < 110.0f) maxBoost = 110.0f;
    if (corrRate > maxBoost) corrRate = maxBoost;
    const float inc = corrRate * dt;
    s_mot.resFwdPx = (inc >= -s_mot.resFwdPx) ? 0.0f : (s_mot.resFwdPx + inc);
    if (s_mot.resFwdPx > -0.08f) s_mot.resFwdPx = 0.0f;
  }
  if (s_mot.glideFwdPx > kMaxGlideFwdPx) s_mot.glideFwdPx = kMaxGlideFwdPx;
  if (s_mot.glideFwdPx < 0.0f) s_mot.glideFwdPx = 0.0f;

  // Smooth lateral absorption
  s_mot.resRightPx *= expf(-dt / 0.35f);
  if (fabsf(s_mot.resRightPx) < 0.08f) s_mot.resRightPx = 0.0f;

  out.dispHdg = s_mot.dispHdg;
  out.dispRightPx = s_mot.resRightPx;
  out.dispFwdPx = s_mot.glideFwdPx + s_mot.resFwdPx;
  out.dispScaleRatio = s_mot.dispScaleRatio;
  return out;
}

// Tiny PSRAM RGB565+Alpha8 sprite helper with per-row tight [rowMin..rowMax] span bounds
// (skips ~75-90% empty alpha==0 PSRAM reads during 35fps blit!)
struct LmSprite {
  uint16_t* rgb = nullptr;
  uint8_t* alpha = nullptr;
  int16_t* rowMin = nullptr;
  int16_t* rowMax = nullptr;
  int w = 0;
  int h = 0;
};

static bool lmSpriteAlloc(LmSprite& sp, int w, int h) {
  if (sp.rgb && sp.alpha && sp.rowMin && sp.rowMax && sp.w == w && sp.h == h) return true;
  if (sp.rgb) { free(sp.rgb); sp.rgb = nullptr; }
  if (sp.alpha) { free(sp.alpha); sp.alpha = nullptr; }
  if (sp.rowMin) { free(sp.rowMin); sp.rowMin = nullptr; }
  if (sp.rowMax) { free(sp.rowMax); sp.rowMax = nullptr; }
  const size_t n = (size_t)w * (size_t)h;
  sp.rgb = (uint16_t*)ps_malloc(n * sizeof(uint16_t));
  sp.alpha = (uint8_t*)ps_malloc(n * sizeof(uint8_t));
  sp.rowMin = (int16_t*)malloc((size_t)h * sizeof(int16_t));
  sp.rowMax = (int16_t*)malloc((size_t)h * sizeof(int16_t));
  if (!sp.rgb || !sp.alpha || !sp.rowMin || !sp.rowMax) {
    if (sp.rgb) { free(sp.rgb); sp.rgb = nullptr; }
    if (sp.alpha) { free(sp.alpha); sp.alpha = nullptr; }
    if (sp.rowMin) { free(sp.rowMin); sp.rowMin = nullptr; }
    if (sp.rowMax) { free(sp.rowMax); sp.rowMax = nullptr; }
    sp.w = sp.h = 0;
    return false;
  }
  sp.w = w;
  sp.h = h;
  for (int y = 0; y < h; ++y) { sp.rowMin[y] = (int16_t)w; sp.rowMax[y] = -1; }
  return true;
}

static inline void lmSpriteClear(LmSprite& sp) {
  if (!sp.rgb || !sp.alpha) return;
  const size_t n = (size_t)sp.w * (size_t)sp.h;
  memset(sp.rgb, 0, n * sizeof(uint16_t));
  memset(sp.alpha, 0, n);
  if (sp.rowMin && sp.rowMax) {
    for (int y = 0; y < sp.h; ++y) { sp.rowMin[y] = (int16_t)sp.w; sp.rowMax[y] = -1; }
  }
}

static inline void lmSpriteOver(LmSprite& sp, int sx, int sy, uint16_t srcC, uint32_t srcA) {
  if (srcA == 0u || sx < 0 || sy < 0 || sx >= sp.w || sy >= sp.h) return;
  if (srcA > 255u) srcA = 255u;
  if (sp.rowMin && sp.rowMax) {
    if (sx < sp.rowMin[sy]) sp.rowMin[sy] = (int16_t)sx;
    if (sx > sp.rowMax[sy]) sp.rowMax[sy] = (int16_t)sx;
  }
  const size_t idx = (size_t)sy * (size_t)sp.w + (size_t)sx;
  if (srcA == 255u || sp.alpha[idx] == 0u) {
    sp.rgb[idx] = srcC;
    sp.alpha[idx] = (uint8_t)srcA;
    return;
  }
  const uint32_t dstA = sp.alpha[idx];
  const uint32_t dstW = (dstA * (255u - srcA) + 127u) / 255u;
  const uint32_t outA = srcA + dstW;
  if (outA == 0u) return;
  const uint16_t dstC = sp.rgb[idx];
  const uint32_t dr = (dstC >> 11) & 0x1Fu, dg = (dstC >> 5) & 0x3Fu, db = dstC & 0x1Fu;
  const uint32_t sr = (srcC >> 11) & 0x1Fu, sg = (srcC >> 5) & 0x3Fu, sb = srcC & 0x1Fu;
  const uint32_t r = (sr * srcA + dr * dstW + outA / 2u) / outA;
  const uint32_t g = (sg * srcA + dg * dstW + outA / 2u) / outA;
  const uint32_t b = (sb * srcA + db * dstW + outA / 2u) / outA;
  sp.rgb[idx] = (uint16_t)((r << 11) | (g << 5) | b);
  sp.alpha[idx] = (uint8_t)(outA > 255u ? 255u : outA);
}

static inline uint16_t lmBlend565(uint16_t bg, uint16_t fg, uint32_t alpha255) {
  if (alpha255 == 0u) return bg;
  if (alpha255 >= 255u) return fg;
  const uint32_t inv = 255u - alpha255;
  const uint32_t br = (bg >> 11) & 0x1Fu, bg6 = (bg >> 5) & 0x3Fu, bb = bg & 0x1Fu;
  const uint32_t fr = (fg >> 11) & 0x1Fu, fg6 = (fg >> 5) & 0x3Fu, fb = fg & 0x1Fu;
  const uint32_t r  = (br  * inv + fr  * alpha255 + 127u) / 255u;
  const uint32_t g6 = (bg6 * inv + fg6 * alpha255 + 127u) / 255u;
  const uint32_t b  = (bb  * inv + fb  * alpha255 + 127u) / 255u;
  return (uint16_t)((r << 11) | (g6 << 5) | b);
}

static void lmSpriteBlit(const LmSprite& sp, int dstX0, int dstY0) {
  if (!sp.rgb || !sp.alpha || !sp.rowMin || !sp.rowMax) return;
  for (int sy = 0; sy < sp.h; ++sy) {
    int sx0 = sp.rowMin[sy];
    int sx1 = sp.rowMax[sy];
    if (sx0 > sx1) continue;
    const int py = dstY0 + sy;
    if (py < 0 || py >= PANEL_H) continue;
    const int rSpan = s_clipSpan[py];
    if (rSpan < 0) continue;
    const int clipL = LM_CX - rSpan;
    const int clipR = LM_CX + rSpan;
    if (dstX0 + sx0 < clipL) sx0 = clipL - dstX0;
    if (dstX0 + sx1 > clipR) sx1 = clipR - dstX0;
    if (sx0 > sx1) continue;
    uint16_t* row = s_lmFb + (size_t)py * PANEL_W + dstX0;
    const uint16_t* sRgb = sp.rgb + (size_t)sy * sp.w;
    const uint8_t* sAlp = sp.alpha + (size_t)sy * sp.w;
    for (int sx = sx0; sx <= sx1; ++sx) {
      const uint32_t a = sAlp[sx];
      if (a == 0u) continue;
      row[sx] = (a >= 255u) ? sRgb[sx] : lmBlend565(row[sx], sRgb[sx], a);
    }
  }
}

static inline void lmFillSpanClipped(int y, int x0, int x1, uint16_t c) {
  if (y < 0 || y >= PANEL_H) return;
  const int rSpan = s_clipSpan[y];
  if (rSpan < 0) return;
  const int clipL = LM_CX - rSpan;
  const int clipR = LM_CX + rSpan;
  if (x0 < clipL) x0 = clipL;
  if (x1 > clipR) x1 = clipR;
  if (x0 > x1) return;
  uint16_t* row = s_lmFb + (size_t)y * PANEL_W;
  int x = x0;
  if ((uintptr_t)(row + x) & 2u) {
    row[x++] = c;
  }
  const uint32_t pair = ((uint32_t)c << 16) | (uint32_t)c;
  uint32_t* p32 = (uint32_t*)(row + x);
  const int pairs = (x1 - x + 1) >> 1;
  for (int i = 0; i < pairs; ++i) p32[i] = pair;
  x += pairs << 1;
  if (x <= x1) row[x] = c;
}

static void lmFillTriFlat(float x0, float y0, float x1, float y1, float x2, float y2, uint16_t c) {
  auto swapV = [](float& ax, float& ay, float& bx, float& by) {
    float tx = ax; ax = bx; bx = tx;
    float ty = ay; ay = by; by = ty;
  };
  if (y0 > y1) swapV(x0, y0, x1, y1);
  if (y1 > y2) swapV(x1, y1, x2, y2);
  if (y0 > y1) swapV(x0, y0, x1, y1);
  const float totalH = y2 - y0;
  if (totalH < 0.01f) return;
  int iyStart = (int)ceilf(y0);
  int iyEnd = (int)floorf(y2);
  if (iyStart < 0) iyStart = 0;
  if (iyEnd >= PANEL_H) iyEnd = PANEL_H - 1;
  if (iyStart > iyEnd) return;

  const float invTotal = 1.0f / totalH;
  const float slope02 = (x2 - x0) * invTotal;
  const float hTop = y1 - y0;
  const float hBot = y2 - y1;
  const float slope01 = (hTop >= 0.01f) ? ((x1 - x0) / hTop) : 0.0f;
  const float slope12 = (hBot >= 0.01f) ? ((x2 - x1) / hBot) : 0.0f;
  const int iyMid = (int)floorf(y1);

  float xa = x0 + ((float)iyStart - y0) * slope02;
  const int topEnd = (iyMid < iyEnd) ? iyMid : iyEnd;
  if (hTop >= 0.01f && iyStart <= topEnd) {
    float xb = x0 + ((float)iyStart - y0) * slope01;
    for (int y = iyStart; y <= topEnd; ++y) {
      if (xa <= xb) lmFillSpanClipped(y, (int)xa, (int)(xb + 0.999f), c);
      else          lmFillSpanClipped(y, (int)xb, (int)(xa + 0.999f), c);
      xa += slope02;
      xb += slope01;
    }
  }
  const int botStart = (topEnd + 1 > iyStart) ? (topEnd + 1) : iyStart;
  if (hBot >= 0.01f && botStart <= iyEnd) {
    xa = x0 + ((float)botStart - y0) * slope02;
    float xb = x1 + ((float)botStart - y1) * slope12;
    for (int y = botStart; y <= iyEnd; ++y) {
      if (xa <= xb) lmFillSpanClipped(y, (int)xa, (int)(xb + 0.999f), c);
      else          lmFillSpanClipped(y, (int)xb, (int)(xa + 0.999f), c);
      xa += slope02;
      xb += slope12;
    }
  }
}

// Exact zero-overflow 33-level SWAR RGB565 alpha blender (a32 in 0..32, ~6 cycles, zero division)
static inline uint16_t lmBlend565Fast32(uint16_t bg, uint16_t fg, uint32_t a32) {
  if (a32 == 0u) return bg;
  if (a32 >= 32u) return fg;
  const uint32_t bg32 = ((uint32_t)bg | ((uint32_t)bg << 16)) & 0x07E0F81Fu;
  const uint32_t fg32 = ((uint32_t)fg | ((uint32_t)fg << 16)) & 0x07E0F81Fu;
  const uint32_t res = ((bg32 * (32u - a32) + fg32 * a32 + 0x02008010u) >> 5) & 0x07E0F81Fu;
  return (uint16_t)(res | (res >> 16));
}

// ---------------------------------------------------------------------------
// Sub-Pixel Vector Curve Cache + Analytical Anti-Aliased Miter-Quad Renderer
// 1) Runs polyline re-chaining & circular-exact Centripetal Catmull-Rom curve
//    subdivision ONCE per BLE packet (~1Hz, <0.15ms), turning coarse 3-chord
//    ramps into true smooth circular arcs while keeping T-junctions & 90-deg
//    city corners crisp and pinned.
// 2) Renders entire road/route polylines at 35fps using exact floating-point
//    sub-pixel signed-distance AA miter quads (zero seam cracks, zero joint
//    double-blending dots, 32-bit solid interior spans + 6-cycle SWAR AA edges).
// ---------------------------------------------------------------------------
struct LmPtF {
  float x;
  float y;
};

static constexpr int kLmMaxChains = 96;
static constexpr int kLmMaxCurvePts = 960;

struct LmCurveChain {
  uint16_t startIdx;
  uint16_t count;
  uint8_t roadClass; // 0..3 roads, 4..6 route
  bool closed;
};

struct LmCurveCache {
  bool valid = false;
  uint8_t seq = 0xFFu;
  int chainCount = 0;
  int ptCount = 0;
  LmCurveChain chains[kLmMaxChains] = {};
  LmPtF pts[kLmMaxCurvePts] = {};
};
static LmCurveCache s_curveCache;

static inline bool lmPtsClose(const LmPtF& a, const LmPtF& b, float tol2) {
  const float dx = a.x - b.x;
  const float dy = a.y - b.y;
  return (dx * dx + dy * dy) <= tol2;
}

static void lmSubdivideAndStoreChain(const LmPtF* rawPts, int rawN, uint8_t roadClass, bool closed) {
  if (rawN < 2 || s_curveCache.chainCount >= kLmMaxChains) return;
  if (s_curveCache.ptCount + 2 > kLmMaxCurvePts) return;

  // Step 1: Long-straight transition guard so long straight avenues NEVER bow before a curved ramp
  static constexpr int kMaxWork = 96;
  static LmPtF W[kMaxWork];
  static float segLen[kMaxWork];
  static LmPtF segU[kMaxWork];
  int m = 0;

  if (rawN == 2) {
    W[0] = rawPts[0];
    W[1] = rawPts[1];
    m = 2;
  } else {
    const int nSeg = rawN - 1;
    for (int i = 0; i < nSeg && i < kMaxWork; ++i) {
      const float dx = rawPts[i + 1].x - rawPts[i].x;
      const float dy = rawPts[i + 1].y - rawPts[i].y;
      const float l = sqrtf(dx * dx + dy * dy);
      segLen[i] = l;
      if (l > 1e-4f) {
        segU[i] = {dx / l, dy / l};
      } else {
        segU[i] = {1.0f, 0.0f};
      }
    }

    const float minCurveCos = (roadClass == 0u) ? 0.42f : 0.12f;
    auto isCurvedVertex = [&](int vi) -> bool {
      int pIdx = vi - 1;
      int nIdx = vi;
      if (closed) {
        if (pIdx < 0) pIdx = nSeg - 1;
        if (nIdx >= nSeg) nIdx = 0;
      } else {
        if (pIdx < 0 || nIdx >= nSeg) return false;
      }
      if (segLen[pIdx] < 0.5f || segLen[nIdx] < 0.5f) return false;
      const float c = segU[pIdx].x * segU[nIdx].x + segU[pIdx].y * segU[nIdx].y;
      return (c >= minCurveCos && c <= 0.9980f); // ~3.6 deg .. 83 deg smooth arc; keep 90 deg corners crisp
    };

    for (int i = 0; i < nSeg && m < kMaxWork - 3; ++i) {
      W[m++] = rawPts[i];
      const float L = segLen[i];
      if (L < 3.0f) continue;

      float dStart = -1.0f;
      if ((i > 0 || closed) && isCurvedVertex(i)) {
        const float Lprev = segLen[(i == 0) ? (nSeg - 1) : (i - 1)];
        if (L > 1.85f * Lprev && Lprev >= 1.5f) {
          float pin = Lprev * 1.15f;
          if (pin > L * 0.35f) pin = L * 0.35f;
          dStart = pin;
        }
      }
      float dEnd = -1.0f;
      if ((i + 1 < nSeg || closed) && isCurvedVertex(i + 1)) {
        const float Lnext = segLen[(i + 1 >= nSeg) ? 0 : (i + 1)];
        if (L > 1.85f * Lnext && Lnext >= 1.5f) {
          float pin = Lnext * 1.15f;
          if (pin > L * 0.35f) pin = L * 0.35f;
          dEnd = L - pin;
        }
      }
      if (dStart > 0.0f && dEnd > 0.0f && dStart >= dEnd - 1.0f) {
        const float mid = L * 0.5f;
        W[m++] = {rawPts[i].x + segU[i].x * mid, rawPts[i].y + segU[i].y * mid};
      } else {
        if (dStart > 0.0f && m < kMaxWork - 2) {
          W[m++] = {rawPts[i].x + segU[i].x * dStart, rawPts[i].y + segU[i].y * dStart};
        }
        if (dEnd > 0.0f && m < kMaxWork - 2) {
          W[m++] = {rawPts[i].x + segU[i].x * dEnd, rawPts[i].y + segU[i].y * dEnd};
        }
      }
    }
    if (m < kMaxWork) W[m++] = rawPts[rawN - 1];
  }

  // Step 2: Compute centripetal chord-weighted smooth tangents on W[0..m-1]
  const int wSeg = m - 1;
  static float wLen[kMaxWork];
  static LmPtF wU[kMaxWork];
  static LmPtF tanV[kMaxWork];
  static bool isSmooth[kMaxWork];

  for (int i = 0; i < wSeg; ++i) {
    const float dx = W[i + 1].x - W[i].x;
    const float dy = W[i + 1].y - W[i].y;
    const float l = sqrtf(dx * dx + dy * dy);
    wLen[i] = l;
    wU[i] = (l > 1e-4f) ? LmPtF{dx / l, dy / l} : LmPtF{1.0f, 0.0f};
  }
  for (int k = 0; k < m; ++k) {
    isSmooth[k] = false;
    tanV[k] = (k < wSeg) ? wU[k] : wU[wSeg - 1];
  }

  const float minCornerCos = (roadClass == 0u) ? 0.42f : 0.12f; // Keep minor/90-deg city corners crisp; smooth sweeping ramps & U-turns!
  for (int k = 0; k < m; ++k) {
    int pIdx = k - 1;
    int nIdx = k;
    if (closed) {
      if (k == m - 1) continue; // duplicate of vertex 0
      if (pIdx < 0) pIdx = wSeg - 1;
    } else {
      if (k == 0 || k == m - 1) continue;
    }
    if (wLen[pIdx] < 0.5f || wLen[nIdx] < 0.5f) continue;
    const float c = wU[pIdx].x * wU[nIdx].x + wU[pIdx].y * wU[nIdx].y;
    if (c < minCornerCos) continue; // sharp street block corner: preserve crisp corner
    const float wp = sqrtf(wLen[pIdx]);
    const float wn = sqrtf(wLen[nIdx]);
    const float tx = wU[pIdx].x * wn + wU[nIdx].x * wp;
    const float ty = wU[pIdx].y * wn + wU[nIdx].y * wp;
    const float tl = sqrtf(tx * tx + ty * ty);
    if (tl > 1e-4f) {
      tanV[k] = {tx / tl, ty / tl};
      isSmooth[k] = true;
    }
  }
  if (closed) {
    tanV[m - 1] = tanV[0];
    isSmooth[m - 1] = isSmooth[0];
  } else if (m >= 3) {
    // Natural circular-continuation endpoint tangents so slip-ramp merges curve smoothly right from P0/Pm-1
    if (isSmooth[1]) {
      float tx = 2.0f * wU[0].x - tanV[1].x;
      float ty = 2.0f * wU[0].y - tanV[1].y;
      const float tl = sqrtf(tx * tx + ty * ty);
      if (tl > 1e-4f) {
        tx /= tl; ty /= tl;
        if (tx * wU[0].x + ty * wU[0].y >= 0.80f) {
          tanV[0] = {tx, ty};
          isSmooth[0] = true;
        }
      }
    }
    if (isSmooth[m - 2]) {
      float tx = 2.0f * wU[wSeg - 1].x - tanV[m - 2].x;
      float ty = 2.0f * wU[wSeg - 1].y - tanV[m - 2].y;
      const float tl = sqrtf(tx * tx + ty * ty);
      if (tl > 1e-4f) {
        tx /= tl; ty /= tl;
        if (tx * wU[wSeg - 1].x + ty * wU[wSeg - 1].y >= 0.80f) {
          tanV[m - 1] = {tx, ty};
          isSmooth[m - 1] = true;
        }
      }
    }
  }

  // Step 3: Exact circular-fidelity cubic Hermite subdivision into s_curveCache
  const int startIdx = s_curveCache.ptCount;
  s_curveCache.pts[s_curveCache.ptCount++] = W[0];

  for (int i = 0; i < wSeg; ++i) {
    const float L = wLen[i];
    if (L < 0.25f) continue;
    const LmPtF& P0 = W[i];
    const LmPtF& P1 = W[i + 1];
    const LmPtF& u = wU[i];
    const LmPtF m0 = isSmooth[i] ? tanV[i] : u;
    const LmPtF m1 = isSmooth[i + 1] ? tanV[i + 1] : u;

    float d0 = m0.x * u.x + m0.y * u.y;
    float d1 = m1.x * u.x + m1.y * u.y;
    if (d0 > 1.0f) d0 = 1.0f; else if (d0 < -1.0f) d0 = -1.0f;
    if (d1 > 1.0f) d1 = 1.0f; else if (d1 < -1.0f) d1 = -1.0f;
    const float turnDeg = (acosf(d0) + acosf(d1)) * 57.29578f;

    int steps = 1;
    if ((isSmooth[i] || isSmooth[i + 1]) && turnDeg >= 2.2f && L >= 2.5f) {
      steps = (int)ceilf(turnDeg / 5.0f);
      const int maxByLen = (int)ceilf(L / 2.2f);
      if (steps > maxByLen) steps = maxByLen;
      if (steps < 2) steps = 2;
      if (steps > 10) steps = 10;
    }

    const int room = kLmMaxCurvePts - s_curveCache.ptCount;
    if (room <= 0) break;
    if (steps > room) steps = room;

    if (steps <= 1) {
      s_curveCache.pts[s_curveCache.ptCount++] = P1;
    } else {
      // Exact circular-arc Hermite scale identity: 2 / (1 + cos(theta/2)) == 1 / cos^2(theta/4)
      float avgCos = 0.5f * (d0 + d1);
      if (avgCos < 0.55f) avgCos = 0.55f;
      float hScale = L * (2.0f / (1.0f + avgCos));
      if (hScale > L * 1.18f) hScale = L * 1.18f;
      const float m0x = m0.x * hScale, m0y = m0.y * hScale;
      const float m1x = m1.x * hScale, m1y = m1.y * hScale;
      for (int s = 1; s <= steps; ++s) {
        if (s == steps) {
          s_curveCache.pts[s_curveCache.ptCount++] = P1;
        } else {
          const float t = (float)s / (float)steps;
          const float t2 = t * t;
          const float t3 = t2 * t;
          const float h00 = 2.0f * t3 - 3.0f * t2 + 1.0f;
          const float h10 = t3 - 2.0f * t2 + t;
          const float h01 = -2.0f * t3 + 3.0f * t2;
          const float h11 = t3 - t2;
          s_curveCache.pts[s_curveCache.ptCount++] = {
              h00 * P0.x + h10 * m0x + h01 * P1.x + h11 * m1x,
              h00 * P0.y + h10 * m0y + h01 * P1.y + h11 * m1y
          };
        }
      }
    }
  }

  const int count = s_curveCache.ptCount - startIdx;
  if (count >= 2) {
    LmCurveChain& ch = s_curveCache.chains[s_curveCache.chainCount++];
    ch.startIdx = (uint16_t)startIdx;
    ch.count = (uint16_t)count;
    ch.roadClass = roadClass;
    ch.closed = closed && lmPtsClose(s_curveCache.pts[startIdx], s_curveCache.pts[startIdx + count - 1], 0.5f);
  } else {
    s_curveCache.ptCount = startIdx;
  }
}

static void lmBuildCurveGroup(const LiveMapFrame& frame, bool isRoute) {
  const float qScale = frame.subpixelQ2 ? 0.25f : 1.0f;
  const float tol2 = 0.65f * 0.65f;

  struct RawSegF {
    LmPtF a, b;
    uint8_t cls;
    bool used;
  };
  static RawSegF segs[LIVEMAP_MAX_SEGS];
  static LmPtF poly[LIVEMAP_MAX_SEGS + 2];
  int n = 0;
  for (uint8_t i = 0; i < frame.segCount; ++i) {
    const LiveMapSeg& s = frame.segs[i];
    const bool segIsRoute = (s.roadClass >= 4u && s.roadClass <= 6u);
    if (segIsRoute != isRoute) continue;
    const LmPtF a = {(float)s.sx1 * qScale, (float)s.sy1 * qScale};
    const LmPtF b = {(float)s.sx2 * qScale, (float)s.sy2 * qScale};
    if (lmPtsClose(a, b, 0.04f)) continue;
    segs[n++] = {a, b, s.roadClass, false};
  }
  if (n == 0) return;

  // For navigation route tracks (cls 4..6), preserve exact chronological order from vehicle forward
  // while chaining contiguous segments of identical traffic-color class for smooth curve subdivision.
  if (isRoute) {
    int i = 0;
    while (i < n) {
      const uint8_t cls = segs[i].cls;
      int pn = 0;
      poly[pn++] = segs[i].a;
      poly[pn++] = segs[i].b;
      ++i;
      while (i < n && segs[i].cls == cls && pn <= LIVEMAP_MAX_SEGS &&
             lmPtsClose(poly[pn - 1], segs[i].a, tol2)) {
        poly[pn++] = segs[i].b;
        ++i;
      }
      lmSubdivideAndStoreChain(poly, pn, cls, false);
    }
    return;
  }

  // For road networks (cls 0..3): compute vertex degree across ALL road classes so T-junctions &
  // cloverleaf ramp merges (degree >= 3) stay pinned while degree-2 curve bodies chain cleanly!
  auto vertexDegree = [&](const LmPtF& p) -> int {
    int deg = 0;
    for (int i = 0; i < n; ++i) {
      if (lmPtsClose(segs[i].a, p, tol2)) ++deg;
      if (lmPtsClose(segs[i].b, p, tol2)) ++deg;
    }
    return deg;
  };

  auto findNextUnused = [&](const LmPtF& endPt, uint8_t cls, bool& flipOut) -> int {
    for (int j = 0; j < n; ++j) {
      if (segs[j].used || segs[j].cls != cls) continue;
      if (lmPtsClose(segs[j].a, endPt, tol2)) { flipOut = false; return j; }
      if (lmPtsClose(segs[j].b, endPt, tol2)) { flipOut = true; return j; }
    }
    return -1;
  };

  // Pass 1: start from open endpoints / junctions (degree != 2) so open chains trace end-to-end
  // Pass 2: pick up any closed loops (roundabouts where every vertex has degree == 2)
  for (int pass = 0; pass < 2; ++pass) {
    for (int i = 0; i < n; ++i) {
      if (segs[i].used) continue;
      bool startFromB = false;
      if (pass == 0) {
        const int degA = vertexDegree(segs[i].a);
        const int degB = vertexDegree(segs[i].b);
        if (degA == 2 && degB == 2) continue;
        if (degA == 2 && degB != 2) startFromB = true;
      }
      const uint8_t cls = segs[i].cls;
      segs[i].used = true;
      int pn = 0;
      poly[pn++] = startFromB ? segs[i].b : segs[i].a;
      poly[pn++] = startFromB ? segs[i].a : segs[i].b;

      while (pn < LIVEMAP_MAX_SEGS + 1) {
        if (vertexDegree(poly[pn - 1]) != 2) break;
        bool flip = false;
        const int nxt = findNextUnused(poly[pn - 1], cls, flip);
        if (nxt < 0) break;
        segs[nxt].used = true;
        poly[pn++] = flip ? segs[nxt].a : segs[nxt].b;
        if (lmPtsClose(poly[pn - 1], poly[0], tol2)) break;
      }
      const bool isClosed = (pn >= 4) && lmPtsClose(poly[0], poly[pn - 1], tol2);
      lmSubdivideAndStoreChain(poly, pn, cls, isClosed);
    }
  }
}

static void lmEnsureCurveCache(const LiveMapFrame& frame) {
  if (s_curveCache.valid && s_curveCache.seq == frame.seq) return;
  s_curveCache.valid = true;
  s_curveCache.seq = frame.seq;
  s_curveCache.chainCount = 0;
  s_curveCache.ptCount = 0;
  if (!frame.valid || frame.segCount == 0u) return;
  lmBuildCurveGroup(frame, false); // road network (cls 0..3)
  lmBuildCurveGroup(frame, true);  // route ribbon (cls 4..6)
}

// Analytical sub-pixel AA half-disk endcap (strictly clipped to one side of seam -> zero double-blend!)
static void lmFillHalfDiskAA(float cx, float cy, float r, float fx, float fy,
                             bool wantBehind, uint16_t col) {
  const float rOuter = r + 0.5f;
  const float rInner = (r > 0.5f) ? (r - 0.5f) : 0.0f;
  const float rOuter2 = rOuter * rOuter;
  const float rInner2 = rInner * rInner;
  int y0 = (int)floorf(cy - rOuter - 0.5f);
  int y1 = (int)ceilf(cy + rOuter + 0.5f);
  if (y0 < 0) y0 = 0;
  if (y1 >= PANEL_H) y1 = PANEL_H - 1;
  if (y0 > y1) return;
  const int xMin0 = (int)floorf(cx - rOuter - 0.5f);
  const int xMax0 = (int)ceilf(cx + rOuter + 0.5f);

  for (int py = y0; py <= y1; ++py) {
    const int span = s_clipSpan[py];
    if (span < 0) continue;
    int x0 = LM_CX - span;
    int x1 = LM_CX + span;
    if (xMin0 > x0) x0 = xMin0;
    if (xMax0 < x1) x1 = xMax0;
    if (x0 > x1) continue;
    const float dy = ((float)py + 0.5f) - cy;
    const float dy2 = dy * dy;
    const float smBase = dy * fy;
    uint16_t* row = s_lmFb + (size_t)py * PANEL_W;
    for (int px = x0; px <= x1; ++px) {
      const float dx = ((float)px + 0.5f) - cx;
      const float sm = dx * fx + smBase;
      if (wantBehind ? (sm > 0.0f) : (sm <= 0.0f)) continue;
      const float d2 = dx * dx + dy2;
      if (d2 >= rOuter2) continue;
      if (d2 <= rInner2) {
        row[px] = col;
      } else {
        const float cov = rOuter - sqrtf(d2);
        if (cov > 0.0f) {
          const uint32_t a32 = (uint32_t)(cov * 32.0f + 0.5f);
          if (a32 >= 32u) row[px] = col;
          else if (a32 > 0u) row[px] = lmBlend565Fast32(row[px], col, a32);
        }
      }
    }
  }
}

// Analytical sub-pixel AA outer-wedge round join for rare sharp corners (> 68 deg)
static void lmFillCornerWedgeAA(float cx, float cy, float r,
                                float fPrevX, float fPrevY,
                                float fNextX, float fNextY,
                                uint16_t col) {
  const float rOuter = r + 0.5f;
  const float rInner = (r > 0.5f) ? (r - 0.5f) : 0.0f;
  const float rOuter2 = rOuter * rOuter;
  const float rInner2 = rInner * rInner;
  int y0 = (int)floorf(cy - rOuter - 0.5f);
  int y1 = (int)ceilf(cy + rOuter + 0.5f);
  if (y0 < 0) y0 = 0;
  if (y1 >= PANEL_H) y1 = PANEL_H - 1;
  if (y0 > y1) return;
  const int xMin0 = (int)floorf(cx - rOuter - 0.5f);
  const int xMax0 = (int)ceilf(cx + rOuter + 0.5f);

  for (int py = y0; py <= y1; ++py) {
    const int span = s_clipSpan[py];
    if (span < 0) continue;
    int x0 = LM_CX - span;
    int x1 = LM_CX + span;
    if (xMin0 > x0) x0 = xMin0;
    if (xMax0 < x1) x1 = xMax0;
    if (x0 > x1) continue;
    const float dy = ((float)py + 0.5f) - cy;
    const float dy2 = dy * dy;
    uint16_t* row = s_lmFb + (size_t)py * PANEL_W;
    for (int px = x0; px <= x1; ++px) {
      const float dx = ((float)px + 0.5f) - cx;
      // Strictly in the outer gap between previous end-seam (>0) and next start-seam (<=0)
      if (dx * fPrevX + dy * fPrevY <= 0.0f) continue;
      if (dx * fNextX + dy * fNextY > 0.0f) continue;
      const float d2 = dx * dx + dy2;
      if (d2 >= rOuter2) continue;
      if (d2 <= rInner2) {
        row[px] = col;
      } else {
        const float cov = rOuter - sqrtf(d2);
        if (cov > 0.0f) {
          const uint32_t a32 = (uint32_t)(cov * 32.0f + 0.5f);
          if (a32 >= 32u) row[px] = col;
          else if (a32 > 0u) row[px] = lmBlend565Fast32(row[px], col, a32);
        }
      }
    }
  }
}

// Analytical scanline AA miter-clipped thick segment strip with linear radius taper rA -> rB
// (zero seam cracks, zero joint overdraw, retains 32-bit solid interior spans for 35fps 3D!)
static void lmDrawSegStripTaperAA(const LmPtF& A, const LmPtF& B,
                                  float tx, float ty, float segLen,
                                  float nx, float ny, float rA, float rB,
                                  const LmPtF& M0, float mScale0, const LmPtF& F0,
                                  const LmPtF& M1, float mScale1, const LmPtF& F1,
                                  uint16_t col) {
  const float rMin = (rA < rB) ? rA : rB;
  const float rMax = (rA > rB) ? rA : rB;
  const float rPad0 = rA + 0.60f;
  const float rPad1 = rB + 0.60f;

  const float o0x = M0.x * (rPad0 * mScale0), o0y = M0.y * (rPad0 * mScale0);
  const float o1x = M1.x * (rPad1 * mScale1), o1y = M1.y * (rPad1 * mScale1);
  const float cx0 = A.x + o0x, cy0 = A.y + o0y;
  const float cx1 = A.x - o0x, cy1 = A.y - o0y;
  const float cx2 = B.x + o1x, cy2 = B.y + o1y;
  const float cx3 = B.x - o1x, cy3 = B.y - o1y;

  float minX = cx0; if (cx1 < minX) minX = cx1; if (cx2 < minX) minX = cx2; if (cx3 < minX) minX = cx3;
  float maxX = cx0; if (cx1 > maxX) maxX = cx1; if (cx2 > maxX) maxX = cx2; if (cx3 > maxX) maxX = cx3;
  if (maxX < 0.0f || minX >= (float)PANEL_W) return;

  float minY = cy0; if (cy1 < minY) minY = cy1; if (cy2 < minY) minY = cy2; if (cy3 < minY) minY = cy3;
  float maxY = cy0; if (cy1 > maxY) maxY = cy1; if (cy2 > maxY) maxY = cy2; if (cy3 > maxY) maxY = cy3;
  int yStart = (int)floorf(minY);
  int yEnd = (int)ceilf(maxY);
  if (yStart < 0) yStart = 0;
  if (yEnd >= PANEL_H) yEnd = PANEL_H - 1;
  if (yStart > yEnd) return;

  const float dR = rB - rA;
  const bool tapered = (fabsf(dR) > 0.015f) && (segLen > 0.5f);
  const float invL = tapered ? (1.0f / segLen) : 0.0f;
  const float rDx = tapered ? (dR * tx * invL) : 0.0f;
  const float aPos = nx - rDx;
  const float aNeg = -nx - rDx;
  const float absNx = fabsf(nx);
  const float invNx = (absNx > 1e-5f) ? (1.0f / nx) : 0.0f;
  const float absF0x = fabsf(F0.x);
  const float invF0x = (absF0x > 1e-5f) ? (1.0f / F0.x) : 0.0f;
  const float absF1x = fabsf(F1.x);
  const float invF1x = (absF1x > 1e-5f) ? (1.0f / F1.x) : 0.0f;
  const uint32_t colPair = ((uint32_t)col << 16) | (uint32_t)col;
  const float rOuterMax = rMax + 0.5f;

  auto clipLE = [](float a, float b, float& lo, float& hi) -> bool {
    if (a > 1e-5f) {
      const float lim = b / a;
      if (lim < hi) hi = lim;
    } else if (a < -1e-5f) {
      const float lim = b / a;
      if (lim > lo) lo = lim;
    } else if (b < 0.0f) {
      return false;
    }
    return lo <= hi + 1.0f;
  };

  for (int py = yStart; py <= yEnd; ++py) {
    const int span = s_clipSpan[py];
    if (span < 0) continue;
    const int clipL = LM_CX - span;
    const int clipR = LM_CX + span;
    const float fy = (float)py + 0.5f;

    float fxL = (float)clipL;
    float fxR = (float)clipR;

    // 1) Clip against perpendicular distance slab |s(px, fy)| <= rOuterMax
    const float sBase = (0.5f - A.x) * nx + (fy - A.y) * ny;
    if (absNx > 1e-5f) {
      float xa = (-rOuterMax - sBase) * invNx;
      float xb = ( rOuterMax - sBase) * invNx;
      if (xa > xb) { const float tmp = xa; xa = xb; xb = tmp; }
      if (xa > fxL) fxL = xa;
      if (xb < fxR) fxR = xb;
    } else if (fabsf(sBase) >= rOuterMax) {
      continue;
    }
    if (fxL > fxR + 1.0f) continue;

    // 2) Clip against start seam: (px + 0.5 - A.x)*F0.x + (fy - A.y)*F0.y > 0
    const float f0Y = (fy - A.y) * F0.y;
    if (absF0x > 1e-5f) {
      const float xB = (A.x - 0.5f) - f0Y * invF0x;
      if (F0.x > 0.0f) { if (xB > fxL) fxL = xB; }
      else             { if (xB < fxR) fxR = xB; }
    } else if (f0Y <= 0.0f) {
      continue;
    }

    // 3) Clip against end seam: (px + 0.5 - B.x)*F1.x + (fy - B.y)*F1.y <= 0
    const float f1Y = (fy - B.y) * F1.y;
    if (absF1x > 1e-5f) {
      const float xB = (B.x - 0.5f) - f1Y * invF1x;
      if (F1.x > 0.0f) { if (xB < fxR) fxR = xB; }
      else             { if (xB > fxL) fxL = xB; }
    } else if (f1Y > 0.0f) {
      continue;
    }
    if (fxL > fxR + 1.0f) continue;

    int ix0 = (int)floorf(fxL);
    int ix1 = (int)ceilf(fxR);
    if (ix0 < clipL) ix0 = clipL;
    if (ix1 > clipR) ix1 = clipR;
    if (ix0 > ix1) continue;

    // Exact 1-px predicate boundary trim guarantees bit-exact non-overlapping seams!
    while (ix0 <= ix1) {
      const float fpx = (float)ix0 + 0.5f;
      if ((fpx - A.x) * F0.x + f0Y > 0.0f && (fpx - B.x) * F1.x + f1Y <= 0.0f) break;
      ++ix0;
    }
    while (ix1 >= ix0) {
      const float fpx = (float)ix1 + 0.5f;
      if ((fpx - A.x) * F0.x + f0Y > 0.0f && (fpx - B.x) * F1.x + f1Y <= 0.0f) break;
      --ix1;
    }
    if (ix0 > ix1) continue;

    uint16_t* row = s_lmFb + (size_t)py * PANEL_W;
    const float rBase = tapered
        ? (rA + (((0.5f - A.x) * tx + (fy - A.y) * ty) * invL) * dR)
        : rA;

    // Fast path for non-tapered horizontal / near-horizontal scanline spans
    if (!tapered && absNx <= 1e-5f) {
      const float rInner = (rA > 0.5f) ? (rA - 0.5f) : 0.0f;
      const float ad = fabsf(sBase);
      if (ad <= rInner) {
        int x = ix0;
        if ((uintptr_t)(row + x) & 2u) row[x++] = col;
        uint32_t* p32 = (uint32_t*)(row + x);
        const int pairs = (ix1 - x + 1) >> 1;
        for (int k = 0; k < pairs; ++k) p32[k] = colPair;
        x += pairs << 1;
        if (x <= ix1) row[x] = col;
      } else if (ad < rOuterMax) {
        const uint32_t a32 = (uint32_t)((rOuterMax - ad) * 32.0f + 0.5f);
        if (a32 >= 32u) {
          for (int px = ix0; px <= ix1; ++px) row[px] = col;
        } else if (a32 > 0u) {
          for (int px = ix0; px <= ix1; ++px) row[px] = lmBlend565Fast32(row[px], col, a32);
        }
      }
      continue;
    }

    // Fast split into [left AA fringe] + [32-bit solid interior] + [right AA fringe]
    if (rMin > 0.5f && ix1 - ix0 >= 4) {
      float sL = (float)ix0;
      float sR = (float)ix1;
      bool hasSolid = clipLE(nx, (rMax - 0.5f) - sBase, sL, sR) &&
                      clipLE(-nx, (rMax - 0.5f) + sBase, sL, sR);
      if (hasSolid && tapered) {
        hasSolid = clipLE(aPos, (rBase - 0.5f) - sBase, sL, sR) &&
                   clipLE(aNeg, (rBase - 0.5f) + sBase, sL, sR);
      }
      if (hasSolid) {
        int solL = (int)ceilf(sL);
        int solR = (int)floorf(sR);
        if (solL < ix0) solL = ix0;
        if (solR > ix1) solR = ix1;
        if (solL <= solR) {
          float s = sBase + (float)ix0 * nx;
          float rc = rBase + (float)ix0 * rDx;
          for (int px = ix0; px < solL; ++px, s += nx, rc += rDx) {
            float rl = rc;
            if (rl < rMin) rl = rMin; else if (rl > rMax) rl = rMax;
            const float ad = fabsf(s);
            const float rOut = rl + 0.5f;
            if (ad < rOut) {
              const uint32_t a32 = (uint32_t)((rOut - ad) * 32.0f + 0.5f);
              if (a32 >= 32u) row[px] = col;
              else if (a32 > 0u) row[px] = lmBlend565Fast32(row[px], col, a32);
            }
          }
          int x = solL;
          if ((uintptr_t)(row + x) & 2u) row[x++] = col;
          uint32_t* p32 = (uint32_t*)(row + x);
          const int pairs = (solR - x + 1) >> 1;
          for (int k = 0; k < pairs; ++k) p32[k] = colPair;
          x += pairs << 1;
          if (x <= solR) row[x] = col;

          s = sBase + (float)(solR + 1) * nx;
          rc = rBase + (float)(solR + 1) * rDx;
          for (int px = solR + 1; px <= ix1; ++px, s += nx, rc += rDx) {
            float rl = rc;
            if (rl < rMin) rl = rMin; else if (rl > rMax) rl = rMax;
            const float ad = fabsf(s);
            const float rOut = rl + 0.5f;
            if (ad < rOut) {
              const uint32_t a32 = (uint32_t)((rOut - ad) * 32.0f + 0.5f);
              if (a32 >= 32u) row[px] = col;
              else if (a32 > 0u) row[px] = lmBlend565Fast32(row[px], col, a32);
            }
          }
          continue;
        }
      }
    }

    float s = sBase + (float)ix0 * nx;
    float rc = rBase + (float)ix0 * rDx;
    for (int px = ix0; px <= ix1; ++px, s += nx, rc += rDx) {
      float rl = rc;
      if (rl < rMin) rl = rMin; else if (rl > rMax) rl = rMax;
      const float ad = fabsf(s);
      const float rIn = (rl > 0.5f) ? (rl - 0.5f) : 0.0f;
      const float rOut = rl + 0.5f;
      if (ad <= rIn) {
        row[px] = col;
      } else if (ad < rOut) {
        const uint32_t a32 = (uint32_t)((rOut - ad) * 32.0f + 0.5f);
        if (a32 >= 32u) row[px] = col;
        else if (a32 > 0u) row[px] = lmBlend565Fast32(row[px], col, a32);
      }
    }
  }
}

// Draws an entire screen-space float polyline with seamless miter joins, round endcaps,
// per-vertex 3D perspective width taper, and analytical sub-pixel anti-aliasing!
static void lmDrawPolylineTaperAA(const LmPtF* inPts, const float* inRad, int inN, uint16_t col, bool closed) {
  if (!inPts || !inRad || inN < 2) return;
  static constexpr int kMaxPoly = 256;
  static LmPtF Q[kMaxPoly];
  static float QR[kMaxPoly];
  int n = 0;
  for (int i = 0; i < inN && n < kMaxPoly; ++i) {
    if (n > 0) {
      const float dx = inPts[i].x - Q[n - 1].x;
      const float dy = inPts[i].y - Q[n - 1].y;
      if (dx * dx + dy * dy < 0.09f) continue; // skip <0.3px duplicates
    }
    Q[n] = inPts[i];
    QR[n] = (inRad[i] > 0.35f) ? inRad[i] : 0.35f;
    ++n;
  }
  if (closed && n >= 3) {
    const float dx = Q[0].x - Q[n - 1].x;
    const float dy = Q[0].y - Q[n - 1].y;
    if (dx * dx + dy * dy < 0.09f) --n;
  }
  if (n < 2) return;
  const int nSeg = closed ? n : (n - 1);

  static LmPtF T[kMaxPoly], N[kMaxPoly];
  static float L[kMaxPoly];
  for (int i = 0; i < nSeg; ++i) {
    const int j = (i + 1 == n) ? 0 : (i + 1);
    const float dx = Q[j].x - Q[i].x;
    const float dy = Q[j].y - Q[i].y;
    const float len = sqrtf(dx * dx + dy * dy);
    L[i] = len;
    if (len > 1e-4f) {
      T[i] = {dx / len, dy / len};
      N[i] = {-T[i].y, T[i].x};
    } else {
      T[i] = {1.0f, 0.0f};
      N[i] = {0.0f, 1.0f};
    }
  }

  static LmPtF M[kMaxPoly], F[kMaxPoly];
  static float mScale[kMaxPoly];
  static bool isSharp[kMaxPoly];
  for (int k = 0; k < n; ++k) {
    isSharp[k] = false;
    if (!closed && k == 0) {
      M[k] = N[0];
      F[k] = T[0];
      mScale[k] = 1.0f;
    } else if (!closed && k == n - 1) {
      M[k] = N[nSeg - 1];
      F[k] = T[nSeg - 1];
      mScale[k] = 1.0f;
    } else {
      const int pSeg = (k == 0) ? (nSeg - 1) : (k - 1);
      const int nSegI = k;
      const float dotN = N[pSeg].x * N[nSegI].x + N[pSeg].y * N[nSegI].y;
      const float minL = (L[pSeg] < L[nSegI]) ? L[pSeg] : L[nSegI];
      // Prevent miter crossing on sharp corners (>68 deg) or ultra-short segments
      bool okMiter = (dotN >= 0.37f);
      if (okMiter) {
        const float sinHalf = sqrtf((1.0f - dotN) * 0.5f);
        const float cosHalf = sqrtf((1.0f + dotN) * 0.5f);
        if (cosHalf < 0.5f || (QR[k] + 0.6f) * (sinHalf / cosHalf) > minL * 0.48f) {
          okMiter = false;
        }
      }
      if (okMiter) {
        const float mx = N[pSeg].x + N[nSegI].x;
        const float my = N[pSeg].y + N[nSegI].y;
        const float ml = sqrtf(mx * mx + my * my);
        if (ml > 1e-4f) {
          M[k] = {mx / ml, my / ml};
          F[k] = {M[k].y, -M[k].x};
          const float proj = M[k].x * N[nSegI].x + M[k].y * N[nSegI].y;
          mScale[k] = (proj > 0.45f) ? (1.0f / proj) : 1.0f;
        } else {
          isSharp[k] = true;
          M[k] = N[nSegI]; F[k] = T[nSegI]; mScale[k] = 1.0f;
        }
      } else {
        isSharp[k] = true;
        M[k] = N[nSegI]; F[k] = T[nSegI]; mScale[k] = 1.0f;
      }
    }
  }

  // Draw start/end round caps for open polylines
  if (!closed) {
    lmFillHalfDiskAA(Q[0].x, Q[0].y, QR[0], F[0].x, F[0].y, true, col);
    lmFillHalfDiskAA(Q[n - 1].x, Q[n - 1].y, QR[n - 1], F[n - 1].x, F[n - 1].y, false, col);
  }

  for (int i = 0; i < nSeg; ++i) {
    const int j = (i + 1 == n) ? 0 : (i + 1);
    const LmPtF m0 = isSharp[i] ? N[i] : M[i];
    const float sc0 = isSharp[i] ? 1.0f : mScale[i];
    const LmPtF f0 = isSharp[i] ? T[i] : F[i];
    const LmPtF m1 = isSharp[j] ? N[i] : M[j];
    const float sc1 = isSharp[j] ? 1.0f : mScale[j];
    const LmPtF f1 = isSharp[j] ? T[i] : F[j];

    lmDrawSegStripTaperAA(Q[i], Q[j], T[i].x, T[i].y, L[i], N[i].x, N[i].y, QR[i], QR[j],
                          m0, sc0, f0, m1, sc1, f1, col);
    if (isSharp[j] && (closed || j < n - 1)) {
      const int nextSeg = j;
      lmFillCornerWedgeAA(Q[j].x, Q[j].y, QR[j], T[i].x, T[i].y, T[nextSeg].x, T[nextSeg].y, col);
    }
  }
}

// Project a flat vehicle-centered (u, v) polyline through exact ground-plane pinhole 3D homography
// (zero distortion at vehicle u=0,v=0 -> w=1.0), with near-plane clipping & smooth depth width taper!
struct LmView3DProj {
  float vehX;
  float vehY;
  float sinP;
  float cosP;
  float camDist;
  float vMax;
  bool is3D;
};

static inline void lmProject3DPt(const LmView3DProj& pr, float u, float v,
                                 LmPtF& outPt, float& outW) {
  if (!pr.is3D) {
    outPt = {pr.vehX + u, pr.vehY + v};
    outW = 1.0f;
    return;
  }
  float denom = pr.camDist - v * pr.sinP;
  if (denom < 40.0f) denom = 40.0f;
  const float w = pr.camDist / denom;
  outPt = {pr.vehX + u * w, pr.vehY + v * pr.cosP * w};
  outW = w;
}

static inline float lmTaperRadius(float baseR, float w, float taperFrac) {
  float wc = w;
  if (wc < 0.26f) wc = 0.26f;
  else if (wc > 1.38f) wc = 1.38f;
  float r = baseR * (1.0f + (wc - 1.0f) * taperFrac);
  return (r < 0.45f) ? 0.45f : r;
}

static void lmDrawFlatChain3DAA(const LmPtF* flatPts, int flatN, float baseR,
                                float taperFrac, uint16_t col, bool closed,
                                const LmView3DProj& pr) {
  if (!flatPts || flatN < 2 || baseR <= 0.1f) return;
  static constexpr int kMaxOut = 256;
  static LmPtF outPts[kMaxOut];
  static float outRad[kMaxOut];

  if (!pr.is3D) {
    const int cnt = (flatN <= kMaxOut) ? flatN : kMaxOut;
    for (int k = 0; k < cnt; ++k) {
      outPts[k] = {pr.vehX + flatPts[k].x, pr.vehY + flatPts[k].y};
      outRad[k] = baseR;
    }
    lmDrawPolylineTaperAA(outPts, outRad, cnt, col, closed);
    return;
  }

  int outN = 0;
  bool clippedAny = false;
  auto flushOut = [&](bool canClose) {
    if (outN >= 2) {
      lmDrawPolylineTaperAA(outPts, outRad, outN, col, canClose && !clippedAny);
    }
    outN = 0;
  };
  auto pushProjSeg = [&](float u0, float v0, float u1, float v1) {
    LmPtF pA, pB;
    float wA = 1.0f, wB = 1.0f;
    lmProject3DPt(pr, u0, v0, pA, wA);
    lmProject3DPt(pr, u1, v1, pB, wB);
    // Rough offscreen cull (saves scanline work on far-side 3D roads)
    if ((pA.x < -36.0f && pB.x < -36.0f) || (pA.x > (float)PANEL_W + 36.0f && pB.x > (float)PANEL_W + 36.0f) ||
        (pA.y < -36.0f && pB.y < -36.0f) || (pA.y > (float)PANEL_H + 36.0f && pB.y > (float)PANEL_H + 36.0f)) {
      flushOut(false);
      clippedAny = true;
      return;
    }
    const float dx = pB.x - pA.x;
    const float dy = pB.y - pA.y;
    const float scrLen = sqrtf(dx * dx + dy * dy);
    int subs = 1;
    if (scrLen > 48.0f && fabsf(wB - wA) > 0.06f) {
      subs = (int)ceilf(scrLen / 42.0f);
      if (subs > 6) subs = 6;
    }
    if (outN == 0 && outN < kMaxOut) {
      outPts[outN] = pA;
      outRad[outN] = lmTaperRadius(baseR, wA, taperFrac);
      ++outN;
    }
    for (int s = 1; s <= subs; ++s) {
      if (outN >= kMaxOut) {
        LmPtF lastP = outPts[outN - 1];
        float lastR = outRad[outN - 1];
        flushOut(false);
        clippedAny = true;
        outPts[0] = lastP;
        outRad[0] = lastR;
        outN = 1;
      }
      if (s == subs) {
        outPts[outN] = pB;
        outRad[outN] = lmTaperRadius(baseR, wB, taperFrac);
      } else {
        const float t = (float)s / (float)subs;
        LmPtF pM;
        float wM = 1.0f;
        lmProject3DPt(pr, u0 + (u1 - u0) * t, v0 + (v1 - v0) * t, pM, wM);
        outPts[outN] = pM;
        outRad[outN] = lmTaperRadius(baseR, wM, taperFrac);
      }
      ++outN;
    }
  };

  const int nSeg = closed ? flatN : (flatN - 1);
  for (int i = 0; i < nSeg; ++i) {
    const int j = (i + 1 == flatN) ? 0 : (i + 1);
    float u0 = flatPts[i].x, v0 = flatPts[i].y;
    float u1 = flatPts[j].x, v1 = flatPts[j].y;
    const bool in0 = (v0 <= pr.vMax);
    const bool in1 = (v1 <= pr.vMax);
    if (!in0 && !in1) {
      flushOut(false);
      clippedAny = true;
      continue;
    }
    if (!in0 && in1) {
      flushOut(false);
      clippedAny = true;
      const float t = (pr.vMax - v0) / (v1 - v0);
      u0 = u0 + (u1 - u0) * t;
      v0 = pr.vMax;
    } else if (in0 && !in1) {
      const float t = (pr.vMax - v0) / (v1 - v0);
      u1 = u0 + (u1 - u0) * t;
      v1 = pr.vMax;
      pushProjSeg(u0, v0, u1, v1);
      flushOut(false);
      clippedAny = true;
      continue;
    }
    pushProjSeg(u0, v0, u1, v1);
  }
  flushOut(closed);
}

// Soft top & bottom cockpit vignette fade — synced with view3d_175_config.json (horizonFade=0 -> skipped!)
static void lmApplyCockpitVignette(bool dark, uint8_t horizonFadePct) {
  if (horizonFadePct == 0u) return;
  const uint16_t vigCol = dark ? rgb565(0x00, 0x00, 0x00) : rgb565(0xE0, 0xEC, 0xF2);
  const float frac = (float)horizonFadePct * 0.01f;
  const float topA0 = dark ? 0.94f : 0.55f;
  const float topAm = dark ? 0.42f : 0.20f;
  const float botAm = dark ? 0.42f : 0.18f;
  const float botA1 = dark ? 0.90f : 0.50f;
  static constexpr int kTopH = 90;
  static constexpr int kBotH = 80;

  for (int y = 0; y < PANEL_H; ++y) {
    float alphaF = 0.0f;
    if (y < kTopH) {
      const float u = (float)y / (float)kTopH;
      if (u < 0.55f) {
        alphaF = (topA0 + (topAm - topA0) * (u / 0.55f)) * frac;
      } else {
        alphaF = topAm * (1.0f - (u - 0.55f) / 0.45f) * frac;
      }
    } else if (y >= PANEL_H - kBotH) {
      const float u = (float)(y - (PANEL_H - kBotH)) / (float)kBotH;
      if (u < 0.50f) {
        alphaF = (botAm * (u / 0.50f)) * frac;
      } else {
        alphaF = (botAm + (botA1 - botAm) * ((u - 0.50f) / 0.50f)) * frac;
      }
    } else {
      y = PANEL_H - kBotH - 1; // skip entire center band in O(1)!
      continue;
    }
    const uint32_t a32 = (uint32_t)(alphaF * 32.0f + 0.5f);
    if (a32 == 0u) continue;
    const int span = s_clipSpan[y];
    if (span < 0) continue;
    const int x0 = LM_CX - span;
    const int x1 = LM_CX + span;
    uint16_t* row = s_lmFb + (size_t)y * PANEL_W;
    if (a32 >= 32u) {
      lmFillSpanClipped(y, x0, x1, vigCol);
    } else {
      for (int x = x0; x <= x1; ++x) {
        row[x] = lmBlend565Fast32(row[x], vigCol, a32);
      }
    }
  }
}

static inline int lmAreaLevel(const NaviBitmapArea& a, int col, int row) {
  if (col < 0) col = 0;
  if (row < 0) row = 0;
  if (col >= a.w) col = a.w - 1;
  if (row >= a.h) row = a.h - 1;
  const uint8_t* r = a.buf + (uint32_t)row * a.bpr;
  if (a.bpp == 2) return (r[col >> 2] >> (6 - 2 * (col & 3))) & 0x03;
  return (r[col >> 3] & (0x80 >> (col & 7))) ? 3 : 0;
}

// Single-pass bilinear resample + 2px dilated halo blit for FFE2 Chinese text (9x faster than 9-pass!)
static uint8_t* s_bmpAlphaBuf = nullptr;
static constexpr int LM_BMP_MAX_W = 260;
static constexpr int LM_BMP_MAX_H = 52;

static void lmBlitAreaBilinearHaloFast(const NaviBitmapArea& a, int dstX, int dstY,
                                       int physW, int physH, float physScale,
                                       uint16_t fg, uint16_t halo) {
  if (physW <= 0 || physH <= 0 || physScale <= 0.01f) return;
  if (physW > LM_BMP_MAX_W) physW = LM_BMP_MAX_W;
  if (physH > LM_BMP_MAX_H) physH = LM_BMP_MAX_H;
  if (!s_bmpAlphaBuf) {
    s_bmpAlphaBuf = (uint8_t*)ps_malloc((size_t)LM_BMP_MAX_W * LM_BMP_MAX_H);
  }
  if (!s_bmpAlphaBuf) return;

  const uint32_t step16 = (uint32_t)(65536.0f / physScale + 0.5f);
  const uint32_t maxFx16 = (uint32_t)(a.w > 1 ? a.w - 1 : 0) << 16;
  const uint32_t maxFy16 = (uint32_t)(a.h > 1 ? a.h - 1 : 0) << 16;

  // Pass 1: single bilinear resample into tiny alpha buffer
  for (int r = 0; r < physH; ++r) {
    uint32_t fy16 = (uint32_t)r * step16;
    if (fy16 > maxFy16) fy16 = maxFy16;
    const int sy0 = (int)(fy16 >> 16);
    const int sy1 = (sy0 + 1 < a.h) ? sy0 + 1 : a.h - 1;
    const uint32_t ty = (fy16 >> 8) & 0xFFu;
    const uint32_t ity = 256u - ty;
    uint32_t fx16 = 0;
    uint8_t* aRow = s_bmpAlphaBuf + (size_t)r * (size_t)physW;
    for (int c = 0; c < physW; ++c) {
      const uint32_t cfx = fx16 > maxFx16 ? maxFx16 : fx16;
      fx16 += step16;
      const int sx0 = (int)(cfx >> 16);
      const int sx1 = (sx0 + 1 < a.w) ? sx0 + 1 : a.w - 1;
      const uint32_t tx = (cfx >> 8) & 0xFFu;
      const uint32_t itx = 256u - tx;
      const uint32_t l0 = (uint32_t)lmAreaLevel(a, sx0, sy0) * itx + (uint32_t)lmAreaLevel(a, sx1, sy0) * tx;
      const uint32_t l1 = (uint32_t)lmAreaLevel(a, sx0, sy1) * itx + (uint32_t)lmAreaLevel(a, sx1, sy1) * tx;
      const uint32_t sum = (l0 * ity + l1 * ty) >> 8;
      const uint32_t alpha255 = (sum * 255u + 384u) / 768u;
      aRow[c] = (alpha255 > 12u) ? (uint8_t)alpha255 : 0u;
    }
  }

  // Pass 2: single composite with 2px crisp halo directly onto framebuffer
  auto sampleA = [physW, physH](int r, int c) -> uint8_t {
    if (r < 0 || r >= physH || c < 0 || c >= physW) return 0u;
    return s_bmpAlphaBuf[(size_t)r * (size_t)physW + (size_t)c];
  };
  for (int r = -2; r < physH + 2; ++r) {
    const int py = dstY + r;
    if (py < 0 || py >= PANEL_H) continue;
    const int rSpan = s_clipSpan[py];
    if (rSpan < 0) continue;
    const int clipL = LM_CX - rSpan;
    const int clipR = LM_CX + rSpan;
    uint16_t* rowDst = s_lmFb + (size_t)py * PANEL_W;
    for (int c = -2; c < physW + 2; ++c) {
      const int px = dstX + c;
      if (px < clipL || px > clipR) continue;
      const uint32_t fgA = sampleA(r, c);
      if (fgA >= 245u) {
        rowDst[px] = fg;
        continue;
      }
      uint32_t hA = sampleA(r - 2, c);
      uint32_t t;
      t = sampleA(r + 2, c);     if (t > hA) hA = t;
      t = sampleA(r, c - 2);     if (t > hA) hA = t;
      t = sampleA(r, c + 2);     if (t > hA) hA = t;
      t = sampleA(r - 1, c - 1); if (t > hA) hA = t;
      t = sampleA(r - 1, c + 1); if (t > hA) hA = t;
      t = sampleA(r + 1, c - 1); if (t > hA) hA = t;
      t = sampleA(r + 1, c + 1); if (t > hA) hA = t;
      uint16_t dst = rowDst[px];
      if (hA > 0u) dst = lmBlend565(dst, halo, hA);
      if (fgA > 0u) dst = lmBlend565(dst, fg, fgA);
      if (hA > 0u || fgA > 0u) rowDst[px] = dst;
    }
  }
}

// Bilinearly blit FFE2 area 4 (current Chinese road name) transparently centered at logical (lcx, lcy)
static void lmDrawRoadNameTransparent(int lcx, int lcy, int maxLogicW, uint16_t fg, uint16_t halo) {
  const NaviBitmapArea* a = naviBitmapArea(4);
  if (!a || !a->valid || a->w == 0 || a->h == 0) return;

  float logicScale = 20.0f / (float)a->h;
  if (logicScale > 1.10f) logicScale = 1.10f;
  if (a->w * logicScale > (float)maxLogicW) logicScale = (float)maxLogicW / (float)a->w;
  const float physScale = logicScale * kUiScaleF;
  const int physW = (int)(a->w * physScale + 0.5f);
  const int physH = (int)(a->h * physScale + 0.5f);
  if (physW <= 0 || physH <= 0) return;

  const int dstX = uiToPhys(lcx) - physW / 2;
  const int dstY = uiToPhys(lcy) - physH / 2;
  lmBlitAreaBilinearHaloFast(*a, dstX, dstY, physW, physH, physScale, fg, halo);
}

// Bilinearly blit FFE2 area 2 (next road Chinese name) transparently centered at logical (lcx, lcy)
static float lmNextRoadLogicScale(const NaviBitmapArea& a, int maxLogicW, int targetLogicH) {
  float logicScale = (float)targetLogicH / (float)a.h;
  if (logicScale > 1.35f) logicScale = 1.35f;
  if (a.w * logicScale > (float)maxLogicW) logicScale = (float)maxLogicW / (float)a.w;
  return logicScale;
}

static bool lmDrawNextRoadCenteredTransparent(int lcx, int lcy, int maxLogicW, int targetLogicH,
                                              uint16_t fg, uint16_t halo) {
  const NaviBitmapArea* a = naviBitmapArea(2);
  if (!a || !a->valid || a->w == 0 || a->h == 0) return false;
  const float logicScale = lmNextRoadLogicScale(*a, maxLogicW, targetLogicH);
  const float physScale = logicScale * kUiScaleF;
  const int physW = (int)(a->w * physScale + 0.5f);
  const int physH = (int)(a->h * physScale + 0.5f);
  if (physW <= 0 || physH <= 0) return false;
  const int dstX = uiToPhys(lcx) - physW / 2;
  const int dstY = uiToPhys(lcy) - physH / 2;
  lmBlitAreaBilinearHaloFast(*a, dstX, dstY, physW, physH, physScale, fg, halo);
  return true;
}

static void lmFillCircleAA(float cx, float cy, float r, uint16_t col, uint32_t maxAlpha255) {
  const int x0 = (int)floorf(cx - r - 1.0f);
  const int x1 = (int)ceilf(cx + r + 1.0f);
  const int y0 = (int)floorf(cy - r - 1.0f);
  const int y1 = (int)ceilf(cy + r + 1.0f);
  for (int py = y0; py <= y1; ++py) {
    if (py < 0 || py >= PANEL_H) continue;
    const long cdy = py - LM_CY;
    const long cdy2 = cdy * cdy;
    const float dy = (float)py - cy;
    uint16_t* row = s_lmFb + (size_t)py * PANEL_W;
    for (int px = x0; px <= x1; ++px) {
      if (px < 0 || px >= PANEL_W) continue;
      const long cdx = px - LM_CX;
      if (cdx * cdx + cdy2 > LM_CLIP_R2) continue;
      const float dx = (float)px - cx;
      const float d = sqrtf(dx * dx + dy * dy);
      if (d < r + 0.8f) {
        float cov = r + 0.5f - d;
        if (cov > 1.0f) cov = 1.0f;
        if (cov > 0.0f) {
          const uint32_t a = (uint32_t)(cov * (float)maxAlpha255 + 0.5f);
          if (a > 0u) row[px] = lmBlend565(row[px], col, a);
        }
      }
    }
  }
}

static inline uint16_t lmLerp565(uint16_t a, uint16_t b, float t) {
  if (t <= 0.0f) return a;
  if (t >= 1.0f) return b;
  return lmBlend565(a, b, (uint32_t)(t * 255.0f + 0.5f));
}

// Curved top navigation progress arc (cached in PSRAM; only rebuilt when progress/tbar/theme changes!)
static LmSprite s_arcCache;
static int s_arcCacheProg = -1;
static uint32_t s_arcCacheTbar = 0xFFFFFFFFu;
static int8_t s_arcCacheDark = -1;

static void lmDrawTopProgressArc(const NavData& nav, bool dark, uint16_t haloCol) {
  const int pyMin = 0, pyMax = 66;
  const int pxMin = 100, pxMax = 366;
  const int spW = pxMax - pxMin + 1;
  const int spH = pyMax - pyMin + 1;

  float progress = 0.0f;
  if (nav.totalM > 0 && nav.distM >= 0) {
    progress = 1.0f - (float)nav.distM / (float)nav.totalM;
    if (progress < 0.0f) progress = 0.0f;
    if (progress > 1.0f) progress = 1.0f;
  }
  const int progStep = (int)(progress * 200.0f + 0.5f);
  uint32_t tbarHash = nav.trafficN;
  for (uint8_t i = 0; i < nav.trafficN; ++i) tbarHash = tbarHash * 33u + nav.traffic[i];

  if (lmSpriteAlloc(s_arcCache, spW, spH)) {
    if (s_arcCacheProg != progStep || s_arcCacheTbar != tbarHash || s_arcCacheDark != (dark ? 1 : 0)) {
      s_arcCacheProg = progStep;
      s_arcCacheTbar = tbarHash;
      s_arcCacheDark = dark ? 1 : 0;
      lmSpriteClear(s_arcCache);

      const float arcR = 226.0f;
      const float startA = -122.0f * 0.0174532925f;
      const float endA   =  -58.0f * 0.0174532925f;
      const float sx = (float)LM_CX + cosf(startA) * arcR;
      const float sy = (float)LM_CY + sinf(startA) * arcR;
      const float ex = (float)LM_CX + cosf(endA) * arcR;
      const float ey = (float)LM_CY + sinf(endA) * arcR;
      const float curA = startA + (endA - startA) * ((float)progStep / 200.0f);

      const uint16_t cTrack  = dark ? rgb565(0x25, 0x2C, 0x36) : rgb565(0xCB, 0xD5, 0xE1);
      const uint16_t cClear  = dark ? rgb565(0x22, 0xC5, 0x5E) : rgb565(0x16, 0xA3, 0x4A);
      const uint16_t cSlow   = dark ? rgb565(0xF5, 0x9E, 0x0B) : rgb565(0xD9, 0x77, 0x06);
      const uint16_t cJam    = dark ? rgb565(0xEF, 0x44, 0x44) : rgb565(0xDC, 0x26, 0x26);
      const uint16_t cSevere = dark ? rgb565(0xB9, 0x1C, 0x1C) : rgb565(0x99, 0x1B, 0x1B);
      const uint16_t cHead   = dark ? rgb565(0xFF, 0xFF, 0xFF) : rgb565(0x0F, 0x17, 0x2A);

      const float rMin2 = (arcR - 9.0f) * (arcR - 9.0f);
      const float rMax2 = (arcR + 9.0f) * (arcR + 9.0f);

      for (int py = pyMin; py <= pyMax; ++py) {
        const float dy = (float)py - (float)LM_CY;
        const float dy2 = dy * dy;
        for (int px = pxMin; px <= pxMax; ++px) {
          const float dx = (float)px - (float)LM_CX;
          const float r2 = dx * dx + dy2;
          if (r2 < rMin2 || r2 > rMax2) continue;

          const float ang = atan2f(dy, dx);
          float dArc;
          if (ang < startA)      dArc = hypotf((float)px - sx, (float)py - sy);
          else if (ang > endA)   dArc = hypotf((float)px - ex, (float)py - ey);
          else                   dArc = fabsf(sqrtf(r2) - arcR);
          if (dArc > 7.5f) continue;

          const int lx = px - pxMin, ly = py - pyMin;
          if (dArc <= 7.2f) {
            float hCov = 7.2f - dArc;
            if (hCov > 1.0f) hCov = 1.0f;
            lmSpriteOver(s_arcCache, lx, ly, haloCol, (uint32_t)(hCov * 235.0f + 0.5f));
          }
          if (dArc <= 4.5f) {
            float bCov = 4.3f - dArc;
            if (bCov > 1.0f) bCov = 1.0f;
            if (bCov > 0.0f) {
              uint16_t col = cTrack;
              if (ang >= curA) {
                uint8_t code = 1u;
                if (nav.trafficN > 0u) {
                  const float span = endA - curA;
                  float frac = (span > 0.005f) ? ((ang - curA) / span) : 0.0f;
                  if (frac < 0.0f) frac = 0.0f;
                  if (frac >= 0.9999f) frac = 0.9999f;
                  int idx = (int)(frac * (float)nav.trafficN);
                  if (idx < 0) idx = 0;
                  if (idx >= (int)nav.trafficN) idx = (int)nav.trafficN - 1;
                  code = nav.traffic[idx];
                }
                col = (code == 2u) ? cSlow : ((code == 3u) ? cJam : ((code == 4u) ? cSevere : cClear));
              }
              lmSpriteOver(s_arcCache, lx, ly, col, (uint32_t)(bCov * 255.0f + 0.5f));
            }
          }
        }
      }

      // Luminous moving car-progress bead baked into cache
      const float hx = (float)LM_CX + cosf(curA) * arcR;
      const float hy = (float)LM_CY + sinf(curA) * arcR;
      for (int py = (int)floorf(hy - 10.0f); py <= (int)ceilf(hy + 10.0f); ++py) {
        if (py < pyMin || py > pyMax) continue;
        for (int px = (int)floorf(hx - 10.0f); px <= (int)ceilf(hx + 10.0f); ++px) {
          if (px < pxMin || px > pxMax) continue;
          const float d = hypotf((float)px - hx, (float)py - hy);
          if (d < 9.2f) {
            float cov = 8.8f - d;
            if (cov > 1.0f) cov = 1.0f;
            if (cov > 0.0f) lmSpriteOver(s_arcCache, px - pxMin, py - pyMin, cClear, (uint32_t)(cov * 92.0f + 0.5f));
          }
          if (d < 5.6f) {
            float cov = 5.4f - d;
            if (cov > 1.0f) cov = 1.0f;
            if (cov > 0.0f) lmSpriteOver(s_arcCache, px - pxMin, py - pyMin, cHead, (uint32_t)(cov * 255.0f + 0.5f));
          }
        }
      }
    }
    lmSpriteBlit(s_arcCache, pxMin, pyMin);
  }
}

// Anti-aliased hollow ring (zero white disc fill) with protective outer/inner halo
static void lmDrawHollowRingAA(float cx, float cy, float midR, float halfW,
                               uint16_t ringCol, uint16_t haloCol) {
  const float maxR = midR + halfW + 3.0f;
  const int x0 = (int)floorf(cx - maxR);
  const int x1 = (int)ceilf(cx + maxR);
  const int y0 = (int)floorf(cy - maxR);
  const int y1 = (int)ceilf(cy + maxR);
  for (int py = y0; py <= y1; ++py) {
    if (py < 0 || py >= PANEL_H) continue;
    const long cdy2 = (long)(py - LM_CY) * (long)(py - LM_CY);
    const float dy = (float)py - cy;
    uint16_t* row = s_lmFb + (size_t)py * PANEL_W;
    for (int px = x0; px <= x1; ++px) {
      if (px < 0 || px >= PANEL_W) continue;
      const long cdx = px - LM_CX;
      if (cdx * cdx + cdy2 > LM_CLIP_R2) continue;
      const float dx = (float)px - cx;
      const float dist = fabsf(sqrtf(dx * dx + dy * dy) - midR);
      if (dist > halfW + 2.5f) continue;
      uint16_t dst = row[px];
      if (dist <= halfW + 2.2f) {
        float hCov = halfW + 2.2f - dist;
        if (hCov > 1.0f) hCov = 1.0f;
        dst = lmBlend565(dst, haloCol, (uint32_t)(hCov * 235.0f + 0.5f));
      }
      if (dist <= halfW + 0.5f) {
        float rCov = halfW + 0.4f - dist;
        if (rCov > 1.0f) rCov = 1.0f;
        if (rCov > 0.0f) {
          dst = lmBlend565(dst, ringCol, (uint32_t)(rCov * 255.0f + 0.5f));
        }
      }
      row[px] = dst;
    }
  }
}

// Bake 3D glass sphere directly into cached LmSprite (called ONLY when traffic light state changes!)
static void lmBake3DLens(LmSprite& sp, float cx, float cy, float sockR, float lensR, bool active,
                         uint16_t cSpec, uint16_t cCore, uint16_t cMid, uint16_t cEdge,
                         uint16_t cGlow, uint32_t glowMaxA) {
  const float outerR = active ? (sockR + 4.5f) : (sockR + 0.8f);
  const int x0 = (int)floorf(cx - outerR - 1.0f);
  const int x1 = (int)ceilf(cx + outerR + 1.0f);
  const int y0 = (int)floorf(cy - outerR - 1.0f);
  const int y1 = (int)ceilf(cy + outerR + 1.0f);
  const uint16_t sockCol = rgb565(0x06, 0x08, 0x0D);
  const float hx = cx - (active ? 4.2f : 3.5f);
  const float hy = cy - (active ? 4.5f : 3.5f);
  const float invLensR = 1.0f / (lensR + 1.5f);

  for (int sy = y0; sy <= y1; ++sy) {
    if (sy < 0 || sy >= sp.h) continue;
    const float dy = (float)sy - cy;
    const float hdy = (float)sy - hy;
    for (int sx = x0; sx <= x1; ++sx) {
      if (sx < 0 || sx >= sp.w) continue;
      const float dx = (float)sx - cx;
      const float d = sqrtf(dx * dx + dy * dy);
      if (d > outerR) continue;
      if (d <= sockR + 0.6f) {
        float sCov = sockR + 0.4f - d;
        if (sCov > 1.0f) sCov = 1.0f;
        if (sCov > 0.0f) lmSpriteOver(sp, sx, sy, sockCol, (uint32_t)(sCov * 255.0f + 0.5f));
      }
      if (active && d >= lensR * 0.55f && d < outerR) {
        const float gt = 1.0f - (d - lensR * 0.55f) / (outerR - lensR * 0.55f);
        const uint32_t ga = (uint32_t)(gt * gt * (float)glowMaxA + 0.5f);
        if (ga > 0u) lmSpriteOver(sp, sx, sy, cGlow, ga);
      }
      if (d <= lensR + 0.6f) {
        float lCov = lensR + 0.4f - d;
        if (lCov > 1.0f) lCov = 1.0f;
        if (lCov > 0.0f) {
          const float hdx = (float)sx - hx;
          float t = sqrtf(hdx * hdx + hdy * hdy) * invLensR;
          if (t > 1.0f) t = 1.0f;
          uint16_t col;
          if (active) {
            if (t < 0.28f)      col = lmLerp565(cSpec, cCore, t / 0.28f);
            else if (t < 0.70f) col = lmLerp565(cCore, cMid, (t - 0.28f) / 0.42f);
            else                col = lmLerp565(cMid, cEdge, (t - 0.70f) / 0.30f);
          } else {
            if (t < 0.58f)      col = lmLerp565(cCore, cMid, t / 0.58f);
            else                col = lmLerp565(cMid, cEdge, (t - 0.58f) / 0.42f);
          }
          lmSpriteOver(sp, sx, sy, col, (uint32_t)(lCov * 255.0f + 0.5f));
        }
      }
    }
  }
}

// Reference-image realistic dark metallic-glass 3-lens traffic light HUD (5# Flame Red #FF1E1E)
// Cached in PSRAM sprite (~0.15ms per 30fps frame!) + huge bare numeric countdown outside on the right.
static LmSprite s_tlCache;
static int8_t s_tlCacheActive = -99;

static void lmDrawTrafficLightHud(int ly, uint8_t tlStatus, int32_t tlSec, bool dark, uint16_t haloCol) {
  const int pillX = 90, pillW = 114, pillH = 40;
  const int px0 = uiToPhys(pillX);
  const int py0 = uiToPhys(ly);
  const int pw = uiToPhys(pillW);
  const int ph = uiToPhys(pillH);
  const int pad = 3;
  const int spW = pw + pad * 2;
  const int spH = ph + pad * 2;

  const bool isRed   = (tlStatus == 2 || tlStatus == 3);
  const bool isAmber = (tlStatus == 8);
  const bool isGreen = (tlStatus == 4 || tlStatus == 5);
  const int8_t activeIdx = isRed ? 0 : (isAmber ? 1 : (isGreen ? 2 : -1));

  if (lmSpriteAlloc(s_tlCache, spW, spH)) {
    if (s_tlCacheActive != activeIdx) {
      s_tlCacheActive = activeIdx;
      lmSpriteClear(s_tlCache);
      const float rad = (float)ph * 0.5f;
      const float cxL = (float)pad + rad;
      const float cxR = (float)(pad + pw) - rad;
      const float cyM = (float)pad + rad;

      const uint16_t bodyTop = rgb565(0x1D, 0x25, 0x32);
      const uint16_t bodyMid = rgb565(0x12, 0x18, 0x22);
      const uint16_t bodyBot = rgb565(0x0B, 0x0F, 0x16);
      const uint16_t rimTop  = rgb565(0x46, 0x54, 0x69);
      const uint16_t rimMid  = rgb565(0x2A, 0x34, 0x44);
      const uint16_t rimBot  = rgb565(0x1E, 0x26, 0x33);

      for (int sy = 0; sy < spH; ++sy) {
        const float vFrac = ((float)(sy - pad)) / (float)(ph > 1 ? ph : 1);
        const float vc = (vFrac < 0.0f) ? 0.0f : (vFrac > 1.0f ? 1.0f : vFrac);
        const uint16_t bCol = (vc < 0.55f) ? lmLerp565(bodyTop, bodyMid, vc / 0.55f)
                                           : lmLerp565(bodyMid, bodyBot, (vc - 0.55f) / 0.45f);
        const uint16_t rCol = (vc < 0.50f) ? lmLerp565(rimTop, rimMid, vc / 0.50f)
                                           : lmLerp565(rimMid, rimBot, (vc - 0.50f) / 0.50f);
        const float dy = (float)sy - cyM;
        for (int sx = 0; sx < spW; ++sx) {
          const float fx = (float)sx;
          const float clampedX = (fx < cxL) ? cxL : ((fx > cxR) ? cxR : fx);
          const float d = hypotf(fx - clampedX, dy);
          if (d > rad + 0.6f) continue;
          float cov = rad + 0.4f - d;
          if (cov > 1.0f) cov = 1.0f;
          if (cov <= 0.0f) continue;
          const uint16_t src = (d >= rad - 2.3f) ? rCol : bCol;
          lmSpriteOver(s_tlCache, sx, sy, src, (uint32_t)(cov * 255.0f + 0.5f));
        }
      }

      const float lensXs[3] = {
        (float)(pad + uiToPhys(22)),
        (float)(pad + uiToPhys(57)),
        (float)(pad + uiToPhys(92))
      };

      // Slot 0: 5# Flame Red (#FF1E1E)
      lmBake3DLens(s_tlCache, lensXs[0], cyM, 19.5f, isRed ? 16.5f : 15.2f, isRed,
                   isRed ? rgb565(0xFF, 0xF0, 0xF0) : rgb565(0x78, 0x1C, 0x1C),
                   isRed ? rgb565(0xFF, 0x40, 0x40) : rgb565(0x78, 0x1C, 0x1C),
                   isRed ? rgb565(0xF5, 0x0F, 0x0F) : rgb565(0x44, 0x0C, 0x0C),
                   isRed ? rgb565(0x8C, 0x00, 0x00) : rgb565(0x1E, 0x04, 0x04),
                   rgb565(0xFF, 0x20, 0x20), 165u);

      // Slot 1: Warm Amber
      lmBake3DLens(s_tlCache, lensXs[1], cyM, 19.5f, isAmber ? 16.5f : 15.2f, isAmber,
                   isAmber ? rgb565(0xFF, 0xF3, 0xC4) : rgb565(0x6E, 0x4B, 0x14),
                   isAmber ? rgb565(0xFF, 0xC5, 0x33) : rgb565(0x6E, 0x4B, 0x14),
                   isAmber ? rgb565(0xF5, 0x9E, 0x0B) : rgb565(0x3E, 0x28, 0x08),
                   isAmber ? rgb565(0x94, 0x52, 0x00) : rgb565(0x1A, 0x10, 0x02),
                   rgb565(0xF5, 0xA8, 0x12), 140u);

      // Slot 2: Reference Emerald-Mint Green
      lmBake3DLens(s_tlCache, lensXs[2], cyM, 19.5f, isGreen ? 16.5f : 15.2f, isGreen,
                   isGreen ? rgb565(0xE4, 0xFF, 0xF0) : rgb565(0x14, 0x5C, 0x36),
                   isGreen ? rgb565(0x44, 0xF5, 0x8C) : rgb565(0x14, 0x5C, 0x36),
                   isGreen ? rgb565(0x18, 0xD8, 0x62) : rgb565(0x0A, 0x35, 0x1E),
                   isGreen ? rgb565(0x08, 0x7A, 0x35) : rgb565(0x04, 0x16, 0x0C),
                   rgb565(0x22, 0xE6, 0x73), 150u);
    }
    lmSpriteBlit(s_tlCache, px0 - pad, py0 - pad);
  }

  // Extra-large bare numeric countdown OUTSIDE the housing on the right
  if (tlSec > 0) {
    char numBuf[12];
    snprintf(numBuf, sizeof(numBuf), "%ld", (long)tlSec);
    const uint16_t numCol = isRed ? rgb565(0xFF, 0x2E, 0x2E)
                                  : (isGreen ? (dark ? rgb565(0x22, 0xC5, 0x5E) : rgb565(0x16, 0xA3, 0x4A))
                                             : (dark ? rgb565(0xF5, 0x9E, 0x0B) : rgb565(0xD9, 0x77, 0x06)));
    const int fontPx = (tlSec >= 100) ? 32 : 40;
    const int numY = (tlSec >= 100) ? (ly + 4) : (ly + 0);
    naviDrawTextCenterHalo(numBuf, 240, numY, fontPx, numCol, haloCol, 3);
  }
}

static const char* lmActionLabel(int act) {
  switch (act) {
    case 2: return "左转";
    case 3: return "右转";
    case 4: return "左前方";
    case 5: return "右前方";
    case 6: return "左前方";
    case 7: return "右前方";
    case 8: return "掉头";
    case 9: return "直行";
    case 11: return "进入环岛";
    case 12: return "出环岛";
    case 13: return "服务区";
    case 14: return "收费";
    case 15: return "到达目的地";
    case 16: return "隧道";
    case 19: return "掉头";
    case 20: return "直行";
    default: return "前方";
  }
}

static void lmFormatMeters(int32_t m, char* out, size_t n, bool shortUnit) {
  if (m < 0) {
    snprintf(out, n, "--");
  } else if (m >= 10000) {
    snprintf(out, n, shortUnit ? "%ldkm" : "%ld公里", (long)((m + 500) / 1000));
  } else if (m >= 1000) {
    const int32_t tenths = (m + 50) / 100;
    snprintf(out, n, shortUnit ? "%ld.%ldkm" : "%ld.%ld公里",
             (long)(tenths / 10), (long)(tenths % 10));
  } else {
    snprintf(out, n, "%ld米", (long)m);
  }
}

// Floating transparent rotating north compass needle (ZERO white circle/border)
static void lmDrawCompassDial(int lcx, int lcy, float headingDeg,
                              uint16_t haloCol, uint16_t southCol) {
  const float cx = (float)uiToPhys(lcx);
  const float cy = (float)uiToPhys(lcy);

  // North arrow rotates by -headingDeg (when heading=0 north, red pointer points straight up)
  const float a = -headingDeg * 0.0174532925f;
  const float sn = sinf(a);
  const float cs = cosf(a);
  const uint16_t northRed = rgb565(0xEF, 0x44, 0x44);

  // Protective halo silhouette behind diamond needle
  lmFillTriFlat(cx + sn * 19.0f, cy - cs * 19.0f,
                cx - cs * 8.0f,  cy - sn * 8.0f,
                cx + cs * 8.0f,  cy + sn * 8.0f, haloCol);
  lmFillTriFlat(cx - sn * 18.0f, cy + cs * 18.0f,
                cx + cs * 8.0f,  cy + sn * 8.0f,
                cx - cs * 8.0f,  cy - sn * 8.0f, haloCol);

  // Crisp red North & slate South triangles
  lmFillTriFlat(cx + sn * 15.0f, cy - cs * 15.0f,
                cx - cs * 5.8f,  cy - sn * 5.8f,
                cx + cs * 5.8f,  cy + sn * 5.8f, northRed);
  lmFillTriFlat(cx - sn * 14.0f, cy + cs * 14.0f,
                cx + cs * 5.8f,  cy + sn * 5.8f,
                cx - cs * 5.8f,  cy - sn * 5.8f, southCol);
  lmFillCircleAA(cx, cy, 2.2f, haloCol, 255u);
}

static inline bool lmPointInTriF(float px, float py,
                                 float ax, float ay, float bx, float by, float cx, float cy) {
  const float d1 = (px - bx) * (ay - by) - (ax - bx) * (py - by);
  const float d2 = (px - cx) * (by - cy) - (bx - cx) * (py - cy);
  const float d3 = (px - ax) * (cy - ay) - (cx - ax) * (py - ay);
  const bool hasNeg = (d1 < 0.0f) || (d2 < 0.0f) || (d3 < 0.0f);
  const bool hasPos = (d1 > 0.0f) || (d2 > 0.0f) || (d3 > 0.0f);
  return !(hasNeg && hasPos);
}

// Cached freestanding 3D stereoscopic vehicle chevron (rendered ONCE per theme/pitch -> <0.12ms blit!)
static LmSprite s_beaconCache;
static int s_beaconCacheKey = -1;

static void lmDraw3DVehicleBeacon(bool dark, int vehPxX, int vehPxY, uint8_t pitchDeg) {
  static constexpr int kBx0 = -36, kBx1 = 38;
  static constexpr int kBy0 = -38, kBy1 = 42;
  static constexpr int kBw = kBx1 - kBx0 + 1;
  static constexpr int kBh = kBy1 - kBy0 + 1;
  const int cacheKey = ((int)pitchDeg << 1) | (dark ? 1 : 0);

  if (lmSpriteAlloc(s_beaconCache, kBw, kBh)) {
    if (s_beaconCacheKey != cacheKey) {
      s_beaconCacheKey = cacheKey;
      lmSpriteClear(s_beaconCache);

      // Subtle perspective foreshortening so chevron lays naturally onto tilted 3D road!
      const float ySq = 1.0f - ((float)pitchDeg / 60.0f) * 0.22f;
      const float ax = 0.0f,   ay = -32.5f * ySq;
      const float lx = -27.5f, ly =  21.5f * ySq;
      const float rx =  27.5f, ry =  21.5f * ySq;
      const float nx = 0.0f,   ny =   9.5f * ySq;
      const float bev = 6.0f * ySq;

      const uint16_t shadowCol     = rgb565(0x06, 0x0E, 0x1A);
      const uint16_t arrowLeftTop  = rgb565(0x72, 0xC8, 0xFF);
      const uint16_t arrowLeftBot  = rgb565(0x1E, 0x76, 0xF5);
      const uint16_t arrowRightTop = rgb565(0x16, 0x5E, 0xD8);
      const uint16_t arrowRightBot = rgb565(0x0A, 0x39, 0x98);
      const uint16_t bevelLeft     = rgb565(0x0C, 0x44, 0xA4);
      const uint16_t bevelRight    = rgb565(0x06, 0x26, 0x66);
      const uint16_t ridgeSpec     = rgb565(0xD4, 0xF0, 0xFF);
      const uint16_t edgeOutline   = dark ? rgb565(0xB8, 0xE2, 0xFF) : rgb565(0xFF, 0xFF, 0xFF);

      static const float kOff[4][2] = {
        {-0.25f, -0.25f}, {0.25f, -0.25f}, {-0.25f, 0.25f}, {0.25f, 0.25f}
      };
      static const float kShdOff[5][3] = {
        {0.0f, 0.0f, 0.42f}, {-3.2f, 0.0f, 0.145f}, {3.2f, 0.0f, 0.145f},
        {0.0f, -3.2f, 0.145f}, {0.0f, 3.2f, 0.145f}
      };

      for (int sy = 0; sy < kBh; ++sy) {
        const float fy = (float)(kBy0 + sy);
        for (int sx = 0; sx < kBw; ++sx) {
          const float fx = (float)(kBx0 + sx);

          // 1) Soft shaped 3D cast drop shadow
          float shdCov = 0.0f;
          const float shx = fx - 2.4f;
          const float shy = fy - 9.5f;
          for (int k = 0; k < 5; ++k) {
            const float tx = shx + kShdOff[k][0];
            const float ty = shy + kShdOff[k][1];
            if (lmPointInTriF(tx, ty, ax, ay, lx, ly + 2.4f, nx, ny + 2.4f) ||
                lmPointInTriF(tx, ty, ax, ay, nx, ny + 2.4f, rx, ry + 2.4f)) {
              shdCov += kShdOff[k][2];
            }
          }
          if (shdCov > 0.0f) {
            const uint32_t sa = (uint32_t)(shdCov * (dark ? 170.0f : 120.0f));
            if (sa > 0u) lmSpriteOver(s_beaconCache, sx, sy, shadowCol, sa);
          }

          // 2) Crisp 1.6px contrast edge outline
          if (lmPointInTriF(fx, fy, ax, ay - 2.0f, lx - 2.0f, ly + bev + 1.4f, nx, ny + bev + 1.6f) ||
              lmPointInTriF(fx, fy, ax, ay - 2.0f, nx, ny + bev + 1.6f, rx + 2.0f, ry + bev + 1.4f)) {
            lmSpriteOver(s_beaconCache, sx, sy, edgeOutline, dark ? 155u : 135u);
          }

          // 3) 2x2 supersampled anti-aliased 3D faceted prism + deep bevel skirt
          if (fx >= -30.5f && fx <= 30.5f && fy >= -35.0f && fy <= 31.0f) {
            uint32_t sumR = 0, sumG = 0, sumB = 0;
            int hit = 0;
            for (int s = 0; s < 4; ++s) {
              const float ssx = fx + kOff[s][0];
              const float ssy = fy + kOff[s][1];
              uint16_t sc = 0;
              bool inside = false;
              const float gradT = (ssy - ay) / (ly - ay);

              if (lmPointInTriF(ssx, ssy, ax, ay, lx, ly, nx, ny)) {
                sc = lmLerp565(arrowLeftTop, arrowLeftBot, gradT);
                if (ssx > -1.9f && ssy > ay + 2.4f && ssy < ny - 0.5f) {
                  const float ridgeA = (1.9f + ssx) / 1.9f;
                  sc = lmBlend565(sc, ridgeSpec, (uint32_t)(ridgeA * 160.0f));
                }
                inside = true;
              } else if (lmPointInTriF(ssx, ssy, ax, ay, nx, ny, rx, ry)) {
                sc = lmLerp565(arrowRightTop, arrowRightBot, gradT);
                if (ssx < 1.4f && ssy > ay + 2.4f && ssy < ny - 0.5f) {
                  const float ridgeA = (1.4f - ssx) / 1.4f;
                  sc = lmBlend565(sc, ridgeSpec, (uint32_t)(ridgeA * 85.0f));
                }
                inside = true;
              } else if (lmPointInTriF(ssx, ssy, lx, ly, nx, ny, lx, ly + bev) ||
                         lmPointInTriF(ssx, ssy, nx, ny, nx, ny + bev, lx, ly + bev)) {
                sc = bevelLeft;
                inside = true;
              } else if (lmPointInTriF(ssx, ssy, nx, ny, rx, ry, rx, ry + bev) ||
                         lmPointInTriF(ssx, ssy, nx, ny, rx, ry + bev, nx, ny + bev)) {
                sc = bevelRight;
                inside = true;
              }
              if (inside) {
                sumR += (sc >> 11) & 0x1Fu;
                sumG += (sc >> 5) & 0x3Fu;
                sumB += sc & 0x1Fu;
                hit++;
              }
            }
            if (hit > 0) {
              const uint16_t avgCol = (uint16_t)(((sumR / (uint32_t)hit) << 11) |
                                                 ((sumG / (uint32_t)hit) << 5) |
                                                 (sumB / (uint32_t)hit));
              lmSpriteOver(s_beaconCache, sx, sy, avgCol, (uint32_t)(hit * 255 / 4));
            }
          }
        }
      }
    }
    lmSpriteBlit(s_beaconCache, vehPxX + kBx0, vehPxY + kBy0);
  }
}

// Exact 2-background Porter-Duff matting into a tight PSRAM LmSprite:
// Renders arbitrary haloed text/icon/ring/bilinear widgets ONCE per data change (~1Hz)
// and replays them at 35fps in <0.15ms per sprite with 100% exact anti-aliased alpha!
template <typename DrawFn>
static void lmBakeHudRect(LmSprite& sp, int rx0, int ry0, int rw, int rh, DrawFn drawFn) {
  if (!s_lmFb || rw <= 0 || rh <= 0) return;
  if (rx0 < 0) { rw += rx0; rx0 = 0; }
  if (ry0 < 0) { rh += ry0; ry0 = 0; }
  if (rx0 + rw > PANEL_W) rw = PANEL_W - rx0;
  if (ry0 + rh > PANEL_H) rh = PANEL_H - ry0;
  if (rw <= 0 || rh <= 0) return;
  if (!lmSpriteAlloc(sp, rw, rh)) return;

  // Pass A: render over pure black (0x0000) -> premultiplied RGB
  for (int sy = 0; sy < rh; ++sy) {
    memset(s_lmFb + (size_t)(ry0 + sy) * PANEL_W + rx0, 0x00, (size_t)rw * sizeof(uint16_t));
  }
  drawFn();
  for (int sy = 0; sy < rh; ++sy) {
    memcpy(sp.rgb + (size_t)sy * (size_t)rw,
           s_lmFb + (size_t)(ry0 + sy) * PANEL_W + rx0,
           (size_t)rw * sizeof(uint16_t));
  }

  // Pass B: render over pure white (0xFFFF) -> recover exact 8-bit alpha & un-premultiplied RGB
  for (int sy = 0; sy < rh; ++sy) {
    memset(s_lmFb + (size_t)(ry0 + sy) * PANEL_W + rx0, 0xFF, (size_t)rw * sizeof(uint16_t));
  }
  drawFn();
  for (int sy = 0; sy < rh; ++sy) {
    const uint16_t* fbRow = s_lmFb + (size_t)(ry0 + sy) * PANEL_W + rx0;
    uint16_t* spRgb = sp.rgb + (size_t)sy * (size_t)rw;
    uint8_t* spAlp = sp.alpha + (size_t)sy * (size_t)rw;
    int16_t rMin = (int16_t)rw;
    int16_t rMax = -1;
    for (int sx = 0; sx < rw; ++sx) {
      const uint16_t c0 = spRgb[sx];
      const uint16_t c1 = fbRow[sx];
      const int g0 = (int)((c0 >> 5) & 0x3Fu);
      const int g1 = (int)((c1 >> 5) & 0x3Fu);
      const int dg = g1 - g0;
      if (dg >= 63) {
        spAlp[sx] = 0u;
      } else {
        if (sx < rMin) rMin = (int16_t)sx;
        if (sx > rMax) rMax = (int16_t)sx;
        if (dg <= 0) {
          spAlp[sx] = 255u;
        } else {
          uint32_t a = (uint32_t)((63 - dg) * 255 + 31) / 63u;
          if (a > 255u) a = 255u;
          spAlp[sx] = (uint8_t)a;
          const uint32_t r0 = (c0 >> 11) & 0x1Fu;
          const uint32_t b0 = c0 & 0x1Fu;
          uint32_t fr = (r0 * 255u + a / 2u) / a; if (fr > 31u) fr = 31u;
          uint32_t fg = ((uint32_t)g0 * 255u + a / 2u) / a; if (fg > 63u) fg = 63u;
          uint32_t fb = (b0 * 255u + a / 2u) / a; if (fb > 31u) fb = 31u;
          spRgb[sx] = (uint16_t)((fr << 11) | (fg << 5) | fb);
        }
      }
    }
    sp.rowMin[sy] = rMin;
    sp.rowMax[sy] = rMax;
  }
}

static uint32_t lmBitmapAreaHash(int areaId) {
  const NaviBitmapArea* a = naviBitmapArea(areaId);
  if (!a || !a->valid || a->w == 0 || a->h == 0) return 0u;
  uint32_t h = 2166136261u;
  h = (h ^ (uint32_t)a->w) * 16777619u;
  h = (h ^ (uint32_t)a->h) * 16777619u;
  h = (h ^ (uint32_t)a->bpp) * 16777619u;
  const uint32_t n = (uint32_t)a->h * (uint32_t)a->bpr;
  const uint32_t lim = (n > sizeof(a->buf)) ? (uint32_t)sizeof(a->buf) : n;
  for (uint32_t i = 0; i < lim; ++i) {
    h = (h ^ a->buf[i]) * 16777619u;
  }
  return h ? h : 1u;
}

static uint32_t lmStrHash(const char* s) {
  uint32_t h = 2166136261u;
  if (!s) return h;
  while (*s) { h = (h ^ (uint8_t)(*s++)) * 16777619u; }
  return h;
}

static LmSprite s_curRoadCache;
static uint32_t s_curRoadKey = 0xFFFFFFFFu;
static int s_curRoadX = 16, s_curRoadY = 324;
static LmSprite s_turnIconCache;
static uint32_t s_turnIconKey = 0xFFFFFFFFu;
static int s_turnIconX = 77, s_turnIconY = 45;
static LmSprite s_turnDistCache;
static uint32_t s_turnDistKey = 0xFFFFFFFFu;
static int s_turnDistX = 10, s_turnDistY = 166;
static LmSprite s_turnRoadCache;
static uint32_t s_turnRoadKey = 0xFFFFFFFFu;
static int s_turnRoadX = 16, s_turnRoadY = 114;
static LmSprite s_speedHudCache;
static uint32_t s_speedHudKey = 0xFFFFFFFFu;
static int s_speedHudX = 0, s_speedHudY = 0;
static LmSprite s_botHudCache;
static uint32_t s_botHudKey = 0xFFFFFFFFu;

void liveMapRenderDraw(const LiveMapFrame& frame, const NavData& nav,
                       bool connected, bool navActive, uint32_t now,
                       uint16_t zoomX100, uint32_t zoomChangedMs,
                       uint8_t view3dPitchDeg) {
  s_lmFb = gfx->buffer();
  if (!s_lmFb) return;
  lmEnsureClipLut();

  const bool dark = uiIsDark();
  // 4-Tier Solid Tonal Hierarchy + Shadow Separation (synced 1:1 from road_style_175_config.json):
  //   - Dark OLED ("暗影立体层级"): #0B0E14 canvas, #05070B shadow seam (1.4px),
  //     solid 4-tier grays (#6C7A8D -> #4A5565 -> #323B47 -> #212731) — zero parallel white-stripe glare!
  //   - Day ("白昼柔和钢灰立体"): #FFFFFF pure canvas, #8B96A2 subtle edge (0.6px),
  //     4-tier steel solids (#56656C / #65788B / #636669 / #566A7B) + bold 5.6px route ribbon!
  const uint16_t mapBg       = dark ? rgb565(0x0B, 0x0E, 0x14) : rgb565(0xFF, 0xFF, 0xFF);
  const uint16_t hudHalo     = dark ? rgb565(0x00, 0x00, 0x00) : mapBg;
  const uint16_t cCase       = dark ? rgb565(0x05, 0x07, 0x0B) : rgb565(0x8B, 0x96, 0xA2);
  const uint16_t cMinor      = dark ? rgb565(0x21, 0x27, 0x31) : rgb565(0x56, 0x6A, 0x7B);
  const uint16_t cTert       = dark ? rgb565(0x32, 0x3B, 0x47) : rgb565(0x63, 0x66, 0x69);
  const uint16_t cSec        = dark ? rgb565(0x4A, 0x55, 0x65) : rgb565(0x65, 0x78, 0x8B);
  const uint16_t cMajor      = dark ? rgb565(0x6C, 0x7A, 0x8D) : rgb565(0x56, 0x65, 0x6C);
  const float rMinor         = dark ? 1.20f : 2.10f;
  const float rTert          = dark ? 2.00f : 2.60f;
  const float rSec           = dark ? 3.00f : 3.60f;
  const float rMajor         = dark ? 4.10f : 4.10f;
  const float caseW          = dark ? 1.40f : 0.60f;
  const float rRoute         = dark ? 3.60f : 5.60f;
  const uint16_t pillText    = dark ? rgb565(0xFF, 0xFF, 0xFF) : rgb565(0x0F, 0x22, 0x1A);
  const uint16_t mutedText   = dark ? rgb565(0xA4, 0xB2, 0xC2) : rgb565(0x2D, 0x4D, 0x3E);
  const uint16_t navAccent = dark ? rgb565(0x38, 0xBD, 0xF8) : rgb565(0x0B, 0x57, 0xD0);
  const uint16_t dangerRed = rgb565(0xEF, 0x44, 0x44);

  const bool fresh = liveMapIsFresh(frame, now);
  const uint16_t fZoom = (frame.zoomX100 >= 30u && frame.zoomX100 <= 300u) ? frame.zoomX100 : 100u;
  const uint16_t curZoom = (zoomX100 >= 30u && zoomX100 <= 300u) ? zoomX100 : 100u;
  const float relScale = (float)curZoom / (float)fZoom;

  // Resolve HUD telemetry values BEFORE clearing framebuffer so dirty HUD caches bake in-place!
  const int32_t rawCruiseSpd = cruiseValue(nav.cruiseSpeed, now);
  int32_t speedKph = -1;
  if (navActive && nav.spd >= 0.0f) speedKph = (int32_t)(nav.spd + 0.5f);
  else if (rawCruiseSpd >= 0) speedKph = (rawCruiseSpd + 5) / 10;
  else if (nav.spd >= 0.0f) speedKph = (int32_t)(nav.spd + 0.5f);
  else if (fresh) speedKph = (frame.speedTenths + 5) / 10;

  const int32_t dispSpd = (speedKph >= 0) ? speedKph : 0;
  const int32_t limKph = navActive
      ? effectiveNavSpeedLimit(nav.spdLimit, nav.cruiseLimit, now)
      : cruiseValue(nav.cruiseLimit, now);
  const bool overSpd = (speedKph >= 0 && limKph > 0) &&
      (navActive
           ? (nav.navOverspeed || nav.navOverspeedLevel >= 165u)
           : (nav.cruiseOverspeed || nav.cruiseOverspeedLevel >= 165u));
  const int32_t pilotSec = pilotTrafficLightSeconds(nav.pilotLight, now);
  const int32_t navTlSec = (navActive && nav.tlS > 0 && nav.tlStatus > 0) ? nav.tlS : -1;
  const int32_t activeTlSec = (pilotSec > 0) ? pilotSec : navTlSec;
  const uint8_t activeTlSt = (pilotSec > 0) ? (uint8_t)nav.pilotLight.status : (uint8_t)nav.tlStatus;
  const int32_t osmDist = osmSignalDistance(nav.osmSignal, now);
  const int drawAct = (nav.act > 0) ? nav.act : 9;

  // 0) Rebuild ONLY changed HUD sprites in PSRAM (~1Hz -> <0.15ms blit on 34/35 motion frames!)
  // Layout synced from user-saved layout_175_config.json (nav & cruise independent positions)
  const uint32_t a4Hash = lmBitmapAreaHash(4);
  const uint32_t curRoadKey = (a4Hash * 33u) ^ (navActive ? 0x11111111u : 0x22222222u) ^
                              (dark ? 0x5A5A5A5Au : 0x13579BDFu);
  if (curRoadKey != s_curRoadKey) {
    s_curRoadKey = curRoadKey;
    if (a4Hash != 0u) {
      const int roadCx = navActive ? 79 : 97;
      const int roadCy = navActive ? 270 : 257;
      const int roadMaxW = navActive ? 122 : 138;
      s_curRoadX = navActive ? 16 : 26;
      s_curRoadY = navActive ? 324 : 307;
      const int bakeW = navActive ? 176 : 200;
      lmBakeHudRect(s_curRoadCache, s_curRoadX, s_curRoadY, bakeW, 52, [&]() {
        lmDrawRoadNameTransparent(roadCx, roadCy, roadMaxW, pillText, hudHalo);
      });
    } else if (s_curRoadCache.alpha) {
      lmSpriteClear(s_curRoadCache);
    }
  }

  if (navActive) {
    char nextDistBuf[24];
    if (nav.nextM >= 0) lmFormatMeters(nav.nextM, nextDistBuf, sizeof(nextDistBuf), false);
    else snprintf(nextDistBuf, sizeof(nextDistBuf), "%s", lmActionLabel(drawAct));
    int distPx = 32;
    int distW = naviTextWidth(nextDistBuf, distPx);
    if (distW > 132) { distPx = 24; distW = naviTextWidth(nextDistBuf, distPx); }
    const char* fallbackLbl = lmActionLabel(drawAct);

    // 3 independent top-left widgets (layout_175_config.json):
    //   turnIcon center=(90, 65) size=50 -> top-left=(65, 40)
    //   nextRoad center=(90, 109) fontSize=24
    //   turnDist center=(79, 152) fontSize=32
    const uint32_t iconKey = ((uint32_t)drawAct * 65537u) ^ (dark ? 0xAAu : 0x55u);
    if (iconKey != s_turnIconKey) {
      s_turnIconKey = iconKey;
      s_turnIconX = 77;
      s_turnIconY = 45;
      lmBakeHudRect(s_turnIconCache, s_turnIconX, s_turnIconY, 80, 80, [&]() {
        naviDrawActionIconHalo(drawAct, 65, 40, 50, navAccent, hudHalo, 3);
      });
    }

    const uint32_t distKey = (lmStrHash(nextDistBuf) * 33u) ^ (dark ? 0xAAu : 0x55u);
    if (distKey != s_turnDistKey) {
      s_turnDistKey = distKey;
      s_turnDistX = 10;
      s_turnDistY = 166;
      lmBakeHudRect(s_turnDistCache, s_turnDistX, s_turnDistY, 194, 62, [&]() {
        const int distTopY = 152 - distPx / 2;
        naviDrawTextCenterHalo(nextDistBuf, 79, distTopY, distPx, pillText, hudHalo, 3);
      });
    }

    const uint32_t a2Hash = lmBitmapAreaHash(2);
    const uint32_t rdKey = (a2Hash * 33u) ^ ((uint32_t)drawAct * 7u) ^ (dark ? 0xAAu : 0x55u);
    if (rdKey != s_turnRoadKey) {
      s_turnRoadKey = rdKey;
      s_turnRoadX = 16;
      s_turnRoadY = 114;
      lmBakeHudRect(s_turnRoadCache, s_turnRoadX, s_turnRoadY, 204, 54, [&]() {
        if (!lmDrawNextRoadCenteredTransparent(90, 109, 140, 24, mutedText, hudHalo)) {
          naviDrawTextCenterHalo(fallbackLbl, 90, 97, 24, mutedText, hudHalo, 2);
        }
      });
    }
  }

  {
    uint32_t spdKey = 2166136261u;
    spdKey = (spdKey ^ (navActive ? 1u : 0u)) * 16777619u;
    spdKey = (spdKey ^ (uint32_t)dispSpd) * 16777619u;
    spdKey = (spdKey ^ (uint32_t)limKph) * 16777619u;
    spdKey = (spdKey ^ (overSpd ? 1u : 0u)) * 16777619u;
    spdKey = (spdKey ^ (dark ? 1u : 0u)) * 16777619u;
    if (spdKey != s_speedHudKey) {
      s_speedHudKey = spdKey;
      char spdNum[12];
      snprintf(spdNum, sizeof(spdNum), "%ld", (long)dispSpd);
      const uint16_t spdCol = overSpd ? dangerRed : pillText;
      if (navActive) {
        s_speedHudX = 326; s_speedHudY = 170;
        lmBakeHudRect(s_speedHudCache, 326, 170, 132, 176, [&]() {
          const int spdCx = (dispSpd >= 100) ? 302 : 306;
          naviDrawTextCenterHalo(spdNum, spdCx, 139, 40, spdCol, hudHalo, 3);
          naviDrawTextCenterHalo("km/h", spdCx, 181, 16, mutedText, hudHalo, 2);
          if (limKph > 0) {
            const int limCx = 304;
            const float lcx = (float)uiToPhys(limCx);
            const float lcy = (float)uiToPhys(236);
            lmDrawHollowRingAA(lcx, lcy, 30.5f, 3.2f, dangerRed, hudHalo);
            char limStr[10];
            snprintf(limStr, sizeof(limStr), "%ld", (long)limKph);
            const int limPx = (limKph >= 100) ? 24 : 32;
            const int limY = (limKph >= 100) ? (236 - 10) : (236 - 14);
            naviDrawTextCenterHalo(limStr, limCx, limY, limPx, pillText, hudHalo, 2);
          }
        });
      } else {
        // Cruise right-side speed & enlarged speed-limit ring: speed=(308,146), limit=(308,222) r=30.5px
        s_speedHudX = 330; s_speedHudY = 154;
        lmBakeHudRect(s_speedHudCache, 330, 154, 132, 176, [&]() {
          const int spdCx = (dispSpd >= 100) ? 303 : 308;
          naviDrawTextCenterHalo(spdNum, spdCx, 126, 40, spdCol, hudHalo, 3);
          naviDrawTextCenterHalo("km/h", spdCx, 168, 16, mutedText, hudHalo, 2);
          if (limKph > 0) {
            const float lcx = (float)uiToPhys(spdCx);
            const float lcy = (float)uiToPhys(222);
            lmDrawHollowRingAA(lcx, lcy, 30.5f, 3.2f, dangerRed, hudHalo);
            char limStr[10];
            snprintf(limStr, sizeof(limStr), "%ld", (long)limKph);
            const int limPx = (limKph >= 100) ? 24 : 32;
            const int limY = (limKph >= 100) ? (222 - 10) : (222 - 14);
            naviDrawTextCenterHalo(limStr, spdCx, limY, limPx, pillText, hudHalo, 2);
          }
        });
      }
    }
  }

  {
    uint32_t botKey = 2166136261u;
    botKey = (botKey ^ (navActive ? 1u : 0u)) * 16777619u;
    botKey = (botKey ^ (uint32_t)activeTlSec) * 16777619u;
    botKey = (botKey ^ (uint32_t)activeTlSt) * 16777619u;
    botKey = (botKey ^ (uint32_t)(navActive ? nav.distM : -1)) * 16777619u;
    botKey = (botKey ^ (navActive ? lmStrHash(nav.eta.c_str()) : 0u)) * 16777619u;
    botKey = (botKey ^ (uint32_t)osmDist) * 16777619u;
    botKey = (botKey ^ (connected ? 1u : 0u)) * 16777619u;
    botKey = (botKey ^ (dark ? 1u : 0u)) * 16777619u;
    if (botKey != s_botHudKey) {
      s_botHudKey = botKey;
      lmBakeHudRect(s_botHudCache, 84, 368, 298, 72, [&]() {
        if (activeTlSec > 0) {
          lmDrawTrafficLightHud(navActive ? 290 : 292, activeTlSt, activeTlSec, dark, hudHalo);
        } else if (navActive) {
          char botText[36];
          uint16_t botColor = pillText;
          if (nav.distM >= 0) {
            char remBuf[16];
            lmFormatMeters(nav.distM, remBuf, sizeof(remBuf), true);
            if (nav.eta.length() >= 4 && nav.eta != "-") {
              snprintf(botText, sizeof(botText), "%s  %s", remBuf, nav.eta.c_str());
            } else {
              snprintf(botText, sizeof(botText), "剩余 %s", remBuf);
            }
          } else if (osmDist >= 0) {
            snprintf(botText, sizeof(botText), "前方路口 %ld米", (long)osmDist);
            botColor = dark ? P.amber : rgb565(0xB4, 0x53, 0x09);
          } else {
            snprintf(botText, sizeof(botText), "导航中");
            botColor = dark ? P.green : rgb565(0x15, 0x80, 0x3D);
          }
          naviDrawTextCenterHalo(botText, SCREEN_CX, 298, 20, botColor, hudHalo, 3);
        } else {
          char botText[32];
          uint16_t botColor = mutedText;
          if (osmDist >= 0) {
            snprintf(botText, sizeof(botText), "前方路口 %ld米", (long)osmDist);
            botColor = dark ? P.amber : rgb565(0xB4, 0x53, 0x09);
          } else {
            snprintf(botText, sizeof(botText), connected ? "已连接" : "未连接");
            botColor = connected ? (dark ? P.green : rgb565(0x15, 0x80, 0x3D)) : mutedText;
          }
          naviDrawTextCenterHalo(botText, SCREEN_CX, 301, 20, botColor, hudHalo, 3);
        }
      });
    }
  }

  // Fast 32-bit paired circular canvas fill (#0B0E14 obsidian dark / #EBF3F7 paper day; #000000 outside clip)
  {
    const uint32_t bgPair = ((uint32_t)mapBg << 16) | (uint32_t)mapBg;
    for (int y = 0; y < PANEL_H; ++y) {
      uint16_t* row = s_lmFb + (size_t)y * PANEL_W;
      const int span = s_clipSpan[y];
      if (span < 0) {
        memset(row, 0, PANEL_W * sizeof(uint16_t));
        continue;
      }
      const int xFrom = LM_CX - span;
      const int xTo = LM_CX + span;
      if (xFrom > 0) memset(row, 0, (size_t)xFrom * sizeof(uint16_t));
      int x = xFrom;
      if ((uintptr_t)(row + x) & 2u) row[x++] = mapBg;
      uint32_t* p32 = (uint32_t*)(row + x);
      const int pairs = (xTo - x + 1) >> 1;
      for (int i = 0; i < pairs; ++i) p32[i] = bgPair;
      x += pairs << 1;
      if (x <= xTo) row[x] = mapBg;
      if (xTo + 1 < PANEL_W) memset(row + xTo + 1, 0, (size_t)(PANEL_W - xTo - 1) * sizeof(uint16_t));
    }
  }

  // Step 35fps unified SE(2) motion (forward glide + linear rotation)
  const float rawPktHdg = (fresh && frame.headingTenths < 3600u)
      ? ((float)frame.headingTenths * 0.1f)
      : (float)nav.hdg;
  const LiveMapMotionPose pose = fresh
      ? lmMotionStep(frame, now, rawPktHdg)
      : LiveMapMotionPose{rawPktHdg, 0.0f, 0.0f, 1.0f};
  const float rotRad = (fresh && frame.headingTenths < 3600u)
      ? (lmWrap180(rawPktHdg - pose.dispHdg) * 0.0174532925f)
      : 0.0f;
  const float effScale = relScale * pose.dispScaleRatio * kUiScaleF;
  const float rotCs = cosf(rotRad) * effScale;
  const float rotSn = sinf(rotRad) * effScale;
  // Anchor map rotation, forward glide, route trim, 3D homography, and 3D vehicle beacon
  // at saved lower-third center (nav: 180,263 -> phys 233,340; cruise: 180,262 -> phys 233,339)!
  const uint8_t effPitchDeg = (view3dPitchDeg <= 60u) ? view3dPitchDeg : 60u;
  // Saved view3d_175_config.json parameters: pitchDeg=44 (live-tunable), camDist=530, widthTaper=85%, horizonFade=0%
  static constexpr float kView3DCamDist = 530.0f;
  static constexpr float kView3DWidthTaper = 0.85f;
  static constexpr uint8_t kView3DHorizonFadePct = 0u;
  const int vehPxX = LM_CX;
  const int vehPxY = uiToPhys(navActive ? 263 : 262);
  const float offRight = pose.dispRightPx;
  const float offFwd = pose.dispFwdPx;
  const float fVehX = (float)vehPxX;
  const float fVehY = (float)vehPxY;
  const float pitchRad = (float)effPitchDeg * 0.0174532925f;
  const float sinP = (effPitchDeg > 0u) ? sinf(pitchRad) : 0.0f;
  const float cosP = (effPitchDeg > 0u) ? cosf(pitchRad) : 1.0f;
  const float vMax = (sinP > 0.01f)
      ? (((kView3DCamDist * 0.72f) / sinP < 340.0f) ? ((kView3DCamDist * 0.72f) / sinP) : 340.0f)
      : 340.0f;
  const LmView3DProj proj3d = {
      fVehX, fVehY, sinP, cosP, kView3DCamDist, vMax, (effPitchDeg > 0u)
  };
  auto xformFlatOffset = [rotCs, rotSn, offRight, offFwd](const LmPtF& in) -> LmPtF {
    const float dx = (in.x - 180.0f) - offRight;
    const float dy = (in.y - 180.0f) + offFwd;
    return {
        dx * rotCs - dy * rotSn,
        dx * rotSn + dy * rotCs
    };
  };

  if (fresh && frame.segCount > 0) {
    lmEnsureCurveCache(frame);

    // Transform cached smooth road polylines (0..3) into vehicle-centered flat offsets -> 3D homography
    static constexpr int kMaxDrawPts = 192;
    static LmPtF flatPts[kMaxDrawPts];
    auto drawRoadClass = [&](uint8_t cls, float r, uint16_t col) {
      for (int ci = 0; ci < s_curveCache.chainCount; ++ci) {
        const LmCurveChain& ch = s_curveCache.chains[ci];
        if (ch.roadClass != cls) continue;
        const int cnt = (ch.count <= kMaxDrawPts) ? (int)ch.count : kMaxDrawPts;
        if (cnt < 2) continue;
        const LmPtF* src = s_curveCache.pts + ch.startIdx;
        for (int k = 0; k < cnt; ++k) flatPts[k] = xformFlatOffset(src[k]);
        lmDrawFlatChain3DAA(flatPts, cnt, r, kView3DWidthTaper, col, ch.closed, proj3d);
      }
    };

    // Layer A: L0 fine residential alleys (quiet solid background grid)
    drawRoadClass(0u, rMinor, cMinor);

    // Layer B: L1 tertiary feeder streets (subtle shadow casing + solid fill)
    if (caseW > 0.05f) {
      drawRoadClass(1u, rTert + caseW * 0.65f, cCase);
    }
    drawRoadClass(1u, rTert, cTert);

    // Layer C: L2 secondary/ramps + L3 major arterials (clean shadow separation + 4-tier solids)
    if (caseW > 0.05f) {
      drawRoadClass(2u, rSec + caseW * 0.85f, cCase);
      drawRoadClass(3u, rMajor + caseW, cCase);
    }
    drawRoadClass(2u, rSec, cSec);
    drawRoadClass(3u, rMajor, cMajor);

    // Layer D: Bold vivid orange navigation route ribbon (front-trimmed in flat ground space, then 3D projected!)
    // Real-time 35fps front-trim right at the vehicle origin (0, 0) so passed track melts away smoothly!
    struct LmRtChainDraw {
      uint16_t startIdx;
      uint16_t count;
      uint8_t cls;
    };
    static LmRtChainDraw rtChains[kLmMaxChains];
    int rtChainN = 0;
    static LmPtF rtPts[kLmMaxCurvePts];
    int rtPtN = 0;

    int trimChain = -1;
    int trimSeg = -1;
    float trimT = 0.0f;
    LmPtF trimPt = {0.0f, 0.0f};
    float bestD2 = 42.0f * 42.0f;
    float cumLen = 0.0f;

    for (int ci = 0; ci < s_curveCache.chainCount; ++ci) {
      const LmCurveChain& ch = s_curveCache.chains[ci];
      if (ch.roadClass < 4u || ch.roadClass > 6u) continue;
      if (rtChainN >= kLmMaxChains || rtPtN + ch.count > kLmMaxCurvePts) break;
      const int start = rtPtN;
      const LmPtF* src = s_curveCache.pts + ch.startIdx;
      for (int k = 0; k < ch.count; ++k) {
        rtPts[rtPtN++] = xformFlatOffset(src[k]);
      }
      const int cIdx = rtChainN++;
      rtChains[cIdx] = {(uint16_t)start, ch.count, ch.roadClass};

      for (int k = 0; k + 1 < ch.count && cumLen <= 280.0f; ++k) {
        const LmPtF& p0 = rtPts[start + k];
        const LmPtF& p1 = rtPts[start + k + 1];
        const float dx = p1.x - p0.x;
        const float dy = p1.y - p0.y;
        const float len2 = dx * dx + dy * dy;
        const float len = (len2 > 1e-4f) ? sqrtf(len2) : 0.0f;
        float t = 0.0f;
        if (len2 > 1e-4f) {
          t = ((-p0.x) * dx + (-p0.y) * dy) / len2;
          if (t < 0.0f) t = 0.0f;
          if (t > 1.0f) t = 1.0f;
        }
        const float px = p0.x + t * dx;
        const float py = p0.y + t * dy;
        const float d2 = px * px + py * py;
        if (d2 < bestD2) {
          bestD2 = d2;
          trimChain = cIdx;
          trimSeg = k;
          trimT = t;
          trimPt = {px, py};
        }
        cumLen += len;
      }
    }

    if (rtChainN > 0) {
      const uint16_t cRouteClearCase = dark ? rgb565(0x5C, 0x1F, 0x00) : rgb565(0x8E, 0x30, 0x08);
      const uint16_t cRouteSlowCase  = dark ? rgb565(0x58, 0x1A, 0x00) : rgb565(0x82, 0x22, 0x08);
      const uint16_t cRouteJamCase   = dark ? rgb565(0x4E, 0x0A, 0x0A) : rgb565(0x7F, 0x1D, 0x1D);
      const uint16_t cRouteClearFill = dark ? rgb565(0xFF, 0x76, 0x0A) : rgb565(0xFF, 0x6E, 0x00);
      const uint16_t cRouteSlowFill  = dark ? rgb565(0xFF, 0x52, 0x00) : rgb565(0xFF, 0x48, 0x00);
      const uint16_t cRouteJamFill   = rgb565(0xE5, 0x2E, 0x2E);
      const int startCi = (trimChain >= 0) ? trimChain : 0;
      const float routeTaper = kView3DWidthTaper * 0.85f;

      for (int pass = 0; pass < 2; ++pass) {
        const float rad = (pass == 0) ? (rRoute + 1.35f) : rRoute;
        for (int ci = startCi; ci < rtChainN; ++ci) {
          const LmRtChainDraw& rc = rtChains[ci];
          const uint16_t col = (pass == 0)
              ? ((rc.cls == 4u) ? cRouteClearCase : (rc.cls == 5u ? cRouteSlowCase : cRouteJamCase))
              : ((rc.cls == 4u) ? cRouteClearFill : (rc.cls == 5u ? cRouteSlowFill : cRouteJamFill));
          if (ci == trimChain) {
            int outN = 0;
            if (trimT < 0.98f) flatPts[outN++] = trimPt;
            for (int k = trimSeg + 1; k < rc.count && outN < kMaxDrawPts; ++k) {
              flatPts[outN++] = rtPts[rc.startIdx + k];
            }
            if (outN >= 2) lmDrawFlatChain3DAA(flatPts, outN, rad, routeTaper, col, false, proj3d);
          } else {
            lmDrawFlatChain3DAA(rtPts + rc.startIdx, rc.count, rad, routeTaper, col, false, proj3d);
          }
        }
      }
    }

    // Layer E: Smooth cockpit depth vignette fade (0% per saved view3d_175_config.json!)
    lmApplyCockpitVignette(dark, kView3DHorizonFadePct);
  } else {
    naviDrawTextCenter(connected ? "等待地图数据" : "未连接手机",
                       SCREEN_CX, SCREEN_H / 2 - 54, 20, mutedText, mapBg);
  }

  // Larger freestanding 3D stereoscopic vehicle chevron with subtle pitch foreshortening (<0.12ms!)
  lmDraw3DVehicleBeacon(dark, vehPxX, vehPxY, effPitchDeg);

  // Blit cached PSRAM HUD sprites (~0.6ms TOTAL across all widgets at 35fps!)
  if (a4Hash != 0u) lmSpriteBlit(s_curRoadCache, s_curRoadX, s_curRoadY);
  lmDrawCompassDial(navActive ? 28 : 22, navActive ? 180 : 186, pose.dispHdg, hudHalo, mutedText);
  if (navActive) {
    lmDrawTopProgressArc(nav, dark, hudHalo);
    lmSpriteBlit(s_turnIconCache, s_turnIconX, s_turnIconY);
    lmSpriteBlit(s_turnDistCache, s_turnDistX, s_turnDistY);
    lmSpriteBlit(s_turnRoadCache, s_turnRoadX, s_turnRoadY);
  }
  lmSpriteBlit(s_speedHudCache, s_speedHudX, s_speedHudY);
  lmSpriteBlit(s_botHudCache, 84, 368);

  // Brief live zoom-radius toast for 1.8s after two-finger pinch zoom (transparent floating text, zero box)
  if (zoomChangedMs > 0u && (uint32_t)(now - zoomChangedMs) < 1800u) {
    const float basePpm = (frame.scalePpmX100 > 0u) ? (frame.scalePpmX100 / 100.0f) : 0.72f;
    const float effPpm = basePpm * relScale;
    const int32_t radM = (effPpm > 0.05f) ? (int32_t)(176.1f / effPpm + 0.5f) : 245;
    char zBuf[24];
    lmFormatMeters(radM, zBuf, sizeof(zBuf), false);
    naviDrawTextCenterHalo(zBuf, SCREEN_CX, 116, 16, pillText, mapBg, 2);
  }

  // Subtle 4-dot page carousel indicator (主页 / [导航页] / 经典版 / 巡航页)
  {
    const uint16_t onCol = dark ? rgb565(0x38, 0xBD, 0xF8) : rgb565(0x02, 0x84, 0xC7);
    const uint16_t offCol = dark ? rgb565(0x28, 0x34, 0x44) : rgb565(0xB8, 0xC4, 0xD2);
    for (int i = 0; i < 4; ++i) {
      const int16_t cx = (int16_t)(LM_CX + (i * 2 - 3) * 8);
      gfx->rawFillCircle(cx, 447, (i == 1) ? 4 : 2, (i == 1) ? onCol : offCol);
    }
  }

  // Zero outer bezel circle — pure seamless edge-to-edge AMOLED
  gfx->markDirty();
}
