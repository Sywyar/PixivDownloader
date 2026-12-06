package top.sywyar.pixivdownload.translation.api;

import java.util.List;
import java.util.UUID;

/** 可选翻译插件提供的操作；引擎选择属于请求，缺省引擎保持为 ai。 */
public interface NovelTranslationOperations {
    record Request(long novelId, String targetLanguage, int segmentSize, boolean overwrite,
                   String langHint, Long glossaryId, boolean translateBody, boolean translateTitle,
                   boolean translateDescription, String engine) {}
    record SeriesRequest(long seriesId, String targetLanguage, String langHint, Long glossaryId,
                         boolean translateTitle, boolean translateDescription, String engine) {}
    /** langCode 用于语言探测与翻译请求，variantKey 用于读取、导出和内容选择。 */
    record Result(String status, String langCode, String message, boolean truncated, String variantKey) {}
    record SeriesResult(String langCode, String variantKey) {}
    record AutoRequest(long novelId, Long seriesId, String targetLanguage, int segmentSize,
                       boolean mergeAfter, String mergeFormat) {}
    record Status(String phase, long elapsedSeconds, int seriesPending, String langCode,
                  boolean done, boolean failed, String failureReason) {}
    record Engine(String id, String nameKey, boolean available, boolean glossary, boolean freeFormLanguage) {}

    List<Engine> engines();
    Result translate(Request request);
    SeriesResult translateSeries(SeriesRequest request);
    String resolveLanguage(String targetLanguage, String engine);
    void submit(AutoRequest request);
    Status status(long novelId);

    /** 提交自动翻译并返回实际新建或复用的任务 ID。未提供精确任务查询的实现仍可接受提交。 */
    default UUID submitTracked(AutoRequest request) {
        submit(request);
        return null;
    }

    /** 读取指定小说参与的指定任务。任务不存在、已清理或不支持精确查询时返回 null。 */
    default Status status(long novelId, UUID jobId) {
        return null;
    }
}
