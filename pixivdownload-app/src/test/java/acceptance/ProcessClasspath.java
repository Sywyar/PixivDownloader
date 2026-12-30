package acceptance;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Windows 下每个冷启动 JVM 会为每个类逐目录探测。只在本次完整回归的临时目录内冻结各模块输出。 */
public final class ProcessClasspath {
    private static String packed;

    private ProcessClasspath() {}

    public static synchronized String current() throws IOException {
        String work = System.getProperty("regression.process.tmp");
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        if (work == null) return cp;
        // 同一 Surefire fork 的编译输出固定，外层运行器在本轮进程退出后回收文件。
        if (packed == null) {
            packed = pack(cp, Path.of("").toAbsolutePath().getParent(),
                    Files.createTempDirectory(Path.of(work), "classpath-"));
        }
        return packed;
    }

    static String pack(String cp, Path reactor, Path work) throws IOException {
        String[] paths = cp.split(File.pathSeparator, -1);
        for (int i = 0; i < paths.length; i++) {
            Path root = Path.of(paths[i]);
            if (!root.startsWith(reactor) || root.getNameCount() != reactor.getNameCount() + 3
                    || !(root.endsWith("target/classes") || root.endsWith("target/test-classes"))) continue;
            // 目录中的清单不应因改成 JAR 而引入 Class-Path 或多版本解析。
            if (Files.exists(root.resolve("META-INF/MANIFEST.MF"))) continue;
            Path archive = work.resolve(i + ".jar");
            // 原顺序、重复资源和目录条目都参与类加载，不能合包或跳过空目录。
            try (var zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(archive)))) {
                zip.setLevel(Deflater.NO_COMPRESSION);
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                        return visitFile(dir, attrs);
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        if (attrs.isSymbolicLink() || attrs.isOther() || !attrs.isDirectory() && !attrs.isRegularFile()) {
                            throw new IOException("Invalid classpath file: " + file);
                        }
                        if (file.equals(root)) return FileVisitResult.CONTINUE;
                        String name = root.relativize(file).toString().replace(File.separatorChar, '/');
                        zip.putNextEntry(new ZipEntry(attrs.isDirectory() ? name + "/" : name));
                        if (attrs.isRegularFile()) {
                            try (var source = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                                source.transferTo(zip);
                            }
                        }
                        zip.closeEntry();
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
            paths[i] = archive.toString();
        }
        return String.join(File.pathSeparator, paths);
    }
}
