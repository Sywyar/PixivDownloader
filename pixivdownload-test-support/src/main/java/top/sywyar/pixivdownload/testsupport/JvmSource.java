package top.sywyar.pixivdownload.testsupport;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** 源码边界检查保留反射字符串，声明解析则同时屏蔽注释与字面量。 */
public final class JvmSource {
    private JvmSource() {}

    private static final Pattern DECLARATION_WHITESPACE = Pattern.compile("\\s+");

    private static final Pattern PACKAGE_DECLARATION = Pattern.compile(
            "(?<!\\p{javaJavaIdentifierPart})package\\s+([\\p{javaJavaIdentifierPart}.]+)");
    private static final Pattern IMPORT_DECLARATION = Pattern.compile(
            "(?<!\\p{javaJavaIdentifierPart})import\\s+(?:static\\s+)?([\\p{javaJavaIdentifierPart}.*]+)");

    private enum SourceState {
        CODE,
        LINE_COMMENT,
        BLOCK_COMMENT,
        STRING,
        TEXT_BLOCK,
        CHARACTER
    }

    public static String normalizedDeclarationCode(String source) {
        String code = maskCommentsAndLiterals(source);
        // 按完整空白段扫描，避免从被遮蔽文本的每个空白位置重复搜索点号。
        return DECLARATION_WHITESPACE.matcher(code).replaceAll(match ->
                (match.start() > 0 && code.charAt(match.start() - 1) == '.')
                        || (match.end() < code.length() && code.charAt(match.end()) == '.')
                        ? "" : match.group());
    }

    /** 声明从已屏蔽字面量的源码提取，反射类名只参与引用检查。 */
    public static String packageName(String declarations) {
        var matcher = PACKAGE_DECLARATION.matcher(declarations);
        return matcher.find() ? matcher.group(1) : "";
    }

    public static Set<String> importedNames(String declarations) {
        var imports = new LinkedHashSet<String>();
        var matcher = IMPORT_DECLARATION.matcher(declarations);
        while (matcher.find()) {
            imports.add(matcher.group(1));
        }
        return imports;
    }

    /** 同一文件的候选筛选与最终检查使用同一份规范化声明。 */
    public record References(String code, String packageName, Set<String> imports) {}

    public static References references(String source) {
        String declarations = normalizedDeclarationCode(source);
        return new References(stripComments(source) + "\n" + declarations,
                packageName(declarations), importedNames(declarations));
    }

    public static String referenceCode(String source) {
        return stripComments(source) + "\n" + normalizedDeclarationCode(source);
    }

    public static String commentText(String source) {
        String codeWithoutComments = stripComments(source);
        StringBuilder comments = new StringBuilder(source.length());
        for (int index = 0; index < source.length(); index++) {
            char original = source.charAt(index);
            if (original != codeWithoutComments.charAt(index)) {
                comments.append(original);
            } else {
                appendMasked(comments, original);
            }
        }
        return comments.toString();
    }

    public static String stripComments(String source) {
        return sanitizeSource(source, true);
    }

    public static String maskCommentsAndLiterals(String source) {
        return sanitizeSource(source, false);
    }

    private static String sanitizeSource(String source, boolean preserveLiterals) {
        StringBuilder sanitized = new StringBuilder(source.length());
        SourceState state = SourceState.CODE;
        int index = 0;
        while (index < source.length()) {
            char current = source.charAt(index);
            switch (state) {
                case CODE -> {
                    if (current == '/' && index + 1 < source.length()) {
                        char next = source.charAt(index + 1);
                        if (next == '/' || next == '*') {
                            appendMasked(sanitized, current);
                            appendMasked(sanitized, next);
                            index += 2;
                            state = next == '/' ? SourceState.LINE_COMMENT : SourceState.BLOCK_COMMENT;
                            continue;
                        }
                    }
                    if (startsWithTripleQuote(source, index)) {
                        appendLiteral(sanitized, '"', preserveLiterals);
                        appendLiteral(sanitized, '"', preserveLiterals);
                        appendLiteral(sanitized, '"', preserveLiterals);
                        index += 3;
                        state = SourceState.TEXT_BLOCK;
                        continue;
                    }
                    if (current == '"' || current == '\'') {
                        appendLiteral(sanitized, current, preserveLiterals);
                    } else {
                        sanitized.append(current);
                    }
                    index++;
                    if (current == '"') {
                        state = SourceState.STRING;
                    } else if (current == '\'') {
                        state = SourceState.CHARACTER;
                    }
                }
                case LINE_COMMENT -> {
                    appendMasked(sanitized, current);
                    index++;
                    if (current == '\n' || current == '\r') {
                        state = SourceState.CODE;
                    }
                }
                case BLOCK_COMMENT -> {
                    if (current == '*' && index + 1 < source.length()
                            && source.charAt(index + 1) == '/') {
                        appendMasked(sanitized, current);
                        appendMasked(sanitized, '/');
                        index += 2;
                        state = SourceState.CODE;
                    } else {
                        appendMasked(sanitized, current);
                        index++;
                    }
                }
                case STRING, CHARACTER -> {
                    appendLiteral(sanitized, current, preserveLiterals);
                    index++;
                    if (current == '\\' && index < source.length()) {
                        appendLiteral(
                                sanitized, source.charAt(index++), preserveLiterals);
                    } else if (current == (state == SourceState.STRING ? '"' : '\'')) {
                        state = SourceState.CODE;
                    }
                }
                case TEXT_BLOCK -> {
                    if (startsWithTripleQuote(source, index)) {
                        appendLiteral(sanitized, '"', preserveLiterals);
                        appendLiteral(sanitized, '"', preserveLiterals);
                        appendLiteral(sanitized, '"', preserveLiterals);
                        index += 3;
                        state = SourceState.CODE;
                    } else {
                        appendLiteral(sanitized, current, preserveLiterals);
                        index++;
                        if (current == '\\' && index < source.length()) {
                            appendLiteral(
                                    sanitized,
                                    source.charAt(index++),
                                    preserveLiterals);
                        }
                    }
                }
            }
        }
        return sanitized.toString();
    }

    private static void appendLiteral(StringBuilder output,
                                      char value,
                                      boolean preserveLiterals) {
        if (preserveLiterals) {
            output.append(value);
        } else {
            appendMasked(output, value);
        }
    }

    private static boolean startsWithTripleQuote(String source, int index) {
        return index + 2 < source.length()
                && source.charAt(index) == '"'
                && source.charAt(index + 1) == '"'
                && source.charAt(index + 2) == '"';
    }

    private static void appendMasked(StringBuilder output, char value) {
        output.append(value == '\n' || value == '\r' ? value : ' ');
    }
}
