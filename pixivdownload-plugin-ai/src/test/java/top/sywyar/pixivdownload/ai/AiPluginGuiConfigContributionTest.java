package top.sywyar.pixivdownload.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.sywyar.pixivdownload.ai.preset.AiPreset;
import top.sywyar.pixivdownload.ai.preset.AiPresetRegistry;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionPayloadField;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionPayloadType;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigActionResultCondition;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldLayoutContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigFieldType;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigGroups;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigPresetContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigPresetMatchMode;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionContribution;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionLayout;
import top.sywyar.pixivdownload.plugin.api.gui.GuiConfigSectionNoticeStyle;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("AI 插件 GUI 配置贡献")
class AiPluginGuiConfigContributionTest {

    private final AiPlugin plugin = new AiPlugin();

    @Test
    @DisplayName("静态配置与路由声明可复用且调用方不能修改")
    void reusesImmutableDeclarations() {
        assertThat(plugin.guiConfigContributions().stream().flatMap(config -> config.capabilities().stream()))
                .contains("ai.chat.configuration");
        assertThat(plugin.guiConfigContributions()).isSameAs(plugin.guiConfigContributions());
        assertThat(plugin.routes()).isSameAs(plugin.routes());
        org.junit.jupiter.api.Assertions.assertThrows(UnsupportedOperationException.class,
                () -> plugin.guiConfigContributions().clear());
    }

    @Test
    @DisplayName("启用 AI 时允许免密服务保存空密钥")
    void credentialIsOptionalWhenEnabled() {
        var key = fields().stream().filter(field -> field.key().equals("ai.api-key")).findFirst().orElseThrow();
        for (String value : List.of("", " \t")) {
            var draft = java.util.Map.of("ai.enabled", "true", "ai.api-key", value);
            assertThat(key.missingRequiredValue(draft, false)).isFalse();
            assertThat(key.missingRequiredValue(draft, true)).isFalse();
            assertThat(key.missingRequiredValue(java.util.Map.of("ai.enabled", "false", "ai.api-key", value), false)).isFalse();
        }
        assertThat(key.missingRequiredValue(java.util.Map.of(
                "ai.enabled", "true", "ai.api-key", "fixture-secret"), false)).isFalse();
    }

    @Test
    @DisplayName("仅在启用 AI 时要求非空模型，自定义模型无需来自预设")
    void modelIsRequiredOnlyWhenEnabled() {
        var model = fields().stream().filter(field -> field.key().equals("ai.model")).findFirst().orElseThrow();
        for (String value : List.of("", " \t")) {
            assertThat(model.missingRequiredValue(java.util.Map.of("ai.enabled", "true", "ai.model", value))).isTrue();
            assertThat(model.missingRequiredValue(java.util.Map.of("ai.enabled", "false", "ai.model", value))).isFalse();
        }
        assertThat(model.missingRequiredValue(java.util.Map.of(
                "ai.enabled", "true", "ai.model", "fixture/custom"))).isFalse();
    }

    @Test
    @DisplayName("模型鉴权失败按受控错误码选择专用提示且不展示原始错误")
    void modelAuthenticationNoticesUseControlledCodes() {
        var action = section().actions().stream()
                .filter(item -> item.actionId().equals("ai.models")).findFirst().orElseThrow();
        for (String code : List.of("api-key-required", "authentication-failed", "models-forbidden")) {
            assertThat(action.resultRules())
                    .filteredOn(rule -> rule.noticeKey().equals("gui.config.ai.models.notice." + code))
                    .singleElement().satisfies(rule -> {
                        assertThat(rule.conditions()).contains(
                                GuiConfigActionResultCondition.http2xx(true),
                                GuiConfigActionResultCondition.jsonFalse("success"),
                                GuiConfigActionResultCondition.jsonEquals("code", code));
                        assertThat(rule.arguments()).isEmpty();
                        assertThat(rule.order()).isLessThan(action.resultRules().stream()
                                .filter(item -> item.noticeKey().equals("gui.config.ai.models.notice.failed"))
                                .findFirst().orElseThrow().order());
                    });
        }
    }

    @Test
    @DisplayName("AI 关闭时仍可编辑连接测试和模型查询所需的配置")
    void connectionFieldsRemainEditableBeforeEnablingAi() {
        assertThat(fields()).filteredOn(field -> field.key().equals(AiConfig.KEY_ENABLED))
                .singleElement().satisfies(field -> assertThat(field.defaultValue()).isEqualTo("false"));
        Set<String> actionFields = section().actions().stream()
                .flatMap(action -> action.payloadFields().stream())
                .map(GuiConfigActionPayloadField::fieldKey)
                .collect(java.util.stream.Collectors.toSet());
        assertThat(fields()).filteredOn(field -> actionFields.contains(field.key()))
                .isNotEmpty().allSatisfy(field -> {
                    assertThat(field.enabledWhen()).isEmpty();
                    assertThat(field.visibleWhen()).isEmpty();
                });
    }

    @Test
    @DisplayName("只贡献 AI 自己的配置字段")
    void contributesOnlyAiFields() {
        List<GuiConfigFieldContribution> fields = fields();

        assertThat(fields).extracting(GuiConfigFieldContribution::key)
                .containsExactly(
                        "ai.enabled",
                        "ai.base-url",
                        "ai.api-key",
                        "ai.model",
                        "ai.use-proxy");
        assertThat(fields).allSatisfy(field -> {
            assertThat(field.key()).startsWith("ai.");
            assertThat(field.groupId()).isEqualTo(GuiConfigGroups.AI);
            assertThat(field.i18nNamespace()).isEqualTo(AiPlugin.ID);
            assertThat(field.contributesGroupVisibility()).isTrue();
        });
    }

    @Test
    @DisplayName("AI API Key 是唯一敏感密码字段")
    void apiKeyIsTheOnlySensitivePasswordField() {
        List<GuiConfigFieldContribution> sensitiveFields = fields().stream()
                .filter(GuiConfigFieldContribution::sensitive)
                .toList();

        assertThat(sensitiveFields).extracting(GuiConfigFieldContribution::key)
                .containsExactly("ai.api-key");
        assertThat(sensitiveFields).allSatisfy(field ->
                assertThat(field.type()).isEqualTo(GuiConfigFieldType.PASSWORD));
    }

    @Test
    @DisplayName("贡献文本模型卡片、预设、模型查询与测试动作")
    void contributesAiCardPresetsAndAction() {
        GuiConfigSectionContribution section = section();

        assertThat(section.sectionId()).isEqualTo(AiPlugin.GUI_SECTION_ID);
        assertThat(section.groupId()).isEqualTo(GuiConfigGroups.AI);
        assertThat(section.i18nNamespace()).isEqualTo(AiPlugin.ID);
        assertThat(section.layout()).isEqualTo(GuiConfigSectionLayout.CARD_SWITCHER);
        assertThat(section.layoutLabelKey()).isEqualTo("gui.config.ai.modality.label");
        assertThat(section.layoutHelpKey()).isEqualTo("gui.config.ai.modality.help");
        assertThat(section.presetLabelKey()).isEqualTo("gui.config.ai.preset.label");
        assertThat(section.presetHelpKey()).isEqualTo("gui.config.ai.preset.help");
        assertThat(section.mergeable()).isTrue();
        assertThat(section.contributesGroupVisibility()).isTrue();
        assertThat(section.notices()).singleElement().satisfies(notice -> {
            assertThat(notice.noticeId()).isEqualTo("ai.network-target.security");
            assertThat(notice.textKey()).isEqualTo("gui.config.ai.security.notice");
            assertThat(notice.i18nNamespace()).isEqualTo(AiPlugin.ID);
            assertThat(notice.style()).isEqualTo(GuiConfigSectionNoticeStyle.HINT);
        });
        assertThat(section.fieldLayouts()).extracting(GuiConfigFieldLayoutContribution::fieldKey)
                .containsExactlyElementsOf(fields().stream().map(GuiConfigFieldContribution::key).toList());
        assertThat(section.fieldLayouts()).allSatisfy(layout -> {
            assertThat(layout.cardId()).isEqualTo("text");
            assertThat(layout.cardLabelKey()).isEqualTo("gui.config.ai.modality.text");
            assertThat(layout.i18nNamespace()).isEqualTo(AiPlugin.ID);
        });

        assertThat(section.actions()).extracting(GuiConfigActionContribution::actionId)
                .containsExactly("ai.models", "ai.test", "ai.image-test");

        assertThat(section.actions()).allSatisfy(spec -> assertThat(spec.payloadFields())
                .filteredOn(mapping -> "apiKey".equals(mapping.payloadPath()))
                .containsExactly(GuiConfigActionPayloadField.originScopedCredential(
                        "apiKey", AiConfig.KEY_API_KEY, AiConfig.KEY_BASE_URL)));

        GuiConfigActionContribution modelsAction = section.actions().get(0);
        assertThat(modelsAction.endpoint()).isEqualTo("ai-models");
        assertThat(modelsAction.payloadFields()).extracting(GuiConfigActionPayloadField::fieldKey)
                .containsExactly("ai.base-url", "ai.api-key", "ai.use-proxy");
        assertThat(modelsAction.payloadFields().get(2).valueType()).isEqualTo(GuiConfigActionPayloadType.BOOLEAN);
        assertThat(modelsAction.resultSummary()).isNotNull();
        assertThat(modelsAction.resultSummary().arrayPath()).isEqualTo("models");
        assertThat(modelsAction.resultSummary().labelPath()).isEqualTo("id");
        assertThat(modelsAction.resultSummary().detailPath()).isEqualTo("ownedBy");
        assertThat(modelsAction.resultSummary().selectionFieldKey()).isEqualTo("ai.model");
        assertThat(modelsAction.resultRules())
                .filteredOn(rule -> rule.noticeKey().equals("gui.config.ai.models.notice.failed"))
                .singleElement()
                .satisfies(rule -> assertThat(rule.arguments()).isEmpty());

        GuiConfigActionContribution action = section.actions().get(1);
        assertThat(action.actionId()).isEqualTo("ai.test");
        assertThat(action.endpoint()).isEqualTo("ai-test");
        assertThat(action.cardId()).isEqualTo("text");
        assertThat(action.i18nNamespace()).isEqualTo(AiPlugin.ID);
        assertThat(action.readTimeoutMillis()).isEqualTo(120_000);
        assertThat(action.sendingNoticeKey()).isEqualTo("gui.config.ai.test.notice.sending");
        assertThat(action.payloadFields()).extracting(GuiConfigActionPayloadField::fieldKey)
                .containsExactly("ai.base-url", "ai.api-key", "ai.model", "ai.use-proxy");
        assertThat(action.payloadFields().get(3).valueType()).isEqualTo(GuiConfigActionPayloadType.BOOLEAN);
        assertThat(action.resultRules()).hasSize(4);
        assertThat(action.resultRules()).allSatisfy(rule ->
                assertThat(rule.i18nNamespace()).isEqualTo(AiPlugin.ID));
        assertThat(action.resultRules()).flatExtracting(rule -> rule.arguments())
                .allSatisfy(argument -> assertThat(argument.path()).isEqualTo("reply"));

        GuiConfigActionContribution imageAction = section.actions().get(2);
        assertThat(imageAction.endpoint()).isEqualTo("ai-image-test");
        assertThat(imageAction.cardId()).isEqualTo("text");
        assertThat(imageAction.payloadFields()).isEqualTo(action.payloadFields());

        assertThat(section.presets()).hasSize(new AiPresetRegistry().all().size());
        assertThat(section.presets()).extracting(GuiConfigPresetContribution::cardId)
                .containsOnly("text");
        assertThat(section.presets()).allSatisfy(preset -> {
            assertThat(preset.i18nNamespace()).isEqualTo(AiPlugin.ID);
            assertThat(preset.labelKey()).startsWith("ai.preset.name.");
            assertThat(preset.matchMode()).isEqualTo(
                    GuiConfigPresetMatchMode.TRIMMED_TRAILING_SLASH_IGNORE_CASE);
            assertThat(preset.values().keySet()).allMatch(key -> key.startsWith("ai."));
        });
        assertThat(section.presets())
                .filteredOn(preset -> !preset.values().isEmpty())
                .allSatisfy(preset -> {
                    AiPreset source = new AiPresetRegistry().findById(preset.presetId()).orElseThrow();
                    assertThat(preset.values().get("ai.model")).isEqualTo(source.defaultModel());
                    assertThat(preset.values().get("ai.base-url")).isEqualTo(source.baseUrl());
                    assertThat(preset.values().get("ai.use-proxy"))
                            .isEqualTo(Boolean.toString(source.defaultUseProxy()));
                    assertThat(preset.matchFieldKey()).isEqualTo("ai.base-url");
                    assertThat(preset.values().keySet()).isEqualTo(Set.of(
                            "ai.base-url", "ai.model", "ai.use-proxy"));
                    assertThat(preset.lockedFieldKeys()).containsExactly("ai.base-url");
                });
        assertThat(section.presets())
                .filteredOn(preset -> AiPreset.CUSTOM_ID.equals(preset.presetId()))
                .singleElement()
                .satisfies(custom -> {
                    GuiConfigPresetContribution preset = (GuiConfigPresetContribution) custom;
                    assertThat(preset.values()).isEmpty();
                    assertThat(preset.lockedFieldKeys()).isEmpty();
                    assertThat(preset.matchFieldKey()).isNull();
                });
    }

    @Test
    @DisplayName("AI GUI 文案命名空间归 AI 插件所有")
    void ownsAiI18nNamespace() {
        assertThat(plugin.i18n()).anySatisfy(i18n -> {
            assertThat(i18n.namespace()).isEqualTo(AiPlugin.ID);
            assertThat(i18n.baseName()).isEqualTo("i18n.web.ai");
        });
    }

    @Test
    @DisplayName("模型查询只通过精确 GUI 路由开放")
    void contributesExactGuiModelsRoute() {
        assertThat(plugin.routes()).anySatisfy(route ->
                assertThat(route.pathPattern()).isEqualTo("/api/gui/ai-models"));
    }

    private GuiConfigSectionContribution section() {
        return contributions().stream()
                .flatMap(contribution -> contribution.sections().stream())
                .filter(section -> AiPlugin.GUI_SECTION_ID.equals(section.sectionId()))
                .findFirst()
                .orElseThrow();
    }

    private List<GuiConfigFieldContribution> fields() {
        return contributions().stream()
                .flatMap(contribution -> contribution.fields().stream())
                .toList();
    }

    private List<GuiConfigContribution> contributions() {
        return plugin.guiConfigContributions();
    }
}
