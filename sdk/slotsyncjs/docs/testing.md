# SDK 测试与回归（#43）

## 命令

```bash
pnpm --filter @slot-sync/slotsyncjs test            # 全部单测
pnpm --filter @slot-sync/slotsyncjs test:coverage   # v8 覆盖率报告（无硬性覆盖率门槛）
```

覆盖率用于**找缺口**，不作为验收数字：p1 的验收标准是「已交付的行为可被回归」，
即行为退化时必须有测试失败，而不是某个百分比。

## 行为回归套件

`tests/regression-p1.test.ts` 固化此前没有断言的 p1 决策，全部走公开/半公开行为而不是实现细节：

| 行为 | 回归断言 |
|---|---|
| 断线恢复 | 浏览器 `online` 事件发出 `online` 通知并立即重连变更流，而不是等剩余退避 |
| 条件读失败降级 | 单个 slot 的瞬时 500 不阻塞变更流建立 |
| 凭据失效清理 | 条件读 401 判定为终态：不开流、不留后台重连 |
| 变更帧路由 | `op=delete` 只清理已订阅 sid 的本地缓存，未订阅 sid 直接忽略 |
| 缓存分区清理 | `clearScope` 通过 `indexedDB.databases()` 擦掉本 scope 全部 tab 分区，不碰别的 scope |
| 清理降级 | 浏览器没有 `databases()` 时仍擦掉已知分区；删除被 blocked 也正常完成（logout 不挂起） |
| 无随机 UUID 环境 | `crypto.randomUUID` 缺失时仍生成稳定 tab id |

套件用可控的 SSE body、假 `indexedDB` 与假定时器驱动，因此不需要网关，也不会依赖真实时序。

## 加测试的约定

- 新 p1 行为先写「行为退化会失败」的断言，再谈覆盖率；
- 不 mock 掉被测决策本身（例如退避、分区命名、事件路由）；
- 时序用 fake timers，SSE 用手动 enqueue，禁止真实等待。
