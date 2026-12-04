package top.bcw2.slotsync.security;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.util.matcher.MediaTypeRequestMatcher;

/**
 * 双链形态照抄官方 getting-started「Defining Required Components」样例（组件 bean 由 Boot 自动配置提供）：
 * https://docs.spring.io/spring-security/reference/servlet/oauth2/authorization-server/getting-started.html
 *
 * <p>为什么必须显式写 SAS 链（第 0 步实测查证点）：Boot 的 SAS 安全链自动配置
 * {@code OAuth2AuthorizationServerWebSecurityConfiguration} 标注
 * {@code @ConditionalOnDefaultServletWebSecurity} —— 容器中存在任何自定义
 * {@link SecurityFilterChain} bean 时整条自动配置链退避，SAS 协议端点
 * （authorize/token/jwks/discovery）不再被任何过滤器服务（未登录 302 → /login，登录后 404）。
 * 退避的只是安全链；yaml client 配置对应的 bean 级自动配置
 * （RegisteredClientRepository/JWKSource/AuthorizationServerSettings）不受影响。
 * 源码：https://github.com/spring-projects/spring-boot/blob/main/module/spring-boot-security-oauth2-authorization-server/src/main/java/org/springframework/boot/security/oauth2/server/authorization/autoconfigure/servlet/OAuth2AuthorizationServerWebSecurityConfiguration.java
 * 条件实现：https://github.com/spring-projects/spring-boot/blob/main/module/spring-boot-security/src/main/java/org/springframework/boot/security/autoconfigure/web/servlet/DefaultServletWebSecurityCondition.java
 *
 * <p>多链按 {@code @Order} 顺序取第一条 matcher 命中的链（FilterChainProxy），
 * 故 SAS 链必须排最前，兜底链垫底。此结构是四条链
 * （/oauth2 → /dp → /cp → 静态/actuator，工作区 AGENTS.md §4.1 D7）的雏形，
 * 后续 dp/cp 链按 order 插入中间。
 */
@Configuration
public class SecurityConfig {

    /**
     * SAS 协议链：只匹配 SAS 自己的端点，装全套协议过滤器（PKCE 校验、client 认证、jwks 等）。
     * 端点清单与语义见 backend/docs/api-reference/oauth.md。
     */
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

    /**
     * 业务兜底链：接住所有未被 SAS 链匹配的请求；formLogin 提供 /login，
     * 承接 SAS 链重定向过来的浏览器请求（p1 内存会话，yaml spring.security.user）。
     */
    @Bean
    @Order(Ordered.HIGHEST_PRECEDENCE + 1)
    SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http.authorizeHttpRequests(a -> a
                // 健康检查供反代/CI/脚本使用，不要求登录（第 0 步断言 ①）
                .requestMatchers("/actuator/health").permitAll()
                .anyRequest().authenticated())
            .formLogin(Customizer.withDefaults());
        return http.build();
    }
}