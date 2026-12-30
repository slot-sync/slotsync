# 反向代理（nginx）

**默认部署形态：WebUI 构建产物打包进网关 jar**（Spring Boot 静态资源），网关一个进程同时服务 `/`（WebUI）与 `/cp`、`/dp`、`/oauth2`。同源天然成立，httpOnly cookie 会话无跨域问题。

nginx 只做 TLS 终止 + 全量透传：

```nginx
server {
    listen 443 ssl;
    server_name slotsync.example.com;

    ssl_certificate     /etc/ssl/certs/slotsync.pem;
    ssl_certificate_key /etc/ssl/private/slotsync.key;

    location / {
        proxy_pass http://127.0.0.1:8080;
        include /etc/nginx/proxy_params;
    }
}
```

（端口/域名/证书位置为示意，实际部署时须按实际环境填写。）

**SDK↔网关跨域**：第三方应用页面打 `/dp`、`/oauth2` 是跨域请求（Bearer token，无 cookie），CORS 由网关应用处理（Spring Security）；`/cp` 仅同源 WebUI 使用，不开 CORS。nginx 不参与 CORS。

## 客户端 IP 转发约定（按 IP 限制认证尝试的前提）

登录端点的「按 IP 最大重试」（`slotsync.security.*`，见 `api-reference/control-plane-v1.md` §1/§5）需要一个**可信的客户端 IP**。约定：

- 反代必须**改写**（不是追加）客户端可控的头，并固定写 `X-Forwarded-For`：
  - nginx：`proxy_set_header X-Forwarded-For $remote_addr;`（`proxy_params` 里的同名行即为此意）；
  - 多级反代时由**最外层**那一跳写入，内层只透传，否则客户端可注入伪造值绕过计数。
- 网关于是只在 `slotsync.security.trust-client-ip-header=true` 时才采信该头（取第一个值）；**直连部署必须保持 `false`**，此时用 TCP 连接的对端地址，客户端无法伪造。
- `passkey` 同理需要一个稳定的 HTTPS origin：WebAuthn 的 RP ID 与 origin 校验在 `slotsync.passkey.*` 里配，改变了公网域名/端口要同步改这两处，否则已注册的凭证全部失效。部署形态本身（TLS 终止在哪一跳）不是本仓库的任务，但 passkey 与按 IP 限流都依赖它先被定下来。

**可选形态**：WebUI 独立静态部署（不打包进 jar）时，nginx 按路径分流（`/` → 静态目录，其余 → 网关），仍同源。

## 多实例部署（≥2 个网关实例）

单实例部署时一个网关进程即可；需要重启/发布不中断、横向扩容或高可用时，部署 **至少 2 个**网关实例，放在同一个 nginx upstream 后面。除下面列出的差异外，各实例的其余配置与单实例相同。

### 与单实例的差异

- **共享控制面库（必须）**：所有实例连同一个 `slotsync.cp.db`（同一 schema）。`web_session` 存在控制面库、每次请求实时查库，所以在一个实例登录后，另一个实例凭同一个 `SLOTSYNC_SESSION` cookie 立即识别；重启不丢登录。管理员角色、用户/cid 配额覆盖与运行时实例参数也存控制面库，对所有实例生效。
- **共享数据面 Redis（必须）**：所有实例连同一个 `slotsync.dp.redis.*`。数据变更事件通过 Redis pub/sub 广播，连在实例 A 上的 SSE 客户端才能看到落到实例 B 的写入；Redis 不可用时变更流降级（应用仍通过显式读/条件读取到最新值）。会话、管理员、配额与限流都**不依赖** Redis；`slotsync.cp.redis` 只是可选加速配置。
- **实例配置一致（必须）**：每个实例拿到的配置应完全相同，尤其是 `slotsync.oauth.issuer`（或让所有实例从同一个对外域名/协议推导）、会话超时与 cookie `Secure`、`slotsync.passkey.*`（RP ID / origins）、CORS 白名单、配额默认值与限流参数。若各实例 yaml 不同，请求落在哪个实例就按哪份 yaml 生效；管理员面板保存的实例级设置存库，不受 yaml 差异影响。
- **TLS 与对外 origin**：在 nginx 统一终止 TLS（证书与域名同单实例），网关应用端口只监听内网/回环。启用模板默认的 `server.forward-headers-strategy: framework`，由 nginx 传 `Host` 与 `X-Forwarded-Proto`；所有实例面对同一个外部 origin，WebAuthn RP ID / origin 才对得上。会话 cookie 的 `Secure` 由 `server.servlet.session.cookie.secure` 控制（默认 `true`），明文 HTTP 不能用作生产多实例入口。
- **限流预算按实例独立**：控制面与数据面的 Bucket4j 桶都是进程内内存桶（见 `../api-reference/control-plane-v1.md` §5），每个实例各计一份预算；集群的通过量上界约为「实例数 × 单实例预算」。需要总预算不变时按实例数调小各实例的 `capacity`；会话、配额与 SSE 广播不受此影响。
- **无需会话粘滞**：会话认证从控制面库校验，OAuth2 授权状态/授权码也落控制面库，普通请求与 SSE 长连接可落到任意实例，不需要 `ip_hash` 或 sticky cookie。
- **实例数与健康检查**：从 2 个实例起步，按连接数与 DB/Redis 连接预算扩容；每加一个实例就多一份数据库连接池、Redis 连接和一份内存限流预算。在下游加入前先通过 `GET /actuator/health`（200）确认健康；nginx 开源版只做被动失败摘除（`max_fails` / `fail_timeout`），需要主动摘除时用外部探针周期请求该健康端点（NGINX Plus 可直接用主动 `health_check`）。

### nginx upstream 示例

```nginx
upstream slotsync_gateway {
    # 长连接（SSE）场景下 least_conn 可避免连接集中到某一个实例；默认轮询也可用。
    least_conn;
    server 127.0.0.1:8080 max_fails=3 fail_timeout=30s;
    server 127.0.0.1:8081 max_fails=3 fail_timeout=30s;
}

server {
    listen 443 ssl;
    server_name slotsync.example.com;

    ssl_certificate     /etc/ssl/certs/slotsync.pem;
    ssl_certificate_key /etc/ssl/private/slotsync.key;

    location / {
        proxy_pass http://slotsync_gateway;
        include /etc/nginx/proxy_params;
        proxy_http_version 1.1;
        proxy_set_header Connection "";
        # 变更流是长连接 SSE（服务端每 15s 心跳），不能被响应缓冲攒住，读超时也要放宽。
        proxy_buffering off;
        proxy_read_timeout 1h;
    }
}
```

（端口、域名、证书位置为示意。示例 `proxy_params` 会设置 `X-Forwarded-For`，客户端 IP 约定见上一节；若替换掉 `include /etc/nginx/proxy_params`，须自行保留该头并设 `slotsync.security.trust-client-ip-header=true`。）

`build.yml` 的 `smoke` 作业会启动两个 jar（8080 / 8081）用同一控制面库验证：在 8080 注册并登录后，带同一 cookie 请求 8081 的 `/cp/v1/account/me` 返回 200，且首个注册账号带 `"is_admin":true`。

## 监控端点的可达性（#27）

`/actuator/**` 在网关安全链中放行（健康检查需要）。开放 Prometheus 指标后，公网入口请只保留 `/actuator/health`，其余 `/actuator/**` 返回 404；抓取走仅内网可达的入口。配置示例见 [monitoring.md](./monitoring.md)。
