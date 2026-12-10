<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# Panel navigation checks

The timed digitizer gesture check needs a JDK, but no Android SDK or firmware:

```sh
mkdir -p build/panel-tests
javac --release 8 -d build/panel-tests app/src/dev/idroid/panel/PanelGestures.java tests/host/PanelGesturesTest.java
java -cp build/panel-tests dev.idroid.panel.PanelGesturesTest
```

It checks edge origin, commit distance, bounded duration, ordered samples, and the final
finger release, including a busy scheduler that drains every callback together. Event
timestamps must retain the intended duration even in that case.

The HID collection mask and Android back callbacks also need an end-to-end check on a
device, because an isolated gesture generator cannot establish that iOS recognized it:

1. In iOS Settings, enter General. Android Back must return to Settings.
   Before the collection retained `kFromEdgeTip`, the same injected swipe left General
   on screen instead.
   Also cover a system that sends `onBackStarted(0, 0)` and then `onBackInvoked` for a
   button: without real horizontal progress this must use the button swipe, rather
   than start an iOS gesture at the top corner.
2. Repeat from the left and right Android back-gesture edges. A vendor's immersive-mode
   protection may require two swipes close together; do not change global settings for
   the test. Cancel a gesture and check that the page stays where it was.
3. Use iOS's Home gesture or AssistiveTouch to exit Settings, and repeat with Contacts.
   In Contacts, go from All Contacts to Lists and back, without creating or changing
   any contacts.
4. On the affected Qualcomm driver, inspect the rounded list-card corners in Contacts.
   They should not show the old black/rainbow blocks. Drag Home Screen pages repeatedly
   and check `files/gpu-host.log` for continuing presents, and `files/ikernel.log` for
   unexpected backboardd/SpringBoard exits.

Run the existing metal2vulkan runtime tests separately. Its source-policy check also
fails on iDroid's pre-existing driver-specific fill patch and `M2V_DUMP_SPIRV` hooks.
The Qualcomm color-fetch workaround also adds a driver-specific selection that this
policy check rejects. Record those findings rather than changing the check or reporting
a fully green runtime suite.
