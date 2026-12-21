package top.sywyar.pixivdownload.core.db.pathprefix;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.core.asset.FileOperationJournal;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageLocations;
import top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures;
import top.sywyar.pixivdownload.core.db.PostgresTestDatabase;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;
import top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class ArtworkPathPrefixRepairTest {
    @TempDir Path temp;
    private final DownloadConfig config = new DownloadConfig();
    private PathPrefixCodec codec;
    private JdbcTemplate jdbc;
    private ArtworkPathPrefixRepair repair;
    private FileOperationJournal journal;
    private SingleConnectionDataSource sqlite;
    private String oldConfig, oldState;

    @BeforeEach void isolate() {
        oldConfig = System.setProperty(RuntimeFiles.CONFIG_DIR_PROPERTY, temp.resolve("config").toString());
        oldState = System.setProperty(RuntimeFiles.STATE_DIR_PROPERTY, temp.resolve("state").toString());
    }
    @AfterEach void close() {
        if (sqlite != null) sqlite.destroy();
        restore(RuntimeFiles.CONFIG_DIR_PROPERTY, oldConfig);
        restore(RuntimeFiles.STATE_DIR_PROPERTY, oldState);
    }

    private static void restore(String key, String old) {
        if (old == null) System.clearProperty(key); else System.setProperty(key, old);
    }

    private void openSqlite() {
        sqlite = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        open(sqlite);
    }

    private void open(DataSource source) {
        jdbc = new JdbcTemplate(source);
        var registry = DatabaseSchemaRegistry.forBuiltInPlugins();
        var initializer = DatabaseProviderTestFixtures.initializer(jdbc, registry.contributions(), registry.mergedSchema(),
                TestI18nBeans.appMessages(), event -> {});
        initializer.initialize();
        var db = DatabaseProviderTestFixtures.main(source);
        codec = new PathPrefixCodec(new PathPrefixMapper(db), config, TestI18nBeans.appMessages());
        codec.init();
        repair = new ArtworkPathPrefixRepair(db, codec, registry.pathPrefixColumns(), config, initializer);
        journal = new FileOperationJournal(db, new DataSourceTransactionManager(source), codec, initializer);
    }

    private void artwork(long id, String folder) {
        jdbc.update("INSERT INTO artworks(artwork_id,title,folder,count,extensions,time) VALUES(?, 'work', ?, 1,'jpg',?)",
                id, folder, id);
    }

    private String prefix(String suffix) {
        return "{" + codec.forceCreatePrefixId(Path.of(codec.getSymbolicRootPath()).resolve(suffix).toString()) + "}";
    }

    @Test void journalStoresPhysicalTargetsAndReadsExistingTokens() {
        openSqlite();
        var target = Path.of(codec.getSymbolicRootPath(), "42", "page.jpg");
        for (String owner : List.of("42", "43")) {
            var path = target.getParent().resolveSibling(owner).resolve("page.jpg");
            journal.prepare(owner, List.of(new FileOperationJournal.Entry(0, path, null, "hash")));
            assertThat(journal.entries(owner).getFirst().target()).isEqualTo(path);
            assertThat(jdbc.queryForObject("SELECT target_path FROM file_operation_entries WHERE operation_id=?", String.class, owner))
                    .isEqualTo(path.toString());
            journal.forget(owner);
            assertThat(codec.encode(path.getParent().toString())).isEqualTo("{0}/" + owner);
        }
        assertThat(codec.snapshot()).isEmpty();
        var legacy = prefix("42");
        jdbc.update("INSERT INTO file_operation_entries(entry_id,operation_id,ordinal,target_path,committed) VALUES('e','old',0,?,0)", legacy + "/page.jpg");
        assertThat(journal.entries("old").getFirst().target()).isEqualTo(target);
        jdbc.update("UPDATE file_operation_entries SET target_path='{9999}/file'");
        assertThatThrownBy(() -> journal.entries("old")).isInstanceOf(IllegalStateException.class);
    }

    @Test void repairsClaimedAndDefaultDirectoriesAndPreservesConfiguredOnes() throws Exception {
        openSqlite();
        verifyRepair();
    }

    @Test void keepsExactParentPrefixesNeededToFindStoredObjects() {
        Path root = temp.resolve("downloads");
        Path storedFolder = root.resolve("41");
        config.setRootFolder(root + "/{artwork_id}");
        openSqlite();
        long rootId = codec.getOrCreatePrefixId(root.toString());
        long storedId = codec.getOrCreatePrefixId(storedFolder.toString());
        long legacyId = codec.getOrCreatePrefixId(root.resolve("42").toString());
        artwork(41, "{" + storedId + "}");
        artwork(42, "{" + legacyId + "}");
        String stored = "{" + storedId + "}/page.jpg";
        jdbc.update("INSERT INTO work_storage_locations(target_path,location_uri,object_key,windows_path_key) VALUES(?,?,?,?)",
                stored, "s3://bucket/page.jpg", "object", PathPrefixCodec.windowsKey(stored));
        var locations = new WorkStorageLocations(DatabaseProviderTestFixtures.main(sqlite), codec);

        assertThat(repair.runOnce()).isOne();

        assertThat(locations.find(storedFolder.resolve("page.jpg"))).hasValueSatisfying(ref ->
                assertThat(ref.key()).isEqualTo("object"));
        assertThat(jdbc.queryForList("SELECT folder FROM artworks ORDER BY artwork_id", String.class))
                .containsExactly("{" + storedId + "}", "{" + rootId + "}/42");
    }

    @org.junit.jupiter.api.Tag("postgres")
    @Test @EnabledIfEnvironmentVariable(named="PIXIV_TEST_POSTGRES_URL", matches=".+")
    void postgresRepairsReferencesInTheSameTransaction() throws Exception {
        try (var pg = new PostgresTestDatabase()) {
            open(pg.pool());
            verifyRepair();
        }
    }

    private void verifyRepair() throws Exception {
        String ordinary = prefix("41");
        String claimed = prefix("artist/42");
        String custom = prefix("43");
        String similar = "{" + codec.forceCreatePrefixId(codec.getSymbolicRootPath() + "-extra/44") + "}";
        artwork(41, ordinary);
        artwork(42, claimed);
        artwork(43, custom);
        artwork(44, similar);
        jdbc.update("INSERT INTO download_directories(claim_id,work_type,work_id,directory) VALUES('claim','ARTWORK',42,'{0}/artist/42')");
        jdbc.update("UPDATE artworks SET move_folder=? WHERE artwork_id=41", claimed + "\\side.jpg");
        var classifier = RuntimeFiles.resolveImageClassifierPath(config.getRootFolder());
        Files.createDirectories(classifier.getParent());
        var properties = new java.util.Properties();
        properties.setProperty("target.folder.1", codec.resolve(custom));
        try (var out = Files.newOutputStream(classifier)) { properties.store(out, null); }
        assertThat(repair.runOnce()).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT folder FROM artworks ORDER BY artwork_id", String.class))
                .containsExactly("{0}/41","{0}/artist/42",custom,similar);
        assertThat(jdbc.queryForObject("SELECT move_folder FROM artworks WHERE artwork_id=41", String.class))
                .isEqualTo("{0}/artist/42/side.jpg");
        assertThat(codec.encode(Path.of(codec.getSymbolicRootPath(), "41").toString())).isEqualTo("{0}/41");
        // A second start must not even open the data table.
        jdbc.execute("ALTER TABLE artworks RENAME TO saved_artworks");
        assertThat(repair.runOnce()).isZero();
    }

    @Test void repairsTwoThousandWorkDirectoriesAcrossPageBoundaries() {
        openSqlite();
        var root = Path.of(codec.getSymbolicRootPath());
        var prefixes = new java.util.ArrayList<Object[]>();
        var works = new java.util.ArrayList<Object[]>();
        for (int id = 1; id <= 2000; id++) {
            prefixes.add(new Object[] {id, root.resolve(Integer.toString(id)).toString()});
            works.add(new Object[] {id, "{" + id + "}", id});
        }
        jdbc.batchUpdate("INSERT INTO path_prefixes(id,path) VALUES(?,?)", prefixes);
        jdbc.batchUpdate("INSERT INTO artworks(artwork_id,title,folder,count,extensions,time) VALUES(?,'work',?,1,'jpg',?)", works);
        codec.reload();
        assertThat(repair.runOnce()).isEqualTo(2000);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM artworks WHERE folder = '{0}/' || artwork_id", Integer.class)).isEqualTo(2000);
        assertThat(codec.snapshot()).isEmpty();
        assertThat(repair.runOnce()).isZero();
    }

    @Test void preservesReferencesInTablesWhoseOwnerIsAbsent() {
        sqlite = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        verifyAbsentOwner(sqlite);
    }

    @org.junit.jupiter.api.Tag("postgres")
    @Test @EnabledIfEnvironmentVariable(named="PIXIV_TEST_POSTGRES_URL", matches=".+")
    void postgresPreservesOnlyReferencesActuallyUsedByAnAbsentOwner() throws Exception {
        try (var pg = new PostgresTestDatabase()) {
            verifyAbsentOwner(pg.pool());
        }
    }

    private void verifyAbsentOwner(DataSource source) {
        new JdbcTemplate(source).execute("CREATE TABLE absent_plugin(id TEXT PRIMARY KEY, folder TEXT)");
        open(source);
        String old = prefix("41");
        artwork(41, old);
        artwork(42, prefix("42"));
        jdbc.update("INSERT INTO absent_plugin VALUES('row',?)", old + "/page.jpg");
        assertThat(repair.runOnce()).isOne();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM startup_repairs", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT folder FROM artworks WHERE artwork_id=42", String.class)).isEqualTo("{0}/42");
        String preserved = jdbc.queryForObject("SELECT folder FROM absent_plugin", String.class);
        assertThat(Path.of(codec.resolve(preserved))).isEqualTo(Path.of(codec.getSymbolicRootPath(), "41/page.jpg"));
    }

    @Test void retriesAfterAnUnresolvedRootMoveWithoutMarkingItComplete() throws Exception {
        openSqlite();
        String old = prefix("41");
        artwork(41, old);
        var marker = RuntimeFiles.resolveDownloadRootMarkerPath();
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, temp.resolve("previous").toString());
        assertThat(repair.runOnce()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM startup_repairs", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT folder FROM artworks", String.class)).isEqualTo(old);
        Files.writeString(marker, codec.getSymbolicRootPath());
        assertThat(repair.runOnce()).isOne();
    }

    @Test void absoluteModeOverrideInsideSymbolicRootKeepsItsPhysicalLocation() {
        openSqlite();
        Path fixed = Path.of(codec.getSymbolicRootPath(), "fixed");
        config.setModeTemplates(java.util.Map.of("user", fixed + "/{artwork_id}"));
        String old = prefix("fixed/41");
        artwork(41, old);
        assertThat(repair.runOnce()).isZero();
        assertThat(jdbc.queryForObject("SELECT folder FROM artworks", String.class)).isEqualTo(old);
    }

    @Test void retainsDirectoryClaimedByAnotherWorkEvenIfItMatchesTheTemplate() {
        openSqlite();
        String old = prefix("41");
        artwork(41, old);
        jdbc.update("INSERT INTO download_directories(claim_id,work_type,work_id,directory) VALUES('claim','ARTWORK',99,'{0}/41')");
        assertThat(repair.runOnce()).isZero();
        assertThat(jdbc.queryForObject("SELECT folder FROM artworks", String.class)).isEqualTo(old);
    }

    @Test void legacySymbolicJournalKeepsTheOriginalRootUntilRecovery() throws Exception {
        openSqlite();
        var marker = RuntimeFiles.resolveDownloadRootMarkerPath();
        var previous = temp.resolve("previous");
        var fixed = codec.forceCreatePrefixId(codec.getSymbolicRootPath());
        jdbc.update("INSERT INTO file_operation_entries(entry_id,operation_id,ordinal,target_path,committed) VALUES('e','old',0,'{0}/41/page.jpg',0)");
        assertThatThrownBy(() -> journal.entries("old")).isInstanceOf(java.io.UncheckedIOException.class);
        Files.createDirectories(marker.getParent());
        Files.writeString(marker, previous.toString());
        var migration = new top.sywyar.pixivdownload.core.download.db.PathPrefixStartupMigration(
                DatabaseProviderTestFixtures.main(sqlite), codec, DatabaseSchemaRegistry.forBuiltInPlugins().pathPrefixColumns(),
                config, TestI18nBeans.appMessages(), org.springframework.transaction.support.TransactionOperations.withoutTransaction());
        migration.migrate();
        assertThat(journal.entries("old").getFirst().target()).isEqualTo(previous.resolve("41/page.jpg"));
        assertThat(codec.resolve("{" + fixed + "}")).isEqualTo(codec.getSymbolicRootPath());
        journal.forget("old");
        migration.migrate();
        assertThat(Files.readString(marker)).isEqualTo(codec.getSymbolicRootPath());
        assertThat(codec.snapshot()).isEmpty();
    }

    @Test void failureRollsBackTheMarkerAndCanRetry() {
        openSqlite();
        String old = prefix("41");
        artwork(41, old);
        jdbc.execute("CREATE TRIGGER fail_delete BEFORE DELETE ON path_prefixes BEGIN SELECT RAISE(ABORT,'injected'); END");
        assertThatThrownBy(repair::runOnce).isInstanceOf(RuntimeException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM startup_repairs", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT folder FROM artworks", String.class)).isEqualTo(old);
        jdbc.execute("DROP TRIGGER fail_delete");
        assertThat(repair.runOnce()).isOne();
    }

    @Test void absoluteRootUsesFixedParentAndEmptyLibraryFinishesOnce() {
        config.setRootFolder(temp.resolve("library") + "/{artwork_id}");
        openSqlite();
        long root = codec.getOrCreatePrefixId(codec.getSymbolicRootPath());
        artwork(41, prefix("41"));
        assertThat(repair.runOnce()).isOne();
        assertThat(jdbc.queryForObject("SELECT folder FROM artworks", String.class)).isEqualTo("{" + root + "}/41");
        jdbc.update("DELETE FROM startup_repairs");
        jdbc.update("DELETE FROM artworks");
        jdbc.update("DELETE FROM path_prefixes");
        codec.reload();
        assertThat(repair.runOnce()).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM startup_repairs", Integer.class)).isOne();
    }
}
