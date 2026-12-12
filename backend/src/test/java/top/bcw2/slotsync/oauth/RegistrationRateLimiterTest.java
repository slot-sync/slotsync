package top.bcw2.slotsync.oauth;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// 固定窗口计数：到量拒绝、跨窗口重置、来源互不影响、计数表封顶。
class RegistrationRateLimiterTest {

    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void allowsUpToLimitWithinWindow() {
        RegistrationRateLimiter limiter = new RegistrationRateLimiter(2, Duration.ofHours(1), clockAt(START));

        assertThat(limiter.tryAcquire("10.0.0.1")).isTrue();
        assertThat(limiter.tryAcquire("10.0.0.1")).isTrue();
        assertThat(limiter.tryAcquire("10.0.0.1")).isFalse();
    }

    @Test
    void resetsWhenWindowElapsed() {
        MutableClock clock = clockAt(START);
        RegistrationRateLimiter limiter = new RegistrationRateLimiter(1, Duration.ofHours(1), clock);

        assertThat(limiter.tryAcquire("10.0.0.1")).isTrue();
        assertThat(limiter.tryAcquire("10.0.0.1")).isFalse();

        clock.advance(Duration.ofHours(1));
        assertThat(limiter.tryAcquire("10.0.0.1")).isTrue();
    }

    @Test
    void tracksSourcesIndependently() {
        RegistrationRateLimiter limiter = new RegistrationRateLimiter(1, Duration.ofHours(1), clockAt(START));

        assertThat(limiter.tryAcquire("10.0.0.1")).isTrue();
        assertThat(limiter.tryAcquire("10.0.0.2")).isTrue();
        assertThat(limiter.tryAcquire("10.0.0.1")).isFalse();
    }

    @Test
    void treatsMissingSourceAsUnknownBucket() {
        RegistrationRateLimiter limiter = new RegistrationRateLimiter(1, Duration.ofHours(1), clockAt(START));

        assertThat(limiter.tryAcquire(null)).isTrue();
        assertThat(limiter.tryAcquire("")).isFalse();
    }

    @Test
    void nonPositiveLimitRejectsEverything() {
        RegistrationRateLimiter limiter = new RegistrationRateLimiter(0, Duration.ofHours(1), clockAt(START));

        assertThat(limiter.tryAcquire("10.0.0.1")).isFalse();
    }

    private static MutableClock clockAt(Instant instant) {
        return new MutableClock(instant);
    }

    /// 可拨动的 `Clock`：窗口重置要跨 1 小时，不能真等。
    private static final class MutableClock extends Clock {

        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            this.now = this.now.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return this.now;
        }
    }
}
