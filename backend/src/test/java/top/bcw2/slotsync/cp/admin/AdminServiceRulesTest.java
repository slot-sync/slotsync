package top.bcw2.slotsync.cp.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.Timestamp;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.ObjectMapper;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.account.UserRepository;
import top.bcw2.slotsync.oauth.DynamicQuotaLimits;
import top.bcw2.slotsync.oauth.QuotaProperties;
import top.bcw2.slotsync.oauth.UserByteUsage;

/// issue #36 的规则单元测试：最后一位管理员保护、运行时参数校验/清除。
class AdminServiceRulesTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final JdbcTemplate dpJdbc = mock(JdbcTemplate.class);
    private final UserRepository users = mock(UserRepository.class);
    private final UserByteUsage usage = mock(UserByteUsage.class);
    private final DynamicQuotaLimits limits = mock(DynamicQuotaLimits.class);
    private final TransactionTemplate tx = mock(TransactionTemplate.class);
    private final QuotaProperties defaults = new QuotaProperties();

    private AdminService service;

    @BeforeEach
    void setUp() {
        this.service = new AdminService(this.jdbc, this.dpJdbc, this.users, this.usage, this.defaults,
                this.limits, this.tx, new ObjectMapper());
        org.mockito.Mockito.doAnswer(invocation -> {
            Consumer<TransactionStatus> action = invocation.getArgument(0);
            action.accept(null);
            return null;
        }).when(this.tx).executeWithoutResult(any());
    }

    @Test
    void demotingOrDeletingTheLastAdminIsRejected() {
        when(this.users.lockAdminIds()).thenReturn(List.of("admin-1"));

        assertThatThrownBy(() -> this.service.ensureRemovalKeepsAdmin("admin-1"))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("last admin");
    }

    @Test
    void removingAnOrdinaryUserOrOneOfSeveralAdminsIsAllowed() {
        when(this.users.lockAdminIds()).thenReturn(List.of("admin-1"));

        this.service.ensureRemovalKeepsAdmin("member-1");

        when(this.users.lockAdminIds()).thenReturn(List.of("admin-1", "admin-2"));
        this.service.ensureRemovalKeepsAdmin("admin-1");
        this.service.ensureRemovalKeepsAdmin("admin-2");
    }

    @Test
    void deletingAnAccountAlsoPurgesItsQuotaOverrides() {
        this.service.purgeUserQuota("u1");

        verify(this.jdbc).update(eq("DELETE FROM user_quota WHERE user_id = ?"), eq("u1"));
        verify(this.jdbc).update(eq("DELETE FROM cid_quota WHERE user_id = ?"), eq("u1"));
    }

    @Test
    void unknownSettingIsRejectedBeforeAnyWrite() {
        assertThatThrownBy(() -> this.service.updateSettings(Map.of("slot.max-object-bytes", 1)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("unknown setting");

        verify(this.tx, never()).executeWithoutResult(any());
    }

    @Test
    void nonPositiveOrNonNumericSettingIsRejectedBeforeAnyWrite() {
        assertThatThrownBy(() -> this.service.updateSettings(Map.of("quota.max-user-bytes", 0)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("positive integer");
        assertThatThrownBy(() -> this.service.updateSettings(Map.of("quota.max-user-bytes", -5)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("positive integer");
        assertThatThrownBy(() -> this.service.updateSettings(Map.of("quota.max-object-bytes", "big")))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("positive integer");

        verify(this.tx, never()).executeWithoutResult(any());
    }

    @Test
    void validSettingIsUpsertedInsideTheControlPlaneTransaction() {
        this.service.updateSettings(Map.of("quota.max-object-bytes", 2048L));

        verify(this.tx).executeWithoutResult(any());
        verify(this.jdbc).update(contains("INSERT INTO instance_setting"),
                eq("quota.max-object-bytes"), eq(2048L), any(Timestamp.class), eq(2048L), any(Timestamp.class));
    }

    @Test
    void nullSettingClearsTheOverrideInsteadOfWritingZero() {
        Map<String, Object> changes = new HashMap<>();
        changes.put("quota.max-cid-bytes", null);

        this.service.updateSettings(changes);

        verify(this.jdbc).update(eq("DELETE FROM instance_setting WHERE setting_key = ?"),
                eq("quota.max-cid-bytes"));
    }

    @Test
    void settingsFallBackToYamlDefaultsWhenNoOverrideRowExists() {
        this.service.settings(); // 未替 jdbc.query 打桩：返回空覆盖集

        verify(this.jdbc).query(contains("FROM instance_setting"), any(org.springframework.jdbc.core.RowCallbackHandler.class));
    }

}
