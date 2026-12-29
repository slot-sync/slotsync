# SDK 测试与回归（#43）

## 命令

```bash
pnpm --filter @slot-sync/slotsyncjs test            # 全部单测
pnpm --filter @slot-sync/slotsyncjs test:coverage   # v8 覆盖率报告（无硬性覆盖率门槛）
```

覆盖率用于**找缺口**，不作为验收数字：p1 的验收标准是「已交付的行为可被回归」，
即行为退化时必须有测试失败，而不是某个百分比。

## 行为回归套件

`tests/regression-p1.test.ts` 只补充 `main` 在 merge-base `0109634` 上还没有断言的 p1 行为。
断线恢复、瞬时条件读失败、凭据 401 终态、delete 帧路由与 scope 分区发现已由
`tests/sync-engine.test.ts` 和 `tests/cache.test.ts` 覆盖，不在本套件重复：

| 行为 | 新增回归断言 |
|---|---|
| 删除被 blocked | `clearScope` 在 `indexedDB.deleteDatabase` 只触发 `onblocked` 时也完成，不让 logout 挂起 |
| 无 `databases()` 环境 | `clearScope` 退化为擦掉本 scope 已知分区（own 与历史分区） |
| 无随机 UUID 环境 | `crypto.randomUUID` 缺失时仍生成稳定 tab id |

套件用最小化的假 `indexedDB` 与 `sessionStorage` 驱动，不启动网关也不涉及 SSE；
删除挂起保护用假定时器做有界等待，超时会以断言失败报告，而不是让用例一直挂住。

## 加测试的约定

- 新 p1 行为先写「行为退化会失败」的断言，再谈覆盖率；
- 已有行为不重复堆断言，缺什么补什么；
- 不 mock 掉被测决策本身（例如退避、分区命名、事件路由）；
- 异步等待必须有可失败的界限，禁止无界挂起或真实等待。
