package top.bcw2.slotsync.oauth;

import java.util.List;

/// RFC 7591 §2 的客户端元数据请求体。
///
/// 只声明本项目支持的字段（`not_before`/`jwks_uri`/`software_id` 等一律不收：没有用到，
/// 存下来只会变成"看起来支持"的假象）。字段名用 snake_case 是协议要求，Java 侧保持
/// record 组件同名，Jackson 才能一一映射。
///
/// 可选字段缺失时是 null（不是空列表），校验里按"未提供"处理。
public record ClientRegistrationRequest(
        List<String> redirect_uris,
        String client_name,
        List<String> grant_types,
        List<String> response_types,
        String token_endpoint_auth_method,
        String scope) {
}
