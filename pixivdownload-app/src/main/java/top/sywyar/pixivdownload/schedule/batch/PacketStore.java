package top.sywyar.pixivdownload.schedule.batch;

import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;
import top.sywyar.pixivdownload.core.db.MainDatabase;
import top.sywyar.pixivdownload.core.schedule.ScheduledPendingWork;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledFailure;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWork;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkResult;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey;
import top.sywyar.pixivdownload.plugin.api.storage.relational.DatabaseSession;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Expression;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Query;
import top.sywyar.pixivdownload.schedule.ScheduleRunQueue;

import java.util.ArrayList;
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
    public static final int MAX_PACKETS = 4096;
    static final int MAX_RECEIPTS = BatchWorkLedger.MAX_ITEMS;
    private static final String RECEIPTS = "download_packet_receipts";
    private static final String SELECTION = "download_packet_selection";
    private static final String QUEUE = "download_queue_settings";
    private static final String PACKETS = "download_packets";
    private static final String ITEMS = "download_packet_items";
    private static final String SLOTS = "packet_slots";
    private static final List<Query.Order> SLOT_ORDER = List.of(
            new Query.Order(column(SLOTS, "sort_group"), false, false),
            new Query.Order(column(SLOTS, "ordinal"), false, false));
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
            if (concurrency < 1 || concurrency > 16) throw new top.sywyar.pixivdownload.plugin.api.contract.InputFieldException("/concurrency", "out_of_range");
            if (intervalMs < 0 || intervalMs > 3_600_000L) throw new top.sywyar.pixivdownload.plugin.api.contract.InputFieldException("/intervalMs", "out_of_range");
        }
    }

    record Header(UUID id, String name, String sourceType, String activationToken, String proxy,
                  UUID programId, java.util.Set<String> grants, long created, int run, String owner, String packageId,
                  String schema, int version, ManualBatchService.State state, String code,
                  Long retryAfterMillis, String permission, String field, String reason,
                  List<String> libraryIds, boolean memoryCredential, boolean discoveryComplete,
                  String policyOwner, String policyId, String fixedAccount, boolean retryOnly, boolean selectedOnly, boolean queuedAfterDrain,
                  PacketSelection.Layout layout, String selectionGroup, int selectionCount, boolean privateCredential, long candidateRevision, UUID submissionGroup,
                  Long lastRunIdentity, ScheduledFailure.Category failureCategory, List<ScheduledWorkKey> selectedForDiscovery,
                  boolean limitUndiscoveredClaims, boolean autoSubmitted, Long finishedTime, boolean autoGroupClosed) {
        Header {
            selectedForDiscovery = selectedForDiscovery == null ? List.of() : List.copyOf(selectedForDiscovery);
        }
        Header withCredentials(List<String> ids, boolean temporary, boolean unblock) {
            var nextState = unblock && state == ManualBatchService.State.SUSPENDED ? ManualBatchService.State.PAUSED : state;
            return new Header(id, name, sourceType, activationToken, proxy, programId, grants, created, run, owner, packageId,
                    schema, version, nextState, unblock ? null : code, retryAfterMillis, permission, field, reason, ids,
                    temporary, discoveryComplete, fixedAccount == null ? null : policyOwner, fixedAccount == null ? null : policyId,
                    fixedAccount, retryOnly, selectedOnly, queuedAfterDrain, layout, selectionGroup, selectionCount, temporary,
                    state == ManualBatchService.State.CANDIDATE ? candidateRevision + 1 : candidateRevision,
                    submissionGroup, lastRunIdentity, unblock ? null : failureCategory, selectedForDiscovery, limitUndiscoveredClaims, autoSubmitted, finishedTime, autoGroupClosed);
        }

        Header withControl(ManualBatchService.State next, boolean requeue, Long delay, boolean closed) {
            return new Header(id, name, sourceType, activationToken, proxy, programId, grants, created, run, owner, packageId,
                    schema, version, next, code, delay, permission, field, reason, libraryIds, memoryCredential, discoveryComplete,
                    policyOwner, policyId, fixedAccount, retryOnly, selectedOnly, requeue, layout, selectionGroup, selectionCount,
                    privateCredential, candidateRevision, submissionGroup, lastRunIdentity, failureCategory, selectedForDiscovery,
                    limitUndiscoveredClaims, autoSubmitted, finishedTime, closed);
        }

        Header afterItemControl(boolean complete) {
            return new Header(id, name, sourceType, activationToken, proxy, programId, grants, created, run, owner, packageId,
                    schema, version, complete ? ManualBatchService.State.COMPLETED : ManualBatchService.State.PAUSED,
                    complete ? null : BatchWorkLedger.DISCOVERY_INCOMPLETE, null, null, null, null, libraryIds,
                    !complete && memoryCredential, discoveryComplete || complete, policyOwner, policyId, fixedAccount,
                    retryOnly, selectedOnly, queuedAfterDrain, layout,
                    selectionGroup, selectionCount, privateCredential, candidateRevision, submissionGroup, lastRunIdentity,
                    null, selectedForDiscovery, limitUndiscoveredClaims, autoSubmitted, complete ? System.currentTimeMillis() : null, autoGroupClosed);
        }
    }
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

    record Submission(UUID request, String principal, String hash, int itemCount) {
        Submission counted(int count) { return new Submission(request, principal, hash, count); }
    }
    record SavedReceipt(UUID packet, int added, String requestHash, int itemCount) {}
    static final class ReceiptLimitExceeded extends IllegalStateException {
        final UUID packetId;
        ReceiptLimitExceeded(UUID packetId) {
            super("batch.receipt-limit");
            this.packetId = packetId;
        }
    }
    SavedReceipt receipt(Submission request) {
        if (request == null) return null;
        var saved = receipt(request.request(), request.principal());
        if (saved != null && !request.hash().equals(saved.requestHash())) throw new IllegalStateException("batch.action-changed");
        return saved;
    }
    SavedReceipt receipt(UUID id, String principal) {
        var where = call(AND, eq(RECEIPTS, "request_id", id.toString()), eq(RECEIPTS, "principal", principal));
        return database.read(s -> s.query(query(RECEIPTS, where, null, 1, 0, "packet_id", "added", "request_hash", "item_count")).stream()
                .map(r -> new SavedReceipt(UUID.fromString((String)r.get("packet_id")), ((Number)r.get("added")).intValue(),
                        (String)r.get("request_hash"), ((Number)r.get("item_count")).intValue())).findFirst().orElse(null));
    }
    void duplicateReceipt(Submission request, UUID packet, java.util.Set<UUID> replaced) {
        if (request != null || !replaced.isEmpty()) saveAdmission(packet, request, 0, null, replaced, session -> null);
    }

    long create(Header header, String definition, top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskPresentation presentation,
                PacketSelection selection, Submission request, java.util.Set<UUID> replaced) {
        int added = selection == null ? 1 : selection.items.size();
        return saveAdmission(header.id(), request, added, selection, replaced, session -> session.insertGenerated(PACKETS,
                Map.of("packet_id", header.id().toString(), "definition_json", definition,
                        "presentation_json", json.writeValueAsString(presentation), "state_json", json.writeValueAsString(header)), "position"));
    }

    void append(Header header, String definition, PacketSelection added, Submission request) {
        saveAdmission(header.id(), request, added.items.size(), added, java.util.Set.of(), session -> session.update(PACKETS,
                Map.of("definition_json", value(definition), "state_json", value(json.writeValueAsString(header))),
                eq(PACKETS, "packet_id", header.id().toString())));
    }

    private <T> T saveAdmission(UUID packet, Submission request, int added, PacketSelection selection,
                                java.util.Set<UUID> replaced, DatabaseSession.Work<T> savePacket) {
        String id = packet.toString();
        return database.transaction(session -> {
            deletePackets(replaced).run(session);
            if (request != null) {
                var count = new Query(RECEIPTS, Map.of("n", call(COUNT)), eq(RECEIPTS, "packet_id", id), List.of(), List.of(), 1, 0);
                if ((Long) session.query(count).getFirst().get("n") >= MAX_RECEIPTS)
                    throw new ReceiptLimitExceeded(packet);
                session.insert(RECEIPTS, Map.of("request_id", request.request().toString(), "principal", request.principal(),
                        "request_hash", request.hash(), "packet_id", id, "added", (long) added,
                        "item_count", (long) request.itemCount()), DatabaseSession.Conflict.error());
            }
            if (selection != null) {
                var maximum = new Query(SELECTION, Map.of("ordinal", call(MAX, column(SELECTION, "ordinal"))),
                        eq(SELECTION, "packet_id", id), List.of(), List.of(), 1, 0);
                var last = (Long) session.query(maximum).getFirst().get("ordinal");
                long ordinal = last == null ? 0 : last + 1;
                for (var entry : selection.items.entrySet()) {
                    var key = entry.getKey();
                    session.insert(SELECTION, Map.of("packet_id", id, "work_type", key.workType(), "work_id", key.id(),
                            "signature", PacketSelection.hash(entry.getValue()), "ordinal", ordinal++),
                            DatabaseSession.Conflict.ignore("packet_id", "work_type", "work_id"));
                }
            }
            return savePacket.run(session);
        });
    }

    record Membership(UUID packet, ScheduledWorkKey key, String signature, String status) {}

    /** 每次只物化一小批包的匹配行；保护检查命中后可以立即结束。 */
    boolean membership(java.util.Collection<ScheduledWorkKey> keys, List<UUID> packets,
                       java.util.function.Predicate<Membership> visitor) {
        if (keys.isEmpty() || packets.isEmpty()) return false;
        var groups = keys.stream().collect(java.util.stream.Collectors.groupingBy(ScheduledWorkKey::workType));
        return database.read(s -> {
            for (var group : groups.entrySet()) {
                // 实际行覆盖发现前的初始状态，尤其是已经删除、不可恢复的作品。
                record Slot(UUID packet, ScheduledWorkKey key) {}
                for (int start = 0; start < packets.size(); start += 64) {
                    var slice = packets.subList(start, Math.min(start + 64, packets.size()));
                    var effective = new LinkedHashMap<Slot, Membership>();
                    for (var table : List.of(SELECTION, ITEMS)) {
                        var ids = new ArrayList<Expression>();
                        ids.add(column(table, "work_id"));
                        group.getValue().forEach(key -> ids.add(value(key.id())));
                        var work = call(AND, eq(table, "work_type", group.getKey()), call(IN, ids.toArray(Expression[]::new)));
                        boolean selected = table.equals(SELECTION);
                        String[] fields = selected ? new String[]{"packet_id", "work_id", "signature", "initial_status"}
                                : new String[]{"packet_id", "work_id", "status"};
                        var scope = new ArrayList<Expression>();
                        scope.add(column(table, "packet_id"));
                        slice.forEach(packet -> scope.add(value(packet.toString())));
                        var match = call(AND, work, call(IN, scope.toArray(Expression[]::new)));
                        for (var row : s.query(query(table, match, null, slice.size() * group.getValue().size(), 0, fields))) {
                            var packet = UUID.fromString((String) row.get("packet_id"));
                            var key = new ScheduledWorkKey(group.getKey(), (String) row.get("work_id"));
                            effective.put(new Slot(packet, key), new Membership(packet, key,
                                    selected ? (String) row.get("signature") : null,
                                    (String) row.get(selected ? "initial_status" : "status")));
                        }
                    }
                    for (var row : effective.values()) if (visitor.test(row)) return true;
                }
            }
            return false;
        });
    }

    String selectionSignature(UUID packet, ScheduledWorkKey key) {
        return database.read(s -> s.query(query(SELECTION, selectionKey(packet, key), null, 1, 0, "signature")))
                .stream().map(row -> (String) row.get("signature")).findFirst().orElse("");
    }

    Map<ScheduledWorkKey, String> initialStatuses(UUID packet) {
        var where = call(AND, eq(SELECTION, "packet_id", packet.toString()),
                call(NOT, call(IS_NULL, column(SELECTION, "initial_status"))));
        var statuses = new java.util.HashMap<ScheduledWorkKey, String>();
        database.read(s -> s.query(query(SELECTION, where, null, BatchWorkLedger.MAX_ITEMS, 0,
                "work_type", "work_id", "initial_status"))).forEach(row -> statuses.put(
                        new ScheduledWorkKey((String) row.get("work_type"), (String) row.get("work_id")), (String) row.get("initial_status")));
        return statuses;
    }

    String initialStatus(UUID packet, ScheduledWorkKey key) {
        return database.read(s -> s.query(query(SELECTION, selectionKey(packet, key), null, 1, 0, "initial_status"))
                .stream().map(row -> java.util.Objects.requireNonNullElse((String) row.get("initial_status"), ScheduleRunQueue.STATUS_PENDING))
                .findFirst().orElse(null));
    }

    boolean initialStatus(UUID packet, ScheduledWorkKey key, String status, Header completed) {
        return database.transaction(s -> {
            if (s.update(SELECTION, Map.of("initial_status", value(status)), selectionKey(packet, key)) == 0) return false;
            if (completed != null) updateState(completed).run(s);
            return true;
        });
    }

    private static Expression selectionKey(UUID packet, ScheduledWorkKey key) {
        return call(AND, eq(SELECTION, "packet_id", packet.toString()), eq(SELECTION, "work_type", key.workType()),
                eq(SELECTION, "work_id", key.id()));
    }

    int restoreSelectionOrder(Header header) {
        if (header.layout() == null) return 0;
        var missing = call(AND, eq(SELECTION, "packet_id", header.id().toString()), call(IS_NULL, column(SELECTION, "ordinal")));
        if (database.read(s -> s.query(query(SELECTION, missing, null, 1, 0, "ordinal"))).isEmpty()) return 0;

        return database.transaction(s -> {
            var selection = new PacketSelection(json, header.layout(), definitionQuery(header.id()).run(s));
            int updated = 0;
            long ordinal = 0;
            for (var key : selection.items.keySet()) {
                updated += s.update(SELECTION, Map.of("ordinal", value(ordinal++)),
                        call(AND, selectionKey(header.id(), key), call(IS_NULL, column(SELECTION, "ordinal"))));
            }
            return updated;
        });
    }

    private static Query undiscovered(UUID packet, boolean includeRemoved, Map<String, Expression> columns, List<Expression> group,
                                      List<Query.Order> order, int limit, int offset) {
        var status = column(SELECTION, "initial_status");
        var where = call(AND, eq(SELECTION, "packet_id", packet.toString()), call(IS_NULL, column(ITEMS, "work_id")));
        if (!includeRemoved) where = call(AND, where, call(OR, call(IS_NULL, status), call(NOT_EQUAL, status, value("removed"))));
        return new Query(new Query.Table(SELECTION), List.of(new Query.Join(Query.JoinKind.LEFT, new Query.Table(ITEMS),
                selectionMatchesItem())), columns, where, group, null, order, false, limit, offset);
    }

    private static Expression selectionMatchesItem() {
        return call(AND, List.of("packet_id", "work_type", "work_id").stream()
                .map(field -> call(EQUAL, column(SELECTION, field), column(ITEMS, field))).toArray(Expression[]::new));
    }

    record UndiscoveredCounts(int slots, int total, long pending, long held, long cancelled) {
        static final UndiscoveredCounts EMPTY = new UndiscoveredCounts(0, 0, 0, 0, 0);

        boolean remaining() { return pending > 0 || held > 0; }

        UndiscoveredCounts remainingCancelled() {
            return remaining() ? new UndiscoveredCounts(slots, total, 0, 0, cancelled + pending + held) : this;
        }

        UndiscoveredCounts cancelledOnly() {
            return total == cancelled ? this : new UndiscoveredCounts(slots, Math.toIntExact(cancelled), 0, 0, cancelled);
        }

        long count(ManualBatchService.WorkCategory category) {
            return switch (category) {
                case PENDING -> pending;
                case PAUSED -> held;
                case CANCELLED -> cancelled;
                default -> 0;
            };
        }
    }

    UndiscoveredCounts undiscoveredCounts(UUID packet) {
        var status = column(SELECTION, "initial_status");
        var rows = database.read(s -> s.query(undiscovered(packet, true, Map.of("status", status, "count", call(COUNT)),
                List.of(status), List.of(), 4, 0)));
        int slots = 0, total = 0;
        long pending = 0, held = 0, cancelled = 0;
        for (var row : rows) {
            int count = Math.toIntExact((Long) row.get("count"));
            slots += count;
            if ("removed".equals(row.get("status"))) continue;
            total += count;
            if (row.get("status") == null) pending = count;
            if ("held".equals(row.get("status"))) held = count;
            if ("cancelled".equals(row.get("status"))) cancelled = count;
        }
        return new UndiscoveredCounts(slots, total, pending, held, cancelled);
    }

    List<ManualBatchService.UndiscoveredWork> undiscoveredWorks(UUID packet, int offset, int limit) {
        var type = column(SELECTION, "work_type");
        var id = column(SELECTION, "work_id");
        var initial = column(SELECTION, "initial_status");
        var query = undiscovered(packet, false, Map.of("type", type, "id", id, "status", initial),
                List.of(), List.of(new Query.Order(column(SELECTION, "ordinal"), false, false)), limit, offset);
        return database.read(s -> s.query(query).stream().map(row -> new ManualBatchService.UndiscoveredWork(
                new ScheduledWorkKey((String) row.get("type"), (String) row.get("id")),
                java.util.Objects.requireNonNullElse((String) row.get("status"), "pending"))).toList());
    }

    void removeCandidateWork(Header header, ScheduledWorkKey key, String definition) {
        database.transaction(s -> {
            s.delete(SELECTION, call(AND, eq(SELECTION, "packet_id", header.id().toString()),
                    eq(SELECTION, "work_type", key.workType()), eq(SELECTION, "work_id", key.id())));
            return s.update(PACKETS, Map.of("definition_json", value(definition),
                    "state_json", value(json.writeValueAsString(header))), eq(PACKETS, "packet_id", header.id().toString()));
        });
    }

    void saveAll(java.util.Collection<Header> headers) {
        if (headers.isEmpty()) return;
        database.transaction(s -> {
            for (var h : headers) {
                if (updateState(h).run(s) != 1) throw new IllegalStateException("batch.not-found");
                if (h.state() == ManualBatchService.State.CANCELLED) cancelRemaining(h.id()).run(s);
            }
            return null;
        });
    }

    void save(Header header) {
        saveAll(List.of(header));
    }

    private DatabaseSession.Work<Integer> updateState(Header header) {
        return session -> session.update(PACKETS, Map.of("state_json", value(json.writeValueAsString(header))),
                eq(PACKETS, "packet_id", header.id().toString()));
    }

    List<Entry> headers() {
        return database.read(s -> s.query(query(PACKETS, null, "position", MAX_PACKETS + 1, 0, "position", "state_json"))
                .stream().map(row -> new Entry((Long) row.get("position"),
                        json.readValue((String) row.get("state_json"), Header.class))).toList());
    }

    String definition(UUID id) {
        return database.read(definitionQuery(id));
    }

    private static DatabaseSession.Work<String> definitionQuery(UUID id) {
        return session -> (String) session.query(query(PACKETS, eq(PACKETS, "packet_id", id.toString()), null, 1, 0,
                "definition_json")).getFirst().get("definition_json");
    }

    top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskPresentation presentation(UUID id) {
        return database.read(s -> json.readValue((String) s.query(query(PACKETS, eq(PACKETS, "packet_id", id.toString()), null, 1, 0,
                "presentation_json")).getFirst().get("presentation_json"), top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskPresentation.class));
    }

    void delete(UUID id) {
        deleteAll(List.of(id));
    }

    void closeGroups(List<UUID> deleted, List<Header> closed) {
        database.transaction(session -> {
            deletePackets(deleted).run(session);
            for (var header : closed) updateState(header).run(session);
            return null;
        });
    }

    void deleteAll(List<UUID> ids) {
        database.transaction(deletePackets(ids));
    }

    private static DatabaseSession.Work<Void> deletePackets(java.util.Collection<UUID> ids) {
        return session -> {
            for (var id : ids)
                for (var table : List.of(RECEIPTS, SELECTION, ITEMS, PACKETS))
                    session.delete(table, eq(table, "packet_id", id.toString()));
            return null;
        };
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

    boolean hasSuccessSince(UUID packet, long since) {
        var where = call(AND, eq(ITEMS, "packet_id", packet.toString()),
                call(GREATER_EQUAL, column(ITEMS, "success_time"), value(since)));
        return database.read(session -> !session.query(query(ITEMS, where, null, 1, 0, "success_time")).isEmpty());
    }

    Map<ScheduledWorkKey, Long> successTimes(UUID packet, int offset, int limit) {
        var where = call(AND, eq(ITEMS, "packet_id", packet.toString()), call(NOT, call(IS_NULL, column(ITEMS, "success_time"))));
        var times = new LinkedHashMap<ScheduledWorkKey, Long>();
        database.read(s -> s.query(query(ITEMS, where, "ordinal", limit, offset, "work_type", "work_id", "success_time")))
                .forEach(row -> times.put(new ScheduledWorkKey((String) row.get("work_type"), (String) row.get("work_id")),
                        (Long) row.get("success_time")));
        return times;
    }

    record Success(UUID packet, String signature) {}
    List<Success> successes(ScheduledWorkKey key, long since) {
        var where = call(AND, eq(ITEMS, "work_type", key.workType()), eq(ITEMS, "work_id", key.id()),
                call(GREATER_EQUAL, column(ITEMS, "success_time"), value(since)));
        return database.read(s -> s.query(query(ITEMS, where, null, MAX_PACKETS, 0, "packet_id", "success_signature")).stream()
                .map(r -> new Success(UUID.fromString((String)r.get("packet_id")), (String)r.get("success_signature"))).toList());
    }
    ScheduledWorkResult successResult(UUID id, ScheduledWorkKey work) {
        return database.read(s -> s.query(query(ITEMS, key(id, work), null, 1, 0,
                        "item_json", "status", "success_result_json")).stream().findFirst().map(row -> {
            var result = item(row).result();
            if (result != null && result.outcome() != ScheduledWorkResult.Outcome.SKIPPED) return result;
            return row.get("success_result_json") instanceof String saved ? json.readValue(saved, ScheduledWorkResult.class) : null;
        }).orElse(null));
    }

    void succeeded(UUID id, ScheduledWorkKey key, String signature, ScheduledWorkResult result) {
        database.transaction(s -> s.update(ITEMS, Map.of("success_time", value(System.currentTimeMillis()),
                "success_signature", value(signature), "success_result_json", value(json.writeValueAsString(result))), key(id, key)));
    }
    void mark(UUID id, ScheduleRunQueue.Item item) {
        database.transaction(s -> s.update(ITEMS, Map.of("item_json", value(json.writeValueAsString(item)),
                "status", value(item.status())), key(id, item.key())));
    }

    void removeWork(UUID id, ScheduleRunQueue.Item item, Header header) {
        database.transaction(s -> {
            s.update(ITEMS, Map.of("item_json", value(json.writeValueAsString(item)),
                    "status", value(item.status()), "pending_json", value(null)), key(id, item.key()));
            if (header != null) updateState(header).run(s);
            return null;
        });
    }

    void pending(UUID id, ScheduledWorkKey key, ScheduledPendingWork row) {
        database.transaction(s -> s.update(ITEMS, Map.of("pending_json", value(row == null ? null : json.writeValueAsString(row))),
                key(id, key)));
    }

    void resolve(UUID id, ScheduleRunQueue.Item item, ScheduledPendingWork decision) {
        var ready = new ScheduleRunQueue.Item(item.key(), item.presentation(), item.workExecutorOwner(),
                item.workExecutorPublicationId(), item.result(), item.status(), null);
        storeDecision(id, ready, decision);
    }

    void storeDecision(UUID id, ScheduleRunQueue.Item item, ScheduledPendingWork decision) {
        database.transaction(s -> s.update(ITEMS, Map.of("pending_json", value(json.writeValueAsString(decision)),
                "item_json", value(json.writeValueAsString(item))), key(id, item.key())));
    }

    record ReplayWork(ScheduledPendingWork pending, ScheduleRunQueue.Item item) {}

    record Replay(Header header, List<ReplayWork> works, boolean clearSelection, ScheduledWorkKey resumeBeforeDiscovery) {}

    void inTransaction(Runnable write) {
        database.transaction(session -> {
            write.run();
            return null;
        });
    }

    void queueReplay(Replay replay) {
        database.transaction(s -> {
            var header = replay.header();
            UUID id = header.id();
            if (replay.clearSelection()) s.update(ITEMS, Map.of("selected", value(0L)),
                    call(AND, eq(ITEMS, "packet_id", id.toString()), eq(ITEMS, "selected", 1L)));
            if (replay.resumeBeforeDiscovery() != null) {
                s.update(SELECTION, Map.of("initial_status", value(null)), selectionKey(id, replay.resumeBeforeDiscovery()));
            }
            for (var work : replay.works()) {
                var item = work.item();
                s.update(ITEMS, Map.of("pending_json", value(json.writeValueAsString(work.pending())),
                                "selected", value(1L), "item_json", value(json.writeValueAsString(item)),
                                "status", value(item.status())),
                        key(id, item.key()));
            }
            return s.update(PACKETS, Map.of("state_json", value(json.writeValueAsString(header))),
                    eq(PACKETS, "packet_id", id.toString()));
        });
    }

    List<WorkRow> works(UUID id, int offset, int limit) {
        return database.read(s -> s.query(query(ITEMS, eq(ITEMS, "packet_id", id.toString()), "ordinal", limit, offset,
                "ordinal", "work_json", "item_json", "pending_json", "status", "selected")).stream().map(row -> new WorkRow(
                ((Long)row.get("ordinal")).intValue(), json.readValue((String)row.get("work_json"), ScheduledWork.class),
                item(row), row.get("pending_json") == null ? null : json.readValue((String)row.get("pending_json"),
                ScheduledPendingWork.class), (Long) row.get("selected") != 0)).toList());
    }

    boolean hasReadyDecision(UUID id) {
        var where = call(AND, eq(ITEMS, "packet_id", id.toString()), eq(ITEMS, "status", ScheduleRunQueue.STATUS_PAUSED),
                call(NOT, call(IS_NULL, column(ITEMS, "pending_json"))));
        return database.read(s -> {
            for (int offset = 0; offset < BatchWorkLedger.MAX_ITEMS; offset += 100) {
                var rows = s.query(query(ITEMS, where, "ordinal", 100, offset, "pending_json"));
                for (var row : rows) {
                    var pending = json.readValue((String) row.get("pending_json"), ScheduledPendingWork.class);
                    var detail = json.readTree(pending.reasonDetailJson());
                    if (!detail.path("requiresUserAction").asBoolean(false)
                            && pending.acceptsUserAction(detail.path("userAction").asString(null))) return true;
                }
                if (rows.size() < 100) break;
            }
            return false;
        });
    }

    List<ScheduledWorkKey> replayKeys(UUID id, int offset, int limit) {
        var where = call(AND, eq(ITEMS, "packet_id", id.toString()),
                call(IN, column(ITEMS, "status"), value("pending"), value("failed"), value("paused"), value("held")));
        return database.read(s -> s.query(query(ITEMS, where, "ordinal", limit, offset, "work_type", "work_id")).stream()
                .map(row -> new ScheduledWorkKey((String) row.get("work_type"), (String) row.get("work_id"))).toList());
    }

    private static Expression finished(Expression status) {
        return call(IN, status, value(ScheduleRunQueue.STATUS_DOWNLOADED),
                value(ScheduleRunQueue.STATUS_SKIPPED_DOWNLOADED), value(ScheduleRunQueue.STATUS_SKIPPED_FILTER));
    }

    ScheduleRunQueue.Item firstActive(UUID id, boolean explicit) {
        if (explicit) {
            var page = slotPage(id, categoryFilter(ManualBatchService.WorkCategory.ACTIVE, column(SLOTS, "status")),
                    SLOT_ORDER, 0, 1);
            return database.read(s -> s.query(page).stream().findFirst().map(this::item).orElse(null));
        }
        var where = call(AND, eq(ITEMS, "packet_id", id.toString()), call(IN, column(ITEMS, "status"),
                value("running"), value("pausing"), value("cancelling")));
        return database.read(s -> s.query(query(ITEMS, where, "ordinal", 1, 0, "status", "item_json")).stream()
                .findFirst().map(this::item).orElse(null));
    }

    List<ScheduleRunQueue.Item> items(UUID id, int offset, int limit, boolean finishedLast, ManualBatchService.WorkCategory category) {
        var ordinal = new Query.Order(column(ITEMS, "ordinal"), false, false);
        var status = column(ITEMS, "status");
        var where = call(AND, eq(ITEMS, "packet_id", id.toString()), call(NOT_EQUAL, status, value("removed")));
        if (category != null) where = call(AND, where, categoryFilter(category, status));
        var page = new Query(ITEMS, Map.of("item_json", column(ITEMS, "item_json"), "status", status), where, List.of(),
                finishedLast ? List.of(new Query.Order(finished(status), false, false), ordinal) : List.of(ordinal), limit, offset);
        return database.read(s -> s.query(page).stream().map(this::item).toList());
    }

    private static Expression categoryFilter(ManualBatchService.WorkCategory category, Expression status) {
        var statuses = new ArrayList<Expression>();
        statuses.add(status);
        category.statuses.stream().sorted().forEach(name -> statuses.add(value(name)));
        return call(IN, statuses.toArray(Expression[]::new));
    }

    ManualBatchService.Items orderedItems(UUID id, int offset, int limit, boolean finishedLast,
                                          ManualBatchService.WorkCategory category, boolean discoveryComplete, int total) {
        return orderedItems(id, offset, limit, finishedLast, category, discoveryComplete, total, false);
    }

    ManualBatchService.Items orderedItems(UUID id, int offset, int limit, boolean finishedLast,
                                          ManualBatchService.WorkCategory category, boolean discoveryComplete,
                                          int total, boolean export) {
        var status = column(SLOTS, "status");
        var where = export ? null : call(NOT_EQUAL, status, value("removed"));
        if (where != null && discoveryComplete) where = call(AND, where,
                call(OR, call(NOT, call(IS_NULL, column(SLOTS, "ledger_status"))),
                        call(EQUAL, status, value(ScheduleRunQueue.STATUS_CANCELLED))));
        if (category != null) where = call(AND, where, categoryFilter(category, status));
        var order = finishedLast
                ? List.of(new Query.Order(finished(status), false, false), SLOT_ORDER.get(0), SLOT_ORDER.get(1)) : SLOT_ORDER;
        var page = slotPage(id, where, order, offset, limit);
        return database.read(session -> {
            var discovered = new ArrayList<ScheduleRunQueue.Item>();
            var undiscovered = new ArrayList<ManualBatchService.UndiscoveredWork>();
            var workOrder = new ArrayList<ScheduledWorkKey>();
            for (var row : session.query(page)) {
                String state = (String) row.get("slot_status");
                if ("removed".equals(state)) continue;
                if (row.get("status") != null) {
                    var item = item(row);
                    discovered.add(item);
                    workOrder.add(item.key());
                } else if (!discoveryComplete || ScheduleRunQueue.STATUS_CANCELLED.equals(state)) {
                    var key = new ScheduledWorkKey((String) row.get("work_type"), (String) row.get("work_id"));
                    undiscovered.add(new ManualBatchService.UndiscoveredWork(key, state));
                    workOrder.add(key);
                }
            }
            return new ManualBatchService.Items(Math.min(offset, total), total, discovered, List.of(), undiscovered,
                    discovered.isEmpty() || undiscovered.isEmpty() ? List.of() : workOrder, null, null);
        });
    }

    private static Query slotPage(UUID id, Expression where, List<Query.Order> order, int offset, int limit) {
        var columns = new LinkedHashMap<String, Expression>();
        for (String name : List.of("sort_group", "ordinal", "work_type", "work_id", "status")) columns.put(name, column(SLOTS, name));
        // Fetch the result payload only for the selected page of work identities.
        var page = new Query(slots(id), List.of(), columns, where, List.of(), null, order, false, limit, offset);
        var itemJoin = call(AND, eq(ITEMS, "packet_id", id.toString()),
                call(EQUAL, column(SLOTS, "work_type"), column(ITEMS, "work_type")),
                call(EQUAL, column(SLOTS, "work_id"), column(ITEMS, "work_id")));
        return new Query(new Query.Derived(page, SLOTS), List.of(new Query.Join(Query.JoinKind.LEFT, new Query.Table(ITEMS), itemJoin)),
                Map.of("work_type", column(SLOTS, "work_type"), "work_id", column(SLOTS, "work_id"),
                        "slot_status", column(SLOTS, "status"), "status", column(ITEMS, "status"), "item_json", column(ITEMS, "item_json")),
                null, List.of(), null, order, false, limit, 0);
    }

    private static Query.Source slots(UUID packet) {
        return new Query.Union(List.of(slots(packet, SELECTION), slots(packet, ITEMS)), true, SLOTS);
    }

    private static Query slots(UUID packet, String table) {
        boolean selection = SELECTION.equals(table);
        var columns = new LinkedHashMap<String, Expression>();
        columns.put("sort_group", value(selection ? 0L : 1L));
        columns.put("ordinal", column(table, "ordinal"));
        columns.put("work_type", column(table, "work_type"));
        columns.put("work_id", column(table, "work_id"));
        var status = column(ITEMS, "status");
        columns.put("ledger_status", status);
        columns.put("status", selection ? call(COALESCE, status, column(SELECTION, "initial_status"),
                value(ScheduleRunQueue.STATUS_PENDING)) : status);
        var where = eq(table, "packet_id", packet.toString());
        if (!selection) where = call(AND, where, call(IS_NULL, column(SELECTION, "work_id")));
        var joins = List.of(new Query.Join(Query.JoinKind.LEFT, new Query.Table(selection ? ITEMS : SELECTION), selectionMatchesItem()));
        return new Query(new Query.Table(table), joins, columns, where, List.of(), null, List.of(), false, BatchWorkLedger.MAX_ITEMS, 0);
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

    /** 取消下载包：未得到结果的作品和尚未发现的选择都记为已取消。 */
    private static DatabaseSession.Work<Void> cancelRemaining(UUID id) {
        return session -> {
            var remaining = BatchWorkLedger.REMAINING.stream().sorted().map(status -> (Expression) value(status)).toList();
            var statuses = new java.util.ArrayList<Expression>();
            statuses.add(column(ITEMS, "status"));
            statuses.addAll(remaining);
            var initial = column(SELECTION, "initial_status");
            session.update(ITEMS, Map.of("status", value(ScheduleRunQueue.STATUS_CANCELLED)),
                    call(AND, eq(ITEMS, "packet_id", id.toString()), call(IN, statuses.toArray(Expression[]::new))));
            session.update(SELECTION, Map.of("initial_status", value(ScheduleRunQueue.STATUS_CANCELLED)),
                    call(AND, eq(SELECTION, "packet_id", id.toString()), call(OR, call(IS_NULL, initial), call(EQUAL, initial, value("held")))));
            return null;
        };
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
