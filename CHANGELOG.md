# Changelog

## 0.1.4

- On Windows, only real GPUs are listed. Software and display-only adapters (Basic Render, Basic Display, Remote Display, Hyper-V Video, USB display adapters) are left out, and a GPU that Windows reports more than once is listed once. In Windows Sandbox the widget showed four GPUs for a machine with two.
- GPUs passed through to a VM or Windows Sandbox (GPU-PV) are still listed.
- On Windows, when no GPU is found, the widget says "GPU: none found" and the dashboard explains why, instead of showing "n/a" or nothing.

## 0.1.3

- The plugin lists its repository instead of an email address as the vendor.
- When the reading is cleared, for example after the collector gives up, open status-bar widgets and dashboards are told and stop showing the last reading.
- A collector process that is still running when its output ends is stopped, so it does not linger.
- Built without Kotlin's interface bridge methods, so the IDE's own interface defaults are used.
