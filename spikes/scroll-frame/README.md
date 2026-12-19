# Earlier frames during UIKit drags

This opt-in experiment runs in selected iPhone guest processes on 24B156.
It changes private Objective-C methods in memory. The APK build leaves it
out. It needs no firmware or shared cache changes.

## Try it

Use a test installation with a debuggable app and a working iPhone guest.
On a Mac with Xcode, set `ANDROID_SERIAL` to select the device. From the
repository root, build and stage the signed guest library.

```sh
spikes/scroll-frame/build.sh
(
  export IDROID_TARGET=app
  . scripts/device.sh
  dput build/scroll-frame/idroid-scroll-frame.dylib "$D/root/usr/libexec/idroid-scroll-frame.dylib"
)
```

Save the app's [boot arguments](../../docs/development.md#configuring-and-inspecting-the-apps-boot)
before editing `files/ikernel.args`. For a boot without an existing
`--only` or `DYLD_INSERT_LIBRARIES` override, append these four lines
and restart the guest.

```text
--only
SpringBoard,Preferences
--guest-env
DYLD_INSERT_LIBRARIES=/usr/libexec/idroid-scroll-frame.dylib
```

This selects the Home Screen and Settings. To test a different UIKit
app, replace the second line with its executable name. Keep the
`--only` filter. Without it the library would load in daemons too.

For one test boot, restore the original arguments once Home appears.
Leave the library on disk for the rest of that boot, including any app
relaunches. The next full guest restart disables it. You can then remove
the staged file.

## How it works

On this guest, UIKit's model time, completion deadline and estimated
presentation time are normally one refresh period apart. The compositor
can receive a scroll update before model time and still wait until the
deadline to use it. With enough time to do the work, targeting model time
instead saves roughly one period of waiting.

* After UIKit handles a pan, a passive `UIUpdateLink` follows the first
  actively dragged `UIScrollView` in its window. The pan recognizer
  distinguishes a drag from the snap after a cancellation, when
  `isDragging` can still be true. The link requests no extra frames.
* Core Animation starts the frame before UIKit identifies the update.
  The plan checks the frame times, both commit setters and the time from
  event dispatch through the UIKit flush. It needs two consecutive
  complete updates with a quarter of that window to spare before it can
  advance the next frame. A gap, cadence change or incomplete update
  requires new observations.
* A DisplayLink can request a wake at model time itself. If that request
  coincided with late event dispatch, subsequent matching requests for
  the same display and deadline use UIKit's default early wake. This can
  happen before the first advance. The plan also tracks expensive flushes
  and can request up to another eighth of a period of preparation time.
  Waking sooner can mean using a slightly older input sample.
* The frame start, update deadline and commit time move together. A
  nested transaction isolates the DisplayLink callbacks' automatic
  commit constraint. UIKit still flushes the outer transaction. Three
  consecutive misses suspend advancement until healthy updates have
  accumulated a period of spare time. Input timestamps, IPC and GPU
  synchronization are unchanged.
* Only SpringBoard installs the optional widget hooks. Home can tear
  down a widget scene at the page edge and recreate it on reversal.
  During an advanced drag the library defers that transition for up to
  eight offscreen widgets within half a screen of the edge. It releases
  them when they leave that region or the pan ends.

## Limits and checks

The policy uses the observed update period and work on the current drag.
It has no phone, GPU or refresh-rate table. The private method signatures
are checked at installation, but their meaning can change across guest
builds. Only the iPhone guest on 24B156 has been tested.

The prediction affects every animation in that main-thread transaction.
A change during the current update can invalidate the prediction after
the frame has already started. Custom rendering loops and scrolling paths
that bypass the UIKit pan handler are outside this experiment.

* Compare Home page drags and a Settings list drag at the same measured
  refresh rate. Reverse near a widget boundary and check for missing
  icons or stale widgets. Release, cancel, start a new pan and switch apps.
  Check that the snap and unrelated animations resume normal timing.
* Compare direction changes in the picture and the count of long
  presentation intervals alongside input-to-SwapEnd latency. Count all
  intervals of at least 1.5 actual periods, including small reversals.
  Screen recording timestamps alone cannot establish layer frame pacing.

The standalone timing checks require only a C11 compiler.

```sh
mkdir -p build/scroll-frame
cc -std=c11 -Wall -Wextra -Werror -pedantic spikes/scroll-frame/test.c -lm -o build/scroll-frame/test
build/scroll-frame/test
```
