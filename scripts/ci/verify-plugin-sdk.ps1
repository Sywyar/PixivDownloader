[CmdletBinding()]
param([string]$ProjectRoot)
$ErrorActionPreference = 'Stop'
if (-not $ProjectRoot) { $ProjectRoot = Split-Path -Parent (Split-Path -Parent $PSScriptRoot) }
. (Join-Path $ProjectRoot 'scripts/plugin-distribution-common.ps1')
. (Join-Path $ProjectRoot 'scripts/market-content-publication.ps1')
$tool = Resolve-MarketContentTool $ProjectRoot
$sdkVersion = Get-PixivDownloadSdkVersion $ProjectRoot
[xml]$pom = Get-Content -LiteralPath (Join-Path $ProjectRoot 'pom.xml') -Raw -Encoding UTF8
$dependencyVersion = [string]($pom.project.build.plugins.plugin | Where-Object { $_.artifactId -eq 'maven-dependency-plugin' }).version
if (-not $dependencyVersion) { throw 'Maven dependency plugin version is missing.' }
$modules = @('pixivdownload-sdk-info', 'pixivdownload-plugin-api', 'pixivdownload-core-api')
$candidate = @($modules | ForEach-Object { Find-ModuleJar $_ $ProjectRoot }) -join [IO.Path]::PathSeparator
$baselines = @{ candidate = $candidate }
$versions = [Collections.Generic.Dictionary[string,string]]::new([StringComparer]::Ordinal)
$plugins = @(Get-OfficialDistributionPlugins -IncludeOptional)
if (-not $plugins.Count) { throw 'No distribution plugins to verify.' }
$checks = [Collections.Generic.List[object]]::new()
foreach ($plugin in $plugins) {
    $artifact = Find-ModulePluginArtifact $plugin $ProjectRoot
    $descriptor = Read-PluginDescriptor $artifact
    $requires = [string]$descriptor['plugin.requires']
    if ($descriptor['plugin.id'] -cne $plugin.Id -or [string]::IsNullOrWhiteSpace($requires)) {
        throw "Invalid plugin descriptor for $($plugin.Id)."
    }
    if (-not $versions.ContainsKey($requires)) {
        $resolved = & node (Join-Path $PSScriptRoot 'plugin-version-policy.mjs') --sdk-baseline $requires $sdkVersion
        if ($LASTEXITCODE -ne 0 -or -not $resolved) { throw "Invalid SDK requirement for $($plugin.Id)." }
        $versions.Add($requires, $resolved)
    }
    $version = $versions[$requires]
    if (-not $baselines.ContainsKey($version)) {
        $directory = Join-Path $ProjectRoot "target/plugin-sdk-baselines/$version"
        foreach ($module in $modules) {
            $mavenArgs = @('-B', '-ntp', '-N', '-f', (Join-Path $ProjectRoot 'pom.xml'),
                "org.apache.maven.plugins:maven-dependency-plugin:${dependencyVersion}:copy",
                "-Dartifact=io.github.sywyar.pixivdownloader:${module}:${version}:jar",
                "-DoutputDirectory=$directory", '-Dtransitive=false')
            & mvn @mavenArgs
            if ($LASTEXITCODE -ne 0) { throw "Cannot resolve declared SDK baseline $version ($module)." }
        }
        $baselines[$version] = @($modules | ForEach-Object { Join-Path $directory "$_-$version.jar" }) -join [IO.Path]::PathSeparator
    }
    $checks.Add([pscustomobject]@{ Id = $plugin.Id; Artifact = $artifact; Requires = $requires; Version = $version })
}
foreach ($group in ($checks | Group-Object -Property Version -CaseSensitive)) {
    $artifacts = @($group.Group.Artifact)
    & java -jar $tool verify-sdk-usage @artifacts $baselines[$group.Name] $candidate
    if ($LASTEXITCODE -ne 0) { throw "Plugin SDK verification failed for baseline $($group.Name)." }
    foreach ($check in $group.Group) {
        Write-Host "Verified $($check.Id): plugin.requires=$($check.Requires); baseline=$($check.Version)"
    }
}
