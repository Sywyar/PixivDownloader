package top.sywyar.pixivdownload.core.asset.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.asset.FileOperationTestSupport;
import top.sywyar.pixivdownload.core.asset.StagedFileDeletion;
import top.sywyar.pixivdownload.core.download.DownloadStepProgress;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;
import top.sywyar.pixivdownload.plugin.lifecycle.PluginCapabilityContributionRegistrar;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.WorkStorageCapabilityAdapter;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityInvocationRegistry;
import top.sywyar.pixivdownload.storagefilesystem.FileSystemStorage;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@ResourceLock("runtime-paths")
class WorkStorageTransferTest {
    @TempDir Path temporary;
    private String previous;
    private final WorkStorage storage = new WorkStorage();
    private final WorkStorageTransfer transfer = new WorkStorageTransfer(storage);
    private final WorkStorageLocations locations = mock(WorkStorageLocations.class);
    private final MemoryStore memory = new MemoryStore();
    private final List<AnnotationConfigApplicationContext> plugins = new ArrayList<>();
    private final URI destination = URI.create("memory://third-store/shelf");

    @BeforeEach void setUp() {
        previous = System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, temporary.resolve("runtime").toString());
        var calls = new ExternalCapabilityInvocationRegistry();
        var registrar = new PluginCapabilityContributionRegistrar(List.of(), List.of(),
                List.of(new WorkStorageCapabilityAdapter(storage, calls)), calls);
        var files = new FileSystemStorage(new StagedFileDeletion(TestI18nBeans.appMessages(), FileOperationTestSupport.journal()));
        for (var entry : Map.of("storage-filesystem", (WorkStorageProvider) files, "third-store", memory).entrySet()) {
            var child = new AnnotationConfigApplicationContext();
            plugins.add(child);
            child.registerBean(WorkStorageProvider.class, entry::getValue);
            child.refresh();
            var owner = registrar.allocateOwner(entry.getKey(), entry.getKey(), 1);
            registrar.prepareInto(owner, child);
            registrar.publish(owner);
        }
        when(locations.storagePath(any())).thenAnswer(call -> call.getArgument(0, Path.class).getFileName().toString());
        storage.configure(locations, new MockEnvironment());
    }

    @AfterEach void tearDown() {
        plugins.forEach(AnnotationConfigApplicationContext::close);
        FileOperationTestSupport.close();
        if (previous == null) System.clearProperty(RuntimeFiles.DATA_DIR_PROPERTY);
        else System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, previous);
    }

    @Test void roundTripUsesPhysicalReferencesAndProtectsBothEnds() throws IOException {
        Path page = Files.writeString(temporary.resolve("page.txt"), "page");
        Path empty = Files.createFile(temporary.resolve("empty.txt"));
        var local = Map.of(page, WorkStorageReference.file(page), empty, WorkStorageReference.file(empty));
        var remote = Map.of(page, WorkStorage.newReference(destination, page), empty, WorkStorage.newReference(destination, empty));
        var hashes = new AtomicReference<Map<Path, String>>();
        var steps = new ArrayList<DownloadStepProgress>();
        ScopedValue.where(DownloadStepProgress.CURRENT, steps::add).call(() -> {
            transfer.copy(local, remote, hashes::set);
            return null;
        });
        assertThat(steps).filteredOn(Objects::nonNull).filteredOn(step -> step.completed() == 4 && step.total() == 4)
                .extracting(DownloadStepProgress::labelKey).contains("storage.migration.copy-source", "storage.migration.verify-target");
        assertThat(hashes.get()).containsOnlyKeys(page, empty);
        assertThatThrownBy(() -> transfer.copy(local, remote, ignored -> fail("Overwrote a target")))
                .isInstanceOf(FileAlreadyExistsException.class);
        when(locations.find(page)).thenReturn(Optional.of(remote.get(page)));
        Files.writeString(page, "changed after copy");
        assertThatThrownBy(() -> transfer.remove(local.get(page), hashes.get().get(page), () -> fail("Removed changed source")))
                .isInstanceOf(IOException.class);
        assertThat(Files.readString(page)).isEqualTo("changed after copy");
        Files.writeString(page, "page");
        for (Path path : local.keySet()) transfer.remove(local.get(path), hashes.get().get(path), () -> {});
        transfer.remove(local.get(page), hashes.get().get(page), () -> {});
        assertThat(page).doesNotExist();
        transfer.copy(remote, local, observed -> assertThat(observed).isEqualTo(hashes.get()));
        assertThat(Files.readString(page)).isEqualTo("page");
        assertThat(Files.size(empty)).isZero();
        memory.content.put(remote.get(page).key(), new byte[]{1});
        assertThatThrownBy(() -> transfer.verify(remote.get(page), hashes.get().get(page))).isInstanceOf(IOException.class);
    }

    @Test void checksumMismatchAndRecordFailureRollBackTheWholePublication() throws IOException {
        Path page = Files.writeString(temporary.resolve("page.bin"), "original");
        var local = Map.of(page, WorkStorageReference.file(page));
        var remote = Map.of(page, WorkStorage.newReference(destination, page));
        memory.corrupt = true;
        assertThatThrownBy(() -> transfer.copy(local, remote, ignored -> fail("Accepted corrupt content")))
                .isInstanceOf(IOException.class).hasMessage("STORAGE_CHECKSUM_MISMATCH");
        memory.corrupt = false;
        assertThatThrownBy(() -> transfer.copy(local, remote, ignored -> { throw new IllegalStateException("stale registration"); }))
                .isInstanceOf(IllegalStateException.class).hasMessage("stale registration");
        assertThat(memory.content).isEmpty();
        assertThat(Files.readString(page)).isEqualTo("original");
        Path scratch = RuntimeFiles.workStorageMigrationDirectory();
        try (var staged = Files.newDirectoryStream(scratch, "part-*.tmp")) {
            assertThat(staged).isEmpty();
        }
        Path orphan = Files.createTempFile(scratch, "part-", ".tmp");
        try (var channel = java.nio.channels.FileChannel.open(scratch.resolve("stage.lock"), StandardOpenOption.WRITE);
             var lock = channel.lock()) {
            assertThatThrownBy(transfer::recoverStaging).isInstanceOf(IOException.class).hasMessage("STORAGE_MIGRATION_BUSY");
            assertThat(orphan).exists();
        }
        transfer.recoverStaging();
        assertThat(orphan).doesNotExist();
    }

    @Test void changedPageAndMissingProviderLeaveAllSourceRegistrationsInPlace() throws IOException {
        Path first = Files.writeString(temporary.resolve("one.bin"), "one");
        Path second = Files.writeString(temporary.resolve("two.bin"), "two");
        var local = Map.of(first, WorkStorageReference.file(first), second, WorkStorageReference.file(second));
        var remote = Map.of(first, WorkStorage.newReference(destination, first), second, WorkStorage.newReference(destination, second));
        memory.changeDuringUpload = second;
        assertThatThrownBy(() -> transfer.copy(local, remote, ignored -> fail("Switched only part of a work")))
                .isInstanceOf(IOException.class).hasMessage("STORAGE_REFERENCE_CHANGED");
        assertThat(memory.content).isEmpty();
        assertThatThrownBy(() -> transfer.copy(local, Map.of(first, WorkStorage.newReference(URI.create("missing://absent"), first)),
                ignored -> fail("Used unavailable provider"))).isInstanceOf(WorkStorageUnavailableException.class);
        assertThat(Files.readString(second)).isEqualTo("changed during upload");
    }

    static final class MemoryStore implements WorkStorageProvider {
        private Map<String, byte[]> content = new HashMap<>();
        private boolean corrupt;
        private Path changeDuringUpload;
        @Override public String scheme() { return "memory"; }
        @Override public Optional<WorkStorageMetadata> stat(WorkStorageReference ref) {
            return Optional.ofNullable(content.get(ref.key())).map(bytes -> new WorkStorageMetadata(bytes.length, String.valueOf(Arrays.hashCode(bytes))));
        }
        @Override public void read(WorkStorageReference ref, String version, WorkStorageRead read) throws IOException {
            read.fromStream(new ByteArrayInputStream(content.get(ref.key())));
        }
        @Override public void publish(URI location, WorkStorageChanges changes, WorkStorageCommit commit) throws IOException {
            Map<String, byte[]> previous = content;
            var pending = new HashMap<>(previous);
            for (String key : changes.deletes()) {
                String expected = changes.expectedHashes().get(key);
                if (expected != null && (previous.get(key) == null || !expected.equals(
                        HexFormat.of().formatHex(top.sywyar.pixivdownload.plugin.api.database.migration.MigrationValues.newDigest().digest(previous.get(key))))))
                    throw new IOException("Changed source object");
                pending.remove(key);
            }
            for (var entry : changes.writes().entrySet()) {
                if (previous.containsKey(entry.getKey()) && changes.createOnly().contains(entry.getKey()))
                    throw commit.alreadyExists(entry.getKey());
                pending.put(entry.getKey(), corrupt ? new byte[]{0} : Files.readAllBytes(entry.getValue()));
            }
            if (changeDuringUpload != null) Files.writeString(changeDuringUpload, "changed during upload");
            content = pending;
            try { commit.commit(); }
            catch (RuntimeException | Error failure) { content = previous; throw failure; }
        }
    }
}
