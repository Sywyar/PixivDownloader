package top.sywyar.pixivdownload.schedule.batch;

import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;
import top.sywyar.pixivdownload.core.db.MainDatabase;
import top.sywyar.pixivdownload.core.schedule.ScheduledPendingWork;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWork;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey;
import top.sywyar.pixivdownload.plugin.api.storage.relational.DatabaseSession;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Expression;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Query;
import top.sywyar.pixivdownload.schedule.ScheduleRunQueue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.Operator.*;

/** Packet definitions and individual item transitions in the configured main database. */
@Repository
public class PacketStore {
    /** Smallest run identity reserved by the host for manual Packets. */
    public static final long MANUAL_RUN_ID_FLOOR = 1L << 60;
    static final int MAX_PACKETS = 256;
    private static final String QUEUE = "download_queue_settings";
    private static final String PACKETS = "download_packets";
    private static final String ITEMS = "download_packet_items";
    private final MainDatabase database;
    private final ObjectMapper json;

    public PacketStore(MainDatabase database, ObjectMapper json) {
        this.database = database;
        this.json = json;
    }

    public record Settings(
            @com.fasterxml.jackson.annotation.JsonProperty(required = true)
            @io.swagger.v3.oas.annotations.media.Schema(minimum = "1", maximum = "16") int concurrency,
            @com.fasterxml.jackson.annotation.JsonProperty(required = true)
            @io.swagger.v3.oas.annotations.media.Schema(minimum = "0", maximum = "3600000") long intervalMs) {
        public Settings {
            if (concurrency < 1 || concurrency > 16 || intervalMs < 0 || intervalMs > 3_600_000L) {
                throw new IllegalArgumentException("batch.settings-invalid");
            }
        }
    }

    record Header(UUID id, String name, String sourceType, String activationToken, String proxy,
                  UUID programId, java.util.Set<String> grants, long created, int run, String owner, String packageId,
                  String schema, int version, ManualBatchService.State state, String code,
                  Long retryAfterMillis, String permission, String field, String reason,
                  List<String> libraryIds, boolean memoryCredential, boolean discoveryComplete,
                  String policyOwner, String policyId, String fixedAccount, boolean retryOnly, boolean selectedOnly, boolean queuedAfterDrain) {}
    record Entry(long position, Header header) {}
    record WorkRow(int ordinal, ScheduledWork work, ScheduleRunQueue.Item item, ScheduledPendingWork pending, boolean selected) {}

    Settings settings() {
        return database.transaction(s -> {
            s.insert(QUEUE, Map.of("id", 1L, "concurrency", 3L, "interval_ms", 0L, "next_run", 0L),
                    DatabaseSession.Conflict.ignore("id"));
            var row = s.query(query(QUEUE, eq(QUEUE, "id", 1L), null, 1, 0, "concurrency", "interval_ms")).getFirst();
            return new Settings(((Long)row.get("concurrency")).intValue(), (Long) row.get("interval_ms"));
        });
    }

    void settings(Settings settings) {
        database.transaction(s -> s.update(QUEUE, Map.of("concurrency", value((long)settings.concurrency()),
                "interval_ms", value(settings.intervalMs())), eq(QUEUE, "id", 1L)));
    }

    long nextRunId() {
        return database.transaction(s -> {
            while (true) {
                long sequence = (Long) s.updateReturning(QUEUE, Map.of("next_run", call(ADD, column(QUEUE, "next_run"), value(1L))),
                        eq(QUEUE, "id", 1L), List.of("next_run")).getFirst().get("next_run");
                long candidate = Long.MAX_VALUE - sequence;
                if (candidate < MANUAL_RUN_ID_FLOOR) throw new IllegalStateException("batch.identity-exhausted");
                // An imported database may already contain a high scheduled task ID.
                if (s.query(query("scheduled_tasks", eq("scheduled_tasks", "id", candidate), null, 1, 0, "id")).isEmpty()) return candidate;
            }
        });
    }

    long create(Header header, String definition, top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskPresentation presentation) {
        return database.transaction(s -> s.insertGenerated(PACKETS, Map.of("packet_id", header.id().toString(),
                "definition_json", definition, "presentation_json", json.writeValueAsString(presentation), "state_json", json.writeValueAsString(header)), "position"));
    }

    void save(Header header) {
        database.transaction(s -> s.update(PACKETS, Map.of("state_json", value(json.writeValueAsString(header))),
                eq(PACKETS, "packet_id", header.id().toString())));
    }

    List<Entry> headers() {
        return database.read(s -> s.query(query(PACKETS, null, "position", MAX_PACKETS + 1, 0, "position", "state_json"))
                .stream().map(row -> new Entry((Long) row.get("position"),
                        json.readValue((String) row.get("state_json"), Header.class))).toList());
    }

    String definition(UUID id) {
        return database.read(s -> (String)s.query(query(PACKETS, eq(PACKETS, "packet_id", id.toString()), null, 1, 0,
                "definition_json")).getFirst().get("definition_json"));
    }

    top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskPresentation presentation(UUID id) {
        return database.read(s -> json.readValue((String) s.query(query(PACKETS, eq(PACKETS, "packet_id", id.toString()), null, 1, 0,
                "presentation_json")).getFirst().get("presentation_json"), top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskPresentation.class));
    }

    void delete(UUID id) {
        database.transaction(s -> {
            s.delete(ITEMS, eq(ITEMS, "packet_id", id.toString()));
            return s.delete(PACKETS, eq(PACKETS, "packet_id", id.toString()));
        });
    }

    void discover(UUID id, int ordinal, ScheduledWork work, ScheduleRunQueue.Item item) {
        var values = new LinkedHashMap<String, Object>();
        values.put("packet_id", id.toString());
        values.put("work_type", work.key().workType());
        values.put("work_id", work.key().id());
        values.put("ordinal", (long) ordinal);
        values.put("work_json", json.writeValueAsString(work));
        values.put("item_json", json.writeValueAsString(item));
        values.put("status", item.status());
        Map<String, Expression> changes = Map.of("work_json", value(values.get("work_json")), "item_json", value(values.get("item_json")),
                "status", value(item.status()));
        database.transaction(s -> s.insert(ITEMS, values, new DatabaseSession.Conflict(DatabaseSession.Mode.UPDATE,
                List.of("packet_id","work_type","work_id"), changes)));
    }

    void mark(UUID id, ScheduleRunQueue.Item item) {
        database.transaction(s -> s.update(ITEMS, Map.of("item_json", value(json.writeValueAsString(item)),
                "status", value(item.status())), key(id, item.key())));
    }

    void pending(UUID id, ScheduledWorkKey key, ScheduledPendingWork row) {
        database.transaction(s -> s.update(ITEMS, Map.of("pending_json", value(row == null ? null : json.writeValueAsString(row))),
                key(id, key)));
    }

    void select(UUID id, ScheduledWorkKey key) {
        database.transaction(s -> s.update(ITEMS, Map.of("selected", value(1L)), key(id, key)));
    }

    void clearSelection(UUID id) {
        database.transaction(s -> s.update(ITEMS, Map.of("selected", value(0L)),
                call(AND, eq(ITEMS, "packet_id", id.toString()), eq(ITEMS, "selected", 1L))));
    }

    List<WorkRow> works(UUID id, int offset, int limit) {
        return database.read(s -> s.query(query(ITEMS, eq(ITEMS, "packet_id", id.toString()), "ordinal", limit, offset,
                "ordinal", "work_json", "item_json", "pending_json", "status", "selected")).stream().map(row -> new WorkRow(
                ((Long)row.get("ordinal")).intValue(), json.readValue((String)row.get("work_json"), ScheduledWork.class),
                item(row), row.get("pending_json") == null ? null : json.readValue((String)row.get("pending_json"),
                ScheduledPendingWork.class), (Long) row.get("selected") != 0)).toList());
    }

    List<ScheduleRunQueue.Item> items(UUID id, int offset, int limit) {
        return database.read(s -> s.query(query(ITEMS, call(AND, eq(ITEMS, "packet_id", id.toString()),
                call(NOT_EQUAL, column(ITEMS, "status"), value("removed"))), "ordinal", limit, offset,
                "item_json", "status")).stream().map(this::item).toList());
    }

    private ScheduleRunQueue.Item item(Map<String, Object> row) {
        var item = json.readValue((String) row.get("item_json"), ScheduleRunQueue.Item.class);
        String status = (String) row.get("status");
        return item.status().equals(status) ? item : new ScheduleRunQueue.Item(item.key(), item.presentation(),
                item.workExecutorOwner(), item.workExecutorPublicationId(), null, status, null);
    }

    void recover() {
        database.transaction(s -> {
            s.update(ITEMS, Map.of("status", value("pending")), eq(ITEMS, "status", "running"));
            s.update(ITEMS, Map.of("status", value("held")), eq(ITEMS, "status", "pausing"));
            return s.update(ITEMS, Map.of("status", value("cancelled")), eq(ITEMS, "status", "cancelling"));
        });
    }

    Map<String, Long> counts(UUID id) {
        var status = column(ITEMS, "status");
        return groupCounts(status, eq(ITEMS, "packet_id", id.toString()), 32);
    }

    Map<String, Long> completedByType(UUID id) {
        var downloaded = call(AND, eq(ITEMS, "packet_id", id.toString()), eq(ITEMS, "status", "downloaded"));
        return groupCounts(column(ITEMS, "work_type"), downloaded, BatchWorkLedger.MAX_ITEMS);
    }

    private Map<String, Long> groupCounts(Expression field, Expression where, int limit) {
        var q = new Query(ITEMS, Map.of("bucket", field, "count", call(COUNT)), where, List.of(field), List.of(), limit, 0);
        return database.read(s -> s.query(q).stream().collect(java.util.stream.Collectors.toMap(
                row -> (String)row.get("bucket"), row -> (Long)row.get("count"))));
    }

    private static Expression key(UUID id, ScheduledWorkKey key) {
        return call(AND, eq(ITEMS, "packet_id", id.toString()), eq(ITEMS, "work_type", key.workType()),
                eq(ITEMS, "work_id", key.id()));
    }

    private static Expression eq(String table, String field, Object v) { return call(EQUAL, column(table, field), value(v)); }

    private static Query query(String table, Expression where, String order, int limit, int offset, String... fields) {
        var select = new LinkedHashMap<String, Expression>();
        for (String field : fields) select.put(field, column(table,field));
        return new Query(table, select, where, List.of(),
                order == null ? List.of() : List.of(new Query.Order(column(table, order), false, false)), limit, offset);
    }
}
