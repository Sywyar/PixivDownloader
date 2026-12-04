package top.sywyar.pixivdownload.core.db.schema;

import top.sywyar.pixivdownload.core.db.DatabaseTarget;
import top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixCodec;
import top.sywyar.pixivdownload.plugin.api.database.migration.MigrationSchema;
import top.sywyar.pixivdownload.plugin.api.database.migration.MigrationSnapshot;
import top.sywyar.pixivdownload.plugin.api.schema.ColumnSpec;
import top.sywyar.pixivdownload.plugin.api.schema.TableSpec;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Query;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.Operator.*;

/** Read-only check for stored path tokens in columns owned by an absent or newer component. */
final class AdditionalPathReferences {
    private AdditionalPathReferences() {}

    static void retain(Connection connection, DatabaseTarget target, ManagedDatabaseSchema.DatabaseSchema managed,
                       Set<Long> candidates) throws SQLException {
        var physical = target.physicalSchema(managed);
        var logicalTypes = new HashMap<String, String>();
        managed.tables().forEach((name, table) -> {
            var mapped = physical.tables().get(name).columns();
            for (int i = 0; i < mapped.size(); i++) logicalTypes.put(mapped.get(i).type(), table.columns().get(i).type());
        });
        for (var table : target.readSchema(connection).values()) {
            var known = managed.tables().get(table.name());
            var names = new HashSet<String>();
            if (known != null) known.columns().forEach(c -> names.add(c.name()));
            var text = table.columns().stream().filter(c -> !names.contains(c.name()) && "TEXT".equals(logicalTypes.getOrDefault(c.type(), "TEXT")))
                    .map(ManagedDatabaseSchema.ColumnSpec::name).toList();
            if (text.isEmpty()) continue;

            // Use the provider's query API with only its observed key and text columns. Never modify the extra table.
            var projection = new ArrayList<ColumnSpec>();
            for (var c : table.columns()) {
                if (c.primaryKeyPosition() != 0 || text.contains(c.name())) {
                    // Read nonstandard types (including text with a different collation) through a text cast.
                    String type = logicalTypes.getOrDefault(c.type(), "TEXT");
                    projection.add(new ColumnSpec(c.name(), type, c.notNull(), null, c.primaryKeyPosition()));
                }
            }
            MigrationSchema scope;
            try {
                scope = new MigrationSchema(MigrationSnapshot.FORMAT_VERSION,
                        List.of(new TableSpec(table.name(), projection, List.of())), List.of(), List.of());
            } catch (IllegalArgumentException unsupported) {
                // A table outside the relational contract cannot be inspected safely.
                candidates.clear();
                return;
            }
            try (var session = target.storageSession(connection, scope)) {
                for (String name : text) {
                    var field = call(TEXT, column(table.name(), name));
                    var first = call(SUBSTRING, field, value(2), value(1));
                    var token = call(AND, call(EQUAL, call(SUBSTRING, field, value(1), value(1)), value("{")),
                            call(GREATER_EQUAL, first, value("0")), call(LESS_EQUAL, first, value("9")));
                    session.scan(new Query(table.name(), Map.of("path_value", field), token,
                            List.of(), List.of(), Integer.MAX_VALUE, 0), row -> {
                        candidates.remove(PathPrefixCodec.storedPrefixId((String) row.get("path_value")));
                        return !candidates.isEmpty();
                    });
                    if (candidates.isEmpty()) return;
                }
            }
        }
    }
}
