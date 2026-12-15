package top.sywyar.pixivdownload.schedule.batch;

import com.networknt.schema.FailFastAssertionException;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;
import com.networknt.schema.path.PathType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import top.sywyar.pixivdownload.plugin.api.contract.InputFieldException;

/** Validates the selected source's self-contained schema before a batch is published. */
final class BatchDefinitionSchema {
    private static final SchemaRegistry SCHEMAS = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12,
            builder -> builder.schemaRegistryConfig(SchemaRegistryConfig.builder()
                    .failFast(true).pathType(PathType.JSON_POINTER).build())
                    .schemaLoader(loader -> loader.block(location -> true)));

    private BatchDefinitionSchema() {}

    static void validate(ObjectMapper json, String schema, String definition) {
        var inputSchema = json.readTree(schema);
        var packet = inputSchema instanceof tools.jackson.databind.node.ObjectNode object ? object.remove("x-packet-items") : null;
        var root = SCHEMAS.getSchema(inputSchema);
        var input = json.readTree(definition);
        var error = firstError(root, input);
        if (error == null) return;
        // 从校验器实际命中的 oneOf 定位分支，保留本地引用上下文。只有清单自身的唯一件数错误可细化。
        if (packet != null && input.isObject() && "oneOf".equals(error.getKeyword()) && error.getInstanceLocation().toString().isEmpty()) {
            var path = error.getSchemaLocation().getFragment();
            var choices = inputSchema.at(path.toString());
            var pointer = packet.path("array").asString("");
            com.networknt.schema.Error count = null;
            for (int i = 0; i < choices.size(); i++) {
                var detail = firstError(root.getSubSchema(path.append(i)), input);
                if (detail == null) throw invalid(error);
                if (pointer.equals(detail.getInstanceLocation().toString())
                        && ("minItems".equals(detail.getKeyword()) || "maxItems".equals(detail.getKeyword()))) {
                    if (count != null) throw invalid(error);
                    count = detail;
                }
            }
            if (count != null) throw invalid(count);
        }
        throw invalid(error);
    }

    private static com.networknt.schema.Error firstError(Schema schema, JsonNode input) {
        try {
            var errors = schema.validate(input);
            return errors.isEmpty() ? null : errors.getFirst();
        } catch (FailFastAssertionException failure) {
            return failure.getError();
        }
    }

    private static InputFieldException invalid(com.networknt.schema.Error error) {
        var field = error.getInstanceLocation();
        if ("required".equals(error.getKeyword()) && error.getProperty() != null)
            field = field.append(error.getProperty());
        return new InputFieldException("/definition" + field, error.getKeyword());
    }
}
