package top.sywyar.pixivdownload.storages3;

import top.sywyar.pixivdownload.core.download.DownloadStepProgress;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.*;
import java.util.*;
import java.util.regex.Pattern;

/** Versioned, immutable local copies of complete S3 reads. A lease pins the file while a caller uses it. */
final class S3ReadCache implements AutoCloseable {
    private static final Pattern FILE = Pattern.compile("[a-f0-9]{64}\\.[a-z0-9]{1,12}");
    private final Path root;
    private final long capacity;
    static final int DEFAULT_TTL_MINUTES = 60;
    private final int maxFiles;
    private final long ttlMillis;
    private final Map<String, Entry> entries = new LinkedHashMap<>(16, .75f, true);
    private FileChannel ownership;
    private boolean closed;
    private long bytes;
    private int files;
    private int pending;
    private int active;

    S3ReadCache(Path root) { this(root, DEFAULT_TTL_MINUTES); }

    S3ReadCache(Path root, int ttlMinutes) { this(root, 1024L * 1024 * 1024, 1024, ttlMinutes); }

    S3ReadCache(Path root, long capacity, int maxFiles) {
        this(root, capacity, maxFiles, DEFAULT_TTL_MINUTES);
    }

    private S3ReadCache(Path root, long capacity, int maxFiles, int ttlMinutes) {
        if (ttlMinutes < 0) throw new IllegalArgumentException("Negative media cache lifetime");
        this.ttlMillis = java.time.Duration.ofMinutes(ttlMinutes).toMillis();
        this.root = root.toAbsolutePath().normalize();
        this.capacity = capacity;
        this.maxFiles = maxFiles;
    }

    static String name(String id, String version, String sha, String extension) {
        var digest = sha256();
        for (String part : List.of(id, version, sha)) {
            byte[] data = part.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            digest.update(java.nio.ByteBuffer.allocate(Integer.BYTES).putInt(data.length).array());
            digest.update(data);
        }
        return HexFormat.of().formatHex(digest.digest()) + "." +
                (extension.matches("[a-zA-Z0-9]{1,12}") ? extension.toLowerCase(Locale.ROOT) : "bin");
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static final class Entry {
        final Path path;
        long size;
        long published;
        int pins;
        boolean ready;
        boolean invalid;
        volatile BasicFileAttributes verified;
        Entry(Path path) { this.path = path; }
    }

    private void initialize() throws IOException {
        if (ownership != null) return;
        Files.createDirectories(root);
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid media cache directory");
        var channel = FileChannel.open(root.resolve("cache.lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            if (channel.tryLock() == null) throw new IOException("Media cache already in use");
            try (var contents = Files.newDirectoryStream(root)) {
                for (Path file : contents) {
                    String name = file.getFileName().toString();
                    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                    if (name.startsWith("fill-") && name.endsWith(".part")) { Files.delete(file); continue; }
                    if (!FILE.matcher(name).matches()) continue;
                    var entry = new Entry(file);
                    entry.published = Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toMillis();
                    if (expired(entry, System.currentTimeMillis())) { Files.delete(file); continue; }
                    entry.size = Files.size(file);
                    entry.ready = true;
                    entries.put(name, entry);
                    bytes += entry.size;
                    files++;
                    makeRoom(0, 0);
                }
            }
            ownership = channel;
        } finally {
            if (ownership == null) {
                entries.clear();
                bytes = 0;
                files = 0;
                channel.close();
            }
        }
    }

    private boolean expired(Entry entry, long now) {
        return ttlMillis == 0 || now - entry.published >= ttlMillis;
    }

    synchronized void cleanExpired() {
        if (closed || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
        try {
            initialize();
            long now = System.currentTimeMillis();
            var it = entries.values().iterator();
            while (it.hasNext()) {
                var entry = it.next();
                if (!entry.ready || !expired(entry, now)) continue;
                entry.invalid = true;
                if (entry.pins > 0) continue;
                Files.deleteIfExists(entry.path);
                bytes -= entry.size;
                files--;
                it.remove();
            }
        } catch (IOException | OverlappingFileLockException unavailable) {
            // Retry on the next sweep. Expired files are also rejected on lookup.
        }
    }

    synchronized Lease acquire(String name, boolean mayFill) throws InterruptedIOException {
        if (closed || ttlMillis == 0) return null;
        try {
            initialize();
            while (!closed) {
                var entry = entries.get(name);
                if (entry != null && entry.ready && expired(entry, System.currentTimeMillis())) {
                    entry.invalid = true;
                    if (entry.pins > 0) return null;
                    Files.deleteIfExists(entry.path);
                    entries.remove(name);
                    bytes -= entry.size;
                    files--;
                    entry = null;
                }
                if (entry == null) {
                    if (!mayFill || pending >= maxFiles) return null;
                    pending++;
                    entry = new Entry(root.resolve(name));
                    entries.put(name, entry);
                } else if (entry.invalid) {
                    return null;
                } else if (!entry.ready) {
                    wait();
                    continue;
                }
                entry.pins++;
                active++;
                return new Lease(name, entry);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted waiting for stored media");
        } catch (IOException | OverlappingFileLockException unavailable) {
            // This is an optional local copy. The caller can still serve the original range from S3.
        }
        return null;
    }

    private boolean makeRoom(long extra, int count) throws IOException {
        var oldest = entries.values().iterator();
        while (bytes > capacity - extra || files + count > maxFiles) {
            if (!oldest.hasNext()) return false;
            var entry = oldest.next();
            if (entry.pins != 0) continue;
            Files.deleteIfExists(entry.path);
            bytes -= entry.size;
            files--;
            oldest.remove();
        }
        return true;
    }

    final class Lease implements AutoCloseable {
        private final String name;
        private final Entry entry;
        private Path partial;
        private OutputStream output;
        private boolean released;

        private Lease(String name, Entry entry) { this.name = name; this.entry = entry; }

        Path hit(String sha) {
            if (!entry.ready) return null;
            try {
                if (matches(sha)) return entry.path;
            } catch (IOException unavailable) {
                // A lost or damaged cache file is a miss.
            }
            synchronized (S3ReadCache.this) {
                if (entry.pins == 1 && pending < maxFiles) {
                    try {
                        Files.deleteIfExists(entry.path);
                        bytes -= entry.size;
                        files--;
                        pending++;
                        entry.size = 0;
                        entry.ready = false;
                        entry.invalid = false;
                        entry.verified = null;
                        return null;
                    } catch (IOException busy) { /* Keep active readers pinned until release. */ }
                }
                entry.invalid = true;
            }
            return null;
        }

        private boolean matches(String sha) throws IOException {
            // Validate persisted files on first use and recheck files replaced or touched out of band.
            var actual = Files.readAttributes(entry.path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!actual.isRegularFile() || actual.size() != entry.size) return false;
            var known = entry.verified;
            if (known == null || !actual.lastModifiedTime().equals(known.lastModifiedTime())
                    || !Objects.equals(actual.fileKey(), known.fileKey())) {
                var digest = sha256();
                try (var input = Files.newInputStream(entry.path, LinkOption.NOFOLLOW_LINKS)) {
                    var sink = new DigestOutputStream(OutputStream.nullOutputStream(), digest);
                    input.transferTo(DownloadStepProgress.measureBytes(sink, "storage-s3", "queue.cache.verify-local", null, entry.size));
                } finally {
                    DownloadStepProgress.clear();
                }
                if (!sha.equalsIgnoreCase(HexFormat.of().formatHex(digest.digest()))) return false;
                entry.verified = actual;
            }
            return true;
        }

        void abandon() throws IOException {
            if (!entry.ready) close();
        }

        /** Stream to the first reader immediately; publish only after every expected byte matches the recorded SHA. */
        InputStream capture(InputStream source, long length, String sha) throws IOException {
            synchronized (S3ReadCache.this) {
                if (entry.ready || length <= 0 || length > capacity) {
                    abandon();
                    return source;
                }
                try {
                    if (!makeRoom(length, 1)) { abandon(); return source; }
                    partial = Files.createTempFile(root, "fill-", ".part");
                    output = Files.newOutputStream(partial);
                    bytes += length;
                    files++;
                    entry.size = length;
                } catch (IOException unavailable) { abandon(); return source; }
            }
            return new FilterInputStream(source) {
                private final MessageDigest digest = sha256();
                private long copied;
                @Override public int read(byte[] buffer, int offset, int size) throws IOException {
                    int n = super.read(buffer, offset, size);
                    if (n > 0 && output != null) {
                        try {
                            output.write(buffer, offset, n);
                            digest.update(buffer, offset, n);
                            copied += n;
                            if (copied == length) {
                                closeOutput();
                                if (sha.equalsIgnoreCase(HexFormat.of().formatHex(digest.digest()))) publish();
                                else abandon();
                            }
                        } catch (IOException unavailable) { abandon(); }
                    }
                    return n;
                }
                @Override public int read() throws IOException {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) == -1 ? -1 : Byte.toUnsignedInt(one[0]);
                }
            };
        }

        private void publish() throws IOException {
            synchronized (S3ReadCache.this) {
                Files.move(partial, entry.path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                partial = null;
                entry.verified = Files.readAttributes(entry.path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                entry.published = entry.verified.lastModifiedTime().toMillis();
                entry.ready = true;
                pending--;
                S3ReadCache.this.notifyAll();
            }
        }

        private void closeOutput() throws IOException {
            var stream = output;
            output = null;
            if (stream != null) stream.close();
        }

        private void discardOutput() {
            try { closeOutput(); } catch (IOException ignored) { /* An incomplete copy is never admitted. */ }
        }

        @Override public void close() throws IOException {
            synchronized (S3ReadCache.this) {
                if (released) return;
                released = true;
                discardOutput();
                if (partial != null) {
                    try { Files.deleteIfExists(partial); } catch (IOException ignored) { /* Removed on next startup. */ }
                }
                if (--entry.pins == 0 && (!entry.ready || entry.invalid)) {
                    if (entry.invalid) {
                        try { Files.deleteIfExists(entry.path); } catch (IOException ignored) { /* Recheck on next access. */ }
                    }
                    entries.remove(name, entry);
                    if (!entry.ready) pending--;
                    if (entry.ready || entry.size > 0) files--;
                    bytes -= entry.size;
                }
                active--;
                S3ReadCache.this.notifyAll();
                if (closed && active == 0 && ownership != null) ownership.close();
            }
        }
    }

    @Override public synchronized void close() throws IOException {
        closed = true;
        notifyAll();
        if (active == 0 && ownership != null) ownership.close();
    }
}
