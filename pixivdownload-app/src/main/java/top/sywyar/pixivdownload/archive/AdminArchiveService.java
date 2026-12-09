package top.sywyar.pixivdownload.archive;

import top.sywyar.pixivdownload.config.RuntimeFiles;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorage;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference;
import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.util.function.ThrowingConsumer;
import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.core.appconfig.ArchiveConfig;
import top.sywyar.pixivdownload.common.PlainFilePathGuard;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.core.metadata.sidecar.WorkSidecarFiles;
import top.sywyar.pixivdownload.i18n.AppMessages;
import top.sywyar.pixivdownload.core.archive.ArchiveExportEntry;
import top.sywyar.pixivdownload.core.archive.ArchiveExportRules;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import top.sywyar.pixivdownload.quota.response.ArchiveStatusResponse.SourceDeletion;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

@Slf4j
@Service
public class AdminArchiveService {

    private static final java.util.regex.Pattern OWNED_ARCHIVE = java.util.regex.Pattern.compile(
            "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\\.zip(?:\\.part)?");
    private final ArchiveConfig config;
    private final WorkStorage storage;
    private final DownloadConfig downloadConfig;
    private final PixivDatabase pixivDatabase;
    private final AppMessages messages;
    private final TaskExecutor archiveTaskExecutor;

    public AdminArchiveService(ArchiveConfig config,
                            DownloadConfig downloadConfig,
                            PixivDatabase pixivDatabase,
                            AppMessages messages,
                            @Qualifier("archiveTaskExecutor") TaskExecutor archiveTaskExecutor, WorkStorage storage) {
        this.config = config;
        this.downloadConfig = downloadConfig;
        this.pixivDatabase = pixivDatabase;
        this.messages = messages;
        this.archiveTaskExecutor = archiveTaskExecutor;
        this.storage = storage;
    }

    /** token → 压缩包信息 */
    private final ConcurrentHashMap<String, ArchiveEntry> archiveMap = new ConcurrentHashMap<>();

    public boolean hasArchiveFolder(Path folder) {
        return PlainFilePathGuard.isPlainDirectory(folder) || storage.hasRegisteredBelow(folder);
    }

    public String triggerAdminArchive(List<Path> folders) {
        if (pixivDatabase.isUnavailable()) throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
        String token = UUID.randomUUID().toString();
        long expireTime = System.currentTimeMillis()
                + (long) config.getExpireMinutes() * 60_000;
        ArchiveEntry entry = new ArchiveEntry(token, expireTime);
        entry.setExportType("pack");
        entry.setWorkCount(folders == null ? 0 : folders.size());
        archiveMap.put(token, entry);
        List<Path> snapshot = folders == null ? List.of() : new ArrayList<>(folders);
        submitArchive(entry, taskToken -> buildFolderArchive(taskToken, snapshot));
        return token;
    }

    /**
     * 管理员按文件清单打包。exportType 标注任务来源（如 artworks / novels），
     * 供任务列表展示；afterReady 仅在打包成功后执行（如导出后删除源文件）。
     */
    public String triggerAdminFileArchive(List<ArchiveExportEntry> items, String exportType, int workCount,
                                          Runnable afterReady) {
        return triggerAdminFileArchive(items, exportType, workCount, afterReady, () -> () -> {});
    }

    public String triggerAdminFileArchive(List<ArchiveExportEntry> items, String exportType, int workCount,
                                          Runnable afterReady, java.util.function.Supplier<AutoCloseable> sourceLease) {
        return queueAdminFileArchive(items, exportType, workCount, 0, checkedCompletion(afterReady), sourceLease);
    }

    String queueAdminFileArchive(List<ArchiveExportEntry> items, String exportType, int workCount, int requestedDeletions,
                                 BiConsumer<Map<ArchivedPath, String>, Runnable> afterReady,
                                 java.util.function.Supplier<AutoCloseable> sourceLease) {
        if (pixivDatabase.isUnavailable()) throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
        String token = UUID.randomUUID().toString();
        long expireTime = System.currentTimeMillis()
                + (long) config.getExpireMinutes() * 60_000;
        ArchiveEntry entry = new ArchiveEntry(token, expireTime);
        entry.setExportType(exportType);
        entry.setWorkCount(workCount);
        if (requestedDeletions > 0) entry.sourceDeletion = new SourceDeletion("pending", requestedDeletions, 0);
        archiveMap.put(token, entry);
        List<ArchiveExportEntry> snapshot = items == null ? List.of() : new ArrayList<>(items);
        submitArchive(entry, taskToken -> {
            try (var ignored = sourceLease.get()) {
                buildAdminFileArchive(taskToken, snapshot, afterReady);
            }
        });
        return token;
    }

    /** 管理员侧所有未过期的压缩任务（含导出与打包），按创建时间倒序。 */
    public List<ArchiveEntry> listAdminArchives() {
        long now = System.currentTimeMillis();
        return archiveMap.values().stream()
                .filter(e -> e.getExpireTime() > now)
                .sorted(Comparator.comparingLong(ArchiveEntry::getCreatedTime).reversed())
                .toList();
    }

    private void submitArchive(ArchiveEntry entry, ThrowingConsumer<String> task) {
        try {
            if (pixivDatabase.isUnavailable()) throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
            archiveTaskExecutor.execute(() -> {
                long started = System.nanoTime();
                log.info("Archive started runId={} requestedWorks={}", entry.diagnosticId, entry.getWorkCount());
                try {
                    if (pixivDatabase.isUnavailable()) throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
                    task.acceptWithException(entry.getToken());
                    String state = entry.getStatus();
                    if (("pending".equals(state) || "creating".equals(state)) && entry.getExpireTime() <= System.currentTimeMillis()) state = "expired";
                    var deletion = entry.getSourceDeletion();
                    boolean incomplete = "failed".equals(deletion.status()) || "partial".equals(deletion.status());
                    log.atLevel(incomplete ? org.slf4j.event.Level.WARN : org.slf4j.event.Level.INFO)
                            .log("Archive finished runId={} state={} files={} sourceDeletion={} deletedWorks={} requestedDeletions={} elapsedMs={}",
                                    entry.diagnosticId, state, entry.getFileCount(), deletion.status(), deletion.deletedWorks(), deletion.requestedWorks(),
                                    (System.nanoTime() - started) / 1_000_000);
                } catch (Exception failure) {
                    synchronized (entry) {
                        if (archiveMap.get(entry.getToken()) == entry && !"cancelled".equals(entry.getStatus())) {
                            entry.setStatus("error");
                        }
                    }
                    log.atLevel("cancelled".equals(entry.getStatus()) ? org.slf4j.event.Level.INFO : org.slf4j.event.Level.ERROR)
                            .log("Archive finished runId={} state={} errorType={} elapsedMs={}", entry.diagnosticId, entry.getStatus(),
                                    failure.getClass().getSimpleName(), (System.nanoTime() - started) / 1_000_000);
                }
            });
        } catch (RuntimeException failure) {
            archiveMap.remove(entry.getToken(), entry);
            log.warn("Archive submission rejected runId={} errorType={}", entry.diagnosticId, failure.getClass().getSimpleName());
            throw failure;
        }
    }

    private void buildFolderArchive(String token, List<Path> folders) throws Exception {
        buildArchive(token, folders.isEmpty() ? null : writer -> writeFolderItems(folders, writer), null);
    }

    private void writeFolderItems(List<Path> folders, ThrowingConsumer<ArchiveExportEntry> writer) throws Exception {
        Path archiveDir = RuntimeFiles.archiveDirectory().toAbsolutePath().normalize();
        for (Path folder : folders) {
            Path source = folder.toAbsolutePath().normalize();
            // 输入不能包含输出目录，也不能位于输出目录内。
            if (archiveDir.startsWith(source) || source.startsWith(archiveDir)) {
                throw new IOException("Archive source overlaps its output directory");
            }
            Set<Path> remote = new HashSet<>();
            storage.forEachRegisteredBelow(source, file -> {
                if (remote.add(file)) writeFolderItem(source, file, writer);
            });
            if (!Files.notExists(source, LinkOption.NOFOLLOW_LINKS) || remote.isEmpty()) {
                if (!PlainFilePathGuard.isPlainDirectory(source)) throw new IOException("Unsafe archive directory: " + source);
                try (var stream = Files.walk(source)) {
                    var iterator = stream.iterator();
                    while (iterator.hasNext()) {
                        Path file = iterator.next();
                        if (PlainFilePathGuard.isPlainDirectory(file)) continue;
                        PlainFilePathGuard.requirePlainRegularFile(file);
                        if (!remote.contains(file)) writeFolderItem(source, file, writer);
                    }
                }
            }
        }
    }

    private static void writeFolderItem(Path source, Path file, ThrowingConsumer<ArchiveExportEntry> writer) {
        if (WorkSidecarFiles.isSidecarFile(file)) return;
        String name = source.getFileName() + "/" + source.relativize(file).toString().replace('\\', '/');
        writer.accept(ArchiveExportEntry.file(file, name));
    }

    private static BiConsumer<Map<ArchivedPath, String>, Runnable> checkedCompletion(Runnable afterReady) {
        if (afterReady == null) return null;
        return (archived, ignored) -> {
            try {
                for (var entry : archived.entrySet()) {
                    top.sywyar.pixivdownload.core.asset.StagedFileDeletion.verifyArchivedFiles(
                            Map.of(entry.getKey().path(), entry.getValue()));
                }
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            afterReady.run();
        };
    }

    private void buildAdminFileArchive(String token, List<ArchiveExportEntry> items,
                                       BiConsumer<Map<ArchivedPath, String>, Runnable> afterReady) throws Exception {
        buildArchive(token, items.isEmpty() ? null : writer -> {
            for (var item : items) writer.acceptWithException(item);
        }, afterReady);
    }

    private void buildArchive(String token, ThrowingConsumer<ThrowingConsumer<ArchiveExportEntry>> items,
                              BiConsumer<Map<ArchivedPath, String>, Runnable> afterReady) throws Exception {
        if (pixivDatabase.isUnavailable()) throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
        ArchiveEntry entry = archiveMap.get(token);
        if (entry == null) return;

        synchronized (entry) {
            if (archiveMap.get(token) != entry || "cancelled".equals(entry.getStatus()) || entry.getExpireTime() <= System.currentTimeMillis()) return;
            entry.setStatus("creating");
        }

        if (items == null) {
            log.info("ARCHIVE_EMPTY operation={} files=0", entry.diagnosticId);
            entry.setStatus("empty");
            return;
        }

        boolean completeArchive = false;
        try {
            Path archiveDir = RuntimeFiles.archiveDirectory();
            Path archivePath = archiveDir.resolve(token + ".zip");
            PlainFilePathGuard.requirePlainParent(archivePath, true);
            var entryNames = new ArchiveExportRules.EntryNames();
            Set<Long> startedWorks = new HashSet<>();
            int[] written = {0};
            Map<ArchivedPath, ArchivedSource> sources = new LinkedHashMap<>();

            try (ZipOutputStream zos = new ZipOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(archivePath, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS),
                            64 * 1024))) {
                entry.setArchivePath(archivePath);
                zos.setLevel(Deflater.BEST_COMPRESSION);

                items.acceptWithException(item -> {
                    if (pixivDatabase.isUnavailable()) throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
                    if (archiveMap.get(token) != entry || "cancelled".equals(entry.getStatus()) || entry.getExpireTime() <= System.currentTimeMillis()) {
                        throw new IOException("Archive task is no longer active");
                    }
                    if (item == null) throw new IOException("Missing archive item");
                    if (item.workId() != null && startedWorks.add(item.workId())) {
                        entry.setProcessedWorks(startedWorks.size());
                    }
                    String entryName = entryNames.reserve(item.entryName());
                    try {
                        byte[] bytes = item.bytes();
                        if (bytes != null) {
                            zos.putNextEntry(new ZipEntry(entryName));
                            zos.write(bytes);
                            zos.closeEntry();
                            written[0]++;
                        } else {
                            var selected = item.sourceReference();
                            Path path = item.sourcePath().toAbsolutePath().normalize();
                            var reference = selected == null ? currentSource(path) : selected;
                            var source = new ArchivedPath(item.workId(), path, reference, selected != null);
                            boolean local = WorkStorageReference.FILESYSTEM.equals(reference.location());
                            var before = local ? localAttributes(path) : null;
                            var version = local ? null : storage.stat(reference).orElseThrow(() -> new IOException("Missing archive source"));
                            zos.putNextEntry(new ZipEntry(entryName));
                            if (afterReady == null) {
                                try (var input = openArchiveSource(source)) {
                                    input.transferTo(zos);
                                }
                            } else {
                                var fingerprint = new ArchivedSource(before, version, copyAndDigest(source, zos));
                                var prior = sources.putIfAbsent(source, fingerprint);
                                if (prior != null && !prior.digest().equals(fingerprint.digest())) {
                                    throw new IOException("STORAGE_SOURCE_CHANGED");
                                }
                            }
                            zos.closeEntry();
                            requireUnchangedSource(source, before, version);
                            written[0]++;
                        }
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            }

            if (written[0] == 0) {
                Files.deleteIfExists(archivePath);
                log.info("ARCHIVE_EMPTY operation={} files=0", entry.diagnosticId);
                entry.setStatus("empty");
                return;
            }

            completeArchive = true;
            synchronized (entry) {
                if (entry.sourceDeletion.requestedWorks() == 0 && pixivDatabase.isUnavailable()) {
                    throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
                }
                if (archiveMap.get(token) != entry || "cancelled".equals(entry.getStatus()) || entry.getExpireTime() <= System.currentTimeMillis()) {
                    deletePartialArchive(entry);
                    archiveMap.remove(token, entry);
                    log.info("ARCHIVE_DISCARDED operation={} reason={}", entry.diagnosticId,
                            entry.getExpireTime() <= System.currentTimeMillis() ? "EXPIRED" : "CANCELLED");
                    return;
                }
                if (afterReady != null) {
                    entry.startDeletion();
                    try {
                        var archived = new LinkedHashMap<ArchivedPath, String>();
                        for (var source : sources.entrySet()) {
                            requireUnchangedSource(source.getKey(), source.getValue().attributes(), source.getValue().version());
                            archived.put(source.getKey(), source.getValue().digest());
                        }
                        if (pixivDatabase.isUnavailable()) throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
                        afterReady.accept(Collections.unmodifiableMap(archived), entry::recordDeletedWork);
                    } catch (Exception e) {
                        // ZIP 已完整关闭；删源失败必须保留这份可下载副本。
                        log.warn("{}: errorType={} reason={}", message("archive.log.admin.post-action.failed", entry.diagnosticId),
                                e.getClass().getSimpleName(), top.sywyar.pixivdownload.core.asset.StorageDiagnostics.reason(e));
                    } finally {
                        entry.finishDeletion();
                    }
                }
                if (entry.sourceDeletion.requestedWorks() == 0 && pixivDatabase.isUnavailable()) {
                    throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
                }
                entry.setFileCount(written[0]);
                entry.setStatus("ready");
            }
        } catch (Exception e) {
            boolean cancelled = "cancelled".equals(entry.getStatus()) || archiveMap.get(token) != entry;
            entry.setStatus(cancelled ? "cancelled" : "error");
            if (!completeArchive) deletePartialArchive(entry);
            throw e;
        }
    }

    public ArchiveEntry getArchive(String token) {
        return archiveMap.get(token);
    }

    public void deleteArchive(String token) {
        if (pixivDatabase.isUnavailable()) throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
        ArchiveEntry entry = archiveMap.get(token);
        if (entry == null) return;
        synchronized (entry) {
            entry.setStatus("cancelled");
            if (entry.getArchivePath() != null) {
                try {
                    Files.deleteIfExists(entry.getArchivePath());
                } catch (IOException failure) {
                    log.warn("Archive deletion failed runId={} errorType={}", entry.diagnosticId, failure.getClass().getSimpleName());
                    return;
                }
            }
            archiveMap.remove(token, entry);
        }
    }

    record ArchivedPath(Long workId, Path path, WorkStorageReference reference, boolean external) {}

    private record ArchivedSource(java.nio.file.attribute.BasicFileAttributes attributes,
                                  top.sywyar.pixivdownload.core.asset.storage.WorkStorageMetadata version, String digest) {}

    private WorkStorageReference currentSource(Path path) {
        return storage.registered(path).orElseGet(() -> WorkStorageReference.file(path));
    }

    private InputStream openArchiveSource(ArchivedPath source) throws IOException {
        if (WorkStorageReference.FILESYSTEM.equals(source.reference().location()))
            return Files.newInputStream(source.path(), LinkOption.NOFOLLOW_LINKS);
        return storage.open(source.reference());
    }

    private String copyAndDigest(ArchivedPath source, OutputStream target)
            throws IOException, java.security.NoSuchAlgorithmException {
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        try (var input = new java.security.DigestInputStream(openArchiveSource(source), digest)) {
            input.transferTo(target);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static java.nio.file.attribute.BasicFileAttributes localAttributes(Path path) throws IOException {
        PlainFilePathGuard.requirePlainRegularFile(path);
        return Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    }

    private void requireUnchangedSource(ArchivedPath source, java.nio.file.attribute.BasicFileAttributes before,
                                        top.sywyar.pixivdownload.core.asset.storage.WorkStorageMetadata version) throws IOException {
        if (!source.external() && !currentSource(source.path()).equals(source.reference()))
            throw new IOException("STORAGE_REFERENCE_CHANGED");
        if (version != null) {
            if (storage.stat(source.reference()).filter(version::equals).isEmpty())
                throw new IOException("STORAGE_SOURCE_CHANGED");
            return;
        }
        var after = localAttributes(source.path());
        if (before.size() != after.size() || !before.lastModifiedTime().equals(after.lastModifiedTime())
                || !Objects.equals(before.fileKey(), after.fileKey())) {
            throw new IOException("STORAGE_SOURCE_CHANGED");
        }
    }

    /**
     * 归档失败或取消后清理实际输出路径；失败时保留条目，供过期清理重试。
     */
    private void deletePartialArchive(ArchiveEntry entry) {
        try {
            if (entry.getArchivePath() != null) Files.deleteIfExists(entry.getArchivePath());
        } catch (Exception e) {
            log.warn("Partial archive deletion failed runId={} errorType={}", entry.diagnosticId, e.getClass().getSimpleName());
        }
    }

    /** 启动时扫描并清理上次运行遗留的孤儿压缩包 */
    @PostConstruct
    public void cleanupOrphanArchivesOnStartup() {
        if (pixivDatabase.isUnavailable()) return;
        cleanupOrphans(RuntimeFiles.archiveDirectory(), "current");
        cleanupOrphans(Paths.get(downloadConfig.getRootFolder(), "_archives"), "legacy");
    }

    private void cleanupOrphans(Path archiveDir, String location) {
        if (!PlainFilePathGuard.isPlainDirectory(archiveDir)) {
            return;
        }
        int deleted = 0;
        int failed = 0;
        try (var stream = Files.list(archiveDir)) {
            for (var iterator = stream.iterator(); iterator.hasNext();) {
                Path file = iterator.next();
                String name = file.getFileName().toString();
                if (OWNED_ARCHIVE.matcher(name).matches() && PlainFilePathGuard.isPlainRegularFile(file)) {
                    try {
                        if (Files.deleteIfExists(file)) deleted++;
                    } catch (Exception e) {
                        failed++;
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Archive cleanup interrupted location={} deleted={} failed={} errorType={}", location, deleted, failed, e.getClass().getSimpleName());
            return;
        }
        log.atLevel(failed > 0 ? org.slf4j.event.Level.WARN : org.slf4j.event.Level.INFO)
                .log("Archive cleanup finished location={} deleted={} failed={}", location, deleted, failed);
    }

    /** 每分钟清理过期压缩包 */
    @Scheduled(fixedRate = 60_000)
    public void cleanupExpiredArchives() {
        if (pixivDatabase.isUnavailable()) return;
        long now = System.currentTimeMillis();
        for (ArchiveEntry entry : archiveMap.values()) {
            if (now > entry.getExpireTime() || "cancelled".equals(entry.getStatus())) {
                deleteArchive(entry.getToken());
            }
        }
    }

    private String message(String code, Object... args) {
        return messages.getForLog(code, args);
    }

    @Getter
    public static class ArchiveEntry {
        private final String token;
        @Getter(lombok.AccessLevel.NONE) private final UUID diagnosticId = UUID.randomUUID();
        @Setter private volatile Path archivePath;
        @Setter private volatile String status = "pending";
        private final long expireTime;
        private final long createdTime = System.currentTimeMillis();
        /** 任务来源标注（artworks / novels / pack），用于管理员任务列表展示。 */
        @Setter private volatile String exportType;
        @Setter private volatile int workCount;
        /** 打包过程中已开始处理的作品数（≤ workCount），用于任务列表进度条。 */
        @Setter private volatile int processedWorks;
        @Setter private volatile int fileCount;

        private volatile SourceDeletion sourceDeletion = new SourceDeletion("not_requested", 0, 0);

        public SourceDeletion getSourceDeletion() {
            var result = sourceDeletion;
            if ("pending".equals(result.status()) && ("empty".equals(status) || "error".equals(status) || "cancelled".equals(status))) {
                return new SourceDeletion("not_started", result.requestedWorks(), 0);
            }
            return result;
        }

        private void startDeletion() {
            if (sourceDeletion.requestedWorks() > 0) sourceDeletion = new SourceDeletion("running", sourceDeletion.requestedWorks(), 0);
        }

        private void recordDeletedWork() {
            sourceDeletion = new SourceDeletion("running", sourceDeletion.requestedWorks(), sourceDeletion.deletedWorks() + 1);
        }

        private void finishDeletion() {
            int requested = sourceDeletion.requestedWorks();
            if (requested == 0) return;
            int deleted = sourceDeletion.deletedWorks();
            sourceDeletion = new SourceDeletion(deleted == requested ? "succeeded" : deleted > 0 ? "partial" : "failed", requested, deleted);
        }

        public ArchiveEntry(String token, long expireTime) {
            this.token = token;
            this.expireTime = expireTime;
        }
    }

}
