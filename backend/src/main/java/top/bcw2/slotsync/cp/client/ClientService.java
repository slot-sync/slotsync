package top.bcw2.slotsync.cp.client;

import java.util.ArrayList;
import java.util.List;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.ObjectMapper;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.TombstoneRepository;
import top.bcw2.slotsync.cp.session.SessionService;
import top.bcw2.slotsync.cp.token.TokenRepository;
import top.bcw2.slotsync.oauth.CidScopes;
import top.bcw2.slotsync.policy.CidPolicy;
import top.bcw2.slotsync.policy.PolicySpecV1;
import top.bcw2.slotsync.policy.PolicyValidationException;
import top.bcw2.slotsync.storage.SlotMeta;
import top.bcw2.slotsync.storage.SlotPage;
import top.bcw2.slotsync.storage.SlotStorage;

/// cid 生命周期与策略（control-plane-v1.md §3）。
///
/// 创建是「cid + 完整策略」的原子写；删除在同一个 cp 事务里删命名空间、吊销全部授权、
/// 写 cid 级墓碑，事务提交后再失效会话（HttpSession 不参与数据库事务）。
@Service
public class ClientService {

    private static final int STATS_PAGE = 1000;

    private final ClientRepository clients;

    private final TokenRepository tokens;

    private final TombstoneRepository tombstones;

    private final SessionService sessions;

    private final TransactionTemplate tx;

    private final SlotStorage storage;

    private final PolicySpecV1 policySpec;

    private final ObjectMapper objectMapper;

    public ClientService(ClientRepository clients, TokenRepository tokens, TombstoneRepository tombstones,
            SessionService sessions, TransactionTemplate cpTransactionTemplate, SlotStorage storage,
            ObjectMapper objectMapper) {
        this.clients = clients;
        this.tokens = tokens;
        this.tombstones = tombstones;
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

    /// 供授权确认页判断是否需要按页面策略新建 cid。
    public boolean exists(String userId, String cid) {
        return this.clients.exists(userId, cid);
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

    /// 删除 cid：删命名空间 + 吊销全部授权 + 写墓碑同一事务；随后失效全部会话。
    public void delete(String userId, String cid) {
        boolean[] found = { false };
        this.tx.executeWithoutResult(status -> {
            if (!this.clients.delete(userId, cid)) {
                throw ApiException.notFound("cid does not exist");
            }
            found[0] = true;
            this.tokens.deleteAll(userId);
            this.tombstones.insert(userId, cid);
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

    private ClientStats stats(String userId, String cid) {
        long total = 0;
        long bytes = 0;
        int offset = 0;
        while (true) {
            SlotPage page = this.storage.list(userId, cid, offset, STATS_PAGE);
            total = page.total();
            for (SlotMeta slot : page.items()) {
                bytes += slot.size();
            }
            offset += STATS_PAGE;
            if (offset >= total) {
                break;
            }
        }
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