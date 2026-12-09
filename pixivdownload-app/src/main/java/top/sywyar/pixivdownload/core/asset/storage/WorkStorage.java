package top.sywyar.pixivdownload.core.asset.storage;

import org.springframework.stereotype.Component;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityOwner;

import java.io.IOException;
import java.net.URI;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.List;
import java.util.function.BooleanSupplier;

/** 将业务位置绑定到已发布的引擎。同一 scheme 的两个活动实现不能互相接管文件。 */
@Component
public final class WorkStorage implements WorkStorageAccess {
    private record Identity(String scheme, String pluginId) {}
    private record Binding(ExternalCapabilityOwner owner, WorkStorageProvider provider, BooleanSupplier available) {}
    private final Map<Identity, Binding> bindings = new HashMap<>();
    private static final java.util.Properties DEFAULT_PROVIDERS = new java.util.Properties();

    private WorkStorageLocations locations;
    private String configuredSelector = WorkStorageReference.FILESYSTEM.toString();

    @org.springframework.beans.factory.annotation.Autowired
    void configure(WorkStorageLocations locations, org.springframework.core.env.Environment environment) {
        this.locations = locations;
        this.configuredSelector = environment.getProperty("download.storage-location", "file:/");
    }

    URI defaultLocation() throws IOException {
        URI writeSelector;
        try { writeSelector = new WorkStorageReference(URI.create(configuredSelector), "selector").location(); }
        catch (IllegalArgumentException invalid) { throw new IOException("Invalid download.storage-location", invalid); }
        if (WorkStorageReference.FILESYSTEM.equals(writeSelector)) return writeSelector;
        var location = engine(writeSelector).writeLocation(writeSelector);
        try { location = new WorkStorageReference(location, "selector").location(); }
        catch (IllegalArgumentException | NullPointerException invalid) {
            throw new IOException("Invalid work storage write location", invalid);
        }
        if (!java.util.Objects.equals(location.getScheme(), writeSelector.getScheme())
                || !java.util.Objects.equals(location.getAuthority(), writeSelector.getAuthority()))
            throw new IOException("Storage provider changed the destination owner");
        return location;
    }

    WorkStorageLocations locations() { return locations; }

    public List<java.nio.file.Path> registeredBelow(java.nio.file.Path directory) {
        return locations == null ? List.of() : locations.descendants(directory);
    }

    public boolean hasRegisteredBelow(java.nio.file.Path directory) {
        return locations != null && locations.hasDescendant(directory);
    }

    public void forEachRegisteredBelow(java.nio.file.Path directory, java.util.function.Consumer<java.nio.file.Path> action) {
        if (locations != null) locations.forEachDescendant(directory, action);
    }

    @Override public Optional<WorkStorageReference> registered(java.nio.file.Path path) {
        return locations == null ? Optional.empty() : locations.find(path);
    }

    private WorkStorageReference resolve(WorkStorageReference reference) {
        if (locations == null || !reference.location().equals(WorkStorageReference.FILESYSTEM)) return reference;
        return locations.find(java.nio.file.Path.of(URI.create(reference.key()))).orElse(reference);
    }

    static {
        try (var input = WorkStorage.class.getResourceAsStream("/META-INF/work-storage-defaults.properties")) {
            DEFAULT_PROVIDERS.load(java.util.Objects.requireNonNull(input, "Missing work storage defaults"));
        } catch (IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
    }

    public synchronized void register(String scheme, ExternalCapabilityOwner owner, WorkStorageProvider provider, BooleanSupplier available) {
        if (scheme == null || !scheme.matches("[a-z][a-z0-9+.-]*")) throw new IllegalArgumentException("Invalid storage scheme");
        var identity = new Identity(scheme, owner.pluginId());
        if (bindings.putIfAbsent(identity, new Binding(owner, provider, available)) != null)
            throw new IllegalStateException("Duplicate work storage provider: " + identity);
    }

    /** Selector URIs of currently published providers, including the historical local namespace. */
    public synchronized List<String> selectors() {
        return bindings.entrySet().stream()
                .filter(entry -> entry.getValue().available().getAsBoolean())
                .map(Map.Entry::getKey)
                .map(id -> id.pluginId().equals(DEFAULT_PROVIDERS.getProperty(id.scheme()))
                        ? id.scheme() + ":/" : id.scheme() + "://" + id.pluginId())
                .sorted().toList();
    }

    public synchronized void withdraw(ExternalCapabilityOwner owner) {
        bindings.values().removeIf(binding -> binding.owner().equals(owner));
    }

    /** Resolves the same provider identity for settings and file operations. */
    public static String providerId(URI location) {
        return location.getRawAuthority() == null ? DEFAULT_PROVIDERS.getProperty(location.getScheme()) : location.getHost();
    }

    synchronized WorkStorageProvider engine(URI location) throws IOException {
        String id = providerId(location);
        var binding = bindings.get(new Identity(location.getScheme(), id));
        if (binding == null || !binding.available().getAsBoolean()) throw new WorkStorageUnavailableException(location.getScheme());
        return binding.provider();
    }

    public static WorkStorageReference newReference(URI location, java.nio.file.Path target) {
        if (location.equals(WorkStorageReference.FILESYSTEM)) return WorkStorageReference.file(target);
        String name = target.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return new WorkStorageReference(location, java.util.UUID.randomUUID() + (dot < 0 ? "" : name.substring(dot)));
    }

    @Override
    public void publish(URI location, WorkStorageChanges changes, Runnable records) throws IOException {
        WorkStorageCommit.publish(engine(location), location, changes, records);
    }

    @Override public Optional<WorkStorageMetadata> stat(WorkStorageReference reference) throws IOException {
        var resolved = resolve(reference);
        return engine(resolved.location()).stat(resolved);
    }

    @Override public java.io.InputStream open(WorkStorageReference reference) throws IOException {
        return resource(reference).orElseThrow(() -> new java.nio.file.NoSuchFileException("Missing work file")).getInputStream();
    }

    @Override public <T> T withFile(WorkStorageReference reference, WorkStorageRead.FileAction<T> processor) throws IOException {
        return resource(reference).orElseThrow(() -> new java.nio.file.NoSuchFileException("Missing work file")).withFile(processor);
    }

    @Override public <T> T withFile(WorkStorageReference reference, WorkStorageMetadata expected,
                                     WorkStorageRead.FileAction<T> processor) throws IOException {
        var resolved = resolve(reference);
        return new StoredWorkResource(resolved, engine(resolved.location()), expected).withFile(processor);
    }

    public Optional<StoredWorkResource> resource(WorkStorageReference reference) throws IOException {
        return resourceAt(resolve(reference));
    }

    /** Reads the selected physical object, including external files that may share a managed logical address. */
    public Optional<StoredWorkResource> resourceAt(WorkStorageReference reference) throws IOException {
        WorkStorageProvider engine = engine(reference.location());
        return engine.stat(reference).map(metadata -> new StoredWorkResource(reference, engine, metadata));
    }
}
