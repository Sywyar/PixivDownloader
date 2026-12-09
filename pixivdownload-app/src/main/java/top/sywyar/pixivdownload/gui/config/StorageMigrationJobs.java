package top.sywyar.pixivdownload.gui.config;

import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageMigration;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException;
import top.sywyar.pixivdownload.core.database.DatabaseBusyException;
import top.sywyar.pixivdownload.core.database.DatabaseUnavailableException;
import top.sywyar.pixivdownload.core.download.DownloadStepProgress;
import top.sywyar.pixivdownload.i18n.NamespaceMessageResolver;
import top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.NoSuchFileException;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;

/** 桌面与 HTTP 共用一个执行身份，取消在存储事务之间生效。 */
@Service
public final class StorageMigrationJobs implements DesktopWorkStorageMigration {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(StorageMigrationJobs.class);
    private final WorkStorageMigration migration;
    private final NamespaceMessageResolver messages;
    private DownloadStepProgress measurement;
    private Plan prepared;
    private Task latest;
    private Thread worker;
    private boolean closing;

    public StorageMigrationJobs(WorkStorageMigration migration, NamespaceMessageResolver messages) {
        this.migration = migration;
        this.messages = messages;
    }

    @Override public Plan preview() throws IOException {
        Thread generation;
        synchronized (this) {
            if (closing || latest != null && latest.active()) throw new IOException("STORAGE_MIGRATION_BUSY");
            generation = worker;
        }
        WorkStorageMigration.Plan inspected;
        try { inspected = migration.preview(); }
        catch (IOException failure) { throw new IOException(failureCode(failure), failure); }
        synchronized (this) {
            if (closing || generation != worker) throw new IOException("STORAGE_TARGET_CHANGED");
            var token = prepared != null && matches(prepared, inspected) ? prepared.token() : UUID.randomUUID();
            prepared = new Plan(token, inspected.target(), inspected.works(), inspected.files(), inspected.pendingCleanup(),
                    sources(inspected));
            return prepared;
        }
    }

    @Override public synchronized Task start(UUID token) {
        if (closing || latest != null && latest.active()) throw new IllegalStateException("STORAGE_MIGRATION_BUSY");
        if (prepared == null || !prepared.token().equals(token)) throw new IllegalStateException("STORAGE_TARGET_CHANGED");
        Plan confirmed = prepared;
        var receipt = new Task(UUID.randomUUID(), State.RUNNING, 0, 0, confirmed.works(), null, "", null, null, null, Map.of());
        var next = Thread.ofVirtual().name("work-storage-migration").unstarted(() -> run(receipt.id(), confirmed));
        next.start();
        worker = next;
        prepared = null;
        latest = receipt;
        LOG.info("WORK_STORAGE_MIGRATION_ACCEPTED id={} groups={} files={} pendingCleanup={} sources={}", receipt.id(),
                confirmed.works(), confirmed.files(), confirmed.pendingCleanup(), confirmed.sources().size());
        return receipt;
    }

    private void run(UUID id, Plan confirmed) {
        long started = System.nanoTime();
        State outcome = State.FAILED;
        String error = "STORAGE_MIGRATION_FAILED";
        WorkStorageMigration.Result result = null;
        try {
            if (cancelRequested()) throw new CancellationException();
            LOG.info("WORK_STORAGE_MIGRATION_PREFLIGHT id={}", id);
            var actual = migration.preview(this::cancelRequested);
            if (!matches(confirmed, actual)) throw new IOException("STORAGE_TARGET_CHANGED");
            result = ScopedValue.where(DownloadStepProgress.CURRENT, this::measure)
                    .call(() -> migration.migrate(confirmed.target(), this::cancelRequested, this::progress));
            outcome = result.blockedWorks() == 0 ? State.SUCCEEDED : State.PARTIAL;
            error = "";
        } catch (CancellationException cancelled) {
            outcome = State.CANCELLED;
            error = "";
        } catch (Exception failure) {
            error = failureCode(failure);
        } finally {
            var reasons = result == null ? Map.<String, Long>of() : result.cleanupReasons();
            Long pending = result == null ? pendingCleanup(id) : Long.valueOf(result.pendingCleanup());
            Long blockedWorks = result == null ? null : result.blockedWorks();
            Long blockedFiles = result == null ? null : result.blockedFiles();
            Task finished;
            synchronized (this) {
                long works = result == null ? latest.works() : result.works();
                long files = result == null ? latest.files() : result.files();
                finished = new Task(id, outcome, works, files, latest.totalWorks(), null, error,
                        pending, blockedWorks, blockedFiles, reasons);
                latest = finished;
                measurement = null;
            }
            var log = outcome == State.FAILED || outcome == State.PARTIAL ? LOG.atWarn() : LOG.atInfo();
            log.log("WORK_STORAGE_MIGRATION_FINISHED id={} state={} groups={} files={} error={} pendingCleanup={} blockedGroups={} blockedFiles={} cleanupReasons={} elapsedMs={}",
                    id, outcome, finished.works(), finished.files(), error, pending, blockedWorks, blockedFiles, reasons,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }
    }

    private Long pendingCleanup(UUID id) {
        try { return migration.pendingCleanup(); }
        catch (RuntimeException failure) {
            LOG.warn("WORK_STORAGE_MIGRATION_CLEANUP_COUNT_UNAVAILABLE id={} reason={}", id,
                    top.sywyar.pixivdownload.core.asset.StorageDiagnostics.reason(failure));
            return null;
        }
    }

    /** 确认后的执行只接受与预览完全一致的目标、数量和来源分布。 */
    private static boolean matches(Plan confirmed, WorkStorageMigration.Plan actual) {
        return confirmed.target().equals(actual.target()) && confirmed.works() == actual.works()
                && confirmed.files() == actual.files() && confirmed.pendingCleanup() == actual.pendingCleanup()
                && confirmed.sources().equals(sources(actual));
    }

    private static java.util.List<Source> sources(WorkStorageMigration.Plan plan) {
        return plan.sources().stream().map(source -> new Source(source.location(), source.files())).toList();
    }

    private synchronized void progress(long works, long files) {
        update(latest.state(), works, files, "");
        // 每逢已完成作品数翻倍才写一次进度；逐文件字节数由任务状态提供。
        if (Long.bitCount(works) == 1) LOG.info("WORK_STORAGE_MIGRATION_PROGRESS id={} groups={} files={}", latest.id(), works, files);
    }
    private synchronized boolean cancelRequested() { return latest.state() == State.CANCELLING; }

    private synchronized void measure(DownloadStepProgress step) { measurement = step; }

    @Override public synchronized Optional<Task> current() {
        if (measurement == null || latest == null || !latest.active()) return Optional.ofNullable(latest);
        var detail = measurement.display(messages, org.springframework.context.i18n.LocaleContextHolder.getLocale());
        var step = new Step(detail.label(), detail.detail(), detail.unit().name(), detail.completed(), detail.total());
        return Optional.of(new Task(latest.id(), latest.state(), latest.works(), latest.files(), latest.totalWorks(), step, latest.error(), null, null, null, Map.of()));
    }

    @Override public synchronized Task cancel(UUID id) {
        if (latest == null || !latest.id().equals(id)) throw new IllegalStateException("STORAGE_MIGRATION_EXPIRED");
        if (latest.state() == State.RUNNING) update(State.CANCELLING, latest.works(), latest.files(), "");
        return latest;
    }

    private void update(State state, long works, long files, String error) {
        latest = new Task(latest.id(), state, works, files, latest.totalWorks(), null, error, null, null, null, Map.of());
    }

    @PreDestroy void close() throws InterruptedException {
        Thread running;
        synchronized (this) {
            closing = true;
            if (latest != null && latest.active()) cancel(latest.id());
            running = worker;
        }
        if (running != null) running.join();
    }

    static String failureCode(Exception failure) {
        if (failure instanceof WorkStorageUnavailableException) return "WORK_STORAGE_UNAVAILABLE";
        if (failure instanceof DatabaseBusyException) return DatabaseBusyException.CODE;
        if (failure instanceof DatabaseUnavailableException) return "DATABASE_UNAVAILABLE";
        if (failure instanceof NoSuchFileException || failure instanceof java.io.FileNotFoundException) return "STORAGE_SOURCE_MISSING";
        if (failure instanceof FileAlreadyExistsException) return "STORAGE_TARGET_EXISTS";
        return switch (String.valueOf(failure.getMessage())) {
            case "STORAGE_TARGET_CHANGED", "STORAGE_MIGRATION_BUSY", "STORAGE_INCOMPLETE_WORK",
                 "STORAGE_REFERENCE_CHANGED", "STORAGE_CHECKSUM_MISMATCH", "STORAGE_CLEANUP_PENDING", "STORAGE_MIGRATION_EXPIRED" -> failure.getMessage();
            default -> "STORAGE_MIGRATION_FAILED";
        };
    }
}
