package top.sywyar.pixivdownload.storagefilesystem;

import top.sywyar.pixivdownload.core.asset.FileTransactionService;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageChanges;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageCommit;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageMetadata;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageProvider;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageRead;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference;

import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** 本地作品引擎。写入沿用宿主的文件恢复日志及同事务登记。 */
public final class FileSystemStorage implements WorkStorageProvider {
    private final FileTransactionService transactions;

    public FileSystemStorage(FileTransactionService transactions) {
        this.transactions = Objects.requireNonNull(transactions);
    }

    @Override public String scheme() { return "file"; }

    private static Path resolve(URI location, String key) throws IOException {
        if (!location.equals(WorkStorageReference.FILESYSTEM)) throw new IOException("Unknown filesystem location");
        try {
            Path path = Path.of(URI.create(key));
            if (!key.equals(path.toUri().toASCIIString()) || !path.isAbsolute() || !path.equals(path.normalize()) || path.getFileName() == null
                    || !path.getFileSystem().equals(FileSystems.getDefault())) {
                throw new IllegalArgumentException("Invalid stored file");
            }
            return path;
        } catch (IllegalArgumentException | FileSystemNotFoundException failure) {
            throw new IOException("Invalid filesystem storage reference", failure);
        }
    }

    @Override public Optional<WorkStorageMetadata> stat(WorkStorageReference ref) throws IOException {
        Path path = resolve(ref.location(), ref.key());
        return metadata(path);
    }

    private static Optional<WorkStorageMetadata> metadata(Path path) throws IOException {
        try {
            var attributes = Files.readAttributes(path, BasicFileAttributes.class);
            if (!attributes.isRegularFile()) return Optional.empty();
            return Optional.of(new WorkStorageMetadata(attributes.size(),
                    path + "\n" + attributes.lastModifiedTime() + "\n" + attributes.size()));
        } catch (NoSuchFileException missing) {
            return Optional.empty();
        }
    }

    @Override public void read(WorkStorageReference ref, String version, WorkStorageRead request) throws IOException {
        Path path = resolve(ref.location(), ref.key());
        var metadata = metadata(path).orElseThrow(() -> new NoSuchFileException("Missing work file"));
        if (!version.equals(metadata.version())) throw new IOException("Work storage object changed");
        request.fromFile(path);
    }

    @Override public void publish(URI location, WorkStorageChanges changes, WorkStorageCommit commit) throws IOException {
        var writes = new LinkedHashMap<Path, Path>();
        var deletes = new LinkedHashSet<Path>();
        var createOnly = new HashSet<Path>();
        var hashes = new HashMap<Path, String>();
        for (var entry : changes.writes().entrySet()) {
            if (writes.putIfAbsent(resolve(location, entry.getKey()), entry.getValue()) != null)
                throw new IOException("Duplicate filesystem publication target");
        }
        for (String key : changes.deletes()) deletes.add(resolve(location, key));
        for (String key : changes.createOnly()) createOnly.add(resolve(location, key));
        for (var entry : changes.expectedHashes().entrySet()) {
            if (hashes.putIfAbsent(resolve(location, entry.getKey()), entry.getValue()) != null)
                throw new IOException("Duplicate filesystem verification target");
        }
        try {
            transactions.changeFiles(writes, deletes, createOnly, hashes, commit::commit);
        } catch (FileAlreadyExistsException conflict) {
            for (String key : changes.createOnly()) {
                if (resolve(location, key).toString().equals(conflict.getFile())) throw commit.alreadyExists(key);
            }
            throw conflict;
        }
    }
}
