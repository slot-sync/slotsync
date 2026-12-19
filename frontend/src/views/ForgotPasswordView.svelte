<script lang="ts">
  import { describeAccountError, requestPasswordReset } from '../lib/account.js';

  const initialEmail = new URLSearchParams(window.location.search).get('email') ?? '';

  let email = $state(initialEmail);
  let busy = $state(false);
  let error = $state<string | null>(null);
  let sent = $state(false);

  async function submit(event: SubmitEvent): Promise<void> {
    event.preventDefault();
    error = null;
    const mail = email.trim();
    if (!mail) {
      error = '请填写邮箱。';
      return;
    }
    busy = true;
    try {
      await requestPasswordReset(mail);
      sent = true;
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
    <p class="subtitle">重置密码</p>

    {#if error}
      <p class="message message--error" role="alert">{error}</p>
    {/if}
    {#if sent}
      <p class="message message--success" role="status">
        如果该邮箱已注册，我们已发送重置邮件。请查收邮件并按链接操作。
      </p>
      <a class="button--ghost button--block button-link" href="/login">返回登录</a>
    {:else}
      <form onsubmit={submit}>
        <div class="field">
          <label for="email">邮箱</label>
          <input id="email" name="email" type="email" autocomplete="username" required bind:value={email} />
          <p class="hint">我们会向该邮箱发送一封包含重置链接的邮件。</p>
        </div>
        <button class="button--primary" type="submit" disabled={busy}>
          {busy ? '发送中…' : '发送重置邮件'}
        </button>
      </form>
      <p class="auth-links"><a href="/login">返回登录</a></p>
    {/if}
  </main>
  <p class="footer">SlotSync 网关 · 数据留在你自己手里</p>
</div>
