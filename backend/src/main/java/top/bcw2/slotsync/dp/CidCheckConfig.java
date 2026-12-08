package top.bcw2.slotsync.dp;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/// W1-A cid 校验装配：注入 mock 实现。J2/W2 换真实实现时改这里（或删掉换实现类的 @Component）。
@Configuration
public class CidCheckConfig {

    @Bean
    public CidChecker cidChecker() {
        return new MockCidChecker();
    }
}
