[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Version,
    [string]$JavaZipPath,
    [string]$FullOfflineZipPath,
    [string]$InstallerPath,
    [string]$AppImagePath,
    [string]$NativeArchivePath,
    [string]$WorkRoot,
    [string]$ReportRoot,
    [ValidateSet('all', 'java-standard', 'full-offline', 'windows-installer', 'native-archive')]
    [string]$Distribution = 'all',
    [ValidateSet('all', 'startup', 'failures', 'recovery')]
    [string]$ScenarioGroup = 'all'
)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest
if ($ScenarioGroup -ne 'all' -and $Distribution -notin @('windows-installer', 'native-archive')) {
    throw 'ScenarioGroup requires the windows-installer or native-archive distribution.'
}

$Username = "release-e2e"
$Password = "ReleaseE2ePassword2026"
$UninstallKeys = @(
    "HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\{4D4F3566-C6C0-4D24-9242-86059B2A84A5}_is1",
    "HKLM:\SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall\{4D4F3566-C6C0-4D24-9242-86059B2A84A5}_is1",
    "HKCU:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\{4D4F3566-C6C0-4D24-9242-86059B2A84A5}_is1",
    "HKCU:\SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall\{4D4F3566-C6C0-4D24-9242-86059B2A84A5}_is1"
)

function Resolve-RequiredFile {
    param([string]$Path, [string]$Label)
    if ([string]::IsNullOrWhiteSpace($Path) -or -not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        throw "$Label not found or not a file: $Path"
    }
    return (Resolve-Path -LiteralPath $Path).Path
}

function Resolve-OptionalDirectory {
    param([string]$Path, [string]$Label)
    if ([string]::IsNullOrWhiteSpace($Path)) {
        return ""
    }
    if (-not (Test-Path -LiteralPath $Path -PathType Container)) {
        throw "$Label not found or not a directory: $Path"
    }
    return (Resolve-Path -LiteralPath $Path).Path
}

function Test-WindowsHost { [IO.Path]::DirectorySeparatorChar -eq '\' }

function New-TestSessionRoot {
    $base = $WorkRoot
    if ([string]::IsNullOrWhiteSpace($base)) {
        $base = if ([string]::IsNullOrWhiteSpace($env:RUNNER_TEMP)) {
            [System.IO.Path]::GetTempPath()
        } else {
            $env:RUNNER_TEMP
        }
    }
    [System.IO.Directory]::CreateDirectory($base) | Out-Null
    $resolvedBase = (Resolve-Path -LiteralPath $base).Path
    $session = Join-Path $resolvedBase ("pixiv-release-e2e-" + [Guid]::NewGuid().ToString("N"))
    New-Item -ItemType Directory -Path $session | Out-Null
    return [pscustomobject]@{ Base = $resolvedBase; Session = $session }
}

function Remove-TestSessionRoot {
    param($Context)
    if ($null -eq $Context -or -not (Test-Path -LiteralPath $Context.Session)) {
        return
    }
    $candidate = [System.IO.Path]::GetFullPath($Context.Session)
    if ((Split-Path -Parent $candidate).TrimEnd('\', '/') -ne [System.IO.Path]::GetFullPath($Context.Base).TrimEnd('\', '/') -or
        (Split-Path -Leaf $candidate) -notlike "pixiv-release-e2e-*") {
        throw "Refusing to remove unsafe test session root: $candidate"
    }
    if (-not (Test-WindowsHost)) {
        # Forced process termination leaves plugin snapshots sealed read-only. Neither command follows links.
        & chmod -R u+w $candidate
        if ($LASTEXITCODE -ne 0) { throw "Failed to restore test session permissions: $candidate" }
        Remove-Item -LiteralPath $candidate -Recurse -Force
        return
    }
    $entries = @((Get-Item -LiteralPath $candidate -Force)) +
        @(Get-ChildItem -LiteralPath $candidate -Force -Recurse)
    if (@($entries | Where-Object {
        $_.Attributes -band [System.IO.FileAttributes]::ReparsePoint
    }).Count -ne 0) {
        throw "Refusing to change permissions in a test session containing reparse points: $candidate"
    }
    # Forced process termination leaves plugin snapshots sealed read-only.
    $nativePath = if ($candidate.StartsWith('\\')) { '\\?\UNC\' + $candidate.Substring(2) } else { '\\?\' + $candidate }
    & icacls.exe $nativePath /reset /T /L /Q | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to restore test session permissions: $candidate"
    }
    Remove-Item -LiteralPath $candidate -Recurse -Force
}

function Assert-NoInstalledCopy {
    $existing = @($UninstallKeys | Where-Object { Test-Path -LiteralPath $_ })
    if ($existing.Count -ne 0) {
        throw "Refusing installer E2E because PixivDownload is already registered: $($existing -join ', ')"
    }
}

function Get-ManifestPath {
    param([string]$Root)
    $candidates = @(
        (Join-Path $Root "plugins-manifest.json"),
        (Join-Path $Root "plugins\plugins-manifest.json")
    )
    $found = @($candidates | Where-Object { Test-Path -LiteralPath $_ -PathType Leaf })
    if ($found.Count -ne 1) {
        throw "Expected exactly one plugins-manifest.json under $Root, found $($found.Count)"
    }
    return $found[0]
}

function Read-ExpectedPluginIds {
    param([string]$ManifestPath)
    $manifest = Get-Content -LiteralPath $ManifestPath -Raw -Encoding UTF8 | ConvertFrom-Json
    $ids = @($manifest | ForEach-Object { $_.id })
    if ($ids.Count -eq 0 -or $ids -contains $null -or (@($ids | Sort-Object -Unique)).Count -ne $ids.Count) {
        throw "Invalid plugin id set in $ManifestPath"
    }
    return $ids
}

function Get-ReleaseHeadlessSkippedPluginIds {
    param([string]$Root)
    $manifest = Get-Content -LiteralPath (Get-ManifestPath $Root) -Raw -Encoding UTF8 | ConvertFrom-Json
    Get-HeadlessSkippedPluginIds -PluginDirectory (Join-Path $Root 'plugins') -Manifest $manifest
}

function Set-IsolatedRuntimeEnvironment {
    param([string]$RuntimeRoot)
    New-Item -ItemType Directory -Force -Path $RuntimeRoot | Out-Null
    $normalized = $RuntimeRoot.Replace("\", "/")
    $env:JAVA_TOOL_OPTIONS = @(
        "-Dfile.encoding=UTF-8",
        "-Dpixivdownload.config-dir=`"$normalized/config`"",
        "-Dpixivdownload.state-dir=`"$normalized/state`"",
        "-Dpixivdownload.data-dir=`"$normalized/data`"",
        "-Dpixivdownload.instance-dir=`"$normalized/instance`""
    ) -join " "
    $env:NO_PROXY = "localhost,127.0.0.1"
}

function Assert-SafeArguments {
    param([string[]]$Arguments)
    foreach ($argument in $Arguments) {
        if ($argument -notmatch '^[A-Za-z0-9._:=!/-]+$') {
            throw "Unsafe release E2E launcher argument: $argument"
        }
    }
}

function Start-ArtifactProcess {
    param(
        [string]$Launcher,
        [string]$WorkingDirectory,
        [string[]]$Arguments,
        [string]$LogPrefix,
        [switch]$Wait
    )
    Assert-SafeArguments $Arguments
    $stdout = "$LogPrefix.stdout.log"
    $stderr = "$LogPrefix.stderr.log"
    $executable = $Launcher
    if ([System.IO.Path]::GetExtension($Launcher) -ieq ".bat") {
        $executable = $env:ComSpec
        $Arguments = @("/d /s /c `"`"$Launcher`" $($Arguments -join ' ')`"")
    }
    $window = if (Test-WindowsHost) { @{ WindowStyle = 'Hidden' } } else { @{} }
    $process = Start-Process -FilePath $executable -ArgumentList $Arguments `
        -WorkingDirectory $WorkingDirectory @window -PassThru `
        -RedirectStandardOutput $stdout -RedirectStandardError $stderr
    $null = $process.Handle
    if ($Wait) {
        try {
            Wait-ArtifactProcessExit -Process $process -Label $Launcher -TimeoutSeconds 180
            return $process.ExitCode
        } finally {
            $process.Dispose()
        }
    }
    return $process
}

function Stop-ArtifactProcess {
    param($Process)
    if ($null -eq $Process) {
        return
    }
    $targets = @($Process)
    if ($Process.PSObject.Properties['EngineProcess']) {
        $targets += $Process.EngineProcess
    }
    $remaining = @()
    foreach ($target in $targets) {
        $target.Refresh()
        if (-not $target.HasExited) {
            if (Test-WindowsHost) {
                & taskkill.exe /PID $target.Id /T /F | Out-Null
                $code = $LASTEXITCODE
            } else {
                $target.Kill($true)
                $code = 0
            }
            if (-not $target.WaitForExit(30000)) {
                $remaining += "PID $($target.Id) (taskkill exit $code)"
            } elseif ($code -ne 0) {
                Write-Warning "taskkill returned $code for PID $($target.Id), which has exited."
            }
        }
    }
    if ($remaining.Count) {
        throw "Release processes still running after termination: $($remaining -join ', ')"
    }
}

function Wait-ArtifactProcessExit {
    param($Process, [string]$Label, [int]$TimeoutSeconds)
    if (-not $Process.WaitForExit($TimeoutSeconds * 1000)) {
        Stop-ArtifactProcess $Process
        throw "$Label did not exit within $TimeoutSeconds seconds"
    }
    $Process.WaitForExit()
}

function Get-FreePort {
    $listener = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback, 0)
    try {
        $listener.Start()
        return ([System.Net.IPEndPoint]$listener.LocalEndpoint).Port
    } finally {
        $listener.Stop()
    }
}

function Wait-ForHealthyApplication {
    param([int]$Port, $Process, [string]$Label, [string]$ExpectedHealth = 'UP')
    $deadline = [DateTime]::UtcNow.AddMinutes(3)
    do {
        Assert-ArtifactAlive $Process "$Label before becoming healthy"
        try {
            Assert-ReleaseHealth $Port $ExpectedHealth
            $info = Invoke-WebRequest -UseBasicParsing -Uri "http://127.0.0.1:$Port/actuator/info" `
                -TimeoutSec 5
            if ($info.StatusCode -ne 200) {
                throw "$Label actuator info returned HTTP $($info.StatusCode)"
            }
            return
        } catch {
            if ([DateTime]::UtcNow -ge $deadline) {
                throw
            }
        }
        Start-Sleep -Milliseconds 500
    } while ([DateTime]::UtcNow -lt $deadline)
    throw "$Label did not become healthy within three minutes"
}

function Assert-DistributionPluginVariants([string]$Root, [string]$Platform) {
    # A package for one system carries only its own native libraries; the Java distributions carry all of them.
    $manifest = Get-Content -LiteralPath (Get-ManifestPath $Root) -Raw -Encoding UTF8 | ConvertFrom-Json
    foreach ($plugin in Get-OfficialDefaultInstalledPlugins) {
        if (-not $plugin.PSObject.Properties['InstallerClassifiers']) { continue }
        $entry = @($manifest | Where-Object id -ceq $plugin.Id)
        if ($entry.Count -ne 1) { throw "Missing bundled plugin: $($plugin.Id)" }
        $file = if ($Platform) { "$($plugin.Module).jar" } else { Get-OfficialPluginArtifactName $plugin $entry[0].version }
        $relative = if ($Platform) { $file } else { "plugins/$file" }
        if ($file -match '[/\\:]' -or $entry[0].file -cne $relative) { throw "Unexpected bundled plugin path: $relative" }
        $jar = Join-Path $Root "plugins/$file"
        if ((Get-Sha256Hex $jar) -cne $entry[0].sha256) { throw "Installed digest mismatch: $file" }
        $expected = if ($Platform) { Get-InstallerPluginVariants $plugin $Platform } else { $plugin }
        [void](Assert-OfficialPluginArtifact $jar $expected)
    }
}

function Test-ApplicationLayout {
    param([string]$Label, [string]$Root, [string]$Launcher, [string]$RuntimeRoot, [string]$LogRoot,
        [switch]$AdverseScenarios)
    if ($Label -in @('windows-installer', 'java-standard', 'full-offline') -or $Label -match '^(linux|macos)-') {
        $platform = switch -Regex ($Label) { '^windows-installer$' { 'windows-x64' } '^(linux|macos)-' { $Label } default { '' } }
        Assert-DistributionPluginVariants $Root $platform
    }
    if ($null -eq $script:ReleaseTools) {
        $jar = if (Test-Path -LiteralPath (Join-Path $Root "PixivDownload-$Version.jar") -PathType Leaf) {
            Join-Path $Root "PixivDownload-$Version.jar"
        } else {
            Join-Path $Root "app/PixivDownload-$Version.jar"
        }
        $jar = Resolve-RequiredFile $jar "$Label application JAR"
        $script:ReleaseTools = Initialize-ReleaseProbe -ApplicationJar $jar -Destination (Join-Path $context.Session 'probe-tools')
    }
    if ($ScenarioGroup -in @('all', 'startup')) {
        Test-ApplicationScenario -Label "$Label-headless" -Root $Root -Launcher $Launcher `
            -RuntimeRoot "$RuntimeRoot-headless" -LogRoot "$LogRoot-headless" -Headless -SkippedIds @(Get-ReleaseHeadlessSkippedPluginIds $Root)
        foreach ($provider in @('gui-compose', 'gui-swing')) {
            # Empty preference exercises the shipped default; Swing exercises explicit selection.
            $configured = if ($provider -eq 'gui-compose') { '' } else { $provider }
            Test-ApplicationScenario -Label "$Label-$provider" -Root $Root -Launcher $Launcher `
                -RuntimeRoot "$RuntimeRoot-$provider" -LogRoot "$LogRoot-$provider" `
                -Provider $provider -ConfiguredProvider $configured -Exercise ${function:Test-ReleaseDuplicateInstance}
        }
    }
    if ($AdverseScenarios -and $ScenarioGroup -in @('all', 'failures', 'recovery')) {
        Test-ReleaseAdverseLayouts -Label $Label -Root $Root -Launcher $Launcher -RuntimeRoot $RuntimeRoot -LogRoot $LogRoot -ScenarioGroup $ScenarioGroup
    }
}

function Test-JavaArchive {
    param([string]$Label, [string]$Archive, [string]$Destination)
    Expand-Archive -LiteralPath $Archive -DestinationPath $Destination
    $launcher = Join-Path $Destination "run.bat"
    $jar = Join-Path $Destination "PixivDownload-$Version.jar"
    if (-not (Test-Path -LiteralPath $launcher -PathType Leaf) -or
        -not (Test-Path -LiteralPath $jar -PathType Leaf)) {
        throw "$Label does not contain run.bat and the exact versioned application JAR"
    }
    Test-ApplicationLayout -Label $Label -Root $Destination -Launcher $launcher `
        -RuntimeRoot (Join-Path $Destination ".e2e-runtime") -LogRoot (Join-Path $Destination "e2e")
}

function Assert-PackagedRuntime {
    param([string]$Root, [string]$Label)
    $launcher = Join-Path $Root "PixivDownload.exe"
    $jvm = Join-Path $Root "runtime\bin\server\jvm.dll"
    if (-not (Test-Path -LiteralPath $launcher -PathType Leaf) -or
        -not (Test-Path -LiteralPath $jvm -PathType Leaf)) {
        throw "$Label does not contain PixivDownload.exe and its packaged JVM"
    }
    & (Join-Path $PSScriptRoot 'runtime-security/test-runtime-trust.ps1') -RuntimeHome (Join-Path $Root 'runtime') | Out-Host
    return $launcher
}

function Test-NativeArchive {
    param([string]$Archive, [string]$Destination)
    $platform = Get-NativePackagePlatform
    $name = "PixivDownload-$Version-$platform"
    if ((Split-Path -Leaf $Archive) -cne "$name.tar.gz") { throw "Expected $name.tar.gz on this machine: $Archive" }
    & tar -xzf $Archive -C $Destination
    if ($LASTEXITCODE -ne 0) { throw "Cannot extract $Archive (exit $LASTEXITCODE)." }
    $root = Join-Path $Destination $name
    if (@(Get-ChildItem -LiteralPath $Destination -Force).Count -ne 1 -or
        -not (Test-Path -LiteralPath $root -PathType Container)) {
        throw "The archive must contain exactly one $name directory."
    }
    $launcher = Resolve-RequiredFile (Join-Path $root 'run.sh') "$platform launcher"
    & (Join-Path $PSScriptRoot 'runtime-security/test-runtime-trust.ps1') -RuntimeHome (Join-Path $root 'runtime') | Out-Host
    $script:BundledJava = Resolve-RequiredFile (Join-Path $root 'runtime/bin/java') "$platform bundled Java"
    Test-ApplicationLayout -Label $platform -Root $root -Launcher $launcher `
        -RuntimeRoot (Join-Path $Destination 'runtime-data') -LogRoot (Join-Path $Destination 'native') -AdverseScenarios
    if ($ScenarioGroup -in @('all', 'startup')) {
        # Byte 8 records how the installation key is protected: 3 is the macOS keychain, 4 the Linux keyring.
        $mode = [IO.File]::ReadAllBytes((Join-Path $Destination 'runtime-data-headless/config/credentials.key'))[8]
        if ($mode -ne $(if ($IsMacOS) { 3 } else { 4 })) {
            throw "The packaged application did not use the system key store (mode $mode)."
        }
    }
}

. (Join-Path $PSScriptRoot 'plugin-distribution-common.ps1')
. (Join-Path $PSScriptRoot 'native-platform.ps1')
. (Join-Path $PSScriptRoot 'release-e2e/runtime.ps1')
. (Join-Path $PSScriptRoot 'installer-test-process.ps1')
. (Join-Path $PSScriptRoot 'release-e2e/scenarios.ps1')

$resolvedJavaZip = if ($Distribution -in @('all', 'java-standard')) {
    Resolve-RequiredFile $JavaZipPath "Java distribution"
} else { '' }
$resolvedFullOfflineZip = if ($Distribution -in @('all', 'full-offline')) {
    Resolve-RequiredFile $FullOfflineZipPath "Full-offline distribution"
} else { '' }
$resolvedInstaller = if ($Distribution -eq 'windows-installer') {
    Resolve-RequiredFile $InstallerPath "Windows installer"
} elseif ($Distribution -ne 'all' -or [string]::IsNullOrWhiteSpace($InstallerPath)) {
    ""
} else {
    Resolve-RequiredFile $InstallerPath "Windows installer"
}
$resolvedNativeArchive = if ($Distribution -eq 'native-archive') {
    Resolve-RequiredFile $NativeArchivePath "Native archive"
} else { '' }
$resolvedAppImage = if ($Distribution -eq 'all') {
    Resolve-OptionalDirectory $AppImagePath "Windows app image"
} else { '' }
if ($Distribution -eq 'all' -and [string]::IsNullOrWhiteSpace($resolvedInstaller) -and [string]::IsNullOrWhiteSpace($resolvedAppImage)) {
    throw "Specify InstallerPath or AppImagePath so the packaged JVM is exercised."
}

$oldJavaToolOptions = $env:JAVA_TOOL_OPTIONS
$oldNoProxy = $env:NO_PROXY
$context = $null
$uninstaller = ""
$script:ReleaseTools = $null
try {
    $context = New-TestSessionRoot
    if ([string]::IsNullOrWhiteSpace($ReportRoot)) { $ReportRoot = Join-Path $context.Base 'release-e2e-reports' }
    $script:ReleaseReportRoot = Join-Path $ReportRoot (Split-Path -Leaf $context.Session)
    [IO.Directory]::CreateDirectory($script:ReleaseReportRoot) | Out-Null
    Write-Host "Release E2E evidence: $script:ReleaseReportRoot"
    if ($resolvedJavaZip) {
        Test-JavaArchive -Label "java-standard" -Archive $resolvedJavaZip `
            -Destination (Join-Path $context.Session "java-standard")
    }
    if ($resolvedFullOfflineZip) {
        Test-JavaArchive -Label "full-offline" -Archive $resolvedFullOfflineZip `
            -Destination (Join-Path $context.Session "full-offline")
    }

    if ($resolvedNativeArchive) {
        $extracted = Join-Path $context.Session 'native-archive'
        New-Item -ItemType Directory -Path $extracted | Out-Null
        Test-NativeArchive -Archive $resolvedNativeArchive -Destination $extracted
    }

    if (-not [string]::IsNullOrWhiteSpace($resolvedAppImage)) {
        $isolatedImage = Join-Path $context.Session 'app-image'
        Copy-Item -LiteralPath $resolvedAppImage -Destination $isolatedImage -Recurse
        $launcher = Assert-PackagedRuntime $isolatedImage "Windows app image"
        Test-ApplicationLayout -Label "windows-app-image" -Root $isolatedImage -Launcher $launcher `
            -RuntimeRoot (Join-Path $context.Session "app-image-runtime") `
            -LogRoot (Join-Path $context.Session "app-image") -AdverseScenarios
    }

    if (-not [string]::IsNullOrWhiteSpace($resolvedInstaller)) {
        Assert-NoInstalledCopy
        $installDir = Join-Path $context.Session "installed"
        $uninstaller = Join-Path $installDir "unins000.exe"
        $installer = Start-InstallerTestProcess -FilePath $resolvedInstaller -ArgumentList @(
            "/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART", "/SP-", "/NOICONS", "/LANG=en",
            "/DIR=`"$installDir`""
        )
        try {
            Wait-ArtifactProcessExit -Process $installer.Child -Label "Windows installer" -TimeoutSeconds 600
            if ($installer.Child.ExitCode -ne 0) {
                throw "Windows installer failed with exit code $($installer.Child.ExitCode)"
            }
        } finally {
            $installer.Dispose()
        }
        $launcher = Assert-PackagedRuntime $installDir "Installed application"
        if (-not (Test-Path -LiteralPath $uninstaller -PathType Leaf)) {
            throw "Installed application does not contain unins000.exe"
        }
        Test-ApplicationLayout -Label "windows-installer" -Root $installDir -Launcher $launcher `
            -RuntimeRoot (Join-Path $context.Session "installer-runtime") `
            -LogRoot (Join-Path $context.Session "installer") -AdverseScenarios
    }
} finally {
    $uninstallFailure = ""
    if (-not [string]::IsNullOrWhiteSpace($uninstaller) -and
        (Test-Path -LiteralPath $uninstaller -PathType Leaf)) {
        $uninstall = $null
        try {
            $uninstall = Start-InstallerTestProcess -FilePath $uninstaller -ArgumentList @(
                "/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART"
            )
            Wait-ArtifactProcessExit -Process $uninstall.Child -Label "Windows uninstaller" -TimeoutSeconds 300
            if ($uninstall.Child.ExitCode -ne 0) {
                $uninstallFailure = "Windows uninstaller exited with code $($uninstall.Child.ExitCode)"
            }
        } catch {
            $uninstallFailure = "Windows uninstaller failed: $($_.Exception.Message)"
        } finally {
            if ($null -ne $uninstall) { $uninstall.Dispose() }
        }
    }
    $env:JAVA_TOOL_OPTIONS = $oldJavaToolOptions
    $env:NO_PROXY = $oldNoProxy
    Remove-TestSessionRoot $context
    if (-not [string]::IsNullOrWhiteSpace($uninstallFailure)) {
        throw $uninstallFailure
    }
}

if (-not [string]::IsNullOrWhiteSpace($resolvedInstaller)) {
    Assert-NoInstalledCopy
}
Write-Host "All requested release artifacts passed runtime acceptance." -ForegroundColor Green
