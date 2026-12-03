# GPU Monitor (IntelliJ Platform)

Live GPU monitoring plugin for IntelliJ IDEA, PyCharm, WebStorm, Rider, CLion, Android Studio, etc.

- **Status bar widget**: `iGPU 12% · dGPU 34% 61°` — hover for details, click to open the dashboard.
- **Tool window** ("GPU Monitor", bottom): per-GPU cards with utilization sparkline, VRAM/shared memory, temperature, power, core/memory clocks, fan, engine breakdown, plus a per-process GPU usage table.

Covers **integrated GPUs (Intel/AMD) and discrete/external GPUs (NVIDIA/AMD)**.

## Data sources

- **Windows**: bundled `gpu-collector.ps1` (GPU performance counters — all adapters — merged with NVML for NVIDIA temp/power/clocks/fan; nvidia-smi only if `nvml.dll` cannot be loaded). One long-running `powershell.exe` at below-normal priority.
- **Linux**: nvidia-smi + amdgpu sysfs.
- **macOS**: ioreg (IOAccelerator).

Sampling runs only while a status-bar widget or dashboard is open, and stops a minute after the last one closes.

`tools/measure-collector.ps1` measures the Windows collector's CPU, memory and child-process spawns.

## Build

Uses the IntelliJ Platform Gradle Plugin 2.x targeting 2026.1+ (build 261+). Gradle 9.6 runs on JDK 17–25 (JDK 27 is too new for it); the JDK 21 compile toolchain is auto-downloaded via Foojay.

`gradle.properties` keeps the Gradle JVM at `-Xmx1g` and compiles Kotlin in-process; a full `test buildPlugin` peaks at about 1.1 GB resident. Raise it only if the build itself runs out of heap.

In IntelliJ: Settings → Build Tools → Gradle → Distribution: **Compatible version** (IntelliJ downloads Gradle ≥ 8.13 itself), Gradle JVM: any installed JDK 17+. Then Sync and run the `buildPlugin` task (Gradle tool window → Tasks → intellij platform).

CLI: `./gradlew --no-daemon test buildPlugin`

Output: `build/distributions/gpu-monitor-<version>.zip`

## Install

Settings → Plugins → ⚙ → **Install Plugin from Disk…** → select the zip.

First build downloads the IntelliJ Platform SDK (~1 GB), so it takes a while.

## Test in a sandbox IDE

```bash
./gradlew runIde
```
