# 跨 Agent 交接

### 0.1.10 Preview · 2026-12-15

- 外接 NMEA 按定位时刻合帧，过滤无效车速和过期航向。
- 里程依据不足时保留原始记录。性能成绩只从封存记录重算，同时保存计算参数和版本。
- versionCode 11。预览附件为调试签名 APK，不含本机高德 Key，高德底图可能不可用。实车定位和成绩仍待验证。

分发构建使用 `-PcmtsPreviewWithoutMapKey`，日常构建沿用本机配置。

更新于 2026-12-14 Asia/Shanghai。

## 管理 #118：外接 USB 失效、重连与录制

- 基于 master 的 3f91ea3。仅使用合成数据，在 USB 模块与 A576 各做一轮台架对照：定位 → 显式 NoFix → 持续 IMU 60.01 秒 → 断开并重连；另测静默（只发 GSV、错误校验、重复 UTC）、无 IMU、1 Hz 与录制暂停。不要覆盖现有录制。
- 保存收发时间、WS seq/valid/值、CSV、metadata.json、导出并重开的 VBO。10 m/s 的 0、1 秒与 5、6 秒两段，中间明确缺测，Android 记录应只累计 20 m，状态 insufficient。核对恢复后的第一有效点、末帧只写盘一次、无旧监听器数据复活和模拟定位误计分。

## 2026-12-14 外接定位恢复与基线时效

- 基于 PR #2 的 `22b5b0f`。在 USB 和 A576 上复验失锁时 UTC 归零后的同日恢复、延迟合帧的基线显示及重复 RMC 的录制完整性。旧 CSV 没有 HPR 相对时间，沿用原保守过期判定。

## 2026-12-14 外接定位候选（未发布）

- 已同步 `master@e34304c`。阅读 `NmeaParser.kt`、`NmeaSample.kt`、`CaptureService.kt` 及 `docs/data-format.md`。WS v1 结构不变。
- 已接入 PR #1 的后台收尾流程。停录时读取选定端口的末帧快照，不消耗实时合帧所需的 HPR。外接录制即使速度为零也保留，缺测标记随停止时的快照写入。
- USB 和 UART2 均需验证 20 Hz 跨午夜、倒车/停车、停发和恢复 HPR、V、q8、仅 RMC、停止并回读、零里程留档及远程标志。未做真机、实车和 Windows 联验。

## 管理 #122：独立候选验收

- 回归时用录制副本改坏表头或在完整达标段后追加半行，确认不生成成绩文件。另查 1.1 旧记录（起步 0.2、终速 0.4 km/h）能在列表和详情查看且不可重算。

- 先跑 assembleDebug / testDebugUnitTest / lintDebug，补齐本地 VBO 样本。测试副本中打开正在写入、异常中断或旧格式的性能历史：详情应解释原因，不能重算。用副本改写参数或速度流，列表不能用新参数标记旧成绩，详情不得显示绿色认证。正常结束后连点重算，取消或返回后重试；不得改写原始 CSV、参数或旧成绩。连续待命不应先发布空闲失败项再删除。
- 用 SealedRecomputeTest 复现 2 Hz 的 0、0、0、2、10 km/h 序列，起步阈值 1.0 km/h，预期前后均为 0.750 s。复核丢星 Watchdog 和手动取消仍为 FAIL。真机确认应用私有目录支持同目录硬链接；失败须保留原件并提示，不能改用覆盖写入。
- 回放定位质量判定已接入 ScoreFiles.kt 的同流摘要读取路径，仍需采集、回放与历史联测。

## 录制保护候选（2026-12-14）

- PR #1 审查修复覆盖末帧 RMC、定位中断后的积分、停止时刻、截断 CSV 和采集线程阻塞。结束录制时先固定停止时刻、补写选中外接源的待处理定位，再交给后台线程排空并校验。收尾完成后发布保存状态。
- 写入器排空成功后，按录制里程证据收尾。未知或相互矛盾的观测保留原始 CSV，可在已正常关闭的记录页导出；意外中断目录保持原有未封存语义，不自动删除或伪造完成。
- 清理前额外检查原始行数与序号，以及定位运动证据。静止证据的首尾允许各 1 s 边界、内部定位间隔最多 1.5 s、定位点相对首点的半径最多 2 m；这些是保护性清理门槛，不用于替代里程，不是 GNSS 规格。宁可保留低频、漂移或无法证明静止的会话。
- 本机 `testDebugUnitTest`、`lintDebug` 和 `assembleDebug` 已通过。单元测试 188 通过、2 跳过，跳过原因为 Windows 符号链接权限和本地 VBO 样本缺失。
- 未运行 Android 真机。后续可用隔离数据对照曾经正常的长按停止、重复停止、轨迹/原始 CSV 导出；禁止用唯一实测文件做删除试验。

## 0.1.9 发布（2026-12-08）

- 版本 `versionName 0.1.9` / `versionCode` 10；标签 `v0.1.9`。
- 相比 0.1.8 的功能更新：① 新增定位源「A576 板载 UART2」（`0ad3957`）；② 修复记录页 VBO 经 SAF 导出时后缀被改成 `.bin`，改为 `CreateDocument("*/*")` 保留 `.vbo`（`78c10a4`）。
- 已更新 `README.md`（当前版本、简介、Features 0.1.9、定位源、导出、Changelog 0.1.9）、`PROJECT_STATE.md`、`docs/agent/CHANGELOG.md`。
- 构建与测试结果见 `docs/agent/CHANGELOG.md` 2026-12-08 条目。
- 待用户复测：真机 / 微信导出 VBO 的后缀是否保持 `.vbo`；本版真机覆盖安装。**未宣称室外实车验收通过**。

## A576 UART2 本地验收版

- 共享任务 `CMTS-20261207-8fecafafd5b7404f`，工作分支 `feature/a576-uart2-local`。用户授权本机验收，管理 #2 与 #3 保持现有看板状态。
- 本机验收 APK 已覆盖安装到 A576，签名与原版本一致。正常定位源菜单可选「A576 板载 UART2」，应用进程持有 `/dev/ttyDC2`，实测配置为 115200 8N1、无流控。
- 本机 `assembleDebug`、`testDebugUnitTest` 和 `lintDebug` 已通过。最终包实测 A576 UART2 → 手机 GNSS → A576 UART2 的文件描述符数量为 1 → 0 → 1，进程连续存活，界面提示手机 GPS provider 缺失。
- 现有解析器校验了实际模拟器记录的 100 组 GGA/RMC。用户后续实测确认模拟器开始驾驶后，A576 的 CMTS Android 能显示行驶轨迹。
- 管理 #4 下一段验证 Android 联网转发、CMTS-Win 接收和同场直接 SIL 对照。后台持续收数另需实机验证。

## 2026-11-17 Android 开发交接

## 最近一次任务目标

将 `feature/records-dashboard-gg` 的记录/行程/仪表/成绩/GG/地图改动合并回 `master`，版本升到 0.1.7 / versionCode 8，更新 README，同步 GitHub 并发布 debug APK。

## 实际完成内容

- 上述功能已合入 `master` 并发布为 0.1.7（标签 `v0.1.7`）。
- 里程与行驶时间：定位速度对时间积分，运动阈值 0.5 km/h；相邻点间隔大于 5 s 不积分。录制时间为墙钟，含停车。停止时写入该条 `metadata.json`；旧文件首次打开时算一次并落盘。行驶里程为 0 时不保存会话，提示「轨迹过短，未记录」。
- 实时行程参数改为仪表顶部一行参考文字。姿态页 GG 图拖影 5 s、±1 g，红色随时间变淡；俯仰/侧倾圆盘等大，并按用户确认的横竖屏布局排列。
- P16 上 `assembleDebug`、`testDebugUnitTest`、`lintDebug` 通过。已覆盖安装到 S23 Ultra（SM-S9180，`R5CW51WPC6B`），保留应用数据。

## 尚未完成的部分

- 未做实机操作或室外实车验收，不要把安装成功写成已验收。
- 用户另有界面改动需求时尚未开始。
- 高德轨迹锯齿仍按已知问题保留，优先级低。

## 关键代码位置

- 工程根：本地目录 `CMTS-Android`，分支 `master`
- 行程算法与缓存：`TripMetrics.kt`、`SessionCatalog.kt`、`CaptureService.kt`
- 记录列表与打开文件：`RecordsScreen.kt`、`Kml.kt`、`MainActivity.kt`
- 仪表与 GG 图：`Dashboard.kt`、`GgPlot.kt`
- 成绩累计与强调：`performance/RunCycle.kt`、`PerformanceController.kt`、`PerformanceScreen.kt`
- 地图：`MapScreen.kt`（谷歌最大缩放 21）、`AmapScreen.kt`（跟随只更新中心）

## 遗留问题

见 `docs/agent/KNOWN_ISSUES.md`。本轮未关闭既有开放项。功能侧待用户实车确认。

## 后续 Agent 接手注意事项

- 不要把单测通过或覆盖安装写成实车已验收。
- 未经用户明确授权，不得再升版本、打标签或推送。
- 协议 SSOT 在 Windows；本轮未改远程字段。
- RK3588 系统重力方向问题不要用 `wm size` / `wm density` 或刷机处理。

## 推荐的下一步行动

1. 请用户实机确认 0.1.7 功能。
2. 用户另有界面说明时，再改布局。
