package top.sywyar.pixivdownload.core.asset.storage;

import java.io.IOException;

/** 该存储位置的引擎当前不可用，作品登记仍然有效。 */
public final class WorkStorageUnavailableException extends IOException {
    /** Bounded operational reasons suitable for host diagnostics. */
    public enum Reason {
        /** The provider is absent or has been withdrawn. */ PROVIDER_UNAVAILABLE,
        /** Required configuration is incomplete or invalid. */ CONFIGURATION,
        /** The provider has no credentials for this service. */ MISSING_CREDENTIALS,
        /** The service refused authentication or authorization. */ ACCESS_DENIED,
        /** The client could not reach the service. */ NETWORK,
        /** The service asked the client to slow down. */ THROTTLED,
        /** The service returned another unsuccessful response. */ SERVICE_ERROR,
        /** The transport failed before a service response was available. */ CLIENT_ERROR;

        /** {@return 由宿主 common 语言目录解析的错误文案键} */
        public String messageKey() {
            return "work.storage.reason." + name().toLowerCase(java.util.Locale.ROOT).replace('_', '-');
        }
    }

    /** Operational category retained across the plugin boundary. */
    private final Reason reason;
    /** Registered protocol safe to include in diagnostics. */
    private final String scheme;
    private final boolean transientNetworkFailure;

    /**
     * Report a storage engine that is unavailable.
     * @param scheme unavailable storage protocol
     */
    public WorkStorageUnavailableException(String scheme) {
        this(scheme, null);
    }

    /**
     * Preserve the failure that interrupted access.
     * @param scheme unavailable storage protocol
     * @param cause underlying storage failure
     */
    public WorkStorageUnavailableException(String scheme, Throwable cause) {
        this(scheme, Reason.PROVIDER_UNAVAILABLE, cause);
    }

    /**
     * Create a failure with a safe diagnostic reason.
     * @param scheme protocol of the storage provider
     * @param reason operational reason
     * @param cause optional underlying cause
     */
    public WorkStorageUnavailableException(String scheme, Reason reason, Throwable cause) {
        this(scheme, reason, cause, false);
    }

    /**
     * Preserve a provider's bounded retry decision independently of its diagnostic category.
     * @param scheme protocol of the storage provider
     * @param reason operational category
     * @param cause optional underlying cause
     * @param transientNetworkFailure whether the operation may recover after short backoff
     */
    public WorkStorageUnavailableException(String scheme, Reason reason, Throwable cause, boolean transientNetworkFailure) {
        super("Work storage engine unavailable: " + safeScheme(scheme) + " reason=" + java.util.Objects.requireNonNull(reason), cause);
        this.scheme = safeScheme(scheme);
        this.reason = reason;
        this.transientNetworkFailure = reason == Reason.NETWORK && transientNetworkFailure;
    }

    /** {@return whether the provider identified a transient network failure} */
    public boolean isTransientNetworkFailure() {
        return transientNetworkFailure;
    }

    private static String safeScheme(String scheme) {
        return scheme != null && scheme.matches("[a-z][a-z0-9+.\\-]{0,63}") ? scheme : "unknown";
    }

    /**
     * Identifies the affected storage protocol.
     * @return the protocol, or {@code unknown} for an invalid scheme
     */
    public String scheme() { return scheme; }

    /**
     * Classifies the failure without exposing remote response text.
     * @return the diagnostic category
     */
    public Reason reason() {
        return reason;
    }
}
