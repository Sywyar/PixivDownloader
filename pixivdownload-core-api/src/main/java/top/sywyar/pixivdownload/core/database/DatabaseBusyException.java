package top.sywyar.pixivdownload.core.database;

/** The write transaction could not start before its lock wait expired. */
public final class DatabaseBusyException extends RuntimeException {
    /** Stable error code for retryable transaction admission failures. */
    public static final String CODE = "DATABASE_BUSY";

    /** Creates a failure without exposing driver details. */
    public DatabaseBusyException() {
        super(CODE);
    }
}
