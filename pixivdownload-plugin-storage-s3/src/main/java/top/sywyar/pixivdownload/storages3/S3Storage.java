package top.sywyar.pixivdownload.storages3;

import top.sywyar.pixivdownload.core.download.DownloadProgressBudget;

import top.sywyar.pixivdownload.core.download.DownloadStepProgress;

import top.sywyar.pixivdownload.i18n.MessageResolver;

import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.security.*;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import top.sywyar.pixivdownload.config.OutboundTransportFailure;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadAttempt;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException.Reason;
import java.util.*;
import java.util.function.Supplier;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageChanges;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageCommit;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageMetadata;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageProvider;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageRead;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException;
import top.sywyar.pixivdownload.core.asset.storage.WorkUploadProgress;
import top.sywyar.pixivdownload.plugin.api.storage.PluginMainDatabase;

/** 不可变对象在索引和作品记录一起提交后可见。 */
public final class S3Storage implements WorkStorageProvider, AutoCloseable, Runnable {
    private static final Logger LOG = LoggerFactory.getLogger(S3Storage.class);
    private final FailureWarnings cleanupWarnings = new FailureWarnings();
    private final FailureWarnings recoveryWarnings = new FailureWarnings();

    interface Clients { S3Client open(S3Target target) throws IOException; }
    private final Supplier<S3Target> selected;
    private final Clients clients;
    private final java.util.function.BooleanSupplier verifyUploads;
    private final PluginMainDatabase database;
    private final S3PathPublisher paths;
    private final S3ReadCache cache;
    private final S3MultipartUploads multipart;
    private final S3StagingJournal staging;
    private final MessageResolver messages;
    private String lastRecoveryLocation = "";

    private static final class Publication {
        final UUID id = UUID.randomUUID();
        final UUID attempt = DownloadAttempt.CURRENT_ID.isBound() ? DownloadAttempt.CURRENT_ID.get() : null;
        String stage = "PREPARE";
        String request;
        boolean prepared;
        final Map<String, DownloadProgressBudget> copies = new HashMap<>();
    }

    S3Storage(Supplier<S3Target> selected, Clients clients, PluginMainDatabase database, MessageResolver messages,
              S3MultipartUploads multipart, S3StagingJournal staging, Path cacheDirectory, int ttlMinutes,
              java.util.function.BooleanSupplier verifyUploads) {
        this.verifyUploads = verifyUploads;
        this.cache = new S3ReadCache(cacheDirectory, ttlMinutes);
        this.selected = selected;
        this.clients = clients;
        this.messages = messages;
        this.database = database;
        this.multipart = multipart;
        this.staging = staging;
        this.paths = new S3PathPublisher(database, multipart, staging);
    }

    void startRecovery(top.sywyar.pixivdownload.plugin.api.task.PluginRuntimeTaskRegistrar tasks) {
        multipart.start(tasks, clients, this);
    }

    @Override public void run() {
        cache.cleanExpired();
        try {
            settleStaging(staging.due());
        } catch (SQLException | RuntimeException failure) {
            cleanupFailure("s3", 0, 1, diagnosticReason(failure));
        }
        try {
            String stored = database.read(s -> S3Index.nextLocation(s, lastRecoveryLocation));
            if (stored == null) { lastRecoveryLocation = ""; return; }
            lastRecoveryLocation = stored;
            URI location = URI.create(stored);
            boolean due = database.read(s -> !S3Paths.due(s, location, System.currentTimeMillis()).isEmpty() || !S3Index.due(s, location, System.currentTimeMillis()).isEmpty());
            if (!due) return;
            var target = S3Target.resolve(location);
            try (var client = clients.open(target)) { collect(location, target, client, List.of(), null); }
        } catch (IOException | RuntimeException failure) {
            long occurrences = recoveryWarnings.record(1);
            if (occurrences > 0) LOG.warn(messages.getForLog("log.path.unavailable", "s3", null, null, diagnosticReason(failure), occurrences));
        }
    }

    @Override public void close() throws IOException {
        try { multipart.close(); } finally { cache.close(); }
    }

    @Override public boolean isMigrationSourceCurrent(WorkStorageReference ref, WorkStorageMetadata expected, String sha256) throws IOException {
        var target = S3Target.resolve(ref.location());
        try (var client = clients.open(target)) {
            return paths.isMigrationSourceCurrent(client, target, ref, expected, sha256);
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404 || failure.statusCode() == 412) return false;
            throw failure(failure);
        } catch (SdkException failure) { throw failure(failure); }
    }

    @Override public void removeVerified(WorkStorageReference ref, String sha256) throws IOException {
        var target = S3Target.resolve(ref.location());
        try (var client = clients.open(target)) {
            paths.removeVerified(client, target, ref, sha256);
        } catch (SdkException failure) { throw failure(failure); }
        catch (UncheckedIOException failure) { throw failure.getCause(); }
    }

    @Override public String scheme() { return S3Target.SCHEME; }
    @Override public URI writeLocation(URI selector) throws IOException {
        if (S3Target.SELECTOR.equals(selector)) {
            try { return selected.get().location(); }
            catch (IllegalArgumentException invalid) { throw new WorkStorageUnavailableException("s3", Reason.CONFIGURATION, null); }
        }
        return S3Target.resolve(selector).location();
    }

    @Override public Optional<WorkStorageMetadata> stat(WorkStorageReference ref) throws IOException {
        var target = S3Target.resolve(ref.location());
        String id = S3Index.id(ref.location(), ref.key());
        var source = paths.source(id);
        if (source.entry() == null) return Optional.empty();
        try (var client = clients.open(target)) {
            if (S3Paths.isGeneration(source.entry().generation())) {
                var pending = database.read(s -> S3Paths.dueForWork(s, id, System.currentTimeMillis()));
                if (pending != null) {
                    collect(ref.location(), target, client, List.of(pending), null);
                    source = paths.source(id);
                    if (source.entry() == null) return Optional.empty();
                }
            }
            String physicalKey = source.entry().generation();
            var meta = client.headObject(r -> r.bucket(target.bucket()).key(physicalKey));
            if (!source.ownsReadObject(meta.metadata())) return Optional.empty();
            return Optional.of(new WorkStorageMetadata(meta.contentLength(), physicalKey + "\n" + meta.eTag()));
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404) return Optional.empty();
            throw failure(failure);
        } catch (SdkException failure) { throw failure(failure); }
    }

    @Override public void read(WorkStorageReference ref, String version, WorkStorageRead read) throws IOException {
        var target = S3Target.resolve(ref.location());
        var source = paths.source(S3Index.id(ref.location(), ref.key()));
        var entry = source.entry();
        if (entry == null || !version.startsWith(entry.generation() + "\n")) throw new IOException("S3 object changed");
        if (read.length() == 0 && !read.requiresFile() && !read.requiresStorageRead()) {
            read.fromStream(InputStream.nullInputStream());
            return;
        }
        String etag = version.substring(entry.generation().length() + 1);
        String extension = ref.key().substring(ref.key().lastIndexOf('.') + 1);
        String name = S3ReadCache.name(S3Index.id(ref.location(), ref.key()), version, entry.sha256(), extension);
        try (var client = clients.open(target);
             var lease = read.requiresStorageRead() ? null : cache.acquire(name, read.offset() == 0)) {
            Path local = lease == null ? null : lease.hit(entry.sha256());
            if (local != null) {
                // A previously selected version must still be available to the current credentials.
                var current = client.headObject(r -> r.bucket(target.bucket()).key(entry.generation()).ifMatch(etag));
                if (!source.ownsReadObject(current.metadata())) throw new IOException("STORAGE_OWNERSHIP_CONFLICT");
                if (!etag.equals(current.eTag()) || current.contentLength() != Files.size(local))
                    throw new IOException("S3 object changed");
                if (read.offset() > current.contentLength() || read.length() > current.contentLength() - read.offset())
                    throw new IOException("Invalid S3 read range");
                if (read.offset() == 0 && read.length() == current.contentLength())
                    LOG.debug("S3 media read: source=LOCAL_CACHE bytes={}", read.length());
                read.fromFile(local);
                return;
            }
            var get = GetObjectRequest.builder().bucket(target.bucket()).key(entry.generation()).ifMatch(etag);
            if (read.length() > 0) get.range("bytes=" + read.offset() + "-" + (Math.addExact(read.offset(), read.length()) - 1));
            try (var response = client.getObject(get.build())) {
                if (!source.ownsReadObject(response.response().metadata())) {
                    response.abort();
                    throw new IOException("STORAGE_OWNERSHIP_CONFLICT");
                }
                if (response.response().contentLength() != read.length() ||
                        (read.length() > 0 && !validRange(response, read))) {
                    response.abort();
                    throw new IOException("S3 returned a different range");
                }
                boolean whole = read.offset() == 0 && read.length() > 0
                        && ("bytes 0-" + (read.length() - 1) + "/" + read.length()).equals(response.response().contentRange());
                LOG.debug("S3 media read: source=OBJECT_STORE purpose=READ full={} bytes={}", whole, read.length());
                InputStream input = response;
                if (lease != null) {
                    if (whole) input = lease.capture(input, read.length(), entry.sha256());
                    else lease.abandon();
                }
                read.fromStream(input);
            }
        } catch (SdkException failure) { throw failure(failure); }
    }

    private static boolean validRange(ResponseInputStream<GetObjectResponse> response, WorkStorageRead read) {
        String actual = response.response().contentRange();
        return response.response().sdkHttpResponse().statusCode() == 206 && actual != null
                && actual.startsWith("bytes " + read.offset() + "-" + (read.offset() + read.length() - 1) + "/");
    }

    @Override public void publish(URI location, WorkStorageChanges changes, WorkStorageCommit commit) throws IOException {
        var target = S3Target.resolve(location);
        var keys = new LinkedHashSet<>(changes.writes().keySet());
        keys.addAll(changes.deletes());
        var old = new HashMap<String, S3Index.Entry>();
        var staged = new HashMap<String, S3Index.Entry>();
        var previousPaths = new HashMap<String, S3Paths>();
        var scheduled = new LinkedHashMap<String, S3Paths>();
        var publication = new Publication();
        info("log.publish.start", target.service(), publication.id, publication.attempt,
                changes.writes().size(), changes.deletes().size());
        var tracker = WorkUploadProgress.CURRENT.isBound() ? WorkUploadProgress.CURRENT.get() : null;
        boolean verify = verifyUploads.getAsBoolean();
        var budget = DownloadProgressBudget.CURRENT.isBound() ? DownloadProgressBudget.CURRENT.get() : null;
        if (budget == null) budget = new DownloadProgressBudget();
        int weight = verify ? 12 : 9;
        var checks = budget.child(1, weight);
        var files = budget.child(weight - 3, weight);
        var copies = budget.child(2, weight);
        var steps = DownloadStepProgress.CURRENT.isBound() ? DownloadStepProgress.CURRENT.get() : null;
        var progress = tracker != null && !changes.writes().isEmpty()
                ? tracker.beginPublication(steps == null ? null : update -> steps.accept(uploadStep(update))) : null;
        try (var client = clients.open(target)) {
            collect(location, target, client, List.of(), null);
            int checkedKeys = 0;
            reportFiles("queue.path.check", 0, keys.size());
            for (String key : keys) {
                String id = S3Index.id(location, key);
                var previous = database.read(s -> S3Index.find(s, id));
                old.put(key, previous);
                if (previous != null && changes.createOnly().contains(key)) throw commit.alreadyExists(key);
                var named = database.read(s -> S3Paths.find(s, "work_id", id));
                if (previous != null && named == null) throw new IOException("STORAGE_REFERENCE_CHANGED");
                String expected = changes.expectedHashes().get(key);
                if (changes.writes().containsKey(key)) {
                    String path = named == null ? changes.paths().getOrDefault(key, key) : named.key();
                    if (named == null) named = database.read(s -> S3Paths.find(s, "path_id", S3Index.id(location, path)));
                    try {
                        var next = S3Paths.next(location, path, id, named, S3Paths.STAGING + UUID.randomUUID());
                        publication.request = "HEAD_DESTINATION";
                        scheduled.put(key, paths.rememberNamed(client, target, next, named, previous));
                        publication.request = null;
                    } catch (FileAlreadyExistsException conflict) {
                        if (changes.createOnly().contains(key)) throw commit.alreadyExists(key);
                        throw conflict;
                    }
                    if (expected != null) {
                        publication.request = "GET_EXISTING";
                        S3PathPublisher.verifyWriteSource(client, target, previous, expected);
                        publication.request = null;
                    }
                } else if (named != null && !named.deleting()) {
                    publication.request = expected == null ? "HEAD_DESTINATION" : "GET_EXISTING";
                    scheduled.put(key, paths.deletion(client, target, named, previous, expected, false));
                    publication.request = null;
                } else if (expected != null) {
                    throw new IOException("STORAGE_REFERENCE_CHANGED");
                }
                previousPaths.put(key, named);
                checks.measure(++checkedKeys, keys.size());
                reportFiles("queue.path.check", checkedKeys, keys.size());
            }
            boolean outerTransaction = TransactionSynchronizationManager.isSynchronizationActive();
            var journalEntries = new ArrayList<S3StagingJournal.Entry>();
            if (outerTransaction) afterTransaction(location, target, List.copyOf(scheduled.values()), publication, journalEntries);
            publication.stage = "UPLOAD";
            long bytes = 0;
            var sizes = new HashMap<String, Long>();
            for (var write : changes.writes().entrySet()) {
                long size = Files.size(write.getValue());
                sizes.put(write.getKey(), size);
                bytes = Math.addExact(bytes, size);
            }
            if (tracker != null) tracker.schedule(bytes);
            for (var write : changes.writes().entrySet()) {
                var job = scheduled.get(write.getKey());
                String blob = job.pending();
                long size = sizes.get(write.getKey());
                double fileWeight = (double) size + 1;
                double totalWeight = (double) bytes + sizes.size();
                var fileBudget = files.child(fileWeight, totalWeight);
                publication.copies.put(job.key(), copies.child(fileWeight, totalWeight));
                int fileUnits = verify ? 9 : 6;
                var checksum = fileBudget.child(1, fileUnits);
                var sending = fileBudget.child(5, fileUnits);
                var checking = fileBudget.child(verify ? 3 : 0, fileUnits);
                S3Index.Entry entry;
                try (var source = Files.newInputStream(write.getValue())) {
                    entry = new S3Index.Entry(blob, checksum.measuring(() -> digest(source, size, "queue.upload.checksum")));
                }
                checksum.finish();
                staged.put(write.getKey(), entry);
                database.transaction(s -> {
                    S3Index.enqueue(s, location, blob, java.time.Instant.now().plus(S3StagingJournal.RETENTION).toEpochMilli());
                    return null;
                });
                if (outerTransaction) {
                    try {
                        // The main cleanup row rolls back with the work transaction.
                        journalEntries.add(staging.record(location, job));
                    } catch (SQLException failure) {
                        throw new IOException("Could not persist S3 staging recovery information", failure);
                    }
                }
                if (progress != null) progress.stage(WorkUploadProgress.Phase.UPLOADING);
                sending.measuring(() -> {
                    upload(client, target, blob, write.getValue(), size, tracker, publication);
                    return null;
                });
                sending.finish();
                if (verify) {
                    long length = size;
                    try (var response = client.getObject(r -> r.bucket(target.bucket()).key(blob))) {
                        LOG.debug("S3 media read: source=OBJECT_STORE purpose=VERIFY_UPLOAD bytes={}", length);
                        String key = write.getKey();
                        String version = job.key() + "\n" + response.response().eTag();
                        String name = S3ReadCache.name(job.work(), version, entry.sha256(), key.substring(key.lastIndexOf('.') + 1));
                        try (var lease = cache.acquire(name, true)) {
                            var input = lease == null ? response : lease.capture(response, length, entry.sha256());
                            if (response.response().contentLength() != length ||
                                    !entry.sha256().equals(checking.measuring(() -> digest(input, length, "queue.upload.verify"))))
                                throw new IOException("Uploaded S3 object failed SHA-256 verification");
                        }
                        checking.finish();
                    }
                    if (tracker != null) tracker.verified(new WorkStorageReference(location, write.getKey()), entry.sha256());
                }
            }
            if (!changes.writes().isEmpty())
                info("log.publish.staged", publication.id, changes.writes().size(), bytes);
            if (progress != null) progress.stage(WorkUploadProgress.Phase.PUBLISHING);
            publication.stage = "COMMIT";
            // A DB commit can have an uncertain outcome. Never remove a generation on that assumption.
            database.transaction(s -> {
                for (String key : keys) {
                    var nextPath = scheduled.get(key);
                    if (nextPath != null && !nextPath.schedule(s, location, previousPaths.get(key))) {
                        IOException conflict = changes.createOnly().contains(key) ? commit.alreadyExists(key) : new IOException("Concurrent S3 path publication");
                        throw new UncheckedIOException(conflict);
                    }
                    var next = staged.get(key);
                    if (next != null && S3Index.publishable(s, next.generation()) != 1)
                        throw new UncheckedIOException(new IOException("Staged S3 generation expired"));
                    if (!S3Index.replace(s, S3Index.id(location, key), old.get(key), staged.get(key))) {
                        IOException conflict = changes.createOnly().contains(key) ? commit.alreadyExists(key) : new IOException("Concurrent S3 publication");
                        throw new UncheckedIOException(conflict);
                    }
                    var previous = old.get(key);
                    if (previous != null && S3Paths.isGeneration(previous.generation())
                            && (nextPath == null || !previous.generation().equals(nextPath.stagedKey())))
                        S3Index.enqueue(s, location, previous.generation(), 0L);
                }
                commit.commit();
                return null;
            });
            publication.prepared = true;
            if (!outerTransaction) collect(location, target, client, scheduled.values(), publication);
        } catch (IOException | RuntimeException error) {
            String reason = diagnosticReason(error);
            String message = messages.getForLog("log.publish.failed", target.service(), publication.id, publication.attempt,
                    publication.stage, reason);
            if ("PATH_IN_USE".equals(reason) || error instanceof java.util.concurrent.CancellationException) LOG.info(message);
            else LOG.error("{} request={} transportFailure={}", message, publication.request,
                    OutboundTransportFailure.from(error));
            if (error instanceof UncheckedIOException conflict) throw conflict.getCause();
            if (error instanceof SdkException sdk) throw failure(sdk);
            throw error;
        } finally {
            if (progress != null) progress.stage(publication.prepared ? WorkUploadProgress.Phase.SETTLED : WorkUploadProgress.Phase.FAILED);
            else if (steps != null) steps.accept(null);
        }
    }

    private static void reportFiles(String key, int completed, int total) {
        if (DownloadStepProgress.CURRENT.isBound())
            new DownloadStepProgress("storage-s3", key, null, DownloadStepProgress.Unit.COUNT, completed, total).report();
    }

    static DownloadStepProgress uploadStep(WorkUploadProgress progress) {
        String key = switch (progress.phase()) {
            case PREPARING -> "queue.upload.preparing";
            case UPLOADING -> progress.totalBytes() > 0 && progress.sentBytes() == progress.totalBytes()
                    ? "queue.upload.confirming" : "queue.upload.label";
            case PUBLISHING -> "queue.upload.publishing";
            case FAILED -> "queue.upload.failed";
            case SETTLED -> null;
        };
        if (key == null) return null;
        return "queue.upload.label".equals(key)
                ? new DownloadStepProgress("storage-s3", key, null, DownloadStepProgress.Unit.BYTES,
                        progress.sentBytes(), progress.totalBytes())
                : new DownloadStepProgress("storage-s3", key, null, DownloadStepProgress.Unit.COUNT, 0, 0,
                        progress.phase() == WorkUploadProgress.Phase.FAILED);
    }

    private void afterTransaction(URI location, S3Target target, List<S3Paths> jobs, Publication publication,
                                  List<S3StagingJournal.Entry> journalEntries) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED && publication.prepared) {
                    LOG.warn(messages.getForLog("log.publish.transaction", target.service(), publication.id, publication.attempt,
                            status == STATUS_ROLLED_BACK ? "ROLLED_BACK" : "UNKNOWN"));
                }
                // Use a fresh transaction after Spring releases the caller's commit or rollback.
                Thread.startVirtualThread(() -> {
                    settleStaging(journalEntries);
                    if (status == STATUS_UNKNOWN) return;
                    try (var client = clients.open(target)) {
                        boolean accepted = status == STATUS_COMMITTED && publication.prepared;
                        collect(location, target, client, accepted ? jobs : List.of(), accepted ? publication : null);
                    } catch (IOException | RuntimeException failure) {
                        LOG.warn(messages.getForLog("log.path.unavailable", target.service(), publication.id, publication.attempt,
                                diagnosticReason(failure), 1));
                    }
                });
            }
        });
    }

    private void settleStaging(Collection<S3StagingJournal.Entry> entries) {
        for (var entry : entries) {
            try {
                synchronized (staging) {
                    if (!staging.contains(entry.generation())) continue;
                    database.transaction(s -> {
                        S3Index.recoverStaging(s, entry);
                        return null;
                    });
                    staging.forget(entry.generation());
                }
            } catch (SQLException | RuntimeException failure) {
                cleanupFailure("s3", 0, 1, diagnosticReason(failure));
            }
        }
    }

    private void upload(S3Client client, S3Target target, String key, Path source, long size,
                        WorkUploadProgress.Tracker tracker, Publication publication) throws IOException {
        String bucket = target.bucket();
        int partSize = 16 * 1024 * 1024;
        if (size <= partSize) {
            S3UploadTransport.track(tracker, size, () ->
                    client.putObject(r -> r.bucket(bucket).key(key), RequestBody.fromFile(source)));
            return;
        }
        UUID operation = UUID.randomUUID();
        long started = System.nanoTime();
        info("log.upload.start", target.service(), operation, publication.attempt, size, publication.id);
        long transferred = 0;
        int reportedQuarter = 0;
        var parts = new ArrayList<CompletedPart>();
        try (var input = Files.newInputStream(source);
             var upload = multipart.begin(target.location(), client, bucket, key,
                     () -> client.createMultipartUpload(r -> r.bucket(bucket).key(key)).uploadId())) {
            String uploadId = upload.id();
            byte[] buffer = new byte[partSize];
            int count;
            while ((count = input.readNBytes(buffer, 0, partSize)) > 0) {
                int part = parts.size() + 1;
                var body = RequestBody.fromInputStream(new ByteArrayInputStream(buffer, 0, count), count);
                upload.renew();
                var response = S3UploadTransport.track(tracker, count, transferred, size, () ->
                        client.uploadPart(r -> r.bucket(bucket).key(key).uploadId(uploadId).partNumber(part), body));
                parts.add(CompletedPart.builder().partNumber(part).eTag(response.eTag()).build());
                transferred += count;
                int quarter = (int) (4.0 * transferred / size);
                if (transferred < size && (part == 1 || quarter > reportedQuarter)) {
                    info("log.upload.progress", operation, transferred, size);
                    reportedQuarter = quarter;
                }
            }
            upload.renew();
            client.completeMultipartUpload(r -> r.bucket(bucket).key(key).uploadId(uploadId).multipartUpload(m -> m.parts(parts)));
            upload.completed();
        } catch (IOException | RuntimeException failure) {
            LOG.error(messages.getForLog("log.upload.failed", operation, transferred,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), diagnosticReason(failure)));
            throw failure;
        }
        info("log.upload.completed", operation, transferred,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    private void collect(URI location, S3Target target, S3Client client, Collection<S3Paths> scheduled,
                         Publication publication) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) return;
        int removed = 0;
        if (publication != null) finishPaths(location, target, client, scheduled, publication);
        try {
            var backlog = new LinkedHashSet<S3Paths>();
            if (publication == null) backlog.addAll(scheduled);
            backlog.addAll(database.read(s -> S3Paths.due(s, location, System.currentTimeMillis())));
            if (publication != null) backlog.removeAll(scheduled);
            if (!backlog.isEmpty()) finishPaths(location, target, client, backlog, null);
        } catch (RuntimeException failure) {
            long occurrences = recoveryWarnings.record(1);
            if (occurrences > 0)
                LOG.warn(messages.getForLog("log.path.unavailable", target.service(), null, null, diagnosticReason(failure), occurrences));
        }
        try {
            long now = System.currentTimeMillis();
            var expired = database.read(s -> S3Index.due(s, location, now));
            int checked = 0;
            int deferred = 0;
            String firstReason = null;
            if (!expired.isEmpty()) reportFiles("queue.path.cleanup", 0, expired.size());
            for (String blob : expired) {
                long retryAt = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(S3MultipartUploads.INTERVAL_SECONDS);
                try {
                    // A failed or interrupted DELETE stays claimed and goes behind the currently due work.
                    if (database.transaction(s -> S3Index.claim(s, blob, now, retryAt)) != 0) {
                        client.deleteObject(r -> r.bucket(target.bucket()).key(blob));
                        database.transaction(s -> S3Index.forget(s, blob));
                        removed++;
                    }
                } catch (RuntimeException failure) {
                    deferred++;
                    if (firstReason == null) firstReason = diagnosticReason(failure);
                }
                reportFiles("queue.path.cleanup", ++checked, expired.size());
            }
            if (removed > 0) info("log.cleanup.completed", target.service(), removed);
            if (deferred > 0) cleanupFailure(target.service(), removed, deferred, firstReason);
        } catch (RuntimeException failure) {
            cleanupFailure(target.service(), removed, 1, diagnosticReason(failure));
        }
    }

    private void finishPaths(URI location, S3Target target, S3Client client, Collection<S3Paths> jobs, Publication publication) {
        int applied = 0;
        int noLongerPending = 0;
        int deferred = 0;
        S3Paths sample = null;
        String firstReason = null;
        String stepKey = publication == null ? "queue.path.recover" : "queue.upload.publishing";
        if (!jobs.isEmpty()) reportFiles(stepKey, 0, jobs.size());
        for (var job : jobs) {
            try {
                if (sample == null) sample = job;
                long now = System.currentTimeMillis();
                long retryAt = now + TimeUnit.SECONDS.toMillis(S3MultipartUploads.INTERVAL_SECONDS);
                if (publication == null && !database.transaction(s -> job.claimDue(s, now, retryAt))) {
                    noLongerPending++;
                } else {
                    var copy = publication == null ? null : publication.copies.get(job.key());
                    boolean finished = copy == null ? paths.finish(client, target, location, job)
                            : copy.measuring(() -> paths.finish(client, target, location, job));
                    if (copy != null) copy.finish();
                    if (finished) applied++;
                    else noLongerPending++;
                }
            } catch (RuntimeException failure) {
                deferred++;
                long retryAt = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(S3MultipartUploads.INTERVAL_SECONDS);
                try {
                    database.transaction(s -> job.defer(s, retryAt));
                } catch (RuntimeException deferFailure) {
                    cleanupFailure(target.service(), 0, 1, diagnosticReason(deferFailure));
                }
                if (firstReason == null) {
                    firstReason = diagnosticReason(failure);
                    sample = job;
                }
            }
            reportFiles(stepKey, applied + noLongerPending + deferred, jobs.size());
        }
        String phase = publication == null ? "RECOVERY" : "PUBLICATION";
        var operation = publication == null ? null : publication.id;
        var attempt = publication == null ? null : publication.attempt;
        // Correlate a recovery sample across restarts without writing a bucket key or ownership token to logs.
        UUID reference = sample == null ? null : UUID.nameUUIDFromBytes(
                (sample.token() + "/" + sample.pending()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if (deferred > 0) {
            long occurrences = publication == null ? recoveryWarnings.record(deferred) : deferred;
            if (occurrences == 0) return;
            LOG.warn(messages.getForLog("log.path.deferred", target.service(), operation, attempt, phase,
                    applied, noLongerPending, deferred, firstReason, reference,
                    S3Paths.DELETE.equals(sample.pending()) ? "DELETE" : "COPY", occurrences));
        } else {
            info("log.path.completed", target.service(), operation, attempt, phase, applied, noLongerPending, reference);
        }
    }

    private void info(String key, Object... args) {
        if (LOG.isInfoEnabled()) LOG.info(messages.getForLog(key, args));
    }

    static String diagnosticReason(Exception failure) {
        if (failure instanceof UncheckedIOException io) return diagnosticReason(io.getCause());
        if (failure instanceof WorkStorageUnavailableException unavailable) return unavailable.reason().name();
        if (failure instanceof FileAlreadyExistsException) return "PATH_IN_USE";
        if (failure instanceof java.util.concurrent.CancellationException) return "CANCELLED";
        if (failure instanceof SdkException) return reason(failure).name();
        if (failure instanceof IOException && failure.getMessage() != null) {
            switch (failure.getMessage()) {
                case "STORAGE_SOURCE_CHANGED", "STORAGE_REFERENCE_CHANGED", "STORAGE_DELETE_PRECONDITION_FAILED",
                     "STORAGE_DELETE_EVIDENCE_MISSING" -> { return failure.getMessage(); }
                default -> { }
            }
        }
        return failure instanceof IOException ? "IO_ERROR" : "INTERNAL_ERROR";
    }

    private void cleanupFailure(String service, int removed, int deferred, String reason) {
        long failures = cleanupWarnings.record(deferred);
        if (failures > 0) LOG.warn(messages.getForLog("log.cleanup.deferred", service, removed, failures, reason));
    }

    private static final class FailureWarnings {
        private long failures;
        private long lastWarning;
        synchronized long record(int count) {
            long now = System.nanoTime();
            failures += count;
            if (failures == count || now - lastWarning >= TimeUnit.SECONDS.toNanos(30)) {
                lastWarning = now;
                return failures;
            }
            return 0;
        }
    }

    private static Reason reason(Exception failure) {
        if (failure instanceof S3Exception service) {
            if (service.awsErrorDetails() != null && "SlowDown".equals(service.awsErrorDetails().errorCode())) return Reason.THROTTLED;
            return switch (service.statusCode()) {
                case 401, 403 -> Reason.ACCESS_DENIED;
                case 429 -> Reason.THROTTLED;
                default -> Reason.SERVICE_ERROR;
            };
        }
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof java.net.SocketException || cause instanceof java.net.UnknownHostException
                    || cause instanceof java.net.SocketTimeoutException || cause instanceof javax.net.ssl.SSLException) {
                return Reason.NETWORK;
            }
        }
        return Reason.CLIENT_ERROR;
    }

    private static IOException failure(SdkException e) {
        if (e instanceof S3Exception service && service.statusCode() == 412) return new IOException("STORAGE_REFERENCE_CHANGED");
        return new WorkStorageUnavailableException("s3", reason(e), null, OutboundTransportFailure.from(e).isTransient());
    }

    static String digest(InputStream input, long size, String key) throws IOException {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            var digest = new DigestOutputStream(OutputStream.nullOutputStream(), hash);
            input.transferTo(DownloadStepProgress.measureBytes(digest, "storage-s3", key, null, size));
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
