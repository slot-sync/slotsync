<script lang="ts">
  import { onMount } from 'svelte';
  import {
    grantShare,
    listOutgoingShares,
    listShareAudit,
    revokeShare,
    sharePermissions,
    type ShareAudit,
    type SharedCid,
  } from '../lib/sharing.js';

  interface Props {
    cid: string;
    onClose: () => void;
    onError: (cause: unknown) => string;
  }

  let { cid, onClose, onError }: Props = $props();
  let shares = $state<SharedCid[]>([]);
  let audit = $state<ShareAudit[]>([]);
  let email = $state('');
  let clientId = $state('');
  let sidPrefix = $state('');
  let read = $state(true);
  let write = $state(false);
  let remove = $state(false);
  let busy = $state(false);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);

  async function load(): Promise<void> {
    busy = true;
    error = null;
    try {
      [shares, audit] = await Promise.all([listOutgoingShares(cid), listShareAudit(cid)]);
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = false;
    }
  }

  onMount(() => {
    void load();
  });

  async function grant(event: SubmitEvent): Promise<void> {
    event.preventDefault();
    if (!email.trim()) {
      error = '请填写接收用户的注册邮箱。';
      return;
    }
    busy = true;
    error = null;
    notice = null;
    try {
      await grantShare(cid, { email: email.trim(), clientId, sidPrefix, read, write, delete: remove });
      notice = `已向 ${email.trim()} 授予权限，后续请求立即生效。`;
      email = '';
      sidPrefix = '';
      clientId = '';
      read = true;
      write = false;
      remove = false;
      await load();
      notice = '共享已保存，授权和审计记录已更新。';
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = false;
    }
  }

  async function revoke(share: SharedCid): Promise<void> {
    busy = true;
    error = null;
    notice = null;
    try {
      await revokeShare(cid, share.id);
      await load();
      notice = `已撤销 ${share.granteeEmail} 的访问，下一次请求即会被拒绝。`;
    } catch (cause) {
      error = onError(cause);
    } finally {
      busy = false;
    }
  }
</script>

<section class="panel-card">
  <div class="panel-card__head">
    <h2>共享空间 <span class="mono">{cid}</span></h2>
    <button class="button--small button--ghost" type="button" onclick={onClose}>关闭</button>
  </div>
  {#if error}<p class="message message--error" role="alert">{error}</p>{/if}
  {#if notice}<p class="message message--success" role="status">{notice}</p>{/if}

  <form onsubmit={grant}>
    <div class="field">
      <label for="share-email">接收用户邮箱</label>
      <input id="share-email" type="email" bind:value={email} placeholder="user@example.com" required />
    </div>
    <div class="field">
      <label for="share-prefix">slot 前缀（可选）</label>
      <input id="share-prefix" bind:value={sidPrefix} placeholder="留空表示整个 cid，例如 public/" />
    </div>
    <div class="field">
      <label for="share-client">限定 OAuth client_id（可选）</label>
      <input id="share-client" bind:value={clientId} placeholder="留空表示该用户的所有客户端" />
    </div>
    <div class="row-actions" aria-label="共享权限">
      <label><input type="checkbox" bind:checked={read} /> 读取（含列表、历史和变更流）</label>
      <label><input type="checkbox" bind:checked={write} /> 写入（含读取）</label>
      <label><input type="checkbox" bind:checked={remove} /> 删除（含读取）</label>
    </div>
    <p class="hint">策略、共享设置和整个 cid 的删除始终仅 owner 可操作；写入和删除隐含读取权限。</p>
    <button class="button--primary" type="submit" disabled={busy}>保存共享</button>
  </form>

  <h3>已授权用户</h3>
  {#if shares.length === 0}
    <p class="muted">尚未共享，默认仅 owner 可访问。</p>
  {:else}
    <div class="table-wrap">
      <table>
        <thead><tr><th>用户</th><th>范围</th><th>权限</th><th>操作</th></tr></thead>
        <tbody>
          {#each shares as share (share.id)}
            <tr>
              <td>{share.granteeEmail}</td>
              <td>
                <span class="mono">{share.sidPrefix || '整个 cid'}</span>
                {#if share.clientId}<br /><span class="hint">client: {share.clientId}</span>{/if}
              </td>
              <td>{sharePermissions(share)}</td>
              <td><button class="button--small button--danger" type="button" disabled={busy} onclick={() => revoke(share)}>撤销</button></td>
            </tr>
          {/each}
        </tbody>
      </table>
    </div>
  {/if}

  <h3>审计记录</h3>
  {#if audit.length === 0}
    <p class="muted">暂无共享或跨用户写入记录。</p>
  {:else}
    <div class="table-wrap">
      <table>
        <thead><tr><th>时间</th><th>动作</th><th>操作者</th><th>对象</th></tr></thead>
        <tbody>
          {#each audit as item (item.id)}
            <tr>
              <td>{item.createdAt}</td>
              <td>{item.action}</td>
              <td class="mono">{item.actorId}</td>
              <td class="mono">{item.sid ?? item.granteeId ?? cid}{item.version === null ? '' : ` · ${item.incarnation}:${item.version}`}</td>
            </tr>
          {/each}
        </tbody>
      </table>
    </div>
  {/if}
</section>
