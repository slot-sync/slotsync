# slotsyncjs — 接入现有应用（Dynamic Client Registration）

本文给出一份从零到可运行的接入示例：应用**不需要**预先在网关 yaml 里登记 OAuth client，SDK 在首次登录前按 RFC 7591 调 `POST /oauth2/register` 自助注册，并把返回的 `client_id` 持久化复用。API 总览见 [sdk-api.md](./sdk-api.md)，设计背景见 [sdk-design.md](./sdk-design.md)，服务端 DCR 契约见 [backend/docs/api-reference/oauth.md](../../../backend/docs/api-reference/oauth.md) §2.1。

## 1. 前置条件

网关侧（只需确认，不需要为每个应用手工登记 client）：

- 动态注册端点开启：`slotsync.oauth.registration.enabled=true`（默认开启；关闭时 `POST /oauth2/register` 返回 `404 not_found`）。
- 如应用与网关**不同源**，把应用来源加入 CORS 白名单 `slotsync.cors.allowed-origins`（`/oauth2/**` 与 `/dp/v1/**` 都需要）。
- 注册端点按来源 IP 限流（默认 60 次/小时），超限返回 `429 too_many_requests`；这是正常保护，不是应用配置错误。
- 回调地址由应用决定：`redirectUri` 必须是绝对 URI、带 host、不含 fragment、长度不超过 512，**必须 https**；只有 loopback（`localhost` / `127.0.0.1` / `[::1]`）允许 `http`。SDK 注册时提交的就是这个 `redirectUri`，authorize 与换 token 时也原样使用，因此三处必须完全一致。
- `cid` 由应用自行选定并保持稳定，格式为 `[A-Za-z0-9._-]{1,128}`。**一个实例只绑定一个 cid**：不同应用用不同 cid；同一应用的不同终端用户使用同一个 cid（cid 是应用命名空间，不是用户 id，也不是 SDK 随机生成的值）。

应用侧：

- 页面必须是浏览器环境，且 `localStorage` / `sessionStorage` 可用。动态注册得到的 `client_id` 要跨 authorize 跳转与回跳存活，因此必须能写入 `localStorage`；被禁用时 SDK 抛出 `storage_unavailable`。旧版本已预注册 `clientId` 的应用不受此限制。
- 登录/授权确认仍由网关 WebUI 完成；用户首次授权某个新 cid 时，服务端会在确认页按用户确认后的 policy 原子创建 cid。

## 2. 安装与导入

```bash
npm install slotsyncjs
# 在本仓库内开发时可直接安装本地包：
# npm install ../../sdk/slotsyncjs
```

```ts
import { createSlotSync, type SlotSync } from '@slot-sync/slotsyncjs';
```

## 3. 最小接入（现有应用只需删掉 clientId）

`createSlotSync` 的调用可以只带 `cid` 与 `redirectUri`（不传 `clientId`，首次登录走动态注册）：

```ts
const sync = createSlotSync({
  // gatewayUrl: 'https://slotsync.example.com', // 与网关同源时可省略
  cid: 'my-notes-app',                            // 应用稳定 id
  redirectUri: `${window.location.origin}/`,      // 必须与网关侧允许的回调完全一致
  policy: { retention: { top: 50 } },             // 可选：合并进 authorize 携带的 policy
});
```

首次 `await sync.auth.login()` 时 SDK 会自动：

1. `POST {gatewayUrl}/oauth2/register`，请求体：

   ```json
   {
     "redirect_uris": ["https://app.example.com/"],
     "scope": "client:my-notes-app:read client:my-notes-app:write",
     "token_endpoint_auth_method": "none",
     "grant_types": ["authorization_code", "refresh_token"],
     "response_types": ["code"]
   }
   ```

   其中 `scope` 是只覆盖该实例 cid 的**模板**；服务端据此只允许本应用申请该 cid 的读写权限点。
2. 校验响应中的 `client_id`，把注册结果写入 `localStorage`（键按网关 origin + cid + redirectUri 隔离）。
3. 用该 `client_id` 构造 `/oauth2/authorize` 跳转（PKCE S256 + state + policy）。
4. 回跳后的 token 交换、后续 refresh 都复用同一个持久化的 `client_id`。

后续启动/刷新页面直接读取持久化的注册结果，不会重复注册；同一浏览器上的不同用户共用这个 OAuth client，但各自拥有自己的 token，并且始终使用同一个应用 cid。`auth.logout()` 只清 token/PKCE/本地缓存，不删除动态注册。

**回调页要求**：`redirectUri` 指向的页面必须加载同一个应用（至少要用完全相同的参数构造 `createSlotSync` 并调用 `auth.login()`）。SDK 在构造时检测当前 URL 匹配 `redirectUri` 且带 `code`/`state`，消费授权码、清理 URL 参数并跳回发起页。上例把 `redirectUri` 设为站点根路径 `/`，单页应用无需额外回调路由；如果应用使用独立回调路径，请让该路径返回同一份 SPA 外壳（或给静态服务器配置 SPA fallback）。

## 4. 完整可运行示例（Vite）

目录结构：

```text
slotsync-demo/
  package.json
  index.html
  src/main.ts
```

`package.json`：

```json
{
  "name": "slotsync-demo",
  "private": true,
  "type": "module",
  "scripts": {
    "dev": "vite",
    "build": "vite build",
    "preview": "vite preview"
  },
  "dependencies": {
    "@slot-sync/slotsyncjs": "^0.1.0"
  },
  "devDependencies": {
    "vite": "^5.0.0"
  }
}
```

`index.html`：

```html
<!doctype html>
<html lang="en">
  <head>
    <meta charset="utf-8" />
    <meta name="viewport" content="width=device-width, initial-scale=1" />
    <title>SlotSync Demo</title>
  </head>
  <body>
    <button id="login">Login</button>
    <button id="logout">Logout</button>
    <input id="value" placeholder="value to save" />
    <button id="save">Save</button>
    <button id="load">Load</button>
    <pre id="status"></pre>
    <pre id="output"></pre>
    <script type="module" src="/src/main.ts"></script>
  </body>
</html>
```

`src/main.ts`：

```ts
import { createSlotSync } from '@slot-sync/slotsyncjs';

const gatewayUrl = import.meta.env.VITE_SLOTSYNC_GATEWAY_URL as string | undefined;

const sync = createSlotSync({
  gatewayUrl,
  cid: 'my-notes-app',
  redirectUri: `${window.location.origin}/`,
});

const statusEl = document.querySelector<HTMLPreElement>('#status')!;
const outputEl = document.querySelector<HTMLPreElement>('#output')!;
const valueEl = document.querySelector<HTMLInputElement>('#value')!;
const decoder = new TextDecoder();

function show(message: string): void {
  outputEl.textContent = message;
}

async function renderStatus(): Promise<void> {
  statusEl.textContent = `auth: ${sync.auth.status}`;
}

async function loadGreeting(): Promise<void> {
  const value = await sync.get('greeting');
  show(value ? decoder.decode(value) : '(unset)');
}

document.querySelector('#login')!.addEventListener('click', async () => {
  try {
    await sync.auth.login();
    await renderStatus();
    await loadGreeting();
  } catch (error) {
    show(`login failed: ${(error as Error).message}`);
  }
});

document.querySelector('#logout')!.addEventListener('click', async () => {
  await sync.auth.logout();
  await renderStatus();
});

document.querySelector('#save')!.addEventListener('click', async () => {
  try {
    await sync.put('greeting', valueEl.value);
    show('saved greeting');
  } catch (error) {
    show(`save failed: ${(error as Error).message}`);
  }
});

document.querySelector('#load')!.addEventListener('click', async () => {
  try {
    await loadGreeting();
  } catch (error) {
    show(`load failed: ${(error as Error).message}`);
  }
});

async function start(): Promise<void> {
  try {
    // First visit redirects to the gateway; on the callback URL this consumes
    // the code, restores the original URL, and resolves with a session.
    await sync.auth.login();
  } catch (error) {
    show(`sign-in failed: ${(error as Error).message}`);
  }

  await renderStatus();
  if (sync.auth.status === 'authenticated') {
    await loadGreeting();
    sync.subscribe('greeting', (value) => {
      show(value ? decoder.decode(value) : '(deleted)');
    });
  }
}

void start();
```

运行：

```bash
npm install
# 同源部署可省略；跨域时在 .env.local 写入网关地址并确保其 CORS 允许本页面 origin
echo 'VITE_SLOTSYNC_GATEWAY_URL=https://slotsync.example.com' > .env.local
npm run dev
```

打开 `http://localhost:5173/` 点击 Login：首次会先注册 public client，再跳转网关登录/授权确认页；同意后回跳同一地址，SDK 自动换取 token、清掉 URL 上的 `code`/`state`，页面恢复为已登录状态，可以 `put`/`get`/`subscribe`。本地开发时回调地址是 `http://localhost:5173/`，属于 loopback http 例外；生产环境必须使用 https。

## 5. 可选：继续使用预注册 clientId

如果网关关闭了动态注册，或应用已在 yaml `slotsync.oauth.clients[]` 里登记，照旧传入 `clientId` 即可：SDK 原样使用该值，不调用 `/oauth2/register`，token 与注册存储键保持稳定（含 clientId + cid）。

```ts
const sync = createSlotSync({
  clientId: 'my-pre-registered-client',
  cid: 'my-notes-app',
  redirectUri: `${window.location.origin}/`,
});
```

## 6. 错误与恢复

- 注册失败会抛出 `SlotSyncError`，`code` 为注册端点的 RFC 7591 `error`（`invalid_redirect_uri`、`invalid_client_metadata`、`too_many_requests`、`not_found`），`status` 为 HTTP 状态码；失败不会落盘，下一次 `auth.login()` 会重试注册。
- 回跳时本地注册记录丢失（例如用户只清了 `localStorage`）：SDK 抛出 `code: 'registration_missing'`，同时清理 PKCE 与回调参数。应用提示用户后再次调用 `auth.login()` 即可重新注册并完成登录。
- `localStorage` 不可写时动态注册无法跨跳转保存，SDK 抛出 `code: 'storage_unavailable'`；此时改用预注册 `clientId`。
- 注入 token 模式（传 `accessToken`）完全不变：不触发动态注册，也不落任何持久化存储。

## 7. 条件写 / 条件删（并发合并）

当多个设备可能同时改同一个 slot 时，用条件写把「读 → 合并 → 写」交给 SDK 的乐观循环；回调只看到值，不接触版本号：

```ts
import { ConvergedError, createSlotSync } from '@slot-sync/slotsyncjs';

const sync = createSlotSync({ cid: 'my-notes-app', redirectUri: `${window.location.origin}/` });
const decoder = new TextDecoder();

// 读-改-写：冲突时 SDK 自动重读并再次调用 merge（attempts 递增）
await sync.putConditional(
  'greeting',
  (old, attempts) => {
    if (attempts >= 5) throw new ConvergedError(); // 自己决定何时放弃
    const current = old ? decoder.decode(old) : '';
    return current ? `${current}\n${valueEl.value}` : valueEl.value;
  },
  { maxRetries: 3, baseDelayMs: 250, maxDelayMs: 5000 },
);

// 条件删：predicate 返回 true 才删；返回 false 会退避后重读重判
await sync.deleteConditional(
  'greeting',
  (old) => old !== null && decoder.decode(old) === 'obsolete',
  { maxRetries: 3 },
);
```

- `old === null` 表示读取时 slot 不存在；此时 SDK 自动用 `If-None-Match: *` 做 create-only。
- 回调抛 `ConvergedError` 表示「已收敛」：`putConditional` / `deleteConditional` 正常返回，不写不删；抛其他错误则原样中止。
- `412` 冲突重试没有次数上限，由回调通过 `attempts` 或 `ConvergedError` 停止；`429`/网络失败会在内部按 `RetryOptions` 重试，`attempts` 不变。
- 回调参数与返回值里没有 version，应用无需（也不能）自行拼接 ETag。

## Node.js / CLI

非浏览器运行时、可选持久化与 loopback OAuth 的接入方式见 [node.md](./node.md)。
