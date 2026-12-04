package top.sywyar.pixivdownload.core.asset.storage;

import top.sywyar.pixivdownload.plugin.lifecycle.capability.runtime.ExternalCapabilityOwner;
import top.sywyar.pixivdownload.storagefilesystem.FileSystemStorage;

public final class WorkStorageTestFixture {
    private WorkStorageTestFixture() {}

    public static WorkStorage local() {
        var storage = new WorkStorage();
        var engine = new FileSystemStorage((writes, deletes, records) -> { throw new AssertionError("Read-only storage fixture"); });
        storage.register(engine.scheme(), new ExternalCapabilityOwner("storage-filesystem", "storage-filesystem", 1, 1), engine, () -> true);
        return storage;
    }
}
