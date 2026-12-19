package top.bcw2.slotsync.metadata;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import top.bcw2.slotsync.config.MetadataArchiveProperties;

/// 显式注册 `slotsync.metadata-archive.*` 配置；项目没有开启全量配置属性扫描。
@Configuration
@EnableConfigurationProperties(MetadataArchiveProperties.class)
public class MetadataArchiveConfig {
}
