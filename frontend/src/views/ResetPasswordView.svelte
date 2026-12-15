<script lang="ts">
  import { checkPassword, confirmPasswordReset, describeAccountError } from '../lib/account.js';

  const token = new URLSearchParams(window.location.search).get('token') ?? '';

  let password = $state('');
  let confirm = $state('');
  let busy = $state(false);
  let error = $state<string | null>(null);
  let done = $state(false);

  async function submit(event: SubmitEvent): Promise<void> {
    event.preventDefault();
    error = null;
    const problem = checkPassword(password);
    if (problem) {
      error = problem;
      return;
    }
    if (password !== confirm) {
      error = '两次输入的密码不一致。';
      return;
    }
    busy = true;
    try {
      await confirmPasswordReset(token, password);
      done = true;
    } catch (cause) {
      error = describeAccountError(cause);
    } finally {
      busy = false;
    }
  }
</script>

<div class="page">
  <main class="card">
    <h1 class="brand"><span class="brand__mark">S</span> SlotSync</h1>
    <p class="subtitle">设置新密码</p>

    {#if error}
      <p class="message message--error" role="alert">{error}</p>
    {/if}
    {#if !token}
      <p class="message message--error" role="alert">重置链接无效或缺少令牌。</p>
      <a class="button--ghost button--block button-link" href="/forgot-password">重新发送重置邮件</a>
    {:else if done}
      <p class="message message--success" role="status">密码已重置，请使用新密码登录。</p>
      <a class="button--primary button--block button-link" href="/login">前往登录</a>
    {:else}
      <form onsubmit={submit}>
        <div class="field">
          <label for="password">新密码</label>
          <input
            id="password"
            name="password"
            type="password"
            autocomplete="new-password"
            required
            bind:value={password}
          />
          <p class="hint">至少 8 个字符，最长 72 字节。</p>
        </div>
        <div class="field">
          <label for="confirm">确认新密码</label>
          <input
            id="confirm"
            name="confirm"
            type="password"
            autocomplete="new-password"
            required
            bind:value={confirm}
          />
        </div>
        <button class="button--primary" type="submit" disabled={busy}>
          {busy ? '提交中…' : '重置密码'}
        </button>
      </form>
      <p class="auth-links"><a href="/login">返回登录</a></p>
    {/if}
  </main>
  <p class="footer">SlotSync 网关 · 数据留在你自己手里</p>
</div>
