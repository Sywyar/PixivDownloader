package top.sywyar.pixivdownload.core.asset;

import top.sywyar.pixivdownload.core.db.MainDatabase;
import top.sywyar.pixivdownload.plugin.api.storage.relational.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.Operator.*;
import java.util.Map;
import java.util.LinkedHashMap;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixCodec;
import top.sywyar.pixivdownload.core.db.schema.DatabaseInitializer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import top.sywyar.pixivdownload.config.RuntimeFiles;
import java.util.List;

/** 文件备份的耐久意图；业务记录与提交标记使用同一主库事务。 */
@Repository
public class FileOperationJournal {
    private static final String TABLE = "file_operation_entries";
    private static final List<String> TRANSFER_JOURNALS = List.of(TABLE,
            top.sywyar.pixivdownload.core.asset.storage.WorkStorageCleanup.TABLE);
    private final MainDatabase database;
    private final TransactionTemplate prepareTransaction;
    private final TransactionTemplate commitTransaction;
    private final PathPrefixCodec paths;

    public FileOperationJournal(MainDatabase database, PlatformTransactionManager manager,
                                PathPrefixCodec paths, DatabaseInitializer initializer) {
        this.database = database;
        this.paths = paths;
        this.prepareTransaction = journalTransaction(manager, "FileOperationJournal.prepare");
        this.commitTransaction = journalTransaction(manager, "FileOperationJournal.commit");
    }

    private static TransactionTemplate journalTransaction(PlatformTransactionManager manager, String name) {
        var transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setName(name);
        return transaction;
    }

    public record Entry(int index, Path target, String oldHash, String newHash) {}

    /** 文件事务和迁移源清理意图依赖原安装的文件归属，不进入环境归档。 */
    public static boolean hasPendingFileOperations(top.sywyar.pixivdownload.plugin.api.database.migration.MigrationVerification snapshot) {
        return TRANSFER_JOURNALS.stream().map(snapshot.tables()::get)
                .anyMatch(table -> table != null && table.rows() != 0);
    }

    public static boolean hasPendingFileOperations(top.sywyar.pixivdownload.plugin.api.database.DatabaseConnectionTarget target,
            top.sywyar.pixivdownload.plugin.api.database.migration.MigrationSchema schema) throws java.sql.SQLException {
        try (var connection = target.openConnection(top.sywyar.pixivdownload.plugin.api.database.DatabaseConnectionTarget.OpenMode.READ_ONLY)) {
            var existing = target.readSchema(connection);
            try (var session = target.storageSession(connection, schema)) {
                for (String table : TRANSFER_JOURNALS) {
                    if (existing.containsKey(table) && hasPendingEntries(session, table)) return true;
                }
                return false;
            }
        }
    }

    public static boolean hasPendingEntries(DatabaseSession session) throws java.sql.SQLException {
        return hasPendingEntries(session, TABLE);
    }

    private static boolean hasPendingEntries(DatabaseSession session, String table) throws java.sql.SQLException {
        return !session.query(new Query(table, Map.of("entry_id", column(table, "entry_id")), null,
                List.of(), List.of(), 1, 0)).isEmpty();
    }

    public boolean isUnavailable() {
        return !database.available();
    }

    public void prepare(String operation, List<Entry> entries) {
        prepareTransaction.executeWithoutResult(status -> database.transaction(session -> {
            for (Entry entry : entries) {
                // 恢复必须指向操作发生时的物理路径，不能跟随后来变更的下载符号根。
                var row = new LinkedHashMap<String, Object>();
                row.put("entry_id", operation + ":" + entry.index());
                row.put("operation_id", operation);
                row.put("ordinal", entry.index());
                row.put("target_path", entry.target().toAbsolutePath().normalize().toString());
                row.put("old_hash", entry.oldHash());
                row.put("new_hash", entry.newHash());
                row.put("committed", 0L);
                session.insert(TABLE, row, DatabaseSession.Conflict.error());
            }
            return null;
        }));
    }

    public void commit(String operation, Runnable records) {
        commitTransaction.executeWithoutResult(status -> {
            records.run();
            database.transaction(s -> s.update(TABLE, Map.of("committed", value(1)), operation(operation)));
        });
    }

    private static Expression operation(String operation) {
        return call(EQUAL, column(TABLE, "operation_id"), value(operation));
    }

    public boolean committed(String operation) {
        return database.read(s -> s.query(new Query(TABLE,
                Map.of("committed", call(COALESCE, call(MIN, column(TABLE, "committed")), value(0))),
                operation(operation), List.of(), List.of(), 1, 0))).get(0).get("committed").equals(1L);
    }

    public List<String> operations() {
        return database.read(s -> s.query(new Query(new Query.Table(TABLE), List.of(),
                Map.of("operation_id", column(TABLE, "operation_id")), null, List.of(), null, List.of(),
                true, Integer.MAX_VALUE, 0))).stream().map(row -> (String) row.get("operation_id")).toList();
    }

    public List<Entry> entries(String operation) {
        return database.read(s -> s.query(new Query(TABLE, Map.of("ordinal", column(TABLE, "ordinal"),
                "target_path", column(TABLE, "target_path"), "old_hash", column(TABLE, "old_hash"),
                "new_hash", column(TABLE, "new_hash")), operation(operation), List.of(),
                List.of(new Query.Order(column(TABLE, "ordinal"), false, false)), Integer.MAX_VALUE, 0))).stream()
                .map(row -> new Entry(Math.toIntExact((Long) row.get("ordinal")),
                        recoveryTarget((String) row.get("target_path")),
                        (String) row.get("old_hash"), (String) row.get("new_hash"))).toList();
    }

    private Path recoveryTarget(String stored) {
        String resolved;
        if (Long.valueOf(PathPrefixCodec.SYMBOLIC_ROOT_ID).equals(PathPrefixCodec.storedPrefixId(stored))) {
            // Older startup migrations could fold a journal's fixed prefix into {0}.
            try {
                String root = Files.readString(RuntimeFiles.resolveDownloadRootMarkerPath(), StandardCharsets.UTF_8);
                if (!Path.of(root).isAbsolute()) throw new IllegalStateException("Invalid file recovery root marker");
                resolved = PathPrefixCodec.archiveSpelling(stored, Map.of(0L, root));
            } catch (IOException failure) {
                throw new UncheckedIOException("Cannot read the original file recovery root", failure);
            }
        } else {
            resolved = paths.resolve(stored);
        }
        Path target = Path.of(resolved);
        if (!target.isAbsolute()) throw new IllegalStateException("Unresolved file recovery target");
        return target.normalize();
    }

    public void forget(String operation) {
        database.transaction(s -> s.delete(TABLE, operation(operation)));
    }
}
