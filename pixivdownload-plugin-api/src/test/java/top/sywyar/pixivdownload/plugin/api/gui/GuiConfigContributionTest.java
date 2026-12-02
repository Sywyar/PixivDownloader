package top.sywyar.pixivdownload.plugin.api.gui;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("GUI 配置 contribution 纯数据契约")
class GuiConfigContributionTest {
    @Test
    @DisplayName("只有经动作载荷校验的同 owner 地址才登记凭据清退")
    void retiredCredentialsUseTheSameAdmissionAsScopedActions() {
        String address = "fixture.url", credential = "fixture.key";
        var fields = List.of(
                new GuiConfigFieldContribution(address, "fixture", "address", GuiConfigFieldType.STRING, "", 1),
                new GuiConfigFieldContribution(credential, "fixture", "key", GuiConfigFieldType.PASSWORD, "", 2));
        var types = Map.of(address, GuiConfigFieldType.STRING, credential, GuiConfigFieldType.PASSWORD);
        var scoped = GuiConfigActionPayloadField.originScopedCredential("apiKey", credential, address);
        var good = new GuiConfigActionPayloadField("baseUrl", address);
        var invalid = List.of(List.of(scoped),
                List.of(scoped, new GuiConfigActionPayloadField("baseUrl", "other.url")),
                List.of(scoped, new GuiConfigActionPayloadField("baseUrl", address, "", GuiConfigActionPayloadType.BOOLEAN)),
                List.of(scoped, new GuiConfigActionPayloadField("apiKey", address)));
        for (var payload : invalid) {
            assertThat(GuiConfigCredentialOrigins.validScopedPayload(payload, types::get)).isFalse();
            assertThat(GuiConfigCredentialOrigins.fields(List.of(scopedSection(fields, payload)))).isEmpty();
        }
        var payload = List.of(good, scoped);
        assertThat(GuiConfigCredentialOrigins.validScopedPayload(payload, types::get)).isTrue();
        var scopes = GuiConfigCredentialOrigins.fields(List.of(scopedSection(fields, payload)));
        assertThat(scopes).containsEntry(address, java.util.Set.of(credential));
        assertThat(GuiConfigCredentialOrigins.retiredFields(scopes, Map.of(address, "https://old.invalid/v1"),
                Map.of(address, "https://old.invalid/alt"))).isEmpty();
        assertThat(GuiConfigCredentialOrigins.retiredFields(scopes, Map.of(address, "https://old.invalid/v1"),
                Map.of(address, "https://new.invalid/v1"))).containsExactly(credential);
    }

    private static GuiConfigContribution scopedSection(List<GuiConfigFieldContribution> fields,
                                                         List<GuiConfigActionPayloadField> payload) {
        var action = new GuiConfigActionContribution("fixture.test", "test", "fixture-test", 1, payload);
        var section = new GuiConfigSectionContribution("fixture.test", "fixture", "", "", null,
                GuiConfigSectionLayout.FIELD_LIST, 1, List.of(), List.of(action), List.of());
        return new GuiConfigContribution(List.of(), fields, List.of(section));
    }

    @Test
    @DisplayName("缺席配置能力仅替换选项标签，保留默认值、条件与秘密属性")
    void unavailableOptionsKeepTheirConfigurationContract() {
        var field = new GuiConfigFieldContribution(
                "consumer.engine",
                "consumer",
                "label",
                "help",
                "consumer",
                GuiConfigFieldType.ENUM,
                "remote",
                7,
                true,
                GuiConfigEffect.PROCESS_RESTART,
                List.of("remote", "local"),
                List.of(GuiConfigCondition.isTrue("consumer.enabled")),
                List.of(),
                null,
                null,
                true,
                Map.of("remote", "remote.label", "local", "local.label"),
                List.of(GuiConfigCondition.isTrue("consumer.enabled"))
        );
        var requirement = new GuiConfigOptionRequirement("consumer.engine", "remote", "fixture.configuration", "remote.unavailable");
        var contribution = new GuiConfigContribution(
                List.of(),
                List.of(field),
                List.of(),
                java.util.Set.of(),
                List.of(requirement)
        );
        var resolved = contribution.resolveOptions(java.util.Set.of());
        assertThat(resolved.fields().get(0)).usingRecursiveComparison()
                .ignoringFields("enumValueLabelKeys").isEqualTo(field);
        assertThat(resolved.fields().get(0).enumValueLabelKeys())
                .containsEntry("remote", "remote.unavailable").containsEntry("local", "local.label");
        assertThat(contribution.resolveOptions(java.util.Set.of("fixture.configuration"))).isSameAs(contribution);
        assertThat(field.enumValueLabelKeys()).containsEntry("remote", "remote.label");
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new GuiConfigContribution(List.of(), List.of(field), List.of(), java.util.Set.of(),
                        List.of(new GuiConfigOptionRequirement("foreign.engine", "remote", "fixture.configuration", "missing"))));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> new GuiConfigContribution(List.of(), List.of(field), List.of(), java.util.Set.of(),
                        List.of(requirement, requirement)));
    }

    @Test
    @DisplayName("条件必填使用完整草稿，敏感空框仅在有可沿用凭据时通过")
    void conditionalRequiredValuesUseTheDraft() {
        var optional = new GuiConfigFieldContribution("demo.value", "demo", "value",
                GuiConfigFieldType.STRING, "", 1);
        var required = optional.requiredWhen(GuiConfigCondition.isTrue("demo.enabled"));
        assertThat(optional.missingRequiredValue(java.util.Map.of())).isFalse();
        assertThat(required.missingRequiredValue(java.util.Map.of("demo.enabled", "false"))).isFalse();
        for (String blank : List.of("", " \t", "\u3000")) {
            assertThat(required.missingRequiredValue(java.util.Map.of(
                    "demo.enabled", "true", "demo.value", blank))).isTrue();
        }
        assertThat(required.missingRequiredValue(java.util.Map.of(
                "demo.enabled", "true", "demo.value", "fixture/custom"))).isFalse();
        var both = optional.requiredWhen(GuiConfigCondition.isTrue("demo.enabled"),
                GuiConfigCondition.equalsTo("demo.mode", "custom"));
        assertThat(both.missingRequiredValue(java.util.Map.of("demo.enabled", "true"))).isFalse();
        assertThat(both.missingRequiredValue(java.util.Map.of(
                "demo.enabled", "true", "demo.mode", "custom"))).isTrue();
        var secret = new GuiConfigFieldContribution("demo.secret", "demo", "secret",
                GuiConfigFieldType.PASSWORD, "", 1).requiredWhen(GuiConfigCondition.isTrue("demo.enabled"));
        assertThat(secret.missingRequiredValue(Map.of("demo.enabled", "true"), false)).isTrue();
        assertThat(secret.missingRequiredValue(Map.of("demo.enabled", "true"), true)).isFalse();
        assertThat(secret.missingRequiredValue(Map.of("demo.enabled", "false"), false)).isFalse();
        assertThat(secret.missingRequiredValue(Map.of("demo.enabled", "true", "demo.secret", "fixture-secret"), false)).isFalse();
        assertThat(required.missingRequiredValue(Map.of("demo.enabled", "true"), true)).isTrue();
    }

    @Test
    @DisplayName("空列表与可选文本按纯数据模型安全归一化")
    void nullListsAndOptionalTextAreNormalized() {
        GuiConfigContribution contribution = new GuiConfigContribution(null, null, null);
        GuiConfigGroupContribution group = new GuiConfigGroupContribution("demo", "group.label", "  ", 10, true);
        GuiConfigFieldContribution field = new GuiConfigFieldContribution(
                "demo.token",
                GuiConfigGroups.NOTIFICATION,
                "field.label",
                null,
                "  ",
                GuiConfigFieldType.STRING,
                null,
                20,
                false,
                null,
                null,
                null,
                null,
                null,
                null);

        assertThat(contribution.groups()).isEmpty();
        assertThat(contribution.fields()).isEmpty();
        assertThat(contribution.sections()).isEmpty();
        assertThat(group.i18nNamespace()).isNull();
        assertThat(field.helpKey()).isEmpty();
        assertThat(field.i18nNamespace()).isNull();
        assertThat(field.defaultValue()).isEmpty();
        assertThat(field.enumValues()).isEmpty();
        assertThat(field.enumValueLabelKeys()).isEmpty();
        assertThat(field.enabledWhen()).isEmpty();
        assertThat(field.visibleWhen()).isEmpty();
        assertThat(field.contributesGroupVisibility()).isTrue();
        assertThat(field.effect()).isEqualTo(GuiConfigEffect.BACKEND_RESTART);
    }

    @Test
    @DisplayName("字段元数据保留分组、类型、排序、敏感标记与条件")
    void fieldMetadataIsCarriedAsPureData() {
        GuiConfigFieldContribution field = new GuiConfigFieldContribution(
                "demo.mode",
                GuiConfigGroups.PLUGINS,
                "field.mode.label",
                "field.mode.help",
                "demo",
                GuiConfigFieldType.ENUM,
                "auto",
                30,
                true,
                GuiConfigEffect.PROCESS_RESTART,
                List.of("auto", "manual"),
                List.of(GuiConfigCondition.isTrue("demo.enabled")),
                List.of(GuiConfigCondition.notBlank("demo.token")),
                1,
                10);

        assertThat(field.key()).isEqualTo("demo.mode");
        assertThat(field.groupId()).isEqualTo(GuiConfigGroups.PLUGINS);
        assertThat(field.type()).isEqualTo(GuiConfigFieldType.ENUM);
        assertThat(field.defaultValue()).isEqualTo("auto");
        assertThat(field.order()).isEqualTo(30);
        assertThat(field.sensitive()).isTrue();
        assertThat(field.effect()).isEqualTo(GuiConfigEffect.PROCESS_RESTART);
        assertThat(field.enumValues()).containsExactly("auto", "manual");
        assertThat(field.enumValueLabelKeys()).isEmpty();
        assertThat(field.enabledWhen()).containsExactly(
                new GuiConfigCondition("demo.enabled", GuiConfigConditionOperator.TRUE, null));
        assertThat(field.visibleWhen()).containsExactly(
                new GuiConfigCondition("demo.token", GuiConfigConditionOperator.NOT_BLANK, null));
        assertThat(field.minValue()).isEqualTo(1);
        assertThat(field.maxValue()).isEqualTo(10);
        assertThat(field.contributesGroupVisibility()).isTrue();
    }

    @Test
    @DisplayName("PASSWORD 类型始终归一为敏感字段")
    void passwordTypeIsAlwaysNormalizedToSensitive() {
        GuiConfigFieldContribution field = new GuiConfigFieldContribution(
                "demo.secret",
                GuiConfigGroups.PLUGINS,
                "field.secret.label",
                "field.secret.help",
                GuiConfigFieldType.PASSWORD,
                "",
                40,
                false,
                GuiConfigEffect.HOT_RELOAD);

        assertThat(field.type()).isEqualTo(GuiConfigFieldType.PASSWORD);
        assertThat(field.sensitive()).isTrue();
    }

    @Test
    @DisplayName("条件工厂只产生 key/operator/value 三元组")
    void conditionFactoriesCreatePureTriples() {
        assertThat(GuiConfigCondition.isFalse("a"))
                .isEqualTo(new GuiConfigCondition("a", GuiConfigConditionOperator.FALSE, null));
        assertThat(GuiConfigCondition.equalsTo("b", "x"))
                .isEqualTo(new GuiConfigCondition("b", GuiConfigConditionOperator.EQUALS, "x"));
        assertThat(GuiConfigCondition.notEqualsTo("c", "y"))
                .isEqualTo(new GuiConfigCondition("c", GuiConfigConditionOperator.NOT_EQUALS, "y"));
        assertThat(GuiConfigCondition.blank("d"))
                .isEqualTo(new GuiConfigCondition("d", GuiConfigConditionOperator.BLANK, null));
    }

    @Test
    @DisplayName("section/action/preset/layout 元数据保持纯数据形态")
    void sectionActionPresetLayoutMetadataIsCarriedAsPureData() {
        GuiConfigFieldLayoutContribution layout = new GuiConfigFieldLayoutContribution(
                "demo.token", "main", "card.main", "  ", 20);
        GuiConfigSectionNoticeContribution notice = new GuiConfigSectionNoticeContribution(
                "demo.notice", "section.notice", "  ", null, 5);
        GuiConfigActionPayloadField payload = new GuiConfigActionPayloadField(
                "settings.enabled", "demo.enabled", GuiConfigActionPayloadType.BOOLEAN);
        GuiConfigActionContribution action = new GuiConfigActionContribution(
                "test",
                "action.test.label",
                "action.test.help",
                "demo",
                "demo-test",
                45_000,
                30,
                List.of(payload));
        GuiConfigPresetContribution preset = new GuiConfigPresetContribution(
                "default",
                "preset.default.label",
                "preset.default.help",
                "demo",
                40,
                "demo.endpoint",
                "https://example.test",
                Map.of("demo.endpoint", "https://example.test"));
        GuiConfigSectionContribution section = new GuiConfigSectionContribution(
                "demo.main",
                GuiConfigGroups.PLUGINS,
                "section.title",
                "section.help",
                "demo",
                "section.layout.label",
                "section.layout.help",
                "",
                "",
                List.of(notice),
                GuiConfigSectionLayout.CARD_SWITCHER,
                50,
                List.of(layout),
                List.of(action),
                List.of(preset));

        assertThat(layout.i18nNamespace()).isNull();
        assertThat(payload.valueType()).isEqualTo(GuiConfigActionPayloadType.BOOLEAN);
        assertThat(payload.literalValue()).isEmpty();
        assertThat(action.payloadFields()).containsExactly(payload);
        assertThat(action.cardId()).isNull();
        assertThat(action.sendingNoticeKey()).isEmpty();
        assertThat(action.resultRules()).isEmpty();
        assertThat(action.resultSummary()).isNull();
        assertThat(preset.values()).containsEntry("demo.endpoint", "https://example.test");
        assertThat(preset.lockedFieldKeys()).containsExactly("demo.endpoint");
        assertThat(preset.matchMode()).isEqualTo(GuiConfigPresetMatchMode.EQUALS_IGNORE_CASE);
        assertThat(preset.cardId()).isNull();
        assertThat(section.sectionId()).isEqualTo("demo.main");
        assertThat(section.groupId()).isEqualTo(GuiConfigGroups.PLUGINS);
        assertThat(section.layout()).isEqualTo(GuiConfigSectionLayout.CARD_SWITCHER);
        assertThat(section.layoutLabelKey()).isEqualTo("section.layout.label");
        assertThat(section.presetLabelKey()).isEmpty();
        assertThat(section.notices()).containsExactly(notice);
        assertThat(section.mergeable()).isFalse();
        assertThat(section.contributesGroupVisibility()).isTrue();
        assertThat(notice.i18nNamespace()).isNull();
        assertThat(notice.style()).isEqualTo(GuiConfigSectionNoticeStyle.HINT);
        assertThat(section.fieldLayouts()).containsExactly(layout);
        assertThat(section.actions()).containsExactly(action);
        assertThat(section.presets()).containsExactly(preset);
    }

    @Test
    @DisplayName("action payload 支持声明字面量而不绑定配置字段")
    void actionPayloadCanUseLiteralValue() {
        GuiConfigActionPayloadField payload = GuiConfigActionPayloadField.literal(
                "channel.enabled", "true", GuiConfigActionPayloadType.BOOLEAN);

        assertThat(payload.payloadPath()).isEqualTo("channel.enabled");
        assertThat(payload.fieldKey()).isNull();
        assertThat(payload.literalValue()).isEqualTo("true");
        assertThat(payload.valueType()).isEqualTo(GuiConfigActionPayloadType.BOOLEAN);
    }

    @Test
    @DisplayName("action 结果规则与摘要声明保持纯数据归一化")
    void actionResultRulesArePureData() {
        GuiConfigActionResultCondition condition = GuiConfigActionResultCondition.jsonGreaterThan("succeeded", 0);
        GuiConfigActionResultArgument argument = GuiConfigActionResultArgument.summary();
        GuiConfigActionResultRule rule = new GuiConfigActionResultRule(
                "notice.partial", "  ", 20, List.of(condition), List.of(argument));
        GuiConfigActionResultSummary summary = GuiConfigActionResultSummary.nonSuccessItems(
                "results", "channel", "status", "OK", "detail");

        assertThat(condition.source()).isEqualTo(GuiConfigActionResultSource.JSON);
        assertThat(condition.operator()).isEqualTo(GuiConfigActionResultOperator.GREATER_THAN);
        assertThat(condition.value()).isEqualTo("0");
        assertThat(argument.source()).isEqualTo(GuiConfigActionResultSource.SUMMARY);
        assertThat(rule.i18nNamespace()).isNull();
        assertThat(rule.conditions()).containsExactly(condition);
        assertThat(rule.arguments()).containsExactly(argument);
        assertThat(summary.arrayPath()).isEqualTo("results");
        assertThat(summary.statusPath()).isEqualTo("status");
        assertThat(summary.successStatus()).isEqualTo("OK");
    }

    @Test
    @DisplayName("action 结果源不提供原始响应正文")
    void actionResultSourcesExcludeRawResponseBodies() {
        assertThat(GuiConfigActionResultSource.values())
                .extracting(Enum::name)
                .containsExactly(
                        "REACHABLE",
                        "HTTP_2XX",
                        "HTTP_STATUS",
                        "HTTP_STATUS_TEXT",
                        "JSON",
                        "SUMMARY")
                .doesNotContain("RAW_BODY");
    }
}
