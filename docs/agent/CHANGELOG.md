# 功能变更记录

### 0.1.10 Preview · 2026-12-15

- 外接 NMEA 按定位时刻合帧，过滤无效车速和过期航向。
- 里程依据不足时保留原始记录。性能成绩只从封存记录重算，同时保存计算参数和版本。
- versionCode 11。预览附件为调试签名 APK，不含本机高德 Key，高德底图可能不可用。实车定位和成绩仍待验证。

分发构建使用 `-PcmtsPreviewWithoutMapKey`，日常构建沿用本机配置。

按时间倒序。历史条目保留各版发布和交接时的验证记录。

## 2026-12-14 — 管理 #118：退役外接定位与断点留痕

- 处理 USB 拔出、读端结束、显式失锁、超时及重连；增加无 IMU 的 WS 失效通知和定位兜底，地图标记末点，简表不再保留失效定位数值。
- 录制及暂停边界以 gnss.gap 留痕，回放、里程重建与封存重算不再跨越明确缺口。含断点的 VBO 使用 Win 已支持的分段标志。
- 云端以合成数据检查 JVM、服务链与 Win 解析；不等于 APK、真机、实车或完整 Windows 验收。

## 2026-12-14 — 将 NMEA 定位质量接入封存回放

- 同步 master 的 PR #3。由 ScoreFiles 读取校验过的 CSV 并计算摘要，保留仅 RMC 不计分以及 USB、UART2 模拟定位识别。
- 定位质量回归用例先失败后通过。仓库检查、Debug 构建、单测和 lint 均通过。232 项单测中 230 项通过，符号链接和 VBO 样本两项跳过。未做实机验证。

## 2026-12-14 — 合并录制保护与外接 NMEA 处理

- 同步 master 的录制保护。停录快照不消耗实时 HPR，末帧与实时定位使用相同的航迹角和基线字段。外接静止或缺测记录保留，手机静止记录沿用 CSV 核验。
- 增加停录后实时补帧测试，分别验证等值 UTC 和相差半秒的定位合帧、里程与原始 CSV 导出。
- 本地仓库检查、Debug 构建、单测与 lint 通过。211 项单测中 209 项通过，符号链接创建与本地 VBO 样本用例跳过。未做实机复验。

## 2026-12-14 — 外接 NMEA 失锁恢复与录制完整性

- 隔离无效 GGA 和 V 状态 RMC 的时间，避免误判跨日。按 HPR 接收时刻判断基线时效，忽略重复报文时不标记缺速。
- 新增三项回归测试，修复前均失败，修复后均通过。离线 assembleDebug、testDebugUnitTest、lintDebug 均成功。195 项单测中 194 项通过，VboTest.suppliedSamplesHaveUsableTracks 因缺少本地样本目录跳过。未做实机验收。

## 2026-12-14 — 外接 NMEA 合帧与运动量保护（候选）

- 区分 RMC 航迹角、HPR 基线角与缺测速度，识别 USB/A576 模拟模式，VBO 改取时间不晚于该定位的最近 IMU。缩略仪表不沿用失效速度。外部录制即使零里程也保留，不改纯手机策略。
- 云端 Kotlin/JVM 直接编译非界面模块（含服务）及抽取的界面纯函数，38 类共 192 项，191 通过、0 失败、1 项因缺本地 VBO 样例跳过。Gradle 发行包下载失败；正式构建、Lint、硬件及 Windows 验收待做。

## 2026-12-14 — 合入主线录制保护

- 成绩读取与停录校验共用 SessionCsvWriter.HEADER 和 RecordingFinalization.completeSampleValues，补测加速度行截断。离线 Debug 构建与 lint 通过，单测 208 通过，符号链接权限和 VBO 样本限制各跳过 1 项。未做真机验收。

## 2026-12-14 — 修复整段录制校验与旧版低终速历史

- 计算前检查原始录制表头及各行，拒绝损坏表头、截断记录和非法数值。旧版 1.1 从 zeroDefinition 恢复起步阈值后再构造配置。
- 本地性能模块 JVM 测试 54 项，修复前新增两项失败，修复后全部通过。未连接真机验收。
- 离线 assembleDebug、testDebugUnitTest、lintDebug 通过。单测 195 项通过，1 项因缺本地 VBO 样本跳过。lint 有 26 个警告、6 条提示，无错误。

## 2026-12-14 — 管理 #122：封存后重算性能成绩（候选）

- 性能尝试关闭写入并核对终态后才发布原版。历史列表与详情显示结果自身的段名和未复核状态，不将原记录标记当作认证。后台读取，详情校验样本摘要；未封存、旧格式或损坏状态禁用重算。整段回放另验关闭标记，不发布未达终点的通过成绩。未调整定位、录制停止、Win 协议或计分公式。
- 云端 Kotlin/JVM 直接编译非界面代码与界面文件内抽取的纯函数，JUnit 共 194 项，193 通过、0 失败、1 项依赖本地 VBO 样本跳过。含新增 18 项，覆盖 5 点写入中、起步阈值、控制时序、中断、重试、并发和历史兼容。Gradle 9.6.0 分发包下载失败，未完成 APK、Compose、Lint 与设备验收。

## 2026-12-14 — 录制文件保护（候选，未发布）

- 停录时保存选中外接定位源缓冲的最后一帧 NMEA 定位。里程积分在暂停、定位中断和来源切换时断开。
- 停止时刻用于时长和首尾覆盖检查。写入器排空和 CSV 完整性校验在后台 I/O 线程执行，截断的采样行会保留原始文件。
- 缺速度、覆盖缺口或零速和位置矛盾时，以「里程依据不足」保存原始 CSV；仅充分证实静止且原始行完整时保留既有零里程清理。
- 新录制元数据增加可选的 `distanceStatus`；缺测且无已累计距离用 JSON null，不把未知标作 0。旧会话和原始 CSV 格式不迁移，不改导出定位有效性规则。
- JVM 合成用例覆盖记录收尾、重复停止、目录重读与 CSV 字节一致性。
- `testDebugUnitTest`、`lintDebug` 和 `assembleDebug` 通过。190 项单测中 188 项通过。符号链接用例因 Windows 权限跳过，VBO 用例因缺少本地样本跳过。实机与系统存储选择器复验待执行。

## 2026-12-08 — 0.1.9 / versionCode 10

- 执行来源：用户在 CMTS客户端开发群要求把最新状态推送到 GitHub、更新 README 并注明更新内容，功能有更新时版本号末位升一；CMTS · Android开发执行。
- 功能名称：A576 板载 UART2 定位源；VBO SAF 导出保留 `.vbo` 后缀。
- 修改内容：汇总 `0ad3957`（新增「A576 板载 UART2」定位源，复用前台服务与 NMEA 解析）与 `78c10a4`（VBO 导出改用 `CreateDocument("*/*")`，避免系统文件选择器 / 微信把建议名 `.vbo` 改成 `.bin`；USB 调试页原始 `.bin` 导出不变）。版本 `versionName 0.1.9` / `versionCode` 10。
- 涉及文件：`app/build.gradle.kts`、`README.md`、`PROJECT_STATE.md`、`docs/agent/CHANGELOG.md`、`docs/agent/HANDOFF.md`。本地未提交的 `AGENTS.md` 改动不纳入本次发布。
- 验证结果：P16 上 `assembleDebug` 通过，输出 APK 元数据 `versionName 0.1.9` / `versionCode` 10；`--rerun-tasks testDebugUnitTest lintDebug` 实际重跑，36 个测试套件共 176 项单元测试，0 失败、0 错误、0 跳过；Lint 0 errors、26 warnings、6 hints。VBO 导出后缀与本版真机安装本轮未复测；**未宣称室外实车验收通过**。
- 兼容性影响：不改远程协议与数据格式；记录页 VBO 导出文件内容不变，仅修复文件名后缀。

## 2026-12-07 — A576 UART2 本地验收版

- 新增「A576 板载 UART2」定位源，复用现有前台服务和 NMEA 解析。设备节点与采集状态显示在定位入口。
- Windows 构建 `assembleDebug`、176 项单测、`lintDebug` 通过。在当前 A576 保留应用数据覆盖安装，CMTS 应用进程已实测打开板载 UART2。切到手机 GNSS 时释放设备节点，缺少 GPS provider 时显示状态，切回后重新打开。
- 取实际模拟器记录的 100 组 GGA/RMC，经现有 NMEA 解析器校验，每组产出一份模拟定位。
- 用户实测模拟器行驶时，A576 上的 CMTS Android 可显示行驶轨迹。此项覆盖管理 #4 的串口输入及 Android 前台定位，Android 转发、Windows 接收与直接 SIL 对照待联测。

## 2026-11-17 — 0.1.7 / versionCode 8

- 执行来源：本版本合入 `master`，详见 `README.md` 与 `docs/GROKBOT_HANDOFF_2026-11-17.md`
- 功能名称：记录列表增强、仪表行程参数、成绩累计、GG 图、地图跟随/缩放与短轨迹丢弃
- 修改内容：记录列表可打开外部 VBO/KML（仅预览），显示时长与行驶里程，可重命名，导出文件名与显示名一致；列表立即展示，时长与里程后台补算。里程按定位速度对时间积分（阈值 0.5 km/h，间隔超过 5 s 跳过），录制结束或旧文件首次打开时写入 `metadata.json`，之后只读缓存。停止录制时若行驶里程为 0，删除该会话并提示「轨迹过短，未记录」。实时仪表顶部一行参考文字显示录制时间、行驶时间（不含停车）和行驶里程。同一次录制中停车再开不再清空成绩；加速成绩同时显示距离，加速时间与制动距离用香槟金强调。姿态页增加去重力 GG 图（拖影 5 s，量程 ±1 g，红色轨迹随时间变淡），并调整俯仰/侧倾与 GG 的横竖屏布局。谷歌地图最大缩放提到 21；锁定跟随时不再把缩放打回 16。应用内显示软件版本。
- 涉及文件：`TripMetrics.kt`、`SessionCatalog.kt`、`GgPlot.kt`、`RecordsScreen.kt`、`Kml.kt`、`CaptureService.kt`、`Dashboard.kt`、`MainActivity.kt`、`MapScreen.kt`、`AmapScreen.kt`、`performance/RunCycle.kt`、`PerformanceController.kt`、`PerformanceScreen.kt` 及对应单测；`README.md`、`PROJECT_STATE.md`、`docs/agent/*`
- 验证结果：P16 上 `assembleDebug`、`testDebugUnitTest`、`lintDebug` 通过（以本轮构建日志为准）。已多次覆盖安装到 S23 Ultra（SM-S9180）并保留数据。本轮功能与室外实车仍需用户验收。
- 兼容性影响：`metadata.json` 新增可选字段 `displayName`、`recordingDurationNs`、`movingDurationNs`、`distanceMeters`、`endedUtcMs`、`tripMetricsVersion`、`movingSpeedThresholdKmh`；旧会话缺字段时首次扫描补写。不改远程协议。原始定位与导出坐标仍为 WGS84。

## 2026-11-17 10:20 Asia/Shanghai — CMTS · Android开发

- 功能名称：落地多 Agent 文档结构
- 修改内容：新增 `PROJECT_STATE.md` 与 `docs/agent/` 下 `CHANGELOG.md`、`ARCHITECTURE.md`、`HANDOFF.md`、`KNOWN_ISSUES.md`；在保留原有硬性边界的前提下更新 `AGENTS.md` 与 `CONTEXT_INDEX.md`，把现有 `GROKBOT_HANDOFF_*`、ADR 纳入索引而不是覆盖。
- 涉及文件：`AGENTS.md`、`CONTEXT_INDEX.md`、`PROJECT_STATE.md`、`docs/agent/*`
- 验证结果：对照 `master` @ `0abde54` 的源码与 README / 既有交接撰写；本轮无功能代码变更，未执行 Gradle 构建或实机测试。
- 兼容性影响：无协议或数据格式变更。用户于 2026-11-17 授权提交；高德 20 Hz 轨迹锯齿按用户意见保留在已知问题中，优先级低。

## 2026-11-16 — 0.1.6 / versionCode 7

- 执行来源：`0abde54`、`fa234c3`，详见 `README.md` 与 `docs/GROKBOT_HANDOFF_2026-11-16.md`
- 功能名称：普通录制暂停/继续，长按 2 秒停止，横竖屏控制区与仪表布局调整
- 修改内容：暂停只跳过普通 `samples.csv` 追加，不关闭会话；停止按钮须持续按住 2 秒，提前松手取消；竖屏开始/暂停占左半区，停止与 GNSS 平分右半区；横屏窄栏开始/暂停整行，下方停止与 GNSS 并排。
- 涉及文件：`MainActivity.kt`、`CaptureService.kt`、`Dashboard.kt`、`GnssSourceSwitch.kt`
- 验证结果：当时 assembleDebug、现有单元测试、lintDebug 通过；已覆盖安装到 S23 Ultra（SM-S9180）并保留数据。长按手感与横竖屏最终视觉仍待用户实机确认。
- 兼容性影响：`RecordingStateMachine` 未新增暂停态，远程不会单独报告暂停。

## 2026-11-13 — 0.1.5 / versionCode 6

- 执行来源：`1f0c014`，详见 `README.md`、`docs/md3-ui-delivery-2026-11-12.md`
- 功能名称：Material 3 界面统一与可靠性
- 修改内容：官方稳定版 Material 3 1.4.0；录制有界写入队列；USB 连接隔离旧读取任务；远程控制帧与采样帧分队列；回放按测量时间排序，不改写原始 CSV。
- 验证结果：以该版发布说明为准。不代表室外实车验收通过。
- 兼容性影响：原始采样、坐标约定与成绩输入口径保持。

## 2026-11-11 — 0.1.4 / versionCode 5

- 执行来源：`a182a95` 及此前 `1108392`、`18cf698`、`47e15ce`、`781b324`、`3960684`、`5b5e992` 等，详见 `README.md`、`docs/vehicle-attitude-delivery.md`
- 功能名称：外接 UM982、历元合并、连续计分、回放归零、实验姿态估算、GNSS 节奏刷新
- 修改内容：主界面切换手机 GNSS / 外接 UM982；NMEA 同一历元一次定位；横屏半开改回一列四个；计分默认连续，新录制清空成绩表；回放通道与安装归零；实验性 `estimate.*` 姿态管线；CH344Q 全口监听与 CH340 直连。
- 验证结果：当时记录 143 项单元测试及构建、Lint 通过；Note20 Ultra 有安装与界面验证。合成测试与手机界面验证不能替代室外实车验收。GNSS 定量补偿未启用。
- 兼容性影响：远程新增 `estimate.attitude/status`，不替换既有 `vehicle.attitude`；Windows 显示未实机验收。应用不发送 UM982 配置。

## 2026-11-10 — 0.1.3 / versionCode 4

- 执行来源：`a8de9f2`、`3a92dfb`，详见 `README.md`、`docs/GROKBOT_HANDOFF_2026-11-10_SMART_LAN.md`
- 功能名称：Smart LAN 发现与直连
- 修改内容：Android 作为 WebSocket 服务端，局域网发布发现信息；支持无 token 的 `device.hello`（当前单人使用模式）；一键复制 `cmts://` 连接串。
- 验证结果：以当时交接与 README 为准。订阅状态不代表已验证传输质量。
- 兼容性影响：协议版本仍校验；公网和多设备并行采集尚未实现。

## 2026-11-06 — 0.1.2 / versionCode 3

- 执行来源：`001e497`，详见 `README.md`、`docs/GROKBOT_HANDOFF_2026-11-06_RELEASE.md`
- 功能名称：实时预览、姿态归零/坡度、回放曲线与离线计分、KML 速度/海拔
- 验证结果：构建 / 单测 / Lint 见该版 Release；室外实车验收未宣称通过。

## 2026-11-05 — 0.1.1 / versionCode 2

- 执行来源：`373ffa7`，详见 `README.md`
- 功能名称：Performance Test 模块，横竖屏面板分页，高德/Google 底图切换
- 验证结果：性能测试引擎单测与构建已通过；未宣称室外实车验收通过。质量门限为调参建议。

## 2026-11-04 — 0.1.0 初始导入

- 执行来源：`03146b3`，详见 `docs/GROKBOT_HANDOFF_2026-11-04.md`
- 功能名称：Standalone MVP（采集、地图仪表、车辆坐标、VBO/原始导出、基础单测）
