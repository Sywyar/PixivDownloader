package top.sywyar.pixivdownload.core.pixiv.web;

import top.sywyar.pixivdownload.core.web.AcquisitionCredentialResolver;
import top.sywyar.pixivdownload.core.web.HttpParameterException;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.core.pixiv.PixivAjaxClient;
import top.sywyar.pixivdownload.core.pixiv.thumbnail.PixivThumbnailFetcher;
import top.sywyar.pixivdownload.plugin.api.web.RequestOwnerIdentityResolver;
import top.sywyar.pixivdownload.testsupport.HostTestMessages;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@DisplayName("宿主共用 Pixiv 账号查询")
class PixivSharedProxyControllerTest {
    private final PixivAjaxClient ajax = mock(PixivAjaxClient.class);
    private final RequestOwnerIdentityResolver identity = mock(RequestOwnerIdentityResolver.class);
    private final PixivSharedProxyController controller = new PixivSharedProxyController(
            JsonMapper.builderWithJackson2Defaults().build(), ajax, mock(PixivThumbnailFetcher.class), identity, HostTestMessages.messages(),
            mock(top.sywyar.pixivdownload.schedule.ScheduleRequestScope.class));

    @Test
    @DisplayName("用户元数据沿用统一取得凭据且 URL 只编码一次")
    void sharedUserMetadataPreservesCredentialAndUri() throws Exception {
        URI uri = URI.create("https://www.pixiv.net/ajax/user/test%20user?lang=zh");
        when(ajax.get(uri, "fixture-credential")).thenReturn("{\"body\":{\"name\":\"Fixture\"}}");
        var response = controller.getUserMeta("test user", "fixture-credential");
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).isEqualTo(new PixivSharedProxyController.UserMetaResponse("Fixture", "test user"));
        verify(ajax).get(uri, "fixture-credential");
    }

    @Test
    @DisplayName("当前用户查询使用统一凭据，无凭据时拒绝且不访问网络")
    void currentUserUsesCredentialWithoutNetwork() {
        assertThat(controller.getMeUid("PHPSESSID=24680_fixture").getBody())
                .isEqualTo(new PixivSharedProxyController.MeUidResponse("24680"));
        for (String credential : new String[]{null, "PHPSESSID=broken"}) {
            var denied = controller.getMeUid(credential);
            assertThat(denied.getStatusCode().value()).isEqualTo(400);
            assertThat(denied.getBody()).isInstanceOfSatisfying(PixivSharedProxyController.ErrorResponse.class,
                    error -> assertThat(error.code()).isEqualTo("ACQUISITION_CREDENTIAL_REQUIRED"));
        }
        verifyNoInteractions(ajax);
    }

    @Test
    @DisplayName("超长凭据在权限查询和网络访问前拒绝")
    void oversizedCredentialFailsClosed() {
        String oversized = "x".repeat(AcquisitionCredentialResolver.MAX_LENGTH + 1);
        assertThatThrownBy(() -> controller.getUserMeta("123", oversized))
                .isInstanceOfSatisfying(HttpParameterException.class, error ->
                        assertThat(error.field()).isEqualTo(AcquisitionCredentialResolver.HEADER_NAME));
        assertThatThrownBy(() -> controller.getMeUid(oversized))
                .isInstanceOfSatisfying(HttpParameterException.class, error ->
                        assertThat(error.field()).isEqualTo(AcquisitionCredentialResolver.HEADER_NAME));
        verifyNoInteractions(ajax, identity);
    }
}
