package top.sywyar.pixivdownload.plugin.lifecycle.capability;

import top.sywyar.pixivdownload.core.asset.StorageDiagnostics;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageChanges;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageCommit;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageMetadata;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageRead;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityUnavailableException;
import java.io.IOException;
import java.net.URI;
import java.util.Optional;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorage;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageProvider;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityInvocationRegistry;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityOwner;
import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityPreparation;

/** 引擎只在对应插件的精确 publication 内可达。 */
@Component
public final class WorkStorageCapabilityAdapter implements ExternalRuntimeCapabilityAdapter {
    private record Prepared(ExternalCapabilityOwner owner, String scheme, WorkStorageProvider provider)
            implements PreparedContribution {}
    /** Translate withdrawal at invocation time even while the registrar is still draining the old publication. */
    private record Published(String scheme, WorkStorageProvider proxy) implements WorkStorageProvider {
        @Override public URI writeLocation(URI selector) throws IOException {
            try { return proxy.writeLocation(selector); }
            catch (ExternalCapabilityUnavailableException withdrawn) { throw new WorkStorageUnavailableException(scheme, withdrawn); }
        }
        @Override public Optional<WorkStorageMetadata> stat(WorkStorageReference reference) throws IOException {
            try {
                return proxy.stat(reference);
            } catch (ExternalCapabilityUnavailableException withdrawn) {
                throw new WorkStorageUnavailableException(scheme, withdrawn);
            }
        }

        @Override public void read(WorkStorageReference reference, String version, WorkStorageRead request) throws IOException {
            try {
                proxy.read(reference, version, request);
            } catch (ExternalCapabilityUnavailableException withdrawn) {
                throw new WorkStorageUnavailableException(scheme, withdrawn);
            }
        }

        @Override public void publish(URI location, WorkStorageChanges changes, WorkStorageCommit commit) throws IOException {
            try {
                proxy.publish(location, changes, commit);
            } catch (ExternalCapabilityUnavailableException withdrawn) {
                throw new WorkStorageUnavailableException(scheme, withdrawn);
            }
        }

        @Override public boolean isMigrationSourceCurrent(WorkStorageReference reference, WorkStorageMetadata expected,
                                                           String sha256) throws IOException {
            try { return proxy.isMigrationSourceCurrent(reference, expected, sha256); }
            catch (ExternalCapabilityUnavailableException withdrawn) { throw new WorkStorageUnavailableException(scheme, withdrawn); }
        }

        @Override public void removeVerified(WorkStorageReference reference, String sha256) throws IOException {
            try { proxy.removeVerified(reference, sha256); }
            catch (ExternalCapabilityUnavailableException withdrawn) { throw new WorkStorageUnavailableException(scheme, withdrawn); }
        }
    }

    private final WorkStorage storage;
    private final ExternalCapabilityInvocationRegistry invocations;

    public WorkStorageCapabilityAdapter(WorkStorage storage, ExternalCapabilityInvocationRegistry invocations) {
        this.storage = storage;
        this.invocations = invocations;
    }

    @Override public String capabilityName() { return WorkStorageProvider.class.getName(); }
    @Override public PreparedContribution prepare(ExternalCapabilityPreparation preparation, ConfigurableApplicationContext context) {
        var engines = context.getBeansOfType(WorkStorageProvider.class).values();
        if (engines.size() > 1) throw new IllegalArgumentException("Multiple work storage engines from one plugin");
        if (engines.isEmpty()) return new Prepared(preparation.owner(), null, null);
        WorkStorageProvider engine = engines.iterator().next();
        String scheme = invocations.captureMetadata(preparation, WorkStorageProvider.class, "storage scheme", engine::scheme);
        return new Prepared(preparation.owner(), scheme, invocations.prepareProxy(preparation, WorkStorageProvider.class, engine,
                failure -> {
                    if (failure instanceof WorkStorageUnavailableException unavailable)
                        return new WorkStorageUnavailableException(scheme, unavailable.reason(), null, unavailable.isTransientNetworkFailure());
                    return failure instanceof IOException io
                            ? StorageDiagnostics.copyControlledFailure(io) : null;
                }));
    }
    @Override public void publish(PreparedContribution contribution) {
        var prepared = (Prepared) contribution;
        var owner = prepared.owner();
        if (prepared.provider() != null) storage.register(prepared.scheme(), owner,
                new Published(prepared.scheme(), prepared.provider()), () -> invocations.acceptsInvocations(owner));
    }
    @Override public void withdraw(ExternalCapabilityOwner owner) { storage.withdraw(owner); }
}
