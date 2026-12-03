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

**可选形态**：WebUI 独立静态部署（不打包进 jar）时，nginx 按路径分流（`/` → 静态目录，其余 → 网关），仍同源。