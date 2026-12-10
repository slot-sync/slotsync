package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

/// 服务端直出的确认页（没有前端产物时的回退页面）渲染契约。
///
/// 页面语义与前端授权页一致：按 cid 分组勾选 `client:{cid}:read|write`，
/// 未在请求里出现的 scope 不带 `name`（不参与提交），CSRF 令牌回填到隐藏域。
class ConsentPageRendererTest {

    private static final String CSRF_TOKEN = "csrf-token-1";

    private final ConsentPageRenderer renderer = new ConsentPageRenderer("/oauth2/consent");

    @Test
    void rendersCheckboxPerCidAndScope() {
        String html = renderer.render("webui", "SlotSync WebUI",
                List.of(permission("alice", true, true, false, false), permission("bob", true, false, false, false)),
                Set.of(), "alice@example.com", "state-1", null, CSRF_TOKEN);

        assertThat(html)
                .contains("value=\"client:alice:read\"")
                .contains("value=\"client:alice:write\"")
                .contains("value=\"client:bob:read\"")
                .contains("<h2>alice</h2>")
                .contains("<h2>bob</h2>")
                .contains("name=\"client_id\" value=\"webui\"")
                .contains("name=\"state\" value=\"state-1\"")
                .contains("action=\"/oauth2/consent\"")
                .contains("name=\"cancel\"");
    }

    @Test
    void prefillsPolicyJsonEscaped() {
        String policy = "{\"v\":1,\"retention\":{\"window\":\"7d\"}}";
        String html = renderer.render("webui", "SlotSync WebUI", List.of(permission("alice", true, false, false, false)),
                Set.of(), "alice@example.com", "state-1", policy, CSRF_TOKEN);

        assertThat(html)
                .contains("name=\"policy\"")
                .contains("&quot;v&quot;:1")
                .doesNotContain(policy);
    }

    @Test
    void previouslyGrantedWriteIsCheckedAndDisabled() {
        String html = renderer.render("webui", "SlotSync WebUI",
                List.of(permission("alice", true, true, false, true)), Set.of("client:alice:write"),
                "alice@example.com", "state-2", null, CSRF_TOKEN);

        assertThat(html).contains("name=\"scope\" value=\"client:alice:write\" checked disabled");
        assertThat(html).contains("name=\"scope\" value=\"client:alice:read\" checked>");
    }

    @Test
    void doesNotSubmitScopesThatWereNotRequested() {
        String html = renderer.render("webui", "SlotSync WebUI", List.of(permission("alice", false, true, false, false)),
                Set.of(), "alice@example.com", "state-4", null, CSRF_TOKEN);

        // write 蕴含 read：read 只做展示，不带 name，不参与提交（SAS 会拒绝未请求的 scope）。
        assertThat(html).contains("name=\"scope\" value=\"client:alice:write\" checked>");
        assertThat(html).contains("value=\"client:alice:read\" checked disabled>");
        assertThat(html).doesNotContain("name=\"scope\" value=\"client:alice:read\"");
    }

    @Test
    void onlyRequestedWriteChecksWriteCheckbox() {
        String html = renderer.render("webui", "SlotSync WebUI", List.of(permission("alice", true, false, false, false)),
                Set.of(), "alice@example.com", "state-3", null, CSRF_TOKEN);

        assertThat(html).contains("value=\"client:alice:read\" checked");
        assertThat(html).doesNotContain("value=\"client:alice:write\" checked");
        assertThat(html).doesNotContain("client:alice:write");
    }

    @Test
    void marksRegisteredCidsAndExplainsWhichPolicyApplies() {
        String html = renderer.render("webui", "SlotSync WebUI",
                List.of(permission("alice", true, false, false, false, false),
                        permission("bob", true, false, false, false, true)),
                Set.of(), "alice@example.com", "state-1", null, CSRF_TOKEN);

        assertThat(html).contains("<h2>bob<span class=\"tag\">已登记 · 沿用已保存的策略</span></h2>");
        assertThat(html).contains("<h2>alice</h2>");
        assertThat(html).contains("本次将新建 cid：alice，按上面的策略创建。");
        assertThat(html).contains("已登记的 cid：bob 沿用已保存的策略");
    }

    @Test
    void saysNoCidIsCreatedWhenEveryCidIsRegistered() {
        String html = renderer.render("webui", "SlotSync WebUI",
                List.of(permission("bob", true, false, false, false, true)),
                Set.of(), "alice@example.com", "state-1", null, CSRF_TOKEN);

        assertThat(html).contains("本次授权不新建 cid，沿用各 cid 已保存的策略");
    }

    @Test
    void escapesUntrustedValues() {
        String html = ConsentPageRenderer.errorPage("<script>alert(1)</script>");
        assertThat(html).doesNotContain("<script>alert(1)</script>");
        assertThat(html).contains("&lt;script&gt;");
    }

    @Test
    void rendersCsrfHiddenField() {
        String html = renderer.render("webui", "SlotSync WebUI", List.of(permission("alice", true, false, false, false)),
                Set.of(), "alice@example.com", "state-1", null, CSRF_TOKEN);

        assertThat(html).contains("<input type=\"hidden\" name=\"_csrf\" value=\"csrf-token-1\">");
    }

    @Test
    void omitsCsrfFieldWhenTokenMissing() {
        String html = renderer.render("webui", "SlotSync WebUI", List.of(permission("alice", true, false, false, false)),
                Set.of(), "alice@example.com", "state-1", null, null);

        assertThat(html).doesNotContain("name=\"_csrf\"");
    }

    private static ConsentService.CidPermission permission(String cid, boolean read, boolean write,
            boolean grantedRead, boolean grantedWrite) {
        return permission(cid, read, write, grantedRead, grantedWrite, false);
    }

    private static ConsentService.CidPermission permission(String cid, boolean read, boolean write,
            boolean grantedRead, boolean grantedWrite, boolean existing) {
        return new ConsentService.CidPermission(cid, read, write, grantedRead, grantedWrite, existing);
    }
}
