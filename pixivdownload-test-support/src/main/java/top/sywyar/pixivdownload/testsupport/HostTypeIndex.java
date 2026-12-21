package top.sywyar.pixivdownload.testsupport;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.util.JavacTask;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/** 一次源码检查内按包查找宿主类型，不跨测试或工作树缓存。 */
public final class HostTypeIndex {
    private final Map<String, Set<String>> packages = new HashMap<>();
    private final Set<String> roots = new LinkedHashSet<>();

    public HostTypeIndex(Set<String> types) {
        if (!types.contains("top.sywyar.pixivdownload.PixivDownloadApplication")) {
            throw new IllegalStateException("Missing host application entry point");
        }
        for (String type : types) {
            roots.add(type.substring(0, type.indexOf('.') + 1));
            for (int dot = type.indexOf('.'); dot >= 0; dot = type.indexOf('.', dot + 1)) {
                packages.computeIfAbsent(type.substring(0, dot), key -> new LinkedHashSet<>());
            }
            packages.get(type.substring(0, type.lastIndexOf('.'))).add(type);
        }
    }

    /** 根据字节码中的二进制名称判断类型归属，包含宿主类型的嵌套类。 */
    public boolean ownsClass(String binaryName) {
        int nested = binaryName.indexOf('$');
        String type = nested < 0 ? binaryName : binaryName.substring(0, nested);
        int dot = type.lastIndexOf('.');
        return dot >= 0 && packages.getOrDefault(type.substring(0, dot), Set.of()).contains(type);
    }

    /** 只做候选筛选。各守卫仍按自己的嵌套类型、同包和本地类型规则作最终判断。 */
    public Set<String> candidates(JvmSource.References refs) {
        String code = refs.code();
        var matches = new LinkedHashSet<>(packages.getOrDefault(refs.packageName(), Set.of()));
        for (String name : refs.imports()) {
            if (name.endsWith(".*")) {
                matches.addAll(packages.getOrDefault(name.substring(0, name.length() - 2), Set.of()));
            }
            collectQualifiedTypes(name, 0, matches);
        }
        // 允许类名前后紧邻任意字符，兼容查找反射类名子串的守卫。
        for (String root : roots) {
            for (int start = code.indexOf(root); start >= 0; start = code.indexOf(root, start + 1)) {
                collectQualifiedTypes(code, start, matches);
            }
        }
        return matches;
    }

    private void collectQualifiedTypes(String code, int start, Set<String> matches) {
        for (int dot = code.indexOf('.', start); dot >= 0; dot = code.indexOf('.', dot + 1)) {
            Set<String> types = packages.get(code.substring(start, dot));
            if (types == null) return; // 索引包含所有父包，未命中时不可能再有更长的包名。
            for (String type : types) {
                if (code.startsWith(type, start)) matches.add(type);
            }
        }
    }

    public static boolean referencesType(JvmSource.References refs, String type) {
        return referencesFullyQualifiedType(refs.code(), type)
                || importsType(refs.imports(), type)
                || samePackageSimpleReference(refs.code(), refs.packageName(), type);
    }

    public static boolean referencesFullyQualifiedType(String code, String appType) {
        return identifierReference(code, appType);
    }

    public static boolean samePackageSimpleReference(String code, String packageName, String appType) {
        int separator = appType.lastIndexOf('.');
        if (separator < 0 || !appType.substring(0, separator).equals(packageName)) {
            return false;
        }
        return identifierReference(code, appType.substring(separator + 1));
    }

    public static boolean importsType(Set<String> imports, String appType) {
        int separator = appType.lastIndexOf('.');
        if (separator < 0) {
            return false;
        }
        String wildcardImport = appType.substring(0, separator) + ".*";
        return imports.stream().anyMatch(importName -> importName.equals(appType)
                || importName.equals(wildcardImport)
                || importName.startsWith(appType + "."));
    }

    private static boolean identifierReference(String code, String name) {
        if (name.isEmpty()) return false;
        for (int start = code.indexOf(name); start >= 0; start = code.indexOf(name, start + 1)) {
            if (start > 0 && Character.isJavaIdentifierPart(code.codePointBefore(start))) continue;
            int end = start + name.length();
            // 二进制类名中的 $ 允许继续指向嵌套类。
            if (end == code.length() || code.charAt(end) == '$'
                    || !Character.isJavaIdentifierPart(code.codePointAt(end))) return true;
        }
        return false;
    }

    public static HostTypeIndex fromApplication(Path root) throws IOException {
        root = root.toAbsolutePath().normalize();
        Path appSourceRoot = root.resolve("pixivdownload-app/src/main/java");
        List<Path> sourcePaths;
        try (Stream<Path> sources = Files.walk(appSourceRoot)) {
            sourcePaths = sources.filter(path -> path.toString().endsWith(".java"))
                    .filter(path -> !path.getFileName().toString().equals("package-info.java")
                            && !path.getFileName().toString().equals("module-info.java"))
                    .sorted()
                    .toList();
        }

        if (sourcePaths.isEmpty()) throw new IllegalStateException("No application sources in " + appSourceRoot);
        var pending = new LinkedHashSet<>(sourcePaths);
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            throw new IllegalStateException("A JDK compiler is required for ownership checks");
        }
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        Set<String> types = new LinkedHashSet<>();
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(
                null, null, StandardCharsets.UTF_8)) {
            JavacTask task = (JavacTask) compiler.getTask(
                    null,
                    fileManager,
                    diagnostics,
                    List.of("-proc:none"),
                    null,
                    fileManager.getJavaFileObjectsFromPaths(sourcePaths));
            for (CompilationUnitTree unit : task.parse()) {
                String packageName = unit.getPackageName() == null
                        ? ""
                        : unit.getPackageName().toString();
                Path source = Path.of(unit.getSourceFile().toUri());
                if (!pending.remove(source)) throw new IllegalStateException("Unexpected source " + source);
                String primaryType = source.getFileName().toString()
                        .replaceFirst("\\.java$", "");
                Set<String> sourceTypes = new LinkedHashSet<>();
                unit.getTypeDecls().stream()
                        .filter(ClassTree.class::isInstance)
                        .map(ClassTree.class::cast)
                        .map(type -> type.getSimpleName().toString())
                        .filter(name -> !name.isBlank())
                        .forEach(sourceTypes::add);
                if (packageName.isBlank() || !sourceTypes.contains(primaryType)) {
                    throw new IllegalStateException(
                            "Cannot derive primary app type from " + root.relativize(source));
                }
                for (String sourceType : sourceTypes) {
                    String appType = packageName + "." + sourceType;
                    if (!types.add(appType)) {
                        throw new IllegalStateException(
                                "Duplicate app production type " + appType);
                    }
                }
            }
        }
        for (var diagnostic : diagnostics.getDiagnostics()) {
            if (diagnostic.getKind() == Diagnostic.Kind.ERROR) {
                throw new IllegalStateException("Cannot parse application source: " + diagnostic);
            }
        }
        if (!pending.isEmpty()) throw new IllegalStateException("Unparsed application sources: " + pending);
        return new HostTypeIndex(types);
    }
}
