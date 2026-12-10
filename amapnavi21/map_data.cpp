#include "map_data.h"

#include <Arduino.h>
#include <SD_MMC.h>
#include <SD.h>

#include <dirent.h>
#include <esp_heap_caps.h>
#include <esp_partition.h>
#include <spi_flash_mmap.h>
#include <math.h>
#include <stdio.h>
#include <string.h>

#include "board_pins.h"

static const esp_partition_t* s_part = nullptr;
static const uint8_t* s_base = nullptr;
static spi_flash_mmap_handle_t s_map = 0;
static uint32_t s_flashSize = 0;      // flash 映射长度
static FILE*    s_fp = nullptr;       // SD 文件源 (优)
static char     s_path[80] = "";      // 当前地图来源
static uint32_t s_cols = 0, s_rows = 0, s_entries = 0, s_maxpts = 0;
static float    s_mtile = 1000.0f;
static double   s_lon0 = 116.62, s_lat0 = 35.96;
static uint32_t s_data_start = 0, s_data_size = 0;
static uint32_t* s_ids = nullptr;    // 索引 tile_id (升序)
static uint32_t* s_offs = nullptr;   // 对应 offset
static uint32_t* s_soff = nullptr;   // offset 排序副本, 用来算每块长度
static char s_status[96] = "not ready";
static bool s_sparse = true;          // 省份文件用 sparse 索引, roads.bin 用 dense

// ---- 9 槽 tile 缓存 (PSRAM) ----
struct Slot {
  int col, row;
  size_t count;
  uint32_t last_used;
  MapSeg* segs;
};
static constexpr int kSlots = 9;
static Slot s_slot[kSlots];
static uint32_t s_tick = 0;

static uint32_t rd_u32(const uint8_t* p) {
  return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}
static float rd_f32(const uint8_t* p) {
  uint32_t v = rd_u32(p);
  float f;
  memcpy(&f, &v, 4);
  return f;
}

// SD 卡挂载 (SDMMC, 官方引脚: CLK15/CMD14/D0 16/D1 17/D2 12/D3 13)
// 关键: 坏卡/无卡时驱动可能卡在 sdmmc_init_ocr 里不出来 -> 放到独立任务里探测,
// 主流程最多等 4 秒, 超时就放弃 SD 用 flash 地图, 绝不卡住开机。
static bool s_sdTried = false, s_sdOk = false;
static volatile int s_sdState = 0;        // 0 空闲 1 探测中 2 成功 3 失败

static bool tryMount(bool oneBit, int freq) {
  SD_MMC.end();
  delay(50);
  if (!SD_MMC.setPins(PIN_SD_CLK, PIN_SD_CMD, PIN_SD_D0,
                      oneBit ? -1 : PIN_SD_D1, oneBit ? -1 : PIN_SD_D2, oneBit ? -1 : PIN_SD_D3)) {
    return false;
  }
  const bool ok = SD_MMC.begin("/sdcard", oneBit, false, freq);
  Serial.printf("[SD] try %sbit @%dMHz -> %s\n", oneBit ? "1" : "4", freq / 1000000,
                ok ? "ok" : "fail");
  return ok;
}

static void sdProbeTask(void*) {
  bool ok = tryMount(false, 20000000) || tryMount(true, 4000000);
  s_sdState = ok ? 2 : 3;
  vTaskDelete(nullptr);
}

static bool mountSd() {
#if !HAS_SD
  s_sdTried = true;
  s_sdOk = false;
  return false;
#else
  if (s_sdTried) return s_sdOk;
  s_sdTried = true;
  s_sdState = 1;
  if (xTaskCreatePinnedToCore(sdProbeTask, "sdprobe", 4096, nullptr, 1, nullptr, 1) != pdPASS) {
    s_sdState = 3;
  }
  const uint32_t t0 = millis();
  while (s_sdState == 1 && millis() - t0 < 4000) delay(10);
  s_sdOk = (s_sdState == 2);
  if (s_sdState == 1) {
    Serial.println("[SD] 探测超时(卡无响应) -> 跳过 SD, 用 flash 地图");
  } else if (s_sdOk) {
    Serial.printf("[SD] ok card=%lluMB used=%lluMB\n",
                  (unsigned long long)(SD_MMC.cardSize() >> 20),
                  (unsigned long long)(SD_MMC.usedBytes() >> 20));
  } else {
    Serial.println("[SD] 无卡/卡不响应 -> 用 flash 地图");
  }
  return s_sdOk;
#endif
}

bool mapSdMounted() { return s_sdOk; }

bool mapSdRemount() {
  s_sdTried = false;
  s_sdOk = false;
  return mountSd();
}
const char* mapSourcePath() { return s_path; }

// 统一读取: 文件优先, 否则 flash 映射
static bool read_at(uint32_t off, void* dst, size_t n) {
  if (s_fp) {
    if (fseek(s_fp, (long)off, SEEK_SET) != 0) return false;
    return fread(dst, 1, n, s_fp) == n;
  }
  if (s_base) {
    if (off + n > s_flashSize) return false;
    memcpy(dst, s_base + off, n);
    return true;
  }
  return false;
}

// tile_id -> 索引位置 (二分)
static int find_tile(uint32_t id) {
  int lo = 0, hi = (int)s_entries - 1, found = -1;
  while (lo <= hi) {
    int mid = (lo + hi) >> 1;
    if (s_ids[mid] == id) { found = mid; break; }
    if (s_ids[mid] < id) lo = mid + 1; else hi = mid - 1;
  }
  return found;
}

static constexpr uint32_t kRecBytes = 12;   // 文件里每条: int16 x1,y1,x2,y2 + uint32 对齐填充

// 某块 payload 的长度: 找比它大的下一个 offset
static uint32_t payload_len(uint32_t off) {
  int lo = 0, hi = (int)s_entries - 1, pos = (int)s_entries;
  while (lo <= hi) {
    int mid = (lo + hi) >> 1;
    if (s_soff[mid] > off) { pos = mid; hi = mid - 1; } else lo = mid + 1;
  }
  uint32_t next = (pos < (int)s_entries) ? s_soff[pos] : s_data_size;
  return (next > off) ? (next - off) : 0;
}

bool mapBegin() {
  if (s_ids != nullptr) return true;             // 已初始化

  // ---- 1) SD 卡优先 (卡里是完整的 chinaroadlines / roads.bin) ----
  if (mountSd()) {
    // 顺序很重要: 省份全量图(127MB, 覆盖整个广东) 优先于 roads.bin
    // (卡上的 roads.bin 常常只是 2MB 的示例区域, 用它会导致本地"超出地图范围")
    static const char* cands[] = {
        "/sdcard/chinaroadlines/guangdong.bin",
        "/sdcard/chinaroadlines/guangxi.bin",
        "/sdcard/roads.bin",
        "/sdcard/map.bin",
    };
    for (const char* p : cands) {
      FILE* f = fopen(p, "rb");
      if (!f) continue;
      s_fp = f;
      snprintf(s_path, sizeof(s_path), "%s", p);
      break;
    }
  }

  // ---- 2) 没卡/没文件 -> flash ffat 分区兜底 ----
  if (!s_fp) {
    s_part = esp_partition_find_first(ESP_PARTITION_TYPE_DATA, ESP_PARTITION_SUBTYPE_DATA_FAT, "ffat");
    if (!s_part) {
      s_part = esp_partition_find_first(ESP_PARTITION_TYPE_DATA, ESP_PARTITION_SUBTYPE_DATA_FAT, nullptr);
    }
    if (!s_part) {
      snprintf(s_status, sizeof(s_status), "no map data (no SD, no ffat)");
      return false;
    }
    if (s_base == nullptr) {
      const size_t map_len = s_part->size > (4u << 20) ? (4u << 20) : s_part->size;
      esp_err_t err = esp_partition_mmap(s_part, 0, map_len, ESP_PARTITION_MMAP_DATA,
                                         (const void**)&s_base, &s_map);
      if (err != ESP_OK || !s_base) {
        snprintf(s_status, sizeof(s_status), "mmap failed %d", (int)err);
        s_base = nullptr;
        return false;
      }
      s_flashSize = map_len;
    }
    snprintf(s_path, sizeof(s_path), "flash@0x610000");
  }

  // ---- 3) 解析头 ----
  uint8_t hdr[40];
  if (!read_at(0, hdr, 40)) {
    snprintf(s_status, sizeof(s_status), "read header failed");
    return false;
  }
  const float lon0 = rd_f32(hdr + 0);
  const float lat0 = rd_f32(hdr + 4);
  const float mtile = rd_f32(hdr + 8);
  const uint32_t cols = rd_u32(hdr + 12);
  const uint32_t rows = rd_u32(hdr + 16);
  const uint32_t entries = rd_u32(hdr + 20);
  const uint32_t maxpts = rd_u32(hdr + 24);

  const bool sane = (lon0 > -180 && lon0 < 180) && (lat0 > -90 && lat0 < 90) &&
                    (mtile >= 100 && mtile <= 100000) && cols > 0 && cols < 65536 &&
                    rows > 0 && rows < 65536 && entries > 0 && entries < 4000000;
  if (!sane) {
    snprintf(s_status, sizeof(s_status), "bad header (%s)", s_path);
    return false;
  }

  s_lon0 = lon0; s_lat0 = lat0; s_mtile = mtile;
  s_cols = cols; s_rows = rows; s_entries = entries; s_maxpts = maxpts;
  s_data_start = 40 + entries * 8;

  if (s_fp) {
    const long cur = ftell(s_fp);
    fseek(s_fp, 0, SEEK_END);
    const long sz = ftell(s_fp);
    fseek(s_fp, cur, SEEK_SET);
    if (sz <= 0 || (uint32_t)sz <= s_data_start) {
      snprintf(s_status, sizeof(s_status), "file too small");
      return false;
    }
    s_data_size = (uint32_t)sz - s_data_start;
  } else {
    s_data_size = s_flashSize - s_data_start;
  }

  s_ids = (uint32_t*)heap_caps_malloc(entries * 4, MALLOC_CAP_SPIRAM);
  s_offs = (uint32_t*)heap_caps_malloc(entries * 4, MALLOC_CAP_SPIRAM);
  s_soff = (uint32_t*)heap_caps_malloc(entries * 4, MALLOC_CAP_SPIRAM);
  if (!s_ids || !s_offs || !s_soff) {
    snprintf(s_status, sizeof(s_status), "psram index alloc failed");
    return false;
  }

  // 分块读索引 (省份文件索引可到 1MB+)
  const uint32_t kIdxChunk = 512;
  uint8_t* tmp = (uint8_t*)malloc(kIdxChunk * 8);
  if (!tmp) {
    snprintf(s_status, sizeof(s_status), "idx buffer failed");
    return false;
  }
  for (uint32_t base = 0; base < entries; base += kIdxChunk) {
    const uint32_t n = (entries - base) > kIdxChunk ? kIdxChunk : (entries - base);
    if (!read_at(40 + base * 8, tmp, n * 8)) {
      free(tmp);
      snprintf(s_status, sizeof(s_status), "read index failed");
      return false;
    }
    for (uint32_t i = 0; i < n; ++i) {
      s_ids[base + i] = rd_u32(tmp + i * 8);
      s_offs[base + i] = rd_u32(tmp + i * 8 + 4);
      s_soff[base + i] = s_offs[base + i];
    }
  }
  free(tmp);

  // sparse(省份文件): tile_id 严格递增; 否则按 dense(roads.bin) 处理
  s_sparse = true;
  for (uint32_t i = 1; i < entries && i < 64; ++i) {
    if (s_ids[i] <= s_ids[i - 1]) { s_sparse = false; break; }
  }
  if (!s_sparse) {
    for (uint32_t i = 0; i < entries; ++i) {
      s_ids[i] = i;                       // 密集表: 位置即 tile_id
      s_offs[i] = s_soff[i];
    }
  }
  qsort(s_soff, entries, sizeof(uint32_t),
        [](const void* a, const void* b) -> int {
          uint32_t x = *(const uint32_t*)a, y = *(const uint32_t*)b;
          return (x < y) ? -1 : (x > y ? 1 : 0);
        });

  snprintf(s_status, sizeof(s_status), "ok tiles=%lu %s from %s",
           (unsigned long)entries, s_sparse ? "sparse" : "dense", s_path);
  return true;
}

bool mapReady() { return s_ids != nullptr; }
const char* mapStatus() { return s_status; }
uint32_t mapTileCount() { return s_entries; }
uint32_t mapCols() { return s_cols; }
uint32_t mapRows() { return s_rows; }
float mapMetresPerTile() { return s_mtile; }
double mapLon0() { return s_lon0; }
double mapLat0() { return s_lat0; }

bool mapGeoTile(double lat, double lon, int* col, int* row) {
  if (!mapReady()) return false;
  const double m_per_deg_lat = 111320.0;
  const double m_per_deg_lon = 111320.0 * cos(s_lat0 * M_PI / 180.0);
  const double dx = (lon - s_lon0) * m_per_deg_lon;
  const double dy = (lat - s_lat0) * m_per_deg_lat;
  const int c = (int)floor(dx / s_mtile);
  const int r = (int)floor(dy / s_mtile);
  if (c < 0 || r < 0 || c >= (int)s_cols || r >= (int)s_rows) return false;
  *col = c;
  *row = r;
  return true;
}

const MapSeg* mapTile(int col, int row, size_t* out_count) {
  if (out_count) *out_count = 0;
  if (!mapReady()) return nullptr;
  if (col < 0 || row < 0 || col >= (int)s_cols || row >= (int)s_rows) return nullptr;

  // 命中缓存
  for (int i = 0; i < kSlots; ++i) {
    if (s_slot[i].segs && s_slot[i].col == col && s_slot[i].row == row) {
      s_slot[i].last_used = ++s_tick;
      if (out_count) *out_count = s_slot[i].count;
      return s_slot[i].segs;
    }
  }

  const uint32_t id = (uint32_t)row * s_cols + (uint32_t)col;
  const int idx = find_tile(id);
  if (idx < 0) return nullptr;
  const uint32_t off = s_offs[idx];
  const uint32_t len = payload_len(off);
  if (len == 0 || (len % kRecBytes) != 0) return nullptr;
  const uint32_t bytes = off + len;
  if (bytes > s_data_size) return nullptr;      // 只按数据区大小校验 (SD 文件可到 100MB+)

  // 找最久未用的槽
  int victim = 0;
  for (int i = 1; i < kSlots; ++i) {
    if (s_slot[i].last_used < s_slot[victim].last_used) victim = i;
  }
  Slot& sl = s_slot[victim];
  if (sl.segs == nullptr) {
    sl.segs = (MapSeg*)heap_caps_malloc(s_maxpts * sizeof(MapSeg), MALLOC_CAP_SPIRAM);
    if (sl.segs == nullptr) return nullptr;
  }
  const size_t count = len / kRecBytes;
  if (count > s_maxpts) return nullptr;
  // 12 字节记录 -> 8 字节 MapSeg (丢填充), 分块读: SD 文件 / flash 映射都用 read_at
  const uint32_t kChunk = 256;                       // 256*12 = 3KB 栈临时区
  uint8_t tmp[kChunk * kRecBytes];
  size_t done = 0;
  while (done < count) {
    const size_t n = (count - done) > kChunk ? kChunk : (count - done);
    if (!read_at(s_data_start + off + (uint32_t)done * kRecBytes, tmp, n * kRecBytes)) return nullptr;
    for (size_t i = 0; i < n; ++i) memcpy(&sl.segs[done + i], tmp + i * kRecBytes, sizeof(MapSeg));
    done += n;
  }
  sl.col = col;
  sl.row = row;
  sl.count = count;
  sl.last_used = ++s_tick;
  if (out_count) *out_count = count;
  return sl.segs;
}

float mapNearestRoadDistance(double lat, double lon) {
  int c0, r0;
  if (!mapGeoTile(lat, lon, &c0, &r0)) return -1.0f;
  const double m_per_unit = s_mtile / 4096.0;
  const double m_per_deg_lat = 111320.0;
  const double m_per_deg_lon = 111320.0 * cos(s_lat0 * M_PI / 180.0);
  const double pos_x = (lon - s_lon0) * m_per_deg_lon;
  const double pos_y = (lat - s_lat0) * m_per_deg_lat;
  float best = -1.0f;
  for (int dr = -1; dr <= 1; ++dr) {
    for (int dc = -1; dc <= 1; ++dc) {
      size_t n = 0;
      const MapSeg* segs = mapTile(c0 + dc, r0 + dr, &n);
      if (!segs) continue;
      const double ox = (double)(c0 + dc) * s_mtile;
      const double oy = (double)(r0 + dr) * s_mtile;
      for (size_t i = 0; i < n; ++i) {
        const double ax = ox + segs[i].x1 * m_per_unit, ay = oy + segs[i].y1 * m_per_unit;
        const double bx = ox + segs[i].x2 * m_per_unit, by = oy + segs[i].y2 * m_per_unit;
        const double abx = bx - ax, aby = by - ay;
        const double pax = pos_x - ax, pay = pos_y - ay;
        const double ab2 = abx * abx + aby * aby;
        double t = ab2 > 1e-6 ? (pax * abx + pay * aby) / ab2 : 0.0;
        if (t < 0) t = 0; else if (t > 1) t = 1;
        const double dx = pax - abx * t, dy = pay - aby * t;
        const float d = (float)sqrt(dx * dx + dy * dy);
        if (best < 0 || d < best) best = d;
      }
    }
  }
  return best;
}

// 列出 /sdcard 根目录 (dirent, SDMMC/SPI 通用)
void mapSdList(Print& out) {
  if (!s_sdOk) { out.println("  (SD 未挂载)"); return; }
  DIR* d = opendir("/sdcard");
  if (!d) { out.println("  opendir failed"); return; }
  struct dirent* e;
  while ((e = readdir(d)) != nullptr) {
    char path[128];
    snprintf(path, sizeof(path), "/sdcard/%s", e->d_name);
    struct stat st;
    long sz = (stat(path, &st) == 0) ? (long)st.st_size : -1;
    out.printf("  %s%s %ld\n", (sz < 0 ? "DIR  " : "FILE"), e->d_name, sz);
  }
  closedir(d);
}
// 调试: 打印某个 tile 的索引内部状态
void mapDebugTile(int col, int row) {
  const uint32_t id = (uint32_t)row * s_cols + (uint32_t)col;
  const int idx = find_tile(id);
  Serial.printf("[DBG] sparse=%d id=%lu idx=%d entries=%lu maxpts=%lu\n",
                (int)s_sparse, (unsigned long)id, idx, (unsigned long)s_entries,
                (unsigned long)s_maxpts);
  if (idx < 0) return;
  const uint32_t off = s_offs[idx];
  Serial.printf("[DBG] off=%lu len=%lu (mod12=%lu) dstart=%lu dsize=%lu\n",
                (unsigned long)off, (unsigned long)payload_len(off),
                (unsigned long)(payload_len(off) % 12),
                (unsigned long)s_data_start, (unsigned long)s_data_size);
  size_t tn = 0;
  const MapSeg* seg = mapTile(col, row, &tn);
  Serial.printf("[DBG] mapTile n=%lu ptr=%p free_psram=%u\n", (unsigned long)tn,
                (const void*)seg, (unsigned)heap_caps_get_free_size(MALLOC_CAP_SPIRAM));
}
