package ro.ppc.filegrid.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import ro.ppc.filegrid.config.FileGridProperties;
import ro.ppc.filegrid.trace.TraceContext;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Stateless security:
 * <ul>
 *   <li>UI users: HS256 JWT (POST /api/v1/auth/login) with role ADMIN;</li>
 *   <li>smart meters / field devices: {@code X-API-Key} with role INGEST
 *       (may only POST meter readings and fault records);</li>
 *   <li>browser downloads: 2-minute JWT "download ticket" scoped to one file id,
 *       accepted as {@code ?access_token=} only on the file content endpoint.</li>
 * </ul>
 * TLS is terminated at the gateway; storages are unreachable from outside.
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);
    private static final Pattern CONTENT_PATH = Pattern.compile("^/api/v1/files/[^/]+/content$");

    @Bean
    public SecretKey jwtSigningKey(FileGridProperties props) {
        String secret = props.security().jwtSecret();
        byte[] key;
        if (secret == null || secret.isBlank()) {
            key = new byte[48];
            new SecureRandom().nextBytes(key);
            log.warn("JWT_SECRET not set — using an ephemeral random key (tokens will not survive restarts or work across replicas)");
        } else {
            try {
                key = Base64.getDecoder().decode(secret.trim());
            } catch (IllegalArgumentException e) {
                key = secret.getBytes(StandardCharsets.UTF_8);
            }
            if (key.length < 32) throw new IllegalStateException("JWT_SECRET must be at least 32 bytes");
        }
        return new SecretKeySpec(key, "HmacSHA256");
    }

    @Bean
    public JwtDecoder jwtDecoder(SecretKey jwtSigningKey) {
        return NimbusJwtDecoder.withSecretKey(jwtSigningKey).macAlgorithm(MacAlgorithm.HS256).build();
    }

    @Bean
    public JwtEncoder jwtEncoder(SecretKey jwtSigningKey) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(jwtSigningKey));
    }

    @Bean
    public SecurityFilterChain apiSecurity(HttpSecurity http, FileGridProperties props, ObjectMapper mapper) throws Exception {
        AuthenticationEntryPoint entryPoint = (req, res, ex) ->
                writeProblem(res, mapper, HttpServletResponse.SC_UNAUTHORIZED, "UNAUTHENTICATED",
                        "Authentication required (Bearer token or X-API-Key)");
        AccessDeniedHandler denied = (req, res, ex) ->
                writeProblem(res, mapper, HttpServletResponse.SC_FORBIDDEN, "FORBIDDEN",
                        "Your credentials do not allow this operation");

        JwtGrantedAuthoritiesConverter authorities = new JwtGrantedAuthoritiesConverter();
        authorities.setAuthoritiesClaimName("roles");
        authorities.setAuthorityPrefix("ROLE_");
        JwtAuthenticationConverter jwtConverter = new JwtAuthenticationConverter();
        jwtConverter.setJwtGrantedAuthoritiesConverter(authorities);

        DefaultBearerTokenResolver headerResolver = new DefaultBearerTokenResolver();
        BearerTokenResolver resolver = request -> {
            String token = headerResolver.resolve(request);
            if (token != null) return token;
            if ("GET".equals(request.getMethod()) && CONTENT_PATH.matcher(request.getRequestURI()).matches()) {
                String t = request.getParameter("access_token");
                return t == null || t.isBlank() ? null : t;
            }
            return null;
        };

        http
                .csrf(c -> c.disable()) // stateless bearer-token API, no cookies
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(b -> b.disable())
                .formLogin(f -> f.disable())
                .logout(l -> l.disable())
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/prometheus", "/actuator/info").permitAll()
                        .requestMatchers("/api/v1/health", "/error").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/login").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/meter-readings").hasAnyRole("INGEST", "ADMIN")
                        .requestMatchers(HttpMethod.POST, "/api/v1/files").hasAnyRole("INGEST", "ADMIN", "DISPATCH", "FIELD", "USER")
                        .requestMatchers(HttpMethod.GET, "/api/v1/files/*/content").hasAnyRole("ADMIN", "DISPATCH", "FIELD", "USER", "DOWNLOAD")
                        // Field, Dispatch & Regular users: upload, search, download and verify files.
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/me", "/api/v1/metrics/overview",
                                "/api/v1/files", "/api/v1/files/stats", "/api/v1/files/*",
                                "/api/v1/files/*/verify", "/api/v1/files/*/audit",
                                "/api/v1/uploads/*", "/api/v1/traces/*").hasAnyRole("ADMIN", "DISPATCH", "FIELD", "USER")
                        .requestMatchers(HttpMethod.POST, "/api/v1/files/*/download-ticket", "/api/v1/uploads/init",
                                "/api/v1/uploads/*/complete", "/api/v1/files/*/verify").hasAnyRole("ADMIN", "DISPATCH", "FIELD", "USER")
                        .requestMatchers(HttpMethod.PATCH, "/api/v1/uploads/*/chunk").hasAnyRole("ADMIN", "DISPATCH", "FIELD", "USER")
                        .requestMatchers(HttpMethod.PUT, "/api/v1/uploads/*/chunks/*").hasAnyRole("ADMIN", "DISPATCH", "FIELD", "USER")
                        .requestMatchers(HttpMethod.DELETE, "/api/v1/uploads/*").hasAnyRole("ADMIN", "DISPATCH", "FIELD", "USER")
                        // Every signed-in user: live alert feed and the tickets assigned to them.
                        .requestMatchers(HttpMethod.GET, "/api/v1/alerts/mine", "/api/v1/alerts/stream")
                                .hasAnyRole("ADMIN", "DISPATCH", "FIELD", "USER")
                        .requestMatchers(HttpMethod.POST, "/api/v1/alerts/*/accept").hasAnyRole("ADMIN", "DISPATCH", "FIELD", "USER")
                        // Dispatch & Admin: Observability, Business & Grid intelligence, and manual/active Alerts.
                        .requestMatchers(HttpMethod.GET, "/api/v1/metrics/summary", "/api/v1/metrics/timeseries",
                                "/api/v1/analytics/**", "/api/v1/alerts", "/api/v1/alerts/**", "/api/v1/traces").hasAnyRole("ADMIN", "DISPATCH")
                        .requestMatchers(HttpMethod.POST, "/api/v1/alerts", "/api/v1/alerts/*/ack",
                                "/api/v1/alerts/*/assign", "/api/v1/alerts/*/resolve", "/api/v1/files/reconcile").hasAnyRole("ADMIN", "DISPATCH")
                        // Everything else (policies, chaos, simulator, benchmark, audit, users...) is admin-only.
                        .requestMatchers("/api/**").hasRole("ADMIN")
                        .anyRequest().denyAll())
                .oauth2ResourceServer(o -> o
                        .bearerTokenResolver(resolver)
                        .authenticationEntryPoint(entryPoint)
                        .accessDeniedHandler(denied)
                        .jwt(j -> j.jwtAuthenticationConverter(jwtConverter)))
                .exceptionHandling(e -> e.authenticationEntryPoint(entryPoint).accessDeniedHandler(denied))
                .addFilterBefore(new ApiKeyAuthFilter(props.security().apiKey(), mapper), BearerTokenAuthenticationFilter.class)
                .headers(h -> h.cacheControl(c -> { }));
        return http.build();
    }

    static void writeProblem(HttpServletResponse res, ObjectMapper mapper, int status, String code, String detail)
            throws java.io.IOException {
        if (res.isCommitted()) return;
        res.setStatus(status);
        res.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "https://filegrid.ppc.ro/problems/" + code.toLowerCase().replace('_', '-'));
        body.put("title", status == 401 ? "Unauthorized" : "Forbidden");
        body.put("status", status);
        body.put("detail", detail);
        body.put("code", code);
        String traceId = TraceContext.traceId();
        if (traceId != null) body.put("traceId", traceId);
        mapper.writeValue(res.getOutputStream(), body);
    }
}
