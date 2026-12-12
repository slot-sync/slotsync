/**
 * 策略执行：checkpoint 扫描晋升、稀疏化、GC（两阶段 cron：稀疏化 → liveness 回收）、
 * 配额与限流的服务端执行。策略归属客户端、执行在服务端（工作区 AGENTS.md D22）。
 *
 * <p><b>归属：W1 数据平面流</b>（工作流划分见 backend/docs/plan/p1-plan.md §2）。
 * 其他流不得改动本包文件；跨包共享物放 {@code common}。
 * 策略 spec GT：backend/docs/api-reference/policy-spec-v1.md。
 */
package top.bcw2.slotsync.policy;