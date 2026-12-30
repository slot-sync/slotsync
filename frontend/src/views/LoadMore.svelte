<script lang="ts">
  interface Props {
    loading: boolean;
    done: boolean;
    loaded: number;
    total: number;
    onLoadMore: () => void;
  }

  let { loading, done, loaded, total, onLoadMore }: Props = $props();

  let sentinel = $state<HTMLDivElement | null>(null);

  /// 滚动到底部附近自动加载下一页；按钮是无 IntersectionObserver 环境的回退。
  $effect(() => {
    const node = sentinel;
    if (done || !node || typeof IntersectionObserver === 'undefined') return;
    const observer = new IntersectionObserver(
      (entries) => {
        if (entries.some((entry) => entry.isIntersecting)) onLoadMore();
      },
      { rootMargin: '240px' },
    );
    observer.observe(node);
    return () => observer.disconnect();
  });
</script>

{#if !done}
  <div class="load-more" bind:this={sentinel}>
    <button class="button--ghost button--small" type="button" disabled={loading} onclick={onLoadMore}>
      {loading ? '加载中…' : `加载更多（已加载 ${loaded}${total > 0 ? ` / ${total}` : ''}）`}
    </button>
  </div>
{:else if total > 0}
  <p class="hint">共 {total} 条，已全部加载。</p>
{/if}

<style>
  .load-more {
    display: flex;
    justify-content: center;
    padding: 0.5rem 0;
  }
</style>
