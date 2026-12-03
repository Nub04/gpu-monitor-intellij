# Changelog

## 0.1.3

- The plugin lists its repository instead of an email address as the vendor.
- When the reading is cleared, for example after the collector gives up, open status-bar widgets and dashboards are told and stop showing the last reading.
- A collector process that is still running when its output ends is stopped, so it does not linger.
- Built without Kotlin's interface bridge methods, so the IDE's own interface defaults are used.
