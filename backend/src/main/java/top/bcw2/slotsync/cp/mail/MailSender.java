package top.bcw2.slotsync.cp.mail;

/// 发信端口。实现只有两个：控制台（本地开发/测试）与直连 SMTP。
public interface MailSender {

    void send(MailMessage message);
}
