import { defineConfig, loadEnv } from 'vite';
import { svelte } from '@sveltejs/vite-plugin-svelte';

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, process.cwd(), '');
  const gatewayTarget = env.SLOTSYNC_GATEWAY_TARGET || 'http://127.0.0.1:8080';
  return {
    plugins: [svelte()],
    base: './',
    server: {
      proxy: {
        '/cp': { target: gatewayTarget, changeOrigin: true },
        '/dp': { target: gatewayTarget, changeOrigin: true },
        '/oauth2': { target: gatewayTarget, changeOrigin: true },
        '/.well-known': { target: gatewayTarget, changeOrigin: true },
        '/userinfo': { target: gatewayTarget, changeOrigin: true },
        '/connect': { target: gatewayTarget, changeOrigin: true }
      }
    }
  };
});
