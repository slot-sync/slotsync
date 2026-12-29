package top.bcw2.slotsync.dp;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthentication;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import top.bcw2.slotsync.cp.sharing.ShareRepository;
import top.bcw2.slotsync.cp.sharing.ShareRepository.Permission;
import top.bcw2.slotsync.oauth.CidScopes;

/// Resolves the physical namespace owner for every request. A grant is never
/// cached in a token, so revocation affects the very next request.
@Service
public class SharingAccessService {
    public record Access(String ownerId, String actorId, String clientId, Set<String> sidPrefixes,
            boolean shared) {
        public boolean allows(String sid) {
            return sid != null && this.sidPrefixes.stream().anyMatch(sid::startsWith);
        }

        public boolean wholeCid() {
            return this.sidPrefixes.contains("");
        }
    }

    private final ShareRepository shares;
    private final CidChecker cids;
    private final RegisteredClientRepository registeredClients;

    public SharingAccessService(ShareRepository shares, CidChecker cids) {
        this(shares, cids, null);
    }

    @Autowired
    public SharingAccessService(ShareRepository shares, CidChecker cids, RegisteredClientRepository registeredClients) {
        this.shares = shares;
        this.cids = cids;
        this.registeredClients = registeredClients;
    }

    private SharingAccessService(CidChecker cids) {
        this.shares = null;
        this.cids = cids;
        this.registeredClients = null;
    }

    /// Keeps the original owner-only controller constructor useful for focused unit tests.
    public static SharingAccessService ownerOnly(CidChecker cids) {
        return new SharingAccessService(cids);
    }

    public Optional<Access> find(String cid, String sid, Permission permission) {
        return find(currentUser(), requestClientId(), requestedOwner(), cid, sid, permission);
    }

    public Optional<Access> find(String actorId, String clientId, String requestedOwner,
            String cid, String sid, Permission permission) {
        if (!CidScopes.isCid(cid)) return Optional.empty();
        if ((requestedOwner == null || requestedOwner.isBlank() || actorId.equals(requestedOwner))
                && this.cids.exists(actorId, cid)) {
            return Optional.of(new Access(actorId, actorId, clientId, Set.of(""), false));
        }
        if (this.shares == null) return Optional.empty();
        String ownerFilter = requestedOwner == null || requestedOwner.isBlank() ? null : requestedOwner;
        List<ShareRepository.AccessGrant> candidates = this.shares.access(actorId, clientId, cid, permission).stream()
                .filter(grant -> ownerFilter == null || grant.ownerId().equals(ownerFilter))
                .filter(grant -> sid == null || sid.startsWith(grant.sidPrefix()))
                .toList();
        Set<String> owners = new LinkedHashSet<>();
        candidates.forEach(grant -> owners.add(grant.ownerId()));
        if (owners.isEmpty()) return Optional.empty();
        if (owners.size() > 1) throw new AmbiguousShareException(cid);
        String owner = owners.iterator().next();
        Set<String> prefixes = new LinkedHashSet<>();
        candidates.forEach(grant -> prefixes.add(grant.sidPrefix()));
        return Optional.of(new Access(owner, actorId, clientId, Set.copyOf(prefixes), true));
    }

    public String quotaOwner(String cid) {
        String actor = currentUser();
        return find(cid, null, Permission.WRITE).map(Access::ownerId).orElse(actor);
    }

    public static String currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? "anonymous" : auth.getName();
    }

    private String requestClientId() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth instanceof BearerTokenAuthentication token) {
            Object clientId = token.getTokenAttributes().get("client_id");
            if (!(clientId instanceof String value)) return null;
            if (this.registeredClients != null) {
                RegisteredClient registered = this.registeredClients.findById(value);
                if (registered != null) return registered.getClientId();
            }
            return value;
        }
        return null;
    }

    private static String requestedOwner() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            HttpServletRequest request = attributes.getRequest();
            String owner = request.getHeader("X-SlotSync-Owner");
            return owner == null || owner.isBlank() ? null : owner.trim();
        }
        return null;
    }
}
