// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Host test of KernelLog: what the settings' debug switch adds to a boot's command line. */
public final class KernelLogTest {
    private static int failures;

    private static void check(boolean ok, String what) {
        if (!ok) {
            System.err.println("FAIL " + what);
            ++failures;
        }
    }

    public static void main(String[] args) {
        List<String> none = Collections.emptyList();

        // Off is off: a boot says what it always said.
        check(KernelLog.forBoot(false, none).length == 0, "off adds nothing");

        // On adds the option and its mask, in that order, as ikernel's own parser reads them.
        String[] on = KernelLog.forBoot(true, none);
        check(on.length == 2, "on adds two arguments");
        check("--log".equals(on[0]) && "trap".equals(on[1]), "on adds --log trap");

        // A mask chosen by hand in ikernel.args is not overridden by the switch.
        check(!KernelLog.givenByHand(none), "nothing given by hand");
        check(KernelLog.givenByHand(Arrays.asList("--log", "path")), "given by hand: --log path");
        check(!KernelLog.givenByHand(Arrays.asList("--panel-port", "1")), "another option is not the mask");
        check(KernelLog.forBoot(true, Arrays.asList("--log", "path")).length == 0, "hand-chosen mask wins");
        check(KernelLog.forBoot(true, Arrays.asList("  --log  ")).length == 0, "hand-chosen mask, padded");

        // A boot that only mentions something else is not a mask.
        check(KernelLog.forBoot(true, Arrays.asList("--guest-env", "A=1")).length == 2, "other options do not count");

        // The detail under the switch is never empty: a row with no second line reads as broken.
        check(!KernelLog.detail(true, "next boot").isEmpty(), "detail when on");
        check("next boot".equals(KernelLog.detail(false, "next boot")), "detail when off");

        if (failures != 0) {
            System.err.println("KernelLogTest: " + failures + " failed");
            System.exit(1);
        }
        System.out.println("KernelLogTest: all ok");
    }
}
