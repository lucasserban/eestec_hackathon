package ro.ppc.filegrid.security;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ro.ppc.filegrid.audit.AuditService;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.common.Hashing;
import ro.ppc.filegrid.config.FileGridProperties;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private static final int MAX_FAILURES = 10;
    private static final long WINDOW_MS = 5 * 60_000;

    public record LoginRequest(@NotBlank String username, @NotBlank String password) {}

    public record LoginResponse(String token, Instant expiresAt, String username, List<String> roles) {}

    private final TokenService tokens;
    private final AuditService audit;
    private final String adminUser;
    private final String adminPassword;
    private final Map<String, Deque<Long>> failures = new ConcurrentHashMap<>();

    private final UserService users;

    public AuthController(TokenService tokens, AuditService audit, FileGridProperties props, UserService users) {
        this.users = users;
        this.tokens = tokens;
        this.audit = audit;
        this.adminUser = props.security().adminUsername();
        this.adminPassword = props.security().adminPassword();
    }

    @PostMapping("/login")
    public LoginResponse login(@Valid @RequestBody LoginRequest req) {
        Actor.RequestActor who = Actor.current();
        String ip = who.clientIp() == null ? "unknown" : who.clientIp();
        if (tooManyFailures(ip)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_ATTEMPTS",
                    "Too many failed logins from this address; try again in a few minutes");
        }
        boolean adminConfigured = adminPassword != null && !adminPassword.isBlank();
        boolean ok = adminConfigured
                && (Hashing.constantTimeEquals(adminUser, req.username())
                & Hashing.constantTimeEquals(adminPassword, req.password()));
        if (!ok) {
            // Not the bootstrap admin: try the users table (role USER or ADMIN).
            var dbUser = users.authenticate(req.username(), req.password());
            if (dbUser.isPresent()) {
                failures.remove(ip);
                String name = dbUser.get().username();
                List<String> dbRoles = List.of(dbUser.get().role());
                TokenService.IssuedToken t = tokens.issueSession(name, dbRoles);
                auditQuietly(new Actor.RequestActor(name, who.clientIp(), java.util.Set.of("ROLE_" + dbUser.get().role())),
                        "SUCCESS", Map.of());
                return new LoginResponse(t.token(), t.expiresAt(), name, dbRoles);
            }
            if (!adminConfigured && !users.hasAnyUser()) {
                throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "LOGIN_DISABLED",
                        "ADMIN_PASSWORD is not configured — run ./start.sh to generate .env");
            }
            Deque<Long> q = failures.computeIfAbsent(ip, k -> new ArrayDeque<>());
            synchronized (q) {
                q.addLast(System.currentTimeMillis());
            }
            auditQuietly(new Actor.RequestActor(req.username(), who.clientIp(), java.util.Set.of()), "FAILURE",
                    Map.of("reason", "bad credentials"));
            throw new ApiException(HttpStatus.UNAUTHORIZED, "BAD_CREDENTIALS", "Invalid username or password");
        }
        failures.remove(ip);
        List<String> roles = List.of("ADMIN");
        TokenService.IssuedToken t = tokens.issueSession(adminUser, roles);
        auditQuietly(new Actor.RequestActor(adminUser, who.clientIp(), java.util.Set.of("ROLE_ADMIN")), "SUCCESS", Map.of());
        return new LoginResponse(t.token(), t.expiresAt(), adminUser, roles);
    }

    @GetMapping("/me")
    public Map<String, Object> me() {
        return Map.of("username", Actor.username(), "roles", Actor.roles());
    }

    /** Login auditing is best-effort: an audit outage must not lock operators out. */
    private void auditQuietly(Actor.RequestActor actor, String status, Map<String, Object> details) {
        try {
            audit.record(actor, "LOGIN", null, null, status, details);
        } catch (RuntimeException ignored) {
            // already logged loudly by AuditService
        }
    }

    private boolean tooManyFailures(String ip) {
        Deque<Long> q = failures.get(ip);
        if (q == null) return false;
        synchronized (q) {
            long cutoff = System.currentTimeMillis() - WINDOW_MS;
            while (!q.isEmpty() && q.peekFirst() < cutoff) q.pollFirst();
            return q.size() >= MAX_FAILURES;
        }
    }
}
