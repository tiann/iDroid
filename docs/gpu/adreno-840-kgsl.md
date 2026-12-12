# Adreno 840 on KGSL

The Xiaomi 25098PN5AC (SM8850, Android 17, OS4.0.8.0.XBLCNXM) uses the bundled Turnip
profile when the APK contains the patched ICD. The build records this capability under
`assets/gpu-profiles/a840`. The app requests the profile and Mesa checks the GPU name
from its device table. Both firmware and package changes invalidate the cached driver choice.

## Display layout

The standalone ICD selected Mesa's fallback gralloc. For the 1170 × 2532 display buffer
it returned a pixel stride of 1216 and `DRM_FORMAT_MOD_INVALID`. The original default
tiled layout produced horizontal stripes, including with UBWC disabled. The display
reader requests CPU-read usage on its RGBA queue, and Turnip respects the linear pitch
when that usage is present and the native buffer has no explicit modifier. On the phone
this changed the usage from `0xb00` to `0xb03` and produced a legible Home Screen and
Settings list. SurfaceFlinger receives the same hardware buffer and acquire fence.
Eligible private render targets keep UBWC.

## Completion waits

The Metal completion thread waits for any of several Vulkan timeline values, including
one that can be signaled from the CPU. Turnip on KGSL implements timelines with binary
points. Without a multi-wait callback Mesa repeatedly probes each timeline with zero
timeout. Waiting for the first GPU fence alone would stall when a different timeline
was signaled first.

The profile polls exported KGSL sync files and a private eventfd. A waiter registers
future values under each timeline's mutex. Installing a GPU point or signaling a host
value wakes each eligible waiter so it can recheck the values and acquire newly available
fences. Absolute deadlines survive interruptions. Zero-time queries return immediately
when the requested point has not been submitted.

Two 12-second scripted Home Screen gestures were traced with Perfetto. The usable
scheduler windows were 11.77 s before and 15.95 s after the change. Normalized to each
window, the main completion thread went from 25,115 to 429 runs per second and from
32.53% to 2.93% of one CPU. In separate 120-second Home Screen runs its wait change
took the 99th-percentile displayed interval from 33.24 to 24.94 ms. Average throughput
was 105.69 and 104.62 FPS respectively.

Forcing the translator onto input attachments for this device was also tried. The
60-second Home Screen run fell to 68.06 FPS. The shipped profile retains the attachment
feedback loop extension. A 120-second vertical drag in Settings on the build with the timeline wait change
averaged 113.86 FPS with a 16.63 ms 99th percentile. The display figures count actual
present timestamps from the iDroid SurfaceFlinger layer within the finger-down interval.


On the same APK with diagnostic logging disabled, the system driver averaged
94.50 FPS on the two-minute Home Screen gesture (P99 72.05 ms), and the
A840 profile averaged 104.62 FPS (P99 24.94 ms). Battery temperature was
37.6–38.4 °C in the system run and 34.2–36.0 °C in the custom run.

## Changes since the phone measurement

In the recorded Turnip trace, 36,225 render passes accounted for 6,006 ms. The
driver attributed 99.9% of their aggregate time to passes forced to system memory
because attachment feedback might involve a sampled texture. The six-draw
1170 × 2532 pass alone accounted for 29.7% and averaged 1.03 ms per occurrence.

Turnip sends small submit dependency lists directly to KGSL. It keeps the newest
timestamp of each GPU context and preserves fence ownership until the ioctl returns.
Signal-only submissions still build an owned dependency. Dynamic rendering with
attachment-only layouts can use GMEM when the pipeline permits it. The Metal
translator sets attachment feedback per draw on devices that expose dynamic
feedback state. Ambiguous aliasing and indirect accesses take the conservative path.

The translator also reuses physical image capability answers for identical queries and
tracks allocation-pool changes so that taking a subrange of a live block need not
schedule the block maker. A 12-second phone trace had 17,866 physical image queries.
In nine alternating release-build runs on a reference Vulkan device, the median
caller time went from 88 to 43 ns per query and from 957 to 266 ns per shared 4 KiB
take/release pair. Seven separate runs with 7,680 pairs inside an already live block
had a median of 3,333 block-maker schedules on the previous code and zero on the new code.

ikernel indexes timers by deadline and read/write/socket registrations by file
descriptor. With 8,192 unrelated registrations, the five-run median time to close a
descriptor in the Android arm64 test binary under QEMU fell from 30.71 to 0.70 µs.
The new input stream preserves contact timestamps and order across packet boundaries.
The display bridge reuses held-buffer slots, wakes the thread waiting for the matching
draw, and keeps Android buffer and release fences through the handoff.

The Metal runtime suite ran in independent processes on a reference Lavapipe build
from the pinned Mesa tree with Khronos validation 1.4.363 available. Of 1,128
entries, 1,122 passed and five were marked ignored. The remaining source-policy
test reports the same ten driver-identity and diagnostic
environment checks as the previous revision. A separate reference build wired the
KGSL timeline wait callback into the device. It completed 100 runs of concurrent
signals, counter queries, interrupted waits, and sync-file import/export with a
transfer readback. An arm64 executable exercised Turnip's dependency packing on
one million randomized lists including repeated contexts and timestamp rollover.
The ikernel timer-queue stress test ran under AddressSanitizer and
UndefinedBehaviorSanitizer for 7,200 seconds. All 91,579 consecutive seeds matched
the ordered-set reference over 22,894,750,000 randomized operations.

## Where the Home Screen waited

A 12-second Home Screen trace on the earlier Turnip build contained 912 consecutive
window submit intervals. In all 198 intervals longer than 12.5 ms, the longest stage
was between returning from the previous Vulkan present and entering the next acquire.
In those gaps the window thread spent 5,801 ms asleep, 13.5 ms runnable and 10.6 ms
running. Perfetto reported one discarded chunk, eight skipped scheduling switches
and five skipped wakeups. These times describe the CPU window thread; a sleeping
thread can be waiting on upstream GPU work as well as a new swap.

| Window stage | Median (ms) | P99 (ms) |
| --- | ---: | ---: |
| Previous present return to acquire entry | 8.103 | 98.523 |
| Acquire call | 0.034 | 0.102 |
| Acquire return to present entry | 0.273 | 1.167 |
| Present call | 0.165 | 1.235 |

In the same 198 intervals the window had a recorded scheduler wake before acquire.
For 158, the uninterrupted chain ran from `kgsl-events` through the Metal completion
thread, the reims runtime, two host threads and two graphics workers. The time from
that KGSL wake to acquire was 0.625 ms median and 2.903 ms P99 on those 158 intervals.
The trace does not identify what delayed the original completion. To reproduce the
walk, add `--wake-chain` to the trace reader. It matches waker thread-state IDs and
stops at missing records, interrupt context, or the preceding frame.

Over the pre-acquire portion of those 198 intervals, the busiest backboardd thread
ran for 1,259 ms and was runnable for another 209 ms. Its median CPU time there
was 5.49 ms, compared with 3.51 ms in the other 714 intervals. It accumulated
over 8.33 ms of CPU time in 43 of the long intervals. The corresponding SpringBoard
thread exceeded 8.33 ms in 47. Threads can overlap. The trace has no guest call
stacks for assigning those times to individual ikernel or iOS functions.

In a separate GPU command trace, 948 single-draw 1170 × 2532 passes on an
uncompressed RGBA8 target took 1,053 ms in aggregate. The driver measured 497 ms
of generic clears within those passes. The trace records neither the source encoder
nor the following draw's pixel coverage, both needed to decide whether a clear can
be elided.

The window sink now supplies the clipped rectangle of its opaque conversion shaders
to the Metal translator. A full draw on a single direct colour attachment can then
discard its previous contents. For a partial draw covering at least half the target,
the translator clears only the exposed borders. A smaller draw retains the hardware
load-op clear. Ordinary guest encoders keep the tile initialization a shader can read
before its first write.

On reference Vulkan, a 1170 × 2532 window was rendered from a 10-bit surface
with plain, table and matrix conversion, and from a scanout with matrix conversion.
Each ran with two previous framebuffer colours. The previous build issued 16
full-target clears. The candidate issued none. Eight draws filled the window and
the other eight cleared a 2 × 2532 border at x = 1168. Full-frame readbacks for
all eight source/layout combinations matched the previous build byte for byte on
both dynamic rendering and render pass objects. A separate first-read test checks
that an ordinary Metal DontCare pass reusing a blue target still reads zero. The
archived phone trace does not attribute its 497 ms of clears to these sink draws.

The scanout colour shader also used to allocate a GPU parameter buffer every
frame for its origin, row stride and first pixel. It now reuses the buffer while
those four words match. A new binding leaves earlier commands' buffers intact.
Across five alternating reference runs per version, the two window layouts each
drew 360 warm frames with three rotating drawables. Parameter allocations fell
from 720 to zero across the two layouts. The median time to record the draw,
excluding submit and completion, went from 311 to 307 µs at full width and from
364 to 274 µs with the two-column border (median of the five run medians).
These times were measured on the Linux host. Of 30 isolated window-sink tests,
29 passed on both builds. The remaining colour-table comparison differed by
one blue-channel level on the reference driver in both builds.

In a separate two-minute Home gesture with ikernel frame logging enabled, SurfaceFlinger
recorded 105.69 FPS. The log covered 13,245 intervals between completed swaps. For
146 of the 147 intervals over 25 ms, waiting for the next SwapEnd took longer than
the work remaining once the swap was available. The longest interval was 126 ms, with
111 ms before the next swap and 15 ms after. Across 118 input log groups, the
longest recorded gap between arriving move samples was 13.4 ms.

The compositor also depends on Mach messages reaching its workloop. For a
receiving Mach-port knote, ikernel now selects a message, dequeues it and checks
the remaining set members under one IPC lock. It writes the message and requested
trailer directly to their final address in the kevent buffer. Each subsequent
message consumes the remaining space, including when filling the buffer forwards.
XNU describes the buffer direction and returned lengths in its
[Mach-port filter](https://github.com/apple-oss-distributions/xnu/blob/main/osfmk/ipc/ipc_pset.c).

In an Android arm64 QEMU benchmark using the real kevent entry point, the ready
sender was the last member in sets of 1, 64 and 512 ports. Each version ran seven
times, draining 1,280 queued messages per combination of set size and message size.
The median time per call fell 27–41% across the nine cases. At 4 KiB the medians
were 8.44 to 6.16 µs for a single member and 11.26 to 7.19 µs for 512 members.
The device trace contains scheduling events without sampled guest call stacks;
the share of on-device frame time attributable to this path remains unmeasured.

Mach port sets now index their nonempty member queues under the shared IPC lock.
Sets of up to 64 members store the ready slots in one word. Larger sets also
summarize nonempty words and groups. The lowest ready slot preserves the existing
receive order when several members have messages. Draining a shared member via
one set also clears its ready bit in every other set.

Seven alternating Android arm64 runs under QEMU measured sending and receiving
a 24-byte message with the sole active port at the end of the set. Median time
per message was 4.97 µs on both builds for one member, 5.66 to 4.74 µs for 512,
and 12.50 to 4.68 µs for 4,097. When all 4,097 ports were queued and then drained,
the median went from 8.42 to 4.41 µs per message. In a separate seven-run test
through the kevent entry point, delivering a 4 KiB message took 6.29 to 6.24 µs
for one member, 7.30 to 6.25 µs for 512, and 14.07 to 6.28 µs for 4,097.
Sixteen differential runs over
1.28 million operations matched the previous implementation's results for
selection, message contents, return codes and readiness after membership changes.

The GPU host used to hold the display mutex across a shared-event import reply. A
ready event for another frame could wait for that unrelated reply. The host now
initializes the listen queue once, serializes imports of the same port, and allows
imports of different ports to overlap. Each timeline wakes its own waiters. A late
IRQ stays associated with its object, and unname drains an admitted control write
before destruction.

In a controlled Android arm64 host test under QEMU, the device withheld one
import reply for 16.67 ms. Reading a previously ready event of another port took
16.858 ms median on the original code and 0.008 ms on the candidate, across 99
reads per version. This measures the contention cost under the injected delay.
The GPU host's ring test also completed 100 runs covering out-of-order replies,
early IRQs, a refused import and its retry, and unname during import.

After preparing the GPU sources, build the standalone ring test with the Android
NDK's arm64 C++ compiler. It runs on Android or with QEMU user-mode on Linux.

```sh
RVG=work/src/reims-vgpu
"$CXX_aarch64_linux_android" -std=c++17 -O2 -pthread -static -ffunction-sections -fdata-sections \
    -Wl,--gc-sections -I"$RVG/crates/reims-vgpu-c/include" -I"$RVG/crates/reims-vgpu-graphics/include" \
    -I"$RVG/guest/kext/src" -Ikernel gpu/tests/display-import.cpp -o build/host/display-import
qemu-aarch64-static build/host/display-import
```

### Control-ring backpressure

A display submitter formerly held the window copy mutex while waiting for space
on the control ring. A copy notice and generic completion records could both block
the IRQ thread behind it. Submissions now serialize separately. The host registers
the copy and sequence before publishing the producer index, then routes replies by
sequence. A delayed refusal can only clear the block for its own sequence.

The Android arm64 regression in `gpu/tests/present-completion.cpp` fills the submit
ring and drives the production IRQ thread. It completed 101 runs with a pending
window copy, an unrelated reply, and late and refused presents. In a separate A/B
under QEMU, each version held the next submission for 16.67 ms. Median time from
injecting the copy and completion records to the ordinary caller returning fell
from 19.466 to 2.988 ms across 101 alternating samples per version. P99 went
from 19.877 to 3.737 ms. These timings describe the injected ring stall.

### Retiring IOSurface writes

The two-minute instrumented Home log contained 13,232 surface retirement calls.
The host used to scan every live surface for each call while holding the surface
mutex. Each queue now tracks its pending surfaces and reuses its list across
frames. A CPU download removes only the writes in its snapshot. Surfaces can be
destroyed and their IDs reused while other queues still have pending writes.

On Android arm64 under QEMU, nine alternating runs timed 4,096 pairs of write
registration and retirement through the host method dispatcher. With one write
pending at a time, the median pair took 16.72 µs before and 16.10 µs after among
32 live surfaces. Among 2,048 it took 36.14 and 18.93 µs. A separate dense test
kept two writes per surface pending at once. At 1,024 surfaces and eight queues
its time per surface went from 16.20 to 15.98 µs. With one queue it went from
15.77 to 15.92 µs. These figures include write registration and retirement.

`gpu/tests/surface-writes.cpp` checks the index against the previous scan with
duplicate and out-of-order writes, surface ID reuse, unrelated queues, and writes
arriving during a CPU download. It builds with the same flags as the import test.

### Contention between host calls and the completion thread

The archived Home Screen diagnostic log counted 38,872 completion waits and
24,418 batch submissions from backboardd. Every method used to acquire the
host-wide mutex on entry and return to count calls in flight. The interrupt
thread also needs that mutex to deliver control replies and inspect queues.
Admission and the in-flight count now share one atomic word per client.
Disconnect closes admission and waits for already admitted calls to drain.

An Android arm64 QEMU benchmark compared the host dispatcher against `8f12fd2`.
With the host mutex free, a write registration followed by retirement took
15.86 µs before and 5.50 µs after (60,000 pairs per run, medians of eleven
alternating runs). With a separate thread holding the host mutex for a
requested 8.33 ms, a pair took 8.45 ms before and 9.85 µs after (41 samples
per run, medians of the run medians). The injected hold models contention;
the phone capture did not measure how long this mutex was held.

### Submitting a batch to the control ring

The host validates each record before it publishes any part of a batch. If a run
fits in the contiguous free space, the producer now reads the consumer index once,
stamps sequence numbers in the connection's receive buffer and copies the run
into the ring in one operation. A run that reaches the ring boundary or catches
the consumer still publishes individual records and wrap padding. A tracked
queue's destruction splits a run at its original position.

The table gives microseconds per SubmitBatch call for 32-byte BUFFER_ESCAPED
records, with a simulated consumer acknowledging each batch. Both binaries were
built at -O2 using the Android NDK. Each number is the median of eleven alternating
runs, with 16,000 measured calls per batch size after two warm-up passes. The
comparison starts at `42ecef8`. The final two columns run directly on the x86-64
development machine. Neither workload executes the commands on a GPU.

| Records per call | arm64/QEMU before | arm64/QEMU after | Native x86-64 before | Native x86-64 after |
| ---: | ---: | ---: | ---: | ---: |
| 1 | 3.491 | 3.457 | 0.0412 | 0.0426 |
| 4 | 5.548 | 3.486 | 0.0478 | 0.0455 |
| 16 | 13.754 | 3.638 | 0.1041 | 0.0690 |
| 64 | 46.395 | 4.216 | 0.3237 | 0.2124 |
| 128 | 89.789 | 4.961 | 0.6178 | 0.4157 |

Build `gpu/tests/submit-batch.cpp` with the display-import test's flags above.
It verifies record contents and sequence numbers, ring and counter wraparound,
a partial publication while the consumer stalls, and a tracked queue destroy
between two ordinary records. An invalid trailing record must leave the queue
and ring untouched. Run the binary with `--bench` for the timing workload.

### Synchronous Mach replies to the compositor

The archived Home log contains 101,142 accelerator methods from backboardd.
Each GPU method uses the IOKit Mach interface. For a synchronous call on an
empty private reply port, ikernel can now copy a simple MIG reply directly
from the service buffer into the caller's buffer. It checks the receive right,
sequence number and context under the IPC lock. Port sets, competing receivers,
readiness hooks, complex replies and short receives use the ordinary queue.
Queued kernel replies also avoid looking up the guest's audit identity.

In a controlled Android arm64 test under QEMU, four calling threads each made
4,096 synchronous requests through the Mach dispatcher for a 52-byte reply.
Across nine alternating runs against `e665e4c`, the median per-call latency
fell from 22.47 to 3.92 µs and P99 from 151.55 to 6.13 µs. With each reply
port in a set, forcing queued delivery, P99 went from 154.55 to 121.06 µs.
With four separate processes sharing the arena and a 4 KiB reply on every
eighth call, P99 went from 152.16 to 6.20 µs. The fixture uses a stand-in
MIG service and the production IPC, allocator and audit lookup.

`tests/host/msgtest.cpp` compares all eight trailer formats with queued replies
and checks FIFO order, port sets, descriptor transfer and audit identities.
The guest benchmark times 20,000 `host_info` calls through the firmware's Mach
client on the native arm64 CI runner.

## Touch and IOSurface contention

The Android phone panel previously queried the GPU layer's frame count on every
touch to decide whether a watch face could be tilted. It also acquired the
canvas lock for each pointer sample's coordinates and to check the boot splash.
The phone now takes one snapshot of the panel bounds per motion event. The
watch still checks the frame count, which the display bridge publishes atomically.
The active splash continues to process touch under the canvas lock.

A desktop JVM fixture ran the panel's touch handler and outgoing stream while a
renderer held the canvas lock for a requested 16.67 ms. It checked both fingers'
historical and current coordinates, phases and timestamps on the wire. Across 150
two-finger MOVE events per version, median handler time fell from 17.725 to
0.020 ms and P99 from 21.386 to 0.342 ms. The timings end at queuing for the writer.

In ikernel, each process looks up its mapped IOSurfaces by ID. Creating or
releasing the last mapping leaves the index accessible to work on other IDs.
Concurrent callers for the same ID share the result of a successful first map.
Fork waits for mapping changes to finish before taking its copy of the index.
The arm64 host regression uses surfaces created in a second process and checks
an allocation failure followed by a retry, concurrent holds, last-reference
release, and a fork requested during a first mapping.

An Android arm64 benchmark under QEMU paused one allocation for a requested
16.67 ms and timed an operation on a different surface. Each row has 69 samples
per version. The fixture uses a shared file for the GPU memory and Linux mmap.

| Concurrent operation | Previous median | Candidate median |
| --- | ---: | ---: |
| Retain, look up and release a mapped surface | 16.967 ms | 0.011 ms |
| First map of a different surface | 16.973 ms | 0.049 ms |

Without an imposed stall, each run performed 32,768 retain/lookup/release cycles
on pseudorandom live IDs. Across seven alternating runs, the median time per
cycle with 1,024 surfaces fell from 10.881 to 7.944 µs. With one surface it
was 7.885 and 7.947 µs. The prior phone capture did not record map counts
or time spent contending for this lock.

## Cost of rearming Mach timers

The per-process timer worker keeps a heap of armed ports. Rearming a port wakes
the worker only when its current wait would miss the new deadline. The shared
IPC lock arbitrates expiration, cancellation and receive-right handoff.

An Android arm64 benchmark under QEMU set up 1, 256 or 4,096 timers with a
deadline five minutes ahead. It then rearmed the timers round-robin 16,000
times, varying the deadline by up to three ticks. The table gives the median
across seven alternating runs against upstream `bb5e85d`. Process CPU time
includes the caller and the worker.

| Armed timers | Upstream time/call | Candidate time/call | Upstream CPU/call | Candidate CPU/call |
| ---: | ---: | ---: | ---: | ---: |
| 1 | 1.03 µs | 0.79 µs | 2.02 µs | 0.79 µs |
| 256 | 2.14 µs | 0.78 µs | 4.17 µs | 0.78 µs |
| 4,096 | 10.87 µs | 0.81 µs | 12.05 µs | 0.81 µs |

## SpringBoard stalls on the packaged driver

Two-minute continuous drags used the panel's actual present timestamps. The
first Home Screen contained Weather and Calendar widgets. Both builds used
the same phone and guest resolution. Battery temperatures differed between runs.

| Package and scene | FPS | P99 interval | Battery temperature (C) |
| --- | ---: | ---: | ---: |
| Previously installed package, first Home Screen | 90.52 | 66.58 ms | 36-37 |
| Live VM region lookup and bounded timeline waits, first Home Screen | 94.88 | 74.85 ms | 38.8-39.5 |
| Same candidate, Settings | 110.14 | 16.64 ms | 38.6-39.3 |

The candidate's Home Screen had 86 intervals longer than 100 ms. Its slowest
full second contained 76 presents. In a separate diagnostic run, all 1,917
MOVE events reached the guest HID queue, with a mean age of 1.56 ms and a
maximum of 5.88 ms. Of a 125 ms present gap, 108 ms elapsed before the guest
submitted the next picture.

A second capture sampled SpringBoard CPU cycles and aligned main-thread stacks
with displayed intervals. ImageIO appeared in 752 of 1,431 main-thread samples
inside the selected stalls and 153 of 5,953 outside them. The stacks include
icon and widget visibility changes, QuartzCore layer copying and synchronous
PNG inflation. A diagnostic run allowing compressed CG images still produced
84 gaps longer than 100 ms. The candidate retains the normal compression setting.

The profile also exposed VM region queries parsing earlier mappings. The guest
kernel now shares one live mapping reader between Mach region queries and
memory objects. On this phone the app UID receives EACCES for PROCMAP_QUERY,
so it uses the text fallback. In a controlled workload with 6,144 mapped pages,
the median lookup time fell from 2.70 to 1.36 ms. All 1,980 result comparisons
and all 26 on-device memobj checks passed. This workload measures lookup cost
separately from frame pacing.

The emulated timeline waiter stops examining points once it can answer the
requested value. In a controlled blocking-ready case this reduced underlying
queries from five to two. The on-device Vulkan timeline regression passed ten
consecutive runs with the packaged Turnip driver.

### Repeated widget images and page transitions

SpringBoard rereads keyed archives when Home Screen pages change visibility.
An optional guest-side cache lets the normal secure decoder construct the layer
and reuses its static CGImage when the complete PNG, image format and mask
polarity match a previous decode. Live layers keep their images across eviction.
The cache holds up to 12 images and 24 MiB of estimated image and encoded data.
It clears its entries on a memory warning or before protected data locks.
Set `--guest-env IDROID_WIDGET_IMAGE_CACHE=1` for the guest to enable it.

In an isolated guest, drawing both images from a Maps widget archive took
8.07 ms without reuse and 1.92 ms with reuse (median of six warm-run medians
per setting). The pixel buffers compared equal. A separate 8-second Home
Screen drag counted 42 calls to the cache on the SpringBoard main thread and
42 hits. These images were stencils. An earlier RGB-only build had zero hits
in 178 calls. The included regression generates its own layer archives and
checks changed pixels, mask polarity, palette transparency, eviction and
live images under memory pressure.

On the same APK with and without the cache, two-minute first-page drags
produced the following actual display intervals. The P99 was essentially
unchanged. The slower tail varied between runs.

| Cache | Actual FPS | P99 | Longest interval | Intervals over 100 ms | Battery °C |
| --- | ---: | ---: | ---: | ---: | ---: |
| Enabled | 101.46 | 24.94 ms | 124.71 ms | 2 | 37.0–38.1 |
| Disabled | 101.29 | 24.95 ms | 199.55 ms | 4 | 38.2–39.0 |
| Enabled again | 101.72 | 24.95 ms | 133.05 ms | 1 | 38.5–39.3 |

With reuse enabled, the second page of icons averaged 106.13 FPS over two
minutes (P99 41.58 ms, maximum 66.53 ms). Settings averaged 112.84 FPS over
two minutes of vertical scrolling (P99 16.64 ms, maximum 33.27 ms). The
median ready-to-present delay was 13.45 ms on the first page, 13.40 ms on
the second page and 13.59 ms in Settings.

All 12,207 adjacent pairs on the repeated first-page run had buffer-ready
timestamps. All 86 displayed intervals over 45 ms also had more than 45 ms
between their buffers becoming ready. Across the longest displayed interval
(133.05 ms), the ready timestamps were 133.83 ms apart and the respective
buffers waited 10.99 and 10.21 ms to appear. The icon page had 63 such
displayed intervals and all 63 also exceeded 45 ms between ready buffers.

```sh
mkdir -p build/guest
xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=27.0 -Os -fno-objc-arc \
    -framework Foundation -framework QuartzCore -framework ImageIO -framework CoreGraphics \
    -framework CoreFoundation gpu/tests/widget-image-cache.m -o build/guest/widget-image-cache
codesign -f -s - build/guest/widget-image-cache
IDROID_TARGET=app scripts/run.sh /usr/local/bin/widget-image-cache
```

Three 24-second Home Screen runs in one process moved 56% of the screen width
in each direction in 700 ms. At 15% inset the finger first travels 15% of
the width, then oscillates at the same speed and distance. The page never
returns to its touch-down position during those oscillations.

| Inset | Actual FPS | P99 | Longest interval | Intervals over 45 ms |
| ---: | ---: | ---: | ---: | ---: |
| 0% | 102.61 | 24.94 ms | 108.09 ms | 18 |
| 15% | 108.22 | 16.63 ms | 24.94 ms | 0 |
| 0% | 103.61 | 24.94 ms | 91.46 ms | 18 |

Battery temperature stayed between 37.6 and 38.2 °C across the three runs.
The long intervals recurred at the return to the page boundary. A separate
SpringBoard main-thread profile during intervals over 45 ms showed page
appearance transitions, icon-cell visibility changes and Chrono presentation
updates. The inset run still missed refreshes between page boundaries.

Three 32-second first-page runs in one SpringBoard process tested Android
surface transaction backpressure. Each run used the same widget cache and
gesture. Enabling backpressure increased throughput and increased the
delay after the buffer was ready. The installed build retains the default
queue behavior.

| Backpressure | Actual FPS | P99 display interval | Median ready to present | P95 ready to present |
| --- | ---: | ---: | ---: | ---: |
| Default | 102.87 | 33.27 ms | 13.63 ms | 17.27 ms |
| Enabled | 107.12 | 24.95 ms | 15.53 ms | 22.40 ms |
| Default again | 102.06 | 24.95 ms | 13.41 ms | 17.18 ms |

In an earlier 16-second Home Screen trace, SurfaceFlinger applied 1,699
panel buffer updates during the contact. It applied one update in each of
1,494 commits, two in each of 101 commits and three in one commit. That
puts 103 additional updates into commits already updating the same layer.
The panel's display history recorded 1,594 distinct presents over the contact.
The commit and present counts use the same time window at different stages.

### Ten minutes on the first Home Screen

With the cache enabled, one uninterrupted 600.01-second horizontal drag
delivered 71,997 MOVE injections and 59,097 actual panel presents. The
SurfaceFlinger histories overlapped throughout the gesture. Battery
temperature rose from 37.9 to 42.0 °C.

| Window | Actual FPS | P99 interval | Longest interval | Intervals over 100 ms | Fewest presents in a full second |
| --- | ---: | ---: | ---: | ---: | ---: |
| First 120 seconds | 101.02 | 24.95 ms | 124.73 ms | 7 | 83 |
| Last 120 seconds | 95.91 | 41.59 ms | 149.73 ms | 86 | 76 |
| Entire gesture | 98.49 | 24.95 ms | 149.73 ms | 201 | 76 |

All 201 intervals over 100 ms also exceeded 100 ms between the two
buffers becoming ready. The median ready interval for these pairs was
123.86 ms. The longest displayed interval had a ready interval of 144.25 ms.

An independent 16-second trace immediately afterwards had 11 intervals
over 100 ms, totaling 1,389.04 ms. In these intervals the reconstructed
SpringBoard main-thread schedule spent 1,370.63 ms running, 6.56 ms runnable
and 11.84 ms asleep. Perfetto reported four discarded chunks, eight
skipped scheduler switches and three skipped wakeups in the whole trace.
Together with the page-boundary experiment and main-thread stacks above,
this localizes the recurring long stalls to synchronous Home Screen work
during page transitions. Rendering and display still missed refreshes
between these transitions.

To reproduce the scheduler attribution, pass the panel capture from the same
trace to the window pipeline tool. It intersects the main thread's scheduler
states with actual display intervals over 45 and 100 ms. Uncovered time is
reported separately. The input needs overlapping SurfaceFlinger history and
the trace must contain a single live main thread with the supplied name.

```sh
python3 gpu/perf/window-pipeline.py home.pftrace home.json --main-thread SpringBoard
```

### Widget controller and snapshot controls

A diagnostic SpringBoard run observed 197 requests to keep a recent widget
controller. Its delegate accepted all 197 and the requests named six distinct
controller objects. Another 18-second drag spent 423 ms across 1,387 scene
settings modifications and 139 ms in 49 snapshot-view decodes.

In three 36-second drags, wrapping eligible presentation changes in the
framework's batch-update API produced 100.27 / 100.84 / 99.56 FPS (off / on /
off). The enabled run performed 251 such changes synchronously and read back
the requested mode each time.

A second experiment prepared an independent Core Animation package for the
next request with the same archive bytes. The caller took each prepared
package at most once. In an isolated guest, four real widget archives decoded
on the main and worker threads produced separate layer trees. Each pair
rendered identical, non-uniform 512 × 256 RGBA pixels. Three two-minute
first-page runs in one SpringBoard process measured the following results.

| Preparation | Prepared hits / requests | Foreground factory time | Actual FPS | P99 interval | Max interval |
| --- | ---: | ---: | ---: | ---: | ---: |
| On | 236 / 239 | 7.38 ms | 74.10 | 41.57 ms | 94.24 ms |
| Off | 0 / 332 | 1,041.20 ms | 99.74 | 41.58 ms | 108.11 ms |
| On again | 211 / 214 | 10.32 ms | 98.42 | 24.95 ms | 133.08 ms |

Factory time is cumulative across the measurement. The final enabled run
had 41 intervals above 100 ms. The tested package retains synchronous package
construction and the original scene batch behavior.

### Page visibility during a Home Screen drag

One main-thread call chain accounted for 168 of the 1,088 CPU samples in
displayed intervals over 45 ms. At the end of a page transition SpringBoard
enumerated the icon views, notified a widget controller that its view had
disappeared and updated its presentation mode.

A 24-second guest-side trace counted 14,303 list visibility calls. Only 104
changed the requested state. Calls repeating the existing state spent
2.45 ms in the original setters combined. One of four lists spent 794.3 ms
in 34 state changes, switching from hidden to visible during a transition
and back 17 times. Its transitional state lasted a median of 81.71 ms.
In a separate geometry trace the left-hand list entered that state with
2.67–5.33 points of its 390-point width inside the viewport.

The guest bundle has an optional SpringBoard-only policy for this transition.
Set `--guest-env IDROID_WIDGET_LIST_VISIBILITY=1` to try it. While a finger
tracks a horizontal page, a hidden full-width list may wait to activate
until it exposes more than half of its outer layout margin or 10 points,
whichever comes first. A display link checks pending lists each refresh. A
subsequent hidden request cancels the transition. The timeout is 150 ms
and the hook leaves VoiceOver and Switch Control on the usual path.

A switchable build in one SpringBoard process produced the following
two-minute first-page results. After each switch the test opened the Today
page and compared the widget area with the reference image.

| Edge deferral | FPS | P99 | Maximum | Intervals over 100 ms | Battery °C |
| --- | ---: | ---: | ---: | ---: | ---: |
| Off | 99.65 | 24.95 ms | 133.09 ms | 31 | 39.9–40.4 |
| On | 97.56 | 33.27 ms | 116.43 ms | 1 | 40.8–41.0 |
| Off again | 97.04 | 24.96 ms | 133.09 ms | 81 | 41.0–41.2 |

Of 162 delayed transitions in the enabled run, 56 were canceled and 106
were delivered. The widget-area pixels matched in the first off/on pair.
In a separate 24-second trace, the left-hand list also received 17 requests
to display 28 cells while the list transition was pending. These calls
spent a cumulative 419 ms in the original cell setter. The list itself
exposed only 2.33–7.67 points when entering the transition, inside a
28-point outer layout margin.

The standalone guest regression exercises cancellation and delivery when
the list enters the viewport, tracking ends, the timeout expires, or a
pending list is released. Build on a Mac and run against the guest:

```sh
xcrun -sdk iphoneos clang -arch arm64e -miphoneos-version-min=27.0 -Os -fno-objc-arc \
    -framework Foundation -framework CoreGraphics gpu/tests/widget-list-visibility.m \
    -o build/guest/widget-list-visibility
codesign -s - build/guest/widget-list-visibility
IDROID_TARGET=app scripts/run.sh /usr/local/bin/widget-list-visibility
```

### Guest framebuffer timing during page transitions

On this guest, backboardd called `IOMobileFramebufferSwapSetTimestamps`.
Matching the call arguments with 70 subsequent SwapEnd messages located the
five Mach-tick fields at the start of the swap state. Tag 3 was optional.
In a separate 45-second first-page drag, ikernel recorded 4,754 consecutive
swaps with Android monotonic reads bracketing the guest clock. The median
bracket width was 0.156 µs and the largest was 33.073 µs. Tag 1 lay in the
future at 4,639 submissions, with a median lead of 3.61 ms across all
submissions. Tags 2, 4 and 5 were already in the past at every submission.

The panel recorded 4,528 actual presents (100.61 FPS). All 32 displayed
intervals over 45 ms had a continuous gap of at least 61.60 ms without a
SwapEnd between the two buffers becoming ready. For the 15 intervals over
100 ms, the longest such gap per interval ranged from 67.33 to 81.29 ms.
The largest interval between consecutive SwapEnd calls anywhere in the drag
was 90.41 ms. The longest displayed interval was 119.18 ms. This comparison
uses clock windows across the two stages and does not require matching a
swap ID to a particular SurfaceFlinger buffer.

With clock logging disabled, two-minute drags on the same APK reached
100.94 FPS on the first page and 105.59 FPS on the icon page. The first
page's two displayed intervals above 100 ms were 182.95 and 133.05 ms,
with buffer-ready gaps of 182.90 and 134.36 ms. The longest interval
on the icon page was 66.53 ms. Both panel histories retained overlap.

Record the same gesture with `--log swapclock --only backboardd` and replay
the saved panel history against the kernel log:

```sh
python3 gpu/perf/sustained.py --replay home.json --swap-clock-log ikernel.log
```

## Repeating the display measurement

Build the input fixture with a JDK and Android SDK, then install it on the test phone.
The fixture injects a continuous 120 Hz triangular drag into the foreground app.
Open the iDroid Home Screen for horizontal motion or a scrollable Settings page for
vertical motion. The guest panel here is 1170 × 2532 on a 1220 × 2656 Android display.

```sh
python3 gpu/perf/framebench/build.py "$ANDROID_HOME/platforms/android-36/android.jar" \
    "$ANDROID_HOME/build-tools/36.0.0" build/gpu/framebench/framebench.apk
adb install -r build/gpu/framebench/framebench.apk
python3 gpu/perf/sustained.py --package dev.idroid.perf --axis horizontal --seconds 120 --output home.json
python3 gpu/perf/sustained.py --package dev.idroid.perf --axis horizontal --inset-percent 15 --seconds 24 --output inset.json
python3 gpu/perf/sustained.py --package dev.idroid.perf --axis vertical --seconds 120 --output settings.json
python3 gpu/perf/sustained.py --replay home.json
```

For a run with ikernel frame logging, pass its log with
`--replay home.json --swap-log ikernel.log`. New fixture captures save the
Android DOWN and UP event timestamps. The replay matches both to a completed
guest HID contact and reports how many MOVE samples arrived, how many had valid
times, and how many reached the queue more than one guest refresh period late.
The age runs from the Android sample timestamp through HID enqueue and any
queue notification. A full queue counts as a rejected contact sample. Old
captures retain their display results. For a simultaneous Perfetto trace with
Vulkan acquire/present slices and scheduler events, run
`python3 gpu/perf/window-pipeline.py home.pftrace home.json --trace-processor trace_processor_shell`.
The trace reader aligns Android monotonic time to the trace clock and reports loss counters.
On builds that trace SurfaceFlinger's per-layer buffer updates, it also reports
how many commits applied one, two or more buffers to each iDroid panel.

The sampler records actual present times from the panel layer across the complete
finger-down interval. It checks the overlapping SurfaceFlinger history for lost
samples and retains long gaps. The output includes the slowest full second,
P95/P99/P99.9, the longest interval and the temperatures at both ends.
For each actual present it also saves the frame-ready timestamp when SurfaceFlinger
provides a unique one. The replay reports the median, P95 and maximum time from
ready to present and the number of frames with usable pairs. An older capture
can still be replayed.
The first present after DOWN can contain a picture already in flight. Measuring
touch-to-visible-motion requires identifying the first frame showing the response.
Compare at similar temperatures and repeat the gesture for ten minutes after warm-up
to expose sustained clock limits.

To measure a tap on a stationary screen, install PyAV and Pillow, rebuild
framebench, and run the following command with the control's Android screen
coordinates. The tool checks the foreground package, injects a tap, and compares
a small region around it and the body of the page against the pre-tap frame.
It reports the previous recorded frame and the first of two consecutive
changed frames. The threshold is 4% of pixels changing by more than 18
grayscale levels. The clock starts when the fixture begins injecting DOWN.
The recording is discarded after measurement. This measures the recorded
screen response, whose sampling interval can vary. Android supplies the frame
timestamps in [screenrecord's Winscope metadata](https://android.googlesource.com/platform/frameworks/av/+/refs/heads/main/cmds/screenrecord/screenrecord.cpp).

```sh
python3 gpu/perf/tap.py 749 1857 --package dev.idroid.perf --output tap-settings.json
```
