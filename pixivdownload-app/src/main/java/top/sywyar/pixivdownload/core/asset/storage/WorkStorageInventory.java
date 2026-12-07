package top.sywyar.pixivdownload.core.asset.storage;

import org.springframework.stereotype.Repository;
import top.sywyar.pixivdownload.core.appconfig.DownloadConfig;
import top.sywyar.pixivdownload.core.db.MainDatabase;
import top.sywyar.pixivdownload.core.db.PixivDatabase;
import top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixCodec;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.plugin.api.storage.relational.Query;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.*;
import static top.sywyar.pixivdownload.plugin.api.storage.relational.Expression.Operator.*;

/** 从主库的作品登记枚举迁移单元，保留逻辑路径与逐页事实。 */
@Repository
class WorkStorageInventory {
    enum Kind {
        ARTWORK("artworks", "artwork_id"), NOVEL("novels", "novel_id"),
        PARTIAL("artwork_partial_downloads", "artwork_id"), SERIES("novel_series", "series_id"),
        MANGA_SERIES("manga_series", "series_id");

        final String table, id;
        Kind(String table, String id) { this.table = table; this.id = id; }
    }

    private final MainDatabase database;
    private final PixivDatabase artworks;
    private final PathPrefixCodec paths;
    private final DownloadConfig config;

    WorkStorageInventory(MainDatabase database, PixivDatabase artworks, PathPrefixCodec paths, DownloadConfig config) {
        this.database = database;
        this.artworks = artworks;
        this.paths = paths;
        this.config = config;
    }

    List<Long> ids(Kind kind, long after, int limit) {
        var id = column(kind.table, kind.id);
        var where = call(GREATER, id, value(after));
        if (kind == Kind.ARTWORK || kind == Kind.NOVEL)
            where = call(AND, where, call(EQUAL, column(kind.table, "deleted"), value(0)));
        if (kind == Kind.SERIES || kind == Kind.MANGA_SERIES)
            where = call(AND, where, call(NOT_EQUAL, column(kind.table, "cover_ext"), value("")));
        var query = new Query(kind.table, Map.of("id", id), where, List.of(),
                List.of(new Query.Order(id, false, false)), limit, 0);
        return database.read(s -> s.query(query)).stream().map(row -> ((Number) row.get("id")).longValue()).toList();
    }

    List<Path> partialFiles(long id) throws IOException {
        var partial = artworks.partialArtwork(id);
        if (partial == null) return List.of();
        var files = new ArrayList<Path>();
        Path folder = Path.of(partial.folder());
        if (!folder.equals(folder.normalize()) || folder.getParent() == null
                || folder.equals(Path.of(config.getRootFolder()).toAbsolutePath().normalize()))
            throw new IOException("Invalid partial artwork directory");
        for (var page : partial.media().entrySet()) {
            String base = partial.baseNames().get(page.getKey());
            var media = page.getValue();
            for (String extension : media.extensions()) files.add(folder.resolve(base + "." + extension));
            if (media.thumbnailOwned()) files.add(folder.resolve(base + "_thumb.jpg"));
            if (media.extensions().contains("zip")) files.add(folder.resolve(base + ".frames.properties"));
        }
        return List.copyOf(files);
    }

    List<Path> seriesFiles(Kind kind, long id) {
        if (kind != Kind.SERIES && kind != Kind.MANGA_SERIES) throw new IllegalArgumentException("Expected a series");
        var query = new Query(kind.table, Map.of("folder", column(kind.table, "cover_folder"),
                "extension", column(kind.table, "cover_ext")), call(EQUAL, column(kind.table, kind.id), value(id)),
                List.of(), List.of(), 1, 0);
        var rows = database.read(s -> s.query(query));
        if (rows.isEmpty() || !(rows.getFirst().get("extension") instanceof String extension) || extension.isBlank()) return List.of();
        var type = kind == Kind.SERIES ? WorkType.NOVEL : WorkType.ARTWORK;
        var folder = SeriesCoverFiles.folder(type, id, paths.resolve((String) rows.getFirst().get("folder")), config.getRootFolder());
        return List.of(SeriesCoverFiles.file(folder, extension));
    }

    /** 用选页下载时登记的页面指纹核对本次已暂存的字节。 */
    void verifyPartial(long id, Map<Path, String> staged) throws IOException {
        var partial = artworks.partialArtwork(id);
        if (partial == null) throw new IOException("STORAGE_INCOMPLETE_WORK");
        Path directory = Path.of(partial.folder());
        for (var page : partial.media().entrySet()) {
            int index = page.getKey();
            var media = page.getValue();
            String[] stamps = partial.fingerprints().getOrDefault(index, "").split(",", -1);
            int formats = media.extensions().size();
            if (stamps.length != formats && !(media.thumbnailOwned() && stamps.length == formats + 1))
                throw new IOException("STORAGE_INCOMPLETE_WORK");
            String base = partial.baseNames().get(index);
            for (int i = 0; i < stamps.length; i++) {
                var suffix = i == formats ? "_thumb.jpg" : "." + media.extensions().get(i);
                String hash = staged.get(directory.resolve(base + suffix));
                if (hash == null) continue;
                String stamp = stamps[i];
                int separator = stamp.indexOf(':');
                if (separator <= 0 || stamp.startsWith("0:") || !hash.equals(stamp.substring(separator + 1)))
                    throw new IOException("STORAGE_CHECKSUM_MISMATCH");
            }
        }
    }
}
