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
record S3Paths(String id, String work, String token, String pending) {
    static final String TABLE = "s3_work_paths";
    static final String DELETE = "-";
    static final String STAGING = "pixivdownloader/objects/";
    private static final java.util.regex.Pattern GENERATION = java.util.regex.Pattern.compile(
            STAGING + "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    static boolean isGeneration(String key) { return GENERATION.matcher(key).matches(); }

    private static final Map<String,Expression> COLUMNS = Map.of("id", column(TABLE, "path_id"),
            "work", column(TABLE, "work_id"), "token", column(TABLE, "owner_token"), "pending", column(TABLE, "pending"));

    static TableSpec schema() {
        return new TableSpec(TABLE, List.of(new ColumnSpec("path_id", "TEXT", true, null, 1),
                new ColumnSpec("location_uri", "TEXT", true, null, 0), new ColumnSpec("work_id", "TEXT", true, null, 0),
                new ColumnSpec("owner_token", "TEXT", true, null, 0), new ColumnSpec("pending", "TEXT", true, null, 0)),
                List.of(new IndexSpec("idx_s3_work_paths_work", IndexOrigin.CREATE_INDEX, false, List.of("work_id")),
                        new IndexSpec("idx_s3_work_paths_pending", IndexOrigin.CREATE_INDEX, false, List.of("location_uri", "pending"))));
    }

    private static Expression eq(String col, String text) { return call(EQUAL, column(TABLE, col), value(text)); }

    static S3Paths find(DatabaseSession s, String column, String key) throws SQLException {
        var rows = s.query(new Query(TABLE, COLUMNS, eq(column, key), List.of(), List.of(), 1, 0));
        return rows.isEmpty() ? null : from(rows.getFirst());
    }

    static List<S3Paths> due(DatabaseSession s, URI location) throws SQLException {
        var filter = call(AND, eq("location_uri", location.toASCIIString()), call(GREATER, column(TABLE, "pending"), value("")));
        return s.query(new Query(TABLE, COLUMNS, filter, List.of(), List.of(), 32, 0)).stream().map(S3Paths::from).toList();
    }

    private static S3Paths from(Map<String,Object> row) {
        return new S3Paths((String) row.get("id"), (String) row.get("work"), (String) row.get("token"), (String) row.get("pending"));
    }

    String key() { return id.substring(id.indexOf('\n') + 1); }

    static S3Paths next(URI location, String key, String work, S3Paths previous, String pending) throws IOException {
        if (key.isEmpty() || key.startsWith("/") || isGeneration(key)
                || Arrays.stream(key.split("/", -1)).anyMatch(p -> p.isEmpty() || p.equals(".") || p.equals("..")))
            throw new IOException("Invalid S3 work path");
        if (previous != null && !previous.work.equals(work) && !previous.pending.equals(DELETE))
            throw new FileAlreadyExistsException(key);
        return new S3Paths(S3Index.id(location, key), work,
                previous == null ? UUID.randomUUID().toString() : previous.token, pending);
    }

    private Expression matches() {
        return call(AND, eq("path_id", id), eq("work_id", work), eq("owner_token", token), eq("pending", pending));
    }

    boolean schedule(DatabaseSession s, URI location, S3Paths previous) throws SQLException {
        if (previous == null) return s.insert(TABLE, Map.of("path_id", id, "location_uri", location.toASCIIString(),
                "work_id", work, "owner_token", token, "pending", pending), DatabaseSession.Conflict.ignore("path_id")) == 1;
        return s.update(TABLE, Map.of("work_id", value(work), "pending", value(pending)), previous.matches()) == 1;
    }

    /** Updating first holds the row lock across the bucket operation, including deletion and re-creation. */
    boolean lock(DatabaseSession s) throws SQLException {
        return s.update(TABLE, Map.of("pending", value(pending)), matches()) == 1;
    }

    boolean release(DatabaseSession s) throws SQLException {
        return s.delete(TABLE, matches()) == 1;
    }

    void finish(DatabaseSession s) throws SQLException {
        if (DELETE.equals(pending)) s.delete(TABLE, matches());
        else s.update(TABLE, Map.of("pending", value("")), matches());
    }
}
