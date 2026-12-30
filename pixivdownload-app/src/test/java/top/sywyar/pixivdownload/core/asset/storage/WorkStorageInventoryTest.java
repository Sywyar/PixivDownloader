package top.sywyar.pixivdownload.core.asset.storage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import top.sywyar.pixivdownload.config.InstallationFixture;
import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.core.artwork.download.PartialArtwork;
import top.sywyar.pixivdownload.core.asset.ArtworkMediaManifest;
import top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixCodec;
import top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixMapper;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;
import top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry;

import java.net.URI;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static top.sywyar.pixivdownload.core.asset.storage.WorkStorageInventory.Kind.*;

class WorkStorageInventoryTest {
    @TempDir Path root;

    @Test
    @DisplayName("逐页核对已保存的作品标识，任一来源过期时所有存储位置保持不变")
    void pagesPersistedIdentitiesAndSwitchesAllLocationsOrNone() throws Exception {
        try (var installation = new InstallationFixture(root.resolve("data"));
             var ds = DatabaseProviderTestFixtures.openPool(root.resolve("works.db"), 2)) {
            var registry = DatabaseSchemaRegistry.forBuiltInPlugins();
            var main = DatabaseProviderTestFixtures.main(ds, registry);
            var sql = new JdbcTemplate(ds);
            var messages = TestI18nBeans.appMessages();
            DatabaseProviderTestFixtures.initializer(sql, registry.contributions(), registry.mergedSchema(),
                    messages, event -> {}).initialize();
            var config = new DownloadConfig();
            config.setRootFolder(root + "/{artwork_id}");
            var paths = new PathPrefixCodec(new PathPrefixMapper(main), config, messages);
            paths.init();
            var novels = new top.sywyar.pixivdownload.core.metadata.novel.NovelMetadataRepository(main, paths);
            var bookDir = root.resolve("novel-7");
            var body = bookDir.resolve("book.txt");
            var image = bookDir.resolve("illustrations/cover.jpg");
            novels.replaceStorageFiles(7, bookDir, List.of(body, image));
            assertThat(novels.storageFiles(7, bookDir)).containsExactlyInAnyOrder(body, image);
            assertThatThrownBy(() -> novels.replaceStorageFiles(7, bookDir, List.of(root.resolve("user.txt"))))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> main.transaction(session -> {
                novels.replaceStorageFiles(7, bookDir, List.of(body));
                throw new IllegalStateException("rollback");
            })).hasMessage("rollback");
            assertThat(novels.storageFiles(7, bookDir)).containsExactlyInAnyOrder(body, image);
            sql.update("INSERT INTO novel_storage_files VALUES(7,'../outside')");
            assertThatThrownBy(() -> novels.storageFiles(7, bookDir)).isInstanceOf(IllegalArgumentException.class);
            novels.markNovelDeleted(7);
            assertThat(novels.storageFiles(7, bookDir)).isEmpty();
            var artworks = mock(PixivDatabase.class);
            var inventory = new WorkStorageInventory(main, artworks, paths, config);
            sql.update("INSERT INTO manga_series(series_id,title,updated_time,cover_ext) VALUES(1,'first',1,'png'),(7,'second',2,'gif'),(9,'no cover',3,NULL)");
            sql.update("INSERT INTO novel_series(series_id,title,updated_time,cover_folder,cover_ext) VALUES(7,'library',1,?,'jpg')",
                    paths.encode(root.resolve("moved").toString()));
            assertThat(inventory.ids(MANGA_SERIES, 0, 1)).containsExactly(1L);
            assertThat(inventory.ids(MANGA_SERIES, 1, 5)).containsExactly(7L);
            assertThat(inventory.seriesFiles(MANGA_SERIES, 7)).containsExactly(root.resolve("artwork-series-7/cover.gif"));
            assertThat(inventory.seriesFiles(SERIES, 7)).containsExactly(root.resolve("moved/cover.jpg"));
            sql.update("UPDATE manga_series SET cover_ext='../foreign' WHERE series_id=7");
            assertThatThrownBy(() -> inventory.seriesFiles(MANGA_SERIES, 7)).isInstanceOf(IllegalStateException.class);
            Path folder = root.resolve("partial");
            when(artworks.partialArtwork(22)).thenReturn(new PartialArtwork(22, folder.toString(), 2, "{original}", 100,
                    "", "", List.of("first", "second"), Map.of(1, new ArtworkMediaManifest("zip", List.of("zip", "webp"), true, true)),
                    Map.of(1, "8:" + "a".repeat(64) + ",4:" + "b".repeat(64) + ",6:" + "c".repeat(64))));
            assertThat(inventory.partialFiles(22)).containsExactlyInAnyOrder(folder.resolve("second.zip"),
                    folder.resolve("second.webp"), folder.resolve("second_thumb.jpg"), folder.resolve("second.frames.properties"));
            inventory.verifyPartial(22, Map.of(folder.resolve("second_thumb.jpg"), "c".repeat(64)));
            assertThatThrownBy(() -> inventory.verifyPartial(22, Map.of(folder.resolve("second_thumb.jpg"), "d".repeat(64))))
                    .hasMessage("STORAGE_CHECKSUM_MISMATCH");
            when(artworks.partialArtwork(23)).thenReturn(new PartialArtwork(23, folder.resolve("../foreign").toString(), 1,
                    "{original}", 100, "", "", List.of("page"), Map.of(), Map.of()));
            assertThatThrownBy(() -> inventory.partialFiles(23)).isInstanceOf(java.io.IOException.class);

            var locations = new WorkStorageLocations(main, paths);
            Path a = root.resolve("a.jpg"), b = root.resolve("b.jpg");
            var local = Map.of(a, WorkStorageReference.file(a), b, WorkStorageReference.file(b));
            var sourceA = new WorkStorageReference(URI.create("test:/first"), "a");
            var sourceB = new WorkStorageReference(URI.create("test:/first"), "b");
            var source = Map.of(a, sourceA, b, sourceB);
            locations.relocate(local, source);
            var cleanup = new WorkStorageCleanup(main, locations);
            var retired = cleanup.switchReferences(ARTWORK, 22, source, local, Map.of(a, "a".repeat(64), b, "b".repeat(64)), () -> {});
            var affected = new java.util.ArrayList<Path>();
            for (int i = 0; i < 130; i++) affected.add(root.resolve("unused-" + i));
            locations.requireNoPending(affected);
            Path protectedPath = java.io.File.separatorChar == '\\' ? b.resolveSibling("B.JPG") : b;
            affected.add(protectedPath);
            assertThatThrownBy(() -> locations.requireNoPending(affected)).hasMessage("STORAGE_CLEANUP_PENDING");
            for (String indexColumn : List.of("original_path_key", "logical_path_key")) {
                assertThat(sql.queryForList("EXPLAIN QUERY PLAN SELECT " + indexColumn
                        + " FROM work_storage_cleanup WHERE " + indexColumn + " IN (?,?) LIMIT 1",
                        "absent-first", "absent-last")).singleElement().satisfies(plan ->
                                assertThat((String) plan.get("detail")).contains("SEARCH", "idx_work_cleanup_"));
            }
            var storage = new WorkStorage();
            var localFiles = new top.sywyar.pixivdownload.storagefilesystem.FileSystemStorage(new top.sywyar.pixivdownload.core.asset.StagedFileDeletion(
                    messages, top.sywyar.pixivdownload.core.asset.FileOperationTestSupport.journal(ds)));
            storage.register(localFiles.scheme(), new top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityOwner(
                    "storage-filesystem", "storage-filesystem", 1, 1), localFiles, () -> true);
            storage.configure(locations, new org.springframework.mock.env.MockEnvironment());
            var writes = new WorkStorageTransactions(storage, messages);
            assertThat(writes.deleteAtomically(List.of(protectedPath), () -> fail("pending source"))).isFalse();
            Path unrelated = root.resolve("unrelated.txt");
            var staged = java.nio.file.Files.writeString(root.resolve("staged.txt"), "independent");
            writes.publishFiles(Map.of(unrelated, staged), () -> {});
            assertThat(unrelated).hasContent("independent");
            assertThat(writes.deleteAtomically(List.of(unrelated), () -> {})).isTrue();
            assertThat(unrelated).doesNotExist();
            assertThatThrownBy(() -> ScopedValue.where(WorkStoragePath.EXISTING_OUTPUT, b).call(() -> {
                writes.publishFiles(Map.of(root.resolve("new-page"), root.resolve("stage")), () -> fail("pending source"));
                return null;
            })).hasMessage("STORAGE_CLEANUP_PENDING");
            retired.forEach(cleanup::finish);
            locations.relocate(local, source);
            assertThat(locations.countOutside(WorkStorageReference.FILESYSTEM)).isEqualTo(2);
            assertThat(locations.countOutside(sourceA.location())).isZero();
            var stale = new LinkedHashMap<>(source);
            stale.put(b, new WorkStorageReference(URI.create("test:/old"), sourceB.key()));
            assertThatThrownBy(() -> locations.relocate(stale, local)).isInstanceOf(IllegalStateException.class)
                    .hasMessage("STORAGE_REFERENCE_CHANGED");
            assertThat(locations.find(a)).contains(sourceA);
            assertThat(locations.find(b)).contains(sourceB);
            var target = Map.of(a, new WorkStorageReference(URI.create("test:/second"), "a"),
                    b, new WorkStorageReference(URI.create("test:/second"), "b"));
            locations.relocate(source, target);
            assertThatThrownBy(() -> locations.record(Map.of(), Map.of(a, sourceA), Map.of(), () -> fail("stale update")))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> locations.record(Map.of(), Map.of(), Map.of(b, sourceB), () -> fail("stale deletion")))
                    .isInstanceOf(IllegalStateException.class);
            locations.relocate(target, local);
            assertThat(locations.countOutside(WorkStorageReference.FILESYSTEM)).isZero();
        }
    }
}
