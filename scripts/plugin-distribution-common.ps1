<#
.SYNOPSIS
    Shared plugin-distribution primitives reused by the distribution assembler and the Windows
    portable / installer packager, so both consume one source of official plugin-set truth
    and one set of plugin-jar / checksum helpers (no duplicated release semantics).

.DESCRIPTION
    Dot-source this file from a packaging script:

        . (Join-Path $PSScriptRoot "plugin-distribution-common.ps1")

    It defines the canonical official external plugin sets plus the plugin-jar inspection and
    checksum helpers. It performs no work on its own and writes nothing to disk.

    ASCII-only (no BOM, English comments): these scripts run under Windows powershell(5.1); non-ASCII
    without a BOM is decoded with the system ANSI code page and fails to parse (same constraint as the
    other scripts/*.ps1).
#>

function Get-MavenCommand([string]$ProjectRoot) {
    $wrapper = Join-Path $ProjectRoot "mvnw.cmd"
    if (Test-Path -LiteralPath $wrapper) { return $wrapper }
    foreach ($name in @("mvn.cmd", "mvn")) {
        $command = Get-Command $name -ErrorAction SilentlyContinue
        if ($command) { return $command.Source }
    }
    throw "Missing Maven command. Install Maven or use the Maven wrapper."
}

function Test-PluginSdkCompatible([string]$Required, [string]$SdkVersion) {
    if ([string]::IsNullOrWhiteSpace($Required) -or $Required.Trim() -eq '*') { return $true }
    $Required = $Required.Trim()
    if ($Required.StartsWith('=') -or ($Required.Contains('-') -and -not $Required.Contains('-nightly.'))) {
        return (($Required.TrimStart('=') -replace '(alpha|beta|rc)\.?', '$1.') -ceq
            ($SdkVersion -replace '(alpha|beta|rc)\.?', '$1.'))
    }
    if ($SdkVersion -notmatch '^[vV]?(\d+)\.(\d+)') { return $false }
    $major = [int]$Matches[1]
    $minor = [int]$Matches[2]
    if ($Required -notmatch '^(?:>=\s*)?[vV]?(\d+)(?:\.(\d+))?(?:\.\d+)?(?:-nightly\.\d{8}\.[1-9]\d*\.[1-9]\d*)?$') { return $false }
    return $major -eq [int]$Matches[1] -and $minor -ge [int]$Matches[2]
}

function Get-PixivDownloadSdkVersion {
    [CmdletBinding()]
    param([Parameter(Mandatory = $true)][string]$ProjectRoot)

    $metadataPath = Join-Path $ProjectRoot "pixivdownload-sdk-info/src/main/resources/META-INF/pixivdownload-sdk.properties"
    if (-not (Test-Path -LiteralPath $metadataPath -PathType Leaf)) {
        throw "SDK metadata not found: $metadataPath"
    }
    $metadata = ConvertFrom-StringData (Get-Content -LiteralPath $metadataPath -Raw -Encoding UTF8)
    $version = [string]$metadata.version
    if ($version -notmatch '^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-(alpha|beta|rc)\.?([1-9]\d*))?$') {
        throw "SDK metadata contains an invalid semantic version: $version"
    }
    return $version
}

# Official required external plugins (id / Maven module / artifact format). Required is a runtime/recovery
# policy: only these plugins may force the core shell into recovery mode when missing.
function Get-OfficialRequiredPlugins {
    [CmdletBinding()]
    param()
    return @()
}

# Official plugins installed into the default build artifacts. They remain separate PF4J artifacts and retain
# their runtime required/optional semantics; this list only controls build-time staging.
function Get-OfficialDefaultInstalledPlugins {
    [CmdletBinding()]
    param()
    $plugins = @(Get-OfficialRequiredPlugins)
    $plugins += @(
        [pscustomobject]@{ Id = "storage-filesystem"; Module = "pixivdownload-plugin-storage-filesystem"; Format = "jar"; PrivateLibs = $false },
        [pscustomobject]@{
            Id = "storage-s3"; Module = "pixivdownload-plugin-storage-s3"; Format = "jar"; PrivateLibs = $true;
            ClassPrefix = "top/sywyar/pixivdownload/storages3/";
            RequiredLibPatterns = @("^s3-[0-9].*\.jar$", "^url-connection-client-[0-9].*\.jar$")
        },
        [pscustomobject]@{
            Id = "download-workbench"; Module = "pixivdownload-plugin-download-workbench"; Format = "jar"; PrivateLibs = $false
            DeliveryPaths = @('Pixiv ', 'scripts/userscript-', 'scripts/build-userscript-bundle.ps1')
        },
        [pscustomobject]@{
            Id = "database-sqlite"; Module = "pixivdownload-plugin-database-sqlite"; Format = "jar"; PrivateLibs = $true;
            ClassPrefix = "top/sywyar/pixivdownload/databasesqlite/";
            RequiredLibPatterns = @("^sqlite-jdbc-[0-9].*\.jar$")
        },
        [pscustomobject]@{
            Id = "gui-compose"; Module = "pixivdownload-plugin-gui-compose"; Format = "jar"; PrivateLibs = $true;
            ClassPrefix = "top/sywyar/pixivdownload/guicompose/";
            InstallerClassifiers = @('windows-x64', 'linux-x64', 'linux-arm64', 'macos-x64', 'macos-arm64')
            NativeTargets = @('windows-x64', 'windows-arm64', 'linux-x64', 'linux-arm64', 'macos-x64', 'macos-arm64')
            RequiredLibPatterns = @(
                "^ui-desktop-[0-9].*\.jar$",
                "^material-icons-extended-desktop-[0-9].*\.jar$",
                "^jna-[0-9].*\.jar$",
                "^jna-platform-[0-9].*\.jar$",
                "^skiko-awt-[0-9].*\.jar$",
                "^kotlin-stdlib-[0-9].*\.jar$"
            )
        },
        [pscustomobject]@{
            Id = "gui-swing"; Module = "pixivdownload-plugin-gui-swing"; Format = "jar"; PrivateLibs = $true;
            ClassPrefix = "top/sywyar/pixivdownload/guitheme/";
            RequiredLibPatterns = @(
                "^flatlaf-[0-9].*\.jar$",
                "^flatlaf-intellij-themes-[0-9].*\.jar$",
                "^jna-[0-9].*\.jar$",
                "^jna-platform-[0-9].*\.jar$"
            )
        },
        [pscustomobject]@{ Id = "gallery-tools"; Module = "pixivdownload-plugin-gallery-tools"; Format = "jar"; PrivateLibs = $false },
        [pscustomobject]@{ Id = "pixiv-content"; Module = "pixivdownload-plugin-pixiv-content"; Format = "jar"; PrivateLibs = $false },
        [pscustomobject]@{ Id = "posthog"; Module = "pixivdownload-plugin-posthog"; Format = "jar"; PrivateLibs = $false },
        [pscustomobject]@{ Id = "gallery"; Module = "pixivdownload-plugin-gallery"; Format = "jar"; PrivateLibs = $false },
        [pscustomobject]@{ Id = "novel"; Module = "pixivdownload-plugin-novel"; Format = "jar"; PrivateLibs = $false },
        [pscustomobject]@{ Id = "notification"; Module = "pixivdownload-plugin-notification"; Format = "jar"; PrivateLibs = $false },
        [pscustomobject]@{ Id = "push"; Module = "pixivdownload-plugin-push"; Format = "jar"; PrivateLibs = $false },
        [pscustomobject]@{
            Id = "mail"; Module = "pixivdownload-plugin-mail"; Format = "jar"; PrivateLibs = $true;
            ClassPrefix = "top/sywyar/pixivdownload/mail/";
            RequiredLibPatterns = @(
                "^spring-context-support-[0-9].*\.jar$",
                "^jakarta\.mail-[0-9].*\.jar$",
                "^jakarta\.activation-api-[0-9].*\.jar$",
                "^angus-activation-[0-9].*\.jar$"
            )
        },
        [pscustomobject]@{ Id = "tts"; Module = "pixivdownload-plugin-tts"; Format = "jar"; PrivateLibs = $false },
        [pscustomobject]@{ Id = "ai"; Module = "pixivdownload-plugin-ai"; Format = "jar"; PrivateLibs = $false },
        [pscustomobject]@{
            Id = "multimodal-inference-contract"; Module = "pixivdownload-plugin-multimodal-inference-contract"; Format = "jar"; PrivateLibs = $true;
            ClassPrefix = "top/sywyar/pixivdownload/multimodal/contract/";
            RequiredLibPatterns = @("^pixivdownload-multimodal-inference-api\.jar$")
        },
        [pscustomobject]@{ Id = "translation"; Module = "pixivdownload-plugin-translation"; Format = "jar"; PrivateLibs = $false },
        [pscustomobject]@{
            Id = "novel-translation-contract"; Module = "pixivdownload-plugin-novel-translation-contract"; Format = "jar"; PrivateLibs = $true;
            ClassPrefix = "top/sywyar/pixivdownload/translation/contract/";
            RequiredLibPatterns = @("^pixivdownload-novel-translation-api\.jar$")
        }
    )
    return $plugins
}

# recovery-sentinel is a recovery-mode validation fixture, not a user-facing official plugin, so it is only
# included on demand (assembler -IncludeSentinel).
function Get-OfficialOptionalPlugins {
    [CmdletBinding()]
    param([switch]$IncludeSentinel)
    $plugins = @(
        [pscustomobject]@{ Id = "page-editor"; Module = "pixivdownload-plugin-page-editor"; Format = "jar"; PrivateLibs = $false },
        [pscustomobject]@{
            Id = "captcha"; Module = "pixivdownload-plugin-captcha"; Format = "jar"; PrivateLibs = $true;
            ClassPrefix = "top/sywyar/pixivdownload/captcha/";
            RequiredLibPatterns = @("^altcha-[0-9].*\.jar$", "^json-[0-9].*\.jar$")
        },
        [pscustomobject]@{
            Id = "database-postgresql"; Module = "pixivdownload-plugin-database-postgresql"; Format = "jar"; PrivateLibs = $true;
            ClassPrefix = "top/sywyar/pixivdownload/databasepostgresql/";
            RequiredLibPatterns = @("^postgresql-[0-9].*\.jar$")
        },
        [pscustomobject]@{ Id = "pixiv-batch-downloader-import"; Module = "pixivdownload-plugin-pixiv-batch-downloader-import"; Format = "jar"; PrivateLibs = $false }
    )
    if ($IncludeSentinel) {
        $plugins += [pscustomobject]@{ Id = "recovery-sentinel"; Module = "pixivdownload-plugin-recovery-sentinel"; Format = "jar"; PrivateLibs = $false }
    }
    return $plugins
}

function Get-OfficialDistributionPlugins {
    [CmdletBinding()]
    param(
        [switch]$IncludeOptional,
        [switch]$IncludeSentinel
    )
    $plugins = @(Get-OfficialDefaultInstalledPlugins)
    if ($IncludeOptional) {
        $plugins += @(Get-OfficialOptionalPlugins -IncludeSentinel:$IncludeSentinel)
    } elseif ($IncludeSentinel) {
        $plugins += @(Get-OfficialOptionalPlugins -IncludeSentinel:$IncludeSentinel |
            Where-Object { $_.Id -eq "recovery-sentinel" })
    }
    return $plugins
}

function Get-OfficialPluginArtifactExtension {
    param([Parameter(Mandatory = $true)]$Plugin)
    $format = if ($Plugin.Format) { $Plugin.Format } else { "jar" }
    if ($format -eq "jar") { return "jar" }
    if ($format -eq "zip") { return "zip" }
    throw "Unsupported official plugin artifact format '$format' for $($Plugin.Id)."
}

# A plugin with native libraries has one separately signed artifact per packaged system,
# without the libraries of the other systems. Other plugins have no variant.
function Get-InstallerPluginVariants($Plugin, [string[]]$Platforms) {
    if (-not $Plugin.PSObject.Properties['InstallerClassifiers']) { return }
    if (-not $Platforms) { $Platforms = $Plugin.InstallerClassifiers }
    foreach ($platform in $Platforms) {
        if ($Plugin.InstallerClassifiers -cnotcontains $platform) { throw "No $platform artifact is defined for $($Plugin.Id)." }
        $variant = $Plugin.PSObject.Copy()
        $variant | Add-Member -NotePropertyName Classifier -NotePropertyValue $platform
        $variant.NativeTargets = @($platform)
        $variant
    }
}

function Select-InstallerPlugins($Plugins, [string]$Platform) {
    foreach ($plugin in $Plugins) {
        $variant = Get-InstallerPluginVariants $plugin $Platform
        if ($variant) { $variant } else { $plugin }
    }
}

function Write-DistributionShellLauncher([string]$Directory, [string]$JarName) {
    $script = @'
#!/usr/bin/env sh
set -eu

APP_HOME=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
cd "$APP_HOME"

# The Linux and macOS packages carry their own Java in runtime/.
JAVA="$APP_HOME/runtime/bin/java"
[ -x "$JAVA" ] || JAVA=java

exec "$JAVA" \
  -Dfile.encoding=UTF-8 \
  "-Dpixivdownload.plugins-dir=$APP_HOME/plugins" \
  -cp "$APP_HOME/app/PixivDownload-VERSION.jar" \
  top.sywyar.pixivdownload.startup.DistributionLauncher run \
  "$@"
'@
    $script = $script.Replace('PixivDownload-VERSION.jar', $JarName) -replace "`r?`n", "`n"
    [IO.File]::WriteAllText((Join-Path $Directory 'run.sh'), $script, [Text.UTF8Encoding]::new($false))
}

function Get-OfficialPluginArtifactName {
    param(
        [Parameter(Mandatory = $true)]$Plugin,
        [Parameter(Mandatory = $true)][string]$Version
    )
    $extension = Get-OfficialPluginArtifactExtension $Plugin
    if ($Plugin.PSObject.Properties['Classifier']) {
        return "$($Plugin.Module)-$Version-$($Plugin.Classifier).$extension"
    }
    return "$($Plugin.Module)-$Version.$extension"
}

function Find-PrebuiltOfficialPluginArtifact {
    param(
        [Parameter(Mandatory = $true)]$Plugin,
        [Parameter(Mandatory = $true)][string]$Directory
    )
    $extension = Get-OfficialPluginArtifactExtension $Plugin
    $artifactNamePattern = '^' + [regex]::Escape($Plugin.Module) +
        '-(?:0|[1-9][0-9]*)\..*\.' + [regex]::Escape($extension) + '$'
    if ($Plugin.PSObject.Properties['Classifier']) {
        $Directory = Join-Path $Directory $Plugin.Classifier
        $artifactNamePattern = '^' + [regex]::Escape($Plugin.Module) + '-[0-9].*-' +
            [regex]::Escape($Plugin.Classifier) + '\.' + [regex]::Escape($extension) + '$'
    }
    $candidates = @(Get-ChildItem -LiteralPath $Directory -File -ErrorAction SilentlyContinue |
        Where-Object {
            $_.Name -match $artifactNamePattern -and
                $_.Name -notlike "*-sources.jar" -and
                $_.Name -notlike "*-javadoc.jar"
        } | Sort-Object LastWriteTime -Descending)
    if ($Plugin.PSObject.Properties['InstallerClassifiers'] -and $candidates.Count -gt 1) {
        throw "Ambiguous plugin artifacts for $($Plugin.Module) under $Directory."
    }
    $candidate = $candidates | Select-Object -First 1
    if (-not $candidate) {
        throw "Prebuilt plugin artifact for module $($Plugin.Module) not found under $Directory."
    }
    return $candidate.FullName
}

function Get-NightlyPluginVersion {
    param(
        [Parameter(Mandatory = $true)][string]$SourceVersion,
        [Parameter(Mandatory = $true)][string]$NightlySuffix
    )
    if ($SourceVersion -notmatch '^(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})$') {
        throw "Nightly publication requires a plain major.minor.patch source plugin.version; got '$SourceVersion'."
    }
    if ($NightlySuffix -notmatch '^nightly\.[0-9]{8}\.[1-9][0-9]{0,8}\.[1-9][0-9]{0,8}$') {
        throw "NightlySuffix must match nightly.yyyymmdd.run.attempt."
    }
    return "$SourceVersion-$NightlySuffix"
}

function Get-Sha256Hex {
    param([Parameter(Mandatory = $true)][string]$Path)
    return (Get-FileHash -Algorithm SHA256 -LiteralPath $Path).Hash.ToLowerInvariant()
}

function Resolve-SignatureToolJar {
    param(
        [Parameter(Mandatory = $true)][string]$ProjectRoot,
        [string]$SignatureToolJar
    )
    if ($SignatureToolJar) {
        if (-not (Test-Path -LiteralPath $SignatureToolJar -PathType Leaf)) {
            throw "Signature tool jar not found: $SignatureToolJar"
        }
        return (Resolve-Path -LiteralPath $SignatureToolJar).Path
    }
    $targetDir = Join-Path $ProjectRoot "pixivdownload-plugin-signature/target"
    $jar = Get-ChildItem -LiteralPath $targetDir -Filter "pixivdownload-plugin-signature-*.jar" -File -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -notlike "*-sources.jar" -and $_.Name -notlike "*-javadoc.jar" } |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    if (-not $jar) {
        throw "Could not find signature tool jar under $targetDir. Build pixivdownload-plugin-signature first or pass -SignatureToolJar."
    }
    return $jar.FullName
}

function Invoke-PluginSignatureTool {
    param(
        [Parameter(Mandatory = $true)][string]$ToolJar,
        [Parameter(Mandatory = $true)][string[]]$Arguments
    )
    & java "-cp" $ToolJar "top.sywyar.pixivdownload.plugin.signature.cli.PluginSignatureTool" @Arguments |
        ForEach-Object { Write-Host $_ }
    if ($LASTEXITCODE -ne 0) {
        throw "Plugin signature tool failed."
    }
}

function New-PluginArtifactSignature {
    param(
        [Parameter(Mandatory = $true)][string]$ToolJar,
        [Parameter(Mandatory = $true)][string]$ArtifactPath,
        [Parameter(Mandatory = $true)][string]$PluginId,
        [Parameter(Mandatory = $true)][string]$Version,
        [Parameter(Mandatory = $true)][string]$KeyId,
        [Parameter(Mandatory = $true)][string]$PrivateKeyFile,
        [Parameter(Mandatory = $true)][string]$OutputPath
    )
    Invoke-PluginSignatureTool $ToolJar @(
        "artifact",
        "--artifact", $ArtifactPath,
        "--plugin-id", $PluginId,
        "--version", $Version,
        "--key-id", $KeyId,
        "--private-key", $PrivateKeyFile,
        "--out", $OutputPath
    )
    return (Get-Content -LiteralPath $OutputPath -Raw -Encoding UTF8 | ConvertFrom-Json)
}

function Find-PluginArtifactSignatureSidecar {
    param([Parameter(Mandatory = $true)][string]$ArtifactPath)
    foreach ($candidate in @("$ArtifactPath.sig", "$ArtifactPath.sig.json")) {
        if (Test-Path -LiteralPath $candidate -PathType Leaf) {
            return (Resolve-Path -LiteralPath $candidate).Path
        }
    }
    return ""
}

function Read-PluginSignatureMetadata {
    param([Parameter(Mandatory = $true)][string]$SignaturePath)
    if (-not (Test-Path -LiteralPath $SignaturePath -PathType Leaf)) {
        throw "Plugin signature sidecar not found: $SignaturePath"
    }
    return (Get-Content -LiteralPath $SignaturePath -Raw -Encoding UTF8 | ConvertFrom-Json)
}

function Assert-PluginArtifactSignature {
    param(
        [Parameter(Mandatory = $true)][string]$ToolJar,
        [Parameter(Mandatory = $true)][string]$ArtifactPath,
        [Parameter(Mandatory = $true)][string]$SignaturePath,
        [Parameter(Mandatory = $true)][string]$PluginId,
        [Parameter(Mandatory = $true)][string]$Version,
        [long]$ExpectedSizeBytes,
        [string]$Sha256
    )
    if ($ExpectedSizeBytes -le 0) {
        $ExpectedSizeBytes = (Get-Item -LiteralPath $ArtifactPath).Length
    }
    if ([string]::IsNullOrWhiteSpace($Sha256)) {
        $Sha256 = Get-Sha256Hex $ArtifactPath
    }
    Invoke-PluginSignatureTool $ToolJar @(
        "verify-artifact",
        "--artifact", $ArtifactPath,
        "--signature", $SignaturePath,
        "--plugin-id", $PluginId,
        "--version", $Version,
        "--expected-size", ([string]$ExpectedSizeBytes),
        "--sha256", $Sha256,
        "--policy", "official"
    )
    return Read-PluginSignatureMetadata $SignaturePath
}

function Get-PluginArtifactSignatureForDistribution {
    param(
        [Parameter(Mandatory = $true)][string]$ToolJar,
        [Parameter(Mandatory = $true)][string]$ArtifactPath,
        [Parameter(Mandatory = $true)][string]$PluginId,
        [Parameter(Mandatory = $true)][string]$Version,
        [string]$ExistingSignaturePath,
        [string]$OfficialKeyId,
        [string]$PrivateKeyFile,
        [Parameter(Mandatory = $true)][string]$OutputPath
    )
    if (-not [string]::IsNullOrWhiteSpace($ExistingSignaturePath)) {
        $signature = Assert-PluginArtifactSignature $ToolJar $ArtifactPath $ExistingSignaturePath `
            $PluginId $Version (Get-Item -LiteralPath $ArtifactPath).Length (Get-Sha256Hex $ArtifactPath)
        Copy-Item -LiteralPath $ExistingSignaturePath -Destination $OutputPath -Force
        return $signature
    }

    if ([string]::IsNullOrWhiteSpace($OfficialKeyId)) {
        throw "OfficialKeyId is required when a plugin artifact has no .sig sidecar."
    }
    if ([string]::IsNullOrWhiteSpace($PrivateKeyFile) -or -not (Test-Path -LiteralPath $PrivateKeyFile -PathType Leaf)) {
        throw "PrivateKeyFile is required when a plugin artifact has no .sig sidecar."
    }

    return New-PluginArtifactSignature $ToolJar $ArtifactPath $PluginId $Version `
        $OfficialKeyId $PrivateKeyFile $OutputPath
}

function Write-PluginProvenanceSidecar {
    param(
        [Parameter(Mandatory = $true)][string]$ArtifactPath,
        [Parameter(Mandatory = $true)][long]$ExpectedSizeBytes,
        [Parameter(Mandatory = $true)][string]$Sha256,
        [Parameter(Mandatory = $true)]$Signature,
        [Parameter(Mandatory = $true)][string]$VerifiedAt
    )
    $artifact = Get-Item -LiteralPath $ArtifactPath
    $artifactSizeBytes = [int64]$artifact.Length
    $artifactSha256 = Get-Sha256Hex $ArtifactPath
    if ($artifactSizeBytes -ne $ExpectedSizeBytes) {
        throw "Artifact size mismatch for provenance: $ArtifactPath"
    }
    if (-not [string]::Equals($artifactSha256, $Sha256, [System.StringComparison]::OrdinalIgnoreCase)) {
        throw "Artifact SHA-256 mismatch for provenance: $ArtifactPath"
    }
    $provenanceDir = Join-Path $artifact.Directory.FullName "provenance"
    New-Item -ItemType Directory -Force -Path $provenanceDir | Out-Null
    $sidecar = Join-Path $provenanceDir "$($artifact.Name).pixiv-plugin-provenance"
    $lines = @(
        "formatVersion=1",
        "source=MARKET_CATALOG",
        "repositoryId=official",
        "officialRepository=true",
        "expectedSizeBytes=$ExpectedSizeBytes",
        "expectedSha256=$Sha256",
        "artifactSizeBytes=$artifactSizeBytes",
        "artifactSha256=$artifactSha256",
        "signature.formatVersion=$($Signature.formatVersion)",
        "signature.algorithm=$($Signature.algorithm)",
        "signature.keyId=$($Signature.keyId)",
        "signature.value=$($Signature.value)",
        "status=VERIFIED",
        "keyId=$($Signature.keyId)",
        "publisher=PixivDownloader",
        "trustLabel=PixivDownloader official plugin root",
        "verifiedAt=$VerifiedAt",
        "diagnosticCode=VERIFIED"
    )
    [System.IO.File]::WriteAllText($sidecar, (($lines -join "`n") + "`n"), (New-Object System.Text.UTF8Encoding($false)))
    return $sidecar
}

function Write-UnsignedLocalPluginProvenanceSidecar {
    param(
        [Parameter(Mandatory = $true)][string]$ArtifactPath,
        [Parameter(Mandatory = $true)][string]$VerifiedAt,
        [Parameter(Mandatory = $true)][ValidateRange(0, 2147483647)][int]$AppSdkMajor
    )
    $artifact = Get-Item -LiteralPath $ArtifactPath
    $provenanceDir = Join-Path $artifact.Directory.FullName "provenance"
    New-Item -ItemType Directory -Force -Path $provenanceDir | Out-Null
    $sidecar = Join-Path $provenanceDir "$($artifact.Name).pixiv-plugin-provenance"
    $artifactSha256 = Get-Sha256Hex $ArtifactPath
    $descriptor = Read-PluginDescriptor $ArtifactPath
    $pluginId = $descriptor['plugin.id']
    if ($pluginId -notmatch '^[A-Za-z0-9._-]+$') { throw 'Invalid local plugin id.' }
    $executionMode = switch ($descriptor['pixiv.execution-mode']) {
        'host-process-full-trust' { 'HOST_PROCESS_FULL_TRUST' }
        'declarative-process' { 'DECLARATIVE_PROCESS' }
        default { throw 'Local plugin must declare a supported execution mode.' }
    }
    # The explicit local-test opt-in approves these exact bytes, never a publisher or repository.
    $lines = @(
        "formatVersion=3",
        "source=LOCAL_UPLOAD",
        "officialRepository=false",
        "developmentOnly=false",
        "artifactSizeBytes=$($artifact.Length)",
        "artifactSha256=$artifactSha256",
        "status=UNSIGNED_ALLOWED",
        "verifiedAt=$VerifiedAt",
        "diagnosticCode=UNSIGNED_ALLOWED",
        "trust.pluginId=$pluginId",
        "trust.repositoryOfficial=false",
        "trust.artifactSha256=$artifactSha256",
        "trust.executionMode=$executionMode",
        "trust.approvedAt=$VerifiedAt",
        "trust.approvedAppSdkMajor=$AppSdkMajor",
        "trust.approvalType=EXACT_ARTIFACT"
    )
    [System.IO.File]::WriteAllText($sidecar, (($lines -join "`n") + "`n"), (New-Object System.Text.UTF8Encoding($false)))
    return $sidecar
}

function Assert-NoPrivateKeyMaterial {
    param([Parameter(Mandatory = $true)][string]$Path)
    if (-not (Test-Path -LiteralPath $Path)) { return }
    $header = '-----BEGIN (?:[A-Z]+ )?PRIVATE KEY-----'
    $buffer = New-Object char[] 16384
    foreach ($file in Get-ChildItem -LiteralPath $Path -Recurse -File) {
        $reader = [IO.StreamReader]::new($file.FullName, [Text.Encoding]::UTF8, $true)
        try {
            $tail = ''
            while (($count = $reader.Read($buffer, 0, $buffer.Length)) -gt 0) {
                $text = $tail + [string]::new($buffer, 0, $count)
                if ($text -match ($header + '[\sA-Za-z0-9+/=]')) {
                    throw "Private key material found under output directory: $($file.FullName)"
                }
                $tail = $text.Substring([Math]::Max(0, $text.Length - 128))
            }
            if ($tail -match ($header + '$')) {
                throw "Private key material found under output directory: $($file.FullName)"
            }
        } finally { $reader.Dispose() }
    }
}

function Import-ZipFileAssembly {
    if (([System.Management.Automation.PSTypeName]"System.IO.Compression.ZipFile").Type) {
        return
    }

    foreach ($assemblyName in @(
        "System.IO.Compression.FileSystem",
        "System.IO.Compression.ZipFile",
        "System.IO.Compression"
    )) {
        try {
            Add-Type -AssemblyName $assemblyName -ErrorAction Stop
            if (([System.Management.Automation.PSTypeName]"System.IO.Compression.ZipFile").Type) {
                return
            }
        } catch {
            # Try the next assembly name.
        }
    }

    throw "Unable to load System.IO.Compression.ZipFile assembly."
}

function Get-ZipEntryNames {
    param([Parameter(Mandatory = $true)][string]$Path)
    Import-ZipFileAssembly
    $archive = [System.IO.Compression.ZipFile]::OpenRead($Path)
    try {
        return @($archive.Entries | ForEach-Object { $_.FullName })
    } finally {
        $archive.Dispose()
    }
}

function Read-ZipProperties {
    param(
        [Parameter(Mandatory = $true)][string]$JarPath,
        [Parameter(Mandatory = $true)][string]$EntryName
    )
    Import-ZipFileAssembly
    $archive = [System.IO.Compression.ZipFile]::OpenRead($JarPath)
    try {
        $entry = $archive.GetEntry($EntryName)
        if (-not $entry) { return $null }
        $reader = New-Object System.IO.StreamReader($entry.Open(), [System.Text.Encoding]::UTF8)
        try { $text = $reader.ReadToEnd() } finally { $reader.Dispose() }
    } finally {
        $archive.Dispose()
    }
    $props = @{}
    foreach ($line in ($text -split "`r?`n")) {
        $trimmed = $line.Trim()
        if (-not $trimmed -or $trimmed.StartsWith("#")) { continue }
        $idx = $trimmed.IndexOf("=")
        if ($idx -lt 1) { continue }
        $props[$trimmed.Substring(0, $idx).Trim()] = $trimmed.Substring($idx + 1).Trim()
    }
    return $props
}

function Read-PluginDescriptor {
    param([Parameter(Mandatory = $true)][string]$JarPath)
    return Read-ZipProperties -JarPath $JarPath -EntryName "plugin.properties"
}

function Get-HeadlessSkippedPluginIds {
    param([string]$PluginDirectory, [object[]]$Manifest, [hashtable]$AdditionalArtifacts = @{})
    $artifacts = [Collections.Generic.Dictionary[string,string]]::new([StringComparer]::Ordinal)
    foreach ($entry in $Manifest) {
        $artifacts.Add($entry.id, (Join-Path $PluginDirectory ([IO.Path]::GetFileName($entry.file))))
    }
    foreach ($entry in $AdditionalArtifacts.GetEnumerator()) {
        $artifacts.Add($entry.Key, $entry.Value)
    }
    $descriptors = [Collections.Generic.Dictionary[string,object]]::new([StringComparer]::Ordinal)
    $pending = [Collections.Generic.Queue[string]]::new()
    foreach ($entry in $artifacts.GetEnumerator()) {
        $descriptor = Read-PluginDescriptor $entry.Value
        if (!$descriptor -or $descriptor['plugin.id'] -cne $entry.Key) { throw "Plugin ID mismatch in $($entry.Value)" }
        $descriptors.Add($entry.Key, $descriptor)
        if ($descriptor['pixiv.desktop-only'] -ne 'true') { $pending.Enqueue($entry.Key) }
    }
    $required = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    while ($pending.Count) {
        $id = $pending.Dequeue()
        if (!$required.Add($id)) { continue }
        foreach ($edge in ([string]$descriptors[$id]['plugin.dependencies'] -split ',')) {
            $dependency = ($edge.Trim() -split '@', 2)[0].Trim()
            if (!$dependency -or $dependency.EndsWith('?')) { continue }
            if (!$descriptors.ContainsKey($dependency)) { throw "Missing required dependency $dependency for $id" }
            $pending.Enqueue($dependency)
        }
    }
    $descriptors.Keys | Where-Object { !$required.Contains($_) } | Sort-Object
}

function Assert-ProguardProcessedArtifact {
    param([Parameter(Mandatory = $true)][string]$JarPath)
    $metadata = Read-ZipProperties -JarPath $JarPath -EntryName "META-INF/pixivdownload-proguard.properties"
    if (-not $metadata) {
        throw "Release artifact is missing ProGuard metadata: $JarPath"
    }
    $expectedMetadata = [ordered]@{
        formatVersion = "1"
        shrink = "true"
        optimize = "true"
        obfuscate = "false"
    }
    foreach ($expected in $expectedMetadata.GetEnumerator()) {
        if ($metadata[$expected.Key] -ne $expected.Value) {
            throw "Release artifact has invalid ProGuard metadata '$($expected.Key)': $JarPath"
        }
    }
    if ([string]::IsNullOrWhiteSpace([string]$metadata["proguard.version"])) {
        throw "Release artifact ProGuard version is missing: $JarPath"
    }
}

function Assert-BootJarBoundary {
    param([string]$JarPath)
    Assert-ProguardProcessedArtifact $JarPath
    $entries = Get-ZipEntryNames $JarPath
    # Shared SDK contracts may be merged into BOOT-INF/classes; reject plugin implementations only.
    $forbidden = @(
        "BOOT-INF/classes/i18n/ai/",
        "BOOT-INF/classes/i18n/mail/",
        "BOOT-INF/classes/i18n/novel/",
        "BOOT-INF/classes/i18n/push/",
        "BOOT-INF/classes/i18n/tts/",
        "BOOT-INF/classes/i18n/web/ai",
        "BOOT-INF/classes/i18n/web/artwork",
        "BOOT-INF/classes/i18n/web/batch",
        "BOOT-INF/classes/i18n/web/douyin",
        "BOOT-INF/classes/i18n/web/duplicates",
        "BOOT-INF/classes/i18n/web/pixiv-batch-downloader-import",
        "BOOT-INF/classes/i18n/web/pixiv-content",
        "BOOT-INF/classes/i18n/http/pixiv-content-",
        "BOOT-INF/classes/i18n/web/gallery",
        "BOOT-INF/classes/i18n/web/gui-compose",
        "BOOT-INF/classes/i18n/web/gui-swing",
        "BOOT-INF/classes/i18n/web/mail",
        "BOOT-INF/classes/i18n/web/narration",
        "BOOT-INF/classes/i18n/web/notification",
        "BOOT-INF/classes/i18n/web/novel",
        "BOOT-INF/classes/i18n/web/push",
        "BOOT-INF/classes/i18n/web/series",
        "BOOT-INF/classes/i18n/web/showcase",
        "BOOT-INF/classes/i18n/web/stats",
        "BOOT-INF/classes/i18n/web/translate",
        "BOOT-INF/classes/i18n/web/tts",
        "BOOT-INF/classes/i18n/web/userscript",
        "BOOT-INF/classes/mail/",
        "BOOT-INF/classes/org/pf4j/",
        "BOOT-INF/classes/static/pixiv-batch-downloader-import/",
        "BOOT-INF/classes/userscripts/pixiv-batch-downloader-import.user.js",
        "BOOT-INF/classes/top/sywyar/pixivdownload/pixivbatchdownloaderimport/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/pixivcontent/",
        "BOOT-INF/classes/static/pixiv-ai",
        "BOOT-INF/classes/static/pixiv-translation",
        "BOOT-INF/classes/static/pixiv-artwork",
        "BOOT-INF/classes/static/pixiv-batch",
        "BOOT-INF/classes/static/pixiv-douyin-download",
        "BOOT-INF/classes/static/pixiv-douyin-gallery",
        "BOOT-INF/classes/static/pixiv-douyin.html",
        "BOOT-INF/classes/static/pixiv-douyin/",
        "BOOT-INF/classes/static/pixiv-duplicates",
        "BOOT-INF/classes/static/pixiv-gallery",
        "BOOT-INF/classes/static/pixiv-novel-download",
        "BOOT-INF/classes/static/pixiv-novel-gallery",
        "BOOT-INF/classes/static/pixiv-novel.html",
        "BOOT-INF/classes/static/pixiv-novel/",
        "BOOT-INF/classes/static/pixiv-series",
        "BOOT-INF/classes/static/pixiv-showcase",
        "BOOT-INF/classes/static/pixiv-stats",
        "BOOT-INF/classes/static/pixiv-tts",
        "BOOT-INF/classes/static/userscripts/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/ai/AiConfig",
        "BOOT-INF/classes/top/sywyar/pixivdownload/ai/AiPf4jPlugin",
        "BOOT-INF/classes/top/sywyar/pixivdownload/ai/AiPlugin",
        "BOOT-INF/classes/top/sywyar/pixivdownload/ai/OpenAiCompatibleAiClient",
        "BOOT-INF/classes/top/sywyar/pixivdownload/ai/controller/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/ai/http/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/ai/model/AiModelInfo",
        "BOOT-INF/classes/top/sywyar/pixivdownload/ai/preset/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/ai/probe/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/douyin/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/download/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/duplicate/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/gallery/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/gallerytools/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/guicompose/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/guitheme/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/mail/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/multimodesurvey/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/notification/MailNotificationSink",
        "BOOT-INF/classes/top/sywyar/pixivdownload/notification/NotificationPushTestController",
        "BOOT-INF/classes/top/sywyar/pixivdownload/notification/PushNotificationSink",
        "BOOT-INF/classes/top/sywyar/pixivdownload/notificationbase/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/novel/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/novelgallery/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/push/MarkdownEscape",
        "BOOT-INF/classes/top/sywyar/pixivdownload/push/OutboundRequest",
        "BOOT-INF/classes/top/sywyar/pixivdownload/push/PushChannelIds",
        "BOOT-INF/classes/top/sywyar/pixivdownload/push/PushConfig",
        "BOOT-INF/classes/top/sywyar/pixivdownload/push/PushHttpSender",
        "BOOT-INF/classes/top/sywyar/pixivdownload/push/PushMessageFactory",
        "BOOT-INF/classes/top/sywyar/pixivdownload/push/PushPf4jPlugin",
        "BOOT-INF/classes/top/sywyar/pixivdownload/push/PushPlugin",
        "BOOT-INF/classes/top/sywyar/pixivdownload/push/channel/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/push/controller/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/push/http/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/recoverysentinel/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/stats/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/DefaultEdgeTtsWebSocketConnector",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/EdgeTts",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/TtsGuestRateLimitConfig",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/TtsPf4jPlugin",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/TtsPlugin",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/TtsRateLimitService",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/TtsRuntimeFiles",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/controller/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/dto/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/http/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/AbstractHttp",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/CosyVoice",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/Doubao",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/ElevenLabs",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/Fish",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/MiMo",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/MiniMax",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/Qwen",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/TtsPluginConfig",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/VoxCpm",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/cosyvoice/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/doubao/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/elevenlabs/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/fish/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/http/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/mimo/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/minimax/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/qwen/",
        "BOOT-INF/classes/top/sywyar/pixivdownload/tts/narration/engine/voxcpm/",
        "BOOT-INF/lib/angus-",
        "BOOT-INF/lib/desktop-jvm-",
        "BOOT-INF/lib/flatlaf-",
        "BOOT-INF/lib/jakarta.activation-api-",
        "BOOT-INF/lib/jakarta.mail-",
        "BOOT-INF/lib/jna-",
        "BOOT-INF/lib/kotlin-stdlib-",
        "BOOT-INF/lib/skiko-awt-",
        "BOOT-INF/lib/spring-context-support-",
        "BOOT-INF/lib/ui-desktop-"
    )
    foreach ($prefix in $forbidden) {
        $leaked = $entries | Where-Object { $_.StartsWith($prefix) -and -not $_.EndsWith("/") }
        if ($leaked) {
            throw "Boot jar boundary violated - contains '$prefix' entries: $JarPath"
        }
    }
    # The boot jar root must not be a plugin descriptor (the boot jar is not an external plugin package).
    if ($entries -contains "plugin.properties") {
        throw "Boot jar must not contain a root plugin.properties: $JarPath"
    }
    # PF4J must travel as a nested library only (BOOT-INF/lib/pf4j-*.jar), not as loose classes.
    $pf4jLib = $entries | Where-Object { $_ -match "^BOOT-INF/lib/pf4j-.*\.jar$" }
    if (-not $pf4jLib) {
        throw "Boot jar is missing the nested PF4J runtime (BOOT-INF/lib/pf4j-*.jar): $JarPath"
    }
}

function Find-ModuleJar {
    # Locate a reactor module's built jar under <ProjectRoot>/<Module>/target (excludes sources/javadoc).
    param(
        [Parameter(Mandatory = $true)][string]$Module,
        [Parameter(Mandatory = $true)][string]$ProjectRoot
    )
    $targetDir = Join-Path $ProjectRoot "$Module/target"
    if (-not (Test-Path -LiteralPath $targetDir)) {
        throw "Module target not built: $targetDir (run with -Build or 'mvn package' first)."
    }
    $jar = Get-ChildItem -LiteralPath $targetDir -Filter "$Module-*.jar" -File -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -notlike "*-sources.jar" -and $_.Name -notlike "*-javadoc.jar" } |
            Sort-Object LastWriteTime -Descending |
            Select-Object -First 1
    if (-not $jar) {
        throw "Could not find built jar under $targetDir for module $Module."
    }
    return $jar.FullName
}

function Find-ModulePluginArtifact {
    param(
        [Parameter(Mandatory = $true)]$Plugin,
        [Parameter(Mandatory = $true)][string]$ProjectRoot
    )
    if ($Plugin.PSObject.Properties['Classifier']) {
        return Find-PrebuiltOfficialPluginArtifact $Plugin (Join-Path $ProjectRoot "$($Plugin.Module)/target")
    }
    $format = if ($Plugin.Format) { $Plugin.Format } else { "jar" }
    if ($format -eq "jar") {
        return Find-ModuleJar $Plugin.Module $ProjectRoot
    }
    if ($format -ne "zip") {
        throw "Unsupported official plugin artifact format '$format' for $($Plugin.Id)."
    }
    $targetDir = Join-Path $ProjectRoot "$($Plugin.Module)/target"
    if (-not (Test-Path -LiteralPath $targetDir)) {
        throw "Module target not built: $targetDir (run with -Build or 'mvn package' first)."
    }
    $zip = Get-ChildItem -LiteralPath $targetDir -Filter "$($Plugin.Module)-*.zip" -File -ErrorAction SilentlyContinue |
            Sort-Object LastWriteTime -Descending |
            Select-Object -First 1
    if (-not $zip) {
        throw "Could not find built zip under $targetDir for module $($Plugin.Module)."
    }
    return $zip.FullName
}

function Assert-ThinPluginJar {
    # Verify a PF4J plugin jar is "thin": root plugin.properties, no BOOT-INF/, no bundled PF4J /
    # Spring / shared-contract classes (deps must be provided by the host), and the declared
    # plugin.id matches what we expect. Returns the parsed plugin.properties map.
    param(
        [Parameter(Mandatory = $true)][string]$JarPath,
        [Parameter(Mandatory = $true)][string]$ExpectedId
    )
    $entries = Get-ZipEntryNames $JarPath
    if ($entries -notcontains "plugin.properties") {
        throw "Plugin jar is not a valid PF4J package (missing root plugin.properties): $JarPath"
    }
    foreach ($prefix in @("BOOT-INF/", "org/pf4j/", "org/springframework/", "top/sywyar/pixivdownload/plugin/api/")) {
        $leaked = $entries | Where-Object { $_.StartsWith($prefix) }
        if ($leaked) {
            throw "Plugin jar is not thin - leaked '$prefix' entries (deps must be provided): $JarPath"
        }
    }
    $privateLibs = $entries | Where-Object { $_ -match "^lib/[^/]+\.jar$" }
    if ($privateLibs) {
        throw "Plugin jar is not thin - found private lib/*.jar entries: $JarPath"
    }
    $descriptor = Read-PluginDescriptor $JarPath
    if (-not $descriptor -or -not $descriptor["plugin.id"]) {
        throw "Plugin jar plugin.properties missing plugin.id: $JarPath"
    }
    if ($descriptor["plugin.id"] -ne $ExpectedId) {
        throw "Plugin jar declares id '$($descriptor['plugin.id'])' but expected '$ExpectedId': $JarPath"
    }
    return $descriptor
}

function Assert-JarWithPrivatePluginLibs {
    # Verify a PF4J plugin jar with private dependencies: root plugin.properties, plugin classes/resources at
    # normal jar paths, and declared private runtime dependencies present under lib/.
    param(
        [Parameter(Mandatory = $true)][string]$JarPath,
        [Parameter(Mandatory = $true)]$Plugin
    )
    $ExpectedId = $Plugin.Id
    $entries = Get-ZipEntryNames $JarPath
    if ($entries -notcontains "plugin.properties") {
        throw "Plugin jar is not a PF4J package (missing root plugin.properties): $JarPath"
    }
    $classPrefix = if ($Plugin.ClassPrefix) { $Plugin.ClassPrefix } else { "top/sywyar/pixivdownload/" }
    if (-not ($entries | Where-Object { $_.StartsWith($classPrefix) })) {
        throw "Plugin jar missing expected plugin classes '$classPrefix': $JarPath"
    }
    $libJars = @($entries | Where-Object { $_ -match "^lib/[^/]+\.jar$" })
    if (-not $libJars) {
        throw "Plugin jar missing lib/*.jar payload: $JarPath"
    }
    if ($Plugin.PSObject.Properties['NativeTargets']) {
        $runtimes = @($libJars | Where-Object { $_ -clike 'lib/skiko-awt-runtime-*' })
        if ($runtimes.Count -ne $Plugin.NativeTargets.Count) {
            throw "Unexpected Skiko native runtime set in $JarPath. Expected: $($Plugin.NativeTargets -join ', ')"
        }
        foreach ($target in $Plugin.NativeTargets) {
            $pattern = '^lib/skiko-awt-runtime-' + [regex]::Escape($target) + '-[0-9][^/]*\.jar$'
            if (@($runtimes -cmatch $pattern).Count -ne 1) { throw "Missing Skiko runtime $target in $JarPath." }
        }
    }
    $requiredLibPatterns = @($Plugin.RequiredLibPatterns)
    foreach ($required in $requiredLibPatterns) {
        $match = $libJars | Where-Object { (Split-Path $_ -Leaf) -match $required }
        if (-not $match) {
            throw "Plugin jar missing required dependency in lib/: $required ($JarPath)"
        }
    }
    foreach ($prefix in @("BOOT-INF/", "top/sywyar/pixivdownload/plugin/api/", "org/pf4j/")) {
        $leaked = $entries | Where-Object { $_.StartsWith($prefix) }
        if ($leaked) {
            throw "Plugin jar leaked forbidden '$prefix' entries: $JarPath"
        }
    }
    $descriptor = Read-PluginDescriptor $JarPath
    if (-not $descriptor -or -not $descriptor["plugin.id"]) {
        throw "Plugin jar plugin.properties missing plugin.id: $JarPath"
    }
    if ($descriptor["plugin.id"] -ne $ExpectedId) {
        throw "Plugin jar declares id '$($descriptor['plugin.id'])' but expected '$ExpectedId': $JarPath"
    }
    return $descriptor
}

function Assert-OfficialPluginArtifact {
    param(
        [Parameter(Mandatory = $true)][string]$ArtifactPath,
        [Parameter(Mandatory = $true)]$Plugin
    )
    $format = if ($Plugin.Format) { $Plugin.Format } else { "jar" }
    if ($format -eq "jar") {
        if ($Plugin.PrivateLibs) {
            return Assert-JarWithPrivatePluginLibs $ArtifactPath $Plugin
        }
        return Assert-ThinPluginJar $ArtifactPath $Plugin.Id
    }
    if ($format -eq "zip") {
        throw "Official plugin '$($Plugin.Id)' is configured as zip; official plugin artifacts must be jar."
    }
    throw "Unsupported official plugin artifact format '$format' for $($Plugin.Id)."
}

function Get-NormalizedDistributionPath {
    # Resolve a path to an absolute path with trailing separators trimmed
    # (filesystem roots stay untouched). All path comparisons must go through
    # this so parent/child checks use full paths with explicit separators,
    # never string prefixes like C:\foo\bar2 vs C:\foo\bar.
    param([Parameter(Mandatory = $true)][string]$Path)
    if ([string]::IsNullOrWhiteSpace($Path)) {
        throw "Path is empty; refusing to normalize."
    }
    $full = [System.IO.Path]::GetFullPath($Path)
    $parent = [System.IO.Path]::GetDirectoryName($full)
    if ([string]::IsNullOrEmpty($parent)) {
        # Drive / filesystem root: keep the trailing separator form.
        return $full
    }
    return $full.TrimEnd(
        [System.IO.Path]::DirectorySeparatorChar,
        [System.IO.Path]::AltDirectorySeparatorChar)
}

function Test-PathSameOrDescendant {
    # True when $Path equals $Parent or lives strictly inside $Parent.
    # Comparison is full-path based with explicit separator boundaries and
    # case-insensitive (Windows style), so C:\foo\bar2 is never a child of
    # C:\foo\bar.
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)][string]$Parent
    )
    $normalizedPath = Get-NormalizedDistributionPath $Path
    $normalizedParent = Get-NormalizedDistributionPath $Parent
    $comparison = [System.StringComparison]::OrdinalIgnoreCase
    if ($normalizedPath.Equals($normalizedParent, $comparison)) {
        return $true
    }
    $sep = [System.IO.Path]::DirectorySeparatorChar
    $alt = [System.IO.Path]::AltDirectorySeparatorChar
    if ($normalizedParent.EndsWith([string]$sep) -or $normalizedParent.EndsWith([string]$alt)) {
        return $normalizedPath.StartsWith($normalizedParent, $comparison)
    }
    return $normalizedPath.StartsWith($normalizedParent + $sep, $comparison) -or
        $normalizedPath.StartsWith($normalizedParent + $alt, $comparison)
}

function Assert-SafeDistributionOutputDirectory {
    # Fail before any recursive delete of an output directory. Refuses:
    #   - a drive / filesystem root;
    #   - the repository root and any ancestor of it;
    #   - inside the repository anything that is not <repo>/build/<subdir>
    #     (so source directories like scripts/, src/, module dirs and the
    #     build root itself are all rejected);
    #   - any overlap (equality, containment in either direction) with a
    #     protected input path, so a distribution script can never delete its
    #     own inputs.
    # External (repository-external) temp directories remain allowed.
    # Returns the resolved normalized absolute path. Errors name the output
    # dir, the conflicting protected path and the conflict type; they only
    # ever print paths, never private key material.
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)][string]$ProjectRoot,
        [string[]]$ProtectedPaths
    )
    if ([string]::IsNullOrWhiteSpace($Path)) {
        throw "Output dir path is empty; refusing to delete."
    }
    $full = [System.IO.Path]::GetFullPath($Path)
    $parent = [System.IO.Path]::GetDirectoryName($full)
    if ([string]::IsNullOrEmpty($parent)) {
        throw "Refusing to use a drive/filesystem root as the output dir: $full"
    }
    $outputDir = Get-NormalizedDistributionPath $Path
    $repoRoot = Get-NormalizedDistributionPath $ProjectRoot
    $comparison = [System.StringComparison]::OrdinalIgnoreCase

    if ($outputDir.Equals($repoRoot, $comparison)) {
        throw "Refusing to use the repository root as the output dir: $outputDir"
    }
    if (Test-PathSameOrDescendant $repoRoot $outputDir) {
        throw "Refusing to use an ancestor of the repository root as the output dir: $outputDir (repository root is $repoRoot)"
    }
    if (Test-PathSameOrDescendant $outputDir $repoRoot) {
        $buildRoot = Get-NormalizedDistributionPath (Join-Path $ProjectRoot "build")
        if ($outputDir.Equals($buildRoot, $comparison)) {
            throw "Refusing to use the build root as the output dir: $outputDir"
        }
        if (-not (Test-PathSameOrDescendant $outputDir $buildRoot)) {
            throw "Refusing to use a repository source directory as the output dir: $outputDir (only <repository>/build/<subdirectory> is allowed inside the repository)"
        }
    }

    foreach ($protected in @($ProtectedPaths)) {
        if ([string]::IsNullOrWhiteSpace($protected)) { continue }
        $protectedFull = [System.IO.Path]::GetFullPath($protected)
        $protectedPath = Get-NormalizedDistributionPath $protected
        if ($protectedPath.Equals($repoRoot, $comparison)) {
            # The repository root is governed by the repository rules above,
            # not by the generic overlap loop, so regular
            # <repo>/build/<subdir> outputs stay allowed.
            continue
        }
        $protectedIsFile = Test-Path -LiteralPath $protectedFull -PathType Leaf
        if ($outputDir.Equals($protectedPath, $comparison)) {
            throw "Output dir overlaps a protected path: $outputDir equals $protectedPath"
        }
        if ($protectedIsFile) {
            if (Test-PathSameOrDescendant $protectedPath $outputDir) {
                throw "Output dir contains protected input file: $outputDir contains $protectedPath"
            }
        } else {
            if (Test-PathSameOrDescendant $outputDir $protectedPath) {
                throw "Output dir is inside protected input directory: $outputDir is inside $protectedPath"
            }
            if (Test-PathSameOrDescendant $protectedPath $outputDir) {
                throw "Output dir contains protected input directory: $outputDir contains $protectedPath"
            }
        }
    }
    return $outputDir
}
