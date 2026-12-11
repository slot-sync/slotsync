package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import org.springframework.jdbc.core.JdbcTemplate;

class TokenUsageRecorderTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);

    @Test
    void recordWritesTheUsageRow() {
        TokenUsageRecorder recorder = new TokenUsageRecorder(this.jdbc, Duration.ofMinutes(1));
        recorder.record("auth-1", Instant.parse("2026-12-09T10:00:00Z"));
        verify(this.jdbc, times(1)).update(anyString(), eq("auth-1"), any());
    }

    @Test
    void recordIsThrottledInsideTheWindow() {
        TokenUsageRecorder recorder = new TokenUsageRecorder(this.jdbc, Duration.ofMinutes(1));
        Instant start = Instant.parse("2026-12-09T10:00:00Z");
        recorder.record("auth-1", start);
        recorder.record("auth-1", start.plusSeconds(30));
        verify(this.jdbc, times(1)).update(anyString(), eq("auth-1"), any());
    }

    @Test
    void recordWritesAgainAfterTheWindow() {
        TokenUsageRecorder recorder = new TokenUsageRecorder(this.jdbc, Duration.ofMinutes(1));
        Instant start = Instant.parse("2026-12-09T10:00:00Z");
        recorder.record("auth-1", start);
        recorder.record("auth-1", start.plusSeconds(61));
        verify(this.jdbc, times(2)).update(anyString(), eq("auth-1"), any());
    }

    @Test
    void throttlingIsPerToken() {
        TokenUsageRecorder recorder = new TokenUsageRecorder(this.jdbc, Duration.ofMinutes(1));
        Instant start = Instant.parse("2026-12-09T10:00:00Z");
        recorder.record("auth-1", start);
        recorder.record("auth-2", start);
        verify(this.jdbc, times(2)).update(anyString(), anyString(), any());
    }

    @Test
    void blankAuthorizationIdIsIgnored() {
        TokenUsageRecorder recorder = new TokenUsageRecorder(this.jdbc, Duration.ofMinutes(1));
        recorder.record(null, Instant.now());
        recorder.record("  ", Instant.now());
        verify(this.jdbc, times(0)).update(anyString(), any(), any());
        assertThat(recorder).isNotNull();
    }
}
