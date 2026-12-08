package top.bcw2.slotsync.config;

import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.ObjectMapper;
import top.bcw2.slotsync.common.ApiError;
import top.bcw2.slotsync.oauth.CidScopeAuthorizationManager;
import top.bcw2.slotsync.oauth.OAuthErrorWriter;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.introspection.OpaqueTokenIntrospector;
import org.springframework.security.web.SecurityFilterChain;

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
/// 数据面与协议端点共用 SAS 的 `OAuth2AuthorizationService`（MySQL 控制面库，access token 存哈希），
/// 资源服务器用 {@link OpaqueTokenIntrospector} 反查，cid 级权限由
/// {@link CidScopeAuthorizationManager} 判定；不足 → 403 `insufficient_scope`。
@Configuration
public class SecurityConfig {

    /// 链 1：数据面 `/dp/**`，opaque bearer token，无状态（不建会话）。
    /// - 无 token / token 无效或已吊销 → 401 + `invalid_token`（RFC 6750 带 WWW-Authenticate）；
    /// - token 缺少目标 cid 的 `client:{cid}:read|write` → 403 + `insufficient_scope`；
    /// - CORS 走全局 `CorsConfigurationSource`（SDK ↔ 网关跨域由 Spring Security 处理）。
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 1)
    SecurityFilterChain dpSecurityFilterChain(HttpSecurity http, ObjectMapper objectMapper,
            OpaqueTokenIntrospector opaqueTokenIntrospector,
            CidScopeAuthorizationManager cidScopeAuthorizationManager) throws Exception {
        http.securityMatcher("/dp/**")
            .cors(Customizer.withDefaults())
            .authorizeHttpRequests(a -> a.anyRequest().access(cidScopeAuthorizationManager))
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
    /// cp 仅 JSON，不给浏览器重定向）。CSRF：SameSite=Lax + 仅 JSON + GET 幂等，
    /// 显式 token 后置，先 disable 显式校验。登录端点（POST /cp/v1/account/*）归 W2。
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 2)
    SecurityFilterChain cpSecurityFilterChain(HttpSecurity http, ObjectMapper objectMapper) throws Exception {
        http.securityMatcher("/cp/**")
            .authorizeHttpRequests(a -> a.anyRequest().authenticated())
            .csrf(c -> c.disable())
            .exceptionHandling(e -> e.authenticationEntryPoint((request, response, ex) ->
                    writeError(response, objectMapper, HttpServletResponse.SC_UNAUTHORIZED,
                            "unauthorized", "session required")));
        return http.build();
    }

    /// 链 3：其余（静态资源/actuator/登录页）放行 + formLogin（D7「静态/actuator 放行」）。
    /// formLogin 提供 /login，承接 SAS 链重定向过来的浏览器请求（p1 内存会话，yaml spring.security.user）。
    /// 业务路径（/dp、/cp、/oauth2）已全部被前面几链吃掉，本链 permitAll 不产生越权面。
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 3)
    SecurityFilterChain defaultSecurityFilterChain(HttpSecurity http) throws Exception {
        http.authorizeHttpRequests(a -> a.anyRequest().permitAll())
            .formLogin(Customizer.withDefaults());
        return http.build();
    }

    private static void writeError(HttpServletResponse response, ObjectMapper objectMapper,
            int status, String error, String message) throws java.io.IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(), new ApiError(error, message));
    }
}