# Measures the Windows collector: starts it as a child process, reads N
# snapshot lines, prints its CPU use (to the first line and in steady state),
# memory and the child processes it spawned, then stops the child it started.
#
# powershell -NoProfile -ExecutionPolicy Bypass -File tools\measure-collector.ps1 `
#     -Script src\main\resources\gpu-collector.ps1 -CollectorArgs "-IntervalMs 2000 -Processes" -Lines 16 -WithParent
param(
    [string]$Script,
    [string]$CollectorArgs = '',
    [int]$Lines = 15,
    [int]$TimeoutSec = 180,
    [switch]$WithParent
)
$extra = $CollectorArgs
if ($WithParent) { $extra = "$extra -ParentPid $PID" }
$psi = New-Object System.Diagnostics.ProcessStartInfo
# By absolute path: a bare name is looked for in the current directory first.
$psi.FileName = "$env:SystemRoot\System32\WindowsPowerShell\v1.0\powershell.exe"
$psi.Arguments = "-NoProfile -NonInteractive -ExecutionPolicy Bypass -File `"$Script`" $extra"
$psi.UseShellExecute = $false
$psi.RedirectStandardOutput = $true
$psi.RedirectStandardError = $true
$psi.CreateNoWindow = $true
$p = [System.Diagnostics.Process]::Start($psi)
$errTask = $p.StandardError.ReadToEndAsync()
$sw = [Diagnostics.Stopwatch]::StartNew()
$n = 0; $cpuFirst = 0; $tFirst = 0; $last = ''
$children = @{}
while ($n -lt $Lines -and $sw.Elapsed.TotalSeconds -lt $TimeoutSec) {
    $t = $p.StandardOutput.ReadLineAsync()
    $done = $false
    while (-not $done) {
        if ($t.Wait(250)) { $done = $true; break }
        # Note direct children while waiting, to count process spawns.
        foreach ($c in @(Get-CimInstance Win32_Process -Filter "ParentProcessId=$($p.Id)" -ErrorAction SilentlyContinue)) {
            $children["$($c.ProcessId)-$($c.CreationDate)"] = $c.Name
        }
        if ($sw.Elapsed.TotalSeconds -ge $TimeoutSec) { break }
    }
    if (-not $done) { break }
    $line = $t.Result
    if ($null -eq $line) { break }
    $n++
    if ($n -eq 1) { $p.Refresh(); $cpuFirst = $p.TotalProcessorTime.TotalMilliseconds; $tFirst = $sw.ElapsedMilliseconds }
    $last = $line
}
$p.Refresh()
$cpuEnd = $p.TotalProcessorTime.TotalMilliseconds
$tEnd = $sw.ElapsedMilliseconds
$res = [ordered]@{
    args            = $extra
    lines           = $n
    firstLineMs     = $tFirst
    cpuToFirstMs    = [math]::Round($cpuFirst, 0)
    steadyWallMs    = $tEnd - $tFirst
    steadyCpuMs     = [math]::Round($cpuEnd - $cpuFirst, 0)
    steadyCpuPct    = if ($tEnd -gt $tFirst) { [math]::Round(100.0 * ($cpuEnd - $cpuFirst) / ($tEnd - $tFirst), 2) } else { $null }
    workingSetMB    = [math]::Round($p.WorkingSet64 / 1MB, 1)
    peakWorkingSetMB= [math]::Round($p.PeakWorkingSet64 / 1MB, 1)
    privateMB       = [math]::Round($p.PrivateMemorySize64 / 1MB, 1)
    childSpawnsSeen = $children.Count
    childNames      = (@($children.Values) | Group-Object | ForEach-Object { "$($_.Name)x$($_.Count)" }) -join ','
    lastLineBytes   = $last.Length
}
try { $j = $last | ConvertFrom-Json; $res.lastSampleMs = $j.sampleMs; $res.adapters = @($j.adapters).Count; $res.processes = @($j.processes).Count } catch {}
if (-not $p.HasExited) { $p.Kill() }
[void]$p.WaitForExit(5000)
$res | ConvertTo-Json -Compress
