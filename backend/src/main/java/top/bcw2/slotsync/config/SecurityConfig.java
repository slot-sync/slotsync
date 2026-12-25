package top.bcw2.slotsync.config;

import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.ObjectMapper;
import top.bcw2.slotsync.common.ApiError;
import top.bcw2.slotsync.cp.account.UserRepository;
import top.bcw2.slotsync.cp.security.AuthAttemptFilter;
import top.bcw2.slotsync.cp.security.AuthHardeningProperties;
import top.bcw2.slotsync.cp.security.EmailVerificationGate;
import top.bcw2.slotsync.cp.security.IpAttemptLimiter;
import top.bcw2.slotsync.cp.security.PasskeyProperties;
import top.bcw2.slotsync.oauth.CidScopeAuthorizationManager;
import top.bcw2.slotsync.oauth.CsrfTokens;
import top.bcw2.slotsync.oauth.OAuthErrorWriter;
import top.bcw2.slotsync.oauth.QuotaFilter;
import top.bcw2.slotsync.oauth.RateLimitFilter;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.server.resource.introspection.OpaqueTokenIntrospector;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.beans.factory.annotation.Qualifier;

import top.bcw2.slotsync.cp.session.SessionService;
import top.bcw2.slotsync.cp.session.SessionTouchFilter;
import top.bcw2.slotsync.cp.session.SessionTrackingSuccessHandler;

/// 安全链顺序固定（`@Order` 写死，改动需四流会签）：
/// **/oauth2 → /dp（bearer + CORS）→ /cp（session，无 CORS）→ 静态/actuator 放行**。
/// 多链按 order 取第一条 matcher 命中的链（FilterChainProxy），命中即止。
///
/// 第 0 条（`/oauth2/*` + `GET /oauth2/consent`，order 0）由
/// {@link top.bcw2.slotsync.oauth.OAuthServerConfiguration} 装配——为什么必须显式写：
/// Boot 的 SAS 安全链自动配置 `OAuth2AuthorizationServerWebSecurityConfiguration` 标注
/// `@ConditionalOnDefaultServletWebSecurity`，容器中存在任何自定义 [SecurityFilterChain]
/// bean 时整条自动配置退避，SAS 协议端点不再被任何过滤器服务（未登录 302 → /login，登录后 404）。
/// 退避的只是安全链；yaml client 配置对应的 bean 级自动配置不受影响。
///
/// 数据面与协议端点共用 SAS 的 `OAuth2AuthorizationService`（MySQL 控制面库，access token 存哈希，
/// refresh token 轮换），资源服务器用 {@link OpaqueTokenIntrospector} 反查，cid 级权限由
/// {@link CidScopeAuthorizationManager} 判定；不足 → 403 `insufficient_scope`。
///
/// p2 的两道闸门挂在链内、授权之前：按 IP 的认证尝试上限（{@link AuthAttemptFilter}）和
/// 待验证账号的资源闸门（{@link EmailVerificationGate}）。它们不是 `@Component`——
/// 一旦成为容器里的 `Filter` bean，Boot 会把它们自动注册到整条 servlet 链上，
/// 跑到 SecurityContext 建立之前，等于失效。
@Configuration
@EnableConfigurationProperties({AuthHardeningProperties.class, PasskeyProperties.class})
public class SecurityConfig {

    /// 链 1：数据面 `/dp/**`，opaque bearer token，无状态（不建会话）。
    /// - 无 token / token 无效或已吊销 → 401 + `invalid_token`（RFC 6750 带 WWW-Authenticate）；
    /// - token 缺少目标 cid 的 `client:{cid}:read|write` → 403 + `insufficient_scope`；
    /// - token 所属账号仍待邮箱验证 → 403 + `email_verification_required`
    ///   （待验证账号拿得到 token，但不能读资源）；
    /// - CORS 走全局 `CorsConfigurationSource`（SDK ↔ 网关跨域由 Spring Security 处理）。
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 1)
    SecurityFilterChain dpSecurityFilterChain(HttpSecurity http, ObjectMapper objectMapper,
            OpaqueTokenIntrospector opaqueTokenIntrospector,
            CidScopeAuthorizationManager cidScopeAuthorizationManager,
            RateLimitFilter rateLimitFilter,
            QuotaFilter quotaFilter,
            UserRepository userRepository,
            AuthHardeningProperties hardening) throws Exception {
        http.securityMatcher("/dp/**")
            .cors(Customizer.withDefaults())
            .authorizeHttpRequests(a -> a.anyRequest().access(cidScopeAuthorizationManager))
            // 限流/配额必须挂在链内：链外的 servlet filter 拿不到已认证的 SecurityContext。
            // 放在授权之后，未认证(401)/scope 不足(403)的请求不消耗用户预算。
            .addFilterBefore(new EmailVerificationGate(userRepository, hardening, objectMapper),
                    AuthorizationFilter.class)
            .addFilterAfter(rateLimitFilter, AuthorizationFilter.class)
            .addFilterAfter(quotaFilter, RateLimitFilter.class)
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            // bearer 无 cookie，无 CSRF 面（CSRF 口径只针对 cp）
            .csrf(c -> c.disable())
            .oauth2ResourceServer(resourceServer -> resourceServer
                    .opaqueToken(opaque -> opaque.introspector(opaqueTokenIntrospector))
                    .authenticationEntryPoint((request, response, ex) ->
                            OAuthErrorWriter.writeBearer(response, objectMapper, HttpServletResponse.SC_UNAUTHORIZED,
                                    "invalid_token", "missing or invalid bearer token"))
                    .accessDeniedHandler((request, response, ex) ->
                            OAuthErrorWriter.writeBearer(response, objectMapper, HttpServletResponse.SC_FORBIDDEN,
                                    "insufficient_scope", "token lacks the required client scope")));
        return http.build();
    }

    /// 链 2：控制面 `/cp/**`，session 认证，仅同源 WebUI，不开 CORS。
    /// 无会话 → 401 + 统一错误体 `unauthorized`（control-plane-v1.md §5；
    /// cp 仅 JSON，不给浏览器重定向）。
    ///
    /// 匿名入口就是注册、登录（密码 / passkey）、邮箱验证与自助恢复这几条；
    /// 管理端 `/cp/v1/management/**` 也放行到这里，由 operator 令牌在 controller 里自证。
    /// CSRF：SameSite=Lax + 仅 JSON + GET 幂等；显式 token 后置，先 disable 显式校验。
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 2)
    SecurityFilterChain cpSecurityFilterChain(HttpSecurity http, ObjectMapper objectMapper,
            SessionService sessions, @Qualifier("cpRateLimitFilter") RateLimitFilter cpRateLimitFilter,
            IpAttemptLimiter ipAttemptLimiter,
            AuthHardeningProperties hardening, UserRepository userRepository) throws Exception {
        http.securityMatcher("/cp/**")
            .authorizeHttpRequests(a -> a
                    .requestMatchers(PathPatternRequestMatcher.withDefaults()
                            .matcher(HttpMethod.POST, "/cp/v1/account/register"))
                    .permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults()
                            .matcher(HttpMethod.POST, "/cp/v1/account/login"))
                    .permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults()
                            .matcher(HttpMethod.POST, "/cp/v1/account/passkey/login/options"),
                            PathPatternRequestMatcher.withDefaults()
                                    .matcher(HttpMethod.POST, "/cp/v1/account/passkey/login/finish"))
                    .permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults()
                            .matcher(HttpMethod.POST, "/cp/v1/account/verify-email"),
                            PathPatternRequestMatcher.withDefaults()
                                    .matcher(HttpMethod.POST, "/cp/v1/account/verify-email/resend"),
                            PathPatternRequestMatcher.withDefaults()
                                    .matcher(HttpMethod.POST, "/cp/v1/account/password-reset"),
                            PathPatternRequestMatcher.withDefaults()
                                    .matcher(HttpMethod.POST, "/cp/v1/account/password-reset/confirm"))
                    .permitAll()
                    .requestMatchers(PathPatternRequestMatcher.withDefaults()
                            .matcher("/cp/v1/management/**"))
                    .permitAll()
                    // 实例管理：每次请求实时查库判定管理员，降级/删除立即生效（不信会话里的旧角色）。
                    .requestMatchers(PathPatternRequestMatcher.withDefaults()
                            .matcher("/cp/v1/admin/**"))
                    .access(adminOnly(userRepository))
                    .anyRequest().authenticated())
            .addFilterAfter(new SessionTouchFilter(sessions), SecurityContextHolderFilter.class)
            // 控制面独立的 user 维度预算，与数据面桶互不相干（issue #48）。
            .addFilterAfter(cpRateLimitFilter, AuthorizationFilter.class)
            // 认证尝试上限（IP）与待验证闸门：都在授权之前，拿到的是已认证的 SecurityContext。
            .addFilterBefore(new AuthAttemptFilter(ipAttemptLimiter, hardening, objectMapper),
                    AuthorizationFilter.class)
            .addFilterBefore(new EmailVerificationGate(userRepository, hardening, objectMapper),
                    AuthorizationFilter.class)
            .csrf(c -> c.disable())
            .exceptionHandling(e -> e.authenticationEntryPoint((request, response, ex) ->
                    writeError(response, objectMapper, HttpServletResponse.SC_UNAUTHORIZED,
                            "unauthorized", "session required"))
                    .accessDeniedHandler((request, response, ex) ->
                            writeError(response, objectMapper, HttpServletResponse.SC_FORBIDDEN,
                                    "forbidden", "admin role required")));
        return http.build();
    }

    /// 链 3：其余（静态资源/actuator/登录页）放行 + formLogin（D7「静态/actuator 放行」）。
    /// formLogin 承接 SAS 链重定向过来的浏览器请求；认证来源是
    /// {@link top.bcw2.slotsync.cp.account.AccountUserDetailsService}（邮箱密码，principal=user_id）。
    /// 业务路径（/dp、/cp、/oauth2）已全部被前面几链吃掉，本链 permitAll 不产生越权面。
    ///
    /// `loginPage("/login")`：登录页由 WebUI 自己出（前端 SPA；没有前端产物时是服务端直出的
    /// 兜底表单），不用框架默认生成的那张页面。formLogin 的处理地址仍是 POST /login。
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 3)
    SecurityFilterChain defaultSecurityFilterChain(HttpSecurity http, SessionService sessions) throws Exception {
        http.authorizeHttpRequests(a -> a.anyRequest().permitAll())
            // CSRF 令牌来源与 SAS 链一致：请求头 X-CSRF-TOKEN 优先，其次表单参数 _csrf。
            .csrf(csrf -> csrf.csrfTokenRequestHandler(CsrfTokens.requestHandler())
                    .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse()))
            .formLogin(form -> form
                    .loginPage("/login")
                    .successHandler(new SessionTrackingSuccessHandler(sessions)));
        return http.build();
    }

    /// 账号密码哈希：bcrypt（control-plane-v1.md §2）。
    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    /// `/cp/v1/admin/**` 的授权：principal 是 user_id，角色以控制面库当前值为准。
    private static AuthorizationManager<RequestAuthorizationContext> adminOnly(UserRepository users) {
        return (authentication, context) -> {
            var auth = authentication.get();
            boolean admin = auth != null && auth.isAuthenticated()
                    && !(auth instanceof AnonymousAuthenticationToken)
                    && users.isAdmin(auth.getName());
            return new AuthorizationDecision(admin);
        };
    }

    private static void writeError(HttpServletResponse response, ObjectMapper objectMapper,
            int status, String error, String message) throws java.io.IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(), new ApiError(error, message));
    }
}
