package top.sywyar.pixivdownload.plugin.api.gui;

/** GUI 配置动作把字段值复制到请求体时使用的值转换类型。 */
public enum GuiConfigActionPayloadType {
    /** 转换为字符串。 */
    STRING,
    /** 转换为整数。 */
    INT,
    /** 转换为布尔值。 */
    BOOLEAN,
    /** 字符串凭据，仅在动作目标与已保存地址同源时允许回填。 */
    ORIGIN_SCOPED_CREDENTIAL
}
