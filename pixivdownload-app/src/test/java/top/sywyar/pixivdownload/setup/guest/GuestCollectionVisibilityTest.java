package top.sywyar.pixivdownload.setup.guest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import top.sywyar.pixivdownload.config.http.ServerAddressProvider;
import top.sywyar.pixivdownload.core.db.PostgresTestDatabase;
import top.sywyar.pixivdownload.core.db.schema.DatabaseInitializer;
import top.sywyar.pixivdownload.core.work.model.WorkRestriction;
import top.sywyar.pixivdownload.core.metadata.artwork.GalleryRepository;
import top.sywyar.pixivdownload.core.metadata.novel.NovelGalleryRepository;
import top.sywyar.pixivdownload.core.metadata.novel.NovelMetadataRepository;
import top.sywyar.pixivdownload.core.db.pathprefix.PathPrefixCodec;
import top.sywyar.pixivdownload.core.metadata.novel.NovelWorkSearch;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.query.WorkQuery;
import top.sywyar.pixivdownload.i18n.LocalizedException;
import top.sywyar.pixivdownload.i18n.TestI18nBeans;
import top.sywyar.pixivdownload.plugin.registry.schema.DatabaseSchemaRegistry;
import top.sywyar.pixivdownload.setup.guest.dto.InviteCreateRequest;
import top.sywyar.pixivdownload.setup.guest.persistence.GuestInviteMapper;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("访客收藏夹持久化与真实数据库查询")
@org.junit.jupiter.api.Tag("postgres")
class GuestCollectionVisibilityTest {
    private DataSource source;
    private SingleConnectionDataSource sqlite;
    private PostgresTestDatabase postgres;
    private JdbcTemplate jdbc;
    private DatabaseInitializer initializer;
    private GuestInviteMapper mapper;
    private GuestInviteService invites;
    private GalleryRepository artworks;
    private NovelGalleryRepository novels;

    void setUp(String engine) throws Exception {
        if (engine.equals("postgresql")) {
            Assumptions.assumeTrue(System.getenv("PIXIV_TEST_POSTGRES_URL") != null, "requires:postgres");
            postgres = new PostgresTestDatabase();
            source = postgres.pool();
        } else {
            sqlite = new SingleConnectionDataSource("jdbc:sqlite::memory:", true);
            source = sqlite;
        }
        jdbc = new JdbcTemplate(source);
        var registry = DatabaseSchemaRegistry.forBuiltInPlugins();
        initializer = top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.initializer(jdbc, registry.contributions(), registry.mergedSchema(),
                TestI18nBeans.appMessages(), event -> {});
        initializer.initialize();
        mapper = new GuestInviteMapper(top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.main(source));
        ServerAddressProvider address = mock(ServerAddressProvider.class);
        when(address.uri(anyString())).thenReturn(URI.create("http://localhost/invite"));
        var proxy = new ProxyFactory(new GuestInviteService(mapper, address, initializer));
        proxy.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source),
                new AnnotationTransactionAttributeSource()));
        invites = (GuestInviteService) proxy.getProxy();
        artworks = new GalleryRepository(top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.main(source));
        novels = new NovelGalleryRepository(top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.main(source));

        // 1、2 同属 haha；2 超出年龄范围；3 同属可见与隐藏收藏夹；4 未收藏；5 已删除。
        for (String table : List.of("artworks", "novels")) {
            String id = table.equals("artworks") ? "artwork_id" : "novel_id";
            for (int i = 1; i <= 5; i++) {
                jdbc.update("INSERT INTO " + table + "(" + id
                                + ",title,folder,count,extensions,time,r18,deleted) VALUES(?,?,'{0}/sample',1,'jpg',?,?,?)",
                        i, "work " + i, i, i == 2 ? 1 : 0, i == 5 ? 1 : 0);
            }
            String membership = table.equals("artworks") ? "artwork_collections" : "novel_collections";
            for (int i : List.of(1, 2, 5)) {
                jdbc.update("INSERT INTO " + membership + "(collection_id," + id + ",added_time) VALUES(1,?,1)", i);
            }
            jdbc.update("INSERT INTO " + membership + "(collection_id," + id + ",added_time) VALUES(2,3,1),(3,3,1)");
        }
    }

    @AfterEach
    void close() throws Exception {
        if (postgres != null) postgres.close();
        if (sqlite != null) sqlite.destroy();
    }

    @ParameterizedTest
    @ValueSource(strings = {"sqlite", "postgresql"})
    @DisplayName("收藏夹计数只含可见且未删除作品，列表与单作品作用域使用同一配置")
    void countsAndQueriesRespectCollectionScope(String engine) throws Exception {
        setUp(engine);
        WorkRestriction filters = restriction(false, List.of(1L, 2L));
        assertThat(artworks.countVisibleWorksByCollection(filters)).isEqualTo(Map.of(1L, 1L, 2L, 1L, 3L, 1L));
        assertThat(novels.countVisibleWorksByCollection(filters)).isEqualTo(Map.of(1L, 1L, 2L, 1L, 3L, 1L));
        assertThat(artworks.findArtworkIds(query(filters, null)).ids()).containsExactly(4L, 3L, 1L);
        assertThat(novels.findVisibleNovelIds(filters)).containsExactly(4L, 3L, 1L);

        WorkRestriction works = restriction(true, List.of(1L, 2L));
        assertThat(artworks.findArtworkIds(query(works, null)).ids()).containsExactly(4L, 1L);
        assertThat(novels.findVisibleNovelIds(works)).containsExactly(4L, 1L);
        assertThat(artworks.countVisibleWorksByCollection(works)).isEqualTo(Map.of(1L, 1L));
        assertThat(novels.countVisibleWorksByCollection(works)).isEqualTo(Map.of(1L, 1L));
        assertThat(artworks.findArtworkIds(query(restriction(true, List.of()), null)).ids()).containsExactly(4L);
        assertThat(novels.findVisibleNovelIds(restriction(true, List.of()))).containsExactly(4L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"sqlite", "postgresql"})
    @DisplayName("仅隐藏入口时也不能通过手工收藏夹筛选查询隐藏归属")
    void hiddenCollectionCannotBeUsedAsFilter(String engine) throws Exception {
        setUp(engine);
        WorkRestriction filters = restriction(false, List.of(1L, 2L));
        assertThat(artworks.findArtworkIds(query(filters, List.of(3L))).totalElements()).isZero();
        assertThat(artworks.findArtworkIds(query(filters, List.of(1L))).ids()).containsExactly(1L);
        var paths = mock(PathPrefixCodec.class);
        when(paths.resolve(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        var metadata = new NovelMetadataRepository(
                top.sywyar.pixivdownload.core.db.DatabaseProviderTestFixtures.main(source), paths);
        var search = new NovelWorkSearch(metadata, null);
        assertThat(search.filteredIds(WorkQuery.builder(WorkType.NOVEL).collectionIds(List.of(3L)).restriction(filters).build())).isEmpty();
        assertThat(search.filteredIds(WorkQuery.builder(WorkType.NOVEL)
                .collectionIds(List.of(1L, 2L)).restriction(filters).build())).containsExactly(3L, 1L);
        assertThat(search.filteredIds(WorkQuery.builder(WorkType.NOVEL)
                .collectionIds(List.of(1L, 2L)).restriction(restriction(true, List.of(1L, 2L))).build()))
                .containsExactly(1L);
        assertThat(search.filteredIds(WorkQuery.builder(WorkType.NOVEL)
                .restriction(restriction(true, List.of(1L, 2L))).build())).containsExactly(4L, 1L);
    }

    @ParameterizedTest
    @ValueSource(strings = {"sqlite", "postgresql"})
    @DisplayName("邀请创建、编辑、会话恢复与删除完整保存收藏夹规则")
    void inviteRulesRoundTrip(String engine) throws Exception {
        setUp(engine);
        var request = request();
        request.setCollectionUnrestricted(false);
        request.setCollectionIds(List.of(1L, 2L, 1L));
        request.setCollectionRestrictsWorks(true);
        long id = invites.createInvite(request);
        var detail = invites.detail(id);
        assertThat(detail.collectionIds()).containsExactly(1L, 2L);
        assertThat(detail.collectionRestrictsWorks()).isTrue();
        var session = invites.resolveByCode(detail.code()).orElseThrow();
        var scope = new GuestWorkVisibilityScopeFactory().fromSession(session);
        for (WorkType type : WorkType.values()) {
            assertThat(scope.restrictionFor(type).collectionIds()).containsExactlyInAnyOrder(1L, 2L);
            assertThat(scope.restrictionFor(type).collectionUnrestricted()).isFalse();
            assertThat(scope.restrictionFor(type).collectionRestrictsWorks()).isTrue();
        }
        request.setCollectionIds(List.of(2L));
        request.setCollectionRestrictsWorks(false);
        invites.updateInvite(id, request);
        assertThat(invites.detail(id).collectionIds()).containsExactly(2L);
        assertThat(invites.resolveByCode(detail.code()).orElseThrow().collectionRestrictsWorks()).isFalse();
        invites.delete(id);
        assertThat(mapper.findInviteCollectionIds(id)).isEmpty();
        assertThat(invites.resolveByCode(detail.code())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"sqlite", "postgresql"})
    @DisplayName("邀请码不能冒充会话，随机会话只保存摘要并复核权限和撤销")
    void opaqueSessions(String engine) throws Exception {
        setUp(engine);
        long id = invites.createInvite(request());
        String code = invites.detail(id).code();
        assertThat(invites.resolveSession(code)).isEmpty();
        String token = invites.redeem(code).orElseThrow();
        String other = invites.redeem(code).orElseThrow();
        assertThat(token).startsWith("v1.").isNotEqualTo(code).isNotEqualTo(other);
        assertThat(jdbc.queryForList("SELECT token_hash FROM guest_invite_sessions", String.class))
                .hasSize(2).allMatch(value -> value.matches("[a-f0-9]{64}")).doesNotContain(token, code);
        assertThat(invites.resolveSession(token).orElseThrow().id()).isEqualTo(id);
        assertThat(invites.resolveSession(token + "x")).isEmpty();
        var reopened = new GuestInviteService(mapper, mock(ServerAddressProvider.class), initializer);
        assertThat(reopened.resolveSession(token)).isPresent();
        invites.pause(id);
        assertThat(invites.resolveSession(token)).isEmpty();
        invites.resume(id);
        assertThat(invites.resolveSession(token)).isPresent();
        invites.revokeSession(token);
        assertThat(invites.resolveSession(token)).isEmpty();
        assertThat(invites.resolveSession(other)).isPresent();
        jdbc.update("UPDATE guest_invite_sessions SET expires=0");
        assertThat(invites.resolveSession(other)).isEmpty();
        String fresh = invites.redeem(code).orElseThrow();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM guest_invite_sessions", Integer.class)).isEqualTo(1);
        invites.delete(id);
        assertThat(invites.resolveSession(fresh)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM guest_invite_sessions", Integer.class)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"sqlite", "postgresql"})
    @DisplayName("旧邀请自动补列后保留原有范围，非法收藏夹输入拒绝且不修改现有规则")
    void migrationAndInvalidInputPreservePermissions(String engine) throws Exception {
        setUp(engine);
        long id = invites.createInvite(request());
        jdbc.execute("ALTER TABLE guest_invites DROP COLUMN collection_unrestricted");
        jdbc.execute("ALTER TABLE guest_invites DROP COLUMN collection_restricts_works");
        jdbc.execute("DROP TABLE guest_invite_collections");
        initializer.initialize();
        assertThat(invites.detail(id).collectionUnrestricted()).isTrue();
        assertThat(invites.detail(id).collectionRestrictsWorks()).isFalse();
        for (List<Long> ids : List.of(List.of(0L), List.of(-1L),
                java.util.Collections.<Long>singletonList(null), java.util.Collections.nCopies(501, 1L))) {
            var invalid = request();
            invalid.setCollectionIds(ids);
            assertThatThrownBy(() -> invites.updateInvite(id, invalid)).isInstanceOf(LocalizedException.class);
        }
        assertThat(invites.detail(id).collectionUnrestricted()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"sqlite", "postgresql"})
    @DisplayName("收藏夹关联写入失败时邀请属性与旧白名单一并回滚")
    void failedUpdateRollsBackWholeInvite(String engine) throws Exception {
        setUp(engine);
        var original = request();
        original.setCollectionUnrestricted(false);
        original.setCollectionIds(List.of(1L));
        long id = invites.createInvite(original);
        if (postgres != null) {
            jdbc.execute("ALTER TABLE guest_invite_collections ADD CONSTRAINT reject_collection CHECK(collection_id <> 2)");
        } else {
            jdbc.execute("CREATE TRIGGER reject_collection BEFORE INSERT ON guest_invite_collections"
                    + " WHEN NEW.collection_id = 2 BEGIN SELECT RAISE(ABORT, 'fixture failure'); END");
        }
        var update = request();
        update.setName("changed");
        update.setCollectionUnrestricted(false);
        update.setCollectionRestrictsWorks(true);
        update.setCollectionIds(List.of(2L));
        assertThatThrownBy(() -> invites.updateInvite(id, update)).isInstanceOf(RuntimeException.class);
        var detail = invites.detail(id);
        assertThat(detail.name()).isEqualTo("guest");
        assertThat(detail.collectionIds()).containsExactly(1L);
        assertThat(detail.collectionRestrictsWorks()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"sqlite", "postgresql"})
    @DisplayName("删除、过期与撤销清理全部关联且保留其它暂停邀请")
    void expiredInvitesCleanCollectionRules(String engine) throws Exception {
        setUp(engine);
        var request = request();
        request.setCollectionUnrestricted(false);
        request.setCollectionIds(List.of(1L));
        request.setTagUnrestricted(false);
        request.setTagIds(List.of(1L));
        request.setAuthorUnrestricted(false);
        request.setAuthorIds(List.of(1L));
        request.setNovelTagUnrestricted(false);
        request.setNovelTagIds(List.of(1L));
        request.setNovelAuthorUnrestricted(false);
        request.setNovelAuthorIds(List.of(1L));
        long retainedId = invites.createInvite(request);
        mapper.upsertAccessStat(retainedId, 0);
        invites.pause(retainedId);
        assertThat(invites.resolveByCode(invites.detail(retainedId).code())).isEmpty();
        for (int mode = 0; mode < 5; mode++) {
            long id = invites.createInvite(request);
            String code = invites.detail(id).code();
            mapper.upsertAccessStat(id, 0);
            if (mode == 4) mapper.markRevoked(id);
            else jdbc.update("UPDATE guest_invites SET expire_time = 1 WHERE id = ?", id);
            if (mode == 0 || mode == 4) assertThat(invites.resolveByCode(code)).isEmpty();
            else if (mode == 1) invites.deleteExpired(System.currentTimeMillis());
            else if (mode == 2) invites.purgeExpiredAndRevoked(System.currentTimeMillis());
            else invites.delete(id);
            assertThat(mapper.findById(id)).isNull();
            assertThat(mapper.findById(retainedId)).isNotNull();
            for (String table : List.of("guest_invite_collections", "guest_invite_tags",
                    "guest_invite_authors", "guest_invite_novel_tags", "guest_invite_novel_authors",
                    "guest_invite_access_stats")) {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE invite_id = ?",
                        Long.class, id)).as(table).isZero();
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE invite_id = ?",
                        Long.class, retainedId)).as(table).isEqualTo(1);
            }
        }
    }

    private InviteCreateRequest request() {
        var request = new InviteCreateRequest();
        request.setName("guest");
        return request;
    }

    private WorkRestriction restriction(boolean works, List<Long> ids) {
        return new WorkRestriction(Set.of(0), true, List.of(), true, List.of(), false, ids, works);
    }

    private WorkQuery query(WorkRestriction restriction, List<Long> collections) {
        return WorkQuery.builder(WorkType.ARTWORK).page(0).size(20).sort("date").order("desc")
                .restriction(restriction).collectionIds(collections).build();
    }
}
