# GPU Monitor - shared Windows collector
# Streams one JSON snapshot per line to stdout every -IntervalMs milliseconds.
# Adapter identity via DXGI (exact LUID mapping), stats via GPU performance
# counters (all adapters incl. integrated), NVIDIA extras via NVML (nvidia-smi
# only when nvml.dll cannot be loaded).
param(
    [int]$IntervalMs = 2000,
    [switch]$Once,
    [switch]$DebugDump,
    # PID of the IDE. When it disappears, so do we. Without this the
    # collector outlives a crashed IDE and keeps sampling counters forever.
    [int]$ParentPid = 0,
    # Per-process GPU counters are only needed by the dashboard, and they are
    # the expensive part of the sample: '\GPU Engine(*)' and
    # '\GPU Process Memory(*)' expand to one instance per PID per engine type,
    # which on a busy machine is well over a thousand instances.
    [switch]$Processes,
    # Never sample more than this share of one core. A full sample can take
    # tens of seconds on a machine with many GPU clients; without a cap the
    # loop simply runs flat out.
    [int]$MaxDutyPct = 15,
    # Absolute floor between samples, whatever the arithmetic says.
    [int]$MinSleepMs = 500
)

$ErrorActionPreference = 'SilentlyContinue'
# A monitor must never compete with the IDE it is reporting on, least of all
# during startup, when opening the counter query costs several CPU-seconds.
try { [System.Diagnostics.Process]::GetCurrentProcess().PriorityClass = 'BelowNormal' } catch {}
try { [Console]::OutputEncoding = [System.Text.Encoding]::UTF8 } catch {}

$EngRe  = 'luid_(0x[0-9A-Fa-f]+_0x[0-9A-Fa-f]+)_phys_(\d+)_.*engtype_(.+)$'
$PidRe  = '^pid_(\d+)_'
$LuidRe = 'luid_(0x[0-9A-Fa-f]+_0x[0-9A-Fa-f]+)_phys_(\d+)'

function Get-NumOrNull([string]$v) {
    if ($null -ne $v -and $v.Trim() -match '^[0-9]+(\.[0-9]+)?$') { return [double]$v.Trim() }
    return $null
}

# Raw LUID strings repeat across every sample, so normalise each one once.
$script:CanonLuidCache = @{}

function Get-CanonLuid([string]$raw) {
    $hit = $script:CanonLuidCache[$raw]
    if ($null -ne $hit) { return $hit }
    $canon = ConvertTo-CanonLuid $raw
    $script:CanonLuidCache[$raw] = $canon
    return $canon
}

function ConvertTo-CanonLuid([string]$raw) {
    # Normalize any '0xHIGH_0xLOW' (any padding/case) to unpadded 'high_low'
    $parts = $raw.ToLower() -split '_'
    if ($parts.Count -ne 2) { return $raw.ToLower() }
    try {
        $h = [Convert]::ToUInt64($parts[0], 16)
        $l = [Convert]::ToUInt64($parts[1], 16)
        return ('{0:x}_{1:x}' -f $h, $l)
    } catch { return $raw.ToLower() }
}

# ---- DXGI adapter enumeration: name + LUID + VRAM, exactly as counters see them ----
$DxgiSrc = @'
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Text;

// Every library called through DllImport below (dxgi, gdi32, psapi, nvml) is
// loaded from System32 only. nvml.dll is not in System32 on every driver; a
// bare-name load then searched the current directory and PATH.
[assembly: DefaultDllImportSearchPaths(DllImportSearchPath.System32)]

// Ends this process when the IDE goes away, also while the main thread is
// stuck in a driver call during start-up, when no sample loop runs to notice:
// one thread waits on the parent process, another reads stdin to its end.
public static class ParentWatch {
    public static void Start(int parentPid, bool watchStdin) {
        if (parentPid > 0) {
            System.Diagnostics.Process parent = null;
            try { parent = System.Diagnostics.Process.GetProcessById(parentPid); }
            catch (ArgumentException) { End(); }   // already gone
            catch (Exception) { }
            if (parent != null) Run(() => { parent.WaitForExit(); End(); });
        }
        if (watchStdin) {
            Run(() => {
                var input = Console.OpenStandardInput();
                var buf = new byte[256];
                while (input.Read(buf, 0, buf.Length) > 0) { }
                End();
            });
        }
    }

    static void Run(System.Threading.ThreadStart body) {
        var t = new System.Threading.Thread(() => { try { body(); } catch (Exception) { } });
        t.IsBackground = true;
        t.Start();
    }

    // TerminateProcess, not a normal exit: a main thread stuck while loading a
    // driver library holds the loader lock, which a normal exit waits for.
    static void End() {
        try { System.Diagnostics.Process.GetCurrentProcess().Kill(); } catch (Exception) { Environment.Exit(0); }
    }
}

[StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
public struct DXGI_ADAPTER_DESC1 {
    [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string Description;
    public uint VendorId; public uint DeviceId; public uint SubSysId; public uint Revision;
    public IntPtr DedicatedVideoMemory; public IntPtr DedicatedSystemMemory; public IntPtr SharedSystemMemory;
    public long AdapterLuid; public uint Flags;
}

[ComImport, Guid("29038f61-3839-4626-91fd-086879011a05"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
public interface IDXGIAdapter1 {
    void _SetPrivateData(); void _SetPrivateDataInterface(); void _GetPrivateData(); void _GetParent();
    void _EnumOutputs(); void _GetDesc(); void _CheckInterfaceSupport();
    [PreserveSig]
    int GetDesc1(out DXGI_ADAPTER_DESC1 pDesc);
}

[ComImport, Guid("770aae78-f26f-4dba-a829-253c83d1b387"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
public interface IDXGIFactory1 {
    void _SetPrivateData(); void _SetPrivateDataInterface(); void _GetPrivateData(); void _GetParent();
    void _EnumAdapters(); void _MakeWindowAssociation(); void _GetWindowAssociation();
    void _CreateSwapChain(); void _CreateSoftwareAdapter();
    [PreserveSig]
    int EnumAdapters1(uint index, out IDXGIAdapter1 ppAdapter);
    bool IsCurrent();
}

public static class DxgiEnum {
    [DllImport("dxgi.dll")]
    private static extern int CreateDXGIFactory1(ref Guid riid, out IDXGIFactory1 ppFactory);

    public static List<object[]> GetAdapters() {
        var list = new List<object[]>();
        Guid g = typeof(IDXGIFactory1).GUID;
        IDXGIFactory1 factory;
        if (CreateDXGIFactory1(ref g, out factory) != 0) return list;
        try {
            for (uint i = 0; ; i++) {
                IDXGIAdapter1 adapter;
                int hr;
                try {
                    // EnumAdapters1 signals end-of-list via DXGI_ERROR_NOT_FOUND (0x887A0002).
                    // Despite [PreserveSig], some hosts (Windows PowerShell 5.1's COM interop)
                    // still throw a COMException here instead of returning the HRESULT -- catch
                    // it locally so it just ends the loop instead of discarding everything found.
                    hr = factory.EnumAdapters1(i, out adapter);
                } catch (COMException) {
                    break;
                }
                if (hr != 0) break;
                try {
                    DXGI_ADAPTER_DESC1 d;
                    int dhr;
                    try { dhr = adapter.GetDesc1(out d); } catch (COMException) { dhr = -1; d = default(DXGI_ADAPTER_DESC1); }
                    if (dhr == 0) {
                        list.Add(new object[] {
                            d.Description, d.VendorId,
                            (long)d.DedicatedVideoMemory, (long)d.SharedSystemMemory,
                            d.AdapterLuid, d.Flags,
                            d.DeviceId, d.SubSysId, d.Revision
                        });
                    }
                } finally { Marshal.ReleaseComObject(adapter); }
            }
        } finally { Marshal.ReleaseComObject(factory); }
        return list;
    }
}

// What the kernel says each adapter is (D3DKMT_ADAPTERTYPE), keyed by the same
// LUID DXGI reports. DXGI alone cannot tell a GPU from a display-only adapter:
// an indirect-display driver (Remote Display, a USB display adapter) or a
// display-only software adapter is listed under the name and PCI IDs of the
// GPU that renders for it.
[StructLayout(LayoutKind.Sequential)] public struct KmtAdapterInfo { public uint hAdapter; public uint LuidLow; public int LuidHigh; public uint NumOfSources; public int PrecisePresentRegions; }
[StructLayout(LayoutKind.Sequential)] public struct KmtEnumAdapters2 { public uint NumAdapters; public IntPtr pAdapters; }
[StructLayout(LayoutKind.Sequential)] public struct KmtQueryAdapterInfo { public uint hAdapter; public int Type; public IntPtr pData; public uint DataSize; }
[StructLayout(LayoutKind.Sequential)] public struct KmtCloseAdapter { public uint hAdapter; }

public static class KmtEnum {
    [DllImport("gdi32.dll")] static extern int D3DKMTEnumAdapters2(ref KmtEnumAdapters2 e);
    [DllImport("gdi32.dll")] static extern int D3DKMTQueryAdapterInfo(ref KmtQueryAdapterInfo q);
    [DllImport("gdi32.dll")] static extern int D3DKMTCloseAdapter(ref KmtCloseAdapter c);
    const int KMTQAITYPE_ADAPTERTYPE = 15;

    // Set when the last call gave up waiting; for -DebugDump.
    public static bool TimedOut;

    // One row per adapter: LUID, D3DKMT_ADAPTERTYPE bits, query status (0 = ok).
    // An empty list means the types are unknown, never "no adapters".
    //
    // Runs on its own thread and gives up after timeoutMs: a driver that never
    // returns from the query would otherwise hold the collector before its
    // first snapshot for good. The abandoned thread is a background thread and
    // does not keep the process alive.
    public static List<object[]> GetAdapterTypes(int timeoutMs) {
        List<object[]> result = null;
        var t = new System.Threading.Thread(() => {
            try { result = Enumerate(); } catch (Exception) { result = null; }
        });
        t.IsBackground = true;
        t.Start();
        if (!t.Join(timeoutMs)) { TimedOut = true; return new List<object[]>(); }
        return result ?? new List<object[]>();
    }

    static void Close(IntPtr infos, int i, int sz) {
        try {
            var c = new KmtCloseAdapter { hAdapter = (uint)Marshal.ReadInt32(IntPtr.Add(infos, i * sz)) };
            D3DKMTCloseAdapter(ref c);
        } catch (Exception) { }
    }

    static List<object[]> Enumerate() {
        var list = new List<object[]>();
        var e = new KmtEnumAdapters2();
        if (D3DKMTEnumAdapters2(ref e) != 0 || e.NumAdapters == 0) return list;
        int sz = Marshal.SizeOf(typeof(KmtAdapterInfo));
        e.pAdapters = Marshal.AllocHGlobal(sz * (int)e.NumAdapters);
        bool[] closed = null;
        try {
            // Fails with STATUS_BUFFER_TOO_SMALL if an adapter arrived in between;
            // then no handle was opened.
            if (D3DKMTEnumAdapters2(ref e) != 0) return list;
            closed = new bool[e.NumAdapters];
            for (int i = 0; i < e.NumAdapters; i++) {
                IntPtr buf = IntPtr.Zero;
                try {
                    var ai = (KmtAdapterInfo)Marshal.PtrToStructure(IntPtr.Add(e.pAdapters, i * sz), typeof(KmtAdapterInfo));
                    buf = Marshal.AllocHGlobal(4);
                    Marshal.WriteInt32(buf, 0);
                    var q = new KmtQueryAdapterInfo { hAdapter = ai.hAdapter, Type = KMTQAITYPE_ADAPTERTYPE, pData = buf, DataSize = 4 };
                    int st;
                    st = D3DKMTQueryAdapterInfo(ref q);
                    uint type = (uint)Marshal.ReadInt32(buf);
                    list.Add(new object[] { ((long)(uint)ai.LuidHigh << 32) | ai.LuidLow, type, st });
                } catch (Exception) {
                    // This adapter's type stays unknown; the others still count.
                } finally {
                    if (buf != IntPtr.Zero) Marshal.FreeHGlobal(buf);
                    Close(e.pAdapters, i, sz);
                    closed[i] = true;
                }
            }
        } finally {
            // Whatever ended the loop, every handle the kernel opened is closed.
            if (closed != null) {
                for (int i = 0; i < closed.Length; i++) if (!closed[i]) Close(e.pAdapters, i, sz);
            }
            Marshal.FreeHGlobal(e.pAdapters);
        }
        return list;
    }
}

// Returns the pages the startup left resident (counter query expansion, the
// C# compile, NVML's driver libraries) to the OS once, after the first sample.
// Measured: working set about 130 MB -> about 50 MB after 150 samples, with no
// rise in steady CPU. Private bytes are unchanged: this frees RAM, not commit.
public static class WsTrim {
    [DllImport("psapi.dll")] static extern bool EmptyWorkingSet(IntPtr h);
    public static bool Run() {
        try { return EmptyWorkingSet(System.Diagnostics.Process.GetCurrentProcess().Handle); } catch (Exception) { return false; }
    }
}

// NVIDIA figures straight from NVML, the library nvidia-smi itself wraps.
// Spawning nvidia-smi.exe every sample cost ~40 ms of CPU and one process
// creation every 2 s for as long as the IDE was open.
public static class NvmlReader {
    [StructLayout(LayoutKind.Sequential)] struct Util { public uint Gpu; public uint Memory; }
    [StructLayout(LayoutKind.Sequential)] struct Mem1 { public ulong Total; public ulong Free; public ulong Used; }
    [StructLayout(LayoutKind.Sequential)] struct Mem2 { public uint Version; public ulong Total; public ulong Reserved; public ulong Free; public ulong Used; }

    [DllImport("nvml.dll", EntryPoint = "nvmlInit_v2")] static extern int Init();
    [DllImport("nvml.dll", EntryPoint = "nvmlDeviceGetCount_v2")] static extern int GetCount(out uint n);
    [DllImport("nvml.dll", EntryPoint = "nvmlDeviceGetHandleByIndex_v2")] static extern int GetHandle(uint i, out IntPtr dev);
    [DllImport("nvml.dll", EntryPoint = "nvmlDeviceGetName", CharSet = CharSet.Ansi)] static extern int GetName(IntPtr dev, StringBuilder name, uint len);
    [DllImport("nvml.dll", EntryPoint = "nvmlDeviceGetUtilizationRates")] static extern int GetUtil(IntPtr dev, out Util u);
    [DllImport("nvml.dll", EntryPoint = "nvmlDeviceGetMemoryInfo")] static extern int GetMem1(IntPtr dev, out Mem1 m);
    [DllImport("nvml.dll", EntryPoint = "nvmlDeviceGetMemoryInfo_v2")] static extern int GetMem2(IntPtr dev, ref Mem2 m);
    [DllImport("nvml.dll", EntryPoint = "nvmlDeviceGetTemperature")] static extern int GetTemp(IntPtr dev, int sensor, out uint t);
    [DllImport("nvml.dll", EntryPoint = "nvmlDeviceGetPowerUsage")] static extern int GetPower(IntPtr dev, out uint mw);
    [DllImport("nvml.dll", EntryPoint = "nvmlDeviceGetPowerManagementLimit")] static extern int GetPowerLimit(IntPtr dev, out uint mw);
    [DllImport("nvml.dll", EntryPoint = "nvmlDeviceGetClockInfo")] static extern int GetClock(IntPtr dev, int type, out uint mhz);
    [DllImport("nvml.dll", EntryPoint = "nvmlDeviceGetFanSpeed")] static extern int GetFan(IntPtr dev, out uint pct);

    static bool ready;
    static bool mem2 = true;

    public static bool Start() {
        try { ready = Init() == 0; } catch (Exception) { ready = false; }
        return ready;
    }

    static object Num(int rc, double v) { return rc == 0 ? (object)v : null; }

    // One row per GPU, in nvidia-smi --query-gpu order:
    // name, util, memUtil, memUsedMB, memTotalMB, tempC, powerW, powerLimitW,
    // coreClockMHz, memClockMHz, fanPct. Unsupported fields are null.
    //
    // Throws when NVML stops answering (driver update, TDR, GPU lost). The
    // caller then falls back to nvidia-smi, which recovers by itself on every
    // call. Returning an empty or all-null result instead made the NVIDIA
    // readings vanish silently until the collector was restarted.
    public static List<object[]> Sample() {
        var rows = new List<object[]>();
        if (!ready) return rows;
        uint n;
        int crc = GetCount(out n);
        if (crc != 0) throw new InvalidOperationException("nvmlDeviceGetCount failed: " + crc);
        bool anyAnswer = false;
        for (uint i = 0; i < n; i++) {
            IntPtr d;
            if (GetHandle(i, out d) != 0) continue;
            var name = new StringBuilder(96);
            string nm = GetName(d, name, 96) == 0 ? name.ToString() : "NVIDIA GPU";
            Util u; int urc = GetUtil(d, out u);
            object used = null, total = null;
            bool memDone = false;
            if (mem2) {
                try {
                    var m = new Mem2();
                    m.Version = (uint)Marshal.SizeOf(typeof(Mem2)) | (2u << 24);
                    if (GetMem2(d, ref m) == 0) {
                        used = Math.Round(m.Used / 1048576.0); total = Math.Round(m.Total / 1048576.0); memDone = true;
                    }
                } catch (EntryPointNotFoundException) { mem2 = false; }
            }
            if (!memDone) {
                Mem1 m; if (GetMem1(d, out m) == 0) { used = Math.Round(m.Used / 1048576.0); total = Math.Round(m.Total / 1048576.0); }
            }
            uint t, pw, pl, sm, mc, fan;
            int trc = GetTemp(d, 0, out t);
            int prc = GetPower(d, out pw);
            int plrc = GetPowerLimit(d, out pl);
            int smrc = GetClock(d, 1, out sm);
            int mcrc = GetClock(d, 2, out mc);
            int frc = GetFan(d, out fan);
            if (urc == 0 || used != null || trc == 0 || prc == 0 || smrc == 0) anyAnswer = true;
            rows.Add(new object[] {
                nm, Num(urc, u.Gpu), Num(urc, u.Memory), used, total,
                Num(trc, t), Num(prc, Math.Round(pw / 1000.0, 2)), Num(plrc, Math.Round(pl / 1000.0, 2)),
                Num(smrc, sm), Num(mcrc, mc), Num(frc, fan)
            });
        }
        if (n > 0 && !anyAnswer) throw new InvalidOperationException("NVML lists " + n + " GPU(s) but none answers");
        return rows;
    }
}
'@
$script:DxgiAddTypeErr = $null
# -IgnoreWarnings: Windows PowerShell 5.1 compiles with warnings-as-errors, and
# csc warns (CS1668) about every directory in the LIB environment variable that
# does not exist. A Visual Studio install that leaves a stale LIB entry behind
# therefore broke DXGI enumeration completely, and every adapter fell back to
# the guessed phys-index mapping below (wrong LUIDs, iGPU stuck at 0%).
try { Add-Type -TypeDefinition $DxgiSrc -IgnoreWarnings -ErrorAction Stop } catch { $script:DxgiAddTypeErr = $_.Exception.Message }

# From here on the collector exits as soon as the IDE does, even if one of the
# driver queries below never returns. A PowerShell event handler would not
# run while the main thread is blocked, hence the threads in ParentWatch.
# stdin is watched only when it is a pipe (the IDE's), not a console.
try { [ParentWatch]::Start($ParentPid, [Console]::IsInputRedirected) } catch {}

# ---- Which adapters are GPUs ----
#
# DXGI lists more than GPUs. Seen on real machines: the Basic Render Driver;
# an indirect-display adapter (Remote Display in Windows Sandbox, a USB display
# adapter on a laptop) and a display-only software adapter, both under the
# name and PCI IDs of the GPU that renders for them. The kernel's adapter type
# tells them apart. When it does not answer, WMI's present devices and the
# GPU counters pick among rows that share PCI IDs (see Select-DxgiAdapters).
# Whenever no source is sure, the row is kept: a stray extra entry is better
# than a missing GPU.
$KmtRender = 0x1; $KmtDisplay = 0x2; $KmtSoftware = 0x4; $KmtIndirectDisplay = 0x40
# D3DKMT_ADAPTERTYPE defines bits 0-13. A type with higher bits set, or with
# neither Render nor Display, is not a real answer (a query that reported
# success without writing reads as 0) and counts as unknown.
$KmtDefinedBits = [long]0x3FFF
$KmtTimeoutMs = 3000

$KmtTypeByLuid = @{}
try {
    foreach ($k in [KmtEnum]::GetAdapterTypes($KmtTimeoutMs)) {
        if ([int]$k[2] -ne 0) { continue }   # query failed: type unknown
        $kt = [uint32]$k[1]
        if (-not ($kt -band ($KmtRender -bor $KmtDisplay))) { continue }
        if ([long]$kt -band (-bnot $KmtDefinedBits)) { continue }
        $kl = [long]$k[0]
        $kk = '{0:x}_{1:x}' -f [uint64](($kl -shr 32) -band 0xFFFFFFFF), [uint64]($kl -band 0xFFFFFFFF)
        $KmtTypeByLuid[$kk] = $kt
    }
} catch { $script:KmtErr = $_.Exception.Message }

# Display devices that are never a GPU, by PnP device ID: software devices
# (SWD\, e.g. the Remote Display Adapter), root-enumerated ones (ROOT\, e.g.
# Basic Display), Hyper-V synthetic video (VMBUS\) and USB display adapters
# (USB\); and the Microsoft fallback drivers by name. GPU-PV adapters in a VM or
# Windows Sandbox are PCI\VEN_1414&DEV_008E with a Microsoft driver, yet they
# are the host's real GPUs, so neither that vendor ID nor the driver provider
# marks an adapter as virtual.
function Test-VirtualController($c) {
    if ([string]$c.PNPDeviceID -match '^(SWD|ROOT|VMBUS|USB)\\') { return $true }
    if ([string]$c.Name -match '^Microsoft (Basic Display|Basic Render|Remote Display|Hyper-V Video)') { return $true }
    return $false
}

$VideoControllers = @(Get-CimInstance Win32_VideoController)

# How many present devices WMI knows per PCI vendor/device/subsystem and per
# name. A GPU whose type the kernel did not give is never listed more often
# than WMI has devices for it.
$WmiCountByPci = @{}; $WmiCountByName = @{}
foreach ($c in $VideoControllers) {
    if (Test-VirtualController $c) { continue }
    if ([string]$c.PNPDeviceID -match '^PCI\\VEN_([0-9A-F]{4})&DEV_([0-9A-F]{4})&SUBSYS_([0-9A-F]{8})') {
        $pk = ('{0}_{1}_{2}' -f $Matches[1], $Matches[2], $Matches[3]).ToUpper()
        $WmiCountByPci[$pk] = [int]$WmiCountByPci[$pk] + 1
    }
    $nk = ([string]$c.Name).Trim().ToLower()
    if ($nk) { $WmiCountByName[$nk] = [int]$WmiCountByName[$nk] + 1 }
}

# Every DXGI row that may be a GPU. Rows that certainly are not are dropped
# here; the choice among look-alikes waits for the counters, per sample.
$DxgiAdapters = @()
$DxgiRowCount = 0
$script:DxgiHasNvidia = $false
$seenLuid = @{}
try {
    foreach ($row in [DxgiEnum]::GetAdapters()) {
        $DxgiRowCount++
        $vid  = [uint32]$row[1]
        # Decides below whether NVML is loaded at all.
        if ($vid -eq 0x10DE) { $script:DxgiHasNvidia = $true }
        $flags = [uint32]$row[5]
        if ($flags -band 2) { continue } # DXGI_ADAPTER_FLAG_SOFTWARE
        $luid = [long]$row[4]
        $high = [uint64](($luid -shr 32) -band 0xFFFFFFFF)
        $low  = [uint64]($luid -band 0xFFFFFFFF)
        $did  = [uint32]$row[6]
        $sub  = [uint32]$row[7]
        # Microsoft Basic Render Driver, also when a display-only adapter is
        # listed under its name without the software flag.
        if ($vid -eq 0x1414 -and $did -eq 0x8C) { continue }
        $luidKey = ('{0:x}_{1:x}' -f $high, $low)
        # The same adapter twice (one LUID, whatever the spelling).
        if ($seenLuid.ContainsKey($luidKey)) { continue }
        $seenLuid[$luidKey] = $true
        $render = $false
        $type = $KmtTypeByLuid[$luidKey]
        if ($null -ne $type) {
            if ($type -band $KmtSoftware) { continue }
            if ($type -band $KmtIndirectDisplay) { continue }
            if (-not ($type -band $KmtRender)) { continue }   # display-only
            $render = $true
        }
        $name = [string]$row[0]
        $pciKey = '{0:X4}_{1:X4}_{2:X8}' -f $vid, $did, $sub
        $wmiCap = 0
        if ($WmiCountByPci.ContainsKey($pciKey)) { $wmiCap = $WmiCountByPci[$pciKey] }
        elseif ($WmiCountByName.ContainsKey($name.Trim().ToLower())) { $wmiCap = $WmiCountByName[$name.Trim().ToLower()] }
        $vendor = 'other'
        if ($vid -eq 0x10DE) { $vendor = 'nvidia' }
        elseif ($vid -eq 0x8086) { $vendor = 'intel' }
        elseif ($vid -eq 0x1002) { $vendor = 'amd' }
        $DxgiAdapters += [pscustomobject]@{
            name    = $name
            vendor  = $vendor
            vramMB  = [math]::Round([long]$row[2] / 1MB, 0)
            luidKey = $luidKey
            pciKey  = $pciKey
            render  = $render
            wmiCap  = $wmiCap
        }
    }
} catch { $script:DxgiEnumErr = $_.Exception.Message }

# The adapters to show for one sample, in DXGI order.
#
# Rows the kernel calls Render are always shown, and so are rows of unknown
# type whose LUID the counters know: a display-only copy has no engines and no
# memory of its own. The remaining rows that share PCI vendor/device/subsystem
# fill what is left of WMI's device count for them, or, with no count, are all
# kept, except that identical integrated rows (a machine never has the same
# iGPU twice) are shown once. Last, rows of unknown type that the counters do
# not know are dropped when the counters know any adapter, as before.
function Select-DxgiAdapters($counterLuids) {
    $keep = @{}
    $groups = [ordered]@{}
    foreach ($dx in $DxgiAdapters) {
        if (-not $groups.Contains($dx.pciKey)) { $groups[$dx.pciKey] = New-Object System.Collections.Generic.List[object] }
        $groups[$dx.pciKey].Add($dx)
    }
    foreach ($g in $groups.Values) {
        $sure = @($g | Where-Object { $_.render -or $counterLuids.ContainsKey($_.luidKey) })
        $rest = @($g | Where-Object { -not ($_.render -or $counterLuids.ContainsKey($_.luidKey)) })
        foreach ($dx in $sure) { $keep[$dx.luidKey] = $true }
        if ($rest.Count -eq 0) { continue }
        $cap = 0
        foreach ($dx in $g) { if ($dx.wmiCap -gt $cap) { $cap = $dx.wmiCap } }
        $room = $rest.Count
        if ($cap -gt 0) { $room = $cap - $sure.Count }
        elseif ($g.Count -gt 1 -and @($g | Where-Object { $_.vramMB -gt 512 }).Count -eq 0) { $room = 1 - $sure.Count }
        if ($room -le 0) { continue }
        foreach ($dx in @($rest | Select-Object -First $room)) { $keep[$dx.luidKey] = $true }
    }
    # Only filter when the counters and DXGI agree on at least one LUID. If
    # none matches (LUID format change, counters re-keyed mid-session), the
    # filter would drop every adapter and the widget would show nothing.
    $anyCounted = $false
    foreach ($dx in $DxgiAdapters) { if ($counterLuids.ContainsKey($dx.luidKey)) { $anyCounted = $true; break } }
    $chosen = @()
    foreach ($dx in $DxgiAdapters) {
        if (-not $keep.ContainsKey($dx.luidKey)) { continue }
        if ($anyCounted -and -not $dx.render -and -not $counterLuids.ContainsKey($dx.luidKey)) { continue }
        $chosen += $dx
    }
    return ,$chosen
}

# Driver versions by adapter name (best effort)
$DriverByName = @{}
foreach ($c in $VideoControllers) {
    if ($c.Name -and -not $DriverByName.ContainsKey($c.Name)) { $DriverByName[$c.Name] = [string]$c.DriverVersion }
}

# Neither DXGI nor WMI listed any display device: the adapter list could not
# be read, which is not the same as "no GPU".
$script:AdapterError = $null
if ($DxgiRowCount -eq 0 -and $VideoControllers.Count -eq 0) { $script:AdapterError = 'could not read adapters' }

# Fallback inventory, only when DXGI itself gave nothing. When DXGI did list
# adapters and every one was dropped above, there is no GPU, and WMI must not
# bring the dropped ones back.
$Controllers = @()
if ($DxgiRowCount -eq 0) {
    $seenPnp = @{}
    foreach ($c in $VideoControllers) {
        if (-not $c.Name -or (Test-VirtualController $c)) { continue }
        $pnp = [string]$c.PNPDeviceID
        if ($pnp) {
            if ($seenPnp.ContainsKey($pnp)) { continue }
            $seenPnp[$pnp] = $true
        }
        $Controllers += $c
    }
}

# nvidia-smi at its install paths only, never through PATH, where any
# user-writable folder could hold another nvidia-smi.exe: System32 (current
# drivers), then the NVSMI folder (older drivers).
$NvExe = $null
foreach ($nvPath in @("$env:SystemRoot\System32\nvidia-smi.exe", "$env:ProgramFiles\NVIDIA Corporation\NVSMI\nvidia-smi.exe")) {
    if (Test-Path -LiteralPath $nvPath -PathType Leaf) { $NvExe = $nvPath; break }
}

# NVML is loaded only when DXGI listed an NVIDIA adapter. Elsewhere there is
# nothing for it to read, and nvml.dll is never loaded.
$script:UseNvml = $false
if ($script:DxgiHasNvidia) { try { $script:UseNvml = [NvmlReader]::Start() } catch { $script:UseNvml = $false } }
$script:NvSource = $(if ($script:UseNvml) { 'nvml' } else { 'nvidia-smi' })

function Get-NvidiaRows {
    if ($script:UseNvml) {
        $rows = @()
        try {
            foreach ($r in [NvmlReader]::Sample()) {
                $rows += [pscustomobject]@{
                    name = [string]$r[0]
                    util = $r[1]; memUtil = $r[2]
                    memUsedMB = $r[3]; memTotalMB = $r[4]
                    tempC = $r[5]; powerW = $r[6]
                    powerLimitW = $r[7]
                    coreClockMHz = $r[8]; memClockMHz = $r[9]
                    fanPct = $r[10]
                }
            }
            return ,$rows
        } catch {
            # Fall through to nvidia-smi for the rest of this session.
            $script:UseNvml = $false
            $script:NvSource = 'nvidia-smi'
        }
    }
    if (-not $NvExe) { return @() }
    $q = 'index,name,utilization.gpu,utilization.memory,memory.used,memory.total,temperature.gpu,power.draw,power.limit,clocks.sm,clocks.mem,fan.speed'
    $lines = & $NvExe "--query-gpu=$q" '--format=csv,noheader,nounits' 2>$null
    $rows = @()
    foreach ($ln in @($lines)) {
        if (-not $ln) { continue }
        $f = @($ln -split ',' | ForEach-Object { $_.Trim() })
        if ($f.Count -lt 12) { continue }
        $rows += [pscustomobject]@{
            name = $f[1]
            util = Get-NumOrNull $f[2];  memUtil     = Get-NumOrNull $f[3]
            memUsedMB = Get-NumOrNull $f[4]; memTotalMB = Get-NumOrNull $f[5]
            tempC = Get-NumOrNull $f[6]; powerW      = Get-NumOrNull $f[7]
            powerLimitW = Get-NumOrNull $f[8]
            coreClockMHz = Get-NumOrNull $f[9]; memClockMHz = Get-NumOrNull $f[10]
            fanPct = Get-NumOrNull $f[11]
        }
    }
    return ,$rows
}

# PID -> process name. Get-Process -Id walks the whole system process list on
# every call, and the table used to call it once per GPU process per sample.
# Names are now resolved with one enumeration, only when an unknown PID shows
# up, and entries for PIDs that stopped using the GPU are dropped.
$script:ProcNames = @{}

function Get-ProcName([int]$procId) {
    if (-not $script:ProcNames.ContainsKey($procId)) {
        foreach ($gp in @(Get-Process -ErrorAction SilentlyContinue)) {
            $script:ProcNames[$gp.Id] = $gp.ProcessName
        }
        if (-not $script:ProcNames.ContainsKey($procId)) { $script:ProcNames[$procId] = "pid $procId" }
    }
    return $script:ProcNames[$procId]
}

function Limit-ProcNameCache([object[]]$liveIds) {
    $live = @{}
    foreach ($i in $liveIds) { $live[[int]$i] = $true }
    foreach ($k in @($script:ProcNames.Keys)) { if (-not $live.ContainsKey($k)) { $script:ProcNames.Remove($k) } }
}

# The counter paths this collector samples.
#
# '\GPU Process Memory(*)' is read only by the dashboard's process table and
# expands to one instance per PID, so it is skipped unless asked for.
function Get-CounterPaths {
    $paths = @('\GPU Engine(*)\Utilization Percentage',
               '\GPU Adapter Memory(*)\Dedicated Usage',
               '\GPU Adapter Memory(*)\Shared Usage')
    if ($Processes) { $paths += '\GPU Process Memory(*)\Dedicated Usage' }
    return ,$paths
}

# Build one snapshot from an already-collected set of counter samples.
#
# This deliberately does NOT call Get-Counter. '\GPU Engine(*)' expands to ~1500
# instances on a busy machine, and a fresh Get-Counter re-enumerates all of them
# every call — measured at ~14 s per sample here, which is why the old loop
# pegged a core. The caller keeps ONE streaming query open instead, where
# enumeration is paid once and later samples cost only the sample interval
# (~14 s first, then ~1 s).
function Get-Snapshot {
    param([object[]]$samples = @())

    $engByLuid = @{}; $physByLuid = @{}
    $procUtil = @{}; $procMem = @{}
    $dedByLuid = @{}; $shrByLuid = @{}

    foreach ($s in $samples) {
        $inst = $s.InstanceName
        $v = [double]$s.CookedValue
        if ($inst.Contains('engtype_')) {
            # Most of the ~1500 engine instances read 0 on an idle machine and
            # add nothing to any sum below, so skip them before paying for the
            # regex matches. LUIDs are still learned from the adapter-memory
            # samples, which are always present.
            if ($v -eq 0) { continue }
            if ($inst -match $EngRe) {
                $luid = Get-CanonLuid $Matches[1]; $physByLuid[$luid] = [int]$Matches[2]; $et = $Matches[3]
                if (-not $engByLuid.ContainsKey($luid)) { $engByLuid[$luid] = @{} }
                $engByLuid[$luid][$et] = [double]$engByLuid[$luid][$et] + $v
                if ($Processes -and $inst -match $PidRe) {
                    $procId = [int]$Matches[1]
                    if (-not $procUtil.ContainsKey($procId)) { $procUtil[$procId] = @{} }
                    $procUtil[$procId][$et] = [double]$procUtil[$procId][$et] + $v
                }
            }
        }
        elseif ($inst -match $PidRe) {
            $procId = [int]$Matches[1]
            if ($s.Path -notmatch 'shared') { $procMem[$procId] = [double]$procMem[$procId] + $v }
        }
        elseif ($inst -match $LuidRe) {
            $luid = Get-CanonLuid $Matches[1]; $physByLuid[$luid] = [int]$Matches[2]
            if ($s.Path -match 'shared') { $shrByLuid[$luid] = [double]$shrByLuid[$luid] + $v }
            else { $dedByLuid[$luid] = [double]$dedByLuid[$luid] + $v }
        }
    }

    $nv = @(Get-NvidiaRows)
    $nvUsed = @{}

    $adapters = @()
    $i = 0

    # LUIDs that the GPU counters know about. DXGI also lists adapters that no
    # engine runs on (an indirect-display driver can show up as a second copy
    # of the iGPU); those would sit in the status bar at 0% forever.
    $counterLuids = @{}
    foreach ($k in @($dedByLuid.Keys) + @($shrByLuid.Keys) + @($engByLuid.Keys)) { $counterLuids[$k] = $true }

    if ($DxgiAdapters.Count -gt 0) {
        foreach ($dx in (Select-DxgiAdapters $counterLuids)) {
            $luid = $dx.luidKey
            $engOut = @{}; $engMax = 0.0
            if ($engByLuid.ContainsKey($luid)) {
                foreach ($k in @($engByLuid[$luid].Keys)) {
                    $val = [math]::Round([math]::Min(100, $engByLuid[$luid][$k]), 1)
                    if ($val -gt 0) { $engOut[$k] = $val }
                    if ($val -gt $engMax) { $engMax = $val }
                }
            }
            $memTotal = $null
            if ($dx.vramMB -gt 512) { $memTotal = $dx.vramMB }

            $a = [ordered]@{
                id          = $i
                name        = $dx.name
                vendor      = $dx.vendor
                integrated  = [bool]($dx.vendor -eq 'intel' -or $dx.vramMB -le 512)
                util        = [math]::Round($engMax, 1)
                engines     = $engOut
                memUsedMB   = $null
                memSharedMB = $null
                memTotalMB  = $memTotal
                memUtil     = $null
                tempC       = $null
                powerW      = $null
                powerLimitW = $null
                coreClockMHz = $null
                memClockMHz = $null
                fanPct      = $null
                driver      = $null
                source      = 'dxgi+perf-counters'
                luid        = $luid
            }
            if ($dedByLuid.ContainsKey($luid)) { $a.memUsedMB = [math]::Round($dedByLuid[$luid] / 1MB, 0) }
            if ($shrByLuid.ContainsKey($luid)) { $a.memSharedMB = [math]::Round($shrByLuid[$luid] / 1MB, 0) }
            if ($DriverByName.ContainsKey($dx.name)) { $a.driver = $DriverByName[$dx.name] }

            if ($dx.vendor -eq 'nvidia') {
                $match = $null
                foreach ($n in $nv) {
                    if ($nvUsed.ContainsKey($n.name)) { continue }
                    if ($n.name -eq $dx.name -or $dx.name -match [regex]::Escape($n.name) -or $n.name -match [regex]::Escape($dx.name)) {
                        $match = $n; break
                    }
                }
                if (-not $match) { foreach ($n in $nv) { if (-not $nvUsed.ContainsKey($n.name)) { $match = $n; break } } }
                if ($match) {
                    $nvUsed[$match.name] = $true
                    # counters and nvidia-smi sample different windows; show the busier one
                    if ($null -ne $match.util) { $a.util = [math]::Max([double]$a.util, [double]$match.util) }
                    $a.memUtil = $match.memUtil; $a.tempC = $match.tempC
                    $a.powerW = $match.powerW;   $a.powerLimitW = $match.powerLimitW
                    $a.coreClockMHz = $match.coreClockMHz; $a.memClockMHz = $match.memClockMHz
                    $a.fanPct = $match.fanPct
                    if ($null -ne $match.memUsedMB)  { $a.memUsedMB = $match.memUsedMB }
                    if ($null -ne $match.memTotalMB) { $a.memTotalMB = $match.memTotalMB }
                    $a.source = 'dxgi+' + $script:NvSource + '+perf-counters'
                }
            }
            $adapters += $a
            $i++
        }
    }
    else {
        foreach ($ctrl in $Controllers) {
            $luid = $null
            foreach ($l in $physByLuid.Keys) { if ($physByLuid[$l] -eq $i) { $luid = $l; break } }
            $engOut = @{}; $engMax = 0.0
            if ($luid -and $engByLuid.ContainsKey($luid)) {
                foreach ($k in @($engByLuid[$luid].Keys)) {
                    $val = [math]::Round([math]::Min(100, $engByLuid[$luid][$k]), 1)
                    if ($val -gt 0) { $engOut[$k] = $val }
                    if ($val -gt $engMax) { $engMax = $val }
                }
            }
            $vendor = 'other'
            if ($ctrl.PNPDeviceID -match 'VEN_10DE' -or $ctrl.Name -match 'NVIDIA') { $vendor = 'nvidia' }
            elseif ($ctrl.PNPDeviceID -match 'VEN_8086' -or $ctrl.Name -match 'Intel') { $vendor = 'intel' }
            elseif ($ctrl.PNPDeviceID -match 'VEN_1002' -or $ctrl.Name -match 'AMD|Radeon') { $vendor = 'amd' }
            $a = [ordered]@{
                id = $i; name = $ctrl.Name; vendor = $vendor
                integrated = [bool]($vendor -eq 'intel')
                util = [math]::Round($engMax, 1); engines = $engOut
                memUsedMB = $null; memSharedMB = $null; memTotalMB = $null; memUtil = $null
                tempC = $null; powerW = $null; powerLimitW = $null
                coreClockMHz = $null; memClockMHz = $null; fanPct = $null
                driver = [string]$ctrl.DriverVersion; source = 'perf-counters'
            }
            if ($null -ne $luid -and $dedByLuid.ContainsKey($luid)) { $a.memUsedMB = [math]::Round($dedByLuid[$luid] / 1MB, 0) }
            if ($null -ne $luid -and $shrByLuid.ContainsKey($luid)) { $a.memSharedMB = [math]::Round($shrByLuid[$luid] / 1MB, 0) }
            if ($vendor -eq 'nvidia' -and $nv.Count -gt 0) {
                $n = $nv[0]
                if ($null -ne $n.util) { $a.util = [math]::Max([double]$a.util, [double]$n.util) }
                $a.memUtil = $n.memUtil; $a.tempC = $n.tempC
                $a.powerW = $n.powerW; $a.powerLimitW = $n.powerLimitW
                $a.coreClockMHz = $n.coreClockMHz; $a.memClockMHz = $n.memClockMHz; $a.fanPct = $n.fanPct
                if ($null -ne $n.memUsedMB)  { $a.memUsedMB = $n.memUsedMB }
                if ($null -ne $n.memTotalMB) { $a.memTotalMB = $n.memTotalMB }
                $a.source = $script:NvSource + '+perf-counters'
            }
            $adapters += $a
            $i++
        }
    }

    # Per-process GPU usage (all vendors, Task Manager style: max engine type).
    # Only the dashboard shows it; without -Processes the tables above are empty
    # anyway, so skip the work outright.
    $procs = @()
    $ids = @()
    if ($Processes) { $ids = @(@($procUtil.Keys) + @($procMem.Keys) | Select-Object -Unique) }
    foreach ($procId in $ids) {
        $u = 0.0
        if ($procUtil.ContainsKey($procId)) {
            foreach ($k in @($procUtil[$procId].Keys)) {
                if ($procUtil[$procId][$k] -gt $u) { $u = $procUtil[$procId][$k] }
            }
        }
        $memMB = 0
        if ($procMem.ContainsKey($procId)) { $memMB = [math]::Round($procMem[$procId] / 1MB, 0) }
        if ($u -lt 0.05 -and $memMB -lt 8) { continue }
        $pname = Get-ProcName $procId
        $procs += [ordered]@{
            pid   = $procId
            name  = $pname
            util  = [math]::Round([math]::Min(100, $u), 1)
            memMB = $memMB
        }
    }
    if ($Processes) { Limit-ProcNameCache $ids }
    $procs = @($procs | Sort-Object -Property @{Expression={$_.util}; Descending=$true}, @{Expression={$_.memMB}; Descending=$true} | Select-Object -First 15)

    return [ordered]@{
        ts        = [DateTimeOffset]::Now.ToUnixTimeMilliseconds()
        platform  = 'windows'
        adapters  = $adapters
        processes = $procs
        error     = $script:AdapterError
    }
}

if ($DebugDump) {
    Write-Output ("PSVersion: " + $PSVersionTable.PSVersion + "  64bit: " + [Environment]::Is64BitProcess)
    if ($script:DxgiAddTypeErr) { Write-Output ("AddType ERROR: " + $script:DxgiAddTypeErr) }
    if ($script:DxgiEnumErr)    { Write-Output ("DxgiEnum ERROR: " + $script:DxgiEnumErr) }
    Write-Output '--- DXGI adapters ---'
    foreach ($dx in $DxgiAdapters) {
        Write-Output ("name={0} | vendor={1} | vramMB={2} | luidKey={3} | render={4} | wmiCap={5}" -f $dx.name, $dx.vendor, $dx.vramMB, $dx.luidKey, $dx.render, $dx.wmiCap)
    }
    if ($script:KmtErr) { Write-Output ("KMT ERROR: " + $script:KmtErr) }
    if ([KmtEnum]::TimedOut) { Write-Output ("KMT: timed out after " + $KmtTimeoutMs + " ms") }
    Write-Output ('--- DXGI rows: ' + $DxgiRowCount + '; D3DKMT adapter types ---')
    foreach ($k in @($KmtTypeByLuid.Keys)) { Write-Output ("luidKey={0} | type=0x{1:x}" -f $k, $KmtTypeByLuid[$k]) }
    Write-Output ('--- NVIDIA (' + $(if ($script:UseNvml) { 'NVML' } else { 'nvidia-smi' }) + ') ---')
    foreach ($n in @(Get-NvidiaRows)) { Write-Output ($n | ConvertTo-Json -Compress) }
    Write-Output '--- Counter LUIDs (one sample) ---'
    $cd = Get-Counter -Counter '\GPU Engine(*)\Utilization Percentage','\GPU Adapter Memory(*)\Dedicated Usage','\GPU Adapter Memory(*)\Shared Usage' -ErrorAction SilentlyContinue
    $seen = @{}
    foreach ($sm in @($cd.CounterSamples)) {
        if ($sm.InstanceName -match $LuidRe) {
            $k = (Get-CanonLuid $Matches[1]) + '  phys=' + $Matches[2]
            if (-not $seen.ContainsKey($k)) { $seen[$k] = $sm.InstanceName }
        }
    }
    foreach ($k in @($seen.Keys)) {
        Write-Output ("canon={0}  example={1}" -f $k, $seen[$k])
    }
    exit
}

if ($MinSleepMs -lt 0) { $MinSleepMs = 0 }

# Emit one snapshot. Returns $false when the read end is gone, which is how the
# collector notices that the IDE died without killing it:
# $ErrorActionPreference is SilentlyContinue, so the broken-pipe IOException
# would otherwise be swallowed and this process would run forever.
function Write-Snapshot {
    param([object[]]$samples, [int]$sampleMs)
    $snap = Get-Snapshot -samples $samples
    # Surface the real cost of a sample, so a machine too busy to hit the
    # requested interval says so instead of silently drifting.
    try { $snap['sampleMs'] = $sampleMs } catch {}
    $json = ConvertTo-Json -InputObject $snap -Depth 8 -Compress
    try {
        [Console]::Out.WriteLine($json)
        [Console]::Out.Flush()
    } catch {
        return $false
    }
    return $true
}

# Hold a handle to the parent instead of looking it up by PID every sample:
# Get-Process -Id enumerates every process on the system each time, and a
# recycled PID would make a dead parent look alive.
$script:ParentProc = $null
if ($ParentPid -gt 0) {
    try {
        $script:ParentProc = [System.Diagnostics.Process]::GetProcessById($ParentPid)
        $null = $script:ParentProc.Handle   # opens and caches the handle now
    } catch { $script:ParentProc = $null }
}

function Test-ParentAlive {
    if ($ParentPid -le 0) { return $true }
    if ($null -ne $script:ParentProc) {
        try { return -not $script:ParentProc.HasExited } catch {}
    }
    $alive = $null
    try { $alive = Get-Process -Id $ParentPid -ErrorAction SilentlyContinue } catch {}
    return [bool]$alive
}

$paths = Get-CounterPaths

if ($Once) {
    $c = Get-Counter -Counter $paths -ErrorAction SilentlyContinue
    [void](Write-Snapshot -samples @($c.CounterSamples) -sampleMs 0)
    exit 0
}

# ONE streaming query for the whole session. Get-Counter enumerates the ~1500
# '\GPU Engine(*)' instances when the query opens and reuses that expansion for
# every later sample, so cost per snapshot drops from ~14 s to the sample
# interval itself. The old loop called Get-Counter afresh each iteration, paid
# the full enumeration every time, overran its own interval by ~7x, and — since
# it only slept when the interval had budget left over — then never slept at
# all. That is what pinned a core at 84%.
$intervalSec = [int][Math]::Max(1, [Math]::Round($IntervalMs / 1000.0))
$sw = [System.Diagnostics.Stopwatch]::StartNew()

Get-Counter -Counter $paths -SampleInterval $intervalSec -MaxSamples ([int]::MaxValue) -ErrorAction SilentlyContinue |
    ForEach-Object {
        $elapsed = [int]$sw.ElapsedMilliseconds
        $sw.Restart()
        if (-not (Write-Snapshot -samples @($_.CounterSamples) -sampleMs $elapsed)) { exit 0 }
        if (-not (Test-ParentAlive)) { exit 0 }
        if (-not $script:Trimmed) {
            # Opening the counter query leaves tens of MB of garbage behind;
            # collect it once so it is not carried for the whole session.
            $script:Trimmed = $true
            [System.GC]::Collect()
            [System.GC]::WaitForPendingFinalizers()
            [System.GC]::Collect()
            try { [void][WsTrim]::Run() } catch {}
        }
    }

# Falling out of the pipeline means the query failed to open at all (no GPU
# counters on this machine, or the performance counter service is unavailable).
# Exit non-zero so the plugin's restart back-off notices rather than assuming success.
exit 1
