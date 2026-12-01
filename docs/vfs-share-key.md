# Share Key VFS v1 合同

状态：v1 合同（2026-11-26），实现门槛。协议细节、边缘状态和 golden vectors 见 [参考设计](vfs-share-key-reference.md)；参考文档不作为验收门槛，冲突时以本合同为准。

## 1. 目标与非目标

**目标**：配对的 CLI client（当前是 Claude Code Agent）在 Mini 上直接读取 WonderSing 的 VFS；App 是 Provider，client 侧只用 `vfsc` CLI，Portal/Relay 只做盲路由。用户配置一次 Relay Server；之后每个 client 建一个 Share、粘一次 5 分钟 Pairing Code。连接只为已有 Share 维持，不设手动 Connect/Stop。用户面统一叫 Link/Links；wire、存储和内部类型仍是 Share。

**非目标（v1）**：Consumer MCP、容器 `/vfs`、always-on、FCM 唤醒、PFS、多租户/跨账号、远程 Consumer、多 Portal 同时在线、Relay API Key 自动轮换。

## 2. 角色与不变量

| 角色 | 职责 |
|---|---|
| App（Provider） | 主动连 Portal；持有 Share Key；按 scope 读 VFS、加密响应。 |
| Client（Consumer） | `vfsc` CLI；本地 Unix socket；持有 Share Key；不做 MCP。 |
| Portal/Relay | 按设备颁发 Relay API Key、鉴权 transport、按 Link 路由密文、限速/审计元数据；不解析数据。 |

1. **明文只存在于 App 与 CLI**。Portal 可看 Link ID、pairId、reqId、时间、大小、Relay API Key ID、操作类型；不可看文件内容、路径、scope、label、inner error。Relay API Key 只存 hash。
2. **Portal 可以丢包/延迟/重排，不能解密或伪造数据**；所有数据、错误和 scope 检查结果都在 AEAD 密文内。
3. **授权在 App 逐请求执行**；`vfs/` 永久排除，`all` 不含 `user.selected`，敏感 scope 必须有红字/黄字警告。
4. **Pairing Code 一次性、5 分钟**；Share Key 不进聊天、不打印；code 不落盘。
5. **v1 信任边界**：Portal 主机与同机同用户进程可信；不宣称 Portal 宿主机被攻破仍读不到数据。

## 3. 用户流程

1. Portal 的顶级 **Relay** 页面提供 Relay URL。在 Devices 里 **Add device** 生成该设备的 **Relay API Key**，完整 Key 只显示一次。Settings → **VFS Relay Servers** → **Add Relay Server**（填完整 `/relay/v1` URL + Relay API Key）。**Test connection** 只验证 URL/API Key/device，不创建 Link，也不打开 Provider WS。
2. 首页 Dashboard 的 **VFS 卡片**同时是指示器和入口；它不依赖 VPN 服务是否运行。进入 VFS → **New Link**：名字（可选）→ Recommended / Everything / Customize → Create。Create 立即落盘并显示 Link 卡片；Relay 注册、连接和 Pairing Code 在后台继续，失败显示在卡片，不阻塞创建。
3. App 显示 5:00 倒计时和一行配对说明（含 Link ID 与 Pair Code）；**Copy pairing line** 复制该行（无换行）：
   `Use "$HOME/bin/vfsc" to access my shared files: Link ID=<linkId>, Pair Code=<code>.`
   `pairId` 由 code 与 linkId 用 HKDF 派生，不进入复制文本；code 只显示一次。配对卡片可在 Copy 右侧 Refill：同一 code/pairId 的倒计时加满到 5:00，App 更新 `pairExpiresAt` 并通知 Relay。
4. Client 运行 `"$HOME/bin/vfsc" --help`，按 help 执行 `vfsc pair --link <linkId> --code <code>`，得到可读 roots；之后 `list/stat/read/get` 不再需要 code。
5. **连接随 Link 维持**：至少一个未 Stop 的 Link 存在时 App 自动连接并保持；
   最后一个 Link 撤销后自动关闭 WS。没有 Dashboard 上的 Connect。
   每个 Link 卡片有 **Stop**：保留 Link 和 Key，拒绝读取（`LINK_PAUSED`），
   不影响其他 Link；不显示 Start，`Show pairing line` 会在内部恢复。
   系统通知里的 **Stop** 暂停当前 Relay 上的全部 Link 并关掉共享通知；
   Key 保留。进程重启不会自己连上。对其中一个 Link 点
   `Show pairing line` 才会恢复这一条。通知 Stop 之后、会话重新连上之前，
   CLI 看到的是 Provider 离线，不是 `LINK_PAUSED`。
6. **Revoke** = 永久删除 Share；App 删除本地 secret，best-effort 通知 Relay；Relay 收到后写 tombstone，CLI 收到 410 后 `forget`。通知失败时下次自动连接重试，期间 CLI 得到 503。
7. **New code** = 同一个 Share Key，新 pairId/code；旧 code 失效，不 eject 已配对 CLI。
   已配对 Link 再点 Show pairing 时，UI 保持 `Paired` 并显示 `Paired · code mm:ss`；
   已配对读取不中断，对话框说明现有 client 保持访问。一 client 一 Share，最多 8 个。
8. **Reset Links**（Settings → VFS Relay 的卡片菜单）只删除该 Relay Server 上的所有 Link 和本地 key；Relay Server、Relay API Key 和设备账号保留，客户端需要重新配对。

## 4. 最小协议

**App ↔ Portal**

- **Relay base**：完整 HTTPS API base（如 `https://host/relay/v1`），App 原样保存，不剥/补 path。
- `GET <base>/me`，`Authorization: Bearer <Relay API Key>`；返回 `relayId/deviceId/name/apiKeyId`，App 用它取得该设备的身份。
- `WSS <base>/provider`，`Authorization: Bearer <Relay API Key>`；一条连接复用多个 Link。
- `register/unregister {linkId, generation}` 维护 Link；`pair` 控制帧同步 pairing 状态；`request/response` 只转发不透明 envelope。
- `POST <base>/links`：Link 创建时先登记 `linkId` 归属，再显示 Pairing Code；未登记不 claim。
- Relay 只按 Relay API Key 认证设备，没有第二层设备凭证。
- Link store 持久化 `linkId -> (relayId,deviceId)`；Revoke 后 tombstone 保留 30 天，防复活。

**Relay 管理页**

- `GET /relay/api` 返回 Relay URL、设备列表和 Links；设备项只有 `deviceId/name/apiKeyId/createdAt/lastUsedAt/revokedAt`。
- `POST /relay/api/devices` `{name}` 创建设备并返回一次完整 `apiKey`；`DELETE /relay/api/devices/{deviceId}` 撤销设备、tombstone 它的 Links、关闭 Provider WS（4414）。

**CLI ↔ Portal**

- 只开本地 Unix socket（0600）；`GET /v1/links` 返回当前 active Links
  （`linkId/deviceId/createdAt`），供 CLI 对账；`vfsc links` 默认只列当前
  Link；不在当前列表中的本地 key 先隐藏并隔离 7 天，仍在列表外才自动删除；
  `--local` 仅诊断。配对时记下的 `scopes`、`roots`、`readOnly` 会出现在
  `links` 和 `status` 的每条 Link 上。这次配对之前写入的 key 没有这些字段，
  省略而不是编造，重新 pair 之后才有。`POST /v1/request` 返回 202；
  `GET /v1/response/{consumerId}/{linkId}/{reqId}` 60 秒 long-poll，超时 204。
- 公网 listener 只挂 App 的 `/me`、Provider WS 和 Link 登记，**不挂 Consumer**。本地 Consumer 走 Unix socket 或 loopback，**免 Relay API Key**。
- 客户端用 `(consumerId,linkId,reqId)` 关联；同一 tuple 变化 nonce/ct 视为冲突。

**Share / Pairing**

- 创建 Share 生成 128-bit `linkId`、32B `secret`、16B `shareId`；Share 存 `noBackupFilesDir/vfs/`，secret 和 Relay API Key 用 Android Keystore AES-256-GCM 加密。
- `K = HKDF-SHA256(secret, salt=linkId, info="wsvfs/v1")`；每个请求 32B `clientNonce`，派生 `Kreq/Kresp`；AES-256-GCM，AAD 绑定 `v/op/linkId/reqId/clientNonce/ts/iv/direction`；timestamp ±5 分钟，nonce 去重。
- Pairing Code 16 字符 Crockford base32，大小写不敏感，5 分钟、单次；pair 响应返回 Share Key、scopes 和 roots；CLI 成功持久化 key 后才报告 connected。`pairId = base64url(HKDF-SHA256(codeASCII, salt=linkId_raw, info="wsvfs/pair/id", 16))`；App 与 CLI 各自派生，Relay 只看到公开 pairId。
- 数据操作：`stat/list/read`；路径绝对、以 `/` 为根、禁止 `.`/`..`/`//`、
  ≤4 KiB；`list` 按 path bytewise 排序，opaque cursor 绑定 link/path/limit，
  页 ≤1 MiB/10k entries。预览 `read` 请求 ≤1 MiB；Provider 每个响应最多
  返回 16 KiB 文件字节，用 `nextOffset`/`eof` 续读。CLI 的成功 JSON 带
  `maxFrameBytes`（16384）和 `requestedBytes`。`--max-bytes` 只接受
  1 到 16384。这一帧和心跳共用 WebSocket 发送队列。
  `get` 在同一条连接上发二进制流：一块 256 KiB，发送队列里最多
  两块，下一块在前一块写出时封好。心跳仍走同一条队列。
  Relay 不按分钟计算请求次数。
  文件在读取过程中变了，返回 `FILE_CHANGED`
  （退出码 3，`retryable: true`）；文件还在追加时，重试会再次失败，
  直到写入停下来。
  已有 Link 可以增删 `/selected` 里的文件和目录，Share Key 和配对码不变；
  下一次 `list /selected` 就是新的集合。选中的目录按树暴露为
  `/selected/<id>-<目录名>/...`，可逐层 `list`/`stat`/`read`；`get` 只对文件。
  第一次加入文件或目录时打开 `user.selected`。清空后这个 scope 还在。
  `status` 只列当前 Link。已经不在 Relay 上的本地 key 用
  `links --local` 看；对它下命令得到 `LINK_UNKNOWN`，
  `retryable` 为 false。
- P0 向量（HKDF/AAD/AES-GCM/cursor/at-rest）以参考文档附录 A 为 source of truth；Kotlin/Node 必须逐字节复现。

## 5. 状态与生命周期

**Share 状态**：`waiting`（未生成 code）、`active`（code 有效）、`consumed`（已配对）、`paused`（旧状态，当前 UI 不产生）、`expired`（code 过期）、`revoked`（本地已撤销）。

- **连接生命周期**：有未 Stop 的 Link 时自动连接并保持；最后一个 Link
  撤销/删除后关闭 WS，`desiredConnected=false`。没有 Dashboard 上的
  Connect。每个 Link 可 Stop；Stop 保留 Share Key，`Show pairing line`
  内部恢复。通知栏 Stop 把当前 Relay 上的 Link 全部标为 stopped、
  关掉 provider socket，进程启动时不重连。`status --probe` 在
  `LINK_PAUSED` 时把 `status.provider` 写成 `paused`。
- **出口**：Provider 的 WebSocket 和 Relay API Key 的 HTTPS 走 App 进程的
  默认网络，不调用 `VpnService.protect`，也不绑定物理网卡。VPN 打开时，
  DNS 和路由按当前 sing-box 配置；Tailscale DNS 把主机名解析成 tailnet
  地址后，连接走 Tailscale。VPN 关闭时走系统网络，公网 DNS 得到 Funnel 地址。
- **Code 自然过期** → `expired`；Relay 对同 pairId 返回 `code_expired`，不返回 `share_paused`。
- **Revoke** → 本地立即拒绝新 pair/读，删除 secret；Relay tombstone 后 CLI 得到 410；失败则下次自动连接重试。
- **App 重启**：若仍有 active Share，自动重连并重新 `register`、补发 pair 状态；没有 active Share 则不连接。均不重配对。
- **Relay 重启**：ownership/tombstone 从 link store 恢复；pair 状态是内存、为空；App 重连补发；补发前请求得到 503（未注册 `PROVIDER_OFFLINE`，已注册 `PAIR_WARMING`）。
- **Relay API Key**：Relay 管理页按设备创建；完整 Key 只在创建时显示一次，Relay 只存 hash。设备身份由 `GET /me` 返回并在 App 本地保存。丢失 Key 时在 Relay 页撤销该设备并新建一台；新手机新设备 + 新 Share。多个 Relay Server 可保存，v1 同一时刻只连一个，旧 Share 显示 offline，不自动迁移。

## 6. Scope

| Scope 组 | 内容 | 警告 |
|---|---|---|
| `app.data.*` | activity / proxy groups / logs / telemetry / diagnostics | amber；logs 是 redactor best-effort，telemetry 是 raw |
| `app.files` | `filesDir/**`，硬排除物理 `vfs/` 与 `conductor/` | red |
| `app.workspace` | external files dir，排除 `conductor/`、`.runtime/`、保留虚拟 root | red |
| `user.selected` | SAF 多选文件或目录树，read-only，不进 `all` | picker |
| `all` | 所有固定 scope 的并集，**不含 `user.selected`**，硬排除物理 `vfs/` 与 `conductor/` | red 并集 |

Recommended = activity / logs / telemetry / diagnostics；Everything = 所有 available
固定 scope；Customize = 任意 available 固定 scope + 可选 `user.selected`。
`app.data.proxy_groups`（UI 名 Proxy groups，root `/appdata/proxy-groups`）
数据源未接入，v1 不作为可选项，读取返回 `available:false`；旧名
`app.data.groups` 不保留别名。Share 创建时展开 concrete scope，之后新增 scope
不自动进入旧 Share。

诊断：`app.data.diagnostics/index.json` 内含 `vfs` 快照（连接状态、backoff、
FGS、Link 注册/配对/Stop/Revoke、计数与错误码）和最近事件；
`app.data.diagnostics/vfs-events.jsonl`（与 `app.files/diagnostics/` 下的同一份
文件）是同一事件的有界 JSONL（内存 500 条、文件 1000 行 / 256 KiB），仅含 ID、
状态、错误码、截断后的请求路径和脱敏说明，不含 key 或文件内容；
`request_slow` 只记录 App 侧处理超过 5 秒的非流式请求（耗时/字节数）；
流式 `get` 的耗时随字节数增长，健康的大文件也会超过 5 秒，改由
`stream_aborted`/`socket_closed` 和 CLI 墙钟观察。
`vfs.event_count` 是保留的 VFS 事件数，`vfs.recent_events` 只是最近 100 条样本；
`app_log_entries` 是 AppLog 条数，三者不是同一指标。三个入口可分别取用，
也可与 Portal/CLI 数据按需对照。

## 7. 错误与验收

**用户可见错误**：`NOT_PAIRED`、`CODE_INVALID`、`CODE_EXPIRED`、`CODE_CONSUMED`、`LINK_PAUSED`、`PROVIDER_OFFLINE`、`PAIR_WARMING`、`LINK_UNKNOWN`、`LINK_REVOKED`、`RELAY_UNREACHABLE`、`RATE_LIMITED`、`TOO_LARGE`、`PERMISSION_LOST`、`PATH_NOT_FOUND`、`INVALID_PATH`、`NOT_SUPPORTED`、`BAD_REQUEST`、`FILE_CHANGED`、`PROTOCOL_ERROR`。每个都要给下一步动作；未配对/暂停/撤销不得只报技术错误。`FILE_CHANGED` 是可重试的瞬态错误。

**验收（必须全过）**：

1. 真机 + Mini + CLI 读取已知文件，sha256 一致；App 只有出站连接。
2. Relay 抓包/日志只有密文和元数据，无路径/scope/label/内容。
3. Pairing Code 5 分钟、单次；New code 同 Share Key；创建 Share 自动连接、撤销最后一个 Share 自动断开；Revoke、离线、Relay/App 重启行为符合 §5。
4. 附录 A 向量 Kotlin/Node 逐字节通过；scope matrix 通过；`vfs/` 不可达；`all` 不含 `user.selected`。
5. FGS 活着时后台可读；进程死/Doze 返回 503；恢复后自动重连。
6. code、Share Key、Relay API Key 不进日志/telemetry/通知；App 不设置 `FLAG_SECURE`，用户可主动截图；clipboard 自动清。

## 8. 明确 deferred（post-v1）

Relay API Key 自动轮换/过期、admin socket、跨 Portal pending Revoke、永久 tombstone、
完整 close-code 分类、多 Portal 切换、单独的 tailnet base URL、远程 Consumer、PFS、
`user.selected` 写操作。参考文档中这些细节保留，但不阻塞 v1。
