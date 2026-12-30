package top.sywyar.pixivdownload.plugin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import top.sywyar.pixivdownload.SpringTestRuntime;
import top.sywyar.pixivdownload.plugin.recovery.RecoveryModeService;
import top.sywyar.pixivdownload.plugin.runtime.status.PluginStatus;
import top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy;
import top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy.RequiredPlugin;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实 Spring 上下文：缺少外置 required recovery-sentinel 时，核心壳进入恢复模式；
 * 必选策略声明 {@code recovery-sentinel} 必选且不允许禁用。
 */
@DirtiesContext
@ResourceLock(Resources.SYSTEM_PROPERTIES)
@SpringBootTest(properties = {
        "database.provider=database-sqlite",
        "pixivdownload.recovery-sentinel.required=true",
        "setup.browser.auto-open=false"
})
@org.springframework.test.context.ContextConfiguration(initializers = PluginTestProvenance.VerifiedLocalSqliteBootstrapInitializer.class)
@DisplayName("恢复模式真实上下文：缺少外置 recovery-sentinel 时进入恢复模式、必选策略禁止禁用")
class RecoveryModeBootContextTest {
    @RegisterExtension
    static final SpringTestRuntime RUNTIME = new SpringTestRuntime();

    @Autowired
    private RecoveryModeService recoveryModeService;
    @Autowired
    private RequiredPluginPolicy requiredPluginPolicy;

    @Test
    @DisplayName("缺少外置 recovery-sentinel：进入恢复模式")
    void missingExternalRecoverySentinelActivatesRecovery() {
        assertThat(recoveryModeService.isActive()).isTrue();
        assertThat(recoveryModeService.decision().firstReason().orElseThrow().pluginId())
                .isEqualTo("recovery-sentinel");
    }

    @Test
    @DisplayName("必选策略声明 recovery-sentinel 必选且不允许禁用")
    void policyDeclaresRecoverySentinelNonDisableable() {
        RequiredPlugin dw = requiredPluginPolicy.requirement("recovery-sentinel").orElseThrow();
        assertThat(dw.allowDisable()).isFalse();
        assertThat(dw.missingMessageKey()).isEqualTo("plugin.recovery.blocked");
    }

    @Test
    @DisplayName("开关打开后 recovery-sentinel 被声明为必选")
    void policyDeclaresRecoverySentinelRequired() {
        assertThat(requiredPluginPolicy.isRequired("recovery-sentinel")).isTrue();
        assertThat(requiredPluginPolicy.isRequired("download-workbench")).isFalse();
    }

    @Test
    @DisplayName("必选插件缺失：只报告显式要求的探针，不报告可选工作台")
    void missingRequiredSentinelEntersRecovery() {
        assertThat(recoveryModeService.decision().reasons()).extracting("pluginId")
                .containsExactly("recovery-sentinel");
        assertThat(recoveryModeService.decision().firstReason().orElseThrow().status())
                .isEqualTo(PluginStatus.MISSING_REQUIRED);
    }
}
