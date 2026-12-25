# SlotSync 策略 spec v1

> cid 策略的 JSON 形态定义。策略 spec 版本与 cp/dp API 版本**独立演进**；payload 带 `"v"` 字段，服务端按 `v` 解析，未知 `v` → `400`。
> 策略为**服务端执行策略**：客户端只在注册时提供初始值，用户经 WebUI 修改是用户对服务端的行为。写入走控制面（会话认证，仅 WebUI），数据面提供只读端点。**服务端不预设初值，写入必须完整传入全部字段（协议级要求，不依赖 SDK）**；默认值与配置合并是 SDK 侧使能，非协议组成部分。
> 注册 cid 时原子携带完整策略，是**客户端提供初始值的唯一窗口**；后续修改仅限用户经 WebUI。

## 1. Payload

```json
{
  "v": 1,
  "retention": {
    "window": "1w",
    "min_age": 14400000000,
    "top": 5,
    "rank": "age",
    "expire_checkpoint": false,
    "rescan_reclaimed": false
  }
}
```

（示例值仅示意形态，非定案初值。）

| 字段 | 类型 | 语义 |
|---|---|---|
| `v` | int | 策略 spec 版本，本文件定义 `1` |
| `retention.window` | duration | 回看窗口（自然时间）：只考察**创建时间**落在距当前时刻此窗口内的版本 |
| `retention.min_age` | int（µs） | 存活时长门槛：存活时长 ≥ 此值才成为候选；不涉及 GC 调度，用微秒整数 |
| `retention.top` | int | 每轮保留的候选数量上限 |
| `retention.rank` | enum：`age` \| `recency` | top 排序依据：`age`=存活时长降序，`recency`=版本号新近度降序 |
| `retention.expire_checkpoint` | bool | window 外的 checkpoint 是否回收内容；`false`=永不回收 |
| `retention.rescan_reclaimed` | bool | 内容已回收（`410`）的版本是否参加后续扫描；`false`=永久出局 |

**duration 形态**（仅 `window`）：整数 + 单位后缀，单位仅支持 `s` / `min` / `h` / `d` / `w` / `mon` / `y`，按自然时间解释（`mon`/`y` 为日历月/年，非固定秒数）。如 `"4h"`、`"1w"`、`"1mon"`。

**存活时长**：版本自生效起至被下一版本取代为止；latest 尚未被取代，计至当前时刻。老版本的存活时长是定值，不随时间增长。

## 2. 执行语义

- 每轮扫描：创建时间在 `window` 内、存活时长 ≥ `min_age` 的版本为候选，按 `rank` 排序取前 `top` 个，**选中即 checkpoint**（`is_checkpoint=true`，标记单调，一旦选中永久为 true）。候选集可为空（配置允许）。
- **GC 对 checkpoint 内容的行为按 `expire_checkpoint` 分类**：`false`——永不回收；`true`——window 外回收。
- **latest 永远保留，不占 top 名额**（独立不变量，与规则无关）。
- 未选中版本只回收内容字节，元数据（版本号/时间戳/大小/checkpoint 标记）不裁剪；已回收内容读值 `410`。`rescan_reclaimed=false` 时已回收版本不再参加候选。
- **用户 DELETE slot/cid 立即清空全部版本元数据与内容**，优先于任何保留规则（含 checkpoint）。
- 策略参数变更与 `v` 升级均不构成 API breaking change（向前兼容，服务端继续支持旧 `v`）；`v` 升级（字段形态变化）新开 spec 版本文件，旧版保留。

**扫描调度**：扫描周期归服务端 cron（由 yaml 配置项 `slotsync.gc.retention-interval-ms` 决定，默认 1h；不在策略 JSON 内，也不在管理员面板的运行时配额设置内），不在策略 JSON 内。cron 锚点与 `window` 同为自然时间，直接比较：`window` 短于 cron 周期时，调用时懒扫描补算，不等 cron；长于 cron 周期时直接使用 cron 扫描结果。（实现：懒扫描挂数据面写路径，按 `window` 节流，同一 (user, cid) 每 `window` 最多补算一次；cron 周期配置项 `slotsync.gc.retention-interval-ms`，默认 1h。）

## 3. 校验

- `v` 缺失或未知 → `400`；**全部字段必传**，字段缺失/类型错误/枚举外的值 → `400`（服务端无默认值可补）。
- `window` 为合法 duration（正整数 + 支持单位）；`min_age`/`top` 为正整数。不约束 `min_age` 与 `window` 的大小关系（允许配置出空候选集）。
