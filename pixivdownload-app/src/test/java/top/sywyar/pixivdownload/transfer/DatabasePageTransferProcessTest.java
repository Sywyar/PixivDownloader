package top.sywyar.pixivdownload.transfer;

import org.junit.jupiter.api.*;
import top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures;
import top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixCodec;
import top.sywyar.pixivdownload.core.db.schema.CoreMigrationSchema;
import top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

@DisplayName("数据库归档的逐页文件映射")
@org.junit.jupiter.api.Tag("archive")
@Tag("process")
class DatabasePageTransferProcessTest extends DatabaseTransferFixture {
    @org.junit.jupiter.api.io.TempDir static Path archives;

    @org.junit.jupiter.api.Tag("windows")
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"pair", "shared", "single", "outside", "split", "nested", "alias", "long"})
    @DisplayName("恢复时按目标目录核验每页路径与文件的对应关系")
    void checksPageMappingsAgainstTheDestinationDirectory(String scenario) throws Exception {
        Path archive = root.resolve("pages.pdbackup");
        exportPageNames(archive, scenario);
        if (scenario.equals("alias")) Files.move(root.resolve("source"), root.resolve("disconnected-source"));
        restorePageNames(archive, scenario);
    }

    @Test
    @DisplayName("旧归档缺少逐页文件标识时仍能恢复共享引用")
    void restoresSharedReferencesFromAnArchiveWithoutPageIdentities() throws Exception {
        Path original = root.resolve("original.pdbackup"), legacy = root.resolve("legacy.pdbackup");
        exportPageNames(original, "shared");
        var archives = new top.sywyar.pixivdownload.transfer.archive.TransferArchive();
        char[] password = "fixture archive secret".toCharArray();
        try {
            var preview = archives.inspect(original, password);
            Path staged = root.resolve("entries");
            archives.extract(original, password, staged, preview);
            var entries = new ArrayList<top.sywyar.pixivdownload.transfer.archive.TransferArchive.Source>();
            for (int i = 0; i < preview.items().size(); i++) {
                var descriptor = preview.items().get(i).descriptor();
                if (descriptor.path().equals(SourcePageIdentities.ENTRY)) continue;
                Path entry = staged.resolve(Integer.toString(i));
                entries.add(new top.sywyar.pixivdownload.transfer.archive.TransferArchive.Source(descriptor, () -> Files.newInputStream(entry)));
            }
            assertThat(entries).hasSize(preview.items().size() - 1);
            archives.write(legacy, password, preview.manifest().applicationVersion(), entries);
        } finally { Arrays.fill(password, '\0'); }
        restorePageNames(legacy, "shared");
    }

    private void exportPageNames(Path archive, String scenario) throws Exception {
        // 仅恢复布局或是否保留页身份不同的用例复用原始导出，源文件留到本类执行结束。
        String group = switch (scenario) {
            case "shared" -> "shared";
            case "nested", "split" -> "library";
            default -> null;
        };
        if (group == null) {
            assertRun(pageSource(root.resolve("source"), scenario), "export", archive);
        } else {
            exportOnce(archives, group, archive, () -> pageSource(archives.resolve(group), scenario));
        }
    }

    private Path pageSource(Path directory, String scenario) throws Exception {
        Path source = setup(directory, "source", 8111);
        Path library = Files.createDirectory(source.resolve("library"));
        Path pictures = Files.createDirectory((scenario.equals("outside") ? source : library).resolve("pictures"));
        Files.writeString(source.resolve("config/config.yaml"), "download.root-folder: " + json.writeValueAsString(library + "/{artwork_id}") + "\n",
                StandardOpenOption.APPEND);
        var endpoint = DatabaseProviderTestFixtures.sqlite(source.resolve("main.db"));
        try (var conn = endpoint.openConnection()) {
            endpoint.migrationEndpoint().target().applySchema(conn, CoreMigrationSchema.create(DatabaseSchemaRegistry.forBuiltInPlugins(), true), true);
            try (var insert = conn.prepareStatement("INSERT INTO path_prefixes(id,path) VALUES(7,?)")) {
                insert.setString(1, library.resolve("pictures").toString());
                insert.executeUpdate();
            }
        }
        String upperName = scenario.equals("long") ? "A".repeat(220) + ".jpg" : "Cover.jpg";
        String lowerName = upperName.toLowerCase(Locale.ROOT);
        Path cover = Files.write(pictures.resolve(upperName), new byte[]{(byte)0xff,(byte)0xd8,(byte)0xff,11});
        var inputs = new ArrayList<>(List.of(cover));
        boolean canCreatePair = Files.notExists(pictures.resolve(lowerName));
        boolean pair = scenario.equals("pair") || scenario.equals("long");
        if (scenario.equals("alias")) Assumptions.assumeFalse(canCreatePair, "requires:case-insensitive Requires case-insensitive source");
        if (pair && canCreatePair)
            inputs.add(Files.write(pictures.resolve(lowerName), new byte[]{(byte)0xff,(byte)0xd8,(byte)0xff,22}));
        var data = new org.springframework.jdbc.datasource.SingleConnectionDataSource("jdbc:sqlite:" + source.resolve("main.db"), true);
        try {
            var db = DatabaseProviderTestFixtures.main(data);
            var config = new top.sywyar.pixivdownload.core.appconfig.DownloadConfig();
            config.setRootFolder(library + "/{artwork_id}");
            var messages = top.sywyar.pixivdownload.i18n.TestI18nBeans.appMessages();
            var codec = new PathPrefixCodec(new top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixMapper(db), config, messages);
            codec.init();
            var sql = new org.springframework.jdbc.core.JdbcTemplate(data);
            var registry = DatabaseSchemaRegistry.forBuiltInPlugins();
            var initializer = DatabaseProviderTestFixtures.initializer(sql, registry.contributions(), registry.mergedSchema(), messages, event -> {});
            var database = new top.sywyar.pixivdownload.core.db.PixivDatabase(new top.sywyar.pixivdownload.core.db.PixivMapper(db), messages, codec, initializer);
            database.init();
            var external = new top.sywyar.pixivdownload.core.asset.ExternalWorkFiles(db, codec, initializer);
            var importer = new top.sywyar.pixivdownload.core.download.LocalWorkFileImporter(
                    new top.sywyar.pixivdownload.core.download.ArtworkDownloadHistoryAdapter(database), database, external,
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(data),
                    new top.sywyar.pixivdownload.core.download.DownloadLifecycleRegistry(), (id, name) -> {},
                    new top.sywyar.pixivdownload.core.asset.DownloadDirectories(db, codec, initializer));
            assertThat(importer.importLocalFiles(new top.sywyar.pixivdownload.core.work.importing.LocalWorkFileImportRequest(
                    WorkType.ARTWORK, 42, Set.of("split", "nested").contains(scenario) ? library : pictures, inputs))).isTrue();
            for (int i = 0; i < inputs.size(); i++) {
                Path found = external.file(WorkType.ARTWORK, 42, i);
                assertThat(Files.isSameFile(found, inputs.get(i))).isTrue();
                assertThat(Files.readAllBytes(found)[3]).isEqualTo((byte)(i == 0 ? 11 : 22));
            }
            if (scenario.equals("shared") || scenario.equals("alias")) {
                Path another = scenario.equals("alias") ? pictures.resolve("cOVER.jpg") : cover;
                assertThat(Files.isSameFile(cover, another)).isTrue();
                assertThat(importer.importLocalFiles(new top.sywyar.pixivdownload.core.work.importing.LocalWorkFileImportRequest(
                        WorkType.ARTWORK, 43, pictures, List.of(another)))).isTrue();
                assertThat(Files.readAllBytes(external.file(WorkType.ARTWORK, 43, 0)))
                        .isEqualTo(Files.readAllBytes(cover));
            }
            if (scenario.equals("outside"))
                assertThat(sql.queryForObject("SELECT file_path FROM external_work_files WHERE work_id=42", String.class)).isEqualTo(cover.toString());
            // 在不区分大小写的平台上也要写入两个不同的源路径。
            if (pair && !canCreatePair) {
                sql.update("UPDATE path_prefixes SET path='/source/pictures' WHERE id=7");
                sql.update("INSERT INTO external_work_files(reference_id,work_type,work_id,page,root_path,file_path,record_time) "
                        + "SELECT 'second',work_type,work_id,1,root_path,?,record_time FROM external_work_files WHERE work_id=42", "{7}/" + lowerName);
                sql.update("UPDATE artworks SET count=2 WHERE artwork_id=42");
            }
        } finally { data.destroy(); }
        return source;
    }

    private void restorePageNames(Path archive, String scenario) throws Exception {
        Path target = setup("dest", "original", 8222);
        Path library = Files.createDirectories(target.resolve("library"));
        Path pictures = Files.createDirectory((scenario.equals("split") ? target : library).resolve("pictures"));
        boolean offline = scenario.equals("long"), pair = offline || scenario.equals("pair");
        boolean shared = scenario.equals("alias") || scenario.equals("shared");
        Path upper = pictures.resolve(offline ? "A".repeat(220) + ".jpg" : "Cover.jpg");
        Path lowerPath = pictures.resolve(upper.getFileName().toString().toLowerCase(Locale.ROOT));
        byte[] first = {(byte)0xff,(byte)0xd8,(byte)0xff,11}, second = {(byte)0xff,(byte)0xd8,(byte)0xff,22};
        Files.write(upper, first);
        boolean sensitive = Files.notExists(lowerPath);
        if (offline) Files.delete(upper);
        else if (sensitive && pair) Files.write(lowerPath, second);
        byte[] before = Files.readAllBytes(target.resolve("main.db"));
        assertRun(target, "prepare-paths", archive, library.toString(), pictures.toString());
        assertRun(target, "run", archive);
        var job = json.readTree(target.resolve("data/environment-transfers/pending.json").toFile());
        if ((!sensitive && pair) || scenario.equals("split")) {
            assertThat(job.required("status").asString()).isEqualTo("FAILED");
            assertThat(job.required("failureCode").asString()).isEqualTo(scenario.equals("split")
                    ? "transfer.database-page-outside-root" : "transfer.database-path-collision");
            String log = Files.readString(target.resolve("run.log"));
            assertThat(log).contains(job.path("id").asString());
            if (scenario.equals("split")) {
                assertThat(log).contains("ARTWORK 42 page 0", "root_path {0}", "file_path {7}");
                assertThat(Files.readAllBytes(upper)).isEqualTo(first);
            } else assertThat(log).contains("ARTWORK 42 page 0", "ARTWORK 42 page 1");
            assertThat(Files.readAllBytes(target.resolve("main.db"))).isEqualTo(before);
            assertThat(tag(target.resolve("main.db"))).isEqualTo("original");
            return;
        }
        assertThat(job.required("status").asString()).isEqualTo("SUCCEEDED");
        var data = new org.springframework.jdbc.datasource.SingleConnectionDataSource("jdbc:sqlite:" + target.resolve("main.db"), true);
        try {
            var db = DatabaseProviderTestFixtures.main(data);
            var codec = new PathPrefixCodec(new top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixMapper(db),
                    new top.sywyar.pixivdownload.core.appconfig.DownloadConfig(), top.sywyar.pixivdownload.i18n.TestI18nBeans.appMessages());
            codec.init();
            var external = new top.sywyar.pixivdownload.core.asset.ExternalWorkFiles(db, codec, null);
            var sql = new org.springframework.jdbc.core.JdbcTemplate(data);
            if (offline) {
                assertThat(external.file(WorkType.ARTWORK, 42, 0)).isNull();
                assertThat(external.file(WorkType.ARTWORK, 42, 1)).isNull();
                Files.write(upper, first);
                Files.write(lowerPath, second);
            }
            for (int i = 0; i < (shared || pair ? 2 : 1); i++) {
                boolean lower = i == 1 && pair;
                int id = shared && i == 1 ? 43 : 42;
                Path found = external.file(WorkType.ARTWORK, id, lower ? 1 : 0);
                Path expected = scenario.equals("outside") ? root.resolve("source/pictures/Cover.jpg") : lower ? lowerPath : upper;
                assertThat(Files.isSameFile(found, expected)).isTrue();
                assertThat(Files.readAllBytes(found)[3]).isEqualTo((byte)(lower ? 22 : 11));
                assertThat(sql.queryForObject("SELECT file_path FROM external_work_files WHERE work_id=? AND page=?", String.class, id, lower ? 1 : 0))
                        .isEqualTo(scenario.equals("outside") ? expected.toString() : scenario.equals("alias") && i == 1
                                ? "{7}/cOVER.jpg" : "{7}/" + expected.getFileName());
            }
        } finally { data.destroy(); }
    }
}
