package top.sywyar.pixivdownload.storages3;

import top.sywyar.pixivdownload.core.download.DownloadStepProgress;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Map;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import top.sywyar.pixivdownload.plugin.api.storage.PluginMainDatabase;

/** Moves committed work into its human-readable bucket path without exposing a partial replacement to application readers. */
final class S3PathPublisher {
    private static final String OWNER = "pixivdownload-owner";
    private static final String REVISION = "pixivdownload-revision";
    private static final int PART_SIZE = 16 * 1024 * 1024;
    private final PluginMainDatabase database;
    private final S3MultipartUploads multipart;

    S3PathPublisher(PluginMainDatabase database, S3MultipartUploads multipart) {
        this.database = database;
        this.multipart = multipart;
    }

    static HeadObjectResponse destination(S3Client client, S3Target target, S3Paths path) throws IOException {
        try {
            var head = client.headObject(r -> r.bucket(target.bucket()).key(path.key()));
            if (!path.token().equals(head.metadata().get(OWNER))) throw new FileAlreadyExistsException(path.key());
            return head;
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404) return null;
            throw failure;
        }
    }

    private record Source(S3Index.Entry entry, S3Paths path) {
        private String physicalKey(String expectedHash) throws IOException {
            if (entry == null) {
                if (S3Paths.DELETE.equals(path.pending())) return path.key();
                throw new IOException("Unindexed S3 migration source");
            }
            if (!expectedHash.equalsIgnoreCase(entry.sha256())) throw new IOException("S3 migration source changed");
            String key = entry.generation();
            boolean owned = path == null ? S3Paths.isGeneration(key) : path.pending().isEmpty() && key.equals(path.key());
            if (!owned) throw new IOException("S3 migration source ownership changed");
            return key;
        }
    }

    /** 宿主持有清理凭据，直到对象删除、命名路径和内容索引都已提交。 */
    void removeVerified(S3Client client, S3Target target, WorkStorageReference ref, String sha256) throws IOException {
        if (sha256 == null || !sha256.matches("[a-fA-F0-9]{64}")) throw new IllegalArgumentException("Invalid source digest");
        String id = S3Index.id(ref.location(), ref.key());
        var source = source(id);
        if (source.path() != null && S3Paths.isGeneration(source.path().pending())) {
            finish(client, target, ref.location(), source.path());
            source = source(id);
        }
        var path = source.path();
        var entry = source.entry();
        if (entry == null && path == null) return;
        String key = source.physicalKey(sha256);
        String etag = verifiedVersion(client, target.bucket(), key, path, sha256);
        database.transaction(session -> {
            // 条件删除前先锁定对应索引；若 DELETE 响应丢失，仍可按原凭据重试。
            if (!java.util.Objects.equals(path, S3Paths.find(session, "work_id", id))
                    || !java.util.Objects.equals(entry, S3Index.find(session, id))
                    || (path != null && !path.release(session)) || !S3Index.replace(session, id, entry, null))
                throw new UncheckedIOException(new IOException("Concurrent S3 migration source change"));
            if (etag != null) client.deleteObject(r -> r.bucket(target.bucket()).key(key).ifMatch(etag));
            return null;
        });
    }

    private Source source(String id) {
        return database.read(s -> new Source(S3Index.find(s, id), S3Paths.find(s, "work_id", id)));
    }

    private static String verifiedVersion(S3Client client, String bucket, String key, S3Paths path, String sha256) throws IOException {
        try (var stream = client.getObject(r -> r.bucket(bucket).key(key))) {
            var response = stream.response();
            if (path != null && !path.token().equals(response.metadata().get(OWNER))) throw new FileAlreadyExistsException(key);
            if (response.eTag() == null || response.eTag().isBlank()
                    || !sha256.equalsIgnoreCase(S3Storage.digest(stream, response.contentLength(), "queue.upload.verify-existing")))
                throw new IOException("S3 migration source changed");
            return response.eTag();
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404) return null;
            throw failure;
        }
    }

    boolean finish(S3Client client, S3Target target, URI location, S3Paths path) {
        // Multipart copying can take minutes. Only its final conditional request belongs under the database lock.
        try (var prepared = S3Paths.DELETE.equals(path.pending()) || alreadyCopied(destination(client, target, path), path)
                ? null : prepare(client, target.bucket(), location, path)) {
            return database.transaction(session -> {
                if (!path.lock(session)) return false;
                try {
                    var existing = destination(client, target, path);
                    if (S3Paths.DELETE.equals(path.pending())) {
                        if (existing != null) client.deleteObject(r -> r.bucket(target.bucket()).key(path.key()).ifMatch(existing.eTag()));
                    } else {
                        var current = S3Index.find(session, path.work());
                        if (current == null || !current.generation().equals(path.pending())) throw new IOException("S3 work generation changed");
                        if (!alreadyCopied(existing, path)) {
                            if (prepared == null) throw new IOException("S3 work path changed during publication");
                            prepared.complete(existing);
                        }
                        if (!S3Index.replace(session, path.work(), current, new S3Index.Entry(path.key(), current.sha256())))
                            throw new IOException("S3 work path changed");
                        S3Index.enqueue(session, location, path.pending(), 0L);
                    }
                    path.finish(session);
                    return true;
                } catch (IOException failure) { throw new UncheckedIOException(failure); }
            });
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private static boolean alreadyCopied(HeadObjectResponse head, S3Paths path) {
        return head != null && path.pending().equals(head.metadata().get(REVISION));
    }

    private static void reportCopy(long copied, long size) {
        if (DownloadStepProgress.CURRENT.isBound())
            new DownloadStepProgress("storage-s3", "queue.path.copy", null, DownloadStepProgress.Unit.BYTES, copied, size).report();
    }

    private interface PreparedCopy extends AutoCloseable {
        void complete(HeadObjectResponse existing) throws IOException;
        default void close() {}
    }

    private PreparedCopy prepare(S3Client client, String bucket, URI location, S3Paths path) throws IOException {
        String source = path.pending();
        String key = path.key();
        var metadata = Map.of(OWNER, path.token(), REVISION, source);
        long size = client.headObject(r -> r.bucket(bucket).key(source)).contentLength();
        reportCopy(0, size);
        if (size <= PART_SIZE) return existing -> {
            var copy = CopyObjectRequest.builder().sourceBucket(bucket).sourceKey(source).destinationBucket(bucket)
                    .destinationKey(key).metadataDirective(MetadataDirective.REPLACE).metadata(metadata);
            if (existing == null) copy.ifNoneMatch("*"); else copy.ifMatch(existing.eTag());
            client.copyObject(copy.build());
            reportCopy(size, size);
        };

        var upload = multipart.begin(location, client, bucket, key,
                () -> client.createMultipartUpload(r -> r.bucket(bucket).key(key).metadata(metadata)).uploadId());
        var parts = new ArrayList<CompletedPart>();
        try {
            for (long offset = 0; offset < size; offset += PART_SIZE) {
                int number = parts.size() + 1;
                String range = "bytes=" + offset + "-" + (Math.min(size, offset + PART_SIZE) - 1);
                upload.renew();
                var response = client.uploadPartCopy(r -> r.sourceBucket(bucket).sourceKey(source).destinationBucket(bucket)
                        .destinationKey(key).uploadId(upload.id()).partNumber(number).copySourceRange(range));
                parts.add(CompletedPart.builder().partNumber(number).eTag(response.copyPartResult().eTag()).build());
                reportCopy(Math.min(size, offset + PART_SIZE), size);
            }
        } catch (IOException | RuntimeException | Error failure) {
            upload.close();
            throw failure;
        }
        return new PreparedCopy() {
            public void complete(HeadObjectResponse existing) throws IOException {
                DownloadStepProgress.stage("storage-s3", "queue.path.commit").report();
                upload.renew();
                var complete = CompleteMultipartUploadRequest.builder().bucket(bucket).key(key).uploadId(upload.id())
                        .multipartUpload(m -> m.parts(parts));
                if (existing == null) complete.ifNoneMatch("*"); else complete.ifMatch(existing.eTag());
                client.completeMultipartUpload(complete.build());
                upload.completed();
            }

            public void close() { upload.close(); }
        };
    }
}
