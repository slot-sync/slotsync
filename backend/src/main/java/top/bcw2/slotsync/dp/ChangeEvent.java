package top.bcw2.slotsync.dp;

/// 变更流事件（Redis pub/sub 的载荷）。
///
/// @param userId      归属用户
/// @param cid         归属 cid
/// @param op          `upsert` | `delete`
/// @param sid         slot id
/// @param version     upsert 的 per-incarnation 版本号；delete 为 null
/// @param incarnation upsert 的 incarnation id；delete 为 null
public record ChangeEvent(String userId, String cid, String op, String sid, Long version, Long incarnation) {
}
