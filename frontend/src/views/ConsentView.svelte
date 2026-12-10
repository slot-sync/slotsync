<script lang="ts">
  import { onMount } from 'svelte';
  import { ApiError } from '../lib/api.js';
  import {
    approveConsent,
    denyConsent,
    fetchConsentContext,
    submitAuthorizationForm,
    type ConsentContext,
    type ConsentPermission,
  } from '../lib/consent.js';
  import { defaultPolicyJson, prettyPolicy, validatePolicy } from '../lib/policy.js';
  import { readScope, writeScope } from '../lib/scopes.js';

  type RowState = 'requested' | 'granted' | 'implied';

  interface ScopeRow {
    scope: string;
    cid: string;
    access: 'read' | 'write';
    label: string;
    state: RowState;
    /// 该 cid 是否已登记（已登记的 cid 沿用已保存的策略，授权页不新建）。
    existing: boolean;
  }

  const params = new URLSearchParams(window.location.search);
  const clientId = params.get('client_id') ?? '';
  const oauthState = params.get('state') ?? '';

  let context = $state<ConsentContext | null>(null);
  let error = $state<string | null>(null);
  let busy = $state(false);
  let checked = $state<Record<string, boolean>>({});
  let policyJson = $state<string>(defaultPolicyJson());
  let policyErrors = $state<string[]>([]);

  const rows = $derived(context ? buildRows(context.permissions) : []);
  /// 本次要新建的 cid（策略只对它们生效）。
  const newCids = $derived(
    (context?.permissions ?? []).filter((permission) => !permission.existing).map((permission) => permission.cid),
  );
  /// 已登记的 cid：沿用各 cid 已保存的策略。
  const existingCids = $derived(
    (context?.permissions ?? []).filter((permission) => permission.existing).map((permission) => permission.cid),
  );

  onMount(() => {
    void load();
  });

  /// 权限行语义与后端 `oauth/ConsentPageRenderer` 一致：
  /// 请求到的权限可勾选；已授权的只读展示；write 蕴含的 read 也只读展示。
  function buildRows(permissions: ConsentPermission[]): ScopeRow[] {
    const result: ScopeRow[] = [];
    for (const permission of permissions) {
      if (permission.read) {
        result.push({ scope: readScope(permission.cid), cid: permission.cid, access: 'read', label: '读取', state: 'requested', existing: permission.existing });
      } else if (permission.granted_read) {
        result.push({ scope: readScope(permission.cid), cid: permission.cid, access: 'read', label: '读取', state: 'granted', existing: permission.existing });
      } else if (permission.write) {
        result.push({ scope: readScope(permission.cid), cid: permission.cid, access: 'read', label: '读取', state: 'implied', existing: permission.existing });
      }
      if (permission.write) {
        result.push({ scope: writeScope(permission.cid), cid: permission.cid, access: 'write', label: '写入', state: 'requested', existing: permission.existing });
      } else if (permission.granted_write) {
        result.push({ scope: writeScope(permission.cid), cid: permission.cid, access: 'write', label: '写入', state: 'granted', existing: permission.existing });
      }
    }
    return result;
  }

  async function load(): Promise<void> {
    if (!clientId || !oauthState) {
      error = '授权请求缺少 client_id 或 state。';
      return;
    }
    try {
      const data = await fetchConsentContext(clientId, oauthState);
      context = data;
      checked = Object.fromEntries(
        data.permissions.map((permission) => [readScope(permission.cid), permission.read]),
      );
      for (const permission of data.permissions) {
        if (permission.write) checked[writeScope(permission.cid)] = true;
      }
      policyJson = data.policy ? prettyPolicy(data.policy) : defaultPolicyJson();
    } catch (cause) {
      if (cause instanceof ApiError && cause.status === 401) {
        const target = `${window.location.pathname}${window.location.search}`;
        window.location.assign(`/login?continue=${encodeURIComponent(target)}`);
        return;
      }
      error = cause instanceof Error ? cause.message : '读取授权上下文失败。';
    }
  }

  function selectedScopes(): string[] {
    return rows
      .filter((row) => row.state === 'requested' && checked[row.scope])
      .map((row) => row.scope);
  }

  async function approve(): Promise<void> {
    if (!context) return;
    const scopes = selectedScopes();
    if (scopes.length === 0) {
      error = '请至少选择一项要授予的权限。';
      return;
    }
    // 策略只对本次要新建的 cid 生效；已登记的 cid 沿用已保存的策略，不重复校验。
    let policy: string | null = null;
    if (newCids.length > 0) {
      const check = validatePolicy(policyJson);
      policyErrors = check.errors;
      if (!check.ok) {
        error = '策略不合法，请修正后再授权。';
        return;
      }
      policy = policyJson;
    }
    busy = true;
    error = null;
    try {
      const result = await approveConsent({
        clientId,
        oauthState,
        csrfToken: context.csrf_token,
        scopes,
        policy,
      });
      submitAuthorizationForm(result);
    } catch (cause) {
      error = cause instanceof Error ? cause.message : '授权失败。';
      busy = false;
    }
  }

  async function deny(): Promise<void> {
    if (!context) return;
    busy = true;
    error = null;
    try {
      const result = await denyConsent({ clientId, oauthState, csrfToken: context.csrf_token });
      window.location.assign(result.redirect);
    } catch (cause) {
      error = cause instanceof Error ? cause.message : '拒绝授权失败。';
      busy = false;
    }
  }
</script>

<div class="page">
  <main class="card card--wide">
    <h1 class="brand"><span class="brand__mark">S</span> SlotSync</h1>

    {#if !context && !error}
      <p class="subtitle">正在读取授权请求…</p>
    {:else if context}
      <p class="subtitle">
        <strong>{context.client_name || context.client_id}</strong>
        （<span class="mono">{context.client_id}</span>）请求访问你的 SlotSync 数据。
      </p>

      {#if error}
        <p class="message message--error" role="alert">{error}</p>
      {/if}

      <ul class="scope-list">
        {#each rows as row (row.scope)}
          <li class="scope">
            {#if row.state === 'requested'}
              <input
                id={row.scope}
                type="checkbox"
                checked={checked[row.scope] ?? false}
                onchange={(event) => {
                  checked[row.scope] = event.currentTarget.checked;
                }}
              />
            {:else}
              <span class="badge {row.state === 'granted' ? 'badge--granted' : 'badge--implied'}">
                {row.state === 'granted' ? '已授权' : '含在写入中'}
              </span>
            {/if}
            <div class="scope__body">
              <div class="scope__title">
                {row.cid} · {row.label}
                {#if row.existing}
                  <span class="tag">已登记 · 沿用已保存的策略</span>
                {/if}
              </div>
              <div class="scope__meta mono">{row.scope}</div>
            </div>
          </li>
        {/each}
      </ul>

      {#if newCids.length > 0}
        <details>
          <summary>cid 留存策略（完整 JSON，全部字段必传）</summary>
          <p class="hint">
            新建 cid 时会按这份策略创建；修改后随授权一起提交。本次新建：
            <span class="mono">{newCids.join('、')}</span>
            {#if existingCids.length > 0}
              ；已登记（沿用已保存的策略）：
              <span class="mono">{existingCids.join('、')}</span>
            {/if}
          </p>
          <div class="field">
            <textarea bind:value={policyJson} spellcheck="false" aria-label="策略 JSON"></textarea>
          </div>
          {#if policyErrors.length > 0}
            <ul class="errors">
              {#each policyErrors as item (item)}
                <li>{item}</li>
              {/each}
            </ul>
          {/if}
          <button class="button--ghost" type="button" onclick={() => (policyJson = defaultPolicyJson())}>
            恢复默认策略
          </button>
        </details>
      {:else}
        <p class="hint">
          本次授权不新建 cid，沿用各 cid 已保存的策略（如需修改请到账户设置里改策略）。
        </p>
      {/if}

      <div class="actions">
        <button class="button--danger" type="button" disabled={busy} onclick={() => void deny()}>拒绝</button>
        <button class="button--primary" type="button" disabled={busy} onclick={() => void approve()}>
          {busy ? '处理中…' : '同意授权'}
        </button>
      </div>
    {:else}
      <p class="message message--error" role="alert">{error}</p>
      <div class="actions">
        <a class="button--ghost" href="/login">去登录</a>
      </div>
    {/if}
  </main>
</div>
