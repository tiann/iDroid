// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

public final class GpuProbeSessionTest {
    private static final String FAILED = "FAILED";

    public static void main(String[] args) {
        startsOnceAndCachesResult();
        reusesInFlightProbeAndKeepsCompletedResult();
        duplicateCompletionIsIgnored();
        exceptionAndNullMapToFailure();
        timeoutCancelsTaskAndIgnoresLateResult();
        staleCallbackAfterTimeoutDoesNotOverwriteRetry();
        repeatedRetryWhileActiveStartsOneProbe();
        retryAfterFailureStartsFreshProbe();
        deviceChangeSupersedesOldProbe();
        invalidateDropsCacheAndAllowsFreshProbe();
        consentInvalidationClearsAllCachedDeviceVerdicts();
        cachedResultCancelsUnrelatedActiveProbe();
        closeCancelsAndIgnoresLateCallbacks();
    }

    private static void startsOnceAndCachesResult() {
        Fixture f = new Fixture();
        if (f.session.ensure("phone") != null) throw new AssertionError("unexpected initial result");
        if (f.exec.tasks.size() != 1) throw new AssertionError("probe not started once");
        if (f.session.ensure("phone") != null || f.exec.tasks.size() != 1)
            throw new AssertionError("active probe was duplicated");
        f.exec.probeResponse = "YES";
        f.exec.run(0);
        if (f.events.size() != 0) throw new AssertionError("result delivered before main callback");
        f.scheduler.runPosted();
        if (!"YES".equals(f.session.result("phone"))) throw new AssertionError("result not cached");
        if (!"phone:YES:false".equals(f.events.get(0))) throw new AssertionError(f.events.toString());
        if (f.session.ensure("phone") != null && !"YES".equals(f.session.result("phone")))
            throw new AssertionError("cached result lost");
        if (f.exec.tasks.size() != 1) throw new AssertionError("cached result restarted probe");
        if (f.session.isProbing("phone")) throw new AssertionError("probe still active");
    }

    private static void reusesInFlightProbeAndKeepsCompletedResult() {
        Fixture f = new Fixture();
        f.session.ensure("phone");
        if (f.session.ensure("phone") != null || f.exec.tasks.size() != 1)
            throw new AssertionError("returning while probing duplicated the probe");
        f.exec.probeResponse = "YES";
        f.exec.run(0);
        f.scheduler.runPosted();
        if (!"YES".equals(f.session.result("phone"))) throw new AssertionError("result not stored");
        f.session.ensure("phone");
        if (f.exec.tasks.size() != 1) throw new AssertionError("returning again repeated completed probe");
        if (f.events.size() != 1) throw new AssertionError("duplicate listener call");
    }

    private static void duplicateCompletionIsIgnored() {
        Fixture f = new Fixture();
        f.session.ensure("phone");
        f.exec.probeResponse = "YES";
        f.exec.run(0);
        f.exec.run(0); // a misbehaving executor invokes the same work twice
        f.scheduler.runPosted();
        if (f.events.size() != 1) throw new AssertionError("duplicate completion delivered twice");
        if (!"YES".equals(f.session.result("phone"))) throw new AssertionError("result missing");
    }

    private static void exceptionAndNullMapToFailure() {
        Fixture f = new Fixture();
        f.session.ensure("phone");
        f.exec.failure = new IllegalStateException("probe exploded");
        f.exec.run(0);
        f.scheduler.runPosted();
        if (!FAILED.equals(f.session.result("phone"))) throw new AssertionError("exception not failure");
        if (f.events.size() != 1 || !"phone:FAILED:false".equals(f.events.get(0)))
            throw new AssertionError(f.events.toString());
        if (f.session.isProbing("phone")) throw new AssertionError("exception left probe active");

        f.session.retry("phone");
        if (f.exec.tasks.size() != 2) throw new AssertionError("retry did not start");
        f.exec.failure = null;
        f.exec.probeResponse = null;
        f.exec.run(1);
        f.scheduler.runPosted();
        if (!FAILED.equals(f.session.result("phone"))) throw new AssertionError("null result not failure");
        if (f.events.size() != 2) throw new AssertionError("failure callback count");
    }

    private static void timeoutCancelsTaskAndIgnoresLateResult() {
        Fixture f = new Fixture();
        f.session.ensure("phone");
        f.scheduler.fireTimeout(0);
        if (f.exec.cancelCount != 1) throw new AssertionError("timeout did not cancel task");
        if (!FAILED.equals(f.session.result("phone"))) throw new AssertionError("timeout did not cache failure");
        if (f.events.size() != 1 || !"phone:FAILED:true".equals(f.events.get(0)))
            throw new AssertionError(f.events.toString());
        f.exec.probeResponse = "YES";
        f.exec.run(0);
        f.scheduler.runPosted();
        if (!FAILED.equals(f.session.result("phone"))) throw new AssertionError("late timeout result overwrote failure");
        if (f.events.size() != 1) throw new AssertionError("late timeout callback delivered");
        if (f.session.isProbing("phone")) throw new AssertionError("timeout left probe active");
    }

    private static void staleCallbackAfterTimeoutDoesNotOverwriteRetry() {
        Fixture f = new Fixture();
        f.session.ensure("phone");
        f.scheduler.fireTimeout(0);
        f.session.retry("phone");
        if (f.exec.tasks.size() != 2) throw new AssertionError("retry after timeout did not start");
        // The old worker wakes up late and finishes; its identity must be rejected.
        f.exec.probeResponse = "YES";
        f.exec.run(0);
        f.scheduler.runPosted();
        if (f.session.result("phone") != null) throw new AssertionError("stale result filled newer request");
        if (!f.session.isProbing("phone")) throw new AssertionError("newer request was cancelled by stale callback");
        f.exec.run(1);
        f.scheduler.runPosted();
        if (!"YES".equals(f.session.result("phone"))) throw new AssertionError("newer result lost");
        if (f.events.size() != 2) throw new AssertionError("events " + f.events);
    }

    private static void repeatedRetryWhileActiveStartsOneProbe() {
        Fixture f = new Fixture();
        f.session.ensure("phone");
        f.exec.probeResponse = FAILED;
        f.exec.run(0);
        f.scheduler.runPosted();
        f.session.retry("phone");
        f.session.retry("phone");
        f.session.retry("phone");
        if (f.exec.tasks.size() != 2) throw new AssertionError("repeated Retry started duplicates");
        if (!f.session.isProbing("phone")) throw new AssertionError("Retry probe not active");
        f.exec.probeResponse = "YES";
        f.exec.run(1);
        f.scheduler.runPosted();
        if (!"YES".equals(f.session.result("phone"))) throw new AssertionError("Retry result lost");
        if (f.events.size() != 2) throw new AssertionError("Retry completion count");
    }

    private static void retryAfterFailureStartsFreshProbe() {
        Fixture f = new Fixture();
        f.session.ensure("phone");
        f.exec.probeResponse = FAILED;
        f.exec.run(0);
        f.scheduler.runPosted();
        f.session.retry("phone");
        if (f.session.result("phone") != null) throw new AssertionError("failure not cleared for retry");
        if (f.exec.tasks.size() != 2) throw new AssertionError("retry did not start a second task");
        f.exec.probeResponse = "YES";
        f.exec.run(1);
        f.scheduler.runPosted();
        if (!"YES".equals(f.session.result("phone"))) throw new AssertionError("retry result lost");
        if (f.events.size() != 2) throw new AssertionError("listener count");
    }

    private static void deviceChangeSupersedesOldProbe() {
        Fixture f = new Fixture();
        f.session.ensure("phone");
        f.session.ensure("pad");
        if (f.exec.tasks.size() != 2) throw new AssertionError("new device probe not started");
        if (f.exec.cancelCount != 1) throw new AssertionError("old device probe not cancelled");
        f.exec.probeResponse = "YES";
        f.exec.run(0);
        f.scheduler.runPosted();
        if (f.session.result("phone") != null) throw new AssertionError("superseded result cached");
        if (!f.session.isProbing("pad")) throw new AssertionError("new probe lost");
        f.exec.run(1);
        f.scheduler.runPosted();
        if (!"YES".equals(f.session.result("pad"))) throw new AssertionError("new device result lost");
        if (f.events.size() != 1 || !f.events.get(0).startsWith("pad:"))
            throw new AssertionError(f.events.toString());
    }

    private static void invalidateDropsCacheAndAllowsFreshProbe() {
        Fixture f = new Fixture();
        f.session.ensure("phone");
        f.session.invalidate("phone");
        if (f.exec.cancelCount != 1) throw new AssertionError("invalidate did not cancel active probe");
        if (f.session.isProbing("phone")) throw new AssertionError("invalidated probe still active");
        f.exec.probeResponse = FAILED;
        f.exec.run(0);
        f.scheduler.runPosted();
        if (f.session.result("phone") != null) throw new AssertionError("stale active result stored");
        if (f.events.size() != 0) throw new AssertionError("stale active callback delivered");
        f.session.ensure("phone");
        if (f.exec.tasks.size() != 2) throw new AssertionError("invalidate did not allow fresh probe");
        f.exec.probeResponse = "YES";
        f.exec.run(1);
        f.scheduler.runPosted();
        if (!"YES".equals(f.session.result("phone"))) throw new AssertionError("fresh result lost");
        f.session.invalidate("phone");
        if (f.session.result("phone") != null) throw new AssertionError("cache not cleared");
        f.session.ensure("phone");
        if (f.exec.tasks.size() != 3) throw new AssertionError("invalidated cache did not probe again");
    }

    private static void consentInvalidationClearsAllCachedDeviceVerdicts() {
        Fixture f = new Fixture();
        f.session.ensure("phone");
        f.exec.probeResponse = FAILED;
        f.exec.run(0);
        f.scheduler.runPosted();
        f.session.ensure("pad");
        f.exec.probeResponse = FAILED;
        f.exec.run(1);
        f.scheduler.runPosted();
        if (!FAILED.equals(f.session.result("phone")) || !FAILED.equals(f.session.result("pad")))
            throw new AssertionError("verdicts not cached");

        // CPU consent is app-wide; an unrelated in-flight probe must also be superseded.
        f.session.ensure("watch");
        if (f.exec.tasks.size() != 3 || !f.session.isProbing("watch"))
            throw new AssertionError("third device probe not active");
        f.session.invalidateAll();
        if (f.exec.cancelCount != 1) throw new AssertionError("active probe not cancelled");
        if (f.session.result("phone") != null || f.session.result("pad") != null
                || f.session.result("watch") != null)
            throw new AssertionError("cached verdicts survived consent change");
        if (f.session.isProbing("watch")) throw new AssertionError("active probe survived consent change");

        f.exec.probeResponse = FAILED;
        f.exec.run(2);
        f.scheduler.runPosted();
        if (f.session.result("watch") != null) throw new AssertionError("cancelled result cached");
        f.session.ensure("phone");
        if (f.exec.tasks.size() != 4 || !f.session.isProbing("phone"))
            throw new AssertionError("phone not re-probed after consent change");
        f.exec.probeResponse = "YES";
        f.exec.run(3);
        f.scheduler.runPosted();
        if (!"YES".equals(f.session.result("phone"))) throw new AssertionError("new verdict lost");
    }

    private static void cachedResultCancelsUnrelatedActiveProbe() {
        Fixture f = new Fixture();
        f.session.ensure("phone");
        f.exec.probeResponse = "YES";
        f.exec.run(0);
        f.scheduler.runPosted();
        f.session.ensure("pad");
        if (!f.session.isProbing("pad")) throw new AssertionError("pad probe not started");
        String cached = f.session.ensure("phone");
        if (!"YES".equals(cached)) throw new AssertionError("cached result lost");
        if (f.exec.cancelCount != 1) throw new AssertionError("unrelated active probe not cancelled");
        if (f.session.isProbing("pad")) throw new AssertionError("pad probe still active");
        f.exec.probeResponse = FAILED;
        f.exec.run(1);
        f.scheduler.runPosted();
        if (f.session.result("pad") != null) throw new AssertionError("cancelled pad result stored");
    }

    private static void closeCancelsAndIgnoresLateCallbacks() {
        Fixture f = new Fixture();
        f.session.ensure("phone");
        f.session.close();
        if (f.exec.cancelCount != 1) throw new AssertionError("close did not cancel task");
        f.exec.probeResponse = "YES";
        f.exec.run(0);
        f.scheduler.runPosted();
        if (f.events.size() != 0) throw new AssertionError("callback after close delivered");
        if (f.session.result("phone") != null) throw new AssertionError("closed session returned result");
        f.session.ensure("phone");
        if (f.exec.tasks.size() != 1) throw new AssertionError("closed session started probe");
    }

    private static final class Fixture {
        final FakeExecutor exec = new FakeExecutor();
        final FakeScheduler scheduler = new FakeScheduler();
        final List<String> events = new ArrayList<>();
        final GpuProbeSession<String, String> session = new GpuProbeSession<>(
                exec::runProbe, FAILED, 1000, exec, scheduler,
                (device, result, timedOut) -> events.add(device + ":" + result + ":" + timedOut));
    }

    private static final class FakeExecutor implements GpuProbeSession.Executor {
        final List<Runnable> tasks = new ArrayList<>();
        final List<FakeTask> handles = new ArrayList<>();
        String probeResponse;
        RuntimeException failure;
        int cancelCount;

        String runProbe(String device) {
            if (failure != null) throw failure;
            return probeResponse;
        }

        void run(int index) {
            tasks.get(index).run();
        }

        @Override
        public GpuProbeSession.Task execute(Runnable work) {
            tasks.add(work);
            FakeTask task = new FakeTask();
            handles.add(task);
            return task;
        }

        final class FakeTask implements GpuProbeSession.Task {
            @Override
            public void cancel() {
                cancelCount++;
            }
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
