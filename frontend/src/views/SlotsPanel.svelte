<script lang="ts">
  import { onMount } from 'svelte';
  import { createSlotSync } from '@slot-sync/slotsyncjs';
  import type { SlotSync } from '@slot-sync/slotsyncjs';
  import type { ClientSummary, SlotMeta } from '../lib/control.js';
  import { formatBytes, formatDateTime, listClients, shortId } from '../lib/control.js';
  import { PagedList } from '../lib/paged.svelte.js';
  import { hasOAuthCallback, shouldAutoConnect } from '../lib/slots-connect.js';
  import LoadMore from './LoadMore.svelte';
  import VersionHistoryPanel from './VersionHistoryPanel.svelte';

  interface Props {
    onChanged: () => Promise<void>;
  }

  let { onChanged }: Props = $props();

  /// 空间下拉框需要完整 cid 集合（选择器，不是槽位列表）；槽位列表本身按需分页（#53）。
  let clients = $state<ClientSummary[]>([]);

  const SELECTED_KEY = 'slotsync.dashboard.cid';
  const PENDING_KEY = 'slotsync.dashboard.pendingCid';

  let selectedCid = $state(sessionStorage.getItem(SELECTED_KEY) ?? '');
  let connectedCid = $state<string | null>(null);
  // SDK 实例不参与深层代理（$state.raw），但模板显示版本历史时需要感知连接切换。
  let sdk: SlotSync | null = $state.raw(null);
  let slotPager = $state<PagedList<SlotMeta> | null>(null);
  const slots = $derived(slotPager?.items ?? []);
  let query = $state('');
  let busy = $state(false);
  let loadingSlots = $state(false);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);

  let editing = $state(false);
  let creating = $state(false);
  let editSid = $state('');
  let editValue = $state('');
  let encoding = $state<'text' | 'base64'>('text');
  let historySid = $state<string | null>(null);

  const isConnected = $derived(connectedCid !== null && connectedCid === selectedCid);
  const filteredSlots = $derived(
    slots.filter((slot) => slot.sid.toLowerCase().includes(query.trim().toLowerCase())),
  );

  $effect(() => {
    if (clients.length === 0) return;
    if (!clients.some((client) => client.cid === selectedCid)) {
      selectedCid = clients[0].cid;
    }
  });

  onMount(() => {
    void (async () => {
      try {
        clients = await listClients();
      } catch (cause) {
        error = describeSdkError(cause);
      }
    })();
    const pending = sessionStorage.getItem(PENDING_KEY);
    if (!shouldAutoConnect(selectedCid, pending, window.location.search)) return;
    void connect(selectedCid, hasOAuthCallback(window.location.search));
  });

  function bytesToBase64(bytes: Uint8Array): string {
    let binary = '';
    for (const byte of bytes) binary += String.fromCharCode(byte);
    return btoa(binary);
  }

  function base64ToBytes(value: string): Uint8Array {
    const binary = atob(value);
    const bytes = new Uint8Array(binary.length);
    for (let i = 0; i < binary.length; i += 1) bytes[i] = binary.charCodeAt(i);
    return bytes;
  }

  function describeSdkError(cause: unknown): string {
    const message = cause instanceof Error ? cause.message : '';
    const code = (cause as { code?: unknown } | null)?.code;
    const status = (cause as { status?: unknown } | null)?.status;
    if (status === 401 || code === 'unauthorized') return '授权已失效，请重新连接该空间。';
    if (message === 'access_denied' || /access.?denied|denied/i.test(message)) {
      return '授权被拒绝，无法访问该空间。';
    }
    if (code === 'cid_not_found' || status === 404) return '空间不存在或已被删除。';
    if (code === 'rate_limited' || status === 429) return '请求过于频繁，请稍后再试。';
    if (code === 'network_error') return '网络连接失败，请检查网络后重试。';
    return message || '数据面请求失败，请稍后再试。';
  }

  function isAuthFailure(cause: unknown): boolean {
    const code = (cause as { code?: unknown } | null)?.code;
    const status = (cause as { status?: unknown } | null)?.status;
    return status === 401 || code === 'unauthorized';
  }

  /// 每页一个 `start:end` 区间，滚动到底或点按钮再取下一页（#53）。
  function makeSlotPager(instance: SlotSync): PagedList<SlotMeta> {
    return new PagedList<SlotMeta>(async (start, end) => {
      const page = await instance.list({ start, end });
      return {
        total: page.total,
        items: page.slots.map((slot) => ({
          sid: slot.sid,
          version: slot.version,
          size: slot.size,
          updated_at: slot.updated_at,
        })),
      };
    }, describeSdkError);
  }

  async function loadSlotsFor(cid: string): Promise<void> {
    const pager = slotPager;
    if (!sdk || !pager || connectedCid !== cid) return;
    loadingSlots = true;
    try {
      await pager.reload();
      error = pager.error;
    } catch (cause) {
      error = describeSdkError(cause);
      if (isAuthFailure(cause)) {
        sdk = null;
        connectedCid = null;
        slotPager = null;
      }
    } finally {
      loadingSlots = false;
    }
  }

  async function connect(
    targetCid = selectedCid,
    fromCallback = hasOAuthCallback(window.location.search),
  ): Promise<void> {
    const cid = targetCid.trim();
    if (!cid) {
      error = '请先选择空间。';
      return;
    }
    if (!clients.some((client) => client.cid === cid)) {
      error = '空间不存在，请刷新后重试。';
      return;
    }
    error = null;
    notice = null;
    busy = true;
    sessionStorage.setItem(SELECTED_KEY, cid);
    sessionStorage.setItem(PENDING_KEY, cid);
    try {
      const instance = createSlotSync({
        cid,
        redirectUri: `${window.location.origin}/dashboard`,
      });
      await instance.auth.login();
      if (instance.auth.status !== 'authenticated') {
        error = '授权尚未完成，请重试。';
        return;
      }
      sdk = instance;
      connectedCid = cid;
      slotPager = makeSlotPager(instance);
      historySid = null;
      // 回调页上的 SDK 会为了恢复 returnTo（如 ?tab=slots）整页跳转；此时必须保留
      // pending 标记，让跳转后的页面在 onMount 里自动完成连接。
      if (!fromCallback) sessionStorage.removeItem(PENDING_KEY);
      await loadSlotsFor(cid);
    } catch (cause) {
      sessionStorage.removeItem(PENDING_KEY);
      error = describeSdkError(cause);
    } finally {
      busy = false;
    }
  }

  async function refreshSlots(): Promise<void> {
    if (!sdk) return;
    error = null;
    notice = null;
    await loadSlotsFor(connectedCid ?? selectedCid);
  }

  function handleSpaceChange(): void {
    cancelEdit();
    historySid = null;
    error = null;
    notice = null;
  }

  function toggleHistory(slot: SlotMeta): void {
    error = null;
    notice = null;
    historySid = historySid === slot.sid ? null : slot.sid;
  }

  async function reloadAfterHistoryChange(): Promise<void> {
    const cid = connectedCid;
    if (cid) await loadSlotsFor(cid);
    if (!error) await onChanged();
  }

  function startCreate(): void {
    error = null;
    notice = null;
    creating = true;
    editing = true;
    editSid = '';
    editValue = '';
    encoding = 'text';
  }

  async function startEdit(slot: SlotMeta): Promise<void> {
    if (!sdk) return;
    error = null;
    notice = null;
    busy = true;
    try {
      const bytes = await sdk.get(slot.sid);
      creating = false;
      editing = true;
      editSid = slot.sid;
      if (!bytes) {
        editValue = '';
        encoding = 'text';
        return;
      }
      try {
        editValue = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
        encoding = 'text';
      } catch {
        editValue = bytesToBase64(bytes);
        encoding = 'base64';
      }
    } catch (cause) {
      error = describeSdkError(cause);
    } finally {
      busy = false;
    }
  }

  function cancelEdit(): void {
    editing = false;
    creating = false;
    editSid = '';
    editValue = '';
    encoding = 'text';
  }

  function valueToSave(): Uint8Array | string {
    if (encoding === 'base64') {
      const compact = editValue.replace(/\s+/g, '');
      if (compact.length % 4 === 1 || !/^[A-Za-z0-9+/]*={0,2}$/.test(compact)) {
        throw new Error('Base64 内容不合法。');
      }
      try {
        return base64ToBytes(compact);
      } catch {
        throw new Error('Base64 内容不合法。');
      }
    }
    return editValue;
  }

  async function saveSlot(): Promise<void> {
    if (!sdk || !connectedCid) return;
    error = null;
    notice = null;
    const sid = editSid.trim();
    if (!sid) {
      error = '请填写槽位 ID（sid）。';
      return;
    }
    let value: Uint8Array | string;
    try {
      value = valueToSave();
    } catch (cause) {
      error = cause instanceof Error ? cause.message : '槽位内容不合法。';
      return;
    }
    busy = true;
    const cid = connectedCid;
    try {
      await sdk.put(sid, value);
      notice = creating ? `槽位 ${sid} 已创建。` : `槽位 ${sid} 已保存。`;
      cancelEdit();
      await loadSlotsFor(cid);
      if (!error) await onChanged();
    } catch (cause) {
      error = describeSdkError(cause);
    } finally {
      busy = false;
    }
  }

  async function deleteSlot(slot: SlotMeta): Promise<void> {
    if (!sdk) return;
    if (!window.confirm(`删除槽位 ${slot.sid}？此操作不可撤销。`)) return;
    error = null;
    notice = null;
    busy = true;
    const cid = connectedCid;
    try {
      await sdk.delete(slot.sid);
      if (editSid === slot.sid) cancelEdit();
      if (historySid === slot.sid) historySid = null;
      notice = `槽位 ${slot.sid} 已删除。`;
      if (cid) await loadSlotsFor(cid);
      if (!error) await onChanged();
    } catch (cause) {
      error = describeSdkError(cause);
    } finally {
      busy = false;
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
      <h2>空间槽位</h2>
    </div>
    <p class="hint">
      槽位值通过 slotsyncjs SDK 经数据面读写。首次连接需要 OAuth 授权访问所选空间，授权页面会逐项确认权限。
    </p>
    {#if clients.length === 0}
      <p class="muted">还没有空间。请先在“空间”面板中创建一个空间，再回来管理槽位。</p>
    {:else}
      <div class="inline-form">
        <div class="field field--grow">
          <label for="slot-space">空间</label>
          <select id="slot-space" name="space" bind:value={selectedCid} onchange={handleSpaceChange} disabled={busy}>
            {#each clients as client (client.cid)}
              <option value={client.cid}>{client.cid}</option>
            {/each}
          </select>
        </div>
        <button
          class="button--primary button--inline"
          type="button"
          disabled={busy}
          onclick={() => connect()}
        >
          {busy ? '连接中…' : isConnected ? '重新连接' : '连接并授权'}
        </button>
      </div>
      <p class="hint">
        当前状态：{isConnected ? `已连接 ${connectedCid}` : '尚未连接所选空间'}。
      </p>
    {/if}
  </section>

  {#if isConnected}
    <section class="panel-card">
      <div class="panel-card__head">
        <h2>槽位列表</h2>
        <div class="row-actions">
          <button class="button--small button--ghost" type="button" disabled={busy || loadingSlots} onclick={refreshSlots}>
            {loadingSlots ? '刷新中…' : '刷新'}
          </button>
          <button class="button--small button--primary button--inline" type="button" disabled={busy} onclick={startCreate}>
            新建槽位
          </button>
        </div>
      </div>
      <div class="field">
        <label for="slot-search">搜索槽位</label>
        <input id="slot-search" name="slot-search" type="search" autocomplete="off" placeholder="按 sid 过滤" bind:value={query} />
      </div>
      {#if slotPager?.error}
        <p class="message message--error" role="alert">{slotPager.error}</p>
      {/if}
      {#if loadingSlots}
        <p class="muted">正在加载槽位列表…</p>
      {:else if slots.length === 0}
        <p class="muted">该空间还没有槽位，点击“新建槽位”开始使用。</p>
      {:else if filteredSlots.length === 0}
        <p class="muted">没有匹配“{query}”的槽位。</p>
      {:else}
        <div class="table-wrap">
          <table>
            <thead>
              <tr>
                <th>sid</th>
                <th>版本</th>
                <th>大小</th>
                <th>更新时间</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              {#each filteredSlots as slot (slot.sid)}
                <tr>
                  <td class="mono" title={slot.sid}>{shortId(slot.sid, 32)}</td>
                  <td>{slot.version}</td>
                  <td>{formatBytes(slot.size)}</td>
                  <td>{formatDateTime(slot.updated_at)}</td>
                  <td class="row-actions">
                    <button
                      class="button--small button--ghost"
                      type="button"
                      disabled={busy}
                      aria-pressed={historySid === slot.sid}
                      onclick={() => toggleHistory(slot)}
                    >
                      历史
                    </button>
                    <button class="button--small button--ghost" type="button" disabled={busy} onclick={() => startEdit(slot)}>
                      编辑
                    </button>
                    <button class="button--small button--danger" type="button" disabled={busy} onclick={() => deleteSlot(slot)}>
                      删除
                    </button>
                  </td>
                </tr>
              {/each}
            </tbody>
          </table>
        </div>
      {/if}
      {#if slotPager && !query.trim()}
        <LoadMore
          loading={slotPager.loading}
          done={slotPager.done}
          loaded={slotPager.loaded}
          total={slotPager.total}
          onLoadMore={() => void slotPager?.loadMore()}
        />
      {:else if query.trim()}
        <p class="hint">过滤仅作用于已加载的 {slots.length} 条槽位。</p>
      {/if}
    </section>

    {#if sdk && connectedCid && historySid}
      {#key `${connectedCid}/${historySid}`}
        <VersionHistoryPanel
          cid={connectedCid}
          sid={historySid}
          {sdk}
          onChanged={reloadAfterHistoryChange}
          onClose={() => (historySid = null)}
        />
      {/key}
    {/if}

    {#if editing}
      <section class="panel-card">
        <div class="panel-card__head">
          <h2>{creating ? '新建槽位' : `编辑槽位 ${editSid}`}</h2>
        </div>
        {#if creating}
          <div class="field">
            <label for="slot-sid">槽位 ID（sid）</label>
            <input id="slot-sid" name="sid" type="text" autocomplete="off" required bind:value={editSid} />
          </div>
        {/if}
        <div class="field">
          <label for="slot-value">槽位内容</label>
          <textarea id="slot-value" name="value" rows="10" spellcheck="false" bind:value={editValue}></textarea>
          <p class="hint">默认按 UTF-8 文本读写；二进制内容可切换为 Base64 输入。</p>
        </div>
        <div class="field">
          <label for="slot-encoding">内容编码</label>
          <select id="slot-encoding" name="encoding" bind:value={encoding}>
            <option value="text">文本（UTF-8）</option>
            <option value="base64">Base64</option>
          </select>
        </div>
        <div class="row-actions">
          <button class="button--primary button--inline" type="button" disabled={busy} onclick={saveSlot}>
            {busy ? '保存中…' : '保存槽位'}
          </button>
          <button class="button--ghost button--inline" type="button" disabled={busy} onclick={cancelEdit}>
            取消
          </button>
        </div>
      </section>
    {/if}
  {/if}
</div>
