package top.bcw2.slotsync.cp.mail;

/// 一封纯文本邮件。安全套件只发三类：验证地址、重置密码、变更邮箱确认。
public record MailMessage(String to, String subject, String text) {
}
