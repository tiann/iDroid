// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The encoder choice, run over capability lists of the shape Android reports. No phone, no
 * codec and no framework: each stand-in answers exactly what MediaCodecInfo would.
 */
public final class EncoderSelectionTest {
    /** One encoder as a phone reports it: hardware or not, NV12 or not, and its limits. */
    private static final class Encoder implements EncoderSelection.Candidate {
        final String name;
        final boolean hardware, nv12;
        final int min, max, maxWidth, maxHeight;
        int width, height;

        Encoder(String name, boolean hardware, boolean nv12, int min, int max, int maxWidth, int maxHeight) {
            this.name = name;
            this.hardware = hardware;
            this.nv12 = nv12;
            this.min = min;
            this.max = max;
            this.maxWidth = maxWidth;
            this.maxHeight = maxHeight;
        }

        public String name() { return name; }
        public boolean hardware() { return hardware; }
        public boolean nv12() { return nv12; }
        public int minBitrate() { return min; }
        public int maxBitrate() { return max; }

        public boolean supportsFormat(int bits) {
            return width <= maxWidth && height <= maxHeight && (max <= 0 || bits <= max) && bits >= min;
        }
    }

    private static int bits(int width, int height, int rate) {
        return (int) Math.min(Integer.MAX_VALUE, (long) width * height * (rate > 30 ? 14L : 9L));
    }

    private static List<Encoder> at(List<Encoder> encoders, int width, int height) {
        for (Encoder encoder : encoders) {
            encoder.width = width;
            encoder.height = height;
        }
        return encoders;
    }

    private static EncoderSelection.Plan plan(List<Encoder> encoders, int bits) {
        return EncoderSelection.select(encoders, bits);
    }

    private static void assertChosen(EncoderSelection.Plan plan, String name, List<Encoder> encoders, String what) {
        if (plan.choices.isEmpty())
            throw new AssertionError(what + ": nothing chosen (" + plan.reason + ")");
        String chosen = encoders.get(plan.choices.get(0).index).name;
        if (!name.equals(chosen))
            throw new AssertionError(what + ": chose " + chosen + ", expected " + name);
    }

    public static void main(String[] args) {
        int hd = bits(1920, 1080, 30);
        int uhd = bits(3840, 2160, 30);

        // A phone whose AVC encoder takes NV12 up to 1080p, listed beside a software one.
        Encoder capped1080p = new Encoder("c2.exynos.avc.encoder", true, true, 128_000, 20_000_000, 1920, 1080);
        Encoder software = new Encoder("c2.android.avc.encoder", false, true, 0, 0, 3840, 2160);
        List<Encoder> phone = new ArrayList<>(Arrays.asList(capped1080p, software));

        EncoderSelection.Plan hdPlan = plan(at(phone, 1920, 1080), hd);
        assertChosen(hdPlan, "c2.exynos.avc.encoder", phone, "1080p on a 1080p AVC encoder");
        if (hdPlan.choices.get(0).clamped)
            throw new AssertionError("a bitrate inside the range must not be clamped");
        if (hdPlan.reason != EncoderSelection.Reason.CHOSEN)
            throw new AssertionError("a chosen plan must say so");

        // The same encoder list, asked for the 4K the guest advertises: nothing is left, and
        // the reason names the format rather than the encoder being absent.
        EncoderSelection.Plan uhdPlan = plan(at(phone, 3840, 2160), uhd);
        if (!uhdPlan.choices.isEmpty())
            throw new AssertionError("a 1080p AVC encoder must not be configured for 4K");
        if (uhdPlan.reason != EncoderSelection.Reason.NO_FORMAT)
            throw new AssertionError("4K on a 1080p encoder must report NO_FORMAT, not " + uhdPlan.reason);
        if (!uhdPlan.describe(phone, uhd).contains("74649"))
            throw new AssertionError("the log line must carry the bitrate: " + uhdPlan.describe(phone, uhd));

        // An encoder that advertises only flexible YUV is the silent decline of #5125's shape.
        List<Encoder> flexible = new ArrayList<>(Arrays.asList(
                new Encoder("c2.vendor.avc.encoder", true, false, 0, 0, 3840, 2160)));
        EncoderSelection.Plan noNv12 = plan(at(flexible, 1920, 1080), hd);
        if (!noNv12.choices.isEmpty() || noNv12.reason != EncoderSelection.Reason.NO_NV12)
            throw new AssertionError("no NV12 must report NO_NV12");

        // Software only, and an empty list, are told apart from that.
        List<Encoder> soft = new ArrayList<>(Arrays.asList(software));
        if (plan(at(soft, 1920, 1080), hd).reason != EncoderSelection.Reason.NO_HARDWARE)
            throw new AssertionError("software only must report NO_HARDWARE");
        if (plan(new ArrayList<Encoder>(), hd).reason != EncoderSelection.Reason.NO_ENCODER)
            throw new AssertionError("an empty list must report NO_ENCODER");

        // Order: an encoder that takes the bitrate as asked comes before one that needs
        // clamping, even when the clamping one is listed first.
        Encoder narrow = new Encoder("c2.narrow.avc.encoder", true, true, 128_000, 10_000_000, 3840, 2160);
        Encoder wide = new Encoder("c2.wide.avc.encoder", true, true, 128_000, 40_000_000, 3840, 2160);
        List<Encoder> order = new ArrayList<>(Arrays.asList(narrow, wide));
        EncoderSelection.Plan ordered = plan(at(order, 1920, 1080), hd);
        assertChosen(ordered, "c2.wide.avc.encoder", order, "exact bitrate first");
        if (ordered.choices.size() != 2)
            throw new AssertionError("both encoders should be left to try");
        if (ordered.choices.get(1).index != 0 || !ordered.choices.get(1).clamped)
            throw new AssertionError("the clamped encoder must come second, clamped");
        if (ordered.choices.get(1).bits != 10_000_000)
            throw new AssertionError("clamping must land on the advertised maximum");

        // A 4K-capable encoder is chosen for 4K, and is not clamped away from the request.
        List<Encoder> big = new ArrayList<>(Arrays.asList(
                new Encoder("c2.exynos.avc.encoder", true, true, 128_000, 80_000_000, 3840, 2160)));
        EncoderSelection.Plan bigPlan = plan(at(big, 3840, 2160), uhd);
        assertChosen(bigPlan, "c2.exynos.avc.encoder", big, "4K on a 4K encoder");
        if (bigPlan.choices.get(0).clamped)
            throw new AssertionError("4K inside the range must not be clamped");
    }
}
