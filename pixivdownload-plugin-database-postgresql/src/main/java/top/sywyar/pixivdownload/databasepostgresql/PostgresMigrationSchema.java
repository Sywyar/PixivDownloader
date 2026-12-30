package top.sywyar.pixivdownload.databasepostgresql;

import top.sywyar.pixivdownload.plugin.api.database.migration.jdbc.PhysicalDatabaseSchema;
import top.sywyar.pixivdownload.plugin.api.database.migration.jdbc.JdbcSchemaCheck;

import top.sywyar.pixivdownload.plugin.api.schema.ColumnSpec;
import top.sywyar.pixivdownload.plugin.api.schema.IndexOrigin;
import top.sywyar.pixivdownload.plugin.api.schema.SchemaContribution;
import top.sywyar.pixivdownload.plugin.api.schema.TableSpec;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 将已有宿主 schema 声明映射为 PostgreSQL 的物理结构，不管理连接或事务。 */
final class PostgresMigrationSchema {
    private PostgresMigrationSchema() {}

    static void validate(List<SchemaContribution> contributions, PhysicalDatabaseSchema.DatabaseSchema schema) {
        // 先完整验证，再执行任何 DDL，避免不受支持的声明留下部分新表。
        for (var table : schema.tables().values()) {
            quote(table.name());
            for (var column : table.columns()) {
                quote(column.name());
                try {
                    physicalType(column.type());
                    if (column.defaultValue() != null && !column.defaultValue().matches(
                            "(?is)NULL|[-+]?[0-9]+(?:\\.[0-9]+)?|'(?:[^']|'')*'")) {
                        throw new IllegalArgumentException();
                    }
                } catch (IllegalArgumentException failure) {
                    throw unsupported();
                }
            }
            table.indexes().forEach(index -> {
                if (index.name() != null) quote(index.name());
                index.columns().forEach(PostgresMigrationSchema::quote);
            });
        }
        for (var contribution : contributions) {
            for (var table : contribution.tables()) {
                renderCheck(table);
            }
        }
    }

    static String physicalType(String type) {
        return switch (PhysicalDatabaseSchema.normalizeType(type)) {
            case "INTEGER" -> "BIGINT";
            case "REAL" -> "DOUBLE PRECISION";
            case "TEXT" -> "TEXT";
            case "BLOB" -> "BYTEA";
            default -> throw unsupported();
        };
    }

    private static String columnType(String type) {
        String physical = physicalType(type);
        return "TEXT".equals(physical) ? "TEXT COLLATE \"C\"" : physical;
    }

    static PhysicalDatabaseSchema.DatabaseSchema physicalSchema(PhysicalDatabaseSchema.DatabaseSchema schema) {
        Map<String, PhysicalDatabaseSchema.TableSpec> tables = new LinkedHashMap<>();
        schema.tables().forEach((name, table) -> tables.put(name, new PhysicalDatabaseSchema.TableSpec(
                name, table.columns().stream().map(column -> new PhysicalDatabaseSchema.ColumnSpec(
                        column.name(), physicalType(column.type()),
                        column.notNull() || column.primaryKeyPosition() > 0,
                        generatedKey(table, column) ? "<identity:d>" : column.defaultValue(),
                        column.primaryKeyPosition())).toList(), table.indexes())));
        return new PhysicalDatabaseSchema.DatabaseSchema(tables);
    }

    private static boolean generatedKey(PhysicalDatabaseSchema.TableSpec table, PhysicalDatabaseSchema.ColumnSpec column) {
        return column.primaryKeyPosition() == 1 && column.type().equals("INTEGER") && column.defaultValue() == null
                && table.columns().stream().filter(candidate -> candidate.primaryKeyPosition() > 0).count() == 1;
    }

    static void validateConstraints(Connection connection, List<SchemaContribution> contributions) throws SQLException {
        checkConstraints(connection, contributions, false);
    }

    static void applyConstraints(Connection connection, List<SchemaContribution> contributions) throws SQLException {
        checkConstraints(connection, contributions, true);
    }

    private static void checkConstraints(Connection connection, List<SchemaContribution> contributions, boolean migrate) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT c.contype, pg_get_expr(c.conbin, c.conrelid) AS expression,
                       c.convalidated AND NOT c.connoinherit AND c.coninhcount=0 AS valid, c.conname
                FROM pg_catalog.pg_constraint c
                JOIN pg_catalog.pg_class t ON t.oid = c.conrelid
                JOIN pg_catalog.pg_namespace n ON n.oid = t.relnamespace
                WHERE n.nspname = current_schema() AND t.relname = ? AND c.contype IN ('c', 'f', 'x')
                """)) {
            for (var contribution : contributions) {
                for (var table : contribution.tables()) {
                    if (migrate && !table.previousChecks().isEmpty() && !connection.getAutoCommit()) {
                        try (var lock = connection.createStatement()) { lock.execute("LOCK TABLE " + quote(table.name()) + " IN ACCESS EXCLUSIVE MODE"); }
                    }
                    statement.setString(1, PhysicalDatabaseSchema.normalizeIdentifier(table.name()));
                    List<String> actual = new ArrayList<>();
                    String constraintName = null;
                    try (var rows = statement.executeQuery()) {
                        while (rows.next()) {
                            constraintName = rows.getString(4);
                            actual.add("c".equals(rows.getString(1)) && rows.getBoolean(3)
                                    ? rows.getString(2) : "<unsupported>");
                        }
                    }
                    String check = renderCheck(table);
                    boolean hasCheck = !check.isEmpty();
                    if (actual.size() != (hasCheck ? 1 : 0) || hasCheck && (actual.contains("<unsupported>")
                            || !canonicalCheck(connection, table, check).equals(
                                    canonicalCheck(connection, table, validateCheck(table, actual.get(0), true))))) {
                        boolean known = false;
                        if (migrate && actual.size() == 1 && !actual.contains("<unsupported>")) {
                            String previous = canonicalCheck(connection, table, validateCheck(table, actual.get(0), true));
                            for (var candidate : table.previousChecks())
                                if (previous.equals(canonicalCheck(connection, table, renderCheck(table.withCheck(candidate))))) known = true;
                        }
                        if (!known) throw new IllegalStateException("SCHEMA_MISMATCH");
                        if (connection.getAutoCommit()) throw new SQLException("STORAGE_TRANSACTION_REQUIRED", "0A000");
                        try (var inherited = connection.prepareStatement("SELECT 1 FROM pg_catalog.pg_inherits WHERE inhrelid=?::regclass OR inhparent=?::regclass")) {
                            inherited.setString(1, quote(table.name())); inherited.setString(2, quote(table.name()));
                            try (var rows = inherited.executeQuery()) { if (rows.next()) throw new IllegalStateException("SCHEMA_MISMATCH"); }
                        }
                        try (var ddl = connection.createStatement()) {
                            ddl.execute("ALTER TABLE " + quote(table.name()) + " DROP CONSTRAINT " + quote(constraintName));
                            ddl.execute("ALTER TABLE " + quote(table.name()) + " ADD CONSTRAINT " + quote(constraintName) + " CHECK (" + check + ")");
                        } catch (SQLException failure) {
                            throw new SQLException("STORAGE_CHECK_MIGRATION_FAILED", failure.getSQLState());
                        }
                    }
                }
            }
        }
    }

    private static String canonicalCheck(Connection connection, TableSpec table, String expression) throws SQLException {
        // 两侧都经规划器规范化，统一 IN 数组的常量折叠；只读核验不创建临时表。
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("EXPLAIN (VERBOSE, COSTS OFF) SELECT "
                     + expression + " FROM ONLY " + quote(table.name()))) {
            while (rows.next()) {
                String line = rows.getString(1).stripLeading();
                if (line.startsWith("Output: ")) return line.substring("Output: ".length());
            }
        }
        throw new SQLException("SCHEMA_CHECK_UNAVAILABLE");
    }

    static String renderCheck(TableSpec table) {
        return JdbcSchemaCheck.render(table, text -> text + " !~ '[^0-9a-f]'");
    }

    private static String validateCheck(TableSpec table, String expression, boolean stored) {
        Set<String> identifiers = new HashSet<>(List.of("and", "or", "not", "in", "is", "null", "length", "trim"));
        if (stored) identifiers.addAll(List.of("any", "array", "btrim", "both", "from", "text", "bigint", "double", "precision"));
        table.columns().forEach(column -> identifiers.add(PhysicalDatabaseSchema.normalizeIdentifier(column.name())));
        var tokens = java.util.regex.Pattern.compile(
                "\\s+|'(?:[^']|'')*'|\"[a-z_][a-z0-9_]*\"|[a-zA-Z_][a-zA-Z0-9_]*|[0-9]+(?:\\.[0-9]+)?|!~|<>|<=|>=|::|[()\\[\\]=<>+,-]").matcher(expression);
        int end = 0;
        String previous = "";
        while (tokens.find()) {
            String token = tokens.group();
            boolean identifier = Character.isLetter(token.charAt(0)) || token.charAt(0) == '_' || token.charAt(0) == '"';
            String name = token.replace("\"", "").toLowerCase(java.util.Locale.ROOT);
            boolean call = expression.substring(tokens.end()).stripLeading().startsWith("(");
            if (tokens.start() != end || identifier && (!identifiers.contains(name)
                    || call && (token.startsWith("\"") || !Set.of("and", "or", "not", "in", "any", "length", "trim", "btrim").contains(name)))
                    || previous.equals("::") && !token.isBlank() && !Set.of("text", "bigint", "double").contains(token)
                    || token.equals("-") && expression.startsWith("--", tokens.start())
                    || !stored && (token.equals("::") || token.equals("[") || token.equals("]") || token.startsWith("\""))) {
                throw unsupported();
            }
            end = tokens.end();
            if (!token.isBlank()) previous = token;
        }
        if (end != expression.length()) throw unsupported();
        return expression;
    }

    static String renderCreateTable(TableSpec table) {
        var primary = table.columns().stream().filter(column -> column.primaryKeyPosition() > 0)
                .sorted(Comparator.comparingInt(ColumnSpec::primaryKeyPosition)).toList();
        List<String> parts = new ArrayList<>();
        for (var column : table.columns()) {
            String part = quote(column.name()) + " " + columnType(column.type());
            // SQLite 的单列 INTEGER PRIMARY KEY 即使没有 AUTOINCREMENT 也能生成键。
            if (primary.size() == 1 && column.primaryKeyPosition() == 1
                    && "INTEGER".equalsIgnoreCase(column.type()) && column.defaultValue() == null) {
                part += " GENERATED BY DEFAULT AS IDENTITY";
            }
            if (column.notNull()) part += " NOT NULL";
            if (column.defaultValue() != null) part += " DEFAULT " + column.defaultValue();
            parts.add(part);
        }
        if (!primary.isEmpty()) {
            parts.add("PRIMARY KEY (" + String.join(", ",
                    primary.stream().map(column -> quote(column.name())).toList()) + ")");
        }
        for (var index : table.indexes()) {
            if (index.origin() == IndexOrigin.UNIQUE_CONSTRAINT) {
                parts.add("UNIQUE (" + String.join(", ", index.columns().stream()
                        .map(PostgresMigrationSchema::quote).toList()) + ")");
            }
        }
        String check = renderCheck(table);
        if (!check.isEmpty()) {
            parts.add("CHECK (" + check + ")");
        }
        return "CREATE TABLE IF NOT EXISTS " + quote(table.name()) + " (" + String.join(", ", parts) + ")";
    }

    static String renderAddColumn(String table, PhysicalDatabaseSchema.ColumnSpec column) {
        return "ALTER TABLE " + quote(table) + " ADD COLUMN " + quote(column.name())
                + " " + columnType(column.type()) + (column.notNull() ? " NOT NULL" : "")
                + (column.defaultValue() == null ? "" : " DEFAULT " + column.defaultValue());
    }

    private record ColumnRef(String table, String name) {}

    static Map<String, PhysicalDatabaseSchema.TableSpec> readActualTables(Connection connection) throws SQLException {
        String schema = connection.getSchema();
        if (schema == null) throw new SQLException("DATABASE_PRODUCT_UNSUPPORTED", "0A000");
        var metadata = connection.getMetaData();
        String catalog = connection.getCatalog();
        String escape = metadata.getSearchStringEscape();
        String escapedSchema = metadataPattern(schema, escape);
        Map<String, List<PhysicalDatabaseSchema.ColumnSpec>> columns = new LinkedHashMap<>();
        // pgjdbc 会把视图、外表和分区表的整套列也装入内存。混合 schema 按实际表名取列。
        boolean mixed = false;
        String[] types = {"TABLE", "VIEW", "MATERIALIZED VIEW", "FOREIGN TABLE", "PARTITIONED TABLE"};
        try (var tables = metadata.getTables(catalog, escapedSchema, "%", types)) {
            while (tables.next()) {
                if ("TABLE".equals(tables.getString("TABLE_TYPE"))) {
                    columns.put(tables.getString("TABLE_NAME"), new ArrayList<>());
                } else {
                    mixed = true;
                }
            }
        }
        Map<String, PhysicalDatabaseSchema.TableSpec> result = new LinkedHashMap<>();
        if (columns.isEmpty()) return result;

        Map<ColumnRef, Integer> primary = new LinkedHashMap<>();
        try (var keys = metadata.getPrimaryKeys(catalog, schema, null)) {
            while (keys.next()) {
                var key = new ColumnRef(keys.getString("TABLE_NAME"), keys.getString("COLUMN_NAME"));
                primary.put(key, keys.getInt("KEY_SEQ"));
            }
        }
        var attributes = readAttributes(connection, schema);
        var patterns = mixed
                ? columns.keySet().stream().map(name -> metadataPattern(name, escape)).toList()
                : List.of("%");
        for (String pattern : patterns) {
            try (var cols = metadata.getColumns(catalog, escapedSchema, pattern, "%")) {
                while (cols.next()) {
                    String table = cols.getString("TABLE_NAME");
                    if (!columns.containsKey(table)) continue;
                    var key = new ColumnRef(table, cols.getString("COLUMN_NAME"));
                    String identity = attributes.get(key);
                    String type = switch (cols.getString("TYPE_NAME")) {
                        case "int8" -> "BIGINT";
                        case "float8" -> "DOUBLE PRECISION";
                        default -> "".equals(identity)
                                ? "<unsupported collation>" : cols.getString("TYPE_NAME");
                    };
                    String defaultValue = cols.getString("COLUMN_DEF");
                    if (identity != null && !identity.isEmpty()) {
                        defaultValue = "<identity:" + identity + ">";
                    } else if (defaultValue != null) {
                        defaultValue = defaultValue.replaceFirst("::(?:text|bigint|double precision)$", "");
                    }
                    columns.get(table).add(new PhysicalDatabaseSchema.ColumnSpec(key.name(), type,
                            cols.getInt("NULLABLE") == java.sql.DatabaseMetaData.columnNoNulls,
                            defaultValue, primary.getOrDefault(key, 0)));
                }
            }
        }
        var indexes = readIndexes(connection, schema);
        columns.forEach((table, specs) -> result.put(table, new PhysicalDatabaseSchema.TableSpec(
                table, specs, indexes.getOrDefault(table, List.of()))));
        return result;
    }

    private static String metadataPattern(String name, String escape) {
        return name.replace(escape, escape + escape).replace("_", escape + "_").replace("%", escape + "%");
    }

    // 仅返回自增列和排序规则不兼容的文本列。后者的 attidentity 为空字符串。
    private static Map<ColumnRef, String> readAttributes(Connection connection, String schema) throws SQLException {
        Map<ColumnRef, String> result = new LinkedHashMap<>();
        try (var statement = connection.prepareStatement("""
                SELECT t.relname, a.attname, a.attidentity
                FROM pg_catalog.pg_attribute a
                JOIN pg_catalog.pg_class t ON t.oid = a.attrelid
                JOIN pg_catalog.pg_namespace n ON n.oid = t.relnamespace
                LEFT JOIN pg_catalog.pg_collation c ON c.oid = a.attcollation
                LEFT JOIN pg_catalog.pg_namespace cn ON cn.oid = c.collnamespace
                WHERE n.nspname = ? AND t.relkind = 'r' AND NOT a.attisdropped
                  AND (a.attidentity <> '' OR (a.atttypid = 'pg_catalog.text'::regtype
                       AND NOT (cn.nspname = 'pg_catalog' AND c.collname = 'C')))
                """)) {
            statement.setString(1, schema);
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    var key = new ColumnRef(rows.getString(1), rows.getString(2));
                    result.put(key, rows.getString(3));
                }
            }
        }
        return result;
    }

    private static Map<String, List<PhysicalDatabaseSchema.IndexSpec>> readIndexes(
            Connection connection, String schema) throws SQLException {
        Map<String, List<PhysicalDatabaseSchema.IndexSpec>> result = new LinkedHashMap<>();
        String sql = """
                SELECT idx.relname, i.indisunique, c.contype, a.attname, k.ordinality,
                       i.indpred IS NOT NULL OR i.indexprs IS NOT NULL
                         OR i.indnkeyatts <> i.indnatts OR i.indoption[k.ordinality - 1] <> 0 AS special, t.relname
                FROM pg_catalog.pg_index i
                JOIN pg_catalog.pg_class t ON t.oid = i.indrelid
                JOIN pg_catalog.pg_namespace n ON n.oid = t.relnamespace
                JOIN pg_catalog.pg_class idx ON idx.oid = i.indexrelid
                LEFT JOIN pg_catalog.pg_constraint c ON c.conindid = i.indexrelid AND c.contype = 'u'
                CROSS JOIN LATERAL unnest(i.indkey) WITH ORDINALITY k(attnum, ordinality)
                LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum
                WHERE n.nspname = ? AND t.relkind = 'r' AND NOT i.indisprimary
                ORDER BY idx.relname, k.ordinality
                """;
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, schema);
            try (var rows = statement.executeQuery()) {
                String name = null;
                List<PhysicalDatabaseSchema.IndexSpec> tableIndexes = null;
                boolean unique = false;
                PhysicalDatabaseSchema.IndexOrigin origin = null;
                List<String> columns = new ArrayList<>();
                while (rows.next()) {
                    String next = rows.getString(1);
                    if (name != null && !name.equals(next)) {
                        tableIndexes.add(new PhysicalDatabaseSchema.IndexSpec(name, origin, unique, columns));
                        columns = new ArrayList<>();
                    }
                    name = next;
                    tableIndexes = result.computeIfAbsent(rows.getString(7), ignored -> new ArrayList<>());
                    unique = rows.getBoolean(2);
                    origin = "u".equals(rows.getString(3)) ? PhysicalDatabaseSchema.IndexOrigin.UNIQUE_CONSTRAINT
                            : PhysicalDatabaseSchema.IndexOrigin.CREATE_INDEX;
                    columns.add(rows.getBoolean(6) ? "<unsupported>" : rows.getString(4));
                }
                if (name != null) tableIndexes.add(new PhysicalDatabaseSchema.IndexSpec(name, origin, unique, columns));
            }
        }
        return result;
    }

    static String quote(String identifier) {
        String name = PhysicalDatabaseSchema.normalizeIdentifier(identifier);
        if (!name.matches("[a-z_][a-z0-9_]{0,62}")) throw unsupported();
        return '"' + name + '"';
    }

    private static IllegalArgumentException unsupported() {
        return new IllegalArgumentException("DATABASE_SCHEMA_UNSUPPORTED");
    }
}
