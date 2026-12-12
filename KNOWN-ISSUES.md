# Known issues

Read this before reporting. Please don't open a new issue for what is listed here; if you have
something new about one, add it with your logs to the issue named.

## First boot stuck (v0.1)

On v0.1, a boot that stays on the Apple logo or "Starting iOS for the first time" has three known
causes, all fixed in [v0.2](https://github.com/tiann/iDroid/releases/tag/v0.2):

- on Adreno GPUs, backboardd aborted with `Metal failed to build render pipeline` (`luma_boost_lph`,
  which needs `VK_EXT_attachment_feedback_loop_layout`): #2;
- the first boot of a new system waited for a daemon v0.1 had removed: #43;
- iconservicesagent crashed, so the Home Screen had no icons: #6.

**Uninstall v0.1 first**, then install the latest release and let it download and prepare the
firmware again: a system v0.1 prepared does not get the fixes.

## Fixed in v0.5

Seen on v0.4 and fixed in [v0.5](https://github.com/tiann/iDroid/releases/tag/v0.5), which installs
over it and keeps the iOS system; these need no new issue:

- **Safari's page stays black or white, or freezes after its first frame**, while Safari's own bar
  still answers: `com.apple.WebKit.GPU` aborted on a `TwoPlaneBlend` pipeline the GPU host refused
  (#113, #294). #152 draws those blends in the shader.
- **The boot stays on the Apple logo**, every Control widget trapping: #342, fixed by #356.
- **The screen freezes a second after the Home Screen shows** on the Adreno 740, with the phone
  getting hot: #367, fixed by #396.
- **No sound from music, videos or ringtones**: #491.
- **An IPA whose `Info.plist` is an XML property list is refused** as having no bundle identifier:
  #208, fixed by #336.
- **Flutter apps open to a black screen**: #341.

The rest of what v0.5 fixed and brought (haptics, the motion sensors, Home from Android's Back) is
in [its notes](https://github.com/tiann/iDroid/releases/tag/v0.5).

Still open in v0.5 and on `main`:

- **iOS shows Wi-Fi off and no cellular service.** iOS reaches the Internet through Android's
  connection whatever these show (#96): try a page in Safari. iOS has no cellular modem; showing
  Android's Wi-Fi in iOS is #235.
- **No network in some apps, or in all of iOS**: #210.
- **Photos draws a photo black at full size** (its thumbnail draws): #193.
- **A large Unity game (星布谷地, `PetitPlanet`) opens, shows its notice and logs in, then cannot
  download its data.** Its download is libcurl's `getaddrinfo()`, which #210 breaks; the game's own
  `Player.log` says `error=No Internet Connection` for its first API call, and the JIGUANG SDK it
  ships repeats `DNS request failed`. Login itself works because it goes through Network.framework.
  While the game is up its UI runs at about 10 fps (the completion wait, #671), and `audiomxd`
  asserts `waveform is not loaded` when the game asks for its audio.
- **Android's navigation gestures get in the way of iOS's** swipe up from the bottom and its
  swipes down from the top: #87. For the Home Screen, v0.5 takes a Back gesture from the right
  edge of the screen, or the Back button. A swipe an iOS app takes from the right edge itself
  (Safari's forward) does not reach it for that.

## iOS's Files app: Recents empty, some apps' share sheet blank, compression failing

The firmware's `fileproviderd` reaches the file system through calls `ikernel` answers. Several
of them were missing — `copyfile`, `delete`, `exchangedata`, `listxattr` (which always answered
"no attributes"), the kqueue filter a file's changes arrive on (`EVFILT_VNODE`, registered and
never firing), and a `getattrlist` that refused a request naming any attribute it did not know —
and a file provider that gets errors from those has nothing to list: Files' **Recents** and
**Recently Deleted** come up empty, a share sheet that lists files is blank, and a compression
is refused. They are implemented now, from reading the code paths: a `listxattr` that reports the
firmware's own attributes, a `copyfile` that copies bytes and metadata, a `delete`, an
`exchangedata`, a vnode watch over the host's `inotify`, and a `getattrlist` that answers what it
knows. **Not yet confirmed on a device**: expect these to fix the three symptoms, and report with
logs where one still shows.

Two deviations from XNU, both without an equivalent in Linux:

- **`exchangedata(2)`** — where the file system cannot exchange two directory entries
  (`renameat2`'s `RENAME_EXCHANGE`), the files' contents trade places instead: a process that
  already has one of them open keeps what it opened, where XNU's would see the other file.
- **`getattrlist(2)`** — an attribute this kernel does not answer is dropped and the rest of
  the request is answered, where XNU refuses the whole list. A caller asking only for one of
  those gets a result without it rather than `EINVAL`.

Still unimplemented: `searchfs(2)` and `getdirentriesattr(2)`, both `ENOSYS` (the first is what
Spotlight's indexer asks for, the second a bulk directory listing).

### The second round: what the device's log could not say

A log bundle from the phone (`idroid-logs-*.zip`) showed the three symptoms as **errors**, not
empty lists: Files says the content is unavailable (an unknown error), a delete reports **-43**,
a compression says **no such file or directory**. It could not say which call failed: ikernel logs
nothing by default (`--log` was never set), the app's logcat holds only its own process, and the
firmware's own `os_log` output does not reach it. So this round fixes what the code shows and
makes the next log name the failure:

- **`/var`, `/tmp`, `/etc` did not exist.** A device's root has them as links into `/private`
  (firmware installs them); `tools/fwprep` never made them, and `ikernel` sets the guest's
  `HOME=/var/root` and `TMPDIR=/tmp/`. Every operation that stages a file first (`ditto` for a
  compression, a delete to `/var/mobile/.Trash`, a share sheet's copy, Quick Look) then fails
  with `ENOENT` before it starts. `fwprep data` makes them now, and the app makes them at every
  boot (`GuestFiles.dataDirs`) for a Data volume prepared by an older build.
- **`-43` is `EPROTONOSUPPORT`, and only `socket(2)`/`socketpair(2)` returned it.** Darwin's socket
  type carries `SOCK_CLOEXEC`/`SOCK_NONBLOCK` in its high bits and XNU masks them off; ikernel
  passed the whole word to Linux, whose `socketpair(2)` rejects it, so `open_socket`'s
  `type != SOCK_STREAM` test failed the call. The Files app's XPC transport is exactly such a
  pair, so every file operation over it was refused. The type is masked now.
- **Files' own daemons were pruned.** `fileproviderd`, `filecoordinationd` and `quicklookd` had
  their eager launch removed (they are asked for by Mach service at the moment a list opens, and
  a launchd that must start them then answers too late), and `searchd`,
  `corespotlightservice`, `spotlight.IndexAgent` and `spotlightknowledged` were removed
  outright - the index Recents reads is theirs. All are back; `launchdPruneVersion` is bumped so
  an existing root is rewritten.
- **"On My iPhone" is a container with a name that cannot be written down.** It is
  `File Provider Storage` in the app group `group.com.apple.FileProvider.LocalStorage`, under
  `/private/var/mobile/Containers/Shared/AppGroup/<UUID>-group.com.apple.FileProvider.LocalStorage/`.
  The UUID is the container manager's, made when the group is first asked for, so it differs per
  Data volume and is not a path to hard-code; nothing of it should be created by hand either,
  since a container directory the manager did not make is one it refuses. The app reads the
  identity back from the container's own
  `.com.apple.mobile_container_manager.metadata.plist` (`MCMMetadataIdentifier`), and the transfer
  screen's "My iPhone" entry asks for that container each time it is chosen.
- **`fsgetpath(2)` answered `ENOENT`** for any inode not in a 16-entry table of shared-cache
  files, though callers ask it about files they have just listed. The inodes getattrlist reports
  are remembered now, and a miss walks the volume for the id.
- **Failures are recorded.** Every BSD call that returns an error is written to ikernel's log,
  at most three times per program, call and errno, whatever `--log` says, and
  `LogShare`/`SettingsActivity`'s "share the logs" sends `SIGPWR` (30) first, which makes ikernel
  write a table of them by program and errno. A report of a failure from now on carries its
  cause.

### The third round: the identity of a file

A second log bundle (with the failure table in it) named the call behind most of the symptoms:
**`fsgetpath(2)` answered `ENOENT` 1312 times**, 1176 of them in Files. That call is how
Foundation turns a file object id back into a path - the step before a rename, a copy, a delete,
a compress, and before a preview. Every miss reaches the user as `-43` ("the file could not be
found"), which is why a file that is plainly in the list cannot be deleted, and why a compress
says "no such file or directory" about its own source. Four faults fed it:

- **Only the object that asked for `ATTR_CMN_FULLPATH` was remembered.** A directory listing
  packs a hundred entries per `getattrlist` call without asking for a full path, so nearly every
  id it returned was unknown, and each later lookup walked the volume instead (next item).
  Every object whose attributes are packed is remembered now, `getattrlist` and
  `getattrlistbulk` alike.
- **The table was one process's own.** The ids in a list are packed by `fileproviderd` and named
  by Files, so a per-process table left the second process to walk the volume for every id. The
  table lives in the shared arena now (`init_inode_table`, made before the first fork) and holds
  8192 entries.
- **The walk gave up at 4096 objects**, which Files' own trees exceed, and it refused ids whose
  fsid was not one of the guest's mounts - but `stat(2)` reported the raw host device number
  there while `getattrlist` and `fsgetpath` use the guest's fsid, so the two ids of one file did
  not match. `stat` (`do_stat`, `fstat`, and the disk-node paths) reports the guest device
  number everywhere now, and an id of an unknown volume searches the whole root.
- **A miss now logs the id, the volume and the program** (under `--log missing`), so the next
  bundle names what still goes unresolved instead of only counting it.

Also in this round: Spotlight's indexers (`searchd`, `corespotlightservice`,
`spotlight.IndexAgent`) are out of the pruned list - the index behind Recents and Files' search
is theirs, and a provider with no index answers "content unavailable" rather than an empty
list.
## Moving files between Android and iOS

iOS's root is the app's `files/root`, so no protocol is needed to move a file across: one
program writes to both. Three ways to do it:

- **Settings → Files between Android and iOS** (`TransferActivity`): a file manager over the
  iOS tree that opens at **the guest's root**, the whole of iOS at the paths iOS itself uses, so
  that a path names the same file in both systems. (It used to open inside
  `/private/var/mobile/Media`, which showed that one folder's files and nothing else, so the two
  trees unrelated.) Its menu jumps back to the top or to "My iPhone" - the Files app's own
  local storage, found through the container manager's metadata rather than assumed at a fixed
  path, and absent until the Files app has run once. It has a back button, the path as
  breadcrumbs, a per-entry menu
  (open, copy to Android, delete), hidden files behind an option, and the two directions of a
  copy at the bottom ("Send here" takes any Android file into the folder shown; "Copy all to
  Android" takes the folder's files, a folder's own included, into Android's `Download/iDroid`).
- **The system's file picker**: the app offers iOS as a storage volume (`IosFilesProvider`, a
  `DocumentsProvider`), so any app's open/save dialog, and Android's own Files app, can read a
  file from iOS or save one into it.
- **By hand**: `adb push` into `/data/data/dev.idroid.panel/files/root/private/var/mobile/Media`
  (`run-as dev.idroid.panel` on a debug build).

A file written from Android has no owner attribute (only `ikernel` writes those, for the
guest's own calls), so iOS sees it as owned by the host user the app's uid maps to. Files are
made readable and writable for everyone for that reason (0666, 0777 for a directory).

## How long it takes

On the test phone (Adreno 840), preparing the firmware takes about two minutes after the download,
and the first boot reaches the Home Screen in about 40 seconds; later boots take under a minute. A
first boot still short of the Home Screen after several minutes is stuck, not loading: report it
with the logs.

## What a device needs

The first-run guide checks these; a device with a red item cannot run iDroid for now, and needs
no issue.

| Requirement | Notes |
| --- | --- |
| LSE atomics | Older cores such as Cortex-A73/A53 (the Snapdragon 685's) lack them and **will not be supported**: iOS has about a million of these instructions, and doing them in software would make it too slow (#17). |
| Linux 5.13 or later, or a 5.10 kernel with the PAC key-control prctl backported (e.g. Android 5.10 GKI); 5.10 where the processor has no PAuth | Only a system update from the maker can bring a newer kernel; an app cannot (#33). |
| 8 GB of memory | |
| 50 GB of free storage | |

Processors without `paca`/`pacg` (such as the Dimensity 9500): #68 removed that requirement in
[v0.3](https://github.com/tiann/iDroid/releases/tag/v0.3) (#20).

## GPU

| GPU | State |
| --- | --- |
| Adreno | Mostly supported: the test phone has an Adreno 840, and the first-boot problem on the 750, 825, 829 and 830 is fixed in v0.2. The Adreno 740 (Snapdragon 8 Gen 2), whose Qualcomm driver is below the floor, draws through Mesa's Turnip, which the package carries ([docs/gpu/adreno-740-turnip.md](docs/gpu/adreno-740-turnip.md)). Some models fail the GPU check (the Snapdragon 7 Gen 4's, #61). |
| Mali | GPU rendering has been tested on Mali-G715 (Pixel 9a and Pixel 9 Pro XL), Mali-G2 Ultra NX (Dimensity 9600 Pro), and Mali-G925-Immortalis (Xiaomi 15S Pro). Drivers without `VK_EXT_robustness2::nullDescriptor` use guarded texture accesses (#103, #541). `logicOp` and `dualSrcBlend` are optional too: a driver without them is above the floor where it meets the rest of it, and only a pipeline that asks for another logic operation, or whose fragment function declares a second colour output (`[[color(0), index(1)]]`), whether or not a blend reads it, is refused (#28). |
| PowerVR | Supported on the C-Series (driver 26.1, tested on the Pixel 11 Pro XL): `shaderOutputViewportIndex` is optional (#21) and `BGRA8Unorm` storage goes through an RGBA8 view (#121). A screen opened for the first time can still stall while the driver compiles its pipelines; the pipeline cache (#22) spares the next time. Tracked in #16. |

One PowerVR D-Series limitation is known and accepted (#663): a shader that takes a derivative
(or an implicit texture LOD) of a color it fetched from the framebuffer can draw a wrong pixel
along a triangle's edge. Such a device reports `shaderTileImageReadFromHelperInvocation` false,
so the on-chip tile read (`VK_EXT_shader_tile_image`) returns Vulkan's *poison* in an edge's
helper lane, where the slower sampled path would read the correct texel. A plain
`[[color(n)]]` fetch that does not feed a derivative is unaffected; the fault needs that
narrow shader shape and a triangle edge in the same pixel.

That is the case when the guide's "Graphics" item says the GPU cannot draw for iOS. To ask for a
GPU, give its tracking issue a 👍 or write in
[Discussions](https://github.com/tiann/iDroid/discussions/categories/ideas), rather than opening
an issue.

## The signing key

The project's signing key stays private: any APK signed with it installs as an update over the
official app. Sign your own builds with your own key and package name
([TRADEMARKS.md](TRADEMARKS.md)); the official app's logs need no rebuild (#57).

## How to report

Long-press iDroid's icon → **Settings** → **Share logs**, after the problem and before opening the
app again (each boot overwrites the log), and attach the ZIP file to a
[bug report](https://github.com/tiann/iDroid/issues/new/choose). A report without logs is closed
after a week.
