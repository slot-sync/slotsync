/**
 * 全局配置：四条安全链（{@code @Order} 顺序 /oauth2 → /dp → /cp → 静态/actuator，
 * 工作区 AGENTS.md §4.1 D7，顺序是 J1 冲突热点，改动需四流会签）、
 * CORS、actuator 健康指示器装配等跨流配置。
 *
 * <p><b>归属：W4 基座流</b>（工作流划分见 backend/docs/plan/p1-plan.md §2）。
 * 其他流不得改动本包文件；业务侧配置诉求以提案形式交 W4。
 */
package top.bcw2.slotsync.config;