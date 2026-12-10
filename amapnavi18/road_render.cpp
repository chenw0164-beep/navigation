#include "road_render.h"

#include <Arduino.h>
#include <math.h>

#include "board_pins.h"
#include "fb_gfx.h"
#include "map_data.h"
#include "navi_text.h"

// 屏幕圆心 / 裁剪半径 (圆屏, 留 4px 余量)
static constexpr int CX = SCREEN_W / 2;
static constexpr int CY = SCREEN_H / 2;
static constexpr int CLIP_R = 176;

// 道路配色 (深色主题下压暗, 浅色主题下也能看清)
static constexpr uint16_t kRoadBase = rgb565(0x2E, 0x3A, 0x48);  // 宽底: 深板岩
static constexpr uint16_t kRoadCore = rgb565(0x9E, 0xB2, 0xC6);  // 细芯: 浅灰蓝
static constexpr uint16_t kArrow    = rgb565(0xFF, 0xC8, 0x57);  // 车辆箭头: 琥珀

static bool s_ready = false;
static uint16_t* s_fb = nullptr;
static long s_clip_r2 = (long)CLIP_R * CLIP_R;

static inline void putPx(int x, int y, uint16_t c) {
  if (x < 0 || y < 0 || x >= SCREEN_W || y >= SCREEN_H) return;
  const long dx = x - CX, dy = y - CY;
  if (dx * dx + dy * dy > s_clip_r2) return;
  s_fb[y * SCREEN_W + x] = c;
}

// 1px Bresenham (已在圆内)
static void line1(int x0, int y0, int x1, int y1, uint16_t c) {
  int dx = abs(x1 - x0), sx = x0 < x1 ? 1 : -1;
  int dy = -abs(y1 - y0), sy = y0 < y1 ? 1 : -1;
  int err = dx + dy;
  for (;;) {
    putPx(x0, y0, c);
    if (x0 == x1 && y0 == y1) break;
    const int e2 = err << 1;
    if (e2 >= dy) { err += dy; x0 += sx; }
    if (e2 <= dx) { err += dx; y0 += sy; }
  }
}

// 粗线: 3x3 偏移叠画 -> 3px 实心
static void line3(int x0, int y0, int x1, int y1, uint16_t c) {
  static const int8_t off[9][2] = {{0,0},{1,0},{-1,0},{0,1},{0,-1},{1,1},{1,-1},{-1,1},{-1,-1}};
  for (int k = 0; k < 9; ++k) line1(x0 + off[k][0], y0 + off[k][1], x1 + off[k][0], y1 + off[k][1], c);
}

bool roadRenderBegin() {
  s_ready = mapBegin();
  Serial.printf("[MAP] %s\n", mapStatus());
  if (s_ready) {
    Serial.printf("[MAP] tiles=%lu grid=%lux%lu %.0fm/tile lon0=%.3f lat0=%.3f\n",
                  (unsigned long)mapTileCount(), (unsigned long)mapCols(),
                  (unsigned long)mapRows(), mapMetresPerTile(), mapLon0(), mapLat0());
  }
  return s_ready;
}

bool roadRenderReady() { return s_ready; }

float roadRenderPpm(float speedKph) {
  if (speedKph <= 60.0f) return 0.90f;
  if (speedKph >= 120.0f) return 0.50f;
  const float t = (speedKph - 60.0f) / 60.0f;
  return 0.90f - t * 0.40f;
}

void roadRenderDraw(double lat, double lon, double headingDeg, float speedKph,
                    const char* roadName) {
  s_fb = gfx->buffer();
  if (!s_fb) return;

  // 底色
  const uint16_t bg = P.bg;
  for (int y = 0; y < SCREEN_H; ++y) {
    const long dy = y - CY;
    const long span2 = s_clip_r2 - dy * dy;
    if (span2 <= 0) {
      for (int x = 0; x < SCREEN_W; ++x) s_fb[y * SCREEN_W + x] = bg;
      continue;
    }
    const int span = (int)sqrt((double)span2);
    const int x_from = CX - span, x_to = CX + span;
    for (int x = 0; x < SCREEN_W; ++x) {
      s_fb[y * SCREEN_W + x] = (x >= x_from && x <= x_to) ? bg : 0x0000;
    }
  }

  if (!s_ready) {
    naviDrawTextCenter("无地图数据", CX, CY - 8, 20, P.muted, bg);
    gfx->markDirty();
    return;
  }
  if (lat < -90.0 || lon < -180.0) {
    naviDrawTextCenter("等待定位", CX, CY - 8, 20, P.muted, bg);
    gfx->markDirty();
    return;
  }

  int c0 = 0, r0 = 0;
  if (!mapGeoTile(lat, lon, &c0, &r0)) {
    naviDrawTextCenter("超出地图范围", CX, CY - 8, 20, P.muted, bg);
    gfx->markDirty();
    return;
  }

  const float ppm = roadRenderPpm(speedKph);
  const double m_per_px = 1.0 / ppm;
  const double m_per_unit = mapMetresPerTile() / 4096.0;
  const double tile_m = mapMetresPerTile();

  // 位置在 tile 网格里的米坐标
  const double m_per_deg_lat = 111320.0;
  const double m_per_deg_lon = 111320.0 * cos(mapLat0() * M_PI / 180.0);
  const double pos_x = (lon - mapLon0()) * m_per_deg_lon;
  const double pos_y = (lat - mapLat0()) * m_per_deg_lat;

  // 航向: 让行进方向朝屏幕上方 (0 = 正北朝上)
  const double rad = headingDeg * M_PI / 180.0;
  const double cs = cos(rad), sn = sin(rad);

  // 视野覆盖多少 tile (按 1000m tile 与半径算, 多留一圈)
  const double view_m = CLIP_R * m_per_px;
  const int rad_tiles = (int)ceil(view_m / tile_m) + 1;
  const int max_r = rad_tiles > 3 ? 3 : rad_tiles;   // 最远 7x7, 再大没意义

  int drawn = 0, tiles = 0;
  for (int dr = -max_r; dr <= max_r; ++dr) {
    for (int dc = -max_r; dc <= max_r; ++dc) {
      size_t n = 0;
      const MapSeg* segs = mapTile(c0 + dc, r0 + dr, &n);
      if (!segs || n == 0) continue;
      ++tiles;
      const double ox = (double)(c0 + dc) * tile_m;
      const double oy = (double)(r0 + dr) * tile_m;
      for (size_t i = 0; i < n; ++i) {
        const double ax = ox + segs[i].x1 * m_per_unit;
        const double ay = oy + segs[i].y1 * m_per_unit;
        const double bx = ox + segs[i].x2 * m_per_unit;
        const double by = oy + segs[i].y2 * m_per_unit;
        double px1 = (ax - pos_x) / m_per_px;
        double py1 = (ay - pos_y) / m_per_px;
        double px2 = (bx - pos_x) / m_per_px;
        double py2 = (by - pos_y) / m_per_px;
        // 旋转 (屏幕 y 轴向下 -> 取负)
        const double rx1 = px1 * cs - py1 * sn;
        const double ry1 = px1 * sn + py1 * cs;
        const double rx2 = px2 * cs - py2 * sn;
        const double ry2 = px2 * sn + py2 * cs;
        int sx1 = CX + (int)lround(rx1), sy1 = CY - (int)lround(ry1);
        int sx2 = CX + (int)lround(rx2), sy2 = CY - (int)lround(ry2);
        // 视口外整段丢弃
        const int margin = 8;
        if ((sx1 < -margin && sx2 < -margin) || (sx1 > SCREEN_W + margin && sx2 > SCREEN_W + margin) ||
            (sy1 < -margin && sy2 < -margin) || (sy1 > SCREEN_H + margin && sy2 > SCREEN_H + margin)) {
          continue;
        }
        line3(sx1, sy1, sx2, sy2, kRoadBase);
        line1(sx1, sy1, sx2, sy2, kRoadCore);
        ++drawn;
      }
    }
  }

  // 车辆箭头 (中心, 始终朝上)
  // 车辆箭头: 实心三角(深色描边) + 琥珀填充
  for (int k = -2; k <= 2; ++k)
    for (int m = -2; m <= 2; ++m)
      gfx->fillTriangle(CX + k, CY - 18 + m, CX - 12 + k, CY + 12 + m, CX + 12 + k, CY + 12 + m, 0x0000);
  gfx->fillTriangle(CX, CY - 15, CX - 10, CY + 10, CX + 10, CY + 10, kArrow);

  if (roadName && roadName[0]) {
    naviDrawTextCenter(roadName, CX, 26, 16, P.muted, bg);
  }
  gfx->markDirty();

  static uint32_t s_lastLog = 0;
  if (millis() - s_lastLog > 3000) {
    s_lastLog = millis();
    Serial.printf("[MAP] tiles=%d segs=%d ppm=%.2f pos=%.6f,%.6f hdg=%.1f\n",
                  tiles, drawn, ppm, lat, lon, headingDeg);
  }
}
