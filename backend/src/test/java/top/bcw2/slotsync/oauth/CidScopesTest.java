package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

class CidScopesTest {

    @Test
    void buildsCanonicalScopeValues() {
        assertThat(CidScopes.read("alice")).isEqualTo("client:alice:read");
        assertThat(CidScopes.write("alice")).isEqualTo("client:alice:write");
        assertThat(CidScopes.both("alice")).containsExactly("client:alice:read", "client:alice:write");
    }

    @Test
    void rejectsInvalidCid() {
        assertThat(CidScopes.isCid("alice")).isTrue();
        assertThat(CidScopes.isCid("a.b_c-d")).isTrue();
        assertThat(CidScopes.isCid("a:b")).isFalse();
        assertThat(CidScopes.isCid("")).isFalse();
        assertThat(CidScopes.isCid(null)).isFalse();
        assertThatThrownBy(() -> CidScopes.read("bad cid")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void parsesScopeValues() {
        assertThat(CidScopes.parse("client:alice:read")).contains(new CidScopes.Parsed("alice", false));
        assertThat(CidScopes.parse("client:alice:write")).contains(new CidScopes.Parsed("alice", true));
        assertThat(CidScopes.parse("client:alice:admin")).isEmpty();
        assertThat(CidScopes.parse("openid")).isEmpty();
        assertThat(CidScopes.parse(null)).isEmpty();
    }

    @Test
    void writeImpliesRead() {
        assertThat(CidScopes.grants(Set.of("client:alice:read"), "alice", false)).isTrue();
        assertThat(CidScopes.grants(Set.of("client:alice:read"), "alice", true)).isFalse();
        assertThat(CidScopes.grants(Set.of("client:alice:write"), "alice", false)).isTrue();
        assertThat(CidScopes.grants(Set.of("client:alice:write"), "alice", true)).isTrue();
        // cid 隔离：alice 的权限点不覆盖 bob
        assertThat(CidScopes.grants(Set.of("client:alice:write"), "bob", false)).isFalse();
    }

    @Test
    void groupsByCidPreservingOrder() {
        List<String> requested = List.of("client:alice:read", "client:alice:write", "client:bob:read");
        Map<String, Set<String>> grouped = CidScopes.groupByCid(requested);
        assertThat(grouped).containsOnlyKeys("alice", "bob");
        assertThat(grouped.get("alice")).containsExactly("read", "write");
        assertThat(grouped.get("bob")).containsExactly("read");
        assertThat(CidScopes.cids(requested)).containsExactly("alice", "bob");
    }

    @Test
    void validatesScopeSyntax() {
        assertThat(CidScopes.isValid("client:alice:read")).isTrue();
        assertThat(CidScopes.isValid("client:alice:write")).isTrue();
        assertThat(CidScopes.isValid("client::read")).isFalse();
        assertThat(CidScopes.isValid("client:alice:Read")).isFalse();
        assertThat(CidScopes.isWrite("client:alice:write")).isTrue();
        assertThat(CidScopes.isWrite("client:alice:read")).isFalse();
    }
}