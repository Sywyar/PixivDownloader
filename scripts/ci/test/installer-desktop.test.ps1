param([string]$ProbeFile, [switch]$Nested)
$ErrorActionPreference = 'Stop'
if ($ProbeFile) {
    Add-Type -TypeDefinition @'
using System;
using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;

public static class InstallerDesktopProbe
{
    [DllImport("kernel32.dll")] private static extern uint GetCurrentThreadId();
    [DllImport("user32.dll")] private static extern IntPtr GetThreadDesktop(uint thread);
    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool GetUserObjectInformation(IntPtr handle, int field, StringBuilder name, int size, out int required);

    public static string Current()
    {
        var name = new StringBuilder(256);
        int required;
        if (!GetUserObjectInformation(GetThreadDesktop(GetCurrentThreadId()), 2, name, name.Capacity * 2, out required))
            throw new Win32Exception();
        return name.ToString();
    }
}
'@
    [IO.File]::AppendAllText($ProbeFile, [InstallerDesktopProbe]::Current() + [Environment]::NewLine)
    if (-not $Nested) {
        & "$PSHOME\powershell.exe" -NoProfile -NonInteractive -File $PSCommandPath -ProbeFile $ProbeFile -Nested
        if ($LASTEXITCODE -ne 0) { throw 'Installer child desktop probe failed.' }
    }
    return
}

. (Join-Path $PSScriptRoot '../../installer-test-process.ps1')
$probe = [IO.Path]::GetTempFileName()
try {
    $arguments = @('-NoProfile', '-NonInteractive', '-File', ('"' + $PSCommandPath + '"'), '-ProbeFile', ('"' + $probe + '"'))
    $test = Start-InstallerTestProcess -FilePath "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe" -ArgumentList $arguments
    try {
        if (-not $test.Child.WaitForExit(30000) -or $test.Child.ExitCode -ne 0) { throw 'Installer desktop probe failed.' }
        $names = [IO.File]::ReadAllLines($probe)
        if ($names.Count -ne 2 -or $names[0] -cne $test.DesktopName -or $names[1] -cne $test.DesktopName) {
            throw "Expected the installer and child on the private desktop. Observed $names"
        }
        Write-Host 'Installer process and child inherited the private desktop.'
    } finally { $test.Dispose() }
} finally { [IO.File]::Delete($probe) }
