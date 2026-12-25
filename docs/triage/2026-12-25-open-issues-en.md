# iDroid open-issue digest — full snapshot, 2026-12-25

A complete triage digest of every **open** issue in `tiann/iDroid`. Chinese version: `2026-12-25-open-issues-zh.md` in the same folder.

## Scope

- Repository: `tiann/iDroid`
- Filter: all issues with `state = open` (pull requests excluded), no time window
- Volume: **417 open issues**; the same repository holds 1,454 closed issues, used only as background and not itemised here
- Range: oldest 16 (2026-12-09 16:46 UTC) to newest 5003 (2026-12-25 12:58 UTC)
- Snapshot: 2026-12-25 21:05 (UTC+8)
- Method: manual classification by title semantics, one primary theme per issue; the 13 themes add up to 417, with no omissions and no double counting

## 1. Triage label state

| Label | Count | Meaning |
|---|---|---|
| `triage:bug` | 217 | Logs available, in the fix pipeline |
| `triage:needs-info` | 76 | Missing logs or device data, awaiting the reporter |
| `triage:error` | 17 | Malformed report, cannot be processed |
| `triage:duplicate` | 9 | Duplicate of another issue |
| `triage:fixed-on-main` | 2 | Fixed on main, awaiting release verification |
| `triage:fixed` | 1 | Fixed |
| `triage:feature` | 1 | Reclassified as a feature request |
| No triage label at all | 94 | Not triaged yet |

The labels cover all 417 issues. In other words, **94 issues (22.5%) have not entered triage at all**.

## 2. Theme distribution

| Theme | Count | Share |
|---|---|---|
| Graphics / GPU rendering | 77 | 18.5% |
| Performance and heat | 65 | 15.6% |
| Boot failures | 57 | 13.7% |
| App crashes | 54 | 12.9% |
| Insufficient info / unclassifiable | 44 | 10.6% |
| Camera, Photos, audio and video | 36 | 8.6% |
| macOS desktop environment | 22 | 5.3% |
| Apple ID, stores and installs | 13 | 3.1% |
| Input, touch and layout | 13 | 3.1% |
| System-wide hangs and reboots | 10 | 2.4% |
| iPadOS, rotation and resolution | 9 | 2.2% |
| Feature and device support | 9 | 2.2% |
| Network and connectivity | 8 | 1.9% |

## 3. Theme highlights

### Graphics / GPU rendering (77, 18.5%)

The largest cluster, spanning four backends: Mali/PanVK, Adreno/Turnip, Xclipse and PowerVR. Symptoms: colour corruption, black blocks, snow noise, colour banding in layers, icon misplacement, Liquid Glass highlights turning magenta, and WebKit.GPU aborting outright.

Representative: 4976 (Redmi K70 / Adreno 740 snow and black blocks; the same device is clean on 0.12.0-89), 4920 and 4551 (WebKit.GPU aborts after FramebufferFetch / DualSourceBlending pipelines are refused), 3388 (rainbow pixel glitches on Mali-G57), 3825 (Liquid Glass pills turn magenta), 4157 (Pixel Fold PanVK init failure), 2444, 2358.

### Performance and heat (65, 15.6%)

Dropped frames, missed frame budgets, thermal throttling and memory thrashing; most reports ship their own frame-time numbers. Representative: 4803 (84 fps at 120 Hz, median frame 2.4 ms of a 6.25 ms budget), 4630 (SYSTEM vs PANVK A/B, median FPS 24.3 → 34.3), 4562 (4–9 render-pass restarts per delivered frame), 4129 (0.65 FPS, in-pass barrier storm), 3672, 2734, 2640.

### Boot failures (57, 13.7%)

"IOS did not start", stuck on the Apple logo, or exiting right after launch; most attach `files/ikernel.log`. Representative: 2986 (PowerVR stuck on the logo, boots in Safe Mode), 3140 (Mali-G57 missing `shaderOutputLayer`), 4581, 1008 (launchd exits with status 0x6), 2715, 1961, 4300.

### App crashes (54, 12.9%)

Third-party apps dying at launch or mid-session. Representative: 1854 (ChatGPT / Claude / Duolingo SIGSEGV at launch), 697 (Telegram), 3423 (Knives Out SIGTRAP), 2276 (Edge), 2983 (neteasemusic WidgetExtension SIGILL loop), 1016, 1887.

### Insufficient info / unclassifiable (44, 10.6%)

Titles like "bug", "Report" or ".", or a single sentence with no device, version or log. Representative: 4891 (the title is a period), 4517, 4121, 4052, 3973. This is the most expensive block to triage.

### Camera, Photos, audio and video (36, 8.6%)

Black viewfinder, flash not firing, tap-to-focus and exposure compensation ignored, Live Photo toggle doing nothing, Depth Effect never triggering, inverted photo colours, video stuck on its first frame, silent TTS and Siri. Representative: 3664 (Live Photo toggle has no effect), 2970 (Depth Effect never activates), 2944 (JPEG/HEIF rendering broken), 3343 (video shows only the first frame), 327 (no audio output at all), 3461 (speech daemons disabled, so every TTS feature is silent).

### macOS desktop environment (22, 5.3%)

DMG mounting failures ("damaged", error 153), `installer` unable to locate a volume, deadlocks on logout and shutdown, black window borders, stuck lock screen, soft-keyboard input ignored, Wi-Fi list showing only the connected network. Representative: 4053, 2815, 4179 (already fixed on main), 3639, 3806, 4102, 2323.

### Apple ID, stores and installs (13, 3.1%)

Sign-in failures ("Verification Failed"), Sileo and App Store not opening, IPA installs failing or not launching afterwards, enterprise trust not persisted, keychain problems, spurious device-passcode prompts. Representative: 2470, 2377, 859, 786, 1321, 1504.

### Input, touch and layout (13, 3.1%)

Edge-swipe gestures never reaching iOS, touch dead across the UI, oversized keyboard suggestion bar, status bar misaligned at 2× scale, no way out of iDroid after enabling fixed-screen mode. Representative: 87, 3901, 3834, 3545, 4808.

### System-wide hangs and reboots (10, 2.4%)

Full-device reboots, SpringBoard respring loops, reboots while idling in the background, crashes triggered by battery level changes. Representative: 4925 (Galaxy S20 reboots while backgrounded), 4569 (vivo frozen for 22 minutes), 4537 (SpringBoard aborts after a respring), 472 (backboardd aborts on the multitasking switch), 3155.

### iPadOS, rotation and resolution (9, 2.2%)

Black screen after rotating to landscape, wrong display scaling, Today View partially rendered, touch offset after going fullscreen, orientation lock not honoured. Representative: 4557, 4769, 3943, 3936, 3628.

### Feature and device support (9, 2.2%)

Mali GPU support (28, the most commented issue in this set), Snapdragon 7 Gen 4 support (61), PowerVR support (16), Android→iOS notification bridge (3826), Screen Time unusable (4524), Developer mode stuck loading (4565).

### Network and connectivity (8, 1.9%)

Bluetooth cannot discover devices, no cellular data outside Safari, `getaddrinfo` failing, AirPlay failing, macOS Wi-Fi list incomplete. Representative: 210, 4408, 4417, 4510, 3723.

## 4. Observations across themes

1. **The graphics stack is the main line.** A large share of the 77 rendering issues and the 65 performance issues point at the same root-cause family: refused pipelines (FramebufferFetch, DualSourceBlending, TwoPlaneBlend's `fixed_frag_lph_cph`), render-pass restarts and barrier storms. The exact overlap needs per-issue log reading, but by title they very likely sit on one work front.
2. **The backlog is mostly a reporting-quality problem, not a defect problem.** 94 untriaged + 44 unclassifiable + 17 malformed + 9 duplicates is close to 40% of the total. Cleaning that costs far less than code changes and is what surfaces the real defects.
3. **Desktop form factors deserve their own track.** macOS 22 and iPadOS 9 are dominated by DMG/installer, logout deadlocks, rotation and resolution — weakly coupled to the phone-side GPU work and easy to schedule separately.
4. **Only three issues are closed-loop** (`triage:fixed` 1 + `triage:fixed-on-main` 2), which means fixed problems rarely flow back into issue state; release notes and issue closing are not connected.

## 5. Recommendations (by return on effort)

1. Clear the 94 untriaged first: one template asking for version, SoC/GPU, `files/ikernel.log` and reproduction steps; label complete reports `triage:bug`, and `triage:needs-info` with a deadline for the rest.
2. Open three tracking issues to absorb duplicates: refused pipelines (TwoPlaneBlend / `fixed_frag_lph_cph`), render-pass restarts and barrier storms, Liquid Glass composition cost. Attach same-cause reports as sub-issues.
3. Bucket by GPU backend (Mali PanVK / Adreno Turnip / Xclipse / PowerVR), one review lens per bucket, so the same device is not re-diagnosed repeatedly.
4. Regress and close the three fixed / fixed-on-main issues, and reference their numbers in the release notes.
5. Reply to the 44 unclassifiable ones with the bug template plus `triage:needs-info` instead of leaving them open indefinitely.

## Appendix: full issue numbers by theme (417)

### Graphics / GPU rendering (77)

5003, 4991, 4986, 4976, 4974, 4937, 4924, 4920, 4817, 4784, 4765, 4724, 4722, 4721, 4683, 4628, 4625, 4621, 4620, 4616, 4564, 4551, 4532, 4470, 4448, 4357, 4340, 4209, 4174, 4170, 4157, 4150, 4146, 4137, 4074, 4059, 3860, 3828, 3825, 3801, 3758, 3704, 3647, 3626, 3610, 3455, 3388, 3347, 3290, 2720, 2444, 2358, 2136, 2031, 1920, 1905, 1615, 1601, 1576, 1501, 1488, 1476, 1378, 1367, 1343, 1118, 1081, 811, 762, 757, 625, 612, 530, 400, 379, 377, 255

### Performance and heat (65)

4989, 4959, 4814, 4803, 4802, 4641, 4637, 4630, 4617, 4562, 4502, 4475, 4354, 4343, 4222, 4167, 4129, 4128, 4119, 4077, 3977, 3948, 3870, 3862, 3833, 3785, 3740, 3737, 3729, 3672, 3650, 3544, 3459, 3457, 3122, 2928, 2921, 2756, 2734, 2697, 2679, 2662, 2640, 2636, 2628, 2451, 2004, 1933, 1698, 1608, 1479, 1460, 1449, 1448, 1380, 1207, 1199, 1059, 954, 864, 671, 534, 514, 469, 464

### Boot failures (57)

4581, 4422, 4420, 4394, 4368, 4352, 4342, 4322, 4300, 4290, 4255, 4206, 4202, 4176, 4140, 4117, 4004, 3967, 3925, 3823, 3819, 3748, 3566, 3541, 3530, 3365, 3233, 3192, 3140, 3131, 2986, 2799, 2788, 2748, 2715, 2691, 2651, 2650, 2637, 2630, 2588, 2498, 2437, 2151, 2075, 2030, 2012, 1961, 1945, 1771, 1670, 1526, 1481, 1008, 626, 622, 607

### App crashes (54)

4981, 4970, 4879, 4685, 4624, 4552, 4503, 4501, 4494, 4491, 4389, 4369, 4336, 4304, 4180, 4164, 4084, 3970, 3840, 3786, 3573, 3464, 3423, 3252, 3234, 2983, 2609, 2543, 2475, 2474, 2435, 2345, 2276, 2273, 2181, 2126, 2077, 1992, 1985, 1903, 1899, 1887, 1872, 1854, 1754, 1682, 1515, 1016, 982, 980, 697, 576, 572, 381

### Insufficient info / unclassifiable (44)

4891, 4670, 4517, 4479, 4465, 4392, 4274, 4243, 4223, 4121, 4094, 4052, 4034, 3974, 3973, 3884, 3830, 3779, 3458, 3408, 3342, 3203, 3200, 2709, 2499, 2497, 2408, 2379, 2312, 2187, 1937, 1908, 1791, 1727, 1594, 1577, 1472, 1471, 1314, 1017, 913, 844, 747, 539

### Camera, Photos, audio and video (36)

4941, 4886, 4801, 4572, 4553, 4497, 4426, 4324, 4118, 3797, 3772, 3703, 3664, 3630, 3579, 3461, 3436, 3435, 3343, 3295, 2970, 2944, 2861, 2555, 2513, 2436, 2319, 1919, 1641, 1614, 1514, 1499, 1155, 1042, 1006, 327

### macOS desktop environment (22)

4999, 4978, 4975, 4555, 4179, 4102, 4053, 3978, 3805, 3755, 3639, 3317, 2835, 2815, 2786, 2769, 2758, 2755, 2323, 1779, 1759, 1474

### Apple ID, stores and installs (13)

4851, 4849, 4127, 4066, 2470, 2454, 2377, 1504, 1321, 1119, 1100, 859, 786

### Input, touch and layout (13)

4808, 4656, 3931, 3901, 3834, 3733, 3545, 3495, 3313, 1099, 1091, 673, 87

### System-wide hangs and reboots (10)

4925, 4569, 4538, 4537, 4147, 3745, 3715, 3155, 986, 472

### iPadOS, rotation and resolution (9)

4845, 4769, 4622, 4557, 3943, 3936, 3628, 2982, 2089

### Feature and device support (9)

4913, 4565, 4524, 3945, 3826, 258, 61, 28, 16

### Network and connectivity (8)

4510, 4417, 4408, 4184, 3806, 3723, 1453, 210
