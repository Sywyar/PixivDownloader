package top.sywyar.pixivdownload.core.asset.storage;

import org.springframework.core.io.AbstractResource;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;

/** Spring MVC 的整文件、单段和多段 Range 共用同一份版本信息。 */
public final class StoredWorkResource extends AbstractResource {
    private final WorkStorageReference reference;
    private final WorkStorageProvider engine;
    private final WorkStorageMetadata metadata;

    StoredWorkResource(WorkStorageReference reference, WorkStorageProvider engine, WorkStorageMetadata metadata) {
        this.reference = reference;
        this.engine = engine;
        this.metadata = metadata;
    }

    public <T> T withFile(WorkStorageRead.FileAction<T> processor) throws IOException {
        return WorkStorageRead.withFile(engine, reference, metadata, processor,
                top.sywyar.pixivdownload.config.RuntimeFiles.workReadScratchDirectory());
    }

    public String version() { return metadata.version(); }
    void transfer(long offset, long length, OutputStream output) throws IOException {
        WorkStorageRead.transfer(engine, reference, version(), offset, length, output);
    }

    @Override public long contentLength() { return metadata.length(); }
    @Override public String getDescription() { return "stored work media"; }
    @Override public InputStream getInputStream() {
        return new InputStream() {
            private long position;
            private boolean closed;

            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                Objects.checkFromIndexSize(offset, length, bytes.length);
                if (closed) throw new IOException("Stream closed");
                if (length == 0) return 0;
                if (position == contentLength()) return -1;
                int wanted = (int) Math.min(contentLength() - position, length);
                WorkStorageRead.readFully(engine, reference, version(), position, bytes, offset, wanted);
                position += wanted;
                return wanted;
            }

            @Override public byte[] readAllBytes() throws IOException {
                if (closed) throw new IOException("Stream closed");
                long remaining = contentLength() - position;
                if (remaining > Integer.MAX_VALUE - 8) throw new IOException("Work file is too large for a byte array");
                byte[] bytes = new byte[(int) remaining];
                if (bytes.length > 0) read(bytes, 0, bytes.length);
                return bytes;
            }

            @Override public long transferTo(OutputStream destination) throws IOException {
                if (closed) throw new IOException("Stream closed");
                long remaining = contentLength() - position;
                transfer(position, remaining, destination);
                position += remaining;
                return remaining;
            }

            @Override public int read() throws IOException {
                byte[] single = new byte[1];
                return read(single, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(single[0]);
            }

            @Override public long skip(long bytes) {
                long count = Math.clamp(bytes, 0, contentLength() - position);
                position += count;
                return count;
            }

            @Override public void close() { closed = true; }
        };
    }
}
