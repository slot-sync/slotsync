package top.bcw2.slotsync.cp.mail;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.mail.*`：发信方式与 SMTP 连接参数。
///
/// 需求只要求「能发出去」：发件域、退信处理、可达性、发送配额都不在本期范围。
@ConfigurationProperties(prefix = "slotsync.mail")
public class MailProperties {

    /// `console`（默认，打日志）或 `smtp`。
    private String mode = "console";

    /// From 头，可带显示名：`SlotSync <no-reply@example.com>`。
    private String from = "SlotSync <no-reply@localhost>";

    private String smtpHost = "127.0.0.1";

    private int smtpPort = 25;

    private String smtpUsername = "";

    private String smtpPassword = "";

    private boolean starttls = false;

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public String getFrom() {
        return from;
    }

    public void setFrom(String from) {
        this.from = from;
    }

    public String getSmtpHost() {
        return smtpHost;
    }

    public void setSmtpHost(String smtpHost) {
        this.smtpHost = smtpHost;
    }

    public int getSmtpPort() {
        return smtpPort;
    }

    public void setSmtpPort(int smtpPort) {
        this.smtpPort = smtpPort;
    }

    public String getSmtpUsername() {
        return smtpUsername;
    }

    public void setSmtpUsername(String smtpUsername) {
        this.smtpUsername = smtpUsername;
    }

    public String getSmtpPassword() {
        return smtpPassword;
    }

    public void setSmtpPassword(String smtpPassword) {
        this.smtpPassword = smtpPassword;
    }

    public boolean isStarttls() {
        return starttls;
    }

    public void setStarttls(boolean starttls) {
        this.starttls = starttls;
    }
}
