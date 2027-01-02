<#
.SYNOPSIS
    Package the no-install Linux or macOS distribution with a bundled Java runtime.

.DESCRIPTION
    Runs on the target operating system and architecture and consumes the application JAR and the
    plugins that the Windows installer uses as well, so nothing is compiled here. The result holds a
    trimmed runtime, the extracted application and the official plugins without the native libraries
    of other systems: PixivDownload-<Version>-<os>-<arch>.tar.gz with one top-level directory.
    run.sh uses runtime/bin/java when it is present.

.PARAMETER PrebuiltPluginsDir
    Signed plugin inputs from stage-official-plugin-inputs-from-catalog.ps1 -IncludeOptional with
    this platform in -InstallerPlatforms. Required unless -AllowUnsignedLocalPlugins is used.

.PARAMETER AllowUnsignedLocalPlugins
    Test builds only: take the plugins built in this checkout, without signatures.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Version,
    [Parameter(Mandatory = $true)][string]$PrebuiltJar,
    [string]$PrebuiltPluginsDir,
    [string]$SignatureToolJar,
    [switch]$AllowUnsignedLocalPlugins,
    [string]$OutputDir
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. (Join-Path $PSScriptRoot 'plugin-distribution-common.ps1')
. (Join-Path $PSScriptRoot 'plugin-package-metadata.ps1')
. (Join-Path $PSScriptRoot 'package-local-plugin-staging.ps1')
. (Join-Path $PSScriptRoot 'distribution-aot.ps1')
. (Join-Path $PSScriptRoot 'packaged-runtime.ps1')
. (Join-Path $PSScriptRoot 'native-platform.ps1')

$platform = Get-NativePackagePlatform
if ($Version -notmatch '^[0-9A-Za-z][0-9A-Za-z.+-]{0,63}$') { throw "Unsupported distribution version: $Version" }
if (-not (Test-Path -LiteralPath $PrebuiltJar -PathType Leaf)) { throw "PrebuiltJar not found: $PrebuiltJar" }
if ($AllowUnsignedLocalPlugins -eq [bool]$PrebuiltPluginsDir) {
    throw 'Use either PrebuiltPluginsDir or AllowUnsignedLocalPlugins.'
}
$projectRoot = Split-Path -Parent $PSScriptRoot
$jar = (Resolve-Path -LiteralPath $PrebuiltJar).Path
$protected = @($jar, $PSScriptRoot, $projectRoot)
$staging = @{ ProjectRoot = $projectRoot }
if ($AllowUnsignedLocalPlugins) {
    $staging.AllowUnsignedLocalPlugins = $true
} else {
    $staging.PrebuiltPluginsDir = Resolve-PrebuiltPluginsDir $PrebuiltPluginsDir
    $staging.SignatureToolJar = Resolve-SignatureToolJar $projectRoot $SignatureToolJar
    $protected += $staging.PrebuiltPluginsDir, $staging.SignatureToolJar
}
if (-not $OutputDir) { $OutputDir = Join-Path $projectRoot 'build/native-archive' }
$OutputDir = Assert-SafeDistributionOutputDirectory -Path $OutputDir -ProjectRoot $projectRoot -ProtectedPaths $protected
if (Test-Path -LiteralPath $OutputDir) { Remove-Item -LiteralPath $OutputDir -Recurse -Force }

Assert-BootJarBoundary $jar
Assert-ProguardProcessedArtifact $jar
$name = "PixivDownload-$Version-$platform"
$layout = Join-Path $OutputDir $name
New-Item -ItemType Directory -Force -Path $layout | Out-Null
New-PackagedRuntime -Destination (Join-Path $layout 'runtime')

# The extracted application takes its file name from the JAR.
$application = Join-Path $OutputDir "PixivDownload-$Version.jar"
Copy-Item -LiteralPath $jar -Destination $application
$null = Expand-DistributionApplication -Java (Get-PackagedRuntimeJava (Join-Path $layout 'runtime')) `
    -Jar $application -Destination (Join-Path $layout 'app')
Remove-Item -LiteralPath $application

$plugins = @(Select-InstallerPlugins @(Get-OfficialDistributionPlugins -IncludeOptional) $platform)
$null = Stage-OfficialPlugins -AppDir $layout -Plugins $plugins @staging
Write-DistributionShellLauncher $layout "PixivDownload-$Version.jar"
& chmod 755 (Join-Path $layout 'run.sh')
if ($LASTEXITCODE -ne 0) { throw "Cannot make run.sh executable (exit $LASTEXITCODE)." }
Assert-NoPrivateKeyMaterial $layout

$result = Join-Path $OutputDir "$name.tar.gz"
# Extraction as root must not hand the files to an unrelated account of the build machine.
$owner = if ($IsMacOS) { @('--uid', '0', '--gid', '0') } else { @('--owner=0', '--group=0', '--numeric-owner') }
$env:COPYFILE_DISABLE = '1'
& tar @owner -czf $result -C $OutputDir $name
if ($LASTEXITCODE -ne 0) { throw "tar failed (exit $LASTEXITCODE)." }
Write-Host ("OK: {0} ({1:N0} MiB)" -f $result, ((Get-Item -LiteralPath $result).Length / 1MB)) -ForegroundColor Green
