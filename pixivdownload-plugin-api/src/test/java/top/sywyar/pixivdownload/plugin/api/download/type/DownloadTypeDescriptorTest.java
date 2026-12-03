package top.sywyar.pixivdownload.plugin.api.download.type;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("下载类型 descriptor 当前契约")
class DownloadTypeDescriptorTest {

    @Test
    @DisplayName("已发布的 SDK 字段仍可读取浏览器契约版本")
    void publishedVersionFieldRetainsItsOriginalValue() throws ReflectiveOperationException {
        assertThat(DownloadTypeDescriptor.class.getField("CURRENT_CONTRACT_VERSION").getInt(null)).isEqualTo(1);
        assertThat(DownloadTypeDescriptor.PACKET_CONTRACT_VERSION).isEqualTo(2);
    }

    @Test
    @DisplayName("无版本与负版本不能伪装成当前契约")
    void nonPositiveContractVersionIsRejected() {
        assertThatIllegalArgumentException().isThrownBy(() -> descriptor(0, "/example/type.js"));
        assertThatIllegalArgumentException().isThrownBy(() -> descriptor(-1, "/example/type.js"));
    }

    @Test
    @DisplayName("前端行为模块地址必须显式且非空白")
    void moduleUrlMustBeDeclared() {
        assertThatIllegalArgumentException().isThrownBy(() -> descriptor(DownloadTypeDescriptor.PACKET_CONTRACT_VERSION, null));
        assertThatIllegalArgumentException().isThrownBy(() -> descriptor(DownloadTypeDescriptor.PACKET_CONTRACT_VERSION, "   "));
        assertThat(descriptor(DownloadTypeDescriptor.PACKET_CONTRACT_VERSION, " /example/type.js ").moduleUrl()).isEqualTo("/example/type.js");
    }

    @Test
    @DisplayName("取得模式与筛选设置列表均为防御性不可变副本")
    void listComponentsAreDefensivelyCopied() {
        List<DownloadAcquisitionMode> modes = new ArrayList<>(List.of(DownloadAcquisitionMode.SINGLE_IMPORT));
        List<String> filters = new ArrayList<>(List.of("example-filter"));
        List<String> settings = new ArrayList<>(List.of("example-setting"));

        DownloadTypeDescriptor descriptor = new DownloadTypeDescriptor(
                DownloadTypeDescriptor.PACKET_CONTRACT_VERSION,
                "example",
                "example",
                "type.example",
                10,
                "download",
                "neutral",
                "/example/type.js",
                modes,
                true,
                filters,
                settings,
                "example");
        modes.clear();
        filters.clear();
        settings.clear();

        assertThat(descriptor.acquisitionModes()).containsExactly(DownloadAcquisitionMode.SINGLE_IMPORT);
        assertThat(descriptor.filters()).containsExactly("example-filter");
        assertThat(descriptor.settings()).containsExactly("example-setting");
        assertThatThrownBy(() -> descriptor.filters().add("other"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    @DisplayName("缺省列表规范化为空不可变列表")
    void nullListsAreNormalizedToEmptyLists() {
        DownloadTypeDescriptor descriptor = new DownloadTypeDescriptor(
                DownloadTypeDescriptor.PACKET_CONTRACT_VERSION,
                "example",
                "example",
                "type.example",
                10,
                "download",
                "neutral",
                "/example/type.js",
                null,
                false,
                null,
                null,
                "example");

        assertThat(descriptor.acquisitionModes()).isEmpty();
        assertThat(descriptor.filters()).isEmpty();
        assertThat(descriptor.settings()).isEmpty();
    }

    private static DownloadTypeDescriptor descriptor(int contractVersion, String moduleUrl) {
        return new DownloadTypeDescriptor(
                contractVersion,
                "example",
                "example",
                "type.example",
                10,
                "download",
                "neutral",
                moduleUrl,
                List.of(DownloadAcquisitionMode.SINGLE_IMPORT),
                true,
                List.of(),
                List.of(),
                "example");
    }
}
