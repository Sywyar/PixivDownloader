import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.WriteProperties
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.bundling.Jar
import org.gradle.api.tasks.bundling.Zip
import org.gradle.api.tasks.testing.Test
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import proguard.gradle.ProGuardTask
import java.io.BufferedOutputStream
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

abstract class VerifyMavenClasspath : DefaultTask() {
    // InputFiles 允许缺失文件进入任务，由统一诊断指导首次 Maven 构建。
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.ABSOLUTE)
    abstract val manifest: ConfigurableFileCollection

    @TaskAction
    fun verify() {
        val entries = manifest.singleFile.takeIf(File::isFile)
            ?.readText(Charsets.UTF_8)
            ?.split(File.pathSeparatorChar)
            ?.filter(String::isNotBlank)
            ?.map(::File)
            ?: emptyList()
        check(entries.isNotEmpty()) {
            "Missing Maven-owned SDK classpath; invoke this module through Maven before running build tasks."
        }
        val missingEntries = entries.filterNot(File::exists)
        check(missingEntries.isEmpty()) {
            "Maven-owned SDK classpath contains missing entries: $missingEntries"
        }
    }
}

buildscript {
    repositories {
        mavenCentral()
    }
    dependencies {
        classpath("com.guardsquare:proguard-gradle:${project.property("proguardVersion")}")
    }
}

abstract class VerifyPluginArtifact : DefaultTask() {
    @get:Input
    abstract val nativeTargets: ListProperty<String>

    @get:InputFile
    abstract val pluginArtifact: RegularFileProperty

    @TaskAction
    fun verify() {
        ZipFile(pluginArtifact.get().asFile).use { zip ->
            val entries = zip.entries().asSequence().map { it.name }.toSet()
            check("plugin.properties" in entries) { "plugin.properties must be at the artifact root" }
            check("META-INF/pixivdownload-proguard.properties" in entries) { "ProGuard processing marker is missing" }
            check(entries.any { it == "top/sywyar/pixivdownload/guicompose/GuiComposePf4jPlugin.class" }) {
                "PF4J entry class is missing"
            }
            check(entries.any { it.startsWith("lib/ui-desktop-") }) { "Compose UI runtime is missing" }
            check(entries.any { it.startsWith("lib/cupertino-desktop-") }) { "Cupertino runtime is missing" }
            check(entries.any { it.startsWith("lib/cupertino-core-desktop-") }) { "Cupertino theme runtime is missing" }
            check(entries.any { it.startsWith("lib/material-icons-extended-desktop-") }) {
                "Material icon runtime is missing"
            }
            check(entries.any { it.startsWith("lib/jna-") }) { "JNA runtime is missing" }
            check(entries.any { it.startsWith("lib/jna-platform-") }) { "JNA Platform runtime is missing" }
            check("cn/longzhengyi/windowsdecoration/BorderlessTitleBarScaffoldKt.class" in entries) {
                "Windows decoration implementation is missing"
            }
            check("META-INF/licenses/ComposeWindowsDecoration-LICENSE.txt" in entries) {
                "Windows decoration license is missing"
            }
            check("META-INF/pixivdownload-proguard.properties" in entries) {
                "ProGuard build marker is missing"
            }
            val classOwners = mutableMapOf<String, MutableList<String>>()
            zip.entries().asSequence().filter { it.name.startsWith("lib/") && it.name.endsWith(".jar") }
                .forEach { library ->
                    ZipInputStream(zip.getInputStream(library)).use { nested ->
                        generateSequence(nested::getNextEntry)
                            .map { it.name }
                            .filter { it.endsWith(".class") && !it.endsWith("module-info.class") }
                            .forEach { className ->
                                classOwners.getOrPut(className, ::mutableListOf).add(library.name)
                            }
                    }
                }
            val duplicateClasses = classOwners.filterValues { it.size > 1 }
            check(duplicateClasses.isEmpty()) {
                "Plugin runtime libraries contain duplicate classes: $duplicateClasses"
            }
            val runtimes = entries.filter { it.startsWith("lib/skiko-awt-runtime-") }
            check(runtimes.size == nativeTargets.get().size && nativeTargets.get().all { target ->
                val name = Regex("""lib/skiko-awt-runtime-$target-[0-9][^/]*\.jar""")
                runtimes.count(name::matches) == 1
            }) { "Expected Skiko targets ${nativeTargets.get()}, found $runtimes" }
            check(entries.none { it.startsWith("top/sywyar/pixivdownload/plugin/api/") }) {
                "plugin-api classes must remain host-provided"
            }
            val descriptor = Properties().also { properties ->
                zip.getInputStream(zip.getEntry("plugin.properties")).use(properties::load)
            }
            check(descriptor.getProperty("plugin.id") == "gui-compose") { "unexpected plugin id" }
            check(descriptor.getProperty("pixiv.lifecycle-policy") == "process-restart") {
                "desktop UI providers must use process-restart lifecycle"
            }
        }
    }
}

abstract class NormalizeProguardArchives : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val archives: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun normalize() {
        val destination = outputDirectory.get().asFile
        check(destination.deleteRecursively()) { "Cannot clear normalized ProGuard archive directory: $destination" }
        check(destination.mkdirs() || destination.isDirectory) {
            "Cannot create normalized ProGuard archive directory: $destination"
        }
        archives.files.sortedBy(File::getName).forEach { input ->
            val output = destination.resolve(input.name)
            ZipFile(input).use { zip ->
                ZipOutputStream(BufferedOutputStream(output.outputStream())).use { normalized ->
                    zip.entries().asSequence()
                        .filterNot { entry ->
                            val name = entry.name.uppercase()
                            name.startsWith("META-INF/") &&
                                    (name.endsWith(".SF") || name.endsWith(".RSA") || name.endsWith(".DSA"))
                        }
                        .sortedBy(ZipEntry::getName)
                        .forEach { source ->
                            val target = ZipEntry(source.name).also { it.time = 0L }
                            normalized.putNextEntry(target)
                            if (!source.isDirectory) {
                                zip.getInputStream(source).use { it.copyTo(normalized) }
                            }
                            normalized.closeEntry()
                        }
                }
            }
        }
    }
}

plugins {
    kotlin("jvm")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

group = "top.sywyar.lovepopup"
version = providers.gradleProperty("mavenVersion").orElse("1.0.0").get()

val projectDirectoryPath = layout.projectDirectory.asFile.toPath().toAbsolutePath().normalize()
val mavenBuildDirectory = providers.gradleProperty("mavenBuildDirectory").orNull
    ?.let(::file)
    ?: layout.projectDirectory.dir("target").asFile
val mavenBuildDirectoryPath = mavenBuildDirectory.toPath().toAbsolutePath().normalize()
require(mavenBuildDirectoryPath.startsWith(projectDirectoryPath) && mavenBuildDirectoryPath != projectDirectoryPath) {
    "Maven build directory must remain below the plugin module: $mavenBuildDirectoryPath"
}
val mavenFinalName = providers.gradleProperty("mavenFinalName")
    .orElse("pixivdownload-plugin-gui-compose-$version")
    .get()
require(mavenFinalName.isNotBlank() && File(mavenFinalName).name == mavenFinalName) {
    "Maven final name must be a plain file name: $mavenFinalName"
}
val mavenClasspathFile = providers.gradleProperty("mavenClasspathFile").orNull
    ?.let(::file)
    ?: layout.projectDirectory.file("target/gradle-sdk-classpath.txt").asFile
val mavenClasspathFiles = mavenClasspathFile
    .takeIf(File::isFile)
    ?.let { classpathFile ->
        classpathFile.readText(Charsets.UTF_8)
            .split(File.pathSeparatorChar)
            .filter(String::isNotBlank)
            .map(::file)
    }
    ?: emptyList()
val mavenClasspath = files(mavenClasspathFiles)
val missingMavenClasspathFiles = mavenClasspathFiles.filterNot(File::exists)
val mavenClasspathReady = mavenClasspathFiles.isNotEmpty() && missingMavenClasspathFiles.isEmpty()
val idePluginApiClasses = layout.projectDirectory.dir("../pixivdownload-plugin-api/target/classes")
val ideCoreApiClasses = layout.projectDirectory.dir("../pixivdownload-core-api/target/classes")
val ideSdkInfoClasses = layout.projectDirectory.dir("../pixivdownload-sdk-info/target/classes")
val sdkClasspath = if (mavenClasspathReady) mavenClasspath else files(idePluginApiClasses, ideCoreApiClasses, ideSdkInfoClasses)
val proguardVersion = providers.gradleProperty("proguardVersion").get()
val parentPom = providers.fileContents(layout.projectDirectory.file("../pom.xml")).asText.get()
val javaRelease = Regex("""<java\.version>\s*([0-9]+)\s*</java\.version>""")
    .find(parentPom)?.groupValues?.get(1)?.toInt()
    ?: error("Missing java.version in the Maven parent POM")
val idePf4jVersion = if (mavenClasspathReady) null else {
    Regex("""<pf4j\.version>\s*([^<\s]+)\s*</pf4j\.version>""")
        .find(parentPom)?.groupValues?.get(1)
        ?: error("Missing pf4j.version in the Maven parent POM")
}

kotlin {
    jvmToolchain(javaRelease)
    compilerOptions {
        jvmTarget.set(JvmTarget.fromTarget(javaRelease.toString()))
        freeCompilerArgs.add("-Xjdk-release=$javaRelease")
        val configuredLanguageVersion = providers.gradleProperty("kotlinLanguageVersion")
            .map(KotlinVersion::fromVersion)
        languageVersion.set(configuredLanguageVersion)
        apiVersion.set(configuredLanguageVersion)
    }
}

val projectJava = javaToolchains.launcherFor {
    languageVersion.set(JavaLanguageVersion.of(javaRelease))
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(javaRelease)
}

configurations.configureEach {
    exclude(group = "org.slf4j", module = "slf4j-api")
}

val universalTargets = listOf("windows-x64", "windows-arm64", "linux-x64", "linux-arm64", "macos-x64", "macos-arm64")

dependencies {
    compileOnly(sdkClasspath)
    idePf4jVersion?.let { version ->
        compileOnly("org.pf4j:pf4j:$version") { isTransitive = false }
    }
    implementation(compose.desktop.currentOs)
    implementation(compose.materialIconsExtended)
    implementation("io.github.robinpcrd:cupertino:3.3.1")
    implementation("net.java.dev.jna:jna:5.17.0")
    implementation("net.java.dev.jna:jna-platform:5.17.0")
    implementation("tools.jackson.core:jackson-databind:3.1.7")
    val skikoVersion = providers.gradleProperty("skikoVersion").get()
    universalTargets.forEach { target -> runtimeOnly("org.jetbrains.skiko:skiko-awt-runtime-$target:$skikoVersion") }

    testImplementation(sdkClasspath)
    idePf4jVersion?.let { version ->
        testImplementation("org.pf4j:pf4j:$version") { isTransitive = false }
    }
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation(kotlin("test-junit5"))
    testImplementation("org.jetbrains.compose.ui:ui-test:${providers.gradleProperty("composeVersion").get()}")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

val verifyMavenClasspath = tasks.register<VerifyMavenClasspath>("verifyMavenClasspath") {
    group = "verification"
    description = "Fails build tasks unless Maven supplied the exact SDK classpath."
    manifest.from(mavenClasspathFile)
}

tasks.named("compileKotlin") { dependsOn(verifyMavenClasspath) }
tasks.named("compileJava") { dependsOn(verifyMavenClasspath) }

val skipTests = providers.gradleProperty("mavenSkipTests").orNull.toBoolean()
val skipTestCompilation = providers.gradleProperty("mavenTestSkip").orNull.toBoolean() ||
        (skipTests && providers.gradleProperty("composeTestSkip").orNull.toBoolean())
if (skipTestCompilation) {
    // 禁用 test 仍会编译它的依赖。只排除本模块的 test，保留 check 中的发行产物检查。
    gradle.startParameter.setExcludedTaskNames(gradle.startParameter.excludedTaskNames + ":test")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // 构建缓存可以复用编译输出，质量门禁仍须在本次 runner 实际执行测试。
    outputs.cacheIf { false }
    if ("mavenTest" in gradle.startParameter.taskNames) outputs.upToDateWhen { false }
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    systemProperty("user.language", "en")
    systemProperty("user.country", "US")
    enabled = !skipTests && !skipTestCompilation
}

tasks.named<Jar>("jar") { enabled = false }

tasks.register<Sync>("warmBuildDependencies") {
    from(configurations.runtimeClasspath, configurations.testRuntimeClasspath)
    into(layout.buildDirectory.dir("dependency-warmup"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

val proguardInputJar = tasks.register<Jar>("proguardInputJar") {
    dependsOn(tasks.named("classes"))
    archiveFileName.set("plugin-code.jar")
    destinationDirectory.set(mavenBuildDirectory.resolve("proguard/input"))
    duplicatesStrategy = DuplicatesStrategy.FAIL
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from(sourceSets.main.get().output)
}

val proguardRawDirectory = mavenBuildDirectory.resolve("proguard/raw")
val proguardRawLibraries = proguardRawDirectory.resolve("lib")
val proguardReportsDirectory = mavenBuildDirectory.resolve("proguard/reports")
val baseProguardRules = layout.projectDirectory.file("../build-support/proguard/base.pro")
val composeProguardRules = layout.projectDirectory.file("../build-support/proguard/compose.pro")
val proguardRuntimeJars = configurations.runtimeClasspath.map { runtimeClasspath ->
    runtimeClasspath.files.sortedBy(File::getName).also { files ->
        check(files.map(File::getName).distinct().size == files.size) {
            "Compose runtime classpath contains duplicate JAR file names"
        }
    }
}
val proguardRuntimeOutputs = proguardRuntimeJars.map { files ->
    files.map { proguardRawLibraries.resolve(it.name) }
}
val proguardLibraries = files()
// 保留 Maven 的类解析顺序，避免 checkout 与本地仓库的绝对路径决定 library pool 顺序。
mavenClasspathFiles.distinct().forEachIndexed { index, library ->
    if (library.extension.equals("jar", ignoreCase = true)) {
        val normalized = tasks.register<Zip>("normalizeProguardLibrary$index") {
            // library pool 不读取 Maven 发布元数据；源码身份变化不应使相同类重新优化。
            from(zipTree(library)) { exclude("META-INF/maven/**/pom.xml", "META-INF/maven/**/pom.properties") }
            archiveFileName.set(library.name)
            destinationDirectory.set(mavenBuildDirectory.resolve("proguard/library/$index"))
            duplicatesStrategy = DuplicatesStrategy.FAIL
            isPreserveFileTimestamps = false
            isReproducibleFileOrder = true
        }
        proguardLibraries.from(normalized.flatMap { it.archiveFile })
    } else {
        proguardLibraries.from(library)
    }
}
val proguardPlugin = tasks.register<ProGuardTask>("proguardPlugin") {
    group = "build"
    description = "Shrinks and optimizes the Compose plugin artifact without obfuscation."
    dependsOn(proguardInputJar, verifyMavenClasspath)
    dependsOn(proguardLibraries)
    // @Classpath 忽略文件名，但私有库按输入名称输出。每个产物已由 outjars 独立声明。
    inputs.property("operatingSystem", System.getProperty("os.name"))
    inputs.property("architecture", System.getProperty("os.arch"))
    inputs.property("javaRuntime", System.getProperty("java.runtime.version"))
    val runtimeJars = proguardRuntimeJars.get()
    inputs.property("runtimeJarNames", runtimeJars.map(File::getName))
    configuration(baseProguardRules.asFile)
    configuration(composeProguardRules.asFile)
    printconfiguration(proguardReportsDirectory.resolve("configuration.pro"))
    printseeds(proguardReportsDirectory.resolve("seeds.txt"))
    printusage(proguardReportsDirectory.resolve("usage.txt"))
    val input = proguardInputJar.get().archiveFile.get().asFile
    injars(input)
    outjars(proguardRawDirectory.resolve(input.name))
    runtimeJars.forEach { runtimeJar ->
        injars(runtimeJar)
        outjars(proguardRawLibraries.resolve(runtimeJar.name))
    }
    libraryjars(proguardLibraries)
    projectJava.get().metadata.installationPath.dir("jmods").asFile.listFiles()
        .orEmpty()
        .filter { it.isFile && it.extension.equals("jmod", ignoreCase = true) }
        .sortedBy(File::getName)
        .forEach { jmod ->
            libraryjars(mapOf("jarfilter" to "!**.jar", "filter" to "!module-info.class"), jmod)
        }
}

val normalizedProguardLibraries = mavenBuildDirectory.resolve("proguard/normalized-lib")
val normalizeProguardLibraries = tasks.register<NormalizeProguardArchives>("normalizeProguardLibraries") {
    dependsOn(proguardPlugin)
    archives.from(proguardRuntimeOutputs)
    outputDirectory.set(normalizedProguardLibraries)
}

val proguardMarker = tasks.register<WriteProperties>("proguardMarker") {
    encoding = "UTF-8"
    destinationFile.set(layout.buildDirectory.file("generated/proguard/pixivdownload-proguard.properties"))
    property("formatVersion", "1")
    property("proguard.version", proguardVersion)
    property("shrink", "true")
    property("optimize", "true")
    property("obfuscate", "false")
}

fun registerPluginJar(taskName: String, target: String? = null) = tasks.register<Jar>(taskName) {
    group = "build"
    description = "Builds the reproducible PF4J JAR-with-lib artifact."
    dependsOn(proguardPlugin, normalizeProguardLibraries)
    archiveFileName.set(if (target == null) "$mavenFinalName.jar" else "$mavenFinalName-$target.jar")
    destinationDirectory.set(if (target == null) mavenBuildDirectory else mavenBuildDirectory.resolve(target))
    duplicatesStrategy = DuplicatesStrategy.FAIL
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from(zipTree(proguardRawDirectory.resolve("plugin-code.jar")))
    into("META-INF") {
        from(proguardMarker)
    }
    into("lib") {
        from(normalizedProguardLibraries) {
            if (target != null) exclude {
                it.name.startsWith("skiko-awt-runtime-") && !it.name.startsWith("skiko-awt-runtime-$target-")
            }
        }
    }
}

val pluginJar = registerPluginJar("pluginJar")
// 随安装包分发的变体复用同一份 ProGuard 产物，只保留目标平台的原生库。
val installerPluginJars = listOf("windows-x64", "linux-x64", "linux-arm64", "macos-x64", "macos-arm64")
    .associateWith { target -> registerPluginJar("pluginJar-$target", target) }

val stagePluginDevelopment = tasks.register<Sync>("stagePluginDevelopment") {
    group = "build"
    description = "Stages the PF4J development layout under Maven target/classes."
    dependsOn(tasks.named("classes"))
    into(mavenBuildDirectory.resolve("classes"))
    from(sourceSets.main.get().output)
    into("lib") {
        from(configurations.runtimeClasspath)
    }
}

val verifyPluginArtifact = tasks.register<VerifyPluginArtifact>("verifyPluginArtifact") {
    group = "verification"
    description = "Checks the real plugin artifact and its private dependency boundary."
    dependsOn(pluginJar)
    pluginArtifact.set(pluginJar.flatMap(Jar::getArchiveFile))
    nativeTargets.set(universalTargets)
}
val verifyInstallerPluginArtifacts = installerPluginJars.map { (target, jar) ->
    tasks.register<VerifyPluginArtifact>("verifyPluginArtifact-$target") {
        pluginArtifact.set(jar.flatMap(Jar::getArchiveFile))
        nativeTargets.set(listOf(target))
    }
}

tasks.register("compilePlugin") {
    group = "build"
    dependsOn(tasks.named("classes"))
}
tasks.register("mavenTest") {
    group = "verification"
    dependsOn(verifyMavenClasspath, tasks.named("test"))
}
tasks.register("assemblePlugin") {
    group = "build"
    dependsOn(pluginJar, installerPluginJars.values)
}
tasks.register("checkPlugin") {
    group = "verification"
    dependsOn(tasks.named("check"), verifyPluginArtifact)
}
tasks.register<Delete>("cleanPlugin") {
    delete(layout.buildDirectory, mavenBuildDirectory)
}

tasks.named("assemble") { dependsOn(pluginJar, installerPluginJars.values) }
tasks.named("check") { dependsOn(verifyPluginArtifact, verifyInstallerPluginArtifacts) }
