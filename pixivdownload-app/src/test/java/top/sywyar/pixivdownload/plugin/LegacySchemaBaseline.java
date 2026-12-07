package top.sywyar.pixivdownload.plugin;

import top.sywyar.pixivdownload.plugin.api.database.migration.jdbc.PhysicalDatabaseSchema.ColumnSpec;
import top.sywyar.pixivdownload.plugin.api.database.migration.jdbc.PhysicalDatabaseSchema.DatabaseSchema;
import top.sywyar.pixivdownload.plugin.api.database.migration.jdbc.PhysicalDatabaseSchema.IndexOrigin;
import top.sywyar.pixivdownload.plugin.api.database.migration.jdbc.PhysicalDatabaseSchema.IndexSpec;
import top.sywyar.pixivdownload.plugin.api.database.migration.jdbc.PhysicalDatabaseSchema.TableSpec;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry;

/**
 * 对照基线：v1.13.0 周期 {@code ManagedDatabaseSchema.createSpec()} 的原文拷贝。
 * 用于断言 {@code DatabaseSchemaRegistry} 的合并结果与旧静态总表逐表逐列等价。
 */
final class LegacySchemaBaseline {

    private LegacySchemaBaseline() {}

    static DatabaseSchema spec() {
        LinkedHashMap<String, TableSpec> tables = new LinkedHashMap<>();

        tables.put("startup_repairs", new TableSpec("startup_repairs",
                List.of(column("repair_id", "TEXT", true, null, 1)), List.of()));
        tables.put("download_directories", new TableSpec("download_directories", List.of(
                column("claim_id", "TEXT", true, null, 1),
                column("work_type", "TEXT", true, null, 0),
                column("work_id", "INTEGER", true, null, 0),
                column("directory", "TEXT", true, null, 0)
        ), List.of(uniqueConstraint("directory"))));
        tables.put("work_storage_locations", new TableSpec("work_storage_locations", List.of(
                column("target_path", "TEXT", true, null, 0),
                column("location_uri", "TEXT", true, null, 0),
                column("object_key", "TEXT", true, null, 1)
        ), List.of(uniqueConstraint("target_path"))));
        tables.put("work_storage_cleanup", new TableSpec("work_storage_cleanup", List.of(
                column("entry_id", "TEXT", true, null, 1),
                column("work_kind", "TEXT", true, null, 0),
                column("work_id", "INTEGER", true, null, 0),
                column("logical_uri", "TEXT", true, null, 0),
                column("source_uri", "TEXT", true, null, 0),
                column("source_key", "TEXT", true, null, 0),
                column("target_uri", "TEXT", true, null, 0),
                column("target_key", "TEXT", true, null, 0),
                column("sha256", "TEXT", true, null, 0)
        ), List.of(uniqueConstraint("logical_uri"))));
        tables.put("file_operation_entries", new TableSpec("file_operation_entries", List.of(
                column("entry_id", "TEXT", true, null, 1),
                column("operation_id", "TEXT", true, null, 0),
                column("ordinal", "INTEGER", true, null, 0),
                column("target_path", "TEXT", true, null, 0),
                column("old_hash", "TEXT", false, null, 0),
                column("new_hash", "TEXT", false, null, 0),
                column("committed", "INTEGER", true, "0", 0)
        ), List.of(uniqueConstraint("operation_id", "ordinal"), uniqueConstraint("target_path"))));
        tables.put("external_work_files", new TableSpec("external_work_files", List.of(
                column("reference_id", "TEXT", true, null, 1),
                column("work_type", "TEXT", true, null, 0),
                column("work_id", "INTEGER", true, null, 0),
                column("page", "INTEGER", true, null, 0),
                column("root_path", "TEXT", true, null, 0),
                column("file_path", "TEXT", true, null, 0),
                column("record_time", "INTEGER", true, null, 0),
                column("source_page", "INTEGER", false, null, 0),
                column("parsed_metadata", "TEXT", false, null, 0)
        ), List.of(uniqueConstraint("work_type", "work_id", "page"))));
        tables.put("path_prefixes", new TableSpec(
                "path_prefixes",
                List.of(
                        column("id", "INTEGER", false, null, 1),
                        column("path", "TEXT", true, null, 0)
                ),
                List.of(
                        uniqueConstraint("path")
                )
        ));

        tables.put("artwork_file_names", new TableSpec("artwork_file_names", List.of(
                column("artwork_id", "INTEGER", true, null, 1),
                column("page", "INTEGER", true, null, 2),
                column("base_name", "TEXT", true, null, 0)
        ), List.of()));
        tables.put("artworks", new TableSpec(
                "artworks",
                List.of(
                        column("artwork_id", "INTEGER", false, null, 1),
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
                        column("moved", "INTEGER", false, "0", 0),
                        column("move_folder", "TEXT", false, null, 0),
                        column("move_time", "INTEGER", false, null, 0),
                        column("deleted", "INTEGER", true, "0", 0),
                        column("upload_time", "INTEGER", false, null, 0),
                                column("source_upload_time", "INTEGER", false, null, 0),
                                column("time_projection_version", "INTEGER", true, "0", 0),
                                column("tags_known_empty", "INTEGER", true, "0", 0),
                                column("create_time", "INTEGER", false, null, 0),
                                column("update_time", "INTEGER", false, null, 0),
                                column("reupload_time", "INTEGER", false, null, 0),
                        column("is_original", "INTEGER", false, null, 0),
                        column("file_name_max_length", "INTEGER", true, "180", 0),
                        column("metadata_json", "TEXT", false, null, 0)
                ),
                List.of(
                        uniqueConstraint("time"),
                        explicitIndex("idx_artworks_author_time", false, "author_id", "time"),
                        explicitIndex("idx_artworks_series_order", false, "series_id", "series_order"),
                                explicitIndex("idx_artworks_upload_time", false, "upload_time", "artwork_id"),
                                explicitIndex("idx_artworks_source_upload_time", false, "source_upload_time", "artwork_id"),
                                explicitIndex("idx_artworks_create_time", false, "create_time", "artwork_id"),
                                explicitIndex("idx_artworks_update_time", false, "update_time", "artwork_id"),
                                explicitIndex("idx_artworks_reupload_time", false, "reupload_time", "artwork_id")
                )
        ));

        tables.put("file_name_templates", new TableSpec(
                "file_name_templates",
                List.of(
                        column("id", "INTEGER", false, null, 1),
                        column("template", "TEXT", true, null, 0)
                ),
                List.of(
                        uniqueConstraint("template")
                )
        ));

        tables.put("file_author_names", new TableSpec(
                "file_author_names",
                List.of(
                        column("id", "INTEGER", false, null, 1),
                        column("name", "TEXT", true, null, 0)
                ),
                List.of(
                        uniqueConstraint("name")
                )
        ));

        tables.put("statistics", new TableSpec(
                "statistics",
                List.of(
                        column("id", "INTEGER", false, null, 1),
                        column("total_artworks", "INTEGER", false, "0", 0),
                        column("total_images", "INTEGER", false, "0", 0),
                        column("total_moved", "INTEGER", false, "0", 0),
                        column("daily_date", "TEXT", false, null, 0),
                        column("daily_completed", "INTEGER", false, "0", 0),
                        column("daily_failed", "INTEGER", false, "0", 0)
                ),
                List.of()
        ));

        tables.put("tags", new TableSpec(
                "tags",
                List.of(
                        column("tag_id", "INTEGER", false, null, 1),
                        column("name", "TEXT", true, null, 0),
                        column("translated_name", "TEXT", false, null, 0)
                ),
                List.of(
                        uniqueConstraint("name")
                )
        ));

        tables.put("artwork_tags", new TableSpec(
                "artwork_tags",
                List.of(
                        column("artwork_id", "INTEGER", true, null, 1),
                        column("tag_id", "INTEGER", true, null, 2)
                ),
                List.of(
                        explicitIndex("idx_artwork_tags_tag_id", false, "tag_id")
                )
        ));

        tables.put("authors", new TableSpec(
                "authors",
                List.of(
                        column("author_id", "INTEGER", false, null, 1),
                        column("name", "TEXT", true, null, 0),
                        column("updated_time", "INTEGER", true, null, 0)
                ),
                List.of()
        ));

        tables.put("manga_series", new TableSpec(
                "manga_series",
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
        ));

        tables.put("collections", new TableSpec(
                "collections",
                List.of(
                        column("id", "INTEGER", false, null, 1),
                        column("name", "TEXT", true, null, 0),
                        column("icon_ext", "TEXT", false, null, 0),
                        column("download_root", "TEXT", false, null, 0),
                        column("sort_order", "INTEGER", false, "0", 0),
                        column("created_time", "INTEGER", true, null, 0)
                ),
                List.of()
        ));

        tables.put("artwork_collections", new TableSpec(
                "artwork_collections",
                List.of(
                        column("collection_id", "INTEGER", true, null, 1),
                        column("artwork_id", "INTEGER", true, null, 2),
                        column("added_time", "INTEGER", true, null, 0)
                ),
                List.of(
                        explicitIndex("idx_artwork_collections_artwork", false, "artwork_id")
                )
        ));

        tables.put("artwork_partial_pages", new TableSpec("artwork_partial_pages", List.of(
                        column("artwork_id", "INTEGER", true, null, 1),
                        column("page", "INTEGER", true, null, 2),
                        column("base_name", "TEXT", true, null, 0),
                        column("original_extension", "TEXT", false, null, 0),
                        column("extensions", "TEXT", false, null, 0),
                        column("original_retained", "INTEGER", false, null, 0),
                        column("output_fingerprints", "TEXT", false, null, 0),
                        column("thumbnail_owned", "INTEGER", false, null, 0)), List.of()));
        tables.put("artwork_partial_downloads", new TableSpec("artwork_partial_downloads", List.of(
                        column("artwork_id", "INTEGER", false, null, 1),
                        column("folder", "TEXT", true, null, 0),
                        column("total_pages", "INTEGER", true, null, 0),
                        column("template", "TEXT", true, null, 0),
                        column("max_length", "INTEGER", true, null, 0),
                        column("output_settings", "TEXT", true, null, 0),
                        column("source_revision", "TEXT", false, null, 0)), List.of()));
        tables.put("artwork_media", new TableSpec(
                "artwork_media",
                List.of(
                        column("artwork_id", "INTEGER", true, null, 1),
                        column("page", "INTEGER", true, null, 2),
                        column("original_extension", "TEXT", true, null, 0),
                        column("extensions", "TEXT", true, null, 0),
                        column("original_retained", "INTEGER", true, null, 0),
                        column("thumbnail_owned", "INTEGER", false, null, 0)
                ), List.of()
        ));
        tables.put("artwork_image_hashes", new TableSpec(
                "artwork_image_hashes",
                List.of(
                        column("artwork_id", "INTEGER", true, null, 1),
                        column("page", "INTEGER", true, null, 2),
                        column("ext", "TEXT", true, null, 0),
                        column("dhash", "INTEGER", true, null, 0),
                        column("ahash", "INTEGER", false, null, 0),
                        column("created_time", "INTEGER", true, null, 0)
                ),
                List.of(
                        explicitIndex("idx_artwork_image_hashes_dhash", false, "dhash")
                )
        ));

        tables.put("guest_invite_sessions", new TableSpec(
                "guest_invite_sessions",
                List.of(
                        column("slot", "INTEGER", true, null, 1),
                        column("token_hash", "TEXT", true, null, 0),
                        column("invite_id", "INTEGER", true, null, 0),
                        column("expires", "INTEGER", true, null, 0)
                ),
                List.of(
                        uniqueConstraint("token_hash"),
                        explicitIndex("idx_guest_invite_sessions_invite", false, "invite_id"),
                        explicitIndex("idx_guest_invite_sessions_expiry", false, "expires")
                )
        ));

        tables.put("guest_invites", new TableSpec(
                "guest_invites",
                List.of(
                        column("id", "INTEGER", false, null, 1),
                        column("code", "TEXT", true, null, 0),
                        column("name", "TEXT", true, null, 0),
                        column("expire_time", "INTEGER", false, null, 0),
                        column("allow_sfw", "INTEGER", true, "1", 0),
                        column("allow_r18", "INTEGER", true, "0", 0),
                        column("allow_r18g", "INTEGER", true, "0", 0),
                        column("tag_unrestricted", "INTEGER", true, "1", 0),
                        column("author_unrestricted", "INTEGER", true, "1", 0),
                        column("novel_tag_unrestricted", "INTEGER", false, null, 0),
                        column("novel_author_unrestricted", "INTEGER", false, null, 0),
                        column("created_time", "INTEGER", true, null, 0),
                        column("paused", "INTEGER", true, "0", 0),
                        column("revoked", "INTEGER", true, "0", 0),
                        column("first_used_time", "INTEGER", false, null, 0),
                        column("last_used_time", "INTEGER", false, null, 0),
                        column("total_request_count", "INTEGER", true, "0", 0),
                        column("collection_unrestricted", "INTEGER", true, "1", 0),
                        column("collection_restricts_works", "INTEGER", true, "0", 0)
                ),
                List.of(
                        uniqueConstraint("code"),
                        explicitIndex("idx_guest_invites_code", false, "code")
                )
        ));

        tables.put("guest_invite_collections", new TableSpec(
                "guest_invite_collections",
                List.of(
                        column("invite_id", "INTEGER", true, null, 1),
                        column("collection_id", "INTEGER", true, null, 2)
                ),
                List.of(explicitIndex("idx_guest_invite_collections_collection", false, "collection_id"))
        ));

        tables.put("guest_invite_tags", new TableSpec(
                "guest_invite_tags",
                List.of(
                        column("invite_id", "INTEGER", true, null, 1),
                        column("tag_id", "INTEGER", true, null, 2)
                ),
                List.of()
        ));

        tables.put("guest_invite_authors", new TableSpec(
                "guest_invite_authors",
                List.of(
                        column("invite_id", "INTEGER", true, null, 1),
                        column("author_id", "INTEGER", true, null, 2)
                ),
                List.of()
        ));

        tables.put("guest_invite_novel_tags", new TableSpec(
                "guest_invite_novel_tags",
                List.of(
                        column("invite_id", "INTEGER", true, null, 1),
                        column("tag_id", "INTEGER", true, null, 2)
                ),
                List.of()
        ));

        tables.put("guest_invite_novel_authors", new TableSpec(
                "guest_invite_novel_authors",
                List.of(
                        column("invite_id", "INTEGER", true, null, 1),
                        column("author_id", "INTEGER", true, null, 2)
                ),
                List.of()
        ));

        tables.put("guest_invite_access_stats", new TableSpec(
                "guest_invite_access_stats",
                List.of(
                        column("invite_id", "INTEGER", true, null, 1),
                        column("bucket_hour", "INTEGER", true, null, 2),
                        column("request_count", "INTEGER", true, "0", 0)
                ),
                List.of(
                        explicitIndex("idx_guest_invite_access_stats_bucket", false, "bucket_hour")
                )
        ));

        tables.put("novels", new TableSpec(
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
        ));

        tables.put("novel_series", new TableSpec(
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
        ));

        tables.put("novel_tags", new TableSpec(
                "novel_tags",
                List.of(
                        column("novel_id", "INTEGER", true, null, 1),
                        column("tag_id", "INTEGER", true, null, 2)
                ),
                List.of(
                        explicitIndex("idx_novel_tags_tag_id", false, "tag_id")
                )
        ));

        tables.put("novel_series_tags", new TableSpec(
                "novel_series_tags",
                List.of(
                        column("series_id", "INTEGER", true, null, 1),
                        column("tag_id", "INTEGER", true, null, 2)
                ),
                List.of(
                        explicitIndex("idx_novel_series_tags_tag_id", false, "tag_id")
                )
        ));

        tables.put("novel_collections", new TableSpec(
                "novel_collections",
                List.of(
                        column("collection_id", "INTEGER", true, null, 1),
                        column("novel_id", "INTEGER", true, null, 2),
                        column("added_time", "INTEGER", true, null, 0)
                ),
                List.of(
                        explicitIndex("idx_novel_collections_novel", false, "novel_id")
                )
        ));

        tables.put("novel_storage_files", new TableSpec("novel_storage_files", List.of(
                column("novel_id", "INTEGER", true, null, 1),
                column("relative_path", "TEXT", true, null, 2)
        ), List.of()));
        tables.put("novel_images", new TableSpec(
                "novel_images",
                List.of(
                        column("novel_id", "INTEGER", true, null, 1),
                        column("image_id", "TEXT", true, null, 2),
                        column("ext", "TEXT", true, null, 0)
                ),
                List.of()
        ));

        tables.put("novel_translations", new TableSpec(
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
        ));

        tables.put("novel_series_title_translations", new TableSpec(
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
        ));

        tables.put("novel_glossaries", new TableSpec(
                "novel_glossaries",
                List.of(
                        column("id", "INTEGER", false, null, 1),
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
        ));

        tables.put("novel_glossary_entries", new TableSpec(
                "novel_glossary_entries",
                List.of(
                        column("glossary_id", "INTEGER", true, null, 1),
                        column("source", "TEXT", true, null, 2),
                        column("lang_code", "TEXT", true, null, 3),
                        column("target", "TEXT", true, null, 0),
                        column("created_time", "INTEGER", true, null, 0)
                ),
                List.of()
        ));

        tables.put("novel_narration_casts", new TableSpec(
                "novel_narration_casts",
                List.of(
                        column("id", "INTEGER", false, null, 1),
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
        ));

        tables.put("novel_narration_voices", new TableSpec(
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
        ));

        tables.put("novel_narration_scripts", new TableSpec(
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
        ));

        tables.put("download_queue_settings", new TableSpec("download_queue_settings",
                List.of(column("id", "INTEGER", true, null, 1),
                        column("concurrency", "INTEGER", true, null, 0),
                        column("interval_ms", "INTEGER", true, null, 0),
                        column("next_run", "INTEGER", true, null, 0)), List.of()));
        tables.put("download_packets", new TableSpec("download_packets",
                List.of(column("position", "INTEGER", false, null, 1),
                        column("packet_id", "TEXT", true, null, 0),
                        column("presentation_json", "TEXT", true, null, 0),
                        column("definition_json", "TEXT", true, null, 0),
                        column("state_json", "TEXT", true, null, 0)),
                List.of(explicitIndex("idx_download_packets_id", true, "packet_id"))));
        tables.put("download_packet_receipts", new TableSpec("download_packet_receipts",
                List.of(column("principal", "TEXT", true, null, 1),
                        column("request_id", "TEXT", true, null, 2),
                        column("packet_id", "TEXT", true, null, 0),
                        column("added", "INTEGER", true, null, 0),
                        column("request_hash", "TEXT", true, null, 0)),
                List.of(explicitIndex("idx_packet_receipt_packet", false, "packet_id"))));
        tables.put("download_packet_selection", new TableSpec("download_packet_selection",
                List.of(column("packet_id", "TEXT", true, null, 1),
                        column("work_type", "TEXT", true, null, 2),
                        column("work_id", "TEXT", true, null, 3),
                        column("signature", "TEXT", true, null, 0),
                        column("initial_status", "TEXT", false, null, 0),
                        column("ordinal", "INTEGER", false, null, 0)),
                List.of(explicitIndex("idx_packet_selection_work", false, "work_id", "work_type"),
                        explicitIndex("idx_packet_selection_order", true, "packet_id", "ordinal"))));
        tables.put("download_packet_items", new TableSpec("download_packet_items",
                List.of(column("packet_id", "TEXT", true, null, 1),
                        column("work_type", "TEXT", true, null, 2),
                        column("work_id", "TEXT", true, null, 3),
                        column("ordinal", "INTEGER", true, null, 0),
                        column("work_json", "TEXT", true, null, 0),
                        column("selected", "INTEGER", true, "0", 0),
                        column("item_json", "TEXT", true, null, 0),
                        column("success_time", "INTEGER", true, "0", 0),
                        column("success_signature", "TEXT", false, null, 0),
                        column("success_result_json", "TEXT", false, null, 0),
                        column("status", "TEXT", true, null, 0),
                        column("pending_json", "TEXT", false, null, 0)),
                List.of(explicitIndex("idx_packet_item_order", true, "packet_id", "ordinal"),
                        explicitIndex("idx_packet_item_work", false, "work_id", "work_type"))));

        tables.put("scheduled_tasks", new TableSpec(
                "scheduled_tasks",
                List.of(
                        column("id", "INTEGER", false, null, 1),
                        column("name", "TEXT", true, null, 0),
                        column("enabled", "INTEGER", true, "1", 0),
                        column("type", "TEXT", true, null, 0),
                        column("params_json", "TEXT", true, null, 0),
                        column("source_owner_plugin_id", "TEXT", false, null, 0),
                        column("definition_schema", "TEXT", false, null, 0),
                        column("definition_version", "INTEGER", false, null, 0),
                        column("presentation_json", "TEXT", false, null, 0),
                        column("checkpoint_schema", "TEXT", false, null, 0),
                        column("checkpoint_version", "INTEGER", false, null, 0),
                        column("checkpoint_json", "TEXT", false, null, 0),
                        column("storage_version", "INTEGER", true, "0", 0),
                        column("trigger_kind", "TEXT", true, null, 0),
                        column("interval_minutes", "INTEGER", false, null, 0),
                        column("cron_expr", "TEXT", false, null, 0),
                        column("cookie_mode", "TEXT", true, null, 0),
                        column("cookie_snapshot", "TEXT", false, null, 0),
                        column("proxy_snapshot", "TEXT", false, null, 0),
                        column("next_run_time", "INTEGER", false, null, 0),
                        column("last_run_time", "INTEGER", false, null, 0),
                        column("last_status", "TEXT", false, null, 0),
                        column("last_message", "TEXT", false, null, 0),
                        column("watermark_id", "INTEGER", false, null, 0),
                        column("run_started_time", "INTEGER", false, null, 0),
                        column("account_id", "TEXT", false, null, 0),
                        column("ack_warning_time", "INTEGER", false, null, 0),
                        column("pending_retry_armed", "INTEGER", false, "0", 0),
                        column("run_state", "TEXT", false, null, 0),
                        column("run_claim_token", "TEXT", false, null, 0),
                        column("last_outcome", "TEXT", true, "'NEVER'", 0),
                        column("outcome_code", "TEXT", false, null, 0),
                        column("outcome_message", "TEXT", false, null, 0),
                        column("suspend_reason", "TEXT", false, null, 0),
                        column("suspend_code", "TEXT", false, null, 0),
                        column("suspend_detail_json", "TEXT", false, null, 0),
                        column("state_version", "INTEGER", true, "0", 0),
                        column("created_time", "INTEGER", true, null, 0)
                ),
                List.of(
                        explicitIndex("idx_scheduled_tasks_next_run", false, "next_run_time"),
                        explicitIndex("idx_scheduled_tasks_account", false, "account_id")
                )
        ));

        tables.put("scheduled_task_pending", new TableSpec(
                "scheduled_task_pending",
                List.of(
                        column("task_id", "INTEGER", true, null, 1),
                        column("work_id", "INTEGER", true, null, 2),
                        column("reason", "TEXT", false, null, 0),
                        column("attempts", "INTEGER", false, "0", 0),
                        column("first_seen_time", "INTEGER", false, null, 0),
                        column("last_attempt_time", "INTEGER", false, null, 0)
                ),
                List.of()
        ));

        tables.put("scheduled_task_pending_work", new TableSpec(
                "scheduled_task_pending_work",
                List.of(
                        column("task_id", "INTEGER", true, null, 1),
                        column("work_type", "TEXT", true, null, 2),
                        column("work_id", "TEXT", true, null, 3),
                        column("payload_schema", "TEXT", true, null, 0),
                        column("payload_version", "INTEGER", true, null, 0),
                        column("payload_json", "TEXT", true, null, 0),
                        column("presentation_json", "TEXT", false, null, 0),
                        column("relations_json", "TEXT", true, "'[]'", 0),
                        column("reason_code", "TEXT", false, null, 0),
                        column("reason_detail_json", "TEXT", false, null, 0),
                        column("attempts", "INTEGER", true, "0", 0),
                        column("first_seen_time", "INTEGER", false, null, 0),
                        column("last_attempt_time", "INTEGER", false, null, 0)
                ),
                List.of()
        ));

        tables.put("scheduled_task_credential_candidates", new TableSpec(
                "scheduled_task_credential_candidates",
                List.of(
                        column("task_id", "INTEGER", true, null, 1),
                        column("position", "INTEGER", true, null, 2),
                        column("account_key", "TEXT", false, null, 0),
                        column("secret", "TEXT", true, null, 0)
                ),
                List.of()
        ));

        tables.put("scheduled_task_credentials", new TableSpec(
                "scheduled_task_credentials",
                List.of(
                        column("task_id", "INTEGER", true, null, 1),
                        column("policy_owner_plugin_id", "TEXT", true, null, 0),
                        column("policy_id", "TEXT", true, null, 0),
                        column("account_key", "TEXT", false, null, 0),
                        column("secret", "TEXT", false, null, 0),
                        column("secret_reference", "TEXT", false, null, 0),
                        column("policy_state_json", "TEXT", true, "'{}'", 0),
                        column("updated_time", "INTEGER", true, null, 0)
                ),
                List.of()
        ));

        return new DatabaseSchema(Map.copyOf(tables));
    }

    private static ColumnSpec column(String name,
                                     String type,
                                     boolean notNull,
                                     String defaultValue,
                                     int primaryKeyPosition) {
        return new ColumnSpec(name, type, notNull, defaultValue, primaryKeyPosition);
    }

    private static IndexSpec explicitIndex(String name, boolean unique, String... columns) {
        return new IndexSpec(name, IndexOrigin.CREATE_INDEX, unique, List.of(columns));
    }

    private static IndexSpec uniqueConstraint(String... columns) {
        return new IndexSpec(null, IndexOrigin.UNIQUE_CONSTRAINT, true, List.of(columns));
    }
}
