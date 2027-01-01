# Fish Tycoon's black screen: interpolated output attributes

Fish Tycoon (an OpenGL ES app, `com.ldw.fishtycoon` 1.3.2) starts on the OnePlus PKR110
(Android 15): iOS's launchd logs `Successfully spawned Fish Tycoon`, the process lives at about
500 MB RSS and nothing is drawn below iDroid's top bar. No crash, no exit. Its render pipeline is
never created: `metal2vulkan` refuses the pipeline's AIR metadata and the app draws nothing.

## What the host log says

`/data/data/dev.idroid.panel/files/gpu-host.log` holds the first refusal as

```
2027-01-01T05:04:55.196425Z reims-vgpu: newRenderPipelineStateWithDescriptor:error::
metal2vulkan-runtime refused it (the translator refused it:
InvalidInput(InputError { kind: Abi(UnknownKey), at: Metadata { entry: Some(_), arg: None, key: Some(_) }, saw: None }));
the first of Translation-InvalidInput (rt-refused-translation);
vertex 19fec4d805ad26ed.metallib #0 #main, fragment 0caf08f0fb7c8406.metallib #0 #main
```

followed by 64 `gpu-host: pipeline refused: client 22895 Fish Tycoon, render pipeline #main:
status 1` lines (the log's cap; `status 1` is `RGFX_PIPELINE_REFUSED`). Every refusal in that run
belongs to Fish Tycoon, while SpringBoard and the other system processes keep drawing.
`pipeline_refused()` in `gpu/host/gpu-host.cpp` describes the outcome: what draws with the
pipeline stays blank or garbled.

## The key the GL translator adds

Fish Tycoon links `OpenGLES.framework`, `OpenAL.framework` and `QuartzCore.framework`, and iOS
runs its GL through GL-on-Metal: `AppleMetalGLRenderer.bundle/default.metallib` translates the
GLES calls into Metal (`/proc/<pid>/maps` shows that bundle, `reims-graphics.bundle` and
`memfd:reims-vgpu` in the process). The Metal pipeline descriptor then goes through
`reims-graphics.bundle` and `gpu-host` into `metal2vulkan`'s translator, which reads the AIR
metadata and refuses an attribute key it does not accept. The key it lacks is the interpolation
one, `air.perspective`, which the GL translator puts on output attributes.

In `crates/metal2vulkan-air/src/abi/args.rs` the output attribute keys are an allow list: the
simple branch allowed `Shared` only, the position branch `Invariant` and `Shared`:

```rust
let simple = |meter: &mut Meter, role: OutputRole| -> Result<OutputRole, Error> {
    a.allow(meter, site, &[&[Key::Shared]])?;
```

No other key on these attributes was accepted, so a pipeline whose output attributes carry the
interpolation key is refused before any SPIR-V is written.

## The change

`gpu/patches/metal2vulkan/AIR-accept-the-interpolation-key-on-output-attribute.patch` allows
`INTERPOLATION` in both lists:

- the simple branch: `&[&[Key::Shared], INTERPOLATION]`
- the position branch: `&[&[Key::Invariant, Key::Shared], INTERPOLATION]`

That is the whole patch: one file, six lines added and two removed. With the library built from
this tree (see [gpu/README.md](../../gpu/README.md)) and its `libreims_vgpu.so` put into iDroid's
APK, the pipeline is created and the title screen (Play / Options / Trophy / Help / Start Over)
draws; a screenshot four seconds later shows the same screen still drawing, and Play reaches the
game's `CLICK ANYWHERE TO CONTINUE` animation. In the new `gpu-host.log` `pipeline refused`
appears 0 times, the frame hint reports `30 frames in 1.01 s took 2.1 ms ... against 6.25 ms;
40 threads` and the display `31 frames ... 0 dropped`.

## Check on a device

1. Install iDroid with the patched library (rebuild `build/gpu` and `build/apk`, or replace
   `lib/arm64-v8a/libreims_vgpu.so` in the APK), import `FishTycoon.ipa` through iDroid's
   installer, and start Fish Tycoon from the home screen.
2. `adb exec-out run-as dev.idroid.panel cat files/gpu-host.log` should contain no
   `pipeline refused` line. Before the patch it holds 64 `status 1` lines for Fish Tycoon and the
   `Abi(UnknownKey)` line above.
3. Take a screenshot of the title screen, one a few seconds later, and one after Play. Before the
   patch all three show the black screen below iDroid's top bar.