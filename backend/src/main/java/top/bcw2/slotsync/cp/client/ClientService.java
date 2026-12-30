package top.bcw2.slotsync.cp.client;

import java.util.ArrayList;
import java.util.List;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.ObjectMapper;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.session.SessionService;
import top.bcw2.slotsync.cp.token.TokenRepository;
import top.bcw2.slotsync.oauth.CidScopes;
import top.bcw2.slotsync.policy.CidPolicy;
import top.bcw2.slotsync.policy.PolicySpecV1;
import top.bcw2.slotsync.policy.PolicyValidationException;
import top.bcw2.slotsync.storage.SlotPage;
import top.bcw2.slotsync.storage.SlotStorage;

/// cid 生命周期与策略（control-plane-v1.md §3）。
///
/// 创建是「cid + 完整策略」的原子写；删除在同一个 cp 事务里删命名空间、吊销全部授权，
/// 事务提交后再失效会话（HttpSession 不参与数据库事务）。
///
/// 删除不再写墓碑（issue #12）：数据面按 `cid_liveness.cid_id` 自己枚举身份，
/// GC 逐个问控制面「这个身份还在吗」，删掉命名空间就已经是权威的「已删除」信号。
@Service
public class ClientService {

    private final ClientRepository clients;

    private final TokenRepository tokens;

    private final SessionService sessions;

    private final TransactionTemplate tx;

    private final SlotStorage storage;

    private final PolicySpecV1 policySpec;

    private final ObjectMapper objectMapper;

    public ClientService(ClientRepository clients, TokenRepository tokens, SessionService sessions,
            TransactionTemplate cpTransactionTemplate, SlotStorage storage, ObjectMapper objectMapper) {
        this.clients = clients;
        this.tokens = tokens;
        this.sessions = sessions;
        this.tx = cpTransactionTemplate;
        this.storage = storage;
        this.policySpec = new PolicySpecV1(objectMapper);
        this.objectMapper = objectMapper;
    }

    /// 注册 cid：cid 形态/策略非法 → 400（不落库）；已存在 → 409。
    public void create(String userId, String cid, String policyJson) {
        if (!CidScopes.isCid(cid)) {
            throw ApiException.invalid("invalid cid");
        }
        String canonical = canonicalPolicy(policyJson);
        try {
            this.tx.executeWithoutResult(status -> this.clients.insert(userId, cid, canonical));
        } catch (DuplicateKeyException ex) {
            throw ApiException.conflict("cid already exists");
        }
    }

    public List<ClientStats> list(String userId, int offset, int limit) {
        List<String> cids = this.clients.listCids(userId);
        List<ClientStats> result = new ArrayList<>();
        for (String cid : cids.subList(Math.min(offset, cids.size()), Math.min(offset + limit, cids.size()))) {
            result.add(stats(userId, cid));
        }
        return result;
    }

    public long count(String userId) {
        return this.clients.listCids(userId).size();
    }

    /// 供授权确认页判断是否需要按页面策略新建 cid；共享给当前用户的 cid 也已存在。
    public boolean exists(String userId, String cid) {
        return this.clients.existsForAuthorization(userId, cid);
    }

    public String policy(String userId, String cid) {
        return this.clients.findPolicy(userId, cid)
                .orElseThrow(() -> ApiException.notFound("cid does not exist"));
    }

    public void updatePolicy(String userId, String cid, String policyJson) {
        String canonical = canonicalPolicy(policyJson);
        if (!this.clients.updatePolicy(userId, cid, canonical)) {
            throw ApiException.notFound("cid does not exist");
        }
    }

    /// 删除 cid：删命名空间 + 吊销全部授权同一事务；随后失效全部会话。
    ///
    /// 数据面回收由 liveness GC 异步做：dp 的 `cid_liveness` 记着控制面分配的 cid_id，
    /// 这里删掉命名空间后，GC 问控制面的答案就会变成「已死」。
    public void delete(String userId, String cid) {
        boolean[] found = { false };
        this.tx.executeWithoutResult(status -> {
            if (!this.clients.delete(userId, cid)) {
                throw ApiException.notFound("cid does not exist");
            }
            found[0] = true;
            this.tokens.deleteAll(userId);
        });
        if (found[0]) {
            this.sessions.revokeAll(userId);
        }
    }

    public SlotPage slots(String userId, String cid, int offset, int limit) {
        if (!this.clients.exists(userId, cid)) {
            throw ApiException.notFound("cid does not exist");
        }
        return this.storage.list(userId, cid, offset, limit);
    }

    /// cid 概览：slot 数 + 保留字节（与用户用量同口径，见 `SlotStorage#totalBytes`）。
    ///
    /// 原来这里把 slot 按 1000 条一页翻完再累加 `slot.size`：既按「当前值」算字节
    /// （漏掉历史版本占用的字节），又要随 slot 数线性翻页。现在两条聚合查询搞定——
    /// 条数取 `list` 返回的 total，字节取 `totalBytes`（库里真正存着的字节）。
    private ClientStats stats(String userId, String cid) {
        long total = this.storage.list(userId, cid, 0, 0).total();
        long bytes = this.storage.totalBytes(userId, cid);
        return new ClientStats(cid, total, bytes);
    }

    private CidPolicy parsePolicy(String policyJson) {
        try {
            return this.policySpec.parse(policyJson);
        } catch (PolicyValidationException ex) {
            throw ApiException.invalid(ex.getMessage());
        }
    }

    /// 校验后**原样落库**（policy-spec-v1.md §1）。
    ///
    /// 解析结果只用于校验，不用于落库：record 的属性名与 spec v1 的 JSON 字段名不同
    /// （`min_age` → `minAgeMicros`、`rank` → 大写枚举、`window` → `amount`/`unit`），
    /// 把 record 再序列化会写出**非 spec 形态**的 JSON——库里存的策略既不是 spec v1
    /// 形态，也不能再原样 PUT 回去（读出来再 PUT 会因缺 `min_age` 被判非法）。
    /// 这里改为存回用户提交的那份 JSON（只做一次解析-再序列化归一化空白，
    /// 字段名与取值原样保留，未知字段也保留）。
    private String canonicalPolicy(String policyJson) {
        parsePolicy(policyJson);
        try {
            return this.objectMapper.writeValueAsString(this.objectMapper.readTree(policyJson));
        } catch (RuntimeException ex) {
            throw ApiException.invalid("invalid policy JSON: " + ex.getMessage());
        }
    }

    /// `GET /cp/v1/clients` 条目。
    public record ClientStats(String cid, long slot_count, long total_bytes) {
    }
}