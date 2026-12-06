package top.bcw2.slotsync.config;

import java.io.IOException;

import jakarta.servlet.http.HttpServletResponse;
import tools.jackson.databind.ObjectMapper;
import top.bcw2.slotsync.common.ApiError;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.util.matcher.MediaTypeRequestMatcher;

/// 四条安全链，`@Order` 顺序写死：
/// **/oauth2 → /dp（bearer + CORS）→ /cp（session，无 CORS）→ 静态/actuator 放行**。
/// 顺序是 J1 冲突热点，改动需四流会签。多链按 order 取第一条 matcher 命中的链
/// （FilterChainProxy），命中即止。
///
/// 为什么必须显式写 SAS 链（第 0 步实测查证点）：Boot 的 SAS 安全链自动配置
/// `OAuth2AuthorizationServerWebSecurityConfiguration` 标注
/// `@ConditionalOnDefaultServletWebSecurity` —— 容器中存在任何自定义
/// [SecurityFilterChain] bean 时整条自动配置链退避，SAS 协议端点
/// （authorize/token/jwks/discovery）不再被任何过滤器服务（未登录 302 → /login，登录后 404）。
/// 退避的只是安全链；yaml client 配置对应的 bean 级自动配置
/// （RegisteredClientRepository/JWKSource/AuthorizationServerSettings）不受影响。
/// 双链形态照抄官方 getting-started「Defining Required Components」样例：
///
/// - 文档 https://docs.spring.io/spring-security/reference/servlet/oauth2/authorization-server/getting-started.html
/// - 源码 https://github.com/spring-projects/spring-boot/blob/main/module/spring-boot-security-oauth2-authorization-server/src/main/java/org/springframework/boot/security/oauth2/server/authorization/autoconfigure/servlet/OAuth2AuthorizationServerWebSecurityConfiguration.java
/// - 条件实现 https://github.com/spring-projects/spring-boot/blob/main/module/spring-boot-security/src/main/java/org/springframework/boot/security/autoconfigure/web/servlet/DefaultServletWebSecurityCondition.java
///
/// 2a 阶段 dp/cp 链为空配置（只定认证形态与 401 语义）：dp 的 JWT 校验
/// （oauth2ResourceServer + cid scope）归 W1/W2 业务期填充；cp 的登录端点归 W2。
@Configuration
public class SecurityConfig {

    /// SAS 协议链：只匹配 SAS 自己的端点，装全套协议过滤器（PKCE 校验、client 认证、jwks 等）。
    /// 端点清单与语义见 backend/docs/api-reference/oauth.md。
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE)
    SecurityFilterChain authorizationServerSecurityFilterChain(HttpSecurity http) throws Exception {
        http.oauth2AuthorizationServer((authorizationServer) -> {
            // getEndpointsMatcher() 只有在 configurer 应用后才可用，必须写在 lambda 内（官方样例固定写法）；
            // 不加此限定本链会匹配所有请求，兜底链永远轮不到。
            http.securityMatcher(authorizationServer.getEndpointsMatcher());
            // OIDC 扩展：带来 /.well-known/openid-configuration 发现端点（第 0 步断言 ②）
            authorizationServer.oidc(Customizer.withDefaults());
        });
        // discovery/jwks 已由 configurer 内部设为公开、token 端点走 client 认证；
        // 此处 authenticated() 兜的是 /oauth2/authorize —— 授权码流程要求资源所有者已登录。
        http.authorizeHttpRequests(a -> a.anyRequest().authenticated());
        // 未登录访问 authorize：浏览器（Accept: text/html）302 → /login 走表单登录后续授权（第 0 步断言 ④）；
        // 非 HTML 的 API 客户端不给登录页重定向，返回常规认证错误。
        http.exceptionHandling(e -> e.defaultAuthenticationEntryPointFor(
                new LoginUrlAuthenticationEntryPoint("/login"),
                new MediaTypeRequestMatcher(MediaType.TEXT_HTML)));
        return http.build();
    }

    /// 链 2：数据面 /dp/\*\*，bearer token，无状态（不建会话），无 token → 401 + 统一错误体
    /// `invalid_token`（protocol-v1.md §1）。CORS 归本链（deployment/reverse-proxy.md：
    /// SDK↔网关跨域由 Spring Security 处理），2a 先不开，W1 业务期按登记 origin 配置。
    /// JWT 校验（oauth2ResourceServer）待 W1/W2 填充；2a 只定路由与 401 形态。
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 1)
    SecurityFilterChain dpSecurityFilterChain(HttpSecurity http, ObjectMapper objectMapper) throws Exception {
        http.securityMatcher("/dp/**")
            .authorizeHttpRequests(a -> a.anyRequest().authenticated())
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            // bearer 无 cookie，无 CSRF 面（CSRF 口径只针对 cp）
            .csrf(c -> c.disable())
            .exceptionHandling(e -> e.authenticationEntryPoint((request, response, ex) ->
                    writeError(response, objectMapper, HttpServletResponse.SC_UNAUTHORIZED,
                            "invalid_token", "missing or invalid bearer token")));
        return http.build();
    }

    /// 链 3：控制面 /cp/\*\*，session 认证，仅同源 WebUI，不开 CORS。
    /// 无会话 → 401 + 统一错误体 `unauthorized`（control-plane-v1.md §5；
    /// cp 仅 JSON，不给浏览器重定向）。CSRF：SameSite=Lax + 仅 JSON + GET 幂等，
    /// 显式 token 后置，2a 先 disable 显式校验。登录端点（POST /cp/v1/account/login）归 W2。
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

    /// 链 4：其余（静态资源/actuator/登录页）放行 + formLogin（D7「静态/actuator 放行」）。
    /// formLogin 提供 /login，承接 SAS 链重定向过来的浏览器请求（p1 内存会话，yaml spring.security.user）。
    /// 业务路径（/dp、/cp）已全部被前三链吃掉，本链 permitAll 不产生越权面。
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 3)
    SecurityFilterChain defaultSecurityFilterChain(HttpSecurity http) throws Exception {
        http.authorizeHttpRequests(a -> a.anyRequest().permitAll())
            .formLogin(Customizer.withDefaults());
        return http.build();
    }

    private static void writeError(HttpServletResponse response, ObjectMapper objectMapper,
            int status, String error, String message) throws IOException {
        response.setStatus(status);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        objectMapper.writeValue(response.getWriter(), new ApiError(error, message));
    }
}