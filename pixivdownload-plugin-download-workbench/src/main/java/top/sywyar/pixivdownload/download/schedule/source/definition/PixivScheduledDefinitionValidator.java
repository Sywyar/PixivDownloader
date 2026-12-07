package top.sywyar.pixivdownload.download.schedule.source.definition;

import tools.jackson.databind.JsonNode;
import top.sywyar.pixivdownload.download.SearchPageInterval;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledExecutionException;
import top.sywyar.pixivdownload.plugin.api.schedule.execution.ScheduledFailure;

import java.math.BigInteger;
import java.util.Set;

/** Pixiv 来源定义的插件侧业务 schema。 */
public final class PixivScheduledDefinitionValidator {

    private static final String USER_NEW = "user-new";
    private static final String USER_REQUEST = "user-request";
    private static final String SEARCH = "search";
    private static final String SERIES = "series";
    private static final String MY_BOOKMARKS = "my-bookmarks";
    private static final String FOLLOW_LATEST = "follow-latest";
    private static final String COLLECTION = "collection";
    private static final Set<String> EXPLICIT_ITEM_FIELDS = Set.of(
            "kind", "id", "pages", "acquisitionMode", "username", "mergeAfterSeriesId");
    private static final long MAX_SAFE_JSON_INTEGER = 9_007_199_254_740_991L;

    private PixivScheduledDefinitionValidator() {
    }

    public static void validate(JsonNode root, String sourceType)
            throws ScheduledExecutionException {
        JsonNode source = root.get("source");
        if (source == null || !source.isObject()) {
            throw invalidDefinition();
        }
        validateAcquisition(source, null);
        switch (sourceType) {
            case USER_NEW, USER_REQUEST -> requirePositiveId(source.get("userId"));
            case SERIES -> requirePositiveId(source.get("seriesId"));
            case COLLECTION -> requirePositiveId(source.get("collectionId"));
            case "explicit-list" -> validateExplicitList(root, source);
            case SEARCH -> validateSearchSource(source);
            case MY_BOOKMARKS -> validateBookmarksSource(source);
            case FOLLOW_LATEST -> {
                if (source.size() > (source.has("acquisitionMode") ? 1 : 0)) {
                    throw invalidDefinition();
                }
            }
            default -> throw invalidDefinition();
        }
        validateCommonSnapshot(root);
    }

    private static void validateExplicitList(JsonNode root, JsonNode source) throws ScheduledExecutionException {
        if (!"mixed".equals(root.path("kind").asString(null)) || !source.path("acquisitionMode").isString()
                || source.get("acquisitionMode").stringValue().isBlank()) throw invalidDefinition();
        JsonNode works = source.path("works");
        if (!works.isArray() || works.isEmpty() || works.size() > 5000) throw invalidDefinition();
        Set<String> keys = new java.util.HashSet<>();
        for (JsonNode work : works) {
            String kind = work.path("kind").asString("");
            JsonNode id = work.path("id");
            if (!work.isObject() || !EXPLICIT_ITEM_FIELDS.containsAll(work.propertyNames())
                    || !Set.of("illust", "novel").contains(kind) || !id.isString() || !id.stringValue().matches("[1-9][0-9]{0,18}")) throw invalidDefinition();
            validateAcquisition(work, source);
            if (work.has("pages")) {
                JsonNode pages = work.get("pages");
                if (!"illust".equals(kind) || !pages.isArray() || pages.isEmpty()) throw invalidDefinition();
                Set<Integer> unique = new java.util.HashSet<>();
                for (JsonNode page : pages) {
                    if (!page.isIntegralNumber() || !page.canConvertToInt() || page.intValue() < 0
                            || !unique.add(page.intValue())) throw invalidDefinition();
                }
            }
            if (work.has("mergeAfterSeriesId")) {
                if (!"novel".equals(kind)) throw invalidDefinition();
                requirePositiveId(work.get("mergeAfterSeriesId"));
            }
            requirePositiveId(id);
            if (!keys.add(kind + ":" + id.stringValue())) throw invalidDefinition();
        }
    }

    private static void validateAcquisition(JsonNode node, JsonNode fallback) throws ScheduledExecutionException {
        String mode = node.path("acquisitionMode").asString(fallback == null ? null
                : fallback.path("acquisitionMode").asString(null));
        if (fallback != null && node.has("acquisitionMode")
                && (!node.get("acquisitionMode").isString() || node.get("acquisitionMode").stringValue().isBlank())) {
            throw invalidDefinition();
        }
        try {
            top.sywyar.pixivdownload.plugin.api.download.type.DownloadAcquisitionMode.fromCode(mode);
        } catch (IllegalArgumentException invalid) {
            throw invalidDefinition();
        }
        JsonNode username = node.has("username") || fallback == null ? node.get("username") : fallback.get("username");
        if (username != null && (!username.isString() || username.stringValue().length() > 512)) throw invalidDefinition();
        if ("user".equals(mode) && (username == null || username.stringValue().isBlank())) throw invalidDefinition();
    }

    private static void validateSearchSource(JsonNode source)
            throws ScheduledExecutionException {
        JsonNode word = source.get("word");
        if (word == null || !word.isString() || word.stringValue().isBlank()) {
            throw invalidDefinition();
        }
        validateEnum(source, "order", Set.of("date_d", "date", "popular_d"));
        validateEnum(source, "mode", Set.of("all", "safe", "r18"));
        validateEnum(source, "sMode", Set.of("s_tag", "s_tc"));
        JsonNode first = source.get("startPage");
        Integer firstPage = optionalInteger(first);
        if (first != null && (firstPage == null || firstPage < 1)) throw invalidDefinition();
        JsonNode rawMaxPages = source.get("maxPages");
        Integer maxPages = optionalInteger(rawMaxPages);
        if (hasNonBlankValue(rawMaxPages)
                && (maxPages == null || maxPages != -1 && (maxPages < 1 || firstPage != null && (long) firstPage + maxPages - 1 > Integer.MAX_VALUE))) {
            throw invalidDefinition();
        }
    }

    private static void validateBookmarksSource(JsonNode source)
            throws ScheduledExecutionException {
        validateEnum(source, "rest", Set.of("show", "hide"));
    }

    private static void validateCommonSnapshot(JsonNode root)
            throws ScheduledExecutionException {
        JsonNode filters = root.get("filters");
        if (filters != null && !filters.isNull()) {
            if (!filters.isObject()) {
                throw invalidDefinition();
            }
            validateEnum(filters, "content", Set.of("all", "safe", "r18plus", "r18", "r18g"));
            validateEnum(filters, "aiFilter", Set.of("all", "exclude", "only"));
            validateEnum(filters, "typeFilter", Set.of("all", "illust", "manga", "ugoira"));
            validateTextArray(filters.get("tagsExact"));
            validateTextArray(filters.get("tagsFuzzy"));
            validateRange(filters, "pagesMin", "pagesMax", 1);
            validateRange(filters, "wordsMin", "wordsMax", 0);
            validateRange(filters, "bookmarksMin", "bookmarksMax", 0);
        }

        JsonNode download = root.get("download");
        if (download != null && !download.isNull()) {
            if (!download.isObject()) {
                throw invalidDefinition();
            }
            try {
                top.sywyar.pixivdownload.download.media.MediaOutputSettings.fromJson(download);
            } catch (IllegalArgumentException invalid) {
                throw invalidDefinition();
            }
            JsonNode interval = download.get("pageDelayMs");
            if (interval != null && !SearchPageInterval.isValid(interval)) {
                throw new ScheduledExecutionException(ScheduledFailure.Category.INVALID_DEFINITION,
                        "schedule.pixiv.page-delay-invalid");
            }
            for (String flag : java.util.List.of("novelMergeDiscoveredSeries", "novelTranslateMerge", "skipHistory", "verifyAfterUpload")) {
                if (download.has(flag) && !download.get(flag).isBoolean()) throw invalidDefinition();
            }
            validateEnum(download, "novelTranslateMergeFormat", Set.of("txt", "html", "epub"));
            validateMinimum(download, "concurrent", 1);
            validateLongMinimum(download, "intervalMs", 0L);
            validateMinimum(download, "imageDelayMs", 0);
            JsonNode collectionId = download.get("collectionId");
            if (hasNonBlankValue(collectionId)) {
                requirePositiveId(collectionId);
            }
        }

        validateMinimum(root, "fetchLimit", 0);
    }

    private static void validateEnum(JsonNode object, String field, Set<String> allowed)
            throws ScheduledExecutionException {
        JsonNode value = object.get(field);
        if (value != null && !value.isNull()
                && (!value.isString() || !allowed.contains(value.stringValue()))) {
            throw invalidDefinition();
        }
    }

    private static void validateTextArray(JsonNode value)
            throws ScheduledExecutionException {
        if (value == null || value.isNull()) {
            return;
        }
        if (!value.isArray()) {
            throw invalidDefinition();
        }
        for (JsonNode item : value) {
            if (!item.isString()) {
                throw invalidDefinition();
            }
        }
    }

    private static void validateRange(
            JsonNode object,
            String minimumField,
            String maximumField,
            int floor) throws ScheduledExecutionException {
        Integer minimum = optionalInteger(object.get(minimumField));
        Integer maximum = optionalInteger(object.get(maximumField));
        if (hasNonBlankValue(object.get(minimumField)) && minimum == null
                || hasNonBlankValue(object.get(maximumField)) && maximum == null
                || minimum != null && minimum < floor
                || maximum != null && maximum < floor
                || minimum != null && maximum != null && minimum > maximum) {
            throw invalidDefinition();
        }
    }

    private static void validateMinimum(JsonNode object, String field, int floor)
            throws ScheduledExecutionException {
        JsonNode raw = object.get(field);
        Integer value = optionalInteger(raw);
        if (hasNonBlankValue(raw) && (value == null || value < floor)) {
            throw invalidDefinition();
        }
    }

    private static void validateLongMinimum(JsonNode object, String field, long floor)
            throws ScheduledExecutionException {
        JsonNode raw = object.get(field);
        Long value = optionalLong(raw);
        if (hasNonBlankValue(raw) && (value == null || value < floor)) {
            throw invalidDefinition();
        }
    }

    private static Integer optionalInteger(JsonNode value) {
        if (!hasNonBlankValue(value)) {
            return null;
        }
        if (value.isIntegralNumber() && value.canConvertToInt()) {
            return value.intValue();
        }
        if (!value.isString()) {
            return null;
        }
        String text = value.stringValue().trim();
        if (!text.matches("-?[0-9]+")) {
            return null;
        }
        try {
            return Integer.valueOf(text);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Long optionalLong(JsonNode value) {
        if (!hasNonBlankValue(value)) {
            return null;
        }
        if (value.isIntegralNumber() && value.canConvertToLong()) {
            return value.longValue();
        }
        if (!value.isString()) {
            return null;
        }
        String text = value.stringValue().trim();
        if (!text.matches("-?[0-9]+")) {
            return null;
        }
        try {
            return Long.valueOf(text);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static boolean hasNonBlankValue(JsonNode value) {
        return value != null && !value.isNull()
                && !(value.isString() && value.stringValue().isBlank());
    }

    private static void requirePositiveId(JsonNode value)
            throws ScheduledExecutionException {
        if (value == null || value.isNull()) {
            throw invalidDefinition();
        }
        if (value.isIntegralNumber()) {
            if (!value.canConvertToLong()
                    || value.longValue() <= 0L
                    || value.longValue() > MAX_SAFE_JSON_INTEGER) {
                throw invalidDefinition();
            }
            return;
        }
        if (!value.isString()) {
            throw invalidDefinition();
        }
        String text = value.stringValue().trim();
        if (!text.matches("[0-9]+")) {
            throw invalidDefinition();
        }
        try {
            BigInteger parsed = new BigInteger(text);
            if (parsed.signum() <= 0 || parsed.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
                throw invalidDefinition();
            }
        } catch (NumberFormatException ignored) {
            throw invalidDefinition();
        }
    }

    private static ScheduledExecutionException invalidDefinition() {
        return new ScheduledExecutionException(
                ScheduledFailure.Category.INVALID_DEFINITION,
                "schedule.pixiv.definition-business-invalid");
    }
}
