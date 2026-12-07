package top.sywyar.pixivdownload.storages3;

import java.io.IOException;
import java.net.URI;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import top.sywyar.pixivdownload.plugin.api.schema.ColumnSpec;
import top.sywyar.pixivdownload.plugin.api.schema.IndexOrigin;
import top.sywyar.pixivdownload.plugin.api.schema.IndexSpec;
import top.sywyar.pixivdownload.plugin.api.schema.TableSpec;
import top.sywyar.pixivdownload.plugin.api.storage.PluginDatabase;
import top.sywyar.pixivdownload.plugin.api.storage.relational.DatabaseSession;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Expression;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Query;
import top.sywyar.pixivdownload.plugin.api.task.PluginRuntimeTaskRegistrar;

import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.Operator.*;

/** Persists the upload ID outside the work transaction before any parts can be written. */
final class S3MultipartUploads implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(S3MultipartUploads.class);
    private static final String TABLE = "multipart_uploads";
    private static final Duration LEASE = Duration.ofMinutes(1);
    private static final long INTERVAL_SECONDS = 15;
    private static final int RECOVERY_BATCH = 32;
    private final PluginDatabase database;
    private final Clock clock;
    private final String owner = UUID.randomUUID().toString();
    private final Set<String> active = ConcurrentHashMap.newKeySet();
    private ScheduledThreadPoolExecutor executor;

    S3MultipartUploads(PluginDatabase database, Clock clock) {
        this.database = database;
        this.clock = clock;
    }

    static TableSpec schema() {
        return new TableSpec(TABLE, List.of(new ColumnSpec("attempt_id", "TEXT", true, null, 1),
                new ColumnSpec("location_uri", "TEXT", true, null, 0),
                new ColumnSpec("object_key", "TEXT", true, null, 0),
                new ColumnSpec("upload_id", "TEXT", true, null, 0),
                new ColumnSpec("owner", "TEXT", true, null, 0),
                new ColumnSpec("due_at", "INTEGER", true, null, 0)),
                List.of(new IndexSpec("idx_multipart_uploads_due", IndexOrigin.CREATE_INDEX, false, List.of("due_at"))));
    }

    void start(PluginRuntimeTaskRegistrar tasks, S3Storage.Clients clients, Runnable maintenance) {
        // A slow endpoint must not block the heartbeat of unrelated transfers.
        executor = new ScheduledThreadPoolExecutor(2, task -> {
            Thread thread = new Thread(task, "s3-multipart-recovery");
            thread.setDaemon(true);
            return thread;
        });
        try {
            schedule(tasks, this::heartbeat, INTERVAL_SECONDS);
            schedule(tasks, () -> {
                recover(clients);
                if (maintenance != null) maintenance.run();
            }, 0);
        } catch (RuntimeException failure) {
            close();
            throw failure;
        }
    }

    private void schedule(PluginRuntimeTaskRegistrar tasks, Runnable action, long initialDelay) {
        var task = tasks.registerPeriodic(action);
        try {
            task.bindCancellation(executor.scheduleWithFixedDelay(task, initialDelay, INTERVAL_SECONDS, TimeUnit.SECONDS));
        } catch (RuntimeException failure) {
            task.discardUnsubmitted();
            throw failure;
        }
    }

    @Override public void close() {
        if (executor != null) executor.shutdownNow();
    }

    Session begin(URI location, S3Client client, String bucket, String key, Supplier<String> initialize) throws IOException {
        var session = new Session(client, bucket, key);
        active.add(session.attempt);
        try {
            database.transaction(s -> {
                s.insert(TABLE, Map.of("attempt_id", session.attempt, "location_uri", location.toASCIIString(),
                        "object_key", key, "upload_id", "", "owner", owner, "due_at", deadline()), DatabaseSession.Conflict.error());
                return null;
            });
            session.uploadId = initialize.get();
            if (session.uploadId == null || session.uploadId.isBlank()) throw new IOException("Missing multipart upload ID");
            if (database.transaction(s -> s.update(TABLE,
                    Map.of("upload_id", value(session.uploadId), "due_at", value(deadline())), owned(session.attempt, owner))) != 1)
                throw new IOException("Multipart upload lease lost");
            return session;
        } catch (SQLException failure) {
            session.close();
            throw new IOException("Could not persist multipart upload recovery information", failure);
        } catch (IOException | RuntimeException failure) {
            session.close();
            throw failure;
        }
    }

    final class Session implements AutoCloseable {
        private final String attempt = UUID.randomUUID().toString();
        private final S3Client client;
        private final String bucket;
        private final String key;
        private String uploadId;
        private boolean completed;

        private Session(S3Client client, String bucket, String key) {
            this.client = client;
            this.bucket = bucket;
            this.key = key;
        }

        String id() { return uploadId; }

        void renew() throws IOException {
            try {
                if (database.transaction(s -> s.update(TABLE, Map.of("due_at", value(deadline())), owned(attempt, owner))) != 1)
                    throw new IOException("Multipart upload lease lost");
            } catch (SQLException failure) {
                throw new IOException("Could not renew multipart upload lease", failure);
            }
        }

        void completed() { completed = true; }

        @Override public void close() {
            try {
                if (!completed && (uploadId == null || uploadId.isBlank())) return;
                if (!completed) abort(client, bucket, key, uploadId);
                database.transaction(s -> s.delete(TABLE, owned(attempt, owner)));
            } catch (SQLException | RuntimeException failure) {
                LOG.warn("S3_MULTIPART_CLEANUP_DEFERRED attempt={} reason={}", attempt, S3Storage.diagnosticReason(failure));
            } finally {
                active.remove(attempt);
            }
        }
    }

    private long deadline() { return clock.millis() + LEASE.toMillis(); }

    private void heartbeat() {
        if (active.isEmpty()) return;
        try {
            database.transaction(s -> {
                long until = deadline();
                for (String id : active) s.update(TABLE, Map.of("due_at", value(until)), owned(id, owner));
                return null;
            });
        } catch (SQLException | RuntimeException failure) {
            LOG.warn("S3_MULTIPART_HEARTBEAT_FAILED active={}", active.size());
        }
    }

    void recover(S3Storage.Clients clients) {
        int recovered = 0;
        int failed = 0;
        int unidentified = 0;
        String lastReason = null;
        try {
            var due = database.read(s -> s.query(new Query(TABLE, Map.of(
                    "id", column(TABLE, "attempt_id"), "location", column(TABLE, "location_uri"),
                    "key", column(TABLE, "object_key"), "upload", column(TABLE, "upload_id"),
                    "owner", column(TABLE, "owner")), dueAt(clock.millis()), List.of(),
                    List.of(new Query.Order(column(TABLE, "due_at"), false, false)), RECOVERY_BATCH, 0)));
            for (var row : due) {
                if (Thread.currentThread().isInterrupted()) break;
                String id = (String) row.get("id");
                if (active.contains(id)) continue;
                try {
                    String recoveryOwner = owner + "/recovery";
                    if (database.transaction(s -> s.update(TABLE, Map.of("owner", value(recoveryOwner), "due_at", value(deadline())),
                            call(AND, owned(id, (String) row.get("owner")), dueAt(clock.millis())))) != 1) continue;
                    String key = (String) row.get("key");
                    String upload = (String) row.get("upload");
                    if (upload.isEmpty() && !S3Paths.isGeneration(key)) {
                        // A shared destination key does not establish ownership of an unknown upload ID.
                        unidentified++;
                    } else {
                        S3Target target = S3Target.resolve(URI.create((String) row.get("location")));
                        try (var client = clients.open(target)) {
                            if (upload.isEmpty()) {
                                if (!abortUnidentified(client, target.bucket(), key)) continue;
                            } else abort(client, target.bucket(), key, upload);
                        }
                    }
                    database.transaction(s -> s.delete(TABLE, owned(id, recoveryOwner)));
                    recovered++;
                } catch (IOException | SQLException | RuntimeException failure) {
                    failed++;
                    lastReason = S3Storage.diagnosticReason(failure);
                }
            }
        } catch (SQLException | RuntimeException failure) {
            failed++;
            lastReason = S3Storage.diagnosticReason(failure);
        }
        if (recovered != 0) LOG.info("S3_MULTIPART_RECOVERY_COMPLETED settled={} unidentified={}", recovered, unidentified);
        if (failed != 0) LOG.warn("S3_MULTIPART_RECOVERY_DEFERRED failures={} reason={}", failed, lastReason);
    }

    private static boolean abortUnidentified(S3Client client, String bucket, String key) {
        var page = client.listMultipartUploads(r -> r.bucket(bucket).prefix(key).maxUploads(RECOVERY_BATCH));
        for (var upload : page.uploads()) {
            if (key.equals(upload.key())) abort(client, bucket, key, upload.uploadId());
        }
        // Exact key sorts ahead of longer keys with the same prefix. An all-exact page can be drained next time.
        return !Boolean.TRUE.equals(page.isTruncated()) || page.uploads().stream().anyMatch(upload -> !key.equals(upload.key()));
    }

    private static void abort(S3Client client, String bucket, String key, String upload) {
        try {
            client.abortMultipartUpload(r -> r.bucket(bucket).key(key).uploadId(upload));
        } catch (S3Exception failure) {
            if (failure.awsErrorDetails() == null || !"NoSuchUpload".equals(failure.awsErrorDetails().errorCode())) throw failure;
        }
    }

    private static Expression owned(String attempt, String expectedOwner) {
        return call(AND, call(EQUAL, column(TABLE, "attempt_id"), value(attempt)),
                call(EQUAL, column(TABLE, "owner"), value(expectedOwner)));
    }

    private static Expression dueAt(long instant) {
        return call(LESS_EQUAL, column(TABLE, "due_at"), value(instant));
    }
}
