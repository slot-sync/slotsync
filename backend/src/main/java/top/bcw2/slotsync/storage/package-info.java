/**
 * 存储层：双 DataSource（dp/cp 两 schema、两套 Flyway 迁移历史）、Redis 纯缓存、
 * storage backend 接口（MySQL 唯一数据源，方言 SQL 收口于此）。
 *
 * <p><b>归属：W1 数据平面流</b>（工作流划分见 backend/docs/plan/p1-plan.md §2）。
 * 任何端点只写一个库，跨边界的删除靠 liveness GC 异步回收（工作区 AGENTS.md §4.1 D3）。
 * 其他流不得改动本包文件；跨包共享物放 {@code common}。
 */
package top.bcw2.slotsync.storage;