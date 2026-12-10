#pragma once
// ---------------------------------------------------------------------------
// 路网数据读取 (1.75" AMOLED 版可选地图分区 -> 地图直接烧在 ffat 分区 0x610000)
//
// 文件格式与 1.75 寸原厂/1.43 寸一致 (sparse 变体), 由 tools/make_map.py 生成:
//   header 40B: [0..2] float lon0/lat0/m_per_tile
//               [3] cols [4] rows [5] 索引项数 [6] max_points [7..9] 保留
//   index  N x {uint32 tile_id, uint32 offset}  (按 tile_id 升序)
//   data   每 tile: k x {int16 x1,y1,x2,y2, uint32 0}
//   tile 内坐标单位: 4096 unit == metres_per_tile
// 整个分区用 esp_partition_mmap 映射到地址空间, 读 tile 就是 memcpy, 无文件系统。
// ---------------------------------------------------------------------------
#include <stddef.h>
#include <stdint.h>
#include <Arduino.h>

struct MapSeg {
  int16_t x1, y1, x2, y2;
};

bool mapBegin();                       // 找 ffat 分区 + 映射 + 解析头
bool mapReady();
bool mapSdRemount();          // 强制重新挂载 SD (插卡后不用重启)
bool mapSdMounted();
void mapSdList(Print& out);
void mapDebugTile(int col, int row);         // 列出 SD 根目录
const char* mapStatus();               // "ok tiles=2088" / "no partition" 等

uint32_t mapTileCount();
uint32_t mapCols();
uint32_t mapRows();
float mapMetresPerTile();
double mapLon0();
double mapLat0();

// 经纬度 -> tile 列/行 (tile 1000m 见方, 经度按 lat0 的 cos 缩放)
bool mapGeoTile(double lat, double lon, int* col, int* row);
// 该 tile 里到 (lat,lon) 最近的道路距离(米), 没有道路返回 -1 (用于原点自校准)
float mapNearestRoadDistance(double lat, double lon);

// 取 tile 的路段 (LRU 缓存 9 个槽, 数据在 PSRAM); 空 tile 返回 nullptr
const MapSeg* mapTile(int col, int row, size_t* out_count);
