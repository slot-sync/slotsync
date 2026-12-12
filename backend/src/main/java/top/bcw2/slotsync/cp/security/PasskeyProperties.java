package top.bcw2.slotsync.cp.security;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.passkey.*`：WebAuthn 依赖方（RP）参数。
///
/// `rpId` 是域名（不含 scheme/端口），`origins` 是允许的页面 origin——passkey 的安全性
/// 建立在这两个值稳定且走 HTTPS 上（见 `deployment/reverse-proxy.md`）。本地开发用
/// `127.0.0.1` + `http://127.0.0.1:5173`，浏览器把 localhost 视为安全上下文。
@ConfigurationProperties(prefix = "slotsync.passkey")
public class PasskeyProperties {

    /// RP ID：浏览器的 rpIdHash 就是它的 SHA-256。
    private String rpId = "127.0.0.1";

    /// 展示给用户的 RP 名称。
    private String rpName = "SlotSync";

    /// 允许的 origin（浏览器 clientDataJSON.origin 必须精确命中其一）。
    private List<String> origins = List.of("http://127.0.0.1:5173");

    /// 注册/登录挑战的有效期。
    private Duration challengeTtl = Duration.ofMinutes(5);

    public String getRpId() {
        return rpId;
    }

    public void setRpId(String rpId) {
        this.rpId = rpId;
    }

    public String getRpName() {
        return rpName;
    }

    public void setRpName(String rpName) {
        this.rpName = rpName;
    }

    public List<String> getOrigins() {
        return origins;
    }

    public void setOrigins(List<String> origins) {
        this.origins = origins;
    }

    public Duration getChallengeTtl() {
        return challengeTtl;
    }

    public void setChallengeTtl(Duration challengeTtl) {
        this.challengeTtl = challengeTtl;
    }
}
