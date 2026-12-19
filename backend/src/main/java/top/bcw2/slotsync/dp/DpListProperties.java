package top.bcw2.slotsync.dp;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.dp.list.*`：数据面列表端点配置
@ConfigurationProperties(prefix = "slotsync.dp.list")
public class DpListProperties {

    /// 列表单次可请求的最大条目数
    private int maxSpan = 1000;

    public int getMaxSpan() {
        return maxSpan;
    }

    public void setMaxSpan(int maxSpan) {
        this.maxSpan = maxSpan;
    }
}
