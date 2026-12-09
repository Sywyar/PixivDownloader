package top.sywyar.pixivdownload.storages3;

import top.sywyar.pixivdownload.core.download.DownloadProgressBudget;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.function.Supplier;
import software.amazon.awssdk.http.ContentStreamProvider;
import software.amazon.awssdk.http.ExecutableHttpRequest;
import software.amazon.awssdk.http.HttpExecuteRequest;
import software.amazon.awssdk.http.SdkHttpClient;
import top.sywyar.pixivdownload.core.asset.storage.WorkUploadProgress;

/** Observe only the HTTP payload, after hashing and signing. Each retry opens the payload at offset zero. */
record S3UploadTransport(SdkHttpClient delegate) implements SdkHttpClient {
    private static final ScopedValue<Payload> CURRENT = ScopedValue.newInstance();

    static <T> T track(WorkUploadProgress.Tracker tracker, long size, Supplier<T> request) {
        return track(tracker, size, 0, size, request);
    }

    static <T> T track(WorkUploadProgress.Tracker tracker, long size, long start, long total, Supplier<T> request) {
        if (tracker == null) return request.get();
        var payload = new Payload(tracker, size, start, total);
        T response = ScopedValue.where(CURRENT, payload).call(request::get);
        payload.advance(size);
        tracker.acknowledge(size);
        return response;
    }

    @Override public ExecutableHttpRequest prepareRequest(HttpExecuteRequest request) {
        var body = request.contentStreamProvider();
        if (body.isEmpty() || !CURRENT.isBound()) return delegate.prepareRequest(request);
        var payload = CURRENT.get();
        var observed = HttpExecuteRequest.builder().request(request.httpRequest())
                .contentStreamProvider(() -> payload.observe(body.get()));
        request.metricCollector().ifPresent(observed::metricCollector);
        return delegate.prepareRequest(observed.build());
    }

    @Override public void close() { delegate.close(); }

    private static final class Payload {
        private final WorkUploadProgress.Tracker tracker;
        private final long size;
        private long highWater;

        private final DownloadProgressBudget budget = DownloadProgressBudget.MEASUREMENT.isBound() ? DownloadProgressBudget.MEASUREMENT.get() : null;
        private final long start, total;

        Payload(WorkUploadProgress.Tracker tracker, long size, long start, long total) {
            this.start = start;
            this.total = total;
            this.tracker = tracker;
            this.size = size;
        }

        void advance(long offset) {
            long next = Math.min(size, offset);
            if (next > highWater) {
                if (budget != null) budget.measure(start + next, total);
                tracker.transmitted(next - highWater);
                highWater = next;
            }
        }

        InputStream observe(ContentStreamProvider body) {
            return new FilterInputStream(body.newStream()) {
                private long offset;

                @Override public int read() throws IOException {
                    int value = in.read();
                    if (value >= 0) advance(++offset);
                    return value;
                }

                @Override public int read(byte[] buffer, int start, int length) throws IOException {
                    int count = in.read(buffer, start, length);
                    if (count > 0) advance(offset += count);
                    return count;
                }
            };
        }
    }
}
