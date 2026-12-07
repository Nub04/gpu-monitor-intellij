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

Sampling runs only while a status-bar widget or dashboard exists (an open project), and stops a minute after the last project closes. On Linux the per-process table costs a second `nvidia-smi` call per sample; it is made only while the dashboard is on screen.

A collector that has printed nothing 60 s after starting (30 s for the helper) is ended. If the collector keeps crashing (9 runs in a row that each lasted under 5 minutes), the plugin stops restarting it until every project has been closed and one is opened again.

## Windows collectors

**The helper first.** `gpumon.exe` is a small native program (Native AOT, about 1.1 MB, no .NET runtime needed) built from `collector/gpumon.cs`, the same source GPU Monitor for VS Code uses (see `collector/SOURCE.md`). The plugin zip carries one for Windows x64 and one for Windows on Arm and picks the one for the IDE's CPU. It reads the GPU performance counters for all adapters, the adapter list, the per-process table and each GPU's power state. Process detail is switched on and off through its stdin while the dashboard needs it, without a restart, and it exits when its stdin closes.

NVIDIA temperature, power, clocks and fan come from `nvidia-smi`, run from its install paths only (`System32`, then `NVIDIA Corporation\NVSMI` under Program Files; never through `PATH`), and only while the helper reports that no NVIDIA GPU is asleep, so the plugin does not wake a sleeping GPU. While it sleeps, the widget shows `asleep` for it and no sensor values. The rules are listed in the changelog for 0.2.0.

**PowerShell as fallback.** If the helper is missing for this CPU, fails its check, cannot be started (for example blocked by Smart App Control or AppLocker), or exits before its first reading, the plugin runs `gpu-collector.ps1` in one long-running `powershell.exe` for the rest of the IDE session and does not try the helper again. The IDE log (Help → Show Log) has a `GPU collector:` line that says which collector runs and why. The script reads the same counters and NVIDIA sensors through `nvml.dll`, loaded from System32 only and only when Windows lists an NVIDIA adapter. It lists only real GPUs: software and display-only adapters (Basic Render, Basic Display, Remote Display, Hyper-V Video, USB and other indirect-display adapters) are left out by their kernel adapter type, and a GPU that DXGI reports more than once is listed once. GPU-PV adapters in a VM or Windows Sandbox are kept. When no GPU is left, the widget says `GPU: none found`.

**What the hash check is.** Each collector is copied once per IDE session into a new folder with a random name under the IDE's temp folder, and that folder holds nothing else. Before every start the plugin opens the copy so that no other program can write, rename or delete it while it is open, computes its SHA-256 through that handle, and compares it with the value compiled into the plugin (for the helper) or with the plugin's own copy (for the script). The handle stays open until the process has exited. A copy that was changed after it was written, or a folder that gained another file (Windows loads some libraries from a program's own folder first), is refused. Both programs are started by absolute path with their own folder as the working directory, never by a bare name that Windows would look up in the IDE's current folder first.

**What it is not.** It is not a code signature, and the helper is not signed. It does not protect against a program running as your user account, which can change the plugin itself, the expected hash included, or against an administrator. It checks that the file that runs is the file the plugin shipped, nothing more.

Measured on a Windows laptop with an Intel iGPU and an NVIDIA GPU:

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

To bundle helpers in a local build, put them at `helpers/win-x64/gpumon.exe` and `helpers/win-arm64/gpumon.exe` (or pass `-PgpumonHelpers=<folder>`). Without them the build works and the plugin uses the PowerShell collector. `RealHelperTest` starts a bundled helper through the plugin's launch code on Windows or from WSL; `./gradlew realHelperTest` runs it alone as plain JUnit, which is how CI runs it on Windows on Arm, where the IntelliJ Platform test task does not start. CI (`.github/workflows/ci.yml`) builds both helpers from `collector/` and the release zip.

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
