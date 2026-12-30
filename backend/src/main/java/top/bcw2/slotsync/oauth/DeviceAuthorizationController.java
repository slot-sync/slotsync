package top.bcw2.slotsync.oauth;

import java.security.Principal;
import java.util.Collection;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

/// RFC 8628 start endpoint plus the authenticated second-device approval API.
@RestController
public class DeviceAuthorizationController {
    private final DeviceAuthorizationService devices;

    public DeviceAuthorizationController(DeviceAuthorizationService devices) {
        this.devices = devices;
    }

    @PostMapping(path = DeviceGrant.DEVICE_AUTHORIZATION_ENDPOINT,
            consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public Map<String, Object> start(@RequestParam("client_id") String clientId,
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) String policy,
            HttpServletRequest request) {
        Collection<String> scopes = scope == null || scope.isBlank()
                ? java.util.List.of() : java.util.Arrays.asList(scope.trim().split("\\s+"));
        String base = ServletUriComponentsBuilder.fromContextPath(request).build().toUriString();
        DeviceAuthorizationService.Start start = this.devices.start(clientId, scopes, base, policy);
        return Map.of("device_code", start.deviceCode(), "user_code",
                DeviceAuthorizationService.formatUserCode(start.userCode()),
                "verification_uri", start.verificationUri(),
                "verification_uri_complete", start.verificationUriComplete(),
                "expires_in", start.expiresIn(), "interval", start.interval());
    }

    @GetMapping("/cp/v1/device/authorization")
    public DeviceAuthorizationService.Pending pending(@RequestParam("user_code") String userCode,
            Principal principal) {
        return this.devices.pending(userCode, principal.getName());
    }

    public record Decision(String user_code, java.util.Set<String> scopes, String policy) {
    }

    @PostMapping("/cp/v1/device/authorization/approve")
    public Map<String, String> approve(@RequestBody Decision decision, Principal principal) {
        this.devices.approve(decision.user_code(), decision.scopes(), decision.policy(), principal.getName());
        return Map.of("status", "approved");
    }

    @PostMapping("/cp/v1/device/authorization/deny")
    public Map<String, String> deny(@RequestBody Decision decision, Principal principal) {
        this.devices.deny(decision.user_code(), principal.getName());
        return Map.of("status", "denied");
    }

    @ExceptionHandler(DeviceAuthorizationService.DeviceFlowException.class)
    public ResponseEntity<Map<String, String>> error(DeviceAuthorizationService.DeviceFlowException error) {
        return ResponseEntity.status(error.status())
                .body(Map.of("error", error.error(), "error_description", error.getMessage()));
    }
}
