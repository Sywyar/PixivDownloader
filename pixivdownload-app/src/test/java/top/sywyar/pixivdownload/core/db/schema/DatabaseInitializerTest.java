package top.sywyar.pixivdownload.core.db.schema;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import top.sywyar.pixivdownload.i18n.MessageBundles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;
import top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry;
import top.sywyar.pixivdownload.plugin.registry.PluginRegistry;
import top.sywyar.pixivdownload.plugin.api.schema.SchemaContribution;
import top.sywyar.pixivdownload.plugin.api.schema.TableSpec;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static top.sywyar.pixivdownload.core.db.schema.SchemaSpecs.column;

@DisplayName("DatabaseInitializer 统一建表 / 补列 / 索引")
class DatabaseInitializerTest {

    /** 受管 schema 的期望形态：内置插件 contribution 经 DatabaseSchemaRegistry 合并的结果。 */
    private static final DatabaseSchemaRegistry REGISTRY = DatabaseSchemaRegistry.forBuiltInPlugins();

    private SingleConnectionDataSource newDataSource() {
        SingleConnectionDataSource ds = new SingleConnectionDataSource();
        ds.setDriverClassName("org.sqlite.JDBC");
        ds.setUrl("jdbc:sqlite::memory:");
        ds.setSuppressClose(true);
        return ds;
    }

    private DatabaseInitializer newInitializer(SingleConnectionDataSource ds, List<Object> events) {
        return top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.initializer(new JdbcTemplate(ds),
                REGISTRY.contributions(), REGISTRY.mergedSchema(),
                TestI18nBeans.appMessages(), events::add);
    }

    private DatabaseInitializer newInitializer(SingleConnectionDataSource ds) {
        return newInitializer(ds, new ArrayList<>());
    }

    @Test
    @DisplayName("旧外部文件表补充解析字段，原始路径和逐页记录保持不变")
    void upgradesExternalFileReferences() {
        var ds = newDataSource();
        try {
            var jdbc = new JdbcTemplate(ds);
            jdbc.execute("CREATE TABLE external_work_files(reference_id TEXT NOT NULL PRIMARY KEY,work_type TEXT NOT NULL,work_id INTEGER NOT NULL,page INTEGER NOT NULL,root_path TEXT NOT NULL,file_path TEXT NOT NULL,record_time INTEGER NOT NULL,UNIQUE(work_type,work_id,page))");
            jdbc.update("INSERT INTO external_work_files VALUES(?,?,?,?,?,?,?)", "original", "ARTWORK", 42, 0, "D:/图片", "D:/图片/42.png", 123);
            newInitializer(ds).initialize();
            newInitializer(ds).initialize();
            assertThat(jdbc.queryForMap("SELECT * FROM external_work_files")).containsEntry("file_path", "D:/图片/42.png")
                    .containsEntry("page", 0).containsEntry("record_time", 123)
                    .containsEntry("source_page", null).containsEntry("parsed_metadata", null);
        } finally { ds.destroy(); }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("全库初始化保留未知表并在中文环境输出英文差异告警")
    void warnsAboutUnknownTablesInEnglish(CapturedOutput output) throws Exception {
        var locale = Locale.getDefault();
        var ds = newDataSource();
        try {
            Locale.setDefault(Locale.SIMPLIFIED_CHINESE);
            newInitializer(ds).initialize();
            var jdbc = new JdbcTemplate(ds);
            jdbc.execute("CREATE TABLE unknown_extension(id INTEGER PRIMARY KEY)");
            jdbc.execute("INSERT INTO unknown_extension VALUES(7)");
            newInitializer(ds).initialize();
            assertThat(jdbc.queryForObject("SELECT id FROM unknown_extension", Integer.class)).isEqualTo(7);
            assertThat(output.getAll()).contains("WARN", MessageBundles.getForLog(
                    "download.db.schema.unmanaged-table", "unknown_extension"))
                    .doesNotContain(MessageBundles.get("download.db.schema.unmanaged-table", "unknown_extension"));
        } finally {
            ds.destroy();
            Locale.setDefault(locale);
        }
    }

    @Test
    @DisplayName("旧小说与系列译文升级后完整保留为未知引擎，同语言新引擎可分别保存")
    void upgradesTranslationKeysWithoutChangingExistingContent() {
        var ds = newDataSource();
        try {
            var jdbc = new JdbcTemplate(ds);
            jdbc.execute("CREATE TABLE novel_translations(novel_id INTEGER NOT NULL,lang_code TEXT NOT NULL,raw_content TEXT NOT NULL,title TEXT,description TEXT,created_time INTEGER NOT NULL,PRIMARY KEY(novel_id,lang_code))");
            jdbc.execute("CREATE TABLE novel_series_title_translations(series_id INTEGER NOT NULL,lang_code TEXT NOT NULL,title TEXT NOT NULL,description TEXT,created_time INTEGER NOT NULL,PRIMARY KEY(series_id,lang_code))");
            jdbc.execute("INSERT INTO novel_translations VALUES(7,'en','old-body','old-title','old-description',123)");
            jdbc.execute("INSERT INTO novel_series_title_translations VALUES(9,'en','old-series','old-description',123)");
            newInitializer(ds).initialize();
            newInitializer(ds).initialize();
            assertThat(jdbc.queryForMap("SELECT * FROM novel_translations")).containsEntry("engine", "unknown")
                    .containsEntry("raw_content", "old-body").containsEntry("title", "old-title").containsEntry("created_time", 123);
            assertThat(jdbc.queryForMap("SELECT * FROM novel_series_title_translations")).containsEntry("engine", "unknown")
                    .containsEntry("title", "old-series").containsEntry("description", "old-description");
            jdbc.execute("INSERT INTO novel_translations VALUES(7,'en','new-body','new-title',NULL,456,'youdao')");
            jdbc.execute("INSERT INTO novel_series_title_translations VALUES(9,'en','new-series',NULL,456,'youdao')");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM novel_translations", Integer.class)).isEqualTo(2);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM novel_series_title_translations", Integer.class)).isEqualTo(2);
        } finally { ds.destroy(); }
    }

    @Test
    @DisplayName("旧插画和小说记录补列后保留 180 字符命名规则")
    void existingRowsKeepOriginalFilenameLength() {
        SingleConnectionDataSource ds = newDataSource();
        try {
            newInitializer(ds).initialize();
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            for (String table : List.of("artworks", "novels")) {
                jdbc.execute("ALTER TABLE " + table + " DROP COLUMN file_name_max_length");
                jdbc.execute("INSERT INTO " + table + "(title,folder,count,extensions,time) VALUES('title','{0}/123',1,'txt',1)");
            }
            newInitializer(ds).initialize();
            assertThat(jdbc.queryForObject("SELECT file_name_max_length FROM artworks", Integer.class)).isEqualTo(180);
            assertThat(jdbc.queryForObject("SELECT file_name_max_length FROM novels", Integer.class)).isEqualTo(180);
        } finally {
            ds.destroy();
        }
    }

    @Test
    @DisplayName("全新库执行后应与受管 schema 完全匹配")
    void shouldCreateFreshDatabaseMatchingManagedSchema() throws Exception {
        SingleConnectionDataSource ds = newDataSource();
        try {
            newInitializer(ds).initialize();
            try (Connection c = ds.getConnection()) {
                DatabaseSchemaInspector.SchemaComparison comparison =
                        top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.compare(c, REGISTRY.mergedSchema());
                assertThat(comparison.matches())
                        .as("全新库与受管 schema 的差异：%s", comparison.details())
                        .isTrue();
            }
        } finally {
            ds.destroy();
        }
    }

    @Test
    @DisplayName("双路建库对照：生成 DDL 与旧版逐表 DDL 建出的库结构完全等价")
    void shouldProduceSameSchemaAsLegacyDdl() throws Exception {
        SingleConnectionDataSource legacyDs = newDataSource();
        SingleConnectionDataSource generatedDs = newDataSource();
        try {
            try (Connection c = legacyDs.getConnection(); Statement st = c.createStatement()) {
                for (String statement : LegacyDdlBaseline.STATEMENTS) {
                    st.executeUpdate(statement);
                }
            }
            newInitializer(generatedDs).initialize();

            Map<String, TableShape> legacy;
            Map<String, TableShape> generated;
            try (Connection c = legacyDs.getConnection()) {
                legacy = snapshotSchema(c);
            }
            try (Connection c = generatedDs.getConnection()) {
                generated = snapshotSchema(c);
            }
            assertThat(generated.keySet()).containsAll(legacy.keySet());
            var newTables = new java.util.HashSet<>(generated.keySet());
            newTables.removeAll(legacy.keySet());
            assertThat(newTables).containsExactlyInAnyOrder("work_storage_locations", "work_storage_cleanup", "novel_storage_files");
            for (Map.Entry<String, TableShape> entry : legacy.entrySet()) {
                assertThat(generated.get(entry.getKey()))
                        .as("表 %s 的结构（列序 / 索引 / AUTOINCREMENT / CHECK）应与旧版 DDL 等价", entry.getKey())
                        .isEqualTo(entry.getValue());
            }
        } finally {
            legacyDs.destroy();
            generatedDs.destroy();
        }
    }

    @Test
    @DisplayName("旧库缺列应被安全补齐，且建索引排在补列之后")
    void shouldAddMissingColumnsBeforeIndexes() throws Exception {
        SingleConnectionDataSource ds = newDataSource();
        try {
            // 最初版本的 artworks（无 R18 起的 9 个后续列），idx_artworks_series_order 依赖补列后的 series_id
            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                st.executeUpdate("CREATE TABLE artworks ("
                        + "artwork_id INTEGER PRIMARY KEY,"
                        + "title TEXT NOT NULL,"
                        + "folder TEXT NOT NULL,"
                        + "count INTEGER NOT NULL,"
                        + "extensions TEXT NOT NULL,"
                        + "time INTEGER NOT NULL UNIQUE,"
                        + "moved INTEGER DEFAULT 0,"
                        + "move_folder TEXT,"
                        + "move_time INTEGER)");
            }
            newInitializer(ds).initialize();
            try (Connection c = ds.getConnection()) {
                assertThat(columnNames(c, "artworks")).contains(
                        "r18", "is_ai", "author_id", "description", "file_name",
                        "file_author_name_id", "series_id", "series_order", "deleted");
                DatabaseSchemaInspector.SchemaComparison comparison =
                        top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.compare(c, REGISTRY.mergedSchema());
                assertThat(comparison.matches())
                        .as("旧库补列后与受管 schema 的差异：%s", comparison.details())
                        .isTrue();
            }
        } finally {
            ds.destroy();
        }
    }

    @Test
    @DisplayName("无法安全补列时启动回滚且不发布就绪，修复入口只补安全列")
    void shouldRejectUnsafeMissingColumns() throws Exception {
        SingleConnectionDataSource ds = newDataSource();
        try {
            try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
                st.executeUpdate("CREATE TABLE t (id INTEGER PRIMARY KEY)");
            }
            DatabaseSchemaRegistry registry = new DatabaseSchemaRegistry(new PluginRegistry(List.of()));
            registry.register("core", new SchemaContribution(List.of(
                    new TableSpec("t", List.of(
                            column("id", "INTEGER", false, null, 1),
                            column("required", "TEXT", true, null, 0),
                            column("optional", "TEXT", false, null, 0)
                    ), List.of())
            ), List.of(), List.of()));
            List<Object> events = new ArrayList<>();
            DatabaseInitializer initializer = top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.initializer(new JdbcTemplate(ds),
                    registry.contributions(), registry.mergedSchema(),
                    TestI18nBeans.appMessages(), events::add);

            org.assertj.core.api.Assertions.assertThatThrownBy(initializer::initialize)
                    .isInstanceOf(IllegalStateException.class);
            assertThat(events).isEmpty();
            try (Connection c = ds.getConnection()) {
                assertThat(columnNames(c, "t")).containsExactly("id");
            }
            initializer.applySchema(registry.contributions(), registry.mergedSchema());
            try (Connection c = ds.getConnection()) {
                assertThat(columnNames(c, "t"))
                        .contains("optional")
                        .doesNotContain("required");
            }
        } finally {
            ds.destroy();
        }
    }

    @Test
    @DisplayName("重复执行应幂等且每次都发布 DatabaseReadyEvent")
    void shouldBeIdempotentAndPublishReadyEvent() throws Exception {
        SingleConnectionDataSource ds = newDataSource();
        try {
            List<Object> events = new ArrayList<>();
            DatabaseInitializer initializer = newInitializer(ds, events);
            initializer.initialize();
            assertThatCode(initializer::initialize).doesNotThrowAnyException();
            assertThat(events).hasSize(2).allMatch(DatabaseReadyEvent.class::isInstance);
            try (Connection c = ds.getConnection()) {
                DatabaseSchemaInspector.SchemaComparison comparison =
                        top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.compare(c, REGISTRY.mergedSchema());
                assertThat(comparison.matches())
                        .as("重复执行后与受管 schema 的差异：%s", comparison.details())
                        .isTrue();
            }
        } finally {
            ds.destroy();
        }
    }

    @Test
    @DisplayName("AUTOINCREMENT 与单行 CHECK 必须保留原有约束")
    void shouldPreserveAutoIncrementAndCheck() throws Exception {
        SingleConnectionDataSource ds = newDataSource();
        try {
            newInitializer(ds).initialize();
            try (Connection c = ds.getConnection()) {
                assertThat(createTableSql(c, "tags")).contains("AUTOINCREMENT");
                try (var statement = c.createStatement()) {
                    statement.execute("INSERT INTO statistics(id) VALUES(1)");
                    org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                            statement.execute("INSERT INTO statistics(id) VALUES(2)"))
                            .isInstanceOf(java.sql.SQLException.class).hasMessageContaining("CHECK constraint failed");
                }
                // 非自增主键不得被「顺手」加上 AUTOINCREMENT（行为语义不同：禁止 rowid 复用）
                assertThat(createTableSql(c, "artworks")).doesNotContain("AUTOINCREMENT");
            }
        } finally {
            ds.destroy();
        }
    }

    // ── 结构快照助手 ────────────────────────────────────────────────────────────

    /**
     * 单表结构签名：列按声明序（cid 序）的归一化五元组、索引（含 UNIQUE 约束自动索引）的
     * 归一化签名集合，以及 sqlite_master 原文中 PRAGMA 不可见的 AUTOINCREMENT / CHECK 形态位。
     */
    private record TableShape(List<String> columns, List<String> indexes,
                              boolean autoIncrement, boolean hasCheck) {}

    private Map<String, TableShape> snapshotSchema(Connection connection) throws Exception {
        Map<String, String> sqlByTable = new HashMap<>();
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT name, sql FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'")) {
            while (rs.next()) {
                sqlByTable.put(rs.getString(1).toLowerCase(Locale.ROOT), rs.getString(2));
            }
        }
        Map<String, TableShape> shapes = new TreeMap<>();
        for (Map.Entry<String, String> entry : sqlByTable.entrySet()) {
            String table = entry.getKey();
            String upperSql = entry.getValue().toUpperCase(Locale.ROOT);
            List<String> columns = new ArrayList<>();
            try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(
                    "PRAGMA table_info(\"" + table + "\")")) {
                while (rs.next()) {
                    columns.add(String.join("|",
                            rs.getString("name").toLowerCase(Locale.ROOT),
                            rs.getString("type").toUpperCase(Locale.ROOT),
                            String.valueOf(rs.getInt("notnull")),
                            String.valueOf(ManagedDatabaseSchema.normalizeDefault(rs.getString("dflt_value"))),
                            String.valueOf(rs.getInt("pk"))));
                }
            }
            List<String> indexes = new ArrayList<>();
            try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(
                    "PRAGMA index_list(\"" + table + "\")")) {
                while (rs.next()) {
                    String indexName = rs.getString("name").toLowerCase(Locale.ROOT);
                    StringBuilder signature = new StringBuilder(indexName)
                            .append('|').append(rs.getInt("unique"))
                            .append('|').append(rs.getString("origin"));
                    try (Statement st2 = connection.createStatement(); ResultSet cols = st2.executeQuery(
                            "PRAGMA index_info(\"" + indexName + "\")")) {
                        while (cols.next()) {
                            signature.append('|').append(cols.getString("name").toLowerCase(Locale.ROOT));
                        }
                    }
                    indexes.add(signature.toString());
                }
            }
            indexes.sort(String::compareTo);
            shapes.put(table, new TableShape(columns, indexes,
                    upperSql.contains("AUTOINCREMENT"), upperSql.contains("CHECK")));
        }
        return shapes;
    }

    private List<String> columnNames(Connection connection, String table) throws Exception {
        List<String> names = new ArrayList<>();
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(
                "PRAGMA table_info(\"" + table + "\")")) {
            while (rs.next()) {
                names.add(rs.getString("name").toLowerCase(Locale.ROOT));
            }
        }
        return names;
    }

    private String createTableSql(Connection connection, String table) throws Exception {
        try (var ps = connection.prepareStatement(
                "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : "";
            }
        }
    }
}
