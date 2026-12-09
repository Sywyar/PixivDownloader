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
    /** 无法解析目标主机名。 */ DNS,
    /** 等待建立连接超时。 */ CONNECT_TIMEOUT,
    /** 等待从连接池借用连接超时。 */ CONNECTION_POOL_TIMEOUT,
    /** 已进入的传输操作等待超时。 */ TIMEOUT,
    /** TLS 握手或传输失败。 */ TLS,
    /** 无法建立连接。 */ CONNECT,
    /** 无法找到通往目标的网络路由。 */ NO_ROUTE,
    /** 套接字连接或响应流发生故障。 */ SOCKET,
    /** 本地文件读写失败。 */ FILE_IO,
    /** 未识别出具体传输失败类型。 */ UNKNOWN;

    /** {@return 传输失败是否可能通过有限重试恢复} */
    public boolean isTransient() {
        return switch (this) {
            case DNS, CONNECT_TIMEOUT, CONNECTION_POOL_TIMEOUT, TIMEOUT, CONNECT, NO_ROUTE, SOCKET -> true;
            case TLS, FILE_IO, UNKNOWN -> false;
        };
    }

    /** 根据异常及其原因链中的类型进行分类。
     * @param failure 待分类的传输异常
     * @return 可安全记录的诊断，不读取异常消息或外部响应 */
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
