<#
.SYNOPSIS
    Builds the trimmed Java runtime bundled with the Windows, Linux and macOS packages.

.DESCRIPTION
    One owner for the module list, the certificate restrictions and the runtime trust check.
    ASCII-only: dot-sourced by scripts that also run under Windows PowerShell 5.1.
#>

$PackagedRuntimeModules = "java.base,java.compiler,java.datatransfer,java.desktop,java.instrument,java.logging,java.management,java.naming,java.net.http,java.prefs,java.rmi,java.scripting,java.security.jgss,java.security.sasl,java.sql,java.sql.rowset,java.xml,jdk.charsets,jdk.crypto.cryptoki,jdk.crypto.ec,jdk.httpserver,jdk.jartool,jdk.localedata,jdk.management,jdk.net,jdk.unsupported,jdk.zipfs"

function Get-PackagedRuntimeJava {
    param([Parameter(Mandatory = $true)][string]$RuntimeHome)
    $name = if ([IO.Path]::DirectorySeparatorChar -eq '\') { 'bin/java.exe' } else { 'bin/java' }
    return Join-Path $RuntimeHome $name
}

function New-PackagedRuntime {
    param([Parameter(Mandatory = $true)][string]$Destination)
    Write-Host "==> Building trimmed runtime image" -ForegroundColor Cyan
    & jlink --add-modules $PackagedRuntimeModules --strip-debug --no-man-pages --no-header-files `
        '--compress=2' --output $Destination
    if ($LASTEXITCODE -ne 0) { throw "Command failed: jlink (exit $LASTEXITCODE)" }

    Write-Host "==> Applying bundled runtime certificate restrictions" -ForegroundColor Cyan
    & java '-Dfile.encoding=UTF-8' --source 17 `
        (Join-Path $PSScriptRoot 'runtime-security/RemoveDistrustedCa.java') `
        (Join-Path $Destination 'lib/security/cacerts')
    if ($LASTEXITCODE -ne 0) { throw "Runtime certificate restrictions failed (exit $LASTEXITCODE)." }
    & (Join-Path $PSScriptRoot 'runtime-security/test-runtime-trust.ps1') -RuntimeHome $Destination
}
