package top.sywyar.pixivdownload.plugin;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import top.sywyar.pixivdownload.SpringTestRuntime;
import top.sywyar.pixivdownload.core.schedule.*;
import top.sywyar.pixivdownload.plugin.management.PluginManagementService;
import top.sywyar.pixivdownload.plugin.recovery.RecoveryModeGate;
import top.sywyar.pixivdownload.plugin.recovery.RecoveryModeService;
import top.sywyar.pixivdownload.plugin.runtime.PluginRuntimeManager;
import top.sywyar.pixivdownload.plugin.runtime.descriptor.VersionRequirement;
import top.sywyar.pixivdownload.plugin.runtime.install.verify.PluginPackageIntegrity;
import top.sywyar.pixivdownload.plugin.runtime.status.PluginStatus;
import top.sywyar.pixivdownload.plugin.runtime.status.RequiredPluginPolicy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"setup.browser.auto-open=false", "update.auto-check=false"})
@ContextConfiguration(initializers = PluginTestProvenance.VerifiedLocalSqliteBootstrapInitializer.class)
@Import(StartupFailureManagementBootTest.Policy.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ResourceLock(Resources.SYSTEM_PROPERTIES)
@DisplayName("真实启动失败包经核心管理修复，保留插件数据与未完成计划")
class StartupFailureManagementBootTest {
    private static final String REQUIRED = "repair-required", OPTIONAL = "repair-optional";
    @RegisterExtension
    static final SpringTestRuntime RUNTIME = new SpringTestRuntime((home, resources) -> {
        Path plugins = Files.createDirectories(home.resolve("plugins"));
        for (String id : List.of(REQUIRED, OPTIONAL)) {
            Path artifact = PluginTestProvenance.stageRepairProbe(plugins, id, "7.2.0", "");
            PluginTestProvenance.writeVerifiedLocalUpload(plugins, artifact);
            Path data = home.resolve("data/" + id + "/saved.txt");
            Files.createDirectories(data.getParent());
            Files.writeString(data, "retained plugin data", StandardCharsets.UTF_8);
        }
    });
    @Autowired WebApplicationContext context;
    @Autowired PluginRuntimeManager runtime;
    @Autowired PluginManagementService management;
    @Autowired RecoveryModeService recovery;
    @Autowired ScheduledTaskStore tasks;

    @TestConfiguration
    static class Policy {
        @Bean @Primary
        RequiredPluginPolicy repairPolicy() {
            return RequiredPluginPolicy.of(List.of(new RequiredPluginPolicy.RequiredPlugin(
                    REQUIRED, VersionRequirement.unspecified(), false, "plugin.recovery.blocked")));
        }
    }

    @Test
    @DisplayName("必选失败仍禁止移除且可换包，可选失败可移除，任务及数据始终保留")
    void repairThroughManagementAfterRealStartupFailure() throws Exception {
        Path home = Path.of(System.getProperty("pixivdownload.test.root"));
        var mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(context.getBean(RecoveryModeGate.class)).build();
        assertThat(runtime.status().orElseThrow().failures())
                .extracting(top.sywyar.pixivdownload.plugin.runtime.discovery.PluginLoadFailure::source).contains(REQUIRED, OPTIONAL);
        assertThat(management.list().plugins()).filteredOn(entry -> List.of(REQUIRED, OPTIONAL).contains(entry.id()))
                .allSatisfy(entry -> assertThat(entry.status()).isEqualTo(PluginStatus.FAILED));
        assertThat(recovery.isActive()).isTrue();
        assertThat(management.list().plugins()).filteredOn(entry -> entry.id().equals(OPTIONAL) && entry.version() != null)
                .singleElement().satisfies(entry -> assertThat(entry.availableActions()).contains("remove"));
        mvc.perform(get("/api/plugins/status")).andExpect(status().isOk());
        long task = tasks.create(new ScheduledTaskCreate("retained", "fixture-source", OPTIONAL, "fixture.definition", 1,
                "{}", "{}", ScheduledTask.TRIGGER_INTERVAL, 60, null, 1000L, System.currentTimeMillis()));
        var pending = new ScheduledPendingWork(task, "fixture", "unfinished", "fixture.payload", 1, "{}", "[]", "{}",
                "retry", "{}", 0, 2000L, 2000L);
        tasks.upsertPendingWork(pending);
        var originalTask = tasks.findById(task);
        mvc.perform(post("/api/plugins/" + REQUIRED + "/remove"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("REQUIRED_PLUGIN"));
        String confirmation = management.previewImpact(OPTIONAL).fingerprint();
        mvc.perform(post("/api/plugins/" + OPTIONAL + "/actions/remove").contentType("application/json")
                        .content("{\"fingerprint\":\"" + confirmation + "\"}"))
                .andExpect(status().isOk());
        assertThat(runtime.packagePhases()).doesNotContainKey(OPTIONAL);
        assertThat(home.resolve("plugins/" + OPTIONAL + "-7.2.0.jar")).doesNotExist();

        Path replacement = PluginTestProvenance.stageRepairProbe(home.resolve("candidate"), REQUIRED, "8.0.0", "");
        PluginTestProvenance.writeVerifiedLocalUpload(replacement.getParent(), replacement);
        var signature = new top.sywyar.pixivdownload.plugin.runtime.install.provenance.PluginProvenanceStore(replacement.getParent())
                .read(replacement).orElseThrow().signature();
        mvc.perform(multipart("/api/plugins/install").file(new MockMultipartFile("file", replacement.getFileName().toString(),
                        "application/java-archive", Files.readAllBytes(replacement)))
                        .file(new MockMultipartFile("signature", "signature.json", "application/json",
                                context.getBean(tools.jackson.databind.ObjectMapper.class).writeValueAsBytes(signature)))
                        .param("confirmTrust", PluginPackageIntegrity.sha256Hex(replacement)))
                .andDo(result -> assertThat(result.getResponse().getStatus())
                        .as("%s; %s", result.getResponse().getContentAsString(StandardCharsets.UTF_8),
                                context.getBean(top.sywyar.pixivdownload.plugin.runtime.install.ExternalPluginInstaller.class).recoveryGateSnapshot()).isEqualTo(200))
                .andExpect(jsonPath("$.activated").value(true));
        assertThat(runtime.loadedDescriptor(REQUIRED).orElseThrow().version()).isEqualTo("8.0.0");
        assertThat(recovery.isActive()).isFalse();
        assertThat(runtime.status().orElseThrow().failures()).isEmpty();
        assertThat(tasks.findById(task)).isEqualTo(originalTask);
        assertThat(tasks.listPendingWork(task)).containsExactly(pending);
        for (String id : List.of(REQUIRED, OPTIONAL)) {
            assertThat(Files.readString(home.resolve("data/" + id + "/saved.txt"), StandardCharsets.UTF_8))
                    .isEqualTo("retained plugin data");
        }
    }
}
