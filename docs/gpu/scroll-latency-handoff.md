<!-- SPDX-License-Identifier: GPL-3.0-or-later -->
# iDroid 滑动跟手延迟交接

2026-12-19 · 客体 iOS 27.2.1（24B156，iPhone14,7）· 范围为持续拖动和换向

## 接手先看

**本轮到此停止。** 小米 17 上，输入到客体合成提交的最大一段耗时，发生在合成端收到应用更新之后、开始使用该输入之前。主屏 60 Hz 等 **18.58 ms**，120 Hz 等 **10.78 ms**。多数更新赶得上前一次合成的开始时刻，却被下一次合成使用。现有证据指向 UIKit 与 Core Animation 的目标帧选择。尚未找到能安全、通用地省下这一拍的接口。

- **保留已合入的显示调度和 GPU 改进。** 它们能减少漏刷新。继续调提交后的显示时间，无法改变已提交画面选用的输入。
- **[草稿 #3563][pr3563] 不合并。** 它通过 Hook 提前目标帧，验证了潜在收益，依赖私有方法，且设置列表出现长帧退化。实验代码取自 `perf/home-frame-spike` 分支的 [3149a16b][spike]。默认 APK 不包含实验库。
- **无 Hook 的触屏校准也停止。** 单次短对照中，注入到提交的中位数减少约 2.7 ms，画面换向减少约 1.8 ms。按波动处理，没有证据表明省掉了一个周期。不继续调参数或重复跑分。
- **重新启动研究的条件**是找到一个受支持的机制，能让同一批真实输入被更早一次合成采用，并说明整批一致性、资源同步和连续出帧如何保证。后续工作从当时最新的 `main` 独立开始。

## 时间花在哪里

以下为小米 17 的历史基线 `input19`。Android 16，Adreno 840，系统 Vulkan，780 × 1700 @2，原包 D 测试版（`3f05391b` 加 #3186），启用 `--adaptive-phase`。这些数字只描述该测试环境。主屏两档分别有 1,300 和 2,590 个匹配样本。各段分位数独立计算，不能直接相加。

| 主屏稳态拖动，单位 ms | 60 Hz P50 | 120 Hz P50 |
|---|---:|---:|
| Android 注入 → 客体 HID 入队前 | 0.62 | 0.64 |
| HID → 应用主线程收到转发通知 | 0.93 | 0.87 |
| 主线程收到通知 → 发出首条带该输入标记的更新 | 4.74 | 4.00 |
| Mach 消息入队 → 合成端取出首条更新 | 0.041 | 0.025 |
| **收到首条更新 → 使用该输入的合成开始** | **18.58** | **10.78** |
| 合成开始 → SwapEnd | 3.87 | 3.07 |
| **注入 → SwapEnd** | **28.66** | **19.59** |
| SwapEnd → Android 图层呈现 | 32.65 | 21.73 |
| 注入 → Android 图层呈现 | 61.26 | 41.25 |

**以 60 Hz 的一帧为例。** 在 `a60_1` 的第 889 次 swap 中，以注入为零点，7.31 ms 收到首条更新，7.44 ms 收齐同标记的 18 条消息。9.23 ms 开始的合成仍使用更早的输入。25.89 ms 开始的下一次合成才用上这批更新，29.02 ms 提交，64.59 ms 在 Android 图层呈现。

三组证据指向目标帧的选择。

1. 主屏常见的 18 条同标记消息批次里，60 / 120 Hz 有 97.3% / 98.0% 在前一次合成开始前收齐，余量中位数为 1.77 / 2.35 ms。设置列表通常只有一条，收到后仍等 18.68 / 10.71 ms。**收齐消息只能证明到达，不能证明整棵图层树、GPU 写入及相关 fence 均已就绪。**
2. Perfetto 中，从收齐消息到合成开始，合成线程处于可运行却等不到 CPU 的时间中位数只有 0.18 / 0.15 ms。该窗口还包含上一次合成的工作。翻页边缘的主线程耗时峰值会让部分批次迟交，应单独分析。
3. `input21` 在 60 Hz 用 `UIUpdateInfo` 回调独立对齐事务。`modelTime` 到 `completionDeadlineTime`、再到 `estimatedPresentationTime` 各隔一拍。实际使用该输入的合成通常在完成截止后约 0.05 ms 开始。预计呈现时间与 Android 图层实际呈现时间应分别记录。

### 指标口径

- 一拍 `T` 取实测图层周期，60 / 120 Hz 约为 16.67 / 8.33 ms。长间隔指相邻图层呈现相隔至少 `1.5T`。漏刷新按空缺的刷新槽位计数，一次长间隔可能漏掉多次刷新。
- 使用约 240 Hz 的 Android 注入手势，每 600 ms 换向。按输入时间标记关联 HID、应用事务和 swap。主线程通知来自转发链推断，合成开始取合成定时器通知后的时间标记。`SwapEnd` 代表客体提交，后面还有 GPU 工作、显示复制及 SurfaceFlinger 接收和呈现。
- 换向延迟用画面像素位移改变方向的时刻和实际图层呈现时间估算。它独立于事务标记，和逐帧注入延迟使用不同样本。两者都不含物理触控采样、面板扫描及发光。按下到首次持续移动另含手势识别和位移阈值，需单独统计。

## 哪些改动影响了什么

| 工作 | 观察与处理 |
|---|---|
| [#2617][pr2617]（`12044072`）和 [#3356][pr3356]（`2e849b61`） | 已合入。用真实呈现反馈对齐客体节拍，按整帧安排显示。后续已移除固定 4.5 ms 预算，改用实测交付耗时，支持可选自适应相位。一起平移应用和合成器的时钟，仍会保留两者的相对间隔。 |
| [#3186][pr3186] 经 [#3422][pr3422]（`ab9709aa`）合入 | 写入方提交 GPU 工作后即可安排显示复制，保留同步。120 Hz 主屏十分钟、72,004 个刷新槽中，漏刷新从 796 降到 281。另一次换向测量中，中位数仅提前 0.87 ms。 |
| [#3510][pr3510]、[#3511][pr3511]、[#3513][pr3513] | 在 `ab9709aa` 上分别对照 GPU host 直连、减少分配、IPC 与调度改动。120 Hz 八种组合中，收到更新到合成开始的中位数为 10.61–10.78 ms。三项全开仍有 1,253/1,278 批在前一拍收齐。每个组合一轮，无法据此为小差异排名。 |

### 试过的选帧路线

**公开请求与单独提前开始。** 在这套客体上，421 次请求 `UIUpdateLink.wantsImmediatePresentation` 后读回均为假，未观察到启用，无法评价其他环境的效果。另一轮只提前创建帧，418 批中 407 批在提交时仍写回原截止时间。其中 405 批在模型时刻前已收齐，407 批的合成等待中位数仍为 18.50 ms。单改唤醒或开始时间不足以决定最终提交目标。

**改写私有 Mach 消息中的调度时间。** 提前后，60 / 120 Hz 长间隔占比从 0.69% / 1.30% 升至 6.90% / 3.90%。在可配对的整批提前后立即回退的样本里，64/64 和 54/56 次出现长间隔。原目标 10、11、12 若逐批切换成 9、11、11，就会空出第 10 拍、挤在第 11 拍。负载也会触发回退，不能把所有损失都归因于切换。放弃修改私有消息的路线。

**#3563 的 Hook 实验。** [实验代码][spike]在选定客体进程中加载动态库，替换 `UIScrollView`、`CATransaction`、`CADisplayLink` 等私有方法，用嵌套事务隔离自动提交约束，在拖动期间一起提前帧开始、完成截止和提交时间。主屏另有延迟回收小组件的逻辑。变更会影响同一主线程事务内的其他动画，无法覆盖自绘渲染循环。

| 小米 17，历史对照 → 草稿，P50 | 收到更新 → 合成开始 | 注入 → SwapEnd | 换向 → 图层反向呈现 | 长间隔 / 总间隔 |
|---|---:|---:|---:|---:|
| 主屏 60 Hz | 18.67 → 2.03 ms | 28.60 → 12.27 ms | 59.75 → 45.51 ms | 5/510 → 1/659 |
| 主屏 120 Hz | 10.76 → 2.33 ms | 20.23 → 11.18 ms | 40.86 → 31.43 ms | 19/1300 → 9/1313 |
| 设置 60 Hz | 18.68 → 3.27 ms | 27.43 → 12.32 ms | 60.46 → 44.65 ms | **2/658 → 11/649** |
| 设置 120 Hz | 10.71 → 2.43 ms | 18.22 → 10.28 ms | 38.07 → 30.20 ms | 14/1307 → 7/1074 |

主屏 60 Hz 对照取自 `input26` 的 `scope60`（`margin=200`，`default`），120 Hz 取自 `input20` 的 `K120a`，设置列表取自 `input19` 的 `settings`。内核版本、时长和温度有差异，仅用于估计潜在收益。

Pixel 6（Android 17，Tensor，Mali-G78，现有 0.9 版）使用同一库，60 Hz 录屏轨迹拟合约 84 → 78 ms。录屏采样相隔 33–50 ms，缺少逐帧 SurfaceFlinger 呈现时间。不能据此确认跨机收益，也不能与小米的图层数据直接比较。

## 最后一轮无 Hook 校准为何停下

小米 17 主屏 60 Hz，原包和相同的内核、GPU host 只读打点。用 12,229 个历史输入事件估算虚拟触屏时序配置，临时替换该配置，保留真实事件时间和消息内容。先校准组 `cal60`、后原配置 `ref60`，各 9 秒、各 13 次可用换向。表中按原配置到校准排列。

| 指标 | 原配置 | 校准 |
|---|---:|---:|
| 模型时刻所选输入样本的年龄 P50 | 8.35 ms | 5.70 ms |
| 收到更新 → 合成开始 P50 | 18.48 ms | 15.88 ms |
| 收到后不足半拍即开始合成的帧数 | 6/473 | 7/472 |
| 注入 → SwapEnd P50 / P90 | 28.66 / 30.80 ms | 25.97 / 28.41 ms |
| 换向 → 图层反向呈现 P50 / P90 | 62.59 / 67.57 ms | 60.78 / 66.80 ms |
| 图层长间隔 / 总间隔 | 1/479 | 2/478 |

**数据支持“选到了更新的输入样本”，不足以证明“同一批更新被提前一拍合成”。** 在所有能关联输入和首条更新的稳态帧中，直接用 `comp − txRX < T/2` 计数，比例几乎没变。半拍是描述分布的辅助界线，不能单独判定目标帧。单次同机短对照无法排除相位、顺序和运行波动。停止这条路线。

复核时注意，`stages.py` 只在两个调度标记相差一个周期的 ±5% 以内时才保留它们。两组保留样本的 `mark2 − mark1` 中位数都为 16.6666 ms，受预筛选约束。不能据此声称每一帧都保持了一拍。上表半拍计数不要求命中这两个标记。

## 给下一位工程师

**先做只读核对。** 如果有新的接口证据，沿虚拟显示驱动到 UIKit / Core Animation 查清上层如何协商帧目标。当前未确认任何 IOMobileFramebuffer 属性能直接缩短这一拍。先回答哪个受支持的信号能在事务生成前改变目标、哪一端消费它、如何验证同一输入标记进入更早的一次合成。若只能移动全局时钟或改变样本年龄，到这里即可停止。

| 代码入口 | 关注点 |
|---|---|
| [PanelView.java][view]、[PanelLink.java][link]、[iokit.cpp][iokit] | `onTouchEvent`、`sendContacts`、`touch`、`touch_from_host` 传递输入和原始时间。 |
| [iokit.cpp][iokit]、[frame_phase.h][phase] | `sync_display_timing`、`frame_info_tell` 和显示反馈控制客体周期与相位。追踪对上层的实际影响。 |
| [iokit.cpp][iokit]、[frame_pace.h][pace] | `SwapEnd` 进入显示队列。`show_swaps`、`frame_info_asked_glass` 与 `FramePace` 安排已提交帧的呈现。 |
| [display.c][display]、[Frame timing][timing] | `timeline_target`、`apply`、`glass_main` 关联 Android 时间线、事务和实际呈现反馈。 |

如果新机制满足上述前提，再考虑实机验证。

1. 保留真实输入和显示时钟，遵守 GPU 与显示 fence。排除动态库注入、替换系统方法、改写私有消息、伪造设备身份、按应用或机型设白名单、硬编码毫秒数。
2. 同一批更新选择同一目标，目标连续递增。说明如何处理迟交、过载、松手、取消、切换应用和刷新率变化，避免回退造成空槽或两批争用同一拍。
3. 在不同厂商设备上覆盖主屏和设置列表，按实际支持的 60 / 120 Hz 比较。核对同一输入对应的合成帧、换向画面、P50 / P90、长间隔和漏刷新。检查图标、小组件、松手动画及其他窗口是否正确。建议以能稳定提前约一拍、流畅度与画面无退化作为进入产品评审的条件。

## 收尾与资料位置

- 小米 17 保留用户指定的 `dev.idroid.panel` 测试版。最后一次收尾核对了 APK、9 个库文件（含备份）、原触屏配置和三项刷新设置（均为 60）。`ikernel.args` 为 `--adaptive-phase`，已移除 `gpu-host.args`，重启后 SpringBoard 未加载实验库。旧的 `idroid-scroll-frame.dylib` 和 `idroid-home-frame.dylib` 曾留在磁盘，未核实已删除。以最后一次收尾为准，早期单次加载记录已经过期。
- Pixel 6 保留原 APK 和数据，已恢复启动参数并清理临时实验文件。
- 下列路径相对仓库根目录。**`build/` 被 Git 忽略，仅在原工作机上可查。** 换机器后可直接使用本文中的表。不要把原始日志、设备截图、固件内容或实验库放入仓库或交接包。

| 工作机资料 | 用途 |
|---|---|
| `build/bench3186/README.md` | 十分钟漏刷新对照 |
| `build/input19/` 下的 `overview.csv`、`frames.csv`、`switches.csv`、`start.csv` | 基线分段、第 889 帧、逐帧切换、起滑 |
| `build/input20/` 下的 `overview.csv`、`deadlines.csv`、`stages.py` | 三个 PR 的八种组合、收齐时间和标记筛选 |
| `build/input21/data/request60/matched-swaps.csv`、`build/input21/logs/atomic.txt`、`build/input22/logs/replay.txt` | 公开接口、创建帧与提交约束、目标冲突回放 |
| `build/input37/README.md`、`build/input37/logs/*-result.json` | Hook 对照、历史基线来源、Pixel 录屏限制 |
| `build/nohook/logs/compare.json`、`build/nohook/data/{ref60,cal60}/` 下的 `segments.csv`、`luma.json`、`summary.json` | 最后一轮的分段、换向和完整呈现间隔统计 |
| `build/nohook/logs/after-clean.json`、`build/scroll-pixel-final/logs/restored.json` | 两台设备的收尾记录 |

**离线复核。** 原工作机上的 `build/scroll-latency-handoff.zip` 包含本文、基线与 PR 对照表，以及最后一轮的匿名时长数据。该压缩包未提交到仓库。持有交接包时，解压后在同一目录运行 `python3 check.py`，可用 Python 3 标准库复算最后一轮表格。帧、换向和图层间隔各有独立样本集，不能按行号对齐。缺失的模型时间留空。

在原工作机上也可以进入 `build/nohook/` 运行 `python3 results.py`。它只读取已有 CSV 和 JSON 并重写 `logs/compare.json`，无需连接设备。`experiment.py` 会改动设备，交接复核无需运行。

[pr2617]: https://github.com/tiann/iDroid/pull/2617
[pr3356]: https://github.com/tiann/iDroid/pull/3356
[pr3186]: https://github.com/tiann/iDroid/pull/3186
[pr3422]: https://github.com/tiann/iDroid/pull/3422
[pr3510]: https://github.com/tiann/iDroid/pull/3510
[pr3511]: https://github.com/tiann/iDroid/pull/3511
[pr3513]: https://github.com/tiann/iDroid/pull/3513
[pr3563]: https://github.com/tiann/iDroid/pull/3563
[spike]: https://github.com/tiann/iDroid/tree/3149a16b772a0dd7d1d6db8086e238a621e0ab68/spikes/scroll-frame
[view]: https://github.com/tiann/iDroid/blob/0cad149caccd0470dbce3bb2d3d03ea66ce12497/app/src/dev/idroid/panel/PanelView.java#L2411
[link]: https://github.com/tiann/iDroid/blob/0cad149caccd0470dbce3bb2d3d03ea66ce12497/app/src/dev/idroid/panel/PanelLink.java#L171
[iokit]: https://github.com/tiann/iDroid/blob/0cad149caccd0470dbce3bb2d3d03ea66ce12497/kernel/iokit.cpp
[phase]: https://github.com/tiann/iDroid/blob/0cad149caccd0470dbce3bb2d3d03ea66ce12497/kernel/frame_phase.h
[pace]: https://github.com/tiann/iDroid/blob/0cad149caccd0470dbce3bb2d3d03ea66ce12497/kernel/frame_pace.h
[display]: https://github.com/tiann/iDroid/blob/0cad149caccd0470dbce3bb2d3d03ea66ce12497/app/jni/display.c
[timing]: https://github.com/tiann/iDroid/blob/0cad149caccd0470dbce3bb2d3d03ea66ce12497/gpu/README.md#frame-timing
