package top.sywyar.pixivdownload.openapi;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30)
class ApiReferenceCacheTest {
    @Test
    void warmsBeforeAnyReadAndServesTheFirstLocaleWhileTheNextIsRendering() throws Exception {
        var first = new ApiReferenceDocument(new byte[] {1});
        var second = new ApiReferenceDocument(new byte[] {2});
        var secondStarted = new CountDownLatch(1);
        var releaseSecond = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var inputs = inputs(false);
        try (var cache = new ApiReferenceCache(List.of(Locale.ENGLISH, Locale.JAPANESE), () -> inputs, (locale, access) -> {
            calls.incrementAndGet();
            if (locale.equals(Locale.ENGLISH)) return first;
            secondStarted.countDown();
            releaseSecond.await();
            return second;
        })) {
            cache.start();
            cache.start();
            assertThat(secondStarted.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(cache.read(Locale.ENGLISH)).isSameAs(first);
            releaseSecond.countDown();
            assertThat(cache.read(Locale.JAPANESE)).isSameAs(second);
            assertThat(cache.read(Locale.ENGLISH)).isSameAs(first);
            assertThat(calls.get()).isEqualTo(2);
        }
    }

    @Test
    void discardsAChangedGenerationAndRefreshesAgainWithoutAnHttpRequest() throws Exception {
        var inputs = new AtomicReference<>(inputs(false));
        var firstStarted = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var updated = new CountDownLatch(1);
        var backToSetup = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var expected = new ApiReferenceDocument(new byte[] {1});
        try (var cache = new ApiReferenceCache(List.of(Locale.ENGLISH), inputs::get, (locale, access) -> {
            if (calls.getAndIncrement() == 0) {
                firstStarted.countDown();
                releaseFirst.await();
            } else if (access.setupComplete()) {
                updated.countDown();
                return expected;
            } else {
                backToSetup.countDown();
            }
            return new ApiReferenceDocument(new byte[] {0});
        })) {
            cache.start();
            assertThat(firstStarted.await(10, TimeUnit.SECONDS)).isTrue();
            inputs.set(inputs(true));
            releaseFirst.countDown();
            assertThat(updated.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(cache.read(Locale.ENGLISH)).isSameAs(expected);
            inputs.set(inputs(false));
            assertThat(backToSetup.await(12, TimeUnit.SECONDS)).isTrue();
            assertThat(cache.read(Locale.ENGLISH)).isNotSameAs(expected);
        }
    }

    @Test
    void retriesAFailedLocaleWithoutLosingTheOtherLanguage() throws Exception {
        var attempts = new AtomicInteger();
        var english = new ApiReferenceDocument(new byte[] {1});
        var japanese = new ApiReferenceDocument(new byte[] {2});
        var retry = new CountDownLatch(1);
        var inputs = inputs(false);
        try (var cache = new ApiReferenceCache(List.of(Locale.ENGLISH, Locale.JAPANESE), () -> inputs, (locale, access) -> {
            if (locale.equals(Locale.ENGLISH)) return english;
            if (attempts.getAndIncrement() == 0) throw new IllegalArgumentException("invalid test schema");
            retry.countDown();
            return japanese;
        })) {
            cache.start();
            assertThatThrownBy(() -> cache.read(Locale.JAPANESE)).hasRootCauseMessage("invalid test schema");
            assertThat(cache.read(Locale.ENGLISH)).isSameAs(english);
            assertThat(retry.await(12, TimeUnit.SECONDS)).isTrue();
            // The worker publishes immediately after the renderer returns.
            org.awaitility.Awaitility.await().ignoreExceptions().untilAsserted(() ->
                    assertThat(cache.read(Locale.JAPANESE)).isSameAs(japanese));
        }
    }

    @Test
    @org.junit.jupiter.api.DisplayName("关闭目录时在下一条路由前停止，即使渲染器已消费中断信号")
    void closeStopsAnInFlightCatalogBetweenHandlers() throws Exception {
        var docs = new ApiOperationDocumentation(new top.sywyar.pixivdownload.i18n.CatalogLocaleBundlePolicy(
                new top.sywyar.pixivdownload.i18n.LocaleCatalogLoader(null).load()));
        var handler = new org.springframework.web.method.HandlerMethod(new ApiOperationDocumentationTest.Reports(), "list");
        var started = new CountDownLatch(1);
        var stopped = new AtomicReference<Throwable>();
        try (var cache = new ApiReferenceCache(List.of(Locale.ENGLISH), () -> inputs(false), (locale, access) -> {
            started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException closing) {
                try {
                    docs.customize(new io.swagger.v3.oas.models.Operation(), handler);
                } catch (java.util.concurrent.CancellationException expected) {
                    stopped.set(expected);
                }
            }
            return new ApiReferenceDocument(new byte[]{1});
        })) {
            cache.start();
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(stopped.get()).isInstanceOf(java.util.concurrent.CancellationException.class);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("读者发现权限变化时中止过期渲染，即使权限随即恢复也不能发布旧文档")
    void readerCancelsAnObsoleteGenerationEvenWhenAccessChangesBack() throws Exception {
        var original = inputs(false);
        var access = new AtomicReference<>(original);
        var started = new CountDownLatch(1);
        var readerObservedChange = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var staleRoute = new AtomicInteger();
        var expected = new ApiReferenceDocument(new byte[] {1});
        try (var cache = new ApiReferenceCache(List.of(Locale.ENGLISH), () -> {
            var observed = access.get();
            if (observed != original) readerObservedChange.countDown();
            return observed;
        }, (locale, current) -> {
            if (calls.incrementAndGet() == 1) {
                started.countDown();
                resume.await();
                ApiReferenceCache.checkRendering();
                staleRoute.incrementAndGet();
                return new ApiReferenceDocument(new byte[] {0});
            }
            return expected;
        })) {
            cache.start();
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            access.set(inputs(true));
            var read = new java.util.concurrent.FutureTask<>(() -> cache.read(Locale.ENGLISH));
            var reader = Thread.startVirtualThread(read);
            try {
                assertThat(readerObservedChange.await(10, TimeUnit.SECONDS)).isTrue();
            } finally {
                reader.interrupt();
                reader.join();
            }
            assertThatThrownBy(read::get).hasCauseInstanceOf(InterruptedException.class);
            access.set(original);
            resume.countDown();
            assertThat(cache.read(Locale.ENGLISH).forRequest(new org.springframework.mock.web.MockHttpServletRequest()))
                    .containsExactly(1);
            assertThat(staleRoute.get()).isZero();
        }
    }

    private static ApiReferenceCache.Inputs inputs(boolean setupComplete) {
        return new ApiReferenceCache.Inputs(1, List.of(), Map.of(), 1,
                new ApiReferenceSecurity.InstanceAccess(setupComplete));
    }
}
