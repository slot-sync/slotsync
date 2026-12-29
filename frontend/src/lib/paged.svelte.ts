/// 控制面/数据面列表的通用懒加载状态（#53）。
/// 协议分页保持 `start:end` 左闭右开、排序不变；每页按需拉取，不再先读 total
/// 再 `0:total` 全量拉取。
export interface Page<T> {
  items: T[];
  total: number;
}

export type PageFetcher<T> = (start: number, end: number) => Promise<Page<T>>;

export const DEFAULT_PAGE_SIZE = 50;

export class PagedList<T> {
  items = $state<T[]>([]);
  total = $state(0);
  loading = $state(false);
  done = $state(false);
  error = $state<string | null>(null);

  private readonly fetcher: PageFetcher<T>;
  private readonly pageSize: number;
  private readonly onError?: (cause: unknown) => string;
  // 防止自动加载与按钮点击并发触发同一页。
  private inFlight = false;

  constructor(fetcher: PageFetcher<T>, onError?: (cause: unknown) => string, pageSize = DEFAULT_PAGE_SIZE) {
    this.fetcher = fetcher;
    this.onError = onError;
    this.pageSize = pageSize;
  }

  get loaded(): number {
    return this.items.length;
  }

  async loadMore(): Promise<void> {
    if (this.loading || this.done || this.inFlight) return;
    this.inFlight = true;
    this.loading = true;
    this.error = null;
    try {
      const start = this.items.length;
      const page = await this.fetcher(start, start + this.pageSize);
      this.items = [...this.items, ...page.items];
      this.total = page.total;
      if (page.items.length === 0 || this.items.length >= this.total) this.done = true;
    } catch (cause) {
      this.error = this.onError ? this.onError(cause) : cause instanceof Error ? cause.message : '加载失败。';
    } finally {
      this.loading = false;
      this.inFlight = false;
    }
  }

  /// 行操作（增删）后从头重读已加载窗口，保持服务端排序。
  async reload(): Promise<void> {
    this.items = [];
    this.total = 0;
    this.done = false;
    this.inFlight = false;
    await this.loadMore();
  }
}
