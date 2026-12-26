// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** DesktopShape.shaped: a desktop window opened again in the device's shape. */
public final class DesktopShapeTest {
    private static final float IPHONE = 1170f / 2532f, WIDE = 16f / 9f;
    private static final int[] MONITOR = {0, 0, 2560, 1440};

    public static void main(String[] args) {
        // DeX's landscape window round an iPhone: as tall, iPhone-wide, about the same middle.
        int[] r = DesktopShape.shaped(new int[] {388, 199, 1772, 1134}, 40, IPHONE, MONITOR);
        if (r == null) throw new AssertionError("landscape window not shaped");
        float aspect = (float) (r[2] - r[0]) / (r[3] - r[1] - 40);
        if (Math.abs(aspect - IPHONE) > 0.01f) throw new AssertionError("aspect " + aspect);
        if (r[3] - r[1] != 935) throw new AssertionError("height " + (r[3] - r[1]));
        if (Math.abs((r[0] + r[2]) / 2 - 1080) > 1) throw new AssertionError("middle " + (r[0] + r[2]) / 2);
        // Near the shape already: left as it is.
        if (DesktopShape.shaped(new int[] {0, 0, 420, 940}, 40, IPHONE, MONITOR) != null)
            throw new AssertionError("near shape reshaped");
        // A tall window taller than the monitor allows: at most 85% of its height.
        r = DesktopShape.shaped(new int[] {0, 0, 2560, 1440}, 40, IPHONE, MONITOR);
        if (r[3] - r[1] != 1224) throw new AssertionError("max height " + (r[3] - r[1]));
        // Kept on the monitor: a window at its right edge moves in.
        r = DesktopShape.shaped(new int[] {2000, 100, 2560, 300}, 0, WIDE, MONITOR);
        if (r[2] > 2560 || r[0] < 0) throw new AssertionError("off monitor " + r[0] + ".." + r[2]);
        // A wide device on a narrow monitor: at most 85% of its width.
        r = DesktopShape.shaped(new int[] {0, 0, 300, 1000}, 0, WIDE, new int[] {0, 0, 1000, 1000});
        if (r[2] - r[0] != 850 || r[3] - r[1] != 478) throw new AssertionError("narrow monitor " + (r[2] - r[0]) + "x" + (r[3] - r[1]));
        // A first iPhone window, at least as wide as the caption's controls need, taller to keep
        // the shape as far as the monitor allows.
        r = DesktopShape.shaped(new int[] {388, 199, 1772, 1134}, 40, IPHONE, MONITOR, 600);
        if (r[2] - r[0] != 600 || r[3] - r[1] != 1224) throw new AssertionError("caption width " + (r[2] - r[0]) + "x" + (r[3] - r[1]));
        r = DesktopShape.shaped(new int[] {388, 199, 1772, 1134}, 40, IPHONE, MONITOR, 300);
        if (r[2] - r[0] != 414) throw new AssertionError("narrower minimum widened " + (r[2] - r[0]));
        // Near the shape but too narrow for the caption's controls: widened.
        r = DesktopShape.shaped(new int[] {0, 0, 420, 940}, 40, IPHONE, MONITOR, 600);
        if (r == null || r[2] - r[0] != 600) throw new AssertionError("narrow near shape kept");
        // Left as it opened: kept, whatever window opened since. A switch opens the next system's
        // window (here a Mac's, 1902x1110) before this iPhone one stops, after the iPhone was
        // turned to Landscape without a resize: each window compares with its own opening size.
        int[][] iphoneShapes = {{530, 1110}, {1224, 592}};
        int[] monitor = {2560, 1440};
        int[] iphoneOpened = {1224, 592}, macOpened = {1902, 1110};
        if (DesktopShape.left(iphoneOpened, 1224, 592, iphoneShapes, monitor) != DesktopShape.KEEP)
            throw new AssertionError("unchanged window after a switch not kept");
        if (DesktopShape.left(macOpened, 1224, 592, iphoneShapes, monitor) == DesktopShape.SAVE)
            throw new AssertionError("another window's opening size taken for this one's");
        // Not known how it opened: a given shape is forgotten, any other size is the person's.
        if (DesktopShape.left(null, 530, 1110, iphoneShapes, monitor) != DesktopShape.FORGET)
            throw new AssertionError("given shape kept as chosen");
        if (DesktopShape.left(iphoneOpened, 600, 1200, iphoneShapes, monitor) != DesktopShape.SAVE)
            throw new AssertionError("resized window not saved");
        // Left in full screen (a resize from any size to the display's): not a size for the
        // window, so the one noted stays, the person's or none.
        if (DesktopShape.left(iphoneOpened, 2560, 1440, iphoneShapes, monitor) != DesktopShape.KEEP)
            throw new AssertionError("full screen saved as the window's size");
        if (DesktopShape.left(null, 2560, 1440, iphoneShapes, null) != DesktopShape.SAVE)
            throw new AssertionError("display not known: a size like any other");
        // A turn: the picture's width and height swapped below the caption, same top left, and
        // snapped to the device's shape held the new way (here the window's own: 414x895).
        int[] screen = {0, 0, 2560, 1440};
        float upright = 414f / 895;
        int[] t = DesktopShape.turned(new int[] {764, 139, 1178, 1074}, 40, 1 / upright, screen);
        if (t[0] != 764 || t[1] != 139 || t[2] - t[0] != 895 || t[3] - t[1] != 454)
            throw new AssertionError("turned " + java.util.Arrays.toString(t));
        int[] back = DesktopShape.turned(t, 40, upright, screen);
        if (back[2] - back[0] != 414 || back[3] - back[1] != 935) throw new AssertionError("turned back " + java.util.Arrays.toString(back));
        // A window taller than 85% of the monitor but on it turns and comes back the same size.
        float tall = 585f / 1269;
        t = DesktopShape.turned(new int[] {1285, 56, 1870, 1365}, 40, 1 / tall, screen);
        back = DesktopShape.turned(t, 40, tall, screen);
        if (!java.util.Arrays.equals(back, new int[] {1285, 56, 1870, 1365})) throw new AssertionError("round trip " + java.util.Arrays.toString(t) + " " + java.util.Arrays.toString(back));
        // A picture not of the device's shape (800x800) turned: the device's, its longer side kept.
        t = DesktopShape.turned(new int[] {100, 100, 900, 940}, 40, 1 / upright, screen);
        if (t[2] - t[0] != 800 || t[3] - t[1] != 40 + Math.round(800 * upright))
            throw new AssertionError("snapped " + java.util.Arrays.toString(t));
        // No shape known: just swapped.
        t = DesktopShape.turned(new int[] {100, 100, 900, 540}, 40, 0, screen);
        if (t[2] - t[0] != 400 || t[3] - t[1] != 840) throw new AssertionError("swapped " + java.util.Arrays.toString(t));
        // Too tall turned (a wide window's 2400x660 picture): smaller in the device's shape, at
        // most 85% of the monitor's height, and moved up onto it.
        t = DesktopShape.turned(new int[] {100, 700, 2500, 1400}, 40, upright, screen);
        int tw = t[2] - t[0], th = t[3] - t[1] - 40;
        if (t[3] - t[1] > Math.round(1440 * 0.85f) || Math.abs((float) tw / th - upright) > 0.01f || t[3] > 1440 || t[0] != 100)
            throw new AssertionError("too tall turned " + java.util.Arrays.toString(t));
        // Too wide turned on a portrait monitor: narrower in the device's shape, kept on it.
        t = DesktopShape.turned(new int[] {600, 100, 1000, 1900}, 40, 1 / upright, new int[] {0, 0, 1080, 1920});
        tw = t[2] - t[0]; th = t[3] - t[1] - 40;
        if (tw > Math.round(1080 * 0.85f) || t[2] > 1080 || Math.abs((float) tw / th - 1 / upright) > 0.02f)
            throw new AssertionError("too wide turned " + java.util.Arrays.toString(t));
        // Which way up: as chosen, Portrait until then; kept by name.
        if (DesktopShape.turns(DesktopShape.PORTRAIT) != 0) throw new AssertionError("portrait");
        if (DesktopShape.turns(DesktopShape.LANDSCAPE) != 1) throw new AssertionError("landscape");
        if (DesktopShape.next(DesktopShape.LANDSCAPE) != DesktopShape.PORTRAIT) throw new AssertionError("next");
        for (int o = 0; o < 2; o++)
            if (DesktopShape.parse(DesktopShape.key(o)) != o) throw new AssertionError("round trip " + o);
        if (DesktopShape.parse(null) != DesktopShape.PORTRAIT) throw new AssertionError("unset");
        if (DesktopShape.parse("auto") != DesktopShape.PORTRAIT) throw new AssertionError("old auto");
        // A landscape window is the upright shape turned.
        if (Math.abs(DesktopShape.aspect(IPHONE, DesktopShape.LANDSCAPE) - 1 / IPHONE) > 1e-4f) throw new AssertionError("turned");
        if (DesktopShape.aspect(IPHONE, DesktopShape.PORTRAIT) != IPHONE) throw new AssertionError("upright");
        // An absolute pointer over a landscape window (the panel shown a quarter turn round).
        float[] at = new float[2];
        int w = DesktopShape.turns(DesktopShape.LANDSCAPE);
        // An iPad (or an app) turned with the window: as it is.
        DesktopShape.pointer(0.25f, 0.75f, w, DesktopShape.interfaceTurns(3), at);
        if (at[0] != 0.25f || at[1] != 0.75f) throw new AssertionError("turned with the window " + at[0] + "," + at[1]);
        // An iPhone's Home Screen, upright in the window on its side: turned to the panel, as a touch is.
        DesktopShape.pointer(0.25f, 0.75f, w, DesktopShape.interfaceTurns(1), at);
        if (at[0] != 0.25f || at[1] != 0.25f) throw new AssertionError("upright in a turned window " + at[0] + "," + at[1]);
        // The window's right edge is the upright panel's top.
        DesktopShape.pointer(1f, 0.5f, w, DesktopShape.interfaceTurns(1), at);
        if (at[0] != 0.5f || at[1] != 1f) throw new AssertionError("right edge " + at[0] + "," + at[1]);
        // iOS turned the other way round from the window: half a turn.
        DesktopShape.pointer(0.25f, 0.75f, w, DesktopShape.interfaceTurns(4), at);
        if (at[0] != 0.75f || at[1] != 0.25f) throw new AssertionError("other landscape " + at[0] + "," + at[1]);
        // A portrait window over an upright interface, and nothing known: as it is.
        DesktopShape.pointer(0.25f, 0.75f, 0, DesktopShape.interfaceTurns(1), at);
        if (at[0] != 0.25f || at[1] != 0.75f) throw new AssertionError("portrait " + at[0] + "," + at[1]);
        DesktopShape.pointer(0.25f, 0.75f, w, DesktopShape.interfaceTurns(0), at);
        if (at[0] != 0.25f || at[1] != 0.75f) throw new AssertionError("unknown " + at[0] + "," + at[1]);
        if (DesktopShape.interfaceTurns(7) != -1) throw new AssertionError("bad report");
        // A Portrait window follows an app that turns iOS on its side, and comes back after it.
        int P = DesktopShape.PORTRAIT, L = DesktopShape.LANDSCAPE;
        if (DesktopShape.follow(P, -1, DesktopShape.interfaceTurns(3)) != L) throw new AssertionError("follows landscape right");
        if (DesktopShape.follow(P, -1, DesktopShape.interfaceTurns(4)) != L) throw new AssertionError("follows landscape left");
        if (DesktopShape.follow(P, L, DesktopShape.interfaceTurns(3)) != L) throw new AssertionError("stays while the app does");
        if (DesktopShape.follow(P, L, DesktopShape.interfaceTurns(1)) != -1) throw new AssertionError("comes back");
        if (DesktopShape.follow(P, -1, DesktopShape.interfaceTurns(1)) != -1) throw new AssertionError("upright stays");
        if (DesktopShape.follow(P, -1, DesktopShape.interfaceTurns(2)) != -1) throw new AssertionError("upside down stays");
        if (DesktopShape.follow(P, L, DesktopShape.interfaceTurns(2)) != -1) throw new AssertionError("upside down is upright's shape");
        if (DesktopShape.follow(L, -1, DesktopShape.interfaceTurns(2)) != P) throw new AssertionError("upside down in landscape");
        if (DesktopShape.follow(L, -1, DesktopShape.interfaceTurns(4)) != -1) throw new AssertionError("landscape left is landscape");
        // The picture turns as iOS is, where it fits the window's shape: always the right way up.
        if (DesktopShape.pictureTurns(L, DesktopShape.interfaceTurns(3)) != 1) throw new AssertionError("picture landscape right");
        if (DesktopShape.pictureTurns(L, DesktopShape.interfaceTurns(4)) != 3) throw new AssertionError("picture landscape left");
        if (DesktopShape.pictureTurns(P, DesktopShape.interfaceTurns(2)) != 2) throw new AssertionError("picture upside down");
        if (DesktopShape.pictureTurns(P, DesktopShape.interfaceTurns(3)) != 0) throw new AssertionError("picture before the window turns");
        if (DesktopShape.pictureTurns(L, -1) != 1) throw new AssertionError("picture unknown");
        // A Landscape window follows an app that keeps iOS upright (an iPhone's Home Screen), and comes back.
        if (DesktopShape.follow(L, -1, DesktopShape.interfaceTurns(1)) != P) throw new AssertionError("follows portrait");
        if (DesktopShape.follow(L, P, DesktopShape.interfaceTurns(1)) != P) throw new AssertionError("stays upright");
        if (DesktopShape.follow(L, P, DesktopShape.interfaceTurns(3)) != -1) throw new AssertionError("comes back to landscape");
        if (DesktopShape.follow(L, -1, DesktopShape.interfaceTurns(3)) != -1) throw new AssertionError("landscape stays");
        // What the screen in front allows: one way only holds it there; both, or nothing known, none.
        if (DesktopShape.heldTo(DesktopShape.MASK_PORTRAIT) != P) throw new AssertionError("portrait only");
        if (DesktopShape.heldTo(DesktopShape.MASK_PORTRAIT | DesktopShape.MASK_UPSIDE_DOWN) != P) throw new AssertionError("portrait both ways");
        if (DesktopShape.heldTo(DesktopShape.MASK_LANDSCAPE_LEFT | DesktopShape.MASK_LANDSCAPE_RIGHT) != L) throw new AssertionError("landscape only");
        if (DesktopShape.heldTo(DesktopShape.MASK_LANDSCAPE_RIGHT) != L) throw new AssertionError("landscape right only");
        if (DesktopShape.heldTo(30) != -1 || DesktopShape.heldTo(26) != -1) throw new AssertionError("all, all but upside down");
        if (DesktopShape.heldTo(-1) != -1 || DesktopShape.heldTo(0) != -1) throw new AssertionError("not known");
        // Nothing known changes nothing.
        if (DesktopShape.follow(P, L, -1) != L || DesktopShape.follow(P, -1, -1) != -1) throw new AssertionError("unknown");
        // Nothing to go by.
        if (DesktopShape.shaped(new int[] {0, 0, 0, 0}, 0, IPHONE, MONITOR) != null) throw new AssertionError("empty");
    }
}
