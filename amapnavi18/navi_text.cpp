#include "navi_text.h"
#include "navi_font2bpp.h"
#include "display.h"

static uint16_t s_row[SCREEN_W];

static const NaviGlyph2* glyphTable(int px, int* count) {
  switch (px) {
    case 16: *count = navi_font2bpp16_count; return navi_font2bpp16;
    case 20: *count = navi_font2bpp20_count; return navi_font2bpp20;
    case 24: *count = navi_font2bpp24_count; return navi_font2bpp24;
    case 32: *count = navi_font2bpp32_count; return navi_font2bpp32;
    case 40: *count = navi_font2bpp40_count; return navi_font2bpp40;
    case 56: *count = navi_font2bpp56_count; return navi_font2bpp56;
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
  const int br = (bg >> 11) & 0x1F;
  const int bg6 = (bg >> 5) & 0x3F;
  const int bb = bg & 0x1F;
  const int fr = (fg >> 11) & 0x1F;
  const int fg6 = (fg >> 5) & 0x3F;
  const int fb = fg & 0x1F;
  const int r = br + (fr - br) * level / 3;
  const int g6 = bg6 + (fg6 - bg6) * level / 3;
  const int b = bb + (fb - bb) * level / 3;
  return (uint16_t)((r << 11) | (g6 << 5) | b);
}

// 只绘制 glyph 的 [c0, c1) 列, 便于 ASCII 字符紧凑排版
static void drawGlyphCols(const NaviGlyph2& gl, int x, int y, int c0, int c1,
                          uint16_t fg, uint16_t bg) {
  if (c0 < 0) c0 = 0;
  if (c1 > gl.w) c1 = gl.w;
  if (c1 <= c0) return;
  int sx = x;
  int w = c1 - c0;
  if (sx < 0) { c0 -= sx; w += sx; sx = 0; }
  if (sx + w > SCREEN_W) w = SCREEN_W - sx;
  if (w <= 0) return;

  const int bpr = (gl.w + 3) / 4;
  const uint16_t colors[4] = {
      bg, blend565(bg, fg, 1), blend565(bg, fg, 2), fg};

  gfx->startWrite();
  for (int r = 0; r < gl.h; ++r) {
    if (y + r < 0 || y + r >= SCREEN_H) continue;
    const uint8_t* row = gl.data + (int)r * bpr;
    for (int i = 0; i < w; ++i) {
      const int c = c0 + i;
      const int level = (row[c >> 2] >> (6 - 2 * (c & 3))) & 0x03;
      s_row[i] = colors[level];
    }
    gfx->draw16bitRGBBitmap(sx, y + r, s_row, w, 1);
  }
  gfx->endWrite();
}

// 计算 glyph 的实际墨迹列范围 (没有墨迹时返回 false)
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

// ASCII 字符按墨迹宽度前进, 避免数字间距过大
static int asciiAdvance(const NaviGlyph2& gl, int& c0, int& c1) {
  if (!inkCols(gl, c0, c1)) {
    c0 = 0;
    c1 = gl.w;
    return gl.w * 3 / 5;
  }
  int pad = gl.w * 12 / 100;
  if (pad < 1) pad = 1;
  return (c1 - c0) + pad;
}

int naviTextWidth(const char* utf8, int px) {
  if (utf8 == nullptr) return 0;
  int count = 0;
  const NaviGlyph2* table = glyphTable(px, &count);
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
        w += asciiAdvance(*gl, c0, c1);
      } else {
        w += gl->w;
      }
    }
    else if (cp < 0x80) w += px / 2;
    else w += px;
  }
  return w;
}

int naviDrawText(const char* utf8, int x, int y, int px, uint16_t fg, uint16_t bg) {
  if (utf8 == nullptr) return 0;
  int count = 0;
  const NaviGlyph2* table = glyphTable(px, &count);
  int cx = x;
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
        const int adv = asciiAdvance(*gl, c0, c1);
        const int pad = adv - (c1 - c0);
        drawGlyphCols(*gl, cx + pad / 2, y, c0, c1, fg, bg);
        cx += adv;
      } else {
        drawGlyph(*gl, cx, y, fg, bg);
        cx += gl->w;
      }
    } else if (cp == ' ') {
      cx += px / 2;
    } else {
      const int adv = (cp < 0x80) ? px / 2 : px;
      gfx->fillRect(cx, y, adv, px, bg);
      cx += adv;
    }
  }
  return cx - x;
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
