<script lang="ts">
  import { onMount } from 'svelte';
  import SharePanel from './SharePanel.svelte';
  import { listIncomingShares, sharePermissions, type SharedCid } from '../lib/sharing.js';
  import {
    createClient,
    deleteClient,
    formatBytes,
    getClientPolicy,
    putClientPolicy,
    type ClientSummary,
  } from '../lib/control.js';
  import {
    defaultPolicyJson,
    prettyPolicy,
    validatePolicy,
    type PolicyPrefill,
  } from '../lib/policy.js';

  interface Props {
    clients: ClientSummary[];
    prefill: PolicyPrefill;
    onPrefillConsumed: () => void;
    onChanged: () => Promise<void>;
    onError: (cause: unknown) => string;
  }

  let { clients, prefill, onPrefillConsumed, onChanged, onError }: Props = $props();

  let cid = $state('');
  let policy = $state(defaultPolicyJson());
  let editingCid = $state<string | null>(null);
  let editPolicy = $state('');
  let busy = $state<string | null>(null);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);
  let appliedPrefill = false;
  let sharingCid = $state<string | null>(null);
  let incoming = $state<SharedCid[]>([]);

  onMount(() => {
    void listIncomingShares().then((items) => (incoming = items)).catch((cause) => (error = onError(cause)));
  });

  /// 链接预填只应用一次：展示可编辑表单，不自动保存（保存仍走 PUT policy）。
  $effect(() => {
    if (appliedPrefill || prefill.status === 'none') return;
    appliedPrefill = true;
    if (prefill.status === 'invalid') {
      error = prefill.message;
      onPrefillConsumed();
      return;
    }
    if (!clients.some((client) => client.cid === prefill.cid)) {
      error = `未找到空间 ${prefill.cid}，无法预填策略。`;
      onPrefillConsumed();
      return;
    }
    editingCid = prefill.cid;
    editPolicy = prefill.policyJson;
    notice = `已按链接预填空间 ${prefill.cid} 的策略，请核对后保存。`;
    onPrefillConsumed();
  });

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
      <span class="muted">{clients.length} 个</span>
    </div>
    {#if clients.length === 0}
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
                    onclick={() => (sharingCid = sharingCid === client.cid ? null : client.cid)}
                  >
                    共享
                  </button>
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
  </section>

  <section class="panel-card">
    <div class="panel-card__head">
      <h2>共享给我的空间</h2>
      <span class="muted">{incoming.length} 项授权</span>
    </div>
    {#if incoming.length === 0}
      <p class="muted">其他用户共享给你的 cid 会显示在这里。</p>
    {:else}
      <div class="table-wrap">
        <table>
          <thead><tr><th>空间</th><th>Owner</th><th>范围</th><th>权限</th></tr></thead>
          <tbody>
            {#each incoming as share (share.id)}
              <tr>
                <td class="mono">{share.cid}</td>
                <td>{share.ownerEmail}</td>
                <td class="mono">{share.sidPrefix || '整个 cid'}{share.clientId ? ` · ${share.clientId}` : ''}</td>
                <td>{sharePermissions(share)}</td>
              </tr>
            {/each}
          </tbody>
        </table>
      </div>
      <p class="hint">在 SDK 中用对应 cid 创建实例即可访问；同名 cid 来自多个 owner 时，再设置 ownerId 对应的 owner 选项。</p>
    {/if}
  </section>

  {#if sharingCid}
    <SharePanel cid={sharingCid} onClose={() => (sharingCid = null)} {onError} />
  {/if}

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
