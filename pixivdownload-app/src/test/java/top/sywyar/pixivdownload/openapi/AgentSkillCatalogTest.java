package top.sywyar.pixivdownload.openapi;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.web.AcquisitionCredentialResolver;
import top.sywyar.pixivdownload.core.web.AcquisitionCredentialsFilter;
import top.sywyar.pixivdownload.plugin.PluginTestProvenance;
import top.sywyar.pixivdownload.plugin.runtime.PluginRuntimeManager;
import top.sywyar.pixivdownload.plugin.runtime.install.verify.PluginPackageReader;
import top.sywyar.pixivdownload.testsupport.TestDirectoryCleanup;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 校验随源码发布的 Agent skill 中写明的接口与权限仍然存在。
 * <p>
 * 需要装入的插件由 skill 自身推出：权限 ID 的 owner 即插件 ID，再补齐其必需依赖。owner 不是 app 测试登记的
 * 官方插件时直接失败；插件已登记但 classes 尚未构建时，与其它外置插件启动测试一样跳过。
 */
@SpringBootTest(properties = {
        "database.provider=database-sqlite",
        "database.jdbc-url=jdbc:sqlite:target/test-runtime/data/agent-skill.db",
        "pixivdownload.config-dir=target/test-runtime/config",
        "pixivdownload.state-dir=target/test-runtime/state",
        "pixivdownload.data-dir=target/test-runtime/data",
        "pixivdownload.plugins-dir=target/test-runtime/plugins-agent-skill",
        "setup.browser.auto-open=false",
        "update.auto-check=false"
})
@ContextConfiguration(initializers = PluginTestProvenance.VerifiedLocalPluginBootstrapInitializer.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIf("pluginsStaged")
@DisplayName("Agent skill 与完整接口目录")
class AgentSkillCatalogTest {

    private static final Path PLUGINS_DIR = Path.of("target/test-runtime/plugins-agent-skill");
    private static final boolean STAGED = stagePlugins();
    private static final List<String> LANGUAGES = List.of("zh-CN", "en-US", "zh-Hant", "ja-JP", "ko-KR");

    static {
        if (STAGED) {
            System.setProperty(RuntimeFiles.CONFIG_DIR_PROPERTY, "target/test-runtime/config");
            System.setProperty(RuntimeFiles.STATE_DIR_PROPERTY, "target/test-runtime/state");
            System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, "target/test-runtime/data");
            System.setProperty(RuntimeFiles.PLUGINS_DIR_PROPERTY, PLUGINS_DIR.toString());
        }
    }

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private PluginRuntimeManager pluginRuntimeManager;

    @SuppressWarnings("unused")
    static boolean pluginsStaged() {
        return STAGED;
    }

    @AfterAll
    void releasePlugins() throws IOException {
        pluginRuntimeManager.shutdown();
        TestDirectoryCleanup.delete(PLUGINS_DIR);
        System.clearProperty(RuntimeFiles.CONFIG_DIR_PROPERTY);
        System.clearProperty(RuntimeFiles.STATE_DIR_PROPERTY);
        System.clearProperty(RuntimeFiles.DATA_DIR_PROPERTY);
        System.clearProperty(RuntimeFiles.PLUGINS_DIR_PROPERTY);
    }

    @Test
    @DisplayName("skill 引用的操作、路径、接口组与权限都能在装入相关插件后的目录中找到")
    void referencesResolveInCatalog() throws Exception {
        AgentSkillDocument skill = AgentSkillDocument.load();
        JsonNode catalog = catalog("en-US");
        Map<String, Set<String>> operations = operations(catalog.path("paths"));
        Set<String> permissions = new HashSet<>();
        collectPermissions(catalog, false, permissions);

        List<String> unresolved = new ArrayList<>();
        for (AgentSkillDocument.ApiReference reference : skill.apiReferences()) {
            String path = AgentSkillDocument.normalize(reference.path());
            boolean found;
            if (reference.family()) {
                found = operations.keySet().stream().anyMatch(candidate -> candidate.startsWith(path));
            } else if (reference.method() != null) {
                found = operations.getOrDefault(path, Set.of()).contains(reference.method().toLowerCase(Locale.ROOT));
            } else {
                found = operations.containsKey(path);
            }
            if (!found) unresolved.add(reference.toString());
        }
        for (String permission : skill.permissions()) {
            if (!permissions.contains(permission)) unresolved.add(permission);
        }

        assertThat(skill.apiReferences()).isNotEmpty();
        assertThat(skill.permissions()).isNotEmpty();
        assertThat(unresolved).as("Agent skill references missing from /api/openapi.json").isEmpty();
    }

    @Test
    @DisplayName("响应、模型和字段在每种语言都有说明，不以状态短语代替")
    void documentsResponsesAndModels() throws Exception {
        List<String> undocumented = new ArrayList<>();
        for (String language : LANGUAGES) {
            JsonNode catalog = catalog(language);
            for (var schema : catalog.path("components").path("schemas").properties()) for (var field : schema.getValue().path("properties").properties()) {
                // 引用其它模型的字段由该模型的字段说明承接。
                boolean reference = List.of("$ref", "allOf", "anyOf", "oneOf").stream().anyMatch(field.getValue()::has);
                if (!reference && field.getValue().path("description").asString("").isBlank())
                    undocumented.add(language + " " + schema.getKey() + "." + field.getKey());
            }
            for (var path : catalog.path("paths").properties()) for (var operation : path.getValue().properties())
                for (var response : operation.getValue().path("responses").properties()) {
                    String description = response.getValue().path("description").asString("");
                    var status = org.springframework.http.HttpStatus.resolve(Integer.parseInt(response.getKey()));
                    if (description.isBlank() || status != null && description.equalsIgnoreCase(status.getReasonPhrase()))
                        undocumented.add(language + " " + operation.getKey() + " " + path.getKey() + " " + response.getKey());
                }
        }
        assertThat(undocumented).isEmpty();
    }

    @Test
    @DisplayName("五语言目录包含手动队列节奏、分组筛选、回执及旧队列的实际操作")
    void documentsPacketQueue() throws Exception {
        MockMvcBuilders.webAppContextSetup(context).build().perform(
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                                        "/api/download/batches/{id}", java.util.UUID.randomUUID())
                                .param("expectedCandidateRevision", "invalid"))
                .andExpect(status().isBadRequest())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.in").value("query"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.field").value("expectedCandidateRevision"));
        for (String language : LANGUAGES) {
            var api = catalog(language);
            var paths = api.path("paths");
            var pacing = paths.path("/api/batch/pacing");
            var schema = pacing.at("/get/responses/200/content/application~1json/schema");
            var fields = referencedSchema(api, schema).path("properties");
            for (String key : List.of("imageDelayMs", "pageDelayMs")) {
                assertThat(fields.path(key).path("minimum").asLong(-1)).isZero();
                assertThat(fields.path(key).path("maximum").asLong(-1)).isEqualTo(Integer.MAX_VALUE);
                assertThat(fields.path(key).path("description").asString("")).isNotBlank();
            }
            assertThat(fields.path("pageDelayMs").path("type").valueStream().map(JsonNode::asString)).contains("integer", "null");
            assertThat(pacing.at("/put/responses").propertyNames()).contains("204", "400", "403", "413", "500");
            assertThat(pacing.at("/get/x-program-permission").asString("")).isEqualTo("download-workbench:state.read");
            assertThat(pacing.at("/put/x-program-permission").asString("")).isEqualTo("download-workbench:state.write");

            String root = "/api/download/batches/";
            var receipt = paths.path(root + "queue/receipts/{submissionId}").path("get");
            assertThat(receipt.path("x-program-permission").asString("")).isEqualTo("core:batches.read");
            assertThat(receipt.path("responses").propertyNames()).contains("200", "204", "503");
            assertThat(receipt.at("/responses/200/content/application~1json/schema/$ref").asString("")).isNotBlank();
            assertThat(receipt.at("/responses/204/description").asString("")).isNotBlank();
            var lookup = paths.path(root + "queue/membership").path("post");
            assertThat(lookup.path("x-program-permission").asString("")).isEqualTo("core:batches.read");
            assertThat(lookup.path("description").asString("")).contains("200", "forEnqueue=true");
            var scope = parameter(lookup, "forEnqueue");
            assertThat(scope.path("in").asString("")).isEqualTo("query");
            assertThat(scope.path("required").asBoolean(false)).isFalse();
            assertThat(scope.at("/schema/type").asString("")).isEqualTo("boolean");
            assertThat(scope.path("description").asString("")).contains("false", "true");
            var enqueue = paths.path(root + "queue/enqueue").path("post");
            assertThat(enqueue.path("x-program-permission").asString("")).isEqualTo("core:batches.create");
            assertThat(parameter(enqueue, "expectedItems").at("/schema/minimum").asInt()).isOne();
            assertThat(enqueue.path("responses").propertyNames()).contains("200", "400", "409");
            assertThat(enqueue.at("/responses/409/content/application~1json/schema").toString())
                    .contains("batch.source-changed", "batch.source-unavailable", "batch.items-unconfirmed",
                            "batch.capacity-exceeded", "batch.preparation-busy", "batch.receipt-limit", "ReceiptLimitError");
            assertThat(enqueue.at("/responses/409/description").asString("")).contains("packetId", "receiptLimit", "autoReclaim");
            assertThat(parameter(enqueue, "expectedItems").path("description").asString("")).contains("x-packet-items");
            var clear = paths.path(root + "queue/clear-candidates").path("post");
            assertThat(clear.path("x-program-permission").asString("")).isEqualTo("core:batches.delete");
            var snapshot = parameter(clear, "expectedCandidateSnapshot");
            assertThat(snapshot.path("required").asBoolean()).isTrue();
            assertThat(snapshot.path("in").asString("")).isEqualTo("query");
            assertThat(snapshot.at("/schema/pattern").asString("")).isEqualTo("^[0-9a-f]{64}$");
            assertThat(clear.path("responses").propertyNames()).contains("200", "204", "400", "409");
            assertThat(clear.at("/responses/409/content/application~1json/schema").toString()).contains("batch.action-changed");
            verifyPacketControl(api, paths, root);
            for (var operation : List.of(receipt, enqueue)) {
                var result = referencedSchema(api, operation.at("/responses/200/content/application~1json/schema"));
                assertThat(result.at("/properties/itemCount/description").asString("")).contains("expectedItems");
            }
            var delete = paths.path(root + "{id}").path("delete");
            assertThat(delete.path("x-program-permission").asString("")).isEqualTo("core:batches.delete");
            assertThat(parameter(delete, "expectedCandidateRevision").path("description").asString("")).contains("candidateRevision");
            assertThat(delete.path("responses").propertyNames()).contains("204", "400", "404", "409");
            assertThat(delete.at("/responses/409/content/application~1json/schema").toString())
                    .contains("batch.not-idle", "batch.action-changed");
            var group = root + "groups/{id}";
            assertThat(paths.path(group).at("/delete/x-program-permission").asString("")).isEqualTo("core:batches.delete");
            assertThat(paths.path(group + "/cancel").at("/post/x-program-permission").asString("")).isEqualTo("core:batches.cancel");
            assertThat(paths.path(group + "/credentials").at("/put/x-program-permission").asString("")).isEqualTo("core:batches.credentials");
            for (var operation : List.of(paths.path(group).path("delete"), paths.path(group + "/cancel").path("post"))) {
                assertThat(operation.path("responses").propertyNames()).contains("200", "404", "409");
                assertThat(parameter(operation, "expectedMembers").at("/schema/pattern").asString("")).isEqualTo("^[0-9a-f]{64}$");
            }
            var grouped = paths.path(group + "/items").path("get");
            for (var operation : List.of(grouped, paths.path(root + "{id}/items").path("get"))) {
                assertThat(operation.path("x-program-permission").asString("")).isEqualTo("core:batches.read");
                assertThat(parameter(operation, "exportOrder").path("description").asString(""))
                        .contains("exportInfo.revision", "total", "finishedLast");
                var response = referencedSchema(api, operation.at("/responses/200/content/application~1json/schema"));
                var info = response.at("/properties/exportInfo");
                assertThat(info.path("description").asString("")).contains("exportOrder");
                var variants = info.path("anyOf");
                assertThat(variants.valueStream().anyMatch(v -> "null".equals(v.path("type").asString("")))).isTrue();
                var revision = referencedSchema(api, variants.valueStream().filter(v -> v.has("$ref")).findFirst().orElseThrow())
                        .at("/properties/revision");
                assertThat(revision.path("pattern").asString("")).isEqualTo("^[0-9a-f]{64}$");
                assertThat(revision.path("description").asString("")).contains("total");
            }
            assertThat(parameter(grouped, "category").at("/schema/enum").valueStream().map(JsonNode::asString))
                    .containsExactlyInAnyOrder("completed", "skipped", "failed", "cancelled", "paused", "active", "pending");
            var legacy = paths.path("/api/batch/legacy-queue");
            var remove = paths.path("/api/batch/legacy-queue/remove").path("post");
            for (var operation : List.of(legacy.path("get"), pacing.path("get"), receipt, grouped,
                    paths.path(root + "groups").path("get"), paths.path(group + "/packets").path("get"))) {
                assertThat(operation.at("/responses/200/headers/Cache-Control/schema/enum").valueStream().map(JsonNode::asString))
                        .containsExactly("no-store");
            }
            var page = referencedSchema(api, legacy.at("/get/responses/200/content/application~1json/schema"));
            assertThat(page.at("/properties/items/items/type").asString("")).as(language).isEqualTo("object");
            for (var operation : List.of(legacy.path("get"), remove, legacy.path("delete"))) {
                var response = referencedSchema(api, operation.at("/responses/200/content/application~1json/schema"));
                assertThat(response.path("properties").propertyNames()).contains("fingerprint", "total");
                assertThat(operation.has("x-program-permission")).isFalse();
            }
            assertThat(parameter(legacy.path("get"), "limit").at("/schema/maximum").asInt()).isEqualTo(200);
            var removal = referencedSchema(api, remove.at("/requestBody/content/application~1json/schema"));
            assertThat(removal.path("required").valueStream().map(JsonNode::asString)).contains("fingerprint", "keys");
            var key = referencedSchema(api, removal.at("/properties/keys/items"));
            assertThat(key.path("required").valueStream().map(JsonNode::asString)).contains("kind", "id");
            assertThat(remove.path("description").asString("")).contains("fingerprint", "keys").doesNotContain("offset", "limit");
            assertThat(parameter(legacy.path("delete"), "fingerprint").path("required").asBoolean()).isTrue();
            assertThat(legacy.at("/delete/description").asString("")).contains("fingerprint").doesNotContain("offset", "limit");
            for (var operation : List.of(remove, legacy.path("delete"))) {
                assertThat(operation.path("responses").propertyNames()).contains("200", "400", "403", "409", "500");
            }
        }
    }

    private static void verifyPacketControl(JsonNode api, JsonNode paths, String root) {
        var submit = paths.path(root + "queue/submit").path("post");
        var submission = referencedSchema(api, submit.at("/requestBody/content/application~1json/schema"));
        assertThat(submission.at("/properties/requireAll/description").asString("")).contains("candidates");
        assertThat(submit.at("/responses/409/description").asString("")).contains("batch.action-changed");
        assertThat(submit.path("x-program-permission").asString("")).isEqualTo("core:batches.queue");
        for (String path : List.of("/api/download/batches", root + "groups")) {
            var queue = referencedSchema(api, paths.path(path).at("/get/responses/200/content/application~1json/schema"));
            assertThat(queue.at("/properties/submittedSnapshot/pattern").asString("")).isEqualTo("^[0-9a-f]{64}$");
            assertThat(queue.at("/properties/submittedSnapshot/description").asString("")).contains("expectedSubmittedSnapshot");
            var attention = referencedSchema(api, queue.at("/properties/attention"));
            assertThat(attention.at("/properties/retryNeedsCredentials/type").asString("")).isEqualTo("boolean");
            assertThat(attention.at("/properties/retryNeedsCredentials/description").asString("")).contains("queue/retry");
            for (String field : List.of("failedWorks", "failedPackets"))
                assertThat(attention.at("/properties/" + field + "/description").asString("")).contains("retryNeedsCredentials");
        }
        var groups = referencedSchema(api, paths.path(root + "groups").at("/get/responses/200/content/application~1json/schema"));
        var row = referencedSchema(api, groups.at("/properties/rows/items"));
        assertThat(row.at("/properties/retryableFailed/type").asString("")).isEqualTo("integer");
        assertThat(row.at("/properties/needsCredentials/type").asString("")).isEqualTo("boolean");
        assertThat(row.at("/properties/failed/description").asString("")).contains("retryableFailed");
        var retry = paths.path(root + "queue/retry").path("post");
        assertThat(retry.path("x-program-permission").asString("")).isEqualTo("core:batches.resume");
        assertThat(retry.at("/x-program-permissions/submit/0/field").asString("")).isEqualTo("batchSubmitPermission");
        assertThat(retry.at("/x-program-permissions/execution/keyFrom").asString("")).isEqualTo("batch#/sourceType");
        assertThat(parameter(retry, "Prefer").path("description").asString("")).contains("return=representation");
        assertThat(retry.path("responses").propertyNames()).contains("200", "204", "403", "404", "409", "500", "503");
        assertThat(retry.at("/responses/409/description").asString("")).contains("batch.credentials-required");
        var settings = paths.path(root + "queue/settings").path("put");
        assertThat(settings.path("x-program-permission").asString("")).isEqualTo("core:batches.queue");
        var update = referencedSchema(api, settings.at("/requestBody/content/application~1json/schema"));
        assertThat(update.path("properties").propertyNames()).containsExactlyInAnyOrder("concurrency", "intervalMs");
        assertThat(update.path("required").size()).isZero();
        assertThat(update.path("minProperties").asInt()).isOne();
        assertThat(update.at("/properties/concurrency/maximum").asInt()).isEqualTo(16);
        assertThat(update.at("/properties/intervalMs/maximum").asInt()).isEqualTo(3_600_000);
        Map.of("queue/retry", "batch.retry-failed", "groups/{id}/retry", "batch.retry-failed",
                "queue/enqueue", "batch.enqueue-failed", "queue/submit", "batch.submit-failed",
                "queue/settings", "batch.settings-save-failed", "groups/{id}/resume", "batch.resume-failed",
                "groups/{id}", "batch.delete-failed").forEach((route, code) -> {
            var method = switch (route) {
                case "groups/{id}" -> "delete";
                case "queue/settings" -> "put";
                default -> "post";
            };
            var responses = paths.path(root + route).path(method).path("responses");
            assertThat(responses.propertyNames()).as(route).contains("403", "500", "503");
            if (!route.equals("queue/settings")) assertThat(responses.has("409")).as(route).isTrue();
            if (!route.equals("queue/enqueue") && !route.equals("queue/settings"))
                assertThat(responses.has("404")).as(route).isTrue();
            assertThat(responses.at("/500/content/application~1json/schema").toString()).as(route).contains(code);
            assertThat(responses.at("/500/description").asString("")).as(route).contains(code);
            assertThat(responses.at("/503/content/application~1json/schema").toString()).as(route).contains("DATABASE_BUSY", "DATABASE_UNAVAILABLE");
        });
        var receipt = referencedSchema(api, retry.at("/responses/200/content/application~1json/schema"));
        assertThat(receipt.path("properties").propertyNames()).contains("applied", "skipped");
        var binding = paths.path(root + "groups/{id}/credentials").path("put");
        assertThat(binding.path("x-program-permission").asString("")).isEqualTo("core:batches.credentials");
        assertThat(binding.path("description").asString("")).contains("SUSPENDED", "PAUSED", "batch.credentials-required");
        assertThat(binding.path("responses").propertyNames()).contains("200", "400", "403", "404", "500", "503");
        assertThat(binding.at("/responses/500/content/application~1json/schema").toString()).contains("batch.credentials-save-failed");
        assertThat(binding.at("/responses/500/description").asString("")).contains("batch.credentials-save-failed");
        var clear = paths.path(root + "queue/clear-submitted").path("post");
        assertThat(clear.path("x-program-permission").asString("")).isEqualTo("core:batches.delete");
        var grant = clear.at("/x-program-permissions/submit/0");
        assertThat(grant.path("permission").asString("")).isEqualTo("core:batches.cancel");
        assertThat(grant.at("/when/keyFrom").asString("")).isEqualTo("query#/cancelActive");
        assertThat(grant.at("/when/value").asBoolean()).isTrue();
        assertThat(grant.at("/reportedIn/pointer").asString("")).isEqualTo("/programPermission");
        var snapshot = parameter(clear, "expectedSubmittedSnapshot");
        assertThat(snapshot.path("required").asBoolean()).isTrue();
        assertThat(snapshot.at("/schema/pattern").asString("")).isEqualTo("^[0-9a-f]{64}$");
        assertThat(parameter(clear, "cancelActive").path("description").asString("")).contains("core:batches.cancel");
        assertThat(clear.path("responses").propertyNames()).contains("200", "202", "400", "403", "409", "500", "503");
        assertThat(clear.at("/responses/409/content/application~1json/schema").toString()).contains("batch.action-changed", "batch.clear-active");
        for (String status : List.of("200", "202")) {
            var result = referencedSchema(api, clear.at("/responses/" + status + "/content/application~1json/schema"));
            assertThat(result.path("properties").propertyNames()).contains("cleared", "stopping");
            assertThat(result.at("/properties/stopping/items/format").asString("")).isEqualTo("uuid");
        }
        for (String path : List.of("queue/clear-candidates", "queue/clear-submitted"))
            assertThat(paths.path(root + path).at("/post/responses/500/content/application~1json/schema").toString()).contains("batch.clear-failed");
        for (String path : List.of("groups/{id}/pause", "groups/{id}/cancel", "{id}/pause", "{id}/cancel", "queue/pause", "queue/clear-submitted")) {
            var responses = paths.path(root + path).at("/post/responses");
            assertThat(responses.at("/500/content/application~1json/schema").toString()).as(path).contains("batch.stop-failed");
            assertThat(responses.at("/500/description").asString("")).contains("batch.stop-failed");
            assertThat(responses.at("/503/content/application~1json/schema").toString()).contains("DATABASE_BUSY", "DATABASE_UNAVAILABLE");
        }
    }

    private static JsonNode referencedSchema(JsonNode api, JsonNode schema) {
        String path = schema.path("$ref").asString("");
        assertThat(path).startsWith("#/components/schemas/");
        return api.at(path.substring(1));
    }

    private static JsonNode parameter(JsonNode operation, String name) {
        return operation.path("parameters").valueStream().filter(param -> name.equals(param.path("name").asString()))
                .findFirst().orElseThrow(() -> new AssertionError("Missing parameter " + name));
    }

    private JsonNode catalog(String language) throws Exception {
        return JsonMapper.shared().readTree(MockMvcBuilders.webAppContextSetup(context).build()
                .perform(get("/api/openapi.json").param("lang", language))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray());
    }

    @Test
    @DisplayName("每个接受采集凭据的操作都说明两个凭据头、省略时的行为和实际来源")
    void documentsAcquisitionCredentials() throws Exception {
        List<String> undocumented = new ArrayList<>();
        int accepting = 0;
        for (String language : LANGUAGES) {
            JsonNode catalog = catalog(language);
            String source = AcquisitionCredentialsFilter.SOURCE_HEADER;
            for (String route : List.of("/tags/suggest", "/tags/search", "/discover")) {
                var operation = catalog.path("paths").path("/api/pixiv-content" + route).path("get");
                assertThat(operation.path("x-acquisition-when-omitted").asString()).isEqualTo("none");
                assertThat(operation.path("parameters").valueStream().map(p -> p.path("name").asString()))
                        .doesNotContain(AcquisitionCredentialResolver.HEADER_NAME, AcquisitionCredentialsFilter.HEADER);
                assertThat(operation.at("/responses/200/headers").path(source).path("description").asString()).contains("supplied");
            }
            var sourceOnMissingCredential = catalog.path("paths").path("/api/pixiv-content/me")
                    .at("/get/responses/400/headers").path(source);
            assertThat(sourceOnMissingCredential.path("description").asString()).contains("supplied");
            assertThat(sourceOnMissingCredential.at("/schema/enum").valueStream().map(JsonNode::asString))
                    .containsExactly("anonymous", "default", "selected", "supplied", "task");
            for (var path : catalog.path("paths").properties()) for (var operation : path.getValue().properties()) {
                var headers = new HashMap<String, JsonNode>();
                operation.getValue().path("parameters").forEach(parameter -> {
                    if (parameter.path("name").asString("").startsWith("X-Acquisition-Credential"))
                        headers.put(parameter.path("name").asString(), parameter);
                });
                if (headers.isEmpty()) continue;
                accepting++;
                boolean described = headers.keySet().equals(Set.of(AcquisitionCredentialResolver.HEADER_NAME, AcquisitionCredentialsFilter.HEADER))
                        && headers.values().stream().allMatch(header -> !header.path("description").asString("").isBlank()
                                // 两个头只需其一，任何一个都不能单独标成必填。
                                && !header.path("required").asBoolean(false))
                        && headers.get(AcquisitionCredentialsFilter.HEADER).path("description").asString("").contains("/api/acquisition/credentials")
                        && Set.of("default", "none", "required").contains(operation.getValue().path("x-acquisition-when-omitted").asString(""))
                        && operation.getValue().path("responses").properties().stream().filter(response -> response.getKey().startsWith("2"))
                                .allMatch(response -> response.getValue().path("headers").has(AcquisitionCredentialsFilter.SOURCE_HEADER));
                if (!described) undocumented.add(language + " " + operation.getKey() + " " + path.getKey());
            }
        }
        assertThat(accepting).isPositive();
        assertThat(undocumented).isEmpty();
    }

    /** 规范化路径 → 该路径声明的 HTTP 方法（小写）。 */
    private static Map<String, Set<String>> operations(JsonNode paths) {
        Map<String, Set<String>> operations = new HashMap<>();
        for (Map.Entry<String, JsonNode> path : paths.properties()) {
            Set<String> methods = operations.computeIfAbsent(AgentSkillDocument.normalize(path.getKey()),
                    ignored -> new TreeSet<>());
            for (Map.Entry<String, JsonNode> operation : path.getValue().properties()) {
                if (operation.getValue().has("responses")) methods.add(operation.getKey());
            }
        }
        return operations;
    }

    /** 收集 {@code x-program-permission*} 扩展下出现的全部权限 ID。 */
    private static void collectPermissions(JsonNode node, boolean declared, Set<String> permissions) {
        if (node.isString()) {
            if (declared) permissions.add(node.asString());
        } else if (node.isObject()) {
            for (Map.Entry<String, JsonNode> child : node.properties()) {
                collectPermissions(child.getValue(), declared || child.getKey().startsWith("x-program-permission"),
                        permissions);
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) collectPermissions(child, declared, permissions);
        }
    }

    private static boolean stagePlugins() {
        try {
            Set<String> owners = new TreeSet<>();
            for (String permission : AgentSkillDocument.load().permissions()) {
                owners.add(permission.substring(0, permission.indexOf(':')));
            }
            owners.remove("core");
            for (String owner : owners) {
                if (System.getProperty(owner + ".plugin.classes") == null) {
                    throw new IllegalStateException("Agent skill references permissions of plugin '" + owner
                            + "', which is not registered as an official plugin for app tests");
                }
            }
            TestDirectoryCleanup.delete(PLUGINS_DIR);
            Deque<String> pending = new ArrayDeque<>(owners);
            Set<String> staged = new HashSet<>();
            while (!pending.isEmpty()) {
                String pluginId = pending.pop();
                if (!staged.add(pluginId)) continue;
                Path artifact = PluginTestProvenance.stageOfficialPlugin(PLUGINS_DIR, pluginId);
                PluginPackageReader.inspect(artifact).descriptor().dependencies().stream()
                        .filter(dependency -> !dependency.optional())
                        .forEach(dependency -> pending.push(dependency.pluginId()));
            }
            PluginTestProvenance.stageSqliteProvider(PLUGINS_DIR);
            return true;
        } catch (IOException unbuilt) {
            return false;
        }
    }
}
