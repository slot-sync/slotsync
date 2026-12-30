# 遥测数据点：变更流与存储（#19）

> 本文是 #19 的「数据点定义 + 探针位置 + 存储与查看 + 开销与保留」。
> 基线性能指标（HTTP 延迟/QPS/错误率/资源）与 Prometheus/Grafana 接线见
> [monitoring.md](./monitoring.md)，本文的序列全部挂在同一个 `/actuator/prometheus` 暴露面上。
> **只产出序列，不产出「建/不建」的结论**：`since` 游标与 write-behind 是否值得做，是拿到数据之后的人工判断。

## 1. `since` 恢复游标：三个数据点

要回答的问题是「重连后全量元数据对账到底贵不贵」。成本 = N × 对账耗时 × 重连频率。

| 数据点 | 指标 | 单位 | 维度/粒度 | 探针位置与理由 |
|---|---|---|---|---|
| 重连时的 slot 数 N | `slotsync_dp_list_slots`（DistributionSummary） | 个 | 无标签；每次列表查询记录该 cid 的 **total**（不是本页条数） | 服务端 `SlotStorage.list` 切面。N 本来只有 SDK 知道，但 SDK 重连后第一件事就是拉列表，服务端在列表响应里拿到的 total 与 SDK 看到的 N 是同一个数——不必新增客户端上报通道 |
| 元数据对账耗时 | `slotsync_dp_list_duration_seconds`（Timer） | 秒 | `outcome=success/error`；每次列表查询 | 服务端列表查询墙钟。对账耗时 = N 次列表查询之和；服务端计时排除了公网抖动，若之后发现瓶颈在传输而非查询，再补 SDK 侧往返计时（那是另一个数据点，不混淆） |
| 重连频率 | `slotsync_dp_changestream_connect_total`（Counter） | 次 | 无标签；每次 SSE 订阅建立 | 服务端 `ChangeStreamService.subscribe` 切面。SSE 断线重连在服务端就是一次新订阅，与首次订阅同口径计数；区分「首连/重连」需要客户端状态，按 #19 的范围不做 |
| 并发变更流连接 | `slotsync_dp_changestream_active`（Gauge） | 个 | 每实例瞬时值 | 同上，完成/超时/错误回调释放（幂等） |

判读方式（不是阈值）：`slotsync_dp_list_slots` 的 p95 若长期只有几十，全量对账基本无感；
若 p99 到数万且 `slotsync_dp_list_duration_seconds` 的 p99 同步变差、
`connect_total` 的 rate 又高，`since` 游标才有讨论价值。

## 2. write-behind：三个数据点

要回答的问题是「PUT 上的同步 MySQL 写是不是瓶颈，值不值得用丢失尾窗换延迟」。

| 数据点 | 指标 | 单位 | 维度/粒度 | 探针位置 |
|---|---|---|---|---|
| 写 QPS | `slotsync_dp_write_duration_seconds_count` | 次/秒 | `outcome`；`rate()` | 服务端 `SlotStorage.put` 切面（MySQL + Redis 同请求，D12） |
| 写延迟分布 | `slotsync_dp_write_duration_seconds`（Timer，p50/p95/p99 + 直方图） | 秒 | `outcome` | 同上；看尾不看均值 |
| 写入字节分布 | `slotsync_dp_write_bytes`（DistributionSummary） | 字节 | 无标签；每次写记录 value 长度 | 同上 |
| 全库保留字节 | `slotsync_storage_bytes`（Gauge） | 字节 | 每次扫描快照 | `StorageTelemetry` 周期任务 |
| 每用户保留字节分布 | `slotsync_storage_user_bytes`（DistributionSummary） | 字节 | 无标签；每轮扫描对每个用户记录一次 | 同上；倾斜用分布表达（max vs p50），不用 per-user 标签 |
| slot / 版本行数 / 用户数 | `slotsync_storage_slots` / `_versions` / `_users`（Gauge） | 个 | 每次扫描快照 | 同上 |

字节口径与配额一致：`content_reclaimed = 0` 的 `stored_size` 之和（含已删除但尚未 GC 的物理占用）。
扫描周期默认 5 分钟，配置项见下。

## 3. 配置

`slotsync.telemetry.*`（`application.yml.template` 生成区，默认值即下表）：

| 键 | 默认 | 含义 |
|---|---|---|
| `storage-scan-enabled` | `true` | 存储容量序列总开关；关闭不影响 list/write/变更流探针 |
| `storage-scan-interval-ms` | `300000` | 聚合扫描周期（5 min） |
| `storage-scan-initial-delay-ms` | `60000` | 首次扫描延迟，避开启动期迁移与预热 |

## 4. 存储、查看、开销、保留

- **存储与查看**：全部进 Micrometer → `/actuator/prometheus` → Prometheus → Grafana，
  面板与接线沿用 monitoring.md；没有第二种存储，也没有新的上报协议。
- **开销**：list/write 探针是每次调用两次纳秒读表 + 计数累加；SSE 探针每连接一次。
  周期扫描是三轮 COUNT/SUM + 一次 `GROUP BY user_id`，默认 5 分钟一次，
  失败只丢一个周期并记 warn，不影响数据面；大实例可拉长周期或关闭。
- **标签基数**：所有指标都不带 user/cid/sid 标签，序列数与数据量无关；
  「谁的量大」用分布的 max/分位数判断，不靠标签。
- **保留**：序列保留期归 Prometheus（`--storage.tsdb.retention.time`，默认 15d），
  网关不存历史；分布统计的过期窗口用 Micrometer 默认值。

## 5. 实现落点

| 类 | 职责 |
|---|---|
| `telemetry/DpTelemetryAspect` | list/write/SSE 三组探针；切面实现，业务类构造签名不变，可整体摘除 |
| `telemetry/StorageTelemetry` | 周期性容量快照与每用户字节分布 |
| `telemetry/TelemetryProperties` | `slotsync.telemetry.*` 配置 |

刻意不做：`since` 游标本体、write-behind 本体、任何阈值/自动调参/由数据推出的默认值。
