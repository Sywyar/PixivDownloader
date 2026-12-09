package top.sywyar.pixivdownload.core.db.schema.contribution;

import top.sywyar.pixivdownload.plugin.api.schema.SchemaContribution;
import top.sywyar.pixivdownload.plugin.api.schema.TableSpec;

import java.util.List;

import static top.sywyar.pixivdownload.core.db.schema.SchemaSpecs.column;
import static top.sywyar.pixivdownload.core.db.schema.SchemaSpecs.explicitIndex;
import static top.sywyar.pixivdownload.core.db.schema.SchemaSpecs.uniqueConstraint;

/**
 * 核心基础设施 schema 的 contribution 声明（路径前缀注册表）。
 * <p>
 * 其余受管表按领域拆在各自的 {@code XxxSchemaContribution} 中；按「卸载投影测试」
 * （主人插件未安装时其他部件仍需要的表归核心），现存全部长期事实表统一由
 * {@code CorePlugin.schema()} 返回，所有权由宿主使用已注册的 core 身份盖章。
 */
public final class CoreSchemaContribution {

    public static final SchemaContribution CONTRIBUTION = createContribution();

    private CoreSchemaContribution() {}

    private static SchemaContribution createContribution() {
        List<TableSpec> tables = List.of(
                new TableSpec("startup_repairs", List.of(column("repair_id", "TEXT", true, null, 1)), List.of()),
                new TableSpec("download_directories", List.of(
                        column("claim_id", "TEXT", true, null, 1),
                        column("work_type", "TEXT", true, null, 0),
                        column("work_id", "INTEGER", true, null, 0),
                        column("directory", "TEXT", true, null, 0)
                ), List.of(uniqueConstraint("directory"))),
                new TableSpec("work_storage_locations", List.of(
                        column("target_path", "TEXT", true, null, 0),
                        column("location_uri", "TEXT", true, null, 0),
                        column("object_key", "TEXT", true, null, 1),
                        column("windows_path_key", "TEXT", false, null, 0)
                ), List.of(uniqueConstraint("target_path"),
                        explicitIndex("idx_work_storage_windows_path", true, "windows_path_key"))),
                new TableSpec("work_storage_cleanup", List.of(
                        column("entry_id", "TEXT", true, null, 1),
                        column("work_kind", "TEXT", true, null, 0),
                        column("work_id", "INTEGER", true, null, 0),
                        column("logical_uri", "TEXT", true, null, 0),
                        column("source_uri", "TEXT", true, null, 0),
                        column("source_key", "TEXT", true, null, 0),
                        column("target_uri", "TEXT", true, null, 0),
                        column("target_key", "TEXT", true, null, 0),
                        column("sha256", "TEXT", true, null, 0),
                        column("logical_path", "TEXT", true, null, 0),
                        column("original_path_key", "TEXT", true, null, 0),
                        column("logical_path_key", "TEXT", true, null, 0)
                ), List.of(uniqueConstraint("logical_uri"),
                        explicitIndex("idx_work_cleanup_original_path", false, "original_path_key"),
                        explicitIndex("idx_work_cleanup_logical_path", false, "logical_path_key"))),
                new TableSpec("novel_storage_files", List.of(
                        column("novel_id", "INTEGER", true, null, 1),
                        column("relative_path", "TEXT", true, null, 2)
                ), List.of()),
                new TableSpec("file_operation_entries", List.of(
                        column("entry_id", "TEXT", true, null, 1),
                        column("operation_id", "TEXT", true, null, 0),
                        column("ordinal", "INTEGER", true, null, 0),
                        column("target_path", "TEXT", true, null, 0),
                        column("old_hash", "TEXT", false, null, 0),
                        column("new_hash", "TEXT", false, null, 0),
                        column("committed", "INTEGER", true, "0", 0)
                ), List.of(uniqueConstraint("operation_id", "ordinal"), uniqueConstraint("target_path"))),
                new TableSpec("external_work_files", List.of(
                        column("reference_id", "TEXT", true, null, 1),
                        column("work_type", "TEXT", true, null, 0),
                        column("work_id", "INTEGER", true, null, 0),
                        column("page", "INTEGER", true, null, 0),
                        column("root_path", "TEXT", true, null, 0),
                        column("file_path", "TEXT", true, null, 0),
                        column("record_time", "INTEGER", true, null, 0),
                        column("source_page", "INTEGER", false, null, 0),
                        column("parsed_metadata", "TEXT", false, null, 0)
                ), List.of(uniqueConstraint("work_type", "work_id", "page"))),
                new TableSpec(
                        "path_prefixes",
                        List.of(
                                column("id", "INTEGER", false, null, 1),
                                column("path", "TEXT", true, null, 0)
                        ),
                        List.of(
                                uniqueConstraint("path")
                        )
                )
        );

        return new SchemaContribution(tables, List.of(), List.of(
                new top.sywyar.pixivdownload.plugin.api.schema.PathColumnSpec("download_directories", "claim_id", List.of("directory")),
                new top.sywyar.pixivdownload.plugin.api.schema.PathColumnSpec("external_work_files", "reference_id", List.of("root_path", "file_path")),
                new top.sywyar.pixivdownload.plugin.api.schema.PathColumnSpec("work_storage_locations", "object_key",
                        List.of("target_path", "windows_path_key")),
                new top.sywyar.pixivdownload.plugin.api.schema.PathColumnSpec("work_storage_cleanup", "entry_id", List.of("logical_path", "logical_path_key"))));
    }
}
