package top.sywyar.pixivdownload.ffmpeg;

import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import top.sywyar.pixivdownload.core.ffmpeg.FfmpegRunner;
import top.sywyar.pixivdownload.core.ffmpeg.ResolvedFfmpegCommand;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

@org.junit.jupiter.api.Tag("process")
class FfmpegRunnerAdapterTest {
    @Test
    @DisplayName("媒体进程启动失败保留工具路径和可判定的依赖故障")
    void missingExecutableIsSharedFailure() {
        var runner = new FfmpegRunnerAdapter(() -> new ResolvedFfmpegCommand(
                "missing-ffmpeg-" + java.util.UUID.randomUUID(), ResolvedFfmpegCommand.Source.FALLBACK),
                new FfmpegProcessGateAdapter(new FfmpegProperties()));
        var failure = assertThrows(FfmpegRunner.UnavailableException.class,
                () -> runner.run(FfmpegRunner.Tool.FFMPEG, List.of("-version"), null, null, 0,
                        Duration.ofSeconds(10), () -> false));
        assertTrue(failure.getMessage().contains("missing-ffmpeg-"));
        assertInstanceOf(java.io.IOException.class, failure.getCause());
    }

    @TempDir Path directory;

    @Test
    @DisplayName("真实 FFmpeg 将 JPG 转为可解码 PNG 并由 ffprobe 核验尺寸")
    void encodesAndProbesRealImage() throws Exception {
        var runner = runner(ffmpeg());
        Path source = directory.resolve("original.jpg");
        Path output = directory.resolve("converted.png");
        ImageIO.write(new BufferedImage(17, 13, BufferedImage.TYPE_INT_RGB), "jpg", source.toFile());
        runner.run(FfmpegRunner.Tool.FFMPEG, List.of("-y", "-nostdin", "-v", "error", "-i", source.toString(), output.toString()),
                null, output, 1_000_000, Duration.ofSeconds(30), () -> false);
        assertEquals(17, ImageIO.read(output.toFile()).getWidth());
        assertArrayEquals(new byte[]{(byte) 137, 80, 78, 71}, java.util.Arrays.copyOf(Files.readAllBytes(output), 4));
        String probe = runner.run(FfmpegRunner.Tool.FFPROBE,
                List.of("-v", "error", "-show_entries", "stream=width,height", "-of", "csv=p=0", output.toString()),
                null, null, 0, Duration.ofSeconds(30), () -> false);
        assertEquals("17,13", probe.trim());
    }

    @Test
    @DisplayName("取消真实媒体进程后释放额度供下一个任务使用")
    void cancellationReturnsBudgetAfterExit() throws Exception {
        var executable = ffmpeg().toRealPath();
        var runner = runner(executable);
        AtomicBoolean cancelled = new AtomicBoolean();
        var running = new CompletableFuture<List<ProcessHandle>>();
        var owner = ProcessHandle.current();
        var existing = owner.children().toList();
        var worker = Executors.newSingleThreadExecutor();
        try {
            var result = worker.submit(() -> runner.run(FfmpegRunner.Tool.FFMPEG,
                    List.of("-nostdin", "-v", "error", "-re", "-f", "lavfi", "-i", "color=size=16x16:rate=1", "-f", "null", "-"),
                    null, null, 0, Duration.ofSeconds(30), cancelled::get, phase -> {
                        if (phase == FfmpegRunner.Phase.RUNNING) {
                            running.complete(owner.children().filter(child -> !existing.contains(child))
                                    .filter(child -> child.parent().filter(owner::equals).isPresent())
                                    .filter(child -> child.info().command().map(Path::of).filter(executable::equals).isPresent())
                                    .toList());
                        }
                    }));
            var candidates = running.get(10, TimeUnit.SECONDS);
            assertEquals(1, candidates.size(), "Expected exactly one new FFmpeg child process");
            var process = candidates.getFirst();
            assertTrue(process.isAlive());
            cancelled.set(true);
            var failure = assertThrows(java.util.concurrent.ExecutionException.class, () -> result.get(10, TimeUnit.SECONDS));
            assertInstanceOf(CancellationException.class, failure.getCause());
            assertFalse(process.isAlive());
            var next = worker.submit(() -> runner.run(FfmpegRunner.Tool.FFMPEG, List.of("-version"),
                    null, null, 0, Duration.ofSeconds(10), () -> false));
            assertTrue(next.get(10, TimeUnit.SECONDS).startsWith("ffmpeg version"));
        } finally {
            worker.shutdownNow();
            assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    @DisplayName("运行通知失败时关闭媒体管道，原始进程退出前保留额度")
    void callbackFailureClosesPipesAndWaitsForExit() throws Exception {
        var alive = new AtomicBoolean(true);
        var released = new CompletableFuture<Boolean>();
        var runner = new FfmpegRunnerAdapter(() -> new ResolvedFfmpegCommand(
                "fixture", ResolvedFfmpegCommand.Source.CUSTOM), cancel -> () -> released.complete(alive.get()));
        var child = mock(Process.class);
        var handle = mock(ProcessHandle.class);
        when(child.toHandle()).thenReturn(handle);
        // Windows 强制终止时，PID 的退出通知可能早于原生句柄就绪。
        when(handle.onExit()).thenReturn(CompletableFuture.completedFuture(handle));
        when(child.onExit()).thenReturn(CompletableFuture.completedFuture(child));
        when(child.isAlive()).thenAnswer(call -> alive.get());
        when(child.waitFor()).thenAnswer(call -> {
            alive.set(false);
            return 1;
        });

        var failure = new IllegalStateException("notification failed");
        var empty = Files.createFile(directory.resolve("empty")).toFile();
        try (var stdin = new FileOutputStream(directory.resolve("stdin").toFile());
             var stdout = new FileInputStream(empty);
             var stderr = new FileInputStream(empty);
             var ignored = mockConstruction(ProcessBuilder.class, withSettings().defaultAnswer(RETURNS_SELF),
                     (builder, context) -> when(builder.start()).thenReturn(child))) {
            when(child.getOutputStream()).thenReturn(stdin);
            when(child.getInputStream()).thenReturn(stdout);
            when(child.getErrorStream()).thenReturn(stderr);
            assertSame(failure, assertThrows(IllegalStateException.class, () -> runner.run(
                    FfmpegRunner.Tool.FFMPEG, List.of(), null, null, 0, Duration.ofSeconds(10), () -> false, phase -> {
                        if (phase == FfmpegRunner.Phase.RUNNING) throw failure;
                    }, line -> {})));
            assertAll(() -> assertEquals(false, released.getNow(null)),
                    () -> assertFalse(stdin.getFD().valid()),
                    () -> assertFalse(stdout.getFD().valid()),
                    () -> assertFalse(stderr.getFD().valid()));
        }
    }

    @Test
    @DisplayName("真实进程只在取得额度后报告运行，排队取消不启动进程")
    void reportsWaitingUntilBudgetIsGranted() throws Exception {
        var installation = FfmpegLocator.locate();
        assumeTrue(installation.isPresent(), "FFmpeg required");
        var properties = new FfmpegProperties();
        properties.setMaxConcurrent(1);
        var gate = new FfmpegProcessGateAdapter(properties);
        var runner = new FfmpegRunnerAdapter(() -> new ResolvedFfmpegCommand(
                installation.orElseThrow().ffmpegPath().toString(), ResolvedFfmpegCommand.Source.SYSTEM), gate);
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (boolean cancel : List.of(false, true)) {
                var held = gate.acquire(() -> false);
                var waiting = new java.util.concurrent.CountDownLatch(1);
                var phases = new java.util.concurrent.CopyOnWriteArrayList<FfmpegRunner.Phase>();
                var cancelled = new AtomicBoolean();
                var result = worker.submit(() -> runner.run(FfmpegRunner.Tool.FFMPEG, List.of("-version"),
                        null, null, 0, Duration.ofSeconds(10), cancelled::get, phase -> {
                            phases.add(phase);
                            if (phase == FfmpegRunner.Phase.WAITING) waiting.countDown();
                        }));
                try {
                    assertTrue(waiting.await(5, TimeUnit.SECONDS));
                    assertEquals(List.of(FfmpegRunner.Phase.WAITING), phases);
                    assertFalse(result.isDone());
                    if (cancel) {
                        cancelled.set(true);
                        var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                                () -> result.get(5, TimeUnit.SECONDS));
                        assertInstanceOf(CancellationException.class, failure.getCause());
                        assertEquals(List.of(FfmpegRunner.Phase.WAITING), phases);
                    } else {
                        held.close();
                        assertTrue(result.get(10, TimeUnit.SECONDS).startsWith("ffmpeg version"));
                        assertEquals(List.of(FfmpegRunner.Phase.WAITING, FfmpegRunner.Phase.RUNNING), phases);
                    }
                } finally { held.close(); }
            }
        } finally { worker.shutdownNow(); }
    }

    @Test
    @DisplayName("探测调用实际执行安装记录里的独立 ffprobe")
    void executesIndependentProbePath() throws Exception {
        var installation = new FfmpegInstallation(directory.resolve("missing/ffmpeg"), javaCommand(),
                directory, FfmpegInstallation.Source.CUSTOM);
        var resolver = new FfmpegCommandResolverAdapter(() -> java.util.Optional.of(installation), () -> "unused");
        var runner = new FfmpegRunnerAdapter(resolver, new FfmpegProcessGateAdapter(new FfmpegProperties()));
        assertTrue(runner.run(FfmpegRunner.Tool.FFPROBE, List.of("-version"), directory, null, 0,
                Duration.ofSeconds(10), () -> false).contains("version"));
    }

    @Test
    @DisplayName("进度逐行只交付一次，标准错误保留有界尾部，失败带出诊断")
    void boundedProgressAndDiagnostics() throws Exception {
        var runner = runner(javaCommand());
        var lines = new java.util.ArrayList<String>();
        Thread caller = Thread.currentThread();
        String diagnostic = runner.run(FfmpegRunner.Tool.FFMPEG, OutputFixture.arguments("progress"),
                directory, null, 0, Duration.ofSeconds(10), () -> false, null, line -> {
                    assertSame(caller, Thread.currentThread());
                    lines.add(line);
                });
        assertEquals(2001, lines.size());
        assertEquals("out_time_ms=0", lines.get(0));
        assertEquals("progress=end", lines.get(lines.size() - 1));
        assertTrue(diagnostic.endsWith("diagnostic-tail"));
        assertEquals(65_536, diagnostic.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        var failure = assertThrows(java.io.IOException.class, () -> runner.run(FfmpegRunner.Tool.FFMPEG,
                OutputFixture.arguments("failure"), directory, null, 0, Duration.ofSeconds(10), () -> false, null, line -> {}));
        assertTrue(failure.getMessage().contains("encoder-failure"));
        assertThrows(java.io.IOException.class, () -> runner.run(FfmpegRunner.Tool.FFMPEG,
                OutputFixture.arguments("long-line"), directory, null, 0, Duration.ofSeconds(10), () -> false, null, line -> {}));
    }

    @Test
    @DisplayName("媒体超时回收父子进程并归还共享额度")
    void timeoutTerminatesProcessTree() throws Exception {
        var runner = runner(javaCommand());
        Path pid = directory.resolve("child.pid");
        var timeout = Duration.ofSeconds(3);
        var begin = System.nanoTime();
        var failure = assertThrows(java.io.IOException.class, () -> runner.run(FfmpegRunner.Tool.FFMPEG,
                OutputFixture.arguments(pid.toString()), directory, null, 0, timeout, () -> false));
        assertTrue(Files.isRegularFile(pid), failure::getMessage);
        assertTrue(System.nanoTime() - begin >= timeout.toNanos(), "Process failed before timeout");
        var identity = Files.readString(pid).split(" ");
        var started = Instant.parse(identity[1]);
        ProcessHandle.of(Long.parseLong(identity[0])).ifPresent(child ->
                assertNotEquals(started, child.info().startInstant().orElseThrow()));
        assertTrue(runner.run(FfmpegRunner.Tool.FFMPEG, OutputFixture.arguments("alive"),
                directory, null, 0, Duration.ofSeconds(5), () -> false).endsWith("alive"));
    }

    private static Path javaCommand() {
        return Path.of(System.getProperty("java.home"), "bin", FfmpegLocator.isWindows() ? "java.exe" : "java");
    }

    public static final class OutputFixture {
        // 子进程只需要测试类与 JDK，完整应用的类路径会消耗真实的超时预算。
        private static List<String> arguments(String mode) throws java.net.URISyntaxException {
            var classes = Path.of(OutputFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return List.of("-cp", classes.toString(), OutputFixture.class.getName(), mode);
        }

        public static void main(String[] args) throws Exception {
            switch (args[0]) {
                case "progress" -> {
                    for (int i = 0; i < 2000; i++) System.out.println("out_time_ms=" + i);
                    System.out.print("progress=end");
                    System.err.print("x".repeat(100_000) + "diagnostic-tail");
                }
                case "failure" -> { System.err.print("encoder-failure"); System.exit(7); }
                case "long-line" -> { System.out.print("x".repeat(4097)); System.out.flush(); Thread.sleep(10_000); }
                case "alive" -> System.out.print("alive");
                case "child" -> Thread.sleep(60_000);
                default -> {
                    var command = new java.util.ArrayList<String>();
                    command.add(ProcessHandle.current().info().command().orElseThrow());
                    command.addAll(arguments("child"));
                    Process child = new ProcessBuilder(command).start();
                    Files.writeString(Path.of(args[0]), child.pid() + " " + child.info().startInstant().orElseThrow());
                    Thread.sleep(60_000);
                }
            }
        }
    }

    private static Path ffmpeg() {
        var installation = FfmpegLocator.locate();
        assumeTrue(installation.isPresent() && installation.get().ffprobePath() != null, "FFmpeg and ffprobe required");
        return installation.orElseThrow().ffmpegPath();
    }

    private static FfmpegRunnerAdapter runner(Path executable) {
        var properties = new FfmpegProperties();
        properties.setMaxConcurrent(1);
        return new FfmpegRunnerAdapter(() -> new ResolvedFfmpegCommand(executable.toString(),
                ResolvedFfmpegCommand.Source.SYSTEM), new FfmpegProcessGateAdapter(properties));
    }

    @Test
    @DisplayName("原生解码器不支持的视频通过 FFmpeg 生成缓存且不改动源文件")
    void videoFallbackProducesThumbnailAndRemovesTemporaryFile() throws Exception {
        var runner = runner(ffmpeg());
        Path video = directory.resolve("animation.mp4");
        runner.run(FfmpegRunner.Tool.FFMPEG, List.of("-y", "-v", "error", "-f", "lavfi", "-i",
                        "testsrc=size=16x16:rate=1", "-t", "1", "-c:v", "mpeg4", "-pix_fmt", "yuv420p", video.toString()),
                null, video, 1_000_000, Duration.ofSeconds(30), () -> false);
        byte[] original = Files.readAllBytes(video);
        try (var paths = org.mockito.Mockito.mockStatic(top.sywyar.pixivdownload.config.RuntimeFiles.class)) {
            paths.when(top.sywyar.pixivdownload.config.RuntimeFiles::galleryThumbnailDirectory).thenReturn(directory.resolve("cache"));
            var decoder = new top.sywyar.pixivdownload.core.asset.artwork.ArtworkMediaDecoder(runner, JsonMapper.builderWithJackson2Defaults().build());
            assertEquals(8, decoder.read(video, 8).getWidth());
            assertArrayEquals(original, Files.readAllBytes(video));
            try (var files = Files.list(directory.resolve("cache"))) { assertEquals(0, files.count()); }
        }
    }

    @Test
    @DisplayName("没有伴随缩略图的静态 WebP 可生成预览并计算哈希")
    void staticWebpFallbackPreservesSource() throws Exception {
        var runner = runner(ffmpeg());
        Path png = directory.resolve("source.png");
        Path webp = directory.resolve("source.webp");
        ImageIO.write(new BufferedImage(17, 13, BufferedImage.TYPE_INT_ARGB), "png", png.toFile());
        runner.run(FfmpegRunner.Tool.FFMPEG, List.of("-y", "-v", "error", "-i", png.toString(), "-c:v", "libwebp", webp.toString()),
                null, webp, 1_000_000, Duration.ofSeconds(30), () -> false);
        byte[] original = Files.readAllBytes(webp);
        try (var paths = org.mockito.Mockito.mockStatic(top.sywyar.pixivdownload.config.RuntimeFiles.class)) {
            paths.when(top.sywyar.pixivdownload.config.RuntimeFiles::galleryThumbnailDirectory).thenReturn(directory.resolve("cache"));
            var decoder = new top.sywyar.pixivdownload.core.asset.artwork.ArtworkMediaDecoder(runner, JsonMapper.builderWithJackson2Defaults().build());
            BufferedImage thumbnail = decoder.read(webp, 8);
            assertEquals(8, thumbnail.getWidth());
            assertTrue(top.sywyar.pixivdownload.core.hash.ImageHasher.dHash(decoder.read(webp, 0)).isPresent());
            assertArrayEquals(original, Files.readAllBytes(webp));
            if (Files.isDirectory(directory.resolve("cache"))) {
                try (var files = Files.list(directory.resolve("cache"))) { assertEquals(0, files.count()); }
            }
        }
    }
}
