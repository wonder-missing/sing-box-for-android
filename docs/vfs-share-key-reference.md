# Share Key VFS 参考设计

状态：v1 参考（2026-11-28）。本文件补充线协议、边缘状态与测试向量；**不作为实现门槛**，与 [v1 合同](vfs-share-key.md) 冲突时以合同为准。
v16 及更早的认证设计在 [`archive/vfs-share-key-reference-v16.md`](archive/vfs-share-key-reference-v16.md)；任务不涉及那套退役设计时不要打开。

## 1. 认证模型

- **Relay API Key**：Relay 管理页按设备创建，`rak_` + 32B base64url；完整 Key 只在创建时返回一次，Relay 只存 SHA-256。每台设备一把，用于该设备经过 Relay。
- **设备身份**：App 用 Relay API Key 调 `GET /relay/v1/me`，取得 `{relayId,deviceId,name,apiKeyId}`。Relay 不保存 App 的 Share 数据密钥。
- **数据授权**：Share Key 只在 App 与 CLI 两端；Relay 只转发 AEAD 密文。
- **本地 Consumer**：Unix socket 或 loopback 免 Relay API Key；公网/隧道 Consumer 后置。
- **没有第二层设备凭证**：Relay 只按 Relay API Key 认证设备。

## 2. 线协议

### 2.1 Relay 管理面（门户登录）

| 入口 | 说明 |
|---|---|
| `GET /relay/api` | `{relay:{id,url,createdAt},devices:[...],links:[...]}` |
| `POST /relay/api/devices` | `{name}` → `201 {device,apiKey}`；完整 Key 只返回一次；要求同源 |
| `DELETE /relay/api/devices/{deviceId}` | 撤销设备、tombstone 它的 Links、关闭 Provider WS（4414）；要求同源 |

设备项字段：`deviceId/name/apiKeyId/createdAt/lastUsedAt/revokedAt`。

### 2.2 Provider 面（Bearer Relay API Key）

| 入口 | 说明 |
|---|---|
| `GET /relay/v1/me` | 返回 `{relayId,deviceId,name,apiKeyId}` |
| `POST /relay/v1/links` | `{linkId}`；同 owner 幂等，不同 owner `409 LINK_OWNED` |
| `GET /relay/v1/provider` | WS 升级；一条连接复用多个 Link |

Provider WS 控制帧：
- `register {controlId,linkId,deviceId,generation}`；generation 抢占，旧连接 `4404`。
- `unregister {controlId,linkId,reason}`；`revoked` 写 tombstone，`shutdown` 置 offline。
- `pair {controlId,linkId,state,pairEpoch,pairId?,ttlSeconds?}`。
- `ping/pong`；数据 envelope 原样转发；`pair-error`/`link-error` 按 `(consumerId,linkId,reqId)` 回 consumer。

Close codes：`4414` 设备撤销、`4404` replaced、`1001` 进程 shutdown。

### 2.3 Consumer 面（本地）

- Unix socket `<stateDir>/run/vfs-relay.sock`，目录 0700、socket 0600；无 transport auth。
- `GET /v1/links` 返回当前 active Links（`linkId/deviceId/createdAt`）；`vfsc links` 用它过滤本地旧 key；旧 key 先隔离 7 天，仍在列表外才自动删除。
- `POST /v1/request` → `202 {reqId}`。
- `GET /v1/response/{consumerId}/{linkId}/{reqId}` 60 秒 long-poll，超时 `204`。
- 公网 listener 不挂 Consumer；普通 HTTP 的 `/relay/v1/provider` 回 `426`。

## 3. Pairing 与数据加密

- Pairing Code：16 字符 Crockford base32，大小写不敏感，5 分钟、单次；code 不落盘。
- `pairId = base64url(HKDF-SHA256(codeASCII, salt=linkId_raw, info="wsvfs/pair/id", 16))`。
- `K = HKDF-SHA256(secret, salt=linkId, info="wsvfs/v1")`；每请求 32B `clientNonce`，派生 `Kreq/Kresp`。
- AES-256-GCM；AAD 绑定 `v/op/linkId/reqId/clientNonce/ts/iv/direction`；timestamp ±5 分钟，nonce 去重。
- 预览 `read` 请求 ≤1 MiB，单个响应最多 16 KiB 文件字节，用
  `nextOffset`/`eof` 续读。`get` 是二进制流，一块 256 KiB，
  发送队列最多两块。Relay 不按分钟限额。`list` 页
  ≤1 MiB/10k entries，cursor 绑定
  link/path/limit。`get` 写临时文件，sha256 校验后 rename。
- At-rest AAD：
  - Share secret：`v1|<shareId>|secret`
  - Relay API Key：`v1|relayServer|<localServerId>|apiKey`

## 4. 状态文件（Portal）

都在 `<stateDir>`，0600、atomic+fsync、各自独立锁：

- `relay.json`：`{v:2,id:"rl_"+16B b64url,createdAt}`。
- `relay-api-keys.json`：`{v:1,keys:[{relayId,deviceId,name,apiKeyId,apiKeyHash,createdAt,lastUsedAt?,revokedAt?}]}`；只存 API Key hash。
- `relay-api-keys.initialized`：marker；store 缺失而 marker 在 → 503。
- `vfs-relay-links.json`：`{v:1,initializedAt,links:[{linkId,relayId,deviceId,createdAt,revokedAt?}]}`；tombstone 保留 30 天。
- `vfs-relay-links.initialized`：marker。

## 5. 错误与验收

用户可见错误：`NOT_PAIRED`、`CODE_INVALID`、`CODE_EXPIRED`、`CODE_CONSUMED`、`LINK_PAUSED`、`PROVIDER_OFFLINE`、`PAIR_WARMING`、`LINK_UNKNOWN`、`LINK_REVOKED`、`RELAY_UNREACHABLE`、`RATE_LIMITED`、`TOO_LARGE`、`PERMISSION_LOST`、`PROTOCOL_ERROR`。每条都要给下一步动作。

P0 向量（HKDF/AAD/AES-GCM/cursor/at-rest）由 Kotlin `RelayCryptoTest` 与 Portal `tests/vfs-relay.test.mjs` 守护；Kotlin/Node 必须逐字节一致。
