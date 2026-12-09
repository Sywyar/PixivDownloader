package top.sywyar.pixivdownload.core.db.pathprefix;

import top.sywyar.pixivdownload.plugin.api.database.migration.MigrationSchema;
import top.sywyar.pixivdownload.plugin.api.schema.TableSpec;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BiFunction;

/** 只处理宿主前缀表和已声明路径列；符号根冻结为用户确认的位置，不继承另一安装的工作目录。 */
public final class PathPrefixTransfer {
    public record Paths(int version, Map<Long, String> prefixes) {
        public Paths {
            if (version != 1 || prefixes == null || prefixes.size() > 20_000 || !prefixes.containsKey(0L)) throw invalid();
            prefixes.forEach((id, value) -> {
                if (id == null || id < 0 || value == null || value.isBlank() || value.length() > 32768
                        || value.indexOf('\0') >= 0) throw invalid();
            });
            prefixes = Collections.unmodifiableMap(new TreeMap<>(prefixes));
        }
    }

    private final Map<Long, String> paths = new TreeMap<>();
    private long remaining = 8 * 1024 * 1024;

    public PathPrefixTransfer(String downloadRoot) {
        String root = Path.of(top.sywyar.pixivdownload.config.RuntimeFiles.normalizeRootFolder(downloadRoot)).toAbsolutePath().normalize().toString();
        reserve(root);
        paths.put(0L, root);
    }

    /** 从同一个导出游标收集前缀，不另开连接读取可能已变化的数据。 */
    public List<Object> capture(TableSpec table, List<Object> row) {
        if (table.name().equals("path_prefixes")) {
            long id = ((Number) row.get(column(table, "id"))).longValue();
            String path = (String) row.get(column(table, "path"));
            reserve(path);
            if (id <= 0 || paths.putIfAbsent(id, path) != null || paths.size() > 20_000) throw invalid();
        }
        return row;
    }

    public Paths snapshot() { return new Paths(1, paths); }

    private void reserve(String value) {
        if (value == null || value.isBlank() || value.length() > 32768) throw invalid();
        remaining -= 64L + 6L * value.length();
        if (remaining < 0) throw invalid();
    }

    public static void validate(top.sywyar.pixivdownload.plugin.api.database.migration.MigrationVerification verification, Paths paths) {
        var table = verification.tables().get("path_prefixes");
        if (paths.prefixes().size() - 1L != (table == null ? 0 : table.rows())) throw invalid();
    }

    public static Map<Long, String> destinations(Paths source, Map<Long, String> selected) {
        if (!source.prefixes().keySet().containsAll(selected.keySet())) throw invalid();
        Map<Long, String> result = new TreeMap<>(source.prefixes());
        result.putAll(selected);
        boolean compareRealPaths = selected.entrySet().stream().anyMatch(entry -> entry.getKey() != 0
                && !Objects.equals(entry.getValue(), source.prefixes().get(entry.getKey())));
        Map<String, Boolean> originalDestinations = new HashMap<>();
        result.replaceAll((id, value) -> {
            if (value == null || value.length() > 32768 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) throw invalid();
            Path path = Path.of(value);
            if (!path.isAbsolute()) throw invalid();
            if (id == 0) return value;
            String original = source.prefixes().get(id);
            boolean unchanged = PathPrefixCodec.comparisonKey(value).equals(PathPrefixCodec.comparisonKey(original));
            String key = destinationKey(path, compareRealPaths);
            Boolean previousUnchanged = originalDestinations.putIfAbsent(key, unchanged);
            if (previousUnchanged != null && !(previousUnchanged && unchanged)) throw invalid();
            // Historical aliases have distinct literal UNIQUE values and separately referenced IDs.
            return unchanged ? original : value;
        });
        return Map.copyOf(result);
    }

    private static String destinationKey(Path path, boolean compareRealPaths) {
        Path resolved = compareRealPaths ? existingParent(path) : path;
        return PathPrefixCodec.comparisonKey(resolved.normalize().toString());
    }

    /** Resolve the existing directory chain before appending any offline suffix. */
    public static Path existingParent(Path path) {
        Path existing = path;
        while (true) {
            try {
                Path real = existing.toRealPath();
                return existing.equals(path) ? real : real.resolve(path.subpath(existing.getNameCount(), path.getNameCount()));
            } catch (java.nio.file.NoSuchFileException missing) {
                if (existing.getParent() == null) return path;
                existing = existing.getParent();
            } catch (java.io.IOException inaccessible) {
                return path;
            }
        }
    }

    public static BiFunction<TableSpec, List<Object>, List<Object>> mapper(MigrationSchema schema, Paths source,
            Map<Long, String> selected) {
        var destination = new TreeMap<>(destinations(source, selected));
        destination.replaceAll((id, value) -> {
            if (Objects.equals(value, source.prefixes().get(id))) return value;
            Path path = Path.of(value);
            if (path.equals(path.normalize())) return value;
            Path resolved = existingParent(path);
            return resolved.equals(resolved.normalize()) ? resolved.toString() : value;
        });
        String root = destination.get(0L);
        var encodeSource = PathPrefixCodec.archiveEncoder(source.prefixes());
        Map<String, Long> archiveRows = new HashMap<>();
        Map<String, Set<String>> columns = new HashMap<>();
        for (var reference : schema.references()) if (reference.encoding() == MigrationSchema.Encoding.BRACED_PREFIX
                && reference.targetTable().equals("path_prefixes") && reference.targetColumn().equals("id"))
            columns.computeIfAbsent(reference.table(), ignored -> new HashSet<>()).add(reference.column());
        return (table, row) -> {
            if (table.name().equals("path_prefixes")) {
                long id = ((Number) row.get(column(table, "id"))).longValue();
                int pathColumn = column(table, "path");
                if (id <= 0 || !Objects.equals(source.prefixes().get(id), row.get(pathColumn))) throw invalid();
                var result = new ArrayList<>(row);
                result.set(pathColumn, destination.get(id));
                return result;
            }
            var declared = columns.get(table.name());
            if (declared == null) return row;
            long ordinal = archiveRows.merge(table.name(), 1L, Long::sum);
            var result = new ArrayList<>(row);
            boolean workStorage = table.name().equals("work_storage_locations");
            for (String name : declared) {
                if (workStorage && name.equals("windows_path_key")) continue;
                int index = column(table, name);
                String value = (String) row.get(index);
                String encoded;
                try {
                    encoded = encodeSource.apply(value);
                } catch (java.nio.file.InvalidPathException unrepresentable) {
                    throw new UnrepresentablePath(table.name(), name, ordinal);
                }
                if (encoded != null && (encoded.equals("{0}") || encoded.startsWith("{0}/") || encoded.startsWith("{0}\\")))
                    encoded = PathPrefixCodec.resolve(encoded, root, destination::get);
                result.set(index, encoded);
            }
            if (workStorage) {
                int index = column(table, "target_path");
                String stored = (String) result.get(index);
                try {
                    Path resolved = Path.of(PathPrefixCodec.archiveSpelling(stored, destination));
                    if (!resolved.isAbsolute() || resolved.getParent() == null) throw invalid();
                    if (!resolved.equals(resolved.normalize())) {
                        Path parent = existingParent(resolved.getParent());
                        if (!parent.equals(parent.normalize())) throw new UnrepresentablePath(table.name(), "target_path", ordinal);
                        stored = parent.resolve(resolved.getFileName()).toString().replace(java.io.File.separatorChar, '/');
                    } else if (!stored.startsWith("{"))
                        stored = resolved.toString().replace(java.io.File.separatorChar, '/');
                } catch (java.nio.file.InvalidPathException unrepresentable) {
                    throw new UnrepresentablePath(table.name(), "target_path", ordinal);
                }
                result.set(index, stored);
                result.set(column(table, "windows_path_key"), java.io.File.separatorChar == '\\'
                        ? PathPrefixCodec.windowsKey(stored) : null);
            }
            return result;
        };
    }

    private static int column(TableSpec table, String name) {
        for (int i = 0; i < table.columns().size(); i++) if (table.columns().get(i).name().equals(name)) return i;
        throw invalid();
    }
    /** The archive row is one-based. Path values can be private and are excluded from diagnostics. */
    public static final class UnrepresentablePath extends IllegalArgumentException {
        public static final String CODE = "transfer.database-path-unrepresentable";
        private UnrepresentablePath(String table, String column, long ordinal) {
            super("table=" + table + ", column=" + column + ", archiveRow=" + ordinal);
        }
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("transfer.database-path-invalid"); }
}
