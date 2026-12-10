# Navigation 鸿蒙原生版（HarmonyOS NEXT）

把手机导航数据通过 BLE 推给 ESP32 1.85" 圆屏。**协议与 Android 版完全一致，ESP32 固件一行都不用改。**

```
harmony\
├─ entry\src\main\ets\
│   ├─ ble\BleClient.ets          扫描 / 连接 / 断线重连 / 节流写  ← 已写完
│   ├─ model\NaviState.ets        JSON 协议（键名与 Android 版逐字一致）
│   ├─ pages\Index.ets            界面 + 模拟导航（测链路）
│   ├─ navi\AmapNaviSdk.ets.txt   高德 SDK 接入层（拿到 key 后改名启用）
│   └─ entryability\EntryAbility.ets
└─ README.md
```

## 命令行编译（不用开 IDE）

本机已装 HarmonyOS 命令行工具（`F:\harmony\command-line-tools`，SDK = HarmonyOS 26.0.0 / API 26）：

```
cd C:\Users\Administrator\Desktop\Navigation\harmony
set DEVECO_SDK_HOME=F:\harmony\command-line-tools\sdk
F:\harmony\command-line-tools\bin\hvigorw.bat --mode module -p module=entry@default -p product=default assembleHap --no-daemon
```

产物：`entry\build\default\outputs\default\entry-default-unsigned.hap`

验证状态（2026-11-08）：**编译通过**，4 个 API 误用已修正（`ScanResult.name` → `deviceName`、`ble.ProfileConnectionState` → `constant.ProfileConnectionState`）。

装到手机还需要签名（`File → Project Structure → Signing Configs → 自动生成签名`，要登录华为账号）——签名后同一条命令会产出可安装的 hap，再 `hdc install` 即可。

## 现在就能做的（不需要高德 key）

**验证鸿蒙 → ESP32 的 BLE 链路**：

1. DevEco Studio 打开 `harmony` 目录
2. `File → Project Structure → Signing Configs` → 勾选 **Automatically generate signature**（会要求登录华为账号）
3. 手机开「开发者模式 + USB 调试」，数据线连电脑，DevEco 识别到设备
4. 点运行（▶），APP 装到手机
5. 打开 APP → 点「连接导航屏」→ 点「模拟导航（测链路）」

**预期**：ESP32 屏幕立刻从待机页切到导航页，显示
```
环莞快速路
剩余 42公里  预计 xx:xx
1.1 公里  [转向图标]
南环立交桥
```
如果屏上出现画面，说明鸿蒙版 BLE 协议已经打通，剩下的只是换数据源。

## 接入高德真实导航（拿到 key 之后）

顺序不能跳，因为**高德 key 是绑定 appId 的，而 appId 只有配好签名后才有**：

1. DevEco 配好自动签名
2. 跑一次 APP，在 Log 里拿到 appId：
   ```ts
   let info = bundleManager.getBundleInfoForSelfSync(
       bundleManager.BundleFlag.GET_BUNDLE_INFO_WITH_SIGNATURE_INFO);
   let appId = info.signatureInfo.appId;
   ```
3. 去 [高德开放平台控制台](https://console.amap.com/dev/key/app) 创建应用 → 添加 Key → 服务平台选 **HarmonyOS**，填第 2 步的 appId
4. 下载 **HarmonyOS NEXT 导航SDK**（.har），放到 `entry/libs/`
5. `entry/oh-package.json5` 里加依赖（以 har 包内 `oh-package.json5` 的 name 为准）：
   ```json5
   "dependencies": { "amap-navi": "file:./libs/amap-navi-x.x.x.har" }
   ```
6. 把 `navi/AmapNaviSdk.ets.txt` 改名成 `AmapNaviSdk.ets`，填上 `AMAP_KEY`
7. 按文件里 `[待核]` 标记，对着[参考手册](https://a.amap.com/lbs-dev-yuntu/static/reference/harmonyosnext-sdk/navi/index.html)核对字段名
8. 把 `Index.ets` 里的模拟数据源换成 `AmapNaviBridge`

## 协议（FFE1，与 Android 版键名逐字一致）

```
服务 0000ffe0-0000-1000-8000-00805f9b34fb
特征 0000ffe1-0000-1000-8000-00805f9b34fb   （写，无响应）
```

```json
{"v":2,"ts":1794056837764,"clock":"21:07","nav_active":1,"arrived":0,
 "arrival_event":0,"amap_connected":1,"road":"环莞快速路","next_road":"南环立交桥",
 "dist_m":42974,"time_s":4427,"eta":"22:21","spd":52,"next_m":1103,"act":5,
 "lights":-1,"tl_s":-1,"tl_status":-1,"spd_limit":80,"spd_limit_d":-1,
 "cam_n":0,"cam_d":-1,"lane_n":4,"lane_arrow":[0,1,1,0],"lane_opt":[0,1,1,0],
 "lane_rec_dir":[0,1,0,0],"lane_cur":1,"msg":""}
```

要点：
- `act` 直接透传高德 `IconType`，与 Android 版同源，固件图标表不用改
- `spd_limit = -1` 表示无限速；`dist_m/next_m = -1` 表示未知
- 写太快会把 GATT 队列打满整包丢弃（Android 版踩过），已做 30ms 闸门 + 180B 分片 + 失败重发

## 为什么不用卓易通

已在真机（Pura 70 Ultra / HarmonyOS 7.0.0.111 / API 26）确认：

| 检查 | 结果 |
|---|---|
| 高德 | `com.amap.hmapp`，**鸿蒙原生版**，没有安卓版 |
| 卓易通 | `com.droi.tong`，isulad + LXC 安卓容器 |
| 结论 | 卓易通商店对已上架鸿蒙的应用走黑名单（高德首当其冲），且安卓容器的通知监听只覆盖容器内的安卓应用，看不到鸿蒙原生高德 |

所以走原生：**高德鸿蒙导航SDK + 鸿蒙原生 BLE**，数据比原来通知方案还全（转向图标直接给图片、车道、电子眼、区间测速、摩托车路径规划）。

## 防冻结

`module.json5` 里已经声明 `backgroundModes: ["bluetoothInteraction"]`，配 `KEEP_BACKGROUND_RUNNING` 权限，可以在导航时申请**长时任务**，系统不会像安卓那样把进程冻结（Android 版被冻 110 秒就是这么来的）。
