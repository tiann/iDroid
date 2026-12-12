// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/**
 * What a shared archive of the logs keeps: how much of each log, and which of its lines.
 *
 * The default was "the last 16 MB", which sounds generous and is not. Measured on a vivo
 * X300 Pro with the trap log on, ikernel writes six to eight MB a second - a boot filled
 * 335 MB in 54 seconds - so 16 MB is seconds of a boot; and of those lines, 49.5% are
 * `kevent`/`workq` continuations and 19.1% other kernel events, while the file calls a report
 * is about are 1.0% of them. A user who reproduced a fault and shared the logs got seconds of
 * a boot and no file call at all - which is why the fault was never in the archive.
 *
 * So the size is a choice, and so is what a line has to be to be kept. Nothing of Android's
 * is here, so it is tested on a host (tests/host/LogOptionsTest.java).
 */
final class LogOptions {
    static final String KEY_TAIL = "log_tail_mb";
    static final String KEY_FILTER = "log_filter";
    static final String KEY_ERRORS = "log_errors_only";

    /** The sizes the settings offer, in megabytes; 0 is the whole log. */
    static final int[] TAILS = {16, 64, 256, 0};

    /**
     * The default: 64 MB of a log written only with the file calls, which on a phone is about
     * twenty minutes of using the system - long enough to reproduce a fault and open the
     * settings. (Of the trap log it would be ten seconds; the two defaults belong together.)
     */
    static final int DEFAULT_TAIL = 64;

    /** A stored size made a size the settings offer: an unknown one is the default. */
    static int tailMb(String stored) {
        try {
            int mb = Integer.parseInt(stored == null ? "" : stored.trim());
            for (int choice : TAILS) if (choice == mb) return mb;
        } catch (NumberFormatException ignored) {
            // (not a number: the default)
        }
        return DEFAULT_TAIL;
    }

    /** A size in bytes; 0 (the whole log) is everything a File can be. */
    static long tailBytes(int mb) {
        return mb <= 0 ? Long.MAX_VALUE : mb * (1L << 20);
    }

    /**
     * The words a line has to contain to be kept, from what the user typed: separated by
     * commas or spaces, empty ones dropped. Empty means every line.
     */
    static String[] words(String stored) {
        if (stored == null) return new String[0];
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String w : stored.split("[, \t]+")) {
            String t = w.trim();
            if (!t.isEmpty()) out.add(t.toLowerCase(java.util.Locale.ROOT));
        }
        return out.toArray(new String[0]);
    }

    /**
     * Whether a line of the log is kept. A line is kept when it matches any rule that is on,
     * and every line is kept when none is: the two rules narrow the archive, they do not
     * decide for each other.
     *
     * "Only errors" keeps the lines that carry an error and the kernel's own notes
     * (`ikernel:`), which is what says a log was cut short or a file was replaced.
     */
    static boolean keep(String line, String[] words, boolean errorsOnly) {
        if (line == null) return false;
        if (words.length == 0 && !errorsOnly) return true;
        String lower = line.toLowerCase(java.util.Locale.ROOT);
        for (String w : words) if (lower.contains(w)) return true;
        if (!errorsOnly) return false;
        return lower.contains("errno ") || lower.startsWith("ikernel:");
    }

    /** How the settings say what is being kept: the size, and what of it. */
    static String describe(int mb, String[] words, boolean errorsOnly) {
        String size = mb <= 0 ? "the whole log" : mb + " MB";
        String rule = rule(words, errorsOnly);
        return rule.isEmpty() ? size : size + ", " + rule;
    }

    /** The rule alone, for the line an archive writes about what it kept. */
    static String rule(String[] words, boolean errorsOnly) {
        StringBuilder s = new StringBuilder();
        if (errorsOnly) s.append("errors only");
        if (words.length > 0) {
            if (errorsOnly) s.append(" and ");
            s.append("lines with ");
            for (int i = 0; i < words.length; ++i) s.append(i > 0 ? ", " : "").append(words[i]);
        }
        return s.toString();
    }
}
