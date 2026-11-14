package ro.ppc.filegrid.files;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import ro.ppc.filegrid.common.FileCategory;
import ro.ppc.filegrid.common.StorageType;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class FileRepository {

    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    private static final String COLUMNS = """
            id, category, original_name, content_type, size_bytes, stored_size_bytes, original_sha256, stored_sha256,
            encrypted, encryption_alg, wrapped_dek, key_id, storage_backend, storage_key, intended_storage, failover,
            status, region, severity, attributes::text, uploaded_by, trace_id, idempotency_key, created_at,
            last_verified_at, last_verify_ok, integrity_report::text""";

    public record Filter(FileCategory category, StorageType storage, String region, String status, String q,
                         boolean includeMeterReadings, int page, int size) {}

    public record Page(List<FileRecord.View> items, int page, int size, boolean hasMore, long total, int totalPages) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final RowMapper<FileRecord> rowMapper;

    public FileRepository(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.rowMapper = (rs, i) -> new FileRecord(
                rs.getObject(1, UUID.class), FileCategory.valueOf(rs.getString(2)), rs.getString(3), rs.getString(4),
                rs.getLong(5), rs.getLong(6), rs.getString(7), rs.getString(8), rs.getBoolean(9), rs.getString(10),
                rs.getString(11), rs.getString(12), StorageType.valueOf(rs.getString(13)), rs.getString(14),
                StorageType.valueOf(rs.getString(15)), rs.getBoolean(16), rs.getString(17), rs.getString(18),
                rs.getString(19), parse(rs.getString(20)), rs.getString(21), rs.getString(22), rs.getString(23),
                rs.getTimestamp(24).toInstant(), ts(rs.getTimestamp(25)), (Boolean) rs.getObject(26),
                rs.getString(27) == null ? null : parse(rs.getString(27)));
    }

    private static java.time.Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private Map<String, Object> parse(String json) {
        if (json == null) return Map.of();
        try {
            return mapper.readValue(json, MAP);
        } catch (Exception e) {
            return Map.of();
        }
    }

    String json(Map<String, Object> m) {
        try {
            return mapper.writeValueAsString(m == null ? Map.of() : m);
        } catch (Exception e) {
            return "{}";
        }
    }

    public void insert(FileRecord f) {
        jdbc.update("""
                INSERT INTO files_metadata (id, category, original_name, content_type, size_bytes, stored_size_bytes,
                    original_sha256, stored_sha256, encrypted, encryption_alg, wrapped_dek, key_id, storage_backend,
                    storage_key, intended_storage, failover, status, region, severity, attributes, uploaded_by, trace_id,
                    idempotency_key, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)""",
                f.id(), f.category().name(), f.originalName(), f.contentType(), f.sizeBytes(), f.storedSizeBytes(),
                f.originalSha256(), f.storedSha256(), f.encrypted(), f.encryptionAlg(), f.wrappedDek(), f.keyId(),
                f.storageBackend().name(), f.storageKey(), f.intendedStorage().name(), f.failover(), f.status(),
                f.region(), f.severity(), json(f.attributes()), f.uploadedBy(), f.traceId(), f.idempotencyKey(),
                Timestamp.from(f.createdAt()));
    }

    public Optional<FileRecord> findById(UUID id) {
        List<FileRecord> r = jdbc.query("SELECT " + COLUMNS + " FROM files_metadata WHERE id = ?", rowMapper, id);
        return r.isEmpty() ? Optional.empty() : Optional.of(r.get(0));
    }

    public void markVerified(UUID id, boolean ok, Map<String, Object> report) {
        jdbc.update("""
                UPDATE files_metadata SET last_verified_at = now(), last_verify_ok = ?, integrity_report = ?::jsonb,
                       status = CASE WHEN ? THEN 'AVAILABLE' ELSE 'CORRUPTED' END
                WHERE id = ?""", ok, json(report), ok, id);
    }

    public List<FileRecord> findPendingFailback(int limit) {
        return jdbc.query("SELECT " + COLUMNS + """
                 FROM files_metadata
                WHERE failover = true
                  AND status = 'AVAILABLE'
                  AND storage_backend <> intended_storage
                ORDER BY (category = 'METER_READINGS') ASC, created_at DESC
                LIMIT ?""", rowMapper, limit);
    }

    public boolean completeFailback(UUID id, StorageType fromBackend, StorageType toBackend, String newKey) {
        int updated = jdbc.update("""
                UPDATE files_metadata
                SET storage_backend = ?, storage_key = ?, failover = false
                WHERE id = ? AND storage_backend = ? AND failover = true AND status = 'AVAILABLE'""",
                toBackend.name(), newKey, id, fromBackend.name());
        return updated > 0;
    }

    public long countPendingFailback(FileCategory category, StorageType intendedStorage, StorageType fallbackStorage) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM files_metadata
                WHERE category = ? AND intended_storage = ? AND storage_backend = ?
                  AND failover = true AND status = 'AVAILABLE'""",
                Long.class, category.name(), intendedStorage.name(), fallbackStorage.name());
        return count == null ? 0L : count;
    }

    public Page search(Filter f) {
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM files_metadata WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (f.category() != null) {
            sql.append(" AND category = ?");
            args.add(f.category().name());
        } else if (!f.includeMeterReadings()) {
            sql.append(" AND category <> 'METER_READINGS'");
        }
        if (f.storage() != null) { sql.append(" AND storage_backend = ?"); args.add(f.storage().name()); }
        if (f.region() != null) { sql.append(" AND region = ?"); args.add(f.region()); }
        if (f.status() != null) { sql.append(" AND status = ?"); args.add(f.status()); }
        if (f.q() != null && !f.q().isBlank()) {
            String like = "%" + f.q().trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
            sql.append(" AND (original_name ILIKE ? OR id::text ILIKE ? OR trace_id ILIKE ? OR original_sha256 ILIKE ? OR attributes::text ILIKE ?)");
            for (int i = 0; i < 5; i++) args.add(like);
        }
        String whereSql = sql.substring("SELECT ".length() + COLUMNS.length());
        Long totalObj = jdbc.queryForObject("SELECT count(*) " + whereSql, Long.class, args.toArray());
        long total = totalObj == null ? 0L : totalObj;
        int totalPages = Math.max(1, (int) Math.ceil((double) total / f.size()));
        sql.append(" ORDER BY created_at DESC LIMIT ? OFFSET ?");
        args.add(f.size() + 1);
        args.add((long) f.page() * f.size());
        List<FileRecord> rows = jdbc.query(sql.toString(), rowMapper, args.toArray());
        boolean more = rows.size() > f.size();
        List<FileRecord.View> items = rows.stream().limit(f.size()).map(FileRecord::view).toList();
        return new Page(items, f.page(), f.size(), more, total, totalPages);
    }

    public Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("byCategory", jdbc.queryForList("""
                SELECT category, count(*) AS files, coalesce(sum(size_bytes), 0) AS bytes,
                       count(*) FILTER (WHERE failover) AS failovers,
                       count(*) FILTER (WHERE status = 'CORRUPTED') AS corrupted,
                       count(*) FILTER (WHERE encrypted) AS encrypted
                FROM files_metadata GROUP BY category ORDER BY category"""));
        out.put("byStorage", jdbc.queryForList("""
                SELECT storage_backend AS storage, count(*) AS files, coalesce(sum(stored_size_bytes), 0) AS bytes
                FROM files_metadata GROUP BY storage_backend ORDER BY storage_backend"""));
        out.put("matrix", jdbc.queryForList("""
                SELECT category, storage_backend AS storage, count(*) AS files
                FROM files_metadata GROUP BY category, storage_backend ORDER BY category, storage_backend"""));
        return out;
    }
}
