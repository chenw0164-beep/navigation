# Navigation — 摩托车/车载圆屏导航投屏与红绿灯领航系统

> [!IMPORTANT]
> **声明：本项目仅用于技术交流、学习研究与个人非商业 DIY 开发使用，严格禁止任何商业用途。**
> 使用高德开放平台 API Key、「红绿灯领航」及其他第三方服务/软件时，使用者必须自行遵守对应权利人的服务条款与法律法规。详见下方 [免责声明与使用条款](#免责声明与使用条款)。

一套面向 **HarmonyOS NEXT（鸿蒙原生）** 与 **ESP32-S3 1.75″ AMOLED 圆形 HUD 显示屏** 的低功耗 BLE 导航投屏、独立巡航车速与红绿灯读秒系统（同步保留 Android 客户端及历史 1.85″ / 1.8″ / 2.1″ 屏幕接收端源码）。

> **当前稳定节点（`milestone-20261210-h1.3.43-fw1.5.19`）**
> - **鸿蒙手机端**：`Navigation 1.3.43`（`versionCode: 1000047`，`harmony/`，BLE 目标 `NaviRelay-175`，支持 App 内手动填写高德 Key）
> - **1.75″ 接收端固件**：`1.5.19-hud-175`（`amapnavi175/`，466×466 CO5300 AMOLED，BLE 广播名 `NaviRelay-175`）
> - **红绿灯领航桥接**：`RedGreenPilot-3.1.0-LocalBridge-v8.0`（`traffic-pilot-bridge/`）

> [!NOTE]
> **项目进度说明**：本项目目前仍处于持续开发与打磨阶段，**整体还不完善，但主体功能已基本能用**。后续会结合日常实路体验继续优化完善，**欢迎感兴趣的朋友和开发者一起参与开发完善、交流想法！** 详见下方 [项目现状、后续计划与参与共建](#项目现状后续计划与参与共建)。

---

## 界面与交互效果预览

> 下方圆屏画面与 3 秒关机动画均直接渲染自仓库内的 1:1 交互式预览页 [`preview/hud-1.5.9-preview/index.html`](preview/hud-1.5.9-preview/index.html) 与 [`preview/hud-1.5.14-pwr-off-3s/index.html`](preview/hud-1.5.14-pwr-off-3s/index.html)（支持点击下方链接在浏览器中直接交互体验，也可克隆后离线双击打开）。

<table>
  <tr>
    <td align="center" width="25%">
      <a href="https://chenw0164-beep.github.io/navigation/preview/hud-1.5.9-preview/index.html">
        <img src="docs/images/preview-hud-159-nav-dark.png" width="210" alt="1.75寸圆屏 夜间深色导航页与超速红光提醒" />
      </a>
      <br />
      <b>导航页 · 夜间深色 + 超速红光</b><br />
      <sub>三色实体红灯 22s + 路况进度弧</sub>
    </td>
    <td align="center" width="25%">
      <a href="https://chenw0164-beep.github.io/navigation/preview/hud-1.5.9-preview/index.html">
        <img src="docs/images/preview-hud-159-nav-light.png" width="210" alt="1.75寸圆屏 日间浅色导航页与绿灯读秒" />
      </a>
      <br />
      <b>导航页 · 日间浅色 + 绿灯读秒</b><br />
      <sub>466×466 抗锯齿 · 长按切深/浅主题</sub>
    </td>
    <td align="center" width="25%">
      <a href="https://chenw0164-beep.github.io/navigation/preview/hud-1.5.14-pwr-off-3s/index.html">
        <img src="docs/images/preview-hud-1514-cruise.png" width="210" alt="1.75寸圆屏 独立 GPS 巡航页" />
      </a>
      <br />
      <b>独立 GPS 巡航页</b><br />
      <sub>短按 BOOT 切换 · 放大三色灯箱</sub>
    </td>
    <td align="center" width="25%">
      <a href="https://chenw0164-beep.github.io/navigation/preview/hud-1.5.14-pwr-off-3s/index.html">
        <img src="docs/images/preview-hud-1514-pwr-off-3s.gif" width="210" alt="长按 PWR 键 3 秒亮浓黄绕圈关机动画" />
      </a>
      <br />
      <b>PWR 长按 3 秒关机动画（动图）</b><br />
      <sub>亮浓黄粗弧绕圈 + 底部红电源标</sub>
    </td>
  </tr>
</table>

<p align="center">
  <b>在线交互式 Web 预览（点击直接体验）：</b>
  <a href="https://chenw0164-beep.github.io/navigation/preview/hud-1.5.9-preview/index.html">🚦 导航界面与三色实体红绿灯（hud-1.5.9-preview）</a>
  &nbsp;|&nbsp;
  <a href="https://chenw0164-beep.github.io/navigation/preview/hud-1.5.14-pwr-off-3s/index.html">⏻ PWR 长按 3 秒关机进度弧（hud-1.5.14-pwr-off-3s）</a>
</p>

---

## 核心特性

### 1. 手机端（HarmonyOS NEXT `Navigation`）
- **原生高德导航 + BLE 投屏**：支持驾车/摩托车路线规划、多方案对比预览、实时路况地图、锁屏/后台持续导航保活（`bluetoothInteraction` + `location` 长时任务）。
- **双通道低延迟 BLE 协议**：
  - `FFE1`（JSON v2，严格 500 B 预算）：推送转向动作、下一路口距离、剩余里程/ETA、实时车速、路段限速、电子眼、车道线、24 段实时路况进度条、红绿灯状态与倒计时、独立巡航 GPS。
  - `FFE2`（2-bit 4 级灰度抗锯齿位图）：推送高清中文当前道路名与下一道路名，断包自动兜底重推。
- **高可靠偏航重算**：
  - 持续向高德导航引擎注入系统原生 GNSS（WGS-84 原始定位与航向），解决红灯停车或弱信号下引擎位置卡住的问题；
  - 低速拥堵偏航 6 秒快速触发，支持「原位重算 → 滞后起点自动升级硬重算」两段恢复；
  - 硬重算静默切换，**不会误播“开始导航，全程…”**，仅单次播报“已为您重新规划路线”后自动恢复正常转向语音。
- **路线级红绿灯预判联动**：通过共享文件（`Navigation-light.json` / `Navigation-route.json`）与红绿灯领航桥接联动，按当前高德导航规划路线和转向精准匹配前方路口灯色与倒计时（支持无倒计时支路纯灯色显示）。

### 2. 1.75″ 圆屏接收端（`amapnavi175`）
- **466×466 原生物理分辨率抗锯齿渲染**（Waveshare ESP32-S3-Touch-AMOLED-1.75，CO5300 QSPI + PSRAM 双缓冲）：
  - **待机首页**：原生 40 px（物理 52 px）高清 `Navigation` 标题 + 大号时钟 + 蓝牙连接状态 + 提示信息。
  - **导航页**：顶部 1/4 彩色实时路况进度弧（畅通绿 / 缓行黄 / 拥堵红 / 严重拥堵深红）、转向大图标、下一路口大号距离、左栏剩余里程与预计到达、右侧限速/500 m 电子眼圆牌、横向三色实体胶囊红绿灯与 56 px 超大读秒、实时车速，超速时触发 **360° 边缘渐进红光呼吸提醒**。
  - **独立巡航页**：不开启导航时也能通过手机系统 GNSS 实时显示车速、路段限速/电子眼、放大版三色红绿灯与超速边缘红光。
  - **电源与唤醒体验**：侧边 `PWR` 键精准长按 **3 秒** 绘制底部红电源标与绕圈亮浓黄进度弧彻底断电关机；未连蓝牙待机 30 分钟自动熄屏，按 `BOOT` / `PWR` 或触摸屏幕即刻稳定唤醒。

---

## 仓库目录结构

```text
.
├─ harmony/                 # ★ 现行鸿蒙原生手机 App（Navigation，ArkTS）
├─ amapnavi175/             # ★ 现行 1.75" ESP32-S3 AMOLED 接收端固件（C++/Arduino）
│   ├─ tools/               #    字库生成脚本（gen_font.ps1 + charset.txt）
│   └─ tests/               #    C++17 编译期策略静态断言测试
├─ amapnavi185/             # 1.85" 历史硬件接收端源码（独立保留，勿与 1.75" 混用）
├─ amapnavi18/              # 1.8"  接收端固件源码（独立保留）
├─ amapnavi21/              # 2.1"  接收端固件源码（独立保留）
├─ app/                     # Android 客户端源码（Kotlin/Gradle）
├─ traffic-pilot-bridge/    # 红绿灯领航本地文件桥接层源码与打包脚本
├─ tools/                   # 鸿蒙/安卓/固件主机回归测试套件（26 套 Node.js 测试 + 诊断脚本）
├─ preview/                 # 离线可双击打开的交互式 HUD / 图标 Web 预览
├─ BUILD.ps1                # 统一构建与测试入口（Windows PowerShell）
└─ CHANGELOG.md             # 完整版本变更与实机验证台账
```

---

## 硬件与通信协议

<p align="center">
  <img src="docs/images/waveshare-esp32s3-amoled-175.jpg" alt="微雪 Waveshare ESP32-S3-Touch-AMOLED-1.75 圆屏开发板" width="260" />
  <br />
  <sub>微雪（Waveshare）1.75 寸 AMOLED 圆屏开发板（ESP32-S3-Touch-AMOLED-1.75）</sub>
</p>

| 项目 | 规格 |
|---|---|
| 现行接收端主板 | **微雪（Waveshare）1.75 寸圆屏开发板**（`ESP32-S3-Touch-AMOLED-1.75`，16MB Flash，8MB OPI PSRAM） |
| 显示 / 触摸 / 电源 | CO5300 466×466 QSPI AMOLED / CST9217 I2C 触摸 / AXP2101 PMU |
| BLE 广播名 | `NaviRelay-175`（未连接时广播；已连接时自动停止广播，属正常现象） |
| BLE Service UUID | `0000ffe0-0000-1000-8000-00805f9b34fb` |
| BLE 特征值 | `FFE1`（JSON 导航/巡航/红绿灯帧，Write Without Response）、`FFE2`（2-bit 路名位图分片） |

---

## 日常使用说明

### 一、接收端按键与触摸操作（1.75″ 固件 `1.5.19-hud-175`）

| 操作 | 熄屏状态下 | 亮屏状态下 |
|---|---|---|
| **`PWR` 键短按** | 唤醒屏幕 | 无动作（防误触） |
| **`PWR` 键长按 3 秒** | 亮屏并开始画关机弧 | 底部出现红电源标 + 顺时针亮浓黄粗弧，满 3 秒彻底断电关机；中途松手自动取消 |
| **`BOOT` 键短按** | **即刻唤醒屏幕**（不误切页） | 在「主导航/待机页」与「独立 GPS 巡航页」之间切换 |
| **屏幕触摸** | 唤醒屏幕 | **上滑 / 下滑** 调节亮度（±20%）；**长按** 切换深色/浅色主题；单击忽略防误触 |
| **自动熄屏** | — | 未连接蓝牙且待机满 30 分钟自动熄屏省电 |

### 二、手机端（HarmonyOS `Navigation`）使用流程

1. **首次配置高德 API Key（无需改代码）**：
   - 打开 `Navigation`，切到底部 **设备** 页（或点击 **导航** 页顶部黄色提示栏的 **`去填写 Key`**）；
   - 在 **高德 API Key** 卡片中点击 **`复制 AppID`**；
   - 前往 [高德开放平台控制台 → 应用管理](https://console.amap.com/dev/key/app) 创建应用 → 添加 Key → 服务平台选 **HarmonyOS**，粘贴刚复制的 `AppID` 即可获得 32 位 Key；
   - 将 Key 粘贴到 App 输入框中，点击 **`保存并应用`**（首次填写后地图、搜索与导航**立即生效**，Key 持久化保存在本机，后续覆盖升级无需重复输入）。
2. **授权与后台保活**：按提示授予 **位置信息（建议允许始终/后台定位）**、**蓝牙** 与 **通知** 权限，并在系统电池设置中将应用设为**允许后台运行**，避免锁屏骑行时被系统冻结。
3. **连接接收端**：给 1.75″ 接收端通电（首页显示 `Navigation` 与 `未连接`）→ 在手机端 **设备** 页点击扫描并连接 `NaviRelay-175` → 接收端变为绿色 **`已连接`** 并同步手机时钟。
4. **开启导航**：在手机端搜索目的地 → 选择 **摩托车 / 驾车** 与路线方案 → 点击开始导航，接收端自动进入全功能导航 HUD；到达目的地后自动切至到达页并随后回到待机页。
5. **开启独立巡航**：无需输入目的地，点击手机端「高德巡航」并短按接收端 `BOOT` 键，即可实时查看 GPS 车速、路段限速与前方红绿灯。
6. **绑定红绿灯领航（可选，推荐一次绑定）**：
   - 手机同时运行桥接版「红绿灯领航」；
   - 进入 `Navigation` 的 **红绿灯** 页面，按界面提示选择并绑定公共下载目录下的 `Navigation-light.json`（灯态数据）与 **`Navigation-route.json`**（导航路线同步文件）；
   - 绑定 `Navigation-route.json` 后，红绿灯领航会自动跟随高德当前规划路线与转向精准预判目标路口，无需再手动设置。

---

## 开发者构建、测试与刷机指南

### 环境依赖
- **鸿蒙端**：DevEco Studio / HarmonyOS Command Line Tools（API 26 / HarmonyOS 26.0.0）、`ohpm`、`hdc`
- **ESP32 接收端**：`arduino-cli` + `esp32:esp32`（ESP-IDF v5.5 / Arduino Core 3.x）+ 库（`Arduino_GFX`、`NimBLE-Arduino`、`ArduinoJson`、`XPowersLib`）+ `esptool`
- **回归测试**：Node.js 22+（支持 `--experimental-strip-types` / 内置 `stripTypeScriptTypes`）
- **安卓端（可选）**：JDK 21 + Android SDK

### 首次配置（从 GitHub 克隆后）
1. **初始化签名配置模板**（本地 `harmony/build-profile.json5` 已被 `.gitignore` 忽略，不会被误提交）：
   ```powershell
   Copy-Item harmony\build-profile.json5.example harmony\build-profile.json5
   ```
2. **拉取依赖并配置鸿蒙调试签名**：在 `harmony/` 目录执行 `ohpm install` 拉取 `@amap/amap_lbs_*` 依赖；用 DevEco Studio 打开 `harmony/`，在 `File → Project Structure → Signing Configs` 登录华为开发者账号自动生成签名（写入本地 `harmony/build-profile.json5`）。
3. **编译并安装到手机**：无需修改任何 `.ets` 源码，编译安装后直接打开 App，在 **设备 → 高德 API Key** 页面一键复制本机 `AppID`、去高德开放平台申请 HarmonyOS Key 并粘贴保存即可立即使用。
4. **检查工具路径**：根据本机工具安装位置，按需调整 `BUILD.ps1` 中的 `DEVECO_SDK_HOME` / `JAVA_HOME` / `ANDROID_HOME`。

### 统一构建与测试命令（PowerShell）

在工程根目录执行：

```powershell
# 1. 运行全部 26 套鸿蒙与固件契约回归测试（建议每次改动后先跑）
.\BUILD.ps1 -Target HarmonyChecks

# 2. 编译鸿蒙签名 HAP（输出 harmony/entry/build/default/outputs/default/entry-default-signed.hap）
.\BUILD.ps1 -Target Harmony

# 3. 编译 1.75" 接收端固件（自动临时映射 R: 避开中文路径，输出 amapnavi175/build-output/amapnavi175.ino.bin）
.\BUILD.ps1 -Target Firmware175

# 4. 其他可选目标
.\BUILD.ps1 -Target Firmware185   # 1.85" 历史硬件接收端固件
.\BUILD.ps1 -Target App           # Android APK
.\BUILD.ps1 -Target Checks        # Android/巡航主机测试
.\BUILD.ps1 -Target Bridge        # 红绿灯领航桥接包
```

### 安装与刷机

- **安装鸿蒙 HAP 到手机**：
  ```powershell
  hdc install -r harmony\entry\build\default\outputs\default\entry-default-signed.hap
  ```
- **刷写 1.75″ ESP32-S3 接收端（仅写激活应用分区 `app0: 0x010000`，不动分区表与 `otadata`）**：
  ```powershell
  # 将 COM17 替换为实际串口号
  esptool --chip esp32s3 --port COM17 --baud 921600 --after no-reset write-flash --flash-mode dio --flash-freq 80m --flash-size 16MB 0x010000 amapnavi175\build-output\amapnavi175.ino.bin
  # 独立校验并硬复位启动
  esptool --chip esp32s3 --port COM17 --baud 460800 --no-stub --after hard-reset verify-flash 0x010000 amapnavi175\build-output\amapnavi175.ino.bin
  ```
- **串口诊断注意事项**：ESP32-S3 原生 USB-CDC 打开串口时若拉动 DTR/RTS 会复位板子，使用 Python 读取日志前务必设置：
  ```python
  s.dtr = False
  s.rts = False
  s.open()
  ```
  支持的串口诊断指令：`pmu`（查询 AXP2101 寄存器）、`dump`（导出 466×466 RGB565 实时帧缓冲）、`reboot`（软件重启）。

### 离线 Web 预览
无需启动服务器，直接用浏览器双击以下 HTML 文件即可离线交互预览（也可通过上方 GitHub Pages 链接直接在线体验）：
- 1.75″ 导航界面、横向三色实体红绿灯与日夜/超速预览：`preview/hud-1.5.9-preview/index.html`（[在线预览](https://chenw0164-beep.github.io/navigation/preview/hud-1.5.9-preview/index.html)）
- 1.75″ 3 秒长按关机弧与巡航/导航 HUD 预览：`preview/hud-1.5.14-pwr-off-3s/index.html`（[在线预览](https://chenw0164-beep.github.io/navigation/preview/hud-1.5.14-pwr-off-3s/index.html)）
- 导航/巡航/路线红绿灯联动预览：`preview/hud-1.5.13-harmony-1.3.37/index.html`
- App 3D 图标方案预览：`preview/navigation-app-icons-20261209/index.html`

---

## 常见问题排查（FAQ）

1. **手机搜不到 `NaviRelay-175`？**
   接收端在已被某台手机连接时会停止 BLE 广播；请先断开其他设备或重启接收端再扫描。
2. **导航时小路不显示红绿灯或直行/转弯方向与导航不一致？**
   请检查手机端 **红绿灯** 页是否已绑定 `Navigation-route.json`；若支路路口高德云端未下发相位（`curState=0`），则无法显示读秒属云端数据范围限制。
3. **锁屏骑行一段时间后导航停止更新？**
   请确认系统已允许 `Navigation` 后台运行且位置权限开启，避免省电策略强杀后台进程。
4. **编译 ESP32 固件报错找不到路径？**
   `BUILD.ps1` 编译固件时会临时使用 `R:` 盘映射工程目录以规避工具链中文路径限制，请确保 `R:` 盘未被占用。

---

## 项目现状、后续计划与参与共建

### 当前状态
本项目由个人业余时间 DIY 开发维护，**目前还不完善，但核心链路（鸿蒙端高德导航/巡航 + 微雪 1.75″ 圆屏 BLE 投屏 + 红绿灯联动）已基本能用**。受限于个人精力、机型与实路测试场景，部分复杂路况、细节交互与边缘兼容性仍在持续排查打磨中，**后续会继续更新完善**。

### 后续计划（Roadmap）
- **导航与红绿灯稳定性**：持续根据真实骑行/驾车路测反馈，优化复杂立交、支路小路灯态匹配、偏航重算与长时间后台保活稳定性；
- **圆屏 HUD 视觉与功能细节**：完善更多自定义显示样式、低电量/充电状态提示、亮度自适应与交互体验；
- **多端与多硬件兼容**：持续整理和对齐 Android 端及其他尺寸 ESP32 圆屏适配，降低复刻门槛；
- **文档与复刻指南**：陆续补充更详细的环境搭建、刷机排错、3D 外壳/支架安装经验等图文说明。

### 欢迎一起开发完善（Contributing）
开源的乐趣在于交流与共建，无论你是鸿蒙开发者、嵌入式玩家还是摩托车/车载 DIY 爱好者，都非常欢迎以以下方式参与：
1. **提 Issue 反馈与建议**：遇到 Bug、兼容性问题或有好点子，欢迎前往 [GitHub Issues](https://github.com/chenw0164-beep/navigation/issues) 反馈（附上手机系统/固件版本、复现步骤或脱敏日志会更便于定位）。
2. **提交 Pull Request 贡献代码**：
   - Fork 本仓库并基于 `main` 创建功能/修复分支；
   - 修改代码后，建议先在本地运行 `.\BUILD.ps1 -Target HarmonyChecks` 确保回归测试全部通过，并按需验证 `Harmony` / `Firmware175` 编译；
   - 发起 [Pull Request](https://github.com/chenw0164-beep/navigation/pulls) 并简要说明改动动机与验证方式；
   - **安全提醒**：提交前请务必确认未包含个人高德 API Key、`harmony/build-profile.json5`、签名证书、手机序列号或真实 MAC 地址等敏感信息。
3. **分享 DIY 成果与交流**：欢迎在 Issue 中分享你的实车安装方案、外壳/支架设计、实路反馈或不同屏幕适配思路（共同遵守非商业交流原则）。

如果这个项目对你的个人 DIY 有所启发，欢迎点个 **Star** 或 **Watch** 关注后续更新！

---

## 变更历史

完整迭代记录、路测复盘与发布哈希校验见 [CHANGELOG.md](CHANGELOG.md)。

---

## 免责声明与使用条款

使用、克隆、编译、刷写或参考本项目前，请仔细阅读并同意以下条款（完整授权文本见 [LICENSE](LICENSE)）：

1. **仅限交流学习与个人 DIY（严禁商业用途）**
   - 本项目全部功能、源代码、固件及文档**仅限于技术交流、学习研究与个人非商业 DIY 开发使用**。
   - **严格禁止将本项目（含修改版、衍生版、编译成品或预刷写固件的硬件成品）用于任何商业销售、收费分发、付费代刷、商业服务集成或未经授权的转售行为**。
2. **第三方服务与软件条款合规（高德 Key / 红绿灯领航等）**
   - **高德开放平台（AMap）**：使用地图、搜索与导航功能时，使用者必须自行在高德开放平台注册并申请个人 HarmonyOS / Android API Key，严格遵守《高德开放平台服务协议》、调用配额及版权规定。本仓库不内置、不共享、不分发任何个人 Key。
   - **「红绿灯领航」及其他第三方软件**：本仓库**不分发任何第三方闭源 APK 或专有资源**；任何与「红绿灯领航」等第三方软件的本地联调、共享文件配置均须由使用者在遵守对应软件用户协议、知识产权规定与当地法律法规的前提下自行完成，因违规使用产生的一切后果由使用者自行承担。
   - **无官方关联声明**：本项目为个人独立开源 DIY 项目，与高德地图（AMap）、华为（HarmonyOS）、微雪（Waveshare）、乐鑫（Espressif）及「红绿灯领航」等任何官方机构或商业主体无合作、授权或背书关系；文中涉及的商标、产品名与接口名均归各自权利人所有，仅用于兼容性说明。
3. **行车与骑行安全警告**
   - 本项目属于个人 DIY 实验性辅助显示装置，**并非车规级仪表或安全认证导航设备**。
   - 驾驶或骑行时请始终以实际路面交通信号灯、标志标线、交警指挥及道路交通安全法规为准；**严禁在行驶过程中操作手机、配置 Key 或长时间低头盯屏**。
4. **刷机风险与无担保声明（AS-IS）**
   - 本项目按**“现状（AS IS）”**提供，不作任何明示或暗示的稳定性、准确性或适用性担保。固件刷写存在设备异常或硬件损坏风险，请务必核对开发板型号与分区偏移后自行评估操作；作者及贡献者不对因使用本项目造成的任何交通事故、违章处罚、硬件损坏、数据丢失或其他直接/间接损失承担责任。
5. **GitHub 社区规范与侵权通知处理**
   - 本仓库严格遵守 [GitHub 服务条款（Terms of Service）](https://docs.github.com/site-policy/github-terms/github-terms-of-service) 与 [GitHub 社区准则（Community Guidelines）](https://docs.github.com/site-policy/github-terms/github-community-guidelines)，不托管、不传播任何侵权二进制、私钥或敏感个人信息。
   - 如任何版权方或权利人认为本仓库内容存在不妥或侵权风险，请通过本仓库 GitHub Issue 联系说明，核实后将第一时间下架或删除相关内容。

