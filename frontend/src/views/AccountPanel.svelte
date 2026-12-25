<script lang="ts">
  import {
    activateTotp,
    changePassword,
    checkPassword,
    deleteAccount,
    disableTotp,
    enrollTotp,
    requestEmailChange,
    resendVerification,
    type Account,
    type TotpEnrollment,
  } from '../lib/account.js';
  import {
    deletePasskey,
    formatDateTime,
    listPasskeys,
    shortId,
    type PasskeyInfo,
  } from '../lib/control.js';
  import { encodeQr, qrSvg } from '../lib/qr.js';
  import { passkeysLoadKey } from '../lib/passkeys.js';
  import { passkeysSupported, registerPasskey } from '../lib/webauthn.js';

  interface Props {
    account: Account;
    onChanged: () => Promise<void>;
    onError: (cause: unknown) => string;
  }

  let { account, onChanged, onError }: Props = $props();

  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);
  let busy = $state<string | null>(null);

  let passkeys = $state<PasskeyInfo[]>([]);
  let passkeysLoading = $state(false);
  let passkeyLabel = $state('');
  const passkeyAvailable = passkeysSupported();

  let currentPassword = $state('');
  let newPassword = $state('');
  let confirmPassword = $state('');

  let totpEnrollment = $state<TotpEnrollment | null>(null);
  let totpCode = $state('');
  let totpPassword = $state('');
  let totpSecretCopied = $state(false);

  const totpQr = $derived.by(() => {
    if (!totpEnrollment) return null;
    try {
      return qrSvg(encodeQr(totpEnrollment.otpauth_uri));
    } catch {
      return null;
    }
  });

  let newEmail = $state('');
  let deletePassword = $state('');

  let passkeysLoadedFor = '';

  // 验证邮箱后 account.email_verified 会从 false 变成 true；此时重新拉取
  // passkey 列表，而不是只在首次挂载时检查一次。
  $effect(() => {
    const key = passkeysLoadKey(account.email_verified, account.user_id);
    if (passkeysLoadedFor === key) return;
    passkeysLoadedFor = key;
    if (key) void loadPasskeys();
  });

  async function loadPasskeys(): Promise<void> {
    passkeysLoading = true;
    try {
      passkeys = await listPasskeys();
    } catch (cause) {
      error = onError(cause);
    } finally {
      passkeysLoading = false;
    }
  }

  async function resendEmail(): Promise<void> {
    error = null;
    notice = null;
    busy = 'resend';
    try {
      await resendVerification(account.email);
      notice = `验证邮件已发送至 ${account.email}，请查收。`;
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = null;
    }
  }

  async function savePassword(event: SubmitEvent): Promise<void> {
    event.preventDefault();
    error = null;
    notice = null;
    if (!currentPassword) {
      error = '请输入当前密码。';
      return;
    }
    const problem = checkPassword(newPassword);
    if (problem) {
      error = problem;
      return;
    }
    if (newPassword !== confirmPassword) {
      error = '两次输入的新密码不一致。';
      return;
    }
    busy = 'password';
    try {
      await changePassword(currentPassword, newPassword);
      currentPassword = '';
      newPassword = '';
      confirmPassword = '';
      notice = '密码已修改。';
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = null;
    }
  }

  async function beginTotpEnroll(): Promise<void> {
    error = null;
    notice = null;
    busy = 'enroll';
    try {
      totpEnrollment = await enrollTotp();
      totpCode = '';
      totpSecretCopied = false;
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = null;
    }
  }

  async function activate(): Promise<void> {
    error = null;
    notice = null;
    const code = totpCode.trim();
    if (!code) {
      error = '请输入动态码。';
      return;
    }
    busy = 'activate';
    try {
      await activateTotp(code);
      totpEnrollment = null;
      totpCode = '';
      totpSecretCopied = false;
      notice = '两步验证已开启。';
      await onChanged();
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = null;
    }
  }

  function cancelTotpEnroll(): void {
    totpEnrollment = null;
    totpCode = '';
    totpSecretCopied = false;
  }

  async function copyTotpSecret(): Promise<void> {
    if (!totpEnrollment) return;
    error = null;
    try {
      await navigator.clipboard.writeText(totpEnrollment.secret);
      totpSecretCopied = true;
    } catch {
      error = '无法访问剪贴板，请展开手动设置后选择并复制密钥。';
    }
  }

  async function disable(): Promise<void> {
    error = null;
    notice = null;
    if (!totpPassword) {
      error = '请输入当前密码。';
      return;
    }
    busy = 'disable';
    try {
      await disableTotp(totpPassword);
      totpPassword = '';
      notice = '两步验证已关闭。';
      await onChanged();
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = null;
    }
  }

  async function changeEmail(event: SubmitEvent): Promise<void> {
    event.preventDefault();
    error = null;
    notice = null;
    const mail = newEmail.trim();
    if (!mail) {
      error = '请填写新邮箱。';
      return;
    }
    busy = 'email';
    try {
      await requestEmailChange(mail);
      newEmail = '';
      notice = '确认邮件已发送至新邮箱，请查收并点击链接完成变更。';
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = null;
    }
  }

  async function addPasskey(event: SubmitEvent): Promise<void> {
    event.preventDefault();
    error = null;
    notice = null;
    if (!passkeyAvailable) {
      error = '当前浏览器不支持 Passkey。';
      return;
    }
    busy = 'passkey-add';
    try {
      await registerPasskey(passkeyLabel.trim() || '我的设备');
      passkeyLabel = '';
      notice = 'Passkey 已添加。';
      await loadPasskeys();
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = null;
    }
  }

  async function removePasskey(passkey: PasskeyInfo): Promise<void> {
    if (!window.confirm('删除这个 Passkey？删除后无法再用它登录。')) return;
    error = null;
    notice = null;
    busy = `passkey-del:${passkey.credential_id}`;
    try {
      await deletePasskey(passkey.credential_id);
      notice = 'Passkey 已删除。';
      await loadPasskeys();
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = null;
    }
  }

  async function removeAccount(event: SubmitEvent): Promise<void> {
    event.preventDefault();
    error = null;
    notice = null;
    if (!deletePassword) {
      error = '请输入密码以确认删除账号。';
      return;
    }
    if (!window.confirm('永久删除账号及其全部空间、槽位、令牌和会话？此操作不可撤销。')) return;
    busy = 'delete-account';
    try {
      await deleteAccount(deletePassword);
      window.location.assign('/login');
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = null;
    }
  }
</script>

<div class="panel-stack">
  {#if error}
    <p class="message message--error" role="alert">{error}</p>
  {/if}
  {#if notice}
    <p class="message message--success" role="status">{notice}</p>
  {/if}

  <section class="panel-card">
    <div class="panel-card__head">
      <h2>账号信息</h2>
    </div>
    <dl class="detail-list">
      <dt>邮箱</dt>
      <dd>
        {account.email}
        <span class={account.email_verified ? 'badge badge--granted' : 'badge'}>
          {account.email_verified ? '已验证' : '未验证'}
        </span>
      </dd>
      <dt>创建时间</dt>
      <dd>{formatDateTime(account.created_at)}</dd>
      <dt>两步验证</dt>
      <dd>{account.totp_enabled ? '已开启' : '未开启'}</dd>
    </dl>
  </section>

  {#if !account.email_verified}
    <section class="panel-card">
      <div class="panel-card__head">
        <h2>验证邮箱</h2>
      </div>
      <p class="hint">邮箱尚未验证。验证完成前，数据相关操作会被禁用。</p>
      <button class="button--primary button--inline" type="button" disabled={busy !== null} onclick={resendEmail}>
        {busy === 'resend' ? '发送中…' : '重新发送验证邮件'}
      </button>
    </section>
  {/if}

  <section class="panel-card">
    <div class="panel-card__head">
      <h2>修改密码</h2>
    </div>
    <form onsubmit={savePassword}>
      <div class="field">
        <label for="current-password">当前密码</label>
        <input id="current-password" type="password" autocomplete="current-password" required bind:value={currentPassword} />
      </div>
      <div class="field">
        <label for="new-password">新密码</label>
        <input id="new-password" type="password" autocomplete="new-password" required bind:value={newPassword} />
        <p class="hint">至少 8 个字符，最长 72 字节。</p>
      </div>
      <div class="field">
        <label for="confirm-password">确认新密码</label>
        <input id="confirm-password" type="password" autocomplete="new-password" required bind:value={confirmPassword} />
      </div>
      <button class="button--primary button--inline" type="submit" disabled={busy !== null}>
        {busy === 'password' ? '保存中…' : '修改密码'}
      </button>
    </form>
  </section>

  <section class="panel-card">
    <div class="panel-card__head">
      <h2>两步验证（TOTP）</h2>
    </div>
    {#if account.totp_enabled}
      <p class="hint">两步验证已开启。关闭后登录将不再要求动态码。</p>
      <div class="field">
        <label for="totp-disable-password">当前密码</label>
        <input id="totp-disable-password" type="password" autocomplete="current-password" bind:value={totpPassword} />
      </div>
      <button class="button--danger button--inline" type="button" disabled={busy !== null} onclick={disable}>
        {busy === 'disable' ? '关闭中…' : '关闭两步验证'}
      </button>
    {:else if totpEnrollment}
      <p class="hint">使用验证器应用扫描下方二维码，然后输入 6 位动态码完成开启。二维码仅在当前浏览器生成。</p>
      <div class="totp-enroll">
        {#if totpQr}
          <div class="totp-qr">
            <svg
              viewBox={`0 0 ${totpQr.viewSize} ${totpQr.viewSize}`}
              role="img"
              aria-label="用于开启两步验证的 TOTP 二维码"
              shape-rendering="crispEdges"
            >
              <rect width={totpQr.viewSize} height={totpQr.viewSize} fill="#ffffff"></rect>
              <path d={totpQr.path} fill="#000000"></path>
            </svg>
          </div>
        {:else}
          <p class="message message--error">二维码生成失败，请使用下方手动密钥添加。</p>
        {/if}
        <div class="totp-instructions">
          <p class="hint">推荐使用支持 TOTP 的验证器 App（如 Bitwarden、1Password、Microsoft Authenticator 或 Google Authenticator）。</p>
          <details class="totp-manual">
            <summary>无法扫码？手动输入密钥</summary>
            <p class="hint">在验证器中选择“输入设置密钥”，粘贴以下密钥并选择时间型（TOTP）。</p>
            <div class="totp-secret-row">
              <code class="mono totp-secret">{totpEnrollment.secret}</code>
              <button class="button--ghost button--small" type="button" onclick={copyTotpSecret}>
                {totpSecretCopied ? '已复制' : '复制密钥'}
              </button>
            </div>
          </details>
        </div>
      </div>
      <div class="field">
        <label for="totp-code">动态码</label>
        <input id="totp-code" type="text" inputmode="numeric" autocomplete="one-time-code" bind:value={totpCode} />
      </div>
      <div class="row-actions">
        <button class="button--primary button--inline" type="button" disabled={busy !== null} onclick={activate}>
          {busy === 'activate' ? '验证中…' : '验证并开启'}
        </button>
        <button class="button--ghost button--inline" type="button" disabled={busy !== null} onclick={cancelTotpEnroll}>
          取消
        </button>
      </div>
    {:else}
      <p class="hint">开启后，使用密码登录时需要额外输入验证器中的动态码。</p>
      <button class="button--primary button--inline" type="button" disabled={busy !== null} onclick={beginTotpEnroll}>
        {busy === 'enroll' ? '请稍候…' : '开启两步验证'}
      </button>
    {/if}
  </section>

  <section class="panel-card">
    <div class="panel-card__head">
      <h2>更换邮箱</h2>
    </div>
    <form onsubmit={changeEmail}>
      <div class="field">
        <label for="new-email">新邮箱</label>
        <input id="new-email" name="new-email" type="email" autocomplete="email" required bind:value={newEmail} />
        <p class="hint">会向新邮箱发送确认邮件，确认后登录邮箱才会更新。</p>
      </div>
      <button class="button--primary button--inline" type="submit" disabled={busy !== null}>
        {busy === 'email' ? '发送中…' : '发送确认邮件'}
      </button>
    </form>
  </section>

  <section class="panel-card">
    <div class="panel-card__head">
      <h2>Passkey</h2>
      <span class="muted">{passkeys.length} 个</span>
    </div>
    {#if !account.email_verified}
      <p class="muted">验证邮箱后可以管理 Passkey。</p>
    {:else}
      <p class="hint">Passkey 可用于免密码登录，需要当前浏览器支持 WebAuthn。</p>
      {#if passkeysLoading}
        <p class="muted">正在加载 Passkey…</p>
      {:else if passkeys.length === 0}
        <p class="muted">还没有添加 Passkey。</p>
      {:else}
        <div class="table-wrap">
          <table>
            <thead>
              <tr>
                <th>凭据</th>
                <th>标签</th>
                <th>添加时间</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {#each passkeys as passkey (passkey.credential_id)}
                <tr>
                  <td class="mono" title={passkey.credential_id}>{shortId(passkey.credential_id, 16)}</td>
                  <td>{passkey.label || '—'}</td>
                  <td>{formatDateTime(passkey.created_at)}</td>
                  <td>
                    <button
                      class="button--small button--danger"
                      type="button"
                      disabled={busy !== null}
                      onclick={() => removePasskey(passkey)}
                    >
                      {busy === `passkey-del:${passkey.credential_id}` ? '删除中…' : '删除'}
                    </button>
                  </td>
                </tr>
              {/each}
            </tbody>
          </table>
        </div>
      {/if}
      {#if passkeyAvailable}
        <form class="inline-form" onsubmit={addPasskey}>
          <div class="field field--grow">
            <label for="passkey-label">Passkey 标签</label>
            <input id="passkey-label" type="text" autocomplete="off" placeholder="例如：我的笔记本电脑" bind:value={passkeyLabel} />
          </div>
          <button class="button--primary button--inline" type="submit" disabled={busy !== null}>
            {busy === 'passkey-add' ? '请稍候…' : '添加 Passkey'}
          </button>
        </form>
      {:else}
        <p class="hint">当前浏览器不支持 Passkey。</p>
      {/if}
    {/if}
  </section>

  <section class="panel-card panel-card--danger">
    <div class="panel-card__head">
      <h2>删除账号</h2>
    </div>
    <p class="hint">删除账号会永久清除账号及其全部数据，无法恢复。请输入密码确认。</p>
    <form onsubmit={removeAccount}>
      <div class="field">
        <label for="delete-password">当前密码</label>
        <input id="delete-password" type="password" autocomplete="current-password" required bind:value={deletePassword} />
      </div>
      <button class="button--danger button--inline" type="submit" disabled={busy !== null}>
        {busy === 'delete-account' ? '删除中…' : '永久删除账号'}
      </button>
    </form>
  </section>
</div>
