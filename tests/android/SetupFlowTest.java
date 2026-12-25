// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Deterministic integration tests for the setup guide's production state machines:
 * {@link SetupNavigation}, {@link SetupRules} and {@link GpuProbeSession}, driven with explicit
 * animation and probe callbacks instead of sleeps or Android views.
 */
public final class SetupFlowTest {
    private static final String PHONE = "phone";

    private enum Step { WELCOME, DEVICE, GPU, BACKGROUND, FIRMWARE, FIRST_BOOT }

    private enum Verdict {
        YES(false), APPS(false), FAILED(true);

        final boolean cpuRendering;

        Verdict(boolean cpuRendering) {
            this.cpuRendering = cpuRendering;
        }
    }

    public static void main(String[] args) {
        probeStartsBackThenCompletionKeptOnReturn();
        gpuDeviceGpuWhileProbeRunningReusesProbeAndDefersCallback();
        gpuFailureRetryNeverEnablesNextOrAdvances();
        rapidNextTapsQueueAndRespectFailedValidation();
        rapidBackNextDuringAnimationStayConsistent();
        staleCallbackAfterTimeoutAndRetryIsIgnored();
        exceptionMapsToRetryableFailureNotStuckSpinner();
        failedRequiredCheckCannotBeBypassedByAlternativePath();
        restoredBackgroundDoesNotExposeFirmwareBeforeGpuCheck();
    }

    /** 1: GPU probe starts -> Back -> completion while away -> return shows cached answer. */
    private static void probeStartsBackThenCompletionKeptOnReturn() {
        Harness h = new Harness(Step.DEVICE);
        check(h.visible == Step.DEVICE && h.progress == 20 && h.nextEnabled, "device start");
        h.forward();
        h.fadeOutDone();
        check(h.visible == Step.GPU && h.progress == 40, "GPU page not visible");
        check(!h.nextEnabled && !h.retryVisible, "spinner controls");
        check(h.exec.tasks.size() == 1 && h.session.isProbing(PHONE), "probe not running");

        // Back while the GPU page's fade-in is still animating is queued, then applied.
        h.back();
        check("in".equals(h.phase), "back ran during animation");
        h.fadeInDone();
        check("out".equals(h.phase), "queued back did not start after fade-in");
        h.fadeOutDone();
        check(h.visible == Step.DEVICE && h.progress == 20, "back did not reach device");
        h.fadeInDone();
        check(h.phase.equals("idle") && h.visible == Step.DEVICE, "device not settled");

        // The probe finishes while the user is on another step; the result is cached.
        h.exec.probeResponse = Verdict.YES;
        h.exec.run(0);
        h.scheduler.runPosted();
        check(h.session.result(PHONE) == Verdict.YES, "result lost while away");
        check(h.visible == Step.DEVICE && h.progress == 20, "stale callback changed page");
        check(h.events.size() == 1 && "phone:YES:false".equals(h.events.get(0)), "callback count");

        // Returning to GPU reuses the cached result and does not start another probe.
        h.forward();
        check("out".equals(h.phase) && h.visible == Step.DEVICE && h.progress == 20,
                "destination drew before fade-out finished");
        h.fadeOutDone();
        check(h.visible == Step.GPU && h.progress == 40 && h.nextEnabled, "cached GPU result missing");
        check(h.exec.tasks.size() == 1, "returning restarted the probe");
        h.fadeInDone();
        check(h.phase.equals("idle") && h.visible == Step.GPU && h.progress == 40,
                "GPU page not settled");
    }

    /** 2 and 8: GPU -> Device -> GPU during a probe, and a valid callback during that transition. */
    private static void gpuDeviceGpuWhileProbeRunningReusesProbeAndDefersCallback() {
        Harness h = new Harness(Step.GPU);
        check(h.visible == Step.GPU && h.progress == 40, "GPU start");
        check(h.exec.tasks.size() == 1 && !h.nextEnabled, "initial probe/controls");

        h.back();
        h.settle();
        check(h.visible == Step.DEVICE && h.progress == 20, "did not reach device");
        check(h.session.isProbing(PHONE) && h.exec.tasks.size() == 1, "probe stopped on leaving GPU");

        h.forward();
        h.fadeOutDone();
        check(h.visible == Step.GPU && h.progress == 40, "returning GPU page");
        check(h.exec.tasks.size() == 1, "returning to GPU duplicated the running probe");
        check(h.session.isProbing(PHONE) && !h.nextEnabled, "running probe controls");
        check("in".equals(h.phase), "expected fade-in");

        // Valid completion while the return transition is still animating: defer the re-render
        // until navigation has settled, without losing the result.
        int renders = h.renderCount;
        h.exec.probeResponse = Verdict.YES;
        h.exec.run(0);
        h.scheduler.runPosted();
        check(h.session.result(PHONE) == Verdict.YES, "callback result not stored");
        check(h.deferredProbeRefresh, "callback did not defer during animation");
        check(h.renderCount == renders, "callback rendered during animation");
        check(!h.nextEnabled && h.visible == Step.GPU, "mid-animation state");

        h.fadeInDone();
        check(h.phase.equals("idle") && h.visible == Step.GPU && h.progress == 40,
                "GPU page not settled");
        check(h.renderCount == renders + 1, "deferred callback did not render once");
        check(h.nextEnabled && !h.retryVisible, "valid result not shown");
        check(h.exec.tasks.size() == 1 && h.events.size() == 1, "duplicate probe/callback");
    }

    /** 3 and 4: failure -> Retry exists -> Next never advances until success; repeated Retry shares. */
    private static void gpuFailureRetryNeverEnablesNextOrAdvances() {
        Harness h = new Harness(Step.GPU);
        h.exec.probeResponse = Verdict.FAILED;
        h.exec.run(0);
        h.scheduler.runPosted();
        check(h.visible == Step.GPU && h.progress == 40, "failure page");
        check(h.retryVisible && !h.nextEnabled, "failure controls");
        check(h.session.result(PHONE) == Verdict.FAILED, "failure not recorded");

        int renders = h.renderCount;
        h.forward();
        h.goTo(Step.BACKGROUND);
        h.goTo(Step.FIRMWARE);
        check(h.phase.equals("idle") && h.visible == Step.GPU && h.progress == 40,
                "failed GPU was bypassed");
        check(h.renderCount == renders, "blocked navigation rendered");

        // Retry is its own command: it shows the spinner and still keeps Next blocked.
        h.retry();
        check(h.exec.tasks.size() == 2, "Retry did not start a probe");
        check(!h.retryVisible && !h.nextEnabled, "Retry enabled Next or left Retry visible");
        check(h.session.result(PHONE) == null, "Retry did not clear failure");

        // Repeated Retry taps while the probe runs share it instead of racing.
        h.retry();
        h.retry();
        check(h.exec.tasks.size() == 2, "repeated Retry started duplicate probes");
        h.forward();
        check(h.phase.equals("idle") && h.visible == Step.GPU, "advanced while retrying");

        h.exec.probeResponse = Verdict.FAILED;
        h.exec.run(1);
        h.scheduler.runPosted();
        check(h.retryVisible && !h.nextEnabled && h.progress == 40, "second failure not retryable");
        h.retry();
        check(h.exec.tasks.size() == 3 && !h.nextEnabled, "second Retry not single");
        h.retry();
        check(h.exec.tasks.size() == 3, "Retry while active duplicated");
        h.exec.probeResponse = Verdict.YES;
        h.exec.run(2);
        h.scheduler.runPosted();
        check(h.visible == Step.GPU && h.progress == 40, "success page");
        check(h.nextEnabled && !h.retryVisible, "success did not allow Next");

        h.forward();
        h.settle();
        check(h.visible == Step.BACKGROUND && h.progress == 60 && h.nextEnabled, "Next after success");

        // Explicit CPU consent is a separate, deliberate allowance; failure remains retryable
        // and is never enabled by Retry itself.
        Harness allowed = new Harness(Step.GPU);
        allowed.cpuAllowed = true;
        allowed.exec.probeResponse = Verdict.FAILED;
        allowed.exec.run(0);
        allowed.scheduler.runPosted();
        check(allowed.retryVisible && allowed.nextEnabled, "consent path controls");
        check(allowed.session.result(PHONE) == Verdict.FAILED, "consent path result");
    }

    /** 5: rapid Next taps are queued and each transition still enforces validation. */
    private static void rapidNextTapsQueueAndRespectFailedValidation() {
        Harness h = new Harness(Step.DEVICE);
        h.forward();
        h.fadeOutDone();
        check(h.visible == Step.GPU && h.progress == 40 && !h.nextEnabled, "GPU spinner");
        check(h.exec.tasks.size() == 1, "probe task");

        // Rapid taps queued while the GPU transition is still animating must not fire after the
        // probe result arrives: they were evaluated against the GPU page's blocked state.
        h.forward();
        h.forward();
        h.exec.probeResponse = Verdict.YES;
        h.exec.run(0);
        h.scheduler.runPosted();
        h.fadeInDone();
        check(h.phase.equals("idle") && h.visible == Step.GPU && h.progress == 40,
                "queued taps bypassed GPU validation");
        check(h.nextEnabled && h.session.result(PHONE) == Verdict.YES, "result not shown");

        // Now three rapid Next requests advance through every validated step in order:
        // the first starts GPU->BACKGROUND, the other two are queued and applied after settle.
        h.forward(); // starts GPU -> BACKGROUND
        h.forward(); // queued: BACKGROUND -> FIRMWARE
        h.forward(); // queued: FIRMWARE -> FIRST_BOOT
        check("out".equals(h.phase) && h.visible == Step.GPU && h.progress == 40,
                "visible page changed mid fade-out");
        h.fadeOutDone();
        check(h.visible == Step.BACKGROUND && h.progress == 60 && h.nextEnabled, "background page");
        h.fadeInDone();
        check("out".equals(h.phase) && h.visible == Step.BACKGROUND && h.progress == 60,
                "first queued next did not start after settle");
        h.fadeOutDone();
        check(h.visible == Step.FIRMWARE && h.progress == 80 && h.nextEnabled, "firmware page");
        h.fadeInDone();
        check("out".equals(h.phase) && h.visible == Step.FIRMWARE && h.progress == 80,
                "second queued next did not start after settle");
        h.fadeOutDone();
        check(h.visible == Step.FIRST_BOOT && h.progress == 100, "first-boot page");
        check(!h.nav.canAdvance(), "first-boot allowed forward navigation");
        h.fadeInDone();
        check(h.phase.equals("idle") && h.visible == Step.FIRST_BOOT && h.progress == 100,
                "first-boot state");
    }

    /** 6, 10, 11: Back/Next during animations keep visible page, navigation and progress aligned. */
    private static void rapidBackNextDuringAnimationStayConsistent() {
        Harness h = new Harness(Step.GPU);
        h.exec.probeResponse = Verdict.YES;
        h.exec.run(0);
        h.scheduler.runPosted();
        check(h.visible == Step.GPU && h.progress == 40 && h.nextEnabled, "GPU result");

        h.forward();
        check("out".equals(h.phase), "forward did not start");
        h.back(); // queued during fade-out
        h.forward(); // queued during fade-out
        check(h.visible == Step.GPU && h.progress == 40, "progress jumped before midpoint");
        h.fadeOutDone();
        check(h.visible == Step.BACKGROUND && h.progress == 60, "background midpoint");
        h.fadeInDone();
        check("out".equals(h.phase) && h.visible == Step.BACKGROUND && h.progress == 60,
                "queued back did not start after settle");
        h.fadeOutDone();
        check(h.visible == Step.GPU && h.progress == 40 && h.nextEnabled, "cached GPU on back");
        check(h.exec.tasks.size() == 1, "back restarted GPU probe");
        h.fadeInDone();
        check("out".equals(h.phase) && h.visible == Step.GPU, "queued forward did not start");
        h.fadeOutDone();
        check(h.visible == Step.BACKGROUND && h.progress == 60, "final background");
        h.fadeInDone();
        check(h.phase.equals("idle") && h.visible == Step.BACKGROUND && h.progress == 60,
                "final state");
        check(h.events.size() == 1, "extra probe callback");
    }

    /** 7: timeout + Retry: a late callback from the first probe cannot overwrite the new one. */
    private static void staleCallbackAfterTimeoutAndRetryIsIgnored() {
        Harness h = new Harness(Step.GPU);
        check(h.exec.tasks.size() == 1 && h.session.isProbing(PHONE), "initial probe");
        h.scheduler.fireTimeout(0);
        check(h.visible == Step.GPU && h.retryVisible && !h.nextEnabled, "timeout controls");
        check(h.session.result(PHONE) == Verdict.FAILED, "timeout not failure");

        h.retry();
        check(h.exec.tasks.size() == 2 && !h.retryVisible && !h.nextEnabled, "retry after timeout");
        check(h.session.result(PHONE) == null, "retry kept timeout result");

        // The timed-out worker wakes up late with a success: its identity is stale.
        h.exec.probeResponse = Verdict.YES;
        h.exec.run(0);
        h.scheduler.runPosted();
        check(h.session.result(PHONE) == null, "stale callback filled newer probe");
        check(h.visible == Step.GPU && !h.retryVisible && !h.nextEnabled,
                "stale callback changed UI");
        check(h.events.size() == 1, "stale callback delivered");
        check(h.exec.tasks.size() == 2 && h.session.isProbing(PHONE), "new probe lost");

        h.exec.probeResponse = Verdict.YES;
        h.exec.run(1);
        h.scheduler.runPosted();
        check(h.session.result(PHONE) == Verdict.YES && h.nextEnabled, "new result lost");
        check(h.progress == 40 && h.visible == Step.GPU, "final GPU page");
        check(h.events.size() == 2, "new callback count");
    }

    /** 9: unchecked exception maps to failure, leaves Retry enabled and no stuck spinner. */
    private static void exceptionMapsToRetryableFailureNotStuckSpinner() {
        Harness h = new Harness(Step.GPU);
        h.exec.failure = new IllegalStateException("probe exploded");
        h.exec.run(0);
        h.scheduler.runPosted();
        check(h.visible == Step.GPU && h.progress == 40, "exception page");
        check(h.retryVisible && !h.nextEnabled && h.phase.equals("idle"), "exception stuck");
        check(h.session.result(PHONE) == Verdict.FAILED, "exception not failure");
        check(h.events.size() == 1 && h.events.get(0).contains("FAILED:false"), "exception event");

        h.exec.failure = null;
        h.retry();
        check(h.exec.tasks.size() == 2 && !h.retryVisible && !h.nextEnabled, "retry after exception");
        h.exec.probeResponse = Verdict.APPS;
        h.exec.run(1);
        h.scheduler.runPosted();
        check(h.session.result(PHONE) == Verdict.APPS && h.nextEnabled, "retry result");
    }

    /** 12: failed required checks cannot be bypassed by forward jumps, redirects or timing. */
    private static void failedRequiredCheckCannotBeBypassedByAlternativePath() {
        Harness h = new Harness(Step.DEVICE);
        h.backgroundPass = false;

        // A forward jump starts at GPU, never skipping it.
        h.goTo(Step.FIRMWARE);
        h.fadeOutDone();
        check(h.visible == Step.GPU && h.progress == 40 && h.exec.tasks.size() == 1,
                "jump skipped GPU probe");
        check(!h.nextEnabled && !h.retryVisible, "GPU still checking");

        // Alternative navigation events while the GPU check is pending are queued and then
        // discarded at settle because the GPU page has not allowed forward navigation.
        int renders = h.renderCount;
        h.forward();
        h.goTo(Step.BACKGROUND);
        h.goTo(Step.FIRMWARE);
        h.goTo(Step.FIRST_BOOT);
        h.fadeInDone();
        check(h.phase.equals("idle") && h.visible == Step.GPU && h.progress == 40,
                "pending GPU check bypassed during animation");
        check(!h.nextEnabled && h.renderCount == renders, "discarded queue rendered or advanced");

        // Further attempts while settled are blocked without rendering.
        h.forward();
        h.goTo(Step.FIRMWARE);
        check(h.visible == Step.GPU && h.phase.equals("idle"), "spinner bypassed");
        check(h.renderCount == renders, "blocked navigation rendered");

        // Failed GPU blocks all forward destinations.
        h.exec.probeResponse = Verdict.FAILED;
        h.exec.run(0);
        h.scheduler.runPosted();
        check(h.visible == Step.GPU && h.retryVisible && !h.nextEnabled, "GPU failure page");
        renders = h.renderCount;
        h.forward();
        h.goTo(Step.BACKGROUND);
        h.goTo(Step.FIRMWARE);
        h.goTo(Step.FIRST_BOOT);
        check(h.visible == Step.GPU && h.progress == 40 && h.phase.equals("idle"),
                "failed GPU bypassed");
        check(h.renderCount == renders, "blocked failure path rendered");

        // Recover GPU, but the intermediate background check must still stop the jump.
        h.retry();
        h.exec.probeResponse = Verdict.YES;
        h.exec.run(1);
        h.scheduler.runPosted();
        check(h.nextEnabled && h.visible == Step.GPU && h.progress == 40, "GPU recovery");
        h.goTo(Step.FIRMWARE);
        h.settle();
        check(h.visible == Step.BACKGROUND && h.progress == 60 && !h.nextEnabled,
                "background check bypassed");

        renders = h.renderCount;
        h.forward();
        h.goTo(Step.FIRMWARE);
        h.goTo(Step.FIRST_BOOT);
        check(h.visible == Step.BACKGROUND && h.phase.equals("idle"), "failed background bypassed");
        check(h.renderCount == renders, "blocked background path rendered");

        // Back stays possible from the blocking check.
        h.back();
        h.settle();
        check(h.visible == Step.GPU && h.progress == 40 && h.nextEnabled, "back blocked");

        // Once the required check passes, the same path succeeds.
        h.backgroundPass = true;
        h.forward();
        h.settle();
        check(h.visible == Step.BACKGROUND && h.progress == 60 && h.nextEnabled,
                "background not reachable after pass");
        h.forward();
        h.settle();
        check(h.visible == Step.FIRMWARE && h.progress == 80 && h.nextEnabled,
                "firmware not reachable after pass");
    }

    /** Restoring at BACKGROUND with no cached GPU verdict must not expose firmware actions. */
    private static void restoredBackgroundDoesNotExposeFirmwareBeforeGpuCheck() {
        Harness h = new Harness(Step.BACKGROUND);
        h.firmwareInstalled = false;
        check(h.visible == Step.BACKGROUND && h.progress == 60, "background restore");
        check(!h.firmwareActionsVisible, "firmware actions on background");

        h.goTo(Step.FIRMWARE);
        check("out".equals(h.phase), "firmware transition did not start");
        h.fadeOutDone();
        check(h.visible == Step.FIRMWARE && h.progress == 80, "firmware midpoint");
        check(!h.firmwareActionsVisible && !h.nextEnabled,
                "firmware actions exposed while GPU redirect is queued");
        check(h.exec.tasks.isEmpty(), "GPU probe started before redirect settled");

        h.fadeInDone();
        check("out".equals(h.phase) && h.visible == Step.FIRMWARE && h.progress == 80,
                "GPU redirect did not start after firmware fade-in");
        check(!h.firmwareActionsVisible, "firmware actions returned during redirect");
        h.fadeOutDone();
        check(h.visible == Step.GPU && h.progress == 40, "GPU page not reached");
        check(h.exec.tasks.size() == 1 && h.session.isProbing(PHONE), "GPU check not running");
        check(!h.firmwareActionsVisible && !h.nextEnabled, "GPU check controls");
        h.fadeInDone();
        check(h.phase.equals("idle") && h.visible == Step.GPU, "GPU redirect did not settle");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final class Harness {
        final SetupNavigation<Step> nav;
        final FakeExecutor exec = new FakeExecutor();
        final FakeScheduler scheduler = new FakeScheduler();
        final List<String> events = new ArrayList<>();
        final GpuProbeSession<String, Verdict> session;

        boolean devicePass = true;
        boolean backgroundPass = true;
        boolean firmwareReady = true;
        boolean firmwareInstalled = true;
        boolean cpuAllowed = false;

        Step visible;
        int progress;
        boolean nextEnabled;
        boolean retryVisible;
        boolean firmwareActionsVisible;
        boolean deferredProbeRefresh;
        int renderCount;
        Step pendingRedirect;

        String phase = "idle"; // "out" (110 ms fade-out), "in" (190 ms fade-in)
        Step transitionTo;

        Harness(Step initial) {
            nav = new SetupNavigation<>(Arrays.asList(Step.values()), initial);
            session = new GpuProbeSession<String, Verdict>(
                    exec::runProbe,
                    Verdict.FAILED,
                    1000L,
                    exec,
                    scheduler,
                    (device, result, timedOut) -> {
                        events.add(device + ":" + result + ":" + timedOut);
                        probeFinished(device);
                    });
            render();
        }

        void render() {
            renderCount++;
            Step current = nav.current();
            pendingRedirect = null;
            Step redirect = null;
            if (current == Step.FIRMWARE && SetupRules.firmwareNeedsGpu(
                    false, false, firmwareInstalled, cpuAllowed, gpuCpuRendering())) {
                redirect = Step.GPU;
            }
            boolean redirectPending = redirect != null && redirect != current;
            if (redirectPending) {
                if (!nav.isTransitioning()) {
                    Step destination = nav.goTo(redirect);
                    if (destination != null) {
                        begin(destination);
                        return;
                    }
                    redirectPending = false;
                } else {
                    pendingRedirect = redirect;
                }
            }

            boolean canAdvance;
            boolean retry = false;
            boolean next;
            firmwareActionsVisible = false;
            switch (current) {
                case WELCOME:
                    canAdvance = true;
                    next = true;
                    break;
                case DEVICE:
                    canAdvance = devicePass;
                    next = devicePass;
                    break;
                case GPU:
                    session.ensure(PHONE); // SetupActivity.askGpu
                    Verdict result = session.result(PHONE);
                    if (result == null) {
                        canAdvance = false;
                        next = false;
                    } else {
                        retry = result == Verdict.FAILED;
                        canAdvance = SetupRules.gpuCanAdvance(true, result.cpuRendering, cpuAllowed, false);
                        next = canAdvance;
                    }
                    break;
                case BACKGROUND:
                    canAdvance = backgroundPass;
                    next = backgroundPass;
                    break;
                case FIRMWARE:
                    if (redirectPending) {
                        canAdvance = false;
                        next = false;
                    } else {
                        firmwareActionsVisible = true;
                        canAdvance = firmwareReady;
                        next = firmwareReady;
                    }
                    break;
                case FIRST_BOOT:
                    canAdvance = false;
                    next = firmwareReady; // Start app action, not navigation
                    break;
                default:
                    throw new AssertionError(current);
            }
            visible = current;
            progress = nav.progressPercent();
            nextEnabled = next;
            retryVisible = retry;
            nav.pageRendered(current, canAdvance);
            Step queuedRedirect = pendingRedirect;
            pendingRedirect = null;
            if (queuedRedirect != null && queuedRedirect != current) {
                Step destination = nav.goTo(queuedRedirect);
                if (destination != null) begin(destination);
            }
        }

        private Boolean gpuCpuRendering() {
            Verdict result = session.result(PHONE);
            return result == null ? null : result.cpuRendering;
        }

        void probeFinished(String device) {
            if (!PHONE.equals(device)) return;
            Step current = nav.current();
            if (current != Step.GPU && current != Step.FIRMWARE) return;
            if (nav.isTransitioning()) {
                deferredProbeRefresh = true;
                return;
            }
            render();
        }

        void forward() {
            Step destination = nav.forward();
            if (destination != null) begin(destination);
        }

        void back() {
            Step destination = nav.back();
            if (destination != null) begin(destination);
        }

        void goTo(Step target) {
            Step destination = nav.goTo(target);
            if (destination != null) begin(destination);
        }

        void retry() {
            session.retry(PHONE);
            render();
        }

        void begin(Step destination) {
            if (!"idle".equals(phase)) throw new AssertionError("overlapping animation");
            phase = "out";
            transitionTo = destination;
        }

        void fadeOutDone() {
            if (!"out".equals(phase)) throw new AssertionError("not fading out");
            nav.pageRendered(transitionTo, false);
            render();
            phase = "in";
        }

        void fadeInDone() {
            if (!"in".equals(phase)) throw new AssertionError("not fading in");
            phase = "idle";
            Step next = nav.settled();
            if (next != null) {
                begin(next);
                return;
            }
            if (deferredProbeRefresh) {
                deferredProbeRefresh = false;
                Step current = nav.current();
                if (current == Step.GPU || current == Step.FIRMWARE) render();
            }
        }

        void settle() {
            int guard = 0;
            while (!"idle".equals(phase)) {
                if (++guard > 50) throw new AssertionError("animation did not settle");
                if ("out".equals(phase)) fadeOutDone();
                else fadeInDone();
            }
        }
    }

    private static final class FakeExecutor implements GpuProbeSession.Executor {
        final List<Runnable> tasks = new ArrayList<>();
        Verdict probeResponse;
        RuntimeException failure;
        int cancelCount;

        Verdict runProbe(String device) {
            if (failure != null) throw failure;
            return probeResponse;
        }

        void run(int index) {
            tasks.get(index).run();
        }

        @Override
        public GpuProbeSession.Task execute(Runnable work) {
            tasks.add(work);
            return () -> cancelCount++;
        }
    }

    private static final class FakeScheduler implements GpuProbeSession.Scheduler {
        final ArrayDeque<Runnable> posted = new ArrayDeque<>();
        final List<Delayed> delayed = new ArrayList<>();

        @Override
        public void post(Runnable action) {
            posted.addLast(action);
        }

        @Override
        public GpuProbeSession.Cancelable postDelayed(Runnable action, long delayMs) {
            Delayed d = new Delayed(action);
            delayed.add(d);
            return () -> d.cancelled = true;
        }

        void runPosted() {
            Runnable action;
            while ((action = posted.pollFirst()) != null) action.run();
        }

        void fireTimeout(int index) {
            Delayed d = delayed.get(index);
            if (d.cancelled || d.fired) return;
            d.fired = true;
            d.action.run();
        }

        static final class Delayed {
            final Runnable action;
            boolean cancelled;
            boolean fired;

            Delayed(Runnable action) {
                this.action = action;
            }
        }
    }
}
