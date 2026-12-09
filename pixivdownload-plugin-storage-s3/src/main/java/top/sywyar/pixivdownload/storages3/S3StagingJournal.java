package top.sywyar.pixivdownload.storages3;

import java.net.URI;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import top.sywyar.pixivdownload.plugin.api.schema.ColumnSpec;
import top.sywyar.pixivdownload.plugin.api.schema.IndexOrigin;
import top.sywyar.pixivdownload.plugin.api.schema.IndexSpec;
import top.sywyar.pixivdownload.plugin.api.schema.TableSpec;
import top.sywyar.pixivdownload.plugin.api.storage.PluginDatabase;
import top.sywyar.pixivdownload.plugin.api.storage.relational.DatabaseSession;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Expression;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Query;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.Operator.*;

final class S3StagingJournal {
    static final Duration RETENTION = Duration.ofDays(1);
    private static final String TABLE = "staged_work_objects";
    private final PluginDatabase database;
    private final Clock clock;

    record Entry(String generation, URI location, String work, String path) {}

    S3StagingJournal(PluginDatabase database, Clock clock) {
        this.database = database;
        this.clock = clock;
    }

    static TableSpec schema() {
        return new TableSpec(TABLE, List.of(new ColumnSpec("generation", "TEXT", true, null, 1),
                new ColumnSpec("location_uri", "TEXT", true, null, 0),
                new ColumnSpec("work_id", "TEXT", true, null, 0),
                new ColumnSpec("path_id", "TEXT", true, null, 0),
                new ColumnSpec("due_at", "INTEGER", true, null, 0)),
                List.of(new IndexSpec("idx_staged_work_objects_due", IndexOrigin.CREATE_INDEX, false, List.of("due_at"))));
    }

    Entry record(URI location, S3Paths job) throws SQLException {
        var entry = new Entry(job.pending(), location, job.work(), job.id());
        database.transaction(s -> s.insert(TABLE, Map.of("generation", entry.generation(), "location_uri", location.toASCIIString(),
                "work_id", entry.work(), "path_id", entry.path(), "due_at", clock.instant().plus(RETENTION).toEpochMilli()),
                DatabaseSession.Conflict.error()));
        return entry;
    }

    List<Entry> due() throws SQLException {
        var generation = column(TABLE, "generation");
        var dueAt = column(TABLE, "due_at");
        var query = new Query(TABLE, Map.of("generation", generation, "location", column(TABLE, "location_uri"),
                "work", column(TABLE, "work_id"), "path", column(TABLE, "path_id")),
                call(LESS_EQUAL, dueAt, value(clock.millis())), List.of(),
                List.of(new Query.Order(dueAt, false, false), new Query.Order(generation, false, false)), 32, 0);
        return database.read(s -> s.query(query)).stream().map(row -> new Entry((String) row.get("generation"),
                URI.create((String) row.get("location")), (String) row.get("work"), (String) row.get("path"))).toList();
    }

    boolean contains(String generation) throws SQLException {
        return database.read(s -> ((Number) s.query(Query.count(TABLE, identified(generation))).getFirst().get("count")).longValue() != 0);
    }

    synchronized void forget(String generation) throws SQLException {
        database.transaction(s -> s.delete(TABLE, identified(generation)));
    }

    private static Expression identified(String generation) {
        return call(EQUAL, column(TABLE, "generation"), value(generation));
    }
}
