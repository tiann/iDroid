<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# Performance report

**Settings → Feedback and diagnostics → Performance report** records what the panel did over a
window the user picks (1, 5, 10, 15, 30, 60 or 120 minutes) and prints it as text to paste into
a report.

Off by default. Nothing is measured until the page is open or a recording is started, and
nothing leaves the device: the record is a file this app writes, and the user copies or shares
it.

## What it reads

Two lines gpu-host already writes each second, and nothing else in the rendering path:

```
gpu-host: swaps: 52 frames, mean wait 3.10 ms, copy 1.80 ms, release 0.40 ms
gpu-host: the display: 61 frames to the app in 1.00 s (61 presents asked, 60 released, 1 dropped, ...)
```

The first is the swap path's split (`gpu-host.cpp`'s `SwapTimes`): the producer wait before a
picture is ready, the copy into this app's window, and the release. The second is the display
path's count (`display_out.hpp`). A recording reads only the bytes the log grew by since its
last tick, so its cost per tick does not grow with the recording's length.

It also reads:

- this uid's own processes and their processor time, from `/proc/<pid>/stat`. Every iOS process
  is a Linux process of the app's own uid, so the guest's busiest apps are named without any
  permission. The scan is one `stat` per `/proc` entry and a `readlink` only for this uid's
  processes, as `Kernel.java`'s own scan is.
- Android's thermal status, free RAM, the graphics driver, the panel's mode and the guest build.

## What it cannot say

- `wait` runs from the swap request to a ready buffer: it holds the guest's work and the GPU's,
  not the GPU's execution time alone.
- Nothing separates the guest's own work from metal2vulkan's translation.
- `copy` includes scheduling and mutex reacquisition, not the copy alone.
- A warm phone, or a vendor that caps the refresh rate, changes the numbers.
- Another Android app's processor time is not readable without root or ADB. Usage access names
  the app in front during the recording; it never gives that app's CPU. Without the grant the
  page works and the record says the app on screen was not recorded.

## Usage access

`PACKAGE_USAGE_STATS` is declared for that one optional part, granted by the user in Android's
usage access screen, opened from the page's own row. Nothing is read before the grant, and the
record says when it is missing.

## The look

The page can be drawn as the rest of Settings (the default), as Material, or as an iOS grouped
list. The choice is one preference, `perf_look`, in the panel's own preferences, and it changes
this page only; the content, order, wording and behaviour are the same in all three.

## Testing

`PerformanceReport` holds the parsing, the sums, the verdict and the report's text, with no
Android type in it, so `app/tests/PerformanceReportTest.java` runs it on the host against
logged lines. The page, the recorder and the look have no device test yet.
