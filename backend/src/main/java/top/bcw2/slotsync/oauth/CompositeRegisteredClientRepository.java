package top.bcw2.slotsync.oauth;

import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;

/// 静态（yaml）与动态（`oauth_client` 表）两种 client 的统一视图。
///
/// SAS 的所有调用点——客户端认证、确认页、授权服务、授权确认表——只认一个
/// `RegisteredClientRepository`，动态注册出来的 client 必须和配置里的 client 一样
/// 可见。所以在装配处合成一个仓储，而不是去改框架的每个调用点。
///
/// 查找顺序是**静态优先**：yaml 是运维口径，client_id 由运维保证唯一；动态注册的
/// client_id 是随机串，撞车概率可忽略，真撞上时也以 yaml 为准（配置不能被注册端点覆盖）。
public final class CompositeRegisteredClientRepository implements RegisteredClientRepository {

    private final RegisteredClientRepository staticClients;

    private final DynamicClientRepository dynamicClients;

    public CompositeRegisteredClientRepository(RegisteredClientRepository staticClients,
            DynamicClientRepository dynamicClients) {
        this.staticClients = staticClients;
        this.dynamicClients = dynamicClients;
    }

    /// 只有动态注册会走到这里（静态 client 来自 yaml，没有 save 入口）。
    @Override
    public void save(RegisteredClient registeredClient) {
        this.dynamicClients.save(registeredClient);
    }

    @Override
    public RegisteredClient findById(String id) {
        RegisteredClient client = this.staticClients.findById(id);
        return client != null ? client : this.dynamicClients.findById(id).orElse(null);
    }

    @Override
    public RegisteredClient findByClientId(String clientId) {
        RegisteredClient client = this.staticClients.findByClientId(clientId);
        return client != null ? client : this.dynamicClients.findByClientId(clientId).orElse(null);
    }
}
