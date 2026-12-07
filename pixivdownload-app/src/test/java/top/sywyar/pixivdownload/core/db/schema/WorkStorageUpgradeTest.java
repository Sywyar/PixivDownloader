package top.sywyar.pixivdownload.core.db.schema;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.core.asset.ExternalWorkFiles;
import top.sywyar.pixivdownload.core.asset.WorkAssetFileController;
import top.sywyar.pixivdownload.core.asset.artwork.ArtworkFileLocator;
import top.sywyar.pixivdownload.core.asset.artwork.ArtworkMediaStoreImpl;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageTestFixture;
import top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.core.db.PixivMapper;
import top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixCodec;
import top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixMapper;
import top.sywyar.pixivdownload.core.download.ArtworkFileService;
import top.sywyar.pixivdownload.core.download.LocalWorkAssetService;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;
import top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry;
import top.sywyar.pixivdownload.setup.guest.GuestAccessGuard;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class WorkStorageUpgradeTest {
    @Test
    void opensMovedWorkFromAnExistingDatabaseWithoutMovingOrRewritingItsMedia(@TempDir Path root) throws Exception {
        Path moved = Files.createDirectory(root.resolve("moved"));
        byte[] original = {9, 4, 3, 1};
        Path file = Files.write(moved.resolve("saved name.jpg"), original);
        String url = "jdbc:sqlite:" + root.resolve("old-library.db");
        try (var originalDatabase = new SingleConnectionDataSource(url, true)) {
            var sql = new JdbcTemplate(originalDatabase);
            LegacyDdlBaseline.STATEMENTS.forEach(sql::execute);
            sql.execute("DROP TABLE work_storage_locations");
            sql.execute("DROP TABLE work_storage_cleanup");
            sql.execute("DROP TABLE novel_storage_files");
            sql.update("INSERT INTO path_prefixes(id,path) VALUES(1,?)", root.toString());
            sql.update("""
                    INSERT INTO artworks(artwork_id,title,folder,count,extensions,time,moved,move_folder)
                    VALUES(42,'old work','{1}/before',1,'jpg',100,1,'{1}/moved')""");
            sql.update("INSERT INTO artwork_file_names(artwork_id,page,base_name) VALUES(42,0,'saved name')");
        }
        try (var reopened = new SingleConnectionDataSource(url, true)) {
            var sql = new JdbcTemplate(reopened);
            var main = DatabaseProviderTestFixtures.main(reopened);
            var registry = DatabaseSchemaRegistry.forBuiltInPlugins();
            var messages = TestI18nBeans.appMessages();
            var initializer = DatabaseProviderTestFixtures.initializer(sql, registry.contributions(), registry.mergedSchema(),
                    messages, event -> {});
            initializer.initialize();
            var config = new DownloadConfig();
            config.setRootFolder(root.resolve("new-default") + "/{artwork_id}");
            var codec = new PathPrefixCodec(new PathPrefixMapper(main), config, messages);
            codec.init();
            var database = new PixivDatabase(new PixivMapper(main), messages, codec, initializer);
            database.init();
            var external = new ExternalWorkFiles(main, codec, null);
            var storage = WorkStorageTestFixture.local();
            var operations = new top.sywyar.pixivdownload.core.asset.storage.WorkStorageTransactions(storage, messages);
            var locator = new ArtworkFileLocator(database, config, messages, operations,
                    new ArtworkMediaStoreImpl(main, initializer), external, null);
            var files = new ArtworkFileService(database, locator, null, storage);
            var assets = new LocalWorkAssetService(files, locator, database, null, config, messages, operations, external, null, storage);
            var server = MockMvcBuilders.standaloneSetup(new WorkAssetFileController(assets, mock(GuestAccessGuard.class), storage, database)).build();
            server.perform(get("/api/downloaded/rawfile/42/0")).andExpect(status().isOk()).andExpect(content().bytes(original));
            assertThat(sql.queryForObject("SELECT move_folder FROM artworks WHERE artwork_id=42", String.class))
                    .isEqualTo("{1}/moved");
            database.markArtworkDeleted(42L);
            for (String endpoint : java.util.List.of("rawfile", "image", "thumbnail", "thumbnail-file")) {
                server.perform(get("/api/downloaded/{endpoint}/42/0", endpoint).header("If-None-Match", "*"))
                        .andExpect(status().isNotFound()).andExpect(content().bytes(new byte[0]));
            }
            assertThat(Files.readAllBytes(file)).isEqualTo(original);
            assertThat(root.resolve("new-default")).doesNotExist();
        }
    }
}
