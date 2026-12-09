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
            case FileAlreadyExistsException exists -> "File contents changed since verification".equals(exists.getReason())
                    ? "STORAGE_SOURCE_CHANGED" : "FILE_EXISTS";
            case DatabaseBusyException ignored -> DatabaseBusyException.CODE;
            case DatabaseUnavailableException ignored -> "DATABASE_UNAVAILABLE";
            case java.io.FileNotFoundException ignored -> "FILE_MISSING";
            case IOException io -> controlledReason(io, "IO_ERROR");
            case IllegalStateException state -> controlledReason(state, "OPERATION_FAILED");
            default -> "OPERATION_FAILED";
        };
    }

    /** 只跨提供方边界回传受控错误码，丢弃异常附带的提供方信息。 */
    public static IOException copyControlledFailure(IOException failure) {
        if (failure.getClass() != IOException.class) return null;
        String reason = controlledReason(failure, null);
        return reason == null ? null : new IOException(reason);
    }

    private static String controlledReason(Exception failure, String fallback) {
        return switch (String.valueOf(failure.getMessage())) {
            case "STORAGE_SOURCE_CHANGED", "STORAGE_REFERENCE_CHANGED", "STORAGE_CHECKSUM_MISMATCH", "STORAGE_INCOMPLETE_WORK",
                 "STORAGE_CLEANUP_PENDING", "STORAGE_DELETE_PRECONDITION_FAILED",
                 "STORAGE_DELETE_EVIDENCE_MISSING", "STORAGE_PATH_OCCUPIED", "STORAGE_OWNERSHIP_CONFLICT" -> failure.getMessage();
            default -> fallback;
        };
    }
}
