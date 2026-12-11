# Samsung Xclipse on Exynos: the compile that does not finish

Samsung's Exynos phones carry two kinds of GPU: AMD's Xclipse (Exynos 2200's 920, 2400's
940, 2500's 950) and ARM Mali (the 990's G77, the 2100's G78, the 1280/1380's G68). This
note is about the Xclipse half; the Mali half is under the floor exactly as other Mali
GPUs are (KNOWN-ISSUES.md: CPU rendering on a phone, the small floor only for a watch),
and nothing here changes that.

## The device opens

iOS draws on Xclipse already in the sense that matters first: the host opens the device
and listens (the probe log of #683: `gpu-host: listening`), the Home Screen runs
(#145, about 100 fps in v0.3), and the driver is over metal2vulkan's floor — it lists
`VK_EXT_robustness2` in every report. What it does not list is
`VK_KHR_maintenance8`: checked on vulkan.gpuinfo.org on 2026-12-11, none of the Android
reports of the Xclipse 920 (22), 940 (49) or 950 (7) lists it, where the same reports
all list `VK_KHR_swapchain`. `maintenance8` is the feature that lets a shader sample a
texture at an offset computed at run time (floor.rs, `Maintenance8`).

## The freeze (#554, #597, #464)

On v0.4 and v0.5 the screen froze seconds after the Home Screen on Exynos 2400 and 2500
phones, and on an Exynos 2200 one iOS was laggy throughout. The logs agree with each
other and with the Turnip freeze of [adreno-740-turnip.md](adreno-740-turnip.md):

- `cameracaptured` makes pipeline-create calls (selector `0x105`, type 526 =
  `RGFX_CMD_COMPUTE_PIPELINE_CREATE`) at about 900 a second, and two of its pipelines
  are refused by the translator — `fragmentTransformY` (colour attachment format 588,
  `MTLPixelFormatR10Unorm_PACKED`) and `StyleEngine::Apply`
  (`ArgumentBufferTextures`). Those two refusals are the translator's on every device
  (the Adreno 740's log of #484 has them too); they are not the freeze.
- `backboardd` and the widget posters then spend seconds to tens of seconds in
  WaitCompletions (`0x107`) while the GPU itself does milliseconds of work in the same
  windows, single `0x105` calls block for tens of seconds, and MercuryPosterEx clients
  time out, die and respawn. By v0.3 — before `cameracaptured` drew on the GPU at all —
  the same phone reached the Home Screen at full frame rate (#145, #554).

The mechanism is the Turnip one, inferred from those logs rather than measured on a
Samsung driver: without `maintenance8`, metal2vulkan turns each sample at a computed
offset into a switch over the offset's values, and `cameracaptured` compiles kernels
with such samples inside loops at boot. On Mesa that form never finished compiling
(`nir_opt_peephole_select`, still running after five minutes), and the four kernels
that did not end held all four compile seats, so no other process got a pipeline
compiled and nothing was drawn (adreno-740-turnip.md). On Xclipse the same seats are
held by the same kernels: the calls that wait on a compile (a fill's reflection, a
queue's completions) stretch to tens of seconds while the GPU sits idle. What is
measured on Samsung's driver is only the consequence, not the compiler's insides.

## The bound: a helper's time cap on Android

A stage's compile past the bound runs in a helper process under caps
(`reims-vgpu`, `os::compile_helper::Limits`): at most 3 GiB and ten minutes of wall
time. Ten minutes is a desktop's patience; on a phone it is the freeze above, held seat
by seat. The longest compile that ended on a phone driver measured anywhere was 0.45 s
(Turnip without the extension filter, adreno-740-turnip.md), and legitimate compiles
are cached across boots.

`gpu/patches/reims-vgpu/0014` therefore gives an Android helper thirty seconds
(`rt_platform::stage::helper_limits`, the time cap only; the memory cap and the desktop
caps are unchanged). A fill past it is killed and recorded as a time breach
(`StageBreach::Time`): its stage's makes refuse in their place in that device's life
(persistently after a second life met it), the seat is freed for other clients' fills,
and the kernels that compile as the switch form are refused the way the translator's
own gaps are — per pipeline, with the rest of the system drawing. A compile that ends
inside thirty seconds is untouched.

## Turnip is not tried where KGSL is not

The package also carries Turnip, and the app tried it on every device's below-floor
driver before falling back to the CPU. Turnip is freedreno on KGSL (`-Dfreedreno-kmds=kgsl`
in `scripts/build-gpu.sh`), Qualcomm's kernel driver: on an Exynos there is no KGSL for
it to open, so the attempt could only fail. `Gpu.drivers` now tries Turnip only where
KGSL's node is there or the SoC's maker (`ro.soc.manufacturer`) is Qualcomm's, and as
before where neither can be read.

## What remains

- `cameracaptured`'s two refused pipelines (format 588, argument-buffer textures) are
  translator gaps on every device, Xclipse included (#484). Its other kernels that
  sample at computed offsets are refused as time breaches on Xclipse instead of
  finishing: camera preview there has no GPU path until the translator or Samsung's
  driver gives the offset its own form.
- Mali on Exynos (G68 in the 1280/1380, G78 in the 2100) is below the phone floor as
  other Mali is (#28), and the older Exynos kernels (the 990's Linux 4.19, the 2100's
  5.4) still fail the kernel check: neither is a GPU question.
