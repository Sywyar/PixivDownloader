param([Parameter(Mandatory = $true)][string]$CompilerPath)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot '../../installer-test-process.ps1')
$repo = [IO.Path]::GetFullPath((Join-Path $PSScriptRoot '../../..'))
$fixture = New-InstallerTestFixture
$passed = $false
try {
$source = Join-Path $fixture 'source'
$image = Join-Path $fixture 'image'
$encoding = New-Object Text.UTF8Encoding($true)
[IO.Directory]::CreateDirectory($source) | Out-Null
[IO.Directory]::CreateDirectory($image) | Out-Null
[IO.File]::WriteAllText((Join-Path $image 'fixture.txt'), 'compile input', $encoding)
Copy-Item -Path (Join-Path $repo 'packaging/windows/inno/*') -Destination $source -Recurse
. (Join-Path $repo 'scripts/plugin-distribution-common.ps1')
$sdk = Get-PixivDownloadSdkVersion -ProjectRoot $repo

function Read-Inno([string]$Name) {
    return [IO.File]::ReadAllText((Join-Path $source $Name), [Text.Encoding]::UTF8).Replace("`r`n", "`n")
}
function Write-Inno([string]$Name, [string]$Contents) {
    [IO.File]::WriteAllText((Join-Path $source $Name), $Contents, $encoding)
}
function Replace-Required([string]$Contents, [string]$From, [string]$To) {
    if (-not $Contents.Contains($From)) { throw "Missing installer fixture anchor: $From" }
    return $Contents.Replace($From, $To)
}

$main = Read-Inno 'PixivDownload.iss'
$main = Replace-Required $main '#define AppExeName "PixivDownload.exe"' ('#define AppExeName "ModeFixture-' + [Guid]::NewGuid().ToString('N') + '.exe"')
$main = Replace-Required $main '4D4F3566-C6C0-4D24-9242-86059B2A84A5' ([Guid]::NewGuid().ToString())
$main = $main.Replace('..\..\..\scripts\', "$repo\scripts\").Replace('..\..\..\pixivdownload-app\', "$repo\pixivdownload-app\")
$main = Replace-Required $main 'PrivilegesRequired=admin' "PrivilegesRequired=lowest`nDirExistsWarning=no`nUninstallable=no`nCreateUninstallRegKey=no"
$main = [regex]::Replace($main, '(?ms)^\[(?:Registry|Icons|Run|InstallDelete|UninstallDelete)\]\n.*?(?=^\[|\z)', '')
$main = [regex]::Replace($main, '(?m)^Source: (?![^\n]*\bFlags: dontcopy\b)[^\n]*\n', '')
$main = Replace-Required $main '[Code]' "[Code]`nprocedure InspectModeDialog; forward;"
$main += "`n#include `"mode-test.iss.inc`"`n"
Write-Inno 'PixivDownload.iss' $main
Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'installer-setup-mode-test.iss.inc') -Destination (Join-Path $source 'mode-test.iss.inc')
$maintenance = Read-Inno 'PixivDownload-maintenance.iss.inc'
foreach ($fn in @('QueryMachineStringValue', 'FindLegacyMsiProductCode')) {
    $maintenance = [regex]::Replace($maintenance, "(?s)(function $fn\(.*?\): Boolean;).*?\nend;", '$1' + "`nbegin Result := False; end;")
}
Write-Inno 'PixivDownload-maintenance.iss.inc' $maintenance
$lifecycle = Read-Inno 'PixivDownload-lifecycle.iss.inc'
$lifecycle = Replace-Required $lifecycle 'function PrepareToInstall(' 'function PrepareModeTestProduction('
$lifecycle = Replace-Required $lifecycle '  InitializePluginPreview;' "  InitializePluginPreview;`n  WizardForm.Position := poDesigned; WizardForm.Left := -10000;"
$lifecycle = Replace-Required $lifecycle '  if PreviewBusy then begin Cancel := False; Confirm := False; exit; end;' '  Cancel := True; Confirm := False; exit;'
Write-Inno 'PixivDownload-lifecycle.iss.inc' $lifecycle
$preview = Read-Inno 'PixivDownload-preview.iss.inc'
$preview = [regex]::Replace($preview, '(?s)function ValidatePluginPreview: String;.*?\nend;', "function ValidatePluginPreview: String;`nbegin Result := 'MODE_NEXT_STAGE'; end;")
Write-Inno 'PixivDownload-preview.iss.inc' $preview
$table = Read-Inno 'PixivDownload-preview-table.iss.inc'
$timer = '  if (Msg = $0113) and (WParam = 1) then'
$table = Replace-Required $table $timer ('  if (Msg = $0113) and (WParam = 2) then begin InspectModeDialog; exit; end;' + "`n" + $timer)
Write-Inno 'PixivDownload-preview-table.iss.inc' $table

& $CompilerPath '/Q' "/DAppImageDir=$image" "/DOutputDir=$fixture" "/DSignatureToolJar=$(Join-Path $image 'fixture.txt')" "/DSdkVersion=$sdk" (Join-Path $source 'PixivDownload.iss')
if ($LASTEXITCODE -ne 0) { throw 'Setup mode fixture compilation failed.' }
$program = Join-Path $fixture 'PixivDownload-0.0.1-local-win-x64-setup.exe'
$messages = @{}
foreach ($file in (Get-ChildItem -LiteralPath $source -File -Filter '*.iss*')) {
    foreach ($line in [IO.File]::ReadAllLines($file.FullName, [Text.Encoding]::UTF8)) {
        if ($line -match '^(\w+\.(?:LegacyMultiWarning|SetupModeUnknown|SetupModeNotAccepted))=(.+)$') {
            $messages[$Matches[1]] = $Matches[2].Replace('%n', "`n")
        }
    }
}

function Set-InstallFile([string]$Path, [string]$Contents) {
    [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($Path)) | Out-Null
    [IO.File]::WriteAllText($Path, $Contents, [Text.UTF8Encoding]::new($false))
}
function Get-InstallFiles([string]$InstallDir) {
    if (Test-Path -LiteralPath $InstallDir) {
        foreach ($file in Get-ChildItem -LiteralPath $InstallDir -Recurse -File) {
            $file.FullName + '=' + (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash
        }
    }
}
function Test-SetupMode([string]$Language, [string]$Layout, [string]$Prompt, [string]$Action,
        [bool]$Silent = $false, [string]$Accept = '') {
    $name = "$Language-$Layout-$Action-$Silent-$Accept"
    $installDir = Join-Path $fixture ("selected [$name] " + [char]0x4e2d)
    $rootFile = Join-Path $installDir 'setup_config.json'
    $stateFile = Join-Path $installDir 'state/setup_config.json'
    $downloadFile = Join-Path $installDir 'old downloads/setup_config.json'
    $multi = '{"mode":"multi"}'
    $solo = '{"mode":"solo"}'
    switch ($Layout) {
        'fresh' {}
        'solo' { Set-InstallFile $stateFile $solo }
        'nested' { Set-InstallFile $stateFile '{"setup":{"mode":"multi"},"mode":"solo"}' }
        'case-key' { Set-InstallFile $stateFile '{"Mode":"multi"}' }
        'case-value' { Set-InstallFile $stateFile '{"mode":"Multi"}' }
        'state' { Set-InstallFile $stateFile $multi; Set-InstallFile $rootFile $solo }
        'root' { Set-InstallFile $rootFile $multi }
        'configured' {
            Set-InstallFile (Join-Path $installDir 'config/config.yaml') 'download.root-folder: "old downloads/{artwork_id}"'
            Set-InstallFile $downloadFile $multi
            Set-InstallFile $rootFile $solo
        }
        'legacy-config' {
            Set-InstallFile (Join-Path $installDir 'config.yaml') "download.root-folder: 'old downloads/{artwork_id}'"
            Set-InstallFile $downloadFile $multi
        }
        'config-first' {
            Set-InstallFile (Join-Path $installDir 'config/config.yaml') 'download.root-folder: current'
            Set-InstallFile (Join-Path $installDir 'config.yaml') 'download.root-folder: old downloads'
            Set-InstallFile (Join-Path $installDir 'current/setup_config.json') $solo
            Set-InstallFile $downloadFile $multi
        }
        'default' { Set-InstallFile (Join-Path $installDir 'pixiv-download/setup_config.json') $multi }
        'state-first' { Set-InstallFile $stateFile $solo; Set-InstallFile $rootFile $multi }
        'broken' { Set-InstallFile $stateFile '{invalid json'; Set-InstallFile $rootFile $solo }
        default { throw "Unknown test layout $Layout" }
    }

    $before = @(Get-InstallFiles $installDir)
    $log = Join-Path $fixture "$name.log"
    $argsList = @("/LANG=$Language", '/NORESTART', "/DIR=`"$installDir`"", "/LOG=`"$log`"", "/ACTION=$Action")
    if ($Silent) { $argsList += '/VERYSILENT', '/SUPPRESSMSGBOXES' }
    if ($Accept) { $argsList += "/ACCEPTSOLO=$Accept" }
    $isolation = Start-InstallerTestProcess -FilePath $program -ArgumentList $argsList
    $process = $isolation.Child
    try {
        if (-not $process.WaitForExit(45000)) { throw "Setup mode timed out: $log" }
        $text = [IO.File]::ReadAllText($log, [Text.Encoding]::UTF8).Replace("`r`n", "`n")
        $text = $text -replace '(?m)^ +', '' # Inno indents multiline log messages.
        if ($process.ExitCode -eq 0 -or $text -match 'Starting the installation process' -or
            -not $text.Contains("MODE_PREPARE:$installDir") -or -not $text.Contains("MODE_LANGUAGE:$Language")) {
            throw "Setup mode fixture did not stop at the selected target: $log"
        }
        if (-not $Silent -and ($text.IndexOf('MODE_CLICK_INSTALL') -lt 0 -or $text.IndexOf('MODE_CLICK_INSTALL') -gt $text.IndexOf('MODE_PREPARE:'))) {
            throw "Install button did not precede the mode check: $log"
        }
        if ($Prompt -and -not $Silent) {
            $expected = $messages["$Language.$Prompt"]
            if (-not $expected -or -not $text.Contains("MODE_PROMPT:$expected") -or -not $text.Contains('MODE_DEFAULT:7')) {
                throw "Wrong localized prompt or default button: $log"
            }
        } elseif ($text.Contains('MODE_PROMPT:') -or $text.Contains('Message box (Yes/No):')) { throw "Unexpected mode prompt: $log" }
        $allowed = -not $Prompt -or ($Silent -and $Accept -ceq '1') -or (-not $Silent -and $Action -eq 'yes')
        if ($allowed -ne $text.Contains('MODE_RESULT:MODE_NEXT_STAGE')) { throw "Wrong decision for $name ($log)" }
        if (-not $allowed) {
            $required = $messages["$Language.SetupModeNotAccepted"]
            if (-not $required -or -not $text.Contains("MODE_RESULT:$required")) { throw "Missing localized refusal: $log" }
        }
        if (Compare-Object $before @(Get-InstallFiles $installDir)) { throw "Selected installation files changed: $log" }
        Write-Host "PASS: legacy setup mode $name"
    } finally {
        $isolation.Dispose()
    }
}

foreach ($locale in @('en', 'zhcn', 'zhhant', 'ja', 'ko')) {
    Test-SetupMode $locale 'state' 'LegacyMultiWarning' 'no'
    Test-SetupMode $locale 'broken' 'SetupModeUnknown' 'yes'
}
Test-SetupMode en 'fresh' '' 'no'
Test-SetupMode en 'solo' '' 'no'
Test-SetupMode en 'nested' '' 'no'
Test-SetupMode en 'case-key' '' 'no'
Test-SetupMode en 'case-value' '' 'no'
Test-SetupMode en 'config-first' '' 'no'
Test-SetupMode en 'legacy-config' 'LegacyMultiWarning' 'yes'
Test-SetupMode en 'state-first' '' 'no'
Test-SetupMode en 'configured' 'LegacyMultiWarning' 'yes'
Test-SetupMode en 'root' 'LegacyMultiWarning' 'yes'
Test-SetupMode en 'default' 'LegacyMultiWarning' 'no'
Test-SetupMode en 'fresh' '' 'no' $true
Test-SetupMode en 'broken' 'SetupModeUnknown' 'no'
Test-SetupMode en 'state' 'LegacyMultiWarning' 'no' $false '1'
Test-SetupMode en 'state' 'LegacyMultiWarning' 'no' $true
Test-SetupMode en 'state' 'LegacyMultiWarning' 'no' $true '0'
Test-SetupMode en 'state' 'LegacyMultiWarning' 'no' $true '1'
Test-SetupMode en 'broken' 'SetupModeUnknown' 'no' $true
Test-SetupMode en 'broken' 'SetupModeUnknown' 'no' $true '1'
    $passed = $true
} finally {
    Remove-InstallerTestFixture $fixture $passed
}
