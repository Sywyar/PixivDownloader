package top.sywyar.pixivdownload.pixivbatchdownloaderimport.history;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

@DisplayName("历史记录解析和有界暂存")
class HistoryRecordsTest {
    @TempDir Path temporary;
    private Path json(String value) throws Exception {
        return Files.writeString(temporary.resolve("history.json"), value, StandardCharsets.UTF_8);
    }
    private List<HistoryRecords.Work> read(String value) throws Exception {
        try (var parsed = HistoryRecords.read(json(value), temporary, temporary.resolve("cache"))) {
            var result = new ArrayList<HistoryRecords.Work>();
            parsed.forEach(result::add);
            return result;
        }
    }
    @Test @DisplayName("无序多页合并，完全重复去重，小说和插画身份分开")
    void groupsUnorderedRecords() throws Exception {
        Files.writeString(temporary.resolve("a.png"), "a");
        Files.writeString(temporary.resolve("b.png"), "b");
        Files.writeString(temporary.resolve("novel.txt"), "正文");
        var works = read("""
            [{"id":"42_p1","n":"b.png","d":"2020/01/02"},
             {"id":"42","n":"novel.txt"},{"id":"42_p0","n":"a.png"},{"id":"42_p1","n":"b.png"}]
            """);
        assertEquals(2, works.size());
        var art = works.stream().filter(w -> !w.bare).findFirst().orElseThrow();
        assertEquals(List.of(Path.of("a.png"), Path.of("b.png")), List.copyOf(art.files.values()));
        assertFalse(art.conflict || art.missing);
        try (var cache = Files.list(temporary.resolve("cache"))) { assertEquals(0, cache.count()); }
    }
    @Test @DisplayName("缺页、空文件名、缺文件、重复页冲突及目录越界不能成为候选")
    void rejectsIncompleteAndUnsafeFiles() throws Exception {
        Files.writeString(temporary.resolve("a"), "a");
        Files.writeString(temporary.resolve("b"), "b");
        Files.createFile(temporary.resolve("empty"));
        var works = read("""
            [{"id":"1_p1","n":"a"},{"id":"2_p0","n":""},{"id":"3_p0","n":"absent"},
             {"id":"4_p0","n":"a"},{"id":"4_p0","n":"b"},{"id":"5_p0","n":"../outside"},
             {"id":"6_p0","n":"a"},{"id":"6_p1","n":"a"},{"id":"7_p0","n":"empty"}]
            """);
        assertEquals(7, works.size());
        assertTrue(works.stream().filter(w -> w.key.id() == 7).findFirst().orElseThrow().missing);
        assertTrue(works.stream().allMatch(w -> w.missing || w.conflict));
        assertEquals(3, works.stream().filter(w -> w.conflict).count());
    }
    @Test @DisplayName("结构、重复键、尾随数据和过长字段失败后清理全部暂存")
    void invalidJsonLeavesNoPlan() throws Exception {
        for (String input : List.of("null", "{}", "[{}", "[] []",
                "[{\"id\":\"1_p0\",\"id\":\"2_p0\",\"n\":\"a\"}]",
                "[{\"id\":\"1_p0\",\"n\":\"a\",\"extra\":[]}]",
                "[{\"id\":\"1_p0\",\"n\":\"" + "x".repeat(5000) + "\"}]")) {
            assertThrows(java.io.IOException.class, () -> read(input));
            try (var cache = Files.list(temporary.resolve("cache"))) { assertEquals(0, cache.count()); }
        }
    }
    @Test @DisplayName("导出超过字节上限时不创建暂存；预览中断时清理暂存")
    void byteBudgetAndCancellation() throws Exception {
        Path file = json("[]");
        try (var large = new java.io.RandomAccessFile(file.toFile(), "rw")) { large.setLength(HistoryRecords.MAX_BYTES + 1); }
        assertThrows(HistoryRecords.Invalid.class, () -> HistoryRecords.read(file, temporary, temporary.resolve("cache")));
        assertFalse(Files.exists(temporary.resolve("cache")));
        json("[{\"id\":\"1_p0\",\"n\":\"a\"}]");
        Thread.currentThread().interrupt();
        try { assertThrows(java.io.InterruptedIOException.class, () -> HistoryRecords.read(file, temporary, temporary.resolve("cache"))); }
        finally { Thread.interrupted(); }
        try (var cache = Files.list(temporary.resolve("cache"))) { assertEquals(0, cache.count()); }
    }
    @Test @DisplayName("分桶候选回读保持完整页序，预览不修改源文件")
    void candidateRoundTrip() throws Exception {
        Path source = Files.writeString(temporary.resolve("source.png"), "image");
        byte[] before = Files.readAllBytes(source);
        try (var parsed = HistoryRecords.read(json("[{\"id\":\"7_p0\",\"n\":\"source.png\"}]"), temporary, temporary.resolve("cache"))) {
            try (var output = parsed.candidateOutput()) { parsed.forEach(work -> parsed.writeCandidate(output, work)); }
            try (var input = HistoryRecords.input(parsed.candidates())) {
                var work = parsed.readCandidate(input);
                assertEquals(7, work.key.id());
                assertEquals(Path.of("source.png"), work.files.get(0));
                assertNull(parsed.readCandidate(input));
            }
        }
        assertArrayEquals(before, Files.readAllBytes(source));
    }

    @Test @DisplayName("清理仅删除分桶和候选文件，保留未知文件与占用分桶名的目录")
    void cleanupPreservesUnexpectedEntries() throws Exception {
        var parsed = HistoryRecords.read(json("[]"), temporary, temporary.resolve("cache"));
        Path directory = parsed.candidates().getParent();
        Path unknown = Files.writeString(directory.resolve("148.tmp"), "unowned");
        Path numbered = Files.writeString(directory.resolve("148"), "bucket");
        try (var output = parsed.candidateOutput()) { output.writeByte(1); }

        assertThrows(DirectoryNotEmptyException.class, parsed::close);
        assertFalse(Files.exists(numbered));
        assertFalse(Files.exists(parsed.candidates()));
        assertEquals("unowned", Files.readString(unknown));
        Files.delete(unknown);

        Path nonFile = Files.createDirectory(numbered);
        assertThrows(java.io.IOException.class, parsed::close);
        assertTrue(Files.isDirectory(nonFile, LinkOption.NOFOLLOW_LINKS));
        Files.delete(nonFile);
        parsed.close();
        parsed.close();
        assertFalse(Files.exists(directory));
    }

    @Test @DisplayName("同目录分片联合检查，跨文件页面可组成完整作品")
    void combinesShards() throws Exception {
        Files.writeString(temporary.resolve("a.png"), "a");
        Files.writeString(temporary.resolve("b.png"), "b");
        Path shards = Files.createDirectory(temporary.resolve("shards"));
        Files.writeString(shards.resolve("a.json"), "[{\"id\":\"42_p0\",\"n\":\"a.png\"}]");
        Files.writeString(shards.resolve("b.json"), "[{\"id\":\"42_p1\",\"n\":\"b.png\"}]");
        try (var parsed = HistoryRecords.read(shards, temporary, temporary.resolve("cache"))) {
            assertEquals(2, parsed.records());
            var works = new ArrayList<HistoryRecords.Work>();
            parsed.forEach(works::add);
            assertEquals(1, works.size());
            assertFalse(works.get(0).missing || works.get(0).conflict);
        }
    }

    @Test @DisplayName("丢失、截断或追加暂存记录时不能把受损分桶交给预览")
    void rejectsIncompleteBuckets() throws Exception {
        Path file = json("[{\"id\":\"1_p0\",\"n\":\"a\"}]");
        Path cache = temporary.resolve("cache");
        for (String damage : List.of("missing", "truncated", "extra")) {
            try (var parsed = HistoryRecords.read(file, temporary, cache)) {
                Path bucket;
                try (var files = Files.list(parsed.candidates().getParent())) {
                    bucket = files.findFirst().orElseThrow();
                }
                switch (damage) {
                    case "missing" -> Files.delete(bucket);
                    case "truncated" -> Files.write(bucket, new byte[0]);
                    case "extra" -> Files.write(bucket, Files.readAllBytes(bucket), StandardOpenOption.APPEND);
                }
                assertThrows(java.io.IOException.class, () -> parsed.forEach(work -> fail(damage)), damage);
            }
            try (var files = Files.list(cache)) { assertEquals(0, files.count()); }
        }
    }

    @Test @DisplayName("分桶达到真实权重上限后，新增空路径作品仍须占用预算")
    void missingWorkConsumesBucketBudget() throws Exception {
        // 先以相同 ID 创建单桶，再构造集中在此桶中的不同作品，不依赖随机散列值。
        Path file = json("[" + String.join(",", Collections.nCopies(8193, "{\"id\":\"1_p0\",\"n\":\"a\"}")) + "]");
        try (var parsed = HistoryRecords.read(file, temporary, temporary.resolve("cache"))) {
            Path bucket;
            try (var files = Files.list(parsed.candidates().getParent())) {
                bucket = files.findFirst().orElseThrow();
            }
            try (var out = new java.io.DataOutputStream(new java.io.BufferedOutputStream(Files.newOutputStream(bucket)))) {
                // 8192 页各 8192 权重，首页缩短 576 字符，抵消 9 个作品的 1152 权重。
                String name = "x".repeat(4032);
                for (int i = 0; i <= 8192; i++) {
                    out.writeByte(0);
                    out.writeLong(i == 8192 ? 10 : 1 + i / 1000);
                    out.writeBoolean(false);
                    out.writeShort(i % 1000);
                    out.writeUTF(i == 8192 ? "" : i == 0 ? name.substring(576) : name);
                }
            }
            var error = assertThrows(HistoryRecords.Invalid.class, () -> parsed.forEach(work -> fail()));
            assertEquals("limit", error.code);
        }
    }

    @Test @DisplayName("读取上游桌面分片规模的真实文件，全部记录计数且暂存释放")
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "history.scale", matches = "true")
    void upstreamSizedFile() throws Exception {
        Path file = temporary.resolve("large.json");
        long started = System.nanoTime();
        String directory = "a".repeat(240);
        int count = 0;
        long bytes = 1;
        try (var writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            writer.write("[");
            while (bytes < 300L * 1024 * 1024) {
                String row = (count == 0 ? "" : ",") + "{\"id\":\"" + (10_000_000 + count)
                        + "_p0\",\"n\":\"missing/" + directory + "/" + count + ".png\",\"d\":\"2026/01/01\"}";
                writer.write(row); bytes += row.length(); count++;
            }
            writer.write("]");
        }
        long written = System.nanoTime();
        assertEquals(bytes + 1, Files.size(file));
        assertTrue(Files.size(file) >= 300L * 1024 * 1024);
        int expected = count;
        var seen = new BitSet(expected);
        long partitioned, checked;
        try (var parsed = HistoryRecords.read(file, temporary, temporary.resolve("cache"))) {
            partitioned = System.nanoTime();
            assertEquals(expected, parsed.records());
            parsed.forEach(work -> {
                int index = Math.toIntExact(work.key.id() - 10_000_000);
                assertTrue(index >= 0 && index < expected && !seen.get(index));
                seen.set(index);
                assertTrue(work.missing && !work.conflict);
                assertEquals(Path.of("missing", directory, index + ".png"), work.files.get(0));
            });
            checked = System.nanoTime();
        }
        long closed = System.nanoTime();
        assertEquals(expected, seen.cardinality());
        try (var cache = Files.list(temporary.resolve("cache"))) { assertEquals(0, cache.count()); }
        System.out.printf(java.util.Locale.ROOT, "history-scale bytes=%d records=%d seconds=%.2f "
                        + "write=%.3f partition=%.3f check=%.3f close=%.3f maxHeap=%d%n",
                Files.size(file), count, (closed - started) / 1e9, (written - started) / 1e9,
                (partitioned - written) / 1e9, (checked - partitioned) / 1e9, (closed - checked) / 1e9,
                Runtime.getRuntime().maxMemory());
    }

    @Test @DisplayName("逐条复核源目录，识别新增原件、目录置换和指向原件的链接")
    void rechecksSourceDirectory() throws Exception {
        Path source = Files.createDirectory(temporary.resolve("source"));
        Path original = Files.createDirectory(temporary.resolve("original"));
        Path image = Files.writeString(original.resolve("page.png"), "image", StandardCharsets.UTF_8);
        Path link = temporary.resolve("link");
        if (java.io.File.separatorChar == '\\') {
            var junction = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J", "link", "original")
                    .directory(temporary.toFile()).redirectErrorStream(true).start();
            try (var stdin = junction.getOutputStream(); var stdout = junction.getInputStream()) {
                String output = new String(stdout.readAllBytes(), StandardCharsets.UTF_8);
                assertEquals(0, junction.waitFor(), output);
            } finally {
                if (junction.isAlive()) junction.destroyForcibly();
            }
        } else {
            Files.createSymbolicLink(link, original);
        }
        String records = """
                [{"id":"1_p0","n":"page.png"},{"id":"2_p0","n":"page.png"},
                 {"id":"3_p0","n":"page.png"},{"id":"4_p0","n":"page.png"}]
                """;
        try (var parsed = HistoryRecords.read(json(records), source, temporary.resolve("cache"))) {
            int[] seen = {0};
            parsed.forEach(work -> {
                int step = seen[0]++;
                assertFalse(work.conflict);
                assertEquals(step != 1, work.missing, "visit " + step);
                if (step == 0) Files.copy(image, source.resolve("page.png"));
                if (step == 1) Files.move(source, temporary.resolve("old"));
                if (step == 2) Files.move(link, source);
            });
            assertEquals(4, seen[0]);
            assertTrue(Files.isSameFile(image, source.resolve("page.png")));
            assertFalse(WindowsPathProbe.definitelyMissing(source.resolve("absent.png")));
        } finally {
            if (!Files.deleteIfExists(link)) Files.delete(source);
        }
    }
}
