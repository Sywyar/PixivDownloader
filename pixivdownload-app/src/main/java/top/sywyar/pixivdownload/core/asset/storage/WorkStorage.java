package top.sywyar.pixivdownload.core.asset.storage;

import org.springframework.stereotype.Component;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityOwner;

import java.io.IOException;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/** 将业务位置绑定到已发布的引擎。同一 scheme 的两个活动实现不能互相接管文件。 */
@Component
public final class WorkStorage implements WorkStorageAccess {
    private record Identity(String scheme, String pluginId) {}
    private record Binding(ExternalCapabilityOwner owner, WorkStorageProvider provider) {}
    private final Map<Identity, Binding> bindings = new HashMap<>();
    private final java.util.Properties defaults = new java.util.Properties();

    public WorkStorage() {
        try (var input = WorkStorage.class.getResourceAsStream("/META-INF/work-storage-defaults.properties")) {
            defaults.load(java.util.Objects.requireNonNull(input, "Missing work storage defaults"));
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    public synchronized void register(String scheme, ExternalCapabilityOwner owner, WorkStorageProvider provider) {
        if (scheme == null || !scheme.matches("[a-z][a-z0-9+.-]*")) throw new IllegalArgumentException("Invalid storage scheme");
        var identity = new Identity(scheme, owner.pluginId());
        if (bindings.putIfAbsent(identity, new Binding(owner, provider)) != null)
            throw new IllegalStateException("Duplicate work storage provider: " + identity);
    }

    public synchronized void withdraw(ExternalCapabilityOwner owner) {
        bindings.values().removeIf(binding -> binding.owner().equals(owner));
    }

    private synchronized WorkStorageProvider engine(URI location) throws IOException {
        String id = location.getRawAuthority() == null ? defaults.getProperty(location.getScheme()) : location.getHost();
        var binding = bindings.get(new Identity(location.getScheme(), id));
        if (binding == null) throw new WorkStorageUnavailableException(location.getScheme());
        return binding.provider();
    }

    @Override
    public void publish(URI location, WorkStorageChanges changes, Runnable records) throws IOException {
        WorkStorageCommit.publish(engine(location), location, changes, records);
    }

    @Override public Optional<WorkStorageMetadata> stat(WorkStorageReference reference) throws IOException {
        return engine(reference.location()).stat(reference);
    }

    @Override public java.io.InputStream open(WorkStorageReference reference) throws IOException {
        return resource(reference).orElseThrow(() -> new java.nio.file.NoSuchFileException("Missing work file")).getInputStream();
    }

    @Override public <T> T withFile(WorkStorageReference reference, WorkStorageRead.FileAction<T> processor) throws IOException {
        return resource(reference).orElseThrow(() -> new java.nio.file.NoSuchFileException("Missing work file")).withFile(processor);
    }

    public Optional<StoredWorkResource> resource(WorkStorageReference reference) throws IOException {
        WorkStorageProvider engine = engine(reference.location());
        return engine.stat(reference).map(metadata -> new StoredWorkResource(reference, engine, metadata));
    }
}
