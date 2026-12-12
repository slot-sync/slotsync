package top.bcw2.slotsync.cp.mail;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/// 发信器装配。模式在启动时决定一次，不做运行时切换。
@Configuration
@EnableConfigurationProperties(MailProperties.class)
public class MailConfiguration {

    @Bean
    public MailSender mailSender(MailProperties properties, MailOutbox outbox) {
        String mode = properties.getMode() == null ? "console" : properties.getMode().trim().toLowerCase();
        if ("smtp".equals(mode)) {
            return new SmtpMailSender(properties, outbox);
        }
        return new ConsoleMailSender(outbox);
    }
}
