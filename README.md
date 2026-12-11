# GPU Monitor (IntelliJ Platform)

Source code, releases and issues: [github.com/Nub04/gpu-monitor-intellij](https://github.com/Nub04/gpu-monitor-intellij)

Live GPU monitoring plugin for IntelliJ IDEA, PyCharm, WebStorm, Rider, CLion, Android Studio, etc.

- **Status bar widget**: `iGPU 12% · dGPU 34% 61°`. Hover for details, click to open the dashboard.
- **Tool window** ("GPU Monitor", bottom): per-GPU cards with utilization sparkline, VRAM/shared memory, temperature, power, core/memory clocks, fan, engine breakdown, plus a per-process GPU usage table.

Covers **integrated GPUs (Intel/AMD) and discrete/external GPUs (NVIDIA/AMD)**.

## Data sources

- **Windows**: the bundled helper `gpumon.exe`, with the bundled PowerShell script `gpu-collector.ps1` as fallback. See [Windows collectors](#windows-collectors).
- **Linux**: nvidia-smi + amdgpu sysfs.
- **macOS**: ioreg (IOAccelerator).

On Linux and macOS these programs are started by absolute path, never looked up on `PATH`: `nvidia-smi` from `/usr/bin`, `/usr/lib/wsl/lib` (WSL), `/usr/local/nvidia/bin` or `/run/current-system/sw/bin`, the first that exists, and `ioreg` from `/usr/sbin`. When none exists, those readings are simply absent.

Sampling runs only while a status-bar widget or dashboard exists (an open project), and stops a minute after the last project closes. On Linux the per-process table costs a second `nvidia-smi` call per sample; it is made only while the dashboard is on screen.

The PowerShell collector is ended if it has printed nothing 60 s after starting. If the collector keeps crashing (9 runs in a row that each lasted under 5 minutes), the plugin stops restarting it until every project has been closed and one is opened again.

## Windows collectors

**The helper first.** `gpumon.exe` is a small native program (Native AOT, about 1.1 MB, no .NET runtime needed) built from `collector/gpumon.cs`, the same source GPU Monitor for VS Code uses (see `collector/SOURCE.md`). The plugin zip carries one for Windows x64 and one for Windows on Arm and picks the one for the IDE's CPU. It reads the GPU performance counters for all adapters, the adapter list, the per-process table and each GPU's power state. Process detail is switched on and off through its stdin while the dashboard needs it, without a restart, and it exits when its stdin closes.

The helper prints a first line with the adapter list before its first counter read, and counts as working once its second line arrives. That line has counter data when the GPU counter query opened, and then every later line has too, whatever the GPUs are doing. It must send the first line within 30 s of starting and the second within 30 s more, or two sample intervals if that is longer (60 s from the start with the default 2 s interval). A limit that fires more than 5 s late (the computer was asleep) waits once more. A helper that misses a limit is ended, and one that ends before its second line is not restarted: the PowerShell collector takes over in the same start, and the log says why. The limits use a monotonic clock. When the GPU counter query could not be opened, every line has no counter data; the helper is kept then (see Known limits).

**NVIDIA sensors and the GPU's sleep.** NVIDIA temperature, power, clocks and fan come from `nvidia-smi`, run from its install paths only (`System32`, then `NVIDIA Corporation\NVSMI` under Program Files; never through `PATH`), next to the helper. Any program that reads a sleeping NVIDIA GPU through NVML wakes it and keeps it awake while it reads, and `nvidia-smi` is such a program. The helper reads each GPU's power state and load without waking it. The plugin's own reads must not be what keeps the GPU awake for long, so `nvidia-smi` is read under this rule:

- Never started on a sample where an NVIDIA GPU reports a sleep state (D1 to D3). It queries every NVIDIA GPU, so one asleep is enough to hold it back. The widget then shows `asleep` for that GPU and no sensor values.
- While the sensors are read, they pause when the GPU is found asleep, or after 30 s without work (load under 1 %), whether or not Windows gives a power state. The power state read in the first 10 s after `nvidia-smi` starts is not reliable, so a sleep state then neither pauses the sensors nor stops `nvidia-smi`; after that it stops `nvidia-smi`, also while the GPU works.
- While they are paused, they resume when the GPU works (1 % or more). On AC power, or when Windows does not say whether the computer runs on battery, they also resume when the GPU has stayed awake for 5 minutes in a row while paused: another program keeps it awake, so the pause gains nothing. Such a read lasts 5 minutes; then the 30 s idle pause applies again. On battery the sensors are read only while the GPU works.
- Without a power state (older Windows, some VMs, and two identical NVIDIA cards, which the helper cannot tell apart and reports no power state for) the sensors follow the load: read while the GPU works, paused after 30 s without work.
- While the sensors are paused, the tooltip and dashboard say so.

So when another program that kept the GPU awake ends, the plugin's reads keep it awake for at most about 5 minutes plus the GPU's own sleep delay longer than it would have stayed awake anyway. The worst case is a program that ends less than one sleep delay before the GPU has been awake for 5 minutes with the sensors paused: the GPU is still awake at that point, so a 5-minute read starts, and after it the GPU waits its delay again. With no other program the plugin reads the GPU for the first 30 s only. This assumes Windows powers an idle GPU down within 5 minutes; a GPU that never sleeps (most desktops) is read 5 minutes in every 10 while idle. The tests model a GPU that sleeps 60 s after its last reader and check these bounds over hours of simulated time, on AC and on battery. They also try every moment for the other program to end, in 2 s steps over 20 minutes, for GPUs that sleep 10, 30 and 60 s after their last reader: at worst the GPU sleeps 316, 356 and 416 s after the program ends, which is 306, 326 and 356 s later than without the plugin.

GPU Monitor for VS Code uses the same states. It differs in three ways. After a held-awake resume it turns the idle pause off for 30 minutes, and it keeps the sensors on when there is no power state; this plugin does neither, because both let the monitor's own reads keep the GPU awake. And it passes over a sleep state while `nvidia-smi` delivers readings or in the first 15 s after a start, stops a silent `nvidia-smi` once a sleep state has lasted 10 s, counts the GPUs as asleep only when none reports D0, and starts `nvidia-smi` on a sample where the GPU works even if a sleep state is reported. This plugin passes over a sleep state only in the first 10 s after a start, takes one GPU asleep as enough, and never starts `nvidia-smi` on such a sample.

Both products keep the helper running when the GPU performance counters cannot be read, and say so. They differ in four details. This plugin shows the load as `n/a` from the helper's second line; GPU Monitor for VS Code says the counters could not be read at its reading limit at the earliest, about a minute after the start at the default interval. This plugin still reads the NVIDIA sensors through `nvidia-smi` there, under its usual rule; GPU Monitor for VS Code runs no NVIDIA rule on lines without counter data from the helper's start, and stops a running `nvidia-smi` when the state begins. At its reading limit GPU Monitor for VS Code keeps such a helper at once if it sent a line in the last 30 s (or two sample intervals, if longer); otherwise it asks the helper for a sample and ends it if no line comes in that time again. It does not check the helper after that. This plugin counts the helper as working from its second line and does not check it again. GPU Monitor for VS Code picks the counters up whenever it starts a new helper: through its Restart Collector command, after a helper exited, and when it resumes from a pause (Pause/Resume, or, by default, a stay in the background on battery), and it logs when counter readings return. This plugin picks them up only when the helper next starts: after the helper exits by itself, an idle stop, a plugin reload or an IDE restart, because gpumon opens its counter query once, at its start.

**PowerShell as fallback.** If the helper is missing for this CPU, fails its check, cannot be started (for example blocked by Smart App Control or AppLocker), ends or stalls before its second snapshot (its first has no counter data yet), or finds no display adapter through DXGI, the plugin runs `gpu-collector.ps1` in one long-running `powershell.exe` for the rest of the IDE session and does not try the helper again. The IDE log (Help → Show Log) has a `GPU collector:` line that says which collector runs and why. The script reads the same counters and NVIDIA sensors through `nvml.dll`, loaded from System32 only and only when Windows lists an NVIDIA adapter. **It reads the NVIDIA sensors on every sample, so while it runs it keeps the NVIDIA GPU awake**, as every version before 0.2.0 did; the sleep rule above applies only next to the helper.

**Which GPUs are listed.** The PowerShell collector lists only real GPUs: software and display-only adapters (Basic Render, Basic Display, Remote Display, Hyper-V Video, USB and other indirect-display adapters) are left out by their kernel adapter type, and a GPU that DXGI reports more than once is listed once. GPU-PV adapters in a VM or Windows Sandbox are kept. When no GPU is left, the widget says `GPU: none found`, and when neither DXGI nor WMI lists any adapter, `GPU: n/a (could not read adapters)`. The helper leaves out software and Microsoft adapters and hides a copy of a GPU whose counters appear under another entry; the plugin then lists only the adapters the GPU counters know, or, when the counters know none, each name once. When gpumon's diag line shows that DXGI listed no adapter at all (Windows always lists its Basic Render adapter, so DXGI failed), the plugin ends the helper and the PowerShell collector takes over in the same start, since it can still read the adapters from WMI.

The tests replay the 19 adapter cases in `src/test/resources/adapters`, plus three where DXGI lists nothing, through both paths and compare the list, order, keys, names, memory and state on every reading. In two of the 22 the helper hands over to PowerShell as above and shows nothing before. Of the other 20, 17 give the same result. Three do not, because the helper does not print what would be needed (the kernel adapter type, the WMI device count, the DXGI row count without a diag line):

- a Windows Sandbox capture whose integrated GPU is listed three times, copies first: both list the same two GPUs, but the integrated one under another key (PowerShell takes the copy the kernel calls Render; the three look the same to gpumon);
- a VM with two identical GPU-PV GPUs whose GPU counters name none of them: PowerShell lists two (WMI has two devices), the helper path one;
- the same VM with DXGI listing nothing: with no counter naming an adapter gpumon prints no diag line, so the helper path cannot tell a failed DXGI from a machine without GPUs and says `none found`, while PowerShell lists the two WMI devices.

**Known limits.**

- If the monitor's own `nvidia-smi` polling shows as 1 % load or more in the GPU counters, the GPU always counts as working and the 30 s idle pause never applies, so the sensors stay on. GPU Monitor for VS Code has the same limit.
- With two identical NVIDIA cards the helper reports no power state, so the sensor rule follows the load only.
- A GPU that is missing from the GPU counters, for example for up to about a minute after a driver update gives the adapters new IDs, is not listed until the helper reads the adapter list again. It checks every 30 samples (about a minute at the 2 s interval); when a read finds the list unchanged, the next check waits twice as long, up to 1,920 samples.
- When the helper's adapter listing fails at its start (DXGI lists no adapter), the PowerShell collector runs for the rest of the IDE session.
- With Smart App Control on, Windows blocks the helper because it is not signed; the IDE log says that gpumon.exe could not be started, and the PowerShell collector runs (seen in Windows Sandbox: the hand-over came in the same instant, the first reading about 5 s later).
- On the helper path the NVIDIA temperature, power and clocks come from `nvidia-smi`, so where `nvidia-smi.exe` is missing the helper path shows the GPU without them (seen in Windows Sandbox, where the PowerShell path still read them through `nvml.dll`). Used memory comes from `nvidia-smi` while it runs, otherwise from the GPU counters; in Windows Sandbox it was missing too, because the counters named no GPU there.
- After counter data has come in, a listed GPU that the GPU counters do not name shows 0% load, in the status bar, the tooltip and the dashboard, unless `nvidia-smi` reads it. There 0% means no reading, not a measured idle GPU. This was every GPU in Windows Sandbox, where the status bar showed "iGPU 0% · dGPU 0%"; other GPU-PV guests are expected to show the same, but none was tried. The PowerShell collector shows the same.
- On a machine whose GPU counter sets cannot be opened, the helper is kept: it lists the GPUs, the status bar shows `n/a` for their load, the tooltip and dashboard say that the GPU performance counters could not be read, the process table says that per-process figures are not available, and the IDE log says so once per plugin load (a reload without an IDE restart says it again). A load that `nvidia-smi` reads for an NVIDIA GPU is shown while its sensors are read. The sensor rule sees no load from the counters, so the sensors pause after 30 s, and the tooltip then says that it is not known whether the GPU is working. On AC power, a GPU that reports a power state and stays awake for 5 minutes while paused is read again for 5 minutes; without a power state the load shows only in the first 30 s of each helper run. The PowerShell collector does not take over there, because it reads the same counter sets: by its code, it would end without a snapshot and be restarted with a growing delay. Not run on such a machine; the tests replay gpumon's output for one.
- On Linux the plugin runs `nvidia-smi` and reads the AMD driver's sensor files on every sample, every 2 s while a project is open, with no sleep rule like the one next to the Windows helper. So it can keep a laptop's discrete GPU from sleeping; this was not measured.

**What the hash check is.** Each collector is copied once per IDE session into a new folder with a random name under the IDE's temp folder, and that folder holds nothing else. The folder is its owner's alone: on Windows its only access entry is for its owner (the current user, or Administrators when the IDE runs elevated), with nothing inherited from the temp folder; elsewhere it is 0700. This is checked again before every start, and a copy whose folder cannot be set so is refused. Before every start the plugin opens the copy so that no other program can write, rename or delete it while it is open, computes its SHA-256 through that handle, and compares it with the value compiled into the plugin (for the helper) or with the plugin's own copy (for the script). The handle stays open until the process has exited. A copy that was changed after it was written, or a folder that gained another file (Windows loads some libraries from a program's own folder first), is refused. Both programs are started by absolute path with their own folder as the working directory, never by a bare name that Windows would look up in the IDE's current folder first.

When the IDE exits or the plugin is unloaded, nothing new starts from then on, also not a start or a fallback already under way. Every task the plugin put on the IDE's scheduler is cancelled at once. The running collector is ended and the copies are removed on a background thread, so the IDE does not wait for them, and no thread the plugin started outlives the collector it served.

A folder that an IDE exit or a killed IDE leaves behind is removed the next time either collector starts, whichever kind it is: only folders named like the plugin's own, directly in the IDE's temp folder, that belong to your account and are its alone, and never one that this session still uses. A folder the plugin cannot show to be your account's is left too: one made by an IDE that ran as administrator, which belongs to the Administrators group, and every such folder when your account cannot be looked up by its name (for example when `user.name` is changed in the IDE's VM options); such folders can be deleted by hand, from an administrator prompt for the first kind. Anything else with such a name, a link or a folder open to others included, is left as it is and not opened. Inside a folder that is removed, a link of any kind (a symbolic link, or on Windows a junction) is removed itself and never gone through. A program running as your user that swaps a folder for a link during the clean-up is not guarded against (see What it is not), nor is another account that may write into the IDE's temp folder or rename or remove your entries there, which no other account may do by default. A folder that still cannot be removed is said once per plugin load in the IDE log and tried again at the next start; where a volume cannot give a folder's real path, the clean-up decides on the folder's own attributes. The tests check this with symbolic links on Linux and macOS and with junctions on Windows, one named like a plugin folder and one inside a plugin folder.

**What it is not.** It is not a code signature, and the helper is not signed. It does not protect against a program running as your user account, which can change the plugin itself, the expected hash included, or against an administrator. It checks that the file that runs is the file the plugin shipped, nothing more.

Measured on a Windows laptop with an Intel iGPU and an NVIDIA GPU. The helper row counts `gpumon.exe` alone; the `nvidia-smi` that the plugin runs next to it while NVIDIA sensors are read is a separate process and is not counted. The PowerShell row is the one `powershell.exe`, which reads the NVIDIA sensors itself through `nvml.dll`.

| | Working set | Private | CPU in the first minute | First reading |
|---|---|---|---|---|
| Helper (`gpumon.exe`, 1.1 MB file) | 3 MB | 7 MB | 0.2 s | 0.2 s |
| PowerShell collector | 110 MB | 91 MB | 7.2 to 7.8 s | 1.5 to 3.7 s |

One run in Windows Sandbox, IntelliJ IDEA 2026.1 (build 261), 2026-12-07, 2-second interval. The IDE's own memory is not in these figures.

- `gpumon.exe` after one minute: 3.5 MB working set and 5.9 MB private bytes (peak working set 13.9 MB).
- The PowerShell collector in its first minute: about 43 MB working set and 96 MB private bytes (peak working set 121 MB).
- Closing the IDE: it exited in 3.0 to 4.2 s, and the collector was gone 0.1 s later.
- After a force-kill of the IDE, the helper was gone within 0.62 s and the PowerShell collector within 0.85 s.
- Disabling the plugin without a restart: the longest UI stall was 566 ms, and 5 s later no thread, process or folder of the plugin was left.

Passes in Windows Sandbox on 2026-12-08: IntelliJ IDEA 2026.1 (build IU-261.22158.277), 4096 MB of memory, a 1 GB IDE heap limit, no network, the Sandbox's virtual GPU turned off and no GPU load, and Smart App Control in evaluation mode, under which Windows let the helper run. Each pass opened a small project, ran 17 rounds of 36 s (about 10 minutes) in which the GPU Monitor tool window was opened, left open and closed and the IDE lost and regained focus, and then stayed idle for 90 s with the tool window closed. 0.2.0 had two passes and the IDE without the plugin one, in one session; 0.1.4 had one, in a later session. Each collector ran as one process for the whole pass, never restarted and never two at once.

| | Working set, median (peak) | Private, median | Threads, median (most) | CPU over the whole run |
|---|---|---|---|---|
| 0.2.0: helper (`gpumon.exe`) | 1.3 MB (13.7 to 13.8 MB) | 6.0 to 6.1 MB | 3 (6 to 7) | 1.48 to 1.56 s in 14.3 minutes |
| 0.1.4: PowerShell collector | 52.6 MB (123 MB) | 95.5 MB | 13 (35) | 9.27 s in 13.3 minutes |

Each collector ran from just after the IDE started to the end of the pass, so its CPU time also covers the start-up, the idle and the close. The helper's run is about a minute longer: in the 0.2.0 passes the IDE did not close when asked (nor in the pass without the plugin), and it was stopped a minute later.

With its console host, the helper came to about 8 MB working set and 7.1 to 7.3 MB private at the median, the PowerShell collector to about 60 MB and 97 MB.

The IDE's JVM heap in use after two forced collections was compared with one pass without the plugin, run in the same session after the two 0.2.0 passes. With 0.2.0 it was about 2 MB higher at the median round and 2.5 MB lower after the idle, and the two 0.2.0 passes agreed within 0.7 MB. The heap moved in steps of a few MB with and without the plugin; 17 rounds are too few to call a trend. With one pass without the plugin, this puts the heap in use within a few MB of no plugin, not a precise cost. The IDE process's private memory was 31 to 37 MB higher with 0.2.0, most of it memory the JVM had set aside for its heap by the first round (570 and 572 MB against 540 MB) rather than heap in use. The JVM sizes that itself, and with one pass without the plugin these passes cannot tell how much of it the plugin causes. The 0.1.4 pass, from another session, is not compared on the IDE side.

In a third, shorter 0.2.0 pass (one round, in the later session), the IDE process was stopped by force with the helper running. `gpumon.exe` and its console host ended by themselves within 0.3 s: they were still there at a check 0.03 s after the stop and gone at the next one, at 0.30 s, and the checks ran every quarter second.

Not measured in these passes: a normal close with 0.2.0 (the IDE did not close when asked, in the pass without the plugin too), a forced stop with 0.1.4, 0.2.0's PowerShell fallback (here it would need Smart App Control enforcing), and a machine whose GPU counters work. The 2026-12-07 run above, with an earlier 0.2.0 build, covers a normal close and the PowerShell fallback. Figures vary by machine.

`tools/measure-collector.ps1` measures the PowerShell collector's CPU, memory and child-process spawns.

## Measured: a simulated day

`./gradlew soak` replays a day of use through the plugin's collector code and fails if something grows. It is a plain program in `src/test/kotlin/com/nubaid/gpumonitor/soak`, not a test: `test`, `check` and CI do not run it, and it is not in the plugin. It runs on Linux only, because the programs it starts are bash stand-ins. `./gradlew soak --args="--runs 5"` prints the median of five runs. One run takes about 3 minutes under `nice -n 19`. It uses three JVMs with the serial collector and a 256 MB heap: one per code path for the heap at first use, and one for the day.

**What the day replays.** Two copies of the plugin's service run side by side. They are wired as `GpuMonitorService` wires its parts, in a copy (`SoakService`), because the service itself would use the real `nvidia-smi` and the IDE's executors. One takes the Windows path: the helper, the collector script and the long-running `nvidia-smi` are bash stand-ins that print generated readings. The other takes the Linux path: the poller, with a one-shot `nvidia-smi` stand-in. The readings are for a generic Intel iGPU and a generic NVIDIA GPU, about one every 4 ms. The NVIDIA rule and its reader run on a clock 500 times faster than real time, so a reading comes about every 1.8 s of that time. The service's other delays are shortened: the idle stop to 40 ms, the restart back-off to 20 to 200 ms, the helper's start-up limits to 1.5 s.

- 200 rounds of ordinary use. A second project is open for 4 rounds out of every 8, with its status-bar widget's listener. The dashboard is shown and hidden, which turns the process table on and off. Every 10 rounds every project closes, the collector stops when idle, and it starts again when a project opens. Every 10 rounds the plugin is unloaded and loaded, and the helper behaves differently after each load, in a cycle of nine. It works, or exits after about 250 readings and is restarted, or exits after its first line, before its second (the collector script takes over), or prints nothing until its first-line limit, or finds no DXGI adapter, or fails its hash check, or is missing.
- 100 rounds with idle gaps. Each round opens a project, takes 60 readings, closes everything, waits for the idle stop and skips 20 minutes of the fast clock.
- The helper stand-in's NVIDIA GPU works, stays awake and idle for 24 minutes, sleeps, reports a sleep state just after `nvidia-smi` starts, idles on battery, has no power state, and sleeps with the power source unknown. In the median day the sensors paused 98 times, resumed 35 times, took 9 five-minute reads, and were left off 18 times because the GPU slept.
- Each round of ordinary use waits for 80 readings on each path. A day delivers about 29,700 snapshots through the helper path (or the collector script after a hand-over) and 60,000 through the poller.

**What it checks.** After each round it forces four full collections and records the measures in the table below. For each it prints the first, median and last value, and the slope per round: a least-squares fit over the second half of the pass, so that warm-up does not count. It exits with an error when a slope is above its threshold:

- 1 KB per round for the heap and for direct memory;
- 0.1 per round for loaded classes;
- for counts, 0.05 per round in ordinary use, which samples while the collectors run (0.1 for open files), and 0.02 per round in the idle pass, which samples with everything stopped.

After each unload it waits until no `GpuMonitor-*` thread, task on the scheduler, future in `ScheduledTasks`, child process, private folder, listener or user of a private copy is left. It fails if one is still there after 10 s, if an idle stop does not come within 10 s, or if an unloaded service is never collected. `--plant-leak` checks the script itself: every round it adds a listener holding 16 KB and never removes it. With 100 and 20 rounds the soak then failed: heap +17 KB per round, registrations not undone +1 per round, up to 9 unloaded services not collected, and no idle stop came, because the listener keeps the collector wanted.

**Results.** Median of 5 runs. The heap here is the whole soak JVM after GC, with the harness and the stand-in data; the plugin's own part is in the next table.

| Measure | Ordinary use: first / median / last | Slope per round | Idle gaps: first / median / last | Slope per round |
|---|---|---|---|---|
| Heap after GC (KB) | 3030 / 3004 / 3042 | -0.063 | 2956 / 2960 / 2960 | 0.093 |
| Direct buffer memory (KB) | 320 / 320 / 320 | 0 | 320 / 320 / 320 | 0 |
| Loaded classes | 2257 / 2279 / 2281 | 0.030 | 2283 / 2284 / 2284 | 0 |
| Threads, without the JDK's process reapers | 20 / 20 / 21 | 0.001 | 19 / 19 / 19 | 0 |
| `GpuMonitor-*` threads | 1 / 1 / 2 | 0.001 | 0 / 0 / 0 | 0 |
| Tasks on the scheduler | 1 / 1 / 1 | 0.002 | 0 / 0 / 0 | 0 |
| Futures in `ScheduledTasks` | 1 / 1 / 1 | -0.002 | 0 / 0 / 0 | 0 |
| Open file descriptors | 16 / 14 / 16 | -0.007 | 11 / 11 / 11 | 0 |
| Child processes | 1 / 1 / 2 | -0.001 | 0 / 0 / 0 | 0 |
| Listeners on the services | 4 / 4 / 6 | -0.001 | 0 / 0 / 0 | 0 |
| Private folders | 1 / 1 / 1 | -0.005 | 1 / 1 / 1 | -0.010 |
| Rows in `nvidia-smi`'s per-GPU table | 0 / 0 / 2 | 0.002 | 0 / 0 / 0 | 0 |
| Unloaded services not yet collected | 0 / 0 / 0 | 0 | 0 / 0 / 0 | 0 |

Every measure was flat in every run, and nothing was left after any of the 29 unloads each run checks. Listener registrations not undone matched the listeners. The largest slopes in ordinary use across the five runs were 0.10 KB per round for the heap, 0.03 for loaded classes and 0.006 for a count. In the idle pass the heap's slope was 0.09 to 0.12 KB per round in every run. The heap stays level within each 10-round load and moves only at reloads, at the same rounds in every run. It is about 10 KB lower in rounds 60 to 79, the two loads in which the helper never starts (failed hash check, missing), and back at about 2960 KB after. That dip in the second half gives the slope. With no reloads in the passes (`--reload-every 1000`, a diagnostic), the heap went from 2944 to 2951 KB over the first 28 of 200 idle rounds and then stayed at 2951 to 2952 KB (slope 0.008 KB per round). One private folder stays while the plugin is loaded, since each collector is copied once per session; it is removed at unload.

**Heap held by the plugin.** After GC, as differences from the harness alone, median of 5 runs, a fresh JVM each:

| | Windows path (helper) | Linux path (poller) |
|---|---|---|
| Right after activation | +19 KB, +48 classes | +10 KB, +31 classes |
| After first use (a widget and the dashboard, 30 snapshots) | +557 KB, +432 classes | +72 KB, +93 classes |
| After closing everything, idle stop done | +482 KB, +439 classes | +71 KB, +95 classes |
| After unload | +496 KB, +456 classes | +94 KB, +112 classes |

What is left after unload is the JDK's data for the classes that were loaded, and the soak keeps them loaded: class objects, their strings, method handles. In a class histogram after unload on the Windows path (a separate diagnostic run), objects of the plugin's, gson's and Kotlin's own classes came to about 2 KB of the difference: the plugin's singletons and gson's built-in type adapters. One more thread is left after use on the Windows path: a JDK process reaper, not a `GpuMonitor-*` thread.

The Windows path also holds 64 KB of direct memory after first use. The JDK keeps a temporary direct buffer in each thread that reads a file channel into a heap buffer, and the hash check reads the copy in 64 KB blocks. The buffer went when the soak's threads were ended, and in the day the direct memory stayed at 320 KB in every round. This was not changed.

**On what.** One laptop, 14 CPUs visible, 15 GB, Linux 6.18 under WSL2. JDK 21.0.13 (Eclipse Temurin, the build's toolchain), serial collector. The stand-ins run in bash 5.3.

**What it cannot see.**

- Windows: `gpumon.exe`, PowerShell, the real `nvidia-smi` and the Windows access rules of the private folders. The stand-ins run the plugin's code that starts, reads, checks and ends them, on Linux.
- `GpuMonitorService` itself: the soak runs a copy of its wiring, which has to be kept in step with it.
- The IDE: its scheduler and pool are stand-ins (a scheduler that drops cancelled tasks, as the IDE's does), and the widget and dashboard are reduced to their listener and text code. The Swing parts (cards, sparklines, the process table) are not built; each sparkline keeps 120 points, which was checked by reading the code.
- A real unload: the plugin's classes stay loaded, so whether the IDE can release the plugin's class loader is not tested.
- The memory of a real IDE with the plugin.

## Build

Uses the IntelliJ Platform Gradle Plugin 2.x targeting 2026.1+ (build 261+). The Gradle JVM needs JDK 17 or newer (built here with JDK 25 and JDK 27); the JDK 21 compile toolchain is auto-downloaded via Foojay.

`gradle.properties` keeps the Gradle JVM at `-Xmx1g` and compiles Kotlin in-process; a full `test buildPlugin` peaks at about 1.1 GB resident. Raise it only if the build itself runs out of heap.

In IntelliJ: Settings → Build Tools → Gradle → Distribution: **Compatible version** (IntelliJ downloads Gradle ≥ 8.13 itself), Gradle JVM: any installed JDK 17+. Then Sync and run the `buildPlugin` task (Gradle tool window → Tasks → intellij platform).

CLI: `./gradlew --no-daemon test buildPlugin`

`CollectorWindowsTest` runs the real PowerShell collector and replays the adapter fixtures in `src/test/resources/adapters` through it when Windows PowerShell is available, on Windows or from WSL; elsewhere it is skipped. Its start-up hang tests wait up to 30 s each.

To bundle helpers in a local build, put them at `helpers/win-x64/gpumon.exe` and `helpers/win-arm64/gpumon.exe` (or pass `-PgpumonHelpers=<folder>`). Without them the build works and the plugin uses the PowerShell collector; with `-PrequireHelpers` it fails instead, which is how CI packages. `RealHelperTest` starts a bundled helper through the plugin's launch code on Windows or from WSL; `./gradlew realHelperTest` runs it alone as plain JUnit, which is how CI runs it on Windows on Arm, where the IntelliJ Platform test task does not start. CI (`.github/workflows/ci.yml`) builds both helpers from `collector/` and the release zip. Each helper comes with a `BUILDINFO-<rid>.txt` (commit, ref, run, runner image, .NET SDK, linker and every NuGet package restored, with its SHA-512), written by `tools/build-info.js`, taken from GPU Monitor for VS Code. The artifact `gpu-monitor-plugin-<short commit>` holds the zip, both BUILDINFO files and `SHA256SUMS`, which starts with the commit and ref as comment lines. The test logs list every test's result and the totals per system.

`./gradlew verifyPlugin` runs the IntelliJ Platform plugin verifier against IntelliJ IDEA 2026.1 (the oldest supported build, 261) and 2026.3.1; `-PverifyIdes=<version>,<version>` chooses others. CI runs it on the plugin with both helpers.

Output: `build/distributions/gpu-monitor-<version>.zip`

## Install

Settings → Plugins → ⚙ → **Install Plugin from Disk…** → select the zip.

First build downloads the IntelliJ Platform SDK (~1 GB), so it takes a while.

## Test in a sandbox IDE

```bash
./gradlew runIde
```

## Licence

Apache License 2.0, see [LICENSE](LICENSE). The licence is also in the plugin jar as `META-INF/LICENSE`.
