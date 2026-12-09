package top.sywyar.pixivdownload.storages3;

import top.sywyar.pixivdownload.core.download.DownloadStepProgress;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageReference;
import top.sywyar.pixivdownload.core.asset.storage.WorkStorageMetadata;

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
    private final S3StagingJournal staging;

    S3PathPublisher(PluginMainDatabase database, S3MultipartUploads multipart, S3StagingJournal staging) {
        this.database = database;
        this.multipart = multipart;
        this.staging = staging;
    }

    static HeadObjectResponse destination(S3Client client, S3Target target, S3Paths path) throws IOException {
        var head = head(client, target.bucket(), path.key());
        if (head != null && !path.token().equals(head.metadata().get(OWNER))) throw new FileAlreadyExistsException(path.key());
        return head;
    }

    private static HeadObjectResponse head(S3Client client, String bucket, String key) {
        try {
            return client.headObject(r -> r.bucket(bucket).key(key));
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404) return null;
            throw failure;
        }
    }

    record Source(S3Index.Entry entry, S3Paths path) {
        boolean ownsReadObject(Map<String, String> metadata) {
            String key = entry.generation();
            return S3Paths.isGeneration(key) || path != null && path.pending().isEmpty()
                    && key.equals(path.key()) && path.token().equals(metadata.get(OWNER));
        }
    }

    S3Paths rememberNamed(S3Client client, S3Target target, S3Paths next, S3Paths previous, S3Index.Entry entry)
            throws IOException {
        var existing = destination(client, target, next);
        if (existing == null) return next;
        if (entry != null && previous != null && (entry.generation().equals(next.key()) || alreadyCopied(existing, previous)))
            return next.withNamedVersion(version(existing), entry.sha256());
        return previous == null ? next : next.withNamedVersion(previous.namedVersion(), previous.digest());
    }

    boolean isMigrationSourceCurrent(S3Client client, S3Target target, WorkStorageReference ref,
                               WorkStorageMetadata expected, String sha256) throws IOException {
        var source = source(S3Index.id(ref.location(), ref.key()));
        var entry = source.entry();
        var path = source.path();
        if (entry == null || path == null || !sha256.equalsIgnoreCase(entry.sha256())) return false;
        String key = entry.generation();
        boolean staged = S3Paths.isGeneration(key) && key.equals(path.pending());
        boolean named = path.pending().isEmpty() && key.equals(path.key());
        String prefix = key + "\n";
        if ((!staged && !named) || !expected.version().startsWith(prefix)) return false;

        String etag = expected.version().substring(prefix.length());
        var current = client.headObject(r -> r.bucket(target.bucket()).key(key).ifMatch(etag));
        return etag.equals(current.eTag()) && current.contentLength() == expected.length()
                && (!named || path.token().equals(current.metadata().get(OWNER)));
    }

    /** 核验成功后先提交删除意图，使后台复制即使持有旧任务也无法再发布此命名路径。 */
    void removeVerified(S3Client client, S3Target target, WorkStorageReference ref, String sha256) throws IOException {
        if (sha256 == null || !sha256.matches("[a-fA-F0-9]{64}")) throw new IllegalArgumentException("Invalid source digest");
        String id = S3Index.id(ref.location(), ref.key());
        var source = source(id);
        var path = source.path();
        var entry = source.entry();
        if (path == null && entry == null) return;
        if (path == null) throw new IOException("STORAGE_REFERENCE_CHANGED");

        S3Paths deletion;
        if (path.deleting()) {
            if (!path.hostRetry() || entry != null || !sha256.equalsIgnoreCase(path.digest()))
                throw new IOException("STORAGE_DELETE_EVIDENCE_MISSING");
            deletion = path;
        } else {
            deletion = deletion(client, target, path, entry, sha256, true);
            database.transaction(session -> {
                if (!deletion.schedule(session, ref.location(), path) || !S3Index.replace(session, id, entry, null))
                    throw new UncheckedIOException(new IOException("STORAGE_REFERENCE_CHANGED"));
                return null;
            });
        }
        if (!finish(client, target, ref.location(), deletion) && !source(id).equals(new Source(null, null)))
            throw new IOException("STORAGE_REFERENCE_CHANGED");
    }

    static void verifyWriteSource(S3Client client, S3Target target, S3Index.Entry entry, String sha256) throws IOException {
        if (entry == null || !sha256.equalsIgnoreCase(entry.sha256())
                || verifiedVersion(client, target.bucket(), entry.generation(), null, sha256).isEmpty())
            throw new IOException("STORAGE_SOURCE_CHANGED");
    }

    S3Paths deletion(S3Client client, S3Target target, S3Paths path, S3Index.Entry entry,
                     String sha256, boolean hostRetry) throws IOException {
        if (sha256 == null) {
            var existing = destination(client, target, path);
            return path.deletion(version(existing), "", "", "", false);
        }
        if (entry == null || !sha256.equalsIgnoreCase(entry.sha256())) throw new IOException("STORAGE_SOURCE_CHANGED");
        String key = entry.generation();
        String bucket = target.bucket();
        if (path.pending().isEmpty() && key.equals(path.key())) {
            String verified = verifiedVersion(client, bucket, key, path, sha256);
            if (!hostRetry && verified.isEmpty()) throw new IOException("STORAGE_SOURCE_CHANGED");
            return path.deletion(verified, sha256, "", "", hostRetry);
        }
        if (!S3Paths.isGeneration(key) || !key.equals(path.pending())) throw new IOException("STORAGE_REFERENCE_CHANGED");
        String staged = verifiedVersion(client, bucket, key, null, sha256);
        if (!hostRetry && staged.isEmpty()) throw new IOException("STORAGE_SOURCE_CHANGED");
        var existing = destination(client, target, path);
        String named = "";
        if (existing != null) {
            String expected = sha256;
            if (!alreadyCopied(existing, path)) {
                if (path.digest().isEmpty() || !path.namedVersion().equals(version(existing)))
                    throw new IOException("STORAGE_DELETE_EVIDENCE_MISSING");
                expected = path.digest();
            }
            named = verifiedVersion(client, bucket, path.key(), path, expected);
            if (!named.equals(version(existing))) throw new IOException("STORAGE_SOURCE_CHANGED");
        }
        return path.deletion(named, sha256, key, staged, hostRetry);
    }

    Source source(String id) {
        return database.read(s -> new Source(S3Index.find(s, id), S3Paths.find(s, "work_id", id)));
    }

    private static String verifiedVersion(S3Client client, String bucket, String key, S3Paths path, String sha256) throws IOException {
        try (var stream = client.getObject(r -> r.bucket(bucket).key(key))) {
            var response = stream.response();
            if (path != null && !path.token().equals(response.metadata().get(OWNER))) throw new FileAlreadyExistsException(key);
            String version = version(response.eTag(), response.versionId());
            if (!sha256.equalsIgnoreCase(S3Storage.digest(stream, response.contentLength(), "queue.upload.verify-existing")))
                throw new IOException("STORAGE_SOURCE_CHANGED");
            return version;
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404) return "";
            throw failure;
        }
    }

    private static String version(HeadObjectResponse head) throws IOException {
        return head == null ? "" : version(head.eTag(), head.versionId());
    }

    private static String version(String etag, String versionId) throws IOException {
        if (etag == null || etag.isBlank() || etag.indexOf('*') >= 0 || etag.indexOf(',') >= 0
                || etag.chars().anyMatch(Character::isISOControl))
            throw new IOException("STORAGE_DELETE_EVIDENCE_MISSING");
        return etag + "\n" + java.util.Objects.toString(versionId, "");
    }

    private static void deleteVersion(S3Client client, String bucket, String key, String version) {
        if (version.isEmpty()) return;
        String etag = version.substring(0, version.indexOf('\n'));
        try {
            client.deleteObject(r -> r.bucket(bucket).key(key).ifMatch(etag));
        } catch (S3Exception failure) {
            if (failure.statusCode() == 404) return;
            if (failure.statusCode() == 409 || failure.statusCode() == 412)
                throw new UncheckedIOException(new IOException("STORAGE_DELETE_PRECONDITION_FAILED"));
            throw failure;
        }
    }

    private static void deleteBound(S3Client client, String bucket, String key, HeadObjectResponse existing, String version)
            throws IOException {
        if (existing == null) return;
        if (version.isEmpty()) throw new IOException("STORAGE_DELETE_EVIDENCE_MISSING");
        if (!version.equals(version(existing))) throw new IOException("STORAGE_DELETE_PRECONDITION_FAILED");
        deleteVersion(client, bucket, key, version);
    }

    boolean finish(S3Client client, S3Target target, URI location, S3Paths path) {
        if (!path.stagedKey().isEmpty()) {
            try {
                // A committed deletion owns this generation. Stale upload recovery must not enqueue it for unconditional GC.
                staging.forget(path.stagedKey());
            } catch (java.sql.SQLException failure) {
                throw new UncheckedIOException(new IOException("Could not settle S3 staging ownership", failure));
            }
        }
        // Multipart copying can take minutes. Only its final conditional request belongs under the database lock.
        try (var prepared = path.deleting() || alreadyCopied(destination(client, target, path), path)
                ? null : prepare(client, target.bucket(), location, path)) {
            return database.transaction(session -> {
                if (!path.lock(session)) return false;
                try {
                    var existing = destination(client, target, path);
                    if (path.deleting()) {
                        String bucket = target.bucket();
                        if (!path.stagedKey().isEmpty()) {
                            if (!S3Paths.isGeneration(path.stagedKey())) throw new IOException("STORAGE_DELETE_EVIDENCE_MISSING");
                            deleteBound(client, bucket, path.stagedKey(), head(client, bucket, path.stagedKey()), path.stagedVersion());
                        }
                        deleteBound(client, bucket, path.key(), existing, path.namedVersion());
                    } else {
                        var current = S3Index.find(session, path.work());
                        if (current == null || !current.generation().equals(path.pending())) throw new IOException("S3 work generation changed");
                        if (!alreadyCopied(existing, path)) {
                            if (prepared == null || (existing != null && !path.namedVersion().equals(version(existing))))
                                throw new IOException("STORAGE_REFERENCE_CHANGED");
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
