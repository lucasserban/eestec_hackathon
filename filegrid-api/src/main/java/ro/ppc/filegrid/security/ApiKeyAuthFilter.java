package ro.ppc.filegrid.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import ro.ppc.filegrid.common.Hashing;

import java.io.IOException;
import java.util.List;

/**
 * Machine authentication for smart meters / field devices via {@code X-API-Key}.
 * Grants ROLE_INGEST only. Not a Spring bean on purpose (it must run inside the
 * security chain, not as a second servlet filter).
 */
public class ApiKeyAuthFilter extends OncePerRequestFilter {

    public static final String HEADER = "X-API-Key";
    public static final String PRINCIPAL = "smart-meter-gateway";

    private final String apiKey;
    private final ObjectMapper mapper;

    public ApiKeyAuthFilter(String apiKey, ObjectMapper mapper) {
        this.apiKey = apiKey;
        this.mapper = mapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String presented = request.getHeader(HEADER);
        if (presented != null) {
            if (apiKey == null || apiKey.isBlank() || !Hashing.constantTimeEquals(apiKey, presented.trim())) {
                SecurityConfig.writeProblem(response, mapper, HttpServletResponse.SC_UNAUTHORIZED,
                        "INVALID_API_KEY", "The X-API-Key header is not valid");
                return;
            }
            SecurityContext ctx = SecurityContextHolder.createEmptyContext();
            ctx.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                    PRINCIPAL, null, List.of(new SimpleGrantedAuthority("ROLE_INGEST"))));
            SecurityContextHolder.setContext(ctx);
        }
        chain.doFilter(request, response);
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }
}
