package top.bcw2.slotsync.cp.account;

import java.time.Duration;

import org.springframework.stereotype.Service;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.mail.MailDeliveryException;
import top.bcw2.slotsync.cp.mail.MailMessage;
import top.bcw2.slotsync.cp.mail.MailSender;
import top.bcw2.slotsync.cp.security.AuthHardeningProperties;

/// 三种安全邮件的文案与链接拼装。
///
/// 链接指向 WebUI 的对应页面（`slotsync.security.webui-base-url`），令牌作为查询参数；
/// 邮件正文永远只出现「点这个链接」，不出现可猜测的信息。
@Service
public class AccountMailer {

    private final MailSender mail;

    private final AuthHardeningProperties properties;

    public AccountMailer(MailSender mail, AuthHardeningProperties properties) {
        this.mail = mail;
        this.properties = properties;
    }

    public void sendVerification(String to, String token) {
        send(new MailMessage(to, "确认你的 SlotSync 邮箱",
                "请打开下面的链接完成邮箱验证（{ttl} 内有效）：\n\n{link}\n\n如果不是你本人在注册，忽略这封邮件即可。"
                        .replace("{ttl}", humanize(this.properties.getVerificationTokenTtl()))
                        .replace("{link}", link("/verify-email", token))));
    }

    public void sendPasswordReset(String to, String token) {
        send(new MailMessage(to, "重置你的 SlotSync 密码",
                "请打开下面的链接设置新密码（{ttl} 内有效）：\n\n{link}\n\n如果不是你本人发起，忽略这封邮件即可。"
                        .replace("{ttl}", humanize(this.properties.getResetTokenTtl()))
                        .replace("{link}", link("/reset-password", token))));
    }

    public void sendEmailChange(String to, String token) {
        send(new MailMessage(to, "确认新的 SlotSync 邮箱",
                "请打开下面的链接确认把账号地址改为本邮箱（{ttl} 内有效）：\n\n{link}\n\n"
                        .replace("{ttl}", humanize(this.properties.getVerificationTokenTtl()))
                        .replace("{link}", link("/verify-email-change", token))));
    }

    private void send(MailMessage message) {
        try {
            this.mail.send(message);
        } catch (MailDeliveryException ex) {
            throw ApiException.mailUnavailable("mail delivery is not available; contact an operator");
        }
    }

    private String link(String route, String token) {
        String base = this.properties.getWebuiBaseUrl() == null ? "" : this.properties.getWebuiBaseUrl().trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + route + "?token=" + token;
    }

    static String humanize(Duration duration) {
        long minutes = duration.toMinutes();
        if (minutes % (24 * 60) == 0) {
            return (minutes / (24 * 60)) + " 天";
        }
        if (minutes % 60 == 0) {
            return (minutes / 60) + " 小时";
        }
        return Math.max(1, minutes) + " 分钟";
    }
}