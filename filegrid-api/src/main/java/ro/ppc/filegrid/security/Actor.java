package ro.ppc.filegrid.security;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Set;
import java.util.stream.Collectors;

/**
 * Who is calling, captured on the request thread. Pass the {@link RequestActor}
 * explicitly into async work (security context is thread-bound).
 */
public final class Actor {

    private Actor() {}

    public record RequestActor(String username, String clientIp, Set<String> roles) {
        public boolean has(String role) { return roles.contains("ROLE_" + role); }

        public static RequestActor system(String name) {
            return new RequestActor(name, null, Set.of("ROLE_ADMIN"));
        }
    }

    public static RequestActor current() {
        return new RequestActor(username(), clientIp(), roles());
    }

    public static String username() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null) return "anonymous";
        if (a instanceof JwtAuthenticationToken j) return j.getToken().getSubject();
        return a.getName();
    }

    public static Set<String> roles() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a == null) return Set.of();
        return a.getAuthorities().stream().map(GrantedAuthority::getAuthority).collect(Collectors.toSet());
    }

    /** File id a download ticket is scoped to, or null for a normal session token. */
    public static String downloadTicketFileId() {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a instanceof JwtAuthenticationToken j) return j.getToken().getClaimAsString("fid");
        return null;
    }

    public static String clientIp() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes sra) {
            HttpServletRequest req = sra.getRequest();
            return req.getRemoteAddr();
        }
        return null;
    }
}
