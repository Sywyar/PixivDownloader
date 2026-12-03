package top.sywyar.pixivdownload.core.asset.storage;

import org.springframework.stereotype.Component;
import top.sywyar.pixivdownload.i18n.AppMessages;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;

@Component(WorkFileOperations.MANAGED)
public final class WorkStorageTransactions implements WorkFileOperations {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(WorkStorageTransactions.class);
    private final WorkStorage storage;
    private final AppMessages messages;

    public WorkStorageTransactions(WorkStorage storage, AppMessages messages) {
        this.storage = storage;
        this.messages = messages;
    }

    @Override public void changeFiles(Map<Path, Path> writes, Collection<Path> deletes, Runnable records) throws IOException {
        changeFiles(writes, deletes, Set.of(), Map.of(), records);
    }

    @Override public void changeFiles(Map<Path, Path> writes, Collection<Path> deletes, Set<Path> createOnly,
                                      Runnable records) throws IOException {
        changeFiles(writes, deletes, createOnly, Map.of(), records);
    }

    @Override public void changeFiles(Map<Path, Path> writes, Collection<Path> deletes, Set<Path> createOnly,
                                      Map<Path, String> expectedHashes, Runnable records) throws IOException {
        var publications = new LinkedHashMap<String, Path>();
        for (var entry : writes.entrySet()) {
            String key = WorkStorageReference.file(entry.getKey()).key();
            if (publications.putIfAbsent(key, entry.getValue()) != null) throw new IOException("Duplicate publication target");
        }
        var hashes = new HashMap<String, String>();
        for (var entry : expectedHashes.entrySet()) hashes.put(WorkStorageReference.file(entry.getKey()).key(), entry.getValue());
        var changes = new WorkStorageChanges(publications, keys(deletes), keys(createOnly), hashes);
        try {
            storage.publish(WorkStorageReference.FILESYSTEM, changes, records);
        } catch (java.nio.file.FileAlreadyExistsException conflict) {
            for (Path target : createOnly) {
                if (WorkStorageReference.file(target).key().equals(conflict.getFile()))
                    throw new java.nio.file.FileAlreadyExistsException(target.toAbsolutePath().normalize().toString());
            }
            throw conflict;
        }
    }

    private static Set<String> keys(Collection<Path> files) {
        var keys = new LinkedHashSet<String>();
        for (Path path : files) keys.add(WorkStorageReference.file(path).key());
        return keys;
    }

    @Override public boolean deleteAtomically(Collection<Path> files, Runnable records) {
        return delete(files, Map.of(), records);
    }

    @Override public boolean deleteArchivedFiles(Map<Path, String> archived, Runnable records) {
        if (archived.isEmpty()) throw new IllegalArgumentException("Empty archive deletion");
        return delete(archived.keySet(), archived, records);
    }

    private boolean delete(Collection<Path> files, Map<Path, String> hashes, Runnable records) {
        try {
            changeFiles(Map.of(), files, Set.of(), hashes, records);
            return true;
        } catch (IOException failure) {
            LOG.warn(messages.getForLog("download.delete.log.stage-failed", failure.getMessage()));
            return false;
        }
    }
}
