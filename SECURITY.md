# Security policy

## Supported versions

Only the latest release gets security fixes. Releases are listed at https://github.com/Nub04/gpu-monitor-intellij/releases.

## Reporting a vulnerability

Please report it privately, not in a public issue. On GitHub, open this repository's Security tab and choose "Report a vulnerability". Include the version of the plugin, your IDE version and operating system, and the steps or the file that cause the problem. A fix goes into a new release, and the changelog says what was fixed.

## What counts

It starts helper processes on your machine: a PowerShell collector script on Windows and `nvidia-smi`. A way to make it run another program or start one without being asked, or to hang or crash the IDE, is a vulnerability.
