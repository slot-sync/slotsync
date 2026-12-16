<script lang="ts">
  import { onMount } from 'svelte';
  import { ApiError } from '../lib/api.js';
  import {
    checkPassword,
    clearPendingVerification,
    describeAccountError,
    fetchAccount,
    login,
    register,
    rememberPendingVerification,
  } from '../lib/account.js';
  import { readAuthorizationRequest, readContinueTarget } from '../lib/target.js';
  import { loginWithPasskey, passkeysSupported } from '../lib/webauthn.js';

  interface Props {
    mode: 'login' | 'register';
  }

  let { mode }: Props = $props();

  const continueTarget = readContinueTarget(window.location.search);
  const request = continueTarget ? readAuthorizationRequest(continueTarget) : null;

  let email = $state('');
  let password = $state('');
  let totpCode = $state('');
  let totpRequired = $state(false);
  let busy = $state(false);
  let error = $state<string | null>(null);
  const passkeyAvailable = passkeysSupported();

  const loginHref = $derived(
    continueTarget ? `/login?continue=${encodeURIComponent(continueTarget)}` : '/login',
  );
  const registerHref = $derived(
    continueTarget ? `/register?continue=${encodeURIComponent(continueTarget)}` : '/register',
  );

  onMount(() => {
    // 已经有会话就直接回到授权请求或控制台，避免用户重复登录。
    void fetchAccount()
      .then(() => window.location.assign(continueTarget ?? '/dashboard'))
      .catch(() => undefined);
  });

  function finishLogin(): void {
    window.location.assign(continueTarget ?? '/dashboard');
  }

  /// Passkey 登录响应没有 `email_verified`：用 `/me` 探测一次；待验证账号会拿到
  /// 403 `email_verification_required`，此时退回登录表单里的邮箱。
  async function rememberPasskeyVerification(mail: string): Promise<void> {
    try {
      const me = await fetchAccount();
      rememberPendingVerification(me.email, me.email_verified);
    } catch (cause) {
      if (cause instanceof ApiError && cause.code === 'email_verification_required') {
        rememberPendingVerification(mail, false);
      } else {
        clearPendingVerification();
      }
    }
  }

  async function submit(event: SubmitEvent): Promise<void> {
    event.preventDefault();
    error = null;

    const mail = email.trim();
    if (!mail) {
      error = '请填写邮箱。';
      return;
    }
    if (mode === 'register') {
      const problem = checkPassword(password);
      if (problem) {
        error = problem;
        return;
      }
    }

    busy = true;
    try {
      if (mode === 'register') {
        await register(mail, password);
        // 注册接口不建立会话：注册成功后自动登录一次。
        const summary = await login(mail, password);
        rememberPendingVerification(mail, summary.email_verified);
      } else {
        const summary = await login(mail, password, totpRequired ? totpCode.trim() : undefined);
        rememberPendingVerification(mail, summary.email_verified);
      }
      finishLogin();
    } catch (cause) {
      if (
        mode === 'login' &&
        cause instanceof ApiError &&
        (cause.code === 'totp_required' || cause.message === 'totp is required')
      ) {
        totpRequired = true;
        error = '该账号已开启两步验证，请输入动态码。';
        return;
      }
      error = describeAccountError(cause);
    } finally {
      busy = false;
    }
  }

  async function submitPasskey(): Promise<void> {
    error = null;
    busy = true;
    try {
      const mail = email.trim();
      await loginWithPasskey(mail || undefined);
      await rememberPasskeyVerification(mail);
      finishLogin();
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
    <p class="subtitle">
      {mode === 'login' ? '登录以继续同步你的数据。' : '创建账号，开始同步你的数据。'}
    </p>

    {#if request}
      <section class="notice">
        <h2>应用正在请求访问你的 SlotSync 数据</h2>
        {#if request.clientId}
          <p>客户端：<span class="mono">{request.clientId}</span></p>
        {/if}
        {#if request.scopes.length > 0}
          <ul class="scope-list">
            {#each request.scopes as scope (scope)}
              <li class="scope">
                <div class="scope__body">
                  <div class="scope__title mono">{scope}</div>
                </div>
              </li>
            {/each}
          </ul>
        {/if}
        <p>登录后你会逐项确认要授予的权限。</p>
      </section>
    {/if}

    <nav class="tabs">
      <a href={loginHref} aria-current={mode === 'login' ? 'page' : undefined}>登录</a>
      <a href={registerHref} aria-current={mode === 'register' ? 'page' : undefined}>注册</a>
    </nav>

    {#if error}
      <p class="message message--error" role="alert">{error}</p>
    {/if}

    <form onsubmit={submit}>
      <div class="field">
        <label for="email">邮箱</label>
        <input id="email" name="email" type="email" autocomplete="username" required bind:value={email} />
      </div>
      <div class="field">
        <label for="password">密码</label>
        <input
          id="password"
          name="password"
          type="password"
          autocomplete={mode === 'login' ? 'current-password' : 'new-password'}
          required
          bind:value={password}
        />
        {#if mode === 'register'}
          <p class="hint">至少 8 个字符，最长 72 字节。</p>
        {/if}
      </div>
      {#if mode === 'login' && totpRequired}
        <div class="field">
          <label for="totp">两步验证动态码</label>
          <input
            id="totp"
            name="totp"
            type="text"
            inputmode="numeric"
            autocomplete="one-time-code"
            required
            bind:value={totpCode}
          />
          <p class="hint">输入验证器中当前显示的 6 位动态码。</p>
        </div>
      {/if}
      <button class="button--primary" type="submit" disabled={busy}>
        {busy ? '处理中…' : mode === 'login' ? '登录' : '注册并登录'}
      </button>
    </form>

    {#if mode === 'login'}
      <p class="auth-links">
        <a href={email.trim() ? `/forgot-password?email=${encodeURIComponent(email.trim())}` : '/forgot-password'}>
          忘记密码？
        </a>
      </p>
      {#if passkeyAvailable}
        <div class="divider"><span>或</span></div>
        <button class="button--ghost button--block" type="button" disabled={busy} onclick={submitPasskey}>
          使用 Passkey 登录
        </button>
      {/if}
    {/if}
  </main>

  <p class="footer">SlotSync 网关 · 数据留在你自己手里</p>
</div>
