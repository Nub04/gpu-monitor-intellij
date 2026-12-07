# Where the helper source comes from

`gpumon.cs` and `gpumon.csproj` in this folder are unchanged copies of
`media/gpumon.cs` and `media/gpumon.csproj` from GPU Monitor for VS Code
(https://github.com/Nub04/gpu-monitor), taken at commit
`c1848096692494a743bd815ce0a9137124cdd0f8` on its `build/0.4.0` branch. Both
files were last changed there in commit
`45082bb74167be5c1e08fdd0b09c4af08890a636`.

The release build (`.github/workflows/ci.yml`) compiles them into `gpumon.exe`
for win-x64 and win-arm64 as Native AOT programs, and the plugin bundles those.

Do not edit the copies here. Change the files in GPU Monitor for VS Code, copy
them again, and update the commit above and the SHA-256 values below in the
same change. `CollectorSourceTest` fails while a copy and its value differ.

| File | SHA-256 |
|---|---|
| gpumon.cs | 3906c5c9fa0c38da00127f76f83e305bb3ee0365a0ec43d931b25c167307d7d9 |
| gpumon.csproj | 804e139a875987547c29bfb92f6f9a309997e7867d04b38bc39dc039c9d85d20 |
