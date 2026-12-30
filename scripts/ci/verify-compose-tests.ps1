$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
$windows = $env:OS -eq 'Windows_NT'
$wrapper = if ($windows) { './gradlew.bat' } else { './gradlew' }
$python = if ($windows) { 'python' } else { 'python3' }
Push-Location (Join-Path $PSScriptRoot '../../pixivdownload-plugin-gui-compose')
try {
    $reports = 'build/test-results/test'
    if (Test-Path -LiteralPath $reports) {
        Get-ChildItem -LiteralPath $reports -Filter 'TEST-*.xml' -File | Remove-Item
    }
    & $wrapper --daemon mavenTest
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    & $python (Join-Path $PSScriptRoot 'surefire_reports.py') --gradle .
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
} finally {
    Pop-Location
}
