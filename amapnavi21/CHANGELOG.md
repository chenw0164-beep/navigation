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

## 2.1 寸屏移植（2026-11-08）— amapnavi21 v1.4.4-21

### 硬件
- 板：ESP32-S3-N16R8 + **ESP32-底板 V1.2** + 2.1" 圆屏 TK021F2699
- 屏：**ST7701S 480x480 RGB565 16bit 并行**（不是 1.85 的 QSPI）；初始化走 3 线 9bit SPI（CS=1/SCK=13/SDA=20）；背光 GPIO19
- RGB 引脚（厂商 demo 实测值）：PCLK=2 HSYNC=41 VSYNC=46 DE=42；B0-4=4/5/6/7/15；G0-5=16/17/18/9/10/11；R0-4=0/45/48/47/21；PCLK 16MHz，porch 9/4/2

### 改动
- 新增 `panel_rgb.cpp/.h`：ST7701S 初始化表（照抄厂商 LCD.c）+ `esp_lcd_new_rgb_panel` + PSRAM 单帧缓冲，硬件持续扫描，`panelDrawBand` 只做条带 memcpy
- `fb_gfx.cpp`：RGB 帧缓冲是原生 RGB565，不再做字节交换（`PANEL_RGB_BIG_ENDIAN 0`）
- `board_pins.h` 换成 2.1 引脚；UI 仍 360x360，居中放进 480x480（四周黑边，后续可放大）
- 关闭本板不可用外设：**GPIO0 是 R4 不能再做 BOOT 键**、触摸（SPI TCS12）、SD（SPI）
- 设备名 `NaviRelay-21`（安卓 APP 按 `NaviRelay-` 前缀扫描，能搜到）；协议/BLE UUID/MTU 全部不变

### 编译
```
FQBN="esp32:esp32:esp32s3:FlashSize=16M,PSRAM=opi,PartitionScheme=app3M_fat9M_16MB,CDCOnBoot=cdc,USBMode=hwcdc,FlashMode=qio"
arduino-cli compile --fqbn "$FQBN" --build-path build .
```
- 结果：**SUCCESS**，`build/amapnavi21.ino.bin` = 1,064,992 B（app 33% of 3MB），RAM 17%
- 注意：`--output-dir` 在本机会因 PowerShell 权限失败（`Access is denied`），改用 `--build-path`

## 2.1 寸全屏（2026-11-08）— 360 UI 铺满 480x480

### 问题
上一版把 360x360 的 UI 居中放在 480x480 面板里，四周一圈黑边，没有用满 2.1 寸屏。

### 做法（不动 UI 布局代码，只在绘图层做 4/3 放大）
- `board_pins.h`：`SCREEN_W/H=360` 仍是 **逻辑坐标**，新增 `UI_SCALE_N/D=4/3`，物理 480x480
- `fb_gfx`：直接画进 RGB 面板帧缓冲（省掉每帧 460KB 拷贝），所有图元按 4/3 放大；
  新增 `rawFillRect/rawBlit` 供字库按物理坐标绘制
- `navi_text`：**按 4/3 重新生成字库**（21/32/53/75 px），文字按物理尺寸渲染，不是位图拉伸
  - 逻辑 16→21、20→27、24→32、32→43、40→53、56→75
  - `naviTextWidth()` 仍返回逻辑宽度，所以 UI 的居中计算不用改
- `panel_rgb`：新增 `panelFramebuffer()`；`panelDrawBand()` 变空实现
- 字库新增 6 个尺寸后 app 从 1.07MB → **1.33MB (42%)**

### 同时加的调试能力
- `dump` 命令改成 921600 波特率 + READY 握手（原先 115200 传 460KB 要几分钟且会错帧）
- 客户端 `scratch/dump480b.py` + `scratch/raw2png480.py` 可直接把整帧落成 PNG

### 已知限制
- `road_render.cpp`（路网页，`kRoadmap=false` 未启用）仍按 360 逻辑缓冲直接写指针，
  以后要启用必须改成 480 + 4/3 坐标，否则会画错位

## 显示稳定性（2026-11-08）— RGB DMA 掉链 + 抓帧协议

### 现象
实机拍屏时，大时钟右侧出现竖直错位，下面绿色小字变形。

### 原因
RGB 面板的帧缓冲在 PSRAM 里，DMA 持续按行扫描；CPU 同时往同一块 PSRAM 画字时，
DMA 抢不到带宽就会欠载（underrun），恢复后整行数据往后错一段 —— 表现为竖缝/错位，
不是绘制错误（帧缓冲导出画面完全正常）。

### 处理
- `panel_rgb.cpp`：开 **bounce buffer**（`bounce_buffer_size_px = PANEL_W * 32`，
  两块 DRAM 缓冲共 ~61KB），DMA 从 DRAM 取数，不再直接跟 CPU 抢 PSRAM 带宽
- 仍保留单帧缓冲直接绘制（省一次整帧拷贝）

### 抓帧协议（调试用，已重写两次）
1. 115200 二进制整帧 -> 会掉字节，整帧错位（第135行处 `0x0021` 变 `0x2100`）
2. 921600 二进制整帧 -> 仍会掉字节
3. 现在的做法：`dump` 切 921600 + READY 握手 + **逐行 base64（R<行号>:<数据>）**
   + dump 期间 `g_freezeUi` 冻结 UI
   - 主机脚本 `scratch/dump480c.py` 按行号校验，480 行全收才算成功（实测 7 秒）
   - 任何一行坏掉只影响那一行，不会污染整帧

## 显示对齐 + 待机页重排（2026-11-08）

### 竖向绕回（真正的原因）
四边彩条测试（上红/下绿/左蓝/右黄 + 左上白块）实测：**顶部红条消失，红色跑到最下面、紧挨绿条**
→ 说明画面整体上移 8 行，第 0 行从底部绕回去了，不是简单的"偏移"。

`panel_rgb.cpp`：`vsync_back_porch` 9 → **18**。
复测四边齐全，红条回到顶部，绕回消失。

### 待机页排版（按 480 圆屏重新分配纵向位置）
原来：标题 56 / 时钟 108 / 状态 176 / 提示 212 / 底部 262
→ 时钟字格 108–164，中心 136，而屏幕中心是 180，主元素明显偏上，下面空 25%。

现在：标题 44 / 时钟 126 / 状态 196 / 提示 234 / 底部 280
- 有手机下发标题时（已连接）：内容 44–296，中心 170
- 没标题时（未连接）：整块自动上移 26（`s_stdDy`），中心 185
两种状态都落在屏幕中心附近。

### 新增调试命令（串口）
- `frame` 标定图（白边框 + 红十字 + 绿r239/蓝r190/白r140）
- `edge`  四边异色条（上红/下绿/左蓝/右黄 + 左上白块）—— 查裁切/绕回用这个
- `fill` / `black` 全屏白/黑 —— 查驱动区覆盖范围
- `page s` / `page a` 强制待机页 / 恢复自动切页 —— 不连手机也能看待机页排版

## 圆内排版修正（2026-11-08）— 标题被圆边裁掉

### 现象
导航页顶部路名"G0422武深高速"两端被圆边切掉，看起来像整块画面偏上。

### 实测（帧缓冲几何）
- 路名墨迹从第 37 行开始；该行圆弦半宽 = √(240²−203²) ≈ 128px，可容宽度 256px
- 实际标题宽 395px → 必然被圆边裁掉两端

### 修改（逻辑 360 坐标）
| 元素 | 改前 | 改后 |
|---|---|---|
| ROAD_Y（路名） | 28 | **40** |
| 路名最大宽 | 230 | **200**（y=40 处圆弦 226） |
| ICON_Y（转向图标） | 58 | 70 |
| DIST_Y（距离） | 146 | 158 |
| NEXT_Y（下一条路） | 204 | 216 |
| LANE_Y（车道） | 234 | 244 |
| SPEED_Y（车速） | 282 | 292 |
| 待机标题 TITLE_Y | 56 | 44，最大宽 280→**220** |

### 竖向时序再校
`vsync_back_porch` 18 → **24**（四边彩条实测上边距 8px / 下边距 35px，差约 6 行）

结果：导航页内容 55–440 居中，标题完整；待机页内容 155–350 居中。

## ✅ 定版：2.1 寸屏时序 + 排版（2026-11-08，用户确认"这个位置就是中心"）

**这一组数值就是这块屏的中心基准，以后不要随意改。**

### 面板时序（panel_rgb.cpp）
| 参数 | 值 | 说明 |
|---|---|---|
| pclk_hz | 16 MHz | 厂商值 |
| hsync_back / front / pulse | 9 / 4 / 2 | 厂商值，水平本来就准 |
| **vsync_back_porch** | **64** | 厂商 9 会整体上移 8 行并绕回；实测 64 才居中 |
| vsync_front / pulse | 4 / 2 | 厂商值 |
| VTotal | 550 行 ≈ 58.8 Hz | |

> 这块 ST7701S 480×480 需要比厂商 demo 大得多的竖向后廊补偿，
> 只改 porch 就能把画面推到位，不用动 init 表。
> 调试命令：`edge`（四边异色条，查裁切/绕回）→ 每次改 20 行看效果。

### 排版（ui_round.cpp，逻辑 360 坐标）
| 元素 | 值 |
|---|---|
| ROAD_Y 路名 | 40（最大宽 200，圆弦 226） |
| ICON_X / ICON_Y / ICON_SZ | 140 / 70 / 80 |
| DIST_Y 距离 | 158 |
| NEXT_Y 下一条路 | 216 |
| LANE_Y 车道 | 244 |
| SPEED_Y 车速 | 292 |
| **TRIP_CX** 剩余/预计 | **92**（76 时"剩"字出圆被切） |
| 待机 TITLE_Y / 最大宽 | 44 / 220 |

### 圆弦自检公式
圆心 (180,180)、半径 230（物理 480 坐标）：
可用半宽 = √(230² − (y−240)²)，内容必须落在 [240−半宽, 240+半宽] 内。
`scratch/chordcheck.py` 可对帧缓冲导出图逐行校验。

### 调试命令一览（串口 115200）
`frame` 标定图 / `edge` 四边彩条 / `fill`·`black` 全屏 / `page s|a` 强制待机页·恢复自动 / `dump` 逐行 base64 抓整帧

## 触摸排查（2026-11-08）— 线路未连通

### 已知
- 触摸芯片：**CST3530**（海栎创，I2C，地址 0xB1>>1 = 0x58），见 `TK021F2699整理资料\CST3530数据手册V1.0.pdf`
- 厂商协议（TK499 demo `touch_CTP.c`）：写 `D0 07 00 00` → 读 10 字节 → `buf[8]==0x20` 有触摸
  x = buf[4] | ((buf[7]&0x0F)<<8)，y = buf[5] | ((buf[7]&0xF0)<<4)；收尾写 `D0 00 02 AB`
- 底板丝印：`TCS 12 / SCK 13 / MISO 14 / MOSI 20`（与 LCD 3 线 SPI 共用 13/20）
- 厂商 ESP32 LVGL demo 里**完全没有触摸代码**，只有 TK499（自家 MCU）demo 有

### 实测（固件命令 `touchtest` / `tpins`）
1. I2C 点测 6 组引脚对（20/13、14/13、13/20、20/14、12/13、13/14）→ **全部无应答**
2. 先给 RST(12) 复位脉冲再测 → 仍无应答
3. 电气检查 GPIO12/13/14/20：上拉读 1、下拉读 0 → **全部悬空，没接任何东西**
4. 扩大扫描 GPIO3/8/12/13/14/20/38/39/40/43/44 → 同样悬空

### 结论
这块 ESP32-底板 V1.2 上，触摸信号**没有接到 ESP32**。要么触摸软排线（CTP 是独立 6pin 排线：T_SDA/T_SCL/T_INT/T_RESET/T_IOVCC/T_VCC）
没插到转接板座子上，要么这块 RGB 转接板根本没把触摸引出来（厂商 ESP32 demo 无触摸代码也侧面印证）。

→ 待用户确认硬件接线后再实现 `touch.cpp`（I2C + 手势），代码侧已预留 `HAS_TOUCH`。

## ✅ 画面漂移修复 + 位置锁定（2026-11-08，用户确认"对"）

### 现象
定了中心位置后，用着用着画面自己往上/往下爬，又偏了。

### 原因
`bounce_buffer_size_px = PANEL_W * 32`（为了消竖缝加的 DRAM 中继）。
bounce buffer 每帧要重启一次 DMA，重启时机偏差一两行，画面就整体移动一格，
累积几分钟就明显偏离。**根因是 bounce buffer，不是 porch 值。**

### 处理
- `bounce_buffer_size_px = 0`（关闭）
- `vsync_back_porch` 保持 **64**（用户确认的位置基准，未改）
- 关掉后 22 秒串口监控：`bands=0 timeouts=0`，DMA 无欠载，画面稳定不动

### 结论（重要）
- **画面对齐靠 `vsync_back_porch=64`**
- **不要开 bounce buffer**（会引入缓慢滚动）
- 若日后竖缝复现，改用 `num_fbs=2` + 帧翻转，不要再开 bounce buffer

## BOOT 键切页（2026-11-08，用户实测确认「有切」）

用户要求：短按 BOOT 切换页面（参考厂商 circle_UI demo 的"按 Boot 键旋转界面"）。

### 引脚说明（关键）
2.1 板 GPIO0 同时是 RGB 的 **R0 数据线**。
- 只开输入缓冲(FUN_IE)去读数据线电平是**不可靠的**：R0 随画面内容变化，会误判成按键。
- 正确做法（厂商 demo 同款）：把 GPIO0 改成 `INPUT_PULLUP`，牺牲红色最低位（32 级→16 级，1/32 误差，肉眼无感），
  换来按键稳定识别。

### 行为
| 操作 | 动作 |
|---|---|
| 短按（<1.2s） | 待机/时钟页 ⇄ 导航页 |
| 长按 ≥1.2s | 恢复自动切页（由手机导航数据决定） |

- 睡眠/熄屏时短按 = 先亮屏
- `kPowerOff=false`，所以长按不再走 3 秒关机分支（这块板没有 AXP2101）
- 串口命令 `btn` 可查当前电平/武装状态/当前覆盖页

### 实现位置
- `bootButtonInit()` / `bootButtonDown()`：GPIO0 输入上拉
- `pollButton()`：短按切 `g_pageOverride`（0=待机, 1=导航, -1=自动）
- 页面选择处：`g_pageOverride==0 -> UI_STANDBY`，`==1 -> UI_NAV`

## 撕裂 vs 漂移的权衡（2026-11-08）

- 开 bounce buffer → 画面慢慢漂移（已否）
- 关 bounce buffer → 16MHz 下大字号数字横向撕裂（"183" 被切成两截）

### 处理：降 PCLK
`pclk_hz` 16MHz → **12MHz**，给 RGB DMA 让出 PSRAM 带宽（帧率约 44Hz）。
串口 22 秒监控 `bands=0 timeouts=0`，无超时。

若仍有撕裂：
1. 继续降到 10MHz
2. 或恢复 16MHz 并改 `num_fbs=2` + 帧翻转（双缓冲，不重启 DMA，理论上既不撕裂也不漂移）

## ✅ 双帧缓冲改造：彻底解决撕裂（2026-11-08）

### 问题本质
单帧缓冲时，CPU 画图写的就是面板正在扫描的那块 PSRAM：一写就可能抢不到带宽，
DMA 断流后整行数据错位 → 大字号数字被横向切成两截（"183" 撕开）。

bounce buffer 能缓解，但它每帧重启 DMA，会引入缓慢滚动（已证明不可用）。

### 方案：双帧缓冲 + 脏矩形镜像
```
panel_rgb.cpp:  cfg.num_fbs = 2
                panelFramebuffers(&fb0,&fb1) / panelShowBuffer(fb)
fb_gfx:         只往"后台"那块画，并记录脏矩形
                flush(): ① 切扫描到刚画好的那块（内容完整，绝对不撕）
                         ② 把脏矩形 memcpy 到离屏那块（保证两块一致）
                         ③ 交换前后台
```
关键点：**镜像必须在切换之后做**，否则会写进正在显示的那块（第一版写错了顺序，已修）。

### 效果（实测串口）
| 场景 | flush 耗时 |
|---|---|
| 常态增量刷新（数字/文字局部） | **0.4–0.8 ms** |
| 整页重绘（切页） | 约 25 ms（460KB 镜像） |

内存：多占一块 460KB PSRAM（psram 7922876 → 7462060 可用），够用。

### 其他
- `pclk_hz` 暂时保持 12MHz（44Hz），双缓冲后可以再评估是否回到 16MHz
- 串口 `[LCD] ... flush=NNNus` 可直接看到每次刷新耗时

## 第三屏：码表页（2026-11-11）

BOOT 短按三页循环：**时钟 → 导航 → 码表**。长按仍回自动。

### 移植来源
1.75 寸 GPS 码表定稿：深蓝底 `#0B1B45`、蓝紫刻度带 `#3C55A4`、270° 表盘、0–180km/h、
每 2km/h 一格（每 10 中格、每 20 大格带数字）、140 以上红区、橙红渐变指针。

### 2.1 寸重算（逻辑 360 坐标 → 物理 480）
| 元素 | 逻辑值 | 物理 |
|---|---|---|
| 圆心 | (180,180) | (240,240) |
| 刻度带 | r147 / 宽20 | r196 / 宽26 |
| 刻度线 | 117..137 | 156..183 |
| 刻度数字 | r102，20 号字 | r136，27px |
| 指针 | r76..124，半宽4 | r101..165，8px 宽 |
| 大字车速 | 72 号字 | 96px |
| km/h | 20 号字 | 27px |

### 关键实现
- **坐标陷阱**：`gfx->fillRect/fillTriangle/fillCircle` 收 **逻辑 360 坐标**（内部 4/3 放大）；
  `rawFillRect/rawBlit/rawCopyFrom` 收 **物理 480**。第一版按物理坐标画，结果整个表盘放大了 4/3、圆心跑到屏幕外。
- **静态模板**：表盘渲染一次存进 PSRAM（460800 B），指针刷新时只从模板还原它扫过的矩形，
  实测增量刷新脏矩形很小，双缓冲下不撕裂。
- **字库**：新增 96px 字号（`gen_font.ps1` sizes 加 96）；字库头 3.65MB → 6.2MB，
  编译时间从 ~40s 涨到 ~5 分钟，固件 1.75MB (55%)。
- **数字等宽**：`asciiAdvance` 原来按墨迹宽度算前进量，'1' 太窄导致 "120" 挤成一团；
  改成数字用等宽前进量（`gl.w * 11/20`）。

### 调试命令
- `page m` 强制码表页 / `page n` 导航 / `page s` 待机 / `page a` 自动
- `spd 60` 强制车速（验证指针）/ `spd off` 用手机真实数据

### 抓帧工具重建
scratch 目录 24 小时被清理，旧脚本丢了。已重建到工程内：
`amapnavi21/tools/serial/nav_serial.py`（send / watch / dump / png，纯 python 生成 PNG）
venv: `Navigation/.venv`（pyserial）

## 码表页放大到全屏（2026-11-11）

用户要求"把码表做到全屏"。原表盘外沿只到物理 r209（离玻璃边 230 还有 21px），
所有半径统一 ×1.08：

| 元素 | 逻辑 | 物理 |
|---|---|---|
| 刻度带 | r159 / 宽22 | r212 / 29（外沿 227，贴着圆边） |
| 刻度线 | 126..148（大）/134/139 | 168..197 |
| 刻度数字 | r110 | r147 |
| 指针 | r82..134 | r109..179 |

大字号车速仍是 72 号（物理 96px）。刻度线略加粗（2.6/1.8/1.3）。

## 码表页视觉修正（2026-11-11）

用户反馈："指针不真实"、"码表边缘有锯齿"。

### 指针（重画）
原来是一截悬空的小棒（r101..165 等宽），确实不像仪表。现在：
- **从表心转出**，`ND_TAIL -30 → ND_BASE 13 → ND_TIP 132`（逻辑）
- **由粗到细**：根部 8.0 → 尖 1.2，4 段橙→红渐变
- **配重尾巴**（-30~13，深蓝灰 `#2C3B66`），**中心轴帽**（r12 深蓝 + 蓝紫描边 + 橙色心）
- 大字车速挪到**下方缺口**（`NUM_CY 174 → 247`），指针扫不到那片区域

### 圆边锯齿（逐像素抗锯齿）
多边形的顶点取整必然产生 1px 台阶。改成扫描环带：
- `FbGfx::rawBlend(x,y,c,alpha)` 新增单像素混合
- `drawBandAA()` 逐像素算半径和角度，边缘按覆盖率混合
- 结果：内外圆边平滑，红蓝分界仍是 345°（140km/h）精确分界

### 刻度线
三角形栅格化在 2~3px 宽时会丢像素（长短不一、断成点）。改成**物理坐标逐点填充**
（`tickLinePhys`），每根刻度严格一致。

### 其它修正
- 三位数（≥100）用 56 号字，避免和右下 180 刻度数字挤在一起
- 数字绘制前**先清底**（字库只画墨迹列，不清底会留旧字碎片）

### 指针断裂修正
锥形指针用三角形画，细到 1.6px 时 `fillTriangle` 的行扫描会漏行 → 指针中间断开。
改成**沿半径逐像素铺**（每 1px 一个 w×w 方块，宽度按 t 线性收窄 11→2.5），
连续性和锥形过渡都稳定；尾巴同样处理。已验证 88°（竖直）和 35°（斜向）都不断。
