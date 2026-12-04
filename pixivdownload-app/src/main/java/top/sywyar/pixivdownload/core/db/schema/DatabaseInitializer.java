package top.sywyar.pixivdownload.core.db.schema;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import top.sywyar.pixivdownload.core.db.DatabaseTarget;
import top.sywyar.pixivdownload.i18n.AppMessages;
import top.sywyar.pixivdownload.plugin.api.schema.SchemaContribution;
import java.util.*;

/** 宿主编排结构事务和就绪事件；DDL、类型映射及约束核验均由当前提供者执行。 */
@Slf4j
@RequiredArgsConstructor
public class DatabaseInitializer {
    private final DatabaseTarget target;
    private final JdbcTemplate jdbcTemplate;
    private final List<SchemaContribution> contributions;
    private final ManagedDatabaseSchema.DatabaseSchema mergedSchema;
    private final AppMessages messages;
    private final ApplicationEventPublisher eventPublisher;
    private boolean hasUndeclaredStorage;

    /** Keep IDs still used by data outside this installation's declared schema. */
    public void retainAdditionalPathReferences(Set<Long> candidates) {
        if (!hasUndeclaredStorage || candidates.isEmpty()) return;
        jdbcTemplate.execute((ConnectionCallback<Void>) connection -> {
            AdditionalPathReferences.retain(connection, target, mergedSchema, candidates);
            return null;
        });
    }

    public static void prepareOffline(java.sql.Connection connection, DatabaseTarget target) throws java.sql.SQLException {
        var registry = top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry.forBuiltInPlugins();
        prepareOffline(connection, target, CoreMigrationSchema.create(registry, true), true);
    }

    /** 工具只准备并校验声明的表，其余表不参与本次检查。 */
    public static void prepareOffline(java.sql.Connection connection, DatabaseTarget target,
            top.sywyar.pixivdownload.plugin.api.database.migration.MigrationSchema schema) throws java.sql.SQLException {
        prepareOffline(connection, target, schema, false);
    }

    private static void prepareOffline(java.sql.Connection connection, DatabaseTarget target,
            top.sywyar.pixivdownload.plugin.api.database.migration.MigrationSchema schema,
            boolean completeSchema) throws java.sql.SQLException {
        var transaction = target.beginToolTransaction(connection);
        Throwable failure = null;
        try {
            target.applySchema(connection, schema, false);
            var expected = top.sywyar.pixivdownload.plugin.api.database.migration.jdbc.JdbcMigrationSupport.physical(schema);
            var comparison = completeSchema ? DatabaseSchemaInspector.compare(connection, target, expected)
                    : DatabaseSchemaInspector.compareTables(connection, target, expected, expected.tables().keySet());
            requireCompatible(comparison);
            transaction.commit();
        } catch (java.sql.SQLException | RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            transaction.finish(failure);
        }
    }

    public static DatabaseInitializer offline(java.sql.Connection connection, DatabaseTarget target,
            List<SchemaContribution> contributions, ManagedDatabaseSchema.DatabaseSchema schema) {
        var source = new org.springframework.jdbc.datasource.SingleConnectionDataSource(connection, true);
        var bundle = new org.springframework.context.support.ResourceBundleMessageSource();
        bundle.setBasename("i18n/messages");
        bundle.setDefaultEncoding("UTF-8");
        return new DatabaseInitializer(target, new JdbcTemplate(source), contributions, schema,
                new AppMessages(bundle), event -> {});
    }

    @PostConstruct
    public void initialize() {
        if (isUnavailable()) return;
        var transaction = new TransactionTemplate(
                new DataSourceTransactionManager(Objects.requireNonNull(jdbcTemplate.getDataSource())));
        transaction.executeWithoutResult(status -> {
            jdbcTemplate.execute((ConnectionCallback<Void>) connection -> {
                target.prepareTransaction(connection, false);
                return null;
            });
            applySchema(contributions, mergedSchema);
            var comparison = jdbcTemplate.execute(
                    (ConnectionCallback<DatabaseSchemaInspector.SchemaComparison>) connection ->
                            DatabaseSchemaInspector.compare(connection, target, mergedSchema));
            if (comparison == null || !comparison.requiredStructure().matches()) {
                throw new IllegalStateException(messages.getForLog("core.db.schema-mismatch",
                        comparison == null ? "" : comparison.requiredStructure().summaryForLog(12)));
            }
            hasUndeclaredStorage = comparison.details().stream().anyMatch(difference -> switch (difference.kind()) {
                case UNMANAGED_TABLE, UNMANAGED_COLUMN -> true;
                default -> false;
            });
            logAdditions(comparison);
        });
        eventPublisher.publishEvent(new DatabaseReadyEvent());
    }

    private static void requireCompatible(DatabaseSchemaInspector.SchemaComparison comparison) throws java.sql.SQLException {
        if (!comparison.requiredStructure().matches()) {
            throw new java.sql.SQLException("STORAGE_SCHEMA_MISMATCH: " + comparison.requiredStructure().summaryForLog(12), "0A000");
        }
        logAdditions(comparison);
    }

    private static void logAdditions(DatabaseSchemaInspector.SchemaComparison comparison) {
        if (!comparison.matches() && log.isWarnEnabled()) log.warn(top.sywyar.pixivdownload.i18n.MessageBundles.getForLog(
                "core.db.log.additional-schema-preserved", comparison.summaryForLog(12)));
    }

    /** 不可用不等于空库，缺席时不发布就绪事件。 */
    public boolean isUnavailable() {
        return !target.available() || top.sywyar.pixivdownload.core.db.UnavailableDataSource.isUnavailable(jdbcTemplate.getDataSource());
    }

    /** 启动修复工具可安全补齐现存结构，并从结果和后续检查观察未能补齐的列。 */
    public synchronized SchemaApplyResult applySchema(List<SchemaContribution> contributions,
            ManagedDatabaseSchema.DatabaseSchema schema) {
        return applySchema(contributions, schema, Set.of(), false);
    }

    /** 运行期 owner 声明仅在同一事务核验成功后才可发布 registry 快照。 */
    public synchronized SchemaApplyResult applyRuntimeOwnerSchema(List<SchemaContribution> contributions,
            ManagedDatabaseSchema.DatabaseSchema schema, Set<String> ownerTableNames) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("runtime owner schema must be applied inside an active transaction");
        }
        return applySchema(contributions, schema, ownerTableNames, true);
    }

    private SchemaApplyResult applySchema(List<SchemaContribution> contributions,
            ManagedDatabaseSchema.DatabaseSchema schema, Set<String> ownerTableNames, boolean strict) {
        Objects.requireNonNull(contributions);
        Objects.requireNonNull(schema);
        Objects.requireNonNull(ownerTableNames);
        var declaration = CoreMigrationSchema.create(contributions, schema, false);
        var result = jdbcTemplate.execute((ConnectionCallback<top.sywyar.pixivdownload.plugin.api.database.DatabaseConnectionTarget.SchemaApplyResult>) connection -> {
            try {
                return target.applySchema(connection, declaration, strict);
            } catch (java.sql.SQLException failure) {
                if ("0A000".equals(failure.getSQLState())) {
                    throw new IllegalStateException(messages.getForLog("core.db.schema-mismatch", failure.getMessage()));
                }
                throw failure;
            }
        });
        Objects.requireNonNull(result);
        for (String skipped : result.skippedColumns()) {
            String[] parts = skipped.split("\\.", 2);
            log.warn(messages.getForLog("core.db.log.add-column-skipped", parts[0], parts[1]));
        }
        if (strict) {
            var comparison = jdbcTemplate.execute((ConnectionCallback<DatabaseSchemaInspector.SchemaComparison>) connection ->
                    DatabaseSchemaInspector.compareTables(connection, target, schema, ownerTableNames));
            if (comparison == null || !comparison.matches()) {
                throw new IllegalStateException("runtime owner schema does not match the physical database:\n"
                        + (comparison == null ? "schema comparison returned no result" : comparison.summaryForLog(12)));
            }
        }
        log.info(messages.getForLog("core.db.log.schema-initialized", schema.tables().size(), result.createdTables(),
                result.addedColumns(), result.createdIndexes()));
        return new SchemaApplyResult(result.createdTables(), result.addedColumns(), result.createdIndexes());
    }

    public record SchemaApplyResult(int createdTables, int addedColumns, int createdIndexes) {}
}
