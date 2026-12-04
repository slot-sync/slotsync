/**
 * 四流共享物：统一错误体 {@code {error, message}}、{@code start:end} 左闭右开分页
 * envelope、ISO 8601 UTC 时间格式、SlotMeta/Policy 类型。
 * 必须比任何业务代码先定（协议 GT：backend/docs/api-reference/protocol-v1.md）。
 *
 * <p><b>归属：W1 数据平面流</b>（工作流划分见 backend/docs/plan/p1-plan.md §2）。
 * 本包是编译期契约，改动影响全部四条流，需四流会签；业务逻辑不得放入本包。
 */
package top.bcw2.slotsync.common;