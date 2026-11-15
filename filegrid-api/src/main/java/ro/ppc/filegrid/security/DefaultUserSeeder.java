package ro.ppc.filegrid.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.config.FileGridProperties;

/**
 * Creates the default accounts listed in {@code DEFAULT_USERS} at startup, e.g.
 * {@code denis:FIELD:secret1,lucas:DISPATCH:secret2}. The passwords are generated
 * by start.sh into the git-ignored .env, so none is ever stored in the repository.
 *
 * <p>Idempotent and safe with several replicas starting at once: a user that
 * already exists is left untouched (so a password changed in the Users tab
 * survives restarts), and the unique index settles any race.
 */
@Component
public class DefaultUserSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DefaultUserSeeder.class);

    private final UserService users;
    private final String adminUsername;
    private final String spec;

    public DefaultUserSeeder(UserService users, FileGridProperties props, @Value("${DEFAULT_USERS:}") String spec) {
        this.users = users;
        this.adminUsername = props.security().adminUsername();
        this.spec = spec == null ? "" : spec;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            seed();
        } catch (RuntimeException e) {
            // Never block the API from starting because of a default account.
            log.warn("Default users were not seeded: {}", e.getMessage());
        }
    }

    void seed() {
        for (String entry : spec.split(",")) {
            if (entry.isBlank()) continue;
            String[] p = entry.trim().split(":", 3);   // the password may itself contain ':'
            if (p.length != 3) {
                log.warn("Ignoring a malformed DEFAULT_USERS entry (expected user:ROLE:password)");
                continue;
            }
            String username = p[0].trim();
            String role = p[1].trim().toUpperCase();
            try {
                users.create(username, p[2], role, "system", adminUsername);
                log.info("Default user '{}' ({}) created", username, role);
            } catch (ApiException e) {
                if (e.status() == HttpStatus.CONFLICT) {
                    log.debug("Default user '{}' already exists, left unchanged", username);
                } else {
                    // The message never contains the password.
                    log.warn("Default user '{}' not created: {}", username, e.getMessage());
                }
            }
        }
    }
}
