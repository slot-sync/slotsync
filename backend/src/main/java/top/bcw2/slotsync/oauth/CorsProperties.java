package top.bcw2.slotsync.oauth;

import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/// `slotsync.cors.allowed-origins`：数据面/sdk 跨域来源白名单。
///
/// 只有 /dp 与 /oauth2 需要 CORS（cp 仅同源 WebUI）。dev 默认放行 Vite 与后端同端口两种来源，
/// 生产按部署域名配置。
@ConfigurationProperties(prefix = "slotsync.cors")
public class CorsProperties {

    private List<String> allowedOrigins =
            new ArrayList<>(List.of("http://127.0.0.1:5173", "http://localhost:5173"));

    public List<String> getAllowedOrigins() {
        return allowedOrigins;
    }

    public void setAllowedOrigins(List<String> allowedOrigins) {
        this.allowedOrigins = allowedOrigins;
    }
}