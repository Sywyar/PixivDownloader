package top.sywyar.pixivdownload.core.asset.storage;

import org.springframework.stereotype.Component;
import top.sywyar.pixivdownload.common.PlainFilePathGuard;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.download.DownloadStepProgress;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Consumer;

/** 通过源、目标提供方传输整件作品。迁移期间始终使用原始物理引用。 */
@Component
public final class WorkStorageTransfer {
    private final WorkStorage storage;

    public WorkStorageTransfer(WorkStorage storage) {
        this.storage = storage;
    }

    public void copy(Map<Path, WorkStorageReference> sources, Map<Path, WorkStorageReference> targets,
                     Consumer<Map<Path, String>> records) throws IOException {
        if (targets.isEmpty() || !sources.keySet().containsAll(targets.keySet())
                || !Collections.disjoint(sources.values(), targets.values()))
            throw new IllegalArgumentException("Invalid work migration references");
        URI location = targets.values().iterator().next().location();
        if (targets.values().stream().anyMatch(ref -> !ref.location().equals(location))
                || new HashSet<>(targets.values()).size() != targets.size())
            throw new IllegalArgumentException("A work must have distinct targets in one location");
        var destination = storage.engine(location);
        withStaging(scratch -> publish(sources, targets, records, location, destination, scratch));
    }

    public void recoverStaging() throws IOException {
        if (Files.notExists(RuntimeFiles.workStorageMigrationDirectory(), LinkOption.NOFOLLOW_LINKS)) return;
        withStaging(null);
    }

    private interface StagingAction { void run(Path scratch) throws IOException; }

    private static void withStaging(StagingAction action) throws IOException {
        Path scratch = RuntimeFiles.workStorageMigrationDirectory();
        Path lockFile = scratch.resolve("stage.lock");
        PlainFilePathGuard.requirePlainParent(lockFile, true);
        try (var channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             var lock = channel.tryLock()) {
            if (lock == null) throw new IOException("STORAGE_MIGRATION_BUSY");
            // 获得独占锁后才能回收上个进程中断时留下的暂存文件。
            clear(scratch);
            if (action != null)
                try (Closeable cleanup = () -> clear(scratch)) { action.run(scratch); }
        } catch (OverlappingFileLockException busy) {
            throw new IOException("STORAGE_MIGRATION_BUSY", busy);
        }
    }

    private void publish(Map<Path, WorkStorageReference> sources, Map<Path, WorkStorageReference> targets,
                         Consumer<Map<Path, String>> records, URI location, WorkStorageProvider destination,
                         Path scratch) throws IOException {
        var versions = new LinkedHashMap<Path, Snapshot>();
        var hashes = new LinkedHashMap<Path, String>();
        var writes = new LinkedHashMap<String, Path>();
        var paths = new LinkedHashMap<String, String>();
        for (var entry : targets.entrySet()) {
            Path path = entry.getKey();
            String key = entry.getValue().key();
            var source = snapshot(sources.get(path));
            Path staged = Files.createTempFile(scratch, "part-", ".tmp");
            String digest;
            try (var output = Files.newOutputStream(staged, LinkOption.NOFOLLOW_LINKS)) {
                digest = source.transfer(output, "storage.migration.copy-source", false);
            }
            source.verifySource(digest);
            hashes.put(path, digest);
            versions.put(path, source);
            writes.put(key, staged);
            paths.put(key, storage.locations().storagePath(path));
        }
        var changes = new WorkStorageChanges(writes, Set.of(), writes.keySet(), Map.of(), paths);
        var verified = new WorkUploadProgress.Tracker(ignored -> {}, true);
        try {
            ScopedValue.where(WorkUploadProgress.CURRENT, verified).call(() -> {
                WorkStorageCommit.publish(destination, location, changes, () -> {
                    try {
                        for (var entry : targets.entrySet()) {
                            Path path = entry.getKey();
                            var target = entry.getValue();
                            if (!verified.verifiedUpload(target, hashes.get(path))) verify(target, hashes.get(path));
                        }
                        for (var entry : versions.entrySet()) entry.getValue().verifySource(hashes.get(entry.getKey()));
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                    records.accept(Map.copyOf(hashes));
                });
                return null;
            });
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
    }

    public void verify(WorkStorageReference ref, String sha256) throws IOException {
        var captured = snapshot(ref);
        if (!captured.transfer(OutputStream.nullOutputStream(), "storage.migration.verify-target", true).equalsIgnoreCase(sha256))
            throw new IOException("STORAGE_CHECKSUM_MISMATCH");
        captured.requireCurrent();
    }

    public void remove(WorkStorageReference ref, String sha256, Runnable records) throws IOException {
        guardLocal(ref);
        storage.engine(ref.location()).removeVerified(ref, sha256);
        // 进程可能在删除后、确认前退出，此时持久化的清理凭据仍可重试。
        records.run();
    }

    private Snapshot snapshot(WorkStorageReference ref) throws IOException {
        var engine = storage.engine(ref.location());
        guardLocal(ref);
        return new Snapshot(engine, ref, engine.stat(ref).orElseThrow(() -> new NoSuchFileException("Missing work storage object")));
    }

    private record Snapshot(WorkStorageProvider engine, WorkStorageReference ref, WorkStorageMetadata metadata) {
        private String transfer(OutputStream output, String step, boolean fromStorage) throws IOException {
            MessageDigest digest;
            try { digest = MessageDigest.getInstance("SHA-256"); }
            catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
            var measured = DownloadStepProgress.measureBytes(new DigestOutputStream(output, digest), "common", step, null, metadata.length());
            try {
                if (fromStorage) WorkStorageRead.transferFromStorage(engine, ref, metadata, measured);
                else WorkStorageRead.transfer(engine, ref, metadata.version(), 0, metadata.length(), measured);
            } finally { DownloadStepProgress.clear(); }
            return HexFormat.of().formatHex(digest.digest());
        }

        private void verifySource(String sha256) throws IOException {
            guardLocal(ref);
            if (!engine.isMigrationSourceCurrent(ref, metadata, sha256)) throw new IOException("STORAGE_REFERENCE_CHANGED");
        }

        private void requireCurrent() throws IOException {
            guardLocal(ref);
            if (engine.stat(ref).filter(metadata::equals).isEmpty()) throw new IOException("STORAGE_REFERENCE_CHANGED");
        }
    }

    private static void guardLocal(WorkStorageReference ref) throws IOException {
        if (!WorkStorageReference.FILESYSTEM.equals(ref.location())) return;
        Path file = Path.of(URI.create(ref.key()));
        if (!Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) PlainFilePathGuard.requirePlainRegularFile(file);
    }

    private static void clear(Path scratch) throws IOException {
        try (var files = Files.newDirectoryStream(scratch, "part-*.tmp")) {
            for (Path file : files) {
                PlainFilePathGuard.requirePlainRegularFile(file);
                Files.delete(file);
            }
        }
    }
}
