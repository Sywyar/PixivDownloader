package top.sywyar.pixivdownload.core.download;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import top.sywyar.pixivdownload.core.asset.StagedFileDeletion;
import top.sywyar.pixivdownload.core.asset.StagedFileDeletion.UnsafeDeletionPathException;
import top.sywyar.pixivdownload.core.database.DatabaseUnavailableException;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("StagedFileDeletion 原子删除（暂存 + 回滚）")
@org.junit.jupiter.api.Tag("process")
class StagedFileDeletionTest {
    @org.junit.jupiter.api.AfterEach
    void closeFileOperationTestDatabases() { top.sywyar.pixivdownload.core.asset.FileOperationTestSupport.close(); }


    @TempDir
    Path tempDir;

    private final top.sywyar.pixivdownload.core.asset.FileOperationJournal journal = top.sywyar.pixivdownload.core.asset.FileOperationTestSupport.journal();
    private final StagedFileDeletion deletion = new StagedFileDeletion(TestI18nBeans.appMessages(), journal);

    @BeforeEach
    void isolateStagingDirectory() {
        System.setProperty(RuntimeFiles.DATA_DIR_PROPERTY, tempDir.resolve("rt-data").toString());
    }

    @AfterEach
    void clearStagingDirectoryProperty() {
        System.clearProperty(RuntimeFiles.DATA_DIR_PROPERTY);
    }

    private long stagingResidueCount() throws IOException {
        Path stagingRoot = RuntimeFiles.deleteStagingDirectory();
        try (var children = Files.list(stagingRoot)) {
            return children.count();
        }
    }

    private List<Path> stagingSubdirectories() throws IOException {
        try (var children = Files.list(RuntimeFiles.deleteStagingDirectory())) {
            return children.filter(Files::isDirectory).toList();
        }
    }

    @Test
    void changedSinceFingerprintIsPreservedBeforeAnyPublication() throws Exception {
        Path target = Files.writeString(tempDir.resolve("p0.jpg"), "old");
        String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(target)));
        Path staged = Files.writeString(tempDir.resolve("new.jpg"), "new");
        Files.writeString(target, "own");
        var called = new AtomicBoolean();
        assertThrows(IOException.class, () -> deletion.changeFiles(java.util.Map.of(target, staged), List.of(),
                java.util.Set.of(), java.util.Map.of(target, digest), () -> called.set(true)));
        assertEquals("own", Files.readString(target));
        assertFalse(called.get());
        assertTrue(journal.operations().isEmpty());
    }

    @Test
    void verifiedFileChangedDuringDestinationCopyIsPreservedAndEarlierPublicationRolledBack() throws Exception {
        Path earlier = tempDir.resolve("p0.png");
        Path target = Files.writeString(tempDir.resolve("p0_thumb.jpg"), "old");
        Path staged = Files.writeString(tempDir.resolve("replacement.part"), "new");
        String expected = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(target)));
        var files = new LinkedHashMap<Path, Path>();
        files.put(earlier, staged);
        files.put(target, staged);
        var changed = new AtomicBoolean();
        var called = new AtomicBoolean();
        var guardedJournal = spy(journal);
        doAnswer(call -> {
            if (Files.exists(earlier) && !changed.get()) {
                try (var pending = Files.newDirectoryStream(tempDir, ".work-file-*-1.new.part")) {
                    for (Path temporary : pending) {
                        assertEquals("new", Files.readString(temporary));
                        Files.writeString(target, "own");
                        changed.set(true);
                    }
                }
            }
            return call.callRealMethod();
        }).when(guardedJournal).isUnavailable();
        var transaction = new StagedFileDeletion(TestI18nBeans.appMessages(), guardedJournal);
        var conflict = assertThrows(java.nio.file.FileAlreadyExistsException.class,
                () -> transaction.changeFiles(files, List.of(), java.util.Set.of(earlier), java.util.Map.of(target, expected), () -> called.set(true)));
        assertEquals(target.toString(), conflict.getFile());
        assertTrue(changed.get());
        assertFalse(called.get());
        assertFalse(Files.exists(earlier));
        assertEquals("own", Files.readString(target));
        assertTrue(journal.operations().isEmpty());
        assertEquals(0, stagingResidueCount());
    }

    @Test
    @DisplayName("替换与旧格式删除共用主库提交，记录失败时恢复全部文件")
    void rollsBackReplacementAndDeletionTogether() throws Exception {
        Path target = Files.writeString(tempDir.resolve("reference.wav"), "old wav");
        Path obsolete = Files.writeString(tempDir.resolve("reference.mp3"), "old mp3");
        Path staged = Files.writeString(tempDir.resolve("upload.part"), "new wav");
        var failure = new IllegalStateException("record update failed");
        top.sywyar.pixivdownload.core.asset.FileTransactionService files = deletion;

        assertEquals(failure, assertThrows(IllegalStateException.class,
                () -> files.changeFiles(java.util.Map.of(target, staged), List.of(obsolete), () -> {
                    assertFalse(Files.exists(obsolete));
                    throw failure;
                })));

        assertEquals("old wav", Files.readString(target));
        assertEquals("old mp3", Files.readString(obsolete));
        assertEquals("new wav", Files.readString(staged));
        assertTrue(journal.operations().isEmpty());
        assertEquals(0, stagingResidueCount());

        files.changeFiles(java.util.Map.of(target, staged), List.of(obsolete), () -> {});
        assertEquals("new wav", Files.readString(target));
        assertFalse(Files.exists(obsolete));
        assertTrue(journal.operations().isEmpty());
    }

    @Test
    void newPublicationPreservesCollisionsBeforeAndAfterJournalPreparation() throws Exception {
        Path owned = Files.writeString(tempDir.resolve("p0.jpg"), "old");
        Path target = Files.writeString(tempDir.resolve("p1.png"), "user");
        Path staged = Files.writeString(tempDir.resolve("page.part"), "new");
        var replacements = new LinkedHashMap<Path, Path>();
        replacements.put(owned, staged);
        replacements.put(target, staged);
        var guardedJournal = spy(journal);
        var transaction = new StagedFileDeletion(TestI18nBeans.appMessages(), guardedJournal);
        var called = new AtomicBoolean();
        Runnable commit = () -> called.set(true);
        var newTargets = java.util.Set.of(target);
        assertThrows(java.nio.file.FileAlreadyExistsException.class,
                () -> transaction.changeFiles(replacements, List.of(), newTargets, commit));
        verify(guardedJournal, never()).prepare(anyString(), anyList());
        assertEquals("user", Files.readString(target));
        Files.delete(target);
        doAnswer(call -> {
            call.callRealMethod();
            Files.copy(staged, target); // Even identical content belongs to the racing creator.
            return null;
        }).when(guardedJournal).prepare(anyString(), anyList());
        assertThrows(java.nio.file.FileAlreadyExistsException.class,
                () -> transaction.changeFiles(replacements, List.of(), newTargets, commit));
        assertEquals("old", Files.readString(owned));
        assertEquals("new", Files.readString(target));
        assertFalse(called.get());
        assertTrue(journal.operations().isEmpty());
    }

    @Test
    @DisplayName("无硬链接文件系统可提交新文件，回滚时保留身份不可核实的同内容替换")
    void publishesOnAFileSystemWithoutHardLinks() throws Exception {
        Path input = Files.writeString(tempDir.resolve("input.part"), "new image");
        try (var volume = java.nio.file.FileSystems.newFileSystem(tempDir.resolve("no-hard-links.zip"),
                java.util.Map.of("create", "true"))) {
            Path folder = Files.createDirectory(volume.getPath("/output"));
            Path target = folder.resolve("image.png");
            assertThrows(UnsupportedOperationException.class, () -> Files.createLink(folder.resolve("probe"), target));
            deletion.publishFiles(java.util.Map.of(target, input), () -> {});
            assertEquals("new image", Files.readString(target));
            Path contested = folder.resolve("other.png");
            var failure = new IllegalStateException("record update failed");
            assertEquals(failure, assertThrows(IllegalStateException.class, () ->
                    deletion.publishFiles(java.util.Map.of(contested, input), () -> {
                        try {
                            Files.delete(contested);
                            Files.writeString(contested, "new image");
                        } catch (IOException problem) { throw new java.io.UncheckedIOException(problem); }
                        throw failure;
                    })));
            assertEquals("new image", Files.readString(contested));
            try (var entries = Files.list(folder)) { assertEquals(2, entries.count()); }
            assertTrue(journal.operations().isEmpty());
        }
    }

    @Test
    @DisplayName("同一目标不能同时发布和删除，拒绝时不执行记录更新")
    void rejectsConflictingFileChanges() throws Exception {
        Path target = Files.writeString(tempDir.resolve("reference.wav"), "old");
        Path staged = Files.writeString(tempDir.resolve("upload.part"), "new");
        AtomicBoolean called = new AtomicBoolean();

        assertThrows(IOException.class, () -> deletion.changeFiles(java.util.Map.of(target, staged),
                List.of(target), () -> called.set(true)));

        assertFalse(called.get());
        assertEquals("old", Files.readString(target));
        assertEquals("new", Files.readString(staged));
    }

    @Test
    @DisplayName("全部删除成功：文件删净、暂存已清、返回 true")
    void deletesAllFilesAndCleansStaging() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("work"));
        Path a = Files.writeString(dir.resolve("a.jpg"), "a");
        Path b = Files.writeString(dir.resolve("b.jpg"), "b");
        Path c = Files.writeString(dir.resolve("c.txt"), "c");

        assertTrue(deletion.deleteAtomically(List.of(a, b, c)));

        assertFalse(Files.exists(a));
        assertFalse(Files.exists(b));
        assertFalse(Files.exists(c));
        assertEquals(0, stagingResidueCount(), "成功删除后暂存目录应无残留");
    }

    @Test
    @DisplayName("删除中数据库失效：停止后续文件并保留备份供下次恢复")
    void stopsAfterDatabaseLossAndRetainsRecoverableFiles() throws Exception {
        Path first = Files.writeString(tempDir.resolve("first.jpg"), "first");
        Path second = Files.writeString(tempDir.resolve("second.jpg"), "second");
        var guardedJournal = spy(journal);
        AtomicBoolean unavailable = new AtomicBoolean();
        AtomicBoolean records = new AtomicBoolean();
        doAnswer(ignored -> unavailable.get()).when(guardedJournal).isUnavailable();
        var interrupted = new StagedFileDeletion(TestI18nBeans.appMessages(), guardedJournal) {
            @Override protected void deleteFile(Path file) throws IOException {
                super.deleteFile(file);
                if (file.equals(first)) unavailable.set(true);
            }
        };

        assertThrows(DatabaseUnavailableException.class,
                () -> interrupted.deleteAtomically(List.of(first, second), () -> records.set(true)));

        assertFalse(records.get());
        assertFalse(Files.exists(first));
        assertEquals("second", Files.readString(second));
        Path staging = stagingSubdirectories().get(0);
        assertEquals("first", Files.readString(staging.resolve("0.old")));
        assertEquals("second", Files.readString(staging.resolve("1.old")));
        assertEquals(1, journal.operations().size());
        verify(guardedJournal, never()).committed(anyString());
        verify(guardedJournal, never()).forget(anyString());

        new StagedFileDeletion(TestI18nBeans.appMessages(), journal).recoverPending();

        assertEquals("first", Files.readString(first));
        assertEquals("second", Files.readString(second));
        assertTrue(journal.operations().isEmpty());
        assertEquals(0, stagingResidueCount());
    }

    @Test
    @DisplayName("发布准备后数据库失效：旧文件不替换且新旧备份均保留")
    void doesNotPublishFilesAfterDatabaseLoss() throws Exception {
        Path first = Files.writeString(tempDir.resolve("first.txt"), "old first");
        Path second = Files.writeString(tempDir.resolve("second.txt"), "old second");
        Path firstNew = Files.writeString(tempDir.resolve("first.part"), "new first");
        Path secondNew = Files.writeString(tempDir.resolve("second.part"), "new second");
        var guardedJournal = spy(journal);
        AtomicBoolean unavailable = new AtomicBoolean();
        AtomicBoolean records = new AtomicBoolean();
        doAnswer(ignored -> unavailable.get()).when(guardedJournal).isUnavailable();
        doAnswer(invocation -> {
            invocation.callRealMethod();
            unavailable.set(true);
            return null;
        }).when(guardedJournal).prepare(anyString(), anyList());
        var publication = new LinkedHashMap<Path, Path>();
        publication.put(first, firstNew);
        publication.put(second, secondNew);

        assertThrows(DatabaseUnavailableException.class, () ->
                new StagedFileDeletion(TestI18nBeans.appMessages(), guardedJournal)
                        .publishFiles(publication, () -> records.set(true)));

        assertFalse(records.get());
        assertEquals("old first", Files.readString(first));
        assertEquals("old second", Files.readString(second));
        Path staging = stagingSubdirectories().get(0);
        assertEquals("old first", Files.readString(staging.resolve("0.old")));
        assertEquals("new first", Files.readString(staging.resolve("0.new")));
        assertEquals("old second", Files.readString(staging.resolve("1.old")));
        assertEquals("new second", Files.readString(staging.resolve("1.new")));
        assertEquals(1, journal.operations().size());
        verify(guardedJournal, never()).committed(anyString());
        verify(guardedJournal, never()).forget(anyString());
    }

    @Test
    @DisplayName("暂存后被改写的文件不删除并回滚先前删除的文件")
    void preservesFilesChangedAfterStaging() throws Exception {
        Path first = Files.writeString(tempDir.resolve("first.jpg"), "old first");
        Path second = Files.writeString(tempDir.resolve("second.jpg"), "old second");
        var changed = new StagedFileDeletion(TestI18nBeans.appMessages(), journal) {
            @Override protected void deleteFile(Path file) throws IOException {
                super.deleteFile(file);
                if (file.equals(first)) Files.writeString(second, "new second");
            }
        };
        assertFalse(changed.deleteAtomically(List.of(first, second)));
        assertEquals("old first", Files.readString(first));
        assertEquals("new second", Files.readString(second));
    }

    @Test
    @DisplayName("某文件删除失败：全部原文件复原、暂存已清、返回 false")
    void rollsBackAllFilesWhenOneDeletionFails() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("work"));
        Path a = Files.writeString(dir.resolve("a.jpg"), "a");
        Path b = Files.writeString(dir.resolve("b.jpg"), "b");
        Path c = Files.writeString(dir.resolve("c.txt"), "c");
        Path poison = b.toAbsolutePath().normalize();

        StagedFileDeletion failing = new StagedFileDeletion(TestI18nBeans.appMessages(), journal) {
            @Override
            protected void deleteFile(Path original) throws IOException {
                if (original.toAbsolutePath().normalize().equals(poison)) {
                    throw new IOException("simulated lock");
                }
                super.deleteFile(original);
            }
        };

        assertFalse(failing.deleteAtomically(List.of(a, b, c)));

        // 无论枚举顺序如何，失败后所有原文件都应复原、内容不变
        assertTrue(Files.exists(a));
        assertTrue(Files.exists(b));
        assertTrue(Files.exists(c));
        assertEquals("a", Files.readString(a));
        assertEquals("b", Files.readString(b));
        assertEquals("c", Files.readString(c));
        assertEquals(0, stagingResidueCount(), "回滚后暂存目录应无残留");
    }

    @Test
    @DisplayName("回滚目标被并发创建为相同内容时视为已复原且清理暂存")
    void acceptsConcurrentSameContentRecreation() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("same-content"));
        Path restored = Files.writeString(dir.resolve("a.jpg"), "a");
        Path poison = Files.writeString(dir.resolve("b.jpg"), "b");

        assertFalse(failAfterRecreating(poison, restored, "a")
                .deleteAtomically(List.of(restored, poison)));

        assertEquals("a", Files.readString(restored));
        assertEquals(0, stagingResidueCount(), "相同内容已就位时暂存目录应无残留");
    }

    @Test
    @DisplayName("回滚目标被并发创建为不同内容时不覆盖并保留恢复清单")
    void retainsStagingForConcurrentDifferentContent() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("different-content"));
        Path restored = Files.writeString(dir.resolve("a.jpg"), "old");
        Path poison = Files.writeString(dir.resolve("b.jpg"), "b");

        assertFalse(failAfterRecreating(poison, restored, "new")
                .deleteAtomically(List.of(restored, poison)));

        assertEquals("new", Files.readString(restored), "并发创建的新内容不得被回滚覆盖");
        Path stagingDir = stagingSubdirectories().get(0);
        assertEquals(1, journal.operations().size());
        assertEquals("old", Files.readString(stagingDir.resolve("0.old")), "原内容应保留在暂存备份中");
    }

    @Test
    @DisplayName("回滚目标被并发创建为非普通文件时不触碰并保留恢复清单")
    void retainsStagingForConcurrentUnsafeTarget() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("unsafe-target"));
        Path restored = Files.writeString(dir.resolve("a.jpg"), "a");
        Path poison = Files.writeString(dir.resolve("b.jpg"), "b");
        Path normalizedPoison = poison.toAbsolutePath().normalize();
        StagedFileDeletion failing = new StagedFileDeletion(TestI18nBeans.appMessages(), journal) {
            @Override
            protected void deleteFile(Path original) throws IOException {
                if (original.toAbsolutePath().normalize().equals(normalizedPoison)) {
                    Files.createDirectory(restored);
                    throw new IOException("simulated delete lock");
                }
                super.deleteFile(original);
            }
        };

        assertFalse(failing.deleteAtomically(List.of(restored, poison)));

        assertTrue(Files.isDirectory(restored), "并发创建的目录不得被回滚替换");
        Path stagingDir = stagingSubdirectories().get(0);
        assertEquals(1, journal.operations().size());
        assertEquals("a", Files.readString(stagingDir.resolve("0.old")), "原内容应保留在暂存备份中");
    }

    @Test
    @DisplayName("回滚中某文件复制失败：返回 false，暂存子目录与恢复清单保留，未复原文件留有暂存备份")
    void retainsStagingWhenRollbackCopyFails() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("work"));
        Path a = Files.writeString(dir.resolve("a.jpg"), "a");
        Path b = Files.writeString(dir.resolve("b.jpg"), "b");
        Path c = Files.writeString(dir.resolve("c.txt"), "c");

        // 删 c 触发回滚；回滚复原 b 时再失败 → 整体回滚未完全成功
        StagedFileDeletion failing = failDeleteAndRestore(c, b);

        assertFalse(failing.deleteAtomically(List.of(a, b, c)));

        assertTrue(Files.exists(a), "a 已删后被回滚复原");
        assertFalse(Files.exists(b), "b 已删但回滚复制失败，未能复原");
        assertTrue(Files.exists(c), "c 删除失败、从未被删");

        List<Path> residue = stagingSubdirectories();
        assertEquals(1, residue.size(), "回滚未完全成功应保留暂存子目录");
        Path subdir = residue.get(0);
        assertEquals(1, journal.operations().size());
        assertTrue(Files.exists(subdir.resolve("1.old")), "未复原的 b 应留有暂存备份");
    }

    @Test
    @DisplayName("启动恢复接管回滚失败的残留：据清单把未复原的文件从暂存复原并清理暂存")
    void startupRecoveryRestoresFileLostByRollbackFailure() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("work"));
        Path a = Files.writeString(dir.resolve("a.jpg"), "a");
        Path b = Files.writeString(dir.resolve("b.jpg"), "b");
        Path c = Files.writeString(dir.resolve("c.txt"), "c");

        assertFalse(failDeleteAndRestore(c, b).deleteAtomically(List.of(a, b, c)));
        assertFalse(Files.exists(b), "前置：b 因回滚复制失败而缺失");
        assertEquals(1, stagingSubdirectories().size(), "前置：暂存子目录被保留");

        // 模拟下次启动：恢复入口据清单把仍缺失的 b 从暂存复原
        new StagedFileDeletion(TestI18nBeans.appMessages(), journal).recoverPending();

        assertTrue(Files.exists(b), "启动恢复应复原 b");
        assertEquals("b", Files.readString(b), "复原内容应一致");
        assertEquals(0, stagingResidueCount(), "全部复原后暂存子目录应被清理");
    }

    @Test
    @DisplayName("空集合 / 无可删文件视为成功，返回 true")
    void emptyInputIsNoOp() throws Exception {
        assertTrue(deletion.deleteAtomically(List.of()));
        assertTrue(deletion.deleteAtomically(null));
        Path missing = tempDir.resolve("does-not-exist.jpg");
        assertTrue(deletion.deleteAtomically(List.of(missing)));
    }

    @Test
    @DisplayName("缺失路径是幂等 no-op，但存在的非普通文件使整批删除失败")
    void rejectsExistingUnsafeFilesBeforeDeletingAnything() throws Exception {
        Path dir = Files.createDirectories(tempDir.resolve("work"));
        Path file = Files.writeString(dir.resolve("keep.jpg"), "x");
        Path subDir = Files.createDirectories(dir.resolve("subdir"));
        Path missing = dir.resolve("missing.jpg");

        UnsafeDeletionPathException exception = assertThrows(
                UnsafeDeletionPathException.class,
                () -> deletion.deleteAtomically(List.of(file, subDir, missing)));

        assertEquals(subDir.toAbsolutePath().normalize().toString(), exception.path());
        assertTrue(Files.exists(file), "发现不安全路径后不得删除同批普通文件");
        assertTrue(Files.isDirectory(subDir), "目录不得被当成成功过滤项");
        assertEquals(0, stagingResidueCount(), "暂存目录应无残留");
    }

    @Test
    @DisplayName("符号链接文件和符号链接父目录使删除失败且不触达链接目标")
    void doesNotDeleteThroughSymbolicLinks() throws Exception {
        Path outsideDir = Files.createDirectories(tempDir.resolve("outside"));
        Path outsideFile = Files.writeString(outsideDir.resolve("outside.jpg"), "outside");
        Path work = Files.createDirectories(tempDir.resolve("work-links"));
        Path fileLink = work.resolve("file-link.jpg");
        Path directoryLink = work.resolve("directory-link");
        createSymbolicLinkOrSkip(fileLink, outsideFile);
        createSymbolicLinkOrSkip(directoryLink, outsideDir);

        UnsafeDeletionPathException exception = assertThrows(
                UnsafeDeletionPathException.class,
                () -> deletion.deleteAtomically(List.of(fileLink, directoryLink.resolve("outside.jpg"))));

        assertEquals(fileLink.toAbsolutePath().normalize().toString(), exception.path());
        assertTrue(Files.exists(outsideFile), "链接指向的外部文件不得被删除");
        assertTrue(Files.exists(fileLink, LinkOption.NOFOLLOW_LINKS), "文件链接本身也不属于作品普通文件");
        assertTrue(Files.exists(directoryLink, LinkOption.NOFOLLOW_LINKS), "链接父目录不得被清理");
        assertEquals(0, stagingResidueCount(), "拒绝链接路径后不应留下暂存残留");
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    @DisplayName("Windows Junction 使整批删除在暂存前失败")
    void rejectsWindowsJunctionBeforeStaging() throws Exception {
        Path outsideDir = Files.createDirectories(tempDir.resolve("junction-target"));
        Path outsideFile = Files.writeString(outsideDir.resolve("outside.jpg"), "outside");
        Path work = Files.createDirectories(tempDir.resolve("junction-work"));
        Path regular = Files.writeString(work.resolve("keep.jpg"), "keep");
        Path junction = work.resolve("junction");
        Process process = new ProcessBuilder(
                "cmd.exe", "/c", "mklink", "/J", junction.toString(), outsideDir.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        Assumptions.assumeTrue(process.waitFor() == 0, "当前 Windows 环境无法创建 Junction");

        try {
            UnsafeDeletionPathException exception = assertThrows(
                    UnsafeDeletionPathException.class,
                    () -> deletion.deleteAtomically(List.of(regular, junction)));

            assertEquals(junction.toAbsolutePath().normalize().toString(), exception.path());
            assertTrue(Files.exists(regular), "拒绝 Junction 后不得删除同批普通文件");
            assertTrue(Files.exists(outsideFile), "Junction 指向的目录不得被触达");
            assertEquals(0, stagingResidueCount(), "拒绝 Junction 后不应创建暂存内容");
        } finally {
            Files.deleteIfExists(junction);
        }
    }

    /** 删除 {@code deletePoison} 时抛 IOException（触发回滚），回滚复原 {@code restorePoison} 时再抛 IOException。 */
    private StagedFileDeletion failDeleteAndRestore(Path deletePoison, Path restorePoison) {
        Path deleteTarget = deletePoison.toAbsolutePath().normalize();
        Path restoreTarget = restorePoison.toAbsolutePath().normalize();
        return new StagedFileDeletion(TestI18nBeans.appMessages(), journal) {
            @Override
            protected void deleteFile(Path original) throws IOException {
                if (original.toAbsolutePath().normalize().equals(deleteTarget)) {
                    throw new IOException("simulated delete lock on " + original);
                }
                super.deleteFile(original);
            }

            @Override
            protected void restoreFile(Path staged, Path original) throws IOException {
                if (original.toAbsolutePath().normalize().equals(restoreTarget)) {
                    throw new IOException("simulated restore lock on " + original);
                }
                super.restoreFile(staged, original);
            }
        };
    }

    private StagedFileDeletion failAfterRecreating(Path deletePoison, Path restoreTarget, String content) {
        Path normalizedPoison = deletePoison.toAbsolutePath().normalize();
        return new StagedFileDeletion(TestI18nBeans.appMessages(), journal) {
            @Override
            protected void deleteFile(Path original) throws IOException {
                if (original.toAbsolutePath().normalize().equals(normalizedPoison)) {
                    Files.writeString(restoreTarget, content);
                    throw new IOException("simulated delete lock");
                }
                super.deleteFile(original);
            }
        };
    }

    private static void createSymbolicLinkOrSkip(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException | SecurityException unavailable) {
            Assumptions.assumeTrue(false, "requires:symlink 当前文件系统不支持测试符号链接: " + unavailable.getMessage());
        }
    }
}
