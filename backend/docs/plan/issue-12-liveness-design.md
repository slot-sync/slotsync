# Issue #12 设计稿：数据面 liveness 表替换墓碑删除链

> 状态：**已实现（2026-12-12）**。schema/锁/错误码是实现注记，不是契约；
> 实现中定下的细节见 §12。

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
  → `storage/LivenessStorageIT`
- **B1-B8**：GC 轮次（死 cid 清干净、只读存活结构、活 cid 不动、账号级、有界收敛、重建、配额上界、身份不复用）
  → `gc/LivenessGcIT`
- **C1-C6**：并发（删除后落库、写 vs 父删、并发 PUT/DELETE、双删、序列化失败注入、重试重查权威）
  → `storage/LivenessConcurrencyIT`
- **D1-D4**：协议级（curl）→ `scripts/issue-12-protocol-check.sh`（需运行中的应用 + cid scope token）
- **E1-E5**：迁移（前置检查、空/有数据迁移、旧 slot 可读、约束生效、单向说明）
  → `storage/LivenessMigrationIT`

> 真库测试由 `SLOTSYNC_TEST_MYSQL_URL` 开关；CI 用 MySQL service container 跑，
> 本地不设变量时整类跳过。

## 10. ✅ 已确认（bcw222，2026-12-11）

1. **`cid_id` 从哪来**：控制面在 **cid 创建时生成并落库**（`client_namespace` 加 `cid_id`）；dp 只记录派生副本。
2. **版本号语义**：全局自增是**写入热点**，正是本 issue 要移除的——版本改 **per-incarnation**；
   **客户端的版本比较必须带上 incarnation id**（避免重建冲突）。需要 DB 迁移。
3. **`409 slot_deleting`**：issue 要求删掉，忽略。
4. **迁移前置检查**：启动时发现孤儿就**清理**（不中止）。
5. **`slot_heat`**：历史数据**要迁移**（连同孤儿清理和新 GC 一起）。
6. **账号级删除**：不需要枚举 `cid_id`——GC 扫 dp 的 cid，**cp 里已不存在的就回收**（负极性）。

### 剩余待定

- `slot_heat` 改造后的寻址细节：**已定**，按 `(incarnation_id, day)` 键控；存量行由
  `LivenessBackfill` 回填 `incarnation_id`（V9 同时拆掉旧主键）。

## 11. 实施顺序

1. ✅ 对齐 6 个不确定点（已完成）。
2. ✅ **cp schema**：`client_namespace` 加 `cid_id`，创建 cid 时生成（V6）。
3. ✅ **dp schema**（V7/V8/V9）：`cid_liveness` + `slot_incarnation` + 数据行按 incarnation 键控 + FK RESTRICT。
4. ✅ 迁移：孤儿清理 → 回填 → 加约束 → 删 `deletion_tombstone`（cp V7；单向，回滚靠备份）。
5. ✅ 写路径 / slot 删除 / GC（`JdbcSlotStorage`、`LivenessStore`、`LivenessGc`）。
6. ✅ A/B/C/E 用真库集成测试（`*Liveness*IT`），D 用 `scripts/issue-12-protocol-check.sh`（curl）。

## 12. 实现注记（2026-12-12）

### 12.1 锁与序列化点

- 锚行用 **`cid_liveness` 的 `(user_id, cid)` 行**：写、retire、GC 回收都先 `SELECT ... FOR UPDATE`
  锁它。同一 cid 串行、不同 cid 并行；GC 的跨 cid 回收只锁各自那一行。
- `slot_incarnation` 的「解析或新建」在锁内完成；`retired=0` 的 live 行在 `(cid_id, sid)` 内
  由这层锁保证至多一个（没有额外唯一索引，因为 MySQL 无法对「条件唯一」建键）。

### 12.2 incarnation 编号

- `incarnation` 直接取新建行的自增 `id`（全局单调、删除后不复用）。
- 没有用设计注记里的 `max+1`：retired 行被 GC 删掉后 `max+1` 会复用编号，
  破坏「`(cid_id, sid)` 内单调」。

### 12.3 同名 cid 删除再注册

- 库里旧身份的 `cid_liveness` 行可能还在等 GC，而控制面已经给了新 `cid_id`。
  写路径在锁内**再问一次控制面**：控制面已换身份 → 旧身份确定已死，就地清掉它的数据
  （子 → 父），再把 liveness 行换成新身份；控制面仍返回库里的旧身份 → 说明本次读到的是
  过期答案，继续用库里的。GC 的删除也在事务内复核，避免误删重新注册后的新身份。

### 12.4 迁移与回填

- V9 只拆旧主键、加唯一键/索引，`incarnation_id` 保持可空：Flyway 先跑、`LivenessBackfill`
  再回填，老库启动时不能假设列已有值。老库里的孤儿 slot 由回填直接清理（启动即清理）。
- 回填遇到「cp 已分配新 cid_id、dp 还是旧身份」时先回收旧身份再落新行，否则改
  `cid_liveness.cid_id` 会被 `slot_incarnation` 外键拒绝。

### 12.5 版本号（已实现）

- `slot_version.id` 仍是内部自增主键（checkpoint/delta 引用）；新增 `slot_version.version`，
  **每个 incarnation 内从 1 开始单调递增**，V11 迁移把存量行的版本回填为原全局 id（旧版本号不变）。
- `base_version` 同时从内部 id 改成同 incarnation 的公开版本号。
- 协议：PUT 返回 `{version, incarnation}`；GET/筛选/变更帧都带 `incarnation`；
  `ETag` / `X-*-Version` 用 `"<incarnation>:<version>"`。客户端比较 `(incarnation, version)` 元组。
- `409 slot_deleting`：按 §10.3 忽略，代码里本来就没有这个状态。

### 12.6 后续修正（2026-12-12 评论）

- **`slot_heat` 按名字聚合**：同一个 sid 删除后重建仍算同一个 slot，热力图不按 incarnation
  区分；V10 把表重建回 `(user_id, cid, sid, day)` 主键，同一名字/同一天的多行按 hits 求和。
  回收 incarnation 时不删热力；只有整个 cid 身份回收时才随身份清掉。
- **配额不提前释放**：retired 但尚未被 GC 回收的数据仍占物理空间，仍计入 `total_bytes`；
  GC 删掉后才下降（issue #12 B7）。
- **旧身份迟到写**：同名 cid 删除再注册后，一笔仍携带旧 cid_id 的写如果控制面已经返回新身份，
  直接 `404 cid_not_found` 放弃，绝不把旧数据写进新身份（B8）。

