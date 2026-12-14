# 数据格式 v1

## 外接缺测事件（管理 #118，候选）

- CSV 新增独立事件源 `gnss.gap`，保留原表头。样本时间为断点的单调时刻，`utc_ms` 和唯一的 v1 留空；quality 用来源和原因表示，例如 `um982_usb;timeout`、`um982_usb;disconnect`、`um982_usb;no_fix`、`um982_usb;pause`。它不是 `phone.gps`，不代表速度为零。缺口后第一有效定位只建立新起点，第二点起才能积分。
- 单独的性能测试速度文件保存一行 invalid 且无速度、无 UTC、`rawReference=gnss.gap` 的事件。perf-engine-1.2.0 遇此事件重置待发连续性，运行中或等待确认终点时以 SAMPLE_GAP 判无效；同一规则用于封存回放。普通录制的暂停事件只约束该文件重算。
- 遇到上述断点、无 UTC 或缺速度的定位时，Android 导出 VBO 追加已有 Win 通道 `CMTS_remote_distance`（1=同段，2=新段首个可导出且有速度的定位，3=速度缺测）。Win 按相邻有效速度梯形积分、断点不积分，而非位置差补算。无 UTC 不生成新时标，断点自身不生成 VBO 行；故只在文件末尾发生的断开须查 CSV。连续且 UTC 和速度齐全的导出不追加该列。

2026-11-04 扩展：`phone.rotation_vector` 保存 Android TYPE_ROTATION_VECTOR 原始值
（四元数向量 x/y/z、标量 w、方位误差 rad；按硬件实际提供列数保存）。
`phone.attitude` 保存从旋转矩阵派生的俯仰 X、横滚 Y、方位 −Z、方位估计误差，单位均为度。
采用 Android getOrientation 定义和设备自然坐标，方位参考磁北，未经车体标定；quality 保留精度级别，时间戳沿用原始旋转矢量时间。

## 外接定位候选（2026-12-14）

- CSV 列数不变。USB/A576 的 `phone.gps`：v1/v2 为位置，v4 为有效 RMC 速度（m/s），v5 只用移动时有效的 RMC 航迹角（度）。无值留空；WS v1 的 `speedKph/headingDeg` 和对应 valid 标志、VBO 的 `velocity/heading` 使用这些运动量，VBO 缺值写 NaN。
- quality 首段保留接收源和 GGA 质量码，分号后含 `pos`、UTC 日内纳秒 `tod_ns`、`rmc`、`speed`、`course`、`hpr_deg`、`hpr_q`、`hpr_age_ns`；`-` 表示不可用。HPR 为主到从天线的基线方位，非必然等于车头方向。仅匹配同一 UTC、有效解、合帧时接收年龄不超过 250 ms 的 HPR，倒车也不以此代替航迹角。
- `hpr_age_ns` 是合帧时的年龄。可选的 `hpr_offset_ns` 是 HPR 接收时刻减去定位首句接收时刻的有符号纳秒差。显示和回放从样本时间加该偏移量起算 250 ms，旧记录缺少该字段时沿用原保守判定。
- UTC 小数按整数合帧。V 不推进可信日期；仅当与已知日相符时其日期可用于 GGA。无绝对 UTC 仍保留 CSV，不补造 VBO 定时行。两句均无 UTC 时仅限首句后 25 ms 内补配；完整配对等 HPR 至首句后约 25 ms，缺配对句约 250 ms。不同 UTC 先结束前一历元。
- VBO 每个导出的 IMU 通道缓存最近 256 个样本，取 GPS 首句之前（含相等）200 ms 内最近的测量。主机收数时间不是接收机硬件同步时刻。
- GGA 质量码 8 为模拟，不能与 HPR 的 QF=8 混同。缺 GGA 的 RMC 位置、速度仍录制和转发，模拟状态未知，VBO 的 `Mock_or_Simulated` 为 NaN，Android 不据此认定实测成绩。外部会话缺测或有效速度样本不足时 metadata 可见 `nmeaMotionIncomplete=true`。本候选不再用零里程清理外部会话。
- 字段参考：[Unicore N4 R1.14 英文手册，表 7-4、7-18、7-38](https://en.unicorecomm.com/uploads/file/Unicore%20Reference%20Commands%20Manual%20For%20N4%20High%20Precision%20Products_V2_EN_R1.14.pdf)。

## VBO 导入/导出

从“记录与文件”导出已关闭的会话。VBO 使用 UTC HHmmss.SSS、Elapsed_time 秒、
velocity km/h、lat 北正角分、long 西正角分（东经为负）、height 米。
每条有效 GNSS 回调生成一行；Vehicle_Acc_X/Y/Z 为含重力 m/s²，Vehicle_Gyro_X/Y/Z 为 deg/s，
Vehicle_Roll/Pitch/Yaw 为度（车辆坐标：X前/Y左/Z上；右手：正横滚=左侧抬起，正俯仰=车头向下，正偏航=自磁北向左，约±180°）。
车辆通道取不晚于 GNSS 样本且不超过 200ms 的最新 vehicle.* 值；缺失/过旧写 NaN，不填零。
老会话无 vehicle.* 时车辆通道为 NaN。保留单调时间、UTC、定位精度及模拟标志扩展列。
没有 GNSS 的会话不会生成 VBO，仍能导出原始 ZIP。高频 IMU、原始质量信息和元数据以 ZIP 为完整记录。

导入按 [column names] 映射通道，显示标准 VBO 轨迹及逐样本原始通道。
当前上限 200000 行；不支持 GSpot 错位/deg*1e7 非标准坐标布局自动校正。
已用三个用户样例的前 100 行验证标准布局。VBOX Test Suite 对 NaN 和扩展通道的兼容性仍需实测，
不能把本应用回读成功视为第三方软件验收。

每个 UUID 会话目录包含 metadata.json、samples.csv；正常关闭后生成 closed.marker。metadata 中 incomplete 表示初始状态；是否关闭以 marker 为准，不代表所有传感器成功或数据完整。

CSV：sequence 为会话递增序号；source 为 phone.gps / phone.accel / phone.gyro / phone.rotation_vector / phone.attitude / vehicle.accel / vehicle.gyro / vehicle.attitude；sample_elapsed_ns 是 Android 原始单调时钟纳秒；callback_elapsed_ns 是写入入口时单调时钟；utc_ms 仅 GNSS 提供，为 Location.time 的 Unix 毫秒，未宣称 GPS 周秒或 PPS；quality 是系统报告状态或 MOCK。空值表示不可用，不以零填充。

GPS v1..v7：WGS84 纬度 °、经度 °、Location 高度 m、速度 m/s、航向 °、水平精度 m、垂直精度 m。IMU：phone.accel/gyro 为设备自然坐标；另有 vehicle.accel/gyro/attitude（安装约定：屏幕朝上、顶部朝车头；X前/Y左/Z上）。加速度含重力；CSV 角速度为 rad/s，VBO 为 deg/s。可变列数。固定轴映射不是安装标定，原始 phone.* 仍保留。

显示 Hz 为相邻同源原始时间戳间隔的倒数，并非配置频率或硬件能力保证。UTC 不可用于跨传感器精密同步。原始字节、时间转换误差、设备唯一标识与丢样字段仍待扩展。

## 安装归零与线加速度（显示）

Dashboard 加速度始终显示**去重力线加速度**（车辆坐标）：用 `phone.rotation_vector` 估重力方向并从 `vehicle.accel` 扣除；无旋转矢量时回退用 `vehicle.attitude` 的横滚/俯仰估重力。静止时约 0，转动手机后重力估计会跟随，避免「含重力偏置相减、一转就怪」。

「归零」只对**姿态角 / 陀螺**记安装零点（欧拉角/角速率偏置）；「复位」清除。加速度不再用归零偏置。`samples.csv` 的 `phone.*` / `vehicle.*` 仍写含重力原始加速度；metadata 的 `mountZero*` 记录姿态/陀螺偏置（若已归零）。
