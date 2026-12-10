# 高德地图数据接入说明（普通版手机高德 → App）

更新时间：2026-10-31  
适用工程：`APP_Code/`（主要数据逻辑：`NaviRelayService.kt`；BLE 发送：`BleNaviClient.kt`）

---

## 1. 总结

- 普通版高德（`com.autonavi.minimap`）内置了一个面向智能硬件的服务
  **`AmapLinkService`**。
- 我们的 App 用 **AIDL** 直接绑定它，注册回调后，高德在导航过程中会**持续主动推送**
  导航数据。
- 当回调外层标记 `encrypted=true` 时，App 用 **AES-256-GCM** 解密（会话 UUID 作为
  AAD），再得到明文 JSON。
- 当前回调观察到的主要结构为 `{"datas":"[{type:..., data:...}, ...]"}`，
  其中 `datas` 是字符串，需要再次解析；`data` 可能是对象，也可能是字符串。
- 当前方向是 **App 作为 BLE 主机（Central），ESP32-C3 作为 BLE 外设
  （Peripheral / GATT Server）**。App 主动扫描并连接 `NaviRelay-*`，然后向
  ESP32 写入 FFE1 JSON 和 FFE2 中文位图。

> 该链路依赖高德 App 的非公开内部服务，不是官方公开 SDK/API，也没有永久兼容保证。
> 高德升级后，服务名、鉴权、加密格式和字段都可能变化。

### 复用时要拷贝的文件
| 文件 | 作用 |
|---|---|
| app/src/main/aidl/com/amap/linksdk/aidldefine/ILinkSdkControl.aidl | 服务端控制接口（authenticate / execute / registerListener）|
| app/src/main/aidl/com/amap/linksdk/aidldefine/ILinkSdkCallback.aidl | 数据回调接口（onAmapCallback / onAmapCallbackWithFd）|
| `NaviRelayService.kt` 中的 `decryptContent()` | 密文解密 → 明文 JSON |
| `NaviRelayService.kt` 中的 `parseNavigation()` + 各 `parseType*()` | type 分发与字段解析 |
| `BleNaviClient.kt` | 扫描 ESP32、发现 FFE0/FFE1/FFE2 并写入数据 |

---

## 2. 连接与鉴权流程

1. bindService 到服务组件：
   com.autonavi.minimap / com.amap.bundle.wearable.connect.glass.AmapLinkService
   （Intent 上带 API_KEY / CLIENT_VERSION / AUTH_TS / AUTH_SCODE / AUTH_DOMAIN 几个 extra）
2. ILinkSdkControl.authenticate() → 返回 JSON，status=success，data.token
3. registerListener(callback) → 返回 true 后高德开始推送
4. 周期执行：
   - cmd=5 查询导航结构化信息（type21 由它触发）
   - cmd=7 触发导航关键信息刷新
5. 回调 `onAmapCallback(String)` 收到导航 JSON 或其加密包装；`onAmapCallbackWithFd`
   通过文件描述符接收大包，读取后的内容进入同一处理流程。
6. 命令统一带 requestId，需要 token 时把 token 放进 JSON 的 "token" 字段。

> 当前实现以空 API_KEY 实测可用。若高德后续收紧鉴权，需要在高德开放平台申请「智能硬件」服务类型的 API Key，
> 并绑定包名与签名 SHA1。

### 密文格式与解密
    密文(base64) = int32(id 长度) + id(UTF-8 会话 UUID)
                 + int32(key 长度) + AES-256 密钥(32 字节)
                 + 12 字节 GCM IV
                 + 密文（末尾自带 16 字节 GCM tag）
    解密：AES/GCM/NoPadding，AAD = 会话 UUID，tag 在密文末尾（Java doFinal 自动处理）。

### App 到 ESP32 的实际数据链路

1. `NaviRelayService` 把高德多个 `type` 合并为一份 `NaviUiState`。
2. `buildBleSnapshot()` 生成导航 JSON v2，经 FFE1 写入 ESP32。
3. 当前道路、下一道路、播报和待机标题由 Android 端渲染为 2-bit 灰度位图，
   经 FFE2 分块写入 ESP32。
4. ESP32 解析 JSON、拼装位图并刷新 ST7789。ESP32 不扫描手机，也不订阅通知。

`BleNaviServer.kt` 保留了“App 广播、旧版 ESP32 扫描”的兼容模式，但当前固件和默认
连接流程仍以 App 主动连接 ESP32 为准。

### cmd 命令表
| cmd | 功能 | 备注 |
|---|---|---|
| 1 | 切换路线 | data.pathID 来自备选路线 |
| 2 | 停止导航 | data 为空 |
| 3 | 添加途经点 | 经纬度/名称/POI ID |
| 4 | 设置或变更终点 | 经纬度/名称/POI ID |
| 5 | 查询导航结构化信息 | 回调中返回 type21（navi_structured_info）|
| 6 | 切换播报方式 | 驾车/骑行参数不同 |
| 7 | 触发导航关键信息刷新 | 最优先测试 |

### 推送节奏（实测）
| type | 节奏 |
|---|---|
| 4 / 16 / 23 | 约每秒 1 条 |
| 21 | 跟随 cmd5，默认约 5 秒 1 条（cmd 循环间隔 1.25s 后约 2.5 秒 1 条）|
| 28 / 29 | 很高频（电子眼/区间测速）|
| 8 / 12 | 有播报或接近路口时出现 |

---

## 3. type 各项值含义速查表

| type | 名称 | 频次 | 关键字段 | 用途 |
|---|---|---|---|---|
| 3 | 路线事件/错误 | 低 | eventType, errorCode(81≈偏航重算), routeType, status, operationType | 偏航/重算 |
| 4 | 导航主快照 | ~1s | curRouteName 当前道路, nextRouteName 下一道路, routeRemainDist 剩余距离(米), routeRemainTime 剩余时间(秒), speed 时速, segmentRemainDist 下一动作距离(米), drivenTBTDist, routeRemainLightCount 红绿灯数量, routeRemainIntersectionCount 路口数, laneMatchResult 车道(laneNum/laneCnt), curManeuverID 下一动作ID(每秒,已校准), pathID, driveTime 已行驶秒, drivenDist 已行驶米, averageSpeed, viaPointInfos 途经点, tunnelNaviInfo 隧道, indoorNaviInfo, matchPosLon/Lat 定位 | ★主数据 |
| 5 | 机动动作ID | 低 | maneuverID, maneuverIdForCrossImage, sceneCode | 校准动作编码用 |
| 7 | 导航模式 | 中 | naviMode, naviType | 判断导航模式 |
| 8 | 语音播报文本 | 中 | text（如"前方两公里，经过泌阳服务区"）, ringType | ★大字/语音显示 |
| 12 | 红绿灯/路口状态 | 近路口 | commonInfos[].statusInfos[]: {remainTime, status, mainAction, showType}；status 2/3=红，4/5=绿，8=黄 | 红绿灯倒计时与灯色 |
| 14 | 车道引导（独立）| 低 | backLane/backLaneType/frontLane/frontLaneType/extensionLane/optimalLane/laneCount, eventType=13 | 车道（结构与 next_lane 相同）|
| 15 | 未知空数据 | 低 | 无 | - |
| 16 | 定位 | ~1s | coords{lon,lat}, accuracy, altitude, heading 航向, speed, timestamp, isMatchNaviPath | 定位/航向 |
| 21 | 结构化信息 | 5s~2.5s | reportNaviData.navi_structured_info（键值数组，见 3.1）| ★★ |
| 22 | GPS 状态 | 低 | gpsStatus(gps_normal) | 定位状态 |
| 23 | 地图缩放 | ~1s | zoomLevel | 地图用 |
| 27 | 区间限速 | 低 | maxSpeed, minSpeed | 区间限速 |
| 28 | 电子眼明细 | 高 | cameras[]:{lon, lat, type, distance, maxSpeed} | 电子眼 |
| 29 | 区间测速 | 高 | averageSpeed, remainDistance, speed[], distance, reasonableSpeedInRemainDist... | 区间测速提醒 |
| 200 | 导航全局状态 | 低 | naviState(0未开始/1驾车/2步行/3骑行/4导航中), isArrived, viewState, action, isOnline | 开始/结束/到达 |

### 3.1 type21 - navi_structured_info 的 actionKey 表
| actionKey | 类型 | 含义 |
|---|---|---|
| remain_dist | int(米) | 剩余总距离 |
| remain_eta | int(秒) | 剩余时间 / ETA（预计到达时间 = 当前时间 + remain_eta）|
| remain_dist_via | int(米) | 途经点剩余距离 |
| remain_eta_via | int(秒) | 途经点剩余时间 |
| remain_trafficlight | int | 剩余红绿灯数量 |
| next_action | int | 下一动作编码（见第 4 节，已校准：2左转 3右转 5右前方 8掉头 15到达 20直行）|
| next_lane | JSON | 车道引导：eventType=13, backLane[], backLaneType[], frontLane[], frontLaneType[], extensionLane[], optimalLane[], laneCount |
| speed_limit | JSON | 限速牌：roadFacility[]:{type, distance, maxSpeed}，取最近一个显示 |
| camera | JSON | 电子眼：cameraExtData[]:{distance, subCameraExt[]:{type, speed[]}} |
| next_serviceArea_dist | int(米) | 下一服务区距离 |
| toll_gate | JSON | 收费站：tollGate[]:{type, name, travelTime, travelDist, cost}，取最近一个 |
| congestion | JSON | 拥堵：congestionData[], causeDesc |
| event_signs | JSON | 路况事件：trEvent[] |
| path_id | int | 路线 ID |
| navi_id | string | 导航会话 ID |
| buslane_time | JSON | 公交专用道（车用可忽略）|
| roadlinks | 二进制 | 路线几何编码，超大且 UI 用不到（代码里已排除）|

### 3.2 车道码（next_lane / type14）
- 车道按从左到右排列，优先使用 `backLane` 作为方向码主字段。
- 车道方向码是独立枚举：0=直行, 1=左转, 2=直左, 3=右转, 4=直右, 5=左掉头, 6=左右, 7=直左右, 8=右掉头, 21=公交, 23=可变。
- 255 只作为“无数据/不可用”的哨兵；如果 `backLane` 为 255，再回退到 `frontLane`。
- optimalLane：有效车道类型码 `0..23` 表示推荐；`255` 表示未推荐/不可用。
- 官方 `AMapLaneInfo` 定义 `backgroundLane/backLane` 为车道可执行动作，
  `frontLane` 为推荐动作；`frontLane=255/F` 表示该车道不推荐。
- 例如 `backLane=[1,4], frontLane=[255,0]` 表示第二车道应走直行。
- App 以 `frontLane` 作为推荐车道和组合图标子方向的主来源；`optimalLane` 只在该字段
  完全缺失时兼容使用。
- laneCount=0 表示当前无车道引导（如高速直行），显示 "-"。

---

## 4. 「下一步动作」校准结果（已完成实车校准 2026-10-22）

### 已确认的编码表（实车语音对照）
| 编码 | 含义 | 实车证据（高德播报原文）|
|---|---|---|
| 2 | 左转 | "两公里后左转" / "即将左转" / "请减速,左转,进入新城大道" |
| 3 | 右转 | "两公里后右转" / "即将在红绿灯右转" / "请减速,即将右转" |
| 5 | 右前方 | "即将向右前方行驶" / "向右前方进入辅路" |
| 8 | 掉头 | "掉头" |
| 15 | 到达终点 | "到达...附近,本次导航结束"（同刻 isArrived=true）|
| 20 | 直行/继续行驶 | "保持直行,所有车道均可通行" / "沿316省道继续行驶十一公里" |

> 注意：15 不是"进入隧道"、20 不是"驶出服务区"，这两个是早期猜测错误，已修正。

### 重要结论
- **type4.curManeuverID == type5.maneuverID == type21.next_action，同一套编码**（多次同时刻完全一致）。
- **type4.curManeuverID 每秒更新**，type21.next_action 约 2.5 秒更新。
- 因此 "下一动作" 现在改用 type4.curManeuverID 显示（每秒刷新），彻底解决"更新慢"。

### 后续若遇到新编码
logcat（NaviRelay 标签）会打印 CALIBRATE 行，格式：
       CALIBRATE text=[高德语音原文] next_action=左转(#2) curManeuverID=2 segDist=300m
对照语音原文即可确定新编码含义，改 `NaviRelayService.kt` 的 `actionText()` 表即可。
（未确认的编码显示为 "动作N"，不会乱显示文字。）

---

## 5. ESP32 需要的字段 → 数据来源映射（App 当前只显示这些）

| ESP32 需要 | 来源 type | 字段 |
|---|---|---|
| 当前时间 | 系统时间 | 不需要导航数据，`NaviRelayService` 用 `clockFormatter` 生成 |
| 当前道路 | 4 | curRouteName |
| 时速 | 4 / 16 | speed（km/h）|
| 剩余公里数 | 4 / 21 | routeRemainDist / remain_dist |
| 预计到达时间 | 21 / 4 | remain_eta / routeRemainTime → 当前时间+剩余秒 → HH:mm |
| 下一道路 | 4 | nextRouteName |
| 下一动作时间（距离）| 4 | segmentRemainDist（米）|
| 红绿灯数量 | 21 / 4 | remain_trafficlight / routeRemainLightCount |
| 红绿灯倒计时 | 12 | commonInfos[].statusInfos[].remainTime（秒）|
| 红绿灯状态 | 12 | status 2/3=红，4/5=绿，8=黄 |
| 车道 | 21 / 14 | next_lane / 车道码 |
| 下一动作（左转/右转/直行）| 4 | curManeuverID（每秒，与 next_action 同编码，已校准）|
| 播报信息 | 8 | text |

### 当前实际下发

上述字段已并入导航 JSON v2，由 `NaviRelayService.buildBleSnapshot()` 生成。
中文道路名不再直接塞进 FFE1，而是由 `NaviTextRenderer` 渲染成 FFE2 位图。
完整字段、BLE UUID 和 ESP32 显示规则见
[ESP32_Code/NaviRelay_ESP32/README.md](../ESP32_Code/NaviRelay_ESP32/README.md)。
车道字段的额外说明见
[LANE_DATA_REFERENCE.md](LANE_DATA_REFERENCE.md)。

---

## 6. 常见坑
- datas 是一个**字符串**，要先 JSONArray(datas) 再遍历；data 可能是对象也可能是字符串（如 type8/27/28/29），解析前先判断。
- type21 的 navi_structured_info 本身是**字符串化的 JSON 数组**，要 JSONArray(rawInfo) 再取 actionKey/actionValue。
- routeRemainDist（type4）与 remain_dist（type21）数值一致，两个都可以用；remain_eta 是秒。
- 速度字段可能是 -1（未测到），显示前要过滤负数。
- 车道信息：type4 的 laneMatchResult 在无车道时是 0/0，别用它覆盖 type21/type14 的车道引导。
