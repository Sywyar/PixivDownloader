package top.sywyar.pixivdownload.core.asset.storage;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.core.artwork.download.PartialArtwork;
import top.sywyar.pixivdownload.core.asset.*;
import top.sywyar.pixivdownload.core.asset.artwork.*;
import top.sywyar.pixivdownload.core.db.*;
import top.sywyar.pixivdownload.core.db.pathprefix.*;
import top.sywyar.pixivdownload.core.download.*;
import top.sywyar.pixivdownload.core.metadata.novel.NovelMetadataRepository;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityOwner;
import top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry;
import top.sywyar.pixivdownload.storagefilesystem.FileSystemStorage;

import static org.assertj.core.api.Assertions.*;

@ResourceLock("runtime-paths")
class WorkStorageMigrationTest {
    private static final String THIRD = "memory://third-store/library";
    private static final String FOURTH = "memory://fourth-store/library";
    @TempDir Path root;
    private String previous;
    private com.zaxxer.hikari.HikariDataSource pool;
    private JdbcTemplate sql;
    private PixivDatabase db;
    private ArtworkMediaStoreImpl media;
    private WorkStorageLocations locations;
    private WorkStorageCleanup cleanup;
    private LocalWorkAssetService assets;
    private WorkStorageMigration migration;
    private final WorkStorage storage = new WorkStorage();
    private Path page, novel, external;

    com.zaxxer.hikari.HikariDataSource openPool() throws Exception {
        return DatabaseProviderTestFixtures.openPool(root.resolve("library.db"), 3);
    }

    @Test
    void registeredDescendantsVisitEveryPageForNestedDirectories() {
        Path shared = root.resolve("shared");
        var registered = new java.util.LinkedHashMap<Path, WorkStorageReference>();
        for (int i = 0; i < 260; i++) {
            var file = "page-" + i + ".jpg";
            registered.put(shared.resolve("nested").resolve(file),
                    new WorkStorageReference(URI.create(THIRD), file));
        }
        locations.record(registered, Map.of(), Map.of(), () -> {});
        locations.record(Map.of(root.resolve("shared-other/ignored.jpg"),
                new WorkStorageReference(URI.create(THIRD), "ignored.jpg")), Map.of(), Map.of(), () -> {});

        var visited = new java.util.ArrayList<Path>();
        locations.forEachDescendant(shared, visited::add);
        assertThat(visited).containsExactlyInAnyOrderElementsOf(registered.keySet());
        var operations = new WorkStorageTransactions(storage, TestI18nBeans.appMessages());
        assertThat(operations.hasRegisteredBelow(shared)).isTrue();
        assertThat(operations.hasRegisteredBelow(shared.resolve("absent"))).isFalse();
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
    void relativeStorageRootFindsRegistrationsWithDifferentDirectoryCase() {
        var config = new DownloadConfig();
        config.setRootFolder("fixture-relative/{artwork_id}");
        var main = DatabaseProviderTestFixtures.main(pool, DatabaseSchemaRegistry.forBuiltInPlugins());
        var codec = new PathPrefixCodec(new PathPrefixMapper(main), config, TestI18nBeans.appMessages());
        codec.init();
        var symbolicLocations = new WorkStorageLocations(main, codec);
        Path base = Path.of(codec.getSymbolicRootPath());
        Path file = base.resolve("Shared_%!/page.jpg");
        symbolicLocations.record(Map.of(file, new WorkStorageReference(URI.create(THIRD), "page.jpg")),
                Map.of(), Map.of(), () -> {});

        Path requested = base.resolve("shared_%!");
        assertThat(symbolicLocations.hasDescendant(requested)).isTrue();
        assertThat(symbolicLocations.descendants(requested)).containsExactly(file);
    }

    @BeforeEach void setUp() throws Exception {
        previous = System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, root.resolve("runtime").toString());
        pool = openPool();
        var registry = DatabaseSchemaRegistry.forBuiltInPlugins();
        var main = DatabaseProviderTestFixtures.main(pool, registry);
        var messages = TestI18nBeans.appMessages();
        sql = new JdbcTemplate(pool);
        var initializer = DatabaseProviderTestFixtures.initializer(sql, registry.contributions(), registry.mergedSchema(), messages, event -> {});
        initializer.initialize();
        var config = new DownloadConfig();
        config.setRootFolder(root.resolve("works") + "/{artwork_id}");
        var codec = new PathPrefixCodec(new PathPrefixMapper(main), config, messages);
        codec.init();
        locations = new WorkStorageLocations(main, codec);
        db = new PixivDatabase(new PixivMapper(main), messages, codec, initializer);
        db.init();
        var externalFiles = new ExternalWorkFiles(main, codec, initializer);
        var directories = new DownloadDirectories(main, codec, initializer);
        var ops = new WorkStorageTransactions(storage, messages);
        media = new ArtworkMediaStoreImpl(main, initializer);
        var locator = new ArtworkFileLocator(db, config, messages, ops, media, externalFiles, directories);
        assets = new LocalWorkAssetService(new ArtworkFileService(db, locator, null, storage), locator, db,
                new NovelMetadataRepository(main, codec), config, messages, ops, externalFiles, directories, storage);
        cleanup = new WorkStorageCleanup(main, locations);
        migration = new WorkStorageMigration(storage, new WorkStorageInventory(main, db, codec, config), assets,
                locator, directories, new WorkStorageTransfer(storage), cleanup);
        var file = new FileSystemStorage(new StagedFileDeletion(messages, FileOperationTestSupport.journal(pool)));
        storage.register("file", new ExternalCapabilityOwner("storage-filesystem", "storage-filesystem", 1, 1), file, () -> true);
        storage.register("memory", new ExternalCapabilityOwner("third-store", "third-store", 1, 1),
                new WorkStorageTransferTest.MemoryStore(), () -> true);
        select(THIRD);

        var folder = Files.createDirectories(root.resolve("moved"));
        page = Files.writeString(folder.resolve("saved.jpg"), "page bytes");
        Files.writeString(folder.resolve("42.meta.json"), "{}");
        sql.update("INSERT INTO artworks(artwork_id,title,folder,count,extensions,time,moved,move_folder) VALUES(42,'a','before',1,'jpg',100,1,?)", folder.toString());
        sql.update("INSERT INTO artwork_file_names VALUES(42,0,'saved')");
        sql.update("INSERT INTO artwork_image_hashes(artwork_id,page,ext,dhash,created_time) VALUES(42,0,'jpg',15,100)");
        external = Files.writeString(root.resolve("external.jpg"), "read only");
        sql.update("INSERT INTO artworks(artwork_id,title,folder,count,extensions,time) VALUES(43,'b',?,1,'jpg',101)", root.toString());
        sql.update("INSERT INTO external_work_files(reference_id,work_type,work_id,page,root_path,file_path,record_time) VALUES('ref','ARTWORK',43,0,?,?,101)",
                root.toString(), external.toString());
        var dir = Files.createDirectory(root.resolve("novel-7"));
        novel = Files.writeString(dir.resolve("story.txt"), "novel bytes");
        Files.writeString(dir.resolve("embed_9.png"), "image bytes");
        Files.writeString(dir.resolve("notes.txt"), "user notes");
        sql.update("INSERT INTO novels(novel_id,title,folder,count,extensions,time,file_base_name,raw_content) VALUES(7,'n',?,1,'txt',102,'story','original text')", dir.toString());
        sql.update("INSERT INTO novel_images(novel_id,image_id,ext) VALUES(7,'9','png')");
    }

    private void select(String target) {
        storage.configure(locations, new MockEnvironment().withProperty("download.storage-location", target));
    }

    @AfterEach void close() throws Exception {
        if (pool != null) pool.close();
        if (previous == null) System.clearProperty(RuntimeFiles.DATA_DIR_PROPERTY);
        else System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, previous);
    }

    @Test void defaultSwitchIsIndependentAndRoundTripPreservesLibraryIdentity() throws Exception {
        assertThat(migration.preview()).isEqualTo(new WorkStorageMigration.Plan(THIRD, 2, 4, 0,
                List.of(new WorkStorageMigration.Source("file:/", 4))));
        assertThat(page).exists();
        assertThat(locations.find(page)).isEmpty();
        assertThatThrownBy(() -> migration.migrate("file:/")).hasMessage("STORAGE_TARGET_CHANGED");
        var jobs = new top.sywyar.pixivdownload.gui.config.StorageMigrationJobs(migration,
                (namespace, locale, key) -> java.util.Optional.of(key));
        var task = jobs.start(jobs.preview().token());
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20))
                .until(() -> !jobs.current().orElseThrow().active());
        var finished = jobs.current().orElseThrow();
        assertThat(finished.id()).isEqualTo(task.id());
        assertThat(finished.state()).as("migration error: %s", finished.error())
                .isEqualTo(top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration.State.SUCCEEDED);
        assertThat(finished.files()).isEqualTo(4);
        assertThat(assets.hasCompleteFiles(WorkType.ARTWORK, 42)).isTrue();
        assertThat(assets.hasCompleteFiles(WorkType.NOVEL, 7)).isTrue();
        assertThat(storage.<String>withFile(WorkStorageReference.file(page), Files::readString)).isEqualTo("page bytes");
        assertThat(assets.archiveSources(WorkType.NOVEL, 7)).containsExactlyInAnyOrder(novel, novel.resolveSibling("embed_9.png"));
        assertThat(page).doesNotExist();
        assertThat(novel).doesNotExist();
        assertThat(external).hasContent("read only");
        assertThat(novel.resolveSibling("notes.txt")).hasContent("user notes");
        assertThat(migration.preview().files()).isZero();
        select("file:/");
        assertThat(migration.preview()).isEqualTo(new WorkStorageMigration.Plan("file:/", 2, 4, 0,
                List.of(new WorkStorageMigration.Source(THIRD, 4))));
        assertThat(migration.migrate("file:/").files()).isEqualTo(4);
        assertThat(page).hasContent("page bytes");
        assertThat(novel).hasContent("novel bytes");
        assertThat(assets.archiveSources(WorkType.NOVEL, 7)).containsExactlyInAnyOrder(novel, novel.resolveSibling("embed_9.png"));
        assertThat(assets.deleteLocalFiles(WorkType.NOVEL, 7)).isTrue();
        assertThat(novel.resolveSibling("notes.txt")).hasContent("user notes");
        assertThat(sql.queryForObject("SELECT dhash FROM artwork_image_hashes WHERE artwork_id=42", Long.class)).isEqualTo(15);
        assertThat(sql.queryForObject("SELECT raw_content FROM novels WHERE novel_id=7", String.class)).isEqualTo("original text");
        assertThat(locations.countOutside(URI.create("file:/"))).isZero();
        assertThat(cleanup.count()).isZero();
    }

    @Test void preservesPartialResumeFingerprintsAndBothSeriesCoversOnRoundTrip() throws Exception {
        Path folder = Files.createDirectory(root.resolve("partial"));
        Path selected = Files.writeString(folder.resolve("second.webp"), "selected page");
        var manifest = new ArtworkMediaManifest("jpg", List.of("webp"), false);
        var layout = new PartialArtwork(53, folder.toString(), 2, "{artwork_id}_p{page}", 180, "webp",
                "revision", List.of("first", "second"), Map.of(), Map.of());
        assertThat(db.startPartialArtwork(layout)).isTrue();
        media.savePartial(53, 1, manifest, PartialArtwork.fingerprint(folder.resolve("second"), manifest));
        Path bookCover = Files.writeString(Files.createDirectory(root.resolve("book-series")).resolve("cover.png"), "book cover");
        Path mangaCover = Files.writeString(Files.createDirectory(root.resolve("manga-series")).resolve("cover.jpg"), "manga cover");
        sql.update("INSERT INTO novel_series(series_id,title,updated_time,cover_folder,cover_ext) VALUES(8,'book',1,?,'png')", bookCover.getParent().toString());
        sql.update("INSERT INTO manga_series(series_id,title,updated_time,cover_folder,cover_ext) VALUES(8,'manga',1,?,'jpg')", mangaCover.getParent().toString());

        assertThat(migration.preview()).isEqualTo(new WorkStorageMigration.Plan(THIRD, 5, 7, 0,
                List.of(new WorkStorageMigration.Source("file:/", 7))));
        Files.writeString(selected, "tampered page");
        assertThatThrownBy(() -> migration.migrate(THIRD)).hasMessage("STORAGE_CHECKSUM_MISMATCH");
        assertThat(selected).hasContent("tampered page");
        assertThat(locations.find(selected)).isEmpty();
        storage.register("memory", new ExternalCapabilityOwner("fourth-store", "fourth-store", 1, 1),
                new WorkStorageTransferTest.MemoryStore(), () -> true);
        select(FOURTH);
        assertThat(migration.preview().sources()).as("files committed before the failure stay listed by location")
                .containsExactly(new WorkStorageMigration.Source(THIRD, 4), new WorkStorageMigration.Source("file:/", 3));
        select(THIRD);
        Files.writeString(selected, "selected page");
        assertThat(migration.migrate(THIRD)).isEqualTo(new WorkStorageMigration.Result(3, 3));
        assertThat(db.partialArtwork(53).verifiedFiles(Set.of(0, 1), storage)).containsOnlyKeys(1);
        assertThat(storage.<String>withFile(WorkStorageReference.file(bookCover), Files::readString)).isEqualTo("book cover");
        assertThat(storage.<String>withFile(WorkStorageReference.file(mangaCover), Files::readString)).isEqualTo("manga cover");
        for (Path file : List.of(selected, bookCover, mangaCover)) assertThat(file).doesNotExist();

        select("file:/");
        assertThat(migration.migrate("file:/")).isEqualTo(new WorkStorageMigration.Result(5, 7));
        assertThat(db.partialArtwork(53).verifiedFiles()).containsOnlyKeys(1);
        assertThat(selected).hasContent("selected page");
        assertThat(bookCover).hasContent("book cover");
        assertThat(mangaCover).hasContent("manga cover");
        assertThat(cleanup.count()).isZero();
    }

    @Test void interruptionAfterReferenceCommitLeavesVerifiableCleanupForNextRun() throws Exception {
        assertThatThrownBy(() -> migration.migrate(THIRD, () -> false, (works, files) -> {
            throw new CancellationException();
        })).isInstanceOf(CancellationException.class);
        assertThat(page).exists();
        assertThat(locations.find(page)).isPresent();
        assertThat(cleanup.count()).isEqualTo(2);
        Files.writeString(page, "edited externally");
        assertThatThrownBy(() -> migration.migrate(THIRD)).hasMessage("STORAGE_CLEANUP_PENDING");
        assertThat(page).hasContent("edited externally");
        Files.writeString(page, "page bytes");
        assertThat(migration.migrate(THIRD).works()).isEqualTo(1);
        assertThat(page).doesNotExist();
        assertThat(cleanup.count()).isZero();
    }

    @Test void missingPageAndCancellationBeforeFirstWorkLeaveTheLibraryUntouched() throws Exception {
        assertThatThrownBy(() -> migration.migrate(THIRD, () -> true, (a, b) -> fail("Published a work")))
                .isInstanceOf(CancellationException.class);
        Files.delete(page);
        assertThatThrownBy(() -> migration.migrate(THIRD)).isInstanceOf(java.nio.file.NoSuchFileException.class);
        assertThat(cleanup.count()).isZero();
        assertThat(locations.countOutside(URI.create("file:/"))).isZero();
        assertThat(novel).exists();
    }
}

@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "PIXIV_TEST_POSTGRES_URL", matches = ".+")
class PostgresWorkStorageMigrationTest extends WorkStorageMigrationTest {
    private PostgresTestDatabase database;

    @Override com.zaxxer.hikari.HikariDataSource openPool() throws Exception {
        database = new PostgresTestDatabase();
        return database.pool();
    }

    @AfterEach void dropSchema() throws Exception {
        if (database != null) database.close();
    }
}
