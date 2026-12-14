# 本地活动日志与事件点阵图（2026-11-22）

状态：wonder.AG 起有本地活动页，wonder.AK 完成点阵图分诊版，wonder.AL
按状态着色并加入组级异常，wonder.AM 移除节点级 URLTest 标记。实现位于
`app/src/main/java/io/nekohasekai/sfa/activity/`。

## 要回答的问题

用户体感不舒服时，先给出时间点和范围，再决定去查哪份证据：

- 服务何时启动、停止、被系统撤销或恢复失败。
- 网络何时切换、丢失，Tailscale 状态何时翻转。
- 订阅何时检查、是否有更新，节点组何时切换、切换原因和可用节点数。
- 入口拨号何时开始失败、失败类别和数量。
- 手机何时熄屏、进入 doze 或省电模式，用于解释遥测和连接的空档。
- 崩溃、OOM、异常进程退出发生在什么时候，并直接打开对应报告。

它不是健康评分，也不是夜间体检；任意 24 小时窗口都可以回看，默认看最近
24 小时，保留 48 小时。

## 数据模型

`ActivityEvent` 是唯一落盘结构，字段按用途分组：

| 字段 | 含义 |
| --- | --- |
| `id`, `ts`, `lastTs` | 本地自增 id；首次和最近一次时间（合并事件用 `lastTs`） |
| `lane`, `type` | 纵向轨道和事件类型；`ActivityTypes` 的常量是唯一 wire name |
| `subject`, `detail` | 主体和自由说明（节点、订阅、网络、错误类别等） |
| `group`, `from`, `to`, `reason`, `ms` | 组名、切换前后、切换原因、耗时 |
| `available`, `total`, `ok`, `changed` | 组可用节点数、检查结果与是否有更新 |
| `severity` | `INFO` / `WARN` / `ERROR`；合并时取最高 |
| `evidence` | `CRASH` / `OOM` + 报告 id，详情页据此打开报告 |
| `obstacle` | 是否算问题；同时决定是否在时间轴上投射半圆 |
| `count` | 聚合数量；连接错误和合并事件使用 |

`ActivityLane` 的枚举顺序就是图表自上而下的深度，新增轨道只能追加：

`SERVICE`, `NETWORK`, `CONNECTION`, `TAILSCALE`, `POWER`, `TELEMETRY`,
`SUBSCRIPTION`, `GROUP`, `VERSION`, `SYSTEM`。

## 存储与保留

- 文件：`files/activity/events.jsonl`，单文件上限 4 MB，写临时文件后原子替换。
- 保留：48 小时、最多 4,000 条；超限丢最旧的。
- 合并：`TELEMETRY` 和 `CONNECTION` 错误按 5 分钟桶合并；保留最高 severity、
  任一 `obstacle`、`evidence`，`count` 相加。
- 关闭时：不打开文件、不解析内核日志、不写事件；热路径只做一次偏好检查。

## 采集点

| 事件 | 轨道 | 触发 |
| --- | --- | --- |
| `service_start` / `service_stop` | SERVICE | `TelemetryRuntime.attach` / `detachAndFlushAsync` |
| `service_alert` | SERVICE | `BoxService.stopAndAlert` |
| `vpn_revoked` | SERVICE | `BoxService.onRevoke` |
| `service_restore` | SERVICE | `MainActivity` 启动恢复、`BootReceiver` |
| `config_reload` | SERVICE | 服务重载、订阅更新后重载 |
| `network_change` / `network_lost` | NETWORK | `TelemetrySignals` 网络回调 |
| `connection_error` | CONNECTION | 用户流量拨号失败，按 5 分钟桶 + 错误类型聚合；`cause=urltest` 不记 |
| `tailscale_state` | TAILSCALE | 内核日志 `Switching ipn state A -> B` |
| `power_state` | POWER | 电源广播；只在状态变化时落盘 |
| `telemetry_upload` | TELEMETRY | 每次上传尝试（成功或失败）；没有物理上行时不尝试 |
| `profile_update` / `profile_switch` | SUBSCRIPTION | 订阅检查完成、用户切换配置 |
| `group_switch` | GROUP | Groups 流的前后快照差异；测速换节点也画，不是问题点 |
| `group_unavailable` | GROUP | 整组没有可用节点 |
| `app_install` / `app_update` | VERSION | 启动时版本码变化，时间取 PackageManager |
| `crash` / `oom` / `process_exit` | SYSTEM | 报告刷新、`ActivityManager` 退出历史 |

## 什么算异常

- 节点级 URLTest 结果不写入本地活动日志，也不画成问题点。测速拨号失败
  （`cause=urltest`）同样不记。一组里长期有节点不可用是常态，不代表用户
  走的那条路坏了。节点级结果仍由遥测上报。
- URLTest 只有整组没有可用节点才算失败，记一次 `group_unavailable`。
  启动后有 1 分钟宽限，并要求 0 可用状态再持续 1 分钟，避免首次测速尚未
  完成时误报。选中节点自己测速失败、组内仍有可用节点，不记、不画。
- 点阵图不画成功的遥测上传。组节点切换要画，包括 URLTest 换节点；
  它不是问题点，红色只留给整组不可用、用户流量拨号失败和其他异常。
  服务、网络、电源、订阅仍然画。已落盘的旧行保留到过期，由图过滤。
- 用户流量的连接错误按 5 分钟桶和错误类型聚合。没有物理上行网络时不上传
  遥测、不记失败事件。队列留在磁盘，网络恢复后的下一轮再传。
- 单选组（selector）没有测试语义，不参与组级健康判断。

## DNS 缓存失配（2026-11-24）

长时间没有网络、随后网络恢复时，目标 App 可能还在使用离线前的 fake-IP；
核心日志出现 `router: missing fakeip record`，连接在进入代理拨号前就被丢掉。
此时 URLTest / 组健康可以是绿的，因为健康检查走的是自己的 DNS，不代表目标
App 的旧 destination 还有映射。

- 活动日志按 5 分钟桶聚合这些日志为 `dns_cache_miss`，放在 SERVICE 轨道；
  单批 ≥3 条才记录，桶内 ≥10 条标为问题并投射到 X 轴。
- 详情显示计数和「after network change」，并提供 **Restart service**；重启
  隧道会强制目标 App 重新解析。
- 这不是节点或订阅故障。修复层仍在确认（cache 是否落盘、映射是否被清、
  缺映射时是否应快速失败），先做可见性和一键恢复，不盲目 flush 或自动重启。

## 图表规则（事件点阵图）

这套规则借鉴 event raster / strip plot / actogram，以及把问题事件投影到
时间轴的 rug plot。目标是密度和指向性，不做装饰：

- X 轴是时间，Y 轴是事件所在轨道的垂直深度；不画网格，左侧不画标签。
- 顶部图例是唯一的形状说明；形状标识轨道，颜色标识状态。每条轨道一个轮廓，
  不靠空心和实心区分轨道。轨道顺序与图例顺序一致。服务圆、网络菱形、
  连接错误倒三角、Tailscale 正三角、电源竖条、遥测短横线、订阅方块、
  组切换向右三角、版本加号、系统叉。
- 电源轨道在图例下多一行状态色标（awake / screen off / doze / power save），
  只在窗口里有电源事件时出现。订阅内容变了或换过配置时，图例下加一行该颜色
  的方块和一句说明；窗口里没有这种点就不出现。
- 同一轨道内状态用颜色区分：服务停止是灰色，网络丢失、Tailscale 掉线、
  组无可用节点、订阅检查失败是红色。订阅内容变了或换过配置用另一种非红色。
  红色只留给同时投影到问题轴的事件。问题轴刻度是红色半圆，不是某一行的形状。
- 周期性事件画在所属 5 分钟桶的起点，而不是桶内第一次上传的时间，避免
  上传触发间隔造成虚假的不均匀。
- `SERVICE` 轨道先画会话线，再画点；窗口开始前已运行的服务从窗口左边开始。
- `obstacle` 事件在 X 轴上额外投射一个红色半圆；原轨道标记保留。
- 选中标记只加描边圆环（`onSurface`，不依赖标记颜色）和一条贯穿所有轨道的
  竖线，不覆盖原形状；同一事件的轴投影也加环。
- 点击半径 22dp；详情用左对齐的两列（标签固定宽度，值紧随其后），显示时间、
  最近时间、组、前后值、原因、结果、耗时、可用数、计数和备注。连接错误的
  错误类型放 `reason`，`group` 只表示组名；聚合事件总是显示 Count。
- 「聚焦 ±15 分钟」把范围连续地设为事件前后 15 分钟；「±10 分钟内另有
  N 个事件」从存储查询，不受当前可见窗口裁剪。
- 单指横向拖动平移时间窗，内容跟手；双指以中心为锚缩放时间与宽度的
  比例。最短 15 分钟，最长是全部保留范围。横向惯性碰到保留边界即停。
  纵向拖动仍滚动页面。落在窗口外的标记不画，也不挤到两端。

## 新增事件类型

1. 在 `ActivityTypes` 加常量，wire name 用 snake_case。
2. 选已有轨道；只有新语义才追加轨道（会改变纵向顺序）。
3. 在 `ActivityLog` 加 `recordX`，优先复用现有 record 方法。
4. 从最窄的既有钩子调用，避免在热循环里分配。
5. 在 `ActivityScreen` 加标题映射，`values/` 与 `values-zh-rCN/` 同步。
6. 可合并事件补 reducer 单元测试；纯函数补纯函数测试。
7. 组级健康规则放进 `GroupHealthMonitor`，用快照序列写测试，再由
   `TelemetryRuntime.updateGroups` 落事件。

## 明确不做

- 不把活动日志并入遥测上传队列，也不保留 `events.log`。
- 不做健康评分、自动诊断或定时报告。
- 不把节点组说成「当前组」：组由路由规则选中，切换事件只记录观测到的变化。
- 不加左侧标签、网格或图上的解释性文字。
