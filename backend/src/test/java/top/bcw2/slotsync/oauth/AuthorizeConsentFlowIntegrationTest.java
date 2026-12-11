package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
// import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.core.endpoint.PkceParameterNames;
import org.springframework.security.oauth2.core.oidc.OidcScopes;
import org.springframework.security.oauth2.server.authorization.InMemoryOAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.InMemoryOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationException;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationCodeRequestAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationConsentAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2AuthorizationConsentAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContext;
import org.springframework.security.oauth2.server.authorization.context.AuthorizationServerContextHolder;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.security.oauth2.server.authorization.web.authentication.OAuth2AuthorizationCodeRequestAuthenticationConverter;
import org.springframework.security.oauth2.server.authorization.web.authentication.OAuth2AuthorizationConsentAuthenticationConverter;

import top.bcw2.slotsync.cp.client.ClientService;

/// 授权确认链路的集成测试：真实 SAS 转换器 + 真实 SAS provider + 真实 {@link ConsentService}。
///
/// 单测（{@code ConsentServiceTest}）把 SAS 全 mock 掉了，于是"authorize 扩展参数 `policy`
/// 能不能进到确认上下文""确认提交能不能换回授权码"这类**跨组件约定**没人盯。这里改用框架
/// 真实实现把链路钉死：
///
/// 1. authorize 请求 → 真实转换器 → 真实 provider → SAS 暂存授权 + 生成确认 state；
/// 2. 确认上下文（`policy` 预填、cid 权限点）→ 真实 {@link ConsentService}；
/// 3. 确认提交 → 真实 SAS 确认 provider → 授权码（带回 client 原始 state）。
///
/// 用的是 SAS 的 provider/转换器（不是自己复刻的解析器），所以框架行为变化时这个测试会红。
class AuthorizeConsentFlowIntegrationTest {

    private static final String CLIENT_ID = "webui";

    private static final String CLIENT_NAME = "SlotSync WebUI";

    private static final String REDIRECT_URI = "https://app.example.com/callback";

    private static final String USER_ID = "user-1";

    /// client 侧原始 state：确认页用的是 SAS 另生成的 state，回跳必须带回这个。
    private static final String CLIENT_STATE = "client-state-1";

    private static final String CID = "cid-1";

    private static final String READ_SCOPE = "client:" + CID + ":read";

    /// RFC 7636 附录 B 的示例 challenge（43 位 base64url）。
    private static final String CODE_CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";

    private AuthorizationServerSettings settings;

    private InMemoryRegisteredClientRepository registeredClients;

    private InMemoryOAuth2AuthorizationService authorizations;

    private InMemoryOAuth2AuthorizationConsentService consents;

    private ClientService clients;

    private ConsentService consentService;

    @BeforeEach
    void setUp() {
        this.settings = AuthorizationServerSettings.builder().build();
        AuthorizationServerContextHolder.setContext(new TestAuthorizationServerContext(this.settings));

        RegisteredClient client = RegisteredClient.withId("rc-webui")
                .clientId(CLIENT_ID)
                .clientName(CLIENT_NAME)
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                .redirectUri(REDIRECT_URI)
                .scope(OidcScopes.OPENID)
                .clientSettings(ClientSettings.builder()
                        .requireProofKey(true)
                        .requireAuthorizationConsent(true)
                        .build())
                .tokenSettings(TokenSettings.builder()
                        .accessTokenFormat(OAuth2TokenFormat.REFERENCE)
                        .build())
                .build();
        this.registeredClients = new InMemoryRegisteredClientRepository(client);
        this.authorizations = new InMemoryOAuth2AuthorizationService();
        this.consents = new InMemoryOAuth2AuthorizationConsentService();
        this.clients = mock(ClientService.class);
        this.consentService = new ConsentService(this.registeredClients, this.consents, this.authorizations,
                this.clients, this.settings);

        // 已登录用户发起授权（登录页/注册页拿到会话后回到授权端点）。
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(USER_ID, null,
                        List.of(new SimpleGrantedAuthority("ROLE_USER"))));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        AuthorizationServerContextHolder.resetContext();
    }

    @Test
    void authorizeExtensionPolicyReachesConsentContext() {
        String policy = "{\"v\":1,\"retention\":{\"days\":30}}";

        // 真实框架转换器：扩展参数 `policy` 进 additionalParameters（框架透传未知 query 参数）。
        Authentication converted = new OAuth2AuthorizationCodeRequestAuthenticationConverter()
                .convert(authorizeRequest(encode(policy)));
        assertThat(converted).isInstanceOf(OAuth2AuthorizationCodeRequestAuthenticationToken.class);
        OAuth2AuthorizationCodeRequestAuthenticationToken request = (OAuth2AuthorizationCodeRequestAuthenticationToken) converted;
        assertThat(request.getAdditionalParameters()).containsEntry(ConsentService.POLICY_PARAMETER, encode(policy));

        // 真实框架 provider：校验参数 → 需要确认 → 生成确认 state 并暂存授权。
        Authentication authenticated = codeRequestProvider().authenticate(request);
        assertThat(authenticated).isInstanceOf(OAuth2AuthorizationConsentAuthenticationToken.class);
        String consentState = ((OAuth2AuthorizationConsentAuthenticationToken) authenticated).getState();

        // 真实 ConsentService：确认上下文里带解码后的策略（页面预填）与 cid 权限点。
        ConsentService.Pending pending = this.consentService.pending(CLIENT_ID, consentState, USER_ID);
        assertThat(pending.policy()).isEqualTo(policy);
        assertThat(pending.clientName()).isEqualTo(CLIENT_NAME);
        assertThat(pending.redirectUri()).isEqualTo(REDIRECT_URI);
        assertThat(pending.permissions()).extracting(ConsentService.CidPermission::cid).containsExactly(CID);
        assertThat(pending.permissions().get(0).read()).isTrue();
        assertThat(pending.permissions().get(0).write()).isFalse();
    }

    @Test
    void approveCreatesMissingCidWithUserConfirmedPolicy() {
        String policy = "{\"v\":1,\"retention\":{\"days\":30}}";
        String consentState = startAuthorization(encode(policy));
        when(this.clients.exists(USER_ID, CID)).thenReturn(false);

        ConsentService.Approval approved = this.consentService.approve(CLIENT_ID, consentState, List.of(READ_SCOPE),
                policy, USER_ID);

        // 请求里带 openid 时一并提交，id_token 才会签发。
        assertThat(approved.scopes()).containsExactlyInAnyOrder(READ_SCOPE, OidcScopes.OPENID);
        // 注册原子携带用户确认后的策略（不是客户端原样传的那份）。
        verify(this.clients).create(USER_ID, CID, policy);
        assertThat(approved.createdCids()).containsExactly(CID);
        assertThat(approved.existingCids()).isEmpty();
    }

    @Test
    void consentPostIssuesCodeCarryingOriginalClientState() {
        String consentState = startAuthorization(null);

        Authentication converted = new OAuth2AuthorizationConsentAuthenticationConverter()
                .convert(consentRequest(consentState, READ_SCOPE));
        Authentication authenticated = new OAuth2AuthorizationConsentAuthenticationProvider(this.registeredClients,
                this.authorizations, this.consents).authenticate(converted);

        assertThat(authenticated).isInstanceOf(OAuth2AuthorizationCodeRequestAuthenticationToken.class);
        OAuth2AuthorizationCodeRequestAuthenticationToken issued = (OAuth2AuthorizationCodeRequestAuthenticationToken) authenticated;
        assertThat(issued.getAuthorizationCode()).isNotNull();
        // 回跳给 client 的 state 必须是 client 原始 state（确认页用的是 SAS 另生成的 state）。
        assertThat(issued.getState()).isEqualTo(CLIENT_STATE);
        assertThat(issued.getScopes()).contains(READ_SCOPE, OidcScopes.OPENID);
    }

    @Test
    void consentPostRejectsScopeThatWasNotRequested() {
        String consentState = startAuthorization(null);

        Authentication converted = new OAuth2AuthorizationConsentAuthenticationConverter()
                .convert(consentRequest(consentState, "client:other-cid:write"));

        assertThatThrownBy(() -> new OAuth2AuthorizationConsentAuthenticationProvider(this.registeredClients,
                this.authorizations, this.consents).authenticate(converted))
                .isInstanceOf(OAuth2AuthorizationCodeRequestAuthenticationException.class)
                .satisfies(ex -> assertThat(((OAuth2AuthorizationCodeRequestAuthenticationException) ex).getError()
                        .getErrorCode()).isEqualTo(OAuth2ErrorCodes.INVALID_SCOPE));
    }

    @Test
    void grantedConsentLetsNextAuthorizationSkipConsentPage() {
        String consentState = startAuthorization(null);
        submitConsent(consentState, READ_SCOPE);

        // 同一 client 同一组 scope 再授权一次：SAS 记住已授 scope，不再要求确认，直接发码。
        Authentication converted = new OAuth2AuthorizationCodeRequestAuthenticationConverter()
                .convert(authorizeRequest(null));
        Authentication authenticated = codeRequestProvider().authenticate(converted);

        assertThat(authenticated).isInstanceOf(OAuth2AuthorizationCodeRequestAuthenticationToken.class);
        OAuth2AuthorizationCodeRequestAuthenticationToken issued = (OAuth2AuthorizationCodeRequestAuthenticationToken) authenticated;
        assertThat(issued.getAuthorizationCode()).isNotNull();
        assertThat(issued.getState()).isEqualTo(CLIENT_STATE);
    }

    /// 走一遍真实 authorize 链路，返回确认页用的 state。
    private String startAuthorization(String encodedPolicy) {
        Authentication converted = new OAuth2AuthorizationCodeRequestAuthenticationConverter()
                .convert(authorizeRequest(encodedPolicy));
        Authentication authenticated = codeRequestProvider().authenticate(converted);
        assertThat(authenticated).isInstanceOf(OAuth2AuthorizationConsentAuthenticationToken.class);
        return ((OAuth2AuthorizationConsentAuthenticationToken) authenticated).getState();
    }

    private void submitConsent(String consentState, String scope) {
        Authentication converted = new OAuth2AuthorizationConsentAuthenticationConverter()
                .convert(consentRequest(consentState, scope));
        new OAuth2AuthorizationConsentAuthenticationProvider(this.registeredClients, this.authorizations, this.consents)
                .authenticate(converted);
    }

    private OAuth2AuthorizationCodeRequestAuthenticationProvider codeRequestProvider() {
        OAuth2AuthorizationCodeRequestAuthenticationProvider provider =
                new OAuth2AuthorizationCodeRequestAuthenticationProvider(this.registeredClients, this.authorizations,
                        this.consents);
        provider.setAuthenticationValidator(CidScopeValidator.INSTANCE);
        return provider;
    }

    private MockHttpServletRequest authorizeRequest(String encodedPolicy) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/oauth2/authorize");
        request.setRequestURI("/oauth2/authorize");
        request.setScheme("http");
        request.setServerName("127.0.0.1");
        request.setServerPort(8080);
        request.setParameter(OAuth2ParameterNames.CLIENT_ID, CLIENT_ID);
        request.setParameter(OAuth2ParameterNames.RESPONSE_TYPE, "code");
        request.setParameter(OAuth2ParameterNames.REDIRECT_URI, REDIRECT_URI);
        request.setParameter(OAuth2ParameterNames.SCOPE, OidcScopes.OPENID + " " + READ_SCOPE);
        request.setParameter(OAuth2ParameterNames.STATE, CLIENT_STATE);
        request.setParameter(PkceParameterNames.CODE_CHALLENGE, CODE_CHALLENGE);
        request.setParameter(PkceParameterNames.CODE_CHALLENGE_METHOD, "S256");
        if (encodedPolicy != null) {
            request.setParameter(ConsentService.POLICY_PARAMETER, encodedPolicy);
        }
        // SAS 的 getQueryParameters() 只认 query string 里的参数，Mock 请求必须真的带上 query string。
        request.setQueryString(queryString(request));
        return request;
    }

    private static String queryString(MockHttpServletRequest request) {
        StringBuilder builder = new StringBuilder();
        request.getParameterMap().forEach((key, values) -> {
            for (String value : values) {
                if (builder.length() > 0) {
                    builder.append('&');
                }
                builder.append(URLEncoder.encode(key, StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
            }
        });
        return builder.toString();
    }

    /// 确认页提交（`ConsentController` 让前端或服务端页面 POST 回 `/oauth2/authorize`）。
    private MockHttpServletRequest consentRequest(String consentState, String scope) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/oauth2/authorize");
        request.setRequestURI("/oauth2/authorize");
        request.setScheme("http");
        request.setServerName("127.0.0.1");
        request.setServerPort(8080);
        request.setParameter(OAuth2ParameterNames.CLIENT_ID, CLIENT_ID);
        request.setParameter(OAuth2ParameterNames.STATE, consentState);
        request.setParameter(OAuth2ParameterNames.SCOPE, scope);
        return request;
    }

    private static String encode(String policy) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(policy.getBytes(StandardCharsets.UTF_8));
    }

    /// SAS 7.x 的 {@link AuthorizationServerContext} 是接口（两个抽象方法），测试里自建一个最简实现。
    private record TestAuthorizationServerContext(AuthorizationServerSettings settings)
            implements AuthorizationServerContext {

        @Override
        public String getIssuer() {
            return this.settings.getIssuer();
        }

        @Override
        public AuthorizationServerSettings getAuthorizationServerSettings() {
            return this.settings;
        }
    }
}
