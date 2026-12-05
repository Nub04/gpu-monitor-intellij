# Changelog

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
