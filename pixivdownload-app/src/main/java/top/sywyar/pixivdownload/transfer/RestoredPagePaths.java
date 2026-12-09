package top.sywyar.pixivdownload.transfer;

import org.h2.mvstore.MVMap;
import org.h2.mvstore.MVStore;
import org.h2.mvstore.type.StringDataType;
import top.sywyar.pixivdownload.common.PlainFilePathGuard;
import top.sywyar.pixivdownload.core.asset.ExternalWorkFiles;
import top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixCodec;
import top.sywyar.pixivdownload.plugin.api.database.migration.MigrationFiles;
import top.sywyar.pixivdownload.plugin.api.schema.TableSpec;

import java.io.IOException;
import java.nio.file.*;
import java.util.Map;
import java.util.function.UnaryOperator;

import static top.sywyar.pixivdownload.core.db.pathprefix.WorkPathIdentity.*;

/** Checks restored file identities across different works and prefixes before replacing the target database. */
final class RestoredPagePaths implements AutoCloseable {
    private final Path indexFile;
    private final MVStore store;
    private final MVMap<String, String> pages;
    private final MVMap<String, String> workLocations;
    private long workLocationRows;
    private final Map<Long, String> sourceRoots;
    private final Map<Long, String> targetRoots;
    private final UnaryOperator<String> sourcePrefix;

    RestoredPagePaths(Path file, Map<Long, String> sourceRoots, Map<Long, String> targetRoots) throws IOException {
        indexFile = file;
        this.sourceRoots = sourceRoots;
        sourcePrefix = PathPrefixCodec.archivePrefixLabel(sourceRoots);
        this.targetRoots = targetRoots;
        MigrationFiles.createPrivateFile(file);
        store = new MVStore.Builder().fileName(file.toString()).open();
        pages = store.openMap("pages", new MVMap.Builder<String, String>()
                .keyType(StringDataType.INSTANCE).valueType(StringDataType.INSTANCE));
        workLocations = store.openMap("work-locations", new MVMap.Builder<String, String>()
                .keyType(StringDataType.INSTANCE).valueType(StringDataType.INSTANCE));
    }

    void checkWorkLocation(TableSpec table, java.util.List<Object> original, java.util.List<Object> mapped) {
        int index = column(table, "target_path");
        Path target = destination(Path.of(PathPrefixCodec.archiveSpelling((String) mapped.get(index), targetRoots)));
        String bucket = bucket(target);
        String label = table.name() + " row " + ++workLocationRows + " " + sourcePrefix.apply((String) original.get(index));
        checkOtherKind(pages, bucket, target, label, true);
        for (var it = workLocations.keyIterator(bucket); it.hasNext();) {
            String previous = it.next();
            if (!previous.startsWith(bucket)) break;
            Path other = Path.of(previous.substring(bucket.length()));
            try {
                if (other.equals(target) || sameDestination(other, target))
                    throw new Conflict("transfer.database-path-collision", workLocations.get(previous), label);
            } catch (IOException inaccessible) {
                throw new Conflict("transfer.database-path-unverified", workLocations.get(previous), label);
            }
        }
        workLocations.put(bucket + target, label);
    }

    void check(TableSpec table, java.util.List<Object> original, java.util.List<Object> mapped, String identity) {
        int file = column(table, "file_path");
        String source = PathPrefixCodec.archiveSpelling((String) original.get(file), sourceRoots);
        Path target = Path.of(PathPrefixCodec.archiveSpelling((String) mapped.get(file), targetRoots));
        if (!target.isAbsolute()) return; // An unresolved historical prefix has no target location.
        String type = switch (String.valueOf(original.get(column(table, "work_type")))) {
            case "ARTWORK" -> "ARTWORK";
            case "NOVEL" -> "NOVEL";
            default -> "WORK";
        };
        String page = type + " " + ((Number) original.get(column(table, "work_id"))).longValue()
                + " page " + ((Number) original.get(column(table, "page"))).longValue();
        int rootColumn = column(table, "root_path");
        Path root = Path.of(PathPrefixCodec.archiveSpelling((String) mapped.get(rootColumn), targetRoots));
        if (root.isAbsolute() && !restorablePage(root, target))
            throw new Conflict("transfer.database-page-outside-root", page, "root_path "
                    + sourcePrefix.apply((String) original.get(rootColumn)) + ", file_path "
                    + sourcePrefix.apply((String) original.get(file)));
        String other = "";
        try {
            target = destination(target);
            String bucket = bucket(target);
            checkOtherKind(workLocations, bucket, target, page, false);
            String key = bucket + target;
            for (var it = pages.keyIterator(bucket); it.hasNext();) {
                String previous = it.next();
                if (!previous.startsWith(bucket)) break;
                String[] stored = pages.get(previous).split("\u0000", 3);
                if (stored[0].equals(source) || !identity.isEmpty() && identity.equals(stored[1])) continue;
                other = stored[2];
                if (sameDestination(Path.of(previous.substring(bucket.length())), target))
                    throw new Conflict("transfer.database-path-collision", other, page);
            }
            pages.putIfAbsent(key, source + '\0' + identity + '\0' + page);
        } catch (IOException inaccessible) {
            throw new Conflict("transfer.database-path-unverified", other, page);
        }
    }

    private static int column(TableSpec table, String name) {
        for (int i = 0; i < table.columns().size(); i++) if (table.columns().get(i).name().equals(name)) return i;
        throw new IllegalArgumentException("transfer.database-schema-mismatch");
    }

    private static boolean restorablePage(Path root, Path file) {
        try {
            Path candidate = ExternalWorkFiles.containedPage(root, file);
            if (candidate == null) return false;
            if (exists(candidate)) return PlainFilePathGuard.isPlainRegularFile(candidate);
            Path parent = candidate.getParent();
            return parent.getParent() == null || PlainFilePathGuard.requireDirectoryOpenPrecondition(parent).rejectedNode() == null;
        } catch (NoSuchFileException missing) {
            // Both references can share the same offline root containing a symlink/.. selection.
            if (!file.startsWith(root) || file.getNameCount() <= root.getNameCount()) return false;
            for (Path part : file.subpath(root.getNameCount(), file.getNameCount()))
                if (part.toString().equals("..")) return false;
            return true;
        } catch (IOException inaccessible) {
            return false;
        }
    }

    private static void checkOtherKind(MVMap<String, String> index, String bucket, Path target,
                                       String label, boolean externalIndex) {
        for (var it = index.keyIterator(bucket); it.hasNext();) {
            String previous = it.next();
            if (!previous.startsWith(bucket)) break;
            String stored = index.get(previous);
            String other = externalIndex ? stored.split("\\u0000", 3)[2] : stored;
            try {
                if (sameDestination(Path.of(previous.substring(bucket.length())), target))
                    throw new Conflict("transfer.database-path-collision", other, label);
            } catch (IOException inaccessible) {
                throw new Conflict("transfer.database-path-unverified", other, label);
            }
        }
    }

    static final class Conflict extends IllegalArgumentException {
        final String code;
        Conflict(String code, String first, String second) {
            super(first.isEmpty() ? second : first + " / " + second);
            this.code = code;
        }
    }

    @Override public void close() throws IOException {
        try { store.close(); }
        finally { Files.deleteIfExists(indexFile); }
    }
}
