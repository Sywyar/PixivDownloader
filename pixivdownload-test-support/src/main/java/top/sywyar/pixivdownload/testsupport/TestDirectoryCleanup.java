package top.sywyar.pixivdownload.testsupport;

import java.io.IOException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributeView;
import java.nio.file.attribute.DosFileAttributes;

import static com.sun.nio.file.ExtendedOpenOption.NOSHARE_READ;
import static com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE;

/** 资源关闭后清理测试目录；Windows 延迟删除或临时条目消退时有限等待。 */
public final class TestDirectoryCleanup {
    private static final boolean WINDOWS = java.io.File.separatorChar == '\\';

    private TestDirectoryCleanup() {}

    public static void delete(Path root) throws IOException {
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (attrs.isOther() || Files.isSymbolicLink(dir)) {
                    throw new IOException("Refusing to traverse linked test directory: " + dir);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                deleteFile(file, WINDOWS && attrs.isRegularFile()
                        && attrs instanceof DosFileAttributes dos && dos.isReadOnly());
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                if (!(failure instanceof NoSuchFileException)) throw failure;
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) throw failure;
                deleteEmptyDirectory(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static void deleteEmptyDirectory(Path directory) throws IOException {
        for (int attempt = 0; ; attempt++) {
            try {
                Files.deleteIfExists(directory);
                return;
            } catch (DirectoryNotEmptyException failure) {
                if (!WINDOWS || attempt == 9) throw failure;
                // 不删除遍历结束后出现的条目；持续残留仍按上限失败。
                awaitDeletion();
            }
        }
    }

    static void deleteFile(Path file, boolean readOnly) throws IOException {
        try {
            if (readOnly) deleteReadOnlyFile(file);
            else Files.deleteIfExists(file);
        } catch (NoSuchFileException disappeared) {
            return;
        } catch (FileSystemException failure) {
            if (!WINDOWS || failure instanceof AccessDeniedException) throw failure;
            // 已进入删除中的文件可能暂时报占用；只等待它消失，不重试删除活跃文件。
            for (int attempt = 0; attempt < 9; attempt++) {
                awaitDeletion();
                try {
                    Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (NoSuchFileException disappeared) {
                    return;
                }
            }
            throw failure;
        }
    }

    private static void deleteReadOnlyFile(Path file) throws IOException {
        // 硬链接共享只读位。取得删除句柄后，在测试文件名失效前恢复原属性。
        var attributes = Files.getFileAttributeView(file, DosFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        attributes.setReadOnly(false);
        SeekableByteChannel handle;
        try {
            handle = Files.newByteChannel(file, StandardOpenOption.READ,
                    StandardOpenOption.DELETE_ON_CLOSE, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException failure) {
            try {
                attributes.setReadOnly(true);
            } catch (IOException restore) {
                failure.addSuppressed(restore);
            }
            throw failure;
        }
        try (handle) {
            attributes.setReadOnly(true);
        } catch (IOException failure) {
            throw new IOException("Cannot restore read-only test file or close its handle: " + file, failure);
        }
        if (!Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileSystemException(file.toString(), null, "Read-only test file still present after close");
        }
    }

    /** Windows can signal process exit before the inherited redirect handle has been released. */
    public static void awaitLogRelease(ProcessHandle process, Path log) throws IOException {
        if (process.isAlive()) throw new IllegalStateException("Log owner is still alive: " + process.pid());
        awaitReadable(log, StandardOpenOption.READ, NOSHARE_WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    /** After the last fixture owner closes, check that no reader or writer is still holding the file. */
    public static void awaitExclusiveAccess(Path file) throws IOException {
        awaitReadable(file, StandardOpenOption.READ, NOSHARE_READ, NOSHARE_WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    private static void awaitReadable(Path file, OpenOption... options) throws IOException {
        if (!WINDOWS) return;
        FileSystemException first = null;
        for (int attempt = 0; ; attempt++) {
            try (var ignored = Files.newByteChannel(file, options)) {
                return;
            } catch (FileSystemException failure) {
                if (failure.getClass() != FileSystemException.class) throw failure;
                if (first == null) first = failure;
                if (attempt == 9) throw first;
                awaitDeletion();
            }
        }
    }

    private static void awaitDeletion() throws IOException {
        try {
            Thread.sleep(25);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while deleting test directory", interrupted);
        }
    }
}
