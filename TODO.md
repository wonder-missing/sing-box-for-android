# WonderSing 待办

只放未完成事项和最近五个版本的索引；更早的完成记录见 GitHub Releases、git history 和 [`docs/agent-runtime.md`](docs/agent-runtime.md)。
新增一项加到对应优先级；做完就删掉，或在「最近完成」留一行索引。

## 现在待办

> Conductor 审查/评估：[`docs/conductor-review-2026-11-13.md`](docs/conductor-review-2026-11-13.md) / [`docs/conductor-assessment-2026-11-13.md`](docs/conductor-assessment-2026-11-13.md)。旧 VFS 设计已退役；新 Share Key VFS 见 [`docs/vfs-share-key.md`](docs/vfs-share-key.md)（v1 合同，已实现；B8 已发布，真机/浸泡待主人引导）；协议细节/历史见 [`docs/vfs-share-key-reference.md`](docs/vfs-share-key-reference.md)（参考，不作门槛）；P7 见 [`docs/vfs-dry-run.md`](docs/vfs-dry-run.md)；结论见「最近完成」。

### P1 稳定性与隐私

- [ ] **长时间无网→复网 fake-IP 失配（AN 已加可见性）**：故障机长时间无网后复网，组健康绿色但目标 App 连接失败，核心日志 `missing fakeip record`；重启服务恢复。AN 已把 5 分钟桶的 `dns_cache_miss` 写入事件点阵图/遥测，并提供一键重启。待受控复现确定是 cache 未落盘、映射被清还是缺映射未快速失败，再决定改 App cache/core；不盲目 flush/自动重启。

- [ ] **Trace 可观测性真机验收（AD 已发）**：live trace 改为存合并后的 `chat.completion`（不再存 SSE 原文），响应按 reasoning → content → tool args 的顺序裁剪，长请求另存最后 8k `requestTail`；每个 turn 结束写 `filesDir/conductor/trace-turns/trace-turn-*.json` 完整快照，保留最近 3 份、约 12MB，`appfiles` scope 可读。JVM 712 用例绿。装 AD 后确认：`appfiles/conductor/trace-turns/` 能拉到完整 turn，最终回答和 tool calls 未丢；`diagnostics_export kind=trace` 的 `totalRequests`/`droppedRequests` 与实际一致；`/clear` 不留下旧快照。
- [ ] **确认卡降噪真机验收（AE 已发）**：新增 preflight（死动作不弹卡）、Strict/Workspace/Test 会话档、按 scope 的 Run all、session 新建文件跟踪和未跟踪覆盖/删除弹卡。目标：同样做 AC 走查，选 Test 档并在第一张 `job_run` 卡点 Run all，只看到 3 张卡（`job_run`、`artifacts` 目录删除、`telemetry_upload`）。JVM 731 用例绿；待真机确认卡片数量和顶部 Test 标识。
- [ ] **上游 2026-11 同步验收**：已一次性合入 `a9e2732`（light theme）、`47aa128`（tonal 容器）、`009bc52`（本地网络权限时机）、`7c0b392`（VPN 文案 typo）、`4c1f0e0` / `c5426af` / `e82e4de`（字符串与翻译）；本地 735 用例和 e2e 已过。待真机 Android 17 确认启动即请求 `ACCESS_LOCAL_NETWORK`，以及 light theme 下 Groups/Settings 可读。
- [ ] **`conductor/` 旧诊断文件进入新会话**：新会话的 `file_list` 能看到 `vfs-failure-handoff.md`、`session-trace-w84.md`、`session-transcript-w84.md`、`w84-transcript.md` 和 `w82-*`；模型因此直接知道了 84 的事。先定保留/归档规则，或在新会话开始前把这些一次性文件移出工作目录。
- [ ] **Conductor 进程死亡恢复（剩余）**：进程级 ViewModel 和恢复时的 interrupted 工具卡已落地；进程死亡仍会丢进行中 turn 的 tool 卡片和未完成 assistant。下一步把运行中的 turn 快照持久化，重启后恢复成一条明确的 interrupted turn，不重跑工具。
- [ ] **服务重启后 core 不可达（83 低端机实测）**：BIRD P50S_PRO / Android 11 上，用户停止并重开 Service 后，`system_snapshot` 连续三次（10:25 / 10:27 / 10:31）返回 `core.reachable=false`、`groupCount=0`、`outboundCount=0`，错误 `groups stream recv: rpc error: code = Unavailable desc = error reading from server: EOF`；同一时刻 `vpnServiceActive=true`、`serviceMode=vpn`，未见自行恢复。下一步：用 Conductor 的文件工具读 crash/OOM reports 和 AppLog，查 CFG `service_start` / `service_stop` / `vpn_session_id`；判断是 core 进程没起来、被杀，还是 `CommandClient` 的 stream 没重连；在 .83 上复现并记录。若 core 真没起来，补一个明确的「服务已启动但核心不可达」状态和重启入口，不能只显示 VPN 已连接。排障见 [`docs/agent-runtime.md`](docs/agent-runtime.md)。
  - 2026-11-18 复盘（wonder.95，真机 + VFS `all`）：不是 core 死了。23:15:28-35 服务两连 stop/start，`appfiles/command.sock` mtime 23:15:35；23:46 `system_snapshot` 仍 `core.reachable=false`，但 `appfiles/telemetry/pending.log` 有持续 tun/router 流量，`app.log` 无 crash、`CrashReport-Application.log` 0 字节。数据面活着，断的是 Conductor 的 CommandClient 管控通道。
  - 代码原因：Conductor 是进程级 ViewModel，`CommandClient` 只在其首次连接后保留；服务重启时如果 Conductor 页面不在前台，`ConductorScreen` 的 `LaunchedEffect` 不会调用 `onServiceState`。旧 stream 收到 EOF 后没有重连；回到 Conductor 时 `wantConnected` 已经是 true，`onServiceState` 的 `if (previous == shouldConnect) return` 直接返回，`onConnectionError` 也只把状态置 false。所以会一直显示服务在跑、core 不可达。
  - 修法：`onServiceState` 在 `shouldConnect && !coreConnected` 时仍调用 `connect()`；Conductor 可见时加约 5 秒健康检查或带退避的重连，不要只依赖 service 状态跳变。修完在真机上验证「服务 stop/start 后不做任何操作，core 工具自行恢复」和「离开 Conductor 期间重启，回来后第一次工具调用已恢复」。
  - 2026-11-18 已修（dev）：抽出 `CoreConnectionState`，服务仍 started 但 CommandClient 已断时按 5 秒重试重连；Conductor 可见期间每 5 秒调用一次 `onServiceState`。`CoreConnectionStateTest` 覆盖「流断后重连」「重试间隔」「服务停/启」三个场景。待真机验证。

### VFS

- [ ] **真机链路验收（Owner-led）**：安装 B8 后新建设备与 Relay API Key、创建 Link、
  `vfsc pair`，验证 list/stat/read/get、Stop/Show pairing/Refill、Revoke、App/Relay 重启、
  离线/Doze 503、自动重连和 `status --probe` 退出码；已知文件 sha256 一致。
- [ ] **稳定网络大包复测**：B8 把单次 read 封顶在 16 KiB（心跳和文件共用
  一条发送队列，更大的帧会在 90 秒拆掉连接）。手机静止、Wi-Fi 或满格
  蜂窝、App 保持后台，复测默认 `read` 和 500 KB+ `get`；确认不再出现
  `PROVIDER_TIMEOUT` / `heartbeat_timeout`。本机 `vfsc` 已按同样大小分块，
  在当时的 B7 上读 16 KiB 首帧约 10 秒成功。
- [ ] **Egress 真机确认**：Provider 不再绕开 sing-box。VPN 打开且配置把
  Relay 主机名交给 Tailscale DNS 时，解析结果应是 tailnet 地址，16 KB
  `read` 不应再停在约 2 KB/s。VPN 关闭时仍走系统网络和 Funnel。
  B9 的 APK 只有这一项。
- [ ] **流量、通知 Stop、桌面角标、CLI 契约（dev，未发版）**：Dashboard 的
  VFS 卡和系统通知在共享时显示实时上行/下行（手机发出的是上行）以及累计字节。
  通知 Stop 暂停当前全部 Link、关掉共享通知，进程重启不自己恢复；
  对一条 Link 点 Show pairing line 才恢复那一条。服务通知和 VFS 通知
  不再计入桌面角标。`vfsc links` / `status` 带回 scopes、roots、readOnly；
  `file changed` 是退出码 3；`read` 带 `maxFrameBytes`；暂停时
  `status.provider` 为 `paused`。已配对的旧 key 要重新 pair 才有 roots。
- [ ] **真机 Keystore**：进程死亡/重启后 Share secret 与 Relay API Key
  仍可解密；密钥不进日志、通知或导出。
- [ ] **浸泡**：长时间 idle、网络切换、FGS 被杀、进程死亡、大文件、8 Link 上限、快速创建/撤销；确认 `vfsc links` 的旧 key 隔离/7 天清理不会误删当前 Link。
- [ ] **`app.data.proxy_groups`**：接全局 group snapshot，恢复为可创建 Scope；root 为
  `/appdata/proxy-groups`；目前新 Link 隐藏该 scope，读取返回 `available:false`，
  旧名 `app.data.groups` 不保留别名。
- [ ] **Relay 注册/限速边界**：创建 Link 后注册失败、429、503、Link 已满时的卡片状态与重试；未注册成功前不得显示为已配对。
- [ ] **VFS UI 整体审计**：手机宽度、大字体、空/错/停止/离线状态；卡片和配对弹卡的可读文本是否都能长按选择；按模块一次过，不逐点返工。
- [ ] **post-v1 deferred**：Relay API Key 自动轮换/过期、admin socket、跨 Portal pending Revoke、永久 tombstone、完整 close-code、多 Portal 切换、tailnet egress、远程 Consumer、PFS、SAF 目录、`user.selected` 写操作。

### P2 数据面与能力

- [ ] **plan_update 隐藏导致相邻思考卡**：一轮只有 `plan_update` 时，它只更新顶部计划卡、不插入对话流；前后两个模型调用的 reasoning 卡会贴在一起。可选轻量「计划已更新 · x/y」行，或合并同一 turn 内相邻 reasoning；两条路的视觉不同，待拍板。
- [ ] **Plan 卡完成态与变更历史（AF 已发）**：全部 `done` 后隐藏 Edit；`PlanEvent` 记录模型/用户每次版本、来源和 action，Transcript 增加 `## Plan history`；`[runtime:plan]` 增加 `updated by`。735 用例绿。待真机确认 v3→v4 能在 transcript 看到 user 取消第 5 步，且全部完成时没有编辑入口。
- [ ] **plan note / blocked / 备注命名统一**：`plan_update` schema 把 note 定义成 “current blocker or dead end”，recitation 渲染成 `blocked:`，计划卡 UI 却叫「备注」；模型会把同一字段当成三个概念。先定它是 blocker 还是自由备注，再统一三处文案。
- [ ] **file_delete 目录递归确认**：`file_delete` 对目录是递归删除，确认卡只写 “deletes an item”，没有说明递归和子项数；结果也没有 `deletedFiles` 计数。补确认文案和结果字段前先定产品口径。
- [ ] **Conductor 短时后台后的 prompt cache**：90 trace 显示离开约 8m48s 和 6m32s 后，首轮 cache hit 从约 95% 掉到 23–24%（hit 2304 / miss 7269、7585），延迟升到 6.8s / 3.7s。缓存 TTL 是分钟级，不是 w88 报告推测的“>1h”。评估是否需要在回到前台时提示，或压缩上下文降低首轮成本。
- [ ] **ApplicationExitInfo 进程退出取证**：API 30+ 用 `ActivityManager.getHistoricalProcessExitReasons` 读取本进程退出原因、说明、时间戳和 ANR/native trace，写到外部 `diagnostics/exit-info.json`；API 24–29 回退到 crash report 和 `onTrimMemory` 内存快照。用于服务重启后 core 不可达、ANR、native crash。
- [ ] **数据面 Phase B：Taildrop 收件**：`taildrop_inbox`、`taildrop_receive`；沿用 typed 工具 + `ALWAYS` 确认，只允许 tailnet peer。设计见 [`docs/conductor-work-plan-2026-11-13.md`](docs/conductor-work-plan-2026-11-13.md)。
- [ ] **数据面 Phase C：自省与证据**：`export_log_tail`、`self_test` 固定套件、`conductor_eval` 开关；脱敏 `diagnostics_network_history`（最近 N 条 network/service/VPN 事件），报告写工作区并可用 Taildrop 交给 Mini。
- [ ] **Provider capability 剩余**：`stream_options.include_usage`、`max_completion_tokens`、Azure 类鉴权；DeepSeek `none`/`max`、xAI `xhigh` 等不能三家共用的档位。现有矩阵见 `ModelLimits`。
- [ ] **网络诊断**：`dns_lookup(domain, via=direct|outbound)`、`route_decision(domain)`；libbox 没有 DNS/route API，先做能落地的部分。83 低端机实测：经 `CF-cf-67` 访问 Baidu 返回 200 / 304ms，`github.com`、`api.github.com`、`www.google.com` 都是 `no such host`（约 10s），`release_notes` 连续 3 次因 `github.com` 解析失败；模型只能从 probe 结果猜 DNS 故障。
- [ ] **`http_fetch` 的阶段分类**：工具已落地（标准 method/body/headers/max_bytes，任意状态都有 body，始终走当前网络，没有 outbound），它会进入 TUN 并按 active profile 的 route rules 选出口。剩余把 DNS / TCP / TLS / HTTP 阶段从异常里拆出来。83 实测 `https://1.1.1.1/` 返回 `ok=false`，但错误是证书没有 IP SAN，TCP 和 TLS 已到对端；`speed_test` 后续。
- [ ] **批量确认：预览与分级**：2026-11-19 dev 已实现 `batchId` / `allowBatchApproval` / `batchApprovableRemaining` / `batchToolNames`；同一条 assistant 消息里的安全调用可点 `Run all N safe calls in this response`，只对当前 batch 生效；同时提供 `Allow all safe tools for this turn`，整个 turn 的安全工具不再弹卡；`probe_*`、`select_outbound`、Taildrop 等 `ALWAYS` 工具仍逐次确认；MCP 工具和 `file_delete` 也不进入 bulk，保持单独确认。待真机确认卡片文案和自动通过行为。MCP 工具即使带 `readOnlyHint` 目前仍一律确认，是否自动放行只读 MCP 另定。2026-11-18 A1 实测 16 次 `conductor confirm` 请求（12 次有等待），用户体感几十次。
- [ ] **工具编排计划（tool_plan / DAG）**：把有依赖的多步调用压成一次提交，支持字段绑定、`when`/`retry`/`fallback`；先只读工具。目标是减少往返和 token。
- [ ] **对话级 LLM 摘要**：现有只做旧大 tool observation 的确定性压缩；assistant/user 长文本和跨 turn 的语义摘要未做。
- [ ] **trace 长 body 与 release 驻留**：单条 body 超 200k 截断，旧 body 超 20k 先缩短；`AgentApiTrace` 在 release 默认驻留完整请求/响应，持久化文件按 2.5M 字符封顶。跨重启的完整 body 已解决，剩余的是单条上限和隐私/驻留策略。83 低端机实测 `trace.md` 531,854 → 1,036,124 → 1,038,540 → 931,397 字节，停服重开后下降；总量超过 `MAX_TOTAL_BODY_CHARS = 1_000_000` 后旧 body 被缩到 20k，符合预算行为，不是条目丢失（导出仍为 20 条、`missingBefore=false`）。
- [ ] **URLTest 策略可观测性（已随 A3 发布，待真机验证）**：`outbound_selected` 增加 URLTest 组的 `available`/`total`/`fastest`/`fastest_ms`；选中节点健康状态翻转时记 `urltest_health`（up/down、delay、可用数）；用户点测速记 `urltest_manual`；日志派生的 `urltest_ok/fail` 增加墙上时钟 `ts0`/`ts1`。全部来自已有 Groups 快照和日志，不新增探测；Groups 回调用缓存的 `uploadReady` 跳过关闭状态，事件走后台队列。配置与字段见 [`docs/telemetry-dial.md`](docs/telemetry-dial.md)。待真机验证事件量和「坏节点→切走」时间线。
- [ ] **连接与规则命中可观测性（Conductor 最需要的证据能力）**：最近 N 条连接 + 命中规则 + 最终出站。不是要 CommandClient 新协议：`io.nekohasekai.libbox.Connection` 已有 `rule`/`outbound`/`chain`/`domain`/`processInfo`，`ConnectionsViewModel` 也已用 `ConnectionType.Connections`。缺的是把 `Connections`/`ConnectionEvents` 提升为进程级有界历史，并给 Conductor 一个只读查询工具，按 domain/destination、outbound、rule、package、时间窗筛选 active/closed；保留数量有上限，不写完整日志。隐私和 Remote Control 边界待定。Conductor 2026-11-18 明确表示如果只能加一个能力，要这个；它比截图能力和 `probe_many` repeat 更贴近网络控制面的核心。
- [ ] **Reasoning 前置阶段**：流式请求用 OkHttp `EventListener` 区分 DNS、TCP、TLS、请求已发出、收到响应头；首字前 turn 状态行显示细分阶段，首字后回到「Receiving response」。新增 `AgentModelChunk.Stage` 和 VM 状态映射；保留 `Waiting for the provider` 作为兜底。77 验收 trace 里有两次 120 秒 `network_timeout`（17:00:53、17:02:54），正好是这条需求的证据。
- [ ] **77/78 旧 release 正文**：77 是模板，78 是 commit message；79 起已按 tag 注解生成并验证。需要单独编辑旧版本时再动，不影响新版本。
- [ ] **Agent 工具审批策略（启发式）**：不做除 VFS 外默认全免。方向是只读、本地、无外发的工具自动；工作区内写入/编辑先按首次确认或同一 turn 同目标复用；Taildrop、HTTP/Web/Telemetry、MCP/Docker、`probe_*`、`select_outbound` 始终确认；MCP 服务器信任级别和新增工具 review 另行设计。2026-11-18 主人接受此方向，未实现。
- [ ] **MCP 新工具可见性（Docker Jobs）**：Portal 当前工具面是 `orb_status`、`note_create`、`file_put`、`job_run`、`job_status`、`job_file`、`job_cancel`；WonderSing(p50s) 和 WonderSing(zflip6) 的 MCP 钥匙仍只授权旧集合，`tools/list` 被 grant 过滤，`search_tools` 看不到新工具；App 侧已移除工具定义变化硬阻断，刷新/重连会直接采用服务器当前 `tools/list`，所有 MCP 工具仍需逐次确认。2026-11-18 排查，不改 Portal 代码。2026-11-18 A1 真机目录已出现 `cpk_docker_start/status/wait/logs/cancel`（共 6 个 MCP 工具），grant 侧看起来已补上；未逐个测试，留给 Portal 侧后续。
- [ ] **`web_search` 与本地工具发现的分流**：`web_search` 是 DeepSeek 公网搜索，不能搜索 Portal 的私有实现或 MCP 目录；Conductor 回答“有没有某个本机能力”时应先用 `search_tools`。最新排查里两次 `web_search` 都成功，但没有找到 Docker Jobs，符合公网搜索的边界。需要 prompt/回归提示时再补。
- [ ] **MCP 旧服务器前缀**：旧配置没有 namespace 时回退到 id 并截到 16，实测 `clawdy_portal_kn_orb_status` 仍然很长；83 低端机会话里仍能看到旧前缀（`clawdy_portal_kn_*`，旧 .52 会话里还有 `mcp_clawdy_portal_knocks_*`），83 新调用已带英文 `MCP server:` 前缀。给旧配置加一次性提示或在卡片上标出过长前缀，用户可在 Edit 里改成 `portal`。
- [ ] **analyze_image 的 max_tokens 与 reasoning 回退**：82 trace 的视觉调用 `finish=length`、completion=1024、reasoning_tokens=1024，content 为空，最终把 reasoning 草稿当 analysis 返回。2026-11-19 dev 已把 `max_tokens` 提到 4096，prompt 要求只返回结论；新增可选 `file_id` 复用 `request_files` 选中的图片，不再重复打开画廊；输出增加 `finishReason`、`truncated`、`reasoningFallback`，12k 截断不再静默。剩余：视觉模型仍可能把内部推理带出，需用真实 provider 复测。
- [ ] **provider 工具调用格式异常（观察）**：82 trace 里模型有一次把 `route_call` 的 tool/args 写成带 `<｜｜DSML｜｜>` 的畸形串，运行时按 `file_grep` 缺参返回，模型随后恢复。先记录；如果复现，检查流式 tool-call 解析和 provider 兼容。

### P3 低优先 / 可选 / 阻塞

- [ ] **`file_grep` 多文件/目录支持（低）**：当前只搜单个文件。需要时让 `path` 支持目录并返回文件 + 行号，不新增 `file_search`；先不动。
- [ ] **Skill 经验集（暂不实现 skill）**：把 2026-11-18 的出口验证方法留作未来 skill 素材：多域名对照、core 日志里的 sniff/route 命中、强制新连接避免 OkHttp 复用、`pending.log` 是有界待上传队列不能当完整日志、节点绑定用 `probe_via_node`。当前只记录，不实现 skill 支持。
- [ ] **数据面 Phase D（以后）**：短消息、通知、定时检查、收件箱监听、A → B 中继；仍只走 typed 工具 + 确认。
- [ ] **probe 真正并发（阻塞）**：libbox 没有 per-request outbound binding，`probe_many` 仍顺序执行。
- [ ] **probe 链路复测（等出口健康）**：wonder.34 的 6 连失败是出口节点不健康，不是 Conductor 回归；204 分类待出口健康后复测。
- [ ] **跨版本旧 tool schema 归一**：wonder.51 已加版本 Notice/`app_updated`/导出 header；旧 tool observation 的 `ok` 等字段仍按旧语义留在 transcript。
- [ ] **设备上下文版本历史（低）**：`appVersionHistory`/`updateCount`，当前只有 `appVersion` + `app_updated`。
- [ ] **增量更新（低）**：整包 bsdiff；见 [`docs/incremental-update.md`](docs/incremental-update.md)。
- [ ] **路由 A/B 真机执行**：语料见 [`docs/conductor-eval.md`](docs/conductor-eval.md)；native/routing 对比未跑。
- [ ] **确认与事务语义**：模型看不到确认事件；多步调用没有框架级事务；等 2B 流式和 Phase 3 再评估。
- [ ] **最后一条用户消息长按只有「全选」**（[#7](https://github.com/wonder-missing/sing-box-for-android/issues/7)）：已关 Compose 1.11 的新 context menu/smart selection；待真机确认 Copy 回来，再按上游修复移除开关。

## 下个会话接手

- 当前已发布 `wonder.B8`（tag `v1.15.0-alpha.13-wonder.B8`，commit `7c775c57`；
  Test `46346363287`、Release `46346720845`、notify `46347528253`；arm64 APK
  35,298,486 B，sha256 `138210eafdf94fef3bd0027f1c8d4bcd14f9087be0a694159643a3b532f18825`）。
  B8 内容：VFS 单次 read 最多返回 16 KiB，用 `nextOffset` 续读。Portal CLI
  `3fa2f48` 已拷到 `~/.clawdy-portal/lib/vfsc-cli.mjs`（仓库无远端，未做完整
  `service-install`）。
- VFS 下一步（owner-led）：装 B8，在静止网络下复测默认 `read` 和 500 KB+
  `get`，确认不再 `PROVIDER_TIMEOUT` / `heartbeat_timeout`。之后做真机链路验收、
  VFS UI 整体审计、Egress/Keystore 真机、浸泡；`app.data.proxy_groups` 仍待
  全局 group snapshot。
- Conductor 下一步：AF/AE/AD 真机验收、上游 2026-11 同步、`conductor/` 旧诊断文件清理、
  83 core 不可达取证；详见「现在待办」。
- 下一版本标签为 `B9`（两位 base-36），算法见 [`docs/versioning.md`](docs/versioning.md)。
- 本地验证：`./scripts/local-test.sh --offline`（690 用例）、`./scripts/e2e-emulator.sh`；
  真机/浸泡仍由主人引导。

## 最近完成

- wonder.B8（2026-11-30）：VFS 单次 read 最多 16 KiB，避免大帧堵住心跳。
  Test `46346363287`、Release `46346720845`、notify `46347528253` 成功；
  arm64 APK `SFA-1.15.0-alpha.13-wonder.B8-arm64-v8a.apk`（35,298,486 bytes，
  sha256 `138210eafdf94fef3bd0027f1c8d4bcd14f9087be0a694159643a3b532f18825`）。
  本机 `vfsc` 同步为 16 KiB 分块（Portal `3fa2f48`）。
- wonder.B7（2026-11-29）：VFS 连接与配对态修正。已配对 Link 在 Show pairing 后保持
  `Paired · code`，读取不中断；移除 OkHttp 冗余 20s ping，改由 runtime 应用层心跳
  维持；随机名字图标改用框架 AutoAwesome；新增 `request_slow`。690 JVM 用例绿；
  e2e 通过；Test `46273328552`、Release `46273677758`、notify `46274339131` 成功；
  arm64 APK `SFA-1.15.0-alpha.13-wonder.B7-arm64-v8a.apk`（35,298,482 bytes，
  sha256 `b9c14ee457c3d963142ac36c363100753afb1e01777f479703f1b0b1a47770e9`）；
  Portal `9bb7975` `pnpm check` 187 项通过并已 `service-install`。
- wonder.B6（2026-11-29）：VFS 体验与诊断修正。配对完成态、MIME、随机名字去重、
  Sparkles 图标；诊断增加 `app_log_entries`/`vfs.event_count`/`vfs.recent_events` 与
  `request_error` 请求路径；Portal CLI 修复非交互 Node、`read --offset`、probe
  退出码/短超时、错误提示和 `get --force`。690 JVM 用例绿；e2e 通过；Test
  `46266855141`、Release `46267214724`、notify `46268105404` 成功；arm64 APK
  `SFA-1.15.0-alpha.13-wonder.B6-arm64-v8a.apk`（35,297,542 bytes，
  sha256 `5249af99d2f8c0b6b446e5681b1039b7101a9ef90fd3c8aae02cf8805bfc0a3f`）；
  Portal `b49d1e3` `pnpm check` 187 项通过并已 `service-install`。
- wonder.B5（2026-11-29）：VFS 自诊断与 Scope 重命名。`app.data.diagnostics` 增加
  `vfs` 快照，`app.data.diagnostics/vfs-events.jsonl` 与
  `app.files/diagnostics/` 提供有界事件；`app.data.groups` → `app.data.proxy_groups`，
  旧名不保留。New Link 下移与文案清理一并发布。688 JVM 用例绿；`e2e-emulator.sh`
  通过；Test `46252776594`、Release `46253139551`、notify `46253810812` 成功；
  arm64 APK `SFA-1.15.0-alpha.13-wonder.B5-arm64-v8a.apk`（35,296,146 bytes，
  sha256 `4bb13e451033ff7a603851a0a6238505c11e5cf6c52e428c7539a79892956a5f`）。
- wonder.B4（2026-11-29）：VFS UI 收口：边界文案、New Link 抽屉、必填/随机 Name、
  Link 卡片配对状态与 Scope chips、可选中文本、配对弹卡即时打开。Test `46242118610`、
  Release `46242475281`、notify `46243130580` 成功；arm64 APK 35,288,022 bytes，
  sha256 `4aca2e00f32fbf7ec5602079ab481a790294a3f6f5fd02f6ec4a664c61ad96d7`。
- 更早版本见 [`docs/agent-runtime.md`](docs/agent-runtime.md)、GitHub Releases 和 git history。
