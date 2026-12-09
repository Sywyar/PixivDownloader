package top.sywyar.pixivdownload.core.asset.storage;

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Repository;
import top.sywyar.pixivdownload.core.db.MainDatabase;
import top.sywyar.pixivdownload.plugin.api.storage.relational.DatabaseSession;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Expression;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Query;

import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.*;

/** 与目标引用一起提交。逻辑路径随前缀调整，源引用保留迁移当时的物理位置。 */
@Repository
public class WorkStorageCleanup {
    public static final String TABLE = "work_storage_cleanup";
    private final MainDatabase database;
    private final WorkStorageLocations locations;

    WorkStorageCleanup(MainDatabase database, WorkStorageLocations locations) {
        this.database = database;
        this.locations = locations;
    }

    record Item(String id, WorkStorageInventory.Kind kind, long workId, Path originalPath, String logicalPath,
                WorkStorageReference source, WorkStorageReference target, String digest) {}

    Path path(Item item) {
        return locations.resolve(item.logicalPath());
    }

    List<Item> switchReferences(WorkStorageInventory.Kind kind, long id, Map<Path, WorkStorageReference> sources,
                                 Map<Path, WorkStorageReference> targets, Map<Path, String> hashes, Runnable recordMembership) {
        return database.transaction(session -> {
            var items = new java.util.ArrayList<Item>(sources.size());
            locations.relocate(sources, targets);
            recordMembership.run();
            for (var entry : sources.entrySet()) {
                Path path = entry.getKey();
                var source = entry.getValue();
                var target = targets.get(path);
                Path original = path.toAbsolutePath().normalize();
                var item = new Item(UUID.randomUUID().toString(), kind, id, original,
                        locations.encodeLogicalPath(original, target), source, target, hashes.get(path));
                items.add(item);
                session.insert(TABLE, Map.ofEntries(
                        Map.entry("entry_id", item.id()), Map.entry("work_kind", kind.name()), Map.entry("work_id", id),
                        Map.entry("logical_uri", WorkStorageReference.file(original).key()), Map.entry("logical_path", item.logicalPath()),
                        Map.entry("original_path_key", WorkStorageLocations.pathKey(original.toString())),
                        Map.entry("logical_path_key", WorkStorageLocations.pathKey(item.logicalPath())),
                        Map.entry("source_uri", source.location().toASCIIString()), Map.entry("source_key", source.key()),
                        Map.entry("target_uri", target.location().toASCIIString()), Map.entry("target_key", target.key()),
                        Map.entry("sha256", item.digest())), DatabaseSession.Conflict.error());
            }
            return items;
        });
    }

    long count() {
        return database.read(s -> ((Number) s.query(Query.count(TABLE, null)).getFirst().get("count")).longValue());
    }

    List<Item> pending(String after, int limit) {
        return readPending(call(Expression.Operator.GREATER, column(TABLE, "entry_id"), value(after)), limit);
    }

    Item current(String id) throws java.io.IOException {
        return readPending(call(Expression.Operator.EQUAL, column(TABLE, "entry_id"), value(id)), 1)
                .stream().findFirst().orElseThrow(() -> new java.io.IOException("STORAGE_REFERENCE_CHANGED"));
    }

    private List<Item> readPending(Expression where, int limit) {
        var columns = new java.util.LinkedHashMap<String, Expression>();
        for (String name : List.of("entry_id", "work_kind", "work_id", "logical_uri", "logical_path", "source_uri",
                "source_key", "target_uri", "target_key", "sha256")) columns.put(name, column(TABLE, name));
        var query = new Query(TABLE, columns, where, List.of(),
                List.of(new Query.Order(columns.get("entry_id"), false, false)), limit, 0);
        return database.read(s -> s.query(query)).stream().map(row -> new Item((String) row.get("entry_id"),
                WorkStorageInventory.Kind.valueOf((String) row.get("work_kind")), ((Number) row.get("work_id")).longValue(),
                Path.of(URI.create((String) row.get("logical_uri"))), (String) row.get("logical_path"),
                new WorkStorageReference(URI.create((String) row.get("source_uri")), (String) row.get("source_key")),
                new WorkStorageReference(URI.create((String) row.get("target_uri")), (String) row.get("target_key")),
                (String) row.get("sha256"))).toList();
    }

    void finish(Item item) {
        database.transaction(session -> {
            if (session.delete(TABLE, call(Expression.Operator.EQUAL, column(TABLE, "entry_id"), value(item.id()))) != 1)
                throw new IllegalStateException("Storage migration cleanup changed");
            return null;
        });
    }
}
