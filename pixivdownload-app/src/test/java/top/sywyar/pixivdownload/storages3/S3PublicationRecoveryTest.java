package top.sywyar.pixivdownload.storages3;

import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectResponse;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageChanges;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageCommit;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference;
import top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures;
import top.sywyar.pixivdownload.core.db.MainDatabase;
import top.sywyar.pixivdownload.core.db.PostgresTestDatabase;
import top.sywyar.pixivdownload.core.db.schema.DatabaseInitializer;
import top.sywyar.pixivdownload.i18n.CatalogLocaleBundlePolicy;
import top.sywyar.pixivdownload.i18n.LocaleCatalog;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.i18n.ResourceBundleMessageResolver;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;
import top.sywyar.pixivdownload.plugin.api.database.DatabasePrivateStorageSettings;
import top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry;
import top.sywyar.pixivdownload.plugin.storage.AppPluginDatabase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class S3PublicationRecoveryTest {
    /** 已登记的待删除标记。 */
    private static final String DELETE_MARKER = "-";
    @TempDir Path directory;
    private final S3Target target = new S3Target("aws", "us-east-1", "fixture-bucket");
    private final S3Client client = mock(S3Client.class);
    private final Clock clock = Clock.fixed(Instant.now(), ZoneOffset.UTC);
    private final AtomicBoolean clientUnavailable = new AtomicBoolean();
    private final AtomicBoolean clientOpenFailed = new AtomicBoolean();
    private final Map<String, HeadObjectResponse> objects = new ConcurrentHashMap<>();
    private HikariDataSource pool;
    private JdbcTemplate sql;
    private DatabaseInitializer initializer;
    private JdbcTemplate privateSql;
    private MainDatabase.OwnerStorage owner;
    private PostgresTestDatabase postgres;
    private String privateSchema;
    private AppPluginDatabase privateDb;
    private MessageResolver messages;

    @BeforeEach void initialize() throws Exception {
        var plugin = new S3StoragePlugin();
        Path dbFile = directory.resolve("library.db");
        var database = DatabaseProviderTestFixtures.sqlite(dbFile);
        if (usePostgres()) {
            postgres = new PostgresTestDatabase();
            pool = postgres.pool();
            database = DatabaseProviderTestFixtures.resolve(postgres.properties(), "unused");
        } else {
            pool = database.openPool(2);
        }
        sql = new JdbcTemplate(pool);
        var registry = DatabaseSchemaRegistry.forBuiltInPlugins();
        plugin.schema().forEach(schema -> registry.register(plugin.id(), schema));
        var appMessages = TestI18nBeans.appMessages();
        initializer = DatabaseProviderTestFixtures.initializer(sql, registry.contributions(), registry.mergedSchema(),
                appMessages, event -> {});
        initializer.initialize();
        owner = DatabaseProviderTestFixtures.main(pool, registry).forOwner(plugin.id(), List.of());
        privateDb = new AppPluginDatabase(plugin.id(), database, pool,
                () -> new DatabasePrivateStorageSettings(plugin.id(), directory.resolve("private"), "fixture", "fixture"));
        if (postgres != null) {
            try (var connection = privateDb.getConnection()) { privateSchema = connection.getSchema(); }
        }
        privateDb.initialize(plugin.privateSchema());
        privateSql = new JdbcTemplate(privateDb);
        messages = ResourceBundleMessageResolver.of(appMessages, S3StoragePlugin.class.getClassLoader(),
                new CatalogLocaleBundlePolicy(LocaleCatalog.defaultCatalog()), "i18n.web.storage-s3");

        when(client.headObject(org.mockito.ArgumentMatchers.<Consumer<HeadObjectRequest.Builder>>any())).thenAnswer(call -> {
            var builder = HeadObjectRequest.builder();
            call.<Consumer<HeadObjectRequest.Builder>>getArgument(0).accept(builder);
            var object = objects.get(builder.build().key());
            if (object == null) throw S3Exception.builder().statusCode(404).build();
            return object;
        });
        when(client.putObject(org.mockito.ArgumentMatchers.<Consumer<PutObjectRequest.Builder>>any(), any(RequestBody.class)))
                .thenAnswer(call -> {
                    var builder = PutObjectRequest.builder();
                    call.<Consumer<PutObjectRequest.Builder>>getArgument(0).accept(builder);
                    var request = builder.build();
                    assertThat(privateSql.queryForObject("SELECT COUNT(*) FROM staged_work_objects WHERE generation=?",
                            Long.class, request.key())).isOne();
                    objects.put(request.key(), HeadObjectResponse.builder().eTag("generation").build());
                    return PutObjectResponse.builder().build();
                });
        when(client.deleteObject(org.mockito.ArgumentMatchers.<Consumer<DeleteObjectRequest.Builder>>any())).thenAnswer(call -> {
            var builder = DeleteObjectRequest.builder();
            call.<Consumer<DeleteObjectRequest.Builder>>getArgument(0).accept(builder);
            objects.remove(builder.build().key());
            return DeleteObjectResponse.builder().build();
        });
    }

    @AfterEach void close() throws Exception {
        if (privateDb != null) privateDb.close();
        if (owner != null) owner.close();
        if (postgres != null) {
            try (var fixture = postgres) {
                if (privateSchema != null) {
                    assertThat(privateSchema).matches("pixiv_owner_[a-f0-9]{32}");
                    sql.execute("DROP SCHEMA " + privateSchema + " CASCADE");
                    sql.execute("DROP ROLE " + privateSchema);
                }
            }
        } else if (pool != null) pool.close();
    }

    boolean usePostgres() { return false; }

    @Test void rollbackQueuesCleanupWhileClientCreationFails() throws Exception {
        try (var storage = storage(clock)) {
            var changes = changes();
            new TransactionTemplate(new DataSourceTransactionManager(pool)).executeWithoutResult(status -> {
                publish(storage, changes);
                clientUnavailable.set(true);
                status.setRollbackOnly();
            });
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                while (!clientOpenFailed.get() || count(sql, "s3_work_object_cleanup") != 1
                        || count(privateSql, "staged_work_objects") != 0) Thread.sleep(10);
            });
            assertThat(count(sql, "s3_work_paths")).isZero();
            assertThat(objects).hasSize(1);
            clientUnavailable.set(false);
            storage.run();
            assertThat(objects).isEmpty();
            assertThat(count(sql, "s3_work_object_cleanup")).isZero();
        }
    }

    @Test void startupRecoversUploadWhenTransactionCallbackNeverRuns() throws Exception {
        try (var storage = storage(clock)) {
            var changes = changes();
            new TransactionTemplate(new DataSourceTransactionManager(pool)).executeWithoutResult(status -> {
                publish(storage, changes);
                // Simulate process loss before Spring can notify the publisher.
                TransactionSynchronizationManager.clearSynchronization();
                TransactionSynchronizationManager.initSynchronization();
                status.setRollbackOnly();
            });
        }
        assertThat(objects).hasSize(1);
        assertThat(count(sql, "s3_work_paths")).isZero();
        assertThat(count(sql, "s3_work_object_cleanup")).isZero();
        assertThat(count(privateSql, "staged_work_objects")).isOne();
        try (var restarted = storage(Clock.offset(clock, S3StagingJournal.RETENTION))) {
            restarted.run();
            assertThat(objects).isEmpty();
            assertThat(count(privateSql, "staged_work_objects")).isZero();
        }
    }

    @Test void unknownCommitOutcomeKeepsGenerationOwnedByCommittedCopy() throws Exception {
        var tx = new TransactionTemplate(new DataSourceTransactionManager(pool) {
            @Override protected void doCommit(DefaultTransactionStatus status) {
                super.doCommit(status);
                throw new TransactionSystemException("commit reply lost");
            }
        });
        try (var storage = storage(clock)) {
            var changes = changes();
            assertThatThrownBy(() -> tx.executeWithoutResult(status -> publish(storage, changes)))
                    .isInstanceOf(TransactionSystemException.class);
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                while (count(privateSql, "staged_work_objects") != 0) Thread.sleep(10);
            });
            assertThat(count(sql, "s3_work_object_cleanup")).isZero();
            String id = S3Index.id(target.location(), "page.jpg");
            var pending = owner.read(s -> S3Paths.find(s, "path_id", id));
            assertThat(objects).containsOnlyKeys(pending.pending());
            var current = owner.read(s -> S3Index.find(s, id));
            assertThat(current.generation()).isEqualTo(pending.pending());

            objects.put(pending.key(), ownedObject(pending));
            storage.run();
            assertThat(objects).containsOnlyKeys(pending.key());
            S3Index.Entry finished = owner.read(s -> S3Index.find(s, id));
            assertThat(finished.generation()).isEqualTo(pending.key());
        }
    }

    @Test void restoredFirstCopyDoesNotReplaceANewerObjectWithTheSameOwner() throws Exception {
        // The archived database has initial publication evidence, but the bucket has since advanced.
        var pending = owner.transaction(s -> schedule(s, "page.jpg", S3WorkStorageTest.STAGED_OBJECT_PREFIX + UUID.randomUUID()));
        var newer = HeadObjectResponse.builder().eTag("newer").metadata(
                Map.of("pixivdownload-owner", pending.token(), "pixivdownload-revision", S3WorkStorageTest.STAGED_OBJECT_PREFIX + UUID.randomUUID())).build();
        objects.put(pending.key(), newer);
        objects.put(pending.pending(), HeadObjectResponse.builder().contentLength(4L).eTag("stage").build());
        try (var restarted = storage(clock)) {
            restarted.run();
            assertThat(objects).containsEntry(pending.key(), newer).containsKey(pending.pending());
            assertThat(owner.<S3Paths>read(s -> S3Paths.find(s, "path_id", pending.id())).pending())
                    .isEqualTo(pending.pending());
            verify(client, never()).copyObject(org.mockito.ArgumentMatchers.any(
                    software.amazon.awssdk.services.s3.model.CopyObjectRequest.class));
            assertThat(sql.queryForObject("SELECT retry_at FROM s3_work_paths WHERE path_id=?", Long.class, pending.id())).isPositive();
        }
    }

    @Test void recoveryReachesCopyAndDeleteBeyondRepeatedFailures() throws Exception {
        var calls = new HashMap<String, Integer>();
        doAnswer(call -> {
            var builder = HeadObjectRequest.builder();
            call.<Consumer<HeadObjectRequest.Builder>>getArgument(0).accept(builder);
            String key = builder.build().key();
            if (key.startsWith("denied-copy-")) {
                calls.merge(key, 1, Integer::sum);
                throw S3Exception.builder().statusCode(403).build();
            }
            return objects.get(key);
        }).when(client).headObject(org.mockito.ArgumentMatchers.<Consumer<HeadObjectRequest.Builder>>any());
        doAnswer(call -> {
            var builder = DeleteObjectRequest.builder();
            call.<Consumer<DeleteObjectRequest.Builder>>getArgument(0).accept(builder);
            String key = builder.build().key();
            if (key.startsWith("denied-delete-")) {
                calls.merge(key, 1, Integer::sum);
                throw S3Exception.builder().statusCode(403).build();
            }
            objects.remove(key);
            return DeleteObjectResponse.builder().build();
        }).when(client).deleteObject(org.mockito.ArgumentMatchers.<Consumer<DeleteObjectRequest.Builder>>any());
        owner.transaction(s -> {
            for (int i = 0; i < 20; i++) {
                schedule(s, "denied-copy-%02d.jpg".formatted(i), S3WorkStorageTest.STAGED_OBJECT_PREFIX + UUID.randomUUID());
                var deletion = schedule(s, "denied-delete-%02d.jpg".formatted(i), DELETE_MARKER);
                objects.put(deletion.key(), ownedObject(deletion));
            }
            objects.put("ok-copy.jpg", ownedObject(schedule(s, "ok-copy.jpg", S3WorkStorageTest.STAGED_OBJECT_PREFIX + UUID.randomUUID())));
            objects.put("ok-delete.jpg", ownedObject(schedule(s, "ok-delete.jpg", DELETE_MARKER)));
            return null;
        });

        assertThat(sql.queryForObject("SELECT COUNT(*) FROM s3_work_paths WHERE retry_at=0", Long.class)).isEqualTo(42L);
        try (var storage = storage(clock)) {
            storage.run();
            assertThat(calls).hasSize(32);
            assertThat(objects).containsKeys("ok-copy.jpg", "ok-delete.jpg");
            // The first page is due again when the bucket cursor wraps.
            assertThat(sql.update("UPDATE s3_work_paths SET retry_at=1 WHERE retry_at>0")).isEqualTo(32);
            storage.run();
            storage.run();
            assertThat(calls).hasSize(40);
            assertThat(calls.values()).allMatch(count -> count == 1 || count == 2);
            assertThat(objects).hasSize(21).containsKey("ok-copy.jpg").doesNotContainKey("ok-delete.jpg");
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM s3_work_paths WHERE pending<>''", Long.class)).isEqualTo(40L);
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM s3_work_paths WHERE retry_at>0 AND pending<>''", Long.class)).isEqualTo(40L);
        }
    }

    @Test void archiveDeletionRetainsVerifiedVersionAcrossRestartAndPreservesUnexpectedObjects() throws Exception {
        var denyDelete = new AtomicBoolean(true);
        var deleted = new java.util.ArrayList<String>();
        doAnswer(call -> {
            var builder = DeleteObjectRequest.builder();
            call.<Consumer<DeleteObjectRequest.Builder>>getArgument(0).accept(builder);
            var request = builder.build();
            if (denyDelete.get()) throw S3Exception.builder().statusCode(403).build();
            assertThat(request.ifMatch()).isEqualTo(objects.get(request.key()).eTag());
            deleted.add(request.key());
            objects.remove(request.key());
            return DeleteObjectResponse.builder().build();
        }).when(client).deleteObject(org.mockito.ArgumentMatchers.<Consumer<DeleteObjectRequest.Builder>>any());
        byte[] archived = "archived bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(archived));
        mockObjectReads(archived);
        var jobKeys = Set.of("changed.jpg", "unchanged.jpg");
        owner.transaction(s -> {
            for (String key : jobKeys) {
                String id = S3Index.id(target.location(), key);
                var job = new S3Paths(id, id, UUID.randomUUID().toString(), "", "", "", "", "", false);
                assertThat(job.schedule(s, target.location(), null)).isTrue();
                assertThat(S3Index.replace(s, id, null, new S3Index.Entry(key, hash))).isTrue();
                objects.put(key, ownedObject(job));
            }
            return null;
        });
        var committed = new AtomicBoolean();
        try (var storage = storage(clock)) {
            var replacement = Files.writeString(directory.resolve("replacement"), "replacement");
            var overwrite = new WorkStorageChanges(Map.of("unchanged.jpg", replacement), Set.of(), Set.of(),
                    Map.of("unchanged.jpg", "0".repeat(64)));
            assertThatThrownBy(() -> WorkStorageCommit.publish(storage, target.location(), overwrite, () -> committed.set(true)))
                    .hasMessage("STORAGE_SOURCE_CHANGED");
            assertThat(committed).isFalse();
            assertThat(count(sql, "s3_work_objects")).isEqualTo(2);

            WorkStorageCommit.publish(storage, target.location(),
                    new WorkStorageChanges(Map.of(), jobKeys, Set.of(), Map.of("changed.jpg", hash, "unchanged.jpg", hash)),
                    () -> committed.set(true));
            assertThat(committed).isTrue();
            assertThat(count(sql, "s3_work_objects")).isZero();
            assertThat(count(sql, "s3_work_paths")).isEqualTo(2);
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM s3_work_paths WHERE host_retry=0 AND source_digest=?",
                    Long.class, hash)).isEqualTo(2L);
            assertThat(objects).containsOnlyKeys("changed.jpg", "unchanged.jpg");
        }
        objects.computeIfPresent("changed.jpg", (key, object) -> object.toBuilder().eTag("replacement").build());
        owner.transaction(s -> {
            String id = S3Index.id(target.location(), "appeared.jpg");
            // 普通删除排队时对象不存在，恢复时出现的对象没有经过版本核验。
            var absent = new S3Paths(id, id, UUID.randomUUID().toString(), DELETE_MARKER, "", "", "", "", false);
            assertThat(absent.schedule(s, target.location(), null)).isTrue();
            objects.put(absent.key(), ownedObject(absent));
            return null;
        });
        sql.execute("UPDATE s3_work_paths SET retry_at=0");
        denyDelete.set(false);
        try (var restarted = storage(clock)) {
            restarted.run();
            assertThat(deleted).containsExactly("unchanged.jpg");
            assertThat(objects).containsOnlyKeys("changed.jpg", "appeared.jpg");
            assertThat(objects.get("changed.jpg").eTag()).isEqualTo("replacement");
            assertThat(count(sql, "s3_work_paths")).isEqualTo(2);

            objects.remove("appeared.jpg");
            sql.execute("UPDATE s3_work_paths SET retry_at=0");
            restarted.run();
            restarted.run();
            assertThat(deleted).containsExactly("unchanged.jpg");
            assertThat(count(sql, "s3_work_paths")).isOne();
        }
    }

    @Test void retiredStageCannotBePublishedByAStaleCopyAfterDeleteResponseIsLost() throws Exception {
        byte[] contents = "retired stage".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(contents));
        String key = "retiring.jpg";
        String id = S3Index.id(target.location(), key);
        String generation = S3WorkStorageTest.STAGED_OBJECT_PREFIX + UUID.randomUUID();
        var job = new S3Paths(id, id, UUID.randomUUID().toString(), generation, "", "", "", "", false);
        owner.transaction(s -> {
            assertThat(job.schedule(s, target.location(), null)).isTrue();
            assertThat(S3Index.replace(s, id, null, new S3Index.Entry(generation, hash))).isTrue();
            return null;
        });
        var journal = new S3StagingJournal(privateDb, clock);
        journal.record(target.location(), job);
        objects.put(generation, HeadObjectResponse.builder().eTag("stage").contentLength((long) contents.length).build());
        mockObjectReads(contents);

        var preparing = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        doAnswer(call -> {
            var builder = HeadObjectRequest.builder();
            call.<Consumer<HeadObjectRequest.Builder>>getArgument(0).accept(builder);
            String requested = builder.build().key();
            var current = objects.get(requested);
            if (current == null) throw S3Exception.builder().statusCode(404).build();
            if (Thread.currentThread().getName().equals("stale-s3-copy") && requested.equals(generation)) {
                preparing.countDown();
                assertThat(resume.await(5, TimeUnit.SECONDS)).isTrue();
            }
            return current;
        }).when(client).headObject(org.mockito.ArgumentMatchers.<Consumer<HeadObjectRequest.Builder>>any());
        doAnswer(call -> {
            var builder = DeleteObjectRequest.builder();
            call.<Consumer<DeleteObjectRequest.Builder>>getArgument(0).accept(builder);
            assertThat(builder.build().ifMatch()).isEqualTo("stage");
            assertThat(objects.remove(generation)).isNotNull();
            throw S3Exception.builder().statusCode(503).build();
        }).when(client).deleteObject(org.mockito.ArgumentMatchers.<Consumer<DeleteObjectRequest.Builder>>any());
        var publisher = new S3PathPublisher(owner, new S3MultipartUploads(privateDb, clock), journal);
        var staleCopy = new FutureTask<>(() -> publisher.finish(client, target, target.location(), job));
        Thread.ofVirtual().name("stale-s3-copy").start(staleCopy);
        try (var storage = storage(clock)) {
            assertThat(preparing.await(5, TimeUnit.SECONDS)).isTrue();
            var source = new WorkStorageReference(target.location(), key);
            assertThatThrownBy(() -> storage.removeVerified(source, hash)).isInstanceOf(IOException.class);
            assertThat(count(sql, "s3_work_objects")).isZero();
            assertThat(owner.<S3Paths>read(s -> S3Paths.find(s, "work_id", id)).deleting()).isTrue();
            assertThat(count(privateSql, "staged_work_objects")).isZero();
        } finally {
            resume.countDown();
        }
        assertThat(staleCopy.get(5, TimeUnit.SECONDS)).isFalse();
        verify(client, never()).copyObject(any(CopyObjectRequest.class));
        try (var restarted = storage(clock)) {
            restarted.run();
            assertThat(count(sql, "s3_work_paths")).isOne();
            restarted.removeVerified(new WorkStorageReference(target.location(), key), hash);
            assertThat(count(sql, "s3_work_paths")).isZero();
            assertThat(count(sql, "s3_work_object_cleanup")).isZero();
            assertThat(objects).isEmpty();
        }
    }

    @Test void restartLeavesCommittedRetirementForTheHostBeforeTheFirstDelete() throws Exception {
        byte[] bytes = "committed retirement".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        var source = new WorkStorageReference(target.location(), "retiring.jpg");
        String generation = S3WorkStorageTest.STAGED_OBJECT_PREFIX + UUID.randomUUID();
        String id = S3Index.id(target.location(), source.key());
        var job = new S3Paths(id, id, UUID.randomUUID().toString(), generation, "", "", "", "", false);
        owner.transaction(s -> {
            assertThat(job.schedule(s, target.location(), null)).isTrue();
            assertThat(S3Index.replace(s, id, null, new S3Index.Entry(generation, hash))).isTrue();
            return null;
        });
        var journal = new S3StagingJournal(privateDb, clock);
        journal.record(target.location(), job);
        objects.put(generation, HeadObjectResponse.builder().eTag("stage").contentLength((long) bytes.length).build());
        mockObjectReads(bytes);
        var interrupted = org.mockito.Mockito.spy(journal);
        org.mockito.Mockito.doThrow(new AssertionError("process exit before first DELETE")).when(interrupted).forget(generation);
        try (var storage = storage(clock, interrupted)) {
            assertThatThrownBy(() -> storage.removeVerified(source, hash)).hasMessage("process exit before first DELETE");
            assertThat(owner.<S3Paths>read(s -> S3Paths.find(s, "path_id", job.id())).hostRetry()).isTrue();
            assertThat(count(sql, "s3_work_objects")).isZero();
        }
        var afterLease = Clock.offset(clock, S3StagingJournal.RETENTION.plusSeconds(1));
        try (var restarted = storage(afterLease)) {
            clientUnavailable.set(true);
            restarted.run();
            restarted.run();
            assertThat(clientOpenFailed).isFalse();
            clientUnavailable.set(false);
            assertThat(count(privateSql, "staged_work_objects")).isZero();
            assertThat(count(sql, "s3_work_paths")).isOne();
            assertThat(objects).containsKey(generation);
            verify(client, never()).deleteObject(org.mockito.ArgumentMatchers.<Consumer<DeleteObjectRequest.Builder>>any());
            restarted.removeVerified(source, hash);
            assertThat(objects).isEmpty();
            assertThat(count(sql, "s3_work_paths")).isZero();
        }
    }

    private void mockObjectReads(byte[] contents) {
        when(client.getObject(org.mockito.ArgumentMatchers.<Consumer<GetObjectRequest.Builder>>any())).thenAnswer(call -> {
            var builder = GetObjectRequest.builder();
            call.<Consumer<GetObjectRequest.Builder>>getArgument(0).accept(builder);
            var object = objects.get(builder.build().key());
            if (object == null) throw S3Exception.builder().statusCode(404).build();
            var response = GetObjectResponse.builder().eTag(object.eTag()).metadata(object.metadata())
                    .contentLength((long) contents.length).build();
            return new ResponseInputStream<>(response, new java.io.ByteArrayInputStream(contents));
        });
    }

    private S3Paths schedule(top.sywyar.pixivdownload.plugin.api.storage.relational.DatabaseSession s, String key, String pending)
            throws java.sql.SQLException {
        var id = S3Index.id(target.location(), key);
        var job = new S3Paths(id, id, UUID.randomUUID().toString(), pending, "", "", "", "", false);
        if (job.deleting()) job = job.deletion("named\n", "", "", "", false);
        assertThat(job.schedule(s, target.location(), null)).isTrue();
        if (!pending.equals(DELETE_MARKER))
            assertThat(S3Index.replace(s, id, null, new S3Index.Entry(pending, "a".repeat(64)))).isTrue();
        return job;
    }

    private static HeadObjectResponse ownedObject(S3Paths job) {
        return HeadObjectResponse.builder().eTag("named").metadata(
                Map.of("pixivdownload-owner", job.token(), "pixivdownload-revision", job.pending())).build();
    }

    private S3Storage storage(Clock journalClock) {
        return storage(journalClock, new S3StagingJournal(privateDb, journalClock));
    }

    private S3Storage storage(Clock journalClock, S3StagingJournal journal) {
        return new S3Storage(() -> target, ignored -> {
            if (clientUnavailable.get()) {
                clientOpenFailed.set(true);
                throw new IOException("client unavailable");
            }
            return client;
        }, owner, messages, new S3MultipartUploads(privateDb, journalClock),
                journal, directory.resolve("cache"), 30, () -> false);
    }

    private WorkStorageChanges changes() throws IOException {
        var file = Files.writeString(directory.resolve("page-source"), "page");
        return new WorkStorageChanges(Map.of("page.jpg", file), Set.of(), Set.of(), Map.of());
    }

    private void publish(S3Storage storage, WorkStorageChanges changes) {
        try {
            WorkStorageCommit.publish(storage, target.location(), changes, () -> {});
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static long count(JdbcTemplate sql, String table) {
        return sql.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
    }
}

@org.junit.jupiter.api.Tag("postgres")
@EnabledIfEnvironmentVariable(named = "PIXIV_TEST_POSTGRES_URL", matches = ".+")
class S3PostgresPublicationRecoveryTest extends S3PublicationRecoveryTest {
    @Override boolean usePostgres() { return true; }
}
