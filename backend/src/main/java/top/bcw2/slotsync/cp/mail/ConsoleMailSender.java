package top.bcw2.slotsync.cp.mail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// 控制台发信器：把整封邮件打到日志里，并记进 {@link MailOutbox}。
///
/// 这是默认模式。它让「注册 → 收到邮件 → 点链接激活」在本地完全可复现，而不需要
/// 一个 SMTP 服务器；运维侧启用真实投递只需把 `slotsync.mail.mode` 改成 `smtp`。
public class ConsoleMailSender implements MailSender {

    private static final Logger log = LoggerFactory.getLogger(ConsoleMailSender.class);

    private final MailOutbox outbox;

    public ConsoleMailSender(MailOutbox outbox) {
        this.outbox = outbox;
    }

    @Override
    public void send(MailMessage message) {
        outbox.record(message);
        log.info("""

                ---------- mail (console) ----------
                to: {}
                subject: {}

                {}
                -----------------------------------
                """, message.to(), message.subject(), message.text());
    }
}
