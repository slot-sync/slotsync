<script lang="ts">
  import { onMount } from 'svelte';
  import { ApiError } from '../lib/api.js';
  import {
    clearPendingVerification,
    describeAccountError,
    fetchAccount,
    logout,
    readPendingVerification,
    type Account,
  } from '../lib/account.js';
  import {
    describeApiError,
    getHeatmap,
    getUsage,
    listClients,
    type ClientSummary,
    type HeatmapDay,
    type Usage,
  } from '../lib/control.js';
  import { readPolicyPrefill, type PolicyPrefill } from '../lib/policy.js';
  import { loginTarget } from '../lib/target.js';
  import AccountPanel from './AccountPanel.svelte';
  import AdminPanel from './AdminPanel.svelte';
  import EmailVerificationModal from './EmailVerificationModal.svelte';
  import OverviewPanel from './OverviewPanel.svelte';
  import SessionsPanel from './SessionsPanel.svelte';
  import SlotsPanel from './SlotsPanel.svelte';
  import SpacesPanel from './SpacesPanel.svelte';
  import TokensPanel from './TokensPanel.svelte';

  type Tab = 'overview' | 'spaces' | 'slots' | 'tokens' | 'sessions' | 'account' | 'admin';

  const TABS: Array<{ id: Tab; label: string }> = [
    { id: 'overview', label: '概览' },
    { id: 'spaces', label: '空间' },
    { id: 'slots', label: '槽位' },
    { id: 'tokens', label: '设备令牌' },
    { id: 'sessions', label: '登录会话' },
    { id: 'account', label: '账号' },
    { id: 'admin', label: '实例管理' },
  ];
  const TAB_KEY = 'slotsync.dashboard.tab';

  function isTab(value: string | null): value is Tab {
    return value !== null && TABS.some((item) => item.id === value);
  }

  const initialPolicyPrefill = readPolicyPrefill(window.location.search);

  function initialTab(): Tab {
    if (initialPolicyPrefill.status !== 'none') return 'spaces';
    const fromUrl = new URLSearchParams(window.location.search).get('tab');
    if (isTab(fromUrl)) return fromUrl;
    const stored = sessionStorage.getItem(TAB_KEY);
    return isTab(stored) ? stored : 'overview';
  }

  let account = $state<Account | null>(null);
  let usage = $state<Usage | null>(null);
  let clients = $state<ClientSummary[]>([]);
  let heatmap = $state<HeatmapDay[]>([]);
  let tab = $state<Tab>(initialTab());
  let policyPrefill = $state<PolicyPrefill>(initialPolicyPrefill);
  let loading = $state(true);
  let refreshing = $state(false);
  let logoutBusy = $state(false);
  let fatalError = $state<string | null>(null);
  let verificationOpen = $state(false);
  let resourcesLoaded = $state(false);
  // 待验证账号的 `/cp/v1/account/me` 会 403，拿不到 `account`；用登录时带过来的
  // 邮箱渲染验证界面，避免落到空白控制台。
  let pendingEmail = $state<string | null>(readPendingVerification()?.email ?? null);
  // 管理入口只对管理员显示；真正的权限强制在后端（非管理员直连 /cp/v1/admin/** 得到 403）。
  let visibleTabs = $derived(TABS.filter((item) => item.id !== 'admin' || account?.is_admin === true));

  onMount(() => {
    void refresh(true);
  });

  function handleFatal(cause: unknown): boolean {
    if (!(cause instanceof ApiError)) return false;
    if (cause.status === 401) {
      window.location.assign(loginTarget(window.location.pathname, window.location.search));
      return true;
    }
    if (cause.code === 'email_verification_required') {
      verificationOpen = true;
      if (account) account = { ...account, email_verified: false };
      else if (pendingEmail === null) pendingEmail = readPendingVerification()?.email ?? '';
      return true;
    }
    return false;
  }

  function reportError(cause: unknown): string {
    if (handleFatal(cause)) return '';
    return describeApiError(cause);
  }

  function reportAccountError(cause: unknown): string {
    if (handleFatal(cause)) return '';
    return describeAccountError(cause);
  }

  async function loadResources(): Promise<void> {
    try {
      // 只有概览需要聚合数据（用量 / 热力图 / 完整 cid 集合统计）。tokens、sessions、
      // spaces、slots 四个列表页各自按需分页加载（#53），控制台不再为它们预取全量列表。
      const [nextUsage, nextClients, nextHeatmap] = await Promise.all([
        getUsage(),
        listClients(),
        getHeatmap(),
      ]);
      usage = nextUsage;
      clients = nextClients;
      heatmap = nextHeatmap;
      resourcesLoaded = true;
    } catch (cause) {
      if (handleFatal(cause)) return;
      fatalError = describeApiError(cause);
    }
  }

  async function refresh(showSpinner = false): Promise<void> {
    if (showSpinner) loading = true;
    refreshing = true;
    fatalError = null;
    try {
      const me = await fetchAccount();
      account = me;
      pendingEmail = null;
      clearPendingVerification();
      if (tab === 'admin' && !me.is_admin) selectTab('overview');
      if (!me.email_verified) {
        verificationOpen = true;
        resourcesLoaded = false;
        return;
      }
      // 非概览页签不预取聚合数据；切回概览时按需加载。
      if (tab === 'overview') await loadResources();
      else resourcesLoaded = true;
    } catch (cause) {
      if (!handleFatal(cause)) fatalError = describeApiError(cause);
    } finally {
      refreshing = false;
      if (showSpinner) loading = false;
    }
  }

  async function checkVerified(): Promise<boolean> {
    try {
      const me = await fetchAccount();
      account = me;
      pendingEmail = null;
      clearPendingVerification();
      if (!me.email_verified) return false;
      verificationOpen = false;
      if (tab === 'overview') await loadResources();
      else resourcesLoaded = true;
      return true;
    } catch (cause) {
      if (!handleFatal(cause)) fatalError = describeApiError(cause);
      return false;
    }
  }

  function selectTab(next: Tab): void {
    tab = next;
    if (next === 'overview' && !resourcesLoaded && account?.email_verified) void loadResources();
    sessionStorage.setItem(TAB_KEY, next);
    const url = new URL(window.location.href);
    url.searchParams.set('tab', next);
    window.history.replaceState(null, '', url.toString());
  }

  /// 预填参数只消费一次：应用后从 URL 移除，避免刷新后覆盖用户后续编辑。
  function consumePolicyPrefill(): void {
    policyPrefill = { status: 'none' };
    const url = new URL(window.location.href);
    url.searchParams.delete('policy');
    url.searchParams.delete('cid');
    window.history.replaceState(null, '', url.toString());
  }

  async function handleLogout(): Promise<void> {
    logoutBusy = true;
    try {
      await logout();
    } catch {
      // 会话可能已经过期：仍然回到登录页。
    } finally {
      logoutBusy = false;
      sessionStorage.removeItem(TAB_KEY);
      sessionStorage.removeItem('slotsync.dashboard.cid');
      sessionStorage.removeItem('slotsync.dashboard.pendingCid');
      clearPendingVerification();
      window.location.assign('/login');
    }
  }
</script>

<svelte:head>
  <title>{account ? `${account.email} · ` : pendingEmail ? `${pendingEmail} · ` : ''}SlotSync 控制台</title>
</svelte:head>

<div class="dashboard">
  <header class="dashboard__header">
    <a class="brand" href="/dashboard">
      <span class="brand__mark">S</span>
      <span>SlotSync</span>
    </a>
    <div class="dashboard__account">
      {#if account || pendingEmail !== null}
        <span class="dashboard__email">{account?.email ?? pendingEmail}</span>
        {#if account}
          <span class={account.email_verified ? 'badge badge--granted' : 'badge'}>
            {account.email_verified ? '邮箱已验证' : '邮箱未验证'}
          </span>
        {:else}
          <span class="badge">邮箱未验证</span>
        {/if}
      {/if}
      <button class="button--ghost button--small" type="button" disabled={refreshing} onclick={() => refresh()}>
        {refreshing ? '刷新中…' : '刷新'}
      </button>
      <button class="button--ghost button--small" type="button" disabled={logoutBusy} onclick={handleLogout}>
        {logoutBusy ? '退出中…' : '退出登录'}
      </button>
    </div>
  </header>

  {#if loading}
    <main class="dashboard__main dashboard__main--center">
      <p class="muted">正在加载控制台…</p>
    </main>
  {:else if fatalError}
    <main class="dashboard__main dashboard__main--center">
      <section class="panel-card">
        <p class="message message--error" role="alert">{fatalError}</p>
        <button class="button--primary button--inline" type="button" onclick={() => refresh(true)}>重试</button>
      </section>
    </main>
  {:else if pendingEmail !== null}
    <main class="dashboard__main dashboard__main--center">
      <section class="panel-card">
        <div class="panel-card__head">
          <h2>验证邮箱</h2>
        </div>
        <p class="message message--error">邮箱尚未验证，数据相关功能已暂时禁用。</p>
        {#if pendingEmail}
          <p class="hint">验证邮件已发送至 {pendingEmail}，请查收并点击确认链接。</p>
        {:else}
          <p class="hint">请查收验证邮件并点击确认链接。</p>
        {/if}
        <button class="button--primary button--inline" type="button" onclick={() => (verificationOpen = true)}>
          验证邮箱
        </button>
      </section>
    </main>
  {:else if account}
    <div class="dashboard__layout">
      <nav class="dashboard__nav" aria-label="控制台导航">
        {#each visibleTabs as item (item.id)}
          <button
            class:active={tab === item.id}
            type="button"
            aria-current={tab === item.id ? 'page' : undefined}
            onclick={() => selectTab(item.id)}
          >
            {item.label}
          </button>
        {/each}
      </nav>

      <main class="dashboard__main">
        {#if !account.email_verified}
          <div class="message message--error dashboard__banner">
            <span>邮箱尚未验证，数据相关功能已暂时禁用。</span>
            <button class="button--small button--danger" type="button" onclick={() => (verificationOpen = true)}>
              验证邮箱
            </button>
          </div>
        {/if}

        {#if tab === 'overview'}
          {#if resourcesLoaded}
            <OverviewPanel {usage} {clients} {heatmap} />
          {:else}
            <section class="panel-card"><p class="muted">验证邮箱后可查看概览。</p></section>
          {/if}
        {:else if tab === 'spaces'}
          {#if resourcesLoaded}
            <SpacesPanel
              prefill={policyPrefill}
              onPrefillConsumed={consumePolicyPrefill}
              onChanged={() => refresh()}
              onError={reportError}
            />
          {:else}
            <section class="panel-card"><p class="muted">验证邮箱后可管理空间。</p></section>
          {/if}
        {:else if tab === 'slots'}
          {#if resourcesLoaded}
            <SlotsPanel onChanged={() => refresh()} />
          {:else}
            <section class="panel-card"><p class="muted">验证邮箱后可管理槽位。</p></section>
          {/if}
        {:else if tab === 'tokens'}
          {#if resourcesLoaded}
            <TokensPanel onChanged={() => refresh()} onError={reportError} />
          {:else}
            <section class="panel-card"><p class="muted">验证邮箱后可管理设备令牌。</p></section>
          {/if}
        {:else if tab === 'sessions'}
          {#if resourcesLoaded}
            <SessionsPanel onChanged={() => refresh()} onError={reportError} />
          {:else}
            <section class="panel-card"><p class="muted">验证邮箱后可查看登录会话。</p></section>
          {/if}
        {:else if tab === 'account'}
          <AccountPanel {account} onChanged={() => refresh()} onError={reportAccountError} />
        {:else if tab === 'admin' && account.is_admin}
          {#if account.email_verified}
            <AdminPanel onChanged={() => refresh()} onError={reportError} />
          {:else}
            <section class="panel-card"><p class="muted">验证邮箱后可管理实例。</p></section>
          {/if}
        {/if}
      </main>
    </div>
  {/if}
</div>

{#if verificationOpen && (account || pendingEmail !== null)}
  <EmailVerificationModal
    email={account?.email ?? pendingEmail ?? ''}
    onClose={() => (verificationOpen = false)}
    onVerified={checkVerified}
  />
{/if}
