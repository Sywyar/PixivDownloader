package top.sywyar.pixivdownload.novel.db;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import top.sywyar.pixivdownload.core.db.pathprefix.StoredPathCodec;
import top.sywyar.pixivdownload.core.work.service.WorkTagCatalog;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("小说插件完整持久化行读取")
class NovelDatabaseReadProjectionTest {

    private NovelMapper mapper;
    private StoredPathCodec pathCodec;
    private NovelDatabase database;

    @BeforeEach
    void setUp() {
        mapper = mock(NovelMapper.class);
        pathCodec = mock(StoredPathCodec.class);
        database = new NovelDatabase(
                mapper,
                mock(WorkTagCatalog.class),
                pathCodec, () -> true);
    }

    @Test
    @DisplayName("单行读取保留正文、软删除与上传时间并解析存储路径")
    void getNovelPreservesPluginOwnedFieldsAndResolvesFolder() {
        NovelRecord stored = novel(42L, "{7}/novel-42", "原始正文", true, 1717000000000L);
        when(mapper.findById(42L)).thenReturn(stored);
        when(pathCodec.resolve("{7}/novel-42")).thenReturn("D:/downloads/novel-42");

        NovelRecord resolved = database.getNovel(42L);

        assertThat(resolved.folder()).isEqualTo("D:/downloads/novel-42");
        assertThat(resolved.rawContent()).isEqualTo("原始正文");
        assertThat(resolved.deleted()).isTrue();
        assertThat(resolved.uploadTime()).isEqualTo(1717000000000L);
    }

    @Test
    @DisplayName("系列章节读取保持 Mapper 顺序、过滤契约与逐行路径解析")
    void getNovelsBySeriesPreservesMapperOrderAndResolvesFolders() {
        NovelRecord first = novel(2L, "{1}/novel-2", "第二章", false, null);
        NovelRecord second = novel(1L, "{1}/novel-1", "第一章", false, null);
        when(mapper.findBySeriesId(9L)).thenReturn(List.of(first, second));
        when(pathCodec.resolve("{1}/novel-2")).thenReturn("D:/novel-2");
        when(pathCodec.resolve("{1}/novel-1")).thenReturn("D:/novel-1");

        List<NovelRecord> rows = database.getNovelsBySeriesId(9L);

        assertThat(rows).extracting(NovelRecord::novelId).containsExactly(2L, 1L);
        assertThat(rows).extracting(NovelRecord::folder).containsExactly("D:/novel-2", "D:/novel-1");
        verify(mapper).findBySeriesId(9L);
    }

    @Test
    @DisplayName("系列行读取保留插件字段并解析封面目录")
    void getSeriesPreservesFullRowAndResolvesCoverFolder() {
        NovelSeries stored = new NovelSeries(9L, "系列", 88L, 123L, "简介", "jpg", "{3}/series-9");
        when(mapper.findSeriesById(9L)).thenReturn(stored);
        when(pathCodec.resolve("{3}/series-9")).thenReturn("D:/series-9");

        NovelSeries resolved = database.getSeries(9L);

        assertThat(resolved.description()).isEqualTo("简介");
        assertThat(resolved.updatedTime()).isEqualTo(123L);
        assertThat(resolved.coverFolder()).isEqualTo("D:/series-9");
    }

    @Test
    @DisplayName("活动判重区分可用记录与不存在的记录")
    void activeLookupUsesActiveCount() {
        when(mapper.countActiveById(42L)).thenReturn(1);
        assertThat(database.hasActiveNovel(42L)).isTrue();
        when(mapper.countActiveById(42L)).thenReturn(0);
        assertThat(database.hasActiveNovel(42L)).isFalse();
    }

    @Test
    @DisplayName("缺少新资料的小说重下载保留已有快照、简介、上传时间和系列")
    void redownloadPreservesKnownMetadata() {
        var source = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
        try {
            var jdbc = new JdbcTemplate(source);
            jdbc.execute("""
                    CREATE TABLE novels (novel_id INTEGER PRIMARY KEY, title TEXT, folder TEXT, count INTEGER,
                      extensions TEXT, time INTEGER UNIQUE, r18 INTEGER, is_ai INTEGER, author_id INTEGER,
                      description TEXT, file_name INTEGER, file_author_name_id INTEGER, series_id INTEGER,
                      series_order INTEGER, word_count INTEGER, text_length INTEGER, reading_time_seconds INTEGER,
                      page_count INTEGER, is_original INTEGER, x_language TEXT, raw_content TEXT, cover_ext TEXT,
                      deleted INTEGER, file_base_name TEXT, file_name_max_length INTEGER, metadata_json TEXT,
                      source_upload_time INTEGER, create_time INTEGER, update_time INTEGER, reupload_time INTEGER)
                    """);
            var realMapper = NovelMapperTestFixture.mapper(source);
            realMapper.initializeContentSearch();
            var db = new NovelDatabase(realMapper, mock(WorkTagCatalog.class), pathCodec, () -> true);
            when(pathCodec.encode("folder")).thenReturn("folder");
            db.insertNovel(42, "title", "folder", 1, "txt", 100, 0, false, 1L, "saved",
                    1, null, 9L, 2L, null, null, null, 1, false, null, "content", null);
            jdbc.update("UPDATE novels SET metadata_json='{}', source_upload_time=1234 WHERE novel_id=42");
            for (String description : new String[]{null, ""}) {
                db.insertNovel(42, "title", "folder", 1, "txt", 100, 0, false, 1L, description,
                        1, null, null, null, null, null, null, 1, false, null, "content", null);
                assertThat(jdbc.queryForMap("SELECT description, series_id, series_order, metadata_json, source_upload_time FROM novels"))
                        .containsAllEntriesOf(Map.of("description", "saved", "series_id", 9, "series_order", 2,
                                "metadata_json", "{}", "source_upload_time", 1234));
            }
        } finally {
            source.destroy();
        }
    }

    private static NovelRecord novel(
            long id,
            String folder,
            String rawContent,
            boolean deleted,
            Long uploadTime) {
        return new NovelRecord(
                id, "小说" + id, folder, 1, "txt", 1000L + id,
                0, false, 88L, "简介", 1L, 2L, 9L, id,
                100, 200, 30, 1, true, "ja", rawContent, "jpg", deleted, uploadTime);
    }
}
