package top.bcw2.slotsync.cp.mail;

/// 发信失败。注册/重发/忘记密码路径都把它转成 503 `mail_unavailable`：
/// 「邮件发不出去」是部署问题，不该被算成用户输入错误，也不能静默吞掉。
public class MailDeliveryException extends RuntimeException {

    public MailDeliveryException(String message, Throwable cause) {
        super(message, cause);
    }
}
