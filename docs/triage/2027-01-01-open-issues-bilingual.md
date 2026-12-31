# iDroid — Open Issue Digest / iDroid 未关闭 Issue 汇总

Snapshot 2027-01-01 (UTC), **tiann/iDroid**, `state=open`. Counts are taken from the issue list returned by the API at that moment; labels are quoted as filed, not re-triaged.

快照时间 2027-01-01（UTC），仓库 **tiann/iDroid**，`state=open`。数字取自当时 API 返回的 issue 列表；标签按报告时的原样引用，未重新分诊。

## At a glance / 一眼看全

| | EN | 中文 |
|---|---|---|
| Open issues | **251** | **251** 条 |
| Themes | **10** | **10** 个主题 |
| Largest theme | GPU, 66 (26% of all) | GPU，66 条（占 26%） |
| Newest report in set | 6304, 2026-12-31 | 6304，2026-12-31 |
| Oldest still open | 16 | 16 |

Triage labels run as `bug` plus one verdict: `triage:bug`, `triage:needs-info`, `triage:fixed`, `triage:fixed-on-main`, `triage:error`, `triage:duplicate`. Their counts are not reported here, because the verdict is a maintainer decision rather than a property of the report — and several that say fixed (6255, 6181, 5197) are still sitting in the open list.

分诊标签是 `bug` 加一个结论：`triage:bug`、`triage:needs-info`、`triage:fixed`、`triage:fixed-on-main`、`triage:error`、`triage:duplicate`。这里不报它们的数量，因为结论是维护者的判断、不是报告的属性——而且标了 fixed 的那几条（6255、6181、5197）现在还挂在未关闭列表里。

## Themes / 主题

One issue, one theme, so the counts sum to the open total. Routing rule: a named driver mechanism outranks plain slowness; an app that opens but misbehaves is app, one that dies is crash; anything that never reaches the desktop is boot; macOS guest plumbing is macos even when the symptom is visual.

每条 issue 只归一个主题，故合计等于未关闭总数。分派规则：点到了驱动机制的一律进 GPU，只讲慢的进性能；能打开但行为不对算应用，直接死掉算崩溃；进不去桌面算启动；macOS 客户机底座问题算 macos，即使表面是画面问题。

### 1. GPU drivers and the rendering pipeline / GPU 驱动与渲染管线 — 66

The largest theme by a wide margin, and almost all of it is one long argument about the driver stack: Turnip and PanVK on Adreno, Mali and Xclipse, pipeline-creation stalls, refused render-target formats, and IOSurface imports that never reach the screen. Recent titles carry measurements rather than adjectives — 844 ms frame spikes and 5.4 s stalls on Xclipse 540 (5821), 7–16% of frames one refresh late on Adreno 730 (5237), 1.76 s pipeline stalls with 100% rt-import refusals on MT6899 (3672).

基数最大的一类，且几乎全是围绕驱动栈的一场长辩论：Adreno 上的 Turnip 与 PanVK、Mali 与 Xclipse、管线创建停摆、被拒的渲染目标格式、进不了屏幕的 IOSurface 导入。近期标题带的是真实测量而不是形容词——Xclipse 540 上 844ms 帧尖峰与 5.4 秒停摆（5821）、Adreno 730 上 7–16% 的帧迟一个刷新（5237）、MT6899 上 1.76 秒管线停摆且 100% rt-import 被拒（3672）。

- 6206 — PanVK 在 Mali-G78（Galaxy S21 FE / Exynos 2100）上持续卡顿，每次启动后管线停摆、严重发热
- 6028 — 0.14.1：卡在苹果标志，Mali-G78 上报 ERROR_DEVICE_LOST
- 6243 — QQ 人脸验证预览全黑：IOSurface 平面纹理被拒（rt-unbuilt-iosurface-texture）
- 5821 — Xclipse 540：帧尖峰最高 844ms、5.4 秒管线停摆、100% 区域导入被拒
- 3672 — MT6899：18 倍 CPU 绑核抖动、1.76 秒管线停摆、持续 100% rt-import 被拒
- 4170 — Pixel 8 Pro：驱动在 vkCreateGraphicsPipelines 里 SIGSEGV
- 5302 — Adreno 830：拒绝 Unity MTLAIR v1 游戏（Dragon Nest），Container(BadMagic)

All numbers / 全部编号: 6243, 6233, 6206, 6165, 6028, 6000, 5995, 5985, 5873, 5864, 5849, 5844, 5821, 5814, 5709, 5703, 5662, 5653, 5637, 5567, 5561, 5541, 5536, 5499, 5389, 5377, 5368, 5302, 5284, 5271, 5237, 5219, 5044, 4974, 4924, 4817, 4803, 4802, 4765, 4721, 4630, 4628, 4621, 4564, 4562, 4551, 4470, 4170, 4167, 4157, 4146, 4129, 4119, 4059, 3862, 3672, 3347, 2679, 2628, 1698, 612, 514, 258, 61, 28, 16

### 2. Performance, heat and frame pacing / 性能、发热与帧节奏 — 34

Cases where the complaint is speed, heat or battery without a named driver mechanism: the whole UI is slow (5487), app open/close freezes on Adreno 825 (5448), idle CPU is pinned (5473), the phone heats up while a macOS app runs (5877, 5869), games cost too much power (5754).

只讲速度、发热或耗电、没有点名驱动机制的那些：整个界面都慢（5487）、Adreno 825 上开关应用冻结（5448）、空闲 CPU 被钉高（5473）、跑 macOS 应用时手机发烫（5877、5869）、游戏功耗过高（5754）。

- 6021 — Galaxy S22 Ultra（Exynos 2200 / Xclipse 920）界面极慢、无响应
- 5448 — iQOO Z10 Turbo Pro（Adreno 825）开关应用时冻结
- 5473 — 骁龍 8 Gen 3：空闲 CPU 占用高、内存上报不一致
- 5877 — macOS 跑抖音时手机发烫
- 5754 — 游戏功耗与卡顿异常，附实时日志

All numbers / 全部编号: 6268, 6021, 5930, 5883, 5877, 5869, 5800, 5796, 5754, 5720, 5684, 5581, 5553, 5521, 5505, 5487, 5473, 5468, 5452, 5448, 5244, 5084, 4989, 4959, 4641, 4637, 4617, 4502, 4475, 4128, 3948, 1479, 1199, 464

### 3. App-level functional failures, not crashes / 应用功能失败（非崩溃） — 33

Apps that open but do not do their job: App Store stuck loading or refusing updates (5888, 5823), the App Store itself crashing on Redmi Turbo 3 (6275), Safari unusable while playing YouTube (5479), and camera, location, torch and photo upload (5239, 5705, 6013).

能打开但干不了活的那些：App Store 一直加载或拒绝更新（5888、5823）、红米 Turbo 3 上 App Store 自身崩溃（6275）、Safari 播 YouTube 时不可用（5479），以及相机、定位、手电筒与发图（5239、5705、6013）。

- 6275 — App Store 在红米 Turbo 3 上反复崩溃
- 5888 — App Store 一直正在加载，内容不显示
- 5823 — App Store 里无法更新应用，只能删了重下
- 5479 — Safari 播 YouTube / YouTube Music 时基本不可用，页面反复自我重载
- 5705 — 红米 K80 至尊版更新 0.13.0 后定位不可用
- 5239 — Moto G54 上锁屏和通知中心都打不开手电筒

All numbers / 全部编号: 6286, 6275, 6255, 6254, 6081, 6013, 5976, 5949, 5888, 5875, 5823, 5722, 5705, 5697, 5479, 5447, 5343, 5267, 5239, 5197, 5011, 4970, 4801, 4565, 4552, 4497, 4426, 4336, 4180, 4164, 2454, 1006, 859

### 4. System UI, icons and Liquid Glass / 系统界面、图标与液态玻璃 — 24

Springboard-level visuals: broken or flickering icons (6271, 5873, 6139), Dynamic Island sitting too high or not hugging the camera cutout (6012, 5891, 5994), control-centre black blocks (5859), a status-bar and security-zone conflict (5300), and one report that names the culprit — iconservicesagent aborting on an index-buffer failure (4620).

桌面级别的视觉：图标破碎或闪烁（6271、5873、6139）、灵动岛过高或不贴合前摄开孔（6012、5891、5994）、控制中心黑块（5859）、状态栏与安全区冲突（5300），以及一条直接点出元凶的——iconservicesagent 因索引缓冲创建失败而 abort（4620）。

- 6271 — 图标显示错乱
- 5873 — 黑屏闪烁、液态玻璃错位、图标损坏，Adreno 上掉帧严重
- 6012 — 灵动岛与状态栏位置过高
- 5891 — 灵动岛缩小后不贴合前置摄像头开孔
- 5859 — 红米 Turbo 4：控制中心黑方块、设置导航栁发黑、底部黑边
- 4620 — OnePlus 15：iconservicesagent 在 RenderBox 里 abort（无法创建索引缓冲），gpu-probe 显示 0 条管线

All numbers / 全部编号: 6271, 6257, 6182, 6139, 6012, 5994, 5963, 5891, 5866, 5859, 5834, 5721, 5688, 5671, 5494, 5453, 5330, 5300, 5241, 4769, 4620, 3715, 2451, 400

### 5. App and guest crashes / 应用与客户机崩溃 — 23

Crashes with a named process or signal: WeChat crash-looping with EXC_BREAKPOINT (6231), Duolingo (5734), 部落冲突 (5486), Instagram / TikTok / WhatsApp (5272), Blender on Mali-G925 (5686), Spotify followed by jetsam pressure (5435).

点名了进程或信号的崩溃：微信以 EXC_BREAKPOINT 循环崩（6231）、Duolingo（5734）、部落冲突（5486）、Instagram / TikTok / WhatsApp（5272）、Mali-G925 上的 Blender（5686）、Spotify 之后紧接 jetsam 内存压力（5435）。

- 6231 — 微信 8.0.81 登录后循环崩溃（EXC_BREAKPOINT，每次同一 PC）
- 5486 — 部落冲突国际服闪退
- 5272 — 打开 Instagram / TikTok / WhatsApp 即崩
- 5686 — macOS 上 Blender 5.3.1 启动或 Metal 纹理上传时崩溃（Mali-G925）
- 5435 — Spotify 崩溃后电台无法播放，jetsam 内存压力

All numbers / 全部编号: 6231, 6222, 6043, 5942, 5922, 5835, 5780, 5734, 5686, 5486, 5460, 5435, 5272, 5131, 4685, 4569, 4503, 4389, 4369, 3573, 2609, 572, 472

### 6. Connectivity and Apple account sign-in / 连接性与 Apple 账户登录 — 18

Wi-Fi proxy settings that never take effect (6304), HTTPS timing out while plain HTTP works (6022), Apple ID sign-in and 2FA failures (6009, 5670), Wireless CarPlay not finding or not supporting the car (5920, 5729), and sign-in screens that hang (6149).

Wi-Fi 代理设了不生效（6304）、HTTPS 超时而 HTTP 正常（6022）、Apple ID 登录与两步验证失败（6009、5670）、无线 CarPlay 找不到或不支持车型（5920、5729）、登录界面一直转圈（6149）。

- 6304 — Wi-Fi 代理设置无法生效
- 6022 — HTTPS 超时，HTTP 正常
- 6009 — 无法登录 Apple ID，连不上苹果服务器
- 5920 — 无线 CarPlay：2024 宝马 525i 找不到 Galaxy S25
- 6149 — 卡在 Signing In
- 5670 — 两步验证后报 ICLOUD_UNSUPPORTED_DEVICE

All numbers / 全部编号: 6304, 6277, 6149, 6063, 6022, 6009, 5928, 5920, 5886, 5858, 5729, 5670, 5526, 4408, 3806, 2377, 1453, 210

### 7. Boot, init and firmware preparation / 启动、初始化与固件准备 — 17

Never reaching the desktop: kernel panic with automatic reboot (6004), stuck on the Apple logo (2986), a log line reading waiting for desktop ready signal, 3137 seconds (5120), startup stalling at the GPU watchdog with libpenguin.so missing (5760), firmware preparation failing (5861).

进不去桌面：内核 panic 后自动重启（6004）、卡在苹果标志（2986）、日志里写着等待桌面就绪信号 3137 秒（5120）、启动卡在 GPU watchdog 且 libpenguin.so 缺失（5760）、固件准备失败（5861）。

- 6004 — PixelOS 上启动 iOS 时内核 panic 并自动重启
- 5120 — 等待桌面就绪信号 3137 秒
- 5760 — Android 17 上启动停在 GPU/watchdog，libpenguin.so 缺失、音频 socket 被拒
- 5861 — 准备固件时失败
- 2986 — v0.10 回归：PowerVR 正常启动卡在苹果标志（安全模式可进）

All numbers / 全部编号: 6205, 6181, 6004, 5861, 5760, 5492, 5261, 5120, 4420, 4394, 4352, 3925, 3819, 2986, 2630, 1670, 622

### 8. Insufficient information / 信息不足 — 17

Titles that are a word or a device name: Hi (5944), Not working (5847), glitch (5086), ثلاث مشاكل (3203), Its log is files/ikernel.log (2408).

标题只有一个词或一个机型名：Hi（5944）、Not working（5847）、glitch（5086）、ثلاث مشاكل（3203）、它的日志是 files/ikernel.log（2408）。

- 5944 — 标题只有 Hi
- 5847 — 标题只有 Not working
- 5086 — 标题只有 glitch
- 3203 — 标题只有 ثلاث مشاكل
- 2408 — 标题只有 它的日志是 files/ikernel.log

All numbers / 全部编号: 6164, 6051, 6039, 5944, 5847, 5675, 5651, 5628, 5573, 5407, 5086, 4670, 4517, 4392, 3203, 2408, 2379

### 9. macOS guest: system-level failures / macOS 客户机：系统级失败 — 13

Issues inside the macOS guest about its plumbing rather than an app: Homebrew cask DMGs failing because hdiutil mountrandom is unsupported (6219), Office .pkg postinstall failing with PKInstallErrorDomain 112 (5391), WindowServer crashing when the IOSurface table fills (5394), OneDrive setup blocked by EPERM (5804), daemons logging missing paths every few seconds (5075, 5074).

macOS 客户机内部、属于底座而非某个应用的问题：Homebrew cask 的 DMG 因不支持 hdiutil mountrandom 而失败（6219）、Office .pkg 后置脚本报 PKInstallErrorDomain 112（5391）、IOSurface 表满导致 WindowServer 崩（5394）、OneDrive 被 EPERM 挡住（5804）、守护进程每隔几秒刷缺失路径（5075、5074）。

- 6219 — hdiutil attach -mountrandom 不支持，Homebrew cask 的 DMG 装不上
- 5391 — Office 安装包 .pkg 在许可证后置脚本里报 PKInstallErrorDomain 112
- 5394 — IOSurface 表满时 WindowServer 反复崩溃
- 5804 — OneDrive 初始化被 fileproviderd 的 ACL 挡住（EPERM）
- 5209 — 按空格预览图片和视频的功能不可用

All numbers / 全部编号: 6264, 6261, 6219, 5972, 5804, 5394, 5391, 5209, 5119, 5075, 5074, 3870, 2758

### 10. Input: pen, mouse, keyboard, gestures / 输入：手写笔、鼠标、键盘、手势 — 6

Xiaomi Focus Pen doing nothing on iPadOS (6198), mouse input not recognised inside the iOS window (5727), the tvOS keyboard unable to type (6210), keyboard behaviour changing unpredictably (5454), the macOS login screen ignoring the Android soft keyboard (3805), edge-swipe gestures that never reach iOS (87).

小米焦点笔在 iPadOS 上毫无反应（6198）、iOS 窗口内鼠标输入不被识别（5727）、tvOS 键盘打不了字（6210）、键盘行为突变（5454）、macOS 登录界面不认安卓软键盘（3805）、边缘滑动手势传不进 iOS（87）。

- 6198 — iPadOS 上小米焦点笔完全无反应（手指正常，SYSTEM/PANVK 均复现）
- 5727 — iOS 窗口内鼠标输入不被识别
- 6210 — tvOS 键盘输入不了
- 3805 — macOS 登录界面间歇性忽略安卓软键盘
- 87 — 边缘滑动手势永远传不到 iOS

All numbers / 全部编号: 6210, 6198, 5727, 5454, 3805, 87

## Observations / 观察

- **This is a graphics-driver backlog with an emulator attached.** 66 of 251 open issues (26%) are GPU, and they are unusually well instrumented — frame times, stall durations, import-refusal rates. Whoever owns the driver has a benchmark suite in the tracker already.
- **Mali is now as loud as Adreno.** PanVK on Mali-G78 (6206, 6028), Mali-G57 (4146, 4167), Mali-G615 (5044, 5084), Mali-G710 (4157, 4059), Mali-G720 (3672, 4119) and Xclipse (5821, 2628) all appear with numbers.
- **Most boot reports say only that it did not start** (3819, 4352, 4394, 2630). A boot-log template would convert them into GPU or firmware issues almost for free.
- **App Store instability recurs across three versions** (5888, 5886, 5823, 6275) and still has no single thread.
- **The macOS guest is thin but deep**: 13 issues, each naming a system component — hdiutil, PKInstallErrorDomain, WindowServer, fileproviderd, cfprefsd, securityd.

- **这是一份挂着模拟器外壳的图形驱动积压单。** 251 条未关闭里有 66 条是 GPU（26%），且报告质量异常地高——帧时间、停摆时长、导入被拒比例都在。谁维护驱动，就等于在 tracker 里拿到了一套现成基准。
- **Mali 现在和 Adreno 一样响。** Mali-G78（6206、6028）、Mali-G57（4146、4167）、Mali-G615（5044、5084）、Mali-G710（4157、4059）、Mali-G720（3672、4119）与 Xclipse（5821、2628）都带着数字出现。
- **多数启动报告只说了「没启动」**（3819、4352、4394、2630）。一个启动日志模板几乎免费就能把它们变成 GPU 或固件问题。
- **App Store 的不稳定横跨三个版本**（5888、5886、5823、6275），至今没有一条主线。
- **macOS 客户机少而深**：13 条，每条都点名了一个系统组件——hdiutil、PKInstallErrorDomain、WindowServer、fileproviderd、cfprefsd、securityd。

## Method / 统计口径

- Source: `list_issues`, `tiann/iDroid`, `state=OPEN`, `orderBy=CREATED_AT DESC`, 100 per page, three pages; `totalCount` 251, `hasNextPage=false` on the third page.
- Every number appears in exactly one theme; the generating script asserts this and the 251 total before writing.
- Representative lines paraphrase the report; the number lists keep the original issue numbers. Parenthetical notes are this digest's, not the reporter's.

- 数据来源：`list_issues`，`tiann/iDroid`，`state=OPEN`，`orderBy=CREATED_AT DESC`，每页 100 条、共三页；`totalCount` 251，第三页 `hasNextPage=false`。
- 每个编号只出现在一个主题里；生成脚本在写入前断言这一点以及 251 的总数。
- 代表条目是对报告的简述，编号列表保留原编号；括号内注解由本汇总添加。
