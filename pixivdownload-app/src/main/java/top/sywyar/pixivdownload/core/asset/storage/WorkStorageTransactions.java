package top.sywyar.pixivdownload.core.asset.storage;

import org.springframework.stereotype.Component;
import top.sywyar.pixivdownload.i18n.AppMessages;

import top.sywyar.pixivdownload.core.asset.StorageDiagnostics;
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
        if (storage.locations() != null && routeRegistered(writes, deletes, createOnly, expectedHashes, records)) return;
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

    @Override public boolean registered(Path path) {
        return storage.locations() != null && storage.locations().find(path).isPresent();
    }

    @Override public boolean hasRegisteredBelow(Path directory) {
        return storage.hasRegisteredBelow(directory);
    }

    @Override public List<Path> registeredBelow(Path directory) {
        return storage.registeredBelow(directory);
    }

    private boolean routeRegistered(Map<Path, Path> writes, Collection<Path> deletes, Set<Path> createOnly,
                                    Map<Path, String> hashes, Runnable records) throws IOException {
        var targets = new LinkedHashSet<>(writes.keySet());
        targets.addAll(deletes);
        Path existing = WorkStoragePath.EXISTING_OUTPUT.isBound() ? WorkStoragePath.EXISTING_OUTPUT.get() : null;
        boolean hintOnly = existing != null && targets.add(existing);
        storage.locations().requireNoPending(targets);
        if (hintOnly) targets.remove(existing);
        var references = new HashMap<Path, WorkStorageReference>();
        var destinations = new HashSet<URI>();
        boolean local = false;
        for (Path path : targets) {
            var ref = storage.locations().find(path);
            if (ref.isPresent()) {
                references.put(path, ref.get());
                destinations.add(ref.get().location());
            } else if (java.nio.file.Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) local = true;
        }
        if (existing != null && !writes.isEmpty()) {
            var ref = storage.locations().find(existing);
            if (ref.isPresent()) destinations.add(ref.get().location());
            else if (java.nio.file.Files.isRegularFile(existing, java.nio.file.LinkOption.NOFOLLOW_LINKS)) local = true;
        }
        if (destinations.isEmpty() && (local || writes.isEmpty())) return false;
        if (local || destinations.size() > 1) throw new IOException("Cannot publish one work across multiple storage locations");
        URI location = destinations.isEmpty() ? storage.defaultLocation() : destinations.iterator().next();
        if (location.equals(WorkStorageReference.FILESYSTEM)) return false;
        var added = new LinkedHashMap<Path, WorkStorageReference>();
        var removed = new LinkedHashMap<Path, WorkStorageReference>();
        var uploads = new LinkedHashMap<String, Path>();
        var exclusive = new HashSet<String>();
        var paths = new HashMap<String, String>();
        var checked = new HashMap<String, String>();
        for (var entry : writes.entrySet()) {
            Path target = entry.getKey();
            var ref = references.get(target);
            if (ref == null) {
                ref = WorkStorage.newReference(location, target);
                added.put(target, ref);
            } else if (createOnly.contains(target)) {
                throw new java.nio.file.FileAlreadyExistsException(target.toAbsolutePath().normalize().toString());
            }
            uploads.put(ref.key(), entry.getValue());
            paths.put(ref.key(), storage.locations().storagePath(target));
            if (added.containsKey(target)) exclusive.add(ref.key());
            if (hashes.containsKey(target)) checked.put(ref.key(), hashes.get(target));
        }
        var erase = new HashSet<String>();
        for (Path path : deletes) {
            var ref = references.get(path);
            if (ref == null) {
                if (hashes.containsKey(path)) throw new IOException("Missing archived work file");
                continue;
            }
            removed.put(path, ref);
            erase.add(ref.key());
            if (hashes.containsKey(path)) checked.put(ref.key(), hashes.get(path));
        }
        try {
            storage.publish(location, new WorkStorageChanges(uploads, erase, exclusive, checked, paths),
                    () -> storage.locations().record(added, references, removed, records));
        } catch (java.nio.file.FileAlreadyExistsException conflict) {
            for (var entry : added.entrySet()) {
                if (entry.getValue().key().equals(conflict.getFile()))
                    throw new java.nio.file.FileAlreadyExistsException(entry.getKey().toAbsolutePath().normalize().toString());
            }
            throw conflict;
        } catch (org.springframework.dao.DataIntegrityViolationException conflict) {
            for (Path target : createOnly) {
                if (added.containsKey(target) && storage.locations().find(target).isPresent())
                    throw new java.nio.file.FileAlreadyExistsException(target.toAbsolutePath().normalize().toString());
            }
            throw conflict;
        }
        return true;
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
            LOG.warn(messages.getForLog("download.delete.log.stage-failed", StorageDiagnostics.reason(failure)));
            return false;
        }
    }
}
