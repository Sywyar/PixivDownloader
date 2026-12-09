package top.sywyar.pixivdownload.core.asset.storage;

import top.sywyar.pixivdownload.core.download.DownloadStepProgress;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** A single synchronous read. The caller owns the destination and the engine owns the source. */
public final class WorkStorageRead {
    /**
     * Local processors must finish using the read-only file before returning.
     * @param <T> type of the result
     */
    @FunctionalInterface
    public interface FileAction<T> {
        /**
         * {@return the result of processing the file}
         * @param file 已登记的本地文件
         * @throws IOException 文件、引擎调用或处理失败
         */
        T apply(Path file) throws IOException;
    }

    @FunctionalInterface
    private interface Reader { void read(InputStream input) throws IOException; }

    private Thread thread = Thread.currentThread();
    private final long offset;
    private final long length;
    private final boolean requiresStorageRead;
    private Reader reader;
    private FileAction<?> processor;
    private boolean active = true;
    private boolean complete;
    private IOException processorIoFailure;
    private RuntimeException processorFailure;

    private WorkStorageRead(long offset, long length, Reader reader, FileAction<?> processor) {
        this(offset, length, reader, processor, false);
    }

    private WorkStorageRead(long offset, long length, Reader reader, FileAction<?> processor, boolean requiresStorageRead) {
        this.offset = offset;
        this.length = length;
        this.requiresStorageRead = requiresStorageRead;
        this.reader = reader;
        this.processor = processor;
    }

    /** {@return first byte requested} */
    public long offset() { return offset; }
    /** {@return number of bytes requested} */
    public long length() { return length; }
    /** {@return whether a local read-only file must be supplied for a decoder or external tool} */
    public boolean requiresFile() { return processor != null; }
    /** {@return whether the provider must read this version from the storage medium, bypassing read caches} */
    public boolean requiresStorageRead() { return requiresStorageRead; }

    private void claim() throws IOException {
        if (thread != Thread.currentThread() || !active) throw new IOException("Expired work storage read");
        active = false;
    }

    /**
     * Consume the positioned stream. Its owner closes it when this call returns.
     * @param input 已定位到请求偏移的输入流
     * @throws IOException 文件、引擎调用或处理失败
     */
    public void fromStream(InputStream input) throws IOException {
        claim();
        if (reader == null) throw new IOException("Work media processor requires a file");
        try { reader.read(input); }
        catch (IOException failure) { processorIoFailure = failure; throw failure; }
        catch (RuntimeException failure) { processorFailure = failure; throw failure; }
        complete = true;
    }

    /**
     * Consume the supplied local version without copying it to a second file.
     * @param path 与所选版本对应的只读文件
     * @throws IOException 文件、引擎调用或处理失败
     */
    public void fromFile(Path path) throws IOException {
        claim();
        if (!path.isAbsolute() || path.getFileSystem() != java.nio.file.FileSystems.getDefault())
            throw new IOException("Expected a materialized local file");
        if (requiresFile()) {
            try {
                processor.apply(path);
            } catch (IOException failure) {
                processorIoFailure = failure;
                throw failure;
            } catch (RuntimeException failure) {
                processorFailure = failure;
                throw failure;
            }
        } else {
            try (var channel = FileChannel.open(path, StandardOpenOption.READ)) {
                channel.position(offset);
                reader.read(Channels.newInputStream(channel));
            }
        }
        complete = true;
    }

    private void run(WorkStorageProvider engine, WorkStorageReference ref, String version) throws IOException {
        try {
            engine.read(ref, version, this);
            if (!complete) throw new IOException("Incomplete work storage read");
        } catch (IOException | RuntimeException failure) {
            if (processorIoFailure != null) throw processorIoFailure;
            if (processorFailure != null) throw processorFailure;
            throw failure;
        } finally {
            processorIoFailure = null;
            processorFailure = null;
            active = false;
            reader = null;
            processor = null;
            thread = null;
        }
    }

    /**
     * Read exactly the requested bytes into a caller-owned buffer.
     * @param engine 负责该位置的存储引擎
     * @param ref 已登记的作品文件引用
     * @param version 必须匹配的对象版本
     * @param offset 从零开始的字节偏移
     * @param bytes 调用方拥有的缓冲区
     * @param start 目标缓冲区起始索引
     * @param count 精确读取的字节数
     * @throws IOException 文件、引擎调用或处理失败
     */
    public static void readFully(WorkStorageProvider engine, WorkStorageReference ref, String version, long offset,
                                 byte[] bytes, int start, int count) throws IOException {
        java.util.Objects.checkFromIndexSize(start, count, bytes.length);
        if (offset < 0) throw new IllegalArgumentException("Invalid read offset");
        new WorkStorageRead(offset, count, input -> {
            if (input.readNBytes(bytes, start, count) != count) throw new EOFException("Incomplete work storage read");
        }, null).run(engine, ref, version);
    }

    /**
     * Copy exactly one range in one provider invocation.
     * @param engine 负责该位置的存储引擎
     * @param ref 已登记的作品文件引用
     * @param version 必须匹配的对象版本
     * @param offset 从零开始的字节偏移
     * @param length 传输的字节数
     * @param output 调用方拥有的输出流
     * @throws IOException 文件、引擎调用或处理失败
     */
    public static void transfer(WorkStorageProvider engine, WorkStorageReference ref, String version, long offset,
                                long length, OutputStream output) throws IOException {
        if (offset < 0 || length < 0) throw new IllegalArgumentException("Invalid read range");
        new WorkStorageRead(offset, length, input -> copy(input, length, output), null).run(engine, ref, version);
    }

    /**
     * Copy a complete version directly from the storage medium for verification.
     * @param engine storage provider
     * @param ref selected physical object
     * @param metadata selected length and version
     * @param output caller-owned destination
     * @throws IOException if the medium cannot supply the selected version
     */
    public static void transferFromStorage(WorkStorageProvider engine, WorkStorageReference ref,
                                           WorkStorageMetadata metadata, OutputStream output) throws IOException {
        long length = metadata.length();
        new WorkStorageRead(0, length, input -> copy(input, length, output), null, true)
                .run(engine, ref, metadata.version());
    }

    private static void copy(InputStream input, long length, OutputStream output) throws IOException {
        byte[] buffer = new byte[(int) Math.min(8192, length)];
        long remaining = length;
        while (remaining > 0) {
            int count = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (count <= 0) throw new EOFException("Incomplete work storage read");
            output.write(buffer, 0, count);
            remaining -= count;
        }
    }

    /**
     * Run a path-based media tool while the provider holds the materialized version.
     * @param <T> 处理结果类型
     * @param engine 负责该位置的存储引擎
     * @param ref 已登记的作品文件引用
     * @param metadata 已选定的文件版本及长度
     * @param processor 在当前线程使用只读文件的处理函数
     * @return 处理函数的结果
     * @throws IOException 文件、引擎调用或处理失败
     */
    public static <T> T withFile(WorkStorageProvider engine, WorkStorageReference ref, WorkStorageMetadata metadata,
                                 FileAction<T> processor) throws IOException {
        return withFile(engine, ref, metadata, processor, null);
    }

    /**
     * Materialize a streamed object only for the duration of the processor callback.
     * @param engine selected storage provider
     * @param ref durable object reference
     * @param metadata length and version captured before reading
     * @param processor synchronous consumer
     * @param scratch instance scratch directory, or null when the provider must supply a file
     * @param <T> result type
     * @return result of the processor
     * @throws IOException on incomplete reads or processor failure
     */
    public static <T> T withFile(WorkStorageProvider engine, WorkStorageReference ref, WorkStorageMetadata metadata,
                                 FileAction<T> processor, Path scratch) throws IOException {
        var result = new java.util.concurrent.atomic.AtomicReference<T>();
        FileAction<T> consume = path -> {
            T value = processor.apply(path);
            result.set(value);
            return value;
        };
        Reader materialize = scratch == null ? null : input -> {
            String key = ref.key();
            int dot = key.lastIndexOf('.');
            String suffix = dot >= 0 && key.substring(dot).matches("\\.[a-zA-Z0-9]{1,12}") ? key.substring(dot) : ".bin";
            java.nio.file.Files.createDirectories(scratch);
            Path file = java.nio.file.Files.createTempFile(scratch, "read-", suffix);
            try {
                try (var output = java.nio.file.Files.newOutputStream(file)) {
                    var measured = DownloadStepProgress.measureBytes(output, "common", "download.storage.materialize",
                            suffix.substring(1).toUpperCase(java.util.Locale.ROOT), metadata.length());
                    copy(input, metadata.length(), measured);
                } finally {
                    DownloadStepProgress.clear();
                }
                consume.apply(file);
            } finally { java.nio.file.Files.deleteIfExists(file); }
        };
        new WorkStorageRead(0, metadata.length(), materialize, consume).run(engine, ref, metadata.version());
        return result.get();
    }
}
