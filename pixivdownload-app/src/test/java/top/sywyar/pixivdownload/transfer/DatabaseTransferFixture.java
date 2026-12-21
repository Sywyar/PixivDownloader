package top.sywyar.pixivdownload.transfer;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.io.TempDir;
import top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures;
import top.sywyar.pixivdownload.migration.MigrationProcessHarness;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

abstract class DatabaseTransferFixture {
    @TempDir Path root;
    final ObjectMapper json = JsonMapper.builderWithJackson2Defaults().build();

    final Path setup(String name, String tag, int port) throws Exception {
        return setup(root.resolve(name), tag, port);
    }

    final Path setup(Path directory, String tag, int port) throws Exception {
        Files.createDirectory(directory);
        Path database = directory.resolve("main.db");
        try (var connection = DatabaseProviderTestFixtures.openConnection(database); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE tags(tag_id INTEGER PRIMARY KEY AUTOINCREMENT,name TEXT NOT NULL UNIQUE,translated_name TEXT)");
            try (var insert = connection.prepareStatement("INSERT INTO tags VALUES(9007199254740993,?,NULL)")) {
                insert.setString(1, tag); insert.executeUpdate();
            }
        }
        Path config = Files.createDirectory(directory.resolve("config")).resolve("config.yaml");
        Files.writeString(config, "database.provider: database-sqlite\ndatabase.engine: sqlite\ndatabase.jdbc-url: "
                + json.writeValueAsString("jdbc:sqlite:" + database) + "\nserver.port: " + port + "\n");
        return directory;
    }

    final String privateStore(Path directory, long time) throws Exception {
        Path data = Files.createDirectories(directory.resolve("data"));
        String identity = UUID.randomUUID().toString();
        Files.writeString(data.resolve("install_identity.txt"), identity);
        Path file = Files.createDirectory(data.resolve("pixiv-batch-downloader-import")).resolve("plugin.db");
        try (var connection = DatabaseProviderTestFixtures.openConnection(file); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE imported_works(work_type TEXT NOT NULL,work_id INTEGER NOT NULL,imported_at INTEGER NOT NULL,PRIMARY KEY(work_type,work_id))");
            sql.execute("INSERT INTO imported_works VALUES('NOVEL',9007199254740993," + time + ")");
        }
        return identity;
    }

    final void exportOnce(Path archives, String name, Path archive, java.util.concurrent.Callable<Path> createSource) throws Exception {
        synchronized (archives) {
            Path original = archives.resolve(name + ".pdbackup");
            if (Files.notExists(original)) {
                assertRun(createSource.call(), "export", archive);
                Files.move(archive, original);
            }
            Files.copy(original, archive);
        }
    }

    final void assertRun(Path directory, String action, Path archive, String... mappedPaths) throws Exception {
        var arguments = new ArrayList<>(List.of(action, archive.toString(), directory.resolve("preview.json").toString()));
        arguments.addAll(List.of(mappedPaths));
        int exit = MigrationProcessHarness.run(directory, DatabaseTransferTestEntry.class, action, arguments.toArray(String[]::new));
        String log = Files.readString(directory.resolve(action + ".log"));
        assertThat(exit).as(log).isZero();
        assertThat(log.lines()).contains("Database transfer checked " + action);
    }

    final String tag(Path file) throws Exception {
        try (var connection = DatabaseProviderTestFixtures.openExisting(file); var sql = connection.createStatement();
             var row = sql.executeQuery("SELECT name FROM tags WHERE tag_id=9007199254740993")) {
            assertThat(row.next()).isTrue(); return row.getString(1);
        }
    }
}
