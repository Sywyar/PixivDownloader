package top.sywyar.pixivdownload.transfer;

import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures;
import top.sywyar.pixivdownload.core.db.PostgresTestDatabase;

import java.nio.file.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

@DisplayName("环境归档在真实 PostgreSQL 主私库间跨进程恢复")
@org.junit.jupiter.api.Tag("postgres")
@EnabledIfEnvironmentVariable(named = "PIXIV_TEST_POSTGRES_URL", matches = ".+")
@org.junit.jupiter.api.Tag("process")
class PostgresTransferProcessTest extends DatabaseTransferFixture {
    @org.junit.jupiter.api.io.TempDir static Path archives;
    private static final String OWNER = "pixiv-batch-downloader-import";
    private static final long ID = 9007199254740993L;

    @Test @DisplayName("SQLite 归档迁入 PostgreSQL 后再导出，恢复到另一 PostgreSQL 及已有 SQLite 并保留备份")
    void roundTripsMainAndPrivateStores() throws Exception {
        Path source = sqlite(root.resolve("source"), "归档 🌸", 123);
        Path restored = sqlite(root.resolve("restored"), "old", 999);
        Path archive = root.resolve("sqlite.pdbackup"), exported = root.resolve("postgres.pdbackup");
        assertRun(source, "export", archive);
        try (var first = new PostgresTestDatabase(); var second = new PostgresTestDatabase()) {
            Path pg = postgres("postgres", first), pgCopy = postgres("postgres-copy", second);
            var jdbc = new JdbcTemplate(first.pool());
            var secondJdbc = new JdbcTemplate(second.pool());
            try {
                byte[] config = Files.readAllBytes(pg.resolve("config/config.yaml"));
                assertRun(pg, "preview", archive);
                JsonNode preview = json.readTree(pg.resolve("preview.json").toFile());
                assertThat(preview.path("databaseFailure").asString()).isEmpty();
                assertThat(preview.path("databases")).hasSize(2);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_schema=current_schema()", Integer.class)).isZero();
                assertThat(pg.resolve("data/install_identity.txt")).doesNotExist();
                assertThat(pg.resolve("config/credentials")).doesNotExist();
                assertThat(Files.readAllBytes(pg.resolve("config/config.yaml"))).isEqualTo(config);
                restore(pg, archive);
                assertPostgres(jdbc, pg);
                assertThat(Files.readString(pg.resolve("data/install_identity.txt")))
                        .isNotEqualTo(Files.readString(source.resolve("data/install_identity.txt")));
                assertRun(pg, "export", exported);
                restore(pgCopy, exported);
                assertPostgres(secondJdbc, pgCopy);
                assertThat(Files.readString(pgCopy.resolve("data/install_identity.txt")))
                        .isNotEqualTo(Files.readString(pg.resolve("data/install_identity.txt")));
                String restoredIdentity = Files.readString(restored.resolve("data/install_identity.txt"));
                restore(restored, exported);
                assertThat(Files.readString(restored.resolve("data/install_identity.txt"))).isEqualTo(restoredIdentity);
                assertSqlite(restored.resolve("main.db"), "SELECT name FROM tags", "归档 🌸");
                assertSqlite(restored.resolve("data/" + OWNER + "/plugin.db"), "SELECT imported_at FROM imported_works", "123");
                Path backup = restored.resolve("data/environment-transfers").resolve(job(restored).path("id").asString()).resolve("database-backups");
                assertSqlite(backup.resolve("host.backup"), "SELECT name FROM tags", "old");
                assertSqlite(backup.resolve(OWNER + ".backup"), "SELECT imported_at FROM imported_works", "999");
                assertPostgres(jdbc, pg);
                assertSqlite(source.resolve("main.db"), "SELECT name FROM tags", "归档 🌸");
                try (var connection = DatabaseProviderTestFixtures.openExisting(restored.resolve("main.db")); var sql = connection.createStatement()) {
                    sql.execute("INSERT INTO tags(name) VALUES('after restore')");
                    try (var row = sql.executeQuery("SELECT tag_id FROM tags WHERE name='after restore'")) {
                        assertThat(row.next()).isTrue();
                        assertThat(row.getLong(1)).isGreaterThan(ID);
                    }
                }
            } finally {
                cleanupPrivate(jdbc, pg);
                cleanupPrivate(secondJdbc, pgCopy);
            }
        }
    }

    @Test @DisplayName("不支持替换的非空 PostgreSQL 在预览时拒绝，原数据与配置不变")
    void rejectsNonemptyTarget() throws Exception {
        Path archive = rejectionArchive();
        try (var database = new PostgresTestDatabase()) {
            Path target = postgres("target", database);
            var jdbc = new JdbcTemplate(database.pool());
            jdbc.execute("CREATE TABLE retained(id bigint PRIMARY KEY, value text)");
            jdbc.update("INSERT INTO retained VALUES(1, 'keep me')");
            byte[] before = Files.readAllBytes(target.resolve("config/config.yaml"));
            assertRun(target, "preview", archive);
            assertThat(json.readTree(target.resolve("preview.json").toFile()).path("databaseFailure").asString()).isNotEmpty();
            assertThat(jdbc.queryForObject("SELECT value FROM retained", String.class)).isEqualTo("keep me");
            assertThat(Files.readAllBytes(target.resolve("config/config.yaml"))).isEqualTo(before);
            assertThat(target.resolve("data/environment-transfers/pending.json")).doesNotExist();
            assertThat(target.resolve("config/credentials")).doesNotExist();
        }
    }

    @Test @DisplayName("确认后 PostgreSQL 空目标被写入时拒绝导入，不覆盖并发数据")
    void rejectsTargetChangedAfterConfirmation() throws Exception {
        Path archive = rejectionArchive();
        try (var database = new PostgresTestDatabase()) {
            Path target = postgres("target", database);
            var jdbc = new JdbcTemplate(database.pool());
            try {
                assertRun(target, "prepare", archive);
                byte[] config = Files.readAllBytes(target.resolve("config/config.yaml"));
                jdbc.execute("CREATE TABLE concurrent_write(id bigint PRIMARY KEY)");
                jdbc.update("INSERT INTO concurrent_write VALUES(73)");
                assertRun(target, "run", archive);
                assertThat(job(target).path("status").asString()).isEqualTo("FAILED");
                assertThat(jdbc.queryForObject("SELECT id FROM concurrent_write", Long.class)).isEqualTo(73);
                assertThat(Files.readAllBytes(target.resolve("config/config.yaml"))).isEqualTo(config);
                assertThat(privateSchemas(jdbc, target)).isEmpty();
            } finally { cleanupPrivate(jdbc, target); }
        }
    }

    private void assertPostgres(JdbcTemplate jdbc, Path directory) throws Exception {
        assertThat(jdbc.queryForObject("SELECT name FROM tags WHERE tag_id=" + ID, String.class)).isEqualTo("归档 🌸");
        assertThat(jdbc.queryForObject("SELECT translated_name FROM tags WHERE tag_id=" + ID, String.class)).isNull();
        List<String> schemas = privateSchemas(jdbc, directory);
        assertThat(schemas).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT work_id FROM " + schemas.get(0) + ".imported_works", Long.class)).isEqualTo(ID);
        assertThat(jdbc.queryForObject("SELECT imported_at FROM " + schemas.get(0) + ".imported_works", Long.class)).isEqualTo(123);
    }

    private List<String> privateSchemas(JdbcTemplate jdbc, Path directory) throws Exception {
        Path identity = directory.resolve("data/install_identity.txt");
        if (!Files.exists(identity)) return List.of();
        return jdbc.queryForList("SELECT nspname FROM pg_namespace WHERE obj_description(oid,'pg_namespace') LIKE ?",
                String.class, "pixivdownload/private/" + Files.readString(identity).trim() + "/%");
    }

    private void cleanupPrivate(JdbcTemplate jdbc, Path directory) throws Exception {
        for (String schema : privateSchemas(jdbc, directory)) {
            assertThat(schema).matches("pixiv_owner_[0-9a-f]{32}");
            jdbc.execute("DROP SCHEMA " + schema + " CASCADE");
            jdbc.execute("DROP ROLE " + schema);
        }
    }

    private Path postgres(String name, PostgresTestDatabase database) throws Exception {
        Path directory = Files.createDirectory(root.resolve(name));
        var properties = database.properties();
        Files.writeString(Files.createDirectory(directory.resolve("config")).resolve("config.yaml"),
                "database.provider: database-postgresql\ndatabase.engine: postgresql\ndatabase.jdbc-url: "
                        + json.writeValueAsString(properties.getJdbcUrl()) + "\ndatabase.username: "
                        + json.writeValueAsString(properties.getUsername()) + "\ndatabase.password: "
                        + json.writeValueAsString(properties.getPassword()) + "\nserver.port: 8222\n");
        return directory;
    }

    private Path rejectionArchive() throws Exception {
        Path archive = root.resolve("archive.pdbackup");
        exportOnce(archives, "source", archive, () -> sqlite(archives.resolve("source"), "source", 123));
        return archive;
    }

    private Path sqlite(Path directory, String tag, long imported) throws Exception {
        setup(directory, tag, 8111);
        privateStore(directory, imported);
        return directory;
    }

    private void assertSqlite(Path file, String query, String expected) throws Exception {
        try (var connection = DatabaseProviderTestFixtures.openExisting(file); var sql = connection.createStatement(); var row = sql.executeQuery(query)) {
            assertThat(row.next()).isTrue(); assertThat(row.getString(1)).isEqualTo(expected);
        }
    }

    private void restore(Path directory, Path archive) throws Exception {
        assertRun(directory, "prepare", archive);
        assertRun(directory, "run", archive);
        assertThat(job(directory).path("status").asString()).as("database restore status").isEqualTo("SUCCEEDED");
    }

    private JsonNode job(Path directory) throws Exception {
        return json.readTree(directory.resolve("data/environment-transfers/pending.json").toFile());
    }
}
