package top.sywyar.pixivdownload.core.db.pathprefix;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.core.db.MainDatabase;
import top.sywyar.pixivdownload.core.db.schema.DatabaseInitializer;
import top.sywyar.pixivdownload.core.download.db.PathPrefixStartupMigration;
import top.sywyar.pixivdownload.core.work.directory.WorkDirectoryTemplate;
import top.sywyar.pixivdownload.plugin.api.storage.relational.DatabaseSession;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Expression;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Query;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.*;

import static top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixCodec.comparisonKey;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.Operator.*;

/** Folds work directories registered by legacy file journals into their shared roots. */
@Slf4j
@Component
public final class ArtworkPathPrefixRepair {
    static final String REPAIR = "journal-work-prefixes-v1";
    private static final String MARKERS = "startup_repairs";
    private final MainDatabase database;
    private final PathPrefixCodec codec;
    private final PathPrefixColumns columns;
    private final DownloadConfig config;
    private final DatabaseInitializer initializer;

    public ArtworkPathPrefixRepair(MainDatabase database, PathPrefixCodec codec, PathPrefixColumns columns,
                                 DownloadConfig config, DatabaseInitializer initializer) {
        this.database = database;
        this.codec = codec;
        this.columns = columns;
        this.config = config;
        this.initializer = initializer;
    }

    public int runOnce() {
        if (!database.available()) return 0;
        return codec.changeMappings(() -> database.transaction(s -> {
            var marker = call(EQUAL, column(MARKERS, "repair_id"), value(REPAIR));
            if (!s.query(new Query(MARKERS, Map.of("repair_id", column(MARKERS, "repair_id")), marker,
                    List.of(), List.of(), 1, 0)).isEmpty()) return 0;
            if (!rootMatchesMarker()) {
                log.warn("Deferring work directory prefix repair until the download root is reconciled");
                return 0;
            }
            // The unique claim is visible only when all data changes commit.
            if (s.insert(MARKERS, Map.of("repair_id", REPAIR), DatabaseSession.Conflict.ignore()) == 0) return 0;
            List<PathPrefix> prefixes = codec.snapshot();
            if (prefixes.isEmpty()) return 0;
            int removed = repair(s, prefixes);
            if (removed > 0) codec.reload();
            return removed;
        }), count -> count > 0);
    }

    private boolean rootMatchesMarker() {
        if (!codec.isSymbolicRootActive()) return true;
        Path marker = RuntimeFiles.resolveDownloadRootMarkerPath();
        try {
            return Files.notExists(marker) || comparisonKey(Files.readString(marker, StandardCharsets.UTF_8))
                    .equals(comparisonKey(codec.getSymbolicRootPath()));
        } catch (IOException failure) {
            throw new UncheckedIOException("Unable to read the download root marker", failure);
        }
    }

    private record Owner(String type, long id) {}

    private int repair(DatabaseSession s, List<PathPrefix> prefixes) throws SQLException {
        String root = config.getRootFolder();
        var original = PathPrefixCodec.snapshot(root, prefixes);
        var retainedRoots = new HashSet<String>();
        var configuredRoots = new HashSet<String>();
        var fixedRoots = new HashSet<String>();
        var idTemplates = new ArrayList<WorkDirectoryTemplate>();
        var templates = new HashSet<>(config.directoryOverrides().values());
        templates.add(config.directoryTemplate(null));
        for (String text : templates) {
            if (text.isBlank()) continue;
            var template = WorkDirectoryTemplate.parse(text);
            String key = comparisonKey(template.fixedPrefix().toAbsolutePath().normalize().toString());
            configuredRoots.add(key);
            if (template.fixedPrefix().isAbsolute()) fixedRoots.add(key);
            if (!text.replace("{artwork_id}", "").contains("{")) idTemplates.add(template);
        }
        try {
            for (String folder : PathPrefixStartupMigration.classifierPrefixes(root))
                addConfiguredRoot(original, folder, configuredRoots, fixedRoots);
        } catch (IOException failure) {
            throw new UncheckedIOException("Unable to read configured path roots", failure);
        }

        scan(s, "collections", "id", List.of("download_root"), row -> {
            String path = (String) row.get("download_root");
            if (path != null && !path.isBlank()) addConfiguredRoot(original, path, configuredRoots, fixedRoots);
        });
        retainedRoots.addAll(configuredRoots);
        var keys = new HashSet<String>();
        for (var prefix : prefixes) {
            String key = comparisonKey(prefix.path());
            if (!keys.add(key)) retainedRoots.add(key); // Historically equivalent aliases can have different owners.
        }
        var claims = new HashMap<String, Owner>();
        scan(s, "download_directories", "claim_id", List.of("work_type", "work_id", "directory"), row -> {
            String directory = comparisonKey(original.resolve((String) row.get("directory")));
            if (keys.contains(directory) && claims.putIfAbsent(directory,
                    new Owner((String) row.get("work_type"), (Long) row.get("work_id"))) != null) {
                retainedRoots.add(directory);
            }
        });
        var candidates = new HashSet<Long>();
        for (var table : List.of("artworks", "artwork_partial_downloads", "novels")) {
            boolean novel = table.equals("novels");
            String pk = novel ? "novel_id" : "artwork_id";
            scan(s, table, pk, List.of("folder"), row -> {
                String stored = (String) row.get("folder");
                Long prefix = PathPrefixCodec.storedPrefixId(stored);
                if (prefix == null || prefix == 0 || stored.indexOf('}') != stored.length() - 1) return;
                long id = (Long) row.get(pk);
                String directory = comparisonKey(original.resolve(stored));
                if (retainedRoots.contains(directory) || !underRoot(directory, configuredRoots)) return;
                var owner = claims.get(directory);
                if (owner != null) {
                    if (owner.equals(new Owner(novel ? "NOVEL" : "ARTWORK", id))) candidates.add(prefix);
                } else if (!novel && idTemplates.stream().anyMatch(template ->
                        comparisonKey(template.resolve(Map.of("artworkId", Long.toString(id))).toString()).equals(directory))) {
                    candidates.add(prefix);
                }
            });
        }
        initializer.retainAdditionalPathReferences(candidates);
        if (candidates.isEmpty()) return 0;
        // Object storage looks up each location by its exact parent prefix.
        scan(s, "work_storage_locations", "object_key", List.of("target_path"),
                row -> candidates.remove(PathPrefixCodec.storedPrefixId((String) row.get("target_path"))));
        if (candidates.isEmpty()) return 0;
        var remaining = prefixes.stream().filter(p -> !candidates.contains(p.id())).toList();
        var repaired = PathPrefixCodec.snapshot(root, remaining);
        var removable = new HashSet<Long>();
        for (var prefix : prefixes) {
            if (!candidates.contains(prefix.id())) continue;
            String stored = repaired.encode(prefix.path());
            Long parent = PathPrefixCodec.storedPrefixId(stored);
            String path = comparisonKey(prefix.path());
            if (parent == null || parent == 0 && underRoot(path, fixedRoots)) continue;
            if (path.equals(comparisonKey(repaired.resolve(stored)))) removable.add(prefix.id());
        }
        if (removable.isEmpty()) return 0;
        rewriteReferences(s, original, repaired, removable);
        for (long id : removable) {
            if (s.delete("path_prefixes", call(EQUAL, column("path_prefixes", "id"), value(id))) != 1)
                throw new IllegalStateException("Path prefix changed during repair");
        }
        return removable.size();
    }

    private void rewriteReferences(DatabaseSession s, StoredPathCodec original, StoredPathCodec repaired,
                                   Set<Long> removable) throws SQLException {
        for (var table : columns.all()) {
            scan(s, table.table(), table.idColumn(), table.columns(), row -> {
                var changes = new LinkedHashMap<String, Expression>();
                for (var name : table.columns()) {
                    String old = (String) row.get(name);
                    if (!removable.contains(PathPrefixCodec.storedPrefixId(old))) continue;
                    String physical = original.resolve(old);
                    String updated = repaired.encode(physical);
                    if (!comparisonKey(physical).equals(comparisonKey(repaired.resolve(updated))))
                        throw new IllegalStateException("Path prefix repair changed a stored destination");
                    changes.put(name, value(updated));
                }
                if (!changes.isEmpty() && s.update(table.table(), changes, call(EQUAL, column(table.table(), table.idColumn()),
                        value(row.get(table.idColumn())))) != 1) throw new IllegalStateException("Path reference changed during repair");
            });
        }
    }

    private static void addConfiguredRoot(StoredPathCodec codec, String stored, Set<String> configured, Set<String> fixed) {
        String key = comparisonKey(codec.resolve(stored));
        configured.add(key);
        if (!Long.valueOf(0).equals(PathPrefixCodec.storedPrefixId(stored))) fixed.add(key);
    }

    private static boolean underRoot(String path, Set<String> roots) {
        for (String root : roots) {
            if (!root.isEmpty() && path.startsWith(root.endsWith("/") ? root : root + "/")) return true;
        }
        return false;
    }

    @FunctionalInterface
    private interface RowAction { void accept(Map<String, Object> row) throws SQLException; }

    private static void scan(DatabaseSession session, String table, String pk, List<String> fields, RowAction action) throws SQLException {
        var select = new LinkedHashMap<String, Expression>();
        var key = column(table, pk);
        select.put(pk, key);
        fields.forEach(name -> select.put(name, column(table, name)));
        Object last = null;
        while (true) {
            var rows = session.query(new Query(table, select, last == null ? null : call(GREATER, key, value(last)),
                    List.of(), List.of(new Query.Order(key, false, false)), 256, 0));
            if (rows.isEmpty()) return;
            for (var row : rows) action.accept(row);
            last = rows.getLast().get(pk);
        }
    }
}
