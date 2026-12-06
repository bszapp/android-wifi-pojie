# 世界模块最小强类型数据流设计

## 1.设计边界

这份设计只规定模块之间真实需要传递的数据。

世界图管理器只处理：

- 模块和端口。
- 连线的创建与删除。
- 检查两端流类型是否一致。
- 为每条运行时连接维护UUID。
- 验证模块提交的UUID确实属于该模块。
- 按UUID中转标准化状态、命令、事件、结果和包体。

世界图管理器不执行扫描、连接、WPS、漏洞检测、监听录制或信道控制。

网卡管理器内部继续负责：

- 根据接口名查询接口是否存在、网卡模式、phy和驱动能力。
- 定时或按内部需要刷新系统状态。
- 启动和停止rootfs脚本。
- 与managed_connect.py或monitor.py通信。
- 处理FIFO、终端、tcpdump和临时PCAP。

世界连线中不传递FIFO路径、终端ID、Python命令或底层对象引用。

## 2.实际存在的四种流

| 流 | 数据提供方 | 数据使用方 | 实际传递内容 |
|---|---|---|---|
| InterfaceFlow | 网卡接口模块 | 网卡管理器 | 接口名 |
| ManagedFlow | Android网络管理或managed网卡管理器 | 扫描、连接、漏洞检测 | managed状态、命令、任务事件和结果 |
| MonitorFlow | monitor网卡管理器 | 监听模式 | 信道状态、收包控制、信道控制和PCAP包体 |
| ScanFlow | 扫描控制器 | 连接、漏洞检测 | 扫描中状态和网络结果 |

没有业务用途的通用信封、代次、事件序号、回复关联号、射频租约和消费游标不进入协议。

## 3.InterfaceFlow

接口流只携带接口名。

~~~kotlin
data class InterfaceFlow(
    val interfaceName: String, // 网卡管理器用这个名称自行查询系统并建立managed或monitor后端
) : WorldFlow
~~~

实际行为：

1. 接口模块发现wlan0后发布InterfaceFlow。
2. 网卡管理器接入后自行执行系统查询。
3. 网卡管理器自行刷新接口模式和可用状态。
4. 接口消失时，世界图关闭这条流。
5. 网卡模式不通过InterfaceFlow回传，模式只用于网卡管理器决定建立哪种输出流。

InterfaceFlow没有刷新命令。刷新由网卡管理器内部调度。

## 4.ManagedFlow

### 4.1状态

~~~kotlin
data class ManagedState(
    val available: Boolean, // 扫描器、连接和漏洞检测据此拒绝使用当前输入；系统WiFi关闭时直接为false
    val scanning: Boolean, // 扫描页和扫描控制器据此显示当前是否仍在扫描
    val scanResults: List<WorldNetwork>, // 扫描控制器直接收集并合并这些网络结果
    val link: WorldLinkInfo?, // 连接模块显示当前已连接网络、地址和连接状态
    val supportsWps: Boolean, // 连接和漏洞检测据此决定是否允许发送WPS命令
    val supportsLocalMac: Boolean, // 连接和WPS表单据此决定是否允许填写本地MAC
)
~~~

ManagedFlow.state使用StateFlow<ManagedState>。

StateFlow已经提供：

- 向所有订阅者广播最新状态。
- 新订阅者立即得到当前值。
- 扫描开始时scanning为true，扫描结束时为false。
- 扫描结果直接替换scanResults。

因此不需要scanGeneration。下游只使用当前扫描状态和当前结果。

wifiEnabled不进入状态。系统WiFi关闭时，Android提供端发布available为false。

保存网络列表也不进入状态。读取、修改和删除已保存网络继续使用现有网络配置存储接口。

### 4.2命令

~~~kotlin
sealed interface ManagedCommand<out Result> {
    data object Scan : ManagedCommand<Unit>
    // 扫描控制器发送；完成后ManagedState.scanResults已经更新

    data class Connect(
        val request: ManagedConnectRequest, // 连接模块或漏洞检测传入现有连接参数
    ) : ManagedCommand<ManagedResult.Connection>

    data class Disconnect(
        val connectionId: Int?, // 连接模块传入需要断开的连接；为空时断开当前连接
    ) : ManagedCommand<Unit>

    data class Wps(
        val request: ManagedWpsRequest, // 连接模块或漏洞检测传入现有PBC或PIN参数
    ) : ManagedCommand<ManagedResult.Wps>
}
~~~

不包含以下命令：

- ReadState：下游直接观察StateFlow。
- WifiPower：WiFi开关由Android网络管理功能处理。
- StoreCredential：凭据保存由网络配置存储处理。
- Forget：已保存网络删除由网络配置存储处理。
- Refresh：提供端自行刷新状态。
- CancelWps：取消当前ManagedOperation即可。

已保存网络连接仍可使用现有ManagedConnectRequest中的保存网络参数。网络列表的存储与查询不属于ManagedFlow。

### 4.3单次操作

每次命令返回调用者独占的操作对象。

~~~kotlin
interface ManagedOperation<Result> {
    val events: Flow<ManagedEvent> // 只有发起本次命令的模块收到日志和进度
    suspend fun await(): Result // 等待现有执行引擎返回该命令对应的强类型结果
    fun cancel() // 停止本次连接或WPS任务；不会影响其他连线上的操作
}
~~~

操作事件只保留当前执行过程已经实际使用的三类内容。

~~~kotlin
sealed interface ManagedEvent {
    data class Log(
        val timeMillis: Long, // 原有任务日志时间
        val text: String, // 连接脚本或WPS脚本产生的用户日志
    ) : ManagedEvent

    data class ConnectionProgress(
        val value: ManagedConnectionState, // 连接模块和漏洞检测使用的关联、握手和失败阶段
    ) : ManagedEvent

    data class WpsProgress(
        val value: WpsHandshakeProgress, // WPS任务页面使用的握手进度
    ) : ManagedEvent
}
~~~

### 4.4流接口

~~~kotlin
interface ManagedFlow : WorldFlow {
    val upstreamName: String // 只用于UI和日志显示，以及按名称记住安全测试中禁用的输入源
    val state: StateFlow<ManagedState> // 广播当前managed状态，不需要主动读取或刷新
    fun <Result> execute(command: ManagedCommand<Result>): ManagedOperation<Result>
    // 扫描、连接、断开和WPS都从这里进入提供端；返回值只属于调用者
}
~~~

upstreamName由世界管理从该连接的提供端绑定中取得。经过分流器后名称保持不变，提供端仍只知道自己创建了多少条输出流。该名称不参与命令分派、能力判断或模块类型判断。

现有ManagedConnectRequest、ManagedWpsRequest、ManagedResult.Connection和ManagedResult.Wps直接复用，不再增加重复字段。

### 4.5单次操作生命周期

1. execute创建本次操作的事件缓冲并把命令交给提供端执行队列，随后立即返回ManagedOperation。
2. execute返回只表示世界管理已经接管命令，不表示提供端已经开始连接。
3. execute返回前产生的事件保存在本次操作的缓冲中，调用方随后订阅events不会丢失首批日志。
4. ManagedEventSink.userLog按调用顺序转换成ManagedEvent.Log。
5. ManagedEventSink.connectionState按调用顺序转换成ManagedEvent.ConnectionProgress。
6. ManagedEventSink.wpsProgress按调用顺序转换成ManagedEvent.WpsProgress。
7. 提供端确定结果并完成清理后，依次发布最后一条事件、关闭events、完成await。
8. await恢复时不会再产生新事件；需要等待调用方处理完事件时，再等待events收集协程结束。
9. cancel取消排队或正在执行的操作，关闭events，并使await以CancellationException结束。
10. 连接超时、握手超时、密码错误和握手次数超限属于ManagedResult.Connection业务结果。

## 5.MonitorFlow

MonitorFlow只提供监听模块实际使用的能力：

- 读取支持信道和当前信道。
- 开始或暂停接收包体。
- 设置信道和频宽。
- 接收原始PCAP记录。

扫描、跳频、自动频宽选择、录制和解析继续由监听模式模块处理。

### 5.1信道状态

~~~kotlin
data class MonitorChannelSetting(
    val primaryMhz: Int, // 监听模块选择的主信道频率，直接用于设置网卡
    val width: Int, // 监听模块从扫描结果得到的Android ScanResult频宽常量
    val center0Mhz: Int, // 40MHz及以上频宽需要的第一中心频率
    val center1Mhz: Int, // 80加80MHz使用的第二中心频率，其余情况为0
)

data class MonitorState(
    val channels: List<MonitorChannel>, // 修改信道界面显示网卡实际支持的信道
    val channel: MonitorChannelSetting?, // 监听模块显示并恢复网卡管理器已经确认生效的信道
)
~~~

当前网卡模式不放入MonitorState。网卡管理器只有在自行确认接口处于monitor模式时才发布MonitorFlow。接口退出monitor模式时关闭该流，监听模块随即失去输入。

### 5.2包体

~~~kotlin
data class PcapRecord(
    val header: ByteArray, // tcpdump产生的16字节PCAP记录头，录制器原样写入输出文件
    val bytes: ByteArray, // Radiotap头和802.11帧原文，扫描和解析共用这份数据
)
~~~

Kotlin侧使用SharedFlow<PcapRecord>广播包体。广播配置使用挂起式背压，队列满时等待消费者，不静默丢包。

monitor.py仍可把tcpdump结果写入临时PCAP。网卡管理器从PCAP读取完整记录后发布到SharedFlow。临时文件和读取位置都属于网卡管理器内部。

### 5.3单个下游连接

~~~kotlin
interface MonitorInput : AutoCloseable {
    val state: StateFlow<MonitorState> // 当前支持信道和实际生效信道；所有下游观察同一网卡状态
    val packets: Flow<PcapRecord> // 当前下游收到的原始包体广播

    suspend fun setReceiving(enabled: Boolean): FlowCommandResult
    // 监听模块在扫描或录制开始时传true，结束或暂停时传false

    suspend fun setChannel(value: MonitorChannelSetting): FlowCommandResult
    // 监听模块固定信道、跳频或快速扫描时提交完整信道参数

    override fun close()
    // 连线删除或模块关闭时释放这个下游的收包需求
}
~~~

每条最终接入监听模块的连线都有独立MonitorInput。网卡管理器内部对所有输入的setReceiving取逻辑或：

- 任意输入需要收包时启动tcpdump。
- 全部输入暂停或关闭后停止tcpdump。
- 网卡管理器只知道各连接是否需要包体，不知道连接用于扫描、录制或USB协同。

多个下游同时设置信道时，后到且成功执行的命令成为当前信道，MonitorState.channel随后广播实际结果。当前功能没有并行信道所有权规则，因此不增加租约结构。

### 5.4命令结果和流接口

~~~kotlin
data class FlowCommandResult(
    val success: Boolean, // 发起命令的模块据此结束等待或显示失败
    val message: String?, // 失败时显示给本次调用者；成功时为空
)

interface MonitorFlow : WorldFlow {
    fun open(): MonitorInput
    // 世界连线最终接入监听模块时创建独立输入，用于记录该下游的收包开关
}
~~~

频率设置失败只返回给调用setChannel的监听操作，不写入监听模块的长期错误状态，也不传播给其他下游。

## 6.ScanFlow

扫描流只广播扫描控制器已经合并好的结果。

~~~kotlin
data class ScanState(
    val scanning: Boolean, // 连接页和漏洞检测页显示扫描是否正在进行
    val results: List<WorldNetwork>, // 连接和漏洞检测直接使用的当前合并网络列表
)

interface ScanFlow : WorldFlow {
    val state: StateFlow<ScanState> // StateFlow向所有下游广播当前扫描状态和结果

    suspend fun scan(): FlowCommandResult
    // 扫描页、连接页或漏洞检测页请求扫描控制器调用其所有ManagedFlow输入
}
~~~

不需要扫描代次。新结果直接替换ScanState.results，所有下游同时收到同一个最新状态。

## 7.世界管理如何按UUID中转数据

### 7.1模块可见接口

~~~kotlin
sealed interface WorldFlow // InterfaceFlow、ManagedFlow、MonitorFlow和ScanFlow的共同标记

interface WorldFlowManager {
    fun inputUuids(moduleId: Long, type: FlowType): List<String>
    fun outputUuids(moduleId: Long, type: FlowType): List<String>
    fun interfaceFlow(moduleId: Long, connectionUuid: String): InterfaceFlow
    fun managedFlow(moduleId: Long, connectionUuid: String): ManagedFlow
    fun monitorFlow(moduleId: Long, connectionUuid: String): MonitorFlow
    fun scanFlow(moduleId: Long, connectionUuid: String): ScanFlow
}
~~~

每个模块只保存自己从世界管理取得的连接UUID：

~~~kotlin
val inputs: List<String>
~~~

模块提交UUID时，世界管理必须同时验证调用模块ID、连接方向和FlowType。模块不能用其他模块的UUID读写数据。

世界管理内部可以解析UUID对应的提供端，但这个解析结果不会返回给模块。模块只能得到设计中定义的标准流接口和标准化数据。

### 7.2建立连线

1. 世界图根据模块ID和端口ID找到输出端口与输入端口。
2. 检查两个端口的FlowType相同。
3. 为运行时连接确定UUID并保存图关系。
4. 上游只向世界管理注册本模块对应FlowType的标准提供端。
5. 下游从世界管理取得自己的连接UUID列表。
6. 下游用模块ID和UUID读取标准状态或发送标准命令。
7. 世界管理验证UUID后在内部中转，不向任一模块暴露另一端模块ID、类型或对象引用。
8. 删除连线时，世界管理关闭该UUID对应的操作、订阅和MonitorInput。

世界图知道连线两端是谁，用于界面和生命周期。业务模块只得到UUID，所以不能根据另一端模块类型分支执行。

## 8.分流器

分流器不复制业务字段，也不解析命令。

- InterfaceFlow、ManagedFlow和ScanFlow由世界管理把不同下游UUID中转到同一标准提供端。
- StateFlow负责向所有最终订阅者广播状态。
- 每次Managed命令返回独立ManagedOperation，不同下游的事件和结果不会混合。
- MonitorFlow由每个最终下游UUID调用open取得自己的MonitorInput。
- 删除某个下游只关闭它自己的输入，不关闭其他下游。

因此分流器无需知道SSID、WPS、信道、PCAP或任务类型。

## 9.各模块实际使用方式

| 模块 | 输入 | 输出 | 实际行为 |
|---|---|---|---|
| 网卡接口 | 无 | InterfaceFlow | 只发布接口名 |
| Android网络管理 | 无 | ManagedFlow | WiFi可用时发布状态并执行managed命令 |
| 网卡管理器 | InterfaceFlow | ManagedFlow或MonitorFlow | 根据接口名自行查询系统并建立对应后端 |
| 分流器 | 任意一种流 | 同一种流 | 复用上游流对象 |
| 扫描控制器 | 一个或多个ManagedFlow | ScanFlow | 调用Scan并合并各输入的scanResults |
| 网络连接 | ScanFlow和零个或多个ManagedFlow | 无 | 显示网络并在选定managed输入上执行连接或WPS |
| 漏洞检测 | ScanFlow和零个或多个ManagedFlow | 无 | 在选定managed输入上执行现有密码或PIN任务 |
| 监听模式 | 一个或多个MonitorFlow | 无 | 控制收包和信道，处理扫描、跳频、录制及解析 |

## 10.世界数据流之外的功能

以下功能保留现有实现，但不进入模块连线协议：

- 已保存网络的读取、保存、修改和删除。
- Android系统WiFi开关。
- 任务历史、任务日志和任务停止按钮。
- 抓包导出、通信详情分页和解析数据库。
- 网卡管理器内部的FIFO、终端、Python脚本和临时PCAP。
- 界面向目标模块发送的操作。

界面操作由目标模块自己的控制器处理。目标模块需要使用上游时，从自己的inputs取得强类型流。世界图管理器不再把界面操作翻译成对其他模块的直接调用。

## 11.需要删除的现有耦合

重构完成后删除这些跨模块入口：

- WorldRouter.captureInputs
- WorldRouter.connectionInputs
- WorldRouter.auditInputs
- WorldRouter.scannerInputs
- WorldMonitorConnections
- 消费模块对WorldManagedConnections的直接调用
- WorldCapturePool.monitorCommand
- WorldRuntime中把监听、连接、扫描和漏洞操作直接分派到其他模块的功能分支

网卡管理器后端可以继续复用WorldSupplicantPool、ManagedCardSession和WorldMonitorSource的具体执行代码，但只通过ManagedFlow或MonitorFlow向外暴露。

## 12.功能保持范围

这次重构只改变模块之间如何取得状态、发送命令和接收数据。

以下执行行为保持：

- Android扫描与rootfs扫描。
- 普通连接、保存网络连接、替换连接和连通性测试。
- WPS PBC、WPS PIN、停止、配置修改后重启和日志。
- 漏洞检测的密码任务、PIN任务、暂停、停止和结果保存。
- monitor扫描、跳频、自动频宽、开始录制和暂停录制。
- PCAP录制、清理、导出、接入点解析、源抓包解析和通信详情。
