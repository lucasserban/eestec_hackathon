package ro.ppc.filegrid.security;

import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;
import ro.ppc.filegrid.config.FileGridProperties;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class TokenService {

    public record IssuedToken(String token, Instant expiresAt) {}

    private final JwtEncoder encoder;
    private final Duration sessionTtl;
    private final Duration ticketTtl;

    public TokenService(JwtEncoder encoder, FileGridProperties props) {
        this.encoder = encoder;
        this.sessionTtl = props.security().tokenTtl();
        this.ticketTtl = props.security().downloadTicketTtl();
    }

    public IssuedToken issueSession(String username, List<String> roles) {
        return issue(username, roles, sessionTtl, Map.of());
    }

    /** Short-lived token that can only download one specific file. */
    public IssuedToken issueDownloadTicket(String username, UUID fileId) {
        return issue(username, List.of("DOWNLOAD"), ticketTtl, Map.of("fid", fileId.toString(), "scope", "download"));
    }

    private IssuedToken issue(String subject, List<String> roles, Duration ttl, Map<String, Object> extra) {
        Instant now = Instant.now();
        Instant exp = now.plus(ttl);
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer("filegrid-ppc")
                .subject(subject)
                .issuedAt(now)
                .expiresAt(exp)
                .id(UUID.randomUUID().toString())
                .claim("roles", roles)
                .claims(c -> c.putAll(extra))
                .build();
        String token = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
        return new IssuedToken(token, exp);
    }
}
