# GPU Monitor (IntelliJ Platform)

Source code, releases and issues: [github.com/Nub04/gpu-monitor-intellij](https://github.com/Nub04/gpu-monitor-intellij)

Live GPU monitoring plugin for IntelliJ IDEA, PyCharm, WebStorm, Rider, CLion, Android Studio, etc.

- **Status bar widget**: `iGPU 12% · dGPU 34% 61°` — hover for details, click to open the dashboard.
- **Tool window** ("GPU Monitor", bottom): per-GPU cards with utilization sparkline, VRAM/shared memory, temperature, power, core/memory clocks, fan, engine breakdown, plus a per-process GPU usage table.

Covers **integrated GPUs (Intel/AMD) and discrete/external GPUs (NVIDIA/AMD)**.

## Data sources

- **Windows**: bundled `gpu-collector.ps1` (GPU performance counters — all adapters — merged with NVML for NVIDIA temp/power/clocks/fan; nvidia-smi only if `nvml.dll` cannot be loaded). One long-running `powershell.exe` at below-normal priority. Only real GPUs are listed: software and display-only adapters (Basic Render, Basic Display, Remote Display, Hyper-V Video, USB and other indirect-display adapters) are left out by their kernel adapter type, and a GPU that DXGI reports more than once is listed once. When the kernel gives no usable type (the query fails, answers 0, or takes longer than 3 s), nothing is dropped for that reason; WMI's device count and the GPU counters then pick among look-alike rows. GPU-PV adapters in a VM or Windows Sandbox are kept. When no GPU is left, the widget says `GPU: none found`.
- **Linux**: nvidia-smi + amdgpu sysfs.
- **macOS**: ioreg (IOAccelerator).

Sampling runs only while a status-bar widget or dashboard exists (an open project), and stops a minute after the last project closes. On Linux the per-process table costs a second `nvidia-smi` call per sample; it is made only while the dashboard is on screen.

A collector that has printed nothing 60 s after starting is ended and counts as a crash. If the collector keeps crashing (9 runs in a row that each lasted under 5 minutes), the plugin stops restarting it until every project has been closed and one is opened again. On Windows, NVIDIA figures come from NVML; if NVML stops answering mid-session (driver update, GPU reset), the collector switches to `nvidia-smi` for the rest of its run.

Memory: the collector's working set settles at about 50 MB (it trims itself once after the first sample). NVML adds about 21 MB of private (committed) memory compared with spawning `nvidia-smi` every sample, in exchange for about 2 points of one core and 30 fewer process launches a minute.

`tools/measure-collector.ps1` measures the Windows collector's CPU, memory and child-process spawns.

## Build

Uses the IntelliJ Platform Gradle Plugin 2.x targeting 2026.1+ (build 261+). The Gradle JVM needs JDK 17 or newer (built here with JDK 25 and JDK 27); the JDK 21 compile toolchain is auto-downloaded via Foojay.

`gradle.properties` keeps the Gradle JVM at `-Xmx1g` and compiles Kotlin in-process; a full `test buildPlugin` peaks at about 1.1 GB resident. Raise it only if the build itself runs out of heap.

In IntelliJ: Settings → Build Tools → Gradle → Distribution: **Compatible version** (IntelliJ downloads Gradle ≥ 8.13 itself), Gradle JVM: any installed JDK 17+. Then Sync and run the `buildPlugin` task (Gradle tool window → Tasks → intellij platform).

CLI: `./gradlew --no-daemon test buildPlugin`

`CollectorWindowsTest` runs the real collector four times (about 10 s each) and replays the adapter fixtures in `src/test/resources/adapters` through it 31 times (a few seconds each) when Windows PowerShell is available, on Windows or from WSL; elsewhere it is skipped.

Output: `build/distributions/gpu-monitor-<version>.zip`

## Install

Settings → Plugins → ⚙ → **Install Plugin from Disk…** → select the zip.

First build downloads the IntelliJ Platform SDK (~1 GB), so it takes a while.

## Test in a sandbox IDE

```bash
./gradlew runIde
```
