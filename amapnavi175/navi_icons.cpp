#include "navi_icons.h"

#include <math.h>
#include <stddef.h>
#include "navi_text.h"

// 车道子方向位掩码 (与生成脚本 gen_official_icons.py 一致)
static constexpr uint8_t NAVI_LANE_DIR_STRAIGHT = 1;
static constexpr uint8_t NAVI_LANE_DIR_LEFT     = 2;
static constexpr uint8_t NAVI_LANE_DIR_RIGHT    = 4;

#include "navi_official_icons_data.h"
#include "navi_light_icons_data.h"
#include "navi_standby_icons_data.h"
#include "navi_cam_icon_data.h"

static uint16_t s_row[PANEL_W];

// ---------------------------------------------------------------------------
// 查找表
// ---------------------------------------------------------------------------
static const NaviOfficialIconData* findActionIcon(int code) {
  for (int i = 0; i < NAVI_OFFICIAL_TURN_COUNT; ++i) {
    if (naviOfficialTurnIcons[i].code == code) return &naviOfficialTurnIcons[i];
  }
  return nullptr;
}

static const NaviOfficialIconData* findLaneIcon(int code) {
  for (int i = 0; i < NAVI_OFFICIAL_LANE_COUNT; ++i) {
    if (naviOfficialLaneIcons[i].code == code) return &naviOfficialLaneIcons[i];
  }
  return nullptr;
}

static const NaviOfficialLanePartData* findLanePart(int code, uint8_t direction) {
  for (int i = 0; i < NAVI_OFFICIAL_LANE_PART_COUNT; ++i) {
    if (naviOfficialLaneParts[i].code == code &&
        naviOfficialLaneParts[i].direction == direction) {
      return &naviOfficialLaneParts[i];
    }
  }
  return nullptr;
}

// ---------------------------------------------------------------------------
// 1-bit 蒙版绘制 (直接按 466x466 物理像素采样 + rawBlit)
// ---------------------------------------------------------------------------
static void drawMask(const uint8_t* mask, int mw, int mh, int x, int y,
                     int size, uint16_t fg, uint16_t bg) {
  if (size <= 0) size = mw;
  const int px = uiToPhys(x);
  const int py = uiToPhys(y);
  const int pw = uiToPhys(x + size) - px;
  const float sc = (float)pw / (float)mw;
  const int ph = (int)(mh * sc + 0.5f);
  const int bpr = (mw + 7) / 8;

  int x0 = px < 0 ? 0 : px;
  int y0 = py < 0 ? 0 : py;
  int x1 = (px + pw > PANEL_W) ? PANEL_W : (px + pw);
  int y1 = (py + ph > PANEL_H) ? PANEL_H : (py + ph);
  if (x1 <= x0 || y1 <= y0) return;

  gfx->rawFillRect((int16_t)x0, (int16_t)y0, (int16_t)(x1 - x0), (int16_t)(y1 - y0), bg);
  for (int dy = y0; dy < y1; ++dy) {
    const int my = (int)((dy - py) / sc);
    const uint8_t* rowp = mask + (my < mh ? my : mh - 1) * bpr;
    for (int dx = x0; dx < x1; ++dx) {
      const int mx = (int)((dx - px) / sc);
      const bool on = (rowp[mx >> 3] & (0x80 >> (mx & 7))) != 0;
      s_row[dx - x0] = on ? fg : bg;
    }
    gfx->rawBlit((int16_t)x0, (int16_t)dy, s_row, (int16_t)(x1 - x0), 1);
  }
}

static void drawMaskHalo(const uint8_t* mask, int mw, int mh, int x, int y,
                         int size, uint16_t fg, uint16_t halo, int haloR) {
  uint16_t* fb = gfx->buffer();
  if (!fb) return;
  if (size <= 0) size = mw;
  const int px = uiToPhys(x);
  const int py = uiToPhys(y);
  const int pw = uiToPhys(x + size) - px;
  const float sc = (float)pw / (float)mw;
  const int ph = (int)(mh * sc + 0.5f);
  const int bpr = (mw + 7) / 8;
  const int r = (haloR < 0) ? 0 : (haloR > 4 ? 4 : haloR);

  auto sampleMask = [&](int sx, int sy) -> bool {
    if (sx < px || sx >= px + pw || sy < py || sy >= py + ph) return false;
    const int mx = (int)((sx - px) / sc);
    const int my = (int)((sy - py) / sc);
    if (mx < 0 || mx >= mw || my < 0 || my >= mh) return false;
    return (mask[my * bpr + (mx >> 3)] & (0x80 >> (mx & 7))) != 0;
  };

  int x0 = px - r; if (x0 < 0) x0 = 0;
  int y0 = py - r; if (y0 < 0) y0 = 0;
  int x1 = px + pw + r; if (x1 > PANEL_W) x1 = PANEL_W;
  int y1 = py + ph + r; if (y1 > PANEL_H) y1 = PANEL_H;
  constexpr long kClipR2 = 228L * 228L;
  const int r2 = r * r + 1;

  for (int dy = y0; dy < y1; ++dy) {
    const long dcy = (long)dy - PANEL_CY;
    const long dcy2 = dcy * dcy;
    uint16_t* dst = fb + (size_t)dy * PANEL_W;
    for (int dx = x0; dx < x1; ++dx) {
      const long dcx = (long)dx - PANEL_CX;
      if (dcx * dcx + dcy2 > kClipR2) continue;
      if (sampleMask(dx, dy)) {
        dst[dx] = fg;
      } else if (r > 0) {
        bool near = false;
        for (int oy = -r; oy <= r && !near; ++oy) {
          for (int ox = -r; ox <= r; ++ox) {
            if (ox * ox + oy * oy <= r2 && sampleMask(dx + ox, dy + oy)) {
              near = true;
              break;
            }
          }
        }
        if (near) dst[dx] = halo;
      }
    }
  }
}

bool naviDrawCameraIcon(int x, int y, int size, uint16_t fg, uint16_t bg) {
  if (size <= 0) size = NAVI_CAM_ICON_W;
  drawMask(naviCamIcon, NAVI_CAM_ICON_W, NAVI_CAM_ICON_H, x, y, size, fg, bg);
  return true;
}

static void drawSplitMask(const uint8_t* full, const uint8_t* active, int mw, int mh,
                          int x, int y, int size, uint16_t activeColor,
                          uint16_t inactiveColor, uint16_t bg) {
  const int px = uiToPhys(x);
  const int py = uiToPhys(y);
  const int pw = uiToPhys(x + size) - px;
  const float sc = (float)pw / (float)mw;
  const int ph = (int)(mh * sc + 0.5f);
  const int bpr = (mw + 7) / 8;

  int x0 = px < 0 ? 0 : px;
  int y0 = py < 0 ? 0 : py;
  int x1 = (px + pw > PANEL_W) ? PANEL_W : (px + pw);
  int y1 = (py + ph > PANEL_H) ? PANEL_H : (py + ph);
  if (x1 <= x0 || y1 <= y0) return;

  gfx->rawFillRect((int16_t)x0, (int16_t)y0, (int16_t)(x1 - x0), (int16_t)(y1 - y0), bg);
  for (int dy = y0; dy < y1; ++dy) {
    const int my = (int)((dy - py) / sc);
    const uint8_t* rf = full + (my < mh ? my : mh - 1) * bpr;
    const uint8_t* ra = active + (my < mh ? my : mh - 1) * bpr;
    for (int dx = x0; dx < x1; ++dx) {
      const int mx = (int)((dx - px) / sc);
      uint16_t c = bg;
      if (rf[mx >> 3] & (0x80 >> (mx & 7))) {
        c = (ra[mx >> 3] & (0x80 >> (mx & 7))) ? activeColor : inactiveColor;
      }
      s_row[dx - x0] = c;
    }
    gfx->rawBlit((int16_t)x0, (int16_t)dy, s_row, (int16_t)(x1 - x0), 1);
  }
}

// ---------------------------------------------------------------------------
// 2-bit alpha + RGB565 图标 (红绿灯 / 蓝牙 / 高德, 物理 466 空间绘制)
// ---------------------------------------------------------------------------
struct AlphaIcon { uint16_t w, h; const uint16_t* color; const uint8_t* alpha; };

static void drawAlphaIcon(const AlphaIcon& ic, int cx, int cy, uint16_t bg,
                          int scale = 1) {
  const int pw = uiToPhys(ic.w * scale);
  const int ph = uiToPhys(ic.h * scale);
  const int px = uiToPhys(cx) - pw / 2;
  const int py = uiToPhys(cy) - ph / 2;
  const int bpr = (ic.w + 3) / 4;
  int x0 = px < 0 ? 0 : px;
  int y0 = py < 0 ? 0 : py;
  int x1 = (px + pw > PANEL_W) ? PANEL_W : (px + pw);
  int y1 = (py + ph > PANEL_H) ? PANEL_H : (py + ph);
  if (x1 <= x0 || y1 <= y0 || pw <= 0 || ph <= 0) return;

  for (int dy = y0; dy < y1; ++dy) {
    int sy = (int)((long)(dy - py) * ic.h / ph);
    if (sy >= ic.h) sy = ic.h - 1;
    const uint8_t* ra = ic.alpha + sy * bpr;
    for (int dx = x0; dx < x1; ++dx) {
      int sx = (int)((long)(dx - px) * ic.w / pw);
      if (sx >= ic.w) sx = ic.w - 1;
      const int level = (ra[sx >> 2] >> (6 - 2 * (sx & 3))) & 0x03;
      uint16_t c = bg;
      if (level > 0) {
        const uint16_t fg = ic.color[sy * ic.w + sx];
        if (level >= 3) {
          c = fg;
        } else {
          const int br = (bg >> 11) & 0x1F, bg6 = (bg >> 5) & 0x3F, bb = bg & 0x1F;
          const int fr = (fg >> 11) & 0x1F, fg6 = (fg >> 5) & 0x3F, fb = fg & 0x1F;
          c = (uint16_t)(((br + (fr - br) * level / 3) << 11) |
                         ((bg6 + (fg6 - bg6) * level / 3) << 5) |
                         (bb + (fb - bb) * level / 3));
        }
      }
      s_row[dx - x0] = c;
    }
    gfx->rawBlit((int16_t)x0, (int16_t)dy, s_row, (int16_t)(x1 - x0), 1);
  }
}

// 预乘 alpha 双线性缩放绘制 2-bit alpha + RGB565 图标（放大至任意逻辑尺寸不发虚、浅色底无黑边）
static void drawAlphaIconSized(const AlphaIcon& ic, int cx, int cy,
                               int targetSize, uint16_t bg) {
  if (ic.w == 0 || ic.h == 0 || targetSize <= 0) return;
  const int pw = uiToPhys(targetSize);
  const int ph = uiToPhys((int)((long)targetSize * ic.h / ic.w));
  const int px = uiToPhys(cx) - pw / 2;
  const int py = uiToPhys(cy) - ph / 2;
  const int bpr = (ic.w + 3) / 4;
  int x0 = px < 0 ? 0 : px;
  int y0 = py < 0 ? 0 : py;
  int x1 = (px + pw > PANEL_W) ? PANEL_W : (px + pw);
  int y1 = (py + ph > PANEL_H) ? PANEL_H : (py + ph);
  if (x1 <= x0 || y1 <= y0 || pw <= 0 || ph <= 0) return;

  const uint32_t br = (bg >> 11) & 0x1Fu;
  const uint32_t bg6 = (bg >> 5) & 0x3Fu;
  const uint32_t bb = bg & 0x1Fu;
  const int maxSx256 = ((int)ic.w - 1) * 256;
  const int maxSy256 = ((int)ic.h - 1) * 256;

  auto sampleA = [&](int sx, int sy) -> uint32_t {
    const uint8_t* ra = ic.alpha + sy * bpr;
    return (uint32_t)((ra[sx >> 2] >> (6 - 2 * (sx & 3))) & 0x03);
  };

  for (int dy = y0; dy < y1; ++dy) {
    int fy256 = (int)((((int64_t)(dy - py) * 2 + 1) * ic.h * 128) / ph) - 128;
    if (fy256 < 0) fy256 = 0;
    if (fy256 > maxSy256) fy256 = maxSy256;
    const int sy0 = fy256 >> 8;
    const int sy1 = (sy0 + 1 < ic.h) ? (sy0 + 1) : (ic.h - 1);
    const uint32_t ty = (uint32_t)(fy256 & 0xFF);
    const uint32_t ity = 256u - ty;

    for (int dx = x0; dx < x1; ++dx) {
      int fx256 = (int)((((int64_t)(dx - px) * 2 + 1) * ic.w * 128) / pw) - 128;
      if (fx256 < 0) fx256 = 0;
      if (fx256 > maxSx256) fx256 = maxSx256;
      const int sx0 = fx256 >> 8;
      const int sx1 = (sx0 + 1 < ic.w) ? (sx0 + 1) : (ic.w - 1);
      const uint32_t tx = (uint32_t)(fx256 & 0xFF);
      const uint32_t itx = 256u - tx;

      const uint32_t w00 = (itx * ity) >> 8;
      const uint32_t w10 = (tx  * ity) >> 8;
      const uint32_t w01 = (itx * ty)  >> 8;
      const uint32_t w11 = (tx  * ty)  >> 8;

      const uint32_t a00 = sampleA(sx0, sy0) * w00;
      const uint32_t a10 = sampleA(sx1, sy0) * w10;
      const uint32_t a01 = sampleA(sx0, sy1) * w01;
      const uint32_t a11 = sampleA(sx1, sy1) * w11;
      const uint32_t aSum = a00 + a10 + a01 + a11;
      if (aSum == 0u) {
        s_row[dx - x0] = bg;
        continue;
      }

      uint32_t rSum = 0u, gSum = 0u, bSum = 0u;
      if (a00) {
        const uint16_t p = ic.color[sy0 * ic.w + sx0];
        rSum += ((p >> 11) & 0x1Fu) * a00;
        gSum += ((p >> 5)  & 0x3Fu) * a00;
        bSum += (p & 0x1Fu) * a00;
      }
      if (a10) {
        const uint16_t p = ic.color[sy0 * ic.w + sx1];
        rSum += ((p >> 11) & 0x1Fu) * a10;
        gSum += ((p >> 5)  & 0x3Fu) * a10;
        bSum += (p & 0x1Fu) * a10;
      }
      if (a01) {
        const uint16_t p = ic.color[sy1 * ic.w + sx0];
        rSum += ((p >> 11) & 0x1Fu) * a01;
        gSum += ((p >> 5)  & 0x3Fu) * a01;
        bSum += (p & 0x1Fu) * a01;
      }
      if (a11) {
        const uint16_t p = ic.color[sy1 * ic.w + sx1];
        rSum += ((p >> 11) & 0x1Fu) * a11;
        gSum += ((p >> 5)  & 0x3Fu) * a11;
        bSum += (p & 0x1Fu) * a11;
      }
      const uint32_t fr = (rSum + (aSum >> 1)) / aSum;
      const uint32_t fg6 = (gSum + (aSum >> 1)) / aSum;
      const uint32_t fb = (bSum + (aSum >> 1)) / aSum;

      // max aSum = 3 * 256 = 768 -> map to alpha 0..255
      uint32_t alpha = (aSum * 255u + 384u) / 768u;
      if (alpha >= 255u) {
        s_row[dx - x0] = (uint16_t)((fr << 11) | (fg6 << 5) | fb);
      } else {
        const uint32_t inv = 255u - alpha;
        const uint32_t r  = (br  * inv + fr  * alpha + 127u) / 255u;
        const uint32_t g6 = (bg6 * inv + fg6 * alpha + 127u) / 255u;
        const uint32_t b  = (bb  * inv + fb  * alpha + 127u) / 255u;
        s_row[dx - x0] = (uint16_t)((r << 11) | (g6 << 5) | b);
      }
    }
    gfx->rawBlit((int16_t)x0, (int16_t)dy, s_row, (int16_t)(x1 - x0), 1);
  }
}

// ---------------------------------------------------------------------------
// 矢量兜底 (64x64 设计坐标 -> 逻辑坐标 -> FbGfx 自动映射到 466)
// ---------------------------------------------------------------------------
struct IconCanvas {
  int ox, oy;
  float k;
  uint16_t fg;
  bool mirror;

  int px(float v) const { return ox + (int)((mirror ? (64.0f - v) : v) * k); }
  int py(float v) const { return oy + (int)(v * k); }

  void seg(float x0, float y0, float x1, float y1, float w) const {
    const float ax = px(x0), ay = py(y0), bx = px(x1), by = py(y1);
    const float dx = bx - ax, dy = by - ay;
    const float len = sqrtf(dx * dx + dy * dy);
    int steps = (int)(len * 1.5f);
    if (steps < 2) steps = 2;
    float r = w * k * 0.5f;
    if (r < 1.0f) r = 1.0f;
    for (int i = 0; i <= steps; ++i) {
      const float t = (float)i / (float)steps;
      gfx->fillCircle((int)(ax + dx * t), (int)(ay + dy * t), (int)(r + 0.5f), fg);
    }
  }

  void tri(float x0, float y0, float x1, float y1, float x2, float y2) const {
    gfx->fillTriangle(px(x0), py(y0), px(x1), py(y1), px(x2), py(y2), fg);
  }

  void arc(float cx, float cy, float r, float w, float a0, float a1) const {
    int steps = (int)(fabsf(a1 - a0) * 2.0f);
    if (steps < 3) steps = 3;
    float rr = w * k * 0.5f;
    if (rr < 1.0f) rr = 1.0f;
    for (int i = 0; i <= steps; ++i) {
      const float a = (a0 + (a1 - a0) * (float)i / (float)steps) * 0.0174532925f;
      gfx->fillCircle(px(cx + r * cosf(a)), py(cy + r * sinf(a)),
                      (int)(rr + 0.5f), fg);
    }
  }
};

static void drawStraight(const IconCanvas& c) {
  c.seg(32, 56, 32, 24, 9);
  c.tri(32, 6, 21, 24, 43, 24);
}

static void drawLeftTurn(const IconCanvas& c) {
  c.seg(38, 54, 38, 40, 9);
  c.arc(24, 40, 14, 9, 0, -90);
  c.seg(24, 26, 19, 26, 9);
  c.tri(6, 26, 22, 15, 22, 37);
}

static void drawSlightLeft(const IconCanvas& c) {
  c.seg(32, 56, 32, 40, 9);
  c.seg(32, 40, 16, 24, 9);
  c.tri(6, 14, 24, 18, 14, 32);
}

static void drawBackLeft(const IconCanvas& c) {
  c.seg(32, 8, 32, 28, 9);
  c.seg(32, 28, 16, 44, 9);
  c.tri(6, 54, 24, 50, 14, 36);
}

static void drawUTurnLeft(const IconCanvas& c) {
  c.seg(44, 56, 44, 34, 9);
  c.arc(30, 34, 14, 9, 0, -180);
  c.seg(16, 34, 16, 42, 9);
  c.tri(16, 56, 4, 42, 28, 42);
}

static void dashSeg(const IconCanvas& c, float x0, float y0, float x1, float y1,
                    float w, float dash, float gap) {
  const float dx = x1 - x0, dy = y1 - y0;
  const float len = sqrtf(dx * dx + dy * dy);
  if (len <= 0.01f) return;
  for (float s = 0; s < len; s += dash + gap) {
    float e = s + dash;
    if (e > len) e = len;
    c.seg(x0 + dx * s / len, y0 + dy * s / len,
          x0 + dx * e / len, y0 + dy * e / len, w);
  }
}

static void drawFollow(const IconCanvas& c) {
  dashSeg(c, 32, 56, 32, 26, 9, 7, 5);
  c.tri(32, 6, 21, 24, 43, 24);
}

static void drawRoundabout(const IconCanvas& c, bool exitTop) {
  c.arc(32, 34, 16, 8, 30, 330);
  if (exitTop) {
    c.seg(32, 18, 32, 8, 8);
    c.tri(32, 2, 24, 14, 40, 14);
  } else {
    c.seg(32, 50, 32, 60, 8);
    c.tri(32, 62, 24, 50, 40, 50);
  }
}

static void drawTollGate(const IconCanvas& c) {
  c.seg(10, 46, 54, 46, 7);
  c.seg(14, 46, 14, 24, 7);
  c.seg(50, 46, 50, 24, 7);
  c.seg(32, 58, 32, 48, 7);
}

static void drawTunnel(const IconCanvas& c) {
  c.arc(32, 42, 20, 8, 180, 360);
  c.seg(12, 42, 12, 56, 8);
  c.seg(52, 42, 52, 56, 8);
}

static void drawArriveVector(const IconCanvas& c) {
  c.seg(20, 56, 20, 10, 6);
  c.seg(10, 56, 30, 56, 6);
  const float fx = 20, fy = 10;
  const int cw = 6, ch = 6, cols = 4, rows = 3;
  for (int r = 0; r < rows; ++r) {
    for (int k = 0; k < cols; ++k) {
      const uint16_t col = (((r + k) & 1) == 0) ? 0xFFFF : 0x0000;
      gfx->fillRect(c.px(fx + (float)(k * cw)), c.py(fy + (float)(r * ch)),
                    (int)(cw * c.k), (int)(ch * c.k), col);
    }
  }
}

// ---------------------------------------------------------------------------
// 对外接口
// ---------------------------------------------------------------------------
bool naviDrawActionIcon(int act, int x, int y, int size, uint16_t fg, uint16_t bg) {
  const int displayAct = (act == 65) ? 4 : (act == 66 ? 5 : act);
  const NaviOfficialIconData* icon = findActionIcon(displayAct);
  if (icon != nullptr) {
    drawMask(icon->mask, icon->w, icon->h, x, y, size, fg, bg);
    return true;
  }

  IconCanvas c{x, y, (float)size / 64.0f, fg, false};
  switch (displayAct) {
    case 2: drawLeftTurn(c); break;
    case 3: { IconCanvas m = c; m.mirror = true; drawLeftTurn(m); break; }
    case 4: drawSlightLeft(c); break;
    case 5: { IconCanvas m = c; m.mirror = true; drawSlightLeft(m); break; }
    case 6: drawBackLeft(c); break;
    case 7: { IconCanvas m = c; m.mirror = true; drawBackLeft(m); break; }
    case 8: drawUTurnLeft(c); break;
    case 19: { IconCanvas m = c; m.mirror = true; drawUTurnLeft(m); break; }
    case 9: drawStraight(c); break;
    case 11: case 17: case 21: case 23: case 25: case 27:
      drawRoundabout(c, false); break;
    case 12: case 18: case 22: case 24: case 26: case 28:
      drawRoundabout(c, true); break;
    case 14: drawTollGate(c); break;
    case 16: drawTunnel(c); break;
    case 20: drawFollow(c); break;
    case 15: {
      gfx->fillRect(x, y, size, size, bg);
      drawArriveVector(c);
      break;
    }
    case 13: {  // 服务区 P
      gfx->fillRect(x, y, size, size, bg);
      char txt[2] = {'P', 0};
      naviDrawTextCenter(txt, x + size / 2, y + size / 2 - 20, 40, fg, bg);
      break;
    }
    default: {
      gfx->fillRect(x, y, size, size, bg);
      drawFollow(c);
      break;
    }
  }
  return false;
}

bool naviDrawActionIconHalo(int act, int x, int y, int size, uint16_t fg,
                            uint16_t halo, int haloRadiusPx) {
  const int displayAct = (act == 65) ? 4 : (act == 66 ? 5 : act);
  const NaviOfficialIconData* icon = findActionIcon(displayAct);
  if (icon != nullptr) {
    drawMaskHalo(icon->mask, icon->w, icon->h, x, y, size, fg, halo, haloRadiusPx);
    return true;
  }
  // Vector fallback without opaque background box
  IconCanvas c{x, y, (float)size / 64.0f, fg, false};
  switch (displayAct) {
    case 2: drawLeftTurn(c); break;
    case 3: { IconCanvas m = c; m.mirror = true; drawLeftTurn(m); break; }
    case 4: drawSlightLeft(c); break;
    case 5: { IconCanvas m = c; m.mirror = true; drawSlightLeft(m); break; }
    case 6: drawBackLeft(c); break;
    case 7: { IconCanvas m = c; m.mirror = true; drawBackLeft(m); break; }
    case 8: drawUTurnLeft(c); break;
    case 19: { IconCanvas m = c; m.mirror = true; drawUTurnLeft(m); break; }
    case 9: drawStraight(c); break;
    case 11: case 17: case 21: case 23: case 25: case 27:
      drawRoundabout(c, false); break;
    case 12: case 18: case 22: case 24: case 26: case 28:
      drawRoundabout(c, true); break;
    case 14: drawTollGate(c); break;
    case 16: drawTunnel(c); break;
    case 15: drawArriveVector(c); break;
    case 13: naviDrawTextCenterHalo("P", x + size / 2, y + size / 2 - 20, 40, fg, halo, haloRadiusPx); break;
    default: drawFollow(c); break;
  }
  return false;
}

bool naviDrawLaneIcon(int code, int x, int y, int size, uint16_t fg, uint16_t bg) {
  const NaviOfficialIconData* icon = findLaneIcon(code);
  if (icon != nullptr) {
    drawMask(icon->mask, icon->w, icon->h, x, y, size, fg, bg);
    return true;
  }
  IconCanvas c{x, y, (float)size / 64.0f, fg, false};
  if (code == 1) {
    drawLeftTurn(c);
  } else if (code == 3) {
    IconCanvas m = c; m.mirror = true; drawLeftTurn(m);
  } else if (code == 5) {
    drawUTurnLeft(c);
  } else if (code == 8) {
    IconCanvas m = c; m.mirror = true; drawUTurnLeft(m);
  } else if (code == 21) {
    drawRoundabout(c, false);
  } else {
    drawStraight(c);
  }
  return false;
}

bool naviDrawLaneIconSplit(int code, uint8_t direction, int x, int y, int size,
                           uint16_t activeColor, uint16_t inactiveColor, uint16_t bg) {
  const NaviOfficialIconData* icon = findLaneIcon(code);
  const NaviOfficialLanePartData* part = findLanePart(code, direction);
  if (icon == nullptr || part == nullptr) {
    return naviDrawLaneIcon(code, x, y, size, inactiveColor, bg);
  }
  drawSplitMask(icon->mask, part->mask, icon->w, icon->h, x, y, size,
                activeColor, inactiveColor, bg);
  return true;
}

bool naviDrawLightIcon(int tlStatus, int cx, int cy, uint16_t bg) {
  const NaviLightIconData* icon = nullptr;
  if (tlStatus == 2 || tlStatus == 3) icon = &naviLightRed;
  else if (tlStatus == 4 || tlStatus == 5) icon = &naviLightGreen;
  else if (tlStatus == 8) icon = &naviLightYellow;
  if (icon != nullptr) {
    AlphaIcon a{icon->w, icon->h, icon->color, icon->alpha};
    drawAlphaIcon(a, cx, cy, bg);
    return true;
  }
  return false;
}

bool naviDrawLightIconScaled(int tlStatus, int cx, int cy, int targetSize, uint16_t bg) {
  const NaviLightIconData* icon = nullptr;
  if (tlStatus == 2 || tlStatus == 3) icon = &naviLightRed;
  else if (tlStatus == 4 || tlStatus == 5) icon = &naviLightGreen;
  else if (tlStatus == 8) icon = &naviLightYellow;
  if (icon != nullptr) {
    AlphaIcon a{icon->w, icon->h, icon->color, icon->alpha};
    if (targetSize <= 0 || targetSize == (int)icon->w) {
      drawAlphaIcon(a, cx, cy, bg);
    } else {
      drawAlphaIconSized(a, cx, cy, targetSize, bg);
    }
    return true;
  }
  return false;
}

bool naviDrawStandbyIcon(bool bluetooth, int cx, int cy, uint16_t bg) {
  const NaviStandbyIconData* icon = bluetooth ? &naviStandbyBluetooth : &naviStandbyAmap;
  if (icon == nullptr || icon->w == 0) return false;
  AlphaIcon a{icon->w, icon->h, icon->color, icon->alpha};
  drawAlphaIcon(a, cx, cy, bg);
  return true;
}
