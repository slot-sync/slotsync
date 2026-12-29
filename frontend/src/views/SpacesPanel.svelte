<script lang="ts">
  import { onMount } from 'svelte';
  import {
    createClient,
    deleteClient,
    formatBytes,
    getClientPolicy,
    listClientsPage,
    putClientPolicy,
    type ClientSummary,
  } from '../lib/control.js';
  import { PagedList } from '../lib/paged.svelte.js';
  import {
    defaultPolicyJson,
    prettyPolicy,
    validatePolicy,
    type PolicyPrefill,
  } from '../lib/policy.js';
  import LoadMore from './LoadMore.svelte';

  interface Props {
    prefill: PolicyPrefill;
    onPrefillConsumed: () => void;
    onChanged: () => Promise<void>;
    onError: (cause: unknown) => string;
  }

  let { prefill, onPrefillConsumed, onChanged, onError }: Props = $props();

  /// 空间列表按需分页加载（#53）：不再一次性 `0:total` 全量拉取。
  const pager = new PagedList<ClientSummary>((start, end) => listClientsPage(start, end), (cause) => onError(cause));
  const clients = $derived(pager.items);

  let cid = $state('');
  let policy = $state(defaultPolicyJson());
  let editingCid = $state<string | null>(null);
  let editPolicy = $state('');
  let busy = $state<string | null>(null);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);
  let appliedPrefill = false;

  onMount(() => {
    void pager.loadMore();
  });

  /// 链接预填只应用一次：展示可编辑表单，不自动保存（保存仍走 PUT policy）。
  /// cid 是否存在直接问控制面，而不是依赖已加载的列表页（列表现在是懒加载的）。
  $effect(() => {
    if (appliedPrefill || prefill.status === 'none') return;
    appliedPrefill = true;
    void applyPrefill();
  });

  async function applyPrefill(): Promise<void> {
    if (prefill.status === 'none') return;
    if (prefill.status === 'invalid') {
      error = prefill.message;
      onPrefillConsumed();
      return;
    }
    const target = prefill.cid;
    try {
      await getClientPolicy(target);
    } catch {
      error = `未找到空间 ${target}，无法预填策略。`;
      onPrefillConsumed();
      return;
    }
    editingCid = target;
    editPolicy = prefill.policyJson;
    notice = `已按链接预填空间 ${target} 的策略，请核对后保存。`;
    onPrefillConsumed();
  }

  function parseChecked(text: string, action: string): unknown | null {
    const check = validatePolicy(text);
    if (!check.ok) {
      error = `${action}失败：${check.errors.join(' ')}`;
      return null;
    }
    return JSON.parse(text) as unknown;
  }

  async function createSpace(event: SubmitEvent): Promise<void> {
    event.preventDefault();
    error = null;
    notice = null;
    const id = cid.trim();
    if (!id) {
      error = '请填写空间标识（cid）。';
      return;
    }
    const parsed = parseChecked(policy, '创建空间');
    if (parsed === null) return;
    busy = 'create';
    try {
      await createClient(id, parsed);
      cid = '';
      notice = `空间 ${id} 已创建。`;
      await pager.reload();
      await onChanged();
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = null;
    }
  }

  async function beginEdit(client: ClientSummary): Promise<void> {
    error = null;
    notice = null;
    busy = `edit:${client.cid}`;
    try {
      const current = await getClientPolicy(client.cid);
      editPolicy = prettyPolicy(JSON.stringify(current ?? {}));
      editingCid = client.cid;
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = null;
    }
  }

  async function savePolicy(): Promise<void> {
    if (!editingCid) return;
    error = null;
    notice = null;
    const target = editingCid;
    const parsed = parseChecked(editPolicy, '保存策略');
    if (parsed === null) return;
    busy = `save:${target}`;
    try {
      await putClientPolicy(target, parsed);
      editingCid = null;
      notice = `空间 ${target} 的策略已更新。`;
      await pager.reload();
      await onChanged();
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = null;
    }
  }

  async function removeSpace(client: ClientSummary): Promise<void> {
    if (!window.confirm(`删除空间 ${client.cid} 及其全部槽位？此操作不可撤销。`)) return;
    error = null;
    notice = null;
    busy = `delete:${client.cid}`;
    try {
      await deleteClient(client.cid);
      if (editingCid === client.cid) editingCid = null;
      notice = `空间 ${client.cid} 已删除。`;
      await pager.reload();
      await onChanged();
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
      <h2>创建空间</h2>
    </div>
    <form onsubmit={createSpace}>
      <div class="field">
        <label for="new-cid">空间标识（cid）</label>
        <input id="new-cid" name="cid" type="text" autocomplete="off" required bind:value={cid} />
        <p class="hint">cid 用于区分不同应用/租户的数据命名空间，创建后不可修改。</p>
      </div>
      <div class="field">
        <label for="new-policy">策略 JSON</label>
        <textarea id="new-policy" name="policy" rows="10" spellcheck="false" bind:value={policy}></textarea>
      </div>
      <button class="button--primary" type="submit" disabled={busy !== null}>
        {busy === 'create' ? '创建中…' : '创建空间'}
      </button>
    </form>
  </section>

  <section class="panel-card">
    <div class="panel-card__head">
      <h2>我的空间</h2>
      <span class="muted">{pager.total} 个</span>
    </div>
    {#if pager.error}
      <p class="message message--error" role="alert">{pager.error}</p>
    {/if}
    {#if clients.length === 0 && pager.loading}
      <p class="muted">正在加载空间…</p>
    {:else if clients.length === 0}
      <p class="muted">还没有空间，先创建一个吧。</p>
    {:else}
      <div class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>空间</th>
              <th>槽位数</th>
              <th>占用</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {#each clients as client (client.cid)}
              <tr>
                <td class="mono">{client.cid}</td>
                <td>{client.slot_count}</td>
                <td>{formatBytes(client.total_bytes)}</td>
                <td class="row-actions">
                  <button
                    class="button--small button--ghost"
                    type="button"
                    disabled={busy !== null}
                    onclick={() => beginEdit(client)}
                  >
                    {busy === `edit:${client.cid}` ? '加载中…' : '编辑策略'}
                  </button>
                  <button
                    class="button--small button--danger"
                    type="button"
                    disabled={busy !== null}
                    onclick={() => removeSpace(client)}
                  >
                    {busy === `delete:${client.cid}` ? '删除中…' : '删除空间'}
                  </button>
                </td>
              </tr>
            {/each}
          </tbody>
        </table>
      </div>
    {/if}
    <LoadMore
      loading={pager.loading}
      done={pager.done}
      loaded={pager.loaded}
      total={pager.total}
      onLoadMore={() => void pager.loadMore()}
    />
  </section>

  {#if editingCid}
    <section class="panel-card">
      <div class="panel-card__head">
        <h2>编辑策略 <span class="mono">{editingCid}</span></h2>
      </div>
      <div class="field">
        <label for="edit-policy">策略 JSON</label>
        <textarea id="edit-policy" name="edit-policy" rows="12" spellcheck="false" bind:value={editPolicy}></textarea>
      </div>
      <div class="row-actions">
        <button class="button--primary button--inline" type="button" disabled={busy !== null} onclick={savePolicy}>
          {busy === `save:${editingCid}` ? '保存中…' : '保存策略'}
        </button>
        <button class="button--ghost button--inline" type="button" disabled={busy !== null} onclick={() => (editingCid = null)}>
          取消
        </button>
      </div>
    </section>
  {/if}
</div>
