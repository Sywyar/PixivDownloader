package top.sywyar.pixivdownload.schedule.execution;

import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.core.db.MainDatabase;
import top.sywyar.pixivdownload.schedule.batch.PacketStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.core.task.TaskExecutor;
import top.sywyar.pixivdownload.core.work.service.DownloadPathAction;
import top.sywyar.pixivdownload.core.work.service.DownloadPathPlan;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import top.sywyar.pixivdownload.config.OutboundProxySettings;
import top.sywyar.pixivdownload.core.schedule.ScheduledTaskStore;
import top.sywyar.pixivdownload.core.web.AcquisitionCredentialsFilter;
import top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity;
import top.sywyar.pixivdownload.core.schedule.capability.ScheduleCapabilityPublication;
import top.sywyar.pixivdownload.core.schedule.capability.ScheduleCapabilityRegistry;
import top.sywyar.pixivdownload.core.schedule.capability.ScheduleCapabilityRegistryTestAccess;
import top.sywyar.pixivdownload.core.schedule.capability.ScheduleOwnerBundle;
import top.sywyar.pixivdownload.plugin.api.contract.InputFieldException;
import top.sywyar.pixivdownload.plugin.api.schedule.capability.ScheduleCapabilityOwner;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialBindResult;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialContext;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialHandle;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialPolicy;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialProbeResult;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialRequirement;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionPlan;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledFailure;
import top.sywyar.pixivdownload.plugin.api.schedule.guard.ScheduledGuardBinding;
import top.sywyar.pixivdownload.plugin.api.schedule.guard.ScheduledGuardDecision;
import top.sywyar.pixivdownload.plugin.api.schedule.guard.ScheduledGuardPoint;
import top.sywyar.pixivdownload.plugin.api.schedule.guard.ScheduledGuardResult;
import top.sywyar.pixivdownload.plugin.api.schedule.network.ScheduledNetworkRoute;
import top.sywyar.pixivdownload.plugin.api.schedule.source.*;
import top.sywyar.pixivdownload.plugin.api.schedule.work.*;
import top.sywyar.pixivdownload.schedule.*;
import top.sywyar.pixivdownload.schedule.batch.ManualBatchService;
import top.sywyar.pixivdownload.schedule.persistence.ScheduleWorkPersistenceCodec;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("独立手动批次的真实引擎与生命周期")
class ManualBatchServiceTest extends ScheduleExecutionEngineTestSupport {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory;
    private final DownloadConfig downloadConfig = new DownloadConfig();
    private javax.sql.DataSource queueTestSource;
    private boolean spyDatabase;
    private boolean migrateExistingDatabase;
    private com.zaxxer.hikari.HikariDataSource sqlite;

    javax.sql.DataSource dataSource() {
        String url = "jdbc:sqlite:" + directory.resolve("queue.db") + "?foreign_keys=on";
        // 迁移前后必须重新打开文件，普通用例只在本次测试内共享连接池。
        if (migrateExistingDatabase) return new org.springframework.jdbc.datasource.DriverManagerDataSource(url);
        if (sqlite == null) {
            var source = new org.sqlite.SQLiteDataSource();
            source.setUrl(url);
            var config = new com.zaxxer.hikari.HikariConfig();
            config.setDataSource(source);
            config.setMinimumIdle(1);
            config.setMaximumPoolSize(top.sywyar.pixivdownload.core.db.DatabasePoolProperties.MINIMUM_POOL_SIZE);
            sqlite = top.sywyar.pixivdownload.core.db.provider.DatabaseConnectionPool.create(config);
        }
        return sqlite;
    }

    @org.junit.jupiter.api.AfterEach
    void closeSqlite() {
        if (sqlite != null) sqlite.close();
    }

    private record Fixture(ManualBatchService service, String token, AtomicInteger probes, ScheduledCredentialPolicy policy,
                           ScheduleCapabilityRegistry registry, ScheduleCapabilityPublication workPublication,
                           top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary library,
                           org.springframework.jdbc.core.JdbcTemplate jdbc, MainDatabase database) {}

    private Fixture service(ScheduledSourceExecutor source, ScheduledWorkExecutor work) {
        return service(source, work, false);
    }

    private Fixture service(ScheduledSourceExecutor source, ScheduledWorkExecutor work, boolean separateWorkOwner) {
        return service(source, work, separateWorkOwner, false, context -> ScheduledGuardDecision.proceed());
    }

    private Fixture service(ScheduledSourceExecutor source, ScheduledWorkExecutor work, boolean separateWorkOwner,
                            boolean fixed, Guard guardDecision) {
        return service(source, work, separateWorkOwner, fixed, guardDecision, """
                {"type":"object","examples":[{}],"properties":{"works":{"type":"array","maxItems":3}},
                 "x-packet-items":{"array":"/works","workType":"fixture-work","id":"/id"}}
                """);
    }

    private Fixture service(ScheduledSourceExecutor source, ScheduledWorkExecutor work, boolean separateWorkOwner,
                            boolean fixed, Guard guardDecision, String inputSchema) {
        return service(source, work, separateWorkOwner, fixed, guardDecision, inputSchema, new SyncTaskExecutor());
    }

    private Fixture service(ScheduledSourceExecutor source, ScheduledWorkExecutor work, boolean separateWorkOwner,
                            boolean fixed, Guard guardDecision, String inputSchema, TaskExecutor workers) {
        var registry = new ScheduleCapabilityRegistry();
        var probes = new AtomicInteger();
        ScheduledCredentialPolicy policy = spy(new ScheduledCredentialPolicy() {
            @Override public boolean isBindingFixed(String sourceType, String definitionJson) {
                return fixed && SOURCE.equals(sourceType) && "{}".equals(definitionJson);
            }
            @Override public String policyId() { return POLICY; }
            @Override public ScheduledCredentialProbeResult probe(ScheduledCredentialContext context) {
                probes.incrementAndGet();
                return ScheduledCredentialProbeResult.valid("account-1");
            }
        });
        var bundle = bindingBundle(new ScheduleCapabilityOwner("fixture", "fixture-package", 1), source, work,
                policy, guard(guardDecision));
        var descriptor = bundle.sourceDescriptors().getFirst();
        var explicit = new ScheduledSourceDescriptor(descriptor.sourceType(), descriptor.legacyAliases(), descriptor.definitionSchema(),
                descriptor.definitionVersion(), descriptor.presentation(), descriptor.acquisitionModes(), descriptor.possibleWorkTypes(),
                descriptor.credentialPolicyIds(), descriptor.guardIds(), descriptor.frontend(), inputSchema);
        var sourcePublication = ScheduleCapabilityRegistryTestAccess.publish(registry, ScheduleOwnerBundle.prepare(
                bundle.owner(), List.of(explicit), bundle.sourceExecutors(), separateWorkOwner ? List.of() : List.of(work),
                bundle.credentialPolicies(), bundle.guards()));
        var workPublication = separateWorkOwner ? publishWork(registry, 1, work) : sourcePublication;
        var json = JsonMapper.builder().build();
        var ds = queueTestSource == null ? dataSource() : queueTestSource;
        var registrySchema = top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry.forBuiltInPlugins();
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
        top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.initializer(jdbc, registrySchema.contributions(),
                registrySchema.mergedSchema(), top.sywyar.pixivdownload.i18n.TestI18nBeans.appMessages(), event -> {}).initialize();
        var database = top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.main(ds);
        if (spyDatabase) database = spy(database);
        var store = new PacketStore(database, json);
        var keys = mock(top.sywyar.pixivdownload.setup.ProgramKeyService.class, call ->
                call.getMethod().getName().equals("backgroundIdentity") ? call.getArgument(0) : RETURNS_DEFAULTS.answer(call));
        var library = mock(top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.class);
        var service = new ManualBatchService(registry, mock(ScheduledTaskStore.class), new ScheduleRunState(),
                mock(TransactionTemplate.class), new ScheduleConfig(), new ScheduleWorkPersistenceCodec(json),
                new ScheduleNetworkRouteResolver(mock(OutboundProxySettings.class)), workers,
                new ScheduleWorkConcurrencyLimiter(), store, library, keys, json, () -> true, downloadConfig);
        service.start();
        service.queuePaused(false);
        return new Fixture(service, activationToken(registry), probes, policy, registry, workPublication, library, jdbc, database);
    }

    @Test
    @DisplayName("满容量队列重启后保留总数与分组，只有未完成的下载包参与成员查询")
    void measureInactiveQueue() throws Exception {
        String sample = System.getProperty("packet.capacity.sample");
        int size = sample == null ? PacketStore.MAX_PACKETS : Integer.parseInt(sample);
        assertThat(size).isBetween(1, PacketStore.MAX_PACKETS);
        var fixture = service(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            service.queuePaused(true);
            var seed = service.create(request(fixture.token(), "shared"), null);
            service.stop();
            var jdbc = fixture.jdbc();
            var header = jdbc.queryForObject("SELECT state_json FROM download_packets WHERE packet_id=?", String.class, seed.id().toString());
            var json = JsonMapper.shared();
            jdbc.execute("DELETE FROM download_packets");
            jdbc.execute("DELETE FROM download_packet_selection");
            var rows = new java.util.ArrayList<Object[]>();
            var keys = new java.util.ArrayList<Object[]>();
            for (int i = 0; i < size; i++) {
                var id = java.util.UUID.randomUUID().toString();
                var h = (tools.jackson.databind.node.ObjectNode) json.readTree(header);
                boolean pending = i % 16 == 0;
                h.put("id", id).put("state", pending ? "PAUSED" : "COMPLETED").put("discoveryComplete", !pending);
                rows.add(new Object[]{id, h.toString()});
                keys.add(new Object[]{id, WORK, "shared", "signature"});
            }
            new TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()))
                    .executeWithoutResult(ignored -> {
                        jdbc.batchUpdate("INSERT INTO download_packets(packet_id,definition_json,presentation_json,state_json) VALUES(?,'{}','{}',?)", rows);
                        jdbc.batchUpdate("INSERT INTO download_packet_selection(packet_id,work_type,work_id,signature,ordinal) VALUES(?,?,?,?,0)", keys);
                    });
            rows.clear(); keys.clear();
            // 只有显式采样才在加载前后测量堆占用，常规回归不请求 GC。
            long before = sample == null ? 0 : liveHeap();
            long start = System.nanoTime();
            service.start();
            long loaded = System.nanoTime();
            assertThat(service.queue(0, 100, null).capacityUsed()).isEqualTo(size);
            long firstPage = System.nanoTime();
            long after = sample == null ? 0 : liveHeap();
            long page = System.nanoTime();
            int queries = 10;
            for (int i = 0; i < queries; i++) assertThat(service.groups(0, 100, false, null).total()).isEqualTo(size);
            long queried = System.nanoTime();
            var selection = List.of(new ScheduledWorkKey(WORK, "shared"));
            for (int i = 0; i < queries; i++) assertThat(service.membership(selection, null)).hasSize((size + 15) / 16);
            if (sample != null) {
                System.out.printf(java.util.Locale.ROOT, "PACKET_SAMPLE size=%d retainedBytes=%d loadMs=%.2f firstPageMs=%.2f groupMeanMs=%.2f membershipMeanMs=%.2f%n",
                        size, after - before, (loaded - start) / 1e6, (firstPage - loaded) / 1e6,
                        (queried - page) / 1e6 / queries, (System.nanoTime() - queried) / 1e6 / queries);
            }
        } finally { service.stop(); }
    }

    private static long liveHeap() throws InterruptedException {
        for (int i = 0; i < 3; i++) { System.gc(); Thread.sleep(150); }
        return java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    @Test
    @DisplayName("批量入队后按组分页，核验容量限制和程序间可见范围")
    void queueGroupsAndCapacity() throws Exception {
        exerciseQueueGroups(300);
    }

    final void exerciseQueueGroups(int count) throws Exception {
        var reader = Thread.currentThread();
        var borrows = new AtomicInteger();
        queueTestSource = new org.springframework.jdbc.datasource.DelegatingDataSource(dataSource()) {
            @Override public java.sql.Connection getConnection() throws java.sql.SQLException {
                if (Thread.currentThread() == reader) borrows.incrementAndGet();
                return super.getConnection();
            }
        };
        var release = new CountDownLatch(1);
        var fixture = service(sourceExecutor(1, context -> {
            try { release.await(); }
            catch (InterruptedException interrupted) { throw ScheduledExecutionException.cancelled(); }
            for (var row : JsonMapper.shared().readTree(context.task().definitionJson()).path("works"))
                context.workSink().submit(work(row.path("id").asString()));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var auto = new ManualBatchService.EnqueuePolicy(true, true, null);
        var candidate = new ManualBatchService.EnqueuePolicy(false, false, null);
        try {
            var initial = service.queue(0, 1, null);
            assertThat(downloadConfig.getPacketCapacity()).isEqualTo(DownloadConfig.DEFAULT_PACKET_RETENTION.capacity());
            assertThat(downloadConfig.isPacketAutoReclaim()).isEqualTo(DownloadConfig.DEFAULT_PACKET_RETENTION.autoReclaim());
            downloadConfig.applyPacketRetention(new DownloadConfig.PacketRetention(512, true));
            service.settings(new PacketStore.Settings(1, 0));
            assertThatThrownBy(() -> downloadConfig.setPacketCapacity(initial.maxCapacity() + 1))
                    .isInstanceOf(IllegalArgumentException.class);
            var mvc = http(fixture);
            String settings = "/api/download/batches/queue/settings";
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(settings)
                            .contentType("application/json").content("{\"concurrency\":1,\"intervalMs\":0}"))
                    .andExpect(status().isNoContent());
            assertThat(downloadConfig.isPacketAutoReclaim()).isTrue();
            assertThat(downloadConfig.getPacketCapacity()).isEqualTo(512);
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(settings)
                            .contentType("application/json").content("{\"concurrency\":1,\"intervalMs\":0,\"capacity\":0}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("/capacity"));
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(settings)
                            .contentType("application/json").content("{\"concurrency\":1,\"intervalMs\":0,\"autoReclaim\":true}"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("/autoReclaim"));
            assertThat(JsonMapper.shared().valueToTree(initial.settings()).propertyNames()).containsExactlyInAnyOrder("concurrency", "intervalMs");
            for (int i = 0; i < count; i++)
                service.enqueue(request(fixture.token(), "item-" + i), "fixture-secret", null, auto);
            var groups = service.groups(0, 1, false, null);
            assertThat(groups.total()).isOne();
            var group = groups.rows().getFirst();
            assertThat(group.autoGroup()).isTrue();
            assertThat(group.packetCount()).isEqualTo(count);
            assertThat(group.total()).isEqualTo(count);
            assertThat(group.state()).isEqualTo(ManualBatchService.State.RUNNING);
            var other = new ProgramIdentity(java.util.UUID.randomUUID(), java.util.Set.of());
            assertThat(service.groups(0, 100, false, other).rows()).isEmpty();
            assertThat(service.queue(0, 1, other).capacityUsed()).isNull();
            assertThatThrownBy(() -> service.groupPackets(group.id(), 0, 1, other)).hasMessage("batch.not-found");
            var members = service.groupPackets(group.id(), count - 3, 2, null);
            var items = service.groupItems(group.id(), count - 3, 2, true, ManualBatchService.WorkCategory.PENDING, false, null);
            assertThat(items.items()).extracting(i -> i.packetId()).containsExactlyElementsOf(members.packets().stream()
                    .map(ManualBatchService.View::id).toList());
            assertThat(items.items()).extracting(i -> i.key().id()).containsExactly("item-" + (count-3), "item-" + (count-2));
            borrows.set(0);
            var exported = service.groupItems(group.id(), count - 3, 2, false, null, true, null);
            assertThat(borrows.get()).as("only the two packets on this page need a database read").isLessThanOrEqualTo(2);
            assertThat(exported.total()).isEqualTo(count);
            assertThat(exported.items()).isEqualTo(items.items());
            var removed = members.packets().getLast();
            service.item(removed.id(), work("item-" + (count-2)).key(), ManualBatchService.ItemAction.DELETE, null);
            var hidden = service.groupItems(group.id(), count - 3, 2, false, null, true, null);
            assertThat(hidden.total()).isEqualTo(count);
            assertThat(hidden.items()).containsExactly(exported.items().getFirst());
            assertThat(service.groupItems(group.id(), count - 1, 1, false, null, true, null).items())
                    .extracting(i -> i.key().id()).containsExactly("item-" + (count-1));
            var draft = service.enqueue(request(fixture.token(), "manual"), "fixture-secret", null, candidate).packet();
            service.submitCandidates(null, List.of(new ManualBatchService.CandidateStamp(draft.id(), draft.candidateRevision())), false);
            service.enqueue(request(fixture.token()), "fixture-secret", null, auto);
            var another = service.enqueue(request(fixture.token(), "other"), "separate-secret", null, auto).packet();
            assertThat(another.submissionGroup()).isEqualTo(group.id());
            var changed = new ManualBatchService.Request("changed", SOURCE, fixture.token(),
                    "{\"works\":[{\"id\":\"filtered\"}],\"filters\":{\"one\":true}}", null);
            assertThat(service.enqueue(changed, null, null, auto).packet().submissionGroup()).isNotEqualTo(group.id());
            downloadConfig.applyPacketRetention(new DownloadConfig.PacketRetention(1, false));
            service.settings(new PacketStore.Settings(1, 0));
            assertThatThrownBy(() -> service.enqueue(request(fixture.token(), "overflow"), "fixture-secret", null, auto))
                    .hasMessage("batch.capacity-exceeded");
            release.countDown();
            service.stop();
            service.start();
            assertThat(service.queue(0, 1, null).capacityUsed()).isEqualTo(count + 4);
            assertThat(downloadConfig.getPacketCapacity()).isOne();
            var restored = service.groups(0, 10, false, null).rows().stream().filter(row -> row.id().equals(group.id())).findFirst().orElseThrow();
            mvc.perform(post("/api/download/batches/groups/" + group.id() + "/cancel").param("expectedMembers", restored.memberSnapshot()))
                    .andExpect(status().isOk());
            borrows.set(0);
            var cancelled = service.groups(0, 10, false, null).rows().stream().filter(row -> row.id().equals(group.id())).findFirst().orElseThrow();
            assertThat(borrows).as("refreshing a cancelled group does not reload every selection").hasValue(0);
            assertThat(cancelled.cancelled()).isPositive();
            assertThat(cancelled.total()).isEqualTo(restored.total());
            service.stop();
            service.start();
            assertThat(service.groups(0, 10, false, null).rows()).contains(cancelled);
        } finally { release.countDown(); service.stop(); }
    }

    @Test
    void exportRevisionChangesWhenReclamationReplacesTheFirstMemberWithoutChangingTotal() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var fixture = service(sourceExecutor(1, ctx -> {
            if ("1".equals(JsonMapper.shared().readTree(ctx.task().definitionJson()).at("/works/0/id").asString())) {
                started.countDown();
                awaitGate(release);
                ctx.workSink().completeLocally(work("1"), ScheduledWorkResult.alreadyCompleted());
            } else {
                try { assertThat(finish.await(60, TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException interrupted) { throw ScheduledExecutionException.cancelled(); }
            }
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var auto = new ManualBatchService.EnqueuePolicy(true, true, null);
        try {
            downloadConfig.applyPacketRetention(new DownloadConfig.PacketRetention(68, true));
            service.settings(new PacketStore.Settings(1, 0));
            var group = service.enqueue(request(fixture.token(), "1"), "fixture-secret", null, auto).packet().id();
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            service.enqueue(request(fixture.token(), "2", "3"), "fixture-secret", null, auto);
            release.countDown();
            awaitCompleted(service, group);
            for (int i = 4; i <= 201; i += 3)
                service.enqueue(request(fixture.token(), "" + i, "" + (i + 1), "" + (i + 2)), "fixture-secret", null, auto);
            String path = "/api/download/batches/groups/" + group + "/items";
            var first = exportPage(fixture, path, 0);
            var last = exportPage(fixture, path, 200);
            var appended = service.enqueue(request(fixture.token(), "202"), "fixture-secret", null, auto).packet();
            assertThat(appended.submissionGroup()).isEqualTo(group);
            assertThatThrownBy(() -> service.get(group)).hasMessage("batch.not-found");
            var changed = exportPage(fixture, path, 200);
            assertThat(last.at("/items/0/key/id").asString()).isEqualTo("201");
            assertThat(changed.at("/items/0/key/id").asString()).isEqualTo("202");
            assertExportRevisions(first, last, changed);
        } finally {
            release.countDown();
            finish.countDown();
            service.stop();
        }
    }

    @Test
    void exportRevisionChangesWhenACandidateLosesAndGainsOneWork() throws Exception {
        var fixture = service(sourceExecutor(1, ctx -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(ctx -> ScheduledWorkResult.completed()), false, false, context -> ScheduledGuardDecision.proceed(), """
                {"type":"object","examples":[{}],"properties":{"works":{"type":"array","maxItems":201}},
                 "x-packet-items":{"array":"/works","workType":"fixture-work","id":"/id"}}
                """);
        var service = fixture.service();
        var draft = new ManualBatchService.EnqueuePolicy(false, false, null);
        try {
            String[] works = java.util.stream.IntStream.rangeClosed(1, 201).mapToObj(Integer::toString).toArray(String[]::new);
            var id = service.enqueue(request(fixture.token(), works), null, null, draft).packet().id();
            String path = "/api/download/batches/" + id + "/items";
            var first = exportPage(fixture, path, 0);
            var last = exportPage(fixture, path, 200);
            service.item(id, work("1").key(), ManualBatchService.ItemAction.DELETE, null);
            assertThat(service.enqueue(request(fixture.token(), "202"), null, null, draft).packet().id()).isEqualTo(id);
            var changed = exportPage(fixture, path, 200);
            assertThat(last.at("/candidateWorks/0/id").asString()).isEqualTo("201");
            assertThat(changed.at("/candidateWorks/0/id").asString()).isEqualTo("202");
            assertExportRevisions(first, last, changed);
        } finally { service.stop(); }
    }

    private tools.jackson.databind.JsonNode exportPage(Fixture fixture, String path, int offset) throws Exception {
        var result = http(fixture).perform(get(path).param("exportOrder", "true").param("limit", "200").param("offset", "" + offset))
                .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(201)).andReturn();
        return JsonMapper.shared().readTree(result.getResponse().getContentAsByteArray());
    }

    private static void assertExportRevisions(tools.jackson.databind.JsonNode first, tools.jackson.databind.JsonNode last,
                                              tools.jackson.databind.JsonNode changed) {
        String key = "/exportInfo/revision";
        String revision = first.at(key).asString("");
        assertThat(revision).matches("[0-9a-f]{64}").isEqualTo(last.at(key).asString(""));
        assertThat(changed.at(key).asString("")).matches("[0-9a-f]{64}").isNotEqualTo(revision);
    }

    @Test
    void exportPositionsSurviveDiscoveryRepeatedKeysRemovalAndRestart() throws Exception {
        var entered = new CountDownLatch(1);
        var discover = new CountDownLatch(1);
        var published = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var fixture = service(sourceExecutor(1, ctx -> {
            entered.countDown();
            awaitGate(discover);
            ctx.workSink().completeLocally(work("shared"), ScheduledWorkResult.alreadyCompleted());
            published.countDown();
            awaitGate(finish);
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var auto = new ManualBatchService.EnqueuePolicy(true, true, null);
        try {
            service.settings(new PacketStore.Settings(1, 0));
            var first = service.enqueue(request(fixture.token(), "shared", "hidden"), "fixture-secret", null, auto).packet();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var group = first.submissionGroup();
            assertThat(service.groupItems(group, 0, 10, false, null, true, null).total()).isEqualTo(2);
            discover.countDown();
            assertThat(published.await(10, TimeUnit.SECONDS)).isTrue();
            var next = service.enqueue(request(fixture.token(), "shared"), "fixture-secret", null, auto).packet();
            var active = service.groupItems(group, 0, 10, false, null, true, null);
            assertThat(active.total()).isEqualTo(3);
            assertThat(active.items()).extracting(i -> i.packetId()).containsExactly(first.id(), first.id(), next.id());
            finish.countDown();
            awaitCompleted(service, next.id());
            var done = service.groupItems(group, 0, 10, false, null, true, null);
            assertThat(done.total()).isEqualTo(3);
            assertThat(done.items()).extracting(i -> i.key().id()).containsExactly("shared", "shared");
            assertThat(done.items()).extracting(i -> i.packetId()).containsExactly(first.id(), next.id());
            service.item(first.id(), work("shared").key(), ManualBatchService.ItemAction.DELETE, null);
            service.stop();
            service.start();
            var empty = service.groupItems(group, 0, 2, false, null, true, null);
            assertThat(empty.total()).isEqualTo(3);
            assertThat(empty.items()).isEmpty();
            var last = service.groupItems(group, 2, 1, false, null, true, null);
            assertThat(last.items()).extracting(i -> i.packetId()).containsExactly(next.id());
            assertThat(service.groupItems(group, 0, 10, false, null, false, null).total()).isOne();
        } finally {
            discover.countDown();
            finish.countDown();
            service.stop();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void enqueueHonoursIdleStartWhenPaused(boolean whenIdle) throws Exception {
        var attempts = new AtomicInteger();
        var fixture = service(sourceExecutor(1, ctx -> {
            ctx.workSink().submit(work("101"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> { attempts.incrementAndGet(); return ScheduledWorkResult.completed(); }));
        var service = fixture.service();
        try {
            service.queuePaused(true);
            http(fixture).perform(enqueueRequest(fixture, java.util.UUID.randomUUID(), "101")
                            .param("whenIdle", Boolean.toString(whenIdle)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.added").value(1));
            var queue = service.queue(0, 10, null);
            assertThat(queue.paused()).isEqualTo(!whenIdle);
            if (whenIdle) awaitCompleted(service, queue.packets().getFirst().id());
            else assertThat(queue.candidates()).hasSize(1);
            assertThat(attempts.get()).isEqualTo(whenIdle ? 1 : 0);
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"paused", "candidate", "earlier", "other-owner", "other-definition"})
    void reclaimProtectsWholeSourcesUntilDiscovery(String scenario) throws Exception {
        var attempts = new AtomicInteger();
        var fixture = service(sourceExecutor(1, ctx -> {
            ctx.workSink().submit(work("101"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> { attempts.incrementAndGet(); return ScheduledWorkResult.completed(); }));
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            String credential = durableCredential(fixture);
            service.queuePaused(true);
            service.settings(new PacketStore.Settings(1, 0));
            var first = service.create(request(fixture.token()), credential);
            boolean candidate = scenario.equals("candidate");
            var other = new ManualBatchService.Request("Other", SOURCE, fixture.token(),
                    scenario.equals("other-definition") ? "{\"filters\":{\"one\":true}}" : "{}", null);
            var owner = scenario.equals("other-owner") ? new ProgramIdentity(java.util.UUID.randomUUID(),
                    java.util.Set.of("core:batches.create", "fixture:batches.execute")) : null;
            var second = candidate ? service.enqueue(other, credential, null,
                    new ManualBatchService.EnqueuePolicy(false, false, null)).packet() : service.create(other, credential, owner);
            if (!candidate) service.stop(second.id(), true);
            service.queuePaused(false);
            awaitCompleted(service, first.id());
            assertThat(fixture.jdbc().queryForObject("SELECT COUNT(*) FROM download_packet_items WHERE packet_id=?",
                    Integer.class, second.id().toString())).isZero();
            String success = "SELECT success_time FROM download_packet_items WHERE packet_id=?";
            assertThat(fixture.jdbc().queryForObject(success, Long.class, first.id().toString())).isGreaterThanOrEqualTo(second.createdTime());
            if (scenario.equals("earlier")) fixture.jdbc().update("UPDATE download_packet_items SET success_time=? WHERE packet_id=?",
                    second.createdTime() - 1, first.id().toString());
            downloadConfig.applyPacketRetention(new DownloadConfig.PacketRetention(2, true));
            var submission = java.util.UUID.randomUUID();
            if (candidate || scenario.equals("paused")) {
                mvc.perform(enqueueRequest(fixture, submission, "202")).andExpect(status().isConflict())
                        .andExpect(jsonPath("$.code").value("batch.capacity-exceeded"));
                mvc.perform(get("/api/download/batches/queue/receipts/" + submission)).andExpect(status().isNoContent());
                assertThat(service.get(first.id()).state()).isEqualTo(ManualBatchService.State.COMPLETED);
                if (candidate) service.submitCandidates(null,
                        List.of(new ManualBatchService.CandidateStamp(second.id(), second.candidateRevision())), false);
                else service.resume(second.id(), false);
                awaitCompleted(service, second.id());
                assertThat(service.get(second.id()).skipped()).isOne();
                assertThat(attempts.get()).isOne();
            }
            mvc.perform(enqueueRequest(fixture, submission, "202")).andExpect(status().isOk());
            assertThatThrownBy(() -> service.get(first.id())).hasMessage("batch.not-found");
        } finally { service.stop(); }
    }

    @Test
    void reclaimPreservesReusableSuccessAndRollsBackFailedAdmission() throws Exception {
        var fixture = service(sourceExecutor(1, context -> {
            for (var row : JsonMapper.shared().readTree(context.task().definitionJson()).path("works"))
                context.workSink().submit(work(row.path("id").asString()));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            var saved = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of("fixture-secret"));
            when(fixture.library().enabledSelections()).thenReturn(List.of(
                    new top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.Selection("primary", saved)));
            when(fixture.library().resolve(List.of("primary"))).thenReturn(saved);
            var first = service.create(request(fixture.token(), "shared"), "fixture-secret");
            awaitCompleted(service, first.id());
            service.queuePaused(true);
            var second = service.create(request(fixture.token(), "shared"), "fixture-secret");
            var membership = service.membership(List.of(work("shared").key()), null);
            fixture.jdbc().update("UPDATE download_packet_items SET success_time=? WHERE packet_id=?", second.createdTime(), first.id().toString());
            downloadConfig.applyPacketRetention(new DownloadConfig.PacketRetention(2, true));
            service.settings(new PacketStore.Settings(1, 0));
            assertThatThrownBy(() -> service.create(request(fixture.token(), "new"), "fixture-secret")).hasMessage("batch.capacity-exceeded");
            assertThat(service.membership(List.of(work("shared").key()), null)).isEqualTo(membership);
            service.stop(second.id(), false);
            // 待回收的首包不占索引，保留的第二包让新包在回收之后插入失败。
            fixture.jdbc().execute("CREATE UNIQUE INDEX deny_packet ON download_packets ((1)) WHERE packet_id <> '" + first.id() + "'");
            assertThatThrownBy(() -> service.create(request(fixture.token(), "new"), "fixture-secret"))
                    .hasRootCauseInstanceOf(java.sql.SQLException.class);
            assertThat(service.get(first.id()).state()).isEqualTo(ManualBatchService.State.COMPLETED);
            assertThat(fixture.jdbc().queryForObject("SELECT count(*) FROM download_packets", Integer.class)).isEqualTo(2);
            fixture.jdbc().execute("DROP INDEX deny_packet");
            service.create(request(fixture.token(), "new"), "fixture-secret");
            assertThatThrownBy(() -> service.get(first.id())).hasMessage("batch.not-found");
            assertThat(service.membership(List.of(work("shared").key()), null)).isEmpty();
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"cancelled", "queued", "retry", "retry-all", "missing", "cancelled-missing"})
    void groupRetryUsesEligibleMembersNotHistoricalFailuresOrReasons(String scenario) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var fixture = service(sourceExecutor(1, ctx -> {
            String id = JsonMapper.shared().readTree(ctx.task().definitionJson()).at("/works/0/id").asString();
            if (id.equals("101")) { entered.countDown(); awaitGate(release); }
            if (id.equals("102")) { second.countDown(); awaitGate(finish); }
            ctx.cancellation().throwIfCancellationRequested();
            ctx.workSink().submit(work(id));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> {
            if (calls.incrementAndGet() == 1)
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.retry");
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        var auto = new ManualBatchService.EnqueuePolicy(true, true, null);
        var mvc = http(fixture);
        String root = "/api/download/batches/";
        boolean missing = scenario.endsWith("missing");
        boolean retry = missing || scenario.startsWith("retry");
        try {
            service.settings(new PacketStore.Settings(1, 0));
            var credential = durableCredential(fixture);
            var a = service.enqueue(request(fixture.token(), "101"), credential, null, auto).packet();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            if (missing) when(fixture.library().enabledSelections()).thenReturn(List.of());
            var b = service.enqueue(request(fixture.token(), "102"), "temporary-second", null, auto).packet();
            assertThat(b.submissionGroup()).isEqualTo(a.id());
            var changed = new ManualBatchService.Request("changed", SOURCE, fixture.token(),
                    "{\"works\":[{\"id\":\"303\"}],\"filters\":{\"one\":true}}", null);
            var c = service.enqueue(changed, durableCredential(fixture), null, auto).packet();
            assertThat(c.submissionGroup()).isNotEqualTo(a.id());
            release.countDown();
            assertThat(second.await(10, TimeUnit.SECONDS)).isTrue();
            service.queuePaused(true);
            finish.countDown();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> !service.queue(0, 1, null).downloading());
            if (!scenario.equals("queued")) service.stop(b.id(), true);
            if (!retry) service.stop(a.id(), false);
            if (missing) {
                service.stop();
                service.start();
                assertThat(service.get(b.id()).code()).isEqualTo("batch.credentials-required");
                if (scenario.equals("cancelled-missing")) service.stop(b.id(), false);
                assertThat(service.groups(0, 1, false, null).rows().getFirst().codes()).contains("batch.credentials-required");
            }
            assertThat(service.get(a.id()).failed()).isOne();
            assertThat(service.get(c.id()).state()).isEqualTo(ManualBatchService.State.QUEUED);
            var page = mvc.perform(get(root + "groups")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.rows[0].failed").value(1))
                    .andExpect(jsonPath("$.attention.failedWorks").value(retry ? 1 : 0))
                    .andExpect(jsonPath("$.attention.retryNeedsCredentials").value(false));
            var before = fixture.jdbc().queryForList("SELECT state_json FROM download_packets ORDER BY packet_id", String.class);
            if (scenario.equals("retry-all")) {
                mvc.perform(post(root + "queue/retry").header("Prefer", "return=representation"))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(1)).andExpect(jsonPath("$.skipped").value(2));
            } else {
                mvc.perform(post(root + "groups/" + a.id() + "/retry")).andExpect(status().isOk())
                        .andExpect(jsonPath("$.applied").value(retry ? 1 : 0)).andExpect(jsonPath("$.skipped").value(retry ? 1 : 2));
            }
            mvc.perform(post(root + "queue/retry").header("Prefer", "return=representation"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(0)).andExpect(jsonPath("$.skipped").value(3));
            mvc.perform(post(root + "queue/retry")).andExpect(status().isNoContent());
            assertThat(service.queue(0, 1, null).paused()).isTrue();
            assertThat(calls).hasValue(1);
            if (!retry) {
                assertThat(fixture.jdbc().queryForList("SELECT state_json FROM download_packets ORDER BY packet_id", String.class))
                        .isEqualTo(before);
            } else {
                service.queuePaused(false);
                awaitCompleted(service, a.id());
                awaitCompleted(service, c.id());
                assertThat(calls).hasValue(3);
            }
            page.andExpect(jsonPath("$.rows[0].retryableFailed").value(retry ? 1 : 0))
                    .andExpect(jsonPath("$.rows[0].needsCredentials").value(scenario.equals("missing")));
        } finally { release.countDown(); finish.countDown(); service.stop(); }
    }

    private static void assertDatabaseUnavailable(Fixture fixture, org.springframework.test.web.servlet.MockMvc mvc,
                                                  org.springframework.test.web.servlet.RequestBuilder request) throws Exception {
        doThrow(new top.sywyar.pixivdownload.core.database.DatabaseBusyException(),
                new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException())
                .doCallRealMethod().when(fixture.database()).transaction(any());
        for (var code : List.of("DATABASE_BUSY", "DATABASE_UNAVAILABLE"))
            mvc.perform(request).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value(code));
    }

    private static void assertControlFailure(org.springframework.test.web.servlet.MockMvc mvc,
                                             org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request,
                                             String code, String action, String scope, int targets) throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ManualBatchService.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            var locale = java.util.Locale.JAPAN;
            var message = top.sywyar.pixivdownload.i18n.TestI18nBeans.appMessages().get(locale, code);
            var result = mvc.perform(request.locale(locale)).andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value(code)).andExpect(jsonPath("$.error").value(message)).andReturn();
            assertThat(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                    .doesNotContain("fixture_", "saved-fixture", "state_json", "download_packet");
            assertThat(events.list).filteredOn(event -> event.getLevel().isGreaterOrEqual(ch.qos.logback.classic.Level.WARN))
                    .singleElement().satisfies(event -> {
                        assertThat(event.getLevel()).isEqualTo(ch.qos.logback.classic.Level.WARN);
                        assertThat(event.getFormattedMessage()).contains("Manual packet", "action=" + action, scope,
                                "applied=0", "targets=" + targets).doesNotContain("fixture_", "saved-fixture", "state_json", "download_packet");
                        assertThat(event.getThrowableProxy()).isNull();
                    });
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder settingsRequest(String json) {
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/download/batches/queue/settings")
                .contentType("application/json").content(json);
    }

    @Test
    void independentQueueSettingEditsMergeInEitherOrder() throws Exception {
        var fixture = service(sourceExecutor(1, ctx -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(ctx -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var edits = List.of("{\"concurrency\":7}", "{\"intervalMs\":700}");
            for (var order : List.of(edits, edits.reversed())) {
                mvc.perform(settingsRequest("{\"concurrency\":4,\"intervalMs\":2000}")).andExpect(status().isNoContent());
                for (var json : order) mvc.perform(settingsRequest(json)).andExpect(status().isNoContent());
                assertThat(service.queue(0, 1, null).settings()).isEqualTo(new PacketStore.Settings(7, 700));
            }
            for (var json : List.of("{}", "{\"concurrency\":0}", "{\"concurrency\":3.9}", "{\"intervalMs\":3600001}",
                    "{\"intervalMs\":\"0\"}", "{\"concurrency\":null,\"intervalMs\":0}", "{\"concurrency\":1,\"intervalMs\":null}"))
                mvc.perform(settingsRequest(json)).andExpect(status().isBadRequest());
            mvc.perform(settingsRequest("{\"intervalMs\":0}")).andExpect(status().isNoContent());
            service.stop();
            service.start();
            assertThat(service.queue(0, 1, null).settings()).isEqualTo(new PacketStore.Settings(7, 0));
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"enqueue", "submit", "settings"})
    void savesFailBeforeCommitAndCanBeRetriedAfterRecovery(String action) throws Exception {
        spyDatabase = true;
        var calls = new AtomicInteger();
        var fixture = service(sourceExecutor(1, ctx -> {
            calls.incrementAndGet();
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var mvc = http(fixture);
        var id = java.util.UUID.randomUUID();
        String root = "/api/download/batches/queue/";
        try {
            service.queuePaused(true);
            service.settings(new PacketStore.Settings(1, 0));
            if (action.equals("submit")) mvc.perform(enqueueRequest(fixture, id, "101")).andExpect(status().isOk());
            var before = service.queue(0, 2, null);
            var request = switch (action) {
                case "submit" -> post(root + "submit").contentType("application/json").content(candidateSelection(before.candidates()));
                case "enqueue" -> enqueueRequest(fixture, id, "101");
                default -> settingsRequest("{\"concurrency\":2,\"intervalMs\":0}");
            };
            assertDatabaseUnavailable(fixture, mvc, request);
            var table = switch (action) {
                case "enqueue" -> "download_packet_receipts";
                case "submit" -> "download_packets";
                default -> "download_queue_settings";
            };
            String check = switch (action) {
                case "enqueue" -> "item_count=0";
                case "submit" -> "state_json NOT LIKE '%\"state\":\"QUEUED\"%'";
                default -> "concurrency=1";
            };
            boolean sqlite;
            try (var connection = fixture.jdbc().getDataSource().getConnection()) {
                sqlite = connection.getMetaData().getDatabaseProductName().equals("SQLite");
            }
            fixture.jdbc().execute(sqlite ? "CREATE TRIGGER fixture_save BEFORE " + (action.equals("enqueue") ? "INSERT" : "UPDATE")
                    + " ON " + table + " WHEN NOT (NEW." + check + ") BEGIN SELECT RAISE(ABORT,'fixture_save'); END"
                    : "ALTER TABLE " + table + " ADD CONSTRAINT fixture_save CHECK (" + check + ")");
            try {
                assertControlFailure(mvc, request, action.equals("settings") ? "batch.settings-save-failed" : "batch." + action + "-failed",
                        action.toUpperCase(java.util.Locale.ROOT), "scope=queue", 1);
            } finally {
                fixture.jdbc().execute(sqlite ? "DROP TRIGGER fixture_save" : "ALTER TABLE " + table + " DROP CONSTRAINT fixture_save");
            }
            assertThat(service.queue(0, 2, null)).isEqualTo(before);
            assertThat(calls).hasValue(0);
            if (action.equals("enqueue")) mvc.perform(get(root + "receipts/" + id)).andExpect(status().isNoContent());
            mvc.perform(request).andExpect(action.equals("enqueue") ? status().isOk() : status().isNoContent());
            if (action.equals("settings")) assertThat(service.queue(0, 1, null).settings().concurrency()).isEqualTo(2);
            else mvc.perform(get(root + "receipts/" + id)).andExpect(status().isOk());
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"enqueue", "submit", "settings"})
    void committedQueueChangesSurviveDispatchFailure(String action) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var fixture = service(sourceExecutor(1, ctx -> {
            if (action.equals("settings") && calls.getAndIncrement() == 0) {
                entered.countDown();
                awaitGate(release);
            }
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var mvc = http(fixture);
        var id = java.util.UUID.randomUUID();
        try {
            service.settings(new PacketStore.Settings(1, 0));
            if (action.equals("settings")) {
                service.create(request(fixture.token()), "fixture-secret");
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            }
            var submit = action.equals("submit");
            var enqueue = enqueueRequest(fixture, id, "101").param("whenIdle", String.valueOf(!submit)).param("whileDownloading", "true");
            if (!action.equals("enqueue")) mvc.perform(enqueue).andExpect(status().isOk());
            var queue = service.queue(0, 2, null);
            rejectRunning(fixture, action.equals("settings") ? queue.packets().stream()
                    .filter(p -> p.state() == ManualBatchService.State.QUEUED).findFirst().orElseThrow().id() : null);
            if (submit) mvc.perform(post("/api/download/batches/queue/submit").contentType("application/json")
                    .content(candidateSelection(queue.candidates()))).andExpect(status().isNoContent());
            else if (action.equals("enqueue")) mvc.perform(enqueue).andExpect(status().isOk());
            else mvc.perform(settingsRequest("{\"concurrency\":2,\"intervalMs\":0}")).andExpect(status().isNoContent());
            mvc.perform(get("/api/download/batches/queue/receipts/" + id)).andExpect(status().isOk());
            var paused = service.queue(0, 2, null);
            assertThat(paused.pauseReason()).isEqualTo(ManualBatchService.PauseReason.FAILURE);
            assertThat(paused.waiting()).isOne();
            assertThat(paused.candidates()).isEmpty();
            assertThat(paused.settings().concurrency()).isEqualTo(action.equals("settings") ? 2 : 1);
            allowRunning(fixture);
            release.countDown();
            service.queuePaused(false);
            for (var packet : paused.packets()) awaitCompleted(service, packet.id());
        } finally { release.countDown(); service.stop(); }
    }

    private static void rejectRunning(Fixture fixture, java.util.UUID packet) throws Exception {
        String id = packet == null ? "" : "packet_id='" + packet + "' AND ";
        boolean sqlite;
        try (var connection = fixture.jdbc().getDataSource().getConnection()) {
            sqlite = connection.getMetaData().getDatabaseProductName().equals("SQLite");
        }
        fixture.jdbc().execute(sqlite
                ? "CREATE TRIGGER fixture_dispatch BEFORE UPDATE ON download_packets WHEN "
                + (packet == null ? "" : "NEW." + id) + "NEW.state_json LIKE '%\"state\":\"RUNNING\"%' BEGIN SELECT RAISE(ABORT,'fixture_dispatch'); END"
                : "ALTER TABLE download_packets ADD CONSTRAINT fixture_dispatch CHECK (NOT ("
                + id + "state_json LIKE '%\"state\":\"RUNNING\"%'))");
    }

    private static void allowRunning(Fixture fixture) throws Exception {
        try (var connection = fixture.jdbc().getDataSource().getConnection()) {
            fixture.jdbc().execute(connection.getMetaData().getDatabaseProductName().equals("SQLite")
                    ? "DROP TRIGGER fixture_dispatch" : "ALTER TABLE download_packets DROP CONSTRAINT fixture_dispatch");
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"first", "last", "queue", "restart"})
    void committedRetriesStayQueuedAfterDispatchFailure(String mode) throws Exception {
        var calls = new AtomicInteger();
        var fixture = failedPair(calls, 0);
        var service = fixture.service();
        var mvc = http(fixture);
        String root = "/api/download/batches/";
        try {
            var group = service.groups(0, 1, false, null).rows().getFirst().id();
            var members = service.groupPackets(group, 0, 2, null).packets();
            boolean first = mode.equals("first");
            var blocked = members.get(first ? 0 : 1);
            service.settings(new PacketStore.Settings(2, 0));
            service.queuePaused(false);
            rejectRunning(fixture, blocked.id());
            mvc.perform(post(root + (mode.equals("queue") ? "queue" : "groups/" + group) + "/retry")
                            .header("Prefer", "return=representation"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(2));
            if (!first) awaitCompleted(service, members.getFirst().id());
            var queue = service.queue(0, 2, null);
            assertThat(queue.paused()).isTrue();
            assertThat(queue.pauseReason()).isEqualTo(ManualBatchService.PauseReason.FAILURE);
            assertThat(queue.waiting()).isEqualTo(first ? 2 : 1);
            assertThat(service.get(blocked.id()).state()).isEqualTo(ManualBatchService.State.QUEUED);
            assertThat(service.get(blocked.id()).run()).isEqualTo(blocked.run());
            assertThat(fixture.jdbc().queryForObject("SELECT state_json FROM download_packets WHERE packet_id=?",
                    String.class, blocked.id().toString())).contains("\"state\":\"QUEUED\"");
            mvc.perform(post(root + "queue/start")).andExpect(status().isNoContent());
            assertThat(service.queue(0, 2, null)).isEqualTo(queue);
            assertThat(calls).hasValue(first ? 2 : 3);
            allowRunning(fixture);
            if (mode.equals("restart")) { service.stop(); service.start(); }
            mvc.perform(post(root + "queue/start")).andExpect(status().isNoContent());
            for (var member : members) awaitCompleted(service, member.id());
            assertThat(calls).hasValue(4);
        } finally { service.stop(); }
    }

    @Test
    void deletedAutoGroupCannotControlNewPacketsWhileAnUnrelatedCandidateSurvives() throws Exception {
        var calls = new AtomicInteger();
        var fixture = failedPair(calls, 0);
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var group = service.groups(0, 1, false, null).rows().getFirst().id();
            var members = service.groupPackets(group, 0, 2, null).packets();
            var credential = durableCredential(fixture);
            service.enqueue(request(fixture.token(), "103"), credential, null,
                    new ManualBatchService.EnqueuePolicy(false, false, null));
            var owners = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(service, "currentAutoGroups");
            service.delete(members.getFirst().id());
            assertThat(owners).hasSize(1);
            blockPacketDeletion(fixture, members.getLast().id());
            assertThatThrownBy(() -> service.delete(members.getLast().id())).isInstanceOf(RuntimeException.class);
            assertThat(owners).hasSize(1);
            fixture.jdbc().execute("DROP TABLE fixture_packet_reference");
            service.delete(members.getLast().id());
            service.clearCandidates(null, service.queue(0, 1, null).candidateSnapshot());
            assertThat(owners).isEmpty();
            service.create(request(fixture.token(), "104"), credential);
            var fresh = service.enqueue(request(fixture.token(), "105"), credential, null,
                    new ManualBatchService.EnqueuePolicy(true, true, null)).packet();
            assertThat(fresh.submissionGroup()).isEqualTo(fresh.id());
            for (String action : List.of("pause", "cancel"))
                mvc.perform(post("/api/download/batches/groups/" + group + "/" + action)).andExpect(status().isNotFound());
            awaitCompleted(service, fresh.id());
        } finally { service.stop(); }
    }

    @Test
    void removingTheLastAutoMemberReleasesOnlyItsOwner() throws Exception {
        var fixture = service(sourceExecutor(1, ctx -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(ctx -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var auto = new ManualBatchService.EnqueuePolicy(true, true, null);
        var draft = new ManualBatchService.EnqueuePolicy(false, false, null);
        try {
            var credential = durableCredential(fixture);
            downloadConfig.applyPacketRetention(new DownloadConfig.PacketRetention(3, false));
            var kept = service.enqueue(request(fixture.token(), "100"), credential, null, auto).packet();
            awaitCompleted(service, kept.id());
            for (int i = 0; i < 16; i++) {
                var owner = new ProgramIdentity(java.util.UUID.randomUUID(),
                        java.util.Set.of("core:batches.create", "core:batches.queue", "fixture:batches.execute"));
                var member = service.enqueue(request(fixture.token(), "101"), credential, owner, auto).packet();
                awaitCompleted(service, member.id());
                service.enqueue(request(fixture.token(), "102"), credential, owner, draft);
                service.delete(member.id());
                service.clearCandidates(owner, service.queue(0, 1, owner).candidateSnapshot());
            }
            var groups = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(service, "currentAutoGroups");
            assertThat(groups).hasSize(1);
            service.delete(kept.id());
            assertThat(groups).isEmpty();
            service.stop();
            service.start();
            assertThat(service.groups(0, 1, false, null).total()).isZero();
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"full", "unrelated", "space", "other-work", "replace", "candidate", "foreign", "earlier"})
    void admissionProtectsOnlyReusableIncomingWorks(String mode) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var preparing = new CountDownLatch(1);
        var admit = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var source = spy(sourceExecutor(1, ctx -> {
            String id = JsonMapper.shared().readTree(ctx.task().definitionJson()).at("/works/0/id").asString();
            if ("101".equals(id)) { entered.countDown(); awaitGate(release); }
            ctx.workSink().submit(work(id));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }));
        var fixture = service(source, workExecutor(ctx -> { calls.incrementAndGet(); return ScheduledWorkResult.completed(); }));
        var service = fixture.service();
        var auto = new ManualBatchService.EnqueuePolicy(true, true, null);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String credential = durableCredential(fixture);
            var a = service.enqueue(request(fixture.token(), "101"), credential, null, auto).packet();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var submitted = java.util.UUID.randomUUID();
            String work = mode.equals("other-work") ? "103" : "101";
            boolean draft = mode.equals("replace") || mode.equals("candidate");
            if (draft) service.enqueue(request(fixture.token(), "104"), credential, null,
                    new ManualBatchService.EnqueuePolicy(false, false, null));
            String snapshot = mode.equals("replace") ? service.queue(0, 1, null).candidateSnapshot() : null;
            doAnswer(invocation -> {
                if (preparing.getCount() > 0) { preparing.countDown(); awaitGate(admit); }
                return invocation.callRealMethod();
            }).when(source).prepare(any());
            var owner = mode.equals("foreign") ? new ProgramIdentity(java.util.UUID.randomUUID(),
                    java.util.Set.of("core:batches.create", "core:batches.queue", "fixture:batches.execute")) : null;
            var pending = executor.submit(() -> service.enqueue(request(fixture.token(), work), credential, owner,
                    new ManualBatchService.EnqueuePolicy(true, true, submitted, snapshot)));
            assertThat(preparing.await(10, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            awaitCompleted(service, a.id());
            boolean unrelated = mode.equals("unrelated");
            if (unrelated) awaitCompleted(service, service.enqueue(request(fixture.token(), "102"), credential, null, auto).packet().id());
            if (mode.equals("earlier")) fixture.jdbc().update("UPDATE download_packet_items SET success_time=? WHERE packet_id=?",
                    a.createdTime() - 1, a.id().toString());
            boolean reuses = work.equals("101") && !mode.equals("earlier");
            boolean full = mode.equals("full") || draft || owner != null;
            int capacity = unrelated || mode.equals("space") || mode.equals("candidate") ? 2 : 1;
            downloadConfig.applyPacketRetention(new DownloadConfig.PacketRetention(capacity, true));
            admit.countDown();
            if (full) {
                assertThatThrownBy(() -> pending.get(10, TimeUnit.SECONDS)).hasRootCauseMessage("batch.capacity-exceeded");
                assertThat(service.queue(0, 2, null).candidates()).hasSize(draft ? 1 : 0);
                assertThat(fixture.jdbc().queryForObject("SELECT COUNT(*) FROM download_packet_receipts WHERE request_id=?",
                        Integer.class, submitted.toString())).isZero();
            } else {
                var b = pending.get(10, TimeUnit.SECONDS).packet();
                awaitCompleted(service, b.id());
                assertThat(service.get(b.id()).skipped()).isEqualTo(reuses ? 1 : 0);
            }
            if (reuses) assertThat(service.get(a.id()).state()).isEqualTo(ManualBatchService.State.COMPLETED);
            assertThat(calls).hasValue(unrelated || !reuses ? 2 : 1);
        } finally { release.countDown(); admit.countDown(); service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"list", "whole", "normalized", "reject", "other", "full"})
    void concurrentReclamationHonoursPendingAdmission(String mode) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var preparing = new CountDownLatch(1);
        var admit = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var source = spy(sourceExecutor(1, ctx -> {
            String id = JsonMapper.shared().readTree(ctx.task().definitionJson()).at("/works/0/id").asString("101");
            if (id.equals("101")) { entered.countDown(); awaitGate(release); }
            ctx.workSink().submit(work(id));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }));
        var fixture = service(source, workExecutor(ctx -> {
            calls.incrementAndGet();
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        downloadConfig.applyPacketRetention(new DownloadConfig.PacketRetention(2, true));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String credential = durableCredential(fixture);
            var first = mode.equals("whole") || mode.equals("normalized") ? request(fixture.token()) : request(fixture.token(), "101");
            doAnswer(invocation -> {
                if (entered.getCount() == 0 && preparing.getCount() > 0) {
                    preparing.countDown();
                    awaitGate(admit);
                    if (mode.equals("reject")) throw new IllegalArgumentException();
                }
                var result = (ScheduledTaskDefinition) invocation.callRealMethod();
                if (!mode.equals("normalized") || !"{}".equals(result.definitionJson())) return result;
                return new ScheduledTaskDefinition(result.taskId(), result.sourceType(), result.definitionSchema(),
                        result.definitionVersion(), "{\"includeArchived\":false}", result.presentation());
            }).when(source).prepare(any());
            var a = service.create(first, credential);
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var pending = executor.submit(() -> service.create(mode.equals("other") ? request(fixture.token(), "104") : first, credential));
            assertThat(preparing.await(10, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            awaitCompleted(service, a.id());
            var d = service.create(request(fixture.token(), "102"), credential);
            awaitCompleted(service, d.id());
            if (mode.equals("full")) {
                downloadConfig.applyPacketRetention(new DownloadConfig.PacketRetention(1, true));
                admit.countDown();
                assertThatThrownBy(() -> pending.get(10, TimeUnit.SECONDS)).hasRootCauseMessage("batch.capacity-exceeded");
                assertThat(service.get(a.id()).state()).isEqualTo(ManualBatchService.State.COMPLETED);
                assertThat(calls).hasValue(2);
                return;
            }
            awaitCompleted(service, service.create(request(fixture.token(), "103"), credential).id());
            if (mode.equals("other")) {
                assertThatThrownBy(() -> service.get(a.id())).hasMessage("batch.not-found");
            } else {
                assertThatThrownBy(() -> service.get(d.id())).hasMessage("batch.not-found");
                assertThat(service.get(a.id()).state()).isEqualTo(ManualBatchService.State.COMPLETED);
            }
            admit.countDown();
            if (mode.equals("reject")) {
                assertThatThrownBy(() -> pending.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(
                        top.sywyar.pixivdownload.plugin.api.contract.InputFieldException.class);
                awaitCompleted(service, service.create(request(fixture.token(), "104"), credential).id());
                assertThatThrownBy(() -> service.get(a.id())).hasMessage("batch.not-found");
            } else {
                var b = pending.get(10, TimeUnit.SECONDS);
                awaitCompleted(service, b.id());
                assertThat(service.get(b.id()).skipped()).isEqualTo(mode.equals("other") ? 0 : 1);
            }
            assertThat(calls).hasValue(mode.equals("other") || mode.equals("reject") ? 4 : 3);
        } finally { release.countDown(); admit.countDown(); service.stop(); }
    }

    @Test
    void preparationBusyStillChecksReceiptsBeforeRejectingNewWork() throws Exception {
        var preparing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var source = spy(sourceExecutor(1, ctx -> ScheduledDiscoveryResult.withoutCheckpoint()));
        var fixture = service(source, workExecutor(ctx -> ScheduledWorkResult.completed()));
        var mvc = http(fixture);
        var service = fixture.service();
        downloadConfig.applyPacketRetention(new DownloadConfig.PacketRetention(1, true));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var saved = java.util.UUID.randomUUID();
            mvc.perform(enqueueRequest(fixture, saved, "101")).andExpect(status().isOk());
            doAnswer(invocation -> {
                preparing.countDown();
                awaitGate(release);
                return invocation.callRealMethod();
            }).when(source).prepare(any());
            var pending = executor.submit(() -> mvc.perform(enqueueRequest(fixture, java.util.UUID.randomUUID(), "102")));
            assertThat(preparing.await(10, TimeUnit.SECONDS)).isTrue();
            var id = java.util.UUID.randomUUID();
            try {
                mvc.perform(enqueueRequest(fixture, id, "103")).andExpect(status().isConflict())
                        .andExpect(jsonPath("$.code").value("batch.preparation-busy")).andExpect(jsonPath("$.capacity").doesNotExist());
                mvc.perform(enqueueRequest(fixture, saved, "101")).andExpect(status().isOk()).andExpect(jsonPath("$.added").value(1));
                mvc.perform(enqueueRequest(fixture, saved, "103")).andExpect(status().isConflict())
                        .andExpect(jsonPath("$.code").value("batch.action-changed"));
            } finally { release.countDown(); }
            pending.get(10, TimeUnit.SECONDS).andExpect(status().isOk());
            mvc.perform(enqueueRequest(fixture, id, "103")).andExpect(status().isOk());
            assertThat(service.queue(0, 1, null).candidates()).extracting(ManualBatchService.View::total).containsExactly(3);
        } finally { release.countDown(); service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"before", "after", "held"})
    void removedWorkDoesNotPinReusableSuccess(String mode) throws Exception {
        var fixture = service(sourceExecutor(1, ctx -> {
            for (var row : JsonMapper.shared().readTree(ctx.task().definitionJson()).path("works"))
                ctx.workSink().submit(work(row.path("id").asString()));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            var credential = durableCredential(fixture);
            var first = service.create(request(fixture.token(), "101"), credential);
            awaitCompleted(service, first.id());
            service.queuePaused(true);
            var second = service.create(request(fixture.token(), "101", "102"), credential);
            var key = work("101").key();
            service.item(second.id(), key, ManualBatchService.ItemAction.PAUSE, null);
            if (mode.equals("after")) {
                service.item(second.id(), work("102").key(), ManualBatchService.ItemAction.PAUSE, null);
                service.queuePaused(false);
                awaitIdle(service);
                assertThat(fixture.jdbc().queryForObject("SELECT COUNT(*) FROM download_packet_items WHERE packet_id=? AND work_id='101'",
                        Integer.class, second.id().toString())).isOne();
            }
            if (!mode.equals("held")) service.item(second.id(), key, ManualBatchService.ItemAction.DELETE, null);
            fixture.jdbc().update("UPDATE download_packet_items SET success_time=? WHERE packet_id=?", second.createdTime(), first.id().toString());
            service.stop();
            service.start();
            downloadConfig.applyPacketRetention(new DownloadConfig.PacketRetention(2, true));
            if (mode.equals("held")) {
                assertThatThrownBy(() -> service.create(request(fixture.token(), "103"), credential)).hasMessage("batch.capacity-exceeded");
            } else {
                service.create(request(fixture.token(), "103"), credential);
                assertThatThrownBy(() -> service.get(first.id())).hasMessage("batch.not-found");
            }
        } finally { service.stop(); }
    }

    private Fixture failedPair(AtomicInteger calls, int temporary) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var fixture = service(sourceExecutor(1, ctx -> {
            String id = JsonMapper.shared().readTree(ctx.task().definitionJson()).at("/works/0/id").asString();
            if ("101".equals(id)) { entered.countDown(); awaitGate(release); }
            ctx.workSink().submit(work(id));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> {
            if (calls.incrementAndGet() <= 2)
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.retry");
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        var auto = new ManualBatchService.EnqueuePolicy(true, true, null);
        try {
            service.settings(new PacketStore.Settings(1, 0));
            String first = temporary == 2 ? "temporary-first" : durableCredential(fixture);
            var a = service.enqueue(request(fixture.token(), "101"), first, null, auto).packet();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            if (temporary > 0) when(fixture.library().enabledSelections()).thenReturn(List.of());
            var b = service.enqueue(request(fixture.token(), "102"), temporary > 0 ? "temporary-second" : first, null, auto).packet();
            assertThat(b.submissionGroup()).isEqualTo(a.id());
            release.countDown();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(service.groupPackets(a.id(), 0, 10, null).packets()).hasSize(2)
                            .allMatch(packet -> packet.state() == ManualBatchService.State.FAILED && packet.failed() == 1));
            service.queuePaused(true);
            return fixture;
        } catch (Throwable error) {
            release.countDown();
            service.stop();
            throw error;
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"mixed", "both", "single", "paused"})
    void retryCountsReflectCredentialConflictsAcrossTheRequestedScope(String scenario) throws Exception {
        int missing = scenario.equals("both") ? 2 : 1;
        var calls = new AtomicInteger();
        var fixture = failedPair(calls, missing);
        var service = fixture.service();
        var mvc = http(fixture);
        String root = "/api/download/batches/";
        try {
            service.stop();
            service.start();
            var row = service.groups(0, 1, false, null).rows().getFirst();
            String group = root + "groups/" + row.id();
            if (scenario.equals("paused")) {
                var suspended = service.groupPackets(row.id(), 0, 2, null).packets().stream()
                        .filter(member -> member.state() == ManualBatchService.State.SUSPENDED).findFirst().orElseThrow();
                service.stop(suspended.id(), true);
            }
            var before = service.groupPackets(row.id(), 0, 2, null);
            var headers = fixture.jdbc().queryForList("SELECT state_json FROM download_packets ORDER BY packet_id", String.class);
            for (var path : List.of(group + "/retry", root + "queue/retry")) {
                mvc.perform(post(path)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.credentials-required"));
                assertThat(service.groupPackets(row.id(), 0, 2, null)).isEqualTo(before);
                assertThat(fixture.jdbc().queryForList("SELECT state_json FROM download_packets ORDER BY packet_id", String.class)).isEqualTo(headers);
            }
            assertThat(calls).hasValue(2);
            mvc.perform(get(root + "groups")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.rows[0].failed").value(2))
                    .andExpect(jsonPath("$.rows[0].needsCredentials").value(true))
                    .andExpect(jsonPath("$.rows[0].retryableFailed").value(0))
                    .andExpect(jsonPath("$.attention.failedWorks").value(0))
                    .andExpect(jsonPath("$.attention.failedPackets").value(0))
                    .andExpect(jsonPath("$.attention.retryNeedsCredentials").value(true));
            if (scenario.equals("single")) {
                mvc.perform(post(root + row.id() + "/retry")).andExpect(status().isOk());
                service.queuePaused(false);
                awaitCompleted(service, row.id());
                assertThat(calls).hasValue(3);
                return;
            }
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(group + "/credentials")
                    .header("X-Requested-With", "XMLHttpRequest")
                    .header("X-Acquisition-Credential", durableCredential(fixture)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(missing));
            mvc.perform(get(root + "groups")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.rows[0].retryableFailed").value(2))
                    .andExpect(jsonPath("$.attention.failedWorks").value(2))
                    .andExpect(jsonPath("$.attention.failedPackets").value(2))
                    .andExpect(jsonPath("$.attention.retryNeedsCredentials").value(false));
            mvc.perform(post(group + "/retry")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.applied").value(2)).andExpect(jsonPath("$.skipped").value(0));
            service.queuePaused(false);
            for (var member : before.packets()) awaitCompleted(service, member.id());
            assertThat(calls).hasValue(4);
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"group", "queue", "delete"})
    void failedGroupControlRollsBackAndCanBeRetriedAfterRestart(String action) throws Exception {
        var calls = new AtomicInteger();
        spyDatabase = true;
        var fixture = failedPair(calls, 0);
        var service = fixture.service();
        var jdbc = fixture.jdbc();
        var mvc = http(fixture);
        String root = "/api/download/batches/";
        try {
            var row = service.groups(0, 1, false, null).rows().getFirst();
            String group = root + "groups/" + row.id();
            boolean removing = action.equals("delete");
            var request = removing ? delete(group).param("expectedMembers", row.memberSnapshot())
                    : post((action.equals("queue") ? root + "queue" : group) + "/retry").header("Prefer", "return=representation");
            var members = service.groupPackets(row.id(), 0, 2, null);
            String headers = "SELECT state_json FROM download_packets ORDER BY packet_id";
            String works = "SELECT * FROM download_packet_items ORDER BY packet_id,ordinal";
            var before = jdbc.queryForList(headers, String.class);
            var items = jdbc.queryForList(works);
            assertDatabaseUnavailable(fixture, mvc, request);
            if (removing) blockPacketDeletion(fixture, members.packets().getLast().id());
            else jdbc.execute("CREATE UNIQUE INDEX fixture_one_queued ON download_packets ((1)) WHERE state_json LIKE '%\"state\":\"QUEUED\"%'");
            try {
                assertControlFailure(mvc, request, removing ? "batch.delete-failed" : "batch.retry-failed",
                        removing ? "DELETE" : "RETRY", action.equals("queue") ? "scope=queue" : "group=" + row.id(), 2);
            } finally { jdbc.execute(removing ? "DROP TABLE fixture_packet_reference" : "DROP INDEX fixture_one_queued"); }
            assertThat(jdbc.queryForList(headers, String.class)).isEqualTo(before);
            assertThat(jdbc.queryForList(works)).isEqualTo(items);
            assertThat(service.groupPackets(row.id(), 0, 2, null)).isEqualTo(members);
            assertThat(service.queue(0, 2, null).waiting()).isZero();
            service.stop();
            service.start();
            service.queuePaused(false);
            assertThat(service.groupPackets(row.id(), 0, 2, null).packets()).hasSize(2)
                    .allMatch(packet -> packet.failed() == 1 && packet.run() == 1);
            assertThat(calls).hasValue(2);
            mvc.perform(request).andExpect(status().isOk())
                    .andExpect(jsonPath("$.applied").value(2)).andExpect(jsonPath("$.skipped").value(0));
            if (removing) assertThat(service.groups(0, 1, false, null).total()).isZero();
            else for (var member : members.packets()) awaitCompleted(service, member.id());
            assertThat(calls).hasValue(removing ? 2 : 4);
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void groupBindingCommitsTogetherAfterCheckingEveryDefinition(boolean echo) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var fixture = blockedFirstPacket(entered, release, new AtomicInteger());
        var service = fixture.service();
        var auto = new ManualBatchService.EnqueuePolicy(true, true, null);
        var mvc = http(fixture);
        var jdbc = fixture.jdbc();
        String states = "SELECT state_json FROM download_packets ORDER BY packet_id";
        try {
            service.settings(new PacketStore.Settings(1, 0));
            var a = service.enqueue(request(fixture.token(), "101"), "temporary-one", null, auto).packet();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var b = service.enqueue(request(fixture.token(), "second-value"), "temporary-two", null, auto).packet();
            assertThat(b.submissionGroup()).isEqualTo(a.id());
            service.queuePaused(true);
            release.countDown();
            service.stop();
            service.start();
            String route = "/api/download/batches/groups/" + a.id() + "/credentials";
            var before = jdbc.queryForList(states, String.class);
            assertThat(before).hasSize(2).allMatch(row -> row.contains("batch.credentials-required"));
            var request = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(route)
                    .header("X-Requested-With", "XMLHttpRequest");
            if (echo) request.header(top.sywyar.pixivdownload.core.web.AcquisitionCredentialResolver.HEADER_NAME, "second-value");
            else jdbc.execute("CREATE UNIQUE INDEX fixture_bind ON download_packets ((1)) WHERE state_json LIKE '%\"state\":\"PAUSED\"%'");
            org.springframework.test.web.servlet.ResultActions response;
            try { response = mvc.perform(request).andExpect(echo ? status().isBadRequest() : status().isInternalServerError()); }
            finally { if (!echo) jdbc.execute("DROP INDEX fixture_bind"); }
            assertThat(jdbc.queryForList(states, String.class)).isEqualTo(before);
            assertThat(service.groupPackets(a.id(), 0, 10, null).packets()).hasSize(2)
                    .allMatch(packet -> packet.state() == ManualBatchService.State.SUSPENDED);
            response.andExpect(jsonPath("$.code").value(echo ? "INVALID_TOOL_REQUEST" : "batch.credentials-save-failed"));
            if (echo) response.andExpect(jsonPath("$.field").value("/definition"));
            assertThat(response.andReturn().getResponse().getContentAsString()).doesNotContain("second-value", "fixture_bind", "state_json");
            service.stop();
            service.start();
            assertThat(service.groupPackets(a.id(), 0, 10, null).packets()).hasSize(2)
                    .allMatch(packet -> packet.state() == ManualBatchService.State.SUSPENDED);
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(route)
                    .header("X-Requested-With", "XMLHttpRequest")
                    .header(top.sywyar.pixivdownload.core.web.AcquisitionCredentialResolver.HEADER_NAME, durableCredential(fixture)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(2)).andExpect(jsonPath("$.skipped").value(0));
            service.stop();
            service.start();
            assertThat(service.groupPackets(a.id(), 0, 10, null).packets()).hasSize(2)
                    .allMatch(packet -> packet.state() == ManualBatchService.State.PAUSED && packet.code() == null);
            assertThat(jdbc.queryForList(states, String.class)).allMatch(row -> row.contains("primary") && !row.contains("saved-fixture"));
        } finally { release.countDown(); service.stop(); }
    }

    @Test
    void groupOperationsKeepWorkOwnersAndRecoverMissingCredentials() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var fixture = service(sourceExecutor(1, ctx -> {
            for (var item : JsonMapper.shared().readTree(ctx.task().definitionJson()).path("works"))
                ctx.workSink().submit(work(item.path("id").asString()));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> {
            entered.countDown();
            try { release.await(); }
            catch (InterruptedException interrupted) { throw ScheduledExecutionException.cancelled(); }
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        var auto = new ManualBatchService.EnqueuePolicy(true, true, null);
        var http = http(fixture);
        String root = "/api/download/batches/groups/";
        try {
            service.settings(new PacketStore.Settings(1, 0));
            var first = service.enqueue(request(fixture.token(), "a"), "fixture-secret", null, auto).packet();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var before = service.groups(0, 5, false, null).rows().getFirst().memberSnapshot();
            var second = service.enqueue(request(fixture.token(), "b","c"), "fixture-secret", null, auto).packet();
            String group = root + first.id();
            var confirmed = service.groups(0, 5, false, null).rows().getFirst().memberSnapshot();
            assertThat(confirmed).matches("[0-9a-f]{64}").isNotEqualTo(before);
            http.perform(post(group + "/cancel").param("expectedMembers", before))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(group).param("expectedMembers", before))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            assertThat(service.get(second.id()).state()).isEqualTo(ManualBatchService.State.QUEUED);
            var page = service.groupItems(first.id(), 1, 1, false, null, false, null);
            assertThat(page.offPageActiveWork().packetId()).isEqualTo(first.id());
            assertThat(page.offPageActiveWork().key().id()).isEqualTo("a");
            assertThat(page.items().getFirst().packetId()).isEqualTo(second.id());
            assertThat(page.packets()).extracting(ManualBatchService.View::id).containsExactly(first.id(), second.id());
            http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(group)
                            .header("X-Requested-With", "XMLHttpRequest"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.clear-active"));
            http.perform(get(group + "/items").param("offset", "1").param("limit", "1").param("exportOrder", "true"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].key.id").value("b"))
                    .andExpect(jsonPath("$.packets[0].id").value(second.id().toString()));
            service.stop(second.id(), true);
            release.countDown();
            awaitCompleted(service, first.id());
            service.stop(); service.start();
            var restored = service.groups(0, 5, false, null).rows().getFirst();
            assertThat(restored.codes()).containsExactly("batch.credentials-required");
            http.perform(post(group + "/pause")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.applied").value(0)).andExpect(jsonPath("$.skipped").value(2));
            http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(group + "/credentials")
                            .header("X-Requested-With", "XMLHttpRequest")
                            .header(top.sywyar.pixivdownload.core.web.AcquisitionCredentialResolver.HEADER_NAME, "fixture-again"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(1)).andExpect(jsonPath("$.skipped").value(1));
            assertThat(service.groups(0, 5, false, null).rows().getFirst().codes()).isEmpty();
            http.perform(post(group + "/resume")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.applied").value(1)).andExpect(jsonPath("$.skipped").value(1));
            http.perform(post(group + "/pause")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.applied").value(1)).andExpect(jsonPath("$.skipped").value(1));
            http.perform(post(group + "/retry")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.applied").value(0)).andExpect(jsonPath("$.skipped").value(2));
            http.perform(post(group + "/cancel").param("expectedMembers", confirmed).header("X-Requested-With", "XMLHttpRequest"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(1));
            var next = service.enqueue(request(fixture.token(), "after"), "fixture-secret", null, auto).packet();
            assertThat(next.submissionGroup()).isEqualTo(next.id());
            awaitCompleted(service, next.id());
            http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(group)
                            .param("expectedMembers", confirmed).header("X-Requested-With", "XMLHttpRequest"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(2));
            http.perform(get(group + "/packets")).andExpect(status().isNotFound());
        } finally { release.countDown(); service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"cancel", "pause", "delete", "replace", "replace-ready", "stop"})
    void groupBindingReleasesQueueDuringProbesAndSkipsChangedMembers(String change) throws Exception {
        var probing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var fixture = service(sourceExecutor(1, ctx -> {
            try {
                while (!release.await(50, TimeUnit.MILLISECONDS)) ctx.cancellation().throwIfCancellationRequested();
            } catch (InterruptedException interrupted) { throw ScheduledExecutionException.cancelled(); }
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var policy = new ManualBatchService.EnqueuePolicy(true, true, null);
        var owner = new ProgramIdentity(java.util.UUID.randomUUID(), java.util.Set.of("core:batches.create", "core:batches.credentials",
                "core:batches.queue", "core:credentials.use", "fixture:batches.execute"));
        var handles = new CopyOnWriteArrayList<ScheduledCredentialHandle>();
        var http = http(fixture);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            service.settings(new PacketStore.Settings(1, 0));
            service.create(request(fixture.token()), "temporary-blocker");
            var first = service.enqueue(request(fixture.token(), "one"), "temporary-first", owner, policy).packet();
            var second = service.enqueue(request(fixture.token(), "two"), "temporary-second", owner, policy).packet();
            var last = service.enqueue(request(fixture.token(), "three"), "temporary-last", owner, policy).packet();
            service.stop();
            service.start();
            assertThat(service.groupPackets(first.id(), 0, 10, owner).total()).isEqualTo(3);
            var saved = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of("saved-fixture"));
            when(fixture.library().enabledSelections()).thenReturn(List.of(
                    new top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.Selection("primary", saved)));
            doAnswer(call -> {
                ScheduledCredentialContext ctx = call.getArgument(0);
                handles.add(ctx.credential());
                // 每个包探测两份凭据。也覆盖首包已准备完毕、次包仍在探测时的并发换绑。
                if (handles.size() == (change.equals("replace-ready") ? 3 : 1)) {
                    probing.countDown();
                    awaitGate(release);
                }
                return call.callRealMethod();
            }).when(fixture.policy()).probeForBinding(any());
            var route = "/api/download/batches/groups/" + first.id() + "/credentials";
            var other = new ProgramIdentity(java.util.UUID.randomUUID(), owner.permissions());
            http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(route)
                            .requestAttr(ProgramIdentity.REQUEST_ATTRIBUTE, other).header("X-Requested-With", "XMLHttpRequest"))
                    .andExpect(status().isNotFound());
            assertThat(handles).isEmpty();
            var binding = executor.submit(() -> http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(route)
                    .requestAttr(ProgramIdentity.REQUEST_ATTRIBUTE, owner).header("X-Requested-With", "XMLHttpRequest")
                    .header(top.sywyar.pixivdownload.core.web.AcquisitionCredentialResolver.HEADER_NAME, "binding-fixture")));
            Future<?> stopping = null;
            try {
                assertThat(probing.await(10, TimeUnit.SECONDS)).isTrue();
                var read = executor.submit(() -> service.queue(0, 10, owner));
                assertThat(read.get(3, TimeUnit.SECONDS).packets()).hasSize(3);
                if (change.equals("stop")) {
                    stopping = executor.submit(() -> { service.stop(); });
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (service.isRunning() && System.nanoTime() < deadline) Thread.sleep(10);
                    assertThat(service.isRunning()).isFalse();
                    assertThat(stopping.isDone()).isFalse();
                } else {
                    switch (change) {
                        case "cancel" -> service.stop(first.id(), false);
                        case "pause" -> service.stop(first.id(), true);
                        case "delete" -> service.delete(first.id());
                        case "replace", "replace-ready" -> service.credentials(first.id(), first.run(), null);
                        default -> throw new AssertionError(change);
                    }
                    service.delete(second.id());
                }
            } finally { release.countDown(); }
            binding.get(10, TimeUnit.SECONDS).andExpect(status().isOk())
                    .andExpect(jsonPath("$.applied").value(stopping == null ? 1 : 0))
                    .andExpect(jsonPath("$.skipped").value(stopping == null ? 2 : 3));
            int prepared = stopping != null ? 1 : change.equals("replace-ready") ? 3 : 2;
            assertThat(handles).hasSize(prepared * 2).noneMatch(ScheduledCredentialHandle::isPresent);
            if (stopping != null) {
                stopping.get(10, TimeUnit.SECONDS);
                service.start();
                assertThat(service.groupPackets(first.id(), 0, 10, owner).packets())
                        .allMatch(packet -> "batch.credentials-required".equals(packet.code()));
            } else {
                assertThat(service.get(last.id()).state()).isEqualTo(ManualBatchService.State.PAUSED);
                assertThatThrownBy(() -> service.get(second.id())).hasMessage("batch.not-found");
                if (change.equals("delete")) assertThatThrownBy(() -> service.get(first.id())).hasMessage("batch.not-found");
                if (change.equals("cancel")) assertThat(service.get(first.id()).state()).isEqualTo(ManualBatchService.State.CANCELLED);
                if (change.equals("pause")) {
                    assertThat(service.get(first.id()).state()).isEqualTo(ManualBatchService.State.PAUSED);
                    assertThat(service.get(first.id()).code()).isEqualTo("batch.credentials-required");
                }
                if (change.startsWith("replace")) assertThat(fixture.jdbc().queryForObject(
                        "SELECT state_json FROM download_packets WHERE packet_id=?", String.class, first.id().toString()))
                        .doesNotContain("primary", "binding-fixture");
            }
        } finally { release.countDown(); service.stop(); }
    }

    @Test
    void reclaimUsesCompletionOrderAndOwnerWhileAnUnrelatedSourceRuns() throws Exception {
        var gate = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        var fixture = service(sourceExecutor(1, ctx -> {
            var works = JsonMapper.shared().readTree(ctx.task().definitionJson()).path("works");
            if (works.isMissingNode()) {
                entered.countDown();
                try { gate.await(); } catch (InterruptedException interrupted) { throw ScheduledExecutionException.cancelled(); }
            }
            for (var item : works) ctx.workSink().submit(work(item.path("id").asString()));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            var admin = service.create(request(fixture.token(), "admin"), "fixture-secret");
            awaitCompleted(service, admin.id());
            var owner = new ProgramIdentity(java.util.UUID.randomUUID(), java.util.Set.of("core:batches.create", "fixture:batches.execute"));
            var first = service.create(request(fixture.token(), "one"), "fixture-secret", owner);
            awaitCompleted(service, first.id());
            var second = service.create(request(fixture.token(), "two"), "fixture-secret", owner);
            awaitCompleted(service, second.id());
            var entireSource = service.create(request(fixture.token()), "fixture-secret", owner);
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            downloadConfig.applyPacketRetention(new DownloadConfig.PacketRetention(4, true));
            service.settings(new PacketStore.Settings(3, 0));
            service.create(request(fixture.token(), "third"), "fixture-secret", owner);
            assertThatThrownBy(() -> service.get(first.id())).hasMessage("batch.not-found");
            assertThat(service.get(second.id()).state()).isEqualTo(ManualBatchService.State.COMPLETED);
            assertThat(service.get(admin.id()).state()).isEqualTo(ManualBatchService.State.COMPLETED);
            assertThat(service.get(entireSource.id()).state()).isEqualTo(ManualBatchService.State.RUNNING);
        } finally { gate.countDown(); service.stop(); }
    }

    @Test
    void restoreCurrentGroupAndSerializeCancelWithConcurrentAdmission() throws Exception {
        var gate = new CountDownLatch(1);
        var fixture = service(sourceExecutor(1, ctx -> {
            try {
                while (!gate.await(50, TimeUnit.MILLISECONDS)) ctx.cancellation().throwIfCancellationRequested();
            } catch (InterruptedException interrupted) {
                throw ScheduledExecutionException.cancelled();
            }
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var policy = new ManualBatchService.EnqueuePolicy(true, true, null);
        var saved = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of("group-secret"));
        when(fixture.library().enabledSelections()).thenReturn(List.of(
                new top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.Selection("primary", saved)));
        when(fixture.library().resolve(List.of("primary"))).thenReturn(saved);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            service.settings(new PacketStore.Settings(1, 0));
            // 整源包一直占用执行位；显式包在重启前后都能保留为 QUEUED。
            service.create(request(fixture.token()), "group-secret");
            var first = service.enqueue(request(fixture.token(), "one"), "group-secret", null, policy).packet();
            service.stop();
            service.start();
            var next = service.enqueue(request(fixture.token(), "two"), "group-secret", null, policy).packet();
            assertThat(next.submissionGroup()).isEqualTo(first.id());
            var http = http(fixture);
            var start = new CountDownLatch(1);
            var cancelling = executor.submit(() -> {
                start.await();
                return http.perform(post("/api/download/batches/groups/" + first.id() + "/cancel"))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            });
            var joining = executor.submit(() -> {
                start.await();
                return service.enqueue(request(fixture.token(), "three"), "group-secret", null, policy).packet();
            });
            start.countDown();
            int applied = JsonMapper.shared().readTree(cancelling.get(15, TimeUnit.SECONDS)).path("applied").asInt();
            var concurrent = joining.get(15, TimeUnit.SECONDS);
            if (first.id().equals(concurrent.submissionGroup())) {
                assertThat(applied).isEqualTo(3);
                assertThat(service.get(concurrent.id()).state()).isEqualTo(ManualBatchService.State.CANCELLED);
            } else {
                assertThat(applied).isEqualTo(2);
                assertThat(service.get(concurrent.id()).state()).isEqualTo(ManualBatchService.State.QUEUED);
            }
            var fresh = service.enqueue(request(fixture.token(), "four"), "group-secret", null, policy).packet();
            assertThat(fresh.submissionGroup()).isNotEqualTo(first.id());
            http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete("/api/download/batches/groups/" + first.id()))
                    .andExpect(status().isOk());
            service.stop();
            service.start();
            var afterDelete = service.enqueue(request(fixture.token(), "five"), "group-secret", null, policy).packet();
            assertThat(afterDelete.submissionGroup()).isEqualTo(afterDelete.id());
        } finally { gate.countDown(); service.stop(); }
    }

    private void blockPacketDeletion(Fixture fixture, java.util.UUID packet) {
        fixture.jdbc().execute("CREATE TABLE fixture_packet_reference (packet_id TEXT NOT NULL REFERENCES download_packets(packet_id))");
        fixture.jdbc().update("INSERT INTO fixture_packet_reference (packet_id) VALUES (?)", packet.toString());
    }

    @Test
    @DisplayName("迁移旧批次后按作品身份接纳任务并在发现前响应取消")
    void explicitAdmissionUsesWorkIdentityAndHonoursCancellationBeforeDiscovery() throws Exception {
        migrateExistingDatabase = true;
        var previous = new org.springframework.jdbc.core.JdbcTemplate(dataSource());
        var schema = top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry.forBuiltInPlugins();
        top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.initializer(previous, schema.contributions(),
                schema.mergedSchema(), top.sywyar.pixivdownload.i18n.TestI18nBeans.appMessages(), event -> {}).initialize();
        previous.execute("ALTER TABLE download_packet_selection DROP COLUMN initial_status");
        previous.execute("ALTER TABLE download_packet_items DROP COLUMN success_result_json");
        previous.update("INSERT INTO download_packet_selection (packet_id, work_type, work_id, signature) VALUES (?,?,?,?)",
                java.util.UUID.randomUUID().toString(), WORK, "previous-work", "previous-signature");
        var calls = new AtomicInteger();
        var fixture = service(sourceExecutor(1, context -> {
            for (var row : JsonMapper.shared().readTree(context.task().definitionJson()).path("works"))
                context.workSink().submit(work(row.path("id").asString()));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            calls.incrementAndGet();
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        try {
            assertThat(fixture.jdbc().queryForObject("SELECT signature FROM download_packet_selection WHERE initial_status IS NULL",
                    String.class)).isEqualTo("previous-signature");
            service.queuePaused(true);
            var submitted = new ManualBatchService.Request("From search", SOURCE, fixture.token(), """
                    {"format":"first","works":[{"id":"42","author":"old"}]}
                    """, null);
            var id = service.create(submitted, "fixture-secret", null).id();
            var policy = new ManualBatchService.EnqueuePolicy(false, false, null);
            var incoming = new ManualBatchService.Request("New title", SOURCE, fixture.token(), """
                    {"format":"second","works":[{"id":"42","author":"renamed"},{"id":"43"}]}
                    """, null);
            var candidate = service.enqueue(incoming, "fixture-secret", null, policy);
            var first = work("42").key();
            var second = work("43").key();
            assertThat(service.get(id).total()).isOne();
            assertThat(service.get(id).pending()).isOne();
            assertThat(service.items(id, 0, 50).undiscoveredWorks()).containsExactly(new ManualBatchService.UndiscoveredWork(first, "pending"));
            assertThat(candidate.added()).isEqualTo(1);
            assertThat(service.items(candidate.packet().id(), 0, 50).candidateWorks()).containsExactly(second);
            assertThat(service.membership(List.of(first), null)).containsExactly(new ManualBatchService.Match(first, id, false));
            service.item(candidate.packet().id(), second, ManualBatchService.ItemAction.DELETE, null);
            assertThat(service.queue(0, 20, null).candidates()).isEmpty();
            service.item(id, first, ManualBatchService.ItemAction.PAUSE, null);
            service.item(id, first, ManualBatchService.ItemAction.RESUME, null);
            service.item(id, first, ManualBatchService.ItemAction.CANCEL, null);
            assertThat(service.get(id).cancelled()).isOne();
            assertThat(service.get(id).skipped()).isZero();
            assertThat(service.items(id, 0, 50).undiscoveredWorks()).containsExactly(new ManualBatchService.UndiscoveredWork(first, "cancelled"));
            assertThat(service.membership(List.of(first), null)).isEmpty();
            var replacement = service.enqueue(submitted, "fixture-secret", null, policy);
            assertThatThrownBy(() -> service.item(id, first, ManualBatchService.ItemAction.RESUME, null))
                    .hasMessage("batch.work-already-queued");
            service.item(replacement.packet().id(), first, ManualBatchService.ItemAction.DELETE, null);
            service.queuePaused(false);
            awaitCompleted(service, id);
            assertThat(calls).hasValue(0);
            assertThat(service.items(id, 0, 50).items()).singleElement().satisfies(row -> assertThat(row.status()).isEqualTo("cancelled"));
        } finally { service.stop(); }
    }

    @Test
    void explicitPageIncludesRemainingSelectionsWhileFirstWorkIsAlreadyDiscovered() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().completeLocally(work("a"), ScheduledWorkResult.alreadyCompleted());
            entered.countDown();
            try { assertThat(release.await(10, TimeUnit.SECONDS)).isTrue(); }
            catch (InterruptedException interrupted) { throw ScheduledExecutionException.cancelled(); }
            context.workSink().submit(work("b"));
            context.workSink().submit(work("c"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            var command = new ManualBatchService.Request("Selections", SOURCE, fixture.token(), """
                    {"works":[{"id":"a"},{"id":"b"},{"id":"c"}]}
                    """, null);
            var id = service.create(command, "fixture-secret", null).id();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            service.item(id, work("b").key(), ManualBatchService.ItemAction.CANCEL, null);
            var first = service.items(id, 0, 2);
            assertThat(first.total()).isEqualTo(3);
            assertThat(first.items()).extracting(ScheduleRunQueue.Item::key).containsExactly(work("a").key());
            assertThat(first.undiscoveredWorks()).containsExactly(new ManualBatchService.UndiscoveredWork(work("b").key(), "cancelled"));
            assertThat(service.items(id, 2, 2).undiscoveredWorks()).containsExactly(
                    new ManualBatchService.UndiscoveredWork(work("c").key(), "pending"));
            assertThat(service.items(id, 4, 2).offset()).isEqualTo(3);
            assertThat(first.items().getFirst().status()).isEqualTo(ScheduleRunQueue.STATUS_SKIPPED_DOWNLOADED);
            assertThat(service.items(id, 0, 1, true).undiscoveredWorks()).extracting(row -> row.key().id()).containsExactly("b");
            var mixed = service.items(id, 1, 2, true);
            assertThat(mixed.undiscoveredWorks()).extracting(row -> row.key().id()).containsExactly("c");
            assertThat(mixed.items()).extracting(row -> row.key().id()).containsExactly("a");
            assertThat(service.items(id, Integer.MAX_VALUE, 2, true).offset()).isEqualTo(3);
            release.countDown();
            awaitCompleted(service, id);
            assertThat(service.items(id, 0, 5).items()).hasSize(3);
            assertThat(service.items(id, 0, 5).undiscoveredWorks()).isEmpty();
            assertThat(service.items(id, 0, 2, true).items()).extracting(row -> row.key().id()).containsExactly("b", "a");
            assertThat(service.items(id, 2, 2, true).items()).extracting(row -> row.key().id()).containsExactly("c");
            service.item(id, work("a").key(), ManualBatchService.ItemAction.DELETE, null);
            var hiddenSlot = service.items(id, 0, 1, false, null, true);
            assertThat(hiddenSlot.total()).isEqualTo(3);
            assertThat(hiddenSlot.items()).isEmpty();
            assertThat(hiddenSlot.undiscoveredWorks()).isEmpty();
            assertThat(service.items(id, 1, 2, false, null, true).items())
                    .extracting(row -> row.key().id()).containsExactly("b", "c");
        } finally { release.countDown(); service.stop(); }
    }

    @Test
    void submittingConcurrentlyKeepsPositionAcrossDiscoveryPaginationAndResume() throws Exception {
        var firstStarted = new CountDownLatch(1);
        var threeStarted = new CountDownLatch(3);
        var discoverMore = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var started = new CopyOnWriteArrayList<String>();
        var fixture = service(sourceExecutor(3, context -> {
            for (var item : JsonMapper.shared().readTree(context.task().definitionJson()).path("works")) {
                String id = item.path("id").asString();
                context.workSink().submit(work(id));
                if ("500".equals(id)) awaitGate(discoverMore);
            }
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), new ScheduledWorkExecutor() {
            @Override public String workType() { return WORK; }
            @Override public ScheduledWorkResult execute(ScheduledWork work, ScheduledWorkContext context)
                    throws ScheduledExecutionException {
                String id = work.key().id();
                started.add(id);
                if ("500".equals(id)) firstStarted.countDown();
                threeStarted.countDown();
                awaitGate(finish);
                return ScheduledWorkResult.completed();
            }
        }, false, false, context -> ScheduledGuardDecision.proceed(), """
                {"type":"object","examples":[{}],"properties":{"works":{"type":"array","maxItems":5}},
                 "x-packet-items":{"array":"/works","workType":"fixture-work","id":"/id"}}
                """, task -> Thread.startVirtualThread(task));
        var service = fixture.service();
        try {
            service.settings(new PacketStore.Settings(3, 0));
            var submission = new ManualBatchService.EnqueuePolicy(false, false, null);
            var draft = service.enqueue(request(fixture.token(), "500", "400", "300", "200", "100"), "fixture-secret",
                    null, submission).packet();
            var id = draft.id();
            assertThat(service.items(id, 0, 5).candidateWorks()).extracting(ScheduledWorkKey::id)
                    .containsExactly("500", "400", "300", "200", "100");
            service.submitCandidates(null, List.of(new ManualBatchService.CandidateStamp(id, draft.candidateRevision())), false);
            assertThat(firstStarted.await(10, TimeUnit.SECONDS)).isTrue();
            var first = service.items(id, 0, 2, true);
            assertThat(first.workOrder()).extracting(ScheduledWorkKey::id).containsExactly("500", "400");
            var waiting = service.items(id, 0, 5, true, ManualBatchService.WorkCategory.PENDING);
            assertThat(waiting.undiscoveredWorks()).extracting(row -> row.key().id()).containsExactly("400", "300", "200", "100");

            discoverMore.countDown();
            assertThat(threeStarted.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(started).containsExactlyInAnyOrder("500", "400", "300");
            var second = service.items(id, 2, 1, true);
            assertThat(second.items()).extracting(row -> row.key().id()).containsExactly("300");
            assertThat(second.offPageActiveWork().key().id()).isEqualTo("500");
            var export = service.items(id, 0, 5, false, null, true);
            assertThat(export.workOrder()).extracting(ScheduledWorkKey::id).containsExactly("500", "400", "300", "200", "100");

            service.queuePaused(true);
            finish.countDown();
            awaitIdle(service);
            service.queuePaused(false);
            awaitCompleted(service, id);
            assertThat(service.items(id, 0, 5).items()).extracting(row -> row.key().id())
                    .containsExactly("500", "400", "300", "200", "100");
            assertThat(started).containsExactlyInAnyOrder("500", "400", "300", "200", "100");
        } finally {
            discoverMore.countDown();
            finish.countDown();
            service.stop();
        }
    }

    private static void awaitGate(CountDownLatch latch) throws ScheduledExecutionException {
        try { assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue(); }
        catch (InterruptedException interrupted) { throw ScheduledExecutionException.cancelled(); }
    }

    @Test
    @DisplayName("旧下载包升级后恢复提交顺序并持久保留删除结果")
    void restoresSubmittedOrderForExistingPacketsOnStartup() {
        migrateExistingDatabase = true;
        var fixture = service(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            var policy = new ManualBatchService.EnqueuePolicy(false, false, null);
            var draft = service.enqueue(request(fixture.token(), "30", "10", "20"), "fixture-secret", null, policy).packet();
            service.stop();
            fixture.jdbc().execute("DROP INDEX idx_packet_selection_order");
            fixture.jdbc().execute("ALTER TABLE download_packet_selection DROP COLUMN ordinal");
            var schema = top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry.forBuiltInPlugins();
            top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.initializer(fixture.jdbc(), schema.contributions(),
                    schema.mergedSchema(), top.sywyar.pixivdownload.i18n.TestI18nBeans.appMessages(), event -> {}).initialize();
            service.start();
            assertThat(service.items(draft.id(), 0, 3, false, null, true).candidateWorks()).extracting(ScheduledWorkKey::id)
                    .containsExactly("30", "10", "20");
            service.item(draft.id(), work("10").key(), ManualBatchService.ItemAction.DELETE, null);
            service.stop();
            service.start();
            assertThat(service.items(draft.id(), 0, 3).candidateWorks()).extracting(ScheduledWorkKey::id)
                    .containsExactly("30", "20");
            assertThat(fixture.jdbc().queryForList("SELECT ordinal FROM download_packet_selection ORDER BY ordinal", Long.class))
                    .containsExactly(0L, 2L);
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void exportPagesKeepEverySelectedWorkWhenTheLastWorkIsDiscoveredFirst(boolean startFromCandidate) throws Exception {
        var entered = new CountDownLatch(1);
        var discover = new CountDownLatch(1);
        var published = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var fixture = service(sourceExecutor(1, context -> {
            entered.countDown();
            try {
                assertThat(discover.await(10, TimeUnit.SECONDS)).isTrue();
                context.workSink().completeLocally(work(startFromCandidate ? "1001" : "1201"), ScheduledWorkResult.alreadyCompleted());
                published.countDown();
                assertThat(finish.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException interrupted) {
                throw ScheduledExecutionException.cancelled();
            }
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> ScheduledWorkResult.completed()), false, false, context -> ScheduledGuardDecision.proceed(), """
                {"type":"object","examples":[{}],"properties":{"works":{"type":"array","maxItems":201}},
                 "x-packet-items":{"array":"/works","workType":"fixture-work","id":"/id"}}
                """);
        String[] expected = java.util.stream.IntStream.rangeClosed(1001, 1201).mapToObj(Integer::toString).toArray(String[]::new);
        var service = fixture.service();
        try {
            java.util.UUID id;
            ManualBatchService.Items first;
            if (startFromCandidate) {
                expected = List.of(expected).reversed().toArray(String[]::new);
                var draft = service.enqueue(request(fixture.token(), expected), "fixture-secret", null,
                        new ManualBatchService.EnqueuePolicy(false, false, null)).packet();
                id = draft.id();
                first = service.items(id, 0, 200, false, null, true);
                assertThat(first.candidateWorks()).hasSize(200);
                assertThat(service.items(id, 0, 1).candidateWorks()).containsExactly(work("1201").key());
                service.submitCandidates(null, List.of(new ManualBatchService.CandidateStamp(id, draft.candidateRevision())), false);
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            } else {
                id = service.create(request(fixture.token(), expected), "fixture-secret").id();
                assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
                first = service.items(id, 0, 200, false, null, true);
            }
            assertThat(first.total()).isEqualTo(201);
            assertThat(first.items()).isEmpty();
            var ids = new java.util.ArrayList<>(startFromCandidate
                    ? first.candidateWorks().stream().map(ScheduledWorkKey::id).toList()
                    : first.undiscoveredWorks().stream().map(row -> row.key().id()).toList());
            if (startFromCandidate) {
                var last = service.items(id, 200, 200, false, null, true);
                assertThat(last.total()).isEqualTo(201);
                var beforeDiscovery = new java.util.ArrayList<>(ids);
                last.undiscoveredWorks().forEach(row -> beforeDiscovery.add(row.key().id()));
                assertThat(beforeDiscovery).containsExactly(expected);
            }
            discover.countDown();
            assertThat(published.await(10, TimeUnit.SECONDS)).isTrue();
            var second = http(fixture).perform(get("/api/download/batches/{id}/items", id)
                            .param("offset", "200").param("limit", "200").param("exportOrder", "true"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(201))
                    .andExpect(jsonPath("$.items[0].status").value("skipped-downloaded"))
                    .andReturn().getResponse().getContentAsByteArray();
            var page = JsonMapper.shared().readTree(second);
            assertThat(page.at("/exportInfo/revision").asString()).isEqualTo(first.exportInfo().revision());
            assertThat(service.items(id, 0, 1, true, null, true).exportInfo()).isNull();
            for (var row : page.path("items")) ids.add(row.path("key").path("id").asString());
            for (var row : page.path("undiscoveredWorks")) ids.add(row.path("key").path("id").asString());
            assertThat(ids).containsExactly(expected);
            assertThat(service.items(id, 200, 200).items()).extracting(row -> row.key().id()).containsExactly(expected[200]);
        } finally {
            discover.countDown();
            finish.countDown();
            service.stop();
        }
    }

    @Test
    @DisplayName("作品列表按计数类别筛选，包含同类未发现作品，非法类别返回 400")
    void itemsFilterByCountCategory() throws Exception {
        var executed = new CopyOnWriteArrayList<String>();
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var next = new CountDownLatch(1);
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("a"));
            try { assertThat(next.await(10, TimeUnit.SECONDS)).isTrue(); }
            catch (InterruptedException interrupted) { throw ScheduledExecutionException.cancelled(); }
            context.workSink().submit(work("c"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), blockingFirstWork(executed, running, release));
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var id = service.create(new ManualBatchService.Request("Categories", SOURCE, fixture.token(), """
                    {"works":[{"id":"a"},{"id":"b"},{"id":"c"}]}
                    """, null), "fixture-secret", null).id();
            assertThat(running.await(10, TimeUnit.SECONDS)).isTrue();
            service.item(id, work("c").key(), ManualBatchService.ItemAction.PAUSE, null);
            var expected = java.util.Map.of(ManualBatchService.WorkCategory.ACTIVE, List.of("a"),
                    ManualBatchService.WorkCategory.PENDING, List.of("b"), ManualBatchService.WorkCategory.PAUSED, List.of("c"));
            for (var category : ManualBatchService.WorkCategory.values()) {
                var page = service.items(id, 0, 10, true, category);
                var ids = java.util.stream.Stream.concat(page.items().stream().map(row -> row.key().id()),
                        page.undiscoveredWorks().stream().map(row -> row.key().id())).toList();
                assertThat(ids).as(category.name()).isEqualTo(expected.getOrDefault(category, List.of()));
                assertThat(page.total()).as(category.name()).isEqualTo(ids.size());
            }
            var view = service.get(id);
            assertThat(List.of(view.active(), view.pending(), view.paused())).containsExactly(1L, 1L, 1L);
            var waiting = service.items(id, 0, 10, false, ManualBatchService.WorkCategory.PENDING);
            assertThat(waiting.undiscoveredWorks()).containsExactly(new ManualBatchService.UndiscoveredWork(work("b").key(), "pending"));
            assertThat(waiting.offPageActiveWork().key().id()).isEqualTo("a");
            assertThat(service.items(id, 0, 10, false, ManualBatchService.WorkCategory.PAUSED).undiscoveredWorks())
                    .containsExactly(new ManualBatchService.UndiscoveredWork(work("c").key(), "held"));
            service.item(id, work("b").key(), ManualBatchService.ItemAction.CANCEL, null);
            assertThat(service.items(id, 0, 10, false, ManualBatchService.WorkCategory.CANCELLED).undiscoveredWorks())
                    .containsExactly(new ManualBatchService.UndiscoveredWork(work("b").key(), "cancelled"));
            assertThat(service.items(id, 0, 10, false, ManualBatchService.WorkCategory.PENDING).total()).isZero();
            mvc.perform(get("/api/download/batches/{id}/items", id).param("category", "cancelled"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                    .andExpect(jsonPath("$.undiscoveredWorks[0].key.id").value("b"));
            for (var invalid : List.of("Cancelled", "unknown", ""))
                mvc.perform(get("/api/download/batches/{id}/items", id).param("category", invalid))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_TOOL_REQUEST"));
            next.countDown();
            release.countDown();
            assertThat(awaitIdle(service).state()).isEqualTo(ManualBatchService.State.PAUSED);
            assertThat(executed).containsExactly("a");
            assertThat(service.items(id, 0, 10, true, ManualBatchService.WorkCategory.COMPLETED).items())
                    .extracting(row -> row.key().id()).containsExactly("a");
            var held = service.items(id, 0, 10, false, ManualBatchService.WorkCategory.PAUSED);
            assertThat(held.items()).extracting(ScheduleRunQueue.Item::status).containsExactly("held");
            assertThat(held.undiscoveredWorks()).isEmpty();
        } finally { next.countDown(); release.countDown(); service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void discoveryRespectsExistingReservationsOfTheSamePrincipal(boolean samePrincipal) throws Exception {
        var calls = new AtomicInteger();
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("42"));
            context.workSink().submit(work("43"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            calls.incrementAndGet();
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        try {
            var identity = samePrincipal ? null : new top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity(
                    java.util.UUID.randomUUID(), java.util.Set.of("core:batches.create", "fixture:batches.execute"));
            var explicit = new ManualBatchService.Request("Candidate", SOURCE, fixture.token(), """
                    {"works":[{"id":"42"}]}
                    """, null);
            var candidate = service.enqueue(explicit, null, identity, new ManualBatchService.EnqueuePolicy(false, false, null));
            if (samePrincipal) {
                var json = JsonMapper.shared();
                var body = json.createObjectNode().put("name", "Direct").put("sourceType", SOURCE).put("activationToken", fixture.token());
                body.set("definition", json.readTree(explicit.definitionJson()));
                http(fixture).perform(post("/api/download/batches").contentType("application/json").content(json.writeValueAsBytes(body)))
                        .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.work-in-candidate"));
            }
            var id = service.create(request(fixture.token()), "fixture-secret", null).id();
            awaitCompleted(service, id);
            assertThat(calls).hasValue(samePrincipal ? 1 : 2);
            assertThat(service.items(candidate.packet().id(), 0, 10).candidateWorks()).containsExactly(work("42").key());
        } finally { service.stop(); }
    }

    @Test
    void replaceCandidatesRollsBackAndReplaysWithoutRemovingNewerOrForeignCandidates() {
        var fixture = service(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            service.queuePaused(true);
            var add = new ManualBatchService.EnqueuePolicy(false, false, java.util.UUID.randomUUID());
            var original = request(fixture.token());
            var old = service.enqueue(original, null, null, add).packet().id();
            var key = new top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity(java.util.UUID.randomUUID(),
                    java.util.Set.of("core:batches.create", "fixture:batches.execute"));
            var foreign = service.enqueue(original, null, key, add).packet().id();
            var replacement = new ManualBatchService.Request("Replacement", SOURCE, fixture.token(), """
                    {"works":[{"id":"replacement"}]}
                    """, null);
            var queue = service.queue(0, 1, null);
            var replace = new ManualBatchService.EnqueuePolicy(false, false, java.util.UUID.randomUUID(), queue.candidateSnapshot());
            assertThatThrownBy(() -> service.enqueue(replacement, null, key, replace))
                    .isInstanceOf(top.sywyar.pixivdownload.setup.ProgramAccess.MissingPermission.class);
            blockPacketDeletion(fixture, old);
            assertThatThrownBy(() -> service.enqueue(replacement, null, null, replace)).isInstanceOf(RuntimeException.class);
            assertThat(service.queue(0, 1, null).candidates()).extracting(ManualBatchService.View::id).containsExactly(old);
            assertThat(service.enqueue(original, null, null, add).packet().id()).isEqualTo(old);
            fixture.jdbc().execute("DROP TABLE fixture_packet_reference");
            var result = service.enqueue(replacement, null, null, replace);
            assertThat(result.added()).isOne();
            assertThat(service.queue(0, 1, null).candidates()).extracting(ManualBatchService.View::id).containsExactly(result.packet().id());
            var newer = service.enqueue(original, null, null, new ManualBatchService.EnqueuePolicy(false, false, null));
            assertThat(service.enqueue(replacement, null, null, replace).packet().id()).isEqualTo(result.packet().id());
            service.delete(result.packet().id(), result.packet().candidateRevision());
            assertThatThrownBy(() -> service.enqueue(replacement, null, null, replace)).hasMessage("batch.action-changed");
            assertThat(service.queue(0, 1, null).candidates()).extracting(ManualBatchService.View::id).containsExactly(newer.packet().id());
            assertThat(service.queue(0, 1, key).candidates()).extracting(ManualBatchService.View::id).containsExactly(foreign);

            var submitted = service.create(replacement, null, null).id();
            var snapshot = service.queue(0, 1, null).candidateSnapshot();
            var duplicate = service.enqueue(replacement, null, null,
                    new ManualBatchService.EnqueuePolicy(false, false, java.util.UUID.randomUUID(), snapshot));
            assertThat(duplicate.added()).isZero();
            assertThat(duplicate.packet().id()).isEqualTo(submitted);
            assertThat(service.queue(0, 1, null).candidates()).isEmpty();
            assertThat(service.queue(0, 1, key).candidates()).hasSize(1);
        } finally { service.stop(); }
    }

    @Test
    void candidateMergeRequiresTheSameSourcePublication() throws Exception {
        var executed = new CopyOnWriteArrayList<String>();
        var source = sourceExecutor(1, context -> {
            for (var row : JsonMapper.shared().readTree(context.task().definitionJson()).path("works")) {
                context.workSink().submit(work(row.path("id").asString()));
            }
            return ScheduledDiscoveryResult.withoutCheckpoint();
        });
        var executor = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(call -> {
            ScheduledWork item = call.getArgument(0);
            executed.add(item.key().id());
            return ScheduledWorkResult.completed();
        }).when(executor).execute(any(), any());
        var fixture = service(source, executor);
        var service = fixture.service();
        try {
            var policy = new ManualBatchService.EnqueuePolicy(false, false, null);
            var first = service.enqueue(request(fixture.token(), "A"), "fixture-secret", null, policy).packet();
            var merged = service.enqueue(request(fixture.token(), "A2"), "fixture-secret", null, policy);
            assertThat(merged.added()).isOne();
            assertThat(merged.packet().id()).isEqualTo(first.id());
            assertThat(merged.packet().total()).isEqualTo(2);

            ScheduledSourceDescriptor descriptor;
            try (var planning = fixture.registry().prepareSource(SOURCE).orElseThrow()) {
                assertThat(fixture.registry().activate(planning)).isTrue();
                descriptor = planning.descriptor().orElseThrow();
            }
            assertThat(ScheduleCapabilityRegistryTestAccess.withdraw(fixture.registry(), fixture.workPublication())).isPresent();
            var replacement = bindingBundle(new ScheduleCapabilityOwner("fixture", "fixture-package", 2),
                    source, executor, fixture.policy(), guard(context -> ScheduledGuardDecision.proceed()));
            ScheduleCapabilityRegistryTestAccess.publish(fixture.registry(), ScheduleOwnerBundle.prepare(
                    replacement.owner(), List.of(descriptor), replacement.sourceExecutors(), replacement.workExecutors(),
                    replacement.credentialPolicies(), replacement.guards()));
            String token = activationToken(fixture.registry());
            assertThat(token).isNotEqualTo(fixture.token());
            var fresh = service.enqueue(request(token, "B"), "fixture-secret", null, policy);
            assertThat(fresh.added()).isOne();
            assertThat(fresh.packet().id()).isNotEqualTo(first.id());
            assertThat(service.get(first.id())).isEqualTo(merged.packet());
            service.submitCandidates(null, List.of(new ManualBatchService.CandidateStamp(fresh.packet().id(), fresh.packet().candidateRevision())), false);
            awaitCompleted(service, fresh.packet().id());
            assertThat(executed).containsExactly("B");
            assertThat(service.get(first.id()).state()).isEqualTo(ManualBatchService.State.CANDIDATE);
        } finally { service.stop(); }
    }

    @Test
    void validSelectionStartsANewCandidateWhenTheCombinedDefinitionExceedsTheSourceLimit() {
        var fixture = service(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            var policy = new ManualBatchService.EnqueuePolicy(false, false, null);
            java.util.function.Function<List<String>, ManualBatchService.Request> command = ids -> {
                var definition = JsonMapper.shared().createObjectNode();
                var works = definition.putArray("works");
                ids.forEach(id -> works.addObject().put("id", id));
                return new ManualBatchService.Request("Selection", SOURCE, fixture.token(), definition.toString(), null);
            };
            var first = service.enqueue(command.apply(List.of("1", "2", "3")), null, null, policy);
            var next = service.enqueue(command.apply(List.of("4")), null, null, policy);
            assertThat(next.packet().id()).isNotEqualTo(first.packet().id());
            assertThat(next.added()).isOne();
            assertThatThrownBy(() -> service.enqueue(command.apply(List.of("5","6","7","8")), null, null, policy))
                    .isInstanceOf(top.sywyar.pixivdownload.plugin.api.contract.InputFieldException.class).hasMessage("maxItems");
            assertThat(service.queue(0, 1, null).candidates()).hasSize(2);
        } finally { service.stop(); }
    }

    @Test
    void failedPacketInsertDoesNotConsumeTheSubmissionId() {
        var fixture = service(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            service.queuePaused(true);
            service.create(request(fixture.token()), null, null);
            var command = new ManualBatchService.Request("Retry after rejected insert", SOURCE, fixture.token(), "{}", null);
            var policy = new ManualBatchService.EnqueuePolicy(false, false, java.util.UUID.randomUUID());
            fixture.jdbc().execute("CREATE UNIQUE INDEX fixture_single_packet ON download_packets ((1))");
            assertThatThrownBy(() -> service.enqueue(command, null, null, policy)).isInstanceOf(RuntimeException.class);
            assertThat(fixture.jdbc().queryForObject("SELECT COUNT(*) FROM download_packet_receipts", Long.class)).isZero();
            assertThat(service.queue(0, 20, null).candidates()).isEmpty();

            fixture.jdbc().execute("DROP INDEX fixture_single_packet");
            var accepted = service.enqueue(command, null, null, policy);
            assertThat(accepted.added()).isOne();
            assertThat(service.enqueue(command, null, null, policy)).isEqualTo(accepted);
            assertThat(fixture.jdbc().queryForObject("SELECT COUNT(*) FROM download_packet_receipts", Long.class)).isOne();
        } finally { service.stop(); }
    }

    @Test
    void explicitAdmissionNeedsAPreparedListAndReplaysTheOriginalCountIncludingDuplicates() throws Exception {
        var source = spy(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()));
        var fixture = service(source, workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var mvc = http(fixture);
        String root = "/api/download/batches/queue/";
        String submission = java.util.UUID.randomUUID().toString();
        var body = JsonMapper.shared().createObjectNode().put("name", "Fixture").put("sourceType", SOURCE)
                .put("activationToken", "retired");
        body.set("definition", JsonMapper.shared().readTree(request("retired", "101", "102", "103").definitionJson()));
        try {
            mvc.perform(post(root + "enqueue").param("submissionId", submission)
                            .contentType("application/json").content(body.toString()))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.source-changed"));
            verify(source, never()).prepare(any());
            mvc.perform(get(root + "receipts/" + submission)).andExpect(status().isNoContent());
            assertThat(service.queue(0, 1, null).capacityUsed()).isZero();
            body.put("activationToken", fixture.token());
            mvc.perform(post(root + "enqueue").param("expectedItems", "0").param("submissionId", submission)
                            .contentType("application/json").content(body.toString()))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("/expectedItems"));
            mvc.perform(post(root + "enqueue").param("expectedItems", "4").param("submissionId", submission)
                            .contentType("application/json").content(body.toString()))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.items-unconfirmed"));
            mvc.perform(get(root + "receipts/" + submission)).andExpect(status().isNoContent());
            var draft = new ManualBatchService.EnqueuePolicy(false, false, null);
            service.enqueue(request(fixture.token(), "101", "102"), null, null, draft);
            var response = mvc.perform(post(root + "enqueue").param("submissionId", submission).param("expectedItems", "3")
                            .contentType("application/json").content(body.toString()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.itemCount").value(3))
                    .andExpect(jsonPath("$.added").value(1)).andExpect(jsonPath("$.packet.pending").value(3))
                    .andReturn().getResponse().getContentAsByteArray();
            String id = JsonMapper.shared().readTree(response).at("/packet/id").asString();
            mvc.perform(get("/api/download/batches/" + id + "/items")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(3));
            String duplicate = java.util.UUID.randomUUID().toString();
            mvc.perform(post(root + "enqueue").param("submissionId", duplicate).param("expectedItems", "3")
                            .contentType("application/json").content(body.toString()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.added").value(0)).andExpect(jsonPath("$.itemCount").value(3));
            service.stop();
            service.start();
            for (String key : List.of(submission, duplicate)) {
                mvc.perform(get(root + "receipts/" + key)).andExpect(status().isOk())
                        .andExpect(jsonPath("$.added").value(key.equals(submission) ? 1 : 0))
                        .andExpect(jsonPath("$.itemCount").value(3));
            }
            mvc.perform(post(root + "enqueue").param("submissionId", submission).param("expectedItems", "2")
                            .contentType("application/json").content(body.toString()))
                    .andExpect(status().isConflict());
        } finally { service.stop(); }
    }

    private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder enqueueRequest(
            Fixture fixture, java.util.UUID submission, String... works) {
        var body = JsonMapper.shared().createObjectNode().put("name", "Fixture").put("sourceType", SOURCE)
                .put("activationToken", fixture.token());
        body.set("definition", JsonMapper.shared().readTree(request(fixture.token(), works).definitionJson()));
        return post("/api/download/batches/queue/enqueue").param("submissionId", submission.toString())
                .header(top.sywyar.pixivdownload.core.web.AcquisitionCredentialResolver.HEADER_NAME, "fixture-secret")
                .contentType("application/json").content(body.toString());
    }

    @Test
    void importedChunksRespectTheSourceLimitAndCountEverySelectedWork() throws Exception {
        var fixture = service(sourceExecutor(1, ctx -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(ctx -> ScheduledWorkResult.completed()));
        var mvc = http(fixture);
        try {
            mvc.perform(enqueueRequest(fixture, java.util.UUID.randomUUID(), "101", "102", "103", "104").param("expectedItems", "4"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_TOOL_REQUEST"))
                    .andExpect(jsonPath("$.field").value("/definition/works")).andExpect(jsonPath("$.reason").value("maxItems"));
            for (String[] works : List.of(new String[]{"101", "102", "103"}, new String[]{"104"})) {
                var id = java.util.UUID.randomUUID();
                mvc.perform(enqueueRequest(fixture, id, works).param("expectedItems", Integer.toString(works.length)))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.added").value(works.length))
                        .andExpect(jsonPath("$.itemCount").value(works.length));
                mvc.perform(get("/api/download/batches/queue/receipts/" + id)).andExpect(status().isOk())
                        .andExpect(jsonPath("$.itemCount").value(works.length));
            }
            var candidates = fixture.service().queue(0, 1, null).candidates();
            assertThat(candidates).extracting(ManualBatchService.View::total).containsExactly(3, 1);
        } finally { fixture.service().stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @DisplayName("不同来源的作品列表约束同时控制输入校验和去重后的分包边界")
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', value = {
            "\"$defs\":{\"list limit\":%s},\"properties\":{\"works\":{\"$ref\":\"#/$defs/list%%20limit\"}}|minItems|maxItems",
            "\"$defs\":{\"selected\":%s},\"properties\":{\"works\":{\"$ref\":\"#/$defs/s%%65lected\"}}|minItems|maxItems",
            "\"$defs\":{\"list\":{\"$anchor\":\"selected\",\"allOf\":[%s]}},\"properties\":{\"works\":{\"$ref\":\"#selected\"}}|minItems|maxItems",
            "\"patternProperties\":{\"^works$\":%s}|minItems|maxItems",
            "\"if\":{\"required\":[\"works\"]},\"then\":{\"properties\":{\"works\":%s}}|minItems|maxItems",
            "\"dependentSchemas\":{\"works\":{\"properties\":{\"works\":%s}}}|minItems|maxItems",
            "\"properties\":{\"works\":{\"anyOf\":[%s,{\"type\":\"null\"}]}}|minItems|maxItems",
            "\"properties\":{\"works\":{\"oneOf\":[%s,{\"type\":\"null\"}]}}|oneOf|oneOf",
            "\"oneOf\":[{\"type\":\"object\",\"properties\":{\"works\":%s}},{\"type\":\"null\"}]|minItems|maxItems",
            "\"oneOf\":[{\"type\":\"object\",\"properties\":{\"works\":%s}},{\"const\":null}]|minItems|maxItems",
            "\"oneOf\":[{\"type\":\"object\",\"properties\":{\"works\":%s}},{\"type\":[\"null\",\"string\"]}]|minItems|maxItems",
            "\"oneOf\":[{\"type\":\"object\",\"properties\":{\"works\":%s}},false]|minItems|maxItems",
            "\"oneOf\":[{\"type\":\"object\",\"properties\":{\"works\":%s}},{\"allOf\":[{\"type\":\"null\"}]}]|minItems|maxItems",
            "\"allOf\":[{\"oneOf\":[{\"type\":\"object\",\"properties\":{\"works\":%s}},{\"type\":\"null\"}]}]|minItems|maxItems",
            "\"$defs\":{\"input\":{\"oneOf\":[{\"type\":\"object\",\"properties\":{\"works\":%s}},{\"type\":\"null\"}]}},\"$ref\":\"#/$defs/input\"|minItems|maxItems"
    })
    void explicitListLimitsFollowLocalReferencesAndMatchingProperties(String fields, String tooFew, String tooMany) throws Exception {
        var fixture = explicitListFixture(fields);
        var mvc = http(fixture);
        try {
            for (var ids : List.of(new String[]{"101"}, new String[]{"101", "102", "103", "104", "105"})) {
                mvc.perform(enqueueRequest(fixture, java.util.UUID.randomUUID(), ids).param("expectedItems", Integer.toString(ids.length)))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("/definition/works"))
                        .andExpect(jsonPath("$.reason").value(ids.length == 1 ? tooFew : tooMany));
            }
            for (var ids : List.of(new String[]{"101", "102", "103"}, new String[]{"104", "105"})) {
                mvc.perform(enqueueRequest(fixture, java.util.UUID.randomUUID(), ids).param("expectedItems", Integer.toString(ids.length)))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.added").value(ids.length));
            }
            // 只有一个新作品时能补满已有包，但不能另开一个小于下限的包。
            mvc.perform(enqueueRequest(fixture, java.util.UUID.randomUUID(), "101", "106").param("expectedItems", "2"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.added").value(1)).andExpect(jsonPath("$.itemCount").value(2));
            mvc.perform(enqueueRequest(fixture, java.util.UUID.randomUUID(), "101", "107").param("expectedItems", "2"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("/definition/works"));
            assertThat(fixture.service().queue(0, 1, null).candidates()).extracting(ManualBatchService.View::total).containsExactly(3, 3);
        } finally { fixture.service().stop(); }
    }

    @Test
    @DisplayName("提交回执按原始数量记录，跨包去重与重试不会再次入队，拒绝时不写回执")
    void explicitListReceiptsSurviveDeduplicationAndReplay() throws Exception {
        var fixture = explicitListFixture("\"properties\":{\"works\":%s}");
        var mvc = http(fixture);
        try {
            for (var ids : List.of(new String[]{"101"}, new String[]{"101", "102", "103", "104", "105"})) {
                var id = java.util.UUID.randomUUID();
                mvc.perform(enqueueRequest(fixture, id, ids).param("expectedItems", Integer.toString(ids.length)))
                        .andExpect(status().isBadRequest());
                mvc.perform(get("/api/download/batches/queue/receipts/" + id)).andExpect(status().isNoContent());
            }
            for (var ids : List.of(new String[]{"101", "102", "103"}, new String[]{"104", "105"})) {
                var id = java.util.UUID.randomUUID();
                mvc.perform(enqueueRequest(fixture, id, ids).param("expectedItems", Integer.toString(ids.length)))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.added").value(ids.length));
                mvc.perform(get("/api/download/batches/queue/receipts/" + id))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.itemCount").value(ids.length));
            }
            var duplicate = java.util.UUID.randomUUID();
            mvc.perform(enqueueRequest(fixture, duplicate, "101", "104").param("expectedItems", "2"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.added").value(0)).andExpect(jsonPath("$.itemCount").value(2));
            var shortSlice = java.util.UUID.randomUUID();
            mvc.perform(enqueueRequest(fixture, shortSlice, "101", "106").param("expectedItems", "2"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.added").value(1)).andExpect(jsonPath("$.itemCount").value(2));
            mvc.perform(enqueueRequest(fixture, shortSlice, "101", "106").param("expectedItems", "2"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.added").value(1));
            var invalid = java.util.UUID.randomUUID();
            mvc.perform(enqueueRequest(fixture, invalid, "101", "107").param("expectedItems", "2"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("/definition/works"));
            mvc.perform(get("/api/download/batches/queue/receipts/" + invalid)).andExpect(status().isNoContent());
            assertThat(fixture.service().queue(0, 1, null).candidates()).extracting(ManualBatchService.View::total).containsExactly(3, 3);
        } finally { fixture.service().stop(); }
    }

    private Fixture explicitListFixture(String fields) throws Exception {
        var limits = """
                {"type":"array","items":{"type":"object","properties":{"id":{"type":"string"}}},"minItems":2,"maxItems":3}
                """;
        return service(sourceExecutor(1, ctx -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(ctx -> ScheduledWorkResult.completed()), false, false, ctx -> ScheduledGuardDecision.proceed(),
                """
                {"type":"object","examples":[{"works":[{"id":"101"},{"id":"102"}]}],%s,
                 "x-packet-items":{"array":"/works","workType":"fixture-work","id":"/id"}}
                """.formatted(fields.formatted(limits)));
    }

    @Test
    void membershipForEnqueueUsesTheSubmittingIdentityEvenWhenAnAdminCanSeeOtherPackets() throws Exception {
        var fixture = service(sourceExecutor(1, ctx -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(ctx -> ScheduledWorkResult.completed()), false, false, ctx -> ScheduledGuardDecision.proceed(),
                """
                {"type":"object","examples":[{"works":[{"id":"101"},{"id":"102"}]}],
                 "properties":{"works":{"type":"array","minItems":2,"maxItems":3}},
                 "x-packet-items":{"array":"/works","workType":"fixture-work","id":"/id"}}
                """);
        var mvc = http(fixture);
        var owner = new ProgramIdentity(java.util.UUID.randomUUID(),
                java.util.Set.of("core:batches.read", "core:batches.create", "fixture:batches.execute"));
        String path = "/api/download/batches/queue/membership";
        var keys = JsonMapper.shared().writeValueAsBytes(java.util.Map.of("keys",
                List.of(work("101").key(), work("102").key(), work("103").key())));
        try {
            mvc.perform(enqueueRequest(fixture, java.util.UUID.randomUUID(), "100", "101", "102"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.added").value(3));
            mvc.perform(enqueueRequest(fixture, java.util.UUID.randomUUID(), "103", "107")
                            .requestAttr(ProgramIdentity.REQUEST_ATTRIBUTE, owner))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.added").value(2));
            mvc.perform(post(path).contentType("application/json").content(keys))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.matches.length()").value(3));
            mvc.perform(post(path).param("forEnqueue", "true").contentType("application/json").content(keys))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.matches.length()").value(2));
            for (String value : List.of("true", "false"))
                mvc.perform(post(path).param("forEnqueue", value).requestAttr(ProgramIdentity.REQUEST_ATTRIBUTE, owner)
                                .contentType("application/json").content(keys))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.matches.length()").value(1))
                        .andExpect(jsonPath("$.matches[0].key.id").value("103"));

            var rejected = java.util.UUID.randomUUID();
            mvc.perform(enqueueRequest(fixture, rejected, "101", "102", "103").param("expectedItems", "3"))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.reason").value("minItems"))
                    .andExpect(jsonPath("$.field").value("/definition/works"));
            mvc.perform(get("/api/download/batches/queue/receipts/" + rejected)).andExpect(status().isNoContent());
            mvc.perform(enqueueRequest(fixture, java.util.UUID.randomUUID(), "101", "102").param("expectedItems", "2"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.itemCount").value(2)).andExpect(jsonPath("$.added").value(0));
            mvc.perform(enqueueRequest(fixture, java.util.UUID.randomUUID(), "103", "104", "105").param("expectedItems", "3"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.itemCount").value(3)).andExpect(jsonPath("$.added").value(3));
        } finally { fixture.service().stop(); }
    }

    @Test
    void unannotatedListsRunAsWholeSourcesButNeverAcknowledgeAnItemCount() throws Exception {
        var source = sourceExecutor(1, context -> {
            for (var row : JsonMapper.shared().readTree(context.task().definitionJson()).path("works"))
                context.workSink().submit(work(row.path("id").asString()));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        });
        var work = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        var fixture = service(source, work, false, false, ctx -> ScheduledGuardDecision.proceed(),
                """
                {"type":"object","examples":[{}],"properties":{"works":{"type":"array","maxItems":3}}}
                """);
        var service = fixture.service();
        var mvc = http(fixture);
        var submission = java.util.UUID.randomUUID();
        try {
            mvc.perform(enqueueRequest(fixture, submission, "101", "102").param("expectedItems", "2"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.items-unconfirmed"));
            mvc.perform(get("/api/download/batches/queue/receipts/" + submission)).andExpect(status().isNoContent());
            mvc.perform(enqueueRequest(fixture, submission, "101", "102"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.added").value(1))
                    .andExpect(jsonPath("$.itemCount").value(0));
            var packet = service.queue(0, 1, null).candidates().getFirst();
            mvc.perform(enqueueRequest(fixture, submission, "101", "102").param("expectedItems", "2"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.items-unconfirmed"));
            service.submitCandidates(null, List.of(new ManualBatchService.CandidateStamp(packet.id(), packet.candidateRevision())), false);
            awaitCompleted(service, packet.id());
            assertThat(service.get(packet.id()).completed()).isEqualTo(2);
            verify(work, times(2)).execute(any(), any());
        } finally { service.stop(); }
    }

    @Test
    @DisplayName("旧回执不能确认迁移后的候选项，删除无效候选项后可以重试")
    void oldUnverifiedReceiptCannotAcknowledgeAMigrationAndDeletingTheInvalidCandidateAllowsRetry() throws Exception {
        migrateExistingDatabase = true;
        var source = sourceExecutor(1, ctx -> ScheduledDiscoveryResult.withoutCheckpoint());
        var work = workExecutor(ctx -> ScheduledWorkResult.completed());
        var before = service(source, work);
        var submission = java.util.UUID.randomUUID();
        var policy = new ManualBatchService.EnqueuePolicy(false, false, submission, null, false, 3);
        ManualBatchService.View draft;
        try {
            draft = before.service().enqueue(request(before.token(), "1", "2", "3"), null, null, policy).packet();
        } finally { before.service().stop(); }
        var jdbc = before.jdbc();
        String id = draft.id().toString();
        // Simulate an earlier whole-source acknowledgment that stored the definition without its selection.
        jdbc.execute("ALTER TABLE download_packet_receipts DROP COLUMN item_count");
        jdbc.update("UPDATE download_packet_receipts SET added=1 WHERE request_id=?", submission.toString());
        jdbc.update("DELETE FROM download_packet_selection WHERE packet_id=?", id);
        var header = (tools.jackson.databind.node.ObjectNode) JsonMapper.shared().readTree(
                jdbc.queryForObject("SELECT state_json FROM download_packets WHERE packet_id=?", String.class, id));
        header.putNull("layout").put("selectionCount", 0);
        jdbc.update("UPDATE download_packets SET state_json=? WHERE packet_id=?", header.toString(), id);
        var after = service(source, work);
        var service = after.service();
        var mvc = http(after);
        String path = "/api/download/batches/queue/receipts/" + submission;
        try {
            mvc.perform(get(path)).andExpect(status().isOk()).andExpect(jsonPath("$.added").value(1))
                    .andExpect(jsonPath("$.packet.pending").value(0)).andExpect(jsonPath("$.itemCount").value(0));
            var request = request(after.token(), "1", "2", "3");
            assertThatThrownBy(() -> service.enqueue(request, null, null, policy)).hasMessage("batch.items-unconfirmed");
            assertThatThrownBy(() -> service.delete(draft.id())).hasMessage("batch.action-changed");
            service.delete(draft.id(), draft.candidateRevision());
            mvc.perform(get(path)).andExpect(status().isNoContent());
            var receipt = service.enqueue(request, null, null, policy);
            assertThat(receipt.itemCount()).isEqualTo(3);
            assertThat(service.items(receipt.packet().id(), 0, 10).total()).isEqualTo(3);
        } finally { service.stop(); }
    }

    @Test
    void missingSourceCannotAcknowledgeAnItemListAndCanBeRetriedAfterPublication() throws Exception {
        var source = sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint());
        var work = workExecutor(context -> ScheduledWorkResult.completed());
        var fixture = service(source, work);
        var service = fixture.service();
        var mvc = http(fixture);
        String root = "/api/download/batches/queue/";
        String id = java.util.UUID.randomUUID().toString();
        var body = JsonMapper.shared().createObjectNode().put("name", "Fixture").put("sourceType", SOURCE)
                .put("activationToken", fixture.token());
        body.set("definition", JsonMapper.shared().readTree(request(fixture.token(), "101").definitionJson()));
        try {
            ScheduledSourceDescriptor descriptor;
            try (var planning = fixture.registry().prepareSource(SOURCE).orElseThrow()) {
                assertThat(fixture.registry().activate(planning)).isTrue();
                descriptor = planning.descriptor().orElseThrow();
            }
            assertThat(ScheduleCapabilityRegistryTestAccess.withdraw(fixture.registry(), fixture.workPublication())).isPresent();
            mvc.perform(post(root + "enqueue").param("submissionId", id).param("expectedItems", "1")
                            .contentType("application/json").content(body.toString()))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.source-unavailable"));
            mvc.perform(get(root + "receipts/" + id)).andExpect(status().isNoContent());
            assertThat(service.queue(0, 1, null).capacityUsed()).isZero();
            var next = bindingBundle(new ScheduleCapabilityOwner("fixture", "fixture-package", 2),
                    source, work, fixture.policy(), guard(context -> ScheduledGuardDecision.proceed()));
            ScheduleCapabilityRegistryTestAccess.publish(fixture.registry(), ScheduleOwnerBundle.prepare(
                    next.owner(), List.of(descriptor), next.sourceExecutors(), next.workExecutors(),
                    next.credentialPolicies(), next.guards()));
            body.put("activationToken", activationToken(fixture.registry()));
            mvc.perform(post(root + "enqueue").param("submissionId", id).param("expectedItems", "1")
                            .contentType("application/json").content(body.toString()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.packet.pending").value(1))
                    .andExpect(jsonPath("$.itemCount").value(1));
            var whole = service.enqueue(request("retired"), null, null, new ManualBatchService.EnqueuePolicy(false, false, null));
            assertThat(whole.packet().state()).isEqualTo(ManualBatchService.State.CANDIDATE);
        } finally { service.stop(); }
    }

    @Test
    void clearingAndReplacingCandidatesRequireTheConfirmedOwnerAndRevision() throws Exception {
        var fixture = service(sourceExecutor(1, ctx -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(ctx -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var mvc = http(fixture);
        var draft = new ManualBatchService.EnqueuePolicy(false, false, null);
        var program = new ProgramIdentity(java.util.UUID.randomUUID(),
                java.util.Set.of("fixture:batches.execute", "core:batches.create", "core:batches.read", "core:batches.delete"));
        String path = "/api/download/batches/queue/clear-candidates";
        String param = "expectedCandidateSnapshot";
        try {
            var first = service.enqueue(request(fixture.token(), "101"), null, null, draft).packet();
            var original = service.groups(0, 1, false, null).candidateSnapshot();
            var foreign = service.enqueue(request(fixture.token(), "101"), null, program, draft).packet();
            assertThat(service.queue(0, 1, null).candidateSnapshot()).isEqualTo(original);
            var own = service.queue(0, 1, program).candidateSnapshot();
            service.enqueue(request(fixture.token(), "102"), null, null, draft);
            var replace = new ManualBatchService.EnqueuePolicy(false, false, java.util.UUID.randomUUID(), original);
            var replacement = request(fixture.token(), "103");
            for (String change : List.of("append", "same-count", "submitted")) {
                if (change.equals("same-count"))
                    service.item(first.id(), work("101").key(), ManualBatchService.ItemAction.DELETE, null);
                if (change.equals("submitted")) {
                    service.submitCandidates(null, null, false);
                    org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).until(() ->
                            !service.queue(0, 1, null).downloading());
                }
                var before = service.queue(0, 10, null);
                mvc.perform(post(path).param(param, original)).andExpect(status().isConflict())
                        .andExpect(jsonPath("$.code").value("batch.action-changed"));
                assertThatThrownBy(() -> service.enqueue(replacement, null, null, replace)).hasMessage("batch.action-changed");
                assertThat(service.queue(0, 10, null)).isEqualTo(before);
                assertThat(service.get(foreign.id())).isEqualTo(foreign);
            }
            service.enqueue(replacement, null, null, draft);
            mvc.perform(post(path)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.reason").value("required"));
            mvc.perform(post(path).param(param, "invalid")).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("/expectedCandidateSnapshot")).andExpect(jsonPath("$.in").value("query"));
            mvc.perform(post(path).param(param, own)).andExpect(status().isConflict());
            mvc.perform(post(path).param(param, own).requestAttr(ProgramIdentity.REQUEST_ATTRIBUTE, program)
                    .header("Prefer", "return=representation")).andExpect(status().isOk()).andExpect(jsonPath("$.cleared").value(1));
            assertThat(service.queue(0, 1, program).candidates()).isEmpty();
            var current = service.queue(0, 1, null);
            assertThat(current.candidates()).hasSize(1);
            mvc.perform(post(path).param(param, current.candidateSnapshot())).andExpect(status().isNoContent());
            assertThat(service.queue(0, 1, null).candidates()).isEmpty();
            assertThat(service.get(first.id()).state()).isNotEqualTo(ManualBatchService.State.CANDIDATE);
        } finally { service.stop(); }
    }

    @Test
    void deletingACandidateChecksTheConfirmedRevisionAndStateEvenWithoutNotifications() throws Exception {
        var fixture = service(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var mvc = http(fixture);
        var policy = new ManualBatchService.EnqueuePolicy(false, false, null);
        try {
            service.queuePaused(true);
            var first = service.enqueue(request(fixture.token(), "101"), null, null, policy).packet();
            String path = "/api/download/batches/" + first.id();
            String revision = Long.toString(first.candidateRevision());
            service.enqueue(request(fixture.token(), "102"), null, null, policy);
            mvc.perform(delete(path).param("expectedCandidateRevision", revision)).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("batch.action-changed"));
            assertThat(service.get(first.id()).pending()).isEqualTo(2);
            var changed = service.item(first.id(), new ScheduledWorkKey("fixture-work", "101"),
                    ManualBatchService.ItemAction.DELETE, null).orElseThrow();
            assertThat(changed.total()).isEqualTo(first.total());
            mvc.perform(delete(path).param("expectedCandidateRevision", revision)).andExpect(status().isConflict());
            mvc.perform(delete(path)).andExpect(status().isConflict());
            assertThat(service.queue(0, 1, null).capacityUsed()).isOne();
            mvc.perform(delete(path).param("expectedCandidateRevision", Long.toString(changed.candidateRevision())))
                    .andExpect(status().isNoContent());
            var submitted = service.enqueue(request(fixture.token(), "103"), null, null, policy).packet();
            service.submitCandidates(null, List.of(new ManualBatchService.CandidateStamp(submitted.id(), submitted.candidateRevision())), false);
            awaitIdle(service);
            path = "/api/download/batches/" + submitted.id();
            mvc.perform(delete(path).param("expectedCandidateRevision", Long.toString(submitted.candidateRevision())))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            assertThat(service.queue(0, 1, null).capacityUsed()).isOne();
            mvc.perform(delete(path)).andExpect(status().isNoContent());
        } finally { service.stop(); }
    }

    @Test
    void packetReceiptLimitPreservesDraftAndReplaysAndIsIndependentOfQueueCapacity() throws Exception {
        var release = new CountDownLatch(1);
        var fixture = service(sourceExecutor(1, ctx -> {
            try { release.await(); }
            catch (InterruptedException interrupted) { throw ScheduledExecutionException.cancelled(); }
            ctx.workSink().submit(work("101"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var jdbc = fixture.jdbc();
        var mvc = http(fixture);
        var original = java.util.UUID.randomUUID();
        var retry = java.util.UUID.randomUUID();
        try {
            mvc.perform(enqueueRequest(fixture, original, "101")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.added").value(1));
            var packet = service.queue(0, 1, null).candidates().getFirst();
            var before = jdbc.queryForMap("SELECT * FROM download_packets WHERE packet_id=?", packet.id().toString());
            var rows = java.util.stream.IntStream.range(1, 4999).mapToObj(i ->
                    new Object[]{java.util.UUID.randomUUID().toString(), original.toString()}).toList();
            new TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()))
                    .executeWithoutResult(status -> jdbc.batchUpdate("""
                            INSERT INTO download_packet_receipts(principal,request_id,packet_id,request_hash,added,item_count)
                            SELECT principal,?,packet_id,request_hash,0,item_count FROM download_packet_receipts WHERE principal='' AND request_id=?
                            """, rows));
            var last = java.util.UUID.randomUUID();
            mvc.perform(enqueueRequest(fixture, last, "101")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.added").value(0)).andExpect(jsonPath("$.itemCount").value(1));
            for (var settings : List.of(downloadConfig.getPacketRetention(), new DownloadConfig.PacketRetention(4096, true))) {
                downloadConfig.applyPacketRetention(settings);
                for (String id : List.of("101", "102")) {
                    var rejected = id.equals("101") ? java.util.UUID.randomUUID() : retry;
                    var response = mvc.perform(enqueueRequest(fixture, rejected, id).param("expectedItems", "1"))
                            .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.receipt-limit"))
                            .andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("5000")))
                            .andExpect(jsonPath("$.packetId").value(packet.id().toString()))
                            .andExpect(jsonPath("$.receiptLimit").value(5000)).andExpect(jsonPath("$.capacity").doesNotExist())
                            .andExpect(jsonPath("$.autoReclaim").doesNotExist()).andReturn().getResponse();
                    assertThat(response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                            .doesNotContain("fixture-secret", "{0}").contains("5000");
                    mvc.perform(get("/api/download/batches/queue/receipts/" + rejected)).andExpect(status().isNoContent());
                }
            }
            assertThat(service.queue(0, 1, null).candidates()).containsExactly(packet);
            assertThat(jdbc.queryForMap("SELECT * FROM download_packets WHERE packet_id=?", packet.id().toString())).isEqualTo(before);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM download_packet_selection", Long.class)).isOne();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM download_packet_receipts", Long.class)).isEqualTo(5000);
            mvc.perform(enqueueRequest(fixture, original, "101")).andExpect(status().isOk()).andExpect(jsonPath("$.added").value(1));
            mvc.perform(enqueueRequest(fixture, last, "101")).andExpect(status().isOk()).andExpect(jsonPath("$.added").value(0));
            service.submitCandidates(null, List.of(new ManualBatchService.CandidateStamp(packet.id(), packet.candidateRevision())), false);
            mvc.perform(enqueueRequest(fixture, java.util.UUID.randomUUID(), "101"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.receipt-limit"));
            downloadConfig.applyPacketRetention(new DownloadConfig.PacketRetention(1, false));
            mvc.perform(enqueueRequest(fixture, retry, "102")).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("batch.capacity-exceeded")).andExpect(jsonPath("$.capacity").value(1))
                    .andExpect(jsonPath("$.autoReclaim").value(false)).andExpect(jsonPath("$.receiptLimit").doesNotExist());
            downloadConfig.setPacketCapacity(2);
            mvc.perform(enqueueRequest(fixture, retry, "102")).andExpect(status().isOk()).andExpect(jsonPath("$.added").value(1));
            release.countDown();
            awaitCompleted(service, packet.id());
        } finally { release.countDown(); service.stop(); }
    }

    @Test
    void aRetriedSubmissionKeepsItsReceiptAndAnUnsubmittedCandidateSurvivesRestart() throws Exception {
        var fixture = service(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            var policy = new ManualBatchService.EnqueuePolicy(false, false, java.util.UUID.randomUUID());
            var command = request(fixture.token());
            var mvc = http(fixture);
            String lookup = "/api/download/batches/queue/receipts/" + policy.submissionId();
            mvc.perform(get(lookup)).andExpect(status().isNoContent()).andExpect(header().string("Cache-Control", "no-store"));
            var original = service.enqueue(command, null, null, policy);
            assertThat(original.packet().state()).isEqualTo(ManualBatchService.State.CANDIDATE);
            assertThat(service.queue(0, 20, null).total()).isZero();
            service.stop();
            service.start();
            assertThat(service.queue(0, 20, null).candidates()).extracting(ManualBatchService.View::id)
                    .containsExactly(original.packet().id());
            var replay = service.enqueue(command, null, null, policy);
            assertThat(replay.packet().id()).isEqualTo(original.packet().id());
            assertThat(replay.added()).isEqualTo(original.added());
            var different = new ManualBatchService.Request("Other work", command.sourceType(), command.activationToken(), "{}", null);
            assertThatThrownBy(() -> service.enqueue(different, null, null, policy)).hasMessage("batch.action-changed");
            mvc.perform(get(lookup)).andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                    .andExpect(jsonPath("$.packet.id").value(original.packet().id().toString()))
                    .andExpect(jsonPath("$.added").value(original.added())).andExpect(jsonPath("$.requestHash").doesNotExist());
            var other = new ProgramIdentity(java.util.UUID.randomUUID(), java.util.Set.of("core:batches.read"));
            mvc.perform(get(lookup).requestAttr(ProgramIdentity.REQUEST_ATTRIBUTE, other)).andExpect(status().isNoContent());
            assertThatThrownBy(() -> service.membership(java.util.Collections.nCopies(201,
                    new top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey("test", "1")), null))
                    .isInstanceOf(top.sywyar.pixivdownload.plugin.api.contract.InputFieldException.class);
            var changed = new ManualBatchService.CandidateStamp(original.packet().id(), original.packet().candidateRevision() + 1);
            assertThatThrownBy(() -> service.submitCandidates(null, List.of(changed), false)).hasMessage("batch.action-changed");
            assertThat(service.queue(0, 20, null).candidates()).hasSize(1);
            blockPacketDeletion(fixture, original.packet().id());
            var confirmed = service.queue(0, 1, null).candidateSnapshot();
            assertThatThrownBy(() -> service.clearCandidates(null, confirmed)).hasMessage("batch.clear-failed")
                    .hasCauseInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThat(service.queue(0, 20, null).candidates()).extracting(ManualBatchService.View::id)
                    .containsExactly(original.packet().id());
            assertThat(fixture.jdbc().queryForObject("SELECT COUNT(*) FROM download_packet_receipts", Long.class)).isEqualTo(1);
            fixture.jdbc().execute("DROP TABLE fixture_packet_reference");
            assertThat(service.clearCandidates(null, confirmed)).isEqualTo(1);
            assertThat(service.clearCandidates(null, service.queue(0, 1, null).candidateSnapshot())).isZero();
            assertThat(service.queue(0, 20, null).candidates()).isEmpty();
            assertThat(fixture.jdbc().queryForObject("SELECT COUNT(*) FROM download_packet_receipts", Long.class)).isZero();
            mvc.perform(get(lookup)).andExpect(status().isNoContent());
        } finally { service.stop(); }
    }

    @Test
    void staleOrEmptyCandidateSelectionCannotStartTheQueue() throws Exception {
        var calls = new AtomicInteger();
        var fixture = service(sourceExecutor(1, ctx -> {
            calls.incrementAndGet();
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var mvc = http(fixture);
        String path = "/api/download/batches/queue/submit";
        var draft = new ManualBatchService.EnqueuePolicy(false, false, null);
        try {
            service.queuePaused(true);
            String credential = durableCredential(fixture);
            for (int i = 0; i < 2; i++) service.create(request(fixture.token()), credential);
            mvc.perform(post(path).contentType("application/json").content("{\"candidates\":[]}"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            var first = service.enqueue(request(fixture.token(), "101"), credential, null, draft).packet();
            var shown = candidateSelection(List.of(first));
            service.enqueue(request(fixture.token(), "102"), credential, null, draft);
            mvc.perform(post(path).contentType("application/json").content(shown))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            mvc.perform(post(path).content(shown))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            mvc.perform(post(path).content("{")).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_TOOL_REQUEST"));
            var refreshed = service.groups(0, 1, false, null).candidates();
            assertThat(refreshed).singleElement().satisfies(packet -> assertThat(packet.total()).isEqualTo(2));
            service.enqueue(request(fixture.token(), "103", "104"), credential, null, draft);
            var both = service.queue(0, 1, null).candidates();
            assertThat(both).hasSize(2);
            mvc.perform(post(path).contentType("application/json").content(candidateSelection(refreshed)))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            service.clearCandidates(null, service.queue(0, 1, null).candidateSnapshot());
            mvc.perform(post(path).contentType("application/json").content(candidateSelection(both)))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            mvc.perform(post(path)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            assertThat(service.queue(0, 1, null).paused()).isTrue();
            assertThat(service.queue(0, 1, null).waiting()).isEqualTo(2);
            assertThat(calls).hasValue(0);
            service.enqueue(request(fixture.token(), "105"), credential, null, draft);
            var current = service.queue(0, 1, null).candidates();
            mvc.perform(post(path).contentType("application/json").content(candidateSelection(current))).andExpect(status().isNoContent());
            assertThat(service.queue(0, 1, null).paused()).isFalse();
            assertThat(service.queue(0, 1, null).candidates()).isEmpty();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> calls.get() == 3);
        } finally { service.stop(); }
    }

    private static String candidateSelection(List<ManualBatchService.View> shown) {
        var body = JsonMapper.shared().createObjectNode().put("requireAll", true);
        var candidates = body.putArray("candidates");
        shown.forEach(packet -> candidates.addObject().put("id", packet.id().toString()).put("revision", packet.candidateRevision()));
        return body.toString();
    }

    private static String submittedSnapshot(org.springframework.test.web.servlet.MockMvc mvc, String page) throws Exception {
        return JsonMapper.shared().readTree(mvc.perform(get("/api/download/batches" + page))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).path("submittedSnapshot").asString("");
    }

    @Test
    void clearRequiresTheConfirmedSubmittedScopeAcrossPagesAndOwners() throws Exception {
        var fixture = service(sourceExecutor(1, ctx -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(ctx -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var mvc = http(fixture);
        String path = "/api/download/batches/queue/clear-submitted";
        String param = "expectedSubmittedSnapshot";
        var program = new ProgramIdentity(java.util.UUID.randomUUID(),
                java.util.Set.of("fixture:batches.execute", "core:batches.create", "core:batches.delete"));
        try {
            service.queuePaused(true);
            var own = service.create(request(fixture.token()), null, program);
            String original = submittedSnapshot(mvc, "?limit=1");
            mvc.perform(post(path).param(param, original).requestAttr(ProgramIdentity.REQUEST_ATTRIBUTE, program))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            assertThat(original).matches("[0-9a-f]{64}");
            assertThat(service.get(own.id()).state()).isEqualTo(ManualBatchService.State.QUEUED);
            for (int i = 0; i < 21; i++) service.create(request(fixture.token()), null);
            var confirmed = submittedSnapshot(mvc, "/groups?offset=20&limit=1");
            assertThat(submittedSnapshot(mvc, "?finishedLast=true")).isEqualTo(confirmed);
            var draft = service.enqueue(request(fixture.token(), "101"), null, null,
                    new ManualBatchService.EnqueuePolicy(false, false, null)).packet();
            assertThat(submittedSnapshot(mvc, "/groups?limit=1")).isEqualTo(confirmed);
            service.delete(own.id());
            service.create(request(fixture.token()), null);
            var before = service.queue(0, 100, null);
            mvc.perform(post(path).param(param, confirmed)).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("batch.action-changed"));
            mvc.perform(post(path)).andExpect(status().isBadRequest()).andExpect(jsonPath("$.reason").value("required"));
            mvc.perform(post(path).param(param, "invalid")).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("/expectedSubmittedSnapshot"));
            assertThat(service.queue(0, 100, null)).isEqualTo(before);
            mvc.perform(post(path).param(param, submittedSnapshot(mvc, "?offset=20&limit=1")).param("cancelActive", "true"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.cleared").value(22));
            assertThat(service.queue(0, 1, null).paused()).isTrue();
            assertThat(service.get(draft.id())).isEqualTo(draft);
        } finally { service.stop(); }
    }

    @SuppressWarnings("unchecked")
    private static List<char[]> secretBuffers(ManualBatchService service, java.util.UUID id) {
        var packets = (java.util.Map<?, ?>) org.springframework.test.util.ReflectionTestUtils.getField(service, "packets");
        return (List<char[]>) org.springframework.test.util.ReflectionTestUtils.getField(packets.get(id), "secrets");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"single", "group", "pause"})
    void temporaryCredentialsAreErasedAfterCommittedCancellation(String mode) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var fixture = blockedFirstPacket(entered, release, new AtomicInteger());
        var service = fixture.service();
        try {
            service.settings(new PacketStore.Settings(1, 0));
            var auto = new ManualBatchService.EnqueuePolicy(true, true, null);
            var a = service.enqueue(request(fixture.token(), "101"), "fixture-secret", null, auto).packet();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var b = service.enqueue(request(fixture.token(), "102"), "fixture-secret", null, auto).packet();
            var running = secretBuffers(service, a.id());
            var waiting = secretBuffers(service, b.id());
            char[] first = running.getFirst(), second = waiting.getFirst();
            if (mode.equals("group")) {
                var mvc = http(fixture);
                var members = service.groups(0, 10, false, null).rows().getFirst().memberSnapshot();
                var command = post("/api/download/batches/groups/" + a.id() + "/cancel").param("expectedMembers", members);
                fixture.jdbc().execute("CREATE UNIQUE INDEX fixture_stop ON download_packets ((1)) WHERE state_json LIKE '%\"state\":\"CANCEL%'");
                try { mvc.perform(command).andExpect(status().isInternalServerError()); }
                finally { fixture.jdbc().execute("DROP INDEX fixture_stop"); }
                assertThat(running.size()).isOne();
                assertThat(waiting.size()).isOne();
                assertThat(first[0] != 0 && second[0] != 0).isTrue();
                mvc.perform(command).andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(2));
            } else {
                service.stop(b.id(), true);
                assertThat(waiting.size()).isOne();
                if (mode.equals("pause")) {
                    service.credentials(b.id(), b.run(), "rebound-fixture");
                    assertThat(java.util.Arrays.equals(second, new char[second.length])).isTrue();
                    second = waiting.getFirst();
                    release.countDown();
                    awaitCompleted(service, a.id());
                    service.stop();
                } else {
                    service.stop(b.id(), false);
                    service.stop(a.id(), false);
                }
            }
            assertThat(waiting.size()).isZero();
            assertThat(java.util.Arrays.equals(second, new char[second.length])).isTrue();
            release.countDown();
            if (!mode.equals("pause")) {
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10))
                        .until(() -> service.get(a.id()).state() == ManualBatchService.State.CANCELLED);
                assertThat(service.get(b.id()).state()).isEqualTo(ManualBatchService.State.CANCELLED);
            }
            assertThat(running.size()).isZero();
            assertThat(java.util.Arrays.equals(first, new char[first.length])).isTrue();
        } finally { release.countDown(); service.stop(); }
    }

    private Fixture blockedFirstPacket(CountDownLatch entered, CountDownLatch release, AtomicInteger calls) {
        return service(sourceExecutor(1, ctx -> {
            String id = JsonMapper.shared().readTree(ctx.task().definitionJson()).at("/works/0/id").asString();
            if ("101".equals(id)) {
                entered.countDown();
                awaitGate(release);
                ctx.cancellation().throwIfCancellationRequested();
            }
            ctx.workSink().submit(work(id));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> {
            calls.incrementAndGet();
            return ScheduledWorkResult.completed();
        }));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void clearStopsWaitingPacketsBeforeTheRunningOneDrains(boolean automatic) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var fixture = blockedFirstPacket(entered, release, calls);
        var service = fixture.service();
        var mvc = http(fixture);
        var auto = new ManualBatchService.EnqueuePolicy(true, true, null);
        var draft = new ManualBatchService.EnqueuePolicy(false, false, null);
        String path = "/api/download/batches/queue/clear-submitted";
        String param = "expectedSubmittedSnapshot";
        try {
            String credential = durableCredential(fixture);
            service.settings(new PacketStore.Settings(1, 0));
            var a = service.enqueue(request(fixture.token(), "101"), credential, null, auto).packet();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var before = submittedSnapshot(mvc, "/groups?limit=1");
            var b = service.enqueue(request(fixture.token(), "102"), credential, null, automatic ? auto : draft).packet();
            if (!automatic) service.submitCandidates(null, List.of(new ManualBatchService.CandidateStamp(b.id(), b.candidateRevision())), false);
            mvc.perform(post(path).param(param, before).param("cancelActive", "true"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            assertThat(service.get(a.id()).state()).isEqualTo(ManualBatchService.State.RUNNING);
            assertThat(service.get(b.id()).state()).isEqualTo(ManualBatchService.State.QUEUED);
            var confirmed = submittedSnapshot(mvc, "?limit=1");
            mvc.perform(post(path).param(param, confirmed)).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("batch.clear-active"));
            for (int i = 0; i < 2; i++)
                mvc.perform(post(path).param(param, confirmed).param("cancelActive", "true"))
                        .andExpect(status().isAccepted()).andExpect(jsonPath("$.cleared").value(0))
                        .andExpect(jsonPath("$.stopping[0]").value(a.id().toString()));
            assertThat(service.get(b.id()).state()).isEqualTo(ManualBatchService.State.CANCELLED);
            assertThat(service.queue(0, 1, null).paused()).isFalse();
            assertThat(service.queue(0, 1, null).waiting()).isZero();
            release.countDown();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> !service.queue(0, 1, null).downloading());
            assertThat(calls).hasValue(0);
            assertThat(service.get(b.id()).run()).isZero();
            var candidate = service.enqueue(request(fixture.token(), "103"), credential, null, draft).packet();
            if (automatic) {
                var later = service.enqueue(request(fixture.token(), "104"), credential, null, auto).packet();
                awaitCompleted(service, later.id());
                mvc.perform(post(path).param(param, confirmed)).andExpect(status().isConflict())
                        .andExpect(jsonPath("$.code").value("batch.action-changed"));
                assertThat(service.get(later.id()).completed()).isOne();
                assertThat(calls).hasValue(1);
            } else {
                mvc.perform(post(path).param(param, confirmed)).andExpect(status().isOk()).andExpect(jsonPath("$.cleared").value(2));
                assertThat(service.queue(0, 1, null).total()).isZero();
            }
            assertThat(service.get(candidate.id())).isEqualTo(candidate);
        } finally { release.countDown(); service.stop(); }
    }

    @Test
    void clearCancelsOnlyTheAuthorizedProgramsPacketsAndLeavesOtherWorkRunning() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var fixture = blockedFirstPacket(entered, release, calls);
        var service = fixture.service();
        var mvc = http(fixture);
        var auto = new ManualBatchService.EnqueuePolicy(true, true, null);
        var owner = new ProgramIdentity(java.util.UUID.randomUUID(), java.util.Set.of(
                "core:batches.create", "fixture:batches.execute", "core:batches.delete", "core:batches.cancel", "core:batches.queue"));
        var deleteOnly = new ProgramIdentity(owner.id(), java.util.Set.of("core:batches.delete"));
        String path = "/api/download/batches/queue/clear-submitted";
        String param = "expectedSubmittedSnapshot";
        try {
            service.settings(new PacketStore.Settings(1, 0));
            var a = service.enqueue(request(fixture.token(), "101"), "fixture-secret", owner, auto).packet();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var b = service.enqueue(request(fixture.token(), "102"), "fixture-secret", owner, auto).packet();
            String snapshot = service.queue(0, 1, owner).submittedSnapshot();
            var outside = service.enqueue(request(fixture.token(), "103"), "fixture-secret", null, auto).packet();
            mvc.perform(post(path).param("cancelActive", "true").param(param, snapshot)
                            .requestAttr(ProgramIdentity.REQUEST_ATTRIBUTE, deleteOnly))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("auth.program.forbidden"))
                    .andExpect(jsonPath("$.programPermission").value("core:batches.cancel"));
            assertThat(service.get(a.id()).state()).isEqualTo(ManualBatchService.State.RUNNING);
            assertThat(service.get(b.id()).state()).isEqualTo(ManualBatchService.State.QUEUED);
            mvc.perform(post(path).param("cancelActive", "true").param(param, snapshot)
                            .requestAttr(ProgramIdentity.REQUEST_ATTRIBUTE, owner))
                    .andExpect(status().isAccepted()).andExpect(jsonPath("$.stopping[0]").value(a.id().toString()));
            release.countDown();
            awaitCompleted(service, outside.id());
            assertThat(service.get(b.id()).run()).isZero();
            assertThat(calls).hasValue(1);
            blockPacketDeletion(fixture, b.id());
            mvc.perform(post(path).param(param, snapshot).requestAttr(ProgramIdentity.REQUEST_ATTRIBUTE, deleteOnly))
                    .andExpect(status().isInternalServerError()).andExpect(jsonPath("$.code").value("batch.clear-failed"));
            assertThat(service.queue(0, 1, owner).total()).isEqualTo(2);
            assertThat(service.get(b.id()).state()).isEqualTo(ManualBatchService.State.CANCELLED);
            fixture.jdbc().execute("DROP TABLE fixture_packet_reference");
            mvc.perform(post(path).param(param, snapshot).requestAttr(ProgramIdentity.REQUEST_ATTRIBUTE, deleteOnly))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.cleared").value(2));
            assertThat(service.queue(0, 1, null).packets()).extracting(ManualBatchService.View::id).containsExactly(outside.id());
        } finally { release.countDown(); service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"pause", "cancel", "close", "clear", "retry-pause", "retry-cancel"})
    void stoppingMultiplePacketsRollsBackBeforePublishingAnySignal(String failure) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var fixture = blockedFirstPacket(entered, release, calls);
        var service = fixture.service();
        var mvc = http(fixture);
        var jdbc = fixture.jdbc();
        var auto = new ManualBatchService.EnqueuePolicy(true, true, null);
        boolean pause = failure.endsWith("pause"), clear = "clear".equals(failure), retry = failure.startsWith("retry-");
        String root = "/api/download/batches/";
        try {
            service.settings(new PacketStore.Settings(1, 0));
            var credential = durableCredential(fixture);
            var a = service.enqueue(request(fixture.token(), "101"), credential, null, auto).packet();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var b = service.enqueue(request(fixture.token(), "102"), credential, null, auto).packet();
            assertThat(b.submissionGroup()).isEqualTo(a.id());
            if (retry) service.enqueue(request(fixture.token(), "103"), credential, null, auto);
            String members = service.groups(0, 10, false, null).rows().getFirst().memberSnapshot();
            String path = root + "groups/" + a.id() + (pause ? "/pause" : "/cancel");
            var command = clear ? post(root + "queue/clear-submitted").param("cancelActive", "true")
                    .param("expectedSubmittedSnapshot", submittedSnapshot(mvc, "?limit=1")) : post(path);
            if (!pause && !clear) command.param("expectedMembers", members);
            String sql = "SELECT state_json FROM download_packets ORDER BY packet_id";
            var headers = jdbc.queryForList(sql, String.class);
            String match = "close".equals(failure) ? "\"autoGroupClosed\":true" : retry && !pause ? "\"state\":\"CANCELLED\""
                    : pause ? "\"state\":\"PAUS" : "\"state\":\"CANCEL";
            jdbc.execute("CREATE UNIQUE INDEX fixture_stop ON download_packets ((1)) WHERE state_json LIKE '%" + match + "%'");
            org.springframework.test.web.servlet.MvcResult response;
            try { response = mvc.perform(command).andExpect(status().isInternalServerError()).andReturn(); }
            finally { jdbc.execute("DROP INDEX fixture_stop"); }
            assertThat(jdbc.queryForList(sql, String.class)).isEqualTo(headers);
            assertThat(service.get(a.id()).state()).isEqualTo(ManualBatchService.State.RUNNING);
            assertThat(service.get(b.id()).state()).isEqualTo(ManualBatchService.State.QUEUED);
            assertThat(JsonMapper.shared().readTree(response.getResponse().getContentAsByteArray()).path("code").asString())
                    .isEqualTo("batch.stop-failed");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM download_packet_selection WHERE initial_status = 'cancelled'",
                    Integer.class)).isZero();
            if (retry) {
                mvc.perform(command).andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(3))
                        .andExpect(jsonPath("$.skipped").value(0));
                mvc.perform(command).andExpect(status().isOk()).andExpect(jsonPath("$.applied").value(0))
                        .andExpect(jsonPath("$.skipped").value(3));
            }
            release.countDown();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).until(() ->
                    !service.queue(0, 1, null).downloading() && service.queue(0, 1, null).waiting() == 0);
            var state = !retry ? ManualBatchService.State.COMPLETED :
                    pause ? ManualBatchService.State.PAUSED : ManualBatchService.State.CANCELLED;
            assertThat(service.get(b.id()).state()).isEqualTo(state);
            assertThat(calls).hasValue(retry ? 0 : 2);
            service.stop();
            service.start();
            assertThat(service.get(a.id()).state()).isEqualTo(state);
            assertThat(service.get(b.id()).state()).isEqualTo(state);
            if (retry && !pause) assertThat(service.get(b.id()).cancelled()).isOne();
        } finally { release.countDown(); service.stop(); }
    }

    @Test
    @DisplayName("跨页清空已提交下载包并遵守程序密钥归属，清空后队列暂停也没有等待执行的下载包")
    void clearsSubmittedPacketsAtomicallyAcrossPagesAndRespectsProgramOwnership() {
        var fixture = service(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var key = new top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity(java.util.UUID.randomUUID(),
                java.util.Set.of("core:batches.create", "fixture:batches.execute", "core:batches.delete"));
        try {
            service.queuePaused(true);
            var command = request(fixture.token());
            var candidate = service.enqueue(command, null, null,
                    new ManualBatchService.EnqueuePolicy(false, false, java.util.UUID.randomUUID())).packet().id();
            service.create(command, null, key);
            for (int i = 0; i < 21; i++) service.create(command, null);
            // 等待数覆盖调用者可见的全部已提交下载包，不受分页影响，也不含候选包。
            assertThat(service.queue(0, 20, null).waiting()).isEqualTo(22);
            assertThat(service.queue(0, 20, key).waiting()).isOne();
            assertThat(service.clearSubmitted(key, service.queue(0, 1, key).submittedSnapshot(), false).cleared()).isOne();
            assertThat(service.clearSubmitted(key, service.queue(0, 1, key).submittedSnapshot(), false).cleared()).isZero();
            var last = service.queue(20, 20, null).packets().getFirst().id();
            blockPacketDeletion(fixture, last);
            assertThatThrownBy(() -> service.clearSubmitted(null, service.queue(0, 1, null).submittedSnapshot(), false))
                    .hasMessage("batch.clear-failed").hasCauseInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThat(service.queue(0, 20, null).total()).isEqualTo(21);
            assertThat(fixture.jdbc().queryForObject("SELECT COUNT(*) FROM download_packets", Integer.class)).isEqualTo(22);
            fixture.jdbc().execute("DROP TABLE fixture_packet_reference");
            service.create(command, null, key);
            assertThat(service.clearSubmitted(null, service.queue(0, 1, null).submittedSnapshot(), false).cleared()).isEqualTo(22);
            var cleared = service.queue(0, 20, null);
            assertThat(cleared.paused()).isTrue();
            assertThat(cleared.waiting()).isZero();
            assertThat(service.clearSubmitted(null, service.queue(0, 1, null).submittedSnapshot(), false).cleared()).isZero();
            service.stop();
            service.start();
            var remaining = service.queue(0, 20, null);
            assertThat(remaining.total()).isZero();
            assertThat(remaining.candidates()).extracting(ManualBatchService.View::id).containsExactly(candidate);
        } finally { service.stop(); }
    }

    @Test
    @DisplayName("队列按并发数跨下载包派发，各下载包使用自己的定义与凭据，等待槽位的下载包计入等待数")
    void queueFillsAcrossPacketsAndUsesTheirOwnDefinitionAndCredential() throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var identities = ConcurrentHashMap.<Long>newKeySet();
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var calls = new CopyOnWriteArrayList<String>();
        var fixture = service(sourceExecutor(1, context -> {
            var title = context.task().presentation().title();
            context.workSink().submit(work(title));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            String title = context.task().presentation().title();
            calls.add(title);
            assertThat(context.task().definitionJson()).contains(title);
            assertThat(new String(context.credential().copySecret())).isEqualTo("credential-" + title);
            assertThat(identities.add(context.task().taskId())).isTrue();
            peak.accumulateAndGet(active.incrementAndGet(), Math::max);
            entered.countDown();
            try { assertThat(release.await(10, TimeUnit.SECONDS)).isTrue(); }
            catch (InterruptedException interrupted) { throw ScheduledExecutionException.cancelled(); }
            finally { active.decrementAndGet(); }
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        try {
            service.queuePaused(true);
            service.settings(new PacketStore.Settings(2, 0));
            var ids = new java.util.ArrayList<java.util.UUID>();
            for (var title : List.of("alpha", "bravo", "charlie")) {
                ids.add(service.create(new ManualBatchService.Request(title, SOURCE, fixture.token(),
                        JsonMapper.shared().writeValueAsString(java.util.Map.of("value", title)), null), "credential-" + title).id());
            }
            assertThat(service.queue(0, 2, null).packets()).extracting(ManualBatchService.View::id).containsExactlyElementsOf(ids.subList(0, 2));
            assertThat(calls).isEmpty();
            service.queuePaused(false);
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(calls).containsExactlyInAnyOrder("alpha", "bravo");
            assertThat(service.get(ids.getFirst()).active()).isOne();
            assertThat(service.get(ids.getFirst()).pending()).isZero();
            assertThat(service.get(ids.getLast()).state()).isEqualTo(ManualBatchService.State.QUEUED);
            assertThat(service.queue(0, 20, null).waiting()).isOne();
            assertThatThrownBy(() -> service.clearSubmitted(null, service.queue(0, 1, null).submittedSnapshot(), false)).hasMessage("batch.clear-active");
            assertThat(service.queue(0, 20, null).total()).isEqualTo(3);
            release.countDown();
            awaitCompleted(service, ids.getLast());
            for (var id : ids) awaitCompleted(service, id);
            assertThat(service.queue(0, 20, null).waiting()).isZero();
            assertThat(peak).hasValue(2);
            var completed = service.get(ids.getLast());
            assertThat(completed.completedByType()).containsEntry(work("charlie").key().workType(), 1L);
            assertThat(completed.active()).isZero();
            assertThat(calls.getLast()).isEqualTo("charlie");
        } finally { release.countDown(); service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void onlyVerifiedSameAccountBecomesALibraryReference(boolean realAccount) throws Exception {
        var observed = new CopyOnWriteArrayList<String>();
        var fixture = service(sourceExecutor(1, context -> {
            observed.add(new String(context.credential().copySecret()));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var saved = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of("library-before"));
        var rotated = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of("library-after"));
        when(fixture.library().enabledSelections()).thenReturn(List.of(
                new top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.Selection("primary", saved)));
        when(fixture.library().resolve(List.of("primary"))).thenReturn(rotated);
        doAnswer(call -> {
            ScheduledCredentialContext ctx = call.getArgument(0);
            return ScheduledCredentialProbeResult.valid(realAccount ? "verified-42" : "scope-" + ctx.task().taskId());
        }).when(fixture.policy()).probe(any());
        try {
            service.queuePaused(true);
            var id = service.create(request(fixture.token()), "one-time-fixture").id();
            var stored = fixture.jdbc().queryForMap("SELECT * FROM download_packets WHERE packet_id = ?", id.toString());
            assertThat(stored.toString()).doesNotContain("one-time-fixture", "library-before", "library-after");
            assertThat(stored.get("state_json").toString().contains("primary")).isEqualTo(realAccount);
            service.stop();
            service.start();
            assertThat(service.queue(0, 10, null).paused()).isTrue();
            if (realAccount) {
                service.queuePaused(false);
                awaitCompleted(service, id);
                assertThat(observed).containsExactly("library-after");
            } else {
                assertThat(service.get(id).state()).isEqualTo(ManualBatchService.State.SUSPENDED);
                assertThat(service.get(id).code()).isEqualTo("batch.credentials-required");
                service.queuePaused(false);
                assertThat(observed).isEmpty();
                service.credentials(id, 0, "replacement-fixture");
                service.resume(id, false);
                awaitCompleted(service, id);
                assertThat(observed).containsExactly("replacement-fixture");
            }
        } finally { service.stop(); }
    }

    @Test
    void controlsOneWorkAcrossRestartWithoutReplayingSiblingsOrDeletedWorks() throws Exception {
        var reject = new java.util.concurrent.atomic.AtomicBoolean(true);
        var calls = new CopyOnWriteArrayList<String>();
        var executor = spy(workExecutor(ctx -> ScheduledWorkResult.completed()));
        doAnswer(call -> {
            ScheduledWork value = call.getArgument(0);
            calls.add(value.key().id());
            if (reject.get()) throw new ScheduledExecutionException(ScheduledFailure.Category.NOT_FOUND, "fixture.missing");
            return ScheduledWorkResult.completed();
        }).when(executor).execute(any(), any());
        var fixture = service(sourceExecutor(1, ctx -> {
            for (String id : List.of("one", "two", "three")) ctx.workSink().submit(work(id));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), executor);
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var saved = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of("saved-fixture"));
            when(fixture.library().enabledSelections()).thenReturn(List.of(
                    new top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.Selection("primary", saved)));
            when(fixture.library().resolve(List.of("primary"))).thenReturn(saved);
            var packet = service.create(request(fixture.token()), "saved-fixture").id();
            assertThat(awaitIdle(service).failed()).isEqualTo(3);
            var path = "/api/download/batches/" + packet + "/items/";
            java.util.function.Function<String,byte[]> body = id -> JsonMapper.shared().writeValueAsBytes(work(id).key());
            service.queuePaused(true);
            mvc.perform(post(path + "pause").contentType("application/json").content(body.apply("two")))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            mvc.perform(post(path + "retry").contentType("application/json").content(body.apply("two"))).andExpect(status().isOk());
            mvc.perform(post(path + "pause").contentType("application/json").content(body.apply("two"))).andExpect(status().isOk());
            mvc.perform(post(path + "cancel").contentType("application/json").content(body.apply("three"))).andExpect(status().isOk());
            mvc.perform(post(path + "delete").contentType("application/json").content(body.apply("three"))).andExpect(status().isOk());
            mvc.perform(post(path + "retry").contentType("application/json").content(body.apply("one"))).andExpect(status().isOk());
            service.stop();
            service.start();
            assertThat(service.items(packet,0,10).items()).extracting(ScheduleRunQueue.Item::status).containsExactly("pending", "held");
            reject.set(false);
            service.queuePaused(false);
            assertThat(awaitIdle(service).completed()).isOne();
            assertThat(calls).containsExactly("one","two","three","one");
            mvc.perform(post(path + "resume").contentType("application/json").content(body.apply("two"))).andExpect(status().isOk());
            awaitCompleted(service, packet);
            assertThat(calls).containsExactly("one","two","three","one","two");
            assertThat(service.get(packet).total()).isEqualTo(2);
            assertThat(service.get(packet).completedByType()).containsEntry(work("one").key().workType(), 2L);
        } finally { service.stop(); }
    }

    @Test
    void displayPagesKeepAdmissionOrderWithinUnfinishedAndCompletedPackets() throws Exception {
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("display"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            var command = request(fixture.token());
            var done = service.create(command, "fixture-secret", null).id();
            awaitCompleted(service, done);
            service.queuePaused(true);
            var queued = service.create(command, "fixture-secret", null).id();
            var draft = service.enqueue(command, null, null, new ManualBatchService.EnqueuePolicy(false, false,
                    java.util.UUID.randomUUID())).packet().id();
            var first = service.queue(0, 2, null, true);
            assertThat(first.total()).isEqualTo(3);
            assertThat(first.packets()).extracting(ManualBatchService.View::id).containsExactly(queued, draft);
            assertThat(first.candidates()).extracting(ManualBatchService.View::id).containsExactly(draft);
            assertThat(service.queue(2, 2, null, true).packets()).extracting(ManualBatchService.View::id).containsExactly(done);
            assertThat(service.queue(0, 2, null).packets()).extracting(ManualBatchService.View::id).containsExactly(done, queued);
        } finally { service.stop(); }
    }

    private static void awaitCompleted(ManualBatchService service, java.util.UUID id) throws InterruptedException {
        long expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < expires && List.of(ManualBatchService.State.QUEUED, ManualBatchService.State.RUNNING).contains(service.get(id).state()))
            Thread.sleep(10);
        assertThat(service.get(id).state()).as("Packet %s (%s)", id, service.get(id).code()).isEqualTo(ManualBatchService.State.COMPLETED);
    }

    private ScheduleCapabilityPublication publishWork(ScheduleCapabilityRegistry registry, long generation, ScheduledWorkExecutor work) {
        var owner = new ScheduleCapabilityOwner("other-work", "other-work-package", generation);
        return ScheduleCapabilityRegistryTestAccess.publish(registry, ScheduleOwnerBundle.prepare(
                owner, List.of(), List.of(), List.of(work), List.of(), List.of()));
    }

    private ManualBatchService.Request request(String token) {
        return new ManualBatchService.Request("Fixture", SOURCE, token, "{}", null);
    }

    /** 带作品清单的请求：未发现的作品从提交起就计入总数，可在执行前单独控制。 */
    private ManualBatchService.Request request(String token, String... works) {
        var array = JsonMapper.shared().createArrayNode();
        for (String id : works) array.addObject().put("id", id);
        return new ManualBatchService.Request("Fixture", SOURCE, token,
                JsonMapper.shared().createObjectNode().set("works", array).toString(), null);
    }

    @Test
    void httpUsesRealEngineStrictInputAndCookieCsrf() throws Exception {
        var source = spy(sourceExecutor(1, context -> {
            context.workSink().submit(work("http-work"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }));
        var fixture = service(source, workExecutor(context -> ScheduledWorkResult.completed()));
        var mvc = http(fixture);
        String base = "/api/download/batches";
        var json = JsonMapper.builder().enable(tools.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
        var expectedWeight = new java.math.BigDecimal("1.000000000000000001");
        var body = json.createObjectNode().put("name", "Fixture").put("sourceType", SOURCE).put("activationToken", fixture.token());
        body.putObject("definition").putObject("source").put("userId", "42")
                .put("weight", expectedWeight);
        byte[] bytes = json.writeValueAsBytes(body);
        try {
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(base).contentType("application/json")
                    .cookie(new jakarta.servlet.http.Cookie("pixiv_session", "admin"))
                    .header("Origin", "https://foreign.invalid").content(bytes))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isForbidden());
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(base).contentType("application/json")
                    .content("{\"unknown\":true}"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
            for (var invalid : List.of(body.deepCopy().put("definition", "{}"), body.deepCopy().putNull("definition"),
                    body.deepCopy().set("definition", json.createArrayNode()),
                    body.deepCopy().set("definition", json.createObjectNode().put("oversized", "a".repeat(1_048_576))))) {
                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(base).contentType("application/json")
                        .content(json.writeValueAsBytes(invalid)))
                        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isBadRequest());
            }
            for (String field : List.of("name", "sourceType", "activationToken", "proxy")) {
                mvc.perform(post(base).contentType("application/json").content(json.writeValueAsBytes(body.deepCopy().put(field, 123))))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_TOOL_REQUEST"))
                        .andExpect(jsonPath("$.field").value("/" + field)).andExpect(jsonPath("$.reason").value("type"));
            }
            mvc.perform(get(base)).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
            mvc.perform(get(base + "/" + java.util.UUID.randomUUID()))
                    .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("batch.not-found"));
            verify(source, never()).discover(any());
            var receipt = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(base).contentType("application/json")
                    .header("X-Acquisition-Credential", "fixture-secret").content(bytes))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isAccepted()).andReturn().getResponse();
            String location = receipt.getHeader("Location");
            assertThat(location).isEqualTo(base + "/" + json.readTree(receipt.getContentAsByteArray()).required("id").asString());
            var done = awaitIdle(fixture.service());
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(location))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.state").value("COMPLETED"));
            assertThat(done.state()).isEqualTo(ManualBatchService.State.COMPLETED);
            verify(source).prepare(argThat(draft -> {
                var weight = json.readTree(draft.definitionJson()).at("/source/weight");
                return weight.isNumber() && weight.decimalValue().compareTo(expectedWeight) == 0;
            }));
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(base + "/" + done.id() + "/items").param("limit", "1"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.items[0].key.id").value("http-work"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("fixture-secret"))));
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(base).contentType("application/json").content(bytes))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isAccepted());
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(base + "/" + done.id()))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNoContent());
        } finally { fixture.service().stop(); }
    }

    private org.springframework.test.web.servlet.MockMvc http(Fixture fixture, jakarta.servlet.Filter... additionalFilters) {
        var messages = top.sywyar.pixivdownload.i18n.TestI18nBeans.appMessages();
        var locale = mock(top.sywyar.pixivdownload.i18n.AppLocaleResolver.class);
        when(locale.resolveLocale(any())).thenReturn(java.util.Locale.US);
        return org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new top.sywyar.pixivdownload.schedule.batch.ManualBatchController(fixture.service(),
                        new top.sywyar.pixivdownload.gui.ToolApiRequests(messages, mock(top.sywyar.pixivdownload.i18n.WebI18nService.class)), messages))
                .setControllerAdvice(new top.sywyar.pixivdownload.GlobalExceptionHandler(messages))
                .addFilters(new top.sywyar.pixivdownload.setup.CsrfProtectionFilter(locale, messages,
                        mock(top.sywyar.pixivdownload.plugin.registry.route.RouteAccessRegistry.class)))
                .addFilters(additionalFilters).build();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void fixedCredentialCanBeBoundOnceAndSurvivesRejectedReplacementAndRemoval(boolean suspendOnBind) throws Exception {
        var hold = new java.util.concurrent.atomic.AtomicBoolean(true);
        var fixture = service(sourceExecutor(1, context -> {
            assertThat(context.credential().copySecret()).containsExactly("original".toCharArray());
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> ScheduledWorkResult.completed()), false, true, context -> !suspendOnBind && hold.get()
                ? new ScheduledGuardDecision(ScheduledGuardDecision.Action.SUSPEND_POLICY_TASK, "fixture.hold", 0)
                : ScheduledGuardDecision.proceed());
        if (suspendOnBind) {
            doAnswer(call -> hold.get() ? new ScheduledCredentialBindResult(ScheduledCredentialProbeResult.valid("account-1"),
                    "{}", ScheduledGuardResult.decision(new ScheduledGuardDecision(
                            ScheduledGuardDecision.Action.SUSPEND_POLICY_TASK, "fixture.hold", 0))) : call.callRealMethod())
                    .when(fixture.policy()).probeForBinding(any());
        }
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var id = service.create(request(fixture.token()), null).id();
            var unbound = awaitIdle(service);
            service.credentials(id, unbound.run(), "original");
            service.resume(id, false);
            var bound = awaitIdle(service);
            assertThat(bound.state()).isEqualTo(ManualBatchService.State.SUSPENDED);
            for (var candidate : java.util.Arrays.asList("replacement", null)) {
                var update = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .put("/api/download/batches/{id}/credentials", id).contentType("application/json")
                        .content("{\"expectedRun\":" + bound.run() + "}");
                if (candidate != null) update.header("X-Acquisition-Credential", candidate);
                mvc.perform(update).andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value("schedule.error.credential-fixed"));
            }
            hold.set(false);
            service.resume(id, false);
            assertThat(awaitIdle(service).state()).isEqualTo(ManualBatchService.State.COMPLETED);
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void credentialReplacementPublishesOnlyAfterSavingThePacket(boolean durable) throws Exception {
        var hold = new java.util.concurrent.atomic.AtomicBoolean(true);
        var transientFailure = new java.util.concurrent.atomic.AtomicBoolean(true);
        var observed = new CopyOnWriteArrayList<String>();
        var fixture = service(sourceExecutor(1, context -> {
            observed.add(new String(context.credential().copySecret()));
            if (transientFailure.get())
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.discovery-unavailable");
            context.workSink().submit(work("one"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> ScheduledWorkResult.completed()), false, false, context -> hold.get()
                ? new ScheduledGuardDecision(ScheduledGuardDecision.Action.SUSPEND_POLICY_TASK, "batch.credentials-required", 0)
                : ScheduledGuardDecision.proceed());
        String oldSecret = "original-fixture";
        String newSecret = "replacement-fixture";
        if (durable) {
            var original = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of(oldSecret));
            var replacement = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of(newSecret));
            when(fixture.library().enabledSelections()).thenReturn(List.of(
                    new top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.Selection("original", original),
                    new top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.Selection("replacement", replacement)));
            when(fixture.library().resolve(List.of("original"))).thenReturn(original);
            when(fixture.library().resolve(List.of("replacement"))).thenReturn(replacement);
            doAnswer(call -> {
                ScheduledCredentialContext context = call.getArgument(0);
                return ScheduledCredentialProbeResult.valid(new String(context.credential().copySecret()).equals(oldSecret)
                        ? "original-account" : "replacement-account");
            }).when(fixture.policy()).probe(any());
        }
        var service = fixture.service();
        try {
            var id = service.create(request(fixture.token()), oldSecret).id();
            var suspended = awaitIdle(service);
            assertThat(suspended.state()).isEqualTo(ManualBatchService.State.SUSPENDED);
            assertThat(suspended.code()).isEqualTo("batch.credentials-required");
            service.queuePaused(true);
            withUnavailablePacketState(fixture, () -> assertThatThrownBy(() ->
                    service.credentials(id, suspended.run(), newSecret)).isInstanceOf(org.springframework.dao.DataAccessException.class));
            assertThat(service.get(id)).isEqualTo(suspended);
            assertThat(observed).isEmpty();

            hold.set(false);
            service.resume(id, false);
            service.queuePaused(false);
            assertThat(awaitIdle(service).code()).isEqualTo("fixture.discovery-unavailable");
            assertThat(observed).containsExactly(oldSecret);

            service.stop();
            service.start();
            if (durable) {
                service.resume(id, false);
                service.queuePaused(false);
                assertThat(awaitIdle(service).code()).isEqualTo("fixture.discovery-unavailable");
                assertThat(observed).containsExactly(oldSecret, oldSecret);
                service.queuePaused(true);
            } else {
                assertThat(service.get(id).state()).isEqualTo(ManualBatchService.State.SUSPENDED);
                assertThat(service.get(id).code()).isEqualTo("batch.credentials-required");
                assertThatThrownBy(() -> service.resume(id, false)).hasMessage("batch.credentials-required");
                assertThat(observed).containsExactly(oldSecret);
            }

            service.credentials(id, service.get(id).run(), newSecret);
            if (durable) {
                service.stop();
                service.start();
            }
            transientFailure.set(false);
            service.resume(id, false);
            service.queuePaused(false);
            awaitCompleted(service, id);
            assertThat(observed).containsExactlyElementsOf(durable
                    ? List.of(oldSecret, oldSecret, newSecret) : List.of(oldSecret, newSecret));
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void fixedBindingSurvivesTheHeaderSnapshotTakenAtDiscoveryStart(boolean sameAccount) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var discoveries = new AtomicInteger();
        var executions = new AtomicInteger();
        var fixture = service(sourceExecutor(1, context -> {
            if (discoveries.incrementAndGet() == 1) {
                entered.countDown();
                try { assertThat(release.await(10, TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException interrupted) { throw ScheduledExecutionException.cancelled(); }
                throw ScheduledExecutionException.cancelled();
            }
            context.workSink().submit(work("first"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            executions.incrementAndGet();
            return ScheduledWorkResult.completed();
        }), false, true, context -> ScheduledGuardDecision.proceed());
        String original = durableCredential(fixture);
        var service = fixture.service();
        try {
            var id = service.create(request(fixture.token()), original).id();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            String snapshot = fixture.jdbc().queryForObject("SELECT state_json FROM download_packets WHERE packet_id = ?",
                    String.class, id.toString());
            var header = JsonMapper.shared().readTree(snapshot);
            assertThat(header.path("state").asString()).isEqualTo("RUNNING");
            assertThat(header.path("fixedAccount").asString()).isEqualTo("account-1");
            assertThat(header.path("policyOwner").asString()).isEqualTo("fixture");
            assertThat(header.path("policyId").asString()).isEqualTo(POLICY);
            assertThat(header.path("libraryIds").get(0).asString()).isEqualTo("primary");
            assertThat(snapshot).doesNotContain(original);
            release.countDown();
            service.stop();
            // Restore the durable header from before discovery processed its first work.
            fixture.jdbc().update("UPDATE download_packets SET state_json = ? WHERE packet_id = ?", snapshot, id.toString());
            var replacement = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of("rotated-fixture"));
            when(fixture.library().resolve(List.of("primary"))).thenReturn(replacement);
            doReturn(ScheduledCredentialProbeResult.valid(sameAccount ? "account-1" : "account-2"))
                    .when(fixture.policy()).probe(any());
            service.start();
            assertThat(service.get(id).state()).isEqualTo(ManualBatchService.State.QUEUED);
            service.queuePaused(false);
            var resumed = awaitIdle(service);
            if (sameAccount) {
                assertThat(resumed.state()).isEqualTo(ManualBatchService.State.COMPLETED);
                assertThat(discoveries).hasValue(2);
                assertThat(executions).hasValue(1);
                assertThat(service.items(id, 0, 200, false, null, true).items())
                        .extracting(row -> row.key().id()).containsExactly("first");
            } else {
                assertThat(resumed.state()).isEqualTo(ManualBatchService.State.SUSPENDED);
                assertThat(resumed.code()).isEqualTo("batch.account-changed");
                assertThat(discoveries).hasValue(1);
                assertThat(executions).hasValue(0);
            }
        } finally { release.countDown(); service.stop(); }
    }

    @Test
    void fixedBindingSaveFailurePreventsDiscoveryAndExecution() throws Exception {
        var discoveries = new AtomicInteger();
        var executions = new AtomicInteger();
        var fixture = service(sourceExecutor(1, context -> {
            discoveries.incrementAndGet();
            context.workSink().submit(work("first"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            executions.incrementAndGet();
            return ScheduledWorkResult.completed();
        }), false, true, context -> ScheduledGuardDecision.proceed());
        var service = fixture.service();
        try {
            service.queuePaused(true);
            service.create(request(fixture.token()), durableCredential(fixture));
            doAnswer(call -> {
                fixture.jdbc().execute("ALTER TABLE download_packets RENAME COLUMN state_json TO fixture_unavailable_state");
                return ScheduledCredentialProbeResult.valid("account-1");
            }).when(fixture.policy()).probe(any());
            service.queuePaused(false);
            try {
                assertThat(awaitIdle(service).code()).isEqualTo("batch.operation-failed");
                assertThat(discoveries).hasValue(0);
                assertThat(executions).hasValue(0);
            } finally {
                fixture.jdbc().execute("ALTER TABLE download_packets RENAME COLUMN fixture_unavailable_state TO state_json");
            }
        } finally { service.stop(); }
    }

    @Test
    void missingFixedLibraryBindingRecoversOnlyWithTheOriginalAccount() throws Exception {
        var observed = new CopyOnWriteArrayList<String>();
        var hold = new java.util.concurrent.atomic.AtomicBoolean(true);
        var fixture = service(sourceExecutor(1, context -> {
            observed.add(new String(context.credential().copySecret()));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> ScheduledWorkResult.completed()), false, true, context -> hold.get()
                ? new ScheduledGuardDecision(ScheduledGuardDecision.Action.SUSPEND_POLICY_TASK, "fixture.hold", 0)
                : ScheduledGuardDecision.proceed());
        var original = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of("original-fixture"));
        var replacement = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of("replacement-fixture"));
        doAnswer(call -> {
            ScheduledCredentialContext context = call.getArgument(0);
            String secret = new String(context.credential().copySecret());
            return ScheduledCredentialProbeResult.valid("other-fixture".equals(secret) ? "other-account" : "original-account");
        }).when(fixture.policy()).probe(any());
        when(fixture.library().enabledSelections()).thenReturn(List.of(
                new top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.Selection("original", original)));
        when(fixture.library().resolve(List.of("original"))).thenReturn(original);
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var id = service.create(request(fixture.token()), "original-fixture").id();
            assertThat(awaitIdle(service).code()).isEqualTo("fixture.hold");
            hold.set(false);
            when(fixture.library().resolve(List.of("original"))).thenThrow(
                    new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentialsUnavailableException(0));
            when(fixture.library().enabledSelections()).thenReturn(List.of(
                    new top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.Selection("replacement", replacement)));
            when(fixture.library().resolve(List.of("replacement"))).thenReturn(replacement);
            service.resume(id, false);
            assertThat(awaitIdle(service).code()).isEqualTo("batch.credentials-required");
            service.stop();
            service.start();
            service.queuePaused(false);
            for (String secret : List.of("other-fixture", "replacement-fixture")) {
                mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                                .put("/api/download/batches/{id}/credentials", id).contentType("application/json")
                                .content("{\"expectedRun\":" + service.get(id).run() + "}")
                                .header("X-Acquisition-Credential", secret))
                        .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("PAUSED"));
                if ("other-fixture".equals(secret)) {
                    mvc.perform(post("/api/download/batches/{id}/resume", id)).andExpect(status().isOk());
                    assertThat(awaitIdle(service).code()).isEqualTo("batch.account-changed");
                    assertThat(observed).isEmpty();
                }
            }
            service.stop();
            service.start();
            service.queuePaused(false);
            mvc.perform(post("/api/download/batches/{id}/resume", id)).andExpect(status().isOk());
            awaitCompleted(service, id);
            assertThat(observed).containsExactly("replacement-fixture");
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void groupResumeRollsBackOnExternalOrInternalConflictAndLaterWriteFailure(boolean internal) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var restored = new java.util.concurrent.atomic.AtomicBoolean();
        var calls = new AtomicInteger();
        spyDatabase = true;
        var fixture = service(sourceExecutor(1, ctx -> {
            String id = JsonMapper.shared().readTree(ctx.task().definitionJson()).at("/works/0/id").asString();
            if (!restored.get()) {
                if (id.equals("101")) { entered.countDown(); awaitGate(release); }
                else { second.countDown(); awaitGate(finish); }
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.unavailable");
            }
            ctx.workSink().submit(work(id));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> {
            calls.incrementAndGet();
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        var auto = new ManualBatchService.EnqueuePolicy(true, true, null);
        var mvc = http(fixture);
        String root = "/api/download/batches/";
        try {
            String credential = durableCredential(fixture);
            service.settings(new PacketStore.Settings(1, 0));
            var a = service.enqueue(request(fixture.token(), "101"), credential, null, auto).packet();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var b = service.enqueue(request(fixture.token(), "102"), credential, null, auto).packet();
            assertThat(b.submissionGroup()).isEqualTo(a.id());
            release.countDown();
            assertThat(second.await(10, TimeUnit.SECONDS)).isTrue();
            if (!internal) {
                finish.countDown();
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).until(() ->
                        service.get(b.id()).state() == ManualBatchService.State.FAILED);
            }
            var conflict = service.enqueue(request(fixture.token(), internal ? "101" : "102"), credential, null,
                    internal ? auto : new ManualBatchService.EnqueuePolicy(false, false, null)).packet();
            if (internal) assertThat(conflict.submissionGroup()).isEqualTo(a.id());
            finish.countDown();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(service.groupPackets(a.id(), 0, 10, null).packets()).hasSize(internal ? 3 : 2)
                            .allMatch(packet -> packet.state() == ManualBatchService.State.FAILED));
            restored.set(true);
            String resume = root + "groups/" + a.id() + "/resume";
            var jdbc = fixture.jdbc();
            String states = "SELECT state_json FROM download_packets ORDER BY packet_id";
            var before = jdbc.queryForList(states, String.class);
            mvc.perform(post(resume)).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.work-already-queued"));
            assertThat(service.queue(0, 10, null).waiting()).isZero();
            assertThat(jdbc.queryForList(states, String.class)).isEqualTo(before);
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(root + "queue/settings")
                    .contentType("application/json").content("{\"concurrency\":1,\"intervalMs\":0}")).andExpect(status().isNoContent());
            service.delete(conflict.id(), internal ? null : conflict.candidateRevision());
            before = jdbc.queryForList(states, String.class);
            assertDatabaseUnavailable(fixture, mvc, post(resume));
            jdbc.execute("CREATE UNIQUE INDEX fixture_one_queued ON download_packets ((1)) WHERE state_json LIKE '%\"state\":\"QUEUED\"%'");
            try {
                assertControlFailure(mvc, post(resume), "batch.resume-failed", "RESUME", "group=" + a.id(), 2);
            } finally { jdbc.execute("DROP INDEX fixture_one_queued"); }
            assertThat(jdbc.queryForList(states, String.class)).isEqualTo(before);
            assertThat(service.queue(0, 10, null).waiting()).isZero();
            service.stop();
            service.start();
            service.queuePaused(false);
            assertThat(service.groupPackets(a.id(), 0, 10, null).packets()).hasSize(2)
                    .allMatch(packet -> packet.state() == ManualBatchService.State.FAILED && packet.run() == 1);
            assertThat(calls).hasValue(0);
            rejectRunning(fixture, b.id());
            mvc.perform(post(resume)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.applied").value(2)).andExpect(jsonPath("$.skipped").value(0));
            awaitCompleted(service, a.id());
            assertThat(service.get(b.id()).state()).isEqualTo(ManualBatchService.State.QUEUED);
            assertThat(service.queue(0, 2, null).pauseReason()).isEqualTo(ManualBatchService.PauseReason.FAILURE);
            allowRunning(fixture);
            service.queuePaused(false);
            awaitCompleted(service, b.id());
            assertThat(calls).hasValue(2);
        } finally {
            release.countDown();
            finish.countDown();
            service.stop();
        }
    }

    @Test
    void queuedGroupCanResumeAnIndividualDelayedMemberEvenWhenQueueStartAndRetryDoNothing() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var fixture = service(sourceExecutor(1, ctx -> {
            for (var item : JsonMapper.shared().readTree(ctx.task().definitionJson()).path("works"))
                ctx.workSink().submit(work(item.path("id").asString()));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(ctx -> {
            entered.countDown();
            awaitGate(release);
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        var auto = new ManualBatchService.EnqueuePolicy(true, true, null);
        var mvc = http(fixture);
        String root = "/api/download/batches/";
        try {
            service.settings(new PacketStore.Settings(1, 0));
            var first = service.enqueue(request(fixture.token(), "1"), "fixture-secret", null, auto).packet();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var next = service.enqueue(request(fixture.token(), "2"), "fixture-secret", null, auto).packet();
            assertThat(next.submissionGroup()).isEqualTo(first.id());
            assertThat(service.groups(0, 1, false, null).rows().getFirst().canResume()).isFalse();
            doReturn(ScheduledCredentialBindResult.fromProbe(ScheduledCredentialProbeResult.retryLater("fixture.delay", 120)))
                    .doCallRealMethod().when(fixture.policy()).probeForBinding(any());
            release.countDown();
            awaitCompleted(service, first.id());
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(service.get(next.id()).state()).isEqualTo(ManualBatchService.State.RETRY_LATER));
            mvc.perform(get(root + "groups")).andExpect(status().isOk()).andExpect(jsonPath("$.waiting").value(0))
                    .andExpect(jsonPath("$.rows[0].state").value("QUEUED")).andExpect(jsonPath("$.rows[0].failed").value(0))
                    .andExpect(jsonPath("$.rows[0].canResume").value(true));
            mvc.perform(post(root + "queue/start")).andExpect(status().isNoContent());
            mvc.perform(post(root + "queue/retry")).andExpect(status().isNoContent());
            assertThat(service.get(next.id()).state()).isEqualTo(ManualBatchService.State.RETRY_LATER);
            service.queuePaused(true);
            mvc.perform(post(root + "groups/" + first.id() + "/resume")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.applied").value(1)).andExpect(jsonPath("$.skipped").value(1));
            assertThat(service.get(next.id()).state()).isEqualTo(ManualBatchService.State.QUEUED);
            assertThat(service.groups(0, 1, false, null).rows().getFirst().canResume()).isFalse();
            service.queuePaused(false);
            awaitCompleted(service, next.id());
        } finally {
            release.countDown();
            service.stop();
        }
    }

    @Test
    void initialCredentialProbeCanRequestDelayedRetryBeforeDiscovery() throws Exception {
        var source = spy(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()));
        var fixture = service(source, workExecutor(context -> ScheduledWorkResult.completed()));
        doReturn(ScheduledCredentialBindResult.fromProbe(ScheduledCredentialProbeResult.retryLater("fixture.probe", 3200)))
                .when(fixture.policy()).probeForBinding(any());
        try {
            var id = fixture.service().create(request(fixture.token()), "fixture-secret").id();
            awaitIdle(fixture.service());
            http(fixture).perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/download/batches/{id}", id))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.state").value("RETRY_LATER"))
                    .andExpect(jsonPath("$.code").value("fixture.probe")).andExpect(jsonPath("$.retryAfterMillis").value(3200));
            verify(source, never()).discover(any());
        } finally { fixture.service().stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "FAIL,FAILED,0", "SUSPEND_POLICY_TASK,SUSPENDED,0", "SUSPEND_CREDENTIAL,SUSPENDED,0",
            "RETRY_LATER,RETRY_LATER,7300", "RETRY_LATER,RETRY_LATER,0"})
    void batchStatusReportsGuardDecision(ScheduledGuardDecision.Action action, String state, long delay) throws Exception {
        var decision = new java.util.concurrent.atomic.AtomicReference<>(new ScheduledGuardDecision(action, "fixture.guard", delay));
        var fixture = service(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(context -> ScheduledWorkResult.completed()), false, false, context -> decision.get());
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var id = service.create(request(fixture.token()), "fixture-secret").id();
            awaitIdle(service);
            var get = org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/download/batches/{id}", id);
            var result = mvc.perform(get).andExpect(status().isOk()).andExpect(jsonPath("$.state").value(state))
                    .andExpect(jsonPath("$.code").value("fixture.guard"));
            if (action == ScheduledGuardDecision.Action.RETRY_LATER)
                result.andExpect(jsonPath("$.retryAfterMillis").value(delay));
            else result.andExpect(jsonPath("$.retryAfterMillis").doesNotExist());
            decision.set(ScheduledGuardDecision.proceed());
            service.resume(id, false);
            awaitIdle(service);
            mvc.perform(get).andExpect(jsonPath("$.state").value("COMPLETED"))
                    .andExpect(jsonPath("$.retryAfterMillis").doesNotExist());
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"ALWAYS,false,resume", "REDISCOVERED_ONLY,true,resume",
            "REDISCOVERED_ONLY,false,resume", "REDISCOVERED_ONLY,false,retry"})
    void acceptedWorkSurvivesInterruptionBeforeDispatch(ScheduledPendingReplayPolicy policy, boolean returnsB, String followup) throws Exception {
        String reason = "DOWNLOAD_PATH_ACTION_REQUIRED";
        var scans = new AtomicInteger();
        var calls = new CopyOnWriteArrayList<String>();
        var worker = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(invocation -> {
            ScheduledWork work = invocation.getArgument(0);
            ScheduledWorkContext context = invocation.getArgument(1);
            String id = work.key().id();
            calls.add(id);
            if (id.equals("A") && context.userAction(reason).isEmpty())
                throw new ScheduledExecutionException(ScheduledFailure.Category.USER_ACTION_REQUIRED, reason);
            return ScheduledWorkResult.completed();
        }).when(worker).execute(any(), any());
        var fixture = service(sourceExecutor(1, policy, context -> {
            int scan = scans.incrementAndGet();
            context.workSink().submit(work("A"));
            if (scan != 2 || returnsB) context.workSink().submit(work("B"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), worker);
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var id = service.create(request(fixture.token()), "fixture-secret").id();
            String path = "/api/download/batches/" + id;
            var first = awaitIdle(service);
            assertThat(calls).containsExactly("A");
            mvc.perform(get(path + "/items")).andExpect(jsonPath("$.items[0].message").value(reason))
                    .andExpect(jsonPath("$.items[1].status").value("pending"));
            assertThat(first.paused()).isOne();
            assertThat(first.pending()).isOne();
            assertThat(first.failed()).isZero();
            var decision = new ManualBatchService.Resolve(first.run(), WORK, "A", reason, "TRUNCATE", false);
            mvc.perform(post(path + "/resolve").contentType("application/json").content(JsonMapper.shared().writeValueAsBytes(decision)))
                    .andExpect(status().isOk());
            mvc.perform(post(path + "/resume")).andExpect(status().isOk());
            var resumed = awaitIdle(service);
            if (policy == ScheduledPendingReplayPolicy.REDISCOVERED_ONLY && !returnsB) {
                assertThat(resumed.state()).isEqualTo(ManualBatchService.State.PAUSED);
                assertThat(resumed.completed()).isOne();
                assertThat(calls).containsExactly("A", "A");
                if (followup.equals("retry")) {
                    // 未派发的作品记为等待，不属于失败；只能继续，不能重试。
                    mvc.perform(post(path + "/retry")).andExpect(status().isConflict())
                            .andExpect(jsonPath("$.code").value("batch.no-failed-work"));
                }
                mvc.perform(post(path + "/resume")).andExpect(status().isOk());
                awaitIdle(service);
            }
            mvc.perform(get(path)).andExpect(jsonPath("$.state").value("COMPLETED")).andExpect(jsonPath("$.total").value(2))
                    .andExpect(jsonPath("$.completed").value(2)).andExpect(jsonPath("$.failed").value(0));
            mvc.perform(get(path + "/items")).andExpect(jsonPath("$.items[0].key.id").value("A"))
                    .andExpect(jsonPath("$.items[0].status").value("downloaded")).andExpect(jsonPath("$.items[1].key.id").value("B"))
                    .andExpect(jsonPath("$.items[1].status").value("downloaded"));
            assertThat(calls).containsExactly("A", "A", "B");
            assertThat(scans.get()).isEqualTo(policy == ScheduledPendingReplayPolicy.REDISCOVERED_ONLY && !returnsB ? 3 : 2);
            mvc.perform(post(path + "/retry")).andExpect(status().isConflict());
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = ScheduledFailure.Category.class, names = {"RETRYABLE_NETWORK", "NOT_FOUND"})
    void retryUsesEnvelopeFromMostRecentFailureWithoutDiscovery(ScheduledFailure.Category secondFailure) throws Exception {
        var scans = new AtomicInteger();
        var revisions = new CopyOnWriteArrayList<Integer>();
        var worker = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(invocation -> {
            ScheduledWork work = invocation.getArgument(0);
            int revision = JsonMapper.shared().readTree(work.payloadJson()).required("revision").asInt();
            revisions.add(revision);
            if (revision == 1) throw new ScheduledExecutionException(ScheduledFailure.Category.NOT_FOUND, "fixture.missing");
            if (revisions.size() == 2) throw new ScheduledExecutionException(secondFailure, "fixture.unavailable");
            return ScheduledWorkResult.completed();
        }).when(worker).execute(any(), any());
        var fixture = service(sourceExecutor(1, context -> {
            var work = new ScheduledWork(new ScheduledWorkKey(WORK, "item"), "fixture.work", 1,
                    "{\"revision\":" + scans.incrementAndGet() + "}", ScheduledWorkPresentation.empty(), List.of());
            context.workSink().submit(work);
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), worker);
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var id = service.create(request(fixture.token()), "fixture-secret").id();
            String path = "/api/download/batches/" + id;
            assertThat(awaitIdle(service).failed()).isOne();
            mvc.perform(post(path + "/resume")).andExpect(status().isOk());
            assertThat(awaitIdle(service).failed()).isOne();
            mvc.perform(post(path + "/retry")).andExpect(status().isOk());
            assertThat(awaitIdle(service).completed()).isOne();
            mvc.perform(get(path + "/items")).andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.items[0].status").value("downloaded"));
            assertThat(revisions).containsExactly(1, 2, 2);
            assertThat(scans.get()).isEqualTo(2);
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"retry", "resume"})
    void redispatchedItemUsesCurrentExecutorPublication(String operation) throws Exception {
        var firstResult = new ScheduledWorkResult(ScheduledWorkResult.Outcome.COMPLETED, "generation-one", java.util.Map.of());
        var first = spy(workExecutor(context -> firstResult));
        doThrow(new ScheduledExecutionException(ScheduledFailure.Category.NOT_FOUND, "fixture.missing"))
                .when(first).execute(argThat(work -> work.key().id().equals("recover")), any());
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("completed"));
            context.workSink().submit(work("recover"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), first, true);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var second = spy(workExecutor(context -> {
            started.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("executor not released");
            } catch (InterruptedException failure) { throw ScheduledExecutionException.cancelled(); }
            return new ScheduledWorkResult(ScheduledWorkResult.Outcome.COMPLETED, "generation-two", java.util.Map.of());
        }));
        var mvc = http(fixture);
        var service = fixture.service();
        try {
            var id = service.create(request(fixture.token()), "fixture-secret").id();
            String path = "/api/download/batches/" + id;
            var initial = awaitIdle(service);
            assertThat(initial.completed()).isOne();
            assertThat(initial.failed()).isOne();
            var old = fixture.workPublication();
            assertThat(ScheduleCapabilityRegistryTestAccess.withdraw(fixture.registry(), old)).isPresent();
            var replacement = publishWork(fixture.registry(), 2, second);
            assertThat(replacement.publicationId()).isNotEqualTo(old.publicationId());
            assertThat(activationToken(fixture.registry())).isEqualTo(fixture.token());

            mvc.perform(post(path + "/" + operation)).andExpect(status().isOk());
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            var items = get(path + "/items");
            mvc.perform(items).andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[1].status").value("running"))
                    .andExpect(jsonPath("$.items[1].workExecutorPublicationId").value(replacement.publicationId()));
            release.countDown();
            assertThat(awaitIdle(service).state()).isEqualTo(ManualBatchService.State.COMPLETED);
            mvc.perform(get(path)).andExpect(jsonPath("$.total").value(2)).andExpect(jsonPath("$.completed").value(2))
                    .andExpect(jsonPath("$.failed").value(0)).andExpect(jsonPath("$.skipped").value(0));
            var response = mvc.perform(items).andExpect(status().isOk()).andReturn().getResponse();
            var page = JsonMapper.shared().readValue(response.getContentAsByteArray(), ManualBatchService.Items.class);
            assertThat(page.total()).isEqualTo(2);
            assertThat(page.items()).extracting(item -> item.key().id()).containsExactly("completed", "recover");
            assertThat(page.items()).extracting(item -> item.result().resultCode()).containsExactly("generation-one", "generation-two");
            assertThat(page.items()).extracting(ScheduleRunQueue.Item::workExecutorOwner).containsExactly(old.owner(), replacement.owner());
            assertThat(page.items()).extracting(ScheduleRunQueue.Item::workExecutorPublicationId)
                    .containsExactly(old.publicationId(), replacement.publicationId());
            verify(second, never()).execute(argThat(work -> work.key().id().equals("completed")), any());
            verify(second).execute(argThat(work -> work.key().id().equals("recover")), any());
        } finally { release.countDown(); service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,DEFAULT_NAME", "true,TRUNCATE", "false,TRUNCATE", "true,DEFAULT_NAME"})
    void onlyFirstPendingDecisionIsConsumed(boolean remember, String choice) throws Exception {
        String reason = "DOWNLOAD_PATH_ACTION_REQUIRED";
        var discoveries = new AtomicInteger();
        var actions = new CopyOnWriteArrayList<String>();
        var fixture = service(sourceExecutor(1, context -> {
            if (discoveries.incrementAndGet() == 1) context.workSink().submit(work("42"));
            else context.workSink().submit(work("next"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            actions.add(context.userAction(reason).orElse("ASK"));
            if (actions.size() <= 2) {
                var action = DownloadPathAction.parse(actions.getLast());
                try {
                    var plan = DownloadPathPlan.resolve(java.nio.file.Path.of("works"),
                            path -> !path.endsWith("too-long.jpg"), cap -> List.of(cap == 1 ? "t" : "too-long"),
                            List.of("default"), List.of(".jpg"), List.of(), action);
                    assertThat(plan.baseNames()).containsExactly(choice.equals("DEFAULT_NAME") ? "default" : "t");
                } catch (DownloadPathPlan.NeedsAction waiting) {
                    throw new ScheduledExecutionException(ScheduledFailure.Category.USER_ACTION_REQUIRED, waiting.getMessage());
                }
            }
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var id = service.create(request(fixture.token()), "fixture-secret").id();
            var waiting = awaitIdle(service);
            String path = "/api/download/batches/" + id;
            var json = JsonMapper.shared();
            var decision = json.createObjectNode().put("expectedRun", waiting.run()).put("workType", WORK)
                    .put("workId", "42").put("reasonCode", reason).put("userAction", choice).put("rememberForRun", remember);
            for (String field : List.of("workId", "workType", "reasonCode", "userAction")) {
                mvc.perform(post(path + "/resolve").contentType("application/json")
                        .content(json.writeValueAsBytes(decision.deepCopy().put(field, 42))))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_TOOL_REQUEST"))
                        .andExpect(jsonPath("$.field").value("/" + field)).andExpect(jsonPath("$.reason").value("type"));
            }
            for (String unsupported : List.of("TRUNCAT", "ASK")) {
                mvc.perform(post(path + "/resolve").contentType("application/json")
                        .content(json.writeValueAsBytes(decision.deepCopy().put("userAction", unsupported))))
                        .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_TOOL_REQUEST"))
                        .andExpect(jsonPath("$.field").value("/userAction")).andExpect(jsonPath("$.reason").value("invalid_value"));
            }
            mvc.perform(post(path + "/resolve").contentType("application/json").content(json.writeValueAsBytes(decision)))
                    .andExpect(status().isOk());
            decision.put("userAction", "CANCEL").put("rememberForRun", !remember);
            var resolved = service.items(id, 0, 1).items().getFirst();
            assertThat(resolved.status()).isEqualTo("paused");
            assertThat(resolved.message()).isNull();
            mvc.perform(post(path + "/resolve").contentType("application/json").content(json.writeValueAsBytes(decision)))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            // 待确认的作品不属于失败：重试被拒绝，继续才会带着已作出的选择执行。
            mvc.perform(post(path + "/retry")).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("batch.no-failed-work"));
            mvc.perform(post(path + "/resume")).andExpect(status().isOk());
            awaitIdle(service);
            mvc.perform(get(path + "/items")).andExpect(jsonPath("$.items[0].key.id").value("42"))
                    .andExpect(jsonPath("$.items[0].status").value("downloaded"));
            assertThat(actions).containsExactly("ASK", choice, remember ? choice : "ASK");
        } finally { service.stop(); }
    }

    @Test
    void rejectedDefinitionLeavesNoBatchOrCredentialProbe() throws Exception {
        var source = spy(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()));
        doThrow(new ScheduledExecutionException(ScheduledFailure.Category.INVALID_DEFINITION, "fixture.invalid"))
                .when(source).prepare(argThat(draft -> draft.definitionJson().equals("{\"valid\":false}")));
        var fixture = service(source, workExecutor(context -> ScheduledWorkResult.completed()));
        var mvc = http(fixture);
        var json = JsonMapper.shared();
        String base = "/api/download/batches";
        var body = json.createObjectNode().put("name", "Fixture").put("sourceType", SOURCE).put("activationToken", fixture.token());
        var definition = body.putObject("definition").put("valid", false);
        try {
            mvc.perform(post(base).contentType("application/json").header("X-Acquisition-Credential", "fixture-secret")
                    .content(json.writeValueAsBytes(body))).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_TOOL_REQUEST")).andExpect(jsonPath("$.field").value("/definition"))
                    .andExpect(jsonPath("$.reason").value("invalid_value")).andExpect(header().doesNotExist("Location"));
            mvc.perform(get(base)).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(0));
            assertThat(fixture.probes()).hasValue(0);
            verify(source, never()).discover(any());
            definition.put("valid", true);
            String location = mvc.perform(post(base).contentType("application/json").header("X-Acquisition-Credential", "fixture-secret")
                    .content(json.writeValueAsBytes(body))).andExpect(status().isAccepted())
                    .andReturn().getResponse().getHeader("Location");
            assertThat(location).isEqualTo(base + "/" + awaitIdle(fixture.service()).id());
            mvc.perform(get(location)).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("COMPLETED"));
            assertThat(fixture.probes().get()).isPositive();
        } finally { fixture.service().stop(); }
    }

    @Test
    void concurrentCreateCannotPublishOverDefinitionBeingChecked() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var source = spy(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()));
        doAnswer(call -> {
            entered.countDown();
            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("preparation timed out");
            return call.callRealMethod();
        }).when(source).prepare(any());
        var fixture = service(source, workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            var command = request(fixture.token());
            var creating = CompletableFuture.supplyAsync(() -> service.create(command, null));
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(service.current()).isNull();
            var second = CompletableFuture.supplyAsync(() -> service.create(command, null));
            release.countDown();
            assertThat(creating.get(10, TimeUnit.SECONDS).id()).isNotEqualTo(second.get(10, TimeUnit.SECONDS).id());
            assertThat(service.queue(0, 10, null).total()).isEqualTo(2);
        } finally {
            release.countDown();
            service.stop();
        }
    }

    @Test
    void shutdownWaitsForWorkAndCredentialReplacementRequiresIdleRun() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("blocked"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            entered.countDown();
            try { if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("release timeout"); }
            catch (InterruptedException failure) { throw ScheduledExecutionException.cancelled(); }
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        var stopped = new CountDownLatch(1);
        try {
            var accepted = service.create(request(fixture.token()), "fixture-secret");
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> service.credentials(accepted.id(), accepted.run(), "replacement"))
                    .isInstanceOf(IllegalStateException.class);
            Thread.ofPlatform().start(() -> { service.stop(); stopped.countDown(); });
            assertThat(stopped.await(50, TimeUnit.MILLISECONDS)).isFalse();
            release.countDown();
            assertThat(stopped.await(10, TimeUnit.SECONDS)).isTrue();
            service.start();
            assertThat(service.queue(0, 10, null).paused()).isTrue();
            assertThat(service.get(accepted.id()).state()).isEqualTo(ManualBatchService.State.SUSPENDED);
            assertThat(service.get(accepted.id()).code()).isEqualTo("batch.credentials-required");
        } finally { release.countDown(); service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void cancellingOneItemPreservesSiblingAndAlreadyCommittedResult(boolean committed) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executions = new AtomicInteger();
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("first"));
            context.workSink().submit(work("second"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            if (executions.getAndIncrement() == 0) {
                entered.countDown();
                try {
                    if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("release timeout");
                } catch (InterruptedException interrupted) {
                    throw ScheduledExecutionException.cancelled();
                }
                assertThat(top.sywyar.pixivdownload.core.download.DownloadCancellation.requested()).isTrue();
                if (!committed) context.cancellation().throwIfCancellationRequested();
            } else {
                assertThat(context.cancellation().isCancellationRequested()).isFalse();
            }
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        try {
            var batch = service.create(request(fixture.token()), "fixture-secret");
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(service.items(batch.id(), 0, 1, true).offPageActiveWork()).isNull();
            assertThat(service.items(batch.id(), 1, 1, true).offPageActiveWork().key()).isEqualTo(work("first").key());
            assertThat(service.cancelWork(batch.id(), work("first").key())).isTrue();
            release.countDown();
            var done = awaitIdle(service);
            assertThat(done.state()).isEqualTo(ManualBatchService.State.COMPLETED);
            assertThat(done.completed()).isEqualTo(committed ? 2 : 1);
            assertThat(service.items(batch.id(), 0, 2).items()).extracting(ScheduleRunQueue.Item::status)
                    .containsExactly(committed ? ScheduleRunQueue.STATUS_DOWNLOADED : ScheduleRunQueue.STATUS_CANCELLED,
                            ScheduleRunQueue.STATUS_DOWNLOADED);
            assertThat(executions).hasValue(2);
            if (!committed) {
                var key = work("first").key();
                assertThatThrownBy(() -> service.item(batch.id(), key, ManualBatchService.ItemAction.RESUME, null))
                        .hasMessage("batch.credentials-required");
                assertThat(service.get(batch.id()).state()).isEqualTo(ManualBatchService.State.SUSPENDED);
                service.credentials(batch.id(), done.run(), "fixture-secret");
                service.item(batch.id(), key, ManualBatchService.ItemAction.RESUME, null);
                awaitCompleted(service, batch.id());
                assertThat(service.get(batch.id()).completed()).isEqualTo(2);
            }
        } finally { release.countDown(); service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = ManualBatchService.ItemAction.class, names = {"PAUSE", "CANCEL"})
    @DisplayName("队列暂停让已开始的作品下完后回到队列等待，未开始作品的暂停或取消在重启后保留")
    void queuePausePreservesExplicitWorkStopAcrossRestart(ManualBatchService.ItemAction action) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executed = new CopyOnWriteArrayList<String>();
        var started = work("started");
        var waiting = work("waiting");
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(started);
            context.workSink().submit(waiting);
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), blockingFirstWork(executed, entered, release));
        var saved = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of("saved-fixture"));
        when(fixture.library().enabledSelections()).thenReturn(List.of(
                new top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.Selection("primary", saved)));
        when(fixture.library().resolve(List.of("primary"))).thenReturn(saved);
        var service = fixture.service();
        try {
            var packet = service.create(request(fixture.token(), "started", "waiting"), "saved-fixture").id();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> service.item(packet, started.key(), ManualBatchService.ItemAction.PAUSE, null))
                    .hasMessage("batch.work-started");
            service.item(packet, waiting.key(), action, null);
            service.queuePaused(true);
            assertThat(service.queue(0, 10, null).pauseReason()).isEqualTo(ManualBatchService.PauseReason.USER);
            // 收尾中的下载包会回到队列，继续队列会再次执行它。
            assertThat(service.queue(0, 10, null).waiting()).isOne();
            release.countDown();
            boolean held = action == ManualBatchService.ItemAction.PAUSE;
            assertThat(awaitIdle(service).state()).isEqualTo(ManualBatchService.State.QUEUED);
            service.stop();
            service.start();
            assertThat(service.queue(0, 10, null).pauseReason()).isEqualTo(ManualBatchService.PauseReason.STARTUP);
            assertThat(service.queue(0, 10, null).waiting()).isOne();
            service.queuePaused(false);
            assertThat(service.queue(0, 10, null).pauseReason()).isNull();
            var afterRestart = awaitIdle(service);
            assertThat(afterRestart.state()).isEqualTo(held ? ManualBatchService.State.PAUSED : ManualBatchService.State.COMPLETED);
            assertThat(service.queue(0, 10, null).waiting()).isZero();
            assertThat(service.items(packet, 0, 2).items()).extracting(ScheduleRunQueue.Item::status)
                    .containsExactly(ScheduleRunQueue.STATUS_DOWNLOADED, held ? "held" : ScheduleRunQueue.STATUS_CANCELLED);
            assertThat(afterRestart.paused()).isEqualTo(held ? 1 : 0);
            assertThat(afterRestart.cancelled()).isEqualTo(held ? 0 : 1);
            assertThat(executed).containsExactly("started");
            if (held) {
                service.item(packet, waiting.key(), ManualBatchService.ItemAction.RESUME, null);
                awaitCompleted(service, packet);
                assertThat(executed).containsExactly("started", "waiting");
            }
        } finally { release.countDown(); service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"packet", "queue", "cancel"})
    void queuedWorkerOnlyStartsIfDrainHasNotBeenRequested(String stop) throws Exception {
        var queued = new LinkedBlockingQueue<Runnable>();
        var capture = new java.util.concurrent.atomic.AtomicBoolean(true);
        TaskExecutor executor = work -> {
            synchronized (queued) {
                if (capture.get()) {
                    queued.add(work);
                    return;
                }
            }
            work.run();
        };
        var executed = new AtomicInteger();
        var finalizedAttempts = new CopyOnWriteArrayList<Long>();
        var batchGuardAttempts = new CopyOnWriteArrayList<Long>();
        var source = spy(sourceExecutor(1, context -> {
            context.workSink().submit(work("queued"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }));
        when(source.plan(any())).thenReturn(new ScheduledExecutionPlan(java.util.Set.of(WORK), POLICY,
                ScheduledCredentialRequirement.REQUIRED, false, List.of(new ScheduledGuardBinding(GUARD, java.util.Set.of(ScheduledGuardPoint.WORK_BATCH), 1)),
                "fixture.checkpoint", 1, 1, 0L, ScheduledNetworkRoute.inherit()));
        var workExecutor = spy(workExecutor(context -> {
            executed.incrementAndGet();
            return ScheduledWorkResult.completed();
        }));
        doAnswer(call -> {
            ScheduledWorkRunContext context = call.getArgument(0);
            finalizedAttempts.add(context.statistics().attemptedWorkCount());
            return null;
        }).when(workExecutor).finishRun(any());
        var fixture = service(source, workExecutor, false, false, context -> {
            if (context.point() == ScheduledGuardPoint.WORK_BATCH) batchGuardAttempts.add(context.attemptedWorkCount());
            return ScheduledGuardDecision.proceed();
        }, """
                {"type":"object","examples":[{}]}
                """, executor);
        var service = fixture.service();
        Runnable captured = null;
        try {
            service.settings(new PacketStore.Settings(1, 0));
            var id = service.create(request(fixture.token()), "fixture-secret").id();
            captured = queued.poll(10, TimeUnit.SECONDS);
            assertThat(captured).isNotNull();
            assertThat(service.get(id).pending()).isOne();
            if ("queue".equals(stop)) service.queuePaused(true);
            else service.stop(id, !"cancel".equals(stop));
            captured.run();
            var stopped = awaitIdle(service);
            assertThat(executed).hasValue(0);
            assertThat(stopped.code()).isNull();
            assertThat(batchGuardAttempts).isEmpty();
            if ("cancel".equals(stop)) {
                assertThat(stopped.state()).isEqualTo(ManualBatchService.State.CANCELLED);
                assertThat(stopped.cancelled()).isOne();
                assertThat(finalizedAttempts).isEmpty();
            } else {
                assertThat(stopped.pending()).isOne();
                assertThat(stopped.state()).isEqualTo("queue".equals(stop) ? ManualBatchService.State.QUEUED : ManualBatchService.State.PAUSED);
                assertThat(finalizedAttempts).containsExactly(0L);
                capture.set(false);
                if ("queue".equals(stop)) service.queuePaused(false);
                else service.resume(id, false);
                awaitCompleted(service, id);
                assertThat(executed).hasValue(1);
                assertThat(finalizedAttempts).containsExactly(0L, 1L);
                assertThat(batchGuardAttempts).containsExactly(1L);
            }
        } finally {
            if (captured != null) captured.run();
            var remaining = new java.util.ArrayList<Runnable>();
            synchronized (queued) {
                capture.set(false);
                queued.drainTo(remaining);
            }
            remaining.forEach(Runnable::run);
            service.stop();
        }
    }

    @Test
    void queueActiveWorkCountUsesAllVisiblePacketsAcrossPages() throws Exception {
        var entered = new CountDownLatch(3);
        var release = new CountDownLatch(1);
        var fixture = service(sourceExecutor(1, context -> {
            var selection = JsonMapper.shared().readTree(context.task().definitionJson()).path("works").get(0);
            context.workSink().submit(work(selection.path("id").asString()));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            entered.countDown();
            try { assertThat(release.await(10, TimeUnit.SECONDS)).isTrue(); }
            catch (InterruptedException interrupted) { throw ScheduledExecutionException.cancelled(); }
            return ScheduledWorkResult.completed();
        }));
        var grants = java.util.Set.of("core:batches.create", "fixture:batches.execute");
        var firstOwner = new ProgramIdentity(java.util.UUID.randomUUID(), grants);
        var secondOwner = new ProgramIdentity(java.util.UUID.randomUUID(), grants);
        var service = fixture.service();
        try {
            var first = service.create(request(fixture.token(), "first"), "fixture-secret", firstOwner).id();
            var second = service.create(request(fixture.token(), "second"), "fixture-secret", firstOwner).id();
            var other = service.create(request(fixture.token(), "other"), "fixture-secret", secondOwner).id();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            service.queuePaused(true);
            for (int offset : List.of(0, 1)) {
                var queue = service.queue(offset, 1, firstOwner);
                assertThat(queue.packets()).extracting(ManualBatchService.View::id)
                        .containsExactly(offset == 0 ? first : second);
                assertThat(queue.activeWorks()).isEqualTo(2);
                assertThat(queue.downloading()).isTrue();
            }
            assertThat(service.queue(0, 1, secondOwner).activeWorks()).isOne();
            assertThat(service.queue(0, 1, null).activeWorks()).isEqualTo(3);
            http(fixture).perform(get("/api/download/batches/{id}/items", other)
                            .param("exportOrder", "true").requestAttr(ProgramIdentity.REQUEST_ATTRIBUTE, firstOwner))
                    .andExpect(status().isNotFound());
            release.countDown();
            awaitIdle(service);
            assertThat(service.queue(0, 1, secondOwner).activeWorks()).isZero();
            assertThat(service.queue(0, 1, secondOwner).downloading()).isFalse();
        } finally { release.countDown(); service.stop(); }
    }

    /** 第一件作品在 release 前保持执行，并在等待期间响应协作式取消；其余作品立即完成。 */
    private static ScheduledWorkExecutor blockingFirstWork(List<String> executed, CountDownLatch entered, CountDownLatch release) {
        return new ScheduledWorkExecutor() {
            @Override public String workType() { return WORK; }
            @Override public ScheduledWorkResult execute(ScheduledWork work, ScheduledWorkContext context) throws ScheduledExecutionException {
                executed.add(work.key().id());
                if (executed.size() == 1) {
                    entered.countDown();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (release.getCount() > 0) {
                        context.cancellation().throwIfCancellationRequested();
                        if (System.nanoTime() > deadline) throw new AssertionError("release timeout");
                        try { Thread.sleep(2); } catch (InterruptedException interrupted) { throw ScheduledExecutionException.cancelled(); }
                    }
                    context.cancellation().throwIfCancellationRequested();
                }
                return ScheduledWorkResult.completed();
            }
        };
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @DisplayName("暂停让已开始的作品下完且不再开始新作品；取消立即中断并成为终态")
    void pauseDrainsStartedWorkWhileCancelInterruptsAndEndsThePacket(boolean cancel) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executed = new CopyOnWriteArrayList<String>();
        var fixture = service(sourceExecutor(1, context -> {
            for (String id : List.of("first", "second", "third")) context.workSink().submit(work(id));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), blockingFirstWork(executed, entered, release));
        var service = fixture.service();
        try {
            var id = service.create(request(fixture.token(), "first", "second", "third"), "fixture-secret").id();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(service.stop(id, !cancel).state())
                    .isEqualTo(cancel ? ManualBatchService.State.CANCELLING : ManualBatchService.State.PAUSING);
            if (!cancel) release.countDown();
            var stopped = awaitIdle(service);
            assertThat(executed).containsExactly("first");
            assertThat(stopped.total()).isEqualTo(3);
            if (cancel) {
                assertThat(stopped.state()).isEqualTo(ManualBatchService.State.CANCELLED);
                assertThat(stopped.completed()).isZero();
                assertThat(stopped.pending()).isZero();
                assertThat(stopped.cancelled()).isEqualTo(3);
                var page = service.items(id, 0, 10);
                assertThat(page.items()).extracting(ScheduleRunQueue.Item::status).containsOnly(ScheduleRunQueue.STATUS_CANCELLED);
                assertThat(page.undiscoveredWorks()).extracting(ManualBatchService.UndiscoveredWork::status).containsOnly("cancelled");
                assertThatThrownBy(() -> service.resume(id, false)).hasMessage("batch.cancelled");
                assertThatThrownBy(() -> service.resume(id, true)).hasMessage("batch.cancelled");
                assertThatThrownBy(() -> service.item(id, work("first").key(), ManualBatchService.ItemAction.RESUME, null))
                        .hasMessage("batch.cancelled");
                assertThat(service.membership(List.of(work("first").key()), null)).isEmpty();
                assertThat(service.queue(0, 10, null).attention()).isEqualTo(new ManualBatchService.Attention(0, 0, 0, 0, 0, false));
            } else {
                assertThat(stopped.state()).isEqualTo(ManualBatchService.State.PAUSED);
                assertThat(stopped.completed()).isOne();
                assertThat(stopped.pending()).isEqualTo(2);
                assertThat(service.queue(0, 10, null).attention()).isEqualTo(new ManualBatchService.Attention(0, 0, 0, 1, 0, false));
                service.resume(id, false);
                awaitCompleted(service, id);
                assertThat(service.get(id).completed()).isEqualTo(3);
                assertThat(executed).containsExactly("first", "second", "third");
            }
        } finally { release.countDown(); service.stop(); }
    }

    @Test
    @DisplayName("空闲下载包的取消随作品状态原子保存，重启补齐未发现作品")
    void idlePacketCancelMarksRemainingWorksCancelled() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executed = new CopyOnWriteArrayList<String>();
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("done"));
            context.workSink().submit(work("later"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), blockingFirstWork(executed, entered, release));
        var saved = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of("saved-fixture"));
        when(fixture.library().enabledSelections()).thenReturn(List.of(
                new top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.Selection("primary", saved)));
        when(fixture.library().resolve(List.of("primary"))).thenReturn(saved);
        var service = fixture.service();
        try {
            var id = service.create(request(fixture.token(), "done", "later"), "saved-fixture").id();
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            service.stop(id, true);
            release.countDown();
            var paused = awaitIdle(service);
            assertThat(paused.state()).isEqualTo(ManualBatchService.State.PAUSED);
            assertThat(paused.pending()).isOne();
            fixture.jdbc().execute("ALTER TABLE download_packet_selection RENAME COLUMN initial_status TO fixture_unavailable_status");
            try {
                assertThatThrownBy(() -> service.stop(id, false)).isInstanceOf(RuntimeException.class);
            } finally {
                fixture.jdbc().execute("ALTER TABLE download_packet_selection RENAME COLUMN fixture_unavailable_status TO initial_status");
            }
            assertThat(service.get(id).state()).isEqualTo(ManualBatchService.State.PAUSED);
            service.stop();
            service.start();
            assertThat(service.get(id).state()).isEqualTo(ManualBatchService.State.PAUSED);
            assertThat(service.get(id).pending()).isOne();
            var cancelled = service.stop(id, false);
            assertThat(cancelled.state()).isEqualTo(ManualBatchService.State.CANCELLED);
            assertThat(cancelled.completed()).isOne();
            assertThat(cancelled.cancelled()).isOne();
            assertThat(cancelled.pending()).isZero();
            assertThat(service.items(id, 0, 2).undiscoveredWorks())
                    .containsExactly(new ManualBatchService.UndiscoveredWork(work("later").key(), "cancelled"));
            assertThat(service.membership(List.of(work("later").key()), null)).isEmpty();
            service.stop();
            // 模拟下载包状态已落盘、未发现作品的状态尚未更新时中断。
            assertThat(fixture.jdbc().update("UPDATE download_packet_selection SET initial_status = NULL WHERE packet_id = ? AND work_id = ?",
                    id.toString(), "later")).isOne();
            service.start();
            assertThat(service.get(id).state()).isEqualTo(ManualBatchService.State.CANCELLED);
            assertThat(service.get(id).cancelled()).isOne();
            assertThat(service.get(id).pending()).isZero();
            assertThat(executed).containsExactly("done");
        } finally { release.countDown(); service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"resume", "retry"})
    void exactUndiscoveredWorkControlUsesSameIdleGuardAndSurvivesRestart(String action) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executed = new CopyOnWriteArrayList<String>();
        var fixture = service(sourceExecutor(1, context -> {
            for (var row : JsonMapper.shared().readTree(context.task().definitionJson()).path("works")) {
                context.cancellation().throwIfCancellationRequested();
                context.workSink().submit(work(row.path("id").asString()));
                context.workSink().drain();
            }
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), blockingFirstWork(executed, entered, release));
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            service.queuePaused(true);
            var id = service.create(request(fixture.token(), "first", "second", "third"), durableCredential(fixture)).id();
            var second = work("second").key();
            service.item(id, second, ManualBatchService.ItemAction.CANCEL, null);
            service.queuePaused(false);
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            String route = "/api/download/batches/" + id + "/items/" + action;
            String body = JsonMapper.shared().writeValueAsString(second);
            mvc.perform(post(route).contentType("application/json").content(body)).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("batch.not-idle"));
            assertThat(service.items(id, 0, 10).undiscoveredWorks()).contains(
                    new ManualBatchService.UndiscoveredWork(second, "cancelled"));
            service.queuePaused(true);
            service.stop(id, true);
            release.countDown();
            assertThat(awaitIdle(service).state()).isEqualTo(ManualBatchService.State.PAUSED);
            mvc.perform(post(route).contentType("application/json").content(body)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("QUEUED"));
            assertThat(executed).containsExactly("first");
            service.stop();
            service.start();
            service.queuePaused(false);
            var done = awaitIdle(service);
            assertThat(done.completed()).isEqualTo(2);
            assertThat(done.pending()).isOne();
            assertThat(executed).containsExactly("first", "second");
            assertThat(service.items(id, 0, 10).undiscoveredWorks())
                    .containsExactly(new ManualBatchService.UndiscoveredWork(work("third").key(), "pending"));
        } finally { release.countDown(); service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {0, 100})
    @DisplayName("恢复时读取明细失败应保留原批次，修复后只重试失败项")
    void failedLedgerHydrationLeavesIdlePacketIntact(int ordinal) throws Exception {
        // 缺列在首次查询就失败；坏 JSON 位于第二页首行，必须保留完整第一页。
        int failureIndex = ordinal == 0 ? 1 : ordinal;
        String failedId = "item-" + failureIndex;
        var items = java.util.stream.IntStream.rangeClosed(0, failureIndex).mapToObj(i -> "item-" + i).toList();
        var fail = new java.util.concurrent.atomic.AtomicBoolean(true);
        var executed = new CopyOnWriteArrayList<String>();
        var worker = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(call -> {
            ScheduledWork item = call.getArgument(0);
            executed.add(item.key().id());
            if (failedId.equals(item.key().id()) && fail.get())
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.retry");
            return ScheduledWorkResult.completed();
        }).when(worker).execute(any(), any());
        var fixture = service(sourceExecutor(1, context -> {
            for (String id : items) context.workSink().submit(work(id));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), worker);
        var service = fixture.service();
        try {
            var id = service.create(request(fixture.token()), durableCredential(fixture)).id();
            assertThat(awaitIdle(service, Duration.ofSeconds(30)).failed()).isOne();
            var jdbc = fixture.jdbc();
            if (ordinal == 0) {
                jdbc.execute("ALTER TABLE download_packet_items RENAME COLUMN work_json TO fixture_unavailable_work");
                try {
                    assertThatThrownBy(() -> service.resume(id, true)).isInstanceOf(org.springframework.dao.DataAccessException.class);
                } finally {
                    jdbc.execute("ALTER TABLE download_packet_items RENAME COLUMN fixture_unavailable_work TO work_json");
                }
            } else {
                String original = jdbc.queryForObject("SELECT work_json FROM download_packet_items WHERE packet_id = ? AND ordinal = ?",
                        String.class, id.toString(), ordinal);
                jdbc.update("UPDATE download_packet_items SET work_json = '[' WHERE packet_id = ? AND ordinal = ?", id.toString(), ordinal);
                try {
                    assertThatThrownBy(() -> service.resume(id, true)).isInstanceOf(tools.jackson.core.JacksonException.class);
                } finally {
                    jdbc.update("UPDATE download_packet_items SET work_json = ? WHERE packet_id = ? AND ordinal = ?",
                            original, id.toString(), ordinal);
                }
            }
            var unchanged = service.get(id);
            assertThat(unchanged.failed()).isOne();
            assertThat(unchanged.completed()).isEqualTo(failureIndex);
            assertThat(service.items(id, 0, 50).total()).isEqualTo(items.size());
            assertThat(executed).containsExactlyInAnyOrderElementsOf(items);
            fail.set(false);
            service.resume(id, true);
            assertThat(awaitIdle(service).completed()).isEqualTo(items.size());
            assertThat(executed).hasSize(items.size() + 1).endsWith(failedId);
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"A,resume", "A,retry", "B,resume", "B,retry", "C,resume", "C,retry",
            "A,packet-retry", "A,queue-retry"})
    void restartedPacketReplaysOnlyTheRequestedWorkWithoutStoredPending(String target, String action) throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var worker = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(invocation -> {
            ScheduledWork item = invocation.getArgument(0);
            calls.add(item.key().id());
            if (calls.size() == 1) throw new ScheduledExecutionException(ScheduledFailure.Category.NOT_FOUND, "fixture.not-found");
            return ScheduledWorkResult.completed();
        }).when(worker).execute(any(), any());
        var fixture = service(sourceExecutor(1, context -> {
            for (String id : List.of("A", "B", "C")) context.workSink().submit(work(id));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), worker);
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            service.queuePaused(true);
            var id = service.create(request(fixture.token(), "A", "B", "C"), durableCredential(fixture)).id();
            service.item(id, work("B").key(), ManualBatchService.ItemAction.PAUSE, null);
            service.item(id, work("C").key(), ManualBatchService.ItemAction.CANCEL, null);
            service.queuePaused(false);
            var first = awaitIdle(service);
            var initial = java.util.Map.of("A", ScheduleRunQueue.STATUS_FAILED, "B", "held", "C", ScheduleRunQueue.STATUS_CANCELLED);
            assertThat(service.items(id, 0, 10).items()).hasSize(3).allSatisfy(row ->
                    assertThat(row.status()).isEqualTo(initial.get(row.key().id())));
            assertThat(fixture.jdbc().queryForObject("SELECT COUNT(*) FROM download_packet_items WHERE pending_json IS NOT NULL", Long.class)).isZero();

            service.stop();
            service.start();
            String route = "/api/download/batches/" + id;
            mvc.perform(post(route + "/items/pause").contentType("application/json")
                            .content(JsonMapper.shared().writeValueAsBytes(work("C").key())))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            switch (action) {
                case "packet-retry" -> mvc.perform(post(route + "/retry")).andExpect(status().isOk());
                case "queue-retry" -> service.retryFailed(null);
                default -> mvc.perform(post(route + "/items/" + action).contentType("application/json")
                                .content(JsonMapper.shared().writeValueAsBytes(work(target).key())))
                        .andExpect(status().isOk());
            }
            mvc.perform(get(route)).andExpect(jsonPath("$.state").value("QUEUED"))
                    .andExpect(jsonPath("$.runIdentity").value(first.runIdentity())).andExpect(jsonPath("$.run").value(1));
            assertThat(calls).containsExactly("A");
            service.queuePaused(false);
            var next = awaitIdle(service);
            assertThat(next.run()).isEqualTo(2);
            assertThat(next.runIdentity()).isNotBlank().isNotEqualTo(first.runIdentity());
            assertThat(calls).containsExactly("A", target);
            assertThat(service.items(id, 0, 10).items()).hasSize(3).allSatisfy(row ->
                    assertThat(row.status()).isEqualTo(target.equals(row.key().id()) ? ScheduleRunQueue.STATUS_DOWNLOADED
                            : initial.get(row.key().id())));
        } finally { service.stop(); }
    }

    @Test
    void startsRecoveredRunningWorkWithoutStoredPending() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var worker = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(invocation -> {
            ScheduledWork item = invocation.getArgument(0);
            calls.add(item.key().id());
            if (calls.size() == 1) throw new ScheduledExecutionException(ScheduledFailure.Category.NOT_FOUND, "fixture.not-found");
            return ScheduledWorkResult.completed();
        }).when(worker).execute(any(), any());
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("interrupted"));
            context.workSink().submit(work("done"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), worker);
        var service = fixture.service();
        try {
            var id = service.create(request(fixture.token()), durableCredential(fixture)).id();
            var first = awaitIdle(service);
            assertThat(first.failed()).isOne();
            assertThat(first.completed()).isOne();
            service.stop();

            String header = fixture.jdbc().queryForObject("SELECT state_json FROM download_packets WHERE packet_id = ?",
                    String.class, id.toString());
            var interrupted = (tools.jackson.databind.node.ObjectNode) JsonMapper.shared().readTree(header);
            interrupted.put("state", "RUNNING");
            assertThat(fixture.jdbc().update("UPDATE download_packets SET state_json = ? WHERE packet_id = ?",
                    interrupted.toString(), id.toString())).isOne();
            assertThat(fixture.jdbc().update("UPDATE download_packet_items SET status = 'running' "
                    + "WHERE packet_id = ? AND work_id = 'interrupted' AND pending_json IS NULL", id.toString())).isOne();

            service.start();
            assertThat(service.get(id).state()).isEqualTo(ManualBatchService.State.QUEUED);
            assertThat(service.get(id).runIdentity()).isEqualTo(first.runIdentity());
            assertThat(service.get(id).pending()).isOne();
            service.queuePaused(false);
            awaitCompleted(service, id);
            assertThat(service.get(id).run()).isEqualTo(2);
            assertThat(service.get(id).runIdentity()).isNotEqualTo(first.runIdentity());
            assertThat(calls).containsExactly("interrupted", "done", "interrupted");
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(ScheduledPendingReplayPolicy.class)
    void discoversBothSelectedWorksWhenTheyOriginatedFromDifferentLedgerStates(ScheduledPendingReplayPolicy policy)
            throws Exception {
        var scans = new AtomicInteger();
        var calls = new CopyOnWriteArrayList<String>();
        var worker = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(invocation -> {
            ScheduledWork item = invocation.getArgument(0);
            calls.add(item.key().id());
            if (calls.size() == 1)
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.retry");
            return ScheduledWorkResult.completed();
        }).when(worker).execute(any(), any());
        var fixture = service(sourceExecutor(1, policy, context -> {
            int run = scans.incrementAndGet();
            for (var row : JsonMapper.shared().readTree(context.task().definitionJson()).path("works")) {
                if (run == 1 && !row.path("id").asString().equals("A")) {
                    context.workSink().drain();
                    throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.next-page");
                }
                context.workSink().submit(work(row.path("id").asString()));
            }
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), worker);
        var service = fixture.service();
        try {
            var id = service.create(request(fixture.token(), "A", "B", "C"), durableCredential(fixture)).id();
            var first = awaitIdle(service);
            assertThat(first.failed()).isOne();
            assertThat(first.pending()).isEqualTo(2);
            service.queuePaused(true);
            service.item(id, work("A").key(), ManualBatchService.ItemAction.RETRY, null);
            service.item(id, work("B").key(), ManualBatchService.ItemAction.RESUME, null);
            assertThat(calls).containsExactly("A");
            service.stop();
            service.start();
            service.queuePaused(false);
            var next = awaitIdle(service);
            assertThat(calls).containsExactly("A", "A", "B");
            assertThat(next.completed()).isEqualTo(2);
            assertThat(next.pending()).isOne();
            assertThat(next.state()).isEqualTo(ManualBatchService.State.PAUSED);
            assertThat(service.items(id, 0, 10).undiscoveredWorks())
                    .containsExactly(new ManualBatchService.UndiscoveredWork(work("C").key(), ScheduleRunQueue.STATUS_PENDING));
        } finally { service.stop(); }
    }

    @Test
    void stalePauseCannotReclaimCancelledUndiscoveredWork() throws Exception {
        var fixture = service(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            service.queuePaused(true);
            var first = service.create(request(fixture.token(), "D", "E"), null).id();
            var key = work("D").key();
            service.item(first, key, ManualBatchService.ItemAction.CANCEL, null);
            var other = service.create(request(fixture.token(), "D"), null).id();
            var match = new ManualBatchService.Match(key, other, false);
            assertThat(service.membership(List.of(key), null)).containsExactly(match);

            http(fixture).perform(post("/api/download/batches/{id}/items/pause", first).contentType("application/json")
                            .content(JsonMapper.shared().writeValueAsBytes(key)))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            assertThat(service.get(first).cancelled()).isOne();
            assertThat(service.get(first).paused()).isZero();
            assertThat(service.membership(List.of(key), null)).containsExactly(match);
            service.item(first, work("E").key(), ManualBatchService.ItemAction.PAUSE, null);
            assertThat(service.items(first, 0, 10).undiscoveredWorks()).containsExactlyInAnyOrder(
                    new ManualBatchService.UndiscoveredWork(key, "cancelled"),
                    new ManualBatchService.UndiscoveredWork(work("E").key(), "held"));
        } finally { service.stop(); }
    }

    @Test
    void lastRunIdentitySurvivesRestartAndChangesOnlyForNewExecution() throws Exception {
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("first"));
            context.workSink().submit(work("second"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.retry");
        }));
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var id = service.create(request(fixture.token()), durableCredential(fixture)).id();
            var first = awaitIdle(service);
            assertThat(first.failed()).isEqualTo(2);
            assertThat(first.runIdentity()).isNotBlank();
            service.stop();
            service.start();
            String route = "/api/download/batches/" + id;
            mvc.perform(get(route)).andExpect(jsonPath("$.runIdentity").value(first.runIdentity()))
                    .andExpect(jsonPath("$.run").value(1));
            mvc.perform(post(route + "/items/delete").contentType("application/json")
                            .content(JsonMapper.shared().writeValueAsBytes(work("first").key())))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.run").value(1))
                    .andExpect(jsonPath("$.runIdentity").value(first.runIdentity()));
            mvc.perform(post(route + "/retry")).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("QUEUED"))
                    .andExpect(jsonPath("$.runIdentity").value(first.runIdentity()));
            service.queuePaused(false);
            var second = awaitIdle(service);
            assertThat(second.run()).isEqualTo(2);
            assertThat(second.runIdentity()).isNotBlank().isNotEqualTo(first.runIdentity());
            assertThat(second.failed()).isOne();
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"schedule.pixiv.discovery-network-failed", "pixiv.guard.check-failed",
            "fixture.discovery-unavailable", "fixture.invalid-config"})
    void publishesProviderNeutralDiscoveryRecoveryAndResumesOnlySelectedPacket(String reason) throws Exception {
        boolean recoverable = !"fixture.invalid-config".equals(reason);
        boolean guardFailure = "pixiv.guard.check-failed".equals(reason);
        var available = new java.util.concurrent.atomic.AtomicBoolean(false);
        var fixture = service(sourceExecutor(1, context -> {
            if (!available.get() && !guardFailure) throw new ScheduledExecutionException(recoverable ? ScheduledFailure.Category.RETRYABLE_NETWORK
                    : ScheduledFailure.Category.INVALID_DEFINITION, reason);
            context.workSink().submit(work("found"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> ScheduledWorkResult.completed()), false, false, context -> {
            if (guardFailure && !available.get()
                    && context.point() == top.sywyar.pixivdownload.plugin.api.schedule.guard.ScheduledGuardPoint.RUN_START) {
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, reason);
            }
            return ScheduledGuardDecision.proceed();
        });
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var id = service.create(request(fixture.token()), durableCredential(fixture)).id();
            assertThat(awaitIdle(service).total()).isZero();
            service.stop();
            service.start();
            var other = service.create(new ManualBatchService.Request("Other", SOURCE, fixture.token(), "{}", null),
                    durableCredential(fixture)).id();
            String route = "/api/download/batches/" + id;
            mvc.perform(get(route)).andExpect(jsonPath("$.state").value("FAILED"))
                    .andExpect(jsonPath("$.total").value(0)).andExpect(jsonPath("$.code").value(reason))
                    .andExpect(jsonPath("$.canResume").value(recoverable));
            if (recoverable) {
                available.set(true);
                mvc.perform(post(route + "/resume")).andExpect(status().isOk()).andExpect(jsonPath("$.state").value("QUEUED"));
                assertThat(service.get(id).run()).isOne();
                assertThat(service.get(other).run()).isZero();
                service.stop(other, true);
                service.queuePaused(false);
                awaitCompleted(service, id);
                assertThat(service.get(id).completed()).isOne();
                assertThat(service.get(other).run()).isZero();
            }
        } finally { service.stop(); }
    }

    @Test
    void resumesLaterDiscoveryPageWithoutRedownloadingCompletedOrSkippedWork() throws Exception {
        var available = new java.util.concurrent.atomic.AtomicBoolean();
        var calls = new CopyOnWriteArrayList<String>();
        var worker = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(invocation -> {
            ScheduledWork item = invocation.getArgument(0);
            calls.add(item.key().id());
            return ScheduledWorkResult.completed();
        }).when(worker).execute(any(), any());
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("page-one-done"));
            context.workSink().completeLocally(work("page-one-skipped"), ScheduledWorkResult.alreadyCompleted());
            context.workSink().drain();
            if (!available.get()) throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.page-two");
            context.workSink().submit(work("page-two"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), worker);
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var id = service.create(request(fixture.token()), durableCredential(fixture)).id();
            var failed = awaitIdle(service);
            assertThat(failed.state()).isEqualTo(ManualBatchService.State.FAILED);
            assertThat(failed.canResume()).isTrue();
            assertThat(failed.completed()).isOne();
            assertThat(failed.skipped()).isOne();
            assertThat(failed.failed()).isZero();
            service.queuePaused(true);
            var other = service.create(new ManualBatchService.Request("Waiting packet", SOURCE, fixture.token(), "{}", null),
                    durableCredential(fixture)).id();

            available.set(true);
            mvc.perform(post("/api/download/batches/{id}/resume", id)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("QUEUED"));
            assertThat(service.queue(0, 10, null).paused()).isTrue();
            assertThat(service.get(other).run()).isZero();
            assertThat(calls).containsExactly("page-one-done");
            service.stop(other, true);
            mvc.perform(post("/api/download/batches/queue/start")).andExpect(status().isNoContent());
            awaitCompleted(service, id);
            assertThat(service.get(id).completed()).isEqualTo(2);
            assertThat(service.get(id).skipped()).isOne();
            assertThat(service.get(other).run()).isZero();
            assertThat(calls).containsExactly("page-one-done", "page-two");
        } finally { service.stop(); }
    }

    @Test
    void stalePauseDoesNotReclaimFailedWorkOrChangeRetryAttention() throws Exception {
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("D"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.network");
        }));
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var original = service.create(request(fixture.token(), "D"), durableCredential(fixture)).id();
            assertThat(awaitIdle(service).failed()).isOne();
            service.queuePaused(true);
            var other = service.create(request(fixture.token(), "D", "E", "F"), durableCredential(fixture)).id();
            var key = work("D").key();
            var match = new ManualBatchService.Match(key, other, false);
            assertThat(service.membership(List.of(key), null)).containsExactly(match);
            mvc.perform(post("/api/download/batches/{id}/items/pause", original).contentType("application/json")
                            .content(JsonMapper.shared().writeValueAsBytes(key)))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            assertThat(service.items(original, 0, 10).items()).singleElement().satisfies(item -> {
                assertThat(item.status()).isEqualTo(ScheduleRunQueue.STATUS_FAILED);
                assertThat(item.message()).isEqualTo("fixture.network");
            });
            assertThat(service.queue(0, 10, null).attention().failedWorks()).isOne();
            assertThat(service.membership(List.of(key), null)).containsExactly(match);
            var waiting = work("E").key();
            service.item(other, waiting, ManualBatchService.ItemAction.PAUSE, null);
            service.item(other, waiting, ManualBatchService.ItemAction.PAUSE, null);
            var cancelled = work("F").key();
            service.item(other, cancelled, ManualBatchService.ItemAction.CANCEL, null);
            assertThatThrownBy(() -> service.item(other, cancelled, ManualBatchService.ItemAction.PAUSE, null))
                    .hasMessage("batch.action-changed");
            assertThat(service.get(other).paused()).isOne();
            assertThat(service.get(other).cancelled()).isOne();
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"ALWAYS,cancelled", "REDISCOVERED_ONLY,cancelled",
            "ALWAYS,held", "REDISCOVERED_ONLY,held", "ALWAYS,pending", "REDISCOVERED_ONLY,pending",
            "ALWAYS,cancelled-during-finalization", "REDISCOVERED_ONLY,cancelled-during-finalization"})
    void selectedDiscoveryCompletesWithOnlyCancelledWorksLeft(ScheduledPendingReplayPolicy policy, String otherStatus)
            throws Exception {
        boolean cancelDuringFinalization = "cancelled-during-finalization".equals(otherStatus);
        var finishing = new CountDownLatch(1);
        var release = new CountDownLatch(cancelDuringFinalization ? 1 : 0);
        var discoveries = new AtomicInteger();
        var calls = new CopyOnWriteArrayList<String>();
        var worker = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(invocation -> {
            ScheduledWork item = invocation.getArgument(0);
            calls.add(item.key().id());
            return ScheduledWorkResult.completed();
        }).when(worker).execute(any(), any());
        doAnswer(invocation -> {
            finishing.countDown();
            assertThat(release.await(20, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(worker).finishRun(any());
        var fixture = service(sourceExecutor(1, policy, context -> {
            discoveries.incrementAndGet();
            for (var row : JsonMapper.shared().readTree(context.task().definitionJson()).path("works"))
                context.workSink().submit(work(row.path("id").asString()));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), worker);
        var service = fixture.service();
        try {
            service.queuePaused(true);
            var id = service.create(request(fixture.token(), "A", "B"), durableCredential(fixture)).id();
            var other = work("B").key();
            if ("cancelled".equals(otherStatus)) service.item(id, other, ManualBatchService.ItemAction.CANCEL, null);
            else if ("held".equals(otherStatus)) service.item(id, other, ManualBatchService.ItemAction.PAUSE, null);
            service.item(id, work("A").key(), ManualBatchService.ItemAction.PAUSE, null);
            service.item(id, work("A").key(), ManualBatchService.ItemAction.RESUME, null);
            service.queuePaused(false);
            if (cancelDuringFinalization) {
                assertThat(finishing.await(20, TimeUnit.SECONDS)).isTrue();
                service.item(id, other, ManualBatchService.ItemAction.CANCEL, null);
                release.countDown();
            }
            boolean complete = "cancelled".equals(otherStatus) || cancelDuringFinalization;
            var next = awaitIdle(service);
            assertThat(next.state()).isEqualTo(complete ? ManualBatchService.State.COMPLETED : ManualBatchService.State.PAUSED);
            assertThat(next.canResume()).isEqualTo(!complete);
            assertThat(next.completed()).isOne();
            assertThat(next.cancelled()).isEqualTo(complete ? 1 : 0);
            assertThat(next.pending()).isEqualTo("pending".equals(otherStatus) ? 1 : 0);
            assertThat(next.paused()).isEqualTo("held".equals(otherStatus) ? 1 : 0);
            assertThat(discoveries).hasValue(1);
            assertThat(calls).containsExactly("A");
            var expected = new ManualBatchService.UndiscoveredWork(other, complete ? "cancelled" : otherStatus);
            assertThat(service.items(id, 0, 10).total()).isEqualTo(2);
            assertThat(service.items(id, 0, 10).undiscoveredWorks()).containsExactly(expected);
            if (complete) {
                service.stop();
                service.start();
                assertThat(service.get(id).cancelled()).isOne();
                var cancelled = service.items(id, 0, 10, true, ManualBatchService.WorkCategory.CANCELLED);
                assertThat(cancelled.total()).isOne();
                assertThat(cancelled.undiscoveredWorks()).containsExactly(expected);
                service.item(id, other, ManualBatchService.ItemAction.RESUME, null);
                assertThat(service.get(id).pending()).isOne();
                service.queuePaused(false);
                awaitCompleted(service, id);
                assertThat(calls).containsExactly("A", "B");
            }
        } finally { release.countDown(); service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void savedPathDecisionMakesMixedFailureResumableAfterRestart(boolean retryFailedFirst) throws Exception {
        String reason = "DOWNLOAD_PATH_ACTION_REQUIRED";
        var calls = new CopyOnWriteArrayList<String>();
        var worker = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(invocation -> {
            ScheduledWork item = invocation.getArgument(0);
            ScheduledWorkContext context = invocation.getArgument(1);
            String decision = context.userAction(reason).orElse("ASK");
            calls.add(item.key().id() + ":" + decision);
            if (calls.size() == 1)
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.network");
            if (item.key().id().equals("Y") && decision.equals("ASK"))
                throw new ScheduledExecutionException(ScheduledFailure.Category.USER_ACTION_REQUIRED, reason);
            return ScheduledWorkResult.completed();
        }).when(worker).execute(any(), any());
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("X"));
            context.workSink().submit(work("Y"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), worker);
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var id = service.create(request(fixture.token()), durableCredential(fixture)).id();
            var failed = awaitIdle(service);
            assertThat(failed.failed()).isOne();
            assertThat(failed.paused()).isOne();
            assertThat(failed.pending()).isZero();
            assertThat(failed.canResume()).isFalse();
            assertThat(service.items(id, 0, 10, false, ManualBatchService.WorkCategory.PAUSED).items())
                    .singleElement().satisfies(row -> assertThat(row.message()).isEqualTo(reason));
            String route = "/api/download/batches/" + id;
            var decision = new ManualBatchService.Resolve(failed.run(), WORK, "Y", reason, "DEFAULT_NAME", false);
            mvc.perform(post(route + "/resolve").contentType("application/json")
                            .content(JsonMapper.shared().writeValueAsBytes(decision)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.canResume").value(true))
                    .andExpect(jsonPath("$.paused").value(1)).andExpect(jsonPath("$.pending").value(0));
            assertThat(calls).containsExactly("X:ASK", "Y:ASK");
            service.stop();
            service.start();
            mvc.perform(get(route)).andExpect(jsonPath("$.canResume").value(true));
            service.queuePaused(false);
            if (retryFailedFirst) {
                mvc.perform(post(route + "/retry")).andExpect(status().isOk());
                assertThat(awaitIdle(service).paused()).isOne();
                assertThat(calls).containsExactly("X:ASK", "Y:ASK", "X:ASK");
            }
            mvc.perform(post(route + "/resume")).andExpect(status().isOk());
            awaitCompleted(service, id);
            assertThat(calls).containsExactly("X:ASK", "Y:ASK", "X:ASK", "Y:DEFAULT_NAME");
        } finally { service.stop(); }
    }

    @Test
    void defaultItemPageReportsActiveWorkOffPageWithoutMovingIt() throws Exception {
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var fixture = service(sourceExecutor(1, context -> {
            for (int i = 1; i <= 51; i++) context.workSink().submit(work(Integer.toString(i)));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            if (calls.incrementAndGet() == 51) {
                running.countDown();
                try { assertThat(release.await(30, TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException interrupted) { throw ScheduledExecutionException.cancelled(); }
            }
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var id = service.create(request(fixture.token()), durableCredential(fixture)).id();
            assertThat(running.await(30, TimeUnit.SECONDS)).isTrue();
            String route = "/api/download/batches/" + id + "/items";
            mvc.perform(get(route).param("limit", "50")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(51)).andExpect(jsonPath("$.items.length()").value(50))
                    .andExpect(jsonPath("$.items[0].key.id").value("1")).andExpect(jsonPath("$.items[49].key.id").value("50"))
                    .andExpect(jsonPath("$.offPageActiveWork.key.id").value("51"));
            mvc.perform(get(route).param("limit", "50").param("offset", "50")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].key.id").value("51")).andExpect(jsonPath("$.offPageActiveWork").doesNotExist());
            release.countDown();
            awaitCompleted(service, id);
            mvc.perform(get(route).param("limit", "50")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.offPageActiveWork").doesNotExist()).andExpect(jsonPath("$.total").value(51));
        } finally { release.countDown(); service.stop(); }
    }

    @Test
    void deletingLastCandidateWorkReturnsNoContentAndRemovesPacket() throws Exception {
        var fixture = service(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var draft = service.enqueue(request(fixture.token(), "A", "B"), durableCredential(fixture), null,
                    new ManualBatchService.EnqueuePolicy(false, false, null)).packet();
            String route = "/api/download/batches/" + draft.id();
            mvc.perform(post(route + "/items/delete").contentType("application/json")
                            .content(JsonMapper.shared().writeValueAsBytes(work("A").key())))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1)).andExpect(jsonPath("$.pending").value(1))
                    .andExpect(jsonPath("$.candidateRevision").value(draft.candidateRevision() + 1));
            mvc.perform(get(route)).andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                    .andExpect(jsonPath("$.candidateRevision").value(draft.candidateRevision() + 1));
            mvc.perform(post(route + "/items/delete").contentType("application/json")
                            .content(JsonMapper.shared().writeValueAsBytes(work("B").key())))
                    .andExpect(status().isNoContent()).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().string(""));
            mvc.perform(get(route)).andExpect(status().isNotFound());
            mvc.perform(get("/api/download/batches")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.candidates.length()").value(0));
        } finally { service.stop(); }
    }

    @Test
    void duplicatePacketReusesDownloadButRunsAndReportsItsOwnFinalizer() throws Exception {
        var runs = new AtomicInteger();
        var attempts = new AtomicInteger();
        var worker = spy(workExecutor(context -> {
            attempts.incrementAndGet();
            return new ScheduledWorkResult(ScheduledWorkResult.Outcome.COMPLETED, "fixture.saved", java.util.Map.of("series", "42"));
        }));
        doAnswer(invocation -> {
            ScheduledWorkRunContext context = invocation.getArgument(0);
            var key = work("chapter").key();
            var result = context.completedPacketWorks().get(key);
            assertThat(result.attributes()).containsEntry("series", "42");
            if (runs.incrementAndGet() <= 2) {
                context.reportPacketWorkResult(key, "fixture.finalizer-failed");
                throw new ScheduledExecutionException(ScheduledFailure.Category.INTERNAL, "schedule.work.finalizer-failed");
            }
            context.reportPacketWorkResult(key, "fixture.finalizer-done");
            return null;
        }).when(worker).finishRun(any());
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("chapter"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), worker);
        var service = fixture.service();
        try {
            service.queuePaused(true);
            service.settings(new PacketStore.Settings(1, 0));
            var credential = durableCredential(fixture);
            var first = service.create(request(fixture.token()), credential).id();
            var second = service.create(request(fixture.token()), credential).id();
            service.queuePaused(false);
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (service.get(second).state() != ManualBatchService.State.FAILED && System.nanoTime() < deadline) Thread.sleep(5);
            assertThat(service.get(second).state()).isEqualTo(ManualBatchService.State.FAILED);
            assertThat(service.get(first).completed()).isOne();
            assertThat(service.get(second).skipped()).isOne();
            assertThat(service.items(second, 0, 10).items().getFirst().message()).isEqualTo("fixture.finalizer-failed");
            assertThat(runs).hasValue(2);
            assertThat(attempts).hasValue(1);
            service.stop();
            service.start();
            service.queuePaused(false);
            service.resume(second, false);
            awaitCompleted(service, second);
            assertThat(service.get(second).skipped()).isOne();
            assertThat(service.items(second, 0, 10).items().getFirst().message()).isEqualTo("fixture.finalizer-done");
            assertThat(runs).hasValue(3);
            assertThat(attempts).hasValue(1);
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"ALWAYS,cancel", "REDISCOVERED_ONLY,cancel", "ALWAYS,delete", "REDISCOVERED_ONLY,delete",
            "ALWAYS,item-retry", "REDISCOVERED_ONLY,item-retry", "ALWAYS,packet-retry", "REDISCOVERED_ONLY,packet-retry"})
    void explicitPacketSettlesWithoutASecondDiscovery(ScheduledPendingReplayPolicy policy, String action) throws Exception {
        boolean retry = action.endsWith("retry");
        var scans = new AtomicInteger();
        var calls = new AtomicInteger();
        var fixture = service(sourceExecutor(1, policy, context -> {
            if (scans.incrementAndGet() != 1) throw new AssertionError("duplicate discovery");
            context.workSink().submit(work("A"));
            context.workSink().drain();
            if (retry) throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.next-work");
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            if (calls.incrementAndGet() == 1 && retry)
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.retry");
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        try {
            service.queuePaused(true);
            var id = service.create(request(fixture.token(), "A", "B"), durableCredential(fixture)).id();
            if (!retry) service.item(id, work("A").key(), ManualBatchService.ItemAction.RESUME, null);
            service.queuePaused(false);
            var initial = awaitIdle(service);
            assertThat(initial.state()).isEqualTo(retry ? ManualBatchService.State.FAILED : ManualBatchService.State.PAUSED);
            assertThat(initial.pending()).isOne();
            service.item(id, work("B").key(), "delete".equals(action)
                    ? ManualBatchService.ItemAction.DELETE : ManualBatchService.ItemAction.CANCEL, null);
            if (retry) {
                if ("item-retry".equals(action)) service.item(id, work("A").key(), ManualBatchService.ItemAction.RETRY, null);
                else service.resume(id, true);
            }
            awaitCompleted(service, id);
            service.stop();
            service.start();
            var restored = service.get(id);
            assertThat(restored.state()).isEqualTo(ManualBatchService.State.COMPLETED);
            assertThat(restored.canResume()).isFalse();
            assertThat(restored.completed()).isOne();
            assertThat(restored.cancelled()).isEqualTo("delete".equals(action) ? 0 : 1);
            assertThat(service.items(id, 0, 10).total()).isEqualTo("delete".equals(action) ? 1 : 2);
            assertThat(scans).hasValue(1);
            assertThat(calls).hasValue(retry ? 2 : 1);
        } finally { service.stop(); }
    }

    @Test
    void exactRecoveryOfFailedExplicitPacketDoesNotClaimUnselectedWorks() throws Exception {
        var calls = new AtomicInteger();
        var fixture = service(sourceExecutor(1, context -> {
            if (calls.getAndIncrement() == 0)
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.discovery");
            for (var row : JsonMapper.shared().readTree(context.task().definitionJson()).path("works"))
                context.workSink().submit(work(row.path("id").asString()));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            var credential = durableCredential(fixture);
            var first = service.create(request(fixture.token(), "A", "B", "C"), credential).id();
            assertThat(awaitIdle(service).state()).isEqualTo(ManualBatchService.State.FAILED);
            service.queuePaused(true);
            var second = service.create(request(fixture.token(), "C"), credential).id();
            var c = work("C").key();
            var match = new ManualBatchService.Match(c, second, false);
            assertThat(service.membership(List.of(c), null)).containsExactly(match);
            service.item(first, work("B").key(), ManualBatchService.ItemAction.RESUME, null);
            assertThat(service.membership(List.of(c), null)).containsExactly(match);
            service.stop();
            service.start();
            assertThat(service.membership(List.of(c), null)).containsExactly(match);
            service.item(second, c, ManualBatchService.ItemAction.RESUME, null);
            assertThatThrownBy(() -> service.resume(first, false)).hasMessage("batch.work-already-queued");
            assertThat(service.get(second).state()).isEqualTo(ManualBatchService.State.QUEUED);
        } finally { service.stop(); }
    }

    @Test
    void unrediscoveredDecisionReturnsToPathConfirmationAcrossRestart() throws Exception {
        String reason = "DOWNLOAD_PATH_ACTION_REQUIRED";
        var scans = new AtomicInteger();
        var calls = new CopyOnWriteArrayList<String>();
        var worker = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(invocation -> {
            ScheduledWork item = invocation.getArgument(0);
            ScheduledWorkContext context = invocation.getArgument(1);
            String choice = context.userAction(reason).orElse("ASK");
            calls.add(item.key().id() + ":" + choice);
            if (item.key().id().equals("X"))
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.network");
            if (choice.equals("ASK")) throw new ScheduledExecutionException(ScheduledFailure.Category.USER_ACTION_REQUIRED, reason);
            return ScheduledWorkResult.completed();
        }).when(worker).execute(any(), any());
        var fixture = service(sourceExecutor(1, ScheduledPendingReplayPolicy.REDISCOVERED_ONLY, context -> {
            int run = scans.incrementAndGet();
            if (run <= 2) context.workSink().submit(work("X"));
            if (run != 2) context.workSink().submit(work("Y"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), worker);
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var id = service.create(request(fixture.token()), durableCredential(fixture)).id();
            var first = awaitIdle(service);
            service.resolve(id, new ManualBatchService.Resolve(first.run(), WORK, "Y", reason, "DEFAULT_NAME", false));
            service.resume(id, false);
            var second = awaitIdle(service);
            assertThat(calls).containsExactly("X:ASK", "Y:ASK", "X:ASK");
            assertThat(second.canResume()).isFalse();
            service.stop();
            service.start();
            String route = "/api/download/batches/" + id;
            mvc.perform(get(route + "/items").param("category", "paused")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.items[0].message").value(reason));
            var renewed = new ManualBatchService.Resolve(second.run(), WORK, "Y", reason, "TRUNCATE", false);
            mvc.perform(post(route + "/resolve").contentType("application/json").content(JsonMapper.shared().writeValueAsBytes(renewed)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.canResume").value(true));
            service.queuePaused(false);
            service.resume(id, false);
            awaitIdle(service);
            assertThat(calls).containsExactly("X:ASK", "Y:ASK", "X:ASK", "Y:TRUNCATE");
        } finally { service.stop(); }
    }

    @Test
    void queuedReceiptUsesSuppliedCredentialBeforeAutomaticLibraryMatching() throws Exception {
        var source = spy(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()));
        var fixture = service(source, workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            String credential = durableCredential(fixture);
            String submissionId = java.util.UUID.randomUUID().toString();
            var body = JsonMapper.shared().createObjectNode().put("name", "Fixture").put("sourceType", SOURCE)
                    .put("activationToken", fixture.token()).set("definition", JsonMapper.shared().createObjectNode());
            String route = "/api/download/batches/queue/enqueue";
            String header = top.sywyar.pixivdownload.core.web.AcquisitionCredentialResolver.HEADER_NAME;
            var first = mvc.perform(post(route).param("submissionId", submissionId).header(header, credential)
                            .contentType("application/json").content(body.toString()))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            var accepted = JsonMapper.shared().readTree(first);
            String id = accepted.path("packet").path("id").asString();
            assertThat(fixture.jdbc().queryForObject("SELECT state_json FROM download_packets", String.class)).contains("primary")
                    .doesNotContain(credential);
            assertThat(fixture.jdbc().queryForList("SELECT * FROM download_packet_receipts").toString()).doesNotContain(credential);
            when(fixture.library().enabledSelections()).thenReturn(List.of());
            service.stop();
            service.start();
            mvc.perform(post(route).param("submissionId", submissionId).header(header, credential)
                            .contentType("application/json").content(body.toString()))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.packet.id").value(id))
                    .andExpect(jsonPath("$.added").value(accepted.path("added").asInt()));
            mvc.perform(post(route).param("submissionId", submissionId).header(header, "different-fixture-secret")
                            .contentType("application/json").content(body.toString()))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            var denied = new top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity(java.util.UUID.randomUUID(), java.util.Set.of());
            assertThatThrownBy(() -> service.enqueue(request(fixture.token()), credential, denied,
                    new ManualBatchService.EnqueuePolicy(false, false, java.util.UUID.fromString(submissionId))))
                    .isInstanceOf(top.sywyar.pixivdownload.i18n.LocalizedException.class);
            assertThat(service.queue(0, 20, null).candidates()).hasSize(1);
        } finally { service.stop(); }
    }

    @Test
    void enqueueReceiptSurvivesRemovingAnImplicitDefaultCredential() throws Exception {
        var fixture = service(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var mvcContext = http(fixture).getDispatcherServlet().getWebApplicationContext();
        var mappings = mvcContext.getBeanProvider(
                org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping.class);
        var filter = new AcquisitionCredentialsFilter(fixture.library(),
                mock(top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentityResolver.class),
                top.sywyar.pixivdownload.i18n.TestI18nBeans.appMessages(),
                new top.sywyar.pixivdownload.i18n.AppLocaleResolver(top.sywyar.pixivdownload.i18n.LocaleCatalog.defaultCatalog()),
                JsonMapper.shared(), mappings);
        var mvc = http(fixture, filter);
        var identity = new ProgramIdentity(java.util.UUID.randomUUID(),
                java.util.Set.of("core:batches.create", "core:credentials.use", "fixture:batches.execute"));
        var saved = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of("fixture-default"));
        when(fixture.library().defaultSelection()).thenReturn(java.util.Optional.of(
                new top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.Selection("primary", saved)));
        var body = JsonMapper.shared().createObjectNode().put("name", "Fixture").put("sourceType", SOURCE)
                .put("activationToken", fixture.token()).set("definition", JsonMapper.shared().createObjectNode()).toString();
        String route = "/api/download/batches/queue/enqueue";
        String id = java.util.UUID.randomUUID().toString();
        try {
            var first = mvc.perform(post(route).requestAttr(ProgramIdentity.REQUEST_ATTRIBUTE, identity)
                            .param("submissionId", id).contentType("application/json").content(body))
                    .andExpect(status().isOk()).andExpect(header().string(AcquisitionCredentialsFilter.SOURCE_HEADER, "default"))
                    .andReturn().getResponse().getContentAsByteArray();
            String packet = JsonMapper.shared().readTree(first).path("packet").path("id").asString();
            when(fixture.library().defaultSelection()).thenReturn(java.util.Optional.empty());
            mvc.perform(post(route).requestAttr(ProgramIdentity.REQUEST_ATTRIBUTE, identity)
                            .param("submissionId", id).contentType("application/json").content(body))
                    .andExpect(status().isOk()).andExpect(header().string(AcquisitionCredentialsFilter.SOURCE_HEADER, "anonymous"))
                    .andExpect(jsonPath("$.packet.id").value(packet));
            mvc.perform(post(route).requestAttr(ProgramIdentity.REQUEST_ATTRIBUTE, identity)
                            .header(AcquisitionCredentialsFilter.HEADER, AcquisitionCredentialsFilter.ANONYMOUS)
                            .param("submissionId", id).contentType("application/json").content(body))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
        } finally { service.stop(); }
    }

    @Test
    void candidateCredentialEditInvalidatesReplacementSnapshot() throws Exception {
        var fixture = service(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var command = request(fixture.token(), "A");
            var original = service.enqueue(command, null, null, new ManualBatchService.EnqueuePolicy(false, false, null)).packet();
            String snapshot = service.queue(0, 20, null).candidateSnapshot();
            String newSecret = "new-fixture-secret";
            var edited = service.credentials(original.id(), original.run(), newSecret);
            assertThat(edited.candidateRevision()).isEqualTo(original.candidateRevision() + 1);
            String body = JsonMapper.shared().createObjectNode().put("name", "Replacement").put("sourceType", SOURCE)
                    .put("activationToken", fixture.token()).set("definition", JsonMapper.shared().readTree(request(fixture.token(), "B").definitionJson())).toString();
            String route = "/api/download/batches/queue/enqueue";
            mvc.perform(post(route).param("submissionId", java.util.UUID.randomUUID().toString())
                            .param("replaceCandidateSnapshot", snapshot).contentType("application/json").content(body))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("batch.action-changed"));
            assertThat(service.get(original.id())).isEqualTo(edited);
            var saved = fixture.jdbc().queryForObject("SELECT state_json FROM download_packets", String.class);
            assertThat(saved).contains("\"memoryCredential\":true", "\"privateCredential\":true").doesNotContain(newSecret);
            String current = service.queue(0, 20, null).candidateSnapshot();
            assertThat(current).isNotEqualTo(snapshot);
            mvc.perform(post(route).param("submissionId", java.util.UUID.randomUUID().toString())
                            .param("replaceCandidateSnapshot", current).contentType("application/json").content(body))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.packet.name").value("Replacement"));
            assertThatThrownBy(() -> service.get(original.id())).hasMessage("batch.not-found");
        } finally { service.stop(); }
    }

    @Test
    void candidateDeletionValidatesWholeProposedDefinitionBeforeSaving() throws Exception {
        var scans = new AtomicInteger();
        var fixture = service(sourceExecutor(1, context -> {
            scans.incrementAndGet();
            for (var row : JsonMapper.shared().readTree(context.task().definitionJson()).path("works"))
                context.workSink().submit(work(row.path("id").asString()));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> ScheduledWorkResult.completed()), false, false, context -> ScheduledGuardDecision.proceed(), """
                {"type":"object","examples":[{"works":[{"id":"A"},{"id":"B"}]}],
                 "properties":{"works":{"type":"array","minItems":2,"maxItems":3}},
                 "x-packet-items":{"array":"/works","workType":"fixture-work","id":"/id"}}
                """);
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            var policy = new ManualBatchService.EnqueuePolicy(false, false, null);
            assertThatThrownBy(() -> service.enqueue(request(fixture.token(), "B"), null, null, policy))
                    .isInstanceOf(InputFieldException.class);
            var candidate = service.enqueue(request(fixture.token(), "A", "B", "C"), durableCredential(fixture), null, policy).packet();
            String route = "/api/download/batches/" + candidate.id() + "/items/delete";
            var json = JsonMapper.shared();
            mvc.perform(post(route).contentType("application/json").content(json.writeValueAsBytes(work("C").key())))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(2))
                    .andExpect(jsonPath("$.candidateRevision").value(candidate.candidateRevision() + 1));
            service.stop();
            service.start();
            var expected = service.get(candidate.id());
            mvc.perform(post(route).contentType("application/json").content(json.writeValueAsBytes(work("A").key())))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.field").value("/definition/works"))
                    .andExpect(jsonPath("$.reason").value("minItems"));
            assertThat(service.get(candidate.id())).isEqualTo(expected);
            assertThat(service.items(candidate.id(), 0, 10).candidateWorks()).containsExactly(work("A").key(), work("B").key());
            service.submitCandidates(null, List.of(new ManualBatchService.CandidateStamp(candidate.id(), expected.candidateRevision())), false);
            service.queuePaused(false);
            awaitCompleted(service, candidate.id());
            assertThat(service.get(candidate.id()).completed()).isEqualTo(2);
            assertThat(scans).hasValue(1);
        } finally { service.stop(); }
    }

    private void withUnavailablePacketState(Fixture fixture, Runnable assertion) {
        fixture.jdbc().execute("ALTER TABLE download_packets RENAME COLUMN state_json TO fixture_unavailable_state");
        try { assertion.run(); }
        finally { fixture.jdbc().execute("ALTER TABLE download_packets RENAME COLUMN fixture_unavailable_state TO state_json"); }
    }

    @Test
    @DisplayName("停机中断在途作品时保留为等待，重启后继续且不消耗重试次数")
    void shutdownPreservesInterruptedWorkWithoutSpendingItsRetryBudget() throws Exception {
        var entered = new Semaphore(0);
        var release = new Semaphore(0);
        var attempts = new AtomicInteger();
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("one"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            if (attempts.incrementAndGet() <= 5) {
                entered.release();
                try {
                    if (!release.tryAcquire(10, TimeUnit.SECONDS)) throw new AssertionError("release timeout");
                } catch (InterruptedException interrupted) {
                    throw ScheduledExecutionException.cancelled();
                }
                assertThat(context.cancellation().isCancellationRequested()).isTrue();
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.fetch-failed");
            }
            return ScheduledWorkResult.completed();
        }));
        var saved = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of("saved-fixture"));
        when(fixture.library().enabledSelections()).thenReturn(List.of(
                new top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.Selection("primary", saved)));
        when(fixture.library().resolve(List.of("primary"))).thenReturn(saved);
        var service = fixture.service();
        try {
            var id = service.create(request(fixture.token()), "saved-fixture").id();
            for (int i = 0; i < 5; i++) {
                assertThat(entered.tryAcquire(10, TimeUnit.SECONDS)).isTrue();
                if (i == 0) {
                    withUnavailablePacketState(fixture,
                            () -> assertThatThrownBy(() -> service.stop(id, true)).isInstanceOf(RuntimeException.class));
                    assertThat(service.get(id).state()).isEqualTo(ManualBatchService.State.RUNNING);
                }
                var stopping = Thread.ofPlatform().start(service::stop);
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                // 停机线程等待在途作品时才释放锁；此时下载包已标为暂停中并发出取消。
                while (service.get(id).state() != ManualBatchService.State.PAUSING && System.nanoTime() < deadline) Thread.sleep(2);
                release.release();
                stopping.join(TimeUnit.SECONDS.toMillis(10));
                assertThat(stopping.isAlive()).isFalse();
                service.start();
                var stopped = service.get(id);
                assertThat(stopped.state()).isEqualTo(ManualBatchService.State.QUEUED);
                assertThat(stopped.failed()).isZero();
                assertThat(stopped.pending()).isOne();
                service.queuePaused(false);
            }
            awaitCompleted(service, id);
            assertThat(service.get(id).completed()).isOne();
            assertThat(attempts).hasValue(6);
        } finally { release.release(); service.stop(); }
    }

    @Test
    void pauseWhileWaitingForDispatchRemainsHeldUntilExplicitResume() throws Exception {
        var calls = new AtomicInteger();
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("first"));
            context.workSink().submit(work("waiting"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            calls.incrementAndGet();
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        try {
            service.settings(new PacketStore.Settings(1, 60_000));
            var id = service.create(request(fixture.token()), "fixture-secret").id();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (service.items(id, 0, 2).total() < 2 && System.nanoTime() < deadline) Thread.sleep(5);
            var key = work("waiting").key();
            service.item(id, key, ManualBatchService.ItemAction.PAUSE, null);
            assertThat(awaitIdle(service).state()).isEqualTo(ManualBatchService.State.PAUSED);
            assertThat(service.items(id, 0, 2).items()).extracting(ScheduleRunQueue.Item::status)
                    .containsExactly("downloaded", "held");
            assertThat(calls).hasValue(1);
            withUnavailablePacketState(fixture,
                    () -> assertThatThrownBy(() -> service.item(id, key, ManualBatchService.ItemAction.RESUME, null))
                            .isInstanceOf(RuntimeException.class));
            assertThat(service.get(id).state()).isEqualTo(ManualBatchService.State.PAUSED);
            assertThat(service.items(id, 0, 2).items().getLast().status()).isEqualTo("held");
            service.settings(new PacketStore.Settings(1, 0));
            service.item(id, key, ManualBatchService.ItemAction.RESUME, null);
            awaitCompleted(service, id);
            assertThat(calls).hasValue(2);
        } finally { service.stop(); }
    }

    private ManualBatchService.View awaitIdle(ManualBatchService service) throws InterruptedException {
        return awaitIdle(service, Duration.ofSeconds(10));
    }

    private ManualBatchService.View awaitIdle(ManualBatchService service, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            var view = service.current();
            if (!List.of(ManualBatchService.State.RUNNING, ManualBatchService.State.PAUSING, ManualBatchService.State.CANCELLING).contains(view.state())) return view;
            Thread.sleep(5);
        }
        throw new AssertionError("batch did not drain");
    }

    @Test
    void providerShortcutPinsItsSourceAndRequiresTheSameCreateAndWorkGrants() throws Exception {
        var source = spy(sourceExecutor(1, context -> {
            context.workSink().submit(work("from-shortcut"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }));
        var fixture = service(source, workExecutor(context -> ScheduledWorkResult.completed()));
        var batch = fixture.service();
        var key = java.util.UUID.randomUUID();
        var authorized = new top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity(key,
                java.util.Set.of("core:batches.create", "fixture:batches.execute"));
        try {
            for (String grant : authorized.permissions()) {
                var incomplete = new top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity(key, java.util.Set.of(grant));
                assertThatThrownBy(() -> batch.submit("fixture", SOURCE, "test", "{}", null, incomplete))
                        .isInstanceOf(top.sywyar.pixivdownload.i18n.LocalizedException.class);
            }
            for (String sourceType : List.of(SOURCE, "missing-source")) {
                assertThatThrownBy(() -> batch.submit("retired-owner", sourceType, "test", "{}", null, authorized))
                        .isInstanceOfSatisfying(top.sywyar.pixivdownload.i18n.LocalizedException.class, failure -> {
                            assertThat(failure.getStatus().value()).isEqualTo(404);
                            assertThat(failure.getMessageCode()).isEqualTo("batch.not-found");
                        });
            }
            verify(source, never()).prepare(any());
            var id = batch.submit("fixture", SOURCE, "test", "{}", "fixture-secret", authorized);
            assertThat(awaitIdle(batch).state()).isEqualTo(ManualBatchService.State.COMPLETED);
            assertThat(batch.current(authorized).id()).isEqualTo(id);
        } finally { batch.stop(); }
    }

    @Test
    @DisplayName("暂停等待实际作品退出，恢复不重放已完成作品，删除只作用于精确批次")
    void pausesAfterDrainAndResumesWithoutRepeatingCompletedWork() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executions = new AtomicInteger();
        var discoveries = new AtomicInteger();
        var fixture = service(sourceExecutor(1, context -> {
            var expected = discoveries.getAndIncrement() == 0 ? "fixture-secret" : "replacement";
            assertThat(context.credential().copySecret()).containsExactly(expected.toCharArray());
            for (String id : List.of("first", "second", "third")) context.workSink().submit(work(id));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            if (executions.incrementAndGet() == 2) {
                entered.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("release timeout"); }
                catch (InterruptedException failure) { throw ScheduledExecutionException.cancelled(); }
            }
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        try {
            var accepted = service.create(request(fixture.token()), "fixture-secret");
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(service.stop(accepted.id(), true).state()).isEqualTo(ManualBatchService.State.PAUSING);
            assertThatThrownBy(() -> service.delete(accepted.id())).isInstanceOf(IllegalStateException.class);
            release.countDown();
            assertThat(awaitIdle(service).state()).isEqualTo(ManualBatchService.State.PAUSED);
            assertThatThrownBy(() -> service.credentials(accepted.id(), accepted.run() - 1, "replacement"))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(service.credentials(accepted.id(), accepted.run(), "replacement").state()).isEqualTo(ManualBatchService.State.PAUSED);
            service.credentials(accepted.id(), accepted.run(), null);
            service.credentials(accepted.id(), accepted.run(), "replacement");
            service.resume(accepted.id(), false);
            var done = awaitIdle(service);
            assertThat(done.state()).isEqualTo(ManualBatchService.State.COMPLETED);
            assertThat(done.completed()).isEqualTo(3);
            assertThat(executions).hasValue(3);
            assertThat(service.items(done.id(), 1, 1).items()).singleElement()
                    .satisfies(item -> assertThat(item.key().id()).isEqualTo("second"));
            assertThatThrownBy(() -> service.delete(java.util.UUID.randomUUID())).isInstanceOf(java.util.NoSuchElementException.class);
            service.delete(done.id());
            assertThat(service.current()).isNull();
        } finally { release.countDown(); service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void retriesSelectedFailuresAfterRestartWithoutTouchingPathDecisionOrPendingWork(boolean global) throws Exception {
        String reason = "DOWNLOAD_PATH_ACTION_REQUIRED";
        var calls = new CopyOnWriteArrayList<String>();
        var discoveries = new AtomicInteger();
        var executor = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(call -> {
            ScheduledWork work = call.getArgument(0);
            ScheduledWorkContext context = call.getArgument(1);
            String id = work.key().id();
            String action = context.userAction(reason).orElse("ASK");
            calls.add(id + ":" + action);
            if (id.equals("A") && calls.size() == 1)
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.http-503");
            if (id.equals("B") && action.equals("ASK"))
                throw new ScheduledExecutionException(ScheduledFailure.Category.USER_ACTION_REQUIRED, reason);
            return ScheduledWorkResult.completed();
        }).when(executor).execute(any(), any());
        var fixture = service(sourceExecutor(1, context -> {
            discoveries.incrementAndGet();
            for (String id : List.of("A", "B", "C")) context.workSink().submit(work(id));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), executor);
        var service = fixture.service();
        try {
            var id = service.create(request(fixture.token()), durableCredential(fixture)).id();
            var failed = awaitIdle(service);
            assertThat(failed.failed()).isOne();
            assertThat(failed.paused()).isOne();
            assertThat(failed.pending()).isOne();
            service.resolve(id, new ManualBatchService.Resolve(failed.run(), WORK, "B", reason, "DEFAULT_NAME", false));
            service.queuePaused(true);
            if (global) service.retryFailed(null);
            else service.resume(id, true);
            assertThat(service.get(id).state()).isEqualTo(ManualBatchService.State.QUEUED);
            service.stop();
            service.start();
            assertThat(calls).containsExactly("A:ASK", "B:ASK");
            service.queuePaused(false);

            var retried = awaitIdle(service);
            assertThat(retried.completed()).isOne();
            assertThat(retried.failed()).isZero();
            assertThat(retried.paused()).isOne();
            assertThat(retried.pending()).isOne();
            assertThat(service.items(id, 0, 10).items()).extracting(ScheduleRunQueue.Item::status)
                    .containsExactly("downloaded", "paused", "pending");
            assertThat(calls).containsExactly("A:ASK", "B:ASK", "A:ASK");
            assertThat(discoveries).hasValue(1);

            service.resume(id, false);
            awaitCompleted(service, id);
            assertThat(calls).containsExactly("A:ASK", "B:ASK", "A:ASK", "B:DEFAULT_NAME", "C:ASK");
        } finally { service.stop(); }
    }

    @Test
    void globalRetryRejectsConflictingPacketsAsOneOperation() throws Exception {
        var calls = new AtomicInteger();
        var succeeds = new java.util.concurrent.atomic.AtomicBoolean();
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("shared"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            calls.incrementAndGet();
            if (!succeeds.get())
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.http-503");
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        try {
            String credential = durableCredential(fixture);
            var first = service.create(request(fixture.token()), credential).id();
            assertThat(awaitIdle(service).failed()).isOne();
            var second = service.create(request(fixture.token()), credential).id();
            assertThat(awaitIdle(service).failed()).isOne();
            service.queuePaused(true);
            for (int attempt = 0; attempt < 2; attempt++) {
                assertThatThrownBy(() -> service.retryFailed(null)).hasMessage("batch.work-already-queued");
                for (var id : List.of(first, second)) {
                    assertThat(service.get(id).state()).isEqualTo(ManualBatchService.State.FAILED);
                    assertThat(service.items(id, 0, 10).items()).extracting(ScheduleRunQueue.Item::status)
                            .containsExactly("failed");
                }
                service.stop();
                service.start();
            }
            service.queuePaused(false);
            assertThat(calls).hasValue(2);
            succeeds.set(true);
            service.delete(second);
            service.retryFailed(null);
            awaitCompleted(service, first);
            assertThat(calls).hasValue(3);
        } finally { service.stop(); }
    }

    @Test
    void candidateItemsUseTheSameCategoryAsTheHeader() {
        var fixture = service(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            var candidate = service.enqueue(request(fixture.token(), "first", "second"), "fixture-secret", null,
                    new ManualBatchService.EnqueuePolicy(false, false, null)).packet();
            assertThat(candidate.failed()).isZero();
            var failed = service.items(candidate.id(), 10, 1, true, ManualBatchService.WorkCategory.FAILED);
            assertThat(failed.total()).isZero();
            assertThat(failed.offset()).isZero();
            assertThat(failed.candidateWorks()).isEmpty();
            var pending = service.items(candidate.id(), 1, 1, true, ManualBatchService.WorkCategory.PENDING);
            var all = service.items(candidate.id(), 0, 10);
            assertThat(pending.total()).isEqualTo(2);
            assertThat(candidate.pending()).isEqualTo(pending.total());
            assertThat(pending.candidateWorks()).containsExactly(work("second").key());
            assertThat(all.total()).isEqualTo(2);
            assertThat(all.candidateWorks()).containsExactly(work("first").key(), work("second").key());
        } finally { service.stop(); }
    }

    @Test
    void finalizerUsesCompletedRowsAcrossRestartAndPersistsOutcomeWithoutChangingDownloadCount() throws Exception {
        var chapterCompleted = new CountDownLatch(1);
        var finishDiscovery = new CountDownLatch(1);
        var calls = new CopyOnWriteArrayList<String>();
        var scans = new AtomicInteger();
        var finalizations = new AtomicInteger();
        var executor = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(call -> {
            ScheduledWork work = call.getArgument(0);
            calls.add(work.key().id());
            return new ScheduledWorkResult(ScheduledWorkResult.Outcome.COMPLETED, "fixture.downloaded",
                    java.util.Map.of("seriesId", "42"));
        }).when(executor).execute(any(), any());
        doAnswer(call -> {
            ScheduledWorkRunContext context = call.getArgument(0);
            var completed = context.completedPacketWorks();
            assertThat(completed).containsOnlyKeys(work("chapter").key());
            assertThat(completed.get(work("chapter").key()).attributes()).containsEntry("seriesId", "42");
            if (finalizations.incrementAndGet() == 1) {
                context.reportPacketWorkResult(work("chapter").key(), "fixture.merge-failed");
                throw new ScheduledExecutionException(ScheduledFailure.Category.INTERNAL, "schedule.work.finalizer-failed");
            }
            assertThat(completed.get(work("chapter").key()).resultCode()).isEqualTo("fixture.merge-failed");
            context.reportPacketWorkResult(work("chapter").key(), "fixture.merged");
            return null;
        }).when(executor).finishRun(any());
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("chapter"));
            context.workSink().drain();
            if (scans.incrementAndGet() == 1) {
                chapterCompleted.countDown();
                try {
                    assertThat(finishDiscovery.await(10, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw ScheduledExecutionException.cancelled();
                }
                context.cancellation().throwIfCancellationRequested();
            }
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), executor);
        var service = fixture.service();
        try {
            var id = service.create(request(fixture.token()), durableCredential(fixture)).id();
            assertThat(chapterCompleted.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(service.stop(id, true).state()).isEqualTo(ManualBatchService.State.PAUSING);
            finishDiscovery.countDown();
            var paused = awaitIdle(service);
            assertThat(paused.state()).isEqualTo(ManualBatchService.State.PAUSED);
            assertThat(paused.completed()).isOne();
            assertThat(finalizations).hasValue(0);
            service.stop();
            service.start();
            service.resume(id, false);
            service.queuePaused(false);
            var failed = awaitIdle(service);
            assertThat(failed.code()).isEqualTo("schedule.work.finalizer-failed");
            assertThat(failed.completed()).isOne();
            assertThat(failed.failed()).isZero();
            assertThat(service.items(id, 0, 10).items().getFirst().message()).isEqualTo("fixture.merge-failed");
            service.stop();
            service.start();
            var http = http(fixture);
            http.perform(post("/api/download/batches/{id}/resume", id)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.state").value("QUEUED"));
            http.perform(post("/api/download/batches/queue/start")).andExpect(status().isNoContent());
            awaitCompleted(service, id);
            assertThat(calls).containsExactly("chapter");
            assertThat(scans).hasValue(2);
            assertThat(finalizations).hasValue(2);
            assertThat(service.items(id, 0, 10).items()).singleElement().satisfies(item -> {
                assertThat(item.status()).isEqualTo("downloaded");
                assertThat(item.message()).isEqualTo("fixture.merged");
            });
        } finally {
            finishDiscovery.countDown();
            service.stop();
        }
    }

    private static String durableCredential(Fixture fixture) throws java.io.IOException {
        var saved = new top.sywyar.pixivdownload.plugin.api.download.context.AcquisitionCredentials(List.of("saved-fixture"));
        when(fixture.library().enabledSelections()).thenReturn(List.of(
                new top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.Selection("primary", saved)));
        when(fixture.library().resolve(List.of("primary"))).thenReturn(saved);
        return saved.primary();
    }

    @Test
    @DisplayName("重试只处理失败项，不重新扫描来源或重复成功作品")
    void retriesOnlyFailedWork() throws Exception {
        var discoveries = new AtomicInteger();
        var executions = new AtomicInteger();
        var fixture = service(sourceExecutor(1, context -> {
            discoveries.incrementAndGet();
            context.workSink().submit(work("good"));
            context.workSink().submit(work("bad"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            if (executions.incrementAndGet() == 2) throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.retry");
            return ScheduledWorkResult.completed();
        }));
        var service = fixture.service();
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ManualBatchService.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            var accepted = service.create(request(fixture.token()), "fixture-secret");
            var failed = awaitIdle(service);
            assertThat(failed.state()).isEqualTo(ManualBatchService.State.FAILED);
            assertThat(failed.failed()).isEqualTo(1);
            assertThat(service.queue(0, 10, null).attention()).isEqualTo(new ManualBatchService.Attention(1, 1, 0, 0, 0, false));
            service.resume(accepted.id(), true);
            var done = awaitIdle(service);
            assertThat(done.state()).isEqualTo(ManualBatchService.State.COMPLETED);
            assertThat(done.completed()).isEqualTo(2);
            assertThat(service.queue(0, 10, null).attention()).isEqualTo(new ManualBatchService.Attention(0, 0, 0, 0, 0, false));
            assertThat(executions).hasValue(3);
            assertThat(discoveries).hasValue(1);
            var results = events.list.stream().filter(event -> event.getFormattedMessage().startsWith("Manual batch finished packetId=" + accepted.id())).toList();
            assertThat(results).hasSize(2);
            assertThat(results.get(0).getLevel()).isEqualTo(ch.qos.logback.classic.Level.WARN);
            assertThat(results.get(0).getFormattedMessage()).contains("run=1 ", "state=FAILED", "failed=1");
            assertThat(results.get(1).getLevel()).isEqualTo(ch.qos.logback.classic.Level.INFO);
            assertThat(results.get(1).getFormattedMessage()).contains("run=2 ", "state=COMPLETED", "failed=0");
            assertThat(results).allSatisfy(event -> assertThat(event.getFormattedMessage())
                    .contains("submissionGroup=" + accepted.submissionGroup()).doesNotContain("fixture-secret"));
        } finally {
            logger.detachAppender(events);
            service.stop();
        }
    }

    @Test
    @DisplayName("过期来源令牌保留挂起批次且不调用来源，宿主停止后拒绝新提交")
    void stalePublicationFailsClosed() throws Exception {
        var source = spy(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()));
        var fixture = service(source, workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            service.create(request("retired"), "fixture-secret");
            var view = awaitIdle(service);
            assertThat(view.state()).isEqualTo(ManualBatchService.State.SUSPENDED);
            assertThat(view.code()).isEqualTo("schedule.error.source-publication-changed");
            verify(source, never()).prepare(any());
            verify(source, never()).plan(any());
            verify(source, never()).discover(any());
        } finally { service.stop(); }
        assertThatThrownBy(() -> service.create(request(fixture.token()), null)).isInstanceOf(IllegalStateException.class);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"completed", "remaining", "source", "finalizer"})
    void removingTheLastFailedWorkUpdatesOnlyTheWorkFailureState(String mode) throws Exception {
        var executor = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(call -> {
            ScheduledWork item = call.getArgument(0);
            if ("failed".equals(item.key().id()))
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.download-failed");
            return ScheduledWorkResult.completed();
        }).when(executor).execute(any(), any());
        if ("finalizer".equals(mode)) {
            doThrow(new ScheduledExecutionException(ScheduledFailure.Category.INTERNAL, "schedule.work.finalizer-failed"))
                    .when(executor).finishRun(any());
        }
        String sourceFailure = "fixture.source-failed";
        var fixture = service(sourceExecutor(1, context -> {
            for (var row : JsonMapper.shared().readTree(context.task().definitionJson()).path("works")) {
                context.workSink().submit(work(row.path("id").asString()));
            }
            context.workSink().drain();
            if ("source".equals(mode)) throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, sourceFailure);
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), executor);
        var service = fixture.service();
        try {
            boolean remaining = "remaining".equals(mode);
            String[] works = remaining ? new String[] {"completed", "failed", "held"} : new String[] {"completed", "failed"};
            service.queuePaused(true);
            var id = service.create(request(fixture.token(), works), durableCredential(fixture)).id();
            if (remaining) service.item(id, work("held").key(), ManualBatchService.ItemAction.PAUSE, null);
            service.queuePaused(false);
            var before = awaitIdle(service);
            var failedKey = work("failed").key();
            String expectedFailure = switch (mode) {
                case "source" -> sourceFailure;
                case "finalizer" -> "schedule.work.finalizer-failed";
                default -> "batch.work-failed";
            };
            assertThat(before.state()).isEqualTo(ManualBatchService.State.FAILED);
            assertThat(before.code()).isEqualTo(expectedFailure);
            assertThat(before.failed()).isOne();
            assertThat(before.completed()).isOne();
            String pending = "SELECT pending_json FROM download_packet_items WHERE packet_id = ? AND work_id = ?";
            assertThat(fixture.jdbc().queryForObject(pending, String.class, id.toString(), failedKey.id())).isNotNull();
            if ("completed".equals(mode)) {
                withUnavailablePacketState(fixture, () -> assertThatThrownBy(() ->
                        service.item(id, failedKey, ManualBatchService.ItemAction.DELETE, null))
                        .isInstanceOf(org.springframework.dao.DataAccessException.class));
                assertThat(service.get(id)).isEqualTo(before);
                assertThat(service.items(id, 0, 10, false, ManualBatchService.WorkCategory.FAILED).items()).hasSize(1);
                assertThat(fixture.jdbc().queryForObject(pending, String.class, id.toString(), failedKey.id())).isNotNull();
            }
            var after = service.item(id, failedKey, ManualBatchService.ItemAction.DELETE, null).orElseThrow();
            var expectedState = switch (mode) {
                case "completed" -> ManualBatchService.State.COMPLETED;
                case "remaining" -> ManualBatchService.State.PAUSED;
                default -> ManualBatchService.State.FAILED;
            };
            String expectedCode = switch (mode) {
                case "completed" -> null;
                case "remaining" -> "batch.discovery-incomplete";
                default -> expectedFailure;
            };
            assertThat(after.state()).isEqualTo(expectedState);
            assertThat(after.code()).isEqualTo(expectedCode);
            assertThat(after.total()).isEqualTo(remaining ? 2 : 1);
            assertThat(after.failed()).isZero();
            assertThat(after.completed()).isOne();
            assertThat(after.canResume()).isEqualTo(expectedState != ManualBatchService.State.COMPLETED);
            assertThat(fixture.jdbc().queryForObject(pending, String.class, id.toString(), failedKey.id())).isNull();
            service.stop();
            service.start();
            assertThat(service.get(id)).isEqualTo(after);
        } finally { service.stop(); }
    }

    @Test
    void resumeRediscoversAFirstRequestThatFailedBeforeAnyRowsWereWritten() throws Exception {
        var attempts = new AtomicInteger();
        var fixture = service(sourceExecutor(1, context -> {
            if (attempts.getAndIncrement() == 0)
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "schedule.pixiv.discovery-network-failed");
            context.workSink().submit(work("from-first-page"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            var id = service.create(request(fixture.token()), "fixture-secret").id();
            var failed = awaitIdle(service);
            assertThat(failed.state()).isEqualTo(ManualBatchService.State.FAILED);
            assertThat(failed.code()).isEqualTo("schedule.pixiv.discovery-network-failed");
            assertThat(failed.failed()).isZero();
            assertThat(failed.pending()).isZero();
            var http = http(fixture);
            http.perform(post("/api/download/batches/{id}/resume", id)).andExpect(status().isOk());
            awaitCompleted(service, id);
            assertThat(service.get(id).completed()).isOne();
            assertThat(attempts).hasValue(2);
        } finally { service.stop(); }
    }

    @Test
    void finalizerCanCatchInvalidResultCodesAndReportAValidOutcome() throws Exception {
        var executor = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        var rejected = new AtomicInteger();
        doAnswer(call -> {
            ScheduledWorkRunContext context = call.getArgument(0);
            var key = work("one").key();
            for (String code : java.util.Arrays.asList(null, "", "with spaces", "a".repeat(129))) {
                try {
                    context.reportPacketWorkResult(key, code);
                    throw new AssertionError("Invalid finalizer code accepted");
                } catch (ScheduledExecutionException invalid) {
                    assertThat(invalid.code()).isEqualTo("schedule.work.invalid-result");
                    assertThat(invalid.category()).isEqualTo(ScheduledFailure.Category.PAYLOAD_UNSUPPORTED);
                    rejected.incrementAndGet();
                }
            }
            context.reportPacketWorkResult(key, "fixture.finalized");
            return null;
        }).when(executor).finishRun(any());
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("one"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), executor);
        var service = fixture.service();
        try {
            var id = service.create(request(fixture.token()), "fixture-secret").id();
            awaitCompleted(service, id);
            assertThat(rejected).hasValue(4);
            assertThat(service.get(id).completed()).isOne();
            assertThat(service.items(id, 0, 1).items().getFirst().message()).isEqualTo("fixture.finalized");
        } finally { service.stop(); }
    }

    @Test
    void autoRetriesOnlyTransientWorkOnceAfterOtherWorksDrain() throws Exception {
        var calls = new CopyOnWriteArrayList<String>();
        var executor = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        var repeatAttempts = new AtomicInteger();
        doAnswer(call -> {
            String id = call.<ScheduledWork>getArgument(0).key().id();
            calls.add(id);
            if (id.equals("temporary") || id.equals("recovers") && repeatAttempts.getAndIncrement() == 0)
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.transient", 25);
            if (id.equals("unknown"))
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.unknown");
            if (id.equals("long-cooldown"))
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.cooldown", 90_000);
            return ScheduledWorkResult.completed();
        }).when(executor).execute(any(), any());
        var fixture = service(sourceExecutor(1, context -> {
            for (String id : List.of("recovers", "temporary", "unknown", "long-cooldown", "good")) {
                context.workSink().submit(work(id));
                context.workSink().drain();
            }
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), executor);
        var service = fixture.service();
        try {
            service.create(request(fixture.token()), "fixture-secret");
            var done = awaitIdle(service);
            assertThat(done.run()).isEqualTo(1);
            assertThat(done.completed()).isEqualTo(2);
            assertThat(done.failed()).isEqualTo(3);
            assertThat(calls).containsExactly("recovers", "temporary", "unknown", "long-cooldown", "good", "recovers", "temporary");
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void stoppingDuringNetworkBackoffPreventsAutomaticReplay(boolean pause) throws Exception {
        var calls = new AtomicInteger();
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("waiting"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            calls.incrementAndGet();
            throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.transient", 5_000);
        }));
        var service = fixture.service();
        try {
            var id = service.create(request(fixture.token()), "fixture-secret").id();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                    assertThat(service.items(id, 0, 1).items()).singleElement().satisfies(item -> {
                        assertThat(item.status()).isEqualTo("pending");
                        assertThat(item.message()).isEqualTo("fixture.transient");
                    }));
            service.stop(id, pause);
            var done = awaitIdle(service);
            assertThat(done.state()).isEqualTo(pause ? ManualBatchService.State.PAUSED : ManualBatchService.State.CANCELLED);
            assertThat(done.pending()).isEqualTo(pause ? 1 : 0);
            assertThat(calls).hasValue(1);
        } finally { service.stop(); }
    }

    @Test
    void retryAfterFirstPageHttpFailureKeepsTheSecondPageResult() throws Exception {
        var pages = new CopyOnWriteArrayList<Integer>();
        var calls = new CopyOnWriteArrayList<String>();
        var executor = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(call -> {
            String id = call.<ScheduledWork>getArgument(0).key().id();
            calls.add(id);
            if (id.equals("1") && calls.size() == 1)
                throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.http-503");
            return ScheduledWorkResult.completed();
        }).when(executor).execute(any(), any());
        var fixture = service(sourceExecutor(1, context -> {
            pages.add(1);
            context.workSink().submit(work("1"));
            context.workSink().drain();
            assertThat(context.isPending(work("1").key())).isTrue();
            pages.add(2);
            context.workSink().submit(work("2"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), executor);
        var service = fixture.service();
        var http = http(fixture);
        try {
            var id = service.create(request(fixture.token()), "fixture-secret").id();
            var failed = awaitIdle(service);
            assertThat(failed.failed()).isOne();
            assertThat(failed.completed()).isOne();
            http.perform(post("/api/download/batches/" + id + "/retry")).andExpect(status().isOk());
            awaitCompleted(service, id);
            assertThat(service.get(id).completed()).isEqualTo(2);
            assertThat(pages).containsExactly(1, 2);
            assertThat(calls).containsExactly("1", "2", "1");
        } finally { service.stop(); }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"download.selection.layout-changed", "download.selection.library-registered",
            "download.rebuild.target-exists", "download.rebuild.output-in-use", "pixiv.illust.download-failed"})
    void outputConflictsAndNetworkFailuresSurviveRestartInTheirPacketRow(String code) throws Exception {
        boolean network = code.equals("pixiv.illust.download-failed");
        var fixture = service(sourceExecutor(1, context -> {
            context.workSink().submit(work("partial"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), workExecutor(context -> {
            throw new ScheduledExecutionException(network ? ScheduledFailure.Category.RETRYABLE_NETWORK
                    : ScheduledFailure.Category.OUTPUT_CONFLICT, code);
        }));
        var service = fixture.service();
        try {
            var id = service.create(request(fixture.token()), durableCredential(fixture)).id();
            assertThat(awaitIdle(service).failed()).isOne();
            String pending = fixture.jdbc().queryForObject("SELECT pending_json FROM download_packet_items WHERE packet_id = ?",
                    String.class, id.toString());
            if (network) assertThat(pending).contains(code);
            else assertThat(pending).isNull();
            service.stop();
            service.start();
            http(fixture).perform(get("/api/download/batches/" + id + "/items").param("category", "failed"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.total").value(1))
                    .andExpect(jsonPath("$.items[0].status").value("failed"))
                    .andExpect(jsonPath("$.items[0].message").value(code));
        } finally { service.stop(); }
    }

    @Test
    void retryAfterIncompleteRescanLeavesNextPageResumable() throws Exception {
        var scans = new AtomicInteger();
        var calls = new CopyOnWriteArrayList<String>();
        var worker = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        doAnswer(invocation -> {
            ScheduledWork work = invocation.getArgument(0);
            String key = work.key().id();
            boolean first = !calls.contains(key);
            calls.add(key);
            if (first && !key.equals("C")) throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.retry");
            return ScheduledWorkResult.completed();
        }).when(worker).execute(any(), any());
        var fixture = service(sourceExecutor(1, context -> {
            int scan = scans.incrementAndGet();
            var sink = context.workSink();
            sink.submit(work("A"));
            if (scan >= 2) sink.submit(work("B"));
            sink.drain();
            if (scan == 2) throw new ScheduledExecutionException(ScheduledFailure.Category.RETRYABLE_NETWORK, "fixture.next-page");
            if (scan == 3) sink.submit(work("C"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }), worker);
        var service = fixture.service();
        var mvc = http(fixture);
        try {
            String route = "/api/download/batches/" + service.create(request(fixture.token()), "fixture-secret").id();
            assertThat(awaitIdle(service).failed()).isOne();
            mvc.perform(post(route + "/resume")).andExpect(status().isOk());
            assertThat(awaitIdle(service).code()).isEqualTo("fixture.next-page");
            mvc.perform(post(route + "/retry")).andExpect(status().isOk());
            awaitIdle(service);
            mvc.perform(get(route)).andExpect(jsonPath("$.state").value("PAUSED"))
                    .andExpect(jsonPath("$.code").value("batch.discovery-incomplete"))
                    .andExpect(jsonPath("$.completed").value(2)).andExpect(jsonPath("$.failed").value(0));
            assertThat(scans).hasValue(2);
            assertThat(calls).containsExactly("A", "A", "B", "B");
            mvc.perform(post(route + "/resume")).andExpect(status().isOk());
            awaitIdle(service);
            mvc.perform(get(route)).andExpect(jsonPath("$.state").value("COMPLETED"))
                    .andExpect(jsonPath("$.total").value(3)).andExpect(jsonPath("$.completed").value(3));
            assertThat(scans).hasValue(3);
            assertThat(calls).containsExactly("A", "A", "B", "B", "C");
        } finally { service.stop(); }
    }

    @Test @DisplayName("批次来源未授权时不调用插件，完整计划拒绝未授权作品且不探活凭据")
    void programChecksSourceAndEveryWorkOwnerBeforeCredentials() throws Exception {
        var source = spy(sourceExecutor(1, context -> {
            context.workSink().submit(work("program-work"));
            return ScheduledDiscoveryResult.withoutCheckpoint();
        }));
        var worker = spy(workExecutor(context -> ScheduledWorkResult.completed()));
        var fixture = service(source, worker, true);
        var id = java.util.UUID.randomUUID();
        var denied = new top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity(id, java.util.Set.of());
        var sourceOnly = new top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity(id, java.util.Set.of("core:batches.create", "fixture:batches.execute"));
        try {
            assertThatThrownBy(() -> fixture.service().create(request(fixture.token()), "fixture-secret", denied))
                    .isInstanceOf(top.sywyar.pixivdownload.i18n.LocalizedException.class);
            assertThat(fixture.service().current()).isNull();
            verify(source, never()).prepare(any());
            var accepted = fixture.service().create(request(fixture.token()), "fixture-secret", sourceOnly);
            var failed = awaitIdle(fixture.service());
            assertThat(failed.code()).isEqualTo("auth.program.forbidden");
            assertThat(failed.programPermission()).isEqualTo("other-work:batches.execute");
            assertThat(fixture.probes()).hasValue(0);
            verify(source, never()).discover(any());
            verify(worker, never()).execute(any(), any());
            var other = new top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity(java.util.UUID.randomUUID(), sourceOnly.permissions());
            assertThat(fixture.service().current(other)).isNull();
            assertThatThrownBy(() -> fixture.service().authorize(accepted.id(), other)).isInstanceOf(java.util.NoSuchElementException.class);
            var allowed = new top.sywyar.pixivdownload.plugin.api.web.ProgramIdentity(id,
                    java.util.Set.of("core:batches.create", "fixture:batches.execute", "other-work:batches.execute"));
            fixture.service().resume(accepted.id(), false, allowed);
            var completed = awaitIdle(fixture.service());
            assertThat(completed.state()).isEqualTo(ManualBatchService.State.COMPLETED);
            assertThat(completed.programPermission()).isNull();
            assertThat(fixture.probes().get()).isPositive();
            verify(worker).execute(any(), any());
        } finally { fixture.service().stop(); }
    }
}
