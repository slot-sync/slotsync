/**
 * 控制面 {@code /cp/v1}（session 认证，仅 WebUI，不开 CORS）：账号、cid 管理、
 * 历史浏览、用量、策略修改、会话/token 管理。
 *
 * <p><b>归属：W2 认证限流流</b>（工作流划分见 backend/docs/plan/p1-plan.md §2）。
 * 其他流不得改动本包文件；跨包共享物放 {@code common}。
 * 协议 GT：backend/docs/api-reference/control-plane-v1.md。
 */
package top.bcw2.slotsync.cp;