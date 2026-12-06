package com.example.pixivdownload.downloadtype.schedule;

import com.example.pixivdownload.downloadtype.ExampleDownloadPlugin;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginManagedBean;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionPlan;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledFailure;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledDiscoveryResult;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledSourceContext;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledSourceDescriptor;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledSourceExecutor;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledSourceFrontendContribution;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledSourcePresentation;
import top.sywyar.pixivdownload.plugin.api.schedule.source.ScheduledTaskDefinition;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWork;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkPresentation;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Credential-free source that discovers an ordered list of explicit work IDs. */
@PluginManagedBean
public final class ExampleScheduledSourceExecutor implements ScheduledSourceExecutor {

    public static final String SOURCE_TYPE = "example-download.ids";
    public static final String DEFINITION_SCHEMA = "example-download.schedule.definition";
    public static final String PAYLOAD_SCHEMA = "example-download.schedule.work";

    private static final String FRONTEND_MODULE_URL =
            "/example-download/example-download-schedule-sources.js";

    private final ObjectMapper objectMapper;

    public ExampleScheduledSourceExecutor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public static ScheduledSourceDescriptor descriptor() {
        return new ScheduledSourceDescriptor(
                SOURCE_TYPE,
                Set.of(),
                DEFINITION_SCHEMA,
                1,
                new ScheduledSourcePresentation(
                        ExampleDownloadPlugin.NAMESPACE,
                        "schedule.source.name",
                        "schedule.source.description",
                        "schedule",
                        "green"),
                Set.of("single-import"),
                Set.of(ExampleDownloadPlugin.TYPE),
                Set.of(),
                Set.of(),
                new ScheduledSourceFrontendContribution(
                        ScheduledSourceFrontendContribution.CURRENT_CONTRACT_VERSION,
                        FRONTEND_MODULE_URL),
                """
                {"$schema":"https://json-schema.org/draft/2020-12/schema","type":"object","additionalProperties":false,
                 "x-packet-items":{"array":"/ids","workType":"example-download","id":""},
                 "$defs":{"id":{"type":"string","pattern":"^[0-9]{1,18}$"}},
                 "properties":{"id":{"$ref":"#/$defs/id"},"ids":{"type":"array","minItems":1,
                 "uniqueItems":true,"items":{"$ref":"#/$defs/id"}}},
                 "oneOf":[{"required":["id"]},{"required":["ids"]}],"examples":[{"ids":["42","43"]}]}
                """);
    }

    @Override
    public String sourceType() {
        return SOURCE_TYPE;
    }

    @Override
    public ScheduledExecutionPlan plan(ScheduledTaskDefinition task) throws ScheduledExecutionException {
        validateTaskEnvelope(task);
        readDefinition(task.definitionJson());
        return ScheduledExecutionPlan.credentialFree(Set.of(ExampleDownloadPlugin.TYPE));
    }

    @Override
    public ScheduledDiscoveryResult discover(ScheduledSourceContext context)
            throws ScheduledExecutionException {
        validateTaskEnvelope(context.task());
        for (String id : readDefinition(context.task().definitionJson())) {
            context.cancellation().throwIfCancellationRequested();
            submit(context, new Definition(id));
        }
        return ScheduledDiscoveryResult.withoutCheckpoint();
    }

    private void submit(ScheduledSourceContext context, Definition definition) throws ScheduledExecutionException {
        String payload;
        try {
            payload = objectMapper.writeValueAsString(definition);
        } catch (JacksonException failure) {
            throw invalidDefinition("example.definition-encoding-failed");
        }
        context.workSink().submit(new ScheduledWork(
                new ScheduledWorkKey(ExampleDownloadPlugin.TYPE, definition.id()),
                PAYLOAD_SCHEMA,
                1,
                payload,
                new ScheduledWorkPresentation(
                        "Example " + definition.id(),
                        "fixture",
                        null,
                        Map.of("source", SOURCE_TYPE)),
                List.of()));
    }

    private List<String> readDefinition(String json) throws ScheduledExecutionException {
        try {
            var root = objectMapper.readTree(json);
            if (root == null || !root.isObject() || root.size() != 1) throw invalidDefinition("example.definition-id-invalid");
            if (root.has("id")) return List.of(workId(root.get("id")));
            var ids = root.path("ids");
            if (!ids.isArray() || ids.isEmpty()) throw invalidDefinition("example.definition-id-invalid");
            var ordered = new LinkedHashSet<String>();
            for (var value : ids) {
                if (!ordered.add(workId(value))) throw invalidDefinition("example.definition-id-invalid");
            }
            return List.copyOf(ordered);
        } catch (JacksonException failure) {
            throw invalidDefinition("example.definition-json-invalid");
        }
    }

    private static String workId(tools.jackson.databind.JsonNode value) throws ScheduledExecutionException {
        if (!value.isString() || !value.stringValue().matches("[0-9]{1,18}")) {
            throw invalidDefinition("example.definition-id-invalid");
        }
        return value.stringValue();
    }

    private static void validateTaskEnvelope(ScheduledTaskDefinition task)
            throws ScheduledExecutionException {
        if (!SOURCE_TYPE.equals(task.sourceType())
                || !DEFINITION_SCHEMA.equals(task.definitionSchema())
                || task.definitionVersion() != 1) {
            throw invalidDefinition("example.definition-envelope-unsupported");
        }
    }

    private static ScheduledExecutionException invalidDefinition(String code) {
        return new ScheduledExecutionException(ScheduledFailure.Category.INVALID_DEFINITION, code);
    }

    public record Definition(String id) {
    }
}
