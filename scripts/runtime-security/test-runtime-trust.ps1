[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$RuntimeHome,
    [ValidateSet('All', 'Cleanup', 'Runtime')][string]$Check = 'All'
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$runtimeJava = Join-Path $RuntimeHome $(if ([IO.Path]::DirectorySeparatorChar -eq '\') { 'bin/java.exe' } else { 'bin/java' })
if (-not (Test-Path -LiteralPath $runtimeJava -PathType Leaf)) { throw "Missing bundled Java: $runtimeJava" }
$tempBase = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\', '/')
$work = Join-Path $tempBase ('pixiv-runtime-trust-' + [Guid]::NewGuid().ToString('N'))
[IO.Directory]::CreateDirectory($work) | Out-Null
try {
    & javac --release 25 -encoding UTF-8 -d $work `
        (Join-Path $PSScriptRoot 'RemoveDistrustedCa.java') `
        (Join-Path $PSScriptRoot 'RuntimeTrustTest.java')
    if ($LASTEXITCODE -ne 0) { throw 'Runtime trust probe compilation failed.' }
    $fixtures = Join-Path $PSScriptRoot 'fixtures'
    $checks = switch ($Check) {
        'All' { 'Cleanup'; 'Runtime' }
        'Cleanup' { 'Cleanup' }
        'Runtime' { 'Runtime' }
    }
    foreach ($phase in $checks) {
        & $runtimeJava '-Dfile.encoding=UTF-8' '-Dcom.sun.security.enableAIAcaIssuers=false' `
            -cp $work RuntimeTrustTest $phase $fixtures $work
        if ($LASTEXITCODE -ne 0) { throw "$phase verification failed for $RuntimeHome (exit code $LASTEXITCODE)." }
    }
} finally {
    $resolved = [IO.Path]::GetFullPath($work)
    if ((Split-Path -Parent $resolved).TrimEnd('\', '/') -ne $tempBase -or
        (Split-Path -Leaf $resolved) -notlike 'pixiv-runtime-trust-*') { throw 'Unsafe probe cleanup.' }
    Remove-Item -LiteralPath $resolved -Recurse -Force
}
