package top.bcw2.slotsync.cp.sharing;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.account.UserAccount;
import top.bcw2.slotsync.cp.account.UserRepository;
import top.bcw2.slotsync.cp.client.ClientRepository;

/// Owner-facing sharing operations. Policy changes, namespace deletion and share
/// administration intentionally remain owner-only.
@Service
public class SharingService {
    public record ShareInput(String email, String clientId, String sidPrefix, boolean read,
            boolean write, boolean delete) {
    }

    private final ShareRepository shares;
    private final UserRepository users;
    private final ClientRepository clients;
    private final TransactionTemplate tx;

    public SharingService(ShareRepository shares, UserRepository users, ClientRepository clients,
            TransactionTemplate cpTransactionTemplate) {
        this.shares = shares;
        this.users = users;
        this.clients = clients;
        this.tx = cpTransactionTemplate;
    }

    public List<ShareRepository.Share> outgoing(String ownerId, String cid) {
        requireOwnedCid(ownerId, cid);
        return this.shares.outgoing(ownerId, cid);
    }

    public List<ShareRepository.Share> incoming(String granteeId) {
        return this.shares.incoming(granteeId);
    }

    public ShareRepository.Share grant(String ownerId, String cid, ShareInput input) {
        requireOwnedCid(ownerId, cid);
        if (input == null || input.email() == null || input.email().isBlank()) {
            throw ApiException.invalid("grantee email is required");
        }
        String email = input.email().trim().toLowerCase(Locale.ROOT);
        UserAccount grantee = this.users.findByNormalizedEmail(email)
                .orElseThrow(() -> ApiException.notFound("grantee is not a registered user"));
        if (ownerId.equals(grantee.id())) throw ApiException.invalid("a cid cannot be shared with its owner");
        String clientId = bounded(input.clientId(), 255, "client_id");
        String prefix = bounded(input.sidPrefix(), 128, "sid_prefix");
        boolean write = input.write();
        boolean delete = input.delete();
        // Write/delete include read so optimistic concurrency and owner attribution
        // never require a second, surprising grant.
        boolean read = input.read() || write || delete;
        if (!read) throw ApiException.invalid("at least one permission is required");
        Instant now = Instant.now();
        String id = UUID.randomUUID().toString();
        return this.tx.execute(status -> {
            String storedId = id;
            try {
                this.shares.insert(id, ownerId, cid, grantee.id(), clientId, prefix, read, write, delete, now);
            } catch (DuplicateKeyException ex) {
                this.shares.update(ownerId, cid, grantee.id(), clientId, prefix, read, write, delete, now);
                storedId = this.shares.outgoing(ownerId, cid).stream()
                        .filter(s -> s.granteeId().equals(grantee.id()) && s.clientId().equals(clientId)
                                && s.sidPrefix().equals(prefix))
                        .map(ShareRepository.Share::id).findFirst()
                        .orElseThrow(() -> ApiException.conflict("share could not be updated"));
            }
            this.shares.audit("GRANT", ownerId, ownerId, cid, grantee.id(), emptyToNull(clientId),
                    emptyToNull(prefix), null, null);
            String resultId = storedId;
            return this.shares.outgoing(ownerId, cid).stream().filter(s -> s.id().equals(resultId)).findFirst()
                    .orElseThrow(() -> ApiException.conflict("share could not be saved"));
        });
    }

    public void revoke(String ownerId, String cid, String shareId) {
        requireOwnedCid(ownerId, cid);
        this.tx.executeWithoutResult(status -> {
            ShareRepository.Share share = this.shares.findOwned(shareId, ownerId, cid)
                    .orElseThrow(() -> ApiException.notFound("share does not exist"));
            if (!this.shares.delete(shareId, ownerId, cid)) {
                throw ApiException.notFound("share does not exist");
            }
            this.shares.audit("REVOKE", ownerId, ownerId, cid, share.granteeId(),
                    emptyToNull(share.clientId()), emptyToNull(share.sidPrefix()), null, null);
        });
    }

    public List<ShareRepository.Audit> audit(String ownerId, String cid) {
        requireOwnedCid(ownerId, cid);
        return this.shares.audit(ownerId, cid, 200);
    }

    private void requireOwnedCid(String ownerId, String cid) {
        if (!this.clients.exists(ownerId, cid)) throw ApiException.notFound("cid does not exist");
    }

    private static String bounded(String value, int max, String name) {
        String normalized = value == null ? "" : value.trim();
        if (normalized.length() > max) throw ApiException.invalid(name + " is too long");
        return normalized;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
