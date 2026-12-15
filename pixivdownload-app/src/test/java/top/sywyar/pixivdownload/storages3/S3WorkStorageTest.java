package top.sywyar.pixivdownload.storages3;

import top.sywyar.pixivdownload.core.download.DownloadStepProgress;

import top.sywyar.pixivdownload.core.asset.storage.WorkUploadProgress;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.i18n.ResourceBundleMessageResolver;
import top.sywyar.pixivdownload.plugin.api.storage.PluginMainDatabase;
import top.sywyar.pixivdownload.i18n.LocaleCatalog;
import top.sywyar.pixivdownload.i18n.CatalogLocaleBundlePolicy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import java.util.function.Consumer;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest;
import software.amazon.awssdk.services.s3.model.ListMultipartUploadsResponse;
import software.amazon.awssdk.services.s3.model.MultipartUpload;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;
import org.junit.jupiter.api.parallel.ResourceLock;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.artwork.download.PartialArtwork;
import top.sywyar.pixivdownload.core.asset.ArtworkMediaManifest;
import top.sywyar.pixivdownload.core.asset.DownloadDirectories;
import top.sywyar.pixivdownload.core.asset.ExternalWorkFiles;
import top.sywyar.pixivdownload.core.asset.FileOperationTestSupport;
import top.sywyar.pixivdownload.core.asset.StagedFileDeletion;
import top.sywyar.pixivdownload.core.asset.artwork.ArtworkFileLocator;
import top.sywyar.pixivdownload.core.asset.artwork.ArtworkMediaStoreImpl;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.core.db.PixivMapper;
import top.sywyar.pixivdownload.core.download.ArtworkFileService;
import top.sywyar.pixivdownload.core.download.LocalWorkAssetService;
import top.sywyar.pixivdownload.core.metadata.novel.NovelMetadataRepository;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityOwner;
import top.sywyar.pixivdownload.storagefilesystem.FileSystemStorage;
import top.sywyar.pixivdownload.core.asset.artwork.ArtworkMediaDecoder;
import top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.beans.BeanUtils;
import top.sywyar.pixivdownload.plugin.lifecycle.PluginCapabilityContributionRegistrar;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.WorkStorageCapabilityAdapter;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityInvocationRegistry;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityPublication;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.core.asset.storage.*;
import top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures;
import top.sywyar.pixivdownload.core.db.pathprefix.*;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;
import top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry;
import top.sywyar.pixivdownload.plugin.api.database.DatabasePrivateStorageSettings;
import top.sywyar.pixivdownload.plugin.storage.AppPluginDatabase;
import static org.assertj.core.api.Assertions.*;

@ResourceLock("runtime-paths")
class S3WorkStorageTest {
    /** 已持久化的暂存对象键格式，用来构造恢复场景。 */
    static final String STAGED_OBJECT_PREFIX = "pixivdownloader/objects/";

    private static void runStartupTasks(S3MultipartUploads uploads, S3Storage.Clients clients, Path cache) throws IOException {
        var tasks = Mockito.mock(top.sywyar.pixivdownload.plugin.api.task.PluginRuntimeTaskRegistrar.class);
        var actions = new ArrayList<Runnable>();
        Mockito.when(tasks.registerPeriodic(ArgumentMatchers.any())).thenAnswer(call -> {
            actions.add(call.getArgument(0, Runnable.class));
            return Mockito.mock(top.sywyar.pixivdownload.plugin.api.task.PluginRuntimeTask.class);
        });
        try (var storage = new S3Storage(() -> null, clients, Mockito.mock(PluginMainDatabase.class),
                Mockito.mock(MessageResolver.class), uploads, Mockito.mock(S3StagingJournal.class), cache, 0, () -> false)) {
            storage.startRecovery(tasks);
            actions.forEach(Runnable::run);
        }
    }

    @Test
    void garbageRecoveryMovesRepeatedFailuresBehindLaterObjects(@TempDir Path dir) throws Exception {
        var plugin = new S3StoragePlugin();
        var target = new S3Target("oss", "cn-hangzhou", "fixture-bucket");
        var location = target.location();
        var client = Mockito.mock(S3Client.class);
        var attempts = new LinkedHashMap<String, Integer>();
        String early = STAGED_OBJECT_PREFIX + "early-ok";
        String late = STAGED_OBJECT_PREFIX + "late-ok";
        Mockito.when(client.deleteObject(ArgumentMatchers.<Consumer<software.amazon.awssdk.services.s3.model.DeleteObjectRequest.Builder>>any()))
                .thenAnswer(call -> {
                    var builder = software.amazon.awssdk.services.s3.model.DeleteObjectRequest.builder();
                    call.<Consumer<software.amazon.awssdk.services.s3.model.DeleteObjectRequest.Builder>>getArgument(0).accept(builder);
                    String key = builder.build().key();
                    attempts.merge(key, 1, Integer::sum);
                    if (!key.equals(early) && !key.equals(late)) {
                        throw software.amazon.awssdk.services.s3.model.S3Exception.builder().statusCode(403)
                                .message("private provider response").build();
                    }
                    return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder().build();
                });
        try (var pool = DatabaseProviderTestFixtures.openPool(dir.resolve("library.db"), 2)) {
            var registry = DatabaseSchemaRegistry.forBuiltInPlugins();
            plugin.schema().forEach(schema -> registry.register(plugin.id(), schema));
            var main = DatabaseProviderTestFixtures.main(pool, registry);
            var messages = TestI18nBeans.appMessages();
            DatabaseProviderTestFixtures.initializer(new JdbcTemplate(pool), registry.contributions(),
                    registry.mergedSchema(), messages, event -> {}).initialize();
            try (var ownerDb = main.forOwner(plugin.id(), List.of())) {
                ownerDb.transaction(session -> {
                    for (int i = 0; i < 40; i++)
                        S3Index.enqueue(session, location, STAGED_OBJECT_PREFIX + "denied-" + i, 10L + i);
                    S3Index.enqueue(session, location, early, 11L);
                    S3Index.enqueue(session, location, late, 100L);
                    return null;
                });
                var storageMessages = ResourceBundleMessageResolver.of(messages, S3StoragePlugin.class.getClassLoader(),
                        new CatalogLocaleBundlePolicy(LocaleCatalog.defaultCatalog()), "i18n.web.storage-s3");
                try (var engine = new S3Storage(() -> target, ignored -> client, ownerDb, storageMessages,
                        Mockito.mock(S3MultipartUploads.class), Mockito.mock(S3StagingJournal.class), dir.resolve("cache"), 30, () -> false)) {
                    engine.run();
                    assertThat(attempts).containsEntry(early, 1).doesNotContainKey(late).hasSize(32);
                    engine.run(); // Wrap the bucket cursor.
                    engine.run();
                    assertThat(attempts).containsEntry(late, 1).hasSize(42);
                    assertThat(attempts.values()).allMatch(count -> count == 1);
                    long retryAt = System.currentTimeMillis() + Duration.ofMinutes(1).toMillis();
                    List<String> retryable = ownerDb.read(session -> S3Index.due(session, location, retryAt));
                    assertThat(retryable).hasSize(32).allMatch(blob -> blob.startsWith(STAGED_OBJECT_PREFIX + "denied-"));
                    int publishable = ownerDb.transaction(session -> S3Index.publishable(session, retryable.getFirst()));
                    assertThat(publishable).isZero();
                    assertThat(new JdbcTemplate(pool).queryForObject("SELECT COUNT(*) FROM s3_work_object_cleanup", Long.class))
                            .isEqualTo(40L);
                }
            }
        }
    }

    @Test
    void multipartRecoveryUsesOnlyPersistedOwnedUploadIds(@TempDir Path dir) throws Exception {
        var plugin = new S3StoragePlugin();
        var location = new S3Target("oss", "cn-hangzhou", "fixture-bucket").location();
        var client = Mockito.mock(S3Client.class);
        var oldClock = Clock.fixed(java.time.Instant.now(), java.time.ZoneOffset.UTC);
        var newClock = Clock.offset(oldClock, Duration.ofMinutes(2));
        try (var main = DatabaseProviderTestFixtures.openPool(dir.resolve("library.db"), 1);
             var db = new AppPluginDatabase(plugin.id(), DatabaseProviderTestFixtures.sqlite(dir.resolve("library.db")),
                     main, () -> new DatabasePrivateStorageSettings(plugin.id(), dir.resolve("private"), "fixture", "fixture"))) {
            db.initialize(plugin.privateSchema());
            var beforeCrash = new S3MultipartUploads(db, oldClock);
            var afterRestart = new S3MultipartUploads(db, newClock);
            String orphan = STAGED_OBJECT_PREFIX + UUID.randomUUID();
            String ambiguous = STAGED_OBJECT_PREFIX + UUID.randomUUID();
            beforeCrash.begin(location, client, "fixture-bucket", orphan, () -> "stored-id");
            assertThatThrownBy(() -> beforeCrash.begin(location, client, "fixture-bucket", ambiguous,
                    () -> { throw new IllegalStateException("Lost create response"); })).isInstanceOf(IllegalStateException.class);
            var active = afterRestart.begin(location, client, "fixture-bucket", "active.bin", () -> "active-id");
            var item = MultipartUpload.builder();
            Mockito.when(client.listMultipartUploads(ArgumentMatchers
                    .<Consumer<ListMultipartUploadsRequest.Builder>>any()))
                    .thenReturn(ListMultipartUploadsResponse.builder()
                            .uploads(item.key(ambiguous).uploadId("found-id").build(),
                                    item.key(ambiguous + "-other").uploadId("other-id").build()).build());

            Mockito.when(client.abortMultipartUpload(ArgumentMatchers
                    .<Consumer<AbortMultipartUploadRequest.Builder>>any()))
                    .thenAnswer(call -> {
                        var setup = call.<Consumer<AbortMultipartUploadRequest.Builder>>getArgument(0);
                        var request = AbortMultipartUploadRequest.builder();
                        setup.accept(request);
                        if ("stored-id".equals(request.build().uploadId())) {
                            throw NoSuchUploadException.builder()
                                    .statusCode(404).awsErrorDetails(AwsErrorDetails.builder()
                                            .errorCode("NoSuchUpload").build()).build();
                        }
                        return AbortMultipartUploadResponse.builder().build();
                    });

            runStartupTasks(afterRestart, target -> client, dir.resolve("recovery-cache"));

            ArgumentCaptor<Consumer<AbortMultipartUploadRequest.Builder>>
                    aborts = ArgumentCaptor.captor();
            Mockito.verify(client, Mockito.times(2)).abortMultipartUpload(aborts.capture());
            var ids = aborts.getAllValues().stream().map(setup -> {
                var builder = AbortMultipartUploadRequest.builder();
                setup.accept(builder);
                return builder.build().uploadId();
            }).toList();
            assertThat(ids).containsExactlyInAnyOrder("stored-id", "found-id");
            assertThat(new JdbcTemplate(db).queryForList("SELECT upload_id FROM multipart_uploads", String.class))
                    .containsExactly("active-id");
            active.completed();
            active.close();
        }
    }

    @Test
    void concurrentPublicationsKeepTheActiveTransferVisible() {
        var snapshots = new ArrayList<WorkUploadProgress>();
        var tracker = new WorkUploadProgress.Tracker(snapshots::add);
        var first = tracker.beginPublication();
        first.stage(WorkUploadProgress.Phase.UPLOADING);
        var second = tracker.beginPublication();
        assertThat(snapshots.getLast().phase()).isEqualTo(WorkUploadProgress.Phase.UPLOADING);
        second.stage(WorkUploadProgress.Phase.UPLOADING);
        first.stage(WorkUploadProgress.Phase.PUBLISHING);
        first.stage(WorkUploadProgress.Phase.SETTLED);
        assertThat(snapshots.getLast().phase()).isEqualTo(WorkUploadProgress.Phase.UPLOADING);
        second.stage(WorkUploadProgress.Phase.PUBLISHING);
        assertThat(snapshots.getLast().phase()).isEqualTo(WorkUploadProgress.Phase.PUBLISHING);
        second.stage(WorkUploadProgress.Phase.FAILED);
        assertThat(snapshots.getLast().phase()).isEqualTo(WorkUploadProgress.Phase.FAILED);
    }

    @Test
    void aggregateUploadMovesToAnActiveWorkerWhenTheFirstPublicationEnds() {
        var first = new ArrayList<WorkUploadProgress>();
        var second = new ArrayList<WorkUploadProgress>();
        var tracker = new WorkUploadProgress.Tracker(snapshot -> {});
        var a = tracker.beginPublication(first::add);
        var b = tracker.beginPublication(second::add);
        a.stage(WorkUploadProgress.Phase.SETTLED);
        int released = first.size();
        b.stage(WorkUploadProgress.Phase.UPLOADING);
        tracker.schedule(11);
        tracker.transmitted(4);
        assertThat(first).hasSize(released);
        assertThat(first.getLast().phase()).isEqualTo(WorkUploadProgress.Phase.SETTLED);
        assertThat(second.getLast().sentBytes()).isEqualTo(4);
        b.stage(WorkUploadProgress.Phase.SETTLED);
    }

    @Test
    void singlePutReportsIntermediateBytesWithoutCountingTheRetryTwice() throws Exception {
        var snapshots = new ArrayList<WorkUploadProgress>();
        var tracker = new WorkUploadProgress.Tracker(snapshots::add);
        byte[] bytes = new byte[512 * 1024];
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().transferTo(OutputStream.nullOutputStream());
                exchange.sendResponseHeaders(calls.incrementAndGet() == 1 ? 503 : 200, -1);
            }
        });
        server.start();
        var endpoint = new S3Target.Endpoint(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), true);
        try (var client = S3StorageConfiguration.client(new S3Target("aws", "us-east-1", "test-bucket"),
                endpoint, "fixture", "fixture", Proxy.NO_PROXY)) {
            tracker.schedule(bytes.length);
            S3UploadTransport.track(tracker, bytes.length, () -> client.putObject(
                    r -> r.bucket("test-bucket").key("small.jpg"), software.amazon.awssdk.core.sync.RequestBody.fromBytes(bytes)));
            assertThat(calls.get()).isEqualTo(2);
            assertThat(snapshots).anyMatch(p -> p.sentBytes() > 0 && p.sentBytes() < bytes.length && p.uploadedBytes() == 0);
            assertThat(snapshots).extracting(WorkUploadProgress::sentBytes).isSorted();
            assertThat(snapshots.getLast().uploadedBytes()).isEqualTo(bytes.length);
        } finally { server.stop(0); }
    }

    @Test
    @org.junit.jupiter.api.DisplayName("对象请求按作品所属厂商选择直连或代理")
    void routesRequestsForTheStoredVendor() throws Exception {
        var aws = new S3Target("aws", "us-east-1", "fixture-bucket");
        var oss = new S3Target("oss", "cn-hangzhou", "fixture-bucket");
        var env = new MockEnvironment().withProperty("storage-s3.service", "oss");
        var settings = new top.sywyar.pixivdownload.config.ProxyConfig();
        var local = new InetSocketAddress("127.0.0.1", 0);
        var origin = HttpServer.create(local, 0);
        var proxy = HttpServer.create(local, 0);
        var received = new java.util.concurrent.CopyOnWriteArrayList<URI>();
        var proxied = new java.util.concurrent.CopyOnWriteArrayList<URI>();
        origin.createContext("/", exchange -> recordHead(exchange, received));
        proxy.createContext("/", exchange -> recordHead(exchange, proxied));
        origin.start();
        proxy.start();
        try {
            URI endpoint = URI.create("http://127.0.0.1:" + origin.getAddress().getPort());
            settings.setHost("127.0.0.1");
            settings.setPort(proxy.getAddress().getPort());
            settings.setEnabled(false);
            assertThat(S3StorageConfiguration.route(env, oss, settings)).isSameAs(Proxy.NO_PROXY);
            env.setProperty("storage-s3.aws-network-policy", "proxy");
            env.setProperty("storage-s3.oss-network-policy", "global");
            env.setProperty("storage-s3.aws-vpc", "true");
            env.setProperty("storage-s3.aws-vpc-dns", "*.vpce-1a2b3c4d-5e6f.s3.us-east-1.vpce.amazonaws.com");
            var vpc = aws.endpoint(env);
            assertThat(vpc.uri()).isEqualTo(URI.create("https://bucket.vpce-1a2b3c4d-5e6f.s3.us-east-1.vpce.amazonaws.com"));
            // 本地 HTTP 代理接收 SDK 签名的请求并保留真实主机名，无需云端连接。
            URI proxyTarget = URI.create("http://" + vpc.uri().getHost());
            for (var target : List.of(aws, oss)) {
                var route = S3StorageConfiguration.route(env, target, settings);
                var destination = target.equals(aws) ? new S3Target.Endpoint(proxyTarget, vpc.pathStyle())
                        : new S3Target.Endpoint(endpoint, true);
                try (var client = S3StorageConfiguration.client(target, destination, "fixture", "fixture", route)) {
                    client.headObject(r -> r.bucket(target.bucket()).key(target.service()));
                }
            }
            assertThat(proxied).containsExactly(proxyTarget.resolve("/fixture-bucket/aws"));
            assertThat(received).containsExactly(URI.create("/fixture-bucket/oss"));
            settings.setEnabled(true);
            assertThat(S3StorageConfiguration.route(env, oss, settings)).isEqualTo(S3StorageConfiguration.route(env, aws, settings));
            env.setProperty("storage-s3.aws-network-policy", "direct");
            assertThat(S3StorageConfiguration.route(env, aws, settings)).isSameAs(Proxy.NO_PROXY);
            env.setProperty("storage-s3.aws-network-policy", "unknown");
            assertThatThrownBy(() -> S3StorageConfiguration.route(env, aws, settings))
                    .isInstanceOf(WorkStorageUnavailableException.class);
        } finally {
            proxy.stop(0);
            origin.stop(0);
        }
    }

    @Test
    @org.junit.jupiter.api.DisplayName("VPC 域名须属于作品所在地域，配置错误时保留私网选择")
    void validatesVpcEndpointAndVendorConditions() throws IOException {
        var aws = new S3Target("aws", "us-east-1", "private-bucket");
        var env = new MockEnvironment().withProperty("storage-s3.aws-vpc", "true");
        String host = "vpce-1a2b3c4d-5e6f.s3.us-east-1.vpce.amazonaws.com";
        for (String dns : List.of(host, "bucket." + host, "*." + host)) {
            env.setProperty("storage-s3.aws-vpc-dns", dns);
            assertThat(aws.endpoint(env)).isEqualTo(new S3Target.Endpoint(URI.create("https://bucket." + host), true));
        }
        for (String dns : List.of("", host + ".example.org", host.replace("us-east-1", "eu-west-1"), host + "/path")) {
            env.setProperty("storage-s3.aws-vpc-dns", dns);
            assertThatExceptionOfType(WorkStorageUnavailableException.class).isThrownBy(() -> aws.endpoint(env))
                    .satisfies(failure -> assertThat(failure.reason()).isEqualTo(WorkStorageUnavailableException.Reason.CONFIGURATION));
        }
        var dnsField = new S3StoragePlugin().guiConfigContributions().getFirst().fields().stream()
                .filter(field -> field.key().equals("storage-s3.aws-vpc-dns")).findFirst().orElseThrow();
        var vpc = Map.of("storage-s3.service", "aws", "storage-s3.aws-vpc", "true");
        assertThat(dnsField.visibleWhen()).allMatch(condition -> condition.matches(vpc));
        assertThat(dnsField.missingRequiredValue(vpc)).isTrue();
        assertThat(dnsField.missingRequiredValue(Map.of("storage-s3.service", "oss", "storage-s3.aws-vpc", "true"))).isFalse();
    }

    private static void recordHead(HttpExchange exchange, List<URI> requests) throws IOException {
        try (exchange) {
            if (exchange.getRequestHeaders().getFirst("Authorization") == null) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            requests.add(exchange.getRequestURI());
            exchange.sendResponseHeaders(200, -1);
        }
    }

    @org.junit.jupiter.api.DisplayName("对象存储跨预设发布、恢复和访问失败时保留作品与脱敏日志")
    @org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
    @Test void presetsAndPublicationSurviveRestartAndFailedReplacement(@TempDir Path dir,
            org.springframework.boot.test.system.CapturedOutput logs) throws Exception {
        var plugin = new S3StoragePlugin();
        var section = plugin.guiConfigContributions().getFirst().sections().getFirst();
        assertThat(section.presets()).extracting(preset -> preset.presetId()).contains("aws", "oss");
        assertThat(section.groupId()).isEqualTo(top.sywyar.pixivdownload.plugin.api.gui.GuiConfigGroups.WORK_STORAGE);
        assertThat(section.layout()).isEqualTo(top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionLayout.FIELD_LIST);
        var fields = plugin.guiConfigContributions().getFirst().fields();
        assertThat(fields).filteredOn(field -> field.key().equals("storage-s3.verify-after-upload"))
                .singleElement().satisfies(field -> assertThat(field.defaultValue()).isEqualTo("true"));
        for (var preset : section.presets()) {
            assertThat(preset.cardId()).isNull();
            var visible = fields.stream().filter(field -> field.visibleWhen().stream()
                    .allMatch(condition -> condition.matches(preset.values()))).map(field -> field.key()).toList();
            String vendor = preset.presetId();
            assertThat(visible).containsExactlyInAnyOrderElementsOf(vendor.equals("oss")
                    ? List.of("storage-s3.verify-after-upload", "storage-s3.cache-ttl-minutes", "storage-s3.bucket", "storage-s3.region", "storage-s3.oss-internal", "storage-s3.oss-network-policy", "storage-s3.oss-access-key", "storage-s3.oss-secret-key")
                    : List.of("storage-s3.verify-after-upload", "storage-s3.cache-ttl-minutes", "storage-s3.bucket", "storage-s3.region", "storage-s3.aws-vpc", "storage-s3.aws-network-policy", "storage-s3.aws-access-key", "storage-s3.aws-secret-key"));
            assertThat(preset.lockedFieldKeys()).containsExactly("storage-s3.service");
            String region = preset.presetId().equals("aws") ? "eu-west-2" : "cn-shanghai";
            var draft = new MockEnvironment();
            draft.setProperty("storage-s3.bucket", "region-fixture");
            draft.setProperty("storage-s3.service", preset.presetId());
            assertThat(S3Target.configured(draft).region()).isEqualTo(preset.values().get("storage-s3.region"));
            preset.values().forEach(draft::setProperty);
            draft.setProperty("storage-s3.region", region);
            var target = S3Target.configured(draft);
            assertThat(target.region()).isEqualTo(region);
            assertThat(target.endpoint(draft).uri().getHost()).contains(region);
        }
        var selected = new AtomicReference<>(new S3Target("aws", "us-east-1", "first-bucket"));
        var second = new S3Target("oss", "cn-hangzhou", "second-bucket");
        assertThat(selected.get().endpoint(new MockEnvironment()).uri().getHost()).isEqualTo("s3.us-east-1.amazonaws.com");
        assertThat(second.endpoint(new MockEnvironment()).uri().getHost()).isEqualTo("s3.oss-cn-hangzhou.aliyuncs.com");
        assertThat(second.endpoint(new MockEnvironment().withProperty("storage-s3.oss-internal", "true")).uri().getHost()).isEqualTo("s3.oss-cn-hangzhou-internal.aliyuncs.com");
        var objects = new ConcurrentHashMap<String,byte[]>();
        var owners = new ConcurrentHashMap<String,Map<String,String>>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0), 0);
        var deniedMethod = new AtomicReference<String>();
        var objectGets = new java.util.concurrent.atomic.AtomicInteger();
        var copyRequests = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) objectGets.incrementAndGet();
            boolean copy = exchange.getRequestHeaders().getFirst("x-amz-copy-source") != null;
            if (copy) copyRequests.incrementAndGet();
            boolean deniedPart = "PART_AND_ABORT".equals(deniedMethod.get()) && exchange.getRequestURI().getRawQuery() != null
                    && exchange.getRequestURI().getRawQuery().contains("uploadId=")
                    && java.util.Set.of("PUT", "DELETE").contains(exchange.getRequestMethod());
            if (exchange.getRequestMethod().equals(deniedMethod.get()) || copy && "COPY".equals(deniedMethod.get()) || deniedPart) {
                try (exchange) {
                    // Read the part before replying so the client receives the 403 instead of a broken upload socket.
                    if (deniedPart) exchange.getRequestBody().transferTo(java.io.OutputStream.nullOutputStream());
                    exchange.getResponseHeaders().set("Content-Type", "application/xml");
                    byte[] body = "<Error><Code>AccessDenied</Code><Message>private-service-detail</Message></Error>"
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    boolean head = exchange.getRequestMethod().equals("HEAD");
                    exchange.sendResponseHeaders(403, head ? -1 : body.length);
                    if (!head) exchange.getResponseBody().write(body);
                }
            } else {
                if ("CHANGE_BEFORE_DELETE".equals(deniedMethod.get()) && "DELETE".equals(exchange.getRequestMethod()))
                    objects.put(exchange.getRequestURI().getPath(), new byte[]{0});
                serve(exchange, objects, owners);
            }
        });
        server.start();
        String previousData = System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, dir.resolve("data").toString());
        try (var ds = DatabaseProviderTestFixtures.openPool(dir.resolve("library.db"), 2)) {
            var registry = DatabaseSchemaRegistry.forBuiltInPlugins();
            plugin.schema().forEach(s -> registry.register(plugin.id(), s));
            var main = DatabaseProviderTestFixtures.main(ds, registry);
            var messages = TestI18nBeans.appMessages();
            var sql = new JdbcTemplate(ds);
            var initializer = DatabaseProviderTestFixtures.initializer(sql, registry.contributions(), registry.mergedSchema(), messages, event -> {});
            initializer.initialize();
            var download = new DownloadConfig();
            download.setRootFolder(dir + "/{artwork_id}");
            var codec = new PathPrefixCodec(new PathPrefixMapper(main), download, messages);
            codec.init();
            var locations = new WorkStorageLocations(main, codec);
            try (var ownerDb = main.forOwner(plugin.id(), List.of()); var child = new AnnotationConfigApplicationContext();
                 var privateDb = new AppPluginDatabase(plugin.id(), DatabaseProviderTestFixtures.sqlite(dir.resolve("library.db")),
                         ds, () -> new DatabasePrivateStorageSettings(plugin.id(), dir.resolve("private"), "fixture", "fixture"))) {
                privateDb.initialize(plugin.privateSchema());
                var privateSql = new JdbcTemplate(privateDb);
                var clock = Clock.fixed(java.time.Instant.now(), java.time.ZoneOffset.UTC);
                var multipart = new S3MultipartUploads(privateDb, clock);
                var locales = new CatalogLocaleBundlePolicy(LocaleCatalog.defaultCatalog());
                var storageMessages = ResourceBundleMessageResolver.of(messages, S3StoragePlugin.class.getClassLoader(), locales, "i18n.web.storage-s3");
                var unreachable = Mockito.mock(S3Client.class);
                Mockito.when(unreachable.headObject(ArgumentMatchers.<Consumer<HeadObjectRequest.Builder>>any()))
                        .thenThrow(SdkClientException.create("sensitive request target",
                                new SocketTimeoutException("sensitive network detail")));
                S3Storage.Clients clients = target -> "HEAD_TIMEOUT".equals(deniedMethod.get()) ? unreachable
                        : S3StorageConfiguration.client(target,
                        new S3Target.Endpoint(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), true),
                        "fixture", "fixture", Proxy.NO_PROXY);
                var verifyUploads = new java.util.concurrent.atomic.AtomicBoolean(false);
                var engine = new S3Storage(selected::get, clients, ownerDb, storageMessages, multipart,
                        new S3StagingJournal(privateDb, clock), dir.resolve("read-cache"), 30, verifyUploads::get);
                child.registerBean(WorkStorageProvider.class, () -> engine);
                child.refresh();
                var original = open(locations, child);
                var storage = original.storage();
                var publisher = new WorkStorageTransactions(storage, messages);
                Path first = dir.resolve("42/42_p0.jpg"), next = dir.resolve("43/43_p0.jpg");
                Path staged = Files.writeString(dir.resolve("source.jpg"), "first");
                int beforeUnchecked = objectGets.get();
                ScopedValue.where(WorkUploadProgress.CURRENT, new WorkUploadProgress.Tracker(update -> {})).call(() -> {
                    publisher.publishFiles(Map.of(first, staged), () -> {
                        sql.update("INSERT INTO artworks(artwork_id,title,folder,count,extensions,time) VALUES(42,'work',?,1,'jpg',100)",
                                codec.encode(first.getParent().toString()));
                        sql.update("INSERT INTO artwork_file_names(artwork_id,page,base_name) VALUES(42,0,'42_p0')");
                    });
                    return null;
                });
                assertThat(objectGets.get()).isEqualTo(beforeUnchecked);
                assertThat(first.getParent()).doesNotExist();
                var manifest = new ArtworkMediaManifest("jpg", List.of("jpg"));
                var partial = new PartialArtwork(42, first.getParent().toString(), 2, "{original}", 100, "", "",
                        List.of("42_p0", "42_p1"), Map.of(0, manifest),
                        Map.of(0, PartialArtwork.fingerprint(dir.resolve("source"), manifest)));
                assertThat(partial.verifiedFiles(Set.of(0, 1), storage)).containsExactlyEntriesOf(Map.of(0, List.of("42_p0.jpg")));
                assertThat(partial.availableFiles(storage)).containsKey(0);
                assertThat(partial.observeRepair(0, storage).verifiedFiles()).contains(first);
                String firstObject = "/first-bucket/" + WorkStoragePath.of(first, dir);
                assertThat(objects.get(firstObject)).isEqualTo("first".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                assertThat(objects.keySet()).containsExactly(firstObject);
                Path root = Path.of("pixiv-download");
                Path relative = root.resolve("资料/42/图 #1.jpg").toAbsolutePath();
                String relativeObject = "/first-bucket/pixiv-download/资料/42/图 #1.jpg";
                ScopedValue.where(WorkStoragePath.CONFIGURED_ROOT, root).call(() -> {
                    publisher.publishFiles(Map.of(relative, staged), () -> {});
                    return null;
                });
                assertThat(objects.get(relativeObject)).isEqualTo(Files.readAllBytes(staged));
                byte[] foreign = {9};
                String foreignObject = relativeObject.replace("图 #1", "other");
                objects.put(foreignObject, foreign);
                assertThatThrownBy(() -> ScopedValue.where(WorkStoragePath.CONFIGURED_ROOT, root).call(() -> {
                    publisher.publishFiles(Map.of(relative.resolveSibling("other.jpg"), staged), () -> fail("foreign object"));
                    return null;
                })).isInstanceOf(FileAlreadyExistsException.class);
                assertThat(objects.get(foreignObject)).containsExactly(9);
                assertThat(locations.find(relative.resolveSibling("other.jpg"))).isEmpty();

                deniedMethod.set("PUT");
                assertThatThrownBy(() -> publisher.publishFiles(Map.of(relative, staged), () -> fail("failed PUT")))
                        .isInstanceOf(WorkStorageUnavailableException.class);
                assertThat(logs.getAll().lines().filter(line -> line.contains("S3_PUBLISH_FAILED"))).anyMatch(line ->
                        line.contains("ERROR") && line.contains("stage=UPLOAD reason=ACCESS_DENIED"));
                deniedMethod.set("HEAD_TIMEOUT");
                assertThatThrownBy(() -> publisher.publishFiles(Map.of(relative, staged), () -> fail("failed HEAD")))
                        .isInstanceOfSatisfying(WorkStorageUnavailableException.class, failure -> {
                            assertThat(failure.reason()).isEqualTo(WorkStorageUnavailableException.Reason.NETWORK);
                            assertThat(failure.isTransientNetworkFailure()).isTrue();
                        });
                assertThat(logs.getAll().lines().filter(line -> line.contains("S3_PUBLISH_FAILED"))).anyMatch(line ->
                        line.contains("stage=PREPARE reason=NETWORK request=HEAD_DESTINATION transportFailure=TIMEOUT"));
                assertThat(logs.getAll()).doesNotContain("sensitive request target", "sensitive network detail");
                deniedMethod.set(null);

                deniedMethod.set("COPY");
                Files.writeString(staged, "replacement");
                var smallProgress = new java.util.ArrayList<WorkUploadProgress>();
                var steps = new java.util.ArrayList<DownloadStepProgress>();
                ScopedValue.where(WorkUploadProgress.CURRENT, new WorkUploadProgress.Tracker(smallProgress::add))
                        .where(DownloadStepProgress.CURRENT, steps::add).call(() -> {
                    publisher.publishFiles(Map.of(relative, staged), () -> {});
                    return null;
                });
                assertThat(steps.getLast()).isNull();
                assertThat(steps).filteredOn(java.util.Objects::nonNull).extracting(DownloadStepProgress::labelKey)
                        .containsSubsequence("queue.path.check", "queue.upload.checksum", "queue.upload.confirming",
                                "queue.upload.publishing", "queue.path.copy");
                assertThat(steps).filteredOn(java.util.Objects::nonNull).extracting(DownloadStepProgress::labelKey)
                        .containsSubsequence("queue.upload.preparing", "queue.upload.label", "queue.upload.confirming", "queue.upload.publishing");
                assertThat(smallProgress).extracting(WorkUploadProgress::phase).containsSubsequence(
                        WorkUploadProgress.Phase.PREPARING, WorkUploadProgress.Phase.UPLOADING,
                        WorkUploadProgress.Phase.PUBLISHING, WorkUploadProgress.Phase.SETTLED);
                assertThat(smallProgress).anyMatch(p -> p.sentBytes() == 11 && p.uploadedBytes() == 0);
                assertThat(smallProgress.getLast().uploadedBytes()).isEqualTo(11);
                assertThat(logs.getAll().lines().filter(line -> line.contains("S3_PATH_DEFERRED"))).anyMatch(line ->
                        line.contains("WARN") && line.contains("phase=PUBLICATION") && line.contains("reason=ACCESS_DENIED"));
                assertThat(objects.get(relativeObject)).isEqualTo("first".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                String deferredSample = logs.getAll().lines().filter(line -> line.contains("S3_PATH_DEFERRED")
                        && line.contains("phase=PUBLICATION")).findFirst().orElseThrow().split("sample=")[1].split(" ")[0];
                assertThat(sql.queryForObject("SELECT retry_at FROM s3_work_paths WHERE path_id=?", Long.class,
                        S3Index.id(selected.get().location(), relativeObject.substring("/first-bucket/".length())))).isGreaterThan(System.currentTimeMillis());
                int copiesBeforeRead = copyRequests.get();
                for (int i = 0; i < 5; i++) {
                    assertThat(original.storage().stat(WorkStorageReference.file(relative)).orElseThrow().version())
                            .startsWith(STAGED_OBJECT_PREFIX);
                }
                assertThat(copyRequests.get()).isEqualTo(copiesBeforeRead);
                deniedMethod.set(null);
                try (var stream = original.storage().open(WorkStorageReference.file(relative))) {
                    assertThat(stream.readAllBytes()).isEqualTo(Files.readAllBytes(staged));
                }
                assertThat(copyRequests.get()).isEqualTo(copiesBeforeRead);
                sql.update("UPDATE s3_work_paths SET retry_at=0 WHERE pending<>''");
                try (var stream = original.storage().open(WorkStorageReference.file(relative))) {
                    assertThat(stream.readAllBytes()).isEqualTo(Files.readAllBytes(staged));
                }
                assertThat(objects.get(relativeObject)).isEqualTo(Files.readAllBytes(staged));
                assertThat(copyRequests.get()).isEqualTo(copiesBeforeRead + 1);
                assertThat(logs.getAll().lines().filter(line -> line.contains("S3_PATH_COMPLETED"))).anyMatch(line ->
                        line.contains("phase=RECOVERY") && line.contains("sample=" + deferredSample));
                var tx = new org.springframework.transaction.support.TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
                Files.writeString(staged, "outer rollback");
                tx.executeWithoutResult(status -> {
                    try { publisher.publishFiles(Map.of(relative, staged), () -> {}); }
                    catch (IOException failure) { throw new UncheckedIOException(failure); }
                    assertThat(objects.get(relativeObject)).isEqualTo("replacement".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    status.setRollbackOnly();
                });
                org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
                    while (objects.keySet().stream().anyMatch(key -> key.contains("/" + STAGED_OBJECT_PREFIX))) Thread.sleep(10);
                });
                assertThat(objects.get(relativeObject)).isEqualTo("replacement".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                selected.set(second);
                original.close();
                var restarted = open(locations, child);
                storage = restarted.storage();
                var reopened = new WorkStorageTransactions(storage, messages);
                Files.writeString(staged, "second");
                reopened.publishFiles(Map.of(next, staged), () -> {});
                Path continued = first.resolveSibling("42_p1.jpg");
                ScopedValue.where(WorkStoragePath.EXISTING_OUTPUT, partial.existingOutput(storage).orElseThrow()).call(() -> {
                    reopened.publishFiles(Map.of(continued, staged), () -> {});
                    return null;
                });
                assertThat(locations.find(continued).orElseThrow().location()).isEqualTo(locations.find(first).orElseThrow().location());
                assertThat(first.getParent()).doesNotExist();
                assertThat(locations.find(first).orElseThrow().location().getPath()).contains("first-bucket");
                assertThat(locations.find(next).orElseThrow().location()).isEqualTo(second.location());
                assertThat(objects).containsKey("/second-bucket/" + WorkStoragePath.of(next, dir));
                assertThatThrownBy(() -> reopened.publishFiles(Map.of(first, staged), () -> { throw new IllegalStateException("records"); }))
                        .isInstanceOf(IllegalStateException.class);
                assertThat(objects.get(firstObject)).isEqualTo("first".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                var db = new top.sywyar.pixivdownload.core.db.PixivDatabase(
                        new top.sywyar.pixivdownload.core.db.PixivMapper(main), messages, codec, initializer);
                db.init();
                var external = new top.sywyar.pixivdownload.core.asset.ExternalWorkFiles(main, codec, null);
                var directories = new top.sywyar.pixivdownload.core.asset.DownloadDirectories(main, codec, initializer);
                var locator = new top.sywyar.pixivdownload.core.asset.artwork.ArtworkFileLocator(db, download, messages, reopened,
                        new top.sywyar.pixivdownload.core.asset.artwork.ArtworkMediaStoreImpl(main, initializer), external, directories);
                var decoder = new ArtworkMediaDecoder(org.mockito.Mockito.mock(FfmpegRunner.class),
                        tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build());
                var media = new top.sywyar.pixivdownload.core.download.ArtworkFileService(db, locator, decoder, storage);
                var assets = new top.sywyar.pixivdownload.core.download.LocalWorkAssetService(
                        media, locator, db, null, download, messages, reopened, external, directories, storage);
                var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                        new top.sywyar.pixivdownload.core.asset.WorkAssetFileController(assets,
                                org.mockito.Mockito.mock(top.sywyar.pixivdownload.setup.guest.GuestAccessGuard.class), storage, db)).setControllerAdvice(new top.sywyar.pixivdownload.GlobalExceptionHandler(messages)).build();
                var originalUrl = "/api/downloaded/rawfile/42/0";
                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(originalUrl))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string("first"));
                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(originalUrl).header("Range","bytes=1-3"))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isPartialContent())
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string("irs"));
                assertThat(storage.<String>withFile(WorkStorageReference.file(first), Files::readString)).isEqualTo("first");
                try (var stream = storage.open(WorkStorageReference.file(next))) {
                    assertThat(stream.skip(2)).isEqualTo(2);
                    assertThat(new String(stream.readNBytes(2), java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("co");
                }
                ImageIO.write(new BufferedImage(12, 8, BufferedImage.TYPE_INT_RGB), "jpg", staged.toFile());
                reopened.publishFiles(Map.of(first, staged), () -> {});
                var thumbnailUrl = "/api/downloaded/thumbnail/42/0";
                var thumbnail = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(thumbnailUrl))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                        .andReturn().getResponse().getContentAsByteArray();
                assertThat(ImageIO.read(new ByteArrayInputStream(thumbnail)).getWidth()).isEqualTo(12);
                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(thumbnailUrl))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().bytes(thumbnail));
                assertThat(first).doesNotExist();

                deniedMethod.set("HEAD");
                for (int i = 0; i < 2; i++) {
                    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(originalUrl)
                                    .locale(java.util.Locale.JAPANESE))
                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isServiceUnavailable())
                            .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.code").value("WORK_STORAGE_UNAVAILABLE"));
                }
                deniedMethod.set(null);
                assertThat(logs.getAll().lines().filter(line -> line.contains("WORK_STORAGE_UNAVAILABLE reason=ACCESS_DENIED")))
                        .singleElement().asString().contains("WARN", "occurrences=1");

                Path movie = dir.resolve("44/44_p0.zip");
                byte[] large = new byte[16 * 1024 * 1024 + 3];
                large[large.length - 1] = 19;
                Files.write(staged, large);
                var attempt = new top.sywyar.pixivdownload.plugin.api.download.lifecycle.DownloadAttempt(UUID.randomUUID(), "artwork", "44");
                var progress = new java.util.ArrayList<WorkUploadProgress>();
                var multipartSteps = new java.util.ArrayList<DownloadStepProgress>();
                attempt.diagnosticScope().where(WorkUploadProgress.CURRENT, new WorkUploadProgress.Tracker(progress::add))
                        .where(DownloadStepProgress.CURRENT, multipartSteps::add).call(() -> { reopened.publishFiles(Map.of(movie, staged), () -> {}); return null; });
                assertThat(progress).anyMatch(p -> p.sentBytes() > 0 && p.sentBytes() < large.length - 3 && p.uploadedBytes() == 0);
                assertThat(progress).extracting(WorkUploadProgress::uploadedBytes).containsSubsequence(
                        0L, (long) large.length - 3, (long) large.length);
                assertThat(progress.getLast().phase()).isEqualTo(WorkUploadProgress.Phase.SETTLED);
                assertThat(multipartSteps).filteredOn(step -> step != null && step.labelKey().equals("queue.path.copy"))
                        .extracting(DownloadStepProgress::completed).containsExactly(0L, (long) large.length - 3, (long) large.length);
                assertThat(multipartSteps).filteredOn(java.util.Objects::nonNull).extracting(DownloadStepProgress::labelKey)
                        .containsSubsequence("queue.path.copy", "queue.path.commit", "queue.path.cleanup");
                assertThat(objects.get("/second-bucket/" + WorkStoragePath.of(movie, dir))).isEqualTo(large);
                assertThat(logs.getAll().lines().filter(line -> line.contains("S3_PATH_COMPLETED service=oss")
                        && line.contains("attempt=" + attempt.attemptId()))).singleElement().asString()
                        .contains("INFO", "phase=PUBLICATION applied=1 noLongerPending=0");
                var uploadStart = logs.getAll().lines().filter(line -> line.contains("S3_UPLOAD_STARTED")).findFirst().orElseThrow();
                assertThat(uploadStart).contains("INFO", "attempt=" + attempt.attemptId());
                String operation = uploadStart.split("operation=")[1].split(" ")[0];
                assertThat(logs.getAll()).contains("S3_UPLOAD_COMPLETED operation=" + operation,
                        "S3_UPLOAD_PROGRESS operation=" + operation);
                try (var stream = storage.open(WorkStorageReference.file(movie))) {
                    stream.skipNBytes(large.length - 2);
                    assertThat(stream.readNBytes(2)).containsExactly(0, 19);
                }
                deniedMethod.set("PART_AND_ABORT");
                assertThatThrownBy(() -> reopened.publishFiles(Map.of(movie, staged), () -> fail("failed multipart upload")))
                        .isInstanceOf(WorkStorageUnavailableException.class);
                assertThat(logs.getAll().lines().filter(line -> line.contains("S3_UPLOAD_FAILED"))).anyMatch(line ->
                        line.contains("ERROR") && line.contains("reason=ACCESS_DENIED"));
                assertThat(logs.getAll().lines().filter(line -> line.contains("S3_MULTIPART_CLEANUP_DEFERRED"))).anyMatch(line ->
                        line.contains("WARN") && line.contains("reason=ACCESS_DENIED"));
                assertThat(privateSql.queryForObject("SELECT count(*) FROM multipart_uploads WHERE upload_id <> ''", Integer.class)).isOne();
                var recovery = new S3MultipartUploads(privateDb, Clock.offset(clock, Duration.ofMinutes(2)));
                runStartupTasks(recovery, clients, dir.resolve("recovery-cache"));
                assertThat(privateSql.queryForObject("SELECT count(*) FROM multipart_uploads", Integer.class)).isOne();
                deniedMethod.set(null);
                runStartupTasks(new S3MultipartUploads(privateDb, Clock.offset(clock, Duration.ofMinutes(4))),
                        clients, dir.resolve("recovery-cache"));
                assertThat(privateSql.queryForObject("SELECT count(*) FROM multipart_uploads", Integer.class)).isZero();
                assertThat(objects.get("/second-bucket/" + WorkStoragePath.of(movie, dir))).isEqualTo(large);
                selected.set(new S3Target("aws", "us-east-1", "first-bucket"));
                deniedMethod.set("DELETE");
                assertThat(reopened.deleteAtomically(List.of(first), () -> {})).isTrue();
                String pendingCleanup = "SELECT count(*) FROM s3_work_paths WHERE location_uri=? AND pending='-'";
                String location = selected.get().location().toASCIIString();
                assertThat(sql.queryForObject(pendingCleanup, Integer.class, location)).isPositive();
                reopened.publishFiles(Map.of(first, staged), () -> {});
                assertThat(logs.getAll().lines().filter(line -> line.contains("S3_CLEANUP_DEFERRED"))).singleElement()
                        .asString().contains("WARN", "retry=BACKGROUND_OR_PUBLICATION", "reason=ACCESS_DENIED");
                assertThat(logs.getAll()).doesNotContain("private-service-detail");
                deniedMethod.set(null);
                assertThat(objects.get(firstObject)).isEqualTo(large);
                var saved = new PartialArtwork(42, partial.folder(), 2, "{original}", 100, "", "",
                        partial.baseNames(), partial.media(), Map.of(0, PartialArtwork.fingerprint(dir.resolve("source"), manifest)));
                var verificationSteps = new java.util.ArrayList<DownloadStepProgress>();
                var verificationStorage = storage;
                int beforeVerification = objectGets.get();
                assertThat(ScopedValue.where(DownloadStepProgress.CURRENT, verificationSteps::add)
                        .call(() -> saved.verifiedFiles(Set.of(0), verificationStorage))).containsKey(0);
                assertThat(objectGets.get() - beforeVerification).isOne();
                var checked = verificationSteps.stream().filter(java.util.Objects::nonNull)
                        .filter(step -> step.labelKey().equals("download.checksum.saved")).toList();
                assertThat(checked).allMatch(step -> step.unit() == DownloadStepProgress.Unit.BYTES && step.total() == large.length);
                assertThat(checked.stream().map(DownloadStepProgress::completed).toList())
                        .startsWith(0L).endsWith((long) large.length).isSorted()
                        .anyMatch(bytes -> bytes > 0 && bytes < large.length);
                assertThat(verificationSteps.getLast()).isNull();
                var savedReference = WorkStorageReference.file(first);
                assertThat(verificationStorage.<Long>withFile(savedReference, Files::size)).isEqualTo((long) large.length);
                try (var cached = verificationStorage.open(savedReference)) {
                    cached.skipNBytes(large.length - 3);
                    assertThat(cached.readNBytes(3)).containsExactly(0, 0, 19);
                }
                try (var cached = verificationStorage.open(savedReference)) {
                    assertThat(cached.transferTo(java.io.OutputStream.nullOutputStream())).isEqualTo((long) large.length);
                }
                assertThat(objectGets.get() - beforeVerification).as("verification, file processor, range and gallery read").isOne();
                var namedRef = locations.find(first).orElseThrow();
                var namedVersion = verificationStorage.stat(savedReference).orElseThrow();
                var cachedResource = verificationStorage.resource(savedReference).orElseThrow();
                var ownedMetadata = owners.get(firstObject);
                owners.put(firstObject, Map.of("x-amz-meta-pixivdownload-owner", "another-owner"));
                try {
                    assertThat(verificationStorage.resource(savedReference)).isEmpty();
                    int reads = objectGets.get();
                    assertThatThrownBy(() -> cachedResource.withFile(file -> fail("Foreign object used a cached file")))
                            .isInstanceOf(IOException.class).hasMessage("STORAGE_OWNERSHIP_CONFLICT");
                    assertThat(objectGets.get()).isEqualTo(reads);
                    byte[] range = {99};
                    try (var uncached = new S3Storage(selected::get, clients, ownerDb, storageMessages, multipart,
                            new S3StagingJournal(privateDb, clock), dir.resolve("no-cache"), 0, () -> false)) {
                        assertThatThrownBy(() -> WorkStorageRead.readFully(uncached, namedRef, namedVersion.version(), 1, range, 0, 1))
                                .isInstanceOf(IOException.class).hasMessage("STORAGE_OWNERSHIP_CONFLICT");
                    }
                    assertThat(objectGets.get()).isEqualTo(reads + 1);
                    assertThat(range).containsExactly(99);
                } finally {
                    owners.put(firstObject, ownedMetadata);
                }
                var oldVersions = saved.checkRemoteVersions(verificationStorage);
                int beforePromotion = objectGets.get();
                assertThat(saved.publishedFiles(Set.of(0), Set.of(), oldVersions, verificationStorage)).containsKey(0);
                assertThat(objectGets.get()).isEqualTo(beforePromotion);
                var pinned = verificationStorage.resource(savedReference).orElseThrow();
                byte[] changed = large.clone();
                changed[0] = 42;
                objects.put(firstObject, changed);
                assertThatThrownBy(() -> pinned.withFile(file -> fail("Old version must not be served from cache")))
                        .isInstanceOf(IOException.class);
                assertThat(saved.publishedFiles(Set.of(0), Set.of(), oldVersions, verificationStorage)).isEmpty();
                assertThat(objectGets.get()).isEqualTo(beforePromotion);
                try (var updated = verificationStorage.open(savedReference)) {
                    assertThat(updated.read()).isEqualTo(42);
                }
                objects.remove(firstObject);
                assertThat(verificationStorage.resource(savedReference)).isEmpty();
                assertThatThrownBy(() -> pinned.withFile(file -> fail("Deleted object must not be served from cache")))
                        .isInstanceOf(IOException.class);
                objects.put(firstObject, large);
                assertThat(reopened.deleteAtomically(List.of(first), () -> {})).isTrue();
                assertThat(sql.queryForObject(pendingCleanup, Integer.class, location)).isZero();
                assertThat(logs.getAll()).contains("S3_CLEANUP_COMPLETED");
                assertThat(locations.find(first)).isEmpty();
                assertThat(storage.stat(WorkStorageReference.file(next))).isPresent();

                Path archivedFile = dir.resolve("45/45_p0.jpg");
                byte[] archivedBytes = {42, 17};
                Files.write(staged, archivedBytes);
                verifyUploads.set(true);
                int beforeChecked = objectGets.get();
                reopened.publishFiles(Map.of(archivedFile, staged), () -> {
                    db.recordDownloadedArtwork(top.sywyar.pixivdownload.core.db.InsertArtworkArgument.builder()
                            .artworkId(45L).title("Archived remote artwork").folder(archivedFile.getParent().toString())
                            .count(1).extensions("jpg").time(200L).xRestrict(0).isAi(false).build());
                    db.replaceArtworkFileNames(45L, List.of("45_p0"));
                });
                assertThat(objectGets.get() - beforeChecked).isOne();
                assertThat(archivedFile.getParent()).doesNotExist();
                var artwork = top.sywyar.pixivdownload.core.work.model.WorkType.ARTWORK;
                assertThat(assets.deleteArchivedFiles(artwork, 45L, Map.of(archivedFile, "0".repeat(64)),
                        () -> fail("Archived hash mismatch must preserve the artwork"))).isFalse();
                assertThat(locations.find(archivedFile)).isPresent();
                String archivedHash = java.util.HexFormat.of().formatHex(
                        java.security.MessageDigest.getInstance("SHA-256").digest(archivedBytes));
                assertThat(assets.deleteArchivedFiles(artwork, 45L,
                        Map.of(archivedFile, archivedHash), () -> db.markArtworkDeleted(45L))).isTrue();
                assertThat(db.getArtwork(45L).deleted()).isTrue();
                assertThat(locations.find(archivedFile)).isEmpty();
                assertThat(objects).doesNotContainKey("/first-bucket/" + WorkStoragePath.of(archivedFile, dir));

                var noCredentials = new S3Storage(selected::get, S3StorageConfiguration.clients(new MockEnvironment(),
                        new top.sywyar.pixivdownload.config.ProxyConfig()), ownerDb, storageMessages, multipart,
                        new S3StagingJournal(privateDb, clock), dir.resolve("missing-credentials-cache"), 30, () -> false);
                var reference = locations.find(next).orElseThrow();
                var transfer = new WorkStorageTransfer(storage);
                var migrated = WorkStorage.newReference(selected.get().location(), next);
                var checksums = new AtomicReference<Map<Path, String>>();
                transfer.copy(Map.of(next, reference), Map.of(next, migrated), checksums::set);
                String hash = checksums.get().get(next);
                String migratedKey = "/first-bucket/" + WorkStoragePath.of(next, dir);
                String sourceKey = "/second-bucket/" + WorkStoragePath.of(next, dir);
                transfer.verify(migrated, hash);
                assertThat(objects.get(migratedKey)).isEqualTo(objects.get(sourceKey));
                deniedMethod.set("CHANGE_BEFORE_DELETE");
                assertThatThrownBy(() -> transfer.remove(migrated, hash, () -> fail("Changed source was deleted")))
                        .isInstanceOf(IOException.class);
                assertThat(objects.get(migratedKey)).containsExactly(0);
                objects.put(migratedKey, objects.get(sourceKey));
                deniedMethod.set("DELETE");
                assertThatThrownBy(() -> transfer.remove(migrated, hash, () -> fail("Acknowledged failed deletion")))
                        .isInstanceOf(IOException.class);
                deniedMethod.set(null);
                objects.remove(migratedKey);
                transfer.remove(migrated, hash, () -> {});
                // 源对象已经消失时，提供方仍要释放其命名路径。
                var newOwner = WorkStorage.newReference(migrated.location(), next);
                transfer.copy(Map.of(next, reference), Map.of(next, newOwner), checksums::set);
                transfer.remove(newOwner, hash, () -> {});
                assertThat(objects).doesNotContainKey(migratedKey).containsKey(sourceKey);

                String activeBlob = STAGED_OBJECT_PREFIX + UUID.randomUUID();
                String retiredBlob = STAGED_OBJECT_PREFIX + UUID.randomUUID();
                objects.put("/first-bucket/" + activeBlob, archivedBytes);
                objects.put("/second-bucket/" + retiredBlob, archivedBytes);
                ownerDb.transaction(s -> {
                    S3Index.enqueue(s, selected.get().location(), activeBlob, 0L);
                    S3Index.enqueue(s, second.location(), retiredBlob, 0L);
                    return null;
                });
                deniedMethod.set("DELETE");
                engine.run();
                deniedMethod.set(null);
                engine.run();
                assertThat(objects).containsKey("/first-bucket/" + activeBlob).doesNotContainKey("/second-bucket/" + retiredBlob);
                assertThatThrownBy(() -> noCredentials.stat(reference)).isInstanceOfSatisfying(WorkStorageUnavailableException.class,
                        failure -> assertThat(failure.reason()).isEqualTo(WorkStorageUnavailableException.Reason.MISSING_CREDENTIALS));
                server.stop(0);
                var active = storage;
                assertThatThrownBy(() -> active.stat(reference)).isInstanceOfSatisfying(WorkStorageUnavailableException.class,
                        failure -> {
                            assertThat(failure.reason()).isEqualTo(WorkStorageUnavailableException.Reason.NETWORK);
                            assertThat(failure.getCause()).isNull();
                        });
                restarted.close();
                var inactive = storage;
                assertThatThrownBy(() -> inactive.stat(WorkStorageReference.file(next))).isInstanceOf(WorkStorageUnavailableException.class);
            }
        } finally {
            server.stop(0);
            if (previousData == null) System.clearProperty(RuntimeFiles.DATA_DIR_PROPERTY);
            else System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, previousData);
        }
    }

    @Test
    void absoluteAndRelativeTemplatesKeepTheirOwnRootEvenForTheSameLocalFile() {
        var root = Path.of("pixiv-download");
        var file = root.resolve("42/42_p0.jpg").toAbsolutePath();
        assertThat(WorkStoragePath.of(file, root)).isEqualTo("pixiv-download/42/42_p0.jpg");
        if (File.separatorChar == '\\') {
            assertThat(WorkStoragePath.of(Path.of("D:/资料/作品/42/42_p0.jpg"), Path.of("D:/资料/作品")))
                    .isEqualTo("D/资料/作品/42/42_p0.jpg");
            assertThat(WorkStoragePath.of(file, root.toAbsolutePath())).startsWith(file.getRoot().toString().substring(0, 1) + "/");
        } else {
            assertThat(WorkStoragePath.of(Path.of("/art/42/p.jpg"), Path.of("/art"))).isEqualTo("art/42/p.jpg");
        }
    }

    private record Loaded(WorkStorage storage, PluginCapabilityContributionRegistrar registrar, ExternalCapabilityPublication token) implements AutoCloseable {
        @Override public void close() {
            var drain = registrar.withdraw(token).orElseThrow();
            registrar.retireDrained(drain);
            registrar.acknowledgeRetired(drain);
        }
    }

    @Test
    void migrationRejectsChangedS3SourceBeforeSwitchAndKeepsReplacementDuringCleanupRetry(@TempDir Path dir) throws Exception {
        var plugin = new S3StoragePlugin();
        var target = new S3Target("aws", "us-east-1", "migration-fixture");
        var objects = new ConcurrentHashMap<String, byte[]>();
        var owners = new ConcurrentHashMap<String, Map<String, String>>();
        var replaceOnDelete = new java.util.concurrent.atomic.AtomicBoolean();
        var rejectCopies = new java.util.concurrent.atomic.AtomicBoolean();
        var copyFailures = new java.util.concurrent.atomic.AtomicInteger();
        var loseCopyResponse = new java.util.concurrent.atomic.AtomicBoolean();
        var deniedDelete = new AtomicReference<String>();
        var deniedGet = new AtomicReference<String>();
        var deniedGets = new java.util.concurrent.atomic.AtomicInteger();
        var migrationSource = new AtomicReference<String>();
        var migrationDeletes = new java.util.concurrent.atomic.AtomicInteger();
        var missingAwsKey = new java.util.concurrent.atomic.AtomicBoolean();
        var selected = new AtomicReference<>(target);
        byte[] trusted = "trusted original".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] replacement = "replacement".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String key = exchange.getRequestURI().getPath();
            String copy = exchange.getRequestHeaders().getFirst("x-amz-copy-source");
            if ("GET".equals(exchange.getRequestMethod()) && key.equals(deniedGet.get())) {
                deniedGets.incrementAndGet();
                exchange.sendResponseHeaders(403, -1);
                exchange.close();
                return;
            }
            if (copy != null && rejectCopies.get() && !key.endsWith("/unrelated.jpg") && !key.endsWith("/transactional.jpg")) {
                copyFailures.incrementAndGet();
                if (loseCopyResponse.getAndSet(false)) {
                    objects.put(key, objects.get(copy.startsWith("/") ? copy : "/" + copy).clone());
                    var metadata = new HashMap<String, String>();
                    exchange.getRequestHeaders().forEach((name, values) -> {
                        String header = name.toLowerCase(Locale.ROOT);
                        if (header.startsWith("x-amz-meta-")) metadata.put(header, values.getFirst());
                    });
                    owners.put(key, metadata);
                }
                exchange.sendResponseHeaders(403, -1);
                exchange.close();
                return;
            }
            if (exchange.getRequestMethod().equals("DELETE") && key.equals(migrationSource.get()))
                migrationDeletes.incrementAndGet();
            if (exchange.getRequestMethod().equals("DELETE") && key.equals(deniedDelete.get())) {
                exchange.sendResponseHeaders(403, -1);
                exchange.close();
                return;
            }
            if (exchange.getRequestMethod().equals("DELETE") && replaceOnDelete.get() && objects.containsKey(key))
                objects.put(key, replacement);
            serve(exchange, objects, owners);
        });
        server.start();
        var previousData = System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, dir.resolve("data").toString());
        try (var pool = DatabaseProviderTestFixtures.openPool(dir.resolve("library.db"), 2);
             var child = new AnnotationConfigApplicationContext()) {
            var registry = DatabaseSchemaRegistry.forBuiltInPlugins();
            plugin.schema().forEach(schema -> registry.register(plugin.id(), schema));
            var main = DatabaseProviderTestFixtures.main(pool, registry);
            var sql = new JdbcTemplate(pool);
            var messages = TestI18nBeans.appMessages();
            var initializer = DatabaseProviderTestFixtures.initializer(sql, registry.contributions(), registry.mergedSchema(),
                    messages, event -> {});
            initializer.initialize();
            var download = new DownloadConfig();
            download.setRootFolder(dir + "/{artwork_id}");
            var codec = new PathPrefixCodec(new PathPrefixMapper(main), download, messages);
            codec.init();
            var locations = new WorkStorageLocations(main, codec);
            var db = new PixivDatabase(new PixivMapper(main), messages, codec, initializer);
            db.init();
            var storage = new WorkStorage();
            storage.register("file", new ExternalCapabilityOwner("storage-filesystem", "storage-filesystem", 1, 1),
                    new FileSystemStorage(new StagedFileDeletion(messages, FileOperationTestSupport.journal(pool))), () -> true);
            var endpoint = new S3Target.Endpoint(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), true);
            var localized = ResourceBundleMessageResolver.of(messages, S3StoragePlugin.class.getClassLoader(),
                    new CatalogLocaleBundlePolicy(LocaleCatalog.defaultCatalog()), "i18n.web.storage-s3");
            var awaitedCollect = new AtomicReference<CompletableFuture<Thread>>();
            S3Storage.Clients clients = found -> {
                if (found.equals(target) && Thread.currentThread().isVirtual()) {
                    var waiter = awaitedCollect.getAndSet(null);
                    if (waiter != null) waiter.complete(Thread.currentThread());
                }
                if (found.service().equals("aws") && missingAwsKey.get())
                    return S3StorageConfiguration.clients(new MockEnvironment(), new top.sywyar.pixivdownload.config.ProxyConfig()).open(found);
                return S3StorageConfiguration.client(found, endpoint, "fixture", "fixture", Proxy.NO_PROXY);
            };
            var staging = Mockito.mock(S3StagingJournal.class);
            WorkStorageMigration migration;
            Path interruptedPage = dir.resolve("46/46_p0.jpg");
            String interruptedId;
            try (var owner = main.forOwner(plugin.id(), List.of());
                 var s3 = new S3Storage(selected::get, clients, owner, localized,
                         Mockito.mock(S3MultipartUploads.class), staging, dir.resolve("cache"), 0, () -> false)) {
                child.registerBean(WorkStorageProvider.class, () -> s3);
                child.refresh();
                try (var loaded = open(storage, locations, child)) {
                    Path page = dir.resolve("42/42_p0.jpg");
                    var ops = new WorkStorageTransactions(storage, messages);
                    Path stage = Files.write(dir.resolve("source"), trusted);
                    ops.publishFiles(Map.of(page, stage), () -> {
                        sql.update("INSERT INTO artworks(artwork_id,title,folder,count,extensions,time) VALUES(42,'work',?,1,'jpg',100)",
                                codec.encode(page.getParent().toString()));
                        sql.update("INSERT INTO artwork_file_names VALUES(42,0,'42_p0')");
                    });
                    var source = locations.find(page).orElseThrow();
                    String key = "/" + target.bucket() + "/" + WorkStoragePath.of(page, dir);
                    assertThat(objects.get(key)).isEqualTo(trusted);
                    var ownership = owners.get(key);
                    ReflectionTestUtils.invokeMethod(storage, "configure", locations, new MockEnvironment());
                    var external = new ExternalWorkFiles(main, codec, initializer);
                    var directories = new DownloadDirectories(main, codec, initializer);
                    var locator = new ArtworkFileLocator(db, download, messages, ops,
                            new ArtworkMediaStoreImpl(main, initializer), external, directories);
                    var assets = new LocalWorkAssetService(new ArtworkFileService(db, locator, null, storage), locator, db,
                            new NovelMetadataRepository(main, codec), download, messages, ops, external, directories, storage);
                    var inventoryType = Class.forName("top.sywyar.pixivdownload.core.asset.storage.WorkStorageInventory");
                    var inventory = BeanUtils.instantiateClass(BeanUtils.getResolvableConstructor(inventoryType), main, db, codec, download);
                    var cleanup = BeanUtils.instantiateClass(BeanUtils.getResolvableConstructor(WorkStorageCleanup.class), main, locations);
                    migration = BeanUtils.instantiateClass(BeanUtils.getResolvableConstructor(WorkStorageMigration.class),
                            storage, inventory, assets, locator, directories, new WorkStorageTransfer(storage), cleanup);

                    objects.put(key, replacement);
                    assertThat(migration.preview().files()).isOne();
                    assertThatThrownBy(() -> migration.migrate("file:/")).hasMessage("STORAGE_REFERENCE_CHANGED");
                    assertThat(locations.find(page)).contains(source);
                    assertThat(migration.preview().pendingCleanup()).isZero();
                    assertThat(page).doesNotExist();
                    assertThat(objects.get(key)).isEqualTo(replacement);

                    objects.put(key, trusted);
                    owners.put(key, Map.of("x-amz-meta-pixivdownload-owner", "external"));
                    assertThatThrownBy(() -> migration.migrate("file:/")).isInstanceOf(NoSuchFileException.class);
                    assertThat(locations.find(page)).contains(source);
                    assertThat(migration.preview().pendingCleanup()).isZero();

                    owners.put(key, ownership);
                    replaceOnDelete.set(true);
                    var switched = migration.migrate("file:/");
                    assertThat(switched.works()).isOne();
                    assertThat(switched.files()).isOne();
                    assertThat(switched.cleanupReasons()).containsExactlyEntriesOf(Map.of("STORAGE_DELETE_PRECONDITION_FAILED", 1L));
                    assertThat(locations.find(page)).isEmpty();
                    assertThat(page).hasBinaryContent(trusted);
                    assertThat(migration.preview().pendingCleanup()).isOne();
                    replaceOnDelete.set(false);
                    assertThat(migration.migrate("file:/").cleanupReasons())
                            .containsExactlyEntriesOf(Map.of("STORAGE_DELETE_PRECONDITION_FAILED", 1L));
                    assertThat(objects.get(key)).isEqualTo(replacement);

                    objects.put(key, trusted);
                    migration.migrate("file:/");
                    assertThat(migration.preview().pendingCleanup()).isZero();
                    assertThat(objects).doesNotContainKey(key);

                    var remoteDefault = new MockEnvironment().withProperty("download.storage-location", S3Target.SELECTOR.toString());
                    ReflectionTestUtils.invokeMethod(storage, "configure", locations, remoteDefault);
                    Path a = dir.resolve("43/43_p0.jpg");
                    Path b = dir.resolve("44/44_p0.jpg");
                    Path c = dir.resolve("45/45_p0.jpg");
                    ops.publishFiles(Map.of(a, stage), () -> addArtwork(sql, codec, a, 43));
                    String namedA = "/" + target.bucket() + "/" + WorkStoragePath.of(a, dir);
                    assertThat(objects.get(namedA)).isEqualTo(trusted);

                    rejectCopies.set(true);
                    Files.write(stage, replacement);
                    ops.publishFiles(Map.of(a, stage), () -> {});
                    var aRef = locations.find(a).orElseThrow();
                    String aId = S3Index.id(aRef.location(), aRef.key());
                    String stageA = "/" + target.bucket() + "/" + owner.read(s -> S3Index.find(s, aId)).generation();
                    assertThat(objects.get(stageA)).isEqualTo(replacement);
                    assertThat(objects.get(namedA)).isEqualTo(trusted);

                    var oss = new S3Target("oss", "cn-hangzhou", "migration-oss-fixture");
                    selected.set(oss);
                    ops.publishFiles(Map.of(b, stage), () -> addArtwork(sql, codec, b, 44));
                    var bRef = locations.find(b).orElseThrow();
                    String bId = S3Index.id(bRef.location(), bRef.key());
                    String stageB = "/" + oss.bucket() + "/" + owner.read(s -> S3Index.find(s, bId)).generation();
                    assertThat(objects.get(stageB)).isEqualTo(replacement);
                    migrationSource.set(stageA);
                    deniedDelete.set(stageA);
                    ReflectionTestUtils.invokeMethod(storage, "configure", locations, new MockEnvironment());

                    var firstRun = migration.migrate("file:/");
                    assertThat(firstRun).isEqualTo(new WorkStorageMigration.Result(2, 2, 1, 0, 0, Map.of("ACCESS_DENIED", 1L)));
                    assertThat(a).hasBinaryContent(replacement);
                    assertThat(b).hasBinaryContent(replacement);
                    assertThat(locations.find(a)).isEmpty();
                    assertThat(locations.find(b)).isEmpty();
                    assertThat(objects).containsKeys(stageA, namedA).doesNotContainKey(stageB);
                    assertThat(owner.<S3Paths>read(s -> S3Paths.find(s, "work_id", bId))).isNull();
                    var pendingA = owner.<S3Paths>read(s -> S3Paths.find(s, "work_id", aId));
                    assertThat(pendingA.deleting() && pendingA.hostRetry()).isTrue();
                    assertThat(migrationDeletes.get()).isOne();
                    assertThat(migration.preview().pendingCleanup()).isOne();
                    assertThat(storage.<String>withFile(WorkStorageReference.file(a), Files::readString)).isEqualTo("replacement");
                    assertThatThrownBy(() -> ops.publishFiles(Map.of(a, stage), () -> fail("pending source was overwritten")))
                            .hasMessage("STORAGE_CLEANUP_PENDING");
                    assertThat(ops.deleteAtomically(List.of(a), () -> fail("pending source was deleted"))).isFalse();
                    assertThat(a).hasBinaryContent(replacement);

                    deniedDelete.set(null);
                    s3.run();
                    assertThat(s3.stat(aRef)).isEmpty();
                    assertThat(owner.<S3Paths>read(s -> S3Paths.dueForWork(s, aId, Long.MAX_VALUE))).isNull();
                    var samePath = new WorkStorageChanges(Map.of("contender.jpg", stage), Set.of(), Set.of(), Map.of(),
                            Map.of("contender.jpg", pendingA.key()));
                    assertThatThrownBy(() -> WorkStorageCommit.publish(s3, target.location(), samePath, () -> fail("path replaced")))
                            .isInstanceOf(FileAlreadyExistsException.class);
                    assertThat(objects).containsKeys(stageA, namedA);
                    assertThat(migrationDeletes.get()).isOne();

                    Files.delete(a);
                    assertThat(migration.migrate("file:/").cleanupReasons()).containsExactlyEntriesOf(Map.of("FILE_MISSING", 1L));
                    Files.write(a, trusted);
                    assertThat(migration.migrate("file:/").cleanupReasons())
                            .containsExactlyEntriesOf(Map.of("STORAGE_CHECKSUM_MISMATCH", 1L));
                    assertThat(migration.preview().pendingCleanup()).isOne();
                    assertThat(objects.get(stageA)).isEqualTo(replacement);
                    assertThat(migrationDeletes.get()).isOne();
                    Files.write(a, replacement);

                    long now = System.currentTimeMillis();
                    assertThat(deniedDelete.get()).isNull();
                    assertThat(sql.queryForObject("SELECT retry_at FROM s3_work_paths WHERE work_id=?", Long.class, aId))
                            .isLessThanOrEqualTo(now);
                    List<S3Paths> due = owner.read(s -> S3Paths.due(s, target.location(), now));
                    assertThat(due).doesNotContain(pendingA);

                    var sameBucket = new WorkStorageChanges(Map.of("unrelated.jpg", stage), Set.of(), Set.of(), Map.of());
                    WorkStorageCommit.publish(s3, target.location(), sameBucket, () -> {});
                    assertThat(objects.get("/" + target.bucket() + "/unrelated.jpg")).isEqualTo(replacement);
                    assertThat(migrationDeletes.get()).isOne();
                    var transactional = new WorkStorageChanges(Map.of("transactional.jpg", stage), Set.of(), Set.of(), Map.of());
                    var tx = new org.springframework.transaction.support.TransactionTemplate(
                            new org.springframework.jdbc.datasource.DataSourceTransactionManager(pool));
                    var collector = new CompletableFuture<Thread>();
                    awaitedCollect.set(collector);
                    tx.executeWithoutResult(status -> {
                        try { WorkStorageCommit.publish(s3, target.location(), transactional, () -> {}); }
                        catch (IOException failure) { throw new UncheckedIOException(failure); }
                    });
                    // A finished copy can be visible before the same collector processes the backlog.
                    assertThat(collector.get(10, TimeUnit.SECONDS).join(Duration.ofSeconds(10))).isTrue();
                    String transactionalKey = "/" + target.bucket() + "/transactional.jpg";
                    assertThat(objects.get(transactionalKey)).isEqualTo(replacement);
                    assertThat(sql.queryForObject("SELECT pending FROM s3_work_paths WHERE work_id=?", String.class,
                            S3Index.id(target.location(), "transactional.jpg"))).isEmpty();
                    assertThat(owner.<S3Paths>read(s -> S3Paths.find(s, "work_id", aId))).isEqualTo(pendingA);
                    assertThat(objects).containsKeys(stageA, namedA);
                    assertThat(migrationDeletes.get()).isOne();

                    ReflectionTestUtils.invokeMethod(storage, "configure", locations, remoteDefault);
                    loseCopyResponse.set(true);
                    ops.publishFiles(Map.of(c, stage), () -> addArtwork(sql, codec, c, 45));
                    var cRef = locations.find(c).orElseThrow();
                    String cId = S3Index.id(cRef.location(), cRef.key());
                    String stageC = "/" + oss.bucket() + "/" + owner.read(s -> S3Index.find(s, cId)).generation();
                    String namedC = "/" + oss.bucket() + "/" + WorkStoragePath.of(c, dir);
                    assertThat(objects).containsKeys(stageC, namedC);
                    missingAwsKey.set(true);
                    ReflectionTestUtils.invokeMethod(storage, "configure", locations, new MockEnvironment());
                    assertThat(migration.migrate("file:/"))
                            .isEqualTo(new WorkStorageMigration.Result(1, 1, 1, 0, 0, Map.of("MISSING_CREDENTIALS", 1L)));
                    assertThat(migration.migrate("file:/"))
                            .isEqualTo(new WorkStorageMigration.Result(0, 0, 1, 0, 0, Map.of("MISSING_CREDENTIALS", 1L)));
                    assertThat(c).hasBinaryContent(replacement);
                    assertThat(locations.find(c)).isEmpty();
                    assertThat(objects).doesNotContainKeys(stageC, namedC);
                    assertThat(owner.<S3Paths>read(s -> S3Paths.find(s, "work_id", cId))).isNull();
                    assertThat(objects).containsKeys(stageA, namedA);

                    deniedDelete.set(null);
                    missingAwsKey.set(false);
                    assertThat(migration.migrate("file:/")).isEqualTo(new WorkStorageMigration.Result(0, 0, 0, 0, 0, Map.of()));
                    assertThat(migration.preview().pendingCleanup()).isZero();
                    assertThat(owner.<S3Paths>read(s -> S3Paths.find(s, "work_id", aId))).isNull();
                    assertThat(owner.<S3Index.Entry>read(s -> S3Index.find(s, aId))).isNull();
                    assertThat(objects).doesNotContainKeys(stageA, namedA);
                    assertThat(migrationDeletes.get()).isEqualTo(2);
                    assertThat(a).hasBinaryContent(replacement);
                    assertThat(rejectCopies).isTrue();
                    assertThat(copyFailures.get()).isGreaterThanOrEqualTo(3);

                    selected.set(target);
                    ReflectionTestUtils.invokeMethod(storage, "configure", locations, remoteDefault);
                    ops.publishFiles(Map.of(interruptedPage, stage), () -> addArtwork(sql, codec, interruptedPage, 46));
                    var ref = locations.find(interruptedPage).orElseThrow();
                    interruptedId = S3Index.id(ref.location(), ref.key());
                    String generation = owner.read(s -> S3Index.find(s, interruptedId)).generation();
                    migrationSource.set("/" + target.bucket() + "/" + generation);
                    migrationDeletes.set(0);
                    var interrupted = new InternalError("interrupted before first DELETE");
                    Mockito.doThrow(interrupted).when(staging).forget(generation);
                    ReflectionTestUtils.invokeMethod(storage, "configure", locations, new MockEnvironment());
                    assertThatThrownBy(() -> migration.migrate("file:/")).isSameAs(interrupted);
                    assertThat(interruptedPage).hasBinaryContent(replacement);
                    assertThat(locations.find(interruptedPage)).isEmpty();
                    assertThat(migration.preview().pendingCleanup()).isOne();
                    var intent = owner.<S3Paths>read(s -> S3Paths.find(s, "work_id", interruptedId));
                    assertThat(intent.deleting() && intent.hostRetry()).isTrue();
                    assertThat(owner.<Boolean>transaction(s -> intent.claimDue(s, Long.MAX_VALUE - 1, Long.MAX_VALUE))).isFalse();
                    assertThat(migrationDeletes.get()).isZero();
                }
            }
            try (var owner = main.forOwner(plugin.id(), List.of());
                 var restarted = new S3Storage(selected::get, clients, owner, localized, Mockito.mock(S3MultipartUploads.class),
                         Mockito.mock(S3StagingJournal.class), dir.resolve("restarted-cache"), 30, () -> false);
                 var restartedContext = new AnnotationConfigApplicationContext()) {
                restartedContext.registerBean(WorkStorageProvider.class, () -> restarted);
                restartedContext.refresh();
                try (var loaded = open(storage, locations, restartedContext)) {
                    ReflectionTestUtils.invokeMethod(storage, "configure", locations, new MockEnvironment());
                    restarted.run();
                    assertThat(objects.get(migrationSource.get())).isEqualTo(replacement);
                    assertThat(migrationDeletes.get()).isZero();
                    assertThat(migration.preview().pendingCleanup()).isOne();

                    assertThat(migration.migrate("file:/")).isEqualTo(new WorkStorageMigration.Result(0, 0, 0, 0, 0, Map.of()));
                    assertThat(interruptedPage).hasBinaryContent(replacement);
                    assertThat(objects).doesNotContainKey(migrationSource.get());
                    assertThat(migrationDeletes.get()).isOne();
                    assertThat(owner.<S3Paths>read(s -> S3Paths.find(s, "work_id", interruptedId))).isNull();
                    assertThat(migration.preview().pendingCleanup()).isZero();

                    // Interrupt after committing the remote reference but before the host retires the local source.
                    rejectCopies.set(false);
                    ReflectionTestUtils.invokeMethod(storage, "configure", locations,
                            new MockEnvironment().withProperty("download.storage-location", S3Target.SELECTOR.toString()));
                    String destination = target.location().toASCIIString();
                    Path local = dir.resolve("42/42_p0.jpg");
                    assertThatThrownBy(() -> migration.migrate(destination, () -> false,
                            (works, files) -> { throw new java.util.concurrent.CancellationException(); }))
                            .isInstanceOf(java.util.concurrent.CancellationException.class);
                    var destinationRef = locations.find(local).orElseThrow();
                    var current = owner.read(s -> S3Index.find(s, S3Index.id(destinationRef.location(), destinationRef.key())));
                    try (var input = storage.open(destinationRef)) {
                        assertThat(input.readAllBytes()).isEqualTo(trusted);
                    }
                    deniedGet.set("/" + target.bucket() + "/" + current.generation());
                    assertThat(storage.stat(destinationRef)).isPresent();
                    try (var input = storage.open(destinationRef)) {
                        assertThat(input.readAllBytes()).isEqualTo(trusted);
                    }
                    assertThat(deniedGets).hasValue(0);
                    var blocked = migration.migrate(destination);
                    assertThat(blocked.cleanupReasons()).containsExactlyEntriesOf(Map.of("ACCESS_DENIED", 1L));
                    assertThat(blocked.pendingCleanup()).isOne();
                    assertThat(deniedGets.get()).isPositive();
                    assertThat(locations.find(local)).contains(destinationRef);
                    assertThat(local).hasBinaryContent(trusted);
                    deniedGet.set(null);
                    assertThat(migration.migrate(destination).pendingCleanup()).isZero();
                    assertThat(local).doesNotExist();
                }
            }
        } finally {
            server.stop(0);
            if (previousData == null) System.clearProperty(RuntimeFiles.DATA_DIR_PROPERTY);
            else System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, previousData);
        }
    }

    private static void addArtwork(JdbcTemplate sql, PathPrefixCodec codec, Path page, long id) {
        sql.update("INSERT INTO artworks(artwork_id,title,folder,count,extensions,time) VALUES(?,'work',?,1,'jpg',?)",
                id, codec.encode(page.getParent().toString()), 100 + id);
        sql.update("INSERT INTO artwork_file_names VALUES(?,0,?)", id, id + "_p0");
    }

    private static Loaded open(WorkStorageLocations locations, AnnotationConfigApplicationContext child) {
        return open(WorkStorageTestFixture.local(), locations, child);
    }

    private static Loaded open(WorkStorage storage, WorkStorageLocations locations, AnnotationConfigApplicationContext child) {
        ReflectionTestUtils.invokeMethod(storage, "configure", locations, new MockEnvironment()
                .withProperty("download.storage-location", "s3://storage-s3"));
        var calls = new ExternalCapabilityInvocationRegistry();
        var registrar = new PluginCapabilityContributionRegistrar(List.of(), List.of(), List.of(new WorkStorageCapabilityAdapter(storage, calls)), calls);
        var owner = registrar.allocateOwner("storage-s3", "storage-s3", 1);
        registrar.prepareInto(owner, child);
        return new Loaded(storage, registrar, registrar.publish(owner));
    }

    private static void xml(HttpExchange x, String document) throws IOException {
        byte[] bytes = document.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        x.getResponseHeaders().set("Content-Type", "application/xml");
        x.sendResponseHeaders(200, bytes.length);
        x.getResponseBody().write(bytes);
    }

    private static void serve(HttpExchange x, Map<String,byte[]> objects, Map<String,Map<String,String>> owners) throws IOException {
        try (x) {
            String key = x.getRequestURI().getPath();
            String tag = "\"" + Integer.toHexString(Arrays.hashCode(objects.get(key))) + "\"";
            x.getResponseHeaders().set("ETag", tag);
            if (x.getRequestHeaders().getFirst("Authorization") == null) { x.sendResponseHeaders(403,-1); return; }
            String query = Objects.toString(x.getRequestURI().getRawQuery(), "");
            String copySource = x.getRequestHeaders().getFirst("x-amz-copy-source");
            if (copySource != null && !copySource.startsWith("/")) copySource = "/" + copySource;
            var metadata = new HashMap<String,String>();
            x.getRequestHeaders().forEach((k, v) -> {
                if (k.toLowerCase(Locale.ROOT).startsWith("x-amz-meta-")) metadata.put(k.toLowerCase(Locale.ROOT), v.getFirst());
            });
            if (query.startsWith("uploads") && x.getRequestMethod().equals("POST")) {
                owners.put(key + "#upload", metadata);
                xml(x, "<InitiateMultipartUploadResult><UploadId>test-upload</UploadId></InitiateMultipartUploadResult>");
                return;
            }
            if (query.contains("partNumber=")) {
                String number = java.util.regex.Pattern.compile("partNumber=(\\d+)").matcher(query).results()
                        .map(m -> m.group(1)).findFirst().orElseThrow();
                if (copySource != null) {
                    var range = x.getRequestHeaders().getFirst("x-amz-copy-source-range").substring(6).split("-");
                    objects.put(key + "#" + number, Arrays.copyOfRange(objects.get(copySource),
                            Integer.parseInt(range[0]), Integer.parseInt(range[1]) + 1));
                    xml(x, "<CopyPartResult><ETag>" + tag + "</ETag></CopyPartResult>");
                    return;
                }
                objects.put(key + "#" + number, x.getRequestBody().readAllBytes());
                x.sendResponseHeaders(200, -1);
                return;
            }
            if (query.contains("uploadId=") && x.getRequestMethod().equals("POST")) {
                var body = new ByteArrayOutputStream();
                for (int n = 1; objects.containsKey(key + "#" + n); n++) body.write(objects.remove(key + "#" + n));
                objects.put(key, body.toByteArray());
                owners.put(key, owners.remove(key + "#upload"));
                xml(x, "<CompleteMultipartUploadResult><ETag>" + tag + "</ETag></CompleteMultipartUploadResult>");
                return;
            }
            switch (x.getRequestMethod()) {
                case "PUT" -> {
                    if (copySource == null) {
                        objects.put(key, x.getRequestBody().readAllBytes());
                        x.sendResponseHeaders(200,-1);
                    } else {
                        if ("*".equals(x.getRequestHeaders().getFirst("If-None-Match")) && objects.containsKey(key)) {
                            x.sendResponseHeaders(412, -1); return;
                        }
                        objects.put(key, objects.get(copySource).clone());
                        owners.put(key, metadata);
                        xml(x, "<CopyObjectResult><ETag>" + tag + "</ETag></CopyObjectResult>");
                    }
                }
                case "DELETE" -> {
                    String expected = x.getRequestHeaders().getFirst("If-Match");
                    if (expected != null && !expected.equals(tag)) { x.sendResponseHeaders(412, -1); return; }
                    objects.remove(key); owners.remove(key); x.sendResponseHeaders(204,-1);
                }
                case "HEAD", "GET" -> {
                    byte[] bytes = objects.get(key);
                    if (bytes == null) { x.sendResponseHeaders(404,-1); return; }
                    owners.getOrDefault(key, Map.of()).forEach(x.getResponseHeaders()::set);
                    if (x.getRequestMethod().equals("HEAD")) {
                        x.getResponseHeaders().set("Content-Length",Integer.toString(bytes.length));
                        x.sendResponseHeaders(200,-1);
                    } else {
                        String requestedRange = x.getRequestHeaders().getFirst("Range");
                        String ifMatch = x.getRequestHeaders().getFirst("If-Match");
                        if ((ifMatch != null || requestedRange != null) && !tag.equals(ifMatch)) {
                            x.sendResponseHeaders(412, -1);
                            return;
                        }
                        if (requestedRange == null) {
                            x.sendResponseHeaders(200, bytes.length);
                            x.getResponseBody().write(bytes);
                            return;
                        }
                        String[] range = requestedRange.substring(6).split("-");
                        int start=Integer.parseInt(range[0]), end=Integer.parseInt(range[1]);
                        x.getResponseHeaders().set("Content-Range","bytes " + start + "-" + end + "/" + bytes.length);
                        x.sendResponseHeaders(206,end-start+1);
                        x.getResponseBody().write(bytes,start,end-start+1);
                    }
                }
                default -> x.sendResponseHeaders(405,-1);
            }
        }
    }
}
