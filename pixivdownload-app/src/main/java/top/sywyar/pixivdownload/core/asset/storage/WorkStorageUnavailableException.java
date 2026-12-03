package top.sywyar.pixivdownload.core.asset.storage;

import java.io.IOException;

/** 该存储位置的引擎当前不可用，作品登记仍然有效。 */
public final class WorkStorageUnavailableException extends IOException {
    public WorkStorageUnavailableException(String scheme) {
        this(scheme, null);
    }

    public WorkStorageUnavailableException(String scheme, Throwable cause) {
        super("Work storage engine unavailable: " + scheme, cause);
    }
}
