<script lang="ts">
  import { onMount } from 'svelte';
  import { ApiError } from '../lib/api.js';
  import { fetchAccount, logout, type Account } from '../lib/account.js';
  import {
    describeApiError,
    getClientPolicy,
    listClients,
    putClientPolicy,
    type ClientSummary,
  } from '../lib/control.js';
  import { prettyPolicy, readPolicyPrefill, validatePolicy } from '../lib/policy.js';
  import { loginTarget } from '../lib/target.js';

  /// 策略编辑是独立任务，不是 cid 管理的一部分（#108）：本页有自己的路由
  /// `/policy`，应用预填链接直接落到这里，不再经过空间管理选项卡。
  let account = $state<Account | null>(null);
  let clients = $state<ClientSummary[]>([]);
  let cid = $state('');
  let policy = $state('');
  let loading = $state(true);
  let loadingPolicy = $state(false);
  let saving = $state(false);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);
  let loadedCid = $state<string | null>(null);

  const prefill = readPolicyPrefill(window.location.search);

  onMount(() => {
    void init();
  });

  async function init(): Promise<void> {
    loading = true;
    error = null;
    try {
      account = await fetchAccount();
      clients = await listClients();
      applyPrefill();
    } catch (cause) {
      reportError(cause);
    } finally {
      loading = false;
    }
  }

  function reportError(cause: unknown): void {
    if (cause instanceof ApiError && cause.status === 401) {
      window.location.assign(loginTarget(window.location.pathname, window.location.search));
      return;
    }
    error = describeApiError(cause);
  }

  /// 预填只应用一次，且绝不自动保存：用户核对、编辑后自己点保存。
  function applyPrefill(): void {
    if (prefill.status === 'none') {
      if (clients.length > 0) void selectCid(clients[0]!.cid);
      return;
    }
    // 消费后立即从 URL 移除，避免刷新覆盖用户后续编辑。
    const url = new URL(window.location.href);
    url.searchParams.delete('policy');
    window.history.replaceState(null, '', url.toString());

    if (prefill.status === 'invalid') {
      error = prefill.message;
      if (clients.length > 0) void selectCid(clients[0]!.cid);
      return;
    }
    if (!clients.some((client) => client.cid === prefill.cid)) {
      error = `未找到空间 ${prefill.cid}，无法预填策略。`;
      if (clients.length > 0) void selectCid(clients[0]!.cid);
      return;
    }
    cid = prefill.cid;
    policy = prefill.policyJson;
    loadedCid = prefill.cid;
    notice = `已按链接预填空间 ${prefill.cid} 的策略，请核对后保存。`;
  }

  async function selectCid(next: string): Promise<void> {
    if (!next) return;
    loadingPolicy = true;
    error = null;
    notice = null;
    try {
      const current = await getClientPolicy(next);
      cid = next;
      policy = prettyPolicy(JSON.stringify(current ?? {}));
      loadedCid = next;
    } catch (cause) {
      reportError(cause);
    } finally {
      loadingPolicy = false;
    }
  }

  async function save(): Promise<void> {
    if (!loadedCid) return;
    error = null;
    notice = null;
    const check = validatePolicy(policy);
    if (!check.ok) {
      error = `保存策略失败：${check.errors.join(' ')}`;
      return;
    }
    saving = true;
    try {
      await putClientPolicy(loadedCid, JSON.parse(policy) as unknown);
      notice = `空间 ${loadedCid} 的策略已更新。`;
    } catch (cause) {
      reportError(cause);
    } finally {
      saving = false;
    }
  }

  async function handleLogout(): Promise<void> {
    try {
      await logout();
    } catch {
      // 会话可能已过期，仍回到登录页。
    } finally {
      window.location.assign('/login');
    }
  }
</script>

<svelte:head>
  <title>策略编辑 · SlotSync</title>
</svelte:head>

<div class="dashboard">
  <header class="dashboard__header">
    <a class="brand" href="/dashboard">
      <span class="brand__mark">S</span>
      <span>SlotSync</span>
    </a>
    <div class="dashboard__account">
      {#if account}
        <span class="dashboard__email">{account.email}</span>
      {/if}
      <a class="button--ghost button--small" href="/dashboard?tab=spaces">返回空间管理</a>
      <button class="button--ghost button--small" type="button" onclick={handleLogout}>退出登录</button>
    </div>
  </header>

  <main class="dashboard__main">
    {#if loading}
      <section class="panel-card"><p class="muted">正在加载策略编辑器…</p></section>
    {:else}
      {#if error}
        <p class="message message--error" role="alert">{error}</p>
      {/if}
      {#if notice}
        <p class="message message--success" role="status">{notice}</p>
      {/if}

      <section class="panel-card">
        <div class="panel-card__head">
          <h2>策略编辑</h2>
        </div>
        {#if clients.length === 0}
          <p class="muted">还没有空间。请先在<a href="/dashboard?tab=spaces">空间管理</a>中创建空间，再编辑其保留策略。</p>
        {:else}
          <div class="field">
            <label for="policy-cid">空间（cid）</label>
            <select
              id="policy-cid"
              value={cid}
              disabled={loadingPolicy || saving}
              onchange={(event) => selectCid(event.currentTarget.value)}
            >
              {#each clients as client (client.cid)}
                <option value={client.cid}>{client.cid}</option>
              {/each}
            </select>
            <p class="hint">策略修改仅限用户经 WebUI 提交；保存走控制面 PUT policy，服务端做最终校验。</p>
          </div>
          <div class="field">
            <label for="policy-json">策略 JSON</label>
            <textarea
              id="policy-json"
              rows="14"
              spellcheck="false"
              disabled={loadingPolicy || saving || loadedCid === null}
              bind:value={policy}
            ></textarea>
            {#if loadingPolicy}
              <p class="hint">正在读取当前策略…</p>
            {/if}
          </div>
          <div class="row-actions">
            <button
              class="button--primary button--inline"
              type="button"
              disabled={saving || loadingPolicy || loadedCid === null}
              onclick={save}
            >
              {saving ? '保存中…' : '保存策略'}
            </button>
            <button
              class="button--ghost button--inline"
              type="button"
              disabled={saving || loadingPolicy || loadedCid === null}
              onclick={() => selectCid(cid)}
            >
              还原为当前值
            </button>
          </div>
        {/if}
      </section>
    {/if}
  </main>
</div>
