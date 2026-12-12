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