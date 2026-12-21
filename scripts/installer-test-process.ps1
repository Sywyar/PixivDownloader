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
        public IntPtr ReservedBytes, Input, Output, Error;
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

            var startup = new StartupInfo { Size = Marshal.SizeOf(typeof(StartupInfo)), Desktop = DesktopName,
                Flags = 1, ShowWindow = 0 }; // STARTF_USESHOWWINDOW, SW_HIDE
            var command = new StringBuilder("\"" + path + "\" " + arguments);
            ProcessInfo info;
            const int CreateSuspended = 4, CreateNoWindow = 0x08000000;
            if (!CreateProcess(path, command, IntPtr.Zero, IntPtr.Zero, false, CreateSuspended | CreateNoWindow,
                    IntPtr.Zero, directory, ref startup, out info)) throw new Win32Exception();
            try {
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
