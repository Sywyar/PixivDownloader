package top.sywyar.pixivdownload.transfer;

import org.junit.jupiter.api.*;
import top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures;
import top.sywyar.pixivdownload.migration.MigrationProcessHarness;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

@DisplayName("数据库归档的真实导出、预览与停机替换")
@Tag("process")
class DatabaseTransferProcessTest extends DatabaseTransferFixture {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @DisplayName("预览保持目标不变，下一进程替换主私库及选中配置并保留旧库备份")
    void replacesDatabaseAfterProcessHandoff(boolean privateStore) throws Exception {
        Path source = setup("source", "归档 🌸", 8111), target = setup("target", "目标旧数据", 8222);
        scheduledTask(source);
        Files.createDirectories(source.resolve("state/gui"));
        Files.writeString(source.resolve("state/gui/window-state.json"), "{\"width\":1280,\"height\":900,\"maximized\":false}");
        Files.createDirectories(source.resolve("state/neutral-migration"));
        Files.writeString(source.resolve("state/neutral-migration/preferences.txt"), "owner-declared state");
        Files.createDirectories(target.resolve("state/gui"));
        Files.writeString(target.resolve("state/gui/window-state.json"), "{\"width\":800,\"height\":600,\"maximized\":false}");
        String targetIdentity = "";
        if (privateStore) {
            privateStore(source, 100);
            targetIdentity = privateStore(target, 200);
        }
        Path archive = root.resolve("environment.pdbackup");
        assertRun(source, "export", archive);
        byte[] configBefore = Files.readAllBytes(target.resolve("config/config.yaml"));
        assertRun(target, "preview", archive);
        var preview = json.readTree(target.resolve("preview.json").toFile());
        assertThat(preview.path("databaseFailure").asString()).isEmpty();
        assertThat(preview.path("databases")).hasSize(privateStore ? 2 : 1);
        assertThat(preview.path("databases").get(0).path("replacesExisting").asBoolean()).isTrue();
        assertThat(Files.readAllBytes(target.resolve("config/config.yaml"))).isEqualTo(configBefore);
        assertThat(target.resolve("data/environment-transfers")).doesNotExist();
        if (!privateStore) assertThat(target.resolve("data/install_identity.txt")).doesNotExist();
        else assertThat(Files.readString(target.resolve("data/install_identity.txt"))).isEqualTo(targetIdentity);
        assertThat(target.resolve("config/credentials")).doesNotExist();
        assertThat(tag(target.resolve("main.db"))).isEqualTo("目标旧数据");
        assertRun(target, "prepare", archive);
        assertThat(tag(target.resolve("main.db"))).isEqualTo("目标旧数据");
        assertRun(target, "run", archive);
        var job = json.readTree(target.resolve("data/environment-transfers/pending.json").toFile());
        assertThat(job.path("status").asString()).isEqualTo("SUCCEEDED");
        assertThat(tag(target.resolve("main.db"))).isEqualTo("归档 🌸");
        assertThat(json.readTree(target.resolve("state/gui/window-state.json").toFile()).path("width").intValue()).isEqualTo(1280);
        assertThat(Files.readString(target.resolve("state/neutral-migration/preferences.txt"))).isEqualTo("owner-declared state");
        assertThat(tag(target.resolve("data/environment-transfers").resolve(job.path("id").asString()).resolve("database-backups/host.backup")))
                .isEqualTo("目标旧数据");
        assertThat(Files.readString(target.resolve("config/config.yaml"))).contains("server.port: 8111").contains(target.resolve("main.db").toString().replace("\\", "\\\\"));
        assertThat(tag(source.resolve("main.db"))).isEqualTo("归档 🌸");
        try (var connection = DatabaseProviderTestFixtures.openExisting(target.resolve("main.db")); var sql = connection.createStatement();
             var row = sql.executeQuery("SELECT enabled,run_state,run_claim_token,last_outcome FROM scheduled_tasks")) {
            assertThat(row.next()).isTrue(); assertThat(row.getLong(1)).isZero();
            assertThat(row.getString(2)).isNull(); assertThat(row.getString(3)).isNull();
            assertThat(row.getString(4)).isEqualTo("INTERRUPTED");
        }
        try (var connection = DatabaseProviderTestFixtures.openExisting(source.resolve("main.db")); var sql = connection.createStatement();
             var row = sql.executeQuery("SELECT enabled,run_claim_token FROM scheduled_tasks")) {
            assertThat(row.next()).isTrue(); assertThat(row.getLong(1)).isEqualTo(1);
            assertThat(row.getString(2)).isEqualTo("old-process-claim");
        }
        if (privateStore) {
            assertThat(Files.readString(target.resolve("data/install_identity.txt"))).isEqualTo(targetIdentity);
            assertThat(importedAt(target.resolve("data/pixiv-batch-downloader-import/plugin.db"))).isEqualTo(100);
            assertThat(importedAt(target.resolve("data/environment-transfers").resolve(job.path("id").asString())
                    .resolve("database-backups/pixiv-batch-downloader-import.backup"))).isEqualTo(200);
        }
        assertRun(target, "run", archive);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @DisplayName("确认后目标变化或新增清理凭据，拒绝替换且保留原数据")
    void targetChangesBeforeRestore(boolean workCleanup) throws Exception {
        Path source = setup("source", "source", 8111), target = setup("target", "old", 8222);
        Path archive = root.resolve("environment.pdbackup");
        assertRun(source, "export", archive);
        assertRun(target, "prepare", archive);
        Path protectedFile = root.resolve("pending-cleanup.jpg");
        if (workCleanup) {
            Files.writeString(protectedFile, "keep source");
            pendingFileOperation(target, protectedFile, true);
        } else try (var connection = DatabaseProviderTestFixtures.openExisting(target.resolve("main.db")); var sql = connection.createStatement()) {
            sql.execute("UPDATE tags SET name='concurrent edit'");
        }
        assertRun(target, "run", archive);
        var job = json.readTree(target.resolve("data/environment-transfers/pending.json").toFile());
        assertThat(job.path("status").asString()).isEqualTo("FAILED");
        assertThat(tag(target.resolve("main.db"))).isEqualTo(workCleanup ? "old" : "concurrent edit");
        if (workCleanup) {
            assertThat(job.path("failureCode").asString()).isEqualTo("transfer.database-pending-files");
            assertThat(Files.readString(target.resolve("run.log"))).contains(job.path("id").asString(), "transfer.database-pending-files");
            assertThat(protectedFile).hasContent("keep source");
            try (var connection = DatabaseProviderTestFixtures.openExisting(target.resolve("main.db"));
                 var sql = connection.createStatement(); var row = sql.executeQuery("SELECT entry_id FROM work_storage_cleanup")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("fixture");
            }
        }
        assertThat(Files.readString(target.resolve("config/config.yaml"))).contains("server.port: 8222");
    }

    @Test @DisplayName("提交中断的耐久报告要求人工核对，不能误报全部回滚或继续业务启动")
    void interruptedCommitRemainsRecoveryRequired() throws Exception {
        Path source = setup("source", "source", 8111), target = setup("target", "old", 8222);
        Path archive = root.resolve("environment.pdbackup");
        assertRun(source, "export", archive);
        assertRun(target, "prepare", archive);
        Path journal = target.resolve("data/environment-transfers/pending.json");
        var job = (tools.jackson.databind.node.ObjectNode) json.readTree(journal.toFile());
        job.put("status", "APPLYING");
        Files.write(journal, json.writeValueAsBytes(job));
        var store = new top.sywyar.pixivdownload.migration.database.ProviderDatabaseMigration.StoreReport("archive", "fixture", "fixture", "fixture",
                top.sywyar.pixivdownload.migration.database.ProviderDatabaseMigration.Phase.COMMITTING, "", 0, null);
        var report = new top.sywyar.pixivdownload.migration.database.ProviderDatabaseMigration.Report(1, "IN_PROGRESS",
                Map.of("main", store), "private-row-content-must-not-be-logged", List.of());
        Files.write(target.resolve("data/environment-transfers").resolve(job.path("id").asString()).resolve("database-report.json"),
                json.writeValueAsBytes(report));
        assertThat(MigrationProcessHarness.run(target, DatabaseTransferTestEntry.class, "interrupted", "run")).isNotZero();
        assertThat(json.readTree(journal.toFile()).path("status").asString()).isEqualTo("RECOVERY_REQUIRED");
        assertThat(Files.readString(target.resolve("interrupted.log"))).doesNotContain("private-row-content-must-not-be-logged");
        assertThat(tag(target.resolve("main.db"))).isEqualTo("old");
        assertThat(Files.readString(target.resolve("config/config.yaml"))).contains("server.port: 8222");
    }

    @Test @DisplayName("已确认的配置被外部修改时，在任何数据库提交前中止")
    void changedFilePreventsDatabaseCommit() throws Exception {
        Path source = setup("source", "source", 8111), target = setup("target", "old", 8222);
        Path archive = root.resolve("environment.pdbackup");
        assertRun(source, "export", archive);
        assertRun(target, "prepare", archive);
        Files.writeString(target.resolve("config/config.yaml"), "# changed after preview\n", StandardOpenOption.APPEND);
        byte[] before = Files.readAllBytes(target.resolve("main.db"));
        assertRun(target, "run", archive);
        var job = json.readTree(target.resolve("data/environment-transfers/pending.json").toFile());
        assertThat(job.path("status").asString()).isEqualTo("FAILED");
        assertThat(job.path("failureCode").asString()).isEqualTo("transfer.target-changed");
        assertThat(Files.readString(target.resolve("run.log")).lines().filter(line -> line.contains(job.path("id").asString())))
                .anyMatch(line -> line.contains("transfer.target-changed"));
        assertThat(Files.readAllBytes(target.resolve("main.db"))).isEqualTo(before);
        assertThat(tag(target.resolve("main.db"))).isEqualTo("old");
        assertThat(Files.readString(target.resolve("config/config.yaml"))).contains("# changed after preview");
    }

    private String privateStore(Path directory, long time) throws Exception {
        Path data = Files.createDirectories(directory.resolve("data"));
        String identity = UUID.randomUUID().toString();
        Files.writeString(data.resolve("install_identity.txt"), identity);
        Path file = Files.createDirectory(data.resolve("pixiv-batch-downloader-import")).resolve("plugin.db");
        try (var connection = DatabaseProviderTestFixtures.openConnection(file); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE imported_works(work_type TEXT NOT NULL,work_id INTEGER NOT NULL,imported_at INTEGER NOT NULL,PRIMARY KEY(work_type,work_id))");
            sql.execute("INSERT INTO imported_works VALUES('NOVEL',9007199254740993," + time + ")");
        }
        return identity;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @DisplayName("源库与目标库仍有文件恢复意图时拒绝迁移，不发布归档或覆盖目标")
    void rejectsPendingFileRecovery(boolean workCleanup) throws Exception {
        Path source = setup("source", "source", 8111), target = setup("target", "old", 8222);
        Path protectedFile = Files.writeString(root.resolve("same-location.jpg"), "same bytes");
        pendingFileOperation(target, protectedFile, workCleanup);
        Path archive = root.resolve("environment.pdbackup");
        assertRun(source, "export", archive);
        assertRun(target, "preview", archive);
        assertThat(json.readTree(target.resolve("preview.json").toFile()).path("databaseFailure").asString())
                .isEqualTo("transfer.database-pending-files");
        assertThat(tag(target.resolve("main.db"))).isEqualTo("old");
        assertThat(target.resolve("data/environment-transfers")).doesNotExist();
        pendingFileOperation(source, protectedFile, workCleanup);
        Path rejected = root.resolve("rejected.pdbackup");
        assertThat(MigrationProcessHarness.run(source, DatabaseTransferTestEntry.class, "pending-files", "export",
                rejected.toString(), source.resolve("preview.json").toString())).isNotZero();
        assertThat(Files.readString(source.resolve("pending-files.log"))).contains("transfer.database-pending-files");
        assertThat(rejected).doesNotExist();
        assertThat(tag(source.resolve("main.db"))).isEqualTo("source");
        assertThat(protectedFile).hasContent("same bytes");
        if (workCleanup) {
            Path fresh = setup("fresh-target", "keep", 8333);
            var previousArchive = archiveWithPendingCleanup(archive, source);
            assertRun(fresh, "preview", previousArchive);
            assertThat(json.readTree(fresh.resolve("preview.json").toFile()).path("databaseFailure").asString())
                    .isEqualTo("transfer.database-pending-files");
            assertThat(fresh.resolve("data/environment-transfers")).doesNotExist();
            assertThat(tag(fresh.resolve("main.db"))).isEqualTo("keep");
            assertThat(protectedFile).hasContent("same bytes");
        }
    }

    private Path archiveWithPendingCleanup(Path template, Path source) throws Exception {
        var codec = new top.sywyar.pixivdownload.transfer.archive.TransferArchive();
        char[] password = "fixture archive secret".toCharArray();
        try {
            var preview = codec.inspect(template, password);
            Path extracted = root.resolve("archive-template");
            codec.extract(template, password, extracted, preview);
            var entries = new ArrayList<top.sywyar.pixivdownload.transfer.archive.TransferArchive.Source>();
            var mapper = top.sywyar.pixivdownload.migration.database.MigrationSchemaJson.mapper();
            top.sywyar.pixivdownload.plugin.api.database.migration.MigrationSchema schema = null;
            for (int i = 0; i < preview.items().size(); i++) {
                var descriptor = preview.items().get(i).descriptor();
                Path file = extracted.resolve(Integer.toString(i));
                if (descriptor.category() == top.sywyar.pixivdownload.transfer.archive.TransferArchive.Category.DATABASE
                        && descriptor.owner().equals("host") && !Set.of("catalog.json", "paths.json").contains(descriptor.path())) {
                    if (descriptor.path().equals("metadata.json"))
                        schema = mapper.readValue(file.toFile(),
                                top.sywyar.pixivdownload.transfer.archive.ArchiveDatabaseSource.Metadata.class).schema();
                    continue;
                }
                entries.add(new top.sywyar.pixivdownload.transfer.archive.TransferArchive.Source(descriptor, () -> Files.newInputStream(file)));
            }
            assertThat(schema).isNotNull();
            var endpoint = DatabaseProviderTestFixtures.sqlite(source.resolve("main.db")).migrationEndpoint();
            var request = new top.sywyar.pixivdownload.plugin.api.database.migration.MigrationRequest(
                    schema, root.resolve("unused-backup"), endpoint.inspect(schema).rebuildObjects());
            try (var snapshot = endpoint.export(request, (table, rows) -> {})) {
                entries.addAll(top.sywyar.pixivdownload.transfer.archive.ArchiveDatabaseSource.write(root.resolve("previous-host"),
                        snapshot, (table, rows) -> {}).archiveEntries("host"));
            }
            Path previous = root.resolve("previous.pdbackup");
            codec.write(previous, password, "fixture", entries);
            return previous;
        } finally { Arrays.fill(password, '\0'); }
    }

    private void pendingFileOperation(Path directory, Path protectedFile, boolean workCleanup) throws Exception {
        var endpoint = DatabaseProviderTestFixtures.sqlite(directory.resolve("main.db")).migrationEndpoint();
        try (var connection = endpoint.target().openConnection(top.sywyar.pixivdownload.plugin.api.database.DatabaseConnectionTarget.OpenMode.READ_WRITE)) {
            endpoint.target().applySchema(connection, new top.sywyar.pixivdownload.plugin.api.database.migration.MigrationSchema(1,
                    top.sywyar.pixivdownload.core.db.schema.contribution.CoreSchemaContribution.CONTRIBUTION.tables(), List.of(), List.of()), true);
            if (workCleanup) {
                try (var sql = connection.prepareStatement("""
                        INSERT INTO work_storage_cleanup(entry_id,work_kind,work_id,logical_uri,source_uri,source_key,
                                target_uri,target_key,sha256,logical_path,original_path_key,logical_path_key)
                        VALUES('fixture','ARTWORK',42,?,'file:/',?,'s3://bucket','work',?,?,?,?)
                        """)) {
                    sql.setString(1, protectedFile.toUri().toASCIIString());
                    sql.setString(2, protectedFile.toUri().toASCIIString());
                    sql.setString(3, top.sywyar.pixivdownload.plugin.api.database.migration.MigrationFiles.digest(protectedFile));
                    sql.setString(4, protectedFile.toString());
                    sql.setString(5, protectedFile.toString());
                    sql.setString(6, protectedFile.toString());
                    sql.executeUpdate();
                }
            } else try (var sql = connection.prepareStatement(
                    "INSERT INTO file_operation_entries(entry_id,operation_id,ordinal,target_path,committed) VALUES('fixture:0','fixture',0,?,0)")) {
                sql.setString(1, protectedFile.toString());
                sql.executeUpdate();
            }
        }
    }
    private void scheduledTask(Path directory) throws Exception {
        var endpoint = DatabaseProviderTestFixtures.sqlite(directory.resolve("main.db")).migrationEndpoint();
        try (var connection = endpoint.target().openConnection(top.sywyar.pixivdownload.plugin.api.database.DatabaseConnectionTarget.OpenMode.READ_WRITE)) {
            endpoint.target().applySchema(connection, new top.sywyar.pixivdownload.plugin.api.database.migration.MigrationSchema(1,
                    top.sywyar.pixivdownload.core.schedule.db.ScheduleSchemaContribution.CONTRIBUTION.tables(), List.of(), List.of()), true);
            try (var sql = connection.createStatement()) {
                sql.execute("INSERT INTO scheduled_tasks(name,type,params_json,trigger_kind,cookie_mode,created_time,run_state,run_claim_token) "
                        + "VALUES('fixture task','fixture-source','{}','INTERVAL','NONE',1,'RUNNING','old-process-claim')");
            }
        }
    }
    private long importedAt(Path file) throws Exception {
        try (var connection = DatabaseProviderTestFixtures.openExisting(file); var sql = connection.createStatement();
             var row = sql.executeQuery("SELECT imported_at FROM imported_works")) { assertThat(row.next()).isTrue(); return row.getLong(1); }
    }
}
