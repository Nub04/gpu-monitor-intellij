# Changelog

## 0.2.0

- On Windows the plugin now reads the GPUs with a small bundled helper, `gpumon.exe`, instead of a long-running PowerShell process. Measured on one laptop: 3 MB working set and 0.2 s of CPU in the first minute, against 110 MB and 7 to 8 s for the PowerShell collector. The zip carries the helper for Windows x64 and Windows on Arm.
- The PowerShell collector stays as the fallback. It runs for the rest of the session when the helper is missing, fails its check, cannot be started, or exits before its first reading. The IDE log says which collector runs and why.
- Both collectors are copied into a new private folder under the IDE's temp folder, checked against their SHA-256 and held open before every start, and started by absolute path with their own folder as the working directory. PowerShell is started from System32 by its full path; before, `powershell.exe` was started by name, which Windows also looks up in the IDE's current folder.
- NVIDIA sensors next to the helper come from `nvidia-smi`, under these rules:
  - Only `nvidia-smi` at its install paths is run (`System32`, then `NVIDIA Corporation\NVSMI` under Program Files), never one found through `PATH`.
  - It runs only on samples where the helper reports no NVIDIA GPU in a sleep state (D1 to D3). It queries every NVIDIA GPU, so one sleeping GPU is enough to hold it back.
  - The sensors pause when a GPU is found asleep, or after 30 s without work (under 1 % load) so the GPU can go to sleep.
  - Paused sensors resume when an NVIDIA GPU does work (1 % or more), or when the power state has been unknown for 10 s.
  - They also resume when the GPU has stayed awake for 5 minutes in a row while paused: something else keeps it awake, so the pause gains nothing. No idle pause is then tried for 30 minutes.
  - Without a power state (older Windows, some VMs) the sensors stay on, as before.
  - While a GPU sleeps the widget shows `asleep` for it and no sensor values; while sensors are paused the tooltip and dashboard say so.
- The PowerShell collector loads `nvml.dll` from System32 only, and only when Windows lists an NVIDIA adapter, and looks for `nvidia-smi` at its install paths only.
- The PowerShell collector now exits as soon as the IDE does, also while a driver query is stuck during its start-up.
- Engine names in the dashboard are escaped before they are shown.
- The Gradle wrapper checks the SHA-256 of the Gradle distribution it downloads.
- Licensed under the Apache License 2.0 (`LICENSE`, also in the plugin jar).
- CI builds and smoke-tests the helper on Windows x64 and Windows on Arm, runs the tests on Linux, macOS and Windows x64, starts the helper through the plugin's launch code on both Windows types, and builds the zip.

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
