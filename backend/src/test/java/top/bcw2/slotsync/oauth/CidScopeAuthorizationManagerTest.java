package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

class CidScopeAuthorizationManagerTest {

    private final CidScopeAuthorizationManager manager = new CidScopeAuthorizationManager();

    private static AuthorizationDecision decide(CidScopeAuthorizationManager manager, String method, String path,
            String... scopes) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        Authentication authentication = new TestingAuthenticationToken("alice@example.com", null,
                List.of(scopes).stream().map(scope -> new SimpleGrantedAuthority("SCOPE_" + scope)).toList());
        Supplier<Authentication> supplier = () -> authentication;
        return manager.authorize(supplier, new RequestAuthorizationContext(request));
    }

    @Test
    void readScopeAllowsGetOnly() {
        assertThat(decide(this.manager, "GET", "/dp/v1/clients/alice/slots/demo", "client:alice:read").isGranted())
                .isTrue();
        assertThat(decide(this.manager, "PUT", "/dp/v1/clients/alice/slots/demo", "client:alice:read").isGranted())
                .isFalse();
    }

    @Test
    void writeScopeAllowsReadAndWrite() {
        assertThat(decide(this.manager, "GET", "/dp/v1/clients/alice/slots/demo", "client:alice:write").isGranted())
                .isTrue();
        assertThat(decide(this.manager, "PUT", "/dp/v1/clients/alice/slots/demo", "client:alice:write").isGranted())
                .isTrue();
        assertThat(decide(this.manager, "DELETE", "/dp/v1/clients/alice/slots/demo", "client:alice:write").isGranted())
                .isTrue();
    }

    @Test
    void cidIsolation() {
        assertThat(decide(this.manager, "GET", "/dp/v1/clients/bob/slots/demo", "client:alice:read").isGranted())
                .isFalse();
    }

    @Test
    void cidLevelPathIsCovered() {
        assertThat(decide(this.manager, "GET", "/dp/v1/clients/alice", "client:alice:read").isGranted()).isTrue();
        assertThat(decide(this.manager, "PUT", "/dp/v1/clients/alice", "client:alice:read").isGranted()).isFalse();
    }

    @Test
    void malformedCidIsDeniedInsteadOfFallingThroughToANonCidRoute() {
        // cid 形态非法时必须拒绝：放行等于跳过 scope 判定（fail-open）。
        assertThat(decide(this.manager, "GET", "/dp/v1/clients/client:alice:read/slots/demo", "client:alice:read")
                .isGranted()).isFalse();
        assertThat(decide(this.manager, "PUT", "/dp/v1/clients/a b/slots/demo", "client:a b:write").isGranted())
                .isFalse();
        assertThat(decide(this.manager, "GET", "/dp/v1/clients/bad!cid", "client:bad!cid:read").isGranted()).isFalse();
    }

    @Test
    void nonCidRouteIsAllowedWithAnyValidToken() {
        assertThat(decide(this.manager, "GET", "/dp/v1/me", "client:alice:read").isGranted()).isTrue();
    }
}