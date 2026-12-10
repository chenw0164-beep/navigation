# Navigation 当前工作目录

用户于 2026-11-29 明确要求：所有本项目源码和文件迁入 `E:\带红绿灯版Navigation`，以后均在这里修改、编译、归档。

- 本目录是唯一现行工程根目录。鸿蒙源码在 `harmony/`，当前 1.75 接收端源码在 `amapnavi175/`，Android 源码在 `app/`，桥接源码在 `traffic-pilot-bridge/`。
- `amapnavi185/`、`amapnavi18/`、`amapnavi21/` 一并独立保留，不混用硬件目标。
- `archives/navigation_app-original/` 是 Documents 中旧副本的归档，不是现行编译源。
- 统一构建入口 `BUILD.ps1`；所有构建输出留在本目录。Android SDK/JDK/Arduino 全局工具链继续使用本机已安装位置。
- Android AIDL 工具的 `.d` 依赖文件对中文路径有编码问题，APP Gradle 使用 `generateLocalAidl` 任务生成同样的 Java 接口，由 Gradle 自己追踪 AIDL 输入，不解析该错误编码的 `.d` 文件。直接在 E 盘目录编译，无需映射盘符。
- ESP32 链接器不能可靠处理中文输出路径，`Firmware175` / `Firmware185` 构建临时用 `R:` 指向本目录，结束即解除；实际文件一直在此目录，R 盘已占用时停止而不覆盖。
- `App` 生成 APK，`Checks` 在本目录执行实际生产策略/JSON/协议及独立巡航 GPS 主机测试。当前 Gradle 测试 Worker 对中文目录有类加载问题，不把该 Worker 失败报为通过。
- 脚本优先由自身路径计算工程根目录，禁止重新依赖已迁走的 Desktop/Navigation、Documents/navigation_app 或 D 盘桥接研究目录。
- 每次功能或固件改动先更新 `CHANGELOG.md`。保留稳定发布镜像和部署记录；历史报告中的旧路径是当时证据，不批量改写历史记录。
- 迁移不授予新的刷写权限。刷机使用用户当前授权和实测分区；写前展示端口/范围，写后独立 verify-flash 并核对启动日志。不得从迁移目录推导可写其他分区。
- 串口诊断先设置 `dtr=False; rts=False` 再打开端口。不得以空闲时无导航数据判断蓝牙连接死亡。

迁移文件逐一 SHA-256 校验记录位于 `migration-20261129/verified-files.json`。
