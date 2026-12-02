package top.sywyar.pixivdownload.plugin.api.gui;

import java.io.IOException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.regex.Pattern;

/** 保存插件设置时维护地址与来源受限凭据的一致性。 */
public final class GuiConfigCredentialOrigins {
    private static final Pattern PAYLOAD_SEGMENT = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private GuiConfigCredentialOrigins() {}

    /**
     * 查找插件正式声明的、同一 owner 的地址与凭据映射。
     * @param contributions 同一插件的设置贡献
     * @return 按来源地址字段分组的凭据字段名
     */
    public static Map<String, Set<String>> fields(List<GuiConfigContribution> contributions) {
        var declared = declaredFields(contributions);
        Map<String, Set<String>> scoped = new LinkedHashMap<>();
        for (var contribution : contributions) {
            for (var section : contribution.sections()) {
                for (var action : section.actions()) {
                    if (!validScopedPayload(action.payloadFields(), key -> {
                        var field = declared.get(key);
                        return field == null ? null : field.sensitive() ? GuiConfigFieldType.PASSWORD : field.type();
                    })) continue;
                    for (var mapping : action.payloadFields()) {
                        if (mapping.credentialOriginFieldKey() != null) {
                            scoped.computeIfAbsent(mapping.credentialOriginFieldKey(), ignored -> new LinkedHashSet<>())
                                    .add(mapping.fieldKey());
                        }
                    }
                }
            }
        }
        return scoped;
    }

    private static Map<String, GuiConfigFieldContribution> declaredFields(List<GuiConfigContribution> contributions) {
        Map<String, GuiConfigFieldContribution> declared = new LinkedHashMap<>();
        Set<String> conflicts = new LinkedHashSet<>();
        for (var contribution : contributions) {
            for (var field : contribution.fields()) {
                if (declared.putIfAbsent(field.key(), field) != null) conflicts.add(field.key());
            }
        }
        declared.keySet().removeAll(conflicts);
        return declared;
    }

    /**
     * 供桌面动作准入和持久化共同校验来源受限的载荷。普通动作沿用各自的载荷校验。
     * @param payload 动作的完整载荷映射
     * @param fieldType 同 owner 字段类型查询，未知字段为空，所有敏感字段为 PASSWORD
     * @return 载荷是否符合来源受限凭据规则
     */
    public static boolean validScopedPayload(List<GuiConfigActionPayloadField> payload,
                                             Function<String, GuiConfigFieldType> fieldType) {
        if (payload.stream().noneMatch(field -> field.credentialOriginFieldKey() != null)) return true;
        var paths = new LinkedHashSet<String>();
        for (var field : payload) {
            String path = field.payloadPath();
            if (path == null || path.length() > 256) return false;
            String[] segments = path.split("\\.", -1);
            if (segments.length > 8) return false;
            for (String segment : segments) if (!PAYLOAD_SEGMENT.matcher(segment).matches()) return false;
            for (String other : paths) {
                if (path.equals(other) || path.startsWith(other + ".") || other.startsWith(path + ".")) return false;
            }
            paths.add(path);
            if (field.fieldKey() == null ? field.literalValue().isBlank() : fieldType.apply(field.fieldKey()) == null) {
                return false;
            }
            String origin = field.credentialOriginFieldKey();
            if (origin != null && (fieldType.apply(field.fieldKey()) != GuiConfigFieldType.PASSWORD
                    || fieldType.apply(origin) != GuiConfigFieldType.STRING
                    || payload.stream().noneMatch(target -> origin.equals(target.fieldKey())
                            && target.valueType() == GuiConfigActionPayloadType.STRING))) return false;
        }
        return true;
    }

    /**
     * 根据即将写入的地址解析需要清退的凭据。
     * @param scopes 同 owner 的地址与凭据映射
     * @param saved 已保存的地址
     * @param updates 即将保存的值
     * @return 地址换源后失效的凭据键
     */
    public static Set<String> retiredFields(Map<String, Set<String>> scopes, Map<String, String> saved,
                                            Map<String, String> updates) {
        Set<String> retired = new LinkedHashSet<>();
        scopes.forEach((address, keys) -> {
            if (updates.containsKey(address) && GuiConfigActionPayloadField.originChanged(saved.get(address), updates.get(address))) {
                retired.addAll(keys);
            }
        });
        return retired;
    }

    /**
     * 按同一 owner 的有效草稿校验必填规则，仅返回缺少的字段名。
     * @param host 配置与凭据宿主
     * @param plugins 当前可信插件快照
     * @param owner 插件 id
     * @param draft 该 owner 已准入的草稿值
     * @param cleared 显式请求清除的凭据字段
     * @return 未满足必填规则的字段名
     * @throws IOException 无法读取校验所需的配置或凭据
     */
    public static Set<String> missingRequiredFields(DesktopUiHost host, List<DesktopUiPluginSnapshot> plugins,
                                                    String owner, Map<String, String> draft, Set<String> cleared)
            throws IOException {
        var plugin = plugins.stream().filter(source -> owner.equals(source.id())).findFirst().orElse(null);
        if (plugin == null) return Set.of();
        var definitions = declaredFields(plugin.configContributions());
        definitions.keySet().retainAll(draft.keySet());
        var values = new LinkedHashMap<>(draft);
        cleared.forEach(key -> values.put(key, ""));
        var needed = neededStoredCredentials(definitions, values, cleared);
        if (!needed.isEmpty()) {
            var scopes = fields(plugin.configContributions());
            scopes.entrySet().removeIf(entry -> java.util.Collections.disjoint(entry.getValue(), needed));
            host.applicationConfig().withWriteLock(() -> host.withCredentialLocks(Set.of(owner), () -> {
                var retired = scopes.isEmpty() ? Set.<String>of() : retiredFields(scopes,
                        effectiveAddresses(host.pluginConfig(owner), plugin, scopes.keySet()), values);
                needed.removeAll(retired);
                mergeStoredCredentials(host, owner, values, needed);
            }));
        }
        return missingRequired(definitions.values(), values);
    }

    private static Set<String> neededStoredCredentials(Map<String, GuiConfigFieldContribution> definitions,
                                                        Map<String, String> values, Set<String> cleared) {
        Set<String> needed = new LinkedHashSet<>();
        java.util.function.Predicate<String> unknown = key -> definitions.containsKey(key)
                && definitions.get(key).sensitive() && !cleared.contains(key)
                && values.getOrDefault(key, "").isBlank();
        for (var field : definitions.values()) {
            var conditions = field.requiredWhen();
            if (conditions.isEmpty() || !values.getOrDefault(field.key(), "").isBlank()) continue;
            if (conditions.stream().anyMatch(condition -> !unknown.test(condition.key()) && !condition.matches(values))) continue;
            if (unknown.test(field.key())) needed.add(field.key());
            conditions.stream().map(GuiConfigCondition::key).filter(unknown).forEach(needed::add);
        }
        return needed;
    }

    private static void mergeStoredCredentials(DesktopUiHost host, String owner, Map<String, String> values,
                                               Set<String> needed) throws IOException {
        if (needed.isEmpty()) return;
        var stored = host.readCredentials(owner);
        needed.forEach(key -> values.put(key, stored.getOrDefault(key, "")));
    }

    private static Set<String> missingRequired(Collection<GuiConfigFieldContribution> definitions,
                                                Map<String, String> values) {
        Set<String> missing = new LinkedHashSet<>();
        for (var field : definitions) {
            if (field.missingRequiredValue(values)) missing.add(field.key());
        }
        return missing;
    }

    /** 草稿的凭据来源与实际写入目标不同。 */
    public static final class DraftOriginConflict extends IOException {
        /** 使用不含地址和凭据值的错误说明。 */
        public DraftOriginConflict() {
            super("Credential draft origin changed before save");
        }
    }

    /**
     * 持有配置文件写锁时保存桌面草稿。来源比对和写入共用 owner 锁。
     * @param host 配置与凭据宿主
     * @param plugins 当前可信插件快照
     * @param pluginValues 各 owner 即将写入的普通值
     * @param credentialValues 各 owner 明确写入或清除的凭据
     * @param draftAddress 按 owner 和字段读取本次提交草稿的地址
     * @param save 保存回调
     * @return 按 owner 分组的已清退凭据字段
     * @throws IOException 草稿来源冲突、读取或保存失败
     */
    public static Map<String, Set<String>> saveDraft(DesktopUiHost host, List<DesktopUiPluginSnapshot> plugins,
                                                    Map<String, Map<String, String>> pluginValues,
                                                    Map<String, Map<String, String>> credentialValues,
                                                    BiFunction<String, String, String> draftAddress,
                                                    DesktopUiHost.IoOperation save) throws IOException {
        var active = plugins.stream().filter(plugin -> pluginValues.containsKey(plugin.id())
                || credentialValues.containsKey(plugin.id())).toList();
        Map<String, Map<String, GuiConfigFieldContribution>> requiredOwners = new LinkedHashMap<>();
        for (var plugin : active) {
            var definitions = declaredFields(plugin.configContributions());
            definitions.keySet().removeIf(key -> draftAddress.apply(plugin.id(), key) == null);
            if (definitions.values().stream().anyMatch(field -> !field.requiredWhen().isEmpty())) {
                requiredOwners.put(plugin.id(), definitions);
            }
        }
        Set<String> lockedOwners = new LinkedHashSet<>(credentialValues.keySet());
        lockedOwners.addAll(requiredOwners.keySet());
        return save(host, plugins, pluginValues, lockedOwners, () -> {
            for (var plugin : active) {
                String owner = plugin.id();
                var secrets = credentialValues.getOrDefault(owner, Map.of());
                var submitted = pluginValues.getOrDefault(owner, Map.of());
                var scopes = fields(plugin.configContributions());
                var originKeys = scopes.entrySet().stream()
                        .filter(entry -> !java.util.Collections.disjoint(entry.getValue(), secrets.keySet()))
                        .map(Map.Entry::getKey).toList();
                if (!originKeys.isEmpty()) {
                    var existing = effectiveAddresses(host.pluginConfig(owner), plugin, originKeys);
                    for (String address : originKeys) {
                        String destination = submitted.getOrDefault(address, existing.get(address));
                        if (originChanged(draftAddress.apply(owner, address), destination)) {
                            throw new DraftOriginConflict();
                        }
                    }
                }
                var definitions = requiredOwners.get(owner);
                if (definitions != null) {
                    validateSavedDraft(host, plugin, definitions, scopes, submitted, secrets);
                }
            }
        }, save);
    }

    private static void validateSavedDraft(DesktopUiHost host, DesktopUiPluginSnapshot plugin,
                                           Map<String, GuiConfigFieldContribution> definitions,
                                           Map<String, Set<String>> scopes, Map<String, String> submitted,
                                           Map<String, String> secrets) throws IOException {
        Set<String> ordinaryKeys = new LinkedHashSet<>(scopes.keySet());
        definitions.values().stream().filter(field -> !field.sensitive())
                .map(GuiConfigFieldContribution::key).forEach(ordinaryKeys::add);
        var values = effectiveAddresses(host.pluginConfig(plugin.id()), plugin, ordinaryKeys);
        Set<String> known = retiredFields(scopes, values, submitted);
        known.addAll(secrets.keySet());
        values.putAll(submitted);
        values.putAll(secrets);
        mergeStoredCredentials(host, plugin.id(), values, neededStoredCredentials(definitions, values, known));
        var missing = missingRequired(definitions.values(), values);
        if (!missing.isEmpty()) {
            throw new IOException(String.join(", ", missing) + " — " + host.message("desktop.ui.config.required"));
        }
    }

    /**
     * 判断两个 HTTP 地址是否可使用同一来源的凭据。
     * @param first 第一个地址
     * @param second 第二个地址
     * @return 两个可识别地址的协议、主机和有效端口均相同
     */
    public static boolean sameOrigin(String first, String second) {
        return GuiConfigActionPayloadField.sameOrigin(first, second);
    }

    /**
     * 判断编辑前后的地址是否改变了凭据来源，保留相同的空值及未改变的原始值。
     * @param before 变更前地址
     * @param after 变更后地址
     * @return 凭据来源变化时为真
     */
    public static boolean originChanged(String before, String after) {
        return GuiConfigActionPayloadField.originChanged(before, after);
    }

    private static Map<String, String> effectiveAddresses(DesktopUiHost.ConfigFile file, DesktopUiPluginSnapshot plugin,
                                                           Collection<String> addresses) throws IOException {
        var values = new LinkedHashMap<>(file.readAll(addresses));
        for (var contribution : plugin.configContributions()) {
            for (var field : contribution.fields()) {
                if (addresses.contains(field.key())) values.putIfAbsent(field.key(), field.defaultValue());
            }
        }
        return values;
    }

    /**
     * 持有配置文件写锁时执行保存。在新地址可见前清除旧来源凭据及旧配置残留；
     * 保存回调按原有流程写入配置以及本次明确填写的凭据。
     * @param host 配置与凭据宿主
     * @param plugins 当前可信插件快照
     * @param pluginValues 各 owner 即将写入的配置值
     * @param credentialOwners 保存回调本身会修改的凭据 owner
     * @param save 完整保存操作
     * @return 按 owner 分组的已清退凭据字段
     * @throws IOException 读取、保存或清理失败
     */
    public static Map<String, Set<String>> save(DesktopUiHost host, List<DesktopUiPluginSnapshot> plugins,
                                                Map<String, Map<String, String>> pluginValues,
                                                Collection<String> credentialOwners,
                                                DesktopUiHost.IoOperation save) throws IOException {
        return save(host, plugins, pluginValues, credentialOwners, () -> {}, save);
    }

    private static Map<String, Set<String>> save(DesktopUiHost host, List<DesktopUiPluginSnapshot> plugins,
                                                 Map<String, Map<String, String>> pluginValues,
                                                 Collection<String> credentialOwners, DesktopUiHost.IoOperation verify,
                                                 DesktopUiHost.IoOperation save) throws IOException {
        Map<DesktopUiPluginSnapshot, Map<String, Set<String>>> scopesByPlugin = new LinkedHashMap<>();
        Set<String> owners = new LinkedHashSet<>(credentialOwners);
        for (var plugin : plugins) {
            var values = pluginValues.get(plugin.id());
            if (values == null || values.isEmpty()) continue;
            var scopes = fields(plugin.configContributions());
            scopes.keySet().retainAll(values.keySet());
            if (!scopes.isEmpty()) {
                scopesByPlugin.put(plugin, scopes);
                owners.add(plugin.id());
            }
        }
        Map<String, Retirement> retired = new LinkedHashMap<>();
        host.withCredentialLocks(owners, () -> {
            verify.run();
            for (var entry : scopesByPlugin.entrySet()) {
                var plugin = entry.getKey();
                String owner = plugin.id();
                var file = host.pluginConfig(owner);
                var saved = effectiveAddresses(file, plugin, entry.getValue().keySet());
                Map<String, String> clears = new LinkedHashMap<>();
                retiredFields(entry.getValue(), saved, pluginValues.get(owner)).forEach(key -> clears.put(key, ""));
                if (!clears.isEmpty()) {
                    retired.put(owner, new Retirement(file, file.snapshot(), host.snapshotCredentials(owner), clears));
                }
            }
            if (retired.isEmpty()) {
                save.run();
                return;
            }
            var yaml = host.applicationConfig();
            var yamlSnapshot = yaml.snapshot();
            try {
                for (var entry : retired.entrySet()) {
                    var retirement = entry.getValue();
                    var keys = retirement.clears().keySet();
                    retirement.file().removeAll(keys);
                    yaml.removeAll(keys);
                    if (!retirement.file().readAll(keys).isEmpty() || !yaml.readAll(keys).isEmpty()) {
                        throw new IOException("Legacy scoped credential cleanup failed for " + entry.getKey());
                    }
                    host.updateCredentials(entry.getKey(), retirement.clears());
                }
                save.run();
            } catch (IOException | RuntimeException failure) {
                for (var entry : retired.entrySet()) {
                    var retirement = entry.getValue();
                    try {
                        retirement.file().restore(retirement.config());
                        host.restoreCredentials(entry.getKey(), retirement.credentials());
                    } catch (IOException rollback) {
                        failure.addSuppressed(rollback);
                    }
                }
                try {
                    yaml.restore(yamlSnapshot);
                } catch (IOException rollback) {
                    failure.addSuppressed(rollback);
                }
                throw failure;
            }
        });
        var retiredKeys = new LinkedHashMap<String, Set<String>>();
        retired.forEach((owner, retirement) -> retiredKeys.put(owner, Set.copyOf(retirement.clears().keySet())));
        return Map.copyOf(retiredKeys);
    }

    private record Retirement(DesktopUiHost.ConfigFile file, DesktopUiHost.ConfigSnapshot config,
                              DesktopUiHost.CredentialSnapshot credentials, Map<String, String> clears) {}
}
