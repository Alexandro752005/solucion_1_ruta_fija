package pe.rutafija.identity.api;

import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import pe.rutafija.identity.application.PasswordRecoveryService;
import pe.rutafija.identity.application.PasswordRecoveryService.Platform;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/auth/password-recovery")
public class PasswordRecoveryController {
    private final PasswordRecoveryService service;

    public PasswordRecoveryController(PasswordRecoveryService service) {
        this.service = service;
    }

    @PostMapping("/request")
    public ResponseEntity<RequestAccepted> request(@Valid @RequestBody StartRequest input, HttpServletRequest request) {
        UUID challengeId = service.request(input.email(), Platform.valueOf(input.platform()), connectionPeer(request));
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(new RequestAccepted(challengeId));
    }

    @PostMapping("/verify")
    public ResponseEntity<Verified> verify(@Valid @RequestBody VerifyRequest input, HttpServletRequest request) {
        String token = service.verify(input.challengeId(), input.code(), connectionPeer(request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Verified(token));
    }

    @PostMapping("/reset")
    public ResponseEntity<Void> reset(@Valid @RequestBody ResetRequest input, HttpServletRequest request) {
        service.reset(input.challengeId(), input.resetToken(), input.newPassword(), connectionPeer(request));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private static String connectionPeer(ServletRequest request) {
        // ForwardedHeaderFilter wraps getRemoteAddr based on HTTP headers. Use the socket peer.
        while (request instanceof ServletRequestWrapper wrapper) {
            request = wrapper.getRequest();
        }
        return request.getRemoteAddr();
    }

    record StartRequest(
            @NotBlank @Email @Size(max = 180) String email,
            @NotNull @Pattern(regexp = "CRM|MOBILE") String platform
    ) { }

    record RequestAccepted(UUID challengeId) { }

    record VerifyRequest(@NotNull UUID challengeId, String code) { }

    record Verified(String resetToken) { }

    record ResetRequest(@NotNull UUID challengeId, String resetToken, String newPassword) { }
}
