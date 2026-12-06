package top.sywyar.pixivdownload.core.asset;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageUnavailableException;
import top.sywyar.pixivdownload.core.database.DatabaseBusyException;
import top.sywyar.pixivdownload.core.database.DatabaseUnavailableException;

/** Log only controlled categories: filesystem and SDK exception messages can contain paths or credentials. */
public final class StorageDiagnostics {
    private StorageDiagnostics() {}

    public static String reason(Exception failure) {
        return switch (failure) {
            case WorkStorageUnavailableException storage -> storage.reason().name();
            case UncheckedIOException wrapped -> reason(wrapped.getCause());
            case AccessDeniedException ignored -> "ACCESS_DENIED";
            case NoSuchFileException ignored -> "FILE_MISSING";
            case FileAlreadyExistsException ignored -> "FILE_EXISTS";
            case DatabaseBusyException ignored -> DatabaseBusyException.CODE;
            case DatabaseUnavailableException ignored -> "DATABASE_UNAVAILABLE";
            case java.io.FileNotFoundException ignored -> "FILE_MISSING";
            case IOException ignored -> "IO_ERROR";
            default -> "OPERATION_FAILED";
        };
    }
}
