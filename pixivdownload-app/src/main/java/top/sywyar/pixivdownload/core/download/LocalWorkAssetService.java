package top.sywyar.pixivdownload.core.download;

import top.sywyar.pixivdownload.core.asset.storage.WorkStorageAccess;
import top.sywyar.pixivdownload.core.asset.storage.WorkStoragePath;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference;
import org.springframework.beans.factory.annotation.Qualifier;
import top.sywyar.pixivdownload.core.asset.storage.WorkFileOperations;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import top.sywyar.pixivdownload.common.PlainFilePathGuard;
import top.sywyar.pixivdownload.core.asset.DownloadDirectories;
import top.sywyar.pixivdownload.core.asset.ExternalWorkFiles;
import top.sywyar.pixivdownload.core.asset.StagedFileDeletion;
import top.sywyar.pixivdownload.core.asset.StagedFileDeletion.UnsafeDeletionPathException;
import top.sywyar.pixivdownload.core.asset.StorageDiagnostics;
import top.sywyar.pixivdownload.core.asset.artwork.ArtworkFileLocator;
import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.core.pixiv.filename.PixivWorkFileNameFormatter;
import top.sywyar.pixivdownload.core.db.ArtworkRecord;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.i18n.AppMessages;
import top.sywyar.pixivdownload.core.metadata.novel.NovelMetadataRepository;
import top.sywyar.pixivdownload.core.metadata.novel.NovelMetadataRow;
import top.sywyar.pixivdownload.core.metadata.sidecar.WorkSidecarFiles;
import top.sywyar.pixivdownload.core.work.model.LocalWorkAsset;
import top.sywyar.pixivdownload.core.work.model.WorkAssetFile;
import top.sywyar.pixivdownload.core.work.service.WorkAssetService;
import top.sywyar.pixivdownload.core.work.service.WorkFileLock;
import top.sywyar.pixivdownload.core.work.service.WorkDeletionException;
import top.sywyar.pixivdownload.core.work.directory.DirectoryTemplateException;
import top.sywyar.pixivdownload.core.work.model.WorkType;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * {@link WorkAssetService} 的核心实现。插画侧代理 {@link ArtworkFileService}（缩略图缓存 /
 * 原图定位）与 {@link ArtworkFileLocator}（文件层删除），解析与删除语义同直接调用两者
 * 完全一致。小说按登记的相对路径枚举和删除文件，旧记录在首次迁移前沿用独占目录语义。
 * 页号是当前枚举序号，缩略图取下载时登记的封面。
 */
@Slf4j
@Component
public class LocalWorkAssetService implements WorkAssetService {

    private final WorkStorageAccess storage;
    private final ArtworkFileService artworkFileService;
    private final ArtworkFileLocator artworkFileLocator;
    private final PixivDatabase pixivDatabase;
    private final NovelMetadataRepository novelMetadataRepository;
    private final DownloadConfig downloadConfig;
    private final AppMessages messages;
    private final WorkFileOperations workFiles;
    private final top.sywyar.pixivdownload.core.asset.ExternalWorkFiles externalFiles;
    private final DownloadDirectories downloadDirectories;

    public LocalWorkAssetService(
            ArtworkFileService artworkFileService,
            ArtworkFileLocator artworkFileLocator,
            PixivDatabase pixivDatabase,
            NovelMetadataRepository novelMetadataRepository,
            DownloadConfig downloadConfig,
            AppMessages messages,
            @Qualifier(WorkFileOperations.MANAGED) WorkFileOperations workFiles,
            top.sywyar.pixivdownload.core.asset.ExternalWorkFiles externalFiles,
            DownloadDirectories downloadDirectories, WorkStorageAccess storage) {
        this.artworkFileService = artworkFileService;
        this.artworkFileLocator = artworkFileLocator;
        this.pixivDatabase = pixivDatabase;
        this.novelMetadataRepository = novelMetadataRepository;
        this.downloadConfig = downloadConfig;
        this.messages = messages;
        this.workFiles = workFiles;
        this.externalFiles = externalFiles;
        this.downloadDirectories = downloadDirectories;
        this.storage = storage;
    }

    @Override public boolean isReadOnly(WorkType type, long id) {
        requireDatabase();
        return externalFiles.contains(type, id);
    }

    private void requireDatabase() {
        if (pixivDatabase.isUnavailable()) throw new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException();
    }

    @Override
    public void publishFiles(WorkType type, long id, java.util.Map<Path, Path> files, Runnable records) throws IOException {
        requireDatabase();
        try (var ignored = WorkFileLock.acquire(type, id)) {
            var asset = isReadOnly(type, id) ? Optional.<LocalWorkAsset>empty() : findAsset(type, id);
            var previous = asset.map(LocalWorkAsset::files).orElseGet(List::of);
            Path existing = previous.stream().map(WorkAssetFile::path).filter(workFiles::registered).findFirst()
                    .orElseGet(() -> previous.isEmpty() ? null : previous.getFirst().path());
            ScopedValue.where(WorkStoragePath.EXISTING_OUTPUT, existing)
                    .call(() -> {
                        if (type == WorkType.NOVEL && !files.isEmpty()) publishNovelFiles(id, asset, files, records);
                        else workFiles.publishFiles(files, records);
                        return null;
                    });
        }
    }

    private void publishNovelFiles(long id, Optional<LocalWorkAsset> previous, Map<Path, Path> files,
                                   Runnable records) throws IOException {
        Path oldDirectory = previous.map(LocalWorkAsset::directory).orElse(null);
        List<Path> tracked = oldDirectory == null ? List.of() : novelMetadataRepository.storageFiles(id, oldDirectory);
        var outputs = files.keySet().stream().map(file -> file.toAbsolutePath().normalize()).toList();
        boolean moved = oldDirectory != null && outputs.stream().noneMatch(path -> path.startsWith(oldDirectory));
        Set<Path> remote = oldDirectory != null && (tracked.isEmpty() || moved)
                ? Set.copyOf(workFiles.registeredBelow(oldDirectory)) : Set.of();
        // 旧版本已经发布的对象可由独占目录与远端登记共同确认，本地相邻文件不能据此认领。
        boolean recoverInventory = tracked.isEmpty() && !remote.isEmpty();
        Collection<Path> owned = recoverInventory ? remote : tracked;
        var retired = moved ? owned.stream().filter(remote::contains).toList() : List.<Path>of();
        Runnable save = () -> {
            records.run();
            var record = novelMetadataRepository.getNovel(id);
            if (record == null) return;
            Path directory = Path.of(record.folder()).toAbsolutePath().normalize();
            var result = new LinkedHashSet<>(outputs);
            if (directory.equals(oldDirectory)) {
                // 首次迁移前，本地旧记录继续使用独占目录。
                if (owned.isEmpty()) return;
                result.addAll(owned);
            }
            novelMetadataRepository.replaceStorageFiles(id, directory, result);
        };
        try (var reservation = recoverInventory || !retired.isEmpty() ? reserveNovelDeletion(id, oldDirectory) : null) {
            if (retired.isEmpty()) workFiles.publishFiles(files, save);
            else workFiles.changeFiles(files, retired, save);
        }
    }

    @Override
    public boolean hasCompleteFiles(WorkType type, long id) {
        requireDatabase();
        try (var ignored = WorkFileLock.acquire(type, id)) {
            if (type == WorkType.ARTWORK) {
                ArtworkRecord record = pixivDatabase.getArtwork(id);
                return record != null && !record.deleted() && artworkFileService.hasArtworkFiles(record);
            }
            NovelMetadataRow record = novelMetadataRepository.getNovel(id);
            if (record == null || record.deleted()) return false;
            if (isReadOnly(type, id)) {
                List<Path> files = externalFiles.files(type, id);
                if (files.isEmpty()) return false;
                for (Path file : files) if (!ExternalWorkFiles.hasReadableContent(file)) return false;
                return true;
            }
            Path directory = exclusiveNovelDirectory(record, false);
            if (directory == null) return false;
            var required = novelOutputs(record, directory);
            if (required.isEmpty()) return false;
            for (Path file : required) if (!completeFile(file)) return false;
            return true;
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    private List<Path> novelOutputs(NovelMetadataRow record, Path directory) {
        if (!StringUtils.hasText(record.extensions())) return List.of();
        String base = resolveStoredNovelBaseName(record);
        List<Path> files = new ArrayList<>();
        for (String extension : record.extensions().split(",")) {
            if (!Set.of("txt", "html", "epub").contains(extension)) return List.of();
            files.add(directory.resolve(base + "." + extension));
        }
        for (String name : novelMetadataRepository.getImageFileNames(record.novelId())) {
            requireFileName(name);
            files.add(directory.resolve(name));
        }
        if (StringUtils.hasText(record.coverExt())) {
            String name = base + "_thumb." + record.coverExt();
            requireFileName(name);
            files.add(directory.resolve(name));
        }
        return files;
    }

    /** 在作品锁内枚举当前受管产物。缺少登记的正文或页面时，整件作品保留在原处。 */
    public List<Path> migrationSources(WorkType type, long id) throws IOException {
        return migrationSources(type, id, false);
    }

    public List<Path> migrationSources(WorkType type, long id, boolean localDestination) throws IOException {
        return migrationSources(type, id, localDestination, files -> false);
    }

    public List<Path> migrationSources(WorkType type, long id, boolean localDestination,
                                       java.util.function.Predicate<List<Path>> hasPendingCleanup) throws IOException {
        if (isReadOnly(type, id)) return List.of();
        if (type == WorkType.ARTWORK) {
            var artwork = pixivDatabase.getArtwork(id);
            if (artwork == null || artwork.deleted()) return List.of();
            return artworkFileLocator.migrationSources(artwork, localDestination).stream().sorted().toList();
        }
        var novel = novelMetadataRepository.getNovel(id);
        if (novel == null || novel.deleted()) return List.of();
        if (!StringUtils.hasText(novel.folder())) throw new IOException("STORAGE_INCOMPLETE_WORK");
        Path savedDirectory = Path.of(novel.folder());
        if (!savedDirectory.isAbsolute() || !savedDirectory.equals(savedDirectory.normalize())) throw new IOException("STORAGE_INCOMPLETE_WORK");
        Path dir = exclusiveNovelDirectory(novel, true);
        if (dir == null) {
            var recorded = novelMetadataRepository.storageFiles(id, savedDirectory);
            var required = novelOutputs(novel, savedDirectory);
            // The inventory identifies the affected paths even while the old copy is protected.
            if (!required.isEmpty() && new java.util.HashSet<>(recorded).containsAll(required)
                    && (localDestination || hasPendingCleanup.test(recorded))) return recorded;
            throw new IOException("STORAGE_INCOMPLETE_WORK");
        }
        var required = novelOutputs(novel, dir);
        if (required.isEmpty()) throw new IOException("STORAGE_INCOMPLETE_WORK");
        // 仅登记产物和已发布在本小说目录内的对象可随记录切换；相邻的本地用户文件保留。
        var files = new LinkedHashSet<>(required);
        var inventory = novelMetadataRepository.storageFiles(id, dir);
        if (inventory.isEmpty()) {
            var remote = workFiles.registeredBelow(dir);
            files.addAll(remote);
            if (remote.isEmpty()) {
                Path sidecar = dir.resolve(WorkSidecarFiles.fileName(id));
                if (Files.exists(sidecar, LinkOption.NOFOLLOW_LINKS)) files.add(sidecar);
            }
        } else files.addAll(inventory);
        return List.copyOf(files);
    }

    /** 与物理引用在同一主库事务内登记本次全部作品文件，包括已经位于目标存储的产物。 */
    public void recordNovelMigration(long id, Collection<Path> files) {
        var record = novelMetadataRepository.getNovel(id);
        if (record == null || record.deleted()) throw incompleteNovelOwnership(id);
        novelMetadataRepository.replaceStorageFiles(id, Path.of(record.folder()).toAbsolutePath().normalize(), files);
    }

    public DownloadDirectories.DeletionReservation reserveNovelMigration(long id, Collection<Path> files) {
        NovelMetadataRow novel = novelMetadataRepository.getNovel(id);
        if (novel == null) throw incompleteNovelOwnership(id);
        try { return downloadDirectories.reserveNovelDeletion(id, Path.of(novel.folder()), files); }
        catch (DirectoryTemplateException occupied) { throw incompleteNovelOwnership(id); }
    }

    private boolean completeFile(Path file) throws IOException {
        if (file == null) return false;
        if (workFiles.registered(file)) return storage.stat(WorkStorageReference.file(file)).filter(m -> m.length() > 0).isPresent();
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return false;
        PlainFilePathGuard.requirePlainRegularFile(file);
        if (!Files.isReadable(file)) throw new IOException("Unreadable work file: " + file);
        try (var input = storage.open(WorkStorageReference.file(file))) {
            return input.read() >= 0;
        }
    }

    private static void requireFileName(String name) {
        if (!StringUtils.hasText(name) || name.contains("/") || name.contains("\\")
                || name.equals(".") || name.equals("..")) throw new UnsafeDeletionPathException(name);
        try {
            if (Path.of(name).getRoot() != null) throw new UnsafeDeletionPathException(name);
        } catch (InvalidPathException invalid) {
            throw new UnsafeDeletionPathException(name);
        }
    }

    @Override
    public List<Path> archiveSources(WorkType type, long workId) {
        return archiveSources(type, workId, false);
    }

    private List<Path> archiveSources(WorkType type, long workId, boolean remoteSourcesRemoved) {
        requireDatabase();
        try (var ignored = WorkFileLock.acquire(type, workId)) {
            if (isReadOnly(type, workId)) {
                return externalFiles.files(type, workId).stream().filter(java.util.Objects::nonNull).toList();
            }
            if (type == WorkType.ARTWORK) {
                var record = pixivDatabase.getArtwork(workId);
                return record == null ? List.of()
                        : artworkFileLocator.archiveSources(record, remoteSourcesRemoved).stream().sorted().toList();
            }
            var novel = novelMetadataRepository.getNovel(workId);
            Path dir = novel == null ? null : exclusiveNovelDirectory(novel, true);
            if (dir == null) return List.of();
            if (!downloadDirectories.foreignNovelDirectories(workId, dir).isEmpty()) throw incompleteNovelOwnership(workId);
            var files = remoteSourcesRemoved ? workFiles.registeredBelow(dir) : novelDeletionFiles(workId, dir);
            synchronized (downloadDirectories) {
                if (!downloadDirectories.foreignNovelDirectories(workId, dir).isEmpty()
                        || !downloadDirectories.referencedFiles(files).isEmpty()) throw incompleteNovelOwnership(workId);
            }
            return files;
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    @Override
    public Optional<LocalWorkAsset> findAsset(WorkType workType, long workId) {
        if (pixivDatabase.isUnavailable()) return Optional.empty();
        return switch (workType) {
            case ARTWORK -> findArtworkAsset(workId);
            case NOVEL -> findNovelAsset(workId);
        };
    }

    @Override
    public Optional<WorkAssetFile> existingThumbnail(WorkType workType, long workId, int page) throws IOException {
        if (pixivDatabase.isUnavailable()) return Optional.empty();
        if (workType == WorkType.NOVEL) return novelCover(workId);
        var file = artworkFileService.existingThumbnail(workId, page);
        return file == null ? Optional.empty() : Optional.of(new WorkAssetFile(page, file.path(), file.extension()));
    }

    @Override
    public Optional<WorkAssetFile> thumbnail(WorkType workType, long workId, int page) throws IOException {
        requireDatabase();
        return switch (workType) {
            case ARTWORK -> artworkThumbnail(workId, page);
            case NOVEL -> novelCover(workId);
        };
    }

    @Override
    public Optional<WorkAssetFile> thumbnail(WorkType workType, long workId, int page, int maximumEdge) throws IOException {
        requireDatabase();
        if (workType != WorkType.ARTWORK) return thumbnail(workType, workId, page);
        ArtworkFileService.ThumbnailFile file = artworkFileService.getThumbnailFile(workId, page, maximumEdge);
        return file == null ? Optional.empty() : Optional.of(new WorkAssetFile(page, file.path(), file.extension()));
    }

    @Override
    public Optional<StoredFile> originalContent(WorkType type, long id, int page) {
        try (var ignored = WorkFileLock.acquire(type, id)) {
            boolean external = isReadOnly(type, id);
            return rawFile(type, id, page).map(file -> storedPage(file, external));
        }
    }

    @Override
    public Optional<StoredFile> previewContent(WorkType type, long id, int page) throws IOException {
        try (var ignored = WorkFileLock.acquire(type, id)) {
            boolean external = isReadOnly(type, id);
            var preview = previewFile(type, id, page);
            if (preview.isPresent() && "zip".equalsIgnoreCase(preview.get().extension()))
                return thumbnail(type, id, page).map(file -> new StoredFile(WorkStorageReference.file(file.path()), file.extension()));
            return preview.map(file -> storedPage(file, external));
        }
    }

    private StoredFile storedPage(WorkAssetFile file, boolean external) {
        var local = WorkStorageReference.file(file.path());
        return new StoredFile(external ? local : storage.registered(file.path()).orElse(local), file.extension());
    }

    @Override
    public Optional<WorkAssetFile> rawFile(WorkType workType, long workId, int page) {
        return pageFile(workType, workId, page, false);
    }

    @Override
    public Optional<WorkAssetFile> previewFile(WorkType workType, long workId, int page) {
        return pageFile(workType, workId, page, true);
    }

    private Optional<WorkAssetFile> pageFile(WorkType workType, long workId, int page, boolean allowThumbnail) {
        if (pixivDatabase.isUnavailable()) return Optional.empty();
        return switch (workType) {
            case ARTWORK -> artworkPageFile(workId, page, allowThumbnail);
            case NOVEL -> novelRawFile(workId, page);
        };
    }

    @Override
    public Optional<WorkAssetFile> coverThumbnail(WorkType workType, long workId, int page, int maximumEdge) throws IOException {
        requireDatabase();
        if (workType != WorkType.ARTWORK) return Optional.empty();
        var file = artworkFileService.getThumbnailFile(workId, page, maximumEdge, true);
        return file == null ? Optional.empty() : Optional.of(new WorkAssetFile(page, file.path(), file.extension()));
    }

    @Override
    public boolean deleteLocalFiles(WorkType workType, long workId) {
        requireDatabase();
        return deleteLocalFiles(workType, workId, () -> {});
    }

    /** 宿主删除编排在文件备份尚未释放时完成记录事务。 */
    public boolean deleteLocalFiles(WorkType workType, long workId, Runnable commitRecord) {
        requireDatabase();
        try (var workFileLease = top.sywyar.pixivdownload.core.work.service.WorkFileLock.acquire(workType, workId)) {
            if (isReadOnly(workType, workId)) {
                commitRecord.run();
                return true;
            }
            return switch (workType) {
                case ARTWORK -> artworkFileLocator.deleteArtworkFiles(pixivDatabase.getArtwork(workId), commitRecord);
                case NOVEL -> deleteNovelFiles(workId, commitRecord);
            };
        }
    }

    public boolean deleteArchivedFiles(WorkType type, long id, Map<Path, String> archived, Runnable commitRecord) {
        requireDatabase();
        try (var ignored = WorkFileLock.acquire(type, id)) {
            Set<Path> required = archiveSources(type, id).stream().map(file -> file.toAbsolutePath().normalize())
                    .collect(java.util.stream.Collectors.toSet());
            if (archived.isEmpty() || !archived.keySet().equals(required)) {
                throw new IllegalStateException("Archive deletion sources changed: " + id);
            }
            if (isReadOnly(type, id)) {
                StagedFileDeletion.verifyArchivedFiles(archived);
                commitRecord.run();
                return true;
            }
            boolean remote = required.stream().allMatch(workFiles::registered);
            Runnable checkedCommit = () -> {
                // The storage transaction has removed the remote locations before checking the work record.
                var currentSources = archiveSources(type, id, remote);
                if ((type == WorkType.ARTWORK && currentSources.isEmpty()) || currentSources.stream().anyMatch(file -> !archived.containsKey(file)
                        || !Files.notExists(file, LinkOption.NOFOLLOW_LINKS))) {
                    throw new IllegalStateException("Archive deletion sources changed: " + id);
                }
                commitRecord.run();
            };
            if (type == WorkType.ARTWORK) {
                return artworkFileLocator.deleteArtworkFiles(pixivDatabase.getArtwork(id), checkedCommit, archived);
            }
            var record = novelMetadataRepository.getNovel(id);
            Path dir = record == null ? null : exclusiveNovelDirectory(record, true);
            if (dir == null) return false;
            try (var reservation = reserveNovelDeletion(id, dir)) {
                var inventory = novelMetadataRepository.storageFiles(id, dir);
                if (!workFiles.deleteArchivedFiles(archived, checkedCommit)) return false;
                removeEmptyDirectoryTree(dir, record, inventory);
                return true;
            }
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    // ── 插画侧 ─────────────────────────────────────────────────────────────────

    private Optional<LocalWorkAsset> findArtworkAsset(long workId) {
        ArtworkRecord artwork = pixivDatabase.getArtwork(workId);
        if (artwork == null) {
            return Optional.empty();
        }
        String directoryPath = artworkFileLocator.resolveArtworkDirectory(artwork);
        int pageCount = Math.max(artwork.count(), 1);
        List<WorkAssetFile> files = new ArrayList<>();
        List<File> images = artworkFileLocator.resolveImageFiles(artwork, false);
        for (int page = 0; page < pageCount; page++) {
            File file = images.get(page);
            if (file == null) {
                continue;
            }
            files.add(new WorkAssetFile(page, file.toPath(), extensionOf(file.getName())));
        }
        return Optional.of(new LocalWorkAsset(
                WorkType.ARTWORK,
                workId,
                StringUtils.hasText(directoryPath) ? Paths.get(directoryPath) : null,
                pageCount,
                files));
    }

    private Optional<WorkAssetFile> artworkThumbnail(long workId, int page) throws IOException {
        ArtworkFileService.ThumbnailFile thumbnailFile = artworkFileService.getThumbnailFile(workId, page);
        if (thumbnailFile == null) {
            return Optional.empty();
        }
        return Optional.of(new WorkAssetFile(page, thumbnailFile.path(), thumbnailFile.extension()));
    }

    private Optional<WorkAssetFile> artworkPageFile(long workId, int page, boolean allowThumbnail) {
        File file = artworkFileService.getImageFile(workId, page, allowThumbnail);
        if (file == null) {
            return Optional.empty();
        }
        return Optional.of(new WorkAssetFile(page, file.toPath(), extensionOf(file.getName())));
    }

    // ── 小说侧 ─────────────────────────────────────────────────────────────────

    private Optional<LocalWorkAsset> findNovelAsset(long workId) {
        if (isReadOnly(WorkType.NOVEL, workId)) {
            List<WorkAssetFile> result = new ArrayList<>();
            List<Path> paths = externalFiles.files(WorkType.NOVEL, workId);
            for (int i = 0; i < paths.size(); i++) {
                Path file = paths.get(i);
                if (file != null) result.add(new WorkAssetFile(i, file, extensionOf(file.getFileName().toString())));
            }
            return Optional.of(new LocalWorkAsset(WorkType.NOVEL, workId, null, paths.size(), result));
        }
        NovelMetadataRow novel = novelMetadataRepository.getNovel(workId);
        if (novel == null) {
            return Optional.empty();
        }
        Path dir = exclusiveNovelDirectory(novel, false);
        List<WorkAssetFile> files = dir == null ? List.of() : enumerateNovelFiles(novel, dir);
        return Optional.of(new LocalWorkAsset(WorkType.NOVEL, workId, dir, files.size(), files));
    }

    /**
     * 枚举小说独占目录下的全部常规文件，按路径字典序排序保证跨 OS 可复现；
     * 页号是本次枚举快照内的临时序号（见接口 javadoc）。目录不可读时记日志并视为无文件。
     */
    private List<WorkAssetFile> enumerateNovelFiles(NovelMetadataRow novel, Path dir) {
        try {
            var blocked = downloadDirectories.foreignNovelDirectories(novel.novelId(), dir);
            if (blocked.contains(dir)) return List.of();
            var inventory = novelMetadataRepository.storageFiles(novel.novelId(), dir);
            Set<Path> remote = Set.copyOf(workFiles.registeredBelow(dir));
            List<Path> paths = new ArrayList<>(inventory.isEmpty() ? remote : inventory);
            if (paths.isEmpty() && !Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) Files.walkFileTree(dir, new java.nio.file.SimpleFileVisitor<>() {
                @Override public java.nio.file.FileVisitResult preVisitDirectory(Path child, java.nio.file.attribute.BasicFileAttributes attributes) {
                    return blocked.contains(child) ? java.nio.file.FileVisitResult.SKIP_SUBTREE : java.nio.file.FileVisitResult.CONTINUE;
                }
                @Override public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attributes) {
                    if (attributes.isRegularFile() && !blocked.contains(file)) paths.add(file);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
            var distinctPaths = paths.stream().filter(path -> !WorkSidecarFiles.isSidecarFile(path))
                    .filter(path -> inventory.isEmpty() || remote.contains(path) || PlainFilePathGuard.isPlainRegularFile(path))
                    .distinct().sorted(Comparator.comparing(Path::toString)).toList();
            Set<Path> referenced;
            Set<Path> currentRoots;
            synchronized (downloadDirectories) {
                currentRoots = downloadDirectories.foreignNovelDirectories(novel.novelId(), dir);
                referenced = downloadDirectories.referencedFiles(distinctPaths);
            }
            List<WorkAssetFile> files = new ArrayList<>(distinctPaths.size() - referenced.size());
            for (Path path : distinctPaths) {
                if (referenced.contains(path) || insideForeignDirectory(path, currentRoots)) continue;
                int page = files.size();
                files.add(new WorkAssetFile(page, path, extensionOf(path.getFileName().toString())));
            }
            return files;
        } catch (IOException e) {
            log.warn(logMessage("download.asset.log.novel-directory-unreadable", novel.novelId(), dir), e);
            return List.of();
        }
    }

    private static boolean insideForeignDirectory(Path file, Set<Path> roots) {
        if (roots.isEmpty()) return false;
        for (Path ancestor = file; ancestor != null; ancestor = ancestor.getParent()) {
            if (roots.contains(ancestor)) return true;
        }
        return false;
    }

    /** 小说缩略图 = 封面文件 {@code {存储基名}_thumb.{coverExt}}；page 参数无意义，返回页号恒为 0。 */
    private Optional<WorkAssetFile> novelCover(long workId) {
        if (isReadOnly(WorkType.NOVEL, workId)) return Optional.empty();
        NovelMetadataRow novel = novelMetadataRepository.getNovel(workId);
        if (novel == null || !StringUtils.hasText(novel.coverExt()) || !StringUtils.hasText(novel.folder())) {
            return Optional.empty();
        }
        Path file;
        try {
            file = Paths.get(novel.folder(), resolveStoredNovelBaseName(novel) + "_thumb." + novel.coverExt());
        } catch (InvalidPathException e) {
            return Optional.empty();
        }
        if (!Files.isRegularFile(file) && !workFiles.registered(file)) {
            return Optional.empty();
        }
        return Optional.of(new WorkAssetFile(0, file, novel.coverExt()));
    }

    private Optional<WorkAssetFile> novelRawFile(long workId, int page) {
        return findNovelAsset(workId).flatMap(asset ->
                page >= 0 && page < asset.files().size()
                        ? Optional.of(asset.files().get(page))
                        : Optional.empty());
    }

    /**
     * 小说落盘文件的存储基名：按下载时使用的文件名模板与文件名作者名重放格式化
     * （{@code fileName} 为空回退默认模板），与小说下载链路的命名规则一致。
     */
    private String resolveStoredNovelBaseName(NovelMetadataRow novel) {
        String saved = novelMetadataRepository.getFileBaseName(novel.novelId());
        if (StringUtils.hasText(saved)) {
            requireFileName(saved);
            return saved;
        }
        String template = novel.fileName() == null
                ? PixivWorkFileNameFormatter.DEFAULT_TEMPLATE
                : pixivDatabase.getFileNameTemplate(novel.fileName());
        String authorName = novel.fileAuthorNameId() == null
                ? ""
                : pixivDatabase.getFileAuthorName(novel.fileAuthorNameId());
        if (authorName == null) authorName = "";
        int maxLength = pixivDatabase.getFileNameMaxLength(novel.novelId(), true);
        List<String> names = PixivWorkFileNameFormatter.formatAll(
                template, novel.novelId(), novel.title(), novel.authorId(), authorName,
                novel.time(), 1, novel.isAi(), novel.xRestrict(),
                maxLength > 0 ? maxLength : PixivWorkFileNameFormatter.MAX_BASENAME_LENGTH);
        return names.isEmpty() ? String.valueOf(novel.novelId()) : names.get(0);
    }

    /**
     * 暂存小说独占目录中的文件，在记录提交成功后仅移除空目录。
     * 删除或记录提交失败时尝试回滚，未恢复的备份继续保留。
     */
    private boolean deleteNovelFiles(long workId, Runnable commitRecord) {
        NovelMetadataRow record = novelMetadataRepository.getNovel(workId);
        if (record == null) {
            commitRecord.run();
            return true;
        }
        Path dir = exclusiveNovelDirectory(record, true);
        Path target = dir == null ? Path.of(record.folder()).toAbsolutePath().normalize() : dir;
        try (var reservation = reserveNovelDeletion(workId, target)) {
            if (dir == null) {
                if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) throw incompleteNovelOwnership(workId);
                commitRecord.run();
                return true;
            }
            var inventory = novelMetadataRepository.storageFiles(workId, dir);
            var files = inventory.isEmpty() ? legacyNovelDeletionFiles(dir) : inventory;
            if (!workFiles.deleteAtomically(files, commitRecord)) return false;
            removeEmptyDirectoryTree(dir, record, inventory);
            return true;
        } catch (IOException e) {
            log.warn(logMessage("novel.gallery.log.clean-directory-failed", record.novelId(), StorageDiagnostics.reason(e)));
            return false;
        }
    }

    private DownloadDirectories.DeletionReservation reserveNovelDeletion(long id, Path directory) {
        try { return downloadDirectories.reserveNovelDeletion(id, directory); }
        catch (DirectoryTemplateException occupied) { throw incompleteNovelOwnership(id); }
    }

    private static WorkDeletionException incompleteNovelOwnership(long id) {
        return new WorkDeletionException(WorkDeletionException.Reason.INCOMPLETE_FILE_OWNERSHIP, WorkType.NOVEL, id);
    }

    private List<Path> novelDeletionFiles(long id, Path dir) throws IOException {
        var inventory = novelMetadataRepository.storageFiles(id, dir);
        return inventory.isEmpty() ? legacyNovelDeletionFiles(dir) : inventory;
    }

    private List<Path> legacyNovelDeletionFiles(Path dir) throws IOException {
        var remote = workFiles.registeredBelow(dir);
        if (!remote.isEmpty() || Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) return remote;
        try (var stream = Files.walk(dir)) {
            return stream.filter(path -> !path.equals(dir))
                    .filter(path -> !PlainFilePathGuard.isPlainDirectory(path)).toList();
        }
    }

    /** 移除已清空的小说独占目录壳（子目录 + 目录本身）；可再生，删失败仅记日志、不影响删除成败。 */
    private void removeEmptyDirectoryTree(Path dir, NovelMetadataRow record, List<Path> inventory) {
        if (Files.notExists(dir, LinkOption.NOFOLLOW_LINKS)) return;
        if (!inventory.isEmpty()) {
            var parents = new java.util.TreeSet<Path>(Comparator.reverseOrder());
            for (var file : inventory) {
                for (Path parent = file.getParent(); parent != null && parent.startsWith(dir); parent = parent.getParent()) {
                    parents.add(parent);
                }
            }
            parents.forEach(parent -> removeEmptyDirectory(parent, record));
            return;
        }
        try (var stream = Files.walk(dir)) {
            stream.filter(PlainFilePathGuard::isPlainDirectory).sorted(Comparator.reverseOrder())
                    .forEach(parent -> removeEmptyDirectory(parent, record));
        } catch (IOException e) {
            log.warn(logMessage("novel.gallery.log.clean-directory-failed", record.novelId(), StorageDiagnostics.reason(e)));
        }
    }

    private void removeEmptyDirectory(Path directory, NovelMetadataRow record) {
        try {
            if (PlainFilePathGuard.isPlainDirectory(directory)) Files.deleteIfExists(directory);
        } catch (java.nio.file.DirectoryNotEmptyException ignored) {
            // 目录中可能还有用户自行存放的文件。
        } catch (IOException failure) {
            log.warn(logMessage("novel.gallery.log.clean-directory-failed", record.novelId(), StorageDiagnostics.reason(failure)));
        }
    }

    /**
     * 解析小说独占目录并执行磁盘边界守卫（避免污染的 folder 把递归操作范围扩大到 root 之外、
     * 共享目录或 OS 根）：解析后的目录必须非空、可解析、是已存在目录、非 OS / 驱动盘根、
     * 且不等于默认模板固定前缀本身；旧目录名须等于 {@code novel-{novelId}}，自定义目录须持有
     * 本小说的下载归属；文件枚举和删除另外核对其它作品的现行目录。枚举链路遇到不满足项时返回 {@code null}；删除链路只有已确认不存在的目录
     * 视为「无可操作目录」，现存或无法判定安全的目录抛出 {@link UnsafeDeletionPathException}。
     *
     * @param logRefusals 删除链路传 {@code true}（守卫拒绝时记日志，polluted folder 行可由管理员
     *                    据此排查）；枚举链路传 {@code false}（与原导出路径的静默跳过一致）
     */
    private Path exclusiveNovelDirectory(NovelMetadataRow record, boolean logRefusals) {
        String folder = record.folder();
        if (folder == null || folder.isBlank()) {
            if (logRefusals) throw new UnsafeDeletionPathException(folder);
            return null;
        }
        Path dir;
        try {
            dir = Paths.get(folder).toAbsolutePath().normalize();
        } catch (InvalidPathException e) {
            if (logRefusals) {
                log.warn(logMessage("novel.gallery.log.clean-directory-failed", record.novelId(), "INVALID_PATH"));
                throw new UnsafeDeletionPathException(folder);
            }
            return null;
        }
        boolean absent = Files.notExists(dir, LinkOption.NOFOLLOW_LINKS);
        if (absent && !workFiles.hasRegisteredBelow(dir)) return null;
        if (!absent && !PlainFilePathGuard.isPlainDirectory(dir)) {
            if (logRefusals) {
                throw new UnsafeDeletionPathException(dir);
            }
            return null;
        }
        if (dir.getNameCount() < 1 || dir.equals(dir.getRoot())) {
            if (logRefusals) {
                log.warn(logMessage("novel.gallery.log.clean-directory-failed", record.novelId(), "FILESYSTEM_ROOT"));
                throw new UnsafeDeletionPathException(dir);
            }
            return null;
        }
        try {
            Path downloadRoot = Paths.get(downloadConfig.getRootFolder()).toAbsolutePath().normalize();
            if (dir.equals(downloadRoot)) {
                if (logRefusals) {
                    log.warn(logMessage("novel.gallery.log.clean-directory-failed", record.novelId(), "DOWNLOAD_ROOT"));
                    throw new UnsafeDeletionPathException(dir);
                }
                return null;
            }
        } catch (InvalidPathException ignored) {
            // 解析 download.root-folder 失败仅意味着无法做 root 自身比对，目录名守卫仍然生效。
        }
        Path name = dir.getFileName();
        String expectedName = "novel-" + record.novelId();
        if ((name == null || !expectedName.equals(name.toString()))
                && !downloadDirectories.hasDirectoryClaim(WorkType.NOVEL, record.novelId(), dir)) {
            if (logRefusals) {
                log.warn(logMessage("novel.gallery.log.clean-directory-failed", record.novelId(), "DIRECTORY_NOT_EXCLUSIVE"));
                throw new UnsafeDeletionPathException(dir);
            }
            return null;
        }
        return dir;
    }

    private String logMessage(String code, Object... args) {
        return messages.getForLog(code, args);
    }

    private static String extensionOf(String fileName) {
        int dotIndex = fileName.lastIndexOf('.');
        return dotIndex >= 0 && dotIndex < fileName.length() - 1
                ? fileName.substring(dotIndex + 1).toLowerCase(Locale.ROOT)
                : "jpg";
    }
}
