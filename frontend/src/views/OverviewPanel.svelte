<script lang="ts">
  import type { ClientSummary, HeatmapDay, Usage } from '../lib/control.js';
  import { formatBytes } from '../lib/control.js';

  interface Props {
    usage: Usage | null;
    clients: ClientSummary[];
    heatmap: HeatmapDay[];
  }

  let { usage, clients, heatmap }: Props = $props();

  const totalSlots = $derived(clients.reduce((sum, client) => sum + client.slot_count, 0));
  const totalBytes = $derived(clients.reduce((sum, client) => sum + client.total_bytes, 0));
  const maxHeat = $derived(Math.max(1, ...heatmap.map((day) => day.count)));
  const usedPercent = $derived(
    usage && usage.quota_bytes > 0
      ? Math.min(100, Math.max(0, (usage.used_bytes / usage.quota_bytes) * 100))
      : 0,
  );

  function heatLevel(count: number): number {
    if (count <= 0) return 0;
    return Math.min(4, Math.ceil((count / maxHeat) * 4));
  }
</script>

<div class="panel-stack">
  <section class="panel-card">
    <div class="panel-card__head">
      <h2>用量</h2>
      {#if usage}
        <span class="muted">{formatBytes(usage.used_bytes)} / {formatBytes(usage.quota_bytes)}</span>
      {/if}
    </div>
    {#if usage}
      <div class="meter" aria-label="存储配额使用情况">
        <span class="meter__fill" style={`width: ${usedPercent}%`}></span>
      </div>
      <p class="hint">
        已使用 {usedPercent.toFixed(1)}% 的存储配额，剩余 {formatBytes(Math.max(0, usage.quota_bytes - usage.used_bytes))}。
      </p>
    {:else}
      <p class="muted">暂无用量信息。</p>
    {/if}
  </section>

  <section class="stat-grid">
    <div class="panel-card stat">
      <span class="stat__label">空间数量</span>
      <strong class="stat__value">{clients.length}</strong>
    </div>
    <div class="panel-card stat">
      <span class="stat__label">槽位总数</span>
      <strong class="stat__value">{totalSlots}</strong>
    </div>
    <div class="panel-card stat">
      <span class="stat__label">空间占用量</span>
      <strong class="stat__value">{formatBytes(totalBytes)}</strong>
    </div>
  </section>

  <section class="panel-card">
    <div class="panel-card__head">
      <h2>活动热力图</h2>
      <span class="muted">最近 {heatmap.length} 天</span>
    </div>
    {#if heatmap.length > 0}
      <div class="heatmap" aria-label="最近活动热力图">
        {#each heatmap as day (day.date)}
          <span
            class={`heatmap__cell heatmap__cell--${heatLevel(day.count)}`}
            title={`${day.date}：${day.count} 次操作`}
          ></span>
        {/each}
      </div>
      <div class="heatmap__legend">
        <span>少</span>
        {#each [0, 1, 2, 3, 4] as level (level)}
          <span class={`heatmap__cell heatmap__cell--${level}`}></span>
        {/each}
        <span>多</span>
      </div>
    {:else}
      <p class="muted">暂无活动数据。</p>
    {/if}
  </section>

  {#if clients.length > 0}
    <section class="panel-card">
      <div class="panel-card__head">
        <h2>空间概览</h2>
      </div>
      <div class="table-wrap">
        <table>
          <thead>
            <tr>
              <th>空间</th>
              <th>槽位数</th>
              <th>占用</th>
            </tr>
          </thead>
          <tbody>
            {#each clients as client (client.cid)}
              <tr>
                <td class="mono">{client.cid}</td>
                <td>{client.slot_count}</td>
                <td>{formatBytes(client.total_bytes)}</td>
              </tr>
            {/each}
          </tbody>
        </table>
      </div>
    </section>
  {/if}
</div>
