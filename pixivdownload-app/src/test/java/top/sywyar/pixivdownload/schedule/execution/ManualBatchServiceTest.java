package top.sywyar.pixivdownload.schedule.execution;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.SyncTaskExecutor;
import top.sywyar.pixivdownload.core.work.service.DownloadPathAction;
import top.sywyar.pixivdownload.core.work.service.DownloadPathPlan;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;
import top.sywyar.pixivdownload.config.OutboundProxySettings;
import top.sywyar.pixivdownload.core.schedule.ScheduledTaskStore;
import top.sywyar.pixivdownload.core.schedule.capability.ScheduleCapabilityPublication;
import top.sywyar.pixivdownload.core.schedule.capability.ScheduleCapabilityRegistry;
import top.sywyar.pixivdownload.core.schedule.capability.ScheduleCapabilityRegistryTestAccess;
import top.sywyar.pixivdownload.core.schedule.capability.ScheduleOwnerBundle;
import top.sywyar.pixivdownload.plugin.api.schedule.capability.ScheduleCapabilityOwner;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialBindResult;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialContext;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialPolicy;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialProbeResult;
import top.sywyar.pixivdownload.plugin.api.schedule.guard.ScheduledGuardResult;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledFailure;
import top.sywyar.pixivdownload.plugin.api.schedule.guard.ScheduledGuardDecision;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("独立手动批次的真实引擎与生命周期")
class ManualBatchServiceTest extends ScheduleExecutionEngineTestSupport {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory;
    javax.sql.DataSource dataSource() {
        return new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:sqlite:" + directory.resolve("queue.db") + "?foreign_keys=on");
    }

    private record Fixture(ManualBatchService service, String token, AtomicInteger probes, ScheduledCredentialPolicy policy,
                           ScheduleCapabilityRegistry registry, ScheduleCapabilityPublication workPublication,
                           top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary library,
                           org.springframework.jdbc.core.JdbcTemplate jdbc) {}

    private Fixture service(ScheduledSourceExecutor source, ScheduledWorkExecutor work) {
        return service(source, work, false);
    }

    private Fixture service(ScheduledSourceExecutor source, ScheduledWorkExecutor work, boolean separateWorkOwner) {
        return service(source, work, separateWorkOwner, false, context -> ScheduledGuardDecision.proceed());
    }

    private Fixture service(ScheduledSourceExecutor source, ScheduledWorkExecutor work, boolean separateWorkOwner,
                            boolean fixed, Guard guardDecision) {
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
                descriptor.credentialPolicyIds(), descriptor.guardIds(), descriptor.frontend(), """
                {"type":"object","examples":[{}],"properties":{"works":{"type":"array","maxItems":3}},
                 "x-packet-items":{"array":"/works","workType":"fixture-work","id":"/id"}}
                """);
        var sourcePublication = ScheduleCapabilityRegistryTestAccess.publish(registry, ScheduleOwnerBundle.prepare(
                bundle.owner(), List.of(explicit), bundle.sourceExecutors(), separateWorkOwner ? List.of() : List.of(work),
                bundle.credentialPolicies(), bundle.guards()));
        var workPublication = separateWorkOwner ? publishWork(registry, 1, work) : sourcePublication;
        var json = JsonMapper.builder().build();
        var ds = dataSource();
        var registrySchema = top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry.forBuiltInPlugins();
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
        top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.initializer(jdbc, registrySchema.contributions(),
                registrySchema.mergedSchema(), top.sywyar.pixivdownload.i18n.TestI18nBeans.appMessages(), event -> {}).initialize();
        var store = new top.sywyar.pixivdownload.schedule.batch.PacketStore(
                top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.main(ds), json);
        var keys = mock(top.sywyar.pixivdownload.setup.ProgramKeyService.class, call ->
                call.getMethod().getName().equals("backgroundIdentity") ? call.getArgument(0) : RETURNS_DEFAULTS.answer(call));
        var library = mock(top.sywyar.pixivdownload.config.credential.AcquisitionCredentialLibrary.class);
        var service = new ManualBatchService(registry, mock(ScheduledTaskStore.class), new ScheduleRunState(),
                mock(TransactionTemplate.class), new ScheduleConfig(), new ScheduleWorkPersistenceCodec(json),
                new ScheduleNetworkRouteResolver(mock(OutboundProxySettings.class)), new SyncTaskExecutor(),
                new ScheduleWorkConcurrencyLimiter(), store, library, keys, json, () -> true);
        service.start();
        service.queuePaused(false);
        return new Fixture(service, activationToken(registry), probes, policy, registry, workPublication, library, jdbc);
    }

    private void blockPacketDeletion(Fixture fixture, java.util.UUID packet) {
        fixture.jdbc().execute("CREATE TABLE fixture_packet_reference (packet_id TEXT NOT NULL REFERENCES download_packets(packet_id))");
        fixture.jdbc().update("INSERT INTO fixture_packet_reference (packet_id) VALUES (?)", packet.toString());
    }

    @Test
    void explicitAdmissionUsesWorkIdentityAndHonoursCancellationBeforeDiscovery() throws Exception {
        var previous = new org.springframework.jdbc.core.JdbcTemplate(dataSource());
        var schema = top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry.forBuiltInPlugins();
        top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.initializer(previous, schema.contributions(),
                schema.mergedSchema(), top.sywyar.pixivdownload.i18n.TestI18nBeans.appMessages(), event -> {}).initialize();
        previous.execute("ALTER TABLE download_packet_selection DROP COLUMN initial_status");
        previous.update("INSERT INTO download_packet_selection VALUES (?,?,?,?)",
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
        } finally { release.countDown(); service.stop(); }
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
            service.delete(result.packet().id());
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
    void aRetriedSubmissionKeepsItsReceiptAndAnUnsubmittedCandidateSurvivesRestart() {
        var fixture = service(sourceExecutor(1, context -> ScheduledDiscoveryResult.withoutCheckpoint()),
                workExecutor(context -> ScheduledWorkResult.completed()));
        var service = fixture.service();
        try {
            var policy = new ManualBatchService.EnqueuePolicy(false, false, java.util.UUID.randomUUID());
            var command = request(fixture.token());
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
            assertThatThrownBy(() -> service.membership(java.util.Collections.nCopies(201,
                    new top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey("test", "1")), null))
                    .isInstanceOf(top.sywyar.pixivdownload.plugin.api.contract.InputFieldException.class);
            var changed = new ManualBatchService.CandidateStamp(original.packet().id(), original.packet().candidateRevision() + 1);
            assertThatThrownBy(() -> service.submitCandidates(null, List.of(changed))).hasMessage("batch.action-changed");
            assertThat(service.queue(0, 20, null).candidates()).hasSize(1);
            blockPacketDeletion(fixture, original.packet().id());
            assertThatThrownBy(() -> service.clearCandidates(null)).isInstanceOf(RuntimeException.class);
            assertThat(service.queue(0, 20, null).candidates()).extracting(ManualBatchService.View::id)
                    .containsExactly(original.packet().id());
            assertThat(fixture.jdbc().queryForObject("SELECT COUNT(*) FROM download_packet_receipts", Long.class)).isEqualTo(1);
            fixture.jdbc().execute("DROP TABLE fixture_packet_reference");
            assertThat(service.clearCandidates(null)).isEqualTo(1);
            assertThat(service.clearCandidates(null)).isZero();
            assertThat(service.queue(0, 20, null).candidates()).isEmpty();
            assertThat(fixture.jdbc().queryForObject("SELECT COUNT(*) FROM download_packet_receipts", Long.class)).isZero();
        } finally { service.stop(); }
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
            assertThat(service.clearSubmitted(key)).isOne();
            assertThat(service.clearSubmitted(key)).isZero();
            var last = service.queue(20, 20, null).packets().getFirst().id();
            blockPacketDeletion(fixture, last);
            assertThatThrownBy(() -> service.clearSubmitted(null)).isInstanceOf(RuntimeException.class);
            assertThat(service.queue(0, 20, null).total()).isEqualTo(21);
            assertThat(fixture.jdbc().queryForObject("SELECT COUNT(*) FROM download_packets", Integer.class)).isEqualTo(22);
            fixture.jdbc().execute("DROP TABLE fixture_packet_reference");
            service.create(command, null, key);
            assertThat(service.clearSubmitted(null)).isEqualTo(22);
            var cleared = service.queue(0, 20, null);
            assertThat(cleared.paused()).isTrue();
            assertThat(cleared.waiting()).isZero();
            assertThat(service.clearSubmitted(null)).isZero();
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
            service.settings(new top.sywyar.pixivdownload.schedule.batch.PacketStore.Settings(2, 0));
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
            assertThatThrownBy(() -> service.clearSubmitted(null)).hasMessage("batch.clear-active");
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
            mvc.perform(post(path + "pause").contentType("application/json").content(body.apply("two"))).andExpect(status().isOk());
            mvc.perform(post(path + "cancel").contentType("application/json").content(body.apply("three"))).andExpect(status().isOk());
            mvc.perform(post(path + "delete").contentType("application/json").content(body.apply("three"))).andExpect(status().isOk());
            service.queuePaused(true);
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

    private org.springframework.test.web.servlet.MockMvc http(Fixture fixture) {
        var messages = top.sywyar.pixivdownload.i18n.TestI18nBeans.appMessages();
        var locale = mock(top.sywyar.pixivdownload.i18n.AppLocaleResolver.class);
        when(locale.resolveLocale(any())).thenReturn(java.util.Locale.US);
        return org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(
                new top.sywyar.pixivdownload.schedule.batch.ManualBatchController(fixture.service(),
                        new top.sywyar.pixivdownload.gui.ToolApiRequests(messages, mock(top.sywyar.pixivdownload.i18n.WebI18nService.class)), messages))
                .addFilters(new top.sywyar.pixivdownload.setup.CsrfProtectionFilter(locale, messages,
                        mock(top.sywyar.pixivdownload.plugin.registry.route.RouteAccessRegistry.class))).build();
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
                assertThat(service.queue(0, 10, null).attention()).isEqualTo(new ManualBatchService.Attention(0, 0, 0, 0, 0));
            } else {
                assertThat(stopped.state()).isEqualTo(ManualBatchService.State.PAUSED);
                assertThat(stopped.completed()).isOne();
                assertThat(stopped.pending()).isEqualTo(2);
                assertThat(service.queue(0, 10, null).attention()).isEqualTo(new ManualBatchService.Attention(0, 0, 0, 1, 0));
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
            service.settings(new top.sywyar.pixivdownload.schedule.batch.PacketStore.Settings(1, 60_000));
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
            service.settings(new top.sywyar.pixivdownload.schedule.batch.PacketStore.Settings(1, 0));
            service.item(id, key, ManualBatchService.ItemAction.RESUME, null);
            awaitCompleted(service, id);
            assertThat(calls).hasValue(2);
        } finally { service.stop(); }
    }

    private ManualBatchService.View awaitIdle(ManualBatchService service) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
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
            assertThat(service.queue(0, 10, null).attention()).isEqualTo(new ManualBatchService.Attention(1, 1, 0, 0, 0));
            service.resume(accepted.id(), true);
            var done = awaitIdle(service);
            assertThat(done.state()).isEqualTo(ManualBatchService.State.COMPLETED);
            assertThat(done.completed()).isEqualTo(2);
            assertThat(service.queue(0, 10, null).attention()).isEqualTo(new ManualBatchService.Attention(0, 0, 0, 0, 0));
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
