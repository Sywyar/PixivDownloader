package top.sywyar.pixivdownload.storages3;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class S3ReadCacheTest {
    @TempDir Path dir;

    @Test void onlyCompleteVerifiedReadsSurviveRestart() throws Exception {
        byte[] body = {1, 2, 3, 4};
        String sha = digest(body);
        String name = S3ReadCache.name("bucket/p0", "v1", sha, "jpg");
        try (var cache = new S3ReadCache(dir, 10, 2)) {
            try (var interrupted = cache.acquire(name, true)) {
                assertThat(interrupted.capture(new ByteArrayInputStream(body), body.length, sha).read()).isOne();
            }
            assertThat(cache.acquire(name, false)).isNull();
            try (var changed = cache.acquire(name, true)) {
                changed.capture(new ByteArrayInputStream(new byte[4]), 4, sha).transferTo(OutputStream.nullOutputStream());
            }
            assertThat(cache.acquire(name, false)).isNull();
            fill(cache, name, body);
        }
        try (var reopened = new S3ReadCache(dir, 10, 2);
             var cached = reopened.acquire(name, false)) {
            assertThat(Files.readAllBytes(cached.hit(sha))).isEqualTo(body);
        }
        Files.write(dir.resolve(name), new byte[4]);
        try (var cache = new S3ReadCache(dir, 10, 2);
             var damaged = cache.acquire(name, true)) {
            assertThat(damaged.hit(sha)).isNull();
            damaged.capture(new ByteArrayInputStream(body), body.length, sha).transferTo(OutputStream.nullOutputStream());
            assertThat(Files.readAllBytes(damaged.hit(sha))).isEqualTo(body);
        }
    }

    @Test void readersShareACompletedFillAndPinnedFilesAreNotEvicted() throws Exception {
        byte[] body = {1, 2, 3};
        String sha = digest(body);
        String first = S3ReadCache.name("one", "v1", sha, "png");
        String second = S3ReadCache.name("two", "v2", sha, "png");
        try (var cache = new S3ReadCache(dir, 4, 2);
             var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            try (var writer = cache.acquire(first, true)) {
                var follower = threads.submit(() -> {
                    try (var lease = cache.acquire(first, true)) { return Files.readAllBytes(lease.hit(sha)); }
                });
                writer.capture(new ByteArrayInputStream(body), body.length, sha).transferTo(OutputStream.nullOutputStream());
                assertThat(follower.get(5, TimeUnit.SECONDS)).isEqualTo(body);
                fill(cache, second, body);
                assertThat(cache.acquire(second, false)).isNull();
                assertThat(Files.readAllBytes(writer.hit(sha))).isEqualTo(body);
            }
            fill(cache, second, body);
            assertThat(cache.acquire(first, false)).isNull();
            try (var hit = cache.acquire(second, false)) { assertThat(hit.hit(sha)).isRegularFile(); }
        }
    }

    @Test void pluginShutdownRetainsOwnershipUntilActiveReadsFinish() throws Exception {
        byte[] body = {1, 2, 3};
        String sha = digest(body);
        String name = S3ReadCache.name("image", "v1", sha, "jpg");
        try (var old = new S3ReadCache(dir); var next = new S3ReadCache(dir)) {
            try (var inFlight = old.acquire(name, true)) {
                old.close();
                assertThat(next.acquire(name, true)).isNull();
                inFlight.capture(new ByteArrayInputStream(body), body.length, sha).transferTo(OutputStream.nullOutputStream());
            }
            try (var reopened = next.acquire(name, false)) {
                assertThat(Files.readAllBytes(reopened.hit(sha))).isEqualTo(body);
            }
        }
    }

    @Test void expirySurvivesRestartAndZeroDisablesCaching() throws Exception {
        byte[] bytes = {1, 2, 3};
        String name = S3ReadCache.name("work", "version", digest(bytes), "png");
        try (var cache = new S3ReadCache(dir)) { fill(cache, name, bytes); }
        Files.setLastModifiedTime(dir.resolve(name), java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().minusSeconds(3700)));
        try (var cache = new S3ReadCache(dir)) {
            cache.cleanExpired();
            assertThat(dir.resolve(name)).doesNotExist();
            assertThat(cache.acquire(name, false)).isNull();
            fill(cache, name, bytes);
        }
        try (var disabled = new S3ReadCache(dir, 0)) {
            disabled.cleanExpired();
            assertThat(disabled.acquire(name, true)).isNull();
            assertThat(dir.resolve(name)).doesNotExist();
        }
    }

    private static void fill(S3ReadCache cache, String name, byte[] body) throws Exception {
        try (var lease = cache.acquire(name, true)) {
            lease.capture(new ByteArrayInputStream(body), body.length, digest(body)).transferTo(OutputStream.nullOutputStream());
        }
    }

    private static String digest(byte[] body) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
    }
}
