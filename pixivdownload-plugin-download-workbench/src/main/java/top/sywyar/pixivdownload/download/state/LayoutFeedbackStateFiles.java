package top.sywyar.pixivdownload.download.state;

import top.sywyar.pixivdownload.plugin.api.storage.RuntimePathProvider;

import java.nio.file.Path;
import java.util.Objects;

/**
 * 布局偏好调查的服务端状态文件布局：{@code state/download-workbench/layout-feedback-state.json}。
 *
 * <p>服务端按安装保存调查状态与已体验布局，供同一安装的多个浏览器和设备共享。
 */
public final class LayoutFeedbackStateFiles {

    static final String STATE_FILE_NAME = "layout-feedback-state.json";

    private final Path stateFile;

    public LayoutFeedbackStateFiles(RuntimePathProvider runtimePathProvider) {
        Objects.requireNonNull(runtimePathProvider, "runtimePathProvider");
        this.stateFile = runtimePathProvider
                .stateDirectory()
                .resolve(STATE_FILE_NAME)
                .normalize();
    }

    public Path stateFile() {
        return stateFile;
    }
}
