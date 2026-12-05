package top.sywyar.pixivdownload.core.asset.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import top.sywyar.pixivdownload.GlobalExceptionHandler;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.asset.FileOperationTestSupport;
import top.sywyar.pixivdownload.core.asset.StagedFileDeletion;
import top.sywyar.pixivdownload.core.asset.WorkAssetFileController;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.service.WorkAssetService;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;
import top.sywyar.pixivdownload.plugin.lifecycle.PluginCapabilityContributionRegistrar;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.WorkStorageCapabilityAdapter;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityInvocationRegistry;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityPublication;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.setup.guest.GuestAccessGuard;
import top.sywyar.pixivdownload.storagefilesystem.FileSystemStorageConfiguration;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class WorkStorageIntegrationTest {
    @TempDir Path temp;
    private final WorkStorage storage = new WorkStorage();
    private final ExternalCapabilityInvocationRegistry calls = new ExternalCapabilityInvocationRegistry();
    private final PluginCapabilityContributionRegistrar registrar = new PluginCapabilityContributionRegistrar(
            List.of(), List.of(), List.of(new WorkStorageCapabilityAdapter(storage, calls)), calls);

    private ExternalCapabilityPublication publish(String id, AnnotationConfigApplicationContext child) {
        var owner = registrar.allocateOwner(id, id, 1);
        registrar.prepareInto(owner, child);
        return registrar.publish(owner);
    }

    @Test
    void filesystemPublishesAndRollsBackWithTheOriginalJournal() throws Exception {
        String previous = System.getProperty(RuntimeFiles.DATA_DIR_PROPERTY);
        System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, temp.resolve("runtime").toString());
        try (var parent = new AnnotationConfigApplicationContext(); var child = new AnnotationConfigApplicationContext()) {
            var raw = new StagedFileDeletion(TestI18nBeans.appMessages(), FileOperationTestSupport.journal());
            var media = new WorkStorageTransactions(storage, TestI18nBeans.appMessages());
            parent.registerBean("journal", StagedFileDeletion.class, () -> raw);
            parent.registerBean(WorkFileOperations.MANAGED, WorkStorageTransactions.class, () -> media);
            parent.refresh();
            child.setParent(parent);
            child.register(FileSystemStorageConfiguration.class);
            child.refresh();
            var publication = publish("storage-filesystem", child);

            Path target = Files.writeString(temp.resolve("old work ü.jpg"), "previous");
            var reference = WorkStorageReference.file(target);
            var oldRepresentation = storage.resource(reference).orElseThrow();
            Path source = Files.writeString(temp.resolve("stage"), "replacement");
            var called = new AtomicBoolean();
            assertThatThrownBy(() -> media.changeFiles(Map.of(target, source), List.of(), Set.of(target),
                    () -> called.set(true))).isInstanceOfSatisfying(java.nio.file.FileAlreadyExistsException.class,
                            conflict -> assertThat(conflict.getFile()).isEqualTo(target.toString()));
            assertThat(called).isFalse();
            assertThatThrownBy(() -> media.publishFiles(Map.of(target, source),
                    () -> { throw new IllegalStateException("record failed"); })).isInstanceOf(IllegalStateException.class).hasMessage("record failed");
            assertThat(Files.readString(target)).isEqualTo("previous");
            media.publishFiles(Map.of(target, source), () -> called.set(true));
            assertThat(called).isTrue();
            Path nested = temp.resolve("new/work/page.jpg");
            media.publishFiles(Map.of(nested, source), () -> {});
            assertThat(Files.readString(nested)).isEqualTo("replacement");
            assertThat(storage.<String>withFile(reference, Files::readString)).isEqualTo("replacement");
            try (var old = oldRepresentation.getInputStream()) {
                assertThatThrownBy(old::read).isInstanceOf(IOException.class);
            }
            assertThat(media.deleteArchivedFiles(Map.of(target, "00".repeat(32)), () -> {})).isFalse();
            assertThat(Files.readString(target)).isEqualTo("replacement");
            assertThat(media.deleteAtomically(List.of(target), () -> {})).isTrue();
            assertThat(storage.stat(reference)).isEmpty();
            registrar.withdraw(publication).orElseThrow();
            assertThatThrownBy(() -> media.publishFiles(Map.of(target, source), () -> {}))
                    .isInstanceOf(WorkStorageUnavailableException.class);
            assertThat(target).doesNotExist();
        } finally {
            if (previous == null) System.clearProperty(RuntimeFiles.DATA_DIR_PROPERTY);
            else System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, previous);
            FileOperationTestSupport.close();
        }
    }

    @Test
    void originalUrlReadsAnotherEngineAndWithdrawalCannotSwitchOwners() throws Exception {
        var reference = new WorkStorageReference(URI.create("memory://test-store/library"), "42/original");
        byte[] media = {8, 5, 2, 1};
        var savedRequest = new AtomicReference<WorkStorageRead>();
        WorkStorageProvider provider = new WorkStorageProvider() {
            public String scheme() { return "memory"; }
            public Optional<WorkStorageMetadata> stat(WorkStorageReference ref) {
                assertThat(ref).isEqualTo(reference);
                return Optional.of(new WorkStorageMetadata(media.length, "one"));
            }
            public void read(WorkStorageReference ref, String version, WorkStorageRead request) throws IOException {
                savedRequest.set(request);
                assertThat(version).isEqualTo("one");
                request.fromStream(new ByteArrayInputStream(media, (int) request.offset(), (int) request.length()));
            }
            public void publish(URI location, WorkStorageChanges changes, WorkStorageCommit commit) {
                throw new UnsupportedOperationException();
            }
        };
        try (var child = new AnnotationConfigApplicationContext(); var other = new AnnotationConfigApplicationContext()) {
            child.registerBean(WorkStorageProvider.class, () -> provider);
            child.refresh();
            other.registerBean(WorkStorageProvider.class, () -> provider);
            other.refresh();
            var publication = publish("test-store", child);
            publish("other-store", other);
            assertThat(storage.selectors()).containsExactly("memory://other-store", "memory://test-store");
            var assets = mock(WorkAssetService.class);
            when(assets.originalContent(WorkType.ARTWORK, 42, 0)).thenReturn(
                    Optional.of(new WorkAssetService.StoredFile(reference, "jpg")));
            var artworks = mock(PixivDatabase.class);
            when(artworks.hasActiveArtwork(42L)).thenReturn(true);
            var server = MockMvcBuilders.standaloneSetup(new WorkAssetFileController(assets, mock(GuestAccessGuard.class), storage, artworks))
                    .setMessageConverters(new StoredWorkRangeConfiguration.RangeConverter(), new org.springframework.http.converter.json.JacksonJsonHttpMessageConverter())
                    .setControllerAdvice(new GlobalExceptionHandler(TestI18nBeans.appMessages())).build();
            String url = "/api/downloaded/rawfile/42/0";
            server.perform(get(url).header("Range", "bytes=1-2")).andExpect(status().isPartialContent())
                    .andExpect(content().bytes(new byte[]{5, 2}));
            var expired = savedRequest.get();
            assertThatThrownBy(() -> expired.fromStream(new ByteArrayInputStream(media))).isInstanceOf(IOException.class);
            registrar.withdraw(publication).orElseThrow();
            assertThat(storage.selectors()).containsExactly("memory://other-store");
            server.perform(get(url)).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("WORK_STORAGE_UNAVAILABLE"));
        }
    }
}
