// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Which of the encoders the platform offers should be configured for one stream, in the order
 * to try them; and, when none is left, which check removed them all.
 *
 * Kept free of the framework so a phone's reported capabilities can be run through the same
 * choice without that phone. The caller adapts its own encoder list to {@link Candidate}.
 */
final class EncoderSelection {
    /** One encoder the platform offers, as far as the choice needs to know it. */
    interface Candidate {
        String name();

        /** Hardware accelerated, not an alias, and not software only. */
        boolean hardware();

        /** Advertises YUV420 semi-planar (NV12) for the mime. */
        boolean nv12();

        /** The advertised bitrate range, 0 and 0 when it advertises none. */
        int minBitrate();

        int maxBitrate();

        /** Whether the format this link would configure at this bitrate is supported. */
        boolean supportsFormat(int bits);
    }

    /** Why nothing is left to try, when nothing is. */
    enum Reason {
        /** At least one encoder is left to try. */
        CHOSEN,
        /** The platform listed no encoder for the mime at all. */
        NO_ENCODER,
        /** Encoders were listed, but none of them is hardware accelerated. */
        NO_HARDWARE,
        /** A hardware encoder exists, but none of them takes NV12. */
        NO_NV12,
        /** A hardware NV12 encoder exists, but none accepts the size, the rate or the format. */
        NO_FORMAT
    }

    /** One encoder to configure, at the bitrate the choice settled on. */
    static final class Choice {
        final int index;
        final int bits;
        final boolean clamped;

        Choice(int index, int bits, boolean clamped) {
            this.index = index;
            this.bits = bits;
            this.clamped = clamped;
        }
    }

    static final class Plan {
        final List<Choice> choices;
        final Reason reason;

        Plan(List<Choice> choices, Reason reason) {
            this.choices = choices;
            this.reason = reason;
        }

        /** One line for the log: what will be tried, or why nothing will be. */
        String describe(List<? extends Candidate> candidates, int bits) {
            if (reason == Reason.CHOSEN) {
                StringBuilder line = new StringBuilder();
                for (Choice choice : choices) {
                    if (line.length() > 0) line.append(", ");
                    line.append(candidates.get(choice.index).name());
                    if (choice.clamped) line.append(" at ").append(choice.bits / 1000).append("kbps");
                }
                return line.toString();
            }
            switch (reason) {
                case NO_ENCODER:
                    return "the platform lists no encoder";
                case NO_HARDWARE:
                    return candidates.size() + " listed, none hardware accelerated";
                case NO_NV12:
                    return "no hardware encoder takes NV12";
                default:
                    return "no hardware NV12 encoder accepts this size, rate and bitrate ("
                            + bits / 1000 + "kbps)";
            }
        }
    }

    private EncoderSelection() {}

    /**
     * Encoders that keep the requested bitrate, in the platform's order, then the ones that
     * need clamping into their advertised range, also in the platform's order. That is the
     * order they are tried in; a rejected format is not tried at all.
     */
    static Plan select(List<? extends Candidate> candidates, int bits) {
        List<Choice> choices = new ArrayList<>();
        boolean hardware = false, nv12 = false;
        for (boolean allowClamp : new boolean[] {false, true}) {
            for (int i = 0; i < candidates.size(); i++) {
                Candidate candidate = candidates.get(i);
                if (!candidate.hardware()) continue;
                hardware = true;
                if (!candidate.nv12()) continue;
                nv12 = true;
                int candidateBits = AvcProtocol.clampBitrate(bits, candidate.minBitrate(), candidate.maxBitrate());
                // The first pass keeps only encoders that take the bitrate as asked; the second
                // only those that had to be clamped, which the first pass already skipped.
                if (allowClamp == (candidateBits == bits)) continue;
                if (!candidate.supportsFormat(candidateBits)) continue;
                choices.add(new Choice(i, candidateBits, candidateBits != bits));
            }
        }
        Reason reason = !choices.isEmpty() ? Reason.CHOSEN
                : !hardware ? (candidates.isEmpty() ? Reason.NO_ENCODER : Reason.NO_HARDWARE)
                : !nv12 ? Reason.NO_NV12 : Reason.NO_FORMAT;
        return new Plan(Collections.unmodifiableList(choices), reason);
    }
}
