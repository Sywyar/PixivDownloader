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

/** 与目标引用一起提交。绝对 URI 标识当次操作的物理位置，不能随下载根重定位。 */
@Repository
class WorkStorageCleanup {
    static final String TABLE = "work_storage_cleanup";
    private final MainDatabase database;
    private final WorkStorageLocations locations;

    WorkStorageCleanup(MainDatabase database, WorkStorageLocations locations) {
        this.database = database;
        this.locations = locations;
    }

    record Item(String id, WorkStorageInventory.Kind kind, long workId, Path path,
                WorkStorageReference source, WorkStorageReference target, String digest) {}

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
                var item = new Item(UUID.randomUUID().toString(), kind, id, path, source, target, hashes.get(path));
                items.add(item);
                session.insert(TABLE, Map.of("entry_id", item.id(), "work_kind", kind.name(),
                        "work_id", id, "logical_uri", path.toUri().toASCIIString(),
                        "source_uri", source.location().toASCIIString(), "source_key", source.key(),
                        "target_uri", target.location().toASCIIString(), "target_key", target.key(),
                        "sha256", hashes.get(path)), DatabaseSession.Conflict.error());
            }
            return items;
        });
    }

    long count() {
        return database.read(s -> ((Number) s.query(Query.count(TABLE, null)).getFirst().get("count")).longValue());
    }

    List<Item> pending(int limit) {
        var columns = new java.util.LinkedHashMap<String, Expression>();
        for (String name : List.of("entry_id", "work_kind", "work_id", "logical_uri", "source_uri",
                "source_key", "target_uri", "target_key", "sha256")) columns.put(name, column(TABLE, name));
        var query = new Query(TABLE, columns, null, List.of(),
                List.of(new Query.Order(columns.get("entry_id"), false, false)), limit, 0);
        return database.read(s -> s.query(query)).stream().map(row -> new Item((String) row.get("entry_id"),
                WorkStorageInventory.Kind.valueOf((String) row.get("work_kind")), ((Number) row.get("work_id")).longValue(),
                Path.of(URI.create((String) row.get("logical_uri"))),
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
