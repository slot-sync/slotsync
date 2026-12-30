package top.bcw2.slotsync.oauth;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsent;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import top.bcw2.slotsync.cp.ApiException;
import top.bcw2.slotsync.cp.client.ClientService;

/// RFC 8628 device authorization: start a request, let an authenticated user
/// approve it on another device, and let the original device poll the result.
@Service
public class DeviceAuthorizationService {
    public static final Duration DEFAULT_EXPIRY = Duration.ofMinutes(10);
    public static final Duration DEFAULT_INTERVAL = Duration.ofSeconds(5);
    private static final String USER_CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    public record Start(String deviceCode, String userCode, String verificationUri,
            String verificationUriComplete, int expiresIn, int interval) {
    }

    public record Pending(String userCode, String clientName, List<ConsentService.CidPermission> permissions,
            Set<String> previouslyGranted, String policy) {
    }

    public record Poll(DeviceAuthorizationRepository.DeviceAuthorization authorization, boolean slowDown) {
    }

    public static class DeviceFlowException extends RuntimeException {
        private final HttpStatus status;
        private final String error;

        public DeviceFlowException(HttpStatus status, String error, String message) {
            super(message);
            this.status = status;
            this.error = error;
        }

        public HttpStatus status() {
            return this.status;
        }

        public String error() {
            return this.error;
        }
    }

    private final DeviceAuthorizationRepository repository;
    private final RegisteredClientRepository clients;
    private final OAuth2AuthorizationConsentService consents;
    private final ClientService namespaces;
    private final SecureRandom random = new SecureRandom();

    public DeviceAuthorizationService(DeviceAuthorizationRepository repository,
            RegisteredClientRepository clients, OAuth2AuthorizationConsentService consents,
            ClientService namespaces) {
        this.repository = repository;
        this.clients = clients;
        this.consents = consents;
        this.namespaces = namespaces;
    }

    public Start start(String clientId, Collection<String> requested, String verificationBase) {
        RegisteredClient client = this.clients.findByClientId(clientId);
        if (client == null) throw badRequest("invalid_client", "Unknown client_id");
        if (!client.getAuthorizationGrantTypes().contains(DeviceGrant.GRANT_TYPE)) {
            throw badRequest("unauthorized_client", "Client is not registered for the device_code grant");
        }
        Set<String> scopes = new LinkedHashSet<>();
        if (requested != null) {
            for (String scope : requested) {
                if (!CidScopes.isValid(scope)) throw badRequest("invalid_scope", "Unsupported scope: " + scope);
                scopes.add(scope);
            }
        }
        if (scopes.isEmpty()) throw badRequest("invalid_scope", "At least one cid scope is required");
        ScopeTemplate template = ScopeTemplate.of(client);
        if (template != null) {
            for (String scope : scopes) {
                if (!template.allows(scope)) {
                    throw badRequest("invalid_scope", "Scope is not allowed by the client's scope template: " + scope);
                }
            }
        }

        String deviceCode = randomSecret();
        String userCode = randomUserCode();
        Instant now = Instant.now();
        this.repository.insert(hash(deviceCode), userCode, clientId, scopes, null, now, now.plus(DEFAULT_EXPIRY));
        String verificationUri = verificationBase + "/device";
        String complete = verificationUri + "?code=" + formatUserCode(userCode);
        return new Start(deviceCode, userCode, verificationUri, complete,
                (int) DEFAULT_EXPIRY.toSeconds(), (int) DEFAULT_INTERVAL.toSeconds());
    }

    public Pending pending(String rawUserCode, String username) {
        DeviceAuthorizationRepository.DeviceAuthorization device = pendingDevice(rawUserCode);
        RegisteredClient client = this.clients.findByClientId(device.clientId());
        if (client == null) throw badRequest("invalid_client", "Unknown client_id");
        OAuth2AuthorizationConsent previous = this.consents.findById(client.getId(), username);
        Set<String> granted = previous == null ? Set.of() : previous.getScopes();
        List<ConsentService.CidPermission> permissions = permissions(device.requestedScopes(), granted,
                existingCids(username, device.requestedScopes()));
        return new Pending(formatUserCode(rawUserCode), client.getClientName(), permissions, granted, device.policy());
    }

    public void approve(String rawUserCode, Collection<String> selected, String policy, String username) {
        DeviceAuthorizationRepository.DeviceAuthorization device = pendingDevice(rawUserCode);
        Set<String> approved = new LinkedHashSet<>();
        if (selected != null) {
            for (String scope : selected) {
                if (!device.requestedScopes().contains(scope)) {
                    throw badRequest("invalid_scope", "Scope was not requested: " + scope);
                }
                approved.add(scope);
            }
        }
        if (approved.isEmpty()) throw badRequest("invalid_scope", "Select at least one permission");
        ensureClients(username, approved, policy);
        RegisteredClient client = this.clients.findByClientId(device.clientId());
        OAuth2AuthorizationConsent.Builder consentBuilder = OAuth2AuthorizationConsent.withId(client.getId(), username);
        approved.forEach(consentBuilder::scope);
        this.consents.save(consentBuilder.build());
        if (!this.repository.decide(device.id(), DeviceAuthorizationRepository.Status.APPROVED,
                username, approved)) {
            throw badRequest("invalid_request", "This device request was already decided");
        }
    }

    public void deny(String rawUserCode, String username) {
        DeviceAuthorizationRepository.DeviceAuthorization device = pendingDevice(rawUserCode);
        if (!this.repository.decide(device.id(), DeviceAuthorizationRepository.Status.DENIED,
                username, Set.of())) {
            throw badRequest("invalid_request", "This device request was already decided");
        }
    }

    /// Polling returns the current record and whether the caller must slow down.
    /// Errors that are part of RFC 8628 are translated by the token provider.
    public Poll poll(String clientId, String deviceCode) {
        DeviceAuthorizationRepository.DeviceAuthorization device = this.repository
                .findByDeviceCodeHash(hash(deviceCode))
                .orElseThrow(() -> badRequest("invalid_grant", "Unknown device_code"));
        if (!device.clientId().equals(clientId)) throw badRequest("invalid_grant", "client_id mismatch");
        Instant now = Instant.now();
        boolean slowDown = device.lastPollAt() != null
                && now.isBefore(device.lastPollAt().plus(DEFAULT_INTERVAL));
        if (!slowDown) this.repository.recordPoll(device.id(), now);
        return new Poll(device, slowDown);
    }

    private DeviceAuthorizationRepository.DeviceAuthorization pendingDevice(String rawUserCode) {
        DeviceAuthorizationRepository.DeviceAuthorization device = this.repository
                .findByUserCode(normalizeUserCode(rawUserCode))
                .orElseThrow(() -> badRequest("invalid_request", "Unknown or expired user code"));
        if (device.status() != DeviceAuthorizationRepository.Status.PENDING || device.isExpired(Instant.now())) {
            throw badRequest("expired_token", "This device request is no longer pending");
        }
        return device;
    }

    private List<ConsentService.CidPermission> permissions(Set<String> requested, Set<String> granted,
            Set<String> existing) {
        List<ConsentService.CidPermission> result = new ArrayList<>();
        for (var entry : CidScopes.groupByCid(requested).entrySet()) {
            String cid = entry.getKey();
            Set<String> scopes = entry.getValue();
            result.add(new ConsentService.CidPermission(cid, scopes.contains(CidScopes.read(cid)),
                    scopes.contains(CidScopes.write(cid)), granted.contains(CidScopes.read(cid)),
                    granted.contains(CidScopes.write(cid)), existing.contains(cid)));
        }
        return result;
    }

    private Set<String> existingCids(String username, Set<String> requested) {
        Set<String> result = new LinkedHashSet<>();
        for (String cid : CidScopes.groupByCid(requested).keySet()) {
            if (this.namespaces.exists(username, cid)) result.add(cid);
        }
        return result;
    }

    private void ensureClients(String username, Set<String> approved, String policy) {
        List<String> missing = new ArrayList<>();
        for (String cid : CidScopes.groupByCid(approved).keySet()) {
            if (!this.namespaces.exists(username, cid)) missing.add(cid);
        }
        if (!missing.isEmpty() && !StringUtils.hasText(policy)) {
            throw badRequest("invalid_request", "A complete policy JSON is required for a new cid");
        }
        for (String cid : missing) {
            try {
                this.namespaces.create(username, cid, policy);
            } catch (ApiException ex) {
                if (ex.status() != HttpStatus.CONFLICT) throw ex;
            }
        }
    }

    public static String normalizeUserCode(String value) {
        if (value == null) return "";
        return value.replace("-", "").replace(" ", "").toUpperCase(java.util.Locale.ROOT);
    }

    public static String formatUserCode(String value) {
        String normalized = normalizeUserCode(value);
        return normalized.length() == 8 ? normalized.substring(0, 4) + "-" + normalized.substring(4) : normalized;
    }

    public static String hash(String deviceCode) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(deviceCode.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String randomSecret() {
        byte[] bytes = new byte[32];
        this.random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private String randomUserCode() {
        StringBuilder code = new StringBuilder(8);
        for (int index = 0; index < 8; index += 1) {
            code.append(USER_CODE_ALPHABET.charAt(this.random.nextInt(USER_CODE_ALPHABET.length())));
        }
        return code.toString();
    }

    private static DeviceFlowException badRequest(String error, String message) {
        return new DeviceFlowException(HttpStatus.BAD_REQUEST, error, message);
    }

    public Start start(String clientId, Collection<String> requested, String verificationBase, String policy) {
        Start start = start(clientId, requested, verificationBase);
        if (StringUtils.hasText(policy)) {
            this.repository.findByDeviceCodeHash(hash(start.deviceCode())).ifPresent(device ->
                    this.repository.attachPolicy(device.id(), policy));
        }
        return start;
    }
}
