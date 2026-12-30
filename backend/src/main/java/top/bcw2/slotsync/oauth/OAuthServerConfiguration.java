package top.bcw2.slotsync.oauth;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import javax.sql.DataSource;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.oauth2.server.authorization.OAuth2AuthorizationServerConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.client.InMemoryRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.AuthorizationServerSettings;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.token.DelegatingOAuth2TokenGenerator;
import org.springframework.security.oauth2.server.authorization.token.JwtGenerator;
import org.springframework.security.oauth2.server.authorization.token.OAuth2AccessTokenGenerator;
import org.springframework.security.oauth2.server.authorization.token.OAuth2TokenGenerator;
import org.springframework.security.oauth2.server.resource.introspection.OpaqueTokenIntrospector;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.MediaTypeRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import top.bcw2.slotsync.config.SecurityConfig;
import top.bcw2.slotsync.cp.session.SessionService;
import top.bcw2.slotsync.cp.session.SessionTouchFilter;

/// OAuth server 装配：`/oauth2/*` 四个框架端点 + 确认页 + 动态注册端点 + 相关 bean。
///
/// 链顺序见 {@link SecurityConfig}（本类的链为 order 0）：本链只匹配 SAS 端点、
/// `GET /oauth2/consent` 与 `POST /oauth2/register`，认证策略沿用表单登录（未登录 → `/login`）。
/// 数据面 `/dp/**` 的 bearer 校验与 cid scope 在 `SecurityConfig` 的链 1。
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({OAuthProperties.class, RateLimitProperties.class, CpRateLimitProperties.class,
        QuotaProperties.class,
        CorsProperties.class, ClientRegistrationProperties.class})
public class OAuthServerConfiguration {

    /// yaml 静态 client 与动态注册 client（`oauth_client` 表）合成一个视图：
    /// SAS 各处只依赖一个 `RegisteredClientRepository`，动态注册出来的 client 必须
    /// 和配置里的 client 一样能被认证、能进确认页。查找顺序静态优先，见
    /// {@link CompositeRegisteredClientRepository}。
    @Bean
    RegisteredClientRepository registeredClientRepository(OAuthProperties properties,
            DynamicClientRepository dynamicClients) {
        List<RegisteredClient> clients = properties.getClients().stream()
                .map(client -> toRegisteredClient(client, properties))
                .toList();
        Set<String> ids = new HashSet<>();
        for (RegisteredClient client : clients) {
            if (!ids.add(client.getClientId())) {
                throw new IllegalStateException("duplicate slotsync.oauth.clients client-id: " + client.getClientId());
            }
        }
        return new CompositeRegisteredClientRepository(
                new InMemoryRegisteredClientRepository(clients.toArray(RegisteredClient[]::new)), dynamicClients);
    }

    /// access token 存哈希、refresh token 轮换（{@link RotatingJdbcOAuth2AuthorizationService}），
    /// 表结构沿用 SAS 官方 DDL。
    ///
    /// 外面再包一层 {@link LabelRecordingOAuth2AuthorizationService}：token 端点发 token 时
    /// 顺手冻结请求里的设备标识（`label`，见 `cp/token/TokenRepository` 的读侧）。
    ///
    /// `@DependsOn("cpFlyway")`：SAS 的 JDBC 实现**在构造时**读一次表结构并缓存列类型
    /// （决定参数按 String 还是 BLOB 绑定），所以控制面库必须先跑完迁移再建这个 bean，
    /// 否则框架可能按迁移前的列类型绑定参数。迁移改过 token 列的类型，这条依赖是必须的。
    @Bean
    @DependsOn("cpFlyway")
    OAuth2AuthorizationService authorizationService(@Qualifier("cpDataSource") DataSource cpDataSource,
            RegisteredClientRepository registeredClientRepository, TokenLabelRecorder tokenLabels) {
        return new LabelRecordingOAuth2AuthorizationService(
                new RotatingJdbcOAuth2AuthorizationService(new JdbcTemplate(cpDataSource),
                        registeredClientRepository),
                tokenLabels);
    }

    @Bean
    @DependsOn("cpFlyway")
    OAuth2AuthorizationConsentService authorizationConsentService(@Qualifier("cpDataSource") DataSource cpDataSource,
            RegisteredClientRepository registeredClientRepository) {
        return new JdbcOAuth2AuthorizationConsentService(new JdbcTemplate(cpDataSource), registeredClientRepository);
    }

    /// opaque token：access/refresh 仍由前两个 generator 产出；第三个 {@link JwtGenerator}
    /// 只负责 OIDC 的 id_token（JWT），因为 access token 格式是 {@link OAuth2TokenFormat#REFERENCE}，
    /// JwtGenerator 对非自包含 access token 会返回 null，不影响现有 opaque 行为。
    @Bean
    OAuth2TokenGenerator<?> tokenGenerator(JwtEncoder jwtEncoder) {
        return new DelegatingOAuth2TokenGenerator(new OAuth2AccessTokenGenerator(),
                new PublicClientRefreshTokenGenerator(), new JwtGenerator(jwtEncoder));
    }

    /// OIDC id_token 的 RS256 签名密钥（同时通过 `/oauth2/jwks` 暴露公钥）。
    ///
    /// 进程内随机生成：重启后私钥与 `kid` 都会变化，id_token 随之失效，客户端需重新拉取 JWKS。
    /// 单实例部署下这不影响授权码/refresh token（它们不依赖该密钥）。
    @Bean
    JWKSource<SecurityContext> jwkSource() {
        RSAKey rsaKey = generateRsaKey();
        JWKSet jwkSet = new JWKSet(rsaKey);
        return (jwkSelector, securityContext) -> jwkSelector.select(jwkSet);
    }

    @Bean
    JwtEncoder jwtEncoder(JWKSource<SecurityContext> jwkSource) {
        return new NimbusJwtEncoder(jwkSource);
    }

    @Bean
    OpaqueTokenIntrospector opaqueTokenIntrospector(OAuth2AuthorizationService authorizationService,
            TokenUsageRecorder tokenUsageRecorder) {
        return new HashedTokenIntrospector(authorizationService, tokenUsageRecorder);
    }

    /// `/dp/**` 的 cid scope 校验（数据面链用）。
    @Bean
    CidScopeAuthorizationManager cidScopeAuthorizationManager() {
        return new CidScopeAuthorizationManager();
    }

    /// 注册端点的来源 IP 限额（`slotsync.oauth.registration.max-per-hour-per-ip`）。
    @Bean
    RegistrationRateLimiter registrationRateLimiter(ClientRegistrationProperties properties) {
        return new RegistrationRateLimiter(properties.getMaxPerHourPerIp());
    }

    @Bean
    AuthorizationServerSettings authorizationServerSettings(OAuthProperties properties) {
        AuthorizationServerSettings.Builder builder = AuthorizationServerSettings.builder();
        if (properties.getIssuer() != null && !properties.getIssuer().isBlank()) {
            builder.issuer(properties.getIssuer().trim());
        }
        return builder.build();
    }

    @Bean
    CorsConfigurationSource corsConfigurationSource() {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();

        // 数据面（SDK）与授权服务器的跨源 fetch
        // 必须显式暴露增量读（/checkpoint、/patch）、版本元信息与 429 限流头：
        // 否则浏览器在跨域场景下会隐藏 X-Version / X-Encoding / X-Value-Version 等响应头，
        // 导致 SDK 把增量读版本解析成 0:0，订阅回调静默失效（issue #89）。
        CorsConfiguration open = new CorsConfiguration();
        open.setAllowedOrigins(List.of("*"));
        open.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        open.setAllowedHeaders(List.of("Authorization", "Content-Type", "Accept", "If-None-Match", "If-Match",
                "X-SlotSync-Owner"));
        open.setExposedHeaders(List.of(
                "ETag",
                "Location",
                "Retry-After",
                "Digest",
                "X-Version",
                "X-Incarnation",
                "X-Encoding",
                "X-Base-Version",
                "X-Value-Version",
                "X-Slot-SHA256",
                "X-Actor"));
        open.setAllowCredentials(false);
        open.setMaxAge(3600L);
        source.registerCorsConfiguration("/dp/**", open);
        source.registerCorsConfiguration("/oauth2/**", open);

        return source;
    }

    /// 授权服务器链（order 0）。默认行为之外的三处定制：
    /// - 确认页换成本项目的 `/oauth2/consent`（按 cid 勾选）；
    /// - scope 校验换成 cid 形态（{@link CidScopeValidator}），仍保留官方 redirect_uri 校验；
    /// - 补 public client 的 refresh/revoke 客户端认证（{@link PublicClientIdAuthenticationConverter}），
    ///   并限制吊销的 `token_type_hint` 取值。
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    SecurityFilterChain authorizationServerSecurityFilterChain(HttpSecurity http,
            RegisteredClientRepository registeredClientRepository,
            OAuth2AuthorizationService authorizationService,
            OAuth2AuthorizationConsentService authorizationConsentService,
            OAuth2TokenGenerator<?> tokenGenerator,
            AuthorizationServerSettings authorizationServerSettings,
            ClientRegistrationProperties registration,
            CorsConfigurationSource corsConfigurationSource,
            SessionService sessions,
            DeviceAuthorizationService deviceAuthorizations,
            DeviceAuthorizationRepository deviceAuthorizationRepository) throws Exception {
        OAuth2AuthorizationServerConfigurer configurer = new OAuth2AuthorizationServerConfigurer();
        RequestMatcher endpoints = configurer.getEndpointsMatcher();
        RequestMatcher consentPage = PathPatternRequestMatcher.withDefaults().matcher("/oauth2/consent");
        // RFC 7591 注册端点由本项目自己实现（见 ClientRegistrationController），不在 SAS 的
        // endpointsMatcher 里，单独并入本链的匹配范围。
        RequestMatcher registrationEndpoint = PathPatternRequestMatcher.withDefaults()
                .matcher(HttpMethod.POST, ClientRegistrationController.ENDPOINT);
        RequestMatcher deviceAuthorizationEndpoint = PathPatternRequestMatcher.withDefaults()
                .matcher(HttpMethod.POST, DeviceGrant.DEVICE_AUTHORIZATION_ENDPOINT);
        http.securityMatcher(new OrRequestMatcher(endpoints, consentPage, registrationEndpoint,
                deviceAuthorizationEndpoint))
                .with(configurer, server -> server
                        .registeredClientRepository(registeredClientRepository)
                        .authorizationService(authorizationService)
                        .authorizationConsentService(authorizationConsentService)
                        .authorizationServerSettings(authorizationServerSettings)
                        .tokenGenerator(tokenGenerator)
                        .authorizationEndpoint(endpoint -> endpoint
                                .consentPage("/oauth2/consent")
                                .authorizationCodeRequestAuthenticationValidator(CidScopeValidator.INSTANCE))
                        .tokenEndpoint(token -> token
                                .accessTokenRequestConverter(new DeviceGrantAuthenticationConverter())
                                .authenticationProvider(new DeviceGrantAuthenticationProvider(
                                        deviceAuthorizations, deviceAuthorizationRepository,
                                        authorizationService, tokenGenerator)))
                        .tokenRevocationEndpoint(revocation -> revocation
                                .revocationRequestConverter(new RevocationHintConverter())
                                .revocationRequestConverter(new PublicClientRevocationAuthenticationConverter())
                                .authenticationProvider(
                                        new PublicClientRevocationAuthenticationProvider(authorizationService)))
                        .clientAuthentication(clientAuthentication -> clientAuthentication
                                .authenticationConverter(new PublicClientIdAuthenticationConverter())
                                .authenticationProvider(
                                        new PublicClientIdAuthenticationProvider(registeredClientRepository)))
                        // OIDC：披露 discovery（/.well-known/openid-configuration）、userinfo 与 end_session 端点。
                        // 元数据按项目实际能力收敛，见 OidcProviderMetadata；动态注册启用时再追加
                        // registration_endpoint（见 RegistrationMetadata）。
                        .oidc(oidc -> oidc.providerConfigurationEndpoint(endpoint -> endpoint
                                .providerConfigurationCustomizer(OidcProviderMetadata.INSTANCE
                                        .andThen(RegistrationMetadata.openid(registration.isEnabled()))
                                        .andThen(DeviceMetadata.openid()))))
                        // 授权服务器的 /.well-known/oauth-authorization-server 同样披露注册端点。
                        .authorizationServerMetadataEndpoint(metadata -> metadata
                                .authorizationServerMetadataCustomizer(
                                        RegistrationMetadata.authorizationServer(registration.isEnabled())
                                                .andThen(DeviceMetadata.authorizationServer()))))
                .authorizeHttpRequests(authorization -> authorization
                        // RFC 7009：public client 只凭 token 吊销，请求不带客户端认证。
                        .requestMatchers(PathPatternRequestMatcher.withDefaults()
                                .matcher(HttpMethod.POST, "/oauth2/revoke"))
                        .permitAll()
                        // RFC 7591 open registration：注册请求本身不带任何凭据。
                        .requestMatchers(registrationEndpoint)
                        .permitAll()
                        // RFC 8628：设备只凭 client_id 发起；批准在控制面要求用户会话。
                        .requestMatchers(deviceAuthorizationEndpoint)
                        .permitAll()
                        .anyRequest().authenticated())
                .cors(cors -> cors.configurationSource(corsConfigurationSource))
                // CSRF 令牌来源显式钉住：请求头 X-CSRF-TOKEN 优先，其次表单参数 _csrf
                // （WebUI 的 XHR 走请求头，服务端直出页面走表单参数）。
                .csrf(csrf -> csrf.ignoringRequestMatchers(csrfExemptEndpoints())
                        .csrfTokenRequestHandler(CsrfTokens.requestHandler())
                        // 多实例：令牌放 Cookie 而不是实例本地 HttpSession，确认页在任一实例都能通过校验。
                        .csrfTokenRepository(CsrfTokens.cookieTokenRepository()))
                .addFilterAfter(new SessionTouchFilter(sessions), SecurityContextHolderFilter.class)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                .exceptionHandling(exceptions -> exceptions
                        // 浏览器导航：跳 WebUI 登录页，并带上 continue（原授权请求）。
                        .defaultAuthenticationEntryPointFor(new LoginPageEntryPoint("/login"),
                                new MediaTypeRequestMatcher(MediaType.TEXT_HTML))
                        // XHR：401 + JSON，WebUI 据此回到登录视图。
                        .defaultAuthenticationEntryPointFor(new JsonUnauthorizedEntryPoint(),
                                new MediaTypeRequestMatcher(MediaType.APPLICATION_JSON)));
        return http.build();
    }

    /// 免 CSRF 校验的端点：凭据放在请求体/请求头，浏览器不会自动附带，CSRF 对它们没有意义
    /// （token/revoke/introspect 用 client 凭据，userinfo 用 Bearer，logout 用 id_token_hint，
    /// register 是 RFC 7591 的 JSON 请求体、客户端没有浏览器会话）。
    ///
    /// 确认页 `POST /oauth2/consent` 与授权端点 `POST /oauth2/authorize` **不在此列**：
    /// 它们由浏览器表单提交，必须带 CSRF 令牌，否则第三方页面可以诱导用户授权/创建 cid。
    private static RequestMatcher csrfExemptEndpoints() {
        return new OrRequestMatcher(
                PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/oauth2/token"),
                PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/oauth2/revoke"),
                PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/oauth2/introspect"),
                PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/userinfo"),
                PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/connect/logout"),
                PathPatternRequestMatcher.withDefaults()
                        .matcher(HttpMethod.POST, ClientRegistrationController.ENDPOINT),
                PathPatternRequestMatcher.withDefaults()
                        .matcher(HttpMethod.POST, DeviceGrant.DEVICE_AUTHORIZATION_ENDPOINT));
    }

    private static RSAKey generateRsaKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair keyPair = generator.generateKeyPair();
            return new RSAKey.Builder((RSAPublicKey) keyPair.getPublic())
                    .privateKey((RSAPrivateKey) keyPair.getPrivate())
                    .keyID(UUID.randomUUID().toString())
                    .build();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("当前 JVM 不支持 RSA，无法生成 OIDC 签名密钥", ex);
        }
    }

    private static RegisteredClient toRegisteredClient(OAuthProperties.Client client, OAuthProperties properties) {
        if (client.getClientId() == null || client.getClientId().isBlank()) {
            throw new IllegalStateException("slotsync.oauth.clients[].client-id must not be blank");
        }
        if (client.getRedirectUris() == null || client.getRedirectUris().isEmpty()) {
            throw new IllegalStateException(
                    "slotsync.oauth.clients " + client.getClientId() + " must declare redirect-uris");
        }
        RegisteredClient.Builder builder = RegisteredClient.withId(client.getClientId())
                .clientId(client.getClientId())
                .clientName(client.getClientName() == null || client.getClientName().isBlank()
                        ? client.getClientId() : client.getClientName())
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                .authorizationGrantType(DeviceGrant.GRANT_TYPE)
                .clientSettings(clientSettings(client))
                .tokenSettings(OAuthClientDefaults.tokenSettings(properties));
        client.getRedirectUris().forEach(builder::redirectUri);
        return builder.build();
    }

    /// yaml 静态 client 的 ClientSettings：PKCE / 确认页开关，外加可选的 scope 模板。
    ///
    /// 模板在这里就解析一次：配置写错（非法模板）在启动期失败，而不是等到用户点授权。
    private static ClientSettings clientSettings(OAuthProperties.Client client) {
        ClientSettings.Builder settings = ClientSettings.builder()
                .requireProofKey(client.isRequireProofKey())
                .requireAuthorizationConsent(client.isRequireConsent());
        if (client.getScopeTemplates() != null && !client.getScopeTemplates().isEmpty()) {
            settings.setting(ScopeTemplate.SETTING_KEY,
                    ScopeTemplate.parse(String.join(" ", client.getScopeTemplates())).asString());
        }
        return settings.build();
    }
}
