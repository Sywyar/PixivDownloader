package top.sywyar.pixivdownload.plugin.api.gui;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * GUI 配置动作的一项字段到请求体映射。
 *
 * @param payloadPath 写入请求体的点分隔 JSON 路径
 * @param fieldKey 当前 GUI 值会被复制的可选配置字段 key；宿主只接受与动作属于同一插件的字段
 * @param literalValue {@code fieldKey} 为空白时使用的可选字面值
 * @param valueType 写入请求体前应用的值转换类型
 * @param credentialOriginFieldKey 回填已存凭据前比对的同 owner 地址字段，仅适用于来源受限的凭据映射
 */
public record GuiConfigActionPayloadField(
        String payloadPath,
        String fieldKey,
        String literalValue,
        GuiConfigActionPayloadType valueType,
        String credentialOriginFieldKey
) {

    /**
     * 规范化路径、字段 key、字面值和值类型。
     *
     * @param payloadPath 载荷路径
     * @param fieldKey 字段键
     * @param literalValue 字面值
     * @param valueType 值类型
     * @param credentialOriginFieldKey 同 owner 的地址字段键
     */
    public GuiConfigActionPayloadField {
        payloadPath = blankToNull(payloadPath);
        fieldKey = blankToNull(fieldKey);
        literalValue = literalValue == null ? "" : literalValue;
        valueType = valueType == null ? GuiConfigActionPayloadType.STRING : valueType;
        credentialOriginFieldKey = blankToNull(credentialOriginFieldKey);
        if (valueType == GuiConfigActionPayloadType.ORIGIN_SCOPED_CREDENTIAL) {
            if (fieldKey == null || credentialOriginFieldKey == null || fieldKey.equals(credentialOriginFieldKey)) {
                throw new IllegalArgumentException("A scoped credential requires a separate origin field");
            }
        } else if (credentialOriginFieldKey != null) {
            throw new IllegalArgumentException("Credential origins require the scoped credential type");
        }
    }

    /**
     * 使用原有映射合同。
     *
     * @param payloadPath 写入请求体的点分隔 JSON 路径
     * @param fieldKey 配置字段键
     * @param literalValue 无配置字段时使用的固定值
     * @param valueType 写入请求体前的转换类型
     */
    public GuiConfigActionPayloadField(String payloadPath, String fieldKey, String literalValue,
                                       GuiConfigActionPayloadType valueType) {
        this(payloadPath, fieldKey, literalValue, valueType, null);
    }

    /**
     * 创建从配置字段读取值的映射。
     *
     * @param payloadPath 写入请求体的点分隔 JSON 路径
     * @param fieldKey 配置字段 key
     * @param valueType 写入前应用的值转换类型
     */
    public GuiConfigActionPayloadField(String payloadPath, String fieldKey,
                                       GuiConfigActionPayloadType valueType) {
        this(payloadPath, fieldKey, "", valueType);
    }

    /**
     * 创建按字符串复制配置字段值的映射。
     *
     * @param payloadPath 写入请求体的点分隔 JSON 路径
     * @param fieldKey 配置字段 key
     */
    public GuiConfigActionPayloadField(String payloadPath, String fieldKey) {
        this(payloadPath, fieldKey, "", GuiConfigActionPayloadType.STRING);
    }

    /**
     * 创建写入固定字面值的映射。
     *
     * @param payloadPath 写入请求体的点分隔 JSON 路径
     * @param value 固定字面值
     * @param valueType 写入前应用的值转换类型
     * @return 字面值映射
     */
    public static GuiConfigActionPayloadField literal(String payloadPath, String value,
                                                      GuiConfigActionPayloadType valueType) {
        return new GuiConfigActionPayloadField(payloadPath, null, value, valueType);
    }

    /**
     * 创建来源受限的凭据映射。地址须作为同一动作的普通字符串字段发送。
     * 已显式输入的凭据优先使用，空白时只允许复用同源的已保存凭据。
     *
     * @param payloadPath 凭据在请求体中的点分隔路径
     * @param fieldKey 同 owner 的敏感字段键
     * @param originFieldKey 同 owner 的 HTTP 地址字段键
     * @return 来源受限的凭据映射
     */
    public static GuiConfigActionPayloadField originScopedCredential(
            String payloadPath, String fieldKey, String originFieldKey) {
        return new GuiConfigActionPayloadField(payloadPath, fieldKey, "",
                GuiConfigActionPayloadType.ORIGIN_SCOPED_CREDENTIAL, originFieldKey);
    }

    /**
     * 空白草稿的凭据回填。HTTPS/HTTP 的来源按协议、主机和有效端口比较。
     * 调用方须先检查字段归属、来源映射与显式清除状态。
     *
     * @param host 桌面宿主
     * @param owner 动作所属的插件
     * @param draftAddress 同一载荷即将发送的地址
     * @return 同源时读取的已保存凭据，否则为空串
     * @throws IOException 读取已保存设置或凭据失败
     */
    public String readSavedCredential(DesktopUiHost host, String owner, String draftAddress) throws IOException {
        return readSavedCredential(host, owner, draftAddress, null);
    }

    /**
     * 根据已保存地址或缺项时的声明默认地址，读取同源凭据。
     * @param host 配置与凭据宿主
     * @param owner 凭据所属插件
     * @param draftAddress 当前草稿地址
     * @param defaultAddress 声明的默认地址
     * @return 同源的已存凭据，否则为空
     * @throws IOException 读取已保存设置或凭据失败
     */
    public String readSavedCredential(DesktopUiHost host, String owner, String draftAddress, String defaultAddress) throws IOException {
        Origin draft = origin(draftAddress);
        if (draft == null || credentialOriginFieldKey == null) {
            return "";
        }
        String[] credential = {""};
        host.withCredentialLocks(Set.of(owner), () -> {
            String saved = host.pluginConfig(owner).readAll(List.of(credentialOriginFieldKey))
                    .getOrDefault(credentialOriginFieldKey, defaultAddress);
            if (draft.equals(origin(saved))) {
                credential[0] = host.readCredentials(owner).getOrDefault(fieldKey, "");
            }
        });
        return credential[0];
    }

    static boolean sameOrigin(String first, String second) {
        Origin original = origin(first);
        return original != null && original.equals(origin(second));
    }

    static boolean originChanged(String saved, String draft) {
        String before = saved == null ? "" : saved.trim();
        String after = draft == null ? "" : draft.trim();
        return !before.equals(after) && !sameOrigin(before, after);
    }

    private static Origin origin(String address) {
        if (address == null || address.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(address.strip());
            String host = uri.getHost();
            String scheme = uri.getScheme();
            int port = uri.getPort();
            if (host == null || uri.getRawUserInfo() != null || port == 0 || port > 65535) {
                return null;
            }
            if ("https".equalsIgnoreCase(scheme)) {
                return new Origin(true, host.toLowerCase(Locale.ROOT), port == -1 ? 443 : port);
            }
            if ("http".equalsIgnoreCase(scheme)) {
                return new Origin(false, host.toLowerCase(Locale.ROOT), port == -1 ? 80 : port);
            }
        } catch (IllegalArgumentException invalid) {
            return null;
        }
        return null;
    }

    private record Origin(boolean https, String host, int port) {}

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
