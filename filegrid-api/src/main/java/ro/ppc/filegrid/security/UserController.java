package ro.ppc.filegrid.security;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import ro.ppc.filegrid.audit.AuditService;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.config.FileGridProperties;

import java.util.List;
import java.util.Map;

/** User administration. Everything under /api/v1/users is ADMIN-only (see SecurityConfig). */
@RestController
@RequestMapping("/api/v1/users")
public class UserController {

    public record CreateUser(@NotBlank String username, @NotBlank String password, String role) {}

    public record NewPassword(@NotBlank String password) {}

    public record NewRole(@NotBlank String role) {}

    public record Enabled(boolean enabled) {}

    private final UserService users;
    private final AuditService audit;
    private final String bootstrapAdmin;

    public UserController(UserService users, AuditService audit, FileGridProperties props) {
        this.users = users;
        this.audit = audit;
        this.bootstrapAdmin = props.security().adminUsername();
    }

    @GetMapping
    public List<UserService.UserView> list() {
        return users.list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public UserService.UserView create(@Valid @RequestBody CreateUser req) {
        Actor.RequestActor who = Actor.current();
        String role = req.role() == null || req.role().isBlank() ? "FIELD" : req.role().toUpperCase();
        UserService.UserView u = users.create(req.username(), req.password(), role, who.username(), bootstrapAdmin);
        auditQuietly(who, "USER_CREATE", Map.of("user", u.username(), "role", u.role()));
        return u;
    }

    @PutMapping("/{username}/role")
    public Map<String, Object> changeRole(@PathVariable String username, @Valid @RequestBody NewRole req) {
        if (username.equalsIgnoreCase(Actor.username())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SELF_ROLE_CHANGE", "You cannot change your own role");
        }
        String role = req.role().trim().toUpperCase();
        users.setRole(username, role);
        auditQuietly(Actor.current(), "USER_ROLE_CHANGE", Map.of("user", username, "role", role));
        return Map.of("username", username, "role", role);
    }

    @PutMapping("/{username}/password")
    public Map<String, Object> resetPassword(@PathVariable String username, @Valid @RequestBody NewPassword req) {
        users.setPassword(username, req.password());
        auditQuietly(Actor.current(), "USER_PASSWORD_RESET", Map.of("user", username));
        return Map.of("username", username, "passwordChanged", true);
    }

    @PutMapping("/{username}/enabled")
    public Map<String, Object> setEnabled(@PathVariable String username, @RequestBody Enabled req) {
        if (username.equalsIgnoreCase(Actor.username())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SELF_DISABLE", "You cannot disable your own account");
        }
        users.setEnabled(username, req.enabled());
        auditQuietly(Actor.current(), req.enabled() ? "USER_ENABLE" : "USER_DISABLE", Map.of("user", username));
        return Map.of("username", username, "enabled", req.enabled());
    }

    @DeleteMapping("/{username}")
    public Map<String, Object> delete(@PathVariable String username) {
        if (username.equalsIgnoreCase(Actor.username())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SELF_DELETE", "You cannot delete your own account");
        }
        users.delete(username);
        auditQuietly(Actor.current(), "USER_DELETE", Map.of("user", username));
        return Map.of("username", username, "deleted", true);
    }

    private void auditQuietly(Actor.RequestActor actor, String action, Map<String, Object> details) {
        try {
            audit.record(actor, action, null, null, "SUCCESS", details);
        } catch (RuntimeException ignored) {
            // audit failures are already logged loudly by AuditService
        }
    }
}
