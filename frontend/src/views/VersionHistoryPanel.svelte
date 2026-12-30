<script lang="ts">
  import { onMount } from 'svelte';
  import type { SlotSync } from '@slot-sync/slotsyncjs';
  import { ApiError } from '../lib/api.js';
  import { formatBytes, formatDateTime, shortId } from '../lib/control.js';
  import SlotValueEditor from './SlotValueEditor.svelte';
  import {
    deleteSlotVersion,
    describeVersionError,
    formatRelativeTime,
    getSlotVersionStar,
    getSlotVersionValue,
    listSlotVersions,
    mergeVersionPages,
    newestFirst,
    newestVersionWindow,
    newerVersionWindow,
    olderVersionWindow,
    summarizeVersions,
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

  let confirmState = $state<{ kind: 'restore' | 'delete'; entry: SlotVersion } | null>(null);
  let starPatches = $state<number[] | null>(null);
  let loadingStar = $state(false);
  // 版本内容预览（#49）：按版本读取原始字节，复用值编辑器只读视图。
  let previewVersion = $state<number | null>(null);
  let previewBytes = $state<Uint8Array | null>(null);
  let previewLoading = $state(false);

  // 递增令牌丢弃过期响应（例如刷新或快速开关弹窗后到达的旧请求）。

  let loadToken = 0;
  let starToken = 0;

  const busy = $derived(actionVersion !== null || paging !== null);
  const hasOlder = $derived(windowStart > 0);
  const hasNewer = $derived(windowEnd < total);
  const latestVersion = $derived(
    windowEnd >= total && versions.length > 0 ? versions[0].version : null,
  );
  const summary = $derived(summarizeVersions(versions));
  const loadedPercent = $derived(
    total > 0 ? Math.min(100, Math.round((versions.length / total) * 100)) : 0,
  );

  onMount(() => {
    void loadInitial();
  });

  function sizePercent(size: number): number {
    if (summary.maxSize <= 0 || size <= 0) return 6;
    return Math.max(8, Math.min(100, Math.round((size / summary.maxSize) * 100)));
  }

  function isLatest(entry: SlotVersion): boolean {
    return latestVersion !== null && entry.version === latestVersion;
  }

  function nodeKind(entry: SlotVersion): 'reclaimed' | 'latest' | 'checkpoint' | 'delta' {
    if (!entry.content_available) return 'reclaimed';
    if (isLatest(entry)) return 'latest';
    if (entry.is_checkpoint) return 'checkpoint';
    return 'delta';
  }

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
      windowEnd = Math.min(page.total, range.start + page.versions.length);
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
      windowEnd = Math.min(page.total, range.start + page.versions.length);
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

  function openRestoreConfirm(entry: SlotVersion): void {
    if (!entry.content_available || loading || busy) return;
    starToken += 1;
    starPatches = null;
    loadingStar = false;
    confirmState = { kind: 'restore', entry };
  }

  function openDeleteConfirm(entry: SlotVersion): void {
    if (loading || busy) return;
    const token = ++starToken;
    starPatches = null;
    loadingStar = false;
    confirmState = { kind: 'delete', entry };
    if (entry.is_checkpoint) {
      loadingStar = true;
      void getSlotVersionStar(cid, sid, entry.version)
        .then((star) => {
          if (token === starToken) starPatches = star.patches;
        })
        .catch(() => {
          if (token === starToken) starPatches = null;
        })
        .finally(() => {
          if (token === starToken) loadingStar = false;
        });
    }
  }

  function closeConfirm(): void {
    if (actionVersion !== null) return;
    starToken += 1;
    confirmState = null;
    starPatches = null;
    loadingStar = false;
  }

  function handleWindowKeydown(event: KeyboardEvent): void {
    if (event.key === 'Escape' && confirmState && actionVersion === null) {
      closeConfirm();
    }
  }

  async function executeConfirm(): Promise<void> {
    const active = confirmState;
    if (!active || loading || busy) return;
    if (active.kind === 'restore') {
      await performRestore(active.entry);
    } else {
      await performDelete(active.entry);
    }
  }

  async function performRestore(entry: SlotVersion): Promise<void> {
    error = null;
    notice = null;
    actionVersion = entry.version;
    actionKind = 'restore';
    try {
      const value = await getSlotVersionValue(cid, sid, entry.version);
      await sdk.put(sid, value);
      confirmState = null;
      notice = `已将版本 v${entry.version} 的内容恢复并写入为新版本。`;
      await reloadAfterChange();
    } catch (cause) {
      confirmState = null;
      error = describeVersionError(cause);
      if (cause instanceof ApiError && (cause.status === 410 || cause.status === 404)) {
        await reloadAfterChange();
      }
    } finally {
      actionVersion = null;
      actionKind = null;
    }
  }

  async function performDelete(entry: SlotVersion): Promise<void> {
    error = null;
    notice = null;
    actionVersion = entry.version;
    actionKind = 'delete';
    try {
      await deleteSlotVersion(cid, sid, entry.version);
      confirmState = null;
      notice = `版本 v${entry.version} 已删除。`;
      await reloadAfterChange();
    } catch (cause) {
      confirmState = null;
      error = describeVersionError(cause);
    } finally {
      actionVersion = null;
      actionKind = null;
    }
  }
</script>

<svelte:window onkeydown={handleWindowKeydown} />

<section class="panel-card version-history" aria-labelledby="version-history-title">
  <div class="version-history__header">
    <div class="version-history__heading">
      <div class="version-history__title-row">
        <span class="version-history__icon" aria-hidden="true">
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.8">
            <circle cx="10" cy="10" r="7.5" />
            <path d="M10 6v4.2l2.8 1.8" stroke-linecap="round" stroke-linejoin="round" />
          </svg>
        </span>
        <h2 id="version-history-title">版本历史</h2>
        <span class="mono version-history__sid" title={sid}>{shortId(sid, 36)}</span>
      </div>
      <p class="hint">
        按时间倒序分页展示（最新在前）。恢复操作会以盲写方式追加新版本，不改写既有历史。
      </p>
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

  {#if !loading && versions.length > 0}
    <div class="version-toolbar">
      <div class="version-stats" aria-label="已加载版本摘要">
        <span class="version-stat">共 <strong>{total}</strong> 个版本</span>
        <span class="version-stat">检查点 <strong>{summary.checkpoints}</strong></span>
        <span class="version-stat">可读 <strong>{summary.available}</strong></span>
        {#if summary.reclaimed > 0}
          <span class="version-stat version-stat--muted">已回收 <strong>{summary.reclaimed}</strong></span>
        {/if}
      </div>
      <div class="version-legend" aria-label="时间线图例">
        <span class="version-legend__item">
          <span class="version-legend__dot version-legend__dot--latest" aria-hidden="true"></span>
          当前最新
        </span>
        <span class="version-legend__item">
          <span class="version-legend__dot version-legend__dot--checkpoint" aria-hidden="true"></span>
          检查点
        </span>
        <span class="version-legend__item">
          <span class="version-legend__dot version-legend__dot--delta" aria-hidden="true"></span>
          增量
        </span>
        <span class="version-legend__item">
          <span class="version-legend__dot version-legend__dot--reclaimed" aria-hidden="true"></span>
          已回收
        </span>
      </div>
    </div>
  {/if}

  {#if error}
    <p class="message message--error" role="alert">{error}</p>
  {/if}
  {#if notice}
    <p class="message message--success" role="status">{notice}</p>
  {/if}

  {#if loading}
    <div class="version-skeleton" role="status" aria-label="正在加载版本历史">
      {#each [0, 1, 2] as idx (idx)}
        <div class="version-skeleton__row">
          <span class="version-skeleton__dot"></span>
          <div class="version-skeleton__card"></div>
        </div>
      {/each}
    </div>
  {:else if versions.length === 0}
    {#if !error}
      <div class="version-empty">
        <p class="muted">该槽位还没有可显示的版本记录。</p>
      </div>
    {/if}
  {:else}
    <ol class="version-timeline" aria-label="版本时间线，最新在前">
      {#each versions as entry (entry.version)}
        {@const kind = nodeKind(entry)}
        {@const latest = isLatest(entry)}
        <li
          class={`version-node version-node--${kind}`}
          class:version-node--reclaimed={!entry.content_available}
          aria-label={`版本 ${entry.version}${latest ? '，当前最新' : ''}${entry.is_checkpoint ? '，检查点' : '，增量'}${entry.content_available ? '' : '，内容已回收'}`}
        >
          <div class="version-node__aside">
            <time class="version-node__relative" datetime={entry.created_at} title={formatDateTime(entry.created_at)}>
              {formatRelativeTime(entry.created_at)}
            </time>
            <span class="version-node__time-sub">{formatDateTime(entry.created_at)}</span>
          </div>

          <div class="version-node__rail" aria-hidden="true">
            <span class={`version-node__dot version-node__dot--${kind}`}>
              {#if kind === 'checkpoint'}
                <span class="version-node__diamond"></span>
              {/if}
            </span>
          </div>

          <article class={`version-card version-card--${kind}`}>
            <div class="version-card__head">
              <div class="version-card__title">
                <strong class="version-card__ver mono">v{entry.version}</strong>
                {#if latest}
                  <span class="badge badge--latest">当前最新</span>
                {/if}
                {#if entry.is_checkpoint}
                  <span class="badge badge--checkpoint">检查点</span>
                {:else}
                  <span class="badge badge--delta">增量</span>
                {/if}
                {#if !entry.content_available}
                  <span class="badge badge--reclaimed">已回收</span>
                {/if}
              </div>

              <div class="row-actions">
                {#if entry.content_available}
                  <button
                    class="button--small button--ghost version-btn--restore"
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
                    onclick={() => openRestoreConfirm(entry)}
                  >
                    {actionKind === 'restore' && actionVersion === entry.version ? '恢复中…' : '恢复此版本'}
                  </button>
                {/if}
                <button
                  class="button--small button--danger"
                  type="button"
                  disabled={busy || loading}
                  onclick={() => openDeleteConfirm(entry)}
                >
                  {actionKind === 'delete' && actionVersion === entry.version ? '删除中…' : '删除此版本'}
                </button>
              </div>
            </div>

            <div class="version-card__meta">
              <div class="version-meta__size">
                <span class="version-meta__label">大小</span>
                <span class="version-meta__value">{formatBytes(entry.size)}</span>
                <span class="version-size-bar" aria-hidden="true">
                  <span class="version-size-bar__fill" style={`width: ${sizePercent(entry.size)}%`}></span>
                </span>
              </div>
              <div class="version-meta__item version-meta__item--mobile-time">
                <span class="version-meta__label">时间</span>
                <span class="version-meta__value">{formatDateTime(entry.created_at)}</span>
              </div>
              <div class="version-meta__item">
                <span class="version-meta__label">incarnation</span>
                <span class="version-meta__value mono">#{entry.incarnation}</span>
              </div>
              {#if entry.actor_id}
                <div class="version-meta__item">
                  <span class="version-meta__label">写入者</span>
                  <span class="version-meta__value mono">{entry.actor_id}</span>
                </div>
              {/if}
              {#if entry.sha256}
                <div class="version-meta__item">
                  <span class="version-meta__label">SHA-256</span>
                  <span class="version-meta__value mono" title={entry.sha256}>{entry.sha256.slice(0, 16)}…</span>
                </div>
              {/if}
            </div>
            {#if !entry.content_available}
              <p class="version-reclaimed-note">
                该版本内容已按保留策略回收（预期状态，仅保留元数据），不可恢复。
              </p>
            {:else if previewVersion === entry.version && previewBytes}
              <SlotValueEditor bytes={previewBytes} readonly />
            {/if}
          </article>
        </li>
      {/each}
    </ol>

    <div class="version-pager">
      <div class="version-pager__status">
        <span class="muted" role="status">
          当前显示 <strong>{versions.length}</strong> / {total} 个版本
        </span>
        <span class="version-pager__bar" aria-hidden="true">
          <span class="version-pager__bar-fill" style={`width: ${loadedPercent}%`}></span>
        </span>
      </div>
      <div class="row-actions">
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
      </div>
    </div>
  {/if}
</section>

{#if confirmState}
  {@const active = confirmState}
  <div
    class="modal-backdrop"
    role="presentation"
    onclick={(event) => {
      if (event.target === event.currentTarget) closeConfirm();
    }}
  >
    <div
      class="card modal version-modal"
      role="dialog"
      aria-modal="true"
      aria-labelledby="version-confirm-title"
    >
      {#if active.kind === 'restore'}
        <h2 id="version-confirm-title">恢复到版本 v{active.entry.version}</h2>
        <p class="modal__text">
          将从控制面读取该版本的历史内容，并通过当前空间的数据面写入为一个<strong>新的版本</strong>（版本号由服务端分配，原有历史不会被改写）。
        </p>

        <dl class="detail-list version-modal__facts">
          <dt>目标版本</dt>
          <dd class="mono">v{active.entry.version} (incarnation #{active.entry.incarnation})</dd>
          <dt>创建时间</dt>
          <dd>{formatDateTime(active.entry.created_at)}</dd>
          <dt>数据大小</dt>
          <dd>{formatBytes(active.entry.size)}</dd>
        </dl>

        <div class="version-callout version-callout--warn" role="note">
          <strong>盲写覆盖风险提示：</strong>
          恢复使用无条件数据面写入（<code>PUT</code>），不会检测并发修改；如果其他客户端刚刚更新了该槽位，本次恢复会覆盖其最新值。
        </div>

        <div class="modal__actions">
          <button
            class="button--ghost"
            type="button"
            disabled={actionVersion !== null}
            onclick={closeConfirm}
          >
            取消
          </button>
          <button
            class="button--primary"
            type="button"
            disabled={actionVersion !== null}
            onclick={executeConfirm}
          >
            {actionKind === 'restore' ? '恢复中…' : '确认恢复'}
          </button>
        </div>
      {:else}
        <h2 id="version-confirm-title">删除版本 v{active.entry.version}</h2>
        <p class="modal__text">
          此操作不可撤销。只会删除 <code>v{active.entry.version}</code> 这一条版本记录及其内容（<code>recursion=false</code>），不会级联删除其他版本。
        </p>

        {#if active.entry.is_checkpoint}
          <div class="version-callout version-callout--warn" role="note">
            <strong>检查点依赖提示：</strong>
            {#if loadingStar}
              正在检查依赖此检查点的增量版本…
            {:else if starPatches && starPatches.length > 0}
              以下 {starPatches.length} 个增量版本以该检查点为参考基线，删除后它们可能无法读取：
              <span class="mono">{starPatches.map((v) => `v${v}`).join('、')}</span>。
            {:else}
              删除检查点后，依赖该基线的增量版本可能因此无法读取。
            {/if}
          </div>
        {/if}

        {#if isLatest(active.entry)}
          <div class="version-callout version-callout--danger" role="note">
            <strong>当前最新版本：</strong>
            <code>v{active.entry.version}</code> 是该槽位当前的最新版本，删除前请确认不再需要当前指向的值。
          </div>
        {/if}

        <div class="modal__actions">
          <button
            class="button--ghost"
            type="button"
            disabled={actionVersion !== null}
            onclick={closeConfirm}
          >
            取消
          </button>
          <button
            class="button--danger version-modal__danger-btn"
            type="button"
            disabled={actionVersion !== null}
            onclick={executeConfirm}
          >
            {actionKind === 'delete' ? '删除中…' : '确认删除'}
          </button>
        </div>
      {/if}
    </div>
  </div>
{/if}
