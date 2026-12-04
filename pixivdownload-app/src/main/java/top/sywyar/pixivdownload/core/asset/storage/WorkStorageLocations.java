package top.sywyar.pixivdownload.core.asset.storage;

import java.net.URI;
import java.nio.file.Path;
import java.util.*;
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

    public List<Path> descendants(Path directory) {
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
        var result = new ArrayList<Path>();
        for (String prefix : prefixes) {
            String pattern = prefix.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
            var where = call(LIKE, column(TABLE, "target_path"), value(pattern));
            database.read(s -> s.query(new Query(TABLE, Map.of("path", column(TABLE, "target_path")), where,
                    List.of(), List.of(), Integer.MAX_VALUE, 0))).stream().map(row -> Path.of(paths.resolve((String)row.get("path"))))
                    .filter(path -> path.startsWith(base)).forEach(result::add);
        }
        return result;
    }

    void record(Map<Path, WorkStorageReference> added, Map<Path, WorkStorageReference> previous,
                Map<Path, WorkStorageReference> removed, Runnable records) {
        database.transaction(s -> {
            for (var entry : previous.entrySet()) {
                if (removed.containsKey(entry.getKey())) continue;
                var ref = entry.getValue();
                int count = s.update(TABLE, Map.of("location_uri", value(ref.location().toASCIIString())),
                        call(AND, call(EQUAL, column(TABLE, "object_key"), value(ref.key())),
                                call(EQUAL, column(TABLE, "target_path"), value(encoded(entry.getKey(), false)))));
                if (count != 1) throw new IllegalStateException("Work storage reference changed during publication");
            }
            for (var entry : removed.entrySet()) {
                int count = s.delete(TABLE, call(EQUAL, column(TABLE, "object_key"), value(entry.getValue().key())));
                if (count != 1) throw new IllegalStateException("Work storage reference changed during deletion");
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
