# 扫描控制器模块

## 定位

扫描控制器把一个或多个标准`MANAGED`扫描源汇总成一个标准`SCAN`流。模块只认识流类型和输入UUID，不识别MANAGED由哪个模块提供。

- 模块ID：`scanner`
- 显示名称：`扫描控制器`
- 功能面板：无

## 输入与输出

### 输入

| 端口ID | 类型 | 数量 | 内容 |
| --- | --- | --- | --- |
| `managed` | `MANAGED` | 1到无限 | 各来源的扫描命令和`ManagedState` |

### 输出

| 端口ID | 类型 | 数量 | 内容 |
| --- | --- | --- | --- |
| `scan` | `SCAN` | 1 | 汇总扫描状态和网络列表 |

## 配方

### `scanner.scan`

触发条件：至少一个`MANAGED`输入。

输出：一个`SCAN`流。

完整动作：

1. 周期读取所有MANAGED输入的最新`ManagedState`。
2. `scanning`取任一来源正在扫描。
3. 合并全部`scanResults`。
4. 以`BSSID+frequency`去重，同组保留信号最强的记录。
5. 将汇总状态发布给所有SCAN需求。

## 世界Action

### `scanner.scan`

1. 获取动作开始时仍有效的全部MANAGED输入。
2. 没有输入时返回“扫描控制器没有MANAGED输入”。
3. 按输入顺序执行标准`ManagedCommand.Scan`并等待每个操作结束。
4. 某个输入失败时记录`MANAGED输入序号:原因`，继续扫描后续输入。
5. 全部输入结束后重新汇总状态和结果。
6. 没有失败时返回成功；存在失败时返回所有失败原因的合并文本。

## SCAN流操作

下游调用`ScanFlow.scan()`时执行与世界Action相同的流程，并取得`FlowCommandResult`。下游持续读取`ScanFlow.state`可获得：

- `scanning`：任一上游扫描源是否仍在扫描。
- `results`：当前汇总网络列表。

## 生命周期

- 模块自身不创建无线扫描器，也不管理网卡。
- 输入撤销后，该来源从下一次汇总中消失。
- 输出撤销或模块关闭时关闭发布关系；上游MANAGED资源由其提供模块管理。

