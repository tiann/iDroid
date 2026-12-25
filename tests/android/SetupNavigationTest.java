// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.Arrays;
import java.util.List;

public final class SetupNavigationTest {
    private static final String WELCOME = "WELCOME";
    private static final String DEVICE = "DEVICE";
    private static final String GPU = "GPU";
    private static final String BACKGROUND = "BACKGROUND";
    private static final String FIRMWARE = "FIRMWARE";
    private static final String FIRST_BOOT = "FIRST_BOOT";
    private static final List<String> STEPS = Arrays.asList(
            WELCOME, DEVICE, GPU, BACKGROUND, FIRMWARE, FIRST_BOOT);

    public static void main(String[] args) {
        forwardNeedsRenderedPermissionAndTracksVisiblePage();
        rapidNextQueuesAndStopsAtBlockedPage();
        rapidNextVisitsEveryAllowedPage();
        rapidBackNextCombinationsPreserveOrder();
        backWorksWhenForwardIsBlocked();
        forwardJumpEnforcesEveryIntermediateCheck();
        forwardJumpStopsAtFirstFailedCheck();
        destinationCoalescesAndManualNavigationSupersedesContinuation();
        progressMatchesRenderedPageAcrossTransitions();
        endsAreNoOps();
        unknownStepsRejected();
    }

    private static SetupNavigation<String> flow(String initial) {
        return new SetupNavigation<>(STEPS, initial);
    }

    private static void forwardNeedsRenderedPermissionAndTracksVisiblePage() {
        SetupNavigation<String> nav = flow(WELCOME);
        check(nav.current().equals(WELCOME), "initial current");
        check(nav.forward() == null, "advanced before page was rendered");
        check(!nav.isTransitioning(), "blocked forward started a transition");
        nav.pageRendered(WELCOME, true);
        String destination = nav.forward();
        check(DEVICE.equals(destination), "wrong destination " + destination);
        check(nav.isTransitioning(), "forward did not start transition");
        check(nav.current().equals(WELCOME), "destination visible before midpoint");
        check(nav.progressPercent() == 0, "progress moved before midpoint");
        nav.pageRendered(DEVICE, false);
        check(nav.current().equals(DEVICE), "midpoint did not render destination");
        check(nav.progressPercent() == 20, "device progress " + nav.progressPercent());
        check(nav.settled() == null, "settled started an extra transition");
        check(!nav.isTransitioning(), "settled left transition active");
    }

    private static void rapidNextQueuesAndStopsAtBlockedPage() {
        SetupNavigation<String> nav = flow(DEVICE);
        nav.pageRendered(DEVICE, true);
        check(GPU.equals(nav.forward()), "first next did not start");
        check(nav.forward() == null, "second next ran during fade-out");
        check(nav.forward() == null, "third next ran during fade-out");
        nav.pageRendered(GPU, false); // GPU check failed (or is still running)
        check(nav.settled() == null, "blocked GPU was bypassed");
        check(nav.current().equals(GPU), "current changed past blocked GPU");
        check(nav.progressPercent() == 40, "progress " + nav.progressPercent());
        check(!nav.isTransitioning(), "still transitioning after discarded queues");
        check(nav.forward() == null, "forward allowed past blocked GPU");
    }

    private static void rapidNextVisitsEveryAllowedPage() {
        SetupNavigation<String> nav = flow(DEVICE);
        nav.pageRendered(DEVICE, true);
        check(GPU.equals(nav.forward()), "first next did not start");
        nav.forward(); // queued while transitioning to GPU
        nav.forward(); // queued too
        nav.pageRendered(GPU, true);
        check(BACKGROUND.equals(nav.settled()), "second next did not follow GPU");
        nav.pageRendered(BACKGROUND, true);
        check(FIRMWARE.equals(nav.settled()), "third next did not follow background");
        nav.pageRendered(FIRMWARE, true);
        check(nav.settled() == null, "went past firmware without queued tap");
        check(nav.current().equals(FIRMWARE), "wrong final page " + nav.current());
        check(nav.progressPercent() == 80, "progress " + nav.progressPercent());
    }

    private static void rapidBackNextCombinationsPreserveOrder() {
        SetupNavigation<String> nav = flow(GPU);
        nav.pageRendered(GPU, true);
        check(BACKGROUND.equals(nav.forward()), "forward did not start");
        check(nav.back() == null, "back ran during fade-out");
        check(nav.forward() == null, "forward ran during fade-out");
        nav.pageRendered(BACKGROUND, true);
        check(GPU.equals(nav.settled()), "queued back did not run first");
        nav.pageRendered(GPU, true);
        check(BACKGROUND.equals(nav.settled()), "queued forward did not run second");
        nav.pageRendered(BACKGROUND, true);
        check(nav.settled() == null, "extra transition");
        check(nav.current().equals(BACKGROUND), "wrong final page " + nav.current());
        check(nav.progressPercent() == 60, "progress " + nav.progressPercent());
    }

    private static void backWorksWhenForwardIsBlocked() {
        SetupNavigation<String> nav = flow(GPU);
        nav.pageRendered(GPU, false);
        check(nav.forward() == null, "forward allowed while blocked");
        check(DEVICE.equals(nav.back()), "back blocked by forward check");
        nav.pageRendered(DEVICE, true);
        check(nav.settled() == null, "settled started extra transition");
        check(nav.current().equals(DEVICE), "back did not reach device");

        // A backward redirect (FIRMWARE -> GPU) is allowed even when FIRMWARE blocks Next.
        SetupNavigation<String> redirect = flow(FIRMWARE);
        redirect.pageRendered(FIRMWARE, false);
        check(GPU.equals(redirect.goTo(GPU)), "backward redirect blocked");
        redirect.pageRendered(GPU, false);
        check(redirect.settled() == null, "redirect left transition active");
        check(redirect.current().equals(GPU), "redirect missed GPU");
    }

    private static void forwardJumpEnforcesEveryIntermediateCheck() {
        SetupNavigation<String> nav = flow(DEVICE);
        nav.pageRendered(DEVICE, true);
        check(GPU.equals(nav.goTo(FIRMWARE)), "jump skipped GPU");
        nav.pageRendered(GPU, true);
        check(BACKGROUND.equals(nav.settled()), "jump skipped background");
        nav.pageRendered(BACKGROUND, true);
        check(FIRMWARE.equals(nav.settled()), "jump did not reach firmware");
        nav.pageRendered(FIRMWARE, false);
        check(nav.settled() == null, "unexpected extra transition");
        check(nav.current().equals(FIRMWARE), "jump missed firmware");
    }

    private static void forwardJumpStopsAtFirstFailedCheck() {
        SetupNavigation<String> nav = flow(DEVICE);
        nav.pageRendered(DEVICE, true);
        check(GPU.equals(nav.goTo(FIRMWARE)), "jump did not start");
        nav.pageRendered(GPU, false);
        check(nav.settled() == null, "jump bypassed failed GPU");
        check(nav.current().equals(GPU), "current past failed GPU");
        check(nav.progressPercent() == 40, "progress past failed GPU");

        // GPU recovered, but background is a required check too.
        nav.pageRendered(GPU, true);
        check(BACKGROUND.equals(nav.goTo(FIRMWARE)), "jump did not route to background");
        nav.pageRendered(BACKGROUND, false);
        check(nav.settled() == null, "jump bypassed failed background");
        check(nav.current().equals(BACKGROUND), "current past failed background");
        check(nav.progressPercent() == 60, "progress past failed background");
    }

    private static void destinationCoalescesAndManualNavigationSupersedesContinuation() {
        SetupNavigation<String> nav = flow(DEVICE);
        nav.pageRendered(DEVICE, true);
        check(GPU.equals(nav.goTo(FIRMWARE)), "jump did not start");
        check(nav.goTo(FIRMWARE) == null, "duplicate destination started another transition");
        check(nav.back() == null, "rapid back ran during fade-out");
        nav.pageRendered(GPU, true);
        check(DEVICE.equals(nav.settled()), "manual back did not supersede queued jump");
        nav.pageRendered(DEVICE, true);
        check(nav.settled() == null, "queued jump came back after manual back");
    }

    private static void progressMatchesRenderedPageAcrossTransitions() {
        SetupNavigation<String> nav = flow(WELCOME);
        nav.pageRendered(WELCOME, true);
        check(DEVICE.equals(nav.forward()), "start");
        duringFadeOut(nav, WELCOME, 0);
        render(nav, DEVICE, true);
        check(nav.settled() == null, "start settled extra");
        duringFadeOut(nav, DEVICE, 20);

        check(GPU.equals(nav.goTo(FIRST_BOOT)), "jump first");
        duringFadeOut(nav, DEVICE, 20);
        render(nav, GPU, true);
        check(BACKGROUND.equals(nav.settled()), "jump background");
        duringFadeOut(nav, GPU, 40);
        render(nav, BACKGROUND, true);
        check(FIRMWARE.equals(nav.settled()), "jump firmware");
        duringFadeOut(nav, BACKGROUND, 60);
        render(nav, FIRMWARE, true);
        check(FIRST_BOOT.equals(nav.settled()), "jump first boot");
        duringFadeOut(nav, FIRMWARE, 80);
        render(nav, FIRST_BOOT, false);
        check(nav.settled() == null, "jump past last");
        check(nav.current().equals(FIRST_BOOT), "last page missing");
        check(nav.progressPercent() == 100, "last progress");
    }

    private static void render(SetupNavigation<String> nav, String destination, boolean canAdvance) {
        // SetupActivity calls pageRendered twice around a render: false at the animation
        // midpoint, then the computed permission after building the destination page.
        nav.pageRendered(destination, false);
        check(nav.current().equals(destination), "destination not visible at midpoint");
        check(nav.progressPercent() == SetupRules.progressPercent(nav.indexOf(destination), STEPS.size()),
                "destination progress");
        if (canAdvance) nav.pageRendered(destination, true);
    }

    private static void duringFadeOut(SetupNavigation<String> nav, String page, int progress) {
        check(nav.current().equals(page), "visible page during fade-out " + nav.current());
        check(nav.progressPercent() == progress, "progress during fade-out " + nav.progressPercent());
    }

    private static void endsAreNoOps() {
        SetupNavigation<String> nav = flow(WELCOME);
        nav.pageRendered(WELCOME, true);
        check(nav.back() == null, "back from first");
        check(!nav.isTransitioning(), "back from first transitioned");
        SetupNavigation<String> last = flow(FIRST_BOOT);
        last.pageRendered(FIRST_BOOT, true);
        check(last.forward() == null, "forward from last");
        check(!last.isTransitioning(), "forward from last transitioned");
    }

    private static void unknownStepsRejected() {
        SetupNavigation<String> nav = flow(WELCOME);
        try {
            nav.goTo("UNKNOWN");
            throw new AssertionError("unknown destination accepted");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            nav.pageRendered("UNKNOWN", true);
            throw new AssertionError("unknown rendered step accepted");
        } catch (IllegalArgumentException expected) {
            // expected
        }
        try {
            new SetupNavigation<>(STEPS, "UNKNOWN");
            throw new AssertionError("unknown initial step accepted");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
