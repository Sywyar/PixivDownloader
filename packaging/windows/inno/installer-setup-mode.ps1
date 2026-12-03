param([Parameter(Mandatory = $true)][string]$InstallDir)

$ErrorActionPreference = 'Stop'

# The elevated installer never follows links or opens a network path named by an old config.
function Test-SetupFile([string]$Path) {
    $cursor = [IO.Path]::GetFullPath($Path)
    if ($cursor.StartsWith('\\')) { throw 'Network path' }
    $parts = New-Object 'System.Collections.Generic.Stack[string]'
    while ($cursor) {
        $parts.Push($cursor)
        $cursor = [IO.Path]::GetDirectoryName($cursor)
    }
    foreach ($part in $parts) {
        try { $attributes = [IO.File]::GetAttributes($part) }
        catch [IO.FileNotFoundException] { return $false }
        catch [IO.DirectoryNotFoundException] { return $false }
        if ($attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Linked path' }
    }
    if ($attributes -band [IO.FileAttributes]::Directory) { throw 'Expected a file' }
    return $true
}

function Get-LegacyDownloadRoot {
    foreach ($name in 'config\config.yaml', 'config.yaml') {
        $config = [IO.Path]::Combine($InstallDir, $name)
        if (-not (Test-SetupFile $config)) { continue }
        foreach ($line in ((Read-PluginMetadataFile $config) -split '\r?\n')) {
            if ($line -cnotmatch '^\s*(?:download\.root-folder|"download\.root-folder"|''download\.root-folder'')\s*:\s*(.*)$') { continue }
            $value = $Matches[1].Trim()
            if ($value.StartsWith("'")) {
                if ($value -notmatch '^''((?:[^'']|'''')*)''\s*(?:#.*)?$') { throw 'Invalid quoted path' }
                $value = $Matches[1].Replace("''", "'")
            } elseif ($value.StartsWith('"')) {
                if ($value -notmatch '^("(?:[^"\\]|\\.)*")\s*(?:#.*)?$') { throw 'Invalid quoted path' }
                $value = (ConvertFrom-Json -InputObject ('{"path":' + $Matches[1] + '}')).path
            } else {
                $value = ($value -replace '(?:^|\s+)#.*$', '').Trim()
            }
            if ([string]::IsNullOrWhiteSpace($value)) { return 'pixiv-download' }
            $value = $value.Replace('/', '\')
            if ($value -match '^[A-Za-z]:(?!\\)') { throw 'Drive-relative path' }
            # RuntimeFiles uses the fixed directory before the first template variable.
            $variable = $value.IndexOf('{')
            if ($variable -ge 0) { $value = $value.Substring(0, $value.LastIndexOf('\', $variable) + 1) }
            if ($value.StartsWith('\') -and -not $value.StartsWith('\\')) {
                return [IO.Path]::Combine([IO.Path]::GetPathRoot($InstallDir), $value.TrimStart('\'))
            }
            return $value
        }
        break
    }
    return 'pixiv-download'
}

try {
    . (Join-Path $PSScriptRoot 'plugin-package-metadata.ps1')
    $setup = [IO.Path]::Combine($InstallDir, 'state\setup_config.json')
    if (-not (Test-SetupFile $setup)) {
        $downloadRoot = [IO.Path]::Combine($InstallDir, (Get-LegacyDownloadRoot))
        $setup = [IO.Path]::Combine($downloadRoot, 'setup_config.json')
        if (-not (Test-SetupFile $setup)) {
            $setup = [IO.Path]::Combine($InstallDir, 'setup_config.json')
            if (-not (Test-SetupFile $setup)) { exit 0 }
        }
    }
    $json = Read-PluginMetadataFile $setup
    if (-not $json.TrimStart().StartsWith('{')) { exit 20 }
    $config = ConvertFrom-Json -InputObject $json
    foreach ($property in $config.PSObject.Properties) {
        if ($property.Name -ceq 'mode' -and $property.Value -is [string] -and $property.Value -ceq 'multi') { exit 10 }
    }
    exit 0
} catch {
    # Parser errors can contain session data. Return only the detection result.
    exit 20
}
