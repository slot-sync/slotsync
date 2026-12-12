package top.bcw2.slotsync.dp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

/// 真实 cid 校验：查控制面 `client_namespace`，cid 已删 → 不存在。
class NamespaceCidCheckerTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);

    private final NamespaceCidChecker checker = new NamespaceCidChecker(this.jdbc);

    @Test
    void existingNamespaceCountsAsExisting() {
        when(this.jdbc.queryForObject(anyString(), eq(Integer.class), eq("u1"), eq("c1"))).thenReturn(1);

        assertTrue(this.checker.exists("u1", "c1"));
    }

    @Test
    void missingNamespaceCountsAsMissing() {
        when(this.jdbc.queryForObject(anyString(), eq(Integer.class), eq("u1"), eq("c1"))).thenReturn(0);

        assertFalse(this.checker.exists("u1", "c1"));
    }

    @Test
    void lookupGoesAgainstTheControlPlaneNamespaceTable() {
        when(this.jdbc.queryForObject(anyString(), eq(Integer.class), eq("u1"), eq("c1"))).thenReturn(0);

        this.checker.exists("u1", "c1");

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(this.jdbc).queryForObject(sql.capture(), eq(Integer.class), eq("u1"), eq("c1"));
        assertTrue(sql.getValue().contains("client_namespace"), sql.getValue());
    }

    /// GC 的身份存活查询按 cid_id 问，不是按名字（名字删掉再注册会换身份）。
    @Test
    void identityLivenessIsAskedByCidId() {
        when(this.jdbc.queryForObject(anyString(), eq(Integer.class), eq("cid-id-1"))).thenReturn(1);

        assertTrue(this.checker.existsById("cid-id-1"));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(this.jdbc).queryForObject(sql.capture(), eq(Integer.class), eq("cid-id-1"));
        assertTrue(sql.getValue().contains("cid_id"), sql.getValue());
    }
}
