package top.sywyar.pixivdownload.storages3;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileAlreadyExistsException;
import java.sql.SQLException;
import java.util.*;
import top.sywyar.pixivdownload.plugin.api.schema.*;
import top.sywyar.pixivdownload.plugin.api.storage.relational.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.Operator.*;

/** One owner per bucket path. A pending generation survives a crash between DB commit and bucket publication. */
record S3Paths(String id, String work, String token, String pending,
               String namedVersion, String digest, String stagedKey, String stagedVersion, boolean hostRetry) {
    static final String TABLE = "s3_work_paths";
    static final String DELETE = "-";
    static final String STAGING = "pixivdownloader/objects/";
    private static final java.util.regex.Pattern GENERATION = java.util.regex.Pattern.compile(
            STAGING + "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    static boolean isGeneration(String key) { return GENERATION.matcher(key).matches(); }

    private static final Map<String,Expression> COLUMNS = Map.of("id", column(TABLE, "path_id"),
            "work", column(TABLE, "work_id"), "token", column(TABLE, "owner_token"), "pending", column(TABLE, "pending"),
            "version", column(TABLE, "named_version"), "digest", column(TABLE, "source_digest"),
            "stage", column(TABLE, "staged_key"), "stage_version", column(TABLE, "staged_version"),
            "host_retry", column(TABLE, "host_retry"));

    static TableSpec schema() {
        return new TableSpec(TABLE, List.of(new ColumnSpec("path_id", "TEXT", true, null, 1),
                new ColumnSpec("location_uri", "TEXT", true, null, 0), new ColumnSpec("work_id", "TEXT", true, null, 0),
                new ColumnSpec("owner_token", "TEXT", true, null, 0), new ColumnSpec("pending", "TEXT", true, null, 0),
                new ColumnSpec("retry_at", "INTEGER", true, "0", 0),
                new ColumnSpec("host_retry", "INTEGER", true, "0", 0),
                new ColumnSpec("named_version", "TEXT", true, "''", 0),
                new ColumnSpec("source_digest", "TEXT", true, "''", 0),
                new ColumnSpec("staged_key", "TEXT", true, "''", 0),
                new ColumnSpec("staged_version", "TEXT", true, "''", 0)),
                List.of(new IndexSpec("idx_s3_work_paths_work", IndexOrigin.CREATE_INDEX, false, List.of("work_id")),
                        new IndexSpec("idx_s3_work_paths_pending", IndexOrigin.CREATE_INDEX, false, List.of("location_uri", "host_retry", "pending"))));
    }

    private static Expression eq(String col, String text) { return call(EQUAL, column(TABLE, col), value(text)); }

    static S3Paths find(DatabaseSession s, String column, String key) throws SQLException {
        var rows = s.query(new Query(TABLE, COLUMNS, eq(column, key), List.of(), List.of(), 1, 0));
        return rows.isEmpty() ? null : from(rows.getFirst());
    }

    static S3Paths dueForWork(DatabaseSession s, String work, long now) throws SQLException {
        var rows = s.query(new Query(TABLE, COLUMNS, call(AND, eq("work_id", work), pendingDue(now)),
                List.of(), List.of(), 1, 0));
        return rows.isEmpty() ? null : from(rows.getFirst());
    }

    private static Expression pendingDue(long now) {
        return call(AND, call(EQUAL, column(TABLE, "host_retry"), value(0)),
                call(GREATER, column(TABLE, "pending"), value("")),
                call(LESS_EQUAL, column(TABLE, "retry_at"), value(now)));
    }

    static List<S3Paths> due(DatabaseSession s, URI location, long now) throws SQLException {
        var retryAt = column(TABLE, "retry_at");
        var filter = call(AND, eq("location_uri", location.toASCIIString()), pendingDue(now));
        var order = List.of(new Query.Order(retryAt, false, false), new Query.Order(column(TABLE, "path_id"), false, false));
        return s.query(new Query(TABLE, COLUMNS, filter, List.of(), order, 32, 0)).stream().map(S3Paths::from).toList();
    }

    private static S3Paths from(Map<String,Object> row) {
        return new S3Paths((String) row.get("id"), (String) row.get("work"), (String) row.get("token"), (String) row.get("pending"),
                (String) row.get("version"), (String) row.get("digest"), (String) row.get("stage"), (String) row.get("stage_version"),
                ((Number) row.get("host_retry")).intValue() != 0);
    }

    String key() { return id.substring(id.indexOf('\n') + 1); }

    static S3Paths next(URI location, String key, String work, S3Paths previous, String pending) throws IOException {
        if (key.isEmpty() || key.startsWith("/") || isGeneration(key)
                || Arrays.stream(key.split("/", -1)).anyMatch(p -> p.isEmpty() || p.equals(".") || p.equals("..")))
            throw new IOException("Invalid S3 work path");
        if (previous != null && (previous.deleting() ? previous.hostRetry || !previous.digest.isEmpty() : !previous.work.equals(work)))
            throw new FileAlreadyExistsException(key);
        return new S3Paths(S3Index.id(location, key), work,
                previous == null ? UUID.randomUUID().toString() : previous.token, pending, "", "", "", "", false);
    }

    boolean deleting() { return DELETE.equals(pending); }

    S3Paths withNamedVersion(String version, String previousDigest) {
        return new S3Paths(id, work, token, pending, version, previousDigest, "", "", false);
    }

    S3Paths deletion(String version, String expectedDigest, String generation, String generationVersion, boolean hostRetry) {
        return new S3Paths(id, work, token, DELETE, version, expectedDigest, generation, generationVersion, hostRetry);
    }

    private Expression matches() {
        return call(AND, eq("path_id", id), eq("work_id", work), eq("owner_token", token), eq("pending", pending),
                eq("named_version", namedVersion), eq("source_digest", digest), eq("staged_key", stagedKey),
                eq("staged_version", stagedVersion), call(EQUAL, column(TABLE, "host_retry"), value(hostRetry ? 1 : 0)));
    }

    boolean schedule(DatabaseSession s, URI location, S3Paths previous) throws SQLException {
        if (previous == null) return s.insert(TABLE, Map.of("path_id", id, "location_uri", location.toASCIIString(),
                "work_id", work, "owner_token", token, "pending", pending, "named_version", namedVersion,
                "source_digest", digest, "staged_key", stagedKey, "staged_version", stagedVersion, "host_retry", hostRetry ? 1 : 0),
                DatabaseSession.Conflict.ignore("path_id")) == 1;
        return s.update(TABLE, Map.of("work_id", value(work), "pending", value(pending), "retry_at", value(0L),
                "named_version", value(namedVersion), "source_digest", value(digest), "staged_key", value(stagedKey),
                "staged_version", value(stagedVersion), "host_retry", value(hostRetry ? 1 : 0)), previous.matches()) == 1;
    }

    boolean claimDue(DatabaseSession s, long now, long retryAt) throws SQLException {
        return s.update(TABLE, Map.of("retry_at", value(retryAt)), call(AND, matches(), pendingDue(now))) == 1;
    }

    int defer(DatabaseSession s, long retryAt) throws SQLException {
        return s.update(TABLE, Map.of("retry_at", value(retryAt)), matches());
    }

    /** Updating first holds the row lock across the bucket operation, including deletion and re-creation. */
    boolean lock(DatabaseSession s) throws SQLException {
        return s.update(TABLE, Map.of("pending", value(pending)), matches()) == 1;
    }

    void finish(DatabaseSession s) throws SQLException {
        if (deleting()) s.delete(TABLE, matches());
        else s.update(TABLE, Map.of("pending", value(""), "named_version", value(""), "source_digest", value("")), matches());
    }
}
