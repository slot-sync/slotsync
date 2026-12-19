package top.bcw2.slotsync.oauth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/// `label` 的取法：原样取 User-Agent，只做规整与截断，不解析内容。
class DeviceLabelTest {

    @AfterEach
    void clearRequestContext() {
        RequestContextHolder.resetRequestAttributes();
    }

    /// 多空格 / 制表符折叠成一个空格，首尾去掉——UA 里的空白不影响展示。
    @Test
    void collapsesWhitespace() {
        assertThat(DeviceLabel.fromUserAgent("  Mozilla/5.0\t (X11; Linux x86_64)   CLI/0.1.0  "))
                .isEqualTo("Mozilla/5.0 (X11; Linux x86_64) CLI/0.1.0");
    }

    @Test
    void missingUserAgentIsNull() {
        assertThat(DeviceLabel.fromUserAgent(null)).isNull();
        assertThat(DeviceLabel.fromUserAgent("")).isNull();
        assertThat(DeviceLabel.fromUserAgent("   ")).isNull();
    }

    /// 超出 `token_label.label` 列宽的部分截断，而不是让写库炸掉。
    @Test
    void truncatesToTheColumnWidth() {
        String longUa = "a".repeat(DeviceLabel.MAX_LENGTH + 50);

        assertThat(DeviceLabel.fromUserAgent(longUa)).hasSize(DeviceLabel.MAX_LENGTH);
    }

    /// 截断点落在 emoji 中间时退一格，避免留下半个代理对。
    @Test
    void doesNotSplitASurrogatePair() {
        String ua = "a".repeat(DeviceLabel.MAX_LENGTH - 1) + "\uD83D\uDE00";

        String label = DeviceLabel.fromUserAgent(ua);

        assertThat(label).hasSize(DeviceLabel.MAX_LENGTH - 1);
        assertThat(Character.isHighSurrogate(label.charAt(label.length() - 1))).isFalse();
    }

    @Test
    void readsTheUserAgentOfTheCurrentRequest() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(HttpHeaders.USER_AGENT, "Mozilla/5.0 (X11; Linux x86_64) CLI/0.1.0");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        assertThat(DeviceLabel.currentRequest()).isEqualTo("Mozilla/5.0 (X11; Linux x86_64) CLI/0.1.0");
    }

    @Test
    void outsideARequestThereIsNoLabel() {
        assertThat(DeviceLabel.currentRequest()).isNull();
    }
}
