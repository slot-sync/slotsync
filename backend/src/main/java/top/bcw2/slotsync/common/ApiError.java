package top.bcw2.slotsync.common;

/// 统一错误体（四流共享，改动需四流会签）。
///
/// GT：`backend/docs/api-reference/protocol-v1.md` §1「统一错误 body」与
/// `control-plane-v1.md` §5：所有错误响应（无 body 的除外）为
/// `{"error": "<code>", "message": "<人类可读描述>"}`。
/// `error` 为机器可读码，`message` 仅供展示、不参与程序逻辑。
/// OAuth 端点（`/oauth2/*`）按 RFC 错误形态，不适用本约定。
///
/// 状态码 ↔ error 码对照表在两份 GT 中，本类只承载形状，不内置映射。
public record ApiError(String error, String message) {
}