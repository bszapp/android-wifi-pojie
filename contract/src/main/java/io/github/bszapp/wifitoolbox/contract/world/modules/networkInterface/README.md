# 网卡接口模块

## 定位

网卡接口模块表示一个真实无线接口，并向世界输出接口名称。模块负责接口的创建、删除和类型切换，也提供界面发起长时间网卡模式命令的模块内部请求。

- 模块ID：`networkInterface`
- 显示名称：`网卡接口`
- 外部模块：是
- 功能面板：无独立页面
- 模块名称：真实接口名，例如`wlan0`

## 输入与输出

### 输入

无世界输入端口。

### 输出

| 端口ID | 类型 | 数量 | 内容 |
| --- | --- | --- | --- |
| `interface` | `INTERFACE` | 1 | 仅包含真实接口名称的`InterfaceFlow` |

输出不携带接口模式、驱动状态或能力。消费方依据接口名称自行查询。

## 配方

### `networkInterface.radio`

触发条件：模块对应的真实接口存在。

输出：一个`INTERFACE`流。

完整动作：

1. 模块刷新时将`InterfaceFlow(interfaceName)`供给全部有效下游需求。
2. 模块运行状态为`WORKING`，输出名称为接口名。
3. 接口被删除后，硬件发现流程移除外部模块，输出随模块关闭而撤销。

## 世界Action

### `networkInterface.create`

- `argument`：新接口名称。
- `value`：`managed`或`monitor`。
- 动作：执行`iw dev <当前接口> interface add <新接口> type <类型>`。
- 校验：当前接口和新接口名称只能包含字母、数字、下划线、点和连字符，长度为1到15。
- 结束：等待终端退出，最长15秒；退出码非0时失败。无论成功或失败都会立即重新发现硬件。

### `networkInterface.delete`

- 参数为空。
- 动作：执行`iw dev <当前接口> del`。
- 删除外部模块时也调用同一行为。
- 结束后重新发现硬件。

### `networkInterface.mode`

- `value`：`managed`或`monitor`。
- 动作：执行`iw dev <当前接口> set type <类型>`。
- 结束后重新发现硬件。

上述动作的终端输出写入模块任务号0的日志。

## 模块内部请求

这些请求由界面直接发给本模块，不进入世界流。

### `NetworkInterfaceReadModeState`

返回当前长时间模式命令。没有命令运行时`operation=null`。

### `NetworkInterfaceEnterMonitorCommand`

接收完整命令字符串并在容器终端执行：

1. 拒绝空命令和并发模式命令。
2. 创建新的操作ID和容器终端。
3. 状态更新为目标`MONITOR`、`running=true`。
4. 写入命令并在末尾追加`exit`。
5. 终端结束后保留最后操作ID和目标，将`running`改为`false`。
6. 启动失败或非0退出码通过模块错误回报。

### `NetworkInterfaceRestoreManaged`

执行模块内置恢复命令，完成以下操作：

- 停止可能占用无线设备的系统服务。
- 将相关接口置为down。
- 必要时重置驱动模式并重建`wlan0`。
- 将`wlan0`设为managed并置为up。
- 重启系统WiFi相关服务并启用WiFi。

状态目标为`MANAGED`，生命周期与进入monitor命令相同。

### `NetworkInterfaceInterruptMode`

传入操作ID。ID匹配当前运行命令时停止对应终端；过期或未知ID不执行额外操作。

## 生命周期

- 普通接口Action使用短生命周期终端，命令结束即释放。
- 模式命令同一时刻最多运行一个。
- 模块关闭时停止并等待仍在运行的模式命令，然后撤销`INTERFACE`输出。

