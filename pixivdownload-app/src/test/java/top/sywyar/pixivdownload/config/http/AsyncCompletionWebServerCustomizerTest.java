package top.sywyar.pixivdownload.config.http;

import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.core.StandardContext;
import org.apache.coyote.http11.Http11NioProtocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("异步请求结束时的完成回调")
public class AsyncCompletionWebServerCustomizerTest {

    enum Ending {
        COMPLETED,
        DISCONNECTED,
        /** 写出失败落在容器线程最后一次检查错误之后，Tomcat 直接回收请求。 */
        DISCONNECTED_WHILE_RETURNING
    }

    @TempDir
    Path temp;

    @AfterEach
    void releaseProtocol() {
        HeldProtocol.beforeNextReturn(null);
    }

    @ParameterizedTest
    @EnumSource(Ending.class)
    @DisplayName("正常完成、断开以及断开时请求被直接回收，都恰好回调一次 onComplete 且不残留进行中的请求")
    void completesExactlyOnce(Ending ending) throws Exception {
        var events = new CopyOnWriteArrayList<String>();
        var streaming = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        var returning = new CountDownLatch(1);
        var factory = new TomcatServletWebServerFactory(0);
        factory.setAddress(InetAddress.getLoopbackAddress());
        factory.setBaseDirectory(temp.toFile());
        factory.setProtocol(HeldProtocol.class.getName());
        new AsyncCompletionWebServerCustomizer().customize(factory);
        var server = (TomcatWebServer) factory.getWebServer(context -> {
            var servlet = context.addServlet("stream", new HttpServlet() {
                @Override
                protected void service(HttpServletRequest request, HttpServletResponse response) {
                    var async = request.startAsync();
                    async.addListener(recording(events));
                    Thread.ofPlatform().daemon().start(() -> {
                        streaming.countDown();
                        await(proceed);
                        try {
                            for (int index = 0; index < 32; index++) {
                                response.getOutputStream().write(new byte[8192]);
                                response.getOutputStream().flush();
                            }
                            async.complete();
                        } catch (IOException disconnected) {
                            // 断开后由容器结束请求。
                        } finally {
                            exited.countDown();
                        }
                    });
                }
            });
            servlet.setAsyncSupported(true);
            servlet.addMapping("/stream");
        });
        server.start();
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), server.getPort())) {
            if (ending == Ending.DISCONNECTED_WHILE_RETURNING) {
                HeldProtocol.beforeNextReturn(() -> {
                    returning.countDown();
                    await(exited);
                });
            }
            socket.getOutputStream().write("GET /stream HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.US_ASCII));
            assertThat(streaming.await(5, TimeUnit.SECONDS)).isTrue();
            if (ending == Ending.COMPLETED) {
                proceed.countDown();
                assertThat(socket.getInputStream().readAllBytes()).hasSizeGreaterThan(32 * 8192);
            } else {
                if (ending == Ending.DISCONNECTED_WHILE_RETURNING) {
                    assertThat(returning.await(5, TimeUnit.SECONDS)).isTrue();
                }
                socket.setSoLinger(true, 0);
                socket.close();
                proceed.countDown();
            }
            assertThat(exited.await(5, TimeUnit.SECONDS)).isTrue();
            var context = (StandardContext) server.getTomcat().getHost().findChildren()[0];
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((!events.contains("complete") || context.getInProgressAsyncCount() > 0) && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(context.getInProgressAsyncCount()).isZero();
        } finally {
            proceed.countDown();
            // 停止服务器会等待容器线程退出，之后不会再有迟到的重复回调。
            server.stop();
            server.destroy();
        }
        assertThat(events).isEqualTo(ending == Ending.COMPLETED ? List.of("complete") : List.of("error", "complete"));
    }

    private static AsyncListener recording(List<String> events) {
        return new AsyncListener() {
            @Override
            public void onComplete(AsyncEvent event) {
                events.add("complete");
            }

            @Override
            public void onTimeout(AsyncEvent event) {
                events.add("timeout");
            }

            @Override
            public void onError(AsyncEvent event) {
                events.add("error");
            }

            @Override
            public void onStartAsync(AsyncEvent event) {
                events.add("start");
            }
        };
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** 让容器线程在处理完下一个请求、判断是否关闭连接之前执行给定动作。 */
    public static final class HeldProtocol extends Http11NioProtocol {
        private static final AtomicInteger REMAINING = new AtomicInteger();
        private static volatile Runnable action;

        public static void beforeNextReturn(Runnable held) {
            action = held;
            // 每个请求读取两次该配置：先是解析完请求头，然后是业务处理完。
            REMAINING.set(held == null ? 0 : 2);
        }

        @Override
        public boolean getDisableUploadTimeout() {
            if (REMAINING.getAndUpdate(count -> Math.max(0, count - 1)) == 1) {
                action.run();
            }
            return super.getDisableUploadTimeout();
        }
    }
}
