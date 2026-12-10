# 高德车道数据参考

更新时间：2026-10-31  
当前实现：`NaviRelayService.kt` 解析车道，`ESP32_Code/NaviRelay_ESP32/navi_ui.cpp`
负责绘制和高亮。本文件只说明车道字段语义，BLE 主从方向和 FFE2 位图格式以
[ESP32_Code/NaviRelay_ESP32/README.md](../ESP32_Code/NaviRelay_ESP32/README.md) 为准。

## 官方 API

- [AMapLaneInfo](https://a.amap.com/lbs/static/unzip/Android_Navi_Doc/com/amap/api/navi/model/AMapLaneInfo.html)
- [DriveWayView](https://a.amap.com/lbs/static/unzip/Android_Navi_Doc/com/amap/api/navi/view/DriveWayView.html)
- [LaneAction](https://a.amap.com/lbs/static/unzip/Android_Navi_Doc/com/amap/api/navi/enums/LaneAction.html)

官方定义：

- `backgroundLane` / Link SDK 的 `backLane`：每条车道可以执行的动作。
- `frontLane`：每条车道的推荐动作；`255` 或字符 `F` 表示不推荐选择该车道。
- `laneCount`：车道数量。
- `getLaneTypeIdArray()`：每个车道返回固定两项 `[可执行动作, 推荐动作]`。
- 官方示例 `[4,F]` 表示“直行+右转车道不推荐”，`[4,0]` 表示
  “直行+右转车道应直行”。
- 官方 `DriveWayView.loadDriveWayBitmap(AMapLaneInfo)` 直接使用背景车道和
  推荐车道数据生成车道位图。

`optimalLane` 是 Link SDK 原始回调中的扩展字段，当前公开的 `AMapLaneInfo`
Javadoc 没有定义它。因此它不能作为推荐方向的首要依据。

## 实测样例

```text
backLane  = [1,4]
frontLane = [255,0]
```

解释：

- 第 1 条左转车道不推荐，整图浅灰。
- 第 2 条直行+右转车道应直行，只把直行子箭头画黑。

```text
backLane  = [0,4]
frontLane = [0,0]
```

解释：

- 两条车道都推荐直行。
- 第 2 条组合车道中，直行画黑、右转画灰。

## 项目实现规则

1. `frontLane` 存在时，以它作为推荐车道和组合子方向的唯一主来源。
2. `frontLane != 255` 的车道高亮，可以同时高亮多条。
3. 组合图标按 `frontLane` 的推荐动作分段着色，其余部分保留浅灰。
4. 不使用 `next_action`、`lane_cur`、公共方向或中心车道规则猜测推荐车道。
5. 只有 `frontLane` 整个字段缺失时，才兼容使用 `optimalLane`。

当前发送给 ESP32 的车道字段：

- `lane_n`：实际车道数，App 最多发送 6 条。
- `lane_arrow`：每条车道的可执行方向，优先取 `backLane`。
- `lane_opt`：`frontLane` 是否给出有效推荐，1=推荐，0=不推荐。
- `lane_rec_dir`：推荐子方向位掩码，bit0=直行、bit1=左转、bit2=右转。
- `lane_cur`：当前车道，1-based；未知为 -1。

## 公开项目交叉核对

已检查以下公开项目：

- [AMap_Android_Navi_Demo](https://github.com/anghune/AMap_Android_Navi_Demo)
- [motohud-bridge](https://github.com/mmaotv/motohud-bridge)

这两个项目没有提供比官方 `AMapLaneInfo + DriveWayView` 更可靠的独立车道推荐算法，
因此本项目直接按官方字段语义实现。
