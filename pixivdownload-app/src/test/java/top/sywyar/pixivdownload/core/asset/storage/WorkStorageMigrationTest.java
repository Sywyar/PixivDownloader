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
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.transaction.support.TransactionTemplate;
import top.sywyar.pixivdownload.archive.AdminArchiveService;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.appconfig.ArchiveConfig;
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
    private MainDatabase main;
    private PathPrefixCodec codec;
    private DownloadDirectories directories;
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
    @org.junit.jupiter.api.Tag("windows")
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

    @Test void remoteTransactionsUseThePlatformIdentityForCaseAliases() throws Exception {
        var ops = new WorkStorageTransactions(storage, TestI18nBeans.appMessages());
        // Dotless i folds to I on Windows and exercises Unicode aliases.
        Path first = root.resolve("Case/PIge.jpg");
        Path alias = root.resolve("case/pıge.jpg");
        var source = Files.writeString(root.resolve("case-original"), "first");
        var updated = Files.writeString(root.resolve("case-replacement"), "second");
        ops.changeFiles(Map.of(first, source), Set.of(), Set.of(first), () -> {});
        var original = locations.find(first).orElseThrow();
        if (!first.equals(alias)) {
            assertThat(locations.find(alias)).isEmpty();
            ops.changeFiles(Map.of(alias, updated), Set.of(), Set.of(alias), () -> {});
            assertThat(locations.find(alias).orElseThrow()).isNotEqualTo(original);
            assertThat(locations.descendants(root)).contains(first, alias);
            return;
        }

        assertThat(locations.find(alias)).contains(original);
        assertThat(locations.descendants(alias.getParent())).containsExactly(first);
        assertThatThrownBy(() -> ops.changeFiles(Map.of(alias, updated), Set.of(), Set.of(alias), () -> fail("Alias created")))
                .isInstanceOf(java.nio.file.FileAlreadyExistsException.class);
        assertThat(locations.find(alias)).contains(original);
        ops.changeFiles(Map.of(alias, updated), Set.of(), () -> {});
        assertThat(locations.find(first)).contains(original);
        assertThat(storage.<String>withFile(original, Files::readString)).isEqualTo("second");

        String stored = sql.queryForObject("SELECT target_path FROM work_storage_locations WHERE object_key=?",
                String.class, original.key());
        assertThatThrownBy(() -> insertLocation(stored.substring(0, stored.lastIndexOf('/') + 1)
                + alias.getFileName(), "duplicate")).hasMessageContaining("windows_path");
        long ancestor = codec.forceCreatePrefixId(root.toString());
        insertLocation("{" + ancestor + "}/case/" + alias.getFileName(), "cross-prefix-alias");
        assertThatThrownBy(() -> locations.find(alias)).hasMessage("STORAGE_REFERENCE_CHANGED");
        assertThatThrownBy(() -> locations.descendants(first.getParent())).hasMessage("STORAGE_REFERENCE_CHANGED");
        assertThatThrownBy(() -> locations.hasDescendant(first.getParent())).hasMessage("STORAGE_REFERENCE_CHANGED");
        sql.update("DELETE FROM work_storage_locations WHERE object_key='cross-prefix-alias'");
        assertThat(ops.deleteAtomically(List.of(alias), () -> {})).isTrue();
        assertThat(locations.find(first)).isEmpty();
        assertThat(storage.stat(original)).isEmpty();
    }

    @Test
    void descendantsUsePagesAndRejectAliasesAcrossPrefixes() {
        Path base = root.resolve("shared-library");
        Path folder = base.resolve("shared");
        long ancestor = codec.forceCreatePrefixId(base.toString());
        long exact = codec.forceCreatePrefixId(folder.toString());
        var files = java.util.stream.IntStream.range(0, 8192).mapToObj(i -> "page-" + i + ".jpg").toList();
        String insert = INSERT_LOCATION;
        new TransactionTemplate(new DataSourceTransactionManager(pool)).executeWithoutResult(status ->
                sql.batchUpdate(insert, files, 1024, (row, file) -> {
                    String path = "{" + ancestor + "}/shared/" + file;
                    row.setString(1, path);
                    row.setString(2, THIRD);
                    row.setString(3, file);
                    row.setString(4, windowsPathKey(path));
                }));
        var index = org.mockito.Mockito.spy(locations);
        var visited = new java.util.HashSet<Path>();
        index.forEachDescendant(folder, file -> assertThat(visited.add(file)).isTrue());
        assertThat(visited).hasSize(files.size()).contains(folder.resolve(files.getFirst()), folder.resolve(files.getLast()));
        org.mockito.Mockito.verify(index, org.mockito.Mockito.never()).find(org.mockito.ArgumentMatchers.any(Path.class));

        String duplicate = files.getLast();
        if (java.io.File.separatorChar == '\\') duplicate = duplicate.toUpperCase(java.util.Locale.ROOT);
        insertLocation("{" + exact + "}/" + duplicate, "cross-prefix-duplicate");
        assertThatThrownBy(() -> index.descendants(folder)).hasMessage("STORAGE_REFERENCE_CHANGED");
    }

    @Test
    void migrationPreviewBatchesNovelRegistrationsAndRejectsDuplicateAliases() throws Exception {
        Path base = Files.createDirectories(root.resolve("old-library"));
        Path folder = Files.createDirectories(base.resolve("novel-8"));
        long ancestor = codec.forceCreatePrefixId(base.toString());
        long exact = codec.forceCreatePrefixId(folder.toString());
        long novelId = 8L;
        var files = java.util.stream.IntStream.range(0, 8192).mapToObj(i -> folder.resolve("part-" + i + ".txt")).toList();
        sql.update("INSERT INTO novels(novel_id,title,folder,count,extensions,time,file_base_name) VALUES(?,?,?,?,?,?,?)",
                novelId, "batch fixture", codec.encode(folder.toString()), 1, "txt", 108L, "part-0");
        var inventory = new NovelMetadataRepository(main, codec);
        inventory.replaceStorageFiles(novelId, folder, files);
        String insert = INSERT_LOCATION;
        new TransactionTemplate(new DataSourceTransactionManager(pool)).executeWithoutResult(status ->
                sql.batchUpdate(insert, files, 1024, (row, file) -> {
                    String path = "{" + ancestor + "}/novel-8/" + file.getFileName();
                    row.setString(1, path);
                    row.setString(2, THIRD);
                    row.setString(3, file.getFileName().toString());
                    row.setString(4, windowsPathKey(path));
                }));
        var spy = org.mockito.Mockito.spy(locations);
        storage.configure(spy, new MockEnvironment().withProperty("download.storage-location", "file:/"));

        var preview = migration.preview();
        assertThat(preview.works()).isOne();
        assertThat(preview.files()).isEqualTo(files.size());
        assertThat(preview.sources()).containsExactly(new WorkStorageMigration.Source(THIRD, files.size()));
        org.mockito.Mockito.verify(spy, org.mockito.Mockito.never()).find(org.mockito.ArgumentMatchers.argThat(
                path -> path != null && path.startsWith(folder)));
        org.mockito.Mockito.verify(spy).findAll(org.mockito.ArgumentMatchers.argThat(
                paths -> paths != null && paths.size() == files.size() && paths.contains(files.getFirst())));

        String duplicate = files.getLast().getFileName().toString();
        if (java.io.File.separatorChar == '\\') duplicate = duplicate.toUpperCase(java.util.Locale.ROOT);
        insertLocation("{" + exact + "}/" + duplicate, "duplicate");
        assertThatThrownBy(migration::preview).hasMessage("STORAGE_REFERENCE_CHANGED");
    }

    private static final String INSERT_LOCATION =
            "INSERT INTO work_storage_locations(target_path, location_uri, object_key, windows_path_key) VALUES(?,?,?,?)";

    private void insertLocation(String path, String key) {
        sql.update(INSERT_LOCATION, path, THIRD, key, windowsPathKey(path));
    }

    private static String windowsPathKey(String path) {
        return java.io.File.separatorChar == '\\' ? PathPrefixCodec.windowsKey(path) : null;
    }

    @BeforeEach void setUp() throws Exception {
        previous = System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, root.resolve("runtime").toString());
        pool = openPool();
        bindLibrary(root.resolve("works") + "/{artwork_id}");
        var messages = TestI18nBeans.appMessages();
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
        long externalRecordTime = 1_700_000_000_101L;
        sql.update("INSERT INTO artworks(artwork_id,title,folder,count,extensions,time) VALUES(43,'b',?,1,'jpg',?)",
                root.toString(), externalRecordTime);
        sql.update("INSERT INTO external_work_files(reference_id,work_type,work_id,page,root_path,file_path,record_time) VALUES('ref','ARTWORK',43,0,?,?,?)",
                root.toString(), external.toString(), externalRecordTime);
        var dir = Files.createDirectory(root.resolve("novel-7"));
        novel = Files.writeString(dir.resolve("story.txt"), "novel bytes");
        Files.writeString(dir.resolve("embed_9.png"), "image bytes");
        Files.writeString(dir.resolve("notes.txt"), "user notes");
        sql.update("INSERT INTO novels(novel_id,title,folder,count,extensions,time,file_base_name,raw_content) VALUES(7,'n',?,1,'txt',102,'story','original text')", dir.toString());
        sql.update("INSERT INTO novel_images(novel_id,image_id,ext) VALUES(7,'9','png')");
    }

    private void bindLibrary(String template) {
        var registry = DatabaseSchemaRegistry.forBuiltInPlugins();
        main = DatabaseProviderTestFixtures.main(pool, registry);
        var messages = TestI18nBeans.appMessages();
        sql = new JdbcTemplate(pool);
        var initializer = DatabaseProviderTestFixtures.initializer(sql, registry.contributions(), registry.mergedSchema(), messages, event -> {});
        initializer.initialize();
        var config = new DownloadConfig();
        config.setRootFolder(template);
        codec = new PathPrefixCodec(new PathPrefixMapper(main), config, messages);
        codec.init();
        locations = new WorkStorageLocations(main, codec);
        db = new PixivDatabase(new PixivMapper(main), messages, codec, initializer);
        db.init();
        var externalFiles = new ExternalWorkFiles(main, codec, initializer);
        directories = new DownloadDirectories(main, codec, initializer);
        var ops = new WorkStorageTransactions(storage, messages);
        media = new ArtworkMediaStoreImpl(main, initializer);
        var locator = new ArtworkFileLocator(db, config, messages, ops, media, externalFiles, directories);
        assets = new LocalWorkAssetService(new ArtworkFileService(db, locator, new ArtworkMediaDecoder(null, null), storage), locator, db,
                new NovelMetadataRepository(main, codec), config, messages, ops, externalFiles, directories, storage);
        cleanup = new WorkStorageCleanup(main, locations);
        migration = new WorkStorageMigration(storage, new WorkStorageInventory(main, db, codec, config), assets,
                locator, directories, new WorkStorageTransfer(storage), cleanup);
    }

    private void select(String target) {
        storage.configure(locations, new MockEnvironment().withProperty("download.storage-location", target));
    }

    @AfterEach void close() throws Exception {
        if (pool != null) pool.close();
        if (previous == null) System.clearProperty(RuntimeFiles.DATA_DIR_PROPERTY);
        else System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, previous);
    }

    @Test void pinnedSymbolicRootKeepsRemoteGalleryArchiveAndMigrationReferencesAfterRestart() throws Exception {
        String template = "./{artwork_id}";
        bindLibrary(template);
        select(THIRD);
        Path oldRoot = Path.of(codec.getSymbolicRootPath());
        Path folder = oldRoot.resolve("storage-pin-" + java.util.UUID.randomUUID());
        Path saved = folder.resolve("saved.jpg");
        Path extra = folder.resolve("extra.jpg");
        var ops = new WorkStorageTransactions(storage, TestI18nBeans.appMessages());
        var staged = Files.writeString(root.resolve("staged.jpg"), "pinned bytes");
        ops.changeFiles(Map.of(saved, staged), Set.of(), () -> {
            sql.update("UPDATE artworks SET moved=0, move_folder=NULL, folder=? WHERE artwork_id=42",
                    codec.encode(folder.toString()));
        });

        var reference = locations.find(saved).orElseThrow();
        assertThat(locations.descendants(folder)).containsExactly(saved);
        assertThat(ops.hasRegisteredBelow(folder)).isTrue();
        assertPinnedArtwork(saved, "pinned bytes");
        select("file:/");
        assertThat(migration.preview().files()).isOne();
        select(THIRD);
        ops.changeFiles(Map.of(extra, staged), Set.of(), () -> {});
        assertThat(sql.queryForObject("SELECT target_path FROM work_storage_locations WHERE object_key=?",
                String.class, reference.key())).startsWith("{0}/");

        var config = new DownloadConfig();
        config.setRootFolder(template);
        var registry = DatabaseSchemaRegistry.forBuiltInPlugins();
        var service = new PathPrefixMigrationService(codec, new PathPrefixMapper(main), registry.pathPrefixColumns(),
                config, TestI18nBeans.appMessages(), new org.springframework.jdbc.datasource.DataSourceTransactionManager(pool),
                main, directories);
        assertThat(service.pinSymbolicRoot(oldRoot.toString()).success()).isTrue();
        assertThat(sql.queryForObject("SELECT target_path FROM work_storage_locations WHERE object_key=?",
                String.class, reference.key())).doesNotStartWith("{0}/").endsWith("/" + folder.getFileName() + "/saved.jpg");
        assertThat(codec.isSymbolicRootActive()).isFalse();
        assertThat(locations.find(saved)).contains(reference);
        assertThat(locations.hasDescendant(folder)).isTrue();
        assertPinnedArtwork(saved, "pinned bytes");

        var next = Files.writeString(root.resolve("next.jpg"), "updated bytes");
        ops.changeFiles(Map.of(saved, next), Set.of(extra), () -> {});
        assertThat(locations.find(saved)).contains(reference);
        assertThat(locations.find(extra)).isEmpty();
        assertThat(locations.descendants(folder)).containsExactly(saved);
        assertThat(locations.hasDescendant(folder.resolve("sibling"))).isFalse();
        select("file:/");
        assertThat(migration.preview().files()).isOne();

        bindLibrary(root.resolve("new-root") + "/{artwork_id}");
        assertThat(assets.isReadOnly(WorkType.ARTWORK, 43)).isTrue();
        storage.register("memory", new ExternalCapabilityOwner("fourth-store", "fourth-store", 1, 1),
                new WorkStorageTransferTest.MemoryStore(), () -> true);
        select(FOURTH);
        assertThat(locations.find(saved)).contains(reference);
        assertThat(locations.hasDescendant(folder)).isTrue();
        assertThat(locations.descendants(folder)).containsExactly(saved);
        assertPinnedArtwork(saved, "updated bytes");
        assertThat(migration.preview().sources()).contains(new WorkStorageMigration.Source(THIRD, 1));
        assertThat(migration.migrate(FOURTH).works()).isEqualTo(2);
        assertThat(locations.find(saved).orElseThrow().location()).isEqualTo(URI.create(FOURTH));
        assertThat(storage.stat(reference)).isEmpty();
        assertPinnedArtwork(saved, "updated bytes");
    }

    private void assertPinnedArtwork(Path saved, String contents) throws Exception {
        assertThat(assets.rawFile(WorkType.ARTWORK, 42, 0).orElseThrow().path()).isEqualTo(saved);
        assertThat(assets.archiveSources(WorkType.ARTWORK, 42)).containsExactly(saved);
        assertThat(storage.<String>withFile(WorkStorageReference.file(saved), Files::readString)).isEqualTo(contents);
        var archives = new AdminArchiveService(new ArchiveConfig(), new DownloadConfig(), db,
                TestI18nBeans.appMessages(), Runnable::run, storage);
        assertThat(archives.hasArchiveFolder(saved.getParent())).isTrue();
        var archive = archives.getArchive(archives.triggerAdminArchive(List.of(saved.getParent())));
        assertThat(archive.getStatus()).isEqualTo("ready");
        try (var zip = new java.util.zip.ZipFile(archive.getArchivePath().toFile())) {
            var entry = zip.getEntry(saved.getParent().getFileName() + "/" + saved.getFileName());
            assertThat(entry).isNotNull();
            assertThat(new String(zip.getInputStream(entry).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
                    .isEqualTo(contents);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"remote", "local", "remote-with-reference"})
    void cleanupFollowsRelocatedPrefixWhileKeepingPhysicalSource(String destination) throws Exception {
        Path originalFolder = page.getParent();
        Files.delete(originalFolder.resolve("42.meta.json"));
        var mapper = new PathPrefixMapper(main);
        long oldPrefix = codec.getOrCreatePrefixId(originalFolder.toString());
        sql.update("UPDATE artworks SET move_folder=? WHERE artwork_id=42", "{" + oldPrefix + "}");
        boolean localTarget = destination.equals("local");
        if (localTarget) assertThat(migration.migrate(THIRD).works()).isEqualTo(2);
        var source = locations.find(page).orElseGet(() -> WorkStorageReference.file(page));
        var target = localTarget ? WorkStorageReference.file(page) : WorkStorage.newReference(URI.create(THIRD), page);
        var transfer = new WorkStorageTransfer(storage);
        transfer.copy(Map.of(page, source), Map.of(page, target), hashes ->
                cleanup.switchReferences(WorkStorageInventory.Kind.ARTWORK, 42, Map.of(page, source),
                        Map.of(page, target), hashes, () -> {}));
        assertThat(cleanup.count()).isOne();

        Path relocatedFolder = Files.createDirectory(root.resolve("relocated"));
        Path relocated = relocatedFolder.resolve(page.getFileName());
        if (localTarget) Files.move(page, relocated);
        else Files.writeString(relocated, "independent local file");
        var configuration = new DownloadConfig();
        configuration.setRootFolder(root.resolve("works") + "/{artwork_id}");
        var registry = DatabaseSchemaRegistry.forBuiltInPlugins();
        var prefixes = new PathPrefixMigrationService(codec, mapper, registry.pathPrefixColumns(), configuration,
                TestI18nBeans.appMessages(), new org.springframework.jdbc.datasource.DataSourceTransactionManager(pool),
                main, directories);
        assertThat(prefixes.apply(List.of(new PathPrefixMigrationService.PathPrefixUpdate(oldPrefix,
                relocatedFolder.toString())), List.of()).success()).isTrue();

        bindLibrary(root.resolve("works") + "/{artwork_id}");
        select(localTarget ? "file:/" : THIRD);
        var ops = new WorkStorageTransactions(storage, TestI18nBeans.appMessages());
        var replacement = Files.writeString(root.resolve("unrelated-source"), "replacement");
        assertThatThrownBy(() -> ops.changeFiles(Map.of(relocated, replacement), Set.of(), () -> fail("Pending target was written")))
                .hasMessage("STORAGE_CLEANUP_PENDING");
        assertThat(ops.deleteAtomically(List.of(page), () -> fail("Pending original was deleted"))).isFalse();
        var affected = new java.util.ArrayList<>(java.util.stream.IntStream.range(0, 130)
                .mapToObj(index -> relocatedFolder.resolve("unrelated-" + index + ".jpg")).toList());
        locations.requireNoPending(affected);
        affected.add(relocated);
        assertThatThrownBy(() -> locations.requireNoPending(affected)).hasMessage("STORAGE_CLEANUP_PENDING");
        assertThat(storage.stat(source)).isPresent();
        assertThat(assets.rawFile(WorkType.ARTWORK, 42, 0).orElseThrow().path()).isEqualTo(relocated);
        boolean sharedSource = destination.equals("remote-with-reference");
        if (!localTarget) {
            assertThatThrownBy(() -> directories.requireImportable(List.of(page)))
                    .isInstanceOfSatisfying(top.sywyar.pixivdownload.core.work.directory.DirectoryTemplateException.class,
                            conflict -> assertThat(conflict.reason()).isEqualTo("occupied"));
            directories.requireImportable(List.of(external));
        }
        if (sharedSource) {
            // The legacy reference already exists before cleanup acquires its physical-source reservation.
            sql.update("UPDATE external_work_files SET file_path=? WHERE reference_id='ref'", page.toString());
            var result = migration.migrate(THIRD);
            assertThat(result.works()).isOne();
            assertThat(result.cleanupReasons()).containsExactlyEntriesOf(Map.of("STORAGE_PATH_OCCUPIED", 1L));
            assertThat(cleanup.count()).isOne();
            assertThat(page).hasContent("page bytes");
            assertThat(assets.rawFile(WorkType.ARTWORK, 43, 0)).hasValueSatisfying(file -> assertThat(file.path()).isEqualTo(page));
            sql.update("UPDATE external_work_files SET file_path=? WHERE reference_id='ref'", external.toString());
        }
        if (localTarget) {
            Files.writeString(relocated, "edited");
            var result = migration.migrate("file:/");
            assertThat(result.works()).isOne();
            assertThat(result.cleanupReasons()).containsExactlyEntriesOf(Map.of("STORAGE_CHECKSUM_MISMATCH", 1L));
            assertThat(storage.stat(source)).isPresent();
            Files.writeString(relocated, "page bytes");
        }
        assertThat(migration.migrate(localTarget ? "file:/" : THIRD).works()).isEqualTo(localTarget || sharedSource ? 0 : 1);
        assertThat(cleanup.count()).isZero();
        assertThat(storage.stat(source)).isEmpty();
        assertThat(storage.<String>withFile(WorkStorageReference.file(relocated), Files::readString)).isEqualTo("page bytes");
        if (!localTarget) assertThat(relocated).hasContent("independent local file");
        assertThat(assets.hasCompleteFiles(WorkType.NOVEL, 7)).isTrue();
    }

    @Test void novelCompletenessKeepsTheProviderReasonForSchedulePreflight() throws Exception {
        assertThat(migration.migrate(THIRD).works()).isEqualTo(2);
        var owner = new ExternalCapabilityOwner("third-store", "third-store", 1, 1);
        storage.withdraw(owner);
        assertThatThrownBy(() -> assets.hasCompleteFiles(WorkType.NOVEL, 7))
                .isInstanceOfSatisfying(java.io.UncheckedIOException.class, failure ->
                        assertThat(failure.getCause()).isInstanceOfSatisfying(WorkStorageUnavailableException.class,
                                reason -> assertThat(reason.reason()).isEqualTo(WorkStorageUnavailableException.Reason.PROVIDER_UNAVAILABLE)));

        var disconnected = org.mockito.Mockito.mock(WorkStorageProvider.class);
        org.mockito.Mockito.when(disconnected.stat(org.mockito.ArgumentMatchers.any())).thenThrow(
                new WorkStorageUnavailableException("memory", WorkStorageUnavailableException.Reason.NETWORK, null, true));
        storage.register("memory", owner, disconnected, () -> true);
        assertThatThrownBy(() -> assets.hasCompleteFiles(WorkType.NOVEL, 7))
                .isInstanceOfSatisfying(java.io.UncheckedIOException.class, failure ->
                        assertThat(failure.getCause()).isInstanceOfSatisfying(WorkStorageUnavailableException.class, reason -> {
                            assertThat(reason.reason()).isEqualTo(WorkStorageUnavailableException.Reason.NETWORK);
                            assertThat(reason.isTransientNetworkFailure()).isTrue();
                        }));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void migrationRefusesAnUnattributedRemoteObject(boolean remoteDestination) throws Exception {
        var ops = new WorkStorageTransactions(storage, TestI18nBeans.appMessages());
        Path folder = root.resolve("unattributed");
        Path jpg = folder.resolve("p0.jpg");
        Path source = Files.writeString(root.resolve("downloaded.jpg"), "unattributed original");
        directories.claimIf(WorkType.ARTWORK, 54, folder, () -> true);
        ops.changeFiles(Map.of(jpg, source), Set.of(), Set.of(jpg), () -> {});
        var original = locations.find(jpg).orElseThrow();

        storage.register("memory", new ExternalCapabilityOwner("fourth-store", "fourth-store", 1, 1),
                new WorkStorageTransferTest.MemoryStore(), () -> true);
        select(remoteDestination ? FOURTH : "file:/");
        assertThatThrownBy(migration::preview).hasMessage("STORAGE_INCOMPLETE_WORK");
        assertThat(locations.find(jpg)).contains(original);
        assertThat(storage.stat(original)).isPresent();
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
        assertThat(migration.migrate(THIRD)).isEqualTo(new WorkStorageMigration.Result(3, 3, 0, 0, 0, Map.of()));
        assertThat(db.partialArtwork(53).verifiedFiles(Set.of(0, 1), storage)).containsOnlyKeys(1);
        assertThat(storage.<String>withFile(WorkStorageReference.file(bookCover), Files::readString)).isEqualTo("book cover");
        assertThat(storage.<String>withFile(WorkStorageReference.file(mangaCover), Files::readString)).isEqualTo("manga cover");
        for (Path file : List.of(selected, bookCover, mangaCover)) assertThat(file).doesNotExist();

        select("file:/");
        assertThat(migration.migrate("file:/")).isEqualTo(new WorkStorageMigration.Result(5, 7, 0, 0, 0, Map.of()));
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
        var partial = migration.migrate(THIRD);
        assertThat(partial.works()).isOne();
        assertThat(partial.cleanupReasons()).containsExactlyEntriesOf(Map.of("STORAGE_SOURCE_CHANGED", 1L));
        assertThat(page).hasContent("edited externally");
        Files.writeString(page, "page bytes");
        assertThat(migration.migrate(THIRD).works()).isZero();
        assertThat(page).doesNotExist();
        assertThat(cleanup.count()).isZero();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void occupiedCleanupPreservesItsRecordsAndDoesNotBlockAnIndependentWork(boolean novelConflict) throws Exception {
        var type = novelConflict ? WorkType.NOVEL : WorkType.ARTWORK;
        long id = novelConflict ? 7 : 42;
        var kind = novelConflict ? WorkStorageInventory.Kind.NOVEL : WorkStorageInventory.Kind.ARTWORK;
        var files = assets.migrationSources(type, id);
        var sources = new java.util.LinkedHashMap<Path, WorkStorageReference>();
        var switched = new java.util.LinkedHashMap<Path, WorkStorageReference>();
        for (Path file : files) {
            sources.put(file, WorkStorageReference.file(file));
            switched.put(file, WorkStorage.newReference(URI.create(THIRD), file));
        }
        new WorkStorageTransfer(storage).copy(sources, switched, hashes ->
                cleanup.switchReferences(kind, id, sources, switched, hashes, () -> {
                    if (novelConflict) assets.recordNovelMigration(id, files);
                }));

        storage.register("memory", new ExternalCapabilityOwner("fourth-store", "fourth-store", 1, 1),
                new WorkStorageTransferTest.MemoryStore(), () -> true);
        select(FOURTH);
        var occupied = novelConflict ? directories.reserveNovelDeletion(id, novel.getParent())
                : directories.reserveDeletion(List.of(page));
        Path independent = novelConflict ? page : novel;
        long pending = novelConflict ? 2 : 1;
        var reasons = Map.of(novelConflict ? "STORAGE_OWNERSHIP_CONFLICT" : "STORAGE_PATH_OCCUPIED", pending);
        try (occupied) {
            assertThat(migration.migrate(FOURTH)).isEqualTo(new WorkStorageMigration.Result(1, 2, pending, 1, 2, reasons));
            assertThat(locations.find(independent).orElseThrow().location()).isEqualTo(URI.create(FOURTH));
            for (Path path : files) assertThat(locations.find(path)).contains(switched.get(path));
            assertThat(novelConflict ? novel : page).exists();
            assertThat(cleanup.count()).isEqualTo(pending);

            assertThat(migration.migrate(FOURTH)).isEqualTo(new WorkStorageMigration.Result(0, 0, pending, 1, 2, reasons));
            assertThat(cleanup.count()).isEqualTo(pending);
        }
        assertThat(migration.migrate(FOURTH)).isEqualTo(new WorkStorageMigration.Result(1, 2, 0, 0, 0, Map.of()));
        for (Path path : files) {
            assertThat(path).doesNotExist();
            assertThat(locations.find(path).orElseThrow().location()).isEqualTo(URI.create(FOURTH));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void missingLocalNovelDirectoryAllowsAnotherWorkToMigrateThroughTheJob(boolean remoteDestination) throws Exception {
        migration.migrate(THIRD);
        var sources = switchToLocal(WorkStorageInventory.Kind.NOVEL, WorkType.NOVEL, 7);
        Path displaced = Files.move(novel.getParent(), root.resolve("displaced-novel"));
        storage.register("memory", new ExternalCapabilityOwner("fourth-store", "fourth-store", 1, 1),
                new WorkStorageTransferTest.MemoryStore(), () -> true);
        String destination = remoteDestination ? FOURTH : "file:/";
        select(destination);
        var jobs = new top.sywyar.pixivdownload.gui.config.StorageMigrationJobs(migration,
                (namespace, locale, key) -> java.util.Optional.empty());
        var preview = jobs.preview();
        assertThat(preview.works()).isEqualTo(remoteDestination ? 2 : 1);
        var running = jobs.start(preview.token());
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(15), () -> {
            while (jobs.current().orElseThrow().active()) Thread.sleep(10);
        });
        var result = jobs.current().orElseThrow();
        assertThat(result.id()).isEqualTo(running.id());
        var expected = remoteDestination ? top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration.State.PARTIAL
                : top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration.State.SUCCEEDED;
        assertThat(result.state()).isEqualTo(expected);
        assertThat(result.works()).isOne();
        assertThat(result.blockedWorks()).isEqualTo(remoteDestination ? 1 : 0);
        assertThat(result.blockedFiles()).isEqualTo(remoteDestination ? sources.size() : 0);
        assertThat(result.pendingCleanup()).isEqualTo(sources.size());
        assertThat(result.cleanupReasons()).containsExactlyEntriesOf(Map.of("FILE_MISSING", (long) sources.size()));
        if (remoteDestination) assertThat(locations.find(page)).hasValueSatisfying(ref -> assertThat(ref.location()).isEqualTo(URI.create(FOURTH)));
        else assertThat(locations.find(page)).isEmpty();
        assertThat(storage.<String>withFile(WorkStorageReference.file(page), Files::readString)).isEqualTo("page bytes");
        assertThat(novel).doesNotExist();
        assertThat(locations.find(novel)).isEmpty();
        for (var ref : sources.values()) assertThat(storage.stat(ref)).isPresent();
        Files.move(displaced, novel.getParent());
        assertThat(migration.migrate(destination).pendingCleanup()).isZero();
        for (var ref : sources.values()) assertThat(storage.stat(ref)).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void incompleteNeighborOwnershipKeepsTheCleanupRecordAndAllowsAnIndependentMigration(boolean remoteDestination) throws Exception {
        migration.migrate(THIRD);
        var sources = switchToLocal(WorkStorageInventory.Kind.ARTWORK, WorkType.ARTWORK, 42);
        String folder = codec.encode(page.getParent().toString());
        sql.update("INSERT INTO artworks(artwork_id,title,folder,count,extensions,time) VALUES(44,'neighbor',?,2,'jpg',103)", folder);
        sql.update("INSERT INTO artwork_file_names VALUES(44,0,'neighbor')");
        storage.register("memory", new ExternalCapabilityOwner("fourth-store", "fourth-store", 1, 1),
                new WorkStorageTransferTest.MemoryStore(), () -> true);
        String destination = remoteDestination ? FOURTH : "file:/";
        select(destination);
        var jobs = new top.sywyar.pixivdownload.gui.config.StorageMigrationJobs(migration,
                (namespace, locale, key) -> java.util.Optional.empty());
        var preview = jobs.preview();
        assertThat(preview.works()).isEqualTo(remoteDestination ? 3 : 1);
        var running = jobs.start(preview.token());
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(20))
                .until(() -> !jobs.current().orElseThrow().active());
        var surviving = jobs.current().orElseThrow();
        assertThat(surviving.id()).isEqualTo(running.id());
        var expected = remoteDestination ? top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration.State.PARTIAL
                : top.sywyar.pixivdownload.plugin.api.gui.DesktopWorkStorageMigration.State.SUCCEEDED;
        assertThat(surviving.state()).isEqualTo(expected);
        assertThat(surviving.works()).isOne();
        assertThat(surviving.blockedWorks()).isEqualTo(remoteDestination ? 2 : 0);
        assertThat(surviving.blockedFiles()).isEqualTo(remoteDestination ? sources.size() : 0);
        assertThat(surviving.cleanupReasons()).containsExactlyEntriesOf(Map.of("STORAGE_OWNERSHIP_CONFLICT", (long) sources.size()));
        assertThat(page).hasContent("page bytes");
        assertThat(locations.find(page)).isEmpty();
        if (remoteDestination) {
            assertThat(novel).doesNotExist();
            assertThat(locations.find(novel)).hasValueSatisfying(ref -> assertThat(ref.location()).isEqualTo(URI.create(FOURTH)));
        } else assertThat(locations.find(novel)).isEmpty();
        assertThat(storage.<String>withFile(WorkStorageReference.file(novel), Files::readString)).isEqualTo("novel bytes");
        assertThat(cleanup.count()).isEqualTo(sources.size());
        for (var ref : sources.values()) assertThat(storage.stat(ref)).isPresent();
        sql.update("INSERT INTO artwork_file_names VALUES(44,1,'neighbor-other')");
        if (remoteDestination) {
            Files.writeString(page.resolveSibling("neighbor.jpg"), "neighbor first page");
            Files.writeString(page.resolveSibling("neighbor-other.jpg"), "neighbor second page");
        }
        assertThat(migration.migrate(destination).pendingCleanup()).isZero();
        for (var ref : sources.values()) assertThat(storage.stat(ref)).isEmpty();
    }

    private Map<Path, WorkStorageReference> switchToLocal(WorkStorageInventory.Kind kind, WorkType type, long workId)
            throws Exception {
        var files = assets.migrationSources(type, workId);
        var sources = new java.util.LinkedHashMap<Path, WorkStorageReference>();
        var targets = new java.util.LinkedHashMap<Path, WorkStorageReference>();
        for (Path file : files) {
            sources.put(file, locations.find(file).orElseThrow());
            targets.put(file, WorkStorageReference.file(file));
        }
        new WorkStorageTransfer(storage).copy(sources, targets, hashes ->
                cleanup.switchReferences(kind, workId, sources, targets, hashes, () -> {
                    if (type == WorkType.NOVEL) assets.recordNovelMigration(workId, files);
                }));
        return sources;
    }

    @Test void readOnlyCompletenessUsesTheLocalBytesForBothWorkTypes() throws Exception {
        migration.migrate(THIRD);
        sql.update("UPDATE external_work_files SET file_path=? WHERE reference_id='ref'", page.toString());
        sql.update("INSERT INTO external_work_files(reference_id,work_type,work_id,page,root_path,file_path,record_time) VALUES('novel-ref','NOVEL',7,0,?,?,102)",
                novel.getParent().toString(), novel.toString());
        Files.write(page, new byte[0]);
        Files.write(novel, new byte[0]);
        assertThat(assets.hasCompleteFiles(WorkType.ARTWORK, 43)).isFalse();
        assertThat(assets.hasCompleteFiles(WorkType.NOVEL, 7)).isFalse();

        storage.withdraw(new ExternalCapabilityOwner("third-store", "third-store", 1, 1));
        Files.writeString(page, "local page");
        Files.writeString(novel, "local novel");
        assertThat(assets.hasCompleteFiles(WorkType.ARTWORK, 43)).isTrue();
        assertThat(assets.hasCompleteFiles(WorkType.NOVEL, 7)).isTrue();
    }

    @Test void archiveWithDeletionKeepsBothContentsAtTheSharedLogicalPath() throws Exception {
        migration.migrate(THIRD);
        var remote = locations.find(page).orElseThrow();
        Files.writeString(page, "local external bytes");
        sql.update("UPDATE external_work_files SET file_path=? WHERE reference_id='ref'", page.toString());
        var messages = TestI18nBeans.appMessages();
        var config = new ArchiveConfig();
        var archives = new AdminArchiveService(config, new DownloadConfig(), db, messages, Runnable::run, storage);
        var queries = org.mockito.Mockito.mock(top.sywyar.pixivdownload.core.work.service.WorkQueryService.class);
        org.mockito.Mockito.when(queries.hasActiveWork(WorkType.ARTWORK, 42L)).thenReturn(true);
        org.mockito.Mockito.when(queries.hasActiveWork(WorkType.ARTWORK, 43L)).thenReturn(true);
        var novels = new NovelMetadataRepository(main, codec);
        var deletion = org.mockito.Mockito.spy(new top.sywyar.pixivdownload.core.metadata.CoreWorkDeletionService(queries, assets, db, novels, messages));
        var exporter = new top.sywyar.pixivdownload.archive.AdminArchiveExportServiceAdapter(archives, config, deletion, db, novels, assets);
        var entries = new java.util.ArrayList<top.sywyar.pixivdownload.core.archive.ArchiveExportEntry>();
        entries.add(top.sywyar.pixivdownload.core.archive.ArchiveExportEntry.externalFile(page, "43/saved.jpg", 43L));
        for (Path file : assets.archiveSources(WorkType.ARTWORK, 42))
            entries.add(top.sywyar.pixivdownload.core.archive.ArchiveExportEntry.file(file, "42/" + file.getFileName(), 42L));
        var result = exporter.export(new top.sywyar.pixivdownload.core.archive.ArchiveExportRequest(entries,
                "artworks", 2, entries.size(), "zip",
                new top.sywyar.pixivdownload.core.archive.ArchiveWorkDeletion("ARTWORK", List.of(43L, 42L))));
        var archive = archives.getArchive(result.archiveToken());
        assertThat(archive.getStatus()).isEqualTo("ready");
        try (var zip = new java.util.zip.ZipFile(archive.getArchivePath().toFile());
             var external = zip.getInputStream(zip.getEntry("43/saved.jpg"));
             var managed = zip.getInputStream(zip.getEntry("42/saved.jpg"))) {
            assertThat(external).hasContent("local external bytes");
            assertThat(managed).hasContent("page bytes");
        }
        assertThat(page).hasContent("local external bytes");
        assertThat(db.getArtwork(43L).deleted()).isTrue();
        // The path reservation still protects the retained external reference.
        assertThat(db.getArtwork(42L).deleted()).isFalse();
        var expectedRemoteHash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest("page bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        org.mockito.Mockito.verify(deletion).deleteArchived(org.mockito.ArgumentMatchers.eq(WorkType.ARTWORK),
                org.mockito.ArgumentMatchers.eq(42L), org.mockito.ArgumentMatchers.argThat(hashes -> expectedRemoteHash.equals(hashes.get(page))));
        assertThat(storage.stat(remote)).isPresent();
        assertThat(archive.getSourceDeletion().status()).isEqualTo("partial");
        assertThat(archive.getSourceDeletion().deletedWorks()).isOne();
    }

    @Test void galleryKeepsReadOnlyPagesOnTheirRegisteredLocalFile() throws Exception {
        migration.migrate(THIRD);
        Files.writeString(page, "read-only local bytes");
        sql.update("UPDATE external_work_files SET file_path=? WHERE reference_id='ref'", page.toString());
        var guestAccess = org.mockito.Mockito.mock(top.sywyar.pixivdownload.setup.guest.GuestAccessGuard.class);
        var controller = new WorkAssetFileController(assets, guestAccess, storage, db);
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        try (var original = controller.getRawFile(43L, 0, request).getBody().getInputStream();
             var preview = controller.getImage(43L, 0, request).getBody().getInputStream();
             var managed = controller.getRawFile(42L, 0, request).getBody().getInputStream()) {
            assertThat(original).hasContent("read-only local bytes");
            assertThat(preview).hasContent("read-only local bytes");
            assertThat(managed).hasContent("page bytes");
        }
        var archiveService = new AdminArchiveService(new ArchiveConfig(), new DownloadConfig(), db,
                TestI18nBeans.appMessages(), Runnable::run, storage);
        var archiveCompleted = new java.util.concurrent.atomic.AtomicBoolean();
        var archive = archiveService.getArchive(archiveService.triggerAdminFileArchive(List.of(
                top.sywyar.pixivdownload.core.archive.ArchiveExportEntry.externalFile(page, "page.jpg", 43L)),
                "artworks", 1, () -> archiveCompleted.set(true)));
        assertThat(archiveCompleted).isTrue();
        try (var zip = new java.util.zip.ZipFile(archive.getArchivePath().toFile());
             var content = zip.getInputStream(zip.getEntry("page.jpg"))) {
            assertThat(content).hasContent("read-only local bytes");
        }

        var image = new java.awt.image.BufferedImage(16, 16, java.awt.image.BufferedImage.TYPE_INT_RGB);
        assertThat(javax.imageio.ImageIO.write(image, "jpeg", page.toFile())).isTrue();
        var decoder = new ArtworkMediaDecoder(null, null);
        var externalFiles = new ExternalWorkFiles(main, codec, null);
        var locator = new ArtworkFileLocator(db, new DownloadConfig(), TestI18nBeans.appMessages(),
                new WorkStorageTransactions(storage, TestI18nBeans.appMessages()), media, externalFiles, directories);
        var hashes = new top.sywyar.pixivdownload.core.hash.ArtworkHashService(
                new top.sywyar.pixivdownload.core.hash.ImageHashMapper(main), locator, TestI18nBeans.appMessages(),
                new DataSourceTransactionManager(pool), decoder, codec, storage);
        var expected = top.sywyar.pixivdownload.core.hash.ImageHasher.hash(page).orElseThrow();
        assertThat(hashes.recordArtworkHashes(43L, () -> db.getArtwork(43L))).hasValue(1);
        assertThat(sql.queryForObject("SELECT dhash FROM artwork_image_hashes WHERE artwork_id=43 AND page=0", Long.class))
                .isEqualTo(expected.dHash());
        var thumbnail = controller.getThumbnail(43L, 0, 128, false, request);
        try (var bytes = thumbnail.getBody().getInputStream()) {
            assertThat(javax.imageio.ImageIO.read(bytes).getWidth()).isPositive();
        }
        Files.delete(page);
        assertThat(controller.getRawFile(43L, 0, request).getStatusCode().value()).isEqualTo(404);
    }

    @Test void restoredAbsoluteRegistrationsResolveByFileAndDirectory() {
        Path folder = root.resolve("frozen");
        Path file = folder.resolve("Page.jpg");
        insertLocation(file.toString().replace(java.io.File.separatorChar, '/'), "frozen-object");
        var reference = new WorkStorageReference(URI.create(THIRD), "frozen-object");
        assertThat(locations.find(file)).contains(reference);
        if (java.io.File.separatorChar == '\\')
            assertThat(locations.find(root.resolve("FROZEN/page.JPG"))).contains(reference);
        assertThat(locations.descendants(folder)).containsExactly(file);
    }

    @Test void recoveryStopsWhenTheMainDatabaseIsUnavailable() throws Exception {
        assertThatThrownBy(() -> migration.migrate(THIRD, () -> false, (works, files) -> {
            throw new CancellationException();
        })).isInstanceOf(CancellationException.class);
        var unavailable = org.mockito.Mockito.spy(cleanup);
        org.mockito.Mockito.doThrow(new top.sywyar.pixivdownload.core.database.DatabaseUnavailableException())
                .when(unavailable).current(org.mockito.ArgumentMatchers.anyString());
        org.springframework.test.util.ReflectionTestUtils.setField(migration, "cleanup", unavailable);

        assertThatThrownBy(() -> migration.migrate(THIRD))
                .isInstanceOf(top.sywyar.pixivdownload.core.database.DatabaseUnavailableException.class);
        assertThat(locations.find(novel)).isEmpty();
        assertThat(novel).hasContent("novel bytes");
        assertThat(page).hasContent("page bytes");
        assertThat(cleanup.count()).isEqualTo(2);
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

@org.junit.jupiter.api.Tag("postgres")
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
