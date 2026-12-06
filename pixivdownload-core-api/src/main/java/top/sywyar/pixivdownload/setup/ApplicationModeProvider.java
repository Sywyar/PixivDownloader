package top.sywyar.pixivdownload.setup;

/**
 * 提供已配置的应用模式，同时不公开初始化持久化或鉴权服务。
 */
@Deprecated(forRemoval = true)
public interface ApplicationModeProvider {

    /**
     * 返回固定的 {@code "solo"}。
     *
     * @return 方法返回的字符串
     */
    String getMode();
}
