# Share Key VFS v1 战役板

状态：B8 已发布（2026-11-30）：单次 read 最多 16 KiB，用 `nextOffset` 续读，避免大帧堵住心跳。B7 的配对态、冗余 ping 移除和 `request_slow` 仍在。合同见 [`vfs-share-key.md`](vfs-share-key.md)，协议细节见 [`vfs-share-key-reference.md`](vfs-share-key-reference.md)。合同与参考冲突时以合同为准。

## 目标与验收

一条真实链路：WonderSing（Provider）→ Portal Relay → Mini 上的 `vfsc` CLI → 读取 App VFS。最终发布 arm64 AP，并在真机验证 Share、5 分钟 Pairing Code、list/read、Revoke、自动连接/断开、离线 503。

## 仓库与 ownership

| 工作流 | 仓库 | 分支 | 独占范围 |
|---|---|---|---|
| Portal Relay + CLI | `~/workspace/clawdy-portal` | `main` | `lib/vfs-relay*`、`lib/vfsc-cli.mjs`、`bin/vfsc`、`tests/vfs-relay*`、必要的 `server.mjs`/安装脚本改动 |
| App Provider | `~/workspace/WonderSing` | `dev` | `app/src/main/java/io/nekohasekai/sfa/vfs/relay/`、Share UI、必要导航/strings/FGS/MCP accessor |
| 裁决与发版 | WonderSing | `dev` | 合同、战役板、集成验收、版本号、tag、Release |

同一仓库同一时间只有一个写代理。Portal 代理完成并报告 commit 后，lead 才做 Portal 侧的集成改动。

## 冻结决策

1. **v1 不做**：`shareKeyVfs` capability、admin socket、Relay API Key 自动轮换/过期、跨 Portal pending Revoke、永久 tombstone、多 Portal、tailnet 专用 profile、远程 Consumer。全部按合同 §8 deferred。
2. **Portal listener**：Portal 顶级 Relay 页面管理 `/relay/`；公共 Provider 端点在 `/relay/v1/provider`（WS）、`/relay/v1/me` 与 `/relay/v1/links`（HTTP，自行校验 Relay API Key）。另起 `<stateDir>/run/vfs-relay.sock` 只挂 Consumer 的 `/v1/request`、`/v1/response/{consumerId}/{linkId}/{reqId}`、`/v1/health`。旧根路径返回 404。
3. **Relay API Key**：Relay 管理页按设备创建 `rak_...` Key；完整 Key 只显示一次，Portal 只存 SHA-256。`GET /relay/v1/me` 返回设备身份；`/links` 与 WS 都用这把 Key。Relay 不再有第二层设备凭证。
4. **Link store**：`vfs-relay-links.json` + `vfs-relay-links.initialized`，atomic+fsync；Revoke tombstone 保留 30 天；未登记不 claim；同 owner 幂等，不同 owner 409。
5. **CLI**：Portal 仓库 `lib/vfsc-cli.mjs` + `bin/vfsc`；`$HOME/bin` 安装；默认 stateDir `~/.clawdy-portal`，测试用临时 `PORTAL_STATE_FILE`；Unix socket 无 transport auth；key store 0700/0600 atomic+fsync。
6. **App**：新包 `io.nekohasekai.sfa.vfs.relay`，独立 `VfsRelayRuntime`/`VfsRelayState`；复用现有 source 的 stat/list/read 与 FGS 外壳；绝对路径和分页在新适配层完成，**不改** 旧 `VirtualDirectorySource` 签名和旧 VFS 路由。`SHARE_KEY_VFS` build flag 默认开启，API21 flavor 隐藏。
7. **App Relay Server 配置**：Settings → VFS Relay Servers 保存本地列表（完整 `/relay/v1` URL + Relay API Key，Keystore 加密）；设备身份由 `/me` 返回，不再复用 MCP config 或本地随机 deviceId。Test connection 只验证 URL/API Key/device，不创建 Link、不打开 Provider WS。
8. **Scope v1**：`app.data.*`、`app.files`、`app.workspace`、`user.selected`、`all`；`all` 不含 `user.selected`，硬排除物理 `vfs/` 与 `conductor/`。Recommended=app.data.*；Everything=固定 scope；Customize 全选/逐项。
9. **Pairing 与连接**：16 字符 Crockford、5 分钟、单次；New code 同 Share Key；无手动 Connect/Stop。至少一个 active Share 时自动连接；最后一个 Share 撤销后自动关闭；App 重启仅在仍有 active Share 时重连。Revoke=tombstone；数据请求只凭 Share Key，不因 pairState 阻断。
10. **Wire/crypto**：以参考文档附录 A 为 source of truth；Kotlin 与 Node 必须逐字节复现 A.1-A.6；AAD 字段顺序、cursor wire、at-rest AAD 不得自行改。

## 实现顺序

1. Portal：Relay API Key + link store + WS/register + Unix consumer + CLI pair/list/read；假 Provider 测试。
2. App：crypto/store/pairing + Relay client + source 适配 + 最小 Share UI；JVM 测试。
3. 联调：本地 Portal + CLI + App debug；再真机 + Mini；最后 Release CI。
4. 发版：按 [`docs/versioning.md`](versioning.md) 取下一个 `WONDER_BUILD`，五步收尾。

## 证据

| 项 | 证据 |
|---|---|
| 合同/参考拆分 | commit `b47788f` |
| Portal 侦察 | server.mjs relay listener、handleRequest/handleUpgrade、hooks.mjs、install-launchd.sh（历史行） |
| App 侦察 | VirtualDirectoryProtocol.kt、VfsSharingService.kt、SettingsScreen.kt、Navigation.kt、McpRuntime.kt（历史行；旧类已删除） |
| Portal 实现 | `clawdy-portal` `319f000`；`pnpm check` 187/187；部署 `~/.clawdy-portal` 成功；Relay 页与 CLI 已去掉 Provider 应用名/操作路径；`vfsc links` 只列当前 Link，旧本地 key 隔离 7 天后清理 |
| App 实现 | WonderSing `dev`；B8 已发布：单次 read 最多 16 KiB。B7 基线：Paired 与新 code 共存、移除冗余 WS ping、框架 Sparkles、`request_slow` |
| 旧路径清理 | WonderSing `099a6bf`：删除旧 vfs provider/consent/MCP tool/flag，保留 Relay 复用的只读 source；JVM 830 → 681。Portal `3c91b21`：删除 vfsd、`/vfs/provider`、VFS MCP 工具，job 改为本机 `/work`；Portal 208 → 187，lint 通过，已部署 `~/.clawdy-portal`，`vfsc status` → socket/relay ok |
| CLI | `vfsc`（Portal commit `3fa2f48`，16 KiB 分块）；已拷到 `~/.clawdy-portal/lib/vfsc-cli.mjs`。B7 基线 `9bb7975`：`--link`、`links`、`status --probe`、`read --offset`、`get --force` |
| 真机 E2E | B3 已跑通新 Relay API Key 与 Link 登记；B8 待真机 pair/list/read/Revoke/自动连接/离线/重启/Doze，以及静止网络下默认 read 与 500 KB+ get；优先用 `app.data.diagnostics` 留证 |
| Release | B8 已发布：`v1.15.0-alpha.13-wonder.B8`，commit `7c775c57`；APK 35,298,486 B，sha256 `138210eafdf94fef3bd0027f1c8d4bcd14f9087be0a694159643a3b532f18825`；Test 46346363287、Release 46346720845、notify 46347528253。B7 基线：`v1.15.0-alpha.13-wonder.B7`，commit `81d6c45`；APK 35,298,482 B，sha256 `b9c14ee457c3d963142ac36c363100753afb1e01777f479703f1b0b1a47770e9`；Test 46273328552、Release 46273677758、notify 46274339131；Portal `9bb7975` 已部署。B6 基线：`v1.15.0-alpha.13-wonder.B6`，commit `7a9daba`；APK 35,297,542 B，sha256 `5249af99d2f8c0b6b446e5681b1039b7101a9ef90fd3c8aae02cf8805bfc0a3f`；Test 46266855141、Release 46267214724、notify 46268105404；Portal `b49d1e3` 已部署。B5 基线：`v1.15.0-alpha.13-wonder.B5`，commit `912aa26`；APK 35,296,146 B，sha256 `4bb13e451033ff7a603851a0a6238505c11e5cf6c52e428c7539a79892956a5f`；Test 46252776594、Release 46253139551、notify 46253810812。B4 基线：`v1.15.0-alpha.13-wonder.B4`，commit `32a5aed`；APK 35,288,022 B，sha256 `4aca2e00f32fbf7ec5602079ab481a790294a3f6f5fd02f6ec4a664c61ad96d7`；Portal `319f000`；Test 46242118610、Release 46242475281、notify 46243130580。B3 基线：`v1.15.0-alpha.13-wonder.B3`，commit `bf45e5d`；APK 35,282,674 B，sha256 `a8d903f348eb364650091ef5436b02a3b9b6c9b4a259849df0b00015538aca9f`；Portal `7820547`；Test 46161691887、Release 46162061609、notify 46162912442。B2 基线：`v1.15.0-alpha.13-wonder.B2`，commit `29fb38e`；APK 35,285,230 B，sha256 `40fa0e4d4e619b077279b0bdf65cba117123a78205f124aeac9eafad4cb51763`；配对卡片 Copy/Refill 单行、倒计时独立。B1 基线：`v1.15.0-alpha.13-wonder.B1`，commit `f11b061`；APK 35,285,166 B，sha256 `e8ddf9a68625a0e8eee19f2856accc0db8c631eba57bcc3ff4d5ab8d59235507`；状态栏高度恢复、Relay 卡操作/Link Stop/Refill。B0 基线：`v1.15.0-alpha.13-wonder.B0`，APK 35,282,314 B，sha256 `7fcff74b870a5f451cc85c9aaecb6b3f63a8a475d5ccb875417ff69860ea5f0a`；Link 即时创建。 |

## 风险

- Portal 生产部署会影响现有服务；先在临时 stateDir/端口联调，部署前单独确认。
- VFS 功能入口只在首页 Dashboard 卡片，Relay 配置只在 Settings；旧 VFS access 页面与状态条已删除，新 VFS 不读取旧 VFS 的 Share/连接状态。
- cursor/1 MiB 页与绝对路径适配是 App 侧最大实现风险；先写 JVM 测试再写 UI。
- Relay API Key 只保存在本地 Keystore；Test connection 和自动连接都只访问配置的完整 `/relay/v1` base。

## v1 已知限制

- `app.data.proxy_groups`（UI 名 Proxy groups，root `/appdata/proxy-groups`）
  目前固定 `{"available":false,"groups":[]}`：Conductor group state 在 ViewModel 内，
  没有全局源；v1 已从可创建 scope 中隐藏，旧名 `app.data.groups` 不保留别名。
- 真实 Keystore 只有编译 + fake cipher JVM 测试；等真机安装后验证。
- Egress 的 `VpnService.protect`/underlying DNS 只有注入测试；VPN on/off、per-app include、规则切换需真机 E2E。
- 重复 JSON 键由 kotlinx 宽松解析；不作为 v1 阻塞。
- 创建 Link 后 Relay 注册失败会显示在 Link 卡片；重试仍受 Portal 限速约束。
- 跨 Portal pending Revoke、永久 tombstone、Relay API Key 自动轮换、admin socket 均为 post-v1。

- AR：隐藏旧 VFS access；首次进入不自动选 Portal；文案改为 paired client / a Portal，并说明 Portal 只转发加密数据。

- AS 及更早的共享凭证模型已退役；当前 Portal 按设备签发 Relay API Key，管理页只显示设备与 API Key ID，App 只保存 Relay API Key。
