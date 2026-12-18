# 元数据快照归档（冷判定 + 自动取回）

数据面每 5 秒采集一次当前活跃 slot 的元数据，按天写入热日志；跨月后把整月日日志合并成一个二进制文件，再用 7z 压成 `cold/YYYY-MM.7z`。查询任意历史时刻时，服务会自动判断该月份在热层还是冷层，冷层按需解压到缓存后读取。

## 1. 记录内容

每次采样记录全量活跃 slot（`slot_incarnation.retired = 0`）的当前状态：

| 字段 | 来源 | 说明 |
| --- | --- | --- |
| `userId` | `cid_liveness.user_id` | |
| `cid` | `cid_liveness.cid` | |
| `sid` | `slot.sid` | |
| `version` | `slot_version.version` | incarnation 内的公开版本号，不是内部自增 id |
| `incarnation` | `slot.incarnation_id` | 与现有 `SlotMeta` 使用的 incarnation 标识一致 |
| `size` | `slot.size` | 当前版本大小 |
| `updatedAt` | `slot.updated_at` | 毫秒时间戳 |

采样时整个列表按 `(userId, cid, sid)` 排序，保证相同内容在不同进程/数据库返回顺序下也能被判定为「与上次相同」。

## 2. 二进制格式

所有整数都是**大端序（big-endian）**，文件内没有分隔符、没有文字注释、没有 magic/版本字符串。格式定义与读取逻辑在 `MetadataJournalFormat` 中，热日志和冷归档里的月日志使用同一套格式。

```text
文件头（8 字节）:
  int64 baseEpochMillis           基准时间（UTC epoch 毫秒）

记录（首尾相接，无分隔符）:
  uint8  flag                     0 = 本次采样与上一条数据不同，后面带新数据
                                  1 = 与上一条数据完全相同，没有 payload
  uint32 sampleOffsetMillis       采样时间 - baseEpochMillis
  flag == 0 时紧跟:
    uint32 payloadLength
    byte[payloadLength] payload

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
- flag=1 的记录只有 5 字节：1 字节 flag + 4 字节采样时间 offset。
- flag=0 的记录先写新采样时间与新全量 slot 列表（不是增量 diff）。
- 没有记录结束标记；读取到文件尾结束。

### 读取逻辑（与代码逐条对应）

`MetadataJournalFormat#read(Path)` 的解析步骤：

1. 读 8 字节得到 `baseEpochMillis`；文件不足 8 字节时视为空文件。
2. 循环读取记录：
   - 读 1 字节 `flag` 和 4 字节 `sampleOffsetMillis`；
   - `flag == 1`：复用上一条记录的 slot 列表；若前面没有任何记录则视为损坏并停止；
   - `flag == 0`：读 4 字节 `payloadLength` 和 payload，解出 slot 列表；
   - 任一 flag 不是 0/1、长度越界或 payload 不足都视为损坏并停止。
3. 时间为 `baseEpochMillis + sampleOffsetMillis`；slot 的 `updatedAt` 为 `baseEpochMillis + updatedAtOffsetMillis`。
4. 只保留完整解析到记录边界的部分（`Journal.validBytes`）。进程崩溃可能留下半条记录，追加写入前由 `MetadataJournalWriter` 截断尾部残片。

`MetadataJournalWriter#openForAppend` 会先按上述逻辑读一遍已有日文件：恢复上次的 slot 列表用于下一条 flag 判定，并截掉尾部残片；文件不足 8 字节时重写文件头。

## 3. 热 / 冷判定与月度归档

目录布局（根目录由 `slotsync.metadata-archive.directory` 指定，所有时间边界为 UTC）：

```text
hot/YYYY-MM/YYYY-MM-DD.bin   热日志：当月每天的采样，基准为当天 00:00 UTC
cold/YYYY-MM.7z              冷归档：整月合并日志，唯一归档条目 YYYY-MM.bin，基准为当月 1 日 00:00 UTC
work/                        合并与压缩临时文件
cache/YYYY-MM.bin            从冷归档解压出的月日志缓存
```

`MetadataArchiveService#tierOf(YearMonth)` 的判定顺序：

1. 该月还有热日文件 → `HOT`；
2. 没有热日文件但存在 `cold/YYYY-MM.7z` → `COLD`；
3. 两者都没有 → `ABSENT`。

归档时机（`MetadataArchiveService#finalizeCompletedMonths`）：

- 每次采样发现跨入新的 UTC 月份时，先归档更早的月份；
- 启动完成（`ApplicationReadyEvent`）时补扫，补齐停机期间跨过的月份；
- 默认每小时再扫一次，用于重试失败或清理残留。

单月归档流程（`finalizeMonth`）：

1. 关闭该月仍打开的日写入器；
2. 按日期顺序读所有日文件，逐条写入 `work/YYYY-MM.bin`，合并时重新按「与上一条是否相同」写 flag（因此跨日重复也会变成 flag=1；合并文件第一条总是 flag=0）；
3. 调用 7z 生成 `work/YYYY-MM.7z.tmp`，成功后原子改名/替换为 `cold/YYYY-MM.7z`；
4. 归档成功后才删除热日文件和空的月目录，并清理该月缓存；
5. 任一步失败都会保留热文件，下一轮重试；采样路径不会因为归档失败而中断。

## 4. 自动取回

入口：`MetadataArchiveService#snapshotAt(Instant)`，语义是「不晚于给定时刻的最后一次采样」。

1. 枚举所有有热日志或有冷归档的月份，从近到远；
2. 跳过晚于目标时刻的月份；
3. 热月直接从后往前回放日文件；
4. 冷月按需解压 `cold/YYYY-MM.7z` 中唯一的 `YYYY-MM.bin` 到 `cache/YYYY-MM.bin` 后回放；
5. 当前月找不到早于目标时刻的记录时继续向前一个月；如果某月同时有热日志和冷归档，先查热日志再回退冷归档；
6. 返回完整 slot 列表（flag=1 已由读取逻辑继承上一条列表）。

冷缓存按 `slotsync.metadata-archive.cold-cache-months`（默认 2）保留：当前取回月份加最近的其它月份，超出的缓存文件会被删除；归档替换了某月文件时会删除该月旧缓存。

## 5. 配置

`slotsync.metadata-archive.*`（默认值内联在 `MetadataArchiveProperties`，模板由 `./gradlew generateConfigTemplate` 生成）：

| 键 | 默认值 | 说明 |
| --- | --- | --- |
| `enabled` | `true` | 是否注册 5 秒采样与月度归档调度器 |
| `interval-ms` | `5000` | 采样间隔 |
| `initial-delay-ms` | `5000` | 首次采样延迟 |
| `finalize-interval-ms` | `3600000` | 已完成月份归档扫描间隔 |
| `finalize-initial-delay-ms` | `60000` | 首次归档扫描延迟 |
| `directory` | `./metadata-archive` | 归档根目录 |
| `cold-cache-months` | `2` | 冷归档解压缓存保留月份数（至少按 1） |
| `seven-zip-command` | `''` | 7z 可执行文件；留空自动探测 PATH 与常见安装路径 |
| `seven-zip-level` | `5` | 7z `-mx` 压缩级别（0–9） |

运行环境需要安装 7-Zip 命令行（`7z` 或 `7za`，Windows 常见路径 `C:\Program Files\7-Zip\7z.exe`）。仓库构建没有引入 LZMA/XZ 的 Java 依赖，归档直接调用外部 7z。

## 6. 容量估算

5 秒一次即每年 6,307,200 次采样。若内容全部不变，每秒记录只有 5 字节，原始月文件全年约 31.5 MB；7z 之后会更小。内容变化（flag=0）时额外写入整个 slot 列表：每个 slot 约 38 字节固定字段加三段 id 字符串长度。按默认 `-mx=5` 压缩，目标量级在一年 80 MB 左右；变化频繁时按实际变更量增长。

采样范围是「当前活跃 slot」的全量快照，因此单次 `/dp/v1` 列表查询的规模决定单条 flag=0 记录的大小。归档目录不在数据库内，需要纳入备份/磁盘配额。
