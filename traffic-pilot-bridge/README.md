# 红绿灯领航 LocalBridge-v8.0 桥接层说明

> **合规提示**：本目录仅包含个人非商业 DIY 研究与学习用途的桥接辅助类源码（`src/com/navhud/trafficpilot/`）、离线构建脚本与主机回归测试，**不包含、不分发任何第三方闭源 APK**。使用者须在遵守对应软件服务条款与法律法规的前提下，自行提供合法获取的本地基线包并承担全部风险；桥接层不修改厂商账号登录、鉴权校验或云端数据逻辑。

## 现行架构（`LocalBridge-v8.0`，适配鸿蒙 `Navigation` + Android 端）

在既有签名权限广播通道（Android 同机直连）与前台服务保活观测的基础上，现行 `v8.0` 重点补齐了面向 **HarmonyOS NEXT + 卓易通** 的**双向共享文件桥接**与**路线级红绿灯预判注入**：

1. **双文件通信（本机公共目录 `Download/Navigation/`）**：
   - **`Navigation-traffic.json`（桥接端 → 鸿蒙 `Navigation`，`shared_v = 2`）**：由 `SharedFilePayload` 按严格数值白名单编码（上限 `3400 B`，不含账号/原始文本），输出当前主路口 + 最多 3 个后续路口（`nxt[0..2]`）的 GCJ-02 e7 坐标、`dist_m`、`in_angle`、`light_type`、`user_pref`、`spd_limit_kph`、最多 4 方向相位（`dir`/`cur`/`next`/`cur_end_ms`/`next_end_ms`）以及路线注入状态回执 `route_sync`（`rev`/`pts`/`ok`）；通过 `SharedFileLease` 严格保留原 `source_last_req_ms` 与新鲜度租约，不伪造时钟；
   - **`Navigation-route.json`（鸿蒙 `Navigation` → 桥接端，`route_v = 1`）**：由鸿蒙端 `TrafficPilotRouteSync` 在路线规划/偏航重算时写入抽稀后的 GCJ-02 e7 路线（`≤ 60 KB` / `≤ 600` 点，带单调 `rev` 与 `active` 标志）；`SharedFileExport` 在独立 IO 线程读取并用 `RouteSyncPayload` 校验（`2..2000` 点、2 小时防陈旧阈值），交由 `LocalBridge` 在桥接线程调用原 SDK `LightHandler.nativeSetRoute(points, coordType)`，使红绿灯领航自动跟随高德当前路线预判前方及转弯后路口。
2. **用户交互入口与非侵入式体验优化**：
   - 在原「播报设置」页顶部注入 `BridgeSettingsEntry`（按钮 **`鸿蒙本机桥接 / 后台设置`**）打开 `BackgroundSettingsActivity`，提供 **`写入卓易通下载目录`**（Android 10+ 经 `PilotDownload` 走 `MediaStore.Downloads` 一键创建并发布两个共享文件）、手动选择共享文件/路线文件、停止输出及后台权限/电池豁免状态核查；
   - 保留原厂高分竖屏密度与主界面底部布局适配，并屏蔽后台锁屏亮屏/20s 定位恢复时误拉起前台弹窗（保持原 SDK 与 GPS 恢复逻辑完整存活）。
3. **严格最小变更校验（`tools/build_bridge.py`）**：
   - 新增辅助类统一位于独立 `classes2.dex`（`com.navhud.trafficpilot.*`，禁止 compile-only stub 泄漏）；
   - `AndroidManifest.xml` 与 `classes.dex` 严格受白名单约束，全部原 native 库、资源与 assets 逐一 SHA-256 校验未变，并执行独立 `apksigner verify` 与 `zipalign -c` 校验。

### 主机回归测试与离线构建命令

```powershell
# 在 traffic-pilot-bridge/ 目录运行（无需手机与原包）
python tests/run_host_tests.py
python tests/run_background_tests.py
python tests/run_loopback_tests.py

# 使用自己合法获取的本地原版基线 APK 离线构建（输出到 dist/ 与 build-report-*.json）
python tools/build_bridge.py --base "<你的本地原版APK路径>"
```

完整鸿蒙端绑定步骤与架构图见仓库根目录 [README.md](../README.md#红绿灯领航与-app-桥接详细说明localbridge-v80)。

---

## 历史 v3 说明（2026-11-30 保留记录）

- 原厂 `KeepAliveService` 已有 location 前台服务、通知 ID `1001` / channel `keep_alive_channel`，以及在服务创建时持有、销毁时释放的 `PARTIAL_WAKE_LOCK`。v3 复用这条通知与这把 CPU 锁，没有新建第二个服务、通知或唤醒锁，也不保持屏幕亮起。
- 原清单已经声明 `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`、`WAKE_LOCK`、精确/后台定位权限。v3 核对并保留，不重复声明或通过 shell 静默授权。
- 新增 `com.navhud.trafficpilot.BackgroundSettingsActivity`，`exported=true` 且要求既有签名桥接权限。Navigation 可用显式组件 `com.mojoxing.light/com.navhud.trafficpilot.BackgroundSettingsActivity` 打开；原前台通知也增加“后台设置”入口，Android 23+ PendingIntent 带 `FLAG_IMMUTABLE`。
- 设置页在恢复前台或用户点击刷新时读取实际电池豁免、精确/后台定位、原进程前台服务和原 partial 锁状态。点击按钮才打开 Android 电池豁免确认或应用权限页，不改变厂商登录/鉴权、定位提供者或系统设置。
- 已有 v2 的限速字段和原 `payload` IPC 协议保持原样，无新增每秒系统状态轮询或广播 extras。
- 原 DEX 4265 类仅允许 `e/h/a/c/a`（原桥接）和 `KeepAliveService`（生命周期观察）变化；817 原非签名资源/native/assets 条目保持字节一致。新增 DEX 只含 bridge namespace 的九个类。

构建：`python tools/build_bridge.py`。输出 `dist/RedGreenPilot-3.0.0-LocalBridge-v3.apk`；清单包名、版本仍为 `com.mojoxing.light` / `3.0.0`，沿用 Navigation 现有 debug 签名。

验证：`python tests/run_host_tests.py`（47 条 IPC/原调度断言、11 向量）及 `python tests/run_background_tests.py`（23 条实际状态/通知生命周期断言、5 项源代码安全检查）；APK 构建时真实 Android SDK 编译、独立 apksigner/zipalign 和清单校验均通过。它们不是 Android ART、系统确认弹窗或息屏/Doze 的实机验证。

完整报告为 `build-report-v3.json`、`host-test-report-v3.json`、`background-test-report-v3.json`。正常构建已成功；如果需要恢复同一 v3 primary 阶段，可使用 `python tools/build_bridge.py --resume-primary build/candidate-wl7yo2ro`（旧 v1/v2 primary 清单不再满足 v3，必须重新构建）。

电池豁免不是永久存活保证；系统/厂商策略、用户停止、GPS 信号和 SDK 服务仍影响运行。原厂保活策略及其重启行为未被改写。本轮没有操作 ADB/串口或安装候选。

## 历史 v2 说明（保留记录）

2026-11-29 巡航限速扩展：新增最近路口结构中的 `spd_limit_kph`（1–200 km/h，其他值为 -1）。即使该路口没有灯态相位，只要 SDK 已返回有效限速，也发送 `phases:[]` 的路口结构。原 native 库、账号鉴权与功能授权检查不变；只转发 SDK 已交付的值，不推导限速，不保证覆盖。旧 v1 APK、构建报告和发布档案保留。

此目录只包含离线构建、主机验证和候选 APK，不操作手机或后台服务。源包为此前下载并核对的红绿灯领航 3.0.0，SHA-256 固定为 `5c1d2516ddb08901c010bdd216c5ee700a1ef32f3c1faf2bc5ef9a61271dd2da`。

## 行为

原应用成功初始化自己的灯态 SDK 后，生命周期 hook 启动独立 `HandlerThread`，每秒调用原进程的 `LightHandler.nativeGetLightInfo()`。不创建第二个 SDK、不初始化额外数据服务、不新增定位订阅、不改变 SDK 凭据。

广播只发送到 `com.example.myapplication`，action 为 `com.example.myapplication.action.TRAFFIC_PILOT_DATA`，双方要求 `com.example.myapplication.permission.TRAFFIC_PILOT_BRIDGE` 签名权限。仅 `payload` 一个 JSON extra，最多 4096 字节；字段是版本、发送时钟、SDK 状态、原始 `lastReqTime`、最近路口及其最多四个灯态相位。无账号或完整轨迹字段。

`source_last_req_ms` 原样保留，重复读取同一 SDK 缓存不会给它伪造新时间。SDK 返回空、异常、错误状态、既无相位也无有效限速，或原 SDK 销毁时发送 `cross:null`。合成 SDK 状态为 1（读取失败/空结果）、2（销毁）、3（初始化失败/重置）；原 SDK 状态原样保留。Navigation 对相同源 generation 做超时限制；灯态和限速各自显示，但共享源新鲜度上限。

销毁 hook 在原 `nativeDestroy()` 前调用 `stop()`。统一生命周期锁保证已进入的原生读取结束后 stop 才返回，后续旧 worker 不再调用原生 SDK。

## 离线验证与构建

```powershell
python tests/run_host_tests.py
python tools/build_bridge.py
```

如 Windows 拒绝重复创建 decode JVM，可复用已经完成且哈希绑定的 primary 阶段：

```powershell
python tools/build_bridge.py --resume-primary build/candidate-xsu9hcjk
```

该路径会重新核对源 APK/原 DEX/清单哈希、4265 个原类差异及 hook 数量，然后在新的 `build/finish-*` 目录编译本次 helper，输出独立的 `dist/RedGreenPilot-3.0.0-LocalBridge-v2-resumed.apk` 和 `resumed-build-report-v2.json`。原成功阶段不是免验证的缓存。

构建使用现有 OpenJDK 21、apktool 3.0.3、Android SDK build-tools 36.1.0；主机测试使用 JDK17。无需下载或安装工具。

输出为 `dist/RedGreenPilot-3.0.0-LocalBridge-v2.apk`。包名与清单版本仍为 `com.mojoxing.light` / `3.0.0`，通过文件名和本目录报告识别桥接变体。使用既有 `C:\Users\Administrator\.android\debug.keystore` 的 `androiddebugkey` 签名，与 Navigation 的 debug 包配合。

原 ZIP 条目修改范围只有：

- `AndroidManifest.xml`：保留原二进制清单及所有既有字符串，只追加一个 `uses-permission`。
- `classes.dex`：smali 重组；完整规范化比较要求原有 4265 个类中仅 `e/h/a/c/a` 的初始化/销毁 caller 改变。比较只忽略 DEX 合法省略的默认静态字段初值及规范化标签，不忽略指令或注解。
- 新增 `classes2.dex`：仅包含 `com.navhud.trafficpilot` helper，不允许 compile-only stub 泄漏。

签名相关条目由 apksigner 重建。所有原 native 库、资源、assets 和其余非签名条目逐一计算 SHA-256，要求 payload 不变。生成 `build-report-v2.json`、`host-test-report-v2.json`、独立签名与 zipalign 校验日志，保留每次构建目录。

## 实际限制

这是待预览/确认的候选版本，没有安装或实路观测。主机测试明确使用假的 Android 调度器和假的 SDK，只验证真实 helper 源码的 IPC、时间与生命周期逻辑；不能等同 Android ART、Binder 或厂商服务授权成功。

重签会改变第三方原包证书。原生 SDK 或后台可能校验 APK 签名并拒绝授权；本构建不修改相关检测、不绕过鉴权，也不能保证现有账号登录仍可用。与现有不同签名原包不能直接覆盖安装；是否替换必须由用户在查看本次预览后明确确认。

HandlerThread 不依赖浮窗绘制，但仍受原应用进程、原 SDK 生命周期、Android 后台限制和深度休眠影响。没有新增保活或唤醒锁。具体灯态的准确性、网络刷新、覆盖和来源继续由原 SDK/服务负责。
