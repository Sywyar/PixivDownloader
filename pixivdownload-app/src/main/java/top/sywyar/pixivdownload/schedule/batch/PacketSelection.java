package top.sywyar.pixivdownload.schedule.batch;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import top.sywyar.pixivdownload.plugin.api.contract.InputFieldException;
import top.sywyar.pixivdownload.plugin.api.schedule.work.ScheduledWorkKey;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** A source declares the ordered item array and work identity in its own input schema. */
final class PacketSelection {
    record Layout(String array, String type, String workType, String id) {}
    final JsonNode template;
    final ArrayNode array;
    final Map<ScheduledWorkKey, JsonNode> items = new LinkedHashMap<>();
    final String group;

    PacketSelection(ObjectMapper json, Layout layout, String definition) {
        template = json.readTree(definition);
        if (!(template.at(layout.array()) instanceof ArrayNode values)) throw new InputFieldException("/definition", "invalid_value");
        array = values;
        for (var item : values) {
            var key = new ScheduledWorkKey(layout.type() == null ? layout.workType() : item.at(layout.type()).asString(null),
                    item.at(layout.id()).asString(null));
            if (items.putIfAbsent(key, item) != null) throw new InputFieldException("/definition", "invalid_value");
        }
        array.removeAll();
        group = hash(template);
    }

    String definition() {
        array.removeAll();
        items.values().forEach(array::add);
        return template.toString();
    }

    static String hash(JsonNode value) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            // Object field order has no bearing on the work or its download options.
            digest.update(canonical(value).toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var sorted = new TreeMap<String, JsonNode>();
            value.properties().forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
            var result = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            sorted.forEach((key, node) -> result.set(key, canonical(node)));
            return result;
        }
        if (value.isArray()) {
            var result = tools.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
            value.forEach(node -> result.add(canonical(node)));
            return result;
        }
        return value;
    }
}
