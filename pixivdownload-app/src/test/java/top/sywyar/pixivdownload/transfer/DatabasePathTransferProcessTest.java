package top.sywyar.pixivdownload.transfer;

import org.junit.jupiter.api.*;
import top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures;
import top.sywyar.pixivdownload.core.db.pathprefix.PathPrefix;
import top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixCodec;
import top.sywyar.pixivdownload.core.db.schema.CoreMigrationSchema;
import top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry;
import top.sywyar.pixivdownload.core.importing.LocalImportService;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.plugin.api.gui.importing.LocalArtworkImports;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

@DisplayName("数据库归档的路径映射与画廊恢复")
@org.junit.jupiter.api.Tag("archive")
@Tag("process")
class DatabasePathTransferProcessTest extends DatabaseTransferFixture {
    @org.junit.jupiter.api.io.TempDir static Path archives;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(Collision.class)
    @DisplayName("跨进程恢复生成目标平台路径键，拒绝托管与外部路径碰撞")
    void mapsDatabasePathsAcrossProcesses(Collision collision) throws Exception {
        verifyDatabasePathRestore(false, collision);
    }

    enum Collision { NONE, TWO_MANAGED, EXTERNAL_AND_MANAGED }

    @Test void readsRestoredArtworkThroughTheGallery() throws Exception {
        Path archive = root.resolve("gallery.pdbackup");
        boolean windows = java.io.File.separatorChar == '\\';
        exportGallery(archive, windows);
        restoreGallery(archive, windows, "plain");
        if (!windows) {
            restoreGallery(archive, false, "link");
            restoreGallery(archive, false, "child-link");
        }
    }

    @Test
    @org.junit.jupiter.api.Tag("windows")
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
    void rejectsArchivedPosixNameBeforeReplacingWindowsDatabase() throws Exception {
        Path source = setup("historical-posix", "gallery", 8111);
        var target = DatabaseProviderTestFixtures.sqlite(source.resolve("main.db"));
        try (var conn = target.openConnection(); var sql = conn.createStatement()) {
            target.migrationEndpoint().target().applySchema(conn, CoreMigrationSchema.create(DatabaseSchemaRegistry.forBuiltInPlugins(), true), true);
            sql.executeUpdate("INSERT INTO path_prefixes(id,path) VALUES(7,'/library/seven')");
            sql.executeUpdate("INSERT INTO external_work_files(reference_id,work_type,work_id,page,root_path,file_path,record_time) "
                    + "VALUES('ref2','ARTWORK',2,0,'{7}','{7}/portrait:blue.jpg',2)");
        }
        Path archive = root.resolve("historical.pdbackup");
        assertRun(source, "export", archive);
        restoreGallery(archive, false, "plain");
    }

    void exportGallery(Path archive, boolean windows) throws Exception {
        Path source = setup("source-gallery", "gallery", 8111);
        Path zero = Files.createDirectory(source.resolve("zero")), seven = Files.createDirectory(zero.resolve("seven"));
        Files.writeString(source.resolve("config/config.yaml"), "download.root-folder: " + json.writeValueAsString(zero + "/{artwork_id}") + "\n",
                StandardOpenOption.APPEND);
        var target = DatabaseProviderTestFixtures.sqlite(source.resolve("main.db"));
        try (var conn = target.openConnection()) {
            target.migrationEndpoint().target().applySchema(conn, CoreMigrationSchema.create(DatabaseSchemaRegistry.forBuiltInPlugins(), true), true);
            try (var prefix = conn.prepareStatement("INSERT INTO path_prefixes(id,path) VALUES(7,?)")) {
                prefix.setString(1, seven.toString()); prefix.executeUpdate();
            }
            var encoder = PathPrefixCodec.snapshot(zero.toString(), List.of(new PathPrefix(7, seven.toString())));
            var roots = List.of("{0}", "{7}", "{0}", "{7}", seven.toString(), "{0}");
            var files = List.of(windows ? "{0}\\volume\\one.jpg" : "{0}/volume\\one.jpg",
                    windows ? "{7}\\volume\\one.jpg" : encoder.encode(seven.resolve("volume\\one.jpg").toString()),
                    "{0}/volume/one.jpg", "{7}/volume/one.jpg", seven.resolve("volume/one.jpg").toString(), "{7}/6_p0.jpg");
            try (var artwork = conn.prepareStatement("INSERT INTO artworks(artwork_id,title,folder,count,extensions,time) VALUES(?,'one',?,1,'jpg',?)");
                 var ref = conn.prepareStatement("INSERT INTO external_work_files(reference_id,work_type,work_id,page,root_path,file_path,record_time) VALUES(?,'ARTWORK',?,0,?,?,?)")) {
                for (int i = 0; i < files.size(); i++) {
                    int id = i + 1;
                    artwork.setInt(1, id); artwork.setString(2, roots.get(i)); artwork.setInt(3, id); artwork.executeUpdate();
                    ref.setString(1, "ref" + id); ref.setInt(2, id); ref.setString(3, roots.get(i));
                    ref.setString(4, files.get(i)); ref.setInt(5, id); ref.executeUpdate();
                }
            }
        }
        createGalleryFiles(zero, seven, windows);
        assertGalleryFiles(source, zero, seven, windows, false);
        assertRun(source, "export", archive);
    }

    void restoreGallery(Path archive, boolean windowsSource, String mapping) throws Exception {
        Path target = setup("gallery-" + mapping, "original", 8222);
        Path library = Files.createDirectories(root.resolve("shared-library"));
        Path base = library;
        if (!mapping.equals("plain")) {
            Files.createSymbolicLink(target.resolve("link"), Files.createDirectories(library.resolve("nested")));
            base = target.resolve("link/..");
        }
        Path zero = (mapping.equals("child-link") ? library : base).resolve("zero"), seven = base.resolve("zero/seven");
        if (Files.notExists(seven)) {
            Files.createDirectories(seven);
            createGalleryFiles(zero, seven, windowsSource || java.io.File.separatorChar == '\\');
        }
        byte[] before = Files.readAllBytes(target.resolve("main.db"));
        assertRun(target, "prepare-paths", archive, zero.toString(), seven.toString());
        assertRun(target, "run", archive);
        var job = json.readTree(target.resolve("data/environment-transfers/pending.json").toFile());
        if (!windowsSource && java.io.File.separatorChar == '\\') {
            assertThat(job.required("status").asString()).isEqualTo("FAILED");
            assertThat(job.required("failureCode").asString()).isEqualTo("transfer.database-path-unrepresentable");
            assertThat(Files.readString(target.resolve("run.log"))).contains("table=external_work_files, column=file_path, archiveRow=");
            assertThat(Files.readAllBytes(target.resolve("main.db"))).isEqualTo(before);
            assertThat(tag(target.resolve("main.db"))).isEqualTo("original");
            return;
        }
        assertThat(job.required("status").asString()).isEqualTo("SUCCEEDED");
        assertGalleryFiles(target, zero, seven, windowsSource, true);
    }

    private static void createGalleryFiles(Path zero, Path seven, boolean windowsSource) throws Exception {
        Files.write(seven.resolve("6_p0.jpg"), new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff, 6});
        for (Path dir : List.of(zero, seven)) {
            Files.createDirectory(dir.resolve("volume"));
            Files.writeString(dir.resolve("volume/one.jpg"), dir.getFileName() + "-nested");
            if (!windowsSource) Files.writeString(dir.resolve("volume\\one.jpg"), dir.getFileName() + "-literal");
        }
    }

    private static void assertGalleryFiles(Path instance, Path zero, Path seven, boolean windowsSource, boolean rescan) throws Exception {
        var data = new org.springframework.jdbc.datasource.SingleConnectionDataSource("jdbc:sqlite:" + instance.resolve("main.db"), true);
        try {
            var db = DatabaseProviderTestFixtures.main(data);
            var config = new top.sywyar.pixivdownload.core.appconfig.DownloadConfig();
            String template = new top.sywyar.pixivdownload.gui.config.ConfigFileEditor(instance.resolve("config/config.yaml")).read("download.root-folder");
            if (template != null) config.setRootFolder(template);
            var codec = new PathPrefixCodec(new top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixMapper(db),
                    config, top.sywyar.pixivdownload.i18n.TestI18nBeans.appMessages());
            codec.init();
            var external = new top.sywyar.pixivdownload.core.asset.ExternalWorkFiles(db, codec, null);
            for (int id = 1; id <= 5; id++) {
                Path dir = id == 1 || id == 3 ? zero : seven;
                boolean literal = !windowsSource && id <= 2;
                Path found = external.file(top.sywyar.pixivdownload.core.work.model.WorkType.ARTWORK, id, 0);
                assertThat(found).as("gallery artwork %s", id).isNotNull();
                assertThat(Files.isSameFile(found, dir.resolve(literal ? "volume\\one.jpg" : "volume/one.jpg"))).isTrue();
                assertThat(Files.readString(found)).isEqualTo(dir.getFileName() + (literal ? "-literal" : "-nested"));
            }
            Path inner = external.file(WorkType.ARTWORK, 6, 0);
            assertThat(inner).isNotNull();
            assertThat(Files.isSameFile(inner, zero.resolve("seven/6_p0.jpg"))).isTrue();
            assertThat(Files.readAllBytes(inner)).containsExactly(0xff, 0xd8, 0xff, 6);
            if (rescan) {
                var messages = top.sywyar.pixivdownload.i18n.TestI18nBeans.appMessages();
                var sql = new org.springframework.jdbc.core.JdbcTemplate(data);
                var registry = DatabaseSchemaRegistry.forBuiltInPlugins();
                var initializer = DatabaseProviderTestFixtures.initializer(sql, registry.contributions(), registry.mergedSchema(), messages, event -> {});
                var database = new top.sywyar.pixivdownload.core.db.PixivDatabase(
                        new top.sywyar.pixivdownload.core.db.PixivMapper(db), messages, codec, initializer);
                var importer = new top.sywyar.pixivdownload.core.download.LocalWorkFileImporter(
                        new top.sywyar.pixivdownload.core.download.ArtworkDownloadHistoryAdapter(database), database, external,
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(data),
                        new top.sywyar.pixivdownload.core.download.DownloadLifecycleRegistry(), (id, name) -> {},
                        new top.sywyar.pixivdownload.core.asset.DownloadDirectories(db, codec, initializer));
                try (var service = new LocalImportService(new top.sywyar.pixivdownload.core.importing.LocalImportConfig(),
                        importer, database, external)) {
                    String pattern = "/{artwork_id}_p{page}.{extension}";
                    String original = seven.toRealPath() + pattern;
                    assertScan(service, List.of(original), LocalArtworkImports.Disposition.DUPLICATE);
                    Path extra = Files.createDirectory(instance.resolve("additional"));
                    sql.update("INSERT INTO external_work_files(reference_id,work_type,work_id,page,root_path,file_path,record_time) "
                            + "VALUES('old-missing','ARTWORK',6,1,'{7}','{7}/absent.jpg',6)");
                    Path added = Files.copy(inner, extra.resolve("6_p2.jpg"));
                    assertScan(service, List.of(original, extra + pattern), LocalArtworkImports.Disposition.SUPPLEMENT);
                    assertThat(external.files(WorkType.ARTWORK, 6)).containsExactly(inner, null, added);
                    assertThat(sql.queryForList("SELECT file_path FROM external_work_files WHERE work_id=6 AND page<2 ORDER BY page",
                            String.class)).containsExactly("{7}/6_p0.jpg", "{7}/absent.jpg");
                    Files.copy(inner, extra.resolve("6_p0.jpg"));
                    assertScan(service, List.of(extra + pattern), LocalArtworkImports.Disposition.CONFLICT);
                    assertThat(database.getArtwork(6).count()).isEqualTo(3);
                }
            }
        } finally { data.destroy(); }
    }

    private static void assertScan(LocalImportService service, List<String> templates,
            LocalArtworkImports.Disposition expected) throws Exception {
        var scan = service.scan(new LocalArtworkImports.Request(templates, List.of(6L), true, ""));
        awaitPhase(service, scan.id(), LocalArtworkImports.Phase.READY);
        var item = service.items(scan.id(), 0, 10).getFirst();
        assertThat(item.disposition()).isEqualTo(expected);
        if (expected == LocalArtworkImports.Disposition.CONFLICT) assertThat(item.reason()).isEqualTo("IMPORT_PAGE_CONFLICT");
        service.start(scan.id());
        awaitPhase(service, scan.id(), LocalArtworkImports.Phase.COMPLETED);
        var result = service.status(scan.id());
        assertThat(result.skipped()).isEqualTo(expected == LocalArtworkImports.Disposition.DUPLICATE ? 1 : 0);
        assertThat(result.imported()).isEqualTo(expected == LocalArtworkImports.Disposition.SUPPLEMENT ? 1 : 0);
        assertThat(result.failed()).isEqualTo(expected == LocalArtworkImports.Disposition.CONFLICT ? 1 : 0);
    }

    private static void awaitPhase(LocalImportService service, UUID id, LocalArtworkImports.Phase phase) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (service.status(id).phase() != phase && System.nanoTime() < deadline) Thread.sleep(10);
        assertThat(service.status(id).phase()).isEqualTo(phase);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void restoresSelectedDirectoriesThroughSymlinkParent() throws Exception {
        verifyDatabasePathRestore(true, Collision.NONE);
    }

    private void verifyDatabasePathRestore(boolean throughLink, Collision collision) throws Exception {
        Path source = setup("source", "source", 8111), target = setup("target", "old", 8222);
        Path base = target;
        if (throughLink) {
            Files.createSymbolicLink(target.resolve("link"), Files.createDirectories(target.resolve("real/nested")));
            base = target.resolve("link/..");
            Files.createDirectory(target.resolve("mapped-root"));
            Files.createDirectory(target.resolve("mapped-root/mapped-prefix"));
        }
        Path rootPath = base.resolve("mapped-root"), prefixPath = rootPath.resolve("mapped-prefix");
        Path physicalBase = throughLink ? target.resolve("real") : target;
        Path zero = Files.writeString(Files.createDirectory(physicalBase.resolve("mapped-root")).resolve("zero.jpg"), "zero");
        Path seven = Files.writeString(Files.createDirectory(zero.getParent().resolve("mapped-prefix")).resolve("seven.jpg"), "seven");
        Path bare = Files.writeString(seven.resolveSibling("bare.jpg"), "bare");
        Path caseProbe = Files.createFile(seven.resolveSibling("CaseProbe"));
        boolean caseAlias = Files.exists(caseProbe.resolveSibling("caseprobe"));
        Files.delete(caseProbe);
        String oldRoot = source.resolve("works").toString(), oldPrefix = source.resolve("works/other works").toString();
        Files.writeString(source.resolve("config/config.yaml"), "download.root-folder: " + json.writeValueAsString(oldRoot) + "\n",
                StandardOpenOption.APPEND);
        var endpoint = DatabaseProviderTestFixtures.sqlite(source.resolve("main.db")).migrationEndpoint();
        try (var connection = endpoint.target().openConnection(top.sywyar.pixivdownload.plugin.api.database.DatabaseConnectionTarget.OpenMode.READ_WRITE)) {
            endpoint.target().applySchema(connection, new top.sywyar.pixivdownload.plugin.api.database.migration.MigrationSchema(1,
                    top.sywyar.pixivdownload.core.db.schema.contribution.CoreSchemaContribution.CONTRIBUTION.tables(), List.of(), List.of()), true);
            try (var insert = connection.prepareStatement("INSERT INTO path_prefixes(id,path) VALUES(7,?)")) {
                insert.setString(1, oldPrefix); insert.executeUpdate();
            }
            try (var insert = connection.prepareStatement("INSERT INTO external_work_files "
                    + "(reference_id, work_type, work_id, page, root_path, file_path, record_time) "
                    + "VALUES(?, 'ARTWORK', ?, 0, ?, ?, 1)")) {
                for (int index = 0; index < 3; index++) {
                    insert.setString(1, "ref" + index); insert.setInt(2, index + 1);
                    insert.setString(3, index == 0 ? "{0}" : index == 1 ? "{7}" : oldRoot);
                    insert.setString(4, index == 0 ? "{0}/zero.jpg" : index == 1 ? "{7}/seven.jpg" : oldPrefix + "/bare.jpg");
                    insert.executeUpdate();
                }
            }
            try (var insert = connection.prepareStatement(
                    "INSERT INTO work_storage_locations(target_path,location_uri,object_key) VALUES(?, 's3://bucket', ?)")) {
                String cover = caseAlias || java.io.File.separatorChar == '\\' ? "remotepage.jpg" : "RemotePage.jpg";
                insert.setString(1, switch (collision) {
                    case NONE -> "{0}/RemoteCover.jpg";
                    case TWO_MANAGED -> "{0}/mapped-prefix/" + cover;
                    case EXTERNAL_AND_MANAGED -> "{0}/mapped-prefix/bare.jpg";
                });
                insert.setString(2, "cover"); insert.executeUpdate();
                insert.setString(1, "{7}/RemotePage.jpg"); insert.setString(2, "page"); insert.executeUpdate();
            }
            try (var update = connection.prepareStatement("UPDATE tags SET name=?")) {
                update.setString(1, oldPrefix); update.executeUpdate();
            }
        }
        Path archive = root.resolve("paths.pdbackup");
        assertRun(source, "export", archive);
        assertRun(target, "prepare-paths", archive, rootPath.toString(), prefixPath.toString());
        var preview = json.readTree(target.resolve("preview.json").toFile());
        assertThat(preview.path("databasePaths")).hasSize(2);
        byte[] before = Files.readAllBytes(target.resolve("main.db"));
        assertRun(target, "run", archive);
        if (collision != Collision.NONE) {
            var job = json.readTree(target.resolve("data/environment-transfers/pending.json").toFile());
            assertThat(job.path("failureCode").asString()).isEqualTo("transfer.database-path-collision");
            assertThat(tag(target.resolve("main.db"))).isEqualTo("old");
            assertThat(Files.readAllBytes(target.resolve("main.db"))).isEqualTo(before);
            assertThat(Files.readString(target.resolve("run.log"))).contains("work_storage_locations row 1",
                    collision == Collision.TWO_MANAGED ? "work_storage_locations row 2" : "ARTWORK 3 page 0");
            return;
        }
        assertThat(tag(target.resolve("main.db"))).isEqualTo(oldPrefix);
        try (var connection = DatabaseProviderTestFixtures.openExisting(target.resolve("main.db")); var sql = connection.createStatement()) {
            Path restoredPrefix;
            try (var rows = sql.executeQuery("SELECT path FROM path_prefixes WHERE id=7")) {
                assertThat(rows.next()).isTrue();
                restoredPrefix = Path.of(rows.getString(1));
                assertThat(Files.isSameFile(restoredPrefix, prefixPath)).isTrue();
            }
            var restored = PathPrefixCodec.snapshot(target.toString(), List.of(new PathPrefix(7, restoredPrefix.toString())));
            try (var rows = sql.executeQuery("SELECT target_path,windows_path_key FROM work_storage_locations ORDER BY object_key")) {
                assertThat(rows.next()).isTrue();
                String cover = zero.getParent().resolve("RemoteCover.jpg").toString().replace(java.io.File.separatorChar, '/');
                assertThat(rows.getString("target_path")).isEqualTo(cover);
                assertThat(rows.getString("windows_path_key")).isEqualTo(
                        java.io.File.separatorChar == '\\' ? PathPrefixCodec.windowsKey(cover) : null);
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString("target_path")).isEqualTo("{7}/RemotePage.jpg");
                assertThat(rows.getString("windows_path_key")).isEqualTo(
                        java.io.File.separatorChar == '\\' ? "{7}/REMOTEPAGE.JPG" : null);
                assertThat(rows.next()).isFalse();
            }
            try (var rows = sql.executeQuery("SELECT root_path,file_path FROM external_work_files ORDER BY reference_id")) {
                assertThat(rows.next()).isTrue(); assertThat(Files.isSameFile(Path.of(rows.getString(1)), rootPath)).isTrue();
                assertThat(Files.isSameFile(Path.of(rows.getString(2)), zero)).isTrue();
                assertThat(rows.next()).isTrue(); assertThat(rows.getString(1)).isEqualTo("{7}");
                assertThat(rows.getString(2)).isEqualTo("{7}/seven.jpg");
                assertThat(Files.isSameFile(Path.of(restored.resolve(rows.getString(2))), seven)).isTrue();
                assertThat(rows.next()).isTrue(); assertThat(Files.isSameFile(Path.of(rows.getString(1)), rootPath)).isTrue();
                assertThat(rows.getString(2)).isEqualTo("{7}/bare.jpg");
                assertThat(Files.isSameFile(Path.of(restored.resolve(rows.getString(2))), bare)).isTrue();
                assertThat(rows.next()).isFalse();
            }
        }
        if (throughLink) assertManagedRead(target, zero.getParent().resolve("RemoteCover.jpg"));
        try (var connection = DatabaseProviderTestFixtures.openExisting(source.resolve("main.db")); var sql = connection.createStatement();
                var row = sql.executeQuery("SELECT root_path FROM external_work_files WHERE reference_id='ref0'")) {
            assertThat(row.next()).isTrue(); assertThat(row.getString(1)).isEqualTo("{0}");
        }
    }

    private static void assertManagedRead(Path target, Path path) throws Exception {
        var data = new org.springframework.jdbc.datasource.SingleConnectionDataSource("jdbc:sqlite:" + target.resolve("main.db"), true);
        try {
            var db = DatabaseProviderTestFixtures.main(data);
            var config = new top.sywyar.pixivdownload.core.appconfig.DownloadConfig();
            var codec = new PathPrefixCodec(new top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixMapper(db),
                    config, top.sywyar.pixivdownload.i18n.TestI18nBeans.appMessages());
            codec.init();
            var locations = new top.sywyar.pixivdownload.core.asset.storage.WorkStorageLocations(db, codec);
            var storage = new top.sywyar.pixivdownload.core.asset.storage.WorkStorage();
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(storage, "configure", locations,
                    new org.springframework.mock.env.MockEnvironment());
            var provider = org.mockito.Mockito.mock(top.sywyar.pixivdownload.core.asset.storage.WorkStorageProvider.class);
            var ref = new top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference(java.net.URI.create("s3://bucket"), "cover");
            byte[] bytes = {1, 2, 3};
            org.mockito.Mockito.when(provider.stat(ref)).thenReturn(Optional.of(
                    new top.sywyar.pixivdownload.core.asset.storage.WorkStorageMetadata(bytes.length, "restored")));
            org.mockito.Mockito.doAnswer(call -> {
                call.<top.sywyar.pixivdownload.core.asset.storage.WorkStorageRead>getArgument(2)
                        .fromStream(new java.io.ByteArrayInputStream(bytes));
                return null;
            }).when(provider).read(org.mockito.ArgumentMatchers.eq(ref), org.mockito.ArgumentMatchers.eq("restored"),
                    org.mockito.ArgumentMatchers.any());
            storage.register("s3", new top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityOwner(
                    "bucket", "bucket", 1, 1), provider, () -> true);
            assertThat(storage.registered(path)).contains(ref);
            try (var stream = storage.open(top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference.file(path))) {
                assertThat(stream.readAllBytes()).isEqualTo(bytes);
            }
        } finally {
            data.destroy();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @DisplayName("按原路径恢复或只改一个历史别名，各作品保留原前缀 ID")
    void restoresHistoricalAliasesWithOriginalIds(boolean remapFirst) throws Exception {
        Path target = setup("target", "old", 8222);
        Path library = archives.resolve("source/Library");
        String first = library.toString();
        String alias = first.contains("\\") ? first.replace('\\', '/') : library.resolve(".").toString();
        Path archive = root.resolve("aliases.pdbackup");
        exportOnce(archives, "aliases", archive, () -> aliasSource(library, alias));
        assertThat(first).isNotEqualTo(alias);
        assertThat(Files.isSameFile(library, Path.of(alias))).isTrue();
        Path firstDestination = remapFirst ? Files.createDirectory(target.resolve("mapped-prefix")) : library;
        if (remapFirst) Files.createDirectory(firstDestination.resolve("A"));
        assertRun(target, remapFirst ? "prepare-paths" : "prepare", archive);
        var preview = json.readTree(target.resolve("preview.json").toFile());
        assertThat(preview.required("databaseFailure").asString()).isEmpty();
        assertThat(preview.required("databasePaths").valueStream().filter(p -> p.required("id").asLong() > 0)
                .collect(java.util.stream.Collectors.toMap(p -> p.required("id").asLong(), p -> p.required("source").asString())))
                .isEqualTo(Map.of(7L, first, 8L, alias));
        assertThat(tag(target.resolve("main.db"))).isEqualTo("old");
        assertRun(target, "run", archive);
        assertThat(json.readTree(target.resolve("data/environment-transfers/pending.json").toFile()).required("status").asString())
                .isEqualTo("SUCCEEDED");
        try (var conn = DatabaseProviderTestFixtures.openExisting(target.resolve("main.db")); var sql = conn.createStatement()) {
            var prefixes = new ArrayList<PathPrefix>();
            try (var rows = sql.executeQuery("SELECT id,path FROM path_prefixes ORDER BY id")) {
                while (rows.next()) prefixes.add(new PathPrefix(rows.getLong(1), rows.getString(2)));
            }
            assertThat(prefixes).containsExactly(new PathPrefix(7, firstDestination.toString()), new PathPrefix(8, alias));
            var codec = PathPrefixCodec.snapshot(library.toString(), prefixes);
            try (var rows = sql.executeQuery("SELECT folder FROM artworks ORDER BY artwork_id")) {
                for (String ref : List.of("{7}/A", "{8}/B")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getString(1)).isEqualTo(ref);
                    Path expected = ref.equals("{7}/A") ? firstDestination.resolve("A") : library.resolve("B");
                    assertThat(Files.isSameFile(Path.of(codec.resolve(rows.getString(1))), expected)).isTrue();
                }
                assertThat(rows.next()).isFalse();
            }
        }
    }

    private Path aliasSource(Path library, String alias) throws Exception {
        Path source = setup(library.getParent(), "source", 8111);
        Files.createDirectory(library);
        Files.createDirectory(library.resolve("A"));
        Files.createDirectory(library.resolve("B"));
        var endpoint = DatabaseProviderTestFixtures.sqlite(source.resolve("main.db")).migrationEndpoint();
        try (var conn = endpoint.target().openConnection(top.sywyar.pixivdownload.plugin.api.database.DatabaseConnectionTarget.OpenMode.READ_WRITE)) {
            var schema = CoreMigrationSchema.create(DatabaseSchemaRegistry.forBuiltInPlugins(), true);
            endpoint.target().applySchema(conn, schema, true);
            try (var insert = conn.prepareStatement("INSERT INTO path_prefixes(id,path) VALUES(7,?),(8,?)")) {
                insert.setString(1, library.toString());
                insert.setString(2, alias);
                insert.executeUpdate();
            }
            try (var sql = conn.createStatement()) {
                sql.executeUpdate("INSERT INTO artworks(artwork_id,title,folder,count,extensions,time) VALUES"
                        + "(1,'A','{7}/A',1,'jpg',1),(2,'B','{8}/B',1,'jpg',2)");
            }
        }
        return source;
    }
}
