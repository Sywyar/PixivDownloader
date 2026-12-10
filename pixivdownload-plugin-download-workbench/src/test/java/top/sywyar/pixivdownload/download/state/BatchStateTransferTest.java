package top.sywyar.pixivdownload.download.state;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.nio.charset.StandardCharsets;
import static org.assertj.core.api.Assertions.*;

@DisplayName("工作台迁移的暂停与凭据边界")
class BatchStateTransferTest {
    private final ObjectMapper json = JsonMapper.builderWithJackson2Defaults().build();

    @Test @DisplayName("清除执行关联和自动开始，未选择凭据时保留目标 Cookie 与其它本机状态")
    void pausesWithoutCopyingExecutionsOrCredentials() throws Exception {
        String saved = """
                {"pixiv_cookie":"source-secret","pixiv_cookie_fmt":"formatted-secret",
                 "pixiv_batch_settings":{"autoStartOnEnqueue":true,"interval":3,"collectionId":5},
                 "pixiv_batch_queue":{"queue":[{"id":"3","kind":"illust","status":"downloading",
                    "taskId":"old-process-id","recoveryState":"running","liveStatus":{"cookie":"not-state"}},
                    {"id":"4","status":"completed"},{"id":"5","taskObserved":true}]},
                 "pixiv_batch_user_data_source":"external","pixiv_batch_user_input:pixiv":"42",
                 "pixiv_batch_user_input:external":"","pixiv_batch_user_input:invalid":{"secret":"private"},
                 "pixiv_schedule_queue_1":"stale", "unrecognized":"private"}
                """;
        byte[] exported = copy(saved, null, false);
        assertThat(new String(exported, StandardCharsets.UTF_8)).doesNotContain("source-secret", "formatted-secret",
                "old-process-id", "not-state", "stale", "private");
        var document = json.readTree(exported);
        assertThat(json.readTree(document.path("pixiv_batch_settings").stringValue()).path("autoStartOnEnqueue").booleanValue()).isFalse();
        assertThat(document.path("pixiv_batch_queue").size()).isEqualTo(2);
        assertThat(document.path("pixiv_batch_queue").get(0).path("status").asString()).isEqualTo("downloading");
        assertThat(document.path("pixiv_batch_user_data_source").stringValue()).isEqualTo("external");
        assertThat(document.path("pixiv_batch_user_input:pixiv").stringValue()).isEqualTo("42");
        assertThat(document.path("pixiv_batch_user_input:external").stringValue()).isEmpty();
        byte[] restored = copy(new String(exported, StandardCharsets.UTF_8), "{\"pixiv_cookie\":\"target-secret\",\"local\":7,\"pixiv_batch_queue\":[]}", true);
        assertThat(json.readTree(restored).path("pixiv_cookie").stringValue()).isEqualTo("target-secret");
        assertThat(json.readTree(restored).path("pixiv_batch_queue")).isEqualTo(document.path("pixiv_batch_queue"));
        assertThat(json.readTree(restored).path("local").intValue()).isEqualTo(7);
        assertThat(copy(new String(exported, StandardCharsets.UTF_8), null, false)).isEqualTo(exported);
    }

    @Test @DisplayName("凭据必须显式选择，损坏与过大的保存状态拒绝迁移")
    void rejectsInvalidStateAndIncludesOnlyChosenCredentials() throws Exception {
        assertThat(new String(copy("{\"pixiv_cookie\":\"chosen-secret\"}", null, true), StandardCharsets.UTF_8))
                .contains("chosen-secret");
        assertThatThrownBy(() -> copy("{\"pixiv_batch_settings\":\"bad-json\"}", null, false)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> copy("{\"a\":1,\"a\":2}", null, false)).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> copy(" ".repeat(8 * 1024 * 1024 + 1), null, false)).isInstanceOf(IOException.class);
    }

    private byte[] copy(String source, String target, boolean credentials) throws IOException {
        var output = new ByteArrayOutputStream();
        new BatchStateTransfer().copy("batch_state.json", new ByteArrayInputStream(source.getBytes(StandardCharsets.UTF_8)),
                target == null ? null : new ByteArrayInputStream(target.getBytes(StandardCharsets.UTF_8)), output, credentials);
        return output.toByteArray();
    }
}
