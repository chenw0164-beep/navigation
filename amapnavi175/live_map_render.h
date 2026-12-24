#pragma once
// ---------------------------------------------------------------------------
// BLE LiveMap vector roadmap renderer for 1.75" 466x466 AMOLED (CO5300).
// Draws heading-up graded road vectors and traffic-signal dots directly into
// the native 466x466 PSRAM framebuffer with circular clip (R=228), while HUD
// text uses the logical 360x360 anti-aliased font engine.
// ---------------------------------------------------------------------------
#include <stdint.h>
#include "live_map_parse.h"
#include "navi_data.h"

bool liveMapMotionActive(const LiveMapFrame& frame, uint32_t now);

void liveMapRenderDraw(const LiveMapFrame& frame, const NavData& nav,
                       bool connected, bool navActive, uint32_t now,
                       uint16_t zoomX100 = 100u, uint32_t zoomChangedMs = 0u,
                       uint8_t view3dPitchDeg = 44u);
