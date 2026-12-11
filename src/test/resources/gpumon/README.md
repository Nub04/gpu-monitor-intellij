# gpumon.exe output fixtures

One JSON object per line, as the helper prints them.

- `recorded-host-laptop.jsonl`: recorded from the helper built from `collector/`,
  run for 12 s with `--interval 2000 --rows 15 --processes` on a laptop with an
  Intel iGPU, an NVIDIA laptop GPU and a USB display adapter that DXGI lists
  as a second copy of the iGPU. The first line is the counter-free one gpumon
  prints before its counters are open, and still lists the copy; gpumon hides
  it from the second line on. GPU names, VRAM sizes and every process row
  (names, titles, paths, start times) are replaced with generic values.
- `derived-sandbox-gpupv.jsonl`: written by hand from
  `../adapters/recorded-sandbox-gpupv.json` and gpumon's rules: in Windows
  Sandbox the guest counters only know the Basic Render Driver, so gpumon
  hides none of the three iGPU rows and reads no power state.
- `derived-no-counters.jsonl`: the laptop above on a machine where the GPU
  counter query cannot be opened, so every line is counter-free.
- `derived-runner-no-gpu.jsonl`: a machine with no GPU, such as a CI runner.
- `derived-dxgi-failed.jsonl`: DXGI listed no adapter at all, not even the
  Basic Render Driver; only the diag line shows it.
