<script lang="ts">
  import { onMount } from 'svelte';
  import { ApiError } from '../lib/api.js';
  import {
    decideDeviceAuthorization,
    fetchDeviceAuthorization,
    type DeviceAuthorizationContext,
  } from '../lib/device.js';
  import { defaultPolicyJson, prettyPolicy, validatePolicy } from '../lib/policy.js';
  import { readScope, writeScope } from '../lib/scopes.js';
  import { loginTarget } from '../lib/target.js';

  let code = $state(new URLSearchParams(window.location.search).get('code') ?? '');
  let context = $state<DeviceAuthorizationContext | null>(null);
  let checked = $state<Record<string, boolean>>({});
  let policyJson = $state(defaultPolicyJson());
  let error = $state<string | null>(null);
  let busy = $state(false);
  let completed = $state<'approved' | 'denied' | null>(null);

  const newCids = $derived(
    (context?.permissions ?? [])
      .filter((permission) => !permission.existing)
      .filter((permission) => checked[readScope(permission.cid)] || checked[writeScope(permission.cid)])
      .map((permission) => permission.cid),
  );

  onMount(() => {
    if (code) void load();
  });

  async function load(): Promise<void> {
    error = null;
    if (!code.trim()) {
      error = '请输入设备上显示的 8 位代码。';
      return;
    }
    busy = true;
    try {
      const data = await fetchDeviceAuthorization(code.trim());
      context = data;
      checked = {};
      for (const permission of data.permissions) {
        checked[readScope(permission.cid)] = permission.read;
        checked[writeScope(permission.cid)] = permission.write;
      }
      policyJson = data.policy ? prettyPolicy(data.policy) : defaultPolicyJson();
    } catch (cause) {
      if (cause instanceof ApiError && cause.status === 401) {
        window.location.assign(loginTarget('/device', `?code=${encodeURIComponent(code.trim())}`));
        return;
      }
      error = cause instanceof Error ? cause.message : '设备代码无效或已过期。';
    } finally {
      busy = false;
    }
  }

  function selectedScopes(): string[] {
    const scopes: string[] = [];
    for (const permission of context?.permissions ?? []) {
      if (checked[readScope(permission.cid)]) scopes.push(readScope(permission.cid));
      if (checked[writeScope(permission.cid)]) scopes.push(writeScope(permission.cid));
    }
    return scopes;
  }

  async function decide(action: 'approve' | 'deny'): Promise<void> {
    if (!context) return;
    error = null;
    const scopes = action === 'approve' ? selectedScopes() : [];
    if (action === 'approve' && scopes.length === 0) {
      error = '请至少选择一项要授予的权限。';
      return;
    }
    let policy: string | null = null;
    if (action === 'approve' && newCids.length > 0) {
      const validation = validatePolicy(policyJson);
      if (!validation.ok) {
        error = validation.errors.join('；');
        return;
      }
      policy = policyJson;
    }
    busy = true;
    try {
      await decideDeviceAuthorization(action, { userCode: context.userCode, scopes, policy });
      completed = action === 'approve' ? 'approved' : 'denied';
    } catch (cause) {
      error = cause instanceof Error ? cause.message : '提交设备授权失败。';
    } finally {
      busy = false;
    }
  }
</script>

<div class="page">
  <main class="card card--wide">
    <h1 class="brand"><span class="brand__mark">S</span> SlotSync</h1>
    <h2>批准设备登录</h2>

    {#if completed}
      <p class="message message--success" role="status">
        {completed === 'approved' ? '设备已获授权。' : '已拒绝这次设备请求。'}
        请回到原设备继续操作，本页可以关闭。
      </p>
    {:else if !context}
      <p class="subtitle">输入电视、CLI 或其他设备上显示的代码；扫码打开时已经自动填入。</p>
      <div class="field">
        <label for="device-code">设备代码</label>
        <input id="device-code" bind:value={code} placeholder="ABCD-2345" autocomplete="off" />
      </div>
      {#if error}<p class="message message--error" role="alert">{error}</p>{/if}
      <button class="button" type="button" disabled={busy} onclick={load}>继续</button>
    {:else}
      <p class="subtitle"><strong>{context.clientName}</strong> 请求访问你的 SlotSync 数据。</p>
      <p class="hint">设备代码：<span class="mono">{context.userCode}</span></p>
      <ul class="scope-list">
        {#each context.permissions as permission (permission.cid)}
          <li class="scope">
            <div class="scope__body">
              <div class="scope__title">
                {permission.cid}
                {#if permission.existing}<span class="tag">已登记 · 沿用已保存的策略</span>{/if}
              </div>
              {#if permission.read}
                <label><input type="checkbox" bind:checked={checked[readScope(permission.cid)]} /> 读取</label>
              {/if}
              {#if permission.write}
                <label><input type="checkbox" bind:checked={checked[writeScope(permission.cid)]} /> 写入</label>
              {/if}
            </div>
          </li>
        {/each}
      </ul>

      {#if newCids.length > 0}
        <details>
          <summary>新 cid 的留存策略</summary>
          <p class="hint">仅对本次新建的 {newCids.join('、')} 生效。</p>
          <textarea bind:value={policyJson} spellcheck="false" aria-label="策略 JSON"></textarea>
        </details>
      {/if}

      {#if error}<p class="message message--error" role="alert">{error}</p>{/if}
      <div class="actions">
        <button class="button" type="button" disabled={busy} onclick={() => decide('approve')}>允许</button>
        <button class="button--ghost" type="button" disabled={busy} onclick={() => decide('deny')}>拒绝</button>
      </div>
    {/if}
  </main>
</div>
