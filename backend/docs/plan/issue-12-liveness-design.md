# Issue #12 设计稿：数据面 liveness 表替换墓碑删除链

> 状态：**草案，待评审**。本文先把模型、schema、迁移、测试映射和**不确定点**列清楚，
> 过目后再改代码。文档里的具体 schema/锁/错误码是「实现注记」，不是契约。

## 1. 要解决的问题（为什么墓碑链不闭合）

现在的删除链：控制面删 cid/账号 → 同事务写墓碑（`deletion_tombstone`）→ dp 的 `TombstoneGc`
异步清数据 → 复核残留 → 干净才删墓碑。

**孤儿窗口**：一个写已经读过 `client_namespace`（还没被删）、随后控制面删除提交、GC 扫过并
「复核干净」删掉墓碑、最后这个写才落库。此时墓碑没了、以后也没有任何一轮知道它，数据永远留
在库里——没有任何机制能回收它。

把窗口「加宽」（墓碑延迟删、TTL）不解决：那只是假设「检查到提交」有上界，而协议层没有上界。

## 2. 身份模型

- **cid**：用户给的名字（`cid`）**不是身份**。控制面在注册时分配一个稳定 id（`cid_id`），
  并是「它是否存活」的唯一权威。数据面把 `cid_id` 记在自己的行上，因此 GC 可以**在数据面
  本地枚举身份**、再逐个问控制面。
- **写路径仍然查控制面**：`client_namespace` 的检查每次写都做（含重试），它是 `404 cid_not_found`
  的来源；dp 的 `cid_liveness` 记录只是派生副本，不能替代这次检查。
- **sid**：用户给的名字也不是身份。数据面在首次写时分配一个 per-incarnation id；控制面永远不知道它。
- **后果**：同一个 cid 名字删掉再注册 → 新身份；旧数据不可能被挂到新身份上。

## 3. 不变量（来自 issue #12 正文）

1. 对任意 `(cid_id, sid)` 至多一个非 retired 的 incarnation。
2. 写事务内决定「加入当前 incarnation 还是新建」，与 slot delete 共享同一个序列化点。
3. 回收必须先拿到同一个序列化点。
4. slot delete 提交后，任何读路径都看不到 retired incarnation（与回收无关）。
5. cid/账号删除提交后，还能落库的写集合有界且不再增长。
6. 任何自动重试都必须**重新查**控制面权威（不能复用上一次的答案）。

> 实现倾向：用一个「锚行」由写事务锁定来满足 2/3（标准 `SELECT ... FOR UPDATE`），
> 具体用哪张表做锚行是注记。

## 4. Schema 草案（dp 库）

> 具体列名/类型/索引是实现注记。核心是「数据行按身份寻址 + 外键 RESTRICT 兜底」。

```sql
-- cid 身份与存活：cp 在注册时分配 cid_id；dp 记录派生副本供 GC 枚举。
CREATE TABLE cid_liveness (
    user_id    VARCHAR(64)  NOT NULL,
    cid        VARCHAR(128) NOT NULL,   -- 用户给的名字
    cid_id     CHAR(36)     NOT NULL,   -- cp 分配的稳定身份
    alive      TINYINT(1)   NOT NULL DEFAULT 1,
    created_at TIMESTAMP(6) NOT NULL,
    PRIMARY KEY (user_id, cid),
    UNIQUE KEY uk_cid_id (cid_id)
) ENGINE=InnoDB;

-- slot incarnation：sid 名字不是身份；每次删除后重建会开新 incarnation。
CREATE TABLE slot_incarnation (
    id          BIGINT AUTO_INCREMENT PRIMARY KEY,
    cid_id      CHAR(36)     NOT NULL,
    sid         VARCHAR(128) NOT NULL,
    incarnation BIGINT       NOT NULL,   -- (cid_id, sid) 内单调
    retired     TINYINT(1)   NOT NULL DEFAULT 0,
    created_at  TIMESTAMP(6) NOT NULL,
    UNIQUE KEY uk_incarnation (cid_id, sid, incarnation),
    KEY idx_live (cid_id, sid, retired),
    CONSTRAINT fk_incarnation_cid
        FOREIGN KEY (cid_id) REFERENCES cid_liveness (cid_id) ON DELETE RESTRICT
) ENGINE=InnoDB;

-- 数据行（slot / slot_version / slot_heat）改为引用 slot_incarnation.id；
-- 外键 ON DELETE RESTRICT，保证「还有子行时父行删不掉」。
```

> 现有 `slot` 的主键是 `(user_id, cid, sid)`；改造后 `slot` 以 `incarnation_id` 为主键/唯一键，
> `cid` 名字仅用于寻址解析。这是本 issue 里最大的表结构变化。

## 5. 写路径

1. 认证/限额照旧。
2. **查控制面** `client_namespace`（每次写，含重试）。
3. 在同一个 dp 事务里：
   - 取/建 `cid_liveness`（按 user + cid 名字）
   - 解析 `(cid_id, sid)` 的当前 incarnation；没有则创建
   - 写 slot 行/版本行/热力行
4. 事务提交前不释放锚行锁。

## 6. Slot 删除

同一 dp 事务内：把当前 incarnation 置 `retired=1`（幂等），子行保留到 GC 回收。
之后读路径一律解析不到该 incarnation。

## 7. GC

- **只枚举 `cid_liveness` / `slot_incarnation`，不扫数据行**。
- 逐个 cid_id 问控制面「还活着吗」。
- 死掉的：在一个 dp 事务里按「子 → 父」删除（外键 RESTRICT 会拒绝父行早删）。
- 失败（约束拒绝/死锁/锁超时）一律回滚、下轮重试——与「瞬时失败」同一套处理。

## 8. 迁移

1. **前置检查**：先把现有孤儿数据报出来（或清理），否则拒绝加约束。
2. 回填：给现有 (user, cid) 生成/取 cid_id；给现有 slot 建 incarnation。
3. 加约束。
4. 删 `deletion_tombstone`。
5. **单向迁移**：回滚只能靠备份恢复（cp 没有值、不能重建 dp；也不能假设客户端还留着数据）。

## 9. 测试映射

- **A1-A7**：dp 存储层（懒创建、幂等、并发解析、命名空间失败、retire、约束两条、级联顺序）
- **B1-B8**：GC 轮次（死 cid 清干净、只读存活结构、活 cid 不动、账号级、有界收敛、重建、配额上界、身份不复用）
- **C1-C6**：并发（删除后落库、写 vs 父删、并发 PUT/DELETE、双删、序列化失败注入、重试重查权威）
- **D1-D4**：协议级（curl）
- **E1-E5**：迁移（前置检查、空/有数据迁移、旧 slot 可读、约束生效、单向说明）

## 10. ⚠️ 待确认 / 不确定点

1. **cid_id 从哪来**：需要 cp 在注册时分配（`client_namespace` 加一列，或独立表）。这是 **W2 的 schema**，
   要同学确认由谁改、迁移怎么走。
2. **版本号语义**：issue 的 B6/D1 说「重建后 version 从 `1` 开始」。当前版本号是 `slot_version.id`
   的**全局自增**（protocol 明写「版本号 = slot_version.id」）。如果改成 per-incarnation 从 1 开始，
   是**协议变更**（SDK 的 ETag 比较要确认仍成立）。需要确认。
3. **`409 slot_deleting`**：issue 的 Doc changes 提到这个状态，但当前协议/实现没有。是保留、还是删除？
4. **迁移前置检查的策略**：发现孤儿是「报错中止」还是「先清再迁」？影响线上可行性。
5. **`slot_heat` 的归属**：热力表按 (user, cid, sid, day)，改造后走 cid_id + incarnation，
   历史热力数据要不要迁移？
6. **账号级删除**：issue 说 cp 删除「移除身份」；账号级是删该用户全部 cid_id 吗？dp 侧怎么枚举。

## 11. 实施顺序建议

1. 先定本文的 6 个不确定点（和同学/issue 对齐）。
2. 再动 schema（V5 迁移草案 + 前置检查）。
3. 然后改写路径/删除/GC。
4. 最后补 A/B/C/D/E 测试。
