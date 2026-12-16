<script lang="ts">
  import { describeAccountError, resendVerification } from '../lib/account.js';

  interface Props {
    email: string;
    onClose: () => void;
    onVerified: () => Promise<boolean>;
  }

  let { email, onClose, onVerified }: Props = $props();

  let busy = $state<'resend' | 'check' | null>(null);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);

  async function resend(): Promise<void> {
    error = null;
    notice = null;
    busy = 'resend';
    try {
      await resendVerification(email);
      notice = '验证邮件已重新发送，请查收邮箱。';
    } catch (cause) {
      error = describeAccountError(cause);
    } finally {
      busy = null;
    }
  }

  async function check(): Promise<void> {
    error = null;
    notice = null;
    busy = 'check';
    try {
      const verified = await onVerified();
      if (!verified) notice = '邮箱尚未验证，请点击邮件中的链接后再试。';
    } catch (cause) {
      error = describeAccountError(cause);
    } finally {
      busy = null;
    }
  }
</script>

<div class="modal-backdrop">
  <div class="modal card" role="dialog" aria-modal="true" aria-labelledby="verify-email-title">
    <h2 id="verify-email-title">验证你的邮箱</h2>
    <p class="modal__text">
      {#if email}
        {email} 尚未验证。
      {:else}
        你的邮箱尚未验证。
      {/if}
      请查收验证邮件并点击其中的链接；验证完成前，空间、槽位等数据操作会被暂时禁用。
    </p>
    {#if !email}
      <p class="hint">登录时没有留下邮箱地址；请退出后重新登录并填写邮箱，以便重发验证邮件。</p>
    {/if}
    {#if error}
      <p class="message message--error" role="alert">{error}</p>
    {/if}
    {#if notice}
      <p class="message message--success" role="status">{notice}</p>
    {/if}
    <div class="modal__actions">
      <button class="button--primary" type="button" disabled={busy !== null || !email} onclick={resend}>
        {busy === 'resend' ? '发送中…' : '重新发送验证邮件'}
      </button>
      <button class="button--ghost" type="button" disabled={busy !== null} onclick={check}>
        {busy === 'check' ? '检查中…' : '我已验证，刷新'}
      </button>
      <button class="button--ghost" type="button" disabled={busy !== null} onclick={onClose}>
        稍后验证
      </button>
    </div>
  </div>
</div>
