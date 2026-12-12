package top.bcw2.slotsync.cp.security;

import jakarta.servlet.http.HttpServletRequest;

/// 客户端地址解析：直连时用 `remoteAddr`，反代后按部署约定的转发头取第一个地址。
///
/// 采信转发头是一个必须显式打开的决定（`slotsync.security.trust-client-ip-header`）：
/// 若应用直接暴露在公网而这里信任 `X-Forwarded-For`，任何客户端都能自报一个假 IP，
/// 按 IP 的最大重试就形同虚设。部署形状与约定见 `deployment/reverse-proxy.md`。
public final class ClientAddresses {

    private ClientAddresses() {
    }

    public static String of(HttpServletRequest request, AuthHardeningProperties properties) {
        if (properties.isTrustClientIpHeader()) {
            String forwarded = request.getHeader(properties.getClientIpHeader());
            if (forwarded != null && !forwarded.isBlank()) {
                // X-Forwarded-For: client, proxy1, proxy2 → 最左边是原始客户端。
                return forwarded.split(",")[0].trim();
            }
        }
        return request.getRemoteAddr();
    }
}