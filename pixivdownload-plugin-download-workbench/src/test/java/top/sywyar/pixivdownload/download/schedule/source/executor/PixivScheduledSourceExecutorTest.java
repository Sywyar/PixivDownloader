package top.sywyar.pixivdownload.download.schedule.source.executor;

import top.sywyar.pixivdownload.download.state.BatchPacing;
import top.sywyar.pixivdownload.core.download.ManualPacketExecution;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import top.sywyar.pixivdownload.config.OutboundProxyOverride;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxException;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxFailure;
import top.sywyar.pixivdownload.download.PixivFetchService;
import top.sywyar.pixivdownload.download.schedule.source.descriptor.PixivScheduledSourceDescriptors;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialHandle;
import top.sywyar.pixivdownload.plugin.api.schedule.credential.ScheduledCredentialRequirement;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledCancellation;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionPlan;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledFailure;
import top.sywyar.pixivdownload.plugin.api.schedule.guard.ScheduledGuardPoint;
import top.sywyar.pixivdownload.plugin.api.schedule.network.ScheduledNetworkRoute;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledCheckpoint;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledDiscoveryResult;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledPendingReplayPolicy;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledSourceContext;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledSourceExecutor;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskDefinition;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskDraft;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskPresentation;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledWorkSink;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWork;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkResult;
import top.sywyar.pixivdownload.download.schedule.persistence.PixivSchedulePersistenceCodec;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("Pixiv 计划来源执行适配器")
class PixivScheduledSourceExecutorTest {

    private ObjectMapper objectMapper;
    private PixivFetchService fetchService;
    private PixivSchedulePersistenceCodec persistenceCodec;
    private PixivScheduledLocalWorkLookup localWorkLookup;
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path stateDir;
    private BatchPacing pacing;
    private PixivScheduledSourceSupport support;

    @BeforeEach
    void setUp() throws Exception {
        pacing = new BatchPacing(stateDir.resolve("pacing.json"));
        objectMapper = JsonMapper.builderWithJackson2Defaults().build();
        fetchService = mock(PixivFetchService.class);
        persistenceCodec = new PixivSchedulePersistenceCodec(objectMapper);
        localWorkLookup = mock(PixivScheduledLocalWorkLookup.class);
        support = new PixivScheduledSourceSupport(
                objectMapper, fetchService, persistenceCodec, localWorkLookup, () -> 37, 0L, pacing);
    }

    @Test
    void everyPublishedExampleCanBePreparedAndPlanned() throws Exception {
        var providers = new ArrayList<>(executors(support));
        providers.add(new PixivExplicitListScheduledSourceExecutor(support));
        var descriptors = PixivScheduledSourceDescriptors.createAll();
        assertThat(descriptors).extracting(descriptor -> descriptor.sourceType())
                .containsExactlyInAnyOrderElementsOf(providers.stream().map(ScheduledSourceExecutor::sourceType).toList());
        for (var descriptor : descriptors) {
            var executor = providers.stream().filter(item -> item.sourceType().equals(descriptor.sourceType()))
                    .findFirst().orElseThrow();
            var schema = objectMapper.readTree(descriptor.inputSchemaJson());
            assertThat(schema.path("examples").isArray()).isTrue();
            assertThat(schema.path("examples").size()).isPositive();
            for (var example : schema.path("examples")) {
                var draft = new ScheduledTaskDraft(7, descriptor.sourceType(), descriptor.definitionSchema(),
                        descriptor.definitionVersion(), example.toString(),
                        new ScheduledTaskPresentation("Example", null, java.util.Map.of()));
                assertThat(executor.plan(executor.prepare(draft)).requiredWorkTypes()).isNotEmpty();
            }
        }
        verifyNoInteractions(fetchService);
    }

    @Test
    void explicitMixedListPreservesOrderSkipsLocalAndRejectsDuplicates() throws Exception {
        var executor = new PixivExplicitListScheduledSourceExecutor(support);
        String input = """
                {"kind":"mixed","source":{"acquisitionMode":"single-import","works":[
                {"kind":"illust","id":"12","pages":[2,0],"acquisitionMode":"user","username":"reader"},
                 {"kind":"novel","id":"12","mergeAfterSeriesId":"99"},{"kind":"illust","id":"13"}]}}
                """;
        var task = definition("explicit-list", input);
        assertThat(executor.plan(task).requiredWorkTypes()).containsExactlyInAnyOrder("illust", "novel");
        completeLocally("illust:13");
        var context = context(task, null);
        executor.discover(context);
        assertThat(context.sink.submitted).extracting(ScheduledWork::key)
                .containsExactly(new ScheduledWorkKey("illust", "12"), new ScheduledWorkKey("novel", "12"));
        for (String pages : List.of("[]", "[-1]", "[2,2]", "[0.5]", "[2147483648]")) {
            assertThatThrownBy(() -> executor.plan(definition("explicit-list", input.replace("[2,0]", pages))))
                    .isInstanceOf(ScheduledExecutionException.class);
        }
        assertThat(context.sink.local).extracting(ScheduledWork::key).containsExactly(new ScheduledWorkKey("illust", "13"));
        verifyNoInteractions(fetchService);
        assertThatThrownBy(() -> executor.plan(definition("explicit-list", input.replace("\"13\"", "\"12\""))))
                .isInstanceOf(ScheduledExecutionException.class);
        assertThatThrownBy(() -> executor.plan(definition("explicit-list", input.replace("\"13\"", "\"013\""))))
                .isInstanceOf(ScheduledExecutionException.class);
        assertThat(executor.plan(definition("explicit-list", """
                {"kind":"mixed","source":{"acquisitionMode":"single-import","works":[{"kind":"illust","id":"12"}]}}
                """)).requiredWorkTypes()).containsExactly("illust");
    }

    @Test
    @DisplayName("旧任务经真实前端改名保存后仍使用相同的执行计划和搜索请求")
    void preservesExecutionAcrossFrontendEdit() throws Exception {
        for (String json : List.of(
                "{\"source\":{\"word\":\"fixture\"}}",
                "{\"source\":{\"word\":\"fixture\",\"mode\":\"r18\"},\"download\":null,\"filters\":null}",
                "{\"source\":{\"word\":\"fixture\",\"maxPages\":5},"
                        + "\"download\":{\"concurrent\":4,\"intervalMs\":0,\"mediaQuality\":73}}")) {
            var helper = java.nio.file.Path.of("src/test/js/batch-alt-schedule-session-support.js")
                    .toAbsolutePath();
            Process process = new ProcessBuilder("node", "-e", """
                    const {setup} = require(process.argv[1]);
                    (async () => {
                        const h = setup({paramsJson:require('node:fs').readFileSync(0, 'utf8')});
                        h.confirm(true);
                        await h.context.openScheduleEditor(h.task);
                        h.options(); h.field('abScheduleField0').value = 'Renamed';
                        await h.drawer.beforeClose(); h.context.closeDrawer();
                        await h.save();
                        if (h.requests.length !== 1) throw new Error('Expected one saved task');
                        process.stdout.write(h.requests[0].body.definitionJson);
                    })().catch(error => { console.error(error); process.exitCode=1; });
                    """, helper.toString())
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            try {
                try (var input = process.getOutputStream()) {
                    input.write(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                }
                assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
                assertThat(process.exitValue()).isZero();
                String saved = new String(process.getInputStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8);
                var before = definition("search", json);
                var after = definition("search", saved);
                assertThat(support.planSearch(after)).isEqualTo(support.planSearch(before));
                var original = top.sywyar.pixivdownload.download.schedule.snapshot.ScheduleTaskSnapshot
                        .parse(objectMapper, json);
                var edited = top.sywyar.pixivdownload.download.schedule.snapshot.ScheduleTaskSnapshot
                        .parse(objectMapper, saved);
                assertThat(edited).usingRecursiveComparison()
                        .ignoringFields("source", "download.intervalMs", "download.imageDelayMs",
                                "download.novelTranslateSegmentSize").isEqualTo(original);
                assertThat(edited.download().imageDelayMs()).isEqualTo(
                        java.util.Objects.requireNonNullElse(original.download().imageDelayMs(),
                                top.sywyar.pixivdownload.download.schedule.snapshot.PixivScheduleDefaults.DOWNLOAD_IMAGE_DELAY_MS));
                assertThat(edited.download().novelTranslateSegmentSize()).isEqualTo(
                        java.util.Objects.requireNonNullElse(original.download().novelTranslateSegmentSize(),
                                top.sywyar.pixivdownload.download.schedule.snapshot.PixivScheduleDefaults.DOWNLOAD_NOVEL_TRANSLATE_SEGMENT_SIZE));
                when(fetchService.fetchSearchPage(eq(false), any(), any(), any(), any(),
                        eq(1), any())).thenReturn(new PixivFetchService.SearchPage(List.of(), 0));
                org.mockito.Mockito.clearInvocations(fetchService);
                support.discoverSearch(context(before, null));
                support.discoverSearch(context(after, null));
                var calls = org.mockito.Mockito.mockingDetails(fetchService).getInvocations().stream()
                        .map(org.mockito.invocation.Invocation::getArguments).toList();
                assertThat(calls).hasSize(2);
                assertThat(calls.get(1)).containsExactly(calls.get(0));
            } finally {
                process.destroyForcibly();
            }
        }
    }

    @Test
    @DisplayName("七类适配器暴露稳定来源身份且计划阶段不访问发现依赖")
    void exposesSevenSourceTypesAndPlansWithoutDiscoverySideEffects() throws Exception {
        PixivFetchService isolatedFetch = mock(PixivFetchService.class);
        PixivSchedulePersistenceCodec isolatedCodec = mock(PixivSchedulePersistenceCodec.class);
        PixivScheduledLocalWorkLookup isolatedLookup = mock(PixivScheduledLocalWorkLookup.class);
        PixivScheduledSourceSupport isolatedSupport = new PixivScheduledSourceSupport(
                objectMapper, isolatedFetch, isolatedCodec, isolatedLookup, () -> 37, 0L, pacing);
        List<ScheduledSourceExecutor> executors = executors(isolatedSupport);

        assertThat(executors).extracting(ScheduledSourceExecutor::sourceType)
                .containsExactly(
                        "user-new", "user-request", "search", "series",
                        "my-bookmarks", "follow-latest", "collection");

        for (ScheduledSourceExecutor executor : executors) {
            executor.plan(definition(
                    executor.sourceType(), validDefinitionJson(executor.sourceType())));
        }

        verifyNoInteractions(isolatedFetch, isolatedCodec, isolatedLookup);
    }

    @Test
    @DisplayName("七类适配器统一经 Pixiv codec 规范化保存草稿")
    void sevenExecutorsPrepareDraftsThroughPixivCodec() throws Exception {
        for (ScheduledSourceExecutor executor : executors(support)) {
            String definitionJson = validDefinitionJson(executor.sourceType());
            ScheduledTaskDefinition prepared = executor.prepare(new ScheduledTaskDraft(
                    19L,
                    executor.sourceType(),
                    "untrusted.schema",
                    9,
                    definitionJson,
                    new ScheduledTaskPresentation("任务", null, java.util.Map.of())));

            assertThat(prepared.taskId()).isEqualTo(19L);
            assertThat(prepared.sourceType()).isEqualTo(executor.sourceType());
            assertThat(prepared.definitionSchema())
                    .isEqualTo(PixivSchedulePersistenceCodec.DEFINITION_SCHEMA);
            assertThat(prepared.definitionVersion())
                    .isEqualTo(PixivSchedulePersistenceCodec.DEFINITION_VERSION);
            assertThat(prepared.definitionJson()).isEqualTo(definitionJson);
            assertThat(prepared.presentation().title()).isEqualTo("任务");
        }
    }

    @Test
    @DisplayName("保存规范化与计划边界共同拒绝七类来源的非法业务字段")
    void rejectsInvalidBusinessSchemaDuringPrepareAndPlan() {
        List<InvalidDefinition> invalidDefinitions = List.of(
                new InvalidDefinition("user-new", """
                        {"kind":"illust","source":{"userId":""}}
                        """),
                new InvalidDefinition("user-request", """
                        {"kind":"illust","source":{"userId":"not-a-number"}}
                        """),
                new InvalidDefinition("user-new", """
                        {"kind":"illust","source":{"userId":"7","acquisitionMode":"user"}}
                        """),
                new InvalidDefinition("user-new", """
                        {"kind":"novel","source":{"userId":"7","acquisitionMode":"user","username":" "}}
                        """),
                new InvalidDefinition("user-request", """
                        {"kind":"illust","source":{"userId":"7","acquisitionMode":"user","username":""}}
                        """),
                new InvalidDefinition("series", """
                        {"kind":"illust","source":{"seriesId":-1}}
                        """),
                new InvalidDefinition("collection", """
                        {"kind":"mixed","source":{"collectionId":1.5}}
                        """),
                new InvalidDefinition("search", """
                        {"kind":"illust","source":{"word":"  ","maxPages":1}}
                        """),
                new InvalidDefinition("search", """
                        {"kind":"illust","source":{"word":"猫","order":"score","maxPages":1}}
                        """),
                new InvalidDefinition("search", """
                        {"kind":"illust","source":{"word":"猫","mode":"adult","maxPages":1}}
                        """),
                new InvalidDefinition("search", """
                        {"kind":"illust","source":{"word":"猫","sMode":"title","maxPages":1}}
                        """),
                new InvalidDefinition("search", """
                        {"kind":"illust","source":{"word":"猫","maxPages":0}}
                        """),
                new InvalidDefinition("my-bookmarks", """
                        {"kind":"illust","source":{"rest":"private"}}
                        """),
                new InvalidDefinition("follow-latest", """
                        {"kind":"illust","source":{"unexpected":true}}
                        """),
                new InvalidDefinition("user-new", """
                        {"kind":"illust","source":{"userId":"8"},
                         "filters":{"content":"unknown"}}
                        """),
                new InvalidDefinition("user-new", """
                        {"kind":"illust","source":{"userId":"8"},
                         "filters":{"pagesMin":5,"pagesMax":2}}
                        """),
                new InvalidDefinition("user-new", """
                        {"kind":"illust","source":{"userId":"8"},
                         "download":{"concurrent":0}}
                        """));

        for (InvalidDefinition invalid : invalidDefinitions) {
            ScheduledSourceExecutor executor = executor(invalid.sourceType());
            ScheduledTaskDraft draft = new ScheduledTaskDraft(
                    7L,
                    invalid.sourceType(),
                    "untrusted.schema",
                    9,
                    invalid.json(),
                    ScheduledTaskPresentation.empty());

            assertThatThrownBy(() -> executor.prepare(draft))
                    .as("prepare %s", invalid.sourceType())
                    .isInstanceOf(ScheduledExecutionException.class)
                    .satisfies(failure -> assertThat(((ScheduledExecutionException) failure).category())
                            .isEqualTo(ScheduledFailure.Category.INVALID_DEFINITION));
            assertThatThrownBy(() -> executor.plan(definition(invalid.sourceType(), invalid.json())))
                    .as("plan %s", invalid.sourceType())
                    .isInstanceOf(ScheduledExecutionException.class)
                    .satisfies(failure -> assertThat(((ScheduledExecutionException) failure).code())
                            .isEqualTo("schedule.pixiv.definition-business-invalid"));
        }
    }

    @Test
    @DisplayName("插画与小说保存保留显式 User 名称快照，旧计划不补取得模式")
    void preservesUserDirectoryContextDuringPrepare() throws Exception {
        for (String kind : List.of("illust", "novel")) {
            for (String source : List.of("{\"userId\":\"7\"}",
                    "{\"userId\":\"7\",\"acquisitionMode\":\"user\",\"username\":\"Target user\"}")) {
                var prepared = executor("user-new").prepare(new ScheduledTaskDraft(
                        7L, "user-new", "untrusted.schema", 9,
                        "{\"kind\":\"" + kind + "\",\"source\":" + source + "}", ScheduledTaskPresentation.empty()));
                assertThat(objectMapper.readTree(prepared.definitionJson()).path("source"))
                        .isEqualTo(objectMapper.readTree(source));
                executor("user-new").plan(prepared);
            }
        }
        verifyNoInteractions(fetchService);
    }

    @Test
    @DisplayName("正整数 ID 的字符串和 JSON 整数形式均被接受且旧默认与未知字段保留")
    void acceptsSafeIdFormsDefaultsAndUnknownOptionalFields() throws Exception {
        new PixivUserNewScheduledSourceExecutor(support).plan(definition("user-new", """
                {"kind":"illust","source":{"userId":8,"futureSourceOption":true},
                 "filters":{"wordsMin":0,"futureFilter":"kept"},
                 "download":{"intervalMs":4294967296,"futureDownloadOption":"kept"}}
                """));
        new PixivSeriesScheduledSourceExecutor(support).plan(definition("series", """
                {"kind":"illust","source":{"seriesId":"9"}}
                """));
        new PixivCollectionScheduledSourceExecutor(support).plan(definition("collection", """
                {"kind":"mixed","source":{"collectionId":10}}
                """));

        ScheduledExecutionPlan defaults = new PixivSearchScheduledSourceExecutor(support).plan(
                definition("search", """
                        {"kind":"illust","source":{"word":"猫"}}
                        """));
        assertThat(defaults.maxInFlight()).isEqualTo(1);
        assertThat(defaults.politeDelayMillis()).isZero();
    }

    @Test
    @DisplayName("JSON 数值 ID 受安全整数上限约束而十进制字符串保持无损")
    void enforcesSafeJsonNumericIdBoundary() throws Exception {
        PixivUserNewScheduledSourceExecutor executor =
                new PixivUserNewScheduledSourceExecutor(support);

        executor.plan(definition("user-new", """
                {"kind":"illust","source":{"userId":9007199254740991}}
                """));
        assertThatThrownBy(() -> executor.plan(definition("user-new", """
                {"kind":"illust","source":{"userId":9007199254740992}}
                """)))
                .isInstanceOf(ScheduledExecutionException.class)
                .satisfies(failure -> assertThat(((ScheduledExecutionException) failure).code())
                        .isEqualTo("schedule.pixiv.definition-business-invalid"));
        executor.plan(definition("user-new", """
                {"kind":"illust","source":{"userId":"9007199254740992"}}
                """));
    }

    @Test
    @DisplayName("计划从定义计算作品类型凭证要求检查点并发礼貌延迟与过度访问节奏")
    void buildsExecutionPlanFromDefinition() throws Exception {
        ScheduledExecutionPlan publicNovel = new PixivUserNewScheduledSourceExecutor(support).plan(
                definition("user-new", """
                        {"kind":"novel","source":{"userId":"8"},
                         "filters":{"content":"safe"},
                         "download":{"concurrent":4,"intervalMs":1200}}
                        """));

        assertThat(publicNovel.requiredWorkTypes()).containsExactly("novel");
        assertThat(publicNovel.credentialPolicyId()).isEqualTo("pixiv-cookie");
        assertThat(publicNovel.credentialRequirement()).isEqualTo(ScheduledCredentialRequirement.OPTIONAL);
        assertThat(publicNovel.anonymousFallbackAllowed()).isTrue();
        assertThat(publicNovel.checkpointSchema()).isEqualTo(PixivSchedulePersistenceCodec.CHECKPOINT_SCHEMA);
        assertThat(publicNovel.checkpointVersion()).isEqualTo(PixivSchedulePersistenceCodec.CHECKPOINT_VERSION);
        assertThat(publicNovel.maxInFlight()).isEqualTo(4);
        assertThat(publicNovel.politeDelayMillis()).isEqualTo(1200L);
        assertThat(publicNovel.guards()).singleElement().satisfies(binding -> {
            assertThat(binding.guardId()).isEqualTo("pixiv-overuse");
            assertThat(binding.points()).containsExactlyInAnyOrder(
                    ScheduledGuardPoint.RUN_START,
                    ScheduledGuardPoint.WORK_BATCH,
                    ScheduledGuardPoint.RUN_END,
                    ScheduledGuardPoint.RUN_FAILURE);
            assertThat(binding.workBatchSize()).isEqualTo(37);
        });

        ScheduledExecutionPlan restrictedPublic = new PixivUserNewScheduledSourceExecutor(support).plan(
                definition("user-new", """
                        {"kind":"illust","source":{"userId":"8"},
                         "filters":{"content":"all"}}
                        """));
        assertThat(restrictedPublic.credentialRequirement())
                .isEqualTo(ScheduledCredentialRequirement.OPTIONAL);
        assertThat(restrictedPublic.anonymousFallbackAllowed()).isFalse();

        ScheduledExecutionPlan privateBookmarks = new PixivMyBookmarksScheduledSourceExecutor(support).plan(
                definition("my-bookmarks", """
                        {"kind":"illust","source":{"rest":"hide"},"download":{"concurrent":3}}
                        """));
        assertThat(privateBookmarks.credentialRequirement()).isEqualTo(ScheduledCredentialRequirement.REQUIRED);
        assertThat(privateBookmarks.anonymousFallbackAllowed()).isFalse();
        assertThat(privateBookmarks.checkpointSchema()).isNull();

        ScheduledExecutionPlan collection = new PixivCollectionScheduledSourceExecutor(support).plan(
                definition("collection", """
                        {"kind":"mixed","source":{"collectionId":"7"},"download":{"concurrent":5}}
                        """));
        assertThat(collection.requiredWorkTypes()).containsExactlyInAnyOrder("illust", "novel");
        assertThat(collection.credentialRequirement()).isEqualTo(ScheduledCredentialRequirement.REQUIRED);

        ScheduledExecutionPlan watermarkSearch = new PixivSearchScheduledSourceExecutor(support).plan(
                definition("search", """
                        {"kind":"illust","source":{"word":"猫","order":"date_d","maxPages":-1}}
                        """));
        ScheduledExecutionPlan boundarySearch = new PixivSearchScheduledSourceExecutor(support).plan(
                definition("search", """
                        {"kind":"illust","source":{"word":"猫","order":"popular_d","maxPages":-1}}
                        """));
        assertThat(watermarkSearch.checkpointSchema()).isNotNull();
        assertThat(boundarySearch.checkpointSchema()).isNull();
    }

    @Test
    @DisplayName("热更新过度访问检查间隔后重新计划立即读取新值")
    void replansWithHotReloadedOveruseBatchSize() throws Exception {
        AtomicInteger batchSize = new AtomicInteger(37);
        PixivScheduledSourceSupport dynamicSupport = new PixivScheduledSourceSupport(
                objectMapper, fetchService, persistenceCodec, localWorkLookup,
                batchSize::get, 0L, pacing);
        PixivUserNewScheduledSourceExecutor executor =
                new PixivUserNewScheduledSourceExecutor(dynamicSupport);
        ScheduledTaskDefinition task = definition("user-new", """
                {"kind":"illust","source":{"userId":"8"},"download":{"concurrent":1}}
                """);

        ScheduledExecutionPlan beforeReload = executor.plan(task);
        batchSize.set(23);
        ScheduledExecutionPlan afterReload = executor.plan(task);

        assertThat(beforeReload.guards().get(0).workBatchSize()).isEqualTo(37);
        assertThat(afterReload.guards().get(0).workBatchSize()).isEqualTo(23);
        verifyNoInteractions(fetchService, localWorkLookup);
    }

    @Test
    @DisplayName("计划拒绝错误信封与仅插画来源的小说定义")
    void rejectsInvalidEnvelopeAndUnsupportedNovelKind() {
        ScheduledSourceExecutor request = new PixivUserRequestScheduledSourceExecutor(support);

        assertThatThrownBy(() -> request.plan(definition("search", """
                {"kind":"illust","source":{"userId":"8"}}
                """)))
                .isInstanceOf(ScheduledExecutionException.class)
                .satisfies(failure -> assertThat(((ScheduledExecutionException) failure).category())
                        .isEqualTo(ScheduledFailure.Category.INVALID_DEFINITION));
        assertThatThrownBy(() -> request.plan(definition("user-request", """
                {"kind":"novel","source":{"userId":"8"}}
                """)))
                .isInstanceOf(ScheduledExecutionException.class)
                .satisfies(failure -> assertThat(((ScheduledExecutionException) failure).code())
                        .isEqualTo("schedule.pixiv.definition-kind-unsupported"));
        assertThatThrownBy(() -> new PixivUserNewScheduledSourceExecutor(support).plan(
                definition("user-new", """
                        {"kind":" novel ","source":{"userId":"8"}}
                        """)))
                .isInstanceOf(ScheduledExecutionException.class)
                .satisfies(failure -> assertThat(((ScheduledExecutionException) failure).code())
                        .isEqualTo("schedule.pixiv.definition-kind-invalid"));
    }

    @Test
    @DisplayName("约稿水位线首轮上限计入本地完成项并只提交 ID 信封")
    void preservesUserRequestWatermarkAndFirstRunLimit() throws Exception {
        ScheduledTaskDefinition task = definition("user-request", """
                {"kind":"illust","source":{"userId":"8"},"fetchLimit":2,
                 "download":{"concurrent":2}}
                """);
        when(fetchService.discoverUserRequestArtworkIds("8", "PHPSESSID=8_secret"))
                .thenReturn(List.of("30", "20", "10"));
        completeLocally("illust:30");
        TestContext context = context(task, null);

        ScheduledDiscoveryResult result =
                new PixivUserRequestScheduledSourceExecutor(support).discover(context);

        assertThat(context.sink.submittedKeys()).containsExactly("illust:20");
        assertThat(context.sink.localKeys()).containsExactly("illust:30");
        assertThat(context.sink.allWorks()).allSatisfy(work -> {
            assertThat(work.payloadSchema()).isEqualTo(PixivSchedulePersistenceCodec.WORK_PAYLOAD_SCHEMA);
            assertThat(persistenceCodec.decodeWorkId(work)).isEqualTo(work.key().id());
            assertThat(work.payloadJson()).doesNotContain("PHPSESSID");
        });
        assertThat(persistenceCodec.decodeCheckpoint(result.candidateCheckpoint())).isEqualTo(30L);
        assertThat(context.credential.lastCopy).containsOnly('\0');
        assertThat(OutboundProxyOverride.isActive()).isFalse();
        verify(fetchService, never()).discoverUserRequestArtworkIds(eq("8"), eq(null));
    }

    @Test
    @DisplayName("搜索分别保持水位线已下载边界与固定页全量模式")
    void preservesAllSearchDiscoveryModes() throws Exception {
        PixivSearchScheduledSourceExecutor executor = new PixivSearchScheduledSourceExecutor(support);

        ScheduledTaskDefinition watermarkTask = definition("search", """
                {"kind":"illust","source":{"word":"猫","order":"date_d","mode":"all",
                 "sMode":"s_tag","maxPages":-1},"fetchLimit":1}
                """);
        when(fetchService.fetchSearchPage(false, "猫", "date_d", "all", "s_tag", 1,
                "PHPSESSID=8_secret")).thenReturn(new PixivFetchService.SearchPage(List.of("120", "110", "100", "90"), 0));
        TestContext watermarkContext = context(
                watermarkTask, persistenceCodec.encodeCheckpoint(100L));
        ScheduledDiscoveryResult watermarkResult = executor.discover(watermarkContext);
        assertThat(watermarkContext.sink.submittedKeys()).containsExactly("illust:120", "illust:110");
        assertThat(persistenceCodec.decodeCheckpoint(watermarkResult.candidateCheckpoint())).isEqualTo(120L);

        ScheduledTaskDefinition boundaryTask = definition("search", """
                {"kind":"illust","source":{"word":"猫","order":"popular_d","mode":"all",
                 "sMode":"s_tag","maxPages":-1},"fetchLimit":9}
                """);
        when(fetchService.fetchSearchPage(false, "猫", "popular_d", "all", "s_tag", 1,
                "PHPSESSID=8_secret")).thenReturn(new PixivFetchService.SearchPage(List.of("9", "8", "7"), 0));
        completeLocally("illust:8");
        TestContext boundaryContext = context(boundaryTask, null);
        ScheduledDiscoveryResult boundaryResult = executor.discover(boundaryContext);
        assertThat(boundaryContext.sink.submittedKeys()).containsExactly("illust:9");
        assertThat(boundaryContext.sink.localKeys()).containsExactly("illust:8");
        assertThat(boundaryResult.candidateCheckpoint()).isNull();

        ScheduledTaskDefinition fullTask = definition("search", """
                {"kind":"novel","source":{"word":"猫","order":"date_d","mode":"all",
                 "sMode":"s_tag","maxPages":2},"fetchLimit":1}
                """);
        when(fetchService.fetchSearchPage(true,
                "猫", "date_d", "all", "s_tag", 1, "PHPSESSID=8_secret"))
                .thenReturn(new PixivFetchService.SearchPage(List.of("5", "4"), 0));
        completeLocally("novel:5");
        TestContext fullContext = context(fullTask, null);
        executor.discover(fullContext);
        assertThat(fullContext.sink.localKeys()).containsExactly("novel:5");
        assertThat(fullContext.sink.submittedKeys()).containsExactly("novel:4");
    }

    @Test
    void manualRangeStartsAtRequestedPageAndCanRedownloadExistingWork() throws Exception {
        var task = definition("search", """
                {"kind":"illust","source":{"word":"range","startPage":7,"maxPages":1},
                 "download":{"skipHistory":false},"fetchLimit":0}
                """);
        when(fetchService.fetchSearchPage(eq(false), eq("range"), any(), any(), any(), eq(7), any()))
                .thenReturn(new PixivFetchService.SearchPage(List.of("31"), 0));
        completeLocally("illust:31");
        var context = context(task, null);
        new PixivSearchScheduledSourceExecutor(support).discover(context);
        assertThat(context.sink.submittedKeys()).containsExactly("illust:31");
        assertThat(context.sink.localKeys()).isEmpty();
    }

    @Test
    @DisplayName("固定页搜索每轮只提交限额内的未下载作品并支持零值不限量")
    void limitsFixedPageSearchPerRun() throws Exception {
        List<String> ids = java.util.stream.IntStream.range(0, 60)
                .mapToObj(index -> Integer.toString(1000 - index)).toList();
        for (String kind : List.of("illust", "novel")) {
            for (int limit : List.of(10, 0)) {
                completeLocally(kind + ":1000", kind + ":999");
                String json = """
                        {"kind":"%s","source":{"word":"fixture","order":"date_d",
                         "mode":"all","sMode":"s_tag","maxPages":1},"fetchLimit":%d}
                        """.formatted(kind, limit);
                if ("illust".equals(kind)) {
                    when(fetchService.fetchSearchPage(false,
                            "fixture", "date_d", "all", "s_tag", 1, "PHPSESSID=8_secret"))
                            .thenReturn(new PixivFetchService.SearchPage(ids, 0));
                } else {
                    when(fetchService.fetchSearchPage(true,
                            "fixture", "date_d", "all", "s_tag", 1, "PHPSESSID=8_secret"))
                            .thenReturn(new PixivFetchService.SearchPage(ids, 0));
                }
                TestContext context = context(definition("search", json), null);
                ScheduledDiscoveryResult result = support.discoverSearch(context);
                assertThat(context.sink.localKeys()).containsExactly(kind + ":1000", kind + ":999");
                assertThat(context.sink.submittedKeys()).containsExactlyElementsOf(
                        ids.subList(2, limit == 0 ? 60 : 12).stream()
                                .map(id -> kind + ":" + id).toList());
                assertThat(result.candidateCheckpoint()).isNull();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void waitsForOutstandingWorkBeforeLoadingNextPage(boolean novel) throws Exception {
        String kind = novel ? "novel" : "illust";
        var context = searchContext(kind, 0);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        context.sink.onDrain = () -> {
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("drain timeout");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        };
        var requested = new AtomicInteger();
        when(fetchService.fetchSearchPage(eq(novel), any(), any(), any(), any(),
                anyInt(), any())).thenAnswer(call -> {
            int page = call.getArgument(5);
            requested.incrementAndGet();
            return page == 1 ? new PixivFetchService.SearchPage(List.of("3", "2", "3"), 3)
                    : new PixivFetchService.SearchPage(List.of("2", "1"), 3);
        });
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var run = pool.submit(() -> support.discoverSearch(context));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(requested.get()).isOne();
            } finally {
                release.countDown();
            }
            run.get(5, TimeUnit.SECONDS);
        }
        assertThat(requested.get()).isEqualTo(2);
        assertThat(context.sink.submittedKeys()).containsExactly(kind + ":3", kind + ":2", kind + ":1");
    }

    @Test
    void stopsAtPendingWorkOrQueueLimitWithoutFetchingAnotherPage() throws Exception {
        for (int limit : List.of(0, 1)) {
            var ctx = searchContext("illust", limit);
            ctx.sink.onDrain = () -> ctx.pending.add(ctx.sink.submitted.getFirst().key());
            when(fetchService.fetchSearchPage(false, "fixture", "date_d", "all", "s_tag", 1, "PHPSESSID=8_secret"))
                    .thenReturn(new PixivFetchService.SearchPage(List.of("1", "2"), 0));
            support.discoverSearch(ctx);
            assertThat(ctx.sink.submittedKeys()).hasSize(limit == 0 ? 2 : 1);
        }
        verify(fetchService, never()).fetchSearchPage(eq(false), any(), any(), any(), any(), eq(2), any());
    }

    @Test
    void manualFixedSearchContinuesToTheNextPageAfterAPendingDownload() throws Exception {
        var context = searchContext("illust", 0);
        context.sink.onDrain = () -> context.pending.add(context.sink.submitted.getFirst().key());
        when(fetchService.fetchSearchPage(false, "fixture", "date_d", "all", "s_tag", 1, "PHPSESSID=8_secret"))
                .thenReturn(new PixivFetchService.SearchPage(List.of("1"), 2));
        when(fetchService.fetchSearchPage(false, "fixture", "date_d", "all", "s_tag", 2, "PHPSESSID=8_secret"))
                .thenReturn(new PixivFetchService.SearchPage(List.of("2"), 2));

        ManualPacketExecution.call(() -> support.discoverSearch(context));

        assertThat(context.sink.submittedKeys()).containsExactly("illust:1", "illust:2");
        assertThat(context.isPending(new ScheduledWorkKey("illust", "1"))).isTrue();
        verify(fetchService).fetchSearchPage(false, "fixture", "date_d", "all", "s_tag", 2, "PHPSESSID=8_secret");
    }

    @Test
    void repeatedPageEndsDiscoveryAndALaterFetchFailureIsReported() throws Exception {
        var first = new PixivFetchService.SearchPage(List.of("3", "2"), 0);
        when(fetchService.fetchSearchPage(false, "fixture", "date_d", "all", "s_tag", 1, "PHPSESSID=8_secret"))
                .thenReturn(first);
        when(fetchService.fetchSearchPage(false, "fixture", "date_d", "all", "s_tag", 2, "PHPSESSID=8_secret"))
                .thenReturn(first).thenThrow(new IOException("page unavailable"));
        var ctx = searchContext("illust", 0);
        support.discoverSearch(ctx);
        assertThat(ctx.sink.submittedKeys()).containsExactly("illust:3", "illust:2");
        assertThatThrownBy(() -> support.discoverSearch(searchContext("illust", 0)))
                .isInstanceOfSatisfying(ScheduledExecutionException.class,
                        failure -> assertThat(failure.category()).isEqualTo(ScheduledFailure.Category.RETRYABLE_NETWORK));
        verify(fetchService, never()).fetchSearchPage(eq(false), any(), any(), any(), any(), eq(3), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"-1", "0.5", "2147483648", "null", "\"5\""})
    void rejectsInvalidPageIntervals(String raw) {
        var task = definition("search", "{\"source\":{\"word\":\"fixture\"},\"download\":{\"pageDelayMs\":" + raw + "}}");
        assertThatThrownBy(() -> support.planSearch(task)).isInstanceOfSatisfying(ScheduledExecutionException.class,
                failure -> assertThat(failure.code()).isEqualTo("schedule.pixiv.page-delay-invalid"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"3,date_d", "-1,date_d", "-1,popular_d"})
    void spacesSearchRequestsAcrossModes(String mode) throws Exception {
        var parts = mode.split(",");
        var task = definition("search", """
                {"source":{"word":"fixture","maxPages":%s,"order":"%s"},"download":{"pageDelayMs":80}}
                """.formatted(parts[0], parts[1]));
        var starts = new ArrayList<Long>();
        when(fetchService.fetchSearchPage(eq(false), any(), any(), any(), any(),
                anyInt(), any())).thenAnswer(call -> {
            starts.add(System.nanoTime());
            return new PixivFetchService.SearchPage(starts.size() == 1 ? List.of("7") : List.of(), 0);
        });
        // The fixed search must also pace pages when every result can be completed locally.
        if ("3".equals(parts[0])) completeLocally("illust:7");
        long beforeSearch = System.nanoTime();
        support.discoverSearch(context(task, null));
        assertThat(starts).hasSize(2);
        assertThat(starts.get(1) - beforeSearch).isGreaterThanOrEqualTo(
                TimeUnit.MILLISECONDS.toNanos(80));
    }

    @Test
    void manualSearchReadsCurrentPacingAtEachPageBoundaryAndDropsDraftDelays() throws Exception {
        var draft = new ScheduledTaskDraft(19L, "search", "unused", 1,
                """
                {"kind":"illust","source":{"word":"fixture","maxPages":3},"download":{"pageDelayMs":60000,"imageDelayMs":300,"concurrent":2,"intervalMs":50}}
                """, ScheduledTaskPresentation.empty());
        var manual = ManualPacketExecution.call(() -> support.prepare(draft));
        assertThat(objectMapper.readTree(manual.definitionJson()).path("download").propertyNames())
                .doesNotContain("pageDelayMs", "imageDelayMs", "concurrent", "intervalMs");
        assertThat(objectMapper.readTree(support.prepare(draft).definitionJson()).at("/download/pageDelayMs").asInt()).isEqualTo(60000);
        var starts = new ArrayList<Long>();
        when(fetchService.fetchSearchPage(eq(false), any(), any(), any(), any(), anyInt(), any())).thenAnswer(call -> {
            starts.add(System.nanoTime());
            if (starts.size() == 2) pacing.update(objectMapper.readTree("{\"pageDelayMs\":80}"));
            return new PixivFetchService.SearchPage(List.of(String.valueOf(100 - starts.size())), 3);
        });
        ManualPacketExecution.call(() -> support.discoverSearch(context(manual, null)));
        assertThat(starts).hasSize(3);
        assertThat(starts.get(2) - starts.get(1)).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(79));
    }

    @Test
    void cancellationDuringPageWaitPreventsFurtherRequests() throws Exception {
        var cancelled = new AtomicBoolean();
        var waiting = new CountDownLatch(1);
        var ctx = new TestContext(definition("search", """
                {"source":{"word":"fixture","maxPages":20},"download":{"pageDelayMs":60000}}
                """), null, cancelled::get);
        ctx.sink.onDrain = waiting::countDown;
        when(fetchService.fetchSearchPage(false, "fixture", "date_d", "all", "s_tag", 1, "PHPSESSID=8_secret"))
                .thenReturn(new PixivFetchService.SearchPage(List.of("1"), 0));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var run = pool.submit(() -> support.discoverSearch(ctx));
            try {
                assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                cancelled.set(true);
            }
            assertThatThrownBy(() -> run.get(2, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(ScheduledExecutionException.class)
                    .satisfies(error -> assertThat(((ScheduledExecutionException) error.getCause()).category())
                            .isEqualTo(ScheduledFailure.Category.CANCELLED));
        }
        verify(fetchService, never()).fetchSearchPage(eq(false), any(), any(), any(), any(), eq(2), any());
    }

    private TestContext searchContext(String kind, int limit) {
        return context(definition("search", """
                {"kind":"%s","source":{"word":"fixture","maxPages":100},"download":{"pageDelayMs":0},"fetchLimit":%d}
                """.formatted(kind, limit)), null);
    }

    @Test
    @DisplayName("画师新作与系列按定义作品类型选择对应发现接口")
    void selectsKindSpecificUserAndSeriesFetchers() throws Exception {
        ScheduledTaskDefinition userTask = definition("user-new", """
                {"kind":"novel","source":{"userId":"8"},"download":{"concurrent":1}}
                """);
        when(fetchService.discoverUserNovelIds("8", "PHPSESSID=8_secret"))
                .thenReturn(List.of("31"));
        TestContext userContext = context(userTask, null);
        new PixivUserNewScheduledSourceExecutor(support).discover(userContext);
        assertThat(userContext.sink.submittedKeys()).containsExactly("novel:31");

        ScheduledTaskDefinition seriesTask = definition("series", """
                {"kind":"illust","source":{"seriesId":"9"},"fetchLimit":1}
                """);
        when(fetchService.discoverSeriesArtworkIds(eq("9"), eq("PHPSESSID=8_secret"), any()))
                .thenReturn(List.of("21", "20"));
        TestContext seriesContext = context(seriesTask, null);
        new PixivSeriesScheduledSourceExecutor(support).discover(seriesContext);
        assertThat(seriesContext.sink.submittedKeys()).containsExactly("illust:21", "illust:20");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void userNovelDiscoveryKeepsStorageFailureCategory(boolean transientNetwork) throws Exception {
        var reason = transientNetwork ? WorkStorageUnavailableException.Reason.NETWORK
                : WorkStorageUnavailableException.Reason.PROVIDER_UNAVAILABLE;
        var cause = new java.io.IOException("private endpoint");
        when(localWorkLookup.isAlreadyCompleted(any(), any())).thenThrow(new java.io.UncheckedIOException(
                new WorkStorageUnavailableException("s3", reason, cause, transientNetwork)));
        when(fetchService.discoverUserNovelIds(eq("8"), any())).thenReturn(List.of("31"));
        var task = definition("user-new", """
                {"kind":"novel","source":{"userId":"8"},"download":{"skipHistory":true}}
                """);
        var context = context(task, null);

        assertThatThrownBy(() -> new PixivUserNewScheduledSourceExecutor(support).discover(context))
                .isInstanceOfSatisfying(ScheduledExecutionException.class, failure -> {
                    assertThat(failure.category()).isEqualTo(transientNetwork
                            ? ScheduledFailure.Category.RETRYABLE_NETWORK : ScheduledFailure.Category.ACCESS_UNAVAILABLE);
                    assertThat(failure.code()).isEqualTo(transientNetwork
                            ? "work.storage.reason.network" : "work.storage.reason.provider-unavailable");
                    assertThat(failure.getCause()).isNull();
                });
        assertThat(context.sink.allKeys()).isEmpty();
    }

    @Test
    @DisplayName("账号收藏的每轮上限不被本地完成项占用")
    void keepsBookmarkLimitFreeForAlreadyCompletedWork() throws Exception {
        ScheduledTaskDefinition task = definition("my-bookmarks", """
                {"kind":"illust","source":{"rest":"hide"},"fetchLimit":1}
                """);
        when(fetchService.discoverMyIllustBookmarkIds(eq("hide"), eq("PHPSESSID=8_secret"), any()))
                .thenReturn(List.of("3", "2", "1"));
        completeLocally("illust:3");
        TestContext context = context(task, null);

        new PixivMyBookmarksScheduledSourceExecutor(support).discover(context);

        assertThat(context.sink.localKeys()).containsExactly("illust:3");
        assertThat(context.sink.submittedKeys()).containsExactly("illust:2");
        assertThat(context.sink.allKeys()).doesNotContain("illust:1");
    }

    @Test
    @DisplayName("关注新作按末页停止并推进最新作品水位线")
    void stopsFollowLatestAtLastPage() throws Exception {
        ScheduledTaskDefinition task = definition("follow-latest", """
                {"kind":"illust","source":{},"download":{"concurrent":2}}
                """);
        when(fetchService.fetchFollowLatestPage(1, "PHPSESSID=8_secret"))
                .thenReturn(new PixivFetchService.FollowLatestPage(List.of("40", "39"), true));
        TestContext context = context(task, null);

        ScheduledDiscoveryResult result =
                new PixivFollowLatestScheduledSourceExecutor(support).discover(context);

        assertThat(context.sink.submittedKeys()).containsExactly("illust:40", "illust:39");
        assertThat(persistenceCodec.decodeCheckpoint(result.candidateCheckpoint())).isEqualTo(40L);
        verify(fetchService, never()).fetchFollowLatestPage(eq(2), any());
    }

    @Test
    @DisplayName("珍藏集只重放本轮仍存在的待处理项并让两类作品共享新作预算")
    void rediscoverCollectionPendingWithSharedBudget() throws Exception {
        ScheduledTaskDefinition task = definition("collection", """
                {"kind":"mixed","source":{"collectionId":"77"},"fetchLimit":1,
                 "download":{"concurrent":3}}
                """);
        when(fetchService.discoverCollectionWorkIds("77", "PHPSESSID=8_secret"))
                .thenReturn(new PixivFetchService.CollectionWorkIds(
                        List.of("1", "2", "3", "4"), List.of("1", "2")));
        completeLocally("illust:1");
        TestContext context = context(task, null);
        context.pending.add(new ScheduledWorkKey("illust", "4"));
        context.pending.add(new ScheduledWorkKey("novel", "1"));
        PixivCollectionScheduledSourceExecutor executor =
                new PixivCollectionScheduledSourceExecutor(support);

        executor.discover(context);

        assertThat(executor.pendingReplayPolicy())
                .isEqualTo(ScheduledPendingReplayPolicy.REDISCOVERED_ONLY);
        assertThat(context.sink.localKeys()).containsExactly("illust:1");
        assertThat(context.sink.submittedKeys())
                .containsExactly("illust:2", "illust:4", "novel:1");
        assertThat(context.sink.submitSequence())
                .containsExactly("illust:2", "illust:4", "drain", "novel:1");
        assertThat(context.sink.allKeys()).doesNotContain("illust:3", "novel:2");
    }

    @Test
    @DisplayName("发现失败返回安全分类并清零临时凭证副本与路由覆盖")
    void sanitizesDiscoveryFailureAndClearsScopes() throws Exception {
        ScheduledTaskDefinition task = definition("user-request", """
                {"kind":"illust","source":{"userId":"8"}}
                """);
        when(fetchService.discoverUserRequestArtworkIds("8", "PHPSESSID=8_secret"))
                .thenThrow(new PixivFetchService.PixivFetchException("PHPSESSID=8_secret"));
        TestContext context = context(task, null);

        assertThatThrownBy(() -> new PixivUserRequestScheduledSourceExecutor(support).discover(context))
                .isInstanceOf(ScheduledExecutionException.class)
                .satisfies(failure -> {
                    ScheduledExecutionException scheduled = (ScheduledExecutionException) failure;
                    assertThat(scheduled.category()).isEqualTo(ScheduledFailure.Category.CREDENTIAL_INVALID);
                    assertThat(scheduled.code()).isEqualTo("schedule.pixiv.discovery-credential-invalid");
                    assertThat(scheduled.getMessage()).doesNotContain("PHPSESSID", "secret");
                    assertThat(scheduled.getCause()).isNull();
                });
        assertThat(context.credential.lastCopy).containsOnly('\0');
        assertThat(OutboundProxyOverride.isActive()).isFalse();

        doThrow(new IOException("network"))
                .when(fetchService).discoverUserRequestArtworkIds("8", "PHPSESSID=8_secret");
        assertThatThrownBy(() -> new PixivUserRequestScheduledSourceExecutor(support)
                .discover(context(task, null)))
                .isInstanceOf(ScheduledExecutionException.class)
                .satisfies(failure -> assertThat(((ScheduledExecutionException) failure).category())
                        .isEqualTo(ScheduledFailure.Category.RETRYABLE_NETWORK));

        doThrow(new PixivAjaxException(PixivAjaxFailure.HTTP_STATUS, 503))
                .when(fetchService).discoverUserRequestArtworkIds("8", "PHPSESSID=8_secret");
        assertThatThrownBy(() -> new PixivUserRequestScheduledSourceExecutor(support)
                .discover(context(task, null)))
                .isInstanceOf(ScheduledExecutionException.class)
                .satisfies(failure -> {
                    ScheduledExecutionException scheduled = (ScheduledExecutionException) failure;
                    assertThat(scheduled.category()).isEqualTo(ScheduledFailure.Category.RETRYABLE_NETWORK);
                    assertThat(scheduled.code()).isEqualTo("schedule.pixiv.discovery-network-failed");
                    assertThat(scheduled.getCause()).isNull();
                });

        doThrow(new PixivAjaxException(PixivAjaxFailure.INVALID_TARGET, 0))
                .when(fetchService).discoverUserRequestArtworkIds("8", "PHPSESSID=8_secret");
        assertThatThrownBy(() -> new PixivUserRequestScheduledSourceExecutor(support)
                .discover(context(task, null)))
                .isInstanceOf(ScheduledExecutionException.class)
                .satisfies(failure -> {
                    ScheduledExecutionException scheduled = (ScheduledExecutionException) failure;
                    assertThat(scheduled.category()).isEqualTo(ScheduledFailure.Category.INVALID_DEFINITION);
                    assertThat(scheduled.code()).isEqualTo("schedule.pixiv.discovery-definition-invalid");
                });
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"illust", "novel"})
    void missingAuthorDuringDiscoveryHasItsOwnFailureCode(String kind) throws Exception {
        var notFound = new PixivAjaxException(PixivAjaxFailure.HTTP_STATUS, 404);
        if ("illust".equals(kind)) doThrow(notFound).when(fetchService).discoverUserArtworkIds(eq("1"), any());
        else doThrow(notFound).when(fetchService).discoverUserNovelIds(eq("1"), any());
        var task = definition("user-new", """
                {"kind":"%s","source":{"userId":"1"}}
                """.formatted(kind));
        var context = context(task, null);
        assertThatThrownBy(() -> new PixivUserNewScheduledSourceExecutor(support).discover(context))
                .isInstanceOfSatisfying(ScheduledExecutionException.class, failure -> {
                    assertThat(failure.category()).isEqualTo(ScheduledFailure.Category.NOT_FOUND);
                    assertThat(failure.code()).isEqualTo("schedule.pixiv.discovery-not-found");
                });
        assertThat(context.sink.submitted).isEmpty();
    }

    @Test
    @DisplayName("作品接收端抛出的未知运行时控制信号原样穿透并清理作用域")
    void propagatesUnknownRuntimeControlSignal() throws Exception {
        ScheduledTaskDefinition task = definition("user-request", """
                {"kind":"illust","source":{"userId":"8"}}
                """);
        when(fetchService.discoverUserRequestArtworkIds("8", "PHPSESSID=8_secret"))
                .thenReturn(List.of("1"));
        TestContext context = context(task, null);
        RuntimeException hostSignal = new RuntimeException("host-control-signal");
        context.sink.failSubmissionsWith(hostSignal);

        assertThatThrownBy(() -> new PixivUserRequestScheduledSourceExecutor(support)
                .discover(context))
                .isSameAs(hostSignal);
        assertThat(context.credential.lastCopy).containsOnly('\0');
        assertThat(OutboundProxyOverride.isActive()).isFalse();
    }

    @Test
    @DisplayName("坏检查点在凭证与网络前失败且网络期间取消不会被空结果吞掉")
    void rejectsCheckpointEarlyAndObservesCancellationAfterFetch() throws Exception {
        ScheduledTaskDefinition task = definition("user-request", """
                {"kind":"illust","source":{"userId":"8"}}
                """);
        TestContext invalidCheckpoint = context(
                task, new ScheduledCheckpoint("other.checkpoint", 1, "{}"));

        assertThatThrownBy(() -> new PixivUserRequestScheduledSourceExecutor(support)
                .discover(invalidCheckpoint))
                .isInstanceOf(ScheduledExecutionException.class)
                .satisfies(failure -> assertThat(((ScheduledExecutionException) failure).code())
                        .isEqualTo("schedule.pixiv.checkpoint-invalid"));
        verifyNoInteractions(fetchService);
        assertThat(invalidCheckpoint.credential.lastCopy).isNull();

        boolean[] cancelled = {false};
        doAnswer(invocation -> {
            cancelled[0] = true;
            return List.of();
        }).when(fetchService).discoverUserRequestArtworkIds("8", "PHPSESSID=8_secret");
        TestContext cancelledDuringFetch =
                new TestContext(task, null, () -> cancelled[0]);

        assertThatThrownBy(() -> new PixivUserRequestScheduledSourceExecutor(support)
                .discover(cancelledDuringFetch))
                .isInstanceOf(ScheduledExecutionException.class)
                .satisfies(failure -> assertThat(((ScheduledExecutionException) failure).category())
                        .isEqualTo(ScheduledFailure.Category.CANCELLED));
        assertThat(cancelledDuringFetch.credential.lastCopy).containsOnly('\0');
        assertThat(OutboundProxyOverride.isActive()).isFalse();
    }

    private List<ScheduledSourceExecutor> executors(PixivScheduledSourceSupport sourceSupport) {
        return List.of(
                new PixivUserNewScheduledSourceExecutor(sourceSupport),
                new PixivUserRequestScheduledSourceExecutor(sourceSupport),
                new PixivSearchScheduledSourceExecutor(sourceSupport),
                new PixivSeriesScheduledSourceExecutor(sourceSupport),
                new PixivMyBookmarksScheduledSourceExecutor(sourceSupport),
                new PixivFollowLatestScheduledSourceExecutor(sourceSupport),
                new PixivCollectionScheduledSourceExecutor(sourceSupport));
    }

    private ScheduledSourceExecutor executor(String sourceType) {
        return executors(support).stream()
                .filter(candidate -> candidate.sourceType().equals(sourceType))
                .findFirst()
                .orElseThrow();
    }

    private static String validDefinitionJson(String sourceType) {
        return switch (sourceType) {
            case "user-new", "user-request" ->
                    "{\"kind\":\"illust\",\"source\":{\"userId\":\"8\"},\"download\":{\"concurrent\":2}}";
            case "search" ->
                    "{\"kind\":\"illust\",\"source\":{\"word\":\"猫\",\"maxPages\":1},\"download\":{\"concurrent\":2}}";
            case "series" ->
                    "{\"kind\":\"illust\",\"source\":{\"seriesId\":\"8\"},\"download\":{\"concurrent\":2}}";
            case "my-bookmarks" ->
                    "{\"kind\":\"illust\",\"source\":{\"rest\":\"show\"},\"download\":{\"concurrent\":2}}";
            case "follow-latest" ->
                    "{\"kind\":\"illust\",\"source\":{},\"download\":{\"concurrent\":2}}";
            case "collection" ->
                    "{\"kind\":\"mixed\",\"source\":{\"collectionId\":\"8\"},\"download\":{\"concurrent\":2}}";
            default -> throw new IllegalArgumentException("unknown Pixiv source type: " + sourceType);
        };
    }

    private ScheduledTaskDefinition definition(String sourceType, String json) {
        return new ScheduledTaskDefinition(
                1L,
                sourceType,
                PixivSchedulePersistenceCodec.DEFINITION_SCHEMA,
                PixivSchedulePersistenceCodec.DEFINITION_VERSION,
                json,
                ScheduledTaskPresentation.empty());
    }

    private record InvalidDefinition(String sourceType, String json) {
    }

    private TestContext context(ScheduledTaskDefinition task, ScheduledCheckpoint checkpoint) {
        return new TestContext(task, checkpoint);
    }

    private void completeLocally(String... keys) {
        Set<String> completed = Set.of(keys);
        doAnswer(invocation -> {
            ScheduledWorkKey key = invocation.getArgument(0);
            return completed.contains(key.workType() + ":" + key.id());
        }).when(localWorkLookup).isAlreadyCompleted(any(), any());
    }

    private static final class TestContext implements ScheduledSourceContext {
        private final ScheduledTaskDefinition task;
        private final ScheduledCheckpoint checkpoint;
        private final RecordingSink sink = new RecordingSink();
        private final RecordingCredential credential = new RecordingCredential("PHPSESSID=8_secret");
        private final Set<ScheduledWorkKey> pending = new LinkedHashSet<>();
        private final ScheduledCancellation cancellation;

        private TestContext(ScheduledTaskDefinition task, ScheduledCheckpoint checkpoint) {
            this(task, checkpoint, () -> false);
        }

        private TestContext(
                ScheduledTaskDefinition task,
                ScheduledCheckpoint checkpoint,
                ScheduledCancellation cancellation) {
            this.task = task;
            this.checkpoint = checkpoint;
            this.cancellation = cancellation;
        }

        @Override
        public ScheduledCheckpoint checkpoint() {
            return checkpoint;
        }

        @Override
        public ScheduledWorkSink workSink() {
            return sink;
        }

        @Override
        public boolean isPending(ScheduledWorkKey key) {
            return pending.contains(key);
        }

        @Override
        public ScheduledTaskDefinition task() {
            return task;
        }

        @Override
        public ScheduledNetworkRoute route() {
            return ScheduledNetworkRoute.direct();
        }

        @Override
        public ScheduledCredentialHandle credential() {
            return credential;
        }

        @Override
        public ScheduledCancellation cancellation() {
            return cancellation;
        }
    }

    private static final class RecordingCredential implements ScheduledCredentialHandle {
        private final String secret;
        private char[] lastCopy;

        private RecordingCredential(String secret) {
            this.secret = secret;
        }

        @Override
        public boolean isPresent() {
            return !secret.isEmpty();
        }

        @Override
        public String reference() {
            return "credential-reference";
        }

        @Override
        public String accountKey() {
            return "8";
        }

        @Override
        public char[] copySecret() {
            lastCopy = secret.toCharArray();
            return lastCopy;
        }

        @Override
        public void close() {
        }
    }

    private static final class RecordingSink implements ScheduledWorkSink {
        private final List<ScheduledWork> submitted = new ArrayList<>();
        private final List<ScheduledWork> local = new ArrayList<>();
        private final List<String> submitSequence = new ArrayList<>();
        private RuntimeException submitFailure;
        private Runnable onDrain = () -> {};

        @Override
        public void submit(ScheduledWork work) {
            if (submitFailure != null) {
                throw submitFailure;
            }
            submitted.add(work);
            submitSequence.add(work.key().workType() + ":" + work.key().id());
        }

        @Override
        public void drain() {
            submitSequence.add("drain");
            onDrain.run();
        }

        void failSubmissionsWith(RuntimeException failure) {
            submitFailure = failure;
        }

        @Override
        public void completeLocally(ScheduledWork work, ScheduledWorkResult result) {
            assertThat(result.outcome()).isEqualTo(ScheduledWorkResult.Outcome.ALREADY_COMPLETED);
            local.add(work);
        }

        List<String> submittedKeys() {
            return keys(submitted);
        }

        List<String> localKeys() {
            return keys(local);
        }

        List<String> allKeys() {
            return keys(allWorks());
        }

        List<String> submitSequence() {
            return List.copyOf(submitSequence);
        }

        List<ScheduledWork> allWorks() {
            List<ScheduledWork> all = new ArrayList<>(local);
            all.addAll(submitted);
            return all;
        }

        private static List<String> keys(List<ScheduledWork> works) {
            return works.stream()
                    .map(work -> work.key().workType() + ":" + work.key().id())
                    .toList();
        }
    }
}
