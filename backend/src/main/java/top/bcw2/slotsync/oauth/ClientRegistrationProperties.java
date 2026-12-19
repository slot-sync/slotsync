package top.bcw2.slotsync.oauth;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.oauth.registration.*`：RFC 7591 动态客户端注册端点的开关与限额。
///
/// 端点是匿名可访问的（RFC 7591 的「open registration」模式）：本项目的 client 全部是
/// public client，真正的授权边界是用户确认页，注册本身不授权任何数据。但匿名写入必须有
/// 上限，否则就是一条零成本的建表通道，所以默认按来源 IP 限流。
@ConfigurationProperties(prefix = "slotsync.oauth.registration")
public class ClientRegistrationProperties {

    /// 是否启用 `POST /oauth2/register`；关闭时端点 404、元数据不披露 `registration_endpoint`。
    private boolean enabled = true;

    /// 单个来源 IP 每小时最多注册多少个 client，超限 429。
    private int maxPerHourPerIp = 60;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getMaxPerHourPerIp() {
        return maxPerHourPerIp;
    }

    public void setMaxPerHourPerIp(int maxPerHourPerIp) {
        this.maxPerHourPerIp = maxPerHourPerIp;
    }
}
