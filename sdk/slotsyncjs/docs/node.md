# Node.js / CLI 运行时（#33）

`@slot-sync/slotsyncjs/node` 在与浏览器 SDK 相同的公开能力集上工作：
`auth.login/logout/status`、`get/getSWR`、`put/delete`、条件写删、`list`、`subscribe`、`policy.get`、`on`。
没有运行时白名单；判断标准是运行时具备 `fetch`、`ReadableStream`、`TextDecoder`、WebCrypto 这些能力。
浏览器专用 shaping（`online`/`offline`/`visibilitychange`）只在对应全局对象存在时安装，浏览器行为不变。

## 库用法

```ts
import { createNodeSlotSync } from '@slot-sync/slotsyncjs/node';

const client = await createNodeSlotSync({
  gatewayUrl: 'https://slotsync.example.com',
  cid: 'my-app',
  // storage 省略 = 默认不持久化；给出目录则凭证和缓存都跨进程重启保留
  storage: '/home/me/.local/share/my-cli',
});

await client.auth.login();       // 打开系统浏览器，CLI 自己接 loopback 回调
await client.put('config', '...');
client.subscribe('config', (value) => { /* process-lifetime callback */ });
// 退出前：client.close(); 进程 exit 也会 best-effort 关闭变更流
```

- **默认模式**：token、动态注册和值缓存都在内存中；下一次运行重新授权、重新读值，这是设计而不是降级。
- **持久模式**：`storage` 指向一个目录，`state.json` 保存动态注册与 token，`cache-<scope>.json` 保存值与 checkpoint。
  文件原子写入、权限 0600。重启后不需要重新登录，缓存语义与默认模式一致。
- **多进程**：每个进程持自己的状态；两个进程共用一个 storage 目录是未定义行为，不检测也不加锁。
- **loopback 身份**：持久模式会把首次分配的 `127.0.0.1` 端口写进 store，重启复用同一个 `redirect_uri`，
  因此动态注册与 token 的作用域在重启间保持稳定；端口被占用会显式报错，而不是悄悄换身份。

## OAuth 与 UA

- 授权走 RFC 8252 loopback：CLI 在 `127.0.0.1` 随机端口起接收器，系统浏览器完成授权后回到 CLI，
  **不需要应用托管的回调网页**。client 通过 #32 的 RFC 7591 动态注册获得；也可传 `clientId` 使用预注册 client。
- 每个 OAuth 与数据面请求都带 UA：`CLI/<version> (<platform>; <arch>) slotsyncjs/<version>`。
  `CLI` 是 product token，平台信息放在浏览器 UA 规范的括号平台位置；网关在签发和 refresh 时看到的是同一个 label。
- 登出沿用浏览器语义：先清本地 token/缓存，再 best-effort 吊销 access/refresh token。

## CLI

构建后提供 `slotsync` bin：

```bash
slotsync --gateway https://slotsync.example.com --cid my-app --storage ~/.slotsync login
slotsync --gateway https://slotsync.example.com --cid my-app --storage ~/.slotsync put config hello
slotsync --gateway https://slotsync.example.com --cid my-app --storage ~/.slotsync get config
slotsync --gateway https://slotsync.example.com --cid my-app --storage ~/.slotsync subscribe config
```

命令：`login` / `logout` / `get` / `put` / `delete` / `list` / `subscribe` / `policy`。
CLI 总会打印授权 URL（headless 环境可复制），同时尝试打开系统浏览器；`subscribe` 持续输出直到 Ctrl-C，
SIGINT/SIGTERM 会调用 `close()` 释放订阅。

## 打包

同一个 npm 包、独立 subpath：`@slot-sync/slotsyncjs` 仍是浏览器入口，不引入任何 `node:*` 模块；
`@slot-sync/slotsyncjs/node` 是 Node 入口；`slotsync` bin 指向 `dist/node/cli.js`。

## 验证

`tests/node-runtime.test.ts` 用真实 loopback HTTP 接收器和 mock 网关跑通：
动态注册 → 浏览器授权重定向 → code 换 token → refresh → put/get/list/policy → SSE 订阅与取消订阅的服务端可见关闭；
并在“第二次进程生命周期”中复用同一 storage，验证凭证状态与离线缓存读取恢复。UA 在注册、签发、refresh 和数据面逐项断言。
