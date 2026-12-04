/**
 * OAuth 业务：授权确认页对接、client/cid 注册、scope 体系（{@code client:{cid}:read/write}）。
 * 协议端点本身（{@code /oauth2/*}）由 Spring Security 7 内置 SAS 托管，不在此手写；
 * 安全链配置在 {@code config} 包。
 *
 * <p><b>归属：W2 认证限流流</b>（工作流划分见 backend/docs/plan/p1-plan.md §2）。
 * 其他流不得改动本包文件；跨包共享物放 {@code common}。
 * 端点与 scope GT：backend/docs/api-reference/oauth.md。
 */
package top.bcw2.slotsync.oauth;