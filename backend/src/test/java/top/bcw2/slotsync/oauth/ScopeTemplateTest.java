package top.bcw2.slotsync.oauth;

import org.junit.jupiter.api.Test;

import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// scope 模板：cid 段通配、写蕴含读、非法模板在解析期失败。
class ScopeTemplateTest {

    @Test
    void wildcardTemplateCoversEveryCid() {
        ScopeTemplate template = ScopeTemplate.parse("client:*:read");

        assertThat(template.allows("client:alpha:read")).isTrue();
        assertThat(template.allows("client:beta.slot-1:read")).isTrue();
        // 只声明只读 → 写请求不放行
        assertThat(template.allows("client:alpha:write")).isFalse();
    }

    @Test
    void writeTemplateAlsoGrantsRead() {
        ScopeTemplate template = ScopeTemplate.parse("client:*:write");

        assertThat(template.allows("client:alpha:write")).isTrue();
        assertThat(template.allows("client:alpha:read")).isTrue();
    }

    @Test
    void prefixWildcardOnlyMatchesItsOwnNamespace() {
        ScopeTemplate template = ScopeTemplate.parse("client:team-*:read");

        assertThat(template.allows("client:team-a:read")).isTrue();
        assertThat(template.allows("client:team-:read")).isTrue();
        assertThat(template.allows("client:other:read")).isFalse();
        assertThat(template.allows("client:noteam-a:read")).isFalse();
    }

    @Test
    void concreteTemplateOnlyMatchesItsCid() {
        ScopeTemplate template = ScopeTemplate.parse("client:alpha:read client:beta:write");

        assertThat(template.allows("client:alpha:read")).isTrue();
        assertThat(template.allows("client:beta:write")).isTrue();
        assertThat(template.allows("client:gamma:read")).isFalse();
    }

    @Test
    void malformedScopeIsNeverCovered() {
        ScopeTemplate template = ScopeTemplate.parse("client:*:read");

        assertThat(template.allows("openid")).isFalse();
        assertThat(template.allows("not-a-scope")).isFalse();
        assertThat(template.allows(null)).isFalse();
    }

    @Test
    void invalidTemplateIsRejectedAtParseTime() {
        assertThatThrownBy(() -> ScopeTemplate.parse("read")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ScopeTemplate.parse("client:*:admin"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ScopeTemplate.parse("   ")).isInstanceOf(IllegalArgumentException.class);
        assertThat(ScopeTemplate.isValid("client:*:read")).isTrue();
        assertThat(ScopeTemplate.isValid("client:*:admin")).isFalse();
    }

    @Test
    void templateIsReadBackFromClientSettings() {
        assertThat(ScopeTemplate.of(client(clientSettings(null)))).isNull();
        assertThat(ScopeTemplate.of(client(clientSettings("")))).isSameAs(ScopeTemplate.NONE);
        assertThat(ScopeTemplate.of(client(clientSettings("client:*:read")))).isNotNull();
    }

    @Test
    void emptyTemplateAllowsNothing() {
        // 动态注册时没传 scope 的 client：键在、值为空 → 明确「没有模板」，一个 cid 权限点都不许
        ScopeTemplate template = ScopeTemplate.of(client(clientSettings("")));

        assertThat(template.asString()).isEmpty();
        assertThat(template.allows("client:alpha:read")).isFalse();
        assertThat(template.allows("client:alpha:write")).isFalse();
        assertThat(template.allows("openid")).isFalse();
    }

    @Test
    void asStringRoundTripsThroughClientSettings() {
        ScopeTemplate template = ScopeTemplate.parse(" client:*:read   client:team-*:write ");
        assertThat(template.asString()).isEqualTo("client:*:read client:team-*:write");
        assertThat(template.templates()).containsExactly("client:*:read", "client:team-*:write");
        assertThat(ScopeTemplate.of(client(clientSettings(template.asString()))).allows("client:x:read")).isTrue();
        assertThat(ScopeTemplate.of(client(clientSettings(template.asString()))).allows("client:team-x:write")).isTrue();
    }

    private static ClientSettings clientSettings(String template) {
        ClientSettings.Builder settings = ClientSettings.builder().requireProofKey(true);
        if (template != null) {
            settings.setting(ScopeTemplate.SETTING_KEY, template);
        }
        return settings.build();
    }

    private static RegisteredClient client(ClientSettings settings) {
        return RegisteredClient.withId("probe")
                .clientId("probe")
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("https://client.example/callback")
                .clientSettings(settings)
                .build();
    }
}
