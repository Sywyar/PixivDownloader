# 验证真实 Gradle 任务在配置缓存命中后仍拒绝缺失或变化的 Maven 输入。
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$PSNativeCommandUseErrorActionPreference = $false
$module = Join-Path $PSScriptRoot '../../../pixivdownload-plugin-gui-compose'
$module = [IO.Path]::GetFullPath($module)
$fixture = Join-Path $module ('target/classpath-test-' + [Guid]::NewGuid().ToString('N'))
[IO.Directory]::CreateDirectory($fixture) | Out-Null
$manifest = Join-Path $fixture 'classpath.txt'
$outputs = Join-Path $fixture 'outputs'
$initScript = Join-Path $fixture 'isolated-build.gradle'
$dependency = Join-Path $fixture 'sdk-classes'
$wrapper = Join-Path $module $(if ($env:OS -eq 'Windows_NT') { 'gradlew.bat' } else { 'gradlew' })
$utf8 = [Text.UTF8Encoding]::new($false)
$script:invocation = 0

function Invoke-Verification {
    param([string[]]$Task, [bool]$Success, [string]$Expected, [switch]$PassThru)
    $script:invocation++
    $log = Join-Path $fixture ("run-$script:invocation.log")
    # Reuse the daemon across fixture calls without keeping a newly started JVM idle for hours.
    & $wrapper --daemon '-Dorg.gradle.daemon.idletimeout=15000' --console=plain --project-cache-dir (Join-Path $fixture 'gradle-state') `
        --init-script $initScript "-PmavenBuildDirectory=$outputs" "-PmavenClasspathFile=$manifest" @Task *> $log
    $code = $LASTEXITCODE
    $text = [IO.File]::ReadAllText($log, [Text.Encoding]::UTF8)
    if (($code -eq 0) -ne $Success -or -not $text.Contains($Expected)) {
        throw "Gradle classpath verification failed (exit $code): $text"
    }
    Write-Host "Gradle classpath check $script:invocation passed: $Expected"
    if ($PassThru) { return $text }
}

function Assert-MavenTestGraph {
    param([bool]$CompileTests, [string[]]$Options)
    $tasks = @('--dry-run', 'mavenTest', 'checkPlugin') + $Options
    $plan = Invoke-Verification $tasks $true 'BUILD SUCCESSFUL' -PassThru
    # 检查 Gradle 的标准生命周期，具体产物由实际 check 验收。
    if ($plan.Contains(':testClasses ') -ne $CompileTests -or -not $plan.Contains(':check ')) {
        throw "Unexpected Gradle task graph for $Options (compile tests: $CompileTests): $plan"
    }
}

function Write-LibraryFixture {
    param([string]$Library, [string]$ClassBytes, [string]$Pom)
    [IO.File]::Delete($Library)
    $archive = [IO.Compression.ZipFile]::Open($Library, [IO.Compression.ZipArchiveMode]::Create)
    try {
        $entries = [ordered]@{
            'example/Marker.class' = $ClassBytes
            'META-INF/maven/example/sdk/Preserved.class' = $ClassBytes
            'META-INF/services/example.Service' = 'example.Marker'
            'META-INF/MANIFEST.MF' = "Manifest-Version: 1.0`r`nMulti-Release: true`r`n"
            'META-INF/maven/example/sdk/pom.xml' = $Pom
        }
        foreach ($entry in $entries.GetEnumerator()) {
            $writer = [IO.StreamWriter]::new($archive.CreateEntry($entry.Key).Open(), $utf8)
            try { $writer.Write($entry.Value) } finally { $writer.Dispose() }
        }
    } finally { $archive.Dispose() }
}

Push-Location $module
try {
    # proguardMarker uses Gradle output while normalized libraries use the Maven build directory.
    [IO.File]::WriteAllText($initScript, @'
settingsEvaluated { s ->
    s.buildCache.local.directory = new File(new File(s.providers.gradleProperty('mavenClasspathFile').get()).parentFile, 'cache')
}
allprojects { p ->
    def runtime = p.providers.gradleProperty('probeRuntime')
    if (runtime.present) p.afterEvaluate {
        p.configurations.runtimeClasspath.setExtendsFrom([p.configurations.create('probeRuntime')])
        p.dependencies.add('probeRuntime', p.files(runtime.get()))
    }
    p.layout.buildDirectory.set(new File(p.providers.gradleProperty('mavenBuildDirectory').get(), 'gradle'))
}
'@, $utf8)
    Invoke-Verification help $true 'BUILD SUCCESSFUL'
    Invoke-Verification compilePlugin $false 'Missing Maven-owned SDK classpath'
    Assert-MavenTestGraph $false '-PmavenTestSkip=true'
    Assert-MavenTestGraph $false @('-PmavenSkipTests=true', '-PcomposeTestSkip=true')
    Assert-MavenTestGraph $true '-PmavenSkipTests=true'
    Assert-MavenTestGraph $true '-PcomposeTestSkip=true'
    [IO.Directory]::CreateDirectory($dependency) | Out-Null
    [IO.File]::WriteAllText($manifest, $dependency, $utf8)
    Invoke-Verification verifyMavenClasspath $true 'BUILD SUCCESSFUL'
    Invoke-Verification verifyMavenClasspath $true 'Configuration cache entry reused'
    [IO.Directory]::Delete($dependency)
    Invoke-Verification verifyMavenClasspath $false 'Maven-owned SDK classpath contains missing entries'
    [IO.File]::WriteAllText($manifest, '', $utf8)
    Invoke-Verification verifyMavenClasspath $false 'Missing Maven-owned SDK classpath'
    $marker = Join-Path $outputs 'gradle/generated/proguard/pixivdownload-proguard.properties'
    Invoke-Verification proguardMarker $true 'BUILD SUCCESSFUL'
    if (-not (Test-Path -LiteralPath $marker -PathType Leaf)) { throw 'ProGuard marker is missing' }
    Remove-Item -LiteralPath $marker -Force
    Invoke-Verification proguardMarker $true 'Configuration cache entry reused'
    if (-not (Test-Path -LiteralPath $marker -PathType Leaf)) { throw 'ProGuard marker was not regenerated' }

    $library = Join-Path $fixture 'probe.jar'
    $fallback = Join-Path $fixture 'fallback.jar'
    $normalized = Join-Path $outputs 'proguard/library/0/probe.jar'
    # fallback 路径字典序在前，但同名类必须按 Maven classpath 顺序解析。
    [IO.File]::WriteAllText($manifest, ($library, $fallback -join [IO.Path]::PathSeparator), $utf8)
    Write-LibraryFixture $library 'class-one' '<source>first</source>'
    Write-LibraryFixture $fallback 'fallback-class' '<source>fallback</source>'
    Invoke-Verification normalizeProguardLibrary0 $true 'BUILD SUCCESSFUL'
    if (-not (Test-Path -LiteralPath $normalized -PathType Leaf)) { throw 'Maven classpath order was lost' }
    $firstHash = (Get-FileHash -Algorithm SHA256 -LiteralPath $normalized).Hash
    $archive = [IO.Compression.ZipFile]::OpenRead($normalized)
    try {
        foreach ($name in @('example/Marker.class', 'META-INF/maven/example/sdk/Preserved.class',
                'META-INF/services/example.Service', 'META-INF/MANIFEST.MF')) {
            if ($null -eq $archive.GetEntry($name)) { throw "Library content lost: $name" }
        }
        if ($null -ne $archive.GetEntry('META-INF/maven/example/sdk/pom.xml')) {
            throw 'Maven metadata reached the library pool'
        }
    } finally { $archive.Dispose() }
    Write-LibraryFixture $library 'class-one' '<source>second</source>'
    Invoke-Verification normalizeProguardLibrary0 $true 'BUILD SUCCESSFUL'
    if ((Get-FileHash -Algorithm SHA256 -LiteralPath $normalized).Hash -ne $firstHash) {
        throw 'Maven source identity changed the normalized library'
    }
    Write-LibraryFixture $library 'class-two' '<source>second</source>'
    Invoke-Verification normalizeProguardLibrary0 $true 'BUILD SUCCESSFUL'
    if ((Get-FileHash -Algorithm SHA256 -LiteralPath $normalized).Hash -eq $firstHash) {
        throw 'Changed class bytes reused the old normalized library'
    }
    # 普通 JDK 可能没有 jmods。夹具只引用 Object、String 和它们的接口。
    if ($env:JAVA_HOME -and -not (Test-Path -LiteralPath "$env:JAVA_HOME/jmods/java.base.jmod")) {
        & "$env:JAVA_HOME/bin/jimage" extract --dir $dependency --include 'glob:/java.base/java/lang/**,glob:/java.base/java/io/**' "$env:JAVA_HOME/lib/modules"
        if ($LASTEXITCODE) { throw 'Cannot extract Java runtime classes for ProGuard fixture' }
        $dependency = Join-Path $dependency 'java.base'
    } else {
        [IO.Directory]::CreateDirectory($dependency) | Out-Null
    }
    # 用同一份类文件改名打包，验证新目录恢复的私有库和报告都属于本次输入。
    [IO.File]::WriteAllText($manifest, $dependency, $utf8)
    $source = Join-Path $fixture 'Entry.java'
    [IO.File]::WriteAllText($source, 'public class Entry {
        public static void main(String[] args) {}
        public static class Dependency { public static void main(String[] args) {} }
    }', $utf8)
    & javac $source
    if ($LASTEXITCODE) { throw 'Cannot compile ProGuard fixture' }
    & jar --create --file $library -C $fixture 'Entry$Dependency.class'
    if ($LASTEXITCODE) { throw 'Cannot package runtime fixture' }
    Copy-Item -LiteralPath $library -Destination $fallback -Force
    $previous = $null
    foreach ($jar in $library, $fallback, $fallback) {
        $outputs = Join-Path $fixture ('outputs-' + $script:invocation)
        $inputDir = Join-Path $outputs 'proguard/input'
        [IO.Directory]::CreateDirectory($inputDir) | Out-Null
        & jar --create --file (Join-Path $inputDir 'plugin-code.jar') -C $fixture 'Entry.class'
        if ($LASTEXITCODE) { throw 'Cannot package plugin fixture' }
        $tasks = @('--build-cache', '-x', 'proguardInputJar', 'normalizeProguardLibraries', "-PprobeRuntime=$jar")
        $expected = if ($jar -eq $previous) { ':proguardPlugin FROM-CACHE' } else { 'BUILD SUCCESSFUL' }
        Invoke-Verification $tasks $true $expected
        $previous = $jar
        $name = [IO.Path]::GetFileName($jar)
        $report = [IO.File]::ReadAllText((Join-Path $outputs 'proguard/reports/configuration.pro'))
        if (-not $report.Contains($name) -or -not (Test-Path -LiteralPath (Join-Path $outputs "proguard/normalized-lib/$name") -PathType Leaf)) {
            throw "ProGuard output does not match $name"
        }
    }
} finally {
    Pop-Location
    Remove-Item -LiteralPath $fixture -Recurse -Force
}
exit 0
