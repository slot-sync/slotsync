<script lang="ts">
  import { onMount } from 'svelte';
  import { formatDateTime, listTokensPage, revokeToken, shortId, type TokenInfo } from '../lib/control.js';
  import { PagedList } from '../lib/paged.svelte.js';
  import LoadMore from './LoadMore.svelte';

  interface Props {
    onChanged: () => Promise<void>;
    onError: (cause: unknown) => string;
  }

  let { onChanged, onError }: Props = $props();

  /// 按需分页加载（#53）：不再一次性拉取全部令牌。
  const pager = new PagedList<TokenInfo>((start, end) => listTokensPage(start, end), (cause) => onError(cause));
  const tokens = $derived(pager.items);

  onMount(() => {
    void pager.loadMore();
  });

  let busy = $state<string | null>(null);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);

  async function revoke(token: TokenInfo): Promise<void> {
    if (!window.confirm('撤销该令牌？使用它的设备将无法继续访问。')) return;
    error = null;
    notice = null;
    busy = token.id;
    try {
      await revokeToken(token.id);
      notice = '令牌已撤销。';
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
      <h2>设备令牌</h2>
      <span class="muted">{pager.total} 个有效令牌</span>
    </div>
    <p class="hint">
      令牌是 SDK/设备访问数据的凭据。撤销后，对应设备需要重新授权。
    </p>
    {#if pager.error}
      <p class="message message--error" role="alert">{pager.error}</p>
    {/if}
    {#if tokens.length === 0 && pager.loading}
      <p class="muted">正在加载令牌…</p>
    {:else if tokens.length === 0}
      <p class="muted">当前没有有效的设备令牌。</p>
    {:else}
      <div class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>令牌</th>
              <th>标签</th>
              <th>权限范围</th>
              <th>创建时间</th>
              <th>最近使用</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            {#each tokens as token (token.id)}
              <tr>
                <td class="mono" title={token.id}>{shortId(token.id, 10)}</td>
                <td>{token.label || '—'}</td>
                <td class="mono">{token.scopes.join(' ') || '—'}</td>
                <td>{formatDateTime(token.created_at)}</td>
                <td>{formatDateTime(token.last_used_at)}</td>
                <td>
                  <button
                    class="button--small button--danger"
                    type="button"
                    disabled={busy !== null}
                    onclick={() => revoke(token)}
                  >
                    {busy === token.id ? '撤销中…' : '撤销'}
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
</div>
