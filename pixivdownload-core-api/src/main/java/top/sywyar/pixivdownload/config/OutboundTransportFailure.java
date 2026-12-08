package top.sywyar.pixivdownload.config;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.file.FileSystemException;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import javax.net.ssl.SSLException;

/** 出站请求的脱敏诊断，只根据异常类型判断。 */
public enum OutboundTransportFailure {
    DNS, CONNECT_TIMEOUT, CONNECTION_POOL_TIMEOUT, TIMEOUT, TLS, CONNECT, NO_ROUTE, SOCKET, FILE_IO, UNKNOWN;

    /** {@return whether a bounded retry may recover the transport} */
    public boolean isTransient() {
        return switch (this) {
            case DNS, CONNECT_TIMEOUT, CONNECTION_POOL_TIMEOUT, TIMEOUT, CONNECT, NO_ROUTE, SOCKET -> true;
            case TLS, FILE_IO, UNKNOWN -> false;
        };
    }

    /** {@return 可安全记录的诊断，不读取异常消息或外部响应} */
    public static OutboundTransportFailure from(Throwable failure) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cause = failure; cause != null && visited.add(cause); cause = cause.getCause()) {
            String type = cause.getClass().getName();
            if ("org.apache.hc.core5.http.ConnectionRequestTimeoutException".equals(type)) return CONNECTION_POOL_TIMEOUT;
            if (cause instanceof HttpConnectTimeoutException
                    || "org.apache.hc.client5.http.ConnectTimeoutException".equals(type)) return CONNECT_TIMEOUT;
            if ("org.apache.hc.core5.http.ConnectionClosedException".equals(type)
                    || "org.apache.hc.core5.http.TruncatedChunkException".equals(type)
                    || "org.apache.hc.core5.http.NoHttpResponseException".equals(type)) return SOCKET;
            switch (cause) {
                case UnknownHostException ignored -> { return DNS; }
                case SSLException ignored -> { return TLS; }
                case HttpTimeoutException ignored -> { return TIMEOUT; }
                case SocketTimeoutException ignored -> { return TIMEOUT; }
                case NoRouteToHostException ignored -> { return NO_ROUTE; }
                case ConnectException ignored -> { return CONNECT; }
                case SocketException ignored -> { return SOCKET; }
                case FileSystemException ignored -> { return FILE_IO; }
                default -> { }
            }
        }
        return UNKNOWN;
    }
}
