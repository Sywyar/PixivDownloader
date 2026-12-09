package top.sywyar.pixivdownload.storages3;

import java.net.URI;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import top.sywyar.pixivdownload.plugin.api.storage.relational.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.Operator.*;

final class S3Index {
    static final String TABLE = "s3_work_objects";
    static final String GARBAGE = "s3_work_object_cleanup";
    record Entry(String generation, String sha256) {}
    static String id(URI location, String key) { return location.toASCIIString() + "\n" + key; }
    private static Expression identity(String id) { return call(EQUAL, column(TABLE, "object_id"), value(id)); }

    static Entry find(DatabaseSession s, String id) throws SQLException {
        var rows = s.query(new Query(TABLE, Map.of("generation", column(TABLE, "generation"),
                "sha256", column(TABLE, "sha256")), identity(id), List.of(), List.of(), 1, 0));
        return rows.isEmpty() ? null : new Entry((String) rows.getFirst().get("generation"),
                (String) rows.getFirst().get("sha256"));
    }

    static void enqueue(DatabaseSession s, URI location, String blob, long expires) throws SQLException {
        s.insert(GARBAGE, Map.of("generation", blob, "location_uri", location.toASCIIString(), "expires_at", expires, "collecting", 0L),
                DatabaseSession.Conflict.error());
    }

    static void recoverStaging(DatabaseSession s, S3StagingJournal.Entry entry) throws SQLException {
        var blob = entry.generation();
        if (!S3Paths.isGeneration(blob)) throw new IllegalStateException("Invalid S3 staging generation");
        // Serialize with the original staging insert before checking the committed owners.
        if (s.insert(GARBAGE, Map.of("generation", blob, "location_uri", entry.location().toASCIIString(),
                "expires_at", 0L, "collecting", 0L), DatabaseSession.Conflict.ignore("generation")) == 0) return;
        var work = find(s, entry.work());
        var path = S3Paths.find(s, "path_id", entry.path());
        if ((work != null && blob.equals(work.generation()))
                || (path != null && (blob.equals(path.pending()) || blob.equals(path.stagedKey())))) forget(s, blob);
    }

    private static Expression generation(String blob) { return call(EQUAL, column(GARBAGE, "generation"), value(blob)); }
    static int publishable(DatabaseSession s, String blob) throws SQLException {
        return s.delete(GARBAGE, call(AND, generation(blob), call(EQUAL, column(GARBAGE, "collecting"), value(0L))));
    }
    static List<String> due(DatabaseSession s, URI location, long now) throws SQLException {
        var where = call(AND, call(EQUAL, column(GARBAGE, "location_uri"), value(location.toASCIIString())),
                call(LESS_EQUAL, column(GARBAGE, "expires_at"), value(now)));
        return s.query(new Query(GARBAGE, Map.of("generation", column(GARBAGE,"generation")), where, List.of(),
                List.of(new Query.Order(column(GARBAGE, "expires_at"), false, false),
                        new Query.Order(column(GARBAGE, "generation"), false, false)), 32, 0))
                .stream().map(row -> (String)row.get("generation")).toList();
    }

    /** 每轮按索引定位一个桶，也覆盖仅剩过期暂存对象的旧桶。 */
    static String nextLocation(DatabaseSession s, String after) throws SQLException {
        String path = nextLocation(s, S3Paths.TABLE, after);
        String garbage = nextLocation(s, GARBAGE, after);
        if (path == null) return garbage;
        return garbage == null || path.compareTo(garbage) < 0 ? path : garbage;
    }

    private static String nextLocation(DatabaseSession s, String table, String after) throws SQLException {
        var location = column(table, "location_uri");
        var rows = s.query(new Query(table, Map.of("location", location),
                call(GREATER, location, value(after)), List.of(),
                List.of(new Query.Order(location, false, false)), 1, 0));
        return rows.isEmpty() ? null : (String) rows.getFirst().get("location");
    }
    static int claim(DatabaseSession s, String blob, long now, long retryAt) throws SQLException {
        return s.update(GARBAGE, Map.of("collecting", value(1L), "expires_at", value(retryAt)),
                call(AND, generation(blob), call(LESS_EQUAL, column(GARBAGE, "expires_at"), value(now))));
    }
    static int forget(DatabaseSession s, String blob) throws SQLException { return s.delete(GARBAGE, generation(blob)); }

    /** Compare the generation inspected before the upload with the one being replaced. */
    static boolean replace(DatabaseSession s, String id, Entry old, Entry next) throws SQLException {
        if (old == null) {
            return next == null || s.insert(TABLE, Map.of("object_id", id, "generation", next.generation(),
                    "sha256", next.sha256()), DatabaseSession.Conflict.ignore("object_id")) == 1;
        }
        var current = call(AND, identity(id), call(EQUAL, column(TABLE, "generation"), value(old.generation())),
                call(EQUAL, column(TABLE, "sha256"), value(old.sha256())));
        if (next == null) return s.delete(TABLE, current) == 1;
        return s.update(TABLE, Map.of("generation", value(next.generation()), "sha256", value(next.sha256())), current) == 1;
    }
}
