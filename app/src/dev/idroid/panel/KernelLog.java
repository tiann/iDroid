// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.List;

/**
 * The settings' one debugging switch: ikernel's trap log.
 *
 * A defect in the guest - a file call answered wrongly, a program that cannot do what it
 * should - is visible only with ikernel's own record of the calls it answered, and that
 * record is a command-line option (`--log trap`). Asking a user to type it into a file
 * under the app's data directory is asking them to have a computer to hand: this turns it
 * into a switch, and the next boot writes the option.
 *
 * What is in it, and what is not, is decided here, without Android's types, so that it can
 * be tested on a host: the option means the same at every boot, and a mask chosen by hand in
 * `ikernel.args` is not overridden.
 */
final class KernelLog {
    /** The preference (the settings' "panel" file) the switch keeps its state in. */
    static final String KEY = "kernel_log";

    /** The option the switch adds, and what it turns on. */
    private static final String OPTION = "--log";

    private static final String MASK = "trap";

    /**
     * What to add to a boot's command line: the option and its mask when the switch is on and
     * `ikernel.args` does not already choose a mask, and nothing otherwise. A mask there was
     * asked for by hand, which is the user being more specific than a switch can be.
     */
    static String[] forBoot(boolean on, List<String> args) {
        if (!on || givenByHand(args)) return new String[0];
        return new String[] {OPTION, MASK};
    }

    /** Whether `ikernel.args` already passes the option, in either of its spellings. */
    static boolean givenByHand(List<String> args) {
        if (args == null) return false;
        for (String a : args) if (a != null && (OPTION.equals(a.trim()) || "trap".equals(a.trim()))) return true;
        return false;
    }

    /** The line the settings put under the switch: what it does, and when. */
    static String detail(boolean on, String nextBoot) {
        return on ? "The kernel's record of every file call, in the log" : nextBoot;
    }
}
