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
    private static final String WINDOWS_KEY = "windows_path_key";
    private static final boolean WINDOWS = java.io.File.separatorChar == '\\';
    private static final int PATH_PAGE_SIZE = 128;
    private final MainDatabase database;
    private final PathPrefixCodec paths;

    public WorkStorageLocations(MainDatabase database, PathPrefixCodec paths) {
        this.database = database;
        this.paths = paths;
    }

    // New files use the symbolic download root or their exact parent.
    private String encodeNew(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        if (paths.isSymbolicRootActive()) {
            Path root = Path.of(paths.getSymbolicRootPath());
            if (absolute.startsWith(root))
                return "{0}/" + root.relativize(absolute).toString().replace(java.io.File.separatorChar, '/');
        }
        String parent = absolute.getParent().toString();
        Long id = paths.existingPrefixId(parent);
        return "{" + (id == null ? paths.getOrCreatePrefixId(parent) : id) + "}/" + absolute.getFileName();
    }

    String storagePath(Path target) {
        Path absolute = target.toAbsolutePath().normalize();
        boolean underRelativeRoot = paths.isSymbolicRootActive() && absolute.startsWith(Path.of(paths.getSymbolicRootPath()));
        Path fallback = underRelativeRoot ? Path.of("") : absolute.getRoot();
        return WorkStoragePath.of(target, WorkStoragePath.CONFIGURED_ROOT.orElse(fallback));
    }

    public Optional<WorkStorageReference> find(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        return Optional.ofNullable(findAll(Set.of(absolute)).get(absolute));
    }

    Map<Path, WorkStorageReference> findAll(Collection<Path> absolutePaths) {
        var requested = new HashSet<>(absolutePaths);
        var keys = fileKeys(absolutePaths);
        if (keys.isEmpty()) return Map.of();
        var address = column(TABLE, "target_path");
        var key = column(TABLE, WINDOWS_KEY);
        var fields = Map.<String, Expression>of("path", address, "location", column(TABLE, "location_uri"),
                "key", column(TABLE, "object_key"));
        return database.read(session -> {
            var matches = new HashMap<Path, WorkStorageReference>();
            for (int start = 0; start < keys.size(); start += PATH_PAGE_SIZE) {
                var batch = keys.subList(start, Math.min(start + PATH_PAGE_SIZE, keys.size()));
                var filter = in(WINDOWS ? key : address, batch);
                session.scan(new Query(TABLE, fields, filter, List.of(), List.of(), Integer.MAX_VALUE, 0), row -> {
                    addMatch(requested, matches, resolve((String) row.get("path")), row);
                    return true;
                });
            }
            return matches;
        });
    }

    private static void addMatch(Set<Path> requested, Map<Path, WorkStorageReference> matches,
                                 Path path, Map<String, Object> row) {
        if (!requested.contains(path)) return;
        var ref = new WorkStorageReference(URI.create((String) row.get("location")), (String) row.get("key"));
        if (matches.putIfAbsent(path, ref) != null) throw new IllegalStateException("STORAGE_REFERENCE_CHANGED");
    }

    private List<String> fileKeys(Collection<Path> files) {
        var keys = new LinkedHashSet<String>();
        for (Path file : files) {
            keys.add(pathKey(absoluteAddress(file)));
            paths.fileAliases(file).forEach(alias -> keys.add(pathKey(alias)));
        }
        return List.copyOf(keys);
    }

    private static String absoluteAddress(Path path) {
        return path.toString().replace(java.io.File.separatorChar, '/');
    }

    static String pathKey(String path) {
        return WINDOWS ? PathPrefixCodec.windowsKey(path) : path;
    }

    private static Expression in(Expression column, List<String> keys) {
        var args = new ArrayList<Expression>();
        args.add(column);
        keys.forEach(key -> args.add(value(key)));
        return new Call(IN, args);
    }

    Path resolve(String stored) {
        return Path.of(paths.resolve(stored));
    }

    private Optional<String> registeredPath(WorkStorageReference ref) {
        var address = column(TABLE, "target_path");
        var query = new Query(TABLE, Map.of("path", address), reference(ref), List.of(), List.of(), 1, 0);
        return database.read(s -> s.query(query)).stream().map(row -> (String) row.get("path")).findFirst();
    }

    long countOutside(URI target) {
        var where = call(NOT_EQUAL, column(TABLE, "location_uri"), value(target.toASCIIString()));
        return database.read(s -> ((Number) s.query(Query.count(TABLE, where)).getFirst().get("count")).longValue());
    }

    void requireNoPending(Collection<Path> affected) throws IOException {
        if (hasPending(affected)) throw new IOException("STORAGE_CLEANUP_PENDING");
    }

    boolean hasPending(Collection<Path> affected) {
        if (affected.isEmpty()) return false;
        var files = affected.stream().map(path -> path.toAbsolutePath().normalize()).distinct().toList();
        var originals = originalKeys(files);
        var logical = fileKeys(files);
        return database.read(session -> hasCleanupMatch(session, "original_path_key", originals, null)
                || hasCleanupMatch(session, "logical_path_key", logical, null));
    }

    public static boolean hasPendingLocalSource(DatabaseSession session, Collection<Path> files) throws java.sql.SQLException {
        return hasCleanupMatch(session, "original_path_key", originalKeys(files),
                call(EQUAL, column(WorkStorageCleanup.TABLE, "source_uri"), value(WorkStorageReference.FILESYSTEM.toASCIIString())));
    }

    private static List<String> originalKeys(Collection<Path> files) {
        return files.stream().map(path -> pathKey(path.toString())).distinct().toList();
    }

    private static boolean hasCleanupMatch(DatabaseSession session, String field, List<String> keys, Expression filter)
            throws java.sql.SQLException {
        String table = WorkStorageCleanup.TABLE;
        var address = column(table, field);
        for (int start = 0; start < keys.size(); start += PATH_PAGE_SIZE) {
            var batch = keys.subList(start, Math.min(start + PATH_PAGE_SIZE, keys.size()));
            var matches = in(address, batch);
            var where = filter == null ? matches : call(AND, matches, filter);
            if (!session.query(new Query(table, Map.of("path", address), where,
                    List.of(), List.of(), 1, 0)).isEmpty()) return true;
        }
        return false;
    }

    String encodeLogicalPath(Path original, WorkStorageReference target) {
        if (target.location().equals(WorkStorageReference.FILESYSTEM)) return encodeNew(original);
        return registeredPath(target).orElseThrow(() -> new IllegalStateException("STORAGE_REFERENCE_CHANGED"));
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

    private static Expression reference(WorkStorageReference ref) {
        return call(AND, call(EQUAL, column(TABLE, "object_key"), value(ref.key())),
                call(EQUAL, column(TABLE, "location_uri"), value(ref.location().toASCIIString())));
    }

    private Expression matches(Path path, WorkStorageReference ref) {
        if (find(path).filter(ref::equals).isEmpty()) throw new IllegalStateException("STORAGE_REFERENCE_CHANGED");
        return reference(ref);
    }

    private static Expression pathRange(Expression address, String prefix) {
        String lower = pathKey(prefix);
        String upper = lower.substring(0, lower.length() - 1) + '0';
        return call(AND, call(GREATER_EQUAL, address, value(lower)), call(LESS, address, value(upper)));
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
        return visitDescendants(directory, 1, path -> {
            if (find(path).isEmpty()) throw new IllegalStateException("STORAGE_REFERENCE_CHANGED");
            return true;
        });
    }

    void forEachDescendant(Path directory, Consumer<Path> action) {
        visitDescendants(directory, PATH_PAGE_SIZE, path -> {
            action.accept(path);
            return false;
        });
    }

    private boolean visitDescendants(Path directory, int pageSize, Predicate<Path> stop) {
        Path base = directory.toAbsolutePath().normalize();
        var seen = new HashSet<Path>();
        String absolute = absoluteAddress(base);
        var prefixes = java.util.stream.Stream.concat(
                java.util.stream.Stream.of(absolute.endsWith("/") ? absolute : absolute + "/"),
                paths.descendantPrefixes(base)).iterator();
        var address = column(TABLE, "target_path");
        var key = WINDOWS ? column(TABLE, WINDOWS_KEY) : address;
        while (prefixes.hasNext()) {
            String prefix = prefixes.next();
            var matchesPrefix = pathRange(key, prefix);
            String cursor = null;
            while (true) {
                var where = cursor == null ? matchesPrefix
                        : call(AND, matchesPrefix, call(GREATER, key, value(cursor)));
                var query = new Query(TABLE, Map.of("path", address, "key", key), where, List.of(),
                        List.of(new Query.Order(key, false, false)), pageSize, 0);
                var rows = database.read(s -> s.query(query));
                for (var row : rows) {
                    cursor = (String) row.get("key");
                    Path path = resolve((String) row.get("path"));
                    if (!path.equals(base) && path.startsWith(base)) {
                        if (!seen.add(path)) throw new IllegalStateException("STORAGE_REFERENCE_CHANGED");
                        if (stop.test(path)) return true;
                    }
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
                if (find(entry.getKey()).isPresent()) throw new org.springframework.dao.DuplicateKeyException("Work storage path is already registered");
                String stored = encodeNew(entry.getKey());
                var fields = new HashMap<String, Object>(Map.of("target_path", stored, "object_key", ref.key(),
                        "location_uri", ref.location().toASCIIString()));
                if (WINDOWS) fields.put(WINDOWS_KEY, PathPrefixCodec.windowsKey(stored));
                s.insert(TABLE, fields, DatabaseSession.Conflict.error());
            }
            records.run();
            return null;
        });
    }
}
