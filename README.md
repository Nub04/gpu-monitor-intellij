# GPU Monitor (IntelliJ Platform)

Live GPU monitoring plugin for IntelliJ IDEA, PyCharm, WebStorm, Rider, CLion, Android Studio, etc.

- **Status bar widget**: `iGPU 12% · dGPU 34% 61°` — hover for details, click to open the dashboard.
- **Tool window** ("GPU Monitor", bottom): per-GPU cards with utilization sparkline, VRAM/shared memory, temperature, power, core/memory clocks, fan, engine breakdown, plus a per-process GPU usage table.

Covers **integrated GPUs (Intel/AMD) and discrete/external GPUs (NVIDIA/AMD)**.

## Data sources

- **Windows**: bundled `gpu-collector.ps1` (GPU performance counters — all adapters — merged with nvidia-smi for NVIDIA temp/power/clocks/fan).
- **Linux**: nvidia-smi + amdgpu sysfs.
- **macOS**: ioreg (IOAccelerator).

## Build

Uses the IntelliJ Platform Gradle Plugin 2.x targeting 2026.1+ (build 261+). Gradle daemon can run on JDK 17–26; the JDK 21 compile toolchain is auto-downloaded via Foojay.

In IntelliJ: Settings → Build Tools → Gradle → Distribution: **Compatible version** (IntelliJ downloads Gradle ≥ 8.13 itself), Gradle JVM: any installed JDK 17+. Then Sync and run the `buildPlugin` task (Gradle tool window → Tasks → intellij platform).

CLI: `gradle buildPlugin` with Gradle 9.x installed.

Output: `build/distributions/gpu-monitor-0.1.0.zip`

## Install

Settings → Plugins → ⚙ → **Install Plugin from Disk…** → select the zip.

First build downloads the IntelliJ Platform SDK (~1 GB), so it takes a while.

## Test in a sandbox IDE

```bash
./gradlew runIde
```
