# Inno can explicitly show its wizard even after SW_HIDE. Keep the entire test on a
# private, non-input desktop so the native controls can still paint and take focus.
function Start-InstallerTestProcess {
    param([Parameter(Mandatory)][string]$FilePath, [string[]]$ArgumentList)
    if (-not ('InstallerTestProcess' -as [type])) {
        Add-Type -TypeDefinition @'
using System;
using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;

public sealed class InstallerTestProcess : IDisposable
{
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct StartupInfo {
        public int Size;
        public string Reserved, Desktop, Title;
        public int X, Y, Width, Height, Columns, Rows, Fill, Flags;
        public short ShowWindow, ReservedSize;
        public IntPtr ReservedBytes, Input, Output, Error, Attributes;
    }
    [StructLayout(LayoutKind.Sequential)]
    private struct ProcessInfo {
        public IntPtr Process, Thread;
        public int Id, ThreadId;
    }
    [StructLayout(LayoutKind.Sequential)]
    private struct BasicLimits {
        public long ProcessTime, JobTime;
        public uint Flags;
        public UIntPtr MinWorkingSet, MaxWorkingSet;
        public uint ActiveProcesses;
        public UIntPtr Affinity;
        public uint Priority, Scheduling;
    }
    [StructLayout(LayoutKind.Sequential)]
    private struct ExtendedLimits {
        public BasicLimits Basic;
        public ulong ReadOps, WriteOps, OtherOps, ReadBytes, WriteBytes, OtherBytes;
        public UIntPtr ProcessMemory, JobMemory, PeakProcessMemory, PeakJobMemory;
    }

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateDesktop(string name, IntPtr device, IntPtr mode, int flags, uint access, IntPtr attributes);
    [DllImport("user32.dll")] private static extern bool CloseDesktop(IntPtr desktop);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern bool CreateProcess(string app, StringBuilder command, IntPtr processAttributes, IntPtr threadAttributes,
        bool inheritHandles, int flags, IntPtr environment, string directory, ref StartupInfo startup, out ProcessInfo info);
    [DllImport("kernel32.dll")] private static extern int GetPackageFamilyName(IntPtr process, ref uint size, IntPtr name);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool InitializeProcThreadAttributeList(IntPtr list, int count, int flags, ref IntPtr size);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool UpdateProcThreadAttribute(IntPtr list, int flags, IntPtr key, IntPtr value, IntPtr size,
        IntPtr previous, IntPtr result);
    [DllImport("kernel32.dll")] private static extern void DeleteProcThreadAttributeList(IntPtr list);
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateJobObject(IntPtr attributes, string name);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetInformationJobObject(IntPtr job, int kind, ref ExtendedLimits limits, int size);
    [DllImport("kernel32.dll", SetLastError = true)] private static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
    [DllImport("kernel32.dll", SetLastError = true)] private static extern uint ResumeThread(IntPtr thread);
    [DllImport("kernel32.dll")] private static extern bool TerminateProcess(IntPtr process, uint code);
    [DllImport("kernel32.dll")] private static extern bool CloseHandle(IntPtr handle);

    private IntPtr job;
    public IntPtr Desktop { get; private set; }
    public string DesktopName { get; private set; }
    public Process Child { get; private set; }

    private ProcessInfo CreateSuspended(string path, string arguments, string directory, IntPtr attributes)
    {
        const int Suspended = 4, NoWindow = 0x08000000, Extended = 0x00080000;
        bool extended = attributes != IntPtr.Zero;
        var startup = new StartupInfo {
            Size = extended ? Marshal.SizeOf(typeof(StartupInfo)) : Marshal.OffsetOf(typeof(StartupInfo), "Attributes").ToInt32(),
            Desktop = DesktopName, Flags = 1, ShowWindow = 0, Attributes = attributes
        };
        var command = new StringBuilder("\"" + path + "\" " + arguments);
        ProcessInfo info;
        if (!CreateProcess(path, command, IntPtr.Zero, IntPtr.Zero, false, Suspended | NoWindow | (extended ? Extended : 0),
                IntPtr.Zero, directory, ref startup, out info)) throw new Win32Exception();
        return info;
    }

    private ProcessInfo CreatePackagedLauncher(string path, string arguments, string directory)
    {
        // Only the packaged launcher needs this. Applying it to Inno from a packaged shell would change Inno's identity.
        const int DesktopAppPolicy = 0x20012, DisableBreakaway = 2;
        IntPtr size = IntPtr.Zero;
        InitializeProcThreadAttributeList(IntPtr.Zero, 1, 0, ref size);
        if (size == IntPtr.Zero) throw new Win32Exception();
        var buffer = Marshal.AllocHGlobal(checked(size.ToInt32() + sizeof(int)));
        try {
            if (!InitializeProcThreadAttributeList(buffer, 1, 0, ref size)) throw new Win32Exception();
            try {
                var value = IntPtr.Add(buffer, size.ToInt32());
                Marshal.WriteInt32(value, DisableBreakaway);
                if (!UpdateProcThreadAttribute(buffer, 0, new IntPtr(DesktopAppPolicy), value, new IntPtr(sizeof(int)),
                        IntPtr.Zero, IntPtr.Zero)) throw new Win32Exception();
                return CreateSuspended(path, arguments, directory, buffer);
            } finally { DeleteProcThreadAttributeList(buffer); }
        } finally { Marshal.FreeHGlobal(buffer); }
    }

    public InstallerTestProcess(string path, string arguments, string directory)
    {
        DesktopName = "PixivInstallerTest-" + Guid.NewGuid().ToString("N");
        Desktop = CreateDesktop(DesktopName, IntPtr.Zero, IntPtr.Zero, 0, 0x10000000, IntPtr.Zero);
        if (Desktop == IntPtr.Zero) throw new Win32Exception();
        try {
            job = CreateJobObject(IntPtr.Zero, null);
            if (job == IntPtr.Zero) throw new Win32Exception();
            var limits = new ExtendedLimits();
            limits.Basic.Flags = 0x2000; // JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
            if (!SetInformationJobObject(job, 9, ref limits, Marshal.SizeOf(limits))) throw new Win32Exception();

            var info = CreateSuspended(path, arguments, directory, IntPtr.Zero);
            try {
                const int NoPackage = 15700, InsufficientBuffer = 122;
                uint length = 0;
                int status = GetPackageFamilyName(info.Process, ref length, IntPtr.Zero);
                if (status == InsufficientBuffer) {
                    // No user code has run. Recreate with inheritance enabled for the entire packaged process tree.
                    if (!TerminateProcess(info.Process, 1)) throw new Win32Exception();
                    var packaged = CreatePackagedLauncher(path, arguments, directory);
                    CloseHandle(info.Thread);
                    CloseHandle(info.Process);
                    info = packaged;
                } else if (status != NoPackage) throw new Win32Exception(status);
                if (!AssignProcessToJobObject(job, info.Process)) throw new Win32Exception();
                Child = Process.GetProcessById(info.Id);
                var handle = Child.Handle; // Pin the process before it can exit.
                if (ResumeThread(info.Thread) == uint.MaxValue) throw new Win32Exception();
            } catch {
                TerminateProcess(info.Process, 1);
                throw;
            } finally {
                CloseHandle(info.Thread);
                CloseHandle(info.Process);
            }
        } catch {
            Dispose();
            throw;
        }
    }

    public void Dispose()
    {
        if (job != IntPtr.Zero) { CloseHandle(job); job = IntPtr.Zero; }
        if (Child != null) { Child.Dispose(); Child = null; }
        if (Desktop != IntPtr.Zero) { CloseDesktop(Desktop); Desktop = IntPtr.Zero; }
    }
}
'@
    }
    $path = (Get-Item -LiteralPath $FilePath -ErrorAction Stop).FullName
    return [InstallerTestProcess]::new($path, ($ArgumentList -join ' '), $PWD.ProviderPath)
}

function New-InstallerTestFixture {
    $directory = Join-Path ([IO.Path]::GetTempPath()) ('pixiv-installer-' + [Guid]::NewGuid().ToString('N'))
    return (New-Item -ItemType Directory -Path $directory -ErrorAction Stop).FullName
}

function Remove-InstallerTestFixture([string]$Directory, [bool]$Passed) {
    $full = [IO.Path]::GetFullPath($Directory)
    $base = [IO.Path]::GetFullPath([IO.Path]::GetTempPath()).TrimEnd('\')
    if ([IO.Path]::GetDirectoryName($full) -ne $base -or
        [IO.Path]::GetFileName($full) -notmatch '^pixiv-installer-[a-f0-9]{32}$') { throw 'Unsafe installer test directory.' }
    function Assert-PlainEntry([IO.FileSystemInfo]$Entry) {
        if ($Entry.Attributes -band [IO.FileAttributes]::ReparsePoint) { throw 'Unexpected installer fixture link.' }
        if ($Entry -is [IO.DirectoryInfo]) {
            foreach ($item in $Entry.EnumerateFileSystemInfos()) { Assert-PlainEntry $item }
        }
    }
    Assert-PlainEntry ([IO.DirectoryInfo]$full)
    if (-not $Passed -and (Get-ChildItem -LiteralPath $full -File -Filter '*.log')) {
        foreach ($item in (Get-ChildItem -LiteralPath $full -Force)) {
            if ($item.PSIsContainer -or $item.Extension -ne '.log') {
                Remove-Item -LiteralPath $item.FullName -Recurse -Force -ErrorAction Stop
            }
        }
        Write-Host "Installer failure logs: $full"
    } else {
        Remove-Item -LiteralPath $full -Recurse -Force -ErrorAction Stop
    }
}
