package ro.ppc.filegrid.policy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import ro.ppc.filegrid.common.ApiException;
import ro.ppc.filegrid.common.FileCategory;
import ro.ppc.filegrid.common.StorageType;
import ro.ppc.filegrid.config.FileGridProperties;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Routing policies live in PostgreSQL (seeded once from config/routing-policies.yml)
 * and are edited live through the API/UI — no code change, no restart. Each
 * replica caches them for 2 s, so a change propagates cluster-wide almost
 * instantly.
 */
@Service
public class PolicyService {

    private static final Logger log = LoggerFactory.getLogger(PolicyService.class);

    public record PolicyUpdate(String primaryStorage, String fallbackStorage, Boolean encryptionRequired, Integer maxRetries) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectMapper mapper;
    private final FileGridProperties props;
    private volatile Map<FileCategory, RoutingPolicy> cache = Map.of();
    private volatile long cachedAt;

    public PolicyService(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper mapper, FileGridProperties props) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.mapper = mapper;
        this.props = props;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void seed() {
        try (InputStream in = openSeed()) {
            JsonNode root = new ObjectMapper(new YAMLFactory()).readTree(in).path("policies");
            int inserted = 0;
            for (FileCategory c : FileCategory.values()) {
                JsonNode p = root.path(c.name());
                if (p.isMissingNode()) continue;
                StorageType primary = StorageType.parse(p.path("primaryStorage").asText());
                StorageType fallback = StorageType.parse(p.path("fallbackStorage").asText());
                boolean enc = p.path("encryptionRequired").asBoolean(false) || c == FileCategory.CONNECTION_DOCS;
                int retries = p.path("maxRetries").asInt(1);
                inserted += jdbc.update("""
                        INSERT INTO routing_policies (category, primary_storage, fallback_storage, encryption_required, max_retries)
                        VALUES (?, ?, ?, ?, ?) ON CONFLICT (category) DO NOTHING""",
                        c.name(), primary.name(), fallback.name(), enc, retries);
            }
            if (inserted > 0) log.info("Seeded {} routing policies from configuration", inserted);
        } catch (Exception e) {
            log.error("Could not seed routing policies: {}", e.getMessage());
        }
        try {
            for (FileCategory c : FileCategory.values()) {
                // Safety net: a category must always have a policy.
                jdbc.update("""
                        INSERT INTO routing_policies (category, primary_storage, fallback_storage, encryption_required, max_retries)
                        VALUES (?, 'S3', 'DB', ?, 1) ON CONFLICT (category) DO NOTHING""",
                        c.name(), c == FileCategory.CONNECTION_DOCS);
            }
        } catch (Exception e) {
            log.error("Could not ensure default routing policies: {}", e.getMessage());
        }
        cachedAt = 0;
    }

    private InputStream openSeed() throws java.io.IOException {
        String file = props.policy().seedFile();
        if (file != null && !file.isBlank() && Files.exists(Path.of(file))) {
            log.info("Loading routing policy seed from {}", file);
            return Files.newInputStream(Path.of(file));
        }
        return new ClassPathResource("routing-policies.yml").getInputStream();
    }

    public RoutingPolicy get(FileCategory category) {
        RoutingPolicy p = all().get(category);
        if (p == null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "NO_POLICY", "No routing policy for " + category);
        return p;
    }

    public Map<FileCategory, RoutingPolicy> all() {
        long ttl = props.policy().cacheTtl().toMillis();
        if (System.currentTimeMillis() - cachedAt > ttl || cache.isEmpty()) {
            Map<FileCategory, RoutingPolicy> m = new EnumMap<>(FileCategory.class);
            jdbc.query("""
                    SELECT category, primary_storage, fallback_storage, encryption_required, max_retries,
                           version, updated_at, updated_by FROM routing_policies""", rs -> {
                FileCategory c = FileCategory.valueOf(rs.getString(1));
                m.put(c, new RoutingPolicy(c, StorageType.valueOf(rs.getString(2)), StorageType.valueOf(rs.getString(3)),
                        rs.getBoolean(4), rs.getInt(5), rs.getInt(6), rs.getTimestamp(7).toInstant(), rs.getString(8)));
            });
            cache = m;
            cachedAt = System.currentTimeMillis();
        }
        return cache;
    }

    public List<RoutingPolicy> list() {
        return new ArrayList<>(all().values());
    }

    public RoutingPolicy update(FileCategory category, PolicyUpdate u, String actor, String traceId) {
        RoutingPolicy current = get(category);
        StorageType primary = u.primaryStorage() != null ? StorageType.parse(u.primaryStorage()) : current.primaryStorage();
        StorageType fallback = u.fallbackStorage() != null ? StorageType.parse(u.fallbackStorage()) : current.fallbackStorage();
        boolean enc = u.encryptionRequired() != null ? u.encryptionRequired() : current.encryptionRequired();
        int retries = u.maxRetries() != null ? u.maxRetries() : current.maxRetries();
        validate(category, primary, fallback, enc, retries);

        tx.executeWithoutResult(s -> {
            String oldJson = toJson(current);
            jdbc.update("""
                    UPDATE routing_policies SET primary_storage = ?, fallback_storage = ?, encryption_required = ?,
                           max_retries = ?, version = version + 1, updated_at = now(), updated_by = ?
                    WHERE category = ?""", primary.name(), fallback.name(), enc, retries, actor, category.name());
            RoutingPolicy fresh = jdbc.queryForObject("""
                    SELECT category, primary_storage, fallback_storage, encryption_required, max_retries, version,
                           updated_at, updated_by FROM routing_policies WHERE category = ?""",
                    (rs, i) -> new RoutingPolicy(category, StorageType.valueOf(rs.getString(2)), StorageType.valueOf(rs.getString(3)),
                            rs.getBoolean(4), rs.getInt(5), rs.getInt(6), rs.getTimestamp(7).toInstant(), rs.getString(8)),
                    category.name());
            jdbc.update("INSERT INTO policy_history (category, old_policy, new_policy, changed_by, trace_id) VALUES (?, ?::jsonb, ?::jsonb, ?, ?)",
                    category.name(), oldJson, toJson(fresh), actor, traceId);
        });
        cachedAt = 0; // this replica sees the change immediately; others within the cache TTL
        RoutingPolicy updated = get(category);
        log.info("Routing policy for {} changed by {}: {} -> {} (fallback {}), encryption={}, maxRetries={}",
                category, actor, current.primaryStorage(), updated.primaryStorage(), updated.fallbackStorage(),
                updated.encryptionRequired(), updated.maxRetries());
        return updated;
    }

    public static void validate(FileCategory category, StorageType primary, StorageType fallback, boolean enc, int retries) {
        if (primary == fallback) {
            throw ApiException.badRequest("INVALID_POLICY", "primaryStorage and fallbackStorage must differ");
        }
        if (retries < 0 || retries > 5) {
            throw ApiException.badRequest("INVALID_POLICY", "maxRetries must be between 0 and 5");
        }
        if (category == FileCategory.CONNECTION_DOCS && !enc) {
            throw ApiException.badRequest("PII_REQUIRES_ENCRYPTION",
                    "CONNECTION_DOCS contain personal data: encryption cannot be disabled");
        }
    }

    public List<Map<String, Object>> history(int limit) {
        return jdbc.queryForList("""
                SELECT id, category, old_policy::text AS old_policy, new_policy::text AS new_policy, changed_by, changed_at
                FROM policy_history ORDER BY id DESC LIMIT ?""", limit);
    }

    private String toJson(RoutingPolicy p) {
        try {
            return mapper.writeValueAsString(p);
        } catch (Exception e) {
            return "{}";
        }
    }
}
