package top.sywyar.pixivdownload.ai;

import top.sywyar.pixivdownload.plugin.api.web.ProgramPermission;
import top.sywyar.pixivdownload.plugin.api.web.HttpMethod;
import top.sywyar.pixivdownload.ai.preset.AiPreset;
import top.sywyar.pixivdownload.ai.preset.AiPresetRegistry;
import top.sywyar.pixivdownload.multimodal.api.MultimodalInference;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionPayloadField;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionPayloadType;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultArgument;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultCondition;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultOperator;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultRule;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultSource;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultSummary;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigCondition;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigEffect;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldLayoutContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldType;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigGroups;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigPresetContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigPresetMatchMode;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionLayout;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionNoticeContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionNoticeStyle;
import top.sywyar.pixivdownload.plugin.api.plugin.PixivFeaturePlugin;
import top.sywyar.pixivdownload.plugin.api.plugin.PluginKind;
import top.sywyar.pixivdownload.plugin.api.service.ServiceExport;
import top.sywyar.pixivdownload.plugin.api.service.ServiceKey;
import top.sywyar.pixivdownload.plugin.api.web.I18nContribution;
import top.sywyar.pixivdownload.plugin.api.web.WebRouteContribution;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class AiPlugin implements PixivFeaturePlugin {

    public static final String ID = "ai";
    public static final String GUI_SECTION_ID = "ai.modalities";
    static final String MULTIMODAL_BEAN = "multimodalInference";
    private static final String TEXT_CARD_ID = "text";

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String displayName() {
        return "plugin.name";
    }

    @Override
    public String description() {
        return "plugin.summary";
    }

    @Override
    public String iconKey() {
        return "sparkles";
    }

    @Override
    public String colorToken() {
        return "teal";
    }

    @Override
    public PluginKind kind() {
        return PluginKind.FEATURE;
    }

    @Override
    public List<ServiceExport<?>> serviceExports() {
        return List.of(new ServiceExport<>(
                new ServiceKey<>(MultimodalInference.CONTRACT_ID, MultimodalInference.class), MULTIMODAL_BEAN));
    }

    private static final List<WebRouteContribution> ROUTES = List.of(
                WebRouteContribution.admin("/api/admin/ai/status").withProgramPermissions(Map.of(HttpMethod.GET, new ProgramPermission("status.read", "permission.status.read"))),
                WebRouteContribution.admin("/api/admin/ai/models").withProgramPermissions(Map.of(HttpMethod.POST, new ProgramPermission("models.read", "permission.models.read"))),
                WebRouteContribution.admin("/api/admin/ai/test").withProgramPermissions(Map.of(HttpMethod.POST, new ProgramPermission("connection.test", "permission.connection.test"))),
                WebRouteContribution.admin("/api/admin/ai/image-test").withProgramPermissions(Map.of(HttpMethod.POST, new ProgramPermission("connection.test", "permission.connection.test"))),
        WebRouteContribution.gui("/api/gui/ai-test"),
        WebRouteContribution.gui("/api/gui/ai-image-test"),
        WebRouteContribution.gui("/api/gui/ai-models"),
        WebRouteContribution.admin("/api/admin/ai/**"));

    @Override
    public List<WebRouteContribution> routes() {
        return ROUTES;
    }

    @Override
    public List<I18nContribution> i18n() {
        return List.of(
                new I18nContribution(ID, "i18n.web.ai", 10));
    }

    private static final List<GuiConfigContribution> GUI_CONFIG_CONTRIBUTIONS = createGuiConfigContributions();

    @Override
    public List<GuiConfigContribution> guiConfigContributions() {
        return GUI_CONFIG_CONTRIBUTIONS;
    }

    private static List<GuiConfigContribution> createGuiConfigContributions() {
        List<GuiConfigFieldContribution> fields = List.of(
                bool("ai.enabled", "false", 100),
                string("ai.base-url", "", 110),
                password("ai.api-key", "", 120),
                string("ai.model", "", 130).requiredWhen(GuiConfigCondition.isTrue("ai.enabled")),
                bool("ai.use-proxy", "false", 140));
        return List.of(new GuiConfigContribution(
                List.of(),
                fields,
                List.of(aiSection(fields)),
                java.util.Set.of("ai.chat.configuration"),
                List.of()));
    }

    private static GuiConfigSectionContribution aiSection(List<GuiConfigFieldContribution> fields) {
        return new GuiConfigSectionContribution(
                GUI_SECTION_ID,
                GuiConfigGroups.AI,
                "",
                "",
                ID,
                "gui.config.ai.modality.label",
                "gui.config.ai.modality.help",
                "gui.config.ai.preset.label",
                "gui.config.ai.preset.help",
                List.of(new GuiConfigSectionNoticeContribution(
                        "ai.network-target.security",
                        "gui.config.ai.security.notice",
                        ID,
                        GuiConfigSectionNoticeStyle.HINT,
                        0)),
                GuiConfigSectionLayout.CARD_SWITCHER,
                1200,
                fields.stream()
                        .map(field -> new GuiConfigFieldLayoutContribution(
                                field.key(), TEXT_CARD_ID, "gui.config.ai.modality.text", ID, field.order()))
                        .toList(),
                List.of(aiModelsAction(), aiTestAction(), aiImageTestAction()),
                aiPresets(),
                true,
                true);
    }

    private static GuiConfigActionContribution aiModelsAction() {
        return new GuiConfigActionContribution(
                "ai.models",
                "gui.config.ai.models-button.label",
                "gui.config.ai.models-button.help",
                ID,
                TEXT_CARD_ID,
                "ai-models",
                60_000,
                900,
                List.of(
                        new GuiConfigActionPayloadField("baseUrl", AiConfig.KEY_BASE_URL),
                        new GuiConfigActionPayloadField("apiKey", AiConfig.KEY_API_KEY),
                        new GuiConfigActionPayloadField("useProxy", AiConfig.KEY_USE_PROXY, GuiConfigActionPayloadType.BOOLEAN)),
                "gui.config.ai.models.notice.sending",
                List.of(
                        new GuiConfigActionResultRule(
                                "gui.config.ai.models.notice.unreachable",
                                ID,
                                10,
                                List.of(GuiConfigActionResultCondition.reachable(false)),
                                List.of()),
                        new GuiConfigActionResultRule(
                                "gui.config.ai.models.notice.success",
                                ID,
                                20,
                                List.of(
                                        GuiConfigActionResultCondition.reachable(true),
                                        GuiConfigActionResultCondition.http2xx(true),
                                        GuiConfigActionResultCondition.jsonTrue("success")),
                                List.of(GuiConfigActionResultArgument.json("count"))),
                        new GuiConfigActionResultRule(
                                "gui.config.ai.models.notice.api-key-required",
                                ID,
                                21,
                                List.of(
                                        GuiConfigActionResultCondition.reachable(true),
                                        GuiConfigActionResultCondition.http2xx(true),
                                        GuiConfigActionResultCondition.jsonFalse("success"),
                                        GuiConfigActionResultCondition.jsonEquals("code", "api-key-required")),
                                List.of()),
                        new GuiConfigActionResultRule(
                                "gui.config.ai.models.notice.authentication-failed",
                                ID,
                                22,
                                List.of(
                                        GuiConfigActionResultCondition.reachable(true),
                                        GuiConfigActionResultCondition.http2xx(true),
                                        GuiConfigActionResultCondition.jsonFalse("success"),
                                        GuiConfigActionResultCondition.jsonEquals("code", "authentication-failed")),
                                List.of()),
                        new GuiConfigActionResultRule(
                                "gui.config.ai.models.notice.models-forbidden",
                                ID,
                                23,
                                List.of(
                                        GuiConfigActionResultCondition.reachable(true),
                                        GuiConfigActionResultCondition.http2xx(true),
                                        GuiConfigActionResultCondition.jsonFalse("success"),
                                        GuiConfigActionResultCondition.jsonEquals("code", "models-forbidden")),
                                List.of()),
                        new GuiConfigActionResultRule(
                                "gui.config.ai.models.notice.failed",
                                ID,
                                30,
                                List.of(
                                        GuiConfigActionResultCondition.reachable(true),
                                        GuiConfigActionResultCondition.http2xx(true),
                                        GuiConfigActionResultCondition.jsonFalse("success")),
                                List.of()),
                        new GuiConfigActionResultRule(
                                "gui.config.ai.models.notice.failed-http",
                                ID,
                                40,
                                List.of(
                                        GuiConfigActionResultCondition.reachable(true),
                                        GuiConfigActionResultCondition.http2xx(false)),
                                List.of())),
                GuiConfigActionResultSummary.allItems("models", "id", "ownedBy").selectInto("ai.model"));
    }

    private static List<GuiConfigActionPayloadField> aiConnectionPayload() {
        return List.of(
                new GuiConfigActionPayloadField("baseUrl", AiConfig.KEY_BASE_URL),
                new GuiConfigActionPayloadField("apiKey", AiConfig.KEY_API_KEY),
                new GuiConfigActionPayloadField("model", AiConfig.KEY_MODEL),
                new GuiConfigActionPayloadField("useProxy", AiConfig.KEY_USE_PROXY, GuiConfigActionPayloadType.BOOLEAN));
    }

    private static GuiConfigActionContribution aiTestAction() {
        return new GuiConfigActionContribution(
                "ai.test",
                "gui.config.ai.test-button.label",
                "gui.config.ai.test-button.help",
                ID,
                TEXT_CARD_ID,
                "ai-test",
                120_000,
                1000,
                aiConnectionPayload(),
                "gui.config.ai.test.notice.sending",
                List.of(
                        newKeyNotice("gui.config.ai.test.notice.success-new-key"),
                        new GuiConfigActionResultRule(
                                "gui.config.ai.test.notice.unreachable",
                                ID,
                                10,
                                List.of(GuiConfigActionResultCondition.reachable(false)),
                                List.of()),
                        new GuiConfigActionResultRule(
                                "gui.config.ai.test.notice.success",
                                ID,
                                20,
                                List.of(
                                        GuiConfigActionResultCondition.reachable(true),
                                        GuiConfigActionResultCondition.http2xx(true),
                                        GuiConfigActionResultCondition.jsonTrue("success")),
                                List.of(GuiConfigActionResultArgument.json("reply"))),
                        new GuiConfigActionResultRule(
                                "gui.config.ai.test.notice.failed",
                                ID,
                                30,
                                List.of(
                                        GuiConfigActionResultCondition.reachable(true),
                                        GuiConfigActionResultCondition.http2xx(true),
                                        GuiConfigActionResultCondition.jsonFalse("success")),
                                List.of()),
                        new GuiConfigActionResultRule(
                                "gui.config.ai.test.notice.failed",
                                ID,
                                40,
                                List.of(
                                        GuiConfigActionResultCondition.reachable(true),
                                        GuiConfigActionResultCondition.http2xx(false)),
                                List.of())),
                null);
    }

    private static GuiConfigActionContribution aiImageTestAction() {
        return new GuiConfigActionContribution(
                "ai.image-test",
                "gui.config.ai.image-test-button.label",
                "gui.config.ai.image-test-button.help",
                ID,
                TEXT_CARD_ID,
                "ai-image-test",
                120_000,
                1100,
                aiConnectionPayload(),
                "gui.config.ai.image-test.notice.sending",
                List.of(
                        newKeyNotice("gui.config.ai.image-test.notice.success-new-key"),
                        new GuiConfigActionResultRule(
                                "gui.config.ai.test.notice.unreachable",
                                ID,
                                10,
                                List.of(GuiConfigActionResultCondition.reachable(false)),
                                List.of()),
                        new GuiConfigActionResultRule(
                                "gui.config.ai.image-test.notice.success",
                                ID,
                                20,
                                List.of(
                                        GuiConfigActionResultCondition.reachable(true),
                                        GuiConfigActionResultCondition.http2xx(true),
                                        GuiConfigActionResultCondition.jsonTrue("success")),
                                List.of(GuiConfigActionResultArgument.json("reply"))),
                        imageTestFailure("not-recognized", 21, List.of(GuiConfigActionResultArgument.json("reply"))),
                        imageTestFailure("rate-limited", 23, List.of()),
                        imageTestFailure("not-configured", 24, List.of()),
                        imageTestFailure("busy", 25, List.of()),
                        new GuiConfigActionResultRule(
                                "gui.config.ai.image-test.notice.detail",
                                ID,
                                26,
                                List.of(
                                        GuiConfigActionResultCondition.reachable(true),
                                        GuiConfigActionResultCondition.http2xx(true),
                                        GuiConfigActionResultCondition.jsonFalse("success"),
                                        new GuiConfigActionResultCondition(GuiConfigActionResultSource.JSON,
                                                "notice", GuiConfigActionResultOperator.NOT_BLANK, "")),
                                List.of(GuiConfigActionResultArgument.json("notice"))),
                        imageTestFailure("rejected", 27, List.of()),
                        new GuiConfigActionResultRule(
                                "gui.config.ai.image-test.notice.failed",
                                ID,
                                30,
                                List.of(
                                        GuiConfigActionResultCondition.reachable(true),
                                        GuiConfigActionResultCondition.http2xx(true),
                                        GuiConfigActionResultCondition.jsonFalse("success")),
                                List.of()),
                        new GuiConfigActionResultRule(
                                "gui.config.ai.image-test.notice.failed",
                                ID,
                                40,
                                List.of(
                                        GuiConfigActionResultCondition.reachable(true),
                                        GuiConfigActionResultCondition.http2xx(false)),
                                List.of())),
                null);
    }

    private static GuiConfigActionResultRule newKeyNotice(String key) {
        return new GuiConfigActionResultRule(key, ID, 15,
                List.of(GuiConfigActionResultCondition.reachable(true),
                        GuiConfigActionResultCondition.http2xx(true),
                        GuiConfigActionResultCondition.jsonTrue("success"),
                        GuiConfigActionResultCondition.jsonTrue("newKey")),
                List.of(GuiConfigActionResultArgument.json("reply")));
    }

    private static GuiConfigActionResultRule imageTestFailure(
            String code,
            int order,
            List<GuiConfigActionResultArgument> arguments
    ) {
        return new GuiConfigActionResultRule(
                "gui.config.ai.image-test.notice." + code,
                ID,
                order,
                List.of(
                        GuiConfigActionResultCondition.reachable(true),
                        GuiConfigActionResultCondition.http2xx(true),
                        GuiConfigActionResultCondition.jsonFalse("success"),
                        GuiConfigActionResultCondition.jsonEquals("code", code)),
                arguments);
    }

    private static List<GuiConfigPresetContribution> aiPresets() {
        List<AiPreset> presets = new AiPresetRegistry().all();
        java.util.ArrayList<GuiConfigPresetContribution> contributions = new java.util.ArrayList<>();
        for (int i = 0; i < presets.size(); i++) {
            AiPreset preset = presets.get(i);
            contributions.add(aiPreset(preset, i * 10));
        }
        return List.copyOf(contributions);
    }

    private static GuiConfigPresetContribution aiPreset(AiPreset preset, int order) {
        Map<String, String> values = new LinkedHashMap<>();
        if (!preset.isCustom()) {
            values.put("ai.base-url", preset.baseUrl());
            values.put("ai.model", preset.defaultModel());
            values.put("ai.use-proxy", Boolean.toString(preset.defaultUseProxy()));
        }
        return new GuiConfigPresetContribution(
                preset.id(),
                preset.displayNameKey(),
                preset.credentialHelpKey(),
                ID,
                TEXT_CARD_ID,
                order,
                preset.isCustom() ? null : "ai.base-url",
                preset.isCustom() ? "" : preset.baseUrl(),
                values,
                preset.isCustom() ? List.of() : List.of("ai.base-url"),
                GuiConfigPresetMatchMode.TRIMMED_TRAILING_SLASH_IGNORE_CASE);
    }

    private static GuiConfigFieldContribution bool(String key, String defaultValue, int order) {
        return field(key, GuiConfigFieldType.BOOL, defaultValue, order);
    }

    private static GuiConfigFieldContribution string(String key, String defaultValue, int order) {
        return field(key, GuiConfigFieldType.STRING, defaultValue, order);
    }

    private static GuiConfigFieldContribution password(String key, String defaultValue, int order) {
        return field(key, GuiConfigFieldType.PASSWORD, defaultValue, order);
    }

    private static GuiConfigFieldContribution field(
            String key,
            GuiConfigFieldType type,
            String defaultValue,
            int order
    ) {
        String prefix = "gui.config.field." + key;
        return new GuiConfigFieldContribution(
                key,
                GuiConfigGroups.AI,
                prefix + ".label",
                prefix + ".help",
                ID,
                type,
                defaultValue,
                order,
                false,
                GuiConfigEffect.HOT_RELOAD,
                List.of(),
                List.of(),
                List.of(),
                null,
                null
        );
    }
}
