# 跨用户共享、写入归属与完整性

> issue #123。默认模型不变：cid 仅 owner 可访问；只有 owner 显式授权后，另一个已注册用户才能按实时授权记录访问。

## 1. 权限模型

授权对象是 `(owner_id, cid, grantee_id, client_id, sid_prefix)`：

- `client_id=''`：接收者的所有 OAuth 客户端及 WebUI 会话；指定 client_id 时，仅该公开 client_id 的 bearer token 可访问。
- `sid_prefix=''`：整个 cid；非空时按字面前缀匹配，不是通配符表达式。
- `can_read`：直读、列表、条件读、checkpoint/patch、历史、变更流。
- `can_write`：创建/更新 slot，隐含 read。
- `can_delete`：删除 slot，隐含 read，但不隐含 write。

策略读取/修改、共享设置、整个 cid 删除、版本删除和恢复保持 owner-only。未授权请求沿用既有 `cid_not_found` 拒绝形态，不额外暴露 owner 或空间内容。

### 实时撤销

每次数据面请求重新查询 `cid_share`，不依赖 token 中缓存的授权。owner 撤销后，下一次读/写/删/列表请求立即失败；已建立的变更流在下一次 heartbeat 返回 `fatal`（`access_revoked`）并关闭。前缀共享的变更流也只投递匹配的 sid。

### 同名 cid 消歧

一个接收者可能获得多个 owner 的同名 cid。缺省时，自己的 cid 优先；否则唯一共享 owner 自动选中，多个 owner 返回 `409 shared_cid_ambiguous`。SDK 设置 `owner`，对应请求头 `X-SlotSync-Owner`。owner 同时进入 SDK token/cache 存储作用域。

OAuth 同意页将已共享 cid 视为已存在 namespace，不要求接收者提交 policy 或创建同名空间；实际数据面仍逐请求检查 client、prefix 和权限。

## 2. 管理 API

WebUI 使用 session CP API；SDK 使用语义相同的 bearer DP API（GET 需 cid read，grant/revoke 需 cid write，且操作者必须是 owner）：

| 操作 | CP | DP |
| --- | --- | --- |
| 我收到的共享 | `GET /cp/v1/shared` | `GET /dp/v1/shared` |
| 某 cid 的授权列表 | `GET /cp/v1/clients/{cid}/shares` | `GET /dp/v1/clients/{cid}/shares` |
| 新增/更新授权 | `POST /cp/v1/clients/{cid}/shares` | `POST /dp/v1/clients/{cid}/shares` |
| 撤销 | `DELETE /cp/v1/clients/{cid}/shares/{shareId}` | 同路径的 `/dp` 形式 |
| 授权与跨用户写入审计 | `GET /cp/v1/clients/{cid}/shares/audit` | 同路径的 `/dp` 形式 |

grant 请求：

```json
{
  "email": "reader@example.com",
  "client_id": "",
  "sid_prefix": "public/",
  "read": true,
  "write": false,
  "delete": false
}
```

email 必须属于已注册用户；不允许向 owner 自己授权。相同五元组重复 grant 表示更新权限。grant/revoke 与审计写在同一 CP 事务内。

## 3. 数据面归属、配额与审计

- 所有共享数据仍写入 owner 的 `(owner_id, cid)` 物理 namespace，接收者自己的 token 只用于鉴权。
- slot_version 新增 `actor_id`：owner 自己写入时 actor=owner；共享写入时 actor=实际操作者。历史接口显示 `actor_id`，当前读取返回 `X-Actor`。
- 跨用户 WRITE/DELETE 写入 `sharing_audit`，记录 actor、owner、cid、sid、client_id 和版本；GRANT/REVOKE 同样可审计。
- 存储字节配额（user/cid）记 owner；请求体预检也先解析共享 owner，避免用接收者已用字节错误拒绝。速率限制继续记实际操作者。
- 条件写/删仍使用相同 `(incarnation, version)` ETag 和 412 重试语义，不区分 owner 或共享写入。

## 4. 版本完整性

当前读取新增：

- `X-Slot-SHA256`：64 位小写 hex；
- `Digest`：RFC 9530 `sha-256` structured digest；
- `X-Actor`：实际写入者。

版本列表增加 `actor_id`、`sha256`；内容已回收时摘要为空。历史内容读取也返回相同响应头。

```text
GET /dp/v1/clients/{cid}/slots/{sid}/integrity
GET /dp/v1/clients/{cid}/slots/{sid}/integrity?version=7
```

返回 `algorithm=sha-256`、hex 摘要、字节大小、`(incarnation, version)` 和 `actor_id`。SDK `verify(sid, expectedSha256?)` 重新读取当前字节并同时校验服务端元数据和可选的已知正确摘要；`verifyAll()` 验证当前 cid 全部 slot；`integrity(sid, version?)` 获取指定版本元数据。

### 威胁模型与迁移

SHA-256 用于发现**意外损坏、截断、错误缓存或服务端元数据不一致**。它不是数字签名：如果攻击者已控制服务端并能同时修改内容和摘要，此机制无法防御。需要抵抗恶意服务端的场景应另行引入客户端签名/透明日志。

旧版本不做停机回填。摘要在读取当前值、历史页或 integrity 端点时按需计算；迁移只补充历史版本的 actor=owner。因此已有数据的元数据和行为保持兼容。
