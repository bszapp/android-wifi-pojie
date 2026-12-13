# 网络连接模块

## 定位

网络连接模块消费标准`SCAN`和`MANAGED`输入，提供网络列表、连接、断开、WPS和系统WiFi开关。模块只读取系统已保存配置，用于展示及发起已保存配置连接，不提供配置写入、修改或删除操作。

- 模块ID：`connection`
- 显示名称：`网络连接`
- 功能面板：有
- 世界输出：无

## 输入

模块只有一个复合输入端口。

| 端口ID | 类型 | 配方中的数量 | 用途 |
| --- | --- | --- | --- |
| `inputs` | `SCAN` | 1 | 网络列表和触发扫描 |
| `inputs` | `MANAGED` | 连接配方中1到无限 | 连接、断开和WPS控制 |

MANAGED来源展示名取自标准流的`upstreamName`，可用性和能力取自`ManagedState`。

## 配方

### `connection.display`

触发条件：一个`SCAN`输入，MANAGED输入数量不满足连接配方。

完整动作：

1. 读取SCAN状态并显示去重后的网络列表。
2. 触发SCAN输入扫描，单个扫描源失败通过请求结果返回并显示。
3. 查看网络详情和扫描信息。
4. 连接、断开和WPS入口保持禁用，因为没有可用MANAGED控制源。

### `connection.connect`

触发条件：一个`SCAN`输入，以及至少一个`MANAGED`输入。

包含展示配方的全部动作，并增加以下完整行为。

#### 连接新网络

1. 用户选择一个当前`available=true`的MANAGED输入。
2. 校验本机MAC为有效单播地址。
3. 建立模块内部连接任务，保证本模块同一时刻只有一个活动任务。
4. 将连接方式、SSID、密码、本机MAC、设备名、总超时、握手超时、握手次数和密码错误条件转换为标准`ManagedConnectRequest`。
5. 调用`ManagedCommand.Connect`，持续收集详细日志和连接阶段。
6. 按`SUCCESS`、`FAILED`、`TIMEOUT`、`REJECTED`或`ERROR`结束任务。
7. 连接模块发送`retainConfiguration=false`。新网络正式连接可保留当前连接会话，不创建长期系统配置；已保存网络只读取并使用原配置。

#### 测试连通性

执行新网络连接，但设置`retainConnection=false`和`retainConfiguration=false`。成功或失败后释放临时连接与配置。

#### 使用已保存配置连接

按系统`networkId`读取已有SSID和凭据，使用`ManagedConnectionMode.SAVED`执行连接。Android系统后端使用`networkId`，其他MANAGED后端使用同一标准请求中的已解析SSID和凭据。

#### 断开

可指定MANAGED输入UUID，也可按SSID选择当前连接源。先取消该输入上的活动连接任务，再执行`ManagedCommand.Disconnect`。

#### WPS-PIN

1. 要求SCAN和MANAGED输入仍有效，MANAGED声明支持WPS。
2. 校验SSID为1到32字节，PIN为4位或8位数字，本机MAC为有效单播地址。
3. 从SCAN结果选择同SSID、带WPS广播且信号最强的BSSID。
4. 执行标准`ManagedCommand.Wps(PIN)`。
5. 将WPS日志和握手进度写入任务。
6. 获取网络后可保存到Android系统配置。

#### WPS-PBC

1. 建立PBC任务并执行标准WPS命令。
2. 可持续捕获多次结果。
3. 可自动保存捕获到的网络。
4. 可选择使用不完整协议。
5. 可排除已经捕获过的设备MAC。
6. 修改协议完整性或重复设备设置时取消当前单次操作，并使用新设置重建下一次PBC尝试。

## 世界Action

| Action | 参数 | 行为 |
| --- | --- | --- |
| `connection.scan` | 无 | 触发所有SCAN输入并汇总失败 |
| `connection.connect` | `argument=SSID`，`value=密码` | 启动新网络连接任务 |
| `connection.connectSaved` | `argument=networkId` | 启动已保存配置连接任务 |
| `connection.test` | `argument=SSID`，`value=密码` | 启动临时测试连接 |
| `connection.disconnect` | `argument=SSID`，`value=可选输入UUID` | 断开匹配连接 |
| `connection.wpsPin` | 需完整请求 | 普通Action入口拒绝简化参数 |
| `connection.wpsPbc` | 需完整请求 | 普通Action入口拒绝简化参数 |
| `connection.wpsCancel` | 无 | 停止当前WPS任务 |
| `connection.wpsCaptureContinuous` | `value=布尔值` | 更新PBC持续捕获 |
| `connection.wpsAutoSave` | `value=布尔值` | 更新PBC自动保存 |
| `connection.wpsIncompleteProtocol` | `value=布尔值` | 更新PBC协议完整性设置 |
| `connection.wpsIgnoreRepeated` | `value=布尔值` | 更新PBC重复设备过滤 |

连接和WPS的完整启动参数通过模块内部请求传递。

## 模块内部请求

- `WorldConnectionStart`：启动连接、测试或已保存配置连接。
- `WorldWpsStart`：启动WPS-PIN或WPS-PBC。
- `ConnectionReadTasks`、`ConnectionReadTask`、`ConnectionStopTask`：读取和停止模块任务。
- `ConnectionReadScan`：读取合并后的SCAN状态。
- `ConnectionReadManagedInputs`：读取输入UUID、名称、可用性、当前连接和能力。
- `ConnectionReadSavedNetworks`：读取Android已保存网络。
- `ConnectionReadSystemWifi`、`ConnectionSetSystemWifi`：读取或设置系统WiFi开关。
- `ConnectionRequestScan`：触发扫描并返回可直接显示的错误文本。

## 任务与生命周期

- 连接任务和WPS任务使用独立槽位，但模块启动新任务前检查当前模块是否已有活动任务。
- 任务日志和阶段保存在模块自己的任务存储中。
- MANAGED输入撤销时停止使用该输入的连接任务。
- 用户停止任务时取消标准MANAGED操作并中断任务线程。
- 模块移除或服务关闭时停止全部活动连接和WPS操作。

