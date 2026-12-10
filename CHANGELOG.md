# Navigation 1.75" 固件变更台账

> 每次改动都必须在这里记一行，避免"修好这里、弄坏那里"。最新在最上面。

## 2026-12-10 — 现行 1.75″ 接收端、鸿蒙 App 与文档 BLE 广播名统一由 `NaviRelay-185` 改为 `NaviRelay-175`（鸿蒙 `1.3.43` + 1.75″ `1.5.19-hud-175`，标签 `milestone-20261210-h1.3.43-fw1.5.19`）
- **双端 BLE 广播/扫描名统一与注释/文档对齐**：
  - [amapnavi175.ino](amapnavi175/amapnavi175.ino)：`kDeviceName` 由 `"NaviRelay-185"` 改为 **`"NaviRelay-175"`**，`kFwVersion` 升级至 **`"1.5.19-hud-175"`**；同步清理 [map_data.h](amapnavi175/map_data.h) 与 [json_rx_stream_test.c](amapnavi175/tests/json_rx_stream_test.c) 中的 1.85 残留注释；
  - [BleClient.ets](harmony/entry/src/main/ets/ble/BleClient.ets) / [Index.ets](harmony/entry/src/main/ets/pages/Index.ets) / [NaviTextRenderer.ets](harmony/entry/src/main/ets/ble/NaviTextRenderer.ets)：`TARGET_NAME` 由 `'NaviRelay-185'` 改为 **`'NaviRelay-175'`**，界面扫描提示更新为 `'搜索 NaviRelay-175 …'`；[app.json5](harmony/AppScope/app.json5) 升级至 **`1.3.43`**（`versionCode: 1000047`）；Android 端 `BleNaviClient.kt` 原即采用 `NaviRelay-` 前缀匹配，天然兼容 `NaviRelay-175`；
  - [README.md](README.md)、[harmony/README.md](harmony/README.md)、[AGENTS.md](AGENTS.md) 与本台账标题：全部现行 BLE 广播名、连接说明、FAQ 与主目标均统一更新为 **`NaviRelay-175`** / **1.75″**（独立保留的旧版硬件目录 `amapnavi185/` 与历史记录不混改）。
- **验证与归档**：
  - [test_harmony_ble_recovery.cjs](tools/test_harmony_ble_recovery.cjs) 与 [test_harmony_stage1_fixes.cjs](tools/test_harmony_stage1_fixes.cjs)：更新扫描固件并新增 `NaviRelay-175` 双端一致性契约测试（拒绝旧名 `NaviRelay-185`、锁定 `BleClient.ets` / `Index.ets` / `amapnavi175.ino`）；`.\BUILD.ps1 -Target HarmonyChecks` 全部 **26 套测试套件 0 失败**；
  - 鸿蒙端：`.\BUILD.ps1 -Target Harmony` 编译通过（14.87 s），`hap-sign-tool verify-app` 通过，归档至 `release/harmony-1.3.43-20261210/amapnavi-harmony-1.3.43-signed.hap`（`137,434,652 B`，SHA-256 `573e3f511d791d7d3340363ad7926846f347a0eb5701c6950d9aba2e5bf37c9b`）；
  - 1.75″ 固件：`.\BUILD.ps1 -Target Firmware175` 编译通过（Flash `1,484,931 B` / 47%，RAM `69,896 B` / 21%，`R:` 已解除），`esptool v5.3.1 image-info` Checksum `0x50` 与 Validation hash 均 valid，二进制字符串确认含 `NaviRelay-175` / `1.5.19-hud-175` 且无 `NaviRelay-185`，归档至 `release/fw175-1.5.19-20261210/amapnavi175-1.5.19-hud-175.bin`（`1,485,184 B`，`app0` 范围 `0x010000..0x17A97F`，SHA-256 `13c711eec2fd1e01bee1c7cd95f28ba9c750e16e80e3b43bcc49278d3d4d922a`）；
  - **实机部署与校验**：经用户确认仅写入 `COM17`（ESP32-S3 QFN56 v0.2，MAC `80:45:6b:xx:xx:xx`）激活分区 `app0`（`0x010000..0x17A97F`，`1,485,184 B`，10.4 s），经 stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要一致，写前后分区表（`0bcf1787…3feb2fcd`）与 `otadata`（`f94c5d78…0a17f0`）逐字节未变；串口 `dtr=False; rts=False` 重启日志确认 `Navigation receiver v1.5.19-hud-175 (ESP32-S3 1.75" 466x466 AMOLED)`、`CO5300` / `CST9217` / `AXP2101` 就绪且 `[BLE] adv start=1 isAdvertising=1 name=NaviRelay-175 mtu=517`（0 panic）；同步覆盖安装鸿蒙 `Navigation 1.3.43`（`versionCode: 1000047`）至实机，`bm dump` 确认版本匹配。

## 2026-12-10 — 公开版新增 App 内手动输入高德 API Key + 公开仓库脱敏与纯净 Git 基线（鸿蒙 `1.3.42` + 1.75″ `1.5.18-hud-175`，标签 `milestone-20261210-h1.3.42-fw1.5.18`）
- **App 内手动配置高德 API Key（开源用户零改代码即可上手）**：
  - 新增 [AmapKeyConfig.ets](harmony/entry/src/main/ets/navi/AmapKeyConfig.ets)：公开仓库默认内置 Key 为空（`DEFAULT_COMPILED_AMAP_KEY = ''`），提供格式归一化/校验、脱敏展示与 `preferences`（`amap_key_config`）持久化读写；
  - [SdkRelay.ets](harmony/entry/src/main/ets/navi/SdkRelay.ets)：移除硬编码 Key，改为运行期动态读取 `AmapKeyConfig`；未配置 Key 时 `initializeRoadMap()` 返回 `false`、`SdkRelay.init()` 提示前往「设备」页填写；新增 `reapplyApiKey()` 在空闲态重建高德引擎并即时刷新地图/搜索/导航鉴权（导航/巡航进行中自动拒绝修改防中断）；
  - [NavigationRoadMap.ets](harmony/entry/src/main/ets/navi/NavigationRoadMap.ets)：新增 `@Watch('onApiKeyVersionChange') apiKeyVersion`，未配置 Key 时延迟挂载地图避免空 Key 污染 SDK，用户首次保存 Key 后无需重启即刻自动挂载并加载路网；
  - [Index.ets](harmony/entry/src/main/ets/pages/Index.ets)：在 **设备** 页新增 **「高德 API Key」** 配置卡片（显示脱敏生效状态、展示本机 `AppID` 并支持一键 **`复制 AppID`**、输入框 + **`保存并应用`** + **`清除 Key`**），未配置时在 **导航** 页顶部展示一键 **`去填写 Key`** 跳转栏；
  - [app.json5](harmony/AppScope/app.json5) 升级至 `1.3.42`（`versionCode: 1000046`）。
- **公开仓库脱敏与纯净 Git 历史**：
  - 将含本机证书路径与加密密码的 `harmony/build-profile.json5` 移入 [.gitignore](.gitignore)（提供干净模板 [build-profile.json5.example](harmony/build-profile.json5.example)）；[BUILD.ps1](BUILD.ps1) 增加缺失签名配置引导；[README.md](README.md) 重写为完整公开使用与开发手册；
  - 对历史台账与日志中的真机序列号与芯片/蓝牙 MAC 完成脱敏；重建纯净单提交 Git 历史并打标签 **`milestone-20261210-h1.3.42-fw1.5.18`**。
- **验证与归档**：
  - 新增回归测试 [test_harmony_1342_amap_key_settings.cjs](tools/test_harmony_1342_amap_key_settings.cjs)，`.\BUILD.ps1 -Target HarmonyChecks` 全部 **26 套测试套件 0 失败**；
  - `.\BUILD.ps1 -Target Harmony` 编译签名通过（17.5 s），`hap-sign-tool verify-app` 通过，归档至 `release/harmony-1.3.42-20261210/amapnavi-harmony-1.3.42-signed.hap`；全历史 `git log --all -p` 扫描确认高德 Key / 手机序列号 / 真实 MAC / 签名密码均为 0 命中。

## 2026-12-10 — 修复 1.75″ 接收端 `Navigation` 小写字母 `g` 下伸尾钩截断（1.5.18-hud-175 实机已刷入校验，鸿蒙端无需改动）
- **根因与修复**：
  - 原 [gen_font.ps1](amapnavi175/tools/gen_font.ps1) 对全部字形均按固定 `$size×$size` 画布裁剪，微软雅黑粗体小写 `g`（`U+0067`）下伸部超出 `$size - 1`（52px 物理字号下触及第 `56` 行，底部被裁掉 5 像素）；
  - [gen_font.ps1](amapnavi175/tools/gen_font.ps1) 改用 `StringFormatFlags.NoClip` 渲染并仅对实际向下超出 `$size - 1` 的字形按实际墨迹高度扩展 `NaviGlyph2.h`（重生成 [navi_font2bpp.h](amapnavi175/navi_font2bpp.h)：`g` 在 6 档字号下分别扩展为 `21×23` / `26×28` / `31×34` / `41×44` / `52×57` / `72×79`，其余 185 字形基线与体积逐字节不变，总 Flash 仅增 `316 B`）；
  - [navi_text.h](amapnavi175/navi_text.h)、[navi_text.cpp](amapnavi175/navi_text.cpp) & [ui_round.cpp](amapnavi175/ui_round.cpp)：新增 `naviTextHeight()` 供 `TextSlot` 清槽按实际含下伸高度擦除，杜绝重绘残影；[amapnavi175.ino](amapnavi175/amapnavi175.ino) 升级版本至 `1.5.18-hud-175`；[test_harmony_1337_color_only_hud.cjs](tools/test_harmony_1337_color_only_hud.cjs) 新增 `0x0067` 52px 扩展高度契约断言。
- **验证、归档与实机刷写校验**：
  - `.\BUILD.ps1 -Target Firmware175` 编译成功（Flash `1,484,931 B` / 47%，RAM `69,896 B` / 21%，`R:` 已解除）；`.\BUILD.ps1 -Target HarmonyChecks` 全部 **25 套测试套件 0 失败**；
  - 归档至 [release/fw175-1.5.18-20261210/amapnavi175-1.5.18-hud-175.bin](release/fw175-1.5.18-20261210/amapnavi175-1.5.18-hud-175.bin)（`1,485,184 B`，SHA-256 `fe7118b2dcd209716f49d5a98de677617bdb5ffad2d152699bd9261f82e69d1e`，`esptool v5.3.0 image-info` Checksum `0x92` 与 Validation hash 均 valid）；
  - 经用户确认刷写 `COM17`（ESP32-S3 QFN56 v0.2，MAC `80:45:6b:xx:xx:xx`）：仅写入激活分区 `app0`（`0x010000..0x17A97F`，`1,485,184 B`，10.3 s），经 stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要完全一致，写前后分区表（`0x008000..0x008FFF`，SHA-256 `0bcf1787…3feb2fcd`）与 `otadata`（`0x00E000..0x00FFFF`，SHA-256 `f94c5d78…0a17f0`）逐字节未变；
  - 串口以 `dtr=False; rts=False` 采集真机 466×466 帧缓冲（实拍确认 `Navigation` 中 `g` 下伸弯钩完整无截断）及完整重启日志确认 `Navigation receiver v1.5.18-hud-175 (ESP32-S3 1.75" 466x466 AMOLED)`、`[LCD] CO5300 ready`、`[TP] CST9217 ready @0x5A`、`[PMU] AXP2101 ready id=0x4A`、`[BLE] adv start=1`、`[BLE] app connected`，0 panic。

## 2026-12-10 — 1.75″ 接收端待机首页下方 4 行整体下移 25px（1.5.17-hud-175 实机已刷入校验，鸿蒙端无需改动）
- **改动内容**：
  - [ui_round.cpp](amapnavi175/ui_round.cpp)：待机首页（`UI_STANDBY` 的 `drawStandbyAll` / `updateStandby`）保持顶部 `Navigation`（`y=58, 40px`）不动，下方 4 行整体下移 `25 px`：大时钟 `y: 112→137`、连接状态 `y: 176→201`、提示语 `y: 212→237`、底部 `手机导航` `y: 262→287`（上下边距分别为 `58 px` 与 `57 px` 对称，最大半径 `164.0 / 233` 远在安全圆 `220` 内），诊断行 `s_diag` 同步顺移 `y: 296→316` 避免重叠；
  - [amapnavi175.ino](amapnavi175/amapnavi175.ino)：升级版本至 `1.5.17-hud-175`；
  - [test_harmony_1337_color_only_hud.cjs](tools/test_harmony_1337_color_only_hud.cjs)：新增 `y=137` 时钟与 `y=287` 底行契约断言。
- **验证、归档与实机刷写校验**：
  - `.\BUILD.ps1 -Target Firmware175` 编译成功（Flash `1,484,615 B` / 47%，RAM `69,896 B` / 21%，`R:` 已解除）；`.\BUILD.ps1 -Target HarmonyChecks` 全部 **25 套测试套件 0 失败**；
  - 归档至 [release/fw175-1.5.17-20261210/amapnavi175-1.5.17-hud-175.bin](release/fw175-1.5.17-20261210/amapnavi175-1.5.17-hud-175.bin)（`1,484,864 B`，SHA-256 `3e37d0d3643bb4ee8a1e8e40ae2dff3c0d534a23607ad720614b09c23e61cc7d`，`esptool v5.3.0 image-info` Checksum `0x74` 与 Validation hash 均 valid）；
  - 经用户确认刷写 `COM17`（ESP32-S3 QFN56 v0.2，MAC `80:45:6b:xx:xx:xx`）：仅写入激活分区 `app0`（`0x010000..0x17A83F`，`1,484,864 B`，10.3 s），经 stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要完全一致，写前后分区表（`0x008000..0x008FFF`，SHA-256 `0bcf1787…3feb2fcd`）与 `otadata`（`0x00E000..0x00FFFF`，SHA-256 `f94c5d78…0a17f0`）逐字节未变；
  - 串口以 `dtr=False; rts=False` 采集真机 466×466 帧缓冲及完整重启日志确认 `Navigation receiver v1.5.17-hud-175 (ESP32-S3 1.75" 466x466 AMOLED)`、`[LCD] CO5300 ready`、`[TP] CST9217 ready @0x5A`、`[PMU] AXP2101 ready id=0x4A`、`[BLE] adv start=1`、`[BLE] app connected`，0 panic。

## 2026-12-10 — 1.75″ 接收端首页/红绿灯页/开机页 `Navigation` 名称字体加大至原生 40px（物理 52px，1.5.16-hud-175 实机已刷入校验，鸿蒙端无需改动）
- **改动内容**：
  - [ui_round.cpp](amapnavi175/ui_round.cpp)：首页（`UI_STANDBY`）与独立红绿灯页（`UI_TRAFFIC`）顶部 `drawStandbyTitle()` 统一以 466×466 原生抗锯齿 `40 px`（物理 `52 px`，宽 `305 px`，墨迹最大半径 `214.3 / 233`，位于 `SAFE_R=220` 内）绘制 `"Navigation"`（原为 `24 px` / 物理 `31 px`），并取消手机端 `FFE2 area 4`（`textSizePx=26` 小号位图）覆盖，彻底消除连接蓝牙后字号回缩与拉伸发虚；同步将两页时钟 `y` 从 `108` 下移至 `112`，保持上下留白均衡无重叠；
  - [amapnavi175.ino](amapnavi175/amapnavi175.ino)：升级版本至 `1.5.16-hud-175`，启动画面 `"Navigation"` 同步由 `32 px (y=120)` 加大至 `40 px (y=114)`；
  - [test_harmony_1337_color_only_hud.cjs](tools/test_harmony_1337_color_only_hud.cjs)：升级契约断言，锁定 1.75″ 启动页与首页 `40 px` 原生 `"Navigation"` 及无 `naviBitmapArea(4)` 覆盖。
- **验证、归档与实机刷写校验**：
  - `.\BUILD.ps1 -Target Firmware175` 编译成功（Flash `1,484,615 B` / 47%，RAM `69,896 B` / 21%，`R:` 已解除）；`.\BUILD.ps1 -Target HarmonyChecks` 全部 **25 套测试套件 0 失败**；
  - 归档至 [release/fw175-1.5.16-20261210/amapnavi175-1.5.16-hud-175.bin](release/fw175-1.5.16-20261210/amapnavi175-1.5.16-hud-175.bin)（`1,484,864 B`，SHA-256 `b56f87fd6c5ecb4acf8984caf874371a03287faaa8cf313291560e99e4083b5b`，`esptool v5.3.0 image-info` Checksum `0xf5` 与 Validation hash 均 valid）；
  - 经用户确认刷写 `COM17`（ESP32-S3 QFN56 v0.2，MAC `80:45:6b:xx:xx:xx`）：仅写入激活分区 `app0`（`0x010000..0x17A83F`，`1,484,864 B`，10.3 s），经 stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要完全一致，写前后分区表（`0x008000..0x008FFF`，SHA-256 `0bcf1787…3feb2fcd`）与 `otadata`（`0x00E000..0x00FFFF`，SHA-256 `f94c5d78…0a17f0`）逐字节未变；
  - 串口以 `dtr=False; rts=False` 采集真机 466×466 帧缓冲（蓝牙 `已连接` 状态下实拍确认大号清晰 `Navigation` 与 `08:57` 排版均衡无回缩）及完整重启日志确认 `Navigation receiver v1.5.16-hud-175 (ESP32-S3 1.75" 466x466 AMOLED)`、`[LCD] CO5300 ready`、`[TP] CST9217 ready @0x5A`、`[PMU] AXP2101 ready id=0x4A reg22=0x06->0x06 reg27=0x24->0x24 (PWR 3s off)`、`[BLE] adv start=1 isAdvertising=1 name=NaviRelay-185 mtu=517`，0 panic。

## 2026-12-10 — 2026-12-10 早间路测数据分析 + 偏航硬重算不再判定/播报成「重新开始导航」+ 低速偏航提速（鸿蒙 1.3.41 已安装手机，1.75″ 接收端 1.5.15-hud-175 无需改动）
- **2026-12-10 路测实证（`06:58:36–07:34:22`，`PID 14652`，20 份 `hilog` 全量复盘）**：
  - **整体稳定项**：BLE `06:57:46` 连上 1.75″ 接收端后全程 36 分钟 **0 断连/0 超时**（稳定下发 `+4,079` 帧）；系统 GNSS `CruiseGps` 全程 `2,141` 次 fix（延迟 `26–44 ms`）；路况进度条 `tbar_len=24` 全程有色、3 次偏航重算后总里程均保持连续未归零；限速仅出现真实 `60 / 80 km/h`（高速误显 40 已绝迹）；最终 `07:34:22` 正常到达。
  - **定位出的核心问题 1（偏航重算被判定成重新开始导航）**：`07:31:45` 第 3 次偏航时高德 `reCalculateRoute` 返回滞后 `347 m` 旧起点路线，触发 Stage 2 硬重算（`stopNavi()` → `calculateDriveRouteForPoi()` → `startNavi()`），虽在 `1.4 s` 内成功救回新路线，但 `stopNavi()+startNavi()` 让高德 SDK 底层判定成新起一次导航，400 ms 后（`07:31:48.175`）直接播报「开始导航，全程 1.2 公里…」；同时算路期间中间候选路线提前触发两次 `select_route:0`（先 `1611 m` 后 `1163 m`），在 `hard_replan` 前重复更新并清掉 `rerouteHardActive`。
  - **定位出的问题 2（低速偏航等了 12 秒）**：`07:12:13–07:12:25` 市区慢行偏离 `65–86 m` 且 `frozen=1`，但因等待 `moved_m >= 30 m` 耗时 12 秒才触发 Stage 1。
  - **定位出的配置提示（`sync=none`）**：全部 347 条 `PilotRouteMatch` 均为 `sync=none`（未在「红绿灯」页绑定 `Navigation-route.json`），建议在 APP「红绿灯」页选一次即可让红绿灯领航精确按导航转弯路线预判；另本次经过的 6 处支路路口云端 `raw_p=2:0:0`/`1:0:0,2:0:0`（`curState=0`，高德红绿灯服务未下发灯色与倒计时），其余 3 处有灯态路口均正常完整显示红/黄/绿与读秒。
- **鸿蒙端 `1.3.41`（`versionCode: 1000045`）修复内容**：
  - [SdkRelay.ets](harmony/entry/src/main/ets/navi/SdkRelay.ets)：
    - 初始化改用 `setUseInnerVoice(true, true)` 并接入 `onGetNavigationTextAndType`，完整捕获并记录高德播报事件；
    - 新增 `restartNaviSilentlyForReroute()` 与 `handleNavigationText()` 语音保护：Stage 2 硬重算（及失败恢复）在 `stopNavi()` 与 `startNavi()` 前后主动 `stopSpeak()` 阻断高德自动生成的 `NAVI_START_TEXT`（「开始导航，全程…」）与 `NAVI_END_TEXT`（「导航结束」），回调层再做二次拦截，仅播报一次 `playTTS('已为您重新规划路线', true)`，随后在 `400 ms / 2.2 s` 后通过 `startSpeak()` 无缝恢复正常转向、电子眼与限速播报；同时重申 `setIsUseExtraGPSData(true)` / 摄像头 / 路况开关；用户主动点击「开始导航」时自动解除屏蔽正常播报；
    - 在 `pendingCalcKind === 'reroute' || rerouteHardActive` 期间延迟忽略中间 `select_route:*` / `update_path` 回调，由最终 `hard_replan` 一次性原子提交路线、里程进度与路线同步，绝不重复推帧或重置会话；
    - 新增低速冻结偏航快速触发条件（`remainFrozen && dist_m >= 75 && off_ms >= 6000 && moved_m >= 15`），将 `07:12` 类市区低速偏航从 12 秒缩短至 6 秒，同时保持静止漂移不误触发。
  - [app.json5](harmony/AppScope/app.json5)：升级至 `1.3.41`（`versionCode: 1000045`）。
- **验证、归档与实机安装**：
  - 新增回归测试 [test_harmony_1341_reroute_not_restart.cjs](tools/test_harmony_1341_reroute_not_restart.cjs)，完整复现 `07:31:45–48` Stage 2 硬重算屏蔽「开始导航」语音、延迟中间 `select_route`、单次播报「已为您重新规划路线」及 `07:12` 低速 6 秒偏航重算；`.\BUILD.ps1 -Target HarmonyChecks` 全部 **25 套测试套件 0 失败**；
  - `.\BUILD.ps1 -Target Harmony` 构建成功（17.0 s），`hap-sign-tool.jar verify-app` 验签通过，`module.json` 确认 `1.3.41`（`1000045`），归档至 [release/harmony-1.3.41-20261210/amapnavi-harmony-1.3.41-signed.hap](release/harmony-1.3.41-20261210/amapnavi-harmony-1.3.41-signed.hap)（`137,384,360 B`，SHA-256 `74e6c782ad9d137413aa5e7612fa8b72bb388c820ada26abc9b4c6122ecd4a2d`）；
  - 手机 `<PHONE_SERIAL>` `hdc install -r` 覆盖安装成功，`bm dump` 确认 `versionName: "1.3.41"`、`versionCode: 1000045`。

## 2026-12-09 — 鸿蒙 `Navigation` APP 图标升级为方案 5「3D 立体路网光轨标」（鸿蒙 1.3.40 已实机安装，接收端 1.5.15-hud-175 无需改动）
- **视觉定版与改动内容**：
  - 经离线 6 方案 Web 交互预览 [preview/navigation-app-icons-20261209/index.html](preview/navigation-app-icons-20261209/index.html) 选定 **方案 5（3D 立体路网光轨标）**：暗夜立体城市街区 + 发光翠绿青色高架导航光轨 + 琥珀金 3D 立体悬浮导航箭；
  - 将 `1024×1024` 原图经 LANCZOS 高质量缩采样为 `512×512` RGBA PNG（`369,707 B`，SHA-256 `4d8f2fa5b382638a66837d12a9a4a86ad309ed4ddff7964d15f043ce76787ec8`），同步替换 [AppScope/app_icon.png](harmony/AppScope/resources/base/media/app_icon.png) 与 [entry/app_icon.png](harmony/entry/src/main/resources/base/media/app_icon.png)（桌面图标与启动页图标同步生效）；
  - [app.json5](harmony/AppScope/app.json5) 升级至 `1.3.40`（`versionCode: 1000044`）。
- **验证、归档与实机安装**：
  - 回归测试：`.\BUILD.ps1 -Target HarmonyChecks` 全部 **24 套测试套件 0 失败**；
  - 签名构建、独立验签与归档：`.\BUILD.ps1 -Target Harmony` 成功（14.8 s），`hap-sign-tool.jar verify-app` 通过，`module.json` 确认 `com.baojifu.amapnavi` `1.3.40`（`1000044`），HAP 内 `resources/base/media/app_icon.png` 校验和与源图完全一致；归档至 [release/harmony-1.3.40-20261209/amapnavi-harmony-1.3.40-signed.hap](release/harmony-1.3.40-20261209/amapnavi-harmony-1.3.40-signed.hap)（`137,371,216 B`，SHA-256 `e95c13a4d265b2826fc7c05a1dd2908fa0a0b070064d13be06af723ba11b9c84`）；
  - 实机部署（`<PHONE_SERIAL>`）：`hdc install -r` 覆盖安装成功，`bm dump -n com.baojifu.amapnavi` 确认 `versionName: "1.3.40"`、`versionCode: 1000044`。

## 2026-12-09 — 鸿蒙 APP 与 1.75″ 接收端名称统一改为 `Navigation` + 修复 1.75″ 接收端熄屏后按 BOOT 键仅闪一下无法唤醒（鸿蒙 1.3.39 与 1.75″ 固件 1.5.15-hud-175 双端已实机部署校验）
- **问题 1 — 1.75″ 接收端熄屏一段时间后按 BOOT 键无法唤醒（屏幕只闪一下）根因与修复**：
  - **实证根因**：[amapnavi175.ino](amapnavi175/amapnavi175.ino) 待机 30 分钟（`kBlankAfterMs = 1800000 ms`）自动熄屏条件为 `now - g_lastStandbyMs >= kBlankAfterMs`，但此前 `setScreenOff(false)`、BOOT 按键唤醒、触摸唤醒、PWR 键唤醒以及蓝牙已连接待机态均**未重置 `g_lastStandbyMs`**；导致熄屏满 30 分钟后，按 BOOT（或触摸 / PWR）虽会点亮 AMOLED 并刷新一帧，但在**同一轮 `loop()` 尾部（约 20 ms 后）** 立刻再次满足 `now - g_lastStandbyMs >= 1800000` 并触发 `setScreenOff(true)`，表现为「屏幕只闪一下又黑」；此外原 `pollButton()` 仅响应 `< 900 ms` 松手事件（按住 `0.9–2.99 s` 落入死区），且上游库 `Arduino_CO5300::displayOn()` 反向先发 `DISPON (0x29)` 再发 `SLPOUT (0x11)`。
  - **修复措施**：
    - [navigation_timing_policy.h](amapnavi175/navigation_timing_policy.h) & [navigation_timing_policy_compile_tests.cpp](amapnavi175/tests/navigation_timing_policy_compile_tests.cpp)：新增纯 `constexpr` 策略 `standbyShouldBlank()` 与 12 条编译期静态断言，复现「未重置计时同帧再熄」旧缺陷并验证唤醒重置、满 30 分钟重熄、蓝牙连接中/PWR 按住中抑制熄屏及 32 位 `millis()` 回绕安全；
    - [amapnavi175.ino](amapnavi175/amapnavi175.ino)：`setScreenOff(false)` 在亮屏完成后统一重置 `g_lastStandbyMs = millis()`；BOOT / 触摸 / PWR 任意交互及蓝牙已连接待机态均刷新 `g_lastStandbyMs`；熄屏状态下按下 BOOT（30 ms 防抖 `Pressed`）即刻唤醒且消费当次按键（不再存在 `0.9–2.99 s` 死区，且不会误切巡航页）；`loop()` 尾部待机熄屏判定在所有唤醒与刷屏完成后重新采样 `blankNow = millis()`，杜绝 `displayOn()` 延时引起的无符号相减下溢；
    - [panel_co5300.cpp](amapnavi175/panel_co5300.cpp)：`panelSetBacklight()` 唤醒改为严格 MIPI DCS / CO5300 顺序：先 `SLPOUT (0x11)` 等 `120 ms` → `setBrightness(0)` → `DISPON (0x29)` 等 `20 ms` → 恢复目标亮度，并减少 100 ms 唤醒延迟。
- **问题 2 — 接收端本地主页/开机名称与鸿蒙 APP 名称统一改为 `Navigation`**：
  - 1.75″ 接收端 `1.5.15-hud-175`（`amapnavi175/`）：[charset.txt](amapnavi175/tools/charset.txt) 补齐小写 `a v i g t o n` 并重生成 [navi_font2bpp.h](amapnavi175/navi_font2bpp.h)（`186` 字形全 6 档字号齐全）；[amapnavi175.ino](amapnavi175/amapnavi175.ino) 升级版本 `1.5.15-hud-175`、冷启动欢迎页标题改为 `"Navigation"`；[ui_round.cpp](amapnavi175/ui_round.cpp) 新增 `drawStandbyTitle()`，未连手机/未收到 FFE2 区域 4 时即在主页顶部 `y=58` 原生渲染 `"Navigation"`，收到手机端 FFE2 区域 4 后无缝清槽切换。
  - 鸿蒙端 `1.3.39`（`versionCode: 1000043`，`harmony/`）：[AppScope/resources/base/element/string.json](harmony/AppScope/resources/base/element/string.json) `app_name` 与 [entry/src/main/resources/base/element/string.json](harmony/entry/src/main/resources/base/element/string.json) `EntryAbility_label` 改为 **`Navigation`**（`module_desc` / `EntryAbility_desc` 同步为 `Navigation 导航投屏`）；保留 `bundleName`（`com.baojifu.amapnavi`）、蓝牙名过滤（`NaviRelay-185`）与共享桥接文件路径（`Download/Navigation/Navigation-*.json`）确保红绿灯领航桥接与配对完全兼容；[app.json5](harmony/AppScope/app.json5) 升级至 `1.3.39`（`1000043`）。
- **验证、归档与部署状态**：
  - **C++ 策略静态断言**：`xtensa-esp32s3-elf-g++ -std=c++17 -Wall -Wextra -Werror -fsyntax-only` 检验 `amapnavi175/tests/*_tests.cpp` 全部 4 份 0 告警通过；
  - **鸿蒙全量回归**：[test_harmony_1337_color_only_hud.cjs](tools/test_harmony_1337_color_only_hud.cjs) 扩展 `app_name` / `EntryAbility_label` / 接收端原生 `Navigation` / `standbyShouldBlank` 契约断言，`.\BUILD.ps1 -Target HarmonyChecks` 全部 **24 套测试套件 0 失败**；
  - **鸿蒙 `1.3.39` 构建、验签、归档与实机安装**：`.\BUILD.ps1 -Target Harmony` 成功（11.7 s），`hap-sign-tool.jar verify-app` 通过，`module.json` 确认 `1.3.39`（`1000043`），归档于 [release/harmony-1.3.39-fw175-1.5.15-20261209/amapnavi-harmony-1.3.39-signed.hap](release/harmony-1.3.39-fw175-1.5.15-20261209/amapnavi-harmony-1.3.39-signed.hap)（`137,006,677 B`，SHA-256 `84967a0ec01c8d8ff8285a8763cfca8064d32e501989c37884c2610f8ff32169`）；已覆盖安装至手机 `<PHONE_SERIAL>`，`bm dump` 确认 `versionName: "1.3.39"`、`versionCode: 1000043`；
  - **1.75″ 固件 `1.5.15-hud-175` 构建、归档与实机刷写校验**：`.\BUILD.ps1 -Target Firmware175` 成功（Flash `1,484,839 B` / 47%，RAM `69,896 B` / 21%，`R:` 已解除），归档于 [release/harmony-1.3.39-fw175-1.5.15-20261209/amapnavi175-1.5.15-hud-175.bin](release/harmony-1.3.39-fw175-1.5.15-20261209/amapnavi175-1.5.15-hud-175.bin)（`1,485,088 B`，SHA-256 `6e4212179daf77a6b3a9e9bf90a2ccff2c702fe4959d34200719a73f1252d467`），`esptool v5.3.0 image-info` Checksum `0x5b` 与 Validation hash（`37100460…730cee93`）均 valid；经用户确认实机刷写 `COM17`（ESP32-S3 QFN56 v0.2，MAC `80:45:6b:xx:xx:xx`）：仅写入激活分区 `app0`（`0x010000..0x17A91F`，`1,485,088 B`，10.3 s），经 stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要完全一致，写前后分区表（`0x008000..0x008FFF`，SHA-256 `0bcf1787…3feb2fcd`）与 `otadata`（`0x00E000..0x00FFFF`，SHA-256 `f94c5d78…0a17f0`）逐字节未变；串口以 `dtr=False; rts=False` 捕获完整重启与 `pmu` 日志确认 `Navigation receiver v1.5.15-hud-175 (ESP32-S3 1.75" 466x466 AMOLED)`、`[LCD] CO5300 ready (QSPI 40MHz, 466x466, col_offset=6, fast=1)`、`[TP] CST9217 ready @0x5A (polling)`、`[PMU] AXP2101 ready id=0x4A reg22=0x06->0x06 reg27=0x24->0x24 (PWR 3s off)`、`[PMU] ok=1 id=0x4A st1=0x28(vbus=1) r22=0x06 r27=0x24 r41=0xFF r49=0xA0`、`[BLE] adv start=1 isAdvertising=1 name=NaviRelay-185 mtu=517`、自动连回手机蓝牙（`ble=1 timeouts=0 ui=22ms heap=185544 psram=7950008 jsondrop=0`），0 panic。

## 2026-12-09 — 接收端主页顶部显示名称改为 `Navigation`（鸿蒙 1.3.38 已安装手机，1.75″ 接收端 1.5.14-hud-175 无需改动）
- **改动内容**：
  - [Index.ets](harmony/entry/src/main/ets/pages/Index.ets)：将通过 BLE FFE2（区域 4，`TITLE_AREA_SPEC`）推送至接收端主页顶部的标题常量 `STANDBY_TITLE_TEXT` 由 `'Navigation'` 修改为 **`'Navigation'`**；
  - [app.json5](harmony/AppScope/app.json5)：升级至 `1.3.38`（`versionCode: 1000042`）。
- **验证、归档与实机安装**：
  - 主机回归：[test_harmony_1337_color_only_hud.cjs](tools/test_harmony_1337_color_only_hud.cjs) 新增 `STANDBY_TITLE_TEXT === 'Navigation'` 断言，`.\BUILD.ps1 -Target HarmonyChecks` 全部 **24 套测试套件 0 失败**；
  - 签名构建、独立验签与归档：`.\BUILD.ps1 -Target Harmony` 成功（15.5 s），产出 [entry-default-signed.hap](harmony/entry/build/default/outputs/default/entry-default-signed.hap)（`137,006,677 B`，SHA-256 `35b7bd016ab4c0b867dc48f9456c0dbde208e1ec9c9b1628e5bd2cbdf2ed25c0`），`hap-sign-tool.jar verify-app` 验签通过，`module.json` 确认 `com.baojifu.amapnavi` `1.3.38`（`1000042`），归档至 `release/harmony-1.3.38-20261209/amapnavi-harmony-1.3.38-signed.hap`；
  - 手机实机部署（`<PHONE_SERIAL>`）：`hdc install -r` 覆盖安装成功，`bm dump -n com.baojifu.amapnavi` 回读确认 `versionName: "1.3.38"`、`versionCode: 1000042`（`updateTime: 1796819693392`）。

## 2026-12-09 — 1.75″ 接收端 PWR 键长按 3 秒彻底断电关机 + 底部红电源标与亮浓黄粗弧（1.5.14-hud-175 实机已刷入校验，鸿蒙端无需改动）
- **交互与视觉定版**（经离线交互式 Web 预览 [preview/hud-1.5.14-pwr-off-3s/index.html](preview/hud-1.5.14-pwr-off-3s/index.html) 确认定版）：
  - 将 1.75″ 接收端侧边 `PWR` 电源键关机由默认约 6 秒改为 **精准 3.0 秒彻底断电关机**；
  - 长按 `PWR` 键 `0.25s → 3.00s` 期间：在圆屏正下方 6 点钟缺口处 `(233, 445)` 绘制放大版纯红电源标（`⏻`，`#FF2A40`，外径 `~35 px`、线宽 `~5 px`，**无外圈细红线**，与上方导航车速零重叠、不遮挡中间界面），同时以 **亮浓黄 `#FFC400`（RGB565 `0xFE20`）**、**`16 px` 加粗圆弧**（半径 `r = 221 px`）从红电源标左侧精确 **`17 px`** 起笔，顺时针沿左→顶→右扫满一圈停在右侧精确 **`17 px`** 处；
  - 中途任意时刻松手立即取消关机并无闪烁重绘恢复当前画面；满 `3.00s` 闪显 `350 ms` 满圈「关机中」后立刻熄灭 AMOLED，等待抬手（`PKEY_POSITIVE`，最长 `1.5 s` 防松手秒开机）随即写入 `AXP2101 REG 0x10 bit 0 = 1` 切断全部 DCDC/LDO 供电轨彻底断电（接 USB 供电时若仍维持供电则平滑转入深睡保持熄屏）。
- **1.75″ 接收端源码改动（`amapnavi175/` → `1.5.14-hud-175`）**：
  - 新增 [pwr_key_policy.h](amapnavi175/pwr_key_policy.h) 与 [pwr_key_policy_compile_tests.cpp](amapnavi175/tests/pwr_key_policy_compile_tests.cpp)：纯 `constexpr` 状态机结合 `AXP2101 INTSTS2 (0x49)` 边沿中断与硬件 `IRQLEVEL=2.0s` 长按二次确认（`2.45s` 未收到硬件长按确认自动安全中止，绝不因 I2C 丢边误关机；覆盖短按唤醒、同帧按松、开机松手忽略、中途取消、2~3s 取消与 32 位 `millis()` 回绕全部静态断言）；
  - [amapnavi175.ino](amapnavi175/amapnavi175.ino) / [board_pins.h](amapnavi175/board_pins.h)：升级版本至 `1.5.14-hud-175`；新增 `pmuBegin()` / `pollPwrButton()` / `drawBottomRedPowerIcon()` / `drawPwrHoldArc()` / `doPmuPowerOff()` 及只读串口自检命令 `pmu`；全程仅操作 `0x03/0x10/0x22/0x27/0x41/0x49` 控制位，**绝不触碰任何 DCDC/LDO 电压或充电轨**；原硬件 `OFFLEVEL` 保留 `6 s` 作极端死机硬断电兜底；长按画弧期间暂停底层 `uiRender()` 防止覆盖圆弧。
- **验证、归档与实机刷写校验**：
  - **C++ 策略静态断言**：`xtensa-esp32s3-elf-g++ -std=c++17 -Wall -Wextra -Werror -fsyntax-only` 检验 `amapnavi175/tests/*_tests.cpp` 全部 4 份（含新增 `pwr_key_policy_compile_tests.cpp`）0 告警通过；
  - **鸿蒙回归兼容**：同步更新 [test_harmony_1337_color_only_hud.cjs](tools/test_harmony_1337_color_only_hud.cjs) 版本匹配，`.\BUILD.ps1 -Target HarmonyChecks` 全部 **24 套测试套件 0 失败**；
  - **固件编译与镜像校验**：`.\BUILD.ps1 -Target Firmware175` 成功（Flash `1,463,107 B` / 46%，RAM `69,832 B` / 21%，`R:` 已解除），归档至 [release/fw175-1.5.14-20261209/amapnavi175-1.5.14-hud-175.bin](release/fw175-1.5.14-20261209/amapnavi175-1.5.14-hud-175.bin)（`1,463,360 B`，SHA-256 `056153e91e3a4121fb66054d051f2e124a8da623a7b38cc8765fe23e83e16694`），`esptool v5.3.0 image-info` Checksum `0xb0` 与 Validation hash（`7b01a046…ca84fb3`）均 valid；
  - **1.75″ 接收端实机刷写（`COM17`，ESP32-S3 QFN56 v0.2，MAC `80:45:6b:xx:xx:xx`）**：仅写入激活分区 `app0`（`0x010000..0x17543F`，擦除 `0x010000..0x175FFF`，`1,463,360 B`，10.3 s）；经 stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要完全一致，写前后分区表（`0x008000..0x008FFF`，SHA-256 `0bcf1787…3feb2fcd`）与 `otadata`（`0x00E000..0x00FFFF`，SHA-256 `f94c5d78…0a17f0`）逐字节未变；串口以 `dtr=False; rts=False` 捕获完整开机与 `pmu` 自检日志确认 `Navigation receiver v1.5.14-hud-175 (ESP32-S3 1.75" 466x466 AMOLED)`、`[LCD] CO5300 ready (QSPI 40MHz, 466x466, col_offset=6, fast=1)`、`[TP] CST9217 ready @0x5A (polling)`、`[PMU] AXP2101 ready id=0x4A reg22=0x06->0x06 reg27=0x24->0x24 (PWR 3s off)`、`[PMU] ok=1 id=0x4A st1=0x28(vbus=1) r22=0x06 r27=0x24 r41=0xFF r49=0xA0`、`[BLE] adv start=1 isAdvertising=1 name=NaviRelay-185 mtu=517`、`timeouts=0 ui=2ms heap=185608 psram=7950008 jsondrop=0`，0 panic。

## 2026-12-09 — 1.75″ 接收端与鸿蒙端打通小路无读秒纯灯态显示（鸿蒙 1.3.37 与 1.75″ 固件 1.5.13-hud-175 双端已实机部署校验）
- **需求背景**：`1.3.36` 已在手机端识别并展示小路「有灯色无倒计时（`curState > 0 && curEndTime == 0`）」色灯（内部以 `lightSeconds = 0` 表示），但此前 BLE 协议下发与 1.75″ 接收端 `1.5.12-hud-175` 仍过滤 `tl_s <= 0`，导致小路无读秒红/绿/黄灯无法点亮 1.75″ HUD。
- **鸿蒙发送端 `1.3.37`（`versionCode: 1000041`，`harmony/`）**：
  - [NaviState.ets](harmony/entry/src/main/ets/model/NaviState.ets)：
    - `appendCruise()` 显式区分**纯灯态小路灯（`sample.lightSeconds === 0`）**与**有读秒倒计时归零**：当 `sample.lightSeconds === 0` 且在 `<= 5000 ms` 租约内，下发 `tl_src=2, tl_dir=1..4, tl_status=2|4|8, tl_s=0, tl_ttl_ms=1..5000`；一旦租约到期或有读秒灯（`sample.lightSeconds > 0`）递减归零，仍严格清零下发 `tl_s=-1, tl_status=-1, tl_ttl_ms=0`（绝不把到期倒计时误当纯色灯）；
    - `enforceFrameBudget()` L2 降级保留 `tl_s` 合法范围为 `0..999`；
    - 向下兼容旧固件：旧版 `1.5.12` 收到 `tl_s=0` 会自动按失效隐藏，无闪退或卡灯。
  - [app.json5](harmony/AppScope/app.json5)：升级至 `1.3.37`（`versionCode: 1000041`）。
- **1.75″ ESP32-S3 接收端 `1.5.13-hud-175`（`amapnavi175/`）**：
  - [traffic_light_policy.h](amapnavi175/traffic_light_policy.h)：`pilotTrafficLightReceive()` 接受 `seconds == 0` 作为合法纯灯态样本（仍受 `<= 5000 ms` TTL、`direction 1..4`、`status 2|4|8` 约束，`seconds < 0` 或 `ttl <= 0` 立即清灯）；`pilotTrafficLightSeconds()` 在 TTL 内对 `sample.seconds == 0` 返回 `0`，对有读秒样本递减到 `0` 时仍严格返回 `-1` 隐藏；
  - [ui_round.cpp](amapnavi175/ui_round.cpp)：导航页 `drawLight()`、巡航页 `updateCruise()` 与独立红绿灯页 `updateTraffic()` 全面支持 `seconds == 0`：点亮对应红/绿/黄实体灯珠与方向箭头，右侧读秒槽以对应灯色渲染居中 **`--`**（绝不显示误导性的 `"0"`）；
  - [amapnavi175.ino](amapnavi175/amapnavi175.ino)：版本号升级为 `1.5.13-hud-175`，`pilotActive` 判定改为 `pilotTrafficLightSeconds(g_pilotLight, now) >= 0` 以支持纯灯态防息屏与亮屏唤醒；
  - [traffic_light_policy_compile_tests.cpp](amapnavi175/tests/traffic_light_policy_compile_tests.cpp)：补充纯灯态接收、5 s 精确过期、TTL 上限、防 `navHold` 续期、`millis()` 回绕、非法字段拒绝、显式清零及有读秒归零仍隐藏的全部编译期静态断言。
- **离线 Web 预览**：新建纯单文件离线交互预览 [preview/hud-1.5.13-harmony-1.3.37/index.html](preview/hud-1.5.13-harmony-1.3.37/index.html)（浏览器 0 报错验证，支持并排对比 `1.5.12` vs `1.5.13` 导航/巡航/独立灯态三页、偏航 82% 进度条、读秒归零安全演示与实时 FFE1 JSON）。
- **验证、归档与双端实机部署**：
  - **C++ 策略静态断言**：`xtensa-esp32s3-elf-g++ -std=c++17 -Wall -Wextra -Werror -fsyntax-only` 检验 `amapnavi175/tests/*_tests.cpp` 全部 3 份 0 告警通过；
  - **鸿蒙全量回归**：新增 [test_harmony_1337_color_only_hud.cjs](tools/test_harmony_1337_color_only_hud.cjs)，`.\BUILD.ps1 -Target HarmonyChecks` 全部 **24 套测试套件 0 失败**通过；
  - **鸿蒙签名构建、独立验签与实机安装**：`.\BUILD.ps1 -Target Harmony` 成功（14.1 s），产出 [entry-default-signed.hap](harmony/entry/build/default/outputs/default/entry-default-signed.hap)（`137,006,678 B`，SHA-256 `a41cf70c1791858edbef8874bd2ce2124755d904cb1a823a478fcd82c2b7ceee`），`hap-sign-tool.jar verify-app` 验签通过，`module.json` 确认 `com.baojifu.amapnavi` `1.3.37`（`1000041`）；已覆盖安装至手机 `<PHONE_SERIAL>`，`bm dump` 回读确认 `versionName: "1.3.37"`、`versionCode: 1000041`（`updateTime: 1796782136359`）；
  - **1.75″ 固件构建、归档与实机刷写校验**：`.\BUILD.ps1 -Target Firmware175` 成功（Flash `1,461,099 B` / 46%，RAM `69,808 B` / 21%，`R:` 已解除），产出 `amapnavi175/build-output/amapnavi175.ino.bin`（`1,461,344 B`，SHA-256 `d29ea177de35c9a325e03020567b49223c3233a4fd95138e2d5d3292eea93e2c`），`esptool v5.3.0 image-info` Checksum `0x82` 与 Validation hash（`cf231ef8…6d8281a1`）均 valid；双端产物归档于 `release/harmony-1.3.37-fw175-1.5.13-20261209/`；经用户授权实机刷写 `COM17`（ESP32-S3 QFN56 v0.2，MAC `80:45:6b:xx:xx:xx`）：仅写入激活分区 `app0`（`0x010000..0x174C5F`，擦除 `0x010000..0x174FFF`，`1,461,344 B`，10.2 s）；经 stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要完全一致，写前后分区表（`0x008000..0x008FFF`，SHA-256 `0bcf1787…3feb2fcd`）与 `otadata`（`0x00E000..0x00FFFF`，SHA-256 `f94c5d78…0a17f0`）逐字节未变；串口以 `dtr=False; rts=False` 捕获完整开机与运行日志确认 `Navigation receiver v1.5.13-hud-175 (ESP32-S3 1.75" 466x466 AMOLED)`、`[LCD] CO5300 ready (QSPI 40MHz, 466x466, col_offset=6, fast=1)`、`[TP] CST9217 ready @0x5A (polling)`、`[BLE] adv start=1 isAdvertising=1 name=NaviRelay-185 mtu=517`、重启后自动连回手机蓝牙（`ble=1 ffe1writes=6 hb=6 timeouts=0 jsondrop=0 heap=184836 psram=7950056`），0 panic。

## 2026-12-09 — 修复小路红绿灯不显示、偏航重算滞后与偏航后进度条归零（鸿蒙 1.3.36，桥接版 v8.0 与接收端 1.5.12 无需改动）
- **实车路测根因实证**（`2026-12-09 06:49–07:25` 手机 `PID 4748` 28 份 `hilog` + `RedGreenPilot` `d.smali` + `amapnavi175/ui_round.cpp` 源码核验）：
  1. **小路红绿灯没有显示（四大叠加根因）**：
     - **`CrossTli.inAngle` 实机恒为 `0` 导致全方向拒配**：全部 288 条 `PilotRouteMatch` 日志中 `cross_ang=0`（`liblight.so` 未填默认 `0`，非 `-1`），导致 `1.3.35` 把所有东西/南向路口的 `coord` 与 `route_dist` 匹配 100% 拒绝（`mode=coord: 0`、`mode=route_dist: 0`），连 `07:20:21` 仅差 14 m 的路口都退回 `fallback`；
     - **`off_route_skip` 在无坐标模式误杀 14 次**：`07:21:11–07:21:47` 在 `sync=none` 无坐标校验下触发 14 次 `off_route_skip` 隐藏了有效红绿灯，且高德小路地图常缺红绿灯标注（如 `07:22:29` 重算后 `route_tl=0`）；
     - **小路「有灯色无倒计时（`curState > 0 && curEndTime == 0`）」被过滤**：`06:54:15–06:54:25`（`cross_d: 229 → 139 m`）及 `07:04:40–07:07:00`（连续 2 分 20 秒 `cross_d: 518 → 10 m`）期间 `PilotFile` 持续收到 `FRESH` 有效路口，但 `isPhaseLive()` 拒绝了 `cur_end_ms == 0` 导致 `phases=none`（对比 `RedGreenPilot` `d.smali:528-534, 910-930` 将 `curEndTime == 0` 视为有效色灯并显示「等待/通行/注意」）；
     - **运营侧核验**：本次路测全程 `sync=none` 且 `PilotRouteSync` 为 0 条（尚未在卓易通安装桥接 `v8.0` 或尚未绑定 `Navigation-route.json`），导致绕行小路期间 `07:07:10–07:20:29` 连续 13 分钟处于无路线盲猜 `NO_USABLE_CROSS`。
  2. **偏航重算滞后（实测 12–20 秒）**：
     - 看门狗旧阈值需先偏离 `100 m` 再行驶 `70 m`（实测 `dist_m=165/176/170 m`、`off_ms=11 s` 才触发），而触发后高德仅用 `0.62–0.95 s` 即返回新路线；
     - **`07:22:14 → 07:22:15` 滞后贴路起点二段卡顿**：`reCalculateRoute` 内部使用高德滞后贴路位置算出了一条偏离车辆真实 GNSS `341 m` 的废路线，随后又被 15 s 冷却与 70 m 移动门限卡住 14 秒（`07:22:15 → 07:22:29`）。
  3. **偏航后的进度条跟实际不符**：
     - 每次 `handleRecalculatedPath()` 都将 `routeTotalMeters` 重置为新剩余距离（如 `9170 m → 7592 → 5874 → 4143 → 3839 → 1616 → 1076 m`），发送给 ESP32 后 `remainRatio = distM / totalM = 1076 / 1076 = 1.0`，导致已行驶 80%+ 时顶部进度圆弧瞬间归零弹回起点。
- **鸿蒙发送端 `1.3.36`（`versionCode: 1000040`，`harmony/`）修复内容**：
  - [TrafficPilotLocalClient.ets](harmony/entry/src/main/ets/navi/TrafficPilotLocalClient.ets)：
    - 修复 `in_angle=0` 误过滤：仅将 `1..359` 作为有效航向角校验，`0` 与 `-1` 视为未提供航向角，彻底放通东西/南向路口 `coord` 与 `route_dist` 精准匹配；
    - 收窄 `off_route_skip` 门控：仅在拥有路口坐标（`primary.hasCoords`）证明偏离且 `crossDistM > nextMeters + 120` 时抑制，绝不在无坐标模式或小路漏标灯时误杀红绿灯；
    - 对齐 `RedGreenPilot` `d.smali` 兼容无倒计时色灯（`curState > 0 && curEndTime == 0`），以 `lightSeconds = 0` 保留色灯并支持 `SAME_SOURCE_EXPIRED` 续期；在 `PilotRouteMatch` 新增 `raw_p` 原始相位摘要（`dir:cur:endFlag`）便于路测一眼区分无读秒与无灯态。
  - [Index.ets](harmony/entry/src/main/ets/pages/Index.ets)：首页红绿灯卡片支持 `lightSeconds === 0` 无读秒小路色灯展示（亮色灯珠 + 方向箭头 + `等待`/`通行`/`注意`），保持原有毫秒级定时到期精度。
  - [SdkRelay.ets](harmony/entry/src/main/ets/navi/SdkRelay.ets)：
    - **偏航重算大幅提速**：收紧看门狗参数至 `OFF_ROUTE_ON_METERS=35`、`OFF_ROUTE_TRIGGER_METERS=55`、`OFF_ROUTE_HARD_DIST_METERS=90`、`OFF_ROUTE_HINT_MS=1800 / 25m`、`OFF_ROUTE_RECALC_MS=2500 / 28m`、`REROUTE_STAGE1_TIMEOUT_MS=3500`，常规冷却 `6 s` / 失败退避 `12 s`，低速航向更新阈值降至 `0.6 m/s`，典型偏航重算总耗时由 15–20 s 压至 ~3–4 s；
    - **根治滞后起点重算废路线**：在 `handleRecalculatedPath()` 收到 `reCalculateRoute` 新路线后立即用实时未贴路 GNSS 测量到新折线距离，若 `>= 80 m`（如 `07:22:14` `341 m` 偏差）不等冷却立即直切 `triggerHardReplan('stale_recalc_origin')` 以真实 GNSS 起点一步算准；
    - **全行程进度条与路况色条对齐**：新增 `tripCompletedMeters` / `segmentBaseTotalMeters` / `lastKnownRemainMeters`，同目的地跨偏航持续累计真实已行驶里程，`routeTotalMeters = tripCompletedMeters + newPathLen`（停航或换目的地归零），并在编码 24 段 `tbar` 前拼接已完成前缀，使 ESP32 顶部圆弧进度点与实时路况分色严格贴合实际进度（无需刷新 ESP32 固件）。
  - [app.json5](harmony/AppScope/app.json5)：升级至 `1.3.36`（`versionCode: 1000040`）。
- **验证与归档**（桥接端 `v8.0` 与接收端 `1.5.12-hud-175` 无需改动）：
  - **主机全量回归**：新增 [test_harmony_1336_roadtest_fixes.cjs](tools/test_harmony_1336_roadtest_fixes.cjs)（实测 `in_angle=0` 命中东西/南向路口、`shared_v=1` 不误杀 `off_route_skip`、无读秒小路色灯 `lightSeconds=0` + `SAME_SOURCE_EXPIRED` 续期、3 s 快速偏航触发、复现 `07:22:14` `341 m` 滞后起点直切硬重规划、以及 9170 m 行程偏航后 `total_m` 与 `tbar` 前缀精准对齐），同步更新跨偏航总里程断言；`.\BUILD.ps1 -Target HarmonyChecks` 全部 **23 套测试套件 0 失败**通过；
  - **签名构建、独立验签与归档**：`.\BUILD.ps1 -Target Harmony` 成功（12.1 s），产出 [entry-default-signed.hap](harmony/entry/build/default/outputs/default/entry-default-signed.hap)（`137,006,809 B`，SHA-256 `51e433e07f4cb6d59595a6eb3809812f89e878ac8ab3e208c82dddfa36d8eefd`）；`hap-sign-tool.jar verify-app` 独立验签通过（`verify codesign success` + `Digest verify result: true` + `verify-app success`），`module.json` 回读确认 `com.baojifu.amapnavi` `1.3.36`（`1000040`）；归档至 `release/harmony-1.3.36-20261209/amapnavi-harmony-1.3.36-signed.hap`（SHA-256 完全一致）；
  - **手机实机部署（`<PHONE_SERIAL>`）**：`hdc install -r` 覆盖安装成功，`bm dump -n com.baojifu.amapnavi` 回读确认 `versionName: "1.3.36"`、`versionCode: 1000040`（`updateTime: 1796780660816`）。

## 2026-12-08 — 全链路升级导航红绿灯精准路线匹配与提前预判，并强化偏航重算隔离（鸿蒙 1.3.35 + 桥接版 v8.0，接收端 1.5.12 无需改动）
- **根因实证（`liblight.so` ARM64 反汇编 + `@amap/amap_lbs_navi@11.2.1` `modules.pa` 核验）**：
  1. 旧版桥接 `v7.7` 从未调用 `liblight.so` 内置路线接口 `LightHandler.nativeSetRoute(LLPoint[] points, int coordType)`（反汇编实证 `0x34798 → 0x1bd3c` 支持 `2..2000` 点、`coordType=0` 为 `gcj02ll` 并随请求上传至 `tli.mojoxing.com`），因此红绿灯领航只能按巡航直行惯性猜测前方路口；同时 `SharedFilePayload` 只导出 `crossTlis[0]`，丢弃了 `crossTlis[1..3]` 后续路口、`lon_e7/lat_e7` 路口坐标、`lightType` 与 `userPref`。
  2. 旧版鸿蒙 `1.3.34` 仅将单步 `{ lane, man, next_m }` 交给固定 `300m/350m/+120m` 阈值估算，且未利用 `in_angle` 与高德 `AMapNaviStep`/`AMapNaviLink.getTrafficLights()` 拓扑序列，导致距转向灯 >350 m 无法提前预判、中间直行灯与远端转向灯混淆、无灯右转后无法提前预判下一个路口、且临近转弯前容易误匹配旧直行道路口。
- **Android 桥接端 `RedGreenPilot-3.1.0-LocalBridge-v8.0.apk`（`traffic-pilot-bridge/`）升级内容**：
  - 新增 [RouteSyncPayload.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/RouteSyncPayload.java)（严格解析 `Navigation-route.json`，校验 `route_v=1`、`coord 0..2`、`2..2000` 个 GCJ-02 e7 坐标点、上限 `64 KB`）与 [LLPoint.java](traffic-pilot-bridge/compile-stubs/com/xlsyn/light/bean/LLPoint.java) stub；
  - 更新 [PilotDownload.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/PilotDownload.java) 与 [SharedFileExport.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/SharedFileExport.java)：保持双文件单写者无竞争架构——桥接端创建并维护 `Download/Navigation/Navigation-traffic.json`（只由桥接写）与 `Download/Navigation/Navigation-route.json`（由桥接建档/只读，由鸿蒙写）；IO 线程轮询路线文件变化并转发 `LocalBridge.submitRouteSync()`，同时把 `route_sync` 回执写回灯态文件；
  - 更新 [LocalBridge.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/LocalBridge.java)：在桥接 `HandlerThread` 锁内按 `rev` 单次调用 `LightHandler.nativeSetRoute(points, coordType)` 注入高德 GCJ-02 路线；收到 `active=0` 清空指令绝不向原生传空数组（仅标记清空待新路线覆盖）；SDK 重启后自动重放最新有效路线；
  - 更新 [SharedFilePayload.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/SharedFilePayload.java) 与 [SharedFileLease.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/SharedFileLease.java)：升级输出 `"shared_v": 2`，导出当前路口 `lon_e7/lat_e7`、`in_angle`、`light_type`、`user_pref`、最多 3 个后续路口 `nxt[]`（来自 `crossTlis[1..3]`）以及 `route_sync` 回执（`{ rev, pts, ok }`）；原 Android v1 广播载荷 `BridgePayload` 保持 100% 兼容；
  - 更新 [BackgroundSettingsActivity.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/BackgroundSettingsActivity.java)（`3.1.0-v8.0` 路线注入状态显示与可选 SAF 手选路线文件）与 [build_bridge.py](traffic-pilot-bridge/tools/build_bridge.py)（`BRIDGE_REVISION = "v8.0"`）。
- **鸿蒙发送端 `1.3.35`（`versionCode: 1000039`，`harmony/`）升级内容**：
  - 新增 [PilotRouteBinding.ets](harmony/entry/src/main/ets/navi/PilotRouteBinding.ets) 与 [TrafficPilotRouteSync.ets](harmony/entry/src/main/ets/navi/TrafficPilotRouteSync.ets)：持久化 `READ_MODE | WRITE_MODE` 授权绑定 `Navigation-route.json`；`downsampleRouteForSync()` 对前方 8 km 保持 8 m 高精度、远端 80 m 抽稀并控制在 `<= 600` 点 / `<= 60 KB`；采用跨重启单调递增 `rev`（`Math.max(rev + 1, Date.now())`）防止重启后与桥接端旧 `appliedRouteRev` 冲突；全异步串行写入并在锁屏/权限休眠时自动 `reactivate` 重试，绝不阻塞 GNSS 或导航主线程；
  - 更新 [SdkRelay.ets](harmony/entry/src/main/ets/navi/SdkRelay.ets)：
    - 从 `AMapNaviStep` / `AMapNaviLink.getTrafficLights()` / `getCoords()` / `getRoadType()` / `getIconType()`（及 `getLightList()` 兜底）提取整条路线逐路口红绿灯拓扑 `RouteTrafficLightNode[]`（含沿线距离、坐标、进入航向角、前瞻 50 m 几何转向与步骤转向），并在 `getPilotDirectionHint()` 中实时投影前方 1600 m 内最多 6 个 `upcomingLights[]`；
    - **重点强化偏航重算隔离**：完整保留 `1.3.34` 的系统 GNSS 喂点（`setExtraGPSData`）与两阶段偏航强力重算（Stage 1 `reCalculateRoute` → Stage 2 `triggerHardReplan`）；一旦进入 3 s 偏航、原生 `onReCalculateRouteForYaw`、Stage 1 或 Stage 2 重算，立刻清空 `routeLightNodes = []`、回退巡航匹配并向 `Navigation-route.json` 写入 `active: 0`；重算期间忽略未变化的 `select_route`/`update_path` 绝不回写旧路线；新路线下发（`hard_replan` / `reroute_ok`）或回到原路线（`back_on_route`）后毫秒级重建新路线红绿灯拓扑并立刻下发新折线；模拟导航严禁向桥接端写入仿真路线；
  - 更新 [TrafficPilotLocalClient.ets](harmony/entry/src/main/ets/navi/TrafficPilotLocalClient.ets) 与 [TrafficPilotSharedFile.ets](harmony/entry/src/main/ets/navi/TrafficPilotSharedFile.ets)：兼容 `shared_v: 1`（维持无坐标契约）与 `shared_v: 2`（多路口坐标、`light_type`、`user_pref`、`nxt[0..2]`、`route_sync` 回执）；实现**空间坐标（`<= 65 m` + 航向差 `<= 48°`）与沿线距离+航向角双重匹配**，实现 500 m+ 无中间灯路口精准提前预判转向灯、中间直行灯不被远端转向覆盖、无灯右转自动穿透预判 `nxt[0]` 下个受控路口、临近转向后未匹配旧直行路口自动抑制（`off_route_skip`）；保留原 `PilotMatch` 10 字段日志兼容并新增 `PilotRouteMatch` 空间匹配日志；
  - 更新 [Index.ets](harmony/entry/src/main/ets/pages/Index.ets)（红绿灯页新增路线同步文件绑定按钮、同步状态与桥接回执实时展示）与 [app.json5](harmony/AppScope/app.json5)（升级至 `1.3.35` / `versionCode: 1000039`）。
- **验证、归档与真机部署**（接收端 `1.5.12-hud-175` 无需改动）：
  - **Android 桥接回归与构建**：`tests/run_host_tests.py`（**451 项断言 / 11 组向量**）与 `tests/run_background_tests.py`（**26 项断言 / 5 项安全检查**）全部通过；`.\BUILD.ps1 -Target Bridge` 15 项打包校验全部通过，产出 [RedGreenPilot-3.1.0-LocalBridge-v8.0.apk](traffic-pilot-bridge/dist/RedGreenPilot-3.1.0-LocalBridge-v8.0.apk)（`5,389,811 B`，SHA-256 `4184ad7bfc8acb39ac6532d9bb67abb19ef90c55aac9c5c4fe914ff96a9542bb`，签名指纹 `e6f5d32055fb4a96ba09cdfc16b8a53a445e80d5cd457e59f9d42bbce9f7e2e7`，850 项原包资源零篡改）；
  - **鸿蒙全量回归**：新增 [test_harmony_1335_route_light_sync.cjs](tools/test_harmony_1335_route_light_sync.cjs)（覆盖 25 km 抽稀编码与跨重启单调 `rev`、写权限重激活重试、`shared_v: 2` 与 `shared_v: 1` 兼容、520 m 提前预判左转、120 m 中间直行保护、无灯右转穿透预判 `nxt[0]`、`off_route_skip` 抑制、以及 `SdkRelay` 偏航 3 s 清空 → 回线恢复 → Stage 1/Stage 2 硬重算隔离旧路线 → 新路线立刻重建并精准匹配 + 模拟导航隔离），`.\BUILD.ps1 -Target HarmonyChecks` 全部 **22 套测试套件 0 失败**通过；
  - **签名构建、独立验签与归档**：`.\BUILD.ps1 -Target Harmony` 成功（21.3 s），产出 [entry-default-signed.hap](harmony/entry/build/default/outputs/default/entry-default-signed.hap)（`137,000,802 B`，SHA-256 `6f6341ce2cefcbb8d27e7a31428f232a958f5605bf483ae3a429f6eed6f50ee4`）；`hap-sign-tool.jar verify-app` 独立验签通过（`verify codesign success` + `Digest verify result: true` + `verify-app success`），`module.json` 回读确认 `com.baojifu.amapnavi` `1.3.35`（`1000039`）；双端产物统一归档至 `release/harmony-1.3.35-bridge-v8.0-20261208/`（HAP 与 APK 的 SHA-256 均已核对完全一致）；
  - **手机实机部署（`<PHONE_SERIAL>`）**：`hdc install -r` 覆盖安装鸿蒙 `1.3.35` 成功，`bm dump -n com.baojifu.amapnavi` 回读确认 `versionName: "1.3.35"`、`versionCode: 1000039`（`updateTime: 1796693894347`）；桥接版 `v8.0` APK 已交付路径供在卓易通中覆盖安装。

## 2026-12-08 — 根治实车导航偏航后不重新规划与卡死（鸿蒙 1.3.34，桥接版 v7.7 与接收端 1.5.12 无需改动）
- **实车路测与 SDK 字节码根因实证**（`2026-12-08 06:46–07:20` 手机 `PID 14933` 13 份 `hilog` + `@amap/amap_lbs_navi@11.2.1` `modules.pa` 与 `@amap/amap_lbs_location@11.2.1` `loc_modules.pa` 反汇编）：
  - 实测 `06:52:47–06:56:58`（卡死 4 分 11 秒，`next_m=44`、`distance_changes=212` 冻结）及 `06:57:49–07:20:13`（卡死 22 分 24 秒，其中连续行驶 8 分钟以上、`next_m=0`、`distance_changes=258` 纹丝不动）期间，高德 `positions` 仍保持 10 Hz、系统 `CruiseGps` 保持 1 Hz 无断流，但高德未触发偏航重算，`yaw_watchdog_recalc` 也**一次未触发**。
  1. **根因 1：高德鸿蒙 SDK 11.2.1 内置定位 `InternalLocation` 用手机罗盘强行覆盖 GPS 航向并关闭后台定位选项**：
     - 反汇编证实 `InternalLocation` 构造硬编码 `allowsBackgroundLocationUpdates: false`、`priority: FIRST_FIX`，且在 `onLocationChanged` 中把定位点的 `bearing` 与 `direction` 直接改写为 `SensorManager.getCurrentAngle()`（手机罗盘朝向，而非卫星真实行驶航向）。切后台或放口袋/中控后罗盘航向失真，导致底层 C++ 定位/偏航引擎（`posEngine` / `OnlineYawControl`）持续抑制偏航并卡死在旧路线上。
  2. **根因 2：偏航看门狗存在「贴路坐标自循环」盲区**：
     - `SinkGuideObserver` 回调给 `onLocationChange` 的 `AMapNaviLocation.coord` 实为高德地图匹配贴路后的 `MatchInfos[0].stPos`，而非原始卫星位置；且旧 `handleLocation` 还将 `checkOffRoute()` 置于 `locationType !== 0` 门控之后。当高德引擎卡死把坐标锁在旧路线上时，看门狗测得偏航距离始终接近 0 米，导致兜底重算完全失效。
  3. **根因 3：缺少两阶段强力重算恢复，且多路线模式放大抑制概率**：
     - 旧看门狗仅在 `reCalculateRoute` 同步返回 `false` 时才回退 `calculateDriveRouteForPoi`，一旦 C++ 接收请求却静默丢弃，`reroutingInFlight` 会一直锁死；同时 `setMultipleRouteNaviMode(true)` 保留隐藏备选路线，容易触发 `OnlineYawControl` `isAtLeastOnOnePath()` 抑制重算。
- **鸿蒙发送端 `1.3.34`（`versionCode: 1000038`，`harmony/`）修复内容**：
  - [NativeCruiseLocation.ets](harmony/entry/src/main/ets/navi/NativeCruiseLocation.ets)：导出 `CruiseGpsFix` 并在 `start(onSpeed, onFix?)` 回调完整未贴路卫星坐标（WGS-84）、速度（m/s）与真实 GPS 行驶航向 `direction`。
  - [SdkRelay.ets](harmony/entry/src/main/ets/navi/SdkRelay.ets)：
    - 新增 `updateSystemGnss(fix)`：真实导航模式下开启 `setIsUseExtraGPSData(true)` 并通过 `setExtraGPSData(1, amapLoc)`（`type=1` WGS-84、`provider='gps'`、`speed=speedMps`）向高德引擎持续喂入**真实卫星坐标与真实行驶航向**（停车 `< 1 m/s` 时保持最后有效行驶航向，彻底绕开 `InternalLocation` 罗盘篡改与后台限制）；若系统 GNSS 静默超过 8 秒（如进隧道）或退出导航则自动退回 `setIsUseExtraGPSData(false)`（巡航与模拟导航绝不启用）；
    - 将系统 GNSS 经 `CoordinateConverter` 转成未贴路真实 GCJ-02 坐标独立驱动 `checkOffRoute(..., 'gnss')`（`gnss` 优先级不被 `sdk` 节流吞掉；收紧阈值至 100 m / 6 s / 移动 70 m，且 `>= 140 m` 远偏航即使剩余里程微跳也触发，3 s 即回退红绿灯方向提示，新增节流 `off_route_probe` 诊断日志）；
    - 实现**双阶段偏航强力重算**：阶段 1 调用 `reCalculateRoute(strategy)` 并挂 6 秒超时（原生 `onReCalculateRouteForYaw` 挂 8 秒防静默卡死；过滤仅携旧路线的提前 `select_route`/`update_path` 防止误清重算态）→ 若拒单、失败或 6 秒无新路线返回，自动升级**阶段 2 强力重规划（`triggerHardReplan`）**：在不退出导航会话、不向 HUD 发送结束包的前提下执行 `stopNavi()` + `calculateDriveRouteForPoi(liveGcjOrigin, dest)`，成功后切新路线并 `startNavi(GPS)` 完整重载路况/电子眼/红绿灯；若阶段 2 失败或 12 秒超时则 `recoverFromFailedHardReplan()` 恢复 `startNavi(GPS)` 供下个冷却周期继续重试；
    - 导航启动改用单路线模式 `setMultipleRouteNaviMode(false)`，避免隐藏备选路线抑制偏航检测。
  - [Index.ets](harmony/entry/src/main/ets/pages/Index.ets)：将 `NativeCruiseLocation` 实时 `CruiseGpsFix` 接入 `SdkRelay.updateSystemGnss(fix)`。
  - [app.json5](harmony/AppScope/app.json5)：升级至 `1.3.34`（`versionCode: 1000038`）。
- **验证、归档与真机部署**（桥接端 `v7.7` 与 1.75″ 接收端 `1.5.12-hud-175` 均无需改动）：
  - **主机全量回归**：新增 [test_harmony_1334_yaw_recovery.cjs](tools/test_harmony_1334_yaw_recovery.cjs)（覆盖 `CruiseGpsFix` 输出、`setIsUseExtraGPSData`/`setExtraGPSData(1, ...)` 真实航向喂点与停车保航向及隧道静默回退、100% 复现 2026-12-08 贴路冻结触发阶段 1 → 忽略旧路 `update_path` → 自动升级阶段 2 硬重规划且不断导航、阶段 2 12 s 超时恢复、原生偏航 8 s 静默升级与 `>= 140 m` 远偏航触发），同步更新 [test_harmony_reroute_and_light.cjs](tools/test_harmony_reroute_and_light.cjs)；`.\BUILD.ps1 -Target HarmonyChecks` 全部 **21 套测试套件 0 失败**通过；
  - **签名构建、独立验签与归档**：`.\BUILD.ps1 -Target Harmony` 成功（16.6 s），产出 [entry-default-signed.hap](harmony/entry/build/default/outputs/default/entry-default-signed.hap)（`136,857,928 B`，SHA-256 `7931147e7399e5d44af2d64fde00a8c0e1310ecdb56959a4bba9bc21de73f9d3`）；`hap-sign-tool.jar verify-app` 独立验签通过（`verify codesign success` + `Digest verify result: true` + `verify-app success`），`module.json` 回读确认 `com.baojifu.amapnavi` `1.3.34`（`1000038`）；归档至 `release/harmony-1.3.34-20261208/amapnavi-harmony-1.3.34-signed.hap`（SHA-256 完全一致）；
  - **手机实机部署（`<PHONE_SERIAL>`）**：`hdc install -r` 覆盖安装成功，`bm dump -n com.baojifu.amapnavi` 回读确认 `versionName: "1.3.34"`、`versionCode: 1000038`（`updateTime: 1796687362378`）。

## 2026-12-07 — 根治导航画面无故卡死、全程路况条不显示、高速误显限速 40 与红灯等待方向跳变（鸿蒙 1.3.33，桥接版 v7.7 与接收端 1.5.12 无需改动）
- **实车路测与精确帧字节实证**（`2026-12-07 16:21–17:36` 74 分钟 / 43.8 km 高速+城区路测手机 `hilog`、`PilotMatch` 与 `@amap/amap_lbs_navi@11.2.1` `modules.pa`）：
  1. **导航画面经常无故卡住不动 + 顶部进度条全程路况颜色基本不显示（同一主根因：`enforceFrameBudget()` 500 字节预算过严）**：
     - 实测真实导航 + 巡航混合 JSON 帧在 `NaviState.buildSnapshot()` 叠加浮点速度（如 `63.70000076293945`）、24 段 `tbar` 与全部 `cr_*`/`tl_*` 字段后，即使 0 车道无电子眼时 `L1` 仍达 **`523 B > 500 B`**，触发 `L1b` 剥离整条 `tbar`，导致全程路况条颜色几乎全军覆没；
     - 一旦路口含 3–6 条车道或叠加电子眼，即使剥离 `tbar` 后仍达 **`504–543 B > 500 B`**，触发 `L2` 把整帧导航状态直接降级成 `{"v":2,"status":"cruise_only",...}` 心跳包；而 1.75″/1.85″ 接收端收到 `heartbeat` 直接跳过不刷新 `g_nav`，造成 HUD 画面瞬间卡死不动（BLE 全程 0 断链）；
     - 同时 `SdkRelay.init()` 未显式调用 `setTrafficStatusUpdateEnabled(true)`（`nativeSetTMCEnable(1)`）开启实时路况更新；此外实车 14 次停等/缓行期间（最长 59.9 s）高德 SDK 暂停 `onNaviInfoUpdate`（同期系统 GPS 1 Hz 全程无断流），需补齐低速保活与真实车速回退。
  2. **高速/快速路上经常误显示限速 `40 km/h`**：
     - 导航限速优先级为「高德当前路段限速 → 红绿灯领航当前路口限速 → 无数据小路兜底 `40`」。高速上无红绿灯路口（`PilotFile` 持续 `NO_USABLE_CROSS`），一旦高德路段限速回调清空或未持续推送，旧逻辑未区分道路等级、路名与当前车速直接套用小路 `40`。
  3. **导航联动红绿灯在红灯停等时方向来回跳变（`17:32:39–17:34:03` 实测 10 次 `sel_dir: 1 ↔ 2`）**：
     - 停车等左转红灯超过 5 秒后高德暂停 `onNaviInfoUpdate`，触发原 `GUIDANCE_HINT_STALE_MS = 5000 ms` 超时，把导航提示临时切回直行，高德偶发一帧又切回左转；此外早于路口 >350 m 的提前车道提示在 `crossDistM < 0` 时缺少直行门控。
- **鸿蒙发送端 `1.3.33`（`versionCode: 1000037`，`harmony/`）修复内容**：
  - [NaviState.ets](harmony/entry/src/main/ets/model/NaviState.ets)：
    - 对车速 `spd` 统一保留 1 位小数（消除 16 位浮点噪声），新增 `pruneDefaultNavFields()` 在不破坏任何接收端语义的前提下，当帧长超 500 B 时仅省略与 ESP32 默认值完全一致的零值/缺省字段（`arrived=0`、`arrival_event=0`、`spd_limit=-1`、`spd_limit_d=-1`、`lights=-1`、`lane_cur=-1`、`cam_n=0&cam_d=-1`、空车道数组与与 `lane_arrow.length` 相等的 `lane_n`），重构预算阶梯为 `L0 → L1 → L1a（省默认值）→ L1b（省非终态 ts）→ L1c（仅极端超限时省 tbar）→ L2`；实测即便 **6 车道两位数箭头 + 电子眼 + 24 段 `tbar` + 全量 `cr_*`/`tl_*`** 帧长也稳定控制在 `<= 500 B`，完整保留 `nav_active=1`、`tbar` 与全部车道，彻底消除误降级卡死与路况丢失；
    - 导出纯函数高速/主干道与小路兜底判定工具：`isHighSpeedRoad()`、`isRampOrExitRoadType()`、`shouldApplySmallRoadDefaultLimit()`。
  - [SdkRelay.ets](harmony/entry/src/main/ets/navi/SdkRelay.ets)：
    - 初始化时开启实时路况 `setTrafficStatusUpdateEnabled(true)`；`extractPathTraffic()` 在 `path.getTrafficStatuses()` 为空时自动回退调用 `navi.getTrafficStatuses(0, allLength)`；按正确顺序刷新路线路况分段并记录 `traffic_segs` / `tbar_len`；
    - 实时提取当前路段元数据 `RoadLimitContext`（`roadName` / `AMapNaviLink.getRoadClass()` / `getRoadType()`）供限速策略精确识别高速、快速路、国道/省道、城市主干道与匝道；
    - 新增 `updateFallbackSpeed()` 与 `refreshNavigationKeepalive()`：高德导航暂停推送期间每 2 秒发送一次真实导航保活帧（仅刷新当前真实 GPS 车速，绝不伪造转向距离，偏航/重算/停航期间静默）；
    - `getPilotDirectionHint(fallbackSpeedKmh)` 在车辆已知低速/停车状态（`0 <= speed < 8 km/h`）时将引导过期窗口从 5 秒放宽至 120 秒（`STATIONARY_GUIDANCE_HINT_STALE_MS`），彻底消除红灯停等期间方向反复跳变；新增 `speed_limit` 变更诊断日志。
  - [TrafficPilotLocalClient.ets](harmony/entry/src/main/ets/navi/TrafficPilotLocalClient.ets)：`resolveAutoPilotDirection()` 补充 `crossDistM < 0 && nextM > 350` 远端转向直行保护。
  - [Index.ets](harmony/entry/src/main/ets/pages/Index.ets)：
    - 高速/快速路非匝道同路名下，当高德临时断推限速时保持最近真实限速（`lastRealLimitKph >= 60`，切路/进匝道/停航立即清空）；
    - 无标小路默认 `40 km/h` 严格受 `shouldApplySmallRoadDefaultLimit()` 门控：高速/快速路/国道/省道/主干道、路名含高速/快速/高架/环线/国道/省道、实测车速 `> 52 km/h`，或刚离开 `≥ 80 km/h` 道路 60 秒内车速仍 `≥ 50 km/h` 时一律不落入 `40`，真正驶入低速无标小路仍保持 `40 km/h`；
    - 实时接入 `currentLiveSpeedKmh()` 驱动导航保活与红灯停等方向稳态。
  - [app.json5](harmony/AppScope/app.json5)：升级至 `1.3.33`（`versionCode: 1000037`）。
- **验证、归档与真机部署**（桥接端 `v7.7` 与 1.75″ 接收端 `1.5.12-hud-175` 均无需改动）：
  - **主机全量回归**：新增 [test_harmony_1333_roadtest_fixes.cjs](tools/test_harmony_1333_roadtest_fixes.cjs)（实测帧字节预算保留 `tbar`/6 车道不降级 `L2`、高速/快速路防误显 `40` + 同高速限速保持 + 真小路仍显 `40`、停车 60s 红灯方向不跳变、`setTrafficStatusUpdateEnabled` 与 `getTrafficStatuses` 回退、停等 2s 导航保活与 GPS 速度刷新），`.\BUILD.ps1 -Target HarmonyChecks` 全部 **20 套测试套件 0 失败**通过；
  - **签名构建、独立验签与归档**：`.\BUILD.ps1 -Target Harmony` 成功（16.5 s），产出 [entry-default-signed.hap](harmony/entry/build/default/outputs/default/entry-default-signed.hap)（`136,829,155 B`，SHA-256 `72b3d7f5f90b99e2a93cf851d6b29a1330bf83c7b9a3a67f1a930f4aeba4beb0`）；`hap-sign-tool.jar verify-app` 独立验签通过（`verify codesign success` + `Digest verify result: true` + `verify-app success`），`module.json` 回读确认 `com.baojifu.amapnavi` `1.3.33`（`1000037`）；归档至 `release/harmony-1.3.33-20261207/amapnavi-harmony-1.3.33-signed.hap`（SHA-256 完全一致）；
  - **手机实机部署（`<PHONE_SERIAL>`）**：`hdc install -r` 覆盖安装成功，`bm dump -n com.baojifu.amapnavi` 回读确认 `versionName: "1.3.33"`、`versionCode: 1000037`（`updateTime: 1796639198478`）。

## 2026-12-07 — 修复导航换路不偏航重算与导航模式红绿灯误隐（鸿蒙 1.3.32，桥接版 v7.7 与接收端 1.5.12 无需改动）
- **实车路测与 SDK 字节码根因定位**（`2026-12-07 06:40–07:49` 15 份手机 `hilog` + `@amap/amap_lbs_navi@11.2.1` `modules.abc` 反汇编）：
  1. **换路不切换、不播报偏航、不触发重算（`06:54:52–07:00:16` 连续 5 分 24 秒冻结）**：
     - 路测中偏离原路线后，GPS 仍以 10 Hz 持续写入（`positions: 1958 → 4895`），但 `mRouteRemainDis` 整整 5 分 24 秒纹丝不动（`distance_changes` 卡死在 `193`）、`NETSTACK` 零重算请求、高德语音零“已偏航/重新规划路线”播报，直到重新驶回原路线才恢复；
     - 反汇编 `@amap/amap_lbs_navi@11.2.1` 实证：此前采用 `independentCalculateRoute` + `startNaviWithPath`，其内部实现跳过了 `AMapNaviCore.f133.setNaviType(GPS)`（导致 `Ae8Control.mNaviType` 永远停在 `NaviType.NONE`）、`AMapNaviCore.h133.startNavi()` 与 `AMapNavi.c66 = true`（`isNaviStarted()` 恒为 `false`），而高德官方组件 `AMapRoutePlanComponent` 全部使用 `calculateDriveRouteForPoi` → `getNaviPaths()` → `selectRouteId(routeId)` → `startNavi(NaviType.GPS)`；
     - 此外 `SdkListener` 缺失 `onUpdateNaviPath`、`onSelectRouteId`、`onReCalculateRouteForYaw`、`onReCalculateRouteForTrafficJam`、`onReCalculateRoute`、`onCalculateRouteFailure/ForResult`、`onSuggestChangePath` 回调，且 `handleRecalculatedPath()` 未重载电子眼/红绿灯坐标，也未清理旧路线残留车道与转向提示。
  2. **导航模式红绿灯长时间不显示（含手机首页卡片无读秒，而巡航模式正常）**：
     - `com.mojoxing.light`（桥接 `v7.7`）全程 1 Hz 稳定发布（`pubs: 1456 → 4464`，无冻结），但导航自动方向匹配存在 4 处误隐链路：① `maneuverToPilotDirection()` 将高德 `RIGHT_FRONT`（`IconType=5`，靠右行驶/主辅路/匝道分岔）误判为右转 `3`，导致无专用右转箭头灯的路口在 `selectPhase()` 返回空值，手机首页卡片与 ESP32 同步隐灯；② 高德 SDK 漏发或延迟 `hideLaneInfo()` 时，`lanePilotDir` 跨路段残留为上一路口右转 `3`，在新直行路段持续隐灯；③ 叠加问题 1 偏航 5 分 24 秒期间，冻结的旧转向/旧车道持续按偏航前方向过滤新道路路口；④ `PilotFile` 日志缺少相位匹配明细，不利于现场区分“无相位纯限速”与“方向被过滤”。
- **鸿蒙发送端 `1.3.32`（`versionCode: 1000036`，`harmony/`）修复内容**：
  - [SdkRelay.ets](harmony/entry/src/main/ets/navi/SdkRelay.ets)：
    - **切换至高德官方主引擎算路与启航链路**：预规划与直启导航统一优先调用 `calculateDriveRouteForPoi` → `onCalculateRouteSuccess` + `getNaviPaths()`（提取真实 `routeId` 候选）→ `selectRouteId(routeId)` → `setMultipleRouteNaviMode(true)` → `startNavi(NaviType.GPS/EMULATOR)`（仅对未提供该接口的旧测试桩保留 `independentCalculateRoute` 兼容回退），并关闭 SDK 内置算路错误弹窗（`setShowCalculateRouteErrorDialog(false)`）；预规划切入导航时不误调 `stopNavi()` 以保护刚算好的主引擎路线，同时新增 `activeRouteOwned` 标记确保限速与启航回调在无 `activeGroup` 时正常工作；
    - **补齐全部偏航重算与多路线切换回调**：`SdkListener` 接入 `onUpdateNaviPath`、`onSelectRouteId`、`onReCalculateRouteForYaw`、`onReCalculateRouteForTrafficJam`、`onReCalculateRoute`、`onCalculateRouteFailure`、`onCalculateRouteFailureForResult`、`onSuggestChangePath`；`handleRecalculatedPath()` 重载地图路线、路况分段、`tbar`、`total_m`、电子眼与红绿灯坐标，并同步清空旧路线限速、电子眼、残留车道与转向提示；导航中临时重算失败绝不中断导航；
    - **新增实车偏航双保险看门狗**：真实 GPS 导航下按 ≤1 Hz 计算车辆到当前路线折线的垂直距离（`pointToPolylineMeters()`）；偏离路线 ≥120 m 达 4 秒或行驶 ≥60 m 即刻将红绿灯方向提示降级为巡航直行模式避免旧转向误隐；若偏离 ≥120 m 持续 ≥10 秒、实驶 ≥100 m 且 `mRouteRemainDis` 冻结且距上次重算 ≥20 秒，自动调用 `reCalculateRoute(strategy)`（被拒时兜底用当前位置调用 `calculateDriveRouteForPoi` 重新算路），静止或在线行驶绝不误触发；
    - **修复导航红绿灯方向误判与跨路段残留**：`maneuverToPilotDirection()` 将 `RIGHT_FRONT(5)` 与 `LEFT_FRONT(4)` 归入直行/主行灯 `2`（不再映射为右转 `3`），保留真右转 `3/7` 为 `3`；`pushNaviInfo()` 监测 `mCurSegIndex` 推进（或过路口距离跳变）时自动清理漏发 `hideLaneInfo()` 导致的过期车道；导航引导超 5 秒未更新或重算/偏航期间自动回退巡航匹配模式。
  - [TrafficPilotLocalClient.ets](harmony/entry/src/main/ets/navi/TrafficPilotLocalClient.ets)：当目标方向 `3` 仅来自靠右边缘车道提示而下一动作为直行/靠右（`maneuverDirection === 2`）且路口无专用右转箭头灯时，自动回退直行/圆盘灯 `dir=2`（真右转无右转箭头仍不误报直行红灯）；新增纯数字相位摘要 `describeLivePhases()`。
  - [TrafficPilotSharedFile.ets](harmony/entry/src/main/ets/navi/TrafficPilotSharedFile.ets)：在保持原 `PilotFile` 6 参数日志契约不变的前提下，新增低频纯数字 `PilotMatch` 诊断日志（记录 `dir_mode / nav / lane / man / next_m / phases / sel_dir / sel_st / sel_s / lim`，不含坐标或敏感文本）。
  - [Index.ets](harmony/entry/src/main/ets/pages/Index.ets)：实时巡航/导航定时器在 BLE 短暂重连期间也继续唤醒 `pilotFile.nudgeIfIdle()`，保障手机首页红绿灯卡片读秒持续刷新。
  - [app.json5](harmony/AppScope/app.json5)：升级至 `1.3.32`（`versionCode: 1000036`）。
- **验证、归档与真机部署**（桥接端 `v7.7` 与 1.75″ 接收端 `1.5.12-hud-175` 均无需改动）：
  - **新增并全量执行主机回归测试**：新增 [test_harmony_reroute_and_light.cjs](tools/test_harmony_reroute_and_light.cjs)（完整覆盖官方 `calculateDriveRouteForPoi`→`getNaviPaths`→`selectRouteId`→`startNavi` 全链路、偏航/多路线切换回调、精准复现 `2026-12-07 06:54:52` 冻结偏航看门狗、`RIGHT_FRONT/LEFT_FRONT` 直行映射、跨路段清理残留车道、超时回退与 `PilotMatch` 诊断），`.\BUILD.ps1 -Target HarmonyChecks` 全部 **19 套测试套件、151 项测试 0 失败**通过；
  - **签名构建、独立验签与归档**：`.\BUILD.ps1 -Target Harmony` 成功（16.8 s），产出 [entry-default-signed.hap](harmony/entry/build/default/outputs/default/entry-default-signed.hap)（`136,799,496 B`，SHA-256 `18d05680786f23439bbf40f6fd0acd365018b9dc497681506337190add4883af`）；`hap-sign-tool.jar verify-app` 验签通过（`verify codesign success` + `Digest verify result: true` + `verify-app success`），`module.json` 回读确认 `com.baojifu.amapnavi` `1.3.32`（`1000036`）；归档至 `release/harmony-1.3.32-20261207/amapnavi-harmony-1.3.32-signed.hap`（SHA-256 完全一致）；
  - **手机实机部署（`<PHONE_SERIAL>`）**：`hdc install -r` 覆盖安装成功，`bm dump -n com.baojifu.amapnavi` 回读确认 `versionName: "1.3.32"`、`versionCode: 1000036`（`updateTime: 1796602743483`）。

## 2026-12-06 — 修复长红灯反复过期断灯与卓易通容器冻结提示（鸿蒙 1.3.31 + 桥接版 3.1.0-LocalBridge-v7.7，接收端无需改动）
- **实车日志根因定位**（`2026-12-06 12:39–17:33` 54 份手机 `hilog`、1,264 条 `PilotFile` 采样）：
  1. **系统级卓易通容器冻结（`rgm_manager` / `isulad FROZEN`）**：鸿蒙电源调度未将卓易通容器内 `com.mojoxing.light`（`uid=10574`）识别为原生 `ContinuousTask`（`can not found freeze unit. uid: 10574`），息屏且车辆静止时最快 11 秒冻结整个容器，全天捕获 7 段停写（最长 67 分钟及 `17:24:08→17:33:07` 连续停写 8 分 59 秒），而鸿蒙主界面红绿灯卡片此前仅显示灰色“暂无有效灯态”，用户无法感知容器已停写；
  2. **长红灯等待期间续租余量不足与 90s 上限偏短**：第 2 趟路测 `17:02:50–17:05:10` 停车等待 140 秒长红灯期间（容器未冻结、BLE 未断），`17:03:11–17:04:38` 发生 4 次 `SAME_SOURCE_EXPIRED` 与 2 次 `FRESH` 边缘误判 `EXPIRED`（`17:03:38.791 lag=993ms`、`17:04:28.561 lag=987ms`）：`RENEW_INTERVAL_MS = 3000L` 距 `5000ms` 过期线余量过小，遇到 1 Hz 定时器轻微提前或相位临界时 `ageAtPublish` 推高至 `~4000ms`，叠加 `~990ms` 跨容器读取延迟即触发 `EXPIRED`；且原 `90s` 批次续租上限短于国内常见 120–150 秒长红灯。
- **双端联动修复**：
  - **桥接版红绿灯领航 `3.1.0-LocalBridge-v7.7`（`traffic-pilot-bridge/`）**：
    - [SharedFileLease.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/SharedFileLease.java)：将 `RENEW_INTERVAL_MS` 从 `3000L` 降至 `1900L`（确保 1 Hz 写入每 2 秒稳定续租，`ageAtPublish` 维持 `0–1.05s`，距 `5000ms` 过期线留出 >3 秒余量），将 `MAX_LIVE_BATCH_MS` 从 `90000L` 提升至 `180000L`（覆盖 2–3 分钟长红灯，仍严格校验 `hasLiveContent` 且对卡死 SDK 保持 180 秒硬上限）；
    - [LocalBridge.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/LocalBridge.java)：单次 tick 统一采集 `wall = System.currentTimeMillis()`，消除同一观测下 `BridgePayload` 与 `SharedFileExport` 的微小时钟差；
    - [BackgroundSettingsActivity.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/BackgroundSettingsActivity.java) / [build_bridge.py](traffic-pilot-bridge/tools/build_bridge.py)：版本升级至 `3.1.0-v7.7`，后台设置说明补充鸿蒙卓易通「手动管理/允许后台活动」防冻结指引。
  - **鸿蒙发送端 `1.3.31`（`versionCode: 1000035`，`harmony/`）**：
    - [TrafficPilotLocalClient.ets](harmony/entry/src/main/ets/navi/TrafficPilotLocalClient.ets)：同步将 `MAX_LIVE_CONTINUATION_MS` 提升至 `180000`（3 分钟）、`RECENT_GENERATIONS` 提升至 `128`（覆盖 180 秒内每 2 秒续租的全部代数，避免环绕重放）；
    - [TrafficPilotSharedFile.ets](harmony/entry/src/main/ets/navi/TrafficPilotSharedFile.ets)：新增只读状态查询 `isWriterStalled(wallNowMs)` 与 `writerStallSeconds(wallNowMs)`（保持 `PilotFile` 日志协议与 5s/10s 安全阈值不变）；
    - [Index.ets](harmony/entry/src/main/ets/pages/Index.ets)：主导航红绿灯卡片实时响应写入停滞状态，容器停写 ≥10 秒时立即在首页显示琥珀色提醒「领航已停止写入 · 点此检查/唤醒」（`#F6C65A`），恢复写入即刻自动消除；桥接页同步琥珀色高亮停写警告并补充「卓易通允许后台活动」保活说明（不自动后台抢屏，彻底杜绝闪屏复发）；
    - [app.json5](harmony/AppScope/app.json5)：升级为 `1.3.31`（`versionCode: 1000035`）。
- **验证、归档与真机部署**（1.75″ 接收端 `1.5.12-hud-175` 无需改动）：
  - **桥接端主机测试与独立验包**：`run_host_tests.py`（433 断言 / 11 向量）、`run_background_tests.py`（26 主机断言 + 5 源码安全检查）、`run_loopback_tests.py`（17 TCP 回环断言）全部通过（覆盖 180 秒 `-40ms` 抖动续租 `ageAtPublish <= 1100ms` 与 180 秒卡死上限回收）；`build_bridge.py` 全部 15 个构建与校验阶段通过（`unchanged_entry_count = 850`，同一签名证书 `e6f5d32055fb4a96ba09cdfc16b8a53a445e80d5cd457e59f9d42bbce9f7e2e7` 支持原地覆盖升级），产出 [RedGreenPilot-3.1.0-LocalBridge-v7.7.apk](traffic-pilot-bridge/dist/RedGreenPilot-3.1.0-LocalBridge-v7.7.apk)（`5,381,619 B`，SHA-256 `51c994298361fcc394f8c138eb1ad0a850e0a7c7d161123cc78f91b5f6548480`）；
  - **鸿蒙端主机回归与独立验签**：`.\BUILD.ps1 -Target HarmonyChecks` 全部 18 套测试套件、147 项测试 0 失败通过（含 [test_harmony_shared_markers.cjs](tools/test_harmony_shared_markers.cjs) 2 秒续租 + `995ms` 读取延迟 179 秒持续 `VALID`、180 秒卡死回收与 `isWriterStalled` 断言，以及 [test_harmony_navigation_light.cjs](tools/test_harmony_navigation_light.cjs) 主卡片停写琥珀提醒与恢复消除用例）；`.\BUILD.ps1 -Target Harmony` 成功（22.9 s），产出 [entry-default-signed.hap](harmony/entry/build/default/outputs/default/entry-default-signed.hap)（`136,742,755 B`，SHA-256 `a3435c0ea5220d43360adc7d34967a8336fc26edc2d4c29c41d92e6d08f7bd67`），`hap-sign-tool.jar verify-app` 验签通过，`module.json` 回读确认 `com.baojifu.amapnavi` `1.3.31`（`1000035`）；
  - **归档目录**：`release/harmony-1.3.31-bridge-3.1.0-v7.7-20261206/`（含 `amapnavi-harmony-1.3.31-signed.hap`、`RedGreenPilot-3.1.0-LocalBridge-v7.7.apk`、`build-report-3.1.0-v7.7.json`）；
  - **手机实机部署（`<PHONE_SERIAL>`）**：
    - `hdc install -r` 安装 `Navigation 1.3.31` 成功，`bm dump -n com.baojifu.amapnavi` 回读确认 `versionName: "1.3.31"`、`versionCode: 1000035`（`updateTime: 1796550606743`）；
    - `hdc file send` 推送桥接 APK 至 `/storage/media/100/local/files/Docs/Download/RedGreenPilot-3.1.0-LocalBridge-v7.7.apk`，手机端 `sha256sum` 校验与本地完全一致（`51c994298361fcc394f8c138eb1ad0a850e0a7c7d161123cc78f91b5f6548480`）。

## 2026-12-06 — 红绿灯自动精准匹配导航车道/行驶方向 + 无数据小路默认限速 40 km/h（鸿蒙 1.3.30，桥接端 v7.6 与接收端 1.5.12 无需改动）
- **需求与实车体验改进**：
  1. **红绿灯精准匹配车道与行驶方向（默认“自动匹配”，保留手动覆盖）**：
     - [SdkRelay.ets](harmony/entry/src/main/ets/navi/SdkRelay.ets)：新增 `maneuverToPilotDirection()`、`resolveLanePilotDirection()`、`getPilotDirectionHint()` 与 `setPilotDirectionHintListener()`，在真实导航模式下实时提取高德推荐车道（`frontLane` 多车道交集 + 转向动作消歧）与下一转向动作/剩余距离（`mIcon` / `mSegRemainDis`），车道或转向变化时毫秒级触发红绿灯重选；
     - [TrafficPilotLocalClient.ets](harmony/entry/src/main/ets/navi/TrafficPilotLocalClient.ets) / [TrafficPilotSharedFile.ets](harmony/entry/src/main/ets/navi/TrafficPilotSharedFile.ets)：保存路口距离 `cross.dist_m`，新增 `resolveAutoPilotDirection()` 与自动模式相位匹配（导航模式优先按推荐车道 + 转向距离门控，避免前方 `>120~180 m` 的远端转向提前切错当前直行路口；支持国内圆盘灯回退：掉头→左转→直行、左转→直行，巡航遇 T 字路口仅单一相位时自动跟随真实相位箭头，右转无专用右转灯时不误把直行红灯标为右转红灯；手动选择左转/直行/右转/掉头时仍严格锁定）；
     - [Index.ets](harmony/entry/src/main/ets/pages/Index.ets)：方向选择默认切为 `自动匹配`（下拉支持 `自动匹配 / 左转 / 直行 / 右转 / 掉头`），卡片实时展示当前自动命中的方向（如 `自动·左转 · 红灯`），并顺手修复手机端卡片 `pilotDirectionSymbol()` 原本 `1/2` 箭头互换显示缺陷（`1=↰ 左转`、`2=↑ 直行`）。
  2. **无数据小路默认按限速 `40 km/h` 显示，有新限速立即切换**：
     - [Index.ets](harmony/entry/src/main/ets/pages/Index.ets)：在巡航模式、真实导航（高德与红绿灯领航均无该路段限速数据时）以及红绿灯领航独立命中无标限速小路路口时，自动下发默认限速 **`40 km/h`**（`cr_lim=40`）；一旦高德或红绿灯领航收到任意真实路段限速（如 `50 / 60 / 80`）立刻无延迟切换为真实限速，再次驶入无数据小路时切回 `40`，结束巡航/导航或室内待机时正常清回 `--`；手机界面区分标注 `默认限速` / `路段限速`。
  3. [app.json5](harmony/AppScope/app.json5)：升级为 `1.3.30`（`versionCode: 1000034`）。
- **验证、归档与真机部署**（桥接端 `v7.6` 与 1.75″ 接收端 `1.5.12-hud-175` 均无需改动）：
  - 鸿蒙主机回归：`.\BUILD.ps1 -Target HarmonyChecks` 全部 18 套测试套件 0 失败通过（含 [test_harmony_navigation_light.cjs](tools/test_harmony_navigation_light.cjs) 自动车道/转向匹配、远端转向距离门控、国内圆盘/掉头/T 字路口回退与右转防误报用例，[test_harmony_stage1_fixes.cjs](tools/test_harmony_stage1_fixes.cjs) `SdkRelay` 推荐车道/转向推导用例，以及 [test_harmony_merged_cruise.cjs](tools/test_harmony_merged_cruise.cjs) 无数据小路默认限速 `40` → 真限速 `80` 切换 → 待机/停止清零全流程用例）；
  - 签名构建与独立验签：`.\BUILD.ps1 -Target Harmony` 成功（19.6 s），产出 [entry-default-signed.hap](harmony/entry/build/default/outputs/default/entry-default-signed.hap)（`136,735,799 B`，SHA-256 `4d3471f35bf85fa1cd83c3a3393c44f3178e41ec3217f8c87d9b7a7e61fc75c2`），独立 `hap-sign-tool.jar verify-app` 全过，`module.json` 回读确认 `com.baojifu.amapnavi` `1.3.30`（`1000034`）；归档于 `release/harmony-1.3.30-20261206/amapnavi-harmony-1.3.30-signed.hap`；
  - 手机实机部署（`<PHONE_SERIAL>`）：`hdc install -r` 覆盖安装成功，`bm dump -n com.baojifu.amapnavi` 回读确认 `versionName: 1.3.30`、`versionCode: 1000034`（`updateTime: 1796541131561`）；同时顺带回读了上趟 `1.3.29 + v7.6` 路测日志：`7,566` 次共享文件发布、`24,385` 帧 BLE 零 `OUT_OF_ORDER`、零 `SOURCE_REGRESSED`、零 `SAME_SOURCE_EXPIRED`。

## 2026-12-06 — 根治路测 `OUT_OF_ORDER` 永久锁死导致红绿灯与限速不显示（鸿蒙 1.3.29 + 桥接版 3.1.0-LocalBridge-v7.6，接收端无需改动）
- **实车路测根因定位**（华为 Pura 70 Ultra `<PHONE_SERIAL>` `10:50~11:48` 11 份 hilog + 实时 `hilog -T PilotFile` + 1.75″ 接收端 `COM17` 串口）：
  - 接收端 `COM17`（`1.5.12-hud-175`）与 BLE 通信全程正常（`ble=1`、`jsondrop=0`、`timeouts=0`），`v7.5` 红绿灯领航本身也正常运行并持续语音播报道路限速，但鸿蒙端 `PilotFile` 在 **`11:11:42→11:11:52`** 刚接近首个真实路口时瞬间从 `state=WAITING` 掉入 **`state=OUT_OF_ORDER`** 并永久锁死超过 37 分钟（直至 `11:48:56`），丢弃了全部红黄绿灯相位与道路限速（`spd_limit_kph`）：
    1. **桥接端跨重启残留旧启动单调时钟**：`SharedFileExport.load()` 直接从 `SharedPreferences` 读取上次重启/容器重启前保存的超大 `first_mono`（未与当前 `SystemClock.elapsedRealtime()` 校验），导致室内阶段 `BASELINE`/`NO_USABLE_CROSS` 一直携带旧重启的超大 `sent_elapsed_ms` 毒化鸿蒙端；驶上道路遇到首个真实路口时，`SharedFileLease.observe()` 将 `firstMono` 更新为本次开机较小的 `elapsedRealtime()`，`sent_elapsed_ms` 立刻回落；
    2. **鸿蒙端 `OUT_OF_ORDER` 无容器/重启时钟重锚机制**：`TrafficPilotLocalClient.ets` 对 `sentElapsedMs < lastSentElapsedMs` 一刀切返回 `OUT_OF_ORDER`，即使 `published_wall_ms`、`source_last_req_ms`、`sent_wall_ms` 全部严格递增且为全新有效路口（`FRESH`），也永久拒绝；
    3. **鸿蒙端开关重启未清空会话时钟锚点**：`TrafficPilotSharedFile.stop()` 仅调用 `policy.expire()` 未清理 `lastSentElapsedMs` / `latestSharedPublicationMs`，导致用户在 `11:21:54` 尝试关闭再打开“红绿灯领航”开关后，新会话首拍（`publications=0`）仍立即命中 `OUT_OF_ORDER` 无法自愈。
- **双端联动修复**：
  - **鸿蒙发送端 `1.3.29`（`versionCode: 1000033`，`harmony/`）**：
    - [TrafficPilotLocalClient.ets](harmony/entry/src/main/ets/navi/TrafficPilotLocalClient.ets)：
      - 新增 `highestGeneration` / `lastSentWallMs` 追踪与 `resetSession()`；
      - `acceptSharedPacket()` 在保留“旧文档版本/旧代标记绝不回退或撤销当前灯态”安全约束的前提下，识别设备重启或卓易通容器重启导致的 `sent_elapsed_ms` 回零（仅当 `published_wall_ms` 严格前进且为全新未见高代有效路口 `FRESH`，或无活跃灯态下的 `BASELINE`/`STOP`/`NO_USABLE_CROSS`/`SDK_ERROR` 标记时重锚单调时钟，非法包绝不污染锚点）；
      - `TrafficPilotLocalClient.stop()` 同步调用 `policy.resetSession()`；
    - [TrafficPilotSharedFile.ets](harmony/entry/src/main/ets/navi/TrafficPilotSharedFile.ets)：`stop()` 调用 `policy.resetSession()` 确保开关 OFF→ON / 重选文件彻底清零会话时钟锚点；`logPoll()` 在首次进入 `OUT_OF_ORDER` 时立即输出诊断日志；
    - [app.json5](harmony/AppScope/app.json5)：升级至 `1.3.29`（`1000033`）。
  - **桥接版红绿灯领航 `3.1.0-LocalBridge-v7.6`（`traffic-pilot-bridge/`）**：
    - [SharedFileLease.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/SharedFileLease.java)：新增 `fromPersisted(savedStamp, savedMono, savedWall, nowMono, nowWall)`，检测到持久化的 `savedMono > nowMono`（跨开机或卓易通容器重启）时立即重锚为 `0`（保持合法协议格式 `sent_elapsed_ms >= 0`），并钳位异常未来 `savedWall`，源头杜绝旧重启大时间戳泄露；
    - [SharedFileExport.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/SharedFileExport.java)：`load()` 通过 `SharedFileLease.fromPersisted()` 自动清洗并回写持久化状态，`Update.run()` 在 `sourceStamp`/`firstElapsed`/`firstWall` 任一变更时确保落盘；
    - [BackgroundSettingsActivity.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/BackgroundSettingsActivity.java) / [build_bridge.py](traffic-pilot-bridge/tools/build_bridge.py)：版本升级至 `3.1.0-v7.6`。
- **验证、归档与真机部署**（1.75″ 接收端 `1.5.12-hud-175` 无需改动）：
  - 桥接 3 套主机测试全过：`run_host_tests.py`（163 项断言 / 11 组向量，含 `fromPersisted()` 跨开机/容器重启单调时钟重锚与未来壁钟钳位用例）、`run_background_tests.py`（26 项断言 + 5 项源码安全检查）、`run_loopback_tests.py`（17 项真实 TCP 回环断言）；
  - 鸿蒙主机回归：`.\BUILD.ps1 -Target HarmonyChecks` 全部 18 套测试套件 0 失败通过（含 [test_harmony_shared_markers.cjs](tools/test_harmony_shared_markers.cjs) 新增 2 组核心回归：完整复现 `11:11` 旧开机 `BASELINE` 后首个红/绿/黄灯+限速恢复、容器重启重锚、非法包不污染锚点、旧版本仍拦截 `OUT_OF_ORDER` 及 `stop()/start()` 开关重启清零验证）；
  - 桥接 APK 构建与独立校验：`python traffic-pilot-bridge/tools/build_bridge.py` 全部 15 阶段通过，产出 [RedGreenPilot-3.1.0-LocalBridge-v7.6.apk](traffic-pilot-bridge/dist/RedGreenPilot-3.1.0-LocalBridge-v7.6.apk)（`5,381,619 B`，SHA-256 `9af5b23db11a5233b7ac0cdf9454cdc52d156f4dc1bb0c08db806094779ffd54`，同证书 `e6f5d320…9f7e2e7`，`850` 个原始非签名条目零改动）；
  - 鸿蒙签名构建与独立验签：`.\BUILD.ps1 -Target Harmony` 成功（19.2 s），产出 [entry-default-signed.hap](harmony/entry/build/default/outputs/default/entry-default-signed.hap)（`136,712,470 B`，SHA-256 `50720faef636437fc0677dc2f1f8022e43c0a19664027a8c3bd24ead725c95ec`），独立 `hap-sign-tool.jar verify-app` 全过，`module.json` 回读确认 `com.baojifu.amapnavi` `1.3.29`（`1000033`）；双产物归档于 `release/harmony-1.3.29-bridge-3.1.0-v7.6-20261206/`；
  - 手机实机部署（`<PHONE_SERIAL>`）：鸿蒙端 `1.3.29`（`1000033`）已覆盖安装并通过 `bm dump` 回读确认；桥接版 `RedGreenPilot-3.1.0-LocalBridge-v7.6.apk` 已推送至 `/storage/media/100/local/files/Docs/Download/`（手机端 `sha256sum` 校验 `9af5b23d…779ffd54` 完全一致）；手机当前锁屏（`aa start` 返回 `10106102`），待用户解锁覆盖安装 `v7.6` 并打开后实机回查 `PilotFile` 与 `COM17`。

## 2026-12-06 — 消除红绿灯领航后台突然闪屏与干扰打开其他 App（桥接版 3.1.0-LocalBridge-v7.5，已推送至手机下载目录）
- **根因定位**（`3.1.0` 原厂 smali 反编译 + 今日手机 hilog 实证）：
  - 红绿灯领航原厂为车机设计了两处**后台强拉 `StartActivity`** 逻辑，在手机上会直接抢占前台焦点、闪屏并打断用户正在打开的其他 App（实机 hilog 已命中 `07:05:53` 亮屏 → `07:06:00` 后台强切 `StartActivity`，`07:22:25→07:22:31`、`07:26:00→07:26:05` 均精确间隔 ~5 秒无桌面点击强弹）：
    1. `Lq3/h;`（`WakeUpReceiver.c()`）：监听 `ACTION_SCREEN_ON`，每次手机亮屏/解锁后延迟 **5 秒**调用 `context.startActivity(StartActivity)`（`from="wakeUpReceiver"`），正好打断用户亮屏后打开微信/Navigation 等应用；
    2. `Lo3/g;`（`LocationUtil.t(J)`）：室内、地库或隧道连续 **20 秒**无 GPS 定位时，记录 `"定位丢失:模拟点击"` 并调用 `app.startActivity(StartActivity)`（`from="location_lost"`）强弹闪屏。
- **最小化修复（`traffic-pilot-bridge/` → `3.1.0-LocalBridge-v7.5`）**：
  - [build_bridge.py](traffic-pilot-bridge/tools/build_bridge.py)：新增 `patch_wakeup_popup()`（`Lq3/h;->c()`）与 `patch_location_lost_popup()`（`Lo3/g;->t(J)`），将两处后台 `startActivity(StartActivity)` 替换为静默进程内保活调用 `Ll3/a;->q()` + `Ln3/l;->s(ctx)`——保持 SDK、前台服务与 20 秒 GPS 重订逻辑 100% 正常工作，但**彻底禁止从后台弹出任何 Activity 抢焦点或闪屏**；手动点击桌面图标打开红绿灯领航不受影响；
  - [BackgroundSettingsActivity.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/BackgroundSettingsActivity.java)：版本显示更新为 `3.1.0-v7.5`。
- **验证、归档与真机推送**（鸿蒙端 `1.3.28` 与 1.75″ 接收端 `1.5.12-hud-175` 均无需改动）：
  - 桥接 3 套主机测试全过：`run_host_tests.py`（158 项断言 / 11 组向量）、`run_background_tests.py`（26 项断言 + 5 项源码安全检查）、`run_loopback_tests.py`（17 项真实 TCP 回环断言）；
  - 离线编译与独立校验：`python traffic-pilot-bridge/tools/build_bridge.py` 全部 15 阶段通过，产出 [RedGreenPilot-3.1.0-LocalBridge-v7.5.apk](traffic-pilot-bridge/dist/RedGreenPilot-3.1.0-LocalBridge-v7.5.apk)（`5,381,619 B`，SHA-256 `fdbfc2ab7bde8ed03d0c2414c1294fdd67e992123d6df88b553aa1f332101d73`）；`DexBridgeTool verify` 核验 `4,457` 个原始类仅白名单 7 个类变更，`classes2.dex` 35 个辅助类零 stub 泄漏，`850` 个原始非签名条目零改动，独立 `apksigner verify`（同证书 `e6f5d320…9f7e2e7`，支持卓易通直接覆盖安装）、`zipalign -c -P 16`、`aapt2` 全过；同步归档于 `release/bridge-3.1.0-v7.5-20261206/`；
  - 手机推送（`<PHONE_SERIAL>`）：已通过 `hdc file send` 推送至 `/storage/media/100/local/files/Docs/Download/RedGreenPilot-3.1.0-LocalBridge-v7.5.apk`（`5,381,619 B`，手机端 `sha256sum` 校验 `fdbfc2ab…2101d73` 一致），待在卓易通内点击覆盖安装。

## 2026-12-06 — 鸿蒙端新增“红绿灯领航”一键打开/关闭总开关（Navigation 1.3.28，已安装至真机；桥接端与接收端无需改动）
- **鸿蒙发送端 `1.3.28`（`versionCode: 1000032`，`harmony/`）**：
  - [Index.ets](harmony/entry/src/main/ets/pages/Index.ets)：
    - 新增 `isPilotBridgeOn()` / `setPilotBridgeEnabled(enabled)` 统一总控方法：开启时若已记住共享灯态文件则直接恢复激活读取，未选过文件则直接拉起文件选择器；关闭时立即停止共享文件/配对码桥接轮询、向已连 ESP32 推送清零帧即时清除 HUD 红绿灯与领航限速、释放冗余后台任务，并持久化关闭状态（下次冷启动保持关闭）；
    - **导航主页 `navigationLightCard()`**：卡片标题统一为 `红绿灯领航`，右侧新增独立 `Toggle` 开关（点击左侧/中部仍跳转「红绿灯」页，拨动右侧开关可在导航/巡航/待机页面直接开关而不跳页）；关闭且存在已保存文件时显示 `已关闭`（未配置过文件仍显示 `设置桥接`）；
    - **红绿灯页 `signalPanel()`**：顶部新增“红绿灯领航”总开关卡片并实时展示开启/关闭状态说明，下方收拢为单按钮 `选择共享灯态文件` / `更换灯态文件`。
- **验证、归档与真机安装**：
  - 鸿蒙主机回归：`.\BUILD.ps1 -Target HarmonyChecks` 全部 18 套测试套件（含 [test_harmony_navigation_light.cjs](tools/test_harmony_navigation_light.cjs) 与 [test_harmony_pilot_file_binding.cjs](tools/test_harmony_pilot_file_binding.cjs) 新增总开关与 `已关闭` 文案用例）0 失败通过；
  - 签名构建与独立验签：`.\BUILD.ps1 -Target Harmony` 成功（17.2 s），产出 [entry-default-signed.hap](harmony/entry/build/default/outputs/default/entry-default-signed.hap)（`136,706,485 B`，SHA-256 `9633360383076448a4316fbccf515a9e00522a2c05fa35ffcd81513694f4fd11`），`hap-sign-tool.jar verify-app` 通过（`verify codesign success`、`Digest verify result: true`、`verify permission sign success`、`verify-app success`），`module.json` 回读确认 `com.baojifu.amapnavi` `1.3.28`（`1000032`）；归档于 `release/harmony-1.3.28-20261206/amapnavi-harmony-1.3.28-signed.hap`；
  - 手机实机部署（`<PHONE_SERIAL>`）：`hdc -t <PHONE_SERIAL> install -r` 覆盖安装成功，`bm dump -n com.baojifu.amapnavi` 回读确认 `versionName: 1.3.28`、`versionCode: 1000032`（`updateTime: 1796523219255`）。

## 2026-12-06 — 根治路试红绿灯长时间不显示（桥接版 3.1.0-LocalBridge-v7.4 + 鸿蒙 1.3.27，接收端无需重刷）
- **实车路试日志根因定位**（华为 Pura 70 Ultra `<PHONE_SERIAL>` `06:45~07:29` 实车 hilog 129 份 + `COM17` `1.5.12-hud-175` 串口 + 725,411 条真实 `liblight.so` SDK 调用统计）：
  - 接收端 1.75″ 硬件与 BLE 全程零故障（`06:49:04~07:56:04` 连续稳定 67 分钟、0 掉线、`timeouts=0`、`jsondrop=0`），`RouteBg mode=3` 全程存活，行驶期间卓易通容器未冻结；
  - 路试 44 分钟内 `PilotFile` 记录 `FRESH` 仅增加 `+47`，却爆发 **`SOURCE_REGRESSED` `+56`** 与 **`SAME_SOURCE_EXPIRED` `+22`**（如 `07:04:13~07:04:58` 整路口持续 45 秒全黑、`07:03:23~07:03:39` 16 秒黑屏、`07:27:16~07:28:56` 100 秒内连续 23 次跳变），根因集中在 3 点：
    1. `v7.2`/`v7.3` `SharedFileLease.java` 未区分原厂原始 `rawStamp` 与合成线缆 `stamp`：车辆行驶中 `dist_m` 变化或 `liblight.so` 的 `cur_end_ms` 出现 `±1 ms` 原生抖动时，`stamp` 递增为 `T+k`，下一秒停车或无变化后 `requestStamp (T) < stamp (T+k)` 立刻自我毒化为 `SOURCE_REGRESSED` 并清空 `cross: null` 直到 30~90 秒后的下一批 SDK 请求；
    2. `SharedFileLease.java` 仅给 5 秒租约且无活跃续约，`SharedFileExport.java` 在同 `stamp` 未变化时把旧 `firstMono`/`firstWall` 传回，导致 `age` 逼近 `4.7~4.9 s` 时稍有 `0.4 s` 读取延迟即被判 `EXPIRED`（如 `07:04:17`/`07:04:46` `FRESH→EXPIRED`），且 5 秒后整批剩余 25~85 秒持续写出 `cross: null`，期间一旦漏读 1 拍或出现 1 秒 `NO_USABLE_CROSS` 瞬断且未清空 `lastValidCross`/`newestCross`，恢复后因 `generation` 已在鸿蒙 `seenGenerations` 中而被永久吞掉；
    3. 停车切后台后约 2.5 分钟鸿蒙系统 `DRBO` 冻结卓易通（`session is freeze`）停止写文件时，鸿蒙旧版仍显示易误导的"共享文件已连接，等待有效数据"，且后台定时器被节流时 `remain === 0` 状态下 1 Hz GNSS 回调未主动唤醒文件轮询。
- **桥接版红绿灯领航 `3.1.0-LocalBridge-v7.4`（`traffic-pilot-bridge/`）**：
  - [SharedFileLease.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/SharedFileLease.java)：
    - 分离原厂原始 `rawStamp` 与对外单调线缆 `stamp`，彻底消除停车/抖动后的 `SOURCE_REGRESSED` 自我毒化；对 `±500 ms` 内的 `cur_end_ms`/`next_end_ms` 原生 `±1 ms` 抖动与 `≤60 s` 的轻微 `lastReqTime` 回跳免疫（`>60 s` 异常回放仍严格报 `SOURCE_REGRESSED`）；
    - 同批次有效路口在具备活跃内容（`spd_limit_kph > 0` 或存在未来相位截止时间）且未超 `MAX_LIVE_BATCH_MS = 90000 ms` 上限时，每 **`3000 ms`** 自动续约推进 `stamp + 1` 并保持完整 `FRESH` 路口数据（`age` 恒 `<3 s`，消除 5 秒后 `cross: null` 空窗与 0.4 s 读取延迟导致的 `FRESH→EXPIRED`）；
    - `NO_USABLE_CROSS` / `SDK_ERROR` / `BAD_SOURCE` / `BASELINE` 立即清空 `lastValidCross` 与 `batchBaselineCross`，1 秒瞬断后重现同一路口立即推进 `stamp` 毫秒级恢复；保留 5 秒冻结停写（`SOURCE_EXPIRED`）与 90 秒卡死上限（`SAME_SOURCE_EXPIRED`、`cross: null`）安全边界；
  - [SharedFileExport.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/SharedFileExport.java)：无有效路口时清空 `newestCross`，并始终向 `SharedFileLease` 传递真实实时 `mono`/`wall` 时钟，移除旧 `firstMono`/`firstWall` 覆写；
  - [BackgroundSettingsActivity.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/BackgroundSettingsActivity.java) / [build_bridge.py](traffic-pilot-bridge/tools/build_bridge.py)：版本升级至 `3.1.0-v7.4`。
- **鸿蒙发送端 `1.3.27`（`versionCode: 1000031`，`harmony/`）**：
  - [TrafficPilotLocalClient.ets](harmony/entry/src/main/ets/navi/TrafficPilotLocalClient.ets)：对 `v7.4` 每 3 秒的 `+1` 同载荷合成续约保持 `continuationUntilMs` 锚定在批次起点，确保 90 秒卡死上限触发 `SAME_SOURCE_EXPIRED` 时双端同步立刻清灯（同时 100% 向下兼容 `v7.1~v7.3`）；
  - [TrafficPilotSharedFile.ets](harmony/entry/src/main/ets/navi/TrafficPilotSharedFile.ets) / [Index.ets](harmony/entry/src/main/ets/pages/Index.ets)：新增 `nudgeIfIdle(nowMs, 900)` 在 `remain === 0` 时也可借由 1 Hz GNSS/巡航回调唤醒被后台节流的 450 ms 文件轮询；连续 `≥10 s` 未收到新 `published_wall_ms`（如卓易通被系统冻结）时，明确提示 `"红绿灯领航已停止写入，请切换唤醒红绿灯领航"`，并在恢复写入后 450 ms 内自动恢复。
- **验证、归档与真机部署**（1.75″ 接收端 `1.5.12-hud-175` 无需重刷）：
  - 桥接 3 套主机测试全过：`run_host_tests.py`（158 项断言 / 11 组向量，覆盖 3 秒续约、停车防自我毒化、`±1 ms` 抖动、1 秒闪断自恢复、5 秒停写过期、60 秒异常回退拦截、90 秒卡死上限及无停限时相位结束停续）、`run_background_tests.py`（26 项断言 + 5 项源码安全检查）、`run_loopback_tests.py`（17 项真实 TCP 回环断言）；
  - 鸿蒙主机回归：`.\BUILD.ps1 -Target HarmonyChecks` 全部 18 套测试套件（含 [test_harmony_shared_markers.cjs](tools/test_harmony_shared_markers.cjs) 16 项用例全过）0 失败通过；
  - 桥接 APK 构建与独立校验：`python traffic-pilot-bridge/tools/build_bridge.py` 全部 15 阶段通过，产出 [RedGreenPilot-3.1.0-LocalBridge-v7.4.apk](traffic-pilot-bridge/dist/RedGreenPilot-3.1.0-LocalBridge-v7.4.apk)（`5,381,619 B`，SHA-256 `1a1c35431f8f6beedf7205ac5017d36676173248a271bf8de510223a6937d02e`）；`DexBridgeTool verify` 确认 `4,457` 个原始类仅白名单 5 个类变更，`classes2.dex` 35 个辅助类零 stub 泄漏，`850` 个原始非签名条目零改动，独立 `apksigner verify`（同证书 `e6f5d32055fb4a96ba09cdfc16b8a53a445e80d5cd457e59f9d42bbce9f7e2e7`，支持卓易通直接覆盖安装）、`zipalign -c -P 16`、`aapt2` 全过；
  - 鸿蒙签名构建与独立验签：`.\BUILD.ps1 -Target Harmony` 成功（19.2 s），产出 [entry-default-signed.hap](harmony/entry/build/default/outputs/default/entry-default-signed.hap)（`136,704,831 B`，SHA-256 `46cebecbb1ca9f48d5bc6b95edbc1f385d8c890a23a31baffce397ebaf7db1f6`），独立 `hap-sign-tool.jar verify-app` 通过（`verify codesign success`、`Digest verify result: true`、`verify permission sign success`、`verify-app success`），`module.json` 回读确认 `com.baojifu.amapnavi` `1.3.27`（`1000031`）；双产物与构建报告归档于 `release/harmony-1.3.27-bridge-3.1.0-v7.4-20261206/`；
  - 手机实机部署（`<PHONE_SERIAL>`）：
    - 鸿蒙端：`hdc -t <PHONE_SERIAL> install -r` 覆盖安装成功（`install bundle successfully`），`bm dump -n com.baojifu.amapnavi` 回读确认 `versionName: 1.3.27`、`versionCode: 1000031`（`updateTime: 1796520467309`）；
    - 桥接版 APK：`hdc file send` 传送至 `/storage/media/100/local/files/Docs/Download/RedGreenPilot-3.1.0-LocalBridge-v7.4.apk`（`5,381,619 B`，手机端 `sha256sum` 校验 `1a1c35431f8f6beedf7205ac5017d36676173248a271bf8de510223a6937d02e` 完全一致），待在卓易通内点击覆盖安装。

## 2026-12-06 — 红绿灯箱切换为样式 A（独立三色实体胶囊灯箱 + 外部 56px 超大读秒，1.75″ 1.5.12-hud-175 实机已刷入 / 1.85″ 1.5.12-hud 同步归档）
- **1.75″ 与 1.85″ ESP32 接收端（`amapnavi175/` → `1.5.12-hud-175`，`amapnavi185/` → `1.5.12-hud`，鸿蒙端无需改动）**：
  - [amapnavi175/ui_round.cpp](amapnavi175/ui_round.cpp) / [amapnavi185/ui_round.cpp](amapnavi185/ui_round.cpp)：
    - 将导航页与巡航页红绿灯箱统一由样式 B（一体化内嵌 LED 窗）改为 **样式 A（纯三色实体胶囊灯箱 + 右侧外部超大号读秒）**，去除内嵌分隔竖线与暗色 LED 框，灯箱采用全圆角胶囊造型（导航页 `116×44`, `r=22`；巡航页 `152×56`, `r=28`, 大灯珠 `r=18.0`）；
    - **外部读秒数字单独放大至原生 2bpp `56px`**（1.75″ 物理高度 **`72px`**，导航页较原 `32px` 增大 **+75%**，巡航页较原 `40px` 增大 **+38%**；3 位数 `≥100` 自动降档 `40px`，无灯 `--` 使用 `40px` 居中，按日夜双主题使用 `tlColor()` 直绘于背景 `P.bg`）；
    - 导航页微调 `LIGHT_BAR_CY=255` 与 `SPEED_Y=288`，使 `56px` 读秒字框（`y=230..286`）与上方下一路名（`y≤228`）和下方车速清空区（`y≥286`）严格零重叠，整组含方向箭宽 `227px`（巡航页 `271px`）全部落在安全圆 `R=170` 内；每秒读秒跳变仅清空外部数字槽（`<0.2 ms` 零闪烁、不重绘三色灯箱）。
  - 同步更新 [preview/hud-1.5.11-preview/index.html](preview/hud-1.5.11-preview/index.html) 展示样式 A + `56px` 大读秒效果。
- **验证、归档与实机刷写**（1.75″ 实机已刷入校验，1.85″ 镜像同步归档暂未刷写）：
  - C++ 策略静态断言：8 份测试全部 0 告警通过；
  - 鸿蒙主机回归：Node `v24.15.0` 运行 `.\BUILD.ps1 -Target HarmonyChecks` 全部 18 套测试套件（含 [test_harmony_merged_cruise.cjs](tools/test_harmony_merged_cruise.cjs) 更新为样式 A `LIGHT_BOX_W=116`、`CRUISE_LIGHT_BOX_W=152`、`LIGHT_TXT_PX=56` 断言）0 失败通过；
  - 1.75″ 固件构建：`.\BUILD.ps1 -Target Firmware175` 成功（Flash `1,461,063 B` / 46%，RAM `69,808 B` / 21%，`R:` 已解除），产出 `amapnavi175/build-output/amapnavi175.ino.bin`（`1,461,312 B`，SHA-256 `b4380b7dc63fbed3c324aaf4b6aad7ddcde660fccdd4c05bdaddbdfbd6a6a3c3`），`esptool v5.3.0 image-info` Checksum `0x8b` 与 Validation hash（`14c04c06…af2b71d`）均 valid，二进制回读命中 `1.5.12-hud-175`；
  - 1.85″ 固件构建：`.\BUILD.ps1 -Target Firmware185` 成功，产出 `amapnavi185/build-migrated-output/amapnavi185.ino.bin`（`1,161,088 B`，SHA-256 `3f7135938c335297605cbafc240a8c7e0c4b6c4bdf394bfc8f0819e6453236ef`），`esptool v5.3.0 image-info` Checksum `0xa3` 与 Validation hash（`592779d5…1688bed2`）均 valid，二进制回读命中 `1.5.12-hud`；双版本归档于 `release/hud-1.5.12-20261206/`；
  - 1.75″ 接收端实机刷写（`COM17`，ESP32-S3 QFN56 v0.2，MAC `80:45:6b:xx:xx:xx`）：仅写入激活分区 `app0`（`0x010000..0x174C3F`，擦除 `0x010000..0x174FFF`，`1,461,312 B`）；经 stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要完全一致，写前后分区表（`0x008000..0x008FFF`，SHA-256 `0bcf1787…3feb2fcd`）与 `otadata`（`0x00E000..0x00FFFF`，SHA-256 `f94c5d78…0a17f0`）逐字节未变；串口以 `dtr=False; rts=False` 捕获重启日志确认 `Navigation receiver v1.5.12-hud-175 (ESP32-S3 1.75" 466x466 AMOLED)`、`[LCD] CO5300 ready (QSPI 40MHz, 466x466, col_offset=6, fast=1)`、`[TP] CST9217 ready @0x5A (polling)`、`[BLE] adv start=1 isAdvertising=1 name=NaviRelay-185 mtu=517`、`timeouts=0 ui=7ms heap=185668 psram=7950056 jsondrop=0`，0 panic。

## 2026-12-05 — 超速红圈按限速 1.15× 平方缓升（从极淡到最亮）并放宽车速变红阈值（1.75″ 1.5.11-hud-175 实机已刷入 / 1.85″ 1.5.11-hud 同步归档）
- **交互式 Web 预览定版**：新建 [preview/hud-1.5.11-preview/index.html](preview/hud-1.5.11-preview/index.html)（`http://127.0.0.1:18511/`），按固件 `fb_gfx.cpp` `blendEdgePixel()` 逐像素并排对比旧版 `1.20×` 线性与新版 `1.15×` 平方缓升及 6 档阶梯总览。
- **1.75″ 与 1.85″ ESP32 接收端（`amapnavi175/` → `1.5.11-hud-175`，`amapnavi185/` → `1.5.11-hud`，鸿蒙端无需改动）**：
  - [cruise_policy.h](amapnavi175/cruise_policy.h) / [amapnavi185/cruise_policy.h](amapnavi185/cruise_policy.h)：
    - `cruiseOverspeedTargetIntensity()` 由原先 `1.00×→1.20×` 线性（起步即 18，刚超 3~5 km/h 就偏红）改为 **`1.00×→1.15×` 平方缓升曲线**（`fullScale = max(30, (limitKph * 3 + 1) / 2)`，`intensity = 10 + (clamped² * 245) / span²`）：刚超限速（如限速 60 跑 61~63）仅呈现极淡微红（`13~37`），`1.10×` 达中亮警示（`118`），`1.15×`（如 60→69、80→92、120→138）达到最亮 `255`；
    - `cruiseUpdateOverspeed()` 车速变红持续计时阈值同步放宽至 **`≥1.10×`**（`speedTenths >= limitKph * 11` 持续 2 秒），刚超 `1~9%` 时车速数字保持白色。
  - [ui_round.cpp](amapnavi175/ui_round.cpp) / [amapnavi185/ui_round.cpp](amapnavi185/ui_round.cpp)：
    - `updateOverspeedEdgeGlow()` 呼吸脉动起振阈值由 `70` 提高至 **`115`**（对应约 `1.10×`，轻度超速红边保持平稳不闪动）；
    - 导航页 `drawSpeed()` 与巡航页 `drawCruisePage()` 车速即时标红强度阈值由 `75` 提高至 **`165`**（对应约 `1.12×`）。
- **验证、归档与实机刷写**（1.75″ 实机已刷入校验，1.85″ 镜像同步归档暂未刷写）：
  - C++ 策略静态断言：8 份测试（`amapnavi175/tests/*policy*.cpp` + `amapnavi185/tests/*policy*.cpp`，`-std=c++17 -Wall -Wextra -Werror`，新增 `60/80/120` 限速 `1.05×` 极淡、`1.10×` 中亮与 `1.15×` 满亮断言及 `<1.10×` 车速不标红断言）全部 0 告警通过；
  - 鸿蒙主机回归：Node `v24.15.0` 运行 `.\BUILD.ps1 -Target HarmonyChecks` 全部 18 套测试套件（含 [test_harmony_merged_cruise.cjs](tools/test_harmony_merged_cruise.cjs) 新增 `1.15×` 平方曲线与 `1.10×`/呼吸阈值断言）0 失败通过；
  - 1.75″ 固件构建：`.\BUILD.ps1 -Target Firmware175` 成功（Flash `1,461,299 B` / 46%，RAM `69,808 B` / 21%，`R:` 已解除），产出 `amapnavi175/build-output/amapnavi175.ino.bin`（`1,461,552 B`，SHA-256 `4cb77783cb5bd0b2dfca5f5491e4b84bf23704d2f55f76672d504140ddb31535`），`esptool v5.3.0 image-info` Checksum `0xa4` 与 Validation hash（`9a83780b…be1ac268`）均 valid，二进制回读命中 `1.5.11-hud-175`；
  - 1.85″ 固件构建：`.\BUILD.ps1 -Target Firmware185` 成功，产出 `amapnavi185/build-migrated-output/amapnavi185.ino.bin`（`1,161,296 B`，SHA-256 `71e6141e2f2998ffcbf336d23884d41a0804f5b8e873d49567f733481cad97c4`），`esptool v5.3.0 image-info` Checksum `0x68` 与 Validation hash（`ad7781f5…3784186a`）均 valid，二进制回读命中 `1.5.11-hud`；双版本归档于 `release/hud-1.5.11-20261205/`；
  - 1.75″ 接收端实机刷写（`COM17`，ESP32-S3 QFN56 v0.2，MAC `80:45:6b:xx:xx:xx`）：仅写入激活分区 `app0`（`0x010000..0x174D2F`，擦除 `0x010000..0x174FFF`，`1,461,552 B`）；经 stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要完全一致，写前后分区表（`0x008000..0x008FFF`，SHA-256 `0bcf1787…3feb2fcd`）与 `otadata`（`0x00E000..0x00FFFF`，SHA-256 `f94c5d78…0a17f0`）逐字节未变；串口以 `dtr=False; rts=False` 捕获重启日志确认 `Navigation receiver v1.5.11-hud-175 (ESP32-S3 1.75" 466x466 AMOLED)`、`[LCD] CO5300 ready (QSPI 40MHz, 466x466, col_offset=6, fast=1)`、`[TP] CST9217 ready @0x5A (polling)`、`[BLE] adv start=1 isAdvertising=1 name=NaviRelay-185 mtu=517`、`timeouts=0 jsondrop=0 heap=185668 psram=7950056`，0 panic。

## 2026-12-05 — 修复 3.1.0 手机端顶部图标与页面字体同时偏小（LocalBridge-v7.3，已发送至手机下载目录）
- **根因定位**：`3.1.0` 在 `com.xlsyn.nav.util.c0.s()` 中移除了 `3.0.0` 原有的渠道 `"1008"` 车机限制，改为对所有设备强制执行 `density = max(widthPixels, heightPixels) / 1200.0f`，使高 DPI 手机（`3.0~3.5`）的 `density` 被压低约 33%～45%；由于原应用顶部状态栏图标（`34dp`/`46dp`）及设置页全部字体（`12dp`～`20dp`）均使用 `dp`，导致图标和字体整体偏小。
- **最小化修复**：
  - [MainLayoutAdapter.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/MainLayoutAdapter.java)：新增 `resolveDisplayDensity(DisplayMetrics, float)`，首次捕获并缓存系统/容器原生 `density`，在竖屏或高 DPI 手机（`widthPixels < heightPixels || nativeDensity > carDensity`）上保持原生 `density` 不被车机公式压低，仅在低 DPI 车机大屏保留原厂放大；
  - [build_bridge.py](traffic-pilot-bridge/tools/build_bridge.py)：在 `Lcom/xlsyn/nav/util/c0;->s()` 计算完 `max(w,h)/1200.0f` 后注入 2 条指令调用 `resolveDisplayDensity()`，并让原厂后续指令继续把原生 `density`/`densityDpi` 同步写入 `c0.f`/`c0.g`、`appDm` 与 `actDm`（避免 `AppApplication$a.onConfigurationChanged()` 写入 `-1`）；
  - [BackgroundSettingsActivity.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/BackgroundSettingsActivity.java)：版本显示更新为 `3.1.0-v7.3`。
- **验证、归档与真机推送**：
  - 3 套桥接主机测试全过：`run_host_tests.py`（62 项断言 / 11 组向量）、`run_background_tests.py`（26 项断言 + 5 项源码安全检查）、`run_loopback_tests.py`（17 项真实 TCP 环回断言）；
  - 离线编译与独立校验：`python traffic-pilot-bridge/tools/build_bridge.py` 全部 15 阶段通过，产出 [RedGreenPilot-3.1.0-LocalBridge-v7.3.apk](traffic-pilot-bridge/dist/RedGreenPilot-3.1.0-LocalBridge-v7.3.apk)（`5,381,619 B`，SHA-256 `886e46e4ad47dc00e6f7d5b7168d93d6bde190145fa3ebf49607ead183b5565e`）；`DexBridgeTool verify` 核验 `4,457` 个原始类仅白名单 5 个类变更，`850` 个原始非签名条目零改动，独立 `apksigner verify`（同证书 `e6f5d320…9f7e2e7`）、`zipalign -c -P 16`、`aapt2` 全过；同步归档至 `release/bridge-3.1.0-v7.3-20261205/`；
  - 手机推送（`<PHONE_SERIAL>`）：已通过 `hdc file send` 推送至 `/storage/media/100/local/files/Docs/Download/RedGreenPilot-3.1.0-LocalBridge-v7.3.apk`（`5,381,619 B`，手机端 `sha256sum` 校验 `886e46e4ad47dc00e6f7d5b7168d93d6bde190145fa3ebf49607ead183b5565e` 一致），待在卓易通内点击覆盖安装。

## 2026-12-05 — 桥接版红绿灯领航升级至官方最新 3.1.0（LocalBridge-v7.2 模式编译，已发送至手机下载目录）
- **官方基线核验**：实时查询官方下载接口 `http://101.42.92.92:6060/platform/api/app/download` 确认最新正式版为 **`3.1.0`**（`versionCode=2003032`，发布日期 `2026-12-03`，包名 `com.mojoxing.light`，单 DEX），基线文件 [nav_v3.1.0_20261203_2051.apk](research/traffic-light-pilot-20261204/nav_v3.1.0_20261203_2051.apk)（`5,319,561 B`，SHA-256 `3ab9f991a0839de7a6023184d1f9f83559810eb732c44a62966dbab333f564d6`）通过原厂 `apksigner verify`。
- **3.1.0 反编译接口核对与最小化桥接适配（保留完整 `LocalBridge-v7.2` 逻辑）**：
  - SDK 接口零变化：`LightHandler`、`LightInfoResult`、`CrossTli`、`LightPhase` 方法与字段签名完全一致；`KeepAliveService`（渠道 `keep_alive_channel` / 通知 ID `1001`）与 `BroadcastSettingsFragment.t0()` 锚点无变化；
  - [build_bridge.py](traffic-pilot-bridge/tools/build_bridge.py) / [finish_candidate.py](traffic-pilot-bridge/tools/finish_candidate.py) / [DexBridgeTool.java](traffic-pilot-bridge/tools/DexBridgeTool.java)：基线升级至 `3.1.0`；生命周期混淆类由 `Le/h/a/c/a;`（`i()`/`j()`，Context `Le/h/a/k/m0;->d()`）更新为 `Ll3/a;`（`j()`/`k()`，Context `Lcom/xlsyn/nav/util/v;->d()`）；`MainActivity.onCreate()` 监听初始化锚点由 `v0()` 更新为 `r0()`；
  - [MainLayoutAdapter.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/MainLayoutAdapter.java)：对照 `3.1.0` `aapt2 dump resources`、`res/R5.xml` 与 `MainActivity.s0()`，将底部菜单/内容/状态栏 6 处 `R.id` 全部更新至 `3.1.0` 映射（`0x7f0800b3`/`0x7f0801ba`/`0x7f080134`/`0x7f080141`/`0x7f080136`/`0x7f0800b7`）并增加按资源名兜底解析；
  - [BackgroundSettingsActivity.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/BackgroundSettingsActivity.java)：状态页版本显示更新为 `3.1.0-v7.2`（完整包含 `v7.2` 抗 `lastReqTime` 倒退与同 `stamp` 续期修复）。
- **验证、归档与真机推送**：
  - 桥接测试：`run_host_tests.py`（62 项断言 / 11 组向量）、`run_background_tests.py`（26 项主机断言 + 5 项源码安全检查）、`run_loopback_tests.py`（17 项真实 TCP 环回断言）全部通过；
  - 离线构建与独立校验：`python traffic-pilot-bridge/tools/build_bridge.py` 一次性通过全部 15 个阶段，产出 [RedGreenPilot-3.1.0-LocalBridge-v7.2.apk](traffic-pilot-bridge/dist/RedGreenPilot-3.1.0-LocalBridge-v7.2.apk)（`5,381,619 B`，SHA-256 `17ae7d9c577576160588460bb6a4ff1fcbe9de112e6ca25dd3f762c97c1406c6`）；
  - `DexBridgeTool verify` 核验全部 `4,457` 个原始类仅白名单 4 个类发生规范化变化；`classes2.dex` 仅含 35 个 `Lcom/navhud/trafficpilot/*` 类且零 stub 泄漏；`850` 个原始非签名资源/so/asset 条目逐一 SHA-256 零改动；独立 `apksigner verify`（证书 SHA-256 `e6f5d32055fb4a96ba09cdfc16b8a53a445e80d5cd457e59f9d42bbce9f7e2e7`，与之前 `3.0.0` 桥接版完全同签，支持卓易通直接覆盖升级）、`zipalign -c -P 16`、`aapt2 dump badging/permissions/xmltree` 全部通过；构建报告 [build-report-3.1.0-v7.2.json](traffic-pilot-bridge/build-report-3.1.0-v7.2.json) 与 APK 同步归档至 `release/bridge-3.1.0-v7.2-20261205/`；
  - 手机推送（`<PHONE_SERIAL>`）：已通过 `hdc file send` 推送至 `/storage/media/100/local/files/Docs/Download/RedGreenPilot-3.1.0-LocalBridge-v7.2.apk`（`5,381,619 B`，手机端 `sha256sum` 校验 `17ae7d9c577576160588460bb6a4ff1fcbe9de112e6ca25dd3f762c97c1406c6` 一致），待在卓易通内点击覆盖安装。

## 2026-12-05 — 根治红绿灯与路段限速同时随机消失（鸿蒙 1.3.26 + 桥接版红绿灯领航 LocalBridge-v7.2，接收端无需重刷）
- **实机根因定位**（华为 Pura 70 Ultra `<PHONE_SERIAL>` `PilotFile` 日志 + `COM17` 串口）：
  - 接收端蓝牙链路完全稳定（`ble=1`、`ffe1writes=5/5s`、`jsondrop=0`、`timeouts=0`），但实测 `PilotFile` 在 170 次 `FRESH` 中出现 **326 次 `SOURCE_REGRESSED`** 与 **236 次 `SAME_SOURCE_EXPIRED`**；
  - 红绿灯与路段限速（巡航及多数导航路段）共用同一份 `TrafficPilotLocalPolicy` 观测，一旦任一侧把有效路口吞成 `cross: null` 或拉黑/断崖过期，两者会在同一毫秒一起变 `--`。
- **桥接版红绿灯领航 `LocalBridge-v7.2`（`traffic-pilot-bridge/`）**：
  - [SharedFileLease.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/SharedFileLease.java)：新增 `lastValidCross` 内容变化检测；当 `sdkStatus == 0 && safeCross != null && !blocked` 且路口内容（`dist_m` / `spd_limit_kph` / `phases` / `in_angle`）真实更新时，即使原厂 `liblight.so` 返回倒退的 `lastReqTime`（原 326 次 `SOURCE_REGRESSED`）或同批次 `lastReqTime` 已超 5 秒（原 236 次 `SAME_SOURCE_EXPIRED`），也按单调递增 `source_last_req_ms`（`+1`）立即刷新并写出完整 `FRESH` 路口数据，不再丢成 `cross: null`；原厂返回无路口/错误/停止/相同冻结缓存仍严格清零或按 5 秒规则截断；
  - [SharedFileExport.java](traffic-pilot-bridge/src/com/navhud/trafficpilot/SharedFileExport.java)：同步跟踪 `newestCross` 避免同 `stamp` 更新沿用旧 `firstMono`/`firstWall` 导致立即过期，并将 `baseline()` 基准隔离与合成递增 `wireStamp` 解耦。
- **鸿蒙发送端 `1.3.26`（`1000030`，`harmony/`）**：
  - [TrafficPilotLocalClient.ets](harmony/entry/src/main/ets/navi/TrafficPilotLocalClient.ets)：未曾见过的 `generation` 若先收到瞬态 `SOURCE_REGRESSED`（`cross: null`），不再提前拉黑写入 `seenGenerations` 与 `lastSentElapsedMs`，避免紧随其后的有效 `FRESH` 被误杀一整路口；同时将活体续期上限 `MAX_LIVE_CONTINUATION_MS` 由 `25 s` 放宽至 `90 s`（覆盖城市长红灯原地等待，仍严格保留 5 秒停写过期、相位结束即停及 `NO_USABLE_CROSS`/`SDK_ERROR`/`STOP`/`BASELINE`/`SOURCE_EXPIRED` 立即清零）；
  - [TrafficPilotSharedFile.ets](harmony/entry/src/main/ets/navi/TrafficPilotSharedFile.ets)：对非原子覆写造成的 `INVALID` 或活跃写入后瞬时 `EMPTY` 撕裂读增加有界 `60 ms` 快速重读（最多连续 2 次，之后回退 `450 ms`）；
  - [Index.ets](harmony/entry/src/main/ets/pages/Index.ets)：将提前抢鲜 `pilotFile.nudge()` 阈值由 `1500 ms` 提高至 `2500 ms` 并在 `publishLiveCruise()` 内同步触发。
- **验证与真机部署**（鸿蒙端已实机覆盖安装验读；桥接版 `v7.2` APK 已传送至手机下载目录待卓易通内点击覆盖安装）：
  - 桥接测试：`run_host_tests.py`（62 项断言、11 组向量，含 `lastReqTime` 倒退与同 `stamp` 超 5 秒更新路口回归）、`run_background_tests.py`（26 项主机断言 + 5 项源码安全检查）与 `run_loopback_tests.py`（17 项真实 TCP 环回断言）全部通过；
  - 桥接 APK 构建与独立验签：`build_bridge.py --resume-primary build/candidate-1k53odnp` 成功，产出 `traffic-pilot-bridge/dist/RedGreenPilot-3.0.0-LocalBridge-v7.2-resumed.apk`（`4,851,621 B`，SHA-256 `3779edf45bd492661425a8b6447d5f17347f5280e5592ac9d823c543e70dacbf`），独立 `apksigner verify`（证书 SHA-256 `e6f5d320…9f7e2e7`，与 `v7.1` 完全一致，支持覆盖安装）、`zipalign -c -P 16`、`aapt2` 与 817 项原厂资产零改动哈希校验全过；
  - 鸿蒙主机回归：Node `v24.15.0` 运行 `.\BUILD.ps1 -Target HarmonyChecks` 全部 18 套测试套件（139 项用例，含 [test_harmony_shared_markers.cjs](tools/test_harmony_shared_markers.cjs) 新增 90s 活体续期、未见 `SOURCE_REGRESSED` 不拉黑与 `60 ms` 撕裂读快重读断言）0 失败通过；
  - 鸿蒙签名构建与独立验签：`.\BUILD.ps1 -Target Harmony` 成功（20.4 s），产出 `harmony/entry/build/default/outputs/default/entry-default-signed.hap`（`136,699,676 B`，SHA-256 `ac779e64a252251828677f27bef248216adbdd4524d3009937f357aafef144fa`），独立 `hap-sign-tool.jar verify-app` 通过（`verify codesign success`、`Digest verify result: true`、`verify-app success`），`module.json` 回读确认 `com.baojifu.amapnavi` `1.3.26`（`1000030`）；
  - 手机实机部署（`<PHONE_SERIAL>`）：
    - 鸿蒙端：`hdc -t <PHONE_SERIAL> install -r` 覆盖安装成功（`install bundle successfully`），`bm dump -n com.baojifu.amapnavi` 回读确认 `versionName: 1.3.26`、`versionCode: 1000030`（`updateTime: 1796445986767`）；
    - 桥接版 APK：`hdc file send` 传送至手机 `/storage/media/100/local/files/Docs/Download/RedGreenPilot-3.0.0-LocalBridge-v7.2.apk`（`4,851,621 B`，手机端 `sha256sum` 校验 `3779edf4…e70dacbf` 完全一致）；双产物归档于 `release/harmony-1.3.26-bridge-v7.2-20261205/`。

## 2026-12-05 — 巡航页横向三色实体红绿灯灯箱放大加粗（1.75″ 1.5.10-hud-175 / 1.85″ 1.5.10-hud，鸿蒙端无需改动）
- **1.75″ 与 1.85″ ESP32 接收端（`amapnavi175/` → `1.5.10-hud-175`，`amapnavi185/` → `1.5.10-hud`）**：
  - `ui_round.cpp` 抽离 `TlBarStyle`（`kNavTlStyle` / `kCruiseTlStyle`），保持导航页紧凑尺寸（`182×44`）不变，充分利用巡航页下半屏空间将 **巡航页红绿灯箱整体放大**：
    - 灯箱尺寸由 `182×44` 放大至 **`240×60`**（1.75″ 物理高度 `78px`，居中 `CRUISE_LIGHT_CY=250`，位于 `y=205` 分隔线与下移至 `y=298` 的连接状态正中，四角圆角与含箭头总宽 `279px` 均落在安全圆 `SAFE_R=170` 内）；
    - 三颗 3D 实体玻璃灯珠半径由 `13.5px` 放大至 **`18.5px`**（直径 `37px`，1.75″ 物理直径 `48px`，单灯发光面积约增 1.9 倍），凹陷灯筒与遮光檐同步加厚；
    - 右侧内置暗底 LED 读秒窗加宽至 `76px`，数字字号由 `32px` 放大至 **`40px`**（1.75″ 物理高度 `52px`，三位数自动降档 `32px`），并分别对数字与 `--` 做精确垂直墨迹居中；
    - 左侧红绿灯领航方向箭头同步放大至 `32px`，保留每秒读秒仅局部刷新 LED 内窗的 `<0.25 ms` 零闪烁机制。
- **验证与真机部署**（1.75″ 接收端实机已刷入验证，1.85″ 镜像同步归档暂未刷写，鸿蒙端维持 `1.3.25` 无需改动）：
  - C++ 策略静态断言：8 份测试（`amapnavi175/tests/` + `amapnavi185/tests/`）全部 0 告警通过；
  - 鸿蒙主机回归：Node `v24.15.0` 运行 `.\BUILD.ps1 -Target HarmonyChecks` 全部 18 套测试套件（138 项用例，含 [test_harmony_merged_cruise.cjs](tools/test_harmony_merged_cruise.cjs) 更新为 `CRUISE_LIGHT_BOX_W=240` / `CRUISE_LIGHT_BAR_H=60` 与 `kNavTlStyle`/`kCruiseTlStyle` 断言）0 失败通过；
  - 1.75″ 固件构建：`.\BUILD.ps1 -Target Firmware175` 成功（Flash `1,461,299 B` / 46%，RAM `69,808 B` / 21%，`R:` 已解除），产出 `amapnavi175/build-output/amapnavi175.ino.bin`（`1,461,552 B`，SHA-256 `8520a5c962345ce3b8cd228de9964d83c43845cd644a497105a54fae0c2f3e76`），`esptool v5.3.0 image-info` Checksum `0xc1` 与 Validation hash（`6c51a46e…5173ed98`）均 valid，二进制回读命中 `1.5.10-hud-175`；
  - 1.85″ 固件构建：`.\BUILD.ps1 -Target Firmware185` 成功（Flash `1,161,050 B` / 36%，RAM `69,048 B` / 21%，`R:` 已解除），产出 `amapnavi185/build-migrated-output/amapnavi185.ino.bin`（`1,161,296 B`，SHA-256 `4a4b9b738751531bf2bbf3dcdcd710fa25c2ce77a4d58867fa4f468a73c4effb`），`esptool v5.3.0 image-info` Checksum `0x82` 与 Validation hash（`87845b84…1d1b5f53`）均 valid，二进制回读命中 `1.5.10-hud`；
  - 1.75″ 接收端实机刷写（`COM17`，ESP32-S3 QFN56 v0.2，MAC `80:45:6b:xx:xx:xx`，实测分区表 MD5 `8ae5f0b0668329a7700282e34d3a2343`，`otadata seq0=1/seq1=0` 激活 `app0`）：仅写入 `app0`（`0x010000..0x174D2F`，擦除 `0x010000..0x174FFF`，`1,461,552 B`）；经 stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要完全一致，写前后分区表（`0x008000..0x008FFF`，SHA-256 `0bcf1787…3feb2fcd`）与 `otadata`（`0x00E000..0x00FFFF`，SHA-256 `f94c5d78…0a17f0`）逐字节未变；串口以 `dtr=False; rts=False` 捕获重启日志确认 `Navigation receiver v1.5.10-hud-175 (ESP32-S3 1.75" 466x466 AMOLED)`、`[LCD] CO5300 ready (QSPI 40MHz, 466x466, col_offset=6, fast=1)`、`[TP] CST9217 ready @0x5A (polling)`、`[BLE] adv start=1 isAdvertising=1 name=NaviRelay-185 mtu=517`、`[BLE] app connected`、`ble=1 ffe1writes=9 hb=1 jsondrop=0 timeouts=0`，0 panic。发布镜像归档于 `release/hud-1.5.10-175-20261205/`。

## 2026-12-05 — 导航页去车道精简且导航/巡航统一采用一体化横向三色实体红绿灯灯箱（1.75″ 1.5.9-hud-175 / 1.85″ 1.5.9-hud，鸿蒙端无需改动）
- **交互式 Web 预览定版**：新建 [preview/hud-1.5.9-preview/index.html](preview/hud-1.5.9-preview/index.html)，经用户确认采用 **样式 B（一体化横向三色实体灯箱含内置 LED 读秒窗）** 与 **无灯时保留三灯暗态（`--`，不跳空）**，并同步应用至 **巡航页（`UI_CRUISE`）**。
- **1.75″ 与 1.85″ ESP32 接收端（`amapnavi175/` → `1.5.9-hud-175`，`amapnavi185/` → `1.5.9-hud`）**：
  - **导航页上半屏彻底留白清爽**：`ui_round.cpp` 移除导航页下方 5 车道箭头条（`drawLanes`）与右上角单灯读秒，上方仅保留进度弧 + 当前道路 + 居中大转向箭头，中段保持「剩余/预计 ← 距离 → 限速/摄像头」水平三列对齐。
  - **导航页 + 巡航页共用一体化横向三色实体红绿灯灯箱**（抽离共用组件 `drawTrafficLightModule()`；导航页 `LIGHT_BAR_CY=256`，车速微下移至 `SPEED_Y=286`；巡航页 `CRUISE_LIGHT_CY=248`，居于 `y=205` 分隔线与 `y=294` 连接状态正中，`LIGHT_BAR_H=44, LIGHT_BOX_W=182`）：
    - `drawPhysicalTrafficLightBar()` 直接在物理帧缓冲（`466×466` / `360×360`）以抗锯齿圆角 SDF 绘制金属渐变圆角灯箱外壳、凹陷遮光灯筒与 **左红 / 中黄 / 右绿** 三颗 3D 玻璃灯珠（激活灯珠带玻璃椭圆高光、顶部遮光檐阴影及外溢光晕；未亮两灯呈实体暗色玻璃灯珠；无灯数据时三灯均呈暗态且右侧显示 `--`）；
    - 有红绿灯领航方向时左侧自动配 `26px` 方向箭头并整组水平居中，无方向时灯箱独立居中；
    - 右侧内嵌纯暗底 LED 读秒窗（`kTlLedBg = #0C121B`，`32px` 物理 `41px` 醒目数字，≥100 自动缩至 `24px`），仅灯态或方向变化时重绘 3D 灯箱，每秒读秒跳变仅像素级精确局部刷新 LED 内窗（`<0.25 ms`），导航页与巡航页深浅双主题均保持高对比度与零卡顿。
- **验证与真机部署**（1.75″ 接收端实机已刷入验证，1.85″ 镜像同步归档暂未刷写，鸿蒙端维持 `1.3.25` 无需改动）：
  - C++ 策略静态断言：8 份测试（`amapnavi175/tests/` + `amapnavi185/tests/`）全部 0 告警通过；
  - 鸿蒙主机回归：Node `v24.15.0` 运行 `.\BUILD.ps1 -Target HarmonyChecks` 全部 18 套测试套件（138 项用例，含 [test_harmony_merged_cruise.cjs](tools/test_harmony_merged_cruise.cjs) 更新为 1.5.9 导航页/巡航页共用横向三色实体灯箱与去车道断言）0 失败通过；
  - 1.75″ 固件构建：`.\BUILD.ps1 -Target Firmware175` 成功（Flash `1,460,847 B` / 46%，较 1.5.8 减小 9.8 KB；RAM `69,808 B` / 21%，`R:` 已解除），产出 `amapnavi175/build-output/amapnavi175.ino.bin`（`1,461,104 B`，SHA-256 `8add38ec35ef0f44cac2c90771a49850a68e60541a194520d2261cb16d5b3df6`），`esptool v5.3.0 image-info` Checksum `0x40` 与 Validation hash（`cc9d3a9d…a60cea42`）均 valid，二进制回读命中 `1.5.9-hud-175`；
  - 1.85″ 固件构建：`.\BUILD.ps1 -Target Firmware185` 成功（Flash `1,160,418 B` / 36%，RAM `69,048 B` / 21%，`R:` 已解除），产出 `amapnavi185/build-migrated-output/amapnavi185.ino.bin`（`1,160,672 B`，SHA-256 `83bccec97b4a3b28eea0a5d3b998fa1bf53a8b213936eb4eb9ba1214862c30be`），`esptool v5.3.0 image-info` Checksum `0xbc` 与 Validation hash（`258ffd5c…18e9f09`）均 valid，二进制回读命中 `1.5.9-hud`；
  - 1.75″ 接收端实机刷写（`COM17`，ESP32-S3 QFN56 v0.2，MAC `80:45:6b:xx:xx:xx`，实测分区表 MD5 `8ae5f0b0668329a7700282e34d3a2343`，`otadata seq0=1/seq1=0` 激活 `app0`）：仅写入 `app0`（`0x010000..0x174B6F`，擦除 `0x010000..0x174FFF`，`1,461,104 B`）；经 stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要完全一致，写前后分区表（`0x008000..0x008FFF`，SHA-256 `0bcf1787…3feb2fcd`）与 `otadata`（`0x00E000..0x00FFFF`，SHA-256 `f94c5d78…0a17f0`）逐字节未变；串口以 `dtr=False; rts=False` 捕获重启日志确认 `Navigation receiver v1.5.9-hud-175 (ESP32-S3 1.75" 466x466 AMOLED)`、`[LCD] CO5300 ready (QSPI 40MHz, 466x466, col_offset=6, fast=1)`、`[TP] CST9217 ready @0x5A (polling)`、`[BLE] adv start=1 isAdvertising=1 name=NaviRelay-185 mtu=517`、`[BLE] app connected`、`ble=1 ffe1writes=11 hb=3 jsondrop=0 timeouts=0`，0 panic。发布镜像归档于 `release/hud-1.5.9-175-20261205/`。

## 2026-12-04 — 导航界面大号红绿灯、剩余/预计左移对齐距离、双源路段限速融合与 4 处卡顿修复（鸿蒙 1.3.25 / 1.75″ 1.5.8-hud-175 / 1.85″ 1.5.8-hud）
- **交互式 Web 预览先行定版**：新建 [preview/hud-1.5.8-preview/index.html](preview/hud-1.5.8-preview/index.html)，1:1 按 `360×360` 逻辑坐标 → `466×466` 物理像素与安全圆 `R=170` 实时对比新旧圆屏与鸿蒙底卡并经用户确认。
- **1.75″ 与 1.85″ ESP32 接收端（`amapnavi175/` → `1.5.8-hud-175`，`amapnavi185/` → `1.5.8-hud`）**：
  - **大号红绿灯标志与读秒 + 「剩余/预计」左移对齐距离**：`navi_icons.h/.cpp` 新增预乘 alpha 整数双线性缩放接口 `naviDrawLightIconScaled()`（放大不发虚、浅色底无黑边）；`ui_round.cpp` 将导航页红绿灯放大至 `46px` 灯标（1.75″ 物理 `60px`）+ `26px` 方向箭 + `40px` 读秒（物理 `52px` 原生 2bpp 字库）；将「剩余 / 预计」从左上角下移至左侧靠边左对齐（`TRIP_X=18, TRIP_Y1=156, TRIP_Y2=180`，新增 `slotDrawLeft()` 与超长自动精简，与中间黄色距离数字及右侧限速圆牌水平居中对齐）。
  - **导航页双源路段限速融合**：`cruise_policy.h` 新增 `effectiveNavSpeedLimit()`（优先高德 `spd_limit`，无值时自动回退新鲜有效的 `cr_lim` 如红绿灯领航路段限速，过期或无效绝不沿用）；`ui_round.cpp` `drawSpeedLimit()` 与主 `.ino` 导航超速红圈均改用该融合限速，经过限速摄像头后瞬间恢复显示当前路段限速。
  - **4 处导航界面卡顿修复**：
    1. **运行期串口非阻塞**：`setup()` 保留 `50 ms` 超时保证开机日志完整，进入主循环前切换 `Serial.setTxTimeoutMs(0)`，周期性 `printSummary()`、`[LCD]` 与 `[PLATE]` 均检查 `Serial.availableForWrite()`，消除未接电脑（车充供电）时每秒/每 5 秒 USB-CDC 阻塞 50 ms 的硬卡顿（`dump` 命令期间临时恢复 5000 ms）；
    2. **顶部 1/4 进度弧行裁剪加速**：`drawTopQuarterProgressArc()` 按行计算圆环有效弦区间与角度锥裁剪，配合终点/当前点平方距离早退及 SRAM 行缓冲回写，跳过 >85% 无效像素与 >98% `hypotf` 调用；
    3. **FFE2 路名位图指纹去重 + 双缓冲原子切换 + 定点双线性**：`navi_bitmap.h/.cpp` 增设 `rxBuf` 分片暂存与 FNV-1a 内容哈希比对，手机端每 3 秒兜底重推相同路名时直接跳过重绘与刷屏，多片传输过程不清旧图防闪烁，并将双线性缩放改为 16.16 定点整数运算；
    4. **超速红圈内圆弦跳过**：`fb_gfx.cpp` 预计算每行内圆无红光弦长表 `s_innerHalf[]`，超速红光开启时对中心 ~49% 区域直接走 32-bit 双像素批量字节交换。
- **鸿蒙发送端（`harmony/` → `1.3.25` / `1000029`）**：
  - [SdkRelay.ets](harmony/entry/src/main/ets/navi/SdkRelay.ets)：真实导航模式下 `handleLocation()` 同步续租当前路段限速 `limitUntilMs`（防止 5 秒后过期）；`updateMapRoute()` 新增路线坐标与路况分段签名去重，避免 `onTrafficStatusUpdate()` 未变更时触发 `NavigationRoadMap` 重复重建折线造成手机端抖动。
  - [Index.ets](harmony/entry/src/main/ets/pages/Index.ets)：导航底卡「路段限速」同步接入双源融合（高德无值时回退显示红绿灯领航实时限速并标注 `路段限速(领航)`）；放大 `navigationLightCard()` 红绿灯指示灯（`14dp → 28dp` 含方向符号）与倒计时（`25sp → 34sp` 粗体）。
- **验证与真机部署**（手机 + 1.75″ 接收端，1.85″ 暂未刷写）：
  - C++ 策略静态断言：`xtensa-esp32s3-elf-g++ -std=c++17 -Wall -Wextra -fsyntax-only` 通过 `amapnavi175/tests/` 与 `amapnavi185/tests/` 共 8 份策略测试（含新增 `effectiveNavSpeedLimit` 优先级与 TTL 过期断言）；
  - 鸿蒙主机回归：Node `v24.15.0` 运行 `.\BUILD.ps1 -Target HarmonyChecks` 全部 18 套测试套件（138 项用例，含 [test_harmony_merged_cruise.cjs](tools/test_harmony_merged_cruise.cjs) 新增导航限速续租、未变路况去重、底卡双源限速及双固件 1.5.8 源码断言）0 失败通过；
  - 鸿蒙签名构建与独立验签：`.\BUILD.ps1 -Target Harmony` 成功（22.5 s），产出 `harmony/entry/build/default/outputs/default/entry-default-signed.hap`（`136,701,065 B`，SHA-256 `d7ea5478c6a698cdae5164dd223a74be06ca8bd62970fcb51bd1219ef97e2239`），`hap-sign-tool.jar verify-app` 通过（`verify codesign success`、`Digest verify result: true`、`verify-app success`），`module.json` 回读确认 `com.baojifu.amapnavi` `1.3.25`（`1000029`）；
  - 1.75″ 固件构建：`.\BUILD.ps1 -Target Firmware175` 成功（Flash `1,470,623 B` / 46%，RAM `69,928 B` / 21%，`R:` 已解除），产出 `amapnavi175/build-output/amapnavi175.ino.bin`（`1,470,880 B`，SHA-256 `1515b273bfb4e94b469257f6c1a6ee125d70cca01d3ed5a93881b0f2c814d525`），`esptool v5.3.0 image-info` Checksum `0x24` 与 Validation hash（`64708584…e3923196`）均 valid，二进制回读命中 `1.5.8-hud-175`；
  - 1.85″ 固件构建：`.\BUILD.ps1 -Target Firmware185` 成功（Flash `1,170,426 B` / 37%，RAM `69,168 B` / 21%，`R:` 已解除），产出 `amapnavi185/build-migrated-output/amapnavi185.ino.bin`（`1,170,672 B`，SHA-256 `8569c03235fe86f74a07e84139cb9369ba1474162fdc9c62f5c778f55646c5ea`），`esptool v5.3.0 image-info` Checksum `0xde` 与 Validation hash（`c990c0e9…c1fd83`）均 valid，二进制回读命中 `1.5.8-hud`；
  - 鸿蒙手机实机安装（`<PHONE_SERIAL>` / `HBP-AL00`）：`hdc -t <PHONE_SERIAL> install -r` 覆盖安装 `1.3.25` 成功（`install bundle successfully`），`bm dump -n com.baojifu.amapnavi` 回读确认 `versionName: 1.3.25`、`versionCode: 1000029`（`updateTime: 1796375642897`）；
  - 1.75″ 接收端实机刷写（`COM17`，ESP32-S3 QFN56 v0.2，MAC `80:45:6b:xx:xx:xx`，`otadata seq0=1/seq1=0` 激活 `app0`）：仅写入 `app0`（`0x010000..0x17719F`，擦除 `0x010000..0x177FFF`，`1,470,880 B`）；经 stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要一致，写前后分区表（`0x008000..0x008FFF`，SHA-256 `0bcf1787…3feb2fcd`）与 `otadata`（`0x00E000..0x00FFFF`，SHA-256 `f94c5d78…0a17f0`）均逐字节未变；串口以 `dtr=False; rts=False` 捕获重启启动日志确认 `CO5300 ready (QSPI 40MHz, 466x466, col_offset=6, fast=1)`、`CST9217 ready @0x5A (polling)`、`[BLE] adv start=1 isAdvertising=1 name=NaviRelay-185 mtu=517`、`timeouts=0`，0 panic。发布镜像归档于 `release/hud-1.5.8-175-harmony-1.3.25-20261204/`。

## 2026-12-04 — 导航/巡航限速摄像头精准显隐（过点即退回当前路段限速）与超速红圈按超速幅度由浅变深（鸿蒙 1.3.24 / 1.75″ 1.5.7-hud-175 / 1.85″ 1.5.7-hud）
- 鸿蒙发送端（`harmony/` → `1.3.24` / `1000028`）：
  - **导航限速摄像头实时回调与过点即清**：[SdkRelay.ets](harmony/entry/src/main/ets/navi/SdkRelay.ets) 启用 `setCameraInfoUpdateEnabled(true)` 并接入高德原生 `updateCameraInfo()` / `updateIntervalCameraInfo()`，移除此前用双向直线距离扫描 `path.getAllCameras()` 导致经过后仍停留 500 m 且误包含非测速摄像头的逻辑；仅筛选**限速摄像头**（`cameraSpeed` 有效或 `CameraType.SPEED / FLOWSPEED / INTERVALVELOCITY*`）且位于前方 `0 < dist <= 500 m` 时下发 `cam_n/cam_d`，收到空列表/过点距离/坐标过点检测或车速预估过点 TTL 到期立即清零，其余时间稳定保持当前路段限速。
  - **巡航模式同步支持限速摄像头与路段限速续活**：[NaviState.ets](harmony/entry/src/main/ets/model/NaviState.ets) 在 `CruiseTelemetry` / `appendCruise()` 新增紧凑字段 `cr_cam`（1..500 m，无摄像头时发 `0` 立即清零）与 `cr_cam_ttl`（<=5000 ms）；[SdkRelay.ets](harmony/entry/src/main/ets/navi/SdkRelay.ets) 仅从 `onUpdateAimlessModeElecCameraInfo` / `onUpdateTrafficFacility` 筛选前方 `<=500 m` 限速摄像头（不把电子眼限速污染进当前路段 `cr_lim`），并在高德巡航实时 GPS 定位活跃且路段限速未被 SDK 清零期间持续刷新当前路段 `cr_lim` 租约，[Index.ets](harmony/entry/src/main/ets/pages/Index.ets) 同步透传并在演示帧默认展示路段限速 `60`。
- 1.75″ 与 1.85″ ESP32 接收端（`amapnavi175/` → `1.5.7-hud-175`，`amapnavi185/` → `1.5.7-hud`）：
  - **移除 10 秒摄像头滞留，导航/巡航统一限速牌与摄像头切换**：`ui_round.cpp` 移除导航页 `s_camSeenMs` 10 秒滞留计时器，仅在 `camN > 0 && 0 < camD <= 500` 时显示摄像头标志，过点立刻恢复显示当前路段限速；`navi_data.h` 与主 `.ino` 新增独立 `cruiseCamera`（解析 `cr_cam` / `cr_cam_ttl`），巡航页右侧圆牌同步在检测到前方限速摄像头时显示摄像头标志、过点立即切回当前路段限速。
  - **超速 360° 边缘红圈按超速幅度由浅变深平滑渐进**：`cruise_policy.h` 新增 `cruiseOverspeedExcessTenths()`、`cruiseOverspeedTargetIntensity()`（从超速 `+0.1 km/h` 极浅红微晕线性加深至超速 `20%`（限 `+12..+25 km/h`）满深红）与 `cruiseOverspeedRampStep()`（平滑淡入/淡出步进，绝不瞬间跳出）；`ui_round.cpp` `updateOverspeedEdgeGlow()` 按 30 fps 平滑渐变，轻度超速柔和稳定、中重度超速叠加随幅度加深的柔和呼吸脉冲，导航页与巡航页共用。
- 验证：
  - 鸿蒙主机回归：Node `v24.15.0` 运行 `.\BUILD.ps1 -Target HarmonyChecks` 全部 18 套测试套件（137 项用例，含 [test_harmony_merged_cruise.cjs](tools/test_harmony_merged_cruise.cjs) 新增导航/巡航限速摄像头过滤、过点即清、巡航路段限速续活及双固件源码断言）0 失败通过；
  - 鸿蒙签名构建与独立验签：`.\BUILD.ps1 -Target Harmony` 成功（17.7 s），产出 `harmony/entry/build/default/outputs/default/entry-default-signed.hap`（`136,693,493 B`，SHA-256 `8f7791dcc066cc0036b225a2c327213cc6f6696327deed01600fc72f60133649`），独立 `hap-sign-tool.jar verify-app` 通过（`verify-app success`），`module.json` 回读确认 `1.3.24`（`1000028`）；
  - 1.75″ 固件构建：`xtensa-esp32s3-elf-g++ -std=c++17` 4 项 C++ 策略静态断言全过（含由浅变深超速曲线、平滑淡入淡出步进与巡航摄像头 TTL 边界），`.\BUILD.ps1 -Target Firmware175` 成功（Flash `1,468,207 B` / 46%，RAM `60,704 B` / 18%，`R:` 已解除），产出 `amapnavi175/build-output/amapnavi175.ino.bin`（`1,468,464 B`，SHA-256 `58247fe43ef0e5dfcbca789354ffa9b4b33135a8f17d6726ce765b8811e7a59a`），`esptool image-info` Checksum `0x4b` 与 Validation hash 均 valid，二进制回读命中 `1.5.7-hud-175` 与 `cr_cam`；
  - 1.85″ 固件构建：`xtensa-esp32s3-elf-g++ -std=c++17` 4 项 C++ 策略静态断言全过，`.\BUILD.ps1 -Target Firmware185` 成功（Flash `1,168,074 B` / 37%，RAM `60,160 B` / 18%，`R:` 已解除），产出 `amapnavi185/build-migrated-output/amapnavi185.ino.bin`（`1,168,320 B`，SHA-256 `87b4283e99cb95b1ce55b4950efe19e5336e77716c9f3f38ca2810f1f83590b8`），`esptool image-info` Checksum `0xaa` 与 Validation hash 均 valid，二进制回读命中 `1.5.7-hud` 与 `cr_cam`；
  - 真机部署与回读验证（手机 + 1.75″ 接收端，1.85″ 暂未刷写）：
    - 鸿蒙手机（`<PHONE_SERIAL>` / `HBP-AL00`）：`hdc -t <PHONE_SERIAL> install -r` 覆盖安装 `1.3.24` 成功（`install bundle successfully`），`bm dump -n com.baojifu.amapnavi` 回读确认 `versionName: 1.3.24`、`versionCode: 1000028`（`updateTime: 1796351774101`）；
    - 1.75″ 接收端（`COM17`，ESP32-S3 QFN56 v0.2，MAC `80:45:6b:xx:xx:xx`，实测分区表 MD5 `8ae5f0b0668329a7700282e34d3a2343`，`otadata` 激活 `app0`）：仅写入 `app0`（`0x010000..0x17682F`，擦除 `0x010000..0x176FFF`，`1,468,464 B`）；经 stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要一致，写前后分区表（`0x008000..0x008FFF`，SHA-256 `0bcf1787…3feb2fcd`）与 `otadata`（`0x00E000..0x00FFFF`，SHA-256 `f94c5d78…0a17f0`）均逐字节未变；串口以 `dtr=False; rts=False` 捕获重启启动日志确认 `receiver v1.5.7-hud-175 (ESP32-S3 1.75" 466x466 AMOLED)`、`[LCD] CO5300 ready (QSPI 40MHz, 466x466, col_offset=6, fast=1)`、`[TP] CST9217 ready @0x5A (polling)`、`[BLE] adv start=1 isAdvertising=1 name=NaviRelay-185 mtu=517`、`timeouts=0`，0 panic。发布镜像与校验记录归档于 `release/hud-1.5.7-175-harmony-1.3.24-20261204/`。

## 2026-12-04 — 修复红绿灯在接收端每数秒频繁断开/归零问题（鸿蒙 1.3.23）
- 实测根因定位（真机 `COM17` 串口 + 华为 Pura 70 Ultra `<PHONE_SERIAL>` `hilog` 联调）：
  - 接收端 BLE 链路全程稳定（`ble=1`、`jsondrop=0`、`timeouts=0`、`ble_no_response_frames=19846` 持续递增，0 断链）；
  - 真机 `PilotFile` 日志实测 `FRESH=171`、`SAME_SOURCE_EXPIRED=216`、`SOURCE_REGRESSED=335`：上游「红绿灯领航」v7.1 每 ~5–15 秒才重新请求一次云端（单次响应已携带未来 30–90 秒的相位截止时间戳 `cur_end_ms`/`next_end_ms`），但桥接硬租约在 5 秒即写入 `SAME_SOURCE_EXPIRED`，且 JNI 毫秒时钟抖动频繁触发 `SOURCE_REGRESSED`；鸿蒙端此前收到这两类心跳即刻过期并下发 `tl_s=-1, tl_ttl_ms=0`，造成接收端每隔几秒闪烁断开。
- 鸿蒙发送端修复（`harmony/` → `1.3.23` / `1000027`，无需重刷 1.75″/1.85″ 接收端固件，亦无需重装卓易通内 v7.1 APK）：
  - **有界活体续期**：[TrafficPilotLocalClient.ets](harmony/entry/src/main/ets/navi/TrafficPilotLocalClient.ets) 新增 `MAX_LIVE_CONTINUATION_MS = 25000` 与 `continueActiveObservation()`；当且仅当同一已验证路口（三时间戳 `source_last_req_ms`/`sent_elapsed_ms`/`sent_wall_ms` 完全一致）持续收到 `<5s` 新鲜发布的 `FRESH` / `SAME_SOURCE_EXPIRED`（`sdk_status=1`）/ `SOURCE_REGRESSED`（`sdk_status=2`）活体心跳，且原始相位仍未结束时，按 `published_wall_ms` 推进 5 秒存活租约（硬上限 25 秒），不篡改 `cur_end_ms`/`next_end_ms`；离开路口（`NO_USABLE_CROSS`）、`SDK_ERROR`、`STOP`、`BASELINE`、`SOURCE_EXPIRED`、容器停写超 5 秒、超时 25 秒、未见过的历史文件或相位耗尽仍按原安全边界立即清零。
  - **450 ms 高频轮询与边界防抖**：[TrafficPilotSharedFile.ets](harmony/entry/src/main/ets/navi/TrafficPilotSharedFile.ets) 将 `POLL_MS` 由 `900 ms` 缩短至 `450 ms`（在 1 秒写入周期内双倍采样，避免首拍 `FRESH` 被后续抖动覆盖及 900 ms 盲区），新增 `remainingLeaseMs()` 并扩展跨容器瞬态 IO 错误码容错（含 `EBADF`/`EBUSY`/`EAGAIN` 等，仍保留连续 8 次失败停机保护）；[Index.ets](harmony/entry/src/main/ets/pages/Index.ets) 在剩余租约 `<=1500 ms` 时主动 `nudge()` 抢鲜拉取，并在启动实时导航/巡航（`startLiveTracking()`）时立即补发一帧当前红绿灯，消除切入导航时的 1 秒空窗。
- 验证：
  - 鸿蒙主机回归：Node `v24.15.0` 运行 `.\BUILD.ps1 -Target HarmonyChecks` 全部 18 套测试套件（136 项用例，含 [test_harmony_shared_markers.cjs](tools/test_harmony_shared_markers.cjs) 与 [test_harmony_lockscreen_light.cjs](tools/test_harmony_lockscreen_light.cjs) 新增活体续期、25s 硬上限、停写 5s 过期、立即清零与 `450 ms` 轮询回归）0 失败通过；
  - 鸿蒙签名构建与独立验签：`.\BUILD.ps1 -Target Harmony` 成功（19.8s），产出 `harmony/entry/build/default/outputs/default/entry-default-signed.hap`（`136,663,387 B`，SHA-256 `7acbf9b7eaace0bdff294b0b9f509978f91b9d0c5e9d7d5061a41e7efb39beeb`），独立 `hap-sign-tool.jar verify-app` 通过（`verify codesign success`、`Digest verify result: true`、`verify-app success`），`module.json` 回读确认 `com.baojifu.amapnavi` `1.3.23`（`1000027`）；
  - 真机安装与回读验证：按用户要求通过 `hdc -t <PHONE_SERIAL> install -r` 覆盖安装至华为 Pura 70 Ultra（`install bundle successfully`），`bm dump -n com.baojifu.amapnavi` 回读确认 `versionName: 1.3.23`、`versionCode: 1000027`（`updateTime: 1796350205978`）。

## 2026-12-03 — 接收端顶部进度弧按实时路况分色显示畅通/缓行/拥堵（鸿蒙 1.3.22 / 1.75″ 1.5.6-hud-175 / 1.85″ 1.5.6-hud）
- 鸿蒙发送端（`harmony/` → `1.3.22` / `1000026`）：
  - **紧凑 FFE1 路况条字段 `tbar`**：[NaviState.ets](harmony/entry/src/main/ets/model/NaviState.ets) 在 `NaviModel` / `buildSnapshot()` 新增可选字段 `tbar`（最多 24 位 ASCII 数字：`0`=未知、`1`=畅通、`2`=缓行、`3`=拥堵、`4`=严重拥堵，仅存在真实路况时下发，约 34 B）；`enforceFrameBudget()` 在 L1 去掉文字字段后仍超 500 B 时新增 L1.5 优先裁剪 `tbar`，保护导航核心字段不降级为心跳包。
  - **高德实时路况提取与动态刷新**：[SdkRelay.ets](harmony/entry/src/main/ets/navi/SdkRelay.ets) 新增 `encodeRouteTrafficBar()` 将全程 `AMapNaviPath` 真实路况压缩为 24 槽位并保留短段拥堵/缓行瓶颈（单槽拥堵 ≥25% 或严重拥堵 ≥20% 不被畅通平均掉）；新增 `onTrafficStatusUpdate()` 监听，导航途中实时路况变化自动刷新 `tbar` 与手机地图分段着色；选路预览启动时若主路径尚未更新则兜底沿用已选候选方案路况条，偏航重算/停止导航时清空；[Index.ets](harmony/entry/src/main/ets/pages/Index.ets)「发送演示帧」同步附带 `total_m` 与多色 `tbar` 示例，便于一键预览效果。
- 1.75″ 与 1.85″ ESP32 接收端（`amapnavi175/` → `1.5.6-hud-175`，`amapnavi185/` → `1.5.6-hud`）：
  - `navi_data.h` 与主 `.ino` 解析 `tbar`（最多 24 段），在本次导航期间缓存最新有效路况条，并于到达/结束/断流超时时与 `g_routeTotalM` 一并清零。
  - `ui_round.cpp` `drawTopQuarterProgressArc()` 在有真实路况时按全程位置分段抗锯齿着色：已行驶路段保持暗底槽，剩余进度弧及当前位置外圈按 **畅通（翠绿 `#2EDB7A`）/ 缓行（亮琥珀黄 `#FFB82E`）/ 拥堵（警示红 `#FF3B4E`）/ 严重拥堵（深暗红 `#B8102A`）/ 未知（蓝 `#3B9EFF`）** 实时分色并在段间平滑过渡（深浅双主题适配）；老版发送端或无路况时无缝回退原有绿→琥珀渐变。
- 验证：
  - 鸿蒙主机回归：`.\BUILD.ps1 -Target HarmonyChecks` 全部 18 套测试套件（135 项用例，含 [test_harmony_route_preview.cjs](tools/test_harmony_route_preview.cjs) 新增 `tbar` 瓶颈编码、L1.5 预算裁剪、`onTrafficStatusUpdate` 刷新与双固件静态断言）0 失败通过；
  - 鸿蒙签名构建与独立验签：`.\BUILD.ps1 -Target Harmony` 成功（16.6s），产出 `harmony/entry/build/default/outputs/default/entry-default-signed.hap`（`136,655,787 B`，SHA-256 `ca278e55dc8c70b0ce5b91c07d716f731bc67b7249747e308762c713684ad50c`），独立 `hap-sign-tool.jar verify-app` 通过（`verify-app success`），`module.json` 回读确认 `1.3.22`（`1000026`）；
  - 1.75″ 固件构建：`.\BUILD.ps1 -Target Firmware175` 成功（Flash `1,467,535 B` / 46%，RAM `60,688 B` / 18%，`R:` 已解除），产出 `amapnavi175/build-output/amapnavi175.ino.bin`（`1,467,792 B`，SHA-256 `3fe11082a79edc45cc08c48a5ac3ad711de95e279c2cf4af9a27e6e45630a099`），`esptool image-info` Checksum `0xa2` 与 Validation hash 均 valid，二进制回读命中 `1.5.6-hud-175` 与 `tbar`，4 项 C++ 策略测试全过；
  - 1.85″ 固件构建：`.\BUILD.ps1 -Target Firmware185` 成功（Flash `1,167,362 B` / 37%，RAM `60,128 B` / 18%，`R:` 已解除），产出 `amapnavi185/build-migrated-output/amapnavi185.ino.bin`（`1,167,616 B`，SHA-256 `ce4ea5a7e3d26ef5fdb97fc088921fc684fafa7d5b730fca0d03db07274fc2af`），`esptool image-info` Checksum `0x88` 与 Validation hash 均 valid，二进制回读命中 `1.5.6-hud` 与 `tbar`，4 项独立 C++ 策略测试全过。
  - 真机部署与回读验证（手机 + 1.75″ 接收端，1.85″ 暂未刷写）：
    - 鸿蒙手机（`<PHONE_SERIAL>` / `HBP-AL00`）：`hdc -t <PHONE_SERIAL> install -r` 覆盖安装 `1.3.22` 成功（`install bundle successfully`），`bm dump -n com.baojifu.amapnavi` 回读确认 `versionName: 1.3.22`、`versionCode: 1000026`（`updateTime: 1796305006402`）；
    - 1.75″ 接收端（`COM17`，ESP32-S3 QFN56 v0.2，MAC `80:45:6b:xx:xx:xx`，实测分区表 MD5 `e26072f13a22f8f614b8e8b48bd41d7a`，`otadata` 激活 `app0`）：仅写入 `app0`（`0x010000..0x17658F`，擦除 `0x010000..0x176FFF`，`1,467,792 B`）；经 stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要一致，写前后 `0x008000..0x00FFFF` SHA-256（`6c837f25…26465e`）逐字节未变；串口以 `dtr=False; rts=False` 捕获重启启动日志确认 `receiver v1.5.6-hud-175 (ESP32-S3 1.75" 466x466 AMOLED)`、`[LCD] CO5300 ready (QSPI 40MHz, 466x466, col_offset=6, fast=1)`、`[TP] CST9217 ready @0x5A (polling)`、`[BLE] adv start=1 isAdvertising=1 name=NaviRelay-185 mtu=517`，0 panic。发布镜像归档于 `release/hud-1.5.6-175-harmony-1.3.22-20261203/`。

## 2026-12-03 — 修复候选路线预规划卡死（ArkUI 状态 Proxy 比对）与室内快定位优化（鸿蒙 1.3.21）
- 根因修复（[Index.ets](harmony/entry/src/main/ets/pages/Index.ets)）：真机实测选中目的地后界面停留在「正在获取定位并规划候选路线…」，原因是 ArkUI `@State selectedPlace` 赋值后会将对象包装为 Observed Proxy，导致权限确认后 `this.selectedPlace !== place` 恒为真并提前退出、未调用 `sdk.previewTo()`；改为递增请求号 `previewRequestId` 与按值比对 `sameDestination()`，并保持「重算」随时可点；同步将「驾车 / 摩托车 / 摩托避高速」按钮收紧字号与内边距，避免「摩托避高速」显示省略号。
- 室内预规划快定位与防御增强（[SdkRelay.ets](harmony/entry/src/main/ets/navi/SdkRelay.ets)）：新增 `previewOrigin(hintOrigin)` 优先读取新鲜缓存定位或 `PRIORITY_LOCATING_SPEED`（6s），失败再回落精度定位或页面已取得的真实 GCJ-02 位置（无真实定位不伪造）；`extractGroupCandidates()` 对 `getPath(i)` 补 `12 + i` 回退，并输出 `SdkRelay` 预规划阶段 `hilog` 便于真机观测。
- 版本升至 `1.3.21`（`1000025`），[test_harmony_route_preview.cjs](tools/test_harmony_route_preview.cjs) 新增模拟 ArkUI `@State` Proxy 与室内定位超时回落用例。
- 验证：
  - `.\BUILD.ps1 -Target HarmonyChecks`：全部 18 套测试套件（134 项用例）0 失败通过；
  - `.\BUILD.ps1 -Target Harmony`：编译签名成功（16.4s），产出 `entry-default-signed.hap`（`136,640,518 B`，SHA-256 `e629e28ea5c9241d492ce316fcb48356bc58ac03f18ff7e62999152e533af3be`）；独立 `hap-sign-tool.jar verify-app` 通过（`verify codesign success`、`Digest verify result: true`、`verify-app success`）；
  - 真机覆盖安装至 `<PHONE_SERIAL>`（`HBP-AL00`，`install bundle successfully`），`bm dump -n com.baojifu.amapnavi` 回读确认 `1.3.21`（`versionCode: 1000025`，`updateTime: 1796301184775`）。

## 2026-12-03 — 手机端目的地搜索显示距离、实时路况、候选路线与预计用时（鸿蒙 1.3.20）
- 鸿蒙 App（`harmony/` → `1.3.20` / `1000024`）：
  - **搜索候选与最近目的地实时距离**：`Index.ets` 打开搜索框或获取当前位置时自动取真实 GCJ-02 起点（优先复用地图/导航当前位置，必要时经 `LocationKit` + `CoordinateConverter` 转换；无真实定位时不虚构距离），在搜索结果与「最近导航」每条候选右侧展示真实直线距离（如 `450 米`、`3.3 公里`）。
  - **多候选路线预规划、实时路况与用时对比**：`SdkRelay.ets` 新增 `previewTo()`、`selectPreviewRoute()`、`startPreviewedRoute()` 与 `clearRoutePreview()`，选定目的地后通过高德 `independentCalculateRoute` 拉取最多 3 条候选方案，提取每条方案的标签、总距离、预计用时、红绿灯数量、预估过路费以及按真实 `AMapNaviLink` / `AMapTrafficStatus` 汇总的路况摘要（`全线畅通` / `缓行` / `拥堵` / `严重拥堵` / `路况未知`）与最多 24 段比例路况色条；切换「驾车 / 摩托车 / 摩托避高速」自动重算预览方案；点击「开始导航 / 模拟导航」直接移交已选 `AMapNaviPathGroup` 启动导航，不重复算路。
  - **高德实时路况图层与多路线分色绘制**：`NavigationRoadMap.ets` 默认开启实时路况图层（`setTrafficEnabled(true)`）并在地图右上角新增「路况 开 / 路况 关」一键切换；预览阶段同时在地图绘制全部候选路线（未选方案半透灰蓝置于底层，已选方案置顶按真实路况绿/黄/红/深红分段着色，兼容待机态与巡航态预览），正式导航/模拟导航同样按路况分段着色。
- 验证：
  - 鸿蒙主机回归：`.\BUILD.ps1 -Target HarmonyChecks` 全部 18 套测试套件（133 项用例，含新增 `tools/test_harmony_route_preview.cjs`）0 失败通过；
  - 鸿蒙签名构建与独立验签：`.\BUILD.ps1 -Target Harmony` 构建签名成功（15.1s），产出 `harmony/entry/build/default/outputs/default/entry-default-signed.hap`（`136,633,062 B`，SHA-256 `71518ab6ec445e64c0a0e0dd59b01e88a5f90911105ece487112a5a85189417c`）；独立 `hap-sign-tool.jar verify-app` 通过（`verify codesign success`、`Digest verify result: true`、`verify-app success`），叶证书指纹 `23:DB:FD:3C…4A:B2`（有效 `2026-11-30 ~ 2027-11-30`），包内 `module.json` 回读确认 `com.baojifu.amapnavi` `1.3.20`（`1000024`）。
  - 真机安装回读：已按用户要求通过 `hdc -t <PHONE_SERIAL> install -r` 覆盖安装至 HBP-AL00（Pura 70 Ultra，`install bundle successfully`），`bm dump -n com.baojifu.amapnavi` 回读确认已装版本为 `1.3.20`（`versionCode: 1000024`，`updateTime: 1796300596169`）。

## 2026-12-03 — 新增 Waveshare 1.75″ AMOLED 硬件目标 Navigation 固件（`amapnavi175/` → `1.5.5-hud-175`）
- 仅参考 `D:\MOTO NAV\MotoNav\firmware\boards\175\MotoNav` 的屏幕与板级硬件定义，在现行 `amapnavi185/`（`1.5.5-hud`）基础上独立新增 `amapnavi175/` 目录（不混用 `amapnavi185/` 硬件目标）：
  - **硬件驱动层**：
    - `board_pins.h`：按 Waveshare ESP32-S3-Touch-AMOLED-1.75 引脚配置 CO5300 QSPI（`CS=12, SCK=38, D0..D3=4..7, RST=39, col_offset=6, 466×466`）、CST9217/CST92xx I²C 触摸（`SDA=15, SCL=14, INT=11, RST=40, 0x5A`）、BOOT 实体键（`GPIO0`）及 1-bit SDMMC 备用引脚（`CLK=2, CMD=1, DATA=3, CS=41`）；不改动 AXP2101 供电设置。
    - `panel_co5300.h/.cpp`：40MHz QSPI + `Arduino_CO5300` 初始化，采用与实机验证一致的整帧 `writeAddrWindow(0,0,466,466)` + 双内部 DMA 缓冲（`8×466` 条带）流水线推屏；亮度控制改走 CO5300 寄存器 `0x51`（0% 触发 `displayOff()`，非 0% 唤醒并调光）。
    - `touch.cpp`：接入 `SensorLib` `TouchDrvCST92xx`，采用无 GPIO ISR 轮询（触摸/INT 低电平时 12ms、空闲 40ms）与 80ms 防丢点松手保护，手势阈值按 466px 适配至 70px，保留长按切主题、上下滑调亮度、防误触忽略短按与 3 秒关机行为。
  - **466×466 原生高清渲染与完整 Navigation 功能**：
    - 保持逻辑布局 `360×360` 按 `233/180` 精确映射到 `466×466`；运行 `amapnavi175/tools/gen_font.ps1` 重新生成 `21/26/31/41/52/72` 六档 2-bpp 抗锯齿字库（183 字符，0 缺字）；`navi_text.cpp`、`navi_bitmap.cpp`（FFE2 路名双线性直绘）、`navi_icons.cpp`（高德转向/车道/摄像头/红绿灯图标）、顶部 1/4 剩余路程进度弧、限速圆牌及 `FbGfx::flush()` 360° 超速边缘呼吸红光（物理半径 `163..233`）全部在 `466×466` 物理缓冲原生渲染。
    - 完整保留 `1.5.5-hud` 全部页面与协议（无框全屏待机/导航/红绿灯领航/独立巡航/3 秒到达结束页、BOOT 短按切主页/巡航页、NimBLE `0xFFE0/FFE1/FFE2`）；BLE 广播名保持 `NaviRelay-185` 以免改端即插即用兼容现行鸿蒙 `1.3.19` 与安卓端。
  - **统一构建集成**：`BUILD.ps1` 新增 `-Target Firmware175`（沿用临时 `R:` 路径映射，结束后解除）。
- 验证：
  - C++ 策略静态断言：`xtensa-esp32s3-elf-g++ -std=c++17 -fsyntax-only` 通过 `amapnavi175/tests/` 下 `cruise_policy_compile_tests.cpp`、`navigation_timing_policy_compile_tests.cpp`、`traffic_light_policy_compile_tests.cpp`（均退出码 0），UI 中文字库 0 缺字。
  - 固件构建：`.\BUILD.ps1 -Target Firmware175` 编译通过（Flash `1,466,791 B` / 46%，动态内存 `60,632 B` / 18%，临时盘符 `R:` 已解除），产出 `amapnavi175/build-output/amapnavi175.ino.bin`（`1,467,040 B`，SHA-256 `64be2d52f5134b4478b1eda7aa6a6ed1307181c152e45133b237bbce55342ceb`）与 `amapnavi175.ino.merged.bin`（`0x10000` 偏移与应用镜像逐字节一致）；`esptool v5.3.0 --chip esp32s3 image-info` 核验 Checksum `0x58` 与 Validation hash（`1a85e9fef38e7d8d041d22629ce220441f903dbf095ab324322df87240b60951`）均 valid，二进制回读命中 `1.5.5-hud-175`、`NaviRelay-185`、`CO5300 ready`、`CST92xx`。
  - 真机全新烧录与实机启动核验：按用户明确要求向 `COM17`（ESP32-S3 QFN56 v0.2，MAC `80:45:6b:xx:xx:xx`，8MB OPI PSRAM，32MB Flash，实测分区表 MD5 `8ae5f0b0668329a7700282e34d3a2343`）执行全新烧录。写前先通过 ROM `--no-stub` 备份原控制区 `0x000000..0x00FFFF`（SHA-256 `8445535c…`），随后写入完整全新镜像 `amapnavi175_v1.5.5-hud-175_full_0x0.bin`（`0x000000..0x17629F`，擦除 `0x000000..0x176FFF`，含 Bootloader、分区表、清空 NVS、`boot_app0` 及 `app0`）。独立 stub（`0x0` 全镜像 `1,532,576 B`）与 ROM `--no-stub`（`0x10000` 应用镜像 `1,467,040 B`）双重 `verify-flash` 均输出 `digest matched`。硬复位及软件重启启动日志确认 `receiver v1.5.5-hud-175 (ESP32-S3 1.75" 466x466 AMOLED)`、`[LCD] CO5300 ready (QSPI 40MHz, 466x466, col_offset=6, fast=1)`、`[FB] 466x466 (psram=1)`、`timeouts=0`、`[BLE] adv start=1 name=NaviRelay-185`、`app connected (mtu=517)`、`[BTN] short press -> cruise`，0 panic。部署证据归档于 `release/hud-1.5.5-175-20261203/`。

## 2026-12-03 — 去除 1.85″ 圆屏外圈灰色细环实现真无框全屏（固件 1.5.5-hud）
- 移除 `amapnavi185/ui_round.cpp` 中待机/导航/红绿灯/巡航/到达 5 个页面在 `r=172..173` 绘制的外圈装饰细环 `drawRing(P.line)`，并移除顶部 1/4 进度弧外侧的灰环补绘；深浅双主题下屏幕边缘彻底无灰线，实现真无框全屏显示（巡航页中部分隔横线保留）。
- 固件版本号升至 `1.5.5-hud`。
- 验证：`.\BUILD.ps1 -Target Firmware185` 编译通过（Flash `1,166,638 B` / 37%，动态内存 `60,072 B` / 18%，`R:` 已解除），产出 `amapnavi185/build-migrated-output/amapnavi185.ino.bin`（`1,166,896 B`，SHA-256 `0f3d91b092d06ca8a614fbca2d313b55ce5e7363f84f754d113e861a30637e91`，`esptool image-info` Checksum `0x28` 与 Validation hash 均 valid，内含版本串 `1.5.5-hud`）。已按实测分区刷入 `COM18` `ota_0`（`0x010000..0x12CE2F`，擦除 `0x010000..0x12CFFF`），stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要一致、`0x008000..0x00FFFF` 逐字节未变；硬复位启动日志确认 `receiver v1.5.5-hud`、`[LCD] display ready, 360x360`、`[BLE] app connected`（`mtu=517`）、`timeouts=0`、0 panic。部署证据归档于 `release/hud-1.5.5-borderless-20261203/`。

## 2026-12-03 — 1.85″ 固件全屏视觉升级与鸿蒙路线总长同步（固件 1.5.4-hud / 鸿蒙 1.3.19）
- ESP32 1.85″ 固件（`amapnavi185/` → `1.5.4-hud`）：
  - **顶部 1/4 圆弧剩余路程进度条**：在导航页 `UI_NAV` 顶部 `-135°` 至 `-45°`（90° 对称 12 点居中，`r=171`、宽 `6px`）新增抗锯齿剩余路程进度弧（绿→琥珀渐变 + 当前位置白绿圆点 + 终点标点）；优先读取协议字段 `total_m`，兼容旧版未发 `total_m` 的发送端自动按本次导航首帧/最大 `dist_m` 追踪全程距离，并在导航结束或超时复位时清零。
  - **导航与巡航双模式 360° 边缘渐变超速红光**：在 `FbGfx::flush()` 条带推屏阶段新增零额外帧缓冲的 360° 径向红光霓虹晕影后处理（`r=126..180` 平滑渐变，`r<=126` 中央纯黑底色与信息完全清晰，支持 1.4s 呼吸脉冲）；导航页接入与巡航同源的 2 秒连续超速防抖（`cruiseUpdateOverspeed`），导航页（`UI_NAV`）与巡航页（`UI_CRUISE`）超速时均触发 360° 边缘呼吸红光与红字车速提醒，退出超速或切回待机/红绿灯/到达页立即归零。
  - **1.85″ 圆屏边缘裁切加固**：6 车道条最大宽度收紧至 `276px`（每格 44px，外角半径 `168.4 < SAFE_R 170`）、顶部路名下移至 `ROAD_Y=35`（`maxH=22`、`maxW=156`，避让顶部进度弧无裁切）、左侧行程文字微调至 `TRIP_CX=82` 落在安全圆内。
- 鸿蒙 App（`harmony/` → `1.3.19` / `1000023`）：
  - `NaviModel` / `buildSnapshot()` 新增 `total_m`（路线总距离，米，仅有效正值时写入以保持 FFE1 500 字节预算精简）；`SdkRelay` 从 `AMapNaviPath.getAllLength()` 提取路线总长（缺失时回落 `mRouteRemainDis` 最大值，偏航重算与停止导航时重置）。
- 验证：
  - 鸿蒙主机回归：`.\BUILD.ps1 -Target HarmonyChecks` 全部 17 套测试套件（128 项断言，含新增 `tools/test_harmony_route_progress.cjs`）0 失败通过；
  - 固件策略静态断言：`xtensa-esp32s3-elf-g++ -std=c++17 -fsyntax-only` 通过 `cruise_policy_compile_tests.cpp`、`navigation_timing_policy_compile_tests.cpp`、`traffic_light_policy_compile_tests.cpp`（全部退出码 0）；
  - 1.85″ 固件构建：`.\BUILD.ps1 -Target Firmware185` 编译成功（Flash 占用 `1,166,798 B` / 37%，动态内存 `60,072 B` / 18%，临时盘符 `R:` 已解除），产出 `amapnavi185/build-migrated-output/amapnavi185.ino.bin`（`1,167,056 B`，SHA-256 `dcf037b366f61b19c8283c1648341326a5ff2f642762578757ae2780ebf8ef54`，二进制已回读确认内含版本串 `1.5.4-hud`）；
  - 鸿蒙签名构建与独立验签：`.\BUILD.ps1 -Target Harmony` 构建签名成功（19.8s），产出 `harmony/entry/build/default/outputs/default/entry-default-signed.hap`（`136,497,085 B`，SHA-256 `35b4d6e5b961b41e1038346eab31ebb8bc3cf38bc4d4145738c42efcec90e27a`）；独立 `hap-sign-tool.jar verify-app` 通过（`verify codesign success`、`verify-app success`），叶证书指纹 `23:DB:FD:3C…4A:B2`（有效 `2026-11-30 ~ 2027-11-30`）与 Profile SHA-256（`94fbf378…7512`）一致。
  - 真机部署与回读验证：
    - Pura 70 Ultra（`<PHONE_SERIAL>`）已覆盖安装鸿蒙 `1.3.19`（`1000023`），`bm dump` 回读确认版本一致；
    - `COM18`（ESP32-S3，MAC `28:84:85:xx:xx:xx`）实测分区表 MD5 `8ae5f0b0668329a7700282e34d3a2343`、`otadata` 选中 `ota_0`，已备份原 `1.5.3-cruise` 元数据与扇区扩展后仅写入 `ota_0`（`0x010000..0x12CECF`，擦除 `0x010000..0x12CFFF`），经 stub 与 ROM `--no-stub` 双重独立 `verify-flash` 摘要一致、`0x008000..0x00FFFF` 逐字节未变，硬复位启动日志确认 `receiver v1.5.4-hud`、`[LCD] display ready, 360x360`、`[BLE] adv start=1`、0 panic。部署证据归档于 `release/hud-1.5.4-harmony-1.3.19-20261203/`。

## 2026-12-03 — 锁屏红绿灯读秒全链路保活加固（鸿蒙 1.3.18）
- 共享文件锁屏自愈与瞬态 IO 容错：`PilotFileBinding.ets` 新增 `reactivatePilotFile()` 原地重新激活持久化只读授权；`TrafficPilotSharedFile.ets` 在锁屏/后台遇权限错误时先自动重激活再回落已有只读 FD，对跨容器瞬态 IO 错误（`ENOENT/EAGAIN/EBUSY/EINTR/EIO` 等）容忍连续重试（最多 8 次）而非单次异常直接永久停机并关闭持久恢复开关。
- 锁屏唤醒零延迟补拉：`TrafficPilotSharedFile.ets` 与 `TrafficPilotLocalClient.ets` 新增 `nudge()` 立即唤醒拉取（支持 `inFlight` 完成后无缝接力）；`Index.ets` 在锁屏过渡（已连接时抢鲜推帧）、系统后台长时任务从暂停恢复（`onBackgroundActive`）、BLE 断线重连就绪时立即触发 `nudge()` 并补推最新灯态；将共享文件与配对码后台推送心跳调至 `800 ms`，降低后台定时抖动导致的读秒空洞风险。
- 后台任务与状态可见性修复：用户主动扫描或点击连接 ESP32 时调用 `allowBackgroundOnUserAction()`，修复此前后台任务被取消/拒绝后重连设备不再重新申请长时任务的问题；在「红绿灯」页新增「锁屏读秒保活」状态卡片与恢复入口；`EntryAbility.ets` 记录前后台切换状态。
- 版本号升至 `1.3.18`（`1000022`），新增 `tools/test_harmony_lockscreen_light.cjs` 专项回归测试，并在 WEB 演示中新增「模拟手机锁屏」实时同步验证。
- 验证：`.\BUILD.ps1 -Target HarmonyChecks` 全部 16 套测试套件（126 项断言）0 失败通过；`.\BUILD.ps1 -Target Harmony` 构建签名成功（16.3s），产出 `harmony/entry/build/default/outputs/default/entry-default-signed.hap`（136,489,862 字节，SHA-256 `37810482f02192d3b7faed950d4e49b422d1f990933425d4c8be110d197fb4fe`）；独立 `hap-sign-tool.jar verify-app` 通过（`verify codesign success`、`verify-app success`），证书链 SHA-256（`249a4d97…06c9`）与 Profile SHA-256（`94fbf378…7512`，有效至 `2027-11-30`）与已装 `1.3.15` 逐字节一致。本轮仅编译验签与 WEB 演示，未执行真机安装或固件刷写。

## 2026-12-03 — 巡航页合并进导航页并接入高德巡航数据（鸿蒙 1.3.17）
- 合并独立巡航页至导航页：底部导航栏精简为「导航 / 红绿灯 / 设备 / 状态 / 测试」五页，在导航页高德路网地图之上直接支持一键「开始巡航 / 停止巡航」，巡航期间顶部仍可搜索目的地直接切入导航；同步修正导航页红绿灯卡片跳转索引至「红绿灯」页。
- 巡航接入高德地图数据：`SdkRelay` 巡航模式启用高德全量探测（`setCruiseDetectedMode(3)` + `startAimlessMode(3)`），将高德 `onLocationChange` 的绑路坐标与航向同步至导航页高德地图实时跟随；高德巡航 GPS 车速（3 秒租约）与 `onUpdateNaviSpeedLimitSection` 路段限速（5 秒租约）优先供巡航页与接收端使用（高德暂无新鲜速度时平滑回退系统 GNSS，前方电子眼/道路设施/拥堵信息以独立高德提醒条展示，不冒充当前路段限速）。
- 版本号升至 `1.3.17`（`1000021`），新增合并巡航与高德巡航数据源回归测试（`tools/test_harmony_merged_cruise.cjs`），并提供 `preview/harmony-1.3.17/index.html` 离线交互式 WEB 演示；同步增强 `NavigationRoadMap` 在巡航脱离跟随时显示「跟随」按钮。
- 验证：`.\BUILD.ps1 -Target HarmonyChecks` 全部 15 套测试套件（121 项断言）0 失败通过；`.\BUILD.ps1 -Target Harmony` 构建签名成功（15.9s），产出 `harmony/entry/build/default/outputs/default/entry-default-signed.hap`（136,470,469 字节，SHA-256 `74940a93b610b82e30994033f5c963be4aa7901c8587b05324aa661dafb22cff`）；独立 `hap-sign-tool.jar verify-app` 通过（`verify codesign success`、`verify-app success`），证书链 SHA-256（`249a4d97…06c9`）与 Profile SHA-256（`94fbf378…7512`，有效至 `2027-11-30`）与已装 `1.3.15` 逐字节一致。本轮仅编译验签与 WEB 演示验收，未执行真机安装或固件刷写。

## 2026-12-03 — 第一阶段鸿蒙主线修复（车道协议、FFE2 路名、导航限速、算路模式、BLE 加固与构建集成）
- 修正鸿蒙 `SdkRelay` 车道协议错位：`lane_arrow` 改为映射高德 `LaneAction` 动作码（`0..23`）而非 3-bit 掩码，按 `frontLane != LANE_ACTION_NULL (255)` 区分推荐车道 `lane_opt`（0/1）与子方向掩码 `lane_rec_dir`（1/2/4），最多截断 6 条车道，并补清 `handleHideLane()` 中的 `laneRec`。
- 拆分导航页路段限速与巡航独立限速：真实导航中 `spd_limit` 持续沿用 SDK 当前路段限速（随 `speed=0`、偏航重算或停止清除），巡航独立限速 `cr_lim` 继续保持严格的 5 秒租约，模拟导航仍不向接收端发送真实限速；同时允许高德定位回调 `-500 ms` 以内的墙钟微负偏避免整点丢弃。
- 接入摩托车算路策略：支持在驾车、摩托车（默认）、摩托车（不走高速）之间切换（`AMapCarInfo.setCarType("11")` + `PathPlanningStrategy.MOTOR_MULTIPLE_*`），按偏好持久化，保留驾车默认兼容既有回归测试。
- 补齐鸿蒙 `0xFFE2` 文本位图通道：新增 `NaviTextRenderer.ets`（2x 超采样 2-bit 4 级灰度位图 + 24 B `"NB"` 分片帧编码），支持接收端导航页当前路名（area1）、下一路名（area2）与待机页标题（area4）渲染、3 秒兜底重推及退出导航清屏，不发送固件未绘制的 area3。
- 加固鸿蒙 `BleClient` 与页面控制：补齐 FFE1 500 字节预算裁剪、异步 `setBLEMtuSize(517)` 短暂等待避免首包 20 B 碎分片、扫描会话连续直连超时回退重新扫描、`monotonicMs() < 0` 防死循环、`onEsp32Button` 允许中断重连、以及本机配对桥接的定时推送与蓝牙后台长时任务支持。
- 扩展统一构建入口 `BUILD.ps1` 增加 `-Target Harmony`（支持 `-Unsigned` 跳过签名仅验证 ArkTS 编译与 `PackageHap`）与 `-Target HarmonyChecks`（自动串行执行全部鸿蒙主机回归测试），版本号升至 `1.3.16`（`1000020`）。
- 验证：修复 F 盘 `harmony/oh_modules` 15 个缺失模块软链（`ohpm install --all`）；同步本机 2026-11-30 重新签发的有效调试签名配置至 `harmony/build-profile.json5`（Profile 有效期至 2027-11-30，与已装 1.3.15 同链同 Profile）；`.\BUILD.ps1 -Target HarmonyChecks` 14 套共 118 项回归断言全绿（含新增 `test_harmony_stage1_fixes.cjs` 7 项）；`.\BUILD.ps1 -Target Harmony` 完整通过 `CompileArkTS`、`PackageHap`、`PackingCheck` 与 `SignHap`，产出可覆盖安装的签名包 `entry-default-signed.hap`。本轮仅编译校验，未执行真机安装或固件刷写；实机路名位图、车道图标与摩托车算路效果待安装后核验。

## 2026-12-02 — 最近导航目的地
- 导航搜索栏在本机记住最近启动过实车导航的五个目的地，按最近使用排序，便于再次选择。
- Pura 70 Ultra 已覆盖安装 1.3.15（1000019），包管理器已回读确认版本。111 项主机回归通过，含最近地点的去重、五条上限、重启读取、启动失败和模拟导航不入库。[发布记录](release/harmony-recent-destinations-1.3.15-20261202/hap-validation.json)

## 2026-12-02 — 巡航持续等待定位
- 针对 Pura 实测只收到网络定位时的搜星过程，区分系统定位、卫星可见和实际测速，保留有效的连续搜星请求。
- Pura 70 Ultra 已安装 1.3.14。上一版实机首个 45 秒收到了 3 次网络位置、0 次卫星测速。按用户要求结束测试，新版实机搜星和接收端实际车速待验证。

## 2026-12-02 — 巡航车速定位恢复
- 修复定位首次订阅失败后仍发送巡航心跳却不再订阅的问题，并检查持续巡航期间定位停更后的恢复。车速仅采用仍在有效期内的真实采样。
- 鸿蒙 1.3.13 已装到 Pura 70 Ultra；巡航期间关闭并恢复系统定位，实机记录捕获开关关闭及恢复订阅，暂未获得有效卫星车速。单包蓝牙写入及重试按提交时间重算有效期，去除提前扣除的 240 ms，101 项主机回归通过。[定位开关核验](release/harmony-cruise-gps-recovery-1.3.13-20261202/verification/pura-location-recovery.json)

## 2026-12-02 — 巡航灯态与限速间歇消失
- 排查 12 月 1 日晚间的实机记录，修正共享桥接收到旧一代数据时使当前有效路口提前失效的问题，保留原观测截止时间。
- Pura 70 Ultra 已安装鸿蒙 Navigation 1.3.12，兼容现有 v7.1 写端。实拍同期记录显示蓝牙写入持续且有源数据回退、同代超时；87 项鸿蒙主机回归及独立接收端策略回放通过。[录像同期记录](release/harmony-cruise-light-order-1.3.12-20261202/verification/cruise-video-and-pura-log.json)

## 2026-12-02 — 导航地图偏移后自动回中
- 手动拖动或查看全览后，松手五秒恢复地图跟随；后续触摸重新计时。
- 已在 Pura 70 Ultra 安装鸿蒙版 1.3.11。模拟导航实测第二次拖动松手后 5004 ms 回中，全览后 5007 ms 恢复跟随；回中后车标中心偏差 1 像素。[真机计时](release/harmony-auto-recenter-1.3.11-20261202/verification/auto-recenter-pura.json)

## 2026-12-02 — 导航页搜索联想与模拟跟随视角
- 放大导航车标，改为前向立体箭头，并在粗路线与浅色路网上核对对比度。
- 将目的地搜索移至导航页顶部，输入时显示最多八个候选；加粗路线并在模拟跟随中保持车头向上、车标居中，接入当前路段限速显示。
- Pura 70 Ultra 已覆盖安装鸿蒙版 1.3.10（1000014）。实机联想列表可滚动查看八项，模拟行进两张截图中，朝上车标可见部分约 132 × 146 像素，锚点距物理屏幕中心最多 1 像素。本次抽查路段未收到数值限速，显示横线。[实机画面](release/harmony-3d-navigation-1.3.10-20261202/verification/04-simulation-motion.jpeg)

## 2026-12-02 — 高德鸿蒙原生搜索授权
- 将现有 HarmonyOS Key 的 AppID 改绑为 Pura 上 Navigation 1.3.8 的实际签名标识，并从控制台刷新回读核对。高德原生 POI 关键词搜索“东莞厚街万达广场”返回 1000，10 个可用候选。[真机验证](release/arrival-persistent-bridge-20261201/verification/amap-native-search-binding-20261202.json)

## 2026-12-01 — 导航到达提示与灯态文件恢复
- 接收端到达提示停留三秒后回到主页面。鸿蒙 Navigation 记住用户选定的灯态文档，启动时尝试恢复已有读取授权。
- Pura 上的 1.3.8 已通过强制结束进程后的自动读取、手动停止保持及一键继续验证。接收端 1.5.3 已备份刷入并独立校验；到达和手动结束的实机提示均在 3000 毫秒后回到主页，重复到达帧不延长提示。

## 2026-12-01 — 导航熄屏与接收端会话
- 调整鸿蒙导航在蓝牙接收端连接时的后台任务和导航会话诊断，分别核对模拟和 GPS 导航的有效回调、蓝牙输出及停止条件。
- 接收端导航页去掉底部车道指示箭头的矩形外框和格间黄线，保留车道箭头本身。
- Pura 70 Ultra 已安装 1.3.7，COM18 完整备份后已刷入接收端 1.5.2 并通过独立校验。连续熄屏 128.6 秒的模拟路测台架窗口中，接收端解析 123 条完整引导帧、丢弃 0 条。按照片重放三个左转和一个掉头的台架场景，接收端屏幕回读确认车道区域黄色像素为 0，四个箭头均在。

## 2026-12-01 — 鸿蒙模拟导航和路网地图
- 在导航页加入针对所选目的地的模拟导航，接入高德地图显示路网、规划路线及导航进度。
- 1.3.6 已在 Pura 70 Ultra 验证：未选目的地即可看到真实道路及路名；前往东莞厚街万达广场的模拟和 GPS 导航都取得 131 个实际路线点。验证了模拟推进、路线全览和停止，测试结束后恢复了巡航、灯态文件及 ESP32 连接。

## 2026-12-01 — 鸿蒙导航页红绿灯读秒
- 在导航页显示所选方向的真实桥接灯色和剩余秒数，使用和接收端相同的灯态来源及有效期。
- 鸿蒙 1.3.5 已安装到 Pura 70 Ultra，实际 GPS 导航中确认卡片可见，点击可进入桥接设置，测试后已恢复巡航与 ESP32 连接。现场无有效路口读秒，三色、四方向及过期隐藏通过六组专项回归。

## 2026-12-01 — 鸿蒙高德目的地搜索与导航
- 在鸿蒙 Navigation 接入高德原生 POI 关键词搜索，按用户选择的地点算路，分别提示搜索、定位与算路状态。
- 主面板拆分为固定底栏的导航、巡航、红绿灯、设备、状态和测试六页，运行中的服务仍由同一页面管理。
- Pura 实测原生导航 SDK 内置关键词和提示接口均返回空；1.3.4 使用独立的高德鸿蒙搜索 SDK 报告真实错误码，并提供用户可选的系统地址查询。系统结果标明来源并按实际坐标送高德算路。导航支持可选城市条件。
- 1.3.4 已在 Pura 上验签安装并点验六菜单。高德搜索返回 1008；通过系统匹配厚街万达广场并选择地点后，高德从手机实际位置成功开始导航，ESP32 已解析导航帧。已结束测试路线、恢复巡航和桥接。

## 2026-12-01 — 路测后的蓝牙与巡航恢复修复
- 红绿灯领航 v7.1 的共享记录附带来源原因，鸿蒙端累计每类原因的切换次数。用于区分同代缓存过期、SDK 返回错误、无可用路口和主动停止；灯态仍按原有 5 秒时效校验。
- 排查鸿蒙端重复扫描回调干扰现有连接、服务发现未完成即显示已连接，以及接收端跨连接保留半帧问题。保留真实灯态的来源和过期校验。
- 红绿灯领航 v7.1、鸿蒙 Navigation 1.3.2、接收端 1.5.1 已安装。设备主动巡航时，手机对意外断连的台架恢复时间为 2.189 秒；新接收端熄屏自动重连后连续收到巡航心跳。更长熄屏测试发现 16:47:28 卓易通记录领航应用 FREEZE，共享文件停止更新，随后蓝牙仍收发正常。详见 `release/road-reconnect-20261201/`。

## 2026-12-01 — 卓易通共享灯态文件写入修复
- Pura 70 Ultra 的卓易通文件选择器新建了 0 B 文件，返回后红绿灯领航仍显示输出已停止。新增用户主动开启的下载目录写入入口，目标为 `Download/Navigation/Navigation-traffic.json`。鸿蒙端区分已收到的暂无灯态记录与空文件。
- 安卓 v7 和鸿蒙 1.3.1 已在 Pura 上覆盖安装。红绿灯领航位于前台后锁屏，103.2 秒熄屏测试中观测到 90 次文件更新、91 次蓝牙整帧写入；鸿蒙端位于前台后锁屏的对照测试中记录到 0 次文件更新。测试期间路口灯态为空，结果归档在 `release/redgreen-pilot-v7-harmony-1.3.1-20261201/`。

## 2026-12-01 — 红绿灯领航安卓版 v6 与鸿蒙 Navigation 1.3.0
- 重新安排安卓原菜单的底部布局；保留原厂 SDK、账号逻辑、资源和动态库。安卓端通过用户选择的共享文件向鸿蒙端交付真实灯态。保留已有签名广播和本机桥接。
- 鸿蒙客户端添加文件选择与失效检查，保留蓝牙、定位长时任务。APK、适用于 Pura 70 Ultra 的已签名 HAP 及验证记录归档。共享文件是否可跨卓易通持续就地更新、实际熄屏时效须真机验证。


## 2026-11-30 — Android 1.2.3 熄屏诊断
- 短时诊断由用户主动启动和复制。记录应用服务节拍、系统定位回调、灯态广播和 BLE 写入计数，用于定位卓易通熄屏断流。
- 保留通信协议和定位权限策略，不在诊断记录中保存经纬度、配对码或原始帧；Android 编译并独立验签。真机故障归因待收集诊断证据。


## 2026-11-30 — Android 1.2.2 蓝牙重连恢复心跳
- 周期心跳随 GATT 服务就绪、断链与停止管理。服务发现慢或重连跨过原周期时，恢复连接后重新发送和调度心跳。
- 本地心跳与 BLE 写入间隔使用单调时钟。经过 Android 编译及既有证书校验；卓易通宿主熄屏保活仍须真机验证。


## 2026-11-30 — 红绿灯领航 v5 应用内桥接入口
- 卓易通内红绿灯领航新增「播报设置」顶部的「鸿蒙本机桥接」入口。配对码和连接控制移到后台设置顶部，页面可上下滚动。
- 使用原签名、原厂应用包名和原有签名保护；保持 v4 本机桥接协议及安卓广播。APK 构建、独立签名及主机回归通过；卓易通安装和窗口显示待真机确认。


## 2026-11-30 — 鸿蒙 1.2.1 桥接设置首屏
- 将红绿灯领航桥接、配对码和连接按钮移到首页顶部。方向和连接控件纵向排列，主页面明确支持上下滚动。
- 保留 1.2.0 的桥接协议、接收端和签名；覆盖包通过 ArkTS 构建、HAP 和相同调试 Profile 校验。


## 2026-11-30 — 鸿蒙红绿灯领航同源桥接 1.2.0
- 鸿蒙端接收红绿灯领航桥接数据，删除旧灯态接口、配置入口和主动坐标查询。使用新鲜方向灯态与服务返回限速；高德当前导航的有效路段限速优先。
- Android LocalBridge-v4 保留原签名广播；用户可开启仅本机监听的配对通道，复用现有 SDK payload 和数据时效。
- 两个制品与构建日志归档，鸿蒙签名证书过期，卓易通与鸿蒙之间的本机连通、熄屏和真实路口留待真机验证。


## 2026-11-30 — 鸿蒙原生巡航 1.1.0
- 移植不导航时的系统 GNSS 取速、独立巡航 JSON 帧、接收端既有巡航协议及后台定位/蓝牙长时任务。仅接受带明确来源与时效的真实速度、当前路段限速及真实灯态；演示和摄像头前方限速不参与巡航提醒。
- ArkTS 已重新编译，巡航协议主机测试通过，HAP 完整性与后台能力声明已回读。调试证书已于 2026-11-22 到期，暂归档未签名 HAP，未安装或刷写。


## 2026-11-30 — 手机 APP 后台与息屏运行
- 用户要求 Navigation 与红绿灯桥接 APP 在息屏、锁屏时继续工作，并可关闭各自的电池优化。
- 增加可见的电池优化状态与系统确认入口，检查两个 APP 的定位前台服务、唤醒锁和后台定位授权路径。在已授权的运行场景保持服务，不点亮屏幕，不修改厂商登录/鉴权。
- 使用原签名构建两个覆盖更新 APK，验证包、权限与锁屏条件；实际验证覆盖以当前手机或测试设备证据为准。
- Navigation 1.2.1-cruise（code 4）已构建，87 项主机测试通过；巡航 GPS 使用现有部分唤醒锁，系统重建仅在已有后台定位授权时尝试从后台恢复。
- LocalBridge-v3 已构建，47 项协议和 23 项后台状态主机断言通过；后台设置页复用原定位前台服务、通知和部分唤醒锁。两个包沿用旧签名，已在 API 37 隔离模拟器同包覆盖安装，应用 UID 保持一致。

## 2026-11-29 — 部署已授权巡航版 1.5.0
- 用户在完成全片备份后要求“烧录新的”，并明确允许本次 COM18 按实测 ota_0 起点 `0x10000` 写入 1,162,416 字节镜像（截至 `0x12BCAF`），以及覆盖更新两个配套 APP。
- 固件仅写应用镜像，实际扇区范围至 `0x12BFFF`；不写分区表、bootloader、NVS、otadata、其他应用槽或文件系统。写前复核实际分区和原应用，写后独立 verify-flash、比对分区表/配置区并检查实机启动日志。
- 手机覆盖更新 Navigation 1.2.0-cruise 与 LocalBridge-v2，保留已有数据，验证精确定位权限、服务和蓝牙数据。道路覆盖、真实速度、熄屏与物理按键须以实测记录为准。
- 部署记录保存 `release/cruise-1.5.0-20261129-candidate/deployment-20261129/`；升级前完整实机备份保留在 `backups/20261129-before-cruise-1.5.0/`。
- 已完成：1.5.0-cruise 独立 verify-flash 通过，写前/写后 `0x8000–0xFFFF` 逐字节一致，启动/LCD正常、无panic；两个APK覆盖更新后设备端哈希匹配，原偏好项和数据目录保留，BLE自动重连。
- 用户实按与串口/实际帧缓冲确认主界面/巡航页切换；未导航时真实GPS有效零速显示0 km/h。连续熄屏60.27秒，系统GPS回调60次，定位FGS存活，接收端每秒收帧、page=5、LCD超时0；测试后手机恢复Navigation亮屏。
- 当前限速/灯态无有效返回，实际路段限速、路口读秒、行驶速度及长时熄屏仍未验证。第一轮被生物识别唤醒的熄屏测试未计入通过。
- 已安装镜像、ELF/map和完整日志/截图冻结至 `release/installed-1.5.0-cruise-20261129/`，当前版本索引 `release/CURRENT-185.json`。

## 2026-11-29 — 升级前备份当前实机（不部署候选）
- 用户要求烧录前先备份；先只读保存当前手机两个 APP 的安装包、可读设置和接收端 Flash，记录大小、范围与 SHA-256。
- 接收端采用有界分块读取、传输摘要及独立芯片端 MD5 校验；只有实际完整读出的数据才能标为完整备份，历史发布镜像不替代当前实机备份。
- 本次备份操作不安装 APK、不写入或擦除 Flash；结果归档至 `backups/20261129-before-cruise-1.5.0/`。
- 实测完成：COM18 当前完整 16 MiB（`0x00000000–0x00FFFFFF`）使用 ROM 64 字节命令读出；64 个 256 KiB 分块、整片芯片 MD5 和另起进程 `verify-flash` 全部通过。整片 SHA-256 `e3ef554d8f576b21b50c4d940e8c95efa1a36d2e010c43d1cb5711b45a2f13cf`；当前应用逐字节匹配 1.4.6-navfix。原流式读取失败日志单独保留，不作为完整备份证据。
- 手机当前 Motorola 的两个现有 APK 均已拉取，SHA-256 与设备端一致；额外保存 Navigation 可读 shared_prefs。桥接 APP 私有数据/登录状态受权限限制未备份，不把 APK 称为完整账号数据备份。
- 备份后仅复位回原固件：启动日志确认 1.4.6-navfix、LCD 就绪、BLE 自动重连且无 panic。离线分区提取与回退文件校验通过，整体清单 `overall_verified=true`；另存 `backups/Navigation-before-cruise-20261129.zip` 并验证 ZIP CRC，候选仍未部署。

## 2026-11-29 — 车速巡航页与实体键切换（候选构建验证完成，未部署）
- 用户要求：未导航时持续显示车速，保留红绿灯读秒，短按关机键切换主界面/巡航界面。
- 补充要求：路段限速与超速提醒。只采用已接入服务的有效限速，未知/过期显示 `--`；巡航页以限速牌和持续超速红色提示显示，保留导航现有提醒。
- 计划新增 Navigation 独立系统 GPS 速度输入与单独新鲜度字段；不使用模拟导航速度充当实际车速。定位缺失/过期显示 `--`，有效零速度显示 `0`。
- 1.85 接收端新增巡航页，实体 BOOT/关机键短按切换；消除原短按调亮度、双击重启与切页的冲突，保留触摸调亮度及当前长按逻辑。不混用其他接收端型号。
- 先实现、编译、测试并提供可检查预览；本轮未获新候选的实机更新确认，先不安装/刷写。
- 完成：Navigation 1.2.0-cruise、桥接 LocalBridge-v2、接收端 1.5.0-cruise；GPS 独立3秒时效，限速独立5秒时效，超速持续2秒变红，短按消抖30ms与双短按不重启。当前 kPowerOff=false 长按配置不变。
- 验证：18项GPS与63项协议主机测试通过，桥接47条断言，接收端28项巡航/按键+23项灯态+18项导航时序断言通过；APK签名与固件镜像校验通过；Playwright预览检查短按/双短按、有效零速、GPS未知、限速未知、灯态过期和超速提醒，390px无横向溢出。
- 文件：`release/cruise-1.5.0-20261129-candidate/`，预览 `preview.html`，元数据 `manifest.json`。所有产物留在E盘，未安装/刷写。本轮仅更改已返回字段的本地转发，不改厂商授权/付费判定；真实限速覆盖与账号数据、GPS后台和硬件按钮仍待实测。

## 2026-11-29 — 完整工程迁至 E 盘并统一编译入口
- 用户指定唯一工作目录 `E:\带红绿灯版Navigation`。迁入完整桌面工程，Documents 原 APP 副本独立归档，D 盘本项目原 APK/逆向资料一起收拢；逐文件 SHA-256 校验后移除旧位置文件。
- 修复鸿蒙模块 12 个旧目录 junction；桥接构建基础 APK 改用相对工程路径；Android 允许当前中文路径。新增 `AGENTS.md` 固化新目录，`BUILD.ps1` 提供只构建、不部署的统一入口。
- 未改变业务源码、已发布镜像、手机安装或接收端固件。历史日志中的旧路径保留为证据。
- 路径验证：迁移 42,494 个文件，12 个鸿蒙依赖 junction 修复并回读有效；迁移前后逐文件 SHA-256 一致。校验后才移除原路径，完整文件仍在 E 盘。
- 中文路径兼容：Android 新增 `generateLocalAidl`，跳过 AIDL 错误编码依赖文件、移除生成文件中的命令行注释；两份生成接口与旧版本去注释后代码完全一致。APK 和桥接 APK 在新目录构建、签名校验通过，51 项真实策略/JSON 主机测试通过。Gradle 标准测试 Worker 在中文路径下出现 ClassNotFound，保留为未通过项，使用 `BUILD.ps1 -Target Checks` 运行实际主机测试。
- ESP32 构建使用临时 R 盘路径别名指向本目录，解决链接器不支持中文输出路径；文件、缓存、产物均仍在本 E 盘目录，完成后解除别名。
- 验证完成：手机 APK、桥接 APK、1.85 固件均在新目录生成；固件编译/链接退出码0，独立镜像 checksum/hash 有效，R 映射已解除。Arduino 原平台 post-build PowerShell profile 仍输出既有 ESP-IDF 依赖错误，记录为工具环境警告，不改动全局配置。完整迁移和产物记录见 `migration-20261129/result.json`。

## 2026-11-27 — 1.4.6-navfix 已刷写，导航页面恢复
- 用户此前明确要求“直接烧录”，本日要求“继续”；沿用本次修复授权，先核对已生成镜像与实际 COM18 分区/当前镜像，再只写实际 ota_0 应用区并独立校验、读取启动日志与帧缓冲。
- 镜像 1,160,384 字节，SHA-256 `bcfa6d705fbfeb8d2900435e9926b8518c73238ba857b33817d23819a7057a50`；待写范围 `0x10000–0x12b4bf`。手机 APP 不变；验证时必须区分真实高德导航、测试注入和空闲状态。
- 本日执行：COM18 实际分区表、OTA 选择和原 1.4.5 整份应用镜像均复核通过；仅应用区写入，独立 verify-flash 通过，启动日志确认 1.4.6-navfix、LCD 就绪和 BLE 自动连接。
- 用户启动手机高德导航后，连续实机日志 `valid=1 nav=1 data=1 hold=1 page=1 freeze=0`，收帧约 18/5s，LCD timeouts=0、无崩溃。帧缓冲已显示道路、转向、2.6公里提示、剩余54公里/预计16:44、限速120；确认导航页面恢复。验证使用用户启动的高德数据，无 GPS/导航帧注入；未据此声称路口灯态服务已验证。
- 18 项新增时序断言与 23 项原灯态断言均通过；ELF 审计明确确认新 `millis()` 在收包后执行。记录与修复后帧缓冲位于 `release/navigation-clock-fix-20261127/`，完整结果见 `result.json`。

## 2026-11-24 — 部署后导航不显示排查（已于 11-27 修复验证）
- 用户反馈接收端没有导航信息。只读日志确认手机持续收到高德数据、BLE 已连接，接收端每 5 秒收到约 12–21 个 `nav=1` 完整帧；帧缓冲却是待机页，定位到页面状态/绘制链路。
- 新增不拉 DTR/RTS 的帧缓冲诊断工具 `tools/capture_receiver_frame.py`；只读抓图默认不改页面，另可显式调用现有 `nav` 重绘命令以排除冻结/缓存，不注入 GPS 或模拟导航，不写 flash。
- 当前未修改或再次刷写 APP/固件；后续修复须记录原因、测试与实际部署范围。
- 已确认时间计算缺陷：`loop()` 在收包前采样 `now`，`processJson()` 稍后记录更新的 `g_lastMsgMs`；无符号相减可能溢出，从而把本轮刚收到的 `nav=1` 判成过期。准备 1.4.6-navfix：在队列/串口处理后重新采样时间再判断导航和灯态时效，并增加页面门控诊断。不修改手机 APP 或红绿灯协议；实机根因仍须用修复后日志/帧缓冲验证。

## 2026-11-24 — 红绿灯领航本地数据桥接（已安装/刷写，真实灯态待验证）
- 用户选择制作本地桥接版：让红绿灯领航在原进程内取得结构化灯态，定向发送给 Navigation，再经现有 BLE 转发。
- 已实现：Navigation 增加受签名权限保护的接收器、独立数据源及方向选择、单调时钟读秒和超时清除；1.85 接收端兼容桥接来源/方向/有效期，在未导航时显示有效灯态。
- 红绿灯领航候选独立保存在 `traffic-pilot-bridge/`，只增加本地输出与原生 SDK 生命周期钩子，保留原生库、资源和既有 SDK 鉴权逻辑。
- 风险与验证边界：第三方 APK 重新签名可能影响其 SDK 授权，原生数据刷新与息屏效果需安装确认后的实机验证；不得将回放/预览结果当作真实路口数据。
- 构建兼容：保留原 AGP/Kotlin/SDK 版本，移除当前无法解析的可选 Foojay 自动 JDK 下载插件，使用本机已安装 JDK；增加 Google 托管的 Maven Central 镜像，处理当前主域 TLS 连接失败。
- 本轮先完成构建、主机验证与 WEB 预览，待用户确认本次候选后再安装/刷写；保留 v1.4.4 及当前手机 APK 备份。
- 验证：Navigation Gradle 编译/单元测试通过；51 项策略、真实 JSON 解码及排队/长度预算测试通过，桥接模块 44 项主机断言通过，接收端 23 项编译期断言通过。WEB 已检查换灯、方向缺失、超时隐藏、关闭清除和 390px 布局。
- 发布候选：`release/traffic-pilot-20261124-candidate/`；两个 APK 证书均为当前 Navigation 已有调试证书。桥接 APK 校验 817 个原非签名条目字节未变，只改 Manifest、一个生命周期 caller 并增加 helper DEX。
- 额外处理：真正写 BLE 前扣除排队/重试耗时；500 字节超限优先删 FFE2 已有的重复文字，极端帧发送独立灯态心跳，不伪造导航激活状态。
- 部署：用户确认安装和刷写，并针对实际 ota_0 地址另行批准本次 `COM18@0x10000`。已安装 Navigation 1.1.0 与红绿灯领航 LocalBridge-v1，只刷应用镜像 1,160,240 字节，独立 verify-flash 通过；实机版本、LCD 初始化及 BLE 自动连接日志均确认。
- 回滚与边界：原 APP 安装包已备份。物理大块读回在 `0x117000` 附近发生传输停止，未声称得到完整物理备份；改用独立 verify-flash 确认归档 v1.4.4 整份镜像与原实机一致，再保留为已核验回滚应用。没有刷写分区表、NVS、otadata、另一应用槽或文件系统。本次地址授权不改变长期默认刷写规则。
- 记录：`release/traffic-pilot-20261124-candidate/deployment-20261124/deployment-summary.json`。真实路口读秒、重签名 SDK 授权和息屏状态尚待用户完成登录/定位设置后验证。

## ★ v1.4.4 (2026-11-07 21:20) — 当前稳定基线（已保存）
- 仅新增诊断：`[LCD] ... heap=<剩余内存> psram=<剩余PSRAM>`，每 5 秒打印。
- 固件与 APP 均**从头全量编译**：`arduino-cli compile --clean` + `gradlew clean assembleDebug`。
- 实机验证：连续 4 分钟以上 18~22 帧/5秒稳定收包，heap=195808 / psram=8122376 一条直线（无泄漏）。
- **完整备份**：`C:\Users\Administrator\Desktop\Navigation_v1.4.4\`（固件 bin + APP apk + README + 校验和）
  回滚：`esptool --chip esp32s3 -p COM18 -b 460800 --before usb_reset --after hard_reset write_flash 0x10000 firmware_app_v1.4.4.bin`


## v1.4.3 (2026-11-07 21:02) — 撤销 v1.4.2 的错误改动
- **移除 BLE 僵死自愈**（v1.4.2 引入的 10 秒无写入就主动断开）。实测它在正常连接后 1 秒就误判，把链路踢断且连不回来，导致"手机在导航、屏幕不动"。
- 教训：**不要用"多久没数据"来判断蓝牙死活**。空转状态（未导航/App 未运行）本来就没有写入，必定误杀。
- 保留的防御：任务看门狗（主循环卡死）、App 侧 0.5s 断线重连 + 5s 重连看门狗 + 熄屏 autoConnect。

## v1.4.2 (2026-11-07 20:53) — 已废弃

- 新增 **BLE 僵死自愈**：手机侧显示已连接、但设备 10 秒收不到任何写入 → 主动断开连接并重新广播，手机 0.7 秒重连。
  - 打点位置：`ServerCallbacks::onConnect`（`g_lastWriteMs`）、FFE1/FFE2 `onWrite`、`onDisconnect`。
  - 风险：手机端若长时间不发数据（App 未运行），会每 10 秒断开一次。
- 自检命令新增 `endtest`（显示"导航结束"页 8 秒）。

## v1.4.1 (2026-11-07 20:47)
- 新增 **导航结束提示**：手机停止导航（连续 3 秒 `nav_active=0` 且未到达）→ 显示「导航结束 / 本次导航」8 秒 → 回待机。
  - 到达目的地仍显示「已到达 / 目的地」10 秒。
  - 实现：`g_navEndMs` + `rawNav`（用未加 latch 的原始值判断），`uiSetEndArrival(bool)` 控制文案。
- 字库补 `结束本次` → `tools/charset.txt` 179→183 字。

## v1.4.0 (2026-11-07 20:44)
- 新增 **任务看门狗 10 秒**（`esp_task_wdt`，监控 loopTask，`trigger_panic=true`）：
  主循环卡死超 10 秒自动重启。`setup()` 中 init + `loop()` 中 `esp_task_wdt_reset()`。
- 自检命令 `wdt`：故意阻塞 15 秒，验证看门狗在 10 秒触发。实测通过。

## v1.3.9 (2026-11-07 20:02)
- `[LCD]` 统计行新增 `frames=N/5s`（收到的导航帧数），用于判断设备是否真在收包。
- `kUiIntervalMs` 40ms → 25ms。

## v1.3.8 (2026-11-07 19:50)
- **熄屏自动唤醒**：熄屏状态下收到导航数据 → 自动点亮背光（否则看起来像"设备没反应"）。

## v1.3.7 (2026-11-07 19:02)
- 开机诊断写入 NVS（`diag` 命名空间），待机页底部显示 `掉电BROWNOUT #n` / `崩溃PANIC #n` / `卡死WDT #n` / `断电重启 #n`。
- 字库补齐 A-Z 与诊断用字（122→179 字）。

## v1.3.6 (2026-11-07 18:15)
- 断流保持 5 秒 → 30 秒（`kNavTimeoutMs`）。
- BLE 掉线不再清空导航页，保留上一帧 30 秒。
- 后续又扩到：进过导航后 60 秒内不回待机页（`navHold`）。

## v1.3.5r (2026-11-07 18:00)
- 编译期开关回退到 v1.3.5 行为：
  - `kRoadmap = false`：关闭路网页 + SD 卡地图（**当前固件完全不读 SD 卡**）。
  - `kPowerOff = false`：关闭 BOOT 长按关机/深睡。
- 熄屏时间 5 分钟 → 30 分钟，且只在手机断开时生效。

## 当前关键常量
| 常量 | 值 | 位置 |
|---|---|---|
| `kFwVersion` | 1.4.2 | amapnavi185.ino |
| `kRoadmap` | false | 同上（SD 卡/路网页总开关） |
| `kPowerOff` | false | 同上（BOOT 长按关机） |
| `kNavTimeoutMs` | 30000 | 同上 |
| `navHold` | 60000 | 同上 |
| `kTaskWdt` | 10 (秒) | 同上 |
| BLE 僵死阈值 | 10000ms 无写入 | 同上 |
| `kArrivedHoldMs` | 10000 | 同上 |
| `kNavEndHoldMs` | 8000 | 同上 |
| `kUiIntervalMs` | 25 | 同上 |

## 串口自检命令
`road` `nav` `map` `pos <lat> <lon> <hdg>` `dump` `sd` `dbg` `glyph` `endtest` `wdt` `off` `reboot`

## 烧录
```
FQBN="esp32:esp32:esp32s3:FlashSize=16M,PSRAM=opi,PartitionScheme=app3M_fat9M_16MB,CDCOnBoot=cdc,USBMode=hwcdc,FlashMode=qio"
arduino-cli compile --fqbn "$FQBN" --output-dir build .
arduino-cli upload -p COM18 --fqbn "$FQBN" --input-dir build .
```
注意：读串口会复位板子（USB CDC），调试脚本必须 `s.dtr=False; s.rts=False`。

---

# 手机 APP 变更台账（navigation_app）

## 2026-11-07 20:35 之后（当前安装）
- **BLE 操作移到独立线程** `ble-ops`：原先扫描/连接跑在主线程，熄屏后蓝牙系统调用阻塞主线程 → 重连和看门狗全部卡死。
- **重连改用 `autoConnect=true` 后台连接**，不依赖扫描（熄屏时系统限制扫描）。
- **重连看门狗**：每 5 秒检查，未连接就重新扫描/后台连接。
- **断线自动重连**：0.5s/1s/1.5s… 最多 5s 一次。
- **唤醒锁**：只要 BLE 客户端启用就持有（原先断线即释放 → 手机睡下去永不重连）。
- **写节流**：FFE1/FFE2 共用 30ms 写闸门；位图包间隔 20ms→45ms；FFE1 失败重发 4 次。
  （修复前每秒都有 `FFE1/FFE2 write failed`，整包被系统丢弃 → 屏幕不更新）
- **位图宽度**：area1 104→230px，area2 88→210px（修 "南环立交桥" 被截断成 "南环立..."）。
- **高德断流看门狗**：导航中 8 秒收不到高德数据 → 自动解绑重绑高德。
- BLE 心跳间隔 10s → 3s。

## 更早
- `lat/lon/hdg` 三个字段已删除（它们专为路网页加的，SD 关闭后无用）。
- 轮询 `delay(1250)` → `delay(600)`。

## APP 构建/安装
```
cd C:/Users/Administrator/Documents/navigation_app
JAVA_HOME='C:\jdk17' ANDROID_HOME='F:/AndroidStudio/SDK' ./gradlew.bat assembleDebug --console=plain
adb install -r -d -g app/build/outputs/apk/debug/app-debug.apk
adb shell settings put secure enabled_notification_listeners "$(adb shell settings get secure enabled_notification_listeners):com.example.myapplication/com.example.myapplication.NaviRelayService"
```
