package top.sywyar.pixivdownload.core.download;

import java.io.OutputStream;

import java.util.Locale;
import java.util.Objects;
import java.util.function.Consumer;
import top.sywyar.pixivdownload.i18n.NamespaceMessageResolver;

/**
 * 下载执行步骤的测量值，在请求边界按订阅者的语言解析名称。
 * @param namespace 提供方贡献的文案命名空间
 * @param labelKey 当前步骤名称的文案键
 * @param detail 格式、页码等语言无关信息
 * @param unit 计数的单位
 * @param completed 已处理的数量
 * @param total 总量，零表示未知
 * @param failed 当前步骤已失败
 */
public record DownloadStepProgress(String namespace, String labelKey, String detail, Unit unit,
                                   long completed, long total, boolean failed) {
    /** 当前下载的步骤接收器；内部步骤结束时用 null 交还显示位置。 */
    public static final ScopedValue<Consumer<DownloadStepProgress>> CURRENT = ScopedValue.newInstance();

    /** 显示计量单位。 */
    public enum Unit {
        /** 项数。 */ COUNT,
        /** 字节数。 */ BYTES,
        /** 媒体时长，单位为毫秒。 */ MILLISECONDS
    }

    /**
     * 记录正在运行的步骤。
     * @param namespace 文案命名空间
     * @param labelKey 步骤名称键
     * @param detail 格式、页码等补充信息
     * @param unit 计数单位
     * @param completed 已处理数量
     * @param total 总量，零表示未知
     */
    public DownloadStepProgress(String namespace, String labelKey, String detail, Unit unit, long completed, long total) {
        this(namespace, labelKey, detail, unit, completed, total, false);
    }

    /** 校验步骤身份和测量范围。 */
    public DownloadStepProgress {
        if (namespace.isBlank() || labelKey.isBlank()) throw new IllegalArgumentException("Missing step label");
        Objects.requireNonNull(unit);
        if (completed < 0 || total < 0 || (total > 0 && completed > total))
            throw new IllegalArgumentException("Invalid step measurement");
    }

    /**
     * 创建尚无计数的步骤。
     * @param namespace 文案命名空间
     * @param labelKey 步骤名称的文案键
     * @return 总量未知的步骤
     */
    public static DownloadStepProgress stage(String namespace, String labelKey) {
        return new DownloadStepProgress(namespace, labelKey, null, Unit.COUNT, 0, 0);
    }

    /** 在当前下载执行上下文中发布这一步的实测值。 */
    public void report() {
        if (DownloadProgressBudget.MEASUREMENT.isBound()) DownloadProgressBudget.MEASUREMENT.get().measure(completed, total);
        if (CURRENT.isBound()) CURRENT.get().accept(this);
    }

    /** 当前步骤结束，恢复显示执行器的页进度。 */
    public static void clear() {
        if (CURRENT.isBound()) CURRENT.get().accept(null);
    }

    /**
     * 在写入成功后按字节更新子进度。保留输入流自己的整段传输实现。
     * @param output 接收字节的目标
     * @param namespace 提供方文案命名空间
     * @param key 当前步骤的文案键
     * @param detail 页码或格式，不含存储路径
     * @param total 本次传输的预计长度
     * @return 由调用方管理生命周期的输出流
     */
    public static OutputStream measureBytes(OutputStream output, String namespace, String key, String detail, long total) {
        if (!CURRENT.isBound()) return output;
        var listener = CURRENT.get();
        var budget = DownloadProgressBudget.MEASUREMENT.isBound() ? DownloadProgressBudget.MEASUREMENT.get() : null;
        listener.accept(new DownloadStepProgress(namespace, key, detail, Unit.BYTES, 0, total));
        return new java.io.FilterOutputStream(output) {
            private long written;
            private long lastReportTime;

            @Override public void write(int value) throws java.io.IOException {
                out.write(value);
                advance(1);
            }

            @Override public void write(byte[] bytes, int offset, int length) throws java.io.IOException {
                out.write(bytes, offset, length);
                advance(length);
            }

            private void advance(int bytes) {
                written += bytes;
                long now = System.nanoTime();
                if (bytes == 0 || (lastReportTime != 0 && written != total && now - lastReportTime < 100_000_000L)) return;
                // A local file can change while being read. Keep hashing all bytes, even past the original size.
                if (budget != null) budget.measure(written, total);
                listener.accept(new DownloadStepProgress(namespace, key, detail, Unit.BYTES, written, written > total ? 0 : total));
                lastReportTime = now;
            }
        };
    }

    /**
     * 按显示语言解析步骤名称。
     * @param messages 活动插件的文案查询端口
     * @param locale 请求或 SSE 订阅者的语言
     * @return 当前步骤的显示快照
     */
    public Display display(NamespaceMessageResolver messages, Locale locale) {
        String name = messages.resolve(namespace, locale, labelKey).orElse(labelKey);
        return new Display(name, detail == null ? "" : detail, unit, completed, total, failed);
    }

    /**
     * 面向订阅者的步骤显示快照。
     * @param label 已本地化的步骤名称
     * @param detail 格式、页码等补充信息
     * @param unit 计数单位
     * @param completed 已处理数量
     * @param total 总量，零表示未知
     * @param failed 当前步骤已失败
     */
    public record Display(String label, String detail, Unit unit, long completed, long total, boolean failed) {}
}
