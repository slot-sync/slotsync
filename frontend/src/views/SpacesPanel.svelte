<script lang="ts">
  import { onMount } from 'svelte';
  import SharePanel from './SharePanel.svelte';
  import { listIncomingShares, sharePermissions, type SharedCid } from '../lib/sharing.js';
  import { createClient, deleteClient, formatBytes, type ClientSummary } from '../lib/control.js';
  import { defaultPolicyJson, validatePolicy } from '../lib/policy.js';

  interface Props {
    clients: ClientSummary[];
    onChanged: () => Promise<void>;
    onError: (cause: unknown) => string;
  }

  let { clients, onChanged, onError }: Props = $props();

  let cid = $state('');
  let policy = $state(defaultPolicyJson());
  let busy = $state<string | null>(null);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);
  let sharingCid = $state<string | null>(null);
  let incoming = $state<SharedCid[]>([]);

  onMount(() => {
    void listIncomingShares()
      .then((items) => (incoming = items))
      .catch((cause) => (error = onError(cause)));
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

  /// 策略编辑在独立页面进行（#108），空间管理只负责入口跳转。
  function editPolicyUrl(client: ClientSummary): string {
    return `/policy?cid=${encodeURIComponent(client.cid)}`;
  }

  async function removeSpace(client: ClientSummary): Promise<void> {
    if (!window.confirm(`删除空间 ${client.cid} 及其全部槽位？此操作不可撤销。`)) return;
    error = null;
    notice = null;
    busy = `delete:${client.cid}`;
    try {
      await deleteClient(client.cid);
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
                  <a class="button--small button--ghost" href={editPolicyUrl(client)}>编辑策略</a>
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
</div>
