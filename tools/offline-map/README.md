# Navigation 离线 OSM 红绿灯接近库与路网构库工具

本目录提供两个跨平台 Python 离线构库脚本，生成的二进制文件可直接拷贝至手机，并在 Android App 的离线地图/红绿灯设置中通过文件选择器导入使用（免存储权限、重启自动加载）：

1. **`build_signal_approaches.py` → `*.als1`**（离线 OSM 红绿灯路口接近库）
2. **`build_road_tiles.py` → `*.alr1`**（离线矢量路网数据包，供 App 实时向 `amapnavi175` 1.75 寸圆屏推送 `FFE2 type=2` 路网帧）

---

## 常用构建命令

### 1. 从 Geofabrik OSM 切片构建（需安装 `pip install osmium`）

```powershell
# 下载中国大陆 / 省份 OSM 切片（https://download.geofabrik.de/asia/china/）
python tools\offline-map\build_signal_approaches.py `
  --osm-pbf guangdong-latest.osm.pbf `
  --bbox 22.85,23.20,113.55,114.15 `
  --out output\dongguan-signals.als1

python tools\offline-map\build_road_tiles.py `
  --osm-pbf guangdong-latest.osm.pbf `
  --bbox 22.85,23.20,113.55,114.15 `
  --out output\dongguan-roads.alr1
```

### 2. 直接转换本项目已有路网包（纯 Python 标准库，零额外依赖）

```powershell
python tools\offline-map\build_road_tiles.py `
  --from-amap-bin amapnavi18\tools\map_dongguan.bin `
  --out output\dongguan-roads.alr1
```

### 3. 从标准 WGS-84 `.osm` XML 或 `.geojson` 构建（纯 Python 标准库）

```powershell
python tools\offline-map\build_signal_approaches.py --osm-xml area.osm --out output\area-signals.als1
python tools\offline-map\build_road_tiles.py --geojson area-roads.geojson --out output\area-roads.alr1
```

---

## 开源数据许可说明

从 OpenStreetMap / Geofabrik 构建的数据遵循 **ODbL 1.0**（`© OpenStreetMap contributors`），`build_signal_approaches.py` 会在同目录自动生成 `.SOURCES.txt` 归属声明文件。
