package top.sywyar.pixivdownload.core.asset.storage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import top.sywyar.pixivdownload.core.asset.DownloadDirectories;
import top.sywyar.pixivdownload.core.asset.StorageDiagnostics;
import top.sywyar.pixivdownload.core.asset.artwork.ArtworkFileLocator;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageInventory.Kind;
import top.sywyar.pixivdownload.core.download.LocalWorkAssetService;
import top.sywyar.pixivdownload.core.work.directory.DirectoryTemplateException;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.service.WorkDeletionException;
import top.sywyar.pixivdownload.core.work.service.WorkFileLock;
import top.sywyar.pixivdownload.i18n.MessageBundles;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/** 用户显式发起的逐作品迁移，切换下载默认值不触发此服务。 */
@Service
public final class WorkStorageMigration {
    private static final Logger LOG = LoggerFactory.getLogger(WorkStorageMigration.class);
    private static final int PAGE_SIZE = 128;
    private final AtomicBoolean busy = new AtomicBoolean();
    private final WorkStorage storage;
    private final WorkStorageInventory inventory;
    private final LocalWorkAssetService assets;
    private final ArtworkFileLocator artworkFiles;
    private final DownloadDirectories directories;
    private final WorkStorageTransfer transfer;
    private final WorkStorageCleanup cleanup;

    WorkStorageMigration(WorkStorage storage, WorkStorageInventory inventory, LocalWorkAssetService assets,
                         ArtworkFileLocator artworkFiles, DownloadDirectories directories,
                         WorkStorageTransfer transfer, WorkStorageCleanup cleanup) {
        this.storage = storage;
        this.inventory = inventory;
        this.assets = assets;
        this.artworkFiles = artworkFiles;
        this.directories = directories;
        this.transfer = transfer;
        this.cleanup = cleanup;
    }

    /** 实际生效的目的地、待迁作品组和文件数、待核验的旧副本数，以及待迁文件当前所在的位置。 */
    public record Plan(String target, long works, long files, long pendingCleanup, List<Source> sources) {
        public Plan { sources = List.copyOf(sources); }
    }
    /** 一个现有位置上的待迁文件数。 */
    public record Source(String location, long files) {}
    /** 本次已切换的组和文件数、历次遗留的清理记录数，以及本次受阻的组数和已识别的文件数。 */
    public record Result(long works, long files, long pendingCleanup, long blockedWorks, long blockedFiles,
                         Map<String, Long> cleanupReasons) {
        public Result { cleanupReasons = Map.copyOf(cleanupReasons); }
    }

    public long pendingCleanup() { return cleanup.count(); }

    public Plan preview() throws IOException {
        return preview(() -> false);
    }

    public Plan preview(BooleanSupplier cancelled) throws IOException {
        enter();
        try {
            URI target = destination();
            var totals = new Totals();
            long indexed = storage.locations().countOutside(target);
            if (indexed != 0 || !target.equals(WorkStorageReference.FILESYSTEM))
                visit(target, cancelled, (kind, id, files, sources) -> totals.add(sources), id -> totals.works++);
            // 未能归属到作品的对象不能由迁移程序猜测归属或删除。
            if (totals.remoteFiles != indexed) throw new IOException("STORAGE_INCOMPLETE_WORK");
            return new Plan(target.toASCIIString(), totals.works, totals.files, cleanup.count(), totals.sources());
        } finally { busy.set(false); }
    }

    public Result migrate(String expectedTarget) throws IOException {
        return migrate(expectedTarget, () -> false, (works, files) -> {});
    }

    public Result migrate(String expectedTarget, BooleanSupplier cancelled, BiConsumer<Long, Long> progress) throws IOException {
        enter();
        var totals = new Totals();
        var cleanupReasons = new TreeMap<String, Long>();
        try {
            URI target = destination();
            if (!target.toASCIIString().equals(expectedTarget)) throw new IOException("STORAGE_TARGET_CHANGED");
            LOG.info(MessageBundles.getForLog("storage.migration.log.start", target.getScheme()));
            transfer.recoverStaging();
            recover(cancelled, cleanupReasons);
            var blocked = new Totals();
            if (!target.equals(WorkStorageReference.FILESYSTEM) || storage.locations().countOutside(target) != 0) {
                visit(target, cancelled, (kind, id, files, sources) -> {
                    if (!cleanupReasons.isEmpty()) {
                        try { storage.locations().requireNoPending(files); }
                        catch (IOException pending) {
                            if (!"STORAGE_CLEANUP_PENDING".equals(pending.getMessage())) throw pending;
                            blocked.add(sources);
                            return;
                        }
                    }
                    try (var reservation = reserve(kind, id, sources.keySet())) {
                        var retired = copy(kind, id, files, sources, target);
                        totals.add(sources);
                        progress.accept(totals.works, totals.files);
                        for (var item : retired)
                            attemptCleanup(item, cancelled, cleanupReasons, () -> retire(item, item.originalPath()));
                    }
                }, id -> {
                    if (Long.bitCount(++blocked.incompleteWorks) == 1)
                        LOG.warn("WORK_STORAGE_MIGRATION_SKIPPED kind=ARTWORK workId={} reason=STORAGE_INCOMPLETE_WORK incompleteGroups={}",
                                id, blocked.incompleteWorks);
                });
            }
            if (storage.locations().countOutside(target) != blocked.remoteFiles) throw new IOException("STORAGE_INCOMPLETE_WORK");
            checkCancellation(cancelled);
            return new Result(totals.works, totals.files, cleanup.count(), blocked.works + blocked.incompleteWorks,
                    blocked.files, cleanupReasons);
        } finally { busy.set(false); }
    }

    private URI destination() throws IOException {
        URI location = storage.defaultLocation();
        storage.engine(location);
        return location;
    }

    private List<WorkStorageCleanup.Item> copy(Kind kind, long id, List<Path> files,
                                               Map<Path, WorkStorageReference> sources, URI destination) throws IOException {
        var targets = new LinkedHashMap<Path, WorkStorageReference>();
        sources.keySet().forEach(path -> targets.put(path, WorkStorage.newReference(destination, path)));
        var retired = new ArrayList<WorkStorageCleanup.Item>();
        Runnable membership = () -> {
            if (kind == Kind.NOVEL) assets.recordNovelMigration(id, files);
        };
        transfer.copy(sources, targets, hashes -> {
            if (kind == Kind.PARTIAL) {
                try { inventory.verifyPartial(id, hashes); }
                catch (IOException failed) { throw new UncheckedIOException(failed); }
            }
            retired.addAll(cleanup.switchReferences(kind, id, sources, targets, hashes, membership));
        });
        return retired;
    }

    private void enter() throws IOException {
        if (!busy.compareAndSet(false, true)) throw new IOException("STORAGE_MIGRATION_BUSY");
    }

    private static void checkCancellation(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new CancellationException();
    }

    private static final class Totals {
        long works, files, remoteFiles, incompleteWorks;
        // 键是作品已登记的存储位置，数量随配置过的位置增长，而不是随作品数增长。
        private final Map<URI, Long> locations = new HashMap<>();
        void add(Map<Path, WorkStorageReference> sources) {
            works++;
            files += sources.size();
            remoteFiles += sources.values().stream().filter(ref -> !ref.location().equals(WorkStorageReference.FILESYSTEM)).count();
            sources.values().forEach(ref -> locations.merge(ref.location(), 1L, Long::sum));
        }
        List<Source> sources() {
            return locations.entrySet().stream().map(entry -> new Source(entry.getKey().toASCIIString(), entry.getValue()))
                    .sorted(Comparator.comparingLong(Source::files).reversed().thenComparing(Source::location)).toList();
        }
    }

    @FunctionalInterface
    private interface Action {
        void accept(Kind kind, long id, List<Path> files, Map<Path, WorkStorageReference> sources) throws IOException;
    }

    private void visit(URI target, BooleanSupplier cancelled, Action action, LongConsumer skipIncompleteArtwork) throws IOException {
        for (Kind kind : Kind.values()) {
            long cursor = 0;
            while (true) {
                checkCancellation(cancelled);
                var ids = inventory.ids(kind, cursor, PAGE_SIZE);
                if (ids.isEmpty()) break;
                for (long id : ids) {
                    checkCancellation(cancelled);
                    try (var lease = lock(kind, id)) {
                        var sources = new LinkedHashMap<Path, WorkStorageReference>();
                        List<Path> files;
                        try { files = files(kind, id, target); }
                        catch (ArtworkFileLocator.IncompleteArtworkFileNames incomplete) {
                            // Do not infer which files belong to this work. The remote registration total still has to reconcile.
                            skipIncompleteArtwork.accept(id);
                            continue;
                        }
                        var paths = files.stream().map(file -> file.toAbsolutePath().normalize()).toList();
                        var registered = storage.locations().findAll(paths);
                        for (Path path : paths) {
                            var ref = registered.get(path);
                            if (ref == null) ref = WorkStorageReference.file(path);
                            if (!ref.location().equals(target)) sources.put(path, ref);
                        }
                        if (!sources.isEmpty()) action.accept(kind, id, files, sources);
                    } catch (CancellationException stopped) {
                        throw stopped;
                    } catch (IOException | RuntimeException failure) {
                        LOG.warn(MessageBundles.getForLog("storage.migration.log.failed", kind, id, StorageDiagnostics.reason(failure)));
                        if (failure instanceof UncheckedIOException io) throw io.getCause();
                        throw failure;
                    }
                }
                cursor = ids.getLast();
            }
        }
    }

    private List<Path> files(Kind kind, long id, URI target) throws IOException {
        return switch (kind) {
            case ARTWORK -> assets.migrationSources(WorkType.ARTWORK, id, target.equals(WorkStorageReference.FILESYSTEM));
            case NOVEL -> assets.migrationSources(WorkType.NOVEL, id, target.equals(WorkStorageReference.FILESYSTEM),
                    storage.locations()::hasPending);
            case PARTIAL -> assets.isReadOnly(WorkType.ARTWORK, id) ? List.of() : inventory.partialFiles(id);
            case SERIES, MANGA_SERIES -> inventory.seriesFiles(kind, id);
        };
    }

    private static WorkFileLock lock(Kind kind, long id) {
        return switch (kind) {
            case ARTWORK, PARTIAL -> WorkFileLock.acquire(WorkType.ARTWORK, id);
            case NOVEL -> WorkFileLock.acquire(WorkType.NOVEL, id);
            case SERIES -> WorkFileLock.acquireSeries(WorkType.NOVEL, id);
            case MANGA_SERIES -> WorkFileLock.acquireSeries(WorkType.ARTWORK, id);
        };
    }

    private DownloadDirectories.DeletionReservation reserve(Kind kind, long id, Collection<Path> files) throws IOException {
        return switch (kind) {
            case ARTWORK, PARTIAL -> artworkFiles.reserveOutputs(id, files);
            case NOVEL -> assets.reserveNovelMigration(id, files);
            case SERIES, MANGA_SERIES -> directories.reserveDeletion(files);
        };
    }

    private WorkStorageReference physical(Path path) {
        return storage.registered(path).orElseGet(() -> WorkStorageReference.file(path));
    }

    private void recover(BooleanSupplier cancelled, Map<String, Long> reasons) {
        String cursor = "";
        while (true) {
            checkCancellation(cancelled);
            var pending = cleanup.pending(cursor, PAGE_SIZE);
            if (pending.isEmpty()) return;
            for (var item : pending) {
                attemptCleanup(item, cancelled, reasons, () -> {
                    try (var lease = lock(item.kind(), item.workId())) {
                        Path path;
                        WorkStorageCleanup.Item current;
                        DownloadDirectories.DeletionReservation reservation;
                        synchronized (directories) {
                            current = cleanup.current(item.id());
                            path = cleanup.path(current);
                            reservation = reserveCleanup(current, path);
                        }
                        try (reservation) { retire(current, path); }
                    }
                });
            }
            cursor = pending.getLast().id();
        }
    }

    private DownloadDirectories.DeletionReservation reserveCleanup(WorkStorageCleanup.Item item, Path path) throws IOException {
        try {
            if (item.source().location().equals(WorkStorageReference.FILESYSTEM) && !path.equals(item.originalPath()))
                return reserve(item.kind(), item.workId(), List.of(path, item.originalPath()));
            return reserve(item.kind(), item.workId(), List.of(path));
        } catch (DirectoryTemplateException conflict) {
            if (!"occupied".equals(conflict.reason()) || !conflict.configurationKey().isEmpty()) throw conflict;
            throw new IOException("STORAGE_PATH_OCCUPIED");
        } catch (WorkDeletionException conflict) {
            if (conflict.reason() != WorkDeletionException.Reason.INCOMPLETE_FILE_OWNERSHIP) throw conflict;
            throw new IOException("STORAGE_OWNERSHIP_CONFLICT");
        }
    }

    @FunctionalInterface
    private interface Retirement { void run() throws IOException; }

    private static void attemptCleanup(WorkStorageCleanup.Item item, BooleanSupplier cancelled,
                                       Map<String, Long> reasons, Retirement retirement) {
        checkCancellation(cancelled);
        try { retirement.run(); }
        catch (IOException | UncheckedIOException failure) {
            checkCancellation(cancelled);
            String reason = StorageDiagnostics.reason(failure);
            if (reasons.merge(reason, 1L, Long::sum) == 1)
                LOG.warn(MessageBundles.getForLog("storage.migration.log.cleanup", item.kind(), item.workId(), reason));
        }
    }

    private void retire(WorkStorageCleanup.Item item, Path path) throws IOException {
        var original = WorkStorageReference.file(item.originalPath());
        var target = item.target();
        if (target.location().equals(WorkStorageReference.FILESYSTEM)) {
            if (!target.equals(original)) throw new IOException("STORAGE_REFERENCE_CHANGED");
            target = WorkStorageReference.file(path);
        }
        if (!physical(path).equals(target) || target.equals(item.source()))
            throw new IOException("STORAGE_REFERENCE_CHANGED");
        if (item.source().location().equals(WorkStorageReference.FILESYSTEM)
                && !original.equals(item.source())) throw new IOException("STORAGE_REFERENCE_CHANGED");
        transfer.verify(target, item.digest());
        transfer.remove(item.source(), item.digest(), () -> cleanup.finish(item));
    }
}
