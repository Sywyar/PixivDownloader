package top.sywyar.pixivdownload.ai.multimodal;

import top.sywyar.pixivdownload.multimodal.api.MultimodalInference.Status;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;

/** 图片上传句柄；按声明长度预留暂存空间，闲置句柄在后续访问时回收。 */
final class MediaUploads {

    static final int MAX_HANDLES = 64;
    static final long MAX_HELD_BYTES = 48L * 1024 * 1024;
    static final long IDLE_NANOS = Duration.ofMinutes(5).toNanos();

    /** 上传完成的图片；内容不再修改，推理期间关闭句柄不影响已取得的引用。 */
    record Image(String mediaType, byte[] bytes) {
    }

    private static final class Upload {
        private final String mediaType;
        private final byte[] bytes;
        private int filled;
        private long lastAccess;

        private Upload(String mediaType, int length, long now) {
            this.mediaType = mediaType;
            this.bytes = new byte[length];
            this.lastAccess = now;
        }
    }

    private final Map<UUID, Upload> uploads = new HashMap<>();
    private final LongSupplier clock;
    private long heldBytes;
    private boolean closed;

    MediaUploads(LongSupplier clock) {
        this.clock = clock;
    }

    /** 容量不足或已停止时返回空值。 */
    synchronized Optional<UUID> open(String mediaType, int length) {
        long now = clock.getAsLong();
        uploads.entrySet().removeIf(entry -> {
            boolean expired = now - entry.getValue().lastAccess >= IDLE_NANOS;
            if (expired) heldBytes -= entry.getValue().bytes.length;
            return expired;
        });
        if (closed || uploads.size() >= MAX_HANDLES || heldBytes + length > MAX_HELD_BYTES) {
            return Optional.empty();
        }
        UUID id = UUID.randomUUID();
        uploads.put(id, new Upload(mediaType, length, now));
        heldBytes += length;
        return Optional.of(id);
    }

    synchronized Status append(UUID id, int offset, byte[] chunk) {
        Upload upload = touch(id);
        if (upload == null) {
            return Status.MEDIA_UNAVAILABLE;
        }
        if (offset != upload.filled || chunk.length > upload.bytes.length - upload.filled) {
            return Status.INVALID_REQUEST;
        }
        System.arraycopy(chunk, 0, upload.bytes, upload.filled, chunk.length);
        upload.filled += chunk.length;
        if (upload.filled == upload.bytes.length && !matches(upload.mediaType, upload.bytes)) {
            close(id);
            return Status.INVALID_REQUEST;
        }
        return Status.OK;
    }

    /** 未上传完整、已过期或不存在时返回空值。 */
    synchronized Optional<Image> complete(UUID id) {
        Upload upload = touch(id);
        return upload == null || upload.filled != upload.bytes.length
                ? Optional.empty() : Optional.of(new Image(upload.mediaType, upload.bytes));
    }

    synchronized void close(UUID id) {
        Upload removed = uploads.remove(id);
        if (removed != null) {
            heldBytes -= removed.bytes.length;
        }
    }

    synchronized void shutdown() {
        closed = true;
        uploads.clear();
        heldBytes = 0;
    }

    private Upload touch(UUID id) {
        Upload upload = uploads.get(id);
        if (upload == null) {
            return null;
        }
        long now = clock.getAsLong();
        if (now - upload.lastAccess >= IDLE_NANOS) {
            close(id);
            return null;
        }
        upload.lastAccess = now;
        return upload;
    }

    /** 声明类型必须与文件签名一致，避免把其它文件冒充图片发往模型服务。 */
    private static boolean matches(String mediaType, byte[] bytes) {
        return switch (mediaType) {
            case "image/jpeg" -> startsWith(bytes, 0, 0xFF, 0xD8, 0xFF);
            case "image/png" -> startsWith(bytes, 0, 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A);
            case "image/webp" -> startsWith(bytes, 0, 'R', 'I', 'F', 'F') && startsWith(bytes, 8, 'W', 'E', 'B', 'P');
            default -> false;
        };
    }

    private static boolean startsWith(byte[] bytes, int offset, int... signature) {
        if (bytes.length < offset + signature.length) {
            return false;
        }
        for (int i = 0; i < signature.length; i++) {
            if ((bytes[offset + i] & 0xFF) != signature[i]) {
                return false;
            }
        }
        return true;
    }
}
