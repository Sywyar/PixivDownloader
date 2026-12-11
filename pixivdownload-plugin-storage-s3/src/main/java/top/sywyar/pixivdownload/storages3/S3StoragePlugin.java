package top.sywyar.pixivdownload.storages3;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import top.sywyar.pixivdownload.plugin.api.gui.*;
import top.sywyar.pixivdownload.plugin.api.plugin.*;
import top.sywyar.pixivdownload.plugin.api.web.I18nContribution;
import top.sywyar.pixivdownload.plugin.api.schema.*;

@top.sywyar.pixivdownload.core.asset.storage.WorkStorageProvider.Protocol(S3Target.SCHEME)
public final class S3StoragePlugin implements PixivFeaturePlugin {
    static final String ID = "storage-s3";
    @Override public String id() { return ID; }
    @Override public String displayName() { return "plugin.name"; }
    @Override public String description() { return "plugin.summary"; }
    @Override public String iconKey() { return "folder"; }
    @Override public String colorToken() { return "blue"; }
    @Override public PluginKind kind() { return PluginKind.FEATURE; }
    @Override public List<I18nContribution> i18n() { return List.of(new I18nContribution(ID, "i18n.web.storage-s3")); }

    @Override public List<SchemaContribution> schema() {
        return List.of(new SchemaContribution(List.of(new TableSpec(S3Index.TABLE, List.of(
                new ColumnSpec("object_id", "TEXT", true, null, 1),
                new ColumnSpec("generation", "TEXT", true, null, 0),
                new ColumnSpec("sha256", "TEXT", true, null, 0)), List.of()),
                S3Paths.schema(),
                new TableSpec(S3Index.GARBAGE, List.of(
                        new ColumnSpec("generation", "TEXT", true, null, 1),
                        new ColumnSpec("location_uri", "TEXT", true, null, 0),
                        new ColumnSpec("expires_at", "INTEGER", true, null, 0),
                        new ColumnSpec("collecting", "INTEGER", true, null, 0)),
                        List.of(new IndexSpec("idx_s3_cleanup_due", IndexOrigin.CREATE_INDEX, false, List.of("location_uri", "expires_at"))))),
                List.of(), List.of()));
    }

    @Override public List<SchemaContribution> privateSchema() {
        return List.of(new SchemaContribution(List.of(S3MultipartUploads.schema(), S3StagingJournal.schema()), List.of(), List.of()));
    }

    @Override public List<GuiConfigContribution> guiConfigContributions() {
        var fields = new ArrayList<GuiConfigFieldContribution>();
        fields.add(field("service", GuiConfigFieldType.ENUM, "aws", 10, null));
        fields.add(field("region", GuiConfigFieldType.STRING, S3Target.defaultRegion("aws"), 20, null));
        fields.add(field("bucket", GuiConfigFieldType.STRING, "", 30, null));
        fields.add(field("aws-vpc", GuiConfigFieldType.BOOL, "false", 32, "aws"));
        var vpc = List.of(GuiConfigCondition.equalsTo(ID + ".service", "aws"), GuiConfigCondition.isTrue(ID + ".aws-vpc"));
        fields.add(new GuiConfigFieldContribution(ID + ".aws-vpc-dns", GuiConfigGroups.WORK_STORAGE,
                "aws-vpc-dns.label", "aws-vpc-dns.help", ID, GuiConfigFieldType.STRING, "", 33, false,
                GuiConfigEffect.PROCESS_RESTART, List.of(), List.of(), vpc, null, null)
                .requiredWhen(vpc.toArray(GuiConfigCondition[]::new)));
        fields.add(field("oss-internal", GuiConfigFieldType.BOOL, "false", 35, "oss"));
        for (String vendor : List.of("aws", "oss")) {
            fields.add(new GuiConfigFieldContribution(ID + "." + vendor + "-network-policy", GuiConfigGroups.WORK_STORAGE,
                    "network-policy.label", "network-policy.help", ID, GuiConfigFieldType.ENUM, "direct", 36, false,
                    GuiConfigEffect.PROCESS_RESTART, List.of("direct", "global", "proxy"), List.of(),
                    List.of(GuiConfigCondition.equalsTo(ID + ".service", vendor)), null, null, true,
                    Map.of("direct", "network-policy.direct", "global", "network-policy.global", "proxy", "network-policy.proxy")));
            fields.add(field(vendor + "-access-key", GuiConfigFieldType.PASSWORD, "", 40 + fields.size(), vendor));
            fields.add(field(vendor + "-secret-key", GuiConfigFieldType.PASSWORD, "", 50 + fields.size(), vendor));
        }
        fields.add(new GuiConfigFieldContribution(ID + ".cache-ttl-minutes", GuiConfigGroups.WORK_STORAGE,
                "cache-ttl.label", "cache-ttl.help", ID, GuiConfigFieldType.INT, Integer.toString(S3ReadCache.DEFAULT_TTL_MINUTES),
                70, false, GuiConfigEffect.PROCESS_RESTART, List.of(), List.of(), List.of(), 0, null));
        fields.add(field("verify-after-upload", GuiConfigFieldType.BOOL, "true", 72, null));
        var section = new GuiConfigSectionContribution(ID, GuiConfigGroups.WORK_STORAGE, "plugin.name", "plugin.summary",
                ID, "", "", "preset.label", "preset.help", List.of(), GuiConfigSectionLayout.FIELD_LIST, 320,
                fields.stream().map(f -> new GuiConfigFieldLayoutContribution(f.key(), f.order())).toList(),
                List.of(), List.of(preset("aws", 10), preset("oss", 20)), false, true);
        return List.of(new GuiConfigContribution(List.of(), fields, List.of(section)));
    }

    private static GuiConfigFieldContribution field(String key, GuiConfigFieldType type, String initial, int order, String vendor) {
        String service = ID + ".service";
        List<GuiConfigCondition> visible = List.of();
        if (vendor != null) visible = List.of(GuiConfigCondition.equalsTo(service, vendor));
        // A matched preset already selects the service. Expose the raw selector only to repair an unknown value.
        if (key.equals("service")) visible = List.of(GuiConfigCondition.notEqualsTo(service, "aws"),
                GuiConfigCondition.notEqualsTo(service, "oss"));
        return new GuiConfigFieldContribution(ID + "." + key, GuiConfigGroups.WORK_STORAGE, key + ".label", key + ".help", ID,
                type, initial, order, type == GuiConfigFieldType.PASSWORD, GuiConfigEffect.PROCESS_RESTART,
                type == GuiConfigFieldType.ENUM ? List.of("aws","oss") : List.of(), List.of(),
                visible, null, null);
    }

    private static GuiConfigPresetContribution preset(String vendor, int order) {
        return new GuiConfigPresetContribution(vendor, "preset." + vendor, "preset.help", ID, null, order,
                ID + ".service", vendor, Map.of(ID + ".service", vendor, ID + ".region", S3Target.defaultRegion(vendor)), List.of(ID + ".service"));
    }
}
