/**
 * 数据面 {@code /dp/v1}（bearer token + CORS）：slot 读写、列表对账、策略只读端点。
 *
 * <p><b>归属：W1 数据平面流</b>（工作流划分见 backend/docs/plan/p1-plan.md §2）。
 * 其他流不得改动本包文件；跨包共享物放 {@code common}。
 * 协议 GT：backend/docs/api-reference/protocol-v1.md。
 */
package top.bcw2.slotsync.dp;