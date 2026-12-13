# Android网络管理模块

## 定位

Android网络管理模块把Android系统WiFi能力包装为标准`MANAGED`控制流。模块不依赖其他业务模块，也不提供功能页面。它是外部模块，由运行时根据系统能力创建。

- 模块ID：`androidNetwork`
- 显示名称：`Android网络管理`
- 外部模块：是
- 功能面板：无
- 输出名称：`系统API`

## 输入与输出

### 输入

无世界输入端口。

### 输出

| 端口ID | 类型 | 数量 | 内容 |
| --- | --- | --- | --- |
| `managed` | `MANAGED` | 1 | 系统WiFi状态、扫描、连接和断开控制 |

输出状态为标准`ManagedState`：

- `available`：系统WiFi开启且系统扫描状态可读取。
- `scanning`：Android系统扫描请求仍在运行。
- `scanResults`：Android扫描结果转换后的标准网络列表。
- `link`：当前已完成连接的SSID、BSSID、系统配置ID、MAC和IP。
- `supportsWps=false`：系统API输出不提供WPS操作。
- `supportsLocalMac=false`：系统API输出不接受调用方指定本机MAC。

## 配方

### `androidNetwork.system`

触发条件：模块存在。该配方没有输入要求。

输出：一个`MANAGED`流。

完整动作：

1. 有下游需求时创建Android扫描器，读取WiFi开关、已有扫描结果和当前连接。
2. 没有下游需求时关闭扫描器，释放扫描监听。
3. 周期刷新时向所有有效需求供给同一个标准`MANAGED`流。
4. 查询系统网络接口，并把Android正在使用的接口标记为已接管，防止网卡接口模块重复发现。
5. 模块关闭时撤销输出、关闭扫描器，并在连接功能实际使用过日志分析器后关闭日志分析器。

## MANAGED命令

模块没有独立的世界Action。下游通过`MANAGED`流执行以下标准命令。

### 读取状态

读取当前系统WiFi状态并返回`ManagedState`。系统WiFi关闭时返回`available=false`及空扫描结果。

### 扫描

1. 检查扫描器已经启动并就绪。
2. 已有扫描运行时复用该请求，不重复创建系统扫描。
3. 调用Android扫描接口。
4. 系统接受请求后将`scanning`置为`true`并完成命令受理。
5. 后台读取新的扫描结果；收到结果且扫描至少持续3秒后将`scanning`恢复为`false`。
6. 系统拒绝、WiFi关闭或启动失败时，当前扫描命令返回失败并清理请求状态。该失败属于单次请求结果。

### 新建连接

输入使用标准`ManagedConnectRequest`。模块根据请求选择临时配置或持久配置，监听系统WPA日志并按顺序回传：

- 用户日志`ManagedEvent.Log`。
- 关联、WPA四次握手和成功阶段`ManagedEvent.ConnectionProgress`。
- 最终`ManagedResult.Connection`。

可控制的结束条件包括总超时、握手阶段超时、最大握手次数和密码错误。测试连接会在结束时断开并删除临时配置；正式连接按请求保留连接和配置。

### 使用已保存配置连接

校验`networkId`，请求Android连接指定系统配置，随后使用同一套日志、阶段和结果回传流程。

### 断开

有连接ID时断开指定系统网络；没有连接ID时断开当前WiFi。系统拒绝请求则命令失败。

### WPS

始终返回“当前MANAGED输入不支持WPS”。取消WPS返回`false`。

## 并发与生命周期

- 同一输出的MANAGED操作由公平信号量串行执行。
- `execute()`创建独立操作；事件通过操作事件流回传，最终结果由`await()`取得。
- 取消操作会中止等待中的任务。
- 模块周期同步会重新读取后端状态，因此扫描结束、WiFi开关变化和连接变化会更新到下游。

