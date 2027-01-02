<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# Root gesture capture

On Android 10 and later, **Settings → Navigation and input → Disable Android full-screen
gestures** is an optional, off-by-default control for iPhone guests on rooted devices. It
hands window-owned touches, including all four edges, to the existing Android view and iOS
input path. The status bar, notification shade, Quick Settings, Home, Recents, Back
and assistant gestures are disabled while that window owns input focus. A custom ROM's
additional gestures still need verification on that ROM.

The default shortcut is three Volume down taps. Volume up alone is also available, with an
editable count from two to ten. Saved counts outside that range are clamped, so an excessive
value cannot make recovery impractical. The former two-button shortcut is removed because
OEM log capture shortcuts can intercept it before the app sees either key. Saved two-button choices
now select Volume down and counts below two become two. Each press must be released within
300 ms, with at most 600 ms between release and the next press. Holds, repeats, canceled
presses, an incorrect volume key, focus loss and shortcut changes reset progress. Every
completed short press replaces the Android Toast with the remaining count or the result.
The shortcut and tap-count controls share a card and are editable only while the main
switch is on. Their menu and dialog also recheck that switch before saving a change.

Single-key events still reach the iOS volume handler, including the release completing a
shortcut; holds still adjust iOS volume. The existing iOS screenshot chord stays available.
Settings explain that Android screenshots normally use Power and Volume down, and
that custom ROMs can use another shortcut. Power-key behavior is unchanged.

Restoring gestures with the shortcut pauses capture and keeps the Settings switch on, so
the same sequence disables them again. This pause belongs to the running app process and
survives activity recreation. Turning the feature off explicitly in Settings disarms the
shortcut; turning it on resets the pause. Starting a new app process follows the saved
Settings switch.

The recovery shortcut reserves the selected volume key's rapid-tap sequence while this
setting is enabled, including while capture is temporarily paused. Any future guest
triple-volume shortcut (proposed separately in PR #5050) must defer to this reservation
on that key, while retaining ordinary volume events and leaving the other key available.
There is no guest triple-volume recognizer in this branch.

## Google interfaces

Ordinary immersive mode and gesture exclusion cannot hand every system gesture to an
application. A separate, explicitly opted-in UID-0 process uses these Google interfaces:

- [Immersive mode](https://developer.android.com/develop/ui/views/layout/immersive) and
  [gesture navigation](https://developer.android.com/develop/ui/views/touch-and-input/gestures/gesturenav)
  describe the ordinary application APIs and the limits of gesture exclusion.
- [WindowInsetsController](https://developer.android.com/reference/android/view/WindowInsetsController#controlWindowInsetsAnimation(int,long,android.view.animation.Interpolator,android.os.CancellationSignal,android.view.WindowInsetsAnimationControlListener))
  controls the status and navigation bar surfaces on Android 11 and later. GestureSystemBars
  holds them at hidden insets with zero alpha; the app temporarily clears bar colors,
  dividers and contrast scrims. DisplayPolicy's separate edge-swipe observer can otherwise
  reveal a bar background even after InputMonitor takes its touch stream. Revoked surfaces
  are hidden and requested again; rejected requests wait for controllability or another
  touch. Insets callbacks only queue coalesced work on the decor view: hiding, requesting,
  updating or releasing a controller on the cancellation stack can reenter the framework.
  On the tested phone, hiding there threw an IllegalStateException and killed the activity.
  Release checks whether a controller is still ready; stopped sessions and stale callbacks
  cannot request new control. Releasing capture restores colors, contrast, window flags and
  bar behavior.
- [InputManager](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/hardware/input/InputManager.java),
  [InputMonitor](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/view/InputMonitor.java),
  [InputEventReceiver](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/view/InputEventReceiver.java)
  and [InputDispatcher](https://android.googlesource.com/platform/frameworks/native/+/refs/heads/main/services/inputflinger/dispatcher/InputDispatcher.cpp)
  supply processed touch events and pointer ownership. The helper requests ownership once
  on a live edge gesture already authorized by the Activity; subsequent pointers inherit it.
  A late authorization can release buffered copies, but pilfering waits for the matching
  gesture's next live input callback. Replaying a buffer or processing an authorization
  never requests ownership, and terminal samples do not request it either. InputManager
  documents that pilfering targets the current stream when the request reaches the dispatcher;
  a completed tap or another
  recognizer can win that race. Pilfering alone cannot guarantee that rapid successive
  swipes stay out of Android.
- [StatusBarManager](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/android/app/StatusBarManager.java),
  [IStatusBarService](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/core/java/com/android/internal/statusbar/IStatusBarService.aidl)
  and [StatusBarManagerService](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/statusbar/StatusBarManagerService.java)
  define per-user disable flags and the Binder token that owns them.
  Home and Recents are disabled in system policy as well as captured by the monitor, so
  missing a pilfer request does not leave the launcher free to navigate. On the inspected
  HyperOS device, these restrictions make the launcher redirect a bottom-edge DOWN to the
  activity and cancel ordinary gesture monitors before the helper can claim the stream.
  The helper receives DOWN/CANCEL while the activity retains the touch. GestureTouchStream
  now accepts that surviving window copy instead of dropping it. Notification shade and
  Quick Settings restrictions use the same helper-owned Binder token. Notification sound
  and vibration remain enabled: this helper never requests DISABLE_NOTIFICATION_ALERTS.

Input API signatures are compiled from app/hidden-api/android/view; Android supplies their
implementations. No AOSP implementation code is bundled.

## Ownership and recovery

GestureBlocker starts GestureBlockServer through su and app_process, with the installed
APK as its class path, only while the enabled iOS activity has focus in full screen. The
helper checks that its UID is zero. Private stdin/stdout pipes carry session commands,
acknowledgments and MotionEvent parcels. Parcels stay on the same Android device, keeping
its touch calibration, rotation, pointer IDs and history. Session numbers and helper
identity reject stale events and late startup results. An actual Activity DOWN is required
to authorize a monitor copy with the same device ID and down time. The authorization is
limited to the window's system-gesture, mandatory-gesture and stable-bar edge insets; an
unknown region fails open. Ordinary touches only arrive through Android's window dispatch.
A touchable non-focusable overlay can leave the Activity focused, but its touches provide
no window authorization, so they are neither pilfered nor forwarded to iOS, including at an
edge. The helper retains a bounded set of pending monitor copies for reordered delivery
and releases their MotionEvents on rejection, overflow or session shutdown. An unavailable
copy explicitly closes that source in the app's merger. Buffer eviction preserves already
authorized active gestures and their final UP. A separate live-device guard prevents a
pilfer request from taking another device's unapproved touch, including mouse input.
More than 32 simultaneously tracked devices disables new pilfer requests for that session
while preserving normal window delivery and already authorized copies.
Android's pilfer Binder call has no gesture identity parameter, so its dispatch-time race
cannot be made atomic by a user-space monitor. Limiting requests to authorized live input
callbacks avoids asynchronous claim or buffer-replay requests targeting a later gesture.

GestureTouchStream merges the window and monitor copies on the app's main thread using the
device ID, gesture down time, pointer
transition ordinal and sample time. Either channel can supply the next sample; a CANCEL on
one channel does not terminate the surviving copy. Later gestures wait behind an incomplete
earlier gesture, so a delayed monitor UP completes the first swipe before the next DOWN
reaches iOS. A later DOWN on the same FIFO channel closes that channel's missing older copy.
Completed old gestures arriving through a delayed helper pipe cannot replay input or cancel
a newer gesture. The queue is bounded to 16 gestures and 256 samples; queued MOVE samples
coalesce, and overflow explicitly cancels guest input and releases retained events. Duplicate
pointer transitions are dropped even when several share a timestamp. Pointer changes and UP are
accepted even if Android's preceding resampled MOVE predicted a later timestamp. Fresh MOVE
history is kept; overlapping batches use their newest sample to avoid replaying old finger
positions. Both channels canceling, loss of focus or changing modes cancels guest input once. A canceled
copy whose counterpart has not arrived remains pending until the other copy, an explicit
rejection, proof from that source's next DOWN, queue overflow or session cancellation; a
timer cannot establish ordering across the two input channels. Ordinary window-only gestures
do not wait for a monitor copy.

The merged stream goes to the content hierarchy once, keeping buttons and overlays available.
Window coordinates are translated back to display space first. Dispatch skips DecorView,
whose Android back-gesture interception still runs on manually delivered events. If the
initial DOWN misses the content (for example, at a temporarily inset bottom edge), the panel
owns that complete gesture, including its
MOVE history, additional pointers and final UP/CANCEL. Coordinates are translated from the
display to the chosen view without modifying the original event. Mode changes cancel that
view's active gesture. Android predictive-back callbacks cannot inject synthetic contacts
over captured fingers. Mouse and keyboard input keep their existing paths.

The helper owns its input monitor and its own status-bar Binder token. It never writes a
global setting, changes the navigation mode, acquires device ownership or modifies another
caller's restrictions. While the main switch is on, the Android navigation bar, top/bottom
spacing, right-edge Home and screen-pinning settings are disabled and shown as off. Their
ordinary saved preferences are preserved. Screen pinning is mutually exclusive: root
capture unpins this activity, hides the pinning quick action and rejects a stale pin action
without changing the capture switch.

Focus loss, pausing, Settings, picture in picture, multiwindow or activity destruction
closes the helper's pipe. Process death releases the monitor and status-bar token. An
independent helper watchdog also exits if the app's main thread stops sending one-second
heartbeats for about five seconds, or if a helper operation stalls for that long, including
an event write blocked because the app stops consuming events. Refused root, unavailable
interfaces, invalid frames or a dead helper restore
navigation, clear the opt-in and report failure. The power menu remains available.
The success Toast is shown after the initial or explicitly requested capture is acknowledged.
Automatic focus recovery does not repeat it, and focus loss cancels a visible Toast.

## Validation

GestureToggleKeysTest, GestureBlockProtocolTest and VolumeKeysTest cover count limits,
legacy shortcut migration, rapid versus slow taps, holds with and without repeats, rejected
chords, canceled and duplicate keys, focus cancellation, configuration changes, malformed
frames and preserving guest volume and screenshots. test_gesture_system_bars.py compiles
the surface owner and rejects insets mutations inside simulated framework callbacks. It
replays coalesced control loss, rejection without a retry loop, deferred release, stop before
readiness, rapid restarts, stale callbacks and the Android 10 fallback. It also enforces the
short Chinese setting descriptions.
test_gesture_capture.py replays a bottom-edge DOWN outside the content, guest rim recognition,
pointer metadata and history, button ownership, cancellation and repeated recovery toggles
across activity recreation against the production dispatcher and capture controller.
test_gesture_server.py exercises the production helper with a simulated launcher that
redirects bottom-edge input when Home or Recents are disabled, along with pointer capture,
status-bar restrictions and session cleanup. Its ownership cases cover ordinary touches,
non-focusable overlays, early and late edge authorizations, stale claims and notification
alerts remaining enabled. test_gesture_stream.py interleaves both channels around redirected
gestures, delayed helper input across 50 successive swipes, equal-time pointer transitions,
duplicate samples and cancellation. It also covers a window DOWN/CANCEL followed by the next
window DOWN before the preceding monitor UP, multiple queued gestures, both FIFO channel
orders, unavailable monitor copies and bounded cleanup.

On January 2, 2027, the user confirmed the pre-review build containing 01cc0758 worked after
the repeated-bottom-swipe investigation. The diagnosis identified model 2407FRK8EC, Android
17 (API 37), HyperOS build OS4.0.2.0.XNNCNXM and a 1220 x 2712 display. SoC/GPU details and
screenshots for the final review changes have not been recorded. That confirmation does
not validate the subsequent ownership and queue changes. Those changes have static and
resource checks only locally; Java replay execution belongs in CI, and ROM behavior still
needs verification with a new APK using the checks below.

On each supported rooted device, also check:

1. Root refusal leaves navigation usable. Other guest types, Android before 10 and devices
   without su do not offer it (a saved enabled switch stays visible so it can be turned off).
   Search finds its English and Chinese names.
2. All four edges and bottom corners reach iOS's native navigation, Notification Center
   and Control Center. Check multiple fingers, rotation and the floating quick-action button.
3. Each shortcut counts in both directions; holds and ordinary taps still change volume.
   Both shortcuts reject n=1 and n>10, including after changing modes or loading a removed
   two-button setting. Check the ROM's screenshot combination and iOS screenshots.
   Repeated top/bottom swipes must not reveal a bar background or intercept iOS's gesture.
   Check iOS's own Home indicator separately from the Android navigation bar, which capture
   intentionally hides. Repeated Control Center and Home swipes must not crash the app or
   leave for Android Home, including rapid upward swipes before the previous animation
   finishes. Home/Recents restrictions must remain set throughout capture.
   Restore navigation with the shortcut, recreate the activity, then repeat the shortcut:
   it must request capture again, with the Settings switch still on throughout.
4. Settings, permission dialogs, another app, the lock screen, picture in picture and split
   screen restore Android navigation. Returning respects the saved opt-in.
   The shortcut and count rows are disabled with the main switch off. With it on, conflicting
   navigation settings are disabled; switching it off restores their saved values.
   Check a touchable non-focusable floating overlay over the center and each edge: it must
   keep its touch and never activate iOS underneath. Confirm Android notification sound
   and vibration still work while capture is enabled.
5. Killing the app or helper, or suspending the app beyond its lease, restores navigation
   without persistent changes. Resuming must not leave guest touches or volume keys held.

These are hidden interfaces that OEMs can change. Host tests and compilation alone do
not establish compatibility with a particular ROM; the device checks are needed for that.
