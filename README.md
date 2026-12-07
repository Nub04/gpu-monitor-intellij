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

The helper prints a first line with the adapter list before its first counter read, and counts as working only once its first line with counter data arrives. It must send the first line within 30 s of starting and the first counter reading within 30 s more, or two sample intervals if that is longer (60 s from the start with the default 2 s interval). A limit that fires more than 5 s late (the computer was asleep) waits once more. A helper that misses a limit is ended, and one that ends before its first counter reading is not restarted: the PowerShell collector takes over in the same start, and the log says why. The limits use a monotonic clock.

**NVIDIA sensors and the GPU's sleep.** NVIDIA temperature, power, clocks and fan come from `nvidia-smi`, run from its install paths only (`System32`, then `NVIDIA Corporation\NVSMI` under Program Files; never through `PATH`), next to the helper. Any program that reads a sleeping NVIDIA GPU through NVML wakes it and keeps it awake while it reads, and `nvidia-smi` is such a program. The helper reads each GPU's power state and load without waking it. The plugin's own reads must not be what keeps the GPU awake for long, so `nvidia-smi` is read under this rule:

- Never started on a sample where an NVIDIA GPU reports a sleep state (D1 to D3). It queries every NVIDIA GPU, so one asleep is enough to hold it back. The widget then shows `asleep` for that GPU and no sensor values.
- While the sensors are read, they pause when the GPU is found asleep, or after 30 s without work (load under 1 %), whether or not Windows gives a power state. The power state read in the first 10 s after `nvidia-smi` starts is not reliable, so a sleep state then neither pauses the sensors nor stops `nvidia-smi`; after that it stops `nvidia-smi`, also while the GPU works.
- While they are paused, they resume when the GPU works (1 % or more). On AC power, or when Windows does not say whether the computer runs on battery, they also resume when the GPU has stayed awake for 5 minutes in a row while paused: another program keeps it awake, so the pause gains nothing. Such a read lasts 5 minutes; then the 30 s idle pause applies again. On battery the sensors are read only while the GPU works.
- Without a power state (older Windows, some VMs, and two identical NVIDIA cards, which the helper cannot tell apart and reports no power state for) the sensors follow the load: read while the GPU works, paused after 30 s without work.
- While the sensors are paused, the tooltip and dashboard say so.

So when another program that kept the GPU awake ends, the plugin's reads keep it awake for at most about 5 minutes plus the GPU's own sleep delay longer than it would have stayed awake anyway. The worst case is a program that ends less than one sleep delay before the GPU has been awake for 5 minutes with the sensors paused: the GPU is still awake at that point, so a 5-minute read starts, and after it the GPU waits its delay again. With no other program the plugin reads the GPU for the first 30 s only. This assumes Windows powers an idle GPU down within 5 minutes; a GPU that never sleeps (most desktops) is read 5 minutes in every 10 while idle. The tests model a GPU that sleeps 60 s after its last reader and check these bounds over hours of simulated time, on AC and on battery. They also try every moment for the other program to end, in 2 s steps over 20 minutes, for GPUs that sleep 10, 30 and 60 s after their last reader: at worst the GPU sleeps 316, 356 and 416 s after the program ends, which is 306, 326 and 356 s later than without the plugin.

GPU Monitor for VS Code uses the same states. It differs in three ways. After a held-awake resume it turns the idle pause off for 30 minutes, and it keeps the sensors on when there is no power state; this plugin does neither, because both let the monitor's own reads keep the GPU awake. And it passes over a sleep state while `nvidia-smi` delivers readings or in the first 15 s after a start, stops a silent `nvidia-smi` once a sleep state has lasted 10 s, counts the GPUs as asleep only when none reports D0, and starts `nvidia-smi` on a sample where the GPU works even if a sleep state is reported. This plugin passes over a sleep state only in the first 10 s after a start, takes one GPU asleep as enough, and never starts `nvidia-smi` on such a sample.

**PowerShell as fallback.** If the helper is missing for this CPU, fails its check, cannot be started (for example blocked by Smart App Control or AppLocker), ends or stalls before its first counter reading, or finds no display adapter through DXGI, the plugin runs `gpu-collector.ps1` in one long-running `powershell.exe` for the rest of the IDE session and does not try the helper again. The IDE log (Help → Show Log) has a `GPU collector:` line that says which collector runs and why. The script reads the same counters and NVIDIA sensors through `nvml.dll`, loaded from System32 only and only when Windows lists an NVIDIA adapter. **It reads the NVIDIA sensors on every sample, so while it runs it keeps the NVIDIA GPU awake**, as every version before 0.2.0 did; the sleep rule above applies only next to the helper.

**Which GPUs are listed.** The PowerShell collector lists only real GPUs: software and display-only adapters (Basic Render, Basic Display, Remote Display, Hyper-V Video, USB and other indirect-display adapters) are left out by their kernel adapter type, and a GPU that DXGI reports more than once is listed once. GPU-PV adapters in a VM or Windows Sandbox are kept. When no GPU is left, the widget says `GPU: none found`, and when neither DXGI nor WMI lists any adapter, `GPU: n/a (could not read adapters)`. The helper leaves out software and Microsoft adapters and hides a copy of a GPU whose counters appear under another entry; the plugin then lists only the adapters the GPU counters know, or, when the counters know none, each name once. When gpumon's diag line shows that DXGI listed no adapter at all (Windows always lists its Basic Render adapter, so DXGI failed), the plugin ends the helper and the PowerShell collector takes over in the same start, since it can still read the adapters from WMI.

The tests replay the 19 adapter cases in `src/test/resources/adapters`, plus three where DXGI lists nothing, through both paths and compare the list, order, keys, names, memory and state on every reading. In two of the 22 the helper hands over to PowerShell as above and shows nothing before. Of the other 20, 17 give the same result. Three do not, because the helper does not print what would be needed (the kernel adapter type, the WMI device count, the DXGI row count without a diag line):

- a Windows Sandbox capture whose integrated GPU is listed three times, copies first: both list the same two GPUs, but the integrated one under another key (PowerShell takes the copy the kernel calls Render; the three look the same to gpumon);
- a VM with two identical GPU-PV GPUs and no GPU counters: PowerShell lists two (WMI has two devices), the helper path one;
- the same VM with DXGI listing nothing: with no GPU counters gpumon prints no diag line, so the helper path cannot tell a failed DXGI from a machine without GPUs and says `none found`, while PowerShell lists the two WMI devices.

**Known limits.**

- If the monitor's own `nvidia-smi` polling shows as 1 % load or more in the GPU counters, the GPU always counts as working and the 30 s idle pause never applies, so the sensors stay on. GPU Monitor for VS Code has the same limit.
- With two identical NVIDIA cards the helper reports no power state, so the sensor rule follows the load only.
- A GPU that is missing from the GPU counters, for example for up to about a minute after a driver update gives the adapters new IDs, is not listed until the helper reads the adapter list again. It checks every 30 samples (about a minute at the 2 s interval); when a read finds the list unchanged, the next check waits twice as long, up to 1,920 samples.
- When the helper's adapter listing fails at its start (DXGI lists no adapter), the PowerShell collector runs for the rest of the IDE session.

**What the hash check is.** Each collector is copied once per IDE session into a new folder with a random name under the IDE's temp folder, and that folder holds nothing else. The folder is its owner's alone: on Windows its only access entry is for its owner (the current user, or Administrators when the IDE runs elevated), with nothing inherited from the temp folder; elsewhere it is 0700. This is checked again before every start, and a copy whose folder cannot be set so is refused. Before every start the plugin opens the copy so that no other program can write, rename or delete it while it is open, computes its SHA-256 through that handle, and compares it with the value compiled into the plugin (for the helper) or with the plugin's own copy (for the script). The handle stays open until the process has exited. A copy that was changed after it was written, or a folder that gained another file (Windows loads some libraries from a program's own folder first), is refused. Both programs are started by absolute path with their own folder as the working directory, never by a bare name that Windows would look up in the IDE's current folder first.

When the IDE exits or the plugin is unloaded, nothing new starts from then on, also not a start or a fallback already under way. Every task the plugin put on the IDE's scheduler is cancelled at once. The running collector is ended and the copies are removed on a background thread, so the IDE does not wait for them, and no thread the plugin started outlives the collector it served; what an IDE exit cuts short is removed in the next session.

**What it is not.** It is not a code signature, and the helper is not signed. It does not protect against a program running as your user account, which can change the plugin itself, the expected hash included, or against an administrator. It checks that the file that runs is the file the plugin shipped, nothing more.

Measured on a Windows laptop with an Intel iGPU and an NVIDIA GPU. The helper row counts `gpumon.exe` alone; the `nvidia-smi` that the plugin runs next to it while NVIDIA sensors are read is a separate process and is not counted. The PowerShell row is the one `powershell.exe`, which reads the NVIDIA sensors itself through `nvml.dll`.

| | Working set | Private | CPU in the first minute | First reading |
|---|---|---|---|---|
| Helper (`gpumon.exe`, 1.1 MB file) | 3 MB | 7 MB | 0.2 s | 0.2 s |
| PowerShell collector | 110 MB | 91 MB | 7.2 to 7.8 s | 1.5 to 3.7 s |

`tools/measure-collector.ps1` measures the PowerShell collector's CPU, memory and child-process spawns.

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
