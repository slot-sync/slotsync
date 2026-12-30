# 监控：Prometheus 指标 + Grafana 面板（#27）

> 网关的运行状态不再只有日志和健康检查。本文说明如何打开指标端点、让 Prometheus 抓取、
> 导入现成 Grafana 面板，以及每个基线指标的含义与常用查询。变更流/存储侧的专项数据点
> （`since` 游标、write-behind 决策依据）由 #19 定义，见 [telemetry.md](./telemetry.md)，复用本文的同一个暴露面。

## 1. 暴露面

| 端点 | 内容 | 用途 |
|---|---|---|
| `GET /actuator/health` | 存活状态 | 负载均衡/K8s 探针 |
| `GET /actuator/info` | 构建信息 | 排障 |
| `GET /actuator/metrics` | 指标名与单指标查询 | 人工排障 |
| `GET /actuator/prometheus` | Prometheus 文本格式全量指标 | 抓取 |

依赖 `io.micrometer:micrometer-registry-prometheus`（版本由 Spring Boot BOM 管理），
`application.yml.template` 的 `management` 段打开 `health,info,metrics,prometheus` 四个端点。
进程/JVM/Tomcat/连接池/磁盘等指标由 Boot 的 `MeterBinder` 自动注册，无需额外代码。

**安全边界**：安全链对 `/actuator/**` 沿用「静态/actuator 放行」（`SecurityConfig` 链 3）。
指标会泄露端点路径、QPS、资源水位等运行信息，**生产环境必须在网关之外限制可达性**：
只允许 Prometheus 与内网监控系统访问 `/actuator/**`，公网只放行业务路径。nginx 示例：

```nginx
# 公网入口：actuator 只保留健康检查给 LB，其余不对外
location = /actuator/health { proxy_pass http://slotsync; }
location ^~ /actuator/    { return 404; }
location /                { proxy_pass http://slotsync; }

# 内网抓取入口（独立 listen 或仅内网可达的 server）：全量 actuator 放行
location ^~ /actuator/    { proxy_pass http://slotsync; }
```

## 2. 基线指标与查询

`http.server.requests` 是核心计时器：`MetricsConfig` 为它打开 **p50/p95/p99 与 Prometheus
直方图桶**（不是只看均值——均值恰好掩盖用户能感知到的长尾）。标签含 `uri`、`method`、
`status`、`exception`、`outcome`。

| 关心的事 | 指标 | 查询要点 |
|---|---|---|
| 请求速率 | `http_server_requests_seconds_count` | `sum by (uri, method) (rate(...[$__rate_interval]))` |
| 错误率 | 同上，按 `status` 分组 | 5xx/4xx 的 rate ÷ 总 rate（`clamp_min` 防除零） |
| 延迟分位数 | `http_server_requests_seconds_bucket` | 多实例先 `sum by (le, uri)` 再 `histogram_quantile`，**不要对各实例分位数取平均** |
| 进程 CPU | `process_cpu_usage` / `system_cpu_usage` | 0–1，配合告警阈值 |
| 运行时长 | `process_uptime_seconds` | 掉零即重启 |
| JVM 内存 | `jvm_memory_used_bytes` / `jvm_memory_max_bytes`（`area`、`id` 标签） | 堆接近 max 且 GC 频繁时扩容 |
| GC 停顿 | `jvm_gc_pause_seconds_sum/_count` | `rate(sum)/rate(count)` 看平均停顿 |
| 线程 | `jvm_threads_live_threads` / `jvm_threads_peak_threads` | 虚拟线程场景看趋势不看绝对值 |
| 连接池 | `hikaricp_connections_active` / `_pending` | pending 持续增长 = 存储瓶颈 |
| 磁盘 | `disk_free_bytes` / `disk_total_bytes` | 日志与临时目录 |

PromQL 示例（面板里同款）：

```promql
# p99 延迟（多实例聚合）
histogram_quantile(0.99,
  sum by (le, uri) (rate(http_server_requests_seconds_bucket{job="$job"}[$__rate_interval])))

# 5xx 错误率
sum(rate(http_server_requests_seconds_count{job="$job", status=~"5.."}[$__rate_interval]))
/
clamp_min(sum(rate(http_server_requests_seconds_count{job="$job"}[$__rate_interval])), 1e-9)
```

## 3. Prometheus 接线

```yaml
# prometheus.yml
scrape_configs:
  - job_name: slotsync
    metrics_path: /actuator/prometheus
    scrape_interval: 15s
    static_configs:
      # 多实例全部列出；Grafana 查询按 le/uri 聚合，不按实例取平均
      - targets: ['gateway-1.internal:8080', 'gateway-2.internal:8080']
        labels:
          env: prod
```

docker-compose 最小可跑示例（网关已在 `slotsync` 网络上）：

```yaml
services:
  prometheus:
    image: prom/prometheus:v3.4.0
    volumes:
      - ./prometheus.yml:/etc/prometheus/prometheus.yml:ro
    ports: ['127.0.0.1:9090:9090']
  grafana:
    image: grafana/grafana:11.6.0
    ports: ['127.0.0.1:3000:3000']
    volumes:
      - grafana-data:/var/lib/grafana
volumes:
  grafana-data:
```

Grafana 侧：Add data source → Prometheus → URL `http://prometheus:9090`。
`job` 变量来自 `label_values(http_server_requests_seconds_count, job)`，多 job 可切换。

## 4. 现成面板

`grafana/slotsync-overview.json`（与本文件同目录）：请求速率、4xx/5xx 错误率、
p50/p95/p99 延迟、进程/系统 CPU、JVM 堆内存、线程与 GC 停顿六个面板。

导入方式二选一：

- UI：Dashboards → New → Import → 上传该 JSON → 选择 Prometheus 数据源；
- provisioning：把 JSON 放进 Grafana 的 `provisioning/dashboards` 目录，并在
  `dashboards.yaml` 里声明 `path`。

面板只依赖 `http_server_requests_seconds_*` 与 Boot 默认指标，不依赖任何业务侧埋点；
#19 增加的 `slotsync_*` 序列落地后，可在同一数据源上直接追加面板。

## 5. 开销与保留

- 采集开销：Micrometer 计时/计数是纳秒级累加，直方图桶固定，开销可忽略；真正要控制的是
  **标签基数**——`uri` 用 Spring 的模板路径（`/dp/v1/clients/{cid}/slots`），不要把 sid、
  token、cid 值打进标签，否则序列数会随数据量爆炸。
- 保留策略：指标序列的保留期归 Prometheus（`--storage.tsdb.retention.time`，默认 15d），
  不在网关配置内；Grafana 只读 Prometheus，不另存序列。
- 本 issue 只提供序列与面板：**不做阈值、自动调参，也不产出「要不要做 `since` 游标 /
  write-behind」的结论**——那是拿到数据之后的人工判断。
