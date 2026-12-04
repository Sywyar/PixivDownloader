package top.sywyar.pixivdownload.tools;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.core.JacksonException;
import top.sywyar.pixivdownload.core.db.DatabaseTarget;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.db.schema.DatabaseInitializer;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import top.sywyar.pixivdownload.plugin.api.storage.relational.*;
import top.sywyar.pixivdownload.core.db.schema.CoreMigrationSchema;
import top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.Operator.*;

/**
 * 管理作品回填工具的主库连接、候选查询与元数据写入。
 */
final class ArtworksBackFillDatabase implements AutoCloseable {
    private static final top.sywyar.pixivdownload.core.metadata.sidecar.WorkMetaCurator METADATA =
            new top.sywyar.pixivdownload.core.metadata.sidecar.WorkMetaCurator(JsonMapper.builderWithJackson2Defaults().build());

    private static final top.sywyar.pixivdownload.plugin.api.database.migration.MigrationSchema SCHEMA =
            backfillSchema();

    private static top.sywyar.pixivdownload.plugin.api.database.migration.MigrationSchema backfillSchema() {
        var tables = java.util.Set.of("artworks", "authors", "tags", "artwork_tags", "manga_series", "path_prefixes", "novels", "novel_tags", "novel_series");
        var declared = CoreMigrationSchema.create(DatabaseSchemaRegistry.forBuiltInPlugins(), true);
        return new top.sywyar.pixivdownload.plugin.api.database.migration.MigrationSchema(
                declared.formatVersion(), declared.tables().stream().filter(table -> tables.contains(table.name())).toList(),
                List.of(), List.of());
    }
    private final Connection connection;
    private final DatabaseTarget target;

    private ArtworksBackFillDatabase(Connection connection, DatabaseTarget target) {
        this.connection = connection;
        this.target = target;
    }

    static ArtworksBackFillDatabase open(DatabaseTarget target) throws SQLException {
        return prepare(target.openConnection(), target);
    }

    static ArtworksBackFillDatabase open(DataSource dataSource, DatabaseTarget target) throws SQLException {
        return prepare(borrowConnection(dataSource, target), target);
    }

    /** 在线启动检查只借用已初始化的库，不重复执行结构迁移。 */
    static ArtworksBackFillDatabase openForStartupCheck(DataSource dataSource, DatabaseTarget target) throws SQLException {
        return new ArtworksBackFillDatabase(borrowConnection(dataSource, target), target);
    }

    private static Connection borrowConnection(DataSource dataSource, DatabaseTarget target) throws SQLException {
        Connection connection = dataSource.getConnection();
        try {
            target.requireConnectionTarget(connection);
        } catch (SQLException | RuntimeException | Error e) {
            try {
                connection.close();
            } catch (VirtualMachineError | ThreadDeath fatal) {
                if (fatal != e) fatal.addSuppressed(e);
                throw fatal;
            } catch (SQLException | RuntimeException | Error closeFailure) {
                if (closeFailure != e) e.addSuppressed(closeFailure);
            }
            throw e;
        }
        return connection;
    }

    private static ArtworksBackFillDatabase prepare(Connection connection, DatabaseTarget target) throws SQLException {
        try {
            ArtworksBackFillDatabase database = new ArtworksBackFillDatabase(connection, target);
            database.ensureSchema();
            return database;
        } catch (SQLException | RuntimeException | Error e) {
            try {
                connection.close();
            } catch (VirtualMachineError | ThreadDeath fatal) {
                if (fatal != e) fatal.addSuppressed(e);
                throw fatal;
            } catch (SQLException | RuntimeException | Error closeFailure) {
                if (closeFailure != e) e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    int countCandidates(int limit, ArtworksBackFillUnreachableStore unreachable) throws SQLException {
        return findCandidates(limit, unreachable).candidates().size();
    }

    /** 复核已经借出的连接租约，不新借连接或改投其它目标。 */
    void requireAvailable() throws SQLException {
        connection.getAutoCommit();
    }

    FilteredCandidates findCandidates(
            int limit,
            ArtworksBackFillUnreachableStore unreachable
    ) throws SQLException {
        return findCandidates(limit, unreachable, null);
    }

    FilteredCandidates findCandidates(int limit, ArtworksBackFillUnreachableStore unreachable, String rootFolder)
            throws SQLException {
        return findCandidates(limit, unreachable, rootFolder, false, List.of());
    }

    FilteredCandidates findCandidates(int limit, ArtworksBackFillUnreachableStore unreachable, String rootFolder, boolean automatic, List<Long> artworkIds)
            throws SQLException {
        List<Candidate> candidates = new ArrayList<>();
        int[] skippedUnreachable = {0};
        var types = artworkIds.isEmpty() ? List.of(WorkType.ARTWORK, WorkType.NOVEL) : List.of(WorkType.ARTWORK);
        for (WorkType type : types) {
            long afterId = 0;
            while (limit <= 0 || candidates.size() < limit) {
                Candidate[] localCheck = {null};
                // 先关闭候选游标，再单独读取快照；不把整批 JSON 留在查询结果或候选列表中。
                try (var session = target.storageSession(connection, SCHEMA)) {
                    Expression id = column("a", key(type));
                    Expression filter = call(GREATER, id, value(afterId));
                    if (!artworkIds.isEmpty()) {
                        var values = new ArrayList<Expression>();
                        values.add(id);
                        artworkIds.forEach(selected -> values.add(value(selected)));
                        filter = call(AND, filter, new Call(IN, values));
                    }
                    session.scan(candidateQuery(type, filter), row -> {
                        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
                        var candidate = candidateFromRow(type, row);
                        if (unreachable.blocksNetwork(candidate.workType(), candidate.artworkId(), automatic)) {
                            if (rootFolder != null) {
                                localCheck[0] = candidate;
                                return false;
                            }
                            if (unreachable.contains(candidate.workType(), candidate.artworkId())) skippedUnreachable[0]++;
                        } else candidates.add(candidate);
                        return limit <= 0 || candidates.size() < limit;
                    });
                }
                if (localCheck[0] == null) break;
                var candidate = localCheck[0];
                afterId = candidate.artworkId();
                var local = localMetadata(candidate.workType(), candidate.artworkId(), rootFolder);
                if (local != null && candidate.availableFields(local).hasMissing()) candidates.add(candidate);
                else if (unreachable.contains(candidate.workType(), candidate.artworkId())) skippedUnreachable[0]++;
            }
        }
        return new FilteredCandidates(candidates, skippedUnreachable[0]);
    }

    Candidate currentCandidate(long artworkId) throws SQLException {
        return currentCandidate(WorkType.ARTWORK, artworkId);
    }

    Candidate currentCandidate(WorkType type, long artworkId) throws SQLException {
        try (var session = target.storageSession(connection, SCHEMA)) {
            var rows = session.query(candidateQuery(type, identity("a", key(type), artworkId)));
            return rows.isEmpty() ? new Candidate(artworkId, false, false, false, false, false, false, false).withType(type)
                    : candidateFromRow(type, rows.get(0));
        }
    }

    private static String table(WorkType type) { return type == WorkType.NOVEL ? "novels" : "artworks"; }
    private static String key(WorkType type) { return type == WorkType.NOVEL ? "novel_id" : "artwork_id"; }

    private static Query candidateQuery(WorkType type, Expression filter) {
        String table = table(type), key = key(type), tagsTable = tagsTable(type), seriesTable = seriesTable(type);
        var tags = new Expression.Exists(new Query(new Query.Table(tagsTable, "t"), List.of(),
                Map.of("present", value(1)), call(EQUAL, column("t", key), column("a", key)),
                List.of(), null, List.of(), false, 1, 0));
        var fields = new LinkedHashMap<String, Expression>();
        var authorName = new Expression.Exists(new Query("authors", Map.of("present", value(1)),
                call(AND, call(EQUAL, column("authors", "author_id"), column("a", "author_id")),
                        call(NOT, call(IS_NULL, column("authors", "name")))), List.of(), List.of(), 1, 0));
        var seriesTitle = new Expression.Exists(new Query(seriesTable, Map.of("present", value(1)),
                call(AND, call(EQUAL, column(seriesTable, "series_id"), column("a", "series_id")),
                        call(NOT, call(IS_NULL, column(seriesTable, "title")))), List.of(), List.of(), 1, 0));
        for (String name : List.of("artwork_id", "author_id", "r18", "is_ai", "description", "series_id", "series_order", "source_upload_time", "time_projection_version", "title"))
            fields.put(name, column("a", name.equals("artwork_id") ? key : name));
        fields.put("has_metadata", call(NOT, call(IS_NULL, column("a", "metadata_json"))));
        var tagsKnown = call(OR, tags, call(EQUAL, column("a", "tags_known_empty"), value(1)));
        fields.put("has_tags", tagsKnown);
        fields.put("has_author_name", authorName);
        fields.put("has_series_title", seriesTitle);
        var missing = new ArrayList<Expression>();
        for (String name : List.of("author_id", "r18", "is_ai", "description", "series_id"))
            missing.add(call(IS_NULL, column("a", name)));
        missing.add(call(EQUAL, column("a", "time_projection_version"), value(0)));
        missing.add(call(AND, call(IS_NULL, column("a", "source_upload_time")),
                call(LESS, column("a", "time_projection_version"), value(2))));
        missing.add(call(NOT, tagsKnown));
        missing.add(missingTitle("a"));
        missing.add(call(IS_NULL, column("a", "metadata_json")));
        missing.add(call(AND, call(GREATER, column("a", "author_id"), value(0)), call(NOT, authorName)));
        missing.add(call(AND, call(GREATER, column("a", "series_id"), value(0)),
                call(OR, call(IS_NULL, column("a", "series_order")), call(NOT, seriesTitle))));
        return new Query(new Query.Table(table, "a"), List.of(), fields,
                call(AND, filter, call(EQUAL, column("a", "deleted"), value(0)), call(OR, missing.toArray(Expression[]::new))),
                List.of(), null, List.of(new Query.Order(column("a", key), false, true)), false, Integer.MAX_VALUE, 0);
    }

    private static Candidate candidateFromRow(WorkType type, Map<String, Object> row) {
        long id = (Long) row.get("artwork_id");
        Long authorId = (Long) row.get("author_id"), seriesId = (Long) row.get("series_id");
        boolean nameMissing = !Long.valueOf(1).equals(row.get("has_author_name"));
        boolean orderMissing = seriesId == null || (seriesId > 0 && row.get("series_order") == null);
        boolean titleMissing = seriesId == null || (seriesId > 0 && !Long.valueOf(1).equals(row.get("has_series_title")));
        return new Candidate(id, authorId == null || (authorId > 0 && nameMissing), row.get("r18") == null,
                row.get("is_ai") == null, row.get("description") == null,
                Long.valueOf(0).equals(row.get("has_tags")), seriesId == null || orderMissing || titleMissing,
                row.get("source_upload_time") == null && ((Long) row.get("time_projection_version")) < 2, authorId, seriesId, nameMissing, orderMissing, titleMissing).withType(type)
                .withDetails(row.get("title") == null || row.get("title").toString().isBlank(),
                        !Long.valueOf(1).equals(row.get("has_metadata")))
                .withTimeProjection(Long.valueOf(0).equals(row.get("time_projection_version")));
    }

    UpdateResult applyUpdates(
            Candidate candidate,
            ArtworksBackFillPixivClient.LookupResult result,
            boolean updateAuthor,
            boolean updateR18,
            boolean updateAi,
            boolean updateDescription,
            boolean updateTags,
            boolean updateSeries
    ) throws SQLException {
        return applyUpdates(candidate, result, updateAuthor, updateR18, updateAi, updateDescription, updateTags, updateSeries, false);
    }

    record UpdateResult(boolean author, boolean r18, boolean ai, boolean description, boolean tags,
                        boolean series, boolean uploadTime, boolean details) {
        UpdateResult(boolean author, boolean r18, boolean ai, boolean description, boolean tags, boolean series, boolean uploadTime) {
            this(author, r18, ai, description, tags, series, uploadTime, false);
        }
    }

    /** 返回各字段组的实际补入结果；所有字段只补缺失。 */
    UpdateResult applyUpdates(Candidate candidate, ArtworksBackFillPixivClient.LookupResult result,
            boolean updateAuthor, boolean updateR18, boolean updateAi, boolean updateDescription,
            boolean updateTags, boolean updateSeries, boolean updateUploadTime) throws SQLException {
        var transaction = target.beginToolTransaction(connection);
        Throwable failure = null;
        try {
            var applied = applyUpdatesInTransaction(candidate, result, updateAuthor, updateR18, updateAi,
                    updateDescription, updateTags, updateSeries, updateUploadTime);
            transaction.commit();
            return applied;
        } catch (SQLException | RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            transaction.finish(failure);
        }
    }

    private UpdateResult applyUpdatesInTransaction(Candidate candidate, ArtworksBackFillPixivClient.LookupResult result,
            boolean updateAuthor, boolean updateR18, boolean updateAi, boolean updateDescription,
            boolean updateTags, boolean updateSeries, boolean updateUploadTime) throws SQLException {
        String table = table(candidate.workType()), key = key(candidate.workType());
        String tagsTable = tagsTable(candidate.workType()), seriesTable = seriesTable(candidate.workType());
        try (var session = target.storageSession(connection, SCHEMA)) {
            var alive = call(AND, identity(table, key, candidate.artworkId()),
                    call(EQUAL, column(table, "deleted"), value(0)));
            // 同一写事务锁住仍有效的主记录，保护后续作者、系列和标签关联。
            if (session.update(table, Map.of(key, column(table, key)), alive) == 0)
                return new UpdateResult(false, false, false, false, false, false, false);
            boolean r18Written = updateR18 && fillColumn(session, table, "r18", result.xRestrict, alive);
            boolean aiWritten = updateAi && fillColumn(session, table, "is_ai", result.isAi ? 1 : 0, alive);
            boolean descriptionWritten = updateDescription && fillColumn(session, table, "description",
                    top.sywyar.pixivdownload.core.pixiv.PixivDescriptionHtml.normalizeLinks(result.description), alive);
            boolean uploadTimeWritten = updateUploadTime && fillColumn(session, table, "source_upload_time", result.uploadTime, alive);
            boolean authorWritten = false;
            if (updateAuthor) {
                authorWritten = session.update(table, Map.of("author_id", value(result.authorId)),
                        call(AND, alive, call(IS_NULL, column(table, "author_id")))) > 0;
                var sameAuthor = call(AND, alive, call(EQUAL, column(table, "author_id"), value(result.authorId)));
                if (result.authorId > 0 && result.authorName != null
                        && session.query(Query.count(table, sameAuthor)).get(0).get("count").equals(1L))
                    authorWritten = upsertAuthor(session, result.authorId, result.authorName) || authorWritten;
            }
            boolean tagsWritten = false;
            if (updateTags && result.tags != null && session.query(Query.count(tagsTable,
                    identity(tagsTable, key, candidate.artworkId()))).get(0).get("count").equals(0L)) {
                tagsWritten = result.tags.isEmpty()
                        ? session.update(table, Map.of("tags_known_empty", value(1)),
                                call(AND, alive, call(EQUAL, column(table, "tags_known_empty"), value(0)))) > 0
                        : saveTags(session, candidate.workType(), candidate.artworkId(), result.tags);
            }
            boolean seriesWritten = false;
            if (updateSeries) {
                var seriesChanges = new LinkedHashMap<String, Expression>();
                seriesChanges.put("series_id", call(COALESCE, column(table, "series_id"), value(result.seriesId)));
                var missing = call(IS_NULL, column(table, "series_id"));
                if (result.seriesOrder != null) {
                    seriesChanges.put("series_order", call(COALESCE, column(table, "series_order"), value(result.seriesOrder)));
                    missing = call(OR, missing, call(IS_NULL, column(table, "series_order")));
                }
                // 身份条件与章节顺序同语句生效；命中后由同一写事务保护关联资料。
                seriesWritten = session.update(table, seriesChanges, call(AND, alive, missing,
                        call(OR, call(IS_NULL, column(table, "series_id")),
                                call(EQUAL, column(table, "series_id"), value(result.seriesId))))) > 0;
                var sameSeries = call(AND, alive, call(EQUAL, column(table, "series_id"), value(result.seriesId)));
                if (result.seriesId > 0 && result.seriesTitle != null
                        && session.query(Query.count(table, sameSeries)).get(0).get("count").equals(1L))
                    seriesWritten = upsertSeries(session, seriesTable, result.seriesId, result.seriesTitle,
                            result.authorId > 0 ? result.authorId : null) || seriesWritten;
            }
            boolean detailsWritten = fillDetails(session, candidate, result, alive);
            return new UpdateResult(authorWritten, r18Written, aiWritten, descriptionWritten, tagsWritten, seriesWritten, uploadTimeWritten, detailsWritten);
        }
    }

    private static String tagsTable(WorkType type) { return type == WorkType.NOVEL ? "novel_tags" : "artwork_tags"; }
    private static String seriesTable(WorkType type) { return type == WorkType.NOVEL ? "novel_series" : "manga_series"; }
    private static Expression missingTitle(String table) {
        return call(OR, call(IS_NULL, column(table, "title")), call(EQUAL, call(TRIM, column(table, "title")), value("")));
    }
    private static boolean validTitle(long id, String title) {
        return title != null && title.length() <= 1000
                && top.sywyar.pixivdownload.core.metadata.ArtworkMetadataQuality.isMeaningfulTitle(id, title);
    }
    private static boolean fillDetails(DatabaseSession session, Candidate candidate,
            ArtworksBackFillPixivClient.LookupResult result, Expression alive) throws SQLException {
        String table = table(candidate.workType());
        boolean written = false;
        if (validTitle(candidate.artworkId(), result.title))
            written = session.update(table, Map.of("title", value(result.title)), call(AND, alive, missingTitle(table))) > 0;
        var meta = result.metadata;
        if (meta != null && meta.hasDocument()) {
            // 快照与查询列共用本次事务；只补缺口，不覆盖并发下载取得的资料。
            METADATA.restore(candidate.workType(), candidate.artworkId(), meta.document());
            written = fillColumn(session, table, "metadata_json", meta.document().toString(), alive) || written;
            if (meta.isOriginal() != null)
                written = fillColumn(session, table, "is_original", meta.isOriginal() ? 1 : 0, alive) || written;
        }
        if (meta != null) {
            if (meta.createTime() != null) written = fillColumn(session, table, "create_time", meta.createTime(), alive) || written;
            if (meta.updateTime() != null) written = fillColumn(session, table, "update_time", meta.updateTime(), alive) || written;
            if (meta.reuploadTime() != null) written = fillColumn(session, table, "reupload_time", meta.reuploadTime(), alive) || written;
            written = session.update(table, Map.of("time_projection_version", value(result.completeResponse ? 2 : 1)),
                    call(AND, alive, call(LESS, column(table, "time_projection_version"), value(result.completeResponse ? 2 : 1)))) > 0 || written;
        }
        return written;
    }

    private static boolean fillColumn(DatabaseSession session, String table, String name, Object value, Expression identity)
            throws SQLException {
        return session.update(table, Map.of(name, value(value)),
                call(AND, identity, call(IS_NULL, column(table, name)))) > 0;
    }

    void importMetadata(String rootFolder, boolean dryRun, java.util.function.Consumer<String> reporter)
            throws SQLException, InterruptedException {
        top.sywyar.pixivdownload.migration.WorkMetadataImport.run(connection, target, rootFolder, dryRun, false, false, reporter);
    }

    ArtworksBackFillPixivClient.LookupResult localMetadata(long id, String rootFolder) throws SQLException {
        return localMetadata(WorkType.ARTWORK, id, rootFolder);
    }

    ArtworksBackFillPixivClient.LookupResult localMetadata(WorkType type, long id, String rootFolder) throws SQLException {
        String table = table(type);
        try (var session = target.storageSession(connection, SCHEMA)) {
            var rows = session.query(new Query(table, Map.of("metadata_json", column(table, "metadata_json")),
                    identity(table, key(type), id), List.of(), List.of(), 1, 0));
            if (rows.isEmpty()) return null;
            try {
                var mapper = JsonMapper.builderWithJackson2Defaults().build();
                var meta = rows.get(0).get("metadata_json") == null
                        ? top.sywyar.pixivdownload.migration.WorkMetadataImport.readRegisteredSnapshot(connection, target, rootFolder, type, id)
                        : new top.sywyar.pixivdownload.core.metadata.sidecar.WorkMetaCurator(mapper)
                        .restore(type, id,
                                mapper.readTree((String) rows.get(0).get("metadata_json")));
                if (meta == null) return null;
                return ArtworksBackFillPixivClient.parsePayload(meta.document().path("raw"), meta.uploadTime(), false).withMetadata(meta);
            } catch (JacksonException | java.io.IOException | IllegalArgumentException invalid) {
                return null;
            }
        }
    }

    private void ensureSchema() throws SQLException {
        if (!target.readSchema(connection).containsKey("artworks")) throw new SQLException("DATABASE_EXISTING_MAIN_REQUIRED", "42P01");
        DatabaseInitializer.prepareOffline(connection, target, SCHEMA);
    }

    private static Expression identity(String table, String key, long id) {
        return call(EQUAL, column(table, key), value(id));
    }

    private static boolean saveTags(DatabaseSession session, WorkType type, long artworkId,
            List<ArtworksBackFillPixivClient.TagEntry> tags) throws SQLException {
        boolean written = false;
        for (var tag : tags) {
            var values = new LinkedHashMap<String, Object>();
            values.put("name", tag.name()); values.put("translated_name", tag.translatedName());
            session.insert("tags", values, new DatabaseSession.Conflict(DatabaseSession.Mode.UPDATE, List.of("name"),
                    Map.of("translated_name", call(COALESCE, column("tags", "translated_name"), new Incoming("translated_name")))));
            var rows = session.query(new Query("tags", Map.of("id", column("tags", "tag_id")),
                    call(EQUAL, column("tags", "name"), value(tag.name())), List.of(), List.of(), 1, 0));
            if (!rows.isEmpty()) written = session.insert(tagsTable(type), Map.of(key(type), artworkId, "tag_id", rows.get(0).get("id")),
                    DatabaseSession.Conflict.ignore()) > 0 || written;
        }
        return written;
    }

    private static boolean upsertSeries(DatabaseSession session, String table, long seriesId, String title, Long authorId) throws SQLException {
        long now = System.currentTimeMillis();
        var values = new LinkedHashMap<String, Object>();
        values.put("series_id", seriesId); values.put("title", title); values.put("author_id", authorId); values.put("updated_time", now);
        int inserted = session.insert(table, values, DatabaseSession.Conflict.ignore());
        var changed = call(IS_NULL, column(table, "title"));
        if (authorId != null) changed = call(OR, changed, call(IS_NULL, column(table, "author_id")));
        int updated = session.update(table, Map.of("title", call(COALESCE, column(table, "title"), value(title)),
                        "updated_time", value(now),
                        "author_id", call(COALESCE, column(table, "author_id"), value(authorId))),
                call(AND, identity(table, "series_id", seriesId), changed));
        return inserted > 0 || updated > 0;
    }

    private static boolean upsertAuthor(DatabaseSession session, long authorId, String authorName) throws SQLException {
        long now = System.currentTimeMillis();
        int inserted = session.insert("authors", Map.of("author_id", authorId, "name", authorName, "updated_time", now), DatabaseSession.Conflict.ignore());
        int updated = session.update("authors", Map.of("name", value(authorName), "updated_time", value(now)),
                call(AND, identity("authors", "author_id", authorId), call(IS_NULL, column("authors", "name"))));
        return inserted > 0 || updated > 0;
    }

    @Override
    public void close() throws SQLException {
        connection.close();
    }

    record FilteredCandidates(List<Candidate> candidates, int skippedUnreachable) {}

    record Candidate(
            long artworkId,
            boolean authorMissing,
            boolean r18Missing,
            boolean aiMissing,
            boolean descriptionMissing,
            boolean tagsMissing,
            boolean seriesMissing,
            boolean uploadTimeMissing,
            Long authorId,
            Long seriesId,
            boolean authorNameMissing,
            boolean seriesOrderMissing,
            boolean seriesTitleMissing,
            WorkType workType,
            boolean titleMissing,
            boolean metadataMissing,
            boolean timeProjectionMissing
    ) {
        Candidate(long id, boolean author, boolean r18, boolean ai, boolean description, boolean tags, boolean series, boolean uploadTime,
                  Long authorId, Long seriesId, boolean authorNameMissing, boolean seriesOrderMissing, boolean seriesTitleMissing) {
            this(id, author, r18, ai, description, tags, series, uploadTime, authorId, seriesId, authorNameMissing, seriesOrderMissing, seriesTitleMissing, WorkType.ARTWORK, false, false, false);
        }

        Candidate withType(WorkType type) {
            return new Candidate(artworkId, authorMissing, r18Missing, aiMissing, descriptionMissing, tagsMissing, seriesMissing,
                    uploadTimeMissing, authorId, seriesId, authorNameMissing, seriesOrderMissing, seriesTitleMissing, type, titleMissing, metadataMissing, timeProjectionMissing);
        }
        Candidate(long id, boolean author, boolean r18, boolean ai, boolean description, boolean tags, boolean series, boolean uploadTime) {
            this(id, author, r18, ai, description, tags, series, uploadTime, null, null, author, series, series);
        }
        Candidate(long id, boolean author, boolean r18, boolean ai, boolean description, boolean tags, boolean series) {
            this(id, author, r18, ai, description, tags, series, false);
        }
        Candidate withDetails(boolean title, boolean metadata) {
            return new Candidate(artworkId, authorMissing, r18Missing, aiMissing, descriptionMissing, tagsMissing, seriesMissing,
                    uploadTimeMissing, authorId, seriesId, authorNameMissing, seriesOrderMissing, seriesTitleMissing, workType, title, metadata, timeProjectionMissing);
        }
        Candidate withTimeProjection(boolean missing) {
            return new Candidate(artworkId, authorMissing, r18Missing, aiMissing, descriptionMissing, tagsMissing, seriesMissing,
                    uploadTimeMissing, authorId, seriesId, authorNameMissing, seriesOrderMissing, seriesTitleMissing,
                    workType, titleMissing, metadataMissing, missing);
        }
        boolean detailsMissing() { return titleMissing || metadataMissing || timeProjectionMissing; }
        boolean hasMissing() {
            return authorMissing || r18Missing || aiMissing || descriptionMissing || tagsMissing || seriesMissing || uploadTimeMissing || detailsMissing();
        }

        Candidate availableFields(ArtworksBackFillPixivClient.LookupResult result) {
            boolean author = authorMissing && result.authorId > 0
                    && (authorId == null || authorId == result.authorId)
                    && (authorId == null || (authorNameMissing && result.authorName != null));
            boolean series = seriesMissing && result.seriesKnown
                    && (seriesId == null || seriesId == result.seriesId)
                    && (seriesId == null || (seriesOrderMissing && result.seriesOrder != null)
                        || (seriesTitleMissing && result.seriesTitle != null));
            return new Candidate(artworkId, author, r18Missing && result.xRestrict != null,
                    aiMissing && result.isAi != null, descriptionMissing && result.description != null,
                    tagsMissing && result.tags != null, series,
                    uploadTimeMissing && result.uploadTime != null && result.uploadTime > 0).withType(workType)
                    .withDetails(titleMissing && validTitle(artworkId, result.title),
                            metadataMissing && result.metadata != null && result.metadata.hasDocument())
                    .withTimeProjection(result.metadata != null && (timeProjectionMissing || (uploadTimeMissing && result.completeResponse)));
        }
    }
}
