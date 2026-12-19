<script lang="ts">
  import { onMount } from 'svelte';
  import { describeAccountError, verifyEmail } from '../lib/account.js';

  const token = new URLSearchParams(window.location.search).get('token') ?? '';

  let phase: 'verifying' | 'done' | 'error' = 'verifying';
  let error: string | null = null;

  onMount(() => {
    if (!token) {
      phase = 'error';
      error = '验证链接无效或缺少令牌。';
      return;
    }
    void verifyEmail(token)
      .then(() => {
        phase = 'done';
      })
      .catch((cause: unknown) => {
        phase = 'error';
        error = describeAccountError(cause);
      });
  });
</script>

<div class="page">
  <main class="card">
    <h1 class="brand"><span class="brand__mark">S</span> SlotSync</h1>
    <p class="subtitle">验证邮箱</p>

    {#if phase === 'verifying'}
      <p class="hint">正在验证邮箱，请稍候…</p>
    {:else if phase === 'done'}
      <p class="message message--success" role="status">邮箱验证成功，现在可以使用全部功能。</p>
      <a class="button--primary button--block button-link" href="/dashboard">前往控制台</a>
    {:else}
      <p class="message message--error" role="alert">{error}</p>
      <a class="button--ghost button--block button-link" href="/login">返回登录</a>
    {/if}
  </main>
</div>
