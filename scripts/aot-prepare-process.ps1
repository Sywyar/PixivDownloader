# Bind only this Prepare process and its future children to the launcher lifetime.
Add-Type -TypeDefinition @'
using System;
using System.ComponentModel;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Threading;

public static class AotPrepareProcess
{
    [StructLayout(LayoutKind.Sequential)]
    private struct BasicLimits
    {
        public long ProcessTime, JobTime;
        public uint Flags;
        public UIntPtr MinimumWorkingSet, MaximumWorkingSet;
        public uint ActiveProcesses;
        public UIntPtr Affinity;
        public uint Priority, Scheduling;
    }
    [StructLayout(LayoutKind.Sequential)]
    private struct IoCounters
    {
        public ulong ReadOperations, WriteOperations, OtherOperations, ReadBytes, WriteBytes, OtherBytes;
    }
    [StructLayout(LayoutKind.Sequential)]
    private struct ExtendedLimits
    {
        public BasicLimits Basic;
        public IoCounters Io;
        public UIntPtr ProcessMemory, JobMemory, PeakProcessMemory, PeakJobMemory;
    }
    [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern IntPtr CreateJobObject(IntPtr attributes, string name);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool SetInformationJobObject(IntPtr job, int infoClass, ref ExtendedLimits info, uint size);
    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern bool AssignProcessToJobObject(IntPtr job, IntPtr process);
    [DllImport("kernel32.dll")]
    private static extern bool CloseHandle(IntPtr handle);

    [StructLayout(LayoutKind.Sequential)]
    private struct ProcessBasicInformation
    {
        public int ExitStatus;
        public IntPtr Peb, AffinityMask;
        public int BasePriority;
        public IntPtr ProcessId, ParentProcessId;
    }

    // Query only this process. Refuse an unexpected native layout before binding the job.
    [DllImport("ntdll.dll", ExactSpelling = true)]
    private static extern int NtQueryInformationProcess(IntPtr process, int informationClass,
        out ProcessBasicInformation info, int size, out int returned);

    public static int LauncherId()
    {
        using (var self = Process.GetCurrentProcess())
        {
            int size = Marshal.SizeOf(typeof(ProcessBasicInformation)), returned;
            ProcessBasicInformation info;
            int status = NtQueryInformationProcess(self.Handle, 0, out info, size, out returned);
            long parent = info.ParentProcessId.ToInt64();
            if (status != 0 || returned != size || info.ProcessId.ToInt64() != self.Id
                || parent <= 0 || parent > int.MaxValue || parent == self.Id)
                throw new InvalidOperationException("AOT Prepare could not identify the launcher. NTSTATUS: "
                    + status.ToString("X8") + ", size: " + returned + ", expected: " + size + ".");
            return (int)parent;
        }
    }

    public static void Start(int launcherId)
    {
        var launcher = Process.GetProcessById(launcherId);
        try
        {
            using (var self = Process.GetCurrentProcess())
            {
                // Capture the handle before waiting so PID reuse cannot change the owner.
                var launcherHandle = launcher.Handle;
                if (launcher.StartTime > self.StartTime || launcher.HasExited)
                    throw new InvalidOperationException("AOT Prepare launcher has already exited.");
                var job = CreateJobObject(IntPtr.Zero, null);
                if (job == IntPtr.Zero) throw new Win32Exception(Marshal.GetLastWin32Error());
                var limits = new ExtendedLimits();
                limits.Basic.Flags = 0x2000; // JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
                if (!SetInformationJobObject(job, 9, ref limits, (uint)Marshal.SizeOf(limits)) ||
                    !AssignProcessToJobObject(job, self.Handle))
                {
                    int error = Marshal.GetLastWin32Error();
                    CloseHandle(job);
                    throw new Win32Exception(error);
                }
                // The OS closes this non-inheritable handle on exit, including forced termination.
            }
            var watcher = new Thread(() => {
                using (launcher) launcher.WaitForExit();
                try { Console.Error.WriteLine("AOT Prepare cancelled: launcher exited; stopping owned build processes."); }
                finally { Environment.Exit(130); }
            });
            watcher.IsBackground = true;
            watcher.Start();
        }
        catch
        {
            launcher.Dispose();
            throw;
        }
    }
}
'@
$launcherId = [AotPrepareProcess]::LauncherId()
[AotPrepareProcess]::Start($launcherId)
