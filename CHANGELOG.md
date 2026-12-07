# Changelog

## 0.2.0

- On Windows the plugin now reads the GPUs with a small bundled helper, `gpumon.exe`, instead of a long-running PowerShell process. Measured on one laptop: 3 MB working set and 0.2 s of CPU in the first minute for `gpumon.exe` alone, against 110 MB and 7 to 8 s for the PowerShell collector, which reads the NVIDIA sensors itself. Not counted for the helper: the `nvidia-smi` the plugin runs next to it while NVIDIA sensors are read. The zip carries the helper for Windows x64 and Windows on Arm.
- The PowerShell collector stays as the fallback. It runs for the rest of the session when the helper is missing, fails its check, cannot be started, ends or stalls before its first counter reading, or finds no display adapter through DXGI (PowerShell can still read them from WMI). The IDE log says which collector runs and why. It still reads the NVIDIA sensors on every sample, so while it runs it keeps the NVIDIA GPU awake, as before.
- The helper counts as working only once its first line with counter data arrives (its first line has the adapter list only). It must send its first line within 30 s and its first counter reading within 30 s more, or two sample intervals if longer; otherwise it is ended and the PowerShell collector starts in the same launch, without retries of the helper. A limit that fires more than 5 s late, after the computer slept, waits once more.
- With the helper the plugin lists the same GPUs as the PowerShell collector, in the same order, under the same keys and with the same state, on 17 of the 20 adapter cases in the tests where the helper keeps running; the tests compare every reading. The helper path lists only the adapters the GPU counters know, or each name once when they know none, so the copies Windows Sandbox shows of an NVIDIA GPU are not listed as more GPUs. In two more cases DXGI lists nothing and PowerShell takes over. The three other cases need data the helper does not print (see the README).
- Both collectors are copied into a new private folder under the IDE's temp folder, checked against their SHA-256 and held open before every start, and started by absolute path with their own folder as the working directory. The folder is its owner's alone (on Windows a single access entry for the folder's owner, which is the current user, or Administrators when the IDE runs elevated, and nothing inherited; elsewhere 0700), checked before every start. PowerShell is started from System32 by its full path; before, `powershell.exe` was started by name, which Windows also looks up in the IDE's current folder.
- NVIDIA sensors next to the helper come from `nvidia-smi`, under a rule meant to keep the plugin's own reads from keeping the GPU awake for long:
  - Only `nvidia-smi` at its install paths is run (`System32`, then `NVIDIA Corporation\NVSMI` under Program Files), never one found through `PATH`.
  - It is started only on samples where the helper reports no NVIDIA GPU in a sleep state (D1 to D3). It queries every NVIDIA GPU, so one sleeping GPU is enough to hold it back.
  - The sensors pause when a GPU is found asleep, or after 30 s without work (under 1 % load), also when there is no power state. A sleep state read in the first 10 s after `nvidia-smi` starts, when the power state is not reliable, does not stop it; after that it does, also while the GPU works.
  - Two identical NVIDIA cards get no power state from the helper, so for them the sensors follow the load only.
  - Paused sensors resume when an NVIDIA GPU does work (1 % or more). On AC power, or when Windows does not say whether it runs on battery, they also resume for 5 minutes when the GPU has stayed awake for 5 minutes in a row while paused, because another program keeps it awake; the idle pause then applies again. On battery they are read only while the GPU works.
  - So after another program that kept the GPU awake ends, the plugin's reads keep it awake for at most about 5 minutes plus the GPU's own sleep delay longer than it would have stayed awake (306, 326 and 356 s in the tests for sleep delays of 10, 30 and 60 s). With no other program they read it for the first 30 s only.
  - If the monitor's own `nvidia-smi` polling shows as 1 % load or more in the counters, the idle pause never applies. The README lists this and the other known limits.
  - While a GPU sleeps the widget shows `asleep` for it and no sensor values; while sensors are paused the tooltip and dashboard say so.
- The PowerShell collector loads `nvml.dll` from System32 only, and only when Windows lists an NVIDIA adapter, and looks for `nvidia-smi` at its install paths only.
- The PowerShell collector now exits as soon as the IDE does, also while a driver query is stuck during its start-up.
- On Linux and macOS, `nvidia-smi` and `ioreg` are started by absolute path from a fixed list (`/usr/bin`, WSL's `/usr/lib/wsl/lib`, `/usr/local/nvidia/bin`, `/run/current-system/sw/bin`; `/usr/sbin/ioreg`), never through `PATH`. When none exists the sensors are absent.
- Closing the IDE or unloading the plugin no longer waits for the collector to end: nothing new starts, every task the plugin put on the IDE's scheduler is cancelled, and the collector is ended and its copy removed on a background thread. No thread the plugin started outlives the collector it served.
- Engine names in the dashboard are escaped before they are shown.
- The Gradle wrapper checks the SHA-256 of the Gradle distribution it downloads.
- Licensed under the Apache License 2.0 (`LICENSE`, also in the plugin jar).
- CI builds and smoke-tests the helper on Windows x64 and Windows on Arm, records each build in a `BUILDINFO-<rid>.txt` (commit, ref, run, runner image, SDK, linker, NuGet packages with SHA-512), runs the tests on Linux, macOS and Windows x64 with every test's result in the log, starts the helper through the plugin's launch code on both Windows types, runs the plugin verifier against IntelliJ IDEA 2026.1 and 2026.3.1, and builds the zip with `-PrequireHelpers`, which fails without both helpers. The artifact is named after the commit and holds the zip, the BUILDINFO files and `SHA256SUMS`, which starts with the commit and ref.

## 0.1.4

- On Windows, only real GPUs are listed. Software and display-only adapters (Basic Render, Basic Display, Remote Display, Hyper-V Video, USB display adapters) are left out, and a GPU that Windows reports more than once is listed once. In Windows Sandbox the widget showed four GPUs for a machine with two.
- GPUs passed through to a VM or Windows Sandbox (GPU-PV) are still listed.
- When Windows does not say what kind of adapter a row is (the query fails, returns nothing usable, or hangs), no adapter is dropped for that reason. Look-alike entries are then told apart by the device count Windows reports and by which ones have GPU activity, so the real GPU is kept, and two identical GPUs are both listed.
- A collector that prints nothing within 60 s of starting is restarted, instead of leaving the widget on "n/a".
- On Windows, when no GPU is found, the widget says "GPU: none found" and the dashboard explains why, instead of showing "n/a" or nothing.
- If the collector cannot read the list of display adapters at all, the widget says "GPU: n/a (could not read adapters)" rather than "none found".

## 0.1.3

- The plugin lists its repository instead of an email address as the vendor.
- When the reading is cleared, for example after the collector gives up, open status-bar widgets and dashboards are told and stop showing the last reading.
- A collector process that is still running when its output ends is stopped, so it does not linger.
- Built without Kotlin's interface bridge methods, so the IDE's own interface defaults are used.
