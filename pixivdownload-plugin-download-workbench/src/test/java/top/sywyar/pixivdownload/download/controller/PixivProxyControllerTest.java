package top.sywyar.pixivdownload.download.controller;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.MethodParameter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxClient;
import top.sywyar.pixivdownload.download.PixivFetchService;
import top.sywyar.pixivdownload.i18n.MessageResolver;
import top.sywyar.pixivdownload.download.testsupport.WorkbenchTestMessages;
import top.sywyar.pixivdownload.core.web.AcquisitionCredentialResolver;
import top.sywyar.pixivdownload.core.work.model.WorkType;
import top.sywyar.pixivdownload.core.work.model.WorkVisibilityScope;
import top.sywyar.pixivdownload.core.work.service.WorkVisibilityService;

import java.net.URI;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("PixivProxyController 单元测试")
class PixivProxyControllerTest {
    private static final MessageResolver MESSAGES = WorkbenchTestMessages.messages();
    private static final WorkVisibilityScope VISIBILITY_SCOPE = WorkVisibilityScope.unrestricted();

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = JsonMapper.builderWithJackson2Defaults().build();

    @Mock
    private PixivAjaxClient pixivAjaxClient;
    @Mock
    private WorkVisibilityService workVisibilityService;

    @BeforeEach
    void setUp() {
        // 默认按放行策略执行（等价 solo / 管理员场景）；多人模式判定由具体用例覆盖 stub。
        PixivFetchService pixivFetchService =
                new PixivFetchService(pixivAjaxClient, objectMapper);
        PixivProxyController controller = new PixivProxyController(
                objectMapper, pixivFetchService, workVisibilityService, MESSAGES);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setCustomArgumentResolvers(new FixedVisibilityScopeResolver())
                .build();
    }

    @Test
    void accountQueriesIdentifyMissingPixivCredentials() throws Exception {
        for (String path : java.util.List.of("illust-bookmarks", "following", "follow-latest", "collections", "collection/42/works")) {
            mockMvc.perform(get("/api/pixiv/me/" + path))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("ACQUISITION_CREDENTIAL_REQUIRED"));
        }
        verifyNoInteractions(pixivAjaxClient);
    }

    // ========== GET /api/pixiv/search ==========

    @Nested
    @DisplayName("GET /api/pixiv/search")
    class SearchTests {

        private static final String PIXIV_SEARCH_RESPONSE = """
                {
                  "error": false,
                  "body": {
                    "illustManga": {
                      "data": [
                        {
                          "id": "123456",
                          "title": "Test Artwork",
                          "illustType": 0,
                          "xRestrict": 0,
                          "aiType": 2,
                          "url": "https://i.pximg.net/c/250x250_80_a2/img-master/img/2024/01/01/00/00/00/123456_p0_master1200.jpg",
                          "pageCount": 3,
                          "userId": "9999",
                          "userName": "TestArtist",
                          "tags": ["初音ミク", "VOCALOID"]
                        }
                      ],
                      "total": 12345
                    }
                  }
                }
                """;

        @Test
        @DisplayName("合法参数应返回搜索结果")
        void shouldReturnSearchResults() throws Exception {
            when(pixivAjaxClient.get(any(URI.class), nullable(String.class)))
                    .thenReturn(PIXIV_SEARCH_RESPONSE);

            mockMvc.perform(get("/api/pixiv/search")
                            .param("word", "初音ミク")
                            .param("order", "date_d")
                            .param("mode", "all")
                            .param("page", "1"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(12345))
                    .andExpect(jsonPath("$.page").value(1))
                    .andExpect(jsonPath("$.items", hasSize(1)))
                    .andExpect(jsonPath("$.items[0].id").value("123456"))
                    .andExpect(jsonPath("$.items[0].title").value("Test Artwork"))
                    .andExpect(jsonPath("$.items[0].xRestrict").value(0))
                    .andExpect(jsonPath("$.items[0].aiType").value(2))
                    .andExpect(jsonPath("$.items[0].pageCount").value(3))
                    .andExpect(jsonPath("$.items[0].userId").value("9999"))
                    .andExpect(jsonPath("$.items[0].userName").value("TestArtist"))
                    .andExpect(jsonPath("$.items[0].tags", hasSize(2)))
                    .andExpect(jsonPath("$.items[0].tags[0]").value("初音ミク"))
                    .andExpect(jsonPath("$.items[0].tags[1]").value("VOCALOID"));
        }

        @Test
        @DisplayName("通用取得凭证应作为 Pixiv Cookie 转发")
        void shouldForwardGenericAcquisitionCredential() throws Exception {
            when(pixivAjaxClient.get(any(URI.class), nullable(String.class)))
                    .thenReturn(PIXIV_SEARCH_RESPONSE);

            mockMvc.perform(get("/api/pixiv/search")
                            .param("word", "miku")
                            .header(AcquisitionCredentialResolver.HEADER_NAME, " generic-cookie "))
                    .andExpect(status().isOk());

            verify(pixivAjaxClient).get(any(URI.class), eq("generic-cookie"));
        }

        @Test
        @DisplayName("来源专用旧请求头不再提供凭据")
        void shouldIgnoreRemovedPixivCredentialHeader() throws Exception {
            when(pixivAjaxClient.get(any(URI.class), nullable(String.class)))
                    .thenReturn(PIXIV_SEARCH_RESPONSE);

            mockMvc.perform(get("/api/pixiv/search")
                            .param("word", "miku")
                            .header("X-Pixiv-Cookie", " legacy-cookie "))
                    .andExpect(status().isOk());

            verify(pixivAjaxClient).get(any(URI.class), isNull());
        }

        @Test
        @DisplayName("超长通用凭证在访问外部服务前拒绝")
        void shouldRejectOversizedCredential() throws Exception {
            mockMvc.perform(get("/api/pixiv/search")
                            .param("word", "miku")
                            .header(AcquisitionCredentialResolver.HEADER_NAME,
                                    "a".repeat(AcquisitionCredentialResolver.MAX_LENGTH + 1)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("error.request.param.invalid"))
                    .andExpect(jsonPath("$.in").value("header"))
                    .andExpect(jsonPath("$.field").value(AcquisitionCredentialResolver.HEADER_NAME))
                    .andExpect(jsonPath("$.reason").value("out_of_range"));
            verifyNoInteractions(pixivAjaxClient);
        }

        @Test
        @DisplayName("非法 order 参数应返回 400")
        void shouldRejectInvalidOrder() throws Exception {
            mockMvc.perform(get("/api/pixiv/search")
                            .param("word", "src/main/test")
                            .param("order", "invalid_order"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("error.request.param.invalid"))
                    .andExpect(jsonPath("$.in").value("query"))
                    .andExpect(jsonPath("$.field").value("order"));
        }

        @Test
        @DisplayName("非法 mode 参数应返回 400")
        void shouldRejectInvalidMode() throws Exception {
            mockMvc.perform(get("/api/pixiv/search")
                            .param("word", "src/main/test")
                            .param("mode", "adult"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("error.request.param.invalid"))
                    .andExpect(jsonPath("$.in").value("query"))
                    .andExpect(jsonPath("$.field").value("mode"));
        }

        @Test
        @DisplayName("非法 sMode 参数应返回 400")
        void shouldRejectInvalidSMode() throws Exception {
            mockMvc.perform(get("/api/pixiv/search")
                            .param("word", "src/main/test")
                            .param("sMode", "s_invalid"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("error.request.param.invalid"))
                    .andExpect(jsonPath("$.in").value("query"))
                    .andExpect(jsonPath("$.field").value("sMode"));
        }

        @Test
        @DisplayName("Pixiv API 返回 error:true 时应转发 400")
        void shouldReturnBadRequestWhenPixivErrors() throws Exception {
            String errorResponse = """
                    {"error": true, "message": "Rate limit exceeded", "body": []}
                    """;
            when(pixivAjaxClient.get(any(URI.class), nullable(String.class)))
                    .thenReturn(errorResponse);

            mockMvc.perform(get("/api/pixiv/search").param("word", "src/main/test"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.error").value("Rate limit exceeded"));
        }

        @Test
        @DisplayName("含空格 / % 的关键词只能被编码一次（防 UriComponentsBuilder 二次编码）")
        void shouldEncodeWordExactlyOnce() throws Exception {
            when(pixivAjaxClient.get(any(URI.class), nullable(String.class)))
                    .thenReturn(PIXIV_SEARCH_RESPONSE);

            // 空格单次编码为 %20、二次编码为 %2520；字面 % 单次为 %25、二次为 %2525。
            mockMvc.perform(get("/api/pixiv/search").param("word", "blue archive 100%"))
                    .andExpect(status().isOk());

            verify(pixivAjaxClient).get(
                    argThat((URI uri) -> {
                        String s = uri.toString();
                        return s.contains("%20") && !s.contains("%2520")     // 空格只编码一次
                                && s.contains("100%25") && !s.contains("100%2525"); // % 只编码一次
                    }),
                    nullable(String.class));
        }

        @Test
        @DisplayName("默认参数时应使用 date_d 排序和 all 模式")
        void shouldUseDefaultParameters() throws Exception {
            when(pixivAjaxClient.get(any(URI.class), nullable(String.class)))
                    .thenReturn(PIXIV_SEARCH_RESPONSE);

            mockMvc.perform(get("/api/pixiv/search").param("word", "miku"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.page").value(1));

            // Verify the URI sent to Pixiv contains default params
            verify(pixivAjaxClient).get(
                    argThat((URI uri) -> {
                        String s = uri.toString();
                        return s.contains("order=date_d") && s.contains("mode=all") && s.contains("p=1");
                    }),
                    nullable(String.class));
        }
    }

    // ========== 代理访问控制 ==========


    // ========== GET /api/pixiv/search/range ==========

    @Nested
    @DisplayName("GET /api/pixiv/search/range")
    class SearchRangeTests {

        private static final String PIXIV_SEARCH_RESPONSE = """
                {
                  "error": false,
                  "body": {
                    "illustManga": {
                      "data": [
                        {
                          "id": "123456",
                          "title": "Test Artwork",
                          "illustType": 0,
                          "xRestrict": 0,
                          "aiType": 0,
                          "url": "https://i.pximg.net/x.jpg",
                          "pageCount": 1,
                          "userId": "9999",
                          "userName": "TestArtist",
                          "tags": ["TagA"]
                        }
                      ],
                      "total": 12345
                    }
                  }
                }
                """;

        @Test
        @DisplayName("稳定策略不设补页上限时按页码范围抓取并跨页去重")
        void shouldFetchRangeAndDedupe() throws Exception {
            when(pixivAjaxClient.get(any(URI.class), nullable(String.class)))
                    .thenReturn(PIXIV_SEARCH_RESPONSE);

            mockMvc.perform(get("/api/pixiv/search/range")
                            .param("word", "初音ミク")
                            .param("startPage", "1")
                            .param("endPage", "2"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.total").value(12345))
                    .andExpect(jsonPath("$.startPage").value(1))
                    .andExpect(jsonPath("$.endPage").value(2))
                    .andExpect(jsonPath("$.requestedPages").value(2))
                    .andExpect(jsonPath("$.fetchedPages").value(2))
                    .andExpect(jsonPath("$.limitPage").value(0))
                    // 两页相同 id 去重后只剩 1 个
                    .andExpect(jsonPath("$.items", hasSize(1)))
                    .andExpect(jsonPath("$.items[0].id").value("123456"))
                    .andExpect(jsonPath("$.items[0].tags[0]").value("TagA"));

        }

        @Test
        @DisplayName("已认证管理员按稳定策略不受补页上限限制")
        void shouldNotLimitRangePagesForAuthenticatedAdmin() throws Exception {
            when(pixivAjaxClient.get(any(URI.class), nullable(String.class)))
                    .thenReturn(PIXIV_SEARCH_RESPONSE);

            mockMvc.perform(get("/api/pixiv/search/range")
                            .param("word", "初音ミク")
                            .param("startPage", "1")
                            .param("endPage", "3"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.requestedPages").value(3))
                    .andExpect(jsonPath("$.acceptedPages").value(3))
                    .andExpect(jsonPath("$.fetchedPages").value(3))
                    .andExpect(jsonPath("$.limitPage").value(0));

            verify(pixivAjaxClient, times(3)).get(any(URI.class), nullable(String.class));
        }


        @Test
        @DisplayName("startPage / endPage < 1 应返回 400")
        void shouldRejectInvalidRange() throws Exception {
            mockMvc.perform(get("/api/pixiv/search/range")
                            .param("word", "src/main/test")
                            .param("startPage", "0")
                            .param("endPage", "0"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.field").value("startPage"))
                    .andExpect(jsonPath("$.reason").value("out_of_range"));

            verifyNoInteractions(pixivAjaxClient);
        }
    }

    // ========== GET /api/pixiv/artwork/{id}/meta ==========

    @Nested
    @DisplayName("GET /api/pixiv/artwork/{id}/meta")
    class ArtworkMetaTests {

        @Test
        @DisplayName("应返回 xRestrict / bookmarkCount / description / tags 等扩展字段")
        void shouldReturnExtendedArtworkMetaFields() throws Exception {
            String body = """
                    {
                      "error": false,
                      "body": {
                        "illustType": 0,
                        "illustTitle": "Demo",
                        "xRestrict": 2,
                        "aiType": 2,
                        "bookmarkCount": 1234,
                        "userId": "55555",
                        "userName": "TestArtist",
                        "description": "Hello World",
                        "userIllusts": {"1": "large"},
                        "zoneConfig": {"header": "noise"},
                        "noLoginData": {"secret": "noise"},
                        "tags": {
                          "tags": [
                            {"tag": "Cat", "translation": {"en": "猫"}},
                            {"tag": "Original"}
                          ]
                        }
                      }
                    }
                    """;
            when(pixivAjaxClient.get(any(URI.class), nullable(String.class))).thenReturn(body);

            mockMvc.perform(get("/api/pixiv/artwork/12345/meta"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.illustTitle").value("Demo"))
                    .andExpect(jsonPath("$.xRestrict").value(2))
                    .andExpect(jsonPath("$.isAi").value(true))
                    .andExpect(jsonPath("$.bookmarkCount").value(1234))
                    .andExpect(jsonPath("$.authorId").value(55555))
                    .andExpect(jsonPath("$.authorName").value("TestArtist"))
                    .andExpect(jsonPath("$.description").value("Hello World"))
                    .andExpect(jsonPath("$.tags", hasSize(2)))
                    .andExpect(jsonPath("$.tags[0].name").value("Cat"))
                    .andExpect(jsonPath("$.tags[0].translatedName").value("猫"))
                    .andExpect(jsonPath("$.tags[1].name").value("Original"))
                    .andExpect(jsonPath("$.tags[1].translatedName").doesNotExist())
                    .andExpect(jsonPath("$.rawMetaJson", containsString("\"illustTitle\":\"Demo\"")))
                    .andExpect(jsonPath("$.rawMetaJson", not(containsString("userIllusts"))))
                    .andExpect(jsonPath("$.rawMetaJson", not(containsString("zoneConfig"))))
                    .andExpect(jsonPath("$.rawMetaJson", not(containsString("noLoginData"))));

            verify(workVisibilityService).requireVisible(VISIBILITY_SCOPE, WorkType.ARTWORK, 12345L);
        }

        @Test
        @DisplayName("非法 userId 应输出 null authorId 而非异常")
        void shouldReturnNullAuthorIdWhenUserIdMissing() throws Exception {
            String body = """
                    {
                      "error": false,
                      "body": {
                        "illustTitle": "X",
                        "xRestrict": 0,
                        "aiType": 0,
                        "userId": "",
                        "tags": {"tags": []}
                      }
                    }
                    """;
            when(pixivAjaxClient.get(any(URI.class), nullable(String.class))).thenReturn(body);

            mockMvc.perform(get("/api/pixiv/artwork/12345/meta"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.authorId").doesNotExist())
                    .andExpect(jsonPath("$.tags", hasSize(0)));
        }
    }

    private static final class FixedVisibilityScopeResolver implements HandlerMethodArgumentResolver {
        @Override
        public boolean supportsParameter(MethodParameter parameter) {
            return parameter.getParameterType() == WorkVisibilityScope.class;
        }

        @Override
        public Object resolveArgument(
                MethodParameter parameter,
                ModelAndViewContainer mavContainer,
                NativeWebRequest webRequest,
                WebDataBinderFactory binderFactory) {
            return VISIBILITY_SCOPE;
        }
    }
}
