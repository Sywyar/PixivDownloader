package top.sywyar.pixivdownload.download;

import top.sywyar.pixivdownload.core.download.DownloadStepProgress;

import top.sywyar.pixivdownload.core.work.service.DownloadPathGuard;
import top.sywyar.pixivdownload.core.asset.ArtworkMediaStore;
import top.sywyar.pixivdownload.core.asset.ArtworkMediaManifest;
import top.sywyar.pixivdownload.core.asset.FileTransactionService;
import top.sywyar.pixivdownload.core.work.model.WorkAssetFile;
import top.sywyar.pixivdownload.download.media.ImageOutputService.MediaSink;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner;
import top.sywyar.pixivdownload.core.pixiv.PixivImageDownloader;
import top.sywyar.pixivdownload.core.pixiv.PixivImageTransferObserver;
import top.sywyar.pixivdownload.download.request.DownloadRequest;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.download.media.UgoiraTemporaryBudget;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

/**
 * 动图下载、帧校验及用户选择的动画输出。
 */
@Slf4j
@Service
public class UgoiraService {

    private static final URI DEFAULT_PIXIV_REFERER = URI.create("https://www.pixiv.net/");
    private static final long MIB = 1024L * 1024L;
    static final long MAX_ZIP_BYTES = 100L * MIB;
    // Pixiv 当前两种 Ugoira 投稿方式最多覆盖 500 帧；其余数值是本地固定安全预算。
    static final int MAX_FRAME_COUNT = 500;
    static final int MAX_ZIP_ENTRIES = MAX_FRAME_COUNT;
    static final long MAX_ZIP_ENTRY_BYTES = 32L * MIB;
    static final long MAX_ZIP_UNCOMPRESSED_BYTES = 2L * MAX_ZIP_BYTES;
    static final long MAX_FRAME_PIXELS = 25_000_000L;
    static final long MAX_OTHER_OUTPUT_BYTES = 100L * MIB;
    // 下载包、先前尝试中仍待保留的帧包、解压帧与小型时序 / 列表文件。
    private static final long INPUT_TEMPORARY_BYTES = 2 * MAX_ZIP_BYTES + MAX_ZIP_UNCOMPRESSED_BYTES + MIB;

    private final PixivImageDownloader pixivImageDownloader;
    private final FfmpegRunner ffmpegRunner;
    private final MessageResolver messages;
    private final ArtworkMediaStore mediaStore;
    private final FileTransactionService transactions;
    private final top.sywyar.pixivdownload.download.media.UgoiraEncoderSettings encoderSettings;
    private final UgoiraTemporaryBudget temporaryBudget;
    private final Map<Path, ProcessingLock> processingLocks = new HashMap<>();

    private static final class ProcessingLock {
        private final java.util.concurrent.locks.ReentrantLock gate = new java.util.concurrent.locks.ReentrantLock();
        private int users;
    }

    public UgoiraService(PixivImageDownloader pixivImageDownloader,
                         FfmpegRunner ffmpegRunner,
                         MessageResolver messages,
                         ArtworkMediaStore mediaStore, FileTransactionService transactions) {
        this(pixivImageDownloader, ffmpegRunner, messages, mediaStore, transactions,
                new top.sywyar.pixivdownload.download.media.UgoiraEncoderSettings());
    }

    public UgoiraService(PixivImageDownloader pixivImageDownloader, FfmpegRunner ffmpegRunner,
                         MessageResolver messages, ArtworkMediaStore mediaStore, FileTransactionService transactions,
                         top.sywyar.pixivdownload.download.media.UgoiraEncoderSettings encoderSettings) {
        this.pixivImageDownloader = pixivImageDownloader;
        this.ffmpegRunner = ffmpegRunner;
        this.messages = messages;
        this.mediaStore = mediaStore;
        this.transactions = transactions;
        this.encoderSettings = encoderSettings;
        this.temporaryBudget = new UgoiraTemporaryBudget(encoderSettings.getTemporaryBudgetGib() * 1024L * MIB);
    }

    @FunctionalInterface
    interface FrameArchiveSink {
        void stage(Path stem, Path archive, Path timing) throws IOException;
    }

    public List<String> outputFormats(DownloadRequest.Other other) {
        return top.sywyar.pixivdownload.download.media.MediaOutputSettings.parseFormats(
                other.resolveMediaOutputSettings().getUgoiraFormats(),
                top.sywyar.pixivdownload.download.media.MediaOutputSettings.UGOIRA_FORMATS);
    }

    /** 下载并编码到调用方独占的暂存目录；完整作品登记由执行器与文件一起提交。 */
    int stageUgoira(Long artworkId, DownloadRequest.Other other, Path staging, String referer, String cookie,
                    Consumer<UgoiraProgress> progressListener, BooleanSupplier cancellationRequested, MediaSink sink, FrameArchiveSink archiveSink) {
        return processArchive(artworkId, other, staging, referer, cookie, progressListener, cancellationRequested,
                null, sink, Objects.requireNonNull(archiveSink));
    }

    private record LocalArchive(Path zip, Set<String> frameNames, int page, ArtworkMediaManifest media,
                                Path outputDirectory, boolean thumbnailExists) {}

    public static boolean hasRetainedFrames(Optional<ArtworkMediaManifest> media, Path stem) throws IOException {
        if (media.isEmpty() || !media.get().originalRetained() || !media.get().originalExtension().equals("zip")) return false;
        return readableInput(stem.resolveSibling(stem.getFileName() + ".zip"), MAX_ZIP_BYTES)
                && readableInput(stem.resolveSibling(stem.getFileName() + ".frames.properties"), 128 * 1024);
    }

    private static boolean readableInput(Path path, long maximumBytes) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(path)) return false;
        long bytes = Files.size(path);
        return bytes > 0 && bytes <= maximumBytes;
    }

    public boolean addMissingFormats(long artworkId, WorkAssetFile rawFile, String selectedFormats,
                                     BooleanSupplier cancellationRequested, DownloadPathGuard paths) throws IOException {
        String name = rawFile.path().getFileName().toString();
        int dot = name.lastIndexOf('.');
        if (dot < 1) throw new IOException("Invalid media filename");
        String base = name.substring(0, dot);
        Path stem = rawFile.path().resolveSibling(base);
        var previous = mediaStore.find(artworkId, rawFile.page());
        if (!hasRetainedFrames(previous, stem)) return false;
        Path zip = stem.resolveSibling(base + ".zip");
        Path timingFile = stem.resolveSibling(base + ".frames.properties");
        return addMissingFormats(artworkId, rawFile.page(), stem, zip, timingFile, selectedFormats,
                cancellationRequested, paths, false, false);
    }

    public boolean addStoredFormats(long artworkId, WorkAssetFile rawFile, Path zip, Path timingFile, String selectedFormats,
                                    BooleanSupplier cancellationRequested, DownloadPathGuard paths, boolean thumbnailExists) throws IOException {
        String name = rawFile.path().getFileName().toString();
        int dot = name.lastIndexOf('.');
        if (dot < 1) throw new IOException("Invalid media filename");
        return addMissingFormats(artworkId, rawFile.page(), rawFile.path().resolveSibling(name.substring(0, dot)),
                zip, timingFile, selectedFormats, cancellationRequested, paths, true, thumbnailExists);
    }

    public static boolean validRetainedFrameSizes(long zipBytes, long timingBytes) {
        return zipBytes > 0 && zipBytes <= MAX_ZIP_BYTES && timingBytes > 0 && timingBytes <= 128 * 1024;
    }

    private boolean addMissingFormats(long artworkId, int page, Path stem, Path zip, Path timingFile, String selectedFormats,
                                      BooleanSupplier cancellationRequested, DownloadPathGuard paths, boolean stored,
                                      boolean thumbnailExists) throws IOException {
        var previous = mediaStore.find(artworkId, page);
        if (previous.isEmpty() || !previous.get().originalRetained() || !previous.get().originalExtension().equals("zip")
                || !validRetainedFrameSizes(Files.size(zip), Files.size(timingFile))) return false;
        String base = stem.getFileName().toString();
        List<String> missing = new ArrayList<>();
        for (String format : top.sywyar.pixivdownload.download.media.MediaOutputSettings.parseFormats(selectedFormats,
                top.sywyar.pixivdownload.download.media.MediaOutputSettings.UGOIRA_FORMATS)) {
            if (!format.equals("zip") && (stored || !Files.exists(stem.resolveSibling(base + "." + format)))) missing.add(format);
        }
        if (missing.isEmpty()) return true;
        Properties timing = new Properties();
        try (var reader = Files.newBufferedReader(timingFile, StandardCharsets.UTF_8)) { timing.load(reader); }
        if (timing.isEmpty() || timing.size() > MAX_FRAME_COUNT) throw new IOException("Invalid animation timing");
        List<Integer> delays = new ArrayList<>();
        for (String frame : new TreeSet<>(timing.stringPropertyNames())) {
            if (!isSafeFrameEntryName(frame)) throw new IOException("Invalid frame name");
            try {
                int delay = Integer.parseInt(timing.getProperty(frame));
                if (delay <= 0) throw new NumberFormatException();
                delays.add(delay);
            } catch (NumberFormatException invalid) { throw new IOException("Invalid animation delay", invalid); }
        }
        DownloadRequest.Other request = new DownloadRequest.Other();
        request.setFileNames(List.of(base));
        request.setUgoiraDelays(delays);
        request.setUgoiraFormats(String.join(",", missing));
        var archive = new LocalArchive(zip, timing.stringPropertyNames(), page, previous.orElseThrow(),
                stem.getParent(), thumbnailExists);
        if (processArchive(artworkId, request, zip.toAbsolutePath().getParent(), null, null, null, cancellationRequested, archive,
                MediaSink.forMaintenance(artworkId, mediaStore, paths), null) != 1) {
            throw new IOException("Animation conversion failed");
        }
        return true;
    }

    private int processArchive(Long artworkId, DownloadRequest.Other other,
                               Path downloadPath, String referer, String cookie,
                               Consumer<UgoiraProgress> progressListener,
                               BooleanSupplier cancellationRequested, LocalArchive sourceArchive,
                               MediaSink sink, FrameArchiveSink archiveSink) {
        Path directory = downloadPath.toAbsolutePath().normalize();
        ProcessingLock lock;
        synchronized (processingLocks) {
            lock = processingLocks.computeIfAbsent(directory, ignored -> new ProcessingLock());
            lock.users++;
        }
        boolean acquired = false;
        try {
            do {
                ensureNotCancelled(cancellationRequested);
                acquired = lock.gate.tryLock(200, TimeUnit.MILLISECONDS);
            } while (!acquired);
            return processArchiveLocked(artworkId, other, downloadPath, referer, cookie,
                    progressListener, cancellationRequested, sourceArchive, sink, archiveSink);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("download cancelled");
        } finally {
            if (acquired) lock.gate.unlock();
            synchronized (processingLocks) {
                if (--lock.users == 0) processingLocks.remove(directory, lock);
            }
        }
    }

    private int processArchiveLocked(Long artworkId, DownloadRequest.Other other,
                                     Path downloadPath, String referer, String cookie,
                                     Consumer<UgoiraProgress> progressListener,
                                     BooleanSupplier cancellationRequested, LocalArchive sourceArchive,
                                     MediaSink sink, FrameArchiveSink archiveSink) {
        if (sourceArchive == null) ArtworkDownloadExecutor.validatePixivUrl(other.getUgoiraZipUrl());
        String outputBaseName = resolveOutputBaseName(artworkId, other);
        List<String> formats = outputFormats(other);
        Path destination = sourceArchive == null ? downloadPath : sourceArchive.outputDirectory();
        boolean localOutput = sourceArchive == null || destination.toAbsolutePath().normalize().equals(downloadPath.toAbsolutePath().normalize());
        if (sourceArchive != null && localOutput) {
            formats = formats.stream().filter(format -> !Files.exists(destination.resolve(outputBaseName + "." + format))).toList();
        }
        var encodingSettings = other.resolveMediaOutputSettings();

        String localSuffix = sourceArchive == null ? "" : "_" + UUID.randomUUID();
        Path zipPath = downloadPath.resolve("_ugoira_frames" + localSuffix + ".zip");
        Path tempDir = downloadPath.resolve("_frames_tmp" + localSuffix);
        int maxAttempts = 3;
        cleanup(artworkId, zipPath, tempDir);

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            UgoiraTemporaryBudget.Lease workspace = null;
            try {
                ensureNotCancelled(cancellationRequested);
                try { workspace = temporaryBudget.open(INPUT_TEMPORARY_BYTES); }
                catch (IOException exceeded) { throw resourceLimit("ugoira.log.limit.temporary", encoderSettings.getTemporaryBudgetGib()); }
                log.info(message("ugoira.log.zip.download.started", id(artworkId), text(attempt), text(maxAttempts)));
                publishProgress(progressListener, UgoiraProgress.builder()
                        .phase(UgoiraProgress.PHASE_ZIP)
                        .status(UgoiraProgress.STATUS_RUNNING)
                        .attempt(attempt)
                        .maxAttempts(maxAttempts)
                        .zipDownloadedBytes(0L)
                        .zipProgress(0)
                        .build());
                boolean downloaded;
                if (sourceArchive != null) {
                    Files.copy(sourceArchive.zip(), zipPath, StandardCopyOption.REPLACE_EXISTING);
                    downloaded = true;
                } else {
                    downloaded = downloadZip(artworkId, other.getUgoiraZipUrl(), zipPath, referer, cookie, attempt, maxAttempts,
                            progressListener, cancellationRequested);
                }
                if (!downloaded) {
                    log.error(message("ugoira.log.zip.download.failed", id(artworkId), text(attempt), text(maxAttempts)));
                    continue;
                }
                ensureNotCancelled(cancellationRequested);

                Files.createDirectories(tempDir);
                int expectedFrames = other.getUgoiraDelays() == null ? 0 : other.getUgoiraDelays().size();
                publishProgress(progressListener, UgoiraProgress.builder()
                        .phase(UgoiraProgress.PHASE_EXTRACT)
                        .status(UgoiraProgress.STATUS_RUNNING)
                        .attempt(attempt)
                        .maxAttempts(maxAttempts)
                        .zipProgress(100)
                        .extractedFrames(0)
                        .totalFrames(expectedFrames > 0 ? expectedFrames : null)
                        .build());
                TreeMap<String, Path> frameFiles = extractFrames(
                        artworkId, zipPath, tempDir, progressListener, expectedFrames, attempt, maxAttempts,
                        cancellationRequested);
                if (frameFiles.isEmpty()) {
                    log.error(message("ugoira.log.zip.empty", id(artworkId)));
                    continue;
                }
                ensureNotCancelled(cancellationRequested);

                List<Map.Entry<String, Path>> orderedFrames = new ArrayList<>(frameFiles.entrySet());
                if (sourceArchive != null && (!frameFiles.keySet().equals(sourceArchive.frameNames()) || orderedFrames.size() != expectedFrames)) {
                    throw new IOException("Animation timing does not match frames");
                }
                List<Integer> delays = resolveDelays(other.getUgoiraDelays(), orderedFrames.size());

                // 原始帧包和时序先成对暂存，编码失败或取消时执行器仍有完整恢复源。
                if (archiveSink != null && formats.contains("zip"))
                    saveArchive(zipPath, downloadPath.resolve(outputBaseName), orderedFrames, delays, archiveSink);
                boolean complete = true;
                Map<Path, Path> newFiles = new LinkedHashMap<>();
                Path outputDirectory = sourceArchive == null ? downloadPath : Files.createTempDirectory(tempDir, "converted-");
                long reservedBytes = INPUT_TEMPORARY_BYTES;
                int outputIndex = 0;
                int outputCount = (int) formats.stream().filter(format -> !format.equals("zip")).count();
                for (String format : formats) {
                    if (format.equals("zip")) continue;
                    int index = ++outputIndex;
                    Consumer<UgoiraProgress> outputProgress = progress -> publishProgress(progressListener,
                            progress.toBuilder().outputFormat(format).outputIndex(index).outputCount(outputCount).build());
                    if (!runFfmpeg(artworkId, orderedFrames, delays, tempDir, outputDirectory,
                            outputBaseName, format, encodingSettings, attempt, maxAttempts,
                            outputProgress, cancellationRequested, workspace, reservedBytes)) {
                        complete = false;
                        break;
                    }
                    if (sourceArchive != null) {
                        String name = outputBaseName + "." + format;
                        Path staged = outputDirectory.resolve(name);
                        newFiles.put(destination.resolve(name), staged);
                        reservedBytes += Files.size(staged);
                    } else workspace.update(INPUT_TEMPORARY_BYTES);
                }
                if (complete) {
                    publishProgress(progressListener, UgoiraProgress.builder()
                            .phase(UgoiraProgress.PHASE_FINALIZING).status(UgoiraProgress.STATUS_RUNNING)
                            .attempt(attempt).maxAttempts(maxAttempts).zipProgress(100).build());
                    Path thumbnailPath = destination.resolve(outputBaseName + "_thumb.jpg");
                    boolean thumbnailOwned = sourceArchive != null && sourceArchive.media().thumbnailOwned();
                    if (localOutput ? Files.notExists(thumbnailPath, LinkOption.NOFOLLOW_LINKS) : !sourceArchive.thumbnailExists()) {
                        DownloadStepProgress.stage("batch-alt", "queue.media.thumbnail").report();
                        BufferedImage thumbnail = top.sywyar.pixivdownload.core.asset.ImageThumbnailScaler.scale(
                                orderedFrames.get(0).getValue(), 1600, 1600);
                        Path temporary = Files.createTempFile(tempDir, ".media-thumb-", ".jpg");
                        if (!ImageIO.write(thumbnail, "jpg", temporary.toFile())) throw new IOException("JPEG writer unavailable");
                        newFiles.put(thumbnailPath, temporary);
                        thumbnailOwned = true;
                    }
                    LinkedHashSet<String> savedFormats = new LinkedHashSet<>();
                    if (sourceArchive != null) savedFormats.addAll(sourceArchive.media().extensions());
                    savedFormats.addAll(formats);
                    DownloadStepProgress.stage("batch-alt", "queue.step.publish.animation").report();
                    sink.publishAndSave(transactions, newFiles, sourceArchive == null ? 0 : sourceArchive.page(), destination.resolve(outputBaseName),
                            new ArtworkMediaManifest("zip", List.copyOf(savedFormats),
                                    savedFormats.contains("zip"), thumbnailOwned), cancellationRequested);
                    return 1;
                }

            } catch (CancellationException e) {
                throw e;
            } catch (UgoiraResourceLimitException e) {
                log.warn(message("ugoira.log.processing.failed", id(artworkId), e.getMessage()));
                break;
            } catch (java.util.zip.ZipException e) {
                log.warn(message("ugoira.log.zip.invalid",
                        id(artworkId), text(attempt), text(maxAttempts), e.getClass().getSimpleName()));
            } catch (Exception e) {
                log.error(message("ugoira.log.processing.failed", id(artworkId), e.getClass().getSimpleName()));
                break; // 非ZIP格式异常不重试
            } finally {
                cleanup(artworkId, zipPath, tempDir);
                if (workspace != null) workspace.close();
            }

            if (attempt < maxAttempts) {
                sleepCancellable(2000L * attempt, cancellationRequested);
            }
        }
        publishProgress(progressListener, UgoiraProgress.builder()
                .phase(UgoiraProgress.PHASE_FFMPEG)
                .status(UgoiraProgress.STATUS_FAILED)
                .build());
        return 0;
    }

    private void saveArchive(Path zip, Path stem, List<Map.Entry<String, Path>> frames,
                             List<Integer> delays, FrameArchiveSink sink) throws IOException {
        Path timingFile = Files.createTempFile(stem.getParent(), ".media-timing-", ".properties");
        try {
            Properties timing = new Properties();
            for (int index = 0; index < frames.size(); index++) {
                timing.setProperty(frames.get(index).getKey(), Integer.toString(delays.get(index)));
            }
            try (var writer = Files.newBufferedWriter(timingFile, StandardCharsets.UTF_8)) { timing.store(writer, null); }
            sink.stage(stem, zip, timingFile);
        } finally {
            Files.deleteIfExists(timingFile);
        }
    }

    private static void publishOutput(Path temporary, Path target) throws IOException {
        try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException unavailable) { Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING); }
    }

    private TreeMap<String, Path> extractFrames(Long artworkId, Path zipPath, Path tempDir,
                                                 Consumer<UgoiraProgress> progressListener,
                                                 int expectedFrames, int attempt, int maxAttempts,
                                                 BooleanSupplier cancellationRequested) throws IOException {
        TreeMap<String, Path> frameFiles = new TreeMap<>();
        Path normalizedTempDir = tempDir.normalize();
        int[] lastProgress = {-1};
        long[] lastAt = {0L};
        int entryCount = 0;
        long totalUncompressedBytes = 0;
        try (ZipInputStream zis = new ZipInputStream(
                new FileInputStream(zipPath.toFile()), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                ensureNotCancelled(cancellationRequested);
                if (++entryCount > MAX_ZIP_ENTRIES) {
                    throw resourceLimit("ugoira.log.limit.zip.entries", MAX_ZIP_ENTRIES);
                }
                if (!entry.isDirectory()) {
                    if (frameFiles.size() >= MAX_FRAME_COUNT) {
                        throw resourceLimit("ugoira.log.limit.frames", MAX_FRAME_COUNT);
                    }
                    if (!isSafeFrameEntryName(entry.getName())) {
                        throw new ZipException(message("ugoira.log.zip-entry.unsafe", id(artworkId), entry.getName()));
                    }
                    long declaredSize = entry.getSize();
                    if (declaredSize > MAX_ZIP_ENTRY_BYTES) {
                        throw resourceLimit("ugoira.log.limit.zip.entry-bytes", MAX_ZIP_ENTRY_BYTES / MIB);
                    }
                    if (declaredSize > 0 && declaredSize > MAX_ZIP_UNCOMPRESSED_BYTES - totalUncompressedBytes) {
                        throw resourceLimit("ugoira.log.limit.zip.total-bytes", MAX_ZIP_UNCOMPRESSED_BYTES / MIB);
                    }
                    String extension = entry.getName().substring(entry.getName().lastIndexOf('.'));
                    Path framePath = normalizedTempDir.resolve(frameFiles.size() + extension).normalize();
                    if (!framePath.startsWith(normalizedTempDir)) {
                        throw new ZipException(message("ugoira.log.zip-entry.unsafe", id(artworkId), entry.getName()));
                    }
                    long entryBytes = 0;
                    try (OutputStream out = Files.newOutputStream(
                            framePath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                        byte[] buf = new byte[8192];
                        int len;
                        while ((len = zis.read(buf)) != -1) {
                            ensureNotCancelled(cancellationRequested);
                            if (len > MAX_ZIP_ENTRY_BYTES - entryBytes) {
                                throw resourceLimit(
                                        "ugoira.log.limit.zip.entry-bytes", MAX_ZIP_ENTRY_BYTES / MIB);
                            }
                            if (len > MAX_ZIP_UNCOMPRESSED_BYTES - totalUncompressedBytes) {
                                throw resourceLimit(
                                        "ugoira.log.limit.zip.total-bytes", MAX_ZIP_UNCOMPRESSED_BYTES / MIB);
                            }
                            out.write(buf, 0, len);
                            entryBytes += len;
                            totalUncompressedBytes += len;
                        }
                    }
                    zis.closeEntry();
                    // 纯色 PNG 在 ZIP 中仍可能高度压缩；解压预算按实际写出字节执行。
                    validateFrame(framePath);
                    frameFiles.put(entry.getName(), framePath);
                    Integer progress = expectedFrames > 0
                            ? Math.min(100, (int) Math.round(frameFiles.size() * 100.0 / expectedFrames))
                            : null;
                    if (shouldEmitStepProgress(progress, lastProgress, lastAt)) {
                        publishProgress(progressListener, UgoiraProgress.builder()
                                .phase(UgoiraProgress.PHASE_EXTRACT)
                                .status(UgoiraProgress.STATUS_RUNNING)
                                .attempt(attempt)
                                .maxAttempts(maxAttempts)
                                .zipProgress(100)
                                .extractedFrames(frameFiles.size())
                                .totalFrames(expectedFrames > 0 ? expectedFrames : null)
                                .build());
                    }
                    continue;
                }
                zis.closeEntry();
            }
        }
        publishProgress(progressListener, UgoiraProgress.builder()
                .phase(UgoiraProgress.PHASE_EXTRACT)
                .status(UgoiraProgress.STATUS_COMPLETED)
                .attempt(attempt)
                .maxAttempts(maxAttempts)
                .zipProgress(100)
                .extractedFrames(frameFiles.size())
                .totalFrames(expectedFrames > 0 ? expectedFrames : frameFiles.size())
                .build());
        return frameFiles;
    }

    private List<Integer> resolveDelays(List<Integer> delays, int frameCount) {
        if (delays == null || delays.size() != frameCount) {
            return Collections.nCopies(frameCount, 100);
        }
        if (delays.stream().anyMatch(delay -> delay == null || delay <= 0)) throw new IllegalArgumentException("Invalid animation delay");
        return delays;
    }

    private String resolveOutputBaseName(Long artworkId, DownloadRequest.Other other) {
        if (other != null && other.getFileNames() != null && !other.getFileNames().isEmpty()) {
            return other.getFileNames().get(0);
        }
        return artworkId + "_p0";
    }

    private boolean runFfmpeg(Long artworkId, List<Map.Entry<String, Path>> orderedFrames,
                              List<Integer> delays, Path tempDir, Path downloadPath,
                              String outputBaseName, String format,
                              top.sywyar.pixivdownload.download.media.MediaOutputSettings encodingSettings,
                              int attempt, int maxAttempts,
                              Consumer<UgoiraProgress> progressListener,
                              BooleanSupplier cancellationRequested, UgoiraTemporaryBudget.Lease workspace, long reservedBytes) throws Exception {
        Path outputPath = downloadPath.resolve(outputBaseName + "." + format);
        Path partialOutput = downloadPath.resolve(outputBaseName + "." + format + ".part");
        long durationMs = Math.max(1L, delays.stream().mapToLong(Integer::longValue).sum());
        UgoiraProgress encoding = UgoiraProgress.builder()
                .phase(UgoiraProgress.PHASE_FFMPEG)
                .status(UgoiraProgress.STATUS_RUNNING)
                .attempt(attempt)
                .maxAttempts(maxAttempts)
                .zipProgress(100)
                .extractedFrames(orderedFrames.size())
                .totalFrames(orderedFrames.size())
                .ffmpegOutTimeMs(0L)
                .ffmpegDurationMs(durationMs)
                .ffmpegProgress(0)
                .build();
        ensureNotCancelled(cancellationRequested);
        long outputLimit = format.equals("webp") ? encoderSettings.getMaxOutputMib() * MIB : MAX_OTHER_OUTPUT_BYTES;
        Duration timeout = Duration.ofMinutes(encoderSettings.getTimeoutMinutes());
        java.util.function.LongConsumer reserveOutput = bytes -> {
            try { workspace.update(reservedBytes + bytes); }
            catch (IOException failure) { throw resourceLimit("ugoira.log.limit.temporary", encoderSettings.getTemporaryBudgetGib()); }
        };
        try {
            Files.deleteIfExists(partialOutput);
            Path workingDirectory = ffmpegWorkingDirectory(downloadPath);
            if (format.equals("webp")) {
                top.sywyar.pixivdownload.download.media.webp.UgoiraWebpEncoder.encode(
                        ffmpegRunner, orderedFrames.stream().map(Map.Entry::getValue).toList(), delays,
                        tempDir, workingDirectory, partialOutput, encodingSettings, encoderSettings,
                        outputLimit, timeout, cancellationRequested,
                        progress -> publishProgress(progressListener, encoding.toBuilder()
                                .phase(progress.waiting() ? UgoiraProgress.PHASE_WAITING_FFMPEG : UgoiraProgress.PHASE_FFMPEG)
                                .ffmpegOutTimeMs(progress.outTimeMs())
                                .ffmpegProgress(progress.waiting() ? null
                                        : Math.min(99, (int) (progress.outTimeMs() * 100 / durationMs)))
                                .build()), reserveOutput);
            } else {
                Path listFile = tempDir.resolve("frames.txt");
                StringBuilder concat = new StringBuilder();
                for (int i = 0; i < orderedFrames.size(); i++) {
                    concat.append("file '").append(orderedFrames.get(i).getValue().getFileName()).append("'\n")
                            .append("option framerate 1000\n")
                            .append("duration ").append(delays.get(i) / 1000.0).append('\n');
                }
                // 非 WebP 输出由 concat 的占位帧应用末帧时长。
                concat.append("file '").append(orderedFrames.get(orderedFrames.size() - 1).getValue().getFileName())
                        .append("'\noption framerate 1000\n");
                Files.writeString(listFile, concat, StandardCharsets.UTF_8);
                List<String> commandLine = new ArrayList<>(List.of(
                        "-y", "-nostdin", "-nostats", "-stats_period", "0.5", "-progress", "pipe:1",
                        "-f", "concat", "-safe", "0",
                        "-i", workingDirectory.relativize(listFile.toAbsolutePath()).toString()));
                commandLine.addAll(top.sywyar.pixivdownload.download.media.UgoiraEncoding.arguments(format, encodingSettings));
                int lastDelay = delays.get(delays.size() - 1);
                if (format.equals("gif")) commandLine.addAll(List.of("-final_delay", Integer.toString(Math.max(1, Math.round(lastDelay / 10f)))));
                if (format.equals("apng")) commandLine.addAll(List.of("-final_delay", lastDelay + "/1000"));
                commandLine.addAll(List.of("-fps_mode", "vfr"));
                if (format.equals("gif") || format.equals("apng")) {
                    commandLine.addAll(List.of("-t", Double.toString(durationMs / 1000.0)));
                }
                commandLine.add(workingDirectory.relativize(partialOutput.toAbsolutePath()).toString());
                int[] lastProgress = {-1};
                long[] lastAt = {0L};
                ffmpegRunner.run(FfmpegRunner.Tool.FFMPEG, commandLine, workingDirectory, partialOutput,
                        outputLimit, timeout, () -> {
                            ensureNotCancelled(cancellationRequested);
                            try { reserveOutput.accept(Files.exists(partialOutput) ? Files.size(partialOutput) : 0); }
                            catch (IOException failure) { throw new UncheckedIOException(failure); }
                            return false;
                        },
                        phase -> publishProgress(progressListener, phase == FfmpegRunner.Phase.WAITING
                                ? encoding.toBuilder().phase(UgoiraProgress.PHASE_WAITING_FFMPEG).ffmpegProgress(null).build()
                                : encoding),
                        line -> {
                            Long outTimeMs = parseFfmpegOutTimeMs(line);
                            if (outTimeMs == null) return;
                            int progress = Math.min(99, Math.max(0, (int) Math.round(outTimeMs * 100.0 / durationMs)));
                            if (shouldEmitStepProgress(progress, lastProgress, lastAt)) {
                                publishProgress(progressListener, encoding.toBuilder()
                                        .ffmpegOutTimeMs(Math.min(outTimeMs, durationMs)).ffmpegProgress(progress).build());
                            }
                        });
            }
            ensureNotCancelled(cancellationRequested);
            if (!Files.isRegularFile(partialOutput) || Files.size(partialOutput) == 0) return false;
            if (Files.size(partialOutput) > outputLimit) throw new IOException("Media output byte limit exceeded");
            reserveOutput.accept(Files.size(partialOutput));
            publishOutput(partialOutput, outputPath);
            publishProgress(progressListener, encoding.toBuilder()
                    .status(UgoiraProgress.STATUS_COMPLETED)
                    .ffmpegOutTimeMs(durationMs)
                    .ffmpegProgress(100)
                    .build());
            return true;
        } finally {
            try {
                Files.deleteIfExists(partialOutput);
            } catch (IOException cleanupFailure) {
                log.debug("Could not remove FFmpeg temporary output: errorType={}", cleanupFailure.getClass().getSimpleName());
            }
        }
    }

    boolean downloadZip(long artworkId, String url, Path path, String referer, String cookie,
                        int outerAttempt, int outerMaxAttempts,
                        Consumer<UgoiraProgress> progressListener,
                        BooleanSupplier cancellationRequested) {
        int maxRetries = 3;
        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            ensureNotCancelled(cancellationRequested);
            try {
                URI source = URI.create(url);
                URI refererUri = referer == null || referer.isBlank()
                        ? DEFAULT_PIXIV_REFERER
                        : URI.create(referer);
                long[] totalBytes = {0L};
                long[] downloadedBytes = {0L};
                int[] lastProgress = {-1};
                long[] lastBytes = {0L};
                long[] lastAt = {0L};
                boolean success = pixivImageDownloader.download(
                        source,
                        refererUri,
                        path,
                        cookie,
                        new PixivImageTransferObserver() {
                            @Override
                            public long maximumBytes() {
                                return Long.MAX_VALUE;
                            }

                            @Override
                            public void checkCancelled() {
                                ensureNotCancelled(cancellationRequested);
                            }

                            @Override
                            public void onContentLength(long contentLength) {
                                if (contentLength > MAX_ZIP_BYTES) {
                                    throw resourceLimit("ugoira.log.limit.zip.download", MAX_ZIP_BYTES / MIB);
                                }
                                totalBytes[0] = contentLength;
                            }

                            @Override
                            public void onBytesTransferred(long transferredBytes) {
                                if (transferredBytes <= 0) {
                                    return;
                                }
                                if (transferredBytes > MAX_ZIP_BYTES) {
                                    throw resourceLimit("ugoira.log.limit.zip.download", MAX_ZIP_BYTES / MIB);
                                }
                                downloadedBytes[0] = transferredBytes;
                                Integer progress = totalBytes[0] > 0
                                        ? Math.min(99, (int) (transferredBytes * 100 / totalBytes[0]))
                                        : null;
                                if (shouldEmitByteProgress(
                                        progress, transferredBytes, lastProgress, lastBytes, lastAt)) {
                                    publishProgress(progressListener, UgoiraProgress.builder()
                                            .phase(UgoiraProgress.PHASE_ZIP)
                                            .status(UgoiraProgress.STATUS_RUNNING)
                                            .attempt(outerAttempt)
                                            .maxAttempts(outerMaxAttempts)
                                            .zipDownloadedBytes(transferredBytes)
                                            .zipTotalBytes(totalBytes[0] > 0 ? totalBytes[0] : null)
                                            .zipProgress(progress)
                                            .build());
                                }
                            }
                        });
                if (success) {
                    publishProgress(progressListener, UgoiraProgress.builder()
                            .phase(UgoiraProgress.PHASE_ZIP)
                            .status(UgoiraProgress.STATUS_COMPLETED)
                            .attempt(outerAttempt)
                            .maxAttempts(outerMaxAttempts)
                            .zipDownloadedBytes(downloadedBytes[0])
                            .zipTotalBytes(totalBytes[0] > 0 ? totalBytes[0] : null)
                            .zipProgress(100)
                            .build());
                    return true;
                }
            } catch (CancellationException | UgoiraResourceLimitException e) {
                throw e;
            } catch (Exception e) {
                log.error(message("ugoira.log.zip.retry", "artworkId=" + artworkId, e.getClass().getSimpleName(), attempt, maxRetries));
                if (attempt < maxRetries) {
                    sleepCancellable(2000L * attempt, cancellationRequested);
                }
            }
        }
        return false;
    }

    private void publishProgress(Consumer<UgoiraProgress> progressListener, UgoiraProgress progress) {
        if (progressListener != null) {
            progressListener.accept(progress);
        }
    }

    private void ensureNotCancelled(BooleanSupplier cancellationRequested) {
        if (cancellationRequested != null && cancellationRequested.getAsBoolean()) {
            throw new CancellationException("download cancelled");
        }
    }

    void sleepCancellable(long millis, BooleanSupplier cancellationRequested) {
        long deadline = System.currentTimeMillis() + Math.max(0L, millis);
        while (true) {
            ensureNotCancelled(cancellationRequested);
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                return;
            }
            try {
                Thread.sleep(Math.min(remaining, 200L));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CancellationException("download cancelled");
            }
        }
    }

    private boolean shouldEmitByteProgress(Integer progress, long bytes,
                                           int[] lastProgress, long[] lastBytes, long[] lastAt) {
        long now = System.currentTimeMillis();
        int currentProgress = progress == null ? -1 : progress;
        if (currentProgress != lastProgress[0]
                || bytes - lastBytes[0] >= 512 * 1024
                || now - lastAt[0] >= 1000) {
            lastProgress[0] = currentProgress;
            lastBytes[0] = bytes;
            lastAt[0] = now;
            return true;
        }
        return false;
    }

    private boolean shouldEmitStepProgress(Integer progress, int[] lastProgress, long[] lastAt) {
        long now = System.currentTimeMillis();
        int currentProgress = progress == null ? -1 : progress;
        if (currentProgress != lastProgress[0] || now - lastAt[0] >= 1000) {
            lastProgress[0] = currentProgress;
            lastAt[0] = now;
            return true;
        }
        return false;
    }

    private Long parseFfmpegOutTimeMs(String line) {
        if (line == null) {
            return null;
        }
        if (line.startsWith("out_time_ms=")) {
            try {
                return Math.max(0L, Long.parseLong(line.substring("out_time_ms=".length()).trim()) / 1000L);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        if (!line.startsWith("out_time=")) {
            return null;
        }
        String value = line.substring("out_time=".length()).trim();
        String[] parts = value.split(":");
        if (parts.length != 3) {
            return null;
        }
        try {
            long hours = Long.parseLong(parts[0]);
            long minutes = Long.parseLong(parts[1]);
            double seconds = Double.parseDouble(parts[2]);
            return Math.max(0L, (long) (((hours * 60 + minutes) * 60 + seconds) * 1000));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private void validateFrame(Path framePath) throws IOException {
        try (ImageInputStream input = ImageIO.createImageInputStream(framePath.toFile())) {
            if (input == null) {
                throw new ZipException(message("ugoira.log.zip.frame.invalid", framePath.getFileName()));
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new ZipException(message("ugoira.log.zip.frame.invalid", framePath.getFileName()));
            }
            ImageReader reader = readers.next();
            try {
                String fileName = framePath.getFileName().toString().toLowerCase(Locale.ROOT);
                String format = reader.getFormatName();
                boolean expectedFormat = (fileName.endsWith(".jpg") || fileName.endsWith(".jpeg"))
                        ? "JPEG".equalsIgnoreCase(format)
                        : "PNG".equalsIgnoreCase(format);
                if (!expectedFormat) {
                    throw new ZipException(message("ugoira.log.zip.frame.invalid", framePath.getFileName()));
                }
                reader.setInput(input, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || (long) width * height > MAX_FRAME_PIXELS) {
                    throw resourceLimit("ugoira.log.limit.frame-pixels", MAX_FRAME_PIXELS);
                }
            } finally {
                reader.dispose();
            }
        }
    }

    private boolean isSafeFrameEntryName(String entryName) {
        if (entryName == null || entryName.isBlank() || entryName.length() > 128
                || ".".equals(entryName) || "..".equals(entryName)) {
            return false;
        }
        for (int i = 0; i < entryName.length(); i++) {
            char c = entryName.charAt(i);
            if (!(c >= 'a' && c <= 'z')
                    && !(c >= 'A' && c <= 'Z')
                    && !(c >= '0' && c <= '9')
                    && c != '.' && c != '_' && c != '-') {
                return false;
            }
        }
        String normalized = entryName.toLowerCase(Locale.ROOT);
        return normalized.endsWith(".jpg") || normalized.endsWith(".jpeg")
                || normalized.endsWith(".png");
    }

    static Path ffmpegWorkingDirectory(Path directory) {
        Path working = directory.toAbsolutePath().normalize();
        // CreateProcess 的工作目录仍受 258 字符限制，与 NIO 文件路径支持分开处理。
        if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows")) {
            while (working.toString().length() > 258 && working.getParent() != null) {
                working = working.getParent();
            }
        }
        return working;
    }

    private UgoiraResourceLimitException resourceLimit(String code, Object... args) {
        return new UgoiraResourceLimitException(message(code, args));
    }

    void cleanup(Long artworkId, Path zipPath, Path tempDir) {
        Exception failure = null;
        int failures = 0;
        try { DownloadTemporaryFiles.deleteIfExists(zipPath); } catch (IOException | SecurityException e) {
            failure = e;
            failures++;
        }
        try {
            if (Files.exists(tempDir)) {
                try (var paths = Files.walk(tempDir)) {
                    for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                        try { DownloadTemporaryFiles.deleteIfExists(path); } catch (IOException | SecurityException e) {
                            failure = e;
                            failures++;
                        }
                    }
                }
            }
        } catch (IOException | UncheckedIOException | SecurityException e) {
            failure = e;
            failures++;
        }
        if (failure != null) {
            log.warn("Ugoira temporary cleanup incomplete: artworkId={}, failures={}, reason={}",
                    artworkId, failures, failure.getClass().getSimpleName());
        }
    }

    private static final class UgoiraResourceLimitException extends RuntimeException {
        private UgoiraResourceLimitException(String message) {
            super(message);
        }
    }

    private String message(String code, Object... args) {
        return messages.getForLog(code, args);
    }

    private String id(Long value) {
        return String.valueOf(value);
    }

    private String text(int value) {
        return String.valueOf(value);
    }
}
