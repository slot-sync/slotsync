<script lang="ts">
  import { onMount } from 'svelte';
  import type { SlotSync } from '@slot-sync/slotsyncjs';
  import { ApiError } from '../lib/api.js';
  import { formatBytes, formatDateTime, shortId } from '../lib/control.js';
  import SlotValueEditor from './SlotValueEditor.svelte';
  import {
    deleteSlotVersion,
    describeVersionError,
    getSlotVersionValue,
    listSlotVersions,
    mergeVersionPages,
    newestFirst,
    newestVersionWindow,
    newerVersionWindow,
    olderVersionWindow,
    type SlotVersion,
  } from '../lib/versionHistory.js';

  interface Props {
    cid: string;
    sid: string;
    sdk: SlotSync;
    onChanged: () => Promise<void>;
    onClose: () => void;
  }

  let { cid, sid, sdk, onChanged, onClose }: Props = $props();

  let versions = $state<SlotVersion[]>([]);
  let total = $state(0);
  let windowStart = $state(0);
  let windowEnd = $state(0);
  let loading = $state(true);
  let paging = $state<'older' | 'newer' | null>(null);
  let actionKind = $state<'restore' | 'delete' | null>(null);
  let actionVersion = $state<number | null>(null);
  let error = $state<string | null>(null);
  let notice = $state<string | null>(null);
  // 版本内容预览（#49）：按版本读取原始字节，复用值编辑器只读视图。
  let previewVersion = $state<number | null>(null);
  let previewBytes = $state<Uint8Array | null>(null);
  let previewLoading = $state(false);
  // 递增令牌丢弃过期响应（例如刷新或重连后到达的旧分页）。
  let loadToken = 0;

  const busy = $derived(actionVersion !== null || paging !== null);
  const hasOlder = $derived(windowStart > 0);
  const hasNewer = $derived(windowEnd < total);

  onMount(() => {
    void loadInitial();
  });

  async function loadInitial(): Promise<void> {
    const token = ++loadToken;
    loading = true;
    try {
      // 不带分页参数只返回 total，避免为了分页而拉取完整历史。
      const probe = await listSlotVersions(cid, sid);
      if (token !== loadToken) return;
      total = probe.total;
      if (probe.total <= 0) {
        versions = [];
        windowStart = 0;
        windowEnd = 0;
        return;
      }
      const range = newestVersionWindow(probe.total);
      if (!range) {
        versions = [];
        windowStart = 0;
        windowEnd = 0;
        return;
      }
      const page = await listSlotVersions(cid, sid, range);
      if (token !== loadToken) return;
      versions = newestFirst(page.versions);
      total = page.total;
      windowStart = range.start;
      windowEnd = range.start + page.versions.length;
    } catch (cause) {
      if (token !== loadToken) return;
      versions = [];
      total = 0;
      windowStart = 0;
      windowEnd = 0;
      error = describeVersionError(cause);
    } finally {
      if (token === loadToken) loading = false;
    }
  }

  async function refresh(): Promise<void> {
    if (loading || busy) return;
    error = null;
    notice = null;
    await loadInitial();
  }

  async function loadOlder(): Promise<void> {
    const range = olderVersionWindow(windowStart);
    if (!range || loading || busy) return;
    const token = ++loadToken;
    paging = 'older';
    error = null;
    try {
      const page = await listSlotVersions(cid, sid, range);
      if (token !== loadToken) return;
      versions = mergeVersionPages(versions, page.versions);
      total = page.total;
      windowStart = range.start;
      windowEnd = Math.min(windowEnd, page.total);
    } catch (cause) {
      if (token === loadToken) error = describeVersionError(cause);
    } finally {
      if (token === loadToken) paging = null;
    }
  }

  async function loadNewer(): Promise<void> {
    const range = newerVersionWindow(windowEnd, total);
    if (!range || loading || busy) return;
    const token = ++loadToken;
    paging = 'newer';
    error = null;
    try {
      const page = await listSlotVersions(cid, sid, range);
      if (token !== loadToken) return;
      versions = mergeVersionPages(versions, page.versions);
      total = page.total;
      windowEnd = range.end;
    } catch (cause) {
      if (token === loadToken) error = describeVersionError(cause);
    } finally {
      if (token === loadToken) paging = null;
    }
  }

  async function reloadAfterChange(): Promise<void> {
    await loadInitial();
    await onChanged();
  }

  async function togglePreview(entry: SlotVersion): Promise<void> {
    if (previewVersion === entry.version) {
      previewVersion = null;
      previewBytes = null;
      return;
    }
    if (!entry.content_available || previewLoading) return;
    error = null;
    previewVersion = entry.version;
    previewBytes = null;
    previewLoading = true;
    try {
      previewBytes = await getSlotVersionValue(cid, sid, entry.version);
    } catch (cause) {
      error = describeVersionError(cause);
      previewVersion = null;
    } finally {
      previewLoading = false;
    }
  }

  async function restoreVersion(entry: SlotVersion): Promise<void> {
    if (!entry.content_available || loading || busy) return;
    const confirmed = window.confirm(
      `恢复版本 ${entry.version}？\n\n` +
        '将读取该版本的内容，并通过当前空间的数据面写入为一个新版本（版本号由服务器分配）。\n' +
        '恢复是盲写，不会检查并发修改，可能覆盖其他客户端刚刚写入的内容。',
    );
    if (!confirmed) return;
    error = null;
    notice = null;
    actionVersion = entry.version;
    actionKind = 'restore';
    try {
      const value = await getSlotVersionValue(cid, sid, entry.version);
      await sdk.put(sid, value);
      notice = `已恢复版本 ${entry.version}，并作为一个新版本写入。`;
      await reloadAfterChange();
    } catch (cause) {
      error = describeVersionError(cause);
      if (cause instanceof ApiError && (cause.status === 410 || cause.status === 404)) {
        await reloadAfterChange();
      }
    } finally {
      actionVersion = null;
      actionKind = null;
    }
  }

  async function removeVersion(entry: SlotVersion): Promise<void> {
    if (loading || busy) return;
    const detail = entry.is_checkpoint
      ? '\n\n只会删除这一个版本，不会级联删除其他版本；但依赖该基线的后续增量版本可能因此无法读取。'
      : '';
    const confirmed = window.confirm(
      `删除版本 ${entry.version}？此操作不可撤销。${detail}`,
    );
    if (!confirmed) return;
    error = null;
    notice = null;
    actionVersion = entry.version;
    actionKind = 'delete';
    try {
      await deleteSlotVersion(cid, sid, entry.version);
      notice = `版本 ${entry.version} 已删除。`;
      await reloadAfterChange();
    } catch (cause) {
      error = describeVersionError(cause);
    } finally {
      actionVersion = null;
      actionKind = null;
    }
  }
</script>

<section class="panel-card version-history" aria-labelledby="version-history-title">
  <div class="panel-card__head">
    <div>
      <h2 id="version-history-title">
        版本历史
        <span class="mono version-history__sid" title={sid}>{shortId(sid, 36)}</span>
      </h2>
      <p class="hint">最新版本在前。恢复会把旧内容作为一次新的写入，不会改写历史版本。</p>
    </div>
    <div class="row-actions">
      <button
        class="button--small button--ghost"
        type="button"
        disabled={loading || busy}
        onclick={refresh}
      >
        {loading ? '加载中…' : '刷新'}
      </button>
      <button class="button--small button--ghost" type="button" onclick={onClose}>关闭</button>
    </div>
  </div>

  {#if error}
    <p class="message message--error" role="alert">{error}</p>
  {/if}
  {#if notice}
    <p class="message message--success" role="status">{notice}</p>
  {/if}

  {#if loading}
    <p class="muted" role="status">正在加载版本历史…</p>
  {:else if versions.length === 0}
    {#if !error}
      <p class="muted">该槽位还没有可显示的版本。</p>
    {/if}
  {:else}
    <ol class="version-timeline" aria-label="版本时间线，最新在前">
      {#each versions as entry (entry.version)}
        <li
          class="version-node"
          class:version-node--reclaimed={!entry.content_available}
          aria-label={`版本 ${entry.version}${entry.is_checkpoint ? '，检查点' : '，增量'}${entry.content_available ? '' : '，内容已回收'}`}
        >
          <span class="version-node__dot" aria-hidden="true"></span>
          <div class="version-card">
            <div class="version-card__head">
              <div class="version-card__title">
                <strong>版本 {entry.version}</strong>
                {#if entry.is_checkpoint}
                  <span class="badge badge--checkpoint">检查点</span>
                {:else}
                  <span class="badge">增量</span>
                {/if}
                {#if !entry.content_available}
                  <span class="badge badge--reclaimed">已回收</span>
                {/if}
              </div>
              <div class="row-actions">
                {#if entry.content_available}
                  <button
                    class="button--small button--ghost"
                    type="button"
                    disabled={busy || loading || previewLoading}
                    aria-pressed={previewVersion === entry.version}
                    onclick={() => togglePreview(entry)}
                  >
                    {previewLoading && previewVersion === entry.version
                      ? '读取中…'
                      : previewVersion === entry.version
                        ? '收起内容'
                        : '查看内容'}
                  </button>
                  <button
                    class="button--small button--ghost"
                    type="button"
                    disabled={busy || loading}
                    onclick={() => restoreVersion(entry)}
                  >
                    {actionKind === 'restore' && actionVersion === entry.version ? '恢复中…' : '恢复此版本'}
                  </button>
                {/if}
                <button
                  class="button--small button--danger"
                  type="button"
                  disabled={busy || loading}
                  onclick={() => removeVersion(entry)}
                >
                  {actionKind === 'delete' && actionVersion === entry.version ? '删除中…' : '删除此版本'}
                </button>
              </div>
            </div>
            <dl class="version-facts">
              <div>
                <dt>创建时间</dt>
                <dd>{formatDateTime(entry.created_at)}</dd>
              </div>
              <div>
                <dt>大小</dt>
                <dd>{formatBytes(entry.size)}</dd>
              </div>
              <div>
                <dt>incarnation</dt>
                <dd class="mono">{entry.incarnation}</dd>
              </div>
            </dl>
            {#if !entry.content_available}
              <p class="hint">该版本的内容已被策略回收，仅保留元数据，无法恢复。</p>
            {:else if previewVersion === entry.version && previewBytes}
              <SlotValueEditor bytes={previewBytes} readonly />
            {/if}
          </div>
        </li>
      {/each}
    </ol>

    <div class="version-pager">
      <span class="muted" role="status">当前显示 {versions.length} / {total} 个版本</span>
      <div class="row-actions">
        {#if hasOlder}
          <button
            class="button--small button--ghost"
            type="button"
            disabled={busy || loading}
            onclick={loadOlder}
          >
            {paging === 'older' ? '加载中…' : '加载更早版本'}
          </button>
        {/if}
        {#if hasNewer}
          <button
            class="button--small button--ghost"
            type="button"
            disabled={busy || loading}
            onclick={loadNewer}
          >
            {paging === 'newer' ? '加载中…' : '加载更新版本'}
          </button>
        {/if}
      </div>
    </div>
  {/if}
</section>
