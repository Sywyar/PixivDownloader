package top.sywyar.pixivdownload.core.db.pathprefix;

import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.type.StringDataType;
import org.springframework.dao.DataAccessResourceFailureException;
import top.sywyar.pixivdownload.common.PlainFilePathGuard;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.db.MainDatabase;
import top.sywyar.pixivdownload.plugin.api.database.migration.MigrationFiles;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Query;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

import static top.sywyar.pixivdownload.core.db.pathprefix.WorkPathIdentity.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.column;

/** Checks addresses under the proposed mappings while the prefix write transaction is held. */
final class PathPrefixFileCollisions {
    private PathPrefixFileCollisions() {}

    static Long affectedPrefix(MainDatabase database, UnaryOperator<String> before, UnaryOperator<String> after) {
        Path index = null;
        try {
            Path directory = RuntimeFiles.workStorageMigrationDirectory();
            PlainFilePathGuard.requirePlainParent(directory.resolve("path-index"), true);
            index = Files.createTempFile(directory, "prefix-", ".mv");
            MigrationFiles.makePrivate(index);
            try (var store = new MVStore.Builder().fileName(index.toString()).open()) {
                var entries = store.openMap("managed", new MVMap.Builder<String, String>()
                        .keyType(StringDataType.INSTANCE).valueType(StringDataType.INSTANCE));
                return database.read(session -> {
                    Long[] conflict = {null};
                    session.scan(paths("work_storage_locations", "target_path"), row -> {
                        conflict[0] = inspect(entries, (String) row.get("path"), before, after, true);
                        return conflict[0] == null;
                    });
                    if (conflict[0] == null && !entries.isEmpty()) {
                        session.scan(paths("external_work_files", "file_path"), row -> {
                            conflict[0] = inspect(entries, (String) row.get("path"), before, after, false);
                            return conflict[0] == null;
                        });
                    }
                    return conflict[0];
                });
            }
        } catch (IOException | UncheckedIOException | org.h2.mvstore.MVStoreException failure) {
            throw new DataAccessResourceFailureException("Could not verify work paths");
        } finally {
            if (index != null) try { Files.deleteIfExists(index); }
            catch (IOException failure) { throw new DataAccessResourceFailureException("Could not remove the work path index"); }
        }
    }

    private static Query paths(String table, String field) {
        return new Query(table, Map.of("path", column(table, field)), null, List.of(), List.of(), Integer.MAX_VALUE, 0);
    }

    private static Long inspect(MVMap<String, String> entries, String stored, UnaryOperator<String> before,
                                UnaryOperator<String> after, boolean managed) {
        String proposed = after.apply(stored);
        String prefix = Objects.equals(before.apply(stored), proposed) ? "" : stored.substring(1, stored.indexOf('}'));
        Path path;
        try {
            path = Path.of(proposed);
        } catch (java.nio.file.InvalidPathException invalid) {
            return prefix.isEmpty() ? null : Long.valueOf(prefix);
        }
        if (!path.isAbsolute()) return prefix.isEmpty() ? null : Long.valueOf(prefix);
        Path target = destination(path);
        String stem = bucket(target);
        for (var it = entries.keyIterator(stem); it.hasNext();) {
            String key = it.next();
            if (!key.startsWith(stem)) break;
            String previousPrefix = entries.get(key);
            if (prefix.isEmpty() && previousPrefix.isEmpty()) continue;
            Path previous = Path.of(key.substring(stem.length()));
            try {
                if ((managed && previous.equals(target)) || sameDestination(previous, target))
                    return Long.valueOf(prefix.isEmpty() ? previousPrefix : prefix);
            } catch (IOException inaccessible) {
                throw new UncheckedIOException(inaccessible);
            }
        }
        if (managed) entries.putIfAbsent(stem + target, prefix);
        return null;
    }
}
