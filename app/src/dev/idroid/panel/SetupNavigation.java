// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Serializes navigation in the setup guide.
 *
 * <p>{@link #current()} is the step whose page is on screen (or last put there at a transition's
 * midpoint), never a destination that has merely been requested. Navigation events received
 * while a transition is active are queued, then evaluated one at a time against the page that
 * has actually been rendered. Forward requests only pass a page whose {@link #pageRendered}
 * check allowed moving on, including every intermediate page of a forward jump.
 */
final class SetupNavigation<T> {
    private final List<T> steps;
    private final ArrayDeque<Action<T>> pending = new ArrayDeque<>();
    private T current;
    private boolean canAdvance;
    private boolean transitioning;

    private static final class Action<T> {
        final int direction;
        final T destination;

        Action(int direction, T destination) {
            this.direction = direction;
            this.destination = destination;
        }
    }

    SetupNavigation(List<T> steps, T initial) {
        if (steps == null || steps.isEmpty())
            throw new IllegalArgumentException("No setup steps");
        this.steps = new ArrayList<>(steps);
        if (!this.steps.contains(initial))
            throw new IllegalArgumentException("Unknown setup step");
        current = initial;
    }

    /** The page currently rendered, the single source of truth for visible state and progress. */
    T current() {
        return current;
    }

    int index() {
        return steps.indexOf(current);
    }

    int count() {
        return steps.size();
    }

    int indexOf(T step) {
        return steps.indexOf(step);
    }

    int progressPercent() {
        return SetupRules.progressPercent(index(), count());
    }

    boolean isTransitioning() {
        return transitioning;
    }

    boolean canAdvance() {
        return canAdvance;
    }

    /** Requests the next page, or queues the request while another transition is running. */
    T forward() {
        return request(new Action<>(1, null));
    }

    /** Requests the previous page; Back is allowed even when the current check blocks Next. */
    T back() {
        return request(new Action<>(-1, null));
    }

    /**
     * Requests a particular page. A forward destination farther away first visits every
     * intermediate page, which must allow forward navigation before the destination resumes.
     */
    T goTo(T destination) {
        if (!steps.contains(destination))
            throw new IllegalArgumentException("Unknown setup step");
        return request(new Action<>(0, destination));
    }

    private T request(Action<T> action) {
        if (action.destination == null) {
            // A manual Next/Back supersedes a pending automatic forward continuation.
            pending.removeIf(a -> a.destination != null);
        } else if (hasPendingDestination(action.destination)) {
            return null;
        }
        if (transitioning) {
            pending.addLast(action);
            return null;
        }
        return begin(action);
    }

    private boolean hasPendingDestination(T destination) {
        for (Action<T> action : pending)
            if (action.destination != null && action.destination.equals(destination))
                return true;
        return false;
    }

    private T begin(Action<T> action) {
        int at = steps.indexOf(current);
        int to;
        if (action.destination != null) {
            to = steps.indexOf(action.destination);
            if (to < 0) throw new IllegalArgumentException("Unknown setup step");
            if (to == at) return null;
        } else {
            to = at + action.direction;
            if (to < 0 || to >= steps.size()) return null;
        }
        if (to > at) {
            if (!canAdvance) return null;
            if (to > at + 1) {
                pending.addFirst(new Action<>(0, steps.get(to)));
                to = at + 1;
            }
        }
        transitioning = true;
        return steps.get(to);
    }

    /**
     * Records the page that is now being displayed. Called at a transition's midpoint before
     * rendering, and after every render to refresh whether forward navigation is allowed.
     */
    void pageRendered(T step, boolean canAdvance) {
        if (!steps.contains(step))
            throw new IllegalArgumentException("Unknown setup step");
        current = step;
        this.canAdvance = canAdvance;
    }

    /**
     * Finishes the current fade-in and returns the next queued destination to transition to,
     * or null if the guide has settled. Blocked or no-op queued requests are discarded while
     * later queued requests are still considered.
     */
    T settled() {
        if (!transitioning) return null;
        transitioning = false;
        while (!pending.isEmpty()) {
            Action<T> action = pending.removeFirst();
            T destination = begin(action);
            if (destination != null) return destination;
        }
        return null;
    }
}
