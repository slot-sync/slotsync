import { svelte } from '@sveltejs/vite-plugin-svelte';
import { defineConfig } from 'vitest/config';
import { spaFallbackPath } from './dev-proxy.js';

/// 网关地址：开发期把 `/cp` 与 `/oauth2` 代理到本地后端（默认 8080）。
const gateway = process.env.SLOTSYNC_GATEWAY ?? 'http://127.0.0.1:8080';

export default defineConfig({
  plugins: [svelte()],
  build: {
    outDir: 'dist',
    emptyOutDir: true,
    // 产物由后端 jar 的 classpath:/static 提供，路径必须相对根。
    assetsDir: 'assets',
  },
  server: {
    port: 5173,
    proxy: {
      // `/oauth2/consent` 两个用法同路径：浏览器导航要 SPA 外壳，XHR 要后端 JSON 上下文。
      // 开发期按 Accept 分流——文档导航交给 Vite 的 SPA 回退，其余代理到后端（与后端同一套判定）。
      // 注意只有 `/oauth2/consent` 走 SPA 回退：`/oauth2/authorize` 必须回到后端，
      // 否则 state/policy 等授权参数会被回退吃掉（见 dev-proxy.ts）。
      '/oauth2': {
        target: gateway,
        changeOrigin: false,
        bypass(req) {
          return spaFallbackPath(req.url, req.headers.accept);
        },
      },
      '/cp': { target: gateway, changeOrigin: false },
      '/dp': { target: gateway, changeOrigin: false },
    },
  },
  test: {
    environment: 'node',
    include: ['tests/**/*.test.ts'],
  },
});
