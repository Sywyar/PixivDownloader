package top.sywyar.pixivdownload.core.asset.storage;

import java.net.URI;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.springframework.stereotype.Repository;
import top.sywyar.pixivdownload.core.db.MainDatabase;
import top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixCodec;
import top.sywyar.pixivdownload.plugin.api.storage.relational.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.Operator.*;

/** Index of managed paths whose contents live outside the local filesystem. */
@Repository
public class WorkStorageLocations {
    private static final String TABLE = "work_storage_locations";
    private static final int PATH_PAGE_SIZE = 128;
    private final MainDatabase database;
    private final PathPrefixCodec paths;

    public WorkStorageLocations(MainDatabase database, PathPrefixCodec paths) {
        this.database = database;
        this.paths = paths;
    }

    // Use the symbolic download root or the exact parent. A later, more specific prefix must not hide earlier files.
    private String encoded(Path path, boolean insert) {
        Path absolute = path.toAbsolutePath().normalize();
        if (paths.isSymbolicRootActive()) {
            Path root = Path.of(paths.getSymbolicRootPath());
            if (absolute.startsWith(root)) return "{0}/" + root.relativize(absolute).toString().replace('\\', '/');
        }
        Path parent = absolute.getParent();
        if (parent == null) return null;
        Long existing = paths.existingPrefixId(parent.toString());
        if (existing != null) return "{" + existing + "}/" + absolute.getFileName();
        if (!insert) return null;
        return "{" + paths.getOrCreatePrefixId(parent.toString()) + "}/" + absolute.getFileName();
    }

    String storagePath(Path target) {
        Path absolute = target.toAbsolutePath().normalize();
        boolean underRelativeRoot = paths.isSymbolicRootActive() && absolute.startsWith(Path.of(paths.getSymbolicRootPath()));
        Path fallback = underRelativeRoot ? Path.of("") : absolute.getRoot();
        return WorkStoragePath.of(target, WorkStoragePath.CONFIGURED_ROOT.orElse(fallback));
    }

    public Optional<WorkStorageReference> find(Path path) {
        String address = encoded(path, false);
        if (address == null) return Optional.empty();
        var where = call(EQUAL, column(TABLE, "target_path"), value(address));
        return database.read(s -> s.query(new Query(TABLE, Map.of("location_uri", column(TABLE, "location_uri"),
                        "object_key", column(TABLE, "object_key")), where, List.of(), List.of(), 1, 0)))
                .stream().map(row -> new WorkStorageReference(URI.create((String) row.get("location_uri")),
                        (String) row.get("object_key"))).findFirst();
    }

    long countOutside(URI target) {
        var where = call(NOT_EQUAL, column(TABLE, "location_uri"), value(target.toASCIIString()));
        return database.read(s -> ((Number) s.query(Query.count(TABLE, where)).getFirst().get("count")).longValue());
    }

    void requireNoPending(Collection<Path> affected) throws IOException {
        String table = WorkStorageCleanup.TABLE;
        var uri = column(table, "logical_uri");
        var batches = affected.stream().gather(java.util.stream.Gatherers.windowFixed(128)).iterator();
        while (batches.hasNext()) {
            var args = new ArrayList<Expression>();
            args.add(uri);
            for (Path path : batches.next()) args.add(value(WorkStorageReference.file(path).key()));
            var query = new Query(table, Map.of("path", uri), new Call(IN, args), List.of(), List.of(), 1, 0);
            if (database.read(s -> !s.query(query).isEmpty())) throw new IOException("STORAGE_CLEANUP_PENDING");
        }
    }

    /** 目标已发布时在同一事务交换整组位置；本地文件使用隐式映射。 */
    void relocate(Map<Path, WorkStorageReference> expected, Map<Path, WorkStorageReference> targets) {
        if (!expected.keySet().equals(targets.keySet())) throw new IllegalArgumentException("Migration paths differ");
        var removed = new LinkedHashMap<Path, WorkStorageReference>();
        var added = new LinkedHashMap<Path, WorkStorageReference>();
        for (var entry : expected.entrySet()) {
            Path path = entry.getKey();
            var source = entry.getValue();
            var target = targets.get(path);
            if (source.equals(target)) throw new IllegalArgumentException("Identical migration references");
            if (!implicit(path, source)) removed.put(path, source);
            if (!implicit(path, target)) added.put(path, target);
        }
        record(added, Map.of(), removed, () -> {});
    }

    private static boolean implicit(Path path, WorkStorageReference ref) {
        if (!ref.location().equals(WorkStorageReference.FILESYSTEM)) return false;
        if (!ref.equals(WorkStorageReference.file(path))) throw new IllegalArgumentException("Local reference does not match work path");
        return true;
    }

    private Expression matches(Path path, WorkStorageReference ref) {
        return call(AND, call(EQUAL, column(TABLE, "object_key"), value(ref.key())),
                call(EQUAL, column(TABLE, "location_uri"), value(ref.location().toASCIIString())),
                call(EQUAL, column(TABLE, "target_path"), value(encoded(path, false))));
    }

    public List<Path> descendants(Path directory) {
        var result = new ArrayList<Path>();
        visitDescendants(directory, PATH_PAGE_SIZE, path -> {
            result.add(path);
            return false;
        });
        return result;
    }

    boolean hasDescendant(Path directory) {
        return visitDescendants(directory, 1, path -> true);
    }

    void forEachDescendant(Path directory, Consumer<Path> action) {
        visitDescendants(directory, PATH_PAGE_SIZE, path -> {
            action.accept(path);
            return false;
        });
    }

    private boolean visitDescendants(Path directory, int pageSize, Predicate<Path> stop) {
        Path base = directory.toAbsolutePath().normalize();
        var prefixes = new LinkedHashSet<String>();
        if (paths.isSymbolicRootActive()) {
            Path root = Path.of(paths.getSymbolicRootPath());
            if (base.startsWith(root)) {
                String suffix = root.relativize(base).toString().replace('\\', '/');
                prefixes.add(suffix.isEmpty() ? "{0}/" : "{0}/" + suffix + "/");
            }
        }
        for (var prefix : paths.snapshot()) {
            if (Path.of(prefix.path()).startsWith(base)) prefixes.add("{" + prefix.id() + "}/");
        }
        var address = column(TABLE, "target_path");
        for (String prefix : prefixes) {
            String pattern = prefix.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            var matchesPrefix = call(LIKE, address, value(pattern));
            String cursor = null;
            while (true) {
                var where = cursor == null ? matchesPrefix
                        : call(AND, matchesPrefix, call(GREATER, address, value(cursor)));
                var query = new Query(TABLE, Map.of("path", address), where, List.of(),
                        List.of(new Query.Order(address, false, false)), pageSize, 0);
                var rows = database.read(s -> s.query(query));
                for (var row : rows) {
                    cursor = (String) row.get("path");
                    Path path = Path.of(paths.resolve(cursor));
                    if (path.startsWith(base) && stop.test(path)) return true;
                }
                if (rows.size() < pageSize) break;
            }
        }
        return false;
    }

    void record(Map<Path, WorkStorageReference> added, Map<Path, WorkStorageReference> previous,
                Map<Path, WorkStorageReference> removed, Runnable records) {
        database.transaction(s -> {
            for (var entry : previous.entrySet()) {
                if (removed.containsKey(entry.getKey())) continue;
                var ref = entry.getValue();
                int count = s.update(TABLE, Map.of("location_uri", value(ref.location().toASCIIString())),
                        matches(entry.getKey(), ref));
                if (count != 1) throw new IllegalStateException("STORAGE_REFERENCE_CHANGED");
            }
            for (var entry : removed.entrySet()) {
                int count = s.delete(TABLE, matches(entry.getKey(), entry.getValue()));
                if (count != 1) throw new IllegalStateException("STORAGE_REFERENCE_CHANGED");
            }
            for (var entry : added.entrySet()) {
                var ref = entry.getValue();
                s.insert(TABLE, Map.of("target_path", encoded(entry.getKey(), true), "object_key", ref.key(),
                        "location_uri", ref.location().toASCIIString()), DatabaseSession.Conflict.error());
            }
            records.run();
            return null;
        });
    }
}
