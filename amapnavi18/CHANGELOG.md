# Navigation 1.85" 固件变更台账

> 每次改动都必须在这里记一行，避免"修好这里、弄坏那里"。最新在最上面。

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
