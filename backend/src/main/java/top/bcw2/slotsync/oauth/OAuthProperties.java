package top.bcw2.slotsync.oauth;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.oauth.*`：OAuth 协议侧的可配置项。
///
/// 有效期为服务端参数（yaml 可配）：access token 默认 1h、refresh token 默认 30d、
/// 授权码默认 5min（RFC 6749 建议上限）。p1 refresh 不轮换（框架 `reuseRefreshTokens=true`），
/// refresh token 固定至过期/吊销；轮换 + 重放检测属后续 phase。
///
/// 客户端列表只承载「谁可以发起授权码 + PKCE」。scope 由请求方按 cid 动态申请
/// （`client:{cid}:read/write`），校验逻辑见 {@link CidScopeValidator}；
/// 需要收紧到固定 cid 形态的客户端可以声明 `scope-templates`（见 {@link ScopeTemplate}）。
@ConfigurationProperties(prefix = "slotsync.oauth")
public class OAuthProperties {

    private Duration accessTokenTtl = Duration.ofHours(1);

    private Duration refreshTokenTtl = Duration.ofDays(30);

    private Duration authorizationCodeTtl = Duration.ofMinutes(5);

    /// 授权服务器 issuer（出现在 discovery 文档与 token 元数据）；留空则端点使用相对路径。
    private String issuer;

    /// 预注册客户端表，默认含 WebUI dev server
    private List<Client> clients = new ArrayList<>(List.of(defaultWebuiClient()));

    private static Client defaultWebuiClient() {
        Client webui = new Client();
        webui.setClientId("webui");
        webui.setClientName("SlotSync WebUI");
        webui.setRedirectUris(new ArrayList<>(List.of("http://127.0.0.1:5173/oauth/callback")));
        return webui;
    }

    public Duration getAccessTokenTtl() {
        return accessTokenTtl;
    }

    public void setAccessTokenTtl(Duration accessTokenTtl) {
        this.accessTokenTtl = accessTokenTtl;
    }

    public Duration getRefreshTokenTtl() {
        return refreshTokenTtl;
    }

    public void setRefreshTokenTtl(Duration refreshTokenTtl) {
        this.refreshTokenTtl = refreshTokenTtl;
    }

    public Duration getAuthorizationCodeTtl() {
        return authorizationCodeTtl;
    }

    public void setAuthorizationCodeTtl(Duration authorizationCodeTtl) {
        this.authorizationCodeTtl = authorizationCodeTtl;
    }

    public String getIssuer() {
        return issuer;
    }

    public void setIssuer(String issuer) {
        this.issuer = issuer;
    }

    public List<Client> getClients() {
        return clients;
    }

    public void setClients(List<Client> clients) {
        this.clients = clients;
    }

    /// 单个 OAuth client（p1 全部为 public client：`client_secret` 不存在，PKCE 强制）。
    public static class Client {

        private String clientId;

        private String clientName;

        private List<String> redirectUris = new ArrayList<>();

        /// 强制 PKCE（S256）。p1 恒为 true，保留开关便于本地联调。
        private boolean requireProofKey = true;

        /// 是否要求授权确认页；第三方 client 必须 true，WebUI 自签场景可 false。
        private boolean requireConsent = true;

        /// 允许申请哪些 scope（模板形态，见 {@link ScopeTemplate}）；留空 = 只校验 scope 形态。
        private List<String> scopeTemplates = new ArrayList<>();

        public String getClientId() {
            return clientId;
        }

        public void setClientId(String clientId) {
            this.clientId = clientId;
        }

        public String getClientName() {
            return clientName;
        }

        public void setClientName(String clientName) {
            this.clientName = clientName;
        }

        public List<String> getRedirectUris() {
            return redirectUris;
        }

        public void setRedirectUris(List<String> redirectUris) {
            this.redirectUris = redirectUris;
        }

        public boolean isRequireProofKey() {
            return requireProofKey;
        }

        public void setRequireProofKey(boolean requireProofKey) {
            this.requireProofKey = requireProofKey;
        }

        public boolean isRequireConsent() {
            return requireConsent;
        }

        public void setRequireConsent(boolean requireConsent) {
            this.requireConsent = requireConsent;
        }

        public List<String> getScopeTemplates() {
            return scopeTemplates;
        }

        public void setScopeTemplates(List<String> scopeTemplates) {
            this.scopeTemplates = scopeTemplates;
        }
    }
}