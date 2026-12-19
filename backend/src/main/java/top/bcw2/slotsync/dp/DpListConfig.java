package top.bcw2.slotsync.dp;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/// 列表参数的属性绑定
@Configuration
@EnableConfigurationProperties(DpListProperties.class)
public class DpListConfig {
}
