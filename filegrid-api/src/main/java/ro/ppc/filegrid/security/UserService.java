package ro.ppc.filegrid.security;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import ro.ppc.filegrid.common.ApiException;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/** UI users stored in {@code app_users} (BCrypt hashes). */
@Service
public class UserService {

    public static final List<String> ROLES = List.of("FIELD", "DISPATCH", "ADMIN", "USER");
    private static final Pattern USERNAME = Pattern.compile("^[A-Za-z0-9._-]{3,50}$");
    private static final int MIN_PASSWORD = 8;

    public record UserView(String username, String role, boolean enabled, Instant createdAt, String createdBy) {}

    public record Authenticated(String username, String role) {}

    private final JdbcTemplate jdbc;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(10);
    /** Compared against when the user does not exist, so timing does not reveal valid usernames. */
    private final String dummyHash = encoder.encode("filegrid-dummy-password");

    public UserService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Empty on unknown user, disabled user, wrong password, or database trouble. */
    public Optional<Authenticated> authenticate(String username, String password) {
        try {
            List<Object[]> rows = jdbc.query(
                    "SELECT username, password_hash, role, enabled FROM app_users WHERE lower(username) = lower(?)",
                    (rs, i) -> new Object[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getBoolean(4)},
                    username);
            if (rows.isEmpty()) {
                encoder.matches(password, dummyHash);
                return Optional.empty();
            }
            Object[] r = rows.get(0);
            boolean ok = encoder.matches(password, (String) r[1]) & (Boolean) r[3];
            return ok ? Optional.of(new Authenticated((String) r[0], (String) r[2])) : Optional.empty();
        } catch (DataAccessException e) {
            return Optional.empty();
        }
    }

    public boolean hasAnyUser() {
        try {
            Integer n = jdbc.queryForObject("SELECT count(*) FROM app_users", Integer.class);
            return n != null && n > 0;
        } catch (DataAccessException e) {
            return false;
        }
    }

    public List<UserView> list() {
        return jdbc.query("SELECT username, role, enabled, created_at, created_by FROM app_users ORDER BY created_at",
                (rs, i) -> new UserView(rs.getString(1), rs.getString(2), rs.getBoolean(3),
                        rs.getTimestamp(4).toInstant(), rs.getString(5)));
    }

    public UserView create(String username, String password, String role, String createdBy, String reservedAdminName) {
        if (username == null || !USERNAME.matcher(username).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_USERNAME",
                    "Username must be 3-50 characters: letters, digits, '.', '_' or '-'");
        }
        if (username.equalsIgnoreCase(reservedAdminName)) {
            throw new ApiException(HttpStatus.CONFLICT, "USER_EXISTS", "That username is reserved");
        }
        requirePassword(password);
        if (role == null || !ROLES.contains(role)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ROLE", "Role must be FIELD, DISPATCH or ADMIN");
        }
        try {
            jdbc.update("INSERT INTO app_users (username, password_hash, role, created_by) VALUES (?, ?, ?, ?)",
                    username, encoder.encode(password), role, createdBy);
        } catch (DuplicateKeyException e) {
            throw new ApiException(HttpStatus.CONFLICT, "USER_EXISTS", "A user named '" + username + "' already exists");
        }
        return list().stream().filter(u -> u.username().equals(username)).findFirst().orElseThrow();
    }

    public void setPassword(String username, String password) {
        requirePassword(password);
        int n = jdbc.update("UPDATE app_users SET password_hash = ? WHERE lower(username) = lower(?)",
                encoder.encode(password), username);
        if (n == 0) throw new ApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "No such user");
    }

    public void setEnabled(String username, boolean enabled) {
        int n = jdbc.update("UPDATE app_users SET enabled = ? WHERE lower(username) = lower(?)", enabled, username);
        if (n == 0) throw new ApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "No such user");
    }

    public void setRole(String username, String role) {
        String r = role == null ? "" : role.trim().toUpperCase();
        if (!ROLES.contains(r)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_ROLE", "Role must be FIELD, DISPATCH or ADMIN");
        }
        int n = jdbc.update("UPDATE app_users SET role = ? WHERE lower(username) = lower(?)", r, username);
        if (n == 0) throw new ApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "No such user");
    }

    public void delete(String username) {
        int n = jdbc.update("DELETE FROM app_users WHERE lower(username) = lower(?)", username);
        if (n == 0) throw new ApiException(HttpStatus.NOT_FOUND, "USER_NOT_FOUND", "No such user");
    }

    private static void requirePassword(String password) {
        if (password == null || password.length() < MIN_PASSWORD) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "WEAK_PASSWORD",
                    "Password must be at least " + MIN_PASSWORD + " characters");
        }
    }
}
