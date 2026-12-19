package top.bcw2.slotsync.oauth;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/// RFC 7591 §3.2.1 的注册响应体。
///
/// `client_secret` 永远不出现：本项目的 client 都是 public client（`token_endpoint_auth_method=none`），
/// 没有 secret 可发。
///
/// `scope` 回显登记下来的 scope 模板（含 `client:*:read` 这类通配），不是 client 将来实际
/// 申请的 cid 权限点——那些在授权时按模板校验后逐个申请。
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ClientRegistrationResponse(
        String client_id,
        long client_id_issued_at,
        List<String> redirect_uris,
        List<String> grant_types,
        List<String> response_types,
        String token_endpoint_auth_method,
        String client_name,
        String scope) {
}
