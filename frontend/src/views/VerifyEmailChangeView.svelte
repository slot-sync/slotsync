<script lang="ts">
  import { onMount } from 'svelte';
  import { confirmEmailChange, describeAccountError } from '../lib/account.js';

  const token = new URLSearchParams(window.location.search).get('token') ?? '';

  let phase: 'verifying' | 'done' | 'error' = 'verifying';
  let error: string | null = null;

  onMount(() => {
    if (!token) {
      phase = 'error';
      error = '邮箱变更链接无效或缺少令牌。';
      return;
    }
    void confirmEmailChange(token)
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
    <p class="subtitle">确认邮箱变更</p>

    {#if phase === 'verifying'}
      <p class="hint">正在确认邮箱变更，请稍候…</p>
    {:else if phase === 'done'}
      <p class="message message--success" role="status">邮箱已更新，下次登录请使用新邮箱。</p>
      <a class="button--primary button--block button-link" href="/dashboard">返回控制台</a>
    {:else}
      <p class="message message--error" role="alert">{error}</p>
      <a class="button--ghost button--block button-link" href="/login">返回登录</a>
    {/if}
  </main>
</div>
