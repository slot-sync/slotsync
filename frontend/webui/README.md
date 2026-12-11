# SlotSync WebUI（简易版）

这是从项目设计说明整理出的 Svelte 前端。现在包含可操作的本地演示数据，不需要后端；空间、数据项、设备、会话和活动会保存在当前浏览器中。

> **本目录是独立演示应用**：自带 `package.json`/`package-lock.json`，用 npm 安装，不在仓库的 pnpm workspace 里，也不参与根仓库的 lint / 类型检查 / 构建（`frontend/eslint.config.js` 已忽略 `webui/**`）。仓库正式的 WebUI 在 `frontend/src`（同一个 SPA 兼作登录/注册页与 OAuth 授权确认页）。下面「本地真实后端联调」一节是按早期 `/oauth2/consent` 契约写的，后端现已统一为 `frontend/src` 使用的那套契约（`GET /oauth2/consent` 返回授权上下文、`POST /oauth2/consent` 提交决定），因此本目录的真实后端模式仅作历史参考；默认演示模式不依赖后端。

## 页面

- 登录与注册界面（本地演示登录，不验证真实密码）
- 总览、用量卡片、最近活动和活动热力图
- 空间创建/删除、空间规则 JSON 编辑
- 数据项搜索、新建、编辑和删除
- 设备授权撤销、网页登录会话结束
- 应用 OAuth 授权演示、账号密码表单、清除本地演示资料

默认模式下，页面操作保存在当前浏览器，刷新后仍在；不会写入真实账号或服务端，也不会跨设备同步。切换到本地真实后端模式后，账号、空间、规则、设备、会话、用量和 slot 数据会调用对应服务。

## 如何启动

需要 Node.js 20 或更新版本。在这个文件夹打开终端后运行：

```text
npm install
npm run dev
```

终端会显示本地预览地址，复制到浏览器打开即可。构建后的静态页面在 `dist/index.html`。

也可以双击 `启动前端.bat`，然后在浏览器打开 `http://127.0.0.1:5173`。

> _`npm run dev -- --host 127.0.0.1`_

## 后续接入

真实密码修改、OAuth 凭证签发、设备吊销和账号注销仅在真实后端模式中生效。

## 本地真实后端联调

前端已加入控制面请求层和项目提供的 `slotsyncjs` SDK 源码。启动后端后，复制 `.env.example` 为 `.env.local`，把 `VITE_SLOTSYNC_LIVE` 改为 `true`；确认 `SLOTSYNC_GATEWAY_TARGET`、OAuth `client_id` 和回调地址与后端配置相同，然后重启 Vite。默认目标是 `http://127.0.0.1:8080`，前端通过 Vite 代理保持浏览器同源。

当前仍以本地演示为默认模式。要验证真实登录、OAuth 和跨设备同步，必须先运行后端 JAR 与数据库/Redis。本机 MySQL 可由管理员执行 `backend/scripts/prepare-local-mysql.sql` 初始化；该脚本使用后端开发配置中的账号密码。真实 OAuth 授权页在应用发起授权请求后显示，侧边栏的“应用授权”页面仍是演示入口。
