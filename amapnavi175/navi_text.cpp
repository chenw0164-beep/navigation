#include "navi_text.h"
#include "navi_font2bpp.h"
#include "display.h"

// UI 逻辑坐标 360, 面板物理 466 -> 按 233/180 原生生成高分辨率字库并直接 rawBlit
static uint16_t s_row[PANEL_W];

static int physPx(int px) {
  switch (px) {
    case 16: return 21;
    case 20: return 26;
    case 24: return 31;
    case 32: return 41;
    case 40: return 52;
    case 56: return 72;
    default: return uiToPhys(px);
  }
}

static const NaviGlyph2* glyphTable(int px, int* count) {
  switch (physPx(px)) {
    case 21: *count = navi_font2bpp21_count; return navi_font2bpp21;
    case 26: *count = navi_font2bpp26_count; return navi_font2bpp26;
    case 31: *count = navi_font2bpp31_count; return navi_font2bpp31;
    case 41: *count = navi_font2bpp41_count; return navi_font2bpp41;
    case 52: *count = navi_font2bpp52_count; return navi_font2bpp52;
    case 72: *count = navi_font2bpp72_count; return navi_font2bpp72;
    default: *count = 0; return nullptr;
  }
}

static const NaviGlyph2* findGlyph(const NaviGlyph2* table, int count, uint32_t cp) {
  if (table == nullptr) return nullptr;
  for (int i = 0; i < count; ++i) {
    if (table[i].cp == cp) return &table[i];
  }
  return nullptr;
}

int naviUtf8Decode(const char* s, uint32_t* cp) {
  const uint8_t* p = (const uint8_t*)s;
  if (p == nullptr || p[0] == 0) { *cp = 0; return 0; }
  uint8_t c = p[0];
  if (c < 0x80) { *cp = c; return 1; }
  if ((c & 0xE0) == 0xC0 && (p[1] & 0xC0) == 0x80) {
    *cp = ((uint32_t)(c & 0x1F) << 6) | (uint32_t)(p[1] & 0x3F);
    return 2;
  }
  if ((c & 0xF0) == 0xE0 && (p[1] & 0xC0) == 0x80 && (p[2] & 0xC0) == 0x80) {
    *cp = ((uint32_t)(c & 0x0F) << 12) | ((uint32_t)(p[1] & 0x3F) << 6) |
          (uint32_t)(p[2] & 0x3F);
    return 3;
  }
  if ((c & 0xF8) == 0xF0 && (p[1] & 0xC0) == 0x80 && (p[2] & 0xC0) == 0x80 &&
      (p[3] & 0xC0) == 0x80) {
    *cp = ((uint32_t)(c & 0x07) << 18) | ((uint32_t)(p[1] & 0x3F) << 12) |
          ((uint32_t)(p[2] & 0x3F) << 6) | (uint32_t)(p[3] & 0x3F);
    return 4;
  }
  *cp = c;
  return 1;
}

static inline uint16_t blend565(uint16_t bg, uint16_t fg, int level) {
  const int br = (bg >> 11) & 0x1F, bg6 = (bg >> 5) & 0x3F, bb = bg & 0x1F;
  const int fr = (fg >> 11) & 0x1F, fg6 = (fg >> 5) & 0x3F, fb = fg & 0x1F;
  const int r = br + (fr - br) * level / 3;
  const int g6 = bg6 + (fg6 - bg6) * level / 3;
  const int b = bb + (fb - bb) * level / 3;
  return (uint16_t)((r << 11) | (g6 << 5) | b);
}

static void drawGlyphCols(const NaviGlyph2& gl, int x, int y, int c0, int c1,
                          uint16_t fg, uint16_t bg) {
  if (c0 < 0) c0 = 0;
  if (c1 > gl.w) c1 = gl.w;
  if (c1 <= c0) return;
  int px0 = x;
  int w = c1 - c0;
  if (px0 < 0) { c0 -= px0; w += px0; px0 = 0; }
  if (px0 + w > PANEL_W) w = PANEL_W - px0;
  if (w <= 0) return;

  const int bpr = (gl.w + 3) / 4;
  const uint16_t colors[4] = {
      bg, blend565(bg, fg, 1), blend565(bg, fg, 2), fg};

  for (int r = 0; r < gl.h; ++r) {
    const int dy = y + r;
    if (dy < 0 || dy >= PANEL_H) continue;
    const uint8_t* row = gl.data + (int)r * bpr;
    for (int i = 0; i < w; ++i) {
      const int c = c0 + i;
      const int level = (row[c >> 2] >> (6 - 2 * (c & 3))) & 0x03;
      s_row[i] = colors[level];
    }
    gfx->rawBlit((int16_t)px0, (int16_t)dy, s_row, (int16_t)w, 1);
  }
}

static bool inkCols(const NaviGlyph2& gl, int& c0, int& c1) {
  const int bpr = (gl.w + 3) / 4;
  int lo = gl.w, hi = -1;
  for (int r = 0; r < gl.h; ++r) {
    const uint8_t* row = gl.data + (int)r * bpr;
    for (int c = 0; c < gl.w; ++c) {
      if ((row[c >> 2] >> (6 - 2 * (c & 3))) & 0x03) {
        if (c < lo) lo = c;
        if (c > hi) hi = c;
      }
    }
  }
  if (hi < lo) return false;
  c0 = lo;
  c1 = hi + 1;
  return true;
}

static void drawGlyph(const NaviGlyph2& gl, int x, int y, uint16_t fg, uint16_t bg) {
  drawGlyphCols(gl, x, y, 0, gl.w, fg, bg);
}

static int asciiAdvance(const NaviGlyph2& gl, uint32_t cp, int& c0, int& c1) {
  if (!inkCols(gl, c0, c1)) {
    c0 = 0;
    c1 = gl.w;
    return gl.w * 3 / 5;
  }
  if (cp >= '0' && cp <= '9') return gl.w * 11 / 20;
  int pad = gl.w * 12 / 100;
  if (pad < 1) pad = 1;
  return (c1 - c0) + pad;
}

static int textWidthPhys(const char* utf8, int px) {
  if (utf8 == nullptr) return 0;
  int count = 0;
  const NaviGlyph2* table = glyphTable(px, &count);
  const int pf = physPx(px);
  int w = 0;
  const char* p = utf8;
  while (*p) {
    uint32_t cp = 0;
    int used = naviUtf8Decode(p, &cp);
    if (used <= 0) break;
    p += used;
    if (cp == '\r' || cp == '\n') continue;
    const NaviGlyph2* gl = findGlyph(table, count, cp);
    if (gl) {
      if (cp < 0x80) {
        int c0 = 0, c1 = 0;
        w += asciiAdvance(*gl, cp, c0, c1);
      } else {
        w += gl->w;
      }
    } else if (cp < 0x80) {
      w += pf / 2;
    } else {
      w += pf;
    }
  }
  return w;
}

int naviTextWidth(const char* utf8, int px) {
  return physToUi(textWidthPhys(utf8, px));
}

int naviTextHeight(const char* utf8, int px) {
  int maxH = physPx(px);
  if (utf8 != nullptr) {
    int count = 0;
    const NaviGlyph2* table = glyphTable(px, &count);
    const char* p = utf8;
    while (*p) {
      uint32_t cp = 0;
      const int used = naviUtf8Decode(p, &cp);
      if (used <= 0) break;
      p += used;
      if (cp == '\r' || cp == '\n') continue;
      const NaviGlyph2* gl = findGlyph(table, count, cp);
      if (gl && (int)gl->h > maxH) maxH = gl->h;
    }
  }
  const int uiH = physToUi(maxH);
  return uiH > px ? uiH : px;
}

int naviDrawText(const char* utf8, int x, int y, int px, uint16_t fg, uint16_t bg) {
  if (utf8 == nullptr) return 0;
  int count = 0;
  const NaviGlyph2* table = glyphTable(px, &count);
  const int pf = physPx(px);
  int cx = uiToPhys(x);
  const int cy = uiToPhys(y);
  const int x0 = cx;
  const char* p = utf8;
  while (*p) {
    uint32_t cp = 0;
    int used = naviUtf8Decode(p, &cp);
    if (used <= 0) break;
    p += used;
    if (cp == '\r' || cp == '\n') continue;
    const NaviGlyph2* gl = findGlyph(table, count, cp);
    if (gl) {
      if (cp < 0x80) {
        int c0 = 0, c1 = 0;
        const int adv = asciiAdvance(*gl, cp, c0, c1);
        const int pad = adv - (c1 - c0);
        drawGlyphCols(*gl, cx + pad / 2, cy, c0, c1, fg, bg);
        cx += adv;
      } else {
        drawGlyph(*gl, cx, cy, fg, bg);
        cx += gl->w;
      }
    } else if (cp == ' ') {
      cx += pf / 2;
    } else {
      const int adv = (cp < 0x80) ? pf / 2 : pf;
      gfx->rawFillRect((int16_t)cx, (int16_t)cy, (int16_t)adv, (int16_t)pf, bg);
      cx += adv;
    }
  }
  return physToUi(cx - x0);
}

int naviDrawTextCenter(const char* utf8, int cx, int y, int px, uint16_t fg, uint16_t bg) {
  const int w = naviTextWidth(utf8, px);
  return naviDrawText(utf8, cx - w / 2, y, px, fg, bg);
}

int naviDrawTextRight(const char* utf8, int rightX, int y, int px,
                      uint16_t fg, uint16_t bg) {
  const int w = naviTextWidth(utf8, px);
  return naviDrawText(utf8, rightX - w, y, px, fg, bg);
}
