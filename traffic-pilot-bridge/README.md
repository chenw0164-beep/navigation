# 红绿灯领航 LocalBridge-v3 候选构建

## 2026-11-30 后台运行设置增强（v3，未部署）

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
