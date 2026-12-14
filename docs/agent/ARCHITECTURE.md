# 架构与接口约定

### 外接定位失效与恢复（管理 #118）

- USB 每次获取独立监听器，读线程在投递 Handler 前记录单调时钟，已退役的连接不得更新新连接。只接受有效新历元续期；IMU、GSV、重复句和接收机 UTC 不刷新租期。2.5 秒为最低 1 Hz、容一次漏报和约 0.5 秒抖动的策略值，不是硬件测量结论。A576 原生计时器仍独立运行。
- 失效时保留历史轨迹并提示末点年龄，清除最新 GNSS、卫星及频率缓存。按一次有效到无效的变化通知远端与性能测试；未配齐的末历元只写录制，不在断开后重新发布。新定位从新段开始。录制暂停仅影响文件和计程边界，不暂停独立实时流和性能测试。
- WebSocket v0.1（信封 v=1）保持原结构。正常采样仍由 IMU 驱动；无新 IMU 时约 100 ms 后可用真实 GNSS 时刻兜底，遵守订阅限频。同批读到失锁和恢复时按 WS seq 区分事件，而非比较时间戳；最后一帧 IMU 在合帧途中先到时，随后兜底的 GPS 时间可能更早，保留真实值。失效边界不等下帧、不受普通节流抑制，独立发送一帧 stream.sample：measureTimeMs 为状态变化的主机时刻，位置、速度、航向和 IMU 为空，对应 valid 全 false；下一帧有新 IMU 时可恢复 valid.imu。该帧不是接收机定位，不插值、不重发旧惯性值。每个订阅端原有 8 帧 FIFO 不扩容，拥塞时先丢普通帧，不把缺测边界插队到旧有效帧之前；只剩失效帧时才可淘汰最早边界。当前 Win 已识别，无需更改解析器。

本文涵盖 0.1.8 和 A576 UART2 本地验收分支的定位输入。

### 外部定位候选（2026-12-14）

USB 和 A576 共用 `NmeaFixAssembler`；只在选定串口处理互补语句。首句 GGA/RMC 到达的单调时钟用于样本，写入回调时间独立。切换端口不借用旧端口待处理数据，录制开始和暂停切换前排出待处理输入。停录时只读取当前历元快照，保留实时合帧状态。显式 NoFix 撤销缓存、打断计程。字段见 [数据格式](../data-format.md)。

## 核心模块及职责

| 模块 | 主要文件 | 职责 |
|------|----------|------|
| 界面入口与浮动面板 | `MainActivity.kt` | Compose 主界面、横竖屏 Peek/半开/全屏、录制按钮与长按停止、定位源切换入口 |
| 采集服务 | `CaptureService.kt` | 前台服务。在 HandlerThread 采集样本并交给写入器，后台 I/O 线程处理停录，主线程更新 `Live` |
| 样本模型 | `Model.kt` | 统一 `Sample` 等数据结构；仍保留 `SensorDataSource` 扩展契约 |
| 定位源 | `GnssSource.kt`、`NmeaParser.kt` | 手机 GNSS、外接 USB GNSS 或 A576 板载 UART2。`NmeaFixAssembler` 同一 UTC 历元最多输出一次定位 |
| USB 串口 | `UsbSerialHub.kt`、`UsbSerialPorts.kt`、`UsbDebugActivity.kt` | CH344Q / CH340 共享会话；调试页与后台定位共用连接，应用不发送模块配置命令 |
| 板载 UART2 | `A576UartReader.kt` | 识别本机已核实的 `/dev/ttyS2` → `/dev/ttyDC2`，使用固件 `stty` 配置 115200 8N1、无流控，后台线程轮询输入 |
| 地图 | `MapScreen.kt`、`AmapScreen.kt`、`MapMath.kt`、`TrackRendering.kt` | Google 卫星瓦片按 WGS84 自绘；高德 SDK 仅作显示，用 `CoordinateConverter` 转 GCJ-02 |
| 仪表与性能 | `Dashboard.kt`、`GgPlot.kt`、性能测试引擎 | 实时仪表（含录制/行驶时间与里程）、GG 图、连续计分、成绩表 |
| 姿态 | `Attitude.kt`、`VehicleAttitudeEstimator.kt`、`AttitudePipeline.kt`、`AttitudeRecompute.kt` | 原系统旋转矢量姿态保留；实验估算并行输出 `estimate.*` |
| 记录与导出 | `RecordsScreen.kt`、`SessionCatalog.kt`、`TripMetrics.kt`、`Vbo.kt`、`Kml.kt`、`SessionCsvWriter.kt` | 会话列表（显示名、时长、里程缓存）、回放、打开/导出 VBO/KML/CSV |
| 回放 | `Replay.kt` 及 `Replay*.kt` | 与 Live 隔离；可应用会话保存的安装归零 |
| 远程 | `remote/RemoteWsServer.kt`、`RemoteProtocol.kt`、`RemoteSamplePayload.kt`、`RemoteDiscovery.kt` | 局域网 WebSocket 服务端与发现 |
| 录制状态 | `RecordingState.kt` | 本端录制状态机；暂停目前不是独立协议状态 |

采集 HandlerThread 顺序处理传感器和定位回调。`SessionCsvWriter` 在独立线程写入原始样本。前台 location 服务由可见 Activity 发起，`onStartCommand` 返回 `START_STICKY`。屏幕旋转不终止服务。WakeLock 在服务销毁时释放，系统强杀仍可能丢失尾部未刷盘数据。

## 性能成绩封存（管理 #122 候选）

- ScoreFiles 与 SessionCsvWriter 共用表头。读取时逐行校验后再筛选 phone.gps，兼容外接 GNSS 的 8 个测量值和手机的 9 个测量值。结构校验无法识别格式合法的数值篡改。

- PerformancePersistence 串行关闭速度流；PerformanceRepository 用相同参数重放每个速度样本及有作用的 Watchdog、取消事件，核对实时终态后才发布 result-v1.json。schema 2 的原版（origin=sealed-attempt）本身即封存凭证。参数包含独立 accelLaunchSpeedKmh；配置、原始 CSV、控制序列和行数分别绑定 SHA-256。控制序列按读取行数而非 GNSS 序号插入，保留重复软复位。
- 重算从原版而非最近派生结果取证。同一输入流解析并计算摘要，发布前复查；同版本须复现相同结果，跨版本须保持输入、控制及终态可复现。派生版本记录 originalAlgorithmVersion（原配置）、originalExecutionVersion（原版执行）、algorithmVersion（本次执行）、原版摘要和原时间、距离、质量。ScoreFiles 写独立临时文件、同步后原子建硬链接，同名冲突重取下一版本；不覆盖旧文件。
- 回放整段录制不冒充实时尝试：另验 closed.marker，读取 samples.csv 并在会话目录以 closed-session 标记另存。该入口只计算录制速度序列，不推断实时的手动取消或 Watchdog。仅浏览历史不做全量重放，摘要不是防伪签名。

## 模块依赖关系

A576 输入由 `CaptureService` 获取和释放。串口字节进入 `NmeaLineBuffer` 和 `NmeaFixAssembler`，解出的定位采用现有 `phone.gps` 样本通道，记录来源为 `a576_uart2`。GGA 质量码 8 的板载输入在界面显示为模拟定位。切换手机定位时，服务先核实系统提供 GPS provider。

`MainActivity` / Dashboard 观察进程内 `Live` 状态，不直接写原始传感器。`CaptureService` 是采集、写盘、对外接 GNSS 与远程样本的中心。远程和性能测试从采集侧取数，不另开一套定位源。Windows 客户端不在本仓库，只通过局域网协议与导出文件交互。

正常停止时，`CaptureService` 固定停止时刻，将选中外接源的待处理 NMEA 定位按接收时刻写入会话，并计算里程快照。后台 I/O 线程排空 `SessionCsvWriter`，由 `RecordingFinalization` 校验静止会话的 CSV，或写入里程证据与关闭标记。采集线程继续处理其他客户端的回调。目录缓存保留未知里程标识，原始 CSV 的导出与重新打开共用关闭标记。

## 通信协议与数据格式

- 远程 WebSocket 协议 v0.1（`hello` / `subscribe` / `sample` / `record` 等）。协议 SSOT 在 Windows 仓库；本端实现见 `remote/` 与 `docs/REMOTE_WS_V0.1_NOTES.md`。
- 连接串格式：`cmts://IP:8787/cmts/v1?token=…`（端口以实际发布为准）。当前支持无 token 的 `device.hello`，同一局域网可访问的客户端均可连接（单人使用模式）。
- `stream.sample` 推送 `phone.*` / `vehicle.*`；安装归零开启时 `vehicle.*` 按 `mountZero` 变换后再推。实验姿态为附加的 `estimate.attitude` / `estimate.status`，**不得替换**既有 `vehicle.attitude`。
- 录制暂停不会单独出现在远程状态里，`Live.running` 在暂停期间仍为 true。
- 本地会话：`metadata.json` + `samples.csv`，正常关闭后有 `closed.marker`。坐标记录与导出保持 WGS84。CSV / VBO 通道说明见 `docs/data-format.md`。
- VBO：每条有效 GNSS 一行；车辆 IMU 取不超过 200 ms 的最近 `vehicle.*`；无 GNSS 的会话不生成 VBO。

## 关键接口与约定

- 定位源：`GnssSource.PHONE` 或 `GnssSource.EXTERNAL`。外接优先选用 NMEA 口（CH344Q 默认偏好 UART3）；`onLocationChanged` 在外接模式下直接返回，避免两路定位画到同一条轨迹。
- 外接 NMEA：校验和无效的句子不成为定位；GGA quality>0 或 RMC status A 才有位置；同一历元优先用 GGA 的纬经度，RMC 补速度与时间。
- 车辆坐标（ADR-002）：屏幕朝上、顶部朝车头；`vehicle.X = device.Y`，`vehicle.Y = -device.X`，`vehicle.Z = device.Z`。固定轴映射不是安装标定，原始 `phone.*` 仍保留。
- 行程计量：用定位速度对时间积分，不用经纬度折线；运动阈值 0.5 km/h；结果写入 `metadata.json`，列表只读缓存。
- 地图（ADR-003）：Google 卫星 XYZ 瓦片用于自绘底图，不宣称商用授权。自绘最大整数缩放为 21。锁定跟随时只更新中心，不改当前缩放。高德 Key 仅来自被 git 忽略的 `local.properties`。切换底图会重建视图，视角暂不跨地图保留。
- UI（ADR-001）：Jetpack Compose，深色 + 香槟金 `#D4AF37`。

## 重要设计决策

- 不把高德显示坐标写回 `TrackPoint`、CSV、VBO 或 KML。
- 不向外接 UM982 发送配置命令；输出频率与语句以模块当前设置为准。
- 实验姿态与成绩/坡度原链路并行，关掉对照即隐藏新结果，不替换原系统姿态。
- 协议与跨端字段变更必须记录兼容性影响，并明确 Windows 是否需要同步适配。

## 跨平台兼容性

- Windows 工程只读参考，不在本仓库修改。
- Android CSV 是显式版本化的采集格式，**尚未验证** Windows 客户端可直接导入。
- 远程新增字段必须保持旧字段含义；Windows 对 `estimate.*` 的显示尚未实机验收。
