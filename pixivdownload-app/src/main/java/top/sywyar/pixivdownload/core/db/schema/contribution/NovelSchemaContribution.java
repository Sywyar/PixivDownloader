package top.sywyar.pixivdownload.core.db.schema.contribution;

import top.sywyar.pixivdownload.plugin.api.schema.PathColumnSpec;
import top.sywyar.pixivdownload.plugin.api.schema.SchemaContribution;
import top.sywyar.pixivdownload.plugin.api.schema.TableSpec;

import java.util.List;

import static top.sywyar.pixivdownload.core.db.schema.SchemaSpecs.autoIncrementPrimaryKey;
import static top.sywyar.pixivdownload.core.db.schema.SchemaSpecs.column;
import static top.sywyar.pixivdownload.core.db.schema.SchemaSpecs.explicitIndex;
import static top.sywyar.pixivdownload.core.db.schema.SchemaSpecs.uniqueConstraint;

/**
 * 小说域受管 schema 的 contribution 声明（小说主表、系列、标签/收藏夹关联、内嵌插图、
 * 译文、名词映射表、AI 朗读花名册与脚本）。小说正文 {@code raw_content} 是需要在插件
 * 停用或卸载后继续保留的长期事实数据，因此宿主以注册中心捕获的 core 身份登记其 schema 生命周期 owner。
 * 这不改变业务持久化模型的归属：完整小说行、正文读取与完整系列行由小说插件自己的
 * {@code NovelMapper}/{@code NovelDatabase} 拥有；宿主只保留跨作品查询所需的窄投影。
 * FTS 虚拟表 {@code novels_fts} 及其影子表不入受管 schema。
 */
public final class NovelSchemaContribution {

    public static final SchemaContribution CONTRIBUTION = createContribution();

    private NovelSchemaContribution() {}

    private static SchemaContribution createContribution() {
        List<TableSpec> tables = List.of(
                new TableSpec(
                        "novels",
                        List.of(
                                column("novel_id", "INTEGER", false, null, 1),
                                column("title", "TEXT", true, null, 0),
                                column("folder", "TEXT", true, null, 0),
                                column("count", "INTEGER", true, null, 0),
                                column("extensions", "TEXT", true, null, 0),
                                column("time", "INTEGER", true, null, 0),
                                column("R18", "INTEGER", false, null, 0),
                                column("is_ai", "INTEGER", false, null, 0),
                                column("author_id", "INTEGER", false, null, 0),
                                column("description", "TEXT", false, null, 0),
                                column("file_name", "INTEGER", true, "1", 0),
                                column("file_author_name_id", "INTEGER", false, null, 0),
                                column("series_id", "INTEGER", false, null, 0),
                                column("series_order", "INTEGER", false, null, 0),
                                column("word_count", "INTEGER", false, null, 0),
                                column("text_length", "INTEGER", false, null, 0),
                                column("reading_time_seconds", "INTEGER", false, null, 0),
                                column("page_count", "INTEGER", false, null, 0),
                                column("is_original", "INTEGER", false, null, 0),
                                column("x_language", "TEXT", false, null, 0),
                                column("raw_content", "TEXT", false, null, 0),
                                column("cover_ext", "TEXT", false, null, 0),
                        column("file_base_name", "TEXT", false, null, 0),
                                column("deleted", "INTEGER", true, "0", 0),
                                column("upload_time", "INTEGER", false, null, 0),
                                column("source_upload_time", "INTEGER", false, null, 0),
                                column("time_projection_version", "INTEGER", true, "0", 0),
                                column("tags_known_empty", "INTEGER", true, "0", 0),
                                column("create_time", "INTEGER", false, null, 0),
                                column("update_time", "INTEGER", false, null, 0),
                                column("reupload_time", "INTEGER", false, null, 0),
                                column("file_name_max_length", "INTEGER", true, "180", 0),
                                column("metadata_json", "TEXT", false, null, 0)
                        ),
                        List.of(
                                uniqueConstraint("time"),
                                explicitIndex("idx_novels_author_id", false, "author_id"),
                                explicitIndex("idx_novels_series_order", false, "series_id", "series_order"),
                                explicitIndex("idx_novels_upload_time", false, "upload_time", "novel_id"),
                                explicitIndex("idx_novels_source_upload_time", false, "source_upload_time", "novel_id"),
                                explicitIndex("idx_novels_create_time", false, "create_time", "novel_id"),
                                explicitIndex("idx_novels_update_time", false, "update_time", "novel_id"),
                                explicitIndex("idx_novels_reupload_time", false, "reupload_time", "novel_id")
                        )
                ),
                new TableSpec(
                        "novel_series",
                        List.of(
                                column("series_id", "INTEGER", false, null, 1),
                                column("title", "TEXT", true, null, 0),
                                column("author_id", "INTEGER", false, null, 0),
                                column("updated_time", "INTEGER", true, null, 0),
                                column("description", "TEXT", false, null, 0),
                                column("cover_ext", "TEXT", false, null, 0),
                                column("cover_folder", "TEXT", false, null, 0)
                        ),
                        List.of()
                ),
                new TableSpec(
                        "novel_tags",
                        List.of(
                                column("novel_id", "INTEGER", true, null, 1),
                                column("tag_id", "INTEGER", true, null, 2)
                        ),
                        List.of(
                                explicitIndex("idx_novel_tags_tag_id", false, "tag_id")
                        )
                ),
                new TableSpec(
                        "novel_series_tags",
                        List.of(
                                column("series_id", "INTEGER", true, null, 1),
                                column("tag_id", "INTEGER", true, null, 2)
                        ),
                        List.of(
                                explicitIndex("idx_novel_series_tags_tag_id", false, "tag_id")
                        )
                ),
                new TableSpec(
                        "novel_collections",
                        List.of(
                                column("collection_id", "INTEGER", true, null, 1),
                                column("novel_id", "INTEGER", true, null, 2),
                                column("added_time", "INTEGER", true, null, 0)
                        ),
                        List.of(
                                explicitIndex("idx_novel_collections_novel", false, "novel_id")
                        )
                ),
                new TableSpec(
                        "novel_images",
                        List.of(
                                column("novel_id", "INTEGER", true, null, 1),
                                column("image_id", "TEXT", true, null, 2),
                                column("ext", "TEXT", true, null, 0)
                        ),
                        List.of()
                ),
                new TableSpec(
                        "novel_translations",
                        List.of(
                                column("novel_id", "INTEGER", true, null, 1),
                                column("lang_code", "TEXT", true, null, 2),
                                column("raw_content", "TEXT", true, null, 0),
                                column("title", "TEXT", false, null, 0),
                                column("description", "TEXT", false, null, 0),
                                column("created_time", "INTEGER", true, null, 0),
                                column("engine", "TEXT", true, "'unknown'", 3)
                        ),
                        List.of()
                ).withPreviousPrimaryKey(List.of("novel_id", "lang_code")),
                new TableSpec(
                        "novel_series_title_translations",
                        List.of(
                                column("series_id", "INTEGER", true, null, 1),
                                column("lang_code", "TEXT", true, null, 2),
                                column("title", "TEXT", true, null, 0),
                                column("description", "TEXT", false, null, 0),
                                column("created_time", "INTEGER", true, null, 0),
                                column("engine", "TEXT", true, "'unknown'", 3)
                        ),
                        List.of()
                ).withPreviousPrimaryKey(List.of("series_id", "lang_code")),
                new TableSpec(
                        "novel_glossaries",
                        List.of(
                                autoIncrementPrimaryKey("id"),
                                column("name", "TEXT", true, null, 0),
                                column("series_id", "INTEGER", false, null, 0),
                                column("novel_id", "INTEGER", false, null, 0),
                                column("created_time", "INTEGER", true, null, 0),
                                column("updated_time", "INTEGER", true, null, 0)
                        ),
                        List.of(
                                explicitIndex("idx_novel_glossaries_series", false, "series_id"),
                                explicitIndex("idx_novel_glossaries_novel", false, "novel_id")
                        )
                ),
                new TableSpec(
                        "novel_glossary_entries",
                        List.of(
                                column("glossary_id", "INTEGER", true, null, 1),
                                column("source", "TEXT", true, null, 2),
                                column("lang_code", "TEXT", true, null, 3),
                                column("target", "TEXT", true, null, 0),
                                column("created_time", "INTEGER", true, null, 0)
                        ),
                        List.of()
                ),
                new TableSpec(
                        "novel_narration_casts",
                        List.of(
                                autoIncrementPrimaryKey("id"),
                                column("name", "TEXT", true, null, 0),
                                column("series_id", "INTEGER", false, null, 0),
                                column("novel_id", "INTEGER", false, null, 0),
                                column("created_time", "INTEGER", true, null, 0),
                                column("updated_time", "INTEGER", true, null, 0)
                        ),
                        List.of(
                                explicitIndex("idx_novel_narration_casts_series", false, "series_id"),
                                explicitIndex("idx_novel_narration_casts_novel", false, "novel_id")
                        )
                ),
                new TableSpec(
                        "novel_narration_voices",
                        List.of(
                                column("cast_id", "INTEGER", true, null, 1),
                                column("character_id", "INTEGER", true, null, 2),
                                column("name", "TEXT", true, null, 0),
                                column("gender", "TEXT", false, null, 0),
                                column("age", "TEXT", false, null, 0),
                                column("control_instruction", "TEXT", true, null, 0),
                                column("edited_by_user", "INTEGER", true, "0", 0),
                                column("ref_audio_ext", "TEXT", false, null, 0),
                                column("ref_audio_text", "TEXT", false, null, 0),
                                column("ref_audio_source", "TEXT", false, null, 0),
                                column("ref_audio_time", "INTEGER", false, null, 0),
                                column("created_time", "INTEGER", true, null, 0)
                        ),
                        List.of()
                ),
                new TableSpec(
                        "novel_narration_scripts",
                        List.of(
                                column("novel_id", "INTEGER", true, null, 1),
                                column("lang", "TEXT", true, null, 2),
                                column("cast_id", "INTEGER", true, null, 0),
                                column("segment_size", "INTEGER", true, null, 0),
                                column("analyzed_time", "INTEGER", true, null, 0),
                                column("script_json", "TEXT", true, null, 0)
                        ),
                        List.of()
                )
        );

        List<PathColumnSpec> pathColumns = List.of(
                new PathColumnSpec("novels", "novel_id", List.of("folder")),
                new PathColumnSpec("novel_series", "series_id", List.of("cover_folder"))
        );

        return new SchemaContribution(tables, List.of(), pathColumns,
                new SchemaContribution.SharedAccess("pixiv-novels", false));
    }
}
