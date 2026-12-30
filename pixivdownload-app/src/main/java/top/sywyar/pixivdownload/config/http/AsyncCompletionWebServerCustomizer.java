package top.sywyar.pixivdownload.config.http;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.ServletException;
import org.apache.catalina.AccessLog;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * 保证异步请求无论怎样结束，监听器都会收到 {@code onComplete}。
 *
 * <p>工作线程写出失败时，如果容器线程刚做完最后一次错误检查、还没有交还连接，Tomcat 会直接回收请求，
 * 不再回调 {@link jakarta.servlet.AsyncListener}。请求持有的租约和并发许可都靠这个回调释放，漏掉一次就会一直占用。
 */
@Component
public final class AsyncCompletionWebServerCustomizer implements WebServerFactoryCustomizer<TomcatServletWebServerFactory> {

    @Override
    public void customize(TomcatServletWebServerFactory factory) {
        factory.addContextValves(new CompletionValve());
    }

    /** Tomcat 回收请求前一定会写访问日志，被强制回收的请求也不例外；这里只借用这个时机，不输出日志。 */
    private static final class CompletionValve extends ValveBase implements AccessLog {
        private CompletionValve() {
            super(true);
        }

        @Override
        public void invoke(Request request, Response response) throws IOException, ServletException {
            getNext().invoke(request, response);
        }

        @Override
        public void log(Request request, Response response, long time) {
            // 正常结束的请求此时已经离开异步状态。
            if (!request.isAsync()) return;
            var async = request.getAsyncContextInternal();
            var coyoteRequest = request.getCoyoteRequest();
            // 回收阶段已清除容器线程标记，补上后监听器才能按正常错误流程使用 AsyncContext。
            coyoteRequest.setRequestThread();
            try {
                async.setErrorState((Throwable) request.getAttribute(RequestDispatcher.ERROR_EXCEPTION), true);
            } finally {
                async.fireOnComplete();
                async.decrementInProgressAsyncCount();
                coyoteRequest.clearRequestThread();
            }
        }

        @Override
        public void setRequestAttributesEnabled(boolean enabled) {
        }

        @Override
        public boolean getRequestAttributesEnabled() {
            return false;
        }
    }
}
