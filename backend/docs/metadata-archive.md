# 元数据删除归档（GC 钩子 + 冷存储 + 查询）

数据面的 liveness GC 在物理删除 retired incarnation 或已删除 cid 之前，把即将消失的 slot 元数据登记到数据库 outbox；事务提交后再由 GC 在事务外把事件追加到热日志或清理身份记录，避免文件 I/O 与幽灵记录。跨月后把整月日日志合并并用 7z 压成冷归档。控制面通过 session 认证的只读端点按身份查询这些删除记录。归档**不是**周期性活跃 slot 快照：只在 GC 真正删除时产生记录，且账号/cid 删除时在事务提交后清理归档中的对应身份记录。

## 1. 记录内容

每条删除事件保存被 GC 回收前的 slot 元数据：

| 字段 | 来源 | 说明 |
| --- | --- | --- |
| `userId` | `cid_liveness.user_id` | |
| `cid` | `cid_liveness.cid` | |
| `sid` | `slot.sid` | |
| `version` | `slot_version.version` | incarnation 内的公开版本号 |
| `incarnation` | `slot.incarnation_id` | 被回收的 incarnation |
| `size` | `slot.size` | 当前版本大小 |
| `updatedAt` | `slot.updated_at` | 毫秒时间戳 |

同一批记录的 slot 按 `(userId, cid, sid)` 排序。事件时间 `archivedAt` 由归档服务在写入时取当前 UTC 时间。

## 2. 二进制格式（版本 2）

所有整数都是**大端序（big-endian）**，定义与读取逻辑在 `MetadataJournalFormat`。热日志与冷归档里的月日志使用同一格式。

```text
文件头（16 字节）:
  byte[4]  magic                    "SSMA"
  uint16   version                  2
  uint16   reserved                 0
  int64    baseEpochMillis          基准时间（UTC epoch 毫秒）

记录（首尾相接，无分隔符）:
  uint8   type                      1 = 删除事件
  int64   archivedAtOffsetMillis    archivedAt - baseEpochMillis（有符号，允许早于基准）
  uint32  payloadLength
  byte[payloadLength] payload
  uint32  crc32c                     对 type + archivedAtOffset + payloadLength + payload 的 CRC32C

payload:
  uint32 slotCount
  重复 slotCount 次:
    uint16 userIdLength   + UTF-8 userId
    uint16 cidLength      + UTF-8 cid
    uint16 sidLength      + UTF-8 sid
    int64  version
    int64  incarnation
    int64  size
    int64  updatedAtOffsetMillis   slot.updated_at - baseEpochMillis（有符号，可早于基准）
```

- 基准时间：日文件是当天 `00:00 UTC`，合并后的月文件是当月 1 日 `00:00 UTC`。
- 没有记录结束标记；读取到文件尾结束。
- 版本不符、magic 不符、payload 越界、CRC 不匹配都视为损坏并抛 `CorruptMetadataArchiveException`；文件头不足 16 字节在冷归档/严格读取时同样视为损坏。
- `MetadataJournalFormat#scan(Path, boolean allowIncompleteTail, Consumer<Sample>)` 是流式读取：不把整个文件读入内存，只保留逐条事件。`allowIncompleteTail=true` 仅用于热日志崩溃恢复，容忍文件尾写了一半的记录或文件头；冷归档读取传 `false`。
- 兼容 `f8f44db` 之前的 v1 快照日志：v1 是 8 字节 base 头加 `flag(0=完整/1=复用上一条) + uint32 sampleOffset + [length + payload]`，不含 magic/CRC。读取端自动识别 v1 并解码（含 1 号 flag 复用上一条 slot 列表）；`openForAppend` 遇到 v1 会先流式重写为 v2 再追加，过滤/清理时会把它改写成 v2。`isLegacyFormat` 通过 magic 判定。
- `MetadataJournalWriter#openForAppend` 打开热日志时校验已有内容并截掉尾部残片；`append(archivedAtMillis, slots)` 总是写完整事件（不做「与上一条相同」压缩），并在返回前 `force` 落盘；outbox 消费成功后才删除对应数据库事件，失败则下轮用同一 `archivedAt` 快照幂等重试。

## 3. 写入路径与目录

目录布局（根目录由 `slotsync.metadata-archive.directory` 指定，所有时间边界为 UTC）：

```text
hot/YYYY-MM/YYYY-MM-DD.bin   热日志：当天的删除事件，基准为当天 00:00 UTC
cold/YYYY-MM.7z              冷归档：整月合并日志，唯一归档条目 YYYY-MM.bin，基准为当月 1 日 00:00 UTC
work/                        合并/压缩/过滤临时文件
cache/YYYY-MM.bin            冷归档解压缓存
cache/YYYY-MM.bin.fingerprint 缓存对应冷归档的 `<size>:<CRC32C>` 指纹
.archive.lock                跨进程写锁
```

写入入口：

- `LivenessGc#reclaimIncarnation` 在确认 incarnation 仍 retired 后，于**同一个 GC 事务**内调用 `MetadataArchiveService#captureIncarnation` 捕获 slot 行，把 `DELETION` 事件（含槽位快照与固定 `archivedAt`）写入 `metadata_archive_outbox`，再执行 `purgeIncarnation`。事务回滚会一起回滚 outbox，不会在磁盘留下幽灵删除记录，也不会有重复事件。
- `LivenessGc#purgeIdentity` 在同一个 GC 事务内把 `PURGE` 事件写入 outbox，再删除 cid 身份数据；慢速重写/压缩不再持有 `cid_liveness` 行锁。
- `LivenessGc#flushArchiveOutbox` 在 GC 事务提交后消费 outbox：`DELETION` 调用 `MetadataArchiveService#recordDeletion` 追加事件，`PURGE` 调用 `MetadataArchiveService#purgeIdentity` 清理所有热日志与冷归档中的该身份记录；成功后按 `event_id` 删除整组 outbox 行，失败则保留按原顺序下轮重试。事件快照固定了 `archivedAt`，重复投递不会产生不同的归档时间。
- `purgeIdentity` 过滤热日文件的临时文件位于 `work/<day>.bin.purge`，无论成功/失败/结果为空的 `finally` 中都会删除；冷归档过滤临时文件同样在 `finally` 清理。
- 归档默认关闭（`enabled=false`）；启用后 `MetadataArchiveScheduler` 在启动时校验 7z、补归档停机跨过的月份并清理，之后按小时扫描归档/清理。

## 4. 月度归档

`MetadataArchiveService#finalizeMonth(YearMonth)` / `finalizeCompletedMonths`：

1. 关闭该月仍打开的日写入器；
2. 读取**已有的该月冷归档**和全部热日文件（按日期顺序），合并时按 `archivedAt` 排序并去掉完全重复的事件，重新写出 `work/YYYY-MM.bin` —— 因此重试/时钟回拨/部分热文件残留不会用子集覆盖已有冷归档；
3. 调用 7z 生成临时归档，成功后原子改名/替换为 `cold/YYYY-MM.7z`；
4. 归档成功后才删除热日文件和空月目录，并清理该月缓存；
5. 任一步失败都会保留热文件与旧冷归档，下一轮重试；单月失败不影响 `finalizeCompletedMonths` 处理其它月份。

`tierOf` 按热日文件 / 冷归档判定 `HOT` / `COLD` / `ABSENT`。所有会修改归档目录的入口持有 JVM 锁与跨进程 `.archive.lock` 文件锁；查询不持有写锁，冷缓存解压只使用独立的缓存锁。

## 5. 查询

入口：`GET /cp/v1/clients/{cid}/slots/{sid}/metadata-archive?before=&limit=`（session 认证，返回当前登录用户自己的记录）。

- `before`：可选 ISO-8601 时刻，包含边界；缺省为当前时刻。
- `limit`：1–200，默认 50。
- 响应：`{"items": [{"archivedAt","userId","cid","sid","version","incarnation","size","updatedAt"}], "total": N}`，按 `archivedAt` 倒序；本端点的 `total` 是本次 `items` 的条数（命中条数可能更大）。
- 查询流式扫描所有相关月份；热日志与冷归档都查，冷月按需解压到缓存后扫描，结果只保留最新 `limit` 条，内存占用不随归档大小增长。并发月度归档/清理删掉刚列出的热文件或冷归档时跳过该文件，不让查询因归档轮转而失败。
- 冷缓存按 `slotsync.metadata-archive.cold-cache-months`（默认 2）保留，当前查询月份加最近的其它月份，超出的缓存（及指纹文件）会被删除。缓存新鲜度由归档大小+CRC32C 指纹判定，不依赖 mtime；归档被替换/清理时删除旧缓存。

## 6. 生命周期与合规

- 保留期：`slotsync.metadata-archive.retention-days`（默认 90，0 表示不按天清理）。按 UTC 日文件结束/月归档结束时间判断，后台清理删除过期热日文件与冷归档及其缓存。
- 总容量：`slotsync.metadata-archive.max-bytes`（默认 0 表示不限制）。超过上限时从最老的冷归档开始删除；热点/当前数据可能仍超限并记录警告。
- 账号/cid 删除：GC 回收身份时在事务内登记 `PURGE` outbox，提交后调用 `purgeIdentity`，删除热日志与冷归档中的该身份记录（冷归档被重写或删除若为空），不会把 `userId/cid` 元数据无限保留。
- 工具链：运行环境需要外部 7-Zip 命令行（`7z`/`7za`，Windows 常见路径 `C:\Program Files\7-Zip\7z.exe`）。启用归档时启动自检缺失会直接失败；压缩/解压超时 30 分钟，stderr 会截断保留并写入错误信息；解压要求目标非空。

## 7. 配置

`slotsync.metadata-archive.*`（默认值内联在 `MetadataArchiveProperties`，模板由 `./gradlew generateConfigTemplate` 生成）：

| 键 | 默认值 | 说明 |
| --- | --- | --- |
| `enabled` | `false` | 是否启用 GC 归档与后台调度器 |
| `finalize-interval-ms` | `3600000` | 已完成月份归档扫描间隔 |
| `finalize-initial-delay-ms` | `60000` | 首次归档扫描延迟 |
| `prune-interval-ms` | `3600000` | 过期/配额清理间隔 |
| `prune-initial-delay-ms` | `120000` | 首次清理延迟 |
| `retention-days` | `90` | 归档保留天数，0 表示不限 |
| `max-bytes` | `0` | 归档目录容量上限（字节），0 表示不限 |
| `directory` | `./metadata-archive` | 归档根目录 |
| `cold-cache-months` | `2` | 冷归档解压缓存保留月份数（至少按 1） |
| `seven-zip-command` | `''` | 7z 可执行文件；留空自动探测 PATH 与常见安装路径 |
| `seven-zip-level` | `5` | 7z `-mx` 压缩级别（0–9） |

归档目录不在数据库内，需要纳入备份/磁盘配额；删除事件只在 GC 物理回收时产生，因此归档量取决于删除量而非活跃数据量。
