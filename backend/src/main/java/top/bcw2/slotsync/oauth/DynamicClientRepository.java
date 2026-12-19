package top.bcw2.slotsync.oauth;

import java.util.Optional;

import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;

/// 动态注册 client 的存储（`oauth_client` 表）。
///
/// 与 SAS 的 `RegisteredClientRepository` 分开：那个接口的 `save` 语义是
/// 「保存或更新任意 client」，而这里只承载**动态注册**出来的 client——yaml 里的静态
/// client 永远走内存，不落库。两者由 {@link CompositeRegisteredClientRepository} 合成
/// 一个 `RegisteredClientRepository` 交给 SAS。
public interface DynamicClientRepository {

    /// 写入（或按 id 覆盖）一个 client。
    void save(RegisteredClient registeredClient);

    Optional<RegisteredClient> findByClientId(String clientId);

    Optional<RegisteredClient> findById(String id);
}
