package top.sywyar.pixivdownload.ai.protocol;

import java.util.regex.Pattern;

/** 面向日志、界面和调用方的 AI 错误摘要：先脱敏，再压成单行并截断。 */
public final class AiDiagnostics {

    // 兜底脱敏正则：拦截响应正文 / 异常消息中可能回显的密钥碎片。即使来自部分 OpenAI 兼容服务在
    // "invalid API key" 错误体中把请求里的 key 原样回显，这里也能保证不写进日志 / AiException / GUI 文案。
    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)Bearer\\s+[A-Za-z0-9._\\-]+");
    private static final Pattern KEY_FIELD_PATTERN = Pattern.compile(
            "(?i)(\"?(?:api[_-]?key|access[_-]?token|authorization|secret)\"?\\s*[:=]\\s*)\"[^\"]+\"");
    private static final Pattern SK_TOKEN_PATTERN = Pattern.compile("(?i)sk-[A-Za-z0-9_\\-]{10,}");

    private AiDiagnostics() {
    }

    /** 截取异常的可读摘要供日志 / GUI 显示，并按需脱敏 {@code apiKey}。 */
    public static String safeMessage(Throwable t, String apiKey) {
        if (t == null) {
            return "unknown";
        }
        String msg = t.getMessage();
        return redact(msg == null ? t.getClass().getSimpleName() : msg, apiKey);
    }

    public static String httpError(int status, String body, String apiKey) {
        return "HTTP " + status + (body == null || body.isBlank() ? "" : ": " + redact(body, apiKey));
    }

    /**
     * 先把当前请求使用的 {@code apiKey} 字面量替换为 {@code ***}（防止部分服务在错误体中回显），
     * 再用兜底正则盖掉 Bearer token / JSON 字段 {@code "api_key": "..."} / {@code sk-...} 类碎片，
     * 最后压一行并截到 500 字符上限。
     */
    private static String redact(String msg, String apiKey) {
        String s = msg;
        if (apiKey != null && !apiKey.isEmpty()) {
            s = s.replace(apiKey, "***");
            String trimmed = apiKey.trim();
            if (!trimmed.isEmpty() && !trimmed.equals(apiKey)) {
                s = s.replace(trimmed, "***");
            }
        }
        s = BEARER_PATTERN.matcher(s).replaceAll("Bearer ***");
        s = KEY_FIELD_PATTERN.matcher(s).replaceAll("$1\"***\"");
        s = SK_TOKEN_PATTERN.matcher(s).replaceAll("***");
        String oneLine = s.replaceAll("\\s+", " ").trim();
        return oneLine.length() > 500 ? oneLine.substring(0, 500) + "…" : oneLine;
    }
}
